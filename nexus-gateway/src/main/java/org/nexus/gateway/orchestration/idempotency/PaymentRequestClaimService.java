package org.nexus.gateway.orchestration.idempotency;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * DB-level pre-channel reservation used alongside the Redis idempotency cache.
 * If Redis is flushed or both requests lose their cache entry, the unique
 * (merchant_id, request_id) claim still elects exactly one caller; the other
 * either receives the committed payment or gets an in-flight 409.
 */
@Service
public class PaymentRequestClaimService {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestClaimService.class);

    public record Acquisition(boolean acquired, String existingPaymentId) {
        public static Acquisition granted() {
            return new Acquisition(true, null);
        }

        public static Acquisition existing(String paymentId) {
            return new Acquisition(false, paymentId);
        }

        public static Acquisition inFlight() {
            return new Acquisition(false, null);
        }
    }

    private final PaymentRequestClaimRepository claimRepository;
    private final OrchestratedPaymentRepository paymentRepository;

    @Value("${nexus.idempotency.db-claim-ttl-seconds:1200}")
    private long claimTtlSeconds = 1200;

    public PaymentRequestClaimService(PaymentRequestClaimRepository claimRepository,
                                      OrchestratedPaymentRepository paymentRepository) {
        this.claimRepository = claimRepository;
        this.paymentRepository = paymentRepository;
    }

    @Transactional
    public Acquisition tryAcquire(Long merchantId, String requestId, String paymentId) {
        LocalDateTime now = LocalDateTime.now();
        if (claimRepository.insertIgnore(merchantId, requestId, paymentId,
                now, now.plusSeconds(claimTtlSeconds)) == 1) {
            return Acquisition.granted();
        }

        PaymentRequestClaim existing = claimRepository
                .findByMerchantIdAndRequestId(merchantId, requestId).orElse(null);
        if (existing == null) {
            // The row was deleted between insert-ignore and select (release/expiry).
            if (claimRepository.insertIgnore(merchantId, requestId, paymentId,
                    now, now.plusSeconds(claimTtlSeconds)) == 1) {
                return Acquisition.granted();
            }
            return Acquisition.inFlight();
        }

        Acquisition committed = findCommittedPayment(merchantId, requestId, existing.getPaymentId());
        if (committed != null) {
            return committed;
        }

        if (existing.getExpiresAt() != null && existing.getExpiresAt().isBefore(now)) {
            // A crashed creator leaves an uncommitted claim. Reclaim only after the
            // long TTL, conditional on the exact old payment id so a newer winner
            // cannot be deleted.
            int deleted = claimRepository.deleteOwned(merchantId, requestId, existing.getPaymentId());
            if (deleted > 0) {
                LocalDateTime retryNow = LocalDateTime.now();
                if (claimRepository.insertIgnore(merchantId, requestId, paymentId,
                        retryNow, retryNow.plusSeconds(claimTtlSeconds)) == 1) {
                    return Acquisition.granted();
                }
                PaymentRequestClaim raced = claimRepository
                        .findByMerchantIdAndRequestId(merchantId, requestId).orElse(null);
                if (raced != null) {
                    Acquisition racedCommitted =
                            findCommittedPayment(merchantId, requestId, raced.getPaymentId());
                    if (racedCommitted != null) {
                        return racedCommitted;
                    }
                }
            }
        }
        return Acquisition.inFlight();
    }

    private Acquisition findCommittedPayment(Long merchantId, String requestId, String claimPaymentId) {
        if (claimPaymentId != null) {
            OrchestratedPayment payment = paymentRepository.findById(claimPaymentId).orElse(null);
            if (payment != null) {
                return Acquisition.existing(payment.getId());
            }
        }
        return paymentRepository.findByMerchantIdAndRequestId(merchantId, requestId)
                .map(p -> Acquisition.existing(p.getId()))
                .orElse(null);
    }

    /**
     * Release only our uncommitted claim. If a payment row already exists the
     * claim is retained as evidence and as the replay pointer.
     */
    @Transactional
    public void release(Long merchantId, String requestId, String paymentId) {
        if (paymentId != null && paymentRepository.findById(paymentId).isPresent()) {
            return;
        }
        if (paymentRepository.findByMerchantIdAndRequestId(merchantId, requestId).isPresent()) {
            return;
        }
        claimRepository.deleteOwned(merchantId, requestId, paymentId);
    }

    /**
     * Housekeeping for expired claims whose creator neither committed a payment
     * nor released. It never deletes a claim pointing at an existing payment or
     * a merchant+request payment mapping. Deletes are conditional on the exact
     * expired paymentId, so a newer winner cannot be removed.
     */
    @Scheduled(fixedDelayString = "${nexus.idempotency.claim-cleanup-interval-ms:600000}")
    @SchedulerLock(name = "paymentRequestClaimCleanup", lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    @Transactional
    public Integer purgeExpiredOrphanClaims() {
        LocalDateTime now = LocalDateTime.now();
        List<PaymentRequestClaim> expired = claimRepository
                .findTop100ByExpiresAtBeforeOrderByIdAsc(now);
        int removed = 0;
        for (PaymentRequestClaim claim : expired) {
            if (claim.getPaymentId() != null
                    && paymentRepository.findById(claim.getPaymentId()).isPresent()) {
                continue;
            }
            if (paymentRepository.findByMerchantIdAndRequestId(
                    claim.getMerchantId(), claim.getRequestId()).isPresent()) {
                continue;
            }
            removed += claimRepository.deleteOwned(
                    claim.getMerchantId(), claim.getRequestId(), claim.getPaymentId());
        }
        if (removed > 0) {
            log.info("Purged {} expired orphan payment request claims", removed);
        }
        return removed;
    }
}
