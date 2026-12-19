package org.nexus.gateway.dto;

/**
 * 自审批拦截：审批人等于退款单归属商户时抛出（职责分离，R1）。
 *
 * <p>由 {@code GlobalExceptionHandler} 映射为 HTTP 403 / {@code code=40330}。</p>
 *
 * <p>放在 {@code dto} 叶子包：异常本身无依赖，需同时被 {@code config} 与
 * {@code refund} 引用，放在任一业务包都会形成包循环（ArchUnit layer_dependencies）。</p>
 */
public class SelfApprovalForbiddenException extends RuntimeException {

    public SelfApprovalForbiddenException(String message) {
        super(message);
    }
}