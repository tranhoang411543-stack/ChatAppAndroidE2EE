package com.chatapp.android.storage;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.model.Models;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;

/** Supplies verified source bytes directly to the destination encryptor. */
public final class ForwardAttachmentSource extends InputStream {
    static final class ReadFailure extends IOException {
        ReadFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final UUID conversationId;
    private final Models.AttachmentReference attachment;
    private final byte[] key;
    private final VideoAttachmentCache.Entry disk;
    private final VerifiedVideoSource.FetchChunk fetch;
    private final IntConsumer progress;
    private final MessageDigest aggregate;
    private final byte[] expectedDigest;
    private final List<String> chunkHashes;
    private final Object reader = new Object();
    private final Object state = new Object();
    private CompletableFuture<byte[]> pending;
    private byte[] plaintext = new byte[0];
    private int offset;
    private int nextChunk;
    private long length;
    private boolean complete;
    private boolean closed;

    ForwardAttachmentSource(UUID conversationId, Models.AttachmentReference attachment, byte[] key,
            VideoAttachmentCache.Entry disk, VerifiedVideoSource.FetchChunk fetch, IntConsumer progress)
            throws GeneralSecurityException {
        this.conversationId = conversationId;
        this.attachment = attachment;
        this.key = key;
        this.disk = disk;
        this.fetch = fetch;
        this.progress = progress;
        this.aggregate = MessageDigest.getInstance("SHA-256");
        this.expectedDigest = Base64Url.decode(attachment.ciphertextSha256());
        Models.AttachmentReference known = disk == null ? null : disk.playbackReference();
        this.chunkHashes = known == null ? List.of() : known.chunkSha256();
    }

    Models.VideoPoster poster() {
        if (attachment.videoPoster() != null) return attachment.videoPoster();
        return disk == null ? null : disk.readPoster();
    }

    @Override public int read() throws IOException {
        byte[] value = new byte[1];
        return read(value, 0, value.length) < 0 ? -1 : Byte.toUnsignedInt(value[0]);
    }

    @Override public int read(byte[] output, int start, int count) throws IOException {
        if (start < 0 || count < 0 || start > output.length - count) throw new IndexOutOfBoundsException();
        if (count == 0) return 0;
        synchronized (reader) {
            synchronized (state) {
                requireOpen();
                if (offset < plaintext.length) return copy(output, start, count);
                if (complete) return -1;
            }
            readNextChunk();
            synchronized (state) {
                requireOpen();
                return copy(output, start, count);
            }
        }
    }

    private int copy(byte[] output, int start, int count) {
        int copied = Math.min(count, plaintext.length - offset);
        System.arraycopy(plaintext, offset, output, start, copied);
        offset += copied;
        if (offset == plaintext.length) Arrays.fill(plaintext, (byte) 0);
        return copied;
    }

    private void readNextChunk() throws IOException {
        try {
            byte[] wire = null;
            if (!chunkHashes.isEmpty()) {
                wire = disk.readChunk(nextChunk);
                if (wire != null && !chunkHashes.get(nextChunk).equals(
                        Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(wire)))) {
                    disk.discardChunk(nextChunk);
                    wire = null;
                }
            }
            if (wire == null) wire = fetchChunk();
            if (wire == null || wire.length > AttachmentCrypto.MAX_CIPHERTEXT_CHUNK_BYTES) {
                throw new GeneralSecurityException();
            }
            synchronized (state) {
                requireOpen();
                aggregate.update(wire);
                byte[] decoded = AttachmentCrypto.decryptChunk(key, conversationId, attachment.keyId(),
                        attachment.senderDeviceId(), attachment.attachmentId(), nextChunk, wire);
                length += decoded.length;
                nextChunk++;
                complete = nextChunk == attachment.chunkCount();
                if (length > attachment.originalSize()
                        || (complete && (length != attachment.originalSize()
                        || !MessageDigest.isEqual(expectedDigest, aggregate.digest())))) {
                    Arrays.fill(decoded, (byte) 0);
                    throw new GeneralSecurityException();
                }
                plaintext = decoded;
                offset = 0;
            }
            progress.accept((int) (100L * nextChunk / attachment.chunkCount()));
        } catch (GeneralSecurityException invalid) {
            close();
            throw new ReadFailure("Tệp gốc không vượt qua kiểm tra toàn vẹn.", invalid);
        }
    }

    private byte[] fetchChunk() throws IOException {
        CompletableFuture<byte[]> request;
        synchronized (state) {
            requireOpen();
            try {
                request = fetch.fetch(nextChunk);
            } catch (RuntimeException unavailable) {
                throw new ReadFailure("Không thể tải tệp gốc để chuyển tiếp.", unavailable);
            }
            pending = request;
        }
        try {
            return request.get(45, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Attachment forwarding was interrupted.");
        } catch (ExecutionException failed) {
            throw new ReadFailure("Không thể tải tệp gốc để chuyển tiếp.", failed.getCause());
        } catch (TimeoutException | CancellationException failed) {
            throw new ReadFailure("Không thể tải tệp gốc để chuyển tiếp.", failed);
        } finally {
            request.cancel(false);
            synchronized (state) { pending = null; }
        }
    }

    private void requireOpen() throws IOException {
        if (closed) throw new IOException("Attachment source is closed.");
        if (disk != null && !disk.isUsable()) {
            throw new ReadFailure("Tệp gốc không còn khả dụng.", null);
        }
    }

    @Override public void close() {
        synchronized (state) {
            closed = true;
            if (pending != null) pending.cancel(false);
            Arrays.fill(key, (byte) 0);
            Arrays.fill(plaintext, (byte) 0);
        }
    }
}
