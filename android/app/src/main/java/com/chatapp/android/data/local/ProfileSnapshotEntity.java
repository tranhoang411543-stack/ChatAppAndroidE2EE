package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

import com.chatapp.android.model.Models;

import java.time.Instant;
import java.util.UUID;

/** Private snapshot of the currently authenticated user's profile, partitioned by account. */
@Entity(tableName = "profile_cache")
public final class ProfileSnapshotEntity {
    @PrimaryKey @NonNull public String accountId = "";
    @NonNull public String profileId = "";
    @NonNull public String handle = "";
    @NonNull public String displayName = "";
    @NonNull public String email = "";
    public boolean emailVerified;
    @NonNull public String phoneE164 = "";
    public boolean phoneVerified;
    @NonNull public String pendingPhoneE164 = "";
    @NonNull public String bio = "";
    @NonNull public String birthDate = "";
    @NonNull public String gender = "";
    public boolean hasAvatar;
    public String avatarUpdatedAt;
    public String snapshotAt;

    public ProfileSnapshotEntity() {
    }

    public static ProfileSnapshotEntity fromProfile(
            String accountId, Models.Profile profile, String snapshotAt) {
        if (profile == null || profile.id == null) throw new IllegalArgumentException("Profile ID is required.");
        ProfileSnapshotEntity entity = new ProfileSnapshotEntity();
        entity.accountId = required(accountId, "accountId");
        entity.profileId = profile.id.toString();
        entity.handle = nullToEmpty(profile.handle);
        entity.displayName = nullToEmpty(profile.displayName);
        entity.email = nullToEmpty(profile.email);
        entity.emailVerified = profile.emailVerified;
        entity.phoneE164 = nullToEmpty(profile.phoneE164);
        entity.phoneVerified = profile.phoneVerified;
        entity.pendingPhoneE164 = nullToEmpty(profile.pendingPhoneE164);
        entity.bio = nullToEmpty(profile.bio);
        entity.birthDate = nullToEmpty(profile.birthDate);
        entity.gender = nullToEmpty(profile.gender);
        entity.hasAvatar = profile.hasAvatar;
        entity.avatarUpdatedAt = profile.avatarUpdatedAt == null ? null : profile.avatarUpdatedAt.toString();
        entity.snapshotAt = snapshotAt;
        return entity;
    }

    public Models.Profile toProfile() {
        return new Models.Profile(
                UUID.fromString(profileId),
                handle,
                displayName,
                email,
                emailVerified,
                phoneE164,
                phoneVerified,
                pendingPhoneE164,
                bio,
                birthDate,
                gender,
                hasAvatar,
                avatarUpdatedAt == null || avatarUpdatedAt.isBlank() ? null : Instant.parse(avatarUpdatedAt));
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }
}
