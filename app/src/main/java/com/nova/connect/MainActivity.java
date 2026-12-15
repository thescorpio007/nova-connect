package com.nova.connect;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;

/** All screens. Square, white and grey, with numbered sections and small arrows; usable with a TV remote. */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private static final int GREY = 0xFF58595B, SOFT = 0xFF666666, LINE = 0xFFD1D3D4, BLUE = 0xFF33647E, WHITE = 0xFFFFFFFF;
    private String page = "home";
    private int open = 3;
    private LinearLayout body;
    private ScrollView scroll;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Runnable> live = new ArrayList<>();
    private boolean guided, front;
    private final HashSet<String> tried = new HashSet<>();
    private final Runnable nextStep = this::step;
    private final Runnable tick = new Runnable() {
        public void run() {
            for (Runnable r : live) r.run();
            ui.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (b != null) { page = b.getString("page", "home"); open = b.getInt("open", 3); }
        route(getIntent());
        MonitorService.start(this);
        if (!P.on(this, "asked", false)) { P.set(this, "asked", true); page = "permissions"; }
        render();
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); route(i); render(); }
    private void route(Intent i) {
        if (i == null) return;
        if (i.getStringExtra("page") != null) page = i.getStringExtra("page");
        if (i.getBooleanExtra("install", false)) {          // the Install button on the update notification
            i.removeExtra("install");
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(20);
            ui.post(() -> toast(Updater.install(this)));
        }
    }
    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putString("page", page); b.putInt("open", open); }
    @Override protected void onResume() { super.onResume(); front = true; render(); ui.post(tick); Updater.maybe(this); guide(); }
    @Override protected void onPause() { super.onPause(); front = false; ui.removeCallbacks(tick); ui.removeCallbacks(nextStep); }
    @Override public void onBackPressed() {
        if (page.equals("home")) super.onBackPressed();
        else go(page.equals("settings") ? "home" : "settings");
    }
    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        if (Net.wifiConnected(this)) Logs.remember(this, Net.clean(Net.info(this).getSSID()));
        render();
        guide();
    }

    // ------------------------------------------------------------ building blocks
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(1)));
        return v;
    }

    private StateListDrawable focusable(int normal, int focused, int stroke) {
        GradientDrawable f = new GradientDrawable();
        f.setColor(focused);
        f.setStroke(dp(3), BLUE);
        GradientDrawable n = new GradientDrawable();
        n.setColor(normal);
        if (stroke != 0) n.setStroke(dp(1), stroke);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, f);
        s.addState(new int[]{android.R.attr.state_pressed}, f);
        s.addState(new int[]{}, n);
        return s;
    }

    private TextView button(String label, boolean filled, Runnable click) {
        TextView t = text(label, 16, filled ? WHITE : BLUE, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(48));
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        StateListDrawable d = focusable(filled ? BLUE : WHITE, filled ? 0xFF040D12 : 0xFFE6EDF1, BLUE);
        t.setBackground(d);
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> click.run());
        return t;
    }

    private void add(View v) { body.addView(v); }
    private void gap(int h) { View v = new View(this); body.addView(v, new LinearLayout.LayoutParams(-1, dp(h))); }
    private void wide(View v, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        body.addView(v, p);
    }

    /** label on the left, value on the right; clickable when click is given. */
    private TextView row(String label, String value, String sub, Runnable click) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(48));
        r.setPadding(dp(2), dp(6), dp(2), dp(6));
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(text(label, 15, GREY, sub != null));
        if (sub != null) left.addView(text(sub, 12, SOFT, false));
        r.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        TextView v = text(value, 15, click != null ? BLUE : GREY, true);
        v.setGravity(Gravity.RIGHT);
        v.setMaxWidth(dp(210));
        v.setPadding(dp(10), 0, 0, 0);
        r.addView(v);
        if (click != null) {
            r.addView(text("  ›", 18, BLUE, true));
            r.setBackground(focusable(WHITE, 0xFFE6EDF1, 0));
            r.setFocusable(true);
            r.setClickable(true);
            r.setOnClickListener(x -> click.run());
        }
        add(r);
        add(line());
        return v;
    }

    private interface Value { String get(); }
    private void watch(String label, Value v) {
        TextView t = row(label, v.get(), null, null);
        live.add(() -> t.setText(v.get()));
    }

    private void head(String num, String title) {
        add(text(num + "   " + title, 22, GREY, true));
        gap(8);
        add(line());
        gap(4);
    }

    private void sec(String s) {
        TextView t = text(s, 13, BLUE, true);
        t.setPadding(0, dp(18), 0, dp(4));
        add(t);
    }

    private void note(String s) {
        TextView t = text(s, 13, SOFT, false);
        t.setPadding(0, dp(10), 0, 0);
        add(t);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private void go(String p) { page = p; render(); if (scroll != null) scroll.scrollTo(0, 0); }

    private interface Job { String run(); }
    private void background(String starting, Job j) {
        toast(starting);
        new Thread(() -> {
            String s = j.run();
            runOnUiThread(() -> { toast(s); render(); });
        }).start();
    }

    private void service(String action) {
        MonitorService.start(this);
        startService(new Intent(this, MonitorService.class).setAction(action));
        ui.postDelayed(this::render, 600);
    }

    // ------------------------------------------------------------ pages
    private void render() {
        live.clear();
        int y = scroll == null ? 0 : scroll.getScrollY();
        View focus = getCurrentFocus();
        int index = focus != null && body != null ? focusIndex(focus) : -1;
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(24), dp(22), dp(24));
        switch (page) {
            case "settings": settings(); break;
            case "permissions": permissions(); break;
            case "networks": networks(); break;
            case "speed": speed(); break;
            case "history": history(); break;
            case "connector": connector(); break;
            case "update": update(); break;
            default: home();
        }
        TextView sign = text("A.HAMROUNI · 1.0 · build " + Updater.current(this), 11, SOFT, false);
        sign.setGravity(Gravity.CENTER);
        wide(sign, 20);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(WHITE);
        FrameLayout frame = new FrameLayout(this);
        int w = getResources().getDisplayMetrics().widthPixels;
        frame.addView(body, new FrameLayout.LayoutParams(Math.min(w, dp(620)), -2, Gravity.CENTER_HORIZONTAL));
        scroll.addView(frame);
        setContentView(scroll);
        scroll.post(() -> scroll.scrollTo(0, y));
        ArrayList<View> all = new ArrayList<>();
        collect(body, all);
        if (!all.isEmpty()) all.get(Math.max(0, Math.min(index, all.size() - 1))).requestFocus();
    }

    private void collect(ViewGroup g, List<View> out) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.isFocusable()) out.add(v);
            else if (v instanceof ViewGroup) collect((ViewGroup) v, out);
        }
    }

    private int focusIndex(View f) {
        ArrayList<View> all = new ArrayList<>();
        collect(body, all);
        return all.indexOf(f);
    }

    private void home() {
        head("01", "NOVA CONNECT");
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(14), 0, dp(14));
        View dot = new View(this);
        r.addView(dot, new LinearLayout.LayoutParams(dp(60), dp(60)));
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setPadding(dp(18), 0, 0, 0);
        TextView title = text("", 26, GREY, true);
        TextView name = text("", 24, 0xFF040D12, true);
        TextView mac = text("", 14, SOFT, false);
        t.addView(title);
        t.addView(name);
        t.addView(mac);
        r.addView(t);
        add(r);
        Runnable paint = () -> {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(Lamp.color(MonitorService.S.level));
            dot.setBackground(g);
            title.setText(MonitorService.S.title.toUpperCase(Locale.US));
            title.setTextColor(Lamp.color(MonitorService.S.level));
            MonitorService.State st = MonitorService.S;
            name.setText(st.onData ? "Mobile data" : !st.network.isEmpty() ? st.network : st.rssi > -127 ? "Name hidden: allow Location" : "");
            mac.setText(st.mac.isEmpty() ? "" : "Router MAC  " + st.mac);
        };
        paint.run();
        live.add(paint);
        String asked = MonitorService.S.openAsk + MonitorService.S.roamAsk;
        live.add(() -> { if (!asked.equals(MonitorService.S.openAsk + MonitorService.S.roamAsk)) ui.post(this::render); });
        if (!MonitorService.S.openAsk.isEmpty()) {
            note("Nova left " + MonitorService.S.openAsk + " because it has no password.");
            wide(button("Stay on " + MonitorService.S.openAsk, false, () -> service("stay")), 8);
        }
        if (MonitorService.S.roamAsk) {
            note("No Wi-Fi internet. Mobile data is roaming and may cost money.");
            wide(button("Use mobile data", false, () -> service("usedata")), 8);
        }
        watch("Router answer", () -> MonitorService.ms(MonitorService.S.ping));
        watch("Internet answer", () -> MonitorService.ms(MonitorService.S.net));
        watch("Signal", () -> MonitorService.S.rssi > -127 ? MonitorService.S.rssi + " dBm" : "-");
        watch("Traffic now", () -> Units.traffic(this, MonitorService.S.rate));
        watch("Download", () -> Units.stored(this, P.str(this, "down", "-")));
        watch("Last switch", () -> MonitorService.S.lastSwitch);
        watch("VPN", () -> Net.vpnOn(this) ? "On" : "Off");
        savedList();
        if (!allGood()) wide(button("Some permissions are missing: fix", true, () -> go("permissions")), 14);
        if (Updater.ready(this) != null) wide(button("Update ready: install", true, () -> go("update")), 10);
        wide(button("Test now", true, () -> background("Testing", () -> Speed.test(getApplicationContext()))), 14);
        wide(button("Switch now", false, () -> service("switch")), 10);
        wide(button(P.on(this, "paused", false) ? "Resume monitoring" : "Pause monitoring", false, () -> service("pause")), 10);
        wide(button("Settings", false, () -> go("settings")), 10);
    }

    private void savedList() {
        sec("SAVED NETWORKS, " + (Rank.myOrder(this) ? "IN MY ORDER" : "BEST PERFORMANCE FIRST"));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        add(box);
        String[] shownList = {""};
        int[] count = {0};
        Runnable fill = () -> {
            if (count[0]++ % 5 != 0) return;
            List<Net.Saved> all = ranked();
            List<String> never = list("never");
            ArrayList<String[]> rows = new ArrayList<>();
            ArrayList<Integer> colors = new ArrayList<>();
            for (Net.Saved s : all) {
                boolean use = s.ssid.equals(MonitorService.S.network);
                String state = use ? "In use" : s.open ? "Open: not used" : never.contains(s.ssid) ? "Never" : !s.visible ? "Out of range" : s.rssi < -75 ? "Weak" : "Ready";
                rows.add(new String[]{(rows.size() + 1) + "  " + s.ssid, state});
                colors.add(use ? Lamp.color(MonitorService.S.level) : state.equals("Ready") ? 0xFF1E7A46 : state.equals("Weak") ? 0xFFD08000 : 0xFF808285);
            }
            StringBuilder sig = new StringBuilder();
            for (int i = 0; i < rows.size(); i++) sig.append(rows.get(i)[0]).append(rows.get(i)[1]).append(colors.get(i));
            if (sig.toString().equals(shownList[0]) && box.getChildCount() > 0) return;
            shownList[0] = sig.toString();
            box.removeAllViews();
            if (rows.isEmpty()) box.addView(text("None can be read yet", 13, SOFT, false));
            for (int i = 0; i < rows.size(); i++) {
                LinearLayout r = new LinearLayout(this);
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setMinimumHeight(dp(38));
                r.addView(text(rows.get(i)[0], 15, GREY, false), new LinearLayout.LayoutParams(0, -2, 1));
                r.addView(text(rows.get(i)[1] + "  ", 14, GREY, true));
                View d = new View(this);
                GradientDrawable g = new GradientDrawable();
                g.setShape(GradientDrawable.OVAL);
                g.setColor(colors.get(i));
                d.setBackground(g);
                r.addView(d, new LinearLayout.LayoutParams(dp(12), dp(12)));
                box.addView(r);
                box.addView(line());
            }
        };
        fill.run();
        live.add(fill);
        wide(button("Change priority", false, () -> go("networks")), 8);
    }

    private List<Net.Saved> ranked() {
        List<Net.Saved> all = Net.saved(this);
        Rank.sort(this, all);
        return all;
    }

    private void legend(int color, String name, String meaning) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(36));
        View d = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        d.setBackground(g);
        r.addView(d, new LinearLayout.LayoutParams(dp(14), dp(14)));
        r.addView(text("  " + name, 14, GREY, true), new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(text(meaning, 14, GREY, false));
        add(r);
        add(line());
    }

    private boolean section(int n, String title) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(54));
        r.setBackground(focusable(WHITE, 0xFFE6EDF1, 0));
        TextView num = text(String.format(Locale.US, "%02d", n), 16, BLUE, true);
        r.addView(num, new LinearLayout.LayoutParams(dp(34), -2));
        r.addView(text(title, 16, GREY, true), new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(text(open == n ? "▾" : "▸", 18, BLUE, true));
        r.setFocusable(true);
        r.setClickable(true);
        r.setOnClickListener(v -> { open = open == n ? 0 : n; render(); });
        add(r);
        add(line());
        return open == n;
    }

    private void choose(String label, String key, int def, int[] values, String[] names) {
        int cur = P.num(this, key, def), at = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) at = i;
        int next = values[(at + 1) % values.length];
        row(label, names[at], null, () -> { P.set(this, key, next); render(); });
    }

    private void toggle(String label, String key, boolean def) {
        boolean v = P.on(this, key, def);
        row(label, v ? "On" : "Off", null, () -> {
            P.set(this, key, !v);
            if (key.equals("floating") || key.equals("floatSpeed")) service("refresh");
            render();
        });
    }

    private void settings() {
        head("02", "SETTINGS");
        if (section(1, "Permissions and support")) {
            row("1.1  All permissions", allGood() ? "All allowed" : "Missing some", null, () -> go("permissions"));
        }
        if (section(2, "Networks and priority")) {
            row("2.1  Saved networks and priority", String.valueOf(Net.saved(this).size()), null, () -> go("networks"));
            choose("2.2  Choose the network by", "mode", 0, new int[]{0, 1}, new String[]{"Best performance", "My order"});
        }
        if (section(3, "Fast switching")) {
            choose("3.1  Check router every", "checkMs", 500, new int[]{500, 1000, 2000}, new String[]{"0.5 s", "1 s", "2 s"});
            choose("3.2  Switch after", "misses", 2, new int[]{2, 3, 5}, new String[]{"2 missed checks", "3 missed checks", "5 missed checks"});
            choose("3.3  Hold before leaving a weak network", "holdS", 60, new int[]{30, 60, 180}, new String[]{"30 s", "60 s", "3 min"});
            toggle("3.4  Move when signal is weak", "weakSwitch", true);
            toggle("3.5  Prepare backup when signal is low", "prepare", true);
            toggle("3.6  Mobile data when no Wi-Fi works", "useData", true);
            toggle("3.7  Save battery when idle", "batterySave", true);
        }
        if (section(4, "Internet speed and location")) {
            row("4.1  Speed and location", "Open", null, () -> go("speed"));
            choose("4.2  Automatic test when idle", "speedHours", 6, new int[]{0, 6, 24}, new String[]{"Off", "Every 6 h", "Once a day"});
            choose("4.3  Data limit per test", "dataMb", 25, new int[]{10, 25, 50}, new String[]{"10 MB", "25 MB", "50 MB"});
            toggle("4.4  Show city and provider", "showPlace", true);
            toggle("4.5  Warn if location changes", "warnPlace", true);
            choose("4.6  Show speed in", "unit", 0, new int[]{0, 1, 2}, new String[]{"MB/s", "KB/s", "Mbps"});
        }
        if (section(5, "Status lamp and notification")) {
            row("5.1  Permanent notification", "Always on", "Android requires it while watching", null);
            toggle("5.2  Floating lamp on top of apps", "floating", true);
            toggle("5.3  Sound on failure", "sound", false);
            toggle("5.4  Start when the device starts", "autostart", true);
            toggle("5.5  Show download and upload speed on the lamp", "floatSpeed", true);
            legend(0xFF1E7A46, "Green", "Connected and healthy");
            legend(0xFFD08000, "Amber", "Weak, or switching now");
            legend(0xFFD90000, "Red", "No internet");
            legend(0xFF808285, "Grey", "Monitoring paused");
        }
        if (section(6, "History and share")) {
            row("6.1  History, errors, reports", "Open", null, () -> go("history"));
            row("6.2  Back up everything", "Back up", "Settings, Wi-Fi names and typed passwords, history. Locked with your password.", this::backupDialog);
            row("6.3  Restore a backup", "Restore", "Needs the same password.", this::restorePick);
        }
        if (section(7, "Claude connector")) {
            row("7.1  Connector", Connector.on(this) ? "On" : "Off", null, () -> go("connector"));
        }
        if (section(8, "Updates and about")) {
            row("8.1  Updates", "Build " + Updater.current(this), null, () -> go("update"));
            row("8.2  Tutorial (PDF)", "Open", null, this::tutorial);
        }
        wide(button("Back", false, () -> go("home")), 14);
    }

    // ------------------------------------------------------------ permissions
    private static boolean has(Context c, String p) { return Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    private static boolean locationOn(Context c) { return Blind.locationOn(c); }

    private static boolean battery(Context c) {
        return Build.VERSION.SDK_INT < 23 || ((PowerManager) c.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(c.getPackageName());
    }

    private static boolean notifications(Context c) {
        return Build.VERSION.SDK_INT < 24 || ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).areNotificationsEnabled();
    }

    static String permissionText(Context c) {
        return "Precise location: " + yes(has(c, Manifest.permission.ACCESS_FINE_LOCATION))
            + "\nLocation all the time: " + yes(Build.VERSION.SDK_INT < 29 || has(c, "android.permission.ACCESS_BACKGROUND_LOCATION"))
            + "\nLocation switched on: " + yes(locationOn(c))
            + "\nStorage for history: " + yes(has(c, Manifest.permission.WRITE_EXTERNAL_STORAGE))
            + "\nNotifications: " + yes(notifications(c))
            + "\nNo battery limit: " + yes(battery(c))
            + "\nShow over other apps: " + yes(Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c));
    }

    private static String yes(boolean b) { return b ? "allowed" : "MISSING"; }
    private boolean allGood() { return !permissionText(this).contains("MISSING"); }

    private static final class Perm {
        final String title, why; final boolean ok; final Runnable ask;
        Perm(String t, String w, boolean o, Runnable a) { title = t; why = w; ok = o; ask = a; }
    }

    private List<Perm> perms() {
        ArrayList<Perm> l = new ArrayList<>();
        l.add(new Perm("Precise location", "Android needs it to show Wi-Fi names", has(this, Manifest.permission.ACCESS_FINE_LOCATION),
            () -> request(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)));
        l.add(new Perm("Location all the time", "Keeps working with the screen off",
            Build.VERSION.SDK_INT < 29 || has(this, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            () -> { request("android.permission.ACCESS_BACKGROUND_LOCATION"); if (Build.VERSION.SDK_INT >= 30) appSettings(); }));
        l.add(new Perm("Location switched on", "Android hides networks without it", locationOn(this),
            () -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))));
        l.add(new Perm("Storage", "History in Download/NovaConnect", has(this, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            () -> request(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE)));
        l.add(new Perm("Notifications", "The permanent status", notifications(this),
            () -> { if (Build.VERSION.SDK_INT >= 33) request("android.permission.POST_NOTIFICATIONS"); appSettings(); }));
        l.add(new Perm("No battery limit", "Stops Android putting it to sleep", battery(this),
            () -> startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())))));
        l.add(new Perm("Show over other apps", "Draws the floating lamp", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this),
            () -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())))));
        l.add(new Perm("Keep-alive check", "Battery and auto-start settings that stop apps", P.on(this, "keepChecked", false), this::keepAlive));
        return l;
    }

    private void ask(Perm p) {
        try { p.ask.run(); }
        catch (Exception e) { toast("This device has no screen for it. Open Android Settings, Apps, Nova Connect."); appSettings(); }
    }

    /** The phone maker's own settings, which Android cannot report to apps. */
    private void keepAlive() {
        String maker = Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
        String how = maker.contains("samsung") ? "Battery, set to Unrestricted. Also remove Nova Connect from Sleeping apps."
            : maker.contains("xiaomi") || maker.contains("redmi") || maker.contains("poco") ? "Switch on Autostart, and set Battery saver to No restrictions."
            : maker.contains("huawei") || maker.contains("honor") ? "App launch: manage by hand and allow all three."
            : maker.contains("oppo") || maker.contains("realme") || maker.contains("vivo") || maker.contains("oneplus") ? "Allow Auto-launch and background activity."
            : "Set Battery to Unrestricted, and leave Nova Connect out of any cleaner or task killer.";
        new android.app.AlertDialog.Builder(this).setTitle("Keep Nova running")
            .setMessage(how + "\n\nNever use Force stop: Nova cannot restart after it until you open it.")
            .setPositiveButton("Open settings", (d, w) -> { P.set(this, "keepChecked", true); appSettings(); })
            .setNegativeButton("Later", null).show();
    }

    private void guide() {
        if (!guided) return;
        ui.removeCallbacks(nextStep);
        ui.postDelayed(nextStep, 700);
    }

    /** "Allow all, step by step": opens the next missing permission each time you come back. */
    private void step() {
        if (!guided || !front) return;
        for (Perm p : perms()) {
            if (p.ok || tried.contains(p.title)) continue;
            tried.add(p.title);
            toast(p.title + ": allow it, then press Back if needed");
            ask(p);
            return;
        }
        guided = false;
        toast(allGood() ? "All permissions are allowed" : "Some are still missing. Tap the lines that say Allow.");
        render();
    }

    private void appSettings() {
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
        catch (Exception ignored) { }
    }

    private void request(String... p) {
        if (Build.VERSION.SDK_INT >= 23) requestPermissions(p, 1);
    }

    private void permissions() {
        head("03", "PERMISSIONS");
        List<Perm> l = perms();
        int done = 0;
        for (Perm p : l) if (p.ok) done++;
        sec(done + " of " + l.size() + " allowed");
        int n = 1;
        for (Perm p : l) row("3." + (n++) + "  " + p.title, p.ok ? "Allowed" : "Allow", p.why, p.ok ? null : () -> ask(p));
        row("3." + (n++) + "  Wi-Fi control", "Allowed", "Given when the app is installed", null);
        toggle("3." + n + "  Start when the device starts", "autostart", true);
        if (done < l.size()) wide(button("Allow all, step by step", true, () -> { guided = true; tried.clear(); step(); }), 14);
        note("Android asks you to confirm each one once.");
        wide(button("Done", done == l.size(), () -> { guided = false; go("home"); }), 14);
    }

    // ------------------------------------------------------------ networks
    private List<String> list(String key) {
        ArrayList<String> l = new ArrayList<>();
        for (String s : P.str(this, key, "").split("\n")) if (!s.isEmpty()) l.add(s);
        return l;
    }

    private void networks() {
        head("02.1", "NETWORKS");
        boolean mine = Rank.myOrder(this);
        choose("Choose the network by", "mode", 0, new int[]{0, 1}, new String[]{"Best performance", "My order"});
        note(mine ? "Use the arrows to set your order. Nova returns to a higher one after it has been in range for a minute."
            : "Nova picks by signal and what it measured on each network before. Choose \"My order\" to set the priority yourself.");
        List<Net.Saved> all = ranked();
        List<String> order = list("order"), never = list("never");
        if (mine && !all.isEmpty()) {     // every saved network gets a number the first time
            ArrayList<String> names = new ArrayList<>();
            for (Net.Saved s : all) names.add(s.ssid);
            boolean added = order.retainAll(names);
            for (Net.Saved s : all) if (!s.open && !order.contains(s.ssid)) { order.add(s.ssid); added = true; }
            if (added) P.set(this, "order", android.text.TextUtils.join("\n", order));
        }
        int n = 0;
        for (Net.Saved s : all) {
            n++;
            boolean off = never.contains(s.ssid);
            String sub = s.open ? "Open, no password: Nova never connects to it"
                : (s.ssid.equals(MonitorService.S.network) ? "In use" : s.visible ? "In range, " + s.rssi + " dBm" : "Out of range")
                + (Rank.latency(this, s.ssid) > 0 ? ", usual delay " + Rank.latency(this, s.ssid) + " ms" : "");
            row(n + "  " + s.ssid, s.open ? "Blocked" : off ? "Never" : "Allowed", sub, s.open ? null : () -> {
                if (!never.remove(s.ssid)) never.add(s.ssid);
                P.set(this, "never", android.text.TextUtils.join("\n", never));
                render();
            });
            if (mine && !s.open) arrows(order, s.ssid);
        }
        if (all.isEmpty()) {
            note("No saved networks can be read. Check Permissions: precise location, all the time, and Location switched on.");
            note("What Android answers:\n" + Net.listCheck(this));
            note("TEST with Shizuku (no root). " + Shizuku.state(this) + ". See the tutorial, part 5. If Shizuku is started but Nova does not see it, close Nova and open it once more.");
            wide(button("Run Shizuku test", true, () -> background("Running the Shizuku test", () -> { Shizuku.test(getApplicationContext()); ui.post(this::render); return "Done. Share the report to show the answers."; })), 10);
        }
        if (Net.viaShizuku) {
            note("The list is read with Shizuku. Nova can move to a network only after you type its password here once. The password stays on this phone, encrypted, and is never put in a report.");
            for (Net.Saved s : all) if (!s.open) wide(button((Secrets.has(this, s.ssid) ? "Password saved: " : "Add password: ") + s.ssid, false, () -> passwordDialog(s.ssid)), 6);
        }
        wide(button("Scan again", false, () -> { try { Net.wifi(this).startScan(); } catch (Exception ignored) { } ui.postDelayed(this::render, 3000); }), 14);
        wide(button("Back", false, () -> go("settings")), 10);
    }

    private void arrows(List<String> order, String ssid) {
        LinearLayout r = new LinearLayout(this);
        for (int step : new int[]{-1, 1}) {
            TextView b = button(step < 0 ? "▲ Up" : "▼ Down", false, () -> {
                int i = order.indexOf(ssid), j = i + step;
                if (i < 0 || j < 0 || j >= order.size()) return;
                Collections.swap(order, i, j);
                P.set(this, "order", android.text.TextUtils.join("\n", order));
                render();
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
            p.setMargins(dp(2), dp(4), dp(2), dp(8));
            r.addView(b, p);
        }
        add(r);
    }

    // ------------------------------------------------------------ speed
    private void speed() {
        head("04", "SPEED AND LOCATION");
        sec("4.1  INTERNET SPEED");
        row("Download", Units.stored(this, P.str(this, "down", "-")), null, null);
        row("Upload", Units.stored(this, P.str(this, "up", "-")), null, null);
        choose("Show speed in", "unit", 0, new int[]{0, 1, 2}, new String[]{"MB/s", "KB/s", "Mbps"});
        row("Tested", P.str(this, "speedAt", "never"), null, null);
        watch("Internet delay", () -> MonitorService.ms(MonitorService.S.net));
        watch("Delay variation", () -> Net.variation());
        watch("Lost requests", () -> Net.lostPercent());
        watch("Lost router checks", () -> MonitorService.S.lost + " of " + MonitorService.S.checks);
        wide(button("Run speed test", true, () -> background("Testing, about 15 seconds", () -> Speed.test(getApplicationContext()))), 12);
        sec("4.2  INTERNET LOCATION");
        row("Public IP address", P.str(this, "locIp", "-"), null, null);
        row("Country", P.str(this, "locCountry", "-"), null, null);
        if (P.on(this, "showPlace", true)) {
            row("City (approximate)", P.str(this, "locCity", "-"), null, null);
            row("Provider", P.str(this, "locIsp", "-"), null, null);
        }
        row("Seen through VPN", Net.vpnOn(this) ? "Yes" : "No", null, null);
        wide(button("Refresh location", false, () -> background("Checking", () -> {
            try { Speed.location(getApplicationContext()); return "Location updated"; }
            catch (Exception e) { return "Failed: " + e.getMessage(); }
        })), 12);
        note("The location comes from the IP address. With a VPN on it shows the VPN server.");
        wide(button("Back", false, () -> go("settings")), 10);
    }

    // ------------------------------------------------------------ history
    private void history() {
        head("06", "HISTORY AND SHARE");
        row("Kept in", Logs.dir(this).getPath().contains("Download") ? "Download/NovaConnect" : "Inside the app", null, null);
        wide(button("Share full report (text)", true, () -> share("report")), 12);
        wide(button("Share events (Excel CSV)", false, () -> share(Logs.EVENTS)), 10);
        wide(button("Share performance (Excel CSV)", false, () -> share(Logs.MINUTES)), 10);
        wide(button("Share speed tests (Excel CSV)", false, () -> share(Logs.SPEED)), 10);
        sec("6.1  LATEST EVENTS");
        List<String> l = Logs.tail(this, Logs.EVENTS, 60);
        Collections.reverse(l);
        for (String s : l) {
            TextView t = text(s.replace(",", "  "), 12, s.contains(",error,") || s.contains(",drop,") || s.contains(",crash,") || s.contains(",failure,") ? 0xFFB00000 : GREY, false);
            t.setPadding(0, dp(5), 0, dp(5));
            add(t);
            add(line());
        }
        wide(button("Back", false, () -> go("settings")), 14);
    }

    // ------------------------------------------------------------ backup
    private static final int PICK_BACKUP = 71;

    private android.widget.EditText secret(String hint) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint(hint);
        return e;
    }

    private void backupDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView t = new TextView(this);
        t.setText("Choose your personal backup password, at least 8 characters. Nobody can open the file without it, and nobody can recover it for you. Android does not give out the passwords of saved Wi-Fi networks: only the passwords you typed in Nova are saved.");
        box.addView(t);
        android.widget.EditText p1 = secret("Password"), p2 = secret("Repeat the password");
        box.addView(p1);
        box.addView(p2);
        new android.app.AlertDialog.Builder(this).setTitle("Back up everything").setView(box)
            .setPositiveButton("Back up", (d, w) -> {
                String a = p1.getText().toString();
                if (a.length() < 8) { toast("The password needs at least 8 characters"); return; }
                if (!a.equals(p2.getText().toString())) { toast("The two passwords are different"); return; }
                toast("Making the backup, please wait");
                new Thread(() -> {
                    try {
                        File f = Backup.save(getApplicationContext(), a);
                        runOnUiThread(() -> backupDone(f));
                    } catch (Exception e) {
                        runOnUiThread(() -> toast("Could not back up: " + e.getMessage()));
                    }
                }).start();
            })
            .setNegativeButton("Cancel", null).show();
    }

    private void backupDone(File f) {
        new android.app.AlertDialog.Builder(this).setTitle("Backup saved")
            .setMessage(f.getName() + "\n\nSaved in " + f.getParent() + "\n\nKeep a copy somewhere else too, for example send it to yourself.")
            .setPositiveButton("Share", (d, w) -> {
                try {
                    File out = new File(ShareProvider.dir(getApplicationContext()), f.getName());
                    try (InputStream in = new FileInputStream(f); OutputStream o = new FileOutputStream(out)) { o.write(Updater.read(in)); }
                    Intent i = new Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_STREAM, ShareProvider.uri(f.getName())).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    i.setClipData(ClipData.newRawUri(f.getName(), ShareProvider.uri(f.getName())));
                    startActivity(Intent.createChooser(i, "Send the backup"));
                } catch (Exception e) { toast("Could not share: " + e.getMessage()); }
            })
            .setNegativeButton("Close", null).show();
    }

    private void restorePick() {
        File[] l = Backup.dir(this).listFiles((d, n) -> n.endsWith(Backup.EXT));
        if (l == null || l.length == 0) { pickFile(); return; }
        java.util.Arrays.sort(l, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        String[] names = new String[Math.min(l.length, 8) + 1];
        for (int i = 0; i < names.length - 1; i++) names[i] = l[i].getName();
        names[names.length - 1] = "Choose another file...";
        new android.app.AlertDialog.Builder(this).setTitle("Restore which backup?").setItems(names, (d, i) -> {
            if (i == names.length - 1) { pickFile(); return; }
            try (InputStream in = new FileInputStream(l[i])) { restoreAsk(Updater.read(in)); }
            catch (Exception e) { toast("Could not read the file: " + e.getMessage()); }
        }).setNegativeButton("Cancel", null).show();
    }

    private void pickFile() {
        try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_BACKUP); }
        catch (Exception e) { toast("This device has no file picker. Put the backup in Download/NovaConnect and try again."); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_BACKUP || res != RESULT_OK || data == null || data.getData() == null) return;
        try (InputStream in = getContentResolver().openInputStream(data.getData())) { restoreAsk(Updater.read(in)); }
        catch (Exception e) { toast("Could not read the file: " + e.getMessage()); }
    }

    private void restoreAsk(byte[] file) {
        android.widget.EditText p = secret("Backup password");
        new android.app.AlertDialog.Builder(this).setTitle("Restore").setView(p)
            .setPositiveButton("Restore", (d, w) -> {
                String a = p.getText().toString();
                toast("Opening the backup, please wait");
                new Thread(() -> {
                    String r;
                    try { r = Backup.restore(getApplicationContext(), file, a); }
                    catch (Exception e) { r = "Could not restore: " + e.getMessage(); }
                    String fin = r;
                    runOnUiThread(() -> {
                        service("refresh");
                        render();
                        new android.app.AlertDialog.Builder(this).setTitle("Restore").setMessage(fin).setPositiveButton("OK", null).show();
                    });
                }).start();
            })
            .setNegativeButton("Cancel", null).show();
    }

    private void passwordDialog(String ssid) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint("Password of " + ssid);
        new android.app.AlertDialog.Builder(this).setTitle(ssid).setView(e)
            .setPositiveButton("Save", (d, w) -> { Secrets.set(this, ssid, e.getText().toString()); render(); })
            .setNeutralButton("Remove", (d, w) -> { Secrets.set(this, ssid, ""); render(); })
            .setNegativeButton("Cancel", null).show();
    }

    /** Copies the tutorial out of the app and opens it with the phone's PDF viewer. */
    private void tutorial() {
        try {
            String name = "Nova-Connect-Tutorial.pdf";
            File out = new File(ShareProvider.dir(this), name);
            try (InputStream in = getAssets().open(name); OutputStream o = new FileOutputStream(out)) { o.write(Updater.read(in)); }
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(ShareProvider.uri(name), "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { startActivity(i); }
            catch (Exception e) {
                Intent s = new Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, ShareProvider.uri(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                s.setClipData(ClipData.newRawUri(name, ShareProvider.uri(name)));
                startActivity(Intent.createChooser(s, "Open or send the tutorial"));
            }
        } catch (Exception e) { toast("Could not open the tutorial: " + e.getMessage()); }
    }

    private void share(String what) {
        background("Preparing", () -> {
            try {
                Context c = getApplicationContext();
                String name = what.equals("report") ? "NovaConnect-report.txt" : "NovaConnect-" + what;
                File out = new File(ShareProvider.dir(c), name);
                try (OutputStream o = new FileOutputStream(out)) {
                    if (what.equals("report")) o.write(Logs.report(c, false).getBytes("UTF-8"));
                    else {
                        File src = new File(Logs.dir(c), what);
                        if (!src.exists()) return "Nothing recorded yet";
                        try (InputStream in = new FileInputStream(src)) { o.write(Updater.read(in)); }
                    }
                }
                Intent i = new Intent(Intent.ACTION_SEND).setType(what.equals("report") ? "text/plain" : "text/csv")
                    .putExtra(Intent.EXTRA_STREAM, ShareProvider.uri(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i.setClipData(ClipData.newRawUri(name, ShareProvider.uri(name)));
                runOnUiThread(() -> startActivity(Intent.createChooser(i, "Share")));
                return "Ready";
            } catch (Exception e) {
                return "Could not share: " + e.getMessage();
            }
        });
    }

    // ------------------------------------------------------------ connector
    private void connector() {
        head("07", "CLAUDE CONNECTOR");
        note("Claude writes a request into your private GitHub repository. You tap Allow or Deny. No answer means No. It switches off after 24 hours. It cannot change settings or switch networks; names and addresses are hidden.");
        List<String> waiting = Connector.waiting(this);
        if (waiting.size() > 1) wide(button("Allow all (" + waiting.size() + ")", true, () -> { Connector.allowAll(this); render(); }), 12);
        for (String id : waiting) {
            sec("CLAUDE ASKS: " + P.str(this, "tcTool_" + id, ""));
            wide(button("Allow", true, () -> { Connector.decide(this, id, true); render(); }), 6);
            wide(button("Deny", false, () -> { Connector.decide(this, id, false); render(); }), 6);
        }
        sec("7.1  REPOSITORY (private)");
        EditText repo = field(Connector.repo(this), false);
        sec("7.2  GITHUB KEY (Contents: read and write)");
        EditText key = field(P.str(this, "tcToken", ""), true);
        wide(button("Save and check", false, () -> {
            P.set(this, "tcRepo", repo.getText().toString().trim());
            P.set(this, "tcToken", key.getText().toString().trim());
            background("Checking", () -> Connector.check(getApplicationContext()));
        }), 10);
        boolean on = Connector.on(this);
        wide(button(on ? "Switch connector off" : "Switch connector on for 24 hours", true, () -> {
            if (!on && P.str(this, "tcToken", "").length() < 10) { toast("Paste the GitHub key and save first"); return; }
            Connector.setOn(this, !on);
            render();
        }), 14);
        row("Status", on ? P.str(this, "tcStatus", "On") : "Off", null, null);
        wide(button("Back", false, () -> go("settings")), 14);
    }

    private EditText field(String value, boolean secret) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setTextColor(GREY);
        e.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        add(e);
        return e;
    }

    // ------------------------------------------------------------ update
    private void update() {
        head("08", "UPDATES");
        row("This build", String.valueOf(Updater.current(this)), null, null);
        row("Status", P.str(this, "updStatus", "Not checked yet"), null, null);
        note("Checked every hour, with a reminder every hour until installed. Each download is verified (signed checksum, SHA-256) before it can be installed.");
        if (Updater.ready(this) != null) wide(button("Install build " + P.num(this, "updBuild", 0), true, () -> toast(Updater.install(this))), 14);
        wide(button("Check now", false, () -> background("Checking GitHub", () -> Updater.check(getApplicationContext()))), 10);
        wide(button("Back", false, () -> go("settings")), 10);
    }
}
