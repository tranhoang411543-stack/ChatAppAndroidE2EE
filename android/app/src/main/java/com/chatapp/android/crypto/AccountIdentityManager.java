package com.chatapp.android.crypto;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Stores one transferable account ECDH identity, encrypted at rest by a device Keystore key. */
public final class AccountIdentityManager {
    private static final int MAGIC = 0x43414B31; // CAK1
    private static final int VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String WRAPPING_ALIAS_PREFIX = "chatapp.account-wrap.v1.";

    private final Context appContext;
    private final File directory;

    public AccountIdentityManager(Context context) {
        appContext = context.getApplicationContext();
        directory = new File(appContext.getNoBackupFilesDir(), "account-ecdh");
    }

    public synchronized AccountIdentity loadOrCreate(UUID accountId) throws Exception {
        File file = accountFile(accountId);
        if (file.isFile()) return read(accountId, file);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        byte[] privateKey = pair.getPrivate().getEncoded();
        byte[] publicKey = pair.getPublic().getEncoded();
        try {
            persist(accountId, publicKey, privateKey);
            return new AccountIdentity(pair.getPrivate(), publicKey);
        } finally {
            Arrays.fill(privateKey, (byte) 0);
        }
    }

    public synchronized AccountIdentity load(UUID accountId) throws Exception {
        File file = accountFile(accountId);
        return file.isFile() ? read(accountId, file) : null;
    }

    public synchronized void importTransferred(UUID accountId, byte[] privateKeyPkcs8,
            byte[] publicKeyX509) throws Exception {
        if (accountId == null || privateKeyPkcs8 == null || publicKeyX509 == null) {
            throw new GeneralSecurityException("Transferred account key is incomplete.");
        }
        AccountIdentity imported = decodeAndVerify(privateKeyPkcs8, publicKeyX509);
        File file = accountFile(accountId);
        if (file.isFile()) {
            AccountIdentity existing = read(accountId, file);
            if (!MessageDigest.isEqual(existing.publicKey, publicKeyX509)) {
                throw new GeneralSecurityException("A different account key is already stored on this device.");
            }
            return;
        }
        persist(accountId, publicKeyX509, privateKeyPkcs8);
        // Force a successful decrypt before allowing the caller to acknowledge the transfer.
        read(accountId, file).privateKey.getAlgorithm();
    }

    public synchronized byte[] exportPrivateKey(UUID accountId) throws Exception {
        AccountIdentity identity = load(accountId);
        if (identity == null) throw new GeneralSecurityException("Account ECDH key is unavailable.");
        byte[] encoded = identity.privateKey.getEncoded();
        if (encoded == null || encoded.length == 0) {
            throw new GeneralSecurityException("Account ECDH key cannot be exported by this provider.");
        }
        return encoded;
    }

    public synchronized byte[] publicKey(UUID accountId) throws Exception {
        AccountIdentity identity = load(accountId);
        return identity == null ? null : identity.publicKey.clone();
    }

    public synchronized byte[] deriveSharedSecret(UUID accountId, byte[] peerPublicKey) throws Exception {
        AccountIdentity identity = load(accountId);
        if (identity == null) throw new GeneralSecurityException("Account ECDH key is unavailable.");
        PublicKey peer = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(peerPublicKey));
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(identity.privateKey);
        agreement.doPhase(peer, true);
        return agreement.generateSecret();
    }

    public synchronized byte[] sign(UUID accountId, byte[] payload) throws Exception {
        AccountIdentity identity = load(accountId);
        if (identity == null) throw new GeneralSecurityException("Account ECDH key is unavailable.");
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(identity.privateKey);
        signer.update(payload);
        return signer.sign();
    }

    public synchronized void clear(UUID accountId) throws Exception {
        if (accountId == null) return;
        File file = accountFile(accountId);
        if (file.exists() && !file.delete()) throw new GeneralSecurityException("Unable to clear account key file.");
        KeyStore keyStore = loadKeyStore();
        keyStore.deleteEntry(wrappingAlias(accountId));
    }

    private AccountIdentity read(UUID accountId, File file) throws Exception {
        byte[] record = Files.readAllBytes(file.toPath());
        byte[] publicKey = null;
        byte[] nonce = null;
        byte[] ciphertext = null;
        byte[] privateKey = null;
        try {
            ByteBuffer input = ByteBuffer.wrap(record);
            if (input.remaining() < 4 + 4 + NONCE_BYTES + 16 || input.getInt() != MAGIC) {
                throw new GeneralSecurityException("Account key file is invalid.");
            }
            int publicKeyLength = input.getInt();
            if (publicKeyLength < 80 || publicKeyLength > 512 || input.remaining() < publicKeyLength + NONCE_BYTES + 16) {
                throw new GeneralSecurityException("Account public key record is invalid.");
            }
            publicKey = new byte[publicKeyLength];
            input.get(publicKey);
            nonce = new byte[NONCE_BYTES];
            input.get(nonce);
            ciphertext = new byte[input.remaining()];
            input.get(ciphertext);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateWrappingKey(accountId), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(accountId, publicKey));
            privateKey = cipher.doFinal(ciphertext);
            return decodeAndVerify(privateKey, publicKey);
        } finally {
            Arrays.fill(record, (byte) 0);
            if (publicKey != null) Arrays.fill(publicKey, (byte) 0);
            if (nonce != null) Arrays.fill(nonce, (byte) 0);
            if (ciphertext != null) Arrays.fill(ciphertext, (byte) 0);
            if (privateKey != null) Arrays.fill(privateKey, (byte) 0);
        }
    }

    private void persist(UUID accountId, byte[] publicKey, byte[] privateKey) throws Exception {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new GeneralSecurityException("Unable to create account key storage.");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateWrappingKey(accountId));
        byte[] nonce = cipher.getIV();
        cipher.updateAAD(aad(accountId, publicKey));
        byte[] ciphertext = cipher.doFinal(privateKey);
        byte[] record = ByteBuffer.allocate(8 + publicKey.length + nonce.length + ciphertext.length)
                .putInt(MAGIC).putInt(publicKey.length).put(publicKey).put(nonce).put(ciphertext).array();
        File target = accountFile(accountId);
        File temporary = new File(directory, accountId + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(record);
            output.getFD().sync();
        } finally {
            Arrays.fill(record, (byte) 0);
            Arrays.fill(nonce, (byte) 0);
            Arrays.fill(ciphertext, (byte) 0);
        }
        if (target.exists() && !target.delete()) throw new GeneralSecurityException("Unable to replace account key file.");
        if (!temporary.renameTo(target)) throw new GeneralSecurityException("Unable to save account key file.");
    }

    private AccountIdentity decodeAndVerify(byte[] privateKey, byte[] publicKey) throws Exception {
        PrivateKey parsedPrivate = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(privateKey));
        PublicKey parsedPublic = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(publicKey));
        if (!(parsedPublic instanceof ECPublicKey ecPublic)
                || ecPublic.getParams().getOrder().bitLength() != 256
                || !"EC".equals(parsedPrivate.getAlgorithm())) {
            throw new GeneralSecurityException("Account ECDH key must use P-256.");
        }
        Signature signer = Signature.getInstance("SHA256withECDSA");
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        signer.initSign(parsedPrivate);
        signer.update(challenge);
        byte[] signature = signer.sign();
        signer.initVerify(parsedPublic);
        signer.update(challenge);
        boolean matches = signer.verify(signature);
        Arrays.fill(challenge, (byte) 0);
        Arrays.fill(signature, (byte) 0);
        if (!matches) throw new GeneralSecurityException("Account private and public keys do not match.");
        return new AccountIdentity(parsedPrivate, publicKey.clone());
    }

    private SecretKey getOrCreateWrappingKey(UUID accountId) throws Exception {
        KeyStore keyStore = loadKeyStore();
        String alias = wrappingAlias(accountId);
        if (keyStore.containsAlias(alias)) {
            SecretKey existing = (SecretKey) keyStore.getKey(alias, null);
            if (existing != null) return existing;
            throw new GeneralSecurityException("Account key wrapping key is unavailable.");
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    private static KeyStore loadKeyStore() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        return keyStore;
    }

    private File accountFile(UUID accountId) throws GeneralSecurityException {
        if (accountId == null) throw new GeneralSecurityException("Account ID is required.");
        return new File(directory, accountId + ".key");
    }

    private static String wrappingAlias(UUID accountId) {
        return WRAPPING_ALIAS_PREFIX + accountId;
    }

    private static byte[] aad(UUID accountId, byte[] publicKey) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] prefix = ("chatapp-v1|account-ecdh-local|" + accountId + "|" + VERSION + "|")
                .getBytes(StandardCharsets.UTF_8);
        output.write(prefix, 0, prefix.length);
        output.write(publicKey, 0, publicKey.length);
        return output.toByteArray();
    }

    public static final class AccountIdentity {
        private final PrivateKey privateKey;
        private final byte[] publicKey;

        private AccountIdentity(PrivateKey privateKey, byte[] publicKey) {
            this.privateKey = privateKey;
            this.publicKey = publicKey;
        }

        public byte[] publicKey() {
            return publicKey.clone();
        }
    }
}
