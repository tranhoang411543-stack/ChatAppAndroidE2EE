ALTER TABLE conversation_members
    ADD COLUMN read_through_sequence BIGINT NOT NULL DEFAULT 0 CHECK (read_through_sequence >= 0);

UPDATE conversation_members member
SET read_through_sequence = GREATEST(0, conversation.next_sequence - 1)
FROM conversations conversation
WHERE conversation.id = member.conversation_id;
