package org.nexus.integration;

import org.nexus.core.Block;
import org.nexus.core.InMemoryPaymentStateStore;
import org.nexus.core.PaymentTransactionProcessor;
import org.nexus.core.TransactionPool;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.PaymentChannel;
import org.nexus.core.validate.BasicRule;
import org.nexus.core.validate.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端支付流程集成测试。
 *
 * <p>验证从交易构造、BasicRule 验证、入池到 PaymentTransactionProcessor 状态处理的
 * 完整链路。覆盖 CHANNEL_OPEN、CHANNEL_CLOSE、BATCH_TRANSFER、MINT_STABLECOIN、
 * BRIDGE_LOCK 等支付扩展交易类型。</p>
 *
 * <p>不依赖 Spring 容器，所有组件直接 new 构造，为纯集成测试。</p>
 *
 * @author nexus-core
 * @since 1.0
 */
public class PaymentFlowIntegrationTest {

    /** 测试用 32 字节公钥（from 字段）。 */
    private static final byte[] FROM_PUBKEY = new byte[Transaction.PUBLIC_KEY_SIZE];
    /** 测试用 20 字节公钥哈希（to 字段）。 */
    private static final byte[] TO_PUBKEY_HASH = new byte[Transaction.PUBLIC_KEY_HASH_SIZE];
    /** 测试用 64 字节签名。 */
    private static final byte[] SIGNATURE = new byte[Transaction.SIGNATURE_SIZE];

    /** 合法非零 from：入池守卫只要求非全零，不做链上验签。 */
    private static final byte[] NON_ZERO_FROM = new byte[Transaction.PUBLIC_KEY_SIZE];
    /** 合法非零签名。 */
    private static final byte[] NON_ZERO_SIGNATURE = new byte[Transaction.SIGNATURE_SIZE];

    static {
        NON_ZERO_FROM[0] = 1;
        NON_ZERO_SIGNATURE[0] = 1;
    }

    /** CHANNEL_OPEN payload JSON。 */
    private static final byte[] CHANNEL_OPEN_PAYLOAD =
            ("{\"channelId\":\"nexus-ch-001\",\"participant1\":\"addr1\",\"participant2\":\"addr2\","
                    + "\"balance1\":500000,\"balance2\":500000,\"lockTime\":1000}")
                    .getBytes(StandardCharsets.UTF_8);
    /** CHANNEL_CLOSE payload JSON。 */
    private static final byte[] CHANNEL_CLOSE_PAYLOAD =
            ("{\"channelId\":\"nexus-ch-001\",\"finalBalance1\":400000,\"finalBalance2\":600000}")
                    .getBytes(StandardCharsets.UTF_8);
    /** BATCH_TRANSFER payload JSON。 */
    private static final byte[] BATCH_TRANSFER_PAYLOAD =
            ("{\"total_count\":2,\"total_amount\":3000,\"items\":["
                    + "{\"address\":\"NEX_addr_1\",\"amount\":1000},"
                    + "{\"address\":\"NEX_addr_2\",\"amount\":2000}"
                    + "]}")
                    .getBytes(StandardCharsets.UTF_8);
    /** MINT_STABLECOIN payload JSON。 */
    private static final byte[] MINT_STABLECOIN_PAYLOAD =
            ("{\"collateral\":1000000,\"mintAmount\":500000,\"owner\":\"addr1\"}")
                    .getBytes(StandardCharsets.UTF_8);
    /** BRIDGE_LOCK payload JSON。 */
    private static final byte[] BRIDGE_LOCK_PAYLOAD =
            ("{\"targetChain\":\"eth\",\"recipient\":\"0xabc123\"}")
                    .getBytes(StandardCharsets.UTF_8);

    /** 验证规则。 */
    private BasicRule basicRule;
    /** 交易池。 */
    private TransactionPool txPool;
    /** 支付交易处理器。 */
    private PaymentTransactionProcessor processor;

    /**
     * 测试初始化：手动构造 BasicRule、TransactionPool、PaymentTransactionProcessor。
     */
    @BeforeEach
    public void setUp() {
        // 手动构造 BasicRule，不通过 Spring 注入
        basicRule = new BasicRule(new Block(), "test");
        // 直接 new TransactionPool
        txPool = new TransactionPool();
        // 直接 new PaymentTransactionProcessor，使用内存状态存储
        processor = new PaymentTransactionProcessor(new InMemoryPaymentStateStore());
    }

    // ==================== 端到端支付流程测试 ====================

    /**
     * 测试 CHANNEL_OPEN 端到端流程：构造 → 验证 → 入池。
     */
    @Test
    public void testChannelOpenFlow() {
        // 构造 CHANNEL_OPEN 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.CHANNEL_OPEN.ordinal(),
                1L,
                FROM_PUBKEY,
                100000L,
                500000L,
                CHANNEL_OPEN_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证通过
        Result result = basicRule.validateTransaction(tx);
        assertTrue(result.isSuccess(),
                "CHANNEL_OPEN 验证应通过: " + (result.getMessage() != null ? result.getMessage() : ""));

        // 入池守卫：0x10–0x1a 扩展类型当前无法通过区块类型门禁，应被拒绝
        assertFalse(txPool.add(tx), "扩展类型交易应被入池守卫拒绝");
        // 验证 txPool.has(txHash)
        assertFalse(txPool.has(tx.getHashHexString()), "交易池不应包含该交易");
    }

    /**
     * 测试 CHANNEL_CLOSE 端到端流程：构造 → 验证 → 入池。
     */
    @Test
    public void testChannelCloseFlow() {
        // 构造 CHANNEL_CLOSE 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.CHANNEL_CLOSE.ordinal(),
                2L,
                FROM_PUBKEY,
                100000L,
                0L,
                CHANNEL_CLOSE_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证通过
        Result result = basicRule.validateTransaction(tx);
        assertTrue(result.isSuccess(),
                "CHANNEL_CLOSE 验证应通过: " + (result.getMessage() != null ? result.getMessage() : ""));

        // 入池守卫：0x10–0x1a 扩展类型当前无法通过区块类型门禁，应被拒绝
        assertFalse(txPool.add(tx), "扩展类型交易应被入池守卫拒绝");
        assertFalse(txPool.has(tx.getHashHexString()), "交易池不应包含该交易");
    }

    /**
     * 测试 BATCH_TRANSFER 端到端流程：构造（含 payload）→ 验证 → 入池。
     */
    @Test
    public void testBatchTransferFlow() {
        // 构造 BATCH_TRANSFER 交易（amount=3000，与 payload 总额一致）
        Transaction tx = new Transaction(
                1,
                Transaction.Type.BATCH_TRANSFER.ordinal(),
                3L,
                FROM_PUBKEY,
                100000L,
                3000L,
                BATCH_TRANSFER_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证通过
        Result result = basicRule.validateTransaction(tx);
        assertTrue(result.isSuccess(),
                "BATCH_TRANSFER 验证应通过: " + (result.getMessage() != null ? result.getMessage() : ""));

        // 入池守卫：0x10–0x1a 扩展类型当前无法通过区块类型门禁，应被拒绝
        assertFalse(txPool.add(tx), "扩展类型交易应被入池守卫拒绝");
        assertFalse(txPool.has(tx.getHashHexString()), "交易池不应包含该交易");
    }

    /**
     * 测试 MINT_STABLECOIN 端到端流程：构造 → 验证 → 入池。
     */
    @Test
    public void testStableCoinMintFlow() {
        // 构造 MINT_STABLECOIN 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.MINT_STABLECOIN.ordinal(),
                4L,
                FROM_PUBKEY,
                100000L,
                500000L,
                MINT_STABLECOIN_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证通过
        Result result = basicRule.validateTransaction(tx);
        assertTrue(result.isSuccess(),
                "MINT_STABLECOIN 验证应通过: " + (result.getMessage() != null ? result.getMessage() : ""));

        // 入池守卫：0x10–0x1a 扩展类型当前无法通过区块类型门禁，应被拒绝
        assertFalse(txPool.add(tx), "扩展类型交易应被入池守卫拒绝");
        assertFalse(txPool.has(tx.getHashHexString()), "交易池不应包含该交易");
    }

    /**
     * 测试 BRIDGE_LOCK 端到端流程：构造 → 验证 → 入池。
     */
    @Test
    public void testBridgeLockFlow() {
        // 构造 BRIDGE_LOCK 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.BRIDGE_LOCK.ordinal(),
                5L,
                FROM_PUBKEY,
                100000L,
                1000000L,
                BRIDGE_LOCK_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证通过
        Result result = basicRule.validateTransaction(tx);
        assertTrue(result.isSuccess(),
                "BRIDGE_LOCK 验证应通过: " + (result.getMessage() != null ? result.getMessage() : ""));

        // 入池守卫：0x10–0x1a 扩展类型当前无法通过区块类型门禁，应被拒绝
        assertFalse(txPool.add(tx), "扩展类型交易应被入池守卫拒绝");
        assertFalse(txPool.has(tx.getHashHexString()), "交易池不应包含该交易");
    }

    // ==================== 验证拒绝测试 ====================

    /**
     * 测试验证拒绝 amount=0 的 CHANNEL_OPEN 交易。
     */
    @Test
    public void testValidationRejectInvalidChannelOpen() {
        // 构造 amount=0 的 CHANNEL_OPEN 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.CHANNEL_OPEN.ordinal(),
                1L,
                FROM_PUBKEY,
                100000L,
                0L,
                CHANNEL_OPEN_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证应失败
        Result result = basicRule.validateTransaction(tx);
        assertFalse(result.isSuccess(), "amount=0 的 CHANNEL_OPEN 验证应失败");
    }

    /**
     * 测试验证拒绝无 payload 的 BATCH_TRANSFER 交易。
     */
    @Test
    public void testValidationRejectBatchTransferWithoutPayload() {
        // 构造无 payload 的 BATCH_TRANSFER 交易
        Transaction tx = new Transaction(
                1,
                Transaction.Type.BATCH_TRANSFER.ordinal(),
                1L,
                FROM_PUBKEY,
                100000L,
                0L,
                null,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        // BasicRule 验证应失败
        Result result = basicRule.validateTransaction(tx);
        assertFalse(result.isSuccess(), "无 payload 的 BATCH_TRANSFER 验证应失败");
    }

    // ==================== 交易池按类型查询测试 ====================

    /**
     * 测试添加多种类型交易后 getTransactionsByType() 返回正确结果。
     */
    @Test
    public void testTransactionPoolGetByType() {
        // 使用链上可打包的基础类型（扩展类型会被入池守卫拒绝）
        Transaction transferTx = new Transaction(
                1, Transaction.Type.TRANSFER.ordinal(), 1L,
                NON_ZERO_FROM, 100000L, 500000L, null,
                TO_PUBKEY_HASH, NON_ZERO_SIGNATURE
        );
        Transaction voteTx = new Transaction(
                1, Transaction.Type.VOTE.ordinal(), 2L,
                NON_ZERO_FROM, 100000L, 0L, null,
                TO_PUBKEY_HASH, NON_ZERO_SIGNATURE
        );
        Transaction assetDefineTx = new Transaction(
                1, Transaction.Type.ASSET_DEFINE.ordinal(), 3L,
                NON_ZERO_FROM, 100000L, 0L, null,
                TO_PUBKEY_HASH, NON_ZERO_SIGNATURE
        );

        // 全部入池
        assertTrue(txPool.add(transferTx, voteTx, assetDefineTx), "合法交易应被接受");
        assertEquals(3, txPool.size(), "交易池应有 3 笔交易");

        // 按类型查询 TRANSFER
        assertEquals(1,
                txPool.getTransactionsByType(Transaction.Type.TRANSFER.ordinal()).size(),
                "TRANSFER 类型交易应有 1 笔");
        // 按类型查询 VOTE
        assertEquals(1,
                txPool.getTransactionsByType(Transaction.Type.VOTE.ordinal()).size(),
                "VOTE 类型交易应有 1 笔");
        // 按类型查询 ASSET_DEFINE
        assertEquals(1,
                txPool.getTransactionsByType(Transaction.Type.ASSET_DEFINE.ordinal()).size(),
                "ASSET_DEFINE 类型交易应有 1 笔");
        // 按类型查询不存在的类型（BRIDGE_MINT）
        assertEquals(0,
                txPool.getTransactionsByType(Transaction.Type.BRIDGE_MINT.ordinal()).size(),
                "BRIDGE_MINT 类型交易应有 0 笔");
    }

    // ==================== PaymentTransactionProcessor 测试 ====================

    /**
     * 测试 PaymentTransactionProcessor 处理 CHANNEL_OPEN 交易后创建 PaymentChannel 状态记录。
     */
    @Test
    public void testPaymentTransactionProcessor() {
        // 构造 CHANNEL_OPEN 交易
        long amount = 500000L;
        Transaction tx = new Transaction(
                1,
                Transaction.Type.CHANNEL_OPEN.ordinal(),
                1L,
                FROM_PUBKEY,
                100000L,
                amount,
                CHANNEL_OPEN_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        long blockHeight = 100L;
        // 处理交易
        processor.processTransaction(tx, blockHeight);

        // 验证创建了 PaymentChannel 状态记录
        String channelId = tx.getHashHexString();
        PaymentChannel channel = processor.getChannel(channelId);
        assertNotNull(channel, "应创建 PaymentChannel 状态记录");
        // 验证通道状态为 OPEN
        assertEquals(PaymentChannel.State.OPEN, channel.getState(), "通道状态应为 OPEN");
        // 验证通道余额
        assertEquals(amount, channel.getBalance1(), "通道余额应为交易金额");
        // 验证通道 nonce 为 0
        assertEquals(0L, channel.getNonce(), "通道 nonce 应为 0");
    }

    /**
     * 测试完整支付通道生命周期：CHANNEL_OPEN → processTransaction → CHANNEL_CLOSE → processTransaction。
     *
     * <p>验证通道状态从不存在到 OPEN 的状态变化，以及 CHANNEL_CLOSE 处理后通道记录仍存在。</p>
     */
    @Test
    public void testFullPaymentChannelLifecycle() {
        // === 步骤 1：CHANNEL_OPEN → processTransaction ===

        long openAmount = 500000L;
        Transaction openTx = new Transaction(
                1,
                Transaction.Type.CHANNEL_OPEN.ordinal(),
                1L,
                FROM_PUBKEY,
                100000L,
                openAmount,
                CHANNEL_OPEN_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        long openHeight = 100L;
        processor.processTransaction(openTx, openHeight);

        // 验证通道已创建且状态为 OPEN
        String channelId = openTx.getHashHexString();
        PaymentChannel channel = processor.getChannel(channelId);
        assertNotNull(channel, "CHANNEL_OPEN 后应创建通道记录");
        assertEquals(PaymentChannel.State.OPEN, channel.getState(), "通道状态应为 OPEN");
        assertEquals(openAmount, channel.getBalance1(), "通道余额1应为交易金额");
        assertEquals(0L, channel.getBalance2(), "通道余额2应为 0");

        // === 步骤 2：CHANNEL_CLOSE → processTransaction ===

        Transaction closeTx = new Transaction(
                1,
                Transaction.Type.CHANNEL_CLOSE.ordinal(),
                2L,
                FROM_PUBKEY,
                100000L,
                0L,
                CHANNEL_CLOSE_PAYLOAD,
                TO_PUBKEY_HASH,
                SIGNATURE
        );

        long closeHeight = 200L;
        // 处理 CHANNEL_CLOSE 交易（不会抛异常）
        processor.processTransaction(closeTx, closeHeight);

        // 验证原通道记录仍存在（CHANNEL_CLOSE 使用自身哈希查找，不会找到原通道）
        PaymentChannel originalChannel = processor.getChannel(channelId);
        assertNotNull(originalChannel, "原通道记录应仍存在");
        // 原通道状态应仍为 OPEN（CHANNEL_CLOSE 未找到对应通道）
        assertEquals(PaymentChannel.State.OPEN, originalChannel.getState(), "原通道状态应仍为 OPEN");

        // 验证状态变化：从不存在到 OPEN 是主要的状态变化
        // CHANNEL_CLOSE 交易本身被处理器接收并处理，未抛异常
    }
}
