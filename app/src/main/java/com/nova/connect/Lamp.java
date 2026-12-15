package com.nova.connect;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.graphics.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.*;

/** The permanent status lamp: the notification, and an optional small lamp on top of other apps. */
@SuppressWarnings("deprecation")
final class Lamp {
    static final int ID = 1;
    private static Hud bubble;
    private static final java.util.ArrayDeque<long[]> samples = new java.util.ArrayDeque<>(); // {time, rx, tx}, about the last 3 seconds
    private static String speedDown = "", speedUp = "";
    private static final Handler main = new Handler(Looper.getMainLooper());

    static int color(int level) {
        return level == MonitorService.OK ? 0xFF1E7A46 : level == MonitorService.WEAK ? 0xFFD08000 : level == MonitorService.DOWN ? 0xFFD90000 : 0xFF808285;
    }

    static Bitmap circle(int color) {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        new Canvas(b).drawCircle(48, 48, 40, p);
        return b;
    }

    private static PendingIntent service(Context c, String action, int code) {
        Intent i = new Intent(c, MonitorService.class).setAction(action);
        return PendingIntent.getService(c, code, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static Notification notification(Context c) {
        MonitorService.State s = MonitorService.S;
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("status", "Connection status", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            c.getSystemService(NotificationManager.class).createNotificationChannel(ch);
            b = new Notification.Builder(c, "status");
        } else b = new Notification.Builder(c);
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(R.drawable.stat).setLargeIcon(circle(color(s.level)))
            .setContentTitle(s.title + (s.network.isEmpty() ? "" : ": " + s.network) + (s.network.isEmpty() && s.rssi > -127 ? " (name hidden: allow Location)" : ""))
            .setContentText("Router " + MonitorService.ms(s.ping) + " · Internet " + MonitorService.ms(s.net) + (Net.vpnOn(c) ? " · VPN on" : ""))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setDeleteIntent(service(c, "refresh", 7));          // swiped away on new Android: put it back
        if (!s.openAsk.isEmpty()) b.addAction(new Notification.Action.Builder(0, "STAY ON IT", service(c, "stay", 5)).build());
        else if (s.roamAsk) b.addAction(new Notification.Action.Builder(0, "USE DATA", service(c, "usedata", 6)).build());
        else b.addAction(new Notification.Action.Builder(0, "TEST NOW", service(c, "test", 4)).build());
        b.addAction(new Notification.Action.Builder(0, "SWITCH", service(c, "switch", 2)).build());
        b.addAction(new Notification.Action.Builder(0, "OPEN", open).build());
        return b.build();
    }

    /** A question that needs one tap. */
    static void ask(Context c, int id, String title, String text, String label, String action) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("update", "Updates and requests", NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, "update");
        } else b = new Notification.Builder(c);
        PendingIntent open = PendingIntent.getActivity(c, id, new Intent(c, MainActivity.class).putExtra("page", "home"), PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(R.drawable.stat).setContentTitle(title).setContentText(text).setContentIntent(open).setAutoCancel(true)
            .addAction(new Notification.Action.Builder(0, label, service(c, action, id + 40)).build());
        nm.notify(id, b.build());
    }

    static void update(Context c) {
        try {
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(ID, notification(c));
        } catch (Exception ignored) { }
        Context app = c.getApplicationContext();
        main.post(() -> bubble(app));
    }

    static void remove(Context c) {
        Context app = c.getApplicationContext();
        main.post(() -> hide(app));
    }

    /** The lamp on top of other apps: no background, outlined text, and the live speed of the whole device. */
    private static final class Hud extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG), dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private int dotColor = 0xFF808285;
        private String[] text = {"", "", "", ""};
        private final int[] color = {0xFFFFFFFF, 0xFF78E696, 0xFFFFC86E, 0xFFFFFFFF};

        Hud(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            float size = 11 * c.getResources().getDisplayMetrics().scaledDensity;
            fill.setTextSize(size);
            fill.setTypeface(Typeface.DEFAULT_BOLD);
            line.setTextSize(size);
            line.setTypeface(Typeface.DEFAULT_BOLD);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(3 * d);
            line.setStrokeJoin(Paint.Join.ROUND);
            line.setColor(0xFF000000);
        }

        void set(int dot, String[] t) { dotColor = dot; text = t; requestLayout(); invalidate(); }

        @Override protected void onMeasure(int w, int h) {
            float width = 10 * d + 12 * d + 6 * d;
            for (String t : text) if (!t.isEmpty()) width += fill.measureText(t) + 8 * d;
            Paint.FontMetrics m = fill.getFontMetrics();
            setMeasuredDimension((int) width, (int) (Math.max(m.descent - m.ascent, 12 * d) + 8 * d));
        }

        @Override protected void onDraw(Canvas c) {
            Paint.FontMetrics m = fill.getFontMetrics();
            float mid = getHeight() / 2f;
            float x = 5 * d;
            dotPaint.setColor(0xFFFFFFFF);
            c.drawCircle(x + 6 * d, mid, 7 * d, dotPaint);
            dotPaint.setColor(dotColor);
            c.drawCircle(x + 6 * d, mid, 5 * d, dotPaint);
            x += 12 * d + 6 * d;
            float base = mid - (m.ascent + m.descent) / 2f;
            for (int i = 0; i < text.length; i++) {
                if (text[i].isEmpty()) continue;
                c.drawText(text[i], x, base, line);
                fill.setColor(color[i]);
                c.drawText(text[i], x, base, fill);
                x += fill.measureText(text[i]) + 8 * d;
            }
        }
    }

    /** Once a second: the speed of the whole device, from the byte counters of Android. */
    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            Hud b = bubble;
            if (b == null) return;
            Context c = b.getContext();
            long rx = android.net.TrafficStats.getTotalRxBytes(), tx = android.net.TrafficStats.getTotalTxBytes(), now = System.currentTimeMillis();
            if (rx >= 0 && tx >= 0) {
                samples.addLast(new long[]{now, rx, tx});
                while (samples.size() > 4) samples.removeFirst(); // 4 samples = 3 seconds
                long[] first = samples.peekFirst();
                double secs = (now - first[0]) / 1000.0;
                if (samples.size() >= 2 && secs > 0) {
                    speedDown = Units.value(c, Math.max(0, rx - first[1]) / secs * 8 / 1_000_000.0);
                    speedUp = Units.value(c, Math.max(0, tx - first[2]) / secs * 8 / 1_000_000.0);
                } else { speedDown = ""; speedUp = ""; }
            } else { samples.clear(); speedDown = ""; speedUp = ""; }
            show(c);
            main.postDelayed(this, 1000);
        }
    };

    private static void show(Context c) {
        if (bubble == null) return;
        String name = MonitorService.S.onData ? "Mobile data" : MonitorService.S.network;
        String state = MonitorService.S.level == MonitorService.OK
            ? (MonitorService.S.net >= 0 ? MonitorService.S.net + " ms" : "OK") : MonitorService.S.title;
        String main1 = name.isEmpty() || name.equals(state) ? state : name + " \u00B7 " + state;
        boolean speed = P.on(c, "floatSpeed", true) && !speedDown.isEmpty();
        bubble.set(color(MonitorService.S.level), new String[]{main1, speed ? "\u2193 " + speedDown : "", speed ? "\u2191 " + speedUp : "", speed ? Units.name(c) : ""});
    }

    private static void hide(Context c) {
        main.removeCallbacks(tick);
        if (bubble == null) return;
        try { ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).removeView(bubble); } catch (Exception ignored) { }
        bubble = null;
    }

    private static void bubble(Context c) {
        boolean want = MonitorService.running && P.on(c, "floating", true) && (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c));
        if (!want) { hide(c); return; }
        float d = c.getResources().getDisplayMetrics().density;
        if (bubble == null) {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            bubble = new Hud(c);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-2, -2,
                Build.VERSION.SDK_INT >= 26 ? 2038 /* TYPE_APPLICATION_OVERLAY */ : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = P.num(c, "lampX", (int) (8 * d));
            lp.y = P.num(c, "lampY", (int) (40 * d));
            bubble.setOnTouchListener(new View.OnTouchListener() {
                float sx, sy; int ox, oy; boolean moved;
                public boolean onTouch(View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_DOWN) { sx = e.getRawX(); sy = e.getRawY(); ox = lp.x; oy = lp.y; moved = false; }
                    else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                        lp.x = ox + (int) (e.getRawX() - sx);
                        lp.y = oy + (int) (e.getRawY() - sy);
                        moved |= Math.abs(e.getRawX() - sx) + Math.abs(e.getRawY() - sy) > 20;
                        wm.updateViewLayout(v, lp);
                    } else if (e.getAction() == MotionEvent.ACTION_UP) {
                        if (moved) { P.set(c, "lampX", lp.x); P.set(c, "lampY", lp.y); }
                        else c.startActivity(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    }
                    return true;
                }
            });
            try { wm.addView(bubble, lp); } catch (Exception e) { bubble = null; return; }
            samples.clear();
            main.removeCallbacks(tick);
            main.post(tick);
        }
        show(c);
    }
}
