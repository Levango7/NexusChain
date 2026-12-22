package org.nexus.signing.mpc;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.signing.controller.NodeController;
import org.nexus.signing.mpc.coldwallet.ColdWalletTransfer;
import org.nexus.signing.mpc.coldwallet.ColdWalletTransferStore;
import org.nexus.signing.mpc.coldwallet.InMemoryColdWalletTransferStore;
import org.nexus.signing.mpc.coldwallet.TransferStatus;
import org.nexus.signing.mpc.idempotency.InMemoryTransferRequestDedupStore;
import org.nexus.signing.mpc.persistence.InMemoryMpcWalletRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ColdWalletMultiSigService} 单元测试。
 */
@ExtendWith(MockitoExtension.class)
public class ColdWalletMultiSigServiceTest {

    @Mock
    private MpcSigner signer;
    @Mock
    private MpcSignatureAggregator aggregator;
    @Mock
    private NodeController nodeController;

    private MpcApprovalPolicy approvalPolicy;
    private ColdWalletMultiSigService service;

    @BeforeEach
    public void setUp() {
        approvalPolicy = new MpcApprovalPolicy();
        approvalPolicy.addToWhitelist("whitelisted-addr");
        service = new ColdWalletMultiSigService(
                signer, aggregator, approvalPolicy, nodeController);
        // 单元测试显式开启 skeleton（生产默认 fail-closed，由专门用例覆盖）
        ReflectionTestUtils.setField(service, "allowSkeleton", true);
    }

    private MpcWallet newWallet(String walletId, int threshold) {
        MpcWallet wallet = new MpcWallet();
        wallet.setWalletId(walletId);
        wallet.setThreshold(threshold);
        wallet.setPublicKey("joint-pk-" + walletId);
        wallet.setParticipants(List.of("p1", "p2", "p3", "p4", "p5"));
        return wallet;
    }

    private List<MpcParticipant> threeOnlineParticipants() {
        return List.of(
                new MpcParticipant("p1", "h1", "pk1"),
                new MpcParticipant("p2", "h2", "pk2"),
                new MpcParticipant("p3", "h3", "pk3"));
    }

    // ==================== initMultiSigTransfer ====================

    @Test
    public void testInitMultiSigTransferSuccess() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-1",
                threeOnlineParticipants());
        assertNotNull(sessionId);
        assertEquals(TransferStatus.PENDING,
                service.getSessionStatus(sessionId));
    }

    // ==================== F4：requestId 幂等去重 ====================

    @Test
    public void testInitMultiSigTransferSameRequestIdSamePayloadReplaysSameSession() {
        service.registerWallet(newWallet("w1", 3));
        String first = service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-dup",
                threeOnlineParticipants());
        String second = service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-dup",
                threeOnlineParticipants());
        assertEquals(first, second, "同 requestId 同载荷应幂等回放原 sessionId");
    }

    @Test
    public void testInitMultiSigTransferSameRequestIdDifferentPayloadThrows() {
        service.registerWallet(newWallet("w1", 3));
        service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-dup",
                threeOnlineParticipants());
        assertThrows(MpcProtocolException.class, () -> service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("60000"), "NEX", "req-dup",
                threeOnlineParticipants()), "同 requestId 异载荷应拒绝");
    }

    @Test
    public void testInitMultiSigTransferFailedValidationDoesNotConsumeRequestId() {
        service.registerWallet(newWallet("w1", 3));
        // 第一次：仅 2 人在线，quorum 失败（校验失败不应消耗 requestId）
        List<MpcParticipant> twoOnline = List.of(
                new MpcParticipant("p1", "h1", "pk1"),
                new MpcParticipant("p2", "h2", "pk2"));
        assertThrows(MpcProtocolException.class, () -> service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-retry",
                twoOnline));
        // 第二次：3 人在线，同 requestId 应成功受理（未被第一次失败消耗）
        String sessionId = service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-retry",
                threeOnlineParticipants());
        assertNotNull(sessionId);
        assertEquals(TransferStatus.PENDING,
                service.getSessionStatus(sessionId));
    }

    @Test
    public void testConstructorNullDedupStoreThrows() {
        assertThrows(NullPointerException.class, () -> new ColdWalletMultiSigService(
                signer, aggregator, approvalPolicy, nodeController, null));
    }

    @Test
    public void testInitMultiSigTransferNullRequestIdThrows() { assertThrows(NullPointerException.class, () -> {
        service.registerWallet(newWallet("w1", 3));
        service.initMultiSigTransfer(
                "w1", "from-addr", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", null,
                threeOnlineParticipants());
        });
    }

    @Test
    public void testInitMultiSigTransferUnknownWalletThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.initMultiSigTransfer(
                "unknown", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());
        });
    }

    @Test
    public void testInitMultiSigTransferQuorumNotReachedThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.registerWallet(newWallet("w1", 3));
        // 仅 2 在线，不够 3
        List<MpcParticipant> twoOnline = List.of(
                new MpcParticipant("p1", "h1", "pk1"),
                new MpcParticipant("p2", "h2", "pk2"));
        service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req", twoOnline);
        });
    }

    @Test
    public void testInitMultiSigTransferAddressNotWhitelistedThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.registerWallet(newWallet("w1", 3));
        service.initMultiSigTransfer(
                "w1", "from", "non-whitelisted",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());
        });
    }

    @Test
    public void testInitMultiSigTransferNullWalletIdThrows() { assertThrows(NullPointerException.class, () -> {
        service.initMultiSigTransfer(
                null, "from", "to", BigDecimal.ONE, "NEX", "req",
                threeOnlineParticipants());
        });
    }

    @Test
    public void testInitMultiSigTransferNullAmountThrows() { assertThrows(NullPointerException.class, () -> {
        service.initMultiSigTransfer(
                "w1", "from", "to", null, "NEX", "req",
                threeOnlineParticipants());
        });
    }

    @Test
    public void testInitMultiSigTransferNullParticipantsThrows() { assertThrows(NullPointerException.class, () -> {
        service.initMultiSigTransfer(
                "w1", "from", "to", BigDecimal.ONE, "NEX", "req", null);
        });
    }

    @Test
    public void testInitMultiSigTransferWarmWalletSkipsQuorum() {
        // 暖钱包金额（< 50000）→ canSign 返回 true，不检查 quorum
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("100"), "NEX", "req",
                List.of()); // 空参与者列表
        assertNotNull(sessionId);
    }

    // ==================== participantSign ====================

    @Test
    public void testParticipantSignUnknownSessionThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.participantSign("unknown-session");
        });
    }

    @Test
    public void testParticipantSignHappyPath() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());
        service.participantSign(sessionId);
        // signer 是 mock，runSigningRounds 是 no-op，session 仍处于 PENDING/CREATED
        // 不抛异常即视为成功
        assertNotNull(service.getSessionStatus(sessionId));
    }

    // ==================== 生产 fail-closed（禁止 FROZEN 伪签名） ====================

    @Test
    public void testParticipantSignRejectsSkeletonByDefault() {
        ColdWalletMultiSigService production = new ColdWalletMultiSigService(
                signer, aggregator, approvalPolicy, nodeController);
        production.registerWallet(newWallet("w1", 3));
        String sessionId = production.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        MpcProtocolException ex = assertThrows(MpcProtocolException.class,
                () -> production.participantSign(sessionId));
        assertTrue(ex.getMessage().contains("禁止 FROZEN 伪签名"));
    }

    @Test
    public void testAggregateRejectsSkeletonByDefault() {
        ColdWalletMultiSigService production = new ColdWalletMultiSigService(
                signer, aggregator, approvalPolicy, nodeController);
        production.registerWallet(newWallet("w1", 3));
        String sessionId = production.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        MpcProtocolException ex = assertThrows(MpcProtocolException.class,
                () -> production.aggregateAndBroadcast(sessionId));
        assertTrue(ex.getMessage().contains("禁止 FROZEN 伪签名"));
    }

    // ==================== aggregateAndBroadcast ====================

    @Test
    public void testAggregateAndBroadcastUnknownSessionThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.aggregateAndBroadcast("unknown");
        });
    }

    @Test
    public void testAggregateAndBroadcastSuccess() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig-hex");
        JsonObject broadcastResp = new JsonObject();
        broadcastResp.addProperty("code", 2000);
        broadcastResp.addProperty("data", "0xtxhash");
        when(nodeController.sendTransaction(anyString())).thenReturn(broadcastResp);

        String txHash = service.aggregateAndBroadcast(sessionId);
        assertEquals(txHash, "0xtxhash");
        // 验证 chainTxHash 已记录
        assertEquals(service.getChainTxHash(sessionId), "0xtxhash");
        // F6：广播成功即落 COMPLETED（不再停留在 PENDING——否则重启/换副本后
        // 无法区分"已出账"与"未签名"，且终态闸门失效）
        assertEquals(TransferStatus.COMPLETED,
                service.getSessionStatus(sessionId));
    }

    @Test
    public void testAggregateAndBroadcastIdempotentReplayReturnsSameTxHash() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig-hex");
        JsonObject broadcastResp = new JsonObject();
        broadcastResp.addProperty("code", 2000);
        broadcastResp.addProperty("data", "0xtxhash");
        when(nodeController.sendTransaction(anyString())).thenReturn(broadcastResp);

        assertEquals(service.aggregateAndBroadcast(sessionId), "0xtxhash");
        // 复审#2：重放 broadcast 不再触发第二次聚合/广播，直接幂等返回原 txHash
        assertEquals(service.aggregateAndBroadcast(sessionId), "0xtxhash");
        verify(nodeController, times(1)).sendTransaction(anyString());
        verify(aggregator, times(1)).aggregate(any(), anyString());
    }

    @Test
    public void testAggregateAndBroadcastTerminalStateRejected() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        JsonObject errResp = new JsonObject();
        errResp.addProperty("code", 5000);
        errResp.addProperty("message", "node error");
        when(nodeController.sendTransaction(anyString())).thenReturn(errResp);

        try {
            service.aggregateAndBroadcast(sessionId); // 第一次：广播失败 → FAILED 终态
        } catch (MpcProtocolException expected) {
            // 预期失败
        }
        // 复审#2：FAILED 终态拒绝重入（不复活、不重放，需开新会话）
        assertThrows(MpcProtocolException.class, () -> service.aggregateAndBroadcast(sessionId));
    }

    @Test
    public void testAggregateAndBroadcastBroadcastFailureThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        JsonObject errResp = new JsonObject();
        errResp.addProperty("code", 5000);
        errResp.addProperty("message", "node error");
        when(nodeController.sendTransaction(anyString())).thenReturn(errResp);

        service.aggregateAndBroadcast(sessionId);
        });
    }

    @Test
    public void testAggregateAndBroadcastNullResponseThrows() { assertThrows(MpcProtocolException.class, () -> {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        when(nodeController.sendTransaction(anyString())).thenReturn(null);

        service.aggregateAndBroadcast(sessionId);
        });
    }

    // ==================== getSessionStatus / getChainTxHash / getFailureReason ====================

    @Test
    public void testGetSessionStatusUnknownReturnsNull() {
        assertNull(service.getSessionStatus("unknown"));
    }

    @Test
    public void testGetChainTxHashUnknownReturnsNull() {
        assertNull(service.getChainTxHash("unknown"));
    }

    @Test
    public void testGetFailureReasonUnknownReturnsNull() {
        assertNull(service.getFailureReason("unknown"));
    }

    @Test
    public void testGetChainTxHashAfterBroadcast() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req",
                threeOnlineParticipants());
        when(aggregator.aggregate(any(), anyString())).thenReturn("sig");
        JsonObject ok = new JsonObject();
        ok.addProperty("code", 2000);
        ok.addProperty("data", "0xabc");
        when(nodeController.sendTransaction(anyString())).thenReturn(ok);

        service.aggregateAndBroadcast(sessionId);
        assertEquals(service.getChainTxHash(sessionId), "0xabc");
    }

    // ==================== registerWallet / registerKeyShares ====================

    @Test
    public void testRegisterNullWalletThrows() { assertThrows(NullPointerException.class, () -> {
        service.registerWallet(null);
        });
    }

    @Test
    public void testRegisterKeySharesNullWalletIdThrows() { assertThrows(NullPointerException.class, () -> {
        service.registerKeyShares(null, List.of());
        });
    }

    @Test
    public void testRegisterKeySharesNullSharesThrows() { assertThrows(NullPointerException.class, () -> {
        service.registerKeyShares("w1", null);
        });
    }

    @Test
    public void testRegisterKeySharesSuccess() {
        service.registerKeyShares("w1", List.of(
                new MpcKeyShare("p1", "priv", "pub", null)));
        // 不抛异常即视为成功
    }

    // ==================== 构造函数空检查 ====================

    @Test
    public void testConstructNullSignerThrows() { assertThrows(NullPointerException.class, () -> {
        new ColdWalletMultiSigService(null, aggregator, approvalPolicy, nodeController);
        });
    }

    @Test
    public void testConstructNullAggregatorThrows() { assertThrows(NullPointerException.class, () -> {
        new ColdWalletMultiSigService(signer, null, approvalPolicy, nodeController);
        });
    }

    @Test
    public void testConstructNullPolicyThrows() { assertThrows(NullPointerException.class, () -> {
        new ColdWalletMultiSigService(signer, aggregator, null, nodeController);
        });
    }

    @Test
    public void testConstructNullNodeControllerThrows() { assertThrows(NullPointerException.class, () -> {
        new ColdWalletMultiSigService(signer, aggregator, approvalPolicy, null);
        });
    }

    // ==================== F6 P1：状态跨副本/重启（DB 快照重建） ====================

    private ColdWalletMultiSigService replica(ColdWalletTransferStore store,
                                              InMemoryTransferRequestDedupStore dedup,
                                              InMemoryMpcWalletRepository wallets) {
        ColdWalletMultiSigService instance = new ColdWalletMultiSigService(
                signer, aggregator, approvalPolicy, nodeController, dedup, wallets, store);
        ReflectionTestUtils.setField(instance, "allowSkeleton", true);
        return instance;
    }

    @Test
    public void testStateSurvivesAcrossServiceInstances() {
        InMemoryColdWalletTransferStore store = new InMemoryColdWalletTransferStore();
        InMemoryTransferRequestDedupStore dedup = new InMemoryTransferRequestDedupStore();
        InMemoryMpcWalletRepository wallets = new InMemoryMpcWalletRepository();
        ColdWalletMultiSigService replicaA = replica(store, dedup, wallets);
        ColdWalletMultiSigService replicaB = replica(store, dedup, wallets);

        replicaA.registerWallet(newWallet("w1", 3));
        String sessionId = replicaA.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-cross",
                threeOnlineParticipants());

        // 副本 B 没有 A 的内存会话：必须靠 DB 快照重建后继续
        replicaB.participantSign(sessionId);
        assertEquals(TransferStatus.PENDING, replicaB.getSessionStatus(sessionId));

        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        JsonObject ok = new JsonObject();
        ok.addProperty("code", 2000);
        ok.addProperty("data", "0xcross");
        when(nodeController.sendTransaction(anyString())).thenReturn(ok);

        assertEquals("0xcross", replicaA.aggregateAndBroadcast(sessionId));
        assertEquals(TransferStatus.COMPLETED, replicaB.getSessionStatus(sessionId));
    }

    @Test
    public void testExpiredSessionReportsExpiredAndWritesReason() {
        InMemoryColdWalletTransferStore store = new InMemoryColdWalletTransferStore();
        Instant past = Instant.now().minusSeconds(600);
        store.create(new ColdWalletTransfer(
                "s-exp", "req-exp", "hash", "w1", "0xA", "0xB",
                BigDecimal.ONE, "NEX", TransferStatus.PENDING, null, null,
                "TX", 2, 1, List.of(), null, past, past.plusSeconds(1), past), "system");
        ColdWalletMultiSigService instance = replica(store,
                new InMemoryTransferRequestDedupStore(), new InMemoryMpcWalletRepository());

        assertEquals(TransferStatus.EXPIRED, instance.getSessionStatus("s-exp"));
        assertEquals("timed out after 5m without signature", instance.getFailureReason("s-exp"));
    }

    // ==================== F6 P2：取消语义 ====================

    @Test
    public void testCancelPendingMarksCancelledAndKeepsRequestIdBound() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-cancel",
                threeOnlineParticipants());

        service.cancel(sessionId, "operator mistake", "ops-user");

        assertEquals(TransferStatus.CANCELLED, service.getSessionStatus(sessionId));
        assertEquals("operator mistake", service.getFailureReason(sessionId));
        // requestId 不因取消而释放：同载荷重放仍回放已取消的会话（调用方须换新幂等键）
        String replay = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-cancel",
                threeOnlineParticipants());
        assertEquals(sessionId, replay);
    }

    @Test
    public void testCancelCompletedRejected() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-done",
                threeOnlineParticipants());
        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        JsonObject ok = new JsonObject();
        ok.addProperty("code", 2000);
        ok.addProperty("data", "0xdone");
        when(nodeController.sendTransaction(anyString())).thenReturn(ok);
        service.aggregateAndBroadcast(sessionId);
        assertEquals(TransferStatus.COMPLETED, service.getSessionStatus(sessionId));

        assertThrows(MpcProtocolException.class,
                () -> service.cancel(sessionId, "too late", "ops-user"));
    }

    @Test
    public void testCancelFailedSessionIsNoOp() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-fail",
                threeOnlineParticipants());
        when(aggregator.aggregate(any(), anyString())).thenReturn("final-sig");
        JsonObject err = new JsonObject();
        err.addProperty("code", 5000);
        err.addProperty("message", "node error");
        when(nodeController.sendTransaction(anyString())).thenReturn(err);
        assertThrows(MpcProtocolException.class,
                () -> service.aggregateAndBroadcast(sessionId));
        assertEquals(TransferStatus.FAILED, service.getSessionStatus(sessionId));

        // 已是终态：取消是幂等空操作，不改写原因
        service.cancel(sessionId, "cleanup", "ops-user");
        assertEquals(TransferStatus.FAILED, service.getSessionStatus(sessionId));
        assertTrue(service.getFailureReason(sessionId).contains("broadcast failed"));
    }

    @Test
    public void testCancelRequiresReason() {
        service.registerWallet(newWallet("w1", 3));
        String sessionId = service.initMultiSigTransfer(
                "w1", "from", "whitelisted-addr",
                new BigDecimal("50000"), "NEX", "req-noreason",
                threeOnlineParticipants());
        assertThrows(IllegalArgumentException.class,
                () -> service.cancel(sessionId, "   ", "ops-user"));
        assertThrows(IllegalArgumentException.class,
                () -> service.cancel(sessionId, null, "ops-user"));
    }

    @Test
    public void testCancelUnknownSessionThrows() {
        assertThrows(MpcProtocolException.class,
                () -> service.cancel("unknown-session", "reason", "ops-user"));
    }
}