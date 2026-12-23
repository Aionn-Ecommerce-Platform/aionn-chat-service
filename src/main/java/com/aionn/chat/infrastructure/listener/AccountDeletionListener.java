package com.aionn.chat.infrastructure.listener;

import com.aionn.contracts.event.identity.AccountDeletedIntegrationEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Erases chat data of a deleted buyer: messages they sent, every message of their conversations
 * (including the merchant side), the conversations themselves and user block records.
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
        int sent = jdbcTemplate.update("DELETE FROM chat_messages WHERE sender_id = ?", userId);
        int conversationMessages = jdbcTemplate.update(
                "DELETE FROM chat_messages WHERE conversation_id IN "
                        + "(SELECT conversation_id FROM chat_conversations WHERE buyer_id = ?)", userId);
        int conversations = jdbcTemplate.update("DELETE FROM chat_conversations WHERE buyer_id = ?", userId);
        int blocks = jdbcTemplate.update(
                "DELETE FROM chat_user_blocks WHERE blocker_id = ? OR blocked_id = ?", userId, userId);
        log.info("Account {} deleted: erased {} sent messages, {} conversation messages, {} conversations, {} blocks",
                userId, sent, conversationMessages, conversations, blocks);
    }
}
