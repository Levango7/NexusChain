package org.nexus.signing.approval;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * 审批人登记仓储（{@code signing_approval_approver} 表，V7）。
 *
 * <p>CRUD 全部由 {@link JpaRepository} 提供：读路径是 {@code existsById}
 * （每次审批决策一次主键查询），写路径是 {@code save}/{@code deleteById}
 * （ADMIN 端点低频操作）。</p>
 */
@Repository
public interface SigningApprovalApproverRepository
        extends JpaRepository<SigningApprovalApproverEntity, String> {
}
