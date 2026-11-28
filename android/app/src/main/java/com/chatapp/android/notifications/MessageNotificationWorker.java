package com.chatapp.android.notifications;

import com.chatapp.android.GroupAvatarCatalog;
import android.content.Context;
import android.graphics.Bitmap;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.FriendshipKeyManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.storage.ConversationKeyStore;
import com.chatapp.android.storage.FriendshipKeyStore;
import com.chatapp.android.storage.PeerAvatarCache;
import com.chatapp.android.storage.SecureSessionStore;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fetches ciphertext with the saved device session and decrypts it locally for the notification preview. */
public final class MessageNotificationWorker extends Worker {
    private static final long CALLBACK_TIMEOUT_SECONDS = 35;
    private final Context appContext;

    public MessageNotificationWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
        appContext = context.getApplicationContext();
    }

    @NonNull
    @Override
    public Result doWork() {
        SecureSessionStore sessions = new SecureSessionStore(appContext);
        Session session = sessions.readOrNull();
        if (session == null) return Result.success();
        ApiClient api = new ApiClient(appContext, sessions);
        UUID messageId = null;
        try {
            UUID conversationId = UUID.fromString(getInputData().getString("conversationId"));
            messageId = UUID.fromString(getInputData().getString("messageId"));
            UUID senderUserId = UUID.fromString(getInputData().getString("senderUserId"));
            long sequence = Long.parseLong(getInputData().getString("sequenceNumber"));
            String expectedAccountId = session.userId().toString();

            if (NotificationRenderer.wasDisplayed(appContext, messageId)) {
                return acknowledge(api, messageId, expectedAccountId);
            }
            if (!PushTokenRegistrar.notificationsAllowed(appContext)) {
                return recordFailure(api, messageId, expectedAccountId, "NOTIFICATIONS_DISABLED");
            }
            if (sequence < 1 || senderUserId.equals(session.userId())) {
                return recordFailure(api, messageId, expectedAccountId, "MESSAGE_UNAVAILABLE");
            }

            List<Models.WireMessage> messages = await(callback -> api.messagesAfter(conversationId,
                    sequence - 1, expectedAccountId, callback));
            Models.WireMessage target = null;
            for (Models.WireMessage message : messages) {
                if (messageId.equals(message.id)) {
                    target = message;
                    break;
                }
            }
            if (target == null) return retryOrReport(api, messageId, expectedAccountId, "MESSAGE_UNAVAILABLE");
            if (!senderUserId.equals(target.senderUserId) || target.sequenceNumber != sequence) {
                return recordFailure(api, messageId, expectedAccountId, "MESSAGE_UNAVAILABLE");
            }

            // Push can arrive after the app missed its WebSocket invalidation. Persist this
            // conversation's current metadata and encrypted latest preview so Room observers
            // can place it at the top of the chat list while the notification is rendered.
            try {
                List<Models.Conversation> conversations = await(callback -> api.conversations(expectedAccountId, callback));
                if (conversations != null) {
                    for (Models.Conversation conversation : conversations) {
                        if (conversation != null && conversationId.equals(conversation.id)) {
                            new ChatLocalStore(appContext).upsertConversationSnapshot(
                                    session.userId().toString(), conversation, java.time.Instant.now().toString());
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
                // Do not suppress a valid notification when refreshing local chat metadata fails.
            }

            String preview;
            try {
                String plaintext = decrypt(api, target, conversationId, session);
                preview = previewFor(target, plaintext);
            } catch (ApiClient.ApiFailure failure) {
                if (isSessionFailure(failure)) {
                    return deferSessionFailure(messageId, expectedAccountId);
                }
                if (isRetryable(failure)) {
                    String reason = "CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())
                            ? "ENVELOPE_UNAVAILABLE" : failureReason(failure);
                    return retryOrReport(api, messageId, expectedAccountId, reason);
                }
                return recordFailure(api, messageId, expectedAccountId, failureReason(failure));
            } catch (GeneralSecurityException failure) {
                return recordFailure(api, messageId, expectedAccountId, "DECRYPTION_FAILED");
            } catch (IOException failure) {
                return retryOrReport(api, messageId, expectedAccountId, "MESSAGE_UNAVAILABLE");
            } catch (Exception failure) {
                return recordFailure(api, messageId, expectedAccountId, "DECRYPTION_FAILED");
            }

            String type = getInputData().getString("conversationType");
            boolean group = "GROUP".equals(type);
            String title = getInputData().getString("title");
            if (title == null || title.isBlank()) {
                title = group ? "Nhóm chat" : getInputData().getString("senderName");
            }
            if (title == null || title.isBlank()) title = "Tin nhắn mới";
            Bitmap avatar = group
                    ? loadGroupAvatar(getInputData().getString("groupAvatarId"), title)
                    : loadDirectAvatar(api, session, senderUserId,
                            getInputData().getString("senderName"));
            try {
                NotificationRenderer.show(appContext, messageId, conversationId, title, preview, avatar,
                        target.createdAt);
                NotificationRenderer.markDisplayed(appContext, messageId);
            } catch (SecurityException failure) {
                return recordFailure(api, messageId, expectedAccountId, "NOTIFICATIONS_DISABLED");
            } catch (Exception failure) {
                return recordFailure(api, messageId, expectedAccountId, "NOTIFICATION_FAILED");
            }
            return acknowledge(api, messageId, expectedAccountId);
        } catch (ApiClient.ApiFailure failure) {
            if (isSessionFailure(failure)) return deferSessionFailure(messageId, session.userId().toString());
            if (isRetryable(failure)) return retryOrReport(api, messageId, session.userId().toString(), "MESSAGE_UNAVAILABLE");
            return recordFailure(api, messageId, session.userId().toString(), "MESSAGE_UNAVAILABLE");
        } catch (IOException failure) {
            return retryOrReport(api, messageId, session.userId().toString(), "MESSAGE_UNAVAILABLE");
        } catch (Exception failure) {
            return messageId == null ? Result.success()
                    : recordFailure(api, messageId, session.userId().toString(), "MESSAGE_UNAVAILABLE");
        } finally {
            api.close();
        }
    }

    private Result retryOrReport(ApiClient api, UUID messageId, String expectedAccountId, String reason) {
        if (getRunAttemptCount() < 7) return Result.retry();
        return recordFailure(api, messageId, expectedAccountId, reason);
    }

    private Result deferSessionFailure(UUID messageId, String expectedAccountId) {
        if (messageId != null) PushDeliveryFailureStore.record(appContext, messageId, expectedAccountId);
        return Result.success();
    }

    private static boolean isSessionFailure(ApiClient.ApiFailure failure) {
        return "AUTHENTICATION_REQUIRED".equals(failure.code()) || "ACCOUNT_SESSION_CHANGED".equals(failure.code())
                || failure.requiresSignIn();
    }

    private Result recordFailure(ApiClient api, UUID messageId, String expectedAccountId, String reason) {
        try {
            MessageNotificationWorker.<Void>await(
                    callback -> api.failPushDelivery(messageId, reason, expectedAccountId, callback));
            return Result.success();
        } catch (ApiClient.ApiFailure failure) {
            if (isRetryable(failure)) return Result.retry();
            return Result.success();
        } catch (Exception failure) {
            return Result.retry();
        }
    }

    private Result acknowledge(ApiClient api, UUID messageId, String expectedAccountId) {
        try {
            MessageNotificationWorker.<Void>await(
                    callback -> api.acknowledgePushDelivery(messageId, expectedAccountId, callback));
            return Result.success();
        } catch (ApiClient.ApiFailure failure) {
            if ("PUSH_DELIVERY_NOT_FOUND".equals(failure.code())) return Result.success();
            if ("AUTHENTICATION_REQUIRED".equals(failure.code()) || failure.requiresSignIn()) return Result.success();
            return Result.retry();
        } catch (Exception failure) {
            return Result.retry();
        }
    }

    private static String failureReason(ApiClient.ApiFailure failure) {
        String code = failure.code();
        if ("DEVICE_IDENTITY_MISMATCH".equals(code)) return "DEVICE_IDENTITY_MISMATCH";
        if ("CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(code)) return "ENVELOPE_UNAVAILABLE";
        if ("NO_NETWORK".equals(code) || "NETWORK_OR_PROTOCOL_ERROR".equals(code)
                || failure.httpStatus() >= 500 || failure.httpStatus() == 429) return "MESSAGE_UNAVAILABLE";
        if (code.contains("KEY") || code.contains("FRIENDSHIP")) return "KEY_UNAVAILABLE";
        return "DECRYPTION_FAILED";
    }

    private String decrypt(ApiClient api, Models.WireMessage message, UUID conversationId, Session session) throws Exception {
        DeviceIdentityManager identities = new DeviceIdentityManager(appContext);
        DeviceIdentityManager.DeviceIdentity identity = identities.getOrCreate();
        if (!session.deviceId().equals(identity.deviceId())) {
            throw new ApiClient.ApiFailure(0, "DEVICE_IDENTITY_MISMATCH", "Session device does not match.");
        }
        if (message.protocolVersion < 2) {
            return MessageCrypto.decryptText(identities, identity, conversationId,
                    message.senderDeviceId, message.clientMessageId, message.membershipVersion,
                    message.packetKind, message.nonce, message.ciphertext, message.ownEnvelope);
        }

        byte[] key;
        ConversationKeyManager conversationKeys = new ConversationKeyManager(
                api, identities,
                new DeviceTrustStore(appContext), new ConversationKeyStore(appContext));
        if (message.protocolVersion >= MessageCrypto.DIRECT_PROTOCOL_VERSION
                && "DIRECT".equals(getInputData().getString("conversationType"))) {
            UUID senderId = UUID.fromString(getInputData().getString("senderUserId"));
            List<UUID> members = new ArrayList<>();
            members.add(session.userId());
            members.add(senderId);
            Models.Conversation direct = new Models.Conversation(conversationId, "DIRECT",
                    getInputData().getString("title"), null, message.membershipVersion, "ACTIVE",
                    false, false, members, java.util.Map.of(senderId,
                            getInputData().getString("senderName") == null ? "" : getInputData().getString("senderName")),
                    message.sequenceNumber, message);
            FriendshipKeyManager friendships = new FriendshipKeyManager(
                    api, identities,
                    new AccountIdentityManager(appContext), new DeviceTrustStore(appContext),
                    new FriendshipKeyStore(appContext), conversationKeys);
            key = awaitKey(callback -> friendships.ensureDirectConversationKey(direct,
                    session.userId(), identity, new FriendshipKeyManager.Callback() {
                        @Override public void onSuccess(byte[] value) { callback.onSuccess(value); }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                    }));
        } else {
            key = awaitKey(callback -> conversationKeys.keyForVersion(conversationId,
                    message.membershipVersion, identity, new ConversationKeyManager.Callback() {
                        @Override public void onSuccess(byte[] value) { callback.onSuccess(value); }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                    }));
        }
        try {
            return message.protocolVersion >= MessageCrypto.DIRECT_PROTOCOL_VERSION
                    ? MessageCrypto.decryptDirectConversationPayload(key, conversationId,
                            message.senderDeviceId, message.clientMessageId, message.membershipVersion,
                            message.packetKind, message.nonce, message.ciphertext)
                    : MessageCrypto.decryptConversationPayload(key, conversationId,
                            message.senderDeviceId, message.clientMessageId, message.membershipVersion,
                            message.packetKind, message.nonce, message.ciphertext);
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
    }

    private String previewFor(Models.WireMessage message, String plaintext) {
        if (!"ATTACHMENT".equals(message.packetKind)) {
            String value = plaintext == null ? "" : plaintext.replace('\n', ' ').replace('\r', ' ').trim();
            return value.isEmpty() ? "Tin nhắn mới" : value;
        }
        try {
            JSONArray files = new JSONObject(plaintext).getJSONArray("files");
            if (files.length() > 0) {
                JSONObject file = files.getJSONObject(0);
                String mime = file.optString("mimeType", "").toLowerCase(java.util.Locale.ROOT);
                String name = file.optString("name", "").toLowerCase(java.util.Locale.ROOT);
                if (mime.startsWith("image/") || name.matches(".*\\.(png|jpe?g|gif|webp|heic|bmp)$")) {
                    return "Đã gửi một ảnh";
                }
            }
        } catch (Exception ignored) {
            // Malformed attachment metadata is represented by the generic file preview.
        }
        return "Đã gửi một file";
    }

    private Bitmap loadGroupAvatar(String groupAvatarId, String groupTitle) {
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inSampleSize = 2;
        Bitmap bitmap = android.graphics.BitmapFactory.decodeResource(
                appContext.getResources(), GroupAvatarCatalog.drawableFor(groupAvatarId), options);
        return bitmap == null ? NotificationRenderer.initialsAvatar(appContext, groupTitle) : bitmap;
    }

    private Bitmap loadDirectAvatar(ApiClient api, Session session, UUID senderUserId, String senderName) {
        PeerAvatarCache cache = new PeerAvatarCache(appContext);
        PeerAvatarCache.CachedAvatar cached = cache.load(session.userId().toString(), senderUserId.toString());
        AtomicReference<Bitmap> result = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        api.peerAvatar(senderUserId, cached == null ? null : cached.etag, session.userId().toString(),
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(ApiClient.PeerAvatarResponse response) {
                        byte[] bytes = response.notModified && cached != null ? cached.imageBytes : response.imageBytes;
                        if (!response.notModified && bytes != null) {
                            try {
                                cache.store(session.userId().toString(), senderUserId.toString(),
                                        response.etag, bytes, cache.generationFor(
                                                session.userId().toString(), senderUserId.toString()));
                            } catch (IOException ignored) {
                                // The notification can still use the freshly downloaded avatar.
                            }
                        }
                        if (bytes != null) result.set(NotificationRenderer.roundAvatar(appContext, bytes));
                        latch.countDown();
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (cached != null) result.set(NotificationRenderer.roundAvatar(appContext, cached.imageBytes));
                        latch.countDown();
                    }
                });
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        Bitmap bitmap = result.get();
        return bitmap != null ? bitmap : NotificationRenderer.initialsAvatar(appContext, senderName);
    }

    private static boolean isRetryable(ApiClient.ApiFailure failure) {
        return "NO_NETWORK".equals(failure.code()) || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())
                || "CONVERSATION_KEY_ENVELOPE_NOT_FOUND".equals(failure.code())
                || failure.httpStatus() >= 500 || failure.httpStatus() == 429;
    }

    private interface Starter<T> { void start(ApiClient.Callback<T> callback); }

    private static <T> T await(Starter<T> starter) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        starter.start(new ApiClient.Callback<>() {
            @Override public void onSuccess(T result) { value.set(result); latch.countDown(); }
            @Override public void onFailure(ApiClient.ApiFailure result) { failure.set(result); latch.countDown(); }
        });
        if (!latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IOException("Timed out waiting for the message request.");
        }
        if (failure.get() != null) throw failure.get();
        return value.get();
    }

    private interface KeyCallback {
        void onSuccess(byte[] key);
        void onFailure(ApiClient.ApiFailure failure);
    }

    private interface KeyStarter { void start(KeyCallback callback); }

    private byte[] awaitKey(KeyStarter starter) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<byte[]> value = new AtomicReference<>();
        AtomicReference<ApiClient.ApiFailure> failure = new AtomicReference<>();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        Object resultLock = new Object();
        starter.start(new KeyCallback() {
            @Override public void onSuccess(byte[] key) {
                synchronized (resultLock) {
                    if (timedOut.get()) java.util.Arrays.fill(key, (byte) 0);
                    else value.set(key);
                }
                latch.countDown();
            }
            @Override public void onFailure(ApiClient.ApiFailure result) { failure.set(result); latch.countDown(); }
        });
        if (!latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            synchronized (resultLock) {
                timedOut.set(true);
                byte[] lateKey = value.getAndSet(null);
                if (lateKey != null) java.util.Arrays.fill(lateKey, (byte) 0);
            }
            throw new IOException("Timed out waiting for the conversation key.");
        }
        if (failure.get() != null) throw failure.get();
        byte[] key = value.get();
        if (key == null) throw new GeneralSecurityException("Conversation key is unavailable.");
        return key;
    }
}
