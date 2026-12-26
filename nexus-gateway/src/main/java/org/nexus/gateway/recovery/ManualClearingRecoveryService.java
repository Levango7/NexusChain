package org.nexus.gateway.recovery;

import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;

/**
 * Explicit operator resolution for a stale PROCESSING clearing order that has
 * ledger entries (the automatic drain recovery deliberately never retries those).
 * The operator must confirm the chain fact and provide a reason. SETTLED only
 * closes the order (the ledger was already booked); FAILED_REVERSED reverses the
 * booked settlement first and is only valid when the operator confirms that no
 * on-chain transfer was broadcast.
 */
@Service
public class ManualClearingRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(ManualClearingRecoveryService.class);
    public static final String ACTION_SETTLED = "SETTLED";
    public static final String ACTION_FAILED_REVERSED = "FAILED_REVERSED";

    private final ClearingOrderRepository clearingOrderRepository;
    private final Ledger ledger;

    public ManualClearingRecoveryService(ClearingOrderRepository clearingOrderRepository, Ledger ledger) {
        this.clearingOrderRepository = clearingOrderRepository;
        this.ledger = ledger;
    }

    @Transactional
    public ClearingOrder resolve(String orderId, String action, String txHash, String reason,
                                 Boolean confirmed, String actor) {
        if (orderId == null || orderId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "orderId is required");
        }
        if (!Boolean.TRUE.equals(confirmed)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "confirmed=true is required");
        }
        if (reason == null || reason.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reason is required");
        }
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!ACTION_SETTLED.equals(normalizedAction) && !ACTION_FAILED_REVERSED.equals(normalizedAction)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "action must be SETTLED or FAILED_REVERSED");
        }
        if (ACTION_SETTLED.equals(normalizedAction) && (txHash == null || txHash.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "txHash is required for SETTLED");
        }

        ClearingOrder order = clearingOrderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "clearing order not found"));
        if (order.getStatus() != ClearingOrder.OrderStatus.PROCESSING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "only PROCESSING clearing orders can be manually resolved; status=" + order.getStatus());
        }
        if (!ledger.hasSettlementEntries(orderId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "no ledger entries exist; the next drain can safely requeue this order automatically");
        }

        if (ACTION_SETTLED.equals(normalizedAction)) {
            order.setStatus(ClearingOrder.OrderStatus.SETTLED);
            order.setSettlementTxHash(txHash.trim());
            ClearingOrder saved = clearingOrderRepository.save(order);
            log.warn("MANUAL clearing recovery SETTLED: orderId={}, actor={}, reason={}, txHash={}",
                    orderId, actor, reason, txHash.trim());
            return saved;
        }

        String reverseReference = orderId + ":REV";
        boolean reversalAlreadyExists = ledger.hasSettlementEntries(reverseReference);
        if (!reversalAlreadyExists) {
            ledger.reverseSettlement(order.getMerchantId(), order.getAmount(), orderId);
        }
        order.setStatus(ClearingOrder.OrderStatus.FAILED);
        ClearingOrder saved = clearingOrderRepository.save(order);
        log.warn("MANUAL clearing recovery FAILED_REVERSED: orderId={}, actor={}, reason={}, reversalAlreadyExisted={}",
                orderId, actor, reason, reversalAlreadyExists);
        return saved;
    }
}
