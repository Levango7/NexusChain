package org.nexus.signing.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.signing.mpc.whitelist.AddressWhitelistStore;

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
 * {@link MpcWhitelistController} 单元测试。
 *
 * <p>覆盖 prod 阻断项修复后的写入路径：登记（含去空白与格式校验）、撤销幂等、
 * 清单映射、操作人取自 JWT principal。</p>
 */
@ExtendWith(MockitoExtension.class)
class MpcWhitelistControllerTest {

    private static final String ADDR = "0x" + "ab".repeat(20);

    @Mock
    private AddressWhitelistStore store;

    private MpcWhitelistController controller;

    /** 模拟 JWT 认证后的 principal（getName = JWT subject）。 */
    private final Principal principal = () -> "ops-admin";

    @BeforeEach
    void setUp() {
        controller = new MpcWhitelistController(store);
    }

    @Test
    @DisplayName("登记：地址去空白后交给 store，操作人取 principal")
    void addNormalizesInputAndPassesOperator() {
        when(store.add(eq(ADDR), eq("treasury"), anyString()))
                .thenReturn(new AddressWhitelistStore.Entry(
                        ADDR, "treasury", "ops-admin", LocalDateTime.of(2026, 12, 18, 0, 0)));

        Map<String, Object> resp = controller.add(
                new MpcWhitelistController.WhitelistAddRequest("  " + ADDR + "  ", "treasury"),
                principal);

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.get("data");
        assertEquals(ADDR, data.get("address"));
        assertEquals("ops-admin", data.get("createdBy"));
        verify(store).add(ADDR, "treasury", "ops-admin");
    }

    @Test
    @DisplayName("登记：地址缺失/格式非法 → IllegalArgumentException（400）")
    void addRejectsInvalidAddress() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(new MpcWhitelistController.WhitelistAddRequest(null, null),
                        principal));
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(new MpcWhitelistController.WhitelistAddRequest("", null),
                        principal));
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(
                        new MpcWhitelistController.WhitelistAddRequest("0x1234", null), principal));
        verify(store, never()).add(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("登记：label 超长 → IllegalArgumentException（400）")
    void addRejectsTooLongLabel() {
        String tooLong = "x".repeat(129);
        assertThrows(IllegalArgumentException.class,
                () -> controller.add(
                        new MpcWhitelistController.WhitelistAddRequest(ADDR, tooLong), principal));
        verify(store, never()).add(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("撤销：store 返回 false 时仍 200（幂等），removed=false")
    void removeIsIdempotent() {
        when(store.remove(ADDR)).thenReturn(false);

        Map<String, Object> resp = controller.remove(ADDR, principal);

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.get("data");
        assertFalse((Boolean) data.get("removed"));
    }

    @Test
    @DisplayName("撤销：格式非法 → IllegalArgumentException（400）")
    void removeRejectsInvalidAddress() {
        assertThrows(IllegalArgumentException.class, () -> controller.remove("not-an-address", principal));
        verify(store, never()).remove(anyString());
    }

    @Test
    @DisplayName("清单：逐行映射 address/label/createdBy/createdAt")
    void listMapsEntries() {
        when(store.list()).thenReturn(List.of(new AddressWhitelistStore.Entry(
                ADDR, "treasury", "ops-admin", LocalDateTime.of(2026, 12, 18, 1, 2, 3))));

        Map<String, Object> resp = controller.list();

        assertEquals(2000, resp.get("statusCode"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data = (List<Map<String, Object>>) resp.get("data");
        assertEquals(1, data.size());
        assertEquals(ADDR, data.get(0).get("address"));
        assertEquals("2026-12-18T01:02:03", data.get(0).get("createdAt"));
        assertTrue(data.get(0).containsKey("label"));
    }
}
