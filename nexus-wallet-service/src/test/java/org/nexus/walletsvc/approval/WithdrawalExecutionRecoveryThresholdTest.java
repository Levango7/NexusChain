package org.nexus.walletsvc.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 阈值下限防回归（2026-12-06）：{@code stale-executing-threshold-ms} 配成 1 秒
 * 也必须被夹到 {@code max(60s, 3 × phase2 timeout)}，否则恢复任务会把正在执行的
 * 提现当作崩溃残留。
 *
 * <p>H2 与 JVM 共用时钟，无法用集成测试发现「阈值被配小」；本测试直接钉
 * {@link WithdrawalExecutionRecoveryService#initEffectiveThreshold()} 的夹紧逻辑。</p>
 */
class WithdrawalExecutionRecoveryThresholdTest {

    @Test
    @DisplayName("阈值低于安全下限：按 max(60s, 3×phase2) 生效")
    void thresholdIsClampedToSafetyFloor() {
        WithdrawalExecutionRecoveryService service =
                new WithdrawalExecutionRecoveryService(null, null);
        ReflectionTestUtils.setField(service, "staleThresholdMs", 1_000L);
        ReflectionTestUtils.setField(service, "phase2TimeoutSeconds", 30L);

        service.initEffectiveThreshold();

        assertEquals(90_000L, effectiveThresholdOf(service),
                "30s 阶段2 超时 ⇒ 下限 90s；1s 配置必须被夹紧");
    }

    @Test
    @DisplayName("阈值高于下限：保持配置值")
    void thresholdAboveFloorIsKept() {
        WithdrawalExecutionRecoveryService service =
                new WithdrawalExecutionRecoveryService(null, null);
        ReflectionTestUtils.setField(service, "staleThresholdMs", 600_000L);
        ReflectionTestUtils.setField(service, "phase2TimeoutSeconds", 30L);

        service.initEffectiveThreshold();

        assertEquals(600_000L, effectiveThresholdOf(service));
    }

    private static long effectiveThresholdOf(WithdrawalExecutionRecoveryService service) {
        Object value = ReflectionTestUtils.getField(service, "effectiveThresholdMs");
        return ((Number) value).longValue();
    }
}
