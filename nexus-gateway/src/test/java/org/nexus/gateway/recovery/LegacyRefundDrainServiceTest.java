package org.nexus.gateway.recovery;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.refund.RefundRequest;
import org.nexus.gateway.refund.RefundRequestRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LegacyRefundDrainServiceTest {

    @Test
    void summaryCountsAllStatusesAndTotal() {
        RefundRequestRepository repo = mock(RefundRequestRepository.class);
        when(repo.countByStatus(RefundRequest.RefundStatus.PENDING)).thenReturn(2L);
        when(repo.countByStatus(RefundRequest.RefundStatus.EXECUTING)).thenReturn(1L);
        LegacyRefundDrainService service = new LegacyRefundDrainService(repo);

        Map<String, Long> summary = service.summary();

        assertEquals(2L, summary.get("PENDING"));
        assertEquals(1L, summary.get("EXECUTING"));
        assertEquals(3L, summary.get("TOTAL"));
        assertEquals(RefundRequest.RefundStatus.values().length + 1, summary.size());
    }

    @Test
    void outstandingMapsLegacyRequestFields() {
        RefundRequestRepository repo = mock(RefundRequestRepository.class);
        RefundRequest r = new RefundRequest();
        r.setId(7L);
        r.setRefundNo("RF-7");
        r.setOrderId(99L);
        r.setMerchantId(5L);
        r.setAmount(new BigDecimal("1234"));
        r.setStatus(RefundRequest.RefundStatus.AWAITING_APPROVAL);
        r.setChainTxHash("0xtx");
        r.setCreatedAt(LocalDateTime.now());
        r.setUpdatedAt(LocalDateTime.now());
        when(repo.findTop100ByStatusInOrderByUpdatedAtAsc(any())).thenReturn(List.of(r));

        List<Map<String, Object>> rows = new LegacyRefundDrainService(repo).outstanding();

        assertEquals(1, rows.size());
        assertEquals(7L, rows.get(0).get("refundId"));
        assertEquals("RF-7", rows.get(0).get("refundNo"));
        assertEquals("AWAITING_APPROVAL", rows.get(0).get("status"));
        assertEquals(new BigDecimal("1234"), rows.get(0).get("amount"));
        assertTrue(rows.get(0).containsKey("chainTxHash"));
    }
}
