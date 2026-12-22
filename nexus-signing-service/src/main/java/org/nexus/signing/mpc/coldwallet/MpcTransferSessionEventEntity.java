package org.nexus.signing.mpc.coldwallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 转账会话状态迁移事件（{@code mpc_transfer_session_event} 表，V9）。
 *
 * <p>追加写、不改写：每次状态迁移（受理/签名/聚合/广播成功/失败/过期/取消）
 * 落一行，记录「谁（actor）在什么时候把会话推到哪个状态、为什么」。
 * 会话行只保留当前状态，历史靠本表追溯——审计要的是流水，不是最后一帧。</p>
 */
@Entity
@Table(name = "mpc_transfer_session_event")
public class MpcTransferSessionEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "event_id")
    private Long eventId;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "reason", length = 1024)
    private String reason;

    /** 操作人（JWT subject / "system" / "reconciler"）。 */
    @Column(name = "actor", length = 128)
    private String actor;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    /** JPA 反射用。 */
    protected MpcTransferSessionEventEntity() {
    }

    public MpcTransferSessionEventEntity(String sessionId, String status,
                                         String reason, String actor, LocalDateTime occurredAt) {
        this.sessionId = sessionId;
        this.status = status;
        this.reason = reason;
        this.actor = actor;
        this.occurredAt = occurredAt;
    }

    public Long getEventId() { return eventId; }
    public String getSessionId() { return sessionId; }
    public String getStatus() { return status; }
    public String getReason() { return reason; }
    public String getActor() { return actor; }
    public LocalDateTime getOccurredAt() { return occurredAt; }
}
