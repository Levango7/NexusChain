package org.nexus.gateway.execution;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.clearing.SettlementBatchRepository;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.model.Refund;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.gateway.repository.RefundRepository;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 补偿服务的资金语义：无 chainTxHash 的 PENDING 退款不得按“确定未出款”回滚。
 */
class CompensationServiceSemanticsTest {

    @Test
    @DisplayName("无 chainTxHash → RECONCILIATION_NEEDED，订单不回滚、不得重试")
    void noTxHashRequiresManualReconciliation() {
        RefundRepository refundRepository = mock(RefundRepository.class);
        PaymentOrderRepository orderRepository = mock(PaymentOrderRepository.class);
        ChainRpcClient chainRpcClient = mock(ChainRpcClient.class);
        SettlementBatchRepository settlementRepository = mock(SettlementBatchRepository.class);

        CompensationService service = new CompensationService(
                refundRepository, orderRepository, chainRpcClient, settlementRepository, null);
        Refund refund = new Refund();
        refund.setId(1L);
        refund.setRefundNo("RF-1");
        refund.setOrderId(10L);
        refund.setAmount(new BigDecimal("100"));
        refund.setStatus(Refund.RefundStatus.PENDING);
        when(refundRepository.findById(1L)).thenReturn(Optional.of(refund));

        service.handleOneRefund(refund);

        assertEquals(Refund.RefundStatus.RECONCILIATION_NEEDED, refund.getStatus());
        verify(refundRepository).save(refund);
        verify(orderRepository, never()).findById(any());
        verify(orderRepository, never()).save(any());
    }
}