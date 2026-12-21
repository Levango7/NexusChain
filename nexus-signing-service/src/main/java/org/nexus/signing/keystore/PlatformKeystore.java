package org.nexus.signing.keystore;

import org.nexus.sdk.wallet.WalletUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 服务端平台（热钱包）密钥库。
 *
 * <p>从 {@code org.nexus.wallet.signing.keystore.PlatformKeystore}（exchange-wallet）
 * 迁入 signing-service，包路径变更为 {@code org.nexus.signing.keystore}。</p>
 *
 * <p>从配置加载平台私钥，使 gateway 可以请求签名而无需传输私钥。
 * keystore JSON 可内联提供（{@code wallet.keystore.json}）或作为文件路径
 * （启动时加载）。调用方自传 keystore 的通道已按 P1 安全修复移除：
 * 未配置即签名路径全部拒绝（prod 档更在启动期直接失败）。</p>
 */
@Component
public class PlatformKeystore {

    private static final Logger log = LoggerFactory.getLogger(PlatformKeystore.class);

    @Value("${wallet.keystore.json:}")
    private String keystoreJson;

    @Value("${wallet.keystore.password:}")
    private String keystorePassword;

    /**
     * 启动期校验开关：true ⇒ 未配置 / 读不出 / 解不开 keystore 时**直接拒绝启动**。
     *
     * <p>prod 档在 application-prod.yml 中置 true（可用 {@code WALLET_KEYSTORE_REQUIRED=false}
     * 显式关闭）；dev/test 默认 false，保持"无热钱包也能起、只告警"的本地形态。</p>
     */
    @Value("${wallet.keystore.require-loaded:false}")
    private boolean requireLoaded;

    private String prikey;
    private String pubkey;

    @PostConstruct
    public void init() {
        if (keystoreJson == null || keystoreJson.isBlank()) {
            // 缺失后果（不是"少一个可选功能"）：TxController#doSignAndBroadcast 与
            // SigningTccActionImpl#prepareSignTransfer 在 prikey 为空时分别返回 500 /
            // 抛 TccPrepareException ⇒ /api/v1/transfers/sign 全失败、链上出款不可用。
            // 故 prod 默认升级为启动失败（与 JWT_SECRET、结算地址守卫同一口径）。
            String msg = "平台热钱包 keystore 未配置：WALLET_KEYSTORE_JSON（keystore JSON 内联或文件路径）"
                    + " + WALLET_KEYSTORE_PASSWORD 未注入 ⇒ /api/v1/transfers/sign 与 TCC 签名路径"
                    + " 将以 'No signing key available' 拒绝全部链上出款";
            if (requireLoaded) {
                throw new IllegalStateException(msg
                        + "。wallet.keystore.require-loaded=true（prod 默认）时拒绝启动；"
                        + "如本部署确实不做链上出款，显式置 WALLET_KEYSTORE_REQUIRED=false。");
            }
            log.warn("{}(wallet.keystore.require-loaded=false，仅告警继续启动)", msg);
            return;
        }
        String json = keystoreJson;
        if (looksLikePath(keystoreJson)) {
            try {
                json = new String(Files.readAllBytes(Paths.get(keystoreJson)));
            } catch (Exception e) {
                if (requireLoaded) {
                    // 复审 F5：异常消息不得内嵌 keystoreJson 原值（内联 JSON 场景会把
                    // 加密 keystore blob 带进启动异常/日志），只记长度与形态提示。
                    throw new IllegalStateException("平台热钱包 keystore 文件读取失败（wallet.keystore.require-loaded=true）：path.len="
                            + (keystoreJson == null ? -1 : keystoreJson.length())
                            + " —— " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
                }
                log.error("Failed to read platform keystore file: {}", e.getMessage(), e);
                return;
            }
        }
        // WalletUtils 的两个方法自带 catch 并 return ""（口令错 / JSON 截断都吞成空串），
        // 所以**不能靠异常判定加载失败**：旧实现此时还会打 INFO "pubkey present=true"，
        // 服务健康启动、每笔出款 500。这里必须查返回值。
        String loadedPrikey = WalletUtils.obtainPrikey(json, keystorePassword);
        String loadedPubkey = WalletUtils.keystoreToPubkey(json, keystorePassword);
        if (loadedPrikey == null || loadedPrikey.isBlank()
                || loadedPubkey == null || loadedPubkey.isBlank()) {
            String reason = "keystore 无法解密（obtainPrikey/keystoreToPubkey 返回空）："
                    + "检查 WALLET_KEYSTORE_PASSWORD 是否与 keystore 匹配、WALLET_KEYSTORE_JSON 是否完整";
            if (requireLoaded) {
                throw new IllegalStateException("平台热钱包 keystore 加载失败（wallet.keystore.require-loaded=true）："
                        + reason);
            }
            log.error("Failed to load platform keystore: {}", reason);
            return;
        }
        this.prikey = loadedPrikey;
        this.pubkey = loadedPubkey;
        log.info("Platform keystore loaded; pubkey present={}", !pubkey.isBlank());
    }

    private boolean looksLikePath(String s) {
        return s.contains("/") || s.contains("\\") || s.toLowerCase().endsWith(".json");
    }

    public String getPrikey() { return prikey; }
    public String getPubkey() { return pubkey; }
    public boolean isLoaded() {
        return prikey != null && !prikey.isBlank() && pubkey != null && !pubkey.isBlank();
    }
}