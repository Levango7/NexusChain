package org.nexus.gateway.orchestration.refund;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrchestratedRefundRepository extends JpaRepository<OrchestratedRefund, String> {

    Optional<OrchestratedRefund> findByMerchantIdAndRequestId(Long merchantId, String requestId);

    Optional<OrchestratedRefund> findFirstByPaymentIdAndStatusInOrderByCreatedAtDesc(
            String paymentId, Collection<String> statuses);

    List<OrchestratedRefund> findByMerchantIdAndCreatedAtBetween(
            Long merchantId, java.time.Instant from, java.time.Instant to);

    List<OrchestratedRefund> findTop100ByStatusOrderByUpdatedAtAsc(String status);

    List<OrchestratedRefund> findTop100ByStatusAndLedgerPostingStateIsNullOrderByUpdatedAtAsc(String status);

    long countByStatusAndLedgerPostingStateIsNull(String status);

    List<OrchestratedRefund> findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            String status, java.time.Instant cutoff);

    long countByStatus(String status);

    /**
     * Cumulative succeeded-refund total for one payment, independent of the
     * report date window. Used by reconciliation so a payment with partial
     * refunds on multiple days is compared against its full refundedAmount.
     */
    @Query("select coalesce(sum(r.amount), 0) from OrchestratedRefund r "
            + "where r.paymentId = :paymentId and r.status = :status")
    Long sumAmountByPaymentIdAndStatus(@Param("paymentId") String paymentId,
                                       @Param("status") String status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from OrchestratedRefund r where r.id = :id")
    Optional<OrchestratedRefund> findByIdForUpdate(@Param("id") String id);
}
