package org.nexus.signing.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.signing.approval.ApproverRegistry;

import java.security.Principal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SigningApprovalApproverController} 单元测试。
 *
 * <p>覆盖 #129 修复后的运维写入路径：登记（去空白、非法字符拦截）、撤销幂等、
 * 清单映射、操作人取自 JWT principal。</p>
 */
@ExtendWith(MockitoExtension.class)
class SigningApprovalApproverControllerTest {

    private static final String APPROVER = "alice@nexus";

    @Mock
    private ApproverRegistry registry;

    private SigningApprovalApproverController controller;

    /** 模拟 JWT 认证后的 principal（getName = JWT subject）。 */
    private final Principal principal = () -> "ops-admin";

    @BeforeEach
    void setUp() {
        controller = new SigningApprovalApproverController(registry);
    }

    @Test
    @DisplayName("登记：标识去空白后交给 registry，操作人取 principal")
    void addTrimsInputAndPassesOperator() {
        when(registry.add(eq(APPROVER), eq("财务"), anyString()))
                .thenReturn(new ApproverRegistry.Entry(
                        APPROVER, "财务", "ops-admin", LocalDateTime.of(2026, 12, 18, 0, 0)));

        Map<String, Object> resp = controller.add(
                new SigningApprovalApproverController.ApproverAddRequest("  " + APPROVER + "  ", "财务"),
                principal);

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.get("data");
        assertEquals(APPROVER, data.get("approver"));
        assertEquals("ops-admin", data.get("createdBy"));
        verify(registry).add(APPROVER, "财务", "ops-admin");
    }

    @Test
    @DisplayName("登记：标识缺失/空白/超长 → IllegalArgumentException（400）")
    void addRejectsInvalidApprover() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(new SigningApprovalApproverController.ApproverAddRequest(null, null),
                        principal));
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(new SigningApprovalApproverController.ApproverAddRequest("   ", null),
                        principal));
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(new SigningApprovalApproverController.ApproverAddRequest(
                        "a".repeat(129), null), principal));
        verify(registry, never()).add(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("登记：含逗号/空白/路径分隔符 → 400（DELETE 的路径段必须能原样回填）")
    void addRejectsUnaddressableApprover() {
        for (String bad : List.of("alice,bob", "alice bob", "a/b", "a?b", "a#b")) {
            assertThrows(IllegalArgumentException.class,
                    () -> controller.add(
                            new SigningApprovalApproverController.ApproverAddRequest(bad, null),
                            principal),
                    "应拒绝: " + bad);
        }
        verify(registry, never()).add(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("登记：label 超长 → IllegalArgumentException（400）")
    void addRejectsTooLongLabel() {
        String tooLong = "x".repeat(129);
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(
                        new SigningApprovalApproverController.ApproverAddRequest(APPROVER, tooLong),
                        principal));
        verify(registry, never()).add(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("撤销：registry 返回 false 时仍 200（幂等），removed=false")
    void removeIsIdempotent() {
        when(registry.remove(APPROVER)).thenReturn(false);

        Map<String, Object> resp = controller.remove(APPROVER, principal);

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.get("data");
        assertFalse((Boolean) data.get("removed"));
    }

    @Test
    @DisplayName("撤销：标识非法 → IllegalArgumentException（400）")
    void removeRejectsInvalidApprover() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.remove("alice,bob", principal));
        verify(registry, never()).remove(anyString());
    }

    @Test
    @DisplayName("清单：逐行映射 approver/label/createdBy/createdAt")
    void listMapsEntries() {
        when(registry.list()).thenReturn(List.of(new ApproverRegistry.Entry(
                APPROVER, "财务", "ops-admin", LocalDateTime.of(2026, 12, 18, 1, 2, 3))));

        Map<String, Object> resp = controller.list();

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data = (List<Map<String, Object>>) resp.get("data");
        assertEquals(1, data.size());
        assertEquals(APPROVER, data.get(0).get("approver"));
        assertEquals("2026-12-18T01:02:03", data.get(0).get("createdAt"));
        assertTrue(data.get(0).containsKey("label"));
    }
}
