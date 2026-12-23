package org.nexus.walletsvc.repository;

import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 提现审批请求 Repository，对应 {@code withdrawal_requests} 表。
 *
 * <p>设计文档 §4.2.2 / §4.4.3：替代
 * {@code DefaultWithdrawalApprovalService.requests} 内存存储。</p>
 *
 * <p>状态查询使用 {@link WithdrawalRequest.WithdrawalStatus} 枚举参数，类型安全；
 * Spring Data JPA 自动将 {@code @Enumerated(STRING)} Entity 字段与枚举参数匹配。</p>
 */
@Repository
public interface WithdrawalRequestRepository extends JpaRepository<WithdrawalRequestEntity, Long> {

    /**
     * 按业务请求 ID 查询（{@code WD-<uuid>}）。
     */
    Optional<WithdrawalRequestEntity> findByRequestId(String requestId);

    /**
     * 找出已执行但没有 HOT 扣账意图的提现（对账扫描，只读）。
     *
     * <p>用于发现「状态已 EXECUTED/EXECUTED_UNVERIFIED 但 debit 行缺失」的漏扣：
     * 升级前历史提现、状态提交后进程崩溃、扣账事务整体失败等。默认只告警，
     * 不自动扣减历史提现（历史余额需人工对账）。</p>
     */
    @Query("SELECT r FROM WithdrawalRequestEntity r WHERE r.status IN :statuses "
            + "AND NOT EXISTS (SELECT d.requestId FROM CustodyWithdrawalDebitEntity d "
            + "WHERE d.requestId = r.requestId) ORDER BY r.executedAt ASC, r.id ASC")
    List<WithdrawalRequestEntity> findExecutedWithoutDebit(
            @Param("statuses") Collection<WithdrawalRequest.WithdrawalStatus> statuses,
            Pageable pageable);

    /**
     * 按状态查询所有请求，命中索引 {@code idx_status (status)}。
     */
    List<WithdrawalRequestEntity> findByStatus(WithdrawalRequest.WithdrawalStatus status);

    /**
     * 按状态查询并按创建时间倒序排列（最新优先）。
     *
     * <p>适用于管理后台待审批列表展示。</p>
     */
    List<WithdrawalRequestEntity> findByStatusOrderByCreatedAtDesc(WithdrawalRequest.WithdrawalStatus status);

    /**
     * Actionable queue for the console: pending approvals, approved-but-not-executed
     * and in-flight requests (the latter visible but not re-executable).
     */
    List<WithdrawalRequestEntity> findByStatusInOrderByCreatedAtDesc(
            Collection<WithdrawalRequest.WithdrawalStatus> statuses);

    /**
     * 按状态、创建时间正序分页查询（DB 侧下推 LIMIT/OFFSET）。
     *
     * <p>异常只读报告专用：最旧优先，避免 UNVERIFIED 积压时最老、最可能被遗忘的
     * 记录从报告里消失；调用方取 {@code limit+1} 条判断是否截断。</p>
     */
    List<WithdrawalRequestEntity> findByStatusOrderByCreatedAtAscIdAsc(
            WithdrawalRequest.WithdrawalStatus status, Pageable pageable);

    /**
     * 原子状态流转（2026-10-12 新增，修「并发重复广播」缺陷）。
     *
     * <p>只在当前状态等于 {@code from} 时改为 {@code to}，返回受影响行数。
     * 条件 UPDATE 由数据库行级锁保证互斥：并发/重复调用只有一个能拿到 1 行，
     * 其余拿到 0 行 —— 调用方据此拒绝执行（而不是各自去调 signing 广播）。</p>
     *
     * <p>{@code clearAutomatically + flushAutomatically}：批量 UPDATE 绕过持久化上下文，
     * 清空后让后续 {@code save()} 走 merge，避免读到陈旧状态。</p>
     *
     * <p><b>为什么这里必须有 {@code @Transactional}</b>：{@code @Modifying} 批量操作要求活动事务，
     * 而调用它的 {@code executeApprovedWithdrawal} 本身不开本地事务（2026-12-06 起也不开
     * 全局事务）：服务方法里紧接着要调 signing-service 广播，若把整个方法包进本地事务会让
     * 「数据库事务跨越网络调用」、长时间持锁。仓储级事务保证抢占**立即提交**
     * （并发调用方马上能看到 EXECUTING）。</p>
     *
     * <p><b>同时刷新 {@code updated_at} / {@code version}</b>：EXECUTING 的抢占时刻是
     * stale 执行恢复扫描的唯一判据；JPQL 批量更新绕过 {@code @PreUpdate} 与
     * {@code @Version}，必须显式维护。若不刷新，一条刚被抢占的行会带着旧的审批时间，
     * 恢复任务可能把正在执行的提现误判为崩溃残留。</p>
     *
     * <p><b>时间戳必须来自与扫描同一时钟源</b>：本方法用调用方的 JVM 时间
     * （{@code :now}），而不是数据库 {@code CURRENT_TIMESTAMP}。恢复扫描用
     * {@code LocalDateTime.now()} 计算 cutoff；若这里用 DB 时钟，JVM 与 MySQL
     * 会话时区不一致时，刚抢占的行可能立刻被判定为「早于 now-10min」，
     * 触发大规模误恢复。其余更新路径（阶段3 / 恢复 / resume）本来就用 JVM 时间。</p>
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :to, "
            + "r.updatedAt = :now, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.status = :from")
    int compareAndSetStatus(@Param("requestId") String requestId,
                            @Param("from") WithdrawalRequest.WithdrawalStatus from,
                            @Param("to") WithdrawalRequest.WithdrawalStatus to,
                            @Param("now") LocalDateTime now);

    /**
     * 找出「状态仍是 EXECUTING、但已超过阈值没有更新」的提现（崩溃残留扫描）。
     *
     * <p>{@code compareAndSetStatus} 在抢占时刷新 {@code updated_at}，因此阈值内的
     * 行视为仍在推进中的执行（阶段2 硬超时 30s 远小于默认 10 分钟阈值）。超过阈值
     * 仍为 EXECUTING 视为崩溃/长停顿残留；即使旧执行线程迟到，阶段3 的定向写回
     * 也带 {@code status=EXECUTING} 守卫，恢复后的状态不会被覆盖。</p>
     */
    @Query("SELECT r FROM WithdrawalRequestEntity r WHERE r.status = :status "
            + "AND r.updatedAt < :cutoff ORDER BY r.updatedAt ASC, r.id ASC")
    List<WithdrawalRequestEntity> findStaleByStatus(
            @Param("status") WithdrawalRequest.WithdrawalStatus status,
            @Param("cutoff") LocalDateTime cutoff,
            Pageable pageable);

    /**
     * stale 恢复（安全分支 A）：没有签名执行 marker、也没有 signing 审批 ⇒
     * 本次抢占后尚未真正发起签名，退回 {@code APPROVED} 允许重新执行。
     *
     * <p>谓词同时锁定 {@code status=EXECUTING}、marker 为空、approvalId 为空
     * <b>且 {@code updated_at} 仍早于扫描 cutoff</b>：快照读取后若另一副本已改回
     * APPROVED、随后用户又重新抢占（updated_at 已刷新），本副本的 UPDATE 必须落空，
     * 不能把一条正在执行的新抢占再次改写。</p>
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :to, r.rejectionReason = NULL, "
            + "r.updatedAt = :now, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.status = :expectedStatus "
            + "AND r.updatedAt < :cutoff "
            + "AND r.signingExecutionAttemptedAt IS NULL "
            + "AND (r.signingApprovalId IS NULL OR TRIM(r.signingApprovalId) = '')")
    int recoverStaleExecutingWithoutAttempt(
            @Param("requestId") String requestId,
            @Param("to") WithdrawalRequest.WithdrawalStatus to,
            @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus,
            @Param("now") LocalDateTime now,
            @Param("cutoff") LocalDateTime cutoff);

    /**
     * stale 恢复（安全分支 B）：没有执行 marker、但已有 signing 审批 ⇒ 审批可能仍
     * OPEN，退回 {@code AWAITING_APPROVAL}；下次执行走 resume 腿，只查询/推进既有审批，
     * 不会新建第二个审批单。
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :to, r.rejectionReason = NULL, "
            + "r.updatedAt = :now, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.status = :expectedStatus "
            + "AND r.updatedAt < :cutoff "
            + "AND r.signingExecutionAttemptedAt IS NULL "
            + "AND r.signingApprovalId IS NOT NULL AND TRIM(r.signingApprovalId) <> ''")
    int recoverStaleExecutingToAwaiting(
            @Param("requestId") String requestId,
            @Param("to") WithdrawalRequest.WithdrawalStatus to,
            @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus,
            @Param("now") LocalDateTime now,
            @Param("cutoff") LocalDateTime cutoff);

    /**
     * stale 恢复（保守分支）：已有签名执行 marker ⇒ 上次可能已广播、只是结果/状态
     * 未落库。落非终态 {@code EXECUTED_UNVERIFIED}，<b>绝不</b>退回可重试状态，
     * 交人工按链上记录核对。
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :to, r.rejectionReason = :reason, "
            + "r.updatedAt = :now, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.status = :expectedStatus "
            + "AND r.updatedAt < :cutoff "
            + "AND r.signingExecutionAttemptedAt IS NOT NULL")
    int markStaleExecutingUnverified(
            @Param("requestId") String requestId,
            @Param("to") WithdrawalRequest.WithdrawalStatus to,
            @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus,
            @Param("reason") String reason,
            @Param("now") LocalDateTime now,
            @Param("cutoff") LocalDateTime cutoff);

    /**
     * 原子登记「已发起签名执行尝试」标记（防双花关键不变量）。
     *
     * <p>只在标记为空时写入，返回 1 表示本次调用取得广播权；0 表示别的线程/进程
     * 已经登记过尝试。使用 {@link Propagation#REQUIRES_NEW} 挂起调用方事务，
     * 在独立本地事务中立即提交：调用方本地事务回滚（含三阶段模板的阶段3 失败）
     * 不会撤销标记。注意：若当前线程已绑定 Seata 全局事务 XID，Seata AT 仍会把
     * 该本地事务登记为全局分支，全局回滚仍可能通过 undo_log 撤销它；因此生产
     * 调用点必须是阶段2 的异步线程（无 XID）。调用方必须在真正调用 signing 之前执行它。</p>
     *
     * <p><b>status=EXECUTING 谓词（2026-12-06）</b>：一个在 CAS 之后、claim 之前
     * 停顿超过恢复阈值的旧执行线程，可能面对已被恢复任务退回 APPROVED/AWAITING
     * 的行；此时它必须拿不到广播权。否则旧线程仍会广播，而阶段3 的 EXECUTING
     * 守卫会让它的结果无法落库，留下状态与链上动作不一致的残局。两个调用点都
     * 发生在入口 CAS 之后，状态必为 EXECUTING，正常路径不会受影响。</p>
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.signingExecutionAttemptedAt = :now "
            + "WHERE r.requestId = :requestId AND r.signingExecutionAttemptedAt IS NULL "
            + "AND r.status = :expectedStatus")
    int claimSigningExecutionAttempt(@Param("requestId") String requestId,
                                     @Param("now") LocalDateTime now,
                                     @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus);

    /**
     * 清除「已发起签名执行尝试」标记：仅当 signing 明确返回 5000（审批未通过，
     * 确定未动账）时调用。5001 是并发冲突，另一路可能正在广播，不属于确定未动账，
     * 必须保留标记（见 SDK {@code SigningResponses.STATUS_EXECUTION_CONFLICT} 契约）。
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.signingExecutionAttemptedAt = NULL "
            + "WHERE r.requestId = :requestId")
    int clearSigningExecutionAttempt(@Param("requestId") String requestId);

    /**
     * 首腿收到 2001（signing 仅创建了审批、尚未广播）时，<b>原子</b>持久化
     * {@code signingApprovalId} + {@code AWAITING_APPROVAL}，并清掉执行尝试 marker。
     *
     * <p>为什么不能让阶段3 再落 approvalId：2001 返回后到阶段3 提交之间有一个窗口，
     * 阶段3 失败/进程重启会留下「marker 已清、approvalId 未落库」的状态；重试会再次
     * {@code signTransfer} 并创建第二个审批，第一个审批则悬空。本方法在返回 2001 前
     * 用 REQUIRES_NEW 立即提交两者，重试就能走 resume 腿复用既有审批。</p>
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.signingApprovalId = :approvalId, "
            + "r.status = :status, r.rejectionReason = NULL, "
            + "r.signingExecutionAttemptedAt = NULL, r.updatedAt = :updatedAt, "
            + "r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.signingApprovalId IS NULL "
            + "AND r.status = :expectedStatus")
    int persistAwaitingApprovalAndClearAttempt(
            @Param("requestId") String requestId,
            @Param("approvalId") String approvalId,
            @Param("status") WithdrawalRequest.WithdrawalStatus status,
            @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus,
            @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * resume 预检拒绝时使用：请求<b>已有</b> {@code signingApprovalId}，把已 claim 的
     * {@code EXECUTING} 退回 {@code AWAITING_APPROVAL} 并清掉执行尝试 marker。
     *
     * <p>不能复用首腿方法：首腿的谓词是 {@code signingApprovalId IS NULL}，
     * 对已有审批的请求必然更新 0 行。这里按 {@code signingApprovalId} 与
     * {@code expectedStatus} 双重匹配，既不覆盖别的审批，也不覆盖已变化的状态。</p>
     *
     * <p>返回 0 表示状态/审批已被并发推进；调用方不得据此继续签名，状态按结果不明
     * 保守处理（{@code EXECUTED_UNVERIFIED}），扣账遵循 UNVERIFIED 口径。</p>
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :status, "
            + "r.rejectionReason = NULL, r.signingExecutionAttemptedAt = NULL, "
            + "r.updatedAt = :updatedAt, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.signingApprovalId = :approvalId "
            + "AND r.status = :expectedStatus")
    int persistAwaitingAfterResumePrecheck(
            @Param("requestId") String requestId,
            @Param("approvalId") String approvalId,
            @Param("status") WithdrawalRequest.WithdrawalStatus status,
            @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus,
            @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * 阶段3 定向写回执行结果，<b>不触碰</b> {@code signing_execution_attempted_at}。
     *
     * <p>替代整实体 {@code save()}：后者先读取当前行再把整个快照写回，若阶段2 的
     * 异步线程在「读之后、写之前」提交了 attempted 标记，整实体写回会把它覆盖回 NULL，
     * 使防双花标记丢失。JPQL 批量 UPDATE 只写下列列，标记列由阶段2 独立维护。</p>
     *
     * <p>{@code version = version + 1} 与 {@code updated_at} 显式维护，避免批量更新
     * 绕过 JPA 的 {@link jakarta.persistence.Version} 与 {@code @PreUpdate}。</p>
     *
     * <p><b>状态守卫（2026-12-06）</b>：{@code AND r.status = :expectedStatus} 是必需
     * 的。stale 恢复任务是第二个能改写 EXECUTING 行的写入者；若恢复已把该行判为
     * APPROVED/AWAITING，重试执行可能已经成功并落 EXECUTED，此时旧执行线程迟到的
     * 阶段3 不得再按 requestId 盲写覆盖终态（否则会把已广播的 EXECUTED 降级为
     * 可重提状态并丢 txHash）。命中 0 行由调用方抛错并告警，禁止覆盖。</p>
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :status, "
            + "r.chainTxHash = :chainTxHash, r.signingApprovalId = :signingApprovalId, "
            + "r.rejectionReason = :rejectionReason, r.executedAt = :executedAt, "
            + "r.updatedAt = :updatedAt, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId AND r.status = :expectedStatus")
    int updateExecutionOutcome(@Param("requestId") String requestId,
                               @Param("status") WithdrawalRequest.WithdrawalStatus status,
                               @Param("chainTxHash") String chainTxHash,
                               @Param("signingApprovalId") String signingApprovalId,
                               @Param("rejectionReason") String rejectionReason,
                               @Param("executedAt") LocalDateTime executedAt,
                               @Param("updatedAt") LocalDateTime updatedAt,
                               @Param("expectedStatus") WithdrawalRequest.WithdrawalStatus expectedStatus);
}
