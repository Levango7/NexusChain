package org.nexus.gateway.execution;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** {@link ExecutionAttempt} 仓储。 */
@Repository
public interface ExecutionAttemptRepository extends JpaRepository<ExecutionAttempt, Long> {

    Optional<ExecutionAttempt> findByIdempotencyKey(String idempotencyKey);

    /**
     * 取一批到期的悬挂记录（SUBMITTED 且 {@code next_check_at <= now}），按最早到期优先。
     *
     * @param status 目标状态（SUBMITTED）
     * @param now    当前时间（含等于，避免退避边界上的记录永远等不到）
     * @return 最多 50 条
     */
    List<ExecutionAttempt> findTop50ByStatusAndNextCheckAtLessThanEqualOrderByNextCheckAtAsc(
            ExecutionAttemptStatus status, LocalDateTime now);

    /**
     * 幂等登记：同一 {@code idempotency_key} 已存在时静默丢弃。
     *
     * <p>使用 native {@code INSERT IGNORE} 而非 JPA persist + 捕获唯一键异常：
     * 后者会把当前事务标记为 rollback-only。MySQL8 与 H2(MODE=MySQL) 均支持该语法。</p>
     *
     * @return 实际插入的行数（1 表示新建，0 表示重复被忽略）
     */
    /** 保留期清理候选（单次上限 5000，按 id 升序）。 */
    List<ExecutionAttempt> findTop5000ByStatusInAndUpdatedAtBeforeOrderByIdAsc(
            Collection<ExecutionAttemptStatus> statuses, LocalDateTime cutoff);

    /** 按 id 批量删除（派生 delete，单条 {@code DELETE ... IN}，返回删除行数）。 */
    long deleteByIdIn(Collection<Long> ids);

    /**
     * 删除指定状态集合且 {@code updated_at} 早于 cutoff 的台账，单次最多 5000 条
     * （I-RETENTION@1）。
     *
     * <p>先取有上限的候选 id 再单条 IN 删除，不依赖数据库 {@code DELETE ... LIMIT}
     * 方言（MySQL 与 H2 行为一致）。剩余记录由后续调度继续清理。</p>
     */
    default long deleteByStatusInAndUpdatedAtBefore(
            Collection<ExecutionAttemptStatus> statuses, LocalDateTime cutoff) {
        List<Long> ids = findTop5000ByStatusInAndUpdatedAtBeforeOrderByIdAsc(statuses, cutoff).stream()
                .map(ExecutionAttempt::getId)
                .toList();
        return ids.isEmpty() ? 0L : deleteByIdIn(ids);
    }

    @Modifying
    @Query(value = "INSERT IGNORE INTO execution_attempts "
            + "(idempotency_key, operation_type, business_ref_id, status, tx_hash, attempts, "
            + "next_check_at, last_error, created_at, updated_at, version) "
            + "VALUES (:idempotencyKey, :operationType, :businessRefId, :status, NULL, 0, "
            + "NULL, NULL, :createdAt, :updatedAt, 0)",
            nativeQuery = true)
    int insertIgnore(@Param("idempotencyKey") String idempotencyKey,
                     @Param("operationType") String operationType,
                     @Param("businessRefId") String businessRefId,
                     @Param("status") String status,
                     @Param("createdAt") LocalDateTime createdAt,
                     @Param("updatedAt") LocalDateTime updatedAt);
}