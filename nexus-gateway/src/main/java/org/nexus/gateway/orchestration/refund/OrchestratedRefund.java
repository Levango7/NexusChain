package org.nexus.gateway.orchestration.refund;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * Durable full or keyed partial refund for an orchestrated payment. The payment
 * row is locked while a refund is claimed; cumulative SUCCEEDED refunds are
 * tracked in payment.refundedAmount and the payment flips to REFUNDED only when
 * the full amount has been refunded. Partial refunds require a connector that
 * implements the keyed refund capability; others are rejected before calling.
 */
@Entity
@Table(name = "orchestrated_refunds",
        uniqueConstraints = @UniqueConstraint(name = "uk_or_merchant_request",
                columnNames = {"merchant_id", "request_id"}),
        indexes = {@Index(name = "idx_or_payment", columnList = "payment_id"),
                @Index(name = "idx_or_status", columnList = "status")})
public class OrchestratedRefund {

    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_PENDING_APPROVAL = "PENDING_APPROVAL";
    public static final String STATUS_PENDING_CONFIRMATION = "PENDING_CONFIRMATION";
    public static final String LEDGER_POSTED = "POSTED";
    public static final String LEDGER_NOT_APPLICABLE = "NOT_APPLICABLE";

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "merchant_id", nullable = false)
    private Long merchantId;

    @Column(name = "payment_id", nullable = false, length = 64)
    private String paymentId;

    @Column(name = "request_id", nullable = false, length = 128)
    private String requestId;

    @Column(nullable = false)
    private long amount;

    @Column(nullable = false, length = 16)
    private String currency;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "connector_id", length = 64)
    private String connectorId;

    @Column(name = "connector_refund_id", length = 128)
    private String connectorRefundId;

    @Column(name = "approval_id", length = 128)
    private String approvalId;

    @Column(name = "error_message", length = 512)
    private String errorMessage;

    /** Optional refund-ledger posting marker; null until handled (flag default off). */
    @Column(name = "ledger_posting_state", length = 24)
    private String ledgerPostingState;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }
    public String getPaymentId() { return paymentId; }
    public void setPaymentId(String paymentId) { this.paymentId = paymentId; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public long getAmount() { return amount; }
    public void setAmount(long amount) { this.amount = amount; }
    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getConnectorId() { return connectorId; }
    public void setConnectorId(String connectorId) { this.connectorId = connectorId; }
    public String getConnectorRefundId() { return connectorRefundId; }
    public void setConnectorRefundId(String connectorRefundId) { this.connectorRefundId = connectorRefundId; }
    public String getApprovalId() { return approvalId; }
    public void setApprovalId(String approvalId) { this.approvalId = approvalId; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getLedgerPostingState() { return ledgerPostingState; }
    public void setLedgerPostingState(String ledgerPostingState) { this.ledgerPostingState = ledgerPostingState; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
