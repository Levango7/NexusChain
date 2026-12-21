package org.nexus.gateway.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V119 base table + V124 ledger_posting_state migration must match the
 * OrchestratedRefund JPA entity (column presence/type). Flyway is disabled in
 * this slice because spring.sql.init applies the production SQL files before
 * Hibernate validate, keeping this independent of a running MySQL.
 */
@DataJpaTest
@Tag("integration")
@ContextConfiguration(classes = {OrchestratedRefundLedgerSchemaIT.SliceConfig.class})
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:db/migration/V119__orchestrated_refunds.sql,classpath:db/migration/V124__refund_ledger_posting_marker.sql",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class OrchestratedRefundLedgerSchemaIT {

    @Autowired
    private OrchestratedRefundRepository repository;

    @Test
    void v124LedgerPostingStateIsMappedAndPersisted() {
        Instant now = Instant.now();
        OrchestratedRefund refund = new OrchestratedRefund();
        refund.setId("rf_schema_it");
        refund.setMerchantId(7L);
        refund.setPaymentId("pay_schema_it");
        refund.setRequestId("req_schema_it");
        refund.setAmount(500L);
        refund.setCurrency("USD");
        refund.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        refund.setLedgerPostingState(OrchestratedRefund.LEDGER_POSTED);
        refund.setCreatedAt(now);
        refund.setUpdatedAt(now);
        repository.saveAndFlush(refund);

        OrchestratedRefund loaded = repository.findById("rf_schema_it").orElseThrow();
        assertEquals(OrchestratedRefund.LEDGER_POSTED, loaded.getLedgerPostingState());
        assertEquals(0L, repository.countByStatusAndLedgerPostingStateIsNull(
                OrchestratedRefund.STATUS_SUCCEEDED));
        assertTrue(repository.findTop100ByStatusAndLedgerPostingStateIsNullOrderByUpdatedAtAsc(
                OrchestratedRefund.STATUS_SUCCEEDED).isEmpty());
    }

    @Configuration
    @EntityScan(basePackages = "org.nexus.gateway.orchestration.refund")
    @EnableJpaRepositories(basePackageClasses = OrchestratedRefundRepository.class)
    static class SliceConfig {
    }
}
