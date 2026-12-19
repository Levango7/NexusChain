package org.nexus.gateway.webhook;

import org.apache.hc.client5.http.DnsResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Webhook 出站连接期 DNS resolver：解析后逐 IP 复用
 * {@link WebhookUrlValidator} 的黑名单，再交给连接器使用同一批地址。
 *
 * <p>与「投递前 validate」相比，本类在 TCP 建连时执行解析，攻击者无法在
 * 两处解析之间把 DNS 从公网改为内网（TOCTOU/DNS rebinding）。解析结果直接
 * 返回给 Apache HttpClient 连接器，不会二次解析。</p>
 */
public final class PublicOnlyDnsResolver implements DnsResolver {

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        for (InetAddress address : addresses) {
            assertAllowed(host, address);
        }
        return addresses;
    }

    /**
     * HttpClient5 在 5.4 起要求同时实现规范化主机名解析。这里先走同一张
     * 黑名单再给规范化名称，避免该入口成为绕过解析校验的旁路。
     */
    @Override
    public String resolveCanonicalHostname(String host) throws UnknownHostException {
        InetAddress[] addresses = resolve(host);
        return addresses[0].getCanonicalHostName();
    }

    private static void assertAllowed(String host, InetAddress address) throws UnknownHostException {
        try {
            WebhookUrlValidator.assertPublicAddress(address);
        } catch (IllegalArgumentException blocked) {
            throw new UnknownHostException(
                    "webhook host resolves to a blocked address: "
                            + host + " -> " + address.getHostAddress());
        }
    }
}
