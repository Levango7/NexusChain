package org.nexus.gateway.recovery;

import org.junit.jupiter.api.Test;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManualClearingRecoveryServiceTest {

    private final ClearingOrderRepository repository = mock(ClearingOrderRepository.class);
    private final Ledger ledger = mock(Ledger.class);
    private final ManualClearingRecoveryService service =
            new ManualClearingRecoveryService(repository, ledger);

    private ClearingOrder processingOrder() {
        ClearingOrder order = new ClearingOrder();
        order.setOrderId("clr_manual_1");
        order.setMerchantId("100");
        order.setAmount(new BigDecimal("10"));
        order.setCurrency("USD");
        order.setStatus(ClearingOrder.OrderStatus.PROCESSING);
        order.setClaimedAt(java.time.Instant.now().minusSeconds(3600));
        return order;
    }

    @Test
    void settledClosesOrderWithoutSecondBooking() {
        ClearingOrder order = processingOrder();
        when(repository.findByIdForUpdate("clr_manual_1")).thenReturn(Optional.of(order));
        when(ledger.hasSettlementEntries("clr_manual_1")).thenReturn(true);
        when(repository.save(order)).thenReturn(order);

        ClearingOrder result = service.resolve(
                "clr_manual_1", "SETTLED", "0xtx", "confirmed on chain", true, "admin");

        assertEquals(ClearingOrder.OrderStatus.SETTLED, result.getStatus());
        assertEquals("0xtx", result.getSettlementTxHash());
        verify(ledger, never()).reverseSettlement(any(), any(), any());
        verify(ledger, never()).bookSettlement(any(), any(), any());
    }

    @Test
    void failedReversedReversesBookedLedgerExactlyOnce() {
        ClearingOrder order = processingOrder();
        when(repository.findByIdForUpdate("clr_manual_1")).thenReturn(Optional.of(order));
        when(ledger.hasSettlementEntries("clr_manual_1")).thenReturn(true);
        when(ledger.hasSettlementEntries("clr_manual_1:REV")).thenReturn(false);
        when(repository.save(order)).thenReturn(order);

        ClearingOrder result = service.resolve(
                "clr_manual_1", "FAILED_REVERSED", null, "confirmed not broadcast", true, "admin");

        assertEquals(ClearingOrder.OrderStatus.FAILED, result.getStatus());
        verify(ledger).reverseSettlement("100", new BigDecimal("10"), "clr_manual_1");
        verify(ledger, never()).bookSettlement(any(), any(), any());
    }

    @Test
    void failedReversedDoesNotDoubleReverseWhenReversalAlreadyExists() {
        ClearingOrder order = processingOrder();
        when(repository.findByIdForUpdate("clr_manual_1")).thenReturn(Optional.of(order));
        when(ledger.hasSettlementEntries("clr_manual_1")).thenReturn(true);
        when(ledger.hasSettlementEntries("clr_manual_1:REV")).thenReturn(true);
        when(repository.save(order)).thenReturn(order);

        ClearingOrder result = service.resolve(
                "clr_manual_1", "FAILED_REVERSED", null, "already reversed", true, "admin");

        assertEquals(ClearingOrder.OrderStatus.FAILED, result.getStatus());
        verify(ledger, never()).reverseSettlement(any(), any(), any());
    }

    @Test
    void requiresExplicitConfirmationReasonAndAction() {
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "SETTLED", "0xtx", "reason", false, "admin"))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "SETTLED", "0xtx", " ", true, "admin"))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "SETTLED", null, "reason", true, "admin"))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "RETRY", null, "reason", true, "admin"))
                .getStatusCode().value());
        verifyNoInteractions(repository, ledger);
    }

    @Test
    void refusesNonProcessingAndOrdersWithoutLedgerEntries() {
        ClearingOrder pending = processingOrder();
        pending.setStatus(ClearingOrder.OrderStatus.PENDING);
        when(repository.findByIdForUpdate("clr_manual_1")).thenReturn(Optional.of(pending));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "SETTLED", "0xtx", "reason", true, "admin"))
                .getStatusCode().value());

        ClearingOrder processing = processingOrder();
        when(repository.findByIdForUpdate("clr_manual_1")).thenReturn(Optional.of(processing));
        when(ledger.hasSettlementEntries("clr_manual_1")).thenReturn(false);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.resolve("clr_manual_1", "SETTLED", "0xtx", "reason", true, "admin"))
                .getStatusCode().value());
        verify(repository, never()).save(any());
    }
}
