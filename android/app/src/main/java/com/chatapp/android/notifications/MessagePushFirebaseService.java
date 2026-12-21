package com.chatapp.android.notifications;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Data;
import com.chatapp.android.call.IncomingCallWorker;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Map;
import java.util.UUID;

/** Receives data-only FCM events and hands durable message loading/decryption to WorkManager. */
public final class MessagePushFirebaseService extends FirebaseMessagingService {
    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        Map<String, String> data = message.getData();
        if (IncomingCallWorker.receivePush(getApplicationContext(), data)) return;
        if (!"chat.message".equals(data.get("event"))) return;
        String messageId = data.get("messageId");
        String conversationId = data.get("conversationId");
        try {
            UUID.fromString(messageId);
            UUID.fromString(conversationId);
        } catch (RuntimeException invalidIds) {
            return;
        }
        Context app = getApplicationContext();
        Data.Builder input = new Data.Builder();
        for (String key : new String[] {"messageId", "conversationId", "sequenceNumber", "conversationType",
                "title", "groupAvatarId", "senderUserId", "senderName", "packetKind"}) {
            String value = data.get(key);
            if (value != null) input.putString(key, value);
        }
        MessageNotificationWorkScheduler.enqueueMessage(app, conversationId, input.build());
    }

    @Override
    public void onDeletedMessages() {
        MessageNotificationWorkScheduler.enqueueRecovery(getApplicationContext());
    }

    @Override
    public void onNewToken(@NonNull String token) {
        PushTokenRegistrar.registerToken(this, token);
    }
}
