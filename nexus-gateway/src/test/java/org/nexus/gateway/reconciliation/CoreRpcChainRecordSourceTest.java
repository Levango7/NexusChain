package org.nexus.gateway.reconciliation;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.reconciliation.SettlementRecord;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CoreRpcChainRecordSourceTest {

    private static final String TX = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Mock
    private ClearingOrderRepository clearingOrderRepository;

    @Mock
    private ChainRpcClient chainRpcClient;

    private SimpleMeterRegistry meterRegistry;
    private CoreRpcChainRecordSource source;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        source = new CoreRpcChainRecordSource(clearingOrderRepository, chainRpcClient, meterRegistry);
    }

    @Test
    @DisplayName("不是 ChainRecordFeedable：换实现即关闭结算引擎自回填")
    void doesNotImplementFeedable() {
        assertFalse(org.nexus.settlement.reconciliation.ChainRecordFeedable.class.isInstance(source));
    }

    @Test
    @DisplayName("链上 CONFIRMED：用本地订单字段构造真实链上视图")
    void confirmedOrderBecomesChainRecord() {
        ClearingOrder order = settledOrder("ORD-1", TX);
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED)).thenReturn(List.of(order));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(Map.<String, Object>of("status", "CONFIRMED", "confirmations", 3));

        List<SettlementRecord> records = source.fetchChainRecords();

        assertEquals(1, records.size());
        SettlementRecord record = records.get(0);
        assertEquals("ORD-1", record.getReference());
        assertEquals(SettlementRecord.SOURCE_CHAIN, record.getSource());
        assertEquals(new BigDecimal("100.00"), record.getAmount());
        assertEquals("USDT", record.getCurrency());
        assertEquals(order.getCreatedAt(), record.getRecordedAt());
    }

    @Test
    @DisplayName("链上 NOT_FOUND：跳过并计 NOT_ON_CHAIN")
    void notFoundCountsNotOnChain() {
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(settledOrder("ORD-1", TX)));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(Map.<String, Object>of("status", "NOT_FOUND", "confirmations", 0));

        assertTrue(source.fetchChainRecords().isEmpty());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_NOT_ON_CHAIN));
    }

    @Test
    @DisplayName("链上 PENDING：跳过并计 STATUS_MISMATCH")
    void pendingCountsStatusMismatch() {
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(settledOrder("ORD-1", TX)));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(Map.<String, Object>of("status", "PENDING", "confirmations", 0));

        assertTrue(source.fetchChainRecords().isEmpty());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_STATUS_MISMATCH));
    }

    @Test
    @DisplayName("响应缺 status 字段：按 STATUS_MISMATCH 计并跳过")
    void missingStatusCountsStatusMismatch() {
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(settledOrder("ORD-1", TX)));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(Map.<String, Object>of("tx_hash", TX));

        assertTrue(source.fetchChainRecords().isEmpty());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_STATUS_MISMATCH));
    }

    @Test
    @DisplayName("RPC 返回 null：计 QUERY_ERROR 且不影响其他记录")
    void emptyResponseCountsQueryErrorAndSkips() {
        ClearingOrder broken = settledOrder("ORD-1", TX);
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED)).thenReturn(List.of(broken));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(null);

        assertTrue(source.fetchChainRecords().isEmpty());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_QUERY_ERROR));
    }

    @Test
    @DisplayName("单笔 RPC 抛异常：跳过该笔并计 QUERY_ERROR，其余照常核对")
    void singleQueryExceptionDoesNotFailWholeRun() {
        ClearingOrder failing = settledOrder("ORD-1", TX);
        ClearingOrder healthy = settledOrder("ORD-2", "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(failing, healthy));
        when(chainRpcClient.getTransactionStatus(TX)).thenThrow(new IllegalStateException("rpc down"));
        when(chainRpcClient.getTransactionStatus("0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"))
                .thenReturn(Map.<String, Object>of("status", "CONFIRMED"));

        List<SettlementRecord> records = source.fetchChainRecords();

        assertEquals(1, records.size());
        assertEquals("ORD-2", records.get(0).getReference());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_QUERY_ERROR));
    }

    @Test
    @DisplayName("已结算订单无 settlement txHash：计 NOT_ON_CHAIN 且不查链")
    void missingTxHashCountsNotOnChain() {
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(settledOrder("ORD-1", null)));

        assertTrue(source.fetchChainRecords().isEmpty());
        assertEquals(1.0, counterCount(CoreRpcChainRecordSource.REASON_NOT_ON_CHAIN));
    }

    @Test
    @DisplayName("指标以 reason 分标签暴露，供 Prometheus 增量告警使用")
    void discrepancyMetricHasReasonTag() {
        when(clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED))
                .thenReturn(List.of(settledOrder("ORD-1", TX)));
        when(chainRpcClient.getTransactionStatus(TX)).thenReturn(Map.<String, Object>of("status", "NOT_FOUND"));

        source.fetchChainRecords();

        assertNotNull(meterRegistry.find(CoreRpcChainRecordSource.DISCREPANCIES_METRIC)
                .tag("reason", CoreRpcChainRecordSource.REASON_NOT_ON_CHAIN).counter());
    }

    private double counterCount(String reason) {
        return meterRegistry.get(CoreRpcChainRecordSource.DISCREPANCIES_METRIC)
                .tag("reason", reason)
                .counter()
                .count();
    }

    private static ClearingOrder settledOrder(String orderId, String settlementTxHash) {
        ClearingOrder order = new ClearingOrder();
        order.setOrderId(orderId);
        order.setMerchantId("M-1");
        order.setAmount(new BigDecimal("100.00"));
        order.setCurrency("USDT");
        order.setStatus(ClearingOrder.OrderStatus.SETTLED);
        order.setCreatedAt(Instant.parse("2026-11-01T00:00:00Z"));
        order.setSettlementTxHash(settlementTxHash);
        return order;
    }
}