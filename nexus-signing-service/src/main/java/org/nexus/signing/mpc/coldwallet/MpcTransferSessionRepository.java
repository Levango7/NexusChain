package org.nexus.signing.mpc.coldwallet;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 转账会话仓储（{@code mpc_transfer_session} 表，V9）。
 */
@Repository
public interface MpcTransferSessionRepository
        extends JpaRepository<MpcTransferSessionEntity, String> {

    Optional<MpcTransferSessionEntity> findByRequestId(String requestId);

    /** 启动对账：指定状态且心跳（updated_at）早于给定时刻 = 孤儿会话。 */
    List<MpcTransferSessionEntity> findByStatusInAndUpdatedAtBefore(
            Collection<String> statuses, LocalDateTime updatedBefore);
}
