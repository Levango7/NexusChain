package org.nexus.walletsvc.controller;

import org.nexus.sdk.wallet.WalletTier;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalAnomalyReportService;
import org.nexus.walletsvc.approval.WithdrawalApprovalService;
import org.nexus.walletsvc.config.SecurityRoles;
import org.nexus.walletsvc.custody.CustodyService;
import org.nexus.walletsvc.custody.CustodySweepService;
import org.nexus.walletsvc.whitelist.AddressWhitelistService;
import org.nexus.walletsvc.whitelist.WhitelistEntry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 钱包管理服务控制器。
 *
 * <p>承载原 exchange-wallet 的 wallet/ 子包对外端点，包括：
 * <ul>
 *   <li>{@code GET /api/v1/wallet/health}：钱包服务健康检查</li>
 *   <li>{@code GET /api/v1/wallet/whitelist/check}：地址白名单查询</li>
 *   <li>{@code POST /api/v1/wallet/whitelist/add}：加入白名单</li>
 *   <li>{@code POST /api/v1/wallet/whitelist/remove}：移出白名单</li>
 *   <li>{@code GET /api/v1/wallet/whitelist}：按商户列出白名单</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/request}：发起提现申请</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/approve}：审批提现</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/reject}：拒绝提现</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/execute}：执行已审批提现</li>
 *   <li>{@code GET /api/v1/wallet/withdrawal/pending}：列出待审批提现</li>
 *   <li>{@code GET /api/v1/wallet/withdrawal/unverified}：列出待人工核对的提现</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/reconcile}：人工核对裁决（EXECUTED/FAILED）</li>
 *   <li>{@code GET /api/v1/wallet/withdrawal/anomalies}：提现异常只读报告（对账索引）</li>
 *   <li>{@code GET /api/v1/wallet/custody/balance}：托管余额查询</li>
 *   <li>{@code POST /api/v1/wallet/custody/sweep}：手工 HOT→COLD 归集（幂等）</li>
 *   <li>{@code GET /api/v1/wallet/custody/sweep/{requestId}}：归集状态</li>
 *   <li>{@code GET /api/v1/wallet/custody/sweeps/anomalies}：需人工核对的归集</li>
 *   <li>{@code POST /api/v1/wallet/custody/rebalance}：触发再平衡</li>
 * </ul></p>
 *
 * <p>迁移历史：原 exchange-wallet 的钱包管理端点分散在 NodeController（链节点 RPC）
 * 与 WalletController（钱包工具）中。Phase 2 微服务化后统一收敛到本控制器。
 * NodeController（链节点 RPC）已迁入 signing-service（签名广播必需）。</p>
 */
@RestController
@RequestMapping("/api/v1/wallet")
public class WalletController {

    @Autowired
    private WithdrawalApprovalService withdrawalApprovalService;

    @Autowired
    private CustodyService custodyService;

    @Autowired
    private CustodySweepService custodySweepService;

    @Autowired
    private AddressWhitelistService addressWhitelistService;

    @Autowired
    private WithdrawalAnomalyReportService withdrawalAnomalyReportService;

    /**
     * 钱包管理服务健康检查端点。
     *
     * @return 服务状态信息
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> status = new HashMap<>();
        status.put("service", "nexus-wallet-service");
        status.put("status", "UP");
        return status;
    }

    // === 地址白名单 ===

    /**
     * 地址白名单查询端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_OPERATOR} 鉴权。
     * 白名单查询属于运维只读操作，不应公开访问。</p>
     *
     * @param address 钱包地址
     * @return 是否加白 + 是否处于首次提币延迟期
     */
    @PreAuthorize("hasRole('" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/whitelist/check")
    public Map<String, Object> checkWhitelist(@RequestParam("address") String address) {
        Map<String, Object> result = new HashMap<>();
        result.put("address", address);
        result.put("whitelisted", addressWhitelistService.isWhitelisted(address));
        result.put("firstTimeDelay", addressWhitelistService.checkFirstTimeWithdrawal(address));
        return result;
    }

    /**
     * 加入白名单端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_ADMIN} 鉴权。
     * 白名单管理（增删）属于高权限管理操作，仅 ADMIN 角色可执行，
     * 防止运维人员误操作或被钓鱼后向白名单注入恶意地址。</p>
     *
     * @param address    钱包地址
     * @param label      地址标签
     * @param merchantId 商户 ID
     * @return 创建的白名单条目
     */
    /**
     * 按商户列出当前生效的白名单条目。
     *
     * <p>补端点（2026-10-24）：原实现只有 check / add / remove，<b>没有列表查询</b>——
     * 运维无法在系统内核对"这个商户到底放行了哪些地址"，只能逐条 check 或翻库。
     * 服务层 {@code DefaultAddressWhitelistService.listByMerchant} 早已实现，
     * 本端点只是把它暴露出来，不新增业务逻辑。</p>
     *
     * <p>SECURITY：{@code ADMIN} 管理白名单、{@code OPERATOR} 只读核对，两者都需可见。</p>
     *
     * @param merchantId 商户 ID
     * @return 该商户生效中的白名单条目
     */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/whitelist")
    public List<WhitelistEntry> listWhitelist(@RequestParam("merchantId") String merchantId) {
        return addressWhitelistService.listByMerchant(merchantId);
    }

    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/whitelist/add")
    public WhitelistEntry addWhitelist(@RequestParam("address") String address,
                                       @RequestParam(value = "label", required = false) String label,
                                       @RequestParam("merchantId") String merchantId) {
        return addressWhitelistService.addWhitelist(address, label, merchantId);
    }

    /**
     * 移出白名单端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_ADMIN} 鉴权。
     * 白名单管理（增删）属于高权限管理操作，仅 ADMIN 角色可执行。</p>
     *
     * @param address 钱包地址
     * @return 操作结果
     */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/whitelist/remove")
    public Map<String, Object> removeWhitelist(@RequestParam("address") String address) {
        addressWhitelistService.removeWhitelist(address);
        Map<String, Object> result = new HashMap<>();
        result.put("address", address);
        result.put("removed", true);
        return result;
    }

    // === 提现审批 ===

    /**
     * 发起提现申请端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_OPERATOR} 鉴权。
     * 提现申请属于运维操作，需认证后执行。</p>
     *
     * @param to       目标钱包地址
     * @param amount   提现金额
     * @param currency 币种
     * @return 提现申请
     */
    @PreAuthorize("hasRole('" + SecurityRoles.OPERATOR + "')")
    @PostMapping("/withdrawal/request")
    public WithdrawalRequest requestWithdrawal(@RequestParam("to") String to,
                                               @RequestParam("amount") BigDecimal amount,
                                               @RequestParam("currency") String currency) {
        return withdrawalApprovalService.requestWithdrawal(to, amount, currency);
    }

    /**
     * 审批提现端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_APPROVER} 鉴权，
     * 且 {@code approverId} 不再从请求参数获取（避免审批人自报身份的安全风险），
     * 改从 {@link SecurityContextHolder} 认证上下文获取 JWT subject 作为审批人 ID。
     * 这样审批人身份由网关签发的 JWT 强制保证，无法被调用方伪造。</p>
     *
     * @param approvalId 提现申请 ID
     * @return 更新后的提现申请
     */
    @PreAuthorize("hasRole('" + SecurityRoles.APPROVER + "')")
    @PostMapping("/withdrawal/approve")
    public WithdrawalRequest approveWithdrawal(@RequestParam("approvalId") String approvalId) {
        // P0-3：approverId 从认证上下文获取，而非请求参数，避免审批人自报身份
        String approverId = SecurityContextHolder.getContext().getAuthentication().getName();
        return withdrawalApprovalService.approve(approvalId, approverId);
    }

    /**
     * 拒绝提现端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_APPROVER} 鉴权，
     * 且 {@code approverId} 从 {@link SecurityContextHolder} 认证上下文获取
     * （与 {@link #approveWithdrawal} 一致，避免审批人自报身份）。</p>
     *
     * @param approvalId 提现申请 ID
     * @param reason     拒绝原因
     * @return 更新后的提现申请
     */
    @PreAuthorize("hasRole('" + SecurityRoles.APPROVER + "')")
    @PostMapping("/withdrawal/reject")
    public WithdrawalRequest rejectWithdrawal(@RequestParam("approvalId") String approvalId,
                                              @RequestParam(value = "reason", required = false) String reason) {
        // P0-3：approverId 从认证上下文获取，而非请求参数，避免审批人自报身份
        String approverId = SecurityContextHolder.getContext().getAuthentication().getName();
        return withdrawalApprovalService.reject(approvalId, approverId, reason);
    }

    /**
     * 执行已审批提现端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_OPERATOR} 鉴权。
     * 提现执行属于运维操作，需认证后执行。</p>
     *
     * @param approvalId 提现申请 ID
     * @return 更新后的提现申请（EXECUTED 或 FAILED）
     */
    @PreAuthorize("hasRole('" + SecurityRoles.OPERATOR + "')")
    @PostMapping("/withdrawal/execute")
    public WithdrawalRequest executeWithdrawal(@RequestParam("approvalId") String approvalId) {
        return withdrawalApprovalService.executeApprovedWithdrawal(approvalId);
    }

    // === 钱包托管 ===

    /**
     * 托管余额查询端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_OPERATOR} 鉴权。
     * 托管余额属于运维只读信息，需认证后查询。</p>
     *
     * @return 热钱包 / 冷钱包余额
     */
    /**
     * 列出待审批的提现请求（按创建时间倒序，最新优先）。
     *
     * <p>补端点（2026-10-24）：原实现有 {@code withdrawal/approve|reject|execute} 三个决策端点，
     * 但<b>没有任何提现查询端点</b>——审批人只能靠外部通知（邮件/IM）才知道有待办，
     * 无法在系统内发现待审批队列。服务层
     * {@code DefaultWithdrawalApprovalService.listPending()} 早已实现，
     * 本端点只是把它暴露出来，不新增业务逻辑。</p>
     *
     * <p>SECURITY：{@code APPROVER} 需要它才能看到自己的待办；
     * {@code OPERATOR} 需要它做只读监控。故两者皆可（只读、不含任何决策动作）。</p>
     *
     * @return PENDING 状态的提现请求列表
     */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.APPROVER + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/withdrawal/pending")
    public List<WithdrawalRequest> listPendingWithdrawals() {
        return withdrawalApprovalService.listPending();
    }

    /**
     * 控制台动作队列：PENDING（待审）、APPROVED（待执行）、AWAITING_APPROVAL
     * （等待签名审批，可 resume）与 EXECUTING（执行中，仅可观察）。
     * 仅 PENDING 可批准/拒绝；仅 APPROVED/AWAITING_APPROVAL 可执行；EXECUTING
     * 不得重试（由恢复任务按 marker 安全推进）。
     */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.APPROVER + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/withdrawal/queue")
    public List<WithdrawalRequest> listWithdrawalQueue() {
        return withdrawalApprovalService.listActionable();
    }

    /**
     * 提现异常只读报告：需要人工核对/推进的提现（不写库）。
     *
     * <p>返回 {@code executedUnverified}（可能已出账）、{@code staleExecuting}
     * （崩溃残留，恢复任务默认关闭时的可见性入口）与 {@code missingDebit}
     * （状态已执行但无 HOT 扣账意图），每类最多 100 条。只读端点，不触发扣账、
     * 不改状态、不创建 ADJUSTMENT 提案。</p>
     *
     * <p>SECURITY：{@code ADMIN}/{@code OPERATOR} 只读对账；与 custody/balance 同级。</p>
     *
     * @param staleMinutes EXECUTING 超过多少分钟视为残留（夹在 1..1440，默认 10）
     */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/withdrawal/anomalies")
    public WithdrawalAnomalyReportService.Report withdrawalAnomalies(
            @RequestParam(value = "staleMinutes",
                    defaultValue = WithdrawalAnomalyReportService.DEFAULT_STALE_MINUTES_PARAM)
            int staleMinutes) {
        return withdrawalAnomalyReportService.report(staleMinutes);
    }

    /**
     * 列出待人工核对（{@code EXECUTED_UNVERIFIED}）的提现。
     *
     * <p>补端点（2026-12-17）：执行腿返回「结果不明」时落 {@code EXECUTED_UNVERIFIED}
     * ——可能已上链、也可能没动账，不能自动重试也不能压成 FAILED（否则会二次出款）。
     * 此前该状态只写进日志和审计，系统内没有可发现、可处置的入口。</p>
     *
     * <p>SECURITY：只读；{@code OPERATOR} 做资金核对、{@code APPROVER} 需要可见性。</p>
     *
     * @return EXECUTED_UNVERIFIED 状态的提现请求（最新优先）
     */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.APPROVER + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/withdrawal/unverified")
    public List<WithdrawalRequest> listUnverifiedWithdrawals() {
        return withdrawalApprovalService.listUnverified();
    }

    /**
     * 人工核对裁决端点：把 {@code EXECUTED_UNVERIFIED} 落成 {@code EXECUTED} 或 {@code FAILED}。
     *
     * <p>资金安全性要求「带证据裁决」：</p>
     * <ul>
     *   <li>{@code executed=true} 必须提供 {@code txHash}（链上可查的凭据）；</li>
     *   <li>{@code executed=false} 必须提供 {@code note}（判定未出账的依据）。</li>
     * </ul>
     *
     * <p>SECURITY：裁决直接决定资金归属（放行/作废），仅 {@code ADMIN} 可调用；
     * 操作人身份取自认证上下文，不接受请求参数自报。状态流转为原子抢占，
     * 同一条记录只能被裁决一次。</p>
     *
     * @param approvalId 提现申请 ID
     * @param executed   true=已出账（需 txHash）；false=未出账（需 note）
     * @param txHash     链上交易哈希（executed=true 时必填）
     * @param note       核对说明（executed=false 时必填）
     * @return 裁决后的提现请求
     */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/withdrawal/reconcile")
    public WithdrawalRequest reconcileWithdrawal(@RequestParam("approvalId") String approvalId,
                                                 @RequestParam("executed") boolean executed,
                                                 @RequestParam(value = "txHash", required = false) String txHash,
                                                 @RequestParam(value = "note", required = false) String note) {
        String operatorId = SecurityContextHolder.getContext().getAuthentication().getName();
        return withdrawalApprovalService.reconcileUnverified(approvalId, executed, txHash, note, operatorId);
    }

    @PreAuthorize("hasRole('" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/custody/balance")
    public Map<String, Object> custodyBalance() {
        Map<String, Object> result = new HashMap<>();
        result.put("hot", custodyService.getHotBalance());
        result.put("cold", custodyService.getColdBalance());
        return result;
    }

    /**
     * D Phase 1b：手工 HOT→COLD 归集（幂等，需调用方提供 requestId）。
     *
     * <p>SECURITY：资金调拨，仅 {@code ADMIN}。同一 requestId 的重试不会二次广播；
     * 新的归集必须换新 ID。冷钱包 cap 与 HOT 余额在链上广播前校验。</p>
     */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/custody/sweep")
    public CustodySweepService.SweepView sweepToCold(
            @RequestParam("requestId") String requestId,
            @RequestParam("address") String address,
            @RequestParam("amount") BigDecimal amount) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        String operator = authentication == null || authentication.getName() == null
                ? "unknown" : authentication.getName();
        return custodySweepService.sweep(requestId, address, amount, operator);
    }

    /** 归集状态查询（只读）。 */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/custody/sweep/{requestId}")
    public ResponseEntity<CustodySweepService.SweepView> sweepStatus(
            @PathVariable("requestId") String requestId) {
        return custodySweepService.get(requestId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 需要人工核对的归集（EXECUTING/UNVERIFIED，只读）。 */
    @PreAuthorize("hasAnyRole('" + SecurityRoles.ADMIN + "', '" + SecurityRoles.OPERATOR + "')")
    @GetMapping("/custody/sweeps/anomalies")
    public List<CustodySweepService.SweepView> sweepAnomalies() {
        return custodySweepService.listAnomalies();
    }

    /**
     * 触发再平衡端点。
     *
     * <p>SECURITY (P0-3): 端点强制 {@code ROLE_ADMIN} 鉴权。
     * 托管再平衡属于高权限管理操作（涉及冷热钱包资金调拨），
     * 仅 ADMIN 角色可执行，防止运维人员误触发资金迁移。</p>
     *
     * @param target 目标层级（HOT / WARM / COLD）
     * @return 操作结果
     */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping("/custody/rebalance")
    public Map<String, Object> rebalance(@RequestParam("target") WalletTier target) {
        custodyService.rebalance(target);
        Map<String, Object> result = new HashMap<>();
        result.put("target", target);
        result.put("hot", custodyService.getHotBalance());
        result.put("cold", custodyService.getColdBalance());
        return result;
    }
}
