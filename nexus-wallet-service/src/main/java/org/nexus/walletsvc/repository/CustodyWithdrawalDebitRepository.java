package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 提现出款 HOT 扣账意图 Repository，对应 {@code custody_withdrawal_debits} 表。 */
@Repository
public interface CustodyWithdrawalDebitRepository
        extends JpaRepository<CustodyWithdrawalDebitEntity, String> {

    /** 取最早的一批待重试扣账（余额不足时由定时任务补做）。 */
    List<CustodyWithdrawalDebitEntity> findTop100ByStatusOrderByCreatedAtAsc(String status);

    /** 统计某状态的扣账意图；bootstrap 前必须为 0。 */
    long countByStatus(String status);

    /**
     * 加行锁读取扣账意图（SELECT ... FOR UPDATE）。
     *
     * <p>必须用当前读而不是普通 findById：在 MySQL REPEATABLE_READ 下，
     * 普通查询可能看不到并发事务刚提交的意图，导致重复插入/重复扣账。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from CustodyWithdrawalDebitEntity d where d.requestId = :requestId")
    Optional<CustodyWithdrawalDebitEntity> findByRequestIdForUpdate(@Param("requestId") String requestId);
}
