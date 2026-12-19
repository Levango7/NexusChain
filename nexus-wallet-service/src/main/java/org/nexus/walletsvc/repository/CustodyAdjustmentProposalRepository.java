package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** ADJUSTMENT 提案 Repository（V15）。 */
@Repository
public interface CustodyAdjustmentProposalRepository
        extends JpaRepository<CustodyAdjustmentProposalEntity, String> {

    /** 当前读：审批/拒绝必须串行化。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CustodyAdjustmentProposalEntity p where p.requestId = :requestId")
    Optional<CustodyAdjustmentProposalEntity> findForUpdate(@Param("requestId") String requestId);

    List<CustodyAdjustmentProposalEntity> findTop100ByStatusOrderByCreatedAtAsc(
            CustodyAdjustmentProposalEntity.Status status);

    List<CustodyAdjustmentProposalEntity> findTop100ByOrderByCreatedAtDesc();

    List<CustodyAdjustmentProposalEntity> findTop100ByStatusInOrderByExpiresAtAsc(
            Collection<CustodyAdjustmentProposalEntity.Status> statuses);
}
