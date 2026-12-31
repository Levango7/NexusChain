package org.nexus.gateway.orchestration.refund;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Optional refund sub-ledger posting for successfully refunded payments whose
 * clearing order is already SETTLED and has booked settlement ledger entries.
 *
 * <p><b>Default off</b> ({@code nexus.refund-ledger.enabled=false}). The
 * recommended accounting policy still needs finance sign-off; see
 * {@code docs/decision-refund-unification-and-ledger-2026-12-22.md}. When
 * enabled, every line uses a refund-unique reference
 * {@code clearingOrderId:REFUND:<refundId>} so it never looks like the existing
 * whole-order {@code clearingOrderId:REV} reversal. The marker is idempotent:
 * a crash after the ledger post but before saving POSTED is repaired on retry
 * by checking the existing {@code :REV} entries.</p>
 */
@Service
public class RefundLedgerPostingService {

    private static final Logger log = LoggerFactory.getLogger(RefundLedgerPostingService.class);

    private final OrchestratedRefundRepository refundRepository;
    private final ClearingOrderRepository clearingOrderRepository;
    private final Ledger ledger;

    @Value("${nexus.refund-ledger.enabled:false}")
    private boolean enabled;

    public RefundLedgerPostingService(OrchestratedRefundRepository refundRepository,
                                      ClearingOrderRepository clearingOrderRepository,
                                      Ledger ledger) {
        this.refundRepository = refundRepository;
        this.clearingOrderRepository = clearingOrderRepository;
        this.ledger = ledger;
    }

    @Scheduled(fixedDelayString = "${nexus.refund-ledger.interval-ms:60000}")
    @SchedulerLock(name = "refundLedgerPosting", lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    public void postPending() {
        if (!enabled) {
            return;
        }
        List<OrchestratedRefund> pending = refundRepository
                .findTop100ByStatusAndLedgerPostingStateIsNullOrderByUpdatedAtAsc(
                        OrchestratedRefund.STATUS_SUCCEEDED);
        for (OrchestratedRefund refund : pending) {
            try {
                postIfPossible(refund);
            } catch (RuntimeException e) {
                log.warn("Refund ledger posting failed: refundId={}, error={}",
                        refund.getId(), e.getMessage());
            }
        }
    }

    /**
     * Attempt to post one SUCCEEDED refund. Returns true only when a POSTED
     * marker is now persisted (including the idempotent already-posted case).
     */
    public boolean postIfPossible(OrchestratedRefund refund) {
        if (!enabled || refund == null
                || !OrchestratedRefund.STATUS_SUCCEEDED.equals(refund.getStatus())
                || refund.getLedgerPostingState() != null) {
            return false;
        }
        if (refund.getId() == null || refund.getMerchantId() == null
                || refund.getPaymentId() == null || refund.getAmount() <= 0) {
            return false;
        }
        ClearingOrder order = clearingOrderRepository
                .findFirstByOrchestrationPaymentIdOrderByCreatedAtDesc(refund.getPaymentId())
                .orElse(null);
        if (order == null) {
            order = clearingOrderRepository
                    .findFirstByPaymentIdAndOrchestrationPaymentIdIsNullOrderByCreatedAtDesc(
                            (long) refund.getPaymentId().hashCode())
                    .orElse(null);
        }
        if (order == null) {
            return false;
        }
        if (order.getStatus() == ClearingOrder.OrderStatus.FAILED) {
            mark(refund, OrchestratedRefund.LEDGER_NOT_APPLICABLE);
            return false;
        }
        if (order.getStatus() != ClearingOrder.OrderStatus.SETTLED
                || !ledger.hasSettlementEntries(order.getOrderId())) {
            return false;
        }
        String reference = order.getOrderId() + ":REFUND:" + refund.getId();
        if (!ledger.hasSettlementEntries(reference + ":REV")) {
            ledger.reverseSettlement(String.valueOf(refund.getMerchantId()),
                    BigDecimal.valueOf(refund.getAmount()), reference);
        }
        mark(refund, OrchestratedRefund.LEDGER_POSTED);
        log.info("Posted refund ledger reversal: refundId={}, merchantId={}, orderId={}, amount={}",
                refund.getId(), refund.getMerchantId(), order.getOrderId(), refund.getAmount());
        return true;
    }

    private void mark(OrchestratedRefund refund, String state) {
        refund.setLedgerPostingState(state);
        refund.setUpdatedAt(Instant.now());
        refundRepository.save(refund);
    }
}
