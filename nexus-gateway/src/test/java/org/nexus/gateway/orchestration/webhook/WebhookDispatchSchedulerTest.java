package org.nexus.gateway.orchestration.webhook;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * R11：{@link WebhookDispatchScheduler} 调度语义测试。
 *
 * <p>覆盖到期取数、空批跳过、单条异常不中断整批，以及 ShedLock/Scheduled 注解契约
 * （锁名 {@code webhookDispatcher}、{@code PT30M/PT5S}、轮询间隔配置键）。
 */
class WebhookDispatchSchedulerTest {

    private WebhookDeliveryRepository repository;
    private WebhookDeliveryService deliveryService;
    private WebhookDispatchScheduler scheduler;

    @BeforeEach
    void setUp() {
        repository = mock(WebhookDeliveryRepository.class);
        deliveryService = mock(WebhookDeliveryService.class);
        scheduler = new WebhookDispatchScheduler(repository, deliveryService);
    }

    private WebhookDeliveryRecord record(String id, WebhookDeliveryStatus status) {
        WebhookDeliveryRecord record = new WebhookDeliveryRecord();
        record.setDeliveryId(id);
        record.setPaymentId("pay_" + id);
        record.setStatus(status);
        record.setAttemptCount(0);
        record.setNextAttemptAt(Instant.now().minusSeconds(1));
        return record;
    }

    @Test
    @DisplayName("dispatchDue: 逐条对到期记录执行 attemptOnce")
    @SuppressWarnings("unchecked")
    void dispatchDue_processesDueRecords() {
        WebhookDeliveryRecord pending = record("d1", WebhookDeliveryStatus.PENDING);
        WebhookDeliveryRecord retrying = record("d2", WebhookDeliveryStatus.RETRYING);
        when(repository.findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                any(Collection.class), any(Instant.class)))
                .thenReturn(List.of(pending, retrying));

        scheduler.dispatchDue();

        verify(deliveryService).attemptOnce(pending);
        verify(deliveryService).attemptOnce(retrying);
    }

    @Test
    @DisplayName("dispatchDue: 扫描 PENDING 与 RETRYING 两类状态")
    @SuppressWarnings("unchecked")
    void dispatchDue_scansPendingAndRetrying() {
        when(repository.findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                any(Collection.class), any(Instant.class)))
                .thenReturn(List.of());

        scheduler.dispatchDue();

        org.mockito.ArgumentCaptor<Collection<WebhookDeliveryStatus>> captor =
                org.mockito.ArgumentCaptor.forClass(Collection.class);
        verify(repository).findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                captor.capture(), any(Instant.class));
        assertTrue(captor.getValue().contains(WebhookDeliveryStatus.PENDING));
        assertTrue(captor.getValue().contains(WebhookDeliveryStatus.RETRYING));
        assertEquals(2, captor.getValue().size(), "只应扫描 PENDING/RETRYING，不含终态");
    }

    @Test
    @DisplayName("dispatchDue: 空批不调用投递")
    @SuppressWarnings("unchecked")
    void dispatchDue_emptyBatch_skips() {
        when(repository.findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                any(Collection.class), any(Instant.class)))
                .thenReturn(List.of());

        scheduler.dispatchDue();

        verifyNoInteractions(deliveryService);
    }

    @Test
    @DisplayName("dispatchDue: 单条异常不中断同批其余记录")
    @SuppressWarnings("unchecked")
    void dispatchDue_singleFailureDoesNotAbortBatch() {
        WebhookDeliveryRecord broken = record("d_broken", WebhookDeliveryStatus.PENDING);
        WebhookDeliveryRecord healthy = record("d_healthy", WebhookDeliveryStatus.RETRYING);
        when(repository.findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                any(Collection.class), any(Instant.class)))
                .thenReturn(List.of(broken, healthy));
        doThrow(new IllegalStateException("corrupted payload")).when(deliveryService).attemptOnce(broken);

        scheduler.dispatchDue();

        verify(deliveryService).attemptOnce(healthy);
    }

    @Test
    @DisplayName("注解契约: ShedLock 名称/时长与轮询间隔配置键")
    void schedulerAnnotationsMatchContract() throws NoSuchMethodException {
        SchedulerLock lock = WebhookDispatchScheduler.class.getMethod("dispatchDue")
                .getAnnotation(SchedulerLock.class);
        assertNotNull(lock, "调度方法必须挂 @SchedulerLock");
        assertEquals("webhookDispatcher", lock.name());
        assertEquals("PT30M", lock.lockAtMostFor());
        assertEquals("PT5S", lock.lockAtLeastFor());

        Scheduled scheduled = WebhookDispatchScheduler.class.getMethod("dispatchDue")
                .getAnnotation(Scheduled.class);
        assertNotNull(scheduled, "调度方法必须挂 @Scheduled");
        assertEquals("${nexus.webhook.dispatch.poll-interval-ms:5000}", scheduled.fixedDelayString());
    }
}