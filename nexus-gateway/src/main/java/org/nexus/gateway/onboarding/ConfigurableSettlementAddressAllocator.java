package org.nexus.gateway.onboarding;

import org.nexus.sdk.wallet.WalletUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * 可配置结算地址分配器。
 *
 * <p>模式：{@code DISABLED}（默认，fail-closed）/ {@code SIMULATED}（仅
 * dev/test/local/sandbox profile）。模拟地址是 {@code SHA-256(applicationId:merchantCode)}
 * 前 20 字节经 {@link WalletUtils#pubkeyHashToAddress(String)} 生成的合法 Base58 地址，
 * 但**没有对应私钥**——只能用于本地/沙箱打通入驻与下单链路，绝不可用于真实收款。</p>
 */
@Component
public class ConfigurableSettlementAddressAllocator implements SettlementAddressAllocator {

    private static final Logger log = LoggerFactory.getLogger(ConfigurableSettlementAddressAllocator.class);
    private static final Set<String> SIMULATION_PROFILES = Set.of("dev", "test", "local", "sandbox");

    private final String mode;
    private final Environment environment;

    public ConfigurableSettlementAddressAllocator(
            @Value("${nexus.onboarding.settlement-address.mode:DISABLED}") String mode,
            Environment environment) {
        this.mode = mode == null ? "DISABLED" : mode.trim().toUpperCase(Locale.ROOT);
        this.environment = environment;
    }

    @Override
    public String allocate(Long applicationId, String merchantCode) {
        if (!"SIMULATED".equals(mode)) {
            throw new IllegalStateException(
                    "merchant settlement address allocation is disabled (mode=" + mode
                            + "): wallet-service address allocator is not implemented;"
                            + " set nexus.onboarding.settlement-address.mode=SIMULATED"
                            + " only in dev/test/local/sandbox");
        }
        if (!isSimulationAllowed()) {
            throw new IllegalStateException(
                    "SIMULATED settlement address is not allowed in profiles "
                            + Arrays.toString(environment.getActiveProfiles())
                            + " (only dev/test/local/sandbox)");
        }
        if (applicationId == null || merchantCode == null || merchantCode.isBlank()) {
            throw new IllegalArgumentException("applicationId and merchantCode are required for settlement address");
        }

        String seed = applicationId + ":" + merchantCode;
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        String pubkeyHash = HexFormat.of().formatHex(Arrays.copyOf(digest, 20));
        String address = WalletUtils.pubkeyHashToAddress(pubkeyHash);
        if (address == null || address.isBlank()
                || WalletUtils.verifyAddress(address) != 0
                || WalletUtils.addressToPubkeyHash(address) == null) {
            throw new IllegalStateException("failed to derive a valid simulated settlement address");
        }
        log.warn("[SIMULATED settlement address] applicationId={}, merchantCode={}, address={}"
                        + " —— 无对应私钥，仅限沙箱/本地演示，真实资金不可用",
                applicationId, merchantCode, address);
        return address;
    }

    private boolean isSimulationAllowed() {
        String[] profiles = environment.getActiveProfiles();
        if (profiles.length == 0) {
            return false;
        }
        for (String profile : profiles) {
            if (!SIMULATION_PROFILES.contains(profile.trim().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }
}
