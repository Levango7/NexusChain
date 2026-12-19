package org.nexus.gateway.fundreport;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * 人工打款台账服务：查询待打款任务 + 核销回填流水号。
 *
 * <p>核销只允许 PENDING → SETTLED，重复同 bankRef 幂等；不同 bankRef 的二次核销
 * 判冲突（409），避免覆盖首次留痕。</p>
 */
@Service
public class ManualPayoutTaskService {

    private final ManualPayoutTaskRepository repository;

    public ManualPayoutTaskService(ManualPayoutTaskRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public List<ManualPayoutTask> list(String status) {
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status.trim())) {
            return repository.findAllByOrderByCreatedAtDesc();
        }
        ManualPayoutTask.Status parsed;
        try {
            parsed = ManualPayoutTask.Status.valueOf(status.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("status must be PENDING, SETTLED or ALL");
        }
        return repository.findByStatusOrderByCreatedAtAsc(parsed);
    }

    @Transactional
    public ManualPayoutTask confirm(String reference, String bankRef, String operator) {
        if (reference == null || reference.isBlank() || reference.length() > 128) {
            throw new IllegalArgumentException("reference is required and must be <= 128 chars");
        }
        if (bankRef == null || bankRef.isBlank() || bankRef.length() > 128) {
            throw new IllegalArgumentException("bankRef is required and must be <= 128 chars");
        }
        if (operator == null || operator.isBlank() || operator.length() > 128) {
            throw new IllegalArgumentException("operator is required and must be <= 128 chars");
        }
        ManualPayoutTask existing = repository.findByReference(reference)
                .orElseThrow(() -> new NoSuchElementException("manual payout task not found: " + reference));
        if (existing.getStatus() == ManualPayoutTask.Status.SETTLED) {
            if (bankRef.equals(existing.getBankRef())) {
                return existing;
            }
            throw new IllegalStateException("manual payout task already settled with a different bankRef");
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = repository.transition(reference,
                ManualPayoutTask.Status.PENDING, ManualPayoutTask.Status.SETTLED,
                bankRef, operator, now);
        ManualPayoutTask after = repository.findByReference(reference)
                .orElseThrow(() -> new NoSuchElementException("manual payout task not found: " + reference));
        if (updated == 1 || (after.getStatus() == ManualPayoutTask.Status.SETTLED
                && bankRef.equals(after.getBankRef()))) {
            return after;
        }
        throw new IllegalStateException("manual payout task was settled concurrently with a different bankRef");
    }
}
