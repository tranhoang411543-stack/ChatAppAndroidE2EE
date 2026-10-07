-- Keep Flyway history immutable: V1 enforced a single active device, while the E2EE envelope model already supports more.
DROP INDEX IF EXISTS uq_active_device_per_user;
ALTER TABLE devices DROP CONSTRAINT IF EXISTS uq_device_key_version;
ALTER TABLE devices ADD CONSTRAINT uq_devices_fingerprint UNIQUE (fingerprint);
CREATE INDEX idx_devices_user_status ON devices (user_id, device_status);
CREATE INDEX idx_auth_sessions_user_device_active
    ON auth_sessions (user_id, device_id)
    WHERE revoked_at IS NULL;

ALTER TABLE user_accounts
    ADD COLUMN bio VARCHAR(280),
    ADD COLUMN birth_date DATE,
    ADD COLUMN gender VARCHAR(24),
    ADD CONSTRAINT chk_user_account_gender CHECK (
        gender IS NULL OR gender IN ('FEMALE', 'MALE', 'NON_BINARY', 'PREFER_NOT_TO_SAY')
    );

CREATE TABLE profile_avatars (
    user_id UUID PRIMARY KEY REFERENCES user_accounts(id) ON DELETE CASCADE,
    content_type VARCHAR(32) NOT NULL,
    image_bytes BYTEA NOT NULL,
    byte_size INTEGER NOT NULL,
    sha256 BYTEA NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_profile_avatar_content_type CHECK (content_type = 'image/jpeg'),
    CONSTRAINT chk_profile_avatar_size CHECK (byte_size > 0 AND byte_size <= 524288),
    CONSTRAINT chk_profile_avatar_bytes CHECK (octet_length(image_bytes) = byte_size),
    CONSTRAINT chk_profile_avatar_sha256 CHECK (octet_length(sha256) = 32)
);
