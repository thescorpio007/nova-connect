package com.nova.connect;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * An alarm that starts the watcher again if Android stopped it, and ends it for a fresh start if it froze.
 * It cannot act after "Force stop": Android removes the alarm until the app is opened again.
 */
public class Watchdog extends BroadcastReceiver {
    static final long EVERY = 5 * 60_000L;

    /** Sets (or moves) the single alarm. */
    static void next(Context c, long inMs) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent p = PendingIntent.getBroadcast(c, 900, new Intent(c, Watchdog.class), PendingIntent.FLAG_UPDATE_CURRENT);
        long at = SystemClock.elapsedRealtime() + inMs;
        try {
            if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, p);
            else am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, p);
        } catch (Exception e) {
            Logs.event(c, "error", "", "keep-running timer: " + e.getMessage());
        }
    }

    @Override public void onReceive(Context c, Intent i) {
        if (MonitorService.running && MonitorService.silentFor() > 120_000) {
            if (P.on(c, "stale", false)) {          // silent twice in a row: frozen, not just asleep
                P.set(c, "stale", false);
                Logs.event(c, "restart", "", "Nova had stopped answering and was restarted");
                next(c, 3000);
                android.os.Process.killProcess(android.os.Process.myPid());
                return;
            }
            P.set(c, "stale", true);
            next(c, 60_000);
            return;
        }
        P.set(c, "stale", false);
        next(c, EVERY);
        MonitorService.start(c);                     // does nothing new when it is already running
    }
}
