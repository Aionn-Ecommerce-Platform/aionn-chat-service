package com.aionn.chat.infrastructure.listener;

import com.aionn.contracts.event.identity.AccountDeletedIntegrationEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Erases chat data of a deleted account: buyer conversations (their messages are removed by the
 * foreign-key cascade), messages the user sent in other conversations, conversation summaries
 * that still pointed at an erased message, and user block records.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountDeletionListener {

    private final JdbcTemplate jdbcTemplate;

    @EventListener
    @Transactional
    public void onAccountDeleted(AccountDeletedIntegrationEvent event) {
        String userId = event.userId();
        // Lock the buyer's conversations before deleting so a concurrent merchant reply either
        // commits before the delete (and is cascaded) or fails its FK check afterwards.
        jdbcTemplate.queryForList(
                "SELECT conversation_id FROM chat_conversations WHERE buyer_id = ? FOR UPDATE",
                String.class, userId);
        int conversations = jdbcTemplate.update("DELETE FROM chat_conversations WHERE buyer_id = ?", userId);
        int sent = jdbcTemplate.update("DELETE FROM chat_messages WHERE sender_id = ?", userId);
        int updatedSummaries = jdbcTemplate.update("""
                UPDATE chat_conversations c
                SET last_message_id = latest.message_id,
                    last_message_preview = latest.preview,
                    last_message_type = latest.message_type,
                    last_message_sender_id = latest.sender_id,
                    last_message_at = latest.sent_at
                FROM (
                    SELECT c2.conversation_id,
                           m.message_id,
                           m.sender_id,
                           m.type AS message_type,
                           m.sent_at,
                           LEFT(COALESCE(m.body, ''), 200) AS preview
                    FROM chat_conversations c2
                    LEFT JOIN LATERAL (
                        SELECT message_id, sender_id, type, body, sent_at
                        FROM chat_messages
                        WHERE conversation_id = c2.conversation_id
                        ORDER BY sent_at DESC, message_id DESC
                        LIMIT 1
                    ) m ON TRUE
                    WHERE c2.last_message_sender_id = ?
                ) latest
                WHERE c.conversation_id = latest.conversation_id
                """, userId);
        int blocks = jdbcTemplate.update(
                "DELETE FROM chat_user_blocks WHERE blocker_id = ? OR blocked_id = ?", userId, userId);
        log.info("Account {} deleted: erased {} conversations, {} sent messages, refreshed {} summaries, {} blocks",
                userId, conversations, sent, updatedSummaries, blocks);
    }
}
