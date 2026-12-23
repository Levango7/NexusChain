package org.nexus.signing.mpc.coldwallet;

import org.nexus.signing.mpc.MpcParticipant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 一笔冷钱包多签转账的持久化快照（不可变值对象）。
 *
 * <p><b>只持久化"发生了什么"，不持久化 CGGMP21 轮次消息</b>：轮次消息是
 * 协议中间态（含随机性），跨副本重放没有意义；真正需要跨副本/重启存续的是
 * 「谁、转多少、给谁、requestId、参与者、阈值、签名份额、链上哈希」。
 * 副本 B 拿这份快照即可重建出能继续签/聚合的 {@code MpcSigningSession}
 * （参与者 endpoint 在 {@link #participants()} 里，签名份额在
 * {@link #signatureHex()} 里）。</p>
 *
 * @param sessionId        转账会话 ID（UUID，本服务记账主键）
 * @param requestId        业务幂等键（HTTP 入口 trim、≤128）
 * @param payloadHash      SHA-256(walletId + "|" + 待签载荷)，同 requestId 异载荷判冲突
 * @param walletId         MPC 钱包 ID
 * @param fromAddress      付款地址
 * @param toAddress        收款地址（已过白名单）
 * @param amount           金额
 * @param asset            资产符号
 * @param status           当前状态
 * @param failureReason    失败/取消/过期原因（成功为 null）
 * @param chainTxHash      广播成功后的链上交易哈希
 * @param txDataHex        待签载荷（重建会话必需）
 * @param signThreshold    加密阈值 t（引擎侧 t-of-n）
 * @param participantCount 参与方数量 n
 * @param participants     参与方（含 endpoint，重建会话时作为 peerEndpoints）
 * @param signatureHex     签名份额（real CGGMP21 为 r||s 完整签名）或聚合后的最终签名
 * @param createdAt        受理时间（UTC）
 * @param expiresAt        会话过期时间（受理 + 5 分钟）
 * @param updatedAt        最后写入时间（作心跳，供启动对账判断"僵尸会话"）
 */
public record ColdWalletTransfer(
        String sessionId,
        String requestId,
        String payloadHash,
        String walletId,
        String fromAddress,
        String toAddress,
        BigDecimal amount,
        String asset,
        TransferStatus status,
        String failureReason,
        String chainTxHash,
        String txDataHex,
        int signThreshold,
        int participantCount,
        List<MpcParticipant> participants,
        String signatureHex,
        Instant createdAt,
        Instant expiresAt,
        Instant updatedAt) {

    public ColdWalletTransfer {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(payloadHash, "payloadHash");
        Objects.requireNonNull(walletId, "walletId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(txDataHex, "txDataHex");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        participants = participants == null ? List.of() : List.copyOf(participants);
    }

    /** @return 携带新状态/原因/哈希/份额的新快照（其余字段不变）。 */
    public ColdWalletTransfer withStatus(TransferStatus newStatus, String reason,
                                         String txHash, String signature,
                                         Instant newUpdatedAt) {
        return new ColdWalletTransfer(sessionId, requestId, payloadHash, walletId,
                fromAddress, toAddress, amount, asset, newStatus, reason, txHash,
                txDataHex, signThreshold, participantCount, participants, signature,
                createdAt, expiresAt, newUpdatedAt);
    }
}
