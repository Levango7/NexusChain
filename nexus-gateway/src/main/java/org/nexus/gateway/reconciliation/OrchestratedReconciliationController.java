package org.nexus.gateway.reconciliation;

import jakarta.servlet.http.HttpServletRequest;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/** Read-only reconciliation report for the orchestrated payment model. */
@RestController
@RequestMapping("/api/v1/reconciliation/orchestrated")
@PreAuthorize("hasRole('MERCHANT') or hasRole('ADMIN')")
public class OrchestratedReconciliationController {

    private final OrchestratedReconciliationService service;
    private final MerchantOwnershipGuard ownershipGuard;

    public OrchestratedReconciliationController(OrchestratedReconciliationService service,
                                                MerchantOwnershipGuard ownershipGuard) {
        this.service = service;
        this.ownershipGuard = ownershipGuard;
    }

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            HttpServletRequest httpRequest) {
        Long merchantId = ownershipGuard.requireMerchantId(httpRequest);
        return ResponseEntity.ok(service.summarize(merchantId, date != null ? date : LocalDate.now()));
    }

    @GetMapping(value = "/export", produces = "text/csv")
    public ResponseEntity<String> export(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            HttpServletRequest httpRequest) {
        Long merchantId = ownershipGuard.requireMerchantId(httpRequest);
        LocalDate day = date != null ? date : LocalDate.now();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("text/csv;charset=UTF-8"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"orchestrated_reconciliation_" + merchantId + "_" + day + ".csv\"");
        return ResponseEntity.ok().headers(headers).body(service.exportCsv(merchantId, day));
    }
}
