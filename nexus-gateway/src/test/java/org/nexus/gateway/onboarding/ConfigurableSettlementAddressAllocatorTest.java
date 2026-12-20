package org.nexus.gateway.onboarding;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WalletUtils;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfigurableSettlementAddressAllocatorTest {

    private static MockEnvironment env(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }

    @Test
    @DisplayName("SIMULATED 在 dev profile 生成合法、确定性的 NEX 地址")
    void simulatedInDevProducesValidDeterministicAddress() {
        ConfigurableSettlementAddressAllocator allocator =
                new ConfigurableSettlementAddressAllocator("SIMULATED", env("dev"));

        String first = allocator.allocate(12L, "MCH1234567890ab");
        String second = allocator.allocate(12L, "MCH1234567890ab");
        String other = allocator.allocate(12L, "MCH0000000000ff");

        assertEquals(first, second);
        assertEquals(0, WalletUtils.verifyAddress(first));
        assertNotNull(WalletUtils.addressToPubkeyHash(first));
        org.junit.jupiter.api.Assertions.assertNotEquals(first, other);
    }

    @Test
    @DisplayName("默认 DISABLED fail-closed（不生成假地址）")
    void disabledByDefaultFailsClosed() {
        ConfigurableSettlementAddressAllocator allocator =
                new ConfigurableSettlementAddressAllocator("DISABLED", env("dev"));

        assertThrows(IllegalStateException.class,
                () -> allocator.allocate(12L, "MCH1234567890ab"));
    }

    @Test
    @DisplayName("SIMULATED 在 prod / 无 profile 下拒绝")
    void simulatedRejectedOutsideSandboxProfiles() {
        ConfigurableSettlementAddressAllocator prod =
                new ConfigurableSettlementAddressAllocator("SIMULATED", env("prod"));
        ConfigurableSettlementAddressAllocator none =
                new ConfigurableSettlementAddressAllocator("SIMULATED", env());

        assertThrows(IllegalStateException.class, () -> prod.allocate(12L, "MCH1234567890ab"));
        assertThrows(IllegalStateException.class, () -> none.allocate(12L, "MCH1234567890ab"));
    }
}
