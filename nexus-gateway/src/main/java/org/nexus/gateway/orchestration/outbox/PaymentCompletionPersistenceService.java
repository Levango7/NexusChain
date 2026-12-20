package org.nexus.gateway.orchestration.outbox;

import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Saves a synchronously-SUCCEEDED orchestrated payment and enqueues its durable
 * completion outbox row in one transaction. Closes the crash window between the
 * payment save and a later, separate outbox insert.
 */
@Service
public class PaymentCompletionPersistenceService {

    private final OrchestratedPaymentRepository paymentRepository;
    private final PaymentCompletionOutboxService outboxService;

    public PaymentCompletionPersistenceService(OrchestratedPaymentRepository paymentRepository,
                                               PaymentCompletionOutboxService outboxService) {
        this.paymentRepository = paymentRepository;
        this.outboxService = outboxService;
    }

    @Transactional
    public OrchestratedPayment saveSucceededWithCompletion(OrchestratedPayment payment) {
        OrchestratedPayment saved = paymentRepository.save(payment);
        outboxService.enqueue(saved);
        return saved;
    }
}
