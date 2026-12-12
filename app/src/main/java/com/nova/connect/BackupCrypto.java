package com.nova.connect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The backup file, the same on Android and Windows (no Android classes here, so it can be tested on any computer).
 * "NCB1" | iterations (4 bytes) | salt (16) | iv (16) | AES-256-CBC data | HMAC-SHA256 of everything before it.
 * The keys come from your password with PBKDF2-HMAC-SHA256. The password itself is never written anywhere.
 */
final class BackupCrypto {
    static final int ITERATIONS = 300_000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    static byte[] pbkdf2(byte[] password, byte[] salt, int iterations) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(password, "HmacSHA256"));
        m.update(salt);
        m.update(new byte[]{0, 0, 0, 1});
        byte[] u = m.doFinal();
        byte[] t = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = m.doFinal(u);
            for (int j = 0; j < t.length; j++) t[j] ^= u[j];
        }
        return t;
    }

    private static byte[][] keys(String password, byte[] salt, int iterations) throws Exception {
        byte[] master = pbkdf2(password.getBytes(UTF8), salt, iterations);
        return new byte[][]{hmac(master, "nova-enc".getBytes(UTF8)), hmac(master, "nova-mac".getBytes(UTF8))};
    }

    static byte[] encrypt(byte[] plain, String password) throws Exception {
        if (password == null || password.length() < 8) throw new IOException("The password needs at least 8 characters");
        SecureRandom r = new SecureRandom();
        byte[] salt = new byte[16], iv = new byte[16];
        r.nextBytes(salt);
        r.nextBytes(iv);
        byte[][] k = keys(password, salt, ITERATIONS);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k[0], "AES"), new IvParameterSpec(iv));
        byte[] data = c.doFinal(plain);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{'N', 'C', 'B', '1'});
        o.write(new byte[]{(byte) (ITERATIONS >>> 24), (byte) (ITERATIONS >>> 16), (byte) (ITERATIONS >>> 8), (byte) ITERATIONS});
        o.write(salt);
        o.write(iv);
        o.write(data);
        byte[] body = o.toByteArray();
        o.write(hmac(k[1], body));
        return o.toByteArray();
    }

    static byte[] decrypt(byte[] file, String password) throws Exception {
        if (file.length < 4 + 4 + 16 + 16 + 16 + 32 || file[0] != 'N' || file[1] != 'C' || file[2] != 'B' || file[3] != '1')
            throw new IOException("This is not a Nova backup file");
        int iterations = ((file[4] & 255) << 24) | ((file[5] & 255) << 16) | ((file[6] & 255) << 8) | (file[7] & 255);
        if (iterations < 10_000 || iterations > 5_000_000) throw new IOException("The backup file is damaged");
        byte[] salt = new byte[16], iv = new byte[16];
        System.arraycopy(file, 8, salt, 0, 16);
        System.arraycopy(file, 24, iv, 0, 16);
        byte[][] k = keys(password, salt, iterations);
        int bodyLen = file.length - 32;
        byte[] body = new byte[bodyLen], mac = new byte[32];
        System.arraycopy(file, 0, body, 0, bodyLen);
        System.arraycopy(file, bodyLen, mac, 0, 32);
        if (!MessageDigest.isEqual(hmac(k[1], body), mac)) throw new IOException("Wrong password, or the file is damaged");
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k[0], "AES"), new IvParameterSpec(iv));
        return c.doFinal(body, 40, bodyLen - 40);
    }
}
