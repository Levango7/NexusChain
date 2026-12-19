package org.nexus.gateway.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 连接期 DNS resolver 必须拒绝内网/保留地址，放行公网地址。 */
class PublicOnlyDnsResolverTest {

    private final PublicOnlyDnsResolver resolver = new PublicOnlyDnsResolver();

    @Test
    @DisplayName("拒绝 loopback / 私网 / 链路本地 / CGNAT / 保留段 / IPv6 过渡段")
    void rejectsBlockedIpLiterals() {
        for (String host : new String[]{
                "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
                "0.0.0.1",
                "169.254.169.254", "100.64.0.1", "198.18.0.1", "240.0.0.1",
                "::1", "fc00::1",
                "64:ff9b::a00:1", "2002:a00:1::1", "::10.0.0.1",
                "2001:0:4136:e378:8000:63bf:3fff:fdd2"}) {
            assertThrows(UnknownHostException.class, () -> resolver.resolve(host),
                    "必须拒绝 " + host);
        }
    }

    @Test
    @DisplayName("公网 IP 字面量放行，且返回解析结果")
    void allowsPublicIpLiteral() throws Exception {
        InetAddress[] addresses = resolver.resolve("8.8.8.8");
        assertEquals(1, addresses.length);
        assertEquals("8.8.8.8", addresses[0].getHostAddress());
        // 嵌入公网 IPv4 的 NAT64 地址同样放行
        assertEquals(1, resolver.resolve("64:ff9b::808:808").length);
    }

    @Test
    @DisplayName("resolveCanonicalHostname 复用同一张黑名单，不构成旁路")
    void canonicalHostnamePathAlsoValidates() {
        assertThrows(UnknownHostException.class,
                () -> resolver.resolveCanonicalHostname("127.0.0.1"));
    }
}
