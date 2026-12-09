package com.nova.connect;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Base64;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Claude connector: Claude writes a request into a PRIVATE GitHub repository (connect/requests/ID.json); this app asks
 * you to Allow or Deny (no answer in 15 min = No) and writes the answer to connect/responses/ID.md.
 * Read-only tools and tests; it never changes settings and never switches networks. Off after 24 h.
 */
@SuppressWarnings("deprecation")
final class Connector {
    static final String DIR = "connect/android";
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static volatile long last;

    static boolean on(Context c) { return System.currentTimeMillis() < P.time(c, "tcUntil"); }
    static String repo(Context c) { return P.str(c, "tcRepo", "thescorpio007/nova-test-relay"); }

    static void setOn(Context c, boolean v) {
        P.set(c, "tcUntil", v ? System.currentTimeMillis() + 24 * 3600_000L : 0L);
        Logs.event(c, "connector", "", v ? "switched on for 24 h" : "switched off");
        last = 0;
    }

    private static final class Reply { int code; String body = ""; }

    private static Reply http(Context c, String method, String path, JSONObject body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL("https://api.github.com/" + path).openConnection();
        h.setRequestMethod(method);
        h.setConnectTimeout(20000);
        h.setReadTimeout(40000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        h.setRequestProperty("Authorization", "Bearer " + P.str(c, "tcToken", ""));
        h.setRequestProperty("User-Agent", "NovaConnect");
        if (body != null) {
            h.setDoOutput(true);
            h.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
        }
        Reply r = new Reply();
        r.code = h.getResponseCode();
        try (InputStream in = r.code < 400 ? h.getInputStream() : h.getErrorStream()) {
            if (in != null) r.body = new String(Updater.read(in), "UTF-8");
        } catch (Exception ignored) { }
        h.disconnect();
        return r;
    }

    /** Checks the key and the repository. Returns a line to show. */
    static String check(Context c) {
        try {
            if (P.str(c, "tcToken", "").length() < 10) return "Paste the GitHub key first";
            Reply r = http(c, "GET", "repos/" + repo(c), null);
            if (r.code != 200) return "GitHub " + r.code + ": check the repository name and the key";
            JSONObject o = new JSONObject(r.body);
            if (!o.optBoolean("private")) return repo(c) + " is PUBLIC. Only a private repository is used";
            JSONObject p = o.optJSONObject("permissions");
            return p != null && p.optBoolean("push") ? "Connected: private repository, answers can be written"
                : "The key cannot write. Give it Contents: Read and write";
        } catch (Exception e) {
            return "Could not reach GitHub: " + e.getMessage();
        }
    }

    static void maybe(Context c) {
        if (!on(c) || System.currentTimeMillis() - last < 60_000 || !busy.compareAndSet(false, true)) return;
        last = System.currentTimeMillis();
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try { pass(app); }
            catch (Exception e) { P.set(app, "tcStatus", "Waiting for the internet: " + e.getMessage()); }
            finally { busy.set(false); }
        }).start();
    }

    private static void pass(Context c) throws Exception {
        Reply r = http(c, "GET", "repos/" + repo(c), null);
        if (r.code != 200) throw new Exception("GitHub " + r.code);
        if (!new JSONObject(r.body).optBoolean("private")) { setOn(c, false); P.set(c, "tcStatus", "Stopped: the repository is public"); return; }
        cleanUp(c);
        r = http(c, "GET", "repos/" + repo(c) + "/contents/" + DIR + "/requests", null);
        if (r.code == 404) { P.set(c, "tcStatus", "Connected " + Logs.now() + ", no request waiting"); return; }
        if (r.code != 200) throw new Exception("GitHub " + r.code);
        JSONArray a = new JSONArray(r.body);
        java.util.HashSet<String> listed = new java.util.HashSet<>();
        for (int i = 0; i < a.length(); i++) listed.add(a.getJSONObject(i).optString("name").replace(".json", "").replaceAll("[^A-Za-z0-9_.-]", ""));
        for (String id : waiting(c))
            if (!listed.contains(id)) P.sp(c).edit().remove("tcAsk_" + id).remove("tcTool_" + id).apply();
        for (int i = 0; i < a.length(); i++) {
            JSONObject f = a.getJSONObject(i);
            String name = f.optString("name");
            if (!name.endsWith(".json")) continue;
            String id = name.substring(0, name.length() - 5).replaceAll("[^A-Za-z0-9_.-]", "");
            String path = DIR + "/requests/" + name;
            Reply m = http(c, "GET", "repos/" + repo(c) + "/contents/" + path, null);
            String tool = "?";
            try {
                String content = new JSONObject(m.body).optString("content").replace("\n", "");
                tool = new JSONObject(new String(Base64.decode(content, Base64.DEFAULT), "UTF-8")).optString("tool");
            } catch (Exception ignored) { }
            tool = tool.replaceAll("[^a-z_]", "");

            String dec = P.str(c, "tcDec_" + id, "");
            long asked = P.time(c, "tcAsk_" + id);
            if (dec.isEmpty()) {
                if (asked == 0) { P.set(c, "tcAsk_" + id, System.currentTimeMillis()); P.set(c, "tcTool_" + id, tool); ask(c, id, tool); continue; }
                if (System.currentTimeMillis() - asked < 15 * 60_000L) continue;
                dec = "timeout";
            }
            String answer;
            if (dec.equals("allow")) answer = Logs.hide(c, run(c, tool));
            else answer = dec.equals("deny") ? "Denied on the device." : "Nobody allowed this request within 15 minutes.";
            answer = "# " + id + " · " + tool + " · " + Logs.now() + " · Nova Connect Android build " + Updater.current(c) + "\n\n" + answer + "\n";
            JSONObject put = new JSONObject().put("message", "answer " + id)
                .put("content", Base64.encodeToString(answer.getBytes("UTF-8"), Base64.NO_WRAP));
            Reply w = http(c, "PUT", "repos/" + repo(c) + "/contents/" + DIR + "/responses/" + id + ".md", put);
            if (w.code != 200 && w.code != 201 && w.code != 422) throw new Exception("GitHub " + w.code + " writing the answer");
            http(c, "DELETE", "repos/" + repo(c) + "/contents/" + path, new JSONObject().put("message", "done " + id).put("sha", f.optString("sha")));
            P.set(c, "tcSent_" + id, System.currentTimeMillis());
            P.sp(c).edit().remove("tcAsk_" + id).remove("tcDec_" + id).remove("tcTool_" + id).apply();
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(id, 30);
            Logs.event(c, "connector", "", tool + ": " + dec);
        }
        P.set(c, "tcStatus", "Connected " + Logs.now());
    }

    /** Removes this device's answers after 7 days. */
    private static void cleanUp(Context c) throws Exception {
        for (String k : new java.util.ArrayList<>(P.sp(c).getAll().keySet())) {
            if (!k.startsWith("tcSent_") || System.currentTimeMillis() - P.time(c, k) < 7 * 24 * 3600_000L) continue;
            String path = "repos/" + repo(c) + "/contents/" + DIR + "/responses/" + k.substring(7) + ".md";
            Reply r = http(c, "GET", path, null);
            if (r.code == 200) r = http(c, "DELETE", path, new JSONObject().put("message", "old answer").put("sha", new JSONObject(r.body).optString("sha")));
            if (r.code == 200 || r.code == 404) P.sp(c).edit().remove(k).apply();
        }
    }

    /** Requests still waiting for Allow or Deny. */
    static java.util.List<String> waiting(Context c) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String k : P.sp(c).getAll().keySet())
            if (k.startsWith("tcAsk_") && P.str(c, "tcDec_" + k.substring(6), "").isEmpty()) out.add(k.substring(6));
        return out;
    }

    static void allowAll(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        for (String id : waiting(c)) {
            P.set(c, "tcDec_" + id, "allow");
            nm.cancel(id, 30);
        }
        nm.cancel(31);
        last = 0;
        maybe(c);
    }

    private static String run(Context c, String tool) {
        switch (tool) {
            case "status": return MonitorService.statusText(c) + "\n\nPermissions:\n" + MainActivity.permissionText(c);
            case "errors": return filter(Logs.tail(c, Logs.EVENTS, 1000), ",error,") + "\n" + filter(Logs.tail(c, Logs.EVENTS, 1000), ",crash,") + "\n" + join(Logs.tail(c, Logs.CRASHES, 80));
            case "history": return join(Logs.tail(c, Logs.EVENTS, 300));
            case "performance": return join(Logs.tail(c, Logs.MINUTES, 240)) + "\n" + join(Logs.tail(c, Logs.SPEED, 30));
            case "report": return Logs.report(c, true);
            case "self_test": return "Router: " + MonitorService.ms(Net.ping(Net.gateway(c))) + "\nInternet: " + MonitorService.ms(Net.internet(c))
                + "\nSaved networks: " + Net.saved(c).size() + "\n" + MainActivity.permissionText(c);
            case "speed_test": return Speed.test(c);
            default: return "Unknown tool. Available: status, errors, history, performance, report, self_test, speed_test";
        }
    }

    private static String join(List<String> l) {
        if (l.isEmpty()) return "(nothing yet)";
        StringBuilder s = new StringBuilder();
        for (String x : l) s.append(x).append('\n');
        return s.toString();
    }

    private static String filter(List<String> l, String word) {
        StringBuilder s = new StringBuilder();
        for (String x : l) if (x.contains(word)) s.append(x).append('\n');
        return s.length() == 0 ? "None recorded" : s.toString();
    }

    private static void ask(Context c, String id, String tool) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("update", "Updates and requests", NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, "update");
        } else b = new Notification.Builder(c);
        PendingIntent open = PendingIntent.getActivity(c, 30, new Intent(c, MainActivity.class).putExtra("page", "connector"), PendingIntent.FLAG_UPDATE_CURRENT);
        Intent yes = new Intent(c, ConnectorReceiver.class).setAction("allow:" + id);
        Intent no = new Intent(c, ConnectorReceiver.class).setAction("deny:" + id);
        b.setSmallIcon(R.drawable.stat).setContentTitle("Claude asks: " + tool).setContentText("Allow this request?").setContentIntent(open)
            .addAction(new Notification.Action.Builder(0, "ALLOW", PendingIntent.getBroadcast(c, 31, yes, PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .addAction(new Notification.Action.Builder(0, "DENY", PendingIntent.getBroadcast(c, 32, no, PendingIntent.FLAG_UPDATE_CURRENT)).build());
        nm.notify(id, 30, b.build());
        int n = waiting(c).size();
        if (n < 2) return;
        Notification.Builder all = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, "update") : new Notification.Builder(c);
        Intent every = new Intent(c, ConnectorReceiver.class).setAction("allowall:");
        nm.notify(31, all.setSmallIcon(R.drawable.stat).setContentTitle(n + " Claude requests waiting").setContentIntent(open)
            .addAction(new Notification.Action.Builder(0, "ALLOW ALL", PendingIntent.getBroadcast(c, 33, every, PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build());
    }

    static void decide(Context c, String id, boolean allow) {
        P.set(c, "tcDec_" + id, allow ? "allow" : "deny");
        ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(id, 30);
        last = 0;
        maybe(c);
    }
}
