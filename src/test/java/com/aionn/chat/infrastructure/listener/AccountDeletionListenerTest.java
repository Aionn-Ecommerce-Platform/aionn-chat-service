package com.aionn.chat.infrastructure.listener;

import com.aionn.contracts.event.identity.AccountDeletedIntegrationEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccountDeletionListenerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;
    @InjectMocks
    private AccountDeletionListener listener;

    @Test
    void locksConversationsDeletesChatDataAndRefreshesSurvivingSummaries() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("conv-buyer-1"));
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);

        listener.onAccountDeleted(new AccountDeletedIntegrationEvent(
                "evt-1", "user-1", Instant.parse("2026-12-23T10:00:00Z")));

        ArgumentCaptor<String> lockSql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> lockArgs = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).queryForList(lockSql.capture(), eq(String.class), lockArgs.capture());
        assertThat(lockSql.getValue()).contains("SELECT conversation_id FROM chat_conversations")
                .contains("buyer_id = ?").contains("FOR UPDATE");
        assertThat(lockArgs.getValue()).containsExactly("user-1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate, times(4)).update(sql.capture(), args.capture());
        List<String> statements = sql.getAllValues();
        assertThat(statements.get(0)).isEqualTo("DELETE FROM chat_conversations WHERE buyer_id = ?");
        assertThat(statements.get(1)).isEqualTo("DELETE FROM chat_messages WHERE sender_id = ?");
        assertThat(statements.get(2)).contains("UPDATE chat_conversations c")
                .contains("last_message_id = latest.message_id")
                .contains("last_message_preview = latest.preview")
                .contains("WHERE c2.last_message_sender_id = ?");
        assertThat(statements.get(3)).contains("chat_user_blocks").contains("blocker_id = ? OR blocked_id = ?");
        assertThat(args.getAllValues().get(0)).containsExactly("user-1");
        assertThat(args.getAllValues().get(1)).containsExactly("user-1");
        assertThat(args.getAllValues().get(2)).containsExactly("user-1");
        assertThat(args.getAllValues().get(3)).containsExactly("user-1", "user-1");
    }
}
