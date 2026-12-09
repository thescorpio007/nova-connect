package com.nova.connect;

import android.content.Context;
import java.util.*;

/**
 * Which network is best. "Best performance": signal plus what was measured on that network before.
 * "My order": your numbered list first, performance only for the others.
 */
final class Rank {
    static boolean myOrder(Context c) { return P.num(c, "mode", 0) == 1; }

    static List<String> list(Context c, String key) {
        ArrayList<String> l = new ArrayList<>();
        for (String s : P.str(c, key, "").split("\n")) if (!s.isEmpty()) l.add(s);
        return l;
    }

    /** Average internet answer measured on this network, or 0 when unknown. */
    static int latency(Context c, String ssid) { return P.num(c, "lat_" + ssid, 0); }

    static void sample(Context c, String ssid, int ms) {
        if (ssid.isEmpty()) return;
        int old = latency(c, ssid);
        P.set(c, "lat_" + ssid, old == 0 ? ms : (old * 9 + ms) / 10);
    }

    static void drop(Context c, String ssid) {
        if (ssid.isEmpty()) return;
        P.set(c, "drop_" + ssid, Math.min(5, P.num(c, "drop_" + ssid, 0) + 1));
        P.set(c, "dropAt_" + ssid, System.currentTimeMillis());
    }

    static void speed(Context c, String ssid, double mbps) {
        if (!ssid.isEmpty()) P.set(c, "spd_" + ssid, (int) Math.round(mbps));
    }

    static int score(Context c, Net.Saved s) {
        int v = s.rssi + (s.fast && s.rssi > -70 ? 8 : 0);
        v -= Math.min(30, latency(c, s.ssid) / 50);
        v += Math.min(15, P.num(c, "spd_" + s.ssid, 0) / 5);
        if (System.currentTimeMillis() - P.time(c, "dropAt_" + s.ssid) < 24 * 3600_000L) v -= P.num(c, "drop_" + s.ssid, 0) * 4;
        return v;
    }

    /** Best first. */
    static void sort(Context c, List<Net.Saved> all) {
        List<String> order = myOrder(c) ? list(c, "order") : new ArrayList<String>();
        HashMap<String, Integer> sc = new HashMap<>();
        for (Net.Saved s : all) sc.put(s.ssid, score(c, s));
        Collections.sort(all, (a, b) -> {
            int x = order.indexOf(a.ssid), y = order.indexOf(b.ssid);
            if (x != y) return (x < 0 ? 999 : x) - (y < 0 ? 999 : y);
            if (a.open != b.open) return a.open ? 1 : -1;
            if (a.visible != b.visible) return a.visible ? -1 : 1;
            return sc.get(b.ssid) - sc.get(a.ssid);
        });
    }
}
