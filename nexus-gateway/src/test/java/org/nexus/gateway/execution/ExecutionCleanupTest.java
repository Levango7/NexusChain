package org.nexus.gateway.execution;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.gateway.client.ChainRpcClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ExecutionReconciler#cleanupTerminal()} 与 {@link ExecutionAttemptRepository}
 * 保留清理单测：保留期窗口、只删终态、单批上限 5000。
 */
class ExecutionCleanupTest {

    private static final int RETENTION_DAYS = 30;

    private final ExecutionAttemptRepository repository = mock(ExecutionAttemptRepository.class);
    private final ChainRpcClient chainRpcClient = mock(ChainRpcClient.class);

    private ExecutionReconciler reconciler() {
        ExecutionReconciler reconciler =
                new ExecutionReconciler(repository, chainRpcClient, new SimpleMeterRegistry());
        ReflectionTestUtils.setField(reconciler, "retentionDays", RETENTION_DAYS);
        return reconciler;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("cleanupTerminal: 只删除 CONFIRMED/FAILED 且 updated_at 早于保留期截止点的台账")
    void cleanupTerminal_deletesOnlyTerminalOlderThanCutoff() {
        when(repository.deleteByStatusInAndUpdatedAtBefore(any(Collection.class), any(LocalDateTime.class)))
                .thenReturn(5L);

        LocalDateTime earliest = LocalDateTime.now().minusDays(RETENTION_DAYS);
        reconciler().cleanupTerminal();
        LocalDateTime latest = LocalDateTime.now().minusDays(RETENTION_DAYS);

        ArgumentCaptor<Collection<ExecutionAttemptStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).deleteByStatusInAndUpdatedAtBefore(statuses.capture(), cutoff.capture());
        assertEquals(List.of(ExecutionAttemptStatus.CONFIRMED, ExecutionAttemptStatus.FAILED),
                List.copyOf(statuses.getValue()));
        assertFalse(cutoff.getValue().isBefore(earliest));
        assertFalse(cutoff.getValue().isAfter(latest));
    }

    @Test
    @DisplayName("cleanupTerminal: 保留天数可配置，cutoff 随配置变化")
    void cleanupTerminal_usesConfiguredRetentionDays() {
        ExecutionReconciler reconciler = reconciler();
        ReflectionTestUtils.setField(reconciler, "retentionDays", 7);
        when(repository.deleteByStatusInAndUpdatedAtBefore(any(), any(LocalDateTime.class)))
                .thenReturn(0L);

        LocalDateTime earliest = LocalDateTime.now().minusDays(7);
        reconciler.cleanupTerminal();
        LocalDateTime latest = LocalDateTime.now().minusDays(7);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).deleteByStatusInAndUpdatedAtBefore(any(), cutoff.capture());
        assertFalse(cutoff.getValue().isBefore(earliest));
        assertFalse(cutoff.getValue().isAfter(latest));
    }

    @Test
    @DisplayName("deleteByStatusInAndUpdatedAtBefore: 单批最多取 5000 条候选并按 id 删除")
    void deleteByStatusInAndUpdatedAtBefore_capsBatchAt5000() {
        ExecutionAttemptRepository realRepository =
                mock(ExecutionAttemptRepository.class, CALLS_REAL_METHODS);
        List<ExecutionAttempt> candidates = IntStream.range(0, 5000)
                .mapToObj(i -> {
                    ExecutionAttempt attempt = new ExecutionAttempt();
                    attempt.setId((long) i);
                    return attempt;
                })
                .toList();
        List<ExecutionAttemptStatus> terminal =
                List.of(ExecutionAttemptStatus.CONFIRMED, ExecutionAttemptStatus.FAILED);
        when(realRepository.findTop5000ByStatusInAndUpdatedAtBeforeOrderByIdAsc(
                eq(terminal), any(LocalDateTime.class))).thenReturn(candidates);
        when(realRepository.deleteByIdIn(any())).thenReturn(5000L);

        long deleted = realRepository.deleteByStatusInAndUpdatedAtBefore(terminal, LocalDateTime.now());

        assertEquals(5000, deleted);
        verify(realRepository).findTop5000ByStatusInAndUpdatedAtBeforeOrderByIdAsc(
                eq(terminal), any(LocalDateTime.class));
        verify(realRepository).deleteByIdIn(argThat(ids -> ids.size() == 5000));
    }
}