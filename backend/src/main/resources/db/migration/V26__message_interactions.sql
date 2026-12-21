ALTER TABLE chat_nonces
    DROP CONSTRAINT chat_nonces_ordinal_check,
    DROP CONSTRAINT chat_nonces_check,
    ADD COLUMN reaction_message_id UUID,
    ADD COLUMN reaction_consumed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_chat_nonce_ordinal CHECK (
        (attachment_id IS NULL AND ordinal BETWEEN 0 AND 1) OR
        (attachment_id IS NOT NULL AND ordinal BETWEEN 0 AND 26)
    ),
    ADD CONSTRAINT chk_chat_reaction_nonce CHECK (
        (reaction_message_id IS NULL AND NOT reaction_consumed) OR
        (reaction_message_id IS NOT NULL AND attachment_id IS NULL AND ordinal = 0)
    );

ALTER TABLE encrypted_messages
    ADD COLUMN context_nonce BYTEA,
    ADD COLUMN context_ciphertext BYTEA,
    ADD CONSTRAINT chk_chat_message_context CHECK (
        (context_nonce IS NULL AND context_ciphertext IS NULL) OR
        (context_nonce IS NOT NULL AND octet_length(context_nonce) = 12 AND
         context_ciphertext IS NOT NULL AND octet_length(context_ciphertext) BETWEEN 17 AND 8192)
    ),
    ADD FOREIGN KEY (key_id, context_nonce) REFERENCES chat_nonces(key_id, nonce);

CREATE TABLE message_reactions (
    message_id UUID NOT NULL REFERENCES encrypted_messages(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES user_accounts(id),
    sender_device_id UUID NOT NULL REFERENCES devices(id),
    client_message_id UUID NOT NULL,
    key_id UUID NOT NULL,
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    ciphertext BYTEA NOT NULL CHECK (octet_length(ciphertext) = 17),
    revision BIGINT NOT NULL DEFAULT 1,
    PRIMARY KEY (message_id, user_id),
    FOREIGN KEY (key_id, nonce) REFERENCES chat_nonces(key_id, nonce)
);
