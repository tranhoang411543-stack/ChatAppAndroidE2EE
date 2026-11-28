package com.chatapp.android.crypto;

import com.chatapp.android.model.Models;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Encrypts the transferable account private key to one pending device and signs the QR capsule. */
public final class DeviceSwitchKeyTransfer {
    private static final int FORMAT_VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int KEY_BYTES = 32;
    private static final int TAG_BITS = 128;
    private static final long CAPSULE_TTL_MILLIS = 60 * 60_000L;
    private DeviceSwitchKeyTransfer() {
    }

    /** The QR contains only encrypted account-key bytes; this ephemeral key stays on the source device. */
    public static final class QrOffer implements AutoCloseable {
        public final String qrValue;
        private final byte[] key;

        private QrOffer(String qrValue, byte[] key) {
            this.qrValue = qrValue;
            this.key = key;
        }

        @Override public void close() {
            Arrays.fill(key, (byte) 0);
        }
    }

    public static String newPairingToken() {
        byte[] token = new byte[32];
        new SecureRandom().nextBytes(token);
        try {
            return Base64Url.encode(token);
        } finally {
            Arrays.fill(token, (byte) 0);
        }
    }

    public static QrOffer createQrOffer(UUID userId, String token, long expiresAt,
            DeviceIdentityManager.DeviceIdentity source, DeviceIdentityManager deviceIdentities,
            AccountIdentityManager accountIdentities) throws Exception {
        if (userId == null || source == null || token == null || !token.matches("[A-Za-z0-9_-]{43}")
                || expiresAt <= System.currentTimeMillis()) throw new GeneralSecurityException("Invalid QR offer.");
        byte[] accountPublic = accountIdentities.publicKey(userId);
        byte[] accountPrivate = accountIdentities.exportPrivateKey(userId);
        byte[] key = new byte[KEY_BYTES];
        byte[] nonce = new byte[NONCE_BYTES];
        byte[] plaintext = null;
        byte[] ciphertext = null;
        byte[] signature = null;
        boolean complete = false;
        try {
            if (accountPublic == null) throw new GeneralSecurityException("Account key unavailable.");
            new SecureRandom().nextBytes(key);
            new SecureRandom().nextBytes(nonce);
            String publicEncoded = Base64Url.encode(accountPublic);
            byte[] header = offerHeader(userId, source.deviceId(), token, expiresAt, publicEncoded);
            plaintext = encodeAccountKey(accountPublic, accountPrivate);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            ciphertext = cipher.doFinal(plaintext);
            signature = deviceIdentities.sign(source.deviceId(), signedPayload(header, new byte[0], nonce, ciphertext));
            String qr = new JSONObject().put("version", 2).put("userId", userId.toString())
                    .put("sourceDeviceId", source.deviceId().toString()).put("token", token)
                    .put("expiresAt", expiresAt).put("accountPublicKey", publicEncoded)
                    .put("nonce", Base64Url.encode(nonce)).put("ciphertext", Base64Url.encode(ciphertext))
                    .put("signature", Base64Url.encode(signature)).toString();
            complete = true;
            return new QrOffer(qr, key);
        } finally {
            if (accountPublic != null) Arrays.fill(accountPublic, (byte) 0);
            if (accountPrivate != null) Arrays.fill(accountPrivate, (byte) 0);
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (ciphertext != null) Arrays.fill(ciphertext, (byte) 0);
            if (signature != null) Arrays.fill(signature, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            if (!complete) Arrays.fill(key, (byte) 0);
        }
    }

    public static String validateQrOffer(String qrValue, Models.DeviceSwitchStatus expected) throws Exception {
        if (qrValue == null || qrValue.length() > 4096 || expected == null || expected.sourceDevice == null) {
            throw new GeneralSecurityException("QR context unavailable.");
        }
        JSONObject offer = new JSONObject(qrValue);
        UUID userId = UUID.fromString(offer.getString("userId"));
        UUID sourceId = UUID.fromString(offer.getString("sourceDeviceId"));
        String token = offer.getString("token");
        String publicKey = offer.getString("accountPublicKey");
        long expiresAt = offer.getLong("expiresAt");
        if (offer.getInt("version") != 2 || !token.matches("[A-Za-z0-9_-]{43}")
                || !userId.equals(expected.userId) || !sourceId.equals(expected.sourceDevice.deviceId)
                || !userId.equals(expected.sourceDevice.userId) || expected.accountPublicKey == null
                || !MessageDigest.isEqual(publicKey.getBytes(StandardCharsets.US_ASCII),
                        expected.accountPublicKey.getBytes(StandardCharsets.US_ASCII))
                || expiresAt <= System.currentTimeMillis()) {
            throw new GeneralSecurityException("QR does not match this account or has expired.");
        }
        DeviceIdentityManager.verifyRemoteBundle(expected.sourceDevice);
        byte[] nonce = Base64Url.decode(offer.getString("nonce"));
        byte[] ciphertext = Base64Url.decode(offer.getString("ciphertext"));
        byte[] signature = Base64Url.decode(offer.getString("signature"));
        byte[] signingKey = Base64Url.decode(expected.sourceDevice.signingPublicKey);
        try {
            if (nonce.length != NONCE_BYTES || ciphertext.length < 64 || ciphertext.length > 2048
                    || !DeviceIdentityManager.verifySignature(signingKey, signedPayload(
                            offerHeader(userId, sourceId, token, expiresAt, publicKey), new byte[0], nonce, ciphertext), signature)) {
                throw new GeneralSecurityException("QR signature is invalid.");
            }
            return token;
        } finally {
            Arrays.fill(nonce, (byte) 0);
            Arrays.fill(ciphertext, (byte) 0);
            Arrays.fill(signature, (byte) 0);
            Arrays.fill(signingKey, (byte) 0);
        }
    }

    public static String wrapQrOfferKey(QrOffer offer, UUID userId, Models.PendingDeviceSync target,
            DeviceIdentityManager.DeviceIdentity source, DeviceIdentityManager deviceIdentities) throws Exception {
        if (offer == null || userId == null || target == null || target.requestId == null || source == null) {
            throw new GeneralSecurityException("QR pairing context incomplete.");
        }
        Models.RemoteDevice bundle = new Models.RemoteDevice(target.deviceId, userId, target.keyVersion,
                target.fingerprint, target.agreementPublicKey, target.signingPublicKey, target.publicKeySignature);
        DeviceIdentityManager.verifyRemoteBundle(bundle);
        byte[] remote = Base64Url.decode(target.agreementPublicKey);
        byte[] salt = new byte[32];
        byte[] nonce = new byte[NONCE_BYTES];
        byte[] shared = null, wrappingKey = null, encrypted = null, signature = null;
        try {
            new SecureRandom().nextBytes(salt);
            new SecureRandom().nextBytes(nonce);
            byte[] header = qrWrapHeader(userId, source.deviceId(), target.requestId, target.deviceId, offer.qrValue);
            shared = deviceIdentities.deriveSharedSecret(source.deviceId(), remote);
            wrappingKey = HkdfSha256.derive(shared, salt, header, KEY_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(wrappingKey, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            encrypted = cipher.doFinal(offer.key);
            signature = deviceIdentities.sign(source.deviceId(), signedPayload(header, salt, nonce, encrypted));
            return new JSONObject().put("requestId", target.requestId.toString())
                    .put("targetDeviceId", target.deviceId.toString()).put("salt", Base64Url.encode(salt))
                    .put("nonce", Base64Url.encode(nonce)).put("ciphertext", Base64Url.encode(encrypted))
                    .put("signature", Base64Url.encode(signature)).toString();
        } finally {
            Arrays.fill(remote, (byte) 0);
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            if (shared != null) Arrays.fill(shared, (byte) 0);
            if (wrappingKey != null) Arrays.fill(wrappingKey, (byte) 0);
            if (encrypted != null) Arrays.fill(encrypted, (byte) 0);
            if (signature != null) Arrays.fill(signature, (byte) 0);
        }
    }

    public static String importQrOffer(String qrValue, String envelopeValue, Models.DeviceSwitchStatus expected,
            DeviceIdentityManager.DeviceIdentity target, DeviceIdentityManager deviceIdentities,
            AccountIdentityManager accountIdentities) throws Exception {
        validateQrOffer(qrValue, expected);
        if (target == null || envelopeValue == null || envelopeValue.length() > 4096) {
            throw new GeneralSecurityException("QR envelope unavailable.");
        }
        JSONObject offer = new JSONObject(qrValue);
        JSONObject envelope = new JSONObject(envelopeValue);
        if (!expected.requestId.equals(UUID.fromString(envelope.getString("requestId")))
                || !target.deviceId().equals(UUID.fromString(envelope.getString("targetDeviceId")))) {
            throw new GeneralSecurityException("QR envelope belongs to another device.");
        }
        byte[] salt = Base64Url.decode(envelope.getString("salt"));
        byte[] nonce = Base64Url.decode(envelope.getString("nonce"));
        byte[] encrypted = Base64Url.decode(envelope.getString("ciphertext"));
        byte[] signature = Base64Url.decode(envelope.getString("signature"));
        byte[] sourceSigning = Base64Url.decode(expected.sourceDevice.signingPublicKey);
        byte[] sourceAgreement = Base64Url.decode(expected.sourceDevice.agreementPublicKey);
        byte[] shared = null, wrappingKey = null, offerKey = null, plaintext = null, publicKey = null, privateKey = null;
        try {
            byte[] header = qrWrapHeader(expected.userId, expected.sourceDevice.deviceId,
                    expected.requestId, target.deviceId(), qrValue);
            if (salt.length != 32 || nonce.length != NONCE_BYTES || encrypted.length != KEY_BYTES + 16
                    || !DeviceIdentityManager.verifySignature(sourceSigning,
                            signedPayload(header, salt, nonce, encrypted), signature)) {
                throw new GeneralSecurityException("QR envelope signature is invalid.");
            }
            shared = deviceIdentities.deriveSharedSecret(target.deviceId(), sourceAgreement);
            wrappingKey = HkdfSha256.derive(shared, salt, header, KEY_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(wrappingKey, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            offerKey = cipher.doFinal(encrypted);
            byte[] offerNonce = Base64Url.decode(offer.getString("nonce"));
            byte[] offerCiphertext = Base64Url.decode(offer.getString("ciphertext"));
            try {
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(offerKey, "AES"), new GCMParameterSpec(TAG_BITS, offerNonce));
                cipher.updateAAD(offerHeader(expected.userId, expected.sourceDevice.deviceId,
                        offer.getString("token"), offer.getLong("expiresAt"), offer.getString("accountPublicKey")));
                plaintext = cipher.doFinal(offerCiphertext);
            } finally {
                Arrays.fill(offerNonce, (byte) 0);
                Arrays.fill(offerCiphertext, (byte) 0);
            }
            byte[][] decoded = decodeAccountKey(plaintext);
            publicKey = decoded[0];
            privateKey = decoded[1];
            byte[] expectedPublic = Base64Url.decode(expected.accountPublicKey);
            try {
                if (!MessageDigest.isEqual(publicKey, expectedPublic)) throw new GeneralSecurityException("Account key mismatch.");
            } finally {
                Arrays.fill(expectedPublic, (byte) 0);
            }
            accountIdentities.importTransferred(expected.userId, privateKey, publicKey);
            byte[] proof = accountIdentities.sign(expected.userId, proofPayload(expected.requestId, expected.userId, target.deviceId()));
            try {
                return Base64Url.encode(proof);
            } finally {
                Arrays.fill(proof, (byte) 0);
            }
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            Arrays.fill(encrypted, (byte) 0);
            Arrays.fill(signature, (byte) 0);
            Arrays.fill(sourceSigning, (byte) 0);
            Arrays.fill(sourceAgreement, (byte) 0);
            if (shared != null) Arrays.fill(shared, (byte) 0);
            if (wrappingKey != null) Arrays.fill(wrappingKey, (byte) 0);
            if (offerKey != null) Arrays.fill(offerKey, (byte) 0);
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (publicKey != null) Arrays.fill(publicKey, (byte) 0);
            if (privateKey != null) Arrays.fill(privateKey, (byte) 0);
        }
    }

    private static byte[] offerHeader(UUID userId, UUID sourceId, String token, long expiresAt, String publicKey) {
        return ("chatapp-v2|device-switch-offer|" + userId + "|" + sourceId + "|" + token + "|"
                + expiresAt + "|" + publicKey).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] qrWrapHeader(UUID userId, UUID sourceId, UUID requestId, UUID targetId, String qrValue)
            throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(qrValue.getBytes(StandardCharsets.UTF_8));
        try {
            return ("chatapp-v2|device-switch-wrap|" + userId + "|" + sourceId + "|" + requestId + "|"
                    + targetId + "|" + Base64Url.encode(digest)).getBytes(StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(digest, (byte) 0);
        }
    }

    public static String createCapsule(UUID userId, Models.PendingDeviceSync target,
            DeviceIdentityManager.DeviceIdentity source, DeviceIdentityManager deviceIdentities,
            AccountIdentityManager accountIdentities) throws Exception {
        if (userId == null || target == null || target.requestId == null || source == null) {
            throw new GeneralSecurityException("Device switch metadata is incomplete.");
        }
        Models.RemoteDevice targetBundle = new Models.RemoteDevice(target.deviceId, userId,
                target.keyVersion, target.fingerprint, target.agreementPublicKey,
                target.signingPublicKey, target.publicKeySignature);
        DeviceIdentityManager.verifyRemoteBundle(targetBundle);
        byte[] accountPublic = accountIdentities.publicKey(userId);
        byte[] accountPrivate = accountIdentities.exportPrivateKey(userId);
        if (accountPublic == null) {
            Arrays.fill(accountPrivate, (byte) 0);
            throw new GeneralSecurityException("Account ECDH key is unavailable.");
        }
        byte[] targetAgreementPublic = Base64Url.decode(target.agreementPublicKey);
        byte[] sharedSecret = null;
        byte[] key = null;
        byte[] salt = new byte[32];
        byte[] nonce = new byte[NONCE_BYTES];
        byte[] plaintext = null;
        byte[] ciphertext = null;
        byte[] signature = null;
        new SecureRandom().nextBytes(salt);
        new SecureRandom().nextBytes(nonce);
        long expiresAt = System.currentTimeMillis() + CAPSULE_TTL_MILLIS;
        String accountPublicEncoded = Base64Url.encode(accountPublic);
        byte[] header = header(userId, target.requestId, source.deviceId(), target.deviceId,
                expiresAt, accountPublicEncoded);
        try {
            plaintext = encodeAccountKey(accountPublic, accountPrivate);
            sharedSecret = deviceIdentities.deriveSharedSecret(source.deviceId(), targetAgreementPublic);
            key = HkdfSha256.derive(sharedSecret, salt, header, KEY_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            ciphertext = cipher.doFinal(plaintext);
            signature = deviceIdentities.sign(source.deviceId(), signedPayload(
                    header, salt, nonce, ciphertext));
            return new JSONObject()
                    .put("version", FORMAT_VERSION)
                    .put("userId", userId.toString())
                    .put("requestId", target.requestId.toString())
                    .put("sourceDeviceId", source.deviceId().toString())
                    .put("targetDeviceId", target.deviceId.toString())
                    .put("expiresAt", expiresAt)
                    .put("accountPublicKey", accountPublicEncoded)
                    .put("salt", Base64Url.encode(salt))
                    .put("nonce", Base64Url.encode(nonce))
                    .put("ciphertext", Base64Url.encode(ciphertext))
                    .put("signature", Base64Url.encode(signature))
                    .toString();
        } catch (JSONException exception) {
            throw new GeneralSecurityException("Unable to create the device switch QR payload.", exception);
        } finally {
            Arrays.fill(accountPublic, (byte) 0);
            Arrays.fill(accountPrivate, (byte) 0);
            Arrays.fill(targetAgreementPublic, (byte) 0);
            if (sharedSecret != null) Arrays.fill(sharedSecret, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (ciphertext != null) Arrays.fill(ciphertext, (byte) 0);
            if (signature != null) Arrays.fill(signature, (byte) 0);
        }
    }

    public static String importCapsule(String qrValue, Models.DeviceSwitchStatus expected,
            DeviceIdentityManager.DeviceIdentity target, DeviceIdentityManager deviceIdentities,
            AccountIdentityManager accountIdentities) throws Exception {
        if (qrValue == null || expected == null || expected.sourceDevice == null || target == null) {
            throw new GeneralSecurityException("Device switch QR context is incomplete.");
        }
        JSONObject object;
        try {
            object = new JSONObject(qrValue);
        } catch (JSONException exception) {
            throw new GeneralSecurityException("This QR code is not a ChatApp device switch code.", exception);
        }
        int version = object.getInt("version");
        UUID userId = UUID.fromString(object.getString("userId"));
        UUID requestId = UUID.fromString(object.getString("requestId"));
        UUID sourceDeviceId = UUID.fromString(object.getString("sourceDeviceId"));
        UUID targetDeviceId = UUID.fromString(object.getString("targetDeviceId"));
        long expiresAt = object.getLong("expiresAt");
        String accountPublicEncoded = object.getString("accountPublicKey");
        if (version != FORMAT_VERSION || !userId.equals(expected.userId)
                || !requestId.equals(expected.requestId) || !targetDeviceId.equals(target.deviceId())
                || !sourceDeviceId.equals(expected.sourceDevice.deviceId)
                || !userId.equals(expected.sourceDevice.userId)
                || expected.accountPublicKey == null
                || !MessageDigest.isEqual(accountPublicEncoded.getBytes(StandardCharsets.US_ASCII),
                        expected.accountPublicKey.getBytes(StandardCharsets.US_ASCII))) {
            throw new GeneralSecurityException("This QR code belongs to another device switch request.");
        }
        if (expiresAt <= System.currentTimeMillis()) {
            throw new GeneralSecurityException("This device switch QR code has expired.");
        }
        DeviceIdentityManager.verifyRemoteBundle(expected.sourceDevice);
        byte[] salt = Base64Url.decode(object.getString("salt"));
        byte[] nonce = Base64Url.decode(object.getString("nonce"));
        byte[] ciphertext = Base64Url.decode(object.getString("ciphertext"));
        byte[] signature = Base64Url.decode(object.getString("signature"));
        if (salt.length != 32 || nonce.length != NONCE_BYTES || ciphertext.length < 64 || ciphertext.length > 2048) {
            throw new GeneralSecurityException("This device switch QR code is malformed.");
        }
        byte[] header = header(userId, requestId, sourceDeviceId, targetDeviceId,
                expiresAt, accountPublicEncoded);
        byte[] sourceSigningPublic = Base64Url.decode(expected.sourceDevice.signingPublicKey);
        byte[] sharedSecret = null;
        byte[] key = null;
        byte[] plaintext = null;
        byte[] publicKey = null;
        byte[] privateKey = null;
        try {
            if (!DeviceIdentityManager.verifySignature(sourceSigningPublic,
                    signedPayload(header, salt, nonce, ciphertext), signature)) {
                throw new GeneralSecurityException("The source device signature on the QR code is invalid.");
            }
            byte[] sourceAgreementPublic = Base64Url.decode(expected.sourceDevice.agreementPublicKey);
            sharedSecret = deviceIdentities.deriveSharedSecret(target.deviceId(), sourceAgreementPublic);
            Arrays.fill(sourceAgreementPublic, (byte) 0);
            key = HkdfSha256.derive(sharedSecret, salt, header, KEY_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            plaintext = cipher.doFinal(ciphertext);
            byte[][] decoded = decodeAccountKey(plaintext);
            publicKey = decoded[0];
            privateKey = decoded[1];
            byte[] expectedPublic = Base64Url.decode(expected.accountPublicKey);
            try {
                if (!MessageDigest.isEqual(publicKey, expectedPublic)) {
                    throw new GeneralSecurityException("The transferred account key does not match the server key.");
                }
            } finally {
                Arrays.fill(expectedPublic, (byte) 0);
            }
            accountIdentities.importTransferred(userId, privateKey, publicKey);
            byte[] proof = accountIdentities.sign(userId, proofPayload(requestId, userId, targetDeviceId));
            try {
                return Base64Url.encode(proof);
            } finally {
                Arrays.fill(proof, (byte) 0);
            }
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            Arrays.fill(ciphertext, (byte) 0);
            Arrays.fill(signature, (byte) 0);
            Arrays.fill(sourceSigningPublic, (byte) 0);
            Arrays.fill(header, (byte) 0);
            if (sharedSecret != null) Arrays.fill(sharedSecret, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            if (publicKey != null) Arrays.fill(publicKey, (byte) 0);
            if (privateKey != null) Arrays.fill(privateKey, (byte) 0);
        }
    }

    public static byte[] accountKeyPayload(UUID userId, int keyVersion, byte[] publicKey) {
        return ("chatapp-v1|account-ecdh|" + userId + "|" + keyVersion + "|" + Base64Url.encode(publicKey))
                .getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] proofPayload(UUID requestId, UUID userId, UUID targetDeviceId) {
        return ("chatapp-v1|device-switch-account-key-proof|" + requestId + "|" + userId + "|" + targetDeviceId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] header(UUID userId, UUID requestId, UUID sourceDeviceId, UUID targetDeviceId,
            long expiresAt, String accountPublicKey) {
        return ("chatapp-v1|device-switch-account-key|" + userId + "|" + requestId + "|"
                + sourceDeviceId + "|" + targetDeviceId + "|" + expiresAt + "|" + accountPublicKey)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] signedPayload(byte[] header, byte[] salt, byte[] nonce, byte[] ciphertext) {
        String payload = new String(header, StandardCharsets.UTF_8) + "|" + Base64Url.encode(salt) + "|"
                + Base64Url.encode(nonce) + "|" + Base64Url.encode(ciphertext);
        return payload.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] encodeAccountKey(byte[] publicKey, byte[] privateKey) {
        return ByteBuffer.allocate(8 + publicKey.length + privateKey.length)
                .putInt(publicKey.length).putInt(privateKey.length).put(publicKey).put(privateKey).array();
    }

    private static byte[][] decodeAccountKey(byte[] value) throws GeneralSecurityException {
        try {
            ByteBuffer input = ByteBuffer.wrap(value);
            if (input.remaining() < 8) throw new GeneralSecurityException("Transferred account key is truncated.");
            int publicLength = input.getInt();
            int privateLength = input.getInt();
            if (publicLength < 80 || publicLength > 512 || privateLength < 80 || privateLength > 512
                    || input.remaining() != publicLength + privateLength) {
                throw new GeneralSecurityException("Transferred account key lengths are invalid.");
            }
            byte[] publicKey = new byte[publicLength];
            byte[] privateKey = new byte[privateLength];
            input.get(publicKey);
            input.get(privateKey);
            return new byte[][] {publicKey, privateKey};
        } catch (RuntimeException exception) {
            throw new GeneralSecurityException("Transferred account key is malformed.", exception);
        }
    }
}
