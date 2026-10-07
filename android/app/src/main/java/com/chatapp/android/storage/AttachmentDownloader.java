package com.chatapp.android.storage;

import android.content.Context;
import android.os.Environment;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.network.ApiClient;
import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Downloads ciphertext chunks only after the backend returns this device's file-key envelope. */
public final class AttachmentDownloader implements AutoCloseable {
    private final Context appContext;
    private final ApiClient api;
    private final DeviceIdentityManager identities;
    private final ConversationKeyManager conversationKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();

    public AttachmentDownloader(Context context, ApiClient api, DeviceIdentityManager identities,
            ConversationKeyManager conversationKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.identities = identities;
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

    public void downloadAndDecrypt(
            UUID attachmentId,
            DeviceIdentityManager.DeviceIdentity identity,
            String suggestedFileName,
            Callback callback) {
        downloadAndDecrypt(attachmentId, identity, suggestedFileName, callback, false);
    }

    public void downloadAndDecryptPreview(
            UUID attachmentId,
            DeviceIdentityManager.DeviceIdentity identity,
            String suggestedFileName,
            Callback callback) {
        downloadAndDecrypt(attachmentId, identity, suggestedFileName, callback, true);
    }

    private void downloadAndDecrypt(
            UUID attachmentId,
            DeviceIdentityManager.DeviceIdentity identity,
            String suggestedFileName,
            Callback callback,
            boolean preview) {
        if (preview) {
            File cachedPreview = previewFile(attachmentId);
            if (cachedPreview.isFile() && cachedPreview.length() > 0) {
                callback.onSuccess(cachedPreview);
                return;
            }
        }
        callback.onProgress("Đang lấy manifest tệp đã mã hoá…");
        api.attachmentManifest(attachmentId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.AttachmentManifest manifest) {
                cryptoIo.execute(() -> start(manifest, identity, suggestedFileName, callback, preview));
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                callback.onFailure(failure.getMessage(), failureReason(failure));
            }
        });
    }

    private void start(
            Models.AttachmentManifest manifest,
            DeviceIdentityManager.DeviceIdentity identity,
            String suggestedFileName,
            Callback callback,
            boolean preview) {
        if (manifest.protocolVersion >= 2) {
            conversationKeys.keyForVersion(manifest.conversationId, manifest.membershipVersion, identity,
                    new ConversationKeyManager.Callback() {
                        @Override
                        public void onSuccess(byte[] conversationKey) {
                            try {
                                byte[] fileKey = MessageCrypto.deriveFileKey(conversationKey,
                                        manifest.conversationId, manifest.id, manifest.membershipVersion);
                                Arrays.fill(conversationKey, (byte) 0);
                                beginDownload(manifest, fileKey, suggestedFileName, callback, preview);
                            } catch (Exception exception) {
                                Arrays.fill(conversationKey, (byte) 0);
                                callback.onFailure("Không thể mở khóa tệp bằng khóa cuộc trò chuyện.");
                            }
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            callback.onFailure(failure.getMessage(), failureReason(failure));
                        }
                    });
            return;
        }
        try {
            byte[] fileKey = MessageCrypto.unwrapFileKey(
                    identities,
                    identity,
                    manifest.conversationId,
                    manifest.id,
                    manifest.uploaderDeviceId,
                    manifest.membershipVersion,
                    manifest.ownEnvelope);
            beginDownload(manifest, fileKey, suggestedFileName, callback, preview);
        } catch (Exception exception) {
            callback.onFailure("Không thể mở khoá tệp: " + safeMessage(exception));
        }
    }

    private void beginDownload(Models.AttachmentManifest manifest, byte[] fileKey,
            String suggestedFileName, Callback callback, boolean preview) {
        try {
            File destinationDirectory;
            File destination;
            if (preview) {
                destinationDirectory = new File(appContext.getCacheDir(), "chat-image-previews");
                destination = previewFile(manifest.id);
            } else {
                destinationDirectory = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (destinationDirectory == null
                        && !(destinationDirectory = appContext.getFilesDir()).isDirectory()) {
                    throw new IllegalStateException("Không thể tạo thư mục tệp nội bộ.");
                }
                destination = uniqueDestination(destinationDirectory, safeFileName(suggestedFileName));
            }
            if (!destinationDirectory.exists() && !destinationDirectory.mkdirs()) {
                throw new IllegalStateException("Không thể tạo thư mục tệp đã giải mã.");
            }
            if (destination.isFile() && destination.length() > 0) {
                Arrays.fill(fileKey, (byte) 0);
                callback.onSuccess(destination);
                return;
            }
            File temporary = new File(destinationDirectory,
                    "." + manifest.id + (preview ? ".preview.part" : ".part"));
            DownloadJob job = new DownloadJob(manifest, fileKey, temporary, destination, callback);
            job.requestNext();
        } catch (Exception exception) {
            Arrays.fill(fileKey, (byte) 0);
            callback.onFailure("Không thể mở khóa tệp: " + safeMessage(exception));
        }
    }

    private File previewFile(UUID attachmentId) {
        return new File(new File(appContext.getCacheDir(), "chat-image-previews"), attachmentId + ".preview");
    }

    private final class DownloadJob {
        private final Models.AttachmentManifest manifest;
        private final byte[] fileKey;
        private final File temporary;
        private final File destination;
        private final Callback callback;
        private final MessageDigest ciphertextDigest;
        private FileOutputStream output;
        private int index;

        private DownloadJob(
                Models.AttachmentManifest manifest,
                byte[] fileKey,
                File temporary,
                File destination,
                Callback callback) throws Exception {
            this.manifest = manifest;
            this.fileKey = fileKey;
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
            callback.onProgress("Đang tải và giải mã ciphertext " + (index + 1) + "/" + manifest.expectedChunkCount + "…");
            api.downloadAttachmentChunk(manifest.id, index, new ApiClient.Callback<>() {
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
                        fileKey, manifest.id, manifest.membershipVersion, index, wireChunk);
                try {
                    output.write(plaintext);
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
                index++;
                requestNext();
            } catch (Exception exception) {
                abort("Không thể kiểm chứng hoặc giải mã ciphertext: " + safeMessage(exception));
            }
        }

        private void finish() {
            try {
                output.getFD().sync();
                output.close();
                output = null;
                if (!MessageDigest.isEqual(Base64Url.decode(manifest.ciphertextSha256), ciphertextDigest.digest())) {
                    throw new IllegalStateException("Hash ciphertext tổng không khớp.");
                }
                if (!temporary.renameTo(destination)) {
                    throw new IllegalStateException("Không thể hoàn tất tệp đã giải mã.");
                }
                Arrays.fill(fileKey, (byte) 0);
                callback.onSuccess(destination);
            } catch (Exception exception) {
                abort("Không thể hoàn tất tệp: " + safeMessage(exception));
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

    private static String safeMessage(Exception exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank()
                ? "lỗi không xác định" : exception.getMessage();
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
