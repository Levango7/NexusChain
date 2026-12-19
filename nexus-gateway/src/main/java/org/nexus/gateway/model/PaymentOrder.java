package org.nexus.gateway.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Payment order entity representing a single payment request from a merchant.
 *
 * <p>完整生命周期（11 个状态，权威定义见 {@link OrderStateMachine} 的转换表；
 * 本注释原仅列 5 个，2026-10-05 补全）：</p>
 * <ul>
 *   <li>{@code PENDING -> PAYING -> SUBMITTED -> PAID}（正常路径）或 {@code PENDING -> EXPIRED}</li>
 *   <li>{@code PAID -> REORGED}（区块重组）→ 回到 {@code PAID}（重新确认）或 {@code FAILED}（不可恢复）</li>
 *   <li>{@code PAID -> REFUND_PENDING -> REFUNDED}（退款成功）；{@code REFUND_PENDING -> PAID}
 *       （退款失败回滚，允许重试）</li>
 *   <li>{@code PAID -> VOIDED}（当日撤销，T+1 日 24:00 前，终态）</li>
 *   <li>{@code PAID -> REVERSED}（隔日冲正已结算交易，终态）</li>
 *   <li>{@code FAILED -> PENDING}（唯一的重试复活路径）</li>
 * </ul>
 * <p>终态：{@code EXPIRED} / {@code REFUNDED} / {@code VOIDED} / {@code REVERSED}。</p>
 */
@Entity
@Table(name = "payment_orders")
public class PaymentOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Globally unique order number shown to the payer. */
    @Column(name = "order_no", unique = true, nullable = false, length = 64)
    private String orderNo;

    /** Owning merchant ID. */
    @Column(name = "merchant_id", nullable = false)
    private Long merchantId;

    /**
     * 业务租户 ID（P4-T6 多租户改造，数据隔离键）。
     *
     * <p>对应 {@code tenants.tenant_id}，由 {@link org.nexus.gateway.tenant.TenantContext}
     * 在 Service 层填充。Repository 查询时按此字段过滤，确保租户间数据不可见。
     * 允许 {@code null} 以兼容多租户改造前的存量数据。</p>
     */
    @Column(name = "tenant_id", length = 64)
    private String tenantId;

    /** Token symbol (always NEX for NexusChain). */
    @Column(name = "token_symbol", nullable = false, length = 16)
    private String tokenSymbol = "NEX";

    /** Payment amount in the smallest unit of the token. */
    @Column(name = "amount", nullable = false, precision = 36, scale = 0)
    private BigDecimal amount;

    /** Optional merchant-provided description / product title. */
    @Column(name = "description", length = 256)
    private String description;

    /** Payer's wallet address. */
    @Column(name = "payer_address", length = 66)
    private String payerAddress;

    /**
     * 商户支付结果异步通知地址（A1 修复，2026-08-31 交付前审计）。
     *
     * <p>CreateOrderRequest.notifyUrl 此前为必填字段（@NotBlank）但实体无对应列——
     * 商户通知 URL 从未持久化，主链路支付完成事件只回环到自身
     * /webhooks/chain-events（配置的 callback-url），商户异步通知为死功能。
     * 落库后由 PaymentEventListener 在支付完成时投递（带 HMAC 签名）。</p>
     */
    @Column(name = "notify_url", length = 512)
    private String notifyUrl;

    /** Merchant's settlement wallet address. */
    @Column(name = "payee_address", nullable = false, length = 66)
    private String payeeAddress;

    /** On-chain transaction hash once payment is broadcast. */
    @Column(name = "chain_tx_hash", length = 128)
    private String chainTxHash;

    /** Current order status. */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private OrderStatus status = OrderStatus.PENDING;

    /**
     * On-chain finality status (NexFinality double-layer confirmation model).
     *
     * <p>Orthogonal to {@link #status} (business state machine), this field tracks
     * the degree of irreversibility of the underlying chain transaction.
     * Allowed {@code null} for backward compatibility with pre-existing data
     * that predates the finality model.</p>
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "finality_status", length = 32)
    private FinalityStatus finalityStatus;

    /** Checkout token for cashier redirect URL. */
    @Column(name = "checkout_token", unique = true, length = 128)
    private String checkoutToken;

    /**
     * 扫码支付令牌（扫码支付功能）。
     *
     * <p>创建订单时自动生成（UUID 去横线），用于生成支付二维码内容中的 token 参数。
     * 扫码支付时校验此 token 与二维码中的 token 一致，防止二维码伪造。
     * 与 checkoutToken 独立，互不影响。</p>
     */
    @Column(name = "qr_code_token", unique = true, length = 128)
    private String qrCodeToken;

    /** Order expiry time. */
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "paid_at")
    private LocalDateTime paidAt;

    /** Optimistic lock version for concurrent safety. */
    @Version
    @Column(name = "version")
    private Long version;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    // --- Enumerations ---

    public enum OrderStatus {
        PENDING, PAYING, SUBMITTED, PAID, REORGED, EXPIRED, REFUNDED, FAILED, REFUND_PENDING,
        /** 已撤销 — 当日撤销成功（T+1 日 24:00 前），终态 */
        VOIDED,
        /** 已冲正 — 隔日冲正成功（已结算交易），终态 */
        REVERSED
    }

    // --- Getters and Setters ---

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getOrderNo() { return orderNo; }
    public void setOrderNo(String orderNo) { this.orderNo = orderNo; }

    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }

    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }

    public String getTokenSymbol() { return tokenSymbol; }
    public void setTokenSymbol(String tokenSymbol) { this.tokenSymbol = tokenSymbol; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getPayerAddress() { return payerAddress; }
    public void setPayerAddress(String payerAddress) { this.payerAddress = payerAddress; }

    public String getNotifyUrl() { return notifyUrl; }
    public void setNotifyUrl(String notifyUrl) { this.notifyUrl = notifyUrl; }

    public String getPayeeAddress() { return payeeAddress; }
    public void setPayeeAddress(String payeeAddress) { this.payeeAddress = payeeAddress; }

    public String getChainTxHash() { return chainTxHash; }
    public void setChainTxHash(String chainTxHash) { this.chainTxHash = chainTxHash; }

    public OrderStatus getStatus() { return status; }
    public void setStatus(OrderStatus status) { this.status = status; }

    public FinalityStatus getFinalityStatus() { return finalityStatus; }
    public void setFinalityStatus(FinalityStatus finalityStatus) {
        this.finalityStatus = finalityStatus;
    }

    public String getCheckoutToken() { return checkoutToken; }
    public void setCheckoutToken(String checkoutToken) { this.checkoutToken = checkoutToken; }

    public String getQrCodeToken() { return qrCodeToken; }
    public void setQrCodeToken(String qrCodeToken) { this.qrCodeToken = qrCodeToken; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }

    public LocalDateTime getPaidAt() { return paidAt; }
    public void setPaidAt(LocalDateTime paidAt) { this.paidAt = paidAt; }

    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
