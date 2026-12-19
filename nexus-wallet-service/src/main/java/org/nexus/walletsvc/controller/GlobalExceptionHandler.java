package org.nexus.walletsvc.controller;

import org.nexus.walletsvc.custody.CustodyAdjustmentConflictException;
import org.nexus.walletsvc.custody.CustodyTransferAwaitingApprovalException;
import org.nexus.walletsvc.custody.CustodyTransferUnverifiedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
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
     * 方法安全拒绝（403）：{@code @PreAuthorize} 抛出的 AccessDeniedException
     * 发生在 handler 调用处，此前会落入兜底变成 500「Internal error」。
     * 返回 403 让调用方/监控能区分「没权限」与「服务故障」。
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Object> handleAccessDenied(AccessDeniedException e) {
        log.warn("Access denied: {}", e.getMessage());
        return error(HttpStatus.FORBIDDEN, "Forbidden");
    }

    /**
     * 托管归集「结果不明/可能已广播」（409）：调用方必须按同一 requestId 查询，
     * 绝不能换新 ID 重试。此前落入兜底 500，调用方只看得到 Internal error。
     */
    @ExceptionHandler(CustodyTransferUnverifiedException.class)
    public ResponseEntity<Object> handleCustodyUnverified(CustodyTransferUnverifiedException e) {
        log.error("Custody transfer outcome unverified: requestKey={}, approvalId={}",
                e.getRequestKey(), e.getApprovalId());
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", "UNVERIFIED");
        payload.put("requestId", e.getRequestKey());
        payload.put("approvalId", e.getApprovalId());
        payload.put("error", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(payload);
    }

    /**
     * 托管归集「等待签名审批」（409）：钱未出但审批仍 OPEN，批准后会执行；
     * 调用方不得换新 requestId 重试。
     */
    @ExceptionHandler(CustodyTransferAwaitingApprovalException.class)
    public ResponseEntity<Object> handleCustodyAwaitingApproval(
            CustodyTransferAwaitingApprovalException e) {
        log.error("Custody transfer awaiting approval: requestKey={}, approvalId={}",
                e.getRequestKey(), e.getApprovalId());
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", "AWAITING_APPROVAL");
        payload.put("requestId", e.getRequestKey());
        payload.put("approvalId", e.getApprovalId());
        payload.put("error", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(payload);
    }

    /**
     * ADJUSTMENT 业务冲突（409）：提案已拒绝/过期、限额命中、自批等。
     * 这些是调用方可处理的业务状态，不是 500 服务故障。
     */
    @ExceptionHandler(CustodyAdjustmentConflictException.class)
    public ResponseEntity<Object> handleAdjustmentConflict(
            CustodyAdjustmentConflictException e) {
        log.warn("Custody adjustment conflict: {}", e.getMessage());
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", "ADJUSTMENT_CONFLICT");
        payload.put("error", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(payload);
    }

    /** 并发改单（409）：调用方应重新读取后决定，不要盲目重试。 */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<Object> handleOptimisticLock(OptimisticLockingFailureException e) {
        log.warn("Concurrent modification: {}", e.getMessage());
        return error(HttpStatus.CONFLICT, "resource changed concurrently; reload and retry");
    }

    /** 唯一键/数据完整性冲突（409）：并发重复 requestId 等。 */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Object> handleDataIntegrity(DataIntegrityViolationException e) {
        log.warn("Data integrity conflict: {}", e.getMostSpecificCause().getMessage());
        return error(HttpStatus.CONFLICT, "data conflict; retry with the same requestId");
    }

    /** 兜底（500）：堆栈只进服务端日志。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleGeneric(Exception e) {
        log.error("Unhandled exception in wallet-service", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");
    }
}
