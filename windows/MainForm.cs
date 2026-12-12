using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace NovaConnect
{
    static class Program
    {
        [STAThread]
        static void Main(string[] args)
        {
            System.Net.ServicePointManager.SecurityProtocol |= System.Net.SecurityProtocolType.Tls12;
            System.Net.ServicePointManager.DefaultConnectionLimit = 16;
            if (args.Length > 1 && args[0] == "--selftest-combine") { Environment.Exit(Combiner.SelfTest(args[1])); }
            if (args.Length > 2 && args[0] == "--selftest-backup") { Environment.Exit(Backup.SelfTest(args[1], args[2])); }
            if (args.Contains("--restore-proxy")) { Keep.RemoveTask(); SystemProxy.Restore(); return; }
            if (args.Length > 1 && args[0] == "--guard") { Keep.Companion(args[1]); return; }
            if (args.Contains("--keep")) { Keep.FromTask(); return; }
            bool first;
            using (var one = new Mutex(true, Keep.MutexName, out first))
            {
                if (!first) return;
                Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
                Application.ThreadException += (s, e) => Logs.Crash(e.Exception);
                AppDomain.CurrentDomain.UnhandledException += (s, e) => { Logs.Crash(e.ExceptionObject as Exception); if (e.IsTerminating) SystemProxy.Restore(); };
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Keep.Opened();
                Keep.Beat();
                if (args.Contains("--restarted")) Logs.Event("restart", "", "Nova was started again after it stopped unexpectedly");
                var form = new MainForm(args.Contains("--tray"));
                try { Application.Run(form.Context); }
                finally { Combiner.Shutdown(); }
            }
        }

    }

    sealed class MainForm : Form
    {
        static readonly Color Grey = Color.FromArgb(0x58, 0x59, 0x5B), Line = Color.FromArgb(0xD1, 0xD3, 0xD4), Blue = Color.FromArgb(0x33, 0x64, 0x7E);
        static readonly string[] Pages = { "Home", "Networks", "Fast switching", "Speed and location", "Status and start", "History and share", "Claude connector", "Updates and about", "Combine connections" };

        public readonly ApplicationContext Context = new ApplicationContext();
        readonly NotifyIcon tray = new NotifyIcon();
        readonly FlowLayoutPanel body = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoScroll = true, Padding = new Padding(24, 18, 12, 12) };
        readonly ListBox nav = new ListBox { Dock = DockStyle.Left, Width = 230, BorderStyle = BorderStyle.None, DrawMode = DrawMode.OwnerDrawFixed, ItemHeight = 40 };
        readonly System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 700 };
        readonly List<Action> live = new List<Action>();
        readonly Dictionary<Level, Icon> icons = new Dictionary<Level, Icon>();
        int ticks;
        bool quitting;
        int notified;
        DateTime notifiedAt;
        int balloonPage = 7;
        string homeNetwork = "";

        static Color ColorOf(Level l)
        {
            return l == Level.Ok ? Color.FromArgb(0x1E, 0x7A, 0x46) : l == Level.Weak ? Color.FromArgb(0xD0, 0x80, 0x00)
                : l == Level.Down ? Color.FromArgb(0xD9, 0, 0) : Color.FromArgb(0x80, 0x82, 0x85);
        }

        [DllImport("user32.dll")] static extern bool DestroyIcon(IntPtr h);

        static Icon Lamp(Color c)
        {
            using (var b = new Bitmap(32, 32))
            {
                using (var g = Graphics.FromImage(b))
                {
                    g.SmoothingMode = SmoothingMode.AntiAlias;
                    using (var br = new SolidBrush(c)) g.FillEllipse(br, 2, 2, 28, 28);
                    g.DrawEllipse(Pens.White, 2, 2, 28, 28);
                }
                var h = b.GetHicon();
                var icon = (Icon)Icon.FromHandle(h).Clone();
                DestroyIcon(h);
                return icon;
            }
        }

        public MainForm(bool toTray)
        {
            Text = "Nova Connect · build " + App.Build;
            ClientSize = new Size(900, 600);
            MinimumSize = new Size(780, 520);
            StartPosition = FormStartPosition.CenterScreen;
            Font = new Font("Segoe UI", 10);
            BackColor = Color.White;
            ForeColor = Grey;
            foreach (Level l in Enum.GetValues(typeof(Level))) icons[l] = Lamp(ColorOf(l));
            Icon = icons[Level.Ok];

            nav.Items.AddRange(Pages);
            nav.DrawItem += (s, e) =>
            {
                if (e.Index < 0) return;
                bool sel = (e.State & DrawItemState.Selected) != 0;
                using (var back = new SolidBrush(sel ? Color.FromArgb(0xE6, 0xED, 0xF1) : Color.White)) e.Graphics.FillRectangle(back, e.Bounds);
                using (var f = new Font(Font, FontStyle.Bold))
                {
                    TextRenderer.DrawText(e.Graphics, (e.Index + 1).ToString("00") + "   " + Pages[e.Index], f, new Point(e.Bounds.X + 12, e.Bounds.Y + 10), sel ? Blue : Grey);
                    TextRenderer.DrawText(e.Graphics, sel ? "▾" : "▸", f, new Point(e.Bounds.Right - 24, e.Bounds.Y + 10), Blue);
                }
                using (var p = new Pen(Line)) e.Graphics.DrawLine(p, e.Bounds.X, e.Bounds.Bottom - 1, e.Bounds.Right, e.Bounds.Bottom - 1);
            };
            nav.SelectedIndexChanged += (s, e) => Render();
            Controls.Add(body);
            Controls.Add(new Panel { Dock = DockStyle.Left, Width = 1, BackColor = Line });
            Controls.Add(nav);

            var menu = new ContextMenuStrip();
            menu.Items.Add("Open Nova Connect", null, (s, e) => Open());
            menu.Items.Add("Test now", null, (s, e) => ThreadPool.QueueUserWorkItem(_ => Speed.Test()));
            menu.Items.Add("Switch network now", null, (s, e) => Engine.SwitchNow());
            menu.Items.Add("Pause or resume", null, (s, e) => Engine.TogglePause());
            menu.Items.Add("Exit", null, (s, e) =>
            {
                if (MessageBox.Show("Are you sure?\n\nYour internet will no longer be watched until you open Nova Connect again or log in.", "Nova Connect",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
                Keep.Hold(TimeSpan.Zero);
                Logs.Event("exit", "", "closed by you");
                quitting = true;
                tray.Visible = false;
                Context.ExitThread();
            });
            tray.ContextMenuStrip = menu;
            tray.Icon = icons[Level.Paused];
            tray.Text = "Nova Connect";
            tray.Visible = true;
            tray.DoubleClick += (s, e) => Open();
            tray.BalloonTipClicked += (s, e) => { Open(); nav.SelectedIndex = balloonPage; };

            FormClosing += (s, e) => { if (!quitting && e.CloseReason == CloseReason.UserClosing) { e.Cancel = true; Hide(); } };
            timer.Tick += (s, e) => Tick();
            timer.Start();
            var handle = Handle;   // needed so that connector questions can be asked from the background
            Connector.Ask = AskUser;
            if (!Cfg.On("setUp", false)) { Autostart = true; Cfg.Set("setUp", true); toTray = false; }
            Engine.Start();
            Combiner.Start();
            Keep.StartCompanion();
            ThreadPool.QueueUserWorkItem(_ => Keep.InstallTask());
            SystemEvents.PowerModeChanged += (s, e) => { if (e.Mode == PowerModes.Resume) Engine.Wake(); };
            SystemEvents.SessionEnding += (s, e) => Keep.Hold(TimeSpan.FromMinutes(3));
            nav.SelectedIndex = 0;
            if (!toTray) Open();
        }

        void Open() { Show(); WindowState = FormWindowState.Normal; Activate(); Render(); }

        const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
        public static bool Autostart
        {
            get { using (var k = Registry.CurrentUser.OpenSubKey(RunKey)) return k != null && k.GetValue("NovaConnect") != null; }
            set
            {
                using (var k = Registry.CurrentUser.CreateSubKey(RunKey))
                {
                    if (value) k.SetValue("NovaConnect", "\"" + Application.ExecutablePath + "\" --tray");
                    else k.DeleteValue("NovaConnect", false);
                }
            }
        }

        DateTime beatAt;

        void Tick()
        {
            // a sign of life for the companion: only while the window and the watcher both answer
            if ((DateTime.UtcNow - beatAt).TotalSeconds >= 5 && Engine.Healthy) { beatAt = DateTime.UtcNow; Keep.Beat(); }
            var l = Engine.State;
            tray.Icon = icons[l];
            var tip = Engine.Title + (Engine.Network.Length > 0 ? ": " + Engine.Network : "") + " · " + Engine.Ms(Engine.Internet);
            tray.Text = tip.Length > 63 ? tip.Substring(0, 63) : tip;
            // remind every hour until it is installed
            if (Updater.Ready != null && (notified != Cfg.Num("updBuild", 0) || (DateTime.UtcNow - notifiedAt).TotalHours >= 1))
            {
                notified = Cfg.Num("updBuild", 0);
                notifiedAt = DateTime.UtcNow;
                balloonPage = 7;
                tray.ShowBalloonTip(8000, "Nova Connect build " + notified + " is ready", "Downloaded and checked. Click to install.", ToolTipIcon.Info);
            }
            if (Speed.Warning != null)
            {
                balloonPage = 3;
                tray.ShowBalloonTip(8000, "Internet location changed", Speed.Warning, ToolTipIcon.Warning);
                Speed.Warning = null;
            }
            if (Engine.OpenAsk != null)
            {
                var net = Engine.OpenAsk;
                Engine.OpenAsk = null;
                AskStay(net);
            }
            if (!Visible) return;
            if (nav.SelectedIndex == 0 && homeNetwork != Engine.Network) Render();
            foreach (var a in live) a();
            ticks++;
        }

        void AskStay(string network)
        {
            var f = new Form { Text = "Nova Connect · Open Wi-Fi", ClientSize = new Size(460, 140), StartPosition = FormStartPosition.CenterScreen, TopMost = true, FormBorderStyle = FormBorderStyle.FixedDialog, Font = Font, MinimizeBox = false, MaximizeBox = false };
            f.Controls.Add(new Label { Text = "Nova left " + network + " because it has no password.\nStay on it only if you chose it yourself.", Location = new Point(16, 16), AutoSize = true });
            var stay = new Button { Text = "Stay on it", Location = new Point(228, 92), Size = new Size(110, 32) };
            var off = new Button { Text = "Keep off", Location = new Point(344, 92), Size = new Size(100, 32) };
            stay.Click += (s, e) => { Engine.Stay(network); f.Close(); };
            off.Click += (s, e) => f.Close();
            f.Controls.Add(stay);
            f.Controls.Add(off);
            f.Show();
            f.ActiveControl = off;
        }

        int? AskUser(string tool, int more)
        {
            int? answer = null;
            using (var done = new ManualResetEvent(false))
            {
                Form f = null;
                BeginInvoke((Action)(() =>
                {
                    f = new Form { Text = "Nova Connect · Claude asks", ClientSize = new Size(440, 140), StartPosition = FormStartPosition.CenterScreen, TopMost = true, FormBorderStyle = FormBorderStyle.FixedDialog, Font = Font, MinimizeBox = false, MaximizeBox = false };
                    f.Controls.Add(new Label { Text = "Claude asks to run: " + tool + (more > 0 ? "\n" + more + " more request(s) waiting" : "") + "\nAllow?", Location = new Point(16, 16), AutoSize = true });
                    Func<string, int, int, Button> make = (text, x, value) =>
                    {
                        var b = new Button { Text = text, Location = new Point(x, 92), Size = new Size(100, 32) };
                        b.Click += (s, e) => { answer = value; f.Close(); };
                        f.Controls.Add(b);
                        return b;
                    };
                    if (more > 0) make("Allow all", 110, 2);
                    make("Allow", 218, 1);
                    var no = make("Deny", 326, 0);
                    f.FormClosed += (s, e) => done.Set();
                    f.Show();
                    f.ActiveControl = no;
                }));
                if (!done.WaitOne(TimeSpan.FromMinutes(15))) { BeginInvoke((Action)(() => { if (f != null) f.Close(); })); done.WaitOne(5000); }
            }
            return answer;
        }

        // ------------------------------------------------------------ building blocks
        void Add(Control c) { body.Controls.Add(c); }

        Label Text_(string s, float size, bool bold, Color color)
        {
            var l = new Label { Text = s, AutoSize = true, MaximumSize = new Size(600, 0), Font = new Font("Segoe UI", size, bold ? FontStyle.Bold : FontStyle.Regular), ForeColor = color, Margin = new Padding(0, 4, 0, 4) };
            Add(l);
            return l;
        }

        void Head(string s)
        {
            Text_(s.ToUpperInvariant(), 15, true, Grey);
            Add(new Panel { Size = new Size(600, 1), BackColor = Line, Margin = new Padding(0, 2, 0, 10) });
        }

        void Watch(string label, Func<string> value)
        {
            var row = new Panel { Size = new Size(600, 30), Margin = new Padding(0) };
            row.Controls.Add(new Label { Text = label, Location = new Point(0, 6), AutoSize = true });
            var v = new Label { Location = new Point(220, 6), AutoSize = false, Size = new Size(380, 22), TextAlign = ContentAlignment.TopRight, Font = new Font(Font, FontStyle.Bold), Text = value() };
            row.Controls.Add(v);
            row.Controls.Add(new Panel { Location = new Point(0, 29), Size = new Size(600, 1), BackColor = Line });
            Add(row);
            live.Add(() => v.Text = value());
        }

        Button Button_(string text, Action click, bool filled = false)
        {
            var b = new Button { Text = text, Size = new Size(260, 36), FlatStyle = FlatStyle.Flat, BackColor = filled ? Blue : Color.White, ForeColor = filled ? Color.White : Blue, Font = new Font(Font, FontStyle.Bold), Margin = new Padding(0, 8, 0, 0) };
            b.FlatAppearance.BorderColor = Blue;
            b.Click += (s, e) => click();
            Add(b);
            return b;
        }

        void Check(string text, bool value, Action<bool> set)
        {
            var c = new CheckBox { Text = text, Checked = value, AutoSize = true, Margin = new Padding(0, 8, 0, 0) };
            c.CheckedChanged += (s, e) => set(c.Checked);
            Add(c);
        }

        Button Small(string text, int width, Action click)
        {
            var b = new Button { Text = text, Size = new Size(width, 30), FlatStyle = FlatStyle.Flat, ForeColor = Blue, Margin = new Padding(4, 2, 0, 2) };
            b.FlatAppearance.BorderColor = Blue;
            b.Click += (s, e) => BeginInvoke(click);
            return b;
        }

        void Choose(string label, string key, int def, int[] values, string[] names, bool redraw = false)
        {
            Text_(label, 10, false, Grey);
            var box = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 260 };
            box.Items.AddRange(names);
            box.SelectedIndex = Math.Max(0, Array.IndexOf(values, Cfg.Num(key, def)));
            box.SelectedIndexChanged += (s, e) => { Cfg.Set(key, values[box.SelectedIndex]); if (redraw) BeginInvoke((Action)Render); };
            Add(box);
        }

        void Background_(Button b, Func<string> work)
        {
            b.Enabled = false;
            ThreadPool.QueueUserWorkItem(_ =>
            {
                var s = work();
                BeginInvoke((Action)(() => { MessageBox.Show(this, s, "Nova Connect"); Render(); }));
            });
        }

        static void Start(string target) { try { Process.Start(new ProcessStartInfo(target) { UseShellExecute = true }); } catch { } }

        void CombinePage()
        {
            Check("Combine connections (off unless you switch it on)", Combiner.Wanted, v => { Combiner.Set(v); BeginInvoke((Action)Render); });
            var status = Text_("", 11, true, Blue);
            Action paint = () => status.Text = Combiner.Status;
            paint();
            live.Add(paint);
            Text_("Many downloads together use all your links. One single download or TV channel still uses one. Browsers and apps that follow the Windows proxy setting take part; others do not. Extra speed needs links with their own internet: two links to the same router share one line.", 10, false, Grey);

            Text_("CONNECTIONS FOUND", 10, true, Blue);
            var found = Combiner.Wanted && Combiner.Links.Count > 0 ? Combiner.Links : Combiner.Adapters();
            foreach (var l in found)
            {
                var link = l;
                Watch(link.Name, () => !Combiner.Wanted ? "ready" : !link.Healthy ? "no internet" : Units.Traffic((long)link.Rate) + " · " + link.Active + " active · " + (link.Down / 1000000) + " MB · "
                    + link.Connections + " opened" + (link.Failed > 0 ? " · " + link.Failed + " FAILED" : ""));
            }
            if (found.Count < 2) Text_("Only " + found.Count + " found. Plug in a cable, another Wi-Fi adapter, or your phone with USB tethering.", 10, false, Grey);

            var extra = Wlan.Adapters().Skip(1).ToList();
            foreach (var a in extra)
            {
                var id = a.Id;
                var names = Wlan.Saved(id).Where(n => !n.Open).Select(n => n.Profile).ToList();
                var now = Wlan.Connection(id);
                Text_(a.Name + (now.Connected ? "  ·  on " + now.Profile : "  ·  not connected"), 10, true, Grey);
                if (names.Count == 0) { Text_("No saved network on this adapter yet: connect it once from the Windows Wi-Fi menu.", 10, false, Grey); continue; }
                names.Insert(0, "(leave to Windows)");
                var box = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 260 };
                box.Items.AddRange(names.ToArray());
                box.SelectedIndex = Math.Max(0, names.IndexOf(Cfg.Str("join_" + id)));
                box.SelectedIndexChanged += (s, e) =>
                {
                    Cfg.Set("join_" + id, box.SelectedIndex == 0 ? "" : names[box.SelectedIndex]);
                    if (box.SelectedIndex > 0) Wlan.Connect(names[box.SelectedIndex], id);
                };
                Add(box);
            }

            bool kept = Combiner.WifiKeptWithCable;
            Text_("Windows normally drops Wi-Fi when a cable is plugged in." + (kept ? " You have allowed both together." : ""), 10, false, Grey);
            // in the background: the approval window must not make Nova look frozen
            Button wifi = null;
            wifi = Button_(kept ? "Return to the Windows default" : "Allow Wi-Fi with cable (admin)", () =>
            {
                wifi.Enabled = false;
                ThreadPool.QueueUserWorkItem(_ => { Combiner.KeepWifiWithCable(!kept); BeginInvoke((Action)Render); });
            });
            Text_("Run the test once: the work is then shared by the speed of each line.", 10, false, Grey);
            Button test = null;
            test = Button_("Test: each line, then together", () => Background_(test, Combiner.Compare), true);
        }

        void Render()
        {
            live.Clear();
            body.SuspendLayout();
            foreach (var c in body.Controls.Cast<Control>().ToList()) c.Dispose();
            body.Controls.Clear();
            int i = Math.Max(0, nav.SelectedIndex);
            Head((i + 1).ToString("00") + "   " + Pages[i]);
            switch (i)
            {
                case 8:
                    CombinePage();
                    break;
                case 0:
                    homeNetwork = Engine.Network;
                    var title = Text_("", 22, true, Grey);
                    var name = Text_("", 18, true, Color.FromArgb(0x04, 0x0D, 0x12));
                    var mac = Text_("", 10, false, Grey);
                    Action paint = () => { title.Text = "●  " + Engine.Title.ToUpperInvariant(); title.ForeColor = ColorOf(Engine.State); name.Text = Engine.Network; mac.Text = Engine.Mac.Length > 0 ? "Router MAC  " + Engine.Mac : ""; };
                    paint();
                    live.Add(paint);
                    Watch("Router answer", () => Engine.Ms(Engine.Ping));
                    Watch("Internet answer", () => Engine.Ms(Engine.Internet));
                    Watch("Signal", () => Engine.Signal < 0 ? "-" : Engine.Signal + " %");
                    Watch("Traffic now", () => Units.Traffic(Engine.Rate));
                    Watch("Download", () => Units.Stored(Cfg.Str("down", "-")));
                    Watch("Upload", () => Units.Stored(Cfg.Str("up", "-")));
                    Watch("Internet location", () => Cfg.Str("locCountry", "-") + (Cfg.On("showPlace", true) ? ", " + Cfg.Str("locCity", "-") : ""));
                    Watch("Last switch", () => Cfg.Str("lastSwitch", "none yet"));
                    Watch("VPN", () => Engine.VpnOn() ? "On" : "Off");
                    Watch("Wi-Fi message", () => Wlan.LastError);
                    Button test = null;
                    test = Button_("Test now", () => Background_(test, Speed.Test), true);
                    Button_("Switch now", Engine.SwitchNow);
                    Button_(Engine.Paused ? "Resume monitoring" : "Pause monitoring", () => { Engine.TogglePause(); Render(); });
                    Text_("SAVED NETWORKS, " + (Rank.MyOrder ? "IN MY ORDER" : "BEST PERFORMANCE FIRST"), 10, true, Blue);
                    var skip = Cfg.List("never");
                    int rank = 1;
                    foreach (var n in Rank.Sort(Wlan.Saved()))
                    {
                        var state = n.Profile == Engine.Network ? "In use" : n.Open ? "Open: not used" : skip.Contains(n.Profile) ? "Never" : !n.Visible ? "Out of range" : n.Signal < 45 ? "Weak" : "Ready";
                        Text_("●  " + rank++ + "  " + n.Profile + "   ·   " + state, 10, false,
                            state == "In use" ? ColorOf(Engine.State) : state == "Ready" ? ColorOf(Level.Ok) : state == "Weak" ? ColorOf(Level.Weak) : ColorOf(Level.Paused));
                    }
                    break;
                case 1:
                    var order = Cfg.List("order");
                    var never = Cfg.List("never");
                    Choose("Choose the network by", "mode", 0, new[] { 0, 1 }, new[] { "Best performance", "My order" }, true);
                    var sorted = Rank.Sort(Wlan.Saved());
                    if (Rank.MyOrder && sorted.Count > 0)
                    {
                        bool added = order.RemoveAll(x => !sorted.Any(n => n.Profile == x)) > 0;
                        foreach (var n in sorted) if (!n.Open && !order.Contains(n.Profile)) { order.Add(n.Profile); added = true; }
                        if (added) Cfg.Set("order", string.Join("\n", order));
                    }
                    Text_(Rank.MyOrder ? "Use the arrows to set your order. Nova returns to a higher one after it has been in range for a minute."
                        : "Nova picks by signal and what it measured on each network before.", 10, false, Grey);
                    int num = 1;
                    foreach (var n in sorted)
                    {
                        var p = n.Profile;
                        var where = p == Engine.Network ? "in use" : n.Visible ? "signal " + n.Signal + " %" : "out of range";
                        var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
                        row.Controls.Add(new Label { Text = num++ + "  " + p + "   ·   " + (n.Open ? "open, never used" : where), AutoSize = false, Size = new Size(360, 34), TextAlign = ContentAlignment.MiddleLeft });
                        if (!n.Open)
                        {
                            row.Controls.Add(Small(never.Contains(p) ? "Never" : "Allowed", 90, () =>
                            {
                                if (!never.Remove(p)) never.Add(p);
                                Cfg.Set("never", string.Join("\n", never));
                                Render();
                            }));
                            if (Rank.MyOrder)
                                foreach (var step in new[] { -1, 1 })
                                    row.Controls.Add(Small(step < 0 ? "▲" : "▼", 44, () =>
                                    {
                                        int at = order.IndexOf(p), to = at + step;
                                        if (at < 0 || to < 0 || to >= order.Count) return;
                                        order[at] = order[to];
                                        order[to] = p;
                                        Cfg.Set("order", string.Join("\n", order));
                                        Render();
                                    }));
                        }
                        Add(row);
                    }
                    Button_("Scan again", () => { Wlan.Scan(); var t = new System.Windows.Forms.Timer { Interval = 3000 }; t.Tick += (s, e) => { t.Dispose(); Render(); }; t.Start(); });
                    if (Wlan.LastError.Length > 0) { Text_(Wlan.LastError, 10, true, ColorOf(Level.Down)); Button_("Open Location settings", () => Start("ms-settings:privacy-location")); }
                    break;
                case 2:
                    Choose("Check the router every", "checkMs", 500, new[] { 500, 1000, 2000 }, new[] { "0.5 s", "1 s", "2 s" });
                    Choose("Switch after", "misses", 2, new[] { 2, 3, 5 }, new[] { "2 missed checks", "3 missed checks", "5 missed checks" });
                    Choose("Hold before leaving a weak network", "holdS", 60, new[] { 30, 60, 180 }, new[] { "30 s", "60 s", "3 min" });
                    Check("Move when the signal is weak", Cfg.On("weakSwitch", true), v => Cfg.Set("weakSwitch", v));
                    Check("Prepare backup when the signal is low", Cfg.On("prepare", true), v => Cfg.Set("prepare", v));
                    break;
                case 3:
                    Watch("Download", () => Units.Stored(Cfg.Str("down", "-")));
                    Watch("Upload", () => Units.Stored(Cfg.Str("up", "-")));
                    Choose("Show speed in", "unit", 0, new[] { 0, 1, 2 }, Units.Names, true);
                    Watch("Tested", () => Cfg.Str("speedAt", "never"));
                    Watch("Internet delay", () => Engine.Ms(Engine.Internet));
                    Watch("Delay variation", () => Engine.Variation);
                    Watch("Lost requests", () => Engine.LostPercent);
                    Watch("Lost router checks", () => Engine.Lost + " of " + Engine.Checks);
                    Watch("Public IP address", () => Cfg.Str("locIp", "-"));
                    Watch("Country", () => Cfg.Str("locCountry", "-"));
                    if (Cfg.On("showPlace", true))
                    {
                        Watch("City (approximate)", () => Cfg.Str("locCity", "-"));
                        Watch("Provider", () => Cfg.Str("locIsp", "-"));
                    }
                    Watch("Seen through VPN", () => Engine.VpnOn() ? "Yes" : "No");
                    Button run = null;
                    run = Button_("Run speed test", () => Background_(run, Speed.Test), true);
                    Choose("Automatic test when idle", "speedHours", 6, new[] { 0, 6, 24 }, new[] { "Off", "Every 6 h", "Once a day" });
                    Choose("Data limit per test", "dataMb", 25, new[] { 10, 25, 50 }, new[] { "10 MB", "25 MB", "50 MB" });
                    Check("Show city and provider", Cfg.On("showPlace", true), v => { Cfg.Set("showPlace", v); BeginInvoke((Action)Render); });
                    Check("Warn if the location changes", Cfg.On("warnPlace", true), v => Cfg.Set("warnPlace", v));
                    break;
                case 4:
                    Check("Start with Windows, hidden next to the clock", Autostart, v => Autostart = v);
                    Text_("Nova restarts by itself if it stops or freezes. It stays closed only when you choose Exit. A pause ends after 1 hour.", 10, false, Grey);
                    Check("Sound on failure", Cfg.On("sound", false), v => Cfg.Set("sound", v));
                    Text_("The lamp next to the clock: green connected, amber weak or switching, red no internet, grey paused. If it is hidden, drag it from the ^ list onto the taskbar.", 10, false, Grey);
                    Text_("Windows 11 needs Location on, and 'Let desktop apps access your location', to list Wi-Fi networks.", 10, false, Grey);
                    Button_("Open Location settings", () => Start("ms-settings:privacy-location"));
                    break;
                case 5:
                    Button_("Save full report (text)", () => SaveReport(), true);
                    Button_("Open the history folder (CSV for Excel)", () => Start(App.Home));
                    Button_("Back up everything (password)", () => Backup.BackupScreen(this));
                    Button_("Restore a backup", () => { if (Backup.RestoreScreen(this)) Render(); });
                    var list = new ListBox { Size = new Size(600, 260), Margin = new Padding(0, 10, 0, 0), HorizontalScrollbar = true };
                    foreach (var s in Enumerable.Reverse(Logs.Tail(Logs.Events, 100))) list.Items.Add(s.Replace(",", "  "));
                    Add(list);
                    break;
                case 6:
                    Text_("Claude writes a request into your private GitHub repository. You click Allow or Deny. No answer means No. It switches off after 24 hours. It cannot change settings or switch networks; names and addresses are hidden.", 10, false, Grey);
                    Text_("Repository (private)", 10, true, Blue);
                    var repo = new TextBox { Width = 400, Text = Connector.Repo };
                    Add(repo);
                    Text_("GitHub key (Contents: read and write)", 10, true, Blue);
                    var key = new TextBox { Width = 400, UseSystemPasswordChar = true, Text = Connector.Token };
                    Add(key);
                    Button save = null;
                    save = Button_("Save and check", () => { Cfg.Set("tcRepo", repo.Text.Trim()); Connector.Token = key.Text; Background_(save, Connector.Check); });
                    Button_(Connector.On ? "Switch connector off" : "Switch connector on for 24 hours", () =>
                    {
                        if (!Connector.On && Connector.Token.Length < 10) { MessageBox.Show(this, "Paste the GitHub key and save first", "Nova Connect"); return; }
                        Connector.SetOn(!Connector.On);
                        Render();
                    }, true);
                    Watch("Status", () => Connector.On ? Cfg.Str("tcStatus", "On") : "Off");
                    break;
                case 7:
                    Watch("This build", () => App.Build.ToString());
                    Watch("Status", () => Updater.Status);
                    Text_("Checked every hour, with a reminder every hour until installed. Each download is verified (signed checksum, SHA-256) before it can be installed.", 10, false, Grey);
                    if (Updater.Ready != null) Button_("Install build " + Cfg.Num("updBuild", 0), () => { if (Updater.Install()) { Keep.Hold(TimeSpan.FromMinutes(3)); Combiner.Shutdown(); quitting = true; tray.Visible = false; Context.ExitThread(); } }, true);
                    Button check = null;
                    check = Button_("Check now", () => Background_(check, Updater.Check));
                    Text_("Designed by A.HAMROUNI", 9, false, Grey);
                    break;
            }
            body.ResumeLayout();
        }

        void SaveReport()
        {
            using (var d = new SaveFileDialog { FileName = "NovaConnect-report-" + DateTime.Now.ToString("yyyy-MM-dd-HHmm") + ".txt", Filter = "Text file|*.txt" })
                if (d.ShowDialog(this) == DialogResult.OK)
                {
                    File.WriteAllText(d.FileName, Logs.Report(false), System.Text.Encoding.UTF8);
                    try { Process.Start("explorer.exe", "/select,\"" + d.FileName + "\""); } catch { }
                }
        }
    }
}
