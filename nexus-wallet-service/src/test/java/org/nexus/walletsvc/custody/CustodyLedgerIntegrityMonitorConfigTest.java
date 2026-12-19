package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 启动守卫单测（不启 Spring 上下文）：
 * 账本完整性监控是「余额 = POSTED 分录」的唯一自动检测器，非 dev/test/local
 * 关闭或配出高频空转间隔都必须 fail-fast。
 */
class CustodyLedgerIntegrityMonitorConfigTest {

    @Test
    @DisplayName("非 dev/test/local 关闭监控：启动 fail-fast")
    void disablingOutsideDevLikeProfileFails() {
        CustodyLedgerIntegrityMonitor monitor = monitor("prod");
        fields(monitor, true, false, "NEX", 300_000L);

        assertThrows(IllegalStateException.class, monitor::init);
    }

    @Test
    @DisplayName("test profile 显式关闭：允许并只 WARN")
    void disablingInTestProfileIsAllowed() {
        CustodyLedgerIntegrityMonitor monitor = monitor("test");
        fields(monitor, true, false, "NEX", 300_000L);

        assertDoesNotThrow(monitor::init);
    }

    @Test
    @DisplayName("非 dev/test/local 配出 <60s 间隔：启动 fail-fast（防调度线程空转）")
    void tinyIntervalOutsideDevLikeProfileFails() {
        CustodyLedgerIntegrityMonitor monitor = monitor("prod");
        fields(monitor, true, true, "NEX", 1_000L);

        assertThrows(IllegalStateException.class, monitor::init);
    }

    @Test
    @DisplayName("legacy 模式 asset 为空：不因监控不运行而阻断启动")
    void blankAssetIsIgnoredWhenLedgerModeOff() {
        CustodyLedgerIntegrityMonitor monitor = monitor("test");
        fields(monitor, false, true, "  ", 300_000L);

        assertDoesNotThrow(monitor::init);
    }

    @Test
    @DisplayName("asset 带空白：归一化后继续（不静默跳过所有 tier）")
    void assetWhitespaceIsNormalized() {
        CustodyLedgerIntegrityMonitor monitor = monitor("test");
        fields(monitor, true, true, " neX ", 300_000L);

        assertDoesNotThrow(monitor::init);
        org.junit.jupiter.api.Assertions.assertEquals("NEX",
                ReflectionTestUtils.getField(monitor, "custodyAsset"));
    }

    private static CustodyLedgerIntegrityMonitor monitor(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return new CustodyLedgerIntegrityMonitor(null, null, null, environment);
    }

    private static void fields(CustodyLedgerIntegrityMonitor monitor, boolean ledgerMode,
                               boolean enabled, String asset, long intervalMs) {
        ReflectionTestUtils.setField(monitor, "ledgerMode", ledgerMode);
        ReflectionTestUtils.setField(monitor, "enabled", enabled);
        ReflectionTestUtils.setField(monitor, "custodyAsset", asset);
        ReflectionTestUtils.setField(monitor, "intervalMs", intervalMs);
    }
}
