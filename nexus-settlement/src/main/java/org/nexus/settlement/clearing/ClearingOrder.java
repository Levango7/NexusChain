package org.nexus.settlement.clearing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 清算订单实体（JPA 持久化，账务核心）。
 * <p>
 * 描述单笔待结算的支付订单及其结算周期、状态等元数据。
 * 与支付层的事件模型（PaymentCompletedEvent）解耦，
 * 由 gateway 的 SettlementEventCollector 映射并按 PENDING 落库，
 * settle 成功后同键回写 SETTLED + settlementTxHash。
 * </p>
 *
 * <p>持久化设计：以 {@code orderId} 为业务主键（drain 删 PENDING → settle 同键 upsert）。
 * 保留 Jackson {@code @JsonProperty} 序列化与隐式无参构造，序列化测试零破坏。</p>
 */
@Entity
@Table(name = "clearing_order")
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ClearingOrder {

    /** 订单 ID（业务主键） */
    @Id
    @Column(name = "order_id", length = 64)
    @JsonProperty("orderId")
    private String orderId;

    /** 商户 ID */
    @Column(name = "merchant_id", length = 64, nullable = false)
    @JsonProperty("merchantId")
    private String merchantId;

    /** 金额 */
    @Column(name = "amount", precision = 36, scale = 8, nullable = false)
    @JsonProperty("amount")
    private BigDecimal amount;

    /** 币种 */
    @Column(name = "currency", length = 8, nullable = false)
    @JsonProperty("currency")
    private String currency;

    /** 结算周期 */
    @Column(name = "settlement_cycle", length = 16)
    @JsonProperty("settlementCycle")
    private String settlementCycle;

    /** 订单状态 */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    @JsonProperty("status")
    private OrderStatus status;

    /** 创建时间 */
    @Column(name = "created_at", nullable = false, columnDefinition = "TIMESTAMP(6)")
    @JsonProperty("createdAt")
    private Instant createdAt;

    /**
     * When the scheduler claimed this order into PROCESSING. Used only by the
     * safe stale-PROCESSING recovery (no ledger entries yet ⇒ requeue); hidden
     * from the legacy JSON contract.
     */
    @JsonIgnore
    @Column(name = "claimed_at", columnDefinition = "TIMESTAMP(6)")
    private Instant claimedAt;

    /** 关联支付单 ID（来自 PaymentCompletedEvent） */
    @Column(name = "payment_id")
    @JsonProperty("paymentId")
    private Long paymentId;

    /** 编排支付 ID（权威资金身份键）；历史行可为 NULL，并保留 payment_id 作为兼容关联。 */
    @Column(name = "orchestration_payment_id", length = 64, unique = true)
    @JsonProperty("orchestrationPaymentId")
    private String orchestrationPaymentId;

    /** 链上交易哈希（来自 PaymentCompletedEvent） */
    @Column(name = "chain_tx_hash", length = 128)
    @JsonProperty("chainTxHash")
    private String chainTxHash;

    /** 支付连接器 ID（如 POLYGON、ETHEREUM、STRIPE） */
    @Column(name = "connector_id", length = 32)
    @JsonProperty("connectorId")
    private String connectorId;

    /** 路由决策耗时（毫秒） */
    @Column(name = "routing_latency_ms")
    @JsonProperty("routingLatencyMs")
    private Long routingLatencyMs;

    /** 支付成本（basis points） */
    @Column(name = "cost_bps")
    @JsonProperty("costBps")
    private Integer costBps;

    /** 付款方链上地址（可选） */
    @Column(name = "payer_address", length = 128)
    @JsonProperty("payerAddress")
    private String payerAddress;

    /** 收款方链上地址（可选） */
    @Column(name = "payee_address", length = 128)
    @JsonProperty("payeeAddress")
    private String payeeAddress;

    /** 结算链上交易哈希（settle 成功后由 DefaultClearingEngine 回填。
     *  与原支付的 chainTxHash 区分：一笔支付在其自身的链上完成，
     *  结算转账是独立的第二笔链上交易） */
    @Column(name = "settlement_tx_hash", length = 128)
    @JsonProperty("settlementTxHash")
    private String settlementTxHash;

    /**
     * 订单状态枚举。
     *
     * <p>{@code AWAITING} / {@code UNVERIFIED} 是"大额签名审批执行腿"（Board 裁决
     * 20261025-0415）引入的<b>非终态</b>：待审批时钱未出，不可核对时钱可能已出，
     * 两者都绝不能记成 {@link #FAILED}。</p>
     *
     * <p>为什么不复用 {@link #PENDING}：{@code SettlementEventCollector.drainStaging()}
     * 每轮认领 PENDING 并置为 {@link #PROCESSING}，而落账在前、动链在后且
     * {@code Ledger.bookSettlement} 无按 reference 去重 ⇒ 待审批若留在可认领状态，
     * 等于**每轮重复贷账**。因此待审批必须用独立状态，由
     * {@code SettlementApprovalReconciler} 一次性收口；崩溃残留的 PROCESSING 行
     * 保留在库内用于人工/对账恢复，不再“先删后清”静默丢失。</p>
     *
     * <p>状态名故意取短（列 {@code status VARCHAR(16)}）：与退款侧的
     * {@code AWAITING_APPROVAL} / {@code RECONCILIATION_NEEDED} 同语义但免一次 DDL 加宽。</p>
     */
    public enum OrderStatus {
        PENDING,
        /** 调度器已原子认领、正在本批处理；崩溃后保留供人工核对，不会被重复认领 */
        PROCESSING,
        /** 大额结算转人工审批（钱未出，非终态，由审批推进器收口） */
        AWAITING,
        /** 结算已执行但结果不可核对（非终态，禁止自动重试，等人工核对） */
        UNVERIFIED,
        SETTLED,
        FAILED
    }

    public String getOrderId() { return orderId; }
    public void setOrderId(String orderId) { this.orderId = orderId; }

    public String getMerchantId() { return merchantId; }
    public void setMerchantId(String merchantId) { this.merchantId = merchantId; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public String getSettlementCycle() { return settlementCycle; }
    public void setSettlementCycle(String settlementCycle) { this.settlementCycle = settlementCycle; }

    public OrderStatus getStatus() { return status; }
    public void setStatus(OrderStatus status) { this.status = status; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getClaimedAt() { return claimedAt; }
    public void setClaimedAt(Instant claimedAt) { this.claimedAt = claimedAt; }

    public Long getPaymentId() { return paymentId; }
    public void setPaymentId(Long paymentId) { this.paymentId = paymentId; }

    public String getOrchestrationPaymentId() { return orchestrationPaymentId; }
    public void setOrchestrationPaymentId(String orchestrationPaymentId) {
        this.orchestrationPaymentId = orchestrationPaymentId;
    }

    public String getChainTxHash() { return chainTxHash; }
    public void setChainTxHash(String chainTxHash) { this.chainTxHash = chainTxHash; }

    public String getConnectorId() { return connectorId; }
    public void setConnectorId(String connectorId) { this.connectorId = connectorId; }

    public Long getRoutingLatencyMs() { return routingLatencyMs; }
    public void setRoutingLatencyMs(Long routingLatencyMs) { this.routingLatencyMs = routingLatencyMs; }

    public Integer getCostBps() { return costBps; }
    public void setCostBps(Integer costBps) { this.costBps = costBps; }

    public String getPayerAddress() { return payerAddress; }
    public void setPayerAddress(String payerAddress) { this.payerAddress = payerAddress; }

    public String getPayeeAddress() { return payeeAddress; }
    public void setPayeeAddress(String payeeAddress) { this.payeeAddress = payeeAddress; }

    public String getSettlementTxHash() { return settlementTxHash; }
    public void setSettlementTxHash(String settlementTxHash) { this.settlementTxHash = settlementTxHash; }
}
