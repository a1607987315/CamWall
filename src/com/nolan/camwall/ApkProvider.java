package com.nolan.camwall;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 2.5: serves the downloaded/uploaded update APK to the system installer.
 *
 * No AndroidX FileProvider in this project, and file:// URIs throw
 * FileUriExposedException on Android 7 when targetSdk >= 24 (ours is 25),
 * so this tiny provider hands the installer a content:// URI with a
 * per-intent read grant. It only ever serves the one known update file
 * in the app cache; the URI path is not mapped to the filesystem.
 */
public class ApkProvider extends ContentProvider {

    public static final String AUTHORITY = "com.nolan.camwall.apkprovider";

    public static File updateDir(android.content.Context ctx) {
        File dir = new File(ctx.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File updateApk(android.content.Context ctx) {
        return new File(updateDir(ctx), "CamWall.apk");
    }

    public static Uri updateUri() {
        return Uri.parse("content://" + AUTHORITY + "/CamWall.apk");
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        if (getContext() == null
                || !"/CamWall.apk".equals(uri.getPath())) {
            throw new FileNotFoundException("unknown uri");
        }
        File f = updateApk(getContext());
        if (!f.isFile()) throw new FileNotFoundException("no update apk");
        return ParcelFileDescriptor.open(f,
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override public Cursor query(Uri uri, String[] projection,
                                  String selection, String[] selectionArgs,
                                  String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection,
                                String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values,
                                String selection, String[] selectionArgs) {
        return 0;
    }
}
