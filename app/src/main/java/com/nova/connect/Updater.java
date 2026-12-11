package com.nova.connect;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Updates from GitHub Releases. Before installing: the checksum file must be signed with this app's own key and the
 * download must match its SHA-256. Android itself also refuses an APK signed with another key.
 */
@SuppressWarnings("deprecation")
final class Updater {
    static final String REPO = "thescorpio007/nova-connect";
    private static final AtomicBoolean busy = new AtomicBoolean();

    static int current(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode; }
        catch (Exception e) { return 0; }
    }

    static File ready(Context c) {
        File f = new File(P.str(c, "updPath", ""));
        return P.num(c, "updBuild", 0) > current(c) && f.exists() ? f : null;
    }

    private static final long HOUR = 3600_000L;

    /** Checks every hour, and reminds every hour while a downloaded update is not installed. */
    static void maybe(Context c) {
        long now = System.currentTimeMillis();
        if (ready(c) != null && now - P.time(c, "updTold") >= HOUR) tell(c, P.num(c, "updBuild", 0));
        if (now - P.time(c, "updAt") < HOUR) return;
        Context app = c.getApplicationContext();
        new Thread(() -> check(app)).start();
    }

    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toByteArray();
    }

    private static HttpURLConnection open(String url) throws Exception {
        for (int i = 0; i < 6; i++) {
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(20000);
            h.setReadTimeout(60000);
            h.setRequestProperty("User-Agent", "NovaConnect-updater");
            int code = h.getResponseCode();
            if (code >= 300 && code < 400) { url = new URL(new URL(url), h.getHeaderField("Location")).toString(); h.disconnect(); continue; }
            if (code != 200) throw new Exception("GitHub answered " + code);
            return h;
        }
        throw new Exception("Too many redirects");
    }

    private static byte[] get(String url) throws Exception {
        try (InputStream in = open(url).getInputStream()) { return read(in); }
    }

    private static boolean signed(Context c, byte[] data, byte[] sig) throws Exception {
        Signature[] mine = c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
        for (Signature s : mine) {
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(s.toByteArray()));
            java.security.Signature v = java.security.Signature.getInstance("SHA256withRSA");
            v.initVerify(cert.getPublicKey());
            v.update(data);
            if (v.verify(sig)) return true;
        }
        return false;
    }

    private static String status(Context c, String s) {
        P.set(c, "updStatus", s);
        if (s.startsWith("Update")) Logs.event(c, "update", "", s);
        return s;
    }

    /** Blocking: checks, downloads and verifies. Returns a line to show. */
    static String check(Context c) {
        if (!busy.compareAndSet(false, true)) return "Already checking";
        try {
            P.sp(c).edit().putLong("updAt", System.currentTimeMillis()).apply();
            // only the newest release: a small answer, as this is asked every hour
            JSONObject r = new JSONObject(new String(get("https://api.github.com/repos/" + REPO + "/releases/latest"), "UTF-8"));
            int best = 0;
            String apkUrl = null, apkName = null, sumUrl = null, sigUrl = null;
            String tag = r.optString("tag_name");
            if (tag.startsWith("build-")) {
                String au = null, an = null, su = null, gu = null;
                JSONArray a = r.getJSONArray("assets");
                for (int k = 0; k < a.length(); k++) {
                    String n = a.getJSONObject(k).optString("name"), u = a.getJSONObject(k).optString("browser_download_url");
                    if (n.endsWith(".apk")) { au = u; an = n; }
                    if (n.equals("SHA256SUMS.txt")) su = u;
                    if (n.equals("SHA256SUMS.sig")) gu = u;
                }
                if (au != null && su != null && gu != null) {
                    try { best = Integer.parseInt(tag.substring(6)); } catch (NumberFormatException ignored) { }
                    apkUrl = au; apkName = an; sumUrl = su; sigUrl = gu;
                }
            }
            if (best <= current(c)) return status(c, "Up to date (build " + current(c) + ")");
            if (ready(c) != null && P.num(c, "updBuild", 0) == best) return status(c, "Build " + best + " is ready to install");

            byte[] sums = get(sumUrl);
            if (!signed(c, sums, get(sigUrl))) return status(c, "Update refused: checksum file is not signed with this app's key");
            String want = null;
            for (String line : new String(sums, "UTF-8").split("\n")) {
                String[] p = line.trim().split("\\s+", 2);
                if (p.length == 2 && p[1].replace("*", "").equals(apkName)) want = p[0];
            }
            if (want == null) return status(c, "Update refused: the file is not listed");

            File dir = new File(c.getFilesDir(), "update");
            dir.mkdirs();
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            File apk = new File(dir, apkName);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = open(apkUrl).getInputStream(); OutputStream o = new FileOutputStream(apk)) {
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) { o.write(b, 0, n); md.update(b, 0, n); }
            }
            StringBuilder got = new StringBuilder();
            for (byte x : md.digest()) got.append(String.format("%02x", x & 255));
            if (!got.toString().equalsIgnoreCase(want)) { apk.delete(); return status(c, "Update refused: download does not match"); }
            P.set(c, "updBuild", best);
            P.set(c, "updPath", apk.getAbsolutePath());
            tell(c, best);
            return status(c, "Update build " + best + " downloaded and verified, tap Install");
        } catch (Exception e) {
            return status(c, "Could not check for updates: " + e.getMessage());
        } finally {
            busy.set(false);
        }
    }

    private static void tell(Context c, int build) {
        P.sp(c).edit().putLong("updTold", System.currentTimeMillis()).apply();
        PendingIntent install = PendingIntent.getActivity(c, 1020,
            new Intent(c, MainActivity.class).putExtra("page", "update").putExtra("install", true), PendingIntent.FLAG_UPDATE_CURRENT);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(20, builder(c, 20, "Nova Connect build " + build + " is ready", "Downloaded and checked. Tap Install.", "update")
            .addAction(R.drawable.stat, "Install", install).build());
    }

    /** A one-off notification that opens the given page. */
    static void note(Context c, int id, String title, String text, String page) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(id, builder(c, id, title, text, page).build());
    }

    /** Tells the user to choose another network by hand (new Android does not let Nova do it). */
    static void wifiWarn(Context c, String title, String text) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        PendingIntent open = PendingIntent.getActivity(c, 24, new Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(24, builder(c, 24, title, text, "home").setContentIntent(open).setStyle(new Notification.BigTextStyle().bigText(text)).build());
    }

    private static Notification.Builder builder(Context c, int id, String title, String text, String page) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("update", "Updates and requests", NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, "update");
        } else b = new Notification.Builder(c);
        PendingIntent open = PendingIntent.getActivity(c, id, new Intent(c, MainActivity.class).putExtra("page", page), PendingIntent.FLAG_UPDATE_CURRENT);
        return b.setSmallIcon(R.drawable.stat).setContentTitle(title).setContentText(text).setContentIntent(open).setAutoCancel(true);
    }

    static String install(Activity a) {
        File f = ready(a);
        if (f == null) return "Nothing to install";
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return "Allow installs from Nova Connect, come back and tap Install again";
        }
        try {
            PackageInstaller pi = a.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(a.getPackageName());
            int id = pi.createSession(sp);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                try (OutputStream o = s.openWrite("app.apk", 0, f.length()); InputStream in = new FileInputStream(f)) {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) o.write(b, 0, n);
                    s.fsync(o);
                }
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 : 0);
                s.commit(PendingIntent.getBroadcast(a, id, new Intent(a, UpdateReceiver.class), flags).getIntentSender());
            }
            return "Installing, confirm if Android asks";
        } catch (Exception e) {
            return "Install failed: " + e.getMessage();
        }
    }
}
