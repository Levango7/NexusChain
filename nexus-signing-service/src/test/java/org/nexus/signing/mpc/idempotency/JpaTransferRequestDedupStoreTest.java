package org.nexus.signing.mpc.idempotency;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link JpaTransferRequestDedupStore} 单元测试（纯 Mockito，不起 Spring 上下文）。
 *
 * <p>重点断言：首次认领写行、已认领回放既有登记不覆写、并发主键冲突回读
 * 赢家行（跨副本幂等的关键路径）。</p>
 */
@ExtendWith(MockitoExtension.class)
class JpaTransferRequestDedupStoreTest {

    private static final String REQUEST_ID = "req-0001";
    private static final String PAYLOAD_HASH = "payload-hash-a";
    private static final String SESSION_ID = "session-0001";

    @Mock
    private MpcTransferRequestRepository repository;

    private JpaTransferRequestDedupStore store;

    @BeforeEach
    void setUp() {
        store = new JpaTransferRequestDedupStore(repository);
    }

    @Test
    @DisplayName("claim 首次：库中无行 → 写入登记并返回 empty")
    void claimFirstWritesRowAndReturnsEmpty() {
        when(repository.findById(REQUEST_ID)).thenReturn(Optional.empty());
        ArgumentCaptor<MpcTransferRequestEntity> captor =
                ArgumentCaptor.forClass(MpcTransferRequestEntity.class);

        assertTrue(store.claim(REQUEST_ID, PAYLOAD_HASH, SESSION_ID).isEmpty());

        verify(repository).saveAndFlush(captor.capture());
        MpcTransferRequestEntity saved = captor.getValue();
        assertEquals(REQUEST_ID, saved.getRequestId());
        assertEquals(PAYLOAD_HASH, saved.getPayloadHash());
        assertEquals(SESSION_ID, saved.getSessionId());
        assertNotNull(saved.getCreatedAt());
    }

    @Test
    @DisplayName("claim 重放：已有行 → 返回既有登记，不覆写")
    void claimExistingReplaysWithoutOverwrite() {
        MpcTransferRequestEntity row = new MpcTransferRequestEntity(
                REQUEST_ID, PAYLOAD_HASH, SESSION_ID, LocalDateTime.now());
        when(repository.findById(REQUEST_ID)).thenReturn(Optional.of(row));

        Optional<TransferRequestDedupStore.TransferRequestClaim> claim =
                store.claim(REQUEST_ID, "different-hash", "different-session");

        assertTrue(claim.isPresent());
        assertEquals(SESSION_ID, claim.get().sessionId(), "应返回既有登记的会话 ID");
        assertEquals(PAYLOAD_HASH, claim.get().payloadHash(), "应返回既有登记的载荷哈希");
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("claim 并发冲突：saveAndFlush 抛主键冲突 → 回读赢家行（跨副本幂等关键路径）")
    void claimRaceLostRereadsWinnerRow() {
        MpcTransferRequestEntity winner = new MpcTransferRequestEntity(
                REQUEST_ID, "winner-hash", "winner-session", LocalDateTime.now());
        when(repository.findById(REQUEST_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        doThrow(new DataIntegrityViolationException("primary key conflict"))
                .when(repository).saveAndFlush(any(MpcTransferRequestEntity.class));

        Optional<TransferRequestDedupStore.TransferRequestClaim> claim =
                store.claim(REQUEST_ID, PAYLOAD_HASH, SESSION_ID);

        assertTrue(claim.isPresent());
        assertEquals("winner-session", claim.get().sessionId());
        assertEquals("winner-hash", claim.get().payloadHash());
    }

    @Test
    @DisplayName("claim null 参数 → NullPointerException，不查库")
    void claimNullArgsThrow() {
        assertThrows(NullPointerException.class,
                () -> store.claim(null, PAYLOAD_HASH, SESSION_ID));
        assertThrows(NullPointerException.class,
                () -> store.claim(REQUEST_ID, null, SESSION_ID));
        assertThrows(NullPointerException.class,
                () -> store.claim(REQUEST_ID, PAYLOAD_HASH, null));
        verifyNoInteractions(repository);
    }
}
