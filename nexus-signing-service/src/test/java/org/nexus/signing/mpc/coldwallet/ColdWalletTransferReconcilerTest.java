package org.nexus.signing.mpc.coldwallet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ColdWalletTransferReconciler} 单元测试：启动对账把孤儿会话标 FAILED，
 * 且对账失败不阻断启动。
 */
@ExtendWith(MockitoExtension.class)
class ColdWalletTransferReconcilerTest {

    @Mock
    private ColdWalletTransferStore transferStore;

    private static ColdWalletTransfer stale(String sessionId) {
        Instant now = Instant.parse("2026-12-22T09:00:00Z");
        return new ColdWalletTransfer(
                sessionId, "req-" + sessionId, "hash", "w1", "0xA", "0xB",
                BigDecimal.ONE, "NEX", TransferStatus.PENDING, null, null,
                "TX", 2, 2, List.of(), null, now, now.plusSeconds(300), now);
    }

    @Test
    @DisplayName("孤儿 PENDING/SIGNING 会话逐条标 FAILED，原因=引擎会话重启丢失")
    void runMarksStaleSessionsFailed() {
        when(transferStore.findStale(any(), any()))
                .thenReturn(List.of(stale("s1"), stale("s2")));

        new ColdWalletTransferReconciler(transferStore)
                .run(new DefaultApplicationArguments(new String[0]));

        verify(transferStore).markFailed(eq("s1"),
                eq(ColdWalletTransferReconciler.LOST_REASON), eq("reconciler"));
        verify(transferStore).markFailed(eq("s2"),
                eq(ColdWalletTransferReconciler.LOST_REASON), eq("reconciler"));
    }

    @Test
    @DisplayName("没有孤儿会话：不写库")
    void runNoOpWhenNothingStale() {
        when(transferStore.findStale(any(), any())).thenReturn(List.of());

        new ColdWalletTransferReconciler(transferStore)
                .run(new DefaultApplicationArguments(new String[0]));

        verify(transferStore, never()).markFailed(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("对账抛运行时异常：吞掉并告警，不阻断启动")
    void runSwallowsRuntimeException() {
        when(transferStore.findStale(any(), any()))
                .thenThrow(new IllegalStateException("db down"));

        // 不抛异常即通过
        new ColdWalletTransferReconciler(transferStore)
                .run(new DefaultApplicationArguments(new String[0]));
    }
}
