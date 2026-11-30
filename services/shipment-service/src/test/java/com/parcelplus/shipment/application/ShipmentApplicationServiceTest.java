package com.parcelplus.shipment.application;

import com.parcelplus.shipment.domain.InvalidStatusTransitionException;
import com.parcelplus.shipment.domain.OutboxEvent;
import com.parcelplus.shipment.domain.ServiceLevel;
import com.parcelplus.shipment.domain.Shipment;
import com.parcelplus.shipment.domain.ShipmentStatus;
import com.parcelplus.shipment.domain.ShipmentStatusHistory;
import com.parcelplus.shipment.repository.OutboxRepository;
import com.parcelplus.shipment.repository.ShipmentRepository;
import com.parcelplus.shipment.repository.ShipmentStatusHistoryRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ShipmentApplicationServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-23T10:00:00Z");

    private final ShipmentRepository repository = mock(ShipmentRepository.class);
    private final ShipmentStatusHistoryRepository history = mock(ShipmentStatusHistoryRepository.class);
    private final OutboxRepository outbox = mock(OutboxRepository.class);
    private final ObjectMapper json = JsonMapper.builder().build();
    private final ShipmentApplicationService service = serviceWith(Clock.fixed(NOW, ZoneOffset.UTC));

    private ShipmentApplicationService serviceWith(Clock clock) {
        return new ShipmentApplicationService(repository, history, outbox, json, clock);
    }

    private Shipment existingShipment() {
        Shipment existing = Shipment.create("PP0123456789", "HUB-001", "HUB-002", ServiceLevel.STANDARD,
                Instant.parse("2026-11-23T09:00:00Z"));
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(repository.save(any(Shipment.class))).thenAnswer(inv -> inv.getArgument(0));
        return existing;
    }

    private JsonNode savedOutboxPayload() {
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(captor.capture());
        return json.readTree(captor.getValue().getPayload());
    }

    @Test
    void createsShipmentWithTrackingCodeAndClockTime() {
        when(repository.save(any(Shipment.class))).thenAnswer(inv -> inv.getArgument(0));

        Shipment s = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS);

        assertThat(s.getTrackingCode()).matches("PP[0-9A-F]{10}");
        assertThat(s.getStatus()).isEqualTo(ShipmentStatus.CREATED);
        assertThat(s.getServiceLevel()).isEqualTo(ServiceLevel.EXPRESS);
        assertThat(s.getCreatedAt()).isEqualTo(NOW);
        assertThat(s.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void createRecordsHistoryRowAtOriginHubWithSequenceZero() {
        when(repository.save(any(Shipment.class))).thenAnswer(inv -> inv.getArgument(0));

        Shipment s = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS);

        ArgumentCaptor<ShipmentStatusHistory> captor = ArgumentCaptor.forClass(ShipmentStatusHistory.class);
        verify(history).save(captor.capture());
        ShipmentStatusHistory row = captor.getValue();
        assertThat(row.getShipmentId()).isEqualTo(s.getId());
        assertThat(row.getSequenceNo()).isZero();
        assertThat(row.getStatus()).isEqualTo(ShipmentStatus.CREATED);
        assertThat(row.getHubCode()).isEqualTo("HUB-001");
        assertThat(row.getOccurredAt()).isEqualTo(NOW);
    }

    @Test
    void createWritesShipmentCreatedEventToOutbox() {
        when(repository.save(any(Shipment.class))).thenAnswer(inv -> inv.getArgument(0));

        Shipment s = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS);

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(captor.capture());
        OutboxEvent row = captor.getValue();
        JsonNode event = json.readTree(row.getPayload());

        assertThat(row.getEventType()).isEqualTo("ShipmentCreated");
        assertThat(row.getAggregateId()).isEqualTo(s.getId());
        assertThat(event.get("eventId").asString()).isEqualTo(row.getId().toString());
        assertThat(event.get("eventType").asString()).isEqualTo("ShipmentCreated");
        assertThat(event.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(event.get("shipmentId").asString()).isEqualTo(s.getId().toString());
        assertThat(event.get("sequence").asInt()).isZero();
        // ISO-8601 string, not a numeric timestamp
        assertThat(event.get("occurredAt").asString()).isEqualTo("2026-11-23T10:00:00Z");
        assertThat(event.get("payload").get("trackingCode").asString()).isEqualTo(s.getTrackingCode());
        assertThat(event.get("payload").get("originHub").asString()).isEqualTo("HUB-001");
        assertThat(event.get("payload").get("destinationHub").asString()).isEqualTo("HUB-002");
        assertThat(event.get("payload").get("serviceLevel").asString()).isEqualTo("EXPRESS");
    }

    @Test
    void truncatesTimestampsToMicrosecondsLikeThePostgresColumn() {
        Instant withNanos = Instant.parse("2026-11-23T10:00:00.123456789Z");
        ShipmentApplicationService nanoService = serviceWith(Clock.fixed(withNanos, ZoneOffset.UTC));
        when(repository.save(any(Shipment.class))).thenAnswer(inv -> inv.getArgument(0));

        Shipment s = nanoService.createShipment("HUB-001", "HUB-002", ServiceLevel.STANDARD);

        assertThat(s.getCreatedAt()).isEqualTo(Instant.parse("2026-11-23T10:00:00.123456Z"));
        assertThat(savedOutboxPayload().get("occurredAt").asString()).isEqualTo("2026-11-23T10:00:00.123456Z");
    }

    @Test
    void changeStatusMovesShipmentAndSavesIt() {
        Shipment existing = existingShipment();

        Shipment s = service.changeStatus(existing.getId(), ShipmentStatus.PICKED_UP, "HUB-005");

        assertThat(s.getStatus()).isEqualTo(ShipmentStatus.PICKED_UP);
        assertThat(s.getLastSequence()).isEqualTo(1);
        assertThat(s.getUpdatedAt()).isEqualTo(NOW);
        verify(repository).save(existing);
    }

    @Test
    void changeStatusRecordsHistoryRowWithTheRequestsHubCode() {
        Shipment existing = existingShipment();

        service.changeStatus(existing.getId(), ShipmentStatus.PICKED_UP, "HUB-005");

        ArgumentCaptor<ShipmentStatusHistory> captor = ArgumentCaptor.forClass(ShipmentStatusHistory.class);
        verify(history).save(captor.capture());
        ShipmentStatusHistory row = captor.getValue();
        assertThat(row.getShipmentId()).isEqualTo(existing.getId());
        assertThat(row.getSequenceNo()).isEqualTo(1);
        assertThat(row.getStatus()).isEqualTo(ShipmentStatus.PICKED_UP);
        assertThat(row.getHubCode()).isEqualTo("HUB-005");
        assertThat(row.getOccurredAt()).isEqualTo(NOW);
    }

    @Test
    void changeStatusWritesShipmentStatusChangedEventToOutbox() {
        Shipment existing = existingShipment();

        service.changeStatus(existing.getId(), ShipmentStatus.PICKED_UP, "HUB-005");

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(captor.capture());
        OutboxEvent row = captor.getValue();
        JsonNode event = json.readTree(row.getPayload());

        assertThat(row.getEventType()).isEqualTo("ShipmentStatusChanged");
        assertThat(row.getAggregateId()).isEqualTo(existing.getId());
        assertThat(event.get("eventId").asString()).isEqualTo(row.getId().toString());
        assertThat(event.get("sequence").asInt()).isEqualTo(1);
        assertThat(event.get("occurredAt").asString()).isEqualTo("2026-11-23T10:00:00Z");
        assertThat(event.get("payload").get("status").asString()).isEqualTo("PICKED_UP");
        assertThat(event.get("payload").get("hubCode").asString()).isEqualTo("HUB-005");
    }

    @Test
    void changeStatusRejectsIllegalTransitionAndWritesNothing() {
        Shipment existing = existingShipment();

        assertThatThrownBy(() -> service.changeStatus(existing.getId(), ShipmentStatus.DELIVERED, "HUB-005"))
                .isInstanceOf(InvalidStatusTransitionException.class);

        verify(repository, never()).save(any(Shipment.class));
        verifyNoInteractions(history, outbox);
    }

    @Test
    void changeStatusThrowsWhenShipmentIsMissing() {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.changeStatus(id, ShipmentStatus.PICKED_UP, "HUB-005"))
                .isInstanceOf(ShipmentNotFoundException.class);
        verifyNoInteractions(history, outbox);
    }

    @Test
    void returnsExistingShipment() {
        Shipment existing = Shipment.create("PP0123456789", "HUB-001", "HUB-002", ServiceLevel.STANDARD, NOW);
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));

        assertThat(service.getShipment(existing.getId())).isSameAs(existing);
    }

    @Test
    void throwsWhenShipmentIsMissing() {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getShipment(id))
                .isInstanceOf(ShipmentNotFoundException.class)
                .hasMessageContaining(id.toString());
    }
}
