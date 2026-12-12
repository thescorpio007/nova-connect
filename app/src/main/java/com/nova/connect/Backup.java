package com.nova.connect;

import android.content.Context;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One backup file with everything: settings, Wi-Fi names, the Wi-Fi passwords you typed in Nova, history and reports.
 * It is locked with your personal password (see BackupCrypto). The GitHub key of the connector is never included.
 * Android does not give any app the passwords of the saved Wi-Fi networks, so only the ones typed in Nova can be saved.
 */
final class Backup {
    static final String EXT = ".ncbackup";

    private static boolean skip(String key) { return key.equals("tcToken") || key.startsWith("pw_") || (key.startsWith("tc") && !key.equals("tcRepo")); }

    /** Makes the backup file in the history folder (Downloads/NovaConnect) and returns it. */
    static File save(Context c, String password) throws Exception {
        ByteArrayOutputStream mem = new ByteArrayOutputStream();
        int files = 0;
        try (ZipOutputStream z = new ZipOutputStream(mem)) {
            JSONObject m = new JSONObject().put("app", "NovaConnect").put("platform", "android").put("build", Updater.current(c)).put("created", Logs.now());
            put(z, "manifest.json", m.toString(2).getBytes("UTF-8"));

            JSONObject prefs = new JSONObject();
            for (Map.Entry<String, ?> e : P.sp(c).getAll().entrySet()) {
                Object v = e.getValue();
                if (skip(e.getKey()) || v == null) continue;
                String t = v instanceof Boolean ? "b" : v instanceof Integer ? "i" : v instanceof Long ? "l" : v instanceof Float ? "f" : "s";
                prefs.put(e.getKey(), new JSONObject().put("t", t).put("v", v instanceof Float ? (double) (Float) v : v));
            }
            put(z, "settings.json", prefs.toString().getBytes("UTF-8"));

            put(z, "wifi.json", wifi(c).toString(2).getBytes("UTF-8"));

            File dir = Logs.dir(c);
            File[] list = dir.listFiles();
            if (list != null) for (File f : list) {
                if (!f.isFile() || f.getName().endsWith(EXT) || f.length() > 30_000_000L) continue;
                try (InputStream in = new FileInputStream(f)) { put(z, "files/" + f.getName(), Updater.read(in)); files++; }
                catch (IOException ignored) { }
            }
        }
        byte[] data = BackupCrypto.encrypt(mem.toByteArray(), password);
        File out = new File(dir(c), "NovaConnect-backup-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + EXT);
        try (OutputStream o = new FileOutputStream(out)) { o.write(data); }
        return out;
    }

    static File dir(Context c) { return Logs.dir(c); }

    private static JSONObject wifi(Context c) throws Exception {
        LinkedHashMap<String, JSONObject> map = new LinkedHashMap<>();
        try {
            for (Net.Saved s : Net.saved(c)) map.put(s.ssid, new JSONObject().put("ssid", s.ssid).put("open", s.open));
        } catch (Exception ignored) { }       // the list can be hidden by Android: then only typed passwords are saved
        for (String ssid : Secrets.ssids(c)) {
            String pw = Secrets.get(c, ssid);
            if (pw == null) continue;
            JSONObject o = map.get(ssid);
            if (o == null) { o = new JSONObject().put("ssid", ssid); map.put(ssid, o); }
            o.put("password", pw);
        }
        return new JSONObject().put("networks", new JSONArray(map.values()));
    }

    private static void put(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    /** Opens a backup and puts everything back. Returns a short summary. */
    static String restore(Context c, byte[] file, String password) throws Exception {
        byte[] plain = BackupCrypto.decrypt(file, password);
        JSONObject manifest = null, settings = null, wifi = null;
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(plain))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                byte[] d = Updater.read(z);
                String n = e.getName();
                if (n.equals("manifest.json")) manifest = new JSONObject(new String(d, "UTF-8"));
                else if (n.equals("settings.json")) settings = new JSONObject(new String(d, "UTF-8"));
                else if (n.equals("wifi.json")) wifi = new JSONObject(new String(d, "UTF-8"));
                else if (n.startsWith("files/") && n.length() > 6) files.put(new File(n.substring(6)).getName(), d);
            }
        }
        if (manifest == null || !"NovaConnect".equals(manifest.optString("app"))) throw new IOException("This is not a Nova Connect backup");
        boolean same = "android".equals(manifest.optString("platform"));
        int nSet = 0, nPw = 0, nNames = 0, nFiles = 0;

        if (same && settings != null) {
            for (Iterator<String> it = settings.keys(); it.hasNext(); ) {
                String k = it.next();
                if (skip(k)) continue;
                JSONObject o = settings.getJSONObject(k);
                switch (o.optString("t")) {
                    case "b": P.set(c, k, o.getBoolean("v")); break;
                    case "i": P.set(c, k, o.getInt("v")); break;
                    case "l": P.set(c, k, o.getLong("v")); break;
                    case "s": P.set(c, k, o.getString("v")); break;
                    default: continue;
                }
                nSet++;
            }
        }
        if (wifi != null) {
            JSONArray a = wifi.optJSONArray("networks");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject n = a.getJSONObject(i);
                nNames++;
                String pw = n.optString("password", "");
                if (!pw.isEmpty() && !n.optBoolean("open") && Secrets.available()) { Secrets.set(c, n.getString("ssid"), pw); nPw++; }
            }
        }
        File dir = dir(c);
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            File f = new File(dir, e.getKey());
            if (f.exists()) continue;           // never replace the history that is already here
            try (OutputStream o = new FileOutputStream(f)) { o.write(e.getValue()); nFiles++; } catch (IOException ignored) { }
        }
        String from = "android".equals(manifest.optString("platform")) ? "" : " (from " + manifest.optString("platform") + ": only the network passwords can be used here)";
        return "Restored: " + nSet + " settings, " + nPw + " Wi-Fi passwords, " + nFiles + " history files. The backup knew " + nNames + " networks" + from
            + ". Android adds the Wi-Fi networks to the phone only when you join them yourself.";
    }
}
