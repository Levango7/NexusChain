package org.nexus.walletsvc.seata;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.spring.annotation.GlobalTransactional;
import org.nexus.walletsvc.audit.WalletAuditEvent;
import org.nexus.walletsvc.audit.WalletAuditEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * Seata 沙箱探针：复现 payout 扣账的「阶段3先提交、扣账后失败被捕获」事务形态。
 *
 * <p>顶层 public + {@code @Service} 是硬要求（Seata 扫描器不代理测试 {@code @Bean}
 * 内部类；否则 XID 为 null，回滚断言会假绿）。</p>
 */
@Service
public class SeataProbeService {

    private final WalletAuditEventRepository repository;
    private final TransactionTemplate requiresNew;

    public SeataProbeService(WalletAuditEventRepository repository,
                             PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @GlobalTransactional(name = "probe-phase3-debit-failure", rollbackFor = Exception.class)
    public void phase3ThenDebitFailure(String requestId) {
        requireXid();
        requiresNew.executeWithoutResult(s -> repository.save(row(requestId, "STATUS")));
        try {
            requiresNew.executeWithoutResult(s -> {
                repository.save(row(requestId, "DEBIT"));
                throw new IllegalStateException("simulated debit transaction failure");
            });
        } catch (RuntimeException ignored) {
            // 与 debitExecutedWithdrawal 的 catch 一致：调用方吞掉，继续返回
        }
    }

    @GlobalTransactional(name = "probe-phase3-debit-success", rollbackFor = Exception.class)
    public void phase3ThenDebitSuccess(String requestId) {
        requireXid();
        requiresNew.executeWithoutResult(s -> repository.save(row(requestId, "STATUS")));
        requiresNew.executeWithoutResult(s -> repository.save(row(requestId, "DEBIT")));
    }

    @GlobalTransactional(name = "probe-phase3-uncaught", rollbackFor = Exception.class)
    public void phase3ThenUncaughtFailure(String requestId) {
        requireXid();
        requiresNew.executeWithoutResult(s -> repository.save(row(requestId, "STATUS")));
        requiresNew.executeWithoutResult(s -> {
            repository.save(row(requestId, "DEBIT"));
            throw new IllegalStateException("simulated uncaught failure");
        });
    }

    private static void requireXid() {
        if (RootContext.getXID() == null) {
            throw new AssertionError("no Seata XID bound to thread");
        }
    }

    private static WalletAuditEvent row(String requestId, String action) {
        WalletAuditEvent event = new WalletAuditEvent();
        event.setEventTime(LocalDateTime.now());
        event.setAction(action);
        event.setRequestId(requestId);
        event.setDetail("seata payout pattern probe");
        return event;
    }
}