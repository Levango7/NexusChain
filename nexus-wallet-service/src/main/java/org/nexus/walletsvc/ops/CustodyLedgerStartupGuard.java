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

    private final Environment environment;

    public CustodyLedgerStartupGuard(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void verifyLedgerMode() {
        boolean legacyProfileAllowed = false;
        for (String profile : environment.getActiveProfiles()) {
            String normalized = profile.trim();
            if ("dev".equalsIgnoreCase(normalized)
                    || "test".equalsIgnoreCase(normalized)
                    || "local".equalsIgnoreCase(normalized)) {
                legacyProfileAllowed = true;
                break;
            }
        }
        if (!ledgerMode && !legacyProfileAllowed) {
            throw new IllegalStateException(
                    "custody ledger-mode must be true outside dev/test/local:"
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