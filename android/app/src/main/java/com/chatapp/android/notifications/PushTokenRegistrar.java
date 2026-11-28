package com.chatapp.android.notifications;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.core.app.NotificationManagerCompat;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.SecureSessionStore;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

/** Registers the current FCM token only for an authenticated device that can show notifications. */
public final class PushTokenRegistrar {
    private PushTokenRegistrar() {}

    public static boolean notificationsAllowed(Context context) {
        Context app = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return NotificationManagerCompat.from(app).areNotificationsEnabled();
    }

    public static boolean firebaseAvailable(Context context) {
        return !FirebaseApp.getApps(context.getApplicationContext()).isEmpty();
    }

    public static void registerCurrentToken(Context context) {
        Context app = context.getApplicationContext();
        if (!notificationsAllowed(app) || !firebaseAvailable(app)) return;
        try {
            FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> registerToken(app, token));
        } catch (IllegalStateException ignored) {
            // Firebase setup is optional for local builds until google-services.json is installed.
        }
    }

    public static void registerToken(Context context, String token) {
        Context app = context.getApplicationContext();
        if (token == null || token.isBlank() || !notificationsAllowed(app)) return;
        SecureSessionStore sessions = new SecureSessionStore(app);
        Session session = sessions.readOrNull();
        if (session == null) return;
        ApiClient api = new ApiClient(app, sessions);
        api.registerPushToken(token, session.userId().toString(), new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                api.close();
                MessageNotificationWorkScheduler.enqueueRecovery(app);
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { api.close(); }
        });
    }
}
