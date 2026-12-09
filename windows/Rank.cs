using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;

namespace NovaConnect
{
    /// <summary>"Best performance": signal plus what was measured before. "My order": your list first.</summary>
    static class Rank
    {
        public static bool MyOrder { get { return Cfg.Num("mode", 0) == 1; } }
        public static int Latency(string n) { return Cfg.Num("lat_" + n, 0); }

        public static void Sample(string n, int ms)
        {
            if (n.Length == 0) return;
            int old = Latency(n);
            Cfg.Set("lat_" + n, old == 0 ? ms : (old * 9 + ms) / 10);
        }

        public static void Drop(string n)
        {
            if (n.Length == 0) return;
            Cfg.Set("drop_" + n, Math.Min(5, Cfg.Num("drop_" + n, 0) + 1));
            Cfg.Set("dropAt_" + n, DateTime.UtcNow.Ticks);
        }

        public static void Speed(string n, double mbps) { if (n.Length > 0) Cfg.Set("spd_" + n, (int)Math.Round(mbps)); }

        public static int Score(Wlan.Network n)
        {
            int v = n.Signal;
            v -= Math.Min(50, Latency(n.Profile) / 30);
            v += Math.Min(25, Cfg.Num("spd_" + n.Profile, 0) / 3);
            if (DateTime.UtcNow.Ticks - Cfg.Long("dropAt_" + n.Profile) < TimeSpan.TicksPerDay) v -= Cfg.Num("drop_" + n.Profile, 0) * 7;
            return v;
        }

        /// <summary>Best first.</summary>
        public static List<Wlan.Network> Sort(List<Wlan.Network> all)
        {
            var order = MyOrder ? Cfg.List("order") : new List<string>();
            return all.OrderBy(n => order.Contains(n.Profile) ? order.IndexOf(n.Profile) : 999)
                .ThenBy(n => n.Open).ThenByDescending(n => n.Visible).ThenByDescending(n => Score(n)).ToList();
        }
    }

    /// <summary>Speeds are measured in Mbps and shown as MB/s (default), KB/s or Mbps.</summary>
    static class Units
    {
        public static readonly string[] Names = { "MB/s", "KB/s", "Mbps" };
        static int Unit { get { return Math.Max(0, Math.Min(2, Cfg.Num("unit", 0))); } }
        public static string Name { get { return Names[Unit]; } }

        public static string Value(double mbps)
        {
            var c = CultureInfo.InvariantCulture;
            return Unit == 0 ? (mbps / 8).ToString("0.00", c) : Unit == 1 ? (mbps * 125).ToString("0", c) : mbps.ToString("0.0", c);
        }

        public static string Stored(string v)
        {
            if (v == "failed") return "Test failed";
            double d;
            return double.TryParse(v, NumberStyles.Float, CultureInfo.InvariantCulture, out d) ? Value(d) + " " + Name : "-";
        }

        public static string Traffic(long bytesPerSecond) { return Value(bytesPerSecond * 8 / 1000000.0) + " " + Name; }
    }
}
