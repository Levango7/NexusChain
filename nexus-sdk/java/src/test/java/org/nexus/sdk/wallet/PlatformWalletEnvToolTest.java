package org.nexus.sdk.wallet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformWalletEnvTool} 回归测试（2026-12-18，prod 阻断项配套）。
 *
 * <p>锁住的语义：只需 keystore + 口令，就能派生 gateway/wallet/signing 三处同源的
 * 公钥与地址；口令错/JSON 坏必须显式报错（防 WalletUtils 吞空串），且口令不回显。</p>
 */
class PlatformWalletEnvToolTest {

    private static final String PASSWORD = "password123";

    @Test
    void deriveProducesAllDeploymentValuesFromSameKeystore() {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        String pubkey = WalletUtils.keystoreToPubkey(json, PASSWORD);
        String address = WalletUtils.keystoreToAddress(json, PASSWORD);
        assertFalse(pubkey.isBlank(), "测试 keystore 未生成有效公钥");
        assertEquals(0, WalletUtils.verifyAddress(address), "测试 keystore 地址校验失败");

        Map<String, String> env = PlatformWalletEnvTool.derive(json, PASSWORD);

        assertEquals(pubkey, env.get("NEX_GATEWAY_PLATFORM_PUBKEY"));
        assertEquals(pubkey, env.get("NEX_WALLET_PLATFORM_PUBKEY"));
        assertEquals(address, env.get("NEX_GATEWAY_REFUND_PLATFORM_ADDRESS"));
        assertEquals(address, env.get("NEX_WALLET_PLATFORM_ADDRESS"));
        assertEquals(address, env.get("NEX_SETTLEMENT_PLATFORM_ADDRESS"));
        assertEquals("true", env.get("WALLET_KEYSTORE_REQUIRED"));
        // 口令绝不回显：输出块里该键保持空值，由持有方自行填回
        assertEquals("", env.get("WALLET_KEYSTORE_PASSWORD"));
        // .env 单行约束：keystore JSON 必须压成一行
        assertTrue(env.get("WALLET_KEYSTORE_JSON").contains("\"address\""));
        assertFalse(env.get("WALLET_KEYSTORE_JSON").contains("\n"));
    }

    @Test
    void deriveRejectsWrongPassword() {
        String json = WalletUtils.fromPassword(PASSWORD).toString();

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> PlatformWalletEnvTool.derive(json, "wrong-password"));

        assertTrue(ex.getMessage().contains("无法解密"), ex.getMessage());
    }

    @Test
    void deriveRejectsBlankInput() {
        assertThrows(IllegalArgumentException.class, () -> PlatformWalletEnvTool.derive("", PASSWORD));
        assertThrows(IllegalArgumentException.class,
                () -> PlatformWalletEnvTool.derive(WalletUtils.fromPassword(PASSWORD).toString(), ""));
    }

    @Test
    void generateProducesUsableKeystoreAndEnvBlock(@TempDir Path dir) throws Exception {
        Path passwordFile = dir.resolve("password.txt");
        Files.writeString(passwordFile, PASSWORD, StandardCharsets.UTF_8);
        Path outKeystore = dir.resolve("generated-keystore.json");

        PrintStream originalOut = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            PlatformWalletEnvTool.run(new String[]{
                    "--generate",
                    "--password-file", passwordFile.toString(),
                    "--out-keystore", outKeystore.toString()});
        } finally {
            System.setOut(originalOut);
        }

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("DEV/STAGING ONLY"), output);
        assertTrue(output.contains("WALLET_KEYSTORE_JSON={"), output);

        // 生成物必须能被后续 derive 正常解密（证明写出的 keystore 与口令匹配）
        String generatedJson = Files.readString(outKeystore, StandardCharsets.UTF_8);
        Map<String, String> env = PlatformWalletEnvTool.derive(generatedJson, PASSWORD);
        assertEquals(64, env.get("NEX_GATEWAY_PLATFORM_PUBKEY").length());
        assertEquals(0, WalletUtils.verifyAddress(env.get("NEX_WALLET_PLATFORM_ADDRESS")));
        assertFalse(output.contains(PASSWORD), "口令不得回显");
    }

    @Test
    void runReadsKeystoreAndPasswordFileAndPrintsEnvBlock(@TempDir Path dir) throws Exception {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        Path keystore = dir.resolve("platform-keystore.json");
        Files.writeString(keystore, json, StandardCharsets.UTF_8);
        Path passwordFile = dir.resolve("password.txt");
        Files.writeString(passwordFile, PASSWORD, StandardCharsets.UTF_8);

        PrintStream originalOut = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            PlatformWalletEnvTool.run(new String[]{
                    "--keystore", keystore.toString(),
                    "--password-file", passwordFile.toString()});
        } finally {
            System.setOut(originalOut);
        }

        String output = buffer.toString(StandardCharsets.UTF_8);
        String pubkey = WalletUtils.keystoreToPubkey(json, PASSWORD);
        assertTrue(output.contains("NEX_GATEWAY_PLATFORM_PUBKEY=" + pubkey), output);
        assertTrue(output.contains("NEX_WALLET_PLATFORM_PUBKEY=" + pubkey), output);
        assertTrue(output.contains("WALLET_KEYSTORE_PASSWORD="), output);
        // 口令不回显到 stdout
        assertFalse(output.contains(PASSWORD), output);
    }
}
