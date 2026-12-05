package org.nexus.walletsvc.custody;

import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerSource;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;

/**
 * 托管调整分录服务（D Phase 1）：唯一允许更新 custody_balances 的入口。
 *
 * <p>不变量：对每个 {@code (tier, asset)}，余额 = 所有 POSTED 分录之和
 * （GENESIS 本身就是期初 POSTED 分录）。
 * 余额更新与分录写入必须落在同一本地事务；分录 {@code entry_key} 数据库唯一，
 * 重复提交只允许全等幂等返回。</p>
 *
 * <p>Phase 1 只启用 NEX；custody_balances 仍以 tier 为主键（V10 加 asset 列）。
 * 分录层已带 asset，未来启用第二资产时通过新的投影表/重建迁移扩展。</p>
 */
@Service
public class CustodyLedgerService {

    private static final Logger log = LoggerFactory.getLogger(CustodyLedgerService.class);

    public static final String TIER_HOT = "HOT";
    public static final String TIER_COLD = "COLD";
    public static final String TIER_WARM = "WARM";

    public enum WithdrawalDebitResult {
        /** 已写入 POSTED 分录并扣减投影余额。 */
        POSTED,
        /** 该 requestId 的分录已存在，重复调用幂等返回。 */
        ALREADY_POSTED,
        /** 余额不足：不写分录、不扣余额，调用方应保持 PENDING。 */
        INSUFFICIENT_BALANCE
    }

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    private final CustodyBalanceRepository balanceRepository;
    private final CustodyLedgerEntryRepository entryRepository;
    private final CustodyWithdrawalDebitRepository withdrawalDebitRepository;

    public CustodyLedgerService(CustodyBalanceRepository balanceRepository,
                                CustodyLedgerEntryRepository entryRepository,
                                CustodyWithdrawalDebitRepository withdrawalDebitRepository) {
        this.balanceRepository = balanceRepository;
        this.entryRepository = entryRepository;
        this.withdrawalDebitRepository = withdrawalDebitRepository;
    }

    public BigDecimal getBalance(String tier, String asset) {
        String normalizedTier = normalizeTier(tier);
        String normalizedAsset = normalizeAsset(asset);
        CustodyBalanceEntity balance = balanceRepository.findByTier(normalizedTier)
                .orElseThrow(() -> new IllegalStateException("balance row not initialized: " + normalizedTier));
        assertAssetMatches(balance, normalizedAsset);
        return balance.getBalance() == null ? BigDecimal.ZERO : balance.getBalance();
    }

    public BigDecimal sumPosted(String tier, String asset) {
        BigDecimal sum = entryRepository.sumAmountByTierAndAssetAndStatus(
                normalizeTier(tier), normalizeAsset(asset), CustodyLedgerStatus.POSTED);
        return sum == null ? BigDecimal.ZERO : sum;
    }

    public boolean isSupportedAsset(String asset) {
        return asset != null && custodyAsset != null
                && custodyAsset.trim().equalsIgnoreCase(asset.trim());
    }

    /**
     * 首次注资/期初余额：只允许在该 (tier, asset) 余额为 0 且没有任何 POSTED 分录时执行。
     *
     * <p>同一 GENESIS key 重试：金额/资产/类型全等则幂等返回；否则 fail-closed。
     * 必须提供证据引用、创建人和审批人，且创建人 != 审批人（双人控制）。</p>
     */
    @Transactional
    public CustodyLedgerEntryEntity bootstrap(String tier, String asset, BigDecimal amount,
                                              String evidenceRef, String createdBy, String approvedBy) {
        String normalizedTier = normalizeTier(tier);
        String normalizedAsset = normalizeAsset(asset);
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("bootstrap amount must be positive");
        }
        requireText(evidenceRef, "evidenceRef");
        requireText(createdBy, "createdBy");
        requireText(approvedBy, "approvedBy");
        if (createdBy.trim().equalsIgnoreCase(approvedBy.trim())) {
            throw new IllegalArgumentException("bootstrap requires two distinct operators");
        }

        // 先锁余额行，再做分录当前读：同一 (tier, asset) 的 bootstrap 串行化。
        CustodyBalanceEntity balance = balanceRepository.findByTierForUpdate(normalizedTier)
                .orElseThrow(() -> new IllegalStateException(
                        "balance row not initialized: " + normalizedTier
                                + " (V2 seeds HOT/COLD; WARM must be provisioned first)"));
        assertAssetMatches(balance, normalizedAsset);

        // 若已有「已执行但余额不足」的 PENDING 提现扣账，链上 HOT 快照可能已经
        // 包含/不包含这些出款；此时写 GENESIS 后再重试会双计。要求先人工清零。
        if (TIER_HOT.equals(normalizedTier)
                && withdrawalDebitRepository.countByStatus(
                        CustodyWithdrawalDebitEntity.STATUS_PENDING) > 0) {
            throw new IllegalStateException(
                    "bootstrap rejected: HOT has PENDING withdrawal debit intents;"
                            + " reconcile/clear them before taking the chain snapshot");
        }

        String entryKey = "GENESIS:" + normalizedTier + ":" + normalizedAsset;
        Optional<CustodyLedgerEntryEntity> existing = entryRepository.findByEntryKeyForUpdate(entryKey);
        if (existing.isPresent()) {
            CustodyLedgerEntryEntity entry = existing.get();
            if (CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                    && normalizedTier.equals(entry.getTier())
                    && normalizedAsset.equals(entry.getAsset())
                    && entry.getAmount() != null
                    && entry.getAmount().compareTo(amount) == 0
                    && evidenceRef.trim().equals(entry.getEvidenceRef())) {
                return entry;
            }
            throw new IllegalStateException("GENESIS entry mismatch for " + entryKey
                    + ": existing=" + entry.getAmount() + " " + entry.getStatus());
        }

        long posted = entryRepository.countByTierAndAssetAndStatus(
                normalizedTier, normalizedAsset, CustodyLedgerStatus.POSTED);
        if (posted > 0) {
            throw new IllegalStateException(
                    "bootstrap rejected: " + normalizedTier + "/" + normalizedAsset
                            + " already has " + posted + " POSTED ledger entries");
        }
        BigDecimal current = balance.getBalance() == null ? BigDecimal.ZERO : balance.getBalance();
        if (current.signum() != 0) {
            throw new IllegalStateException(
                    "bootstrap rejected: " + normalizedTier + "/" + normalizedAsset
                            + " already has non-zero balance " + current
                            + "; reconcile with ADJUSTMENT entries instead");
        }

        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(normalizedTier);
        entry.setAsset(normalizedAsset);
        entry.setAmount(amount);
        entry.setEntryType(CustodyLedgerEntryType.GENESIS);
        entry.setSource(CustodyLedgerSource.OPS_BOOTSTRAP);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setEvidenceRef(evidenceRef.trim());
        entry.setReason("custody bootstrap");
        entry.setCreatedBy(createdBy.trim());
        entry.setApprovedBy(approvedBy.trim());
        entry.setPostedAt(LocalDateTime.now());
        entryRepository.save(entry);

        balance.setAsset(normalizedAsset);
        balance.setBalance(amount);
        balanceRepository.save(balance);
        log.info("Custody ledger GENESIS posted: tier={}, asset={}, amount={}, evidence={}",
                normalizedTier, normalizedAsset, amount, evidenceRef);
        return entry;
    }

    /**
     * 提现出款扣账：必须由调用方在自身事务内调用（REQUIRES_NEW 的提现扣账事务）。
     *
     * <p>余额不足返回 {@link WithdrawalDebitResult#INSUFFICIENT_BALANCE}，不写分录、
     * 不扣余额；重复 requestId 返回 ALREADY_POSTED。金额/资产不一致 fail-closed。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public WithdrawalDebitResult recordWithdrawalDebit(String requestId, BigDecimal amount, String asset) {
        return recordWithdrawalDebit(requestId, amount, asset, null);
    }

    /**
     * 带链上交易哈希的扣账：哈希在写分录的同一事务内落库，便于对账追溯。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public WithdrawalDebitResult recordWithdrawalDebit(String requestId, BigDecimal amount,
                                                       String asset, String chainTxHash) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("withdrawal debit amount must be positive");
        }
        String normalizedAsset = normalizeAsset(asset);

        CustodyBalanceEntity balance = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        assertAssetMatches(balance, normalizedAsset);

        String entryKey = "WITHDRAWAL:" + requestId;
        Optional<CustodyLedgerEntryEntity> existing = entryRepository.findByEntryKeyForUpdate(entryKey);
        if (existing.isPresent()) {
            CustodyLedgerEntryEntity entry = existing.get();
            boolean same = CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                    && CustodyLedgerEntryType.WITHDRAWAL_DEBIT.equals(entry.getEntryType())
                    && normalizedAsset.equals(entry.getAsset())
                    && entry.getAmount() != null
                    && entry.getAmount().compareTo(amount.negate()) == 0;
            if (same) {
                if (chainTxHash != null && !chainTxHash.isBlank()
                        && (entry.getChainTxHash() == null || entry.getChainTxHash().isBlank())) {
                    entry.setChainTxHash(chainTxHash);
                    entryRepository.save(entry);
                }
                return WithdrawalDebitResult.ALREADY_POSTED;
            }
            throw new IllegalStateException("withdrawal ledger entry mismatch for " + requestId
                    + ": existing=" + entry.getAmount() + " " + entry.getEntryType()
                    + " " + entry.getStatus());
        }

        BigDecimal current = balance.getBalance() == null ? BigDecimal.ZERO : balance.getBalance();
        if (current.compareTo(amount) < 0) {
            return WithdrawalDebitResult.INSUFFICIENT_BALANCE;
        }

        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(TIER_HOT);
        entry.setAsset(normalizedAsset);
        entry.setAmount(amount.negate());
        entry.setEntryType(CustodyLedgerEntryType.WITHDRAWAL_DEBIT);
        entry.setSource(CustodyLedgerSource.WITHDRAWAL);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setChainTxHash(chainTxHash);
        entry.setEvidenceRef("withdrawal:" + requestId);
        entry.setReason("withdrawal payout debit");
        entry.setCreatedBy("wallet-service");
        entry.setApprovedBy("withdrawal-execution");
        entry.setPostedAt(LocalDateTime.now());
        entryRepository.save(entry);

        balance.setAsset(normalizedAsset);
        balance.setBalance(current.subtract(amount));
        balanceRepository.save(balance);
        log.info("Custody ledger withdrawal debit posted: requestId={}, asset={}, amount={}, hotAfter={}",
                requestId, normalizedAsset, amount, balance.getBalance());
        return WithdrawalDebitResult.POSTED;
    }

    /** 某幂等键是否已有 POSTED 分录（用于旧 debit 行一致性告警）。 */
    public boolean hasPostedEntry(String entryKey) {
        return entryKey != null && entryRepository.findByEntryKey(entryKey)
                .map(entry -> CustodyLedgerStatus.POSTED.equals(entry.getStatus()))
                .orElse(false);
    }

    private void assertAssetMatches(CustodyBalanceEntity balance, String asset) {
        String currentAsset = balance.getAsset();
        if (currentAsset != null && !currentAsset.isBlank()
                && !currentAsset.equalsIgnoreCase(asset)) {
            throw new IllegalStateException("balance asset mismatch: row=" + currentAsset
                    + ", requested=" + asset
                    + " (Phase 1 projection supports one asset per tier)");
        }
    }

    private String normalizeTier(String tier) {
        if (tier == null || tier.isBlank()) {
            throw new IllegalArgumentException("tier is required");
        }
        String normalized = tier.trim().toUpperCase(Locale.ROOT);
        if (!TIER_HOT.equals(normalized) && !TIER_COLD.equals(normalized) && !TIER_WARM.equals(normalized)) {
            throw new IllegalArgumentException("unsupported custody tier: " + tier);
        }
        return normalized;
    }

    private String normalizeAsset(String asset) {
        if (asset == null || asset.isBlank()) {
            throw new IllegalArgumentException("asset is required");
        }
        String normalized = asset.trim().toUpperCase(Locale.ROOT);
        if (!isSupportedAsset(normalized)) {
            throw new IllegalStateException("unsupported custody asset: " + asset
                    + " (configured: " + custodyAsset + ")");
        }
        return normalized;
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}