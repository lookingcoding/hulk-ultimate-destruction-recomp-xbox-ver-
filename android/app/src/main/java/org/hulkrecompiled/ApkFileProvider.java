package org.hulkrecompiled;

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

/**
 * Minimal ContentProvider that exposes:
 * <ul>
 *   <li>the self-repacked APK to Android's PackageInstaller ({@link #APK_NAME}), and</li>
 *   <li>the bounded plain-text launcher log when explicitly shared by the user ({@link #LOG_NAME}).</li>
 * </ul>
 * Kept free of AndroidX dependencies.
 */
public class ApkFileProvider extends ContentProvider {
    static final String AUTHORITY = "org.hulkrecompiled.apkprovider";
    static final String APK_NAME = "hulk-repacked-signed.apk";
    static final String LOG_NAME = "hulk-android-launcher.log";

    static Uri apkUri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(APK_NAME).build();
    }

    static Uri logUri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(LOG_NAME).build();
    }

    static File apkFile(Context ctx) {
        return new File(ctx.getCacheDir(), APK_NAME);
    }

    static File logFile(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        return new File(new File(base, "logs"), "launcher.log");
    }

    private File resolveFile(Uri uri) {
        String seg = uri != null ? uri.getLastPathSegment() : null;
        if (LOG_NAME.equals(seg)) {
            return logFile(getContext());
        }
        return apkFile(getContext());
    }

    private String resolveDisplayName(Uri uri) {
        String seg = uri != null ? uri.getLastPathSegment() : null;
        return LOG_NAME.equals(seg) ? LOG_NAME : APK_NAME;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String seg = uri != null ? uri.getLastPathSegment() : null;
        if (LOG_NAME.equals(seg)) {
            return "text/plain";
        }
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f = resolveFile(uri);
        String displayName = resolveDisplayName(uri);
        String[] cols = projection != null ? projection : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = displayName;
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveFile(uri);
        if (!f.isFile()) throw new FileNotFoundException(f.getAbsolutePath());
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
