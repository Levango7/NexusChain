package org.nexus.gateway.persistence;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutbox;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxRepository;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * gap-repair 仓储查询的真 JPA 防线（2026-12-31 冷加载实测补）。
 *
 * <p>背景：{@code findMissingOutboxRows} 的 status 形参此前声明为 {@code String}，
 * 而实体属性 {@code p.status} 是 {@link OrchPaymentStatus} 枚举——Hibernate 7
 * （Boot 4）对 JPQL 参数做严格类型校验，运行期直接抛
 * {@code InvalidDataAccessApiUsageException}（"String is not assignable to
 * OrchPaymentStatus"），outbox gap-repair 定时任务每 60s 必失败。既有单测
 * （{@code PaymentOutboxGapRepairServiceTest}）mock 仓储传 String 恰好"能跑"，
 * 掩盖了该断裂——本 IT 用真 EntityManagerFactory 执行同一条 JPQL，形参类型
 * 漂移在测试期即红。</p>
 *
 * <p>设计口径：本防线只钉「查询语义 + 形参类型」，不做生产 DDL 对齐（那是
 * {@code SettlementPersistenceSchemaValidateIT} 的职责）。故用内嵌 H2 的
 * create-drop 建表、不加载迁移脚本——若按兄弟 IT 拉 V3/V123 等迁移，会引入
 * V123 的 MySQL 方言 INSERT IGNORE 与 alert_rules（V28）依赖、以及 validate
 * 模式下 OrchestratedPayment 全列（V4/V17/V84/V93/V121）与 routing_rules
 * （V15+V84）的连带建表要求，均与本防线无关。</p>
 */
@DataJpaTest
@ContextConfiguration(classes = {OutboxGapRepairQueriesIT.SliceConfig.class})
@TestPropertySource(properties = {
        // Boot 4 的 starter 补齐后 @DataJpaTest slice 也会加载 Flyway 自动配置
        // （见 SettlementPersistenceSchemaValidateIT 同款说明）：全量 MySQL 迁移
        // 在 H2 上解析失败，本防线不消费迁移，显式关闭。
        "spring.flyway.enabled=false"
})
class OutboxGapRepairQueriesIT {

    @Autowired
    private OrchestratedPaymentRepository payments;

    @Autowired
    private PaymentCompletionOutboxRepository outboxRepository;

    @Test
    void findMissingOutboxRows_executesWithEnumStatus_andFiltersByOutboxExistence() {
        assertNotNull(payments);
        // gap：SUCCEEDED 且无 outbox 行 —— 应命中
        persistedPayment("pay_gap", OrchPaymentStatus.SUCCEEDED, null);
        // 已有 PAYMENT_COMPLETED outbox 行 —— not exists 过滤应排除
        persistedPayment("pay_repaired", OrchPaymentStatus.SUCCEEDED,
                PaymentCompletionOutbox.EVENT_TYPE);

        List<OrchestratedPayment> missing = payments.findMissingOutboxRows(
                OrchPaymentStatus.SUCCEEDED, Instant.now().minusSeconds(3600),
                PaymentCompletionOutbox.EVENT_TYPE, PageRequest.of(0, 100));

        assertEquals(List.of("pay_gap"), missing.stream().map(OrchestratedPayment::getId).toList());
    }

    @Test
    void findMissingStatusWebhookOutboxRows_requiresNotifyUrl() {
        // FAILED、有 notifyUrl、无状态 webhook 行 —— 应命中
        persistedPayment("pay_hook", OrchPaymentStatus.FAILED, null);
        // FAILED 但 notifyUrl 为空 —— notifyUrl 过滤应排除
        OrchestratedPayment silent = persistedPayment("pay_silent", OrchPaymentStatus.FAILED, null);
        silent.setNotifyUrl(null);
        payments.save(silent);

        String eventType = PaymentCompletionOutbox.EVENT_TYPE_WEBHOOK_PREFIX
                + OrchPaymentStatus.FAILED.name();
        List<OrchestratedPayment> missing = payments.findMissingStatusWebhookOutboxRows(
                OrchPaymentStatus.FAILED, Instant.now().minusSeconds(3600),
                eventType, PageRequest.of(0, 100));

        assertEquals(List.of("pay_hook"), missing.stream().map(OrchestratedPayment::getId).toList());
    }

    private OrchestratedPayment persistedPayment(String id, OrchPaymentStatus status, String outboxEventType) {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId(id);
        p.setMerchantId(1L);
        p.setAmount(100);
        p.setCurrency("NEX");
        p.setStatus(status);
        p.setNotifyUrl("https://merchant.example/webhook");
        p.setCreatedAt(Instant.now());
        payments.save(p);
        if (outboxEventType != null) {
            PaymentCompletionOutbox row = new PaymentCompletionOutbox();
            row.setPaymentId(id);
            row.setEventType(outboxEventType);
            row.setPayload("{}");
            row.setStatus(PaymentCompletionOutbox.STATUS_SENT);
            row.setAttempts(1);
            row.setNextAttemptAt(LocalDateTime.now());
            row.setCreatedAt(LocalDateTime.now());
            outboxRepository.save(row);
        }
        return p;
    }

    /**
     * 防线专用切片配置：实体/仓储扫描收窄为 orchestration 的 model/outbox 包
     * （与 SettlementPersistenceSchemaValidateIT 的收窄口径一致，避免全量实体
     * 装配牵入其它自动配置）。
     */
    @Configuration
    @EntityScan(basePackages = {
            "org.nexus.gateway.orchestration.model",
            "org.nexus.gateway.orchestration.outbox"
    })
    @EnableJpaRepositories(basePackages = {
            "org.nexus.gateway.orchestration.repository",
            "org.nexus.gateway.orchestration.outbox"
    })
    static class SliceConfig {
    }
}
