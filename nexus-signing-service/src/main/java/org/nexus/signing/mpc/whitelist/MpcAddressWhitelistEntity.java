package org.nexus.signing.mpc.whitelist;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * MPC 冷钱包出金地址白名单行（{@code mpc_address_whitelist} 表，V6）。
 *
 * <p>主键即地址本身（小写归一化后），不引入自增 id：白名单是集合语义，
 * "地址 → 元数据"，重复登记走 upsert 而非插入第二行。</p>
 *
 * <p>并发说明：写入只发生在 ADMIN 端点（低频），且 address 是主键——
 * 并发重复登记由主键冲突/同值覆盖收敛，不需要乐观锁列。</p>
 */
@Entity
@Table(name = "mpc_address_whitelist")
public class MpcAddressWhitelistEntity {

    /** 出金地址（统一小写；EVM 0x + 40 hex）。 */
    @Id
    @Column(name = "address", nullable = false, length = 64)
    private String address;

    /** 备注/对手方名称（审计展示，不参与校验）。 */
    @Column(name = "label", length = 128)
    private String label;

    /** 登记操作人（JWT subject，审计展示）。 */
    @Column(name = "created_by", length = 128)
    private String createdBy;

    /** 登记时间（UTC）。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** JPA 反射用。 */
    protected MpcAddressWhitelistEntity() {
    }

    public MpcAddressWhitelistEntity(String address) {
        this.address = address;
    }

    public String getAddress() {
        return address;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
