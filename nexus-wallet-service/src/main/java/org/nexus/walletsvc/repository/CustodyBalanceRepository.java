package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * 托管余额 Repository，对应 {@code custody_balances} 表。
 *
 * <p>主键为 {@code tier}（String，HOT / WARM / COLD），设计文档 §4.2.2。</p>
 */
@Repository
public interface CustodyBalanceRepository extends JpaRepository<CustodyBalanceEntity, String> {

    /**
     * 按托管层级查询余额记录。
     *
     * @param tier 托管层级（HOT / WARM / COLD）
     * @return 余额 Entity，未找到时返回 {@link Optional#empty()}
     */
    Optional<CustodyBalanceEntity> findByTier(String tier);

    /**
     * 按层级查询并加行锁（SELECT ... FOR UPDATE）。
     *
     * <p>提现出款扣 HOT 时使用：先锁余额行再读写扣账意图，保证同一请求的
     * 扣账/重试串行化，不会把余额扣成负数或重复扣减。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from CustodyBalanceEntity b where b.tier = :tier")
    Optional<CustodyBalanceEntity> findByTierForUpdate(@Param("tier") String tier);
}