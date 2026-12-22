package org.nexus.signing.mpc.idempotency;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 内存版 requestId 去重存储——仅供单元测试 / 无 Spring 容器的构造场景。
 *
 * <p><b>不注册为 Spring bean</b>：prod/dev 的权威实现是
 * {@link JpaTransferRequestDedupStore}（prod 3 副本 + 滚动发布，进程内 Map
 * 会让副本 A 已受理的 requestId 在副本 B 上重复放行）。与
 * {@code InMemoryAddressWhitelistStore} 同一约束。</p>
 */
public class InMemoryTransferRequestDedupStore implements TransferRequestDedupStore {

    private final ConcurrentMap<String, TransferRequestClaim> claims = new ConcurrentHashMap<>();

    @Override
    public Optional<TransferRequestClaim> claim(String requestId, String payloadHash, String sessionId) {
        TransferRequestClaim fresh = new TransferRequestClaim(
                Objects.requireNonNull(requestId, "requestId"),
                Objects.requireNonNull(payloadHash, "payloadHash"),
                Objects.requireNonNull(sessionId, "sessionId"));
        return Optional.ofNullable(claims.putIfAbsent(requestId, fresh));
    }
}
