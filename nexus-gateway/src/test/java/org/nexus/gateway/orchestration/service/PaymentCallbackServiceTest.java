package org.nexus.gateway.orchestration.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentCallbackServiceTest {

    @Mock private OrchestratedPaymentRepository repository;
    @Mock private OrchestrationWebhookDispatcher webhookDispatcher;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private ChainSettlementConfirmationService confirmationService;
    @Mock private PaymentCompletionOutboxService completionOutbox;

    private PaymentCallbackService service;

    @BeforeEach
    void setUp() {
        service = new PaymentCallbackService(repository, webhookDispatcher, eventPublisher, confirmationService);
    }

    private static OrchestratedPayment payment(String id, OrchPaymentStatus status) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId(id);
        p.setMerchantId(1L);
        p.setAmount(1000L);
        p.setCurrency("USD");
        p.setConnectorId("wechat");
        p.setTransactionHash("0xTx");
        p.setStatus(status);
        p.setCreatedAt(Instant.now());
        return p;
    }

    @Test
    void successCallbackPublishesCompletionAndWebhookExactlyOnce() {
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.PROCESSING);
        current.setFailureKind("UNKNOWN");
        current.setFailureReason("connector outcome unknown");
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.SUCCEEDED);
        incoming.setConfirmedAt(Instant.now());
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrchestratedPayment saved = service.save(incoming);

        assertSame(current, saved);
        assertEquals(OrchPaymentStatus.SUCCEEDED, current.getStatus());
        assertNotNull(current.getConfirmedAt());
        assertNull(current.getFailureKind());
        assertNull(current.getFailureReason());
        verify(webhookDispatcher).dispatch(current);
        verify(eventPublisher).publishEvent(any(PaymentCompletedEvent.class));
        verify(confirmationService).initiateConfirmation("pay_1", "0xTx");
    }

    @Test
    void duplicateSuccessCallbackDoesNotRepublishOrRecreateClearing() {
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.SUCCEEDED);
        current.setConfirmedAt(Instant.now());
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.SUCCEEDED);
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));

        service.save(incoming);

        verify(webhookDispatcher, never()).dispatch(any());
        verify(eventPublisher, never()).publishEvent(any());
        verify(confirmationService, never()).initiateConfirmation(any(), any());
        verify(repository, never()).save(any());
    }

    @Test
    void lateProcessingCallbackCannotDowngradeSucceededPayment() {
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.SUCCEEDED);
        current.setConfirmedAt(Instant.now());
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.PROCESSING);
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));

        service.save(incoming);

        assertEquals(OrchPaymentStatus.SUCCEEDED, current.getStatus());
        verify(webhookDispatcher, never()).dispatch(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void failedCallbackDispatchesWebhookButNeverPublishesCompletion() {
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.PROCESSING);
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.FAILED);
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.save(incoming);

        assertEquals(OrchPaymentStatus.FAILED, current.getStatus());
        verify(webhookDispatcher).dispatch(current);
        verify(eventPublisher, never()).publishEvent(any());
        verify(confirmationService, never()).initiateConfirmation(any(), any());
    }

    @Test
    void failedCallbackWithOutboxWritesStatusWebhookSnapshotAndSkipsDirectDispatch() {
        service.setCompletionOutboxService(completionOutbox);
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.PROCESSING);
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.FAILED);
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.save(incoming);

        verify(completionOutbox).enqueueStatusWebhook(current);
        verify(completionOutbox, never()).enqueue(any());
        verify(completionOutbox, never()).dispatchNow(any());
        verify(webhookDispatcher, never()).dispatch(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void successCallbackWritesCompletionOutboxAndDispatchesItInsteadOfDirectEvent() {
        service.setCompletionOutboxService(completionOutbox);
        OrchestratedPayment current = payment("pay_1", OrchPaymentStatus.PROCESSING);
        OrchestratedPayment incoming = payment("pay_1", OrchPaymentStatus.SUCCEEDED);
        incoming.setConfirmedAt(Instant.now());
        when(repository.findByIdForUpdate("pay_1")).thenReturn(Optional.of(current));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.save(incoming);

        verify(completionOutbox).enqueue(current);
        verify(completionOutbox).dispatchNow("pay_1");
        verify(webhookDispatcher).dispatch(current);
        verify(eventPublisher, never()).publishEvent(any());
        verify(confirmationService, never()).initiateConfirmation(any(), any());
    }

    @Test
    void successProvenAfterLocalFailureIsAllowedButRefundedIsTerminal() {
        assertTrue(PaymentCallbackService.shouldTransition(
                OrchPaymentStatus.FAILED, OrchPaymentStatus.SUCCEEDED));
        assertTrue(PaymentCallbackService.shouldTransition(
                OrchPaymentStatus.SUCCEEDED, OrchPaymentStatus.REFUNDED));
        assertFalse(PaymentCallbackService.shouldTransition(
                OrchPaymentStatus.SUCCEEDED, OrchPaymentStatus.PROCESSING));
        assertFalse(PaymentCallbackService.shouldTransition(
                OrchPaymentStatus.REFUNDED, OrchPaymentStatus.SUCCEEDED));
    }
}
