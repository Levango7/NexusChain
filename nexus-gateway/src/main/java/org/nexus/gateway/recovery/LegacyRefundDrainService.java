package org.nexus.gateway.recovery;

import org.nexus.gateway.refund.RefundRequest;
import org.nexus.gateway.refund.RefundRequestRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only drain diagnostics for the legacy RefundRequest workflow.
 *
 * <p>The legacy RefundController/PaymentOrder path is still independent from
 * the orchestrated refund ledger. Before operators switch
 * {@code nexus.legacy-refund.enabled=false}, these endpoints show which legacy
 * requests are still PENDING/APPROVED/EXECUTING/AWAITING_APPROVAL so the old
 * chain can be drained deliberately rather than silently abandoned.</p>
 */
@Service
public class LegacyRefundDrainService {

    private static final List<RefundRequest.RefundStatus> OUTSTANDING = List.of(
            RefundRequest.RefundStatus.PENDING,
            RefundRequest.RefundStatus.APPROVED,
            RefundRequest.RefundStatus.EXECUTING,
            RefundRequest.RefundStatus.AWAITING_APPROVAL);

    private final RefundRequestRepository repository;

    public LegacyRefundDrainService(RefundRequestRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public Map<String, Long> summary() {
        Map<String, Long> counts = new LinkedHashMap<>();
        long total = 0;
        for (RefundRequest.RefundStatus status : RefundRequest.RefundStatus.values()) {
            long count = repository.countByStatus(status);
            counts.put(status.name(), count);
            total += count;
        }
        counts.put("TOTAL", total);
        return counts;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> outstanding() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (RefundRequest request : repository.findTop100ByStatusInOrderByUpdatedAtAsc(OUTSTANDING)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("refundId", request.getId());
            row.put("refundNo", request.getRefundNo());
            row.put("orderId", request.getOrderId());
            row.put("merchantId", request.getMerchantId());
            row.put("amount", request.getAmount());
            row.put("status", request.getStatus() != null ? request.getStatus().name() : null);
            row.put("chainTxHash", request.getChainTxHash());
            row.put("createdAt", request.getCreatedAt());
            row.put("updatedAt", request.getUpdatedAt());
            rows.add(row);
        }
        return rows;
    }
}
