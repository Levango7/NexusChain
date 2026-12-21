package org.nexus.walletsvc.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.approval.WithdrawalNotFoundException;
import org.nexus.walletsvc.approval.WithdrawalStateException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 全局异常处理器单测。
 *
 * <p>背景（2026-12-17 真实服务契约测试发现）：</p>
 * <ul>
 *   <li>人工核对不存在/不可核对的提现单抛 {@link IllegalStateException}，
 *       此前被兜底吞成 500「Internal error」；</li>
 *   <li>方法级 {@code @PreAuthorize} 拒绝后抛的 {@code AuthorizationDeniedException}
 *       同样被吞成 500，导致「没权限」与「服务故障」无法区分。</li>
 * </ul>
 * <p>这里锁定状态码映射，避免将来新增 handler 时又退回 500。</p>
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    /** 取出响应体里的 error 文案（形状为 {"error": "..."}）。 */
    private String bodyOf(ResponseEntity<Object> response) {
        Object body = response.getBody();
        assertNotNull(body, "错误响应必须有 body");
        return String.valueOf(((Map<?, ?>) body).get("error"));
    }

    @Test
    @DisplayName("WithdrawalStateException → 409，且保留可读原因")
    void withdrawalState_mapsTo409() {
        ResponseEntity<Object> response = handler.handleWithdrawalState(
                new WithdrawalStateException("withdrawal is not reconcilable: status=EXECUTED"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("withdrawal is not reconcilable: status=EXECUTED", bodyOf(response));
    }

    @Test
    @DisplayName("WithdrawalNotFoundException（单号不存在）→ 404，与状态冲突 409 分开")
    void withdrawalNotFound_mapsTo404() {
        ResponseEntity<Object> response = handler.handleWithdrawalNotFound(
                new WithdrawalNotFoundException("withdrawal request not found: WD-404"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("withdrawal request not found: WD-404", bodyOf(response));
    }

    @Test
    @DisplayName("异常解析器：WithdrawalNotFoundException 命中 404 处理器，不会被 409/500 抢走")
    void resolver_routesNotFoundToItsOwnHandler() {
        ExceptionHandlerMethodResolver resolver =
                new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);

        Method notFound = resolver.resolveMethodByExceptionType(WithdrawalNotFoundException.class);
        assertNotNull(notFound, "WithdrawalNotFoundException 必须有独立处理器");
        assertEquals("handleWithdrawalNotFound", notFound.getName());
    }

    @Test
    @DisplayName("普通 IllegalStateException（如托管余额行未初始化）仍走兜底 500，不得误判为 409")
    void plainIllegalState_stays500() {
        ResponseEntity<Object> response = handler.handleGeneric(
                new IllegalStateException("HOT balance row not initialized"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals("Internal error", bodyOf(response));
    }

    @Test
    @DisplayName("异常解析器：只有 WithdrawalStateException 命中 409，普通 IllegalStateException 命中 500 兜底")
    void resolver_distinguishesWithdrawalStateFromInfrastructureIllegalState() {
        ExceptionHandlerMethodResolver resolver =
                new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);

        Method conflict = resolver.resolveMethodByExceptionType(WithdrawalStateException.class);
        assertNotNull(conflict);
        assertEquals("handleWithdrawalState", conflict.getName());

        Method infrastructure = resolver.resolveMethodByExceptionType(IllegalStateException.class);
        assertNotNull(infrastructure, "普通 IllegalStateException 应命中 Exception 兜底");
        assertEquals("handleGeneric", infrastructure.getName());
    }

    @Test
    @DisplayName("AuthorizationDeniedException（@PreAuthorize 拒绝）→ 403")
    void authorizationDenied_mapsTo403() {
        ResponseEntity<Object> response = handler.handleAccessDenied(
                new AuthorizationDeniedException("Access Denied"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("权限不足：当前身份无权执行该操作", bodyOf(response));
    }

    @Test
    @DisplayName("IllegalArgumentException → 400，保留原因")
    void illegalArgument_mapsTo400() {
        ResponseEntity<Object> response = handler.handleIllegalArg(
                new IllegalArgumentException("approvalId is required"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("approvalId is required", bodyOf(response));
    }

    @Test
    @DisplayName("缺少请求参数 → 400，并指出参数名")
    void missingParam_mapsTo400() {
        ResponseEntity<Object> response = handler.handleMissingParam(
                new MissingServletRequestParameterException("approvalId", "String"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("Missing parameter: approvalId", bodyOf(response));
    }

    @Test
    @DisplayName("未知异常 → 500，且不把堆栈/内部信息泄漏给调用方")
    void generic_mapsTo500WithoutLeak() {
        ResponseEntity<Object> response = handler.handleGeneric(
                new RuntimeException("jdbc connection refused: password=secret"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        String message = bodyOf(response);
        assertEquals("Internal error", message);
        assertFalse(message.contains("password"), "兜底响应不得泄漏内部信息");
    }
}
