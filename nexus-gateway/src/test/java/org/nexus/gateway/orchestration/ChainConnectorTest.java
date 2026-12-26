package org.nexus.gateway.orchestration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.gateway.approval.ApprovalExecutionLink;
import org.nexus.gateway.approval.SigningApprovalExecutionService;
import org.nexus.gateway.approval.SigningOutcome;
import org.nexus.gateway.approval.SigningTransfers;
import org.nexus.gateway.orchestration.connector.ConnectorHealth;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentRequest;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentResult;
import org.nexus.gateway.orchestration.connector.PaymentStatus;
import org.nexus.gateway.orchestration.connectors.ChainConnector;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.sdk.wallet.WalletUtils;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ChainConnector}: the delegated settlement path.
 *
 * <p>Since the connector no longer builds/signs transactions itself (it delegates
 * to {@link SigningServiceFeignClient} for signing/broadcast and
 * {@link WalletMgmtFeignClient} for address resolution), these tests mock the
 * signing/wallet clients and assert the delegation contract: createPayment resolves
 * the payee, delegates signing, and returns the on-chain txHash; queryPayment polls
 * confirmation via the core RPC.</p>
 */
class ChainConnectorTest {

    private ChainConnector connectorWith(ChainRpcClient rpc,
                                          SigningServiceFeignClient signing,
                                          WalletMgmtFeignClient walletMgmt,
                                          GatewayConfig cfg) {
        return new ChainConnector(rpc, signing, walletMgmt, cfg);
    }

    private GatewayConfig gatewayConfigWith(String platformPubkey) {
        GatewayConfig cfg = mock(GatewayConfig.class);
        GatewayConfig.ExchangeWalletConfig ew = mock(GatewayConfig.ExchangeWalletConfig.class);
        when(cfg.getExchangeWallet()).thenReturn(ew);
        when(ew.getPlatformPubkey()).thenReturn(platformPubkey);
        return cfg;
    }

    private ConnectorPaymentRequest sampleRequest() {
        ConnectorPaymentRequest req = new ConnectorPaymentRequest("pay_1", 50000L, "NEX", "test");
        req.setPayerAddress("0xPayer");
        req.setPayeeAddress("0xPayee");
        return req;
    }

    @Test
    @DisplayName("createPayment: wallet signs -> PROCESSING with on-chain txHash")
    void createPayment_signed() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            when(signing.signTransfer(anyString(), anyString(), Mockito.any())).thenReturn(okResp("txHash123"));

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            ConnectorPaymentResult r = c.createPayment(sampleRequest());

            assertTrue(r.isSuccess());
            assertEquals(PaymentStatus.PROCESSING, r.getStatus());
            assertEquals("txHash123", r.getTransactionHash());
        }
    }

    @Test
    @DisplayName("createPayment with approval service: stable requestKey derives from paymentId")
    void createPayment_approvalPath_usesStablePaymentKey() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        SigningApprovalExecutionService approval = mock(SigningApprovalExecutionService.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            when(approval.signOrAwait(Mockito.eq("execution:CHAIN:pay_1"),
                    Mockito.eq("CHAIN"), anyString(), anyString(), Mockito.any(), Mockito.eq("NEX")))
                    .thenReturn(new SigningOutcome(ApprovalExecutionLink.Status.AWAITING_APPROVAL,
                            "appr_1", null, null));

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            c.setApprovalExecutionService(approval);
            ConnectorPaymentResult r = c.createPayment(sampleRequest());

            assertTrue(r.isSuccess());
            Mockito.verify(approval).signOrAwait(Mockito.eq("execution:CHAIN:pay_1"),
                    Mockito.eq("CHAIN"), anyString(), anyString(), Mockito.any(), Mockito.eq("NEX"));
        }
    }

    @Test
    @DisplayName("createPayment: invalid payee address -> FAILED")
    void createPayment_invalidPayee() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn(null);

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            ConnectorPaymentResult r = c.createPayment(sampleRequest());

            assertFalse(r.isSuccess());
            assertEquals(PaymentStatus.FAILED, r.getStatus());
        }
    }

    @Test
    @DisplayName("createPayment: 签名降级（null）→ 不记 FAILED，保持 PROCESSING 待人工核对")
    void createPayment_signingDegraded_staysProcessing() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            when(signing.signTransfer(anyString(), anyString(), Mockito.any())).thenReturn(null);

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            ConnectorPaymentResult r = c.createPayment(sampleRequest());

            // 2026-10-31 fail-closed 收敛：降级 null 无法证明「没广播」（读超时/熔断都可能
            // 发生在广播之后）。记 FAILED 会让上游按"确定未出账"补发 ⇒ 双重支付风险；
            // 与已装配审批执行服务那条腿同口径：保持 PROCESSING 等人工核对。
            assertEquals(PaymentStatus.PROCESSING, r.getStatus());
            assertNull(r.getTransactionHash(), "结果不明时不得伪造交易哈希");
        }
    }

    @Test
    @DisplayName("createPayment: platform pubkey not configured -> FAILED")
    void createPayment_noPlatformPubkey() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);

        ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith(""));
        ConnectorPaymentResult r = c.createPayment(sampleRequest());

        assertFalse(r.isSuccess());
        assertEquals(PaymentStatus.FAILED, r.getStatus());
    }

    @Test
    @DisplayName("queryPayment: confirmed on chain -> SUCCEEDED")
    void queryPayment_confirmed() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            when(signing.signTransfer(anyString(), anyString(), Mockito.any())).thenReturn(okResp("txHash123"));
            when(rpc.isTransactionConfirmed("txHash123")).thenReturn(true);

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            ConnectorPaymentResult created = c.createPayment(sampleRequest());
            PaymentStatus s = c.queryPayment(created.getConnectorPaymentId());

            assertEquals(PaymentStatus.SUCCEEDED, s);
        }
    }

    @Test
    @DisplayName("queryPayment: not yet confirmed -> PROCESSING")
    void queryPayment_unconfirmed() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            when(signing.signTransfer(anyString(), anyString(), Mockito.any())).thenReturn(okResp("txHash123"));
            when(rpc.isTransactionConfirmed("txHash123")).thenReturn(false);

            ChainConnector c = connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            ConnectorPaymentResult created = c.createPayment(sampleRequest());
            PaymentStatus s = c.queryPayment(created.getConnectorPaymentId());

            assertEquals(PaymentStatus.PROCESSING, s);
        }
    }

    @Test
    @DisplayName("queryPayment: 重启/新副本可从持久化支付行恢复 txHash 与地址并继续确认")
    void queryPayment_rehydratesFromPersistentPayment() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        SigningServiceFeignClient signing = mock(SigningServiceFeignClient.class);
        WalletMgmtFeignClient walletMgmt = mock(WalletMgmtFeignClient.class);
        OrchestratedPaymentRepository repository = mock(OrchestratedPaymentRepository.class);
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_restart");
        payment.setMerchantId(1L);
        payment.setAmount(50000L);
        payment.setCurrency("NEX");
        payment.setStatus(OrchPaymentStatus.PROCESSING);
        payment.setConnectorId("chain");
        payment.setConnectorPaymentId("chain_restart");
        payment.setTransactionHash("txHash123");
        payment.setPayerAddress("0xPayer");
        payment.setPayeeAddress("0xPayee");
        payment.setCreatedAt(Instant.now());
        when(repository.findFirstByConnectorPaymentIdOrderByCreatedAtDesc("chain_restart"))
                .thenReturn(Optional.of(payment));
        when(rpc.isTransactionConfirmed("txHash123")).thenReturn(true);

        try (MockedStatic<WalletUtils> mockedWalletUtils = Mockito.mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayee")).thenReturn("payeeHash");
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("0xPayer")).thenReturn("payerHash");

            ChainConnector freshReplica =
                    connectorWith(rpc, signing, walletMgmt, gatewayConfigWith("platformPk"));
            freshReplica.setPaymentRepository(repository);

            assertEquals(PaymentStatus.SUCCEEDED, freshReplica.queryPayment("chain_restart"),
                    "新副本内存无缓存也必须从 DB 状态恢复，而不是直接 FAILED");
        }
    }

    @Test
    @DisplayName("healthCheck: positive height -> up")
    void healthCheck_up() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        when(rpc.getBlockHeight()).thenReturn(100L);

        ChainConnector c = connectorWith(rpc, mock(SigningServiceFeignClient.class),
                mock(WalletMgmtFeignClient.class), gatewayConfigWith("platformPk"));
        ConnectorHealth h = c.healthCheck();
        assertTrue(h.isHealthy());
    }

    @Test
    @DisplayName("queryRefund: 审批链接 EXECUTED → 退款成功；AWAITING_APPROVAL → 保持 pending")
    void queryRefund_refreshesChainRefundApproval() {
        ChainConnector c = connectorWith(mock(ChainRpcClient.class),
                mock(SigningServiceFeignClient.class), mock(WalletMgmtFeignClient.class),
                gatewayConfigWith("platformPk"));
        SigningApprovalExecutionService approval = mock(SigningApprovalExecutionService.class);
        c.setApprovalExecutionService(approval);
        String key = SigningTransfers.requestKey(
                "CHAIN_REFUND", "c_1:5000", "chain_refund_c_1");
        when(approval.refresh(key))
                .thenReturn(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED, "ap1", "tx1", null))
                .thenReturn(new SigningOutcome(ApprovalExecutionLink.Status.AWAITING_APPROVAL, "ap2", null, null));

        ConnectorRefundResult executed = c.queryRefund("c_1", 5000L);
        assertTrue(executed.isSuccess());
        assertEquals("chain_refund_c_1", executed.getRefundId());

        ConnectorRefundResult awaiting = c.queryRefund("c_1", 5000L);
        assertFalse(awaiting.isSuccess());
        assertTrue(awaiting.isPending());
    }

    @Test
    @DisplayName("healthCheck: RPC failure -> down")
    void healthCheck_down() {
        ChainRpcClient rpc = mock(ChainRpcClient.class);
        when(rpc.getBlockHeight()).thenThrow(new RuntimeException("rpc down"));

        ChainConnector c = connectorWith(rpc, mock(SigningServiceFeignClient.class),
                mock(WalletMgmtFeignClient.class), gatewayConfigWith("platformPk"));
        ConnectorHealth h = c.healthCheck();
        assertFalse(h.isHealthy());
    }

    @Test
    @DisplayName("queryRefundWithKey: 使用 refundRequestId 生成独立 signing requestKey")
    void queryRefundWithKey_usesRefundRequestId() {
        ChainConnector c = connectorWith(mock(ChainRpcClient.class),
                mock(SigningServiceFeignClient.class), mock(WalletMgmtFeignClient.class),
                gatewayConfigWith("platformPk"));
        SigningApprovalExecutionService approval = mock(SigningApprovalExecutionService.class);
        c.setApprovalExecutionService(approval);
        String refundId = "chain_refund_rf_partial_1";
        String key = SigningTransfers.requestKey("CHAIN_REFUND", "rf_partial_1", refundId);
        when(approval.refresh(key))
                .thenReturn(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED, "ap3", "tx3", null));

        ConnectorRefundResult result = c.queryRefundWithKey("c_1", 1000L, "rf_partial_1");

        assertTrue(result.isSuccess());
        assertEquals(refundId, result.getRefundId());
        Mockito.verify(approval).refresh(key);
    }

    /** 契约修正（2026-09-10）：signTransfer 真实响应形状 {statusCode, data, message} 的成功响应构造器。 */
    private static java.util.Map<String, Object> okResp(String txHash) {
        return java.util.Map.of("statusCode", 2000, "data", txHash);
    }
}
