ALTER TABLE attachments DROP CONSTRAINT IF EXISTS chk_attachment_protocol_version;
ALTER TABLE attachments ADD CONSTRAINT chk_attachment_protocol_version
    CHECK (protocol_version IN (1, 2, 3));

-- Give existing direct conversations a fresh key version for the ECDH-derived V3 key.
-- Earlier message versions remain attached to their original conversation key epochs.
UPDATE conversations c
SET membership_version = membership_version + 1
WHERE c.conversation_type = 'DIRECT'
  AND EXISTS (
      SELECT 1
      FROM conversation_members cm
      WHERE cm.conversation_id = c.id
        AND cm.member_status = 'ACTIVE'
      GROUP BY cm.conversation_id
      HAVING count(*) = 2
  )
  AND (
      EXISTS (
          SELECT 1
          FROM encrypted_messages m
          WHERE m.conversation_id = c.id
            AND m.protocol_version = 2
      )
      OR EXISTS (
          SELECT 1
          FROM conversation_key_epochs e
          WHERE e.conversation_id = c.id
      )
  );
