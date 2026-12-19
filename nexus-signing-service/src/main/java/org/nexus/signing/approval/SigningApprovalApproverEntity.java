package org.nexus.signing.approval;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 审批人登记行（{@code signing_approval_approver} 表，V7）。
 *
 * <p>主键即审批人标识本身（JWT subject，大小写敏感），不引入自增 id：
 * 名单是集合语义，"标识 → 元数据"，重复登记走 upsert 而非插入第二行。</p>
 *
 * <p>并发说明：写入只发生在 ADMIN 端点（低频），且 approver 是主键——
 * 并发重复登记由主键冲突/同值覆盖收敛，不需要乐观锁列。</p>
 */
@Entity
@Table(name = "signing_approval_approver")
public class SigningApprovalApproverEntity {

    /** 审批人标识（JWT subject，大小写敏感）。 */
    @Id
    @Column(name = "approver", nullable = false, length = 128)
    private String approver;

    /** 备注（审计展示，不参与校验）。 */
    @Column(name = "label", length = 128)
    private String label;

    /** 登记操作人（JWT subject，审计展示）。 */
    @Column(name = "created_by", length = 128)
    private String createdBy;

    /** 登记时间（UTC）。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** JPA 反射用。 */
    protected SigningApprovalApproverEntity() {
    }

    public SigningApprovalApproverEntity(String approver) {
        this.approver = approver;
    }

    public String getApprover() {
        return approver;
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
