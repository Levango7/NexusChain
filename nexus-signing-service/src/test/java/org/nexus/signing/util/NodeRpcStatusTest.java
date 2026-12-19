package org.nexus.signing.util;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link NodeRpcStatus} 契约测试。
 *
 * <p>回归背景（2026-12-17 dev 闭环实证）：signing 此前只读 {@code code}，而节点 RPC
 * 文档与 core {@code APIResult} 的响应键是 {@code statusCode}——缺键按 0 处理，
 * 导致 {@code /sendTransaction} 已受理仍被判「广播失败」，提现永远到不了 EXECUTED。</p>
 */
class NodeRpcStatusTest {

    private static JsonObject with(String key, int value) {
        JsonObject json = new JsonObject();
        json.addProperty(key, value);
        json.addProperty("message", "SUCCESS");
        return json;
    }

    @Test
    @DisplayName("statusCode=2000（节点 RPC 文档契约）→ 成功")
    void statusCode_success() {
        JsonObject resp = with("statusCode", 2000);
        assertEquals(2000, NodeRpcStatus.statusOf(resp));
        assertTrue(NodeRpcStatus.isSuccess(resp));
    }

    @Test
    @DisplayName("code=2000（历史调用方契约）→ 成功")
    void code_success() {
        assertTrue(NodeRpcStatus.isSuccess(with("code", 2000)));
    }

    @Test
    @DisplayName("Code=2000（APIResult 字段名序列化差异）→ 成功")
    void capitalCode_success() {
        assertTrue(NodeRpcStatus.isSuccess(with("Code", 2000)));
    }

    @Test
    @DisplayName("非 2000 → 失败")
    void nonSuccessCode_fails() {
        assertFalse(NodeRpcStatus.isSuccess(with("statusCode", 5000)));
        assertFalse(NodeRpcStatus.isSuccess(with("code", 5000)));
    }

    @Test
    @DisplayName("响应为 null 或缺状态键 → 未知（fail-closed）")
    void missingStatus_isUnknown() {
        assertNull(NodeRpcStatus.statusOf(null));
        assertFalse(NodeRpcStatus.isSuccess(null));
        assertNull(NodeRpcStatus.statusOf(new JsonObject()));
        assertFalse(NodeRpcStatus.isSuccess(new JsonObject()));
    }
}
