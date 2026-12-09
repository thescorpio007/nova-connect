package com.nova.connect;

import android.app.Application;

/** Records any crash in the history before Android closes the app. */
public class NovaApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { Logs.crash(this, t.getName(), e); } catch (Throwable ignored) { }
            if (before != null) before.uncaughtException(t, e);
        });
    }
}
