package org.nexus.signing.mpc.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * 冷钱包转账 requestId 去重仓储（{@code mpc_transfer_request} 表，V8）。
 *
 * <p>读路径 {@code findById}（受理时一次主键查询）；写路径
 * {@code saveAndFlush}——显式 flush 让并发双写的主键冲突在 catch 语义内
 * 浮出（裸 {@code save} 的 flush 滞后到事务提交，异常会逃出本方法）。</p>
 */
@Repository
public interface MpcTransferRequestRepository
        extends JpaRepository<MpcTransferRequestEntity, String> {
}
