using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;

namespace NovaConnect
{
    /// <summary>
    /// Claude connector: requests in connect/windows/requests/ID.json of your PRIVATE repository, answered after you Allow.
    /// No answer in 15 minutes means No. Read-only tools and tests. Switches off after 24 hours.
    /// </summary>
    static class Connector
    {
        const string Dir = "connect/windows";
        static int busy;
        static DateTime last = DateTime.MinValue;
        /// <summary>Set by the window: asks the person and returns true for Allow, false for Deny, null for no answer.</summary>
        public static Func<string, bool?> Ask;

        public static bool On { get { return DateTime.UtcNow.Ticks < Cfg.Long("tcUntil"); } }
        public static string Repo { get { return Cfg.Str("tcRepo", "thescorpio007/nova-test-relay"); } }

        // The GitHub key is stored encrypted for this Windows user.
        public static string Token
        {
            get
            {
                try { return Encoding.UTF8.GetString(ProtectedData.Unprotect(Convert.FromBase64String(Cfg.Str("tcToken")), null, DataProtectionScope.CurrentUser)); }
                catch { return ""; }
            }
            set { Cfg.Set("tcToken", Convert.ToBase64String(ProtectedData.Protect(Encoding.UTF8.GetBytes(value.Trim()), null, DataProtectionScope.CurrentUser))); }
        }

        public static void SetOn(bool v)
        {
            Cfg.Set("tcUntil", v ? DateTime.UtcNow.AddHours(24).Ticks : 0L);
            Logs.Event("connector", "", v ? "switched on for 24 h" : "switched off");
            last = DateTime.MinValue;
        }

        static string Http(string method, string path, object body, out int code)
        {
            var q = (HttpWebRequest)WebRequest.Create("https://api.github.com/" + path);
            q.Method = method;
            q.UserAgent = "NovaConnect";
            q.Accept = "application/vnd.github+json";
            q.Timeout = 30000;
            q.Headers["Authorization"] = "Bearer " + Token;
            if (body != null)
            {
                var b = Encoding.UTF8.GetBytes(new JavaScriptSerializer { MaxJsonLength = 20000000 }.Serialize(body));
                q.ContentType = "application/json";
                using (var s = q.GetRequestStream()) s.Write(b, 0, b.Length);
            }
            try
            {
                using (var r = (HttpWebResponse)q.GetResponse())
                using (var s = new StreamReader(r.GetResponseStream()))
                {
                    code = (int)r.StatusCode;
                    return s.ReadToEnd();
                }
            }
            catch (WebException e)
            {
                var r = e.Response as HttpWebResponse;
                if (r == null) throw;
                code = (int)r.StatusCode;
                return "";
            }
        }

        static object Json(string s) { return new JavaScriptSerializer { MaxJsonLength = 20000000 }.DeserializeObject(s); }

        public static string Check()
        {
            try
            {
                if (Token.Length < 10) return "Paste the GitHub key first";
                int code;
                var body = Http("GET", "repos/" + Repo, null, out code);
                if (code != 200) return "GitHub " + code + ": check the repository name and the key";
                var o = (Dictionary<string, object>)Json(body);
                if (!(bool)o["private"]) return Repo + " is PUBLIC. Only a private repository is used";
                var p = o.ContainsKey("permissions") ? o["permissions"] as Dictionary<string, object> : null;
                return p != null && (bool)p["push"] ? "Connected: private repository, answers can be written" : "The key cannot write. Give it Contents: Read and write";
            }
            catch (Exception e) { return "Could not reach GitHub: " + e.Message; }
        }

        public static void Maybe()
        {
            if (!On || (DateTime.Now - last).TotalSeconds < 60 || Interlocked.Exchange(ref busy, 1) == 1) return;
            last = DateTime.Now;
            ThreadPool.QueueUserWorkItem(_ =>
            {
                try { Pass(); }
                catch (Exception e) { Cfg.Set("tcStatus", "Waiting for the internet: " + e.Message); }
                finally { busy = 0; }
            });
        }

        static void Pass()
        {
            int code;
            var body = Http("GET", "repos/" + Repo, null, out code);
            if (code != 200) throw new Exception("GitHub " + code);
            if (!(bool)((Dictionary<string, object>)Json(body))["private"]) { SetOn(false); Cfg.Set("tcStatus", "Stopped: the repository is public"); return; }
            body = Http("GET", "repos/" + Repo + "/contents/" + Dir + "/requests", null, out code);
            if (code == 404) { Cfg.Set("tcStatus", "Connected " + Logs.Now + ", no request waiting"); return; }
            if (code != 200) throw new Exception("GitHub " + code);
            foreach (Dictionary<string, object> f in (IEnumerable)Json(body))
            {
                var file = (string)f["name"];
                if (!file.EndsWith(".json")) continue;
                var id = Regex.Replace(file.Substring(0, file.Length - 5), "[^A-Za-z0-9_.-]", "");
                var path = Dir + "/requests/" + file;
                var tool = "?";
                try
                {
                    var meta = (Dictionary<string, object>)Json(Http("GET", "repos/" + Repo + "/contents/" + path, null, out code));
                    var req = (Dictionary<string, object>)Json(Encoding.UTF8.GetString(Convert.FromBase64String(((string)meta["content"]).Replace("\n", ""))));
                    tool = Regex.Replace((string)req["tool"], "[^a-z_]", "");
                }
                catch { }
                var yes = Ask == null ? null : Ask(tool);
                var answer = yes == true ? Logs.Hide(Run(tool)) : yes == false ? "Denied on the device." : "Nobody allowed this request within 15 minutes.";
                answer = "# " + id + " · " + tool + " · " + Logs.Now + " · Nova Connect Windows build " + App.Build + "\n\n" + answer + "\n";
                Http("PUT", "repos/" + Repo + "/contents/" + Dir + "/responses/" + id + ".md",
                    new Dictionary<string, object> { { "message", "answer " + id }, { "content", Convert.ToBase64String(Encoding.UTF8.GetBytes(answer)) } }, out code);
                if (code != 200 && code != 201 && code != 422) throw new Exception("GitHub " + code + " writing the answer");
                Http("DELETE", "repos/" + Repo + "/contents/" + path, new Dictionary<string, object> { { "message", "done " + id }, { "sha", f["sha"] } }, out code);
                Logs.Event("connector", "", tool + ": " + (yes == true ? "allow" : yes == false ? "deny" : "timeout"));
            }
            Cfg.Set("tcStatus", "Connected " + Logs.Now);
        }

        static string Run(string tool)
        {
            switch (tool)
            {
                case "status": return Engine.StatusText();
                case "errors":
                    var e = Logs.Tail(Logs.Events, 1000).Where(x => x.Contains(",error,")).ToList();
                    return e.Count == 0 ? "No errors recorded" : string.Join("\n", e);
                case "history": return string.Join("\n", Logs.Tail(Logs.Events, 300));
                case "performance": return string.Join("\n", Logs.Tail(Logs.Minutes, 240)) + "\n\n" + string.Join("\n", Logs.Tail(Logs.Speed, 30));
                case "report": return Logs.Report(true);
                case "self_test": return "Router: " + Engine.Ms(Engine.PingRouter()) + "\nInternet: " + Engine.Ms(Engine.CheckInternet()) + "\nSaved networks: " + Wlan.Saved().Count + "\n" + Wlan.LastError;
                case "speed_test": return Speed.Test();
                default: return "Unknown tool. Available: status, errors, history, performance, report, self_test, speed_test";
            }
        }
    }
}
