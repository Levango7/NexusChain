package org.nexus.walletsvc.custody;

import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.sdk.wallet.TxUtils;
import org.nexus.walletsvc.entity.CustodySweepIntentEntity;
import org.nexus.walletsvc.repository.CustodySweepIntentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 自动 HOT→COLD 归集（D Phase 1c，默认关闭）。
 *
 * <p>只在显式 {@code nexus.custody.auto-sweep.enabled=true} 时运行，且必须同时满足：</p>
 * <ul>
 *   <li>{@code nexus.custody.enabled=true}（装配 {@link CustodyPolicy}）且阈值/冷地址/cap 完整；</li>
 *   <li>{@code nexus.custody.ledger-mode=true}（分录是唯一写入口）；</li>
 *   <li>没有 EXECUTING/UNVERIFIED 的归集意图（钱可能已在路上，先人工核对）；</li>
 *   <li>同一小时桶没有已存在的归集意图（每个自然小时最多一次，避免重试风暴）。</li>
 * </ul>
 *
 * <p><b>只做 hot→cold。</b>cold→hot floor pull 仍因冷签名缺失而禁用；本服务绝不调用
 * {@code rebalance()} 的 floor 分支。</p>
 *
 * <p><b>幂等键</b>：{@code AUTO-SWEEP:<asset>:<UTC yyyyMMddHH>}。同一小时内的重复 tick
 * 直接短路；下一小时重新计算 excess，因此持续超阈值的热余额会逐小时归集，而单次失败
 * 不会在小时内反复重试。金额取 {@code min(hot - threshold, coldCap - coldBalance)}。</p>
 *
 * <p><b>硬安全边界在账本，不在小时桶</b>：多副本/跨小时边界可能拿到两个不同 requestId，
 * 因此 {@code sweep} 会带 {@code hotTarget/hotFloor}，在 HOT 行锁下复检「过账后仍不低于
 * threshold/floor」；小时桶只是限流，不能依赖它防双重归集。EXECUTING/UNVERIFIED 阻断
 * 也是 best-effort（check-then-act），同样由账本锁兜底资金安全。</p>
 */
@Service
public class CustodyAutoSweepService {

    private static final Logger log = LoggerFactory.getLogger(CustodyAutoSweepService.class);

    private static final DateTimeFormatter HOUR_BUCKET =
            DateTimeFormatter.ofPattern("yyyyMMddHH");

    @Value("${nexus.custody.auto-sweep.enabled:false}")
    private boolean enabled = false;

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.cold-wallet-cap:}")
    private String coldCapText = "";

    /** 平台热钱包地址：仅用于启动期互斥校验，避免冷地址误配成热地址形成 hot→hot。 */
    @Value("${nexus.wallet.platform-address:}")
    private String platformWalletAddress = "";

    private final CustodySweepService sweepService;
    private final CustodyService custodyService;
    private final CustodySweepIntentRepository intentRepository;
    private final CustodyPolicy custodyPolicy;

    public CustodyAutoSweepService(CustodySweepService sweepService,
                                   CustodyService custodyService,
                                   CustodySweepIntentRepository intentRepository,
                                   ObjectProvider<CustodyPolicy> custodyPolicyProvider) {
        this.sweepService = sweepService;
        this.custodyService = custodyService;
        this.intentRepository = intentRepository;
        this.custodyPolicy = custodyPolicyProvider.getIfAvailable();
    }

    /**
     * 启用即要求配置完整：缺任何一项都让启动失败，而不是让定时任务每轮静默跳过。
     * 关闭时不做任何校验（默认行为完全不变）。
     */
    @PostConstruct
    void validateConfiguration() {
        if (!enabled) {
            return;
        }
        if (!ledgerMode) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true requires nexus.custody.ledger-mode=true");
        }
        if (custodyPolicy == null) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true requires nexus.custody.enabled=true"
                            + " (CustodyPolicy bean is missing)");
        }
        BigDecimal threshold = custodyPolicy.getAutoSweepThreshold();
        if (threshold == null || threshold.signum() <= 0) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true requires a positive"
                            + " nexus.custody.auto-sweep-threshold");
        }
        requireSweepableAmount(threshold, "auto-sweep-threshold");
        if (custodyPolicy.getSweepTarget() != null
                && custodyPolicy.getSweepTarget() != org.nexus.sdk.wallet.WalletTier.COLD) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep only supports sweep-target=COLD, but policy targets "
                            + custodyPolicy.getSweepTarget());
        }
        BigDecimal floor = custodyPolicy.getHotWalletFloor();
        if (floor != null && floor.compareTo(threshold) > 0) {
            throw new IllegalStateException(
                    "invalid custody policy: hot-wallet-floor (" + floor
                            + ") > auto-sweep-threshold (" + threshold
                            + "); auto sweep would immediately breach the operational floor");
        }
        String address = custodyPolicy.getColdWalletAddress();
        if (address == null || address.isBlank()) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true requires a real cold-wallet-address");
        }
        if (org.nexus.sdk.wallet.WalletUtils.verifyAddress(address) != 0) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true has an invalid cold-wallet-address: "
                            + address);
        }
        if (platformWalletAddress != null && !platformWalletAddress.isBlank()
                && platformWalletAddress.trim().equals(address)) {
            throw new IllegalStateException(
                    "cold-wallet-address must differ from nexus.wallet.platform-address;"
                            + " an equal address would broadcast hot->hot while the ledger records"
                            + " HOT->COLD");
        }
        BigDecimal cap = resolveColdCap();
        if (cap == null) {
            throw new IllegalStateException(
                    "nexus.custody.auto-sweep.enabled=true requires a cold wallet cap"
                            + " (CustodyPolicy.coldWalletCap or nexus.custody.cold-wallet-cap)");
        }
        if (cap.signum() <= 0) {
            throw new IllegalStateException(
                    "nexus.custody cold wallet cap must be positive: " + cap);
        }
        requireSweepableAmount(cap, "cold-wallet-cap");
        if (custodyAsset == null || !custodyAsset.matches("[A-Za-z0-9._-]+")
                || custodyAsset.length() > 16) {
            throw new IllegalStateException(
                    "nexus.custody.asset must match [A-Za-z0-9._-]{1,16}: " + custodyAsset);
        }
    }

    /** NEX 金额最多 8 位小数，且整数位必须落在 DECIMAL(36,18) 范围内。 */
    private static void requireSweepableAmount(BigDecimal value, String name) {
        NexAmounts.requireAtMost8Decimals(value, name);
    }

    /**
     * 执行一次自动归集检查；未启用/无需归集/被阻断时返回 empty。
     *
     * @throws RuntimeException 链上结果不明或确定失败时由 {@link CustodySweepService} 抛出，
     *                          由调度器记录并等待下一小时桶（或人工核对）
     */
    public Optional<CustodySweepService.SweepView> runOnce() {
        if (!enabled) {
            return Optional.empty();
        }
        if (!ledgerMode || custodyPolicy == null) {
            log.error("Auto sweep misconfigured at runtime; skipping tick: ledgerMode={}, policy={}",
                    ledgerMode, custodyPolicy != null);
            return Optional.empty();
        }
        BigDecimal threshold = custodyPolicy.getAutoSweepThreshold();
        if (threshold == null || threshold.signum() <= 0) {
            log.error("Auto sweep skipped: auto-sweep-threshold is missing or non-positive");
            return Optional.empty();
        }
        String coldAddress = custodyPolicy.getColdWalletAddress();
        if (coldAddress == null || coldAddress.isBlank()) {
            log.error("Auto sweep skipped: cold-wallet-address is not configured");
            return Optional.empty();
        }
        BigDecimal coldCap = resolveColdCap();
        if (coldCap == null) {
            log.error("Auto sweep skipped: cold wallet cap is not configured (fail-closed)");
            return Optional.empty();
        }
        if (coldCap.signum() <= 0) {
            log.error("Auto sweep skipped: cold wallet cap must be positive: {}", coldCap);
            return Optional.empty();
        }
        if (custodyPolicy.getSweepTarget() != null
                && custodyPolicy.getSweepTarget() != org.nexus.sdk.wallet.WalletTier.COLD) {
            log.error("Auto sweep skipped: only sweep-target=COLD is supported, policy targets {}",
                    custodyPolicy.getSweepTarget());
            return Optional.empty();
        }

        String requestId = buildRequestId();
        Optional<CustodySweepService.SweepView> existing = sweepService.get(requestId);
        if (existing.isPresent()) {
            CustodySweepService.SweepView view = existing.get();
            if ("PENDING".equals(view.status())) {
                // 只有 begin 提交后、claimExecution 前进程崩溃才会留下 PENDING 的自动意图：
                // 无分录、无广播，但本小时桶不会重试；必须让人能看到这行孤儿。
                log.warn("Auto sweep {} is stuck in PENDING (no ledger legs, no broadcast);"
                        + " inspect manually; this hour bucket will not retry", requestId);
            } else {
                log.debug("Auto sweep skipped: {} already exists with status {}",
                        requestId, view.status());
            }
            return Optional.empty();
        }
        if (intentRepository.existsByStatusIn(List.of(
                CustodySweepIntentEntity.SweepStatus.EXECUTING,
                CustodySweepIntentEntity.SweepStatus.UNVERIFIED))) {
            log.warn("Auto sweep skipped: an EXECUTING/UNVERIFIED sweep intent exists;"
                    + " reconcile GET /custody/sweeps/anomalies before enabling further movement");
            return Optional.empty();
        }

        BigDecimal hot = custodyService.getHotBalance();
        if (hot == null || hot.compareTo(threshold) <= 0) {
            return Optional.empty();
        }
        BigDecimal excess = hot.subtract(threshold);
        BigDecimal fee = TxUtils.transferFeeNex();
        BigDecimal excessAfterFee = excess.subtract(fee);
        if (excessAfterFee.signum() <= 0) {
            return Optional.empty();
        }
        BigDecimal cold = custodyService.getColdBalance();
        if (cold == null) {
            log.error("Auto sweep skipped: COLD balance is unavailable");
            return Optional.empty();
        }
        BigDecimal capRoom = coldCap.subtract(cold);
        if (capRoom.signum() <= 0) {
            log.debug("Auto sweep skipped: cold wallet cap already reached (cap={}, cold={})",
                    coldCap, cold);
            return Optional.empty();
        }
        BigDecimal amount = excessAfterFee.min(capRoom);
        if (amount.signum() <= 0) {
            return Optional.empty();
        }

        log.info("Auto sweep starting: requestId={}, hot={}, threshold={}, amount={}, fee={},"
                        + " cold={}, cap={}",
                requestId, hot, threshold, amount, fee, cold, coldCap);
        // hotTarget/hotFloor 在 HOT 行锁下复检：锁外读到的 hot 可能已被提现扣减，
        // 按旧 amount 过账会把余额压到阈值/floor 以下。
        CustodySweepService.SweepView view = sweepService.sweep(requestId, coldAddress, amount,
                "auto-sweep", threshold, custodyPolicy.getHotWalletFloor());
        if (!"COMPLETED".equals(view.status())) {
            log.warn("Auto sweep {} ended with status={}, reason={}",
                    requestId, view.status(), view.reason());
        }
        return Optional.of(view);
    }

    String buildRequestId() {
        return "AUTO-SWEEP:" + custodyAsset.toUpperCase(Locale.ROOT) + ":"
                + HOUR_BUCKET.format(LocalDateTime.now(ZoneOffset.UTC));
    }

    private BigDecimal resolveColdCap() {
        BigDecimal policyCap = custodyPolicy == null ? null : custodyPolicy.getColdWalletCap();
        if (policyCap != null) {
            return policyCap;
        }
        if (coldCapText == null || coldCapText.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(coldCapText.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "invalid nexus.custody.cold-wallet-cap: " + coldCapText);
        }
    }
}
