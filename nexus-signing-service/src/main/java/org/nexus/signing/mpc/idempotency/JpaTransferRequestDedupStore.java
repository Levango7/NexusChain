package org.nexus.signing.mpc.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;

/**
 * DB 版 requestId 去重存储（{@code mpc_transfer_request} 表，V8）——prod 权威实现。
 *
 * <p>跨副本并发双受理由主键冲突兜底：两个副本同时 claim 同一 requestId，
 * 后写者收到 {@link DataIntegrityViolationException}，回读赢家的登记行并返回
 * （幂等回放语义由此闭合）。</p>
 *
 * <p>为什么本方法不加 {@code @Transactional}：让 {@code findById} /
 * {@code saveAndFlush} 各自持有独立事务（SimpleJpaRepository 方法级事务）——
 * 冲突后的回读不在已污染的 Hibernate 会话里执行。</p>
 */
@Component
public class JpaTransferRequestDedupStore implements TransferRequestDedupStore {

    private static final Logger log = LoggerFactory.getLogger(JpaTransferRequestDedupStore.class);

    private final MpcTransferRequestRepository repository;

    public JpaTransferRequestDedupStore(MpcTransferRequestRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    @Override
    public Optional<TransferRequestClaim> claim(String requestId, String payloadHash, String sessionId) {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(payloadHash, "payloadHash");
        Objects.requireNonNull(sessionId, "sessionId");

        Optional<MpcTransferRequestEntity> existing = repository.findById(requestId);
        if (existing.isPresent()) {
            return Optional.of(toClaim(existing.get()));
        }
        try {
            repository.saveAndFlush(new MpcTransferRequestEntity(
                    requestId, payloadHash, sessionId, LocalDateTime.now(ZoneOffset.UTC)));
            return Optional.empty();
        } catch (DataIntegrityViolationException e) {
            // 并发认领输掉了主键竞争：回读赢家行（独立事务，会话干净）
            log.info("MPC transfer requestId claim lost the race, replaying winner row: requestId={}",
                    requestId);
            return repository.findById(requestId).map(JpaTransferRequestDedupStore::toClaim);
        }
    }

    private static TransferRequestClaim toClaim(MpcTransferRequestEntity entity) {
        return new TransferRequestClaim(
                entity.getRequestId(), entity.getPayloadHash(), entity.getSessionId());
    }
}
