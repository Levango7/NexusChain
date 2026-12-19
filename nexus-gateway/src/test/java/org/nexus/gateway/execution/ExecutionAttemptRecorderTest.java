package org.nexus.gateway.execution;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.execution.ExecutionRequest.OperationType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link ExecutionAttemptRecorder} 单元测试：三阶段写入、幂等跳过、失败隔离与指标计数。 */
class ExecutionAttemptRecorderTest {

    private ExecutionAttemptRepository repository;
    private SimpleMeterRegistry registry;
    private ExecutionAttemptRecorder recorder;

    @BeforeEach
    void setUp() {
        repository = mock(ExecutionAttemptRepository.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        registry = new SimpleMeterRegistry();
        recorder = new ExecutionAttemptRecorder(repository, txManager, registry);
    }

    private ExecutionRequest request() {
        return new ExecutionRequest(OperationType.REFUND, new BigDecimal("10"),
                "to-addr", "from-addr", "key-1", "NEX", "order-1");
    }

    @Test
    @DisplayName("onPersisted 以 PENDING 幂等登记台账，写入失败被吞掉")
    void onPersistedWritesPendingAndSwallowsFailure() {
        recorder.onPersisted(request(), new Object());
        verify(repository).insertIgnore(eq("key-1"), eq("REFUND"), eq("order-1"),
                eq("PENDING"), any(), any());

        when(repository.insertIgnore(any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("db down"));
        assertDoesNotThrow(() -> recorder.onPersisted(request(), new Object()));
    }

    @Test
    @DisplayName("onSubmitted 空白 txHash 不推进")
    void onSubmittedSkipsBlankTxHash() {
        recorder.onSubmitted(request(), "   ");
        verify(repository, never()).findByIdempotencyKey(any());
        assertEquals(0.0, counter("nexus.execution.submitted"));
    }

    @Test
    @DisplayName("onSubmitted 非空白 txHash 置 SUBMITTED 并安排收敛时间")
    void onSubmittedMarksSubmitted() {
        ExecutionAttempt attempt = new ExecutionAttempt();
        attempt.setIdempotencyKey("key-1");
        when(repository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(attempt));

        recorder.onSubmitted(request(), "0xhash");

        assertEquals(ExecutionAttemptStatus.SUBMITTED, attempt.getStatus());
        assertEquals("0xhash", attempt.getTxHash());
        assertNotNull(attempt.getNextCheckAt());
        verify(repository).save(attempt);
        assertEquals(1.0, counter("nexus.execution.submitted"));
    }

    @Test
    @DisplayName("onConfirmed 成功置 CONFIRMED 并清空 next_check_at")
    void onConfirmedSuccess() {
        ExecutionAttempt attempt = new ExecutionAttempt();
        attempt.setIdempotencyKey("key-1");
        attempt.setNextCheckAt(LocalDateTime.now());
        when(repository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(attempt));

        recorder.onConfirmed(request(), OnChainResult.success("0xhash", false));

        assertEquals(ExecutionAttemptStatus.CONFIRMED, attempt.getStatus());
        assertNull(attempt.getNextCheckAt());
        assertEquals(1.0, counter("nexus.execution.confirmed"));
    }

    @Test
    @DisplayName("onConfirmed 失败置 FAILED 并记录错误")
    void onConfirmedFailure() {
        ExecutionAttempt attempt = new ExecutionAttempt();
        attempt.setIdempotencyKey("key-1");
        when(repository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(attempt));

        recorder.onConfirmed(request(), OnChainResult.failure("boom", false));

        assertEquals(ExecutionAttemptStatus.FAILED, attempt.getStatus());
        assertNull(attempt.getNextCheckAt());
        assertEquals("boom", attempt.getLastError());
        assertEquals(1.0, counter("nexus.execution.failed"));
    }

    @Test
    @DisplayName("onConfirmed 结果不可核对 → EXECUTION_UNKNOWN（非终态），不置 FAILED")
    void onConfirmedExecutedUnverified() {
        ExecutionAttempt attempt = new ExecutionAttempt();
        attempt.setIdempotencyKey("key-1");
        when(repository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(attempt));

        recorder.onConfirmed(request(),
                OnChainResult.executedUnverified("approval-1", "timeout after broadcast"));

        assertEquals(ExecutionAttemptStatus.EXECUTION_UNKNOWN, attempt.getStatus());
        assertNull(attempt.getNextCheckAt());
        assertEquals("timeout after broadcast", attempt.getLastError());
        assertEquals(false, attempt.getStatus().isTerminal());
    }

    private double counter(String name) {
        var counter = registry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }
}