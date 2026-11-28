package com.chatapp.android.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Wire-format cryptography for legacy envelopes, conversation-key protocol v2, and direct protocol v3.
 * It deliberately has no network or database access: callers supply keys from the backend.
 */
public final class MessageCrypto {
    public static final short PROTOCOL_VERSION = 2;
    public static final short LEGACY_PROTOCOL_VERSION = 1;
    public static final short DIRECT_PROTOCOL_VERSION = 3;
    public static final int AES_KEY_BYTES = 16; // AES-GCM-128, per project protocol.
    public static final int CONVERSATION_KEY_BYTES = 32;
    public static final int GCM_NONCE_BYTES = 12;
    public static final int GCM_TAG_BITS = 128;
    public static final int HKDF_SALT_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private MessageCrypto() {
    }

    public static EncryptedPacket encryptText(
            DeviceIdentityManager.DeviceIdentity sender,
            UUID conversationId,
            long membershipVersion,
            String plaintext,
            Collection<RecipientDevice> recipientDevices) throws GeneralSecurityException {
        return encryptUtf8Payload(sender, conversationId, membershipVersion, "TEXT", plaintext, recipientDevices);
    }

    public static EncryptedPacket encryptConversationPayload(
            UUID senderDeviceId,
            UUID conversationId,
            long membershipVersion,
            String packetKind,
            String plaintext,
            byte[] conversationKey) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is unavailable.");
        }
        if (plaintext == null || plaintext.trim().isEmpty()) {
            throw new GeneralSecurityException("An encrypted payload cannot be empty.");
        }
        if (!"TEXT".equals(packetKind) && !"ATTACHMENT".equals(packetKind)) {
            throw new GeneralSecurityException("Unsupported packet kind.");
        }
        UUID clientMessageId = UUID.randomUUID();
        byte[] contentKey = deriveMessageKey(conversationKey, conversationId, clientMessageId,
                membershipVersion, packetKind);
        byte[] messageNonce = randomBytes(GCM_NONCE_BYTES);
        try {
            byte[] ciphertext = aesGcmEncrypt(
                    contentKey,
                    messageNonce,
                    messageAadV2(conversationId, senderDeviceId, clientMessageId, membershipVersion, packetKind),
                    plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedPacket(
                    PROTOCOL_VERSION,
                    clientMessageId,
                    membershipVersion,
                    packetKind,
                    Base64Url.encode(messageNonce),
                    Base64Url.encode(ciphertext),
                    List.of());
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static String decryptConversationPayload(
            byte[] conversationKey,
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind,
            String nonce,
            String ciphertext) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is unavailable.");
        }
        byte[] contentKey = deriveMessageKey(conversationKey, conversationId, clientMessageId,
                membershipVersion, packetKind);
        try {
            byte[] plaintext = aesGcmDecrypt(
                    contentKey,
                    Base64Url.decode(nonce),
                    messageAadV2(conversationId, senderDeviceId, clientMessageId, membershipVersion, packetKind),
                    Base64Url.decode(ciphertext));
            return new String(plaintext, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    /** Protocol V3 uses an ECDH-derived direct-chat root with a distinct message KDF and AAD. */
    public static EncryptedPacket encryptDirectConversationPayload(
            UUID senderDeviceId,
            UUID conversationId,
            long membershipVersion,
            String packetKind,
            String plaintext,
            byte[] conversationKey) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is unavailable.");
        }
        if (plaintext == null || plaintext.trim().isEmpty()) {
            throw new GeneralSecurityException("An encrypted payload cannot be empty.");
        }
        if (!"TEXT".equals(packetKind) && !"ATTACHMENT".equals(packetKind)) {
            throw new GeneralSecurityException("Unsupported packet kind.");
        }
        UUID clientMessageId = UUID.randomUUID();
        byte[] contentKey = deriveDirectMessageKey(conversationKey, conversationId, clientMessageId,
                membershipVersion, packetKind);
        byte[] messageNonce = randomBytes(GCM_NONCE_BYTES);
        try {
            byte[] ciphertext = aesGcmEncrypt(contentKey, messageNonce,
                    messageAadV3(conversationId, senderDeviceId, clientMessageId, membershipVersion, packetKind),
                    plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedPacket(DIRECT_PROTOCOL_VERSION, clientMessageId, membershipVersion,
                    packetKind, Base64Url.encode(messageNonce), Base64Url.encode(ciphertext), List.of());
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static String decryptDirectConversationPayload(
            byte[] conversationKey,
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind,
            String nonce,
            String ciphertext) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is unavailable.");
        }
        byte[] contentKey = deriveDirectMessageKey(conversationKey, conversationId, clientMessageId,
                membershipVersion, packetKind);
        try {
            byte[] plaintext = aesGcmDecrypt(contentKey, Base64Url.decode(nonce),
                    messageAadV3(conversationId, senderDeviceId, clientMessageId, membershipVersion, packetKind),
                    Base64Url.decode(ciphertext));
            return new String(plaintext, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static byte[] deriveFileKey(
            byte[] conversationKey,
            UUID conversationId,
            UUID attachmentId,
            long membershipVersion) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is unavailable.");
        }
        return HkdfSha256.derive(
                conversationKey,
                uuidBytes(attachmentId),
                ("chatapp-v2|attachment-key|" + conversationId + "|" + membershipVersion + "|" + attachmentId)
                        .getBytes(StandardCharsets.UTF_8),
                AES_KEY_BYTES);
    }

    public static byte[] newConversationKey() {
        return randomBytes(CONVERSATION_KEY_BYTES);
    }

    public static List<KeyEnvelope> createConversationKeyEnvelopes(
            byte[] conversationKey,
            DeviceIdentityManager.DeviceIdentity sender,
            UUID conversationId,
            UUID epochId,
            long membershipVersion,
            Collection<RecipientDevice> recipients) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES) {
            throw new GeneralSecurityException("Conversation key is invalid.");
        }
        return createEnvelopes(conversationKey, conversationId, epochId, sender.deviceId(),
                membershipVersion, "conversation", recipients);
    }

    /** Wraps an existing group key using the adding device's Keystore ECDH private key. */
    public static List<KeyEnvelope> wrapGroupKeyForNewMembers(
            byte[] conversationKey, DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity sender, UUID conversationId, UUID epochId,
            long membershipVersion, Collection<RecipientDevice> recipients) throws GeneralSecurityException {
        if (conversationKey == null || conversationKey.length != CONVERSATION_KEY_BYTES || identities == null || sender == null) {
            throw new GeneralSecurityException("Conversation key is invalid.");
        }
        Map<UUID, RecipientDevice> unique = new LinkedHashMap<>();
        for (RecipientDevice recipient : recipients) {
            if (recipient == null || recipient.deviceId() == null || recipient.agreementPublicKey() == null
                    || unique.put(recipient.deviceId(), recipient) != null) {
                throw new GeneralSecurityException("Recipient device keys are incomplete or duplicated.");
            }
        }
        List<KeyEnvelope> envelopes = new ArrayList<>(unique.size());
        for (RecipientDevice recipient : unique.values()) {
            byte[] secret = identities.deriveSharedSecret(sender.deviceId(), recipient.agreementPublicKey());
            byte[] salt = randomBytes(HKDF_SALT_BYTES);
            byte[] wrappingKey = null;
            try {
                wrappingKey = HkdfSha256.derive(secret, salt,
                        envelopeKdfInfo("conversation", conversationId, epochId, sender.deviceId(), membershipVersion, recipient.deviceId()),
                        AES_KEY_BYTES);
                byte[] nonce = randomBytes(GCM_NONCE_BYTES);
                byte[] encrypted = aesGcmEncrypt(wrappingKey, nonce,
                        envelopeAad("conversation", conversationId, epochId, sender.deviceId(), membershipVersion, recipient.deviceId()),
                        conversationKey);
                envelopes.add(new KeyEnvelope(recipient.deviceId(), Base64Url.encode(sender.agreementPublicKey()),
                        Base64Url.encode(salt), Base64Url.encode(nonce), Base64Url.encode(encrypted)));
            } finally {
                Arrays.fill(secret, (byte) 0);
                if (wrappingKey != null) Arrays.fill(wrappingKey, (byte) 0);
            }
        }
        return List.copyOf(envelopes);
    }

    public static byte[] unwrapConversationKey(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID epochId,
            UUID senderDeviceId,
            long membershipVersion,
            KeyEnvelope ownEnvelope) throws GeneralSecurityException {
        byte[] key = unwrapContentKey(identities, identity, conversationId, epochId, senderDeviceId,
                membershipVersion, "conversation", ownEnvelope);
        if (key.length != CONVERSATION_KEY_BYTES) {
            Arrays.fill(key, (byte) 0);
            throw new GeneralSecurityException("Conversation key has an invalid size.");
        }
        return key;
    }

    public static EncryptedPacket encryptUtf8Payload(
            DeviceIdentityManager.DeviceIdentity sender,
            UUID conversationId,
            long membershipVersion,
            String packetKind,
            String plaintext,
            Collection<RecipientDevice> recipientDevices) throws GeneralSecurityException {
        if (plaintext == null || plaintext.trim().isEmpty()) {
            throw new GeneralSecurityException("An encrypted payload cannot be empty.");
        }
        if (!"TEXT".equals(packetKind) && !"ATTACHMENT".equals(packetKind)) {
            throw new GeneralSecurityException("Unsupported packet kind.");
        }
        if (recipientDevices == null || recipientDevices.isEmpty()) {
            throw new GeneralSecurityException("No recipient devices are available.");
        }
        UUID clientMessageId = UUID.randomUUID();
        byte[] contentKey = randomBytes(AES_KEY_BYTES);
        byte[] messageNonce = randomBytes(GCM_NONCE_BYTES);
        try {
            byte[] ciphertext = aesGcmEncrypt(
                    contentKey,
                    messageNonce,
                    messageAad(
                            conversationId,
                            sender.deviceId(),
                            clientMessageId,
                            membershipVersion,
                            packetKind),
                    plaintext.getBytes(StandardCharsets.UTF_8));
            List<KeyEnvelope> envelopes = createEnvelopes(
                    contentKey,
                    conversationId,
                    clientMessageId,
                    sender.deviceId(),
                    membershipVersion,
                    "message",
                    recipientDevices);
            return new EncryptedPacket(
                    LEGACY_PROTOCOL_VERSION,
                    clientMessageId,
                    membershipVersion,
                    packetKind,
                    Base64Url.encode(messageNonce),
                    Base64Url.encode(ciphertext),
                    envelopes);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static String decryptText(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind,
            String nonce,
            String ciphertext,
            KeyEnvelope ownEnvelope) throws GeneralSecurityException {
        byte[] contentKey = unwrapContentKey(
                identities,
                identity,
                conversationId,
                clientMessageId,
                senderDeviceId,
                membershipVersion,
                "message",
                ownEnvelope);
        try {
            byte[] plaintext = aesGcmDecrypt(
                    contentKey,
                    Base64Url.decode(nonce),
                    messageAad(conversationId, senderDeviceId, clientMessageId, membershipVersion, packetKind),
                    Base64Url.decode(ciphertext));
            return new String(plaintext, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static List<KeyEnvelope> createFileKeyEnvelopes(
            byte[] fileKey,
            DeviceIdentityManager.DeviceIdentity sender,
            UUID conversationId,
            UUID attachmentId,
            long membershipVersion,
            Collection<RecipientDevice> recipientDevices) throws GeneralSecurityException {
        return createEnvelopes(
                fileKey,
                conversationId,
                attachmentId,
                sender.deviceId(),
                membershipVersion,
                "attachment",
                recipientDevices);
    }

    public static byte[] unwrapFileKey(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID attachmentId,
            UUID uploaderDeviceId,
            long membershipVersion,
            KeyEnvelope ownEnvelope) throws GeneralSecurityException {
        return unwrapContentKey(
                identities,
                identity,
                conversationId,
                attachmentId,
                uploaderDeviceId,
                membershipVersion,
                "attachment",
                ownEnvelope);
    }

    public static KeyEnvelope rewrapLegacyMessageKey(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID clientMessageId,
            UUID messageSenderDeviceId,
            long membershipVersion,
            String packetKind,
            KeyEnvelope sourceEnvelope,
            RecipientDevice target) throws GeneralSecurityException {
        byte[] contentKey = unwrapContentKey(identities, identity, conversationId, clientMessageId,
                messageSenderDeviceId, membershipVersion, "message", sourceEnvelope);
        try {
            return createEnvelopes(contentKey, conversationId, clientMessageId, messageSenderDeviceId,
                    membershipVersion, "message", List.of(target)).get(0);
        } finally {
            Arrays.fill(contentKey, (byte) 0);
        }
    }

    public static KeyEnvelope rewrapLegacyFileKey(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID attachmentId,
            UUID uploaderDeviceId,
            long membershipVersion,
            KeyEnvelope sourceEnvelope,
            RecipientDevice target) throws GeneralSecurityException {
        byte[] fileKey = unwrapContentKey(identities, identity, conversationId, attachmentId,
                uploaderDeviceId, membershipVersion, "attachment", sourceEnvelope);
        try {
            return createEnvelopes(fileKey, conversationId, attachmentId, uploaderDeviceId,
                    membershipVersion, "attachment", List.of(target)).get(0);
        } finally {
            Arrays.fill(fileKey, (byte) 0);
        }
    }

    private static List<KeyEnvelope> createEnvelopes(
            byte[] contentKey,
            UUID conversationId,
            UUID contentId,
            UUID senderDeviceId,
            long membershipVersion,
            String purpose,
            Collection<RecipientDevice> recipientDevices) throws GeneralSecurityException {
        Map<UUID, RecipientDevice> uniqueDevices = new LinkedHashMap<>();
        for (RecipientDevice recipient : recipientDevices) {
            if (recipient == null || recipient.deviceId() == null || recipient.agreementPublicKey() == null) {
                throw new GeneralSecurityException("A recipient key bundle was incomplete.");
            }
            if (uniqueDevices.put(recipient.deviceId(), recipient) != null) {
                throw new GeneralSecurityException("A device appeared more than once in the envelope list.");
            }
        }
        List<KeyEnvelope> envelopes = new ArrayList<>(uniqueDevices.size());
        for (RecipientDevice recipient : uniqueDevices.values()) {
            KeyPair ephemeralPair = newEphemeralKeyPair();
            byte[] sharedSecret = deriveSharedSecret(ephemeralPair, recipient.agreementPublicKey());
            byte[] salt = randomBytes(HKDF_SALT_BYTES);
            byte[] wrappingKey = HkdfSha256.derive(
                    sharedSecret,
                    salt,
                    envelopeKdfInfo(purpose, conversationId, contentId, senderDeviceId, membershipVersion, recipient.deviceId()),
                    AES_KEY_BYTES);
            byte[] envelopeNonce = randomBytes(GCM_NONCE_BYTES);
            try {
                byte[] encryptedContentKey = aesGcmEncrypt(
                        wrappingKey,
                        envelopeNonce,
                        envelopeAad(purpose, conversationId, contentId, senderDeviceId, membershipVersion, recipient.deviceId()),
                        contentKey);
                envelopes.add(new KeyEnvelope(
                        recipient.deviceId(),
                        Base64Url.encode(ephemeralPair.getPublic().getEncoded()),
                        Base64Url.encode(salt),
                        Base64Url.encode(envelopeNonce),
                        Base64Url.encode(encryptedContentKey)));
            } finally {
                Arrays.fill(sharedSecret, (byte) 0);
                Arrays.fill(wrappingKey, (byte) 0);
            }
        }
        return List.copyOf(envelopes);
    }

    private static byte[] unwrapContentKey(
            DeviceIdentityManager identities,
            DeviceIdentityManager.DeviceIdentity identity,
            UUID conversationId,
            UUID contentId,
            UUID senderDeviceId,
            long membershipVersion,
            String purpose,
            KeyEnvelope ownEnvelope) throws GeneralSecurityException {
        if (ownEnvelope == null) {
            throw new GeneralSecurityException("This device has no envelope for the encrypted content.");
        }
        if (!identity.deviceId().equals(ownEnvelope.recipientDeviceId())) {
            throw new GeneralSecurityException("Envelope belongs to another device.");
        }
        byte[] sharedSecret = identities.deriveSharedSecret(
                identity.deviceId(), Base64Url.decode(ownEnvelope.ephemeralPublicKey()));
        byte[] wrappingKey = HkdfSha256.derive(
                sharedSecret,
                Base64Url.decode(ownEnvelope.hkdfSalt()),
                envelopeKdfInfo(
                        purpose,
                        conversationId,
                        contentId,
                        senderDeviceId,
                        membershipVersion,
                        identity.deviceId()),
                AES_KEY_BYTES);
        try {
            return aesGcmDecrypt(
                    wrappingKey,
                    Base64Url.decode(ownEnvelope.nonce()),
                    envelopeAad(
                            purpose,
                            conversationId,
                            contentId,
                            senderDeviceId,
                            membershipVersion,
                            identity.deviceId()),
                    Base64Url.decode(ownEnvelope.encryptedContentKey()));
        } finally {
            Arrays.fill(sharedSecret, (byte) 0);
            Arrays.fill(wrappingKey, (byte) 0);
        }
    }

    public static PublicKey decodeEcPublicKey(byte[] encoded) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
    }

    public static byte[] aesGcmEncrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    public static byte[] aesGcmDecrypt(byte[] key, byte[] nonce, byte[] aad, byte[] ciphertext)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    public static byte[] messageAad(
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind) {
        return canonical("message", conversationId, clientMessageId, senderDeviceId, membershipVersion, packetKind)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] messageAadV2(
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind) {
        return ("chatapp-v2|message|" + conversationId + "|" + senderDeviceId + "|" + clientMessageId + "|"
                + membershipVersion + "|" + packetKind).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] messageAadV3(
            UUID conversationId,
            UUID senderDeviceId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind) {
        return ("chatapp-v3|direct-message|" + conversationId + "|" + senderDeviceId + "|" + clientMessageId + "|"
                + membershipVersion + "|" + packetKind).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] fileChunkAad(UUID attachmentId, long membershipVersion, int chunkIndex) {
        return ("chatapp-v1|attachment-chunk|" + attachmentId + "|" + membershipVersion + "|" + chunkIndex)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] envelopeKdfInfo(
            String purpose,
            UUID conversationId,
            UUID contentId,
            UUID senderDeviceId,
            long membershipVersion,
            UUID recipientDeviceId) {
        return ("chatapp-v1|" + purpose + "-key|" + conversationId + "|" + contentId + "|" + senderDeviceId
                + "|" + membershipVersion + "|" + recipientDeviceId).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] envelopeAad(
            String purpose,
            UUID conversationId,
            UUID contentId,
            UUID senderDeviceId,
            long membershipVersion,
            UUID recipientDeviceId) {
        return ("chatapp-v1|" + purpose + "-envelope|" + conversationId + "|" + contentId + "|" + senderDeviceId
                + "|" + membershipVersion + "|" + recipientDeviceId).getBytes(StandardCharsets.UTF_8);
    }

    private static String canonical(
            String purpose,
            UUID conversationId,
            UUID clientMessageId,
            UUID senderDeviceId,
            long membershipVersion,
            String packetKind) {
        return "chatapp-v1|" + purpose + "|" + LEGACY_PROTOCOL_VERSION + "|" + conversationId + "|" + senderDeviceId
                + "|" + clientMessageId + "|" + membershipVersion + "|" + packetKind;
    }

    private static KeyPair newEphemeralKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return generator.generateKeyPair();
    }

    private static byte[] deriveSharedSecret(KeyPair ephemeralPair, byte[] recipientPublicKey)
            throws GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(ephemeralPair.getPrivate());
        agreement.doPhase(decodeEcPublicKey(recipientPublicKey), true);
        return agreement.generateSecret();
    }

    private static byte[] randomBytes(int size) {
        byte[] value = new byte[size];
        RANDOM.nextBytes(value);
        return value;
    }

    private static byte[] deriveMessageKey(
            byte[] conversationKey,
            UUID conversationId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind) throws GeneralSecurityException {
        return HkdfSha256.derive(
                conversationKey,
                uuidBytes(clientMessageId),
                ("chatapp-v2|message-key|" + conversationId + "|" + membershipVersion + "|" + packetKind + "|"
                        + clientMessageId).getBytes(StandardCharsets.UTF_8),
                AES_KEY_BYTES);
    }

    private static byte[] deriveDirectMessageKey(
            byte[] conversationKey,
            UUID conversationId,
            UUID clientMessageId,
            long membershipVersion,
            String packetKind) throws GeneralSecurityException {
        return HkdfSha256.derive(
                conversationKey,
                uuidBytes(clientMessageId),
                ("chatapp-v3|direct-message-key|" + conversationId + "|" + membershipVersion + "|"
                        + packetKind + "|" + clientMessageId).getBytes(StandardCharsets.UTF_8),
                AES_KEY_BYTES);
    }

    private static byte[] uuidBytes(UUID value) {
        return java.nio.ByteBuffer.allocate(16).putLong(value.getMostSignificantBits())
                .putLong(value.getLeastSignificantBits()).array();
    }

    public static final class RecipientDevice {
        private final UUID deviceId;
        private final byte[] agreementPublicKey;

        public RecipientDevice(UUID deviceId, byte[] agreementPublicKey) {
            this.deviceId = deviceId;
            this.agreementPublicKey = agreementPublicKey == null ? null : agreementPublicKey.clone();
        }

        public UUID deviceId() {
            return deviceId;
        }

        public byte[] agreementPublicKey() {
            return agreementPublicKey == null ? null : agreementPublicKey.clone();
        }
    }

    public static final class KeyEnvelope {
        private final UUID recipientDeviceId;
        private final String ephemeralPublicKey;
        private final String hkdfSalt;
        private final String nonce;
        private final String encryptedContentKey;

        public KeyEnvelope(
                UUID recipientDeviceId,
                String ephemeralPublicKey,
                String hkdfSalt,
                String nonce,
                String encryptedContentKey) {
            this.recipientDeviceId = recipientDeviceId;
            this.ephemeralPublicKey = ephemeralPublicKey;
            this.hkdfSalt = hkdfSalt;
            this.nonce = nonce;
            this.encryptedContentKey = encryptedContentKey;
        }

        public UUID recipientDeviceId() {
            return recipientDeviceId;
        }

        public String ephemeralPublicKey() {
            return ephemeralPublicKey;
        }

        public String hkdfSalt() {
            return hkdfSalt;
        }

        public String nonce() {
            return nonce;
        }

        public String encryptedContentKey() {
            return encryptedContentKey;
        }
    }

    public static final class EncryptedPacket {
        private final short protocolVersion;
        private final UUID clientMessageId;
        private final long membershipVersion;
        private final String packetKind;
        private final String nonce;
        private final String ciphertext;
        private final List<KeyEnvelope> recipientEnvelopes;

        private EncryptedPacket(
                short protocolVersion,
                UUID clientMessageId,
                long membershipVersion,
                String packetKind,
                String nonce,
                String ciphertext,
                List<KeyEnvelope> recipientEnvelopes) {
            this.protocolVersion = protocolVersion;
            this.clientMessageId = clientMessageId;
            this.membershipVersion = membershipVersion;
            this.packetKind = packetKind;
            this.nonce = nonce;
            this.ciphertext = ciphertext;
            this.recipientEnvelopes = recipientEnvelopes;
        }

        public UUID clientMessageId() {
            return clientMessageId;
        }

        public short protocolVersion() {
            return protocolVersion;
        }

        public long membershipVersion() {
            return membershipVersion;
        }

        public String packetKind() {
            return packetKind;
        }

        public String nonce() {
            return nonce;
        }

        public String ciphertext() {
            return ciphertext;
        }

        public List<KeyEnvelope> recipientEnvelopes() {
            return recipientEnvelopes;
        }

        /** Rehydrates the already encrypted v2 packet stored in the local message outbox. */
        public static EncryptedPacket restoreEncryptedPacket(UUID clientMessageId,
                long membershipVersion, short protocolVersion, String packetKind,
                String nonce, String ciphertext) {
            if (clientMessageId == null || membershipVersion < 1 ||
                    (protocolVersion != PROTOCOL_VERSION && protocolVersion != DIRECT_PROTOCOL_VERSION)
                    || !"TEXT".equals(packetKind) || nonce == null || nonce.isBlank()
                    || ciphertext == null || ciphertext.isBlank()) {
                throw new IllegalArgumentException("The stored encrypted packet is invalid.");
            }
            return new EncryptedPacket(protocolVersion, clientMessageId, membershipVersion,
                    packetKind, nonce, ciphertext, List.of());
        }
    }
}
