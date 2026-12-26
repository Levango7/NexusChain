package org.nexus.gateway.recovery;

import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutbox;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.refund.LegacyRefundMigrationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** ADMIN-only explicit recovery actions for clearing orders stuck in PROCESSING. */
@RestController
@RequestMapping("/api/v1/recovery-admin")
@PreAuthorize("hasRole('ADMIN')")
public class RecoveryAdminController {

    private final ManualClearingRecoveryService service;
    private final PaymentCompletionOutboxService outboxService;
    private final ManualRefundRecoveryService refundService;
    private final RecoveryDiagnosticsService diagnosticsService;
    private final LegacyRefundDrainService legacyRefundDrainService;
    private final LegacyRefundMigrationService legacyRefundMigrationService;

    public RecoveryAdminController(ManualClearingRecoveryService service,
                                   PaymentCompletionOutboxService outboxService,
                                   ManualRefundRecoveryService refundService,
                                   RecoveryDiagnosticsService diagnosticsService,
                                   LegacyRefundDrainService legacyRefundDrainService,
                                   LegacyRefundMigrationService legacyRefundMigrationService) {
        this.service = service;
        this.outboxService = outboxService;
        this.refundService = refundService;
        this.diagnosticsService = diagnosticsService;
        this.legacyRefundDrainService = legacyRefundDrainService;
        this.legacyRefundMigrationService = legacyRefundMigrationService;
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

    public record OutboxReplayRequest(String reason, Boolean confirmed) {}

    @GetMapping("/summary")
    public ResponseEntity<RecoveryDiagnosticsService.Counts> summary() {
        return ResponseEntity.ok(diagnosticsService.counts());
    }

    @GetMapping("/legacy-refunds/summary")
    public ResponseEntity<Map<String, Long>> legacyRefundSummary() {
        return ResponseEntity.ok(legacyRefundDrainService.summary());
    }

    @GetMapping("/legacy-refunds/outstanding")
    public ResponseEntity<List<Map<String, Object>>> legacyRefundOutstanding() {
        return ResponseEntity.ok(legacyRefundDrainService.outstanding());
    }

    public record LegacyRefundLinkRequest(LegacyRefundMigrationService.MigrationType migrationType,
                                          String orchestratedPaymentId, String orchestratedRefundId,
                                          String note, Boolean confirmed) {}

    @PostMapping("/legacy-refunds/{legacyRefundId}/link")
    public ResponseEntity<Map<String, Object>> linkLegacyRefund(
            @PathVariable Long legacyRefundId,
            @RequestBody LegacyRefundLinkRequest request,
            Authentication authentication) {
        if (request.confirmed() == null || !request.confirmed()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "confirmed=true is required to link a legacy refund");
        }
        return ResponseEntity.ok(legacyRefundMigrationService.link(
                legacyRefundId, request.migrationType(), request.orchestratedPaymentId(),
                request.orchestratedRefundId(), request.note(),
                authentication != null ? authentication.getName() : "unknown"));
    }

    @GetMapping("/legacy-refunds/migrations/summary")
    public ResponseEntity<Map<String, Object>> legacyRefundMigrationSummary() {
        return ResponseEntity.ok(legacyRefundMigrationService.summary());
    }

    @GetMapping("/legacy-refunds/migrations")
    public ResponseEntity<List<Map<String, Object>>> legacyRefundMigrations() {
        return ResponseEntity.ok(legacyRefundMigrationService.list());
    }

    @GetMapping("/refunds/pending")
    public ResponseEntity<List<Map<String, Object>>> pendingRefunds() {
        return ResponseEntity.ok(diagnosticsService.pendingRefunds());
    }

    @GetMapping("/clearing/processing")
    public ResponseEntity<List<Map<String, Object>>> processingClearing() {
        return ResponseEntity.ok(diagnosticsService.processingClearing());
    }

    public record RefundRecoveryRequest(String action, String connectorRefundId,
                                        String reason, Boolean confirmed) {}

    @PostMapping("/refunds/{refundId}/resolve")
    public ResponseEntity<Map<String, Object>> resolveRefund(
            @PathVariable String refundId,
            @RequestBody RefundRecoveryRequest request,
            Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "request body is required");
        }
        OrchestratedRefund refund = refundService.resolve(
                refundId,
                request.action(),
                request.connectorRefundId(),
                request.reason(),
                request.confirmed(),
                authentication != null ? authentication.getName() : "unknown");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", refund.getId());
        body.put("paymentId", refund.getPaymentId());
        body.put("status", refund.getStatus());
        body.put("connectorRefundId", refund.getConnectorRefundId());
        body.put("approvalId", refund.getApprovalId());
        body.put("errorMessage", refund.getErrorMessage());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/outbox/completion/failed")
    public ResponseEntity<List<Map<String, Object>>> failedOutbox() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (PaymentCompletionOutbox row : outboxService.listFailed()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", row.getId());
            body.put("paymentId", row.getPaymentId());
            body.put("eventType", row.getEventType());
            body.put("status", row.getStatus());
            body.put("attempts", row.getAttempts());
            body.put("lastError", row.getLastError());
            body.put("createdAt", row.getCreatedAt());
            body.put("nextAttemptAt", row.getNextAttemptAt());
            body.put("sentAt", row.getSentAt());
            rows.add(body);
        }
        return ResponseEntity.ok(rows);
    }

    @PostMapping("/outbox/completion/{id}/replay")
    public ResponseEntity<Map<String, Object>> replayCompletionOutbox(
            @PathVariable Long id,
            @RequestBody OutboxReplayRequest request,
            Authentication authentication) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())
                || request.reason() == null || request.reason().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "confirmed=true and a non-blank reason are required");
        }
        PaymentCompletionOutbox row = outboxService.replayFailed(
                id, request.reason(), authentication != null ? authentication.getName() : "unknown");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", row.getId());
        body.put("paymentId", row.getPaymentId());
        body.put("status", row.getStatus());
        body.put("attempts", row.getAttempts());
        body.put("nextAttemptAt", row.getNextAttemptAt());
        return ResponseEntity.ok(body);
    }
}
