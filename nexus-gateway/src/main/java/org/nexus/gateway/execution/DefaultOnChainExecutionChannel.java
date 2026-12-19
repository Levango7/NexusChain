package org.nexus.gateway.execution;

import org.nexus.gateway.approval.SigningApprovalExecutionService;
import org.nexus.gateway.approval.SigningOutcome;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.settlement.execution.OnChainExecutionChannel;
import org.nexus.settlement.execution.TransactionRequest;
import org.nexus.settlement.execution.TransactionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * {@link OnChainExecutionChannel} 的默认实现，位于 nexus-gateway。
 * <p>
 * 注入 {@link ChainRpcClient}（广播与确认查询）、{@link SigningServiceFeignClient}
 * （签名 + 广播，Feign 调用 nexus-signing-service）与 {@link WalletMgmtFeignClient}
 * （地址转公钥哈希，Feign 调用 nexus-wallet-service），打通"构造交易 → 请求签名 →
 * 广播 → 等待确认 → 返回结果"的完整链上执行管道。
 * </p>
 *
 * <h3>执行流程</h3>
 * <ol>
 *   <li>校验 {@link TransactionRequest} 关键字段</li>
 *   <li>幂等检查：相同 requestId 已有结果则直接返回</li>
 *   <li>sandbox / mock 模式判定（sandbox-enabled=true 或 skipConfirmation=true）：
 *       生成模拟 txHash 并直接返回 SUCCESS（标记 simulated=true）；
 *       生产缺 platformPubkey 且未开 sandbox 时 fail-closed，绝不伪造成功</li>
 *   <li>生产模式：将 toAddress 转为 pubkeyHash → 调用
 *       {@link SigningApprovalExecutionService#signOrAwait} 完成签名 + 广播
 *       （大额返回 2001 时落审批链接并返回 AWAITING_APPROVAL）→ 轮询
 *       {@link ChainRpcClient#isTransactionConfirmed} 等待确认</li>
 *   <li>返回 {@link TransactionResult}，缓存结果以保证幂等</li>
 * </ol>
 *
 * <h3>sandbox 模式</h3>
 * <p>当 {@code nexus.exchange-wallet.platform-pubkey} 未配置（空）或
 * {@code nexus.chain.skip-confirmation=true}，<b>且</b>
 * {@code nexus.chain.allow-simulated-execution=true} 时进入 sandbox 模式，不调用真实
 * 签名服务与链上节点，返回 "SIMULATED-..." 形式的模拟交易哈希，便于本地与
 * 测试环境运行。结果以 {@link TransactionResult#isSimulated()} = true 标记。
 * “platformPubkey 为空”不再隐式进入 sandbox：生产漏配公钥必须失败。</p>
 *
 * <p>2026-12-18 起 {@code allow-simulated-execution} base 默认 false（dev/sandbox/test
 * 档显式 true）：prod 若缺平台公钥或开着 skip-confirmation，启动期即被
 * {@code OnChainExecutionModeGuard} 拒绝；运行期本类再兜底抛错，绝不返回假成功。</p>
 *
 * <h3>幂等性</h3>
 * <p>基于 {@link TransactionRequest#getRequestId()} 在进程内缓存<b>已拿到 txHash</b> 的执行结果；
 * 大额审批等待中的请求由 {@link SigningApprovalExecutionService} 的
 * {@code approval_execution_link} 表跨进程/重启跟踪（2001 → AWAITING_APPROVAL；
 * 审批通过后由同一 requestId 的重试或业务域 reconciler 完成签名）。</p>
 *
 * <p>Phase 1 任务 #55：原注入 {@code ExchangeWalletClient} 兼容委托层，按方案 §5.1
 * 拆分为 {@code signingServiceClient} + {@code walletMgmtClient} 两个 Feign 客户端。</p>
 *
 * <p>执行腿接线（2026-10-25，Board #213）：大额签名不再被误判为失败——
 * {@code statusCode=2001} 转为 {@link TransactionResult.Status#AWAITING_APPROVAL}
 * 并携带 approvalId。</p>
 */
@Component
public class DefaultOnChainExecutionChannel implements OnChainExecutionChannel {

    private static final Logger log = LoggerFactory.getLogger(DefaultOnChainExecutionChannel.class);

    /** 模拟交易哈希前缀，便于上游识别 sandbox 结果 */
    public static final String SIMULATED_PREFIX = "SIMULATED-";

    private final ChainRpcClient chainRpcClient;
    /** 签名/审批执行服务：签名 + 大额审批跟踪（涉及私钥的操作） */
    private final SigningApprovalExecutionService approvalExecutionService;
    /** 钱包管理服务 Feign 客户端：地址转公钥哈希等（不涉及私钥的操作） */
    private final WalletMgmtFeignClient walletMgmtClient;
    private final GatewayConfig gatewayConfig;

    /** requestId → 已执行结果，用于幂等控制 */
    private final ConcurrentMap<String, TransactionResult> idempotentCache = new ConcurrentHashMap<>();
    /** 本进程实际签发的模拟交易；未知 SIMULATED- 前缀不得仅凭字符串形状确认成功。 */
    private final ConcurrentMap<String, TransactionResult> simulatedResultsByHash = new ConcurrentHashMap<>();

    public DefaultOnChainExecutionChannel(ChainRpcClient chainRpcClient,
                                          SigningApprovalExecutionService approvalExecutionService,
                                          WalletMgmtFeignClient walletMgmtClient,
                                          GatewayConfig gatewayConfig) {
        this.chainRpcClient = chainRpcClient;
        this.approvalExecutionService = approvalExecutionService;
        this.walletMgmtClient = walletMgmtClient;
        this.gatewayConfig = gatewayConfig;
    }

    @Override
    public TransactionResult execute(TransactionRequest request) {
        validate(request);

        // 幂等：相同 requestId 直接返回缓存
        if (request.getRequestId() != null) {
            TransactionResult cached = idempotentCache.get(request.getRequestId());
            if (cached != null) {
                log.info("execute idempotent hit: requestId={}, txHash={}",
                        request.getRequestId(), cached.getTxHash());
                return cached;
            }
        }

        TransactionResult result;
        if (isSandboxMode()) {
            result = executeSandbox(request);
        } else {
            String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();
            if (platformPubkey == null || platformPubkey.isBlank()) {
                // 生产/非 sandbox 模式缺平台公钥：绝不能隐式伪造 SIMULATED 成功。
                // 尚未进入签名环节 ⇒ 确定未动账（confirmedNotExecuted=true）。
                log.error("Fail-closed: platformPubkey not configured and sandbox is disabled; "
                        + "refusing execution requestId={}", request.getRequestId());
                return TransactionResult.failure(
                        "platform pubkey not configured; sandbox disabled", false, true);
            }
            result = executeProduction(request);
        }

        // 缓存结果以保证幂等
        if (request.getRequestId() != null && result.getTxHash() != null) {
            idempotentCache.put(request.getRequestId(), result);
        }
        return result;
    }

    /**
     * 预检：目标地址能否转换为 40-hex {@code pubkeyHash}。
     * <p>
     * 与 {@link #executeProduction} 第 1 步用的是同一套解析
     * （{@link WalletUtils#addressToPubkeyHash}），因此「预检通过」等价于
     * 「执行时不会再因地址解析失败而返 FAILED」。
     * </p>
     *
     * <p>典型反例：结算引擎历史上把 {@code "MERCHANT:" + merchantId} 当收款地址传入，
     * 该串含 {@code ':'}，不在 Base58 字母表 ⇒ 解析必失败。此类调用方缺陷应当在
     * 记账之前被本预检拦下，而不是在记账之后落成 FAILED。</p>
     *
     * @param toAddress 目标收款地址
     * @return 非空且能解析出 pubkeyHash 时 true
     */
    @Override
    public boolean canTransferTo(String toAddress) {
        if (toAddress == null || toAddress.isBlank()) {
            return false;
        }
        return WalletUtils.addressToPubkeyHash(toAddress) != null;
    }

    @Override
    public TransactionResult queryStatus(String txHash) {
        if (txHash == null || txHash.isEmpty()) {
            return TransactionResult.failure("txHash is null or empty", false);
        }
        if (txHash.startsWith(SIMULATED_PREFIX)) {
            TransactionResult issued = simulatedResultsByHash.get(txHash);
            if (issued != null) {
                return issued;
            }
            // 前缀只是命名空间，不是存在性证明。进程重启后也无法辨认旧模拟哈希，
            // 此时保守返回 PENDING，绝不能把任意伪造字符串确认成 SUCCESS。
            return TransactionResult.pending(txHash, 0, true);
        }
        try {
            boolean confirmed = chainRpcClient.isTransactionConfirmed(txHash);
            if (confirmed) {
                return TransactionResult.success(txHash, gatewayConfig.getChain().getConfirmations(), false);
            }
            return TransactionResult.pending(txHash, 0, false);
        } catch (RuntimeException e) {
            log.warn("queryStatus failed: txHash={}, error={}", txHash, e.getMessage());
            return TransactionResult.failure("query failed: " + e.getMessage(), false);
        }
    }

    // --- 内部方法 ---

    private void validate(TransactionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("TransactionRequest is null");
        }
        if (request.getType() == null) {
            throw new IllegalArgumentException("TransactionRequest.type is null");
        }
        if (request.getFromAddress() == null || request.getFromAddress().isEmpty()) {
            throw new IllegalArgumentException("TransactionRequest.fromAddress is empty");
        }
        if (request.getToAddress() == null || request.getToAddress().isEmpty()) {
            throw new IllegalArgumentException("TransactionRequest.toAddress is empty");
        }
        if (request.getAmount() == null || request.getAmount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("TransactionRequest.amount must be positive");
        }
    }

    /**
     * 判定是否进入 sandbox / mock 模式：
     * platformPubkey 未配置 或 skipConfirmation=true。
     *
     * <p>2026-12-18（prod 部署阻断项）：只有在 {@code nexus.chain.allow-simulated-execution=true}
     * 时才允许进入。此前该判定无条件生效，而它的触发条件（platform-pubkey 未配置）
     * 恰好是 prod 的常态（配置项当时没有 env 注入位）⇒ 结算返回 SIMULATED- 假哈希，
     * {@code DefaultClearingEngine} 以 {@code isSuccess()} 落 SETTLED 并回写假 txHash，
     * 退款链路同样把假哈希当成功。现在为 false 时直接抛错（启动期已由
     * {@code OnChainExecutionModeGuard} 拦截，这里是运行期兜底）。</p>
     */
    private boolean isSandboxMode() {
        String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();
        boolean pubkeyMissing = platformPubkey == null || platformPubkey.isBlank();
        boolean skipConfirm = gatewayConfig.getChain().isSkipConfirmation();
        boolean sandboxRequested = pubkeyMissing || skipConfirm;
        if (!sandboxRequested) {
            return false;
        }
        if (!gatewayConfig.getChain().isAllowSimulatedExecution()) {
            throw new IllegalStateException(
                    "模拟执行已禁用（nexus.chain.allow-simulated-execution=false），但当前配置会触发模拟分支："
                            + (pubkeyMissing
                                    ? "nexus.exchange-wallet.platform-pubkey 未配置（环境变量 NEX_GATEWAY_PLATFORM_PUBKEY）"
                                    : "nexus.chain.skip-confirmation=true")
                            + "。该状态下结算会以 SIMULATED- 假哈希落 SETTLED、退款会假成功。"
                            + "请注入平台热钱包公钥并关闭 skip-confirmation；仅 dev/sandbox 可显式设置 "
                            + "NEX_GATEWAY_ALLOW_SIMULATED_EXECUTION=true。");
        }
        if (pubkeyMissing) {
            log.warn("sandbox mode active: platformPubkey not configured (allow-simulated-execution=true)");
        }
        if (skipConfirm) {
            log.warn("sandbox mode active: skipConfirmation=true (allow-simulated-execution=true)");
        }
        return true;
    }

    /**
     * sandbox 模式执行：生成模拟交易哈希，不调用真实签名服务与链上节点。
     */
    private TransactionResult executeSandbox(TransactionRequest request) {
        String txHash = SIMULATED_PREFIX + UUID.randomUUID().toString().replace("-", "");
        int confirmations = gatewayConfig.getChain().getConfirmations();
        log.info("executeSandbox: type={}, requestId={}, txHash={}",
                request.getType(), request.getRequestId(), txHash);
        TransactionResult result = TransactionResult.success(txHash, confirmations, true);
        simulatedResultsByHash.put(txHash, result);
        return result;
    }

    /**
     * 生产模式执行：地址 → pubkeyHash → 签名+广播 → 等待确认。
     */
    private TransactionResult executeProduction(TransactionRequest request) {
        String platformPubkey = gatewayConfig.getExchangeWallet().getPlatformPubkey();

        // 1. 将 toAddress 转为 pubkeyHash
        String toPubkeyHash = WalletUtils.addressToPubkeyHash(request.getToAddress());
        if (toPubkeyHash == null || toPubkeyHash.isEmpty()) {
            log.error("executeProduction: addressToPubkeyHash failed for toAddress={}", request.getToAddress());
            // 地址解析失败发生在请求签名之前，资金确定未转出 ⇒ 声明「确定未动账」，
            // 允许上游（结算 S3）回滚已记账贷账，避免留下永久 LOCAL_ONLY 差错。
            return TransactionResult.failure(
                    "cannot resolve pubkeyHash for toAddress: " + request.getToAddress(), false, true);
        }

        // 2. 调用签名服务完成签名 + 广播，返回 txHash；大额签名（2001）落审批链接后
        //    返回 AWAITING_APPROVAL，由 /transfers/sign/approved 在审批通过后执行。
        String requestKey = "execution:" + request.getType() + ":"
                + (request.getRequestId() != null && !request.getRequestId().isBlank()
                        ? request.getRequestId()
                        : "adhoc-" + UUID.randomUUID());
        SigningOutcome outcome;
        try {
            outcome = approvalExecutionService.signOrAwait(requestKey, request.getType().name(),
                    platformPubkey, toPubkeyHash, request.getAmount(), request.getAsset());
        } catch (RuntimeException e) {
            log.error("executeProduction: signOrAwait threw, requestId={}", request.getRequestId(), e);
            return TransactionResult.failure("signTransfer failed: " + e.getMessage(), false);
        }

        if (outcome.requiresManualVerification()) {
            log.error("executeProduction: 执行结果不可核对（资金可能已转出，禁止自动重试）: "
                            + "requestId={}, approvalId={}, error={}",
                    request.getRequestId(), outcome.approvalId(), outcome.error());
            return TransactionResult.executedUnverified(outcome.approvalId(), outcome.error());
        }
        if (outcome.isFailed()) {
            String error = outcome.error() == null ? "signTransfer failed" : outcome.error();
            log.error("executeProduction: signTransfer failed, requestId={}, error={}",
                    request.getRequestId(), error);
            // Status.FAILED 只由「契约确立的未动账码」（SigningResponses.declaresNotExecuted：
            // 5000/4000/4030）、审批拒绝/过期、链接不存在、PENDING 查询累计超时产生，
            // 语义均为资金确定未转出 ⇒ 可安全声明「确定未动账」，让结算 S3 回滚贷账。
            // 5001 / 未定义码 / 无响应体 / 抛异常已在上方走 EXECUTION_UNKNOWN，不得到达此处。
            return TransactionResult.failure(error, false, true);
        }
        if (!outcome.isExecuted()) {
            log.info("executeProduction: 大额签名待审批, requestId={}, approvalId={}",
                    request.getRequestId(), outcome.approvalId());
            return TransactionResult.awaitingApproval(outcome.approvalId());
        }

        String txHash = outcome.txHash();
        log.info("executeProduction: signed and broadcast, requestId={}, txHash={}",
                request.getRequestId(), txHash);

        // 3. 等待确认（同步查询一次；异步轮询由调用方通过 queryStatus 完成）
        boolean confirmed = false;
        try {
            confirmed = chainRpcClient.isTransactionConfirmed(txHash);
        } catch (RuntimeException e) {
            log.warn("executeProduction: isTransactionConfirmed threw, txHash={}: {}", txHash, e.getMessage());
        }

        if (confirmed) {
            return TransactionResult.success(txHash, gatewayConfig.getChain().getConfirmations(), false);
        }
        return TransactionResult.pending(txHash, 0, false);
    }
}