package com.nova.connect;

import android.content.Context;
import android.content.pm.PackageManager;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * TEST: asks the Shizuku helper app to run a few read-only Wi-Fi commands with shell rights, and keeps the answers for
 * the report. Nothing is changed on the phone. Everything goes through reflection, so Nova works without Shizuku.
 */
final class Shizuku {
    private static Class<?> api() throws Exception { return Class.forName("rikka.shizuku.Shizuku"); }

    static boolean installed(Context c) {
        try { c.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    static boolean running() {
        try { return (Boolean) api().getMethod("pingBinder").invoke(null); } catch (Throwable t) { return false; }
    }

    static boolean allowed() {
        try { return (Integer) api().getMethod("checkSelfPermission").invoke(null) == PackageManager.PERMISSION_GRANTED; }
        catch (Throwable t) { return false; }
    }

    static void ask() {
        try { api().getMethod("requestPermission", int.class).invoke(null, 4711); } catch (Throwable ignored) { }
    }

    static String state(Context c) {
        if (!installed(c)) return "Shizuku is not installed";
        if (!running()) return "Shizuku is installed but not started";
        if (!allowed()) return "Shizuku is running, Nova is not allowed yet";
        return "Shizuku is running and Nova is allowed";
    }

    private static String run(String... cmd) {
        try {
            Method m = api().getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, cmd, null, null);
            StringBuilder s = new StringBuilder();
            for (InputStream in : new InputStream[]{p.getInputStream(), p.getErrorStream()}) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in))) {
                    String l;
                    int n = 0;
                    while ((l = r.readLine()) != null && n++ < 80) s.append(l).append('\n');
                }
            }
            p.waitFor();
            return s.toString().trim();
        } catch (Throwable t) {
            Throwable e = t.getCause() != null ? t.getCause() : t;
            return "failed: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** Blocking. Asks permission first when needed. Returns the text kept for the report. */
    static String test(Context c) {
        StringBuilder s = new StringBuilder(Logs.now() + "\n" + state(c) + "\n");
        if (running() && !allowed()) {
            ask();
            for (int i = 0; i < 40 && !allowed(); i++) Net.sleep(500);
            s.append("After asking: ").append(state(c)).append('\n');
        }
        if (running() && allowed()) {
            for (String[] cmd : new String[][]{{"id"}, {"cmd", "wifi", "status"}, {"cmd", "wifi", "list-networks"}, {"cmd", "wifi", "-h"}}) {
                s.append("\n$ ").append(android.text.TextUtils.join(" ", cmd)).append('\n').append(run(cmd)).append('\n');
            }
        }
        String out = s.toString();
        P.set(c, "shizukuOut", out);
        return out;
    }
}
