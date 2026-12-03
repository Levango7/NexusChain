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
    @DisplayName("拒绝 loopback / 私网 / 链路本地 / CGNAT / 保留段")
    void rejectsBlockedIpLiterals() {
        for (String host : new String[]{
                "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
                "169.254.169.254", "100.64.0.1", "198.18.0.1", "240.0.0.1",
                "::1", "fc00::1"}) {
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
    }
}
