-- Only the packets and envelopes written with the new AAD are served by the API.
LOCK TABLE conversations, conversation_members, devices, conversation_key_epochs,
    conversation_key_envelopes, conversation_key_acks, chat_nonces, encrypted_messages,
    attachments, attachment_chunks, message_attachments, group_member_additions,
    device_switch_requests IN ACCESS EXCLUSIVE MODE;

CREATE TEMP TABLE retained_chat_keys ON COMMIT DROP AS
SELECT DISTINCT ON (c.id) c.id AS conversation_id, k.key_id, c.conversation_type
FROM conversations c JOIN conversation_key_epochs k ON k.conversation_id=c.id
WHERE (c.conversation_type='GROUP' AND k.direct_salt IS NULL)
   OR (c.conversation_type='DIRECT' AND c.active_key_id=k.key_id AND k.direct_salt IS NOT NULL)
ORDER BY c.id, (c.active_key_id IS NOT DISTINCT FROM k.key_id) DESC, k.created_at DESC, k.key_id DESC;

CREATE TEMP TABLE replacement_group_envelopes ON COMMIT DROP AS
SELECT key_id, conversation_id, sender_device_id, recipient_device_id, recipient_fingerprint,
    decode(hkdf_salt,'hex') AS hkdf_salt, decode(nonce,'hex') AS nonce, decode(ciphertext,'hex') AS ciphertext
FROM jsonb_to_recordset(coalesce(nullif(current_setting('chatapp.group_cutover_envelopes',true),''),'[]')::jsonb)
AS staged(key_id uuid, conversation_id uuid, sender_device_id uuid, recipient_device_id uuid,
    recipient_fingerprint text, hkdf_salt text, nonce text, ciphertext text);

DO $cutover$
BEGIN
    IF EXISTS (
        SELECT 1 FROM replacement_group_envelopes s
        LEFT JOIN retained_chat_keys k ON k.key_id=s.key_id AND k.conversation_id=s.conversation_id AND k.conversation_type='GROUP'
        LEFT JOIN devices recipient ON recipient.id=s.recipient_device_id
            AND recipient.device_status='ACTIVE' AND recipient.fingerprint=s.recipient_fingerprint
        LEFT JOIN conversation_members rm ON rm.conversation_id=k.conversation_id
            AND rm.user_id=recipient.user_id AND rm.member_status='ACTIVE'
        LEFT JOIN devices sender ON sender.id=s.sender_device_id AND sender.device_status='ACTIVE'
        LEFT JOIN conversation_members sm ON sm.conversation_id=k.conversation_id
            AND sm.user_id=sender.user_id AND sm.member_status='ACTIVE'
        LEFT JOIN conversation_key_envelopes prior ON prior.key_id=k.key_id AND prior.recipient_device_id=sender.id
        WHERE k.key_id IS NULL OR rm.user_id IS NULL OR sm.user_id IS NULL OR prior.key_id IS NULL
           OR octet_length(s.hkdf_salt) IS DISTINCT FROM 32 OR octet_length(s.nonce) IS DISTINCT FROM 12
           OR octet_length(s.ciphertext) IS DISTINCT FROM 32
    ) OR EXISTS (
        SELECT 1 FROM retained_chat_keys k
        JOIN conversation_members m ON m.conversation_id=k.conversation_id AND m.member_status='ACTIVE'
        LEFT JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE'
        LEFT JOIN replacement_group_envelopes s ON s.key_id=k.key_id AND s.recipient_device_id=d.id
        WHERE k.conversation_type='GROUP' AND s.key_id IS NULL
    ) OR EXISTS (
        SELECT 1 FROM retained_chat_keys k WHERE k.conversation_type='GROUP'
        AND NOT EXISTS (SELECT 1 FROM replacement_group_envelopes s WHERE s.key_id=k.key_id)
    ) OR EXISTS (
        SELECT 1 FROM replacement_group_envelopes GROUP BY key_id,recipient_device_id HAVING count(*)<>1
    ) OR EXISTS (
        SELECT 1 FROM replacement_group_envelopes GROUP BY key_id HAVING count(DISTINCT sender_device_id)<>1
    ) THEN
        RAISE EXCEPTION 'Prepare new-format envelopes for every current device of each existing group before the cutover.';
    END IF;
    IF EXISTS (
        SELECT 1 FROM retained_chat_keys r JOIN conversation_key_epochs k USING(key_id)
        WHERE k.nonce_count < (SELECT count(*) FROM chat_nonces n WHERE n.key_id=k.key_id)
    ) THEN
        RAISE EXCEPTION 'The retained chat keys have inconsistent nonce ledgers.';
    END IF;
END
$cutover$;

CREATE SCHEMA chat_before_single_group_key;
REVOKE ALL ON SCHEMA chat_before_single_group_key FROM PUBLIC;
CREATE TABLE chat_before_single_group_key.encrypted_messages AS TABLE encrypted_messages;
CREATE TABLE chat_before_single_group_key.attachments AS TABLE attachments;
CREATE TABLE chat_before_single_group_key.attachment_chunks AS TABLE attachment_chunks;
CREATE TABLE chat_before_single_group_key.message_attachments AS TABLE message_attachments;
CREATE TABLE chat_before_single_group_key.conversation_key_epochs AS TABLE conversation_key_epochs;
CREATE TABLE chat_before_single_group_key.conversation_key_envelopes AS TABLE conversation_key_envelopes;
CREATE TABLE chat_before_single_group_key.conversation_key_acks AS TABLE conversation_key_acks;
CREATE TABLE chat_before_single_group_key.chat_nonces AS TABLE chat_nonces;
CREATE TABLE chat_before_single_group_key.conversation_keys AS
    SELECT id AS conversation_id, active_key_id, membership_version FROM conversations;

DELETE FROM group_member_additions;
DROP TABLE group_addition_envelopes;
UPDATE device_switch_qr_challenges SET cancelled_at=now(), encrypted_key_envelope=NULL
WHERE target_request_id IN (
    SELECT id FROM device_switch_requests WHERE status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY')
) AND cancelled_at IS NULL;
UPDATE device_switch_requests SET status='CANCELLED', transfer_token_hash=NULL, transfer_token_expires_at=NULL
WHERE status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY');

DELETE FROM encrypted_messages;
DELETE FROM attachments;
DELETE FROM conversation_key_acks;
DELETE FROM conversation_key_envelopes;
ALTER TABLE conversations DROP COLUMN membership_version, DROP COLUMN group_key_initialized;
ALTER TABLE conversation_members DROP COLUMN joined_membership_version, DROP COLUMN left_membership_version;
ALTER TABLE encrypted_messages DROP COLUMN membership_version;
ALTER TABLE attachments DROP COLUMN membership_version;
ALTER TABLE group_member_additions DROP COLUMN membership_version,
    ADD COLUMN commit_digest BYTEA,
    ADD CHECK ((status='COMPLETE') = (commit_digest IS NOT NULL)),
    ADD CHECK (commit_digest IS NULL OR octet_length(commit_digest)=32);

UPDATE conversations c SET active_key_id=k.key_id
FROM retained_chat_keys k WHERE k.conversation_id=c.id;
UPDATE conversations c SET active_key_id=NULL
WHERE c.active_key_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM retained_chat_keys k WHERE k.conversation_id=c.id);
DELETE FROM conversation_key_epochs k WHERE NOT EXISTS (SELECT 1 FROM retained_chat_keys r WHERE r.key_id=k.key_id);
UPDATE chat_nonces SET expires_at=LEAST(expires_at,now());

-- Give existing keys their conversation type, and enforce that any new key matches it.
ALTER TABLE conversations ADD UNIQUE (id,conversation_type);
ALTER TABLE conversation_key_epochs RENAME TO conversation_keys;
ALTER TABLE conversation_keys DROP COLUMN membership_version,
    ADD COLUMN conversation_type VARCHAR(16);
UPDATE conversation_keys k SET conversation_type=c.conversation_type FROM conversations c WHERE c.id=k.conversation_id;
ALTER TABLE conversation_keys ALTER COLUMN conversation_type SET NOT NULL,
    ADD FOREIGN KEY (conversation_id,conversation_type) REFERENCES conversations(id,conversation_type) ON DELETE CASCADE,
    ADD CHECK ((conversation_type='DIRECT') = (direct_salt IS NOT NULL));
CREATE UNIQUE INDEX uq_lifetime_group_key ON conversation_keys(conversation_id) WHERE conversation_type='GROUP';

ALTER TABLE conversations ADD FOREIGN KEY (id,active_key_id) REFERENCES conversation_keys(conversation_id,key_id);
ALTER TABLE encrypted_messages ADD FOREIGN KEY (conversation_id,key_id) REFERENCES conversation_keys(conversation_id,key_id);
ALTER TABLE attachments ADD FOREIGN KEY (conversation_id,key_id) REFERENCES conversation_keys(conversation_id,key_id);

INSERT INTO conversation_key_envelopes(key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,encrypted_conversation_key)
SELECT key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,ciphertext FROM replacement_group_envelopes;

CREATE FUNCTION preserve_group_content_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.conversation_type='GROUP' AND OLD.active_key_id IS NOT NULL
       AND NEW.active_key_id IS DISTINCT FROM OLD.active_key_id THEN
        RAISE EXCEPTION 'A group already has its lifetime content key.' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER keep_group_content_key BEFORE UPDATE OF active_key_id ON conversations
FOR EACH ROW EXECUTE FUNCTION preserve_group_content_key();
