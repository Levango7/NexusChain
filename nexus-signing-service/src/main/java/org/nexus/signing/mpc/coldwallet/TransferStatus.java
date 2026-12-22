package org.nexus.signing.mpc.coldwallet;

/**
 * 冷钱包多签转账的对外状态（持久化口径）。
 *
 * <p>状态机（只前进，终态不可回退）：</p>
 * <pre>
 *   PENDING ──sign──▶ SIGNING ──broadcast 成功──▶ COMPLETED
 *      │                 │
 *      ├─超时 5m────────▶ EXPIRED
 *      ├─签/聚合/广播失败▶ FAILED
 *      └─SIGNER 取消────▶ CANCELLED
 * </pre>
 *
 * <p>为什么独立成文件：状态由 DB 行表达（{@code mpc_transfer_session.status}），
 * 不再是某个服务实例内存里的 {@code MpcSigningSession.SessionStatus} 的映射——
 * 跨副本/重启后仍可读，取消（CANCELLED）也只有持久化状态才能表达。</p>
 */
public enum TransferStatus {
    PENDING,
    SIGNING,
    COMPLETED,
    EXPIRED,
    FAILED,
    CANCELLED;

    /** 终态：不再推进（不可再签、不可再广播）。 */
    public boolean isTerminal() {
        return this == COMPLETED || this == EXPIRED || this == FAILED || this == CANCELLED;
    }
}
