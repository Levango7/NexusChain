package org.nexus.walletsvc.entity;

/** 托管账本分录状态。 */
public enum CustodyLedgerStatus {
    /** 已登记但未过账（不改变余额，第二期对账提案使用）。 */
    PENDING,
    /** 已过账（余额投影已更新）。 */
    POSTED,
    /** 已冲正（不得物理删除原分录）。 */
    REVERSED
}