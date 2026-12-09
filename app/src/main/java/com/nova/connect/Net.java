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
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;

/** Wi-Fi and internet primitives. Uses the Android 9 Wi-Fi calls (allowed because targetSdk is 28). */
@SuppressWarnings("deprecation")
final class Net {
    static WifiManager wifi(Context c) { return (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE); }
    static ConnectivityManager cm(Context c) { return (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE); }

    static String clean(String ssid) {
        if (ssid == null || ssid.equals("<unknown ssid>")) return "";
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) return ssid.substring(1, ssid.length() - 1);
        return ssid;
    }

    static Network network(Context c, int transport) {
        for (Network n : cm(c).getAllNetworks()) {
            NetworkCapabilities nc = cm(c).getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(transport) && (transport == NetworkCapabilities.TRANSPORT_VPN || !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return n;
        }
        return null;
    }

    static boolean vpnOn(Context c) { return network(c, NetworkCapabilities.TRANSPORT_VPN) != null; }

    static boolean wifiConnected(Context c) {
        Network n = network(c, NetworkCapabilities.TRANSPORT_WIFI);
        if (n == null) return false;
        NetworkInfo i = cm(c).getNetworkInfo(n);
        return i != null && i.isConnected();
    }

    static boolean wired(Context c) {
        Network n = network(c, NetworkCapabilities.TRANSPORT_ETHERNET);
        if (n == null) return false;
        NetworkInfo i = cm(c).getNetworkInfo(n);
        return i != null && i.isConnected();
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

    /** Real internet test (through the VPN when one is on, otherwise through Wi-Fi only). Returns ms or -1. */
    static int internet(Context c) {
        for (String u : PROBES) {
            try {
                long t = System.nanoTime();
                Network n = vpnOn(c) ? null : network(c, NetworkCapabilities.TRANSPORT_WIFI);
                URL url = new URL(u);
                HttpURLConnection h = (HttpURLConnection) (n == null ? url.openConnection() : n.openConnection(url));
                h.setConnectTimeout(2500);
                h.setReadTimeout(2500);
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
        int id; String ssid; boolean visible; int rssi = -127; boolean fast;
    }

    /** The networks saved on this device, with signal strength for those in range. */
    static List<Saved> saved(Context c) {
        ArrayList<Saved> out = new ArrayList<>();
        try {
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf == null) return out;
            List<ScanResult> scan = wifi(c).getScanResults();
            HashSet<String> done = new HashSet<>();
            for (WifiConfiguration w : conf) {
                Saved s = new Saved();
                s.id = w.networkId;
                s.ssid = clean(w.SSID);
                if (s.ssid.isEmpty() || !done.add(s.ssid)) continue;
                if (scan != null) for (ScanResult r : scan)
                    if (s.ssid.equals(r.SSID) && r.level > s.rssi) { s.rssi = r.level; s.visible = true; s.fast = r.frequency > 4000; }
                out.add(s);
            }
        } catch (SecurityException ignored) { }
        return out;
    }

    /** Connects to a saved network and leaves all the other saved networks usable afterwards. */
    static boolean connect(Context c, int id, String ssid, int waitMs) {
        WifiManager w = wifi(c);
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
        reenableAll(c);
        return ok;
    }

    static void reenableAll(Context c) {
        try {
            List<WifiConfiguration> conf = wifi(c).getConfiguredNetworks();
            if (conf != null) for (WifiConfiguration x : conf) wifi(c).enableNetwork(x.networkId, false);
        } catch (SecurityException ignored) { }
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
