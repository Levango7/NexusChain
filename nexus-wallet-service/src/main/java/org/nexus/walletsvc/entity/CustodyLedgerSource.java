package org.nexus.walletsvc.entity;

/** 托管账本分录来源（用于审计与对账分诊）。 */
public enum CustodyLedgerSource {
    OPS_BOOTSTRAP,
    MIGRATION_V10,
    WITHDRAWAL,
    CUSTODY_SWEEP,
    CUSTODY_REBALANCE,
    CHAIN_RECON,
    MANUAL_APPROVED,
    /** 双人审批的 ADJUSTMENT 提案（Phase 2）。 */
    ADJUSTMENT_PROPOSAL
}