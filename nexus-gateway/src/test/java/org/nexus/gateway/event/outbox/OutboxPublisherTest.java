package org.nexus.gateway.event.outbox;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.event.sourcing.EventStore;
import org.nexus.gateway.event.sourcing.KafkaEventStore;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OutboxPublisher} 纯单测：重发成功置 SENT、失败指数退避、超限置 FAILED。
 */
class OutboxPublisherTest {

    private static final String EVENT_TYPE = "PAYMENT_CREATED";

    private final OutboxEventRepository repository = mock(OutboxEventRepository.class);
    private final KafkaEventStore kafkaEventStore = mock(KafkaEventStore.class);
    private final OutboxMetrics metrics = mock(OutboxMetrics.class);

    private void givenPending(OutboxEvent event) {
        when(repository.findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                eq(OutboxEventStatus.PENDING), any(LocalDateTime.class)))
                .thenReturn(List.of(event));
    }

    private static OutboxEvent pendingEvent(int attempts) {
        OutboxEvent event = new OutboxEvent();
        event.setId(1L);
        event.setAggregateId("agg-1");
        event.setAggregateType("PAYMENT");
        event.setEventType(EVENT_TYPE);
        event.setEventVersion(1L);
        event.setPayload("{\"eventType\":\"PAYMENT_CREATED\"}");
        event.setStatus(OutboxEventStatus.PENDING);
        event.setAttempts(attempts);
        event.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        return event;
    }

    @Test
    void successfulPublishMarksSentAndCounts() {
        OutboxEvent event = pendingEvent(0);
        givenPending(event);

        new OutboxPublisher(repository, kafkaEventStore, metrics, 10).publishPending();

        verify(kafkaEventStore).send("agg-1", "{\"eventType\":\"PAYMENT_CREATED\"}");
        assertEquals(OutboxEventStatus.SENT, event.getStatus());
        assertNotNull(event.getSentAt());
        verify(repository).save(event);
        verify(metrics).published(EVENT_TYPE);
    }

    @Test
    void failedPublishSchedulesRetryWithBackoff() {
        OutboxEvent event = pendingEvent(1);
        givenPending(event);
        doThrow(new EventStore.EventStoreException("broker down", null))
                .when(kafkaEventStore).send(anyString(), anyString());

        LocalDateTime before = LocalDateTime.now();
        new OutboxPublisher(repository, kafkaEventStore, metrics, 10).publishPending();

        assertEquals(OutboxEventStatus.PENDING, event.getStatus());
        assertEquals(2, event.getAttempts());
        assertNotNull(event.getLastError());
        assertTrue(event.getNextAttemptAt().isAfter(before.plusSeconds(1)), "attempts=2 应至少退避 4s 量级");
        assertTrue(event.getNextAttemptAt().isBefore(before.plusSeconds(10)));
        verify(repository).save(event);
        verify(metrics, never()).failed(anyString());
    }

    @Test
    void exhaustedRetriesMarkFailedAndCount() {
        OutboxEvent event = pendingEvent(0);
        givenPending(event);
        doThrow(new EventStore.EventStoreException("broker down", null))
                .when(kafkaEventStore).send(anyString(), anyString());

        new OutboxPublisher(repository, kafkaEventStore, metrics, 1).publishPending();

        assertEquals(OutboxEventStatus.FAILED, event.getStatus());
        assertEquals(1, event.getAttempts());
        verify(repository).save(event);
        verify(metrics).failed(EVENT_TYPE);
        verify(metrics, never()).published(anyString());
    }

    @Test
    void backoffIsExponentialAndCapped() {
        assertEquals(2000L, OutboxPublisher.backoffMillis(1));
        assertEquals(4000L, OutboxPublisher.backoffMillis(2));
        assertEquals(60000L, OutboxPublisher.backoffMillis(10));
    }
}