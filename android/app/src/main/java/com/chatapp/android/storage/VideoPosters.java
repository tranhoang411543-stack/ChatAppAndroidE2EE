package com.chatapp.android.storage;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.model.Models;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/** Encodes small posters suitable for the encrypted attachment description. */
public final class VideoPosters {
    private static final int MAX_SIDE = 256;
    private static final int MAX_JPEG_BYTES = 18 * 1024;
    private static final int MAX_ENCODED_BYTES = (MAX_JPEG_BYTES * 4 + 2) / 3;

    private VideoPosters() { }

    public static Models.VideoPoster extract(Context context, Uri video) {
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            reader.setDataSource(context, video);
            String duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durationMs = duration == null ? 0 : Long.parseLong(duration);
            Bitmap frame = reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_SIDE, MAX_SIDE);
            if (frame == null) return null;
            try {
                return encode(frame, durationMs);
            } finally {
                frame.recycle();
            }
        } catch (Exception unavailable) {
            return null;
        }
    }

    public static Models.VideoPoster encode(Bitmap frame, long durationMs) {
        double scale = Math.min(1.0, (double) MAX_SIDE / Math.max(frame.getWidth(), frame.getHeight()));
        Bitmap scaled = frame;
        if (scale < 1.0) {
            int width = Math.max(1, (int) Math.round(frame.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(frame.getHeight() * scale));
            scaled = Bitmap.createScaledBitmap(frame, width, height, true);
        }
        try {
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(MAX_JPEG_BYTES);
            for (int quality : new int[] {80, 62, 44, 30}) {
                jpeg.reset();
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, jpeg) && jpeg.size() <= MAX_JPEG_BYTES) {
                    return new Models.VideoPoster(Base64Url.encode(jpeg.toByteArray()), Math.max(0, durationMs));
                }
            }
            return null;
        } finally {
            if (scaled != frame) scaled.recycle();
        }
    }

    public static Bitmap decode(Models.VideoPoster poster) {
        if (poster == null || poster.jpeg().length() > MAX_ENCODED_BYTES) return null;
        try {
            byte[] jpeg = Base64Url.decode(poster.jpeg());
            if (jpeg.length == 0 || jpeg.length > MAX_JPEG_BYTES) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                    || bounds.outWidth > MAX_SIDE || bounds.outHeight > MAX_SIDE) return null;
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    public static JSONObject toJson(Models.VideoPoster poster) throws JSONException {
        return new JSONObject().put("jpeg", poster.jpeg()).put("durationMs", poster.durationMs());
    }

    public static Models.VideoPoster fromJson(JSONObject json) {
        if (json == null) return null;
        String jpeg = json.optString("jpeg", "");
        if (jpeg.isEmpty() || jpeg.length() > MAX_ENCODED_BYTES) return null;
        return new Models.VideoPoster(jpeg, Math.max(0, json.optLong("durationMs")));
    }
}
