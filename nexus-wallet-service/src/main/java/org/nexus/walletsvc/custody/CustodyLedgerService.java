package org.nexus.walletsvc.custody;

import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity;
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

    /** 手工 HOT→COLD 归集过账结果。 */
    public enum SweepResult {
        /** 两腿分录已 POSTED，余额已更新。 */
        POSTED,
        /** 同一 requestId 的两腿分录已存在且全等。 */
        ALREADY_POSTED,
        /** HOT 余额不足：不写分录、不动余额。 */
        INSUFFICIENT_BALANCE,
        /** 冷钱包 cap 会超限：不写分录、不动余额。 */
        COLD_CAP_EXCEEDED,
        /** 自动归集专用：过账时 HOT 已不高于目标阈值（并发扣减），不再归集。 */
        HOT_TARGET_NOT_EXCEEDED,
        /** 自动归集专用：按当前 HOT 过账会跌破目标阈值或运营 floor，拒绝。 */
        HOT_MARGIN_INSUFFICIENT
    }

    /** 归集冲正结果。 */
    public enum SweepReversalResult {
        REVERSED,
        ALREADY_REVERSED,
        NOT_FOUND
    }

    /** 双人审批 ADJUSTMENT 过账结果。 */
    public enum AdjustmentResult {
        POSTED,
        ALREADY_POSTED,
        /** 审批时账本余额已偏离提案快照，提案作废。 */
        STALE_BALANCE,
        /** 单笔金额超过当前配置上限（提案后限额被下调）。 */
        SINGLE_LIMIT_EXCEEDED,
        /** 当日累计调整额超限。 */
        DAILY_LIMIT_EXCEEDED,
        /** 等待 HOT 锁期间提案已过 TTL。 */
        EXPIRED,
        /** 调整后余额会为负。 */
        NEGATIVE_BALANCE
    }

    /** 人工 cold→hot 调拨过账结果。 */
    public enum ManualRebalanceResult {
        /** COLD 腿与 HOT 腿均已 POSTED，余额已更新（平台总托管不变）。 */
        POSTED,
        /** 同一 requestId 的两腿分录已存在且全等。 */
        ALREADY_POSTED,
        /** 当前 COLD 余额不足以完成本次调出。 */
        INSUFFICIENT_COLD,
        /** 单笔金额超过当前配置上限（确认时重检）。 */
        SINGLE_LIMIT_EXCEEDED,
        /** 当日累计调拨额超限（确认时重检）。 */
        DAILY_LIMIT_EXCEEDED,
        /** 该 chainTxHash 已被其他账本分录使用，拒绝重复入账。 */
        DUPLICATE_TX_HASH,
        /** 等待余额行锁期间提案已过 TTL。 */
        EXPIRED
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
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(amount, "bootstrap amount");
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
     * 兼容旧调用：不记链上手续费。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public WithdrawalDebitResult recordWithdrawalDebit(String requestId, BigDecimal amount,
                                                       String asset, String chainTxHash) {
        return recordWithdrawalDebit(requestId, amount, BigDecimal.ZERO, asset, chainTxHash);
    }

    /**
     * 提现本金 + 平台承担的链上手续费一起扣减（同一事务）。
     *
     * <p>链上实际扣款是 {@code amount + fee}；只扣 amount 会让 HOT 投影每笔都比链上多，
     * 观察器永远对不平。fee 分录 key 为 {@code WITHDRAWAL_FEE:<requestId>}，类型 FEE。</p>
     *
     * <p>余额必须覆盖 {@code amount + fee}；不足返回 INSUFFICIENT_BALANCE，本金与手续费
     * 都不写（由 PENDING 重试补齐）。fee=0 时不写 fee 分录。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public WithdrawalDebitResult recordWithdrawalDebit(String requestId, BigDecimal amount,
                                                       BigDecimal fee, String asset,
                                                       String chainTxHash) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("withdrawal debit amount must be positive");
        }
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(amount, "withdrawal amount");
        BigDecimal normalizedFee = normalizeFee(fee);
        BigDecimal total = amount.add(normalizedFee);
        String normalizedAsset = normalizeAsset(asset);

        CustodyBalanceEntity balance = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        assertAssetMatches(balance, normalizedAsset);

        String entryKey = "WITHDRAWAL:" + requestId;
        String feeKey = withdrawalFeeKey(requestId);
        Optional<CustodyLedgerEntryEntity> existing = entryRepository.findByEntryKeyForUpdate(entryKey);
        Optional<CustodyLedgerEntryEntity> existingFee =
                entryRepository.findByEntryKeyForUpdate(feeKey);
        if (existing.isEmpty() && existingFee.isPresent()) {
            throw new IllegalStateException(
                    "withdrawal fee entry exists without the principal debit for " + requestId);
        }
        if (existing.isPresent()) {
            CustodyLedgerEntryEntity entry = existing.get();
            boolean same = CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                    && CustodyLedgerEntryType.WITHDRAWAL_DEBIT.equals(entry.getEntryType())
                    && normalizedAsset.equals(entry.getAsset())
                    && entry.getAmount() != null
                    && entry.getAmount().compareTo(amount.negate()) == 0;
            if (!same) {
                throw new IllegalStateException("withdrawal ledger entry mismatch for " + requestId
                        + ": existing=" + entry.getAmount() + " " + entry.getEntryType()
                        + " " + entry.getStatus());
            }
            // 旧版本只记本金：若本次带 fee 而 fee 分录缺失，补记（链上手续费已经发生）。
            if (normalizedFee.signum() > 0 && existingFee.isEmpty()) {
                BigDecimal current = balance.getBalance() == null
                        ? BigDecimal.ZERO : balance.getBalance();
                if (current.compareTo(normalizedFee) < 0) {
                    log.error("CRITICAL: withdrawal principal already debited but HOT cannot cover"
                            + " missing chain fee; fee backfill left pending: requestId={}, fee={},"
                            + " have={}", requestId, normalizedFee, current);
                    return WithdrawalDebitResult.INSUFFICIENT_BALANCE;
                }
                entryRepository.save(feeEntry(feeKey, normalizedAsset, normalizedFee,
                        chainTxHash, "withdrawal chain fee (backfilled)"));
                balance.setBalance(current.subtract(normalizedFee));
                balanceRepository.save(balance);
                existingFee = entryRepository.findByEntryKeyForUpdate(feeKey);
            }
            if (existingFee.isPresent()) {
                CustodyLedgerEntryEntity feeEntity = existingFee.get();
                boolean sameFee = CustodyLedgerStatus.POSTED.equals(feeEntity.getStatus())
                        && CustodyLedgerEntryType.FEE.equals(feeEntity.getEntryType())
                        && normalizedAsset.equals(feeEntity.getAsset())
                        && feeEntity.getAmount() != null
                        && feeEntity.getAmount().compareTo(normalizedFee.negate()) == 0;
                if (!sameFee) {
                    throw new IllegalStateException(
                            "withdrawal fee entry mismatch for " + requestId);
                }
                if (chainTxHash != null && !chainTxHash.isBlank()
                        && (feeEntity.getChainTxHash() == null
                        || feeEntity.getChainTxHash().isBlank())) {
                    feeEntity.setChainTxHash(chainTxHash);
                    entryRepository.save(feeEntity);
                }
            } else if (normalizedFee.signum() > 0) {
                throw new IllegalStateException(
                        "withdrawal fee entry missing for " + requestId);
            }
            if (chainTxHash != null && !chainTxHash.isBlank()
                    && (entry.getChainTxHash() == null || entry.getChainTxHash().isBlank())) {
                entry.setChainTxHash(chainTxHash);
                entryRepository.save(entry);
            }
            return WithdrawalDebitResult.ALREADY_POSTED;
        }

        BigDecimal current = balance.getBalance() == null ? BigDecimal.ZERO : balance.getBalance();
        if (current.compareTo(total) < 0) {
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
        if (normalizedFee.signum() > 0) {
            entryRepository.save(feeEntry(feeKey, normalizedAsset, normalizedFee,
                    chainTxHash, "withdrawal chain fee"));
        }

        balance.setAsset(normalizedAsset);
        balance.setBalance(current.subtract(total));
        balanceRepository.save(balance);
        log.info("Custody ledger withdrawal debit posted: requestId={}, asset={}, amount={},"
                        + " fee={}, hotAfter={}",
                requestId, normalizedAsset, amount, normalizedFee, balance.getBalance());
        return WithdrawalDebitResult.POSTED;
    }

    private static String withdrawalFeeKey(String requestId) {
        return "WITHDRAWAL_FEE:" + requestId;
    }

    /** fee=null/0 合法；负数或超过 8 位小数 fail-closed。 */
    private static BigDecimal normalizeFee(BigDecimal fee) {
        if (fee == null || fee.signum() == 0) {
            return BigDecimal.ZERO;
        }
        if (fee.signum() < 0) {
            throw new IllegalArgumentException("fee must not be negative");
        }
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(fee, "fee");
        return fee;
    }

    private CustodyLedgerEntryEntity feeEntry(String entryKey, String asset, BigDecimal fee,
                                              String chainTxHash, String reason) {
        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(TIER_HOT);
        entry.setAsset(asset);
        entry.setAmount(fee.negate());
        entry.setEntryType(CustodyLedgerEntryType.FEE);
        entry.setSource(entryKey.startsWith("SWEEP_FEE:")
                ? CustodyLedgerSource.CUSTODY_SWEEP : CustodyLedgerSource.WITHDRAWAL);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setChainTxHash(chainTxHash);
        entry.setEvidenceRef(entryKey);
        entry.setReason(reason);
        entry.setCreatedBy("wallet-service");
        entry.setApprovedBy(entryKey.startsWith("SWEEP_FEE:")
                ? "custody-sweep" : "withdrawal-execution");
        entry.setPostedAt(LocalDateTime.now());
        return entry;
    }

    /**
     * 双人审批后的 ADJUSTMENT 过账：写一条有符号 ADJUSTMENT 分录并更新投影。
     *
     * <p>先锁 HOT 行作为全局互斥（日累计限额跨 tier 必须串行），再锁目标 tier；
     * 在锁内校验「提案未过 TTL」「当前余额 == 提案快照」「|amount| ≤ 当前单笔上限」
     * 「当日累计 + |amount| ≤ 上限」「调整后余额 ≥ 0」。任何一项不满足都不写分录、
     * 不动余额。</p>
     *
     * <p>参数里带 {@code maxSingleAmount}/{@code expiresAt} 是为了在账本层（而不是只在
     * 提案服务层）强制不变量：限额在提案后被下调、或等待 HOT 锁期间跨过 TTL 时，
     * 过账仍会被拒绝。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AdjustmentResult postAdjustment(String requestId, String tier, String asset,
                                           BigDecimal amount, BigDecimal expectedBalance,
                                           BigDecimal maxSingleAmount,
                                           BigDecimal maxDailyAmount, LocalDateTime dayStart,
                                           LocalDateTime expiresAt,
                                           String reasonCode, String evidenceRef,
                                           String createdBy, String approvedBy) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.signum() == 0) {
            throw new IllegalArgumentException("adjustment amount must be non-zero");
        }
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(amount, "adjustment amount");
        if (expectedBalance == null || maxSingleAmount == null
                || maxDailyAmount == null || dayStart == null) {
            throw new IllegalArgumentException(
                    "expectedBalance/maxSingleAmount/maxDailyAmount/dayStart are required");
        }
        if (maxSingleAmount.signum() <= 0 || maxDailyAmount.signum() <= 0) {
            throw new IllegalArgumentException("adjustment limits must be positive");
        }
        if (reasonCode == null || reasonCode.isBlank()
                || evidenceRef == null || evidenceRef.isBlank()
                || createdBy == null || createdBy.isBlank()
                || approvedBy == null || approvedBy.isBlank()) {
            throw new IllegalArgumentException(
                    "reasonCode/evidenceRef/createdBy/approvedBy are required");
        }
        // 纵深防御：不依赖唯一调用方。正向调整（凭空增加投影余额）只能是 CHAIN_RECON；
        // 提案人不能同时是过账审批人。
        if (amount.signum() > 0 && !CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON
                .name().equals(reasonCode)) {
            throw new IllegalArgumentException(
                    "positive adjustment requires reasonCode=CHAIN_RECON");
        }
        if (createdBy.equals(approvedBy)) {
            throw new IllegalArgumentException("createdBy must differ from approvedBy");
        }
        String normalizedTier = normalizeTier(tier);
        String normalizedAsset = normalizeAsset(asset);

        // 固定锁序：HOT 先锁，作为跨 tier 的日累计限额互斥；目标 tier 再锁。
        CustodyBalanceEntity hot = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        CustodyBalanceEntity target = TIER_HOT.equals(normalizedTier)
                ? hot
                : balanceRepository.findByTierForUpdate(normalizedTier)
                .orElseThrow(() -> new IllegalStateException(
                        "balance row not initialized: " + normalizedTier));
        assertAssetMatches(hot, normalizedAsset);
        assertAssetMatches(target, normalizedAsset);

        String entryKey = "ADJUSTMENT:" + requestId;
        Optional<CustodyLedgerEntryEntity> existing =
                entryRepository.findByEntryKeyForUpdate(entryKey);
        if (existing.isPresent()) {
            CustodyLedgerEntryEntity entry = existing.get();
            boolean same = CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                    && CustodyLedgerEntryType.ADJUSTMENT.equals(entry.getEntryType())
                    && normalizedTier.equals(entry.getTier())
                    && normalizedAsset.equals(entry.getAsset())
                    && entry.getAmount() != null && entry.getAmount().compareTo(amount) == 0;
            if (same) {
                return AdjustmentResult.ALREADY_POSTED;
            }
            throw new IllegalStateException("adjustment ledger entry mismatch for " + requestId);
        }

        // 审批入口在等 HOT 锁前检查过 TTL；这里在锁内再检一次，堵住「检查后等锁
        // 期间跨过 expiresAt」的窗口。
        if (expiresAt != null && !expiresAt.isAfter(LocalDateTime.now())) {
            return AdjustmentResult.EXPIRED;
        }

        BigDecimal current = target.getBalance() == null ? BigDecimal.ZERO : target.getBalance();
        if (current.compareTo(expectedBalance) != 0) {
            return AdjustmentResult.STALE_BALANCE;
        }
        // 单笔上限可能在提案后被下调；过账时按当前配置再检一次，避免在途提案
        // 绕过新限额。
        if (amount.abs().compareTo(maxSingleAmount) > 0) {
            return AdjustmentResult.SINGLE_LIMIT_EXCEEDED;
        }
        BigDecimal daily = entryRepository.sumAbsPostedByTypeAndAssetSince(
                CustodyLedgerEntryType.ADJUSTMENT, normalizedAsset,
                CustodyLedgerStatus.POSTED, dayStart);
        if (daily == null) {
            daily = BigDecimal.ZERO;
        }
        if (daily.add(amount.abs()).compareTo(maxDailyAmount) > 0) {
            return AdjustmentResult.DAILY_LIMIT_EXCEEDED;
        }
        BigDecimal newBalance = current.add(amount);
        if (newBalance.signum() < 0) {
            return AdjustmentResult.NEGATIVE_BALANCE;
        }

        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(normalizedTier);
        entry.setAsset(normalizedAsset);
        entry.setAmount(amount);
        entry.setEntryType(CustodyLedgerEntryType.ADJUSTMENT);
        entry.setSource(CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON.name()
                .equals(reasonCode)
                ? CustodyLedgerSource.CHAIN_RECON : CustodyLedgerSource.ADJUSTMENT_PROPOSAL);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setEvidenceRef(evidenceRef);
        entry.setReason("adjustment:" + reasonCode);
        entry.setCreatedBy(createdBy);
        entry.setApprovedBy(approvedBy);
        entry.setPostedAt(LocalDateTime.now());
        entryRepository.save(entry);

        target.setAsset(normalizedAsset);
        target.setBalance(newBalance);
        balanceRepository.save(target);
        log.info("Custody ledger adjustment posted: requestId={}, tier={}, asset={}, amount={},"
                        + " balanceAfter={}, reason={}",
                requestId, normalizedTier, normalizedAsset, amount, newBalance, reasonCode);
        return AdjustmentResult.POSTED;
    }

    /**
     * 人工 cold→hot 调拨过账（2026-12-29）：同事务写 COLD 负腿与 HOT 正腿两条
     * {@link CustodyLedgerEntryType#REBALANCE} 分录并更新两侧投影，平台总托管不变。
     *
     * <p>本方法只负责账本事实记录：链上冷签名/转账由运维在系统外完成并回填真实
     * {@code chainTxHash} + {@code evidenceRef}；系统不广播、不自动重试、不把哈希
     * 当作已核链上事实。幂等键 {@code REBALANCE:<requestId>:COLD} /
     * {@code REBALANCE:<requestId>:HOT}；两腿全等重试返回
     * {@link ManualRebalanceResult#ALREADY_POSTED}，部分存在则 fail-closed。</p>
     *
     * <p>不变量：金额正数且最多 8 位小数；单笔/日累计限额在锁内按当前配置复检；
     * 日累计只统计 COLD 腿，避免两腿被 sum(abs) 双计；固定锁序 HOT → COLD；
     * COLD 余额不足不写分录、不动余额。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ManualRebalanceResult postManualColdToHotRebalance(
            String requestId, BigDecimal amount, String asset,
            BigDecimal maxSingleAmount, BigDecimal maxDailyAmount, LocalDateTime dayStart,
            LocalDateTime expiresAt, String chainTxHash, String evidenceRef, String reason,
            String createdBy, String approvedBy) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("manual rebalance amount must be positive");
        }
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(amount, "manual rebalance amount");
        if (maxSingleAmount == null || maxDailyAmount == null || dayStart == null
                || expiresAt == null) {
            throw new IllegalArgumentException(
                    "maxSingleAmount/maxDailyAmount/dayStart/expiresAt are required");
        }
        if (maxSingleAmount.signum() <= 0 || maxDailyAmount.signum() <= 0) {
            throw new IllegalArgumentException("manual rebalance limits must be positive");
        }
        requireText(chainTxHash, "chainTxHash");
        requireText(evidenceRef, "evidenceRef");
        requireText(reason, "reason");
        requireText(createdBy, "createdBy");
        requireText(approvedBy, "approvedBy");
        String normalizedTxHash = chainTxHash.trim();
        if (normalizedTxHash.length() > 128) {
            throw new IllegalArgumentException("chainTxHash must be at most 128 chars");
        }
        if (normalizedTxHash.toUpperCase(Locale.ROOT).startsWith("SIMULATED-")) {
            throw new IllegalArgumentException(
                    "manual rebalance requires a real chainTxHash, not a SIMULATED- placeholder");
        }
        // 0x 十六进制哈希大小写等价：统一小写后再查重/落库，防大小写绕过复用检查。
        if (normalizedTxHash.matches("^0[xX][0-9a-fA-F]+$")) {
            normalizedTxHash = "0x" + normalizedTxHash.substring(2).toLowerCase(Locale.ROOT);
        }
        String normalizedEvidence = evidenceRef.trim();
        if (normalizedEvidence.length() > 256) {
            throw new IllegalArgumentException("evidenceRef must be at most 256 chars");
        }
        String normalizedReason = reason.trim();
        if (normalizedReason.length() > 512) {
            throw new IllegalArgumentException("reason must be at most 512 chars");
        }
        String normalizedCreatedBy = createdBy.trim();
        String normalizedApprovedBy = approvedBy.trim();
        if (normalizedCreatedBy.length() > 64 || normalizedApprovedBy.length() > 64) {
            throw new IllegalArgumentException("createdBy/approvedBy must be at most 64 chars");
        }
        if (normalizedCreatedBy.equals(normalizedApprovedBy)) {
            throw new IllegalArgumentException("createdBy must differ from approvedBy");
        }
        String normalizedAsset = normalizeAsset(asset);

        String coldKey = manualRebalanceColdKey(requestId);
        String hotKey = manualRebalanceHotKey(requestId);

        // 固定锁序 HOT → COLD：与提现扣账、归集、ADJUSTMENT 一致，无环。
        CustodyBalanceEntity hot = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        CustodyBalanceEntity cold = balanceRepository.findByTierForUpdate(TIER_COLD)
                .orElseThrow(() -> new IllegalStateException("COLD balance row not initialized"));
        assertAssetMatches(hot, normalizedAsset);
        assertAssetMatches(cold, normalizedAsset);

        Optional<CustodyLedgerEntryEntity> coldEntry =
                entryRepository.findByEntryKeyForUpdate(coldKey);
        Optional<CustodyLedgerEntryEntity> hotEntry =
                entryRepository.findByEntryKeyForUpdate(hotKey);
        if (coldEntry.isPresent() || hotEntry.isPresent()) {
            if (coldEntry.isPresent() && hotEntry.isPresent()
                    && isCompleteManualRebalancePair(coldEntry.get(), hotEntry.get(), amount,
                    normalizedAsset, normalizedTxHash, normalizedEvidence,
                    normalizedCreatedBy, normalizedApprovedBy)) {
                return ManualRebalanceResult.ALREADY_POSTED;
            }
            throw new IllegalStateException(
                    "manual rebalance ledger entries mismatch or partial for " + requestId);
        }
        // 同一笔链上交易只能支撑一笔人工调拨；否则可用同一 txHash 建多条申请，
        // 在没有第二笔链上转账的情况下重复增加 HOT / 减少 COLD。
        if (entryRepository.findFirstByChainTxHash(normalizedTxHash).isPresent()) {
            return ManualRebalanceResult.DUPLICATE_TX_HASH;
        }

        if (!expiresAt.isAfter(LocalDateTime.now())) {
            return ManualRebalanceResult.EXPIRED;
        }
        if (amount.compareTo(maxSingleAmount) > 0) {
            return ManualRebalanceResult.SINGLE_LIMIT_EXCEEDED;
        }
        BigDecimal daily = entryRepository.sumAbsPostedByTypeAndAssetAndTierAndStatusSince(
                CustodyLedgerEntryType.REBALANCE, normalizedAsset, TIER_COLD,
                CustodyLedgerStatus.POSTED, dayStart);
        if (daily == null) {
            daily = BigDecimal.ZERO;
        }
        if (daily.add(amount).compareTo(maxDailyAmount) > 0) {
            return ManualRebalanceResult.DAILY_LIMIT_EXCEEDED;
        }

        BigDecimal currentHot = hot.getBalance() == null ? BigDecimal.ZERO : hot.getBalance();
        BigDecimal currentCold = cold.getBalance() == null ? BigDecimal.ZERO : cold.getBalance();
        if (currentCold.compareTo(amount) < 0) {
            return ManualRebalanceResult.INSUFFICIENT_COLD;
        }

        LocalDateTime now = LocalDateTime.now();
        entryRepository.save(manualRebalanceEntry(coldKey, TIER_COLD, normalizedAsset,
                amount.negate(), normalizedTxHash, normalizedEvidence, normalizedReason,
                normalizedCreatedBy, normalizedApprovedBy, now));
        entryRepository.save(manualRebalanceEntry(hotKey, TIER_HOT, normalizedAsset,
                amount, normalizedTxHash, normalizedEvidence, normalizedReason,
                normalizedCreatedBy, normalizedApprovedBy, now));

        hot.setAsset(normalizedAsset);
        hot.setBalance(currentHot.add(amount));
        balanceRepository.save(hot);
        cold.setAsset(normalizedAsset);
        cold.setBalance(currentCold.subtract(amount));
        balanceRepository.save(cold);
        log.info("Custody ledger manual cold->hot rebalance posted: requestId={}, asset={},"
                        + " amount={}, hotAfter={}, coldAfter={}, txHash={}",
                requestId, normalizedAsset, amount, hot.getBalance(), cold.getBalance(),
                normalizedTxHash);
        return ManualRebalanceResult.POSTED;
    }

    /**
     * 手工 HOT→COLD 归集过账（D Phase 1b）：两腿分录 + 两侧余额，同一事务。
     *
     * <p><b>先记账、再广播</b>：调用方在链上转账前调用本方法，把余额先扣住；
     * 若链上确定失败，调用 {@link #reverseHotToColdSweep} 把两腿分录置 REVERSED
     * 并恢复余额。这样不会出现「广播后才发现 HOT 不足」的不可回滚状态。</p>
     *
     * <p>幂等键：{@code SWEEP_OUT:<requestId>} / {@code SWEEP_IN:<requestId>}；
     * 重复调用全等返回 {@link SweepResult#ALREADY_POSTED}，部分存在 fail-closed。</p>
     *
     * @param coldCap 冷钱包上限；null 表示不校验（由调用方决定）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SweepResult postHotToColdSweep(String requestId, BigDecimal amount, String asset,
                                          BigDecimal coldCap) {
        return postHotToColdSweep(requestId, amount, asset, coldCap, null, null, BigDecimal.ZERO);
    }

    /**
     * 自动归集版本：在 HOT 行锁下额外校验「过账后仍不跌破目标阈值 / 运营 floor」。
     *
     * <p>自动归集在锁外按旧余额计算 amount；若期间发生提现扣账或另一副本归集，
     * 按旧 amount 过账可能把 HOT 压到阈值/floor 以下。这里用行锁下的当前余额复检，
     * 不满足就返回 {@link SweepResult#HOT_TARGET_NOT_EXCEEDED} /
     * {@link SweepResult#HOT_MARGIN_INSUFFICIENT}，不写分录、不动余额。</p>
     *
     * <p>手工归集传 {@code hotTarget=null, hotFloor=null}，语义与 #853 完全一致。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SweepResult postHotToColdSweep(String requestId, BigDecimal amount, String asset,
                                          BigDecimal coldCap, BigDecimal hotTarget,
                                          BigDecimal hotFloor) {
        return postHotToColdSweep(requestId, amount, asset, coldCap, hotTarget, hotFloor,
                BigDecimal.ZERO);
    }

    /**
     * 带链上手续费的归集过账：HOT 额外扣 {@code fee}，COLD 只收 {@code amount}。
     *
     * <p>手续费在广播前预扣，与本金一样属于「先记账、再广播」；确定失败时冲正会把
     * fee 腿一起 REVERSED。fee 分录 key 为 {@code SWEEP_FEE:<requestId>}，类型 FEE。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SweepResult postHotToColdSweep(String requestId, BigDecimal amount, String asset,
                                          BigDecimal coldCap, BigDecimal hotTarget,
                                          BigDecimal hotFloor, BigDecimal fee) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("sweep amount must be positive");
        }
        org.nexus.sdk.wallet.NexAmounts.requireAtMost8Decimals(amount, "sweep amount");
        BigDecimal normalizedFee = normalizeFee(fee);
        BigDecimal totalHotDebit = amount.add(normalizedFee);
        String normalizedAsset = normalizeAsset(asset);

        // 固定锁序 HOT → COLD：与提现扣账（只锁 HOT）/ bootstrap（单 tier）一致，无环。
        CustodyBalanceEntity hot = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        CustodyBalanceEntity cold = balanceRepository.findByTierForUpdate(TIER_COLD)
                .orElseThrow(() -> new IllegalStateException("COLD balance row not initialized"));
        assertAssetMatches(hot, normalizedAsset);
        assertAssetMatches(cold, normalizedAsset);

        String outKey = sweepOutKey(requestId);
        String inKey = sweepInKey(requestId);
        String feeKey = sweepFeeKey(requestId);
        Optional<CustodyLedgerEntryEntity> out = entryRepository.findByEntryKeyForUpdate(outKey);
        Optional<CustodyLedgerEntryEntity> in = entryRepository.findByEntryKeyForUpdate(inKey);
        Optional<CustodyLedgerEntryEntity> feeEntry =
                entryRepository.findByEntryKeyForUpdate(feeKey);
        if (out.isPresent() || in.isPresent() || feeEntry.isPresent()) {
            if (out.isPresent() && in.isPresent()
                    && isCompleteSweepPair(out.get(), in.get(), amount, normalizedAsset,
                    normalizedFee, feeEntry.orElse(null))) {
                return SweepResult.ALREADY_POSTED;
            }
            throw new IllegalStateException(
                    "sweep ledger entries mismatch or partial for " + requestId);
        }

        BigDecimal currentHot = hot.getBalance() == null ? BigDecimal.ZERO : hot.getBalance();
        if (currentHot.compareTo(totalHotDebit) < 0) {
            return SweepResult.INSUFFICIENT_BALANCE;
        }
        BigDecimal currentCold = cold.getBalance() == null ? BigDecimal.ZERO : cold.getBalance();
        if (coldCap != null && currentCold.add(amount).compareTo(coldCap) > 0) {
            return SweepResult.COLD_CAP_EXCEEDED;
        }
        if (hotTarget != null) {
            if (currentHot.compareTo(hotTarget) <= 0) {
                return SweepResult.HOT_TARGET_NOT_EXCEEDED;
            }
            if (currentHot.subtract(totalHotDebit).compareTo(hotTarget) < 0) {
                return SweepResult.HOT_MARGIN_INSUFFICIENT;
            }
        }
        if (hotFloor != null && currentHot.subtract(totalHotDebit).compareTo(hotFloor) < 0) {
            return SweepResult.HOT_MARGIN_INSUFFICIENT;
        }

        LocalDateTime now = LocalDateTime.now();
        entryRepository.save(sweepEntry(outKey, TIER_HOT, normalizedAsset, amount.negate(),
                "hot->cold sweep out", now));
        entryRepository.save(sweepEntry(inKey, TIER_COLD, normalizedAsset, amount,
                "hot->cold sweep in", now));
        if (normalizedFee.signum() > 0) {
            entryRepository.save(feeEntry(feeKey, normalizedAsset, normalizedFee, null,
                    "sweep chain fee"));
        }

        hot.setAsset(normalizedAsset);
        hot.setBalance(currentHot.subtract(totalHotDebit));
        balanceRepository.save(hot);
        cold.setAsset(normalizedAsset);
        cold.setBalance(currentCold.add(amount));
        balanceRepository.save(cold);
        log.info("Custody ledger sweep posted: requestId={}, asset={}, amount={}, fee={},"
                        + " hotAfter={}, coldAfter={}",
                requestId, normalizedAsset, amount, normalizedFee, hot.getBalance(),
                cold.getBalance());
        return SweepResult.POSTED;
    }

    /** 链上成功后回填两腿分录的 tx hash（幂等；已有哈希不覆盖）。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void attachSweepTxHash(String requestId, String chainTxHash) {
        if (requestId == null || requestId.isBlank()
                || chainTxHash == null || chainTxHash.isBlank()) {
            return;
        }
        for (String key : new String[]{sweepOutKey(requestId), sweepInKey(requestId),
                sweepFeeKey(requestId)}) {
            entryRepository.findByEntryKeyForUpdate(key).ifPresent(entry -> {
                if (CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                        && (entry.getChainTxHash() == null || entry.getChainTxHash().isBlank())) {
                    entry.setChainTxHash(chainTxHash);
                    entryRepository.save(entry);
                }
            });
        }
    }

    /** 同一 requestId 的两腿 SWEEP 分录是否都已 POSTED（complete 前的最后校验）。 */
    public boolean hasPostedSweepPair(String requestId) {
        return isPostedSweepEntry(sweepOutKey(requestId))
                && isPostedSweepEntry(sweepInKey(requestId));
    }

    /** 两腿 + 手续费分录都 POSTED（fee=0 时不要求 fee 分录）。 */
    public boolean hasPostedSweepPair(String requestId, BigDecimal fee) {
        if (!hasPostedSweepPair(requestId)) {
            return false;
        }
        if (fee == null || fee.signum() == 0) {
            return true;
        }
        return entryRepository.findByEntryKey(sweepFeeKey(requestId))
                .map(entry -> CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                        && CustodyLedgerEntryType.FEE.equals(entry.getEntryType())
                        && entry.getAmount() != null
                        && entry.getAmount().compareTo(fee.negate()) == 0)
                .orElse(false);
    }

    private boolean isPostedSweepEntry(String entryKey) {
        return entryRepository.findByEntryKey(entryKey)
                .map(entry -> CustodyLedgerStatus.POSTED.equals(entry.getStatus())
                        && CustodyLedgerEntryType.SWEEP.equals(entry.getEntryType()))
                .orElse(false);
    }

    /**
     * 归集确定失败后的冲正：两腿分录置 REVERSED + 恢复 HOT/COLD 余额（同一事务）。
     *
     * <p>只有 POSTED 分录影响余额；置 REVERSED 后不变量仍是
     * {@code 余额 = sum(POSTED)}。重复调用幂等返回 ALREADY_REVERSED。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SweepReversalResult reverseHotToColdSweep(String requestId, String reason) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        CustodyBalanceEntity hot = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));
        CustodyBalanceEntity cold = balanceRepository.findByTierForUpdate(TIER_COLD)
                .orElseThrow(() -> new IllegalStateException("COLD balance row not initialized"));

        Optional<CustodyLedgerEntryEntity> outOpt = entryRepository.findByEntryKeyForUpdate(
                sweepOutKey(requestId));
        Optional<CustodyLedgerEntryEntity> inOpt = entryRepository.findByEntryKeyForUpdate(
                sweepInKey(requestId));
        Optional<CustodyLedgerEntryEntity> feeOpt = entryRepository.findByEntryKeyForUpdate(
                sweepFeeKey(requestId));
        if (outOpt.isEmpty() && inOpt.isEmpty() && feeOpt.isEmpty()) {
            return SweepReversalResult.NOT_FOUND;
        }
        boolean feeReversed = feeOpt.isEmpty()
                || CustodyLedgerStatus.REVERSED.equals(feeOpt.get().getStatus());
        if (outOpt.isPresent() && inOpt.isPresent()
                && CustodyLedgerStatus.REVERSED.equals(outOpt.get().getStatus())
                && CustodyLedgerStatus.REVERSED.equals(inOpt.get().getStatus())
                && feeReversed) {
            return SweepReversalResult.ALREADY_REVERSED;
        }
        if (outOpt.isEmpty() || inOpt.isEmpty()) {
            throw new IllegalStateException(
                    "sweep reversal requires both ledger legs for " + requestId);
        }
        CustodyLedgerEntryEntity out = outOpt.get();
        CustodyLedgerEntryEntity in = inOpt.get();
        BigDecimal amount = out.getAmount() == null ? null : out.getAmount().negate();
        if (amount == null || amount.signum() <= 0
                || !CustodyLedgerStatus.POSTED.equals(out.getStatus())
                || !CustodyLedgerStatus.POSTED.equals(in.getStatus())
                || !CustodyLedgerEntryType.SWEEP.equals(out.getEntryType())
                || !CustodyLedgerEntryType.SWEEP.equals(in.getEntryType())
                || !TIER_HOT.equals(out.getTier())
                || !TIER_COLD.equals(in.getTier())
                || out.getAsset() == null || !out.getAsset().equals(in.getAsset())
                || out.getAmount().signum() >= 0
                || in.getAmount() == null || in.getAmount().signum() <= 0
                || out.getAmount().negate().compareTo(in.getAmount()) != 0) {
            throw new IllegalStateException(
                    "sweep ledger legs are not a reversible pair for " + requestId);
        }
        BigDecimal currentCold = cold.getBalance() == null ? BigDecimal.ZERO : cold.getBalance();
        if (currentCold.compareTo(amount) < 0) {
            throw new IllegalStateException(
                    "cannot reverse sweep: COLD balance " + currentCold + " < " + amount);
        }
        BigDecimal fee = BigDecimal.ZERO;
        if (feeOpt.isPresent()) {
            CustodyLedgerEntryEntity feeEntry = feeOpt.get();
            boolean sameFee = CustodyLedgerStatus.POSTED.equals(feeEntry.getStatus())
                    && CustodyLedgerEntryType.FEE.equals(feeEntry.getEntryType())
                    && TIER_HOT.equals(feeEntry.getTier())
                    && out.getAsset().equals(feeEntry.getAsset())
                    && feeEntry.getAmount() != null && feeEntry.getAmount().signum() < 0;
            if (!sameFee) {
                throw new IllegalStateException(
                        "sweep fee entry is not reversible for " + requestId);
            }
            fee = feeEntry.getAmount().negate();
        }
        String note = "reversed: " + (reason == null || reason.isBlank() ? "sweep failed" : reason);
        if (note.length() > 512) {
            // ledger.reason 列为 VARCHAR(512)；超长会让整个冲正事务回滚。
            note = note.substring(0, 512);
        }
        out.setStatus(CustodyLedgerStatus.REVERSED);
        out.setReason(note);
        entryRepository.save(out);
        in.setStatus(CustodyLedgerStatus.REVERSED);
        in.setReason(note);
        entryRepository.save(in);
        if (feeOpt.isPresent()) {
            CustodyLedgerEntryEntity feeEntry = feeOpt.get();
            feeEntry.setStatus(CustodyLedgerStatus.REVERSED);
            feeEntry.setReason(note);
            entryRepository.save(feeEntry);
        }

        BigDecimal currentHot = hot.getBalance() == null ? BigDecimal.ZERO : hot.getBalance();
        hot.setBalance(currentHot.add(amount).add(fee));
        balanceRepository.save(hot);
        cold.setBalance(currentCold.subtract(amount));
        balanceRepository.save(cold);
        log.warn("Custody ledger sweep reversed: requestId={}, amount={}, fee={}, hotAfter={},"
                        + " coldAfter={}",
                requestId, amount, fee, hot.getBalance(), cold.getBalance());
        return SweepReversalResult.REVERSED;
    }

    private static String manualRebalanceColdKey(String requestId) {
        return "REBALANCE:" + requestId + ":COLD";
    }

    private static String manualRebalanceHotKey(String requestId) {
        return "REBALANCE:" + requestId + ":HOT";
    }

    private boolean isCompleteManualRebalancePair(CustodyLedgerEntryEntity coldEntry,
                                                  CustodyLedgerEntryEntity hotEntry,
                                                  BigDecimal amount, String asset,
                                                  String chainTxHash, String evidenceRef,
                                                  String createdBy, String approvedBy) {
        return CustodyLedgerStatus.POSTED.equals(coldEntry.getStatus())
                && CustodyLedgerStatus.POSTED.equals(hotEntry.getStatus())
                && CustodyLedgerEntryType.REBALANCE.equals(coldEntry.getEntryType())
                && CustodyLedgerEntryType.REBALANCE.equals(hotEntry.getEntryType())
                && CustodyLedgerSource.CUSTODY_REBALANCE.equals(coldEntry.getSource())
                && CustodyLedgerSource.CUSTODY_REBALANCE.equals(hotEntry.getSource())
                && TIER_COLD.equals(coldEntry.getTier())
                && TIER_HOT.equals(hotEntry.getTier())
                && asset.equals(coldEntry.getAsset())
                && asset.equals(hotEntry.getAsset())
                && coldEntry.getAmount() != null && hotEntry.getAmount() != null
                && coldEntry.getAmount().compareTo(amount.negate()) == 0
                && hotEntry.getAmount().compareTo(amount) == 0
                && chainTxHash.equals(coldEntry.getChainTxHash())
                && chainTxHash.equals(hotEntry.getChainTxHash())
                && evidenceRef.equals(coldEntry.getEvidenceRef())
                && evidenceRef.equals(hotEntry.getEvidenceRef())
                && createdBy.equals(coldEntry.getCreatedBy())
                && createdBy.equals(hotEntry.getCreatedBy())
                && approvedBy.equals(coldEntry.getApprovedBy())
                && approvedBy.equals(hotEntry.getApprovedBy());
    }

    private CustodyLedgerEntryEntity manualRebalanceEntry(String entryKey, String tier,
                                                          String asset, BigDecimal signedAmount,
                                                          String chainTxHash, String evidenceRef,
                                                          String reason, String createdBy,
                                                          String approvedBy, LocalDateTime now) {
        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(tier);
        entry.setAsset(asset);
        entry.setAmount(signedAmount);
        entry.setEntryType(CustodyLedgerEntryType.REBALANCE);
        entry.setSource(CustodyLedgerSource.CUSTODY_REBALANCE);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setChainTxHash(chainTxHash);
        entry.setEvidenceRef(evidenceRef);
        entry.setReason(reason);
        entry.setCreatedBy(createdBy);
        entry.setApprovedBy(approvedBy);
        entry.setPostedAt(now);
        return entry;
    }

    private static String sweepOutKey(String requestId) {
        return "SWEEP_OUT:" + requestId;
    }

    private static String sweepInKey(String requestId) {
        return "SWEEP_IN:" + requestId;
    }

    private static String sweepFeeKey(String requestId) {
        return "SWEEP_FEE:" + requestId;
    }

    private boolean isCompleteSweepPair(CustodyLedgerEntryEntity out, CustodyLedgerEntryEntity in,
                                       BigDecimal amount, String asset,
                                       BigDecimal fee, CustodyLedgerEntryEntity feeEntity) {
        boolean pair = CustodyLedgerStatus.POSTED.equals(out.getStatus())
                && CustodyLedgerStatus.POSTED.equals(in.getStatus())
                && CustodyLedgerEntryType.SWEEP.equals(out.getEntryType())
                && CustodyLedgerEntryType.SWEEP.equals(in.getEntryType())
                && TIER_HOT.equals(out.getTier())
                && TIER_COLD.equals(in.getTier())
                && asset.equals(out.getAsset())
                && asset.equals(in.getAsset())
                && out.getAmount() != null && in.getAmount() != null
                && out.getAmount().compareTo(amount.negate()) == 0
                && in.getAmount().compareTo(amount) == 0;
        if (!pair) {
            return false;
        }
        if (fee == null || fee.signum() == 0) {
            return feeEntity == null;
        }
        return feeEntity != null
                && CustodyLedgerStatus.POSTED.equals(feeEntity.getStatus())
                && CustodyLedgerEntryType.FEE.equals(feeEntity.getEntryType())
                && TIER_HOT.equals(feeEntity.getTier())
                && asset.equals(feeEntity.getAsset())
                && feeEntity.getAmount() != null
                && feeEntity.getAmount().compareTo(fee.negate()) == 0;
    }

    private CustodyLedgerEntryEntity sweepEntry(String entryKey, String tier, String asset,
                                                BigDecimal signedAmount, String reason,
                                                LocalDateTime now) {
        CustodyLedgerEntryEntity entry = new CustodyLedgerEntryEntity();
        entry.setEntryKey(entryKey);
        entry.setTier(tier);
        entry.setAsset(asset);
        entry.setAmount(signedAmount);
        entry.setEntryType(CustodyLedgerEntryType.SWEEP);
        entry.setSource(CustodyLedgerSource.CUSTODY_SWEEP);
        entry.setStatus(CustodyLedgerStatus.POSTED);
        entry.setEvidenceRef("sweep:" + entryKey.substring(entryKey.indexOf(':') + 1));
        entry.setReason(reason);
        entry.setCreatedBy("wallet-service");
        entry.setApprovedBy("custody-sweep");
        entry.setPostedAt(now);
        return entry;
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