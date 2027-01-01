package org.nexus.gateway.orchestration.service;

import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.metrics.ConnectorInflightMetrics;
import org.nexus.gateway.orchestration.connector.*;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionPersistenceService;
import org.nexus.gateway.orchestration.idempotency.PaymentRequestClaimService;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.routing.RoutingContext;
import org.nexus.gateway.orchestration.routing.RoutingDecision;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.routing.ai.MetricsCollector;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.nexus.gateway.resilience.ConnectorCircuitBreaker;
import org.nexus.gateway.resilience.ConnectorRateLimiter;
import org.nexus.gateway.risk.PaymentRequest;
import org.nexus.gateway.risk.PaymentRiskService;
import org.nexus.gateway.risk.RiskDecision;
import org.nexus.common.tracing.BusinessSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import io.micrometer.tracing.Tracer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Core orchestration service: creates payments, routes to connectors, handles failover.
 *
 * <p>P3-T5：在支付创建主链路添加业务 span（payment.create → payment.route →
 * payment.connector.submit → payment.webhook.notify），span 树结构见
 * docs/tracing-business-span.md。</p>
 *
 * <p><b>指标采集</b>：在每个 connector 调用前后用 {@link System#nanoTime()}
 * 计时（外层兜底），并结合 connector 自己回填的 {@code latencyMs / costBps}。
 * 任一字段为 0 时使用兜底值（外层计时 / {@code connector.feeBasisPoints()}）。
 * 最终值通过 {@link MetricsCollector#record} 喂给 AI 路由时间桶窗口（若 bean
 * 存在；AI 路由关闭时 MetricsCollector 未装配，本字段采集仅在 span 属性中可见）。</p>
 */
@Service
public class OrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(OrchestrationService.class);

    private final OrchestratedPaymentRepository repo;
    private final RoutingEngine routingEngine;
    private final ConnectorRegistry connectorRegistry;
    private final OrchestrationIdempotencyStore idempotencyStore;
    private final OrchestrationWebhookDispatcher webhookDispatcher;
    private final PaymentRiskService riskService;
    /** Micrometer Tracer：P3-T5 业务 span 注入。可为 null（测试环境降级 no-op）。 */
    private final Tracer tracer;
    /**
     * AI 路由指标采集器（可选）。仅当 {@code nexus.routing.ai.enabled=true} 时由
     * {@code AiRoutingConfiguration} 装配；关闭时本字段为 null，调用
     * {@link #recordConnectorOutcome} 会自动 no-op。
     */
    private final MetricsCollector metricsCollector;
    /** Spring 事件发布器。支付成功后发布 {@link PaymentCompletedEvent}，nexus-analytics 异步采集。 */
    private final ApplicationEventPublisher applicationEventPublisher;
    /** 链上结算确认服务（可选）。支付拿到链上 txHash 后触发确认记录创建；null 时 no-op。 */
    private final ChainSettlementConfirmationService settlementConfirmationService;
    /**
     * Connector 级熔断器（可选，null 时全部计数 no-op）。仅 {@link FailureKind#UNAVAILABLE}
     * 计入失败（板 20261110-1511 裁决 ③ 第 2 步）；DECLINE/CONFIG 不计，避免业务拒绝
     * 误熔健康通道。
     */
    private final ConnectorCircuitBreaker circuitBreaker;
    /** 连接器在途并发计数（A5：gateway 生产代码此前零计数；null 时降级为 no-op）。 */
    private final ConnectorInflightMetrics inflightMetrics;
    /** 出口限流器（默认关闭；null / disabled 时恒放行）。拒绝走 failover，不进熔断。 */
    private final ConnectorRateLimiter rateLimiter;
    /** 限流拒绝累计（进程生命周期；监控用，详见 slo 口径后续登记）。 */
    private final AtomicLong rateLimitDenied = new AtomicLong();
    /**
     * Provider-state transition gate. Optional setter keeps the many direct
     * unit-test constructors source-compatible; Spring always injects it.
     */
    private PaymentCallbackService paymentCallbackService;

    /** Optional durable completion outbox (Spring-production path). */
    private PaymentCompletionOutboxService completionOutboxService;

    /** Optional transactional save+outbox helper (Spring-production path). */
    private PaymentCompletionPersistenceService completionPersistenceService;

    /** Optional durable pre-channel idempotency claim (Spring-production path). */
    private PaymentRequestClaimService paymentRequestClaimService;

    @Autowired
    public OrchestrationService(OrchestratedPaymentRepository repo,
                                RoutingEngine routingEngine,
                                ConnectorRegistry connectorRegistry,
                                OrchestrationIdempotencyStore idempotencyStore,
                                OrchestrationWebhookDispatcher webhookDispatcher,
                                PaymentRiskService riskService,
                                Tracer tracer,
                                @Autowired(required = false) MetricsCollector metricsCollector,
                                ApplicationEventPublisher applicationEventPublisher,
                                @Autowired(required = false) ChainSettlementConfirmationService settlementConfirmationService,
                                @Autowired(required = false) ConnectorCircuitBreaker circuitBreaker,
                                @Autowired(required = false) ConnectorInflightMetrics inflightMetrics,
                                @Autowired(required = false) ConnectorRateLimiter rateLimiter) {
        this.repo = repo;
        this.routingEngine = routingEngine;
        this.connectorRegistry = connectorRegistry;
        this.idempotencyStore = idempotencyStore;
        this.webhookDispatcher = webhookDispatcher;
        this.riskService = riskService;
        this.tracer = tracer;
        this.metricsCollector = metricsCollector;
        this.applicationEventPublisher = applicationEventPublisher;
        this.settlementConfirmationService = settlementConfirmationService;
        this.circuitBreaker = circuitBreaker;
        this.inflightMetrics = inflightMetrics;
        this.rateLimiter = rateLimiter;
    }

    @Autowired(required = false)
    public void setPaymentCallbackService(PaymentCallbackService paymentCallbackService) {
        this.paymentCallbackService = paymentCallbackService;
    }

    @Autowired(required = false)
    public void setCompletionOutboxService(PaymentCompletionOutboxService completionOutboxService) {
        this.completionOutboxService = completionOutboxService;
    }

    @Autowired(required = false)
    public void setCompletionPersistenceService(PaymentCompletionPersistenceService completionPersistenceService) {
        this.completionPersistenceService = completionPersistenceService;
    }

    @Autowired(required = false)
    public void setPaymentRequestClaimService(PaymentRequestClaimService paymentRequestClaimService) {
        this.paymentRequestClaimService = paymentRequestClaimService;
    }

    /**
     * 测试用兼容构造器：不注入 Tracer 与 MetricsCollector（业务 span 降级为 no-op，指标采集跳过）。
     */
    public OrchestrationService(OrchestratedPaymentRepository repo,
                                RoutingEngine routingEngine,
                                ConnectorRegistry connectorRegistry,
                                OrchestrationIdempotencyStore idempotencyStore,
                                OrchestrationWebhookDispatcher webhookDispatcher,
                                PaymentRiskService riskService) {
        this(repo, routingEngine, connectorRegistry, idempotencyStore,
                webhookDispatcher, riskService, null, null, null, null, null, null, null);
    }

    /**
     * 测试用兼容构造器：不注入 MetricsCollector（AI 路由关闭场景）。
     */
    public OrchestrationService(OrchestratedPaymentRepository repo,
                                RoutingEngine routingEngine,
                                ConnectorRegistry connectorRegistry,
                                OrchestrationIdempotencyStore idempotencyStore,
                                OrchestrationWebhookDispatcher webhookDispatcher,
                                PaymentRiskService riskService,
                                Tracer tracer) {
        this(repo, routingEngine, connectorRegistry, idempotencyStore,
                webhookDispatcher, riskService, tracer, null, null, null, null, null, null);
    }

    // P1（2026-09-17 修复）：此处**不得**标注 @Transactional。
    //
    // 原实现在整个 createPayment 上加了 @Transactional，而方法体内包含
    // 连接器 failover 循环（connector.createPayment(req) —— 对 PSP 的外部 HTTP 调用，
    // 失败时逐个重试）。于是数据库连接与事务被持有到全部外部调用结束，
    // 单次请求可能占用数秒至数十秒：
    //   · 连接池被长事务占满 → 并发能力随 PSP 延迟劣化
    //   · 部分数据库下还会持有行锁，阻塞同商户的其他写操作
    //
    // 移除后，每次 repo.save() 由 Spring Data 自身的事务独立提交，
    // 事务边界收缩为「单次写库」，不再跨越任何网络 I/O。
    //
    // 为何不会削弱一致性：本方法内除 repo.save()（数据库）外，
    // idempotencyStore.record() 走 Redis、webhookDispatcher.dispatch() 为异步投递，
    // 两者本就**不受数据库事务管辖**（Redis 写入不会随 DB 回滚而撤销）。
    // 即「save + record 原子」这一保证在原实现下也并不存在，
    // 因此移除外层事务不改变任何真实的原子性语义。
    /**
     * 受理支付（兼容重载）：不含链上收/付款地址，等价于传 null。
     *
     * <p>链上支付请用 {@link #createPayment(Long, long, String, String, String, String, String, String, String, String)}
     * ——法币渠道不需要地址，链渠道（chain/consortium）没有收款地址必然失败。</p>
     */
    public OrchestratedPayment createPayment(Long merchantId, long amount, String currency,
                                              String description, String notifyUrl,
                                              String preferredConnector, String metadata,
                                              String requestId) {
        return createPayment(merchantId, amount, currency, description, notifyUrl,
                preferredConnector, metadata, requestId, null, null);
    }

    /**
     * 受理支付（P0 修复 2026-10-09：补收/付款地址透传）。
     *
     * <p>此前该方法没有地址参数，构造 {@link ConnectorPaymentRequest} 时不带地址，
     * 而 chain/consortium 连接器第一件事就是 {@code addressToPubkeyHash(payeeAddress)}
     * ——地址缺失 → 返回 "invalid payee address" → 路由 failover 静默落到 mock 连接器
     * （返回 {@code mock_tx_*} 假哈希并标记 SUCCEEDED）。即"真实链上支付从未跑通过，
     * 且失败会伪装成成功"。现地址随支付单持久化并透传到每个候选连接器。</p>
     *
     * @param payerAddress 付款方地址（链上支付必填；法币渠道可空）
     * @param payeeAddress 收款方地址（链上支付必填；法币渠道可空）
     */
    public OrchestratedPayment createPayment(Long merchantId, long amount, String currency,
                                              String description, String notifyUrl,
                                              String preferredConnector, String metadata,
                                              String requestId,
                                              String payerAddress, String payeeAddress) {
        // 抢到占位才走到动账；catch 子句据此决定是否需要释放（声明在 try 之外，
        // 否则 catch 看不到作用域内的局部变量）。
        boolean claimed = false;
        boolean dbClaimed = false;
        // Deterministic per merchant+request_id: a retry after a lease TTL expiry
        // (or another replica racing the same client request) uses the same
        // provider out_trade_no/order id, so provider-side idempotency still
        // protects against a duplicate charge. Null request_id keeps random ids.
        String paymentId = paymentIdFor(merchantId, requestId);
        final String idemKey = requestId == null || requestId.isBlank()
                ? null : scopedRequestKey(merchantId, requestId);
        // P3-T5：支付创建主 span（payment.create），覆盖整个支付全链路
        try (BusinessSpan rootSpan = BusinessSpan.start(tracer, "payment.create")
                .attr("payment.merchant.id", merchantId)
                .attr("payment.amount", amount)
                .attr("payment.currency", currency)
                .attr("payment.request.id", requestId)) {

            // Idempotency is scoped per merchant and backed by BOTH Redis and the DB.
            // Redis is a 24h cache; the durable DB row must still win after TTL expiry,
            // otherwise a retry would call the connector again for the same request_id.
            if (idemKey != null) {
                String existingPaymentId = idempotencyStore.checkDuplicate(idemKey);
                if (existingPaymentId != null) {
                    OrchestratedPayment existing = repo.findById(existingPaymentId).orElse(null);
                    if (existing != null) {
                        log.info("Idempotent replay: requestId={} -> existing paymentId={}",
                                requestId, existingPaymentId);
                        rootSpan.attr("payment.id", existingPaymentId)
                                .attr("payment.idempotent", true);
                        return existing;
                    }
                }

                // Durable replay: Redis may have expired/been flushed while the payment row
                // still exists. Only same merchant + same request_id may match.
                OrchestratedPayment byRequest = repo.findByMerchantIdAndRequestId(merchantId, requestId)
                        .orElse(null);
                if (byRequest != null) {
                    repopulateIdempotencyMapping(idemKey, byRequest.getId());
                    rootSpan.attr("payment.id", byRequest.getId())
                            .attr("payment.idempotent", true);
                    return byRequest;
                }

                if (!idempotencyStore.tryClaim(idemKey)) {
                    // P1（2026-10-12）：原先是入口 checkDuplicate（读）+ persist 内
                    // record（写），而 persist 在渠道调用**之后** —— 并发两个同
                    // requestId 双双读到 null，各自调一次渠道；走 ChainConnector 即
                    // 链上真实转账两次。占位提前到渠道之前，由底层 putIfAbsent
                    // （Redis SET NX / CHM CAS）一次性裁决，与 OrderServiceImpl:87、
                    // PaymentCallbackController:209 已有的原子语义对齐。
                    String racedPaymentId = idempotencyStore.checkDuplicate(idemKey);
                    OrchestratedPayment raced = racedPaymentId == null
                            ? null : repo.findById(racedPaymentId).orElse(null);
                    if (raced == null) {
                        raced = repo.findByMerchantIdAndRequestId(merchantId, requestId).orElse(null);
                        if (raced != null) {
                            repopulateIdempotencyMapping(idemKey, raced.getId());
                        }
                    }
                    if (raced != null) {
                        log.info("Idempotent replay after race: requestId={} -> paymentId={}",
                                requestId, raced.getId());
                        rootSpan.attr("payment.id", raced.getId())
                                .attr("payment.idempotent", true);
                        return raced;
                    }
                    // 对手仍持占位（还没落库）：拒绝，绝不再次动账。
                    // GlobalExceptionHandler:25-28 把 IllegalStateException 映射为 409，
                    // 调用方用同一 requestId 重试即可拿到胜者结果。
                    throw new IllegalStateException(
                            "Duplicate payment request in flight for requestId=" + requestId);
                } else {
                    claimed = true;
                    // Redis expired and two requests both observed no DB row before either
                    // finished: re-check after winning the claim so only one can proceed.
                    OrchestratedPayment committed = repo.findByMerchantIdAndRequestId(merchantId, requestId)
                            .orElse(null);
                    if (committed != null) {
                        repopulateIdempotencyMapping(idemKey, committed.getId());
                        claimed = false;
                        rootSpan.attr("payment.id", committed.getId())
                                .attr("payment.idempotent", true);
                        return committed;
                    }
                }
            }

            rootSpan.attr("payment.id", paymentId);

            // Durable pre-channel claim: closes the Redis-loss race where both
            // requests see no DB payment and both call a PSP before the unique
            // (merchant_id, request_id) row is written.
            if (idemKey != null && paymentRequestClaimService != null) {
                PaymentRequestClaimService.Acquisition acquisition =
                        paymentRequestClaimService.tryAcquire(merchantId, requestId, paymentId);
                if (!acquisition.acquired()) {
                    if (acquisition.existingPaymentId() != null) {
                        OrchestratedPayment existing = repo.findById(acquisition.existingPaymentId()).orElse(null);
                        if (existing != null) {
                            repopulateIdempotencyMapping(idemKey, existing.getId());
                            claimed = false;
                            rootSpan.attr("payment.id", existing.getId())
                                    .attr("payment.idempotent", true);
                            return existing;
                        }
                    }
                    throw new IllegalStateException(
                            "Duplicate payment request in flight for requestId=" + requestId);
                }
                dbClaimed = true;
            }

            // Risk gate: evaluate before routing to connectors. REJECTED/FROZEN -> FAILED immediately.
            PaymentRequest riskRequest = new PaymentRequest(
                    merchantId, null, BigDecimal.valueOf(amount), currency);
            riskRequest.setIdempotencyKey(requestId);
            RiskDecision riskDecision = riskService.evaluatePayment(riskRequest);

            OrchestratedPayment payment = new OrchestratedPayment();
            payment.setId(paymentId);
            payment.setMerchantId(merchantId);
            payment.setAmount(amount);
            payment.setCurrency(currency);
            payment.setDescription(description);
            payment.setNotifyUrl(notifyUrl);
            payment.setMetadata(metadata);
            payment.setRequestId(requestId);
            payment.setPayerAddress(payerAddress);
            payment.setPayeeAddress(payeeAddress);
            payment.setRoutingStrategy(preferredConnector != null ? "explicit" : "priority");

            if (riskDecision == RiskDecision.REJECTED || riskDecision == RiskDecision.FROZEN) {
                payment.setStatus(OrchPaymentStatus.FAILED);
                persist(requestId, payment);
                log.warn("Orchestrated payment rejected by risk control: paymentId={}, merchantId={}, decision={}",
                        paymentId, merchantId, riskDecision);
                rootSpan.attr("payment.status", "FAILED")
                        .attr("payment.risk.decision", riskDecision.name())
                        .error(null);
                return payment;
            }
            if (riskDecision == RiskDecision.PENDING_REVIEW) {
                log.info("Orchestrated payment flagged for manual risk review: paymentId={}, merchantId={}",
                        paymentId, merchantId);
                rootSpan.attr("payment.risk.decision", "PENDING_REVIEW");
            }

            payment.setStatus(OrchPaymentStatus.CREATED);

            // P3-T5：路由决策 span（payment.route）。Wave 16：走 resolveDetailed 全量决策流
            // （MULTI_OBJECTIVE 评分 / 降级链 / A/B 实验分流 / 决策审计），decisionId 供
            // 支付完成后回填 outcome（engine 内部完成审计，本类只透传）。
            List<PaymentConnector> connectors;
            String routeDecisionId;
            try (BusinessSpan routeSpan = BusinessSpan.start(tracer, "payment.route")
                    .attr("payment.id", paymentId)
                    .attr("payment.currency", currency)
                    .attr("payment.amount", amount)) {
                RoutingDecision routeDecision = routingEngine.resolveDetailed(
                        RoutingContext.ofPayment(paymentId, merchantId,
                                BigDecimal.valueOf(amount), currency, preferredConnector));
                connectors = routeDecision.connectors();
                routeDecisionId = routeDecision.decisionId();
                routeSpan.attr("payment.route.strategy", routeDecision.strategy())
                        .attr("payment.route.connectors", connectors.stream()
                                .map(PaymentConnector::getId).toList().toString());
            }

            if (connectors.isEmpty()) {
                payment.setStatus(OrchPaymentStatus.FAILED);
                persist(requestId, payment);
                log.warn("No connectors available for payment {}", paymentId);
                rootSpan.attr("payment.status", "FAILED").error(null);
                return payment;
            }

            // Try connectors in order (failover)
            // P0 修复（2026-10-09）：收/付款地址必须随请求透传——chain/consortium
            // 连接器依赖 payeeAddress 构造链上交易，缺失即 "invalid payee address"。
            ConnectorPaymentRequest req = new ConnectorPaymentRequest(paymentId, amount, currency, description);
            req.setPayerAddress(payerAddress);
            req.setPayeeAddress(payeeAddress);
            for (PaymentConnector connector : connectors) {
                // 出口限流（2026-11-17）：默认关闭；开启且本周期配额用尽时跳过该
                // connector 走 failover。语义与 DECLINE 同级：不进熔断器（本地节流
                // ≠ 渠道不可用）、不喂 AI 路由（连接器未被真调）、留 span 审计属性。
                if (rateLimiter != null
                        && !rateLimiter.tryAcquire(connector.getId(), connector.getType())) {
                    log.warn("Connector {} rate-limited for payment {}, trying next",
                            connector.getId(), paymentId);
                    rateLimitDenied.incrementAndGet();
                    try (BusinessSpan rlSpan = BusinessSpan.start(tracer, "payment.connector.ratelimited")
                            .attr("payment.id", paymentId)
                            .attr("payment.connector.id", connector.getId())) {
                        // span 仅作审计轨迹；无内容事件
                    }
                    continue;
                }
                // P3-T5：连接器提交 span（payment.connector.submit）
                try (BusinessSpan connSpan = BusinessSpan.start(tracer, "payment.connector.submit")
                        .attr("payment.id", paymentId)
                        .attr("payment.connector.id", connector.getId())) {
                    // 外层兜底计时（connector 自身可能未回填 latencyMs）
                    long t0 = System.nanoTime();
                    ConnectorPaymentResult result;
                    if (inflightMetrics != null) {
                        inflightMetrics.start(connector.getId());
                    }
                    try {
                        result = connector.createPayment(req);
                    } catch (RuntimeException e) {
                        long elapsedNanos = System.nanoTime() - t0;
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
                        log.error("Connector {} threw exception for payment {}: {}",
                                connector.getId(), paymentId, e.getMessage());
                        // 异常也喂给 AI 路由（成本 = 0，延迟 = 已耗时）
                        recordConnectorOutcome(connector.getId(), false, elapsedMs, 0);
                        recordBreakerOnException(connector.getId(), elapsedNanos, e);
                        connSpan.attr("payment.connector.latency_ms", elapsedMs)
                                .attr("payment.connector.error", e.getMessage())
                                .error(e);
                        payment.setConnectorId(connector.getId());
                        payment.setStatus(OrchPaymentStatus.PROCESSING);
                        payment.setFailureKind(FailureKind.UNKNOWN.name());
                        payment.setFailureReason(truncateFailure("connector outcome unknown: "
                                + e.getClass().getSimpleName() + ": " + e.getMessage()));
                        payment.setLatencyMs(elapsedMs);
                        persist(requestId, payment);
                        routingEngine.recordRouteOutcome(routeDecisionId, false);
                        rootSpan.attr("payment.connector.id", connector.getId())
                                .attr("payment.status", payment.getStatus().name())
                                .attr("payment.connector.failure_kind", FailureKind.UNKNOWN.name())
                                .error(e);
                        return payment;
                    } finally {
                        if (inflightMetrics != null) {
                            inflightMetrics.end(connector.getId());
                        }
                    }
                    long elapsedNanos = System.nanoTime() - t0;
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
                    if (result == null) {
                        recordConnectorOutcome(connector.getId(), false, elapsedMs, 0);
                        connSpan.attr("payment.connector.latency_ms", elapsedMs)
                                .attr("payment.connector.error", "connector returned null")
                                .error(null);
                        payment.setConnectorId(connector.getId());
                        payment.setStatus(OrchPaymentStatus.PROCESSING);
                        payment.setFailureKind(FailureKind.UNKNOWN.name());
                        payment.setFailureReason("connector returned null; outcome unknown");
                        payment.setLatencyMs(elapsedMs);
                        persist(requestId, payment);
                        routingEngine.recordRouteOutcome(routeDecisionId, false);
                        rootSpan.attr("payment.connector.id", connector.getId())
                                .attr("payment.status", payment.getStatus().name())
                                .attr("payment.connector.failure_kind", FailureKind.UNKNOWN.name());
                        return payment;
                    }
                    if (result.getLatencyMs() <= 0) {
                        result.setLatencyMs(elapsedMs);
                    }
                    if (result.getCostBps() <= 0) {
                        result.setCostBps(connector.feeBasisPoints());
                    }
                    connSpan.attr("payment.connector.latency_ms", result.getLatencyMs())
                            .attr("payment.connector.cost_bps", result.getCostBps());

                    if (result.isSuccess()) {
                        payment.setConnectorId(connector.getId());
                        payment.setConnectorPaymentId(result.getConnectorPaymentId());
                        payment.setTransactionHash(result.getTransactionHash());
                        payment.setStatus(mapStatus(result.getStatus()));
                        if (result.getStatus() == PaymentStatus.SUCCEEDED) {
                            payment.setConfirmedAt(Instant.now());
                        }
                        // 持久化延迟/成本可观测字段（用于历史审计与报表）
                        payment.setLatencyMs(result.getLatencyMs());
                        payment.setCostBps(result.getCostBps());
                        boolean completionPersistedAtomically = false;
                        if (result.getStatus() == PaymentStatus.SUCCEEDED
                                && completionPersistenceService != null
                                && completionOutboxService != null) {
                            try {
                                payment = completionPersistenceService.saveSucceededWithCompletion(payment);
                                afterPersist(requestId, payment);
                                completionPersistedAtomically = true;
                            } catch (RuntimeException outboxError) {
                                log.warn("Atomic save+completion outbox failed for {}; "
                                                + "falling back to separate persist/enqueue: {}",
                                        paymentId, outboxError.getMessage());
                            }
                        }
                        if (!completionPersistedAtomically) {
                            persist(requestId, payment);
                        }
                        log.info("Payment {} routed to connector {} -> status={} (latency={}ms, cost={}bps)",
                                paymentId, connector.getId(), result.getStatus(),
                                result.getLatencyMs(), result.getCostBps());
                        recordConnectorOutcome(connector.getId(), true, result.getLatencyMs(), result.getCostBps());
                        recordBreakerSuccess(connector.getId(), elapsedNanos);
                        routingEngine.recordRouteOutcome(routeDecisionId, true);
                        // Only a confirmed SUCCEEDED result is completion. PROCESSING means
                        // the PSP accepted the request but the payer has not paid yet;
                        // publishing here used to create clearing orders for unpaid payments.
                        boolean completionHandledByOutbox = completionPersistedAtomically;
                        if (result.getStatus() == PaymentStatus.SUCCEEDED) {
                            if (completionOutboxService != null && !completionPersistedAtomically) {
                                try {
                                    completionOutboxService.enqueue(payment);
                                    completionHandledByOutbox = true;
                                } catch (RuntimeException outboxError) {
                                    log.warn("Completion outbox enqueue failed for {}, falling back to direct event: {}",
                                            paymentId, outboxError.getMessage());
                                }
                            }
                            if (completionHandledByOutbox) {
                                try {
                                    completionOutboxService.dispatchNow(payment.getId());
                                } catch (RuntimeException dispatchError) {
                                    log.warn("Immediate completion outbox dispatch failed for {}: {}",
                                            paymentId, dispatchError.getMessage());
                                }
                            }
                            if (!completionHandledByOutbox) {
                                publishPaymentCompleted(payment, result.getTransactionHash(),
                                        result.getLatencyMs(), result.getCostBps());
                            }
                        }
                        // 链上 txHash 非空才触发：法币渠道无链上交易，fail-closed 口径不变。
                        // When the outbox handled completion, its dispatcher performs this
                        // idempotent confirmation so the direct path must not duplicate it.
                        if (!completionHandledByOutbox) {
                            initiateSettlementConfirmation(paymentId, result.getTransactionHash());
                        }
                        rootSpan.attr("payment.connector.id", connector.getId())
                                .attr("payment.status", payment.getStatus().name())
                                .attr("payment.connector.latency_ms", result.getLatencyMs())
                                .attr("payment.connector.cost_bps", result.getCostBps());
                        if (result.getTransactionHash() != null) {
                            rootSpan.attr("payment.tx.hash", result.getTransactionHash());
                        }
                        return payment;
                    }
                    log.warn("Connector {} rejected payment {}: {}",
                            connector.getId(), paymentId, result.getErrorMessage());
                    recordConnectorOutcome(connector.getId(), false, result.getLatencyMs(), result.getCostBps());
                    recordBreakerOnFailure(connector.getId(), elapsedNanos, result);
                    connSpan.attr("payment.connector.error", result.getErrorMessage());
                    if (!result.getFailureKind().isSafeToFailover()) {
                        payment.setConnectorId(connector.getId());
                        payment.setConnectorPaymentId(result.getConnectorPaymentId());
                        payment.setTransactionHash(result.getTransactionHash());
                        payment.setStatus(OrchPaymentStatus.PROCESSING);
                        payment.setFailureKind(result.getFailureKind().name());
                        payment.setFailureReason(truncateFailure(result.getErrorMessage()));
                        payment.setLatencyMs(result.getLatencyMs());
                        payment.setCostBps(result.getCostBps());
                        persist(requestId, payment);
                        routingEngine.recordRouteOutcome(routeDecisionId, false);
                        rootSpan.attr("payment.connector.id", connector.getId())
                                .attr("payment.status", payment.getStatus().name())
                                .attr("payment.connector.failure_kind", result.getFailureKind().name());
                        return payment;
                    }
                }
            }

            // All connectors failed
            payment.setStatus(OrchPaymentStatus.FAILED);
            persist(requestId, payment);
            log.error("All connectors failed for payment {}", paymentId);
            routingEngine.recordRouteOutcome(routeDecisionId, false);
            rootSpan.attr("payment.status", "FAILED").error(null);
            return payment;
        } catch (RuntimeException e) {
            // P1（2026-10-12）：占位之后任何异常都必须释放，否则该 requestId 永久停在
            // IN_FLIGHT —— 后续同 key 请求一律 409 且无法自愈（OrderServiceImpl:133-140
            // 同日同款缺陷的处置）。释放失败不吞原异常：原判错更该被调用方看到。
            // 四条正常出口（风控拒绝 / 无连接器 / 渠道成功 / 全渠道失败）都经
            // persist() 把占位换成真实 paymentId，故此处只会见到异常路径。
            if (claimed) {
                try {
                    idempotencyStore.releaseClaim(idemKey);
                } catch (RuntimeException releaseFailure) {
                    e.addSuppressed(releaseFailure);
                }
            }
            if (dbClaimed) {
                try {
                    paymentRequestClaimService.release(merchantId, requestId, paymentId);
                } catch (RuntimeException releaseFailure) {
                    e.addSuppressed(releaseFailure);
                }
            }
            throw e;
        }
    }

    public OrchestratedPayment getPayment(String paymentId) {
        return repo.findById(paymentId).orElse(null);
    }

    public Page<OrchestratedPayment> listPayments(Long merchantId, String status, int page, int size) {
        PageRequest pr = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        if (status != null && !status.isBlank()) {
            return repo.findByMerchantIdAndStatus(merchantId, OrchPaymentStatus.valueOf(status.toUpperCase()), pr);
        }
        return repo.findByMerchantId(merchantId, pr);
    }

    // P1（2026-09-17 修复）：同 createPayment，此处不得标注 @Transactional。
    // 方法体内 connector.queryPayment(...)（第 324 行）是对 PSP 的外部 HTTP 调用，
    // 原实现将其包在事务中 → 事务持有数据库连接等待网络往返。
    // 移除后 repo.save() 由 Spring Data 自身事务独立提交，事务不跨越网络 I/O。
    public OrchestratedPayment refreshStatus(String paymentId) {
        // P3-T5：支付状态刷新 span（payment.status.refresh）
        try (BusinessSpan span = BusinessSpan.start(tracer, "payment.status.refresh")
                .attr("payment.id", paymentId)) {
            OrchestratedPayment payment = repo.findById(paymentId).orElse(null);
            if (payment == null) {
                span.attr("payment.found", false);
                return null;
            }
            span.attr("payment.status", payment.getStatus().name());
            if (payment.getStatus() == OrchPaymentStatus.SUCCEEDED
                    || payment.getStatus() == OrchPaymentStatus.FAILED
                    || payment.getStatus() == OrchPaymentStatus.CANCELLED
                    || payment.getStatus() == OrchPaymentStatus.EXPIRED
                    || payment.getStatus() == OrchPaymentStatus.REFUNDED) {
                return payment;
            }
            PaymentConnector connector = connectorRegistry.get(payment.getConnectorId()).orElse(null);
            if (connector == null) {
                span.attr("payment.connector.available", false);
                return payment;
            }
            if (payment.getConnectorPaymentId() == null || payment.getConnectorPaymentId().isBlank()) {
                span.attr("payment.connector.queryable", false);
                return payment;
            }

            long t0 = System.nanoTime();
            PaymentStatus status = connector.queryPayment(payment.getConnectorPaymentId());
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            if (status == PaymentStatus.UNKNOWN) {
                // 三态化（2027-01-01 审计 P1）：查询结果不明 ≠ 失败（查询异常/无凭据/
                // 本地缓存无记录/无法识别的 PSP 状态都落这里）。保持支付现状
                // （PROCESSING），不推进、不落 FAILED、不发 webhook；等下次刷新、
                // 异步回调或人工核对来收口。
                span.attr("payment.connector.query", "UNKNOWN")
                        .attr("payment.connector.latency_ms", elapsedMs);
                return payment;
            }
            payment.setStatus(mapStatus(status));
            if (status == PaymentStatus.SUCCEEDED && payment.getConfirmedAt() == null) {
                payment.setConfirmedAt(Instant.now());
            }
            OrchestratedPayment saved;
            if (paymentCallbackService != null) {
                // Locks the row, applies monotonic transition, and schedules webhook,
                // PaymentCompletedEvent (→ clearing) and settlement confirmation after commit.
                saved = paymentCallbackService.save(payment);
            } else {
                saved = repo.save(payment);
                webhookDispatcher.dispatch(saved);
            }
            span.attr("payment.status.new", saved.getStatus().name())
                    .attr("payment.connector.latency_ms", elapsedMs);
            return saved;
        }
    }

    /**
     * Persist the payment, record the idempotency mapping (if a request_id was
     * supplied), and arrange the merchant webhook for the resulting status.
     * With the persistence helper available, non-SUCCEEDED payment state and its
     * status-webhook outbox row commit atomically; SUCCEEDED uses the completion
     * outbox. Without the helper the legacy in-process dispatch remains.
     *
     * <p>P1（2026-09-17）：原注释为 "within the surrounding transaction"，
     * 但 createPayment / refreshStatus 已移除方法级 @Transactional
     * （避免事务跨越 PSP 外部 HTTP 调用），故此处不再有外层事务。
     * {@code repo.save()} 由 Spring Data 自身事务独立提交。</p>
     */
    private void persist(String requestId, OrchestratedPayment payment) {
        OrchestratedPayment saved;
        if (completionPersistenceService != null
                && payment.getStatus() != null
                && payment.getStatus() != OrchPaymentStatus.SUCCEEDED) {
            saved = completionPersistenceService.saveWithWebhookOutbox(payment);
        } else {
            saved = repo.save(payment);
        }
        afterPersist(requestId, saved);
    }

    private void afterPersist(String requestId, OrchestratedPayment saved) {
        if (requestId != null && !requestId.isBlank()) {
            idempotencyStore.record(scopedRequestKey(saved.getMerchantId(), requestId), saved.getId());
        }
        boolean durableStatusWebhook = completionPersistenceService != null
                && saved.getStatus() != null
                && saved.getStatus() != OrchPaymentStatus.SUCCEEDED;
        if (!durableStatusWebhook) {
            webhookDispatcher.dispatch(saved);
        }
    }

    /**
     * Merchant namespaced idempotency key. Never share a key across tenants:
     * the old global key let one merchant's request_id replay another's payment.
     */
    static String scopedRequestKey(Long merchantId, String requestId) {
        return "m" + (merchantId != null ? merchantId : "unknown") + ":" + requestId;
    }

    static String paymentIdFor(Long merchantId, String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return "pay_" + UUID.randomUUID().toString().replace("-", "");
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((merchantId + "\u0000" + requestId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "pay_" + java.util.HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Best-effort cache repopulation; DB replay must still succeed if Redis is down. */
    private void repopulateIdempotencyMapping(String idemKey, String paymentId) {
        try {
            idempotencyStore.record(idemKey, paymentId);
        } catch (RuntimeException e) {
            log.warn("Idempotency cache repopulation failed for {}: {}", idemKey, e.getMessage());
        }
    }

    /**
     * 把 connector 调用结果喂给 AI 路由时间桶窗口。MetricsCollector 未注入时 no-op
     * （AI 路由关闭 / 测试环境）。
     */
    private void recordConnectorOutcome(String connectorId, boolean success, long latencyMs, int costBps) {
        if (metricsCollector == null) return;
        try {
            metricsCollector.record(connectorId, success, latencyMs, costBps);
        } catch (RuntimeException e) {
            log.warn("MetricsCollector.record failed for {}: {}", connectorId, e.getMessage());
        }
    }

    /**
     * 熔断计数（已分类失败结果）：仅 UNAVAILABLE 计入，DECLINE/CONFIG 不计
     * （连续业务拒绝不得熔掉健康通道）。breaker 缺失/异常时 no-op。
     */
    private void recordBreakerOnFailure(String connectorId, long durationNanos, ConnectorPaymentResult result) {
        if (circuitBreaker == null) return;
        try {
            circuitBreaker.recordClassifiedFailure(connectorId, durationNanos, result.getFailureKind());
        } catch (RuntimeException e) {
            log.warn("Circuit breaker failure recording failed for {}: {}", connectorId, e.getMessage());
        }
    }

    /** 熔断计数（异常路径）：异常经结构化分类，仅 UNAVAILABLE 计入；真实异常入事件流。 */
    private void recordBreakerOnException(String connectorId, long durationNanos, RuntimeException e) {
        if (circuitBreaker == null) return;
        try {
            if (FailureKind.countsAsBreakerFailure(ConnectorFailureClassifier.classify(e))) {
                circuitBreaker.recordFailure(connectorId, durationNanos, e);
            }
        } catch (RuntimeException ex) {
            log.warn("Circuit breaker failure recording failed for {}: {}", connectorId, ex.getMessage());
        }
    }

    /** 熔断计数（成功）：喂回滑动窗口，OPEN 到期后半开试探靠它恢复 CLOSED。breaker 缺失/异常时 no-op。 */
    private void recordBreakerSuccess(String connectorId, long durationNanos) {
        if (circuitBreaker == null) return;
        try {
            circuitBreaker.recordSuccess(connectorId, durationNanos);
        } catch (RuntimeException e) {
            log.warn("Circuit breaker success recording failed for {}: {}", connectorId, e.getMessage());
        }
    }

    /**
     * 落库前对 failure_reason 脱敏并截断（2027-01-01 security 复审 I-1）。
     *
     * <p>failure_reason 的输入是 connector 的原始异常消息（{@code e.getMessage()}）：
     * JDK HttpClient 在 apiKey 含 CR/LF/非 Latin-1 时抛
     * {@code IllegalArgumentException("invalid header value: \"Bearer sk_live_…\"")}——
     * 异常消息**含完整密钥**；RestTemplate 系的 {@code HttpStatusCodeException} 带
     * PSP 完整响应体、{@code ResourceAccessException} 带完整目标 URL（含 query 里
     * 的 apikey）。这些一律不得明文进 {@code orchestrated_payments.failure_reason}
     * （随 DB 备份/运营导出扩散）。原文只进受控日志；落库值先脱敏再截断。</p>
     */
    private static final java.util.regex.Pattern FAILURE_BEARER =
            java.util.regex.Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final java.util.regex.Pattern FAILURE_VENDOR_KEY =
            java.util.regex.Pattern.compile("\\b(s[k|r]_(?:live|test)_[A-Za-z0-9]+|pk_(?:live|test)_[A-Za-z0-9]+)\\b");
    private static final java.util.regex.Pattern FAILURE_SENSITIVE_PARAM =
            java.util.regex.Pattern.compile("(?i)(\\b(?:api[_-]?key|access[_-]?token|token|secret|password|passwd|signature|sign)\\s*[=:]\\s*)[^&\\s\"',;]+");
    /** JWT（三段 base64url）：整串替换——前两段常 <40 字符，LONG_TOKEN 单靠长度抓不全。 */
    private static final java.util.regex.Pattern FAILURE_JWT =
            java.util.regex.Pattern.compile("eyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    /** 长度 ≥ 40 的连续 base64/hex 串（裸密钥）；JWT 由 FAILURE_JWT 单独处理。
     *  不带嵌套量词——SpotBugs REDOS 门禁会拦 `(?:\.[...]+)*` 形态（2027-01-01 实测）。 */
    private static final java.util.regex.Pattern FAILURE_LONG_TOKEN =
            java.util.regex.Pattern.compile("\\b[A-Za-z0-9_-]{40,}\\b");
    private static final String REDACTED = "[REDACTED]";

    static String sanitizeFailureReason(String reason) {
        if (reason == null) {
            return null;
        }
        String s = reason;
        s = FAILURE_BEARER.matcher(s).replaceAll("Bearer " + REDACTED);
        s = FAILURE_VENDOR_KEY.matcher(s).replaceAll(REDACTED);
        s = FAILURE_SENSITIVE_PARAM.matcher(s).replaceAll("$1" + REDACTED);
        s = FAILURE_JWT.matcher(s).replaceAll(REDACTED);
        s = FAILURE_LONG_TOKEN.matcher(s).replaceAll(REDACTED);
        return s;
    }

    private static String truncateFailure(String reason) {
        if (reason == null) {
            return null;
        }
        String sanitized = sanitizeFailureReason(reason);
        return sanitized.length() <= 512 ? sanitized : sanitized.substring(0, 512);
    }

    /**
     * 支付成功后触发链上结算确认（写侧接线，板 20261108-1110 的 D3 验收阻塞）。
     *
     * <p>只在拿到链上交易哈希时触发——法币渠道没有链上 tx，不产生确认记录。
     * 幂等由 {@code ChainSettlementConfirmationService.existsByPaymentId} 保证
     * （同 paymentId 重复调用返回既有记录），故连接器 failover 重试与 webhook
     * 重放均安全。整体旁路：确认记录是观测/对账能力，创建失败只告警，
     * 绝不阻断支付主路径。</p>
     */
    private void initiateSettlementConfirmation(String paymentId, String txHash) {
        if (txHash == null || txHash.isBlank() || settlementConfirmationService == null) {
            return;
        }
        try {
            settlementConfirmationService.initiateConfirmation(paymentId, txHash);
        } catch (RuntimeException e) {
            log.warn("Settlement confirmation initiation failed for payment {}: {}",
                    paymentId, e.getMessage());
        }
    }

    /**
     * 发布支付完成事件，由 nexus-analytics 异步采集（进程内 Spring Event）。
     * paymentId 的 Long 值仅保留给旧事件消费者；资金身份键使用原始 orchestrationPaymentId。
     */
    private void publishPaymentCompleted(OrchestratedPayment p, String txHash,
                                          long latencyMs, int costBps) {
        if (applicationEventPublisher == null) return;
        try {
            Long paymentId = p.getId() != null ? (long) p.getId().hashCode() : null;
            applicationEventPublisher.publishEvent(new PaymentCompletedEvent(
                    this,
                    paymentId,
                    p.getId(),
                    BigDecimal.valueOf(p.getAmount()),
                    p.getCurrency(),
                    p.getConnectorId(),
                    p.getMerchantId(),
                    txHash,
                    // 2026-10-30（S1，板 20261029-2352 §F1）：原先传 null, null，
                    // 导致编排链路的 clearing_order.payee_address 恒为 NULL，
                    // 结算执行腿在贷账之后必然因「无可用收款地址」失败。
                    p.getPayerAddress(), p.getPayeeAddress(),
                    Instant.now(),
                    latencyMs,
                    costBps
            ));
        } catch (RuntimeException e) {
            log.warn("Failed to publish PaymentCompletedEvent for {}: {}", p.getId(), e.getMessage());
        }
    }

    private OrchPaymentStatus mapStatus(PaymentStatus ps) {
        return switch (ps) {
            case CREATED -> OrchPaymentStatus.CREATED;
            case PROCESSING -> OrchPaymentStatus.PROCESSING;
            case SUCCEEDED -> OrchPaymentStatus.SUCCEEDED;
            case FAILED -> OrchPaymentStatus.FAILED;
            case EXPIRED -> OrchPaymentStatus.EXPIRED;
            case CANCELLED -> OrchPaymentStatus.CANCELLED;
            case REFUNDED -> OrchPaymentStatus.REFUNDED;
            // UNKNOWN 在 refreshStatus 中已提前 return（保持现状）；此处兜底映射为
            // PROCESSING（绝不落 FAILED——「查不到」不是「失败」）。
            case UNKNOWN -> OrchPaymentStatus.PROCESSING;
        };
    }
}
