package org.nexus.gateway.orchestration.connector;

public enum PaymentStatus {
    CREATED, PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REFUNDED,
    /**
     * 查询结果不明（2027-01-01 审计 P1 三态化）：查询调用异常、凭据缺失、
     * 本地缓存无记录、或 PSP 状态串无法识别。**不是失败**——调用方不得据此
     * 把支付落 FAILED（那是「没有得出结论」，不是「得出了失败的结论」）。
     */
    UNKNOWN
}