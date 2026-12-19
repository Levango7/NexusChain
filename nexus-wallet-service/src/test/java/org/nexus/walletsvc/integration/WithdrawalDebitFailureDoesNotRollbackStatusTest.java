package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalApprovalService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.WhitelistEntryEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.WhitelistEntryRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 扣账异常不得回滚已上链的执行结果（Critical 回归钉）。
 *
 * <p>扣账在阶段3状态事务提交之后以 REQUIRES_NEW 执行；本用例让扣账直接抛异常，
 * 断言提现仍保持 EXECUTED + txHash，避免「状态回滚 ⇒ 人工重放 ⇒ 二次出款」。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class WithdrawalDebitFailureDoesNotRollbackStatusTest {

    @Autowired
    private WithdrawalApprovalService withdrawalApprovalService;

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    @Autowired
    private WhitelistEntryRepository whitelistEntryRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    /**
     * 用真实 WithdrawalDebitService（真实 Spring 事务代理），只让余额行锁
     * 抛异常，从而复现「扣账事务失败」而不是 mock 掉整个扣账 Bean。
     */
    @MockitoBean
    private CustodyBalanceRepository custodyBalanceRepository;

    private static final String WHITELISTED_ADDR =
            WalletUtils.pubkeyHashToAddress("dddd5555deadbeefdeadbeefdeadbeefdeadbeef");

    @BeforeEach
    void setUp() {
        if (!whitelistEntryRepository.existsByAddress(WHITELISTED_ADDR)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(WHITELISTED_ADDR);
            entry.setMerchantId("merchant-debit-failure-it");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }
        // 前置检查通过；真正扣账时余额行锁抛异常
        CustodyBalanceEntity hot = new CustodyBalanceEntity();
        hot.setTier("HOT");
        hot.setBalance(new BigDecimal("1000000"));
        when(custodyBalanceRepository.findByTier("HOT")).thenReturn(Optional.of(hot));
        when(custodyBalanceRepository.findByTierForUpdate("HOT"))
                .thenThrow(new IllegalStateException("simulated debit transaction failure"));
        when(signingServiceClient.signTransfer(anyString(), anyString(), any(BigDecimal.class)))
                .thenReturn(java.util.Map.of("statusCode", 2000, "data", "0xdebitFailureTxHash1234567890"));
    }

    @Test
    @DisplayName("扣账抛异常时提现仍提交 EXECUTED 与 txHash")
    void debitFailureDoesNotRollbackPersistedExecution() {
        WithdrawalRequest request = withdrawalApprovalService.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("500"), "NEX");
        withdrawalApprovalService.approve(request.getRequestId(), "approver-debit-failure");

        WithdrawalRequest executed = withdrawalApprovalService.executeApprovedWithdrawal(request.getRequestId());

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, executed.getStatus());
        assertNotNull(executed.getChainTxHash());

        WithdrawalRequestEntity entity = withdrawalRequestRepository
                .findByRequestId(request.getRequestId()).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, entity.getStatus());
        assertNotNull(entity.getChainTxHash());
    }
}
