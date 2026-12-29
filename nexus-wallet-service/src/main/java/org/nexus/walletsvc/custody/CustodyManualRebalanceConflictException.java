package org.nexus.walletsvc.custody;

/**
 * 人工 cold→hot 调拨的业务冲突（HTTP 409）：提案已拒绝/过期、未完成双签、
 * 自批/重复审批、限额命中、证据不合规等。
 *
 * <p>基础设施不一致（余额行缺失、分录部分存在）仍抛 {@link IllegalStateException}
 * 走 500，避免调用方把数据损坏当作可重试的业务状态。</p>
 */
public class CustodyManualRebalanceConflictException extends IllegalStateException {

    public CustodyManualRebalanceConflictException(String message) {
        super(message);
    }
}
