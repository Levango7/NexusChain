package org.nexus.signing.mpc.coldwallet;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ColdWalletTransferStore} 的内存实现（单测 / 非 Spring 构造用）。
 *
 * <p><b>不得作为 prod 实现</b>：进程内 Map 不跨副本、不跨重启，正是本改造要
 * 消除的缺陷。Spring 托管时由 {@link JpaColdWalletTransferStore} 注入。</p>
 */
public class InMemoryColdWalletTransferStore implements ColdWalletTransferStore {

    private final Map<String, ColdWalletTransfer> rows = new ConcurrentHashMap<>();

    @Override
    public Optional<ColdWalletTransfer> find(String sessionId) {
        return Optional.ofNullable(sessionId).map(rows::get);
    }

    @Override
    public Optional<ColdWalletTransfer> findByRequestId(String requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return rows.values().stream()
                .filter(t -> requestId.equals(t.requestId()))
                .findFirst();
    }

    @Override
    public void create(ColdWalletTransfer transfer, String actor) {
        Objects.requireNonNull(transfer, "transfer");
        if (rows.putIfAbsent(transfer.sessionId(), transfer) != null) {
            throw new IllegalStateException("duplicate sessionId: " + transfer.sessionId());
        }
    }

    @Override
    public void markStatus(String sessionId, TransferStatus status, String reason, String actor) {
        mutate(sessionId, t -> t.withStatus(status, reason, t.chainTxHash(), t.signatureHex(), Instant.now()));
    }

    @Override
    public void recordSignature(String sessionId, String signatureHex, String actor) {
        mutate(sessionId, t -> t.withStatus(TransferStatus.SIGNING, t.failureReason(),
                t.chainTxHash(), signatureHex, Instant.now()));
    }

    @Override
    public void markCompleted(String sessionId, String chainTxHash, String signatureHex, String actor) {
        mutate(sessionId, t -> t.withStatus(TransferStatus.COMPLETED, null,
                chainTxHash, signatureHex, Instant.now()));
    }

    @Override
    public void markFailed(String sessionId, String reason, String actor) {
        mutate(sessionId, t -> t.withStatus(TransferStatus.FAILED, reason,
                t.chainTxHash(), t.signatureHex(), Instant.now()));
    }

    @Override
    public List<ColdWalletTransfer> findStale(Collection<TransferStatus> statuses, Instant updatedBefore) {
        List<ColdWalletTransfer> result = new ArrayList<>();
        for (ColdWalletTransfer t : rows.values()) {
            if (statuses.contains(t.status()) && t.updatedAt().isBefore(updatedBefore)) {
                result.add(t);
            }
        }
        result.sort(Comparator.comparing(ColdWalletTransfer::updatedAt));
        return result;
    }

    @Override
    public void delete(String sessionId) {
        rows.remove(sessionId);
    }

    private void mutate(String sessionId, java.util.function.UnaryOperator<ColdWalletTransfer> fn) {
        ColdWalletTransfer existing = rows.get(sessionId);
        if (existing == null) {
            throw new IllegalStateException("unknown transfer session: " + sessionId);
        }
        rows.replace(sessionId, fn.apply(existing));
    }
}
