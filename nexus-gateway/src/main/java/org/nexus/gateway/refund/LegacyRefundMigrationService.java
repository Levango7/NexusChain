package org.nexus.gateway.refund;

import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Auditable links between terminal legacy RefundRequest rows and orchestrated
 * payment/refund rows. This service never moves money, never executes a refund
 * and never modifies either side's status/amounts. Operators must explicitly
 * confirm each link after verifying the legacy transaction evidence.
 */
@Service
public class LegacyRefundMigrationService {

    public enum MigrationType {
        /** Old request EXECUTED with chain evidence; no new refund is created. */
        LEGACY_EXECUTED_BACKFILL,
        /** Old request REJECTED/FAILED (no money moved); link to payment for reporting. */
        LEGACY_FAILED_OR_REJECTED_BACKFILL,
        /** Old request REJECTED/FAILED; a new SUCCEEDED refund replaces it. */
        LEGACY_FAILED_REPLACED_BY_NEW_REFUND
    }

    private static final List<MigrationType> TYPES = List.of(MigrationType.values());

    private final RefundRequestRepository legacyRepository;
    private final OrchestratedPaymentRepository paymentRepository;
    private final OrchestratedRefundRepository orchestratedRefundRepository;
    private final LegacyRefundMigrationRepository migrationRepository;

    public LegacyRefundMigrationService(RefundRequestRepository legacyRepository,
                                        OrchestratedPaymentRepository paymentRepository,
                                        OrchestratedRefundRepository orchestratedRefundRepository,
                                        LegacyRefundMigrationRepository migrationRepository) {
        this.legacyRepository = legacyRepository;
        this.paymentRepository = paymentRepository;
        this.orchestratedRefundRepository = orchestratedRefundRepository;
        this.migrationRepository = migrationRepository;
    }

    @Transactional
    public Map<String, Object> link(Long legacyRefundId, MigrationType type,
                                    String orchestratedPaymentId, String orchestratedRefundId,
                                    String note, String actor) {
        if (legacyRefundId == null || type == null
                || orchestratedPaymentId == null || orchestratedPaymentId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "legacyRefundId, migrationType and orchestratedPaymentId are required");
        }
        RefundRequest legacy = legacyRepository.findById(legacyRefundId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "legacy refund not found: " + legacyRefundId));
        boolean executed = legacy.getStatus() == RefundRequest.RefundStatus.EXECUTED;
        boolean failedOrRejected = legacy.getStatus() == RefundRequest.RefundStatus.REJECTED
                || legacy.getStatus() == RefundRequest.RefundStatus.FAILED;
        if (!executed && !failedOrRejected) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "legacy refund is not terminal: " + legacy.getStatus()
                            + "; drain it before linking");
        }
        if (migrationRepository.existsById(legacyRefundId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "legacy refund already linked: " + legacyRefundId);
        }
        OrchestratedPayment payment = paymentRepository.findById(orchestratedPaymentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "orchestrated payment not found: " + orchestratedPaymentId));
        if (legacy.getMerchantId() == null || !legacy.getMerchantId().equals(payment.getMerchantId())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "legacy refund merchant does not own orchestrated payment");
        }
        if (legacy.getAmount() == null
                || legacy.getAmount().compareTo(BigDecimal.valueOf(payment.getAmount())) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "legacy refund amount exceeds orchestrated payment amount");
        }
        String normalizedRefundId = orchestratedRefundId == null || orchestratedRefundId.isBlank()
                ? null : orchestratedRefundId.trim();
        switch (type) {
            case LEGACY_EXECUTED_BACKFILL -> {
                if (!executed) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "LEGACY_EXECUTED_BACKFILL requires legacy status EXECUTED");
                }
                if (legacy.getChainTxHash() == null || legacy.getChainTxHash().isBlank()) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "EXECUTED legacy refund has no chain transaction evidence");
                }
                if (normalizedRefundId != null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "historical EXECUTED legacy refund must not reference a new orchestrated refund");
                }
            }
            case LEGACY_FAILED_OR_REJECTED_BACKFILL -> {
                if (!failedOrRejected) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "LEGACY_FAILED_OR_REJECTED_BACKFILL requires legacy status REJECTED or FAILED");
                }
                if (normalizedRefundId != null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "terminal failure backfill must not reference a new orchestrated refund");
                }
            }
            case LEGACY_FAILED_REPLACED_BY_NEW_REFUND -> {
                if (!failedOrRejected) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "replacement link requires legacy status REJECTED or FAILED");
                }
                if (normalizedRefundId == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "replacement link requires orchestratedRefundId");
                }
                OrchestratedRefund replacement = orchestratedRefundRepository.findById(normalizedRefundId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                                "orchestrated refund not found: " + normalizedRefundId));
                if (!orchestratedPaymentId.equals(replacement.getPaymentId())
                        || !legacy.getMerchantId().equals(replacement.getMerchantId())) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "replacement refund does not belong to the linked payment/merchant");
                }
                if (BigDecimal.valueOf(replacement.getAmount()).compareTo(legacy.getAmount()) != 0
                        || !OrchestratedRefund.STATUS_SUCCEEDED.equals(replacement.getStatus())) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "replacement refund must be SUCCEEDED for the same amount");
                }
            }
        }

        Instant now = Instant.now();
        LegacyRefundMigration migration = new LegacyRefundMigration();
        migration.setLegacyRefundId(legacyRefundId);
        migration.setOrchestratedPaymentId(orchestratedPaymentId);
        migration.setOrchestratedRefundId(normalizedRefundId);
        migration.setMigrationType(type.name());
        migration.setNote(truncate(note));
        migration.setCreatedBy(actor == null || actor.isBlank() ? "unknown" : truncateActor(actor));
        migration.setCreatedAt(now);
        migration.setUpdatedAt(now);
        migrationRepository.save(migration);
        return view(migration);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> summary() {
        Map<String, Long> byType = new LinkedHashMap<>();
        for (MigrationType type : TYPES) {
            byType.put(type.name(), 0L);
        }
        long total = 0;
        for (LegacyRefundMigration migration : migrationRepository.findAll()) {
            byType.merge(migration.getMigrationType(), 1L, Long::sum);
            total++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("byType", byType);
        return result;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return migrationRepository.findTop100ByOrderByUpdatedAtAsc().stream()
                .map(LegacyRefundMigrationService::view)
                .toList();
    }

    private static Map<String, Object> view(LegacyRefundMigration migration) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("legacyRefundId", migration.getLegacyRefundId());
        row.put("orchestratedPaymentId", migration.getOrchestratedPaymentId());
        row.put("orchestratedRefundId", migration.getOrchestratedRefundId());
        row.put("migrationType", migration.getMigrationType());
        row.put("note", migration.getNote());
        row.put("createdBy", migration.getCreatedBy());
        row.put("createdAt", migration.getCreatedAt());
        row.put("updatedAt", migration.getUpdatedAt());
        return row;
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 512 ? value : value.substring(0, 512);
    }

    private static String truncateActor(String actor) {
        return actor.length() <= 128 ? actor : actor.substring(0, 128);
    }
}
