package com.nova.connect;

import android.app.Application;

/** Records any crash in the history before Android closes the app. */
public class NovaApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        if (android.os.Build.VERSION.SDK_INT >= 24) {       // the Shizuku connection needs Android 7; older tablets keep it off
            try {
                getPackageManager().setComponentEnabledSetting(new android.content.ComponentName(this, "rikka.shizuku.ShizukuProvider"),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP);
            } catch (Throwable ignored) { }
        }
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { Logs.crash(this, t.getName(), e); } catch (Throwable ignored) { }
            if (before != null) before.uncaughtException(t, e);
        });
    }
}
