package org.nexus.gateway.orchestration.connector;

/**
 * Connector 失败分类。
 *
 * <p><b>资金路径硬规则：分不清时一律归 {@link #UNKNOWN}（禁止自动 failover）。</b>
 * 只有明确未动账的 {@link #DECLINE} / {@link #CONFIG} 才允许切换渠道；
 * {@link #UNAVAILABLE} 与 {@link #UNKNOWN} 都可能已经提交到渠道，必须保留为
 * PROCESSING 供查询或人工核对。</p>
 *
 * <p><b>分类依据只能是结构化信号</b>（HTTP 状态码、异常类型、超时类型），
 * 不得依赖 {@code errorMessage} 文案匹配——PSP 改一句提示就能让匹配静默失效，
 * 那会变成另一种「看起来在工作」。</p>
 *
 * <p>熔断器只计 {@link #UNAVAILABLE}；{@link #DECLINE}、{@link #CONFIG}、
 * {@link #UNKNOWN} 以及 {@code null} 一律不计入失败率。</p>
 */
public enum FailureKind {
    /** 业务拒绝（余额不足、卡被拒等）：说明通道活着，绝不能计入熔断。 */
    DECLINE,
    /** 基础设施不可用（超时、连接失败、5xx/429）：唯一计入熔断的分类。 */
    UNAVAILABLE,
    /** 结果不可判定（请求可能已到达渠道）：禁止自动 failover/重试。 */
    UNKNOWN,
    /** 连接器配置缺失/鉴权失败：确定性问题，不计入熔断，避免配置修好后仍被锁在 open 态。 */
    CONFIG;

    /** 是否计入熔断失败。只有 {@link #UNAVAILABLE} 返回 true。 */
    public boolean isBreakerFailure() {
        return this == UNAVAILABLE;
    }

    /** 是否允许在未确认渠道结果时切换到下一个渠道。 */
    public boolean isSafeToFailover() {
        return this == DECLINE || this == CONFIG;
    }

    /** null 安全的判定：null 视为 {@link #DECLINE}，不计入熔断。 */
    public static boolean countsAsBreakerFailure(FailureKind kind) {
        return kind != null && kind.isBreakerFailure();
    }
}
