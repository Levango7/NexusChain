package org.nexus.gateway.execution;

/**
 * 执行台账状态（见 {@link ExecutionAttempt} 与 V112 迁移）。
 *
 * <ul>
 *   <li>{@link #PENDING}：阶段1 已落库，尚未拿到交易哈希；</li>
 *   <li>{@link #SUBMITTED}：阶段2 已返回交易哈希但尚无终态，由 {@link ExecutionReconciler} 收敛；</li>
 *   <li>{@link #CONFIRMED}：链上已确认（终态）；</li>
 *   <li>{@link #AWAITING_APPROVAL}：大额签名待人工审批（非终态，未广播）；</li>
 *   <li>{@link #FAILED}：<b>契约确立的确定未动账</b>（终态，可安全重试）；</li>
 *   <li>{@link #EXECUTION_UNKNOWN}：查询异常/超时/超过最大查询次数仍无法确认
 *       （<b>非终态</b>；资金可能已动，禁自动重放，交人工核对）。</li>
 * </ul>
 */
public enum ExecutionAttemptStatus {

    PENDING,
    SUBMITTED,
    AWAITING_APPROVAL,
    CONFIRMED,
    FAILED,
    EXECUTION_UNKNOWN;

    /** 是否为终态（终态不再被收敛器扫描）。 */
    public boolean isTerminal() {
        return this == CONFIRMED || this == FAILED;
    }
}