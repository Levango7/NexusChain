package org.nexus.walletsvc.custody;

import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.sdk.wallet.TxUtils;
import org.nexus.walletsvc.entity.CustodySweepIntentEntity;
import org.nexus.walletsvc.repository.CustodySweepIntentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 手工 HOT→COLD 归集（D Phase 1b v1）。
 *
 * <p>只做<b>人工/运维发起</b>的归集：自动再平衡仍因 cold→hot 冷签名缺失而禁用，
 * 不提供定时归集。调用方必须提供稳定的 {@code requestId}（幂等键）：</p>
 * <ul>
 *   <li>PENDING → 抢占 EXECUTING → <b>先过账两腿分录</b>（HOT- / COLD+）→ 链上广播；</li>
 *   <li>链上成功 → COMPLETED + 回填 txHash；</li>
 *   <li>确定失败 → 两腿分录 REVERSED + 余额恢复 → FAILED；</li>
 *   <li>结果不明（{@link CustodyTransferUnverifiedException}）→ 分录保持 POSTED（按可能已出）
 *       → UNVERIFIED，交人工核对；</li>
 *   <li>同一 requestId 的重复调用：COMPLETED/FAILED/UNVERIFIED/EXECUTING 都直接返回当前
 *       状态，绝不二次广播；新的归集必须换新 requestId。</li>
 * </ul>
 *
 * <p><b>崩溃窗口</b>：EXECUTING + 两腿分录 POSTED 但未回填哈希，可能是「已广播但结果丢失」
 * 或「记账后、广播前崩溃」。v1 不自动恢复——由
 * {@code GET /custody/sweeps/anomalies} 暴露，人工按链上/`custody_transfer_pending` 核对；
 * 不允许自动重试，因为无法证明上次未广播。</p>
 *
 * <p>本服务只允许在无外层事务时调用（网络调用不能包在事务里）。</p>
 */
@Service
public class CustodySweepService {

    private static final Logger log = LoggerFactory.getLogger(CustodySweepService.class);

    public static final int MAX_ANOMALIES = 100;

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset = "NEX";

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    /**
     * 冷钱包上限的显式配置（CustodyPolicy 未装配/未配置 cap 时的兜底）。
     * 两者都没有时 sweep 直接 fail-closed，不再静默跳过 cap 闸门。
     */
    @Value("${nexus.custody.cold-wallet-cap:}")
    private String coldCapText = "";

    private final CustodySweepIntentRepository intentRepository;
    private final CustodyLedgerService ledgerService;
    private final DefaultCustodyService custodyService;
    private final PlatformTransactionManager transactionManager;
    private final CustodyPolicy custodyPolicy;

    public CustodySweepService(CustodySweepIntentRepository intentRepository,
                               CustodyLedgerService ledgerService,
                               DefaultCustodyService custodyService,
                               PlatformTransactionManager transactionManager,
                               ObjectProvider<CustodyPolicy> custodyPolicyProvider) {
        this.intentRepository = intentRepository;
        this.ledgerService = ledgerService;
        this.custodyService = custodyService;
        this.transactionManager = transactionManager;
        this.custodyPolicy = custodyPolicyProvider.getIfAvailable();
    }

    /** 当前归集视图（只读）。 */
    public record SweepView(String requestId,
                            String status,
                            String coldAddress,
                            BigDecimal amount,
                            String asset,
                            String chainTxHash,
                            String reason,
                            String createdBy,
                            LocalDateTime updatedAt) {
        static SweepView from(CustodySweepIntentEntity entity) {
            return new SweepView(entity.getRequestId(),
                    entity.getStatus() == null ? null : entity.getStatus().name(),
                    entity.getColdAddress(), entity.getAmount(), entity.getAsset(),
                    entity.getChainTxHash(), entity.getReason(), entity.getCreatedBy(),
                    entity.getUpdatedAt());
        }
    }

    /**
     * 发起/重试一次手工归集（同一 requestId 幂等）。
     *
     * @throws CustodyTransferUnverifiedException 链上结果不明（分录保持 POSTED）
     */
    public SweepView sweep(String requestId, String coldAddress, BigDecimal amount) {
        return sweep(requestId, coldAddress, amount, "wallet-service");
    }

    /**
     * @param createdBy 发起人标识（审计；controller 传 JWT subject）
     */
    public SweepView sweep(String requestId, String coldAddress, BigDecimal amount,
                           String createdBy) {
        return sweep(requestId, coldAddress, amount, createdBy, null, null);
    }

    /**
     * 自动归集版本：额外携带目标阈值/运营 floor，由账本在 HOT 行锁下复检，
     * 防止锁外计算 amount 与锁内余额不一致时压穿阈值或 floor。
     *
     * @param hotTarget 过账后 HOT 不得低于该值；null = 不校验（手工归集）
     * @param hotFloor  过账后 HOT 不得低于该值；null = 不校验
     */
    public SweepView sweep(String requestId, String coldAddress, BigDecimal amount,
                           String createdBy, BigDecimal hotTarget, BigDecimal hotFloor) {
        if (!ledgerMode) {
            throw new IllegalStateException(
                    "custody sweep requires nexus.custody.ledger-mode=true");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "custody sweep must run outside any transaction: the on-chain call"
                            + " must not hold database locks");
        }
        validate(requestId, coldAddress, amount);
        BigDecimal coldCap = resolveColdCap();
        BigDecimal fee = TxUtils.transferFeeNex();

        CustodySweepIntentEntity intent =
                beginWithRetry(requestId, coldAddress, amount, createdBy);
        switch (intent.getStatus()) {
            case COMPLETED:
            case FAILED:
            case UNVERIFIED:
            case EXECUTING:
                return SweepView.from(intent);
            case PENDING:
                break;
            default:
                throw new IllegalStateException("unknown sweep status: " + intent.getStatus());
        }

        int claimed = intentRepository.claimExecution(requestId,
                CustodySweepIntentEntity.SweepStatus.PENDING,
                CustodySweepIntentEntity.SweepStatus.EXECUTING,
                LocalDateTime.now());
        if (claimed != 1) {
            return SweepView.from(load(requestId));
        }

        CustodyLedgerService.SweepResult posted;
        try {
            posted = postLedger(requestId, amount, coldCap, hotTarget, hotFloor, fee);
        } catch (RuntimeException e) {
            // 抢占后、记账失败：提交结果可能歧义（COMMIT 异常时分录可能已成功），
            // 因此必须 reverse=true：无分录时 reverse 安全返回 NOT_FOUND；
            // 有分录时正确冲正；冲正也失败则保留 EXECUTING 由 anomalies 暴露。
            try {
                markFailed(requestId, "ledger posting failed: " + e.getMessage(), true);
            } catch (RuntimeException markFailure) {
                e.addSuppressed(markFailure);
                log.error("CRITICAL: sweep ledger posting failed and rollback marking also failed;"
                        + " intent stays EXECUTING: requestId={}", requestId, markFailure);
            }
            throw e;
        }
        if (posted == CustodyLedgerService.SweepResult.INSUFFICIENT_BALANCE) {
            markFailed(requestId, "insufficient HOT balance", false);
            return SweepView.from(load(requestId));
        }
        if (posted == CustodyLedgerService.SweepResult.COLD_CAP_EXCEEDED) {
            markFailed(requestId, "cold wallet cap exceeded", false);
            return SweepView.from(load(requestId));
        }
        if (posted == CustodyLedgerService.SweepResult.HOT_TARGET_NOT_EXCEEDED) {
            markFailed(requestId,
                    "HOT balance is no longer above the auto-sweep threshold under lock", false);
            return SweepView.from(load(requestId));
        }
        if (posted == CustodyLedgerService.SweepResult.HOT_MARGIN_INSUFFICIENT) {
            markFailed(requestId,
                    "sweep amount would breach the auto-sweep threshold or hot-wallet floor"
                            + " under lock", false);
            return SweepView.from(load(requestId));
        }
        if (posted == CustodyLedgerService.SweepResult.ALREADY_POSTED) {
            // 账本腿已存在但意图从未被 claimed：数据不一致，不广播、不冲正，交人工。
            markUnverified(requestId,
                    "ledger sweep legs already posted without a claimed intent;"
                            + " refusing to broadcast, manual reconciliation required", null);
            throw new IllegalStateException(
                    "sweep ledger legs already posted for " + requestId
                            + " without a claimed intent; manual reconciliation required");
        }

        String txHash;
        try {
            txHash = custodyService.executeSweepOnChain(coldAddress, amount, requestId);
        } catch (CustodyTransferAwaitingApprovalException e) {
            // 审批仍 OPEN：不能冲正（批准后会真的转账）。两腿保持 POSTED，转 UNVERIFIED，
            // 由 anomalies 暴露 approvalId；人工必须驳回或按审批结果处置。
            try {
                markUnverified(requestId,
                        "signing approval still open: approvalId=" + e.getApprovalId()
                                + "; do not retry, reject or reconcile the approval", null);
            } catch (RuntimeException markFailure) {
                e.addSuppressed(markFailure);
            }
            throw e;
        } catch (CustodyTransferUnverifiedException e) {
            try {
                markUnverified(requestId, e.getMessage(), null);
            } catch (RuntimeException markFailure) {
                e.addSuppressed(markFailure);
            }
            throw e;
        } catch (RuntimeException e) {
            try {
                markFailed(requestId, e.getMessage(), true);
            } catch (RuntimeException reverseFailure) {
                e.addSuppressed(reverseFailure);
                log.error("CRITICAL: sweep on-chain failed and ledger reversal also failed;"
                                + " entries remain POSTED and intent stays EXECUTING: requestId={}",
                        requestId, reverseFailure);
            }
            throw e;
        }

        // 链上已成功：此后的本地失败只能落 UNVERIFIED，绝不能冲正账本
        // （链上资金已从 HOT 转到 COLD，冲正会让账本方向与链上相反）。
        try {
            complete(requestId, txHash, fee);
            return SweepView.from(load(requestId));
        } catch (RuntimeException completionFailure) {
            try {
                markUnverified(requestId,
                        "on-chain succeeded but completion write failed: "
                                + completionFailure.getMessage(), txHash);
            } catch (RuntimeException markFailure) {
                completionFailure.addSuppressed(markFailure);
                log.error("CRITICAL: sweep on-chain succeeded but both completion and"
                                + " UNVERIFIED marking failed; intent stays EXECUTING:"
                                + " requestId={}, txHash={}", requestId, txHash, markFailure);
            }
            throw completionFailure;
        }
    }

    /** 按 requestId 查询状态（只读）。 */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Optional<SweepView> get(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return Optional.empty();
        }
        return intentRepository.findById(requestId).map(SweepView::from);
    }

    /** 需要人工核对的归集（EXECUTING/UNVERIFIED，最旧优先，最多 100）。 */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public List<SweepView> listAnomalies() {
        return intentRepository.findAnomalies(
                        List.of(CustodySweepIntentEntity.SweepStatus.EXECUTING,
                                CustodySweepIntentEntity.SweepStatus.UNVERIFIED),
                        PageRequest.of(0, MAX_ANOMALIES))
                .stream().map(SweepView::from).toList();
    }

    /**
     * 只读巡检：P0 前已 COMPLETED 的归集只有两腿分录、没有 SWEEP_FEE。
     *
     * <p>这类行不会出现在 EXECUTING/UNVERIFIED 的 anomalies 视图里，也不会被自动补记
     * （历史手续费可能已变化，自动补记不安全）。这里只持续告警，交人工按链上回执处理。</p>
     */
    @Scheduled(
            fixedDelayString = "${nexus.custody.sweep-fee-check-interval-ms:300000}",
            initialDelayString = "${nexus.custody.sweep-fee-check-initial-delay-ms:120000}")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public void detectCompletedSweepsMissingFee() {
        List<String> missing = intentRepository
                .findTop100ByStatusOrderByUpdatedAtAsc(
                        CustodySweepIntentEntity.SweepStatus.COMPLETED)
                .stream()
                .map(CustodySweepIntentEntity::getRequestId)
                .filter(ledgerService::hasPostedSweepPair)
                .filter(id -> !ledgerService.hasPostedEntry("SWEEP_FEE:" + id))
                .toList();
        if (!missing.isEmpty()) {
            log.error("CRITICAL: {} COMPLETED sweep(s) have no SWEEP_FEE entry;"
                            + " historical fee requires manual reconciliation. firstRequestId={}",
                    missing.size(), missing.get(0));
        }
    }

    private void validate(String requestId, String coldAddress, BigDecimal amount) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
            throw new IllegalArgumentException("requestId is required (max 64 chars)");
        }
        if (!requestId.equals(requestId.trim())) {
            throw new IllegalArgumentException(
                    "requestId must not contain leading/trailing whitespace");
        }
        if (!requestId.matches("[A-Za-z0-9._:-]+")) {
            throw new IllegalArgumentException(
                    "requestId may only contain A-Z a-z 0-9 . _ : -");
        }
        if (coldAddress == null || coldAddress.isBlank()) {
            throw new IllegalArgumentException("cold wallet address is required");
        }
        // fail-closed：地址格式错会在链上调用前拒绝，避免「先记账→必败广播→冲正」。
        if (org.nexus.sdk.wallet.WalletUtils.verifyAddress(coldAddress) != 0) {
            throw new IllegalArgumentException(
                    "cold wallet address is not a valid base58 NEX address");
        }
        // 防御性：若策略里配置了冷钱包地址，手工归集不得转去别的地址。
        if (custodyPolicy != null && custodyPolicy.getColdWalletAddress() != null
                && !custodyPolicy.getColdWalletAddress().isBlank()
                && !custodyPolicy.getColdWalletAddress().equals(coldAddress)) {
            throw new IllegalArgumentException(
                    "cold address must match the configured custody coldWalletAddress");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        // NEX 最多 8 位小数，且整数位必须落在 DECIMAL(36,18) 范围内。
        NexAmounts.requireAtMost8Decimals(amount, "amount");
    }

    /**
     * 并发同 requestId 首次创建时，两个事务都可能看不到行并尝试 INSERT。
     * 唯一键会拒绝后提交者；这里短重试，第二次能看到已提交的意图，从而走幂等短路。
     */
    private CustodySweepIntentEntity beginWithRetry(String requestId, String coldAddress,
                                                    BigDecimal amount, String createdBy) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                return begin(requestId, coldAddress, amount, createdBy);
            } catch (RuntimeException e) {
                if (!isUniqueViolation(e)) {
                    throw e;
                }
                last = e;
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }

    private static boolean isUniqueViolation(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof org.springframework.dao.DataIntegrityViolationException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null
                    && (message.contains("Unique index")
                    || message.contains("Duplicate entry")
                    || message.contains("PRIMARY_KEY"))) {
                return true;
            }
        }
        return false;
    }

    private CustodySweepIntentEntity begin(String requestId, String coldAddress, BigDecimal amount,
                                           String createdBy) {
        return inNewTransaction(() -> {
            Optional<CustodySweepIntentEntity> existing =
                    intentRepository.findForUpdate(requestId);
            if (existing.isPresent()) {
                CustodySweepIntentEntity intent = existing.get();
                if (!coldAddress.equals(intent.getColdAddress())
                        || intent.getAmount() == null
                        || intent.getAmount().compareTo(amount) != 0
                        || !custodyAsset.equalsIgnoreCase(intent.getAsset())) {
                    throw new IllegalStateException(
                            "sweep intent mismatch for " + requestId
                                    + ": existing=" + intent.getAmount() + " "
                                    + intent.getAsset() + " -> " + intent.getColdAddress());
                }
                return intent;
            }
            CustodySweepIntentEntity intent = new CustodySweepIntentEntity();
            intent.setRequestId(requestId);
            intent.setColdAddress(coldAddress);
            intent.setAmount(amount);
            intent.setAsset(custodyAsset);
            intent.setCreatedBy(createdBy == null || createdBy.isBlank()
                    ? "wallet-service" : createdBy.trim());
            intent.setStatus(CustodySweepIntentEntity.SweepStatus.PENDING);
            return intentRepository.save(intent);
        });
    }

    /** protected：测试子类可注入失败，验证「不过账→不广播」分支。 */
    protected CustodyLedgerService.SweepResult postLedger(String requestId, BigDecimal amount,
                                                         BigDecimal coldCap,
                                                         BigDecimal hotTarget,
                                                         BigDecimal hotFloor,
                                                         BigDecimal fee) {
        return inNewTransaction(() ->
                ledgerService.postHotToColdSweep(requestId, amount, custodyAsset, coldCap,
                        hotTarget, hotFloor, fee));
    }

    /**
     * cap 必须显式配置（策略或 nexus.custody.cold-wallet-cap），否则拒绝归集。
     * 旧实现 cap=null 时静默跳过，等于把声明的风控闸门关掉。
     */
    private BigDecimal resolveColdCap() {
        BigDecimal policyCap = custodyPolicy == null ? null : custodyPolicy.getColdWalletCap();
        if (policyCap != null) {
            return policyCap;
        }
        if (coldCapText != null && !coldCapText.isBlank()) {
            try {
                return new BigDecimal(coldCapText.trim());
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "invalid nexus.custody.cold-wallet-cap: " + coldCapText);
            }
        }
        throw new IllegalStateException(
                "cold wallet cap is not configured: set nexus.custody.cold-wallet-cap"
                        + " (or CustodyPolicy.coldWalletCap); refusing manual sweep (fail-closed)");
    }

    /** protected：测试子类可注入失败，验证「链上成功但落库失败→UNVERIFIED」分支。 */
    protected void complete(String requestId, String txHash, BigDecimal fee) {
        inNewTransaction(() -> {
            CustodySweepIntentEntity intent = intentRepository.findForUpdate(requestId)
                    .orElseThrow(() -> new IllegalStateException(
                            "sweep intent disappeared: " + requestId));
            if (intent.getStatus() == CustodySweepIntentEntity.SweepStatus.COMPLETED) {
                return null;
            }
            if (intent.getStatus() != CustodySweepIntentEntity.SweepStatus.EXECUTING) {
                throw new IllegalStateException(
                        "sweep is not EXECUTING: " + intent.getStatus());
            }
            if (!ledgerService.hasPostedSweepPair(requestId, fee)) {
                throw new IllegalStateException(
                        "sweep ledger legs (or fee) are missing or not POSTED;"
                                + " refusing to mark COMPLETED: " + requestId);
            }
            ledgerService.attachSweepTxHash(requestId, txHash);
            intent.setStatus(CustodySweepIntentEntity.SweepStatus.COMPLETED);
            intent.setChainTxHash(txHash);
            intent.setReason(null);
            intent.setUpdatedAt(LocalDateTime.now());
            intentRepository.save(intent);
            log.info("Custody sweep completed: requestId={}, txHash={}", requestId, txHash);
            return null;
        });
    }

    private void markUnverified(String requestId, String reason, String knownTxHash) {
        inNewTransaction(() -> {
            CustodySweepIntentEntity intent = intentRepository.findForUpdate(requestId)
                    .orElseThrow(() -> new IllegalStateException(
                            "sweep intent disappeared: " + requestId));
            if (intent.getStatus() == CustodySweepIntentEntity.SweepStatus.COMPLETED) {
                return null;
            }
            if (intent.getStatus() != CustodySweepIntentEntity.SweepStatus.EXECUTING) {
                throw new IllegalStateException(
                        "sweep is not EXECUTING: " + intent.getStatus());
            }
            intent.setStatus(CustodySweepIntentEntity.SweepStatus.UNVERIFIED);
            intent.setReason(truncate(reason));
            if (knownTxHash != null && !knownTxHash.isBlank()) {
                intent.setChainTxHash(knownTxHash);
            }
            intent.setUpdatedAt(LocalDateTime.now());
            intentRepository.save(intent);
            log.error("CRITICAL: custody sweep unverified; ledger legs remain POSTED:"
                    + " requestId={}, reason={}", requestId, reason);
            return null;
        });
    }

    /**
     * @param reverseLedger true = 链上可能已调用过，确定失败后必须冲正账本两腿；
     *                      false = 尚未广播（余额不足/cap），只改状态
     */
    private void markFailed(String requestId, String reason, boolean reverseLedger) {
        inNewTransaction(() -> {
            CustodySweepIntentEntity intent = intentRepository.findForUpdate(requestId)
                    .orElseThrow(() -> new IllegalStateException(
                            "sweep intent disappeared: " + requestId));
            if (intent.getStatus() == CustodySweepIntentEntity.SweepStatus.FAILED
                    || intent.getStatus() == CustodySweepIntentEntity.SweepStatus.COMPLETED) {
                return null;
            }
            if (intent.getStatus() != CustodySweepIntentEntity.SweepStatus.EXECUTING) {
                throw new IllegalStateException(
                        "sweep is not EXECUTING: " + intent.getStatus());
            }
            if (reverseLedger) {
                // ledger.reason 列 512；先截断，避免超长错误文本让冲正事务整体回滚。
                ledgerService.reverseHotToColdSweep(requestId, truncate(reason, 512));
            }
            intent.setStatus(CustodySweepIntentEntity.SweepStatus.FAILED);
            intent.setReason(truncate(reason));
            intent.setUpdatedAt(LocalDateTime.now());
            intentRepository.save(intent);
            log.warn("Custody sweep failed: requestId={}, reversedLedger={}, reason={}",
                    requestId, reverseLedger, reason);
            return null;
        });
    }

    private CustodySweepIntentEntity load(String requestId) {
        return intentRepository.findById(requestId)
                .orElseThrow(() -> new IllegalStateException(
                        "sweep intent disappeared: " + requestId));
    }

    private <T> T inNewTransaction(Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> work.get());
    }

    private static String truncate(String value) {
        return truncate(value, 1024);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
