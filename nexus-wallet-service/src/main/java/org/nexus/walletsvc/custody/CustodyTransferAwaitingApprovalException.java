package org.nexus.walletsvc.custody;

/**
 * 托管出金「大额转人工审批、尚未广播」异常（2026-12-08，D Phase 1b 复审）。
 *
 * <p>语义：资金<b>确定还没有出账</b>，但 signing 侧审批链接仍然 OPEN，人工批准后
 * 仍会执行这笔链上转账。因此调用方<b>不能</b>把它当成终态 FAILED 并把账本冲正后
 * 继续用新 requestId 重试——那会在审批被批准后与链上动作叠加。</p>
 *
 * <p>继承 {@link IllegalStateException}：legacy 路径（depositToCold/rebalance）
 * 仍按运行时异常回滚余额，行为不变；{@code CustodySweepService} 单独 catch 本类型，
 * 保持两腿分录 POSTED 并落 UNVERIFIED，等待审批被拒绝/过期后人工处理。</p>
 */
public class CustodyTransferAwaitingApprovalException extends IllegalStateException {

    private final String requestKey;

    private final String approvalId;

    public CustodyTransferAwaitingApprovalException(String message, String requestKey,
                                                    String approvalId) {
        super(message);
        this.requestKey = requestKey;
        this.approvalId = approvalId;
    }

    public String getRequestKey() {
        return requestKey;
    }

    public String getApprovalId() {
        return approvalId;
    }
}
