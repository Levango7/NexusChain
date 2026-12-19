package org.nexus.gateway.event.outbox;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.event.sourcing.PaymentCreatedEvent;
import org.nexus.gateway.event.sourcing.PaymentEvent;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OutboxEventWriter} 纯单测：入队字段口径与唯一键幂等语义。
 */
class OutboxEventWriterTest {

    private final OutboxEventRepository repository = mock(OutboxEventRepository.class);
    private final OutboxMetrics metrics = mock(OutboxMetrics.class);
    private final OutboxEventWriter writer = new OutboxEventWriter(repository, metrics);

    private static PaymentEvent event() {
        return new PaymentCreatedEvent("agg-1", 1L, 1L, "order-1", new BigDecimal("100"),
                "NEX", "payer-addr", "payee-addr");
    }

    @Test
    void writePersistsPendingRecordAndCountsEnqueued() {
        when(repository.insertIgnore(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                anyInt(), any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), anyLong()))
                .thenReturn(1);

        writer.write(event());

        verify(repository).insertIgnore(
                eq("agg-1"),
                eq("PAYMENT"),
                eq("PAYMENT_CREATED"),
                eq(1L),
                contains("PAYMENT_CREATED"),
                eq(OutboxEventStatus.PENDING.name()),
                eq(0),
                any(LocalDateTime.class),
                isNull(),
                any(LocalDateTime.class),
                isNull(),
                eq(0L));
        verify(metrics).enqueued("PAYMENT_CREATED");
    }

    @Test
    void duplicateEventIsIgnoredWithoutError() {
        when(repository.insertIgnore(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                anyInt(), any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), anyLong()))
                .thenReturn(0);

        writer.write(event());

        verify(repository).insertIgnore(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString(),
                anyInt(), any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), anyLong());
        verify(metrics, never()).enqueued(anyString());
    }
}