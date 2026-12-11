using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

namespace NovaConnect
{
    /// <summary>The Windows Wi-Fi interface (wlanapi.dll). Passwords stay inside Windows: only profile names are used.</summary>
    static class Wlan
    {
        [DllImport("wlanapi.dll")] static extern int WlanOpenHandle(int version, IntPtr reserved, out int negotiated, out IntPtr handle);
        [DllImport("wlanapi.dll")] static extern int WlanCloseHandle(IntPtr handle, IntPtr reserved);
        [DllImport("wlanapi.dll")] static extern void WlanFreeMemory(IntPtr memory);
        [DllImport("wlanapi.dll")] static extern int WlanEnumInterfaces(IntPtr handle, IntPtr reserved, out IntPtr list);
        [DllImport("wlanapi.dll")] static extern int WlanGetAvailableNetworkList(IntPtr handle, ref Guid iface, int flags, IntPtr reserved, out IntPtr list);
        [DllImport("wlanapi.dll")] static extern int WlanGetProfileList(IntPtr handle, ref Guid iface, IntPtr reserved, out IntPtr list);
        [DllImport("wlanapi.dll")] static extern int WlanScan(IntPtr handle, ref Guid iface, IntPtr ssid, IntPtr ie, IntPtr reserved);
        [DllImport("wlanapi.dll")] static extern int WlanQueryInterface(IntPtr handle, ref Guid iface, int opcode, IntPtr reserved, out int size, out IntPtr data, IntPtr valueType);
        [DllImport("wlanapi.dll")] static extern int WlanDisconnect(IntPtr handle, ref Guid iface, IntPtr reserved);
        [DllImport("wlanapi.dll")] static extern int WlanConnect(IntPtr handle, ref Guid iface, ref ConnectionParameters p, IntPtr reserved);

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct InterfaceInfo
        {
            public Guid Id;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string Description;
            public int State;
        }

        [StructLayout(LayoutKind.Sequential)]
        struct Ssid
        {
            public int Length;
            [MarshalAs(UnmanagedType.ByValArray, SizeConst = 32)] public byte[] Bytes;
            public override string ToString() { return Bytes == null ? "" : Encoding.UTF8.GetString(Bytes, 0, Math.Min(Length, 32)); }
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct Available
        {
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string ProfileName;
            public Ssid Ssid;
            public int BssType;
            public int BssCount;
            public int Connectable;
            public int Reason;
            public int PhyCount;
            [MarshalAs(UnmanagedType.ByValArray, SizeConst = 8)] public int[] PhyTypes;
            public int MorePhy;
            public int SignalQuality;
            public int Security;
            public int AuthAlgorithm;
            public int CipherAlgorithm;
            public int Flags;
            public int Reserved;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct Profile
        {
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string Name;
            public int Flags;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct ConnectionParameters
        {
            public int Mode;
            [MarshalAs(UnmanagedType.LPWStr)] public string Profile;
            public IntPtr Ssid;
            public IntPtr Bssids;
            public int BssType;
            public int Flags;
        }

        public sealed class Network { public string Profile; public int Signal; public bool Visible; public bool Open; }
        public sealed class Current { public string Profile = ""; public string Mac = ""; public int Signal = -1; public bool Connected; public bool Open; }

        static IntPtr handle;
        public static string LastError = "";

        static bool Open()
        {
            if (handle != IntPtr.Zero) return true;
            int v;
            try
            {
                int r = WlanOpenHandle(2, IntPtr.Zero, out v, out handle);
                if (r != 0) { handle = IntPtr.Zero; LastError = "Wi-Fi service error " + r; return false; }
                return true;
            }
            catch (DllNotFoundException) { LastError = "This computer has no Wi-Fi service"; return false; }
        }

        static bool Interface(out Guid id)
        {
            id = Guid.Empty;
            if (!Open()) return false;
            IntPtr p;
            int r = WlanEnumInterfaces(handle, IntPtr.Zero, out p);
            if (r != 0) { LastError = "Wi-Fi service error " + r; WlanCloseHandle(handle, IntPtr.Zero); handle = IntPtr.Zero; return false; }
            try
            {
                if (Marshal.ReadInt32(p) == 0) { LastError = "No Wi-Fi adapter"; return false; }
                var i = (InterfaceInfo)Marshal.PtrToStructure(IntPtr.Add(p, 8), typeof(InterfaceInfo));
                id = i.Id;
                return true;
            }
            finally { WlanFreeMemory(p); }
        }

        public sealed class Adapter { public Guid Id; public string Name; }

        public static List<Adapter> Adapters()
        {
            var list = new List<Adapter>();
            if (!Open()) return list;
            IntPtr p;
            if (WlanEnumInterfaces(handle, IntPtr.Zero, out p) != 0) return list;
            try
            {
                int n = Marshal.ReadInt32(p), size = Marshal.SizeOf(typeof(InterfaceInfo));
                for (int k = 0; k < n; k++)
                {
                    var i = (InterfaceInfo)Marshal.PtrToStructure(IntPtr.Add(p, 8 + k * size), typeof(InterfaceInfo));
                    list.Add(new Adapter { Id = i.Id, Name = i.Description });
                }
            }
            finally { WlanFreeMemory(p); }
            return list;
        }

        /// <summary>The adapter the watcher looks after (the first one Windows lists).</summary>
        public static string PrimaryId { get { Guid id; return Interface(out id) ? id.ToString("B") : ""; } }

        static bool Denied(int r)
        {
            if (r == 5) LastError = "Turn on Location and 'Let desktop apps access your location' in Windows settings";
            return r != 0;
        }

        public static Current Connection()
        {
            Guid id;
            return Interface(out id) ? Connection(id) : new Current();
        }

        public static Current Connection(Guid id)
        {
            var c = new Current();
            int size; IntPtr p;
            int r = WlanQueryInterface(handle, ref id, 7 /* current connection */, IntPtr.Zero, out size, out p, IntPtr.Zero);
            if (r == 5) Denied(r);
            if (r != 0) return c;
            try
            {
                // state(4) mode(4) profile(256 chars) ssid(36) bssType(4) bssid(6+2) phy(4) phyIndex(4) signal(4)
                LastError = "";
                c.Connected = Marshal.ReadInt32(p) == 1;
                c.Profile = Marshal.PtrToStringUni(IntPtr.Add(p, 8));
                c.Signal = Marshal.ReadInt32(p, 8 + 512 + 36 + 4 + 8 + 4 + 4);
                if (c.Connected)
                {
                    var mac = new byte[6];
                    Marshal.Copy(IntPtr.Add(p, 560), mac, 0, 6);
                    c.Mac = BitConverter.ToString(mac).Replace('-', ':');
                    c.Open = Marshal.ReadInt32(p, 588) == 0;     // security attributes: not enabled
                }
                return c;
            }
            finally { WlanFreeMemory(p); }
        }

        /// <summary>Saved profiles, with the signal of those in range.</summary>
        public static List<Network> Saved()
        {
            Guid id;
            return Interface(out id) ? Saved(id) : new List<Network>();
        }

        public static List<Network> Saved(Guid id)
        {
            var list = new List<Network>();
            IntPtr p;
            int r = WlanGetProfileList(handle, ref id, IntPtr.Zero, out p);
            if (Denied(r)) return list;
            try
            {
                int n = Marshal.ReadInt32(p);
                int size = Marshal.SizeOf(typeof(Profile));
                for (int i = 0; i < n; i++)
                {
                    var x = (Profile)Marshal.PtrToStructure(IntPtr.Add(p, 8 + i * size), typeof(Profile));
                    list.Add(new Network { Profile = x.Name });
                }
            }
            finally { WlanFreeMemory(p); }

            r = WlanGetAvailableNetworkList(handle, ref id, 0, IntPtr.Zero, out p);
            if (Denied(r)) return list;
            try
            {
                int n = Marshal.ReadInt32(p);
                int size = Marshal.SizeOf(typeof(Available));
                for (int i = 0; i < n; i++)
                {
                    var a = (Available)Marshal.PtrToStructure(IntPtr.Add(p, 8 + i * size), typeof(Available));
                    var name = string.IsNullOrEmpty(a.ProfileName) ? a.Ssid.ToString() : a.ProfileName;
                    foreach (var s in list)
                        if (s.Profile == name)
                        {
                            if (a.Security == 0) s.Open = true;
                            if (a.SignalQuality >= s.Signal) { s.Signal = a.SignalQuality; s.Visible = true; }
                        }
                }
            }
            finally { WlanFreeMemory(p); }
            return list;
        }

        public static void Scan()
        {
            Guid id;
            if (Interface(out id)) Denied(WlanScan(handle, ref id, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero));
        }

        public static void Disconnect()
        {
            Guid id;
            if (Interface(out id)) Disconnect(id);
        }

        public static void Disconnect(Guid id) { Denied(WlanDisconnect(handle, ref id, IntPtr.Zero)); }

        public static bool Connect(string profile)
        {
            Guid id;
            return Interface(out id) && Connect(profile, id);
        }

        public static bool Connect(string profile, Guid id)
        {
            var p = new ConnectionParameters { Mode = 0 /* profile */, Profile = profile, BssType = 1 /* infrastructure */ };
            return !Denied(WlanConnect(handle, ref id, ref p, IntPtr.Zero));
        }
    }
}
