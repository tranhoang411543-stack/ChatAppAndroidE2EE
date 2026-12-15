package com.chatapp.android.storage;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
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

/** Encrypts both the file and its authenticated description before uploading. */
public final class AttachmentTransfer implements AutoCloseable {
    private final Context appContext;
    private final ApiClient api;
    private final ConversationKeyManager conversationKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    public AttachmentTransfer(Context context, ApiClient api, ConversationKeyManager conversationKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.conversationKeys = conversationKeys;
    }

    public interface Callback {
        void onProgress(String status);
        void onSuccess();
        void onFailure(String userMessage);
        default void onFailure(ApiClient.ApiFailure failure) { onFailure(failure.getMessage()); }
    }

    public void uploadAndSend(Uri source, Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        callback.onProgress("Đang chuẩn bị gửi tệp…");
        conversationKeys.prepareSend(conversation, userId, identity, true, new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.PreparedSend send) {
                cryptoIo.execute(() -> prepare(source, conversation.id, userId.toString(), identity.deviceId(), send, callback));
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    private void prepare(Uri source, UUID conversationId, String accountId, UUID deviceId,
            ConversationKeyManager.PreparedSend send, Callback callback) {
        AttachmentCrypto.PreparedAttachment file = null;
        try (ConversationKeyManager.WriteKey key = send.key()) {
            file = AttachmentCrypto.encrypt(appContext, source, conversationId, key.keyId(),
                    deviceId, send.attachmentId(), send.nonces(), key.bytes());
            JSONObject metadata = new JSONObject().put("attachmentId", file.attachmentId().toString())
                    .put("name", file.displayName()).put("mimeType", file.mimeType()).put("originalSize", file.originalSize())
                    .put("chunkCount", file.chunkCount()).put("ciphertextSha256", file.ciphertextSha256());
            String payload = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(metadata)).toString();
            MessageCrypto.EncryptedPacket packet = MessageCrypto.encrypt(conversationId, key.keyId(),
                    deviceId, send.messageId(), send.attachmentId(), payload, send.nonces().get(0), key.bytes());
            Upload upload = new Upload(conversationId, accountId, send.reservationId(), file, packet, callback);
            main.post(upload::start);
        } catch (Exception failure) {
            if (file != null) file.discardCiphertext();
            main.post(() -> callback.onFailure("Không thể mã hóa tệp."));
        }
    }

    private final class Upload {
        private final UUID conversationId;
        private final String accountId;
        private final UUID reservationId;
        private final AttachmentCrypto.PreparedAttachment file;
        private final MessageCrypto.EncryptedPacket packet;
        private final Callback callback;

        Upload(UUID conversationId, String accountId, UUID reservationId, AttachmentCrypto.PreparedAttachment file,
                MessageCrypto.EncryptedPacket packet, Callback callback) {
            this.conversationId = conversationId;
            this.accountId = accountId;
            this.reservationId = reservationId;
            this.file = file;
            this.packet = packet;
            this.callback = callback;
        }

        void start() {
            api.initiateAttachment(conversationId, file.attachmentId(), packet.keyId(),
                    packet.clientMessageId(), reservationId, file.ciphertextSize(), file.chunkCount(),
                    file.ciphertextSha256(), accountId, step(() -> uploadChunk(0)));
        }

        void uploadChunk(int index) {
            if (index == file.chunkCount()) {
                api.finalizeAttachment(file.attachmentId(), accountId, step(() ->
                        api.sendOutboxMessage(accountId, conversationId, packet, List.of(file.attachmentId()),
                                new ApiClient.Callback<>() {
                                    @Override public void onSuccess(Models.WireMessage ignored) {
                                        file.discardCiphertext();
                                        callback.onSuccess();
                                    }
                                    @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
                                })));
                return;
            }
            callback.onProgress("Đang gửi tệp " + (index + 1) + "/" + file.chunkCount() + "…");
            cryptoIo.execute(() -> {
                try {
                    byte[] ciphertext = file.readChunk(index);
                    String hash = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(ciphertext));
                    main.post(() -> api.uploadAttachmentChunk(file.attachmentId(), index, hash, ciphertext,
                            accountId, step(() -> uploadChunk(index + 1))));
                } catch (Exception failure) {
                    file.discardCiphertext();
                    main.post(() -> callback.onFailure("Không thể đọc tệp đã mã hóa."));
                }
            });
        }

        ApiClient.Callback<Void> step(Runnable next) {
            return new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) { next.run(); }
                @Override public void onFailure(ApiClient.ApiFailure failure) { fail(failure); }
            };
        }

        void fail(ApiClient.ApiFailure failure) {
            file.discardCiphertext();
            callback.onFailure(failure);
        }
    }

    @Override public void close() { cryptoIo.shutdown(); }
}
