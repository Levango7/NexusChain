package org.nexus.signing.util;

import com.google.gson.JsonObject;

/**
 * 链节点 RPC 响应的业务状态码解析（core {@code APIResult} 契约）。
 *
 * <p>节点 RPC 文档（{@code nexus-rpc-doc} §二）的响应体是
 * {@code {"message":"","data":…,"statusCode":int}}，成功码 {@code 2000}
 * （{@code APIResult.SUCCESS}）。历史代码只认 {@code code}，缺键即按 0 处理，
 * 造成两类真实缺陷：</p>
 * <ul>
 *   <li>{@code /sendTransaction} 已受理却因「无 code 键」被判非 2000
 *       ⇒ 提现永远落「广播失败」，无法到达 EXECUTED；</li>
 *   <li>{@code /sendNonce} 的错误码被忽略 ⇒ 以错误 nonce 播种共享分配器。</li>
 * </ul>
 *
 * <p>现统一从 {@code statusCode} / {@code code} / {@code Code} 三处取值
 * （不同序列化器对 {@code APIResult} 字段的键名差异），缺键返回 {@code null}，
 * 由调用方按 fail-closed 语义处理。</p>
 */
public final class NodeRpcStatus {

    /** 节点 RPC 成功码（{@code APIResult.SUCCESS}）。 */
    public static final int SUCCESS = 2000;

    private static final String[] KEYS = {"statusCode", "code", "Code"};

    private NodeRpcStatus() {
    }

    /**
     * 读取响应中的业务状态码。
     *
     * @param resp 节点 RPC 响应（可为 null）
     * @return 状态码；响应为 null 或不含任何已知状态键时返回 null
     */
    public static Integer statusOf(JsonObject resp) {
        if (resp == null) {
            return null;
        }
        for (String key : KEYS) {
            if (resp.has(key) && resp.get(key).isJsonPrimitive()
                    && resp.getAsJsonPrimitive(key).isNumber()) {
                return resp.get(key).getAsInt();
            }
        }
        return null;
    }

    /**
     * 响应是否表示成功（状态码 == {@link #SUCCESS}）。
     *
     * @param resp 节点 RPC 响应（可为 null）
     * @return true 表示节点明确受理
     */
    public static boolean isSuccess(JsonObject resp) {
        Integer status = statusOf(resp);
        return status != null && status == SUCCESS;
    }
}
