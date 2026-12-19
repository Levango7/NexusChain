package org.nexus.signing.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

/**
 * signing-service 全局异常处理器（2026-09-11 质量审查 B2a）。
 *
 * <p>背景：全模块此前零 @RestControllerAdvice——业务异常直接冒给 Spring 默认
 * 处理，返回 {timestamp,status,error,path} 形状与本模块既有的
 * {statusCode,message,data} 业务响应格式割裂；参数非法抛
 * IllegalArgumentException 会变 500（应为 400）。</p>
 *
 * <p>兼容性设计（不破坏既有契约）：错误响应沿用本模块既有业务形状
 * {@code {"statusCode":…,"message":"…","data":""}}；但参数类错误按 HTTP 语义
 * 纠正为 400/405/500 状态码。新调用方可同时依赖 HTTP 状态码与业务码两层判定。</p>
 *
 * <p><b>失败码分工（2026-10-31）</b>：业务失败沿用 {@link #BIZ_FAIL}（5000，
 * TxController 在<b>广播之前</b>判定并返回，语义为「确定未动账」）；
 * 未处理异常兜底改用 {@link #BIZ_INTERNAL_ERROR}（5002）——兜底处理器不知道
 * 异常发生在广播之前还是之后，与 5000 同码会让调用方把「可能已广播」误判成
 * 「确定未动账」。消费方须把 5002 视为结果不明（fail-closed），不得重放。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 业务失败码：与 TxController 既有 fail() 约定一致（广播前判定，确定未动账）。 */
    private static final int BIZ_FAIL = 5000;
    /**
     * 服务端未处理异常业务码（HTTP 500）：语义为<b>结果不可判定</b>。
     * 兜底处理器不知道异常发生在广播之前还是之后，因此不得复用 5000
     * （=「确定未动账」），否则调用方会把可能已上链的交易当失败重放。
     */
    static final int BIZ_INTERNAL_ERROR = 5002;
    /** 参数错误业务码：4xxx 段（400 语义），避免与 5000 业务失败混淆。 */
    private static final int BIZ_BAD_REQUEST = 4000;
    /** 鉴权拒绝业务码：403 语义（角色不足 / 审批白名单外）。 */
    private static final int BIZ_FORBIDDEN = 4030;

    private static ResponseEntity<Object> body(HttpStatus status, int bizCode, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("statusCode", bizCode);
        payload.put("message", message);
        payload.put("data", "");
        return ResponseEntity.status(status).body(payload);
    }

    /** 参数缺失（400）：此前落入 Exception 兜底被报 500。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Object> handleMissingParam(MissingServletRequestParameterException e) {
        log.warn("Missing request parameter: {}", e.getParameterName());
        return body(HttpStatus.BAD_REQUEST, BIZ_BAD_REQUEST, "Missing parameter: " + e.getParameterName());
    }

    /** 请求体校验失败（400）。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleValidation(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().isEmpty()
                ? "Validation failed"
                : e.getBindingResult().getFieldErrors().get(0).getField() + ": "
                  + e.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        log.warn("Validation failed: {}", msg);
        return body(HttpStatus.BAD_REQUEST, BIZ_BAD_REQUEST, msg);
    }

    /** 参数非法（400）：TxController 各端点用 IllegalArgumentException 表达参数错。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> handleIllegalArg(IllegalArgumentException e) {
        log.warn("Illegal argument: {}", e.getMessage());
        return body(HttpStatus.BAD_REQUEST, BIZ_BAD_REQUEST, e.getMessage());
    }

    /**
     * MPC 协议/业务规则拒绝（2026-10-09 入口层配套）：{@code MpcProtocolException}
     * 此前落入 Exception 兜底被报 500 "Internal error"，丢掉 reason（未知钱包、
     * 审批法定数未达、地址不在白名单、会话状态非法、超时等）——客户端拿不到可判定
     * 的失败语义。现按 reason 映射：ILLEGAL_ARGUMENT→400、TIMEOUT→504、
     * 其余（QUORUM_NOT_REACHED/ILLEGAL_STATE/INVALID_SHARE/…）→409（不自动重试）。
     */
    @ExceptionHandler(org.nexus.signing.mpc.MpcProtocolException.class)
    public ResponseEntity<Object> handleMpcProtocol(org.nexus.signing.mpc.MpcProtocolException e) {
        HttpStatus status = switch (e.getReason()) {
            case ILLEGAL_ARGUMENT -> HttpStatus.BAD_REQUEST;
            case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            default -> HttpStatus.CONFLICT;
        };
        log.warn("MPC protocol rejection ({}): {}", e.getReason(), e.getMessage());
        return body(status, BIZ_FAIL, "MPC " + e.getReason() + ": " + e.getMessage());
    }

    /**
     * 方法级鉴权拒绝（403）——必须排在 {@link #handleGeneric} 之前。
     *
     * <p>{@code @PreAuthorize} 抛出的 {@code AuthorizationDeniedException}（继承
     * {@code AccessDeniedException}）发生在 handler 方法调用处，会被 DispatcherServlet
     * 交给本 advice，而不是交给 Spring Security 的过滤器链。此前它落入
     * {@code @ExceptionHandler(Exception.class)} 兜底，于是"角色不够"对外表现为
     * <b>HTTP 500 + {@code Internal error}</b>：调用方无法区分"你没权限"和"服务坏了"，
     * 运维按 5xx 起告警，而鉴权拒绝是正常业务事件、不是服务端故障。</p>
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<Object> handleAccessDenied(
            org.springframework.security.access.AccessDeniedException e) {
        log.warn("Access denied by method security: {}", e.getMessage());
        return body(HttpStatus.FORBIDDEN, BIZ_FORBIDDEN, "Forbidden");
    }

    /**
     * 兜底（500）：完整堆栈进服务端日志，响应只留摘要（不泄漏内部细节）。
     *
     * <p>业务码必须是 {@link #BIZ_INTERNAL_ERROR}（5002）而不是 5000——后者是
     * TxController 在广播前给出的「确定未动账」；兜底异常的动账状态未知。</p>
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleGeneric(Exception e) {
        log.error("Unhandled exception in signing-service", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, BIZ_INTERNAL_ERROR, "Internal error");
    }
}
