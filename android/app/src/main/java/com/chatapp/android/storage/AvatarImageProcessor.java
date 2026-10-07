package com.chatapp.android.storage;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Converts a gallery image to a small JPEG, stripping original metadata before upload. */
public final class AvatarImageProcessor {
    private static final int MAX_INPUT_DIMENSION = 32_768;
    private static final long MAX_INPUT_PIXELS = 100_000_000L;
    private static final int TARGET_SIDE = 640;
    private static final int MAX_OUTPUT_BYTES = 512 * 1024;

    private AvatarImageProcessor() {
    }

    public static Bitmap decodeForCrop(ContentResolver resolver, Uri source) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) {
                throw new IOException("Không thể đọc ảnh đã chọn.");
            }
            BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth < 1 || bounds.outHeight < 1
                || bounds.outWidth > MAX_INPUT_DIMENSION || bounds.outHeight > MAX_INPUT_DIMENSION
                || (long) bounds.outWidth * bounds.outHeight > MAX_INPUT_PIXELS) {
            throw new IOException("Ảnh đã chọn có kích thước không được hỗ trợ.");
        }

        int orientation = readOrientation(resolver, source);
        BitmapFactory.Options decode = new BitmapFactory.Options();
        decode.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
        decode.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) {
                throw new IOException("Không thể đọc ảnh đã chọn.");
            }
            decoded = BitmapFactory.decodeStream(input, null, decode);
        }
        if (decoded == null) {
            throw new IOException("Tệp đã chọn không phải ảnh hợp lệ.");
        }
        return applyOrientation(decoded, orientation);
    }

    public static byte[] prepare(ContentResolver resolver, Uri source) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) {
                throw new IOException("Không thể đọc ảnh đã chọn.");
            }
            BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth < 1 || bounds.outHeight < 1
                || bounds.outWidth > MAX_INPUT_DIMENSION || bounds.outHeight > MAX_INPUT_DIMENSION
                || (long) bounds.outWidth * bounds.outHeight > MAX_INPUT_PIXELS) {
            throw new IOException("Ảnh đã chọn có kích thước không được hỗ trợ.");
        }

        BitmapFactory.Options decode = new BitmapFactory.Options();
        decode.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
        decode.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) {
                throw new IOException("Không thể đọc ảnh đã chọn.");
            }
            decoded = BitmapFactory.decodeStream(input, null, decode);
        }
        if (decoded == null) {
            throw new IOException("Tệp đã chọn không phải ảnh hợp lệ.");
        }

        Bitmap scaled = scaleDown(decoded);
        try {
            return encodeJpeg(scaled);
        } finally {
            if (scaled != decoded) {
                scaled.recycle();
            }
            decoded.recycle();
        }
    }

    public static byte[] prepare(Bitmap croppedBitmap) throws IOException {
        if (croppedBitmap == null || croppedBitmap.isRecycled()) {
            throw new IOException("Không có ảnh đã cắt để tải lên.");
        }
        Bitmap scaled = scaleDown(croppedBitmap);
        try {
            return encodeJpeg(scaled);
        } finally {
            if (scaled != croppedBitmap) {
                scaled.recycle();
            }
        }
    }

    private static byte[] encodeJpeg(Bitmap bitmap) throws IOException {
        for (int quality : new int[] {86, 74, 62, 50}) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                throw new IOException("Không thể chuẩn bị ảnh đại diện.");
            }
            byte[] jpeg = output.toByteArray();
            if (jpeg.length <= MAX_OUTPUT_BYTES) {
                return jpeg;
            }
        }
        throw new IOException("Ảnh quá chi tiết. Hãy chọn ảnh khác hoặc ảnh nhỏ hơn.");
    }

    private static int readOrientation(ContentResolver resolver, Uri source) {
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) return ExifInterface.ORIENTATION_NORMAL;
            return new ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException ignored) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap applyOrientation(Bitmap source, int orientation) {
        Matrix transform = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f);
            case ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f);
            case ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f);
            case ExifInterface.ORIENTATION_TRANSPOSE -> {
                transform.setRotate(90f);
                transform.postScale(-1f, 1f);
            }
            case ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f);
            case ExifInterface.ORIENTATION_TRANSVERSE -> {
                transform.setRotate(270f);
                transform.postScale(-1f, 1f);
            }
            case ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f);
            default -> {
                return source;
            }
        }
        Bitmap oriented = Bitmap.createBitmap(source, 0, 0,
                source.getWidth(), source.getHeight(), transform, true);
        if (oriented != source) {
            source.recycle();
        }
        return oriented;
    }

    private static int sampleSize(int width, int height) {
        int sample = 1;
        while (width / sample > TARGET_SIDE * 2 || height / sample > TARGET_SIDE * 2) {
            sample *= 2;
        }
        return sample;
    }

    private static Bitmap scaleDown(Bitmap source) {
        int longestSide = Math.max(source.getWidth(), source.getHeight());
        if (longestSide <= TARGET_SIDE) {
            return source;
        }
        float ratio = TARGET_SIDE / (float) longestSide;
        int width = Math.max(1, Math.round(source.getWidth() * ratio));
        int height = Math.max(1, Math.round(source.getHeight() * ratio));
        return Bitmap.createScaledBitmap(source, width, height, true);
    }
}
