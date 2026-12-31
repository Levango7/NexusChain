package org.nexus.gateway.persistence;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V127 迁移语法与列形防线：渠道结果未知时持久化 failure_kind/failure_reason。
 */
@JdbcTest
@Tag("integration")
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:db/migration/V3__orchestration_tables.sql,classpath:db/migration/V127__orchestrated_payment_failure_outcome.sql"
})
class OrchestratedPaymentFailureOutcomeSchemaIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void v127AddsNullableFailureColumns() {
        Integer count = jdbc.queryForObject(
                "select count(*) from information_schema.columns "
                        + "where table_name = 'ORCHESTRATED_PAYMENTS' "
                        + "and column_name in ('FAILURE_KIND', 'FAILURE_REASON') "
                        + "and is_nullable = 'YES'",
                Integer.class);
        assertEquals(2, count);
    }
}
