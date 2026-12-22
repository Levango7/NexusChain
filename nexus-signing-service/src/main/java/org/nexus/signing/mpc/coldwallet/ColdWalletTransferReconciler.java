package org.nexus.signing.mpc.coldwallet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 启动对账：把"活着但没人再推进"的归档会话标记为 FAILED。
 *
 * <p><b>要解决的问题</b>：CGGMP21 引擎的协议会话不跨进程重启存续。pod 在
 * init 之后、sign/broadcast 之前重启，会话就永远停在 PENDING/SIGNING——
 * 调用方轮询会一直看到"进行中"，而实际上再也不会前进；更糟的是 F4 已把
 * requestId 绑定到这个会话，重试只会回放一个死会话。</p>
 *
 * <p><b>为什么是 10 分钟而不是 5 分钟</b>：{@link ColdWalletTransferStore}
 * 每次状态写入都会刷新 {@code updated_at}（心跳）。只有心跳超过 10 分钟
 * 的会话才判定孤儿——3 副本同时启动时，不能把另一个副本正在签的会话误杀
 * （会话本身 5 分钟过期，10 分钟 > 5 分钟保证不会误伤活跃窗口）。</p>
 *
 * <p>失败不阻断启动：对账是记账修正，DB 不可用时其它路径本来也起不来；
 * 这里只告警，把问题留给监控，而不是让进程起不来。</p>
 */
@Component
public class ColdWalletTransferReconciler implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ColdWalletTransferReconciler.class);

    /** 心跳超过该时长仍停在 PENDING/SIGNING ⇒ 孤儿会话。 */
    static final Duration STALE_AFTER = Duration.ofMinutes(10);

    static final String LOST_REASON =
            "engine session lost on restart — re-init with a new requestId";

    private final ColdWalletTransferStore transferStore;

    public ColdWalletTransferReconciler(ColdWalletTransferStore transferStore) {
        this.transferStore = transferStore;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Instant cutoff = Instant.now().minus(STALE_AFTER);
            List<ColdWalletTransfer> stale = transferStore.findStale(
                    List.of(TransferStatus.PENDING, TransferStatus.SIGNING), cutoff);
            for (ColdWalletTransfer t : stale) {
                transferStore.markFailed(t.sessionId(), LOST_REASON, "reconciler");
                log.warn("Reconciled orphan cold-wallet transfer as FAILED: sessionId={}, "
                                + "requestId={}, lastStatus={}, updatedAt={}",
                        t.sessionId(), t.requestId(), t.status(), t.updatedAt());
            }
            if (!stale.isEmpty()) {
                log.warn("Cold-wallet startup reconciliation marked {} orphan transfer(s) FAILED",
                        stale.size());
            }
        } catch (RuntimeException e) {
            log.warn("Cold-wallet startup reconciliation skipped: {}", e.toString());
        }
    }
}
