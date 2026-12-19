package org.nexus.walletsvc.custody.observer;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 链上托管余额观察器 v1（只读，默认关闭）。
 *
 * <p>定期通过 JSON-RPC 读取平台托管地址的原生 NEX 余额，与账本 COLD 投影余额比较，
 * 差异超过阈值时记 CRITICAL 并递增 Micrometer counter。<b>本观察器不写账本、
 * 不创建 ADJUSTMENT 提案、不广播任何交易</b>；差异只能由人工双人核对后走受控流程。</p>
 *
 * <p><b>v1 的边界</b>：只支持 NEX 原生资产、只比较 COLD tier 的单个平台地址、
 * 只信任单一 RPC 来源。COLD 无用户充值，口径比 HOT 简单；HOT 存在在途转出/转入、
 * 未入账充值、未记账转出，必须先实现这些口径才能观察，否则每笔提现都会假告警。
 * 本观察器不是多源共识、不是资金证明，也不能替代人工对账；真实部署前必须用
 * 真实 RPC 与真实 COLD 地址演练，确认地址与账本口径一致，否则差异数字没有业务含义。</p>
 *
 * <p>RPC 目标默认只允许公网目标：localhost/loopback/私网/保留 IP（含启动期 DNS
 * 解析结果）一律拒绝；集群内 RPC 必须显式设 {@code allow-private-network=true}。</p>
 */
@Component
public class CustodyChainObserver {

    private static final Logger log = LoggerFactory.getLogger(CustodyChainObserver.class);

    /** 扫描间隔硬下限：防止误配成 0/极小值后对节点高频轮询。 */
    private static final long MIN_INTERVAL_MS = 10_000L;

    @Value("${nexus.custody.observer.enabled:false}")
    private boolean enabled = false;

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.observer.tier:COLD}")
    private String tier = CustodyLedgerService.TIER_COLD;

    @Value("${nexus.custody.observer.rpc-url:}")
    private String rpcUrl;

    @Value("${nexus.custody.observer.platform-address:}")
    private String platformAddress;

    @Value("${nexus.custody.observer.min-diff:0.00000001}")
    private String minDiffText = "0.00000001";

    @Value("${nexus.custody.observer.interval-ms:60000}")
    private long intervalMs = 60_000L;

    /**
     * 是否允许 RPC 主机解析到私网/保留地址。默认 false（SSRF 防守）；
     * 仅在 RPC 是受信任的集群内服务且无法走公网入口时显式打开。
     */
    @Value("${nexus.custody.observer.allow-private-network:false}")
    private boolean allowPrivateNetwork = false;

    private final CustodyChainBalanceClient balanceClient;
    private final CustodyLedgerService ledgerService;

    private MeterRegistry meterRegistry;

    private BigDecimal minDiff = new BigDecimal("0.00000001");

    /** 1=enabled / 0=disabled；供 stale 告警区分「关闭」与「开着但不动」。 */
    private final AtomicInteger enabledGauge = new AtomicInteger(0);

    public CustodyChainObserver(CustodyChainBalanceClient balanceClient,
                                CustodyLedgerService ledgerService) {
        this.balanceClient = balanceClient;
        this.ledgerService = ledgerService;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    void init() {
        enabledGauge.set(enabled ? 1 : 0);
        // 即使 disabled，@Scheduled 仍会按 interval-ms 触发空方法；间隔必须先在
        // 启动期兜底，否则 enabled=false + 1ms 配置会让调度线程空转。
        if (intervalMs < MIN_INTERVAL_MS) {
            throw new IllegalStateException("nexus.custody.observer.interval-ms=" + intervalMs
                    + " is below the " + MIN_INTERVAL_MS + "ms floor");
        }
        if (!enabled) {
            // 关闭时也暴露 enabled=0，stale 告警才能区分「故意关闭」与「开着但不动」。
            custodyAsset = custodyAsset == null || custodyAsset.isBlank()
                    ? "NEX" : custodyAsset.trim().toUpperCase(Locale.ROOT);
            tier = tier == null || tier.isBlank()
                    ? CustodyLedgerService.TIER_COLD : tier.trim().toUpperCase(Locale.ROOT);
            registerGauges();
            log.info("custody chain observer DISABLED (nexus.custody.observer.enabled=false)");
            return;
        }
        if (!ledgerMode) {
            throw new IllegalStateException(
                    "custody chain observer requires nexus.custody.ledger-mode=true:"
                            + " legacy direct-write mode has no ledger invariant to compare against");
        }
        if (custodyAsset == null || custodyAsset.isBlank()) {
            throw new IllegalStateException("nexus.custody.asset is required when the observer is enabled");
        }
        custodyAsset = custodyAsset.trim().toUpperCase(Locale.ROOT);
        if (tier == null || tier.isBlank()) {
            throw new IllegalStateException("nexus.custody.observer.tier is required when the observer is enabled");
        }
        tier = tier.trim().toUpperCase(Locale.ROOT);
        if (!CustodyLedgerService.TIER_COLD.equals(tier)) {
            // 文档既有边界：v1 只对 COLD（无用户充值）。HOT 必须先实现
            // 在途转出/转入、未入账充值、未记账转出的口径，否则每笔提现都会假告警。
            throw new IllegalStateException("custody chain observer v1 only supports tier=COLD;"
                    + " HOT requires in-flight reconciliation semantics first");
        }

        ObserverRpcTargetPolicy.validate(rpcUrl, allowPrivateNetwork);
        platformAddress = platformAddress == null ? null : platformAddress.trim();
        validatePlatformAddress(platformAddress);

        try {
            minDiff = new BigDecimal(minDiffText.trim());
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "nexus.custody.observer.min-diff is not a decimal amount: " + minDiffText, e);
        }
        NexAmounts.requireAtMost8Decimals(minDiff, "nexus.custody.observer.min-diff");
        if (minDiff.signum() < 0) {
            throw new IllegalStateException("nexus.custody.observer.min-diff must be non-negative");
        }
        registerGauges();
        log.info("custody chain observer enabled: tier={}, asset={}, intervalMs={}, minDiff={}",
                tier, custodyAsset, intervalMs, minDiff);
    }

    private void registerGauges() {
        if (meterRegistry == null) {
            if (enabled) {
                log.error("custody chain observer is enabled but MeterRegistry is null:"
                        + " run/stale metrics and the stale alert cannot work");
            }
            return;
        }
        Gauge.builder("wallet.custody.chain.observer.enabled", enabledGauge, AtomicInteger::doubleValue)
                .tags("tier", tier, "asset", custodyAsset)
                .description("1 when the read-only custody chain observer is enabled")
                .register(meterRegistry);
    }

    @Scheduled(
            fixedDelayString = "${nexus.custody.observer.interval-ms:60000}",
            initialDelayString = "${nexus.custody.observer.initial-delay-ms:30000}")
    public void scheduledObserve() {
        observeOnce();
    }

    /**
     * 执行一轮只读观察。公开以便测试/运维手动触发；不依赖调度延迟。
     *
     * <p>异常一律在内部收敛为 failure counter + ERROR 日志，不向调度线程抛出。
     * 返回本轮结果，供诊断与测试断言；disabled 时返回 {@link Outcome#DISABLED}。
     */
    public Outcome observeOnce() {
        if (!enabled) {
            return Outcome.DISABLED;
        }
        BigDecimal chainBalance;
        BigDecimal ledgerBalance;
        try {
            chainBalance = balanceClient.nativeBalance(platformAddress);
            ledgerBalance = ledgerService.getBalance(tier, custodyAsset);
            if (chainBalance == null || ledgerBalance == null) {
                throw new IllegalStateException("observer balance source returned null");
            }
        } catch (RuntimeException e) {
            log.error("custody chain observer failed: {}", e.getMessage(), e);
            incrementCounter("failure", null);
            return Outcome.FAILURE;
        }

        BigDecimal difference = chainBalance.subtract(ledgerBalance);
        incrementCounter("run", null);
        // signum==0 必须单独放行：min-diff 允许配 0（严格相等），否则 0 < 0
        // 为 false 会把「完全一致」误报成 CHAIN_BELOW_LEDGER。
        if (difference.signum() == 0 || difference.abs().compareTo(minDiff) < 0) {
            log.debug("custody chain observer ok: chain={}, ledger={}, diff={}",
                    chainBalance, ledgerBalance, difference);
            return Outcome.MATCH;
        }

        String direction = difference.signum() > 0 ? "CHAIN_ABOVE_LEDGER" : "CHAIN_BELOW_LEDGER";
        log.error("CRITICAL: custody chain/ledger mismatch: tier={}, asset={},"
                        + " chainBalance={}, ledgerBalance={}, diff={}, direction={}",
                tier, custodyAsset, chainBalance, ledgerBalance, difference, direction);
        incrementCounter("mismatch", direction);
        return Outcome.MISMATCH;
    }

    private void incrementCounter(String kind, String direction) {
        if (meterRegistry == null) {
            return;
        }
        try {
            String name = "wallet.custody.chain.observer." + kind;
            if (direction == null) {
                meterRegistry.counter(name, "tier", tier, "asset", custodyAsset).increment();
            } else {
                meterRegistry.counter(name, "tier", tier, "asset", custodyAsset, "direction", direction)
                        .increment();
            }
        } catch (RuntimeException e) {
            log.error("failed to increment custody observer metric {}: {}", kind, e.getMessage());
        }
    }

    private static void validatePlatformAddress(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(
                    "nexus.custody.observer.platform-address is required when the observer is enabled");
        }
        String address = raw.trim();
        if (!address.matches("^[A-Za-z0-9]{16,128}$")) {
            throw new IllegalStateException(
                    "nexus.custody.observer.platform-address must be a 16-128 char alphanumeric address");
        }
    }

    /** 一轮观察结果；DISABLED 不产生任何 RPC 调用。 */
    public enum Outcome {
        DISABLED,
        MATCH,
        MISMATCH,
        FAILURE
    }
}
