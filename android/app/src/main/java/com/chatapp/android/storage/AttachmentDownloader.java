package com.chatapp.android.storage;

import android.content.Context;
import android.os.Environment;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Verifies an attachment against its authenticated message description before exposing a file. */
public final class AttachmentDownloader implements AutoCloseable {
    private final Context appContext;
    private final ApiClient api;
    private final ConversationKeyManager conversationKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();

    public AttachmentDownloader(Context context, ApiClient api, ConversationKeyManager conversationKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.conversationKeys = conversationKeys;
    }

    public enum FailureReason {
        NETWORK_UNAVAILABLE,
        SERVER_UNAVAILABLE,
        OTHER
    }

    public interface Callback {
        void onProgress(String status);

        void onSuccess(File decryptedFile);

        void onFailure(String userMessage);

        default void onFailure(String userMessage, FailureReason reason) {
            onFailure(userMessage);
        }
    }

    public void downloadAndDecrypt(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        download(conversationId, reference, identity, callback, false);
    }

    public void downloadAndDecryptPreview(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        download(conversationId, reference, identity, callback, true);
    }

    private void download(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback, boolean preview) {
        Session session = api.currentSessionOrNull();
        if (session == null || identity == null || !session.deviceId().equals(identity.deviceId())) {
            callback.onFailure("Vui lòng đăng nhập lại.");
            return;
        }
        String accountId = session.userId().toString();
        api.attachmentManifest(reference.attachmentId(), accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.AttachmentManifest manifest) {
                if (!conversationId.equals(manifest.conversationId) || !reference.attachmentId().equals(manifest.id)
                        || !reference.keyId().equals(manifest.keyId) || !reference.senderDeviceId().equals(manifest.uploaderDeviceId)

                        || reference.chunkCount() != manifest.expectedChunkCount
                        || reference.originalSize() + 28L * manifest.expectedChunkCount != manifest.expectedSize
                        || !reference.ciphertextSha256().equals(manifest.ciphertextSha256)) {
                    callback.onFailure("Thông tin tệp không khớp với tin nhắn.");
                    return;
                }
                conversationKeys.keyForId(conversationId, manifest.keyId, identity, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] key) {
                        cryptoIo.execute(() -> beginDownload(manifest, reference, accountId, key, callback, preview));
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        callback.onFailure(failure.getMessage(), failureReason(failure));
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure.getMessage(), failureReason(failure));
            }
        });
    }

    private void beginDownload(Models.AttachmentManifest manifest, Models.AttachmentReference reference,
            String accountId, byte[] fileKey, Callback callback, boolean preview) {
        File temporary = null;
        try {
            File destinationDirectory;
            File destination;
            if (preview) {
                destinationDirectory = new File(appContext.getCacheDir(), "chat-attachment-previews");
                destination = new File(destinationDirectory, UUID.randomUUID() + ".preview");
            } else {
                destinationDirectory = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (destinationDirectory == null
                        && !(destinationDirectory = appContext.getFilesDir()).isDirectory()) {
                    throw new IllegalStateException("Không thể tạo thư mục tệp nội bộ.");
                }
                destination = uniqueDestination(destinationDirectory, safeFileName(reference.name()));
            }
            if (!destinationDirectory.exists() && !destinationDirectory.mkdirs()) {
                throw new IllegalStateException("Không thể tạo thư mục tệp đã giải mã.");
            }
            temporary = File.createTempFile(".attachment-", ".part", destinationDirectory);
            DownloadJob job = new DownloadJob(manifest, fileKey, accountId, reference.originalSize(), temporary, destination, callback);
            job.requestNext();
        } catch (Exception exception) {
            Arrays.fill(fileKey, (byte) 0);
            if (temporary != null) temporary.delete();
            callback.onFailure("Không thể chuẩn bị tệp tải xuống.");
        }
    }

    private final class DownloadJob {
        private final Models.AttachmentManifest manifest;
        private final byte[] fileKey;
        private final File temporary;
        private final String accountId;
        private final long originalSize;
        private long decodedSize;
        private final File destination;
        private final Callback callback;
        private final MessageDigest ciphertextDigest;
        private FileOutputStream output;
        private int index;

        private DownloadJob(
                Models.AttachmentManifest manifest,
                byte[] fileKey, String accountId, long originalSize,
                File temporary,
                File destination,
                Callback callback) throws Exception {
            this.manifest = manifest;
            this.fileKey = fileKey;
            this.accountId = accountId;
            this.originalSize = originalSize;
            this.temporary = temporary;
            this.destination = destination;
            this.callback = callback;
            this.ciphertextDigest = MessageDigest.getInstance("SHA-256");
            this.output = new FileOutputStream(temporary, false);
            this.index = 0;
        }

        private void requestNext() {
            if (index >= manifest.expectedChunkCount) {
                cryptoIo.execute(this::finish);
                return;
            }
            callback.onProgress("Đang tải và giải mã tệp " + (index + 1) + "/" + manifest.expectedChunkCount + "…");
            api.downloadAttachmentChunk(manifest.id, index, accountId, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(byte[] ciphertextChunk) {
                    cryptoIo.execute(() -> handleChunk(ciphertextChunk));
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    abort(failure.getMessage(), failureReason(failure));
                }
            });
        }

        private void handleChunk(byte[] wireChunk) {
            try {
                ciphertextDigest.update(wireChunk);
                byte[] plaintext = AttachmentCrypto.decryptChunk(
                        fileKey, manifest.conversationId, manifest.keyId, manifest.uploaderDeviceId,
                        manifest.id, index, wireChunk);
                try {
                    decodedSize += plaintext.length;
                    if (decodedSize > originalSize) throw new IllegalStateException("Invalid file size.");
                    output.write(plaintext);
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
                index++;
                requestNext();
            } catch (Exception exception) {
                abort("Tệp tải xuống không vượt qua kiểm tra toàn vẹn.");
            }
        }

        private void finish() {
            try {
                output.getFD().sync();
                output.close();
                output = null;
                if (decodedSize != originalSize || !MessageDigest.isEqual(Base64Url.decode(manifest.ciphertextSha256), ciphertextDigest.digest())) {
                    throw new IllegalStateException("Hash ciphertext tổng không khớp.");
                }
                Session current = api.currentSessionOrNull();
                if (current == null || !accountId.equals(current.userId().toString())) {
                    throw new IllegalStateException("Chat session changed.");
                }
                if (destination.exists() || !temporary.renameTo(destination)) {
                    throw new IllegalStateException("Không thể hoàn tất tệp đã giải mã.");
                }
                Arrays.fill(fileKey, (byte) 0);
                callback.onSuccess(destination);
            } catch (Exception exception) {
                abort("Không thể lưu tệp đã tải.");
            }
        }

        private void abort(String message) {
            abort(message, FailureReason.OTHER);
        }

        private void abort(String message, FailureReason reason) {
            cryptoIo.execute(() -> {
                try {
                    if (output != null) {
                        output.close();
                    }
                } catch (Exception ignored) {
                    // Best-effort cleanup of a private partial plaintext file.
                }
                Arrays.fill(fileKey, (byte) 0);
                if (temporary.isFile()) {
                    temporary.delete();
                }
                callback.onFailure(message, reason);
            });
        }
    }

    private static String safeFileName(String value) {
        String safe = value == null ? "tep-da-giai-ma" : value.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (safe.isEmpty()) {
            safe = "tep-da-giai-ma";
        }
        return safe.substring(0, Math.min(safe.length(), 160));
    }

    private static File uniqueDestination(File directory, String fileName) {
        File candidate = new File(directory, fileName);
        if (!candidate.exists()) {
            return candidate;
        }
        int extensionStart = fileName.lastIndexOf('.');
        String base = extensionStart > 0 ? fileName.substring(0, extensionStart) : fileName;
        String extension = extensionStart > 0 ? fileName.substring(extensionStart) : "";
        for (int suffix = 2; suffix < 10_000; suffix++) {
            candidate = new File(directory, base + " (" + suffix + ")" + extension);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(directory, UUID.randomUUID() + "-" + fileName);
    }

    private static FailureReason failureReason(ApiClient.ApiFailure failure) {
        if ("NO_NETWORK".equals(failure.code())) return FailureReason.NETWORK_UNAVAILABLE;
        if (failure.httpStatus() == 0) return FailureReason.SERVER_UNAVAILABLE;
        return FailureReason.OTHER;
    }

    @Override
    public void close() {
        cryptoIo.shutdownNow();
    }
}
