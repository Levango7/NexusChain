package org.nexus.walletsvc.controller;

import org.nexus.sdk.wallet.WalletTier;
import org.nexus.walletsvc.config.SecurityRoles;
import org.nexus.walletsvc.custody.CustodyAdjustmentService;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * ADJUSTMENT 提案端点（D Phase 2 v1）。
 *
 * <p><b>默认不注册</b>：只有 {@code nexus.custody.adjustment.enabled=true} 时本控制器
 * 才存在；关闭时路径 404，而不是留下一个可探测的休眠资金端点。</p>
 *
 * <p>权限：提案 OPERATOR/ADMIN；查询 ADMIN/OPERATOR；审批/拒绝仅 ADMIN。
 * 提案人不能审批，两个审批人必须不同；第二签达成后由服务自动 POSTED。</p>
 */
@RestController
@RequestMapping("/api/v1/wallet/custody/adjustments")
@ConditionalOnProperty(prefix = "nexus.custody.adjustment", name = "enabled",
        havingValue = "true")
public class CustodyAdjustmentController {

    private final CustodyAdjustmentService adjustmentService;

    public CustodyAdjustmentController(CustodyAdjustmentService adjustmentService) {
        this.adjustmentService = adjustmentService;
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.OPERATOR + "', '" + SecurityRoles.ADMIN + "')")
    @PostMapping
    public CustodyAdjustmentService.View propose(
            @RequestParam("requestId") String requestId,
            @RequestParam("tier") WalletTier tier,
            @RequestParam("amount") BigDecimal amount,
            @RequestParam("reasonCode") CustodyAdjustmentProposalEntity.ReasonCode reasonCode,
            @RequestParam("evidenceRef") String evidenceRef,
            @RequestParam(value = "observedBalance", required = false) BigDecimal observedBalance,
            @RequestParam(value = "blockHeight", required = false) Long blockHeight,
            @RequestParam(value = "snapshotDigest", required = false) String snapshotDigest) {
        return adjustmentService.propose(requestId, tier, amount, reasonCode, evidenceRef,
                observedBalance, blockHeight, snapshotDigest, currentUser());
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/{requestId}")
    public ResponseEntity<CustodyAdjustmentService.View> get(
            @PathVariable("requestId") String requestId) {
        return adjustmentService.get(requestId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping
    public List<CustodyAdjustmentService.View> list(
            @RequestParam(value = "status", required = false)
            CustodyAdjustmentProposalEntity.Status status) {
        return adjustmentService.list(status);
    }

    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/{requestId}/approve")
    public CustodyAdjustmentService.View approve(@PathVariable("requestId") String requestId) {
        return adjustmentService.approve(requestId, currentUser());
    }

    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/{requestId}/reject")
    public CustodyAdjustmentService.View reject(
            @PathVariable("requestId") String requestId,
            @RequestParam(value = "reason", required = false) String reason) {
        return adjustmentService.reject(requestId, currentUser(), reason);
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
