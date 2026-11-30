package com.parcelplus.shipment.application;

import com.parcelplus.shipment.TestcontainersConfiguration;
import com.parcelplus.shipment.domain.InvalidStatusTransitionException;
import com.parcelplus.shipment.domain.ServiceLevel;
import com.parcelplus.shipment.domain.Shipment;
import com.parcelplus.shipment.domain.ShipmentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** History and outbox rows written by the application service, stage by stage, against real Postgres. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ShipmentEventRecordingIT {

    @Autowired ShipmentApplicationService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    private List<Map<String, Object>> historyRows(UUID shipmentId) {
        return jdbc.queryForList("""
                SELECT sequence_no, status, hub_code FROM shipment_status_history
                WHERE shipment_id = ? ORDER BY sequence_no""", shipmentId);
    }

    private List<Map<String, Object>> outboxRows(UUID shipmentId) {
        return jdbc.queryForList("""
                SELECT id, aggregate_id, event_type, payload::text AS payload, published_at FROM outbox
                WHERE aggregate_id = ? ORDER BY (payload ->> 'sequence')::int""", shipmentId);
    }

    @Test
    void afterCreateThereIsOneUnpublishedShipmentCreatedEventAndHistoryRowZero() {
        UUID id = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS).getId();

        List<Map<String, Object>> events = outboxRows(id);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("event_type")).isEqualTo("ShipmentCreated");
        assertThat(events.get(0).get("aggregate_id")).isEqualTo(id);
        assertThat(events.get(0).get("published_at")).isNull();

        assertThat(historyRows(id)).containsExactly(
                Map.of("sequence_no", 0, "status", "CREATED", "hub_code", "HUB-001"));
    }

    @Test
    void afterValidStatusChangeThereIsASecondEventAndHistoryRowOneWithTheRightHub() {
        UUID id = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS).getId();

        service.changeStatus(id, ShipmentStatus.PICKED_UP, "HUB-005");

        List<Map<String, Object>> events = outboxRows(id);
        assertThat(events).hasSize(2);
        assertThat(events).extracting(e -> e.get("event_type"))
                .containsExactly("ShipmentCreated", "ShipmentStatusChanged");
        assertThat(events).allSatisfy(e -> assertThat(e.get("published_at")).isNull());

        // outbox.id is the event's eventId, so consumers can deduplicate on it.
        JsonNode second = json.readTree((String) events.get(1).get("payload"));
        assertThat(second.get("eventId").asString()).isEqualTo(events.get(1).get("id").toString());
        assertThat(second.get("sequence").asInt()).isEqualTo(1);
        assertThat(second.get("payload").get("hubCode").asString()).isEqualTo("HUB-005");

        assertThat(historyRows(id)).containsExactly(
                Map.of("sequence_no", 0, "status", "CREATED", "hub_code", "HUB-001"),
                Map.of("sequence_no", 1, "status", "PICKED_UP", "hub_code", "HUB-005"));
    }

    @Test
    void rejectedInvalidTransitionAddsNoRows() {
        UUID id = service.createShipment("HUB-001", "HUB-002", ServiceLevel.STANDARD).getId();
        List<Map<String, Object>> historyBefore = historyRows(id);
        List<Map<String, Object>> outboxBefore = outboxRows(id);

        assertThatThrownBy(() -> service.changeStatus(id, ShipmentStatus.DELIVERED, "HUB-005"))
                .isInstanceOf(InvalidStatusTransitionException.class);

        assertThat(historyRows(id)).isEqualTo(historyBefore).hasSize(1);
        assertThat(outboxRows(id)).isEqualTo(outboxBefore).hasSize(1);
        Shipment unchanged = service.getShipment(id);
        assertThat(unchanged.getStatus()).isEqualTo(ShipmentStatus.CREATED);
        assertThat(unchanged.getLastSequence()).isZero();
    }

    @Test
    void failureWhileWritingHistoryRollsBackStatusAndOutboxToo() {
        UUID id = service.createShipment("HUB-001", "HUB-002", ServiceLevel.STANDARD).getId();
        // A stray row with the sequence number the next change will use makes the history INSERT fail.
        jdbc.update("""
                INSERT INTO shipment_status_history (id, shipment_id, sequence_no, status, hub_code, occurred_at)
                VALUES (?, ?, 1, 'PICKED_UP', 'HUB-009', now())""", UUID.randomUUID(), id);

        assertThatThrownBy(() -> service.changeStatus(id, ShipmentStatus.PICKED_UP, "HUB-005"))
                .isInstanceOf(DataIntegrityViolationException.class);

        // All or nothing: the shipment did not move and no ShipmentStatusChanged event was stored.
        Shipment unchanged = service.getShipment(id);
        assertThat(unchanged.getStatus()).isEqualTo(ShipmentStatus.CREATED);
        assertThat(unchanged.getLastSequence()).isZero();
        assertThat(outboxRows(id)).hasSize(1);
    }
}
