package com.chatapp.android.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The chat wire format. The caller supplies the conversation key and a reserved payload nonce. */
public final class MessageCrypto {
    public static final int AES_KEY_BYTES = 16;
    public static final int GCM_NONCE_BYTES = 12;
    public static final int GCM_TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] PAYLOAD = utf8("chatapp|payload");

    private MessageCrypto() {}

    public static byte[] directKey(byte[] secret, byte[] salt, UUID conversationId, UUID keyId,
            UUID ownId, byte[] ownSpki, UUID peerId, byte[] peerSpki) throws GeneralSecurityException {
        if (secret.length != 32 || salt.length != 32 || ownId.equals(peerId)
                || MessageDigest.isEqual(ownSpki, peerSpki)) {
            throw new GeneralSecurityException("Invalid direct key context.");
        }
        boolean ownFirst = ownId.toString().compareTo(peerId.toString()) < 0;
        byte[] label = utf8("chatapp|direct-content-key");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer info = ByteBuffer.allocate(label.length + 2 * 16 + 2 * (16 + 32)).put(label);
        putUuid(info, conversationId);
        putUuid(info, keyId);
        putUuid(info, ownFirst ? ownId : peerId);
        info.put(digest.digest(ownFirst ? ownSpki : peerSpki));
        putUuid(info, ownFirst ? peerId : ownId);
        info.put(digest.digest(ownFirst ? peerSpki : ownSpki));
        return HkdfSha256.derive(secret, salt, info.array(), AES_KEY_BYTES);
    }

    public static byte[] newConversationKey() {
        return randomBytes(AES_KEY_BYTES);
    }

    public static List<String> newNonces(int count) {
        Set<String> seen = new HashSet<>();
        List<String> nonces = new ArrayList<>(count);
        while (nonces.size() < count) {
            String nonce = Base64Url.encode(randomBytes(GCM_NONCE_BYTES));
            if (seen.add(nonce)) nonces.add(nonce);
        }
        return List.copyOf(nonces);
    }

    public static EncryptedPacket encrypt(UUID conversationId, UUID keyId,
            UUID senderDeviceId, UUID clientMessageId, UUID attachmentId, String plaintext,
            String nonce, byte[] key) throws GeneralSecurityException {
        return encrypt(conversationId, keyId, senderDeviceId, clientMessageId, attachmentId, plaintext,
                nonce, key, null, null);
    }

    public static EncryptedPacket encrypt(UUID conversationId, UUID keyId,
            UUID senderDeviceId, UUID clientMessageId, UUID attachmentId, String plaintext,
            String nonce, byte[] key, String contextNonce, String context) throws GeneralSecurityException {
        if (plaintext == null || plaintext.isEmpty()) throw new GeneralSecurityException("Empty payload.");
        if ((contextNonce == null) != (context == null)) throw new GeneralSecurityException("Incomplete message context.");
        byte[] aad = messageAad(conversationId, keyId, senderDeviceId, clientMessageId, attachmentId);
        byte[] ciphertext = aesGcmEncrypt(key, Base64Url.decode(nonce), aad, utf8(plaintext));
        String contextCiphertext = null;
        if (context != null) {
            byte[] contextBytes = utf8(context);
            if (contextNonce.equals(nonce) || contextBytes.length > 8176) {
                throw new GeneralSecurityException("Invalid message context.");
            }
            contextCiphertext = Base64Url.encode(aesGcmEncrypt(key, Base64Url.decode(contextNonce),
                    contextAad(conversationId, keyId, senderDeviceId, clientMessageId, nonce), contextBytes));
        }
        return new EncryptedPacket(clientMessageId, keyId,
                attachmentId == null ? "TEXT" : "ATTACHMENT", nonce, Base64Url.encode(ciphertext),
                contextNonce, contextCiphertext);
    }

    public static String decrypt(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, String packetKind, List<UUID> attachments, String nonce, String ciphertext,
            byte[] key) throws GeneralSecurityException {
        UUID attachmentId;
        if ("TEXT".equals(packetKind) && attachments.isEmpty()) attachmentId = null;
        else if ("ATTACHMENT".equals(packetKind) && attachments.size() == 1) attachmentId = attachments.get(0);
        else throw new GeneralSecurityException("Invalid message kind or attachment reference.");
        byte[] aad = messageAad(conversationId, keyId, senderDeviceId, clientMessageId, attachmentId);
        return new String(aesGcmDecrypt(key, Base64Url.decode(nonce), aad, Base64Url.decode(ciphertext)),
                StandardCharsets.UTF_8);
    }

    private static byte[] messageAad(UUID conversationId, UUID keyId,
            UUID senderDeviceId, UUID clientMessageId, UUID attachmentId) {
        ByteBuffer aad = payloadAad(attachmentId == null ? 1 : 2, conversationId, keyId,
                senderDeviceId, attachmentId == null ? 16 : 32);
        putUuid(aad, clientMessageId);
        if (attachmentId != null) putUuid(aad, attachmentId);
        return aad.array();
    }

    public static byte[] fileChunkAad(UUID conversationId, UUID keyId,
            UUID senderDeviceId, UUID attachmentId, int chunkIndex) {
        ByteBuffer aad = payloadAad(3, conversationId, keyId, senderDeviceId, 20);
        putUuid(aad, attachmentId);
        return aad.putInt(chunkIndex).array();
    }

    public static String decryptContext(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, String nonce, String contextNonce, String contextCiphertext, byte[] key)
            throws GeneralSecurityException {
        byte[] decoded = aesGcmDecrypt(key, Base64Url.decode(contextNonce),
                contextAad(conversationId, keyId, senderDeviceId, clientMessageId, nonce),
                Base64Url.decode(contextCiphertext));
        return new String(decoded, StandardCharsets.UTF_8);
    }

    private static byte[] contextAad(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, String nonce) {
        ByteBuffer aad = payloadAad(4, conversationId, keyId, senderDeviceId, 16 + GCM_NONCE_BYTES);
        putUuid(aad, clientMessageId);
        return aad.put(Base64Url.decode(nonce)).array();
    }

    public static String encryptReaction(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, UUID messageId, int reaction, String nonce, byte[] key)
            throws GeneralSecurityException {
        if (reaction < 0 || reaction > 6) throw new GeneralSecurityException("Invalid reaction.");
        return Base64Url.encode(aesGcmEncrypt(key, Base64Url.decode(nonce),
                reactionAad(conversationId, keyId, senderDeviceId, clientMessageId, messageId),
                new byte[] {(byte) reaction}));
    }

    public static int decryptReaction(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, UUID messageId, String nonce, String ciphertext, byte[] key)
            throws GeneralSecurityException {
        byte[] decoded = aesGcmDecrypt(key, Base64Url.decode(nonce),
                reactionAad(conversationId, keyId, senderDeviceId, clientMessageId, messageId),
                Base64Url.decode(ciphertext));
        if (decoded.length != 1 || decoded[0] < 0 || decoded[0] > 6) {
            throw new GeneralSecurityException("Invalid reaction.");
        }
        return decoded[0];
    }

    private static byte[] reactionAad(UUID conversationId, UUID keyId, UUID senderDeviceId,
            UUID clientMessageId, UUID messageId) {
        ByteBuffer aad = payloadAad(5, conversationId, keyId, senderDeviceId, 32);
        putUuid(aad, clientMessageId);
        putUuid(aad, messageId);
        return aad.array();
    }

    private static ByteBuffer payloadAad(int kind, UUID conversationId, UUID keyId,
            UUID senderDeviceId, int extraLength) {
        ByteBuffer result = ByteBuffer.allocate(PAYLOAD.length + 1 + 3 * 16 + extraLength);
        result.put(PAYLOAD).put((byte) kind);
        putUuid(result, conversationId);
        putUuid(result, keyId);

        putUuid(result, senderDeviceId);
        return result;
    }

    public static List<KeyEnvelope> wrapGroupKey(byte[] key, DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity sender, UUID conversationId, UUID keyId,
            Collection<RecipientDevice> recipients) throws GeneralSecurityException {
        if (key.length != AES_KEY_BYTES) throw new GeneralSecurityException("Invalid group key.");
        List<KeyEnvelope> envelopes = new ArrayList<>(recipients.size());
        Set<UUID> seen = new HashSet<>();
        for (RecipientDevice recipient : recipients) {
            if (!seen.add(recipient.deviceId())) throw new GeneralSecurityException("Duplicate group recipient.");
            byte[] salt = randomBytes(32);
            byte[] nonce = randomBytes(GCM_NONCE_BYTES);
            byte[] context = groupContext(conversationId, keyId, sender.deviceId(), recipient.deviceId());
            byte[] wrap = groupWrappingKey(identities, sender.deviceId(), recipient.agreementPublicKey(), salt, context);
            try {
                envelopes.add(new KeyEnvelope(recipient.deviceId(), Base64Url.encode(salt), Base64Url.encode(nonce),
                        Base64Url.encode(aesGcmEncrypt(wrap, nonce, context, key))));
            } finally {
                Arrays.fill(wrap, (byte) 0);
            }
        }
        return List.copyOf(envelopes);
    }

    public static byte[] unwrapGroupKey(DeviceIdentityManager identities, UUID recipientId,
            RecipientDevice sender, UUID conversationId, UUID keyId,
            KeyEnvelope envelope) throws GeneralSecurityException {
        if (!recipientId.equals(envelope.recipientDeviceId())) throw new GeneralSecurityException("Wrong recipient.");
        byte[] salt = Base64Url.decode(envelope.hkdfSalt());
        if (salt.length != 32) throw new GeneralSecurityException("Invalid group envelope salt.");
        byte[] context = groupContext(conversationId, keyId, sender.deviceId(), recipientId);
        byte[] wrap = groupWrappingKey(identities, recipientId, sender.agreementPublicKey(), salt, context);
        try {
            byte[] key = aesGcmDecrypt(wrap, Base64Url.decode(envelope.nonce()), context,
                    Base64Url.decode(envelope.encryptedContentKey()));
            if (key.length != AES_KEY_BYTES) {
                Arrays.fill(key, (byte) 0);
                throw new GeneralSecurityException("Invalid unwrapped group key.");
            }
            return key;
        } finally {
            Arrays.fill(wrap, (byte) 0);
        }
    }

    private static byte[] groupWrappingKey(DeviceIdentityManager identities, UUID localDevice, byte[] peerPublic,
            byte[] salt, byte[] context) throws GeneralSecurityException {
        byte[] secret = identities.deriveSharedSecret(localDevice, peerPublic);
        try {
            return HkdfSha256.derive(secret, salt, context, AES_KEY_BYTES);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static byte[] groupContext(UUID conversationId, UUID keyId, UUID sender, UUID recipient) {
        byte[] label = utf8("chatapp|group-envelope");
        ByteBuffer buffer = ByteBuffer.allocate(label.length + 4 * 16).put(label);
        putUuid(buffer, conversationId);
        putUuid(buffer, keyId);

        putUuid(buffer, sender);
        putUuid(buffer, recipient);
        return buffer.array();
    }

    public static PublicKey decodeEcPublicKey(byte[] encoded) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
    }

    public static byte[] aesGcmEncrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        return crypt(Cipher.ENCRYPT_MODE, key, nonce, aad, plaintext);
    }

    public static byte[] aesGcmDecrypt(byte[] key, byte[] nonce, byte[] aad, byte[] ciphertext)
            throws GeneralSecurityException {
        return crypt(Cipher.DECRYPT_MODE, key, nonce, aad, ciphertext);
    }

    private static byte[] crypt(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] data)
            throws GeneralSecurityException {
        if (key == null || key.length != AES_KEY_BYTES || nonce.length != GCM_NONCE_BYTES) {
            throw new GeneralSecurityException("Invalid AES-GCM key or nonce.");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(data);
    }

    private static void putUuid(ByteBuffer output, UUID uuid) {
        output.putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    public record RecipientDevice(UUID deviceId, byte[] agreementPublicKey) {
        public RecipientDevice { agreementPublicKey = agreementPublicKey.clone(); }
        @Override public byte[] agreementPublicKey() { return agreementPublicKey.clone(); }
    }

    public record KeyEnvelope(UUID recipientDeviceId, String hkdfSalt, String nonce, String encryptedContentKey) {}

    public record EncryptedPacket(UUID clientMessageId, UUID keyId, String packetKind,
            String nonce, String ciphertext, String contextNonce, String contextCiphertext) {
        public EncryptedPacket(UUID clientMessageId, UUID keyId, String packetKind, String nonce, String ciphertext) {
            this(clientMessageId, keyId, packetKind, nonce, ciphertext, null, null);
        }
    }
}
