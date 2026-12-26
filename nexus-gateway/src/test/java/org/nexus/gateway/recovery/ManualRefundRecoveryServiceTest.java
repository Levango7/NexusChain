package org.nexus.gateway.recovery;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundStateService;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManualRefundRecoveryServiceTest {

    private final OrchestratedRefundRepository repository = mock(OrchestratedRefundRepository.class);
    private final OrchestratedRefundStateService state = mock(OrchestratedRefundStateService.class);
    private final ManualRefundRecoveryService service = new ManualRefundRecoveryService(repository, state);

    private OrchestratedRefund refund(String status) {
        OrchestratedRefund refund = new OrchestratedRefund();
        refund.setId("rf_1");
        refund.setPaymentId("pay_1");
        refund.setStatus(status);
        refund.setConnectorRefundId("connector_existing");
        return refund;
    }

    @Test
    void succeedsPendingRefundUsingProvidedOrExistingConnectorRefundId() {
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PENDING_CONFIRMATION);
        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(state.succeed("rf_1", "connector_evidence")).thenReturn(pending);

        service.resolve("rf_1", "succeeded", " connector_evidence ", "PSP evidence", true, "admin");

        verify(state).succeed("rf_1", "connector_evidence");
        verify(state, never()).fail(any(), any());

        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(refund(
                OrchestratedRefund.STATUS_PENDING_APPROVAL)));
        when(state.succeed("rf_1", "connector_existing")).thenReturn(pending);
        service.resolve("rf_1", "SUCCEEDED", null, "manual evidence", true, "admin");
        verify(state).succeed("rf_1", "connector_existing");
    }

    @Test
    void failedMarksRefundFailedWithoutCallingConnector() {
        OrchestratedRefund pending = refund(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(pending));
        when(state.fail("rf_1", "manual: rejected by CRM")).thenReturn(pending);

        service.resolve("rf_1", "FAILED", null, "rejected by CRM", true, "admin");

        verify(state).fail("rf_1", "manual: rejected by CRM");
        verify(state, never()).succeed(any(), any());
    }

    @Test
    void refusesNonPendingRefundAndMissingConfirmationOrReason() {
        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(
                refund(OrchestratedRefund.STATUS_SUCCEEDED)));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.resolve("rf_1", "SUCCEEDED", null, "done", true, "admin"))
                .getStatusCode().value());

        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("rf_1", "SUCCEEDED", null, "done", false, "admin"))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("rf_1", "SUCCEEDED", null, " ", true, "admin"))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("rf_1", "CANCELLED", null, "done", true, "admin"))
                .getStatusCode().value());
        verify(state, never()).succeed(any(), any());
        verify(state, never()).fail(any(), any());
    }

    @Test
    void freshProcessingIsRejectedButStaleProcessingCanBeResolvedWithEvidence() {
        OrchestratedRefund fresh = refund(OrchestratedRefund.STATUS_PROCESSING);
        fresh.setUpdatedAt(Instant.now());
        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(fresh));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.resolve("rf_1", "FAILED", null, "still in flight", true, "admin"))
                .getStatusCode().value());

        OrchestratedRefund stale = refund(OrchestratedRefund.STATUS_PROCESSING);
        stale.setUpdatedAt(Instant.now().minusSeconds(901));
        when(repository.findByIdForUpdate("rf_1")).thenReturn(Optional.of(stale));
        when(state.succeed("rf_1", "connector_existing")).thenReturn(stale);

        service.resolve("rf_1", "SUCCEEDED", null, "PSP confirmed after manual check",
                true, "admin");

        verify(state).succeed("rf_1", "connector_existing");
        verify(state, never()).fail(any(), any());
    }
}
