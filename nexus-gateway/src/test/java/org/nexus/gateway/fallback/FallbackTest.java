package org.nexus.gateway.fallback;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WithdrawalRequest;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Feign fallback 类单元测试：验证降级时返回安全默认值（fail-closed）。
 * 覆盖 BridgeServiceFallback / SigningServiceFallback / WalletMgmtFallback
 * 与三个 FallbackFactory。
 */
class FallbackTest {

    // === BridgeServiceFallback ===

    @Test
    @DisplayName("BridgeServiceFallback: 跨链操作返回 FAILED Map")
    void bridge_crossChainOps_returnFailed() {
        BridgeServiceFallback fb = new BridgeServiceFallback();
        Map<String, Object> lock = fb.lock(Map.of("amount", 100));
        Map<String, Object> mint = fb.mint(Map.of("amount", 100));
        Map<String, Object> burn = fb.burn(Map.of("amount", 100));
        Map<String, Object> unlock = fb.unlock(Map.of("amount", 100));

        for (Map<String, Object> r : new Map[]{lock, mint, burn, unlock}) {
            assertEquals("FAILED", r.get("status"));
            assertEquals("BRIDGE_SERVICE_UNAVAILABLE", r.get("reason"));
        }
    }

    @Test
    @DisplayName("BridgeServiceFallback: 查询操作返回 null")
    void bridge_queryOps_returnNull() {
        BridgeServiceFallback fb = new BridgeServiceFallback();
        assertNull(fb.getTransaction("tx-1"));
        assertNull(fb.getBySourceHash("src-1"));
        assertNull(fb.status());
    }

    // === SigningServiceFallback ===

    @Test
    @DisplayName("SigningServiceFallback: signTransfer 返回 null")
    void signingFallback_failClosed() {
        SigningServiceFallback fb = new SigningServiceFallback();
        assertNull(fb.signTransfer("from", "to", BigDecimal.ONE));
    }

    @Test
    @DisplayName("SigningServiceFallback: 审批状态查询与执行一律返回 null（状态未知≠可执行）")
    void signingFallback_approvalLeg_failClosed() {
        SigningServiceFallback fb = new SigningServiceFallback();
        assertNull(fb.getApprovalStatus("req-1"));
        assertNull(fb.executeApproved("req-1"));
    }

    // === WalletMgmtFallback ===

    @Test
    @DisplayName("WalletMgmtFallback: 白名单查询 fail-closed")
    void walletMgmtFallback_failClosed() {
        WalletMgmtFallback fb = new WalletMgmtFallback();
        assertFalse(fb.isAddressWhitelisted("NEX-ADDR"));
    }

    @Test
    @DisplayName("WalletMgmtFallback: 提现审批返回 null")
    void walletMgmtFallback_withdrawals_returnNull() {
        WalletMgmtFallback fb = new WalletMgmtFallback();
        assertNull(fb.requestWithdrawal("to", BigDecimal.ONE, "NEX"));
        assertNull(fb.approveWithdrawal("req-1"));
        assertNull(fb.rejectWithdrawal("req-1", "fraud"));
        assertNull(fb.executeWithdrawal("req-1"));
    }

    @Test
    @DisplayName("WalletMgmtFallback: 白名单新增返回 null")
    void walletMgmtFallback_custodyAndCold_returnNull() {
        WalletMgmtFallback fb = new WalletMgmtFallback();
        assertNull(fb.addWhitelist("addr", "label", "merchant-1"));
    }

    // === FallbackFactory ===

    @Test
    @DisplayName("GatewayBridgeServiceFallbackFactory.create 返回 BridgeServiceFallback")
    void bridgeFactory_create() {
        GatewayBridgeServiceFallbackFactory factory = new GatewayBridgeServiceFallbackFactory();
        var fb = factory.create(new RuntimeException("service down"));
        assertNotNull(fb);
        assertEquals("FAILED", fb.lock(Map.of()).get("status"));
    }

    @Test
    @DisplayName("GatewaySigningServiceFallbackFactory.create 返回 SigningServiceFallback")
    void signingFactory_create() {
        GatewaySigningServiceFallbackFactory factory = new GatewaySigningServiceFallbackFactory();
        var fb = factory.create(new RuntimeException("service down"));
        assertNotNull(fb);
        assertNull(fb.signTransfer("from", "to", BigDecimal.ONE));
    }

    @Test
    @DisplayName("GatewayWalletMgmtFallbackFactory.create 返回 WalletMgmtFallback")
    void walletMgmtFactory_create() {
        GatewayWalletMgmtFallbackFactory factory = new GatewayWalletMgmtFallbackFactory();
        var fb = factory.create(new RuntimeException("service down"));
        assertNotNull(fb);
        assertFalse(fb.isAddressWhitelisted("addr"));
    }
}