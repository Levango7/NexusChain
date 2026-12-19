package org.nexus.gateway.orchestration.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.webhook.WebhookUrlValidator;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * R11：{@link WebhookDeliveryService#enqueue} 入队语义测试。
 *
 * <p>入队只落 {@code PENDING} 记录（{@code nextAttemptAt=now}）并立即返回，
 * 不得发起 HTTP 调用；校验顺序与 {@code deliver} 一致。
 */
class WebhookEnqueueTest {

    private static final String SECRET = "test_webhook_secret";
    private static final String NOTIFY_URL = "https://merchant.example/webhook";

    private WebhookDeliveryRepository repository;
    private WebhookRetryService retryService;
    private DeadLetterSender deadLetterSender;
    private RestTemplate restTemplate;
    private WebhookUrlValidator urlValidator;
    private WebhookDeliveryService service;

    @BeforeEach
    void setUp() {
        repository = mock(WebhookDeliveryRepository.class);
        retryService = mock(WebhookRetryService.class);
        deadLetterSender = mock(DeadLetterSender.class);
        restTemplate = mock(RestTemplate.class);
        urlValidator = mock(WebhookUrlValidator.class);
        when(repository.save(any(WebhookDeliveryRecord.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        service = createService("OPTIMISTIC");
    }

    private WebhookDeliveryService createService(String finalityThreshold) {
        return new WebhookDeliveryService(
                repository, retryService, new WebhookSignatureService(), deadLetterSender,
                restTemplate, new ObjectMapper(), SECRET, urlValidator, finalityThreshold);
    }

    private Map<String, Object> payload() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", "payment.succeeded");
        m.put("payment_id", "pay_001");
        m.put("amount", 10000L);
        return m;
    }

    @Test
    @DisplayName("enqueue: 只落 PENDING 记录并立即返回，不发起 HTTP")
    void enqueue_persistsPendingWithoutHttp() {
        when(repository.findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(anyString(), anyString())).thenReturn(Optional.empty());

        WebhookDeliveryRecord record = service.enqueue(
                "pay_001", 1001L, NOTIFY_URL, payload(), "payment.succeeded");

        assertNotNull(record);
        assertEquals(WebhookDeliveryStatus.PENDING, record.getStatus());
        assertEquals(0, record.getAttemptCount());
        assertNotNull(record.getNextAttemptAt(), "入队应立即到期（nextAttemptAt=now）");
        assertEquals("pay_001", record.getPaymentId());
        verify(repository).save(any(WebhookDeliveryRecord.class));
        verify(restTemplate, never())
                .exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class));
    }

    @Test
    @DisplayName("enqueue: 空 notifyUrl 返回 null，不落库")
    void enqueue_emptyNotifyUrl_returnsNull() {
        assertNull(service.enqueue("pay_002", 1001L, null, payload(), "payment.succeeded"));
        assertNull(service.enqueue("pay_002", 1001L, "  ", payload(), "payment.succeeded"));
        verify(repository, never()).save(any(WebhookDeliveryRecord.class));
    }

    @Test
    @DisplayName("enqueue: SSRF 校验失败抛异常，不落库")
    void enqueue_ssrfRejected_throws() {
        doThrow(new IllegalArgumentException("blocked internal address"))
                .when(urlValidator).validate(NOTIFY_URL);

        assertThrows(IllegalArgumentException.class, () -> service.enqueue(
                "pay_003", 1001L, NOTIFY_URL, payload(), "payment.succeeded"));
        verify(repository, never()).save(any(WebhookDeliveryRecord.class));
    }

    @Test
    @DisplayName("enqueue: finality 低于阈值返回 null，不落库")
    void enqueue_finalitySuppressed_returnsNull() {
        WebhookDeliveryService finalizedService = createService("FINALIZED");
        Map<String, Object> payload = payload();
        payload.put("finalityStatus", "OPTIMISTIC");

        assertNull(finalizedService.enqueue(
                "pay_004", 1001L, NOTIFY_URL, payload, "payment.succeeded"));
        verify(repository, never()).findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(anyString(), anyString());
        verify(repository, never()).save(any(WebhookDeliveryRecord.class));
    }

    @Test
    @DisplayName("enqueue: 去重命中返回既有记录，不重复落库")
    void enqueue_dedupHit_returnsExisting() {
        WebhookDeliveryRecord existing = new WebhookDeliveryRecord();
        existing.setDeliveryId("existing_001");
        existing.setPaymentId("pay_005");
        when(repository.findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(eq("pay_005"), eq("payment.succeeded")))
                .thenReturn(Optional.of(existing));

        WebhookDeliveryRecord record = service.enqueue(
                "pay_005", 1001L, NOTIFY_URL, payload(), "payment.succeeded");

        assertSame(existing, record);
        verify(repository, never()).save(any(WebhookDeliveryRecord.class));
        verify(restTemplate, never())
                .exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class));
    }

    @Test
    @DisplayName("enqueue: 最新记录已 DELIVERED → 返回既有记录，不重复落库")
    void enqueue_deliveredHit_returnsExisting() {
        WebhookDeliveryRecord delivered = new WebhookDeliveryRecord();
        delivered.setDeliveryId("delivered_001");
        delivered.setStatus(WebhookDeliveryStatus.DELIVERED);

        when(repository.findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(
                eq("pay_006"), eq("payment.succeeded")))
                .thenReturn(Optional.of(delivered));

        WebhookDeliveryRecord record = service.enqueue(
                "pay_006", 1001L, NOTIFY_URL, payload(), "payment.succeeded");
        assertSame(delivered, record);
        verify(repository, never()).save(any(WebhookDeliveryRecord.class));
    }

    @Test
    @DisplayName("enqueue: 最新记录 DEAD_LETTER → 允许新建一条重试记录（at-least-once）")
    void enqueue_deadLetterAllowsFreshRecord() {
        WebhookDeliveryRecord dead = new WebhookDeliveryRecord();
        dead.setDeliveryId("dead_001");
        dead.setStatus(WebhookDeliveryStatus.DEAD_LETTER);

        when(repository.findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(
                eq("pay_007"), eq("payment.succeeded")))
                .thenReturn(Optional.of(dead));

        WebhookDeliveryRecord record = service.enqueue(
                "pay_007", 1001L, NOTIFY_URL, payload(), "payment.succeeded");
        assertNotNull(record);
        assertEquals(WebhookDeliveryStatus.PENDING, record.getStatus());
        assertEquals("payment.succeeded", record.getEventType());
        assertEquals("pay_007:payment.succeeded", record.getActiveKey());
        verify(repository).save(any(WebhookDeliveryRecord.class));
    }

    @Test
    @DisplayName("enqueue: active_key 唯一约束竞态 → 复用赢家记录")
    void enqueue_activeKeyRaceReusesWinner() {
        WebhookDeliveryRecord winner = new WebhookDeliveryRecord();
        winner.setDeliveryId("winner_001");
        winner.setPaymentId("pay_008");
        winner.setEventType("payment.succeeded");
        winner.setStatus(WebhookDeliveryStatus.PENDING);

        when(repository.findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(
                eq("pay_008"), eq("payment.succeeded")))
                .thenReturn(Optional.empty(), Optional.of(winner));
        when(repository.save(any(WebhookDeliveryRecord.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate active_key"));

        WebhookDeliveryRecord record = service.enqueue(
                "pay_008", 1001L, NOTIFY_URL, payload(), "payment.succeeded");

        assertSame(winner, record);
    }
}