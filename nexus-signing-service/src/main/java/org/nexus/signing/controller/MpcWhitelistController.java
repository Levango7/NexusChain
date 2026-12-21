package org.nexus.signing.controller;

import org.nexus.signing.config.SecurityRoles;
import org.nexus.signing.mpc.whitelist.AddressWhitelistStore;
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
import java.util.regex.Pattern;

/**
 * MPC 冷钱包出金地址白名单管理端点。
 *
 * <p>修复 prod 阻断项：白名单此前是 {@code MpcApprovalPolicy} 里的进程内空集，
 * 且 {@code addToWhitelist} 没有任何调用方 ⇒ {@code /cold-wallet/transfers}
 * 的白名单校验恒失败（409），冷钱包资金出不去。本控制器提供唯一写入路径，
 * 存储走 DB（V6，跨实例共享、重启不丢）。</p>
 *
 * <h2>鉴权</h2>
 * <ul>
 *   <li>写入（增/删）= {@code ROLE_ADMIN}——白名单决定"资金可转往哪里"，
 *       属资金安全边界，与钱包初始化同级别；</li>
 *   <li>查询 = {@code ROLE_READ}。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>地址缺失/格式非法（非 0x + 40 hex）→ 400（{@link IllegalArgumentException}）；</li>
 *   <li>删除不存在地址 → 200（幂等，{@code removed=false}）；</li>
 *   <li>唯一索引/主键冲突不会发生：登记是 upsert。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/mpc/whitelist")
public class MpcWhitelistController {

    private static final Logger log = LoggerFactory.getLogger(MpcWhitelistController.class);

    /** 业务成功码（与 TxController / MpcColdWalletController 既有约定一致）。 */
    private static final int BIZ_OK = 2000;

    /**
     * EVM 地址格式：0x + 40 hex。
     *
     * <p>MPC 冷钱包签的是 EVM 交易（nonce/gas/wei 字段），非 EVM 地址无法编码成
     * 交易目标；放行格式错的白名单等于把"打错地址"固化进资金准入清单。</p>
     */
    private static final Pattern EVM_ADDRESS = Pattern.compile("^0x[0-9a-fA-F]{40}$");

    /** label 上限（与 V6 列宽一致）。 */
    private static final int LABEL_MAX_LENGTH = 128;

    private final AddressWhitelistStore whitelistStore;

    public MpcWhitelistController(AddressWhitelistStore whitelistStore) {
        this.whitelistStore = whitelistStore;
    }

    /** 全量白名单（审计/运维查看）。 */
    @PreAuthorize("hasRole('" + SecurityRoles.READ + "')")
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> data = whitelistStore.list().stream()
                .map(MpcWhitelistController::toMap)
                .toList();
        return ok(data);
    }

    /** 登记（upsert）出金地址。 */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @PostMapping
    public Map<String, Object> add(@RequestBody WhitelistAddRequest request, Principal principal) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String address = requireValidAddress(request.address());
        if (request.label() != null && request.label().length() > LABEL_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "label must be at most " + LABEL_MAX_LENGTH + " chars");
        }
        String operator = principal == null ? "unknown" : principal.getName();
        AddressWhitelistStore.Entry entry = whitelistStore.add(address, request.label(), operator);
        log.info("MPC whitelist add: address={}, label={}, operator={}",
                entry.address(), entry.label(), operator);
        return ok(toMap(entry));
    }

    /** 撤销准入（幂等）。 */
    @PreAuthorize("hasRole('" + SecurityRoles.ADMIN + "')")
    @DeleteMapping("/{address}")
    public Map<String, Object> remove(@PathVariable String address, Principal principal) {
        String normalized = requireValidAddress(address);
        boolean removed = whitelistStore.remove(normalized);
        log.info("MPC whitelist remove: address={}, removed={}, operator={}",
                normalized, removed, principal == null ? "unknown" : principal.getName());
        Map<String, Object> data = new HashMap<>();
        data.put("address", normalized.toLowerCase(java.util.Locale.ROOT));
        data.put("removed", removed);
        return ok(data);
    }

    /**
     * 校验并返回去空白后的地址（不做大小写归一——归一化由 store 负责，
     * 保证写入与查询两侧用同一条规则）。
     */
    private static String requireValidAddress(String address) {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("address is required");
        }
        String trimmed = address.trim();
        if (!EVM_ADDRESS.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "address must be an EVM address (0x + 40 hex chars): " + trimmed);
        }
        return trimmed;
    }

    private static Map<String, Object> toMap(AddressWhitelistStore.Entry entry) {
        Map<String, Object> row = new HashMap<>();
        row.put("address", entry.address());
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
    public record WhitelistAddRequest(String address, String label) {
    }
}
