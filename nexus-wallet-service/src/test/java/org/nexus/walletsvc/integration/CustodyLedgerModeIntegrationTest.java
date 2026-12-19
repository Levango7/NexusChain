package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WalletTier;
import org.nexus.walletsvc.custody.DefaultCustodyService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 生产形态：ledger-mode=true 时，DefaultCustodyService 的直接余额写入口必须硬失败。
 * 测试 profile 默认 ledger-mode=false 以保留历史单测；本用例显式覆盖为 true。
 */
@SpringBootTest(properties = "nexus.custody.ledger-mode=true")
@ActiveProfiles("test")
class CustodyLedgerModeIntegrationTest {

    @Autowired
    private DefaultCustodyService custodyService;

    @Test
    @DisplayName("ledger-mode=true：depositToCold 直接余额写被拒绝")
    void depositToColdRejectedInLedgerMode() {
        assertThrows(UnsupportedOperationException.class,
                () -> custodyService.depositToCold("cold-address", BigDecimal.ONE));
    }

    @Test
    @DisplayName("ledger-mode=true：rebalance 直接余额写被拒绝")
    void rebalanceRejectedInLedgerMode() {
        assertThrows(UnsupportedOperationException.class,
                () -> custodyService.rebalance(WalletTier.COLD));
    }
}