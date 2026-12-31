package org.nexus.gateway.orchestration.outbox;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentOutboxGapRepairServiceTest {

    @Test
    void repairsMissingCompletionAndStatusWebhookRows() {
        OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        PaymentOutboxGapRepairService service = new PaymentOutboxGapRepairService(payments, outbox);
        OrchestratedPayment succeeded = new OrchestratedPayment();
        succeeded.setId("pay_done");
        succeeded.setStatus(OrchPaymentStatus.SUCCEEDED);
        OrchestratedPayment failed = new OrchestratedPayment();
        failed.setId("pay_failed");
        failed.setStatus(OrchPaymentStatus.FAILED);
        failed.setNotifyUrl("https://merchant.example/webhook");
        // 参数类型必须是 OrchPaymentStatus（实体属性类型）：2026-12-31 冷加载实测
        // String 形参在 Hibernate 7 严格校验下抛 InvalidDataAccessApiUsageException，
        // mock 传 String 掩盖了该断裂——本测试同步改为枚举形参。
        when(payments.findMissingOutboxRows(eq(OrchPaymentStatus.SUCCEEDED), any(),
                eq("PAYMENT_COMPLETED"), any()))
                .thenReturn(List.of(succeeded));
        when(payments.findMissingStatusWebhookOutboxRows(eq(OrchPaymentStatus.FAILED), any(),
                eq("PAYMENT_WEBHOOK_FAILED"), any())).thenReturn(List.of(failed));

        service.repairMissingOutboxRows();

        verify(outbox).enqueue(succeeded);
        verify(outbox).enqueueStatusWebhook(failed);
        verify(payments).findMissingOutboxRows(eq(OrchPaymentStatus.SUCCEEDED), any(),
                eq("PAYMENT_COMPLETED"), any());
    }

    @Test
    void oneRepairFailureDoesNotStopOtherStatuses() {
        OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
        PaymentCompletionOutboxService outbox = mock(PaymentCompletionOutboxService.class);
        PaymentOutboxGapRepairService service = new PaymentOutboxGapRepairService(payments, outbox);
        OrchestratedPayment succeeded = new OrchestratedPayment();
        succeeded.setId("pay_broken");
        when(payments.findMissingOutboxRows(any(OrchPaymentStatus.class), any(),
                anyString(), any()))
                .thenReturn(List.of(succeeded));
        doThrow(new RuntimeException("db down")).when(outbox).enqueue(succeeded);
        OrchestratedPayment processing = new OrchestratedPayment();
        processing.setId("pay_processing");
        when(payments.findMissingStatusWebhookOutboxRows(eq(OrchPaymentStatus.PROCESSING), any(),
                eq("PAYMENT_WEBHOOK_PROCESSING"), any())).thenReturn(List.of(processing));

        service.repairMissingOutboxRows();

        verify(outbox).enqueue(succeeded);
        verify(outbox).enqueueStatusWebhook(processing);
    }
}
