package org.nexus.signing.mpc.coldwallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 冷钱包转账会话行（{@code mpc_transfer_session} 表，V9）。
 *
 * <p>主键 = 转账会话 ID；request_id 唯一（与 V8 {@code mpc_transfer_request}
 * 双保险：V8 记「requestId → 首次会话」的业务幂等绑定，本表记会话本身）。
 * 金额用 DECIMAL(38,18) 与引擎侧 secp256k1 金额精度对齐；时间列一律 UTC
 * 的 {@link LocalDateTime}（与 V6 白名单表同口径）。</p>
 *
 * <p>为什么不存轮次消息：CGGMP21 轮次消息含随机性、只有当场有效；跨副本
 * 恢复所需的是参与者（endpoint）+ 阈值 + 待签载荷 + 已产出的签名份额。</p>
 */
@Entity
@Table(name = "mpc_transfer_session")
public class MpcTransferSessionEntity {

    @Id
    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(name = "request_id", nullable = false, length = 128)
    private String requestId;

    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    @Column(name = "wallet_id", nullable = false, length = 128)
    private String walletId;

    @Column(name = "from_address", nullable = false, length = 128)
    private String fromAddress;

    @Column(name = "to_address", nullable = false, length = 128)
    private String toAddress;

    @Column(name = "amount", nullable = false, precision = 38, scale = 18)
    private BigDecimal amount;

    @Column(name = "asset", nullable = false, length = 32)
    private String asset;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "failure_reason", length = 1024)
    private String failureReason;

    @Column(name = "chain_tx_hash", length = 128)
    private String chainTxHash;

    @Column(name = "tx_data_hex", nullable = false, length = 2048)
    private String txDataHex;

    @Column(name = "sign_threshold", nullable = false)
    private int signThreshold;

    @Column(name = "participant_count", nullable = false)
    private int participantCount;

    @Column(name = "participants_json", nullable = false, length = 4000)
    private String participantsJson;

    @Column(name = "signature_hex", length = 512)
    private String signatureHex;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    /** 最后写入时间——作心跳，启动对账据此判断僵尸会话（不能误杀其它副本在跑的会话）。 */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** JPA 反射用。 */
    protected MpcTransferSessionEntity() {
    }

    public MpcTransferSessionEntity(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getSessionId() { return sessionId; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public String getPayloadHash() { return payloadHash; }
    public void setPayloadHash(String payloadHash) { this.payloadHash = payloadHash; }
    public String getWalletId() { return walletId; }
    public void setWalletId(String walletId) { this.walletId = walletId; }
    public String getFromAddress() { return fromAddress; }
    public void setFromAddress(String fromAddress) { this.fromAddress = fromAddress; }
    public String getToAddress() { return toAddress; }
    public void setToAddress(String toAddress) { this.toAddress = toAddress; }
    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }
    public String getAsset() { return asset; }
    public void setAsset(String asset) { this.asset = asset; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public String getChainTxHash() { return chainTxHash; }
    public void setChainTxHash(String chainTxHash) { this.chainTxHash = chainTxHash; }
    public String getTxDataHex() { return txDataHex; }
    public void setTxDataHex(String txDataHex) { this.txDataHex = txDataHex; }
    public int getSignThreshold() { return signThreshold; }
    public void setSignThreshold(int signThreshold) { this.signThreshold = signThreshold; }
    public int getParticipantCount() { return participantCount; }
    public void setParticipantCount(int participantCount) { this.participantCount = participantCount; }
    public String getParticipantsJson() { return participantsJson; }
    public void setParticipantsJson(String participantsJson) { this.participantsJson = participantsJson; }
    public String getSignatureHex() { return signatureHex; }
    public void setSignatureHex(String signatureHex) { this.signatureHex = signatureHex; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
