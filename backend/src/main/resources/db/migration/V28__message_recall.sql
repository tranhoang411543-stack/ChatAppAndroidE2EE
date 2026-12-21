ALTER TABLE conversations
    ADD COLUMN next_recall_sequence BIGINT NOT NULL DEFAULT 1 CHECK (next_recall_sequence > 0);

ALTER TABLE encrypted_messages
    ADD COLUMN recalled_at TIMESTAMPTZ,
    ADD COLUMN recall_sequence BIGINT,
    ADD COLUMN recalled_packet_digest BYTEA,
    ADD CONSTRAINT chk_message_recall CHECK (
        (recalled_at IS NULL AND recall_sequence IS NULL AND recalled_packet_digest IS NULL) OR
        (recalled_at IS NOT NULL AND recall_sequence IS NOT NULL AND recall_sequence > 0 AND
         recalled_packet_digest IS NOT NULL AND octet_length(recalled_packet_digest) = 32 AND
         octet_length(ciphertext) = 0 AND context_nonce IS NULL AND context_ciphertext IS NULL)
    );

CREATE UNIQUE INDEX uq_chat_recall_sequence ON encrypted_messages (conversation_id, recall_sequence)
    WHERE recall_sequence IS NOT NULL;
