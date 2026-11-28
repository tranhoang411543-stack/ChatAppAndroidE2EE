package com.chatapp.android.crypto;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Small HKDF-SHA-256 implementation for ECDH-derived keys and protocol key separation. */
public final class HkdfSha256 {
    private static final String HMAC_SHA_256 = "HmacSHA256";
    private static final int HASH_LENGTH = 32;

    private HkdfSha256() {
    }

    public static byte[] derive(byte[] inputKeyMaterial, byte[] salt, byte[] info, int length)
            throws GeneralSecurityException {
        if (length < 1 || length > 255 * HASH_LENGTH) {
            throw new GeneralSecurityException("Invalid HKDF output size.");
        }

        Mac mac = Mac.getInstance(HMAC_SHA_256);
        byte[] normalizedSalt = salt == null ? new byte[HASH_LENGTH] : salt;
        mac.init(new SecretKeySpec(normalizedSalt, HMAC_SHA_256));
        byte[] pseudorandomKey = mac.doFinal(inputKeyMaterial);
        try {
            byte[] result = new byte[length];
            byte[] previous = new byte[0];
            int offset = 0;
            for (int counter = 1; offset < length; counter++) {
                mac.init(new SecretKeySpec(pseudorandomKey, HMAC_SHA_256));
                mac.update(previous);
                mac.update(info);
                mac.update((byte) counter);
                previous = mac.doFinal();
                int copyLength = Math.min(previous.length, length - offset);
                System.arraycopy(previous, 0, result, offset, copyLength);
                offset += copyLength;
            }
            Arrays.fill(previous, (byte) 0);
            return result;
        } finally {
            Arrays.fill(pseudorandomKey, (byte) 0);
            if (salt == null) {
                Arrays.fill(normalizedSalt, (byte) 0);
            }
        }
    }
}
