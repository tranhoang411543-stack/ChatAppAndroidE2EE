ALTER TABLE push_notification_outbox
    ADD COLUMN delivery_status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN provider_error_code VARCHAR(80),
    ADD COLUMN provider_http_status SMALLINT,
    ADD COLUMN replay_count SMALLINT NOT NULL DEFAULT 0,
    ADD COLUMN device_failure_code VARCHAR(64),
    ADD COLUMN fcm_accepted_at TIMESTAMPTZ,
    ADD COLUMN device_failed_at TIMESTAMPTZ,
    ADD COLUMN processed_at TIMESTAMPTZ,
    ADD COLUMN delivery_failed_at TIMESTAMPTZ,
    ADD CONSTRAINT chk_push_notification_outbox_delivery_status CHECK (
        delivery_status IN ('PENDING', 'FCM_ACCEPTED', 'DEVICE_FAILED', 'DEVICE_PROCESSED', 'DELIVERY_FAILED')
    );

CREATE INDEX idx_push_notification_outbox_dispatch_pending
    ON push_notification_outbox (available_at, created_at)
    WHERE delivery_status = 'PENDING' AND lease_token IS NULL;

CREATE INDEX idx_push_notification_outbox_device_receipts
    ON push_notification_outbox (user_id, device_id, delivery_status, created_at);
