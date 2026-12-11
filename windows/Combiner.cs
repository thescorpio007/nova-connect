using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.Win32;

namespace NovaConnect
{
    /// <summary>"Combine connections": off until you switch it on. Needs two or more working connections.</summary>
    static class Combiner
    {
        const int Port = 47810;
        static readonly object Gate = new object();
        static List<Link> links = new List<Link>();
        static readonly ShareProxy proxy = new ShareProxy(() => { lock (Gate) return links.ToList(); });
        static volatile bool stopped, active;
        static bool guarded;
        static DateTime healthAt = DateTime.MinValue, joinAt = DateTime.MinValue, holdUntil = DateTime.MinValue;
        static readonly AutoResetEvent wake = new AutoResetEvent(false);
        public static volatile string Status = "Off";

        public static bool Wanted { get { return Cfg.On("combine", false); } }
        public static bool Active { get { return active; } }
        public static List<Link> Links { get { lock (Gate) return links.ToList(); } }

        public static void Set(bool on)
        {
            Cfg.Set("combine", on);
            Logs.Event("combine", "", on ? "switched on" : "switched off");
            healthAt = DateTime.MinValue;
            wake.Set();
        }

        public static void Start()
        {
            SystemProxy.Restore();   // left over from a crash or a power cut
            SystemEvents.SessionEnding += (s, e) => { holdUntil = DateTime.Now.AddSeconds(60); Release(); };
            NetworkChange.NetworkAddressChanged += (s, e) => wake.Set();
            new Thread(() =>
            {
                while (!stopped)
                {
                    try { Pass(); }
                    catch (Exception e) { Status = "Problem: " + e.Message; Logs.Event("error", "", "combine: " + e.Message); Release(); }
                    wake.WaitOne(2000);
                }
            }) { IsBackground = true }.Start();
        }

        public static void Shutdown() { stopped = true; wake.Set(); Release(); }

        /// <summary>Back to the normal Windows route.</summary>
        public static void Release()
        {
            lock (proxy)
            {
                SystemProxy.Restore();
                proxy.Stop();
                if (active) WebRequest.DefaultWebProxy = WebRequest.GetSystemWebProxy();
                active = false;
            }
        }

        /// <summary>Real network adapters with a router: Wi-Fi, cable, or a phone tethered by USB.</summary>
        public static List<Link> Adapters()
        {
            var found = new List<Link>();
            foreach (var n in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (n.OperationalStatus != OperationalStatus.Up) continue;
                if (n.NetworkInterfaceType != NetworkInterfaceType.Wireless80211 && n.NetworkInterfaceType != NetworkInterfaceType.Ethernet) continue;
                if (Regex.IsMatch(n.Description + " " + n.Name, "VPN|TAP-|Wintun|WireGuard|Fortinet|AnyConnect|VirtualBox|VMware|Hyper-V Virtual|vEthernet|Virtual Adapter|Wi-Fi Direct|Bluetooth", RegexOptions.IgnoreCase)) continue;
                var p = n.GetIPProperties();
                var ip = p.UnicastAddresses.FirstOrDefault(a => a.Address.AddressFamily == AddressFamily.InterNetwork && !a.Address.ToString().StartsWith("169.254."));
                if (ip == null || !p.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any))) continue;
                found.Add(new Link { Id = n.Id, Name = n.Name, Address = ip.Address, Index = p.GetIPv4Properties().Index });
            }
            return found;
        }

        static void Refresh()
        {
            var now = Adapters();
            // an adapter on a network without a password is never used unless you chose it
            foreach (var w in Wlan.Adapters())
            {
                var c = Wlan.Connection(w.Id);
                if (c.Connected && c.Open && c.Profile != Cfg.Str("openOk"))
                    now.RemoveAll(l => l.Id.Equals(w.Id.ToString("B"), StringComparison.OrdinalIgnoreCase));
            }
            lock (Gate)
            {
                links = now.Select(x =>
                {
                    var old = links.FirstOrDefault(o => o.Id == x.Id && o.Address.Equals(x.Address));
                    if (old == null) { healthAt = DateTime.MinValue; x.Capacity = Cfg.Long("cap_" + x.Id); return x; }
                    old.Name = x.Name;
                    old.Index = x.Index;
                    return old;
                }).ToList();
            }
        }

        /// <summary>A link counts only when the internet answers through it.</summary>
        static void Health()
        {
            if ((DateTime.Now - healthAt).TotalSeconds < 10) return;
            healthAt = DateTime.Now;
            Task.WaitAll(Links.Select(l => Task.Run(async () =>
            {
                var c = await ShareProxy.Try(IPAddress.Parse("1.1.1.1"), 443, l) ?? await ShareProxy.Try(IPAddress.Parse("8.8.8.8"), 443, l);
                l.Healthy = c != null;
                if (c != null) c.Close();
            })).ToArray(), 12000);
        }

        /// <summary>Keeps each extra Wi-Fi adapter on the network you gave it.</summary>
        static void Rejoin()
        {
            if ((DateTime.Now - joinAt).TotalSeconds < 15) return;
            joinAt = DateTime.Now;
            foreach (var w in Wlan.Adapters().Skip(1))
            {
                var want = Cfg.Str("join_" + w.Id);
                if (want.Length == 0 || Wlan.Connection(w.Id).Connected) continue;
                var n = Wlan.Saved(w.Id).FirstOrDefault(x => x.Profile == want);
                if (n != null && n.Visible && !n.Open) Wlan.Connect(want, w.Id);
            }
        }

        static void Pass()
        {
            if (DateTime.Now < holdUntil) return;
            if (!Wanted) { if (active) Release(); Status = "Off"; return; }
            Refresh();
            Rejoin();
            if (Engine.VpnOn()) { Release(); Status = "Waiting: a VPN is on. Combining would bypass it, so it is paused."; return; }
            Health();
            var good = Links.Where(l => l.Usable).ToList();
            foreach (var l in Links)
            {
                long total = Interlocked.Read(ref l.Down);
                long beat = Math.Max(0, total - l.LastBytes) / 2;
                l.LastBytes = total;
                l.Rate = Math.Max(beat, l.Rate * 0.95);
            }
            if (good.Count < 2) { Release(); Status = "Waiting: needs 2 working connections, found " + good.Count + "."; return; }
            lock (proxy)
            {
                if (stopped) return;
                proxy.Start(Port);
                var why = SystemProxy.Use(proxy.Port);
                if (why != null) { proxy.Stop(); active = false; Status = "Not started: " + why + "."; return; }
                if (!active)
                {
                    active = true;
                    WebRequest.DefaultWebProxy = null;   // Nova's own checks keep going directly
                    Logs.Event("combine", "", "sharing over " + string.Join(" + ", good.Select(l => l.Name).ToArray()));
                    Guard();
                }
            }
            Status = "On: sharing connections over " + good.Count + " links.";
        }

        /// <summary>A second small process that puts the proxy setting back if Nova is ever ended by force.</summary>
        static void Guard()
        {
            if (guarded) return;
            guarded = true;
            try { Process.Start(new ProcessStartInfo(System.Windows.Forms.Application.ExecutablePath, "--guard " + Process.GetCurrentProcess().Id) { UseShellExecute = false }); }
            catch (Exception e) { Logs.Event("error", "", "combine guard: " + e.Message); }
        }

        static long Download(Link link, int port, long limit, int ms)
        {
            long total = 0;
            var sw = Stopwatch.StartNew();
            var tasks = Enumerable.Range(0, 4).Select(i => Task.Factory.StartNew(() =>
            {
                try
                {
                    var q = (HttpWebRequest)WebRequest.Create("https://speed.cloudflare.com/__down?bytes=" + limit / 4);
                    q.UserAgent = "NovaConnect";
                    q.Timeout = 10000;
                    q.ReadWriteTimeout = 10000;
                    q.KeepAlive = false;
                    q.ConnectionGroupName = "share" + port + (link == null ? "all" : link.Id) + i;
                    q.ServicePoint.ConnectionLimit = 16;
                    q.Proxy = link == null ? new WebProxy("127.0.0.1", port) : null;
                    if (link != null) q.ServicePoint.BindIPEndPointDelegate = (sp, remote, retry) => retry < 2 ? new IPEndPoint(link.Address, 0) : null;
                    using (var r = q.GetResponse())
                    using (var s = r.GetResponseStream())
                    {
                        var buf = new byte[65536];
                        int n;
                        while ((n = s.Read(buf, 0, buf.Length)) > 0) { Interlocked.Add(ref total, n); if (sw.ElapsedMilliseconds > ms) break; }
                    }
                }
                catch { }
            }, TaskCreationOptions.LongRunning)).ToArray();
            Task.WaitAll(tasks);
            if (link != null) ServicePointManager.FindServicePoint(new Uri("https://speed.cloudflare.com/"), new WebProxy()).BindIPEndPointDelegate = null;
            return total * 1000 / Math.Max(1, sw.ElapsedMilliseconds);
        }

        /// <summary>Each link alone, then all together.</summary>
        public static string Compare()
        {
            if (!active) return "Combining is not running: " + Status;
            long limit = Cfg.Num("dataMb", 25) * 1000000L;
            var s = new StringBuilder("4 downloads at once, up to " + Cfg.Num("dataMb", 25) + " MB per line of this list:\r\n\r\n");
            foreach (var l in Links.Where(x => x.Usable))
            {
                long speed = Download(l, proxy.Port, limit, 8000);
                if (speed > 0) { l.Capacity = speed; Cfg.Set("cap_" + l.Id, speed); }   // used to share the work
                s.AppendLine(l.Name + " alone:  " + (speed > 0 ? Units.Traffic(speed) : "failed"));
            }
            s.AppendLine().AppendLine("All together:  " + Units.Traffic(Download(null, proxy.Port, limit * 2, 8000)));
            s.AppendLine().AppendLine("The sharing now follows these speeds.").AppendLine("If \"together\" is no higher than the best line alone, your links share one internet line.");
            var text = s.ToString();
            Logs.Event("combine", "", "test: " + text.Replace("\r\n", " | "));
            return text;
        }

        // ---------------------------------------------------------------- cable and Wi-Fi together

        const string Policy = @"SOFTWARE\Policies\Microsoft\Windows\WcmSvc\GroupPolicy";

        public static bool WifiKeptWithCable
        {
            get
            {
                using (var root = RegistryKey.OpenBaseKey(RegistryHive.LocalMachine, Environment.Is64BitOperatingSystem ? RegistryView.Registry64 : RegistryView.Default))
                using (var k = root.OpenSubKey(Policy))
                    return k != null && Equals(k.GetValue("fMinimizeConnections"), 0);
            }
        }

        /// <summary>Windows drops Wi-Fi when a cable is in. This changes that; Windows asks for administrator approval.</summary>
        public static void KeepWifiWithCable(bool keep)
        {
            var args = keep ? "add \"HKLM\\" + Policy + "\" /v fMinimizeConnections /t REG_DWORD /d 0 /f"
                : "delete \"HKLM\\" + Policy + "\" /v fMinimizeConnections /f";
            if (Environment.Is64BitOperatingSystem) args += " /reg:64";
            try
            {
                using (var p = Process.Start(new ProcessStartInfo("reg.exe", args) { UseShellExecute = true, Verb = "runas", WindowStyle = ProcessWindowStyle.Hidden }))
                    p.WaitForExit(30000);
                Logs.Event("combine", "", "Wi-Fi with cable: " + (keep ? "allowed" : "Windows default"));
            }
            catch (System.ComponentModel.Win32Exception) { }   // approval refused
        }

        // ---------------------------------------------------------------- build-server check

        /// <summary>Run by the build workflow: sends real requests through the proxy and checks the proxy setting is undone.</summary>
        public static int SelfTest(string reportFile)
        {
            var report = new StringBuilder();
            int result = 1;
            try
            {
                System.IO.File.WriteAllText(reportFile, "started");
                var real = Adapters();
                report.AppendLine("adapters: " + real.Count);
                if (real.Count == 0) throw new Exception("no adapter found");
                var p = new ShareProxy(() => real);
                p.Start(Port);
                foreach (var url in new[] { "https://www.google.com/generate_204", "http://www.msftconnecttest.com/connecttest.txt" })
                {
                    var q = (HttpWebRequest)WebRequest.Create(url);
                    q.Proxy = new WebProxy("127.0.0.1", p.Port);
                    q.Timeout = 15000;
                    using (var r = (HttpWebResponse)q.GetResponse()) report.AppendLine(url + " -> " + (int)r.StatusCode);
                }
                Thread.Sleep(1000);
                report.AppendLine("through the adapter: " + real.Sum(l => l.Connections) + " connections, " + real.Sum(l => l.Down) + " bytes");
                if (real.Sum(l => l.Connections) < 2) throw new Exception("the connections did not go through the adapter");
                var before = SystemProxy.Read();
                var why = SystemProxy.Use(p.Port);
                if (why != null) throw new Exception(why);
                var during = SystemProxy.Read();
                SystemProxy.Restore();
                var after = SystemProxy.Read();
                p.Stop();
                report.AppendLine("proxy before: " + before.Flags + " '" + before.Server + "' during: " + during.Flags + " '" + during.Server + "' after: " + after.Flags + " '" + after.Server + "'");
                if (during.Server != "127.0.0.1:" + p.Port && !during.Server.StartsWith("127.0.0.1:")) throw new Exception("proxy was not set");
                if (after.Server != before.Server || after.Flags != before.Flags) throw new Exception("proxy was not restored");
                result = 0;
                report.AppendLine("PASS");
            }
            catch (Exception e) { report.AppendLine("FAIL " + e.Message); }
            finally { SystemProxy.Restore(); }
            System.IO.File.WriteAllText(reportFile, report.ToString());
            return result;
        }
    }
}
