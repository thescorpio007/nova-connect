package com.nova.connect;

import android.content.Context;
import java.util.Locale;

/** Speeds are measured in Mbps and shown as MB/s (default), KB/s or Mbps. */
final class Units {
    static final String[] NAMES = {"MB/s", "KB/s", "Mbps"};

    static int unit(Context c) { return Math.max(0, Math.min(2, P.num(c, "unit", 0))); }
    static String name(Context c) { return NAMES[unit(c)]; }

    static String value(Context c, double mbps) {
        int u = unit(c);
        if (u == 0) return String.format(Locale.US, "%.2f", mbps / 8);
        if (u == 1) return String.format(Locale.US, "%.0f", mbps * 125);
        return String.format(Locale.US, "%.1f", mbps);
    }

    /** A stored test result ("-", "failed" or Mbps) as text with its unit. */
    static String stored(Context c, String v) {
        if (v.equals("failed")) return "Test failed";
        try { return value(c, Double.parseDouble(v)) + " " + name(c); }
        catch (NumberFormatException e) { return "-"; }
    }

    static String traffic(Context c, long bytesPerSecond) { return value(c, bytesPerSecond * 8 / 1_000_000.0) + " " + name(c); }
}
