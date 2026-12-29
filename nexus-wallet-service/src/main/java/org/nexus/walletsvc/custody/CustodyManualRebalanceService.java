package org.nexus.walletsvc.custody;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.walletsvc.entity.CustodyManualRebalanceEntity;
import org.nexus.walletsvc.entity.CustodyManualRebalanceEntity.Status;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyManualRebalanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 人工 cold→hot 调拨（2026-12-29）：OPERATOR/ADMIN 提案 → 两名不同 ADMIN 双签 →
 * 线下冷签名/转账并回填真实 txHash 与证据 → 系统在同一事务内写 COLD-/HOT+ 两条
 * REBALANCE 分录。
 *
 * <p><b>默认关闭</b>：{@code nexus.custody.manual-rebalance.enabled=false}；启用时
 * 必须配置单笔上限、日累计上限、TTL 秒数、热钱包目标地址与冷钱包地址，缺一项
 * 启动失败（fail-closed），不硬编码业务数字。</p>
 *
 * <p><b>边界</b>：本服务不发起冷签名、不广播、不自动重试，也不把回填的 txHash
 * 当作已核链上事实。真实资金动作必须由运维在离线/MPC 冷签流程中完成；账实差异
 * 仍由 COLD 观察器与人工对账发现。双人控制强度取决于调用方 IAM（两个不同 JWT
 * subject）；本服务只保证创建人/审批人/确认人标识与约束。</p>
 */
@Service
public class CustodyManualRebalanceService {

    private static final Logger log = LoggerFactory.getLogger(CustodyManualRebalanceService.class);

    /** TTL 上限 30 天：防止误配超大值导致 plusSeconds 溢出/写入 2038 边界。 */
    private static final long MAX_TTL_SECONDS = 30L * 24 * 3600;

    @Value("${nexus.custody.manual-rebalance.enabled:false}")
    private String enabledText = "false";

    private boolean enabled = false;

    @Value("${nexus.custody.manual-rebalance.max-single-amount:}")
    private String maxSingleAmountText = "";

    @Value("${nexus.custody.manual-rebalance.max-daily-amount:}")
    private String maxDailyAmountText = "";

    @Value("${nexus.custody.manual-rebalance.ttl-seconds:}")
    private String ttlSecondsText = "";

    /** 运营 hot floor：低于该值时只告警 REBALANCE_REQUIRED，绝不自动动账。 */
    @Value("${nexus.custody.manual-rebalance.hot-floor:}")
    private String hotFloorText = "";

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    /** 热钱包目标地址：固定复用提现/托管使用的 platform-address，不接受调用方传入。 */
    @Value("${nexus.wallet.platform-address:}")
    private String hotWalletAddress = "";

    /** 冷钱包来源地址：与归集/自动策略共用 nexus.custody.cold-wallet-address。 */
    @Value("${nexus.custody.cold-wallet-address:}")
    private String coldWalletAddress = "";

    private final CustodyManualRebalanceRepository proposalRepository;
    private final CustodyLedgerService ledgerService;
    private final CustodyLedgerEntryRepository entryRepository;

    private MeterRegistry meterRegistry;

    private BigDecimal maxSingleAmount;
    private BigDecimal maxDailyAmount;
    private BigDecimal hotFloor;
    private long ttlSeconds;

    public CustodyManualRebalanceService(CustodyManualRebalanceRepository proposalRepository,
                                         CustodyLedgerService ledgerService,
                                         CustodyLedgerEntryRepository entryRepository) {
        this.proposalRepository = proposalRepository;
        this.ledgerService = ledgerService;
        this.entryRepository = entryRepository;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    void validateConfiguration() {
        String raw = enabledText == null ? "false" : enabledText.trim();
        if (!raw.equalsIgnoreCase("true") && !raw.equalsIgnoreCase("false")) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance.enabled must be true or false: " + raw);
        }
        enabled = Boolean.parseBoolean(raw);
        if (!enabled) {
            return;
        }
        maxSingleAmount = parsePositive(maxSingleAmountText, "max-single-amount");
        maxDailyAmount = parsePositive(maxDailyAmountText, "max-daily-amount");
        if (maxDailyAmount.compareTo(maxSingleAmount) < 0) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance.max-daily-amount must be >= max-single-amount");
        }
        hotFloor = parsePositive(hotFloorText, "hot-floor");
        try {
            ttlSeconds = Long.parseLong(ttlSecondsText.trim());
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance.ttl-seconds must be a positive integer");
        }
        if (ttlSeconds <= 0 || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance.ttl-seconds must be in [1, "
                            + MAX_TTL_SECONDS + "]");
        }
        if (custodyAsset == null || custodyAsset.isBlank()) {
            throw new IllegalStateException("nexus.custody.asset is required");
        }
        if (!ledgerMode) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance.enabled requires nexus.custody.ledger-mode=true");
        }
        hotWalletAddress = normalizeWalletAddress(hotWalletAddress,
                "nexus.wallet.platform-address");
        coldWalletAddress = normalizeWalletAddress(coldWalletAddress,
                "nexus.custody.cold-wallet-address");
        if (hotWalletAddress.equals(coldWalletAddress)) {
            throw new IllegalStateException(
                    "nexus.wallet.platform-address and nexus.custody.cold-wallet-address"
                            + " must differ");
        }
        log.warn("Custody manual cold->hot rebalance ENABLED: system only records two-leg"
                + " REBALANCE after two ADMIN approvals and a manually supplied txHash;"
                + " it never signs cold-wallet transactions or broadcasts on-chain");
        log.info("Custody manual rebalance enabled: maxSingle={}, maxDaily={}, hotFloor={},"
                        + " ttlSeconds={}, asset={}, hotWallet={}, coldWallet={}",
                maxSingleAmount, maxDailyAmount, hotFloor, ttlSeconds, custodyAsset,
                abbreviate(hotWalletAddress), abbreviate(coldWalletAddress));
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 申请视图（只读）。 */
    public record View(String requestId, String asset, BigDecimal amount,
                       String hotAddress, String coldAddress, String reason,
                       String status, String createdBy, String approver1, String approver2,
                       String confirmedBy, String txHash, String evidenceRef,
                       String ledgerEntryKey, String rejectedBy, String rejectReason,
                       LocalDateTime expiresAt, LocalDateTime createdAt,
                       LocalDateTime updatedAt) {
        static View from(CustodyManualRebalanceEntity e) {
            return new View(e.getRequestId(), e.getAsset(), e.getAmount(),
                    e.getHotAddress(), e.getColdAddress(), e.getReason(),
                    e.getStatus() == null ? null : e.getStatus().name(), e.getCreatedBy(),
                    e.getApprover1(), e.getApprover2(), e.getConfirmedBy(), e.getTxHash(),
                    e.getEvidenceRef(), e.getLedgerEntryKey(), e.getRejectedBy(),
                    e.getRejectReason(), e.getExpiresAt(), e.getCreatedAt(), e.getUpdatedAt());
        }
    }

    @Transactional
    public View propose(String requestId, BigDecimal amount, String reason, String createdBy) {
        requireEnabled();
        validateRequestId(requestId);
        validatePositiveAmount(amount);
        if (amount.compareTo(maxSingleAmount) > 0) {
            throw new IllegalArgumentException(
                    "amount exceeds max-single-amount: " + maxSingleAmount);
        }
        String normalizedReason = normalizeReason(reason);
        String normalizedCreatedBy = normalizeSubject(createdBy, "createdBy");
        String asset = normalizeAsset(custodyAsset);

        Optional<CustodyManualRebalanceEntity> existing = proposalRepository.findById(requestId);
        if (existing.isPresent()) {
            CustodyManualRebalanceEntity e = existing.get();
            boolean same = asset.equalsIgnoreCase(e.getAsset())
                    && e.getAmount() != null && e.getAmount().compareTo(amount) == 0
                    && normalizedReason.equals(e.getReason())
                    && normalizedCreatedBy.equals(e.getCreatedBy());
            if (!same) {
                throw new CustodyManualRebalanceConflictException(
                        "manual rebalance proposal mismatch for " + requestId);
            }
            return View.from(e);
        }

        BigDecimal daily = entryRepository.sumAbsPostedByTypeAndAssetAndTierAndStatusSince(
                CustodyLedgerEntryType.REBALANCE, asset, CustodyLedgerService.TIER_COLD,
                CustodyLedgerStatus.POSTED, dayStart());
        if (daily == null) {
            daily = BigDecimal.ZERO;
        }
        if (daily.add(amount).compareTo(maxDailyAmount) > 0) {
            throw new IllegalArgumentException("daily manual rebalance limit would be exceeded");
        }

        CustodyManualRebalanceEntity proposal = new CustodyManualRebalanceEntity();
        proposal.setRequestId(requestId);
        proposal.setAsset(asset);
        proposal.setAmount(amount);
        proposal.setHotAddress(hotWalletAddress);
        proposal.setColdAddress(coldWalletAddress);
        proposal.setReason(normalizedReason);
        proposal.setStatus(Status.PROPOSED);
        proposal.setCreatedBy(normalizedCreatedBy);
        proposal.setExpiresAt(LocalDateTime.now().plusSeconds(ttlSeconds));
        try {
            return View.from(proposalRepository.saveAndFlush(proposal));
        } catch (DataIntegrityViolationException e) {
            log.warn("Concurrent manual rebalance propose conflicted: requestId={}", requestId);
            throw new CustodyManualRebalanceConflictException(
                    "concurrent duplicate requestId; retry with the same requestId");
        }
    }

    /**
     * 审批一次：第一签 PROPOSED→APPROVED；第二签（不同 ADMIN）仍停留在 APPROVED，
     * 等待线下冷签名/转账与 txHash 回填确认，绝不自动过账。
     */
    @Transactional
    public View approve(String requestId, String approver) {
        requireEnabled();
        validateRequestId(requestId);
        String normalizedApprover = normalizeSubject(approver, "approver");
        CustodyManualRebalanceEntity proposal = proposalRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "manual rebalance proposal not found: " + requestId));
        if (proposal.getStatus() == Status.POSTED) {
            return View.from(proposal);
        }
        if (proposal.getStatus() == Status.REJECTED
                || proposal.getStatus() == Status.EXPIRED) {
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance proposal is not approvable: " + proposal.getStatus());
        }
        if (proposal.getExpiresAt() != null
                && !proposal.getExpiresAt().isAfter(LocalDateTime.now())) {
            proposal.setStatus(Status.EXPIRED);
            proposalRepository.save(proposal);
            count("expired");
            return View.from(proposal);
        }
        if (normalizedApprover.equals(proposal.getCreatedBy())) {
            throw new CustodyManualRebalanceConflictException(
                    "proposer cannot approve their own manual rebalance");
        }
        if (proposal.getApprover1() == null) {
            proposal.setApprover1(normalizedApprover);
            // 第一签仍保持 PROPOSED：只有两名不同 ADMIN 都批准后才进入 APPROVED。
            // 否则外部流程把 status=APPROVED 当作"可发起线下冷转账"时，会在仅一签时
            // 就执行不可撤回的链上动作。
            return View.from(proposalRepository.save(proposal));
        }
        if (normalizedApprover.equals(proposal.getApprover1())) {
            throw new CustodyManualRebalanceConflictException(
                    "second approver must be different from the first");
        }
        if (proposal.getApprover2() != null) {
            if (normalizedApprover.equals(proposal.getApprover2())) {
                return View.from(proposal);
            }
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance already has two distinct approvals");
        }
        if (proposal.getStatus() != Status.PROPOSED) {
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance proposal is not awaiting second approval: "
                            + proposal.getStatus());
        }
        proposal.setApprover2(normalizedApprover);
        proposal.setStatus(Status.APPROVED);
        proposalRepository.save(proposal);
        count("approved");
        return View.from(proposal);
    }

    /**
     * 回填线下链上转账的真实 txHash 与证据引用并确认过账。
     *
     * <p>只允许在两名不同 ADMIN 已批准且未过 TTL 时执行；过账在账本层锁内再次校验
     * 单笔/日累计限额、COLD 余额与两腿幂等。线下转账失败时不要调用本方法，
     * 提案到期后自然 EXPIRED。</p>
     */
    @Transactional
    public View confirm(String requestId, String txHash, String evidenceRef,
                        String confirmedBy) {
        requireEnabled();
        validateRequestId(requestId);
        String normalizedTxHash = normalizeTxHash(txHash);
        String normalizedEvidence = normalizeEvidence(evidenceRef);
        String normalizedConfirmedBy = normalizeSubject(confirmedBy, "confirmedBy");
        CustodyManualRebalanceEntity proposal = proposalRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "manual rebalance proposal not found: " + requestId));
        if (proposal.getStatus() == Status.POSTED) {
            boolean same = normalizedTxHash.equals(proposal.getTxHash())
                    && normalizedEvidence.equals(proposal.getEvidenceRef())
                    && normalizedConfirmedBy.equals(proposal.getConfirmedBy());
            if (same) {
                return View.from(proposal);
            }
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance already posted with different confirmation data");
        }
        if (proposal.getStatus() == Status.REJECTED
                || proposal.getStatus() == Status.EXPIRED) {
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance proposal is not confirmable: " + proposal.getStatus());
        }
        if (proposal.getStatus() != Status.APPROVED || proposal.getApprover2() == null) {
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance requires two distinct ADMIN approvals before confirm");
        }
        if (proposal.getExpiresAt() != null
                && !proposal.getExpiresAt().isAfter(LocalDateTime.now())) {
            proposal.setStatus(Status.EXPIRED);
            proposalRepository.save(proposal);
            count("expired");
            return View.from(proposal);
        }
        if (!hotWalletAddress.equals(proposal.getHotAddress())
                || !coldWalletAddress.equals(proposal.getColdAddress())) {
            throw new CustodyManualRebalanceConflictException(
                    "hot/cold wallet address changed after proposal; create a new request");
        }

        CustodyLedgerService.ManualRebalanceResult result =
                ledgerService.postManualColdToHotRebalance(
                        proposal.getRequestId(), proposal.getAmount(), proposal.getAsset(),
                        maxSingleAmount, maxDailyAmount, dayStart(), proposal.getExpiresAt(),
                        normalizedTxHash, normalizedEvidence, proposal.getReason(),
                        proposal.getCreatedBy(), proposal.getApprover2());
        switch (result) {
            case POSTED:
            case ALREADY_POSTED:
                proposal.setStatus(Status.POSTED);
                proposal.setTxHash(normalizedTxHash);
                proposal.setEvidenceRef(normalizedEvidence);
                proposal.setConfirmedBy(normalizedConfirmedBy);
                proposal.setLedgerEntryKey("REBALANCE:" + proposal.getRequestId());
                proposalRepository.save(proposal);
                if (result == CustodyLedgerService.ManualRebalanceResult.POSTED) {
                    count("posted");
                }
                log.warn("Custody manual cold->hot rebalance posted: requestId={}, amount={},"
                                + " proposer={}, approvers={},{}, confirmer={}, txHash={}",
                        proposal.getRequestId(), proposal.getAmount(), proposal.getCreatedBy(),
                        proposal.getApprover1(), proposal.getApprover2(),
                        normalizedConfirmedBy, normalizedTxHash);
                return View.from(proposal);
            case EXPIRED:
                proposal.setStatus(Status.EXPIRED);
                proposalRepository.save(proposal);
                count("expired");
                return View.from(proposal);
            case SINGLE_LIMIT_EXCEEDED:
                count("limit_exceeded", "limit", "single");
                throw new CustodyManualRebalanceConflictException(
                        "amount exceeds current max-single-amount");
            case DAILY_LIMIT_EXCEEDED:
                count("limit_exceeded", "limit", "daily");
                throw new CustodyManualRebalanceConflictException(
                        "daily manual rebalance limit would be exceeded");
            case DUPLICATE_TX_HASH:
                count("duplicate_tx_hash");
                throw new CustodyManualRebalanceConflictException(
                        "txHash is already used by another custody ledger entry");
            case INSUFFICIENT_COLD:
                count("limit_exceeded", "limit", "insufficient_cold");
                throw new CustodyManualRebalanceConflictException(
                        "COLD balance is insufficient for manual rebalance");
            default:
                throw new IllegalStateException("unknown manual rebalance result: " + result);
        }
    }

    @Transactional
    public View reject(String requestId, String rejecter, String reason) {
        requireEnabled();
        validateRequestId(requestId);
        String normalizedRejecter = normalizeSubject(rejecter, "rejecter");
        CustodyManualRebalanceEntity proposal = proposalRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "manual rebalance proposal not found: " + requestId));
        if (proposal.getStatus() != Status.PROPOSED
                && proposal.getStatus() != Status.APPROVED) {
            throw new CustodyManualRebalanceConflictException(
                    "manual rebalance proposal is not rejectable: " + proposal.getStatus());
        }
        proposal.setStatus(Status.REJECTED);
        proposal.setRejectedBy(normalizedRejecter);
        proposal.setRejectReason(reason == null ? null : truncate(reason.trim(), 512));
        View view = View.from(proposalRepository.save(proposal));
        count("rejected");
        return view;
    }

    @Transactional(readOnly = true)
    public Optional<View> get(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return Optional.empty();
        }
        return proposalRepository.findById(requestId).map(View::from);
    }

    @Transactional(readOnly = true)
    public List<View> list(Status status) {
        List<CustodyManualRebalanceEntity> proposals = status == null
                ? proposalRepository.findTop100ByOrderByCreatedAtDesc()
                : proposalRepository.findTop100ByStatusOrderByCreatedAtAsc(status);
        return proposals.stream().map(View::from).toList();
    }

    /**
     * HOT 低于运营 floor 时只记 CRITICAL + counter（REBALANCE_REQUIRED），
     * 绝不自动发起冷签名、不广播、不写账本。
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.manual-rebalance.check-interval-ms:60000}",
            initialDelayString =
                    "${nexus.custody.manual-rebalance.check-initial-delay-ms:60000}")
    public void checkHotFloor() {
        if (!enabled) {
            return;
        }
        try {
            BigDecimal hot = ledgerService.getBalance(CustodyLedgerService.TIER_HOT,
                    normalizeAsset(custodyAsset));
            if (hot.compareTo(hotFloor) < 0) {
                log.error("CRITICAL: REBALANCE_REQUIRED: HOT balance {} is below configured"
                                + " hot-floor {}; complete a manual cold->hot rebalance"
                                + " (the system never signs or broadcasts automatically)",
                        hot, hotFloor);
                count("required");
            }
        } catch (RuntimeException e) {
            log.error("Manual rebalance hot-floor check failed: {}", e.getMessage(), e);
            count("check_failure");
        }
    }

    /** 将超时未完成双签/确认的提案标记 EXPIRED（只改状态，不触碰账本）。 */
    @Scheduled(
            fixedDelayString = "${nexus.custody.manual-rebalance.expiry-interval-ms:300000}",
            initialDelayString =
                    "${nexus.custody.manual-rebalance.expiry-initial-delay-ms:120000}")
    public void expireOverdue() {
        if (!enabled) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<CustodyManualRebalanceEntity> overdue = proposalRepository
                .findTop100ByStatusInOrderByExpiresAtAsc(List.of(Status.PROPOSED, Status.APPROVED));
        for (CustodyManualRebalanceEntity proposal : overdue) {
            if (proposal.getExpiresAt() != null && !proposal.getExpiresAt().isAfter(now)) {
                try {
                    proposal.setStatus(Status.EXPIRED);
                    proposalRepository.save(proposal);
                    count("expired");
                } catch (OptimisticLockingFailureException e) {
                    log.warn("Skip expiring manual rebalance proposal changed concurrently:"
                            + " requestId={}", proposal.getRequestId());
                }
            }
        }
    }

    private void validatePositiveAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        NexAmounts.requireAtMost8Decimals(amount, "amount");
    }

    private void count(String outcome, String... tags) {
        if (meterRegistry != null) {
            meterRegistry.counter("nexus.custody.manual_rebalance." + outcome, tags).increment();
        }
    }

    private static void validateRequestId(String requestId) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 64
                || !requestId.equals(requestId.trim())
                || !requestId.matches("[A-Za-z0-9._:-]+")) {
            throw new IllegalArgumentException(
                    "requestId is required (max 64 chars, [A-Za-z0-9._:-])");
        }
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason is required");
        }
        String normalized = reason.trim();
        if (normalized.length() > 512) {
            throw new IllegalArgumentException("reason must be at most 512 chars");
        }
        return normalized;
    }

    private static String normalizeTxHash(String txHash) {
        if (txHash == null || txHash.isBlank()) {
            throw new IllegalArgumentException("txHash is required");
        }
        String normalized = txHash.trim();
        if (!normalized.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException(
                    "txHash must be 1-128 chars of [A-Za-z0-9._:-]");
        }
        if (normalized.toUpperCase(Locale.ROOT).startsWith("SIMULATED-")) {
            throw new IllegalArgumentException(
                    "txHash must be a real chain transaction hash, not SIMULATED-");
        }
        // 0x 十六进制哈希大小写等价：统一小写，避免仅改大小写绕过 chainTxHash 复用检查。
        if (normalized.matches("^0[xX][0-9a-fA-F]+$")) {
            normalized = "0x" + normalized.substring(2).toLowerCase(Locale.ROOT);
        }
        return normalized;
    }

    private static String normalizeEvidence(String evidenceRef) {
        if (evidenceRef == null || evidenceRef.isBlank()) {
            throw new IllegalArgumentException("evidenceRef is required");
        }
        String normalized = evidenceRef.trim();
        if (normalized.length() > 256) {
            throw new IllegalArgumentException("evidenceRef must be at most 256 chars");
        }
        return normalized;
    }

    private static String normalizeSubject(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String normalized = value.trim();
        if (normalized.length() > 64) {
            throw new IllegalArgumentException(field + " must be at most 64 chars");
        }
        return normalized;
    }

    private static String normalizeWalletAddress(String raw, String property) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(property + " is required when manual rebalance is enabled");
        }
        String address = raw.trim();
        if (!address.matches("^[A-Za-z0-9]{16,128}$")) {
            throw new IllegalStateException(
                    property + " must be a 16-128 char alphanumeric address");
        }
        return address;
    }

    private static String abbreviate(String address) {
        return address.length() <= 12 ? address
                : address.substring(0, 6) + "..." + address.substring(address.length() - 4);
    }

    private BigDecimal parsePositive(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance." + name + " is required");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance." + name + " is not a number: " + raw);
        }
        if (value.signum() <= 0) {
            throw new IllegalStateException(
                    "nexus.custody.manual-rebalance." + name + " must be positive");
        }
        NexAmounts.requireAtMost8Decimals(value, name);
        return value;
    }

    private static String normalizeAsset(String asset) {
        if (asset == null || asset.isBlank()) {
            throw new IllegalStateException("custody asset is not configured");
        }
        return asset.trim().toUpperCase(Locale.ROOT);
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new IllegalStateException("custody manual rebalance is disabled");
        }
    }

    /** 与账本分录 postedAt 使用同一 JVM 默认时区的自然日零点。 */
    static LocalDateTime dayStart() {
        return LocalDate.now().atStartOfDay();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
