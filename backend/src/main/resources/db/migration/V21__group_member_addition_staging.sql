-- Keep additions invisible until encrypted keys for the complete history are ready.
ALTER TABLE conversation_key_envelopes
    ADD COLUMN envelope_scheme SMALLINT NOT NULL DEFAULT 1,
    ADD CONSTRAINT chk_conversation_envelope_scheme CHECK (envelope_scheme IN (1, 2));

CREATE TABLE group_member_additions (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    actor_user_id UUID NOT NULL REFERENCES user_accounts(id),
    actor_device_id UUID NOT NULL REFERENCES devices(id),
    membership_version BIGINT NOT NULL,
    member_user_ids UUID[] NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PREPARING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    CONSTRAINT chk_group_addition_status CHECK (status IN ('PREPARING', 'COMPLETE'))
);

CREATE INDEX idx_group_addition_expiry ON group_member_additions(expires_at);

CREATE TABLE group_addition_recipients (
    operation_id UUID NOT NULL REFERENCES group_member_additions(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    device_id UUID NOT NULL REFERENCES devices(id),
    fingerprint VARCHAR(128) NOT NULL,
    PRIMARY KEY (operation_id, device_id)
);

CREATE TABLE group_addition_envelopes (
    id UUID PRIMARY KEY,
    operation_id UUID NOT NULL,
    item_kind VARCHAR(16) NOT NULL,
    item_id UUID NOT NULL,
    recipient_device_id UUID NOT NULL,
    ephemeral_public_key BYTEA NOT NULL,
    hkdf_salt BYTEA NOT NULL,
    nonce BYTEA NOT NULL,
    encrypted_content_key BYTEA NOT NULL,
    CONSTRAINT chk_group_addition_item_kind CHECK (item_kind IN ('EPOCH', 'MESSAGE', 'ATTACHMENT')),
    CONSTRAINT uq_group_addition_envelope UNIQUE (operation_id, item_kind, item_id, recipient_device_id),
    FOREIGN KEY (operation_id, recipient_device_id)
        REFERENCES group_addition_recipients(operation_id, device_id) ON DELETE CASCADE
);
