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

/** Stores conversation root keys as AES-GCM ciphertext under a non-exportable Android Keystore key. */
public final class ConversationKeyStore {
    private static final String KEY_ALIAS = "chatapp.group-content.local";
    private static final int NONCE_BYTES = 12;
    private final File directory;

    public ConversationKeyStore(Context context) {
        directory = new File(context.getApplicationContext().getNoBackupFilesDir(), "unified-group-keys");
    }

    public synchronized void save(UUID deviceId, UUID keyId, byte[] rootKey)
            throws GeneralSecurityException, IOException {
        if (rootKey == null || rootKey.length != 16 || keyId == null || deviceId == null) {
            throw new GeneralSecurityException("Conversation root key is invalid.");
        }
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("Unable to create private key storage.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] nonce = cipher.getIV();
        if (nonce == null || nonce.length != NONCE_BYTES) throw new GeneralSecurityException("Invalid local key nonce.");
        cipher.updateAAD(aad(deviceId, keyId));
        byte[] ciphertext = cipher.doFinal(rootKey);
        File temporary = new File(directory, name(deviceId, keyId) + ".tmp");
        File target = new File(directory, name(deviceId, keyId) + ".key");
        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(ByteBuffer.allocate(NONCE_BYTES + ciphertext.length).put(nonce).put(ciphertext).array());
            output.getFD().sync();
        }
        if (target.exists() && !target.delete()) throw new IOException("Unable to replace a local key record.");
        if (!temporary.renameTo(target)) throw new IOException("Unable to save a local key record.");
    }

    public synchronized byte[] load(UUID deviceId, UUID keyId)
            throws GeneralSecurityException, IOException {
        File target = new File(directory, name(deviceId, keyId) + ".key");
        if (!target.isFile()) return null;
        byte[] record = java.nio.file.Files.readAllBytes(target.toPath());
        if (record.length <= NONCE_BYTES + 16) throw new GeneralSecurityException("Local key record is invalid.");
        byte[] nonce = java.util.Arrays.copyOfRange(record, 0, NONCE_BYTES);
        byte[] ciphertext = java.util.Arrays.copyOfRange(record, NONCE_BYTES, record.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad(deviceId, keyId));
        byte[] rootKey = cipher.doFinal(ciphertext);
        java.util.Arrays.fill(nonce, (byte) 0);
        java.util.Arrays.fill(ciphertext, (byte) 0);
        if (rootKey.length != 16) {
            java.util.Arrays.fill(rootKey, (byte) 0);
            throw new GeneralSecurityException("Local conversation key has an invalid size.");
        }
        return rootKey;
    }

    public synchronized void clearAll() {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) file.delete();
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
            throw new GeneralSecurityException("Local conversation key is unavailable.");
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

    private static byte[] aad(UUID deviceId, UUID keyId) {
        return ("chatapp|local-group-key|" + deviceId + "|" + keyId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String name(UUID deviceId, UUID keyId) {
        return deviceId + "-" + keyId;
    }
}
