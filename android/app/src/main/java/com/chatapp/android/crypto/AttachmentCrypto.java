package com.chatapp.android.crypto;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Encrypts a selected local file into bounded ciphertext chunks before any upload starts.
 * Each stored wire chunk is `nonce(12 bytes) || AES-GCM ciphertext/tag`; that lets the
 * recipient decrypt independently after downloading the attachment manifest and chunks.
 */
public final class AttachmentCrypto {
    public static final int MAX_CIPHERTEXT_CHUNK_BYTES = 1_048_576;
    public static final int LEGACY_CHUNK_COUNT = 25;
    public static final int MAX_VIDEO_CHUNK_HASHES = 4096;
    private static final int GCM_TAG_BYTES = 16;
    public static final int PLAINTEXT_CHUNK_BYTES =
            MAX_CIPHERTEXT_CHUNK_BYTES - MessageCrypto.GCM_NONCE_BYTES - GCM_TAG_BYTES;
    private static final AtomicBoolean sweptInterruptedUploads = new AtomicBoolean();

    private AttachmentCrypto() {
    }

    @FunctionalInterface
    public interface ChunkNonces {
        String get(int index) throws IOException;
    }

    public static PreparedAttachment encrypt(
            Context context,
            Uri source,
            UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID attachmentId, List<String> nonces, byte[] conversationKey)
            throws IOException, GeneralSecurityException {
        return encrypt(context, source, null, null, conversationId, keyId, senderDeviceId,
                attachmentId, nonces, conversationKey);
    }

    public static PreparedAttachment encrypt(Context context, Uri source, String name, String mimeType,
            UUID conversationId, UUID keyId, UUID senderDeviceId, UUID attachmentId,
            List<String> nonces, byte[] conversationKey) throws IOException, GeneralSecurityException {
        if (nonces.size() != LEGACY_CHUNK_COUNT + 1 && nonces.size() != LEGACY_CHUNK_COUNT + 2) {
            throw new GeneralSecurityException("Invalid attachment nonce reservation.");
        }
        return encryptChunked(context, source, name, mimeType, conversationId, keyId, senderDeviceId, attachmentId, index -> {
            if (index >= LEGACY_CHUNK_COUNT) throw new IOException("The legacy attachment exceeds its reserved chunk count.");
            return nonces.get(index + 1);
        }, conversationKey);
    }

    public static PreparedAttachment encryptChunked(Context context, Uri source, String name, String mimeType,
            UUID conversationId, UUID keyId, UUID senderDeviceId, UUID attachmentId,
            ChunkNonces nonces, byte[] conversationKey) throws IOException, GeneralSecurityException {
        ContentResolver resolver = context.getContentResolver();
        PreparedAttachment prepared = null;
        try (InputStream input = resolver.openInputStream(source)) {
            if (input == null) throw new IOException("Unable to read the selected file.");
            prepared = encryptChunked(context, input, name == null ? displayName(resolver, source) : name,
                    mimeType == null ? safeMimeType(resolver, source) : mimeType, conversationId, keyId,
                    senderDeviceId, attachmentId, nonces, conversationKey);
            return prepared;
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            if (prepared != null) prepared.discardCiphertext();
            throw failure;
        }
    }

    public static PreparedAttachment encryptChunked(Context context, InputStream input, String name, String mimeType,
            UUID conversationId, UUID keyId, UUID senderDeviceId, UUID attachmentId,
            ChunkNonces nonces, byte[] conversationKey) throws IOException, GeneralSecurityException {
        File directory = new File(new File(context.getCacheDir(), "chat-attachment-upload"), attachmentId.toString());
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to create private encrypted upload storage.");
        }
        try {
            int chunkCount = 0;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long totalCiphertextBytes = 0;
            long originalBytes = 0;
            for (int index = 0; ; index++) {
                byte[] plaintext = readChunk(input, PLAINTEXT_CHUNK_BYTES);
                if (plaintext.length == 0) {
                    break;
                }
                try {
                    byte[] nonce = Base64Url.decode(nonces.get(index));
                    byte[] encrypted = MessageCrypto.aesGcmEncrypt(conversationKey, nonce,
                            MessageCrypto.fileChunkAad(conversationId, keyId, senderDeviceId, attachmentId, index), plaintext);
                    byte[] wireChunk = concatenate(nonce, encrypted);
                    try (FileOutputStream output = new FileOutputStream(chunkFile(directory, index))) {
                        output.write(wireChunk);
                        output.getFD().sync();
                        digest.update(wireChunk);
                        chunkCount++;
                        totalCiphertextBytes += wireChunk.length;
                        originalBytes += plaintext.length;
                    } finally {
                        Arrays.fill(encrypted, (byte) 0);
                        Arrays.fill(wireChunk, (byte) 0);
                    }
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
            }
            if (chunkCount == 0) {
                throw new IOException("Không gửi được tệp rỗng.");
            }
            return new PreparedAttachment(
                    attachmentId,
                    totalCiphertextBytes,
                    chunkCount,
                    Base64Url.encode(digest.digest()),
                    name,
                    mimeType,
                    originalBytes,
                    directory);
        } catch (IOException | GeneralSecurityException | RuntimeException exception) {
            deletePreparedDirectory(directory);
            throw exception;
        }
    }

    public static byte[] decryptChunk(
            byte[] key, UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID attachmentId,
            int chunkIndex,
            byte[] wireChunk) throws GeneralSecurityException {
        if (wireChunk == null || wireChunk.length <= MessageCrypto.GCM_NONCE_BYTES + GCM_TAG_BYTES) {
            throw new GeneralSecurityException("Attachment ciphertext chunk is invalid.");
        }
        byte[] nonce = Arrays.copyOfRange(wireChunk, 0, MessageCrypto.GCM_NONCE_BYTES);
        byte[] ciphertext = Arrays.copyOfRange(wireChunk, MessageCrypto.GCM_NONCE_BYTES, wireChunk.length);
        try {
            return MessageCrypto.aesGcmDecrypt(
                    key,
                    nonce,
                    MessageCrypto.fileChunkAad(conversationId, keyId, senderDeviceId, attachmentId, chunkIndex),
                    ciphertext);
        } finally {
            Arrays.fill(nonce, (byte) 0);
            Arrays.fill(ciphertext, (byte) 0);
        }
    }

    private static byte[] readChunk(InputStream input, int maxSize) throws IOException {
        byte[] buffer = new byte[maxSize];
        int offset = 0;
        while (offset < buffer.length) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Attachment upload was interrupted.");
            int read = input.read(buffer, offset, buffer.length - offset);
            if (read == -1) {
                break;
            }
            if (read == 0) {
                continue;
            }
            offset += read;
        }
        return offset == buffer.length ? buffer : Arrays.copyOf(buffer, offset);
    }

    private static String displayName(ContentResolver resolver, Uri source) {
        try (Cursor cursor = resolver.query(source, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String value = cursor.getString(0);
                if (value != null && !value.isBlank()) {
                    return value.substring(0, Math.min(160, value.length()));
                }
            }
        } catch (Exception ignored) {
            // The encrypted message metadata will use a safe generic name below.
        }
        return "Tệp đã mã hoá";
    }

    private static String safeMimeType(ContentResolver resolver, Uri source) {
        String value = resolver.getType(source);
        return value == null || value.length() > 120 ? "application/octet-stream" : value;
    }

    private static byte[] concatenate(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static void deletePreparedDirectory(File directory) {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    // These are ciphertext-only temporary files created immediately above.
                    file.delete();
                }
            }
        }
        directory.delete();
    }

    private static File chunkFile(File directory, int index) {
        return new File(directory, index + ".bin");
    }

    public static void discardInterruptedUploads(Context context) {
        if (!sweptInterruptedUploads.compareAndSet(false, true)) return;
        File root = new File(context.getCacheDir(), "chat-attachment-upload");
        File[] directories = root.listFiles();
        if (directories == null) return;
        for (File directory : directories) {
            if (directory.isDirectory() && directory.getName().matches("[0-9a-f-]{36}")) deletePreparedDirectory(directory);
        }
    }

    public static final class PreparedAttachment {
        private final UUID attachmentId;
        private final long ciphertextSize;
        private final int chunkCount;
        private final String ciphertextSha256;
        private final String displayName;
        private final String mimeType;
        private final long originalSize;
        private final File directory;

        private PreparedAttachment(
                UUID attachmentId,
                long ciphertextSize,
                int chunkCount,
                String ciphertextSha256,
                String displayName,
                String mimeType,
                long originalSize,
                File directory) {
            this.attachmentId = attachmentId;
            this.ciphertextSize = ciphertextSize;
            this.chunkCount = chunkCount;
            this.ciphertextSha256 = ciphertextSha256;
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.originalSize = originalSize;
            this.directory = directory;
        }

        public UUID attachmentId() {
            return attachmentId;
        }

        public long ciphertextSize() {
            return ciphertextSize;
        }

        public int chunkCount() {
            return chunkCount;
        }

        public String ciphertextSha256() {
            return ciphertextSha256;
        }

        public String displayName() {
            return displayName;
        }

        public String mimeType() {
            return mimeType;
        }

        public long originalSize() {
            return originalSize;
        }

        public byte[] readChunk(int index) throws IOException {
            if (index < 0 || index >= chunkCount) {
                throw new IOException("Attachment chunk index is invalid.");
            }
            File file = chunkFile(directory, index);
            long length = file.length();
            if (length < 1 || length > MAX_CIPHERTEXT_CHUNK_BYTES) {
                throw new IOException("Attachment chunk was missing or invalid.");
            }
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] result = new byte[(int) length];
                int offset = 0;
                while (offset < result.length) {
                    int count = input.read(result, offset, result.length - offset);
                    if (count == -1) {
                        break;
                    }
                    offset += count;
                }
                if (offset != result.length) {
                    throw new IOException("Attachment chunk read was incomplete.");
                }
                return result;
            }
        }

        public void discardCiphertext() {
            deletePreparedDirectory(directory);
        }
    }
}
