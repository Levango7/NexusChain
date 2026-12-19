package org.nexus.walletsvc.custody;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 自动 HOT→COLD 归集调度器（D Phase 1c，默认关闭）。
 *
 * <p>始终注册，但每次 tick 先由 {@link CustodyAutoSweepService#runOnce()} 检查
 * {@code nexus.custody.auto-sweep.enabled}；关闭时立即返回，不读库、不动钱。
 * 不用 {@code @ConditionalOnProperty}：避免它与 {@code @Value} 的布尔转换口径
 * 不一致（{@code 1/on/yes} 会让 service 认为已启用而 scheduler 未注册）。
 * 开关是启动期配置，修改后需重启（{@code @Value} 不随配置中心热刷新）。</p>
 *
 * <p>业务判定与状态机全在 {@link CustodyAutoSweepService}；本类只负责按固定间隔
 * 触发并把异常记入日志，绝不在异常后自行重试——同一小时桶的幂等键会让下一次 tick
 * 直接短路。</p>
 */
@Component
public class CustodyAutoSweepScheduler {

    private static final Logger log = LoggerFactory.getLogger(CustodyAutoSweepScheduler.class);

    private final CustodyAutoSweepService autoSweepService;

    public CustodyAutoSweepScheduler(CustodyAutoSweepService autoSweepService) {
        this.autoSweepService = autoSweepService;
    }

    @Scheduled(
            initialDelayString = "${nexus.custody.auto-sweep.initial-delay-ms:30000}",
            fixedDelayString = "${nexus.custody.auto-sweep.interval-ms:60000}")
    public void tick() {
        try {
            autoSweepService.runOnce().ifPresent(view ->
                    log.info("Auto sweep tick result: requestId={}, status={}",
                            view.requestId(), view.status()));
        } catch (RuntimeException e) {
            // 状态机已把可确认的结果写入 intent；这里只留日志，等人工或下一小时桶。
            log.error("Auto sweep tick failed; no automatic retry within this hour bucket", e);
        }
    }
}
