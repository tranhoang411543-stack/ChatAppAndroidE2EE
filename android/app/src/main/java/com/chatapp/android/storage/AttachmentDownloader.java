package com.chatapp.android.storage;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.network.NetworkStatus;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

/** Verifies an attachment against its authenticated message description before exposing a file. */
public final class AttachmentDownloader implements AutoCloseable {
    private static boolean stalePreviewsRemoved;
    private static final String GALLERY_STORAGE_FULL = "Bộ nhớ thiết bị không đủ để lưu tệp.";
    private final Context appContext;
    private final ApiClient api;
    private final ConversationKeyManager conversationKeys;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    public AttachmentDownloader(Context context, ApiClient api, ConversationKeyManager conversationKeys) {
        this.appContext = context.getApplicationContext();
        this.api = api;
        this.conversationKeys = conversationKeys;
        cryptoIo.execute(() -> removeStalePreviews(appContext));
    }

    private static synchronized void removeStalePreviews(Context context) {
        if (stalePreviewsRemoved) return;
        File directory = new File(context.getCacheDir(), "chat-attachment-previews");
        File[] files = directory.listFiles(file -> file.isFile()
                && (file.getName().endsWith(".preview") || file.getName().endsWith(".part")));
        if (files != null) for (File file : files) file.delete();
        stalePreviewsRemoved = true;
    }

    public enum FailureReason {
        NETWORK_UNAVAILABLE,
        SERVER_UNAVAILABLE,
        OTHER
    }

    public interface DownloadProgress {
        default void onProgress(String status) { }

        default void onChunksDownloaded(int completed, int total) { }

        void onFailure(String userMessage);

        default void onFailure(String userMessage, FailureReason reason) {
            onFailure(userMessage);
        }
    }

    public interface Callback extends DownloadProgress {
        void onSuccess(File decryptedFile);

        default void onSuccess(File decryptedFile, List<String> verifiedChunkSha256) { onSuccess(decryptedFile); }
    }

    public interface MediaSaveCallback extends DownloadProgress {
        void onSaved(Uri savedUri, String directoryName);
    }

    public static Uri savedMediaDirectoryUri() {
        return DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:" + GalleryMedia.DIRECTORY);
    }

    private enum OutputKind {
        PRIVATE_FILE(null), PREVIEW(null), GALLERY_IMAGE(GalleryMedia.Kind.IMAGE), GALLERY_VIDEO(GalleryMedia.Kind.VIDEO);

        final GalleryMedia.Kind galleryKind;

        OutputKind(GalleryMedia.Kind galleryKind) {
            this.galleryKind = galleryKind;
        }
    }

    public interface VideoCallback {
        void onSuccess(VerifiedVideoSource source);

        void onFailure(String message, FailureReason reason);
    }

    public void openVideoSource(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, VideoAttachmentCache.Entry disk,
            boolean playback, VideoCallback callback) {
        Session session = api.currentSessionOrNull();
        if (session == null || identity == null || !session.deviceId().equals(identity.deviceId())
                || !disk.belongsTo(session) || !disk.isUsable()) {
            callback.onFailure("Vui lòng đăng nhập lại.", FailureReason.OTHER);
            return;
        }
        if (!NetworkStatus.hasInternetNetwork(appContext)) {
            try {
                cryptoIo.execute(() -> {
                    if (disk.hasCompleteVideo()) {
                        loadVideoKey(conversationId, reference, identity, disk, session, false, false, callback);
                    } else {
                        main.post(() -> callback.onFailure(
                                "Hãy kết nối mạng để tải phần video còn thiếu.", FailureReason.NETWORK_UNAVAILABLE));
                    }
                });
            } catch (RejectedExecutionException closed) {
                callback.onFailure("Không thể mở video. Hãy thử lại.", FailureReason.OTHER);
            }
            return;
        }
        String accountId = session.userId().toString();
        api.attachmentManifest(reference.attachmentId(), accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.AttachmentManifest manifest) {
                if (!matchesManifest(conversationId, reference, manifest)) {
                    callback.onFailure("Thông tin video không khớp với tin nhắn.", FailureReason.OTHER);
                    return;
                }
                loadVideoKey(conversationId, reference, identity, disk, session, true, playback, callback);
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (failure.httpStatus() == 403 || failure.httpStatus() == 404) disk.discardLocalCopy();
                callback.onFailure(failure.getMessage(), failureReason(failure));
            }
        });
    }

    private void loadVideoKey(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, VideoAttachmentCache.Entry disk, Session owner,
            boolean online, boolean readAhead, VideoCallback callback) {
        conversationKeys.keyForId(conversationId, reference.keyId(), identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] key) {
                Session current = api.currentSessionOrNull();
                if (current == null || !disk.belongsTo(current) || !disk.isUsable()) {
                    Arrays.fill(key, (byte) 0);
                    main.post(() -> callback.onFailure("Vui lòng đăng nhập lại.", FailureReason.OTHER));
                    return;
                }
                try {
                    VerifiedVideoSource source = new VerifiedVideoSource(conversationId, reference, key, index -> {
                        if (!online) return CompletableFuture.failedFuture(new IOException("Video chunk is unavailable offline."));
                        return requestChunk(reference.attachmentId(), index, owner.userId().toString());
                    }, disk, readAhead);
                    main.post(() -> callback.onSuccess(source));
                } catch (IOException | RuntimeException invalid) {
                    Arrays.fill(key, (byte) 0);
                    main.post(() -> callback.onFailure("Không thể chuẩn bị video.", FailureReason.OTHER));
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                main.post(() -> callback.onFailure(failure.getMessage(), failureReason(failure)));
            }
        });
    }

    public void downloadAndDecrypt(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        download(conversationId, reference, identity, callback, OutputKind.PRIVATE_FILE, null,
                (published, hashes) -> callback.onSuccess(published.file(), hashes));
    }

    public void downloadAndDecryptPreview(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, Callback callback) {
        download(conversationId, reference, identity, callback, OutputKind.PREVIEW, null,
                (published, hashes) -> callback.onSuccess(published.file(), hashes));
    }

    public void downloadVideoPreview(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, VideoAttachmentCache.Entry disk, Callback callback) {
        download(conversationId, reference, identity, callback, OutputKind.PREVIEW, disk,
                (published, hashes) -> callback.onSuccess(published.file(), hashes));
    }

    public void saveVideoToGallery(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, VideoAttachmentCache.Entry disk, MediaSaveCallback callback) {
        download(conversationId, reference, identity, callback, OutputKind.GALLERY_VIDEO, disk,
                (published, ignoredHashes) -> callback.onSaved(published.savedUri(), GalleryMedia.DIRECTORY));
    }

    public void saveImageToGallery(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, MediaSaveCallback callback) {
        download(conversationId, reference, identity, callback, OutputKind.GALLERY_IMAGE, null,
                (published, ignoredHashes) -> callback.onSaved(published.savedUri(), GalleryMedia.DIRECTORY));
    }

    public interface ForwardCallback {
        void onSuccess(ForwardAttachmentSource source);
        void onFailure(ApiClient.ApiFailure failure);
        void onFailure(String message);
    }

    public void openForForwarding(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, VideoAttachmentCache.Entry disk,
            IntConsumer progress, ForwardCallback callback) {
        Session owner = api.currentSessionOrNull();
        if (owner == null || identity == null || !owner.deviceId().equals(identity.deviceId())
                || (disk != null && (!disk.belongsTo(owner) || !disk.isUsable()))) {
            callback.onFailure("Không thể mở tệp gốc. Hãy thử lại.");
            return;
        }
        String accountId = owner.userId().toString();
        api.attachmentManifest(reference.attachmentId(), accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.AttachmentManifest manifest) {
                if (!matchesManifest(conversationId, reference, manifest)) {
                    callback.onFailure("Thông tin tệp gốc không khớp với tin nhắn.");
                    return;
                }
                conversationKeys.keyForId(conversationId, manifest.keyId, identity, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] key) {
                        try {
                            cryptoIo.execute(() -> {
                                try {
                                    ForwardAttachmentSource source = new ForwardAttachmentSource(conversationId,
                                            reference, key, disk, index -> requestChunk(manifest.id, index, accountId), progress);
                                    main.post(() -> callback.onSuccess(source));
                                } catch (Exception invalid) {
                                    Arrays.fill(key, (byte) 0);
                                    main.post(() -> callback.onFailure("Không thể chuẩn bị tệp gốc."));
                                }
                            });
                        } catch (RejectedExecutionException closed) {
                            Arrays.fill(key, (byte) 0);
                            callback.onFailure("Không thể chuẩn bị tệp gốc.");
                        }
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onFailure(failure); }
        });
    }

    private CompletableFuture<byte[]> requestChunk(UUID attachmentId, int index, String accountId) {
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        api.downloadAttachmentChunk(attachmentId, index, accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] chunk) { result.complete(chunk); }
            @Override public void onFailure(ApiClient.ApiFailure failure) { result.completeExceptionally(failure); }
        });
        return result;
    }

    private void download(UUID conversationId, Models.AttachmentReference reference,
            DeviceIdentityManager.DeviceIdentity identity, DownloadProgress callback, OutputKind outputKind,
            VideoAttachmentCache.Entry disk, BiConsumer<PublishedDownload, List<String>> onSuccess) {
        Session session = api.currentSessionOrNull();
        if (session == null || identity == null || !session.deviceId().equals(identity.deviceId())
                || (disk != null && (!disk.belongsTo(session) || !disk.isUsable()))) {
            callback.onFailure("Vui lòng đăng nhập lại.");
            return;
        }
        String accountId = session.userId().toString();
        api.attachmentManifest(reference.attachmentId(), accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.AttachmentManifest manifest) {
                if (!matchesManifest(conversationId, reference, manifest)) {
                    callback.onFailure("Thông tin tệp không khớp với tin nhắn.");
                    return;
                }
                conversationKeys.keyForId(conversationId, manifest.keyId, identity, new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] key) {
                        try {
                            cryptoIo.execute(() -> beginDownload(manifest, reference, accountId, key,
                                    callback, outputKind, disk, onSuccess));
                        } catch (RejectedExecutionException closed) {
                            Arrays.fill(key, (byte) 0);
                            callback.onFailure("Không thể chuẩn bị tải tệp.");
                        }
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

    private static boolean matchesManifest(UUID conversationId, Models.AttachmentReference reference,
            Models.AttachmentManifest manifest) {
        return conversationId.equals(manifest.conversationId) && reference.attachmentId().equals(manifest.id)
                && reference.keyId().equals(manifest.keyId) && reference.senderDeviceId().equals(manifest.uploaderDeviceId)
                && reference.chunkCount() == manifest.expectedChunkCount
                && reference.originalSize() == manifest.expectedSize - 28L * manifest.expectedChunkCount
                && reference.ciphertextSha256().equals(manifest.ciphertextSha256);
    }

    private void beginDownload(Models.AttachmentManifest manifest, Models.AttachmentReference reference,
            String accountId, byte[] fileKey, DownloadProgress callback, OutputKind outputKind,
            VideoAttachmentCache.Entry disk, BiConsumer<PublishedDownload, List<String>> onSuccess) {
        DownloadDestination destination = null;
        DownloadJob job = null;
        try {
            destination = prepareDestination(reference, outputKind);
            job = new DownloadJob(manifest, fileKey, accountId, reference.originalSize(), destination,
                    callback, disk, onSuccess);
            job.requestNext();
        } catch (Exception failure) {
            String message = outputKind.galleryKind != null && GalleryMedia.isStorageFull(failure)
                    ? GALLERY_STORAGE_FULL : "Không thể chuẩn bị tệp tải xuống.";
            if (job != null) {
                job.abort(message);
            } else {
                Arrays.fill(fileKey, (byte) 0);
                if (destination != null) destination.discard();
                callback.onFailure(message);
            }
        }
    }

    private DownloadDestination prepareDestination(Models.AttachmentReference reference, OutputKind kind) throws IOException {
        if (kind.galleryKind != null) {
            GalleryMedia gallery = GalleryMedia.create(appContext, kind.galleryKind, safeFileName(reference.name()),
                    reference.mimeType(), reference.originalSize());
            return new DownloadDestination(null, null, gallery);
        }

        File directory;
        File file;
        if (kind == OutputKind.PREVIEW) {
            directory = new File(appContext.getCacheDir(), "chat-attachment-previews");
            file = new File(directory, UUID.randomUUID() + ".preview");
        } else {
            directory = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (directory == null) directory = appContext.getFilesDir();
            file = uniqueDestination(directory, safeFileName(reference.name()));
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not create the attachment directory.");

        File temporary = File.createTempFile(".attachment-", ".part", directory);
        return new DownloadDestination(temporary, file, null);
    }

    private record PublishedDownload(File file, Uri savedUri) { }

    private record DownloadDestination(File temporary, File file, GalleryMedia gallery) {
        FileOutputStream open() throws IOException {
            return gallery == null ? new FileOutputStream(temporary) : gallery.open();
        }

        PublishedDownload publish() throws IOException {
            if (gallery != null) {
                return new PublishedDownload(null, gallery.publish());
            }
            if (file.exists() || !temporary.renameTo(file)) {
                throw new IOException("Could not finalize the attachment.");
            }
            return new PublishedDownload(file, null);
        }

        void discard() {
            if (gallery != null) gallery.discard();
            else temporary.delete();
        }

        String writeFailure(Exception failure, String fallback) {
            return gallery != null && GalleryMedia.isStorageFull(failure) ? GALLERY_STORAGE_FULL : fallback;
        }
    }

    private final class DownloadJob {
        private final Models.AttachmentManifest manifest;
        private final byte[] fileKey;
        private final String accountId;
        private final long originalSize;
        private final DownloadDestination destination;
        private final DownloadProgress callback;
        private final VideoAttachmentCache.Entry disk;
        private final BiConsumer<PublishedDownload, List<String>> onSuccess;
        private final List<String> localHashes;
        private final ArrayList<String> chunkHashes;
        private final MessageDigest chunkDigest;
        private final MessageDigest ciphertextDigest;
        private FileOutputStream output;
        private long decodedSize;
        private int index;

        private DownloadJob(Models.AttachmentManifest manifest, byte[] fileKey, String accountId, long originalSize,
                DownloadDestination destination, DownloadProgress callback, VideoAttachmentCache.Entry disk,
                BiConsumer<PublishedDownload, List<String>> onSuccess) throws Exception {
            this.manifest = manifest;
            this.fileKey = fileKey;
            this.accountId = accountId;
            this.originalSize = originalSize;
            this.destination = destination;
            this.callback = callback;
            this.disk = disk;
            this.onSuccess = onSuccess;
            Models.AttachmentReference cached = disk == null ? null : disk.playbackReference();
            this.localHashes = cached == null ? List.of() : cached.chunkSha256();
            boolean collectChunkHashes = disk != null && manifest.expectedChunkCount <= AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES;
            this.chunkHashes = collectChunkHashes ? new ArrayList<>() : null;
            this.chunkDigest = collectChunkHashes ? MessageDigest.getInstance("SHA-256") : null;
            this.ciphertextDigest = MessageDigest.getInstance("SHA-256");
            this.output = destination.open();
        }

        private void requestNext() {
            if (cryptoIo.isShutdown()) {
                abort("Không thể hoàn tất tệp tải xuống.");
                return;
            }
            if (index >= manifest.expectedChunkCount) {
                finish();
                return;
            }
            callback.onProgress("Đang tải và giải mã tệp " + (index + 1) + "/" + manifest.expectedChunkCount + "…");
            if (!localHashes.isEmpty()) {
                byte[] cached = disk.readChunk(index);
                if (cached != null) {
                    String digest = Base64Url.encode(chunkDigest.digest(cached));
                    if (localHashes.get(index).equals(digest)) {
                        dispatch(() -> handleChunk(cached, true));
                        return;
                    }
                    disk.discardChunk(index);
                }
            }
            api.downloadAttachmentChunk(manifest.id, index, accountId, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(byte[] ciphertextChunk) {
                    dispatch(() -> handleChunk(ciphertextChunk, false));
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    dispatch(() -> abort(failure.getMessage(), failureReason(failure)));
                }
            });
        }

        private void dispatch(Runnable operation) {
            try {
                cryptoIo.execute(operation);
            } catch (RejectedExecutionException closing) {
                abort("Không thể hoàn tất tệp tải xuống.");
            }
        }

        private void handleChunk(byte[] wireChunk, boolean fromDisk) {
            try {
                ciphertextDigest.update(wireChunk);
                if (chunkDigest != null) chunkHashes.add(Base64Url.encode(chunkDigest.digest(wireChunk)));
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
                if (chunkHashes != null && !fromDisk) {
                    disk.storeDownloadChunk(index, wireChunk, originalSize - decodedSize);
                }
                index++;
                callback.onChunksDownloaded(index, manifest.expectedChunkCount);
                requestNext();
            } catch (IOException failure) {
                abort(destination.writeFailure(failure, "Không thể ghi tệp xuống thiết bị."));
            } catch (Exception exception) {
                abort("Tệp tải xuống không vượt qua kiểm tra toàn vẹn.");
            }
        }

        private void finish() {
            PublishedDownload published;
            try {
                output.getFD().sync();
                output.close();
                output = null;
                if (decodedSize != originalSize || !MessageDigest.isEqual(Base64Url.decode(manifest.ciphertextSha256), ciphertextDigest.digest())) {
                    throw new IllegalStateException("Hash ciphertext tổng không khớp.");
                }
                Session current = api.currentSessionOrNull();
                if (current == null || !accountId.equals(current.userId().toString())
                        || (destination.gallery() != null && disk != null && (!disk.belongsTo(current) || !disk.isUsable()))) {
                    throw new IllegalStateException("Chat session changed.");
                }
                if (chunkHashes != null) disk.storeVerifiedHashes(chunkHashes);
                published = destination.publish();
            } catch (Exception failure) {
                abort(destination.writeFailure(failure, "Không thể lưu tệp đã tải."));
                return;
            }
            Arrays.fill(fileKey, (byte) 0);
            onSuccess.accept(published, chunkHashes == null ? List.of() : List.copyOf(chunkHashes));
        }

        private void abort(String message) {
            abort(message, FailureReason.OTHER);
        }

        private void abort(String message, FailureReason reason) {
            try {
                if (output != null) output.close();
            } catch (IOException ignored) {
                // Continue deleting the partial output.
            }
            output = null;
            Arrays.fill(fileKey, (byte) 0);
            destination.discard();
            callback.onFailure(message, reason);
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
        cryptoIo.shutdown();
    }
}
