package org.nexus.gateway.orchestration.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.connector.*;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.idempotency.PaymentRequestClaimService;
import org.nexus.gateway.orchestration.routing.RoutingContext;
import org.nexus.gateway.orchestration.routing.RoutingDecision;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.routing.ai.MetricsCollector;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.nexus.gateway.resilience.ConnectorCircuitBreaker;
import org.nexus.gateway.risk.PaymentRequest;
import org.nexus.gateway.risk.PaymentRiskService;
import org.nexus.gateway.risk.RiskDecision;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import org.mockito.InOrder;

/**
 * {@link OrchestrationService} 单元测试：覆盖幂等重放、风控拒绝、路由空、
 * 连接器成功/失败/异常、refreshStatus 终态/非终态、listPayments、事件发布等分支。
 */
@ExtendWith(MockitoExtension.class)
class OrchestrationServiceTest {

    @Mock private OrchestratedPaymentRepository repo;
    @Mock private RoutingEngine routingEngine;
    @Mock private ConnectorRegistry connectorRegistry;
    @Mock private OrchestrationIdempotencyStore idempotencyStore;
    @Mock private OrchestrationWebhookDispatcher webhookDispatcher;
    @Mock private PaymentRiskService riskService;
    @Mock private MetricsCollector metricsCollector;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private ChainSettlementConfirmationService settlementConfirmationService;
    @Mock private ConnectorCircuitBreaker circuitBreaker;
    @Mock private PaymentRequestClaimService paymentRequestClaimService;

    private OrchestrationService service;

    @BeforeEach
    void setUp() {
        service = new OrchestrationService(repo, routingEngine, connectorRegistry,
                idempotencyStore, webhookDispatcher, riskService, null, metricsCollector,
                applicationEventPublisher, settlementConfirmationService, null, null, null);
        // P1-1（2026-10-12）配套改动：createPayment 现在必须**先原子占位**才走渠道。
        // 本类的 store 是 mock，putIfAbsent 语义未定义 ⇒ 默认返回 false 会被判成
        // "他人在途"而对 req-3 抛 IllegalStateException（409）。这里让占位默认放行；
        // 占位与并发的真实语义由 OrchestrationIdempotencyConcurrencyTest 用
        // 真实 InMemoryIdempotencyStore（CHM CAS）覆盖，不在这里用 mock 假装验过。
        // 必须 lenient()：本类多数用例根本不进占位分支，严格桩会因未使用而报错。
        lenient().when(idempotencyStore.tryClaim(anyString())).thenReturn(true);
    }

    /**
     * Wave 16：OrchestrationService 已切换至 resolveDetailed(RoutingContext)，
     * 本测试文件的引擎 stub 统一经由该工厂方法构造决策结果。
     * 注意：不得在 thenReturn 参数位置调用 mock 方法（会破坏 Mockito 全局 stubbing 状态），
     * 故 candidateIds 恒为空列表（被测断言只关心 connectors）。
     */
    private static RoutingDecision w16(List<PaymentConnector> connectors) {
        return new RoutingDecision(connectors, "test-rule", "PRIORITY",
                List.of(), new java.util.LinkedHashMap<>(), null, null, null);
    }

    // === createPayment: 幂等重放 ===

    @Test
    @DisplayName("createPayment: 相同 requestId 重放返回已存在支付")
    void createPayment_idempotentReplay() {
        OrchestratedPayment existing = samplePayment("pay_existing", OrchPaymentStatus.SUCCEEDED);
        when(idempotencyStore.checkDuplicate(OrchestrationService.scopedRequestKey(100L, "req-1")))
                .thenReturn("pay_existing");
        when(repo.findById("pay_existing")).thenReturn(Optional.of(existing));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "desc",
                "http://notify", null, null, "req-1");

        assertEquals("pay_existing", result.getId());
        verify(riskService, never()).evaluatePayment(any());
    }

    @Test
    @DisplayName("createPayment: DB 持久占位在飞时拒绝并发请求，不调用渠道")
    void createPayment_dbClaimInFlightRejectsBeforeConnector() {
        service.setPaymentRequestClaimService(paymentRequestClaimService);
        String key = OrchestrationService.scopedRequestKey(100L, "req-db-inflight");
        when(idempotencyStore.checkDuplicate(key)).thenReturn(null);
        when(repo.findByMerchantIdAndRequestId(100L, "req-db-inflight")).thenReturn(Optional.empty());
        when(paymentRequestClaimService.tryAcquire(eq(100L), eq("req-db-inflight"), anyString()))
                .thenReturn(PaymentRequestClaimService.Acquisition.inFlight());

        assertThrows(IllegalStateException.class, () -> service.createPayment(100L, 1000, "NEX",
                "desc", null, null, null, "req-db-inflight"));

        verify(riskService, never()).evaluatePayment(any());
        verify(idempotencyStore).releaseClaim(key);
        verify(paymentRequestClaimService, never()).release(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("createPayment: DB 占位发现胜者已落库则幂等返回，不再次动账")
    void createPayment_dbClaimExistingPaymentIsReplayed() {
        service.setPaymentRequestClaimService(paymentRequestClaimService);
        OrchestratedPayment existing = samplePayment("pay_claim_winner", OrchPaymentStatus.SUCCEEDED);
        String key = OrchestrationService.scopedRequestKey(100L, "req-db-winner");
        when(idempotencyStore.checkDuplicate(key)).thenReturn(null);
        when(repo.findByMerchantIdAndRequestId(100L, "req-db-winner")).thenReturn(Optional.empty());
        when(paymentRequestClaimService.tryAcquire(eq(100L), eq("req-db-winner"), anyString()))
                .thenReturn(PaymentRequestClaimService.Acquisition.existing("pay_claim_winner"));
        when(repo.findById("pay_claim_winner")).thenReturn(Optional.of(existing));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX",
                "desc", null, null, null, "req-db-winner");

        assertEquals("pay_claim_winner", result.getId());
        verify(riskService, never()).evaluatePayment(any());
        verify(idempotencyStore).record(key, "pay_claim_winner");
    }

    @Test
    @DisplayName("createPayment: 幂等命中但 repo 无记录则继续新建流程")
    void createPayment_idempotentHitButMissing() {
        when(idempotencyStore.checkDuplicate(OrchestrationService.scopedRequestKey(100L, "req-2")))
                .thenReturn("pay_ghost");
        when(repo.findById("pay_ghost")).thenReturn(Optional.empty());
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, "req-2");

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
    }

    @Test
    @DisplayName("createPayment: Redis 映射过期但 DB 同商户 request_id 仍在 -> 重放不调渠道")
    void createPayment_durableDbRequestIdReplayAfterRedisExpiry() {
        OrchestratedPayment existing = samplePayment("pay_db_replay", OrchPaymentStatus.SUCCEEDED);
        String key = OrchestrationService.scopedRequestKey(100L, "req-db");
        when(idempotencyStore.checkDuplicate(key)).thenReturn(null);
        when(repo.findByMerchantIdAndRequestId(100L, "req-db")).thenReturn(Optional.of(existing));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "desc",
                null, null, null, "req-db");

        assertEquals("pay_db_replay", result.getId());
        verify(idempotencyStore).record(key, "pay_db_replay");
        verify(riskService, never()).evaluatePayment(any());
    }

    @Test
    @DisplayName("createPayment: 商户 B 可复用商户 A 的 request_id，且不会读回 A 的支付")
    void createPayment_requestIdIsScopedPerMerchant() {
        OrchestratedPayment merchantA = samplePayment("pay_a", OrchPaymentStatus.SUCCEEDED);
        when(idempotencyStore.checkDuplicate(OrchestrationService.scopedRequestKey(100L, "shared-key")))
                .thenReturn("pay_a");
        when(repo.findById("pay_a")).thenReturn(Optional.of(merchantA));

        OrchestratedPayment a = service.createPayment(100L, 1000, "NEX", "a",
                null, null, null, "shared-key");
        assertEquals("pay_a", a.getId());

        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("stripe");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-b", PaymentStatus.SUCCEEDED));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(repo.findByMerchantIdAndRequestId(200L, "shared-key")).thenReturn(Optional.empty());

        OrchestratedPayment b = service.createPayment(200L, 1000, "USD", "b",
                null, null, null, "shared-key");

        assertNotEquals("pay_a", b.getId());
        verify(riskService).evaluatePayment(any());
        verify(connector).createPayment(any());
    }

    @Test
    @DisplayName("payment id: merchant+request_id 确定且跨商户隔离，空 request_id 保持随机")
    void paymentIdForRequestIdIsStableAndTenantScoped() {
        String first = OrchestrationService.paymentIdFor(100L, "req-ttl-1");
        String second = OrchestrationService.paymentIdFor(100L, "req-ttl-1");
        String otherMerchant = OrchestrationService.paymentIdFor(200L, "req-ttl-1");

        assertEquals(first, second);
        assertTrue(first.startsWith("pay_"));
        assertNotEquals(first, otherMerchant);
        assertNotEquals(OrchestrationService.paymentIdFor(100L, null),
                OrchestrationService.paymentIdFor(100L, null));
    }

    // === createPayment: 风控拒绝 ===

    @Test
    @DisplayName("createPayment: 风控 REJECTED -> FAILED")
    void createPayment_riskRejected() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.REJECTED);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
        verify(routingEngine, never()).resolveDetailed(any());
    }

    @Test
    @DisplayName("createPayment: 风控 FROZEN -> FAILED")
    void createPayment_riskFrozen() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.FROZEN);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
    }

    @Test
    @DisplayName("createPayment: 风控 PENDING_REVIEW 仍继续路由")
    void createPayment_riskPendingReview() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.PENDING_REVIEW);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
    }

    // === createPayment: 路由空 ===

    @Test
    @DisplayName("createPayment: 路由返回空列表 -> FAILED")
    void createPayment_noConnectors() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of()));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
    }

    // === createPayment: 连接器成功 ===

    @Test
    @DisplayName("createPayment: 首个连接器返回 SUCCEEDED -> SUCCEEDED + confirmedAt")
    void createPayment_firstConnectorSucceeded() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                "http://notify", "chain", null, "req-3");

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals("c-1", result.getConnectorPaymentId());
        assertEquals("0xTx", result.getTransactionHash());
        assertNotNull(result.getConfirmedAt());
        verify(idempotencyStore).record(OrchestrationService.scopedRequestKey(100L, "req-3"), result.getId());
        verify(webhookDispatcher).dispatch(any());
    }

    @Test
    @DisplayName("createPayment: 连接器返回 PROCESSING -> PROCESSING，无 confirmedAt")
    void createPayment_connectorProcessing() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertNull(result.getConfirmedAt());
        verify(applicationEventPublisher, never()).publishEvent(any(PaymentCompletedEvent.class));
    }

    @Test
    @DisplayName("createPayment: 链上支付拿到 txHash -> 以业务 paymentId 触发结算确认创建")
    void createPayment_chainSuccessInitiatesSettlementConfirmation() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        ArgumentCaptor<String> paymentIdCaptor = ArgumentCaptor.forClass(String.class);
        verify(settlementConfirmationService).initiateConfirmation(paymentIdCaptor.capture(), eq("0xTx"));
        assertEquals(result.getId(), paymentIdCaptor.getValue());
    }

    @Test
    @DisplayName("createPayment: 法币渠道无 txHash -> 不触发结算确认（fail-closed 口径不变）")
    void createPayment_fiatSuccessWithoutTxHashDoesNotInitiateConfirmation() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("stripe");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, null));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        verifyNoInteractions(settlementConfirmationService);
    }

    @Test
    @DisplayName("createPayment: 结算确认创建抛异常 -> 只告警，支付主路径不受影响")
    void createPayment_confirmationInitiationFailureDoesNotBlockPayment() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        doThrow(new RuntimeException("db down")).when(settlementConfirmationService)
                .initiateConfirmation(anyString(), anyString());

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        assertNotNull(result.getConfirmedAt());
        assertEquals("0xTx", result.getTransactionHash());
    }

    // === createPayment: failover ===

    @Test
    @DisplayName("createPayment: 首连接器明确拒绝 -> failover 到第二个连接器成功")
    void createPayment_failover() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(ConnectorPaymentResult.fail("down", FailureKind.DECLINE));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(c2.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-2", PaymentStatus.PROCESSING, "0xTx2"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("consortium", result.getConnectorId());
    }

    @Test
    @DisplayName("createPayment: 首连接器抛异常 -> 结果未知，禁止 failover")
    void createPayment_exceptionStopsFailoverWithUnknownOutcome() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenThrow(new RuntimeException("conn error"));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        assertNotNull(result.getFailureReason());
        verify(c2, never()).createPayment(any());
    }

    @Test
    @DisplayName("createPayment: 所有连接器失败 -> FAILED")
    void createPayment_allConnectorsFail() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(ConnectorPaymentResult.fail("down1", FailureKind.DECLINE));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(c2.createPayment(any())).thenReturn(ConnectorPaymentResult.fail("down2", FailureKind.DECLINE));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
    }

    @Test
    @DisplayName("createPayment: 渠道返回 UNKNOWN -> 保留 PROCESSING，禁止 failover")
    void createPayment_unknownResultStopsFailover() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(
                ConnectorPaymentResult.fail("empty response", FailureKind.UNKNOWN));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        assertEquals("empty response", result.getFailureReason());
        verify(c2, never()).createPayment(any());
    }

    @Test
    @DisplayName("createPayment: 渠道返回 null -> 结果未知，禁止 failover")
    void createPayment_nullResultStopsFailover() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(null);
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        verify(c2, never()).createPayment(any());
    }

    @Test
    @DisplayName("createPayment: preferredConnector 非空 -> routingStrategy=explicit")
    void createPayment_explicitRouting() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("stripe");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "USD", "d",
                null, "stripe", null, null);

        assertEquals("explicit", result.getRoutingStrategy());
    }

    // === createPayment: 延迟 / 成本采集 ===

    @Test
    @DisplayName("createPayment: connector 未回填 latency/cost 时 -> 外层兜底（计时 + feeBasisPoints）")
    void createPayment_metricsFallback() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.feeBasisPoints()).thenReturn(5);
        when(connector.createPayment(any())).thenAnswer(inv -> {
            // 模拟 connector 内部未填 latency/cost
            Thread.sleep(15);
            return ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx");
        });
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        // 验证 MetricsCollector.record 收到兜底值：success=true, latency>=15ms, cost=5bps
        ArgumentCaptor<Long> latCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Integer> costCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(metricsCollector).record(eq("chain"), eq(true), latCaptor.capture(), costCaptor.capture());
        assertTrue(latCaptor.getValue() >= 10, "外层兜底延迟应 >= 10ms（实际 15ms）");
        assertEquals(5, costCaptor.getValue());
    }

    @Test
    @DisplayName("createPayment: connector 已回填 latency/cost 时 -> 不覆盖")
    void createPayment_metricsKeepConnectorValues() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("consortium");
        lenient().when(connector.feeBasisPoints()).thenReturn(2);
        when(connector.createPayment(any())).thenAnswer(inv -> {
            // connector 自身已测量延迟并报告
            return ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx")
                    .withLatencyMs(42L)
                    .withCostBps(7); // 注意：7 != feeBasisPoints(2)，应被保留
        });
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        verify(metricsCollector).record(eq("consortium"), eq(true), eq(42L), eq(7));
    }

    @Test
    @DisplayName("createPayment: connector 失败时 MetricsCollector 收到 success=false")
    void createPayment_metricsRecordFailure() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.feeBasisPoints()).thenReturn(5);
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.fail("down", FailureKind.DECLINE));
        PaymentConnector fallback = mock(PaymentConnector.class);
        when(fallback.getId()).thenReturn("consortium");
        when(fallback.feeBasisPoints()).thenReturn(2);
        when(fallback.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-2", PaymentStatus.SUCCEEDED, "0xTx2"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector, fallback)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        // 第一次调用：chain 失败
        InOrder order = inOrder(metricsCollector);
        order.verify(metricsCollector).record(eq("chain"), eq(false), anyLong(), eq(5));
        order.verify(metricsCollector).record(eq("consortium"), eq(true), anyLong(), eq(2));
    }

    @Test
    @DisplayName("createPayment: connector 抛异常时 MetricsCollector 仍记录 failure")
    void createPayment_metricsRecordException() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        lenient().when(c1.feeBasisPoints()).thenReturn(5);
        when(c1.createPayment(any())).thenThrow(new RuntimeException("conn error"));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        verify(metricsCollector).record(eq("chain"), eq(false), anyLong(), eq(0));
        verify(c2, never()).createPayment(any());
    }

    @Test
    @DisplayName("createPayment: MetricsCollector 抛异常不影响主流程")
    void createPayment_metricsCollectorExceptionSwallowed() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.feeBasisPoints()).thenReturn(5);
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        doThrow(new RuntimeException("metrics down"))
                .when(metricsCollector).record(anyString(), anyBoolean(), anyLong(), anyInt());

        // 主流程不应被指标采集异常打断
        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        assertEquals("chain", result.getConnectorId());
    }

    // === createPayment: 事件发布 ===

    @Test
    @DisplayName("createPayment: 成功路径发布 PaymentCompletedEvent，含 latencyMs/costBps")
    void createPayment_success_publishesAnalyticsEvent() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        lenient().when(connector.feeBasisPoints()).thenReturn(5);
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.SUCCEEDED, "0xTx")
                        .withLatencyMs(42L).withCostBps(8));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());

        ArgumentCaptor<PaymentCompletedEvent> captor = ArgumentCaptor.forClass(PaymentCompletedEvent.class);
        verify(applicationEventPublisher).publishEvent(captor.capture());

        PaymentCompletedEvent event = captor.getValue();
        assertEquals(result.getId(), event.getOrchestrationPaymentId());
        assertEquals(new java.math.BigDecimal("1000"), event.getAmount());
        assertEquals("chain", event.getConnector());
        assertEquals("0xTx", event.getChainTxHash());
        assertEquals(42L, event.getLatencyMs());
        assertEquals(8, event.getCostBps());
    }

    @Test
    @DisplayName("createPayment: 失败路径不发布 PaymentCompletedEvent")
    void createPayment_failure_doesNotPublishAnalyticsEvent() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.REJECTED);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.createPayment(100L, 1000, "NEX", "d", null, null, null, null);

        verify(applicationEventPublisher, never()).publishEvent(any(PaymentCompletedEvent.class));
    }

    // === getPayment / listPayments ===

    @Test
    @DisplayName("getPayment: 存在返回实体，不存在返回 null")
    void getPayment() {
        when(repo.findById("pay-1")).thenReturn(Optional.of(samplePayment("pay-1", OrchPaymentStatus.SUCCEEDED)));
        assertNotNull(service.getPayment("pay-1"));

        when(repo.findById("pay-2")).thenReturn(Optional.empty());
        assertNull(service.getPayment("pay-2"));
    }

    @Test
    @DisplayName("listPayments: 带 status 走 findByMerchantIdAndStatus")
    void listPayments_withStatus() {
        Page<OrchestratedPayment> page = new PageImpl<>(List.of());
        when(repo.findByMerchantIdAndStatus(eq(100L), eq(OrchPaymentStatus.SUCCEEDED), any()))
                .thenReturn(page);
        Page<OrchestratedPayment> result = service.listPayments(100L, "SUCCEEDED", 0, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("listPayments: 不带 status 走 findByMerchantId")
    void listPayments_withoutStatus() {
        Page<OrchestratedPayment> page = new PageImpl<>(List.of());
        when(repo.findByMerchantId(eq(100L), any())).thenReturn(page);
        Page<OrchestratedPayment> result = service.listPayments(100L, null, 0, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("listPayments: 空白 status 走 findByMerchantId")
    void listPayments_blankStatus() {
        Page<OrchestratedPayment> page = new PageImpl<>(List.of());
        when(repo.findByMerchantId(eq(100L), any())).thenReturn(page);
        Page<OrchestratedPayment> result = service.listPayments(100L, "  ", 0, 10);
        assertNotNull(result);
    }

    // === refreshStatus ===

    @Test
    @DisplayName("refreshStatus: 不存在返回 null")
    void refreshStatus_notFound() {
        when(repo.findById("pay-x")).thenReturn(Optional.empty());
        assertNull(service.refreshStatus("pay-x"));
    }

    @Test
    @DisplayName("refreshStatus: SUCCEEDED 终态直接返回，不查连接器")
    void refreshStatus_terminalSucceeded() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.SUCCEEDED);
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));

        OrchestratedPayment result = service.refreshStatus("pay-1");
        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        verify(connectorRegistry, never()).get(any());
    }

    @Test
    @DisplayName("refreshStatus: FAILED 终态直接返回")
    void refreshStatus_terminalFailed() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.FAILED);
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));

        OrchestratedPayment result = service.refreshStatus("pay-1");
        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
    }

    @Test
    @DisplayName("refreshStatus: 连接器不存在直接返回原状态")
    void refreshStatus_connectorMissing() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.PROCESSING);
        p.setConnectorId("gone");
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));
        when(connectorRegistry.get("gone")).thenReturn(Optional.empty());

        OrchestratedPayment result = service.refreshStatus("pay-1");
        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
    }

    @Test
    @DisplayName("refreshStatus: 连接器查询 SUCCEEDED -> 更新 + webhook")
    void refreshStatus_connectorSucceeded() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.PROCESSING);
        p.setConnectorId("chain");
        p.setConnectorPaymentId("c-1");
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connectorRegistry.get("chain")).thenReturn(Optional.of(connector));
        when(connector.queryPayment("c-1")).thenReturn(PaymentStatus.SUCCEEDED);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.refreshStatus("pay-1");
        assertEquals(OrchPaymentStatus.SUCCEEDED, result.getStatus());
        assertNotNull(result.getConfirmedAt());
        verify(webhookDispatcher).dispatch(any());
    }

    @Test
    @DisplayName("refreshStatus: 连接器查询 PROCESSING -> 状态保持")
    void refreshStatus_connectorProcessing() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.PROCESSING);
        p.setConnectorId("chain");
        p.setConnectorPaymentId("c-1");
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connectorRegistry.get("chain")).thenReturn(Optional.of(connector));
        when(connector.queryPayment("c-1")).thenReturn(PaymentStatus.PROCESSING);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.refreshStatus("pay-1");
        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        verify(webhookDispatcher).dispatch(any());
    }

    @Test
    @DisplayName("refreshStatus: 连接器查询 UNKNOWN -> 保持现状，不落 FAILED、不发 webhook（三态化）")
    void refreshStatus_connectorUnknown_keepsCurrentStatus() {
        OrchestratedPayment p = samplePayment("pay-1", OrchPaymentStatus.PROCESSING);
        p.setConnectorId("chain");
        p.setConnectorPaymentId("c-1");
        when(repo.findById("pay-1")).thenReturn(Optional.of(p));
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connectorRegistry.get("chain")).thenReturn(Optional.of(connector));
        when(connector.queryPayment("c-1")).thenReturn(PaymentStatus.UNKNOWN);

        OrchestratedPayment result = service.refreshStatus("pay-1");
        // 查询结果不明 ≠ 失败：保持 PROCESSING，不写库、不发 webhook
        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        verify(repo, never()).save(any());
        verify(webhookDispatcher, never()).dispatch(any());
    }

    private OrchestratedPayment samplePayment(String id, OrchPaymentStatus status) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId(id);
        p.setMerchantId(100L);
        p.setAmount(1000L);
        p.setCurrency("NEX");
        p.setStatus(status);
        p.setCreatedAt(Instant.now());
        return p;
    }

    // === createPayment: 收/付款地址透传（P0 修复 2026-10-09 回归门禁） ===

    @Test
    @DisplayName("createPayment: 收/付款地址透传到连接器请求并持久化到支付单")
    void createPayment_addressesPropagatedToConnectorAndPersisted() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null, "0xPayer", "0xPayee");

        // 回归门禁：此前 ConnectorPaymentRequest 从不带地址，chain/consortium
        // 连接器必然 "invalid payee address" 并静默落到 mock（假成功）。
        ArgumentCaptor<ConnectorPaymentRequest> captor =
                ArgumentCaptor.forClass(ConnectorPaymentRequest.class);
        verify(connector).createPayment(captor.capture());
        assertEquals("0xPayer", captor.getValue().getPayerAddress());
        assertEquals("0xPayee", captor.getValue().getPayeeAddress());

        // 地址随支付单持久化（审计/对账可回溯）
        assertEquals("0xPayer", result.getPayerAddress());
        assertEquals("0xPayee", result.getPayeeAddress());
    }

    @Test
    @DisplayName("createPayment: 8 参重载（无地址）仍可用，连接器收到 null 地址")
    void createPayment_legacyOverloadWithoutAddresses() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector connector = mock(PaymentConnector.class);
        when(connector.getId()).thenReturn("chain");
        when(connector.createPayment(any())).thenReturn(
                ConnectorPaymentResult.ok("c-1", PaymentStatus.PROCESSING, "0xTx"));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(connector)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = service.createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        ArgumentCaptor<ConnectorPaymentRequest> captor =
                ArgumentCaptor.forClass(ConnectorPaymentRequest.class);
        verify(connector).createPayment(captor.capture());
        assertNull(captor.getValue().getPayerAddress());
        assertNull(captor.getValue().getPayeeAddress());
        assertNull(result.getPayeeAddress());
    }

    // === ③ 裁决（板 20261110-1511）接线：失败分类喂回熔断器 ===

    private OrchestrationService serviceWithBreaker() {
        return new OrchestrationService(repo, routingEngine, connectorRegistry,
                idempotencyStore, webhookDispatcher, riskService, null, metricsCollector,
                applicationEventPublisher, settlementConfirmationService, circuitBreaker, null, null);
    }

    @Test
    @DisplayName("createPayment: 渠道返回 DECLINE -> 熔断器收到 DECLINE 分类（不计失败由熔断器侧保证）")
    void createPayment_declineResult_feedsDeclineClassification() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(
                ConnectorPaymentResult.fail("psp declined", FailureKind.DECLINE));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = serviceWithBreaker().createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.FAILED, result.getStatus());
        verify(circuitBreaker).recordClassifiedFailure(eq("chain"), anyLong(), eq(FailureKind.DECLINE));
    }

    @Test
    @DisplayName("createPayment: 渠道返回 UNAVAILABLE -> 保留 PROCESSING，禁止 failover")
    void createPayment_unavailableResult_feedsUnavailableClassification() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenReturn(
                ConnectorPaymentResult.fail("timeout", FailureKind.UNAVAILABLE));
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = serviceWithBreaker().createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals(FailureKind.UNAVAILABLE.name(), result.getFailureKind());
        assertEquals("timeout", result.getFailureReason());
        verify(circuitBreaker).recordClassifiedFailure(eq("chain"), anyLong(), eq(FailureKind.UNAVAILABLE));
    }

    @Test
    @DisplayName("createPayment: 渠道抛基础设施异常 -> 真实异常对象按 UNAVAILABLE 计入熔断")
    void createPayment_infraException_passesRealExceptionToBreaker() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        SocketTimeoutException timeout = new SocketTimeoutException("read timed out");
        RuntimeException infra = new RuntimeException("connector read timed out", timeout);
        when(c1.createPayment(any())).thenThrow(infra);
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = serviceWithBreaker().createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        verify(circuitBreaker).recordFailure(eq("chain"), anyLong(), same(infra));
        verify(circuitBreaker, never()).recordClassifiedFailure(anyString(), anyLong(), any());
        verify(c2, never()).createPayment(any());
    }

    @Test
    @DisplayName("createPayment: 渠道抛非基础设施异常 -> 不计入熔断（误分类保护）")
    void createPayment_nonInfraException_notCountedByBreaker() {
        when(riskService.evaluatePayment(any())).thenReturn(RiskDecision.APPROVED);
        PaymentConnector c1 = mock(PaymentConnector.class);
        when(c1.getId()).thenReturn("chain");
        when(c1.createPayment(any())).thenThrow(new IllegalArgumentException("psp declined"));
        PaymentConnector c2 = mock(PaymentConnector.class);
        when(c2.getId()).thenReturn("consortium");
        when(routingEngine.resolveDetailed(any())).thenReturn(w16(List.of(c1, c2)));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment result = serviceWithBreaker().createPayment(100L, 1000, "NEX", "d",
                null, null, null, null);

        assertEquals(OrchPaymentStatus.PROCESSING, result.getStatus());
        assertEquals("chain", result.getConnectorId());
        assertEquals(FailureKind.UNKNOWN.name(), result.getFailureKind());
        verify(circuitBreaker, never()).recordFailure(anyString(), anyLong(), any());
        verify(circuitBreaker, never()).recordClassifiedFailure(anyString(), anyLong(), any());
        verify(c2, never()).createPayment(any());
    }
}
