package com.parcelplus.shipment.outbox;

import com.parcelplus.shipment.KafkaTestcontainersConfiguration;
import com.parcelplus.shipment.TestcontainersConfiguration;
import com.parcelplus.shipment.application.ShipmentApplicationService;
import com.parcelplus.shipment.domain.ServiceLevel;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The broker goes away and comes back. It is FROZEN (docker pause) instead of stopped: a stopped container can
 * come back on a different host port, and the producer would never find it. A frozen broker accepts connections
 * but never answers, which is how an unreachable broker looks to the publisher. This class has its own context
 * (the property below) so its broker and database are not shared with other tests.
 */
@Import({TestcontainersConfiguration.class, KafkaTestcontainersConfiguration.class})
@SpringBootTest(properties = {"parcelplus.outbox.publisher.enabled=true", "spring.application.name=outbox-outage-it"})
@DirtiesContext
class OutboxBrokerOutageIT {

    private static final String TOPIC = "shipment.events.v1";

    @Autowired ShipmentApplicationService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired KafkaContainer kafka;

    @BeforeEach
    void createTopic() throws Exception {
        KafkaTestSupport.createTopic(kafka.getBootstrapServers(), TOPIC, 3);
    }

    @Test
    void rowStaysUnpublishedWhileTheBrokerIsDownAndIsPublishedWhenItReturns() throws Exception {
        // First a normal publish, so the producer already holds an open connection to the broker.
        UUID before = service.createShipment("HUB-001", "HUB-002", ServiceLevel.STANDARD).getId();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(KafkaTestSupport.publishedCount(jdbc, before)).isEqualTo(1));

        UUID during;
        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            during = service.createShipment("HUB-003", "HUB-004", ServiceLevel.EXPRESS).getId();

            // The publisher keeps trying and failing; the row must not be marked published meanwhile.
            await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    assertThat(KafkaTestSupport.publishedCount(jdbc, during)).isZero());
        } finally {
            kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
        }

        // The broker is back: the same row goes out on a later tick, nothing was lost.
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(KafkaTestSupport.publishedCount(jdbc, during)).isEqualTo(1));

        List<ConsumerRecord<String, String>> records = KafkaTestSupport.readAll(kafka.getBootstrapServers(), TOPIC);
        assertThat(records).extracting(ConsumerRecord::key).contains(before.toString(), during.toString());
        // At-least-once: a record the client gave up on could still arrive, so the outage row may appear twice,
        // never zero times. The row published before the outage appears exactly once.
        assertThat(records.stream().filter(r -> r.key().equals(before.toString()))).hasSize(1);
    }
}
