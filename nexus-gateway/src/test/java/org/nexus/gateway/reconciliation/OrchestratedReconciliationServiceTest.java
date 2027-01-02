package org.nexus.gateway.reconciliation;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.clearing.BookingStatus;
import org.nexus.gateway.clearing.ClearingSettlementRecord;
import org.nexus.gateway.clearing.ClearingSettlementRecordRepository;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrchestratedReconciliationServiceTest {

    private final OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final ClearingOrderRepository clearing = mock(ClearingOrderRepository.class);
    private final ClearingSettlementRecordRepository settlement = mock(ClearingSettlementRecordRepository.class);
    private final OrchestratedReconciliationService service =
            new OrchestratedReconciliationService(payments, refunds, clearing, settlement);
    private final LocalDate date = LocalDate.of(2026, 12, 21);

    private static OrchestratedPayment payment(String id, OrchPaymentStatus status, long amount) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId(id);
        p.setMerchantId(100L);
        p.setAmount(amount);
        p.setCurrency("USD");
        p.setConnectorId("wechat");
        p.setStatus(status);
        if (status == OrchPaymentStatus.REFUNDED) {
            p.setRefundedAmount(amount);
        }
        p.setCreatedAt(Instant.now());
        return p;
    }

    private static ClearingOrder clearing(String paymentId, long amount, ClearingOrder.OrderStatus status) {
        ClearingOrder o = new ClearingOrder();
        o.setOrderId("clr_" + paymentId);
        o.setMerchantId("100");
        o.setPaymentId((long) paymentId.hashCode());
        o.setOrchestrationPaymentId(paymentId);
        o.setAmount(BigDecimal.valueOf(amount));
        o.setStatus(status);
        o.setCreatedAt(Instant.now());
        return o;
    }

    private static OrchestratedRefund refund(String paymentId, String id, long amount, String status) {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId(id);
        r.setMerchantId(100L);
        r.setPaymentId(paymentId);
        r.setAmount(amount);
        r.setCurrency("USD");
        r.setStatus(status);
        r.setCreatedAt(Instant.now());
        return r;
    }

    private void stub(List<OrchestratedPayment> ps, List<OrchestratedRefund> rs,
                      List<ClearingOrder> cs, List<ClearingSettlementRecord> ss) {
        when(payments.findByMerchantIdAndCreatedAtBetween(eq(100L), any(), any())).thenReturn(ps);
        when(refunds.findByMerchantIdAndCreatedAtBetween(eq(100L), any(), any())).thenReturn(rs);
        when(clearing.findByMerchantIdAndCreatedAtBetween(eq("100"), any(), any())).thenReturn(cs);
        when(settlement.findByMerchantIdAndCreatedAtBetween(eq(100L), any(), any())).thenReturn(ss);
    }

    @Test
    void summaryCountsOrchestratedPaymentsRefundsClearingAndFlagsDiscrepancies() {
        List<OrchestratedPayment> ps = List.of(
                payment("pay_ok", OrchPaymentStatus.SUCCEEDED, 5000),
                payment("pay_missing", OrchPaymentStatus.SUCCEEDED, 1000),
                payment("pay_refunded", OrchPaymentStatus.REFUNDED, 2000),
                payment("pay_mismatch", OrchPaymentStatus.SUCCEEDED, 700));
        List<ClearingOrder> cs = List.of(
                clearing("pay_ok", 5000, ClearingOrder.OrderStatus.SETTLED),
                clearing("pay_refunded", 2000, ClearingOrder.OrderStatus.SETTLED),
                clearing("pay_mismatch", 699, ClearingOrder.OrderStatus.SETTLED));
        List<OrchestratedRefund> rs = List.of(
                refund("pay_refunded", "rf_1", 2000, OrchestratedRefund.STATUS_SUCCEEDED));
        ClearingSettlementRecord booked = new ClearingSettlementRecord();
        booked.setMerchantId(100L);
        booked.setAmount(BigDecimal.valueOf(3000));
        booked.setBookingStatus(BookingStatus.BOOKED);
        stub(ps, rs, cs, List.of(booked));
        when(payments.findById("pay_refunded")).thenReturn(java.util.Optional.of(ps.get(2)));
        when(refunds.sumAmountByPaymentIdAndStatus("pay_refunded", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(2000L);

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(4, summary.get("paymentCount"));
        assertEquals(3, summary.get("succeededCount"));
        assertEquals(1, summary.get("refundedCount"));
        assertEquals(0, new BigDecimal("6700").compareTo((BigDecimal) summary.get("succeededAmount")));
        assertEquals(0, new BigDecimal("2000").compareTo((BigDecimal) summary.get("refundedAmount")));
        assertEquals(1, summary.get("refundSucceededCount"));
        assertEquals(3, summary.get("clearingSettledCount"));
        assertEquals(0, new BigDecimal("7699").compareTo((BigDecimal) summary.get("clearingSettledAmount")));
        assertEquals(1, summary.get("settlementBookedCount"));
        assertEquals(0, new BigDecimal("3000").compareTo((BigDecimal) summary.get("settlementBookedAmount")));
        assertEquals(2, summary.get("discrepancyCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ds = (List<Map<String, Object>>) summary.get("discrepancies");
        assertTrue(ds.stream().anyMatch(d -> "MISSING_CLEARING_ORDER".equals(d.get("code"))
                && "pay_missing".equals(d.get("paymentId"))));
        assertTrue(ds.stream().anyMatch(d -> "CLEARING_AMOUNT_MISMATCH".equals(d.get("code"))
                && "pay_mismatch".equals(d.get("paymentId"))));
    }

    @Test
    void collidingStringHashCodesReconcileAgainstDistinctClearingOrders() {
        String first = "pay_206a8babf9312d0ee23fd1159207ef70";
        String second = "pay_ea476c833016a8061d1ddfad75f73d28";
        assertEquals(first.hashCode(), second.hashCode());
        stub(List.of(
                        payment(first, OrchPaymentStatus.SUCCEEDED, 1000),
                        payment(second, OrchPaymentStatus.SUCCEEDED, 2000)),
                List.of(),
                List.of(
                        clearing(first, 1000, ClearingOrder.OrderStatus.SETTLED),
                        clearing(second, 2000, ClearingOrder.OrderStatus.SETTLED)),
                List.of());

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(0, summary.get("discrepancyCount"));
        assertEquals(2, summary.get("clearingSettledCount"));
    }

    @Test
    void legacyClearingRowsWithoutOrchestrationIdStillReconcileByCompatibilityKey() {
        OrchestratedPayment p = payment("pay_legacy", OrchPaymentStatus.SUCCEEDED, 1000);
        ClearingOrder legacy = clearing("pay_legacy", 1000, ClearingOrder.OrderStatus.SETTLED);
        legacy.setOrchestrationPaymentId(null);
        stub(List.of(p), List.of(), List.of(legacy), List.of());

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(0, summary.get("discrepancyCount"));
    }

    @Test
    void succeededRefundWhosePaymentIsNotRefundedIsFlagged() {
        OrchestratedPayment p = payment("pay_one", OrchPaymentStatus.SUCCEEDED, 1000);
        stub(List.of(p), List.of(refund("pay_one", "rf_bad", 1000, OrchestratedRefund.STATUS_SUCCEEDED)),
                List.of(clearing("pay_one", 1000, ClearingOrder.OrderStatus.SETTLED)), List.of());
        when(payments.findById("pay_one")).thenReturn(java.util.Optional.of(p));
        when(refunds.sumAmountByPaymentIdAndStatus("pay_one", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(1000L);

        Map<String, Object> summary = service.summarize(100L, date);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ds = (List<Map<String, Object>>) summary.get("discrepancies");
        assertTrue(ds.stream().anyMatch(d -> "REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED"
                .equals(d.get("code"))));
    }

    @Test
    void clearingForUnpaidPaymentIsFlagged() {
        OrchestratedPayment p = payment("pay_proc", OrchPaymentStatus.PROCESSING, 500);
        stub(List.of(p), List.of(), List.of(clearing("pay_proc", 500, ClearingOrder.OrderStatus.PENDING)), List.of());

        Map<String, Object> summary = service.summarize(100L, date);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ds = (List<Map<String, Object>>) summary.get("discrepancies");
        assertEquals(1, summary.get("discrepancyCount"));
        assertEquals("CLEARING_FOR_UNPAID_PAYMENT", ds.get(0).get("code"));
        assertEquals(1, summary.get("clearingPendingCount"));
    }

    @Test
    void exportIncludesPaymentRowsAndDiscrepancyCodes() {
        OrchestratedPayment p = payment("pay_csv", OrchPaymentStatus.SUCCEEDED, 5000);
        stub(List.of(p), List.of(), List.of(), List.of());

        String csv = service.exportCsv(100L, date);

        assertTrue(csv.contains("# Merchant: 100"));
        assertTrue(csv.contains("payment_id,status,amount,currency,connector,clearing_status,refund_status,failure_kind,discrepancies"));
        assertTrue(csv.contains("pay_csv,SUCCEEDED,5000,USD,wechat,,,,MISSING_CLEARING_ORDER"));
        assertTrue(csv.contains("discrepancyCount=1"));
    }

    @Test
    void processingPaymentWithUnknownFailureKindIsListedAsDiscrepancy() {
        // 三态化之后：渠道结果不明的支付保持 PROCESSING + failure_kind，没有任何
        // 自动推进路径——对账必须把它显式列出来（此前报表看不见这种「悬着」的单）。
        OrchestratedPayment p = payment("pay_unknown_outcome", OrchPaymentStatus.PROCESSING, 700);
        p.setFailureKind("UNKNOWN");
        stub(List.of(p), List.of(), List.of(), List.of());

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(1, summary.get("unresolvedOutcomeCount"));
        List<Map<String, Object>> ds = (List<Map<String, Object>>) summary.get("discrepancies");
        assertTrue(ds.stream().anyMatch(d -> "UNRESOLVED_CHANNEL_OUTCOME".equals(d.get("code"))
                && "pay_unknown_outcome".equals(d.get("paymentId"))));

        String csv = service.exportCsv(100L, date);
        assertTrue(csv.contains("pay_unknown_outcome,PROCESSING,700,USD,wechat,,,UNKNOWN,UNRESOLVED_CHANNEL_OUTCOME"));
        assertTrue(csv.contains("unresolvedOutcome=1"));
    }

    @Test
    void partialRefundsAcrossReportWindowsCompareAgainstCumulativeTotal() {
        OrchestratedPayment p = payment("pay_multi", OrchPaymentStatus.SUCCEEDED, 2000);
        p.setRefundedAmount(1500);
        stub(List.of(p), List.of(refund("pay_multi", "rf_today", 500,
                        OrchestratedRefund.STATUS_SUCCEEDED)),
                List.of(clearing("pay_multi", 2000, ClearingOrder.OrderStatus.SETTLED)), List.of());
        when(payments.findById("pay_multi")).thenReturn(java.util.Optional.of(p));
        // An earlier 1000 refund is outside this window; the cumulative
        // succeeded total must still match payment.refundedAmount.
        when(refunds.sumAmountByPaymentIdAndStatus("pay_multi", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(1500L);

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(0, summary.get("discrepancyCount"));
        assertEquals(1, summary.get("refundSucceededCount"));
    }

    @Test
    void exportIncludesPerRefundDetailRows() {
        OrchestratedPayment p = payment("pay_csv", OrchPaymentStatus.REFUNDED, 2000);
        OrchestratedRefund r = refund("pay_csv", "rf_csv", 2000, OrchestratedRefund.STATUS_SUCCEEDED);
        stub(List.of(p), List.of(r),
                List.of(clearing("pay_csv", 2000, ClearingOrder.OrderStatus.SETTLED)), List.of());
        when(payments.findById("pay_csv")).thenReturn(java.util.Optional.of(p));
        when(refunds.sumAmountByPaymentIdAndStatus("pay_csv", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(2000L);

        String csv = service.exportCsv(100L, date);

        assertTrue(csv.contains("# Refund detail"));
        assertTrue(csv.contains("refund_id,payment_id,merchant_id,amount,currency,status,"
                + "connector,connector_refund_id,request_id,created_at,updated_at,ledger_posting_state"));
        assertTrue(csv.contains("rf_csv,pay_csv,100,2000,USD,SUCCEEDED,,,"));
    }

    @Test
    void refundedPaymentWithRefundOutsideWindowAndMatchingCumulativeIsNotFlagged() {
        OrchestratedPayment p = payment("pay_old_refund", OrchPaymentStatus.REFUNDED, 2000);
        stub(List.of(p), List.of(),
                List.of(clearing("pay_old_refund", 2000, ClearingOrder.OrderStatus.SETTLED)), List.of());
        when(refunds.sumAmountByPaymentIdAndStatus("pay_old_refund", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(2000L);

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(0, summary.get("discrepancyCount"));
        assertEquals(0, summary.get("refundSucceededCount"));
    }

    @Test
    void paymentRefundedAmountWithoutMatchingSucceededRefundsIsFlaggedOutsideWindow() {
        OrchestratedPayment p = payment("pay_drift", OrchPaymentStatus.SUCCEEDED, 2000);
        p.setRefundedAmount(500);
        stub(List.of(p), List.of(),
                List.of(clearing("pay_drift", 2000, ClearingOrder.OrderStatus.SETTLED)), List.of());
        when(refunds.sumAmountByPaymentIdAndStatus("pay_drift", OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(400L);

        Map<String, Object> summary = service.summarize(100L, date);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ds = (List<Map<String, Object>>) summary.get("discrepancies");
        assertTrue(ds.stream().anyMatch(d -> "REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED"
                .equals(d.get("code")) && "pay_drift".equals(d.get("paymentId"))));
    }

    @Test
    void summaryCountsRefundLedgerPostingStates() {
        OrchestratedRefund posted = refund("pay_a", "rf_posted", 100,
                OrchestratedRefund.STATUS_SUCCEEDED);
        posted.setLedgerPostingState(OrchestratedRefund.LEDGER_POSTED);
        OrchestratedRefund pending = refund("pay_b", "rf_pending", 100,
                OrchestratedRefund.STATUS_SUCCEEDED);
        OrchestratedRefund na = refund("pay_c", "rf_na", 100,
                OrchestratedRefund.STATUS_SUCCEEDED);
        na.setLedgerPostingState(OrchestratedRefund.LEDGER_NOT_APPLICABLE);
        stub(List.of(), List.of(posted, pending, na), List.of(), List.of());
        when(refunds.sumAmountByPaymentIdAndStatus(anyString(), eq(OrchestratedRefund.STATUS_SUCCEEDED)))
                .thenReturn(100L);

        Map<String, Object> summary = service.summarize(100L, date);

        assertEquals(1, summary.get("refundLedgerPostedCount"));
        assertEquals(1, summary.get("refundLedgerPendingCount"));
        assertEquals(1, summary.get("refundLedgerNotApplicableCount"));
        assertEquals(3, summary.get("refundSucceededCount"));
    }
}
