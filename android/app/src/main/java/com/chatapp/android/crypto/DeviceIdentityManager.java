package com.chatapp.android.crypto;

import android.content.Context;
import android.content.SharedPreferences;
import android.annotation.SuppressLint;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.UUID;
import javax.crypto.KeyAgreement;

/**
 * Owns the long-lived Android-device identity. Private keys stay in Android Keystore and
 * are never serialized into the database, network request, backup, or debug log.
 */
public final class DeviceIdentityManager {
    private static final String STORE_NAME = "chatapp_device_identity";
    private static final String DEVICE_ID = "device_id";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String AGREEMENT_ALIAS_PREFIX = "chatapp.ecdh.v1.";
    private static final String SIGNING_ALIAS_PREFIX = "chatapp.sign.v1.";
    private static final int KEY_VERSION = 1;

    private final Context appContext;
    private final SharedPreferences preferences;

    public DeviceIdentityManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.preferences = appContext.getSharedPreferences(STORE_NAME, Context.MODE_PRIVATE);
    }

    public synchronized DeviceIdentity getOrCreate() throws GeneralSecurityException {
        UUID deviceId = getOrCreateDeviceId();
        ensureKeyPairs(deviceId);
        PublicKey agreementPublicKey = getPublicKey(agreementAlias(deviceId));
        PublicKey signingPublicKey = getPublicKey(signingAlias(deviceId));
        byte[] agreementBytes = agreementPublicKey.getEncoded();
        byte[] signingBytes = signingPublicKey.getEncoded();
        byte[] fingerprintBytes = sha256(concatenate(agreementBytes, signingBytes));
        byte[] signature = sign(deviceId, agreementBytes, signingBytes);
        return new DeviceIdentity(
                deviceId,
                KEY_VERSION,
                agreementBytes,
                signingBytes,
                signature,
                Base64Url.encode(fingerprintBytes));
    }

    public byte[] deriveSharedSecret(UUID deviceId, byte[] peerPublicKey) throws GeneralSecurityException {
        KeyAgreement agreement;
        try {
            agreement = KeyAgreement.getInstance("ECDH", ANDROID_KEYSTORE);
        } catch (GeneralSecurityException unavailableInKeyStoreProvider) {
            // Some emulator/provider combinations expose ECDH through the default provider.
            agreement = KeyAgreement.getInstance("ECDH");
        }
        agreement.init(getPrivateKey(agreementAlias(deviceId)));
        agreement.doPhase(MessageCrypto.decodeEcPublicKey(peerPublicKey), true);
        return agreement.generateSecret();
    }

    public String defaultDeviceLabel() {
        String model = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        return model.isEmpty() ? "Android emulator" : model.substring(0, Math.min(model.length(), 80));
    }

    @SuppressLint("ApplySharedPref") // Must persist device ID before registering its Keystore key bundle.
    private UUID getOrCreateDeviceId() {
        String stored = preferences.getString(DEVICE_ID, null);
        if (stored != null) {
            try {
                return UUID.fromString(stored);
            } catch (IllegalArgumentException ignored) {
                // A malformed local preference is replaced; it never contains a secret.
            }
        }
        UUID created = UUID.randomUUID();
        preferences.edit().putString(DEVICE_ID, created.toString()).commit();
        return created;
    }

    private void ensureKeyPairs(UUID deviceId) throws GeneralSecurityException {
        KeyStore keyStore = loadKeyStore();
        if (!keyStore.containsAlias(agreementAlias(deviceId))) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE);
            KeyGenParameterSpec specification = new KeyGenParameterSpec.Builder(
                    agreementAlias(deviceId), KeyProperties.PURPOSE_AGREE_KEY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .build();
            generator.initialize(specification);
            generator.generateKeyPair();
        }
        if (!keyStore.containsAlias(signingAlias(deviceId))) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE);
            KeyGenParameterSpec specification = new KeyGenParameterSpec.Builder(
                    signingAlias(deviceId), KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build();
            generator.initialize(specification);
            generator.generateKeyPair();
        }
    }

    private PublicKey getPublicKey(String alias) throws GeneralSecurityException {
        KeyStore keyStore = loadKeyStore();
        if (keyStore.getCertificate(alias) == null) {
            throw new GeneralSecurityException("Device key was unavailable.");
        }
        return keyStore.getCertificate(alias).getPublicKey();
    }

    private PrivateKey getPrivateKey(String alias) throws GeneralSecurityException {
        KeyStore keyStore = loadKeyStore();
        KeyStore.Entry entry = keyStore.getEntry(alias, null);
        if (!(entry instanceof KeyStore.PrivateKeyEntry privateKeyEntry)) {
            throw new GeneralSecurityException("Device private key was unavailable.");
        }
        return privateKeyEntry.getPrivateKey();
    }

    private static KeyStore loadKeyStore() throws GeneralSecurityException {
        try {
            KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
            keyStore.load(null);
            return keyStore;
        } catch (IOException exception) {
            throw new GeneralSecurityException("Unable to load Android Keystore.", exception);
        }
    }

    private byte[] sign(UUID deviceId, byte[] agreementPublicKey, byte[] signingPublicKey)
            throws GeneralSecurityException {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(getPrivateKey(signingAlias(deviceId)));
        signer.update(keyBundlePayload(deviceId, agreementPublicKey, signingPublicKey));
        return signer.sign();
    }

    private static String agreementAlias(UUID deviceId) {
        return AGREEMENT_ALIAS_PREFIX + deviceId;
    }

    private static String signingAlias(UUID deviceId) {
        return SIGNING_ALIAS_PREFIX + deviceId;
    }

    private static byte[] keyBundlePayload(UUID deviceId, byte[] agreementPublicKey, byte[] signingPublicKey) {
        byte[] prefix = ("chatapp-v1|device-bundle|" + deviceId + "|" + KEY_VERSION + "|")
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(prefix.length + 8 + agreementPublicKey.length + signingPublicKey.length);
        buffer.put(prefix);
        buffer.putInt(agreementPublicKey.length);
        buffer.put(agreementPublicKey);
        buffer.putInt(signingPublicKey.length);
        buffer.put(signingPublicKey);
        return buffer.array();
    }

    private static byte[] concatenate(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static byte[] sha256(byte[] input) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(input);
    }

    public static final class DeviceIdentity {
        private final UUID deviceId;
        private final int keyVersion;
        private final byte[] agreementPublicKey;
        private final byte[] signingPublicKey;
        private final byte[] publicKeySignature;
        private final String fingerprint;

        private DeviceIdentity(
                UUID deviceId,
                int keyVersion,
                byte[] agreementPublicKey,
                byte[] signingPublicKey,
                byte[] publicKeySignature,
                String fingerprint) {
            this.deviceId = deviceId;
            this.keyVersion = keyVersion;
            this.agreementPublicKey = agreementPublicKey.clone();
            this.signingPublicKey = signingPublicKey.clone();
            this.publicKeySignature = publicKeySignature.clone();
            this.fingerprint = fingerprint;
        }

        public UUID deviceId() {
            return deviceId;
        }

        public int keyVersion() {
            return keyVersion;
        }

        public byte[] agreementPublicKey() {
            return agreementPublicKey.clone();
        }

        public byte[] signingPublicKey() {
            return signingPublicKey.clone();
        }

        public byte[] publicKeySignature() {
            return publicKeySignature.clone();
        }

        public String fingerprint() {
            return fingerprint;
        }
    }
}
