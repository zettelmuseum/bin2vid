package de.zettelmuseum.bin2vid;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

public final class RoundTripTestProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (getContext() == null || uri.getPathSegments().size() != 1) {
            throw new FileNotFoundException("Invalid round-trip test URI");
        }
        String name = uri.getPathSegments().get(0);
        if (!"input".equals(name) && !"video".equals(name) && !"output".equals(name)) {
            throw new FileNotFoundException("Unknown round-trip test file");
        }
        Context target;
        try {
            target = getContext().createPackageContext("de.zettelmuseum.bin2vid", 0);
        } catch (Exception error) {
            throw new FileNotFoundException("Cannot access target app cache: " + error);
        }
        File file = new File(target.getCacheDir(), "roundtrip-" + name);
        int flags;
        if ("r".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        } else if ("w".equals(mode) || "wt".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        } else {
            flags = ParcelFileDescriptor.MODE_READ_WRITE
                    | ParcelFileDescriptor.MODE_CREATE;
        }
        return ParcelFileDescriptor.open(file, flags);
    }
}
