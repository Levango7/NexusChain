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
 * 真实 Seata 沙箱：<b>旧 payout 扣账事务形态</b>回归（2026-12-06 起不再镜像生产路径）。
 *
 * <p><b>重要</b>：{@code DefaultWithdrawalApprovalService.executeApprovedWithdrawal}
 * 已移除 {@code @GlobalTransactional}，改为本地三阶段状态机（链上广播不可回滚）。
 * 本探针仍按旧形态「外层全局事务 → 阶段3 REQUIRES_NEW → 扣账 REQUIRES_NEW」构造，
 * 只用于验证 Seata 分支织入/旧 debit 回滚语义，<b>不能</b>作为当前提现状态机、
 * ledger 闭合或生产 Seata 就绪的证据；它只写 {@code wallet_audit_events}，不触碰
 * {@code custody_ledger_entries}。</p>
 *
 * <p>默认跳过；沙箱运行：</p>
 * <pre>
 * SEATA_LIVE_IT=true ./gradlew :nexus-wallet-service:test \
 *   --tests '*SeataPayoutPatternProbeIT' --no-daemon
 * </pre>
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
class SeataPayoutPatternProbeIT {

    /** 沙箱口令只从环境变量读取，源码/测试不写凭据字面量。 */
    @org.springframework.test.context.DynamicPropertySource
    static void mysqlSandboxPassword(
            org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("MYSQL_SANDBOX_PASSWORD", ""));
    }

    @Autowired
    private SeataProbeService probeService;

    @Autowired
    private WalletAuditEventRepository auditRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    @BeforeEach
    void cleanup() {
        assertTrue(AopUtils.isAopProxy(probeService),
                "SeataProbeService 未被 AOP 代理：全局事务不会生效");
        auditRepository.deleteAll();
    }

    @Test
    @DisplayName("阶段3已提交 + 扣账异常被捕获：STATUS 行必须保留")
    void phase3CommitSurvivesCaughtDebitFailure() {
        String requestId = "SEATA-PROBE-FAIL-" + UUID.randomUUID();

        probeService.phase3ThenDebitFailure(requestId);

        List<WalletAuditEvent> statusRows =
                auditRepository.findByRequestIdOrderByEventTimeDesc(requestId);
        assertEquals(1, statusRows.size(),
                "扣账失败被捕获后，阶段3 STATUS 行不得被 Seata 全局回滚；实际行数=" + statusRows.size());
        assertEquals("STATUS", statusRows.get(0).getAction());
    }

    @Test
    @DisplayName("阶段3 + 扣账均成功：两行都提交")
    void phase3AndDebitBothCommit() {
        String requestId = "SEATA-PROBE-OK-" + UUID.randomUUID();

        probeService.phase3ThenDebitSuccess(requestId);

        List<WalletAuditEvent> rows =
                auditRepository.findByRequestIdOrderByEventTimeDesc(requestId);
        assertEquals(2, rows.size(), "STATUS 与 DEBIT 都应提交");
    }

    @Test
    @DisplayName("全局事务内未捕获异常：两行都回滚（基线对照）")
    void uncaughtFailureRollsBackBoth() {
        String requestId = "SEATA-PROBE-UNCAUGHT-" + UUID.randomUUID();

        assertThrows(IllegalStateException.class,
                () -> probeService.phase3ThenUncaughtFailure(requestId));
        assertTrue(auditRepository.findByRequestIdOrderByEventTimeDesc(requestId).isEmpty());
    }
}