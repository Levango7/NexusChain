package org.nexus.gateway.execution;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * 执行台账记录器（R13）。
 *
 * <p>由 {@link ThreePhaseExecutionTemplate} 在三阶段分别调用：
 * 阶段1 后 {@link #onPersisted}（PENDING）、阶段2 后 {@link #onSubmitted}（SUBMITTED）、
 * 阶段3 后 {@link #onConfirmed}（CONFIRMED / FAILED）。</p>
 *
 * <p><b>资金/主流程安全边界</b>：台账是旁路观测，任何写入失败只记 WARN，绝不向调用方抛出，
 * 不得影响主执行流程。每个回调在独立的 {@code REQUIRES_NEW} 事务内执行，
 * 与主流程事务隔离，也避免把主流程事务标记为 rollback-only。</p>
 */
@Component
public class ExecutionAttemptRecorder {

    private static final Logger log = LoggerFactory.getLogger(ExecutionAttemptRecorder.class);

    private final ExecutionAttemptRepository repository;
    private final TransactionTemplate requiresNewTx;

    private final Counter submittedCounter;
    private final Counter confirmedCounter;
    private final Counter failedCounter;

    /** 记录 SUBMITTED 后首次允许收敛的延迟（= 悬挂阈值），默认 300 秒。 */
    @Value("${nexus.execution.stuck-threshold-seconds:300}")
    private long stuckThresholdSeconds = 300;

    public ExecutionAttemptRecorder(ExecutionAttemptRepository repository,
                                    PlatformTransactionManager transactionManager,
                                    MeterRegistry meterRegistry) {
        this.repository = repository;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.submittedCounter = Counter.builder("nexus.execution.submitted")
                .description("Total execution attempts that reached SUBMITTED").register(meterRegistry);
        this.confirmedCounter = Counter.builder("nexus.execution.confirmed")
                .description("Total execution attempts confirmed on-chain").register(meterRegistry);
        this.failedCounter = Counter.builder("nexus.execution.failed")
                .description("Total execution attempts that reached FAILED").register(meterRegistry);
    }

    /**
     * 阶段1：登记一条 PENDING 台账（{@code INSERT IGNORE} 幂等）。
     *
     * @param request 执行请求
     * @param record  阶段1 落库返回的业务记录（当前仅用于保持契约签名，不参与写入）
     */
    public void onPersisted(ExecutionRequest request, Object record) {
        if (request == null || request.getIdempotencyKey() == null) {
            return;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            requiresNewTx.executeWithoutResult(status -> repository.insertIgnore(
                    request.getIdempotencyKey(),
                    request.getOperationType() != null ? request.getOperationType().name() : null,
                    request.getBusinessRefId(),
                    ExecutionAttemptStatus.PENDING.name(),
                    now,
                    now));
        } catch (RuntimeException e) {
            log.warn("execution_attempts onPersisted 写入失败（忽略，不影响主流程）: key={}, error={}",
                    request.getIdempotencyKey(), e.getMessage());
        }
    }

    /**
     * 阶段2：拿到交易哈希后置 SUBMITTED，并安排首次收敛时间。
     *
     * <p>仅当 {@code txHash} 非空白时推进；否则保持 PENDING。</p>
     */
    public void onSubmitted(ExecutionRequest request, String txHash) {
        if (request == null || request.getIdempotencyKey() == null
                || txHash == null || txHash.isBlank()) {
            return;
        }
        try {
            requiresNewTx.executeWithoutResult(status ->
                    repository.findByIdempotencyKey(request.getIdempotencyKey()).ifPresent(a -> {
                        a.setStatus(ExecutionAttemptStatus.SUBMITTED);
                        a.setTxHash(truncate(txHash, 128));
                        a.setNextCheckAt(LocalDateTime.now().plusSeconds(stuckThresholdSeconds));
                        a.setLastError(null);
                        repository.save(a);
                    }));
            submittedCounter.increment();
        } catch (RuntimeException e) {
            log.warn("execution_attempts onSubmitted 写入失败（忽略，不影响主流程）: key={}, error={}",
                    request.getIdempotencyKey(), e.getMessage());
        }
    }

    /**
     * 阶段3：落定终态或维持非终态。
     *
     * <ul>
     *   <li>成功 → CONFIRMED，清空 {@code next_check_at}；</li>
     *   <li>失败 → FAILED，清空 {@code next_check_at} 并记录 {@code last_error}；</li>
     *   <li>待确认/待审批等非终态 → 若已有交易哈希则保持 SUBMITTED 并重排收敛时间。</li>
     * </ul>
     */
    public void onConfirmed(ExecutionRequest request, OnChainResult result) {
        if (request == null || request.getIdempotencyKey() == null || result == null) {
            return;
        }
        try {
            requiresNewTx.executeWithoutResult(status ->
                    repository.findByIdempotencyKey(request.getIdempotencyKey()).ifPresent(a -> {
                        if (result.isSuccess()) {
                            a.setStatus(ExecutionAttemptStatus.CONFIRMED);
                            if (result.getTxHash() != null && !result.getTxHash().isBlank()) {
                                a.setTxHash(truncate(result.getTxHash(), 128));
                            }
                            a.setNextCheckAt(null);
                            a.setLastError(null);
                        } else if (result.isFailed()) {
                            a.setStatus(ExecutionAttemptStatus.FAILED);
                            a.setNextCheckAt(null);
                            a.setLastError(truncate(result.getError(), 512));
                        } else if (result.isAwaitingApproval()) {
                            // 大额签名待审批：非终态、未广播；审批执行由业务域 reconciler 推进，
                            // 台账明确留在 AWAITING_APPROVAL 而不是含混的 PENDING。
                            a.setStatus(ExecutionAttemptStatus.AWAITING_APPROVAL);
                            a.setNextCheckAt(null);
                            a.setLastError(truncate("awaiting approval: " + result.getApprovalId(), 512));
                        } else if (result.requiresManualVerification()) {
                            // 资金可能已动、结果不可核对：非终态，禁自动重放，交人工核对。
                            a.setStatus(ExecutionAttemptStatus.EXECUTION_UNKNOWN);
                            a.setNextCheckAt(null);
                            a.setLastError(truncate(result.getError(), 512));
                        } else if (a.getTxHash() != null && !a.getTxHash().isBlank()) {
                            // 非终态（PENDING_CONFIRMATION 等）但已广播：保持 SUBMITTED，交由收敛器接管
                            a.setStatus(ExecutionAttemptStatus.SUBMITTED);
                            a.setNextCheckAt(LocalDateTime.now().plusSeconds(stuckThresholdSeconds));
                        }
                        repository.save(a);
                    }));
            if (result.isSuccess()) {
                confirmedCounter.increment();
            } else if (result.isFailed()) {
                failedCounter.increment();
            }
        } catch (RuntimeException e) {
            log.warn("execution_attempts onConfirmed 写入失败（忽略，不影响主流程）: key={}, error={}",
                    request.getIdempotencyKey(), e.getMessage());
        }
    }

    /** 台账列长度上限（V112：last_error 512 / tx_hash 128），超长写入会让整个 REQUIRES_NEW 事务失败。 */
    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}