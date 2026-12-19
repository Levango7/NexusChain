package org.nexus.signing.mpc.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MpcEngineRouter} 的 TLS fail-closed 语义（2026-12-18）。
 *
 * <p>原实现：{@code mpc.engine.use-plaintext=false} 但三项 TLS 路径不全时只打一条
 * ERROR，然后仍以明文建立到 engine 的 channel（日志原文 "use-plaintext=false but
 * TLS config incomplete"）。prod 的 engine TLS 虽然配齐，但这条回退意味着任何一次
 * 漏配都会把份额调用降级成明文，且不会阻止启动。</p>
 *
 * <p>修复后与 {@code MpcTransportGrpcServer} / {@code GrpcMpcTransportStub} 同口径：
 * 缺 TLS 拒绝启动；dev/测试改为在 application-dev.yml / application-test.yml 里
 * <b>显式</b>声明 {@code use-plaintext=true}。</p>
 */
class MpcEngineRouterTlsFailClosedTest {

    @Test
    @DisplayName("use-plaintext=false 且 TLS 三项全缺 → init() 拒绝（不再明文建 channel）")
    void incompleteTlsRefusesToInit() {
        MpcEngineRouter router = router("127.0.0.1:50051", false);

        IllegalStateException ex = assertThrows(IllegalStateException.class, router::init);

        assertTrue(ex.getMessage().contains("refuses to connect in PLAINTEXT"),
                "异常须声明拒绝明文，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("mpc.engine.tls"),
                "异常须点名缺哪组配置，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("显式 use-plaintext=true（dev/测试）→ 仍可正常初始化与关闭")
    void explicitPlaintextStillInitializes() {
        MpcEngineRouter router = router("127.0.0.1:50051", true);

        router.init();
        try {
            assertEquals(1, router.getEndpointCount(), "单端点回退应建立 1 个 channel");
        } finally {
            router.shutdown();
        }
    }

    private static MpcEngineRouter router(String endpoints, boolean usePlaintext) {
        MpcEngineRouter router = new MpcEngineRouter();
        ReflectionTestUtils.setField(router, "endpoints", endpoints);
        ReflectionTestUtils.setField(router, "distributedMode", false);
        ReflectionTestUtils.setField(router, "usePlaintext", usePlaintext);
        ReflectionTestUtils.setField(router, "tlsTrustCertPath", "");
        ReflectionTestUtils.setField(router, "tlsClientCertPath", "");
        ReflectionTestUtils.setField(router, "tlsClientKeyPath", "");
        return router;
    }
}
