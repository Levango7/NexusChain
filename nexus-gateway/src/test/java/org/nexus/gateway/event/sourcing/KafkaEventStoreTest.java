package org.nexus.gateway.event.sourcing;

import org.apache.kafka.clients.producer.RecordMetadata;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link KafkaEventStore} ack 等待上限测试。
 */
class KafkaEventStoreTest {

    private static PaymentEvent event() {
        return new PaymentCreatedEvent("agg-1", 1L, 1L, "order-1", new BigDecimal("100"),
                "NEX", "payer-addr", "payee-addr");
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendTimesOutAndCancelsPendingSend() {
        KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<String, String>> pending = new CompletableFuture<>();
        when(template.send(eq(KafkaEventStore.TOPIC_PAYMENT_EVENTS), anyString(), anyString()))
                .thenReturn(pending);

        KafkaEventStore store = new KafkaEventStore(template, true, 50L);

        EventStore.EventStoreException ex = assertThrows(EventStore.EventStoreException.class,
                () -> store.append(event()));

        assertTrue(pending.isCancelled(), "超时后必须取消未完成的发送 future");
        assertInstanceOf(TimeoutException.class, ex.getCause());
        assertTrue(ex.getMessage().contains("Timed out"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendReturnsWhenAckArrives() {
        KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
        SendResult<String, String> result = mock(SendResult.class);
        RecordMetadata metadata = mock(RecordMetadata.class);
        when(metadata.partition()).thenReturn(0);
        when(metadata.offset()).thenReturn(42L);
        when(result.getRecordMetadata()).thenReturn(metadata);
        when(template.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(result));

        KafkaEventStore store = new KafkaEventStore(template, true, 50L);

        store.append(event());

        verify(template).send(eq(KafkaEventStore.TOPIC_PAYMENT_EVENTS), eq("agg-1"), anyString());
    }
}