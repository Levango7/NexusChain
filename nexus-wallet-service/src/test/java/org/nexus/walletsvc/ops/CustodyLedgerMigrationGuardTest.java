package org.nexus.walletsvc.ops;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** 升级守卫：GENESIS 期初 + PENDING 重试不得同时存在。 */
@ExtendWith(MockitoExtension.class)
class CustodyLedgerMigrationGuardTest {

    @Mock
    private CustodyWithdrawalDebitRepository debitRepository;

    @Mock
    private CustodyLedgerEntryRepository entryRepository;

    @Test
    @DisplayName("PENDING + HOT GENESIS：拒绝启动")
    void rejectsPendingAgainstOpeningGenesis() {
        when(debitRepository.countByStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING)).thenReturn(1L);
        when(entryRepository.findByEntryKey(eq("GENESIS:HOT:NEX")))
                .thenReturn(Optional.of(new CustodyLedgerEntryEntity()));

        CustodyLedgerMigrationGuard guard = new CustodyLedgerMigrationGuard(
                debitRepository, entryRepository);
        ReflectionTestUtils.setField(guard, "ledgerMode", true);

        assertThrows(IllegalStateException.class, guard::verifyNoPendingDebitAgainstOpeningGenesis);
    }

    @Test
    @DisplayName("PENDING 但无 HOT GENESIS：允许启动（bootstrap 会拒绝）")
    void allowsPendingWithoutOpeningGenesis() {
        when(debitRepository.countByStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING)).thenReturn(1L);
        when(entryRepository.findByEntryKey(eq("GENESIS:HOT:NEX"))).thenReturn(Optional.empty());

        CustodyLedgerMigrationGuard guard = new CustodyLedgerMigrationGuard(
                debitRepository, entryRepository);
        ReflectionTestUtils.setField(guard, "ledgerMode", true);

        assertDoesNotThrow(guard::verifyNoPendingDebitAgainstOpeningGenesis);
    }
}