package com.chatapp.android.storage;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Keeps an ECDH friendship secret encrypted under a device-only Android Keystore key. */
public final class FriendshipKeyStore {
    private static final String KEY_ALIAS = "chatapp.friendship-key.v3";
    private static final int NONCE_BYTES = 12;
    private final File directory;

    public FriendshipKeyStore(Context context) {
        directory = new File(context.getApplicationContext().getNoBackupFilesDir(), "friendship-keys-v3");
    }

    public synchronized void save(UUID ownDeviceId, UUID friendUserId, byte[] pairKey)
            throws GeneralSecurityException, IOException {
        if (ownDeviceId == null || friendUserId == null || pairKey == null || pairKey.length != 32) {
            throw new GeneralSecurityException("Friendship key is invalid.");
        }
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("Unable to create private key storage.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] nonce = cipher.getIV();
        if (nonce == null || nonce.length != NONCE_BYTES) throw new GeneralSecurityException("Invalid local key nonce.");
        cipher.updateAAD(aad(ownDeviceId, friendUserId));
        byte[] ciphertext = cipher.doFinal(pairKey);
        File temporary = new File(directory, name(ownDeviceId, friendUserId) + ".tmp");
        File target = new File(directory, name(ownDeviceId, friendUserId) + ".key");
        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(ByteBuffer.allocate(NONCE_BYTES + ciphertext.length).put(nonce).put(ciphertext).array());
            output.getFD().sync();
        } finally {
            java.util.Arrays.fill(nonce, (byte) 0);
            java.util.Arrays.fill(ciphertext, (byte) 0);
        }
        if (target.exists() && !target.delete()) throw new IOException("Unable to replace a local key record.");
        if (!temporary.renameTo(target)) throw new IOException("Unable to save a local key record.");
    }

    public synchronized byte[] load(UUID ownDeviceId, UUID friendUserId)
            throws GeneralSecurityException, IOException {
        File target = new File(directory, name(ownDeviceId, friendUserId) + ".key");
        if (!target.isFile()) return null;
        byte[] record = java.nio.file.Files.readAllBytes(target.toPath());
        if (record.length <= NONCE_BYTES + 16) throw new GeneralSecurityException("Local key record is invalid.");
        byte[] nonce = java.util.Arrays.copyOfRange(record, 0, NONCE_BYTES);
        byte[] ciphertext = java.util.Arrays.copyOfRange(record, NONCE_BYTES, record.length);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad(ownDeviceId, friendUserId));
            byte[] key = cipher.doFinal(ciphertext);
            if (key.length != 32) {
                java.util.Arrays.fill(key, (byte) 0);
                throw new GeneralSecurityException("Local friendship key has an invalid size.");
            }
            return key;
        } finally {
            java.util.Arrays.fill(nonce, (byte) 0);
            java.util.Arrays.fill(ciphertext, (byte) 0);
            java.util.Arrays.fill(record, (byte) 0);
        }
    }

    /** Clears device-scoped friendship keys when this device is permanently switched out. */
    public synchronized void clearAll() throws GeneralSecurityException, IOException {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && !file.delete()) {
                    throw new IOException("Unable to clear a local friendship key.");
                }
            }
        }
        KeyStore keyStore;
        try {
            keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            keyStore.deleteEntry(KEY_ALIAS);
        } catch (Exception exception) {
            throw new GeneralSecurityException("Unable to clear the local friendship key wrapper.", exception);
        }
    }

    private SecretKey getOrCreateKey() throws GeneralSecurityException {
        KeyStore keyStore;
        try {
            keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
        } catch (Exception exception) {
            throw new GeneralSecurityException("Android Keystore is unavailable.", exception);
        }
        if (keyStore.containsAlias(KEY_ALIAS)) {
            SecretKey existing = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
            if (existing != null) return existing;
            throw new GeneralSecurityException("Local friendship key is unavailable.");
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    private static byte[] aad(UUID ownDeviceId, UUID friendUserId) {
        return ("chatapp-v3|friendship-key|" + ownDeviceId + "|" + friendUserId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String name(UUID ownDeviceId, UUID friendUserId) {
        return ownDeviceId + "-" + friendUserId;
    }
}
