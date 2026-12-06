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
 * 绝不自动修复余额（修复必须走人工核对 + ADJUSTMENT 提案）。</p>
 *
 * <p><b>为什么每个 tier 用独立事务</b>：MySQL 8 默认 REPEATABLE READ，普通
 * {@code SUM} 是该事务的第一个一致性读、会建立快照；若同一事务先锁 HOT、SUM HOT，
 * 再锁 COLD/WARM，后者的 {@code SELECT ... FOR UPDATE} 是当前读，会看到快照之后
 * 提交的新余额，而它的 SUM 仍用旧快照 ⇒ 假漂移。每个 tier 独立事务内「先锁行、
 * 再读 SUM」，快照一定建立在锁之后；不变量本身就是 per-tier，无需跨 tier 一致，
 * 且 HOT 行锁窗口缩到两条查询，单个 tier 故障也不会掩盖其他 tier 的结果。</p>
 *
 * <p>Phase 1 只启用单资产（默认 NEX）；余额行的 asset 不是配置资产时报告漂移
 * （数据异常），留给 Phase 2 的多资产投影重建。</p>
 */
@Component
public class CustodyLedgerIntegrityMonitor {

    private static final Logger log = LoggerFactory.getLogger(CustodyLedgerIntegrityMonitor.class);

    private static final List<String> TIERS =
            List.of(CustodyLedgerService.TIER_HOT, CustodyLedgerService.TIER_COLD,
                    CustodyLedgerService.TIER_WARM);

    /** 扫描间隔硬下限：防止配置成 0/极小值后背靠背拿 HOT 行锁。 */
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

    private final CustodyBalanceRepository balanceRepository;
    private final CustodyLedgerEntryRepository entryRepository;
    private final PlatformTransactionManager transactionManager;
    private final Environment environment;

    private MeterRegistry meterRegistry;

    /** 上次实际扫描时刻（毫秒），用于强制最小间隔。 */
    private volatile long lastCheckAt;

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
        if (custodyAsset == null || custodyAsset.isBlank()) {
            throw new IllegalStateException("nexus.custody.asset is required for ledger integrity check");
        }
        String normalized = custodyAsset.trim().toUpperCase(Locale.ROOT);
        if (!normalized.equals(custodyAsset)) {
            log.warn("nexus.custody.asset had whitespace/case noise; normalized '{}' -> '{}'",
                    custodyAsset, normalized);
            custodyAsset = normalized;
        }
        if (!enabled) {
            boolean onlyDevLike = true;
            boolean hasProfile = false;
            for (String profile : environment.getActiveProfiles()) {
                hasProfile = true;
                String p = profile.trim().toLowerCase(Locale.ROOT);
                if (!"test".equals(p) && !"dev".equals(p) && !"local".equals(p)) {
                    onlyDevLike = false;
                }
            }
            if (!hasProfile || !onlyDevLike) {
                throw new IllegalStateException(
                        "custody ledger integrity check must stay enabled outside dev/test/local:"
                                + " it is the only automatic detector for the balance = POSTED invariant");
            }
            log.warn("custody ledger integrity check DISABLED (dev/test/local profile only)");
        }
        if (intervalMs < MIN_INTERVAL_MS) {
            log.warn("nexus.custody.integrity-check-interval-ms={} is below the {}ms floor;"
                            + " runtime will enforce the floor", intervalMs, MIN_INTERVAL_MS);
        }
    }

    @Scheduled(
            fixedDelayString = "${nexus.custody.integrity-check-interval-ms:300000}",
            initialDelayString = "${nexus.custody.integrity-check-initial-delay-ms:120000}")
    public void scheduledCheck() {
        if (!ledgerMode || !enabled) {
            return;
        }
        long now = System.currentTimeMillis();
        if (lastCheckAt > 0 && now - lastCheckAt < MIN_INTERVAL_MS) {
            return;
        }
        lastCheckAt = now;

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
                log.error("CRITICAL: custody ledger integrity mismatch: tier={}, asset={},"
                                + " projectedBalance={}, postedLedgerSum={}, delta={}",
                        mismatch.tier(), mismatch.asset(), mismatch.projectedBalance(),
                        mismatch.ledgerSum(), mismatch.delta());
                if (meterRegistry != null) {
                    meterRegistry.counter("wallet.custody.ledger.integrity.mismatch",
                            "tier", mismatch.tier(), "asset", mismatch.asset()).increment();
                }
            } catch (RuntimeException e) {
                // 单条报告失败不阻断其余 tier 的告警。
                log.error("custody ledger integrity reporting failed for tier={}: {}",
                        mismatch.tier(), e.getMessage(), e);
            }
        }
    }

    /**
     * 返回当前所有漂移的 {@code (tier, asset)}（空列表 = 闭合）。
     *
     * <p>公开以便测试/运维直接触发；不依赖 {@code @Scheduled} 的延迟。
     * <b>不检查</b> {@code ledgerMode}/{@code enabled}（诊断入口）：在 legacy 直写
     * 部署上调用会得到大量「余额 vs 0 分录」的假漂移，结果无意义。</p>
     *
     * <p>每 tier 一个独立事务：锁行 → 读余额 → 读 SUM → 提交，单个 tier 故障
     * 不会回滚/掩盖其他 tier 的结果。</p>
     */
    public List<Mismatch> findMismatches() {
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
                        ? new Mismatch(tier, custodyAsset, zero, ledgerSum) : null;
            }
            CustodyBalanceEntity balance = row.get();
            String rowAsset = balance.getAsset();
            BigDecimal projected = balance.getBalance() == null ? zero : balance.getBalance();
            if (rowAsset != null && !rowAsset.isBlank()
                    && !rowAsset.trim().equalsIgnoreCase(custodyAsset)) {
                // Phase 1 单资产投影：行资产不是配置资产 ⇒ 数据异常，必须可见。
                return new Mismatch(tier, rowAsset, projected, ledgerSum);
            }
            return projected.compareTo(ledgerSum) == 0
                    ? null : new Mismatch(tier, custodyAsset, projected, ledgerSum);
        });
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

    /** 一条漂移：投影余额 vs 已过账分录之和。 */
    public record Mismatch(String tier, String asset,
                           BigDecimal projectedBalance, BigDecimal ledgerSum) {
        public BigDecimal delta() {
            return projectedBalance.subtract(ledgerSum);
        }
    }
}
