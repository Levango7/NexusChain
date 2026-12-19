package org.nexus.walletsvc.custody;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.sdk.wallet.WalletTier;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity.ReasonCode;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity.Status;
import org.nexus.walletsvc.repository.CustodyAdjustmentProposalRepository;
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
import java.util.Objects;
import java.util.Optional;

/**
 * ADJUSTMENT 提案（D Phase 2 v1）：OPERATOR/ADMIN 提案 → 两名不同 ADMIN 双签 →
 * 系统在同一事务内写 ADJUSTMENT 分录并更新投影。
 *
 * <p><b>默认关闭</b>：{@code nexus.custody.adjustment.enabled=false}；启用时必须配置
 * 单笔上限、日累计上限、TTL 秒数，缺一项启动失败（fail-closed），不硬编码业务数字。</p>
 *
 * <p>不变量：</p>
 * <ul>
 *   <li>金额有符号且非零，最多 8 位小数；</li>
 *   <li>提案记录当时的账本余额快照，审批/过账时在行锁下复检，余额已变则 STALE；</li>
 *   <li>单笔/日累计限额在服务端强制；</li>
 *   <li>提案人不能审批；两个审批人必须不同；第二签达成自动 POSTED，无手工 post 端点；</li>
 *   <li>CHAIN_RECON 的 amount 必须等于 observedBalance - 提案时账本余额。</li>
 * </ul>
 *
 * <p>双人控制强度取决于调用方 IAM（两个不同 JWT subject）；本服务只保证
 * `createdBy != approver1/approver2` 且 `approver1 != approver2`。</p>
 */
@Service
public class CustodyAdjustmentService {

    private static final Logger log = LoggerFactory.getLogger(CustodyAdjustmentService.class);

    /** TTL 上限 30 天：防止误配超大值导致 plusSeconds 溢出/写入 2038 边界。 */
    private static final long MAX_TTL_SECONDS = 30L * 24 * 3600;

    @Value("${nexus.custody.adjustment.enabled:false}")
    private String enabledText = "false";

    private boolean enabled = false;

    @Value("${nexus.custody.adjustment.max-single-amount:}")
    private String maxSingleAmountText = "";

    @Value("${nexus.custody.adjustment.max-daily-amount:}")
    private String maxDailyAmountText = "";

    @Value("${nexus.custody.adjustment.ttl-seconds:}")
    private String ttlSecondsText = "";

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    private final CustodyAdjustmentProposalRepository proposalRepository;
    private final CustodyLedgerService ledgerService;
    private final org.nexus.walletsvc.repository.CustodyLedgerEntryRepository entryRepository;

    private MeterRegistry meterRegistry;

    private BigDecimal maxSingleAmount;
    private BigDecimal maxDailyAmount;
    private long ttlSeconds;

    public CustodyAdjustmentService(CustodyAdjustmentProposalRepository proposalRepository,
                                    CustodyLedgerService ledgerService,
                                    org.nexus.walletsvc.repository.CustodyLedgerEntryRepository
                                            entryRepository) {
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
        // 与 controller 的 @ConditionalOnProperty 保持同一语义：只接受 true/false。
        // Spring 的布尔转换还会接受 1/yes/on，那会让 service 启用而 controller 不注册，
        // 形成"看起来开着、实际 404"的错位；这里直接 fail-fast。
        String raw = enabledText == null ? "false" : enabledText.trim();
        if (!raw.equalsIgnoreCase("true") && !raw.equalsIgnoreCase("false")) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment.enabled must be true or false: " + raw);
        }
        enabled = Boolean.parseBoolean(raw);
        if (!enabled) {
            return;
        }
        maxSingleAmount = parsePositive(maxSingleAmountText, "max-single-amount");
        maxDailyAmount = parsePositive(maxDailyAmountText, "max-daily-amount");
        if (maxDailyAmount.compareTo(maxSingleAmount) < 0) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment.max-daily-amount must be >= max-single-amount");
        }
        try {
            ttlSeconds = Long.parseLong(ttlSecondsText.trim());
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment.ttl-seconds must be a positive integer");
        }
        if (ttlSeconds <= 0 || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment.ttl-seconds must be in [1, " + MAX_TTL_SECONDS + "]");
        }
        if (custodyAsset == null || custodyAsset.isBlank()) {
            throw new IllegalStateException("nexus.custody.asset is required");
        }
        // ADJUSTMENT 必须走账本投影；ledger-mode=false 时其他资金路径可能直写余额，
        // 会破坏 balance = sum(POSTED) 不变量。启用 adjustment 时强制要求账本模式。
        if (!ledgerMode) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment.enabled requires nexus.custody.ledger-mode=true");
        }
        log.warn("Custody adjustment ENABLED: ADMIN approvals must come from an independent "
                + "human IdP; shared HS256 JWT subjects alone do not prove two distinct persons");
        log.info("Custody adjustment enabled: maxSingle={}, maxDaily={}, ttlSeconds={}, asset={}",
                maxSingleAmount, maxDailyAmount, ttlSeconds, custodyAsset);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 提案视图（只读）。 */
    public record View(String requestId, String tier, String asset, BigDecimal amount,
                       String reasonCode, String evidenceRef, BigDecimal observedBalance,
                       BigDecimal ledgerBalance, Long blockHeight, String snapshotDigest,
                       String status, String createdBy, String approver1, String approver2,
                       String rejectedBy, String rejectReason, String ledgerEntryKey,
                       LocalDateTime expiresAt, LocalDateTime createdAt, LocalDateTime updatedAt) {
        static View from(CustodyAdjustmentProposalEntity e) {
            return new View(e.getRequestId(), e.getTier(), e.getAsset(), e.getAmount(),
                    e.getReasonCode() == null ? null : e.getReasonCode().name(),
                    e.getEvidenceRef(), e.getObservedBalance(), e.getLedgerBalance(),
                    e.getBlockHeight(), e.getSnapshotDigest(),
                    e.getStatus() == null ? null : e.getStatus().name(), e.getCreatedBy(),
                    e.getApprover1(), e.getApprover2(), e.getRejectedBy(), e.getRejectReason(),
                    e.getLedgerEntryKey(), e.getExpiresAt(), e.getCreatedAt(), e.getUpdatedAt());
        }
    }

    @Transactional
    public View propose(String requestId, WalletTier tier, BigDecimal amount, ReasonCode reasonCode,
                        String evidenceRef, BigDecimal observedBalance, Long blockHeight,
                        String snapshotDigest, String createdBy) {
        requireEnabled();
        validateRequestId(requestId);
        if (tier == null) {
            throw new IllegalArgumentException("tier is required");
        }
        if (amount == null || amount.signum() == 0) {
            throw new IllegalArgumentException("amount must be non-zero");
        }
        NexAmounts.requireAtMost8Decimals(amount, "amount");
        if (amount.abs().compareTo(maxSingleAmount) > 0) {
            throw new IllegalArgumentException(
                    "amount exceeds max-single-amount: " + maxSingleAmount);
        }
        if (reasonCode == null) {
            throw new IllegalArgumentException("reasonCode is required");
        }
        // 正向调整等于凭空增加账面资金，只允许有外部观察证据的 CHAIN_RECON；
        // 手工/费用/迁移类更正只能写减（负向）。
        if (amount.signum() > 0 && reasonCode != ReasonCode.CHAIN_RECON) {
            throw new IllegalArgumentException(
                    "positive adjustment requires reasonCode=CHAIN_RECON");
        }
        if (evidenceRef == null || evidenceRef.isBlank() || evidenceRef.length() > 256) {
            throw new IllegalArgumentException("evidenceRef is required (max 256 chars)");
        }
        if (snapshotDigest != null && snapshotDigest.length() > 128) {
            throw new IllegalArgumentException("snapshotDigest must be at most 128 chars");
        }
        if (blockHeight != null && blockHeight < 0) {
            throw new IllegalArgumentException("blockHeight must not be negative");
        }
        createdBy = normalizeSubject(createdBy, "createdBy");
        String asset = normalizeAsset(custodyAsset);

        // 幂等短路必须在读取当前余额之前：POSTED 后同 requestId 重试时余额已变化，
        // 不能拿当前余额去重算 CHAIN_RECON delta 而误判 mismatch。
        Optional<CustodyAdjustmentProposalEntity> existing =
                proposalRepository.findById(requestId);
        if (existing.isPresent()) {
            CustodyAdjustmentProposalEntity e = existing.get();
            boolean same = tier.name().equals(e.getTier())
                    && asset.equalsIgnoreCase(e.getAsset())
                    && e.getAmount() != null && e.getAmount().compareTo(amount) == 0
                    && e.getReasonCode() == reasonCode
                    && evidenceRef.equals(e.getEvidenceRef())
                    && Objects.equals(blockHeight, e.getBlockHeight())
                    && Objects.equals(snapshotDigest, e.getSnapshotDigest())
                    && createdBy.equals(e.getCreatedBy())
                    && (observedBalance == null
                        || (e.getObservedBalance() != null
                            && e.getObservedBalance().compareTo(observedBalance) == 0));
            if (!same) {
                throw new CustodyAdjustmentConflictException(
                        "adjustment proposal mismatch for " + requestId);
            }
            return View.from(e);
        }

        BigDecimal ledgerBalance = ledgerService.getBalance(tier.name(), asset);
        if (reasonCode == ReasonCode.CHAIN_RECON && observedBalance == null) {
            throw new IllegalArgumentException(
                    "observedBalance is required for CHAIN_RECON");
        }
        BigDecimal observed = observedBalance == null ? ledgerBalance : observedBalance;
        NexAmounts.requireAtMost8Decimals(observed, "observedBalance");
        if (observed.signum() < 0) {
            throw new IllegalArgumentException("observedBalance must not be negative");
        }
        // 正向调整会把"外部证据"写进账本。至少要求链高度与快照摘要，避免
        // reasonCode 成为唯一准入条件；完整的链上复核仍由观察器阶段承担。
        if (amount.signum() > 0) {
            if (blockHeight == null) {
                throw new IllegalArgumentException(
                        "blockHeight is required for positive CHAIN_RECON adjustment");
            }
            if (snapshotDigest == null || snapshotDigest.isBlank()) {
                throw new IllegalArgumentException(
                        "snapshotDigest is required for positive CHAIN_RECON adjustment");
            }
        }
        if (reasonCode == ReasonCode.CHAIN_RECON
                && observed.subtract(ledgerBalance).compareTo(amount) != 0) {
            throw new IllegalArgumentException(
                    "CHAIN_RECON amount must equal observedBalance - ledgerBalance");
        }

        BigDecimal daily = entryRepository.sumAbsPostedByTypeAndAssetSince(
                org.nexus.walletsvc.entity.CustodyLedgerEntryType.ADJUSTMENT, asset,
                org.nexus.walletsvc.entity.CustodyLedgerStatus.POSTED, dayStart());
        if (daily == null) {
            daily = BigDecimal.ZERO;
        }
        if (daily.add(amount.abs()).compareTo(maxDailyAmount) > 0) {
            throw new IllegalArgumentException("daily adjustment limit would be exceeded");
        }

        CustodyAdjustmentProposalEntity proposal = new CustodyAdjustmentProposalEntity();
        proposal.setRequestId(requestId);
        proposal.setTier(tier.name());
        proposal.setAsset(asset);
        proposal.setAmount(amount);
        proposal.setReasonCode(reasonCode);
        proposal.setEvidenceRef(evidenceRef);
        proposal.setObservedBalance(observed);
        proposal.setLedgerBalance(ledgerBalance);
        proposal.setBlockHeight(blockHeight);
        proposal.setSnapshotDigest(snapshotDigest);
        proposal.setStatus(Status.PROPOSED);
        proposal.setCreatedBy(createdBy);
        proposal.setExpiresAt(LocalDateTime.now().plusSeconds(ttlSeconds));
        try {
            // saveAndFlush 让并发同 requestId 的唯一键冲突在本请求内暴露，
            // 由 409 handler 返回；客户端按同一 requestId 重试会命中幂等短路。
            return View.from(proposalRepository.saveAndFlush(proposal));
        } catch (DataIntegrityViolationException e) {
            log.warn("Concurrent adjustment propose conflicted: requestId={}", requestId);
            throw new CustodyAdjustmentConflictException(
                    "concurrent duplicate requestId; retry with the same requestId");
        }
    }

    /**
     * 审批一次：第一签 PROPOSED→APPROVED；第二签（不同 ADMIN）触发自动过账。
     */
    @Transactional
    public View approve(String requestId, String approver) {
        requireEnabled();
        validateRequestId(requestId);
        approver = normalizeSubject(approver, "approver");
        CustodyAdjustmentProposalEntity proposal = proposalRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "adjustment proposal not found: " + requestId));
        if (proposal.getStatus() == Status.POSTED) {
            return View.from(proposal);
        }
        if (proposal.getStatus() == Status.REJECTED
                || proposal.getStatus() == Status.EXPIRED
                || proposal.getStatus() == Status.STALE) {
            throw new CustodyAdjustmentConflictException(
                    "adjustment proposal is not approvable: " + proposal.getStatus());
        }
        if (proposal.getExpiresAt() != null
                && !proposal.getExpiresAt().isAfter(LocalDateTime.now())) {
            proposal.setStatus(Status.EXPIRED);
            proposalRepository.save(proposal);
            count("expired", "tier", proposal.getTier());
            return View.from(proposal);
        }
        if (approver.equals(proposal.getCreatedBy())) {
            throw new CustodyAdjustmentConflictException(
                    "proposer cannot approve their own adjustment");
        }
        if (proposal.getApprover1() == null) {
            proposal.setApprover1(approver);
            proposal.setStatus(Status.APPROVED);
            return View.from(proposalRepository.save(proposal));
        }
        if (approver.equals(proposal.getApprover1())) {
            throw new CustodyAdjustmentConflictException(
                    "second approver must be different from the first");
        }
        if (proposal.getStatus() != Status.APPROVED) {
            throw new CustodyAdjustmentConflictException(
                    "adjustment proposal is not awaiting second approval: " + proposal.getStatus());
        }

        proposal.setApprover2(approver);
        CustodyLedgerService.AdjustmentResult result = ledgerService.postAdjustment(
                proposal.getRequestId(), proposal.getTier(), proposal.getAsset(),
                proposal.getAmount(), proposal.getLedgerBalance(),
                maxSingleAmount, maxDailyAmount, dayStart(), proposal.getExpiresAt(),
                proposal.getReasonCode().name(), proposal.getEvidenceRef(),
                proposal.getCreatedBy(), approver);
        switch (result) {
            case POSTED:
            case ALREADY_POSTED:
                proposal.setStatus(Status.POSTED);
                proposal.setLedgerEntryKey("ADJUSTMENT:" + proposal.getRequestId());
                proposalRepository.save(proposal);
                if (result == CustodyLedgerService.AdjustmentResult.POSTED) {
                    count("posted", "tier", proposal.getTier(),
                            "reason", proposal.getReasonCode().name());
                }
                log.warn("Custody adjustment posted: requestId={}, tier={}, amount={},"
                                + " proposer={}, approvers={},{}",
                        proposal.getRequestId(), proposal.getTier(), proposal.getAmount(),
                        proposal.getCreatedBy(), proposal.getApprover1(), approver);
                return View.from(proposal);
            case STALE_BALANCE:
                proposal.setStatus(Status.STALE);
                proposalRepository.save(proposal);
                count("stale", "tier", proposal.getTier());
                return View.from(proposal);
            case EXPIRED:
                proposal.setStatus(Status.EXPIRED);
                proposalRepository.save(proposal);
                count("expired", "tier", proposal.getTier());
                return View.from(proposal);
            case SINGLE_LIMIT_EXCEEDED:
                count("limit_exceeded", "limit", "single");
                throw new CustodyAdjustmentConflictException(
                        "amount exceeds current max-single-amount");
            case DAILY_LIMIT_EXCEEDED:
                count("limit_exceeded", "limit", "daily");
                throw new CustodyAdjustmentConflictException(
                        "daily adjustment limit would be exceeded");
            case NEGATIVE_BALANCE:
                count("limit_exceeded", "limit", "negative_balance");
                throw new CustodyAdjustmentConflictException(
                        "adjustment would make tier balance negative");
            default:
                throw new IllegalStateException("unknown adjustment result: " + result);
        }
    }

    @Transactional
    public View reject(String requestId, String rejecter, String reason) {
        requireEnabled();
        validateRequestId(requestId);
        rejecter = normalizeSubject(rejecter, "rejecter");
        CustodyAdjustmentProposalEntity proposal = proposalRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "adjustment proposal not found: " + requestId));
        if (proposal.getStatus() != Status.PROPOSED
                && proposal.getStatus() != Status.APPROVED) {
            throw new CustodyAdjustmentConflictException(
                    "adjustment proposal is not rejectable: " + proposal.getStatus());
        }
        proposal.setStatus(Status.REJECTED);
        proposal.setRejectedBy(rejecter);
        proposal.setRejectReason(reason == null ? null : truncate(reason, 512));
        View view = View.from(proposalRepository.save(proposal));
        count("rejected", "tier", proposal.getTier());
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
        List<CustodyAdjustmentProposalEntity> proposals = status == null
                ? proposalRepository.findTop100ByOrderByCreatedAtDesc()
                : proposalRepository.findTop100ByStatusOrderByCreatedAtAsc(status);
        return proposals.stream().map(View::from).toList();
    }

    /** 将超时未双签的提案标记 EXPIRED（只改状态，不触碰账本）。 */
    @Scheduled(
            fixedDelayString = "${nexus.custody.adjustment.expiry-interval-ms:300000}",
            initialDelayString = "${nexus.custody.adjustment.expiry-initial-delay-ms:120000}")
    public void expireOverdue() {
        if (!enabled) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<CustodyAdjustmentProposalEntity> overdue = proposalRepository
                .findTop100ByStatusInOrderByExpiresAtAsc(List.of(Status.PROPOSED, Status.APPROVED));
        for (CustodyAdjustmentProposalEntity proposal : overdue) {
            if (proposal.getExpiresAt() != null && !proposal.getExpiresAt().isAfter(now)) {
                try {
                    proposal.setStatus(Status.EXPIRED);
                    proposalRepository.save(proposal);
                    count("expired", "tier", proposal.getTier());
                } catch (OptimisticLockingFailureException e) {
                    // 另一副本已过期它，或 approve 刚把它改成 POSTED；跳过本行，
                    // 不让一行冲突中断整批过期。
                    log.warn("Skip expiring adjustment proposal changed concurrently: requestId={}",
                            proposal.getRequestId());
                }
            }
        }
    }

    private void count(String outcome, String... tags) {
        if (meterRegistry != null) {
            meterRegistry.counter("nexus.custody.adjustment." + outcome, tags).increment();
        }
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

    private void requireEnabled() {
        if (!enabled) {
            throw new IllegalStateException("custody adjustment is disabled");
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

    private BigDecimal parsePositive(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("nexus.custody.adjustment." + name + " is required");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment." + name + " is not a number: " + raw);
        }
        if (value.signum() <= 0) {
            throw new IllegalStateException(
                    "nexus.custody.adjustment." + name + " must be positive");
        }
        NexAmounts.requireAtMost8Decimals(value, name);
        return value;
    }

    private static String normalizeAsset(String asset) {
        if (asset == null || asset.isBlank()) {
            throw new IllegalStateException("custody asset is not configured");
        }
        return asset.trim().toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * 日累计的起点必须与账本分录的 postedAt 使用同一时间基准。
     *
     * <p>postAdjustment 写入的 {@code posted_at = LocalDateTime.now()}（JVM 默认时区），
     * 因此这里也用 JVM 默认时区的自然日零点。此前用 {@code LocalDate.now(UTC)} 而
     * postedAt 用本地时间，在非 UTC 部署下会把日窗口整体偏移（最长约 32 小时），
     * 使「日累计上限」的服务端强制语义失真。</p>
     */
    static LocalDateTime dayStart() {
        return LocalDate.now().atStartOfDay();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
