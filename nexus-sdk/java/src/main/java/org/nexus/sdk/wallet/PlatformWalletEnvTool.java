package org.nexus.sdk.wallet;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.io.BufferedReader;
import java.io.Console;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 平台热钱包 keystore → 部署变量派生工具（2026-12-18，prod 阻断项配套）。
 *
 * <p>背景：平台热钱包的私钥只存在于 signing 的 keystore 中，而 gateway
 * （{@code NEX_GATEWAY_PLATFORM_PUBKEY}）与 wallet（{@code NEX_WALLET_PLATFORM_PUBKEY}
 * / 地址）需要的是**由它派生**的公钥与地址。此前这些值靠人工抄写，抄错/漏下发都会
 * 让出款链路 fail-closed（见板 20261114-2228）。本工具让持有方只需交付
 * "keystore 文件 + 口令"，其余 6 个值一次性派生并自校验。</p>
 *
 * <p><b>生产不生成、不轮换 keystore</b>：平台地址由 keystore 派生，换钥=资金迁移仪式，
 * 不属于工程操作（同板提案 §四）。为了让 dev/staging 能在没有持有方密钥时自举，
 * 工具提供 {@code --generate}：一次性生成**全新地址**（无余额、无历史），输出会打
 * DEV/STAGING ONLY 横幅；生产禁止用它替换已有平台钱包。其余路径只做离线派生与校验：
 * 不联网、不落盘、不回显口令、不打印私钥。</p>
 *
 * <p>用法：
 * <pre>
 * ./gradlew :nexus-sdk:java:platformWalletEnv --args="--keystore /secure/platform-keystore.json"
 * ./gradlew :nexus-sdk:java:platformWalletEnv --args="--keystore ks.json --password-file /secure/pw.txt"
 * </pre>
 * 输出为可直接粘贴进 {@code .env.prod} / {@code nexus-secrets} 的键值块；
 * {@code WALLET_KEYSTORE_PASSWORD} 故意留空（口令由持有方自行填回，避免出现在终端与日志）。</p>
 */
public final class PlatformWalletEnvTool {

    private PlatformWalletEnvTool() {
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            System.exit(1);
        }
    }

    static void run(String[] args) throws Exception {
        String keystorePath = null;
        String keystoreJson = null;
        String passwordFile = null;
        String outKeystore = null;
        boolean generate = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--keystore":
                    keystorePath = value(args, ++i, arg);
                    break;
                case "--keystore-json":
                    keystoreJson = value(args, ++i, arg);
                    break;
                case "--password-file":
                    passwordFile = value(args, ++i, arg);
                    break;
                case "--generate":
                    generate = true;
                    break;
                case "--out-keystore":
                    outKeystore = value(args, ++i, arg);
                    break;
                case "-h":
                case "--help":
                    usage();
                    return;
                default:
                    throw new IllegalArgumentException("未知参数: " + arg);
            }
        }
        String password = passwordFile != null
                ? Files.readString(Paths.get(passwordFile), StandardCharsets.UTF_8).trim()
                : readPassword();

        if (generate) {
            // 仅用于 dev/staging 自举：生成的是**全新地址**，没有任何链上余额；
            // 生产平台钱包地址是资金入口，换钥=资金迁移仪式，绝不能走本分支。
            String json = WalletUtils.fromPassword(password).toString();
            Map<String, String> env = derive(json, password);
            System.out.println("# !!! DEV/STAGING ONLY !!! 本次 keystore 为一次性生成，地址无余额、无历史；");
            System.out.println("#     生产必须由平台热钱包持有方交付原 keystore，禁止用本输出替换已有平台钱包。");
            printEnvBlock(env);
            if (outKeystore != null) {
                Files.writeString(Paths.get(outKeystore), json, StandardCharsets.UTF_8);
                System.out.println("# keystore 已写入: " + outKeystore + "（勿提交仓库；生产改用持有方交付件）");
            }
            return;
        }

        if (keystoreJson == null && keystorePath == null) {
            usage();
            throw new IllegalArgumentException("必须提供 --keystore <文件> / --keystore-json <JSON>，或 --generate");
        }
        if (keystoreJson == null) {
            keystoreJson = Files.readString(Paths.get(keystorePath), StandardCharsets.UTF_8);
        }
        printEnvBlock(derive(keystoreJson, password));
    }

    private static void printEnvBlock(Map<String, String> env) {
        System.out.println("# === 平台热钱包部署变量（由 keystore 派生；共 6 个值，三处必须同源）===");
        System.out.println("# WALLET_KEYSTORE_PASSWORD 故意留空：请把刚才输入的口令填回（不要提交进仓库）");
        for (Map.Entry<String, String> entry : env.entrySet()) {
            System.out.println(entry.getKey() + "=" + entry.getValue());
        }
        System.out.println("# 自校验：pubkey=" + env.get("NEX_GATEWAY_PLATFORM_PUBKEY")
                + " address=" + env.get("NEX_SETTLEMENT_PLATFORM_ADDRESS"));
        System.out.println("# 注意：NEX_SETTLEMENT_PLATFORM_ADDRESS / 退款地址 / wallet 地址均为该平台地址；");
        System.out.println("#       若链上另有独立归集地址，请按业务口径改 NEX_SETTLEMENT_PLATFORM_ADDRESS。");
    }

    /**
     * 派生并自校验。任何一项为空/非法都抛 {@link IllegalArgumentException} ——
     * {@link WalletUtils} 会把解密失败吞成空串，必须由本方法显式拦截。
     */
    @SuppressFBWarnings(value = "HARD_CODE_PASSWORD",
            justification = "WALLET_KEYSTORE_PASSWORD 故意输出空占位值，口令由持有方自行填回；"
                    + "本方法不持有、不打印任何真实口令")
    static Map<String, String> derive(String keystoreJson, String password) {
        if (keystoreJson == null || keystoreJson.isBlank()) {
            throw new IllegalArgumentException("keystore JSON 为空");
        }
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("口令为空");
        }
        String prikey = WalletUtils.obtainPrikey(keystoreJson, password);
        String pubkey = WalletUtils.keystoreToPubkey(keystoreJson, password);
        String address = WalletUtils.keystoreToAddress(keystoreJson, password);
        if (prikey.isBlank() || pubkey.isBlank()) {
            throw new IllegalArgumentException(
                    "keystore 无法解密：检查口令是否匹配、JSON 是否完整（WalletUtils 会把失败吞成空串）");
        }
        if (pubkey.length() != 64) {
            throw new IllegalArgumentException("派生出的公钥长度非法（期望 64 hex，实际 " + pubkey.length() + "）");
        }
        if (address == null || address.isBlank() || WalletUtils.verifyAddress(address) != 0) {
            throw new IllegalArgumentException("keystore 内地址非法（Base58/校验和失败）：" + address);
        }
        String compact = WalletUtils.marshal(WalletUtils.unmarshal(keystoreJson));
        if (compact == null || compact.isBlank()) {
            throw new IllegalArgumentException("keystore JSON 无法规范化");
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("WALLET_KEYSTORE_JSON", compact);
        env.put("WALLET_KEYSTORE_PASSWORD", "");
        env.put("WALLET_KEYSTORE_REQUIRED", "true");
        env.put("NEX_GATEWAY_PLATFORM_PUBKEY", pubkey);
        env.put("NEX_WALLET_PLATFORM_PUBKEY", pubkey);
        env.put("NEX_GATEWAY_REFUND_PLATFORM_ADDRESS", address);
        env.put("NEX_WALLET_PLATFORM_ADDRESS", address);
        env.put("NEX_SETTLEMENT_PLATFORM_ADDRESS", address);
        return env;
    }

    /** 优先用 Console 无回显读取；管道/IDE 下退回 stdin（终端可见，提示改用 --password-file）。 */
    private static String readPassword() throws Exception {
        Console console = System.console();
        if (console != null) {
            char[] chars = console.readPassword("平台热钱包 keystore 口令（不回显）: ");
            return chars == null ? "" : new String(chars);
        }
        System.err.println("提示：当前环境无法无回显读取口令（建议用 --password-file 指向仅本人可读的文件）。");
        System.err.print("平台热钱包 keystore 口令: ");
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line = reader.readLine();
        return line == null ? "" : line.trim();
    }

    private static String value(String[] args, int index, String flag) {
        if (index >= args.length || args[index].startsWith("--")) {
            throw new IllegalArgumentException(flag + " 缺少取值");
        }
        return args[index];
    }

    private static void usage() {
        System.out.println("用法: ./gradlew :nexus-sdk:java:platformWalletEnv --args=\"--keystore <文件>\"");
        System.out.println("      [--password-file <文件>]  口令文件（推荐；缺省则交互/ stdin 读取）");
        System.out.println("      [--keystore-json <JSON>]  直接传 keystore JSON（注意 shell 转义）");
        System.out.println("      [--generate]              生成一次性 dev/staging keystore（禁止用于生产）");
        System.out.println("      [--out-keystore <文件>]   与 --generate 搭配，把生成的 keystore 写到文件");
        System.out.println("说明: 派生只做离线自校验；不打印私钥、不落盘（--out-keystore 除外）。");
    }
}
