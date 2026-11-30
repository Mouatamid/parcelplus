package com.parcelplus.shipment.events;

import com.networknt.schema.Error;
import com.parcelplus.shipment.TestcontainersConfiguration;
import com.parcelplus.shipment.application.ShipmentApplicationService;
import com.parcelplus.shipment.domain.InvalidStatusTransitionException;
import com.parcelplus.shipment.domain.ServiceLevel;
import com.parcelplus.shipment.domain.ShipmentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract test for what the service really writes: runs the service through a full delivery, an exception
 * path and a rejected transition, then reads EVERY outbox payload it produced from Postgres and validates it
 * against the schema in contracts/events/ that matches its event_type.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class OutboxPayloadContractIT {

    // event_type column -> schema file. An event type without an entry here fails the test.
    private static final Map<String, String> SCHEMA_BY_EVENT_TYPE = Map.of(
            "ShipmentCreated", "shipment-created.v1.schema.json",
            "ShipmentStatusChanged", "shipment-status-changed.v1.schema.json");

    @Autowired ShipmentApplicationService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void everyOutboxPayloadProducedByTheServiceMatchesItsSchema() throws Exception {
        // Shipment A: the whole happy path, 1 created + 5 status changes (IN_TRANSIT -> IN_TRANSIT is legal).
        UUID a = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS).getId();
        service.changeStatus(a, ShipmentStatus.PICKED_UP, "HUB-001");
        service.changeStatus(a, ShipmentStatus.IN_TRANSIT, "HUB-003");
        service.changeStatus(a, ShipmentStatus.IN_TRANSIT, "HUB-004");
        service.changeStatus(a, ShipmentStatus.OUT_FOR_DELIVERY, "HUB-002");
        service.changeStatus(a, ShipmentStatus.DELIVERED, "HUB-002");

        // Shipment B: exception path, then a rejected transition that must produce no event.
        UUID b = service.createShipment("HUB-010", "HUB-020", ServiceLevel.STANDARD).getId();
        service.changeStatus(b, ShipmentStatus.EXCEPTION, "HUB-010");
        service.changeStatus(b, ShipmentStatus.IN_TRANSIT, "HUB-011");
        assertThatThrownBy(() -> service.changeStatus(b, ShipmentStatus.DELIVERED, "HUB-011"))
                .isInstanceOf(InvalidStatusTransitionException.class);

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT event_type, payload::text AS payload FROM outbox
                WHERE aggregate_id IN (?, ?)""", a, b);

        assertThat(rows).as("6 events for A + 3 for B, none for the rejected transition").hasSize(9);
        for (Map<String, Object> row : rows) {
            String eventType = (String) row.get("event_type");
            String payload = (String) row.get("payload");

            String schemaFile = SCHEMA_BY_EVENT_TYPE.get(eventType);
            assertThat(schemaFile).as("schema for event_type %s", eventType).isNotNull();

            JsonNode event = json.readTree(payload);
            assertThat(event.get("eventType").asString()).isEqualTo(eventType);

            List<Error> errors = ContractSchemas.load(schemaFile).validate(event);
            assertThat(errors).as("%s payload violates %s: %s", eventType, schemaFile, payload).isEmpty();
        }
    }
}
