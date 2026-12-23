package org.nexus.gateway.orchestration.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentRequestClaimRepository extends JpaRepository<PaymentRequestClaim, Long> {

    Optional<PaymentRequestClaim> findByMerchantIdAndRequestId(Long merchantId, String requestId);

    @Modifying
    @Query(value = "INSERT IGNORE INTO payment_request_claims "
            + "(merchant_id, request_id, payment_id, created_at, expires_at) "
            + "VALUES (:merchantId, :requestId, :paymentId, :createdAt, :expiresAt)", nativeQuery = true)
    int insertIgnore(@Param("merchantId") Long merchantId,
                     @Param("requestId") String requestId,
                     @Param("paymentId") String paymentId,
                     @Param("createdAt") LocalDateTime createdAt,
                     @Param("expiresAt") LocalDateTime expiresAt);

    @Modifying
    @Query("delete from PaymentRequestClaim c where c.merchantId = :merchantId "
            + "and c.requestId = :requestId and c.paymentId = :paymentId")
    int deleteOwned(@Param("merchantId") Long merchantId,
                    @Param("requestId") String requestId,
                    @Param("paymentId") String paymentId);

    /** Bounded expired-claim cleanup candidates. */
    List<PaymentRequestClaim> findTop100ByExpiresAtBeforeOrderByIdAsc(LocalDateTime now);
}
