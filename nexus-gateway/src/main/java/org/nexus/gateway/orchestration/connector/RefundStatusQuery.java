package org.nexus.gateway.orchestration.connector;

/**
 * Optional connector capability for reconciling a refund that the PSP accepted
 * asynchronously (e.g. WeChat PROCESSING). Returning pending means "still
 * unknown, retry later"; success/failure may finalize the orchestrated refund.
 */
public interface RefundStatusQuery {
    ConnectorRefundResult queryRefund(String connectorPaymentId, long amount);
}
