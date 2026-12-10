package com.parcelplus.shipment.repository;

import com.parcelplus.shipment.TestcontainersConfiguration;
import com.parcelplus.shipment.domain.OutboxEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The publisher's query against real Postgres. The property below only gives this class its own Spring
 * context, so it also gets its own empty database: the query sees every unpublished row in the table.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.application.name=outbox-repository-it")
class OutboxRepositoryIT {

    private static final Instant T0 = Instant.parse("2026-12-10T09:00:00Z");

    @Autowired OutboxRepository outbox;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void emptyOutbox() {
        jdbc.update("DELETE FROM outbox");
    }

    /** Inserts a row n seconds after T0. Returns its id. */
    private UUID insert(int n, boolean published) {
        UUID id = UUID.randomUUID();
        OffsetDateTime createdAt = OffsetDateTime.ofInstant(T0.plusSeconds(n), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO outbox (id, aggregate_id, event_type, payload, created_at, published_at)
                VALUES (?, ?, 'ShipmentCreated', '{}'::jsonb, ?, ?)""",
                id, UUID.randomUUID(), createdAt, published ? createdAt : null);
        return id;
    }

    private List<UUID> ids(List<OutboxEvent> events) {
        return events.stream().map(OutboxEvent::getId).toList();
    }

    @Test
    void returnsOnlyUnpublishedRowsOldestFirstUpToTheLimit() {
        insert(0, true);
        UUID second = insert(2, false);
        UUID first = insert(1, false);   // inserted later but created earlier
        insert(3, false);

        List<OutboxEvent> batch = tx.execute(s -> outbox.findUnpublishedForUpdate(2));

        assertThat(ids(batch)).containsExactly(first, second);
    }

    @Test
    void skipsRowsThatAnotherTransactionHasLockedInsteadOfWaiting() throws Exception {
        UUID oldest = insert(1, false);
        UUID newer = insert(2, false);

        List<UUID> seenByOther = tx.execute(s -> {
            List<OutboxEvent> mine = outbox.findUnpublishedForUpdate(1);
            assertThat(ids(mine)).containsExactly(oldest);   // this transaction now holds the lock on the oldest row

            // A second transaction on another thread, while the first is still open.
            return CompletableFuture
                    .supplyAsync(() -> ids(tx.execute(s2 -> outbox.findUnpublishedForUpdate(10))))
                    .orTimeout(5, TimeUnit.SECONDS)   // would time out if SKIP LOCKED made it wait
                    .join();
        });

        // The other transaction did not wait and did not get the locked row, but did get the newer one.
        assertThat(seenByOther).containsExactly(newer);
    }

    @Test
    void rowsMarkedPublishedAreNotReturnedAgain() {
        UUID id = insert(1, false);

        tx.executeWithoutResult(s -> outbox.findUnpublishedForUpdate(10)
                .forEach(e -> e.markPublished(Instant.parse("2026-12-10T10:00:00Z"))));

        List<OutboxEvent> stillPending = tx.execute(s -> outbox.findUnpublishedForUpdate(10));
        assertThat(stillPending).isEmpty();
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox WHERE id = ?",
                Boolean.class, id)).isTrue();
    }
}
