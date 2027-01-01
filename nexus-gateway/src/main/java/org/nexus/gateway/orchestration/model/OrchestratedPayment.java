package org.nexus.gateway.orchestration.model;

import jakarta.persistence.*;
import java.time.Instant;

/**
 * Orchestrated Payment - the central entity tracking a payment through the orchestration engine.
 */
@Entity
@Table(name = "orchestrated_payments", indexes = {
    @Index(name = "idx_op_merchant", columnList = "merchantId"),
    @Index(name = "idx_op_status", columnList = "status"),
    @Index(name = "idx_op_connector", columnList = "connectorId")
}, uniqueConstraints = {
    // request_id is only idempotent inside one merchant: two merchants may use
    // the same caller-supplied key without seeing each other's payments.
    @UniqueConstraint(name = "uk_op_request_id", columnNames = {"merchant_id", "request_id"})
})
public class OrchestratedPayment {

    @Id
    @Column(length = 64)
    private String id;

    // Idempotency key supplied by the caller. Enforced unique per merchant
    // (uk_op_request_id on merchant_id+request_id) so duplicate creates in
    // the same tenant collapse, while other tenants cannot collide.
    // Nullable: not every payment carries an explicit request_id.
    @Column(name = "request_id", length = 128)
    private String requestId;

    @Column(nullable = false)
    private Long merchantId;

    @Column(nullable = false)
    private long amount;

    /** Cumulative amount of SUCCEEDED full/partial refunds (never above amount). */
    @Column(name = "refunded_amount", nullable = false)
    private long refundedAmount = 0;

    @Column(nullable = false, length = 16)
    private String currency;

    @Column(length = 512)
    private String description;

    @Column(nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private OrchPaymentStatus status;

    @Column(length = 64)
    private String connectorId;

    /** Connector 端到端耗时（毫秒），仅当实际测量后填充（可为 null）。 */
    @Column(name = "latency_ms")
    private Long latencyMs;

    /** Connector 成本（basis points），仅当实际测量后填充（可为 null）。 */
    @Column(name = "cost_bps")
    private Integer costBps;

    @Column(length = 128)
    private String connectorPaymentId;

    @Column(length = 128)
    private String transactionHash;

    @Column(length = 512)
    private String notifyUrl;

    @Column(length = 32)
    private String routingStrategy;

    @Column(length = 1024)
    private String metadata;

    /** 最近一次渠道失败分类；UNKNOWN/UNAVAILABLE 表示结果不可判定，禁止自动重放。 */
    @Column(name = "failure_kind", length = 16)
    private String failureKind;

    /** 最近一次渠道失败/结果未知的原因，供运营核对；最长 512。 */
    @Column(name = "failure_reason", length = 512)
    private String failureReason;

    /**
     * 付款方地址（链上支付必需；法币渠道可空）。
     *
     * <p>P0 修复（2026-10-09）：经编排链调用 chain/consortium 连接器时，
     * Connector 需要收款地址才能构造链上交易——此前该字段从未被传递，
     * 导致任何真实链上支付必失败（invalid payee address）。</p>
     */
    @Column(name = "payer_address", length = 128)
    private String payerAddress;

    /** 收款方地址（链上支付必需；法币渠道可空）。见 {@link #payerAddress} 说明。 */
    @Column(name = "payee_address", length = 128)
    private String payeeAddress;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant confirmedAt;
    private Instant expiresAt;

    @Version
    private Long version;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = Instant.now();
        if (expiresAt == null) expiresAt = createdAt.plusSeconds(1800);
    }

    // Getters and setters
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }
    public long getAmount() { return amount; }
    public void setAmount(long amount) { this.amount = amount; }
    public long getRefundedAmount() { return refundedAmount; }
    public void setRefundedAmount(long refundedAmount) { this.refundedAmount = refundedAmount; }
    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public OrchPaymentStatus getStatus() { return status; }
    public void setStatus(OrchPaymentStatus status) { this.status = status; }
    public String getConnectorId() { return connectorId; }
    public void setConnectorId(String connectorId) { this.connectorId = connectorId; }
    public Long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(Long latencyMs) { this.latencyMs = latencyMs; }
    public Integer getCostBps() { return costBps; }
    public void setCostBps(Integer costBps) { this.costBps = costBps; }
    public String getConnectorPaymentId() { return connectorPaymentId; }
    public void setConnectorPaymentId(String connectorPaymentId) { this.connectorPaymentId = connectorPaymentId; }
    public String getTransactionHash() { return transactionHash; }
    public void setTransactionHash(String transactionHash) { this.transactionHash = transactionHash; }
    public String getNotifyUrl() { return notifyUrl; }
    public void setNotifyUrl(String notifyUrl) { this.notifyUrl = notifyUrl; }
    public String getRoutingStrategy() { return routingStrategy; }
    public void setRoutingStrategy(String routingStrategy) { this.routingStrategy = routingStrategy; }
    public String getMetadata() { return metadata; }
    public void setMetadata(String metadata) { this.metadata = metadata; }
    public String getFailureKind() { return failureKind; }
    public void setFailureKind(String failureKind) { this.failureKind = failureKind; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public String getPayerAddress() { return payerAddress; }
    public void setPayerAddress(String payerAddress) { this.payerAddress = payerAddress; }
    public String getPayeeAddress() { return payeeAddress; }
    public void setPayeeAddress(String payeeAddress) { this.payeeAddress = payeeAddress; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant confirmedAt) { this.confirmedAt = confirmedAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
