package org.nexus.gateway.execution;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.gateway.approval.ApprovalExecutionLink;
import org.nexus.gateway.approval.SigningApprovalExecutionService;
import org.nexus.gateway.approval.SigningOutcome;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.settlement.execution.TransactionRequest;
import org.nexus.settlement.execution.TransactionResult;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link DefaultOnChainExecutionChannel} 单元测试：覆盖 sandbox/生产模式、
 * 幂等、参数校验、queryStatus 各分支。
 */
@ExtendWith(MockitoExtension.class)
class DefaultOnChainExecutionChannelTest {

    @Mock private ChainRpcClient chainRpcClient;
    @Mock private SigningApprovalExecutionService approvalExecutionService;
    @Mock private WalletMgmtFeignClient walletMgmtClient;

    private GatewayConfig cfg;

    @BeforeEach
    void setUp() {
        cfg = new GatewayConfig();
        cfg.getChain().setConfirmations(12);
        // 2026-12-18：模拟执行改为显式开关（base 默认 false）。本类多数用例的语义是
        // "sandbox 可见"与"生产分支"，故统一打开；关闭时的拒绝行为见下方两个新用例。
        cfg.getChain().setAllowSimulatedExecution(true);
    }

    private DefaultOnChainExecutionChannel newChannel() {
        return new DefaultOnChainExecutionChannel(chainRpcClient,
                approvalExecutionService, walletMgmtClient, cfg);
    }

    private TransactionRequest validRequest(String requestId) {
        return new TransactionRequest(
                TransactionRequest.Type.SETTLEMENT,
                "from-addr",
                "to-addr",
                new BigDecimal("100"),
                "NEX",
                "memo",
                requestId);
    }

    // === 参数校验 ===

    @Test
    @DisplayName("execute: null request 抛异常")
    void execute_nullRequest() {
        assertThrows(IllegalArgumentException.class, () -> newChannel().execute(null));
    }

    @Test
    @DisplayName("execute: type 为 null 抛异常")
    void execute_nullType() {
        TransactionRequest req = validRequest("r-1");
        setField(req, "type", null);
        assertThrows(IllegalArgumentException.class, () -> newChannel().execute(req));
    }

    @Test
    @DisplayName("execute: fromAddress 为空抛异常")
    void execute_emptyFrom() {
        TransactionRequest req = validRequest("r-2");
        setField(req, "fromAddress", "");
        assertThrows(IllegalArgumentException.class, () -> newChannel().execute(req));
    }

    @Test
    @DisplayName("execute: toAddress 为空抛异常")
    void execute_emptyTo() {
        TransactionRequest req = validRequest("r-3");
        setField(req, "toAddress", "");
        assertThrows(IllegalArgumentException.class, () -> newChannel().execute(req));
    }

    @Test
    @DisplayName("execute: amount 非正抛异常")
    void execute_nonPositiveAmount() {
        TransactionRequest req = validRequest("r-4");
        setField(req, "amount", BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class, () -> newChannel().execute(req));
    }

    // === sandbox 模式 ===

    @Test
    @DisplayName("execute: platformPubkey 未配置 -> sandbox 模式，返回 SIMULATED-")
    void execute_sandbox_pubkeyMissing() {
        cfg.getExchangeWallet().setPlatformPubkey("");
        cfg.getChain().setSandboxEnabled(true);
        TransactionResult result = newChannel().execute(validRequest("r-5"));
        assertTrue(result.isSuccess());
        assertTrue(result.isSimulated());
        assertTrue(result.getTxHash().startsWith("SIMULATED-"));
    }

    @Test
    @DisplayName("execute: skipConfirmation=true -> sandbox 模式")
    void execute_sandbox_skipConfirm() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        cfg.getChain().setSkipConfirmation(true);
        TransactionResult result = newChannel().execute(validRequest("r-6"));
        assertTrue(result.isSuccess());
        assertTrue(result.isSimulated());
    }

    @Test
    @DisplayName("execute: allow-simulated-execution=false + 公钥缺失 -> 抛错（绝不返回假成功）")
    void execute_simulatedDisallowed_pubkeyMissing() {
        cfg.getChain().setAllowSimulatedExecution(false);
        cfg.getExchangeWallet().setPlatformPubkey("");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> newChannel().execute(validRequest("r-5b")));
        assertTrue(ex.getMessage().contains("NEX_GATEWAY_PLATFORM_PUBKEY"), ex.getMessage());
    }

    @Test
    @DisplayName("execute: allow-simulated-execution=false + skipConfirmation -> 抛错")
    void execute_simulatedDisallowed_skipConfirm() {
        cfg.getChain().setAllowSimulatedExecution(false);
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        cfg.getChain().setSkipConfirmation(true);
        assertThrows(IllegalStateException.class,
                () -> newChannel().execute(validRequest("r-6b")));
    }

    @Test
    @DisplayName("execute: 幂等 - 相同 requestId 二次调用返回缓存")
    void execute_idempotent() {
        cfg.getExchangeWallet().setPlatformPubkey("");
        cfg.getChain().setSandboxEnabled(true);
        DefaultOnChainExecutionChannel channel = newChannel();
        TransactionRequest req = validRequest("idem-1");

        TransactionResult r1 = channel.execute(req);
        TransactionResult r2 = channel.execute(req);
        assertEquals(r1.getTxHash(), r2.getTxHash());
    }

    @Test
    @DisplayName("execute: requestId 为 null 不缓存但正常执行")
    void execute_nullRequestId() {
        cfg.getExchangeWallet().setPlatformPubkey("");
        cfg.getChain().setSandboxEnabled(true);
        TransactionResult result = newChannel().execute(validRequest(null));
        assertTrue(result.isSuccess());
    }

    // === 生产模式 ===

    @Test
    @DisplayName("execute: 生产模式 + 签名成功 + 链确认 -> SUCCESS")
    void execute_production_confirmed() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED, null, "0xTxHash", null));
            when(chainRpcClient.isTransactionConfirmed("0xTxHash")).thenReturn(true);

            TransactionResult result = newChannel().execute(validRequest("r-7"));
            assertTrue(result.isSuccess());
            assertFalse(result.isSimulated());
            assertEquals("0xTxHash", result.getTxHash());
        }
    }

    @Test
    @DisplayName("execute: 生产模式 + 签名成功 + 链未确认 -> PENDING")
    void execute_production_pending() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED, null, "0xTxHash", null));
            when(chainRpcClient.isTransactionConfirmed("0xTxHash")).thenReturn(false);

            TransactionResult result = newChannel().execute(validRequest("r-8"));
            assertFalse(result.isSuccess());
            assertEquals("0xTxHash", result.getTxHash());
        }
    }

    @Test
    @DisplayName("execute: 生产模式 + addressToPubkeyHash 返回 null -> FAILED")
    void execute_production_addrNull() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn(null);

            TransactionResult result = newChannel().execute(validRequest("r-9"));
            assertFalse(result.isSuccess());
            // 地址解析失败在签名之前 ⇒ 确定未动账，允许 S3 冲正
            assertTrue(result.isConfirmedNotExecuted());
        }
    }

    @Test
    @DisplayName("execute: 生产模式 + signTransfer 抛异常 -> FAILED")
    void execute_production_signException() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            when(approvalExecutionService.signOrAwait(any(), any(), any(), any(), any(), any()))
                    .thenThrow(new RuntimeException("sign err"));

            TransactionResult result = newChannel().execute(validRequest("r-10"));
            assertFalse(result.isSuccess());
            // 异常可能发生在广播之后 ⇒ 结果未知，绝不得声明「确定未动账」（否则会误冲正、二次打款）
            assertFalse(result.isConfirmedNotExecuted());
        }
    }

    @Test
    @DisplayName("execute: 生产模式 + signTransfer 返回 null -> FAILED")
    void execute_production_signNull() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.FAILED, null, null,
                    "signing service unavailable"));

            TransactionResult result = newChannel().execute(validRequest("r-11"));
            assertFalse(result.isSuccess());
            assertTrue(result.isConfirmedNotExecuted());
        }
    }

    @Test
    @DisplayName("execute: 生产模式 + 链确认查询抛异常 -> PENDING")
    void execute_production_confirmException() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED, null, "0xTxHash", null));
            when(chainRpcClient.isTransactionConfirmed("0xTxHash")).thenThrow(new RuntimeException("rpc err"));

            TransactionResult result = newChannel().execute(validRequest("r-12"));
            assertFalse(result.isSuccess());
            assertEquals("0xTxHash", result.getTxHash());
        }
    }

    // === queryStatus ===

    @Test
    @DisplayName("queryStatus: null/空 txHash -> FAILED")
    void queryStatus_null() {
        DefaultOnChainExecutionChannel channel = newChannel();
        assertFalse(channel.queryStatus(null).isSuccess());
        assertFalse(channel.queryStatus("").isSuccess());
    }

    @Test
    @DisplayName("queryStatus: 本进程实际签发的 SIMULATED- 哈希 -> SUCCESS")
    void queryStatus_issuedSimulated() {
        cfg.getExchangeWallet().setPlatformPubkey("");
        cfg.getChain().setSandboxEnabled(true);
        DefaultOnChainExecutionChannel channel = newChannel();
        TransactionResult executed = channel.execute(validRequest(null));

        TransactionResult result = channel.queryStatus(executed.getTxHash());
        assertTrue(result.isSuccess());
        assertTrue(result.isSimulated());
    }

    @Test
    @DisplayName("queryStatus: 未签发的 SIMULATED- 伪造哈希不得确认成功")
    void queryStatus_unknownSimulatedIsNotSuccessful() {
        TransactionResult result = newChannel().queryStatus("SIMULATED-unissued");
        assertFalse(result.isSuccess());
        assertEquals(TransactionResult.Status.PENDING_CONFIRMATION, result.getStatus());
        assertTrue(result.isSimulated());
        verifyNoInteractions(chainRpcClient);
    }

    @Test
    @DisplayName("queryStatus: 链确认 -> SUCCESS")
    void queryStatus_confirmed() {
        when(chainRpcClient.isTransactionConfirmed("0xTx")).thenReturn(true);
        TransactionResult result = newChannel().queryStatus("0xTx");
        assertTrue(result.isSuccess());
    }

    @Test
    @DisplayName("queryStatus: 链未确认 -> PENDING")
    void queryStatus_pending() {
        when(chainRpcClient.isTransactionConfirmed("0xTx")).thenReturn(false);
        TransactionResult result = newChannel().queryStatus("0xTx");
        assertFalse(result.isSuccess());
    }

    @Test
    @DisplayName("queryStatus: 链查询抛异常 -> FAILED")
    void queryStatus_exception() {
        when(chainRpcClient.isTransactionConfirmed("0xTx")).thenThrow(new RuntimeException("rpc"));
        TransactionResult result = newChannel().queryStatus("0xTx");
        assertFalse(result.isSuccess());
    }

    private static void setField(Object target, String name, Object value) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void stubSigning(SigningOutcome outcome) {
        when(approvalExecutionService.signOrAwait(any(), any(), any(), any(), any(), any()))
                .thenReturn(outcome);
    }

    // === 大额审批执行腿（2001 → AWAITING_APPROVAL） ===

    @Test
    @DisplayName("execute: 2001 待审批 -> AWAITING_APPROVAL + approvalId，且不查链确认")
    void execute_production_awaitingApproval() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.AWAITING_APPROVAL,
                    "approval-1", null, null));

            TransactionResult result = newChannel().execute(validRequest("r-await"));
            assertEquals(TransactionResult.Status.AWAITING_APPROVAL, result.getStatus());
            assertEquals("approval-1", result.getApprovalId());
            assertNull(result.getTxHash());
            verify(chainRpcClient, never()).isTransactionConfirmed(any());
        }
    }

    @Test
    @DisplayName("execute: 重试同一 requestId 仍待审批 -> 仍返回 AWAITING_APPROVAL（非失败）")
    void execute_production_awaitingApproval_retry() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.AWAITING_APPROVAL,
                    "approval-2", null, null));

            DefaultOnChainExecutionChannel channel = newChannel();
            TransactionRequest req = validRequest("r-await-2");
            assertEquals(TransactionResult.Status.AWAITING_APPROVAL, channel.execute(req).getStatus());
            assertEquals(TransactionResult.Status.AWAITING_APPROVAL, channel.execute(req).getStatus());
        }
    }

    @Test
    @DisplayName("execute: 执行结果不可核对 -> EXECUTED_UNVERIFIED（不得当失败、不得重试）")
    void execute_production_executedUnverified() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.EXECUTED_UNVERIFIED,
                    "approval-3", null, "no txHash on caller side"));

            TransactionResult result = newChannel().execute(validRequest("r-unverified"));
            assertEquals(TransactionResult.Status.EXECUTED_UNVERIFIED, result.getStatus());
            assertEquals("approval-3", result.getApprovalId());
            assertNull(result.getTxHash());
        }
    }

    @Test
    @DisplayName("execute: 签名明确失败 -> FAILED 并透传原因")
    void execute_production_declaredFailure() {
        cfg.getExchangeWallet().setPlatformPubkey("platform-pk");
        try (MockedStatic<WalletUtils> mockedWalletUtils = mockStatic(WalletUtils.class)) {
            mockedWalletUtils.when(() -> WalletUtils.addressToPubkeyHash("to-addr")).thenReturn("to-hash");
            stubSigning(new SigningOutcome(ApprovalExecutionLink.Status.FAILED, null, null,
                    "approval rejected"));

            TransactionResult result = newChannel().execute(validRequest("r-failed"));
            assertEquals(TransactionResult.Status.FAILED, result.getStatus());
            assertEquals("approval rejected", result.getError());
            // FAILED 只来自契约确立的未动账码/拒绝/过期 ⇒ 声明确定未动账，允许 S3 冲正
            assertTrue(result.isConfirmedNotExecuted());
        }
    }

    // === canTransferTo 预检（S1：板 20261029-2057 裁决 / 20261029-2352 范围） ===

    @Test
    @DisplayName("canTransferTo: null/空白 -> false（不依赖 WalletUtils）")
    void canTransferTo_nullOrBlank() {
        DefaultOnChainExecutionChannel channel = newChannel();
        assertFalse(channel.canTransferTo(null));
        assertFalse(channel.canTransferTo(""));
        assertFalse(channel.canTransferTo("   "));
    }

    @Test
    @DisplayName("canTransferTo: 含 Base58 非法字符（如 MERCHANT: 前缀）-> 解析失败 -> false")
    void canTransferTo_illegalChars() {
        // 真实解析路径：'：' 不在 Base58 字母表，decode 抛异常 -> addressToPubkeyHash 返回 null
        DefaultOnChainExecutionChannel channel = newChannel();
        assertFalse(channel.canTransferTo("MERCHANT:M001"));
    }

    @Test
    @DisplayName("canTransferTo: 真实可解析地址（pubkeyHash 往返）-> true")
    void canTransferTo_validRoundTrip() {
        // 用同一套解析构造真实地址，再交给 canTransferTo 校验，覆盖生产解析路径而非 mock。
        DefaultOnChainExecutionChannel channel = newChannel();
        String addr = WalletUtils.pubkeyHashToAddress("a0b1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9");
        assertTrue(channel.canTransferTo(addr), "真实可解析地址必须判定为可用");
    }
}
