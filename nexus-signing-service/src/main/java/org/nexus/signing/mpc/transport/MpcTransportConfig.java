package org.nexus.signing.mpc.transport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MPC 传输层 Spring 配置（P5-T3）。
 *
 * <p>根据 {@code mpc.transport.real-grpc-enabled} 配置选择传输实现：</p>
 * <ul>
 *   <li>{@code false}（默认，开发/测试模式）：使用 {@link InMemoryMpcTransport}，
 *       所有参与者位于同一 JVM，不经过网络层。</li>
 *   <li>{@code true}（生产模式）：使用 {@link GrpcMpcTransportStub}（真实 gRPC），
 *       并启动 {@link MpcTransportGrpcServer} 接收其他参与方的消息。</li>
 * </ul>
 *
 * <h2>配置项</h2>
 * <pre>
 * mpc:
 *   transport:
 *     real-grpc-enabled: false      # 默认 false，生产环境设为 true
 *     deadline-timeout: 10000       # gRPC 调用超时（毫秒）
 *     use-plaintext: false          # MPC-P0-02: 默认 false（安全）；开发环境设为 true
 *     local-port: 50052             # 本节点 gRPC server 端口（接收其他参与方消息）
 *     auth-token:                   # MPC-P1-03: 应用层认证 token（可选，生产环境必填）
 *       # 非空时：客户端在 gRPC metadata 添加 Authorization: Bearer <token>，
 *       #         服务端校验该头，校验失败返回 UNAUTHENTICATED
 *       # 为空且 use-plaintext=false：记录 WARN（生产环境应配置）
 *       # 为空且 use-plaintext=true：跳过校验（开发模式）
 *     tls:                          # mTLS 配置（use-plaintext=false 时生效）
 *       trust-cert-path: /etc/nexus/mpc/ca.pem
 *       client-cert-path: /etc/nexus/mpc/client.pem
 *       client-key-path:  /etc/nexus/mpc/client.key
 * </pre>
 *
 * <h2>生命周期</h2>
 * <ul>
 *   <li>{@link #mpcTransportGrpcServer}（{@code @Bean(initMethod="start")}，
 *       仅 {@code real-grpc-enabled=true} 时创建）：启动 {@link MpcTransportGrpcServer}；
 *       容器关闭时走 {@code destroyMethod="stop"}。</li>
 * </ul>
 *
 * <p><b>为什么不用 {@code @PostConstruct}（2026-12-18）</b>：原实现在本配置类的
 * {@code @PostConstruct} 里调用自己的 {@code @Bean mpcTransport()} 方法取实例，
 * 而此刻配置类本身仍在创建中 ⇒ Spring 报 "requested bean is currently in creation"
 * 循环依赖，{@code real-grpc-enabled=true} 的进程直接起不来（dev/prod 实测均可复现）。
 * 改成独立的 {@code @Bean(initMethod="start")} 后，server 在 transport bean 就绪后创建，
 * 依赖方向单向，也顺带消除了"同一 stub 被 new 两次"的浪费。</p>
 *
 * @see GrpcMpcTransportStub
 * @see InMemoryMpcTransport
 * @see MpcTransportGrpcServer
 */
@Configuration
public class MpcTransportConfig {

    private static final Logger log = LoggerFactory.getLogger(MpcTransportConfig.class);

    /** 是否启用真实 gRPC 传输。 */
    @Value("${mpc.transport.real-grpc-enabled:false}")
    private boolean realGrpcEnabled;

    /** gRPC 调用超时（毫秒）。 */
    @Value("${mpc.transport.deadline-timeout:10000}")
    private long deadlineTimeoutMillis;

    /** 是否使用明文传输（开发环境）。MPC-P0-02: 默认改为 false。 */
    @Value("${mpc.transport.use-plaintext:false}")
    private boolean usePlaintext;

    /** 本节点 gRPC server 端口（接收其他参与方消息）。 */
    @Value("${mpc.transport.local-port:50052}")
    private int localPort;

    /** mTLS 信任证书路径（PEM）。use-plaintext=false 时生效。 */
    @Value("${mpc.transport.tls.trust-cert-path:}")
    private String tlsTrustCertPath;

    /** mTLS 客户端证书路径（PEM）。use-plaintext=false 时生效。 */
    @Value("${mpc.transport.tls.client-cert-path:}")
    private String tlsClientCertPath;

    /** mTLS 客户端私钥路径（PEM，未加密）。use-plaintext=false 时生效。 */
    @Value("${mpc.transport.tls.client-key-path:}")
    private String tlsClientKeyPath;

    /**
     * 应用层认证 token（MPC-P1-03）。
     *
     * <p>可选配置，生产环境（{@code use-plaintext=false}）必填。
     * 非空时：客户端在 gRPC metadata 添加 {@code Authorization: Bearer <token>}，
     * 服务端校验该头。为空且 {@code use-plaintext=false} 时记录 WARN。</p>
     */
    @Value("${mpc.transport.auth-token:}")
    private String authToken;

    /**
     * 创建并启动本节点 gRPC server（仅 {@code real-grpc-enabled=true} 时存在）。
     *
     * <p>MPC-P0-02：服务端 mTLS 使用 client-cert/client-key 作为服务端证书
     * （P2P 场景下每个节点既是客户端也是服务端，证书复用）；TLS 三项不全且
     * {@code use-plaintext=false} 时 {@link MpcTransportGrpcServer#start()} 直接抛错，
     * 本 Bean 创建失败 ⇒ 应用启动失败（fail-closed，绝不以明文监听）。</p>
     *
     * <p>MPC-P1-03：传入 {@link #authToken}，非空时 server 校验每个请求的
     * {@code Authorization: Bearer <token>} 头。</p>
     *
     * @param transport 由 {@link #mpcTransport()} 提供的传输实现
     * @return 已启动（{@code initMethod="start"}）的 server
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(prefix = "mpc.transport", name = "real-grpc-enabled",
            havingValue = "true")
    public MpcTransportGrpcServer mpcTransportGrpcServer(MpcTransport transport) {
        if (!(transport instanceof GrpcMpcTransportStub stub)) {
            throw new IllegalStateException(
                    "mpc.transport.real-grpc-enabled=true but MpcTransport bean is "
                            + transport.getClass().getName());
        }
        log.info("Creating MpcTransportGrpcServer: port={}, plaintext={}, tls={}, authToken={}",
                localPort, usePlaintext,
                !usePlaintext && GrpcTlsContextFactory.isTlsConfigComplete(
                        tlsTrustCertPath, tlsClientCertPath, tlsClientKeyPath),
                authToken != null && !authToken.isEmpty() ? "(set)" : "(empty)");
        return new MpcTransportGrpcServer(stub, localPort, usePlaintext,
                tlsTrustCertPath, tlsClientCertPath, tlsClientKeyPath, authToken);
    }

    /**
     * 创建 {@link MpcTransport} Bean。
     *
     * <p>根据 {@code real-grpc-enabled} 配置返回 {@link GrpcMpcTransportStub}
     * 或 {@link InMemoryMpcTransport}。</p>
     *
     * <p>MPC-P1-03 修复：{@code real-grpc-enabled=true} 时将 {@link #authToken}
     * 传入 {@link GrpcMpcTransportStub}，用于在 gRPC metadata 中添加
     * {@code Authorization: Bearer <token>} 头。</p>
     *
     * @return 传输层实现
     */
    @Bean
    public MpcTransport mpcTransport() {
        if (realGrpcEnabled) {
            log.info("Creating GrpcMpcTransportStub (real gRPC mode): deadline={}ms, plaintext={}, tls={}, authToken={}",
                    deadlineTimeoutMillis, usePlaintext,
                    !usePlaintext && GrpcTlsContextFactory.isTlsConfigComplete(
                            tlsTrustCertPath, tlsClientCertPath, tlsClientKeyPath),
                    authToken != null && !authToken.isEmpty() ? "(set)" : "(empty)");
            return new GrpcMpcTransportStub(true, deadlineTimeoutMillis, usePlaintext,
                    tlsTrustCertPath, tlsClientCertPath, tlsClientKeyPath, authToken);
        }
        log.info("Creating InMemoryMpcTransport (development mode)");
        return new InMemoryMpcTransport();
    }
}