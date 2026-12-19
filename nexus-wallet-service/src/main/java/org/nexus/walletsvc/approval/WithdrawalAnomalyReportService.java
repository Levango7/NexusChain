package org.nexus.walletsvc.approval;

import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 提现异常只读报告（2026-12-06）。
 *
 * <p>给运维一个<b>不写库</b>的对账索引：一次返回三类需要人工核对/推进的提现：</p>
 * <ul>
 *   <li>{@code executedUnverified}：已执行但结果不明（可能已出账），需按链上/signing 核对；</li>
 *   <li>{@code staleExecuting}：长时间停在 EXECUTING（恢复任务默认关闭时的崩溃残留）；</li>
 *   <li>{@code missingDebit}：EXECUTED/EXECUTED_UNVERIFIED 但没有 HOT 扣账意图。</li>
 * </ul>
 *
 * <p><b>字段</b>：每项含 requestId/status/amount/currency/toAddress/signingApprovalId/
 * signingExecutionAttemptedAt/chainTxHash/updatedAt/executedAt。marker 是 stale EXECUTING
 * 能否安全重试的关键判据；chainTxHash 用于 UNVERIFIED 的链上核对。</p>
 *
 * <p><b>语义边界</b>：三类列表<b>非互斥</b>（同一个 UNVERIFIED 会同时出现在
 * executedUnverified 与 missingDebit），数量不可相加。{@link #report(int)} 在一个只读
 * 事务内执行三次查询：MySQL 默认 REPEATABLE READ 下三者共享同一快照；若连接池/DB 为
 * READ COMMITTED（或 H2 默认），则不保证同一时点，行可能在中途从一个桶移到另一个桶。
 * {@code staleMinutes} 是<b>报告参数</b>，独立于恢复任务的有效阈值（后者强制
 * {@code max(60s, 3×阶段2 超时)}），传 1 分钟可能把正常在途执行标成 stale。
 * 时间字段是<b>服务器本地时间</b>（无时区偏移）。</p>
 *
 * <p>每类最多 {@value #MAX_ITEMS} 条；最旧优先（避免最老、最可能被遗忘的记录被截掉），
 * 并用 {@code *Truncated} 标志告知调用方还有更多。只读：不扣账、不改状态、不建提案。</p>
 */
@Service
public class WithdrawalAnomalyReportService {

    public static final int MAX_ITEMS = 100;
    /** 控制器 {@code defaultValue} 必须引用编译期字符串常量；真正夹紧仍由 {@link #report(int)} 做。 */
    public static final String DEFAULT_STALE_MINUTES_PARAM = "10";
    public static final int MAX_STALE_MINUTES = 1440;

    private final WithdrawalRequestRepository withdrawalRequestRepository;

    public WithdrawalAnomalyReportService(WithdrawalRequestRepository withdrawalRequestRepository) {
        this.withdrawalRequestRepository = withdrawalRequestRepository;
    }

    /**
     * @param staleMinutes EXECUTING 超过多少分钟视为残留；夹在 [1, 1440]
     */
    @Transactional(readOnly = true, timeout = 5)
    public Report report(int staleMinutes) {
        int minutes = Math.min(MAX_STALE_MINUTES, Math.max(1, staleMinutes));
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(minutes);
        int fetch = MAX_ITEMS + 1;

        List<WithdrawalRequestEntity> unverifiedRows = withdrawalRequestRepository
                .findByStatusOrderByCreatedAtAscIdAsc(
                        WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                        PageRequest.of(0, fetch));
        List<WithdrawalRequestEntity> staleRows = withdrawalRequestRepository
                .findStaleByStatus(WithdrawalRequest.WithdrawalStatus.EXECUTING, cutoff,
                        PageRequest.of(0, fetch));
        List<WithdrawalRequestEntity> missingRows = withdrawalRequestRepository
                .findExecutedWithoutDebit(
                        List.of(WithdrawalRequest.WithdrawalStatus.EXECUTED,
                                WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED),
                        PageRequest.of(0, fetch));

        return new Report(minutes, cutoff, MAX_ITEMS,
                unverifiedRows.size() > MAX_ITEMS, items(unverifiedRows),
                staleRows.size() > MAX_ITEMS, items(staleRows),
                missingRows.size() > MAX_ITEMS, items(missingRows));
    }

    private static List<Item> items(List<WithdrawalRequestEntity> rows) {
        return rows.stream().limit(MAX_ITEMS).map(Item::from).toList();
    }

    /** 提现异常项（只读投影，不含审批人列表）。 */
    public record Item(String requestId,
                       String status,
                       BigDecimal amount,
                       String currency,
                       String toAddress,
                       String signingApprovalId,
                       LocalDateTime signingExecutionAttemptedAt,
                       String chainTxHash,
                       LocalDateTime updatedAt,
                       LocalDateTime executedAt) {

        static Item from(WithdrawalRequestEntity entity) {
            return new Item(
                    entity.getRequestId(),
                    entity.getStatus() == null ? null : entity.getStatus().name(),
                    entity.getAmount(),
                    entity.getCurrency(),
                    entity.getToAddress(),
                    entity.getSigningApprovalId(),
                    entity.getSigningExecutionAttemptedAt(),
                    entity.getChainTxHash(),
                    entity.getUpdatedAt(),
                    entity.getExecutedAt());
        }
    }

    /**
     * 一次报告；{@code limit} 表示每类列表的上限，{@code *Truncated} 表示该类还有更多。
     */
    public record Report(int staleMinutes,
                         LocalDateTime cutoff,
                         int limit,
                         boolean executedUnverifiedTruncated,
                         List<Item> executedUnverified,
                         boolean staleExecutingTruncated,
                         List<Item> staleExecuting,
                         boolean missingDebitTruncated,
                         List<Item> missingDebit) {
    }
}
