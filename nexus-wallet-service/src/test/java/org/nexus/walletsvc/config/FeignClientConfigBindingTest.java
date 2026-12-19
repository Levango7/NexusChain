package org.nexus.walletsvc.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.openfeign.FeignClientProperties;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 钉住 Spring Cloud 2025.1 的 OpenFeign 配置前缀：
 * {@code feign.client.config} 不被绑定，必须使用 {@code spring.cloud.openfeign.client.config}。
 */
@SpringBootTest
@ActiveProfiles("test")
class FeignClientConfigBindingTest {

    @Autowired
    private FeignClientProperties properties;

    @Test
    @DisplayName("签名 Feign 客户端的 2s/8s 超时与默认 3s/10s 真正绑定")
    void signingClientTimeoutsAreBound() {
        assertNotNull(properties.getConfig(), "FeignClientProperties 未装配");
        // SigningServiceFeignClient 声明了 contextId=signingServiceFeignClient；
        // 有 contextId 时 Spring Cloud 按 contextId 查 per-client 配置，而不是 name。
        FeignClientProperties.FeignClientConfiguration signing =
                properties.getConfig().get("signingServiceFeignClient");
        assertNotNull(signing, "signingServiceFeignClient(contextId) 的 Feign 配置未绑定");
        assertEquals(2000, signing.getConnectTimeout());
        assertEquals(8000, signing.getReadTimeout());

        FeignClientProperties.FeignClientConfiguration defaults =
                properties.getConfig().get("default");
        assertNotNull(defaults, "default Feign 配置未绑定");
        assertEquals(3000, defaults.getConnectTimeout());
        assertEquals(10000, defaults.getReadTimeout());
    }
}
