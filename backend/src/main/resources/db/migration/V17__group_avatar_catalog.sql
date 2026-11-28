ALTER TABLE conversations
    ADD COLUMN group_avatar_id VARCHAR(32);

UPDATE conversations
SET group_avatar_id = 'monstera_leaf'
WHERE conversation_type = 'GROUP';

ALTER TABLE conversations
    ADD CONSTRAINT chk_conversation_group_avatar_id CHECK (
        (conversation_type = 'DIRECT' AND group_avatar_id IS NULL)
        OR (
            conversation_type = 'GROUP'
            AND (
                group_avatar_id IS NULL
                OR group_avatar_id IN (
                    'monstera_leaf', 'mountain_sunrise', 'shiba_inu', 'blue_whale', 'rocket',
                    'koi_fish', 'crescent_moon', 'fox', 'cherry_blossom', 'camping_tent'
                )
            )
        )
    );
