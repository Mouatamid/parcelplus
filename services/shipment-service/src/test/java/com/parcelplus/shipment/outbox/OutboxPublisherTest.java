package com.parcelplus.shipment.outbox;

import com.parcelplus.shipment.domain.OutboxEvent;
import com.parcelplus.shipment.repository.OutboxRepository;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OutboxPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-10T10:00:00.123456789Z");
    private static final Instant NOW_MICROS = Instant.parse("2026-12-10T10:00:00.123456Z");
    private static final String TOPIC = "shipment.events.v1";

    private final OutboxRepository outbox = mock(OutboxRepository.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

    private OutboxPublisher publisher(Duration sendTimeout) {
        return new OutboxPublisher(outbox, kafka, Clock.fixed(NOW, ZoneOffset.UTC), TOPIC, 50, sendTimeout);
    }

    private final OutboxPublisher publisher = publisher(Duration.ofSeconds(2));

    private static OutboxEvent event(int n) {
        return OutboxEvent.create(UUID.randomUUID(), UUID.randomUUID(), "ShipmentCreated",
                "{\"n\":" + n + "}", Instant.parse("2026-12-10T09:00:00Z").plusSeconds(n));
    }

    private static CompletableFuture<SendResult<String, String>> acknowledged() {
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<SendResult<String, String>> rejectedByBroker() {
        return CompletableFuture.failedFuture(new KafkaException("broker said no"));
    }

    @Test
    void asksForOneBatchOfTheConfiguredSize() {
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of());

        publisher.publishPending();

        verify(outbox).findUnpublishedForUpdate(50);
        verifyNoInteractions(kafka);
    }

    @Test
    void sendsEachRowInOrderWithAggregateIdAsKeyAndPayloadAsValueThenMarksItPublished() {
        List<OutboxEvent> batch = List.of(event(1), event(2), event(3));
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(batch);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(acknowledged());

        publisher.publishPending();

        InOrder inOrder = inOrder(kafka);
        for (OutboxEvent e : batch) {
            inOrder.verify(kafka).send(TOPIC, e.getAggregateId().toString(), e.getPayload());
        }
        // Marked with the clock, truncated to microseconds like every timestamp we store.
        assertThat(batch).allSatisfy(e -> assertThat(e.getPublishedAt()).isEqualTo(NOW_MICROS));
    }

    @Test
    void marksARowOnlyAfterTheBrokerAcknowledged() throws Exception {
        OutboxEvent e = event(1);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(e));
        CompletableFuture<SendResult<String, String>> ack = new CompletableFuture<>();
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(ack);

        // The acknowledgement arrives 100 ms after the send.
        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            scheduler.schedule(() -> ack.complete(null), 100, TimeUnit.MILLISECONDS);
            long start = System.nanoTime();

            publisher.publishPending();

            // publishPending() did not return before the ack, and only then was the row marked.
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(90));
            assertThat(e.getPublishedAt()).isNotNull();
        }
    }

    @Test
    void doesNotMarkARowWhenTheAcknowledgementTimesOut() {
        OutboxEvent e = event(1);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(e));
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(new CompletableFuture<>()); // never completes

        publisher(Duration.ofMillis(50)).publishPending();

        assertThat(e.getPublishedAt()).isNull();
    }

    @Test
    void stopsTheBatchAtTheFirstBrokerErrorSoLaterRowsCannotOvertakeIt() {
        OutboxEvent first = event(1), second = event(2), third = event(3);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(first, second, third));
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(acknowledged(), rejectedByBroker());

        publisher.publishPending();

        assertThat(first.getPublishedAt()).isNotNull();   // acknowledged before the failure: stays published
        assertThat(second.getPublishedAt()).isNull();
        assertThat(third.getPublishedAt()).isNull();
        verify(kafka, times(2)).send(anyString(), anyString(), anyString());
        verify(kafka, never()).send(TOPIC, third.getAggregateId().toString(), third.getPayload());
    }

    @Test
    void stopsTheBatchWhenSendItselfThrows() {
        OutboxEvent first = event(1), second = event(2);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(first, second));
        when(kafka.send(anyString(), anyString(), anyString())).thenThrow(new KafkaException("metadata timeout"));

        publisher.publishPending();

        assertThat(first.getPublishedAt()).isNull();
        assertThat(second.getPublishedAt()).isNull();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void aFailedRowIsRetriedOnTheNextTick() {
        OutboxEvent e = event(1);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(e));
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(rejectedByBroker(), acknowledged());

        publisher.publishPending();
        assertThat(e.getPublishedAt()).isNull();

        publisher.publishPending();
        assertThat(e.getPublishedAt()).isEqualTo(NOW_MICROS);
        verify(kafka, times(2)).send(TOPIC, e.getAggregateId().toString(), e.getPayload());
    }

    @Test
    void keepsTheInterruptFlagAndStopsWhenInterruptedWhileWaiting() {
        OutboxEvent e = event(1);
        when(outbox.findUnpublishedForUpdate(50)).thenReturn(List.of(e));
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(new CompletableFuture<>());

        Thread.currentThread().interrupt();
        try {
            publisher.publishPending();

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(e.getPublishedAt()).isNull();
        } finally {
            Thread.interrupted(); // clear the flag so it does not leak into other tests
        }
    }
}
