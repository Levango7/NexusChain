package org.nexus.gateway.refund;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface LegacyRefundMigrationRepository extends JpaRepository<LegacyRefundMigration, Long> {
    List<LegacyRefundMigration> findTop100ByOrderByUpdatedAtAsc();
}
