package org.nexus.signing.mpc.coldwallet;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 冷钱包转账会话的持久化端口（prod 权威实现：{@link JpaColdWalletTransferStore}）。
 *
 * <p>为什么需要它：此前会话状态只活在 {@code ColdWalletMultiSigService} 的
 * {@code ConcurrentHashMap} 里。prod 是 3–10 副本 + 无会话粘滞，init 落在副本 A、
 * sign 打到副本 B 就是 409；pod 重启后会话整段消失，而链上可能已经出账——
 * 既不可审计，也会让 F4 的 requestId→sessionId 绑定指向一个不存在的会话。</p>
 *
 * <p>写语义 fail-closed：状态没写成 = 操作失败（抛异常），绝不"内存里成功、
 * DB 里没记录"。每个状态迁移都追加一行 {@code mpc_transfer_session_event}，
 * 供审计追溯（谁在什么时候把会话推到了哪个状态）。</p>
 */
public interface ColdWalletTransferStore {

    Optional<ColdWalletTransfer> find(String sessionId);

    Optional<ColdWalletTransfer> findByRequestId(String requestId);

    /**
     * 建行（PENDING）。requestId 唯一约束冲突时抛
     * {@link org.springframework.dao.DataIntegrityViolationException}。
     */
    void create(ColdWalletTransfer transfer, String actor);

    /** 状态迁移（EXPIRED / CANCELLED 等），不覆盖已有 txHash/signature。 */
    void markStatus(String sessionId, TransferStatus status, String reason, String actor);

    /**
     * 记录签名份额并把状态推进到 SIGNING（同时刷新 updated_at 心跳）。
     * 幂等：同值重复写只追加一条事件。
     */
    void recordSignature(String sessionId, String signatureHex, String actor);

    /** 广播成功：status=COMPLETED + chainTxHash + 最终签名。 */
    void markCompleted(String sessionId, String chainTxHash, String signatureHex, String actor);

    /** 失败：status=FAILED + 原因（保留已有 signatureHex 供取证）。 */
    void markFailed(String sessionId, String reason, String actor);

    /** 启动对账用：查询指定状态且 updated_at 早于给定时刻的会话。 */
    List<ColdWalletTransfer> findStale(Collection<TransferStatus> statuses, Instant updatedBefore);

    /** 测试/运维清理用。 */
    void delete(String sessionId);
}
