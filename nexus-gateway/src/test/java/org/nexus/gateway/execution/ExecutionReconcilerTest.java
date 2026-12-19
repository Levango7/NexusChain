package org.nexus.gateway.execution;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.client.ChainRpcClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link ExecutionReconciler} 单元测试：确认收敛、退避、达上限置 EXECUTION_UNKNOWN 与异常隔离。 */
class ExecutionReconcilerTest {

    private ExecutionAttemptRepository repository;
    private ChainRpcClient chainRpcClient;
    private SimpleMeterRegistry registry;
    private ExecutionReconciler reconciler;

    @BeforeEach
    void setUp() {
        repository = mock(ExecutionAttemptRepository.class);
        chainRpcClient = mock(ChainRpcClient.class);
        registry = new SimpleMeterRegistry();
        reconciler = new ExecutionReconciler(repository, chainRpcClient, registry);
    }

    private ExecutionAttempt submitted(String txHash, int attempts) {
        ExecutionAttempt attempt = new ExecutionAttempt();
        attempt.setIdempotencyKey("key-1");
        attempt.setStatus(ExecutionAttemptStatus.SUBMITTED);
        attempt.setTxHash(txHash);
        attempt.setAttempts(attempts);
        return attempt;
    }

    private void onlyCandidate(ExecutionAttempt attempt) {
        when(repository.findTop50ByStatusAndNextCheckAtLessThanEqualOrderByNextCheckAtAsc(
                any(), any())).thenReturn(List.of(attempt));
    }

    @Test
    @DisplayName("链上 CONFIRMED → 置 CONFIRMED 并清空 next_check_at，不计 stuck")
    void confirmsWhenChainConfirmed() {
        ExecutionAttempt attempt = submitted("0xhash", 0);
        onlyCandidate(attempt);
        when(chainRpcClient.getTransactionStatus("0xhash"))
                .thenReturn(Map.of("status", "CONFIRMED", "confirmations", 3));

        reconciler.reconcile();

        assertEquals(ExecutionAttemptStatus.CONFIRMED, attempt.getStatus());
        assertNull(attempt.getNextCheckAt());
        verify(repository).save(attempt);
        assertEquals(0.0, counter("nexus.execution.stuck"));
    }

    @Test
    @DisplayName("NOT_FOUND → attempts+1、设置退避并计 stuck")
    void backsOffWhenNotFound() {
        ExecutionAttempt attempt = submitted("0xhash", 0);
        onlyCandidate(attempt);
        when(chainRpcClient.getTransactionStatus("0xhash"))
                .thenReturn(Map.of("status", "NOT_FOUND"));

        reconciler.reconcile();

        assertEquals(ExecutionAttemptStatus.SUBMITTED, attempt.getStatus());
        assertEquals(1, attempt.getAttempts());
        assertNotNull(attempt.getNextCheckAt());
        assertEquals(1.0, counter("nexus.execution.stuck"));
        assertEquals(0.0, counter("nexus.execution.unknown"));
    }

    @Test
    @DisplayName("达到 max-checks → 置 EXECUTION_UNKNOWN（非终态）并计 unknown，绝不置 FAILED")
    void unknownWhenMaxChecksReached() {
        ExecutionAttempt attempt = submitted("0xhash", 19);
        onlyCandidate(attempt);
        when(chainRpcClient.getTransactionStatus("0xhash"))
                .thenReturn(Map.of("status", "NOT_FOUND"));

        reconciler.reconcile();

        assertEquals(ExecutionAttemptStatus.EXECUTION_UNKNOWN, attempt.getStatus());
        assertEquals(20, attempt.getAttempts());
        assertNull(attempt.getNextCheckAt());
        assertEquals(false, attempt.getStatus().isTerminal());
        assertEquals(1.0, counter("nexus.execution.stuck"));
        assertEquals(1.0, counter("nexus.execution.unknown"));
    }

    @Test
    @DisplayName("查询异常且达到 max-checks → EXECUTION_UNKNOWN，不误判确定未动账")
    void unknownWhenQueryExceptionAtMaxChecks() {
        ExecutionAttempt attempt = submitted("0xhash", 19);
        onlyCandidate(attempt);
        when(chainRpcClient.getTransactionStatus(anyString()))
                .thenThrow(new RuntimeException("rpc down"));

        reconciler.reconcile();

        assertEquals(ExecutionAttemptStatus.EXECUTION_UNKNOWN, attempt.getStatus());
        assertEquals(20, attempt.getAttempts());
        assertNull(attempt.getNextCheckAt());
        assertEquals(1.0, counter("nexus.execution.unknown"));
    }

    @Test
    @DisplayName("链上查询异常 → 走退避路径并计 stuck，异常不外抛")
    void backsOffOnQueryException() {
        ExecutionAttempt attempt = submitted("0xhash", 0);
        onlyCandidate(attempt);
        when(chainRpcClient.getTransactionStatus(anyString()))
                .thenThrow(new RuntimeException("rpc down"));

        reconciler.reconcile();

        assertEquals(ExecutionAttemptStatus.SUBMITTED, attempt.getStatus());
        assertEquals(1, attempt.getAttempts());
        assertNotNull(attempt.getNextCheckAt());
        assertEquals(1.0, counter("nexus.execution.stuck"));
    }

    private double counter(String name) {
        var counter = registry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }
}