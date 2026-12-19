package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodySweepIntentEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 手工 HOT→COLD 归集意图 Repository（V14）。 */
@Repository
public interface CustodySweepIntentRepository
        extends JpaRepository<CustodySweepIntentEntity, String> {

    /** 当前读（SELECT ... FOR UPDATE）：状态机推进必须串行化。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from CustodySweepIntentEntity s where s.requestId = :requestId")
    Optional<CustodySweepIntentEntity> findForUpdate(@Param("requestId") String requestId);

    /**
     * 抢占执行权：只有 PENDING → EXECUTING 的 CAS 成功者可以发起链上广播。
     * 返回 1 = 本次调用抢占成功；0 = 已被其他线程/副本推进或不存在。
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE CustodySweepIntentEntity s SET s.status = :to, s.executedAt = :now, "
            + "s.updatedAt = :now, s.version = s.version + 1 "
            + "WHERE s.requestId = :requestId AND s.status = :from")
    int claimExecution(@Param("requestId") String requestId,
                       @Param("from") CustodySweepIntentEntity.SweepStatus from,
                       @Param("to") CustodySweepIntentEntity.SweepStatus to,
                       @Param("now") LocalDateTime now);

    /** 是否存在指定状态的意图（自动归集用于阻断 EXECUTING/UNVERIFIED）。 */
    boolean existsByStatusIn(Collection<CustodySweepIntentEntity.SweepStatus> statuses);

    /** 按状态取最早的一批意图（历史 COMPLETED 缺 fee 巡检）。 */
    List<CustodySweepIntentEntity> findTop100ByStatusOrderByUpdatedAtAsc(
            CustodySweepIntentEntity.SweepStatus status);

    /** 需要人工核对的归集（EXECUTING/UNVERIFIED），最旧优先。 */
    @Query("SELECT s FROM CustodySweepIntentEntity s WHERE s.status IN :statuses "
            + "ORDER BY s.updatedAt ASC, s.requestId ASC")
    List<CustodySweepIntentEntity> findAnomalies(
            @Param("statuses") Collection<CustodySweepIntentEntity.SweepStatus> statuses,
            Pageable pageable);
}
