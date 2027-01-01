package org.nexus.gateway.orchestration.connectors;

import org.nexus.gateway.approval.SigningApprovalExecutionService;
import org.nexus.gateway.approval.SigningOutcome;
import org.nexus.gateway.approval.SigningTransfers;
import org.nexus.gateway.client.ConsortiumRpcClient;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.connector.*;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.settlement.ConsortiumFinalityPolicy;
import org.nexus.gateway.orchestration.settlement.FinalityPolicy;
import org.nexus.gateway.orchestration.settlement.FinalityService;
import org.nexus.gateway.model.FinalityStatus;
import org.nexus.gateway.model.SubmissionStatus;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Consortium Connector - settles payments on the NexusChain consortium sidechain.
 *
 * <p>Mirrors {@link ChainConnector} but targets the PoA permissioned consortium
 * chain ({@code nexus-consortium}) instead of the public core mainnet. The
 * consortium chain is preferred for small-amount / high-frequency payments due
 * to its faster finality (PoA block interval ~30s vs PoW + 12 confirmations
 * on core).</p>
 *
 * <p>Per the documented architecture ("Gateway 不直接构造链上交易，而是复用
 * nexus-exchange-wallet 模块的转账构造与签名链路"), this connector does NOT
 * build or sign transactions itself. It delegates settlement to the signing
 * service's signing endpoint (Feign 调用 nexus-signing-service），由签名服务
 * 构造、签名（使用服务端 keystore）并广播交易。地址转换委托给钱包管理服务
 * （Feign 调用 nexus-wallet-service）。The gateway only polls confirmation via
 * the consortium RPC client.</p>
 *
 * <p>Price oracle integration: non-NEX amounts must be converted through an
 * {@link OraclePriceAdapter}; if conversion is unavailable or fails, the
 * connector refuses the payment instead of treating e.g. 100 USD as 100 NEX.</p>
 *
 * <p>Phase 1 任务 #55：原注入 {@code ExchangeWalletClient} 兼容委托层，改为直接
 * 注入 {@link SigningServiceFeignClient}（签名类操作）+ {@link WalletMgmtFeignClient}
 * （地址类操作），通过 Nacos 服务发现 + OpenFeign 声明式调用独立部署的微服务。</p>
 */
@Component
public class ConsortiumConnector implements PaymentConnector, RefundStatusQuery, KeyedRefundConnector {

    private static final Logger log = LoggerFactory.getLogger(ConsortiumConnector.class);

    private final ConsortiumRpcClient consortiumRpc;
    /** 签名服务 Feign 客户端：签名 + 广播（涉及私钥的操作） */
    private final SigningServiceFeignClient signingServiceClient;
    /** 钱包管理服务 Feign 客户端：地址转公钥哈希等（不涉及私钥的操作） */
    private final WalletMgmtFeignClient walletMgmtClient;
    private final GatewayConfig gatewayConfig;

    /** 可选依赖：nexus-oracle 价格适配器，用于法币→链上币换算。未装配时为 null。 */
    private final OraclePriceAdapter oraclePriceAdapter;

    /** 缓存的最终性策略实例，避免每次 queryPayment 轮询时重复创建。 */
    private final ConsortiumFinalityPolicy finalityPolicy;

    private final Map<String, PaymentStatus> pendingPayments = new ConcurrentHashMap<>();
    private final Map<String, String> txHashMap = new ConcurrentHashMap<>();
    /** payee (merchant) pubkeyHash per connectorPaymentId, for confirmation/refund. */
    private final Map<String, String> payeeHashMap = new ConcurrentHashMap<>();
    /** payer pubkeyHash per connectorPaymentId, preferred refund target. */
    private final Map<String, String> payerHashMap = new ConcurrentHashMap<>();
    /** 审批执行链接的 requestKey per connectorPaymentId（待审批时用于状态轮询推进）。 */
    private final Map<String, String> approvalRequestKeys = new ConcurrentHashMap<>();

    /** 大额签名审批执行服务；未装配时退化为直接签名（2001 将 fail-closed）。 */
    private SigningApprovalExecutionService approvalExecutionService;
    private OrchestratedPaymentRepository paymentRepository;

    @Autowired(required = false)
    public void setApprovalExecutionService(SigningApprovalExecutionService approvalExecutionService) {
        this.approvalExecutionService = approvalExecutionService;
    }

    @Autowired(required = false)
    public void setPaymentRepository(OrchestratedPaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    /**
     * 主构造函数：Spring 装配时使用，注入可选的 {@link OraclePriceAdapter}。
     *
     * @param consortiumRpc         consortium 链 RPC 客户端
     * @param signingServiceClient  签名服务 Feign 客户端
     * @param walletMgmtClient      钱包管理服务 Feign 客户端
     * @param gatewayConfig         网关配置
     * @param oraclePriceAdapter    价格预言机适配器（可选，可为 null）
     */
    @Autowired
    public ConsortiumConnector(ConsortiumRpcClient consortiumRpc,
                               SigningServiceFeignClient signingServiceClient,
                               WalletMgmtFeignClient walletMgmtClient,
                               GatewayConfig gatewayConfig,
                               @Autowired(required = false) OraclePriceAdapter oraclePriceAdapter) {
        this.consortiumRpc = consortiumRpc;
        this.signingServiceClient = signingServiceClient;
        this.walletMgmtClient = walletMgmtClient;
        this.gatewayConfig = gatewayConfig;
        this.oraclePriceAdapter = oraclePriceAdapter;
        this.finalityPolicy = new ConsortiumFinalityPolicy(consortiumRpc);
    }
    public ConsortiumConnector(ConsortiumRpcClient consortiumRpc,
                               SigningServiceFeignClient signingServiceClient,
                               WalletMgmtFeignClient walletMgmtClient,
                               GatewayConfig gatewayConfig) {
        this(consortiumRpc, signingServiceClient, walletMgmtClient, gatewayConfig, null);
    }

    @Override
    public String getId() { return "consortium"; }

    @Override
    public String getType() { return "consortium"; }

    @Override
    public String getDisplayName() { return "NexusChain Consortium Sidechain Settlement"; }

    @Override
    public boolean isActive() { return true; }

    @Override
    public ConnectorPaymentResult createPayment(ConnectorPaymentRequest request) {
        try {
            String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();
            if (platformPubkey == null || platformPubkey.isBlank()) {
                return ConnectorPaymentResult.fail("exchange-wallet platform pubkey not configured",
                        FailureKind.CONFIG);
            }
            String toPubkeyHash = WalletUtils.addressToPubkeyHash(request.getPayeeAddress());
            if (toPubkeyHash == null) {
                return ConnectorPaymentResult.fail("invalid payee address: " + request.getPayeeAddress(),
                        FailureKind.DECLINE);
            }

            // Fiat -> NEX conversion must succeed; never treat 100 USD as 100 NEX.
            BigDecimal settlementAmount = resolveChainAmount(request);
            if (settlementAmount == null) {
                return ConnectorPaymentResult.fail("cannot convert " + request.getCurrency()
                        + " to NEX: price oracle unavailable or conversion failed", FailureKind.DECLINE);
            }

            String connectorId = "consortium_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            // 业务请求标识优先用编排支付 ID，保证同一笔支付重试时复用同一审批请求
            String requestKey = SigningTransfers.requestKey("CONSORTIUM", request.getPaymentId(), connectorId);
            SigningOutcome outcome = SigningTransfers.signOrAwait(approvalExecutionService,
                    signingServiceClient, requestKey, "CONSORTIUM",
                    platformPubkey, toPubkeyHash, settlementAmount, "NEX");

            if (outcome.requiresManualVerification() || outcome.isAwaiting()) {
                // 待审批：钱未出账；结果不可核对：钱可能已出账。两种都不能记 FAILED，
                // 业务侧统一保持 PROCESSING（前者由 queryPayment 推进，后者等人工核对）
                pendingPayments.put(connectorId, PaymentStatus.PROCESSING);
                payeeHashMap.put(connectorId, toPubkeyHash);
                putPayerHash(connectorId, request.getPayerAddress());
                approvalRequestKeys.put(connectorId, requestKey);
                if (outcome.requiresManualVerification()) {
                    log.error("Consortium payment execution unverified (manual verification required): "
                            + "connectorId={}, requestKey={}", connectorId, requestKey);
                } else {
                    log.info("Consortium payment awaiting approval: connectorId={}, approvalId={}, amount={}",
                            connectorId, outcome.approvalId(), settlementAmount);
                }
                return ConnectorPaymentResult.ok(connectorId, PaymentStatus.PROCESSING)
                        .withSubmissionStatus(SubmissionStatus.SIGNING);
            }
            if (!outcome.isExecuted() || outcome.txHash() == null) {
                return ConnectorPaymentResult.fail("exchange-wallet signing failed: " + outcome.error(),
                        outcome.isFailed() ? FailureKind.DECLINE : FailureKind.UNKNOWN);
            }

            String txHash = outcome.txHash();
            pendingPayments.put(connectorId, PaymentStatus.PROCESSING);
            payeeHashMap.put(connectorId, toPubkeyHash);
            putPayerHash(connectorId, request.getPayerAddress());
            txHashMap.put(connectorId, txHash);
            log.info("Consortium payment submitted (delegated to exchange-wallet): {} -> txHash={}", connectorId, txHash);
            return ConnectorPaymentResult.ok(connectorId, PaymentStatus.PROCESSING, txHash);
        } catch (RuntimeException e) {
            log.error("Consortium payment failed: {}", e.getMessage());
            return ConnectorPaymentResult.fail("Consortium settlement error: " + e.getMessage(),
                    ConnectorFailureClassifier.classify(e));
        }
    }

    private void putPayerHash(String connectorId, String payerAddress) {
        String payerHash = WalletUtils.addressToPubkeyHash(payerAddress);
        if (payerHash != null) {
            payerHashMap.put(connectorId, payerHash);
        }
    }

    /**
     * 解析链上币结算金额。
     *
     * <p>当 {@link OraclePriceAdapter} 可用且请求币种非链上本币（NEX）时，
     * 用法币金额÷oracle 价格换算链上币金额；oracle 缺失/失败返回 null，调用方 fail-closed。</p>
     *
     * @param request 支付请求
     * @return 链上币结算金额；无法换算时为 null
     */
    private BigDecimal resolveChainAmount(ConnectorPaymentRequest request) {
        BigDecimal fiatAmount = BigDecimal.valueOf(request.getAmount());
        String currency = request.getCurrency();
        if (currency == null || currency.isBlank() || "NEX".equalsIgnoreCase(currency)) {
            return fiatAmount;
        }
        if (oraclePriceAdapter != null) {
            BigDecimal converted = oraclePriceAdapter.convertToChainAmount(fiatAmount, "NEX");
            if (converted != null && converted.compareTo(BigDecimal.ZERO) > 0) {
                log.info("Fiat->chain amount converted via oracle (consortium): fiat={} {} -> chain={} NEX",
                        fiatAmount, currency, converted);
                return converted;
            }
        }
        log.warn("Oracle conversion unavailable for {} {}; refusing to submit raw fiat amount as NEX",
                fiatAmount, currency);
        return null;
    }

    @Override
    public PaymentStatus queryPayment(String connectorPaymentId) {
        if (!pendingPayments.containsKey(connectorPaymentId)) {
            hydrateFromPersistentPayment(connectorPaymentId);
        }
        PaymentStatus cached = pendingPayments.get(connectorPaymentId);
        if (cached == null) return PaymentStatus.FAILED;
        if (cached != PaymentStatus.PROCESSING) return cached;

        // Poll consortium chain for confirmation via FinalityPolicy
        String txHash = txHashMap.get(connectorPaymentId);
        if (txHash == null) {
            SigningOutcome outcome = advanceApproval(connectorPaymentId);
            if (outcome != null) {
                if (outcome.isFailed()) {
                    pendingPayments.put(connectorPaymentId, PaymentStatus.FAILED);
                    log.error("Consortium payment approval leg failed: connectorId={}, requestKey={}, error={}",
                            connectorPaymentId, approvalRequestKeys.get(connectorPaymentId), outcome.error());
                    return PaymentStatus.FAILED;
                }
                if (outcome.isExecuted() && outcome.txHash() != null && !outcome.txHash().isBlank()) {
                    txHash = outcome.txHash();
                    txHashMap.put(connectorPaymentId, txHash);
                    log.info("Consortium payment executed after approval: connectorId={}, txHash={}",
                            connectorPaymentId, txHash);
                } else {
                    if (outcome.requiresManualVerification()) {
                        log.error("Consortium payment approval executed but result is unverified "
                                        + "(manual check required, retry forbidden): connectorId={}, requestKey={}",
                                connectorPaymentId, approvalRequestKeys.get(connectorPaymentId));
                    }
                    // 仍在审批中 / 执行中 / 结果待人工核对 —— 都不是失败
                    return PaymentStatus.PROCESSING;
                }
            }
        }

        FinalityPolicy policy = getFinalityPolicy();
        if (policy != null) {
            try {
                FinalityService.FinalityInfo info = policy.evaluateFinality(txHash);
                PaymentStatus mapped = mapFinalityToPaymentStatus(info.status());
                if (mapped == PaymentStatus.SUCCEEDED) {
                    pendingPayments.put(connectorPaymentId, PaymentStatus.SUCCEEDED);
                    log.info("Consortium payment confirmed (finality={}): {}", info.status(), connectorPaymentId);
                }
                return mapped;
            } catch (RuntimeException e) {
                log.warn("Failed to evaluate consortium finality: {}", e.getMessage());
            }
        } else {
            // Fallback: legacy confirmation check when FinalityPolicy unavailable
            try {
                boolean confirmed = consortiumRpc.isTransactionConfirmed(txHash);
                if (confirmed) {
                    pendingPayments.put(connectorPaymentId, PaymentStatus.SUCCEEDED);
                    log.info("Consortium payment confirmed (legacy): {}", connectorPaymentId);
                    return PaymentStatus.SUCCEEDED;
                }
            } catch (RuntimeException e) {
                log.warn("Failed to query consortium confirmation: {}", e.getMessage());
            }
        }
        return PaymentStatus.PROCESSING;
    }

    /**
     * 推进一笔"大额待审批"的联盟链支付：查审批状态，已批准则由本调用方执行签名端点。
     *
     * <p>执行只由该笔支付自己的状态轮询触发——不存在脱离业务记录的后台自动执行，
     * 因而不会出现"业务已判失败、审批随后把钱转走"。</p>
     *
     * @param connectorPaymentId 连接器支付 ID
     * @return 推进后的三态结果；本笔没有审批链接（直接签名路径）时返回 null
     */
    private SigningOutcome advanceApproval(String connectorPaymentId) {
        String requestKey = approvalRequestKeys.get(connectorPaymentId);
        if (requestKey == null) {
            hydrateFromPersistentPayment(connectorPaymentId);
            requestKey = approvalRequestKeys.get(connectorPaymentId);
        }
        if (requestKey == null || approvalExecutionService == null) {
            return null;
        }
        return approvalExecutionService.refresh(requestKey);
    }

    /**
     * Rebuild connector-local state from the durable orchestrated payment row
     * after a restart or on a different replica. Mirrors ChainConnector's
     * hydration so consortium approvals are not lost with in-memory maps.
     */
    private void hydrateFromPersistentPayment(String connectorPaymentId) {
        if (paymentRepository == null || connectorPaymentId == null) {
            return;
        }
        try {
            OrchestratedPayment payment = paymentRepository
                    .findFirstByConnectorPaymentIdOrderByCreatedAtDesc(connectorPaymentId)
                    .orElse(null);
            if (payment == null) {
                return;
            }
            pendingPayments.putIfAbsent(connectorPaymentId, mapPersistedStatus(payment.getStatus()));
            if (payment.getTransactionHash() != null && !payment.getTransactionHash().isBlank()) {
                txHashMap.putIfAbsent(connectorPaymentId, payment.getTransactionHash());
            }
            String payeeHash = WalletUtils.addressToPubkeyHash(payment.getPayeeAddress());
            if (payeeHash != null) {
                payeeHashMap.putIfAbsent(connectorPaymentId, payeeHash);
            }
            if (payment.getPayerAddress() != null) {
                String payerHash = WalletUtils.addressToPubkeyHash(payment.getPayerAddress());
                if (payerHash != null) {
                    payerHashMap.putIfAbsent(connectorPaymentId, payerHash);
                }
            }
            if (payment.getId() != null) {
                approvalRequestKeys.putIfAbsent(connectorPaymentId,
                        SigningTransfers.requestKey("CONSORTIUM", payment.getId(), connectorPaymentId));
            }
            log.info("Rehydrated consortium connector state from persistent payment: connectorId={}, paymentId={}",
                    connectorPaymentId, payment.getId());
        } catch (RuntimeException e) {
            log.warn("Failed to rehydrate consortium connector state for {}: {}",
                    connectorPaymentId, e.getMessage());
        }
    }

    private PaymentStatus mapPersistedStatus(OrchPaymentStatus status) {
        if (status == null) {
            return PaymentStatus.PROCESSING;
        }
        return switch (status) {
            case CREATED -> PaymentStatus.CREATED;
            case PROCESSING -> PaymentStatus.PROCESSING;
            case SUCCEEDED -> PaymentStatus.SUCCEEDED;
            case FAILED -> PaymentStatus.FAILED;
            case EXPIRED -> PaymentStatus.EXPIRED;
            case CANCELLED -> PaymentStatus.CANCELLED;
            case REFUNDED -> PaymentStatus.REFUNDED;
        };
    }

    /**
     * 将 {@link FinalityStatus} 映射为 {@link PaymentStatus}。
     *
     * <ul>
     *   <li>FINALIZED → SUCCEEDED</li>
     *   <li>FINALIZING → PROCESSING</li>
     *   <li>OPTIMISTIC → PROCESSING</li>
     *   <li>UNKNOWN → PROCESSING（继续等待）</li>
     * </ul>
     */
    private PaymentStatus mapFinalityToPaymentStatus(FinalityStatus finalityStatus) {
        return switch (finalityStatus) {
            case FINALIZED -> PaymentStatus.SUCCEEDED;
            case FINALIZING, OPTIMISTIC, UNKNOWN -> PaymentStatus.PROCESSING;
        };
    }

    @Override
    public ConnectorRefundResult refund(String connectorPaymentId, long amount) {
        try {
            String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();
            if (platformPubkey == null || platformPubkey.isBlank()) {
                return ConnectorRefundResult.fail("exchange-wallet platform pubkey not configured");
            }
            // Refund direction policy（#18 已确认默认：优先原付款人，未知则退给收款人）。
            // 产品可经 nexus.refund.direction=payee 覆盖为"固定退收款人"；两者未知时失败。
            String refundDirection = System.getProperty("nexus.refund.direction", "payer");
            String targetHash = "payee".equalsIgnoreCase(refundDirection)
                    ? payeeHashMap.get(connectorPaymentId)
                    : payerHashMap.get(connectorPaymentId);
            if (targetHash == null && !"payee".equalsIgnoreCase(refundDirection)) {
                targetHash = payeeHashMap.get(connectorPaymentId);
            }
            if (targetHash == null) {
                return ConnectorRefundResult.fail("original payment not found: " + connectorPaymentId);
            }
            String refundId = "consortium_refund_" + connectorPaymentId;
            SigningOutcome outcome = SigningTransfers.signOrAwait(approvalExecutionService,
                    signingServiceClient,
                    SigningTransfers.requestKey("CONSORTIUM_REFUND", connectorPaymentId + ":" + amount, refundId),
                    "CONSORTIUM_REFUND", platformPubkey, targetHash, BigDecimal.valueOf(amount), "NEX");
            if (outcome.isExecuted()) {
                pendingPayments.put(connectorPaymentId, PaymentStatus.REFUNDED);
                return ConnectorRefundResult.ok(refundId);
            }
            if (outcome.isAwaiting()) {
                // 大额退款待审批：钱还没动，但也绝不能报"退款成功"或"退款失败"
                log.info("Consortium refund awaiting approval: connectorId={}, approvalId={}",
                        connectorPaymentId, outcome.approvalId());
                return ConnectorRefundResult.pending(refundId, outcome.approvalId());
            }
            if (outcome.requiresManualVerification()) {
                log.error("Consortium refund executed but unverified (manual check required): connectorId={}, approvalId={}",
                        connectorPaymentId, outcome.approvalId());
                return ConnectorRefundResult.pending(refundId, outcome.approvalId());
            }
            return ConnectorRefundResult.fail("exchange-wallet refund signing failed: " + outcome.error());
        } catch (RuntimeException e) {
            return ConnectorRefundResult.fail("Consortium refund failed: " + e.getMessage());
        }
    }

    /**
     * Keyed partial refund for consortium: the durable orchestrated refund id
     * becomes the signing approval business id and connector refund id, so
     * multiple partial refunds cannot collide with the full-refund key.
     */
    @Override
    public ConnectorRefundResult refundWithKey(String connectorPaymentId, long amount,
                                               String refundRequestId) {
        try {
            String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();
            if (platformPubkey == null || platformPubkey.isBlank()) {
                return ConnectorRefundResult.fail("exchange-wallet platform pubkey not configured");
            }
            String refundDirection = System.getProperty("nexus.refund.direction", "payer");
            String targetHash = "payee".equalsIgnoreCase(refundDirection)
                    ? payeeHashMap.get(connectorPaymentId)
                    : payerHashMap.get(connectorPaymentId);
            if (targetHash == null && !"payee".equalsIgnoreCase(refundDirection)) {
                targetHash = payeeHashMap.get(connectorPaymentId);
            }
            if (targetHash == null) {
                return ConnectorRefundResult.fail("original payment not found: " + connectorPaymentId);
            }
            String refundId = "consortium_refund_" + refundRequestId;
            SigningOutcome outcome = SigningTransfers.signOrAwait(approvalExecutionService,
                    signingServiceClient,
                    SigningTransfers.requestKey("CONSORTIUM_REFUND", refundRequestId, refundId),
                    "CONSORTIUM_REFUND", platformPubkey, targetHash, BigDecimal.valueOf(amount), "NEX");
            if (outcome.isExecuted()) {
                return ConnectorRefundResult.ok(refundId);
            }
            if (outcome.isAwaiting() || outcome.requiresManualVerification()) {
                return ConnectorRefundResult.pending(refundId, outcome.approvalId());
            }
            return ConnectorRefundResult.fail("exchange-wallet refund signing failed: " + outcome.error());
        } catch (RuntimeException e) {
            return ConnectorRefundResult.fail("Consortium refund failed: " + e.getMessage());
        }
    }

    @Override
    public ConnectorRefundResult queryRefund(String connectorPaymentId, long amount) {
        String refundId = "consortium_refund_" + connectorPaymentId;
        if (approvalExecutionService == null) {
            return ConnectorRefundResult.pending(refundId, null);
        }
        String requestKey = SigningTransfers.requestKey("CONSORTIUM_REFUND",
                connectorPaymentId + ":" + amount, refundId);
        return refreshRefund(connectorPaymentId, refundId, requestKey, true);
    }

    @Override
    public ConnectorRefundResult queryRefundWithKey(String connectorPaymentId, long amount,
                                                    String refundRequestId) {
        String refundId = "consortium_refund_" + refundRequestId;
        if (approvalExecutionService == null) {
            return ConnectorRefundResult.pending(refundId, null);
        }
        String requestKey = SigningTransfers.requestKey("CONSORTIUM_REFUND", refundRequestId, refundId);
        return refreshRefund(connectorPaymentId, refundId, requestKey, false);
    }

    private ConnectorRefundResult refreshRefund(String connectorPaymentId, String refundId,
                                                String requestKey, boolean fullRefund) {
        try {
            SigningOutcome outcome = approvalExecutionService.refresh(requestKey);
            if (outcome == null) {
                return ConnectorRefundResult.pending(refundId, null);
            }
            if (outcome.isExecuted()) {
                if (fullRefund) {
                    pendingPayments.put(connectorPaymentId, PaymentStatus.REFUNDED);
                }
                return ConnectorRefundResult.ok(refundId);
            }
            if (outcome.isAwaiting() || outcome.requiresManualVerification()) {
                return ConnectorRefundResult.pending(refundId, outcome.approvalId());
            }
            if (outcome.isFailed()) {
                if (outcome.error() != null && outcome.error().contains("approval execution link not found")) {
                    return ConnectorRefundResult.pending(refundId, null);
                }
                return ConnectorRefundResult.fail(outcome.error() != null ? outcome.error()
                        : "consortium refund failed");
            }
            return ConnectorRefundResult.pending(refundId, outcome.approvalId());
        } catch (RuntimeException e) {
            log.warn("Consortium refund status query failed for {}: {}", connectorPaymentId, e.getMessage());
            return ConnectorRefundResult.pending(refundId, null);
        }
    }

    @Override
    public ConnectorHealth healthCheck() {
        long start = System.currentTimeMillis();
        try {
            long height = consortiumRpc.getBlockHeight();
            long latency = System.currentTimeMillis() - start;
            if (height > 0) {
                return ConnectorHealth.up(getId(), latency);
            }
            return ConnectorHealth.down(getId(), "Consortium height is " + height);
        } catch (RuntimeException e) {
            return ConnectorHealth.down(getId(), "RPC unreachable: " + e.getMessage());
        }
    }

    @Override
    public Set<String> supportedCurrencies() { return Set.of("NEX"); }

    @Override
    public FinalityPolicy getFinalityPolicy() {
        return finalityPolicy;
    }

    @Override
    public int feeBasisPoints() { return 2; }
}
