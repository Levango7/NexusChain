package org.nexus.walletsvc.custody.observer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 链上观察器 v1 的只读边界与配置守卫单测（不启 Spring 上下文）。
 *
 * <p>这些测试只证明：默认关闭、只读比较、差异/异常分类与 metric 行为。
 * 它们不证明真实 RPC 可用、地址口径正确或生产就绪；那需要真实环境演练。</p>
 */
class CustodyChainObserverTest {

    private static final String ADDRESS = "NEXabcdefghijklmnop";

    @Test
    @DisplayName("默认关闭：不发起任何 RPC，也不读账本")
    void disabledDoesNothing() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        CustodyChainObserver observer = observer(client, ledger, false);

        assertEquals(CustodyChainObserver.Outcome.DISABLED, observer.observeOnce());
        verifyNoInteractions(client, ledger);
    }

    @Test
    @DisplayName("链上余额与账本一致：MATCH，只读且不产生 mismatch")
    void matchingBalanceIsReadOnly() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenReturn(new BigDecimal("1000.00000000"));
        when(ledger.getBalance("COLD", "NEX")).thenReturn(new BigDecimal("1000.00000000"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        observer.setMeterRegistry(registry);

        assertEquals(CustodyChainObserver.Outcome.MATCH, observer.observeOnce());
        assertEquals(1.0, registry.counter("wallet.custody.chain.observer.run",
                "tier", "COLD", "asset", "NEX").count());
        assertEquals(0.0, registry.counter("wallet.custody.chain.observer.mismatch",
                "tier", "COLD", "asset", "NEX", "direction", "CHAIN_ABOVE_LEDGER").count());
    }

    @Test
    @DisplayName("链上高于账本：MISMATCH + CHAIN_ABOVE_LEDGER")
    void chainAboveLedgerIsMismatch() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenReturn(new BigDecimal("1000.00000002"));
        when(ledger.getBalance("COLD", "NEX")).thenReturn(new BigDecimal("1000.00000000"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        observer.setMeterRegistry(registry);

        assertEquals(CustodyChainObserver.Outcome.MISMATCH, observer.observeOnce());
        assertEquals(1.0, registry.counter("wallet.custody.chain.observer.mismatch",
                "tier", "COLD", "asset", "NEX", "direction", "CHAIN_ABOVE_LEDGER").count());
    }

    @Test
    @DisplayName("链上低于账本：MISMATCH + CHAIN_BELOW_LEDGER")
    void chainBelowLedgerIsMismatch() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenReturn(new BigDecimal("999.99999999"));
        when(ledger.getBalance("COLD", "NEX")).thenReturn(new BigDecimal("1000.00000000"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        observer.setMeterRegistry(registry);

        assertEquals(CustodyChainObserver.Outcome.MISMATCH, observer.observeOnce());
        assertEquals(1.0, registry.counter("wallet.custody.chain.observer.mismatch",
                "tier", "COLD", "asset", "NEX", "direction", "CHAIN_BELOW_LEDGER").count());
    }

    @Test
    @DisplayName("差异低于阈值：MATCH（阈值不是「精确相等」）")
    void differenceBelowThresholdMatches() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenReturn(new BigDecimal("1000.00009999"));
        when(ledger.getBalance("COLD", "NEX")).thenReturn(new BigDecimal("1000.00000000"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        ReflectionTestUtils.setField(observer, "minDiff", new BigDecimal("0.0001"));

        assertEquals(CustodyChainObserver.Outcome.MATCH, observer.observeOnce());
    }

    @Test
    @DisplayName("min-diff=0 且余额完全相等：MATCH（不能因 0<0 误报）")
    void zeroThresholdAndEqualBalancesMatch() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenReturn(new BigDecimal("1000.00000000"));
        when(ledger.getBalance("COLD", "NEX")).thenReturn(new BigDecimal("1000.00000000"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        ReflectionTestUtils.setField(observer, "minDiff", BigDecimal.ZERO);

        assertEquals(CustodyChainObserver.Outcome.MATCH, observer.observeOnce());
    }

    @Test
    @DisplayName("RPC 异常：收敛为 FAILURE + failure metric，不向调度线程抛")
    void rpcFailureIsContained() {
        CustodyChainBalanceClient client = mock(CustodyChainBalanceClient.class);
        CustodyLedgerService ledger = mock(CustodyLedgerService.class);
        when(client.nativeBalance(ADDRESS)).thenThrow(new IllegalStateException("node down"));
        CustodyChainObserver observer = enabledObserver(client, ledger);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        observer.setMeterRegistry(registry);

        assertEquals(CustodyChainObserver.Outcome.FAILURE, observer.observeOnce());
        assertEquals(1.0, registry.counter("wallet.custody.chain.observer.failure",
                "tier", "COLD", "asset", "NEX").count());
    }

    @Test
    @DisplayName("即使 disabled，间隔低于 10s 也 fail-fast（避免调度线程空转）")
    void tinyIntervalFailsEvenWhenDisabled() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), false);
        ReflectionTestUtils.setField(observer, "intervalMs", 1_000L);

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("启用时缺少 rpc-url：启动 fail-fast")
    void missingRpcUrlFails() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        ReflectionTestUtils.setField(observer, "rpcUrl", "");

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("启用时 rpc-url 指向 localhost/私网 IP：启动 fail-fast")
    void localAndPrivateRpcUrlsFail() {
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("https://localhost:19585/rpc"));
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("https://127.0.0.1:19585/rpc"));
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("https://10.1.2.3:19585/rpc"));
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("https://[::1]:19585/rpc"));
    }

    @Test
    @DisplayName("启用时 rpc-url 使用非 http/https 或带 userinfo：启动 fail-fast")
    void nonHttpOrUserInfoRpcUrlsFail() {
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("ftp://node.example/rpc"));
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("http://node.example/rpc"));
        assertThrows(IllegalStateException.class, () -> initWithRpcUrl("https://user:pass@node.example/rpc"));
    }

    @Test
    @DisplayName("启用时平台地址缺失/非字母数字：启动 fail-fast")
    void invalidPlatformAddressFails() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "http://node.example:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", true);
        ReflectionTestUtils.setField(observer, "platformAddress", "not a valid address!");

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("启用时扫描间隔低于 10s：启动 fail-fast（防高频轮询）")
    void tinyIntervalFails() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "http://node.example:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "intervalMs", 1_000L);

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("启用时 ledger-mode=false：启动 fail-fast（没有可比较的账本不变量）")
    void legacyModeFails() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "http://node.example:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "ledgerMode", false);

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("默认不允许私网：主机名无法在启动期解析时 fail-closed")
    void unresolvableHostFailsClosedByDefault() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "https://node.example.invalid:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", false);

        assertThrows(IllegalStateException.class, observer::init);
    }

    @Test
    @DisplayName("显式 allow-private-network=true：允许集群内私网字面量")
    void privateNetworkCanBeExplicitlyAllowed() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "http://10.1.2.3:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", true);

        observer.init();
    }

    @Test
    @DisplayName("启用时 tier=HOT：启动 fail-fast（v1 未实现在途口径）")
    void hotTierFails() {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, "http://node.example:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "tier", "HOT");

        assertThrows(IllegalStateException.class, observer::init);
    }

    private static void initWithRpcUrl(String rpcUrl) {
        CustodyChainObserver observer = observer(mock(CustodyChainBalanceClient.class),
                mock(CustodyLedgerService.class), true);
        setBaseFields(observer, rpcUrl, ADDRESS);
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", false);
        observer.init();
    }

    private static CustodyChainObserver enabledObserver(CustodyChainBalanceClient client,
                                                       CustodyLedgerService ledger) {
        CustodyChainObserver observer = observer(client, ledger, true);
        setBaseFields(observer, "http://node.example:19585/rpc", ADDRESS);
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", true);
        observer.init();
        return observer;
    }

    private static void setBaseFields(CustodyChainObserver observer, String rpcUrl, String address) {
        ReflectionTestUtils.setField(observer, "rpcUrl", rpcUrl);
        ReflectionTestUtils.setField(observer, "platformAddress", address);
        ReflectionTestUtils.setField(observer, "custodyAsset", "NEX");
        ReflectionTestUtils.setField(observer, "tier", "COLD");
        ReflectionTestUtils.setField(observer, "minDiffText", "0.00000001");
        ReflectionTestUtils.setField(observer, "intervalMs", 60_000L);
        ReflectionTestUtils.setField(observer, "ledgerMode", true);
        // 默认走安全策略：需要 node.example 解析的用例再显式打开 allowPrivate。
        ReflectionTestUtils.setField(observer, "allowPrivateNetwork", false);
    }

    private static CustodyChainObserver observer(CustodyChainBalanceClient client,
                                                 CustodyLedgerService ledger,
                                                 boolean enabled) {
        CustodyChainObserver observer = new CustodyChainObserver(client, ledger);
        ReflectionTestUtils.setField(observer, "enabled", enabled);
        return observer;
    }
}
