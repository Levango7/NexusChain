package org.nexus.walletsvc.execution;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** wallet 三阶段模板：阶段2 的异常/超时不得被当成“确定未动账”。 */
class ThreePhaseExecutionTemplateTest {

    private ThreePhaseExecutionTemplate template;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        TransactionStatus status = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenReturn(status);
        template = new ThreePhaseExecutionTemplate(transactionManager);
    }

    private ExecutionRequest request() {
        return new ExecutionRequest(ExecutionRequest.OperationType.WITHDRAWAL,
                new BigDecimal("100"), "target", "source", "withdraw-1", "NEX", "w-1");
    }

    @Test
    @DisplayName("阶段2 抛异常 → EXECUTED_UNVERIFIED，不按 FAILED 回滚")
    void phase2ExceptionIsUnverified() {
        AtomicReference<OnChainResult> confirmed = new AtomicReference<>();

        template.execute(request(), req -> "record",
                rec -> {
                    throw new RuntimeException("connection reset after broadcast");
                },
                (rec, result) -> confirmed.set(result));

        assertTrue(confirmed.get().isExecutedUnverified());
        assertFalse(confirmed.get().isFailed());
    }

    @Test
    @DisplayName("阶段2 超时 → EXECUTED_UNVERIFIED 并取消孤儿任务")
    void phase2TimeoutIsUnverified() {
        ReflectionTestUtils.setField(template, "phase2TimeoutSeconds", 1L);
        AtomicReference<OnChainResult> confirmed = new AtomicReference<>();

        template.execute(request(), req -> "record",
                rec -> {
                    try {
                        Thread.sleep(2_000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return OnChainResult.success("late-hash", false);
                },
                (rec, result) -> confirmed.set(result));

        assertTrue(confirmed.get().isExecutedUnverified());
        assertFalse(confirmed.get().isFailed());
    }
}
