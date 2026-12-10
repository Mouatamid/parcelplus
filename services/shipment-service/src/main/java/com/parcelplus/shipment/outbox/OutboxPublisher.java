package com.parcelplus.shipment.outbox;

import com.parcelplus.shipment.domain.OutboxEvent;
import com.parcelplus.shipment.repository.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Publishes outbox rows to Kafka. Every 500 ms, in ONE transaction: lock up to batch-size unpublished rows
 * (oldest first, SKIP LOCKED), send each and wait for the broker's acknowledgement, then set published_at.
 * The first failure ends the batch so no later row can overtake an earlier one; the next tick retries it.
 * Delivery is at-least-once. Run exactly one instance of this service: see the class comment on ordering below.
 *
 * <p>Ordering: SKIP LOCKED only stops two instances from taking the same row. A second instance would skip the
 * rows the first one holds and could publish a later event of the same shipment before an earlier one.
 */
@Component
@ConditionalOnProperty(name = "parcelplus.outbox.publisher.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final Clock clock;
    private final String topic;
    private final int batchSize;
    private final Duration sendTimeout;

    public OutboxPublisher(OutboxRepository outbox,
                           KafkaTemplate<String, String> kafka,
                           Clock clock,
                           @Value("${parcelplus.outbox.topic}") String topic,
                           @Value("${parcelplus.outbox.batch-size}") int batchSize,
                           @Value("${parcelplus.outbox.send-timeout}") Duration sendTimeout) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.clock = clock;
        this.topic = topic;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
    }

    // fixedDelay: the next run starts 500 ms after the previous one FINISHED, so runs never overlap in one instance.
    @Scheduled(fixedDelay = 500)
    @Transactional
    public void publishPending() {
        List<OutboxEvent> batch = outbox.findUnpublishedForUpdate(batchSize);
        for (OutboxEvent event : batch) {
            try {
                kafka.send(topic, event.getAggregateId().toString(), event.getPayload())
                        .get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while publishing outbox event {}; retrying next tick", event.getId());
                break;
            } catch (Exception e) {
                // Timeout, broker error or a failure inside send(). Do NOT rethrow: that would roll back the
                // published_at marks of rows already acknowledged in this batch and re-send them.
                log.warn("Could not publish outbox event {} ({}); stopping this batch, retrying next tick",
                        event.getId(), e.toString());
                break;
            }
            event.markPublished(Instant.now(clock).truncatedTo(ChronoUnit.MICROS));
        }
    }
}
