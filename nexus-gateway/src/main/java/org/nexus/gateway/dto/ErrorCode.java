package org.nexus.gateway.dto;

/**
 * Unified error code enumeration for the NexusChain Gateway.
 * 0 = success, 4xxxx = client error, 5xxxx = server error.
 */
public enum ErrorCode {

    SUCCESS(0, "success"),

    // 400xx - Bad Request
    BAD_REQUEST(40000, "Bad request"),
    INVALID_PARAMS(40001, "Invalid parameters"),
    ORDER_NOT_FOUND(40400, "Order not found"),
    MERCHANT_NOT_FOUND(40401, "Merchant not found"),

    // 401xx - Authentication
    MISSING_API_KEY(40100, "Missing API key"),
    INVALID_API_KEY(40101, "Invalid or revoked API key"),

    // 403xx - Authorization
    MERCHANT_NOT_VERIFIED(40300, "Merchant not verified"),
    // 2026-09-11 质量审查 B7：方法安全层（@PreAuthorize）拒绝的业务码——
    // 原实现 403 HTTP 配 BAD_REQUEST(40000)，业务码与 HTTP 状态错位。
    ACCESS_DENIED(40301, "Access denied"),

    // 403xx - Risk / Compliance rejection
    RISK_REJECTED(40310, "Payment rejected by risk control"),
    COMPLIANCE_REJECTED(40311, "Payment rejected by compliance screening"),

    // 403xx - Ownership (P0-4 IDOR hardening)
    RESOURCE_NOT_OWNED(40320, "Resource does not belong to the authenticated merchant"),

    // 403xx - Refund approval separation of duties (R1)
    SELF_APPROVAL_FORBIDDEN(40330, "Self-approval is forbidden for refunds"),

    // 409xx - Conflict / State
    ILLEGAL_STATE_TRANSITION(40900, "Illegal state transition"),
    ORDER_ALREADY_PAID(40901, "Order already paid"),
    ORDER_EXPIRED(40902, "Order expired"),

    // 429xx - Rate Limit
    RATE_LIMIT_EXCEEDED(42900, "Rate limit exceeded"),

    // 500xx - Server Error
    INTERNAL_ERROR(50000, "Internal server error"),
    CHAIN_NODE_UNAVAILABLE(50200, "Chain node unavailable"),
    WALLET_SERVICE_UNAVAILABLE(50201, "Wallet service unavailable"),
    SIGNING_SERVICE_UNAVAILABLE(50202, "Signing service unavailable");

    private final int code;
    private final String message;

    ErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    public int getCode() { return code; }
    public String getMessage() { return message; }
}