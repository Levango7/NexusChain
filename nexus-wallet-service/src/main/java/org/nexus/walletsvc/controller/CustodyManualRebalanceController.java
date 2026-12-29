package org.nexus.walletsvc.controller;

import org.nexus.walletsvc.config.SecurityRoles;
import org.nexus.walletsvc.custody.CustodyManualRebalanceService;
import org.nexus.walletsvc.entity.CustodyManualRebalanceEntity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * 人工 cold→hot 调拨端点（2026-12-29）。
 *
 * <p><b>默认不注册</b>：只有 {@code nexus.custody.manual-rebalance.enabled=true}
 * 时本控制器才存在；关闭时路径 404，不留下休眠资金端点。</p>
 *
 * <p>流程：OPERATOR/ADMIN 提案 → 两名不同 ADMIN 各自批准 → 线下完成冷签名/转账
 * 并取得真实 txHash → OPERATOR/ADMIN 回填 txHash 与证据确认 → 账本写两腿
 * REBALANCE 分录。系统不自动发起冷签名或广播，也不会在双签后自动过账。</p>
 *
 * <p>权限：提案/查询/确认 OPERATOR/ADMIN；审批/拒绝仅 ADMIN。金额与证据等资金参数
 * 必须放 body：api-gateway 的 HMAC 只覆盖 method+path+body，query 不在签名内。</p>
 */
@RestController
@RequestMapping("/api/v1/wallet/custody/manual-rebalances")
@ConditionalOnProperty(prefix = "nexus.custody.manual-rebalance", name = "enabled",
        havingValue = "true")
public class CustodyManualRebalanceController {

    private final CustodyManualRebalanceService service;

    public CustodyManualRebalanceController(CustodyManualRebalanceService service) {
        this.service = service;
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.OPERATOR + "', '" + SecurityRoles.ADMIN + "')")
    @PostMapping
    public CustodyManualRebalanceService.View propose(@RequestBody ProposeRequest request) {
        return service.propose(request.requestId(), request.amount(), request.reason(),
                currentUser());
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.OPERATOR + "', '" + SecurityRoles.ADMIN + "')")
    @GetMapping("/{requestId}")
    public ResponseEntity<CustodyManualRebalanceService.View> get(
            @PathVariable("requestId") String requestId) {
        return service.get(requestId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.OPERATOR + "', '" + SecurityRoles.ADMIN + "')")
    @GetMapping
    public List<CustodyManualRebalanceService.View> list(
            @RequestParam(value = "status", required = false)
            CustodyManualRebalanceEntity.Status status) {
        return service.list(status);
    }

    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/{requestId}/approve")
    public CustodyManualRebalanceService.View approve(
            @PathVariable("requestId") String requestId) {
        return service.approve(requestId, currentUser());
    }

    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/{requestId}/reject")
    public CustodyManualRebalanceService.View reject(
            @PathVariable("requestId") String requestId,
            @RequestBody(required = false) RejectRequest request) {
        return service.reject(requestId, currentUser(),
                request == null ? null : request.reason());
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.OPERATOR + "', '" + SecurityRoles.ADMIN + "')")
    @PostMapping("/{requestId}/confirm")
    public CustodyManualRebalanceService.View confirm(
            @PathVariable("requestId") String requestId,
            @RequestBody ConfirmRequest request) {
        return service.confirm(requestId, request.txHash(), request.evidenceRef(),
                currentUser());
    }

    public record ProposeRequest(String requestId, BigDecimal amount, String reason) {
    }

    public record ConfirmRequest(String txHash, String evidenceRef) {
    }

    public record RejectRequest(String reason) {
    }

    private static String currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new IllegalStateException("authenticated principal is required");
        }
        return authentication.getName();
    }
}
