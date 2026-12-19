package org.nexus.walletsvc.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 提现出款 HOT 扣账意图（docs/money-outlet-boundary.md §3.1）。
 *
 * <p>{@code requestId} 为幂等键：同一笔提现无论重试多少次，最多扣减一次 HOT。
 * 记录与提现 {@code EXECUTED / EXECUTED_UNVERIFIED} 状态在同一事务内写入；
 * 余额不足时保持 {@link #STATUS_PENDING}，由重试任务在补足后完成扣减，
 * 绝不把 HOT 扣成负数，也不回滚已上链的执行结果。</p>
 */
@Entity
@Table(name = "custody_withdrawal_debits")
public class CustodyWithdrawalDebitEntity {

    /** 已登记出款意图，尚未扣减 HOT（余额不足/待重试）。 */
    public static final String STATUS_PENDING = "PENDING";

    /** HOT 已完成扣减。 */
    public static final String STATUS_DEBITED = "DEBITED";

    @Id
    @Column(name = "request_id", length = 64)
    private String requestId;

    @Column(name = "amount", nullable = false, precision = 36, scale = 18)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 16)
    private String currency;

    @Column(name = "status", nullable = false, length = 16)
    private String status = STATUS_PENDING;

    /**
     * 该 debit 行是否必须对应一条 POSTED ledger 分录。
     * V11 前遗留的 DEBITED 行默认 false（已含在 V10 期初余额里，不能按缺分录告警）；
     * 新代码创建的意图一律 true。
     */
    @Column(name = "ledger_entry_required", nullable = false)
    private boolean ledgerEntryRequired = false;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(name = "version")
    private Long version;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    // --- Getters and Setters ---

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public boolean isLedgerEntryRequired() { return ledgerEntryRequired; }
    public void setLedgerEntryRequired(boolean ledgerEntryRequired) {
        this.ledgerEntryRequired = ledgerEntryRequired;
    }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
