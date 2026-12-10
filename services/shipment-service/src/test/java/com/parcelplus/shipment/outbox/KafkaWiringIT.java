package com.parcelplus.shipment.outbox;

import com.parcelplus.shipment.TestcontainersConfiguration;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.annotation.DirtiesContext;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the Kafka configuration without a broker. The publisher is switched ON here (it is off in the other
 * ITs), so this also proves its @Value properties and the Duration conversion resolve at startup. The outbox
 * is empty, so its scheduled runs send nothing. DirtiesContext stops its scheduler when the class is done.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "parcelplus.outbox.publisher.enabled=true")
@DirtiesContext
class KafkaWiringIT {

    @Autowired OutboxPublisher publisher;
    @Autowired ProducerFactory<String, String> producerFactory;

    @Test
    void producerIsIdempotentAcksAllAndUsesStringSerializers() {
        Map<String, Object> config = producerFactory.getConfigurationProperties();

        assertThat(config.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).hasToString("true");
        assertThat(config.get(ProducerConfig.ACKS_CONFIG)).hasToString("all");
        assertThat(config.get(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG).toString()).contains("StringSerializer");
        assertThat(config.get(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG).toString()).contains("StringSerializer");
        assertThat(config.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG)).hasToString("[localhost:9092]");
    }

    @Test
    void kafkaClientAcceptsTheProducerSettings() {
        // The KafkaProducer constructor validates the whole config (for example delivery.timeout.ms against
        // request.timeout.ms and idempotence against acks). It does not need a running broker.
        try (Producer<String, String> producer = producerFactory.createProducer()) {
            assertThat(producer).isNotNull();
        }
    }

    @Test
    void publisherBeanExistsWhenEnabled() {
        assertThat(publisher).isNotNull();
    }
}
