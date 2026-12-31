package org.nexus.gateway.orchestration.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.nexus.gateway.orchestration.service.OrchestrationWebhookDispatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentCompletionOutboxTest {

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private static OrchestratedPayment payment() {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId("pay_outbox_1");
        p.setMerchantId(7L);
        p.setAmount(12345L);
        p.setCurrency("USD");
        p.setConnectorId("wechat");
        p.setTransactionHash("0xTx");
        p.setPayerAddress("0xpayer");
        p.setPayeeAddress("0xpayee");
        p.setStatus(OrchPaymentStatus.SUCCEEDED);
        p.setCreatedAt(Instant.now());
        p.setLatencyMs(21L);
        p.setCostBps(9);
        return p;
    }

    @Test
    void enqueueSerialisesAllCompletionFieldsForLaterReplay() throws Exception {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        PaymentCompletionOutboxDispatcher dispatcher = mock(PaymentCompletionOutboxDispatcher.class);
        when(repository.insertIgnore(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(1);
        PaymentCompletionOutboxService service = new PaymentCompletionOutboxService(repository, dispatcher);

        service.enqueue(payment());

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(repository).insertIgnore(eq("pay_outbox_1"), eq("PAYMENT_COMPLETED"),
                payload.capture(), eq("PENDING"), any(), any());
        PaymentCompletionPayload decoded = mapper.readValue(payload.getValue(), PaymentCompletionPayload.class);
        assertEquals("pay_outbox_1", decoded.orchestrationPaymentId);
        assertEquals((long) "pay_outbox_1".hashCode(), decoded.paymentId);
        assertEquals(0, new BigDecimal("12345").compareTo(decoded.amount));
        assertEquals("USD", decoded.currency);
        assertEquals("wechat", decoded.connector);
        assertEquals("0xTx", decoded.chainTxHash);
        assertEquals("0xpayee", decoded.payeeAddress);
        assertEquals(21L, decoded.latencyMs);
        assertEquals(9, decoded.costBps);
    }

    @Test
    void dispatchPublishesCompletionInTransactionAndMarksSent() throws Exception {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ChainSettlementConfirmationService> confirmationProvider = mock(ObjectProvider.class);
        ChainSettlementConfirmationService confirmation = mock(ChainSettlementConfirmationService.class);
        when(confirmationProvider.getIfAvailable()).thenReturn(confirmation);
        PaymentCompletionOutboxDispatcher dispatcher =
                new PaymentCompletionOutboxDispatcher(repository, publisher, confirmationProvider);
        OrchestrationWebhookDispatcher webhook = mock(OrchestrationWebhookDispatcher.class);
        OrchestratedPaymentRepository paymentRepository = mock(OrchestratedPaymentRepository.class);
        OrchestratedPayment payment = payment();
        when(paymentRepository.findById("pay_outbox_1")).thenReturn(Optional.of(payment));
        dispatcher.setWebhookDispatcher(webhook);
        dispatcher.setPaymentRepository(paymentRepository);

        PaymentCompletionPayload payload = new PaymentCompletionPayload();
        payload.orchestrationPaymentId = "pay_outbox_1";
        payload.paymentId = (long) "pay_outbox_1".hashCode();
        payload.amount = BigDecimal.valueOf(12345L);
        payload.currency = "USD";
        payload.connector = "wechat";
        payload.merchantId = 7L;
        payload.chainTxHash = "0xTx";
        payload.payerAddress = "0xpayer";
        payload.payeeAddress = "0xpayee";
        payload.occurredAt = Instant.now();
        payload.latencyMs = 21L;
        payload.costBps = 9;
        PaymentCompletionOutbox row = new PaymentCompletionOutbox();
        row.setId(1L);
        row.setPaymentId("pay_outbox_1");
        row.setEventType("PAYMENT_COMPLETED");
        row.setPayload(mapper.writeValueAsString(payload));
        row.setStatus("PENDING");
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(row));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        dispatcher.dispatchOne(1L);

        ArgumentCaptor<PaymentCompletedEvent> eventCaptor = ArgumentCaptor.forClass(PaymentCompletedEvent.class);
        verify(publisher).publishEvent(eventCaptor.capture());
        PaymentCompletedEvent event = eventCaptor.getValue();
        assertEquals(payload.paymentId, event.getPaymentId());
        assertEquals(payload.orchestrationPaymentId, event.getOrchestrationPaymentId());
        assertEquals(0, new BigDecimal("12345").compareTo(event.getAmount()));
        assertEquals("wechat", event.getConnector());
        verify(confirmation).initiateConfirmation("pay_outbox_1", "0xTx");
        verify(webhook).dispatch(payment);
        assertEquals("SENT", row.getStatus());
        assertNotNull(row.getSentAt());
    }

    @Test
    void alreadySentRowIsNotRepublished() {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ChainSettlementConfirmationService> confirmationProvider = mock(ObjectProvider.class);
        PaymentCompletionOutboxDispatcher dispatcher =
                new PaymentCompletionOutboxDispatcher(repository, publisher, confirmationProvider);
        PaymentCompletionOutbox row = new PaymentCompletionOutbox();
        row.setId(2L);
        row.setStatus("SENT");
        when(repository.findByIdForUpdate(2L)).thenReturn(Optional.of(row));

        dispatcher.dispatchOne(2L);

        verify(publisher, never()).publishEvent(any());
        verify(repository, never()).save(any());
    }

    @Test
    void replayFailedResetsRowToPendingWithFreshRetryBudget() {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        PaymentCompletionOutboxDispatcher dispatcher = mock(PaymentCompletionOutboxDispatcher.class);
        PaymentCompletionOutboxService service = new PaymentCompletionOutboxService(repository, dispatcher);
        PaymentCompletionOutbox row = new PaymentCompletionOutbox();
        row.setId(7L);
        row.setPaymentId("pay_failed_7");
        row.setStatus("FAILED");
        row.setAttempts(10);
        row.setLastError("downstream down");
        row.setSentAt(java.time.LocalDateTime.now());
        when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(row));
        when(repository.save(row)).thenReturn(row);

        PaymentCompletionOutbox replayed = service.replayFailed(7L, "downstream fixed", "admin");

        assertEquals("PENDING", replayed.getStatus());
        assertEquals(0, replayed.getAttempts());
        assertNull(replayed.getLastError());
        assertNull(replayed.getSentAt());
        assertNotNull(replayed.getNextAttemptAt());
        verify(repository).save(row);
        verifyNoInteractions(dispatcher);
    }

    @Test
    void replayOnlyAllowsFailedRowsAndRequiresReason() {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        PaymentCompletionOutboxService service =
                new PaymentCompletionOutboxService(repository, mock(PaymentCompletionOutboxDispatcher.class));
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.replayFailed(7L, " ", "admin")).getStatusCode().value());
        PaymentCompletionOutbox sent = new PaymentCompletionOutbox();
        sent.setId(7L);
        sent.setStatus("SENT");
        when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(sent));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.replayFailed(7L, "reason", "admin")).getStatusCode().value());
        verify(repository, never()).save(any());
    }

    @Test
    void enqueueStatusWebhookSnapshotsNonSuccessStatusAndNotifyUrl() throws Exception {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        PaymentCompletionOutboxService service =
                new PaymentCompletionOutboxService(repository, mock(PaymentCompletionOutboxDispatcher.class));
        OrchestratedPayment payment = payment();
        payment.setStatus(OrchPaymentStatus.PROCESSING);
        payment.setNotifyUrl("https://merchant.example/webhook");
        when(repository.insertIgnore(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(1);

        service.enqueueStatusWebhook(payment);

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(repository).insertIgnore(eq("pay_outbox_1"), eq("PAYMENT_WEBHOOK_PROCESSING"),
                payload.capture(), eq("PENDING"), any(), any());
        PaymentStatusWebhookPayload decoded =
                mapper.readValue(payload.getValue(), PaymentStatusWebhookPayload.class);
        assertEquals("PROCESSING", decoded.status);
        assertEquals("https://merchant.example/webhook", decoded.notifyUrl);
        assertEquals(12345L, decoded.amount);
        assertEquals("0xTx", decoded.transactionHash);
        verify(repository, never()).insertIgnore(eq("pay_outbox_1"), eq("PAYMENT_COMPLETED"),
                anyString(), anyString(), any(), any());
    }

    @Test
    void enqueueStatusWebhookSkipsSucceededAndMissingNotifyUrl() {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        PaymentCompletionOutboxService service =
                new PaymentCompletionOutboxService(repository, mock(PaymentCompletionOutboxDispatcher.class));
        OrchestratedPayment succeeded = payment();
        succeeded.setNotifyUrl("https://merchant.example/webhook");
        service.enqueueStatusWebhook(succeeded);
        OrchestratedPayment noUrl = payment();
        noUrl.setStatus(OrchPaymentStatus.FAILED);
        service.enqueueStatusWebhook(noUrl);

        verify(repository, never()).insertIgnore(anyString(), anyString(), anyString(),
                anyString(), any(), any());
    }

    @Test
    void dispatchStatusWebhookReplaysSnapshotWithoutCompletionEvent() throws Exception {
        PaymentCompletionOutboxRepository repository = mock(PaymentCompletionOutboxRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ChainSettlementConfirmationService> confirmationProvider = mock(ObjectProvider.class);
        PaymentCompletionOutboxDispatcher dispatcher =
                new PaymentCompletionOutboxDispatcher(repository, publisher, confirmationProvider);
        OrchestrationWebhookDispatcher webhook = mock(OrchestrationWebhookDispatcher.class);
        dispatcher.setWebhookDispatcher(webhook);

        PaymentStatusWebhookPayload payload = new PaymentStatusWebhookPayload();
        payload.orchestrationPaymentId = "pay_outbox_1";
        payload.merchantId = 7L;
        payload.notifyUrl = "https://merchant.example/webhook";
        payload.status = "FAILED";
        payload.amount = 12345L;
        payload.currency = "USD";
        payload.connectorId = "wechat";
        payload.transactionHash = "0xTx";
        payload.createdAt = Instant.now();
        PaymentCompletionOutbox row = new PaymentCompletionOutbox();
        row.setId(9L);
        row.setPaymentId("pay_outbox_1");
        row.setEventType("PAYMENT_WEBHOOK_FAILED");
        row.setPayload(mapper.writeValueAsString(payload));
        row.setStatus("PENDING");
        when(repository.findByIdForUpdate(9L)).thenReturn(Optional.of(row));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        dispatcher.dispatchOne(9L);

        ArgumentCaptor<OrchestratedPayment> snapshot = ArgumentCaptor.forClass(OrchestratedPayment.class);
        verify(webhook).dispatch(snapshot.capture());
        assertEquals(OrchPaymentStatus.FAILED, snapshot.getValue().getStatus());
        assertEquals("https://merchant.example/webhook", snapshot.getValue().getNotifyUrl());
        assertEquals(12345L, snapshot.getValue().getAmount());
        verify(publisher, never()).publishEvent(any());
        assertEquals("SENT", row.getStatus());
        assertNotNull(row.getSentAt());
    }
}
