package org.nexus.gateway.service;

import org.nexus.gateway.PaymentService;
import org.nexus.gateway.approval.SigningApprovalExecutionService;
import org.nexus.gateway.approval.SigningOutcome;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.client.OnChainTransaction;
import org.nexus.gateway.compliance.AmlResult;
import org.nexus.gateway.audit.AuditLogService;
import org.nexus.gateway.compliance.ComplianceService;
import org.nexus.gateway.compliance.KycStatus;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.gateway.dto.PaymentResult;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.model.Refund;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.gateway.repository.RefundRepository;
import org.nexus.gateway.risk.PaymentRequest;
import org.nexus.gateway.risk.PaymentRiskService;
import org.nexus.gateway.risk.RefundRequest;
import org.nexus.gateway.risk.RiskDecision;
import org.nexus.common.tracing.BusinessSpan;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micrometer.tracing.Tracer;
import io.seata.spring.annotation.GlobalTransactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.nexus.gateway.event.PaymentConfirmedEvent;
import org.nexus.gateway.security.KeyManager;
import org.nexus.gateway.event.RefundCompletedEvent;
import org.nexus.gateway.model.OrderStateMachine;
import org.nexus.gateway.observability.PaymentMetrics;
import org.nexus.gateway.orchestration.settlement.FinalityService;
import org.nexus.gateway.model.FinalityStatus;
import org.nexus.gateway.execution.ExecutionRequest;
import org.nexus.gateway.execution.OnChainResult;
import org.nexus.gateway.execution.ThreePhaseExecutionTemplate;
import org.nexus.gateway.transaction.TccAction;
import org.nexus.gateway.transaction.TccTransactionManager;
import org.nexus.gateway.transaction.TransactionContext;
import org.nexus.analytics.event.PaymentCompletedEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 支付服务实现：发起 / 确认 / 退款。
 *
 * <p>P3-T5：在支付确认（payment.confirm → payment.onchain.check → payment.aml.screen）
 * 与退款（payment.refund → payment.signing.orchestrate）链路添加业务 span。
 * span 树结构见 docs/tracing-business-span.md。</p>
 */
@Service
public class PaymentServiceImpl implements PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentServiceImpl.class);

    private final PaymentOrderRepository orderRepository;
    private final RefundRepository refundRepository;
    private final GatewayConfig gatewayConfig;
    private final ChainRpcClient chainRpcClient;
    /** 签名服务 Feign 客户端：签名 + 广播（涉及私钥的操作，退款转账） */
    private final SigningServiceFeignClient signingServiceClient;
    /** 钱包管理服务 Feign 客户端：地址转公钥哈希等（不涉及私钥的操作） */
    private final WalletMgmtFeignClient walletMgmtClient;
    private final ApplicationEventPublisher eventPublisher;
    private final KeyManager keyManager;
    private final PaymentRiskService riskService;
    private final ComplianceService complianceService;

    /**
     * 审计（P0 修复 2026-10-11，setter 注入）。
     *
     * <p>资金主链路的确认/退款必须落审计（此前只有日志文件、且主链路零覆盖）。
     * 用 setter 注入而非构造函数：避免动构造签名波及既有测试。</p>
     */
    private AuditLogService auditLogService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditLogService(AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    /**
     * 支付确认 TCC 参与方（无状态可重放 bean，#31-Step2b）。
     *
     * <p>setter 注入且可选：Spring 环境下用容器单例；走兼容构造的测试里为 null，
     * {@link #confirmPayment} 现场 {@code new} 一个同依赖的实例，行为完全一致。</p>
     */
    @Autowired(required = false)
    public void setPaymentConfirmTccAction(PaymentConfirmTccAction paymentConfirmTccAction) {
        this.paymentConfirmTccAction = paymentConfirmTccAction;
    }

    private PaymentConfirmTccAction paymentConfirmTccAction;

    /**
     * 大额签名审批执行服务（Board #213，2026-10-25）。
     *
     * <p>setter 注入且可选：走兼容构造器的测试里为 null；退款执行路径在使用前
     * fail-closed 校验（不允许绕过审批链接直接签名）。</p>
     */
    private SigningApprovalExecutionService signingApprovalExecutionService;

    @Autowired(required = false)
    public void setSigningApprovalExecutionService(
            SigningApprovalExecutionService signingApprovalExecutionService) {
        this.signingApprovalExecutionService = signingApprovalExecutionService;
    }

    /**
     * 业务指标（2026-11-07 接线）。
     *
     * <p>setter 注入且可选，与 {@link #setAuditLogService} 同一理由：本类有多个
     * 兼容构造器被测试直接调用，指标是纯旁路观测，不该改变依赖契约。</p>
     */
    private PaymentMetrics paymentMetrics;

    @Autowired(required = false)
    public void setPaymentMetrics(PaymentMetrics paymentMetrics) {
        this.paymentMetrics = paymentMetrics;
    }

    /**
     * 计一次「支付确认成功」，并记录「下单 → 确认」的端到端耗时。
     *
     * <p>只在订单真正进入 PAID 时调用；对已 PAID 订单的重复确认在方法开头就
     * 提前返回（幂等），因此不会重复计数——这是本指标能当成功率分子用的前提。</p>
     */
    private void recordPaymentConfirmed(PaymentOrder order) {
        if (paymentMetrics == null) {
            return;
        }
        paymentMetrics.paymentConfirmed();
        paymentMetrics.paymentLatencySince(order == null ? null : order.getCreatedAt());
    }

    /**
     * 计一次「支付确认终态失败」。
     *
     * <p>口径：只统计<b>把订单推进到 FAILED 终态</b>的路径。链上尚未确认
     * （{@code "Transaction not yet confirmed on chain"}）属于可重试的中间态，
     * 不计入——否则重试会把它放大成失败率。</p>
     */
    private void recordPaymentFailed() {
        if (paymentMetrics != null) {
            paymentMetrics.paymentFailed();
        }
    }

    /** Micrometer Tracer：P3-T5 业务 span 注入。可为 null（测试环境降级 no-op）。 */
    private final Tracer tracer;
    /** P2-F3：三阶段执行模板（落库 PENDING → 链上执行 → 更新 CONFIRMED/FAILED） */
    private final ThreePhaseExecutionTemplate threePhaseTemplate;
    /** WalletUtils.addressToPubkeyHash 的 bean 包装（Spring Boot 4.0 MockedStatic 兼容） */
    private final WalletAddressHelper walletAddressHelper;
    /** 支付最终性推导服务（NexFinality 网关侧原型）。可为 null（测试环境降级）。 */
    private final FinalityService finalityService;
    /** TCC 分布式事务管理器（Wave 10）。可为 null（测试环境降级）。 */
    private final TccTransactionManager tccTransactionManager;

    /**
     * 审批退款仓储：用于跨退款通道（直通 Refund / 审批 RefundRequest）的累计额度核对。
     * 可选注入，避免改动既有测试构造器；生产环境由 Spring 注入。
     */
    private org.nexus.gateway.refund.RefundRequestRepository refundRequestRepository;

    @Autowired(required = false)
    public void setRefundRequestRepository(
            org.nexus.gateway.refund.RefundRequestRepository refundRequestRepository) {
        this.refundRequestRepository = refundRequestRepository;
    }

    @Autowired
    public PaymentServiceImpl(PaymentOrderRepository orderRepository,
                              RefundRepository refundRepository,
                              GatewayConfig gatewayConfig,
                              ChainRpcClient chainRpcClient,
                              SigningServiceFeignClient signingServiceClient,
                              WalletMgmtFeignClient walletMgmtClient,
                              ApplicationEventPublisher eventPublisher,
                              KeyManager keyManager,
                              PaymentRiskService riskService,
                              ComplianceService complianceService,
                              Tracer tracer,
                              ThreePhaseExecutionTemplate threePhaseTemplate,
                              WalletAddressHelper walletAddressHelper,
                              @Autowired(required = false) FinalityService finalityService,
                              @Autowired(required = false) TccTransactionManager tccTransactionManager) {
        this.orderRepository = orderRepository;
        this.refundRepository = refundRepository;
        this.gatewayConfig = gatewayConfig;
        this.chainRpcClient = chainRpcClient;
        this.signingServiceClient = signingServiceClient;
        this.walletMgmtClient = walletMgmtClient;
        this.eventPublisher = eventPublisher;
        this.keyManager = keyManager;
        this.riskService = riskService;
        this.complianceService = complianceService;
        this.tracer = tracer;
        this.threePhaseTemplate = threePhaseTemplate;
        this.walletAddressHelper = walletAddressHelper;
        this.finalityService = finalityService;
        this.tccTransactionManager = tccTransactionManager;
    }

    /**
     * 测试用兼容构造器：不注入 Tracer 与三阶段模板，业务 span 降级为 no-op。
     *
     * <p>注意：此构造器不注入 {@link ThreePhaseExecutionTemplate}，
     * 仅供不涉及 refund() 三阶段执行的测试使用。refund() 在此构造器下会抛出
     * {@code IllegalStateException}（threePhaseTemplate 为 null）。
     * 涉及 refund() 的测试应使用注入三阶段模板的构造器。</p>
     */
    public PaymentServiceImpl(PaymentOrderRepository orderRepository,
                              RefundRepository refundRepository,
                              GatewayConfig gatewayConfig,
                              ChainRpcClient chainRpcClient,
                              SigningServiceFeignClient signingServiceClient,
                              WalletMgmtFeignClient walletMgmtClient,
                              ApplicationEventPublisher eventPublisher,
                              KeyManager keyManager,
                              PaymentRiskService riskService,
                              ComplianceService complianceService) {
        this(orderRepository, refundRepository, gatewayConfig, chainRpcClient,
                signingServiceClient, walletMgmtClient, eventPublisher, keyManager,
                riskService, complianceService, null, null, null, null, null);
    }

    /**
     * 测试用兼容构造器：注入 Tracer 但不注入三阶段模板。
     */
    public PaymentServiceImpl(PaymentOrderRepository orderRepository,
                              RefundRepository refundRepository,
                              GatewayConfig gatewayConfig,
                              ChainRpcClient chainRpcClient,
                              SigningServiceFeignClient signingServiceClient,
                              WalletMgmtFeignClient walletMgmtClient,
                              ApplicationEventPublisher eventPublisher,
                              KeyManager keyManager,
                              PaymentRiskService riskService,
                              ComplianceService complianceService,
                              Tracer tracer) {
        this(orderRepository, refundRepository, gatewayConfig, chainRpcClient,
                signingServiceClient, walletMgmtClient, eventPublisher, keyManager,
                riskService, complianceService, tracer, null, null, null, null);
    }

    @Override
    @Transactional
    public PaymentResult initiatePayment(Long orderId, String payerAddress) {
        PaymentOrder order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));

        if (order.getStatus() != PaymentOrder.OrderStatus.PENDING) {
            return PaymentResult.failed(order.getOrderNo(), "Order is not in PENDING status");
        }

        if (order.getExpiresAt().isBefore(LocalDateTime.now())) {
            OrderStateMachine.transition(order, PaymentOrder.OrderStatus.EXPIRED);
            orderRepository.save(order);
            return PaymentResult.failed(order.getOrderNo(), "Order has expired");
        }

        // Risk gate: evaluate before entering PAYING. REJECTED/FROZEN -> FAILED (terminal for this attempt);
        // PENDING_REVIEW is logged and allowed through until a review queue exists.
        PaymentRequest riskRequest = new PaymentRequest(
                order.getMerchantId(), payerAddress, order.getAmount(), order.getTokenSymbol());
        riskRequest.setIdempotencyKey(order.getOrderNo());
        RiskDecision riskDecision = riskService.evaluatePayment(riskRequest);
        if (riskDecision == RiskDecision.REJECTED || riskDecision == RiskDecision.FROZEN) {
            OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
            orderRepository.save(order);
            log.warn("Payment rejected by risk control: orderNo={}, merchantId={}, decision={}",
                    order.getOrderNo(), order.getMerchantId(), riskDecision);
            return PaymentResult.failed(order.getOrderNo(), "Payment rejected by risk control (" + riskDecision + ")");
        }
        if (riskDecision == RiskDecision.PENDING_REVIEW) {
            log.info("Payment flagged for manual risk review: orderNo={}, merchantId={}",
                    order.getOrderNo(), order.getMerchantId());
        }

        // KYC observability: record payer verification level (non-blocking until KYC data exists)
        KycStatus kycStatus = complianceService.checkKyc(payerAddress);
        log.info("Payer KYC status: payer={}, status={}", payerAddress, kycStatus);

        order.setPayerAddress(payerAddress);
        OrderStateMachine.transition(order, PaymentOrder.OrderStatus.PAYING);
        orderRepository.save(order);

        String checkoutUrl = gatewayConfig.getCheckout().getBaseUrl() + "/" + order.getCheckoutToken();
        log.info("Payment initiated: orderNo={}, payer={}", order.getOrderNo(), payerAddress);

        PaymentResult result = PaymentResult.pending(order.getOrderNo(), checkoutUrl);
        result.setAmount(order.getAmount());
        result.setTokenSymbol(order.getTokenSymbol());
        result.setPayerAddress(payerAddress);
        result.setPayeeAddress(order.getPayeeAddress());
        return result;
    }

    /**
     * 确认支付。
     *
     * <p>事务边界说明（§8.1.2 修复）：本方法<strong>不标注</strong> {@code @Transactional}，
     * 与 {@link #refund} 保持一致——支付确认的事务边界由 TCC 模板
     * （{@code TccTransactionManager.execute}，{@code REQUIRES_NEW}）独占。
     * 若外层再开启 Spring 事务，则 TCC 的 Try/Confirm 各阶段会在独立事务中
     * merge 外层持久化上下文加载的同一 {@code @Version} {@code PaymentOrder}，
     * 由于 JPA merge 不回写原 detached 对象的 version，第二次 save 会以过期
     * version 生成 UPDATE（影响 0 行），抛出 {@code StaleObjectStateException}，
     * 最终以 {@code UnexpectedRollbackException} 返回 500。</p>
     */
    @Override
    public PaymentResult confirmPayment(Long orderId, String chainTxHash) {
        // P3-T5：支付确认主 span（payment.confirm）
        try (BusinessSpan confirmSpan = BusinessSpan.start(tracer, "payment.confirm")
                .attr("payment.order.id", orderId)
                .attr("payment.tx.hash", chainTxHash)) {
            PaymentOrder order = orderRepository.findById(orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));

            confirmSpan.attr("payment.order.no", order.getOrderNo())
                    .attr("payment.amount", order.getAmount());

            if (order.getStatus() == PaymentOrder.OrderStatus.PAID) {
                return PaymentResult.success(order.getOrderNo(), order.getChainTxHash(), order.getPaidAt());
            }

            // P3-T5：上链确认 span（payment.onchain.check）
            boolean confirmed;
            try (BusinessSpan onchainSpan = BusinessSpan.start(tracer, "payment.onchain.check")
                    .attr("payment.tx.hash", chainTxHash)) {
                confirmed = isChainConfirmed(chainTxHash);
                onchainSpan.attr("payment.onchain.confirmed", confirmed);
            }
            if (!confirmed) {
                return PaymentResult.failed(order.getOrderNo(), "Transaction not yet confirmed on chain");
            }

            // P0-4 安全加固：交易-订单绑定校验
            // 防止攻击者通过虚假 txHash 绕过链上确认（尤其是 skip-confirmation=true 时
            // 任何 >=16 字符字符串都被当作已确认的 fallback 逻辑）。
            // P0-5 修复（v2.27.0 完整版）：已接入链上交易详情查询（ChainRpcClient.getTransaction），
            // 在下方校验交易金额与收款人一致性。链节点不支持返回交易详情时降级为仅长度+唯一性校验。
            // 临时校验：chainTxHash 非空且长度合理（>=16 且 <=128），
            // 并对 skip-confirmation fallback 发出警告以阻止生产环境误用。
            if (chainTxHash == null || chainTxHash.length() < 16 || chainTxHash.length() > 128) {
                log.warn("Transaction-Order binding check failed: invalid chainTxHash length for orderNo={}, txHash={}",
                        order.getOrderNo(), chainTxHash);
                OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
                // 安全加固：失败路径不持久化攻击者可控的 txHash——否则可被用于抢占
                // uk_payment_orders_chain_tx_hash 唯一约束槽位，造成合法交易确认 DoS。
                orderRepository.save(order);
                confirmSpan.attr("payment.status", "FAILED")
                        .attr("tx.binding.check", "INVALID_HASH")
                        .error(null);
                recordPaymentFailed();
                return PaymentResult.failed(order.getOrderNo(),
                        "Transaction does not match order: amount or recipient mismatch");
            }
            if (gatewayConfig.getChain().isSkipConfirmation()) {
                // skip-confirmation fallback（任何 >=16 字符字符串都被当作已确认）仅限开发模式。
                // 生产环境必须设置 nexus.chain.skip-confirmation=false，否则伪造 txHash 会跳过链上
                // 确认这一道防线。注意：下方 P0-5 的交易详情校验（金额/收款人）在 skip-confirmation
                // 下仍会执行，但链节点不返回交易详情时同样会降级为长度+唯一性——两道防线都不应
                // 依赖开发档语义。
                // （2026-11-13 修订：旧注释「见上方 TODO」已过时——该校验即下方 getTransaction 分支，
                //   早已实现。）
                log.warn("SECURITY: skip-confirmation=true detected in confirmPayment; orderNo={}, txHash={}. "
                        + "This accepts any well-formed txHash as confirmed. "
                        + "MUST be disabled in production (nexus.chain.skip-confirmation=false).",
                        order.getOrderNo(), chainTxHash);
            }

            // P0-5 修复（v2.27.0）：交易-订单绑定唯一性校验。
            // 同一 chainTxHash 不得绑定到多个订单，防止攻击者复用合法 txHash 确认多笔订单。
            // DB 层有唯一约束 uk_payment_orders_chain_tx_hash（V12 migration）兜底，
            // 此处提前检查以提供友好的错误信息而非 DB 异常。
            PaymentOrder existingOrder = orderRepository.findByChainTxHash(chainTxHash).orElse(null);
            if (existingOrder != null && !existingOrder.getId().equals(order.getId())) {
                log.warn("SECURITY: chainTxHash already bound to another order: txHash={}, "
                        + "existingOrderNo={}, currentOrderNo={}",
                        chainTxHash, existingOrder.getOrderNo(), order.getOrderNo());
                OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
                // 同上：不持久化（该 txHash 已绑定其他订单，写入还会违反 V12 唯一约束）
                orderRepository.save(order);
                confirmSpan.attr("payment.status", "FAILED")
                        .attr("tx.binding.check", "DUPLICATE_TX_HASH")
                        .error(null);
                recordPaymentFailed();
                return PaymentResult.failed(order.getOrderNo(),
                        "Transaction hash already bound to another order");
            }

            // P0-5 修复（v2.27.0 完整版）：链上交易详情校验——金额与收款人必须与订单一致。
            // 从链节点查询交易详情，校验 tx.amount == order.amount 且 tx 收款人 == order.payeeAddress。
            // 链节点不支持返回交易详情时（getTransaction 返回 null），降级为仅长度校验并记录安全告警。
            //
            // 收款人比较（审计修复）：core /rpc/v1/transaction/{txHash} 现已存在并返回
            // to 字段的 20 字节公钥哈希小写 hex；此处将订单收款地址解码为同一编码空间的
            // 公钥哈希再比较（构造性对称，不依赖地址字符串格式）。payeeAddress 解码失败
            // 视为校验不通过（fail-closed），不放行支付确认。
            OnChainTransaction onChainTx = chainRpcClient.getTransaction(chainTxHash);
            if (onChainTx != null) {
                if (onChainTx.amount() != null && onChainTx.amount().compareTo(order.getAmount()) != 0) {
                    log.warn("SECURITY: transaction amount mismatch: txHash={}, txAmount={}, orderAmount={}, orderNo={}",
                            chainTxHash, onChainTx.amount(), order.getAmount(), order.getOrderNo());
                    OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
                    // 同上：失败路径不持久化攻击者可控的 txHash
                    orderRepository.save(order);
                    confirmSpan.attr("payment.status", "FAILED")
                            .attr("tx.binding.check", "AMOUNT_MISMATCH")
                            .error(null);
                    recordPaymentFailed();
                    return PaymentResult.failed(order.getOrderNo(),
                            "Transaction amount does not match order");
                }
                if (onChainTx.recipient() != null) {
                    String expectedPayeeHash = WalletUtils.addressToPubkeyHash(order.getPayeeAddress());
                    boolean payeeMatches = expectedPayeeHash != null
                            && onChainTx.recipient().equalsIgnoreCase(expectedPayeeHash);
                    if (!payeeMatches) {
                        log.warn("SECURITY: transaction recipient mismatch: txHash={}, txRecipientHash={}, "
                                        + "orderPayee={}, orderPayeeHash={}, orderNo={}",
                                chainTxHash, onChainTx.recipient(), order.getPayeeAddress(),
                                expectedPayeeHash == null ? "UNDECODABLE" : expectedPayeeHash,
                                order.getOrderNo());
                        OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
                        // 同上：失败路径不持久化攻击者可控的 txHash
                        orderRepository.save(order);
                        confirmSpan.attr("payment.status", "FAILED")
                                .attr("tx.binding.check", "RECIPIENT_MISMATCH")
                                .error(null);
                        recordPaymentFailed();
                        return PaymentResult.failed(order.getOrderNo(),
                                "Transaction recipient does not match order payee");
                    }
                }
            } else {
                // 链节点不支持返回交易详情，降级为仅长度+唯一性校验
                log.warn("SECURITY: unable to fetch on-chain transaction details for full binding check; "
                        + "falling back to length+uniqueness check only. orderNo={}, txHash={}",
                        order.getOrderNo(), chainTxHash);
            }

            // AML gate: screen the confirmed transaction before marking it PAID.
            // High-risk hits (score >= 90 or manual review required) block the payment
            // and file a Suspicious Activity Report; lower scores pass with a warning log.
            org.nexus.gateway.compliance.Transaction amlTx = new org.nexus.gateway.compliance.Transaction(
                    order.getOrderNo(), order.getAmount(), order.getTokenSymbol());
            amlTx.setMerchantId(order.getMerchantId());
            amlTx.setFromAddress(order.getPayerAddress());
            amlTx.setToAddress(order.getPayeeAddress());
            amlTx.setChainTxHash(chainTxHash);

            // P3-T5：AML 筛查 span（payment.aml.screen）
            AmlResult amlResult;
            try (BusinessSpan amlSpan = BusinessSpan.start(tracer, "payment.aml.screen")
                    .attr("payment.order.no", order.getOrderNo())
                    .attr("payment.tx.hash", chainTxHash)) {
                amlResult = complianceService.screenAml(amlTx);
                if (amlResult != null && amlResult.getRiskScore() != null) {
                    amlSpan.attr("aml.risk.score", amlResult.getRiskScore());
                }
            }
            boolean amlBlock = amlResult != null
                    && (Boolean.TRUE.equals(amlResult.getNeedsManualReview())
                        || (amlResult.getRiskScore() != null && amlResult.getRiskScore() >= 90));
            if (amlBlock) {
                complianceService.reportSuspicious(amlTx,
                        "AML screening block: score=" + amlResult.getRiskScore()
                                + ", hits=" + amlResult.getHitLists());
                OrderStateMachine.transition(order, PaymentOrder.OrderStatus.FAILED);
                order.setChainTxHash(chainTxHash);
                orderRepository.save(order);
                log.warn("Payment blocked by AML screening: orderNo={}, txHash={}, score={}",
                        order.getOrderNo(), chainTxHash, amlResult.getRiskScore());
                confirmSpan.attr("payment.status", "FAILED")
                        .attr("aml.blocked", true)
                        .error(null);
                recordPaymentFailed();
                return PaymentResult.failed(order.getOrderNo(), "Payment blocked by compliance screening");
            }

            order.setChainTxHash(chainTxHash);

            // === Wave 10: TCC 分布式事务包裹支付确认 ===
            // Try：锁定订单状态（PAYING → SUBMITTED）
            // Confirm：确认支付（SUBMITTED → PAID），发布事件
            // Cancel：释放锁定（SUBMITTED → FAILED）
            //
            // §8.1.2 修复：TCC 各阶段在 REQUIRES_NEW 独立事务中执行，不能跨事务边界
            // 复用外层加载的 detached PaymentOrder 实例——JPA merge 不会把新的 version
            // 回写到原对象，第二次 save 会用过期 version 生成 UPDATE（影响 0 行），
            // 触发 StaleObjectStateException。因此每个阶段都按 id 重新加载订单，
            // 操作当前持久化上下文内的托管实例，并加入幂等守卫。
            if (tccTransactionManager != null) {
                Map<String, Object> payload = new HashMap<>();
                payload.put("orderId", orderId);
                payload.put("orderNo", order.getOrderNo());
                payload.put("merchantId", order.getMerchantId());
                payload.put("chainTxHash", chainTxHash);
                payload.put("businessReference", order.getOrderNo());

                TransactionContext tccCtx = TransactionContext.create(
                        "confirmPayment", payload, order.getTenantId());

                final BusinessSpan tccConfirmSpan = confirmSpan;

                // 无状态可重放参与方（#31-Step2b）：Try/Confirm/Cancel 所需输入(orderId/chainTxHash)
                // 全在 tccCtx 的 payload 里 ⇒ 服务重启后恢复调度器可按 participantId 取回本 bean、
                // 用持久化上下文重建并继续 Confirm/Cancel（不再是匿名闭包捕获局部量、重启即丢）。
                // Spring 用容器单例；走兼容构造的测试里为 null，则现场 new 同依赖实例，行为与原闭包一致。
                TccAction paymentConfirmAction = paymentConfirmTccAction != null
                        ? paymentConfirmTccAction
                        : new PaymentConfirmTccAction(orderRepository, eventPublisher, finalityService);


                boolean tccResult = tccTransactionManager.execute(paymentConfirmAction, tccCtx);

                if (tccResult) {
                    // 重新加载以返回已确认订单的最新状态与 txHash
                    PaymentOrder confirmedOrder = orderRepository.findById(orderId).orElse(order);
                    tccConfirmSpan.attr("payment.status", "PAID").success();
                    recordPaymentConfirmed(confirmedOrder);
                    return PaymentResult.success(
                            confirmedOrder.getOrderNo(),
                            confirmedOrder.getChainTxHash() != null
                                    ? confirmedOrder.getChainTxHash() : chainTxHash,
                            confirmedOrder.getPaidAt());
                } else {
                    tccConfirmSpan.attr("payment.status", "FAILED").error(null);
                    recordPaymentFailed();
                    return PaymentResult.failed(order.getOrderNo(),
                            "Payment confirmation failed in TCC transaction");
                }
            }

            // === 非 TCC 模式（测试环境/降级）：保持原有逻辑 ===
            OrderStateMachine.transition(order, PaymentOrder.OrderStatus.PAID);
            order.setPaidAt(LocalDateTime.now());

            // 关联最终性状态（NexFinality 双层确认模型）
            if (finalityService != null) {
                FinalityService.FinalityInfo finalityInfo = finalityService.getFinality(chainTxHash);
                order.setFinalityStatus(finalityInfo.status());
            } else {
                // finalityService 未注入（兼容构造器/测试环境）：最终性未知，
                // 使用 UNKNOWN 而非 OPTIMISTIC 以避免误导下游 webhook 投递系统。
                order.setFinalityStatus(FinalityStatus.UNKNOWN);
            }

            orderRepository.save(order);

            log.info("Payment confirmed: orderNo={}, txHash={}", order.getOrderNo(), chainTxHash);
            confirmSpan.attr("payment.status", "PAID").success();

            // Publish event for async webhook notification
            // Step 3：携带 finalityStatus，使 Webhook 投递链路可基于最终性级别决定是否通知
            eventPublisher.publishEvent(new PaymentConfirmedEvent(
                    this, order.getId(), order.getOrderNo(), order.getMerchantId(),
                    chainTxHash, order.getPayerAddress(), order.getAmount().toPlainString(),
                    order.getFinalityStatus()));

            // Publish PaymentCompletedEvent for nexus-analytics collection.
            // currency is filled with the order token symbol (chain-side unit);
            // connector identifies the on-chain settlement channel (NexusChain core node).
            eventPublisher.publishEvent(new PaymentCompletedEvent(
                    this,
                    order.getId(),
                    order.getAmount(),
                    order.getTokenSymbol(),
                    "NEXUS-CORE",
                    order.getMerchantId(),
                    chainTxHash,
                    order.getPayerAddress(),
                    order.getPayeeAddress(),
                    Instant.now(),
                    0L,
                    0));

            // 审计（P0 修复 2026-10-11）：资金入账必须可追查 —— 谁、哪笔订单、哪个链上交易
            if (auditLogService != null) {
                auditLogService.recordPayment(order.getMerchantId(), order.getOrderNo(),
                        "PAYMENT_CONFIRMED", null);
            }

            recordPaymentConfirmed(order);
            return PaymentResult.success(order.getOrderNo(), chainTxHash, order.getPaidAt());
        }
    }

    @Override
    @GlobalTransactional(timeoutMills = 120000)
    public Refund refund(Long orderId, BigDecimal amount, String reason) {
        // P3-T5：退款主 span（payment.refund）
        try (BusinessSpan refundSpan = BusinessSpan.start(tracer, "payment.refund")
                .attr("payment.order.id", orderId)
                .attr("payment.refund.amount", amount)
                .attr("payment.refund.reason", reason)) {
            PaymentOrder order = orderRepository.findById(orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));

            refundSpan.attr("payment.order.no", order.getOrderNo());

            if (order.getStatus() != PaymentOrder.OrderStatus.PAID) {
                throw new IllegalStateException("Cannot refund order in status: " + order.getStatus());
            }

            if (amount.compareTo(order.getAmount()) > 0) {
                throw new IllegalArgumentException("Refund amount exceeds order amount");
            }

            // S3 修复（2026-08-31 交付前审计）：累计退款额度校验。
            // 此前仅校验单次金额 ≤ 订单金额——两笔 90% 部分退款即可退超 100%。
            // 与审批路径（DefaultRefundApprovalService:96-98）同口径：
            // 已发起（PENDING/PROCESSING/COMPLETED/RECONCILIATION_NEEDED）退款
            // 总额 + 本次金额不得超过订单金额；FAILED 不占额度。
            java.math.BigDecimal activeRefunds =
                    refundRepository.sumActiveRefundsByOrderId(orderId);
            // 跨通道额度：审批通道的 RefundRequest 与直通 Refund 是两张表，
            // 只查本表会让“先提审批单、再走直通退款”各退全额。两表合计必须 <= 订单金额。
            java.math.BigDecimal approvalActive = refundRequestRepository != null
                    ? java.util.Optional.ofNullable(
                            refundRequestRepository.sumPendingRefundsByOrderId(orderId))
                            .orElse(java.math.BigDecimal.ZERO)
                    : java.math.BigDecimal.ZERO;
            java.math.BigDecimal totalActive = activeRefunds.add(approvalActive);
            if (totalActive.add(amount).compareTo(order.getAmount()) > 0) {
                log.warn("SECURITY: cumulative refund limit exceeded: orderId={}, "
                                + "directActive={}, approvalActive={}, requested={}, orderAmount={}",
                        orderId, activeRefunds, approvalActive, amount, order.getAmount());
                throw new IllegalArgumentException(
                        "Refund would exceed cumulative limit: active=" + totalActive
                                + " + requested=" + amount + " > orderAmount=" + order.getAmount());
            }

            // Risk gate: evaluate refund before executing the transfer.
            RefundRequest riskRequest = new RefundRequest(orderId, order.getMerchantId(), amount, reason);
            riskRequest.setReceiverAddress(order.getPayerAddress());
            RiskDecision refundDecision = riskService.evaluateRefund(riskRequest);
            if (refundDecision == RiskDecision.REJECTED || refundDecision == RiskDecision.FROZEN) {
                log.warn("Refund rejected by risk control: orderId={}, merchantId={}, decision={}",
                        orderId, order.getMerchantId(), refundDecision);
                refundSpan.attr("payment.risk.decision", refundDecision.name()).error(null);
                throw new IllegalStateException("Refund rejected by risk control (" + refundDecision + ")");
            }

            // P2-F3：三阶段补偿模式（落库 PENDING → 链上执行 → 更新 CONFIRMED/FAILED）
            // 替代 P1-F3 的内联实现，标准化事务边界与补偿语义。
            // @GlobalTransactional 协调跨服务分支（walletMgmtClient），
            // 阶段1/3 通过 ThreePhaseExecutionTemplate 内部 REQUIRES_NEW 独立提交，
            // 确保 PENDING 落库不被全局回滚，可被 CompensationService 扫描补偿。
            if (threePhaseTemplate == null) {
                throw new IllegalStateException(
                        "ThreePhaseExecutionTemplate not injected; refund() requires three-phase mode");
            }

            String refundNo = "RF" + System.currentTimeMillis()
                    + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
            refundSpan.attr("payment.refund.no", refundNo);

            // 构造三阶段执行请求（操作意图快照）
            ExecutionRequest executionRequest = new ExecutionRequest(
                    ExecutionRequest.OperationType.REFUND,
                    amount,
                    order.getPayerAddress(),
                    order.getPayeeAddress(),
                    refundNo,  // 幂等键：退款单号唯一
                    order.getTokenSymbol(),
                    String.valueOf(orderId));

            // 三阶段执行：阶段1 落库 PENDING → 阶段2 链上转账 → 阶段3 更新 CONFIRMED/FAILED
            Refund result = threePhaseTemplate.execute(
                    executionRequest,
                    // 阶段1：落库 PENDING（Refund + 订单状态 REFUND_PENDING）
                    req -> {
                        Refund refund = new Refund();
                        refund.setRefundNo(refundNo);
                        refund.setOrderId(orderId);
                        refund.setMerchantId(order.getMerchantId());
                        refund.setAmount(amount);
                        refund.setTokenSymbol(order.getTokenSymbol());
                        refund.setReceiverAddress(order.getPayerAddress());
                        refund.setSenderAddress(order.getPayeeAddress());
                        refund.setReason(reason);
                        refund.setStatus(Refund.RefundStatus.PENDING);

                        OrderStateMachine.transition(order, PaymentOrder.OrderStatus.REFUND_PENDING);
                        orderRepository.save(order);
                        return refundRepository.save(refund);
                    },
                    // 阶段2：链上执行（事务外，不可逆）
                    refund -> {
                        String receiverPubkeyHash = walletAddressHelper.addressToPubkeyHash(order.getPayerAddress());

                        if (receiverPubkeyHash == null) {
                            return OnChainResult.failure("wallet unreachable", false);
                        }
                        return executeRefundTransfer(order, receiverPubkeyHash, amount,
                                refundNo, order.getTokenSymbol());
                    },
                    // 阶段3：根据链上结果更新 CONFIRMED/FAILED
                    (refund, onChainResult) -> {
                        // 重新加载 order 以获取最新的乐观锁版本号。
                        // 阶段1 在 REQUIRES_NEW 独立事务中已提交并递增了 version，
                        // 但 JPA merge 不会回写原始 detached order 对象的 version，
                        // 直接复用会导致阶段3 的 save 触发 ObjectOptimisticLockingFailureException。
                        PaymentOrder latestOrder = orderRepository.findById(orderId)
                                .orElseThrow(() -> new IllegalStateException(
                                        "Order not found after refund phase 1: " + orderId));
                        if (onChainResult.isSuccess()) {
                            refund.setChainTxHash(onChainResult.getTxHash());
                            refund.setStatus(Refund.RefundStatus.COMPLETED);
                            refund.setCompletedAt(LocalDateTime.now());
                            OrderStateMachine.transition(latestOrder, PaymentOrder.OrderStatus.REFUNDED);
                            refundSpan.attr("payment.refund.tx.hash", onChainResult.getTxHash())
                                    .attr("payment.refund.status", "COMPLETED");
                        } else if (onChainResult.isAwaitingApproval()) {
                            // 大额退款：签名服务只创建了审批请求，资金未动、链上未广播。
                            // 订单保持 REFUND_PENDING（额度已被该笔占用），由
                            // PaymentRefundApprovalReconciler 在审批通过后继续执行。
                            refund.setStatus(Refund.RefundStatus.AWAITING_APPROVAL);
                            refundSpan.attr("payment.refund.status", "AWAITING_APPROVAL")
                                    .attr("payment.refund.approval.id", onChainResult.getApprovalId());
                            log.warn("Refund awaiting signing approval: refundNo={}, orderId={}, approvalId={}",
                                    refund.getRefundNo(), orderId, onChainResult.getApprovalId());
                        } else if (onChainResult.requiresManualVerification()) {
                            // 已执行但结果不可核对：资金可能已出，绝不能标 FAILED（会触发重退）。
                            refund.setStatus(Refund.RefundStatus.RECONCILIATION_NEEDED);
                            refundSpan.attr("payment.refund.status", "RECONCILIATION_NEEDED")
                                    .attr("payment.refund.approval.id", onChainResult.getApprovalId());
                            log.error("CRITICAL: refund signed but result unverified; "
                                            + "marked RECONCILIATION_NEEDED (manual verification, no auto-retry): "
                                            + "refundNo={}, orderId={}, approvalId={}, error={}",
                                    refund.getRefundNo(), orderId, onChainResult.getApprovalId(),
                                    onChainResult.getError());
                        } else if (onChainResult.isFailed()) {
                            // 只有契约确立的“确定未动账”才可以回滚到 PAID 允许重试。
                            refund.setStatus(Refund.RefundStatus.FAILED);
                            OrderStateMachine.transition(latestOrder, PaymentOrder.OrderStatus.PAID);
                            refundSpan.attr("payment.refund.status", "FAILED").error(null);
                            log.error("Refund transfer failed for order: {}, reason: {}",
                                    latestOrder.getOrderNo(), onChainResult.getError());
                        } else {
                            // PENDING_CONFIRMATION / 未来新增状态：未确认 ≠ 失败。
                            // 保持订单 REFUND_PENDING（额度占用），转人工核对，禁止自动重退。
                            refund.setStatus(Refund.RefundStatus.RECONCILIATION_NEEDED);
                            refundSpan.attr("payment.refund.status", "RECONCILIATION_NEEDED").error(null);
                            log.error("CRITICAL: refund outcome unconfirmed (status={}); marked "
                                            + "RECONCILIATION_NEEDED (no auto-retry): refundNo={}, orderId={}, error={}",
                                    onChainResult.getStatus(), refund.getRefundNo(), orderId,
                                    onChainResult.getError());
                        }
                        orderRepository.save(latestOrder);
                        Refund saved = refundRepository.save(refund);

                        // Publish event only for genuinely completed refunds
                        if (saved.getStatus() == Refund.RefundStatus.COMPLETED) {
                            // 业务指标：只在资金真正转出（COMPLETED）时计一次。
                            // AWAITING_APPROVAL / RECONCILIATION_NEEDED / FAILED 都不算「已退款」——
                            // 尤其 RECONCILIATION_NEEDED 是「可能已出款但不可核对」，计入会虚高。
                            if (paymentMetrics != null) {
                                paymentMetrics.refundIssued();
                            }
                            eventPublisher.publishEvent(new RefundCompletedEvent(
                                    this, latestOrder.getId(), latestOrder.getOrderNo(),
                                    latestOrder.getMerchantId(),
                                    saved.getRefundNo(), amount.toPlainString(), saved.getChainTxHash()));
                        }
                    });

            log.info("Refund processed: refundNo={}, orderId={}, status={}",
                    result.getRefundNo(), orderId, result.getStatus());
            return result;
        }
    }

    @Override
    public boolean isChainConfirmed(String chainTxHash) {
        if (chainTxHash == null || chainTxHash.isEmpty()) {
            return false;
        }
        boolean confirmed = chainRpcClient.isTransactionConfirmed(chainTxHash);
        log.debug("Chain confirmation check: txHash={}, confirmed={}", chainTxHash, confirmed);
        return confirmed;
    }

    /**
     * Execute a refund transfer via the exchange-wallet service.
     *
     * <p>In production, merchant key material comes from secure storage (HSM/KMS/Vault).
     * If the merchant keypair is not configured, the refund cannot be signed and this
     * method fails loudly with {@link IllegalStateException} — no synthetic hash is ever
     * produced. If the wallet/signing service call throws after submission, the
     * exception is propagated to the three-phase template, which marks the refund
     * as outcome-unknown (RECONCILIATION_NEEDED), never as a definite failure.</p>
     *
     * <p>大额退款（signing-service 返回 2001）不再被误判为失败：本方法返回
     * {@link OnChainResult#awaitingApproval(String)}，阶段3 把退款置
     * {@code AWAITING_APPROVAL}，审批通过后由 {@code PaymentRefundApprovalReconciler}
     * 继续推进。只有 {@code SigningOutcome.isFailed()}（确定未动账）才返回 FAILED。</p>
     *
     * @throws RuntimeException 签名服务调用异常/结果未知（资金可能已出，由三阶段模板标记
     *                          RECONCILIATION_NEEDED，禁止自动重试）
     */
    private OnChainResult executeRefundTransfer(PaymentOrder order, String receiverPubkeyHash,
                                                BigDecimal amount, String refundNo, String asset) {
        // SECURITY FIX: refunds are signed by the PLATFORM hot-wallet key held inside
        // exchange-wallet's keystore. The gateway never fetches or transmits any
        // private key (the legacy /ClientToTransferAccount?prikey= path was removed
        // server-side because it exposed private keys over HTTP).
        String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();

        if (platformPubkey == null || platformPubkey.isBlank()) {
            // 未进入签名环节 ⇒ 确定未动账，可按 FAILED 安全重试。
            return OnChainResult.failure("Exchange-wallet platformPubkey not configured; "
                    + "refund cannot be signed without the platform hot-wallet key", false);
        }
        if (signingApprovalExecutionService == null) {
            // fail-closed：没有审批执行服务就无法区分 2001 与失败，且尚未签名 ⇒ 确定未动账。
            return OnChainResult.failure(
                    "SigningApprovalExecutionService not injected; refund execution refused", false);
        }

        // B-01 修复：不再吞掉异常返回 null（调用方会误以为退款成功）。
        // 签名服务调用异常可能发生在签名/广播之后，资金状态未知 ⇒ 向上抛出，
        // 由三阶段模板标记 RECONCILIATION_NEEDED（非终态、禁止自动重放）。
        // requestKey 与 PaymentRefundApprovalReconciler 使用的键一致，保证同一笔退款
        // 的审批链接只有一条、重试能推进到已执行结果。
        String requestKey = "execution:REFUND:refundNo:" + refundNo;
        SigningOutcome outcome;
        try {
            outcome = signingApprovalExecutionService.signOrAwait(
                    requestKey, "REFUND", platformPubkey, receiverPubkeyHash, amount, asset);
        } catch (RuntimeException e) {
            log.error("Refund transfer exception for order {}: {}", order.getOrderNo(), e.getMessage(), e);
            throw new RuntimeException("Refund transfer failed for order "
                    + order.getOrderNo() + ": " + e.getMessage(), e);
        }
        if (outcome.isExecuted()) {
            return OnChainResult.success(outcome.txHash(), false);
        }
        if (outcome.requiresManualVerification()) {
            return OnChainResult.executedUnverified(outcome.approvalId(), outcome.error());
        }
        if (outcome.isFailed()) {
            // SigningOutcome.isFailed 的契约是「确定未动账」（declaresNotExecuted /
            // 审批拒绝/过期等），因此可安全落 FAILED 并允许重试。
            return OnChainResult.failure(outcome.error() == null
                    ? "refund transfer failed" : outcome.error(), false);
        }
        return OnChainResult.awaitingApproval(outcome.approvalId());
    }
}
