package org.nexus.gateway.recovery;

import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutbox;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxRepository;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only operator diagnostics + helpers for recovery metrics. Lists are
 * intentionally bounded samples (100 rows per status) and never mutate state.
 */
@Service
public class RecoveryDiagnosticsService {

    public record Counts(long refundPendingApproval, long refundPendingConfirmation,
                         long completionOutboxFailed, long completionOutboxPending,
                         long clearingProcessing, long refundLedgerPending) {}

    private final OrchestratedRefundRepository refundRepository;
    private final PaymentCompletionOutboxRepository outboxRepository;
    private final ClearingOrderRepository clearingOrderRepository;
    private final Ledger ledger;

    public RecoveryDiagnosticsService(OrchestratedRefundRepository refundRepository,
                                      PaymentCompletionOutboxRepository outboxRepository,
                                      ClearingOrderRepository clearingOrderRepository,
                                      Ledger ledger) {
        this.refundRepository = refundRepository;
        this.outboxRepository = outboxRepository;
        this.clearingOrderRepository = clearingOrderRepository;
        this.ledger = ledger;
    }

    @Transactional(readOnly = true)
    public Counts counts() {
        return new Counts(
                refundRepository.countByStatus(OrchestratedRefund.STATUS_PENDING_APPROVAL),
                refundRepository.countByStatus(OrchestratedRefund.STATUS_PENDING_CONFIRMATION),
                outboxRepository.countByStatus(PaymentCompletionOutbox.STATUS_FAILED),
                outboxRepository.countByStatus(PaymentCompletionOutbox.STATUS_PENDING),
                clearingOrderRepository.countByStatus(ClearingOrder.OrderStatus.PROCESSING),
                refundRepository.countByStatusAndLedgerPostingStateIsNull(
                        OrchestratedRefund.STATUS_SUCCEEDED));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> pendingRefunds() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String status : List.of(
                OrchestratedRefund.STATUS_PENDING_APPROVAL,
                OrchestratedRefund.STATUS_PENDING_CONFIRMATION)) {
            for (OrchestratedRefund refund : refundRepository
                    .findTop100ByStatusOrderByUpdatedAtAsc(status)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", refund.getId());
                row.put("paymentId", refund.getPaymentId());
                row.put("merchantId", refund.getMerchantId());
                row.put("amount", refund.getAmount());
                row.put("currency", refund.getCurrency());
                row.put("status", refund.getStatus());
                row.put("connectorId", refund.getConnectorId());
                row.put("connectorRefundId", refund.getConnectorRefundId());
                row.put("approvalId", refund.getApprovalId());
                row.put("errorMessage", refund.getErrorMessage());
                row.put("createdAt", refund.getCreatedAt());
                row.put("updatedAt", refund.getUpdatedAt());
                rows.add(row);
            }
        }
        return rows;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> processingClearing() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ClearingOrder order : clearingOrderRepository
                .findTop100ByStatusOrderByOrderIdAsc(ClearingOrder.OrderStatus.PROCESSING)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("orderId", order.getOrderId());
            row.put("merchantId", order.getMerchantId());
            row.put("amount", order.getAmount());
            row.put("currency", order.getCurrency());
            row.put("status", order.getStatus());
            row.put("paymentId", order.getPaymentId());
            row.put("claimedAt", order.getClaimedAt());
            row.put("createdAt", order.getCreatedAt());
            row.put("ledgerBooked", ledger.hasSettlementEntries(order.getOrderId()));
            row.put("reversalExists", ledger.hasSettlementEntries(order.getOrderId() + ":REV"));
            rows.add(row);
        }
        return rows;
    }
}
