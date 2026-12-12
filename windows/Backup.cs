using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace NovaConnect
{
    /// <summary>
    /// The backup file, the same as on Android: "NCB1" | iterations (4) | salt (16) | iv (16) | AES-256-CBC data | HMAC-SHA256 of all before it.
    /// The keys come from the personal password with PBKDF2-HMAC-SHA256. The password is never written anywhere.
    /// </summary>
    static class BackupCrypto
    {
        public const int Iterations = 300000;

        static byte[] Hmac(byte[] key, byte[] data) { using (var h = new HMACSHA256(key)) return h.ComputeHash(data); }

        static byte[] Pbkdf2(byte[] password, byte[] salt, int iterations)
        {
            using (var m = new HMACSHA256(password))
            {
                var first = new byte[salt.Length + 4];
                Array.Copy(salt, first, salt.Length);
                first[first.Length - 1] = 1;
                var u = m.ComputeHash(first);
                var t = (byte[])u.Clone();
                for (int i = 1; i < iterations; i++)
                {
                    u = m.ComputeHash(u);
                    for (int j = 0; j < t.Length; j++) t[j] ^= u[j];
                }
                return t;
            }
        }

        static byte[][] Keys(string password, byte[] salt, int iterations)
        {
            var master = Pbkdf2(Encoding.UTF8.GetBytes(password), salt, iterations);
            return new[] { Hmac(master, Encoding.UTF8.GetBytes("nova-enc")), Hmac(master, Encoding.UTF8.GetBytes("nova-mac")) };
        }

        public static byte[] Encrypt(byte[] plain, string password)
        {
            if (password == null || password.Length < 8) throw new IOException("The password needs at least 8 characters");
            var salt = new byte[16]; var iv = new byte[16];
            using (var r = RandomNumberGenerator.Create()) { r.GetBytes(salt); r.GetBytes(iv); }
            var k = Keys(password, salt, Iterations);
            byte[] data;
            using (var aes = Aes.Create())
            {
                aes.Mode = CipherMode.CBC; aes.Padding = PaddingMode.PKCS7; aes.Key = k[0]; aes.IV = iv;
                using (var e = aes.CreateEncryptor()) data = e.TransformFinalBlock(plain, 0, plain.Length);
            }
            var o = new MemoryStream();
            o.Write(new byte[] { (byte)'N', (byte)'C', (byte)'B', (byte)'1' }, 0, 4);
            o.Write(new[] { (byte)((Iterations >> 24) & 255), (byte)((Iterations >> 16) & 255), (byte)((Iterations >> 8) & 255), (byte)(Iterations & 255) }, 0, 4);
            o.Write(salt, 0, 16); o.Write(iv, 0, 16); o.Write(data, 0, data.Length);
            var body = o.ToArray();
            var mac = Hmac(k[1], body);
            o.Write(mac, 0, 32);
            return o.ToArray();
        }

        public static byte[] Decrypt(byte[] file, string password)
        {
            if (file.Length < 4 + 4 + 16 + 16 + 16 + 32 || file[0] != 'N' || file[1] != 'C' || file[2] != 'B' || file[3] != '1')
                throw new IOException("This is not a Nova backup file");
            int iterations = (file[4] << 24) | (file[5] << 16) | (file[6] << 8) | file[7];
            if (iterations < 10000 || iterations > 5000000) throw new IOException("The backup file is damaged");
            var salt = new byte[16]; var iv = new byte[16];
            Array.Copy(file, 8, salt, 0, 16); Array.Copy(file, 24, iv, 0, 16);
            var k = Keys(password ?? "", salt, iterations);
            int bodyLen = file.Length - 32;
            var body = new byte[bodyLen]; Array.Copy(file, 0, body, 0, bodyLen);
            var mac = Hmac(k[1], body);
            int diff = 0;
            for (int i = 0; i < 32; i++) diff |= mac[i] ^ file[bodyLen + i];
            if (diff != 0) throw new IOException("Wrong password, or the file is damaged");
            using (var aes = Aes.Create())
            {
                aes.Mode = CipherMode.CBC; aes.Padding = PaddingMode.PKCS7; aes.Key = k[0]; aes.IV = iv;
                using (var d = aes.CreateDecryptor()) return d.TransformFinalBlock(body, 40, bodyLen - 40);
            }
        }
    }

    /// <summary>
    /// One backup file with everything: settings, Wi-Fi names and passwords, history and reports, locked with your own password.
    /// The GitHub key of the connector is never included. Wi-Fi passwords are read from Windows when it allows it.
    /// </summary>
    static class Backup
    {
        public const string Ext = ".ncbackup";
        static bool Skip(string key) { return key == "tcToken"; }
        static string Json(object o) { return new JavaScriptSerializer { MaxJsonLength = int.MaxValue }.Serialize(o); }
        static T Parse<T>(byte[] d) { return new JavaScriptSerializer { MaxJsonLength = int.MaxValue }.Deserialize<T>(Encoding.UTF8.GetString(d)); }

        static void Put(ZipArchive z, string name, byte[] data)
        {
            var e = z.CreateEntry(name);
            using (var s = e.Open()) s.Write(data, 0, data.Length);
        }

        /// <summary>Everything, as a zip (not yet locked).</summary>
        public static byte[] BuildPlain()
        {
            var mem = new MemoryStream();
            using (var z = new ZipArchive(mem, ZipArchiveMode.Create, true))
            {
                Put(z, "manifest.json", Encoding.UTF8.GetBytes(Json(new Dictionary<string, object> { { "app", "NovaConnect" }, { "platform", "windows" }, { "build", App.Build }, { "created", Logs.Now } })));
                Put(z, "settings.json", Encoding.UTF8.GetBytes(Json(Cfg.All().Where(p => !Skip(p.Key)).ToDictionary(p => p.Key, p => p.Value))));
                Put(z, "wifi.json", Encoding.UTF8.GetBytes(Json(new Dictionary<string, object> { { "networks", WifiList() } })));
                foreach (var f in Directory.GetFiles(App.Home))
                {
                    var n = Path.GetFileName(f);
                    if (n.EndsWith(Ext, StringComparison.OrdinalIgnoreCase) || new FileInfo(f).Length > 30000000) continue;
                    try
                    {
                        using (var src = new FileStream(f, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                        using (var ms = new MemoryStream()) { src.CopyTo(ms); Put(z, "files/" + n, ms.ToArray()); }
                    }
                    catch { }
                }
            }
            return mem.ToArray();
        }

        static List<Dictionary<string, object>> WifiList()
        {
            var list = new List<Dictionary<string, object>>();
            var tmp = Path.Combine(Path.GetTempPath(), "nova-wlan-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(tmp);
                foreach (var n in Wlan.Saved())
                {
                    var item = new Dictionary<string, object> { { "ssid", n.Profile }, { "open", n.Open } };
                    try
                    {
                        Netsh("wlan export profile name=\"" + n.Profile.Replace("\"", "") + "\" key=clear folder=\"" + tmp + "\"");
                        var xml = Directory.GetFiles(tmp, "*.xml").FirstOrDefault();
                        if (xml != null)
                        {
                            var text = File.ReadAllText(xml);
                            item["xml"] = text;
                            var m = System.Text.RegularExpressions.Regex.Match(text, "<keyMaterial>(.*?)</keyMaterial>", System.Text.RegularExpressions.RegexOptions.Singleline);
                            if (m.Success) item["password"] = System.Net.WebUtility.HtmlDecode(m.Groups[1].Value);
                            File.Delete(xml);
                        }
                    }
                    catch { }
                    list.Add(item);
                }
            }
            catch { }
            finally { try { Directory.Delete(tmp, true); } catch { } }
            return list;
        }

        static string Netsh(string args)
        {
            var p = Process.Start(new ProcessStartInfo("netsh.exe", args) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true });
            var o = p.StandardOutput.ReadToEnd();
            p.WaitForExit(20000);
            return o;
        }

        /// <summary>Makes the locked backup in Documents\NovaConnect and returns its path.</summary>
        public static string Save(string password)
        {
            var data = BackupCrypto.Encrypt(BuildPlain(), password);
            var path = Path.Combine(App.Home, "NovaConnect-backup-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + Ext);
            File.WriteAllBytes(path, data);
            return path;
        }

        public static Dictionary<string, byte[]> Entries(byte[] plainZip)
        {
            var r = new Dictionary<string, byte[]>();
            using (var z = new ZipArchive(new MemoryStream(plainZip), ZipArchiveMode.Read))
                foreach (var e in z.Entries)
                    using (var s = e.Open()) using (var ms = new MemoryStream()) { s.CopyTo(ms); r[e.FullName] = ms.ToArray(); }
            return r;
        }

        static string Esc(string s) { return System.Security.SecurityElement.Escape(s); }

        /// <summary>Opens a backup and puts everything back. Returns a short summary.</summary>
        public static string Restore(byte[] file, string password)
        {
            var entries = Entries(BackupCrypto.Decrypt(file, password));
            if (!entries.ContainsKey("manifest.json")) throw new IOException("This is not a Nova Connect backup");
            var man = Parse<Dictionary<string, object>>(entries["manifest.json"]);
            if (!"NovaConnect".Equals(man.ContainsKey("app") ? man["app"] as string : null)) throw new IOException("This is not a Nova Connect backup");
            bool same = "windows".Equals(man.ContainsKey("platform") ? man["platform"] as string : null);
            int nSet = 0, nWifi = 0, nFiles = 0, nNames = 0;

            if (same && entries.ContainsKey("settings.json"))
                foreach (var p in Parse<Dictionary<string, string>>(entries["settings.json"])) if (!Skip(p.Key)) { Cfg.Set(p.Key, p.Value); nSet++; }

            if (entries.ContainsKey("wifi.json"))
            {
                var have = new HashSet<string>(Wlan.Saved().Select(n => n.Profile));
                var wifi = Parse<Dictionary<string, object>>(entries["wifi.json"]);
                var arr = wifi.ContainsKey("networks") ? wifi["networks"] as System.Collections.IEnumerable : null;
                if (arr != null)
                    foreach (Dictionary<string, object> n in arr.OfType<Dictionary<string, object>>())
                    {
                        nNames++;
                        string ssid = n.ContainsKey("ssid") ? n["ssid"] as string : null;
                        if (string.IsNullOrEmpty(ssid) || have.Contains(ssid)) continue;
                        string pw = n.ContainsKey("password") ? n["password"] as string : null;
                        string xml = n.ContainsKey("xml") ? n["xml"] as string : null;
                        bool open = n.ContainsKey("open") && n["open"] is bool && (bool)n["open"];
                        if (open) continue;                                    // never add open networks
                        if (string.IsNullOrEmpty(pw)) continue;                // without the password the network could not connect
                        if (string.IsNullOrEmpty(xml) || !xml.Contains("<keyMaterial>"))
                            xml = "<?xml version=\"1.0\"?><WLANProfile xmlns=\"http://www.microsoft.com/networking/WLAN/profile/v1\"><name>" + Esc(ssid) + "</name><SSIDConfig><SSID><name>" + Esc(ssid)
                                + "</name></SSID></SSIDConfig><connectionType>ESS</connectionType><connectionMode>auto</connectionMode><MSM><security><authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption><sharedKey><keyType>passphrase</keyType><protected>false</protected><keyMaterial>" + Esc(pw) + "</keyMaterial></sharedKey></security></MSM></WLANProfile>";
                        var f = Path.Combine(Path.GetTempPath(), "nova-wlan-" + Guid.NewGuid().ToString("N") + ".xml");
                        try
                        {
                            File.WriteAllText(f, xml, new UTF8Encoding(false));
                            if (Netsh("wlan add profile filename=\"" + f + "\" user=current").Contains("added")) nWifi++;
                        }
                        catch { }
                        finally { try { File.Delete(f); } catch { } }
                    }
            }
            foreach (var e in entries)
            {
                if (!e.Key.StartsWith("files/") || e.Key.Length <= 6) continue;
                var f = Path.Combine(App.Home, Path.GetFileName(e.Key));
                if (File.Exists(f)) continue;                                  // never replace the history that is already here
                try { File.WriteAllBytes(f, e.Value); nFiles++; } catch { }
            }
            return "Restored: " + (same ? nSet + " settings, " : "") + nWifi + " Wi-Fi networks added to Windows, " + nFiles + " history files. The backup knew " + nNames + " networks."
                + (same ? "" : " It came from " + (man.ContainsKey("platform") ? man["platform"] : "another device") + ": settings were not applied.");
        }

        /// <summary>Used by the build: the same file made on Android must open here, and everything must round-trip.</summary>
        public static int SelfTest(string vector, string report)
        {
            var log = new StringBuilder();
            int bad = 0;
            Action<string, bool> check = (what, ok) => { log.AppendLine((ok ? "ok: " : "FAILED: ") + what); if (!ok) bad++; };
            try
            {
                var v = Encoding.UTF8.GetString(BackupCrypto.Decrypt(File.ReadAllBytes(vector), "test-password-123"));
                check("a file made on Android opens here", v == "{\"vector\":\"cross-platform\"}");
                var f = BackupCrypto.Encrypt(Encoding.UTF8.GetBytes("round trip"), "another-pass-9");
                check("lock and open again", Encoding.UTF8.GetString(BackupCrypto.Decrypt(f, "another-pass-9")) == "round trip");
                try { BackupCrypto.Decrypt(f, "wrong-pass-99"); check("wrong password is refused", false); } catch (IOException) { check("wrong password is refused", true); }
                var t = (byte[])f.Clone(); t[50] ^= 1;
                try { BackupCrypto.Decrypt(t, "another-pass-9"); check("a changed file is refused", false); } catch (IOException) { check("a changed file is refused", true); }
                try { BackupCrypto.Encrypt(new byte[1], "short"); check("a short password is refused", false); } catch (IOException) { check("a short password is refused", true); }

                Cfg.Set("selftestKey", "before");
                Cfg.Set("tcToken", "SECRET-TOKEN-XYZ");
                var hist = Path.Combine(App.Home, "selftest-history.csv");
                File.WriteAllText(hist, "line1");
                var plain = BuildPlain();
                var all = string.Join("|", Entries(plain).Select(e => Encoding.UTF8.GetString(e.Value)));
                check("the GitHub key is not in the backup", !all.Contains("SECRET-TOKEN-XYZ"));
                check("settings and history are in the backup", all.Contains("selftestKey") && all.Contains("line1"));
                var locked = BackupCrypto.Encrypt(plain, "backup-pass-1");
                Cfg.Set("selftestKey", "changed");
                File.Delete(hist);
                var summary = Restore(locked, "backup-pass-1");
                check("restore puts the settings back", Cfg.Str("selftestKey") == "before");
                check("restore puts the history back", File.Exists(hist) && File.ReadAllText(hist) == "line1");
                log.AppendLine(summary);
                File.Delete(hist);
            }
            catch (Exception e) { check("no error: " + e, false); }
            File.WriteAllText(report, log.ToString());
            return bad == 0 ? 0 : 1;
        }

        // ------------------------------------------------------------ screens
        public static void BackupScreen(IWin32Window owner)
        {
            var pw = PasswordBox.Ask(owner, "Back up everything", "Choose your personal backup password, at least 8 characters. Nobody can open the file without it, and nobody can recover it for you.", true);
            if (pw == null) return;
            try
            {
                Cursor.Current = Cursors.WaitCursor;
                var path = Save(pw);
                Cursor.Current = Cursors.Default;
                MessageBox.Show(owner, "Saved:\n" + path + "\n\nKeep a copy somewhere else too, for example send it to yourself.", "Nova Connect");
                try { Process.Start("explorer.exe", "/select,\"" + path + "\""); } catch { }
            }
            catch (Exception e) { Cursor.Current = Cursors.Default; MessageBox.Show(owner, "Could not back up: " + e.Message, "Nova Connect"); }
        }

        public static bool RestoreScreen(IWin32Window owner)
        {
            using (var d = new OpenFileDialog { Title = "Choose a Nova backup", Filter = "Nova backup (*" + Ext + ")|*" + Ext + "|All files|*.*", InitialDirectory = App.Home })
            {
                if (d.ShowDialog(owner) != DialogResult.OK) return false;
                var pw = PasswordBox.Ask(owner, "Restore", "Type the password of this backup.", false);
                if (pw == null) return false;
                try
                {
                    Cursor.Current = Cursors.WaitCursor;
                    var r = Restore(File.ReadAllBytes(d.FileName), pw);
                    Cursor.Current = Cursors.Default;
                    MessageBox.Show(owner, r, "Nova Connect");
                    return true;
                }
                catch (Exception e) { Cursor.Current = Cursors.Default; MessageBox.Show(owner, "Could not restore: " + e.Message, "Nova Connect"); return false; }
            }
        }
    }

    /// <summary>A small window that asks for a password (twice when it is a new one).</summary>
    static class PasswordBox
    {
        public static string Ask(IWin32Window owner, string title, string text, bool twice)
        {
            using (var f = new Form { Text = title, FormBorderStyle = FormBorderStyle.FixedDialog, StartPosition = FormStartPosition.CenterParent, MaximizeBox = false, MinimizeBox = false, ClientSize = new Size(440, twice ? 230 : 180) })
            {
                var l = new Label { Text = text, Left = 14, Top = 12, Width = 410, Height = 70 };
                var a = new TextBox { Left = 14, Top = 88, Width = 410, UseSystemPasswordChar = true };
                var b = new TextBox { Left = 14, Top = 122, Width = 410, UseSystemPasswordChar = true, Visible = twice };
                var ok = new Button { Text = "OK", Left = 250, Top = twice ? 180 : 130, Width = 80, DialogResult = DialogResult.OK };
                var no = new Button { Text = "Cancel", Left = 344, Top = twice ? 180 : 130, Width = 80, DialogResult = DialogResult.Cancel };
                f.Controls.AddRange(new Control[] { l, a, b, ok, no });
                f.AcceptButton = ok; f.CancelButton = no;
                while (true)
                {
                    if (f.ShowDialog(owner) != DialogResult.OK) return null;
                    if (twice && a.Text.Length < 8) { MessageBox.Show(f, "The password needs at least 8 characters.", title); continue; }
                    if (twice && a.Text != b.Text) { MessageBox.Show(f, "The two passwords are different.", title); continue; }
                    return a.Text;
                }
            }
        }
    }
}
