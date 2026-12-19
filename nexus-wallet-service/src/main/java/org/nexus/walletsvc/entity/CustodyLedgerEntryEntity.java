package org.nexus.walletsvc.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 托管调整分录（资金账本唯一事实源，docs/money-outlet-boundary.md §3.2）。
 *
 * <p>余额 {@code custody_balances} 是投影：对每个 {@code (tier, asset)}，余额必须等于
 * 余额必须等于所有 {@link CustodyLedgerStatus#POSTED} 分录之和（GENESIS 是期初分录）。
 * 任何余额变化都必须先落一条
 * 分录，并在同一本地事务中更新投影。</p>
 *
 * <p>{@code entryKey} 是幂等键（数据库唯一约束）：同一提现 requestId / GENESIS /
 * 调拨意图重复提交时不得产生第二条分录。</p>
 *
 * <p>{@code amount} 有符号：正数入账，负数出账。{@code GENESIS} 只允许正数；
 * {@code WITHDRAWAL_DEBIT} 为负数。</p>
 */
@Entity
@Table(name = "custody_ledger_entries")
public class CustodyLedgerEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "entry_key", nullable = false, unique = true, length = 128)
    private String entryKey;

    @Column(name = "tier", nullable = false, length = 16)
    private String tier;

    @Column(name = "asset", nullable = false, length = 16)
    private String asset;

    @Column(name = "amount", nullable = false, precision = 36, scale = 18)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, length = 32)
    private CustodyLedgerEntryType entryType;

    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false, length = 32)
    private CustodyLedgerSource source;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private CustodyLedgerStatus status;

    @Column(name = "chain_tx_hash", length = 128)
    private String chainTxHash;

    @Column(name = "evidence_ref", length = 256)
    private String evidenceRef;

    @Column(name = "reason", length = 512)
    private String reason;

    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    @Column(name = "approved_by", nullable = false, length = 64)
    private String approvedBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "posted_at")
    private LocalDateTime postedAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (status == CustodyLedgerStatus.POSTED && postedAt == null) {
            postedAt = createdAt;
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getEntryKey() { return entryKey; }
    public void setEntryKey(String entryKey) { this.entryKey = entryKey; }

    public String getTier() { return tier; }
    public void setTier(String tier) { this.tier = tier; }

    public String getAsset() { return asset; }
    public void setAsset(String asset) { this.asset = asset; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public CustodyLedgerEntryType getEntryType() { return entryType; }
    public void setEntryType(CustodyLedgerEntryType entryType) { this.entryType = entryType; }

    public CustodyLedgerSource getSource() { return source; }
    public void setSource(CustodyLedgerSource source) { this.source = source; }

    public CustodyLedgerStatus getStatus() { return status; }
    public void setStatus(CustodyLedgerStatus status) { this.status = status; }

    public String getChainTxHash() { return chainTxHash; }
    public void setChainTxHash(String chainTxHash) { this.chainTxHash = chainTxHash; }

    public String getEvidenceRef() { return evidenceRef; }
    public void setEvidenceRef(String evidenceRef) { this.evidenceRef = evidenceRef; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }

    public String getApprovedBy() { return approvedBy; }
    public void setApprovedBy(String approvedBy) { this.approvedBy = approvedBy; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getPostedAt() { return postedAt; }
    public void setPostedAt(LocalDateTime postedAt) { this.postedAt = postedAt; }
}