package org.nexus.settlement.clearing;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 清算订单仓储（JPA，账务核心持久化）。
 *
 * <p>消费方：SettlementEventCollector（PENDING 落库/drain 取批）、
 * DefaultClearingEngine（settle 终态回填）。</p>
 */
@Repository
public interface ClearingOrderRepository extends JpaRepository<ClearingOrder, String> {

    Optional<ClearingOrder> findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc(
            String orchestrationPaymentId);

    /**
     * Legacy 回退查找：**只**在 {@code orchestration_payment_id IS NULL} 的历史行里按
     * hash 键查找。新行的 {@code payment_id} 列仍写 hash（兼容旧消费方），不加 IS NULL
     * 限制会串到新行（2027-01-01 reviewer/security 交叉命中）。
     */
    Optional<ClearingOrder> findFirstByPaymentIdAndOrchestrationPaymentIdIsNullOrderByCreatedAtDesc(
            Long paymentId);

    /**
     * 按状态查询订单（drainStaging 取 PENDING 批次）。
     *
     * @param status 订单状态
     * @return 该状态的订单列表
     */
    List<ClearingOrder> findByStatus(ClearingOrder.OrderStatus status);

    long countByStatus(ClearingOrder.OrderStatus status);

    /**
     * Legacy 幂等检查：只看 {@code orchestration_payment_id IS NULL} 的历史行。
     *
     * <p>旧 {@code PaymentOrder} 路径的事件只有 DB Long ID、没有字符串 ID；新编排行
     * 的 {@code payment_id} 列同样写 hash。若不限定 IS NULL，某个 PaymentOrder.id 恰等于
     * 某编排支付的 hashCode 时，该订单的清分单会被当作「重复」静默丢弃（商户已收款、
     * 永不结算）。原无限定的 {@code existsByPaymentId(Long)} 已移除，杜绝误用。</p>
     */
    boolean existsByPaymentIdAndOrchestrationPaymentIdIsNull(Long paymentId);

    /** Idempotency check keyed by the authoritative orchestration payment identity. */
    boolean existsByOrchestrationPaymentId(String orchestrationPaymentId);

    List<ClearingOrder> findByMerchantIdAndCreatedAtBetween(
            String merchantId, java.time.Instant from, java.time.Instant to);

    /**
     * 按状态限量取单（供审批执行推进器扫描 {@code AWAITING} 结算使用，避免一次性拉全表）。
     *
     * @param status 订单状态
     * @return 最多 100 条，按 orderId 稳定排序
     */
    List<ClearingOrder> findTop100ByStatusOrderByOrderIdAsc(ClearingOrder.OrderStatus status);

    /**
     * P1-1：按状态查询订单并加悲观写锁，确保 drainStaging 的查询和删除原子执行。
     * 使用 @Query + @Lock 避免 Spring Data 方法名解析问题。
     *
     * @param status 订单状态
     * @return 该状态的订单列表（带 PESSIMISTIC_WRITE 锁）
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM ClearingOrder o WHERE o.status = :status")
    List<ClearingOrder> findByStatusForUpdate(@Param("status") ClearingOrder.OrderStatus status);

    /** Stale PROCESSING candidates for safe recovery; caller checks the ledger first. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM ClearingOrder o WHERE o.status = :status AND o.claimedAt < :cutoff")
    List<ClearingOrder> findStaleProcessingForUpdate(@Param("status") ClearingOrder.OrderStatus status,
                                                     @Param("cutoff") java.time.Instant cutoff);

    /** Lock one existing clearing order for an explicit manual resolution. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM ClearingOrder o WHERE o.orderId = :orderId")
    java.util.Optional<ClearingOrder> findByIdForUpdate(@Param("orderId") String orderId);
}
