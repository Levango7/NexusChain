package org.nexus.signing.mpc.coldwallet;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.signing.mpc.MpcParticipant;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link JpaColdWalletTransferStore} 单元测试（Mockito 替身仓库）。
 *
 * <p>钉住资金路径的写语义：每次写状态都追加事件、recordSignature 推进 SIGNING、
 * markCompleted 清失败原因、Instant↔UTC LocalDateTime 口径一致。</p>
 */
@ExtendWith(MockitoExtension.class)
class JpaColdWalletTransferStoreTest {

    @Mock
    private MpcTransferSessionRepository sessions;

    @Mock
    private MpcTransferSessionEventRepository events;

    private JpaColdWalletTransferStore store;

    @BeforeEach
    void setUp() {
        store = new JpaColdWalletTransferStore(sessions, events);
    }

    private static ColdWalletTransfer transfer(TransferStatus status, Instant expiresAt) {
        Instant now = Instant.parse("2026-12-22T10:00:00Z");
        return new ColdWalletTransfer(
                "s1", "req-1", "hash-1", "w1", "0xFrom", "0xTo",
                new BigDecimal("12.5"), "NEX", status, null, null,
                "TX:0xFrom:0xTo:12.5:NEX:req-1", 2, 3,
                List.of(new MpcParticipant("p1", "h1", "pk1"),
                        new MpcParticipant("p2", "h2", "pk2")),
                null, now, expiresAt, now);
    }

    private static MpcTransferSessionEntity entity(String status) {
        MpcTransferSessionEntity e = new MpcTransferSessionEntity("s1");
        e.setRequestId("req-1");
        e.setPayloadHash("hash-1");
        e.setWalletId("w1");
        e.setFromAddress("0xFrom");
        e.setToAddress("0xTo");
        e.setAmount(new BigDecimal("12.5"));
        e.setAsset("NEX");
        e.setStatus(status);
        e.setTxDataHex("TX:0xFrom:0xTo:12.5:NEX:req-1");
        e.setSignThreshold(2);
        e.setParticipantCount(2);
        e.setParticipantsJson(
                "[{\"participantId\":\"p1\",\"endpoint\":\"h1\",\"publicKeyShareHex\":\"pk1\"}]");
        e.setCreatedAt(LocalDateTime.parse("2026-12-22T10:00:00"));
        e.setExpiresAt(LocalDateTime.parse("2026-12-22T10:05:00"));
        e.setUpdatedAt(LocalDateTime.parse("2026-12-22T10:00:00"));
        return e;
    }

    @Test
    @DisplayName("create：落行 + 追加 PENDING 事件，参与者序列化进 participants_json")
    void createPersistsRowAndEvent() {
        store.create(transfer(TransferStatus.PENDING, Instant.parse("2026-12-22T10:05:00Z")), "alice");

        ArgumentCaptor<MpcTransferSessionEntity> row = ArgumentCaptor.forClass(MpcTransferSessionEntity.class);
        verify(sessions).saveAndFlush(row.capture());
        assertEquals(TransferStatus.PENDING.name(), row.getValue().getStatus());
        assertEquals("req-1", row.getValue().getRequestId());
        assertTrue(row.getValue().getParticipantsJson().contains("\"p1\""));

        ArgumentCaptor<MpcTransferSessionEventEntity> evt =
                ArgumentCaptor.forClass(MpcTransferSessionEventEntity.class);
        verify(events).save(evt.capture());
        assertEquals(TransferStatus.PENDING.name(), evt.getValue().getStatus());
        assertEquals("alice", evt.getValue().getActor());
    }

    @Test
    @DisplayName("find：participants_json 解码回参与者，在线态统一为 true")
    void findDecodesParticipants() {
        when(sessions.findById("s1")).thenReturn(Optional.of(entity("PENDING")));

        ColdWalletTransfer t = store.find("s1").orElseThrow();
        assertEquals(1, t.participants().size());
        assertEquals("p1", t.participants().get(0).getParticipantId());
        assertEquals("h1", t.participants().get(0).getEndpoint());
        assertTrue(t.participants().get(0).isOnline());
        assertEquals(Instant.parse("2026-12-22T10:05:00Z"), t.expiresAt());
    }

    @Test
    @DisplayName("find(null) / unknown：空结果，不抛")
    void findNullReturnsEmpty() {
        assertTrue(store.find(null).isEmpty());
        when(sessions.findById("nope")).thenReturn(Optional.empty());
        assertTrue(store.find("nope").isEmpty());
    }

    @Test
    @DisplayName("recordSignature：非 COMPLETED 推进到 SIGNING 并追加事件")
    void recordSignaturePromotesToSigning() {
        when(sessions.findById("s1")).thenReturn(Optional.of(entity("PENDING")));

        store.recordSignature("s1", "sig-hex", "system");

        ArgumentCaptor<MpcTransferSessionEntity> row = ArgumentCaptor.forClass(MpcTransferSessionEntity.class);
        verify(sessions).save(row.capture());
        assertEquals(TransferStatus.SIGNING.name(), row.getValue().getStatus());
        assertEquals("sig-hex", row.getValue().getSignatureHex());
    }

    @Test
    @DisplayName("recordSignature：COMPLETED 不被回退")
    void recordSignatureKeepsCompleted() {
        when(sessions.findById("s1")).thenReturn(Optional.of(entity("COMPLETED")));

        store.recordSignature("s1", "sig-hex", "system");

        ArgumentCaptor<MpcTransferSessionEntity> row = ArgumentCaptor.forClass(MpcTransferSessionEntity.class);
        verify(sessions).save(row.capture());
        assertEquals(TransferStatus.COMPLETED.name(), row.getValue().getStatus());
    }

    @Test
    @DisplayName("markCompleted：置 COMPLETED + txHash + 清失败原因")
    void markCompletedClearsFailureReason() {
        MpcTransferSessionEntity e = entity("SIGNING");
        e.setFailureReason("previous failure");
        when(sessions.findById("s1")).thenReturn(Optional.of(e));

        store.markCompleted("s1", "0xhash", "sig-hex", "system");

        ArgumentCaptor<MpcTransferSessionEntity> row = ArgumentCaptor.forClass(MpcTransferSessionEntity.class);
        verify(sessions).save(row.capture());
        assertEquals(TransferStatus.COMPLETED.name(), row.getValue().getStatus());
        assertEquals("0xhash", row.getValue().getChainTxHash());
        assertNull(row.getValue().getFailureReason());
        assertEquals("sig-hex", row.getValue().getSignatureHex());
    }

    @Test
    @DisplayName("markStatus：reason 为 null 时保留原失败原因（EXPIRED 等）")
    void markStatusKeepsReasonWhenNull() {
        MpcTransferSessionEntity e = entity("PENDING");
        e.setFailureReason("earlier");
        when(sessions.findById("s1")).thenReturn(Optional.of(e));

        store.markStatus("s1", TransferStatus.EXPIRED, null, "system");

        ArgumentCaptor<MpcTransferSessionEntity> row = ArgumentCaptor.forClass(MpcTransferSessionEntity.class);
        verify(sessions).save(row.capture());
        assertEquals(TransferStatus.EXPIRED.name(), row.getValue().getStatus());
        assertEquals("earlier", row.getValue().getFailureReason());
    }

    @Test
    @DisplayName("markFailed：写 FAILED + 原因 + 事件原因")
    void markFailedWritesReason() {
        when(sessions.findById("s1")).thenReturn(Optional.of(entity("SIGNING")));

        store.markFailed("s1", "engine down", "reconciler");

        ArgumentCaptor<MpcTransferSessionEventEntity> evt =
                ArgumentCaptor.forClass(MpcTransferSessionEventEntity.class);
        verify(events).save(evt.capture());
        assertEquals(TransferStatus.FAILED.name(), evt.getValue().getStatus());
        assertEquals("engine down", evt.getValue().getReason());
        assertEquals("reconciler", evt.getValue().getActor());
    }

    @Test
    @DisplayName("findStale：状态名集合 + Instant 按 UTC 转 LocalDateTime 下推查询")
    void findStaleConvertsCutoffInUtc() {
        Instant cutoff = Instant.parse("2026-12-22T09:50:00Z");
        when(sessions.findByStatusInAndUpdatedAtBefore(any(), any())).thenReturn(List.of(entity("PENDING")));

        List<ColdWalletTransfer> stale = store.findStale(
                List.of(TransferStatus.PENDING, TransferStatus.SIGNING), cutoff);

        assertEquals(1, stale.size());
        ArgumentCaptor<List<String>> statuses = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<LocalDateTime> before = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(sessions).findByStatusInAndUpdatedAtBefore(statuses.capture(), before.capture());
        assertIterableEquals(List.of("PENDING", "SIGNING"), statuses.getValue());
        assertEquals(LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC), before.getValue());
    }

    @Test
    @DisplayName("未知会话写入：IllegalStateException（fail-closed，不静默丢写）")
    void unknownSessionWriteThrows() {
        when(sessions.findById("nope")).thenReturn(Optional.empty());
        assertThrows(IllegalStateException.class,
                () -> store.markFailed("nope", "x", "system"));
    }

    @Test
    @DisplayName("create 的 requestId 唯一冲突由 saveAndFlush 当场抛出（交给调用方回读赢家）")
    void createSurfacesRequestIdConflictImmediately() {
        when(sessions.saveAndFlush(any())).thenThrow(
                new org.springframework.dao.DataIntegrityViolationException("duplicate request_id"));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> store.create(transfer(TransferStatus.PENDING, Instant.parse("2026-12-22T10:05:00Z")), "system"));
        verify(events, org.mockito.Mockito.never()).save(any());
        assertFalse(false);
    }
}
