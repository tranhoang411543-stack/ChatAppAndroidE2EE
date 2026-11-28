package com.chatapp.android.storage;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.chatapp.android.crypto.Base64Url;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Keeps a restartable registration; the post-OTP setup credential is encrypted. */
public final class PendingRegistrationStore {
    private static final String KEY_ALIAS = "chatapp.registration-setup.v1";
    private final SharedPreferences preferences;

    public PendingRegistrationStore(Context context) {
        preferences = context.getApplicationContext().getSharedPreferences("chatapp_pending_registration", Context.MODE_PRIVATE);
    }

    @SuppressLint("ApplySharedPref")
    public synchronized void savePending(String email, UUID registrationId) throws GeneralSecurityException {
        if (!preferences.edit().clear().putString("email", email)
                .putString("registration_id", registrationId.toString()).commit()) {
            throw new GeneralSecurityException("Unable to save pending registration.");
        }
    }

    @SuppressLint("ApplySharedPref")
    public synchronized void saveSetup(UUID expectedRegistrationId, UUID userId, String token) throws GeneralSecurityException {
        try {
            String id = preferences.getString("registration_id", null);
            if (id == null || expectedRegistrationId == null || !id.equals(expectedRegistrationId.toString())) {
                throw new GeneralSecurityException("Pending registration changed.");
            }
            JSONObject data = new JSONObject().put("userId", userId.toString()).put("token", token);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            cipher.updateAAD(("chatapp-registration-setup|" + id).getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
            if (!preferences.edit().putBoolean("verified", true).putString("setup_nonce", Base64Url.encode(cipher.getIV()))
                    .putString("setup_ciphertext", Base64Url.encode(encrypted)).commit()) {
                throw new GeneralSecurityException("Unable to save registration setup.");
            }
        } catch (GeneralSecurityException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new GeneralSecurityException("Unable to protect registration setup.", exception);
        }
    }

    public synchronized Pending read() {
        String email = preferences.getString("email", null);
        String id = preferences.getString("registration_id", null);
        if (email == null || id == null) return null;
        try {
            UUID registrationId = UUID.fromString(id);
            boolean verified = preferences.getBoolean("verified", false);
            String nonce = preferences.getString("setup_nonce", null);
            String encrypted = preferences.getString("setup_ciphertext", null);
            if (nonce == null || encrypted == null) return new Pending(email, registrationId, null, null, verified);
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64Url.decode(nonce)));
                cipher.updateAAD(("chatapp-registration-setup|" + id).getBytes(StandardCharsets.UTF_8));
                JSONObject data = new JSONObject(new String(cipher.doFinal(Base64Url.decode(encrypted)), StandardCharsets.UTF_8));
                return new Pending(email, registrationId, UUID.fromString(data.getString("userId")), data.getString("token"), verified);
            } catch (Exception invalidSetup) {
                clearSetup();
                return new Pending(email, registrationId, null, null, verified);
            }
        } catch (IllegalArgumentException invalidId) {
            clear();
            return null;
        }
    }

    @SuppressLint("ApplySharedPref")
    public synchronized void clearSetup() {
        preferences.edit().remove("setup_nonce").remove("setup_ciphertext").commit();
    }

    @SuppressLint("ApplySharedPref")
    public synchronized void clear() {
        preferences.edit().clear().commit();
    }

    private SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) return (SecretKey) store.getKey(KEY_ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(128).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    public static final class Pending {
        public final String email;
        public final UUID registrationId;
        public final UUID userId;
        public final String setupToken;
        public final boolean verified;

        Pending(String email, UUID registrationId, UUID userId, String setupToken, boolean verified) {
            this.email = email;
            this.registrationId = registrationId;
            this.userId = userId;
            this.setupToken = setupToken;
            this.verified = verified;
        }
    }
}
