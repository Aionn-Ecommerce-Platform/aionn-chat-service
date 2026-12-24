package com.aionn.chat.infrastructure.persistence;

import com.aionn.contracts.event.IntegrationEvent;
import com.aionn.platform.infrastructure.outbox.OutboxEventStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.aionn.chat.infrastructure.persistence.entity.UserBlockEntity;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the JPA repository against real PostgreSQL with the production Flyway migrations, and
 * checks that the shared outbox/inbox tables are migrated on this service's own database.
 */
@DataJpaTest
@Testcontainers
@EntityScan("com.aionn.chat.infrastructure.persistence.entity")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserBlockRepositoryIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    @SuppressWarnings("resource")
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("chat_it")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "classpath:db");
    }

    @Autowired
    private com.aionn.chat.infrastructure.persistence.repository.UserBlockRepository repository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private EntityManager entityManager;

    @Test
    void savesAndQueriesUserBlocksOnMigratedPostgres() {
        UserBlockEntity older = UserBlockEntity.builder()
                .blockId("block-1").blockerId("user-1").blockedId("merchant-1")
                .reason("spam").active(true).version(0L).build();
        UserBlockEntity newer = UserBlockEntity.builder()
                .blockId("block-2").blockerId("user-1").blockedId("merchant-2")
                .reason("abuse").active(true).version(0L).build();
        UserBlockEntity inactive = UserBlockEntity.builder()
                .blockId("block-3").blockerId("user-1").blockedId("merchant-3")
                .reason("unblocked").active(false).version(0L).build();
        repository.saveAllAndFlush(List.of(older, newer, inactive));
        jdbcTemplate.update("UPDATE chat_user_blocks SET created_at = NOW() - INTERVAL '2 hours' WHERE block_id = 'block-1'");
        jdbcTemplate.update("UPDATE chat_user_blocks SET created_at = NOW() - INTERVAL '1 hour' WHERE block_id = 'block-2'");
        jdbcTemplate.update("UPDATE chat_user_blocks SET created_at = NOW() WHERE block_id = 'block-3'");
        entityManager.clear();

        assertThat(repository.existsByBlockerIdAndBlockedIdAndActiveTrue("user-1", "merchant-1")).isTrue();
        assertThat(repository.findByBlockerIdAndBlockedIdAndActiveTrue("user-1", "merchant-1"))
                .map(UserBlockEntity::getBlockId).contains("block-1");
        assertThat(repository.existsByBlockerIdAndBlockedIdAndActiveTrue("user-1", "merchant-3")).isFalse();
        assertThat(repository.findByBlockerIdAndBlockedIdAndActiveTrue("user-1", "merchant-3")).isEmpty();
        assertThat(repository.findByBlockerIdOrderByCreatedAtDesc("user-1"))
                .extracting(UserBlockEntity::getBlockId)
                .containsExactly("block-3", "block-2", "block-1");
    }

    @Test
    void outboxAndInboxTablesAreMigratedOnThisServiceDatabase() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        OutboxEventStore store = new OutboxEventStore(jdbcTemplate, mapper);
        SmokeEvent event = new SmokeEvent("evt-smoke", NOW);
        store.append(event);
        store.append(event);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE event_id = ?", Long.class, "evt-smoke"))
                .isEqualTo(1);
        assertThat(insertInbox("consumer-1", "evt-smoke")).isEqualTo(1);
        assertThat(insertInbox("consumer-1", "evt-smoke")).isZero();
    }

    private int insertInbox(String consumerId, String eventId) {
        return jdbcTemplate.update(
                "INSERT INTO event_inbox (consumer_id, event_id) VALUES (?, ?) "
                        + "ON CONFLICT (consumer_id, event_id) DO NOTHING", consumerId, eventId);
    }

    private record SmokeEvent(String eventId, Instant occurredAt) implements IntegrationEvent {
    }
}
