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
 * 人工 cold→hot 调拨申请（2026-12-29）：
 * OPERATOR/ADMIN 提案 → 两名不同 ADMIN 双签 → 线下冷签名/转账后回填 txHash 与证据 →
 * 系统在同一事务内写两条 REBALANCE 分录并更新 COLD/HOT 投影。
 *
 * <p>系统<b>不</b>发起冷签名、不广播、不自动核对链上交易；本表只记录双人审批、
 * 线下操作证据与对应的账本两腿分录。自动 cold→hot 路径仍由
 * {@code legacyColdPathsEnabled=false} 硬关闭。</p>
 */
@Entity
@Table(name = "custody_manual_rebalances")
public class CustodyManualRebalanceEntity {

    public enum Status {
        PROPOSED,
        APPROVED,
        POSTED,
        REJECTED,
        EXPIRED
    }

    @Id
    @Column(name = "request_id", length = 64)
    private String requestId;

    @Column(name = "asset", nullable = false, length = 16)
    private String asset = "NEX";

    /** 正数：调出 COLD 并调入 HOT 的本金金额。 */
    @Column(name = "amount", nullable = false, precision = 36, scale = 18)
    private BigDecimal amount;

    /** 提案时的热钱包目标地址快照（固定来自 nexus.wallet.platform-address）。 */
    @Column(name = "hot_address", nullable = false, length = 128)
    private String hotAddress;

    /** 提案时的冷钱包来源地址快照（固定来自 nexus.custody.cold-wallet-address）。 */
    @Column(name = "cold_address", nullable = false, length = 128)
    private String coldAddress;

    @Column(name = "reason", nullable = false, length = 512)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status = Status.PROPOSED;

    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    @Column(name = "approver1", length = 64)
    private String approver1;

    @Column(name = "approver2", length = 64)
    private String approver2;

    /** 回填线下链上转账哈希的确认人。 */
    @Column(name = "confirmed_by", length = 64)
    private String confirmedBy;

    @Column(name = "tx_hash", length = 128)
    private String txHash;

    @Column(name = "evidence_ref", length = 256)
    private String evidenceRef;

    @Column(name = "ledger_entry_key", length = 128)
    private String ledgerEntryKey;

    @Column(name = "rejected_by", length = 64)
    private String rejectedBy;

    @Column(name = "reject_reason", length = 512)
    private String rejectReason;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(name = "version")
    private Long version;

    @PrePersist
    protected void onCreate() {
        if (asset == null || asset.isBlank()) {
            asset = "NEX";
        }
        if (status == null) {
            status = Status.PROPOSED;
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        updatedAt = createdAt;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }

    public String getAsset() { return asset; }
    public void setAsset(String asset) { this.asset = asset; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getHotAddress() { return hotAddress; }
    public void setHotAddress(String hotAddress) { this.hotAddress = hotAddress; }

    public String getColdAddress() { return coldAddress; }
    public void setColdAddress(String coldAddress) { this.coldAddress = coldAddress; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }

    public String getApprover1() { return approver1; }
    public void setApprover1(String approver1) { this.approver1 = approver1; }

    public String getApprover2() { return approver2; }
    public void setApprover2(String approver2) { this.approver2 = approver2; }

    public String getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(String confirmedBy) { this.confirmedBy = confirmedBy; }

    public String getTxHash() { return txHash; }
    public void setTxHash(String txHash) { this.txHash = txHash; }

    public String getEvidenceRef() { return evidenceRef; }
    public void setEvidenceRef(String evidenceRef) { this.evidenceRef = evidenceRef; }

    public String getLedgerEntryKey() { return ledgerEntryKey; }
    public void setLedgerEntryKey(String ledgerEntryKey) { this.ledgerEntryKey = ledgerEntryKey; }

    public String getRejectedBy() { return rejectedBy; }
    public void setRejectedBy(String rejectedBy) { this.rejectedBy = rejectedBy; }

    public String getRejectReason() { return rejectReason; }
    public void setRejectReason(String rejectReason) { this.rejectReason = rejectReason; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
