package org.nexus.gateway.orchestration.refund;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enabled-mode integration check for the default-off refund ledger posting:
 * real JPA entities/repositories on the production SQL schema (H2), real
 * Ledger in-memory accounting, and persisted POSTED idempotency marker.
 */
@DataJpaTest
@Tag("integration")
@ContextConfiguration(classes = {RefundLedgerPostingH2IT.SliceConfig.class})
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:db/migration/V18__settlement_persistence.sql,classpath:db/migration/V120__clearing_claimed_at.sql,classpath:db/migration/V126__clearing_orchestration_payment_id.sql,classpath:db/migration/V119__orchestrated_refunds.sql,classpath:db/migration/V124__refund_ledger_posting_marker.sql",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class RefundLedgerPostingH2IT {

    @Autowired
    private OrchestratedRefundRepository refunds;
    @Autowired
    private ClearingOrderRepository clearing;

    private static void setEnabled(RefundLedgerPostingService service, boolean value) throws Exception {
        Field field = RefundLedgerPostingService.class.getDeclaredField("enabled");
        field.setAccessible(true);
        field.setBoolean(service, value);
    }

    @Test
    void enabledServicePostsRealJpaRefundAndPersistsPostedMarker() throws Exception {
        Instant now = Instant.now();
        ClearingOrder order = new ClearingOrder();
        order.setOrderId("clr_it");
        order.setMerchantId("7");
        order.setAmount(new BigDecimal("5000"));
        order.setCurrency("USD");
        order.setStatus(ClearingOrder.OrderStatus.SETTLED);
        order.setPaymentId((long) "pay_it".hashCode());
        order.setOrchestrationPaymentId("pay_it");
        order.setCreatedAt(now);
        clearing.saveAndFlush(order);

        OrchestratedRefund refund = new OrchestratedRefund();
        refund.setId("rf_it");
        refund.setMerchantId(7L);
        refund.setPaymentId("pay_it");
        refund.setRequestId("req_it");
        refund.setAmount(2000L);
        refund.setCurrency("USD");
        refund.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        refund.setCreatedAt(now);
        refund.setUpdatedAt(now);
        refunds.saveAndFlush(refund);

        Ledger ledger = new Ledger();
        ledger.bookSettlement("7", new BigDecimal("5000"), "clr_it");
        RefundLedgerPostingService service =
                new RefundLedgerPostingService(refunds, clearing, ledger);
        setEnabled(service, true);

        assertTrue(service.postIfPossible(refund));
        assertTrue(ledger.hasSettlementEntries("clr_it:REFUND:rf_it:REV"));
        assertEquals(0, new BigDecimal("3000").compareTo(ledger.balanceOf("MERCHANT:7")));
        assertEquals(OrchestratedRefund.LEDGER_POSTED,
                refunds.findById("rf_it").orElseThrow().getLedgerPostingState());
        assertTrue(refunds.findTop100ByStatusAndLedgerPostingStateIsNullOrderByUpdatedAtAsc(
                OrchestratedRefund.STATUS_SUCCEEDED).isEmpty());

        assertFalse(service.postIfPossible(refund));
        assertEquals(0, new BigDecimal("3000").compareTo(ledger.balanceOf("MERCHANT:7")));
    }

    @Configuration
    @EntityScan(basePackages = {
            "org.nexus.gateway.orchestration.refund",
            "org.nexus.settlement.clearing"
    })
    @EnableJpaRepositories(basePackages = {
            "org.nexus.gateway.orchestration.refund",
            "org.nexus.settlement.clearing"
    })
    static class SliceConfig {
    }
}
