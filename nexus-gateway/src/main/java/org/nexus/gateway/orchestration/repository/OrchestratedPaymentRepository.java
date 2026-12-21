package org.nexus.gateway.orchestration.repository;

import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

@Repository
public interface OrchestratedPaymentRepository extends JpaRepository<OrchestratedPayment, String> {
    Page<OrchestratedPayment> findByMerchantId(Long merchantId, Pageable pageable);
    Page<OrchestratedPayment> findByMerchantIdAndStatus(Long merchantId, OrchPaymentStatus status, Pageable pageable);
    List<OrchestratedPayment> findByStatus(OrchPaymentStatus status);
    long countByMerchantIdAndStatus(Long merchantId, OrchPaymentStatus status);
    Optional<OrchestratedPayment> findByMerchantIdAndRequestId(Long merchantId, String requestId);
    Optional<OrchestratedPayment> findFirstByConnectorPaymentIdOrderByCreatedAtDesc(String connectorPaymentId);
    java.util.List<OrchestratedPayment> findByMerchantIdAndCreatedAtBetween(
            Long merchantId, java.time.Instant from, java.time.Instant to);

    /**
     * Lock the payment row for a state transition. Used by provider callbacks and
     * refresh so two pods cannot both observe PROCESSING and both publish a
     * completion event (and create two clearing orders).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from OrchestratedPayment p where p.id = :id")
    Optional<OrchestratedPayment> findByIdForUpdate(@Param("id") String id);

    /**
     * Gap-repair scans for locally committed payments whose outbox row is
     * missing (for example a helper failure followed by the legacy fallback).
     */
    @Query("select p from OrchestratedPayment p where p.status = :status"
            + " and p.createdAt >= :since"
            + " and not exists (select 1 from PaymentCompletionOutbox o"
            + " where o.paymentId = p.id and o.eventType = :eventType)"
            + " order by p.createdAt asc")
    List<OrchestratedPayment> findMissingOutboxRows(@Param("status") String status,
                                                    @Param("since") java.time.Instant since,
                                                    @Param("eventType") String eventType,
                                                    Pageable pageable);

    @Query("select p from OrchestratedPayment p where p.status = :status"
            + " and p.createdAt >= :since"
            + " and p.notifyUrl is not null and p.notifyUrl <> ''"
            + " and not exists (select 1 from PaymentCompletionOutbox o"
            + " where o.paymentId = p.id and o.eventType = :eventType)"
            + " order by p.createdAt asc")
    List<OrchestratedPayment> findMissingStatusWebhookOutboxRows(@Param("status") String status,
                                                                  @Param("since") java.time.Instant since,
                                                                  @Param("eventType") String eventType,
                                                                  Pageable pageable);
}
