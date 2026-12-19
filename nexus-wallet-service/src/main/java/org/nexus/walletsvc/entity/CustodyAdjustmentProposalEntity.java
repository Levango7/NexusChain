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
 * ADJUSTMENT 提案（D Phase 2）：双人审批后由系统写账本分录入账。
 *
 * <p>提案只记录「差额 + 证据 + 余额快照」；金额有符号，正=增加投影余额，负=减少。
 * 账本分录与投影更新由 {@code CustodyLedgerService.postAdjustment} 在同一事务内完成。</p>
 */
@Entity
@Table(name = "custody_adjustment_proposals")
public class CustodyAdjustmentProposalEntity {

    public enum Status {
        PROPOSED,
        APPROVED,
        POSTED,
        REJECTED,
        EXPIRED,
        STALE
    }

    public enum ReasonCode {
        CHAIN_RECON,
        MANUAL_CORRECTION,
        FEE_CORRECTION,
        MIGRATION,
        OTHER
    }

    @Id
    @Column(name = "request_id", length = 64)
    private String requestId;

    @Column(name = "tier", nullable = false, length = 16)
    private String tier;

    @Column(name = "asset", nullable = false, length = 16)
    private String asset = "NEX";

    @Column(name = "amount", nullable = false, precision = 36, scale = 18)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "reason_code", nullable = false, length = 32)
    private ReasonCode reasonCode;

    @Column(name = "evidence_ref", nullable = false, length = 256)
    private String evidenceRef;

    @Column(name = "observed_balance", nullable = false, precision = 36, scale = 18)
    private BigDecimal observedBalance;

    @Column(name = "ledger_balance", nullable = false, precision = 36, scale = 18)
    private BigDecimal ledgerBalance;

    @Column(name = "block_height")
    private Long blockHeight;

    @Column(name = "snapshot_digest", length = 128)
    private String snapshotDigest;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status = Status.PROPOSED;

    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    @Column(name = "approver1", length = 64)
    private String approver1;

    @Column(name = "approver2", length = 64)
    private String approver2;

    @Column(name = "rejected_by", length = 64)
    private String rejectedBy;

    @Column(name = "reject_reason", length = 512)
    private String rejectReason;

    @Column(name = "ledger_entry_key", length = 128)
    private String ledgerEntryKey;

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

    public String getTier() { return tier; }
    public void setTier(String tier) { this.tier = tier; }

    public String getAsset() { return asset; }
    public void setAsset(String asset) { this.asset = asset; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public ReasonCode getReasonCode() { return reasonCode; }
    public void setReasonCode(ReasonCode reasonCode) { this.reasonCode = reasonCode; }

    public String getEvidenceRef() { return evidenceRef; }
    public void setEvidenceRef(String evidenceRef) { this.evidenceRef = evidenceRef; }

    public BigDecimal getObservedBalance() { return observedBalance; }
    public void setObservedBalance(BigDecimal observedBalance) { this.observedBalance = observedBalance; }

    public BigDecimal getLedgerBalance() { return ledgerBalance; }
    public void setLedgerBalance(BigDecimal ledgerBalance) { this.ledgerBalance = ledgerBalance; }

    public Long getBlockHeight() { return blockHeight; }
    public void setBlockHeight(Long blockHeight) { this.blockHeight = blockHeight; }

    public String getSnapshotDigest() { return snapshotDigest; }
    public void setSnapshotDigest(String snapshotDigest) { this.snapshotDigest = snapshotDigest; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }

    public String getApprover1() { return approver1; }
    public void setApprover1(String approver1) { this.approver1 = approver1; }

    public String getApprover2() { return approver2; }
    public void setApprover2(String approver2) { this.approver2 = approver2; }

    public String getRejectedBy() { return rejectedBy; }
    public void setRejectedBy(String rejectedBy) { this.rejectedBy = rejectedBy; }

    public String getRejectReason() { return rejectReason; }
    public void setRejectReason(String rejectReason) { this.rejectReason = rejectReason; }

    public String getLedgerEntryKey() { return ledgerEntryKey; }
    public void setLedgerEntryKey(String ledgerEntryKey) { this.ledgerEntryKey = ledgerEntryKey; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
