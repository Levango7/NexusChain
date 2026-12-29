package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodyManualRebalanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 人工 cold→hot 调拨申请 Repository（V16）。 */
@Repository
public interface CustodyManualRebalanceRepository
        extends JpaRepository<CustodyManualRebalanceEntity, String> {

    /** 当前读：审批/确认/拒绝必须串行化。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CustodyManualRebalanceEntity r where r.requestId = :requestId")
    Optional<CustodyManualRebalanceEntity> findForUpdate(@Param("requestId") String requestId);

    List<CustodyManualRebalanceEntity> findTop100ByStatusOrderByCreatedAtAsc(
            CustodyManualRebalanceEntity.Status status);

    List<CustodyManualRebalanceEntity> findTop100ByOrderByCreatedAtDesc();

    List<CustodyManualRebalanceEntity> findTop100ByStatusInOrderByExpiresAtAsc(
            Collection<CustodyManualRebalanceEntity.Status> statuses);
}
