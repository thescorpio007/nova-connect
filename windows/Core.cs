using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace NovaConnect
{
    static class App
    {
        // The build number is written into this file's attribute by the build workflow.
        public static int Build { get { return Assembly.GetExecutingAssembly().GetName().Version.Build; } }
        public static string Home
        {
            get
            {
                var d = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "NovaConnect");
                Directory.CreateDirectory(d);
                return d;
            }
        }
    }

    /// <summary>Settings in %AppData%\NovaConnect\settings.json.</summary>
    static class Cfg
    {
        static readonly object Gate = new object();
        static Dictionary<string, object> map;
        static string FilePath
        {
            get
            {
                var d = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "NovaConnect");
                Directory.CreateDirectory(d);
                return Path.Combine(d, "settings.json");
            }
        }
        static Dictionary<string, object> Map
        {
            get
            {
                if (map == null)
                {
                    try { map = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(File.ReadAllText(FilePath)); }
                    catch { }
                    if (map == null) map = new Dictionary<string, object>();
                }
                return map;
            }
        }
        public static string Str(string k, string def = "") { lock (Gate) { object v; return Map.TryGetValue(k, out v) && v != null ? v.ToString() : def; } }
        public static int Num(string k, int def) { int n; return int.TryParse(Str(k), out n) ? n : def; }
        public static long Long(string k) { long n; return long.TryParse(Str(k), out n) ? n : 0; }
        public static bool On(string k, bool def) { bool b; return bool.TryParse(Str(k), out b) ? b : def; }
        public static void Set(string k, object v)
        {
            lock (Gate)
            {
                Map[k] = v.ToString();
                try { File.WriteAllText(FilePath, new JavaScriptSerializer().Serialize(map)); } catch { }
            }
        }
        public static List<string> List(string k) { return Str(k).Split(new[] { '\n' }, StringSplitOptions.RemoveEmptyEntries).ToList(); }
    }

    /// <summary>History as plain files in Documents\NovaConnect. The app never deletes it.</summary>
    static class Logs
    {
        public const string Events = "events.csv", Minutes = "minutes.csv", Speed = "speed-tests.csv", Details = "failures.txt", Crashes = "crashes.txt";
        static readonly object Gate = new object();
        public static string Now { get { return DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"); } }

        public static string Csv(object o)
        {
            var s = Convert.ToString(o) ?? "";
            if (s.IndexOfAny(new[] { ',', '"', '\n' }) >= 0) s = "\"" + s.Replace("\"", "\"\"").Replace('\n', ' ').Replace("\r", "") + "\"";
            return s;
        }

        public static void Append(string name, string header, string line)
        {
            lock (Gate)
            {
                try
                {
                    var p = Path.Combine(App.Home, name);
                    if (header != null && (!File.Exists(p) || new FileInfo(p).Length == 0)) File.AppendAllText(p, header + "\r\n", new UTF8Encoding(true));
                    File.AppendAllText(p, line + "\r\n", Encoding.UTF8);
                }
                catch { }   // the file is open in Excel: this line is lost rather than stopping the watcher
            }
        }

        public static void Event(string type, string network, string detail)
        {
            Append(Events, "time,type,network,detail", Now + "," + type + "," + Csv(network) + "," + Csv(detail));
        }

        public static void Crash(Exception e)
        {
            if (e == null) return;
            Append(Crashes, null, "--- " + Now + " build " + App.Build + "\r\n" + e);
            Event("crash", "", e.GetType().Name + ": " + e.Message);
        }

        public static List<string> Tail(string name, int n)
        {
            lock (Gate)
            {
                try
                {
                    using (var f = new FileStream(Path.Combine(App.Home, name), FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                    {
                        long take = Math.Min(f.Length, n * 220L);
                        f.Seek(f.Length - take, SeekOrigin.Begin);
                        var text = new StreamReader(f, Encoding.UTF8).ReadToEnd();
                        var lines = text.Split('\n').Select(x => x.TrimEnd('\r')).ToList();
                        if (take < f.Length && lines.Count > 0) lines.RemoveAt(0);
                        lines.RemoveAll(x => x.Length == 0 || x.TrimStart('﻿').StartsWith("time,"));
                        return lines.Skip(Math.Max(0, lines.Count - n)).ToList();
                    }
                }
                catch { return new List<string>(); }
            }
        }

        public static string Report(bool hide)
        {
            var s = new StringBuilder();
            s.AppendLine("NOVA CONNECT REPORT (Windows)").AppendLine(Now + " · build " + App.Build)
             .AppendLine(Environment.OSVersion + (Environment.Is64BitOperatingSystem ? " 64-bit" : " 32-bit")).AppendLine()
             .AppendLine("STATUS").AppendLine(Engine.StatusText());
            Section(s, "CRASHES (last 80 lines)", Tail(Crashes, 80));
            Section(s, "EVENTS (last 300)", Tail(Events, 300));
            Section(s, "SPEED TESTS (last 50)", Tail(Speed, 50));
            Section(s, "MINUTE SUMMARY (last 180)", Tail(Minutes, 180));
            Section(s, "CHECKS AROUND FAILURES (last 1000 lines)", Tail(Details, 1000));
            return hide ? Hide(s.ToString()) : s.ToString();
        }

        static void Section(StringBuilder s, string title, List<string> lines)
        {
            s.AppendLine().AppendLine(title);
            if (lines.Count == 0) s.AppendLine("(nothing yet)");
            foreach (var l in lines) s.AppendLine(l);
        }

        public static string Hide(string s)
        {
            int i = 1;
            foreach (var n in Cfg.List("seenNames").OrderByDescending(x => x.Length)) if (n.Length > 1) s = s.Replace(n, "Network-" + (i++));
            foreach (var k in new[] { "locCity", "locIsp", "locCountry" }) { var v = Cfg.Str(k); if (v.Length > 2) s = s.Replace(v, "[hidden]"); }
            s = Regex.Replace(s, @"\b([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b", "xx:xx:xx:xx:xx:xx");
            return Regex.Replace(s, @"\b\d{1,3}(\.\d{1,3}){3}\b", "x.x.x.x");
        }

        public static void Remember(string ssid)
        {
            if (string.IsNullOrEmpty(ssid)) return;
            var l = Cfg.List("seenNames");
            if (!l.Contains(ssid)) { l.Add(ssid); Cfg.Set("seenNames", string.Join("\n", l)); }
        }
    }
}

namespace NovaConnect
{
    /// <summary>Saves and restores the settings (never the GitHub key).</summary>
    static class Backup
    {
        static readonly string[] Keys = { "checkMs", "misses", "holdS", "weakSwitch", "prepare", "speedHours", "dataMb", "warnPlace", "showPlace", "mode", "unit", "sound", "order", "never", "tcRepo" };
        static string FilePath { get { return Path.Combine(App.Home, "settings-backup.json"); } }

        public static string Save()
        {
            try
            {
                var map = Keys.Where(k => Cfg.Str(k, null) != null).ToDictionary(k => k, k => Cfg.Str(k));
                File.WriteAllText(FilePath, new JavaScriptSerializer().Serialize(map));
                return "Settings saved to " + FilePath;
            }
            catch (Exception e) { return "Could not save: " + e.Message; }
        }

        public static string Restore()
        {
            try
            {
                if (!File.Exists(FilePath)) return "No saved settings found";
                var map = new JavaScriptSerializer().Deserialize<Dictionary<string, string>>(File.ReadAllText(FilePath));
                foreach (var k in Keys) if (map.ContainsKey(k)) Cfg.Set(k, map[k]);
                return "Settings restored";
            }
            catch (Exception e) { return "Could not restore: " + e.Message; }
        }
    }
}
