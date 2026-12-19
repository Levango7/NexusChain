package org.nexus.gateway.orchestration.webhook;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Webhook 投递记录 Repository（P4-T5）。
 *
 * @since Phase 4 - P4-T5 Webhook 重试与死信队列增强
 */
@Repository
public interface WebhookDeliveryRepository extends JpaRepository<WebhookDeliveryRecord, String> {

    /** 按支付 ID 查询投递记录（一个支付可能有多次状态变更投递）。 */
    List<WebhookDeliveryRecord> findByPaymentId(String paymentId);

    /** 按支付 ID 查询最新一条投递记录。 */
    Optional<WebhookDeliveryRecord> findFirstByPaymentIdOrderByCreatedAtDesc(String paymentId);

    /** 按商户 ID 分页查询投递记录。 */
    Page<WebhookDeliveryRecord> findByMerchantId(Long merchantId, Pageable pageable);

    /** 按商户 ID + 状态分页查询。 */
    Page<WebhookDeliveryRecord> findByMerchantIdAndStatus(Long merchantId, WebhookDeliveryStatus status, Pageable pageable);

    /** 按状态查询（用于监控/统计）。 */
    List<WebhookDeliveryRecord> findByStatus(WebhookDeliveryStatus status);

    /** 按状态分页查询。 */
    Page<WebhookDeliveryRecord> findByStatus(WebhookDeliveryStatus status, Pageable pageable);

    /**
     * 按支付 ID + 事件类型查询最新一条投递（去重：同一支付同一事件只投递一次）。
     *
     * <p>第二参数是 {@code event_type} 列，不是 {@code status} 列；旧实现把事件名
     * 传给状态列导致查询恒不命中、去重失效。</p>
     */
    Optional<WebhookDeliveryRecord> findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(
            String paymentId, String eventType);

    /** 按有效投递唯一键查询（多副本/重投冲突检查）。 */
    Optional<WebhookDeliveryRecord> findByActiveKey(String activeKey);

    /**
     * 独立调度器的取数查询（R11）：取到期记录，批量上限 50。
     *
     * <p>按 {@code next_attempt_at ASC} 排序，保证先到期的记录先投递；
     * 配合 {@code idx_wd_status_next} 索引避免全表扫描。</p>
     */
    List<WebhookDeliveryRecord> findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
            Collection<WebhookDeliveryStatus> statuses, Instant now);

    /**
     * 按 deliveryId + eventId 查询（Wave 8-A5 幂等校验）。
     * eventId 存储在 payload 的 "event" 字段中，此处通过 deliveryId 关联查询。
     */
    Optional<WebhookDeliveryRecord> findByDeliveryIdAndPaymentId(String deliveryId, String paymentId);

    /** 查询已成功投递的记录（幂等校验：避免重复投递）。 */
    Optional<WebhookDeliveryRecord> findByPaymentIdAndStatusAndDeliveryId(
            String paymentId, String status, String deliveryId);
}