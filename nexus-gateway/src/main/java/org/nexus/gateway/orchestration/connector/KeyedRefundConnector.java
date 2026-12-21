package org.nexus.gateway.orchestration.connector;

/**
 * Optional connector capability for partial refunds: each refund request has a
 * unique, durable idempotency key (the orchestrated refund id), not one derived
 * from (payment, amount). Only connectors implementing this may receive partial
 * refunds through {@code OrchestratedRefundService}.
 */
public interface KeyedRefundConnector {
    ConnectorRefundResult refundWithKey(String connectorPaymentId, long amount, String refundRequestId);

    /**
     * Query a keyed (partial) refund. Default keeps it pending: connectors that
     * return keyed refunds asynchronously must override this.
     */
    default ConnectorRefundResult queryRefundWithKey(String connectorPaymentId, long amount,
                                                     String refundRequestId) {
        return ConnectorRefundResult.pending(null, null);
    }
}
