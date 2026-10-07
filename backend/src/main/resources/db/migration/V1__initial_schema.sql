CREATE TABLE user_accounts (
    id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL UNIQUE,
    handle VARCHAR(32) NOT NULL UNIQUE,
    display_name VARCHAR(80) NOT NULL,
    password_hash VARCHAR(512) NOT NULL,
    account_status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_user_account_status CHECK (account_status IN ('ACTIVE', 'SUSPENDED', 'CLOSED'))
);

CREATE TABLE devices (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    label VARCHAR(80) NOT NULL,
    agreement_public_key BYTEA NOT NULL,
    signing_public_key BYTEA NOT NULL,
    public_key_signature BYTEA NOT NULL,
    fingerprint VARCHAR(128) NOT NULL,
    key_version INTEGER NOT NULL,
    device_status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT uq_device_key_version UNIQUE (user_id, key_version),
    CONSTRAINT chk_device_status CHECK (device_status IN ('ACTIVE', 'REVOKED'))
);

CREATE UNIQUE INDEX uq_active_device_per_user
    ON devices (user_id) WHERE device_status = 'ACTIVE';

CREATE TABLE auth_sessions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    device_id UUID NOT NULL REFERENCES devices(id),
    access_token_hash BYTEA NOT NULL UNIQUE,
    refresh_token_hash BYTEA NOT NULL UNIQUE,
    access_expires_at TIMESTAMPTZ NOT NULL,
    refresh_expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    rotated_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ
);

CREATE INDEX idx_auth_sessions_access_token ON auth_sessions (access_token_hash);
CREATE INDEX idx_auth_sessions_refresh_token ON auth_sessions (refresh_token_hash);

CREATE TABLE password_reset_tokens (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    token_hash BYTEA NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE friendships (
    id UUID PRIMARY KEY,
    user_low_id UUID NOT NULL REFERENCES user_accounts(id),
    user_high_id UUID NOT NULL REFERENCES user_accounts(id),
    requested_by_user_id UUID NOT NULL REFERENCES user_accounts(id),
    friendship_status VARCHAR(24) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_friendship_pair UNIQUE (user_low_id, user_high_id),
    CONSTRAINT chk_friendship_pair CHECK (user_low_id <> user_high_id),
    CONSTRAINT chk_friendship_status CHECK (friendship_status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'CANCELLED', 'BLOCKED'))
);

CREATE TABLE conversations (
    id UUID PRIMARY KEY,
    conversation_type VARCHAR(16) NOT NULL,
    title VARCHAR(120),
    owner_user_id UUID NOT NULL REFERENCES user_accounts(id),
    direct_user_low_id UUID REFERENCES user_accounts(id),
    direct_user_high_id UUID REFERENCES user_accounts(id),
    conversation_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    membership_version BIGINT NOT NULL DEFAULT 1,
    next_sequence BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_conversation_type CHECK (conversation_type IN ('DIRECT', 'GROUP')),
    CONSTRAINT chk_conversation_status CHECK (conversation_status IN ('ACTIVE', 'CLOSED')),
    CONSTRAINT chk_direct_pair CHECK (
        (conversation_type = 'DIRECT' AND direct_user_low_id IS NOT NULL AND direct_user_high_id IS NOT NULL AND direct_user_low_id <> direct_user_high_id)
        OR (conversation_type = 'GROUP' AND direct_user_low_id IS NULL AND direct_user_high_id IS NULL)
    ),
    CONSTRAINT uq_direct_conversation_pair UNIQUE (direct_user_low_id, direct_user_high_id)
);

CREATE TABLE conversation_members (
    conversation_id UUID NOT NULL REFERENCES conversations(id),
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    member_role VARCHAR(16) NOT NULL,
    member_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    joined_membership_version BIGINT NOT NULL,
    left_membership_version BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, user_id),
    CONSTRAINT chk_member_role CHECK (member_role IN ('OWNER', 'MEMBER')),
    CONSTRAINT chk_member_status CHECK (member_status IN ('ACTIVE', 'REMOVED', 'LEFT'))
);

CREATE INDEX idx_conversation_members_user ON conversation_members (user_id, member_status);

CREATE TABLE encrypted_messages (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversations(id),
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    client_message_id UUID NOT NULL,
    membership_version BIGINT NOT NULL,
    sequence_number BIGINT NOT NULL,
    protocol_version SMALLINT NOT NULL,
    packet_kind VARCHAR(32) NOT NULL,
    nonce BYTEA NOT NULL,
    ciphertext BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_message_sender_client UNIQUE (sender_device_id, client_message_id),
    CONSTRAINT uq_message_conversation_sequence UNIQUE (conversation_id, sequence_number),
    CONSTRAINT chk_packet_kind CHECK (packet_kind IN ('TEXT', 'SYSTEM', 'ATTACHMENT'))
);

CREATE INDEX idx_messages_conversation_sequence ON encrypted_messages (conversation_id, sequence_number);

CREATE TABLE message_key_envelopes (
    id UUID PRIMARY KEY,
    message_id UUID NOT NULL REFERENCES encrypted_messages(id) ON DELETE CASCADE,
    recipient_device_id UUID NOT NULL REFERENCES devices(id),
    ephemeral_public_key BYTEA NOT NULL,
    hkdf_salt BYTEA NOT NULL,
    nonce BYTEA NOT NULL,
    encrypted_content_key BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_message_recipient_envelope UNIQUE (message_id, recipient_device_id)
);

CREATE TABLE attachments (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversations(id),
    uploader_device_id UUID NOT NULL REFERENCES devices(id),
    membership_version BIGINT NOT NULL,
    expected_size BIGINT NOT NULL,
    expected_chunk_count INTEGER NOT NULL,
    ciphertext_sha256 BYTEA NOT NULL,
    attachment_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    received_size BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finalized_at TIMESTAMPTZ,
    CONSTRAINT chk_attachment_size CHECK (expected_size >= 0),
    CONSTRAINT chk_attachment_chunks CHECK (expected_chunk_count > 0),
    CONSTRAINT chk_attachment_status CHECK (attachment_status IN ('PENDING', 'READY', 'ABORTED'))
);

CREATE TABLE attachment_chunks (
    attachment_id UUID NOT NULL REFERENCES attachments(id) ON DELETE CASCADE,
    chunk_index INTEGER NOT NULL,
    chunk_size INTEGER NOT NULL,
    ciphertext_sha256 BYTEA NOT NULL,
    relative_path VARCHAR(256) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (attachment_id, chunk_index),
    CONSTRAINT chk_attachment_chunk_index CHECK (chunk_index >= 0),
    CONSTRAINT chk_attachment_chunk_size CHECK (chunk_size > 0)
);

CREATE TABLE attachment_key_envelopes (
    id UUID PRIMARY KEY,
    attachment_id UUID NOT NULL REFERENCES attachments(id) ON DELETE CASCADE,
    recipient_device_id UUID NOT NULL REFERENCES devices(id),
    ephemeral_public_key BYTEA NOT NULL,
    hkdf_salt BYTEA NOT NULL,
    nonce BYTEA NOT NULL,
    encrypted_file_key BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_attachment_recipient_envelope UNIQUE (attachment_id, recipient_device_id)
);

CREATE TABLE message_attachments (
    message_id UUID NOT NULL REFERENCES encrypted_messages(id) ON DELETE CASCADE,
    attachment_id UUID NOT NULL REFERENCES attachments(id),
    PRIMARY KEY (message_id, attachment_id)
);

CREATE TABLE audit_logs (
    id UUID PRIMARY KEY,
    actor_user_id UUID REFERENCES user_accounts(id),
    action VARCHAR(80) NOT NULL,
    target_type VARCHAR(40) NOT NULL,
    target_id UUID,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
