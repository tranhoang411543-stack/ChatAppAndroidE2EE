package com.chatapp.android.storage;

import android.content.Context;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;

import java.io.File;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

public final class ForwardAttachmentInstrumentation {
    private ForwardAttachmentInstrumentation() { }

    public static void verify(Context context, File original, UUID sourceConversation, Models.AttachmentReference reference,
            byte[] sourceKey, List<byte[]> chunks) throws Exception {
        UUID group = UUID.randomUUID();
        UUID groupKey = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID attachment = UUID.randomUUID();
        byte[] destinationKey = MessageCrypto.newConversationKey();
        List<String> nonces = MessageCrypto.newNonces(reference.chunkCount());
        AtomicInteger progress = new AtomicInteger();
        AttachmentCrypto.PreparedAttachment forwarded = null;
        try (ForwardAttachmentSource source = open(sourceConversation, reference, sourceKey, chunks, progress)) {
            forwarded = AttachmentCrypto.encryptChunked(context, source, reference.name(), reference.mimeType(),
                    group, groupKey, device, attachment, nonces::get, destinationKey);
            require(progress.get() == 100 && forwarded.originalSize() == original.length(),
                    "Forwarding did not consume the complete source.");
            try (RandomAccessFile file = new RandomAccessFile(original, "r")) {
                for (int index = 0; index < forwarded.chunkCount(); index++) {
                    byte[] bytes = AttachmentCrypto.decryptChunk(destinationKey, group, groupKey, device,
                            attachment, index, forwarded.readChunk(index));
                    byte[] expected = new byte[bytes.length];
                    file.readFully(expected);
                    require(Arrays.equals(expected, bytes), "The forwarded video differs from the original.");
                }
                require(file.read() == -1, "The forwarded video is missing its tail.");
            }

            String wrongDigest = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(new byte[] {1}));
            Models.AttachmentReference invalid = new Models.AttachmentReference(reference.attachmentId(),
                    reference.keyId(), reference.senderDeviceId(), reference.name(), reference.mimeType(),
                    reference.originalSize(), reference.chunkCount(), wrongDigest);
            UUID rejectedAttachment = UUID.randomUUID();
            List<String> rejectedNonces = MessageCrypto.newNonces(reference.chunkCount());
            try (ForwardAttachmentSource invalidSource = open(sourceConversation, invalid, sourceKey, chunks, progress)) {
                try {
                    AttachmentCrypto.PreparedAttachment rejected = AttachmentCrypto.encryptChunked(context, invalidSource,
                            reference.name(), reference.mimeType(), group, groupKey, device, rejectedAttachment,
                            rejectedNonces::get, destinationKey);
                    rejected.discardCiphertext();
                    throw new AssertionError("Forwarding accepted an incorrect aggregate digest.");
                } catch (ForwardAttachmentSource.ReadFailure expected) {
                    File temporaryRoot = new File(context.getCacheDir(), "chat-attachment-upload");
                    require(!new File(temporaryRoot, rejectedAttachment.toString()).exists(),
                            "A rejected forward left its staged ciphertext.");
                }
            }
        } finally {
            if (forwarded != null) forwarded.discardCiphertext();
            Arrays.fill(destinationKey, (byte) 0);
        }
    }

    private static ForwardAttachmentSource open(UUID conversation, Models.AttachmentReference reference,
            byte[] key, List<byte[]> chunks, AtomicInteger progress) throws Exception {
        return new ForwardAttachmentSource(conversation, reference, key.clone(), null,
                index -> CompletableFuture.completedFuture(chunks.get(index)), progress::set);
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
