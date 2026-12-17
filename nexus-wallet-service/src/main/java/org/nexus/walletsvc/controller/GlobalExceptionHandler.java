package org.nexus.walletsvc.controller;

import org.nexus.walletsvc.approval.WithdrawalNotFoundException;
import org.nexus.walletsvc.approval.WithdrawalStateException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

/**
 * wallet-service 全局异常处理器（2026-09-11 质量审查 B2a）。
 *
 * <p>背景：全模块此前零 @RestControllerAdvice——参数非法（如
 * withdrawal/approve 的非法 approvalId 抛 IllegalArgumentException）落到
 * Spring Boot 默认 error JSON（{timestamp,status,error,path}），与
 * WalletController 既有的裸 Map 业务响应形状完全割裂。</p>
 *
 * <p>兼容性设计（不破坏既有契约）：WalletController 正常路径返回裸
 * Map/实体（无统一信封）——错误响应也保持简单形状
 * {@code {"error": "<message>"}}（与 api-gateway 限流器的
 * {"code","message"} 同族的最小错误体），HTTP 状态码按语义纠正
 * （400/500）。不引入新的信封结构，避免与成功路径割裂加剧。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static ResponseEntity<Object> error(HttpStatus status, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("error", message);
        return ResponseEntity.status(status).body(payload);
    }

    /** 参数缺失（400）。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Object> handleMissingParam(MissingServletRequestParameterException e) {
        log.warn("Missing request parameter: {}", e.getParameterName());
        return error(HttpStatus.BAD_REQUEST, "Missing parameter: " + e.getParameterName());
    }

    /** 请求体校验失败（400）。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleValidation(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().isEmpty()
                ? "Validation failed"
                : e.getBindingResult().getFieldErrors().get(0).getField() + ": "
                  + e.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        log.warn("Validation failed: {}", msg);
        return error(HttpStatus.BAD_REQUEST, msg);
    }

    /** 参数非法（400）：此前变 500 默认页。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> handleIllegalArg(IllegalArgumentException e) {
        log.warn("Illegal argument: {}", e.getMessage());
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /**
     * 提现单不存在（404）。
     *
     * <p>2026-12-17 状态码细分：人工核对（reconcile）此前把「单号不存在」也归到
     * 状态冲突 409，调用方无法区分「ID 拿错了」与「别人已经裁决」——
     * 前者重试/刷新都无意义，应回 404 并要求核对单号来源。</p>
     */
    @ExceptionHandler(WithdrawalNotFoundException.class)
    public ResponseEntity<Object> handleWithdrawalNotFound(WithdrawalNotFoundException e) {
        log.warn("Withdrawal not found: {}", e.getMessage());
        return error(HttpStatus.NOT_FOUND, e.getMessage());
    }

    /**
     * 提现单状态冲突（409）：重复审批、非 PENDING 审批/执行、非 EXECUTED_UNVERIFIED 核对等。
     *
     * <p>2026-12-17 实测发现这类分支此前抛 {@link IllegalStateException}，被兜底吞成
     * 500「Internal error」，运营无法区分「单号状态不对」与「服务故障」。</p>
     *
     * <p><b>刻意只映射 {@link WithdrawalStateException}，而不是所有
     * {@link IllegalStateException}</b>：后者在托管/策略代码里也用于余额行未初始化、
     * 签名审批未完成等基础设施不一致，那些必须继续是 500；一律 409 会让监控误判、
     * 并诱导调用方做无意义重试。</p>
     */
    @ExceptionHandler(WithdrawalStateException.class)
    public ResponseEntity<Object> handleWithdrawalState(WithdrawalStateException e) {
        log.warn("Withdrawal state conflict: {}", e.getMessage());
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    /**
     * 权限不足（403）。
     *
     * <p>2026-12-17 实测发现：方法级 {@code @PreAuthorize} 拒绝后抛出的
     * {@code AuthorizationDeniedException}（继承自 {@link AccessDeniedException}）
     * 被兜底处理器接住，返回 500「Internal error」——客户端无法区分「没权限」和
     * 「服务故障」，BFF/前端也只能按系统错误处理。</p>
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Object> handleAccessDenied(AccessDeniedException e) {
        log.warn("Access denied: {}", e.getMessage());
        return error(HttpStatus.FORBIDDEN, "权限不足：当前身份无权执行该操作");
    }

    /** 兜底（500）：堆栈只进服务端日志。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleGeneric(Exception e) {
        log.error("Unhandled exception in wallet-service", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");
    }
}
