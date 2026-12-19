package org.nexus.gateway.execution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.LocalDateTime;

/**
 * 执行台账实体（R13，见 V112 迁移）。
 *
 * <p>为每次「本地落库 + 链上调用」保留一条唯一记录（{@code idempotency_key} 唯一），
 * 让悬挂态可被 {@link ExecutionReconciler} 定时收敛并暴露 {@code nexus.execution.stuck}
 * 指标。写入由 {@link ExecutionAttemptRecorder} 在三阶段分别推进状态。</p>
 */
@Entity
@Table(name = "execution_attempts")
public class ExecutionAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 幂等键（唯一）：同一笔执行意图只对应一条台账。 */
    @Column(name = "idempotency_key", nullable = false, length = 160)
    private String idempotencyKey;

    /** 操作类型（REFUND / WITHDRAWAL / SETTLEMENT）。 */
    @Column(name = "operation_type", nullable = false, length = 32)
    private String operationType;

    /** 业务引用 ID（订单/提现/结算单等），用于跨表关联与排障。 */
    @Column(name = "business_ref_id", length = 128)
    private String businessRefId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ExecutionAttemptStatus status;

    /** 链上交易哈希；仅在拿到确定哈希时写入。 */
    @Column(name = "tx_hash", length = 128)
    private String txHash;

    /** 收敛器查询次数（含失败/未确认次数）。 */
    @Column(name = "attempts", nullable = false)
    private int attempts;

    /** 下次允许收敛扫描的时间；终态时清空。 */
    @Column(name = "next_check_at")
    private LocalDateTime nextCheckAt;

    /** 最近一次失败/未确认原因（排障用）。 */
    @Column(name = "last_error", length = 512)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** 乐观锁：多副本并发收敛同一条记录时，后提交者失败而非静默覆盖。 */
    @Version
    @Column(name = "version")
    private Long version;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }

    public String getOperationType() { return operationType; }
    public void setOperationType(String operationType) { this.operationType = operationType; }

    public String getBusinessRefId() { return businessRefId; }
    public void setBusinessRefId(String businessRefId) { this.businessRefId = businessRefId; }

    public ExecutionAttemptStatus getStatus() { return status; }
    public void setStatus(ExecutionAttemptStatus status) { this.status = status; }

    public String getTxHash() { return txHash; }
    public void setTxHash(String txHash) { this.txHash = txHash; }

    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }

    public LocalDateTime getNextCheckAt() { return nextCheckAt; }
    public void setNextCheckAt(LocalDateTime nextCheckAt) { this.nextCheckAt = nextCheckAt; }

    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}