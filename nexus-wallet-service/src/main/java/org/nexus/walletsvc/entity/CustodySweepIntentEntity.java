package org.nexus.walletsvc.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 手工 HOT→COLD 归集意图，映射 {@code custody_sweep_intents}（Flyway V14）。
 *
 * <p>状态机：PENDING → EXECUTING → COMPLETED / FAILED / UNVERIFIED。
 * 账本两腿分录在 EXECUTING 前进/进入时 POSTED（先记账再广播），确定失败后
 * REVERSED 恢复余额；UNVERIFIED 保持 POSTED（按可能已出处理）。</p>
 *
 * <p>同一 {@code requestId} 的重试按状态短路，绝不二次广播；新的归集必须换新 ID。</p>
 */
@Entity
@Table(name = "custody_sweep_intents")
public class CustodySweepIntentEntity {

    public enum SweepStatus {
        /** 意图已登记，未抢占。 */
        PENDING,
        /** 已抢占：两腿分录已 POSTED，链上广播进行中/曾进行。 */
        EXECUTING,
        /** 链上成功并回填哈希。 */
        COMPLETED,
        /** 确定未动账：分录已 REVERSED、余额已恢复。 */
        FAILED,
        /** 链上结果不明：分录保持 POSTED，等人工核对。 */
        UNVERIFIED
    }

    @Id
    @Column(name = "request_id", nullable = false, length = 64)
    private String requestId;

    @Column(name = "cold_address", nullable = false, length = 128)
    private String coldAddress;

    @Column(name = "amount", nullable = false, precision = 36, scale = 18)
    private BigDecimal amount;

    @Column(name = "asset", nullable = false, length = 16)
    private String asset;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private SweepStatus status = SweepStatus.PENDING;

    @Column(name = "chain_tx_hash", length = 128)
    private String chainTxHash;

    @Column(name = "reason", length = 1024)
    private String reason;

    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    @Column(name = "executed_at")
    private LocalDateTime executedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(name = "version")
    private Long version;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }

    public String getColdAddress() { return coldAddress; }
    public void setColdAddress(String coldAddress) { this.coldAddress = coldAddress; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getAsset() { return asset; }
    public void setAsset(String asset) { this.asset = asset; }

    public SweepStatus getStatus() { return status; }
    public void setStatus(SweepStatus status) { this.status = status; }

    public String getChainTxHash() { return chainTxHash; }
    public void setChainTxHash(String chainTxHash) { this.chainTxHash = chainTxHash; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }

    public LocalDateTime getExecutedAt() { return executedAt; }
    public void setExecutedAt(LocalDateTime executedAt) { this.executedAt = executedAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
