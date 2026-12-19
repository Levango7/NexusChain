package org.nexus.walletsvc.custody;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 托管账本完整性监控（2026-12-06，D Phase 1 不变量生产化）。
 *
 * <p>D Phase 1 的唯一不变量：对每个 {@code (tier, asset)}，
 * {@code custody_balances.balance = sum(POSTED ledger entries)}。
 * 本监控<b>只读</b>，定期校验并在漂移时记 CRITICAL + Micrometer counter；
 * 绝不自动修复。Phase 1 没有 ADJUSTMENT 提案/HTTP 入口：漂移必须人工双人核对后
 * 以受控 SQL 补 {@code ADJUSTMENT} 分录，提案工作流属于 Phase 2。</p>
 *
 * <p><b>为什么每个 tier 用独立事务</b>：MySQL 8 默认 REPEATABLE READ，普通
 * {@code SUM} 是该事务的第一个一致性读、会建立快照；若同一事务先锁 HOT、SUM HOT，
 * 再锁 COLD/WARM，后者的 {@code SELECT ... FOR UPDATE} 是当前读，会看到快照之后
 * 提交的新余额，而它的 SUM 仍用旧快照 ⇒ 假漂移。每个 tier 独立事务内「先锁行、
 * 再读 SUM」，快照一定建立在锁之后；不变量本身就是 per-tier，无需跨 tier 一致，
 * 且 HOT 行锁窗口缩到两条查询，单个 tier 故障也不会掩盖其他 tier 的结果。</p>
 *
 * <p><b>调用契约</b>：{@link #findMismatches()} 必须在无外层事务时调用
 * （{@code scheduledCheck} 满足）；外层事务会让 TransactionTemplate 以 REQUIRED
 * 加入它，per-tier 独立事务与锁后快照保证失效，因此入口显式拒绝活动事务。</p>
 */
@Component
public class CustodyLedgerIntegrityMonitor {

    private static final Logger log = LoggerFactory.getLogger(CustodyLedgerIntegrityMonitor.class);

    private static final List<String> TIERS =
            List.of(CustodyLedgerService.TIER_HOT, CustodyLedgerService.TIER_COLD,
                    CustodyLedgerService.TIER_WARM);

    /** 扫描间隔硬下限：防止配置成 0/极小值后调度线程高频自旋/背靠背拿 HOT 锁。 */
    private static final long MIN_INTERVAL_MS = 60_000L;

    /** 只有账本模式才声称「余额 = 分录之和」；legacy 直写模式下不动余额的测试/部署不应报警。 */
    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    @Value("${nexus.custody.integrity-check-enabled:true}")
    private boolean enabled = true;

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.integrity-check-interval-ms:300000}")
    private long intervalMs = 300_000L;

    /** 单 tier 校验事务超时（秒）；超时回滚并释放行锁，避免慢 SUM 拖住提现扣账。 */
    @Value("${nexus.custody.integrity-check-timeout-seconds:5}")
    private int checkTimeoutSeconds = 5;

    private final CustodyBalanceRepository balanceRepository;
    private final CustodyLedgerEntryRepository entryRepository;
    private final PlatformTransactionManager transactionManager;
    private final Environment environment;

    private MeterRegistry meterRegistry;

    /** 上次实际扫描时刻（单调纳秒），用于强制最小间隔；NTP 回拨不会推迟检查。 */
    private volatile long lastCheckAtNanos;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public CustodyLedgerIntegrityMonitor(CustodyBalanceRepository balanceRepository,
                                         CustodyLedgerEntryRepository entryRepository,
                                         PlatformTransactionManager transactionManager,
                                         Environment environment) {
        this.balanceRepository = balanceRepository;
        this.entryRepository = entryRepository;
        this.transactionManager = transactionManager;
        this.environment = environment;
    }

    @PostConstruct
    void init() {
        if (ledgerMode) {
            if (custodyAsset == null || custodyAsset.isBlank()) {
                throw new IllegalStateException(
                        "nexus.custody.asset is required when ledger-mode=true");
            }
            String normalized = custodyAsset.trim().toUpperCase(Locale.ROOT);
            if (!normalized.equals(custodyAsset)) {
                log.warn("nexus.custody.asset had whitespace/case noise; normalized '{}' -> '{}'",
                        custodyAsset, normalized);
                custodyAsset = normalized;
            }
        }
        boolean devLike = isDevLikeProfile();
        if (!enabled && !devLike) {
            throw new IllegalStateException(
                    "custody ledger integrity check must stay enabled outside dev/test/local:"
                            + " it is the only automatic detector for the balance = POSTED invariant");
        }
        if (!enabled) {
            log.warn("custody ledger integrity check DISABLED (dev/test/local profile only)");
        }
        if (intervalMs < MIN_INTERVAL_MS) {
            String message = "nexus.custody.integrity-check-interval-ms=" + intervalMs
                    + " is below the " + MIN_INTERVAL_MS + "ms floor";
            if (!devLike) {
                throw new IllegalStateException(message + "; refusing to start with a spin-prone"
                        + " scheduler interval outside dev/test/local");
            }
            log.warn("{}; runtime will enforce the floor", message);
        }
    }

    @Scheduled(
            fixedDelayString = "${nexus.custody.integrity-check-interval-ms:300000}",
            initialDelayString = "${nexus.custody.integrity-check-initial-delay-ms:120000}")
    public void scheduledCheck() {
        if (!ledgerMode || !enabled) {
            return;
        }
        long now = System.nanoTime();
        if (lastCheckAtNanos > 0 && now - lastCheckAtNanos < MIN_INTERVAL_MS * 1_000_000L) {
            return;
        }
        lastCheckAtNanos = now;

        List<Mismatch> mismatches;
        try {
            mismatches = findMismatches();
        } catch (RuntimeException e) {
            // 监控是旁路：DB 故障/锁超时只影响本轮告警，不向调度线程抛未处理异常。
            log.error("custody ledger integrity check failed: {}", e.getMessage(), e);
            incrementCounter("wallet.custody.ledger.integrity.check.failure");
            return;
        }
        for (Mismatch mismatch : mismatches) {
            try {
                log.error("CRITICAL: custody ledger integrity {}: tier={}, asset={},"
                                + " projectedBalance={}, postedLedgerSum={}, delta={}",
                        mismatch.reason(), mismatch.tier(), mismatch.asset(),
                        mismatch.projectedBalance(), mismatch.ledgerSum(), mismatch.delta());
                if (meterRegistry != null) {
                    meterRegistry.counter("wallet.custody.ledger.integrity.mismatch",
                            "tier", mismatch.tier(), "asset", mismatch.asset(),
                            "reason", mismatch.reason()).increment();
                }
            } catch (RuntimeException e) {
                // 单条报告失败不阻断其余 tier 的告警。
                log.error("custody ledger integrity reporting failed for tier={}: {}",
                        mismatch.tier(), e.getMessage(), e);
            }
        }
    }

    /**
     * 返回当前所有漂移的 {@code (tier, asset)}。
     *
     * <p><b>空列表的语义</b>：表示没有<b>成功检查</b>出漂移；某个 tier 的检查本身
     * 失败时会计入 {@code wallet.custody.ledger.integrity.check.failure} 并打 ERROR，
     * 不会出现在返回列表里。外部告警不能只看「空列表」就断定闭合。</p>
     *
     * <p>公开以便测试/运维直接触发；不依赖 {@code @Scheduled} 的延迟。
     * <b>不检查</b> {@code ledgerMode}/{@code enabled}（诊断入口）：在 legacy 直写
     * 部署上调用会得到大量「余额 vs 0 分录」的假漂移，结果无意义。</p>
     *
     * <p>必须在无外层事务时调用：每 tier 独立事务是锁后快照保证的前提；外层事务
     * 会让 TransactionTemplate 以 REQUIRED 加入它。检测到活动事务直接 fail-fast。</p>
     *
     * @throws IllegalStateException 当前线程已有活动事务
     */
    public List<Mismatch> findMismatches() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "custody ledger integrity check must run outside any transaction:"
                            + " an outer transaction would make per-tier templates join it and"
                            + " break the lock-then-snapshot guarantee");
        }
        List<Mismatch> mismatches = new ArrayList<>();
        for (String tier : TIERS) {
            try {
                Mismatch mismatch = checkTier(tier);
                if (mismatch != null) {
                    mismatches.add(mismatch);
                }
            } catch (RuntimeException e) {
                log.error("custody ledger integrity check failed for tier={}: {}",
                        tier, e.getMessage(), e);
                incrementCounter("wallet.custody.ledger.integrity.check.failure");
            }
        }
        return mismatches;
    }

    private Mismatch checkTier(String tier) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        // 即使未来有外层事务（入口已拒绝活动事务）也强制独立事务，固化锁后快照语义。
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setTimeout(Math.max(1, checkTimeoutSeconds));
        return template.execute(status -> {
            BigDecimal zero = BigDecimal.ZERO;
            // 先锁行，再做本事务第一个一致性读（SUM）：MySQL REPEATABLE READ 下
            // 快照在锁之后建立，余额与分录和一定来自同一提交点。
            Optional<CustodyBalanceEntity> row = balanceRepository.findByTierForUpdate(tier);
            BigDecimal ledgerSum = entryRepository.sumAmountByTierAndAssetAndStatus(
                    tier, custodyAsset, CustodyLedgerStatus.POSTED);
            if (ledgerSum == null) {
                ledgerSum = zero;
            }
            if (row.isEmpty()) {
                // 投影行缺失但仍有 POSTED 分录：账本漂移，不能当“无法验证 = 干净”。
                return ledgerSum.signum() != 0
                        ? new Mismatch(tier, custodyAsset, zero, ledgerSum, Mismatch.MISSING_ROW)
                        : null;
            }
            CustodyBalanceEntity balance = row.get();
            String rowAsset = balance.getAsset();
            BigDecimal projected = balance.getBalance() == null ? zero : balance.getBalance();
            if (rowAsset != null && !rowAsset.isBlank()
                    && !rowAsset.trim().equalsIgnoreCase(custodyAsset)) {
                // Phase 1 单资产投影：行资产不是配置资产 ⇒ 数据异常，必须可见。
                // delta 按该行自己的资产查询，避免用配置资产的 SUM 产生误导数值。
                String normalizedRowAsset = rowAsset.trim().toUpperCase(Locale.ROOT);
                BigDecimal rowAssetSum = entryRepository.sumAmountByTierAndAssetAndStatus(
                        tier, normalizedRowAsset, CustodyLedgerStatus.POSTED);
                return new Mismatch(tier, normalizedRowAsset, projected,
                        rowAssetSum == null ? zero : rowAssetSum, Mismatch.UNEXPECTED_ASSET);
            }
            return projected.compareTo(ledgerSum) == 0
                    ? null
                    : new Mismatch(tier, custodyAsset, projected, ledgerSum, Mismatch.BALANCE_DRIFT);
        });
    }

    private boolean isDevLikeProfile() {
        String[] profiles = environment.getActiveProfiles();
        if (profiles.length == 0) {
            return false;
        }
        for (String profile : profiles) {
            String p = profile.trim().toLowerCase(Locale.ROOT);
            if (!"test".equals(p) && !"dev".equals(p) && !"local".equals(p)) {
                return false;
            }
        }
        return true;
    }

    private void incrementCounter(String name) {
        if (meterRegistry == null) {
            return;
        }
        try {
            meterRegistry.counter(name).increment();
        } catch (RuntimeException e) {
            log.error("failed to increment metric {}: {}", name, e.getMessage());
        }
    }

    /** 一条异常：投影余额 vs 已过账分录之和 + 原因分类。 */
    public record Mismatch(String tier, String asset,
                           BigDecimal projectedBalance, BigDecimal ledgerSum, String reason) {

        public static final String BALANCE_DRIFT = "BALANCE_DRIFT";
        public static final String MISSING_ROW = "MISSING_ROW";
        public static final String UNEXPECTED_ASSET = "UNEXPECTED_ASSET";

        public BigDecimal delta() {
            return projectedBalance.subtract(ledgerSum);
        }
    }
}
