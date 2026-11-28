package com.chatapp.android.storage;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.FriendshipKeyManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/** End-to-end local attachment pipeline: encrypt privately, upload ciphertext, then send encrypted metadata. */
public final class AttachmentTransfer implements AutoCloseable {
    private final Context appContext;
    private final ApiClient api;
    private final DeviceIdentityManager identities;
    private final ConversationKeyManager conversationKeys;
    private final FriendshipKeyManager friendshipKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    public AttachmentTransfer(Context context, ApiClient api, DeviceIdentityManager identities,
            ConversationKeyManager conversationKeys, FriendshipKeyManager friendshipKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.identities = identities;
        this.conversationKeys = conversationKeys;
        this.friendshipKeys = friendshipKeys;
    }

    public interface Callback {
        void onProgress(String status);

        void onSuccess();

        void onFailure(String userMessage);
    }

    public void uploadAndSend(
            Uri source,
            Models.Conversation conversation,
            UUID ownUserId,
            DeviceIdentityManager.DeviceIdentity identity,
            Callback callback) {
        callback.onProgress("Đang mở khóa mã hóa của cuộc trò chuyện…");
        FriendshipKeyManager.Callback directCallback = new FriendshipKeyManager.Callback() {
            @Override public void onSuccess(byte[] conversationKey) {
                cryptoIo.execute(() -> prepare(source, conversation, identity, conversationKey, callback));
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure.getMessage());
            }
        };
        if ("DIRECT".equals(conversation.type)) {
            friendshipKeys.ensureDirectConversationKey(conversation, ownUserId, identity, directCallback);
        } else {
            conversationKeys.ensureCurrent(conversation, ownUserId, identity, new ConversationKeyManager.Callback() {
                @Override public void onSuccess(byte[] conversationKey) {
                    cryptoIo.execute(() -> prepare(source, conversation, identity, conversationKey, callback));
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    callback.onFailure(failure.getMessage());
                }
            });
        }
    }

    private void prepare(
            Uri source,
            Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity,
            byte[] conversationKey,
            Callback callback) {
        try {
            AttachmentCrypto.PreparedAttachment prepared = AttachmentCrypto.encrypt(
                    appContext,
                    source,
                    conversation.id,
                    conversation.membershipVersion,
                    conversationKey);
            main.post(() -> {
                callback.onProgress("Đang tạo vùng chứa ciphertext…");
                initiateThenUpload(prepared, conversation, identity, conversationKey, callback);
            });
        } catch (Exception exception) {
            java.util.Arrays.fill(conversationKey, (byte) 0);
            main.post(() -> callback.onFailure("Không thể mã hoá tệp: " + safeMessage(exception)));
        }
    }

    private void initiateThenUpload(
            AttachmentCrypto.PreparedAttachment prepared,
            Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity,
            byte[] conversationKey,
            Callback callback) {
        api.initiateAttachment(
                conversation.id,
                prepared.attachmentId(),
                conversation.membershipVersion,
                prepared.ciphertextSize(),
                prepared.chunkCount(),
                prepared.ciphertextSha256(),
                "DIRECT".equals(conversation.type)
                        ? MessageCrypto.DIRECT_PROTOCOL_VERSION : MessageCrypto.PROTOCOL_VERSION,
                prepared.envelopes(),
                new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Void ignored) {
                        uploadChunk(prepared, conversation, identity, conversationKey, 0, callback);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        prepared.discardCiphertext();
                        java.util.Arrays.fill(conversationKey, (byte) 0);
                        callback.onFailure(failure.getMessage());
                    }
                });
    }

    private void uploadChunk(
            AttachmentCrypto.PreparedAttachment prepared,
            Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity,
            byte[] conversationKey,
            int index,
            Callback callback) {
        if (index >= prepared.chunkCount()) {
            finalizeThenSend(prepared, conversation, identity, conversationKey, callback);
            return;
        }
        callback.onProgress("Đang tải ciphertext " + (index + 1) + "/" + prepared.chunkCount() + "…");
        cryptoIo.execute(() -> {
            try {
                byte[] ciphertext = prepared.readChunk(index);
                String hash = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(ciphertext));
                main.post(() -> api.uploadAttachmentChunk(
                        prepared.attachmentId(), index, hash, ciphertext, new ApiClient.Callback<>() {
                            @Override
                            public void onSuccess(Void ignored) {
                                uploadChunk(prepared, conversation, identity, conversationKey, index + 1, callback);
                            }

                            @Override
                            public void onFailure(ApiClient.ApiFailure failure) {
                                prepared.discardCiphertext();
                                java.util.Arrays.fill(conversationKey, (byte) 0);
                                callback.onFailure(failure.getMessage());
                            }
                        }));
            } catch (Exception exception) {
                prepared.discardCiphertext();
                java.util.Arrays.fill(conversationKey, (byte) 0);
                main.post(() -> callback.onFailure("Không thể đọc ciphertext tạm: " + safeMessage(exception)));
            }
        });
    }

    private void finalizeThenSend(
            AttachmentCrypto.PreparedAttachment prepared,
            Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity,
            byte[] conversationKey,
            Callback callback) {
        callback.onProgress("Đang kiểm chứng ciphertext trên backend…");
        api.finalizeAttachment(prepared.attachmentId(), new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                cryptoIo.execute(() -> sendEncryptedMetadata(prepared, conversation, identity, conversationKey, callback));
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                prepared.discardCiphertext();
                java.util.Arrays.fill(conversationKey, (byte) 0);
                callback.onFailure(failure.getMessage());
            }
        });
    }

    private void sendEncryptedMetadata(
            AttachmentCrypto.PreparedAttachment prepared,
            Models.Conversation conversation,
            DeviceIdentityManager.DeviceIdentity identity,
            byte[] conversationKey,
            Callback callback) {
        try {
            JSONObject file = new JSONObject()
                    .put("attachmentId", prepared.attachmentId().toString())
                    .put("name", prepared.displayName())
                    .put("mimeType", prepared.mimeType())
                    .put("originalSize", prepared.originalSize());
            JSONObject payload = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(file));
            MessageCrypto.EncryptedPacket packet = "DIRECT".equals(conversation.type)
                    ? MessageCrypto.encryptDirectConversationPayload(
                            identity.deviceId(), conversation.id, conversation.membershipVersion,
                            "ATTACHMENT", payload.toString(), conversationKey)
                    : MessageCrypto.encryptConversationPayload(
                            identity.deviceId(), conversation.id, conversation.membershipVersion,
                            "ATTACHMENT", payload.toString(), conversationKey);
            java.util.Arrays.fill(conversationKey, (byte) 0);
            main.post(() -> {
                callback.onProgress("Đang gửi thông điệp tệp đã mã hoá…");
                api.sendMessage(conversation.id, packet, List.of(prepared.attachmentId()), new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Models.WireMessage ignored) {
                        prepared.discardCiphertext();
                        callback.onSuccess();
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        prepared.discardCiphertext();
                        callback.onFailure(failure.getMessage());
                    }
                });
            });
        } catch (Exception exception) {
            prepared.discardCiphertext();
            java.util.Arrays.fill(conversationKey, (byte) 0);
            main.post(() -> callback.onFailure("Không thể tạo thông điệp tệp: " + safeMessage(exception)));
        }
    }

    private static String safeMessage(Exception exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank()
                ? "lỗi không xác định" : exception.getMessage();
    }

    @Override
    public void close() {
        cryptoIo.shutdownNow();
    }
}
