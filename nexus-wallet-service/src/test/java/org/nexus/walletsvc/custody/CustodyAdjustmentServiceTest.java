package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WalletTier;
import org.nexus.walletsvc.entity.CustodyAdjustmentProposalEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.repository.CustodyAdjustmentProposalRepository;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADJUSTMENT 提案/双签/自动过账（D Phase 2 v1）。
 *
 * <p>测试上下文显式启用功能并给出单笔/日累计/TTL；默认关闭的行为由生产 profile 保证。
 * 所有金额断言基于真实 H2 账本，不 mock 事务。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_adjust_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.integrity-check-enabled=false",
        "nexus.custody.adjustment.enabled=true",
        "nexus.custody.adjustment.max-single-amount=1000",
        "nexus.custody.adjustment.max-daily-amount=1500",
        "nexus.custody.adjustment.ttl-seconds=3600"
})
@ActiveProfiles("test")
class CustodyAdjustmentServiceTest {

    private static final String OPERATOR = "operator-1";
    private static final String ADMIN_A = "admin-a";
    private static final String ADMIN_B = "admin-b";

    @Autowired
    private CustodyAdjustmentService service;

    @Autowired
    private CustodyAdjustmentProposalRepository proposalRepository;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @BeforeEach
    void reset() {
        proposalRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"),
                "adjust-test", OPERATOR, ADMIN_A);
    }

    @AfterEach
    void cleanup() {
        proposalRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @Test
    @DisplayName("两名不同 ADMIN 双签后自动写 ADJUSTMENT 分录并更新余额")
    void twoDistinctAdminsPostAdjustment() {
        CustodyAdjustmentService.View proposed = service.propose("ADJ-1", WalletTier.HOT,
                new BigDecimal("100"), CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "ticket-1", new BigDecimal("1100"), 100L, "digest", OPERATOR);
        assertEquals("PROPOSED", proposed.status());

        assertEquals("APPROVED", service.approve("ADJ-1", ADMIN_A).status());
        CustodyAdjustmentService.View posted = service.approve("ADJ-1", ADMIN_B);

        assertEquals("POSTED", posted.status());
        assertEquals("ADJ-1", posted.requestId());
        assertEquals(0, new BigDecimal("1100").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        CustodyLedgerEntryEntity entry = entryRepository
                .findByEntryKey("ADJUSTMENT:ADJ-1").orElseThrow();
        assertEquals(CustodyLedgerEntryType.ADJUSTMENT, entry.getEntryType());
        assertEquals(0, new BigDecimal("100").compareTo(entry.getAmount()));
        assertEquals(ADMIN_B, entry.getApprovedBy());
        assertEquals(0, new BigDecimal("100").compareTo(
                entryRepository.sumAmountByTierAndAssetAndStatus(
                        "HOT", "NEX", org.nexus.walletsvc.entity.CustodyLedgerStatus.POSTED)
                        .subtract(new BigDecimal("1000"))));

        // POSTED 后同 requestId 重试必须返回原结果，不得因余额已变化而 mismatch
        assertEquals("POSTED", service.propose("ADJ-1", WalletTier.HOT,
                new BigDecimal("100"), CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "ticket-1", new BigDecimal("1100"), 100L, "digest", OPERATOR).status());
    }

    @Test
    @DisplayName("提案人不能审批；同一审批人不能签两次")
    void proposerAndDuplicateApproverAreRejected() {
        service.propose("ADJ-2", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-2", null, null, null, ADMIN_A);
        assertThrows(IllegalStateException.class, () -> service.approve("ADJ-2", ADMIN_A));
        assertEquals("PROPOSED", service.get("ADJ-2").orElseThrow().status());

        service.approve("ADJ-2", ADMIN_B);
        assertThrows(IllegalStateException.class, () -> service.approve("ADJ-2", ADMIN_B));
        assertEquals("APPROVED", service.get("ADJ-2").orElseThrow().status());
    }

    @Test
    @DisplayName("提案后账本余额变化：第二签落 STALE，不写分录")
    void staleBalanceMarksProposalStale() {
        service.propose("ADJ-3", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-3", null, null, null, OPERATOR);
        setBalance("HOT", new BigDecimal("900"));
        service.approve("ADJ-3", ADMIN_A);

        CustodyAdjustmentService.View stale = service.approve("ADJ-3", ADMIN_B);

        assertEquals("STALE", stale.status());
        assertTrue(entryRepository.findByEntryKey("ADJUSTMENT:ADJ-3").isEmpty());
        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
    }

    @Test
    @DisplayName("超过日累计上限：提案阶段 fail-closed")
    void dailyLimitIsEnforced() {
        service.propose("ADJ-4", WalletTier.HOT, new BigDecimal("-1000"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-4", null, null, null, OPERATOR);
        service.approve("ADJ-4", ADMIN_A);
        service.approve("ADJ-4", ADMIN_B);

        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-5", WalletTier.HOT, new BigDecimal("-600"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-5", null, null, null, OPERATOR));
    }

    @Test
    @DisplayName("CHAIN_RECON 金额必须等于 observed - 提案时账本余额")
    void chainReconAmountMustEqualDelta() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-6", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "recon-report-1", new BigDecimal("1200"), 100L, "digest", OPERATOR));
        assertEquals("PROPOSED", service.propose(
                "ADJ-7", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "recon-report-2", new BigDecimal("1100"), 100L, "digest", OPERATOR).status());
    }

    @Test
    @DisplayName("调整后余额为负：第二签失败，余额不变、无分录")
    void negativeBalanceIsRejected() {
        setBalance("HOT", new BigDecimal("500"));
        service.propose("ADJ-8", WalletTier.HOT, new BigDecimal("-600"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-8", null, null, null, OPERATOR);
        service.approve("ADJ-8", ADMIN_A);

        assertThrows(IllegalStateException.class, () -> service.approve("ADJ-8", ADMIN_B));
        assertEquals(0, new BigDecimal("500").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertTrue(entryRepository.findByEntryKey("ADJUSTMENT:ADJ-8").isEmpty());
        assertEquals("APPROVED", service.get("ADJ-8").orElseThrow().status());
    }

    @Test
    @DisplayName("超过 TTL：审批时 EXPIRED，不写分录")
    void expiredProposalIsNotPosted() {
        service.propose("ADJ-9", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-9", null, null, null, OPERATOR);
        CustodyAdjustmentProposalEntity proposal =
                proposalRepository.findById("ADJ-9").orElseThrow();
        proposal.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        proposalRepository.save(proposal);

        assertEquals("EXPIRED", service.approve("ADJ-9", ADMIN_A).status());
        assertTrue(entryRepository.findByEntryKey("ADJUSTMENT:ADJ-9").isEmpty());
    }

    @Test
    @DisplayName("正向调整仅允许 CHAIN_RECON；手工更正不能凭空加钱")
    void positiveAdjustmentRequiresChainRecon() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-15", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-15", null, null, null, OPERATOR));
    }

    @Test
    @DisplayName("NEX 9 位小数、0 金额、超单笔上限均拒绝")
    void invalidAmountsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-10", WalletTier.HOT, new BigDecimal("0.000000001"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-10", null, null, null, OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-11", WalletTier.HOT, BigDecimal.ZERO,
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-11", null, null, null, OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-12", WalletTier.HOT, new BigDecimal("-1001"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-12", null, null, null, OPERATOR));
    }

    @Test
    @DisplayName("同一 requestId 全等重试幂等；金额不一致 fail-closed")
    void duplicateRequestIsIdempotentOnlyWhenEqual() {
        CustodyAdjustmentService.View first = service.propose("ADJ-13", WalletTier.HOT,
                new BigDecimal("-100"), CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-13", null, null, null, OPERATOR);
        CustodyAdjustmentService.View retry = service.propose("ADJ-13", WalletTier.HOT,
                new BigDecimal("-100"), CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-13", null, null, null, OPERATOR);
        assertEquals(first.requestId(), retry.requestId());
        assertEquals("PROPOSED", retry.status());
        assertThrows(IllegalStateException.class, () -> service.propose(
                "ADJ-13", WalletTier.HOT, new BigDecimal("-101"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-13", null, null, null, OPERATOR));
    }

    @Test
    @DisplayName("拒绝后不可审批")
    void rejectedProposalCannotBeApproved() {
        service.propose("ADJ-14", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-14", null, null, null, OPERATOR);
        assertEquals("REJECTED", service.reject("ADJ-14", ADMIN_A, "not justified").status());
        assertThrows(IllegalStateException.class, () -> service.approve("ADJ-14", ADMIN_B));
    }

    @Test
    @DisplayName("正向 CHAIN_RECON 必须带 blockHeight 与 snapshotDigest")
    void positiveChainReconRequiresChainEvidence() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-16", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "recon-16", new BigDecimal("1100"), null, "digest", OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-17", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "recon-17", new BigDecimal("1100"), 100L, " ", OPERATOR));
        assertEquals("PROPOSED", service.propose(
                "ADJ-18", WalletTier.HOT, new BigDecimal("100"),
                CustodyAdjustmentProposalEntity.ReasonCode.CHAIN_RECON,
                "recon-18", new BigDecimal("1100"), 100L, "digest", OPERATOR).status());
    }

    @Test
    @DisplayName("observedBalance 为负：提案阶段拒绝")
    void negativeObservedBalanceIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-19", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-19", new BigDecimal("-1"), null, null, OPERATOR));
    }

    @Test
    @DisplayName("日界与 postedAt 使用同一 JVM 时区（非 UTC 部署不偏移）")
    void dayStartUsesJvmZone() {
        // 选一个"此刻与 UTC 日期必然不同"的时区，测试不依赖执行时间：
        // UTC 11 点后选 UTC+14（本地已是次日），否则选 UTC-11（本地仍是前一日）。
        // 边界：UTC 11:00 时 UTC-11 恰好同一天，故阈值必须是 11 而不是 12。
        String zone = LocalTime.now(ZoneOffset.UTC).getHour() >= 11
                ? "Pacific/Kiritimati" : "Pacific/Pago_Pago";
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            assertEquals(LocalDate.now().atStartOfDay(), CustodyAdjustmentService.dayStart());
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("启用 adjustment 但 ledger-mode=false：启动校验拒绝")
    void enablingAdjustmentRequiresLedgerMode() {
        CustodyAdjustmentService candidate = new CustodyAdjustmentService(null, null, null);
        ReflectionTestUtils.setField(candidate, "enabledText", "true");
        ReflectionTestUtils.setField(candidate, "maxSingleAmountText", "1000");
        ReflectionTestUtils.setField(candidate, "maxDailyAmountText", "1500");
        ReflectionTestUtils.setField(candidate, "ttlSecondsText", "3600");
        ReflectionTestUtils.setField(candidate, "ledgerMode", false);
        assertThrows(IllegalStateException.class, candidate::validateConfiguration);
    }

    @Test
    @DisplayName("subject 超过 64 字符：提案拒绝")
    void oversizedSubjectIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "ADJ-20", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-20", null, null, null, "x".repeat(65)));
    }

    @Test
    @DisplayName("拒绝后的业务冲突用专用 409 异常类型")
    void rejectedProposalUsesConflictException() {
        service.propose("ADJ-21", WalletTier.HOT, new BigDecimal("-100"),
                CustodyAdjustmentProposalEntity.ReasonCode.MANUAL_CORRECTION,
                "ticket-21", null, null, null, OPERATOR);
        service.reject("ADJ-21", ADMIN_A, "not justified");
        assertThrows(CustodyAdjustmentConflictException.class,
                () -> service.approve("ADJ-21", ADMIN_B));
    }

    private void setBalance(String tier, BigDecimal amount) {
        org.nexus.walletsvc.entity.CustodyBalanceEntity row =
                balanceRepository.findByTier(tier).orElseGet(() -> {
                    org.nexus.walletsvc.entity.CustodyBalanceEntity created =
                            new org.nexus.walletsvc.entity.CustodyBalanceEntity();
                    created.setTier(tier);
                    return created;
                });
        row.setAsset("NEX");
        row.setBalance(amount);
        balanceRepository.save(row);
    }
}
