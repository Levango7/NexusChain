package org.nexus.walletsvc.entity;

/** 托管账本分录类型。 */
public enum CustodyLedgerEntryType {
    /** 首次注资/迁移期初。只允许正数金额。 */
    GENESIS,
    /** 提现出款扣减 HOT。金额为负。 */
    WITHDRAWAL_DEBIT,
    /** 提现/归集的链上手续费（HOT 负）；entry_key 前缀区分 WITHDRAWAL_FEE / SWEEP_FEE。 */
    FEE,
    /** 热钱包 → 冷钱包归集（两腿：HOT 负、COLD 正）。 */
    SWEEP,
    /** 冷热调拨（两腿，方向由金额符号决定）。 */
    REBALANCE,
    /** 链上对账差异的人工批准调整。第二期使用。 */
    ADJUSTMENT
}