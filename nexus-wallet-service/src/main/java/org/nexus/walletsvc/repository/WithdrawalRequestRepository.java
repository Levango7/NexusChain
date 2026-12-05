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
            + "WHERE d.requestId = r.requestId) ORDER BY r.executedAt ASC")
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
     * 而调用它的 {@code executeApprovedWithdrawal} 只有 Seata 的 {@code @GlobalTransactional}
     * （CI 集成测试不启 Seata ⇒ 无事务 ⇒ {@code TransactionRequiredException}）。
     * 放在仓储方法上而不是服务方法上是有意的：服务方法里紧接着要调 signing-service 广播，
     * 若把整个方法包进本地事务会让「数据库事务跨越网络调用」、长时间持锁；
     * 仓储级事务保证抢占**立即提交**（并发调用方马上能看到 EXECUTING）。</p>
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :to "
            + "WHERE r.requestId = :requestId AND r.status = :from")
    int compareAndSetStatus(@Param("requestId") String requestId,
                            @Param("from") WithdrawalRequest.WithdrawalStatus from,
                            @Param("to") WithdrawalRequest.WithdrawalStatus to);

    /**
     * 原子登记「已发起签名执行尝试」标记（防双花关键不变量）。
     *
     * <p>只在标记为空时写入，返回 1 表示本次调用取得广播权；0 表示别的线程/进程
     * 已经登记过尝试。使用 {@link Propagation#REQUIRES_NEW} 挂起调用方事务，
     * 在独立本地事务中立即提交：调用方本地事务回滚（含三阶段模板的阶段3 失败）
     * 不会撤销标记。注意：若当前线程已绑定 Seata 全局事务 XID，Seata AT 仍会把
     * 该本地事务登记为全局分支，全局回滚仍可能通过 undo_log 撤销它；因此生产
     * 调用点必须是阶段2 的异步线程（无 XID）。调用方必须在真正调用 signing 之前执行它。</p>
     */
    @org.springframework.transaction.annotation.Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.signingExecutionAttemptedAt = :now "
            + "WHERE r.requestId = :requestId AND r.signingExecutionAttemptedAt IS NULL")
    int claimSigningExecutionAttempt(@Param("requestId") String requestId,
                                     @Param("now") LocalDateTime now);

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
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE WithdrawalRequestEntity r SET r.status = :status, "
            + "r.chainTxHash = :chainTxHash, r.signingApprovalId = :signingApprovalId, "
            + "r.rejectionReason = :rejectionReason, r.executedAt = :executedAt, "
            + "r.updatedAt = :updatedAt, r.version = r.version + 1 "
            + "WHERE r.requestId = :requestId")
    int updateExecutionOutcome(@Param("requestId") String requestId,
                               @Param("status") WithdrawalRequest.WithdrawalStatus status,
                               @Param("chainTxHash") String chainTxHash,
                               @Param("signingApprovalId") String signingApprovalId,
                               @Param("rejectionReason") String rejectionReason,
                               @Param("executedAt") LocalDateTime executedAt,
                               @Param("updatedAt") LocalDateTime updatedAt);
}