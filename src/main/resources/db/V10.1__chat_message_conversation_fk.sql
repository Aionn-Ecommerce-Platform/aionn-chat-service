-- Ensure every message belongs to an existing conversation and cascade deletes so an account
-- erasure cannot leave orphan messages behind a concurrent reply.
DELETE FROM chat_messages m
WHERE NOT EXISTS (
    SELECT 1 FROM chat_conversations c WHERE c.conversation_id = m.conversation_id
);

ALTER TABLE chat_messages
    ADD CONSTRAINT fk_chat_messages_conversation
    FOREIGN KEY (conversation_id) REFERENCES chat_conversations(conversation_id)
    ON DELETE CASCADE;
