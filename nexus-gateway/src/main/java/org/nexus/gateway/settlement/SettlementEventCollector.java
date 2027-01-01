package org.nexus.gateway.settlement;

import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 结算事件采集器（Gateway → Settlement 数据桥，账务核心持久化）。
 *
 * <p>监听 {@link PaymentCompletedEvent}（由 OrchestrationService 支付成功后发布），
 * 将支付事件映射为 {@link ClearingOrder}（PENDING 状态）。</p>
 *
 * <p>持久化设计（双模式）：
 * <ul>
 *   <li><b>DB 模式</b>：{@code @Autowired(required=false)} 注入
 *       {@link ClearingOrderRepository}，PENDING 订单落库 {@code clearing_order} 表；
 *       {@link #drainStaging()} 查询 PENDING 批次并删除（复刻取出+清空语义）。
 *       重启不丢，调度器跨实例可见。</li>
 *   <li><b>内存模式</b>：无 repository 时保留原 staging 列表语义，
 *       供纯单元测试 {@code new SettlementEventCollector()} 使用，零破坏。</li>
 * </ul></p>
 *
 * <p>放置于 nexus-gateway 组合根的原因：nexus-settlement 是独立 composite build，
 * 不依赖 nexus-analytics（事件类所在模块）；而 gateway 同时依赖两者，
 * 是天然的事件桥接层。与 nexus-analytics 自身的 PaymentEventCollector
 * 监听同一事件，各自独立处理，互不干扰。</p>
 */
@Component
public class SettlementEventCollector {

    private static final Logger log = LoggerFactory.getLogger(SettlementEventCollector.class);

        /** 默认结算周期（无 SettlementCycleService 时回退，更安全的默认值） */
    private static final String DEFAULT_SETTLEMENT_CYCLE = "T1";

    /** 内存模式暂存（DB 模式下不使用） */
    private final List<ClearingOrder> stagingOrders = new CopyOnWriteArrayList<>();

    /** 清算订单仓储（null 则走内存模式） */
    private final ClearingOrderRepository clearingOrderRepository;

    /** 结算周期服务（null 则回退默认 T1，保证纯单测兼容） */
    private final SettlementCycleService settlementCycleService;

    private Ledger ledger;

    @Value("${nexus.settlement.stale-processing-seconds:1800}")
    private long staleProcessingSeconds = 1800;

    @Autowired(required = false)
    public void setLedger(Ledger ledger) {
        this.ledger = ledger;
    }

    /** 纯内存构造器（既有测试 new SettlementEventCollector() 走此路径） */
    public SettlementEventCollector() {
        this(null, null);
    }

    /**
     * 持久化构造器。repository 与 cycleService 由 Spring 容器提供；
     * {@code required=false} 保证无 JPA 环境的装配不失败。
     *
     * @param clearingOrderRepository 清算订单仓储（null 时回退内存模式）
     * @param settlementCycleService  结算周期服务（null 时回退默认 T1）
     */
    @Autowired
    public SettlementEventCollector(
            @Autowired(required = false) ClearingOrderRepository clearingOrderRepository,
            @Autowired(required = false) SettlementCycleService settlementCycleService) {
        this.clearingOrderRepository = clearingOrderRepository;
        this.settlementCycleService = settlementCycleService;
    }

    /**
     * 监听支付完成事件，映射为 ClearingOrder 并暂存（内存）或落库（DB）。
     *
     * @param event 支付完成事件
     */
    @EventListener
    public void onPaymentCompleted(PaymentCompletedEvent event) {
        if (event == null) {
            return;
        }
        if (clearingOrderRepository != null) {
            String orchestrationPaymentId = event.getOrchestrationPaymentId();
            boolean hasOrchestrationPaymentId = orchestrationPaymentId != null
                    && !orchestrationPaymentId.isBlank();
            if (hasOrchestrationPaymentId
                    && clearingOrderRepository.existsByOrchestrationPaymentId(
                            orchestrationPaymentId)) {
                log.info("Duplicate PaymentCompletedEvent ignored (clearing order already exists): orchestrationPaymentId={}",
                        orchestrationPaymentId);
                return;
            }
            // legacy 幂等检查只看 orchestration_payment_id IS NULL 的历史行：新行的 payment_id
            // 列同样写 hash，不限定会串到新行（PaymentOrder.id 撞上某编排支付的 hashCode
            // ⇒ 该订单清分单被当「重复」丢弃，商户已收款永不结算）。
            if (!hasOrchestrationPaymentId
                    && event.getPaymentId() != null
                    && clearingOrderRepository.existsByPaymentIdAndOrchestrationPaymentIdIsNull(
                            event.getPaymentId())) {
                log.info("Duplicate legacy PaymentCompletedEvent ignored (clearing order already exists): paymentId={}",
                        event.getPaymentId());
                return;
            }
        }
        ClearingOrder order = mapToClearingOrder(event);
        if (clearingOrderRepository != null) {
            try {
                clearingOrderRepository.save(order);
            } catch (org.springframework.dao.DataIntegrityViolationException duplicate) {
                // 查插分离的并发窗口：两路同 paymentId 事件并发到达时，第二个 save 撞
                // uk_clearing_order_orchestration_payment_id。唯一约束已兜住「不会插两条」，
                // 这里把良性重复按幂等处理（info 日志），不让 outbox 记一次失败再重试。
                log.info("Concurrent duplicate PaymentCompletedEvent collapsed by unique constraint: orchestrationPaymentId={}",
                        event.getOrchestrationPaymentId());
                return;
            }
        } else {
            stagingOrders.add(order);
        }
        log.info("Settlement event collected: orderId={}, paymentId={}, merchantId={}, amount={}, currency={}, latencyMs={}, costBps={}, persisted={}",
                order.getOrderId(), order.getPaymentId(), order.getMerchantId(),
                order.getAmount(), order.getCurrency(),
                order.getRoutingLatencyMs(), order.getCostBps(),
                clearingOrderRepository != null);
    }

    /**
     * 认领当前可结算的 PENDING 订单（供调度器定时调用）。
     *
     * <p>DB 模式：在行锁事务内把 PENDING 原子改为 {@link ClearingOrder.OrderStatus#PROCESSING}
     * 并保留行，不再删除。若进程在后续记账/动链中崩溃，订单行仍可审计和人工恢复；
     * 旧实现先 deleteAll 再结算，崩溃会静默丢失整批订单。配置了
     * {@link SettlementCycleService} 时只认领已达到 T+N 周期的订单，其余保持 PENDING。</p>
     *
     * <p>内存模式：仅为单测保留快照 + 清空语义（不改变既有断言），生产始终使用 DB 模式。</p>
     *
     * @return 本轮认领的订单（DB 模式为 PROCESSING；内存模式仍为 PENDING 快照）
     */
    @Transactional
    public List<ClearingOrder> drainStaging() {
        if (clearingOrderRepository != null) {
            recoverSafeStaleProcessing();
            // 用悲观写锁认领，而不是删除：处理失败/进程崩溃时订单仍留在 clearing_order。
            List<ClearingOrder> pending =
                    clearingOrderRepository.findByStatusForUpdate(ClearingOrder.OrderStatus.PENDING);
            List<ClearingOrder> eligible = new java.util.ArrayList<>();
            for (ClearingOrder order : pending) {
                if (isEligibleForSettlement(order)) {
                    order.setStatus(ClearingOrder.OrderStatus.PROCESSING);
                    order.setClaimedAt(Instant.now());
                    eligible.add(order);
                }
            }
            if (!eligible.isEmpty()) {
                clearingOrderRepository.saveAll(eligible);
            }
            return eligible;
        }
        List<ClearingOrder> drained = List.copyOf(stagingOrders);
        stagingOrders.clear();
        return drained;
    }

    /**
     * Reclaim only stale PROCESSING orders that have NO ledger entries for their
     * orderId. A crash before bookSettlement is then safe to rerun; any order
     * with ledger entries may already have been booked or broadcast and is left
     * for manual reconciliation (never auto-resubmitted).
     */
    private void recoverSafeStaleProcessing() {
        if (ledger == null) {
            return;
        }
        Instant cutoff = Instant.now().minusSeconds(staleProcessingSeconds);
        List<ClearingOrder> stale = clearingOrderRepository.findStaleProcessingForUpdate(
                ClearingOrder.OrderStatus.PROCESSING, cutoff);
        List<ClearingOrder> recovered = new java.util.ArrayList<>();
        for (ClearingOrder order : stale) {
            if (ledger.hasSettlementEntries(order.getOrderId())) {
                log.warn("Stale PROCESSING clearing order has ledger entries; manual reconciliation required: orderId={}",
                        order.getOrderId());
                continue;
            }
            order.setStatus(ClearingOrder.OrderStatus.PENDING);
            order.setClaimedAt(null);
            recovered.add(order);
            log.warn("Recovered stale PROCESSING clearing order with no ledger entries: orderId={}",
                    order.getOrderId());
        }
        if (!recovered.isEmpty()) {
            clearingOrderRepository.saveAll(recovered);
        }
    }

    /**
     * 查看当前 PENDING 订单数量（监控用，不清空）。
     *
     * @return PENDING 订单数
     */
    public int stagingSize() {
        if (clearingOrderRepository != null) {
            return clearingOrderRepository.findByStatus(ClearingOrder.OrderStatus.PENDING).size();
        }
        return stagingOrders.size();
    }

    /**
     * 事件 → 清算订单映射（包私有，供单元测试直接验证映射逻辑）。
     */
    ClearingOrder mapToClearingOrder(PaymentCompletedEvent event) {
        ClearingOrder order = new ClearingOrder();
        order.setOrderId("clr_" + UUID.randomUUID());
        order.setPaymentId(event.getPaymentId());
        order.setOrchestrationPaymentId(event.getOrchestrationPaymentId() != null
                && !event.getOrchestrationPaymentId().isBlank()
                ? event.getOrchestrationPaymentId() : null);
        order.setMerchantId(event.getMerchantId() != null ? event.getMerchantId().toString() : null);
        order.setAmount(event.getAmount());
        order.setCurrency(event.getCurrency());
        order.setChainTxHash(event.getChainTxHash());
        order.setConnectorId(event.getConnector());
        order.setRoutingLatencyMs(event.getLatencyMs());
        order.setCostBps(event.getCostBps());
        order.setPayerAddress(event.getPayerAddress());
        order.setPayeeAddress(event.getPayeeAddress());
        order.setSettlementCycle(resolveCycle(event.getMerchantId()));
        order.setStatus(ClearingOrder.OrderStatus.PENDING);
        order.setCreatedAt(event.getOccurredAt() != null ? event.getOccurredAt() : Instant.now());
        return order;
    }

    /**
     * 解析结算周期：优先使用 SettlementCycleService（按商户配置），
     * 无 service 时回退默认 T1（更安全的默认值）。
     */
    private String resolveCycle(Long merchantId) {
        if (settlementCycleService != null && merchantId != null) {
            return settlementCycleService.resolveSettlementCycle(merchantId);
        }
        return DEFAULT_SETTLEMENT_CYCLE;
    }

    /**
     * 周期到达判断。无 cycleService（纯单测）时全部放行；无法解析商户号/时间的订单
     * 保持 PENDING，宁可不自动结算也不越过 T+N 约束。
     */
    private boolean isEligibleForSettlement(ClearingOrder order) {
        if (settlementCycleService == null) {
            return true;
        }
        if (order.getMerchantId() == null) {
            return false;
        }
        long merchantId;
        try {
            merchantId = Long.parseLong(order.getMerchantId());
        } catch (NumberFormatException e) {
            log.warn("Settlement claim skipped: non-numeric merchantId, orderId={}, merchantId={}",
                    order.getOrderId(), order.getMerchantId());
            return false;
        }
        java.time.Instant paidAtInstant = order.getCreatedAt() != null
                ? order.getCreatedAt() : java.time.Instant.now();
        java.time.LocalDateTime paidAt = java.time.LocalDateTime.ofInstant(
                paidAtInstant, java.time.ZoneId.systemDefault());
        boolean eligible = settlementCycleService.isEligibleForSettlement(paidAt, merchantId);
        if (!eligible) {
            log.debug("Settlement claim deferred by cycle: orderId={}, merchantId={}, cycle={}",
                    order.getOrderId(), order.getMerchantId(), order.getSettlementCycle());
        }
        return eligible;
    }
}
