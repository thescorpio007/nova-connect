package com.nova.connect;

import android.content.Context;
import android.location.LocationManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import java.util.*;

/**
 * TEST: switching with Location off. Android then hides every name and the saved list, so while Location is on Nova
 * notes the internal numbers of the protected saved networks, and with Location off tries them one by one.
 * The numbers are only trusted until the device restarts, because Android may give them out differently afterwards.
 */
@SuppressWarnings("deprecation")
final class Blind {
    static final class Entry {
        final int id; final String ssid;
        Entry(int id, String ssid) { this.id = id; this.ssid = ssid; }
    }

    static boolean locationOn(Context c) {
        LocationManager l = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (l == null) return true;
        try { return l.isProviderEnabled("gps") || l.isProviderEnabled("network"); } catch (Exception e) { return true; }
    }

    /** Older Android would switch the other saved networks off, so this is for Android 10 and newer only. */
    static boolean active(Context c) { return Build.VERSION.SDK_INT >= 29 && !locationOn(c); }

    private static int boot(Context c) { return Settings.Global.getInt(c.getContentResolver(), "boot_count", -1); }

    /** Called while Location is on. */
    static void remember(Context c) {
        if (!locationOn(c)) return;
        List<Net.Saved> all = Net.saved(c);
        if (all.isEmpty() || Net.viaShizuku) return;
        Rank.sort(c, all);
        List<String> never = Rank.list(c, "never");
        StringBuilder s = new StringBuilder();
        for (Net.Saved n : all)
            if (!n.open && !never.contains(n.ssid)) s.append(n.id).append('\t').append(n.ssid.replace('\n', ' ')).append('\n');
        P.set(c, "blindList", s.toString());
        P.set(c, "blindBoot", boot(c));
    }

    /** Empty when nothing was noted since the device started. */
    static List<Entry> list(Context c) {
        ArrayList<Entry> out = new ArrayList<>();
        if (P.num(c, "blindBoot", -2) != boot(c)) return out;
        List<String> never = Rank.list(c, "never");
        for (String line : P.str(c, "blindList", "").split("\n")) {
            String[] p = line.split("\t", 2);
            if (p.length < 2 || never.contains(p[1])) continue;
            try { out.add(new Entry(Integer.parseInt(p[0]), p[1])); } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    /**
     * Leaves the Wi-Fi in use and joins the saved network with this number. 1 = joined, 0 = could not join,
     * -1 = Android did not leave the old network, so nothing can be told.
     */
    static int join(Context c, int id) {
        WifiManager w = Net.wifi(c);
        w.disconnect();
        for (int i = 0; i < 12 && Net.wifiConnected(c); i++) Net.sleep(250);
        boolean stayed = Net.wifiConnected(c);
        boolean asked = w.enableNetwork(id, true);
        w.reconnect();
        if (!asked) return 0;
        if (stayed) { Net.sleep(4000); }
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            Net.sleep(250);
            WifiInfo i = w.getConnectionInfo();
            if (i != null && i.getIpAddress() != 0 && Net.wifiConnected(c)) {
                if (open(i)) { w.disconnect(); return 0; }      // never an open network
                return stayed ? -1 : 1;
            }
        }
        return 0;
    }

    private static boolean open(WifiInfo i) {
        if (Build.VERSION.SDK_INT < 31) return false;
        int type = i.getCurrentSecurityType();
        return type == 0 /* open */ || type == 6 /* OWE */;
    }
}
