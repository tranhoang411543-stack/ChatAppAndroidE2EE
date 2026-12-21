package com.chatapp.android.storage;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

public final class VideoCacheInstrumentation {
    private VideoCacheInstrumentation() { }

    public static void verify(Context context, File fixture, UUID conversation, Models.AttachmentReference reference,
            byte[] key, List<byte[]> ciphertext) throws Exception {
        Session owner = session();
        Session anotherAccount = session();
        UUID message = UUID.randomUUID();
        UUID anotherMessage = UUID.randomUUID();
        VideoAttachmentCache cache = VideoAttachmentCache.get(context);
        Models.AttachmentReference legacy = reference.withChunkSha256(List.of());
        VideoAttachmentCache.Entry initial = cache.entry(owner, conversation, message, legacy);
        try {
            Models.VideoPoster poster = VideoPosters.extract(context, Uri.fromFile(fixture));
            require(poster != null && poster.durationMs() > 60_000, "The sent poster lost the video duration.");
            Models.VideoPoster transmitted = VideoPosters.fromJson(VideoPosters.toJson(poster));
            try {
                Bitmap frame = VideoPosters.decode(transmitted);
                require(frame != null && frame.getWidth() <= 256 && frame.getHeight() <= 256,
                        "The packed poster did not reproduce a bounded thumbnail.");
                frame.recycle();
            } catch (RuntimeException invalid) {
                throw new AssertionError("The transmitted poster did not decode.", invalid);
            }
            initial.storePoster(transmitted);
            for (int index = 0; index < ciphertext.size(); index++) {
                initial.storeChunk(index, ciphertext.get(index));
            }
            require(initial.playbackReference() == null, "Legacy chunks became playable before full-hash verification.");
            initial.storeVerifiedHashes(reference.chunkSha256());

            VideoAttachmentCache.Entry opened = cache.entry(owner, conversation, message, legacy);
            Models.AttachmentReference pinned = opened.playbackReference();
            require(pinned != null && pinned.chunkSha256().equals(reference.chunkSha256()) && opened.hasCompleteVideo(),
                    "The cache did not reload the verified legacy layout.");
            require(poster.equals(opened.readPoster()), "The cache did not reload poster and duration.");
            VideoAttachmentCache.Entry isolated = cache.entry(anotherAccount, conversation, message, legacy);
            require(isolated.playbackReference() == null && isolated.readPoster() == null && !isolated.hasCompleteVideo(),
                    "Cache data crossed an account boundary.");
            VideoAttachmentCache.Entry anotherConversation = cache.entry(owner, UUID.randomUUID(), message, legacy);
            require(anotherConversation.playbackReference() == null && anotherConversation.readPoster() == null,
                    "Cache data crossed a conversation boundary.");

            byte[] expected = AttachmentCrypto.decryptChunk(key, conversation, reference.keyId(), reference.senderDeviceId(),
                    reference.attachmentId(), 0, ciphertext.get(0));
            AtomicInteger requests = new AtomicInteger();
            try (VerifiedVideoSource source = new VerifiedVideoSource(conversation, pinned, key.clone(), index -> {
                requests.incrementAndGet();
                return CompletableFuture.completedFuture(ciphertext.get(index));
            }, opened, false)) {
                byte[] actual = new byte[64];
                require(source.readAt(0, actual, 0, actual.length) == actual.length
                                && Arrays.equals(actual, Arrays.copyOf(expected, actual.length)) && requests.get() == 0,
                        "Previously verified video bytes were downloaded again or differed from the original.");
            } finally {
                Arrays.fill(expected, (byte) 0);
            }

            byte[] damaged = ciphertext.get(0).clone();
            damaged[damaged.length - 1] ^= 1;
            opened.storeChunk(0, damaged);
            try (VerifiedVideoSource source = new VerifiedVideoSource(conversation, pinned, key.clone(), index -> {
                requests.incrementAndGet();
                return CompletableFuture.completedFuture(ciphertext.get(index));
            }, opened, false)) {
                require(source.readAt(0, new byte[32], 0, 32) == 32 && requests.get() == 1,
                        "A corrupted disk chunk did not trigger a verified network refill.");
                require(Arrays.equals(opened.readChunk(0), ciphertext.get(0)), "The bad cache file survived refill.");
                cache.forgetMessage(owner.userId(), owner.deviceId(), conversation, message);
                try {
                    source.readAt(0, new byte[32], 0, 32);
                    throw new AssertionError("A recalled video remained readable from RAM.");
                } catch (IOException revoked) {
                    require(!opened.isUsable() && opened.readPoster() == null, "The recalled local copy remained accessible.");
                }
            }

            VideoAttachmentCache.Entry beforeLogout = cache.entry(owner, conversation, anotherMessage, reference);
            beforeLogout.storePoster(poster);
            cache.clearAccount(owner.userId());
            require(!beforeLogout.isUsable() && beforeLogout.readPoster() == null,
                    "An old cache handle stayed valid after logout.");
            long deadline = System.nanoTime() + 5_000_000_000L;
            VideoAttachmentCache.Entry afterLogout = cache.entry(owner, conversation, anotherMessage, reference);
            while (!afterLogout.isUsable() && System.nanoTime() < deadline) Thread.sleep(25);
            require(afterLogout.isUsable() && afterLogout.readPoster() == null,
                    "Logout did not remove the persisted video data.");
        } finally {
            cache.clearAccount(owner.userId());
            cache.clearAccount(anotherAccount.userId());
        }
    }

    private static Session session() {
        return new Session(UUID.randomUUID(), UUID.randomUUID(), "", Instant.MAX, "", Instant.MAX);
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
