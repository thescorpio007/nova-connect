package com.nova.connect;

import java.nio.file.Files;
import java.nio.file.Paths;

/** Build check: the backup file made on Windows must open here, and the lock must refuse a wrong password and a changed file. */
public class BackupCryptoTest {
    public static void main(String[] a) throws Exception {
        String v = new String(BackupCrypto.decrypt(Files.readAllBytes(Paths.get(a[0])), "test-password-123"), "UTF-8");
        if (!v.equals("{\"vector\":\"cross-platform\"}")) throw new Exception("test file did not open: " + v);
        byte[] f = BackupCrypto.encrypt("round trip".getBytes("UTF-8"), "another-pass-9");
        if (!new String(BackupCrypto.decrypt(f, "another-pass-9"), "UTF-8").equals("round trip")) throw new Exception("round trip failed");
        try { BackupCrypto.decrypt(f, "wrong-pass-99"); throw new Exception("wrong password accepted"); } catch (java.io.IOException ok) { }
        f[50] ^= 1;
        try { BackupCrypto.decrypt(f, "another-pass-9"); throw new Exception("changed file accepted"); } catch (java.io.IOException ok) { }
        System.out.println("Backup lock test passed");
    }
}
