package org.nexus.signing.mpc.idempotency;

import java.util.Objects;
import java.util.Optional;

/**
 * 冷钱包转账 requestId 去重端口（MPC 复审 F4 修复）。
 *
 * <p>背景：{@code ColdWalletMultiSigService.initMultiSigTransfer} 此前不校验
 * requestId 唯一——同 requestId 重复受理会创建多个等价会话、对同一载荷重复
 * 签名（链上 nonce 语义在节点侧，挡不住服务层的重复受理）。</p>
 *
 * <ul>
 *   <li>Spring 运行时注入 {@link JpaTransferRequestDedupStore}（V8 表，
 *       跨副本/重启有效）；</li>
 *   <li>无 Spring 场景（单元测试 / 非托管构造）用
 *       {@link InMemoryTransferRequestDedupStore}，不改变既有测试构造方式。</li>
 * </ul>
 *
 * <p>调用方契约：requestId 由调用方归一化（HTTP 入口已 trim、限长 128）；
 * payloadHash 绑定「钱包 + 完整待签载荷」，同 requestId 异载荷必须由调用方
 * 拒绝（否则会话 A 的 ID 会被误当成会话 B 的受理结果返回）。</p>
 */
public interface TransferRequestDedupStore {

    /**
     * 认领一个 requestId（先到先得）。
     *
     * @return {@link Optional#empty()} = 本次认领成功（登记已写入）；
     *         非 empty = requestId 已被认领，返回既有登记，由调用方判定
     *         幂等回放还是载荷冲突
     */
    Optional<TransferRequestClaim> claim(String requestId, String payloadHash, String sessionId);

    /** 已认领的登记行（不可变视图）。 */
    record TransferRequestClaim(String requestId, String payloadHash, String sessionId) {
        public TransferRequestClaim {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(payloadHash, "payloadHash");
            Objects.requireNonNull(sessionId, "sessionId");
        }
    }
}
