package com.chatapp.android.storage;

import android.media.MediaDataSource;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.model.Models;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Random-access playback over chunks pinned by authenticated or previously verified digests. */
public final class VerifiedVideoSource extends MediaDataSource {
    private static final int CHUNK_BYTES = AttachmentCrypto.PLAINTEXT_CHUNK_BYTES;
    private static final int CACHE_CHUNKS = 3;
    private static final int READ_AHEAD_BYTES = 128 * 1024;

    @FunctionalInterface
    public interface FetchChunk {
        CompletableFuture<byte[]> fetch(int index);
    }

    private final UUID conversationId;
    private final Models.AttachmentReference reference;
    private final byte[] key;
    private final byte[][] digests;
    private final FetchChunk fetch;
    private final VideoAttachmentCache.Entry disk;
    private final boolean readAhead;
    private final Object reads = new Object();
    private final Object state = new Object();
    private final LinkedHashMap<Integer, byte[]> cache = new LinkedHashMap<>(4, 0.75f, true);
    private CompletableFuture<byte[]> pending;
    private CompletableFuture<byte[]> prefetched;
    private int prefetchedIndex = -1;
    private boolean closed;

    public static boolean canRead(Models.AttachmentReference reference) {
        return reference.originalSize() > 0 && reference.chunkCount() > 0
                && reference.chunkCount() <= AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES
                && reference.chunkCount() == reference.chunkSha256().size()
                && reference.chunkCount() == 1 + (reference.originalSize() - 1) / CHUNK_BYTES;
    }

    /** The source owns and clears the key after successful construction. */
    public VerifiedVideoSource(UUID conversationId, Models.AttachmentReference reference, byte[] key,
            FetchChunk fetch) throws IOException {
        this(conversationId, reference, key, fetch, null, false);
    }

    public VerifiedVideoSource(UUID conversationId, Models.AttachmentReference reference, byte[] key,
            FetchChunk fetch, VideoAttachmentCache.Entry disk, boolean readAhead) throws IOException {
        if (!canRead(reference)) throw new IOException("Invalid attachment chunk layout.");
        this.conversationId = conversationId;
        this.reference = reference;
        this.fetch = fetch;
        this.disk = disk;
        this.readAhead = readAhead;
        digests = new byte[reference.chunkCount()][];
        try {
            for (int i = 0; i < digests.length; i++) {
                String hash = reference.chunkSha256().get(i);
                if (hash.length() != 43) throw new IOException("Invalid attachment chunk digest.");
                digests[i] = Base64Url.decode(hash);
                if (digests[i].length != 32) throw new IOException("Invalid attachment chunk digest.");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid attachment chunk digest.", invalid);
        }
        this.key = key;
    }

    @Override public long getSize() { return reference.originalSize(); }

    @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (position < 0 || offset < 0 || size < 0 || offset > buffer.length - size) throw new IOException("Invalid video read.");
        if (size == 0) return 0;
        if (position >= getSize()) return -1;
        int requested = (int) Math.min(size, getSize() - position);
        synchronized (reads) {
            int copied = 0;
            while (copied < requested) {
                long at = position + copied;
                int index = (int) (at / CHUNK_BYTES);
                int withinChunk = (int) (at % CHUNK_BYTES);
                int count = Math.min(requested - copied, CHUNK_BYTES - withinChunk);
                copyChunk(index, withinChunk, buffer, offset + copied, count);
                copied += count;
            }
            return copied;
        }
    }

    private void copyChunk(int index, int withinChunk, byte[] buffer, int offset, int count) throws IOException {
        int expected = (int) Math.min(CHUNK_BYTES, getSize() - (long) index * CHUNK_BYTES);
        synchronized (state) {
            requireOpen();
            byte[] cached = cache.get(index);
            if (cached != null) {
                System.arraycopy(cached, withinChunk, buffer, offset, count);
                if (expected - withinChunk - count <= READ_AHEAD_BYTES) prefetchNext(index + 1);
                return;
            }
        }

        try {
            byte[] wire = disk == null ? null : disk.readChunk(index);
            boolean diskHit = matchesChunk(index, expected, wire);
            if (!diskHit) {
                if (wire != null) disk.discardChunk(index);
                wire = requestChunk(index);
                if (!matchesChunk(index, expected, wire)) throw new IOException("Attachment chunk verification failed.");
            }
            synchronized (state) {
                requireOpen();
                byte[] decoded = AttachmentCrypto.decryptChunk(key, conversationId, reference.keyId(),
                        reference.senderDeviceId(), reference.attachmentId(), index, wire);
                if (decoded.length != expected) {
                    Arrays.fill(decoded, (byte) 0);
                    throw new IOException("Invalid decoded chunk length.");
                }
                cache.put(index, decoded);
                if (cache.size() > CACHE_CHUNKS) {
                    Map.Entry<Integer, byte[]> oldest = cache.entrySet().iterator().next();
                    Arrays.fill(oldest.getValue(), (byte) 0);
                    cache.remove(oldest.getKey());
                }
                System.arraycopy(decoded, withinChunk, buffer, offset, count);
                if (expected - withinChunk - count <= READ_AHEAD_BYTES) prefetchNext(index + 1);
            }
            if (disk != null && !diskHit) disk.storeChunk(index, wire);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Video read was interrupted.", interrupted);
        } catch (ExecutionException | TimeoutException | CancellationException | GeneralSecurityException failure) {
            throw new IOException("Could not read the video chunk.", failure);
        }
    }

    private boolean matchesChunk(int index, int expected, byte[] wire) throws GeneralSecurityException {
        return wire != null && wire.length == expected + AttachmentCrypto.MAX_CIPHERTEXT_CHUNK_BYTES - CHUNK_BYTES
                && MessageDigest.isEqual(digests[index], MessageDigest.getInstance("SHA-256").digest(wire));
    }

    private byte[] requestChunk(int index)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<byte[]> request;
        synchronized (state) {
            requireOpen();
            try {
                if (prefetchedIndex == index && prefetched != null && !prefetched.isCompletedExceptionally()) {
                    request = prefetched;
                    prefetched = null;
                    prefetchedIndex = -1;
                } else {
                    clearPrefetch();
                    request = fetch.fetch(index);
                }
            } catch (RuntimeException unavailable) {
                throw new IOException("Could not request the video chunk.", unavailable);
            }
            pending = request;
        }
        try {
            return request.get(45, TimeUnit.SECONDS);
        } finally {
            request.cancel(false);
            synchronized (state) { pending = null; }
        }
    }

    private void prefetchNext(int index) {
        if (!readAhead || index >= digests.length || prefetchedIndex == index
                || cache.containsKey(index) || (disk != null && disk.hasChunk(index))) return;
        clearPrefetch();
        try {
            prefetched = fetch.fetch(index);
            prefetchedIndex = index;
        } catch (RuntimeException ignored) {
            // Playback can request this chunk when it is needed.
        }
    }

    private void clearPrefetch() {
        if (prefetched != null) prefetched.cancel(false);
        prefetched = null;
        prefetchedIndex = -1;
    }

    private void requireOpen() throws IOException {
        if (closed || (disk != null && !disk.isUsable())) throw new IOException("Video source is closed.");
    }

    @Override public void close() {
        synchronized (state) {
            if (closed) return;
            closed = true;
            if (pending != null) pending.cancel(false);
            clearPrefetch();
            cache.values().forEach(bytes -> Arrays.fill(bytes, (byte) 0));
            cache.clear();
            Arrays.fill(key, (byte) 0);
        }
    }
}
