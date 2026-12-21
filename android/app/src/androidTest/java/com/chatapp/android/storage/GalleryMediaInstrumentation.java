package com.chatapp.android.storage;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;

public final class GalleryMediaInstrumentation {
    private GalleryMediaInstrumentation() { }

    public static void verify(Context context, File videoFixture) throws Exception {
        verifySaved(context, GalleryMedia.Kind.VIDEO, videoFixture, ".mp4", "video/mp4", "video/mp4", "Movies/ChatApp/");
        File imageFixture = File.createTempFile("chat-image-save-", ".png", context.getCacheDir());
        Bitmap bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.GREEN);
            try (FileOutputStream output = new FileOutputStream(imageFixture)) {
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "Could not create the image fixture.");
            }
            verifySaved(context, GalleryMedia.Kind.IMAGE, imageFixture, ".png", "application/octet-stream",
                    "image/png", "Pictures/ChatApp/");
        } finally {
            bitmap.recycle();
            imageFixture.delete();
        }
    }

    private static void verifySaved(Context context, GalleryMedia.Kind kind, File fixture, String extension,
            String declaredMime, String expectedMime, String expectedPath) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        String name = "chat-gallery-save-" + UUID.randomUUID() + extension;
        GalleryMedia media = GalleryMedia.create(context, kind, name, declaredMime, fixture.length());
        try {
            try (InputStream input = new FileInputStream(fixture); FileOutputStream output = media.open()) {
                byte[] buffer = new byte[64 * 1024];
                for (int read; (read = input.read(buffer)) != -1; ) output.write(buffer, 0, read);
                output.getFD().sync();
            }
            Item pending = find(resolver, kind.collection, name);
            require(pending != null && pending.pending(), "The media must stay pending while it is being written.");
            media.publish();
            Item published = find(resolver, kind.collection, name);
            require(published != null && !published.pending(), "The completed media was not published.");
            require(expectedPath.equals(published.path()) && expectedMime.equals(published.mimeType()),
                    "The saved media has the wrong gallery path or media type.");
            try (InputStream original = new FileInputStream(fixture);
                 InputStream saved = resolver.openInputStream(published.uri())) {
                require(saved != null && Arrays.equals(digest(original), digest(saved)), "The saved media differs from the original.");
            }
        } finally {
            media.discard();
        }
        require(find(resolver, kind.collection, name) == null, "The instrumentation did not remove its published media.");

        GalleryMedia incomplete = GalleryMedia.create(context, kind, name, declaredMime, fixture.length());
        try {
            try (FileOutputStream output = incomplete.open()) { output.write(1); }
            Item pending = find(resolver, kind.collection, name);
            require(pending != null && pending.pending(), "A partial save became visible prematurely.");
        } finally {
            incomplete.discard();
        }
        require(find(resolver, kind.collection, name) == null, "Discard left partial media in MediaStore.");

        try {
            GalleryMedia impossible = GalleryMedia.create(context, kind, name, declaredMime, Long.MAX_VALUE);
            impossible.discard();
            throw new AssertionError("The gallery writer accepted a file larger than the available storage.");
        } catch (IOException expected) {
            require(GalleryMedia.isStorageFull(expected), "Insufficient storage was not recognized.");
        }
        require(find(resolver, kind.collection, name) == null, "An insufficient-space failure left a gallery item.");
    }

    private record Item(Uri uri, boolean pending, String path, String mimeType) { }

    private static Item find(ContentResolver resolver, Uri collection, String name) {
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.MediaColumns.DISPLAY_NAME + " = ?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {name});
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE};
        try (Cursor cursor = resolver.query(collection, columns, query, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            return new Item(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                    cursor.getInt(1) == 1, cursor.getString(2), cursor.getString(3));
        }
    }

    private static byte[] digest(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        for (int read; (read = input.read(buffer)) != -1; ) digest.update(buffer, 0, read);
        return digest.digest();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
