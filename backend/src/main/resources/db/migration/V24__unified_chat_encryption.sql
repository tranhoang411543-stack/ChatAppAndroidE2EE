-- Retain the encrypted history and its old key records outside the live API schema.
-- The matching attachment bytes stay in the old attachments/ storage directory.
CREATE SCHEMA chat_before_unified_encryption;
REVOKE ALL ON SCHEMA chat_before_unified_encryption FROM PUBLIC;

CREATE TABLE chat_before_unified_encryption.encrypted_messages AS TABLE encrypted_messages;
CREATE TABLE chat_before_unified_encryption.message_key_envelopes AS TABLE message_key_envelopes;
CREATE TABLE chat_before_unified_encryption.attachments AS TABLE attachments;
CREATE TABLE chat_before_unified_encryption.attachment_chunks AS TABLE attachment_chunks;
CREATE TABLE chat_before_unified_encryption.attachment_key_envelopes AS TABLE attachment_key_envelopes;
CREATE TABLE chat_before_unified_encryption.message_attachments AS TABLE message_attachments;
CREATE TABLE chat_before_unified_encryption.conversation_key_epochs AS TABLE conversation_key_epochs;
CREATE TABLE chat_before_unified_encryption.conversation_key_envelopes AS TABLE conversation_key_envelopes;
CREATE TABLE chat_before_unified_encryption.conversation_key_acks AS TABLE conversation_key_acks;

DELETE FROM group_member_additions;
UPDATE device_switch_qr_challenges
SET cancelled_at = now(), encrypted_key_envelope = NULL
WHERE cancelled_at IS NULL AND target_request_id IN (
    SELECT id FROM device_switch_requests
    WHERE status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY')
);
UPDATE device_switch_requests
SET status = 'CANCELLED', transfer_token_hash = NULL, transfer_token_expires_at = NULL
WHERE status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY');

DELETE FROM encrypted_messages;
DELETE FROM attachments;
DROP TABLE message_key_envelopes, attachment_key_envelopes;
DROP TABLE conversation_key_acks, conversation_key_envelopes, conversation_key_epochs;

CREATE TABLE conversation_key_epochs (
    key_id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    membership_version BIGINT NOT NULL CHECK (membership_version > 0),
    created_by_device_id UUID NOT NULL REFERENCES devices(id),
    direct_salt BYTEA,
    direct_accounts JSONB,
    nonce_count INTEGER NOT NULL DEFAULT 0 CHECK (nonce_count BETWEEN 0 AND 1048576),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (conversation_id, key_id),
    UNIQUE (conversation_id, membership_version, key_id),
    CHECK (
        (direct_salt IS NULL AND direct_accounts IS NULL)
        OR (direct_salt IS NOT NULL AND direct_accounts IS NOT NULL AND octet_length(direct_salt) = 32)
    )
);

ALTER TABLE conversations ADD COLUMN active_key_id UUID,
    ADD COLUMN group_key_initialized BOOLEAN NOT NULL DEFAULT false,
    ADD FOREIGN KEY (id, membership_version, active_key_id)
        REFERENCES conversation_key_epochs(conversation_id, membership_version, key_id);

UPDATE conversations SET group_key_initialized=true
WHERE conversation_type='GROUP' AND EXISTS (
    SELECT 1 FROM chat_before_unified_encryption.conversation_key_epochs e WHERE e.conversation_id=conversations.id
);

CREATE TABLE conversation_key_envelopes (
    key_id UUID NOT NULL REFERENCES conversation_key_epochs(key_id) ON DELETE CASCADE,
    recipient_device_id UUID NOT NULL REFERENCES devices(id),
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    hkdf_salt BYTEA NOT NULL CHECK (octet_length(hkdf_salt) = 32),
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    encrypted_conversation_key BYTEA NOT NULL CHECK (octet_length(encrypted_conversation_key) = 32),
    PRIMARY KEY (key_id, recipient_device_id)
);
CREATE INDEX idx_conversation_key_envelopes_recipient ON conversation_key_envelopes(recipient_device_id, key_id);

CREATE TABLE conversation_key_acks (
    key_id UUID NOT NULL REFERENCES conversation_key_epochs(key_id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES devices(id),
    acknowledged_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (key_id, device_id)
);

CREATE TABLE chat_nonces (
    key_id UUID NOT NULL REFERENCES conversation_key_epochs(key_id) ON DELETE CASCADE,
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    reservation_id UUID NOT NULL,
    device_id UUID NOT NULL REFERENCES devices(id),
    client_message_id UUID NOT NULL,
    attachment_id UUID,
    ordinal SMALLINT NOT NULL CHECK (ordinal BETWEEN 0 AND 25),
    expires_at TIMESTAMPTZ NOT NULL,
    CHECK (attachment_id IS NOT NULL OR ordinal = 0),
    PRIMARY KEY (key_id, nonce),
    UNIQUE (reservation_id, ordinal)
);

ALTER TABLE encrypted_messages DROP COLUMN protocol_version,
    ADD COLUMN key_id UUID NOT NULL,
    ADD FOREIGN KEY (conversation_id, membership_version, key_id)
        REFERENCES conversation_key_epochs(conversation_id, membership_version, key_id),
    ADD FOREIGN KEY (key_id, nonce) REFERENCES chat_nonces(key_id, nonce),
    ADD UNIQUE (key_id, nonce);

ALTER TABLE attachments DROP COLUMN protocol_version,
    ADD COLUMN key_id UUID NOT NULL,
    ADD COLUMN client_message_id UUID NOT NULL,
    ADD COLUMN reservation_id UUID NOT NULL UNIQUE,
    ADD FOREIGN KEY (conversation_id, membership_version, key_id)
        REFERENCES conversation_key_epochs(conversation_id, membership_version, key_id);

ALTER TABLE group_member_additions ADD COLUMN key_id UUID NOT NULL REFERENCES conversation_key_epochs(key_id);
ALTER TABLE group_addition_envelopes
    DROP CONSTRAINT chk_group_addition_item_kind,
    DROP COLUMN item_kind,
    DROP COLUMN ephemeral_public_key,
    ADD UNIQUE (operation_id, item_id, recipient_device_id),
    ADD FOREIGN KEY (item_id) REFERENCES conversation_key_epochs(key_id);
