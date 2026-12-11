package com.nova.connect;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;

/** Wi-Fi and internet primitives. Uses the Android 9 Wi-Fi calls (allowed because targetSdk is 28). */
@SuppressWarnings("deprecation")
final class Net {
    static WifiManager wifi(Context c) { return (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE); }
    static ConnectivityManager cm(Context c) { return (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE); }

    static String clean(String ssid) {
        if (ssid == null || ssid.equals("<unknown ssid>") || ssid.equals("0x")) return "";
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) return ssid.substring(1, ssid.length() - 1);
        return ssid;
    }

    /** The access point's address, or empty when Android hides it. */
    static String mac(WifiInfo i) {
        String m = i == null ? null : i.getBSSID();
        return m == null || m.equals("02:00:00:00:00:00") || m.equals("00:00:00:00:00:00") ? "" : m.toUpperCase(Locale.US);
    }

    static Network network(Context c, int transport) {
        for (Network n : cm(c).getAllNetworks()) {
            NetworkCapabilities nc = cm(c).getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(transport) && (transport == NetworkCapabilities.TRANSPORT_VPN || !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return n;
        }
        return null;
    }

    private static boolean up(Context c, int transport) {
        Network n = network(c, transport);
        if (n == null) return false;
        NetworkInfo i = cm(c).getNetworkInfo(n);
        return i != null && i.isConnected();
    }

    static boolean vpnOn(Context c) { return network(c, NetworkCapabilities.TRANSPORT_VPN) != null; }
    static boolean wifiConnected(Context c) { return up(c, NetworkCapabilities.TRANSPORT_WIFI); }
    static boolean wired(Context c) { return up(c, NetworkCapabilities.TRANSPORT_ETHERNET); }
    static boolean cellularUp(Context c) { return up(c, NetworkCapabilities.TRANSPORT_CELLULAR); }

    /** The telephony service of the SIM that carries data (matters with two SIMs). */
    private static TelephonyManager dataSim(Context c) {
        TelephonyManager t = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
        if (t != null && Build.VERSION.SDK_INT >= 24) {
            int id = SubscriptionManager.getDefaultDataSubscriptionId();
            if (id >= 0) return t.createForSubscriptionId(id);
        }
        return t;
    }

    /** True when this device has a SIM and mobile data is switched on. */
    static boolean dataAvailable(Context c) {
        try {
            TelephonyManager t = dataSim(c);
            if (t == null || t.getSimState() != TelephonyManager.SIM_STATE_READY) return false;
            if (Build.VERSION.SDK_INT >= 26) {
                try { return t.isDataEnabled(); } catch (SecurityException ignored) { }
            }
            return Settings.Global.getInt(c.getContentResolver(), "mobile_data", 1) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean roaming(Context c) {
        try {
            TelephonyManager t = dataSim(c);
            return t != null && t.isNetworkRoaming();
        } catch (Exception e) {
            return false;
        }
    }

    static String gateway(Context c) {
        int g = wifi(c).getDhcpInfo() == null ? 0 : wifi(c).getDhcpInfo().gateway;
        if (g == 0) return "";
        return (g & 255) + "." + ((g >> 8) & 255) + "." + ((g >> 16) & 255) + "." + ((g >> 24) & 255);
    }

    /** One ping to the router. Returns the time in ms, or -1 when there is no answer within 1 s. */
    static int ping(String host) {
        if (host.isEmpty()) return -1;
        Process p = null;
        try {
            long t = System.nanoTime();
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/ping", "-n", "-c", "1", "-W", "1", host});
            int code = p.waitFor();
            return code == 0 ? (int) Math.max(1, (System.nanoTime() - t) / 1_000_000) : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static final String[] PROBES = {"https://www.google.com/generate_204", "https://cp.cloudflare.com/generate_204"};

    /** Real internet test (through the VPN when one is on, otherwise through Wi-Fi when there is one). Returns ms or -1. */
    static int internet(Context c) {
        for (String u : PROBES) {
            try {
                long t = System.nanoTime();
                Network n = vpnOn(c) ? null : network(c, NetworkCapabilities.TRANSPORT_WIFI);
                URL url = new URL(u);
                HttpURLConnection h = (HttpURLConnection) (n == null ? url.openConnection() : n.openConnection(url));
                h.setConnectTimeout(3000);
                h.setReadTimeout(3000);
                h.setUseCaches(false);
                h.setInstanceFollowRedirects(false);
                h.setRequestProperty("Connection", "close");
                int code = h.getResponseCode();
                h.disconnect();
                if (code == 204) return (int) ((System.nanoTime() - t) / 1_000_000);
            } catch (Exception ignored) { }
        }
        return -1;
    }

    private static final ArrayDeque<Integer> window = new ArrayDeque<>();

    /** Keeps the last 60 internet checks (-1 = lost). */
    static synchronized void quality(int ms) {
        window.addLast(ms);
        while (window.size() > 60) window.removeFirst();
    }

    static synchronized String variation() {
        int last = -1, sum = 0, n = 0;
        for (int v : window) {
            if (v < 0) continue;
            if (last >= 0) { sum += Math.abs(v - last); n++; }
            last = v;
        }
        return n == 0 ? "-" : (sum / n) + " ms";
    }

    static synchronized String lostPercent() {
        int lost = 0;
        for (int v : window) if (v < 0) lost++;
        return window.isEmpty() ? "-" : (lost * 100 / window.size()) + " %";
    }

    static WifiInfo info(Context c) { return wifi(c).getConnectionInfo(); }

    static final class Saved {
        int id; String ssid; boolean visible, fast, open, via; int rssi = -127; String mac = "";
    }

    /** No password (or only opportunistic encryption, which does not prove who the network is). */
    private static boolean openScan(String caps) {
        if (caps == null) return false;
        if (caps.contains("OWE")) return true;
        return !(caps.contains("WPA") || caps.contains("RSN") || caps.contains("WEP") || caps.contains("PSK")
            || caps.contains("EAP") || caps.contains("SAE") || caps.contains("CERT"));
    }

    private static boolean openConfig(WifiConfiguration w) {
        if (w.allowedKeyManagement.get(9 /* OWE */)) return true;
        if (!w.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)) return false;
        if (w.wepKeys != null) for (String k : w.wepKeys) if (k != null && !k.isEmpty()) return false;
        return true;
    }

    /** True when the network in use has no password. */
    static boolean currentOpen(Context c, WifiInfo i) {
        try {
            String bssid = i.getBSSID();
            List<ScanResult> scan = wifi(c).getScanResults();
            if (scan != null && bssid != null) for (ScanResult r : scan)
                if (bssid.equalsIgnoreCase(r.BSSID)) return openScan(r.capabilities);
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf != null) for (WifiConfiguration w : conf)
                if (w.networkId == i.getNetworkId()) return openConfig(w);
        } catch (SecurityException ignored) { }
        return false;
    }

    /** The networks saved on this device, with signal strength for those in range. */
    static List<Saved> saved(Context c) {
        ArrayList<Saved> out = new ArrayList<>();
        List<WifiConfiguration> conf;
        try { conf = wifi(c).getConfiguredNetworks(); }
        catch (Exception e) { return out; }
        viaShizuku = false;
        if ((conf == null || conf.isEmpty()) && Build.VERSION.SDK_INT >= 29 && Shizuku.usable(c)) {
            // Android hides the list from apps: read it with the shell rights that Shizuku gives
            List<ScanResult> sc = null;
            try { sc = wifi(c).getScanResults(); } catch (Exception ignored) { }
            for (String[] e : Shizuku.saved(c)) {
                Saved s = new Saved();
                try { s.id = Integer.parseInt(e[0]); } catch (NumberFormatException x) { continue; }
                s.ssid = e[1];
                s.via = true;
                s.open = e[2].startsWith("open") || e[2].startsWith("owe");
                if (sc != null) for (ScanResult r : sc)
                    if (s.ssid.equals(r.SSID) && r.level > s.rssi) { s.rssi = r.level; s.visible = true; s.fast = r.frequency > 4000; s.mac = r.BSSID.toUpperCase(Locale.US); }
                out.add(s);
            }
            viaShizuku = !out.isEmpty();
            return out;
        }
        if (conf == null) return out;
        List<ScanResult> scan = null;
        try { scan = wifi(c).getScanResults(); }          // without it the list is still shown, only without signal
        catch (Exception ignored) { }
        HashSet<String> done = new HashSet<>();
        for (WifiConfiguration w : conf) {
            Saved s = new Saved();
            s.id = w.networkId;
            s.ssid = clean(w.SSID);
            if (s.ssid.isEmpty() || !done.add(s.ssid)) continue;
            s.open = openConfig(w);
            if (scan != null) for (ScanResult r : scan)
                if (s.ssid.equals(r.SSID) && r.level > s.rssi) { s.rssi = r.level; s.visible = true; s.fast = r.frequency > 4000; s.mac = r.BSSID.toUpperCase(Locale.US); }
            out.add(s);
        }
        return out;
    }

    static volatile boolean viaShizuku;

    /** True when Nova can really join this network: the normal way, or with a password typed by the user. */
    static boolean canConnect(Context c, Saved s) { return !s.via || (Secrets.available() && Secrets.has(c, s.ssid)); }

    /** At least one other protected saved network that Nova could join. */
    static boolean anyUsable(Context c, String current) {
        List<String> never = Arrays.asList(P.str(c, "never", "").split("\n"));
        for (Saved s : saved(c)) if (!s.open && !s.ssid.equals(current) && !never.contains(s.ssid) && canConnect(c, s)) return true;
        return false;
    }

    /** What Android answers when Nova asks for the saved list: for the report and the empty Networks page. */
    static String listCheck(Context c) {
        StringBuilder s = new StringBuilder("Android API " + Build.VERSION.SDK_INT + ", app target " + c.getApplicationInfo().targetSdkVersion
            + ", user " + android.os.Process.myUid() / 100000);
        try {
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf == null) s.append("\nSaved list: Android gave nothing");
            else {
                int named = 0;
                for (WifiConfiguration w : conf) if (!clean(w.SSID).isEmpty()) named++;
                s.append("\nSaved list: ").append(conf.size()).append(" entries, ").append(named).append(" with a name");
            }
        } catch (Exception e) { s.append("\nSaved list refused: ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()); }
        try {
            List<ScanResult> scan = wifi(c).getScanResults();
            s.append("\nNearby networks seen: ").append(scan == null ? "nothing" : String.valueOf(scan.size()));
        } catch (Exception e) { s.append("\nScan refused: ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()); }
        try {
            WifiInfo i = wifi(c).getConnectionInfo();
            s.append("\nNumber of the network in use: ").append(i == null ? "-" : String.valueOf(i.getNetworkId()));
        } catch (Exception e) { s.append("\nNetwork in use refused: ").append(e.getMessage()); }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                android.app.AppOpsManager ops = (android.app.AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
                for (String op : new String[]{"android:fine_location", "android:coarse_location"}) {
                    int m = ops.unsafeCheckOpNoThrow(op, android.os.Process.myUid(), c.getPackageName());
                    s.append("\n").append(op.substring(8)).append(" use: ").append(m == 0 ? "allowed" : m == 4 ? "only while open" : "blocked (" + m + ")");
                }
            } catch (Exception e) { s.append("\nLocation use: ").append(e.getMessage()); }
        }
        return s.toString();
    }

    /** Connects to a saved network and leaves the other protected saved networks usable afterwards. */
    static boolean connect(Context c, int id, String ssid, int waitMs) {
        WifiManager w = wifi(c);
        if (viaShizuku) {
            String pw = Secrets.available() ? Secrets.get(c, ssid) : null;
            if (pw == null || !Shizuku.usable(c)) return false;
            Shizuku.connect(ssid, pw);
            long until = System.currentTimeMillis() + waitMs;
            while (System.currentTimeMillis() < until) {
                sleep(250);
                WifiInfo i = w.getConnectionInfo();
                if (i != null && ssid.equals(clean(i.getSSID())) && i.getIpAddress() != 0 && wifiConnected(c)) return true;
            }
            return false;
        }
        HashSet<Integer> leave = keepOff(c);
        w.disconnect();
        boolean asked = w.enableNetwork(id, true);
        w.reconnect();
        long end = System.currentTimeMillis() + waitMs;
        boolean ok = false;
        while (asked && System.currentTimeMillis() < end) {
            sleep(250);
            WifiInfo i = w.getConnectionInfo();
            if (i != null && ssid.equals(clean(i.getSSID())) && i.getIpAddress() != 0 && wifiConnected(c)) { ok = true; break; }
        }
        reenable(c, leave);
        return ok;
    }

    /** Networks that must not be switched back on: open ones, "Never" ones and those already switched off. */
    private static HashSet<Integer> keepOff(Context c) {
        HashSet<Integer> out = new HashSet<>();
        try {
            List<String> never = Arrays.asList(P.str(c, "never", "").split("\n"));
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf != null) for (WifiConfiguration x : conf)
                if (openConfig(x) || never.contains(clean(x.SSID)) || (x.status == WifiConfiguration.Status.DISABLED && !P.on(c, "switching", false))) out.add(x.networkId);
        } catch (SecurityException ignored) { }
        P.set(c, "switching", true);
        return out;
    }

    private static void reenable(Context c, HashSet<Integer> leave) {
        try {
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf != null) for (WifiConfiguration x : conf) if (!leave.contains(x.networkId)) wifi(c).enableNetwork(x.networkId, false);
        } catch (SecurityException ignored) { }
        P.set(c, "switching", false);
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
