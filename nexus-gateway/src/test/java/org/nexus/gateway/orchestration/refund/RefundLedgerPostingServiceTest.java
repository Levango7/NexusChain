package org.nexus.gateway.orchestration.refund;

import org.junit.jupiter.api.Test;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RefundLedgerPostingServiceTest {

    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final ClearingOrderRepository clearing = mock(ClearingOrderRepository.class);
    private final Ledger ledger = new Ledger();

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private RefundLedgerPostingService enabledService() throws Exception {
        RefundLedgerPostingService service =
                new RefundLedgerPostingService(refunds, clearing, ledger);
        setField(service, "enabled", true);
        return service;
    }

    private static OrchestratedRefund refund(String id, long amount) {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId(id);
        r.setMerchantId(100L);
        r.setPaymentId("pay_1");
        r.setAmount(amount);
        r.setCurrency("USD");
        r.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        return r;
    }

    private static ClearingOrder order(ClearingOrder.OrderStatus status, String id, long amount) {
        ClearingOrder o = new ClearingOrder();
        o.setOrderId(id);
        o.setMerchantId("100");
        o.setPaymentId((long) "pay_1".hashCode());
        o.setOrchestrationPaymentId("pay_1");
        o.setAmount(BigDecimal.valueOf(amount));
        o.setStatus(status);
        return o;
    }

    @Test
    void postsPartialRefundReversalWithUniqueReferenceAndIsIdempotent() throws Exception {
        ClearingOrder order = order(ClearingOrder.OrderStatus.SETTLED, "clr_1", 5000);
        when(clearing.findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc("pay_1"))
                .thenReturn(Optional.of(order));
        ledger.bookSettlement("100", BigDecimal.valueOf(5000), "clr_1");
        RefundLedgerPostingService service = enabledService();
        OrchestratedRefund refund = refund("rf_1", 2000);

        assertTrue(service.postIfPossible(refund));
        assertEquals(OrchestratedRefund.LEDGER_POSTED, refund.getLedgerPostingState());
        assertEquals(0, new BigDecimal("3000").compareTo(ledger.balanceOf("MERCHANT:100")));
        assertTrue(ledger.hasSettlementEntries("clr_1:REFUND:rf_1:REV"));
        verify(refunds).save(refund);

        assertFalse(service.postIfPossible(refund));
        assertEquals(0, new BigDecimal("3000").compareTo(ledger.balanceOf("MERCHANT:100")));
    }

    @Test
    void waitsForSettlementThenPostsOnRetry() throws Exception {
        ClearingOrder order = order(ClearingOrder.OrderStatus.PENDING, "clr_2", 5000);
        when(clearing.findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc("pay_1"))
                .thenReturn(Optional.of(order));
        RefundLedgerPostingService service = enabledService();
        OrchestratedRefund refund = refund("rf_2", 1000);

        assertFalse(service.postIfPossible(refund));
        assertNull(refund.getLedgerPostingState());
        verify(refunds, never()).save(refund);

        order.setStatus(ClearingOrder.OrderStatus.SETTLED);
        ledger.bookSettlement("100", BigDecimal.valueOf(5000), "clr_2");
        assertTrue(service.postIfPossible(refund));
        assertEquals(OrchestratedRefund.LEDGER_POSTED, refund.getLedgerPostingState());
        assertEquals(0, new BigDecimal("4000").compareTo(ledger.balanceOf("MERCHANT:100")));
    }

    @Test
    void failedClearingMarksRefundNotApplicableWithoutLedgerPosting() throws Exception {
        ClearingOrder order = order(ClearingOrder.OrderStatus.FAILED, "clr_3", 5000);
        when(clearing.findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc("pay_1"))
                .thenReturn(Optional.of(order));
        RefundLedgerPostingService service = enabledService();
        OrchestratedRefund refund = refund("rf_3", 1000);

        assertFalse(service.postIfPossible(refund));
        assertEquals(OrchestratedRefund.LEDGER_NOT_APPLICABLE, refund.getLedgerPostingState());
        assertEquals(BigDecimal.ZERO, ledger.balanceOf("MERCHANT:100"));
        verify(refunds).save(refund);
    }

    @Test
    void collidingStringHashCodesUseExactRefundPaymentIdentity() throws Exception {
        String first = "pay_206a8babf9312d0ee23fd1159207ef70";
        String second = "pay_ea476c833016a8061d1ddfad75f73d28";
        assertEquals(first.hashCode(), second.hashCode());
        ClearingOrder wrong = order(ClearingOrder.OrderStatus.SETTLED, "clr_wrong", 5000);
        wrong.setOrchestrationPaymentId(first);
        ClearingOrder exact = order(ClearingOrder.OrderStatus.SETTLED, "clr_exact", 5000);
        exact.setOrchestrationPaymentId(second);
        when(clearing.findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc(second))
                .thenReturn(Optional.of(exact));
        when(clearing.findFirstByPaymentIdAndOrchestrationPaymentIdIsNullOrderByCreatedAtDesc(
                (long) second.hashCode())).thenReturn(Optional.of(wrong));
        ledger.bookSettlement("100", BigDecimal.valueOf(5000), "clr_exact");
        RefundLedgerPostingService service = enabledService();
        OrchestratedRefund refund = refund("rf_collision", 1000);
        refund.setPaymentId(second);

        assertTrue(service.postIfPossible(refund));

        assertTrue(ledger.hasSettlementEntries("clr_exact:REFUND:rf_collision:REV"));
        verify(clearing, never()).findFirstByPaymentIdAndOrchestrationPaymentIdIsNullOrderByCreatedAtDesc(
                (long) second.hashCode());
    }

    @Test
    void disabledFlagLeavesRefundUntouched() throws Exception {
        RefundLedgerPostingService service =
                new RefundLedgerPostingService(refunds, clearing, ledger);
        OrchestratedRefund refund = refund("rf_4", 1000);

        assertFalse(service.postIfPossible(refund));
        assertNull(refund.getLedgerPostingState());
        verify(refunds, never()).findTop100ByStatusAndLedgerPostingStateIsNullOrderByUpdatedAtAsc(
                OrchestratedRefund.STATUS_SUCCEEDED);
    }
}
