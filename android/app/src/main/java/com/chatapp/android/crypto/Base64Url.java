package com.chatapp.android.crypto;

import android.util.Base64;

/** Base64url without padding, matching the backend wire format. */
public final class Base64Url {
    private static final int FLAGS = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;

    private Base64Url() {
    }

    public static String encode(byte[] value) {
        return Base64.encodeToString(value, FLAGS);
    }

    public static byte[] decode(String value) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Base64url value is required.");
        }
        return Base64.decode(value, FLAGS);
    }
}
