package org.nexus.gateway.fundreport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * 人工打款执行器（PayoutExecutor 的默认实现，P0 修复 2026-10-11）。
 *
 * <p><b>形态</b>：不发起任何资金转移，只把"应付 + 待打款"登记成持久化台账任务，
 * 由运营线下用<b>持牌交付方对公账户</b>打款，回填流水号后核销。
 * 这是沙箱与私有化早期最稳的出款形态（不形成无牌资金归集）。</p>
 *
 * <p><b>幂等</b>：同一 {@code reference} 重复调用返回同一凭据号（不重复登记任务）；
 * 登记落库 {@code manual_payout_tasks}，进程重启后按 reference 仍可命中，
 * 运营通过管理端查询 PENDING 任务并核销回填银行/渠道流水号。</p>
 *
 * <p><b>为什么默认是它</b>：真正把"只扣账不出款"的缺口补成"可见、可核销、可追责"。
 * 替换为代付/渠道执行器只需提供新的 {@link PayoutExecutor} bean（按 {@link #name()} 选择）。</p>
 */
@Component
@ConditionalOnMissingBean(name = "payoutExecutor")
public class ManualPayoutExecutor implements PayoutExecutor {

    private static final Logger log = LoggerFactory.getLogger(ManualPayoutExecutor.class);

    private final ManualPayoutTaskRepository taskRepository;

    public ManualPayoutExecutor(ManualPayoutTaskRepository taskRepository) {
        this.taskRepository = taskRepository;
    }

    @Override
    public String name() {
        return "manual";
    }

    @Override
    public String pay(Long merchantId, MerchantPayoutAccount account,
                      BigDecimal amount, String reference) {
        if (reference == null || reference.isBlank()) {
            throw new PayoutException("出款 reference 不能为空");
        }
        Optional<ManualPayoutTask> existing = taskRepository.findByReference(reference);
        if (existing.isPresent()) {
            String ticket = existing.get().getTicket();
            log.info("[ManualPayout] 幂等命中，返回既有凭据号: reference={}, ticket={}", reference, ticket);
            return ticket;
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new PayoutException("出款金额非法: amount=" + amount);
        }
        if (account == null || !account.isActive()) {
            throw new PayoutException("出款账户缺失或未生效（fail-closed，不出款）");
        }
        if (account.getAccountType() == null
                || account.getAccountNo() == null || account.getAccountNo().isBlank()
                || account.getAccountName() == null || account.getAccountName().isBlank()) {
            throw new PayoutException("出款账户信息不完整（fail-closed，不出款）");
        }

        String ticket = "MANUAL_PAYOUT_" + reference;
        ManualPayoutTask task = new ManualPayoutTask();
        task.setReference(reference);
        task.setTicket(ticket);
        task.setMerchantId(merchantId);
        task.setAccountId(account.getId());
        task.setAccountType(account.getAccountType().name());
        task.setAccountNo(account.getAccountNo());
        task.setAccountName(account.getAccountName());
        task.setAmount(amount);
        task.setStatus(ManualPayoutTask.Status.PENDING);
        try {
            taskRepository.saveAndFlush(task);
        } catch (DataIntegrityViolationException e) {
            // 并发同 reference：唯一键兜底，返回已登记任务的凭据号。
            return taskRepository.findByReference(reference)
                    .map(ManualPayoutTask::getTicket)
                    .orElseThrow(() -> e);
        }
        log.info("[ManualPayout] 登记待打款任务: merchantId={}, accountType={}, amount={}, "
                        + "reference={}, ticket={} —— 请运营线下打款后回填流水号核销",
                merchantId, account.getAccountType(), amount, reference, ticket);
        return ticket;
    }
}
