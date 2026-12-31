package org.nexus.gateway.persistence;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutbox;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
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
 * <p>建表机制同 {@link SettlementPersistenceSchemaValidateIT}：@DataJpaTest 是
 * JPA slice，用 spring.sql.init 执行生产迁移文件（V3 支付表 + V117 outbox 表 +
 * V123 gap-repair 索引），先于 EntityManagerFactory 装配。</p>
 */
@DataJpaTest
@ContextConfiguration(classes = {OutboxGapRepairQueriesIT.SliceConfig.class})
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:db/migration/V3__orchestration_tables.sql,classpath:db/migration/V117__payment_completion_outbox.sql,classpath:db/migration/V123__outbox_gap_repair_and_clearing_alert.sql",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class OutboxGapRepairQueriesIT {

    @Autowired
    private OrchestratedPaymentRepository payments;

    @Test
    void findMissingOutboxRows_executesWithEnumStatus_andFiltersByOutboxExistence() {
        assertNotNull(payments);
        OrchestratedPayment done = persistedPayment("pay_gap", OrchPaymentStatus.SUCCEEDED, null);
        // 已有 outbox 行的支付不应命中（not exists 过滤）
        OrchestratedPayment repaired = persistedPayment("pay_done", OrchPaymentStatus.SUCCEEDED, "PAYMENT_COMPLETED");

        List<OrchestratedPayment> missing = payments.findMissingOutboxRows(
                OrchPaymentStatus.SUCCEEDED, Instant.now().minusSeconds(3600),
                PaymentCompletionOutbox.EVENT_TYPE,
                org.springframework.data.domain.PageRequest.of(0, 100));

        assertEquals(List.of("pay_gap"), missing.stream().map(OrchestratedPayment::getId).toList());
    }

    @Test
    void findMissingStatusWebhookOutboxRows_requiresNotifyUrl() {
        persistedPayment("pay_hook", OrchPaymentStatus.FAILED, "PAYMENT_WEBHOOK_FAILED");
        // notifyUrl 为空的支付不产生状态 webhook，不应命中
        OrchestratedPayment silent = persistedPayment("pay_silent", OrchPaymentStatus.FAILED,
                "PAYMENT_WEBHOOK_FAILED");
        silent.setNotifyUrl(null);
        payments.save(silent);

        List<OrchestratedPayment> missing = payments.findMissingStatusWebhookOutboxRows(
                OrchPaymentStatus.FAILED, Instant.now().minusSeconds(3600),
                "PAYMENT_WEBHOOK_FAILED", org.springframework.data.domain.PageRequest.of(0, 100));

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
            row.setNextAttemptAt(java.time.LocalDateTime.now());
            row.setCreatedAt(java.time.LocalDateTime.now());
            outboxRepository.save(row);
        }
        return p;
    }

    @Autowired
    private org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxRepository outboxRepository;

    /**
     * 防线专用切片配置：实体/仓储扫描收窄为 orchestration 的 model/outbox 包，
     * 不扫 gateway 全实体（Boot 4 slice 下全量实体装配会牵入其它自动配置）。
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
