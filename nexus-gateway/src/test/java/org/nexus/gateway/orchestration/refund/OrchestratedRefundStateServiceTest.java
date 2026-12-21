package org.nexus.gateway.orchestration.refund;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrchestratedRefundStateServiceTest {

    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
    private final OrchestratedRefundStateService service = new OrchestratedRefundStateService(refunds, payments);

    private static OrchestratedPayment payment(OrchPaymentStatus status) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId("pay_1");
        p.setMerchantId(100L);
        p.setAmount(5000L);
        p.setCurrency("USD");
        p.setStatus(status);
        p.setConnectorId("wechat");
        p.setConnectorPaymentId("wx_pay_1");
        return p;
    }

    private static OrchestratedRefund refund(String status) {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId("rf_1");
        r.setMerchantId(100L);
        r.setPaymentId("pay_1");
        r.setRequestId("req-r1");
        r.setAmount(5000L);
        r.setCurrency("USD");
        r.setStatus(status);
        r.setConnectorId("wechat");
        r.setCreatedAt(Instant.now());
        r.setUpdatedAt(Instant.now());
        return r;
    }

    @Test
    void claimCreatesProcessingRefundAndKeepsPaymentSucceeded() {
        when(refunds.findByMerchantIdAndRequestId(100L, "req-r1")).thenReturn(Optional.empty());
        when(payments.findByIdForUpdate("pay_1"))
                .thenReturn(Optional.of(payment(OrchPaymentStatus.SUCCEEDED)));
        when(refunds.findFirstByPaymentIdAndStatusInOrderByCreatedAtDesc(eq("pay_1"), anyCollection()))
                .thenReturn(Optional.empty());
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefundStateService.Claim claim = service.claim(100L, "pay_1", 5000L, "req-r1");

        assertTrue(claim.created());
        assertEquals("wx_pay_1", claim.connectorPaymentId());
        assertEquals(OrchestratedRefund.STATUS_PROCESSING, claim.refund().getStatus());
        assertEquals("wechat", claim.refund().getConnectorId());
        verify(payments, never()).save(any());
    }

    @Test
    void sameRequestIdReplaysWithoutLockingOrCallingAgain() {
        OrchestratedRefund existing = refund(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findByMerchantIdAndRequestId(100L, "req-r1")).thenReturn(Optional.of(existing));

        OrchestratedRefundStateService.Claim claim = service.claim(100L, "pay_1", 5000L, "req-r1");

        assertFalse(claim.created());
        assertSame(existing, claim.refund());
        verify(payments, never()).findByIdForUpdate(any());
    }

    @Test
    void requestIdReusedWithDifferentAmountIsRejected() {
        when(refunds.findByMerchantIdAndRequestId(100L, "req-r1"))
                .thenReturn(Optional.of(refund(OrchestratedRefund.STATUS_SUCCEEDED)));

        assertThrows(IllegalArgumentException.class,
                () -> service.claim(100L, "pay_1", 4000L, "req-r1"));
    }

    @Test
    void partialRefundClaimsAmountWithinRemainingRefundable() {
        when(refunds.findByMerchantIdAndRequestId(100L, "req-partial")).thenReturn(Optional.empty());
        OrchestratedPayment partialPaid = payment(OrchPaymentStatus.SUCCEEDED);
        partialPaid.setRefundedAmount(2000L);
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(partialPaid));
        when(refunds.findFirstByPaymentIdAndStatusInOrderByCreatedAtDesc(eq("pay_1"), anyCollection()))
                .thenReturn(Optional.empty());
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefundStateService.Claim claim =
                service.claim(100L, "pay_1", 1000L, "req-partial");

        assertTrue(claim.created());
        assertEquals(1000L, claim.refund().getAmount());
        assertEquals(5000L, claim.paymentAmount());
        verify(payments, never()).save(any());
    }

    @Test
    void refundBeyondRemainingAmountIsRejected() {
        when(refunds.findByMerchantIdAndRequestId(100L, "req-over")).thenReturn(Optional.empty());
        OrchestratedPayment partiallyRefunded = payment(OrchPaymentStatus.SUCCEEDED);
        partiallyRefunded.setRefundedAmount(4500L);
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(partiallyRefunded));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.claim(100L, "pay_1", 1000L, "req-over"));
        assertTrue(ex.getMessage().contains("remaining refundable"));
        verify(refunds, never()).save(any());
    }

    @Test
    void alreadyRefundedPaymentOrOtherActiveRefundIsRejected() {
        when(refunds.findByMerchantIdAndRequestId(100L, "req-next")).thenReturn(Optional.empty());
        when(payments.findByIdForUpdate("pay_1"))
                .thenReturn(Optional.of(payment(OrchPaymentStatus.REFUNDED)));
        assertThrows(IllegalStateException.class,
                () -> service.claim(100L, "pay_1", 5000L, "req-next"));

        when(payments.findByIdForUpdate("pay_1"))
                .thenReturn(Optional.of(payment(OrchPaymentStatus.SUCCEEDED)));
        when(refunds.findFirstByPaymentIdAndStatusInOrderByCreatedAtDesc(eq("pay_1"), anyCollection()))
                .thenReturn(Optional.of(refund(OrchestratedRefund.STATUS_PROCESSING)));
        assertThrows(IllegalStateException.class,
                () -> service.claim(100L, "pay_1", 5000L, "req-next"));
        verify(refunds, never()).save(any());
    }

    @Test
    void succeedFlipsPaymentRefundedAndRefundSucceededAtomically() {
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PROCESSING);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(payment));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefund result = service.succeed("rf_1", "wx_refund_1");

        assertEquals(OrchestratedRefund.STATUS_SUCCEEDED, result.getStatus());
        assertEquals("wx_refund_1", result.getConnectorRefundId());
        assertEquals(OrchPaymentStatus.REFUNDED, payment.getStatus());
        verify(payments).save(payment);
        assertEquals(5000L, payment.getRefundedAmount());
    }

    @Test
    void partialSucceedKeepsPaymentSucceededAndAccumulatesRefundedAmount() {
        OrchestratedRefund partial = refund(OrchestratedRefund.STATUS_PROCESSING);
        partial.setAmount(1000L);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        payment.setRefundedAmount(1000L);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(partial));
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(payment));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefund result = service.succeed("rf_1", "wx_partial");

        assertEquals(OrchestratedRefund.STATUS_SUCCEEDED, result.getStatus());
        assertEquals(2000L, payment.getRefundedAmount());
        assertEquals(OrchPaymentStatus.SUCCEEDED, payment.getStatus());
    }

    @Test
    void succeedFromPendingConfirmationFinalizesRefundAndPayment() {
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PENDING_CONFIRMATION);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(payment));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefund result = service.succeed("rf_1", "wx_refund_confirmed");

        assertEquals(OrchestratedRefund.STATUS_SUCCEEDED, result.getStatus());
        assertEquals("wx_refund_confirmed", result.getConnectorRefundId());
        assertEquals(OrchPaymentStatus.REFUNDED, payment.getStatus());
    }

    @Test
    void failFromPendingApprovalMarksFailedWithoutFlippingPayment() {
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedRefund result = service.fail("rf_1", "approval rejected");

        assertEquals(OrchestratedRefund.STATUS_FAILED, result.getStatus());
        assertEquals("approval rejected", result.getErrorMessage());
        verify(payments, never()).save(any());
    }

    @Test
    void pendingApprovalAndFailureDoNotFlipPaymentStatus() {
        OrchestratedRefund a = refund(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(a));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));
        OrchestratedRefund pending = service.pendingApproval("rf_1", "wx_rf_1", "approval_1");
        assertEquals(OrchestratedRefund.STATUS_PENDING_APPROVAL, pending.getStatus());
        assertEquals("approval_1", pending.getApprovalId());

        OrchestratedRefund b = refund(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(b));
        OrchestratedRefund failed = service.fail("rf_1", "connector rejected");
        assertEquals(OrchestratedRefund.STATUS_FAILED, failed.getStatus());
        assertTrue(failed.getErrorMessage().contains("connector rejected"));

        OrchestratedRefund c = refund(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(c));
        OrchestratedRefund pendingConfirmation = service.pendingConfirmation("rf_1", "wx_refund_proc");
        assertEquals(OrchestratedRefund.STATUS_PENDING_CONFIRMATION, pendingConfirmation.getStatus());
        assertEquals("wx_refund_proc", pendingConfirmation.getConnectorRefundId());
        verify(payments, never()).save(any());
    }

    @Test
    void fullRefundSucceedEnqueuesRefundedWebhookOutboxInSameTransaction() {
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        service.setOutboxService(outbox);
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PROCESSING);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(payment));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.succeed("rf_1", "wx_refund_1");

        assertEquals(OrchPaymentStatus.REFUNDED, payment.getStatus());
        verify(outbox).enqueueStatusWebhook(payment);
    }

    @Test
    void partialSucceedDoesNotEnqueueRefundedWebhookBeforeFullAmountReached() {
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        service.setOutboxService(outbox);
        OrchestratedRefund partial = refund(OrchestratedRefund.STATUS_PROCESSING);
        partial.setAmount(1000L);
        OrchestratedPayment payment = payment(OrchPaymentStatus.SUCCEEDED);
        when(refunds.findByIdForUpdate("rf_1")).thenReturn(Optional.of(partial));
        when(payments.findByIdForUpdate("pay_1")).thenReturn(Optional.of(payment));
        when(refunds.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.succeed("rf_1", "wx_partial");

        assertEquals(OrchPaymentStatus.SUCCEEDED, payment.getStatus());
        verify(outbox, never()).enqueueStatusWebhook(any());
    }
}
