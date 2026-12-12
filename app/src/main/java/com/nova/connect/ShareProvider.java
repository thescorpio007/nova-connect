package com.nova.connect;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/** Hands report files to WhatsApp, e-mail and so on (read-only, only the share folder). */
public class ShareProvider extends ContentProvider {
    static File dir(Context c) {
        File d = new File(c.getCacheDir(), "share");
        d.mkdirs();
        return d;
    }
    static Uri uri(String name) { return Uri.parse("content://com.nova.connect.share/" + Uri.encode(name)); }

    private File file(Uri u) { return new File(dir(getContext()), new File(String.valueOf(u.getLastPathSegment())).getName()); }

    @Override public boolean onCreate() { return true; }
    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(u), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{file(u).getName(), file(u).length()});
        return c;
    }
    @Override public String getType(Uri u) { String n = String.valueOf(u.getLastPathSegment());
        return n.endsWith(".ncbackup") ? "application/octet-stream" : n.endsWith(".pdf") ? "application/pdf" : n.endsWith(".csv") ? "text/csv" : "text/plain"; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
