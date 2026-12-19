package org.nexus.gateway.reconciliation.report;

import jakarta.servlet.http.HttpServletRequest;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 对账报表 REST API。
 *
 * <p>P0-4 修复：所有端点添加商户归属校验，防止 IDOR 攻击。</p>
 *
 * <p>接口列表：</p>
 * <ul>
 *   <li>{@code GET /api/v1/reconciliation/reports/{id}} — 查询报表记录</li>
 *   <li>{@code GET /api/v1/reconciliation/reports/merchant/{merchantId}} — 查询商户报表列表</li>
 *   <li>{@code POST /api/v1/reconciliation/reports/generate} — 生成对账报表</li>
 * </ul>
 *
 * <p>2026-09-28 路径迁移：/api/reconciliation/reports → /api/v1/reconciliation/reports
 * （原路径不在 ApiKeyInterceptor 拦截范围，MerchantOwnershipGuard fail-closed 不可达）。
 * 注：同族 ReconciliationLinkController（JWT + @PreAuthorize 鉴权，不依赖
 * ApiKeyInterceptor）保持原路径不动。</p>
 */
@RestController
@RequestMapping("/api/v1/reconciliation/reports")
public class ReconciliationReportController {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationReportController.class);

    private final ReconciliationReportService reportService;
    private final MerchantOwnershipGuard ownershipGuard;

    public ReconciliationReportController(ReconciliationReportService reportService,
                                          MerchantOwnershipGuard ownershipGuard) {
        this.reportService = reportService;
        this.ownershipGuard = ownershipGuard;
    }

    /**
     * 查询报表记录。
     *
     * <p>P0-4：报表必须属于当前认证商户。</p>
     */
    @GetMapping("/{id}")
    public ResponseEntity<ReconciliationReportRecord> getReport(@PathVariable Long id,
                                                                HttpServletRequest httpRequest) {
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        return reportService.getReport(id)
                .map(report -> {
                    ownershipGuard.requireOwned(callerMerchantId, report.getMerchantId(), "report", id);
                    return ResponseEntity.ok(report);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * 查询商户的报表列表（按生成时间倒序）。
     *
     * <p>P0-4：请求的 merchantId 必须与认证上下文一致。</p>
     */
    @GetMapping("/merchant/{merchantId}")
    public ResponseEntity<List<ReconciliationReportRecord>> getReportsByMerchant(
            @PathVariable Long merchantId,
            HttpServletRequest httpRequest) {
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        ownershipGuard.requireOwned(callerMerchantId, merchantId, "merchant", merchantId);
        List<ReconciliationReportRecord> reports = reportService.getReportsByMerchant(merchantId);
        return ResponseEntity.ok(reports);
    }

    /**
     * 生成对账报表。
     *
     * <p>P0-4：请求体中的 merchantId 必须与认证上下文一致。</p>
     *
     * <p>请求体示例：
     * <pre>
     * {
     *   "merchantId": 1001,
     *   "reportDate": "2026-09-27",
     *   "channelType": "WECHAT"
     * }
     * </pre>
     * </p>
     *
     * @param request     生成请求
     * @param httpRequest HTTP 请求（用于获取认证上下文）
     * @return 生成的报表记录
     */
    @PostMapping("/generate")
    public ResponseEntity<ReconciliationReportRecord> generateReport(
            @RequestBody GenerateReportRequest request,
            HttpServletRequest httpRequest) {
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        ownershipGuard.requireOwned(callerMerchantId, request.getMerchantId(), "report", request.getMerchantId());

        log.info("[ReportController] 生成报表请求: merchantId={}, reportDate={}, channelType={}",
                request.getMerchantId(), request.getReportDate(), request.getChannelType());

        // 如果未指定 reportDate，默认使用前一天
        LocalDate reportDate = request.getReportDate();
        if (reportDate == null) {
            reportDate = LocalDate.now().minusDays(1);
            log.info("[ReportController] 未指定 reportDate，使用前一天: {}", reportDate);
        }

        ReconciliationReportRecord record = reportService.generateReport(
                request.getMerchantId(), reportDate, request.getChannelType());

        return ResponseEntity.ok(record);
    }

    /**
     * 生成报表请求 DTO。
     */
    public static class GenerateReportRequest {
        private Long merchantId;
        private LocalDate reportDate;
        private String channelType;

        public Long getMerchantId() { return merchantId; }
        public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }

        public LocalDate getReportDate() { return reportDate; }
        public void setReportDate(LocalDate reportDate) { this.reportDate = reportDate; }

        public String getChannelType() { return channelType; }
        public void setChannelType(String channelType) { this.channelType = channelType; }
    }
}