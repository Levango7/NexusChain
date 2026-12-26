package org.nexus.gateway.orchestration.refund;

import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.KeyedRefundConnector;
import org.nexus.gateway.orchestration.connector.PaymentConnector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates a durable full or keyed partial refund: short claim transaction
 * -> connector refund outside any DB transaction -> short finalize transaction.
 */
@Service
public class OrchestratedRefundService {

    private static final Logger log = LoggerFactory.getLogger(OrchestratedRefundService.class);

    private final OrchestratedRefundStateService stateService;
    private final ConnectorRegistry connectorRegistry;

    public OrchestratedRefundService(OrchestratedRefundStateService stateService,
                                     ConnectorRegistry connectorRegistry) {
        this.stateService = stateService;
        this.connectorRegistry = connectorRegistry;
    }

    public OrchestratedRefund refund(Long merchantId, String paymentId, long amount, String requestId) {
        OrchestratedRefundStateService.Claim claim =
                stateService.claim(merchantId, paymentId, amount, requestId);
        if (!claim.created()) {
            // Same request_id retry: a PROCESSING row belongs to an attempt that
            // may already have called the connector; never call it a second time.
            return claim.refund();
        }
        OrchestratedRefund refund = claim.refund();
        try {
            PaymentConnector connector = connectorRegistry.get(refund.getConnectorId()).orElse(null);
            if (connector == null) {
                return stateService.fail(refund.getId(), "connector not found: " + refund.getConnectorId());
            }
            ConnectorRefundResult result;
            if (refund.getAmount() < claim.paymentAmount()) {
                if (!(connector instanceof KeyedRefundConnector keyed)) {
                    return stateService.fail(refund.getId(),
                            "partial refund not supported by connector: " + connector.getId());
                }
                result = keyed.refundWithKey(
                        claim.connectorPaymentId(), refund.getAmount(), refund.getId());
            } else {
                result = connector.refund(claim.connectorPaymentId(), refund.getAmount());
            }
            if (result == null) {
                return stateService.fail(refund.getId(), "connector returned empty refund result");
            }
            if (result.isSuccess()) {
                return stateService.succeed(refund.getId(), result.getRefundId());
            }
            if (result.isPending()) {
                if (result.getApprovalId() != null && !result.getApprovalId().isBlank()) {
                    return stateService.pendingApproval(
                            refund.getId(), result.getRefundId(), result.getApprovalId());
                }
                return stateService.pendingConfirmation(refund.getId(), result.getRefundId());
            }
            return stateService.fail(refund.getId(), result.getErrorMessage());
        } catch (RuntimeException e) {
            log.warn("Refund connector call failed for refund {} payment {}: {}",
                    refund.getId(), paymentId, e.getMessage());
            try {
                return stateService.fail(refund.getId(), "connector refund error: " + e.getMessage());
            } catch (RuntimeException stateError) {
                e.addSuppressed(stateError);
                throw e;
            }
        }
    }

}
