package com.nova.connect;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Wi-Fi passwords typed by the user. Encrypted with a key that stays inside the phone; never in reports, logs or code. */
final class Secrets {
    private static final String ALIAS = "novaconnect_wifi";

    static boolean available() { return Build.VERSION.SDK_INT >= 23; }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            g.generateKey();
        }
        return (SecretKey) ks.getKey(ALIAS, null);
    }

    private static String name(String ssid) { return "pw_" + Base64.encodeToString(ssid.getBytes(), Base64.NO_WRAP | Base64.URL_SAFE); }

    /** The names of the networks that have a typed password. */
    static java.util.List<String> ssids(Context c) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String k : P.sp(c).getAll().keySet()) {
            if (!k.startsWith("pw_")) continue;
            try { out.add(new String(Base64.decode(k.substring(3), Base64.NO_WRAP | Base64.URL_SAFE), "UTF-8")); } catch (Exception ignored) { }
        }
        return out;
    }

    static boolean has(Context c, String ssid) { return P.sp(c).contains(name(ssid)); }

    static void set(Context c, String ssid, String password) {
        try {
            if (password == null || password.isEmpty()) { P.sp(c).edit().remove(name(ssid)).apply(); return; }
            Cipher k = Cipher.getInstance("AES/GCM/NoPadding");
            k.init(Cipher.ENCRYPT_MODE, key());
            byte[] enc = k.doFinal(password.getBytes("UTF-8"));
            byte[] all = new byte[k.getIV().length + enc.length];
            System.arraycopy(k.getIV(), 0, all, 0, k.getIV().length);
            System.arraycopy(enc, 0, all, k.getIV().length, enc.length);
            P.set(c, name(ssid), Base64.encodeToString(all, Base64.NO_WRAP));
        } catch (Exception e) { Logs.event(c, "error", "", "could not keep a password: " + e.getClass().getSimpleName()); }
    }

    static String get(Context c, String ssid) {
        try {
            String v = P.str(c, name(ssid), null);
            if (v == null) return null;
            byte[] all = Base64.decode(v, Base64.NO_WRAP);
            Cipher k = Cipher.getInstance("AES/GCM/NoPadding");
            k.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
            return new String(k.doFinal(all, 12, all.length - 12), "UTF-8");
        } catch (Exception e) { return null; }
    }
}
