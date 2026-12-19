package org.nexus.signing.controller;

import org.nexus.signing.approval.ApproverRegistry;
import org.nexus.signing.config.SecurityRoles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 大额签名审批人登记端点（修复 #129 的运维写入路径）。
 *
 * <h2>为什么需要它</h2>
 * <p>审批人清单此前只有 {@code nexus.approval.approver-whitelist} 一个来源，而 prod
 * 两套部署拓扑（Helm values-prod、docker-compose.prod.yml）都没设置该变量 ⇒
 * {@link org.nexus.signing.approval.SigningApprovalService} 按 fail-closed 拒掉所有
 * approve/reject（{@code approver_whitelist_not_configured}），大额签名请求建得出来
 * 却没有任何人能推进到 APPROVED。改一次名单要改部署资产并滚动发布，也不适合人员
 * 轮岗这种运行期变化。本端点提供第二来源（DB，V7），判定口径是"配置 ∪ 本表"。</p>
 *
 * <h2>路径为什么选 {@code /api/v1/signing/**}</h2>
 * <p>与 #50 决策端点同款约束：signing-service 是 ClusterIP，mesh 侧
 * {@code deploy/istio/authorization-policies.yaml} 的 {@code gateway-to-signing}
 * 只放行 {@code paths = /api/v1/signing/*}。本端点落在该前缀内，无需改部署资产。</p>
 *
 * <h2>鉴权与职责分离</h2>
 * <ul>
 *   <li>查询 = {@code ROLE_READ}；</li>
 *   <li>登记/撤销 = {@code ROLE_ADMIN}——"谁有资格批大额签名"是资金闸门本身，
 *       与钱包管理同级；</li>
 *   <li>能登记 ≠ 能批：决策端点还要 {@code SIGNER}/{@code OPERATOR} 角色，且主体
 *       必须是登记进来的那个 subject。ADMIN 想把"自己"加进来，也仍需要一枚
 *       {@code sub} 与登记值一致、且带审批角色的 token——这条链在审计里留痕。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>标识缺失/空白/含非法字符/超过 128 字符 → 400
 *       （{@link IllegalArgumentException} 由 {@link GlobalExceptionHandler} 映射）；</li>
 *   <li>撤销不存在的标识 → 200（幂等，{@code removed=false}）；</li>
 *   <li>重复登记 → upsert，不冲突。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/signing/approvers")
public class SigningApprovalApproverController {

    private static final Logger log = LoggerFactory.getLogger(SigningApprovalApproverController.class);

    /** 业务成功码（与 TxController / MpcWhitelistController 既有约定一致）。 */
    private static final int BIZ_OK = 2000;

    /**
     * 标识长度上限（与 V7 列宽一致）。
     */
    private static final int APPROVER_MAX_LENGTH = 128;

    /**
     * 标识的形态约束。
     *
     * <p>审批人标识必须能从 {@code DELETE /{approver}} 的路径段里原样回填，
     * 所以拒绝空白与控制字符、逗号（配置来源用逗号分隔，混入会造成歧义）
     * 以及路径分隔符 {@code / ? #}。邮箱、账号、UUID 都不受影响。</p>
     */
    private static final String FORBIDDEN_CHARS = ",/?#";

    private final ApproverRegistry approverRegistry;

    public SigningApprovalApproverController(ApproverRegistry approverRegistry) {
        this.approverRegistry = approverRegistry;
    }

    /** 全量名单（审计/运维查看）。 */
    @PreAuthorize("hasRole('" + SecurityRoles.READ + "')")
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> data = approverRegistry.list().stream()
                .map(SigningApprovalApproverController::toMap)
                .toList();
        return ok(data);
    }

    /** 登记（upsert）一个审批人。 */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping
    public Map<String, Object> add(@RequestBody ApproverAddRequest request, Principal principal) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String approver = requireValidApprover(request.approver());
        if (request.label() != null && request.label().length() > APPROVER_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "label must be at most " + APPROVER_MAX_LENGTH + " chars");
        }
        String operator = principal == null ? "unknown" : principal.getName();
        ApproverRegistry.Entry entry = approverRegistry.add(approver, request.label(), operator);
        log.info("审批人登记: approver={}, label={}, operator={}",
                entry.approver(), entry.label(), operator);
        return ok(toMap(entry));
    }

    /** 撤销审批资格（幂等）。 */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @DeleteMapping("/{approver}")
    public Map<String, Object> remove(@PathVariable String approver, Principal principal) {
        String normalized = requireValidApprover(approver);
        boolean removed = approverRegistry.remove(normalized);
        log.info("审批人撤销: approver={}, removed={}, operator={}",
                normalized, removed, principal == null ? "unknown" : principal.getName());
        Map<String, Object> data = new HashMap<>();
        data.put("approver", normalized);
        data.put("removed", removed);
        return ok(data);
    }

    private static String requireValidApprover(String approver) {
        if (approver == null || approver.isBlank()) {
            throw new IllegalArgumentException("approver is required");
        }
        String trimmed = approver.trim();
        if (trimmed.length() > APPROVER_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "approver must be at most " + APPROVER_MAX_LENGTH + " chars");
        }
        for (char c : trimmed.toCharArray()) {
            if (Character.isWhitespace(c) || Character.isISOControl(c)
                    || FORBIDDEN_CHARS.indexOf(c) >= 0) {
                throw new IllegalArgumentException(
                        "approver must not contain whitespace or any of '" + FORBIDDEN_CHARS + "'");
            }
        }
        return trimmed;
    }

    private static Map<String, Object> toMap(ApproverRegistry.Entry entry) {
        Map<String, Object> row = new HashMap<>();
        row.put("approver", entry.approver());
        row.put("label", entry.label());
        row.put("createdBy", entry.createdBy());
        row.put("createdAt", entry.createdAt() == null ? null : entry.createdAt().toString());
        return row;
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("statusCode", BIZ_OK);
        payload.put("message", "ok");
        payload.put("data", data);
        return payload;
    }

    /** 登记请求体。{@code label} 可空（仅审计展示）。 */
    public record ApproverAddRequest(String approver, String label) {
    }
}
