package org.nexus.walletsvc.ops;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/** 生产启动守卫：prod 下关闭账本模式必须拒绝启动。 */
class CustodyLedgerStartupGuardTest {

    @Test
    @DisplayName("prod + ledger-mode=false：拒绝启动")
    void rejectsDisabledLedgerModeInProd() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        CustodyLedgerStartupGuard guard = new CustodyLedgerStartupGuard(environment);
        ReflectionTestUtils.setField(guard, "ledgerMode", false);

        assertThrows(IllegalStateException.class, guard::verifyLedgerMode);
    }

    @Test
    @DisplayName("prod+test 同时激活 + ledger-mode=false：仍拒绝（任一非本地 profile 即 fail-closed）")
    void rejectsDisabledLedgerModeWhenProdAndTestAreBothActive() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod", "test");
        CustodyLedgerStartupGuard guard = new CustodyLedgerStartupGuard(environment);
        ReflectionTestUtils.setField(guard, "ledgerMode", false);

        assertThrows(IllegalStateException.class, guard::verifyLedgerMode);
    }

    @Test
    @DisplayName("staging + ledger-mode=false：拒绝启动（非 dev/test 一律 fail-closed）")
    void rejectsDisabledLedgerModeInStaging() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("staging");
        CustodyLedgerStartupGuard guard = new CustodyLedgerStartupGuard(environment);
        ReflectionTestUtils.setField(guard, "ledgerMode", false);

        assertThrows(IllegalStateException.class, guard::verifyLedgerMode);
    }

    @Test
    @DisplayName("ledger-mode=true + 非 NEX 资产：拒绝启动（Phase 1 单资产）")
    void rejectsNonNexAssetInLedgerMode() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("test");
        CustodyLedgerStartupGuard guard = new CustodyLedgerStartupGuard(environment);
        ReflectionTestUtils.setField(guard, "ledgerMode", true);
        ReflectionTestUtils.setField(guard, "custodyAsset", "USDT");

        assertThrows(IllegalStateException.class, guard::verifyLedgerMode);
    }

    @Test
    @DisplayName("prod + ledger-mode=true / test + false：允许")
    void allowsValidCombinations() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        CustodyLedgerStartupGuard prodGuard = new CustodyLedgerStartupGuard(prod);
        ReflectionTestUtils.setField(prodGuard, "ledgerMode", true);
        ReflectionTestUtils.setField(prodGuard, "custodyAsset", "NEX");
        assertDoesNotThrow(prodGuard::verifyLedgerMode);

        MockEnvironment test = new MockEnvironment();
        test.setActiveProfiles("test");
        CustodyLedgerStartupGuard testGuard = new CustodyLedgerStartupGuard(test);
        ReflectionTestUtils.setField(testGuard, "ledgerMode", false);
        ReflectionTestUtils.setField(testGuard, "legacyDirectWritesEnabled", true);
        assertDoesNotThrow(testGuard::verifyLedgerMode);
    }

    @Test
    @DisplayName("test + ledger-mode=false 但未显式打开 legacy 直写：拒绝")
    void rejectsImplicitLegacyModeInTestProfile() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("test");
        CustodyLedgerStartupGuard guard = new CustodyLedgerStartupGuard(environment);
        ReflectionTestUtils.setField(guard, "ledgerMode", false);
        ReflectionTestUtils.setField(guard, "legacyDirectWritesEnabled", false);

        assertThrows(IllegalStateException.class, guard::verifyLedgerMode);
    }
}