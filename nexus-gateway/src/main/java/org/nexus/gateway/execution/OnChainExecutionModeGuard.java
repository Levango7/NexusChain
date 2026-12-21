package org.nexus.gateway.execution;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 链上执行模式的启动期守卫（2026-12-18，prod 部署阻断项）。
 *
 * <p>缺陷形态：{@link DefaultOnChainExecutionChannel} 在
 * {@code nexus.exchange-wallet.platform-pubkey} 为空、或
 * {@code nexus.chain.skip-confirmation=true} 时无条件进入 sandbox 分支，返回
 * {@code SIMULATED-} 假哈希且 {@code simulated=true}。而结算引擎
 * （{@code DefaultClearingEngine}）只判 {@code isSuccess()} 就落 {@code SETTLED}
 * 并回写假 txHash，退款链路也把假哈希当成功 —— 生产缺公钥时表现为"结算成功",
 * 链上一分未动。更糟的是该配置项在 prod 两条部署路径上都没有注入位（字面量 ""），
 * 即"默认就会进模拟分支"。</p>
 *
 * <p>本守卫在 {@code @PostConstruct}（早于调度器注册）校验：
 * 除非部署方显式设置 {@code nexus.chain.allow-simulated-execution=true}
 * （环境变量 {@code NEX_GATEWAY_ALLOW_SIMULATED_EXECUTION}，仅限 dev/sandbox），
 * 否则平台公钥缺失或 skip-confirmation=true 一律拒绝启动。</p>
 */
@Component
public class OnChainExecutionModeGuard {

    private static final Logger log = LoggerFactory.getLogger(OnChainExecutionModeGuard.class);

    static final String PUBKEY_KEY = "nexus.exchange-wallet.platform-pubkey";
    static final String PUBKEY_ENV = "NEX_GATEWAY_PLATFORM_PUBKEY";
    static final String SKIP_KEY = "nexus.chain.skip-confirmation";
    static final String ALLOW_KEY = "nexus.chain.allow-simulated-execution";
    static final String ALLOW_ENV = "NEX_GATEWAY_ALLOW_SIMULATED_EXECUTION";

    @Value("${" + PUBKEY_KEY + ":}")
    private String platformPubkey;

    @Value("${" + SKIP_KEY + ":false}")
    private boolean skipConfirmation;

    @Value("${" + ALLOW_KEY + ":false}")
    private boolean allowSimulatedExecution;

    @PostConstruct
    public void validate() {
        if (allowSimulatedExecution) {
            log.warn("链上执行处于模拟模式（{}={}）：结算/退款将返回 SIMULATED- 假哈希并标记 simulated=true。"
                    + "该开关只允许用于 dev/sandbox —— 生产出现此日志即为配置错误。", ALLOW_KEY, true);
            return;
        }

        List<String> problems = new ArrayList<>();
        if (platformPubkey == null || platformPubkey.isBlank()) {
            problems.add(PUBKEY_KEY + " 未配置（环境变量 " + PUBKEY_ENV + "）——"
                    + "缺少平台热钱包公钥时结算/退款会以 SIMULATED- 假哈希返回假成功");
        }
        if (skipConfirmation) {
            problems.add(SKIP_KEY + "=true —— 节点不可达时任意格式正确的 txHash 都会被当作已确认");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(
                    "链上执行配置不完整，拒绝启动：" + String.join("；", problems)
                            + "。请注入平台热钱包公钥（与 signing 的 WALLET_KEYSTORE_JSON 同源）"
                            + "并关闭 " + SKIP_KEY + "；若本环境确实只做模拟执行（dev/sandbox），"
                            + "显式设置 " + ALLOW_KEY + "=true（环境变量 " + ALLOW_ENV + "=true）。");
        }

        log.info("on-chain execution mode validated: {}=<set>, {}=false", PUBKEY_KEY, SKIP_KEY);
    }
}
