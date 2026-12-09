package com.nova.connect;

import android.content.Context;
import android.content.SharedPreferences;

/** Settings, kept in one place. */
final class P {
    static SharedPreferences sp(Context c) { return c.getApplicationContext().getSharedPreferences("nova", Context.MODE_PRIVATE); }
    static boolean on(Context c, String k, boolean def) { return sp(c).getBoolean(k, def); }
    static int num(Context c, String k, int def) { return sp(c).getInt(k, def); }
    static String str(Context c, String k, String def) { return sp(c).getString(k, def); }
    static void set(Context c, String k, boolean v) { sp(c).edit().putBoolean(k, v).apply(); }
    static void set(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
    static void set(Context c, String k, String v) { sp(c).edit().putString(k, v).apply(); }
    static void set(Context c, String k, long v) { sp(c).edit().putLong(k, v).apply(); }
    static long time(Context c, String k) { return sp(c).getLong(k, 0L); }

    static int checkMs(Context c) { return num(c, "checkMs", 500); }
    static int misses(Context c) { return num(c, "misses", 2); }
    static int holdS(Context c) { return num(c, "holdS", 60); }
}
