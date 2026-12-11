package com.nova.connect;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** History kept as plain files in Download/NovaConnect (app folder until storage is allowed). Nothing is deleted by the app. */
final class Logs {
    static final String EVENTS = "events.csv", MINUTES = "minutes.csv", SPEED = "speed-tests.csv", DETAILS = "failures.txt", CRASHES = "crashes.txt";

    static String time(long t) { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(t)); }
    static String now() { return time(System.currentTimeMillis()); }

    static File dir(Context c) {
        boolean ok = Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        if (ok) {
            File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NovaConnect");
            if ((d.isDirectory() || d.mkdirs()) && d.canWrite()) return d;
        }
        File d = new File(c.getFilesDir(), "history");
        d.mkdirs();
        return d;
    }

    static String csv(Object o) {
        String s = String.valueOf(o);
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) s = "\"" + s.replace("\"", "\"\"").replace('\n', ' ') + "\"";
        return s;
    }

    static synchronized void append(Context c, String name, String header, String line) {
        File f = new File(dir(c), name);
        boolean fresh = !f.exists() || f.length() == 0;
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8")) {
            if (fresh && header != null) w.write(header + "\n");
            w.write(line + "\n");
        } catch (IOException ignored) { }
    }

    static void event(Context c, String type, String network, String text) {
        append(c, EVENTS, "time,type,network,detail", now() + "," + type + "," + csv(network) + "," + csv(text));
    }

    static void crash(Context c, String thread, Throwable e) {
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w));
        append(c, CRASHES, null, "--- " + now() + " build " + Updater.current(c) + " thread " + thread + "\n" + w);
        event(c, "crash", "", String.valueOf(e));
    }

    /** The last n lines of a file (reads only the end, so large histories stay fast). */
    static synchronized List<String> tail(Context c, String name, int n) {
        File f = new File(dir(c), name);
        ArrayList<String> out = new ArrayList<>();
        if (!f.exists()) return out;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), take = Math.min(len, (long) n * 220);
            r.seek(len - take);
            byte[] b = new byte[(int) take];
            r.readFully(b);
            String[] lines = new String(b, "UTF-8").split("\n");
            int from = Math.max(take < len ? 1 : 0, lines.length - n);
            for (int i = from; i < lines.length; i++) if (!lines[i].startsWith("time,") && !lines[i].isEmpty()) out.add(lines[i]);
        } catch (IOException ignored) { }
        return out;
    }

    /** One plain-text report: easy to send by WhatsApp, e-mail or to Claude. */
    static String report(Context c, boolean hideNames) {
        StringBuilder s = new StringBuilder();
        s.append("NOVA CONNECT REPORT (Android)\n").append(now()).append(" · build ").append(Updater.current(c)).append('\n');
        s.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE).append("\n\n");
        s.append("STATUS\n").append(MonitorService.statusText(c)).append("\n\n");
        s.append("PERMISSIONS\n").append(MainActivity.permissionText(c)).append('\n');
        s.append("\nSAVED NETWORK CHECK\n").append(Net.listCheck(c)).append('\n');
        s.append("\nSHIZUKU TEST\n").append(P.str(c, "shizukuOut", "(not run)")).append('\n');
        section(s, "CRASHES (last 80 lines)", tail(c, CRASHES, 80));
        section(s, "EVENTS (last 300)", tail(c, EVENTS, 300));
        section(s, "SPEED TESTS (last 50)", tail(c, SPEED, 50));
        section(s, "MINUTE SUMMARY (last 180)", tail(c, MINUTES, 180));
        section(s, "CHECKS AROUND FAILURES (last 1000 lines)", tail(c, DETAILS, 1000));
        String out = s.toString();
        return hideNames ? hide(c, out) : out;
    }

    private static void section(StringBuilder s, String title, List<String> lines) {
        s.append('\n').append(title).append('\n');
        if (lines.isEmpty()) s.append("(nothing yet)\n");
        for (String l : lines) s.append(l).append('\n');
    }

    /** Replaces saved network names, IP addresses and the last known place. */
    static String hide(Context c, String s) {
        int i = 1;
        ArrayList<String> names = new ArrayList<>(Arrays.asList(P.str(c, "seenNames", "").split("\n")));
        Collections.sort(names, (a, b) -> b.length() - a.length());
        for (String n : names) if (n.length() > 1) s = s.replace(n, "Network-" + (i++));
        for (String k : new String[]{"locCity", "locIsp", "locCountry"}) {
            String v = P.str(c, k, "");
            if (v.length() > 2) s = s.replace(v, "[hidden]");
        }
        s = s.replaceAll("(?i)\\b([0-9a-f]{2}:){5}[0-9a-f]{2}\\b", "xx:xx:xx:xx:xx:xx");
        return s.replaceAll("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b", "x.x.x.x");
    }

    static void remember(Context c, String ssid) {
        if (ssid == null || ssid.isEmpty()) return;
        String all = P.str(c, "seenNames", "");
        if (!("\n" + all + "\n").contains("\n" + ssid + "\n")) P.set(c, "seenNames", all.isEmpty() ? ssid : all + "\n" + ssid);
    }
}
