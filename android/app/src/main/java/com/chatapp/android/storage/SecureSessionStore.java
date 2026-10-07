package com.chatapp.android.storage;

import android.content.Context;
import android.content.SharedPreferences;
import android.annotation.SuppressLint;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.model.Session;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Instant;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/**
 * Stores opaque auth tokens as AES-GCM-128 ciphertext protected by a non-exportable
 * Android Keystore key. The device UUID is deliberately part of the encrypted payload.
 */
public final class SecureSessionStore {
    private static final String PREFERENCES = "chatapp_secure_session";
    private static final String KEY_ALIAS = "chatapp.local-session.v1";
    private static final String CIPHERTEXT = "ciphertext";
    private static final String NONCE = "nonce";
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final SharedPreferences preferences;

    public SecureSessionStore(Context context) {
        preferences = context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    public synchronized void save(Session session) throws GeneralSecurityException {
        try {
            JSONObject value = new JSONObject();
            value.put("userId", session.userId().toString());
            value.put("deviceId", session.deviceId().toString());
            value.put("accessToken", session.accessToken());
            value.put("accessExpiresAt", session.accessExpiresAt().toString());
            value.put("refreshToken", session.refreshToken());
            value.put("refreshExpiresAt", session.refreshExpiresAt().toString());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] nonce = cipher.getIV();
            if (nonce == null || nonce.length != GCM_NONCE_BYTES) {
                throw new GeneralSecurityException("Android Keystore did not return a valid AES-GCM nonce.");
            }
            cipher.updateAAD("chatapp-v1|session".getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = cipher.doFinal(value.toString().getBytes(StandardCharsets.UTF_8));
            if (!preferences.edit()
                    .putString(CIPHERTEXT, Base64Url.encode(ciphertext))
                    .putString(NONCE, Base64Url.encode(nonce))
                    .commit()) {
                throw new GeneralSecurityException("Unable to persist the encrypted session.");
            }
        } catch (GeneralSecurityException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new GeneralSecurityException("Unable to serialize the encrypted session.", exception);
        }
    }

    public synchronized Session readOrNull() {
        String encodedCiphertext = preferences.getString(CIPHERTEXT, null);
        String encodedNonce = preferences.getString(NONCE, null);
        if (encodedCiphertext == null || encodedNonce == null) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    getOrCreateKey(),
                    new GCMParameterSpec(GCM_TAG_BITS, Base64Url.decode(encodedNonce)));
            cipher.updateAAD("chatapp-v1|session".getBytes(StandardCharsets.UTF_8));
            JSONObject value = new JSONObject(new String(cipher.doFinal(Base64Url.decode(encodedCiphertext)), StandardCharsets.UTF_8));
            return new Session(
                    UUID.fromString(value.getString("userId")),
                    UUID.fromString(value.getString("deviceId")),
                    value.getString("accessToken"),
                    Instant.parse(value.getString("accessExpiresAt")),
                    value.getString("refreshToken"),
                    Instant.parse(value.getString("refreshExpiresAt")));
        } catch (Exception invalidOrUnavailableKey) {
            // A key may be invalidated by lock-screen changes or a restored preference backup.
            // Do not retain undecipherable bearer data.
            clear();
            return null;
        }
    }

    /** Atomically refreshes a bearer only if the same account/device session is still installed. */
    public synchronized boolean saveIfCurrent(Session expected, Session refreshed)
            throws GeneralSecurityException {
        Session current = readOrNull();
        if (current == null || expected == null || refreshed == null
                || !current.userId().equals(expected.userId())
                || !current.deviceId().equals(expected.deviceId())
                || !java.util.Objects.equals(current.refreshToken(), expected.refreshToken())
                || !refreshed.userId().equals(expected.userId())
                || !refreshed.deviceId().equals(expected.deviceId())) {
            return false;
        }
        save(refreshed);
        return true;
    }

    public synchronized void clearIfCurrent(Session expected) {
        Session current = readOrNull();
        if (current != null && expected != null
                && current.userId().equals(expected.userId())
                && current.deviceId().equals(expected.deviceId())
                && java.util.Objects.equals(current.refreshToken(), expected.refreshToken())) {
            clear();
        }
    }

    @SuppressLint("ApplySharedPref") // Logout must remove the local bearer before returning control to the UI.
    public synchronized void clear() {
        preferences.edit().clear().commit();
    }

    private SecretKey getOrCreateKey() throws GeneralSecurityException {
        KeyStore keyStore = loadKeyStore();
        if (keyStore.containsAlias(KEY_ALIAS)) {
            SecretKey existing = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
            if (existing == null) {
                throw new GeneralSecurityException("Session key was unavailable.");
            }
            return existing;
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(128)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    private static KeyStore loadKeyStore() throws GeneralSecurityException {
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            return keyStore;
        } catch (IOException exception) {
            throw new GeneralSecurityException("Unable to load Android Keystore.", exception);
        }
    }
}
