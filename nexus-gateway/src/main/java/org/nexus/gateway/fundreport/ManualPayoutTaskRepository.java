package org.nexus.gateway.fundreport;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ManualPayoutTaskRepository extends JpaRepository<ManualPayoutTask, Long> {

    Optional<ManualPayoutTask> findByReference(String reference);

    List<ManualPayoutTask> findByStatusOrderByCreatedAtAsc(ManualPayoutTask.Status status);

    List<ManualPayoutTask> findAllByOrderByCreatedAtDesc();

    /** 原子核销：只有 PENDING 记录能转 SETTLED，避免并发重复核销覆盖不同流水号。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ManualPayoutTask t set t.status = :to, t.bankRef = :bankRef,"
            + " t.settledBy = :settledBy, t.settledAt = :settledAt, t.version = t.version + 1"
            + " where t.reference = :reference and t.status = :from")
    int transition(@Param("reference") String reference,
                   @Param("from") ManualPayoutTask.Status from,
                   @Param("to") ManualPayoutTask.Status to,
                   @Param("bankRef") String bankRef,
                   @Param("settledBy") String settledBy,
                   @Param("settledAt") LocalDateTime settledAt);
}
