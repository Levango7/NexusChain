package org.nexus.signing.mpc.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 冷钱包转账 requestId 去重登记行（{@code mpc_transfer_request} 表，V8）。
 *
 * <p>主键即 requestId（业务幂等键），不引入自增 id：一行 = 一次成功受理的
 * 「requestId → 会话」绑定，跨副本并发双受理由主键冲突收敛（DB 唯一键兜底，
 * 而非应用层 check-then-act）。</p>
 */
@Entity
@Table(name = "mpc_transfer_request")
public class MpcTransferRequestEntity {

    /** 业务幂等键（HTTP 入口已 trim、限长 128）。 */
    @Id
    @Column(name = "request_id", nullable = false, length = 128)
    private String requestId;

    /** 钱包 + 完整待签载荷的 SHA-256（hex，64 字符）：同键异载荷冲突判定依据。 */
    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    /** 首次受理生成的会话 ID（UUID）：同键重放回放该 ID。 */
    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    /** 受理时间（UTC）。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** JPA 反射用。 */
    protected MpcTransferRequestEntity() {
    }

    public MpcTransferRequestEntity(String requestId, String payloadHash,
                                    String sessionId, LocalDateTime createdAt) {
        this.requestId = requestId;
        this.payloadHash = payloadHash;
        this.sessionId = sessionId;
        this.createdAt = createdAt;
    }

    public String getRequestId() {
        return requestId;
    }

    public String getPayloadHash() {
        return payloadHash;
    }

    public String getSessionId() {
        return sessionId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
