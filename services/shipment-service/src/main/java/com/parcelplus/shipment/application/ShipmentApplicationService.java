package com.parcelplus.shipment.application;

import com.parcelplus.shipment.domain.OutboxEvent;
import com.parcelplus.shipment.domain.ServiceLevel;
import com.parcelplus.shipment.domain.Shipment;
import com.parcelplus.shipment.domain.ShipmentStatus;
import com.parcelplus.shipment.domain.ShipmentStatusHistory;
import com.parcelplus.shipment.events.EventEnvelope;
import com.parcelplus.shipment.events.EventPayload;
import com.parcelplus.shipment.events.ShipmentCreatedPayload;
import com.parcelplus.shipment.events.ShipmentStatusChangedPayload;
import com.parcelplus.shipment.repository.OutboxRepository;
import com.parcelplus.shipment.repository.ShipmentRepository;
import com.parcelplus.shipment.repository.ShipmentStatusHistoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class ShipmentApplicationService {

    private static final int EVENT_SCHEMA_VERSION = 1;

    private final ShipmentRepository repository;
    private final ShipmentStatusHistoryRepository historyRepository;
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ShipmentApplicationService(ShipmentRepository repository,
                                      ShipmentStatusHistoryRepository historyRepository,
                                      OutboxRepository outboxRepository,
                                      ObjectMapper objectMapper,
                                      Clock clock) {
        this.repository = repository;
        this.historyRepository = historyRepository;
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    // Shipment, history row and outbox row are written in ONE transaction: all three or none.
    @Transactional
    public Shipment createShipment(String originHub, String destinationHub, ServiceLevel serviceLevel) {
        Instant now = now();
        Shipment shipment = repository.save(Shipment.create(
                newTrackingCode(), originHub, destinationHub, serviceLevel, now));

        // A new shipment has no scan yet, so its first history row uses the origin hub.
        historyRepository.save(ShipmentStatusHistory.record(
                shipment.getId(), shipment.getLastSequence(), shipment.getStatus(), originHub, now));
        outboxRepository.save(outboxEvent(shipment.getId(), shipment.getLastSequence(), now,
                new ShipmentCreatedPayload(shipment.getTrackingCode(), originHub, destinationHub, serviceLevel)));
        return shipment;
    }

    @Transactional
    public Shipment changeStatus(UUID id, ShipmentStatus next, String hubCode) {
        Instant now = now();
        Shipment shipment = getShipment(id);
        // Throws InvalidStatusTransitionException before anything below runs, so a rejected transition writes nothing.
        shipment.changeStatus(next, now);
        repository.save(shipment);

        historyRepository.save(ShipmentStatusHistory.record(
                shipment.getId(), shipment.getLastSequence(), next, hubCode, now));
        outboxRepository.save(outboxEvent(shipment.getId(), shipment.getLastSequence(), now,
                new ShipmentStatusChangedPayload(next, hubCode)));
        return shipment;
    }

    @Transactional(readOnly = true)
    public Shipment getShipment(UUID id) {
        return repository.findById(id).orElseThrow(() -> new ShipmentNotFoundException(id));
    }

    private OutboxEvent outboxEvent(UUID shipmentId, int sequence, Instant occurredAt, EventPayload payload) {
        UUID eventId = UUID.randomUUID();
        String eventType = eventType(payload);
        EventEnvelope<EventPayload> envelope = new EventEnvelope<>(
                eventId, eventType, EVENT_SCHEMA_VERSION, occurredAt, shipmentId, sequence, payload);
        // A serialization failure is unchecked and rolls the whole transaction back.
        String json = objectMapper.writeValueAsString(envelope);
        return OutboxEvent.create(eventId, shipmentId, eventType, json, occurredAt);
    }

    // No default branch: because EventPayload is sealed, adding a payload type is a compile error here
    // until it gets a name.
    private static String eventType(EventPayload payload) {
        return switch (payload) {
            case ShipmentCreatedPayload p -> "ShipmentCreated";
            case ShipmentStatusChangedPayload p -> "ShipmentStatusChanged";
        };
    }

    // Postgres TIMESTAMPTZ keeps microseconds. Truncating here makes what we return
    // from POST equal to what the database stores and GET returns.
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    // "PP" + first 10 hex chars of a random UUID, e.g. PP3F9A01C7BE
    private static String newTrackingCode() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return "PP" + hex.substring(0, 10).toUpperCase();
    }
}
