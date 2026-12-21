package org.nexus.bridge.verification;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.bridge.BridgeException;
import org.nexus.bridge.BurnRequest;
import org.nexus.bridge.LockRequest;
import org.nexus.bridge.config.BridgeChainProperties;
import org.web3j.crypto.Hash;

import java.math.BigInteger;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SourceChainVerifier 单元测试：伪造 / 错额 / 错人 / 确认不足 / 合约不符必须拒绝。
 */
class SourceChainVerifierTest {

    private static final String RPC = "http://localhost:8545";
    private static final String BRIDGE_CONTRACT = "0x1111111111111111111111111111111111111111";
    private static final String TARGET_CONTRACT = "0x2222222222222222222222222222222222222222";
    private static final String TOKEN = "0x3333333333333333333333333333333333333333";
    private static final String USER = "0x4444444444444444444444444444444444444444";
    private static final String RECIPIENT = "0x5555555555555555555555555555555555555555";
    private static final String TX_HASH = "0xabc123";
    private static final long AMOUNT = 1_000_000L;
    private static final long ETH_CHAIN_ID = 1L;

    private BridgeSourceVerificationProperties properties;
    private BridgeChainProperties chainProperties;
    private SourceChainReceiptReader reader;
    private SourceChainVerifier verifier;

    @BeforeEach
    void setUp() {
        properties = new BridgeSourceVerificationProperties();
        properties.setMinConfirmations(12);

        chainProperties = new BridgeChainProperties();
        BridgeChainProperties.Chain eth = new BridgeChainProperties.Chain();
        eth.setRpcEndpoint(RPC);
        eth.setContractAddress(BRIDGE_CONTRACT);
        eth.setTargetContractAddress(TARGET_CONTRACT);
        eth.setNexusTokenAddress(TOKEN);
        eth.setEvmChainId(ETH_CHAIN_ID);
        chainProperties.setEthereum(eth);

        reader = mock(SourceChainReceiptReader.class);
        verifier = new SourceChainVerifier(properties, chainProperties, reader);
    }

    @Test
    @DisplayName("合法 Locked 事件通过校验")
    void validLockIsAccepted() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertDoesNotThrow(() -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("金额与事件不一致 -> 拒绝")
    void amountMismatchRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT + 1, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("收款地址与事件不一致 -> 拒绝")
    void recipientMismatchRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER,
                        "0x9999999999999999999999999999999999999999")));
    }

    @Test
    @DisplayName("锁定者与事件不一致 -> 拒绝（伪造 userAddress）")
    void lockerMismatchRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT,
                        "0x8888888888888888888888888888888888888888", RECIPIENT)));
    }

    @Test
    @DisplayName("确认数不足 -> 拒绝")
    void insufficientConfirmationsRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50, 3L,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("交易执行失败 -> 拒绝")
    void failedTransactionRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(false, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("交易目标不是桥合约 -> 拒绝")
    void wrongContractRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, "0x7777777777777777777777777777777777777777", 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("回执缺少 Locked 事件 -> 拒绝")
    void missingEventRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                new SourceTxReceipt(true, BRIDGE_CONTRACT, 50, 20, List.of()));

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("合法 Burned 事件通过校验（优先使用目标合约地址）")
    void validBurnIsAccepted() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, TARGET_CONTRACT, 80,
                        event(TARGET_CONTRACT, burnedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT))))));

        assertDoesNotThrow(() -> verifier.verifyBurn(burnRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("销毁金额与事件不一致 -> 拒绝")
    void burnAmountMismatchRejected() {
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, TARGET_CONTRACT, 80,
                        event(TARGET_CONTRACT, burnedTopics(USER),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT))))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyBurn(burnRequest(AMOUNT * 2, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("验证开关关闭时不做任何回执查询")
    void disabledSkipsVerification() {
        properties.setEnabled(false);

        assertDoesNotThrow(() -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
        verify(reader, never()).fetchReceipt(anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("源链未配置桥合约 -> fail-closed 拒绝")
    void missingContractRejected() {
        chainProperties.getEthereum().setContractAddress("");

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
        verify(reader, never()).fetchReceipt(anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("Locked 事件代币地址与配置不符（假币）-> 拒绝")
    void lockTokenMismatchRejected() {
        String fakeToken = "0x9999999999999999999999999999999999999999";
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, BRIDGE_CONTRACT, 50,
                        event(BRIDGE_CONTRACT, lockedTopics(USER, fakeToken),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT),
                                        amountWord(ETH_CHAIN_ID), hashWord())))));

        BridgeException ex = assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
        assertTrue(ex.getMessage().contains("token"),
                "拒绝信息应指向 token 字段: " + ex.getMessage());
    }

    @Test
    @DisplayName("Burned 事件代币地址与配置不符（假币）-> 拒绝")
    void burnTokenMismatchRejected() {
        String fakeToken = "0x9999999999999999999999999999999999999999";
        when(reader.fetchReceipt(RPC, TX_HASH, 12)).thenReturn(
                receipt(true, TARGET_CONTRACT, 80,
                        event(TARGET_CONTRACT, burnedTopics(USER, fakeToken),
                                data(words(addressWord(RECIPIENT), amountWord(AMOUNT))))));

        assertThrows(BridgeException.class,
                () -> verifier.verifyBurn(burnRequest(AMOUNT, USER, RECIPIENT)));
    }

    @Test
    @DisplayName("链未配置 nexus-token-address -> fail-closed 拒绝（不查回执）")
    void missingTokenConfigRejected() {
        chainProperties.getEthereum().setNexusTokenAddress("");

        assertThrows(BridgeException.class,
                () -> verifier.verifyLock(lockRequest(AMOUNT, USER, RECIPIENT)));
        verify(reader, never()).fetchReceipt(anyString(), anyString(), anyLong());
    }

    // ==================== 构造辅助 ====================

    private static LockRequest lockRequest(long amount, String user, String recipient) {
        return new LockRequest("ethereum", "ethereum", amount, user, recipient, TX_HASH);
    }

    private static BurnRequest burnRequest(long amount, String user, String recipient) {
        return new BurnRequest("ethereum", "ethereum", amount, user, recipient, TX_HASH);
    }

    private static SourceTxReceipt receipt(boolean success, String to, long blockNumber,
                                           SourceTxReceipt.SourceEvent... events) {
        return new SourceTxReceipt(success, to, blockNumber, 20, List.of(events));
    }

    private static SourceTxReceipt receipt(boolean success, String to, long blockNumber,
                                           long confirmations, SourceTxReceipt.SourceEvent... events) {
        return new SourceTxReceipt(success, to, blockNumber, confirmations, List.of(events));
    }

    private static SourceTxReceipt.SourceEvent event(String address, List<String> topics, String data) {
        return new SourceTxReceipt.SourceEvent(address, topics, data);
    }

    private static List<String> lockedTopics(String locker) {
        return lockedTopics(locker, TOKEN);
    }

    private static List<String> lockedTopics(String locker, String token) {
        return List.of(Hash.sha3String(BridgeSourceVerificationProperties.LOCKED_EVENT_SIGNATURE),
                addressTopic(token), addressTopic(locker));
    }

    private static List<String> burnedTopics(String burner) {
        return burnedTopics(burner, TOKEN);
    }

    private static List<String> burnedTopics(String burner, String token) {
        return List.of(Hash.sha3String(BridgeSourceVerificationProperties.BURNED_EVENT_SIGNATURE),
                addressTopic(token), addressTopic(burner), hashWord());
    }

    private static String data(String... words) {
        return "0x" + String.join("", words);
    }

    private static String words(String... words) {
        return String.join("", words);
    }

    private static String addressWord(String address) {
        return "0".repeat(24) + address.substring(2).toLowerCase();
    }

    private static String addressTopic(String address) {
        return "0x" + addressWord(address);
    }

    private static String amountWord(long value) {
        return String.format("%64s", BigInteger.valueOf(value).toString(16)).replace(' ', '0');
    }

    private static String hashWord() {
        return "ab".repeat(32);
    }
}
