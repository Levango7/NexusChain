package org.nexus.walletsvc.approval;

import org.apache.seata.core.context.RootContext;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.client.feign.SigningResponses;
import org.nexus.sdk.signing.ApprovalPolicy;
import org.nexus.sdk.signing.BusinessApprovalPayloads;
import org.nexus.sdk.wallet.NexAmounts;
import org.nexus.sdk.wallet.TxUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalApproverEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestMapper;
import org.nexus.walletsvc.execution.ExecutionRequest;
import org.nexus.walletsvc.execution.OnChainResult;
import org.nexus.walletsvc.execution.ThreePhaseExecutionTemplate;
import org.nexus.walletsvc.repository.WithdrawalApproverRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Default withdrawal approval service implementation.
 *
 * <p>Drives the multi-approver withdrawal workflow backed by database persistence:</p>
 * <ul>
 *   <li>{@link #requestWithdrawal}：校验白名单与金额 → 按 {@link ApprovalPolicy}
 *       确定所需审批人数 → 构造 {@link WithdrawalRequestEntity}（PENDING）→
 *       {@link WithdrawalRequestRepository#save} 持久化 → 返回 DTO</li>
 *   <li>{@link #approve}：{@code findByRequestId} 加载 → 校验 PENDING 状态 →
 *       {@code existsByRequestIdAndApproverId} 防重复审批 → 插入
 *       {@link WithdrawalApproverEntity} → {@code countByRequestId} 更新 approvedCount →
 *       达阈值置 APPROVED → save</li>
 *   <li>{@link #reject}：{@code findByRequestId} → 校验 PENDING → 置 REJECTED +
 *       rejectionReason → save</li>
 *   <li>{@link #executeApprovedWithdrawal}：{@code findByRequestId} → 校验 APPROVED →
 *       通过 {@link SigningServiceFeignClient} 调用 signing-service 的
 *       {@code /api/v1/transfers/sign} 端点完成提现签名广播
 *       → 成功置 EXECUTED 带交易哈希，失败置 FAILED → save</li>
 * </ul>
 *
 * <p><strong>Phase 4 任务 #72 改造</strong>（设计文档 §4.4.3 + §4.5）：</p>
 * <ul>
 *   <li>删除原 {@code ConcurrentHashMap<String, WithdrawalRequest> requests} 内存存储，
 *       改用 {@link WithdrawalRequestRepository} + {@link WithdrawalApproverRepository}
 *       数据库持久化（依赖 Phase 4 任务 #69 已创建的 Entity / Repository / Mapper）</li>
 *   <li>审批人列表不再嵌在 {@link WithdrawalRequest} DTO 内存储，拆为独立的
 *       {@code withdrawal_approvers} 一对多表，由 {@link WithdrawalApproverRepository} 管理</li>
 *   <li>防重复审批由 {@link WithdrawalApproverRepository#existsByRequestIdAndApproverId}
 *       检查（数据库唯一约束 {@code uk_request_approver} 兜底）</li>
 *   <li>事务标注：纯本地写方法标注 {@link Transactional}；
 *       {@link #executeApprovedWithdrawal} <b>不使用分布式事务</b>：链上广播是
 *       不可回滚的外部副作用，只能靠「抢占 CAS + 执行 marker + 三阶段本地提交」
 *       状态机推进（2026-12-06 决策，理由见方法注释与 docs/money-outlet-boundary.md）</li>
 * </ul>
 *
 * <p>跨服务调用：wallet-service 通过 Feign 调用 signing-service（设计文档 §3.2 方案 A），
 * 符合「wallet 管理审批、signing 负责签名」边界。原 exchange-wallet 中通过
 * {@code OnChainExecutionClient} 调 gateway 的链上执行通道已删除，改为直接调
 * signing-service 完成签名 + 广播。</p>
 *
 * <p>迁移历史：原位于 {@code org.nexus.wallet.wallet.approval.DefaultWithdrawalApprovalService}
 * （nexus-exchange-wallet），在 Phase 2 微服务化中迁移至 nexus-wallet-service
 * （新包 {@code org.nexus.walletsvc.approval}）。Phase 2 任务 #57 改造：
 * 删除对 {@code OnChainExecutionClient} 的依赖，改为注入 {@link SigningServiceFeignClient}。
 * Phase 4 任务 #72 改造：内存存储 → 数据库持久化 + Seata AT 事务接入。
 * 2026-12-06 再改造：提现执行移除 Seata 全局事务，改为本地三阶段状态机 + stale 恢复。</p>
 */
@Service
public class DefaultWithdrawalApprovalService implements WithdrawalApprovalService {

    private static final Logger log = LoggerFactory.getLogger(DefaultWithdrawalApprovalService.class);

    /** 平台热钱包地址默认值 */
    /**
     * 平台热钱包地址的**占位符字面量**（2026-10-27 语义修正）。
     *
     * <p>原实现把它当"未配置时的回退默认值"——真实部署（helm/compose 均不注入
     * {@code NEX_WALLET_PLATFORM_ADDRESS}）因此会把该字面量当作平台地址发给 signing，
     * 提现必然以不可辨认的原因失败（与 #269 "cold-sweep" 同型）。
     * 现语义：**它只是"看起来像地址但实际不是"的标记值**——</p>
     * <ul>
     *   <li>未配置（空）⇒ 执行前 fail-closed 拒绝（{@link #executeOnChain}）；</li>
     *   <li>显式配成该字面量 ⇒ 放行但打 WARN（部署方可能照抄了示例）。</li>
     * </ul>
     */
    private static final String PLACEHOLDER_PLATFORM_WALLET_ADDRESS = "PLATFORM_HOT_WALLET";

    private final ApprovalPolicy approvalPolicy;
    private final SigningServiceFeignClient signingServiceClient;
    private final String platformWalletAddress;
    private final WithdrawalRequestRepository withdrawalRequestRepository;
    private final WithdrawalApproverRepository withdrawalApproverRepository;

    /**
     * A2 开关（ADR-036 §2.2，2026-10-28 立项；<b>默认 false = 旧行为逐字节不变</b>）。
     *
     * <p>setter 注入：本类已有多构造器历史（见 walletAuditService 注释），不再加构造参数。
     * 开启后首腿改为「登记业务凭据 → 携凭据签名」，登记/校验失败回落既有 signing 审批流；
     * 携凭据调用结果不明 ⇒ EXECUTED_UNVERIFIED（绝不回落重试，见
     * {@link #executeWithBusinessApproval}）。</p>
     */
    private boolean businessApprovalEnabled = false;

    /** A2 凭据 TTL（登记时派生 expiresAt；过期不续期，重批走新提现单）。 */
    private java.time.Duration businessApprovalTtl = java.time.Duration.ofHours(24);

    @org.springframework.beans.factory.annotation.Value("${nexus.signing.business-approval.enabled:false}")
    public void setBusinessApprovalEnabled(boolean businessApprovalEnabled) {
        this.businessApprovalEnabled = businessApprovalEnabled;
    }

    @org.springframework.beans.factory.annotation.Value("${nexus.signing.business-approval.ttl-hours:24}")
    public void setBusinessApprovalTtlHours(long ttlHours) {
        this.businessApprovalTtl = java.time.Duration.ofHours(ttlHours);
    }

    /**
     * 平台热钱包<b>公钥</b>（hex，A2 §7.5 词表对齐，2026-10-29）。
     *
     * <p>signing 侧 {@code signTransfer(fromPubkey, toPubkeyHash, amount)} 要求
     * fromPubkey 是<b>完整公钥 hex</b>（TxController 会与
     * {@code platformKeystore.getPubkey()} 逐字比对）；而 base58 地址是公钥哈希的
     * 单向编码，<b>不可</b>由地址反推。遗留配置 {@code nexus.wallet.platform-address}
     * 装的是地址，直接当 fromPubkey 用必然 pubkey_mismatch——ADR §7.5 ③。</p>
     *
     * <p>镜像 gateway 侧 {@code nexus.exchange-wallet.platform-pubkey}
     * （GatewayConfig，「MUST be configured per deployment」）。本配置<b>必须</b>
     * 部署时填：A2 开启时为空 ⇒ 执行前 fail-closed 拒绝（不回退用地址冒充公钥）；
     * A2 关闭时为空 ⇒ 保留旧行为（from 参数仍传 platform-address，兼容既有部署），
     * 但应在下次部署补齐。</p>
     */
    private String platformWalletPubkey = "";

    @org.springframework.beans.factory.annotation.Value("${nexus.wallet.platform-pubkey:}")
    public void setPlatformWalletPubkey(String platformWalletPubkey) {
        this.platformWalletPubkey = platformWalletPubkey == null ? "" : platformWalletPubkey.trim();
    }

    /**
     * 审计（P0 补齐 2026-10-11，setter 注入）。
     *
     * <p>提现是钱包侧唯一的资金出口，四个关键节点都要留痕（请求/审批/执行/失败）。
     * 用 setter 注入：本类已有两个构造器，再加参数会重蹈"多构造器"的坑
     * （2026-10-11 网关侧 `No default constructor found` 事故）。</p>
     */
    private org.nexus.walletsvc.audit.WalletAuditService walletAuditService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWalletAuditService(org.nexus.walletsvc.audit.WalletAuditService walletAuditService) {
        this.walletAuditService = walletAuditService;
    }
    /** P2-F3：三阶段执行模板（落库 PENDING → 链上签名广播 → 更新 EXECUTED/FAILED） */
    private final ThreePhaseExecutionTemplate threePhaseTemplate;

    /**
     * 提现出款 HOT 扣账（payout 腿，docs/money-outlet-boundary.md §3.1）。
     *
     * <p>setter 注入：本类已有多构造器历史，不再加构造参数。Spring 环境必须存在；
     * 手工构造的纯单测不注入时为 null，跳过扣账（生产 bean 缺失会启动失败）。</p>
     */
    private org.nexus.walletsvc.custody.WithdrawalDebitService withdrawalDebitService;

    @org.springframework.beans.factory.annotation.Autowired
    public void setWithdrawalDebitService(
            org.nexus.walletsvc.custody.WithdrawalDebitService withdrawalDebitService) {
        this.withdrawalDebitService = withdrawalDebitService;
    }

    /**
     * Spring 生命周期守卫：生产上下文必须装配扣账服务，禁止因 Bean 缺失而
     * 静默关闭币种/余额校验与 HOT 扣账。手工构造的单测不经过此回调。
     */
    @jakarta.annotation.PostConstruct
    void requireWithdrawalDebitService() {
        if (withdrawalDebitService == null) {
            throw new IllegalStateException(
                    "WithdrawalDebitService is required: withdrawal payout cannot run without HOT debit");
        }
    }

    /**
     * 主构造器：注入审批策略、签名服务 Feign 客户端、平台钱包地址、
     * 提现请求 Repository、审批人 Repository（Phase 4 任务 #72，设计文档 §4.4.3）。
     *
     * @param approvalPolicy              审批策略（白名单校验 + 所需审批人数）
     * @param signingServiceClient        signing-service Feign 客户端（可为 null，fallback SIMULATED txHash）
     * @param platformWalletAddress       平台热钱包地址（@Value 注入；**空 = 未配置**，
     *                                    执行前 fail-closed 拒绝，不再回退占位符字面量）
     * @param withdrawalRequestRepository 提现请求持久化 Repository
     * @param withdrawalApproverRepository 提现审批人持久化 Repository
     * @param threePhaseTemplate          三阶段执行模板（P2-F3）
     */
    @Autowired
    public DefaultWithdrawalApprovalService(ApprovalPolicy approvalPolicy,
                                             SigningServiceFeignClient signingServiceClient,
                                             @Value("${nexus.wallet.platform-address:}") String platformWalletAddress,
                                             WithdrawalRequestRepository withdrawalRequestRepository,
                                             WithdrawalApproverRepository withdrawalApproverRepository,
                                             ThreePhaseExecutionTemplate threePhaseTemplate) {
        this.approvalPolicy = approvalPolicy;
        this.signingServiceClient = signingServiceClient;
        // 2026-10-27：不再回退占位符字面量——空保持为空，执行前 fail-closed 拒绝
        //（占位符当默认值会让真实部署把假地址发给 signing，失败原因不可辨认）。
        this.platformWalletAddress = platformWalletAddress == null ? "" : platformWalletAddress.trim();
        this.withdrawalRequestRepository = withdrawalRequestRepository;
        this.withdrawalApproverRepository = withdrawalApproverRepository;
        this.threePhaseTemplate = threePhaseTemplate;
    }

    /**
     * 测试用兼容构造器：不注入三阶段模板。
     *
     * <p>仅供不涉及 executeApprovedWithdrawal() 三阶段执行的测试使用。
     * executeApprovedWithdrawal() 在此构造器下会降级为内联三阶段逻辑
     * （无 REQUIRES_NEW 事务，但保持三阶段语义）。</p>
     */
    public DefaultWithdrawalApprovalService(ApprovalPolicy approvalPolicy,
                                             SigningServiceFeignClient signingServiceClient,
                                             String platformWalletAddress,
                                             WithdrawalRequestRepository withdrawalRequestRepository,
                                             WithdrawalApproverRepository withdrawalApproverRepository) {
        this(approvalPolicy, signingServiceClient, platformWalletAddress,
                withdrawalRequestRepository, withdrawalApproverRepository, null);
    }

    @Override
    @Transactional
    public WithdrawalRequest requestWithdrawal(String to, BigDecimal amount, String currency) {
        if (to == null || to.isEmpty()) {
            throw new IllegalArgumentException("to address is required");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        NexAmounts.requireAtMost8Decimals(amount, "amount");
        if (currency == null || currency.isEmpty()) {
            throw new IllegalArgumentException("currency is required");
        }
        if (!approvalPolicy.isAddressWhitelisted(to)) {
            throw new IllegalStateException("address not whitelisted: " + to);
        }

        WithdrawalRequest request = new WithdrawalRequest();
        request.setRequestId("WD-" + UUID.randomUUID().toString().replace("-", ""));
        request.setToAddress(to);
        request.setAmount(amount);
        request.setCurrency(currency);
        request.setStatus(WithdrawalRequest.WithdrawalStatus.PENDING);
        request.setRequiredApprovers(approvalPolicy.getRequiredApprovers(amount, currency));
        request.setApprovedCount(0);
        request.setCreatedAt(LocalDateTime.now());

        // DTO → Entity → 持久化（createdAt / updatedAt 由 Entity @PrePersist 自动维护）
        WithdrawalRequestEntity entity = WithdrawalRequestMapper.toEntity(request);
        WithdrawalRequestEntity saved = withdrawalRequestRepository.save(entity);

        audit("WITHDRAWAL_REQUESTED", entity, "requiredApprovers=" + saved.getRequiredApprovers());
        log.info("Withdrawal requested: requestId={}, to={}, amount={}, requiredApprovers={}",
                saved.getRequestId(), to, amount, saved.getRequiredApprovers());
        // 新建请求无审批人，返回空 approvers 列表
        return WithdrawalRequestMapper.toDto(saved, Collections.emptyList());
    }

    @Override
    @Transactional
    public WithdrawalRequest approve(String approvalId, String approverId) {
        if (approvalId == null || approverId == null) {
            throw new IllegalArgumentException("approvalId and approverId are required");
        }
        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(approvalId)
                .orElseThrow(() -> new WithdrawalNotFoundException("withdrawal request not found: " + approvalId));
        if (entity.getStatus() != WithdrawalRequest.WithdrawalStatus.PENDING) {
            throw new WithdrawalStateException("request is not pending: status=" + entity.getStatus());
        }
        // 防重复审批：Repository 查询（数据库唯一约束 uk_request_approver 兜底）
        if (withdrawalApproverRepository.existsByRequestIdAndApproverId(approvalId, approverId)) {
            throw new WithdrawalStateException("approver already approved: " + approverId);
        }

        // 插入审批人记录
        WithdrawalApproverEntity approver = new WithdrawalApproverEntity();
        approver.setRequestId(approvalId);
        approver.setApproverId(approverId);
        approver.setApprovedAt(LocalDateTime.now());
        withdrawalApproverRepository.save(approver);

        // 按 DB 实际计数更新 approvedCount（避免并发计数漂移）
        long newCount = withdrawalApproverRepository.countByRequestId(approvalId);
        entity.setApprovedCount((int) newCount);

        if (newCount >= entity.getRequiredApprovers()) {
            entity.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
            log.info("Withdrawal approved: requestId={}, approvers={}", approvalId, newCount);
            audit("WITHDRAWAL_APPROVED", entity, "approvers=" + newCount);
        } else {
            log.info("Withdrawal approval recorded: requestId={}, approver={}, count={}/{}",
                    approvalId, approverId, newCount, entity.getRequiredApprovers());
        }
        WithdrawalRequestEntity saved = withdrawalRequestRepository.save(entity);
        return WithdrawalRequestMapper.toDto(saved, withdrawalApproverRepository.findByRequestId(approvalId));
    }

    @Override
    @Transactional
    public WithdrawalRequest reject(String approvalId, String approverId, String reason) {
        if (approvalId == null || approverId == null) {
            throw new IllegalArgumentException("approvalId and approverId are required");
        }
        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(approvalId)
                .orElseThrow(() -> new WithdrawalNotFoundException("withdrawal request not found: " + approvalId));
        if (entity.getStatus() != WithdrawalRequest.WithdrawalStatus.PENDING) {
            throw new WithdrawalStateException("request is not pending: status=" + entity.getStatus());
        }

        entity.setStatus(WithdrawalRequest.WithdrawalStatus.REJECTED);
        entity.setRejectionReason(reason == null ? "rejected by " + approverId : reason);
        WithdrawalRequestEntity saved = withdrawalRequestRepository.save(entity);
        log.info("Withdrawal rejected: requestId={}, by={}, reason={}",
                approvalId, approverId, saved.getRejectionReason());
        return WithdrawalRequestMapper.toDto(saved, withdrawalApproverRepository.findByRequestId(approvalId));
    }

    /**
     * 执行已批准的提现：三阶段补偿模式（P2-F3）。
     *
     * <p><strong>三阶段执行</strong>（P2-F3 事务边界补偿模式重设计）：
     * <ol>
     *   <li>阶段1：落库 PENDING（实体状态保持 APPROVED，记录执行意图，
     *       实际状态变更在阶段3）</li>
     *   <li>阶段2：调 signing-service 签名广播（事务外，不可逆）</li>
     *   <li>阶段3：根据链上结果更新 EXECUTED / FAILED</li>
     * </ol>
     * 阶段1/3 通过 {@link ThreePhaseExecutionTemplate} 内部 REQUIRES_NEW 事务独立提交，
     * 阶段2 在事务外执行。<b>本方法不是分布式事务，也不开本地事务</b>（2026-12-06
     * 决策，替换原 {@code @GlobalTransactional}）：</p>
     * <ul>
     *   <li>阶段2 在专用线程池执行，Seata XID 不会传播过去，signing-service
     *       从未真正加入全局事务；全局事务实际上只包住了钱包本地分支。</li>
     *   <li>链上广播不可回滚，而全局事务在方法抛异常/TC 提交失败/超时时会回滚本地
     *       分支——可能把已广播出款的 EXECUTED 记录（阶段3）与 ledger 扣账一起撤销。</li>
     *   <li>因此改用纯本地三阶段状态机：抢占 CAS + 执行 marker（REQUIRES_NEW，
     *       独立提交）+ 阶段3 本地提交。崩溃残留由
     *       {@link WithdrawalExecutionRecoveryService} 按 marker 分流恢复：
     *       无 marker 退回可重试，有 marker 落 EXECUTED_UNVERIFIED 交人工。</li>
     * </ul>
     *
     * <p>阶段2 链上执行异常被模板捕获并转为<b>结果不明</b>（见下），不重抛；
     * 只有方法体内真正抛出的异常才会让调用方看到错误——此时已提交的阶段3/扣账
     * 不受影响（本地提交无法被后续异常撤销）。</p>
     *
     * <p><strong>P1-F3 兼容 + fail-closed 收敛（2026-11-01）</strong>：原语义是
     * "阶段2 异常 → OnChainResult.failure → 阶段3 落 FAILED 后正常返回，由
     * CompensationService 异步补偿"，避免了链上已广播却因全局回滚退回 APPROVED。
     * 但 FAILED 本身仍是一句<b>无法证明</b>的断言——阶段2 的异常可能在广播之后
     * （连接重置、读超时、响应解析失败）才抛出，此时钱已出账，而 FAILED 是可被
     * 重提的状态 ⇒ 与已上链那笔构成双重支付。现改为：阶段2 逃逸出的异常与
     * {@code null} 结果一律落非终态 {@code EXECUTED_UNVERIFIED}（禁止自动重放，
     * 转人工核对）；而调用<b>之前</b>的确定性拒绝（参数非法 / 余额不足 / 白名单未过 /
     * 无 signing client）仍由 {@code executeOnChain} 自己返回
     * {@code OnChainResult.failure}，即仍记 FAILED，逐字节不变。</p>
     */
    @Override
    public WithdrawalRequest executeApprovedWithdrawal(String approvalId) {
        if (approvalId == null) {
            throw new IllegalArgumentException("approvalId is required");
        }
        // fail-closed（2026-12-06）：本方法是本地三阶段状态机，必须在任何事务之外调用。
        // · 外层本地事务：CAS/阶段3 会加入外层事务并长期持行锁，阶段2 的 REQUIRES_NEW
        //   claim 对同一行自锁，直到 30s 超时被写成 UNVERIFIED；
        // · 外层 Seata 全局事务：入站 XID 会让本地提交重新成为 AT 分支，全局回滚可撤销
        //   已广播出款的 EXECUTED 记录——正是移除 @GlobalTransactional 要消灭的缺陷。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "executeApprovedWithdrawal must be called outside any transaction:"
                            + " an outer transaction would hold row locks across the signing call"
                            + " and re-introduce rollback of committed outcomes");
        }
        if (RootContext.getXID() != null) {
            throw new IllegalStateException(
                    "executeApprovedWithdrawal must not run inside a Seata global transaction:"
                            + " inbound XID would make local commits AT branches and allow"
                            + " global rollback to undo a broadcast withdrawal");
        }
        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(approvalId)
                .orElseThrow(() -> new WithdrawalNotFoundException("withdrawal request not found: " + approvalId));

        // 原子抢占（2026-10-12 修复「并发/重复执行导致重复广播」）：
        // 原实现是「读 → 判 status == APPROVED」，两个并发调用都能通过，随后**各自**调用
        // signing-service 完成一次签名广播 ⇒ 同一笔提现可能被放款两次。乐观锁 @Version 只在
        // 阶段3写回时才冲突，而那时链上已广播，拦不住。
        // 现在改成条件 UPDATE（APPROVED → EXECUTING）抢占：数据库行级锁保证只有一个调用
        // 拿到 1 行；其余拿到 0 行的直接抛错返回，不触碰 signing-service。
        int claimed = withdrawalRequestRepository.compareAndSetStatus(
                approvalId,
                WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());
        if (claimed != 1) {
            // (c)-lite（2026-10-27）：允许从 AWAITING_APPROVAL 重入——复用既有 signing 审批
            // （阶段2 走查询/executeApproved，不再新建审批单）。悬空审批随重试线性增长
            // 正是本改造要消灭的缺陷（板 20261025-0415 §五 / 20261027-0306）。
            claimed = withdrawalRequestRepository.compareAndSetStatus(
                    approvalId,
                    WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                    WithdrawalRequest.WithdrawalStatus.EXECUTING,
                    LocalDateTime.now());
        }
        if (claimed != 1) {
            // 与 reconcile 同一套细分（2026-12-17）：单号被并发删除 → 404；
            // 记录仍在但状态不是 APPROVED/AWAITING_APPROVAL → 409，回显实际状态。
            WithdrawalRequest.WithdrawalStatus current = withdrawalRequestRepository
                    .findByRequestId(approvalId)
                    .map(WithdrawalRequestEntity::getStatus)
                    .orElseThrow(() -> new WithdrawalNotFoundException(
                            "withdrawal request not found: " + approvalId));
            throw new WithdrawalStateException(
                    "withdrawal is not claimable (concurrent execution or wrong status): status=" + current);
        }
        // CAS 成功后重新读取实体：本线程的初始读取发生在 CAS 之前，另一路首腿可能在
        // 此间原子写入了 signingApprovalId 并把状态置为 AWAITING；继续用陈旧快照会
        // 跳过 resume、再次 signTransfer 并创建第二个审批。重读后再进入阶段2。
        entity = withdrawalRequestRepository.findByRequestId(approvalId)
                .orElseThrow(() -> new IllegalStateException(
                        "withdrawal disappeared after claim: " + approvalId));
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTING);

        // 注意：币种/HOT 余额预检不在入口处执行。提现可能已带 signingApprovalId
        // 或 signingExecutionAttemptedAt，signing 侧可能已经广播；此处先判 FAILED
        // 会把已出款判成未执行，重提即二次出款。预检下沉到真正发起签名调用之前
        // （executeOnChain / resumeSigningApproval），并保留非终态语义。

        // P2-F3：使用三阶段执行模板
        // 如果 threePhaseTemplate 为 null（测试构造器），降级为内联三阶段逻辑
        if (threePhaseTemplate != null) {
            return executeWithThreePhaseTemplate(approvalId, entity);
        } else {
            return executeInline(approvalId, entity);
        }
    }

    /**
     * 使用三阶段模板执行提现。
     */
    private WithdrawalRequest executeWithThreePhaseTemplate(String approvalId, WithdrawalRequestEntity entity) {
        ExecutionRequest executionRequest = new ExecutionRequest(
                ExecutionRequest.OperationType.WITHDRAWAL,
                entity.getAmount(),
                entity.getToAddress(),
                platformWalletAddress,
                entity.getRequestId(),  // 幂等键：提现请求 ID 唯一
                entity.getCurrency(),
                entity.getRequestId());

        threePhaseTemplate.execute(
                executionRequest,
                // 阶段1：落库 PENDING（保持 APPROVED 状态，记录执行意图）
                req -> entity,
                // 阶段2：链上签名广播（事务外）——(c)-lite 四态 + signing 审批复用
                e -> executeOnChain(e),
                // 阶段3：按结果落 EXECUTED / AWAITING_APPROVAL / EXECUTED_UNVERIFIED / FAILED
                (e, onChainResult) -> {
                    boolean alreadyPersistedAwaiting = alreadyPersistedAwaiting(e, onChainResult);
                    applyExecutionOutcome(e, onChainResult, approvalId);
                    // 首腿 2001 的 AWAITING+approvalId+marker 已由阶段2 的 REQUIRES_NEW
                    // 原子提交；阶段3 不能再写一次，否则会把并发 resume 线程刚写的
                    // EXECUTED/UNVERIFIED 覆盖回 AWAITING。其余路径照常定向更新。
                    if (!alreadyPersistedAwaiting) {
                        persistExecutionOutcome(e, approvalId);
                    }
                });

        // 扣账必须在阶段3状态事务提交之后执行（REQUIRES_NEW）：
        // 否则扣账异常会把 Spring 事务标成 rollback-only，连已上链的
        // EXECUTED/EXECUTED_UNVERIFIED + txHash 一起回滚，诱发人工重放双付。
        auditExecutionOutcome(entity);
        debitExecutedWithdrawal(entity, approvalId);

        return WithdrawalRequestMapper.toDto(entity,
                withdrawalApproverRepository.findByRequestId(approvalId));
    }

    /**
     * 内联三阶段执行（测试降级路径，threePhaseTemplate 为 null 时使用）。
     *
     * <p>保持与三阶段模板相同的语义，但不使用 REQUIRES_NEW 事务
     * （测试环境无事务管理器）。P1-F3 的 catch-重抛语义保留。</p>
     */
    private WithdrawalRequest executeInline(String approvalId, WithdrawalRequestEntity entity) {
        try {
            // signing client 缺失由 executeOnChain 统一处理：首腿可安全判 FAILED，
            // 已有 signingApprovalId 的 resume 必须保持 AWAITING（审批可能已执行）。
            OnChainResult result = executeOnChain(entity);
            boolean alreadyPersistedAwaiting = alreadyPersistedAwaiting(entity, result);
            applyExecutionOutcome(entity, result, approvalId);
            if (alreadyPersistedAwaiting) {
                auditExecutionOutcome(entity);
                return WithdrawalRequestMapper.toDto(entity,
                        withdrawalApproverRepository.findByRequestId(approvalId));
            }
        } catch (Exception e) {
            // P1-F3：先落库留痕再重抛（这条降级路径保留重抛语义）。
            // 2026-11-01 fail-closed 收敛：这里收到的是**逃逸出链上调用的异常**
            // （模板阶段2 的同一条判据）——异常点可能在广播之后，不得记确定未动账的
            // FAILED（FAILED 可被重提 ⇒ 与可能已上链的那笔构成双重支付），改落非终态。
            entity.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED);
            entity.setRejectionReason("execution outcome indeterminate: " + e.getMessage()
                    + "; not treated as definitely-not-executed, manual reconciliation required");
            try {
                persistExecutionOutcome(entity, approvalId);
            } catch (RuntimeException persistFailure) {
                // 保留原始异常（它才是结果不明的根因），把持久化失败挂为 suppressed
                e.addSuppressed(persistFailure);
            }
            auditExecutionOutcome(entity);
            debitExecutedWithdrawal(entity, approvalId);
            log.error("Withdrawal execution threw (outcome indeterminate, NOT recorded as not-executed): "
                    + "requestId={}", approvalId, e);
            throw e;
        }
        persistExecutionOutcome(entity, approvalId);
        auditExecutionOutcome(entity);
        debitExecutedWithdrawal(entity, approvalId);
        return WithdrawalRequestMapper.toDto(entity, withdrawalApproverRepository.findByRequestId(approvalId));
    }

    /**
     * 阶段2：链上执行（(c)-lite 四态语义 + signing 审批复用）。
     *
     * <p>三态分类改走 {@link SigningResponses#classify}（不再用已废弃的
     * {@link SigningResponses#txHash}——它把 2001「待审批」与「签名失败」压成同一个 null，
     * 是执行腿"待审批被判 FAILED"的根因）。</p>
     *
     * <p><b>核心不变式（复用，不新建）</b>：实体已带 {@code signingApprovalId} 时走
     * {@link #resumeSigningApproval}——只查询/推进既有审批，**绝不再次调用 signTransfer**，
     * 故重试不再产生悬空审批单。</p>
     *
     * @param e 提现实体（可能已带 signingApprovalId）
     * @return 四态结果：SUCCESS / AWAITING_APPROVAL / EXECUTED_UNVERIFIED / FAILED
     */
    private OnChainResult executeOnChain(WithdrawalRequestEntity e) {
        String existingApprovalId = e.getSigningApprovalId();
        if (existingApprovalId != null && !existingApprovalId.isBlank()) {
            if (signingServiceClient == null) {
                // 已有 signing 审批时不能因本地配置缺失判 FAILED：审批可能已执行。
                log.error("signing service client unavailable; cannot query existing approval:"
                        + " requestId={}, approvalId={}", e.getRequestId(), existingApprovalId);
                return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                        "signing service client unavailable; cannot query existing approval "
                                + existingApprovalId + "; manual reconciliation required",
                        false, existingApprovalId);
            }
            return resumeSigningApproval(e, existingApprovalId);
        }
        // 首腿（无 signingApprovalId）同样必须在网络调用前原子 claim：
        // 阶段3 失败或 Seata 全局回滚会把状态 CAS 退回 APPROVED，若首腿没有
        // marker，重试会再次 signTransfer（该调用没有业务幂等键）⇒ 二次广播。
        LocalDateTime attemptedAt = LocalDateTime.now();
        int attemptClaimed = withdrawalRequestRepository
                .claimSigningExecutionAttempt(e.getRequestId(), attemptedAt,
                        WithdrawalRequest.WithdrawalStatus.EXECUTING);
        if (attemptClaimed != 1) {
            return OnChainResult.executedUnverified(
                    "signing execution attempt could not be claimed (already attempted or"
                            + " request not found); manual reconciliation required", false);
        }
        e.setSigningExecutionAttemptedAt(attemptedAt);

        // 已抢到首腿 marker ⇒ 此前没有 signing 执行尝试，此刻还未发起签名。
        // 在这里做币种/HOT 预检：拒绝只是「本次未发起」，清 marker 后可安全重试。
        String debitability = debitabilityFailure(e);
        if (debitability != null) {
            clearSigningAttemptMarker(e);
            log.error("Withdrawal aborted before signing (fail-closed): requestId={}, reason={}",
                    e.getRequestId(), debitability);
            return OnChainResult.failure(debitability, false);
        }

        if (signingServiceClient == null) {
            clearSigningAttemptMarker(e);
            return OnChainResult.failure(
                    "signing service client not configured; withdrawal aborted (fail-closed)", false);
        }
        // 2026-10-27（板 20261027-0306 §五 独立缺陷）：平台地址未配置 ⇒ fail-closed 拒绝。
        // 原实现回退占位符字面量并把假地址发给 signing，失败原因不可辨认（与 #269 同型）。
        if (platformWalletAddress == null || platformWalletAddress.isBlank()) {
            clearSigningAttemptMarker(e);
            return OnChainResult.failure(
                    "platform wallet address not configured "
                            + "(nexus.wallet.platform-address / NEX_WALLET_PLATFORM_ADDRESS): "
                            + "withdrawal aborted (fail-closed)", false);
        }
        if (PLACEHOLDER_PLATFORM_WALLET_ADDRESS.equals(platformWalletAddress)) {
            log.warn("platform wallet address equals the placeholder literal '{}' — it is NOT a real "
                            + "address; set NEX_WALLET_PLATFORM_ADDRESS for this deployment",
                    PLACEHOLDER_PLATFORM_WALLET_ADDRESS);
        }

        // 2026-10-29（A2 §7.5 ③ 词表对齐）：signing 侧签名接口的参数空间是
        // fromPubkey（完整公钥 hex，TxController 与 platformKeystore.getPubkey()
        // 逐字比对）与 toPubkeyHash（40-hex 公钥哈希），而实体/配置侧存的是 base58
        // 地址。转换集中在此处完成，两腿共用同一份结果，保证 canonicalHash /
        // register / sign 三处看到的是完全一致的值（signing 按请求体字段重算哈希）。
        // 配置/地址校验放在 claim 之后：若 marker 已被占用，调用方必须先拿到
        // UNVERIFIED 而不是被配置错误提前判 FAILED（上次可能已广播）。
        String fromPubkey = resolveFromPubkey();
        if (fromPubkey == null) {
            clearSigningAttemptMarker(e);
            return OnChainResult.failure(
                    "platform wallet pubkey not configured "
                            + "(nexus.wallet.platform-pubkey / NEX_WALLET_PLATFORM_PUBKEY): "
                            + "withdrawal aborted (fail-closed)", false);
        }
        String toPubkeyHash = resolveToPubkeyHash(e.getToAddress());
        if (toPubkeyHash == null) {
            clearSigningAttemptMarker(e);
            return OnChainResult.failure(
                    "destination address is not a valid base58 address (cannot derive toPubkeyHash): "
                            + e.getToAddress() + "; withdrawal aborted (fail-closed)", false);
        }

        OnChainResult firstLegResult = businessApprovalEnabled
                ? executeWithBusinessApproval(e, fromPubkey, toPubkeyHash)
                : legacyFirstLeg(e, fromPubkey, toPubkeyHash);

        // 确定未动账（FAILED）⇒ 释放 marker，允许重试；成功与结果不明保留 marker。
        if (firstLegResult.isFailed()) {
            clearSigningAttemptMarker(e);
            return firstLegResult;
        }
        // 2001 仅创建审批（尚未广播）：不能只清 marker 等阶段3 再落 approvalId——
        // 阶段3 失败/进程重启会留下「marker 已清、approvalId 未落库」，重试会再建
        // 第二个审批并让第一个悬空。这里 REQUIRES_NEW 原子提交 approvalId + 状态并清 marker。
        if (firstLegResult.isAwaitingApproval()) {
            String approvalId = firstLegResult.getApprovalId();
            if (approvalId == null || approvalId.isBlank()) {
                return OnChainResult.executedUnverified(
                        "signing approval was created without an id; cannot resume safely,"
                                + " manual reconciliation required", false);
            }
            int persisted = withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                    e.getRequestId(), approvalId,
                    WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                    WithdrawalRequest.WithdrawalStatus.EXECUTING,
                    LocalDateTime.now());
            if (persisted != 1) {
                log.error("signing approval created but its id could not be persisted atomically:"
                                + " requestId={}, approvalId={}", e.getRequestId(), approvalId);
                return OnChainResult.executedUnverified(
                        "signing approval created but its id could not be persisted atomically"
                                + " (approvalId=" + approvalId + "); manual reconciliation required",
                        false);
            }
            e.setSigningApprovalId(approvalId);
            e.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
            e.setSigningExecutionAttemptedAt(null);
        }
        return firstLegResult;
    }

    /**
     * 清除防双花 marker；数据库行不存在/更新失败时保留内存值并 WARN（fail-safe：
     * 宁可下次保守判 UNVERIFIED，也不要在 marker 未清时假装可重试）。
     */
    private void clearSigningAttemptMarker(WithdrawalRequestEntity e) {
        int cleared = withdrawalRequestRepository.clearSigningExecutionAttempt(e.getRequestId());
        if (cleared == 1) {
            e.setSigningExecutionAttemptedAt(null);
        } else {
            log.warn("failed to clear signing execution attempt marker (row missing): requestId={}",
                    e.getRequestId());
        }
    }

    /**
     * 解析签名接口的 fromPubkey（A2 §7.5 ③ 词表对齐）。
     *
     * <p>优先使用 {@code nexus.wallet.platform-pubkey}（完整公钥 hex，与 gateway
     * 同一部署口径）；未配置时：A2 开启 ⇒ 返回 null 触发 fail-closed（公钥不可由
     * base58 地址反推，用地址冒充必然 pubkey_mismatch 且会把错误值写进凭据哈希）；
     * A2 关闭 ⇒ 保留旧行为透传 platform-address，兼容尚未补齐该配置的部署。</p>
     */
    private String resolveFromPubkey() {
        if (!platformWalletPubkey.isBlank()) {
            return platformWalletPubkey;
        }
        if (businessApprovalEnabled) {
            return null;
        }
        return platformWalletAddress.isBlank() ? null : platformWalletAddress;
    }

    /**
     * 把目标 base58 地址转成 signing 侧要求的 40-hex toPubkeyHash
     * （A2 §7.5 ③ 词表对齐）。
     *
     * <p>先用 {@link org.nexus.sdk.wallet.WalletUtils#verifyAddress} 做校验和预检
     * （0 = 1 开头且校验和通过），再经 {@link org.nexus.sdk.wallet.WalletUtils#addressToPubkeyHash}
     * 转换。非法地址返回 null ⇒ 调用方 fail-closed：收款地址错就发出去是不可挽回的，
     * 必须在签名前拦下，而不是等 signing 侧 tx_build_failed。</p>
     */
    private static String resolveToPubkeyHash(String toAddress) {
        if (toAddress == null || org.nexus.sdk.wallet.WalletUtils.verifyAddress(toAddress) != 0) {
            return null;
        }
        return org.nexus.sdk.wallet.WalletUtils.addressToPubkeyHash(toAddress);
    }

    /**
     * 既有首腿（A2 关闭 / A2 登记失败时的回落路径）：直接 signTransfer，
     * 大额由 signing 侧建审批返回 2001。2026-10-29 起入参经词表转换
     * （fromPubkey / toPubkeyHash），不再是裸地址。
     *
     * <p><b>失败语义（2026-10-31 起与 A2 腿共用同一张 fail-closed 词表）</b>：
     * 只有契约确立的「明确未动账」码（5000/4000/4030）才落终态 FAILED；
     * 其余（降级 null、2000 但 data 空白、5001、5002、5003、未知码）一律
     * {@code EXECUTED_UNVERIFIED}——本腿与 signing 之间隔着一次可能已广播的
     * HTTP 调用，把「结果不明」写成「确定未动账」会让账本失真。
     * 2001 但缺 approvalId 同样落非终态：signing 侧留下一条无凭据可跟踪的审批请求，
     * 若记 FAILED 就可能被人工重提 ⇒ 与那条孤儿审批构成二次出款。</p>
     */
    private OnChainResult legacyFirstLeg(WithdrawalRequestEntity e, String fromPubkey, String toPubkeyHash) {
        SigningResponses.Outcome outcome;
        try {
            outcome = SigningResponses.classify(signingServiceClient.signTransfer(
                    fromPubkey,
                    toPubkeyHash,
                    e.getAmount()));
        } catch (RuntimeException signFailure) {
            // Feign 非 2xx + 业务信封（熔断未启用时的生产路径）：与 A2 腿共用
            // SigningResponses 判据。5000/4000/4030 = 确定未动账 ⇒ FAILED；
            // 5001/5003/未知码/无响应体 = 结果不明 ⇒ UNVERIFIED。
            Map<String, Object> failureEnvelope = signingFailureEnvelope(signFailure);
            Integer failureCode = SigningResponses.statusCode(failureEnvelope);
            if (SigningResponses.declaresNotExecuted(failureCode)) {
                return OnChainResult.failure(
                        "signing transfer failed (" + failureCode
                                + "; confirmed not executed by signing): " + signFailure.getMessage(), false);
            }
            return OnChainResult.executedUnverified(
                    "signing transfer outcome unknown (code=" + failureCode + "): "
                            + signFailure.getMessage()
                            + "; possible prior broadcast, manual reconciliation required", false);
        }
        if (outcome.isExecuted()) {
            return OnChainResult.success(outcome.txHash(), false);
        }
        if (outcome.isAwaitingApproval()) {
            return OnChainResult.awaitingApproval(outcome.approvalId(), false);
        }
        Integer legacyCode = outcome.statusCode();
        String legacyDetail = outcome.message() != null ? outcome.message() : "signing service returned empty result";
        if (SigningResponses.declaresNotExecuted(legacyCode)) {
            return OnChainResult.failure(legacyDetail, false);
        }
        return OnChainResult.executedUnverified(
                "legacy sign outcome indeterminate (code=" + legacyCode + "; " + legacyDetail
                        + "); not in the fail-closed not-executed vocabulary, possible prior broadcast"
                        + " or untrackable approval request, manual reconciliation required", false);
    }

    /**
     * A2 首腿（开关开启时）：登记业务凭据 → 携凭据签名，跳过 signing 侧大额审批
     * （ADR-036 §2.2，消除 wallet 与 signing 对同一笔提现的双重审批）。
     *
     * <p><b>回落语义（fail-closed 方向的取舍）</b>：</p>
     * <ul>
     *   <li>登记失败 / 降级 / 非 2000 ⇒ <b>回落 {@link #legacyFirstLeg}</b>——此刻凭据
     *       尚未被消费、无资金动作，既有审批流（signing 侧人审）完全兜底；</li>
     *   <li>携凭据签名：<b>结果不明（响应丢失 / Feign 降级 null / 抛不可解析异常）⇒
     *       EXECUTED_UNVERIFIED，绝不回落、绝不重试</b>——凭据在签名前已被 CAS 消费，
     *       上次广播可能已发生；回落重放即双花（#294/#300 同源原则）；</li>
     *   <li>携凭据签名抛 {@code FeignException} 但响应体带<b>已定义未动账码</b>
     *       （5000/4000/4030）⇒ FAILED——signing 以 HTTP 非 2xx 携信封返回
     *       业务失败（P0-2），异常体里能证明「确定未动账」才允许判失败（A2 §7.5 决策一）；</li>
     *   <li>signing 返回 5003（凭据已被消费）⇒ 同上 EXECUTED_UNVERIFIED；</li>
     *   <li>signing 返回 5001（并发执行冲突：另一路持执行权且可能正在广播）⇒
     *       EXECUTED_UNVERIFIED——5001 不属于「明确未动账」，不得当 FAILED 重放；</li>
     *   <li>signing 回落返回 2001（凭据校验未过，signing 走了既有审批）⇒
     *       AWAITING_APPROVAL，之后走 (c)-lite 复用机制，与旧行为汇合；</li>
     *   <li>其余明确失败（5xxx 预广播失败，凭据已被 signing 回退可重试）⇒ FAILED。</li>
     * </ul>
     *
     * <p>幂等：{@code businessApprovalId} = 提现 requestId（跨重试稳定）；登记侧同单号
     * 同载荷幂等返回，重试（含 resume 路径带既有 signingApprovalId 的）不会重复登记或双花。</p>
     *
     * @param fromPubkey   平台公钥 hex（executeOnChain 词表转换后的 from 参数）
     * @param toPubkeyHash 目标公钥哈希 hex（executeOnChain 词表转换后的 to 参数）；
     *                     canonicalHash / register / sign 三处必须用同一对值——
     *                     signing 按请求体字段重算哈希，登记与签名值不一致会被判载荷不匹配
     */
    private OnChainResult executeWithBusinessApproval(
            WithdrawalRequestEntity e, String fromPubkey, String toPubkeyHash) {
        String businessApprovalId = e.getRequestId();
        String payloadHash = BusinessApprovalPayloads.canonicalHash(
                fromPubkey, toPubkeyHash, e.getAmount(), businessApprovalId);
        String expiresAt = java.time.Instant.now().plus(businessApprovalTtl).toString();
        Map<String, Object> registration;
        try {
            registration = signingServiceClient.registerBusinessApproval(
                    businessApprovalId, payloadHash, e.getAmount(), e.getCurrency(),
                    fromPubkey, toPubkeyHash, expiresAt, null);
        } catch (RuntimeException registrationFailure) {
            log.warn("A2 凭据登记失败，回落既有 signing 审批流: requestId={}, error={}",
                    businessApprovalId, registrationFailure.getMessage());
            return legacyFirstLeg(e, fromPubkey, toPubkeyHash);
        }
        Integer registrationCode = registration == null
                ? null
                : SigningResponses.statusCode(registration);
        if (registrationCode == null || registrationCode != 2000) {
            log.warn("A2 凭据登记未成功（code={}），回落既有 signing 审批流: requestId={}",
                    registrationCode, businessApprovalId);
            return legacyFirstLeg(e, fromPubkey, toPubkeyHash);
        }

        try {
            SigningResponses.Outcome outcome = SigningResponses.classify(
                    signingServiceClient.signTransferWithBusinessApproval(
                            fromPubkey, toPubkeyHash, e.getAmount(), businessApprovalId));
            if (outcome.isExecuted()) {
                return OnChainResult.success(outcome.txHash(), false);
            }
            if (outcome.isAwaitingApproval()) {
                // signing 侧豁免校验未过，回落到既有审批流（2001）：与旧行为汇合
                return OnChainResult.awaitingApproval(outcome.approvalId(), false);
            }
            // FAILED 细分：与异常腿共用同一张 fail-closed 词表（declaresNotExecuted），
            // 避免两条路径对同一个 signing 响应给出不一致结论。此前只特例 null 与 5003，
            // 其余任何码（含 5001、以及 signing 未来新增的码）都落终态 FAILED——而异常腿
            // 对白名单之外的码判 UNVERIFIED，方向相反。
            Integer signCode = outcome.statusCode();
            if (SigningResponses.declaresNotExecuted(signCode)) {
                return OnChainResult.failure(
                        outcome.message() != null ? outcome.message() : "signing service returned empty result",
                        false);
            }
            String signingDetail = outcome.message();
            return OnChainResult.executedUnverified(
                    "business-approval sign outcome unknown (code=" + signCode + ")"
                            + (signingDetail == null ? "" : "; " + signingDetail)
                            + "; not in the fail-closed not-executed vocabulary, possible prior"
                            + " broadcast, manual reconciliation required", false);
        } catch (RuntimeException signFailure) {
            // 2026-10-29（A2 §7.5 决策一，P0-2 配套）：signing 把业务失败以 HTTP 非 2xx
            // 携 JSON 信封返回（BIZ_FAIL 5000 / BIZ_BAD_REQUEST 4000 / BIZ_FORBIDDEN 4030），
            // Feign 因此抛 FeignException 而不是返回信封——原实现一律按
            // 「结果不明」处理，使「明确未动账」的 FAILED 分支在这条路径上不可达。
            // 现从异常响应体解析 statusCode：已定义未动账码 ⇒ FAILED；其余（5003 /
            // 5001 / 未知码 / 无响应体 / 非 Feign 异常）保持 EXECUTED_UNVERIFIED，
            // fail-closed 绝不回落重试（凭据可能已被消费并广播）。
            // 5001（并发执行冲突）当前仅由 sign-approved 路径产生，A2 携凭据端点不产，
            // 但谓词按 fail-closed 词表对其返回 false：另一路持执行权且可能正在广播，
            // 不得按「确定未动账」处理。
            Integer signStatusCode = signingFailureStatusCode(signFailure);
            if (SigningResponses.declaresNotExecuted(signStatusCode)) {
                log.warn("A2 携凭据签名明确失败（code={}，确定未动账，signing 侧已回退凭据）: "
                                + "requestId={}, error={}",
                        signStatusCode, businessApprovalId, signFailure.getMessage());
                return OnChainResult.failure(
                        "business-approval sign failed (" + signStatusCode
                                + "; confirmed not executed by signing): " + signFailure.getMessage(), false);
            }
            // 请求已发出但结果不明：凭据可能已被消费并广播 ⇒ 绝不回落重试
            log.error("A2 携凭据签名结果不明（可能已广播，需人工核对）: requestId={}, code={}, error={}",
                    businessApprovalId, signStatusCode, signFailure.getMessage());
            return OnChainResult.executedUnverified(
                    "business-approval sign attempt outcome unknown (" + signFailure.getMessage()
                    + "); possible prior broadcast, manual reconciliation required", false);
        }
    }

    /**
     * 从签名调用异常中提取响应体 statusCode（A2 §7.5 决策一，P0-2 配套）。
     *
     * <p>signing 以 HTTP 非 2xx 携带 JSON 信封返回业务失败，Feign 将其转为
     * {@code FeignException} 并保留响应体；本方法把信封里的 statusCode 抠出来
     * 供三态映射。返回 null 表示无响应体或不可解析（熔断器打开、连接超时、
     * 响应体非 JSON、非 Feign 异常）——调用方必须按「结果不明」处理，
     * 不得据此判 FAILED（fail-closed）。</p>
     *
     * @param failure 签名调用抛出的异常
     * @return 响应体信封中的 statusCode；null 表示不可解析
     */
    private static Integer signingFailureStatusCode(Throwable failure) {
        return SigningResponses.statusCode(signingFailureEnvelope(failure));
    }

    /** 从 FeignException 响应体解析业务信封；无响应体/非 Feign 异常/非法 JSON 返回 null。 */
    private static Map<String, Object> signingFailureEnvelope(Throwable failure) {
        if (!(failure instanceof feign.FeignException)) {
            return null;
        }
        byte[] body = ((feign.FeignException) failure).content();
        return body == null ? null
                : SigningResponses.envelope(new String(body, java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 重试路径：复用既有 signing 审批推进整笔提现（(c)-lite 核心不变式）。
     *
     * <p>按 signing 侧审批状态分派：</p>
     * <ul>
     *   <li>{@code PENDING/EXECUTING} → 保持 AWAITING_APPROVAL（**不新建审批单**）</li>
     *   <li>{@code APPROVED} → 调 sign-approved 执行，按响应再分派；
     *       <b>防双花</b>（V7，打捞自 #280）：若实体上已记录一次执行尝试
     *       （{@code signingExecutionAttemptedAt} 非空），说明上次可能已广播只是响应丢失
     *       （signing 审批会因 TTL 超时从 {@code EXECUTING} 回退到 {@code APPROVED}），
     *       此时**不得重试**，判 {@code EXECUTED_UNVERIFIED} 交人工核对；
     *       仅当 signing 明确告知「本次未动账」（5000）时才清空标记允许下次重试；
     *       5001 是并发冲突、另一路可能正在广播，整体属结果不明，保留标记</li>
     *   <li>{@code EXECUTED} → EXECUTED_UNVERIFIED（signing 已执行但本地无哈希 = 可能已动账，
     *       不得判 FAILED / 不得自动重放）</li>
     *   <li>{@code REJECTED/EXPIRED} → FAILED（signing 显式确认未动账，可安全判失败）</li>
     *   <li>{@code null}/畸形信封/未知状态（含 404、fallback 降级）→ AWAITING_APPROVAL：
     *       无法证明未动账，不得判 FAILED；只有显式 REJECTED/EXPIRED 才是安全终态。</li>
     * </ul>
     *
     * <p><b>fail-safe</b>：查状态/执行抛 {@link RuntimeException}（Feign 非 2xx、编解码错误
     * 等，fallback 未覆盖）时结果不明——按「继续等待」处理，不判 FAILED，以免把一笔
     * 本可继续等待或实际已动的提现判死。代价是若 approvalId 永久不可达，这笔会长期停在
     * AWAITING_APPROVAL，需人工巡检发现（故此处用 ERROR 级别留痕）。</p>
     */
    private OnChainResult resumeSigningApproval(WithdrawalRequestEntity entity, String signingApprovalId) {
        Map<String, Object> statusResponse;
        try {
            statusResponse = signingServiceClient.getApprovalStatus(signingApprovalId);
        } catch (RuntimeException e) {
            // 查询失败不代表钱动了（与 R1 同源：未知不能当确定）。
            // 注意代价：本分支返回 awaitingApproval ⇒ 提现停在 APPROVED，而 expired 兜底
            // 依赖成功读到响应，查询一直失败时永远读不到 ⇒ 需人工巡检，故记 ERROR。
            log.error("getApprovalStatus threw; withdrawal will stay APPROVED and the TTL fallback"
                            + " cannot apply on this path (manual inspection required):"
                            + " signingApprovalId={}, error={}",
                    signingApprovalId, e.getMessage());
            return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                    "signing approval status query failed (TTL fallback not applicable): "
                            + e.getMessage(),
                    false, signingApprovalId);
        }
        String status = SigningResponses.approvalStatus(statusResponse);
        if (status == null) {
            // 只有显式 REJECTED/EXPIRED 才能证明「未动账」。null 既可能是 200 空体、
            // 畸形信封，也可能是 fallback 的「状态未知」；不能当成 404/不存在判 FAILED，
            // 否则一笔可能已 EXECUTED 的提现会被标成可重提。
            log.error("signing approval status unknown (null envelope or missing data.status);"
                            + " keeping AWAITING_APPROVAL: signingApprovalId={}", signingApprovalId);
            return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                    "signing approval status unknown (null envelope or missing data.status);"
                            + " not treated as not-found; manual reconciliation required",
                    false, signingApprovalId);
        }
        switch (status) {
            case "PENDING":
            case "EXECUTING":
                return OnChainResult.awaitingApproval(signingApprovalId, false);
            case "APPROVED": {
                LocalDateTime attemptedAt = LocalDateTime.now();
                // 先原子登记“已发起执行”：REQUIRES_NEW 在独立本地事务中提交，
                // 阶段3 失败/本地回滚不会撤销它。生产路径在阶段2 异步线程执行，
                // 该线程无 Seata XID ⇒ 全局回滚也不会 undo；若未来改为同步执行，
                // 必须重新确认 XID 未绑定，否则 marker 可能成为全局分支被回滚。
                // 未抢到标记说明另一执行者已在途或已广播。
                int attemptClaimed = withdrawalRequestRepository
                        .claimSigningExecutionAttempt(entity.getRequestId(), attemptedAt,
                                WithdrawalRequest.WithdrawalStatus.EXECUTING);
                if (attemptClaimed != 1) {
                    return OnChainResult.executedUnverified(
                            "signing execution attempt could not be claimed (already attempted or"
                                    + " request not found); manual reconciliation required", false);
                }
                entity.setSigningExecutionAttemptedAt(attemptedAt);

                // marker 已抢到且审批状态明确为 APPROVED ⇒ executeApproved 尚未调用，
                // 此刻做币种/HOT 预检是安全的；拒绝时保持 AWAITING_APPROVAL（不能落
                // FAILED：signing 审批仍然 OPEN，之后仍可能被外部执行）。
                String debitability = debitabilityFailure(entity);
                if (debitability != null) {
                    int persisted = withdrawalRequestRepository.persistAwaitingAfterResumePrecheck(
                            entity.getRequestId(), signingApprovalId,
                            WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                            WithdrawalRequest.WithdrawalStatus.EXECUTING,
                            LocalDateTime.now());
                    if (persisted != 1) {
                        log.error("HOT/currency precheck rejected executeApproved, but AWAITING"
                                        + " could not be persisted: requestId={}, approvalId={}, reason={}",
                                entity.getRequestId(), signingApprovalId, debitability);
                        return OnChainResult.executedUnverified(
                                "executeApproved not started (" + debitability
                                        + ") but AWAITING state could not be persisted;"
                                        + " manual reconciliation required", false);
                    }
                    entity.setSigningApprovalId(signingApprovalId);
                    entity.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
                    entity.setSigningExecutionAttemptedAt(null);
                    log.error("executeApproved aborted before signing (fail-closed):"
                                    + " signingApprovalId={}, reason={}",
                            signingApprovalId, debitability);
                    return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                            "executeApproved not started: " + debitability
                                    + "; signing approval remains APPROVED", false, signingApprovalId);
                }

                Map<String, Object> executionResponse;
                SigningResponses.Outcome outcome;
                try {
                    executionResponse = signingServiceClient.executeApproved(signingApprovalId);
                    outcome = SigningResponses.classify(executionResponse);
                } catch (RuntimeException e) {
                    // signing 以 HTTP 非 2xx + JSON 信封返回业务失败（Feign 转成异常）：
                    // 仅当信封显式带「审批未通过且当前状态确为非执行态」时清 marker；
                    // 5001/EXECUTING/EXECUTED/无 status/连接超时都属结果不明。
                    if (isDefinitelyNotExecutedExecutionFailure(e)) {
                        clearSigningAttemptMarker(entity);
                        log.warn("executeApproved 明确失败（5000 + 非执行态，清 marker）:"
                                        + " signingApprovalId={}, error={}",
                                signingApprovalId, e.getMessage());
                        return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                                "executeApproved not completed (5000; confirmed not executed): "
                                        + e.getMessage(), false, signingApprovalId);
                    }
                    // 其余异常（5001/EXECUTING/未知码/无响应体/连接超时）：执行请求可能
                    // 已发出，结果不明 ⇒ 必须落 EXECUTED_UNVERIFIED，不能冒泡到三阶段模板
                    // 的 catch 被记成「确定没出」的 FAILED。
                    log.error("executeApproved threw: signingApprovalId={}, error={}",
                            signingApprovalId, e.getMessage(), e);
                    return OnChainResult.executedUnverified(
                            "executeApproved threw: " + e.getMessage()
                                    + "; manual reconciliation required", false);
                }
                if (outcome.isExecuted()) {
                    return OnChainResult.success(outcome.txHash(), false);
                }
                if (isDefinitelyNotExecutedExecution(executionResponse)) {
                    // 签名服务对任何非 APPROVED 状态都可能返回 5000（含 EXECUTING/EXECUTED），
                    // MPC TIMEOUT 也会映射成 5000。只有信封显式 status ∈
                    // PENDING/REJECTED/EXPIRED 才能确认本次没有执行并清 marker；
                    // EXECUTING/EXECUTED/缺 status 一律保留 marker 交人工。
                    clearSigningAttemptMarker(entity);
                    return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                            "executeApproved not completed: " + outcome.message(),
                            false, signingApprovalId);
                }
                // 结果不明（网络失败 / 2000 但 data 缺失）：保留 attempted 标记，
                // 不写回可安全重试语义（否则下次会被当成「可安全重试」而二次放款）。
                return OnChainResult.executedUnverified(
                        "executeApproved outcome unknown: " + outcome.message(), false);
            }
            case "EXECUTED":
                return OnChainResult.executedUnverified(
                        "signing approval already EXECUTED but no local txHash: " + signingApprovalId, false);
            case "REJECTED":
            case "EXPIRED":
                return OnChainResult.failure(
                        "signing approval " + status.toLowerCase(java.util.Locale.ROOT)
                                + ": " + signingApprovalId, false);
            default:
                // 未来/未知状态不能当「确定未执行」；只有显式 REJECTED/EXPIRED 才可判死。
                log.error("signing approval returned unknown status '{}'; keeping AWAITING_APPROVAL:"
                        + " signingApprovalId={}", status, signingApprovalId);
                return new OnChainResult(null, OnChainResult.Status.AWAITING_APPROVAL,
                        "signing approval status unknown: " + status
                                + "; not treated as not-executed; manual reconciliation required",
                        false, signingApprovalId);
        }
    }

    /**
     * `executeApproved` 的信封是否明确表示「本次调用没有执行，且审批当前不在执行态」。
     *
     * <p>不能只看 5000：signing 的 sign-approved 端点对任何非 APPROVED 状态（包括
     * EXECUTING / EXECUTED）都返回顶层 {@code statusCode=5000} + {@code status}；
     * MPC TIMEOUT 还会被映射成 504+5000 且没有 status。只有信封显式带顶层 status ∈
     * {PENDING, REJECTED, EXPIRED} 才能确认没有执行并安全清 marker；
     * EXECUTING/EXECUTED/缺 status 一律按结果不明处理，保留 marker。</p>
     */
    private static boolean isDefinitelyNotExecutedExecution(Map<String, Object> response) {
        if (response == null
                || !Integer.valueOf(SigningResponses.STATUS_BUSINESS_FAIL)
                        .equals(SigningResponses.statusCode(response))) {
            return false;
        }
        Object rawStatus = response.get("status");
        if (rawStatus == null) {
            return false;
        }
        String approvalState = rawStatus.toString().trim().toUpperCase(java.util.Locale.ROOT);
        return "PENDING".equals(approvalState)
                || "REJECTED".equals(approvalState)
                || "EXPIRED".equals(approvalState);
    }

    /**
     * catch 路径的 5000/4000/4030 判定：signing 的 `failResponse` 用 HTTP 4xx/5xx
     * 携业务信封返回预广播失败（no signing key / pubkey mismatch / nonce / tx build /
     * authorization），
     * body 只有 statusCode/message/data，没有顶层 status；此时审批已由 signing
     * `revertExecuting` 回 APPROVED，可清 marker。404（审批已不存在）、409/504
     * （MPC 超时，执行点可能在广播之后）与网络异常一律保留。
     *
     * <p>若信封显式带 status=EXECUTING/EXECUTED，即使 HTTP 状态码在安全集合内也保留。</p>
     */
    private static boolean isDefinitelyNotExecutedExecutionFailure(Throwable failure) {
        Map<String, Object> envelope = signingFailureEnvelope(failure);
        Integer code = SigningResponses.statusCode(envelope);
        if (code == null || !SigningResponses.declaresNotExecuted(code)) {
            return false;
        }
        if (!(failure instanceof feign.FeignException feignFailure)) {
            return false;
        }
        int httpStatus = feignFailure.status();
        if (httpStatus != 400 && httpStatus != 403 && httpStatus != 500
                && httpStatus != 502 && httpStatus != 503) {
            return false;
        }
        Object rawStatus = envelope == null ? null : envelope.get("status");
        if (rawStatus != null) {
            String approvalState = rawStatus.toString().trim()
                    .toUpperCase(java.util.Locale.ROOT);
            if ("EXECUTING".equals(approvalState) || "EXECUTED".equals(approvalState)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 定向持久化执行结果列（status / txHash / approvalId / reason / executedAt）。
     *
     * <p>不使用整实体 {@code save()}：Hibernate merge 是全字段覆盖，会把阶段2
     * 异步线程刚提交的 {@code signingExecutionAttemptedAt} 覆盖回 NULL。JPQL 批量
     * UPDATE 只写结果列，marker 由 claim/clear 独立维护。</p>
     *
     * <p><b>状态守卫</b>：只允许在行仍是本次抢占的 {@code EXECUTING} 时写回。
     * stale 恢复可能已把行退回 APPROVED/AWAITING，重试执行也可能已成功落
     * EXECUTED；此时命中 0 行必须告警而不是覆盖（否则会把已广播结果降级）。
     * 抛错会把「本次结果未落库」暴露给调用方；行状态保留为他人推进后的值。</p>
     */
    private void persistExecutionOutcome(WithdrawalRequestEntity e, String requestId) {
        int updated = withdrawalRequestRepository.updateExecutionOutcome(
                requestId, e.getStatus(), e.getChainTxHash(), e.getSigningApprovalId(),
                e.getRejectionReason(), e.getExecutedAt(), LocalDateTime.now(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING);
        if (updated != 1) {
            throw new IllegalStateException(
                    "withdrawal execution outcome not persisted: row is missing or no longer"
                            + " EXECUTING (recovered/concurrently advanced); refusing to overwrite: "
                            + requestId);
        }
    }

    /**
     * 阶段2 是否已把 AWAITING+approvalId+marker 清空原子提交（首腿 2001 路径）。
     *
     * <p>必须在 {@code applyExecutionOutcome} 改内存状态之前判断：首腿 2001 在
     * {@code executeOnChain} 内已设置 AWAITING/approvalId/清 marker；阶段3 若再写
     * 一次，会与并发 resume 线程的 EXECUTED/UNVERIFIED 终态竞争。</p>
     */
    private static boolean alreadyPersistedAwaiting(WithdrawalRequestEntity e, OnChainResult result) {
        return result.isAwaitingApproval()
                && e.getStatus() == WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL
                && e.getSigningApprovalId() != null
                && !e.getSigningApprovalId().isBlank()
                && e.getSigningExecutionAttemptedAt() == null;
    }

    /**
     * 真正发起签名调用之前的 fail-closed 预检：币种必须是托管账本支持的资产，
     * 且 HOT 余额足够。
     *
     * <p><b>只返回原因，不落库</b>。调用点必须在确认「本请求没有任何可能已广播的
     * 签名尝试」之后使用：首腿要等 {@code claimSigningExecutionAttempt} 成功；
     * resume 路径要等审批状态明确为 APPROVED 且执行 marker 抢占成功。否则会把
     * 已由 signing 侧执行的提现误判成 FAILED，人工重提即二次出款。</p>
     *
     * @return null 表示可以发起签名；非 null 为拒绝原因
     */
    private String debitabilityFailure(WithdrawalRequestEntity entity) {
        if (withdrawalDebitService == null) {
            return null; // 手工构造的纯单测未注入扣账服务
        }
        if (!withdrawalDebitService.isSupportedCurrency(entity.getCurrency())) {
            return "unsupported custody asset: " + entity.getCurrency()
                    + " (custody ledger supports only the configured asset)";
        }
        BigDecimal requiredHot = entity.getAmount().add(TxUtils.transferFeeNex());
        if (!withdrawalDebitService.hasSufficientHot(requiredHot)) {
            return "insufficient custody hot balance (payout + chain fee): need=" + requiredHot
                    + ", have=" + withdrawalDebitService.getHotBalance();
        }
        return null;
    }

    /**
     * 提现已进入 EXECUTED / EXECUTED_UNVERIFIED 后扣减托管 HOT（幂等）。
     *
     * <p>在阶段3状态事务<b>提交之后</b>调用；扣账服务自身以 REQUIRES_NEW 独立事务
     * 执行。扣账异常/余额不足不会回滚阶段3已提交的状态：余额不足留 PENDING 由重试
     * 任务补做，其他异常记录 CRITICAL + 审计，交人工核对。</p>
     *
     * <p><b>提交语义（2026-12-06）</b>：提现执行链已无分布式/外层事务，阶段3状态与
     * 本扣账都是独立本地提交；后续任何异常都不会撤销它们。额度不足由定时重试补做。
     * 详见 docs/money-outlet-boundary.md §3.2。</p>
     */
    private void debitExecutedWithdrawal(WithdrawalRequestEntity e, String approvalId) {
        if (withdrawalDebitService == null || e == null) {
            // Spring 上下文由 @PostConstruct 强制装配；null 仅出现在手工构造的纯单测。
            return;
        }
        if (e.getStatus() != WithdrawalRequest.WithdrawalStatus.EXECUTED
                && e.getStatus() != WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED) {
            return;
        }
        try {
            String result = withdrawalDebitService.recordAndDebit(
                    e.getRequestId(), e.getAmount(), e.getCurrency());
            if (org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity.STATUS_PENDING.equals(result)) {
                log.error("CRITICAL: withdrawal {} is {} but HOT debit remains PENDING (insufficient balance)",
                        approvalId, e.getStatus());
                audit("WITHDRAWAL_DEBIT_PENDING", e, "insufficient custody hot balance");
            } else {
                audit("WITHDRAWAL_HOT_DEBITED", e, "hot debit applied");
            }
        } catch (RuntimeException ex) {
            log.error("CRITICAL: withdrawal {} is {} but HOT debit failed; manual reconciliation required",
                    approvalId, e.getStatus(), ex);
            audit("WITHDRAWAL_DEBIT_FAILED", e, "error=" + ex.getMessage());
        }
    }

    /**
     * 阶段3：按四态结果落库 + 审计。
     *
     * <p>不变式：AWAITING_APPROVAL 与 EXECUTED_UNVERIFIED 都是**非终态语义**（前者未动账、后者可能已动账），
     * 必须留痕并保持可重入/可核对，不得被压成 FAILED。</p>
     */
    private void applyExecutionOutcome(WithdrawalRequestEntity e, OnChainResult result, String requestId) {
        if (result.isSuccess()) {
            e.setChainTxHash(result.getTxHash());
            e.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED);
            e.setExecutedAt(LocalDateTime.now());
            log.info("Withdrawal executed via signing-service: requestId={}, txHash={}",
                    requestId, result.getTxHash());
            return;
        }
        if (result.isAwaitingApproval()) {
            e.setSigningApprovalId(result.getApprovalId());
            e.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
            e.setRejectionReason(null);
            log.warn("Withdrawal awaiting signing approval: requestId={}, signingApprovalId={}",
                    requestId, result.getApprovalId());
            return;
        }
        if (result.isExecutedUnverified()) {
            e.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED);
            e.setRejectionReason(result.getError());
            log.error("Withdrawal UNVERIFIED (possible on-chain effect, manual check required): requestId={}, reason={}",
                    requestId, result.getError());
            return;
        }
        e.setStatus(WithdrawalRequest.WithdrawalStatus.FAILED);
        e.setRejectionReason(result.getError());
        log.error("Withdrawal execution failed: requestId={}, reason={}", requestId, result.getError());
    }

    /**
     * 在阶段3/内联状态事务提交之后写执行审计。
     *
     * <p>审计写入（{@code WalletAuditService} → repository）在 Spring Data 默认事务下会
     * 加入调用方事务；若在阶段3 lambda 内写，审计表故障会把阶段3标成 rollback-only，
     * 连已上链的 EXECUTED + txHash 一起回滚。审计因此统一移到事务提交之后。</p>
     */
    private void auditExecutionOutcome(WithdrawalRequestEntity e) {
        if (e == null || e.getStatus() == null) {
            return;
        }
        switch (e.getStatus()) {
            case EXECUTED -> audit("WITHDRAWAL_EXECUTED", e, "txHash=" + e.getChainTxHash());
            case AWAITING_APPROVAL -> audit("WITHDRAWAL_AWAITING_SIGNING_APPROVAL", e,
                    "signingApprovalId=" + e.getSigningApprovalId());
            case EXECUTED_UNVERIFIED -> audit("WITHDRAWAL_UNVERIFIED", e,
                    "error=" + e.getRejectionReason()
                            + "; signingExecutionAttemptedAt=" + e.getSigningExecutionAttemptedAt()
                            + "; signingApprovalId=" + e.getSigningApprovalId());
            case FAILED -> audit("WITHDRAWAL_FAILED", e, "error=" + e.getRejectionReason());
            default -> {
                // PENDING/APPROVED/REJECTED 等非执行结果不在这里写
            }
        }
    }

    /**
     * Query a withdrawal request by ID（含审批人列表）。
     *
     * <p>Phase 4 任务 #72 改造：从内存 {@code requests.get} 改为
     * {@link WithdrawalRequestRepository#findByRequestId} + 加载审批人列表
     * + {@link WithdrawalRequestMapper#toDto} 转换。</p>
     *
     * @param requestId request ID
     * @return the request (含 approvers)，或 null if not found
     */
    public WithdrawalRequest getRequest(String requestId) {
        if (requestId == null) {
            return null;
        }
        return withdrawalRequestRepository.findByRequestId(requestId)
                .map(entity -> WithdrawalRequestMapper.toDto(
                        entity, withdrawalApproverRepository.findByRequestId(requestId)))
                .orElse(null);
    }

    /**
     * 列出所有待审批（PENDING）的提现请求，按创建时间倒序排列。
     *
     * <p>Phase 4 任务 #72 新增（设计文档 §4.4.3）：供管理后台待审批列表展示，
     * 命中索引 {@code idx_status (status)}，逐个加载审批人列表后转换为 DTO。</p>
     *
     * @return PENDING 状态的提现请求列表（最新优先），不含审批人列表时返回空列表
     */
    @Override
    public List<WithdrawalRequest> listPending() {
        List<WithdrawalRequestEntity> entities = withdrawalRequestRepository
                .findByStatusOrderByCreatedAtDesc(WithdrawalRequest.WithdrawalStatus.PENDING);
        return entities.stream()
                .map(entity -> WithdrawalRequestMapper.toDto(
                        entity, withdrawalApproverRepository.findByRequestId(entity.getRequestId())))
                .collect(Collectors.toList());
    }

    /**
     * 人工核对 {@code EXECUTED_UNVERIFIED}（可能已动账）并落最终结论。
     *
     * <p>该状态是刻意保留的非终态：签名/广播超时无法证明「没出账」，若压成 FAILED
     * 会让运营重提一笔，与可能已上链的那笔构成二次出款。因此只允许人工带证据裁决：</p>
     * <ul>
     *   <li>{@code executed=true} → {@code EXECUTED}，必须提供 {@code txHash}（核对凭据）；</li>
     *   <li>{@code executed=false} → {@code FAILED}，必须提供 {@code note}（判定未出账的依据）。</li>
     * </ul>
     *
     * <p>流转用条件 UPDATE 抢占（{@code EXECUTED_UNVERIFIED → 目标态}），并发/重复核对
     * 只有一个能成功，其余直接拒绝，避免同一条记录被两次裁决。</p>
     *
     * <p>失败语义细分为两类（2026-12-17）：单号不存在抛
     * {@link WithdrawalNotFoundException} → HTTP 404，表示调用方拿错了 ID；
     * 单号存在但状态不是 {@code EXECUTED_UNVERIFIED} 抛
     * {@link WithdrawalStateException} → HTTP 409，表示记录已被别人裁决或尚未执行，
     * 应刷新列表而不是重试同一请求。</p>
     */
    @Override
    @Transactional
    public WithdrawalRequest reconcileUnverified(String approvalId, boolean executed,
                                                 String txHash, String note, String operatorId) {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId is required");
        }
        if (executed && (txHash == null || txHash.isBlank())) {
            throw new IllegalArgumentException("确认已出账必须提供链上交易哈希（txHash）");
        }
        if (!executed && (note == null || note.isBlank())) {
            throw new IllegalArgumentException("确认未出账必须填写核对说明（note）");
        }

        WithdrawalRequest.WithdrawalStatus target = executed
                ? WithdrawalRequest.WithdrawalStatus.EXECUTED
                : WithdrawalRequest.WithdrawalStatus.FAILED;
        int claimed = withdrawalRequestRepository.compareAndSetStatus(
                approvalId, WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, target,
                LocalDateTime.now());
        if (claimed != 1) {
            // 条件 UPDATE 命中 0 行有两种原因，必须分开报：
            // 单号根本不存在（404，调用方拿错 ID）vs 状态已变（409，别人已裁决/仍是 PENDING）。
            // 此前两者都是 status=null 的 409，运营无法判断该「核对单号」还是「刷新列表」。
            WithdrawalRequestEntity existing = withdrawalRequestRepository
                    .findByRequestId(approvalId)
                    .orElse(null);
            if (existing == null) {
                throw new WithdrawalNotFoundException("withdrawal request not found: " + approvalId);
            }
            throw new WithdrawalStateException(
                    "withdrawal is not reconcilable (only EXECUTED_UNVERIFIED): status="
                            + existing.getStatus());
        }

        WithdrawalRequestEntity entity = withdrawalRequestRepository.findByRequestId(approvalId)
                .orElseThrow(() -> new WithdrawalNotFoundException(
                        "withdrawal request not found: " + approvalId));
        if (executed) {
            entity.setChainTxHash(txHash.trim());
            entity.setExecutedAt(LocalDateTime.now());
            // 核对通过：原「结果不明」的失败原因不再成立，历史仍留在 WITHDRAWAL_UNVERIFIED 审计里
            entity.setRejectionReason(null);
        } else {
            entity.setRejectionReason(note);
        }
        withdrawalRequestRepository.save(entity);
        audit(executed ? "WITHDRAWAL_RECONCILED_EXECUTED" : "WITHDRAWAL_RECONCILED_FAILED", entity,
                "operator=" + operatorId + ", note=" + (note == null ? "" : note));
        log.info("Withdrawal manually reconciled: requestId={}, outcome={}, operator={}",
                approvalId, executed ? "EXECUTED" : "FAILED", operatorId);

        return WithdrawalRequestMapper.toDto(entity,
                withdrawalApproverRepository.findByRequestId(approvalId));
    }

    /**
     * 列出待人工核对（{@code EXECUTED_UNVERIFIED}）的提现请求，最新优先。
     */
    @Override
    public List<WithdrawalRequest> listUnverified() {
        List<WithdrawalRequestEntity> entities = withdrawalRequestRepository
                .findByStatusOrderByCreatedAtDesc(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED);
        return entities.stream()
                .map(entity -> WithdrawalRequestMapper.toDto(
                        entity, withdrawalApproverRepository.findByRequestId(entity.getRequestId())))
                .collect(Collectors.toList());
    }

    /**
     * 列出控制台动作队列：PENDING、APPROVED、AWAITING_APPROVAL、EXECUTING，最新优先。
     *
     * <p>只查 {@code /withdrawal/pending} 会在批准后立刻从列表消失，导致 UI 找不到
     * 执行入口；动作队列把这些中间态一并暴露出来，供控制台只读展示。</p>
     */
    @Override
    public List<WithdrawalRequest> listActionable() {
        List<WithdrawalRequestEntity> entities = withdrawalRequestRepository
                .findByStatusInOrderByCreatedAtDesc(List.of(
                        WithdrawalRequest.WithdrawalStatus.PENDING,
                        WithdrawalRequest.WithdrawalStatus.APPROVED,
                        WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                        WithdrawalRequest.WithdrawalStatus.EXECUTING));
        return entities.stream()
                .map(entity -> WithdrawalRequestMapper.toDto(
                        entity, withdrawalApproverRepository.findByRequestId(entity.getRequestId())))
                .collect(Collectors.toList());
    }

    /** 写审计（旁路：WalletAuditService 自身已吞异常，这里再兜一层，确保主流程不受影响）。 */
    private void audit(String action, WithdrawalRequestEntity entity, String detail) {
        if (walletAuditService == null || entity == null) {
            return;
        }
        try {
            walletAuditService.record(action, entity.getRequestId(), entity.getToAddress(),
                    entity.getAmount(), entity.getCurrency(), detail);
        } catch (RuntimeException ignored) {
            // 审计绝不影响资金流程
        }
    }
}
