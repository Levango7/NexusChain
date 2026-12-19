package org.nexus.gateway.monitoring;

import jakarta.annotation.PreDestroy;
import org.nexus.analytics.monitoring.ChainMonitorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 链上监控生命周期绑定（2026-11-24，P0-RISK-02）。
 *
 * <p>此前 {@link ChainMonitorService#startAll()} 没有任何调用方，监控与告警
 * 实际从未运行。应用就绪后启动，关闭时停止采集线程。
 *
 * <p>可通过 {@code nexus.chain-monitor.enabled=false} 关闭（sandbox 集成测试
 * 默认关闭，避免后台线程干扰）。
 */
@Component
@ConditionalOnProperty(prefix = "nexus.chain-monitor", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class ChainMonitorLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ChainMonitorLifecycle.class);

    private final ChainMonitorService chainMonitorService;

    public ChainMonitorLifecycle(ChainMonitorService chainMonitorService) {
        this.chainMonitorService = chainMonitorService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        chainMonitorService.startAll();
        log.info("Chain monitor lifecycle started");
    }

    @PreDestroy
    public void stop() {
        chainMonitorService.stopAll();
    }
}
