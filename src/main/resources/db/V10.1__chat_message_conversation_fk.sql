-- Ensure every message belongs to an existing conversation and cascade deletes so an account
-- erasure cannot leave orphan messages behind a concurrent reply.
DELETE FROM chat_messages
WHERE conversation_id NOT IN (SELECT conversation_id FROM chat_conversations);

ALTER TABLE chat_messages
    ADD CONSTRAINT fk_chat_messages_conversation
    FOREIGN KEY (conversation_id) REFERENCES chat_conversations(conversation_id)
    ON DELETE CASCADE;
