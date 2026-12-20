package org.nexus.gateway.orchestration.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentCompletionOutboxRepository extends JpaRepository<PaymentCompletionOutbox, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from PaymentCompletionOutbox o where o.id = :id")
    Optional<PaymentCompletionOutbox> findByIdForUpdate(@Param("id") Long id);

    Optional<PaymentCompletionOutbox> findByPaymentIdAndEventType(String paymentId, String eventType);

    List<PaymentCompletionOutbox> findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            String status, LocalDateTime now);

    /** Failed rows for the ADMIN recovery list; bounded sample. */
    List<PaymentCompletionOutbox> findTop100ByStatusOrderByIdAsc(String status);

    long countByStatus(String status);

    @Modifying
    @Query(value = "INSERT IGNORE INTO payment_completion_outbox "
            + "(payment_id, event_type, payload, status, attempts, next_attempt_at, last_error, "
            + "created_at, sent_at, version) "
            + "VALUES (:paymentId, :eventType, :payload, :status, 0, :nextAttemptAt, NULL, "
            + ":createdAt, NULL, 0)", nativeQuery = true)
    int insertIgnore(@Param("paymentId") String paymentId,
                     @Param("eventType") String eventType,
                     @Param("payload") String payload,
                     @Param("status") String status,
                     @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                     @Param("createdAt") LocalDateTime createdAt);
}
