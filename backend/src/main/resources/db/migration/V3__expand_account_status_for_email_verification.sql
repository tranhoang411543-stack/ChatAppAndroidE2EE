-- V2 is already deployed locally. Keep history immutable and expand the legacy status column forward.
ALTER TABLE user_accounts
    ALTER COLUMN account_status TYPE VARCHAR(32);
