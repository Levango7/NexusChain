package org.nexus.gateway.refund;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LegacyRefundMigrationServiceTest {

    private final RefundRequestRepository legacy = mock(RefundRequestRepository.class);
    private final OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final LegacyRefundMigrationRepository migrations = mock(LegacyRefundMigrationRepository.class);
    private final LegacyRefundMigrationService service =
            new LegacyRefundMigrationService(legacy, payments, refunds, migrations);

    private static RefundRequest legacy(long id, RefundRequest.RefundStatus status,
                                        long merchantId, long amount, String txHash) {
        RefundRequest r = new RefundRequest();
        r.setId(id);
        r.setStatus(status);
        r.setMerchantId(merchantId);
        r.setAmount(BigDecimal.valueOf(amount));
        r.setChainTxHash(txHash);
        return r;
    }

    private static OrchestratedPayment payment(String id, long merchantId, long amount) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId(id);
        p.setMerchantId(merchantId);
        p.setAmount(amount);
        return p;
    }

    private static OrchestratedRefund refund(String id, String paymentId, long merchantId,
                                             long amount, String status) {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId(id);
        r.setPaymentId(paymentId);
        r.setMerchantId(merchantId);
        r.setAmount(amount);
        r.setStatus(status);
        return r;
    }

    private static void expectStatus(HttpStatus expected, Runnable action) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(expected, e.getStatusCode());
    }

    @Test
    void linksExecutedLegacyRefundWithChainEvidenceWithoutCreatingNewRefund() {
        when(legacy.findById(9L)).thenReturn(Optional.of(
                legacy(9L, RefundRequest.RefundStatus.EXECUTED, 7L, 500, "0xabc")));
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment("pay_1", 7L, 2000)));

        Map<String, Object> result = service.link(9L,
                LegacyRefundMigrationService.MigrationType.LEGACY_EXECUTED_BACKFILL,
                "pay_1", null, "checked chain tx 0xabc", "admin");

        assertEquals("LEGACY_EXECUTED_BACKFILL", result.get("migrationType"));
        ArgumentCaptor<LegacyRefundMigration> saved = ArgumentCaptor.forClass(LegacyRefundMigration.class);
        verify(migrations).save(saved.capture());
        assertEquals(9L, saved.getValue().getLegacyRefundId());
        assertEquals("pay_1", saved.getValue().getOrchestratedPaymentId());
        assertEquals(null, saved.getValue().getOrchestratedRefundId());
        assertEquals("admin", saved.getValue().getCreatedBy());
        verify(refunds, never()).save(any());
    }

    @Test
    void linksFailedLegacyRequestToSucceededReplacementRefund() {
        when(legacy.findById(10L)).thenReturn(Optional.of(
                legacy(10L, RefundRequest.RefundStatus.REJECTED, 7L, 500, null)));
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment("pay_1", 7L, 2000)));
        when(refunds.findById("rf_1")).thenReturn(Optional.of(
                refund("rf_1", "pay_1", 7L, 500, OrchestratedRefund.STATUS_SUCCEEDED)));

        Map<String, Object> result = service.link(10L,
                LegacyRefundMigrationService.MigrationType.LEGACY_FAILED_REPLACED_BY_NEW_REFUND,
                "pay_1", "rf_1", "rejected old request replaced by rf_1", "admin");

        assertEquals("rf_1", result.get("orchestratedRefundId"));
        verify(migrations).save(any(LegacyRefundMigration.class));
        verify(refunds, never()).save(any());
    }

    @Test
    void refusesOutstandingOrUnprovenExecutedLegacyRefund() {
        when(legacy.findById(11L)).thenReturn(Optional.of(
                legacy(11L, RefundRequest.RefundStatus.APPROVED, 7L, 500, null)));
        expectStatus(HttpStatus.CONFLICT, () -> service.link(11L,
                LegacyRefundMigrationService.MigrationType.LEGACY_FAILED_OR_REJECTED_BACKFILL,
                "pay_1", null, null, "admin"));

        when(legacy.findById(12L)).thenReturn(Optional.of(
                legacy(12L, RefundRequest.RefundStatus.EXECUTED, 7L, 500, null)));
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment("pay_1", 7L, 2000)));
        expectStatus(HttpStatus.UNPROCESSABLE_ENTITY, () -> service.link(12L,
                LegacyRefundMigrationService.MigrationType.LEGACY_EXECUTED_BACKFILL,
                "pay_1", null, null, "admin"));

        verify(migrations, never()).save(any());
    }

    @Test
    void refusesWrongMerchantOrDuplicateOrNonSucceededReplacement() {
        when(legacy.findById(13L)).thenReturn(Optional.of(
                legacy(13L, RefundRequest.RefundStatus.FAILED, 7L, 500, null)));
        when(payments.findById("pay_other")).thenReturn(Optional.of(payment("pay_other", 8L, 2000)));
        expectStatus(HttpStatus.UNPROCESSABLE_ENTITY, () -> service.link(13L,
                LegacyRefundMigrationService.MigrationType.LEGACY_FAILED_OR_REJECTED_BACKFILL,
                "pay_other", null, null, "admin"));

        when(payments.findById("pay_1")).thenReturn(Optional.of(payment("pay_1", 7L, 2000)));
        when(migrations.existsById(13L)).thenReturn(true);
        expectStatus(HttpStatus.CONFLICT, () -> service.link(13L,
                LegacyRefundMigrationService.MigrationType.LEGACY_FAILED_OR_REJECTED_BACKFILL,
                "pay_1", null, null, "admin"));

        when(migrations.existsById(13L)).thenReturn(false);
        when(refunds.findById("rf_bad")).thenReturn(Optional.of(
                refund("rf_bad", "pay_1", 7L, 400, OrchestratedRefund.STATUS_SUCCEEDED)));
        expectStatus(HttpStatus.UNPROCESSABLE_ENTITY, () -> service.link(13L,
                LegacyRefundMigrationService.MigrationType.LEGACY_FAILED_REPLACED_BY_NEW_REFUND,
                "pay_1", "rf_bad", null, "admin"));

        verify(migrations, never()).save(any());
    }

    @Test
    void summaryCountsByTypeAndListIsReadOnly() {
        LegacyRefundMigration a = new LegacyRefundMigration();
        a.setLegacyRefundId(1L);
        a.setMigrationType("LEGACY_EXECUTED_BACKFILL");
        LegacyRefundMigration b = new LegacyRefundMigration();
        b.setLegacyRefundId(2L);
        b.setMigrationType("LEGACY_FAILED_OR_REJECTED_BACKFILL");
        when(migrations.findAll()).thenReturn(List.of(a, b));
        when(migrations.findTop100ByOrderByUpdatedAtAsc()).thenReturn(List.of(a, b));

        Map<String, Object> summary = service.summary();
        List<Map<String, Object>> rows = service.list();

        assertEquals(2L, summary.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Long> byType = (Map<String, Long>) summary.get("byType");
        assertEquals(1L, byType.get("LEGACY_EXECUTED_BACKFILL"));
        assertEquals(1L, byType.get("LEGACY_FAILED_OR_REJECTED_BACKFILL"));
        assertEquals(0L, byType.get("LEGACY_FAILED_REPLACED_BY_NEW_REFUND"));
        assertEquals(2, rows.size());
        assertTrue(rows.get(0).containsKey("createdBy"));
        verify(migrations, never()).save(any());
    }
}
