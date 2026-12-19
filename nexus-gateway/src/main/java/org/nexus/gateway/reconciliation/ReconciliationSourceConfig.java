package org.nexus.gateway.reconciliation;

import io.micrometer.core.instrument.MeterRegistry;
import org.nexus.gateway.client.ChainRpcClient;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.reconciliation.ChainRecordSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 对账链上数据源接线。
 *
 * <p>放在 {@code reconciliation} 包内（而非 {@code config}）是为避免
 * {@code config → reconciliation} 的切片依赖，与既有 {@code audit → config}
 * 形成包循环。</p>
 */
@Configuration
public class ReconciliationSourceConfig {

    /**
     * 对账链上数据源（真实 core RPC 实现，默认）。
     *
     * <p>仅在 {@code nexus.reconciliation.source=core}（缺省即 core）时注册；
     * {@code memory} 时本 bean 不注册，容器中只剩 {@code InMemoryChainRecordSource}
     * （其 {@code @Component} 注册不受本 config 控制）。core 模式两者同时存在，
     * 故用 {@link Primary} 让按类型注入的 {@code ReconciliationService} 与
     * {@code DefaultClearingEngine} 选中真实实现——后者不实现
     * {@code ChainRecordFeedable}，结算引擎因此不再自回填。</p>
     */
    @Bean
    @Primary
    @ConditionalOnProperty(prefix = "nexus.reconciliation", name = "source",
            havingValue = "core", matchIfMissing = true)
    public ChainRecordSource coreRpcChainRecordSource(ClearingOrderRepository clearingOrderRepository,
                                                      ChainRpcClient chainRpcClient,
                                                      MeterRegistry meterRegistry) {
        return new CoreRpcChainRecordSource(clearingOrderRepository, chainRpcClient, meterRegistry);
    }
}