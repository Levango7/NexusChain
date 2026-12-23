package org.nexus.walletsvc.approval;

import org.nexus.sdk.signing.ApprovalPolicy;
import org.nexus.sdk.wallet.WithdrawalRequest;

import java.math.BigDecimal;
import java.util.List;

/**
 * Withdrawal approval service interface driving the multi-approver withdrawal
 * workflow.
 *
 * <p>Lifecycle: a withdrawal is {@link #requestWithdrawal requested} in
 * {@link WithdrawalRequest.WithdrawalStatus#PENDING}, then accumulates
 * {@link #approve approvals} until {@code approvedCount >= requiredApprovers},
 * at which point it transitions to {@link WithdrawalRequest.WithdrawalStatus#APPROVED}
 * and can be {@link #executeApprovedWithdrawal executed} on-chain. A request
 * may also be {@link #reject rejected} before reaching the approval threshold.</p>
 *
 * <p>迁移历史：原位于 {@code org.nexus.wallet.wallet.approval.WithdrawalApprovalService}
 * （nexus-exchange-wallet），在 Phase 2 微服务化中迁移至 nexus-wallet-service
 * （新包 {@code org.nexus.walletsvc.approval}）。WithdrawalRequest DTO 已迁至
 * nexus-sdk 共享层（{@code org.nexus.sdk.wallet.WithdrawalRequest}）。</p>
 */
public interface WithdrawalApprovalService {

    /**
     * Request a withdrawal to the given address. The request enters PENDING
     * status with requiredApprovers determined by the {@link ApprovalPolicy}.
     *
     * @param to       target wallet address
     * @param amount   withdrawal amount
     * @param currency currency symbol
     * @return the created withdrawal request
     */
    WithdrawalRequest requestWithdrawal(String to, BigDecimal amount, String currency);

    /**
     * Record an approval from the given approver. When the approval threshold
     * is reached, the request transitions to APPROVED status.
     *
     * @param approvalId withdrawal request ID
     * @param approverId approver identifier
     * @return the updated withdrawal request
     * @throws WithdrawalNotFoundException no request exists for {@code approvalId} (HTTP 404)
     * @throws WithdrawalStateException    the request is not PENDING, or this approver
     *         already approved it (HTTP 409)
     */
    WithdrawalRequest approve(String approvalId, String approverId);

    /**
     * Reject the withdrawal request.
     *
     * @param approvalId withdrawal request ID
     * @param approverId approver identifier
     * @param reason     rejection reason
     * @return the updated withdrawal request in REJECTED status
     * @throws WithdrawalNotFoundException no request exists for {@code approvalId} (HTTP 404)
     * @throws WithdrawalStateException    the request is not PENDING (HTTP 409)
     */
    WithdrawalRequest reject(String approvalId, String approverId, String reason);

    /**
     * Execute an approved withdrawal on-chain.
     *
     * @param approvalId withdrawal request ID
     * @return the updated withdrawal request in EXECUTED (or FAILED) status
     * @throws WithdrawalNotFoundException no request exists for {@code approvalId} (HTTP 404)
     * @throws WithdrawalStateException    the request is neither APPROVED nor
     *         AWAITING_APPROVAL (HTTP 409)
     */
    WithdrawalRequest executeApprovedWithdrawal(String approvalId);

    /**
     * List withdrawal requests awaiting a decision (PENDING), newest first.
     *
     * <p>Added 2026-10-24: the controller previously exposed
     * approve/reject/execute but <b>no query endpoint</b> — an approver could
     * only learn about pending work through out-of-band notification
     * (email/IM), never from the system itself.</p>
     *
     * @return PENDING withdrawal requests ordered by creation time, newest first
     */
    List<WithdrawalRequest> listPending();

    /**
     * List withdrawal requests awaiting manual reconciliation
     * ({@code EXECUTED_UNVERIFIED}), newest first.
     *
     * <p>Added 2026-12-17: {@code EXECUTED_UNVERIFIED} deliberately is a
     * non-terminal state (broadcast may already have taken effect on chain), so
     * it must be surfaced to a human instead of being retried or squashed into
     * FAILED.</p>
     *
     * @return EXECUTED_UNVERIFIED withdrawal requests, newest first
     */
    List<WithdrawalRequest> listUnverified();

    /**
     * Record the manual reconciliation verdict for an {@code EXECUTED_UNVERIFIED}
     * withdrawal.
     *
     * <p>Only {@code EXECUTED_UNVERIFIED} may be reconciled, and only once
     * (state transition is claimed atomically):</p>
     * <ul>
     *   <li>{@code executed=true} → {@code EXECUTED}; {@code txHash} is mandatory
     *       (the on-chain proof the operator verified).</li>
     *   <li>{@code executed=false} → {@code FAILED}; {@code note} is mandatory
     *       (why it is safe to consider the transfer as not sent).</li>
     * </ul>
     *
     * @param approvalId withdrawal request ID
     * @param executed   true if the transfer did reach the chain
     * @param txHash     on-chain transaction hash (required when executed)
     * @param note       reconciliation note (required when not executed)
     * @param operatorId operator identity from the authenticated context
     * @return the reconciled withdrawal request
     * @throws WithdrawalNotFoundException no withdrawal request exists for {@code approvalId}
     *         (HTTP 404: the caller is probably using the wrong ID)
     * @throws WithdrawalStateException    the request exists but is not
     *         {@code EXECUTED_UNVERIFIED} any more (HTTP 409: already reconciled, or never executed)
     */
    WithdrawalRequest reconcileUnverified(String approvalId, boolean executed,
                                          String txHash, String note, String operatorId);

    /**
     * List the console action queue: PENDING, APPROVED, AWAITING_APPROVAL and
     * EXECUTING. /withdrawal/pending alone disappears an item as soon as it is
     * approved, which made the execute action unreachable from the UI.
     */
    List<WithdrawalRequest> listActionable();
}
