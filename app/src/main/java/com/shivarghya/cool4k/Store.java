package com.shivarghya.cool4k;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saves videos to DCIM/Cool4K through MediaStore, so they show up in the Photos/Gallery app. */
final class Store {

    static final String FOLDER = Environment.DIRECTORY_DCIM + "/Cool4K";

    static final class Item {
        final Uri uri;
        final ParcelFileDescriptor pfd;

        Item(Uri uri, ParcelFileDescriptor pfd) {
            this.uri = uri;
            this.pfd = pfd;
        }
    }

    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private static Uri collection() {
        return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    /** Creates a hidden (pending) video entry and opens it for writing. */
    static Item create(Context c, String stamp, int part) throws IOException {
        String name = "Cool4K_" + stamp + (part > 1 ? "_part" + part : "") + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
        ContentResolver cr = c.getContentResolver();
        Uri uri = cr.insert(collection(), v);
        if (uri == null) throw new IOException("Could not create the video file");
        ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "rw");
        if (pfd == null) {
            cr.delete(uri, null, null);
            throw new IOException("Could not open the video file");
        }
        return new Item(uri, pfd);
    }

    /** Finishes a video so it becomes visible in the gallery. */
    static void publish(Context c, Item item) {
        if (item == null) return;
        closeQuietly(item.pfd);
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            c.getContentResolver().update(item.uri, v, null, null);
        } catch (Exception ignored) {
        }
    }

    /** Removes an unfinished or empty video. */
    static void discard(Context c, Item item) {
        if (item == null) return;
        closeQuietly(item.pfd);
        try {
            c.getContentResolver().delete(item.uri, null, null);
        } catch (Exception ignored) {
        }
    }

    /** Newest finished video in DCIM/Cool4K, or null. */
    static Uri latest(Context c) {
        String[] cols = {MediaStore.MediaColumns._ID};
        String where = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND "
                + MediaStore.MediaColumns.IS_PENDING + " = 0";
        String[] args = {FOLDER + "%"};
        try (Cursor cur = c.getContentResolver().query(collection(), cols, where, args,
                MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            if (cur != null && cur.moveToFirst()) {
                return ContentUris.withAppendedId(collection(), cur.getLong(0));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static long freeBytes() {
        try {
            return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private static void closeQuietly(ParcelFileDescriptor p) {
        try {
            if (p != null) p.close();
        } catch (Exception ignored) {
        }
    }

    private Store() {
    }
}
