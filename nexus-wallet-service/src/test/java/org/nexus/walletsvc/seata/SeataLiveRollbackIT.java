package org.nexus.walletsvc.seata;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.walletsvc.audit.WalletAuditEvent;
import org.nexus.walletsvc.audit.WalletAuditEventRepository;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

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
 *
 * <p><b>假绿防线</b>：事务 Bean 必须是顶层 {@code @Service}（见
 * {@link SeataLiveTxService}）；本测试在调用前断言它确实是 AOP 代理，且缺少 XID 时
 * 抛的是 {@link AssertionError}，不会被 {@code assertThrows(IllegalStateException)}
 * 吞掉。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3307/nexus_wallet?useUnicode=true&characterEncoding=utf-8&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
        "spring.datasource.username=nexus_wallet",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "seata.enabled=true",
        "seata.tx-service-group=nexus-tx-group",
        "seata.service.vgroup-mapping.nexus-tx-group=default",
        "seata.service.grouplist.default=127.0.0.1:8091"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SEATA_LIVE_IT", matches = "true")
class SeataLiveRollbackIT {

    /** 沙箱口令只从环境变量读取，源码/测试不写凭据字面量。 */
    @org.springframework.test.context.DynamicPropertySource
    static void mysqlSandboxPassword(
            org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("MYSQL_SANDBOX_PASSWORD", ""));
    }

    @Autowired
    private SeataLiveTxService txService;

    @Autowired
    private WalletAuditEventRepository auditRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    @BeforeEach
    void cleanup() {
        // 没被代理 ⇒ Seata 不会织入 @GlobalTransactional，后续“回滚通过”必是假绿
        assertTrue(AopUtils.isAopProxy(txService),
                "SeataLiveTxService 未被 AOP 代理：全局事务不会生效");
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
}