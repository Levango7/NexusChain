package org.nexus.signing.mpc.coldwallet;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 转账会话事件仓储（{@code mpc_transfer_session_event} 表，V9）。
 */
@Repository
public interface MpcTransferSessionEventRepository
        extends JpaRepository<MpcTransferSessionEventEntity, Long> {

    List<MpcTransferSessionEventEntity> findBySessionIdOrderByEventIdAsc(String sessionId);
}
