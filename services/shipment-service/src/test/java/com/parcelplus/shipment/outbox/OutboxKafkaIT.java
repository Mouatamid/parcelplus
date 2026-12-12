package com.parcelplus.shipment.outbox;

import com.parcelplus.shipment.KafkaTestcontainersConfiguration;
import com.parcelplus.shipment.TestcontainersConfiguration;
import com.parcelplus.shipment.application.ShipmentApplicationService;
import com.parcelplus.shipment.domain.ServiceLevel;
import com.parcelplus.shipment.domain.ShipmentStatus;
import com.parcelplus.shipment.events.ContractSchemas;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End to end through a real broker: service call -> outbox row -> publisher -> Kafka topic.
 * Postgres and Kafka run in Testcontainers; the publisher is switched on for this class only.
 */
@Import({TestcontainersConfiguration.class, KafkaTestcontainersConfiguration.class})
@SpringBootTest(properties = "parcelplus.outbox.publisher.enabled=true")
@DirtiesContext
class OutboxKafkaIT {

    private static final String TOPIC = "shipment.events.v1";

    @Autowired ShipmentApplicationService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired KafkaContainer kafka;
    @Autowired ObjectMapper json;

    @BeforeEach
    void createTopicWithThreePartitions() throws Exception {
        // Created before any shipment exists, as infra/compose does. The container would otherwise auto-create
        // a 1-partition topic on the first send, and the same-partition assertion below would prove nothing.
        KafkaTestSupport.createTopic(kafka.getBootstrapServers(), TOPIC, 3);
    }

    @Test
    void createdThenStatusChangedArePublishedInOrderWithTheShipmentIdAsKeyToOnePartition() throws Exception {
        UUID id = service.createShipment("HUB-001", "HUB-002", ServiceLevel.EXPRESS).getId();
        service.changeStatus(id, ShipmentStatus.PICKED_UP, "HUB-005");

        // published_at is only set after the broker acknowledged the record, so once both rows are marked,
        // both records are already readable. No sleeping, no guessing.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.publishedCount(jdbc, id)).isEqualTo(2));

        List<ConsumerRecord<String, String>> records = KafkaTestSupport.readAll(kafka.getBootstrapServers(), TOPIC);

        assertThat(records).hasSize(2);
        assertThat(records).extracting(ConsumerRecord::key).containsOnly(id.toString());
        int partition = records.get(0).partition();
        assertThat(records).extracting(ConsumerRecord::partition).containsOnly(partition);

        // Same partition, so Kafka's offsets give the order: it must be the order the events happened in.
        assertThat(records.get(0).offset()).isLessThan(records.get(1).offset());
        JsonNode first = json.readTree(records.get(0).value());
        JsonNode second = json.readTree(records.get(1).value());
        assertThat(first.get("eventType").asString()).isEqualTo("ShipmentCreated");
        assertThat(first.get("sequence").asInt()).isZero();
        assertThat(second.get("eventType").asString()).isEqualTo("ShipmentStatusChanged");
        assertThat(second.get("sequence").asInt()).isEqualTo(1);

        // What reached Kafka honours the contract.
        assertThat(ContractSchemas.load("shipment-created.v1.schema.json").validate(first)).isEmpty();
        assertThat(ContractSchemas.load("shipment-status-changed.v1.schema.json").validate(second)).isEmpty();
    }
}
