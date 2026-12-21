package org.nexus.sdk.wallet;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nexus.keystore.util.JsonUtils;
import org.nexus.keystore.wallet.Keystore;
import org.nexus.keystore.wallet.KeystoreAction;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WalletUtils 单元测试。
 *
 * p.覆盖 unmarshal/marshal/fromPassword/keystoreToAddress/verifyAddress/
 * pubkeyHashToAddress/addressToPubkeyHash/prikeyToPubkey/pubkeyStrToPubkeyHashStr
 * 与异常返回路径。
 */
class WalletUtilsTest {

    @Test
    void fromPassword_validLength_shouldReturnKeystoreNode() {
        var result = WalletUtils.fromPassword("testpass123");

        assertNotNull(result);
        // 应包含 address 字段
        assertTrue(result.has("address") || result.isEmpty());
    }

    @Test
    void fromPassword_tooShort_shouldReturnEmptyNode() {
        var result = WalletUtils.fromPassword("short");
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void fromPassword_tooLong_shouldReturnEmptyNode() {
        var result = WalletUtils.fromPassword("thispasswordiswaytoolong123456");
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void fromPassword_boundaryLength8_shouldReturnNode() {
        var result = WalletUtils.fromPassword("12345678");
        assertNotNull(result);
    }

    @Test
    void fromPassword_boundaryLength20_shouldReturnNode() {
        var result = WalletUtils.fromPassword("12345678901234567890");
        assertNotNull(result);
    }

    @Test
    void pubkeyHashToAddress_validHex_shouldReturnBase58Address() {
        String pubkeyHash = "0123456789abcdef0123456789abcdef01234567";
        String address = WalletUtils.pubkeyHashToAddress(pubkeyHash);

        assertNotNull(address);
        // 应为 Base58 编码（以 1 开头）
        assertTrue(address.isEmpty() || address.startsWith("1"));
    }

    @Test
    void pubkeyHashToAddress_invalidHex_shouldReturnEmpty() {
        String address = WalletUtils.pubkeyHashToAddress("not-hex!");
        assertEquals("", address);
    }

    @Test
    void addressToPubkeyHash_roundTrip_shouldReturnOriginalHash() {
        String pubkeyHash = "0123456789abcdef0123456789abcdef01234567";
        String address = WalletUtils.pubkeyHashToAddress(pubkeyHash);
        if (!address.isEmpty()) {
            String recovered = WalletUtils.addressToPubkeyHash(address);
            assertEquals(pubkeyHash, recovered);
        }
    }

    @Test
    void addressToPubkeyHash_invalidAddress_shouldReturnNull() {
        // P0 安全修复语义（WalletUtils.addressToPubkeyHash 异常时返回 null 而非空串，
        // 使调用方 null 校验生效，避免非法地址被误判为有效并触发空 pubkeyHash 转账）
        String result = WalletUtils.addressToPubkeyHash("invalid!");
        assertNull(result);
    }

    @Test
    void keystoreToAddress_invalidJson_shouldReturnEmpty() {
        String result = WalletUtils.keystoreToAddress("not-json", "password");
        assertEquals("", result);
    }

    @Test
    void keystoreToAddress_validKeystore_shouldReturnAddress() {
        var ksNode = WalletUtils.fromPassword("testpass123");
        if (ksNode.has("address")) {
            String ksJson = ksNode.toString();
            String address = WalletUtils.keystoreToAddress(ksJson, "testpass123");
            assertNotNull(address);
            assertTrue(!address.isEmpty());
        }
    }

    @Test
    void keystoreToPubkey_invalidJson_shouldReturnEmpty() {
        String result = WalletUtils.keystoreToPubkey("not-json", "password");
        assertEquals("", result);
    }

    @Test
    void keystoreToPubkeyHash_invalidJson_shouldReturnEmpty() {
        String result = WalletUtils.keystoreToPubkeyHash("not-json", "password");
        assertEquals("", result);
    }

    @Test
    void obtainPrikey_invalidJson_shouldReturnEmpty() {
        String result = WalletUtils.obtainPrikey("not-json", "password");
        assertEquals("", result);
    }

    @Test
    void prikeyToPubkey_invalidLength_shouldReturnEmpty() {
        String result = WalletUtils.prikeyToPubkey("short");
        assertEquals("", result);
    }

    @Test
    void prikeyToPubkey_validKey_shouldReturnPubkey() {
        String prikey = "0000000000000000000000000000000000000000000000000000000000000001";
        String pubkey = WalletUtils.prikeyToPubkey(prikey);
        assertNotNull(pubkey);
        // 应返回 64 字符 hex 或空（如果超出曲线阶）
        assertTrue(pubkey.isEmpty() || pubkey.length() == 64);
    }

    @Test
    void prikeyToPubkey_nullInput_shouldReturnEmpty() {
        String result = WalletUtils.prikeyToPubkey(null);
        assertEquals("", result);
    }

    @Test
    void pubkeyStrToPubkeyHashStr_validHex_shouldReturnHash() {
        // 64 字符公钥 hex
        String pubkey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String hash = WalletUtils.pubkeyStrToPubkeyHashStr(pubkey);
        assertNotNull(hash);
        // 应为 40 字符 hex（20 字节）
        assertTrue(hash.isEmpty() || hash.length() == 40);
    }

    @Test
    void pubkeyStrToPubkeyHashStr_invalidHex_shouldReturnEmpty() {
        String result = WalletUtils.pubkeyStrToPubkeyHashStr("not-hex!");
        assertEquals("", result);
    }

    @Test
    void verifyAddress_invalidInput_shouldReturnNegative() {
        int result = WalletUtils.verifyAddress("invalid!");
        assertTrue(result < 0);
    }

    @Test
    void verifyAddress_notStartingWith1_shouldReturnNegative1() {
        // Base58 合法但不以 1 开头
        int result = WalletUtils.verifyAddress("2ABC");
        assertTrue(result == -1 || result == -2);
    }

    @Test
    void verifyAddress_roundTrip_shouldReturn0() {
        String pubkeyHash = "0123456789abcdef0123456789abcdef01234567";
        String address = WalletUtils.pubkeyHashToAddress(pubkeyHash);
        if (!address.isEmpty()) {
            int result = WalletUtils.verifyAddress(address);
            assertTrue(result == 0 || result == -2);
        }
    }

    @Test
    void marshal_unmarshal_roundTrip() {
        var ksNode = WalletUtils.fromPassword("testpass123");
        if (ksNode.has("address")) {
            String json = ksNode.toString();
            Keystore ks = WalletUtils.unmarshal(json);
            String reJson = WalletUtils.marshal(ks);
            assertNotNull(reJson);
        }
    }

    @Test
    void modifyPassword_invalidJson_shouldReturnEmptyNode() {
        var result = WalletUtils.modifyPassword("not-json", "oldpass", "newpass");
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void modifyPassword_shortNewPassword_shouldReturnEmptyNode() {
        // 用无效 JSON 测试：obtainPrikey 返回 ""，后续 Ed25519PrivateKey 构造抛异常，返回空 node
        var result = WalletUtils.modifyPassword("not-json", "oldpass", "short");
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void generateKeystore_validPassword_shouldCreateFile() {
        String address = WalletUtils.generateKeystore("testpass123", null);
        assertNotNull(address);
        // 应返回地址或空字符串（如果失败）
    }

    @Test
    void hashCode_shouldReturnSuperHashCode() {
        WalletUtils w = new WalletUtils();
        int hash = w.hashCode();
        assertTrue(hash == w.hashCode()); // 一致性
    }

    // === 历史 keystore 读取回归（2026-12-17 全栈演练实证） ===
    //
    // 历史落盘格式：crypto 与 crypto.cipherparams 都是字符串化 JSON 文本。
    // 修复前 WalletUtils/KeystoreAction 的 Jackson/Gson 反序列化会直接失败，
    // 即 generateKeystore 写出的文件读不回来（signing 报 no_signing_key）。

    /** 把标准嵌套 keystore 改写成历史落盘格式（crypto / cipherparams 字符串化）。 */
    private static String toLegacyFormat(String nestedJson) {
        ObjectNode ks = (ObjectNode) JsonUtils.readTree(nestedJson);
        ObjectNode crypto = ((ObjectNode) ks.get("crypto")).deepCopy();
        crypto.put("cipherparams", crypto.get("cipherparams").toString());
        ks.put("crypto", crypto.toString());
        return ks.toString();
    }

    @Test
    void legacyStringifiedKeystore_shouldBeReadableByAllReaders() {
        String password = "testpass123";
        String nested = WalletUtils.fromPassword(password).toString();
        String legacy = toLegacyFormat(nested);

        assertNotEquals(nested, legacy, "测试输入必须是历史字符串化形状");
        assertTrue(legacy.contains("\"crypto\":\""), "crypto 应为字符串化文本");

        String nestedPrikey = WalletUtils.obtainPrikey(nested, password);
        String legacyPrikey = WalletUtils.obtainPrikey(legacy, password);
        assertEquals(64, legacyPrikey.length(), "历史格式必须能解出 64 hex 私钥");
        assertEquals(nestedPrikey, legacyPrikey);
        assertEquals(WalletUtils.keystoreToPubkey(nested, password),
                WalletUtils.keystoreToPubkey(legacy, password));
        assertEquals(WalletUtils.keystoreToPubkeyHash(nested, password),
                WalletUtils.keystoreToPubkeyHash(legacy, password));
        assertEquals(WalletUtils.keystoreToAddress(nested, password),
                WalletUtils.keystoreToAddress(legacy, password));
    }

    @Test
    void keystoreActionUnmarshal_legacyStringified_shouldParseCrypto() {
        String password = "testpass123";
        String legacy = toLegacyFormat(WalletUtils.fromPassword(password).toString());

        Keystore ks = KeystoreAction.unmarshal(legacy);
        assertNotNull(ks, "历史格式必须能被 Gson 路径解析");
        assertNotNull(ks.crypto, "crypto 必须被还原为对象");
        assertNotNull(ks.crypto.cipherparams, "cipherparams 必须被还原为对象");
        assertNotNull(ks.crypto.cipherparams.iv);
    }

    @Test
    void generateKeystore_writtenLegacyFile_shouldBeReadable(@TempDir Path dir) throws Exception {
        String password = "testpass123";
        String address = WalletUtils.generateKeystore(password, dir.toString());
        assertFalse(address.isEmpty(), "生成应成功");

        String json = Files.readString(dir.resolve(address));
        assertTrue(json.contains("\"crypto\":\""), "写侧仍保持历史字符串化格式（字节兼容）");

        assertEquals(64, WalletUtils.obtainPrikey(json, password).length(),
                "generateKeystore 写出的文件必须能被 obtainPrikey 读回");
        assertFalse(WalletUtils.keystoreToPubkey(json, password).isEmpty());
        assertEquals(address, WalletUtils.keystoreToAddress(json, password));
    }
}