package org.nexus.signing.keystore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.sdk.wallet.WalletUtils;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformKeystore} 单元测试。
 *
 * <p>覆盖场景：
 * <ul>
 *   <li>keystoreJson 未配置（空/null）→ init 跳过，prikey/pubkey 为 null</li>
 *   <li>keystoreJson 内联 JSON → init 解析出 prikey/pubkey</li>
 *   <li>keystoreJson 指向文件路径 → init 从文件读取并解析</li>
 *   <li>keystoreJson 指向不存在文件 → init 失败，prikey/pubkey 为 null</li>
 *   <li>keystoreJson 无效 JSON → init 解析失败，prikey/pubkey 为 null</li>
 *   <li>2026-12-18 prod 部署阻断项：require-loaded=true（prod 档）时，未配置 / 文件读不出 /
 *       口令错一律启动失败（{@link IllegalStateException}），不再"健康启动 + 每笔出款 500"</li>
 * </ul></p>
 */
@ExtendWith(MockitoExtension.class)
public class PlatformKeystoreTest {

    /** 注意：WalletUtils.fromPassword 对口令长度有 8..20 的硬限制（超界返回空 ObjectNode）。 */
    private static final String PASSWORD = "password123";

    private PlatformKeystore keystore;

    @BeforeEach
    public void setUp() throws Exception {
        keystore = new PlatformKeystore();
    }

    private void setField(String name, Object value) throws Exception {
        Field f = PlatformKeystore.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(keystore, value);
    }

    @Test
    public void testInit_blankJson_skipsLoading() throws Exception {
        setField("keystoreJson", "");
        keystore.init();
        assertNull(keystore.getPrikey());
        assertNull(keystore.getPubkey());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_nullJson_skipsLoading() throws Exception {
        setField("keystoreJson", null);
        keystore.init();
        assertNull(keystore.getPrikey());
        assertNull(keystore.getPubkey());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_inlineJson_loadsKeys() throws Exception {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        setField("keystoreJson", json);
        setField("keystorePassword", PASSWORD);
        keystore.init();
        assertNotNull(keystore.getPrikey());
        assertNotNull(keystore.getPubkey());
        assertTrue(keystore.isLoaded());
    }

    @Test
    public void testInit_filePath_loadsKeys() throws Exception {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        Path tempFile = Files.createTempFile("platform-keystore-", ".json");
        Files.write(tempFile, json.getBytes());
        try {
            setField("keystoreJson", tempFile.toString());
            setField("keystorePassword", PASSWORD);
            keystore.init();
            assertNotNull(keystore.getPrikey());
            assertNotNull(keystore.getPubkey());
            assertTrue(keystore.isLoaded());
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    public void testInit_nonExistentFile_skipsLoading() throws Exception {
        setField("keystoreJson", "/nonexistent/path/keystore.json");
        setField("keystorePassword", "password");
        keystore.init();
        assertNull(keystore.getPrikey());
        assertNull(keystore.getPubkey());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_invalidJson_skipsLoading() throws Exception {
        setField("keystoreJson", "not-a-valid-keystore-json");
        setField("keystorePassword", "password");
        keystore.init();
        // WalletUtils 对无效 JSON 返回空字符串而非抛异常——init() 现按空返回值判定失败，
        // 不写入 prikey/pubkey（dev/test 档只记 ERROR 后继续启动）。
        assertNull(keystore.getPrikey());
        assertNull(keystore.getPubkey());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testIsLoaded_falseWhenOnlyPrikeySet() throws Exception {
        // 直接通过反射设置 prikey 但不设置 pubkey → isLoaded 应为 false
        Field prikeyField = PlatformKeystore.class.getDeclaredField("prikey");
        prikeyField.setAccessible(true);
        prikeyField.set(keystore, "some-prikey");
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testIsLoaded_trueWhenBothSet() throws Exception {
        Field prikeyField = PlatformKeystore.class.getDeclaredField("prikey");
        prikeyField.setAccessible(true);
        prikeyField.set(keystore, "some-prikey");
        Field pubkeyField = PlatformKeystore.class.getDeclaredField("pubkey");
        pubkeyField.setAccessible(true);
        pubkeyField.set(keystore, "some-pubkey");
        assertTrue(keystore.isLoaded());
    }

    // ==================== prod 档启动守卫（2026-12-18） ====================

    @Test
    public void testInit_prodRequiresKeystore_refusesToStartWhenMissing() throws Exception {
        setField("keystoreJson", "");
        setField("requireLoaded", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, keystore::init);

        // 报错必须点名要注入的键与后果，否则运维只看到"起不来"
        assertTrue(ex.getMessage().contains("WALLET_KEYSTORE_JSON"), ex.getMessage());
        assertTrue(ex.getMessage().contains("WALLET_KEYSTORE_PASSWORD"), ex.getMessage());
        assertTrue(ex.getMessage().contains("WALLET_KEYSTORE_REQUIRED=false"), ex.getMessage());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_prodRequiresKeystore_refusesToStartOnWrongPassword() throws Exception {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        setField("keystoreJson", json);
        // WalletUtils 把解密失败吞成空串：旧实现此时仍打 INFO 'loaded'，必须靠返回值拦截
        setField("keystorePassword", "wrong-password");
        setField("requireLoaded", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, keystore::init);

        assertTrue(ex.getMessage().contains("WALLET_KEYSTORE_PASSWORD"), ex.getMessage());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_prodRequiresKeystore_refusesToStartOnUnreadableFile() throws Exception {
        setField("keystoreJson", "/nonexistent/path/keystore.json");
        setField("keystorePassword", PASSWORD);
        setField("requireLoaded", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, keystore::init);

        assertTrue(ex.getMessage().contains("文件读取失败"), ex.getMessage());
        assertFalse(keystore.isLoaded());
    }

    @Test
    public void testInit_prodRequiresKeystore_loadsValidKeystore() throws Exception {
        String json = WalletUtils.fromPassword(PASSWORD).toString();
        String expectedPrikey = WalletUtils.obtainPrikey(json, PASSWORD);
        String expectedPubkey = WalletUtils.keystoreToPubkey(json, PASSWORD);
        setField("keystoreJson", json);
        setField("keystorePassword", PASSWORD);
        setField("requireLoaded", true);

        keystore.init();

        assertTrue(keystore.isLoaded());
        assertEquals(expectedPrikey, keystore.getPrikey());
        assertEquals(expectedPubkey, keystore.getPubkey());
    }
}
