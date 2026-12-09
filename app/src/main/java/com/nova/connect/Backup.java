package com.nova.connect;

import android.content.Context;
import java.io.*;
import org.json.JSONObject;

/** Saves and restores the settings (never the GitHub key). */
final class Backup {
    private static final String[] KEYS = {"checkMs", "misses", "holdS", "weakSwitch", "prepare", "speedHours", "dataMb", "warnPlace",
        "showPlace", "mode", "unit", "useData", "batterySave", "floating", "autostart", "sound", "order", "never", "tcRepo"};
    private static final String NAME = "settings-backup.json";

    static String save(Context c) {
        try {
            JSONObject o = new JSONObject();
            for (String k : KEYS) if (P.sp(c).contains(k)) o.put(k, P.sp(c).getAll().get(k));
            File f = new File(Logs.dir(c), NAME);
            try (Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8")) { w.write(o.toString(2)); }
            return "Settings saved to " + f.getPath();
        } catch (Exception e) {
            return "Could not save: " + e.getMessage();
        }
    }

    static String restore(Context c) {
        File f = new File(Logs.dir(c), NAME);
        if (!f.exists()) return "No saved settings found";
        try (InputStream in = new FileInputStream(f)) {
            JSONObject o = new JSONObject(new String(Updater.read(in), "UTF-8"));
            for (String k : KEYS) {
                Object v = o.opt(k);
                if (v instanceof Boolean) P.set(c, k, (boolean) (Boolean) v);
                else if (v instanceof Integer) P.set(c, k, (int) (Integer) v);
                else if (v instanceof String) P.set(c, k, (String) v);
            }
            return "Settings restored";
        } catch (Exception e) {
            return "Could not restore: " + e.getMessage();
        }
    }
}
