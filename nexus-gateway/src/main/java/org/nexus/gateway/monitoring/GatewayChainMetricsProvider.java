package org.nexus.gateway.monitoring;

import org.nexus.analytics.monitoring.ChainMetricsProvider;
import org.nexus.gateway.client.ChainRpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 基于 nexus-core RPC 的链上指标采集（2026-11-24，P0-RISK-02）。
 *
 * <p>只上报能够从节点真实读取的指标；无法测量的键（peerCount / syncLag /
 * propagationP95Ms / pendingCount）**不填默认值**，避免把「没有数据」伪装成
 * 「指标健康」。对应告警规则在缺键时不会命中，这是刻意行为——缺失即不可断言。
 *
 * <p>标记 {@link Primary} 以替换 analytics 模块内置的 InMemory 实现。
 */
@Component
@Primary
public class GatewayChainMetricsProvider implements ChainMetricsProvider {

    private static final Logger log = LoggerFactory.getLogger(GatewayChainMetricsProvider.class);

    private final ChainRpcClient chainRpcClient;

    public GatewayChainMetricsProvider(ChainRpcClient chainRpcClient) {
        this.chainRpcClient = chainRpcClient;
    }

    @Override
    public Map<String, Object> collectNodeHealth() {
        Map<String, Object> metrics = new HashMap<>();
        long height = safeBlockHeight();
        boolean reachable = height >= 0;
        metrics.put("rpcUp", reachable ? 1 : 0);
        metrics.put("online", reachable);
        if (reachable) {
            metrics.put("latestHeight", height);
        }
        return metrics;
    }

    @Override
    public Map<String, Object> collectBlockPropagation() {
        Map<String, Object> metrics = new HashMap<>();
        long height = safeBlockHeight();
        if (height >= 0) {
            metrics.put("lastBlockHeight", height);
        }
        return metrics;
    }

    @Override
    public Map<String, Object> collectMempool() {
        // core 当前未暴露内存池查询接口；不伪造 pendingCount。
        return Map.of();
    }

    private long safeBlockHeight() {
        try {
            return chainRpcClient.getBlockHeight();
        } catch (Exception e) {
            log.warn("Failed to read block height from nexus-core: {}", e.toString());
            return -1L;
        }
    }
}
