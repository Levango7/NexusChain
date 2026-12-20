package org.nexus.gateway.fundreport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManualPayoutTaskServiceTest {

    private static ManualPayoutTask task(String reference, ManualPayoutTask.Status status, String bankRef) {
        ManualPayoutTask task = new ManualPayoutTask();
        task.setReference(reference);
        task.setTicket("MANUAL_PAYOUT_" + reference);
        task.setMerchantId(700L);
        task.setAccountType("BANK_CARD");
        task.setAccountNo("6222020202028888");
        task.setAccountName("商户口径公司");
        task.setAmount(new BigDecimal("100.00"));
        task.setStatus(status);
        task.setBankRef(bankRef);
        task.setCreatedAt(LocalDateTime.now());
        return task;
    }

    @Test
    @DisplayName("PENDING 核销：PENDING → SETTLED，回填 bankRef/settledBy")
    void confirmPendingTask() {
        ManualPayoutTaskRepository repository = mock(ManualPayoutTaskRepository.class);
        ManualPayoutTask pending = task("REF1", ManualPayoutTask.Status.PENDING, null);
        ManualPayoutTask settled = task("REF1", ManualPayoutTask.Status.SETTLED, "BANK-001");
        settled.setSettledBy("ops");
        when(repository.findByReference("REF1")).thenReturn(Optional.of(pending), Optional.of(settled));
        when(repository.transition(eq("REF1"), eq(ManualPayoutTask.Status.PENDING),
                eq(ManualPayoutTask.Status.SETTLED), eq("BANK-001"), eq("ops"), any(LocalDateTime.class)))
                .thenReturn(1);
        ManualPayoutTaskService service = new ManualPayoutTaskService(repository);

        ManualPayoutTask result = service.confirm("REF1", "BANK-001", "ops");

        assertEquals(ManualPayoutTask.Status.SETTLED, result.getStatus());
        assertEquals("BANK-001", result.getBankRef());
        verify(repository).transition(eq("REF1"), eq(ManualPayoutTask.Status.PENDING),
                eq(ManualPayoutTask.Status.SETTLED), eq("BANK-001"), eq("ops"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("已核销同 bankRef：幂等返回，不重复 transition")
    void confirmAlreadySettledSameBankRefIsIdempotent() {
        ManualPayoutTaskRepository repository = mock(ManualPayoutTaskRepository.class);
        ManualPayoutTask settled = task("REF1", ManualPayoutTask.Status.SETTLED, "BANK-001");
        when(repository.findByReference("REF1")).thenReturn(Optional.of(settled));
        ManualPayoutTaskService service = new ManualPayoutTaskService(repository);

        ManualPayoutTask result = service.confirm("REF1", "BANK-001", "ops");

        assertEquals(settled, result);
        verify(repository, never()).transition(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("已核销不同 bankRef：冲突，不覆盖首次留痕")
    void confirmAlreadySettledDifferentBankRefConflicts() {
        ManualPayoutTaskRepository repository = mock(ManualPayoutTaskRepository.class);
        ManualPayoutTask settled = task("REF1", ManualPayoutTask.Status.SETTLED, "BANK-001");
        when(repository.findByReference("REF1")).thenReturn(Optional.of(settled));
        ManualPayoutTaskService service = new ManualPayoutTaskService(repository);

        assertThrows(IllegalStateException.class, () -> service.confirm("REF1", "BANK-002", "ops"));
        verify(repository, never()).transition(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("非法 status / bankRef：参数错误")
    void invalidInputsFail() {
        ManualPayoutTaskRepository repository = mock(ManualPayoutTaskRepository.class);
        ManualPayoutTaskService service = new ManualPayoutTaskService(repository);

        assertThrows(IllegalArgumentException.class, () -> service.list("UNKNOWN"));
        assertThrows(IllegalArgumentException.class, () -> service.confirm("REF1", "", "ops"));
        assertThrows(IllegalArgumentException.class, () -> service.confirm("REF1", "BANK-001", " "));
    }
}
