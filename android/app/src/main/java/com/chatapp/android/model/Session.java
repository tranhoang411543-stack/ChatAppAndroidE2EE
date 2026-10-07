package com.chatapp.android.model;

import java.time.Instant;
import java.util.UUID;

/** Opaque bearer tokens returned by the local backend; values are Keystore-wrapped at rest. */
public final class Session {
    private final UUID userId;
    private final UUID deviceId;
    private final String accessToken;
    private final Instant accessExpiresAt;
    private final String refreshToken;
    private final Instant refreshExpiresAt;

    public Session(
            UUID userId,
            UUID deviceId,
            String accessToken,
            Instant accessExpiresAt,
            String refreshToken,
            Instant refreshExpiresAt) {
        this.userId = userId;
        this.deviceId = deviceId;
        this.accessToken = accessToken;
        this.accessExpiresAt = accessExpiresAt;
        this.refreshToken = refreshToken;
        this.refreshExpiresAt = refreshExpiresAt;
    }

    public UUID userId() {
        return userId;
    }

    public UUID deviceId() {
        return deviceId;
    }

    public String accessToken() {
        return accessToken;
    }

    public Instant accessExpiresAt() {
        return accessExpiresAt;
    }

    public String refreshToken() {
        return refreshToken;
    }

    public Instant refreshExpiresAt() {
        return refreshExpiresAt;
    }

    public boolean canRefreshAt(Instant now) {
        return refreshToken != null && refreshExpiresAt != null && refreshExpiresAt.isAfter(now);
    }
}
