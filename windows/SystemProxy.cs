using System;
using System.Runtime.InteropServices;

namespace NovaConnect
{
    /// <summary>
    /// Points Windows at Nova's proxy and puts the earlier setting back afterwards. If Windows already uses a proxy or
    /// a setup script, Nova leaves it alone.
    /// </summary>
    static class SystemProxy
    {
        [DllImport("wininet.dll", SetLastError = true, CharSet = CharSet.Auto)] static extern bool InternetSetOption(IntPtr h, int option, IntPtr buffer, int length);
        [DllImport("wininet.dll", SetLastError = true, CharSet = CharSet.Auto)] static extern bool InternetQueryOption(IntPtr h, int option, IntPtr buffer, ref int length);

        [StructLayout(LayoutKind.Sequential)] struct FileTime { public int Low, High; }
        [StructLayout(LayoutKind.Explicit)] struct Value
        {
            [FieldOffset(0)] public int Number;
            [FieldOffset(0)] public IntPtr Text;
            [FieldOffset(0)] public FileTime Time;
        }
        [StructLayout(LayoutKind.Sequential)] struct Option { public int Id; public Value Value; }
        [StructLayout(LayoutKind.Sequential)] struct List { public int Size; public IntPtr Connection; public int Count; public int Error; public IntPtr Options; }

        const int PerConnection = 75, Changed = 39, Refresh = 37;
        const int Flags = 1, Server = 2, Bypass = 3, Script = 4;
        const int Direct = 1, Manual = 2, AutoScript = 4;
        const string Mine = "127.0.0.1:478";      // Nova's ports start with 478
        const string Skip = "<local>;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;192.168.*;169.254.*";

        public sealed class State { public int Flags; public string Server = "", Bypass = "", Script = ""; }

        public static State Read()
        {
            var options = new[] { new Option { Id = Flags }, new Option { Id = Server }, new Option { Id = Bypass }, new Option { Id = Script } };
            int size = Marshal.SizeOf(typeof(Option));
            var block = Marshal.AllocHGlobal(size * options.Length);
            var list = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(List)));
            try
            {
                for (int i = 0; i < options.Length; i++) Marshal.StructureToPtr(options[i], IntPtr.Add(block, i * size), false);
                var l = new List { Size = Marshal.SizeOf(typeof(List)), Count = options.Length, Options = block };
                Marshal.StructureToPtr(l, list, false);
                int len = l.Size;
                if (!InternetQueryOption(IntPtr.Zero, PerConnection, list, ref len)) throw new Exception("Windows did not give its proxy setting (" + Marshal.GetLastWin32Error() + ")");
                var s = new State();
                for (int i = 0; i < options.Length; i++)
                {
                    var o = (Option)Marshal.PtrToStructure(IntPtr.Add(block, i * size), typeof(Option));
                    if (i == 0) { s.Flags = o.Value.Number; continue; }
                    var text = o.Value.Text == IntPtr.Zero ? "" : Marshal.PtrToStringAuto(o.Value.Text);
                    if (o.Value.Text != IntPtr.Zero) Marshal.FreeHGlobal(o.Value.Text);
                    if (i == 1) s.Server = text; else if (i == 2) s.Bypass = text; else s.Script = text;
                }
                return s;
            }
            finally { Marshal.FreeHGlobal(block); Marshal.FreeHGlobal(list); }
        }

        static void Write(State s)
        {
            var options = new[]
            {
                new Option { Id = Flags, Value = new Value { Number = s.Flags } },
                new Option { Id = Server, Value = new Value { Text = Marshal.StringToHGlobalAuto(s.Server) } },
                new Option { Id = Bypass, Value = new Value { Text = Marshal.StringToHGlobalAuto(s.Bypass) } },
                new Option { Id = Script, Value = new Value { Text = Marshal.StringToHGlobalAuto(s.Script) } }
            };
            int size = Marshal.SizeOf(typeof(Option));
            var block = Marshal.AllocHGlobal(size * options.Length);
            var list = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(List)));
            try
            {
                for (int i = 0; i < options.Length; i++) Marshal.StructureToPtr(options[i], IntPtr.Add(block, i * size), false);
                var l = new List { Size = Marshal.SizeOf(typeof(List)), Count = options.Length, Options = block };
                Marshal.StructureToPtr(l, list, false);
                if (!InternetSetOption(IntPtr.Zero, PerConnection, list, l.Size)) throw new Exception("Windows refused the proxy setting (" + Marshal.GetLastWin32Error() + ")");
                InternetSetOption(IntPtr.Zero, Changed, IntPtr.Zero, 0);
                InternetSetOption(IntPtr.Zero, Refresh, IntPtr.Zero, 0);
            }
            finally
            {
                for (int i = 1; i < options.Length; i++) Marshal.FreeHGlobal(options[i].Value.Text);
                Marshal.FreeHGlobal(block);
                Marshal.FreeHGlobal(list);
            }
        }

        static bool Ours(State s) { return (s.Flags & Manual) != 0 && s.Server.StartsWith(Mine); }

        /// <summary>Returns null on success, otherwise why Nova did not change anything.</summary>
        public static string Use(int port)
        {
            var now = Read();
            var server = "127.0.0.1:" + port;
            if (Ours(now) && now.Server == server) return null;
            if (!Ours(now))
            {
                if ((now.Flags & Manual) != 0 && now.Server.Length > 0) return "Windows already uses a proxy";
                if ((now.Flags & AutoScript) != 0 && now.Script.Length > 0) return "Windows uses a proxy setup script";
                Cfg.Set("proxyBefore", now.Flags + "\n" + now.Server + "\n" + now.Bypass + "\n" + now.Script);
            }
            Write(new State { Flags = Direct | Manual, Server = server, Bypass = Skip, Script = "" });
            return null;
        }

        /// <summary>Puts the earlier setting back, only if Windows still points at Nova.</summary>
        public static void Restore()
        {
            try
            {
                if (!Ours(Read())) return;
                var p = Cfg.Str("proxyBefore").Split('\n');
                int flags;
                if (p.Length == 4 && int.TryParse(p[0], out flags)) Write(new State { Flags = flags, Server = p[1], Bypass = p[2], Script = p[3] });
                else Write(new State { Flags = Direct });
            }
            catch (Exception e) { Logs.Event("error", "", "restoring the proxy setting: " + e.Message); }
        }
    }
}
