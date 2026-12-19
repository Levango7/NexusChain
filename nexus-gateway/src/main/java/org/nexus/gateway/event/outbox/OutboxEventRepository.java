package org.nexus.gateway.event.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/** {@link OutboxEvent} 仓储。 */
@Repository
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * 取一批到期的待重发记录，按 id 升序（与设计 §2.3 的加锁顺序一致）。
     *
     * @param status 目标状态（PENDING）
     * @param now    当前时间（含等于，避免退避边界上的记录永远等不到）
     * @return 最多 100 条
     */
    List<OutboxEvent> findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            OutboxEventStatus status, LocalDateTime now);

    /**
     * 幂等入队：同一 {@code (aggregate_id, event_version, event_type)} 已存在时静默丢弃。
     *
     * <p>使用 native {@code INSERT IGNORE} 而非 JPA persist + 捕获唯一键异常：
     * 后者会把当前 {@code REQUIRES_NEW} 事务标记为 rollback-only，补偿写入反而变成
     * 一次必然回滚的"成功返回"。MySQL8 与 H2(MODE=MySQL) 均支持该语法。</p>
     *
     * @return 实际插入的行数（1 表示新入队，0 表示重复被忽略）
     */
    /** 保留期清理候选（单次上限 5000，按 id 升序）。 */
    List<OutboxEvent> findTop5000ByStatusAndSentAtBeforeOrderByIdAsc(
            OutboxEventStatus status, LocalDateTime cutoff);

    /** 按 id 批量删除（派生 delete，单条 {@code DELETE ... IN}，返回删除行数）。 */
    long deleteByIdIn(Collection<Long> ids);

    /**
     * 删除指定状态且 {@code sent_at} 早于 cutoff 的记录，单次最多 5000 条（I-RETENTION@1）。
     *
     * <p>先取有上限的候选 id 再单条 IN 删除，不依赖数据库 {@code DELETE ... LIMIT}
     * 方言（MySQL 与 H2 行为一致）。剩余记录由后续调度继续清理，不会一次删光。</p>
     */
    default long deleteByStatusAndSentAtBefore(OutboxEventStatus status, LocalDateTime cutoff) {
        List<Long> ids = findTop5000ByStatusAndSentAtBeforeOrderByIdAsc(status, cutoff).stream()
                .map(OutboxEvent::getId)
                .toList();
        return ids.isEmpty() ? 0L : deleteByIdIn(ids);
    }

    @Modifying
    @Query(value = "INSERT IGNORE INTO outbox_events "
            + "(aggregate_id, aggregate_type, event_type, event_version, payload, status, attempts, "
            + "next_attempt_at, last_error, created_at, sent_at, version) "
            + "VALUES (:aggregateId, :aggregateType, :eventType, :eventVersion, :payload, :status, "
            + ":attempts, :nextAttemptAt, :lastError, :createdAt, :sentAt, :version)",
            nativeQuery = true)
    int insertIgnore(@Param("aggregateId") String aggregateId,
                     @Param("aggregateType") String aggregateType,
                     @Param("eventType") String eventType,
                     @Param("eventVersion") long eventVersion,
                     @Param("payload") String payload,
                     @Param("status") String status,
                     @Param("attempts") int attempts,
                     @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                     @Param("lastError") String lastError,
                     @Param("createdAt") LocalDateTime createdAt,
                     @Param("sentAt") LocalDateTime sentAt,
                     @Param("version") long version);
}