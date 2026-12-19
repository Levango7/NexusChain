package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WalletTransactionResult;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalApprovalService;
import org.nexus.walletsvc.custody.DefaultCustodyService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.execution.OnChainExecutionClient;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.testsupport.WalletResults;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * `withdrawFromCold` 的真实事务边界（H2 + Spring 事务管理器，无类级 @Transactional）。
 *
 * <p>审批调用必须在事务外；批准后的余额划转经 self 代理进入独立事务：
 * 链上确定失败时余额回滚，成功时独立提交。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class WithdrawFromColdTransactionIT {

    private static final String COLD_ADDR = "cold-address-transaction-it";
    private static final String APPROVAL_ID = "WD-cold-tx-001";

    @Autowired
    private DefaultCustodyService custodyService;

    @Autowired
    private CustodyBalanceRepository custodyBalanceRepository;

    @MockitoBean
    private WithdrawalApprovalService withdrawalApprovalService;

    @MockitoBean
    private OnChainExecutionClient onChainExecutionClient;

    @BeforeEach
    void seed() {
        // 生产 Spring 默认关闭遗留冷路径；本 IT 显式开启以覆盖历史事务语义。
        Object target = AopTestUtils.getUltimateTargetObject(custodyService);
        ReflectionTestUtils.setField(target, "legacyColdPathsEnabled", true);
        setBalance("HOT", new BigDecimal("100"));
        setBalance("COLD", new BigDecimal("9000"));
        WithdrawalRequest executed = new WithdrawalRequest();
        executed.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED);
        when(withdrawalApprovalService.executeApprovedWithdrawal(APPROVAL_ID)).thenReturn(executed);
    }

    @AfterEach
    void reset() {
        Object target = AopTestUtils.getUltimateTargetObject(custodyService);
        ReflectionTestUtils.setField(target, "legacyColdPathsEnabled", false);
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    private void setBalance(String tier, BigDecimal amount) {
        CustodyBalanceEntity entity = custodyBalanceRepository.findByTier(tier).orElseThrow();
        entity.setBalance(amount);
        custodyBalanceRepository.saveAndFlush(entity);
    }

    private BigDecimal balance(String tier) {
        return custodyBalanceRepository.findByTier(tier).orElseThrow().getBalance();
    }

    @Test
    @DisplayName("链上成功：余额划转经 self 代理独立提交")
    void success_commitsBalanceTransfer() {
        when(onChainExecutionClient.execute(any())).thenReturn(new WalletTransactionResult(
                "0xTX-COLD", WalletTransactionResult.Status.SUCCESS, 1, null, false));

        String txHash = custodyService.withdrawFromCold(
                COLD_ADDR, new BigDecimal("300"), APPROVAL_ID);

        assertEquals("0xTX-COLD", txHash);
        assertEquals(0, new BigDecimal("400").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("8700").compareTo(balance("COLD")));
    }

    @Test
    @DisplayName("链上确定失败：独立事务回滚，冷热余额不变")
    void definiteFailure_rollsBackBalanceTransfer() {
        when(onChainExecutionClient.execute(any()))
                .thenReturn(WalletResults.confirmedFailure("chain rejected"));

        assertThrows(IllegalStateException.class, () -> custodyService.withdrawFromCold(
                COLD_ADDR, new BigDecimal("300"), APPROVAL_ID));

        assertEquals(0, new BigDecimal("100").compareTo(balance("HOT")),
                "失败必须回滚，不能出现账动钱没出");
        assertEquals(0, new BigDecimal("9000").compareTo(balance("COLD")));
    }
}
