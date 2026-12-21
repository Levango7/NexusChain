package org.nexus.gateway.orchestration.idempotency;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentRequestClaimServiceTest {

    private final PaymentRequestClaimRepository claims = mock(PaymentRequestClaimRepository.class);
    private final OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
    private final PaymentRequestClaimService service = new PaymentRequestClaimService(claims, payments);

    private static PaymentRequestClaim claim(String paymentId, LocalDateTime expiresAt) {
        PaymentRequestClaim claim = new PaymentRequestClaim();
        claim.setMerchantId(100L);
        claim.setRequestId("req-1");
        claim.setPaymentId(paymentId);
        claim.setCreatedAt(LocalDateTime.now().minusMinutes(1));
        claim.setExpiresAt(expiresAt);
        return claim;
    }

    @Test
    void firstInsertWinsTheDurableClaim() {
        when(claims.insertIgnore(eq(100L), eq("req-1"), eq("pay_new"), any(), any())).thenReturn(1);

        PaymentRequestClaimService.Acquisition result =
                service.tryAcquire(100L, "req-1", "pay_new");

        assertTrue(result.acquired());
        verify(claims, never()).findByMerchantIdAndRequestId(anyLong(), anyString());
    }

    @Test
    void uncommittedUnexpiredClaimReturnsInFlight() {
        when(claims.insertIgnore(eq(100L), eq("req-1"), eq("pay_new"), any(), any())).thenReturn(0);
        when(claims.findByMerchantIdAndRequestId(100L, "req-1"))
                .thenReturn(Optional.of(claim("pay_winner", LocalDateTime.now().plusMinutes(10))));
        when(payments.findById("pay_winner")).thenReturn(Optional.empty());
        when(payments.findByMerchantIdAndRequestId(100L, "req-1")).thenReturn(Optional.empty());

        PaymentRequestClaimService.Acquisition result =
                service.tryAcquire(100L, "req-1", "pay_new");

        assertFalse(result.acquired());
        assertNull(result.existingPaymentId());
        verify(claims, never()).deleteOwned(anyLong(), anyString(), anyString());
    }

    @Test
    void claimWinnerAlreadyCommittedPaymentIsReplayedNotReexecuted() {
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_winner");
        when(claims.insertIgnore(eq(100L), eq("req-1"), eq("pay_new"), any(), any())).thenReturn(0);
        when(claims.findByMerchantIdAndRequestId(100L, "req-1"))
                .thenReturn(Optional.of(claim("pay_winner", LocalDateTime.now().plusMinutes(10))));
        when(payments.findById("pay_winner")).thenReturn(Optional.of(payment));

        PaymentRequestClaimService.Acquisition result =
                service.tryAcquire(100L, "req-1", "pay_new");

        assertFalse(result.acquired());
        assertEquals("pay_winner", result.existingPaymentId());
    }

    @Test
    void expiredClaimWithNoPaymentCanBeConditionallyReclaimed() {
        when(claims.insertIgnore(eq(100L), eq("req-1"), eq("pay_new"), any(), any())).thenReturn(0, 1);
        when(claims.findByMerchantIdAndRequestId(100L, "req-1"))
                .thenReturn(Optional.of(claim("pay_crashed", LocalDateTime.now().minusMinutes(1))));
        when(payments.findById("pay_crashed")).thenReturn(Optional.empty());
        when(payments.findByMerchantIdAndRequestId(100L, "req-1")).thenReturn(Optional.empty());
        when(claims.deleteOwned(100L, "req-1", "pay_crashed")).thenReturn(1);

        PaymentRequestClaimService.Acquisition result =
                service.tryAcquire(100L, "req-1", "pay_new");

        assertTrue(result.acquired());
        verify(claims).deleteOwned(100L, "req-1", "pay_crashed");
    }

    @Test
    void releaseDeletesOnlyUncommittedOwnClaim() {
        when(payments.findById("pay_new")).thenReturn(Optional.empty());
        when(payments.findByMerchantIdAndRequestId(100L, "req-1")).thenReturn(Optional.empty());
        service.release(100L, "req-1", "pay_new");
        verify(claims).deleteOwned(100L, "req-1", "pay_new");

        OrchestratedPayment committed = new OrchestratedPayment();
        committed.setId("pay_new");
        when(payments.findById("pay_new")).thenReturn(Optional.of(committed));
        service.release(100L, "req-1", "pay_new");
        verify(claims, times(1)).deleteOwned(100L, "req-1", "pay_new");
    }

    @Test
    void cleanupDeletesOnlyExpiredOrphanClaims() {
        PaymentRequestClaim orphan = claim("pay_crashed", LocalDateTime.now().minusMinutes(5));
        PaymentRequestClaim committed = claim("pay_live", LocalDateTime.now().minusMinutes(5));
        committed.setMerchantId(200L);
        committed.setRequestId("req-2");
        when(claims.findTop100ByExpiresAtBeforeOrderByIdAsc(any())).thenReturn(List.of(orphan, committed));
        when(payments.findById("pay_crashed")).thenReturn(Optional.empty());
        when(payments.findById("pay_live")).thenReturn(Optional.of(new OrchestratedPayment()));
        when(payments.findByMerchantIdAndRequestId(100L, "req-1")).thenReturn(Optional.empty());
        when(claims.deleteOwned(100L, "req-1", "pay_crashed")).thenReturn(1);

        int removed = service.purgeExpiredOrphanClaims();

        assertEquals(1, removed);
        verify(claims).deleteOwned(100L, "req-1", "pay_crashed");
        verify(claims, never()).deleteOwned(eq(200L), anyString(), anyString());
    }
}
