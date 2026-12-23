package org.nexus.signing.mpc.coldwallet;

import com.google.gson.Gson;
import org.nexus.signing.mpc.MpcParticipant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * DB 版转账会话存储（{@code mpc_transfer_session} + {@code mpc_transfer_session_event}，V9）
 * ——prod 权威实现。
 *
 * <p>读路径直接查库、不叠进程内缓存：会话状态是资金路径的判据（终态闸门、
 * 广播幂等），缓存不一致会把"已广播"读成"可重放"。</p>
 *
 * <p>写路径全部 {@code @Transactional}：会话行与本条事件行同事务提交，
 * 要么都落要么都不落（审计流水不会出现"状态变了但没事件"）。</p>
 */
@Component
public class JpaColdWalletTransferStore implements ColdWalletTransferStore {

    private static final Logger log = LoggerFactory.getLogger(JpaColdWalletTransferStore.class);

    private static final Gson GSON = new Gson();
    private static final ZoneOffset UTC = ZoneOffset.UTC;

    private final MpcTransferSessionRepository sessions;
    private final MpcTransferSessionEventRepository events;

    public JpaColdWalletTransferStore(MpcTransferSessionRepository sessions,
                                      MpcTransferSessionEventRepository events) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.events = Objects.requireNonNull(events, "events");
    }

    @Override
    public Optional<ColdWalletTransfer> find(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return sessions.findById(sessionId).map(JpaColdWalletTransferStore::toRecord);
    }

    @Override
    public Optional<ColdWalletTransfer> findByRequestId(String requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return sessions.findByRequestId(requestId).map(JpaColdWalletTransferStore::toRecord);
    }

    @Override
    @Transactional
    public void create(ColdWalletTransfer transfer, String actor) {
        Objects.requireNonNull(transfer, "transfer");
        // saveAndFlush：把 requestId 唯一约束冲突在本方法内抛出来（由调用方回读赢家行），
        // 而不是拖到事务提交时才炸。
        sessions.saveAndFlush(toEntity(transfer));
        appendEvent(transfer.sessionId(), transfer.status(), null, actor);
        log.info("Cold-wallet transfer persisted: sessionId={}, requestId={}, status={}",
                transfer.sessionId(), transfer.requestId(), transfer.status());
    }

    @Override
    @Transactional
    public void markStatus(String sessionId, TransferStatus status, String reason, String actor) {
        MpcTransferSessionEntity entity = requireEntity(sessionId);
        entity.setStatus(status.name());
        if (reason != null) {
            entity.setFailureReason(reason);
        }
        entity.setUpdatedAt(LocalDateTime.now(UTC));
        sessions.save(entity);
        appendEvent(sessionId, status, reason, actor);
    }

    @Override
    @Transactional
    public void recordSignature(String sessionId, String signatureHex, String actor) {
        MpcTransferSessionEntity entity = requireEntity(sessionId);
        entity.setSignatureHex(signatureHex);
        if (!TransferStatus.COMPLETED.name().equals(entity.getStatus())) {
            entity.setStatus(TransferStatus.SIGNING.name());
        }
        entity.setUpdatedAt(LocalDateTime.now(UTC));
        sessions.save(entity);
        appendEvent(sessionId, TransferStatus.valueOf(entity.getStatus()), null, actor);
    }

    @Override
    @Transactional
    public void markCompleted(String sessionId, String chainTxHash, String signatureHex, String actor) {
        MpcTransferSessionEntity entity = requireEntity(sessionId);
        entity.setStatus(TransferStatus.COMPLETED.name());
        entity.setChainTxHash(chainTxHash);
        entity.setSignatureHex(signatureHex);
        entity.setFailureReason(null);
        entity.setUpdatedAt(LocalDateTime.now(UTC));
        sessions.save(entity);
        appendEvent(sessionId, TransferStatus.COMPLETED, null, actor);
        log.info("Cold-wallet transfer completed: sessionId={}, txHash={}", sessionId, chainTxHash);
    }

    @Override
    @Transactional
    public void markFailed(String sessionId, String reason, String actor) {
        MpcTransferSessionEntity entity = requireEntity(sessionId);
        entity.setStatus(TransferStatus.FAILED.name());
        entity.setFailureReason(reason);
        entity.setUpdatedAt(LocalDateTime.now(UTC));
        sessions.save(entity);
        appendEvent(sessionId, TransferStatus.FAILED, reason, actor);
    }

    @Override
    public List<ColdWalletTransfer> findStale(Collection<TransferStatus> statuses, Instant updatedBefore) {
        List<String> names = statuses.stream().map(Enum::name).toList();
        LocalDateTime before = LocalDateTime.ofInstant(updatedBefore, UTC);
        return sessions.findByStatusInAndUpdatedAtBefore(names, before).stream()
                .map(JpaColdWalletTransferStore::toRecord)
                .toList();
    }

    @Override
    @Transactional
    public void delete(String sessionId) {
        sessions.deleteById(sessionId);
    }

    // ------------------------------------------------------------------ 内部

    private MpcTransferSessionEntity requireEntity(String sessionId) {
        return sessions.findById(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "unknown transfer session: " + sessionId));
    }

    private void appendEvent(String sessionId, TransferStatus status, String reason, String actor) {
        events.save(new MpcTransferSessionEventEntity(
                sessionId, status.name(), reason, actor == null ? "system" : actor,
                LocalDateTime.now(UTC)));
    }

    private static MpcTransferSessionEntity toEntity(ColdWalletTransfer t) {
        MpcTransferSessionEntity e = new MpcTransferSessionEntity(t.sessionId());
        e.setRequestId(t.requestId());
        e.setPayloadHash(t.payloadHash());
        e.setWalletId(t.walletId());
        e.setFromAddress(t.fromAddress() == null ? "" : t.fromAddress());
        e.setToAddress(t.toAddress() == null ? "" : t.toAddress());
        e.setAmount(t.amount());
        e.setAsset(t.asset() == null ? "" : t.asset());
        e.setStatus(t.status().name());
        e.setFailureReason(t.failureReason());
        e.setChainTxHash(t.chainTxHash());
        e.setTxDataHex(t.txDataHex());
        e.setSignThreshold(t.signThreshold());
        e.setParticipantCount(t.participantCount());
        e.setParticipantsJson(encodeParticipants(t.participants()));
        e.setSignatureHex(t.signatureHex());
        e.setCreatedAt(LocalDateTime.ofInstant(t.createdAt(), UTC));
        e.setExpiresAt(LocalDateTime.ofInstant(t.expiresAt(), UTC));
        e.setUpdatedAt(LocalDateTime.ofInstant(t.updatedAt(), UTC));
        return e;
    }

    private static ColdWalletTransfer toRecord(MpcTransferSessionEntity e) {
        return new ColdWalletTransfer(
                e.getSessionId(),
                e.getRequestId(),
                e.getPayloadHash(),
                e.getWalletId(),
                e.getFromAddress(),
                e.getToAddress(),
                e.getAmount(),
                e.getAsset(),
                TransferStatus.valueOf(e.getStatus()),
                e.getFailureReason(),
                e.getChainTxHash(),
                e.getTxDataHex(),
                e.getSignThreshold(),
                e.getParticipantCount(),
                decodeParticipants(e.getParticipantsJson()),
                e.getSignatureHex(),
                e.getCreatedAt().toInstant(UTC),
                e.getExpiresAt().toInstant(UTC),
                e.getUpdatedAt().toInstant(UTC));
    }

    static String encodeParticipants(List<MpcParticipant> participants) {
        ParticipantDto[] dtos = participants.stream()
                .map(p -> new ParticipantDto(p.getParticipantId(), p.getEndpoint(), p.getPublicKeyShareHex()))
                .toArray(ParticipantDto[]::new);
        return GSON.toJson(dtos);
    }

    static List<MpcParticipant> decodeParticipants(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        ParticipantDto[] dtos = GSON.fromJson(json, ParticipantDto[].class);
        if (dtos == null) {
            return List.of();
        }
        return Arrays.stream(dtos)
                .map(d -> new MpcParticipant(d.participantId, d.endpoint, d.publicKeyShareHex).withOnline(true))
                .toList();
    }

    /** Gson 序列化载体（参与者重建只需 id/endpoint/公钥份额；在线态读时统一 true）。 */
    private static final class ParticipantDto {
        private String participantId;
        private String endpoint;
        private String publicKeyShareHex;

        private ParticipantDto() {
        }

        private ParticipantDto(String participantId, String endpoint, String publicKeyShareHex) {
            this.participantId = participantId;
            this.endpoint = endpoint;
            this.publicKeyShareHex = publicKeyShareHex;
        }
    }
}
