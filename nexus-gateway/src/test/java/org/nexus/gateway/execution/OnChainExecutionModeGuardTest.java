package org.nexus.gateway.execution;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OnChainExecutionModeGuard} 启动守卫测试（2026-12-18 prod 部署阻断项）。
 *
 * <p>锁住的核心语义：未显式开启模拟执行时，平台公钥缺失或 skip-confirmation=true
 * 都在启动期拒绝，而不是让结算用 SIMULATED- 假哈希落 SETTLED。</p>
 */
class OnChainExecutionModeGuardTest {

    private OnChainExecutionModeGuard guard(String pubkey, boolean skip, boolean allow) {
        OnChainExecutionModeGuard guard = new OnChainExecutionModeGuard();
        ReflectionTestUtils.setField(guard, "platformPubkey", pubkey);
        ReflectionTestUtils.setField(guard, "skipConfirmation", skip);
        ReflectionTestUtils.setField(guard, "allowSimulatedExecution", allow);
        return guard;
    }

    @Test
    void prodDefaultsWithoutPubkeyRefuseToStart() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guard("", false, false).validate());

        assertTrue(ex.getMessage().contains("NEX_GATEWAY_PLATFORM_PUBKEY"), ex.getMessage());
        assertTrue(ex.getMessage().contains("NEX_GATEWAY_ALLOW_SIMULATED_EXECUTION"), ex.getMessage());
    }

    @Test
    void skipConfirmationRefusesToStartWhenSimulationDisabled() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guard("platform-pubkey-hex", true, false).validate());

        assertTrue(ex.getMessage().contains("skip-confirmation"), ex.getMessage());
    }

    @Test
    void validPubkeyAndStrictConfirmationStarts() {
        assertDoesNotThrow(() -> guard("platform-pubkey-hex", false, false).validate());
    }

    @Test
    void explicitSimulatedModeStartsWithWarning() {
        // dev/sandbox 显式打开模拟执行：允许启动（不阻断本地开发）
        assertDoesNotThrow(() -> guard("", true, true).validate());
    }
}
