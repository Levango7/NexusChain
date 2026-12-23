package org.nexus.gateway.orchestration.refund;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.KeyedRefundConnector;
import org.nexus.gateway.orchestration.connector.PaymentConnector;
import org.nexus.gateway.orchestration.connector.RefundStatusQuery;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Advances asynchronous connector refunds (PENDING_CONFIRMATION/PENDING_APPROVAL)
 * and stale PROCESSING refunds by polling a connector's optional refund query.
 * Financial state only changes in the
 * short transactions of OrchestratedRefundStateService; a still-pending or
 * unsupported/network-error result never finalizes the refund.
 */
@Component
public class OrchestratedRefundConfirmationReconciler {

    private static final Logger log =
            LoggerFactory.getLogger(OrchestratedRefundConfirmationReconciler.class);

    private final OrchestratedRefundRepository refundRepository;
    private final OrchestratedPaymentRepository paymentRepository;
    private final ConnectorRegistry connectorRegistry;
    private final OrchestratedRefundStateService stateService;

    @Value("${nexus.refund.stale-processing-seconds:300}")
    private long staleProcessingSeconds = 300;

    public OrchestratedRefundConfirmationReconciler(
            OrchestratedRefundRepository refundRepository,
            OrchestratedPaymentRepository paymentRepository,
            ConnectorRegistry connectorRegistry,
            OrchestratedRefundStateService stateService) {
        this.refundRepository = refundRepository;
        this.paymentRepository = paymentRepository;
        this.connectorRegistry = connectorRegistry;
        this.stateService = stateService;
    }

    @Scheduled(fixedDelayString = "${nexus.refund.confirmation-poll-interval-ms:60000}")
    @SchedulerLock(name = "orchestratedRefundConfirmationReconciler",
            lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    public void reconcilePendingConfirmations() {
        for (String status : List.of(
                OrchestratedRefund.STATUS_PENDING_CONFIRMATION,
                OrchestratedRefund.STATUS_PENDING_APPROVAL)) {
            List<OrchestratedRefund> pending = refundRepository
                    .findTop100ByStatusOrderByUpdatedAtAsc(status);
            for (OrchestratedRefund refund : pending) {
                try {
                    reconcileOne(refund);
                } catch (RuntimeException e) {
                    log.warn("Refund confirmation reconcile failed: refundId={}, paymentId={}, status={}, error={}",
                            refund.getId(), refund.getPaymentId(), status, e.getMessage());
                }
            }
        }
        Instant cutoff = Instant.now().minusSeconds(staleProcessingSeconds);
        for (OrchestratedRefund stale : refundRepository
                .findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                        OrchestratedRefund.STATUS_PROCESSING, cutoff)) {
            try {
                reconcileOne(stale);
            } catch (RuntimeException e) {
                log.warn("Stale PROCESSING refund reconcile failed: refundId={}, paymentId={}, error={}",
                        stale.getId(), stale.getPaymentId(), e.getMessage());
            }
        }
    }

    private void reconcileOne(OrchestratedRefund refund) {
        PaymentConnector connector = connectorRegistry.get(refund.getConnectorId()).orElse(null);
        if (!(connector instanceof RefundStatusQuery) && !(connector instanceof KeyedRefundConnector)) {
            log.debug("Connector does not support refund status query; leaving pending: refundId={}, connector={}",
                    refund.getId(), refund.getConnectorId());
            return;
        }
        OrchestratedPayment payment = paymentRepository.findById(refund.getPaymentId()).orElse(null);
        if (payment == null || payment.getConnectorPaymentId() == null
                || payment.getConnectorPaymentId().isBlank()) {
            log.warn("Cannot query pending refund {}: payment connector reference missing", refund.getId());
            return;
        }
        ConnectorRefundResult result;
        if (refund.getAmount() < payment.getAmount()) {
            if (!(connector instanceof KeyedRefundConnector keyed)) {
                log.debug("Connector does not support keyed partial refund query; leaving pending: refundId={}, connector={}",
                        refund.getId(), refund.getConnectorId());
                return;
            }
            result = keyed.queryRefundWithKey(
                    payment.getConnectorPaymentId(), refund.getAmount(), refund.getId());
        } else {
            if (!(connector instanceof RefundStatusQuery query)) {
                log.debug("Connector does not support refund status query; leaving pending: refundId={}, connector={}",
                        refund.getId(), refund.getConnectorId());
                return;
            }
            result = query.queryRefund(payment.getConnectorPaymentId(), refund.getAmount());
        }
        if (result == null || result.isPending()) {
            return; // still processing or unknown; try again next poll
        }
        if (result.isSuccess()) {
            stateService.succeed(refund.getId(), result.getRefundId());
        } else {
            stateService.fail(refund.getId(), result.getErrorMessage());
        }
    }
}
