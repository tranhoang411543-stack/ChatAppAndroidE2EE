-- Reconcile databases that recorded the earlier, bounded V34 migration.
ALTER TABLE chat_nonces
    DROP CONSTRAINT chk_chat_nonce_ordinal,
    ALTER COLUMN ordinal TYPE INTEGER,
    ADD CONSTRAINT chk_chat_nonce_ordinal CHECK (
        (attachment_id IS NULL AND ordinal BETWEEN 0 AND 1) OR
        (attachment_id IS NOT NULL AND ordinal >= -1)
    );
