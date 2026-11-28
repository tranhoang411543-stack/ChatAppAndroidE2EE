-- V18 is recorded as successful in some local databases, but this required column is absent.
ALTER TABLE push_notification_outbox
    ADD COLUMN IF NOT EXISTS replay_count SMALLINT NOT NULL DEFAULT 0;
