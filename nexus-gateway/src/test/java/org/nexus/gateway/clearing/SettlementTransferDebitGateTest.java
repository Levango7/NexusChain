package org.nexus.gateway.clearing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.account.AccountOperationType;
import org.nexus.gateway.account.AccountService;
import org.nexus.gateway.account.MerchantAccount;
import org.nexus.gateway.account.MerchantAccountRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * DEBIT 划拨闸门单测：默认拒绝、余额变更前 fail-closed；CREDIT 不受影响；
 * 显式开启后 DEBIT 才允许走既有 withdraw 路径。
 */
class SettlementTransferDebitGateTest {

    @Test
    @DisplayName("默认配置 DEBIT：在落记录/动账前抛错（存量 PENDING DEBIT 行也不会扣款）")
    void debitIsDisabledByDefault() {
        ClearingSettlementRecordRepository recordRepository = mock(ClearingSettlementRecordRepository.class);
        AccountService accountService = mock(AccountService.class);
        MerchantAccountRepository accountRepository = mock(MerchantAccountRepository.class);
        SettlementTransferService service =
                new SettlementTransferService(recordRepository, accountService, accountRepository);

        assertThrows(IllegalStateException.class, () -> service.executeSettlementTransfer(
                9L, new BigDecimal("10.00"), "B-DEBIT", "DEBIT"));
        verifyNoInteractions(recordRepository, accountService, accountRepository);
    }

    @Test
    @DisplayName("CREDIT 划拨仍正常记账（闸门只拦 DEBIT）")
    void creditStillWorks() {
        ClearingSettlementRecordRepository recordRepository = mock(ClearingSettlementRecordRepository.class);
        AccountService accountService = mock(AccountService.class);
        MerchantAccountRepository accountRepository = mock(MerchantAccountRepository.class);
        when(recordRepository.save(any(ClearingSettlementRecord.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        MerchantAccount account = mock(MerchantAccount.class);
        when(account.getAccountId()).thenReturn("ACC-1");
        when(accountService.depositWithType(eq(9L), eq(new BigDecimal("10.00")), any(), eq(AccountOperationType.SETTLEMENT_TRANSFER)))
                .thenReturn(account);
        SettlementTransferService service =
                new SettlementTransferService(recordRepository, accountService, accountRepository);

        ClearingSettlementRecord record = service.executeSettlementTransfer(
                9L, new BigDecimal("10.00"), "B-CREDIT", "CREDIT");

        assertEquals(BookingStatus.BOOKED, record.getBookingStatus());
        assertEquals("ACC-1", record.getAccountId());
        verify(accountService).depositWithType(
                eq(9L), eq(new BigDecimal("10.00")), any(), eq(AccountOperationType.SETTLEMENT_TRANSFER));
    }

    @Test
    @DisplayName("显式开启 debit-enabled 后 DEBIT 才走既有 withdraw 路径")
    void debitCanBeEnabledExplicitly() {
        ClearingSettlementRecordRepository recordRepository = mock(ClearingSettlementRecordRepository.class);
        AccountService accountService = mock(AccountService.class);
        MerchantAccountRepository accountRepository = mock(MerchantAccountRepository.class);
        when(recordRepository.save(any(ClearingSettlementRecord.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        MerchantAccount account = mock(MerchantAccount.class);
        when(account.getAccountId()).thenReturn("ACC-2");
        when(accountService.withdrawWithType(eq(9L), eq(new BigDecimal("4.50")), any(), eq(AccountOperationType.SETTLEMENT_TRANSFER)))
                .thenReturn(account);
        SettlementTransferService service =
                new SettlementTransferService(recordRepository, accountService, accountRepository);
        ReflectionTestUtils.setField(service, "debitEnabled", true);

        ClearingSettlementRecord record = service.executeSettlementTransfer(
                9L, new BigDecimal("4.50"), "B-DEBIT", "DEBIT");

        assertEquals(BookingStatus.BOOKED, record.getBookingStatus());
        verify(accountService).withdrawWithType(
                eq(9L), eq(new BigDecimal("4.50")), any(), eq(AccountOperationType.SETTLEMENT_TRANSFER));
    }
}
