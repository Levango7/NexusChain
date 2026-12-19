package org.nexus.gateway.execution;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.security.access.expression.SecurityExpressionRoot;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 链上执行入口是平台热钱包的实际出款能力，必须只对 wallet-service / 运维开放。
 */
class OnChainExecutionControllerAuthTest {

    private static final SpelExpressionParser PARSER = new SpelExpressionParser();

    private boolean evaluate(String expression, Authentication authentication) {
        SecurityExpressionRoot root = new SecurityExpressionRoot(authentication) { };
        StandardEvaluationContext context = new StandardEvaluationContext(root);
        Boolean result = PARSER.parseExpression(expression).getValue(context, Boolean.class);
        return Boolean.TRUE.equals(result);
    }

    private static Authentication authentication(String subject, String role) {
        return new UsernamePasswordAuthenticationToken(
                subject, null, List.of(new SimpleGrantedAuthority(role)));
    }

    @Test
    @DisplayName("表达式只允许 ADMIN，或 subject=wallet-service 的 SERVICE")
    void controllerRequiresAdminOrWalletServiceRole() {
        PreAuthorize annotation = OnChainExecutionController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(annotation, "执行控制器必须挂 @PreAuthorize，不能依赖商户 API Key");
        String expression = annotation.value();
        assertEquals("hasRole('ADMIN') or (hasRole('SERVICE') and principal == 'wallet-service')",
                expression);

        assertTrue(evaluate(expression, authentication("ops-admin", "ROLE_ADMIN")));
        assertTrue(evaluate(expression, authentication("wallet-service", "ROLE_SERVICE")));
        assertFalse(evaluate(expression, authentication("signing-service", "ROLE_SERVICE")));
        assertFalse(evaluate(expression, authentication("merchant-1", "ROLE_MERCHANT")));
        assertFalse(evaluate(expression, new AnonymousAuthenticationToken(
                "anonymous", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")))));
    }
}