package org.nexus.gateway.compliance;

import org.nexus.gateway.audit.AuditLogService;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.settlement.reconciliation.ChainRecordSource;
import org.nexus.settlement.reconciliation.SettlementRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * E2: Automated on-chain reconciliation job.
 * 逐笔用本地 PAID 订单的 chainTxHash 查询链上状态（生产路径），
 * 或降级为与 {@link ChainRecordSource} 的引用集合比对（测试/无 RPC 环境）。
 * Runs every 10 minutes, reports missing counts to the audit log.
 *
 * <p>只扫描 {@code nexus.reconciliation.window-days}（默认 7 天）内创建的 PAID 订单，
 * 避免历史数据增长后演变为全表扫描（R19）。</p>
 */
@Service
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final AuditLogService auditLog;
    private final ObjectProvider<ChainRecordSource> chainRecordSourceProvider;

    private PaymentOrderRepository paymentOrderRepository;

    /** 逐笔链上状态查询；生产环境注入，测试/降级可走 ChainRecordSource。 */
    private ChainRpcClient chainRpcClient;

    @Autowired(required = false)
    public void setChainRpcClient(ChainRpcClient chainRpcClient) {
        this.chainRpcClient = chainRpcClient;
    }

    /** 对账扫描窗口（天），只扫描该窗口内创建的订单。 */
    @Value("${nexus.reconciliation.window-days:7}")
    private int windowDays = 7;

    /** 兼容构造（无数据源）：等价于传入 null provider，单测使用。 */
    public ReconciliationJob(AuditLogService auditLog) {
        this(auditLog, null);
    }

    @Autowired
    public ReconciliationJob(AuditLogService auditLog,
                             ObjectProvider<ChainRecordSource> chainRecordSourceProvider) {
        this.auditLog = auditLog;
        this.chainRecordSourceProvider = chainRecordSourceProvider;
    }

    @Autowired
    public void setPaymentOrderRepository(PaymentOrderRepository paymentOrderRepository) {
        this.paymentOrderRepository = paymentOrderRepository;
    }

    /**
     * Scheduled reconciliation: every 10 minutes.
     * Local PAID orders with a chain tx hash must appear in the on-chain record set.
     */
    @Scheduled(fixedRate = 600_000)
    @SchedulerLock(name = "reconciliationJob", lockAtMostFor = "PT9M", lockAtLeastFor = "PT1M")
    public void reconcile() {
        if (paymentOrderRepository == null) {
            log.warn("Reconciliation skipped: PaymentOrderRepository unavailable");
            return;
        }
        LocalDateTime windowStart = LocalDateTime.now().minusDays(Math.max(1, windowDays));
        List<PaymentOrder> paidOrders = paymentOrderRepository
                .findByStatusAndCreatedAtAfter(PaymentOrder.OrderStatus.PAID, windowStart);

        int checked = 0;
        int missing = 0;
        if (chainRpcClient != null) {
            // 首选逐笔查链：本地 PAID 订单的 txHash 必须能在链上确认为 CONFIRMED。
            // 不依赖 ClearingOrder/SettlementRecord 的标识域（其 orderId 是 clr_<uuid>，
            // 且只包含已结算单，未结算 PAID 会被全部误报）。
            for (PaymentOrder order : paidOrders) {
                String txHash = order.getChainTxHash();
                if (txHash == null || txHash.isBlank()) {
                    continue;
                }
                checked++;
                Map<String, Object> status;
                try {
                    status = chainRpcClient.getTransactionStatus(txHash);
                } catch (RuntimeException e) {
                    log.warn("Reconciliation chain query failed: orderId={}, txHash={}, error={}",
                            order.getId(), txHash, e.getMessage());
                    continue;
                }
                if (status == null) {
                    continue;
                }
                Object value = status.get("status");
                String chainStatus = value == null ? "" : String.valueOf(value);
                if (chainStatus.isBlank()) {
                    // 响应缺状态字段：无法核对，不当作缺失（避免误报）。
                    continue;
                }
                if (!"CONFIRMED".equalsIgnoreCase(chainStatus)
                        && !"SUCCESS".equalsIgnoreCase(chainStatus)) {
                    missing++;
                }
            }
        } else {
            ChainRecordSource source = chainRecordSourceProvider != null
                    ? chainRecordSourceProvider.getIfAvailable()
                    : null;
            if (source == null) {
                log.warn("Reconciliation skipped: neither ChainRpcClient nor ChainRecordSource available");
                return;
            }
            Set<String> chainReferences = new HashSet<>();
            List<SettlementRecord> chainRecords = source.fetchChainRecords();
            if (chainRecords != null) {
                for (SettlementRecord record : chainRecords) {
                    if (record != null && record.getReference() != null) {
                        chainReferences.add(record.getReference());
                    }
                }
            }
            for (PaymentOrder order : paidOrders) {
                if (order.getChainTxHash() == null || order.getChainTxHash().isBlank()
                        || order.getId() == null) {
                    continue;
                }
                checked++;
                if (!chainReferences.contains(String.valueOf(order.getId()))) {
                    missing++;
                }
            }
        }

        log.info("Reconciliation complete: windowDays={}, checked={}, missing={}",
                windowDays, checked, missing);
        if (missing > 0) {
            log.warn("Reconciliation found {} local PAID order(s) missing on chain", missing);
            auditLog.recordPayment(null, "RECON_CHAIN", "MISSING_ON_CHAIN:" + missing, "internal");
        }
    }
}