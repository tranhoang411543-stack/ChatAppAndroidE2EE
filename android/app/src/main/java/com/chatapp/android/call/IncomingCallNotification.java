package com.chatapp.android.call;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import com.chatapp.android.R;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.notifications.PushTokenRegistrar;
import com.chatapp.android.storage.SecureSessionStore;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

public final class IncomingCallNotification {
    static final String ANSWER = "com.chatapp.android.call.ANSWER";
    static final String DECLINE = "com.chatapp.android.call.DECLINE";
    static final String EXPIRES_AT = "call_expires_at";
    static final String OPEN = "com.chatapp.android.call.OPEN";
    private static final String CHANNEL = "incoming_calls";
    private static final String TAG_PREFIX = "incoming-call:";
    private static final int NOTIFICATION_ID = 1;
    private static final long DISMISSAL_MEMORY_MS = 60_000L;
    private static final Map<UUID, Long> dismissed = new HashMap<>();
    private static final Set<Activity> visibleScreens = Collections.newSetFromMap(new WeakHashMap<>());
    private static Alert pending;
    private static boolean requestedFullScreen;

    record Alert(UUID id, UUID userId, UUID deviceId, String caller, Models.CallMedia media, long expiresAt) {}

    private IncomingCallNotification() {}

    public static synchronized void setForeground(Activity screen, boolean visible) {
        boolean wasVisible = !visibleScreens.isEmpty();
        if (visible) visibleScreens.add(screen);
        else visibleScreens.remove(screen);
        boolean isVisible = !visibleScreens.isEmpty();
        if (pending == null || wasVisible == isVisible) return;
        if (isVisible) cancel(screen, pending.id());
        else post(screen);
    }

    static synchronized void rememberVerified(Context context, Models.DirectCall call) {
        if (call.expiresAtEpochMillis() <= System.currentTimeMillis() || wasDismissed(call.id())) return;
        if (pending != null) {
            // Reposting an existing notification with ONLY_ALERT_ONCE can interrupt its ringing.
            if (pending.id().equals(call.id())) return;
            cancel(context, pending.id());
        }
        pending = new Alert(call.id(), call.calleeUserId(), call.calleeDeviceId(),
                call.callerName(), call.media(), call.expiresAtEpochMillis());
        requestedFullScreen = false;
        if (!visibleScreens.isEmpty()) cancel(context, call.id());
        else post(context);
    }

    static synchronized void dismiss(Context context, UUID id) {
        dismissed.put(id, SystemClock.elapsedRealtime());
        pruneDismissals();
        if (pending != null && pending.id().equals(id)) pending = null;
        cancel(context, id);
    }

    static synchronized boolean wasDismissed(UUID id) {
        pruneDismissals();
        return dismissed.containsKey(id);
    }

    public static synchronized void clear(Context context) {
        pending = null;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        for (var item : manager.getActiveNotifications()) {
            String tag = item.getTag();
            if (tag != null && tag.startsWith(TAG_PREFIX)) manager.cancel(tag, item.getId());
        }
    }

    static UUID callId(Intent intent) {
        Uri data = intent.getData();
        String id = data == null ? null : data.getLastPathSegment();
        if (id == null) return null;
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalidId) {
            return null;
        }
    }

    private static void post(Context context) {
        Alert alert = pending;
        long remaining = alert.expiresAt() - System.currentTimeMillis();
        Session session = new SecureSessionStore(context).readOrNull();
        if (remaining <= 0 || session == null || !alert.userId().equals(session.userId())
                || !alert.deviceId().equals(session.deviceId())) {
            pending = null;
            cancel(context, alert.id());
            return;
        }
        if (!PushTokenRegistrar.notificationsAllowed(context)) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Cuộc gọi đến", NotificationManager.IMPORTANCE_HIGH);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        manager.createNotificationChannel(channel);
        boolean fullScreen = !requestedFullScreen && canShowFullScreen(context);
        manager.notify(TAG_PREFIX + alert.id(), NOTIFICATION_ID, buildNotification(context, alert, remaining, fullScreen));
        if (fullScreen) requestedFullScreen = true;
    }

    public static boolean canShowFullScreen(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                || context.getSystemService(NotificationManager.class).canUseFullScreenIntent();
    }

    static Notification buildNotification(Context context, Alert alert, long remaining, boolean fullScreen) {
        PendingIntent answer = PendingIntent.getActivity(context, 0,
                action(context, IncomingCallNotificationActivity.class, ANSWER, alert), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(context, 0,
                action(context, IncomingCallNotificationActivity.class, OPEN, alert), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent decline = PendingIntent.getBroadcast(context, 0,
                action(context, DeclineCallReceiver.class, DECLINE, alert), PendingIntent.FLAG_IMMUTABLE);
        String caller = alert.caller().isBlank() ? "Người gọi" : alert.caller();
        boolean video = alert.media() == Models.CallMedia.VIDEO;
        int callIcon = video ? R.drawable.ic_call_video : R.drawable.ic_call_voice;
        // A regular call notification can be posted from the push worker without a foreground service.
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(callIcon)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentTitle(caller)
                .setContentText(video ? "Cuộc gọi video đến" : "Cuộc gọi thoại đến")
                .addAction(new Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_call_end),
                        "Từ chối", decline).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(context, callIcon), "Nghe", answer).build())
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(remaining);
        if (fullScreen) builder.setFullScreenIntent(open, true);
        Notification notification = builder.build();
        notification.flags |= Notification.FLAG_INSISTENT;
        return notification;
    }

    private static Intent action(Context context, Class<?> component, String action, Alert alert) {
        return new Intent(context, component).setAction(action)
                .setData(new Uri.Builder().scheme("chatapp-call").authority("incoming").appendPath(alert.id().toString()).build())
                .putExtra(EXPIRES_AT, alert.expiresAt());
    }

    private static void cancel(Context context, UUID id) {
        context.getSystemService(NotificationManager.class).cancel(TAG_PREFIX + id, NOTIFICATION_ID);
    }

    private static void pruneDismissals() {
        long oldest = SystemClock.elapsedRealtime() - DISMISSAL_MEMORY_MS;
        dismissed.values().removeIf(time -> time < oldest);
    }
}
