package org.nexus.gateway.client;

import java.util.Map;

/**
 * 链节点 RPC 响应的业务状态码解析（与 signing 侧 {@code NodeRpcStatus} 同口径）。
 *
 * <p>节点 RPC 文档（{@code nexus-rpc-doc} §二）的响应体是
 * {@code {"message":"","data":…,"statusCode":int}}，成功码 {@code 2000}
 * （core {@code APIResult.SUCCESS}）。历史调用方只认 {@code code}：缺键即落到
 * {@code false}／0，于是 {@code /sendTransaction} 已受理也被判「广播失败」——
 * 与 2026-12-17 signing 侧修的 {@code no_signing_key} 同一根因。</p>
 *
 * <p>本类同时接受 {@code statusCode} / {@code code} / {@code Code}
 * （不同序列化器对 {@code APIResult} 字段的键名差异），缺键返回 {@code null}，
 * 由调用方按 fail-closed 处理。</p>
 */
final class NodeRpcCodes {

    /** 节点 RPC 成功码（{@code APIResult.SUCCESS}）。 */
    static final int SUCCESS = 2000;

    private static final String[] KEYS = {"statusCode", "code", "Code"};

    private NodeRpcCodes() {
    }

    /**
     * 读取响应体中的业务状态码。
     *
     * @param body 节点 RPC 响应体（可为 null）
     * @return 状态码；响应体为 null 或不含任何已知状态键时返回 null
     */
    static Integer statusOf(Map<?, ?> body) {
        if (body == null) {
            return null;
        }
        for (String key : KEYS) {
            Object value = body.get(key);
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
        }
        return null;
    }

    /**
     * 响应是否表示节点已受理。
     *
     * @param body 节点 RPC 响应体（可为 null）
     * @return true 表示状态码明确为 {@link #SUCCESS}
     */
    static boolean isSuccess(Map<?, ?> body) {
        Integer status = statusOf(body);
        return status != null && status == SUCCESS;
    }
}
