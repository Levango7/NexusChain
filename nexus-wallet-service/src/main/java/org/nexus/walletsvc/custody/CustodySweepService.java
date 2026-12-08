package org.nexus.walletsvc.custody;

import org.nexus.walletsvc.entity.CustodySweepIntentEntity;
import org.nexus.walletsvc.repository.CustodySweepIntentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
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
                            LocalDateTime updatedAt) {
        static SweepView from(CustodySweepIntentEntity entity) {
            return new SweepView(entity.getRequestId(),
                    entity.getStatus() == null ? null : entity.getStatus().name(),
                    entity.getColdAddress(), entity.getAmount(), entity.getAsset(),
                    entity.getChainTxHash(), entity.getReason(), entity.getUpdatedAt());
        }
    }

    /**
     * 发起/重试一次手工归集（同一 requestId 幂等）。
     *
     * @throws CustodyTransferUnverifiedException 链上结果不明（分录保持 POSTED）
     */
    public SweepView sweep(String requestId, String coldAddress, BigDecimal amount) {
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

        CustodySweepIntentEntity intent = begin(requestId, coldAddress, amount);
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
            posted = postLedger(requestId, amount);
        } catch (RuntimeException e) {
            // 抢占后、记账前失败：没有链上调用，也没有分录；把意图落 FAILED 避免永久 EXECUTING。
            try {
                markFailed(requestId, "ledger posting failed: " + e.getMessage(), false);
            } catch (RuntimeException markFailure) {
                e.addSuppressed(markFailure);
                log.error("CRITICAL: sweep ledger posting failed and FAILED marking also failed;"
                        + " intent stays EXECUTING without ledger legs: requestId={}",
                        requestId, markFailure);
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
        if (posted == CustodyLedgerService.SweepResult.ALREADY_POSTED) {
            // 账本腿已存在但意图从未被 claimed：数据不一致，不广播、不冲正，交人工。
            markUnverified(requestId,
                    "ledger sweep legs already posted without a claimed intent;"
                            + " refusing to broadcast, manual reconciliation required");
            throw new IllegalStateException(
                    "sweep ledger legs already posted for " + requestId
                            + " without a claimed intent; manual reconciliation required");
        }

        String txHash;
        try {
            txHash = custodyService.executeSweepOnChain(coldAddress, amount, requestId);
        } catch (CustodyTransferUnverifiedException e) {
            markUnverified(requestId, e.getMessage());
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
            complete(requestId, txHash);
            return SweepView.from(load(requestId));
        } catch (RuntimeException completionFailure) {
            try {
                markUnverified(requestId,
                        "on-chain succeeded but completion write failed: "
                                + completionFailure.getMessage()
                                + "; txHash=" + txHash);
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

    private void validate(String requestId, String coldAddress, BigDecimal amount) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
            throw new IllegalArgumentException("requestId is required (max 64 chars)");
        }
        if (coldAddress == null || coldAddress.isBlank()) {
            throw new IllegalArgumentException("cold wallet address is required");
        }
        // fail-closed：地址格式错会在链上调用前拒绝，避免「先记账→必败广播→冲正」。
        if (org.nexus.sdk.wallet.WalletUtils.verifyAddress(coldAddress) != 0) {
            throw new IllegalArgumentException(
                    "cold wallet address is not a valid base58 NEX address");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
    }

    private CustodySweepIntentEntity begin(String requestId, String coldAddress, BigDecimal amount) {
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
            intent.setStatus(CustodySweepIntentEntity.SweepStatus.PENDING);
            return intentRepository.save(intent);
        });
    }

    private CustodyLedgerService.SweepResult postLedger(String requestId, BigDecimal amount) {
        BigDecimal coldCap = custodyPolicy == null ? null : custodyPolicy.getColdWalletCap();
        return inNewTransaction(() ->
                ledgerService.postHotToColdSweep(requestId, amount, custodyAsset, coldCap));
    }

    private void complete(String requestId, String txHash) {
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

    private void markUnverified(String requestId, String reason) {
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
                ledgerService.reverseHotToColdSweep(requestId, reason);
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
        if (value == null) {
            return null;
        }
        return value.length() <= 1024 ? value : value.substring(0, 1024);
    }
}
