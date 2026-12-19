package org.nexus.walletsvc.custody.observer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

/**
 * 观察器 RPC 目标策略：只允许受信任的 http/https 目标。
 *
 * <p>默认（{@code allowPrivateNetwork=false}）要求 https，并拒绝 localhost、
 * loopback、私网、链路本地、组播与常见保留地址；主机名在每次校验时解析，
 * 解析失败 fail-closed。{@code allowPrivateNetwork=true} 仅用于受信任的集群内
 * RPC，放行私网目标与明文 http，但仍拒绝 userinfo 与 malformed URI。</p>
 *
 * <p>这不是完整的 SSRF 防护：JDK HttpClient 在连接时可能重新解析 DNS，
 * 启动/请求前校验与真正连接之间存在 TOCTOU 窗口。部署侧必须用 egress
 * NetworkPolicy 白名单兜底，且 rpc-url 只能由运维配置，不得由用户输入。</p>
 */
final class ObserverRpcTargetPolicy {

    private static final Logger log = LoggerFactory.getLogger(ObserverRpcTargetPolicy.class);

    private ObserverRpcTargetPolicy() {
    }

    static void validate(String raw, boolean allowPrivateNetwork) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(
                    "nexus.custody.observer.rpc-url is required when the observer is enabled");
        }
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException e) {
            // 不把原始 URI 放进 message/cause：托管节点 URL 可能内嵌 API key。
            throw new IllegalStateException("nexus.custody.observer.rpc-url is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalStateException("nexus.custody.observer.rpc-url must use http or https");
        }
        if (!allowPrivateNetwork && !"https".equalsIgnoreCase(scheme)) {
            // 公网明文 RPC 可被中间人伪造/压制，观察器信号失去完整性。
            throw new IllegalStateException(
                    "nexus.custody.observer.rpc-url must use https unless"
                            + " allow-private-network=true (trusted in-cluster RPC)");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalStateException("nexus.custody.observer.rpc-url must not contain userinfo");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("nexus.custody.observer.rpc-url must contain a host");
        }
        String normalizedHost = host.trim().toLowerCase(Locale.ROOT);
        if (normalizedHost.equals("localhost") || normalizedHost.endsWith(".localhost")) {
            throw new IllegalStateException("nexus.custody.observer.rpc-url must not target localhost");
        }
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
        }

        if (isIpLiteral(normalizedHost)) {
            InetAddress address;
            try {
                address = InetAddress.getByName(normalizedHost);
            } catch (java.net.UnknownHostException e) {
                throw new IllegalStateException(
                        "nexus.custody.observer.rpc-url contains an invalid IP literal");
            }
            if (isPrivateOrReserved(address)) {
                if (!allowPrivateNetwork) {
                    throw new IllegalStateException(
                            "nexus.custody.observer.rpc-url must not target loopback/private/reserved IPs;"
                                    + " set nexus.custody.observer.allow-private-network=true only for a"
                                    + " trusted in-cluster RPC");
                }
                log.warn("custody observer rpc-url targets a private/reserved IP;"
                        + " allowed by nexus.custody.observer.allow-private-network=true");
            }
            return;
        }

        if (allowPrivateNetwork) {
            // 显式信任集群内 DNS；否则下面的解析+检查会把 nexus-core 这类私网 Service 拒掉。
            return;
        }
        InetAddress[] resolved;
        try {
            resolved = InetAddress.getAllByName(normalizedHost);
        } catch (java.net.UnknownHostException e) {
            // fail-closed：无法在请求前确认目标不是私网，不能放行。
            throw new IllegalStateException("nexus.custody.observer.rpc-url host cannot be resolved"
                    + " (fail-closed); set allow-private-network=true only for a trusted in-cluster RPC");
        }
        for (InetAddress address : resolved) {
            if (isPrivateOrReserved(address)) {
                throw new IllegalStateException(
                        "nexus.custody.observer.rpc-url resolves to a loopback/private/reserved IP;"
                                + " set nexus.custody.observer.allow-private-network=true only for a"
                                + " trusted in-cluster RPC");
            }
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        return host.matches("^\\d{1,3}(\\.\\d{1,3}){3}$");
    }

    /**
     * 私网/回环/链路本地/保留地址判定。IPv6 unique-local（fc00::/7）不在
     * {@link InetAddress#isSiteLocalAddress()} 覆盖范围，额外按首字节判断。
     */
    private static boolean isPrivateOrReserved(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 16) {
            if ((bytes[0] & 0xfe) == 0xfc) {
                return true; // fc00::/7 unique-local
            }
            if ((bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x01
                    && (bytes[2] & 0xff) == 0x0d && (bytes[3] & 0xff) == 0xb8) {
                return true; // 2001:db8::/32 documentation
            }
        }
        if (bytes.length == 4) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            if (first == 0) {
                return true; // 0.0.0.0/8
            }
            if (first == 100 && second >= 64 && second <= 127) {
                return true; // 100.64.0.0/10 CGNAT
            }
            if (first == 192 && second == 0 && (bytes[2] & 0xff) == 0) {
                return true; // 192.0.0.0/24
            }
            if (first == 192 && second == 0 && (bytes[2] & 0xff) == 2) {
                return true; // 192.0.2.0/24 TEST-NET-1
            }
            if (first == 198 && (second == 18 || second == 19)) {
                return true; // 198.18.0.0/15 benchmark
            }
            if (first == 198 && second == 51 && (bytes[2] & 0xff) == 100) {
                return true; // 198.51.100.0/24 TEST-NET-2
            }
            if (first == 203 && second == 0 && (bytes[2] & 0xff) == 113) {
                return true; // 203.0.113.0/24 TEST-NET-3
            }
            if (first >= 240) {
                return true; // 240.0.0.0/4 reserved + 255.255.255.255
            }
        }
        return false;
    }
}
