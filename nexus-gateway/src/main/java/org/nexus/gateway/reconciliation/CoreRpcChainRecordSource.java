package org.nexus.gateway.reconciliation;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.reconciliation.ChainRecordSource;
import org.nexus.settlement.reconciliation.SettlementRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 链上记录数据源（真实 core RPC 实现）。
 *
 * <p>对账的「外部侧」不再取本地回填视图，而是逐笔查询 nexus-core 的交易状态：
 * 本地已结算订单（{@code clearing_order.status=SETTLED} 且有
 * {@code settlement_tx_hash}）只在链上确认为 {@code CONFIRMED} 时才进入外部视图。
 * 因此本地有、链上无（或未确认）的结算会如实表现为对账差异，而不是被自回填掩盖。</p>
 *
 * <p><b>刻意不实现</b> {@link org.nexus.settlement.reconciliation.ChainRecordFeedable}：
 * {@code DefaultClearingEngine} 只对回填型数据源同步凭证，换成本实现即关闭自回填。</p>
 *
 * <p>单笔查询失败只跳过该笔并计数，绝不整体失败——对账是只读巡检，一笔链上异常
 * 不应让整轮报告失效。</p>
 */
public class CoreRpcChainRecordSource implements ChainRecordSource {

    private static final Logger log = LoggerFactory.getLogger(CoreRpcChainRecordSource.class);

    /** 对账差异计数（tag: reason），与告警规则约定的指标名一致。 */
    public static final String DISCREPANCIES_METRIC = "nexus.reconciliation.discrepancies";

    /** 本地有、链上不可见（未上链 / 交易不存在）。 */
    public static final String REASON_NOT_ON_CHAIN = "NOT_ON_CHAIN";
    /** 链上存在但状态与本地不一致（未确认/缺字段）。 */
    public static final String REASON_STATUS_MISMATCH = "STATUS_MISMATCH";
    /** 查询本身失败（RPC 异常/空响应）。 */
    public static final String REASON_QUERY_ERROR = "QUERY_ERROR";

    private static final String CHAIN_STATUS_CONFIRMED = "CONFIRMED";
    private static final String CHAIN_STATUS_NOT_FOUND = "NOT_FOUND";

    private final ClearingOrderRepository clearingOrderRepository;
    private final ChainRpcClient chainRpcClient;

    private final Counter notOnChain;
    private final Counter statusMismatch;
    private final Counter queryError;

    public CoreRpcChainRecordSource(ClearingOrderRepository clearingOrderRepository,
                                    ChainRpcClient chainRpcClient,
                                    MeterRegistry meterRegistry) {
        this.clearingOrderRepository = clearingOrderRepository;
        this.chainRpcClient = chainRpcClient;
        this.notOnChain = counter(meterRegistry, REASON_NOT_ON_CHAIN);
        this.statusMismatch = counter(meterRegistry, REASON_STATUS_MISMATCH);
        this.queryError = counter(meterRegistry, REASON_QUERY_ERROR);
    }

    private static Counter counter(MeterRegistry registry, String reason) {
        return Counter.builder(DISCREPANCIES_METRIC)
                .description("Reconciliation discrepancies detected against the on-chain view")
                .tag("reason", reason)
                .register(registry);
    }

    @Override
    public List<SettlementRecord> fetchChainRecords() {
        List<ClearingOrder> settledOrders = clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.SETTLED);
        List<SettlementRecord> chainRecords = new ArrayList<>(settledOrders.size());
        for (ClearingOrder order : settledOrders) {
            SettlementRecord record = toChainRecord(order);
            if (record != null) {
                chainRecords.add(record);
            }
        }
        return chainRecords;
    }

    /**
     * 用链上状态校验单笔本地结算订单；只有链上确认才产出外部视图记录。
     *
     * @return 链上确认的记录；链上不可见/未确认/无法查询时返回 null（该笔不计入外部侧）
     */
    private SettlementRecord toChainRecord(ClearingOrder order) {
        String txHash = order.getSettlementTxHash();
        if (txHash == null || txHash.isBlank()) {
            notOnChain.increment();
            log.warn("Reconciliation: settled order has no settlement txHash, treated as not on chain: orderId={}",
                    order.getOrderId());
            return null;
        }

        Map<String, Object> status;
        try {
            status = chainRpcClient.getTransactionStatus(txHash);
        } catch (RuntimeException e) {
            queryError.increment();
            log.warn("Reconciliation: chain status query failed, skipping: orderId={}, txHash={}, error={}",
                    order.getOrderId(), txHash, e.getMessage());
            return null;
        }
        if (status == null) {
            queryError.increment();
            log.warn("Reconciliation: empty chain status response, skipping: orderId={}, txHash={}",
                    order.getOrderId(), txHash);
            return null;
        }

        Object rawStatus = status.get("status");
        String chainStatus = rawStatus == null ? "" : String.valueOf(rawStatus);
        if (chainStatus.isBlank()) {
            // core 响应缺 status 字段：无法核对，按状态不一致计数并跳过
            statusMismatch.increment();
            log.warn("Reconciliation: chain status field missing, treated as mismatch: orderId={}, txHash={}, response={}",
                    order.getOrderId(), txHash, status);
            return null;
        }
        if (CHAIN_STATUS_NOT_FOUND.equals(chainStatus)) {
            notOnChain.increment();
            log.warn("Reconciliation: local settled order not found on chain: orderId={}, txHash={}",
                    order.getOrderId(), txHash);
            return null;
        }
        if (!CHAIN_STATUS_CONFIRMED.equals(chainStatus)) {
            statusMismatch.increment();
            log.warn("Reconciliation: chain status not confirmed: orderId={}, txHash={}, status={}",
                    order.getOrderId(), txHash, chainStatus);
            return null;
        }

        Instant recordedAt = order.getCreatedAt() != null ? order.getCreatedAt() : Instant.now();
        // 结算对账（DefaultReconciliationService）的本地账本 reference 是清算订单 ID，
        // 必须保持 orderId（clr_<uuid>）以维持既有对账契约；支付级对账在
        // ReconciliationJob 中直接用 chainTxHash 查询，不依赖本引用。
        return new SettlementRecord(order.getOrderId(), SettlementRecord.SOURCE_CHAIN,
                order.getAmount(), order.getCurrency(), recordedAt);
    }
}