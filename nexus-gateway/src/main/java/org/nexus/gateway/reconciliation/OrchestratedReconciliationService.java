package org.nexus.gateway.reconciliation;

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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Read-only reconciliation report for orchestrated payments, refunds and
 * clearing. It fills the gap where the legacy reconciliation file service only
 * read PaymentOrder. Report-only: no ledger writes and no money movement.
 *
 * <p>Discrepancies are explicit and deterministic: a SUCCEEDED/REFUNDED payment
 * without a clearing order, a clearing amount mismatch, clearing for an unpaid
 * payment, or a SUCCEEDED refund whose payment is not REFUNDED. Normal T+N
 * PENDING/PROCESSING clearing orders are counted separately, not called errors.</p>
 */
@Service
public class OrchestratedReconciliationService {

    private final OrchestratedPaymentRepository paymentRepository;
    private final OrchestratedRefundRepository refundRepository;
    private final ClearingOrderRepository clearingOrderRepository;
    private final ClearingSettlementRecordRepository settlementRecordRepository;

    public OrchestratedReconciliationService(OrchestratedPaymentRepository paymentRepository,
                                             OrchestratedRefundRepository refundRepository,
                                             ClearingOrderRepository clearingOrderRepository,
                                             ClearingSettlementRecordRepository settlementRecordRepository) {
        this.paymentRepository = paymentRepository;
        this.refundRepository = refundRepository;
        this.clearingOrderRepository = clearingOrderRepository;
        this.settlementRecordRepository = settlementRecordRepository;
    }

    private record Row(OrchestratedPayment payment, ClearingOrder clearing,
                       String refundStatuses, List<String> discrepancyCodes) {}

    private record Report(ZoneId zone, LocalDate date, List<Row> rows,
                          List<OrchestratedRefund> refunds, Map<String, Object> summary) {}

    @Transactional(readOnly = true)
    public Map<String, Object> summarize(Long merchantId, LocalDate date) {
        return load(merchantId, date).summary();
    }

    @Transactional(readOnly = true)
    public String exportCsv(Long merchantId, LocalDate date) {
        Report report = load(merchantId, date);
        StringBuilder csv = new StringBuilder();
        csv.append("# NexusChain Orchestrated Payment Reconciliation\n");
        csv.append("# Merchant: ").append(merchantId).append("\n");
        csv.append("# Date: ").append(date).append("\n");
        csv.append("# Timezone: ").append(report.zone()).append("\n");
        csv.append("# Generated: ").append(DateTimeFormatter.ISO_INSTANT.format(Instant.now())).append("\n");
        csv.append("payment_id,status,amount,currency,connector,clearing_status,refund_status,failure_kind,discrepancies\n");
        for (Row row : report.rows()) {
            csv.append(csv(row.payment().getId())).append(',')
                    .append(csv(row.payment().getStatus() != null ? row.payment().getStatus().name() : ""))
                    .append(',')
                    .append(row.payment().getAmount()).append(',')
                    .append(csv(row.payment().getCurrency())).append(',')
                    .append(csv(row.payment().getConnectorId())).append(',')
                    .append(csv(row.clearing() != null && row.clearing().getStatus() != null
                            ? row.clearing().getStatus().name() : "")).append(',')
                    .append(csv(row.refundStatuses())).append(',')
                    .append(csv(row.payment().getFailureKind() == null
                            ? "" : row.payment().getFailureKind())).append(',')
                    .append(csv(String.join("|", row.discrepancyCodes()))).append('\n');
        }
        csv.append("\n# Refund detail\n");
        csv.append("refund_id,payment_id,merchant_id,amount,currency,status,connector,connector_refund_id,request_id,created_at,updated_at,ledger_posting_state\n");
        for (OrchestratedRefund refund : report.refunds()) {
            csv.append(csv(refund.getId())).append(',')
                    .append(csv(refund.getPaymentId())).append(',')
                    .append(refund.getMerchantId() == null ? "" : refund.getMerchantId()).append(',')
                    .append(refund.getAmount()).append(',')
                    .append(csv(refund.getCurrency())).append(',')
                    .append(csv(refund.getStatus())).append(',')
                    .append(csv(refund.getConnectorId())).append(',')
                    .append(csv(refund.getConnectorRefundId())).append(',')
                    .append(csv(refund.getRequestId())).append(',')
                    .append(csv(refund.getCreatedAt() != null
                            ? DateTimeFormatter.ISO_INSTANT.format(refund.getCreatedAt()) : "")).append(',')
                    .append(csv(refund.getUpdatedAt() != null
                            ? DateTimeFormatter.ISO_INSTANT.format(refund.getUpdatedAt()) : "")).append(',')
                    .append(csv(refund.getLedgerPostingState())).append('\n');
        }
        Map<String, Object> s = report.summary();
        csv.append("# Summary: payments=").append(s.get("paymentCount"))
                .append(", succeeded=").append(s.get("succeededCount"))
                .append(", refunded=").append(s.get("refundedCount"))
                .append(", refundLedgerPosted=").append(s.get("refundLedgerPostedCount"))
                .append(", refundLedgerPending=").append(s.get("refundLedgerPendingCount"))
                .append(", clearingSettled=").append(s.get("clearingSettledCount"))
                .append(", unresolvedOutcome=").append(s.get("unresolvedOutcomeCount"))
                .append(", discrepancyCount=").append(s.get("discrepancyCount")).append('\n');
        return csv.toString();
    }

    private Report load(Long merchantId, LocalDate date) {
        ZoneId zone = ZoneId.systemDefault();
        Instant start = date.atStartOfDay(zone).toInstant();
        Instant end = date.plusDays(1).atStartOfDay(zone).toInstant();
        LocalDateTime localStart = LocalDateTime.of(date, LocalTime.MIN);
        LocalDateTime localEnd = localStart.plusDays(1);

        List<OrchestratedPayment> payments = paymentRepository
                .findByMerchantIdAndCreatedAtBetween(merchantId, start, end);
        List<OrchestratedRefund> refunds = refundRepository
                .findByMerchantIdAndCreatedAtBetween(merchantId, start, end);
        List<ClearingOrder> clearingOrders = clearingOrderRepository
                .findByMerchantIdAndCreatedAtBetween(String.valueOf(merchantId), start, end);
        List<ClearingSettlementRecord> settlementRecords = settlementRecordRepository
                .findByMerchantIdAndCreatedAtBetween(merchantId, localStart, localEnd);

        Map<String, ClearingOrder> clearingByOrchestrationPaymentId = new LinkedHashMap<>();
        Map<Long, ClearingOrder> clearingByLegacyPaymentId = new LinkedHashMap<>();
        for (ClearingOrder order : clearingOrders) {
            if (order.getOrchestrationPaymentId() != null
                    && !order.getOrchestrationPaymentId().isBlank()) {
                clearingByOrchestrationPaymentId.putIfAbsent(
                        order.getOrchestrationPaymentId(), order);
            } else if (order.getPaymentId() != null) {
                clearingByLegacyPaymentId.putIfAbsent(order.getPaymentId(), order);
            }
        }
        Map<String, List<OrchestratedRefund>> refundsByPayment = refunds.stream()
                .collect(Collectors.groupingBy(OrchestratedRefund::getPaymentId));

        List<Row> rows = new ArrayList<>();
        List<Map<String, Object>> discrepancies = new ArrayList<>();
        BigDecimal succeededAmount = BigDecimal.ZERO;
        BigDecimal refundedAmount = BigDecimal.ZERO;
        int succeededCount = 0;
        int refundedCount = 0;
        int unresolvedOutcomeCount = 0;
        for (OrchestratedPayment payment : payments) {
            ClearingOrder clearing = clearingByOrchestrationPaymentId.get(payment.getId());
            if (clearing == null) {
                clearing = clearingByLegacyPaymentId.get((long) payment.getId().hashCode());
            }
            boolean paid = payment.getStatus() == OrchPaymentStatus.SUCCEEDED
                    || payment.getStatus() == OrchPaymentStatus.REFUNDED;
            List<String> codes = new ArrayList<>();
            if (paid && clearing == null) {
                codes.add("MISSING_CLEARING_ORDER");
                addDiscrepancy(discrepancies, "MISSING_CLEARING_ORDER", payment.getId(),
                        "SUCCEEDED/REFUNDED payment has no clearing_order in the report window");
            }
            if (clearing != null) {
                if (!paid) {
                    codes.add("CLEARING_FOR_UNPAID_PAYMENT");
                    addDiscrepancy(discrepancies, "CLEARING_FOR_UNPAID_PAYMENT", payment.getId(),
                            "clearing_order exists while payment status is " + payment.getStatus());
                }
                BigDecimal expected = BigDecimal.valueOf(payment.getAmount());
                if (clearing.getAmount() == null || clearing.getAmount().compareTo(expected) != 0) {
                    codes.add("CLEARING_AMOUNT_MISMATCH");
                    addDiscrepancy(discrepancies, "CLEARING_AMOUNT_MISMATCH", payment.getId(),
                            "payment amount " + expected + " vs clearing amount " + clearing.getAmount());
                }
            }
            // 三态化（#1006/#1013）：渠道结果未知/不可用的 PROCESSING 支付带 failure_kind
            // 标记，没有任何自动推进路径。在对账里显式列为差异，给运营一个发现与
            // 人工裁决的入口（此前这类支付静默挂在 PROCESSING，报表完全看不见）。
            String failureKind = payment.getFailureKind();
            if (payment.getStatus() == OrchPaymentStatus.PROCESSING
                    && failureKind != null && !failureKind.isBlank()) {
                unresolvedOutcomeCount++;
                codes.add("UNRESOLVED_CHANNEL_OUTCOME");
                addDiscrepancy(discrepancies, "UNRESOLVED_CHANNEL_OUTCOME", payment.getId(),
                        "payment PROCESSING with failure_kind=" + failureKind);
            }
            if (payment.getStatus() == OrchPaymentStatus.SUCCEEDED) {
                succeededCount++;
                succeededAmount = succeededAmount.add(BigDecimal.valueOf(payment.getAmount()));
            } else if (payment.getStatus() == OrchPaymentStatus.REFUNDED) {
                refundedCount++;
                refundedAmount = refundedAmount.add(BigDecimal.valueOf(payment.getAmount()));
            }
            List<OrchestratedRefund> paymentRefunds = refundsByPayment.getOrDefault(payment.getId(), List.of());
            String refundStatuses = paymentRefunds.stream()
                    .map(OrchestratedRefund::getStatus)
                    .distinct()
                    .collect(Collectors.joining("|"));
            rows.add(new Row(payment, clearing, refundStatuses, codes));
        }

        int refundSucceededCount = 0;
        BigDecimal refundSucceededAmount = BigDecimal.ZERO;
        int refundLedgerPostedCount = 0;
        int refundLedgerPendingCount = 0;
        int refundLedgerNotApplicableCount = 0;
        Map<String, Long> succeededRefundByPayment = new LinkedHashMap<>();
        for (OrchestratedRefund refund : refunds) {
            if (!OrchestratedRefund.STATUS_SUCCEEDED.equals(refund.getStatus())) {
                continue;
            }
            refundSucceededCount++;
            refundSucceededAmount = refundSucceededAmount.add(BigDecimal.valueOf(refund.getAmount()));
            succeededRefundByPayment.merge(refund.getPaymentId(), refund.getAmount(), Long::sum);
            if (OrchestratedRefund.LEDGER_POSTED.equals(refund.getLedgerPostingState())) {
                refundLedgerPostedCount++;
            } else if (OrchestratedRefund.LEDGER_NOT_APPLICABLE.equals(refund.getLedgerPostingState())) {
                refundLedgerNotApplicableCount++;
            } else {
                refundLedgerPendingCount++;
            }
        }
        // Check every payment in this window that claims refunded money even
        // when its succeeded refund rows fall outside the report date. This
        // catches status/refundedAmount drift for cross-window refunds and
        // genuinely refunded payments whose refund happened on another day.
        Set<String> checkedPayments = new HashSet<>();
        for (OrchestratedPayment payment : payments) {
            if (payment.getStatus() == OrchPaymentStatus.REFUNDED || payment.getRefundedAmount() > 0) {
                Long cumulativeTotal = refundRepository.sumAmountByPaymentIdAndStatus(
                        payment.getId(), OrchestratedRefund.STATUS_SUCCEEDED);
                long cumulative = cumulativeTotal != null ? cumulativeTotal : 0L;
                if (!isRefundConsistent(payment, cumulative)) {
                    addDiscrepancy(discrepancies, "REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED",
                            payment.getId(),
                            "payment status=" + payment.getStatus()
                                    + ", refundedAmount=" + payment.getRefundedAmount()
                                    + " but cumulative SUCCEEDED refunds=" + cumulative);
                }
                checkedPayments.add(payment.getId());
            }
        }
        for (Map.Entry<String, Long> entry : succeededRefundByPayment.entrySet()) {
            if (checkedPayments.contains(entry.getKey())) {
                continue;
            }
            OrchestratedPayment payment = paymentRepository.findById(entry.getKey()).orElse(null);
            boolean consistent = false;
            Long cumulativeTotal = refundRepository.sumAmountByPaymentIdAndStatus(
                    entry.getKey(), OrchestratedRefund.STATUS_SUCCEEDED);
            long cumulative = cumulativeTotal != null ? cumulativeTotal : entry.getValue();
            if (payment != null) {
                consistent = isRefundConsistent(payment, cumulative);
            }
            if (!consistent) {
                addDiscrepancy(discrepancies, "REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED",
                        entry.getKey(),
                        "SUCCEEDED refunds cumulative total " + cumulative + " but payment "
                                + (payment == null ? "is missing"
                                    : "status=" + payment.getStatus()
                                      + ", refundedAmount=" + payment.getRefundedAmount()));
            }
        }

        int pending = 0, processing = 0, settled = 0, failed = 0, awaiting = 0, unverified = 0;
        BigDecimal settledAmount = BigDecimal.ZERO;
        for (ClearingOrder order : clearingOrders) {
            if (order.getStatus() == null) {
                continue;
            }
            switch (order.getStatus()) {
                case PENDING -> pending++;
                case PROCESSING -> processing++;
                case SETTLED -> {
                    settled++;
                    if (order.getAmount() != null) {
                        settledAmount = settledAmount.add(order.getAmount());
                    }
                }
                case FAILED -> failed++;
                case AWAITING -> awaiting++;
                case UNVERIFIED -> unverified++;
                default -> { }
            }
        }
        int bookedCount = 0;
        BigDecimal bookedAmount = BigDecimal.ZERO;
        for (ClearingSettlementRecord record : settlementRecords) {
            if (record.getBookingStatus() == BookingStatus.BOOKED) {
                bookedCount++;
                if (record.getAmount() != null) {
                    bookedAmount = bookedAmount.add(record.getAmount());
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("merchantId", merchantId);
        summary.put("date", date.toString());
        summary.put("timezone", zone.getId());
        summary.put("paymentCount", payments.size());
        summary.put("succeededCount", succeededCount);
        summary.put("succeededAmount", succeededAmount);
        summary.put("refundedCount", refundedCount);
        summary.put("refundedAmount", refundedAmount);
        summary.put("refundSucceededCount", refundSucceededCount);
        summary.put("refundSucceededAmount", refundSucceededAmount);
        summary.put("refundLedgerPostedCount", refundLedgerPostedCount);
        summary.put("refundLedgerPendingCount", refundLedgerPendingCount);
        summary.put("refundLedgerNotApplicableCount", refundLedgerNotApplicableCount);
        summary.put("clearingCount", clearingOrders.size());
        summary.put("clearingPendingCount", pending);
        summary.put("clearingProcessingCount", processing);
        summary.put("clearingSettledCount", settled);
        summary.put("clearingFailedCount", failed);
        summary.put("clearingAwaitingCount", awaiting);
        summary.put("clearingUnverifiedCount", unverified);
        summary.put("clearingSettledAmount", settledAmount);
        summary.put("settlementRecordCount", settlementRecords.size());
        summary.put("settlementBookedCount", bookedCount);
        summary.put("settlementBookedAmount", bookedAmount);
        summary.put("unresolvedOutcomeCount", unresolvedOutcomeCount);
        summary.put("discrepancyCount", discrepancies.size());
        summary.put("discrepancies", discrepancies);
        return new Report(zone, date, rows, refunds, summary);
    }

    private static boolean isRefundConsistent(OrchestratedPayment payment, long cumulative) {
        long recorded = payment.getRefundedAmount();
        return recorded == cumulative
                && ((payment.getStatus() == OrchPaymentStatus.REFUNDED
                        && recorded == payment.getAmount())
                    || (payment.getStatus() == OrchPaymentStatus.SUCCEEDED
                        && recorded < payment.getAmount()));
    }

    private void addDiscrepancy(List<Map<String, Object>> discrepancies,
                                String code, String paymentId, String detail) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", code);
        d.put("paymentId", paymentId);
        d.put("detail", detail);
        discrepancies.add(d);
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
