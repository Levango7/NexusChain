package org.nexus.walletsvc.repository;

import jakarta.persistence.LockModeType;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Optional;

/** 托管账本分录 Repository。 */
@Repository
public interface CustodyLedgerEntryRepository extends JpaRepository<CustodyLedgerEntryEntity, Long> {

    Optional<CustodyLedgerEntryEntity> findByEntryKey(String entryKey);

    /** 同一链上交易哈希不得被两笔不同分录复用（防同一 tx 重复入账）。 */
    Optional<CustodyLedgerEntryEntity> findFirstByChainTxHash(String chainTxHash);

    /**
     * 当前读（SELECT ... FOR UPDATE）：同一幂等键的并发写入必须在余额行锁之后串行化。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from CustodyLedgerEntryEntity e where e.entryKey = :entryKey")
    Optional<CustodyLedgerEntryEntity> findByEntryKeyForUpdate(@Param("entryKey") String entryKey);

    /**
     * 某个 (tier, asset) 的已过账分录总和；用于投影闭合校验与测试。
     */
    @Query("select coalesce(sum(e.amount), 0) from CustodyLedgerEntryEntity e "
            + "where e.tier = :tier and e.asset = :asset and e.status = :status")
    BigDecimal sumAmountByTierAndAssetAndStatus(
            @Param("tier") String tier,
            @Param("asset") String asset,
            @Param("status") CustodyLedgerStatus status);

    long countByTierAndAssetAndStatus(
            String tier, String asset, CustodyLedgerStatus status);

    /** 当日已 POSTED 的 ADJUSTMENT 绝对金额合计（日累计限额）。 */
    @Query("select coalesce(sum(abs(e.amount)), 0) from CustodyLedgerEntryEntity e "
            + "where e.entryType = :type and e.asset = :asset and e.status = :status "
            + "and e.postedAt >= :since")
    BigDecimal sumAbsPostedByTypeAndAssetSince(
            @Param("type") org.nexus.walletsvc.entity.CustodyLedgerEntryType type,
            @Param("asset") String asset,
            @Param("status") CustodyLedgerStatus status,
            @Param("since") java.time.LocalDateTime since);

    /**
     * 某个 tier 当日已 POSTED 的指定类型分录绝对金额合计。
     *
     * <p>REBALANCE 每次会写 COLD/HOT 两腿，跨 tier 的 sum(abs) 会把同一笔金额
     * 计两次；日累计限额必须按单腿（COLD 腿）统计。</p>
     */
    @Query("select coalesce(sum(abs(e.amount)), 0) from CustodyLedgerEntryEntity e "
            + "where e.entryType = :type and e.asset = :asset and e.tier = :tier "
            + "and e.status = :status and e.postedAt >= :since")
    BigDecimal sumAbsPostedByTypeAndAssetAndTierAndStatusSince(
            @Param("type") org.nexus.walletsvc.entity.CustodyLedgerEntryType type,
            @Param("asset") String asset,
            @Param("tier") String tier,
            @Param("status") CustodyLedgerStatus status,
            @Param("since") java.time.LocalDateTime since);
}