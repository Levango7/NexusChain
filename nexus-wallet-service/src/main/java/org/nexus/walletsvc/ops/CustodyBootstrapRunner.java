package org.nexus.walletsvc.ops;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * 受控 GENESIS bootstrap（无 HTTP 端点）。
 *
 * <p>默认关闭。运维用一次性 job 运行：</p>
 * <pre>
 * java -jar nexus-wallet-service.jar \
 *   --spring.main.web-application-type=none \
 *   --nexus.custody.bootstrap.enabled=true \
 *   --nexus.custody.bootstrap.tier=HOT \
 *   --nexus.custody.bootstrap.asset=NEX \
 *   --nexus.custody.bootstrap.amount=123.45 \
 *   --nexus.custody.bootstrap.evidence=chain-snapshot:&lt;sha256&gt; \
 *   --nexus.custody.bootstrap.created-by=ops-a \
 *   --nexus.custody.bootstrap.approved-by=ops-b \
 *   --nexus.custody.bootstrap.confirm=true
 * </pre>
 *
 * <p>失败一律非零退出；只有为该 (tier, asset) 写的 GENESIS 成功才返回 0。
 * 本 runner 不读取链上余额，amount/evidence 必须由运维从链上快照核对后提供。</p>
 */
@Component
@ConditionalOnProperty(prefix = "nexus.custody.bootstrap", name = "enabled", havingValue = "true")
public class CustodyBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CustodyBootstrapRunner.class);

    private final CustodyLedgerService ledgerService;
    private final ApplicationContext applicationContext;
    private final Environment environment;

    public CustodyBootstrapRunner(CustodyLedgerService ledgerService,
                                  ApplicationContext applicationContext,
                                  Environment environment) {
        this.ledgerService = ledgerService;
        this.applicationContext = applicationContext;
        this.environment = environment;
    }

    @Override
    @SuppressFBWarnings(
            value = "DM_EXIT",
            justification = "One-shot CLI job needs a nonzero process exit code on failure;"
                    + " runner is disabled by default and refuses non-web execution")
    public void run(ApplicationArguments args) {
        int exitCode = 0;
        try {
            String webType = environment.getProperty("spring.main.web-application-type", "");
            if (!"none".equalsIgnoreCase(webType)) {
                throw new IllegalStateException(
                        "custody bootstrap must run as a one-shot job with"
                                + " --spring.main.web-application-type=none (current=" + webType + ")");
            }
            String tier = value(args, "tier", "HOT");
            String asset = value(args, "asset", "NEX");
            String amountText = required(args, "amount");
            String evidence = required(args, "evidence");
            String createdBy = required(args, "created-by");
            String approvedBy = required(args, "approved-by");
            boolean confirmed = Boolean.parseBoolean(value(args, "confirm", "false"));
            if (!confirmed) {
                throw new IllegalStateException(
                        "refusing to bootstrap without --nexus.custody.bootstrap.confirm=true");
            }
            ledgerService.bootstrap(tier, asset, new BigDecimal(amountText), evidence, createdBy, approvedBy);
            log.info("Custody bootstrap completed: tier={}, asset={}, amount={}", tier, asset, amountText);
        } catch (RuntimeException e) {
            exitCode = 1;
            log.error("Custody bootstrap failed: {}", e.getMessage(), e);
        }

        boolean exitAfterRun = Boolean.parseBoolean(value(args, "exit-after-run", "true"));
        if (exitAfterRun) {
            final int finalExitCode = exitCode;
            int code = SpringApplication.exit(applicationContext, () -> finalExitCode);
            System.exit(code);
        } else if (exitCode != 0) {
            throw new IllegalStateException("custody bootstrap failed; see logs");
        }
    }

    private String required(ApplicationArguments args, String key) {
        String value = value(args, key, null);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "missing required option --nexus.custody.bootstrap." + key);
        }
        return value.trim();
    }

    private String value(ApplicationArguments args, String key, String fallback) {
        String option = "nexus.custody.bootstrap." + key;
        List<String> values = args.getOptionValues(option);
        if (values != null && !values.isEmpty()
                && values.get(0) != null && !values.get(0).isBlank()) {
            return values.get(0).trim();
        }
        String property = environment.getProperty(option);
        return property == null || property.isBlank() ? fallback : property.trim();
    }
}