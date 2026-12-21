package org.nexus.signing.mpc.transport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MpcTransportGrpcServer} 的 TLS fail-closed 语义（2026-12-18 prod 阻断项）。
 *
 * <p>修复前：{@code use-plaintext=false} 但 TLS 三项不全时只打一条 ERROR，然后照常
 * 明文监听。prod 的 Helm 面板恰好是"设了 {@code NEX_MPC_TRANSPORT_GRPC=true}、没配
 * transport TLS"这一形态，于是一个长期在线的明文 gRPC 口只藏在日志里。</p>
 *
 * <p>修复后与客户端 {@link GrpcMpcTransportStub#connect} 的 fail-closed 同口径：
 * 缺配置 ⇒ 启动失败（不可能被部署上线）；显式 {@code use-plaintext=true}
 * 仍是开发模式开关。</p>
 */
class MpcTransportGrpcServerTlsFailClosedTest {

    /** 仅作消息投递目标，不开真实 gRPC 客户端。 */
    private static GrpcMpcTransportStub sinkStub() {
        return new GrpcMpcTransportStub(false, 1000, true);
    }

    @Test
    @DisplayName("use-plaintext=false 且 TLS 三项全缺 → 拒绝启动（不再回退明文）")
    void incompleteTlsRefusesToStart() {
        MpcTransportGrpcServer server =
                new MpcTransportGrpcServer(sinkStub(), 0, false, null, null, null);

        IllegalStateException ex = assertThrows(IllegalStateException.class, server::start);

        assertTrue(ex.getMessage().contains("mpc.transport.tls"),
                "异常须点名缺哪组配置，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("fail-closed"),
                "异常须声明 fail-closed 口径，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("三缺一（私钥为空白）→ 同样拒绝启动")
    void partiallyConfiguredTlsRefusesToStart() {
        MpcTransportGrpcServer server = new MpcTransportGrpcServer(
                sinkStub(), 0, false, "/tmp/ca.pem", "/tmp/cert.pem", "   ");

        assertThrows(IllegalStateException.class, server::start);
    }

    @Test
    @DisplayName("TLS 三项已配但 auth-token 为空 → 拒绝启动（MPC-P1-03 由 WARN 升级为强制）")
    void missingAuthTokenRefusesToStart() {
        // 路径存在与否不影响：token 校验发生在读取证书之前
        MpcTransportGrpcServer server = new MpcTransportGrpcServer(
                sinkStub(), 0, false, "/tmp/ca.pem", "/tmp/cert.pem", "/tmp/key.pem");

        IllegalStateException ex = assertThrows(IllegalStateException.class, server::start);

        assertTrue(ex.getMessage().contains("NEXUS_MPC_TRANSPORT_AUTH_TOKEN"),
                "异常须点名 token 配置项，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("显式 use-plaintext=true（仅开发）仍可启动")
    void explicitPlaintextStillStarts() throws Exception {
        MpcTransportGrpcServer server =
                new MpcTransportGrpcServer(sinkStub(), 0, true, null, null, null);

        server.start();
        try {
            assertTrue(server.getPort() > 0, "端口 0 应被内核分配成具体端口");
        } finally {
            server.stop();
        }
    }
}
