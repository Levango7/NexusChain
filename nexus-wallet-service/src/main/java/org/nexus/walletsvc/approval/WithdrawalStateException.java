package org.nexus.walletsvc.approval;

/**
 * 提现单当前状态不允许执行目标操作（审批 / 拒绝 / 执行 / 人工核对）。
 *
 * <p>2026-12-17 收窄异常映射时引入：此前这些分支直接抛
 * {@link IllegalStateException}，全局处理器一度把**所有**
 * {@code IllegalStateException} 统一映射为 409。但该异常在 wallet 里也被大量用于
 * 基础设施/配置不一致（如托管余额行未初始化、签名审批未完成、策略配置非法），
 * 那些是服务端故障，必须继续走 500；若一律 409，会让监控与调用方误判为
 * 「资源状态冲突」并可能触发无意义的重试。</p>
 *
 * <p>本类继承 {@link IllegalStateException}，因此既有
 * {@code assertThrows(IllegalStateException.class)} 与事务回滚语义保持不变，
 * 仅让 Web 层能精确识别「状态冲突 → 409」。</p>
 */
public class WithdrawalStateException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public WithdrawalStateException(String message) {
        super(message);
    }
}
