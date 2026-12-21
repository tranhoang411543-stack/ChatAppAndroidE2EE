package com.chatapp.android.storage;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Stores original encrypted chunks and sealed poster and verification data in app-private storage. */
public final class VideoAttachmentCache {
    private static final long CHUNK_BUDGET = 512L * 1024 * 1024;
    private static final long METADATA_BUDGET = 16L * 1024 * 1024;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int ENCODED_HASH_BYTES = 43;
    private static final int POSTER_BYTES = 32 * 1024;
    private static final String KEYSTORE = "AndroidKeyStore";
    private static VideoAttachmentCache instance;

    private final File root;
    private final Bucket chunks = new Bucket(CHUNK_BUDGET);
    private final Bucket metadata = new Bucket(METADATA_BUDGET);
    private final Map<UUID, SecretKey> keys = new HashMap<>();
    private final Map<UUID, Long> accountGenerations = new ConcurrentHashMap<>();
    private final Set<UUID> clearingAccounts = ConcurrentHashMap.newKeySet();
    private final Set<File> recalled = ConcurrentHashMap.newKeySet();
    private final ExecutorService maintenance = Executors.newSingleThreadExecutor();
    private boolean indexed;

    public static synchronized VideoAttachmentCache get(Context context) {
        if (instance == null) {
            instance = new VideoAttachmentCache(new File(context.getNoBackupFilesDir(), "chat-video-v1"));
        }
        return instance;
    }

    private VideoAttachmentCache(File root) {
        this.root = root;
    }

    public Entry entry(Session session, UUID conversationId, UUID messageId, Models.AttachmentReference reference) {
        UUID account = session.userId();
        File message = messageDirectory(account, session.deviceId(), conversationId, messageId);
        String binding = account + "/" + session.deviceId() + "/" + conversationId + "/" + messageId
                + "/" + reference.attachmentId() + "/" + reference.keyId()
                + "/" + reference.senderDeviceId() + "/" + reference.originalSize() + "/" + reference.chunkCount()
                + "/" + reference.ciphertextSha256();
        String name;
        try {
            name = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(binding.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        return new Entry(account, session.deviceId(), accountGenerations.getOrDefault(account, 0L),
                message, new File(message, name), reference);
    }

    public void forgetMessage(UUID account, UUID device, UUID conversation, UUID messageId) {
        File directory = messageDirectory(account, device, conversation, messageId);
        if (recalled.add(directory)) maintenance.execute(() -> removeDirectory(directory));
    }

    public void clearAccount(UUID account) {
        if (!clearingAccounts.add(account)) return;
        accountGenerations.merge(account, 1L, Long::sum);
        File directory = new File(root, account.toString());
        maintenance.execute(() -> {
            try {
                synchronized (this) {
                    keys.remove(account);
                    try {
                        keyStore().deleteEntry(keyAlias(account));
                    } catch (Exception ignored) {
                        // File removal still clears the local cache.
                    }
                    removeDirectory(directory);
                    recalled.removeIf(message -> message.toPath().startsWith(directory.toPath()));
                }
            } finally {
                clearingAccounts.remove(account);
            }
        });
    }

    private File messageDirectory(UUID account, UUID device, UUID conversation, UUID message) {
        File deviceDirectory = new File(new File(root, account.toString()), device.toString());
        return new File(new File(deviceDirectory, conversation.toString()), message.toString());
    }

    public final class Entry {
        private final UUID account;
        private final UUID device;
        private final long generation;
        private final File message;
        private final File directory;
        private final Models.AttachmentReference reference;

        private Entry(UUID account, UUID device, long generation, File message, File directory,
                Models.AttachmentReference reference) {
            this.account = account;
            this.device = device;
            this.generation = generation;
            this.message = message;
            this.directory = directory;
            this.reference = reference;
        }

        public boolean isUsable() {
            return !clearingAccounts.contains(account) && !recalled.contains(message)
                    && generation == accountGenerations.getOrDefault(account, 0L);
        }

        boolean belongsTo(Session session) {
            return account.equals(session.userId()) && device.equals(session.deviceId());
        }

        public Models.VideoPoster readPoster() {
            byte[] value = readProtected(this, "poster", POSTER_BYTES);
            if (value == null) return null;
            try {
                return VideoPosters.fromJson(new JSONObject(new String(value, StandardCharsets.UTF_8)));
            } catch (Exception invalid) {
                return null;
            }
        }

        public void storePoster(Models.VideoPoster poster) {
            if (poster == null) return;
            try {
                byte[] value = VideoPosters.toJson(poster).toString().getBytes(StandardCharsets.UTF_8);
                if (value.length <= POSTER_BYTES) writeProtected(this, "poster", value);
            } catch (Exception ignored) {
                // A poster cache miss leaves the attachment playable.
            }
        }

        public Models.AttachmentReference playbackReference() {
            if (!isUsable()) return null;
            if (VerifiedVideoSource.canRead(reference)) return reference;
            int count = reference.chunkCount();
            if (count < 1 || count > AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES) return null;
            int size = count * ENCODED_HASH_BYTES;
            byte[] plain = readProtected(this, "verified", size);
            if (plain == null || plain.length != size) return null;
            List<String> hashes = new ArrayList<>(count);
            for (int start = 0; start < size; start += ENCODED_HASH_BYTES) {
                hashes.add(new String(plain, start, ENCODED_HASH_BYTES, StandardCharsets.US_ASCII));
            }
            Models.AttachmentReference verified = reference.withChunkSha256(hashes);
            return VerifiedVideoSource.canRead(verified) ? verified : null;
        }

        /** Called only after the complete legacy download matches the message's aggregate digest. */
        void storeVerifiedHashes(List<String> hashes) {
            if (!VerifiedVideoSource.canRead(reference.withChunkSha256(hashes))) return;
            writeProtected(this, "verified", String.join("", hashes).getBytes(StandardCharsets.US_ASCII));
        }

        byte[] readChunk(int index) {
            int size = chunkSize(index);
            return size > 0 ? readFile(this, chunk(index), size, chunks) : null;
        }

        boolean hasChunk(int index) {
            int expected = chunkSize(index);
            return isUsable() && expected > 0 && chunk(index).length() == expected;
        }

        void storeChunk(int index, byte[] ciphertext) {
            if (ciphertext.length == chunkSize(index)) writeFile(this, chunk(index), ciphertext, chunks);
        }

        void storeDownloadChunk(int index, byte[] ciphertext, long remainingPlaintext) {
            if (reference.originalSize() > CHUNK_BUDGET && index >= 3 && index < reference.chunkCount() - 1) return;
            long available = root.getParentFile().getUsableSpace();
            if (available - ciphertext.length > remainingPlaintext) storeChunk(index, ciphertext);
        }

        void primeFrom(AttachmentCrypto.PreparedAttachment attachment) throws IOException {
            int count = attachment.chunkCount();
            // Retain startup chunks and the end of the container when the original exceeds the cache budget.
            int limit = attachment.ciphertextSize() <= CHUNK_BUDGET ? count : Math.min(3, count);
            for (int index = 0; index < limit && isUsable() && !Thread.currentThread().isInterrupted(); index++) {
                storeChunk(index, attachment.readChunk(index));
            }
            if (limit < count && isUsable() && !Thread.currentThread().isInterrupted()) {
                storeChunk(count - 1, attachment.readChunk(count - 1));
            }
        }

        void discardChunk(int index) {
            synchronized (VideoAttachmentCache.this) {
                if (isUsable()) chunks.delete(chunk(index));
            }
        }

        public boolean hasCompleteVideo() {
            synchronized (VideoAttachmentCache.this) {
                if (!isUsable() || reference.chunkCount() > AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES) return false;
                for (int index = 0; index < reference.chunkCount(); index++) {
                    if (!hasChunk(index)) return false;
                }
                return reference.chunkCount() > 0;
            }
        }

        void discardLocalCopy() {
            maintenance.execute(() -> removeDirectory(directory));
        }

        private int chunkSize(int index) {
            if (index < 0 || index >= reference.chunkCount()) return 0;
            int plaintext = AttachmentCrypto.PLAINTEXT_CHUNK_BYTES;
            long remaining = reference.originalSize() - (long) index * plaintext;
            if (remaining <= 0) return 0;
            int overhead = AttachmentCrypto.MAX_CIPHERTEXT_CHUNK_BYTES - plaintext;
            return (int) Math.min(plaintext, remaining) + overhead;
        }

        private File chunk(int index) {
            return new File(directory, index + ".chunk");
        }

        private byte[] associatedData(String purpose) {
            return (directory.getName() + "/" + purpose).getBytes(StandardCharsets.UTF_8);
        }
    }

    private synchronized byte[] readProtected(Entry entry, String purpose, int maximum) {
        File file = new File(entry.directory, purpose);
        byte[] record = readFile(entry, file, maximum + IV_BYTES + TAG_BITS / 8, metadata);
        if (record == null || record.length <= IV_BYTES + TAG_BITS / 8) return null;
        try {
            SecretKey key = keyFor(entry.account, false);
            if (key == null) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, record, 0, IV_BYTES));
            cipher.updateAAD(entry.associatedData(purpose));
            return cipher.doFinal(record, IV_BYTES, record.length - IV_BYTES);
        } catch (Exception invalid) {
            metadata.delete(file);
            return null;
        }
    }

    private synchronized void writeProtected(Entry entry, String purpose, byte[] plaintext) {
        if (!entry.isUsable()) return;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keyFor(entry.account, true));
            cipher.updateAAD(entry.associatedData(purpose));
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES) return;
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] record = ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
            writeFile(entry, new File(entry.directory, purpose), record, metadata);
        } catch (Exception unavailable) {
            // A missing local cache never blocks ordinary download or playback.
        }
    }

    private SecretKey keyFor(UUID account, boolean create) throws Exception {
        SecretKey key = keys.get(account);
        if (key != null) return key;
        String alias = keyAlias(account);
        KeyStore store = keyStore();
        if (store.containsAlias(alias)) {
            key = (SecretKey) store.getKey(alias, null);
        } else if (create) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            key = generator.generateKey();
        }
        if (key != null) keys.put(account, key);
        return key;
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        return store;
    }

    private static String keyAlias(UUID account) {
        return "chat-video-cache-v1-" + account;
    }

    private synchronized byte[] readFile(Entry entry, File file, int maximum, Bucket bucket) {
        if (!entry.isUsable() || file.length() <= 0 || file.length() > maximum) return null;
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            if (!entry.isUsable() || bytes.length > maximum) return null;
            file.setLastModified(System.currentTimeMillis());
            if (indexed) bucket.remember(file);
            return bytes;
        } catch (IOException | RuntimeException missing) {
            return null;
        }
    }

    private synchronized void writeFile(Entry entry, File file, byte[] bytes, Bucket bucket) {
        if (!entry.isUsable() || bytes.length > bucket.limit) return;
        if (!entry.directory.isDirectory() && !entry.directory.mkdirs() && !entry.directory.isDirectory()) return;
        if (!indexed) indexFiles();
        AtomicFile destination = new AtomicFile(file);
        FileOutputStream stream = null;
        try {
            stream = destination.startWrite();
            stream.write(bytes);
            destination.finishWrite(stream);
            bucket.remember(file);
            bucket.trim();
        } catch (IOException | RuntimeException unavailable) {
            destination.failWrite(stream);
        }
    }

    private void indexFiles() {
        List<File> files = new ArrayList<>();
        collectFiles(root, files);
        files.sort(Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            String name = file.getName();
            if (name.endsWith(".chunk")) chunks.remember(file);
            else if (name.equals("poster") || name.equals("verified")) metadata.remember(file);
            else if (name.endsWith(".new")) file.delete();
        }
        chunks.trim();
        metadata.trim();
        indexed = true;
    }

    private synchronized void removeDirectory(File directory) {
        chunks.removeDirectory(directory);
        metadata.removeDirectory(directory);
        deleteTree(directory);
    }

    private static void collectFiles(File item, List<File> result) {
        File[] children = item.listFiles();
        if (children != null) {
            for (File child : children) collectFiles(child, result);
        } else if (item.isFile()) {
            result.add(item);
        }
    }

    private static void deleteTree(File item) {
        File[] children = item.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        item.delete();
    }

    private static final class Bucket {
        final long limit;
        final LinkedHashMap<File, Long> files = new LinkedHashMap<>(16, 0.75f, true);
        long total;

        Bucket(long limit) {
            this.limit = limit;
        }

        void remember(File file) {
            long size = file.length();
            Long previous = files.put(file, size);
            total += size - (previous == null ? 0 : previous);
        }

        void delete(File file) {
            if (!file.delete() && file.exists()) return;
            Long size = files.remove(file);
            if (size != null) total -= size;
        }

        void removeDirectory(File directory) {
            files.entrySet().removeIf(entry -> {
                if (!entry.getKey().toPath().startsWith(directory.toPath())) return false;
                total -= entry.getValue();
                return true;
            });
        }

        void trim() {
            var entries = files.entrySet().iterator();
            while (total > limit && entries.hasNext()) {
                Map.Entry<File, Long> oldest = entries.next();
                File file = oldest.getKey();
                if (file.delete() || !file.exists()) {
                    total -= oldest.getValue();
                    entries.remove();
                    file.getParentFile().delete();
                }
            }
        }
    }
}
