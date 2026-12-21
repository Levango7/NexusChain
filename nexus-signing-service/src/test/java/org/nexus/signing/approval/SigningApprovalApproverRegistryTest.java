package org.nexus.signing.approval;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.signing.audit.AuditLogService;
import org.nexus.signing.mpc.MpcApprovalPolicy;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批人名单的第二个来源：DB 登记表（V7，{@link ApproverRegistry}）。
 *
 * <p>#129 的根因不是"判错"，而是"没入口"：prod 两套部署拓扑都没设
 * {@code NEX_APPROVAL_WHITELIST}，fail-closed 就变成"所有决策被拒、大额签名的人工审批
 * 实际不可用"。本类钉住修复后的判定口径：</p>
 * <ul>
 *   <li>生效清单 = 启动配置 ∪ DB 登记表（任一来源非空即算"已配置"）；</li>
 *   <li>两个来源都空 ⇒ 仍是 {@code approver_whitelist_not_configured}（fail-closed 不回退）；</li>
 *   <li>主体大小写敏感——{@code Alice@nexus} 与 {@code alice@nexus} 不是同一个人。</li>
 * </ul>
 */
class SigningApprovalApproverRegistryTest {

    private MpcApprovalPolicy mpcPolicy;
    private AuditLogService auditLog;
    private InMemoryApproverRegistry registry;

    @BeforeEach
    void setUp() {
        mpcPolicy = mock(MpcApprovalPolicy.class);
        when(mpcPolicy.getRequiredApprovers(any(), any())).thenReturn(1);
        auditLog = mock(AuditLogService.class);
        registry = new InMemoryApproverRegistry();
    }

    @AfterEach
    void clearAuthenticationContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("配置为空但 DB 登记了审批人 → 该审批人可批（#129 的核心诉求）")
    void registeredApproverCanDecideWithoutConfig() {
        SigningApprovalService service = service("", registry);
        registry.add("alice@nexus", "财务", "ops-admin");

        String rid = createPendingRequest(service);
        authenticateAs("alice@nexus");
        SigningApprovalRequest after = service.approve(rid, "10.0.0.1", null);

        assertEquals(SigningApprovalRequest.Status.APPROVED, after.getStatus(),
                "登记表有审批人时不能再按'白名单未配置'拒掉决策");
    }

    @Test
    @DisplayName("配置与 DB 都为空 → 仍 fail-closed（不得因为加了 DB 来源就放行）")
    void bothSourcesEmptyStillDenies() {
        SigningApprovalService service = service(null, registry);

        String rid = createPendingRequest(service);
        authenticateAs("alice@nexus");
        SigningApprovalRequest after = service.approve(rid, "10.0.0.1", null);

        assertEquals(SigningApprovalRequest.Status.PENDING, after.getStatus());
        assertEquals("approver_whitelist_not_configured", service.currentApproverDenialReason());
    }

    @Test
    @DisplayName("配置有 A、DB 有 B → A 与 B 都能批（并集，不是二选一）")
    void configuredAndRegisteredAreUnioned() {
        SigningApprovalService service = service("carol@nexus", registry);
        registry.add("alice@nexus", null, "ops-admin");

        String rid = createPendingRequest(service);
        authenticateAs("carol@nexus");
        assertEquals(SigningApprovalRequest.Status.APPROVED,
                service.approve(rid, "10.0.0.2", null).getStatus());

        String second = createPendingRequest(service);
        authenticateAs("alice@nexus");
        assertEquals(SigningApprovalRequest.Status.APPROVED,
                service.approve(second, "10.0.0.3", null).getStatus());
    }

    @Test
    @DisplayName("DB 只登记了 alice → bob 仍被拒，原因是 approver_not_in_whitelist")
    void unregisteredApproverDeniedWithDistinctReason() {
        SigningApprovalService service = service("", registry);
        registry.add("alice@nexus", null, "ops-admin");

        String rid = createPendingRequest(service);
        authenticateAs("bob@nexus");
        SigningApprovalRequest after = service.approve(rid, "10.0.0.4", null);

        assertEquals(SigningApprovalRequest.Status.PENDING, after.getStatus());
        assertEquals("approver_not_in_whitelist", service.currentApproverDenialReason());
    }

    @Test
    @DisplayName("标识大小写敏感：登记 Alice@nexus 不放行 alice@nexus")
    void approverMatchIsCaseSensitive() {
        SigningApprovalService service = service("", registry);
        registry.add("Alice@nexus", null, "ops-admin");

        String rid = createPendingRequest(service);
        authenticateAs("alice@nexus");
        SigningApprovalRequest after = service.approve(rid, "10.0.0.5", null);

        assertEquals(SigningApprovalRequest.Status.PENDING, after.getStatus(),
                "JWT subject 大小写承载身份区分，不能像 EVM 地址那样小写归一化");
        assertEquals("approver_not_in_whitelist", service.currentApproverDenialReason());
    }

    @Test
    @DisplayName("撤销登记后该审批人立刻不能批（读库不叠缓存）")
    void removedApproverDeniedImmediately() {
        // 配置里留一个审批人，保证"两个来源都空"不是本例的拒绝原因——
        // 要证明的是撤销本身立刻生效（approver_not_in_whitelist），不是名单被清空。
        SigningApprovalService service = service("carol@nexus", registry);
        registry.add("alice@nexus", null, "ops-admin");
        registry.remove("alice@nexus");

        String rid = createPendingRequest(service);
        authenticateAs("alice@nexus");
        SigningApprovalRequest after = service.approve(rid, "10.0.0.6", null);

        assertEquals(SigningApprovalRequest.Status.PENDING, after.getStatus());
        assertEquals("approver_not_in_whitelist", service.currentApproverDenialReason());
    }

    // ==================== 辅助 ====================

    private SigningApprovalService service(String whitelist, ApproverRegistry approverRegistry) {
        SigningApprovalService service = new SigningApprovalService(mpcPolicy, auditLog,
                new MapApprovalStore(new ConcurrentHashMap<>()), null);
        ReflectionTestUtils.setField(service, "approverWhitelist", whitelist);
        ReflectionTestUtils.setField(service, "approverRegistry", approverRegistry);
        return service;
    }

    private String createPendingRequest(SigningApprovalService service) {
        String rid = service.createApprovalRequest("pkA", "pkB",
                new BigDecimal("50000"), "USDT", "init", "10.0.0.0");
        assertNotNull(rid);
        return rid;
    }

    private static void authenticateAs(String principal) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, java.util.List.of()));
    }
}
