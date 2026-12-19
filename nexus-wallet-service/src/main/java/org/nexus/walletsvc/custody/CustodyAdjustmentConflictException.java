package org.nexus.walletsvc.custody;

/**
 * ADJUSTMENT 工作流的业务冲突（409），不是服务故障。
 *
 * <p>继承 {@link IllegalStateException} 是为了保持既有服务层测试与调用方对
 * “状态不允许”的语义判断；Web 层用专属 handler 映射为 HTTP 409，避免把
 * “提案已拒绝/已过期/限额命中/并发改单”误报成 500。</p>
 */
public class CustodyAdjustmentConflictException extends IllegalStateException {

    public CustodyAdjustmentConflictException(String message) {
        super(message);
    }
}
