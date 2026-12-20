package org.nexus.gateway.fundreport;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * 人工打款台账管理端（row 8）：查询待打款任务 + 回填流水号核销。
 *
 * <p>仅 ADMIN 可访问；核销是运营动作，不改账本余额（余额已在自动提现认领时扣减）。</p>
 */
@RestController
@RequestMapping("/api/v1/auto-withdraw/manual-payouts")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "ManualPayout", description = "人工打款台账：待打款查询 / 核销")
public class ManualPayoutAdminController {

    private final ManualPayoutTaskService taskService;

    public ManualPayoutAdminController(ManualPayoutTaskService taskService) {
        this.taskService = taskService;
    }

    @Operation(summary = "查询人工打款台账（status=PENDING|SETTLED|ALL，默认 ALL）")
    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(value = "status", required = false) String status) {
        List<ManualPayoutTask> tasks = taskService.list(status);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status == null || status.isBlank() ? "ALL" : status.trim().toUpperCase());
        result.put("count", tasks.size());
        result.put("tasks", tasks.stream().map(ManualPayoutAdminController::toMap).toList());
        return ResponseEntity.ok(result);
    }

    @Operation(summary = "核销人工打款任务（回填银行/渠道流水号）")
    @PostMapping("/{reference}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable String reference,
                                                       @RequestBody(required = false) ConfirmRequest body,
                                                       Authentication authentication) {
        String bankRef = body == null ? null : body.getBankRef();
        String operator = authentication == null ? null : authentication.getName();
        ManualPayoutTask task = taskService.confirm(reference, bankRef, operator);
        return ResponseEntity.ok(toMap(task));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoSuchElementException e) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(IllegalStateException e) {
        return error(HttpStatus.CONFLICT, "CONFLICT", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER", e.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        return ResponseEntity.status(status).body(error);
    }

    private static Map<String, Object> toMap(ManualPayoutTask task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("reference", task.getReference());
        map.put("ticket", task.getTicket());
        map.put("merchantId", task.getMerchantId());
        map.put("accountType", task.getAccountType());
        map.put("accountNoMasked", maskAccountNo(task.getAccountNo()));
        map.put("accountName", task.getAccountName());
        map.put("amount", task.getAmount());
        map.put("status", task.getStatus().name());
        map.put("bankRef", task.getBankRef());
        map.put("settledBy", task.getSettledBy());
        map.put("createdAt", task.getCreatedAt() == null ? null : task.getCreatedAt().toString());
        map.put("settledAt", task.getSettledAt() == null ? null : task.getSettledAt().toString());
        return map;
    }

    private static String maskAccountNo(String accountNo) {
        if (accountNo == null || accountNo.isBlank()) {
            return "";
        }
        if (accountNo.length() <= 4) {
            return "****";
        }
        return "****" + accountNo.substring(accountNo.length() - 4);
    }

    public static class ConfirmRequest {
        private String bankRef;

        public String getBankRef() { return bankRef; }
        public void setBankRef(String bankRef) { this.bankRef = bankRef; }
    }
}
