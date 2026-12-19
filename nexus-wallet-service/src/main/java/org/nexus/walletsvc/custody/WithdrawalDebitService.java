package org.nexus.walletsvc.custody;

import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.sdk.wallet.TxUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.audit.WalletAuditService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * 提现出款 HOT 扣账（payout 腿，docs/money-outlet-boundary.md §3.1）。
 *
 * <p>提现执行成功后必须把托管账本 {@code HOT} 减去出款金额；此前没有任何扣减入口，
 * 导致 {@code custody_balances.HOT} 只增不减、与链上热钱包余额持续背离。</p>
 *
 * <p>幂等：以提现 {@code requestId} 为唯一键写入 {@code custody_withdrawal_debits}。
 * 同一请求重复调用（重试/并发/恢复）最多扣减一次；金额或币种与既有意图不一致时
 * fail-closed 抛错，绝不复用幂等键扣另一笔钱。</p>
 *
 * <p>余额不足：保持 {@code PENDING} 意图并告警，由 {@link #retryPendingDebits()}
 * 在补足后重试；绝不把 HOT 扣成负数。</p>
 *
 * <p><b>提交边界（2026-12-06）</b>：提现执行链不再使用分布式事务，本类的
 * REQUIRES_NEW 就是独立本地提交——扣账一旦提交，后续任何异常都不会撤销它；
 * 阶段3 的 EXECUTED/UNVERIFIED 同理。崩溃窗口由
 * {@link org.nexus.walletsvc.approval.WithdrawalExecutionRecoveryService} 的
 * stale EXECUTING 恢复按执行 marker 分流（无 marker 可重试，有 marker 转 UNVERIFIED）。</p>
 */
@Service
public class WithdrawalDebitService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalDebitService.class);

    private static final String TIER_HOT = "HOT";

    /** 当前托管账本只支持 NEX；非 NEX 提现必须在上链前 fail-closed。 */
    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    /**
     * 对账扫描是否自动补扣缺失的 debit 行。
     *
     * <p>默认 false：升级前历史提现的 HOT 扣账需人工对账/回填后才能开启，
     * 否则会把历史执行全部补扣到当前余额。开启前必须先完成历史核对。</p>
     */
    @Value("${nexus.custody.debit-reconcile-enabled:false}")
    private boolean reconcileEnabled = false;

    private final CustodyWithdrawalDebitRepository debitRepository;
    private final CustodyBalanceRepository balanceRepository;
    private final WithdrawalRequestRepository withdrawalRequestRepository;
    private final CustodyLedgerService custodyLedgerService;

    /** 审计（旁路）：仅在扣账事务返回后调用，失败不影响资金路径。 */
    private WalletAuditService walletAuditService;

    @Autowired(required = false)
    public void setWalletAuditService(WalletAuditService walletAuditService) {
        this.walletAuditService = walletAuditService;
    }

    /** 自身代理：定时重试/对账需要让 recordAndDebit 的 @Transactional 生效。 */
    @Autowired
    @Lazy
    private WithdrawalDebitService self;

    public WithdrawalDebitService(CustodyWithdrawalDebitRepository debitRepository,
                                  CustodyBalanceRepository balanceRepository,
                                  WithdrawalRequestRepository withdrawalRequestRepository,
                                  CustodyLedgerService custodyLedgerService) {
        this.debitRepository = debitRepository;
        this.balanceRepository = balanceRepository;
        this.withdrawalRequestRepository = withdrawalRequestRepository;
        this.custodyLedgerService = custodyLedgerService;
    }

    public boolean isSupportedCurrency(String currency) {
        return currency != null
                && custodyAsset != null
                && custodyAsset.equalsIgnoreCase(currency.trim());
    }

    public BigDecimal getHotBalance() {
        return balanceRepository.findByTier(TIER_HOT)
                .map(CustodyBalanceEntity::getBalance)
                .orElse(BigDecimal.ZERO);
    }

    public boolean hasSufficientHot(BigDecimal amount) {
        return amount != null && getHotBalance().compareTo(amount) >= 0;
    }

    /**
     * 登记并尝试执行一次提现 HOT 扣账（幂等）。
     *
     * <p>必须由调用方在提现状态事务<b>提交之后</b>调用（REQUIRES_NEW 独立事务）。
     * 扣账失败只影响本事务，绝不回滚已上链的 EXECUTED/EXECUTED_UNVERIFIED 状态；
     * 余额充足时扣账与意图一起提交，余额不足时意图留 PENDING 由重试任务补做。</p>
     *
     * @return {@link CustodyWithdrawalDebitEntity#STATUS_DEBITED} 或
     *         {@link CustodyWithdrawalDebitEntity#STATUS_PENDING}
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public String recordAndDebit(String requestId, BigDecimal amount, String currency) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        NexAmounts.requireAtMost8Decimals(amount, "withdrawal amount");
        BigDecimal chainFee = TxUtils.transferFeeNex();
        if (!isSupportedCurrency(currency)) {
            throw new IllegalStateException(
                    "unsupported custody asset: " + currency + " (only " + custodyAsset + ")");
        }

        // 先锁 HOT 余额行：同一时刻只有一个扣账/重试在推进，既避免同 requestId 并发
        // 插入 debit 意图的唯一键冲突，也保证余额不会被扣成负数。随后对扣账意图做
        // 当前读；分录写入仍由 CustodyLedgerService 在同一事务内完成。
        balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));

        CustodyWithdrawalDebitEntity debit = debitRepository.findByRequestIdForUpdate(requestId)
                .orElse(null);
        String chainTxHash = withdrawalRequestRepository.findByRequestId(requestId)
                .map(WithdrawalRequestEntity::getChainTxHash)
                .orElse(null);
        if (debit != null) {
            boolean sameAmount = debit.getAmount() != null
                    && debit.getAmount().compareTo(amount) == 0;
            boolean sameCurrency = debit.getCurrency() != null
                    && debit.getCurrency().equalsIgnoreCase(currency.trim());
            if (!sameAmount || !sameCurrency) {
                throw new IllegalStateException(
                        "withdrawal debit intent mismatch for " + requestId
                                + ": existing=" + debit.getAmount() + " " + debit.getCurrency()
                                + ", requested=" + amount + " " + currency);
            }
            if (CustodyWithdrawalDebitEntity.STATUS_DEBITED.equals(debit.getStatus())) {
                boolean principalPosted = custodyLedgerService.hasPostedEntry(
                        "WITHDRAWAL:" + requestId);
                if (debit.isLedgerEntryRequired() && !principalPosted) {
                    // 本金分录缺失时绝不隐式补记：否则 recordWithdrawalDebit 会把本金+fee
                    // 当作一笔新提现再扣一次。只告警，交人工核对。
                    log.error("CRITICAL: debit row is DEBITED but required principal ledger entry is"
                            + " missing; refusing implicit re-post, manual reconciliation required:"
                            + " requestId={}", requestId);
                    return CustodyWithdrawalDebitEntity.STATUS_DEBITED;
                }
                if (debit.isLedgerEntryRequired() && principalPosted && chainFee.signum() > 0
                        && !custodyLedgerService.hasPostedEntry(
                                "WITHDRAWAL_FEE:" + requestId)) {
                    // 旧版本扣账只记本金；链上手续费实际已发生，补记费用分录。
                    CustodyLedgerService.WithdrawalDebitResult backfill =
                            custodyLedgerService.recordWithdrawalDebit(
                                    requestId, amount, chainFee, currency, chainTxHash);
                    if (CustodyLedgerService.WithdrawalDebitResult.INSUFFICIENT_BALANCE
                            .equals(backfill)) {
                        log.error("CRITICAL: withdrawal chain fee backfill insufficient HOT;"
                                + " fee remains unposted until the periodic backfill succeeds:"
                                + " requestId={}, fee={}", requestId, chainFee);
                    }
                }
                return CustodyWithdrawalDebitEntity.STATUS_DEBITED;
            }
            if (!CustodyWithdrawalDebitEntity.STATUS_PENDING.equals(debit.getStatus())) {
                throw new IllegalStateException(
                        "unknown withdrawal debit status: " + debit.getStatus()
                                + " for " + requestId);
            }
            // 旧 PENDING 行在 V11 前创建时 required=false；本次补扣会产生真实分录，置 true。
            debit.setLedgerEntryRequired(true);
        } else {
            debit = new CustodyWithdrawalDebitEntity();
            debit.setRequestId(requestId);
            debit.setAmount(amount);
            debit.setCurrency(currency.trim().toUpperCase(java.util.Locale.ROOT));
            debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING);
            debit.setLedgerEntryRequired(true);
            debitRepository.save(debit);
        }

        CustodyLedgerService.WithdrawalDebitResult ledgerResult =
                custodyLedgerService.recordWithdrawalDebit(
                        requestId, amount, chainFee, currency, chainTxHash);
        if (CustodyLedgerService.WithdrawalDebitResult.INSUFFICIENT_BALANCE.equals(ledgerResult)) {
            log.error("CRITICAL: withdrawal executed but HOT balance insufficient (payout + fee);"
                            + " debit left PENDING: requestId={}, need={}, have={}",
                    requestId, amount.add(chainFee), getHotBalance());
            return CustodyWithdrawalDebitEntity.STATUS_PENDING;
        }

        debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        debitRepository.save(debit);
        log.info("Withdrawal HOT debit applied via ledger: requestId={}, amount={}, fee={},"
                        + " currency={}, hotAfter={}",
                requestId, amount, chainFee, currency, getHotBalance());
        return CustodyWithdrawalDebitEntity.STATUS_DEBITED;
    }

    /**
     * 重试 PENDING 扣账（余额补足后）。
     *
     * <p>多副本同时执行也安全：{@link #recordAndDebit} 先锁 HOT 行、再做扣账意图当前读，
     * 第二个副本会看到 DEBITED 并直接返回。</p>
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.debit-retry-interval-ms:60000}",
            initialDelayString = "${nexus.custody.debit-retry-initial-delay-ms:30000}")
    public void retryPendingDebits() {
        List<CustodyWithdrawalDebitEntity> pending = debitRepository
                .findTop100ByStatusOrderByCreatedAtAsc(CustodyWithdrawalDebitEntity.STATUS_PENDING);
        if (pending.isEmpty()) {
            return;
        }
        if (self == null) {
            // 自调用会绕过 @Transactional（余额与 intent 两次独立提交 ⇒ 可能重复扣减）。
            // 资金路径不做静默降级：代理缺失时拒绝重试并告警。
            log.error("Withdrawal debit retry skipped: self proxy unavailable; refusing to run without transaction");
            return;
        }
        for (CustodyWithdrawalDebitEntity debit : pending) {
            try {
                String result = self.recordAndDebit(
                        debit.getRequestId(), debit.getAmount(), debit.getCurrency());
                if (CustodyWithdrawalDebitEntity.STATUS_DEBITED.equals(result)) {
                    auditDebit("WITHDRAWAL_HOT_DEBITED", debit.getRequestId(),
                            debit.getAmount(), debit.getCurrency(), "retry applied");
                }
            } catch (RuntimeException e) {
                if (debit.getAmount() != null
                        && debit.getAmount().stripTrailingZeros().scale() > 8) {
                    log.error("CRITICAL: historical debit amount has more than 8 decimal places;"
                                    + " automatic retry cannot proceed, manual reconciliation required:"
                                    + " requestId={}, amount={}",
                            debit.getRequestId(), debit.getAmount().toString());
                }
                log.error("Withdrawal debit retry failed: requestId={}, error={}",
                        debit.getRequestId(), e.getMessage(), e);
            }
        }
    }

    /**
     * 对账扫描：发现「已 EXECUTED/EXECUTED_UNVERIFIED 但没有 debit 行」的提现。
     *
     * <p>默认只告警不自动补扣——升级前的历史提现必须先人工对账，不能直接
     * 用当前 HOT 余额回补。确认历史已核对后，显式开启
     * {@code nexus.custody.debit-reconcile-enabled=true} 才会自动补登记。</p>
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.debit-reconcile-interval-ms:300000}",
            initialDelayString = "${nexus.custody.debit-reconcile-initial-delay-ms:60000}")
    public void detectMissingDebits() {
        List<WithdrawalRequestEntity> missing = withdrawalRequestRepository.findExecutedWithoutDebit(
                List.of(WithdrawalRequest.WithdrawalStatus.EXECUTED,
                        WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED),
                PageRequest.of(0, 100));
        if (missing.isEmpty()) {
            return;
        }
        if (!reconcileEnabled) {
            log.error("CRITICAL: {} executed withdrawal(s) have no HOT debit row; "
                            + "historical rows require manual reconciliation before enabling auto-reconcile. "
                            + "firstRequestId={}",
                    missing.size(), missing.get(0).getRequestId());
            return;
        }
        if (self == null) {
            log.error("Withdrawal debit reconciliation skipped: self proxy unavailable");
            return;
        }
        for (WithdrawalRequestEntity request : missing) {
            try {
                String result = self.recordAndDebit(
                        request.getRequestId(), request.getAmount(), request.getCurrency());
                if (CustodyWithdrawalDebitEntity.STATUS_DEBITED.equals(result)) {
                    auditDebit("WITHDRAWAL_HOT_DEBITED", request.getRequestId(),
                            request.getAmount(), request.getCurrency(), "reconcile applied");
                }
            } catch (RuntimeException e) {
                log.error("Withdrawal debit reconciliation failed: requestId={}, error={}",
                        request.getRequestId(), e.getMessage(), e);
            }
        }
    }

    /**
     * 对账扫描：新代码创建的 DEBITED intent 必须有对应 POSTED ledger 分录。
     * V11 前遗留 DEBITED 行 required=false（已含在 GENESIS 期初），不在此告警。
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.ledger-consistency-interval-ms:300000}",
            initialDelayString = "${nexus.custody.ledger-consistency-initial-delay-ms:90000}")
    public void detectDebitedWithoutLedger() {
        List<CustodyWithdrawalDebitEntity> missing = debitRepository.findDebitedWithoutLedger(
                CustodyWithdrawalDebitEntity.STATUS_DEBITED, PageRequest.of(0, 100));
        if (!missing.isEmpty()) {
            log.error("CRITICAL: {} DEBITED withdrawal intent(s) have no POSTED ledger entry;"
                            + " manual reconciliation required. firstRequestId={}",
                    missing.size(), missing.get(0).getRequestId());
        }
    }

    /**
     * 补记历史 DEBITED 行的链上手续费（P0 上线前只记了本金）。
     *
     * <p>只扫描「本金分录存在、fee 分录缺失」的行；本金缺失的行不会命中，
     * 避免把整笔本金再扣一次。HOT 不足时 fee 保持未记，下一轮继续尝试并持续告警。</p>
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.fee-backfill-interval-ms:300000}",
            initialDelayString = "${nexus.custody.fee-backfill-initial-delay-ms:120000}")
    public void backfillMissingFees() {
        List<CustodyWithdrawalDebitEntity> missing = debitRepository
                .findDebitedWithLedgerButMissingFee(
                        CustodyWithdrawalDebitEntity.STATUS_DEBITED, PageRequest.of(0, 100));
        if (missing.isEmpty()) {
            return;
        }
        if (self == null) {
            log.error("Withdrawal fee backfill skipped: self proxy unavailable");
            return;
        }
        for (CustodyWithdrawalDebitEntity debit : missing) {
            try {
                String result = self.recordAndDebit(
                        debit.getRequestId(), debit.getAmount(), debit.getCurrency());
                if (CustodyWithdrawalDebitEntity.STATUS_DEBITED.equals(result)
                        && !custodyLedgerService.hasPostedEntry(
                                "WITHDRAWAL_FEE:" + debit.getRequestId())) {
                    log.error("CRITICAL: withdrawal fee backfill still pending (insufficient HOT?):"
                            + " requestId={}", debit.getRequestId());
                }
            } catch (RuntimeException e) {
                log.error("Withdrawal fee backfill failed: requestId={}, error={}",
                        debit.getRequestId(), e.getMessage(), e);
            }
        }
    }

    private void auditDebit(String action, String requestId, BigDecimal amount,
                            String currency, String detail) {
        if (walletAuditService == null) {
            return;
        }
        try {
            walletAuditService.record(action, requestId, null, amount, currency, detail);
        } catch (RuntimeException ignored) {
            // 旁路：审计失败不影响扣账结果
        }
    }
}
