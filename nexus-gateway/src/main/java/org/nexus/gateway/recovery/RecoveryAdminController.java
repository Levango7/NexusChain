package org.nexus.gateway.recovery;

import org.nexus.settlement.clearing.ClearingOrder;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** ADMIN-only explicit recovery actions for clearing orders stuck in PROCESSING. */
@RestController
@RequestMapping("/api/v1/recovery-admin")
@PreAuthorize("hasRole('ADMIN')")
public class RecoveryAdminController {

    private final ManualClearingRecoveryService service;

    public RecoveryAdminController(ManualClearingRecoveryService service) {
        this.service = service;
    }

    public record ClearingRecoveryRequest(String action, String txHash, String reason, Boolean confirmed) {}

    @PostMapping("/clearing/{orderId}/resolve")
    public ResponseEntity<Map<String, Object>> resolve(
            @PathVariable String orderId,
            @RequestBody ClearingRecoveryRequest request,
            Authentication authentication) {
        ClearingOrder order = service.resolve(
                orderId,
                request.action(),
                request.txHash(),
                request.reason(),
                request.confirmed(),
                authentication != null ? authentication.getName() : "unknown");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderId", order.getOrderId());
        body.put("status", order.getStatus().name());
        body.put("settlementTxHash", order.getSettlementTxHash());
        return ResponseEntity.ok(body);
    }
}
