ALTER TABLE direct_call_history
    DROP CONSTRAINT direct_call_history_outcome_check,
    ADD CONSTRAINT direct_call_history_outcome_check
        CHECK (outcome IN ('COMPLETED', 'CANCELLED', 'DECLINED', 'MISSED', 'FAILED', 'BUSY'));
