package com.chatapp.android.storage;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.OsConstants;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.MessageContext;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import org.json.JSONArray;
import org.json.JSONObject;

/** Prepares encrypted chunks on disk and uploads each part independently. */
public final class AttachmentTransfer implements AutoCloseable {
    private static final int NONCE_BATCH_SIZE = 32;
    private static final int PAYLOAD_BUDGET_WITH_POSTER = 240 * 1024;

    private final Context appContext;
    private final ApiClient api;
    private final ConversationKeyManager conversationKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<UUID, Upload> uploads = new HashMap<>();

    public AttachmentTransfer(Context context, ApiClient api, ConversationKeyManager conversationKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.conversationKeys = conversationKeys;
        cryptoIo.execute(() -> AttachmentCrypto.discardInterruptedUploads(appContext));
    }

    public record UploadIds(UUID messageId, UUID attachmentId) {
        public UploadIds() { this(UUID.randomUUID(), UUID.randomUUID()); }
    }

    public interface Callback {
        void onProgress(String status);
        default void onBytesSent(long acknowledged, long total) { }
        void onSuccess(Models.WireMessage message);
        void onFailure(String userMessage);
        default void onFailure(ApiClient.ApiFailure failure) { onFailure(failure.getMessage()); }
        default void onCancelled() { }
    }

    public void uploadAndSend(Uri source, Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, MessageContext context, UploadIds ids, Callback callback) {
        start(new Source(source, null, null, null), conversation, userId, identity, context, ids, callback);
    }

    public void forward(ForwardAttachmentSource input, Models.AttachmentReference attachment, Models.Conversation destination,
            UUID userId, DeviceIdentityManager.DeviceIdentity identity, UploadIds ids, Callback callback) {
        start(new Source(null, attachment.name(), attachment.mimeType(), input),
                destination, userId, identity, new MessageContext(null, true), ids, callback);
    }

    private void start(Source source, Models.Conversation conversation, UUID userId,
            DeviceIdentityManager.DeviceIdentity identity, MessageContext context, UploadIds ids, Callback callback) {
        Upload upload = new Upload(source, conversation.id, userId.toString(), identity.deviceId(), context, ids, callback);
        uploads.put(ids.messageId(), upload);
        callback.onProgress("Đang chuẩn bị gửi tệp…");
        conversationKeys.prepareAttachmentUpload(conversation, userId, identity, ids.messageId(), ids.attachmentId(),
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(ConversationKeyManager.PreparedSend send) {
                        if (upload.cancelled) {
                            send.key().close();
                            source.discard();
                            return;
                        }
                        try {
                            cryptoIo.execute(() -> upload.run(send));
                        } catch (RejectedExecutionException closed) {
                            send.key().close();
                            source.discard();
                            upload.failed(closed);
                        }
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        source.discard();
                        upload.failed(failure);
                    }
                });
    }

    public void cancelAll() {
        for (Upload upload : List.copyOf(uploads.values())) upload.cancel();
    }

    private record Source(Uri uri, String name, String mimeType, ForwardAttachmentSource forwarding) {
        void discard() {
            if (forwarding != null) forwarding.close();
        }
    }

    private final class Upload {
        private final Source source;
        private final UUID conversationId;
        private final String accountId;
        private final UUID deviceId;
        private final MessageContext context;
        private final UploadIds ids;
        private final Callback callback;
        private volatile boolean cancelled;
        private Thread worker;

        Upload(Source source, UUID conversationId, String accountId, UUID deviceId,
                MessageContext context, UploadIds ids, Callback callback) {
            this.source = source;
            this.conversationId = conversationId;
            this.accountId = accountId;
            this.deviceId = deviceId;
            this.context = context;
            this.ids = ids;
            this.callback = callback;
        }

        void run(ConversationKeyManager.PreparedSend send) {
            synchronized (this) { worker = Thread.currentThread(); }
            AttachmentCrypto.PreparedAttachment prepared = null;
            boolean initiated = false;
            boolean delivered = false;
            try (ConversationKeyManager.WriteKey key = send.key()) {
                checkInterrupted();
                AttachmentCrypto.ChunkNonces nonces = new AttachmentCrypto.ChunkNonces() {
                    private List<String> batch = List.of();

                    @Override public String get(int index) throws IOException {
                        if (index % NONCE_BATCH_SIZE == 0) {
                            batch = MessageCrypto.newNonces(NONCE_BATCH_SIZE);
                            try {
                                Upload.this.<Void>await(reply -> api.appendAttachmentNonces(conversationId, key.keyId(),
                                        ids.messageId(), ids.attachmentId(), send.reservationId(), index, batch, accountId, reply));
                            } catch (ApiClient.ApiFailure failure) {
                                throw new IOException(failure);
                            }
                        }
                        return batch.get(index % NONCE_BATCH_SIZE);
                    }
                };
                AttachmentCrypto.PreparedAttachment file;
                Models.VideoPoster forwardedPoster = null;
                if (source.forwarding() != null) {
                    try (ForwardAttachmentSource input = source.forwarding()) {
                        forwardedPoster = input.poster();
                        file = AttachmentCrypto.encryptChunked(appContext, input, source.name(), source.mimeType(),
                                conversationId, key.keyId(), deviceId, ids.attachmentId(), nonces, key.bytes());
                    }
                } else {
                    file = AttachmentCrypto.encryptChunked(appContext, source.uri(), source.name(), source.mimeType(),
                            conversationId, key.keyId(), deviceId, ids.attachmentId(), nonces, key.bytes());
                }
                prepared = file;
                JSONObject metadata = new JSONObject().put("attachmentId", file.attachmentId().toString())
                        .put("name", file.displayName()).put("mimeType", file.mimeType()).put("originalSize", file.originalSize())
                        .put("chunkCount", file.chunkCount()).put("ciphertextSha256", file.ciphertextSha256());
                boolean video = file.mimeType().startsWith("video/");
                List<String> chunkHashes = video && file.chunkCount() <= AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES
                        ? new ArrayList<>(file.chunkCount()) : null;
                Models.VideoPoster poster = forwardedPoster;
                if (video && source.uri() != null) poster = VideoPosters.extract(appContext, source.uri());

                initiated = true;
                this.<Void>await(reply -> api.initiateAttachment(conversationId, file.attachmentId(), key.keyId(),
                        ids.messageId(), send.reservationId(), file.ciphertextSize(), file.chunkCount(),
                        file.ciphertextSha256(), accountId, reply));
                main.post(() -> {
                    if (!cancelled) callback.onProgress("Đang gửi tệp…");
                });
                long acknowledged = 0;
                for (int index = 0; index < file.chunkCount(); index++) {
                    checkInterrupted();
                    int chunkIndex = index;
                    byte[] ciphertext = file.readChunk(chunkIndex);
                    String hash = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(ciphertext));
                    this.<Void>await(reply -> api.uploadAttachmentChunk(file.attachmentId(), chunkIndex, hash,
                            ciphertext, accountId, reply));
                    if (chunkHashes != null) chunkHashes.add(hash);
                    acknowledged += ciphertext.length;
                    long uploaded = acknowledged;
                    main.post(() -> {
                        if (!cancelled) callback.onBytesSent(uploaded, file.ciphertextSize());
                    });
                }
                if (chunkHashes != null) metadata.put("chunkSha256", new JSONArray(chunkHashes));
                if (poster != null) metadata.put("videoPoster", VideoPosters.toJson(poster));
                JSONObject description = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(metadata));
                String payload = description.toString();
                if (poster != null && payload.getBytes(StandardCharsets.UTF_8).length > PAYLOAD_BUDGET_WITH_POSTER) {
                    metadata.remove("videoPoster");
                    payload = description.toString();
                }
                MessageCrypto.EncryptedPacket packet = MessageCrypto.encrypt(conversationId, key.keyId(), deviceId,
                        ids.messageId(), ids.attachmentId(), payload, send.nonces().get(0), key.bytes(),
                        context == null ? null : send.nonces().get(1), context == null ? null : context.encode());
                this.<Void>await(reply -> api.finalizeAttachment(file.attachmentId(), accountId, reply));
                Models.WireMessage message = this.<Models.WireMessage>await(reply ->
                        api.sendOutboxMessage(accountId, conversationId, packet, List.of(file.attachmentId()), reply));
                delivered = true;
                main.post(() -> {
                    uploads.remove(ids.messageId(), this);
                    callback.onSuccess(message);
                });
                if (video) cacheSentVideo(file, message, poster, chunkHashes);
            } catch (Exception failure) {
                main.post(() -> failed(failure));
            } finally {
                if (prepared != null) prepared.discardCiphertext();
                source.discard();
                if (initiated && !delivered) {
                    try {
                        api.abortAttachment(ids.attachmentId(), accountId, new ApiClient.Callback<>() {
                            @Override public void onSuccess(Void ignored) { }
                            @Override public void onFailure(ApiClient.ApiFailure ignored) { }
                        });
                    } catch (RejectedExecutionException closed) {
                        // The persisted receipt triggers cleanup when the chat opens again.
                    }
                }
                synchronized (this) { worker = null; }
            }
        }

        private void cacheSentVideo(AttachmentCrypto.PreparedAttachment file, Models.WireMessage message,
                Models.VideoPoster poster, List<String> chunkHashes) {
            try {
                Session owner = api.currentSessionOrNull();
                if (cancelled || owner == null || !owner.userId().toString().equals(accountId)
                        || !owner.deviceId().equals(deviceId)) return;
                Models.AttachmentReference reference = new Models.AttachmentReference(file.attachmentId(), message.keyId,
                        deviceId, file.displayName(), file.mimeType(), file.originalSize(), file.chunkCount(),
                        file.ciphertextSha256(), chunkHashes == null ? List.of() : chunkHashes, poster);
                VideoAttachmentCache.Entry disk = VideoAttachmentCache.get(appContext)
                        .entry(owner, conversationId, message.id, reference);
                disk.storePoster(poster);
                if (VerifiedVideoSource.canRead(reference)) disk.primeFrom(file);
            } catch (IOException | RuntimeException ignored) {
                // A device cache write cannot change an upload already acknowledged by the server.
            }
        }

        private <T> T await(Consumer<ApiClient.Callback<T>> request) throws IOException, ApiClient.ApiFailure {
            checkInterrupted();
            CompletableFuture<T> result = new CompletableFuture<>();
            request.accept(new ApiClient.Callback<>() {
                @Override public void onSuccess(T value) { result.complete(value); }
                @Override public void onFailure(ApiClient.ApiFailure failure) { result.completeExceptionally(failure); }
            });
            try {
                return result.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Attachment upload was interrupted.");
            } catch (ExecutionException error) {
                if (error.getCause() instanceof ApiClient.ApiFailure failure) throw failure;
                throw new IOException("The attachment request did not complete.", error.getCause());
            }
        }

        private void checkInterrupted() throws InterruptedIOException {
            if (cancelled || Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Attachment upload was interrupted.");
            }
        }

        private void failed(Exception error) {
            if (!uploads.remove(ids.messageId(), this)) return;
            Throwable reason = error.getCause() instanceof ApiClient.ApiFailure ? error.getCause() : error;
            if (reason instanceof ApiClient.ApiFailure failure) callback.onFailure(failure);
            else if (error instanceof ForwardAttachmentSource.ReadFailure failure) callback.onFailure(failure.getMessage());
            else if (isDiskFull(error)) callback.onFailure("Bộ nhớ thiết bị không đủ để gửi tệp.");
            else callback.onFailure(source.forwarding() == null ? "Gửi tệp không thành công."
                    : "Không thể chuẩn bị tệp chuyển tiếp. Hãy thử lại.");
        }

        void cancel() {
            synchronized (this) {
                cancelled = true;
                if (worker != null) worker.interrupt();
            }
            uploads.remove(ids.messageId(), this);
            source.discard();
            callback.onCancelled();
        }
    }

    private static boolean isDiskFull(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrnoException errno && errno.errno == OsConstants.ENOSPC) return true;
        }
        return false;
    }

    @Override public void close() {
        cancelAll();
        cryptoIo.shutdown();
    }
}
