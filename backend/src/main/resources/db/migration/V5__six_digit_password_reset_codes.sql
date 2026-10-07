ALTER TABLE password_reset_tokens
    DROP CONSTRAINT password_reset_tokens_token_hash_key;

ALTER TABLE password_reset_tokens
    ADD COLUMN failed_attempts SMALLINT NOT NULL DEFAULT 0;
