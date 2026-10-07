ALTER TABLE devices DROP CONSTRAINT IF EXISTS chk_device_status;
ALTER TABLE devices ADD CONSTRAINT chk_device_status
    CHECK (device_status IN ('ACTIVE', 'PENDING_SYNC', 'REVOKED'));

ALTER TABLE attachments ADD COLUMN protocol_version SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE attachments ADD CONSTRAINT chk_attachment_protocol_version
    CHECK (protocol_version IN (1, 2));

CREATE TABLE conversation_key_epochs (
    conversation_id UUID NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    membership_version BIGINT NOT NULL,
    epoch_id UUID NOT NULL UNIQUE,
    created_by_device_id UUID NOT NULL REFERENCES devices(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, membership_version)
);

CREATE TABLE conversation_key_envelopes (
    conversation_id UUID NOT NULL,
    membership_version BIGINT NOT NULL,
    recipient_device_id UUID NOT NULL REFERENCES devices(id),
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    ephemeral_public_key BYTEA NOT NULL,
    hkdf_salt BYTEA NOT NULL,
    nonce BYTEA NOT NULL,
    encrypted_conversation_key BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, membership_version, recipient_device_id),
    FOREIGN KEY (conversation_id, membership_version)
        REFERENCES conversation_key_epochs(conversation_id, membership_version) ON DELETE CASCADE
);

CREATE TABLE conversation_key_acks (
    conversation_id UUID NOT NULL,
    membership_version BIGINT NOT NULL,
    device_id UUID NOT NULL REFERENCES devices(id),
    acknowledged_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, membership_version, device_id),
    FOREIGN KEY (conversation_id, membership_version)
        REFERENCES conversation_key_epochs(conversation_id, membership_version) ON DELETE CASCADE
);

CREATE INDEX idx_conversation_key_envelopes_device
    ON conversation_key_envelopes (recipient_device_id, conversation_id, membership_version);

CREATE INDEX idx_message_key_envelopes_device_message
    ON message_key_envelopes (recipient_device_id, message_id);

CREATE INDEX idx_attachment_key_envelopes_device_attachment
    ON attachment_key_envelopes (recipient_device_id, attachment_id);
