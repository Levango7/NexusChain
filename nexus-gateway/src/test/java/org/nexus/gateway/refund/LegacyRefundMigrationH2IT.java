package org.nexus.gateway.refund;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Local migration rehearsal on production DDL (H2): a real legacy RefundRequest
 * row, explicit admin link, and real legacy_refund_migrations persistence.
 * Payment/replacement repositories are mocked because only legacy+mapping schema
 * is needed; no money/refund status is changed.
 */
@DataJpaTest
@Tag("integration")
@ContextConfiguration(classes = {LegacyRefundMigrationH2IT.SliceConfig.class})
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:db/migration/V6__refund_approval_tables.sql,classpath:db/migration/V125__legacy_refund_migrations.sql",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class LegacyRefundMigrationH2IT {

    @Autowired
    private RefundRequestRepository legacyRepository;
    @Autowired
    private LegacyRefundMigrationRepository migrationRepository;

    @Test
    void linksRealLegacyRowAndPersistsAuditableMappingWithoutChangingLegacy() {
        RefundRequest legacy = new RefundRequest();
        legacy.setRefundNo("RF-H2-1");
        legacy.setOrderId(42L);
        legacy.setMerchantId(7L);
        legacy.setAmount(new BigDecimal("500"));
        legacy.setStatus(RefundRequest.RefundStatus.EXECUTED);
        legacy.setChainTxHash("0xlegacy123");
        legacyRepository.saveAndFlush(legacy);

        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_1");
        payment.setMerchantId(7L);
        payment.setAmount(2000L);
        OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment));
        LegacyRefundMigrationService service = new LegacyRefundMigrationService(
                legacyRepository, payments, mock(OrchestratedRefundRepository.class), migrationRepository);

        Map<String, Object> linked = service.link(legacy.getId(),
                LegacyRefundMigrationService.MigrationType.LEGACY_EXECUTED_BACKFILL,
                "pay_1", null, "verified legacy chain tx", "admin");

        assertEquals(legacy.getId(), linked.get("legacyRefundId"));
        Map<String, Object> summary = service.summary();
        assertEquals(1L, summary.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Long> byType = (Map<String, Long>) summary.get("byType");
        assertEquals(1L, byType.get("LEGACY_EXECUTED_BACKFILL"));
        assertEquals(1, service.list().size());
        RefundRequest unchanged = legacyRepository.findById(legacy.getId()).orElseThrow();
        assertEquals(RefundRequest.RefundStatus.EXECUTED, unchanged.getStatus());
        assertEquals(0, new BigDecimal("500").compareTo(unchanged.getAmount()));
        assertNull(migrationRepository.findById(legacy.getId()).orElseThrow().getOrchestratedRefundId());
    }

    @Configuration
    @EntityScan(basePackages = "org.nexus.gateway.refund")
    @EnableJpaRepositories(basePackages = "org.nexus.gateway.refund")
    static class SliceConfig {
    }
}
