package com.chatapp.android.storage;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.webkit.MimeTypeMap;

import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;

/** An app-owned MediaStore item that stays hidden until the download is verified. */
final class GalleryMedia {
    enum Kind {
        IMAGE(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                Environment.DIRECTORY_PICTURES, "image/", "image/jpeg"),
        VIDEO(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                Environment.DIRECTORY_MOVIES, "video/", "video/mp4");

        final Uri collection;
        final String directory;
        final String mimePrefix;
        final String fallbackMime;

        Kind(Uri collection, String directory, String mimePrefix, String fallbackMime) {
            this.collection = collection;
            this.directory = directory;
            this.mimePrefix = mimePrefix;
            this.fallbackMime = fallbackMime;
        }

        String mimeType(String name, String declared) {
            if (declared != null && declared.toLowerCase(Locale.ROOT).startsWith(mimePrefix)) return declared;
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
                String inferred = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (inferred != null && inferred.startsWith(mimePrefix)) return inferred;
            }
            return fallbackMime;
        }
    }

    private final ContentResolver resolver;
    private final Uri uri;

    private GalleryMedia(ContentResolver resolver, Uri uri) {
        this.resolver = resolver;
        this.uri = uri;
    }

    static GalleryMedia create(Context context, Kind kind, String name, String mimeType, long size) throws IOException {
        StatFs storage = new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath());
        if (storage.getAvailableBytes() < size) throw new StorageFull();

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, kind.mimeType(name, mimeType));
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, kind.directory + "/ChatApp");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(kind.collection, values);
        if (uri == null) throw new IOException("Could not create the gallery item.");
        return new GalleryMedia(resolver, uri);
    }

    FileOutputStream open() throws IOException {
        ParcelFileDescriptor file = resolver.openFileDescriptor(uri, "w");
        if (file == null) throw new IOException("Could not open the gallery item.");
        return new ParcelFileDescriptor.AutoCloseOutputStream(file);
    }

    void publish() throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        if (resolver.update(uri, values, null, null) != 1) throw new IOException("Could not publish the gallery item.");
    }

    void discard() {
        try {
            resolver.delete(uri, null, null);
        } catch (RuntimeException ignored) {
            // An unpublished MediaStore item remains hidden and expires automatically.
        }
    }

    static boolean isStorageFull(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof StorageFull || cause instanceof ErrnoException errno && errno.errno == OsConstants.ENOSPC) {
                return true;
            }
        }
        return false;
    }

    private static final class StorageFull extends IOException { }
}
