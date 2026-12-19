package org.nexus.gateway.execution;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 三阶段模板的资金安全语义：阶段2 的异常/超时/空返回值都不能证明资金未动，
 * 只能交给阶段3 标记「结果不可核对」，绝不可按 FAILED 放行自动重试。
 */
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
        return new ExecutionRequest(ExecutionRequest.OperationType.REFUND,
                new BigDecimal("100"), "target", "source", "refund-1", "NEX", "order-1");
    }

    @Test
    @DisplayName("阶段2 抛异常 → 结果必须是 EXECUTED_UNVERIFIED，而非 FAILED")
    void phase2ExceptionIsUnknownNotFailed() {
        AtomicReference<OnChainResult> confirmed = new AtomicReference<>();

        template.execute(request(),
                req -> "record",
                rec -> {
                    throw new RuntimeException("connection reset after broadcast");
                },
                (rec, result) -> confirmed.set(result));

        assertTrue(confirmed.get().requiresManualVerification());
        assertEquals(OnChainResult.Status.EXECUTED_UNVERIFIED, confirmed.get().getStatus());
        assertEquals(false, confirmed.get().isFailed());
        assertNull(confirmed.get().getTxHash());
    }

    @Test
    @DisplayName("阶段2 返回 null → 结果必须是 EXECUTED_UNVERIFIED，而非 FAILED")
    void phase2NullIsUnknownNotFailed() {
        AtomicReference<OnChainResult> confirmed = new AtomicReference<>();

        template.execute(request(),
                req -> "record",
                rec -> null,
                (rec, result) -> confirmed.set(result));

        assertTrue(confirmed.get().requiresManualVerification());
        assertEquals(false, confirmed.get().isFailed());
    }
}