package com.chatapp.android.crypto;

import android.content.Context;
import android.content.SharedPreferences;
import android.annotation.SuppressLint;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.chatapp.android.model.Models;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.KeyAgreement;

/**
 * Owns account-scoped Android-device identities. Private keys stay in Android Keystore and
 * are never serialized into the database, network request, backup, or debug log. Only a hash
 * of the login identifier is used as the SharedPreferences key for each account identity.
 */
public final class DeviceIdentityManager {
    private static final String STORE_NAME = "chatapp_device_identity";
    private static final String DEVICE_ID = "device_id";
    private static final String LEGACY_DEVICE_ID = "legacy_device_id";
    private static final String ACCOUNT_DEVICE_ID_PREFIX = "account_device_id_";
    private static final String REGISTRATION_DEVICE_ID_PREFIX = "registration_device_id_";
    private static final Object REGISTRATION_IDENTITY_LOCK = new Object();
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
        UUID deviceId = getOrCreateDeviceId(DEVICE_ID);
        if (readDeviceId(LEGACY_DEVICE_ID) == null) {
            storeDeviceId(LEGACY_DEVICE_ID, deviceId);
        }
        return buildIdentity(deviceId);
    }

    public synchronized DeviceIdentity getOrCreateForAccount(String accountIdentifier)
            throws GeneralSecurityException {
        String preferenceKey = accountDevicePreferenceKey(accountIdentifier);
        UUID deviceId = readDeviceId(preferenceKey);
        if (deviceId == null) {
            UUID legacyDeviceId = readDeviceId(LEGACY_DEVICE_ID);
            deviceId = legacyDeviceId != null ? legacyDeviceId : getOrCreateDeviceId(DEVICE_ID);
            storeDeviceId(preferenceKey, deviceId);
        }
        return buildIdentity(deviceId);
    }

    public synchronized DeviceIdentity createFreshForAccount(String accountIdentifier)
            throws GeneralSecurityException {
        String preferenceKey = accountDevicePreferenceKey(accountIdentifier);
        UUID deviceId = UUID.randomUUID();
        storeDeviceId(preferenceKey, deviceId);
        return buildIdentity(deviceId);
    }

    /** A verified registration gets its own identity; retries keep the same key pair. */
    @SuppressLint("ApplySharedPref")
    public DeviceIdentity getOrCreateForRegistration(String accountIdentifier, UUID registrationId)
            throws GeneralSecurityException {
        synchronized (REGISTRATION_IDENTITY_LOCK) {
            if (registrationId == null) throw new GeneralSecurityException("Registration is missing.");
            String registrationKey = REGISTRATION_DEVICE_ID_PREFIX + registrationId;
            UUID deviceId = readDeviceId(registrationKey);
            if (deviceId == null) deviceId = UUID.randomUUID();
            if (!preferences.edit().putString(registrationKey, deviceId.toString())
                    .putString(accountDevicePreferenceKey(accountIdentifier), deviceId.toString()).commit()) {
                throw new GeneralSecurityException("Unable to persist device identity.");
            }
            return buildIdentity(deviceId);
        }
    }

    public synchronized void activate(UUID deviceId) throws GeneralSecurityException {
        storeDeviceId(DEVICE_ID, deviceId);
        if (readDeviceId(LEGACY_DEVICE_ID) == null) {
            storeDeviceId(LEGACY_DEVICE_ID, deviceId);
        }
    }

    /** Deletes the Android Keystore identity and local device-id references for a switched-out device. */
    public synchronized void forgetDevice(UUID deviceId) throws GeneralSecurityException {
        if (deviceId == null) return;
        KeyStore keyStore = loadKeyStore();
        keyStore.deleteEntry(agreementAlias(deviceId));
        keyStore.deleteEntry(signingAlias(deviceId));
        String value = deviceId.toString();
        SharedPreferences.Editor editor = preferences.edit();
        for (var entry : preferences.getAll().entrySet()) {
            if (value.equals(entry.getValue())) editor.remove(entry.getKey());
        }
        if (!editor.commit()) throw new GeneralSecurityException("Unable to clear the local device identity.");
    }

    private DeviceIdentity buildIdentity(UUID deviceId) throws GeneralSecurityException {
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

    /** Verifies the server-returned key bundle before it is used in an ECDH agreement. */
    public static void verifyRemoteBundle(com.chatapp.android.model.Models.RemoteDevice device)
            throws GeneralSecurityException {
        if (device == null || device.deviceId == null || device.userId == null || device.keyVersion < 1) {
            throw new GeneralSecurityException("Remote device key bundle is incomplete.");
        }
        byte[] agreementBytes = Base64Url.decode(device.agreementPublicKey);
        byte[] signingBytes = Base64Url.decode(device.signingPublicKey);
        byte[] signatureBytes = Base64Url.decode(device.publicKeySignature);
        PublicKey agreementPublic = MessageCrypto.decodeEcPublicKey(agreementBytes);
        PublicKey signingPublic = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(signingBytes));
        if (!(agreementPublic instanceof ECPublicKey agreementEc) ||
                !(signingPublic instanceof ECPublicKey signingEc) ||
                agreementEc.getParams().getOrder().bitLength() != 256 ||
                signingEc.getParams().getOrder().bitLength() != 256) {
            throw new GeneralSecurityException("Remote device key bundle must use P-256.");
        }
        String computedFingerprint = Base64Url.encode(sha256(concatenate(agreementBytes, signingBytes)));
        if (!MessageDigest.isEqual(computedFingerprint.getBytes(StandardCharsets.US_ASCII),
                device.fingerprint.getBytes(StandardCharsets.US_ASCII))) {
            throw new GeneralSecurityException("Remote device fingerprint does not match its public keys.");
        }
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(signingPublic);
        verifier.update(keyBundlePayload(device.deviceId, device.keyVersion, agreementBytes, signingBytes));
        if (!verifier.verify(signatureBytes)) {
            throw new GeneralSecurityException("Remote device key signature is invalid.");
        }
    }

    public LoginProof createLoginProof(UUID deviceId) throws GeneralSecurityException {
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(getPrivateKey(signingAlias(deviceId)));
        signer.update(loginProofPayload(deviceId, nonce));
        return new LoginProof(Base64Url.encode(nonce), Base64Url.encode(signer.sign()));
    }

    /** Signs account-key metadata with this device's non-exportable signing identity. */
    public byte[] sign(UUID deviceId, byte[] payload) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(getPrivateKey(signingAlias(deviceId)));
        signer.update(payload);
        return signer.sign();
    }

    public static boolean verifySignature(byte[] signingPublicKey, byte[] payload, byte[] signature)
            throws GeneralSecurityException {
        PublicKey key = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(signingPublicKey));
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update(payload);
        return verifier.verify(signature);
    }

    /** Verifies an account ECDH public key certificate signed by one of the account's devices. */
    public static byte[] verifyRemoteAccountKeyBundle(com.chatapp.android.model.Models.RemoteDevice device)
            throws GeneralSecurityException {
        if (device == null || device.userId == null || device.accountPublicKey == null
                || device.accountKeySignature == null || device.accountKeySigningPublicKey == null
                || device.accountKeyVersion < 1 || device.accountKeySignerDeviceId == null
                || device.accountKeySignerDevice == null) {
            throw new GeneralSecurityException("Remote account ECDH bundle is incomplete.");
        }
        Models.RemoteDevice signerDevice = device.accountKeySignerDevice;
        if (!device.userId.equals(signerDevice.userId)
                || !device.accountKeySignerDeviceId.equals(signerDevice.deviceId)) {
            throw new GeneralSecurityException("Account ECDH signer identity is invalid.");
        }
        verifyRemoteBundle(signerDevice);
        byte[] publicBytes = Base64Url.decode(device.accountPublicKey);
        byte[] signatureBytes = Base64Url.decode(device.accountKeySignature);
        byte[] signerBytes = Base64Url.decode(device.accountKeySigningPublicKey);
        PublicKey accountPublic = MessageCrypto.decodeEcPublicKey(publicBytes);
        PublicKey signer = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(signerBytes));
        byte[] signerBundleKey = Base64Url.decode(signerDevice.signingPublicKey);
        if (!MessageDigest.isEqual(signerBytes, signerBundleKey)) {
            throw new GeneralSecurityException("Account ECDH signer key does not match its device bundle.");
        }
        if (!(accountPublic instanceof ECPublicKey accountEc) || !(signer instanceof ECPublicKey signerEc)
                || accountEc.getParams().getOrder().bitLength() != 256
                || signerEc.getParams().getOrder().bitLength() != 256) {
            throw new GeneralSecurityException("Remote account ECDH bundle must use P-256.");
        }
        byte[] payload = accountKeyPayload(device.userId, device.accountKeyVersion, publicBytes);
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(signer);
        verifier.update(payload);
        if (!verifier.verify(signatureBytes)) {
            throw new GeneralSecurityException("Remote account ECDH signature is invalid.");
        }
        return publicBytes;
    }

    public String defaultDeviceLabel() {
        String model = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        return model.isEmpty() ? "Android emulator" : model.substring(0, Math.min(model.length(), 80));
    }

    private UUID getOrCreateDeviceId(String preferenceKey) throws GeneralSecurityException {
        UUID stored = readDeviceId(preferenceKey);
        if (stored != null) return stored;
        UUID created = UUID.randomUUID();
        storeDeviceId(preferenceKey, created);
        return created;
    }

    private UUID readDeviceId(String preferenceKey) {
        String stored = preferences.getString(preferenceKey, null);
        if (stored == null) return null;
        try {
            return UUID.fromString(stored);
        } catch (IllegalArgumentException ignored) {
            // A malformed local preference is replaced; it never contains a secret.
            return null;
        }
    }

    @SuppressLint("ApplySharedPref") // Persist the ID before registering its Keystore key bundle.
    private void storeDeviceId(String preferenceKey, UUID deviceId) throws GeneralSecurityException {
        if (!preferences.edit().putString(preferenceKey, deviceId.toString()).commit()) {
            throw new GeneralSecurityException("Unable to persist device identity.");
        }
    }

    private String accountDevicePreferenceKey(String accountIdentifier) throws GeneralSecurityException {
        String value = accountIdentifier == null ? "" : accountIdentifier.trim();
        if (value.isEmpty()) throw new GeneralSecurityException("Account identifier is empty.");
        String normalized;
        if (value.contains("@")) {
            normalized = value.toLowerCase(Locale.ROOT);
        } else {
            StringBuilder digits = new StringBuilder();
            for (int index = 0; index < value.length(); index++) {
                char current = value.charAt(index);
                if (current >= '0' && current <= '9') digits.append(current);
            }
            normalized = digits.length() > 0 ? digits.toString() : value.toLowerCase(Locale.ROOT);
        }
        byte[] digest = sha256(("chatapp-device-account-v1|" + normalized)
                .getBytes(StandardCharsets.UTF_8));
        StringBuilder key = new StringBuilder(ACCOUNT_DEVICE_ID_PREFIX);
        for (byte part : digest) key.append(String.format(Locale.ROOT, "%02x", part & 0xff));
        return key.toString();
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
        signer.update(keyBundlePayload(deviceId, KEY_VERSION, agreementPublicKey, signingPublicKey));
        return signer.sign();
    }

    private static String agreementAlias(UUID deviceId) {
        return AGREEMENT_ALIAS_PREFIX + deviceId;
    }

    private static String signingAlias(UUID deviceId) {
        return SIGNING_ALIAS_PREFIX + deviceId;
    }

    private static byte[] keyBundlePayload(UUID deviceId, byte[] agreementPublicKey, byte[] signingPublicKey) {
        return keyBundlePayload(deviceId, KEY_VERSION, agreementPublicKey, signingPublicKey);
    }

    private static byte[] keyBundlePayload(
            UUID deviceId, int keyVersion, byte[] agreementPublicKey, byte[] signingPublicKey) {
        byte[] prefix = ("chatapp-v1|device-bundle|" + deviceId + "|" + keyVersion + "|")
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(prefix.length + 8 + agreementPublicKey.length + signingPublicKey.length);
        buffer.put(prefix);
        buffer.putInt(agreementPublicKey.length);
        buffer.put(agreementPublicKey);
        buffer.putInt(signingPublicKey.length);
        buffer.put(signingPublicKey);
        return buffer.array();
    }

    private static byte[] accountKeyPayload(UUID userId, int keyVersion, byte[] publicKey) {
        String encoded = Base64Url.encode(publicKey);
        return ("chatapp-v1|account-ecdh|" + userId + "|" + keyVersion + "|" + encoded)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] loginProofPayload(UUID deviceId, byte[] nonce) {
        byte[] prefix = ("chatapp-v1|login-proof|" + deviceId + "|").getBytes(StandardCharsets.UTF_8);
        return concatenate(prefix, nonce);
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

    public static final class LoginProof {
        private final String nonce;
        private final String signature;

        private LoginProof(String nonce, String signature) {
            this.nonce = nonce;
            this.signature = signature;
        }

        public String nonce() {
            return nonce;
        }

        public String signature() {
            return signature;
        }
    }
}
