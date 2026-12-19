package org.nexus.gateway.event.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.gateway.event.sourcing.KafkaEventStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OutboxPublisher#cleanupSent()} 与 {@link OutboxEventRepository} 保留清理单测：
 * 保留期窗口、只删 SENT、单批上限 5000。
 */
class OutboxCleanupTest {

    private static final int RETENTION_DAYS = 7;

    private final OutboxEventRepository repository = mock(OutboxEventRepository.class);
    private final KafkaEventStore kafkaEventStore = mock(KafkaEventStore.class);
    private final OutboxMetrics metrics = mock(OutboxMetrics.class);

    private OutboxPublisher publisher() {
        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaEventStore, metrics, 10);
        ReflectionTestUtils.setField(publisher, "retentionDays", RETENTION_DAYS);
        return publisher;
    }

    @Test
    @DisplayName("cleanupSent: 只删除 SENT 且 sent_at 早于 now - retention-days 的记录")
    void cleanupSent_deletesOnlySentOlderThanCutoff() {
        when(repository.deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.SENT), any(LocalDateTime.class)))
                .thenReturn(12L);

        LocalDateTime earliest = LocalDateTime.now().minusDays(RETENTION_DAYS);
        publisher().cleanupSent();
        LocalDateTime latest = LocalDateTime.now().minusDays(RETENTION_DAYS);

        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.SENT), cutoff.capture());
        assertFalse(cutoff.getValue().isBefore(earliest));
        assertFalse(cutoff.getValue().isAfter(latest));
        verify(repository, never())
                .deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.PENDING), any(LocalDateTime.class));
        verify(repository, never())
                .deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.FAILED), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("cleanupSent: 保留天数可配置，cutoff 随配置变化")
    void cleanupSent_usesConfiguredRetentionDays() {
        OutboxPublisher publisher = publisher();
        ReflectionTestUtils.setField(publisher, "retentionDays", 30);
        when(repository.deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.SENT), any(LocalDateTime.class)))
                .thenReturn(0L);

        LocalDateTime earliest = LocalDateTime.now().minusDays(30);
        publisher.cleanupSent();
        LocalDateTime latest = LocalDateTime.now().minusDays(30);

        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).deleteByStatusAndSentAtBefore(eq(OutboxEventStatus.SENT), cutoff.capture());
        assertFalse(cutoff.getValue().isBefore(earliest));
        assertFalse(cutoff.getValue().isAfter(latest));
    }

    @Test
    @DisplayName("deleteByStatusAndSentAtBefore: 单批最多取 5000 条候选并按 id 删除")
    void deleteByStatusAndSentAtBefore_capsBatchAt5000() {
        OutboxEventRepository realRepository = mock(OutboxEventRepository.class, CALLS_REAL_METHODS);
        List<OutboxEvent> candidates = IntStream.range(0, 5000)
                .mapToObj(i -> {
                    OutboxEvent event = new OutboxEvent();
                    event.setId((long) i);
                    return event;
                })
                .toList();
        when(realRepository.findTop5000ByStatusAndSentAtBeforeOrderByIdAsc(
                eq(OutboxEventStatus.SENT), any(LocalDateTime.class))).thenReturn(candidates);
        when(realRepository.deleteByIdIn(any())).thenReturn(5000L);

        long deleted = realRepository.deleteByStatusAndSentAtBefore(
                OutboxEventStatus.SENT, LocalDateTime.now());

        assertEquals(5000, deleted);
        verify(realRepository).findTop5000ByStatusAndSentAtBeforeOrderByIdAsc(
                eq(OutboxEventStatus.SENT), any(LocalDateTime.class));
        verify(realRepository).deleteByIdIn(argThat(ids -> ids.size() == 5000));
    }
}