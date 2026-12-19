package org.nexus.walletsvc.ops;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 生产启动守卫：prod 档位必须开启 custody 账本模式。
 *
 * <p>D Phase 1 的唯一写入口是 {@code CustodyLedgerService}；若 prod 关闭
 * {@code nexus.custody.ledger-mode}，DefaultCustodyService 的遗留直接写路径会重新暴露，
 * 账本投影与分录流水将无法闭合。因此生产环境拒绝启动，而不是静默降级。</p>
 */
@Component
public class CustodyLedgerStartupGuard {

    private static final Logger log = LoggerFactory.getLogger(CustodyLedgerStartupGuard.class);

    @Value("${nexus.custody.ledger-mode:true}")
    private boolean ledgerMode = true;

    @Value("${nexus.custody.asset:NEX}")
    private String custodyAsset;

    /**
     * 仅限 test profile 的显式 legacy 直写开关；默认 false。
     * 即使 test profile + ledger-mode=false，也必须再显式打开此开关，避免
     * “test profile 混入 prod” 或环境变量单独关闭 ledger-mode 就静默恢复直写。
     */
    @Value("${nexus.custody.legacy-direct-writes-enabled:false}")
    private boolean legacyDirectWritesEnabled = false;

    private final Environment environment;

    public CustodyLedgerStartupGuard(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void verifyLedgerMode() {
        boolean hasProfile = false;
        boolean onlyTestProfile = true;
        for (String profile : environment.getActiveProfiles()) {
            hasProfile = true;
            if (!"test".equalsIgnoreCase(profile.trim())) {
                onlyTestProfile = false;
            }
        }
        if (!ledgerMode && !(hasProfile && onlyTestProfile && legacyDirectWritesEnabled)) {
            throw new IllegalStateException(
                    "custody ledger-mode must be true outside an explicitly opted-in test profile:"
                            + " direct custody_balances writes are disabled;"
                            + " set nexus.custody.ledger-mode=true");
        }
        if (ledgerMode && (custodyAsset == null || !"NEX".equalsIgnoreCase(custodyAsset.trim()))) {
            throw new IllegalStateException(
                    "custody ledger Phase 1 supports only NEX; configured asset=" + custodyAsset
                            + ". Multi-asset requires the Phase 2 projection migration.");
        }
        if (ledgerMode) {
            log.info("Custody ledger mode enabled: asset={}, single-asset projection", custodyAsset);
        }
    }
}