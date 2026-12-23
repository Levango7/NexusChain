package org.nexus.gateway.recovery;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.nexus.gateway.refund.LegacyRefundMigrationService;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LegacyRefundLinkEndpointTest {

    private final LegacyRefundMigrationService migrationService =
            mock(LegacyRefundMigrationService.class);
    private final RecoveryAdminController controller = new RecoveryAdminController(
            mock(ManualClearingRecoveryService.class),
            mock(org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService.class),
            mock(ManualRefundRecoveryService.class),
            mock(RecoveryDiagnosticsService.class),
            mock(LegacyRefundDrainService.class),
            migrationService);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
    private final UsernamePasswordAuthenticationToken admin =
            new UsernamePasswordAuthenticationToken("admin", null, List.of());

    @Test
    void linkRequiresConfirmedTrueBeforeCallingService() throws Exception {
        mvc.perform(post("/api/v1/recovery-admin/legacy-refunds/9/link")
                        .principal(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"migrationType\":\"LEGACY_EXECUTED_BACKFILL\","
                                + "\"orchestratedPaymentId\":\"pay_1\",\"confirmed\":false}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(migrationService);
    }

    @Test
    void confirmedLinkBindsRequestAndUsesAuthenticatedActor() throws Exception {
        when(migrationService.link(9L,
                LegacyRefundMigrationService.MigrationType.LEGACY_EXECUTED_BACKFILL,
                "pay_1", null, "checked tx", "admin"))
                .thenReturn(Map.of("legacyRefundId", 9, "migrationType", "LEGACY_EXECUTED_BACKFILL"));

        mvc.perform(post("/api/v1/recovery-admin/legacy-refunds/9/link")
                        .principal(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"migrationType\":\"LEGACY_EXECUTED_BACKFILL\","
                                + "\"orchestratedPaymentId\":\"pay_1\",\"note\":\"checked tx\","
                                + "\"confirmed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.legacyRefundId").value(9))
                .andExpect(jsonPath("$.migrationType").value("LEGACY_EXECUTED_BACKFILL"));

        verify(migrationService).link(9L,
                LegacyRefundMigrationService.MigrationType.LEGACY_EXECUTED_BACKFILL,
                "pay_1", null, "checked tx", "admin");
    }

    @Test
    void migrationSummaryRouteReturnsServiceSummary() throws Exception {
        when(migrationService.summary()).thenReturn(Map.of("total", 2));

        mvc.perform(get("/api/v1/recovery-admin/legacy-refunds/migrations/summary")
                        .principal(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
    }
}
