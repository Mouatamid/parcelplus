package com.parcelplus.shipment.repository;

import com.parcelplus.shipment.domain.OutboxEvent;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboxRepository extends Repository<OutboxEvent, UUID> {

    OutboxEvent save(OutboxEvent event);

    Optional<OutboxEvent> findById(UUID id);

    /**
     * The oldest unpublished rows, locked for the current transaction. FOR UPDATE locks them; SKIP LOCKED
     * makes the query pass over rows another transaction has locked, instead of waiting for them.
     * Must be called inside a transaction: the locks last until it ends.
     * Uses the partial index idx_outbox_unpublished.
     */
    @Query(value = """
            SELECT * FROM outbox
            WHERE published_at IS NULL
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED""", nativeQuery = true)
    List<OutboxEvent> findUnpublishedForUpdate(@Param("limit") int limit);
}
