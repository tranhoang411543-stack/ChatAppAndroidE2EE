ALTER TABLE conversation_members
    ADD COLUMN notifications_muted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN cleared_through_sequence BIGINT CHECK (cleared_through_sequence >= 0),
    ADD COLUMN settings_version BIGINT NOT NULL DEFAULT 0;
