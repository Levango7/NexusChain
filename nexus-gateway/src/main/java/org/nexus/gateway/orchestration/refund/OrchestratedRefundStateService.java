package org.nexus.gateway.orchestration.refund;

import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Short DB-transaction state transitions for full refunds. No connector/network
 * call is made here; the outer service claims a PROCESSING row, calls the
 * connector outside a DB transaction, then records the outcome here.
 */
@Service
public class OrchestratedRefundStateService {

    public record Claim(OrchestratedRefund refund, boolean created, String connectorPaymentId,
                        long paymentAmount) {}

    private final OrchestratedRefundRepository refundRepository;
    private final OrchestratedPaymentRepository paymentRepository;
    private PaymentCompletionOutboxService outboxService;

    public OrchestratedRefundStateService(OrchestratedRefundRepository refundRepository,
                                          OrchestratedPaymentRepository paymentRepository) {
        this.refundRepository = refundRepository;
        this.paymentRepository = paymentRepository;
    }

    @Autowired(required = false)
    public void setOutboxService(PaymentCompletionOutboxService outboxService) {
        this.outboxService = outboxService;
    }

    @Transactional
    public Claim claim(Long merchantId, String paymentId, long amount, String requestId) {
        OrchestratedRefund replay = refundRepository
                .findByMerchantIdAndRequestId(merchantId, requestId).orElse(null);
        if (replay != null) {
            if (!replay.getPaymentId().equals(paymentId) || replay.getAmount() != amount) {
                throw new IllegalArgumentException(
                        "request_id already used with different refund payment or amount");
            }
            return new Claim(replay, false, null, 0L);
        }

        OrchestratedPayment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("payment not found"));
        if (!merchantId.equals(payment.getMerchantId())) {
            throw new IllegalStateException("payment does not belong to merchant");
        }
        if (payment.getStatus() == OrchPaymentStatus.REFUNDED) {
            throw new IllegalStateException("payment already refunded");
        }
        if (payment.getStatus() != OrchPaymentStatus.SUCCEEDED) {
            throw new IllegalStateException("only a SUCCEEDED payment can be refunded, current="
                    + payment.getStatus());
        }
        long remaining = payment.getAmount() - payment.getRefundedAmount();
        if (remaining <= 0) {
            throw new IllegalStateException("payment has no remaining refundable amount");
        }
        if (amount > remaining) {
            throw new IllegalArgumentException(
                    "refund amount exceeds remaining refundable amount: requested=" + amount
                            + ", remaining=" + remaining);
        }
        if (payment.getConnectorId() == null || payment.getConnectorId().isBlank()
                || payment.getConnectorPaymentId() == null || payment.getConnectorPaymentId().isBlank()) {
            throw new IllegalStateException("payment has no connector refund reference");
        }
        OrchestratedRefund active = refundRepository
                .findFirstByPaymentIdAndStatusInOrderByCreatedAtDesc(paymentId, List.of(
                        OrchestratedRefund.STATUS_PROCESSING,
                        OrchestratedRefund.STATUS_SUCCEEDED,
                        OrchestratedRefund.STATUS_PENDING_APPROVAL,
                        OrchestratedRefund.STATUS_PENDING_CONFIRMATION))
                .orElse(null);
        if (active != null) {
            throw new IllegalStateException("another refund is already "
                    + active.getStatus().toLowerCase() + " for this payment");
        }

        Instant now = Instant.now();
        OrchestratedRefund refund = new OrchestratedRefund();
        refund.setId("rf_" + UUID.randomUUID().toString().replace("-", ""));
        refund.setMerchantId(merchantId);
        refund.setPaymentId(paymentId);
        refund.setRequestId(requestId);
        refund.setAmount(amount);
        refund.setCurrency(payment.getCurrency());
        refund.setStatus(OrchestratedRefund.STATUS_PROCESSING);
        refund.setConnectorId(payment.getConnectorId());
        refund.setCreatedAt(now);
        refund.setUpdatedAt(now);
        return new Claim(refundRepository.save(refund), true, payment.getConnectorPaymentId(),
                payment.getAmount());
    }

    @Transactional
    public OrchestratedRefund succeed(String refundId, String connectorRefundId) {
        OrchestratedRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("refund not found"));
        if (OrchestratedRefund.STATUS_SUCCEEDED.equals(refund.getStatus())) {
            return refund;
        }
        if (!isFinalizableStatus(refund.getStatus())) {
            throw new IllegalStateException("refund cannot succeed from status: " + refund.getStatus());
        }
        OrchestratedPayment payment = paymentRepository.findByIdForUpdate(refund.getPaymentId())
                .orElseThrow(() -> new IllegalStateException("payment not found for refund"));
        if (payment.getStatus() == OrchPaymentStatus.SUCCEEDED) {
            long newRefundedAmount = payment.getRefundedAmount() + refund.getAmount();
            if (newRefundedAmount > payment.getAmount()) {
                throw new IllegalStateException("refund total would exceed payment amount: refunded="
                        + payment.getRefundedAmount() + ", refund=" + refund.getAmount()
                        + ", payment=" + payment.getAmount());
            }
            payment.setRefundedAmount(newRefundedAmount);
            if (newRefundedAmount == payment.getAmount()) {
                payment.setStatus(OrchPaymentStatus.REFUNDED);
            }
            paymentRepository.save(payment);
            if (outboxService != null && payment.getStatus() == OrchPaymentStatus.REFUNDED) {
                // Same transaction as SUCCEEDED refund -> payment REFUNDED, so a
                // crash after commit cannot lose the final refund webhook snapshot.
                outboxService.enqueueStatusWebhook(payment);
            }
        } else if (payment.getStatus() != OrchPaymentStatus.REFUNDED) {
            throw new IllegalStateException("payment moved out of SUCCEEDED while refunding: "
                    + payment.getStatus());
        }
        refund.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        refund.setConnectorRefundId(connectorRefundId);
        refund.setErrorMessage(null);
        refund.setUpdatedAt(Instant.now());
        return refundRepository.save(refund);
    }

    @Transactional
    public OrchestratedRefund pendingApproval(String refundId, String connectorRefundId, String approvalId) {
        OrchestratedRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("refund not found"));
        if (!OrchestratedRefund.STATUS_PROCESSING.equals(refund.getStatus())) {
            return refund;
        }
        refund.setStatus(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        refund.setConnectorRefundId(connectorRefundId);
        refund.setApprovalId(approvalId);
        refund.setUpdatedAt(Instant.now());
        return refundRepository.save(refund);
    }

    /** Connector accepted the refund but has not confirmed success yet (e.g. WeChat PROCESSING). */
    @Transactional
    public OrchestratedRefund pendingConfirmation(String refundId, String connectorRefundId) {
        OrchestratedRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("refund not found"));
        if (!OrchestratedRefund.STATUS_PROCESSING.equals(refund.getStatus())) {
            return refund;
        }
        refund.setStatus(OrchestratedRefund.STATUS_PENDING_CONFIRMATION);
        refund.setConnectorRefundId(connectorRefundId);
        refund.setUpdatedAt(Instant.now());
        return refundRepository.save(refund);
    }

    @Transactional
    public OrchestratedRefund fail(String refundId, String errorMessage) {
        OrchestratedRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalArgumentException("refund not found"));
        if (OrchestratedRefund.STATUS_FAILED.equals(refund.getStatus())) {
            return refund;
        }
        if (!isFinalizableStatus(refund.getStatus())) {
            return refund;
        }
        refund.setStatus(OrchestratedRefund.STATUS_FAILED);
        refund.setErrorMessage(truncate(errorMessage));
        refund.setUpdatedAt(Instant.now());
        return refundRepository.save(refund);
    }

    /**
     * Asynchronous connector outcomes (PENDING_CONFIRMATION / PENDING_APPROVAL)
     * can still become SUCCEEDED or FAILED when the reconciler observes a
     * final connector state. PROCESSING is the direct-call state.
     */
    private static boolean isFinalizableStatus(String status) {
        return OrchestratedRefund.STATUS_PROCESSING.equals(status)
                || OrchestratedRefund.STATUS_PENDING_APPROVAL.equals(status)
                || OrchestratedRefund.STATUS_PENDING_CONFIRMATION.equals(status);
    }

    private String truncate(String message) {
        if (message == null) {
            return "refund failed";
        }
        return message.length() <= 512 ? message : message.substring(0, 512);
    }
}
