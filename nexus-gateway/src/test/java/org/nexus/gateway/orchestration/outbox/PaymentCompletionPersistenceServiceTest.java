package org.nexus.gateway.orchestration.outbox;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class PaymentCompletionPersistenceServiceTest {

    @Test
    void savesPaymentThenEnqueuesCompletionInTheSameTransactionalMethod() {
        OrchestratedPaymentRepository repository = mock(OrchestratedPaymentRepository.class);
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        PaymentCompletionPersistenceService service =
                new PaymentCompletionPersistenceService(repository, outbox);
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_atomic_1");
        payment.setAmount(100L);
        payment.setCurrency("USD");
        payment.setStatus(OrchPaymentStatus.SUCCEEDED);
        when(repository.save(payment)).thenReturn(payment);

        OrchestratedPayment saved = service.saveSucceededWithCompletion(payment);

        assertSame(payment, saved);
        InOrder order = inOrder(repository, outbox);
        order.verify(repository).save(payment);
        order.verify(outbox).enqueue(payment);
    }

    @Test
    void savesNonSuccessPaymentAndEnqueuesStatusWebhookInTheSameTransactionalMethod() {
        OrchestratedPaymentRepository repository = mock(OrchestratedPaymentRepository.class);
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        PaymentCompletionPersistenceService service =
                new PaymentCompletionPersistenceService(repository, outbox);
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_atomic_2");
        payment.setAmount(100L);
        payment.setCurrency("USD");
        payment.setStatus(OrchPaymentStatus.FAILED);
        payment.setNotifyUrl("https://merchant.example/webhook");
        when(repository.save(payment)).thenReturn(payment);

        OrchestratedPayment saved = service.saveWithWebhookOutbox(payment);

        assertSame(payment, saved);
        InOrder order = inOrder(repository, outbox);
        order.verify(repository).save(payment);
        order.verify(outbox).enqueueStatusWebhook(payment);
    }
}
