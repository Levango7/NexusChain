package org.nexus.gateway.recovery;

import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;

/**
 * Explicit ADMIN resolution for a full refund stuck in PENDING_APPROVAL or
 * PENDING_CONFIRMATION (e.g. missing signing link / connector without status query).
 * It never calls a connector; the operator confirms the external fact and reason.
 * SUCCEEDED uses the normal state service so payment becomes REFUNDED atomically;
 * FAILED leaves the payment SUCCEEDED, allowing a new refund request.
 */
@Service
public class ManualRefundRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(ManualRefundRecoveryService.class);
    public static final String ACTION_SUCCEEDED = "SUCCEEDED";
    public static final String ACTION_FAILED = "FAILED";

    private final OrchestratedRefundRepository refundRepository;
    private final OrchestratedRefundStateService stateService;

    public ManualRefundRecoveryService(OrchestratedRefundRepository refundRepository,
                                       OrchestratedRefundStateService stateService) {
        this.refundRepository = refundRepository;
        this.stateService = stateService;
    }

    @Transactional
    public OrchestratedRefund resolve(String refundId, String action, String connectorRefundId,
                                      String reason, Boolean confirmed, String actor) {
        if (refundId == null || refundId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "refundId is required");
        }
        if (!Boolean.TRUE.equals(confirmed)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "confirmed=true is required");
        }
        if (reason == null || reason.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reason is required");
        }
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!ACTION_SUCCEEDED.equals(normalizedAction) && !ACTION_FAILED.equals(normalizedAction)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "action must be SUCCEEDED or FAILED");
        }

        OrchestratedRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "refund not found"));
        if (!OrchestratedRefund.STATUS_PENDING_APPROVAL.equals(refund.getStatus())
                && !OrchestratedRefund.STATUS_PENDING_CONFIRMATION.equals(refund.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "only PENDING_APPROVAL/PENDING_CONFIRMATION refunds can be manually resolved; status="
                            + refund.getStatus());
        }

        if (ACTION_FAILED.equals(normalizedAction)) {
            log.warn("MANUAL refund recovery FAILED: refundId={}, actor={}, reason={}",
                    refundId, actor, reason);
            return stateService.fail(refundId, "manual: " + reason);
        }

        String effectiveConnectorRefundId = connectorRefundId != null && !connectorRefundId.isBlank()
                ? connectorRefundId.trim() : refund.getConnectorRefundId();
        log.warn("MANUAL refund recovery SUCCEEDED: refundId={}, actor={}, reason={}, connectorRefundId={}",
                refundId, actor, reason, effectiveConnectorRefundId);
        return stateService.succeed(refundId, effectiveConnectorRefundId);
    }
}
