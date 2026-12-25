package org.nexus.signing.mpc.coldwallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * MPC 钱包行（{@code mpc_wallet} 表，V9）——钱包登记信息的持久化副本。
 *
 * <p>仅存"公开元数据"（joint public key、参与者、阈值、状态）；私钥份额
 * 驻留 MPC 引擎进程/磁盘，绝不进这道库。</p>
 */
@Entity
@Table(name = "mpc_wallet")
public class MpcWalletEntity {

    @Id
    @Column(name = "wallet_id", nullable = false, length = 128)
    private String walletId;

    /** 参与者 ID 列表（JSON 数组；仅 ID，不含任何密钥材料）。 */
    @Column(name = "participants_json", nullable = false, length = 4000)
    private String participantsJson;

    @Column(name = "sign_threshold", nullable = false)
    private Integer threshold;

    @Column(name = "public_key", length = 256)
    private String publicKey;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "last_rotated_at")
    private LocalDateTime lastRotatedAt;

    @Column(name = "label", length = 128)
    private String label;

    /** JPA 反射用。 */
    protected MpcWalletEntity() {
    }

    public MpcWalletEntity(String walletId) {
        this.walletId = walletId;
    }

    public String getWalletId() { return walletId; }
    public String getParticipantsJson() { return participantsJson; }
    public void setParticipantsJson(String participantsJson) { this.participantsJson = participantsJson; }
    public Integer getThreshold() { return threshold; }
    public void setThreshold(Integer threshold) { this.threshold = threshold; }
    public String getPublicKey() { return publicKey; }
    public void setPublicKey(String publicKey) { this.publicKey = publicKey; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getLastRotatedAt() { return lastRotatedAt; }
    public void setLastRotatedAt(LocalDateTime lastRotatedAt) { this.lastRotatedAt = lastRotatedAt; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
}
