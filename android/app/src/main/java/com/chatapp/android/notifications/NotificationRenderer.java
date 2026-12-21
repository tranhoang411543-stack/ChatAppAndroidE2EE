package com.chatapp.android.notifications;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Bundle;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.content.SharedPreferences;
import android.widget.RemoteViews;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import com.chatapp.android.MainActivity;
import com.chatapp.android.R;
import java.util.UUID;

/** Renders a two-line message preview on the left and a circular conversation avatar on the right. */
public final class NotificationRenderer {
    private static final String CHANNEL_ID = "chat_messages";
    private static final String CHANNEL_NAME = "Tin nhắn mới";
    private static final int AVATAR_SIZE_DP = 48;
    private static final String MESSAGE_SEQUENCE = "chat_message_sequence";

    private NotificationRenderer() {}

    static void show(Context context, UUID messageId, UUID conversationId,
            String title, String body, Bitmap avatar, String createdAt, long sequence) {
        Context app = context.getApplicationContext();
        ensureChannel(app);
        RemoteViews content = new RemoteViews(app.getPackageName(), R.layout.notification_message);
        content.setTextViewText(R.id.notification_title, title);
        content.setTextViewText(R.id.notification_body, body);
        content.setImageViewBitmap(R.id.notification_avatar, avatar);
        content.setContentDescription(R.id.notification_avatar, "Ảnh đại diện " + title);

        Intent open = new Intent(app, MainActivity.class)
                .setAction("com.chatapp.android.OPEN_CONVERSATION")
                .putExtra(MainActivity.EXTRA_NOTIFICATION_CONVERSATION_ID, conversationId.toString())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int requestCode = messageId.hashCode() & 0x7fffffff;
        PendingIntent pendingIntent = PendingIntent.getActivity(app, requestCode, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Bundle extras = new Bundle();
        extras.putLong(MESSAGE_SEQUENCE, sequence);
        NotificationCompat.Builder notification = new NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_chat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(content)
                .setCustomBigContentView(content)
                .setContentIntent(pendingIntent)
                .addExtras(extras)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setWhen(notificationTimeMillis(createdAt))
                .setShowWhen(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true);
        NotificationManagerCompat.from(app).notify("message-" + conversationId,
                requestCode, notification.build());
    }

    public static synchronized void cancelConversation(Context context, UUID conversationId, long throughSequence) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        String tag = "message-" + conversationId;
        for (android.service.notification.StatusBarNotification active : manager.getActiveNotifications()) {
            if (tag.equals(active.getTag())
                    && active.getNotification().extras.getLong(MESSAGE_SEQUENCE, 0) <= throughSequence) {
                manager.cancel(tag, active.getId());
            }
        }
    }

    static synchronized boolean wasDisplayed(Context context, UUID messageId) {
        return notificationHistory(context).contains(messageId.toString());
    }

    static synchronized void markDisplayed(Context context, UUID messageId) {
        SharedPreferences preferences = notificationHistory(context);
        preferences.edit().putLong(messageId.toString(), System.currentTimeMillis()).commit();
        java.util.Map<String, ?> values = preferences.getAll();
        if (values.size() <= 500) return;
        java.util.List<java.util.Map.Entry<String, ?>> shown = new java.util.ArrayList<>(values.entrySet());
        shown.sort(java.util.Comparator.comparingLong(entry -> (Long) entry.getValue()));
        SharedPreferences.Editor editor = preferences.edit();
        for (int index = 0; index < shown.size() - 500; index++) {
            editor.remove(shown.get(index).getKey());
        }
        editor.apply();
    }

    private static SharedPreferences notificationHistory(Context context) {
        return context.getApplicationContext().getSharedPreferences(
                "shown_push_notifications", Context.MODE_PRIVATE);
    }

    private static long notificationTimeMillis(String createdAt) {
        try {
            return java.time.Instant.parse(createdAt).toEpochMilli();
        } catch (RuntimeException invalidTimestamp) {
            return System.currentTimeMillis();
        }
    }

    static Bitmap initialsAvatar(Context context, String name) {
        int size = Math.max(1, Math.round(AVATAR_SIZE_DP * context.getResources().getDisplayMetrics().density));
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        int[] palette = {0xff176b47, 0xff3867a8, 0xff8a4f9e, 0xffb15b35, 0xff477c83};
        int background = palette[Math.floorMod(name == null ? 0 : name.hashCode(), palette.length)];
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(background);
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(size * 0.36f);
        paint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        canvas.drawText(initials(name), size / 2f, size / 2f - (paint.ascent() + paint.descent()) / 2f, paint);
        return bitmap;
    }

    static Bitmap roundAvatar(Context context, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = Math.max(1, Math.max(bounds.outWidth, bounds.outHeight) / 256);
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap source = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (source == null) return null;
        int size = Math.max(1, Math.round(AVATAR_SIZE_DP * context.getResources().getDisplayMetrics().density));
        Bitmap output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Path circle = new Path();
        circle.addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW);
        canvas.clipPath(circle);
        int crop = Math.min(source.getWidth(), source.getHeight());
        int left = (source.getWidth() - crop) / 2;
        int top = (source.getHeight() - crop) / 2;
        canvas.drawBitmap(source, new Rect(left, top, left + crop, top + crop),
                new RectF(0, 0, size, size), paint);
        source.recycle();
        return output;
    }

    private static String initials(String value) {
        if (value == null || value.isBlank()) return "?";
        String[] words = value.trim().split("\\s+");
        if (words.length == 1) {
            String one = words[0];
            return one.substring(0, Math.min(2, one.length())).toUpperCase(java.util.Locale.ROOT);
        }
        return (words[0].substring(0, 1) + words[words.length - 1].substring(0, 1))
                .toUpperCase(java.util.Locale.ROOT);
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Thông báo tin nhắn mới từ các cuộc trò chuyện của bạn");
        manager.createNotificationChannel(channel);
    }
}
