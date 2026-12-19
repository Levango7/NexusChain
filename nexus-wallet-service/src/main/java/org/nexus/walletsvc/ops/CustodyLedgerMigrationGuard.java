package org.nexus.walletsvc.ops;

import jakarta.annotation.PostConstruct;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 升级守卫：V10 的 HOT 期初 GENESIS 与历史 PENDING 扣账不能同时存在。
 *
 * <p>V10 的 GENESIS 是迁移时点余额快照；若同时存在历史 PENDING 意图，重试会再扣一次。
 * 此时必须先在维护窗口人工核对/清零 PENDING，否则拒绝启动。</p>
 */
@Component
public class CustodyLedgerMigrationGuard {

    private static final Logger log = LoggerFactory.getLogger(CustodyLedgerMigrationGuard.class);

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    private final CustodyWithdrawalDebitRepository debitRepository;
    private final CustodyLedgerEntryRepository entryRepository;

    public CustodyLedgerMigrationGuard(CustodyWithdrawalDebitRepository debitRepository,
                                       CustodyLedgerEntryRepository entryRepository) {
        this.debitRepository = debitRepository;
        this.entryRepository = entryRepository;
    }

    @PostConstruct
    void verifyNoPendingDebitAgainstOpeningGenesis() {
        if (!ledgerMode) {
            return;
        }
        long pending = debitRepository.countByStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING);
        if (pending > 0 && entryRepository.findByEntryKey("GENESIS:HOT:NEX").isPresent()) {
            throw new IllegalStateException(
                    "HOT has " + pending + " PENDING withdrawal debit intent(s) while a V10 GENESIS"
                            + " opening entry exists; reconcile/clear PENDING before startup");
        }
        if (pending > 0) {
            log.warn("HOT has {} PENDING withdrawal debit intent(s); GENESIS bootstrap will reject"
                    + " until reconciled", pending);
        }
    }
}