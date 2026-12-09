package com.nova.connect;

import android.content.Context;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Speed test (Cloudflare) and internet location (from the public IP address). */
final class Speed {
    private static final AtomicBoolean busy = new AtomicBoolean();
    static volatile String progress = "";

    private static HttpURLConnection open(String u) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
        h.setConnectTimeout(8000);
        h.setReadTimeout(15000);
        h.setRequestProperty("User-Agent", "NovaConnect");
        return h;
    }

    static void location(Context c) throws Exception {
        HttpURLConnection h = open("https://ipwho.is/");
        String body;
        try (InputStream in = h.getInputStream()) { body = new String(Updater.read(in), "UTF-8"); }
        JSONObject o = new JSONObject(body);
        if (!o.optBoolean("success", true)) throw new Exception(o.optString("message", "location service refused"));
        JSONObject con = o.optJSONObject("connection");
        String country = o.optString("country"), city = o.optString("city");
        String old = P.str(c, "locCountry", "");
        P.set(c, "locIp", o.optString("ip"));
        P.set(c, "locCountry", country);
        P.set(c, "locCity", city);
        P.set(c, "locIsp", con == null ? "" : con.optString("isp"));
        P.set(c, "locAt", Logs.now());
        if (!old.isEmpty() && !old.equals(country)) {
            Logs.event(c, "location", MonitorService.S.network, "internet location changed from " + old + " to " + country);
            if (P.on(c, "warnPlace", true)) Updater.note(c, 21, "Internet location changed", old + " to " + country, "speed");
        }
    }

    /** Returns a one-line result. Uses about 25 MB or less. */
    static String test(Context c) {
        if (!busy.compareAndSet(false, true)) return "A test is already running";
        try {
            progress = "Checking the location";
            try { location(c); } catch (Exception e) { Logs.event(c, "error", "", "location: " + e.getMessage()); }

            progress = "Testing download";
            String on = MonitorService.S.onData ? "Mobile data" : MonitorService.S.network;
            HttpURLConnection h = open("https://speed.cloudflare.com/__down?bytes=" + P.num(c, "dataMb", 25) * 800_000L);
            if (h.getResponseCode() != 200) throw new Exception("the test server answered " + h.getResponseCode());
            long bytes = 0, t = System.nanoTime();
            byte[] buf = new byte[65536];
            try (InputStream in = h.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) { bytes += n; if (System.nanoTime() - t > 8_000_000_000L) break; }
            }
            if (bytes < 100_000) throw new Exception("the download did not complete");
            double down = bytes * 8.0 / ((System.nanoTime() - t) / 1000.0);
            h.disconnect();

            progress = "Testing upload";
            h = open("https://speed.cloudflare.com/__up");
            h.setDoOutput(true);
            h.setRequestMethod("POST");
            int size = (int) Math.max(500_000, Math.min(P.num(c, "dataMb", 25) * 200_000.0, down * 1_000_000 / 8 * 2));
            h.setFixedLengthStreamingMode(size);
            t = System.nanoTime();
            try (OutputStream o = h.getOutputStream()) {
                for (int sent = 0; sent < size; sent += buf.length) o.write(buf, 0, Math.min(buf.length, size - sent));
            }
            h.getResponseCode();
            double up = size * 8.0 / ((System.nanoTime() - t) / 1000.0);
            h.disconnect();

            P.set(c, "down", String.valueOf(down));
            P.set(c, "up", String.valueOf(up));
            P.set(c, "speedAt", Logs.now());
            if (!on.equals("Mobile data")) Rank.speed(c, on, down);
            Logs.append(c, Logs.SPEED, "time,network,download,upload,unit,internet_ms,ip,city,country,provider",
                Logs.now() + "," + Logs.csv(on) + "," + Units.value(c, down) + "," + Units.value(c, up) + "," + Units.name(c) + ","
                + (MonitorService.S.net < 0 ? "" : MonitorService.S.net) + "," + P.str(c, "locIp", "") + "," + Logs.csv(P.str(c, "locCity", "")) + ","
                + Logs.csv(P.str(c, "locCountry", "")) + "," + Logs.csv(P.str(c, "locIsp", "")));
            return "Download " + Units.value(c, down) + " " + Units.name(c) + " · Upload " + Units.value(c, up) + " " + Units.name(c);
        } catch (Exception e) {
            P.set(c, "down", "failed");
            P.set(c, "up", "failed");
            P.set(c, "speedAt", Logs.now());
            Logs.event(c, "error", MonitorService.S.network, "speed test: " + e.getMessage());
            return "Speed test failed: " + e.getMessage();
        } finally {
            progress = "";
            P.sp(c).edit().putLong("speedTried", System.currentTimeMillis()).apply();
            busy.set(false);
        }
    }

    /** With the warning on, the location is looked up every 30 minutes (a very small request). */
    static void watchPlace(Context c) {
        if (!P.on(c, "warnPlace", true) || MonitorService.S.level != MonitorService.OK) return;
        if (System.currentTimeMillis() - P.time(c, "locTried") < 30 * 60_000L) return;
        P.set(c, "locTried", System.currentTimeMillis());
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try { location(app); } catch (Exception ignored) { }
        }).start();
    }

    /** Automatic test, only when the device is quiet. */
    static void maybe(Context c) {
        int hours = P.num(c, "speedHours", 6);
        if (hours <= 0 || MonitorService.S.level != MonitorService.OK || MonitorService.S.rate > 50_000) return;
        if (System.currentTimeMillis() - P.time(c, "speedTried") < hours * 3600_000L) return;
        Context app = c.getApplicationContext();
        new Thread(() -> test(app)).start();
    }
}
