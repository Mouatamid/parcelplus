package com.parcelplus.shipment.events;

import java.time.Instant;
import java.util.UUID;

/** Fields shared by every event on shipment.events.v1, wrapped around one payload. */
public record EventEnvelope<P extends EventPayload>(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        UUID shipmentId,
        int sequence,
        P payload) {
}
