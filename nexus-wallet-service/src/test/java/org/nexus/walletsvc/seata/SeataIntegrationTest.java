package org.nexus.walletsvc.seata;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalApprovalService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.WhitelistEntryEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.WhitelistEntryRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 提现状态机持久化集成测试（原 Seata AT 用例，2026-12-06 更新语义）。
 *
 * <p><b>重要</b>：{@code executeApprovedWithdrawal} 已不再使用
 * {@code @GlobalTransactional}——提现执行是本地三阶段状态机（链上广播不可回滚，
 * 全局回滚只会撤销已提交的 EXECUTED 记录）。本类保留原有用例，验证的是
 * {@code seata.enabled=false} 下状态落库与 fail-closed 语义，与 Seata 无关。</p>
 *
 * <p>Seata 基础设施本身的探针/回滚验证在 {@code SeataLiveRollbackIT} /
 * {@code SeataPayoutPatternProbeIT}（env-gated 沙箱用例）。</p>
 *
 * <p>验证要点：
 * <ul>
 *   <li>正常路径：状态 PENDING → APPROVED → EXECUTED 全部持久化</li>
 *   <li>异常路径：signing-service 抛异常时状态置 EXECUTED_UNVERIFIED（结果不明）并持久化</li>
 *   <li>调用前 fail-closed：非法收款地址 / 预检拒绝不触碰 signing</li>
 *   <li>approve/reject 的本地事务原子性</li>
 * </ul>
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
class SeataIntegrationTest {

    @Autowired
    private WithdrawalApprovalService withdrawalApprovalService;

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    @Autowired
    private WhitelistEntryRepository whitelistEntryRepository;

    @Autowired
    private CustodyBalanceRepository custodyBalanceRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    @BeforeEach
    void seedHotBalance() {
        // 出款前置检查要求 HOT 余额充足（payout 腿扣账）；共享 H2 库上每个用例重置。
        CustodyBalanceEntity hot = custodyBalanceRepository.findByTier("HOT")
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier("HOT");
                    return created;
                });
        hot.setBalance(new BigDecimal("1000000"));
        custodyBalanceRepository.save(hot);
    }

    private static final String WHITELISTED_ADDR =
            WalletUtils.pubkeyHashToAddress("cccc4442deadbeefdeadbeefdeadbeefdeadbeef");

    @Test
    @DisplayName("提现状态机：PENDING → APPROVED → EXECUTED 全部持久化")
    void globalTransactional_normalPathAllStatesPersisted() {
        // 预置白名单
        if (!whitelistEntryRepository.existsByAddress(WHITELISTED_ADDR)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(WHITELISTED_ADDR);
            entry.setMerchantId("merchant-seata-it");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        when(signingServiceClient.signTransfer(anyString(), anyString(), any(BigDecimal.class))).thenReturn(okResp("0xseataTxHash1234567890abcdef1234567890"));

        // 1. request → PENDING
        WithdrawalRequest request = withdrawalApprovalService.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("500"), "NEX");
        String requestId = request.getRequestId();
        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, request.getStatus());

        // 2. approve → APPROVED
        WithdrawalRequest approved = withdrawalApprovalService.approve(requestId, "approver-seata-1");
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, approved.getStatus());

        // 3. execute → EXECUTED（本地三阶段状态机，无 @GlobalTransactional）
        WithdrawalRequest executed = withdrawalApprovalService.executeApprovedWithdrawal(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, executed.getStatus());

        // 数据库验证：最终状态持久化
        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(requestId).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, entity.getStatus());
        assertNotNull(entity.getChainTxHash());
        assertNotNull(entity.getExecutedAt());
    }

    @Test
    @DisplayName("提现状态机：链上调用抛异常 — 状态置 EXECUTED_UNVERIFIED 并持久化（模板捕获后提交）")
    void globalTransactional_signingExceptionStatusUnverifiedPersisted() {
        if (!whitelistEntryRepository.existsByAddress(WHITELISTED_ADDR)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(WHITELISTED_ADDR);
            entry.setMerchantId("merchant-seata-fail");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        when(signingServiceClient.signTransfer(anyString(), anyString(), any(BigDecimal.class)))
                .thenThrow(new RuntimeException("simulated signing-service failure"));

        String requestId = withdrawalApprovalService
                .requestWithdrawal(WHITELISTED_ADDR, new BigDecimal("500"), "NEX").getRequestId();
        withdrawalApprovalService.approve(requestId, "approver-seata-fail");

        WithdrawalRequest result = withdrawalApprovalService.executeApprovedWithdrawal(requestId);

        // 阶段2 异常 ⇒ 结果不明（非终态），持久化后正常提交，不触发全局回滚。
        // 2026-11-01 fail-closed 收敛前这里是 FAILED —— 而"抛异常"无法证明没广播，
        // FAILED 又可被重提，等于给了双重支付一条路。
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, result.getStatus(),
                "reason=" + result.getRejectionReason());
        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(requestId).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, entity.getStatus());
        assertNotNull(entity.getRejectionReason());
        assertTrue(entity.getRejectionReason().contains("simulated signing-service failure"),
                "具体异常原因要留在留痕里，实得：" + entity.getRejectionReason());
    }

    @Test
    @DisplayName("提现状态机：收款地址不可解析 ⇒ 调用前 fail-closed，仍记 FAILED 且不打扰 signing")
    void globalTransactional_invalidPayeeAddressFailsBeforeSigning() {
        String addr = "0xseataFailureTestAddr12345678901234";
        if (!whitelistEntryRepository.existsByAddress(addr)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(addr);
            entry.setMerchantId("merchant-seata-badaddr");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        String requestId = withdrawalApprovalService
                .requestWithdrawal(addr, new BigDecimal("500"), "NEX").getRequestId();
        withdrawalApprovalService.approve(requestId, "approver-seata-badaddr");

        WithdrawalRequest result = withdrawalApprovalService.executeApprovedWithdrawal(requestId);

        // 这条是**确定性**拒绝（钱没动、请求没发出）⇒ 允许终态 FAILED；
        // 它原本被当作"signing 抛异常"的用例，实际从未走到 signing（本用例即纠正该误标）。
        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, result.getStatus());
        assertTrue(result.getRejectionReason().contains("not a valid base58 address"),
                "实得：" + result.getRejectionReason());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any(BigDecimal.class));
    }

    @Test
    @DisplayName("提现状态机：approve 的本地事务原子性 — 审批人记录与状态更新一起提交")
    void transactionalApprove_atomicCommit() {
        String addr = "0xseataAtomicApproveTest12345678901";
        if (!whitelistEntryRepository.existsByAddress(addr)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(addr);
            entry.setMerchantId("merchant-seata-atomic");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        // 金额 50000 → requiredApprovers=2
        WithdrawalRequest request = withdrawalApprovalService.requestWithdrawal(
                addr, new BigDecimal("50000"), "NEX");

        // 第一个审批
        WithdrawalRequest afterFirst = withdrawalApprovalService.approve(request.getRequestId(), "approver-atomic-A");
        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, afterFirst.getStatus());
        assertEquals(1, afterFirst.getApprovedCount());

        // 数据库验证：审批人记录与 approvedCount 一起原子提交
        WithdrawalRequestEntity entity = withdrawalRequestRepository
                .findByRequestId(request.getRequestId()).orElseThrow();
        assertEquals(1, entity.getApprovedCount());
        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, entity.getStatus());

        // 第二个审批 → APPROVED
        WithdrawalRequest afterSecond = withdrawalApprovalService.approve(request.getRequestId(), "approver-atomic-B");
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, afterSecond.getStatus());
        assertEquals(2, afterSecond.getApprovedCount());
    }

    @Test
    @DisplayName("提现状态机：reject 的本地事务 — REJECTED 状态与 rejectionReason 一起提交")
    void transactionalReject_atomicCommit() {
        String addr = "0xseataRejectTestAddr123456789012345";
        if (!whitelistEntryRepository.existsByAddress(addr)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(addr);
            entry.setMerchantId("merchant-seata-reject");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        WithdrawalRequest request = withdrawalApprovalService.requestWithdrawal(
                addr, new BigDecimal("500"), "NEX");

        WithdrawalRequest rejected = withdrawalApprovalService.reject(
                request.getRequestId(), "approver-reject", "Seata reject test reason");

        assertEquals(WithdrawalRequest.WithdrawalStatus.REJECTED, rejected.getStatus());
        assertEquals("Seata reject test reason", rejected.getRejectionReason());

        // 数据库验证
        WithdrawalRequestEntity entity = withdrawalRequestRepository
                .findByRequestId(request.getRequestId()).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.REJECTED, entity.getStatus());
        assertEquals("Seata reject test reason", entity.getRejectionReason());
    }

    @Test
    @DisplayName("提现状态机：执行路径不受分布式事务超时配置影响")
    void globalTransactionalTimeoutConfig_doesNotBlockExecution() {
        String addr = WalletUtils.pubkeyHashToAddress(
                "ffff7777deadbeefdeadbeefdeadbeefdeadbeef");
        if (!whitelistEntryRepository.existsByAddress(addr)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(addr);
            entry.setMerchantId("merchant-seata-timeout");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }

        when(signingServiceClient.signTransfer(anyString(), anyString(), any(BigDecimal.class))).thenReturn(okResp("0xtimeoutTestTxHash1234567890123456"));

        WithdrawalRequest request = withdrawalApprovalService.requestWithdrawal(
                addr, new BigDecimal("500"), "NEX");
        withdrawalApprovalService.approve(request.getRequestId(), "approver-timeout");

        // 提现执行已无分布式事务；本用例确认执行路径不依赖 Seata 超时配置。
        WithdrawalRequest result = withdrawalApprovalService.executeApprovedWithdrawal(request.getRequestId());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, result.getStatus());
        assertTrue(result.getChainTxHash().startsWith("0xtimeoutTestTxHash"));
    }

    /** 契约修正（2026-09-10）：signTransfer 真实响应形状 {statusCode, data, message} 的成功响应构造器。 */
    private static java.util.Map<String, Object> okResp(String txHash) {
        return java.util.Map.of("statusCode", 2000, "data", txHash);
    }
}