package org.nexus.gateway.execution;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 链上执行入口是平台热钱包的实际出款能力，必须只对服务/运维身份开放。
 */
class OnChainExecutionControllerAuthTest {

    @Test
    @DisplayName("执行控制器类级仅允许 ROLE_ADMIN / wallet-service 的 ROLE_SERVICE")
    void controllerRequiresAdminOrWalletServiceRole() {
        PreAuthorize annotation = OnChainExecutionController.class.getAnnotation(PreAuthorize.class);

        assertNotNull(annotation, "执行控制器必须挂 @PreAuthorize，不能依赖商户 API Key");
        assertEquals("hasRole('ADMIN') or (hasRole('SERVICE') and principal == 'wallet-service')",
                annotation.value());
    }
}