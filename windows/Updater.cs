using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace NovaConnect
{
    /// <summary>Updates from GitHub Releases: the checksum file must be signed with our key and the installer must match it.</summary>
    static class Updater
    {
        const string Api = "https://api.github.com/repos/thescorpio007/nova-connect/releases?per_page=20";
        static int busy;
        public static string Status { get { return Cfg.Str("updStatus", "Not checked yet"); } }

        public static string Ready
        {
            get
            {
                var p = Cfg.Str("updPath");
                return Cfg.Num("updBuild", 0) > App.Build && File.Exists(p) ? p : null;
            }
        }

        public static void Maybe()
        {
            if (DateTime.UtcNow.Ticks - Cfg.Long("updAt") < TimeSpan.FromDays(1).Ticks) return;
            Cfg.Set("updAt", DateTime.UtcNow.Ticks);
            ThreadPool.QueueUserWorkItem(_ => Check());
        }

        static byte[] Get(string url)
        {
            using (var w = new WebClient())
            {
                w.Headers["User-Agent"] = "NovaConnect-updater";
                return w.DownloadData(url);
            }
        }

        static bool Signed(byte[] data, byte[] sig)
        {
            using (var rsa = new RSACng())
            {
                rsa.ImportParameters(new RSAParameters { Modulus = Convert.FromBase64String(Key.Modulus), Exponent = Convert.FromBase64String(Key.Exponent) });
                return rsa.VerifyData(data, sig, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            }
        }

        static string Say(string s)
        {
            Cfg.Set("updStatus", s);
            if (s.StartsWith("Update")) Logs.Event("update", "", s);
            return s;
        }

        public static string Check()
        {
            if (Interlocked.Exchange(ref busy, 1) == 1) return "Already checking";
            try
            {
                var rel = (object[])new JavaScriptSerializer { MaxJsonLength = 20000000 }.DeserializeObject(Encoding.UTF8.GetString(Get(Api)));
                int best = 0;
                string exe = null, name = null, sums = null, sig = null;
                foreach (Dictionary<string, object> r in rel)
                {
                    var tag = (string)r["tag_name"];
                    if ((bool)r["draft"] || (bool)r["prerelease"] || !tag.StartsWith("build-")) continue;
                    int b;
                    if (!int.TryParse(tag.Substring(6), out b) || b <= best) continue;
                    var urls = ((IEnumerable)r["assets"]).Cast<Dictionary<string, object>>().ToDictionary(a => (string)a["name"], a => (string)a["browser_download_url"]);
                    var n = urls.Keys.FirstOrDefault(k => k.EndsWith(".exe"));
                    if (n == null || !urls.ContainsKey("SHA256SUMS.txt") || !urls.ContainsKey("SHA256SUMS.sig")) continue;
                    best = b; name = n; exe = urls[n]; sums = urls["SHA256SUMS.txt"]; sig = urls["SHA256SUMS.sig"];
                }
                if (best <= App.Build) return Say("Up to date (build " + App.Build + ")");
                if (Ready != null && Cfg.Num("updBuild", 0) == best) return Say("Build " + best + " is ready to install");
                var list = Get(sums);
                if (!Signed(list, Get(sig))) return Say("Update refused: checksum file is not signed with this app's key");
                var want = Encoding.UTF8.GetString(list).Split('\n').Select(l => l.Trim().Split(new[] { ' ' }, 2))
                    .Where(p => p.Length == 2 && p[1].Trim().TrimStart('*') == name).Select(p => p[0]).FirstOrDefault();
                if (want == null) return Say("Update refused: the file is not listed");
                var dir = Path.Combine(Path.GetTempPath(), "NovaConnectUpdate");
                Directory.CreateDirectory(dir);
                var data = Get(exe);
                using (var sha = SHA256.Create())
                    if (!BitConverter.ToString(sha.ComputeHash(data)).Replace("-", "").Equals(want, StringComparison.OrdinalIgnoreCase))
                        return Say("Update refused: download does not match");
                var path = Path.Combine(dir, Path.GetFileName(name));
                File.WriteAllBytes(path, data);
                Cfg.Set("updPath", path);
                Cfg.Set("updBuild", best);
                return Say("Update build " + best + " downloaded and verified, click Install");
            }
            catch (Exception e) { return Say("Could not check for updates: " + e.Message); }
            finally { busy = 0; }
        }

        /// <summary>Starts the installer; it closes this app, replaces it and starts it again.</summary>
        public static bool Install()
        {
            var p = Ready;
            if (p == null) return false;
            Process.Start(new ProcessStartInfo(p, "/SILENT /SUPPRESSMSGBOXES") { UseShellExecute = true });
            return true;
        }
    }
}
