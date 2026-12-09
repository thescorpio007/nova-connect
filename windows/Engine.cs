using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace NovaConnect
{
    enum Level { Ok, Weak, Down, Paused }

    /// <summary>The watcher: pings the router every half second, checks real internet, switches after 2 misses.</summary>
    static class Engine
    {
        public static volatile Level State = Level.Paused;
        public static volatile string Title = "Starting";
        public static volatile string Network = "";
        public static volatile int Ping = -1, Internet = -1, Signal = -1, Lost = 0, Checks = 0;
        public static long Rate;
        static volatile bool switchNow;
        static volatile int netFails;

        public static void SwitchNow() { switchNow = true; }

        static readonly Queue<int> window = new Queue<int>();
        static int afterLeft;
        static bool inFailure;
        static DateTime soundAt = DateTime.MinValue;

        /// <summary>Keeps the last 60 internet checks (-1 = lost).</summary>
        static void Quality(int ms) { lock (window) { window.Enqueue(ms); while (window.Count > 60) window.Dequeue(); } }

        public static string Variation
        {
            get
            {
                lock (window)
                {
                    var ok = window.Where(v => v >= 0).ToList();
                    if (ok.Count < 2) return "-";
                    return (int)ok.Skip(1).Select((v, i) => (double)Math.Abs(v - ok[i])).Average() + " ms";
                }
            }
        }

        public static string LostPercent
        {
            get { lock (window) return window.Count == 0 ? "-" : window.Count(v => v < 0) * 100 / window.Count + " %"; }
        }

        /// <summary>About 5 minutes of checks are held back; after a failure the next 3 minutes are written too.</summary>
        static void Record(string line)
        {
            if (afterLeft > 0)
            {
                Logs.Append(Logs.Details, null, line);
                if (--afterLeft == 0) Logs.Append(Logs.Details, null, "--- end");
                return;
            }
            Recent.Enqueue(line);
            while (Recent.Count > 600) Recent.Dequeue();
        }

        static void Alarm()
        {
            if (!Cfg.On("sound", false) || (DateTime.Now - soundAt).TotalSeconds < 30) return;
            soundAt = DateTime.Now;
            try { System.Media.SystemSounds.Exclamation.Play(); } catch { }
        }
        public static bool Paused { get { return Cfg.On("paused", false); } }

        public static void TogglePause()
        {
            Cfg.Set("paused", !Paused);
            Logs.Event(Paused ? "paused" : "resumed", Network, "by user");
        }

        public static string Ms(int v) { return v < 0 ? "-" : v + " ms"; }

        public static string StatusText()
        {
            return "State: " + Title + (Network.Length > 0 ? " · " + Network : "")
                + "\r\nSignal: " + (Signal < 0 ? "-" : Signal + " %")
                + "\r\nRouter: " + Ms(Ping) + " · Internet: " + Ms(Internet)
                + "\r\nLost checks: " + Lost + " of " + Checks
                + "\r\nVPN: " + (VpnOn() ? "on" : "off")
                + "\r\nLast switch: " + Cfg.Str("lastSwitch", "none yet")
                + (Wlan.LastError.Length > 0 ? "\r\nLast Wi-Fi message: " + Wlan.LastError : "");
        }

        static IEnumerable<NetworkInterface> Up()
        {
            return NetworkInterface.GetAllNetworkInterfaces().Where(n => n.OperationalStatus == OperationalStatus.Up
                && n.NetworkInterfaceType != NetworkInterfaceType.Loopback);
        }

        public static bool VpnOn()
        {
            return Up().Any(n => n.NetworkInterfaceType == NetworkInterfaceType.Ppp || n.NetworkInterfaceType == NetworkInterfaceType.Tunnel && n.GetIPProperties().GatewayAddresses.Count > 0
                || System.Text.RegularExpressions.Regex.IsMatch(n.Description, "VPN|TAP-Windows|Wintun|WireGuard|Fortinet|AnyConnect", System.Text.RegularExpressions.RegexOptions.IgnoreCase));
        }

        static IPAddress Gateway(NetworkInterfaceType type)
        {
            foreach (var n in Up().Where(x => x.NetworkInterfaceType == type))
                foreach (var g in n.GetIPProperties().GatewayAddresses)
                    if (g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)) return g.Address;
            return null;
        }

        public static int PingRouter()
        {
            var g = Gateway(NetworkInterfaceType.Wireless80211);
            if (g == null) return -1;
            try
            {
                using (var p = new Ping())
                {
                    var r = p.Send(g, 800);
                    return r.Status == IPStatus.Success ? (int)Math.Max(1, r.RoundtripTime) : -1;
                }
            }
            catch { return -1; }
        }

        static readonly string[] Probes = { "https://www.google.com/generate_204", "https://cp.cloudflare.com/generate_204" };

        public static int CheckInternet()
        {
            foreach (var u in Probes)
            {
                try
                {
                    var sw = System.Diagnostics.Stopwatch.StartNew();
                    var q = (HttpWebRequest)WebRequest.Create(u);
                    q.Timeout = 2500;
                    q.KeepAlive = false;
                    q.AllowAutoRedirect = false;
                    using (var r = (HttpWebResponse)q.GetResponse())
                        if (r.StatusCode == HttpStatusCode.NoContent) return (int)sw.ElapsedMilliseconds;
                }
                catch { }
            }
            return -1;
        }

        public static void Start()
        {
            Logs.Event("start", "", "monitoring started, build " + App.Build);
            new Thread(Loop) { IsBackground = true }.Start();
            new Thread(InternetLoop) { IsBackground = true }.Start();
        }

        static void InternetLoop()
        {
            while (true)
            {
                try
                {
                    if (!Paused && NetworkInterface.GetIsNetworkAvailable())
                    {
                        int ms = CheckInternet();
                        Internet = ms;
                        Quality(ms);
                        netFails = ms < 0 ? netFails + 1 : 0;
                        if (ms >= 0) { mNet += ms; mNetN++; }
                    }
                    else { netFails = 0; Internet = -1; }
                    Updater.Maybe();
                    Speed.Maybe();
                    Speed.WatchPlace();
                    Connector.Maybe();
                }
                catch (Exception e) { Logs.Event("error", Network, e.Message); }
                Thread.Sleep(netFails > 0 ? 1000 : 5000);
            }
        }

        static int gwFails;
        static bool gwAnswered;
        static string gwName = "";
        static DateTime lastSwitch = DateTime.MinValue, quietUntil = DateTime.MinValue, lastScan = DateTime.MinValue;
        static DateTime? downSince;
        static readonly Dictionary<string, DateTime> Bad = new Dictionary<string, DateTime>();
        static readonly Queue<string> Recent = new Queue<string>();
        static readonly List<DateTime> Switches = new List<DateTime>();
        static int mChecks, mLost, mPing, mPingN, mNet, mNetN, mSig, mSigN;
        static DateTime minute = DateTime.Now, rateAt = DateTime.MinValue;
        static long rateBytes, minRx, minTx;

        static void Traffic(out long rx, out long tx)
        {
            rx = 0; tx = 0;
            foreach (var n in Up().Where(x => x.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 || x.NetworkInterfaceType == NetworkInterfaceType.Ethernet))
            {
                var s = n.GetIPv4Statistics();
                rx += s.BytesReceived;
                tx += s.BytesSent;
            }
        }

        static void Loop()
        {
            Traffic(out minRx, out minTx);
            while (true)
            {
                var t0 = DateTime.Now;
                try { Tick(); }
                catch (Exception e) { Logs.Event("error", Network, e.Message); Thread.Sleep(3000); }
                var wait = Cfg.Num("checkMs", 500) - (int)(DateTime.Now - t0).TotalMilliseconds;
                Thread.Sleep(Math.Max(50, wait));
            }
        }

        static void Show(Level l, string title, string network) { State = l; Title = title; Network = network; }

        static void Tick()
        {
            var now = DateTime.Now;
            if ((now - rateAt).TotalSeconds >= 2)
            {
                long rx, tx; Traffic(out rx, out tx);
                if (rateAt != DateTime.MinValue) Rate = Math.Max(0, (long)((rx + tx - rateBytes) / (now - rateAt).TotalSeconds));
                rateAt = now;
                rateBytes = rx + tx;
            }
            if ((now - minute).TotalSeconds >= 60) Minute(now);
            if (Paused) { Show(Level.Paused, "Paused", Network); switchNow = false; Thread.Sleep(1000); return; }

            var cur = Wlan.Connection();
            bool cable = Gateway(NetworkInterfaceType.Ethernet) != null;
            if (!cur.Connected)
            {
                if (cable) { Show(netFails >= 2 ? Level.Down : Level.Ok, netFails >= 2 ? "No internet on cable" : "Wired connection", "Ethernet"); Thread.Sleep(1000); return; }
                if (downSince == null) { downSince = now; Logs.Event("drop", Network, "Wi-Fi disconnected"); Dump("Wi-Fi disconnected"); Alarm(); }
                Record(Logs.Now + " not connected");
                Show(Level.Down, "Not connected", Network);
                Signal = -1; Ping = -1;
                if (switchNow || (now - downSince.Value).TotalSeconds >= 2.5) { switchNow = false; SwitchBest("not connected", true); }
                return;
            }
            downSince = null;
            var name = cur.Profile;
            Logs.Remember(name);
            if (name != gwName) { gwName = name; gwFails = 0; gwAnswered = false; netFails = 0; Lost = 0; Checks = 0; }
            Signal = cur.Signal;
            mSig += cur.Signal; mSigN++;
            int ping = PingRouter();
            Ping = ping;
            Checks++; mChecks++;
            if (ping >= 0) { gwAnswered = true; gwFails = 0; mPing += ping; mPingN++; }
            else if (gwAnswered) { gwFails++; Lost++; mLost++; }
            Record(Logs.Now + " " + name + " signal " + cur.Signal + "% router " + Ms(ping) + " internet " + Ms(Internet));

            int misses = Cfg.Num("misses", 2);
            bool routerDown = gwFails >= misses, netDown = netFails >= misses;
            if (routerDown || netDown) Show(Level.Down, routerDown ? "Router not answering" : "No internet", name);
            else if (cur.Signal < 45 || gwFails > 0 || netFails > 0) Show(Level.Weak, "Weak connection", name);
            else Show(Level.Ok, "Connected", name);

            if (!routerDown && !netDown) inFailure = false;
            else if (!inFailure)
            {
                inFailure = true;
                var why = routerDown ? "router stopped answering" : "no internet";
                Logs.Event("failure", name, why);
                Dump(why);
                Alarm();
            }

            if (switchNow) { switchNow = false; SwitchBest("asked by you", true); return; }
            if (routerDown || netDown)
            {
                if ((now - lastSwitch).TotalSeconds > 8) SwitchBest(routerDown ? "router stopped answering" : "no internet", true);
            }
            else if (cur.Signal < 35 && (now - lastSwitch).TotalSeconds > Cfg.Num("holdS", 60) && Cfg.On("weakSwitch", true))
                SwitchBest("weak signal " + cur.Signal + "%", false);
            else if (cur.Signal < 50 && (now - lastScan).TotalSeconds > 30 && Cfg.On("prepare", true)) { lastScan = now; Wlan.Scan(); }
        }

        static int Score(Wlan.Network n, List<string> order)
        {
            int p = order.IndexOf(n.Profile);
            return n.Signal + (p >= 0 ? Math.Max(0, 60 - p * 15) : 0);
        }

        static void SwitchBest(string reason, bool failure)
        {
            var now = DateTime.Now;
            bool asked = reason.StartsWith("asked");
            if (now < quietUntil && !asked) return;
            if ((now - lastScan).TotalSeconds > 10) { lastScan = now; Wlan.Scan(); }
            var order = Cfg.List("order");
            var off = Cfg.List("never");
            var connected = Wlan.Connection();
            Wlan.Network best = null;
            int current = int.MinValue;
            foreach (var n in Wlan.Saved())
            {
                Logs.Remember(n.Profile);
                if (connected.Connected && n.Profile == connected.Profile) { current = Score(n, order); continue; }
                if (!n.Visible || n.Signal < 25 || off.Contains(n.Profile)) continue;
                DateTime b;
                if (Bad.TryGetValue(n.Profile, out b) && (now - b).TotalSeconds < 120) continue;
                if (best == null || Score(n, order) > Score(best, order)) best = n;
            }
            if (best == null) { quietUntil = now.AddSeconds(5); return; }
            if (!failure && (best.Signal < 55 || Score(best, order) < current + 20)) { lastSwitch = now; return; }

            var from = Network;
            if (failure && from.Length > 0 && !asked) { Bad[from] = now; }
            Show(Level.Weak, "Switching", best.Profile);
            var sw = System.Diagnostics.Stopwatch.StartNew();
            bool ok = false;
            if (Wlan.Connect(best.Profile))
                while (sw.ElapsedMilliseconds < 8000)
                {
                    Thread.Sleep(250);
                    var c = Wlan.Connection();
                    if (c.Connected && c.Profile == best.Profile && Gateway(NetworkInterfaceType.Wireless80211) != null) { ok = true; break; }
                }
            lastSwitch = DateTime.Now;
            gwFails = 0;
            netFails = 0;
            if (ok)
            {
                var secs = (sw.ElapsedMilliseconds / 1000.0).ToString("0.0", CultureInfo.InvariantCulture);
                Cfg.Set("lastSwitch", secs + " s, " + DateTime.Now.ToString("MM-dd HH:mm"));
                Logs.Event("switch", best.Profile, "from " + from + " · " + reason + " · " + sw.ElapsedMilliseconds + " ms");
            }
            else
            {
                Bad[best.Profile] = lastSwitch;
                Logs.Event("switch-failed", best.Profile, "from " + from + " · " + reason);
            }
            Switches.Add(lastSwitch);
            Switches.RemoveAll(x => (lastSwitch - x).TotalSeconds > 120);
            if (Switches.Count >= 4)
            {
                quietUntil = lastSwitch.AddSeconds(60);
                Switches.Clear();
                Logs.Event("pause-switching", Network, "4 switches in 2 minutes, waiting 60 s");
            }
        }

        static void Dump(string why)
        {
            Logs.Append(Logs.Details, null, "--- " + Logs.Now + " " + why);
            foreach (var s in Recent) Logs.Append(Logs.Details, null, s);
            Recent.Clear();
            afterLeft = 360;
        }

        static void Minute(DateTime now)
        {
            long rx, tx; Traffic(out rx, out tx);
            if (mChecks > 0)
                Logs.Append(Logs.Minutes, "time,network,signal_percent,router_ms,internet_ms,checks,lost,received_kb,sent_kb",
                    Logs.Now + "," + Logs.Csv(Network) + "," + (mSigN > 0 ? (mSig / mSigN).ToString() : "") + "," + (mPingN > 0 ? (mPing / mPingN).ToString() : "") + ","
                    + (mNetN > 0 ? (mNet / mNetN).ToString() : "") + "," + mChecks + "," + mLost + "," + Math.Max(0, rx - minRx) / 1024 + "," + Math.Max(0, tx - minTx) / 1024);
            mChecks = mLost = mPing = mPingN = mNet = mNetN = mSig = mSigN = 0;
            minRx = rx; minTx = tx;
            minute = now;
        }
    }

    static class Speed
    {
        static int busy;
        static DateTime placeAt = DateTime.MinValue;
        /// <summary>Set when the internet location changes; the tray shows it once.</summary>
        public static volatile string Warning;

        /// <summary>With the warning on, the location is looked up every 30 minutes.</summary>
        public static void WatchPlace()
        {
            if (!Cfg.On("warnPlace", true) || Engine.State != Level.Ok || (DateTime.Now - placeAt).TotalMinutes < 30) return;
            placeAt = DateTime.Now;
            ThreadPool.QueueUserWorkItem(_ => { try { Location(); } catch { } });
        }

        public static void Location()
        {
            string body;
            using (var w = new WebClient { Encoding = Encoding.UTF8 })
            {
                w.Headers["User-Agent"] = "NovaConnect";
                body = w.DownloadString("https://ipwho.is/");
            }
            var o = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(body);
            if (o.ContainsKey("success") && !(bool)o["success"]) throw new Exception("location service refused");
            Func<IDictionary<string, object>, string, string> get = (d, k) => d != null && d.ContainsKey(k) && d[k] != null ? d[k].ToString() : "";
            var old = Cfg.Str("locCountry");
            var country = get(o, "country");
            Cfg.Set("locIp", get(o, "ip"));
            Cfg.Set("locCountry", country);
            Cfg.Set("locCity", get(o, "city"));
            Cfg.Set("locIsp", get(o.ContainsKey("connection") ? o["connection"] as Dictionary<string, object> : null, "isp"));
            if (old.Length > 0 && old != country)
            {
                Logs.Event("location", Engine.Network, "internet location changed from " + old + " to " + country);
                if (Cfg.On("warnPlace", true)) Warning = old + " to " + country;
            }
        }

        public static string Test()
        {
            if (Interlocked.Exchange(ref busy, 1) == 1) return "A test is already running";
            try
            {
                try { Location(); } catch (Exception e) { Logs.Event("error", "", "location: " + e.Message); }
                var q = (HttpWebRequest)WebRequest.Create("https://speed.cloudflare.com/__down?bytes=" + Cfg.Num("dataMb", 25) * 800000L);
                q.UserAgent = "NovaConnect";
                q.Timeout = 15000;
                long bytes = 0;
                var sw = System.Diagnostics.Stopwatch.StartNew();
                var buf = new byte[65536];
                using (var r = q.GetResponse())
                using (var s = r.GetResponseStream())
                {
                    int n;
                    while ((n = s.Read(buf, 0, buf.Length)) > 0) { bytes += n; if (sw.ElapsedMilliseconds > 8000) break; }
                }
                double down = bytes * 8.0 / Math.Max(1, sw.ElapsedMilliseconds) / 1000.0;
                int size = (int)Math.Max(500000, Math.Min(Cfg.Num("dataMb", 25) * 200000.0, down * 1000000 / 8 * 2));
                var u = (HttpWebRequest)WebRequest.Create("https://speed.cloudflare.com/__up");
                u.UserAgent = "NovaConnect";
                u.Method = "POST";
                u.ContentLength = size;
                u.Timeout = 30000;
                u.AllowWriteStreamBuffering = false;
                sw.Restart();
                using (var s = u.GetRequestStream())
                    for (int sent = 0; sent < size; sent += buf.Length) s.Write(buf, 0, Math.Min(buf.Length, size - sent));
                using (u.GetResponse()) { }
                double up = size * 8.0 / Math.Max(1, sw.ElapsedMilliseconds) / 1000.0;
                var d = down.ToString("0.0", CultureInfo.InvariantCulture);
                var p = up.ToString("0.0", CultureInfo.InvariantCulture);
                Cfg.Set("down", d); Cfg.Set("up", p); Cfg.Set("speedAt", Logs.Now);
                Logs.Append(Logs.Speed, "time,network,download_mbps,upload_mbps,internet_ms,ip,city,country,provider",
                    Logs.Now + "," + Logs.Csv(Engine.Network) + "," + d + "," + p + "," + (Engine.Internet < 0 ? "" : Engine.Internet.ToString()) + ","
                    + Cfg.Str("locIp") + "," + Logs.Csv(Cfg.Str("locCity")) + "," + Logs.Csv(Cfg.Str("locCountry")) + "," + Logs.Csv(Cfg.Str("locIsp")));
                return "Download " + d + " Mbps · Upload " + p + " Mbps";
            }
            catch (Exception e)
            {
                Logs.Event("error", Engine.Network, "speed test: " + e.Message);
                return "Speed test failed: " + e.Message;
            }
            finally
            {
                Cfg.Set("speedTried", DateTime.UtcNow.Ticks);
                busy = 0;
            }
        }

        public static void Maybe()
        {
            int hours = Cfg.Num("speedHours", 6);
            if (hours <= 0 || Engine.State != Level.Ok || Engine.Rate > 50000) return;
            if (DateTime.UtcNow.Ticks - Cfg.Long("speedTried") < TimeSpan.FromHours(hours).Ticks) return;
            Cfg.Set("speedTried", DateTime.UtcNow.Ticks);
            ThreadPool.QueueUserWorkItem(_ => Test());
        }
    }
}
