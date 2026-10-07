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
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Encrypts a selected local file into bounded ciphertext chunks before any upload starts.
 * Each stored wire chunk is `nonce(12 bytes) || AES-GCM ciphertext/tag`; that lets the
 * recipient decrypt independently after downloading the attachment manifest and chunks.
 */
public final class AttachmentCrypto {
    public static final int MAX_CIPHERTEXT_CHUNK_BYTES = 1_048_576;
    public static final int MAX_CIPHERTEXT_ATTACHMENT_BYTES = 25 * 1_024 * 1_024;
    public static final int MAX_CHUNK_COUNT = 25;
    private static final int GCM_TAG_BYTES = 16;
    private static final int PLAINTEXT_CHUNK_BYTES =
            MAX_CIPHERTEXT_CHUNK_BYTES - MessageCrypto.GCM_NONCE_BYTES - GCM_TAG_BYTES;
    private static final SecureRandom RANDOM = new SecureRandom();

    private AttachmentCrypto() {
    }

    public static PreparedAttachment encrypt(
            Context context,
            Uri source,
            UUID conversationId,
            long membershipVersion,
            byte[] conversationKey)
            throws IOException, GeneralSecurityException {
        UUID attachmentId = UUID.randomUUID();
        File directory = new File(new File(context.getCacheDir(), "chatapp-upload"), attachmentId.toString());
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to create private encrypted upload storage.");
        }
        byte[] fileKey = MessageCrypto.deriveFileKey(conversationKey, conversationId, attachmentId, membershipVersion);
        try {
            List<File> chunks = new ArrayList<>();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long totalCiphertextBytes = 0;
            long originalBytes = 0;
            try (InputStream sourceStream = context.getContentResolver().openInputStream(source)) {
                if (sourceStream == null) {
                    throw new IOException("Unable to read the selected file.");
                }
                for (int index = 0; ; index++) {
                    byte[] plaintext = readChunk(sourceStream, PLAINTEXT_CHUNK_BYTES);
                    if (plaintext.length == 0) {
                        break;
                    }
                    if (index >= MAX_CHUNK_COUNT) {
                        throw new IOException("Tệp vượt quá giới hạn 25 MiB của bản demo local.");
                    }
                    byte[] nonce = randomBytes(MessageCrypto.GCM_NONCE_BYTES);
                    byte[] encrypted = MessageCrypto.aesGcmEncrypt(
                            fileKey,
                            nonce,
                            MessageCrypto.fileChunkAad(attachmentId, membershipVersion, index),
                            plaintext);
                    byte[] wireChunk = concatenate(nonce, encrypted);
                    try {
                        if (wireChunk.length > MAX_CIPHERTEXT_CHUNK_BYTES
                                || totalCiphertextBytes + wireChunk.length > MAX_CIPHERTEXT_ATTACHMENT_BYTES) {
                            throw new IOException("Tệp vượt quá giới hạn 25 MiB của bản demo local.");
                        }
                        File chunkFile = new File(directory, String.format(Locale.ROOT, "%03d.bin", index));
                        try (FileOutputStream output = new FileOutputStream(chunkFile)) {
                            output.write(wireChunk);
                            output.getFD().sync();
                        }
                        chunks.add(chunkFile);
                        digest.update(wireChunk);
                        totalCiphertextBytes += wireChunk.length;
                        originalBytes += plaintext.length;
                    } finally {
                        Arrays.fill(plaintext, (byte) 0);
                        Arrays.fill(encrypted, (byte) 0);
                        Arrays.fill(wireChunk, (byte) 0);
                    }
                }
            }
            if (chunks.isEmpty()) {
                throw new IOException("Không gửi được tệp rỗng.");
            }
            return new PreparedAttachment(
                    attachmentId,
                    membershipVersion,
                    totalCiphertextBytes,
                    chunks,
                    Base64Url.encode(digest.digest()),
                    List.of(),
                    displayName(context.getContentResolver(), source),
                    safeMimeType(context.getContentResolver(), source),
                    originalBytes,
                    directory);
        } catch (IOException | GeneralSecurityException exception) {
            deletePreparedDirectory(directory);
            throw exception;
        } finally {
            Arrays.fill(fileKey, (byte) 0);
        }
    }

    public static byte[] decryptChunk(
            byte[] fileKey,
            UUID attachmentId,
            long membershipVersion,
            int chunkIndex,
            byte[] wireChunk) throws GeneralSecurityException {
        if (wireChunk == null || wireChunk.length <= MessageCrypto.GCM_NONCE_BYTES + GCM_TAG_BYTES) {
            throw new GeneralSecurityException("Attachment ciphertext chunk is invalid.");
        }
        byte[] nonce = Arrays.copyOfRange(wireChunk, 0, MessageCrypto.GCM_NONCE_BYTES);
        byte[] ciphertext = Arrays.copyOfRange(wireChunk, MessageCrypto.GCM_NONCE_BYTES, wireChunk.length);
        try {
            return MessageCrypto.aesGcmDecrypt(
                    fileKey,
                    nonce,
                    MessageCrypto.fileChunkAad(attachmentId, membershipVersion, chunkIndex),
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

    private static byte[] randomBytes(int length) {
        byte[] result = new byte[length];
        RANDOM.nextBytes(result);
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

    public static final class PreparedAttachment {
        private final UUID attachmentId;
        private final long membershipVersion;
        private final long ciphertextSize;
        private final List<File> chunkFiles;
        private final String ciphertextSha256;
        private final List<MessageCrypto.KeyEnvelope> envelopes;
        private final String displayName;
        private final String mimeType;
        private final long originalSize;
        private final File directory;

        private PreparedAttachment(
                UUID attachmentId,
                long membershipVersion,
                long ciphertextSize,
                List<File> chunkFiles,
                String ciphertextSha256,
                List<MessageCrypto.KeyEnvelope> envelopes,
                String displayName,
                String mimeType,
                long originalSize,
                File directory) {
            this.attachmentId = attachmentId;
            this.membershipVersion = membershipVersion;
            this.ciphertextSize = ciphertextSize;
            this.chunkFiles = List.copyOf(chunkFiles);
            this.ciphertextSha256 = ciphertextSha256;
            this.envelopes = List.copyOf(envelopes);
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.originalSize = originalSize;
            this.directory = directory;
        }

        public UUID attachmentId() {
            return attachmentId;
        }

        public long membershipVersion() {
            return membershipVersion;
        }

        public long ciphertextSize() {
            return ciphertextSize;
        }

        public int chunkCount() {
            return chunkFiles.size();
        }

        public String ciphertextSha256() {
            return ciphertextSha256;
        }

        public List<MessageCrypto.KeyEnvelope> envelopes() {
            return envelopes;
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
            if (index < 0 || index >= chunkFiles.size()) {
                throw new IOException("Attachment chunk index is invalid.");
            }
            File file = chunkFiles.get(index);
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
