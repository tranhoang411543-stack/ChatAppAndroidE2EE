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
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

public final class GalleryMediaInstrumentation {
    private GalleryMediaInstrumentation() { }

    public static void verify(Context context, File videoFixture) throws Exception {
        File oldVideo = File.createTempFile("chat-old-video-", ".mp4", context.getCacheDir());
        try {
            byte[] bytes = Files.readAllBytes(videoFixture.toPath());
            int creationOffset = fixtureCreationOffset(ByteBuffer.wrap(bytes));
            long oldCreationTime = Instant.parse("2020-03-26T16:27:58Z").getEpochSecond();
            ByteBuffer.wrap(bytes).putInt(creationOffset, (int) (oldCreationTime + 2_082_844_800L));
            Files.write(oldVideo.toPath(), bytes);
            verifySaved(context, GalleryMedia.Kind.VIDEO, oldVideo, ".mp4", "video/mp4", "video/mp4", creationOffset);
        } finally {
            oldVideo.delete();
        }
        File imageFixture = File.createTempFile("chat-image-save-", ".png", context.getCacheDir());
        Bitmap bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.GREEN);
            try (FileOutputStream output = new FileOutputStream(imageFixture)) {
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "Could not create the image fixture.");
            }
            verifySaved(context, GalleryMedia.Kind.IMAGE, imageFixture, ".png", "application/octet-stream", "image/png", -1);
        } finally {
            bitmap.recycle();
            imageFixture.delete();
        }
    }

    private static int fixtureCreationOffset(ByteBuffer video) {
        // The Android MediaMuxer fixture has a version-0 mvhd as the first child of moov.
        for (int offset = 0; offset <= video.limit() - 20; offset++) {
            if (video.getInt(offset) == 0x6d6f6f76 && video.getInt(offset + 8) == 0x6d766864
                    && video.get(offset + 12) == 0) {
                return offset + 16;
            }
        }
        throw new AssertionError("The test video does not contain the expected MP4 movie header.");
    }

    private static void verifySaved(Context context, GalleryMedia.Kind kind, File fixture, String extension,
            String declaredMime, String expectedMime, int creationOffset) throws Exception {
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
            long saveSecond = System.currentTimeMillis() / 1000;
            Uri publishedUri = media.publish();
            Item published = find(resolver, kind.collection, name);
            require(published != null && !published.pending(), "The completed media was not published.");
            require(publishedUri.equals(published.uri()), "The open action did not receive the published media URI.");
            require("Pictures/".equals(published.path()) && expectedMime.equals(published.mimeType())
                            && "Pictures".equals(published.album()),
                    "The saved media has the wrong gallery path or media type.");
            if (creationOffset >= 0) {
                require(published.dateTaken() / 1000 >= saveSecond && published.dateTaken() <= System.currentTimeMillis(),
                        "Android indexed the saved video's date as " + Instant.ofEpochMilli(published.dateTaken())
                                + " instead of its save time.");
            }
            try (InputStream original = new FileInputStream(fixture);
                 InputStream saved = resolver.openInputStream(published.uri())) {
                require(saved != null && Arrays.equals(mediaBytes(original, creationOffset), mediaBytes(saved, creationOffset)),
                        "The saved media changed outside the expected creation-time field.");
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

    private record Item(Uri uri, boolean pending, String path, String mimeType, String album, long dateTaken) { }

    private static Item find(ContentResolver resolver, Uri collection, String name) {
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.MediaColumns.DISPLAY_NAME + " = ?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {name});
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.DATE_TAKEN};
        try (Cursor cursor = resolver.query(collection, columns, query, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            return new Item(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                    cursor.getInt(1) == 1, cursor.getString(2), cursor.getString(3), cursor.getString(4), cursor.getLong(5));
        }
    }

    private static byte[] mediaBytes(InputStream input, int creationOffset) throws IOException {
        byte[] bytes = input.readAllBytes();
        if (creationOffset >= 0) Arrays.fill(bytes, creationOffset, creationOffset + Integer.BYTES, (byte) 0);
        return bytes;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
