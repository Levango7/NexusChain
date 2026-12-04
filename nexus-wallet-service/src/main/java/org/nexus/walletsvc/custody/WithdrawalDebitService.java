package org.nexus.walletsvc.custody;

import org.nexus.walletsvc.audit.WalletAuditService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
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
 * 在补足后重试；绝不把 HOT 扣成负数，也不因扣账失败回滚已上链的执行结果。</p>
 */
@Service
public class WithdrawalDebitService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalDebitService.class);

    private static final String TIER_HOT = "HOT";

    /** 当前托管账本只支持 NEX；非 NEX 提现必须在上链前 fail-closed。 */
    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    private final CustodyWithdrawalDebitRepository debitRepository;
    private final CustodyBalanceRepository balanceRepository;

    /** 审计为旁路注入：单测可缺省；Spring 环境中存在。 */
    private WalletAuditService walletAuditService;

    /** 自身代理：定时重试需要让 recordAndDebit 的 @Transactional 生效。 */
    @Autowired
    @Lazy
    private WithdrawalDebitService self;

    public WithdrawalDebitService(CustodyWithdrawalDebitRepository debitRepository,
                                  CustodyBalanceRepository balanceRepository) {
        this.debitRepository = debitRepository;
        this.balanceRepository = balanceRepository;
    }

    @Autowired(required = false)
    public void setWalletAuditService(WalletAuditService walletAuditService) {
        this.walletAuditService = walletAuditService;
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
     * <p>必须在提现 {@code EXECUTED / EXECUTED_UNVERIFIED} 落库的同一事务内调用：
     * 余额充足时状态与扣账一起提交；余额不足时意图仍随状态提交为 PENDING，
     * 由重试任务补做。</p>
     *
     * @return {@link CustodyWithdrawalDebitEntity#STATUS_DEBITED} 或
     *         {@link CustodyWithdrawalDebitEntity#STATUS_PENDING}
     */
    @Transactional
    public String recordAndDebit(String requestId, BigDecimal amount, String currency) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (!isSupportedCurrency(currency)) {
            throw new IllegalStateException(
                    "unsupported custody asset: " + currency + " (only " + custodyAsset + ")");
        }

        // 先锁 HOT 余额行：同一时刻只有一个扣账/重试在推进，余额不会被扣成负数。
        // 再对扣账意图做当前读：REPEATABLE_READ 下普通 findById 可能看不到并发事务
        // 刚提交的意图，会在同一 requestId 上重复插入/重复扣账。
        CustodyBalanceEntity hot = balanceRepository.findByTierForUpdate(TIER_HOT)
                .orElseThrow(() -> new IllegalStateException("HOT balance row not initialized"));

        CustodyWithdrawalDebitEntity debit = debitRepository.findByRequestIdForUpdate(requestId)
                .orElse(null);
        boolean newIntent = false;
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
                return CustodyWithdrawalDebitEntity.STATUS_DEBITED;
            }
            if (!CustodyWithdrawalDebitEntity.STATUS_PENDING.equals(debit.getStatus())) {
                throw new IllegalStateException(
                        "unknown withdrawal debit status: " + debit.getStatus()
                                + " for " + requestId);
            }
        } else {
            debit = new CustodyWithdrawalDebitEntity();
            debit.setRequestId(requestId);
            debit.setAmount(amount);
            debit.setCurrency(currency.trim().toUpperCase(java.util.Locale.ROOT));
            debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING);
            debitRepository.save(debit);
            newIntent = true;
        }

        BigDecimal current = hot.getBalance() == null ? BigDecimal.ZERO : hot.getBalance();
        if (current.compareTo(amount) < 0) {
            log.error("CRITICAL: withdrawal executed but HOT balance insufficient; debit left PENDING: "
                            + "requestId={}, need={}, have={}", requestId, amount, current);
            if (newIntent) {
                // 只在意图首次登记时写审计，避免定时重试每分钟重复写同一事件
                audit("WITHDRAWAL_DEBIT_PENDING", requestId, amount, currency,
                        "insufficient custody hot balance: have=" + current + ", need=" + amount);
            }
            return CustodyWithdrawalDebitEntity.STATUS_PENDING;
        }

        hot.setBalance(current.subtract(amount));
        balanceRepository.save(hot);
        debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        debitRepository.save(debit);
        log.info("Withdrawal HOT debit applied: requestId={}, amount={}, currency={}, hotAfter={}",
                requestId, amount, currency, hot.getBalance());
        audit("WITHDRAWAL_HOT_DEBITED", requestId, amount, currency,
                "hotAfter=" + hot.getBalance());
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
        WithdrawalDebitService target = self != null ? self : this;
        for (CustodyWithdrawalDebitEntity debit : pending) {
            try {
                target.recordAndDebit(debit.getRequestId(), debit.getAmount(), debit.getCurrency());
            } catch (RuntimeException e) {
                log.error("Withdrawal debit retry failed: requestId={}, error={}",
                        debit.getRequestId(), e.getMessage(), e);
            }
        }
    }

    private void audit(String action, String requestId, BigDecimal amount, String currency, String detail) {
        if (walletAuditService == null) {
            return;
        }
        try {
            walletAuditService.record(action, requestId, null, amount, currency, detail);
        } catch (RuntimeException ignored) {
            // 审计自身已是旁路；这里再兜一层，绝不影响扣账
        }
    }
}
