package org.nexus.walletsvc.seata;

import io.seata.core.context.RootContext;
import io.seata.spring.annotation.GlobalTransactional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.walletsvc.audit.WalletAuditEvent;
import org.nexus.walletsvc.audit.WalletAuditEventRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Seata TC 沙箱验证：全局事务故障注入。
 *
 * <p>与 {@code SeataIntegrationTest}（seata.enabled=false，本地降级）不同，本用例连接
 * 真实 Seata Server（默认 127.0.0.1:8091）+ MySQL（默认 127.0.0.1:3307/nexus_wallet），
 * 验证 {@code @GlobalTransactional} 分支注册与 undo_log 回滚。</p>
 *
 * <p>默认跳过（CI 无 Seata/MySQL）。沙箱运行：</p>
 * <pre>
 * SEATA_LIVE_IT=true ./gradlew :nexus-wallet-service:test \
 *   --tests '*SeataLiveRollbackIT' --no-daemon
 * </pre>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3307/nexus_wallet?useUnicode=true&characterEncoding=utf-8&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
        "spring.datasource.username=nexus_wallet",
        "spring.datasource.password=sandbox-pass",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "seata.enabled=true",
        "seata.tx-service-group=nexus-tx-group",
        "seata.service.vgroup-mapping.nexus-tx-group=default",
        "seata.service.grouplist.default=127.0.0.1:8091"
})
@ActiveProfiles("test")
@Import(SeataLiveRollbackIT.TxConfig.class)
@EnabledIfEnvironmentVariable(named = "SEATA_LIVE_IT", matches = "true")
class SeataLiveRollbackIT {

    @Autowired
    private FaultInjectionTxService txService;

    @Autowired
    private WalletAuditEventRepository auditRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    @BeforeEach
    void cleanup() {
        auditRepository.deleteAll();
    }

    @Test
    @DisplayName("真实 Seata：业务写入后抛异常 → 全局回滚，行不存在")
    void globalTransactionRollsBackOnInjectedFault() {
        String requestId = "SEATA-FAULT-" + UUID.randomUUID();

        assertThrows(IllegalStateException.class, () -> txService.writeThenFail(requestId));

        List<WalletAuditEvent> rows = auditRepository.findByRequestIdOrderByEventTimeDesc(requestId);
        assertTrue(rows.isEmpty(), "全局回滚后不应留下审计行（实际=" + rows.size() + "）");
    }

    @Test
    @DisplayName("真实 Seata：正常提交 → 行存在")
    void globalTransactionCommitsWithoutFault() {
        String requestId = "SEATA-COMMIT-" + UUID.randomUUID();

        txService.writeAndCommit(requestId);

        assertEquals(1, auditRepository.findByRequestIdOrderByEventTimeDesc(requestId).size());
    }

    @TestConfiguration
    static class TxConfig {
        @Bean
        FaultInjectionTxService faultInjectionTxService(WalletAuditEventRepository repository) {
            return new FaultInjectionTxService(repository);
        }
    }

    /** 被测事务 Bean：@GlobalTransactional 必须经 Spring 代理调用。 */
    static class FaultInjectionTxService {

        private final WalletAuditEventRepository repository;

        FaultInjectionTxService(WalletAuditEventRepository repository) {
            this.repository = repository;
        }

        @GlobalTransactional(name = "seata-live-fault", rollbackFor = Exception.class)
        public void writeThenFail(String requestId) {
            if (RootContext.getXID() == null) {
                throw new IllegalStateException("no global transaction XID bound");
            }
            repository.save(event(requestId));
            throw new IllegalStateException("injected fault after local write");
        }

        @GlobalTransactional(name = "seata-live-commit", rollbackFor = Exception.class)
        public void writeAndCommit(String requestId) {
            repository.save(event(requestId));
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
}
