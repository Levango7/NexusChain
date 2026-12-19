package org.nexus.walletsvc.seata;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.spring.annotation.GlobalTransactional;
import org.nexus.walletsvc.audit.WalletAuditEvent;
import org.nexus.walletsvc.audit.WalletAuditEventRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 真实 Seata 回滚测试的事务 Bean（测试源，顶层 {@code @Service}）。
 *
 * <p><b>必须顶层 public + {@code @Service}</b>：Seata 的全局事务扫描器不会给
 * 测试 {@code @Bean} 手工注册的内部类织入 {@code @GlobalTransactional}。
 * 那种写法下 {@code RootContext.getXID()} 为 null；若再用
 * {@code assertThrows(IllegalStateException)} 包住调用，缺少 XID 的断言异常会被
 * 一并吞掉，测试就会「假绿」——2026-12-05 实测踩过。</p>
 */
@Service
public class SeataLiveTxService {

    private final WalletAuditEventRepository repository;

    public SeataLiveTxService(WalletAuditEventRepository repository) {
        this.repository = repository;
    }

    @GlobalTransactional(name = "seata-live-fault", rollbackFor = Exception.class)
    public void writeThenFail(String requestId) {
        requireXid();
        repository.save(event(requestId));
        throw new IllegalStateException("injected fault after local write");
    }

    @GlobalTransactional(name = "seata-live-commit", rollbackFor = Exception.class)
    public void writeAndCommit(String requestId) {
        requireXid();
        repository.save(event(requestId));
    }

    private static void requireXid() {
        if (RootContext.getXID() == null) {
            // AssertionError 不会被测试的 assertThrows(IllegalStateException) 吞掉
            throw new AssertionError("no Seata XID bound to thread");
        }
    }

    private static WalletAuditEvent event(String requestId) {
        WalletAuditEvent event = new WalletAuditEvent();
        event.setEventTime(LocalDateTime.now());
        event.setAction("SEATA_SANDBOX");
        event.setRequestId(requestId);
        event.setDetail("sandbox fault injection");
        return event;
    }
}