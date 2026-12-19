package org.nexus.sync;

import com.google.protobuf.ByteString;
import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.nexus.core.*;
import org.nexus.core.event.NewBlockMinedEvent;
import org.nexus.core.validate.BasicRule;
import org.nexus.core.validate.CheckPointRule;
import org.nexus.core.validate.Result;
import org.nexus.db.StateDB;
import org.nexus.p2p.*;
import org.nexus.p2p.entity.GetBlockQuery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;


/**
 * @author sal 1564319846@qq.com
 * nexus protocol block synchronize manager
 */
@Component
public class SyncManager implements Plugin, ApplicationListener<NewBlockMinedEvent> {
    private PeerServer server;
    private static final int CACHE_SIZE = 64;
    private static final Logger logger = LoggerFactory.getLogger(SyncManager.class);

    private ConcurrentMap<String, Boolean> proposalCache;

    @Value("${p2p.max-blocks-per-transfer}")
    private int maxBlocksPerTransfer;

    @Autowired
    private Block genesis;

    @Autowired
    private OrphanBlocksManager orphanBlocksManager;

    @Autowired
    private PendingBlocksManager pendingBlocksManager;

    @Autowired
    private BasicRule rule;

    @Autowired
    private StateDB stateDB;

    @Value("${nexus.consensus.allow-fork}")
    private boolean allowFork;

    @Value("${nexus.consensus.blocks-per-era}")
    private int blocksPerEra;

    /**
     * 最终性投票广播器（ADR-030 M_net 挂接点）。
     * 可选注入：未装配时投票消息仅记录日志，不进入 FinalityGadget。
     * @Lazy 打破循环依赖（FinalityCoordinator→Broadcaster→PeerServer→SyncManager→Broadcaster）
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private org.nexus.consensus.finality.net.FinalityVoteBroadcaster finalityVoteBroadcaster;

    /**
     * 验证人注册表（PLAN-001 步骤 2：跨节点验证人同步的落点）。
     * 收到 validator-set 广播消息时幂等注册对端验证人。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.nexus.consensus.pos.ValidatorRegistry validatorRegistry;

    /**
     * 质押账本（PLAN-014 Phase 5 修复）：对端验证人注册时需要同步 seed 初始质押，
     * 否则 FinalityGadget 只统计本节点权重，单票即可伪造 100% 最终性。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.nexus.consensus.pos.StakingService stakingService;

    /**
     * 验证人集合持久化（PLAN-001 步骤 5：广播收到的验证人写共享表）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private org.nexus.consensus.finality.persistence.ValidatorSetPersistence validatorSetPersistence;

    // ==================== PLAN-001 签名扩展（切片 2）：验签 + 重放护栏 ====================

    /** 签名/重放决策器（无状态纯函数）。 */
    private final org.nexus.sync.validator.ValidatorSetMessageVerifier validatorSetMessageVerifier =
            new org.nexus.sync.validator.ValidatorSetMessageVerifier();

    /**
     * 签名强制模式开关（默认 false = 迁移窗口兼容：未签名 v1 消息继续受理）。
     *
     * <p>置 true 后：未签名消息不受理。**启用前提**：全部发送方已升级且
     * 解决了全表回放消息无签名的问题（当前回放消息为无签名——enforce 下会被
     * 丢弃，影响晚加入节点补历史）。</p>
     */
    @org.springframework.beans.factory.annotation.Value("${nexus.consensus.validator-set.signature.enforce:false}")
    private boolean validatorSetSignatureEnforce;

    /**
     * 进程内重放水位（address -> 已见最大 nonce）。
     *
     * <p>与 {@code validators_synced.nonce}（持久层）取 max 使用：内存层覆盖
     * 「无库/库暂不可用」窗口与 remove 后的墓碑语义（行被删但水位仍需
     * 防历史重放），持久层覆盖重启恢复。仅**验签通过**的消息推进水位——
     * 未签名消息不得推进（否则可用无签名消息抢占水位、阻塞合法签名消息）。</p>
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> validatorSetNonceWatermark =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 读取某地址的重放水位（内存 ∪ 持久层，取 max）。 */
    private long lastSeenValidatorNonce(String address) {
        long mem = validatorSetNonceWatermark.getOrDefault(address, 0L);
        long db = 0L;
        if (validatorSetPersistence != null) {
            db = validatorSetPersistence.lastNonce(address);
        }
        return Math.max(mem, db);
    }

    /** 推进某地址的重放水位（仅验签通过后调用）。 */
    private void rememberValidatorNonce(String address, long nonce) {
        if (address == null || nonce <= 0L) {
            return;
        }
        validatorSetNonceWatermark.merge(address, nonce, Math::max);
    }

    // ==================== PLAN-033：grpc 大缺口追块加速（切片 A） ====================

    /** 加速门槛：差距 > maxBlocksPerTransfer × 此倍数时启用 5s 级对账。 */
    private static final int ACCEL_CATCHUP_GAP_WINDOWS = 2;

    /** 在途窗口超时（视为丢响应，允许重新对账）。 */
    private static final long CATCHUP_INFLIGHT_TIMEOUT_MILLIS = 20_000L;

    /** 连续零推进轮次上限（超过则暂停加速 60s，防打转热循环）。 */
    private static final int MAX_CATCHUP_STALL = 5;

    private static final long CATCHUP_STALL_PAUSE_MILLIS = 60_000L;

    /** 在途窗口标记：请求已发出、响应尚未完成（避免重复拉同一窗口）。 */
    private final java.util.concurrent.atomic.AtomicBoolean catchUpRequestInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 在途窗口的请求上界、发出时刻、请求起点（完成/部分完成判定用）。 */
    private volatile long catchUpWindowStop = 0L;
    private volatile long catchUpIssuedAtMillis = 0L;
    private volatile long catchUpRequestedFrom = -1L;

    /** 防打转：连续零推进计数（原子自增，SpotBugs VO_VOLATILE_INCREMENT）/ 上次 best / 暂停截止。 */
    private final java.util.concurrent.atomic.AtomicInteger catchUpStallCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long catchUpLastBest = -1L;
    private volatile long catchUpPausedUntilMillis = 0L;

    /** 已知对端最高区块高度（PLAN-002：本地出块抑制依据，volatile 跨线程可见）。 */
    private volatile long knownMaxPeerHeight = 0;

    /**
     * 追赶快照（PLAN-033 切片 B）：供 {@code GET /consensus/catch-up} 只读端点使用。
     *
     * <p><b>为什么不扩展 /consensus/status</b>：那是 rest 对端的协议对象
     * （{@code ConsensuEntity.Status}），加字段会动协议；观测另开只读端点。
     * 字段含义见方案文档 §切片 B。</p>
     */
    public java.util.Map<String, Object> catchUpSnapshot() {
        long now = System.currentTimeMillis();
        long local = 0L;
        try {
            local = stateDB.getBestBlock().nHeight;
        } catch (RuntimeException ignored) {
            // 库异常时上报 local=0，不因观测把故障放大
        }
        long peer = knownMaxPeerHeight;
        long gap = Math.max(0L, peer - local);
        boolean requesting = catchUpRequestInFlight.get();
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("localHeight", local);
        m.put("peerHeight", peer);
        m.put("gap", gap);
        m.put("windowRequested", requesting);
        m.put("windowStop", catchUpWindowStop);
        m.put("windowAgeMillis", requesting ? Math.max(0L, now - catchUpIssuedAtMillis) : 0L);
        m.put("accelerationPaused", now < catchUpPausedUntilMillis);
        m.put("stallCount", (long) catchUpStallCount.get());
        m.put("validators", validatorRegistrySnapshot());
        return m;
    }

    /**
     * 验证人注册表的只读摘要（观测用；PLAN-049）。
     *
     * <p><b>为什么只观测不动数据</b>：注册表是共识安全边界（PLAN-047 实测：
     * 混入第 4 个僵死验证人 ⇒ 2/3 门限不可达 ⇒ 全网最终性冻结而链继续出块）。
     * 自动剔除需要"多久没出现算僵死"的 SLA 输入 + 验证人集消息签名化
     * （PLAN-001：未签名时任何对端可伪造 remove）——两项都未就绪，因此本切片
     * 只做"可被发现"：把 ACTIVE/INACTIVE 计数与地址列表暴露到既有只读端点，
     * 由运维按 runbook 处置。</p>
     *
     * <p>注册表未装配（{@code validatorRegistry == null}）时返回
     * {@code {"enabled": false}}，不用 0 冒充。</p>
     */
    private java.util.Map<String, Object> validatorRegistrySnapshot() {
        java.util.Map<String, Object> v = new java.util.LinkedHashMap<>();
        if (validatorRegistry == null) {
            v.put("enabled", false);
            return v;
        }
        java.util.List<org.nexus.consensus.pos.Validator> all = validatorRegistry.getAllValidators();
        java.util.List<String> active = new java.util.ArrayList<>();
        java.util.List<String> inactive = new java.util.ArrayList<>();
        for (org.nexus.consensus.pos.Validator validator : all) {
            if (validator.getStatus() == org.nexus.consensus.pos.ValidatorStatus.ACTIVE) {
                active.add(validator.getAddress());
            } else {
                inactive.add(validator.getAddress());
            }
        }
        java.util.Collections.sort(active);
        java.util.Collections.sort(inactive);
        v.put("enabled", true);
        v.put("total", all.size());
        v.put("active", active.size());
        v.put("inactive", inactive.size());
        v.put("capacity", validatorRegistry.getMaxValidators());
        v.put("activeAddresses", active);
        v.put("inactiveAddresses", inactive);
        return v;
    }

    /**
     * 已知对端最高高度。供 PosMiningScheduler 在出块前比较：
     * 若本节点落后于对端，应抑制本地出块以跟随更长链（避免分叉持续）。
     */
    public long getKnownMaxPeerHeight() {
        return knownMaxPeerHeight;
    }

    @Autowired
    private CheckPointRule checkPointRule;

    /**
     * 区块来源追踪（PLAN-014 Phase 2）：记录 P2P 收块入口的 区块 → 对端 映射，
     * 供状态根不一致处置阶段按高度反查对端拉黑（可选注入，单测可为空）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BlockOriginTracker blockOriginTracker;

    public SyncManager() {
        this.proposalCache = new ConcurrentLinkedHashMap.Builder<String, Boolean>().maximumWeightedCapacity(CACHE_SIZE).build();
    }

    @Override
    public void onMessage(Context context, PeerServer server) {
        switch (context.getPayload().getCode()) {
            case GET_STATUS:
                onGetStatus(context, server);
                return;
            case STATUS:
                onStatus(context, server);
                return;
            case GET_BLOCKS:
                onGetBlocks(context, server);
                return;
            case BLOCKS:
                onBlocks(context, server);
                return;
            case TRANSACTIONS:
                onTransactions(context, server);
                return;
            case PROPOSAL:
                onProposal(context, server);
        }
    }

    @Override
    public void onStart(PeerServer server) {
        this.server = server;
    }

    @Scheduled(fixedRate = 30 * 1000)
    public void getStatus() {
        dialStatusToRandomPeer();
    }

    /**
     * PLAN-033（切片 A）：大缺口时的 5s 级追块加速。
     *
     * <p>问题（量化）：常规 `getStatus()` 每 30s 只做一次"随机单 peer 对账"，
     * 窗口（≤{@code maxBlocksPerTransfer}）到达后**不续拉**——大缺口时实际吞吐
     * ~10–24 块/分 < 出块 ~26 块/分，永不收敛（PLAN-027 §六 边界）。</p>
     *
     * <p>做法：差距 > 2×窗口 且无在途窗口（或在途超时）时，提前拨 GetStatus
     * ——对端响应触发 {@code onStatus} → 请求下一个窗口，形成"顺序窗口流水线"，
     * 在途 ≤1（{@code catchUpRequestInFlight}），不并发、不乱序；常规 30s 周期
     * 保持不变（冷启动/掉线恢复兜底）。</p>
     *
     * <p>防打转：连续 {@value #MAX_CATCHUP_STALL} 轮 best 未推进 → 暂停加速
     * {@value #CATCHUP_STALL_PAUSE_MILLIS} ms（限频 WARN；常规周期仍在跑）。</p>
     */
    @Scheduled(fixedDelay = 5_000)
    public void acceleratedCatchUp() {
        if (server == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < catchUpPausedUntilMillis) {
            return;
        }
        long best = stateDB.getBestBlock().nHeight;
        long target = knownMaxPeerHeight;
        if (!shouldAccelerateCatchUp(best, target, catchUpRequestInFlight.get(),
                catchUpIssuedAtMillis, now)) {
            return;
        }
        if (best == catchUpLastBest) {
            catchUpStallCount.incrementAndGet();
        } else {
            catchUpStallCount.set(0);
            catchUpLastBest = best;
        }
        int stallCount = catchUpStallCount.get();
        if (stallCount > MAX_CATCHUP_STALL) {
            logger.warn("accelerated catch-up paused: {} consecutive rounds without progress (best={}, target={})",
                    stallCount, best, target);
            catchUpPausedUntilMillis = now + CATCHUP_STALL_PAUSE_MILLIS;
            catchUpStallCount.set(0);
            return;
        }
        dialStatusToRandomPeer();
    }

    /**
     * 加速判定（纯函数，单测锁定）：差距超阈值且（无在途 或 在途超时）⇒ true。
     */
    boolean shouldAccelerateCatchUp(long localBest, long target, boolean inFlight,
                                    long issuedAtMillis, long nowMillis) {
        if (target - localBest <= (long) maxBlocksPerTransfer * ACCEL_CATCHUP_GAP_WINDOWS) {
            return false;
        }
        if (!inFlight) {
            return true;
        }
        return nowMillis - issuedAtMillis > CATCHUP_INFLIGHT_TIMEOUT_MILLIS;
    }

    /** 状态对账主体（30s 常规周期与 5s 加速周期共用；行为与旧实现逐行一致）。 */
    private void dialStatusToRandomPeer() {
        if (server == null) {
            return;
        }
        // check checkpoint in db
        Result result = checkPointRule.validateDBCheckPoint();
        if (!result.isSuccess()) {
            logger.info("cannot try to fetch block, reason: " + result.getMessage());
            return;
        }
        List<Peer> ps = server.getPeers();
        if (ps == null || ps.size() == 0) {
            return;
        }
        int index = Math.abs(ThreadLocalRandom.current().nextInt()) % ps.size();

        server.dial(ps.get(index), NexusChainOuterClass.GetStatus.newBuilder().build());
        for (Block b : orphanBlocksManager.getInitials()) {
            long startHeight = b.nHeight - blocksPerEra * 2 + 1;
            if (startHeight <= 0) {
                startHeight = 1;
            }
            NexusChainOuterClass.GetBlocks getBlocks = NexusChainOuterClass.GetBlocks.newBuilder()
                    .setClipDirection(NexusChainOuterClass.ClipDirection.CLIP_INITIAL)
                    .setStartHeight(startHeight)
                    .setStopHeight(b.nHeight).build();
            logger.info("sync orphans: try to fetch block start from " + getBlocks.getStartHeight() + " stop at " + getBlocks.getStopHeight());
            server.dial(ps.get(index), getBlocks);
        }
    }

    /**
     * PLAN-036：单条 GetBlocks 响应的体积预算（3MB）。
     *
     * <p>取值依据：{@code Util} 的分片阈值是 4MB−128KB=3.5MB，gRPC 客户端默认入站
     * 上限 4MB；取 3MB 给 Message 包装/编码开销留裕量。</p>
     */
    private static final long MAX_BLOCKS_MESSAGE_BUDGET = 3L * 1024 * 1024;

    private void onGetBlocks(Context context, PeerServer server) {
        NexusChainOuterClass.GetBlocks getBlocks = context.getPayload().getGetBlocks();
        GetBlockQuery query = new GetBlockQuery(getBlocks.getStartHeight(), getBlocks.getStopHeight()).clip(maxBlocksPerTransfer, getBlocks.getClipDirection() == NexusChainOuterClass.ClipDirection.CLIP_INITIAL);

        logger.info("get blocks received start height = " + query.start + " stop height = " + query.stop);
        List<Block> blocksToSend = stateDB.getBlocks(query.start, query.stop, maxBlocksPerTransfer, getBlocks.getClipDirectionValue() > 0);
        if (blocksToSend == null || blocksToSend.size() == 0) {
            return;
        }
        // PLAN-036：按序列化体积二次裁剪，保证**整个响应单消息**沿入站通道回送。
        // 旧实现把超限响应 `Util.split` 成多片，只有第 1 片走 `context.response`
        // （入站通道），其余片 `server.dial(remote)` **回拨**——星型拓扑下 A→B 拨号
        // 必失败，请求方永远只收到 1 片 ⇒ 窗口反复请求同一区间、缺口停住
        // （多机实测：B 卡 13955，窗口 [13955..14210] 每 30s 重请求）。
        // 超限尾部留在库里，由请求方下一轮窗口（30s 常规 / 5s 加速）带走。
        List<Block> sized = capBySize(blocksToSend,
                b -> Utils.encodeBlock(b).getSerializedSize(), MAX_BLOCKS_MESSAGE_BUDGET);
        NexusChainOuterClass.Blocks resp = NexusChainOuterClass.Blocks.newBuilder()
                .addAllBlocks(Utils.encodeBlocks(sized)).build();
        if (resp.getSerializedSize() > MAX_BLOCKS_MESSAGE_BUDGET) {
            // 单块就超预算：serve 不了（不降级为多片回拨——那在星型拓扑下必丢失）。
            logger.warn("get blocks skipped: first block at height {} alone exceeds message budget ({} bytes > {})",
                    sized.get(0).nHeight, resp.getSerializedSize(), MAX_BLOCKS_MESSAGE_BUDGET);
            return;
        }
        if (sized.size() < blocksToSend.size()) {
            logger.info("get blocks size-capped: serving {} of {} blocks in this window (budget {} bytes)",
                    sized.size(), blocksToSend.size(), MAX_BLOCKS_MESSAGE_BUDGET);
        }
        context.response(resp);
    }

    /**
     * 按序列化体积裁剪（保持顺序；首块必留——单块超限由调用方告警处理）。
     * 纯函数，便于单测（尺寸由 {@code sizeOf} 注入）。
     */
    static List<Block> capBySize(List<Block> blocks, java.util.function.ToIntFunction<Block> sizeOf,
                                 long budget) {
        List<Block> out = new ArrayList<>();
        long total = 0;
        for (Block b : blocks) {
            int sz = sizeOf.applyAsInt(b);
            if (!out.isEmpty() && total + sz > budget) {
                break;
            }
            out.add(b);
            total += sz;
        }
        return out;
    }

    private void onBlocks(Context context, PeerServer server) {
        NexusChainOuterClass.Blocks blocksMessage = context.getPayload().getBlocks();
        List<Block> blocks = Utils.parseBlocks(blocksMessage.getBlocksList());
        if (blockOriginTracker != null) {
            Peer remote = context.getPayload().getRemote();
            for (Block b : blocks) {
                blockOriginTracker.record(b, remote);
            }
        }
        receiveBlocks(blocks);
    }

    /**
     * 处理收到的单条交易（TRANSACTIONS code）。
     *
     * <p>NexFinality M_net：筛出 {@code transaction_type == VOTE} 且 payload 带投票魔数的交易，
     * 解码后注入 {@link org.nexus.consensus.finality.net.FinalityVoteBroadcaster}；
     * 其余交易交由原有交易流程（此处暂不接管既有管道）。</p>
     */
    private void onTransactions(Context context, PeerServer server) {
        if (finalityVoteBroadcaster == null) {
            return;
        }
        // 广播容器为 Transactions（复数），遍历其中 VOTE 类型交易
        NexusChainOuterClass.Transactions txs = context.getPayload().getTransactions();
        if (txs == null) {
            return;
        }
        for (NexusChainOuterClass.Transaction tx : txs.getTransactionsList()) {
            byte[] payload = tx.getPayload().toByteArray();
            // PLAN-001：验证人集合广播消息（魔数 0x56）优先分流
            if (org.nexus.consensus.finality.net.ValidatorSetCodec.isValidatorSetPayload(payload)) {
                handleValidatorSet(payload);
                continue;
            }
            if (tx.getTransactionType() != NexusChainOuterClass.TransactionType.VOTE) {
                continue;
            }
            // PLAN-057 第 8 处：补票**响应标记**（0x5C）单独分流——它不是投票，
            // 不能被当成票投递（老节点不认识 0x5C，按 isVotePayload=false 丢弃）。
            if (org.nexus.consensus.finality.net.FinalityVoteSyncCodec.isResponsePayload(payload)) {
                finalityVoteBroadcaster.onVoteSyncResponse(payload);
                continue;
            }
            // PLAN-025：补票请求（魔数 0x5B）与投票（0x5A）复用 VOTE 交易类型，按载荷魔数分流。
            // 老节点收到 0x5B 会因 isVotePayload 为 false 而丢弃 —— 向后兼容（只是不补票）。
            if (org.nexus.consensus.finality.net.FinalityVoteP2PCodec.isVotePayload(payload)
                    || org.nexus.consensus.finality.net.FinalityVoteSyncCodec.isSyncPayload(payload)) {
                finalityVoteBroadcaster.onVoteReceived(payload);
            }
        }
    }

    /**
     * 处理验证人集合广播（PLAN-001 步骤 2）：幂等注册对端验证人。
     * 非活跃注册表未装配时跳过（单测/无共识节点）。
     */
    private void handleValidatorSet(byte[] payload) {
        org.nexus.consensus.finality.net.ValidatorSetCodec.ValidatorSetMessage msg =
                org.nexus.consensus.finality.net.ValidatorSetCodec.decode(payload);
        if (msg == null || msg.address() == null || msg.address().isEmpty()) {
            logger.warn("Malformed validator-set message (dropped)");
            return;
        }
        if (validatorRegistry == null) {
            return;
        }
        // PLAN-001 签名扩展（切片 2）：先验签 + 重放护栏，再进注册路径。
        // remove 消息不带公钥，验签密钥从本地注册表解析（未登记的 remove 无法验证 → 丢弃）。
        String registeredPubKey = null;
        if (!msg.isAdd() && msg.hasSignature()) {
            org.nexus.consensus.pos.Validator registered = validatorRegistry.getValidator(msg.address());
            registeredPubKey = registered == null ? null : registered.getPublicKey();
        }
        org.nexus.sync.validator.ValidatorSetMessageVerifier.Result sigResult =
                validatorSetMessageVerifier.decide(
                        msg, registeredPubKey, lastSeenValidatorNonce(msg.address()),
                        validatorSetSignatureEnforce);
        if (sigResult.decision()
                == org.nexus.sync.validator.ValidatorSetMessageVerifier.Decision.DROP_BAD_SIGNATURE
                || sigResult.decision()
                == org.nexus.sync.validator.ValidatorSetMessageVerifier.Decision.DROP_UNSIGNED) {
            logger.warn("Validator-set message dropped ({}): address={}, detail={}",
                    sigResult.decision(), msg.address(), sigResult.detail());
            return;
        }
        if (sigResult.decision()
                == org.nexus.sync.validator.ValidatorSetMessageVerifier.Decision.DROP_REPLAY) {
            logger.info("Validator-set message dropped (replay): address={}, {}",
                    msg.address(), sigResult.detail());
            return;
        }
        try {
            boolean mutated;
            if (msg.isAdd()) {
                if (msg.publicKey() == null || msg.stakeAmount() == null) {
                    logger.warn("Validator-set add missing pubkey/stake (dropped): {}", msg.address());
                    return;
                }
                java.math.BigDecimal stake = new java.math.BigDecimal(msg.stakeAmount());
                // 先 seed 账本，再注册：seedStake 只填账本，不会把注册表质押重复累加。
                if (stakingService != null) {
                    stakingService.seedStake(msg.address(), stake);
                }
                boolean ok = validatorRegistry.register(
                        msg.address(), msg.publicKey(), stake, 0.1);
                // PLAN-001 步骤 5：广播收到的验证人也写共享表（落库重放）。
                // 切片 2：带 nonce 落库（只增不减），供重启后的重放护栏使用。
                // 切片 4：签名载荷原文（base64）落库——全表回放逐字节复用（enforce 前置）。
                if (validatorSetPersistence != null) {
                    String storedPayload = msg.hasSignature()
                            ? java.util.Base64.getEncoder().encodeToString(payload) : null;
                    validatorSetPersistence.upsert(
                            msg.address(), msg.publicKey(), stake, msg.nonce(), storedPayload);
                }
                logger.info("Validator-set add: address={} registered={} (via P2P)", msg.address(), ok);
                mutated = true;
            } else {
                boolean ok = validatorRegistry.unregister(msg.address());
                if (validatorSetPersistence != null) {
                    validatorSetPersistence.remove(msg.address());
                }
                logger.info("Validator-set remove: address={} removed={} (via P2P)", msg.address(), ok);
                mutated = true;
            }
            if (mutated) {
                relayValidatorSet(payload);
                // 仅验签通过的消息推进水位（remove 的库行已删，内存水位兜底防历史重放）。
                if (sigResult.decision()
                        == org.nexus.sync.validator.ValidatorSetMessageVerifier.Decision.ACCEPT_SIGNED) {
                    rememberValidatorNonce(msg.address(), msg.nonce());
                }
            }
        } catch (RuntimeException e) {
            logger.error("Validator-set apply failed: address={}, error={}", msg.address(), e.getMessage());
        }
    }

    // ==================== PLAN-030（F1）：验证人集中继与全表回放 ====================

    /** 已转发 validator-set 载荷指纹容量（LRU，防环/防风暴）。 */
    private static final int VALIDATOR_SET_RELAY_CACHE_SIZE = 512;

    /** 一次全表回放最多携带的验证人数（防超大集合撑爆单条消息）。 */
    private static final int MAX_VALIDATORS_PER_REPLAY = 64;

    /** 已转发 validator-set 载荷指纹（内容寻址；第二次遇到即停止转发 → 回声两跳内收敛）。 */
    private final ConcurrentMap<String, Boolean> validatorSetRelayCache =
            new ConcurrentLinkedHashMap.Builder<String, Boolean>()
                    .maximumWeightedCapacity(VALIDATOR_SET_RELAY_CACHE_SIZE).build();

    /**
     * PLAN-030（F1 修复）：把收到的 validator-set 消息转发给其余直连对端。
     *
     * <p>星型拓扑（C↔B 直连被防火墙挡，多机实证）下 validator-set 广播只达
     * 直连对端 ⇒ A 不转发时 C 的验证人永远到不了 B，C 提议的块在 B 处
     * {@code unknown proposer} 无法落库。按载荷内容指纹（SHA-256）去重：
     * 同一载荷每节点最多转发一次，回声自此两跳内收敛，无广播风暴。</p>
     */
    private void relayValidatorSet(byte[] payload) {
        if (server == null || payload == null || payload.length == 0) {
            return;
        }
        String fingerprint;
        try {
            fingerprint = org.apache.commons.codec.binary.Hex.encodeHexString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (java.security.NoSuchAlgorithmException e) {
            logger.warn("Validator-set relay skipped (SHA-256 unavailable): {}", e.getMessage());
            return;
        }
        if (validatorSetRelayCache.putIfAbsent(fingerprint, Boolean.TRUE) != null) {
            return;  // 已转发过 → 不再转发（防环）
        }
        try {
            server.broadcast(buildValidatorSetTransactions(payload));
            logger.info("Validator-set relayed to peers (bytes={})", payload.length);
        } catch (RuntimeException e) {
            logger.warn("Validator-set relay failed: {}", e.getMessage());
        }
    }

    /** 把 validator-set 载荷包装为单一 TRANSACTIONS 广播消息（与 Bootstrapper 同封装）。 */
    private static NexusChainOuterClass.Transactions buildValidatorSetTransactions(byte[] payload) {
        NexusChainOuterClass.Transaction tx = NexusChainOuterClass.Transaction.newBuilder()
                .setTransactionType(NexusChainOuterClass.TransactionType.VOTE)
                .setPayload(ByteString.copyFrom(payload))
                .build();
        return NexusChainOuterClass.Transactions.newBuilder()
                .addTransactions(tx)
                .build();
    }

    /**
     * PLAN-030（F1 修复）：把本节点注册表全量以 validator-set add 批量回放。
     *
     * <p>新/重启节点错过历史 add 广播后无人重放历史 ⇒ 永远缺后期加入的验证人
     * （多机实验中 B 的 C 缺行靠人工插行绕行的注脚）。挂接点为
     * {@link #onGetStatus}：对端每（默认 30s）咨询一次本节点状态时回放一次
     * 全表——3 节点规模每周期 3 条 add，损耗微小；超过
     * {@link #MAX_VALIDATORS_PER_REPLAY}（64）时截断并 warn。</p>
     *
     * <p><b>切片 4（回放签名语义）</b>：优先逐字节复用 {@code validators_synced}
     * 落库的**原始签名载荷**（{@link org.nexus.consensus.finality.persistence.ValidatorSetPersistence#loadSignedPayloads}）——
     * 回放消息同样带 nonce/签名、可过 {@code ValidatorSetMessageVerifier}
     * （这是 {@code enforce} 模式的启用前置）。无存量的老行（升级前注册、行内无
     * payload）退化为旧的**无签名重建**路径（兼容模式可受理；enforce 模式下会被
     * 接收端丢弃，待该验证人重启自宣后补齐）。</p>
     */
    /** 回放载荷构建结果（grpc 广播与 REST 分发共用；计数供日志/断言）。 */
    record ValidatorSetReplayPayloads(java.util.List<byte[]> payloads,
                                      int signedVerbatim, int legacyRebuilt) {
    }

    /**
     * 构建全表回放载荷（切片 4 抽取；PLAN-032：REST 分发与 grpc 广播同一来源，
     * 保证两条通道语义一致——存量载荷逐字节复用、老行退化重建）。
     */
    ValidatorSetReplayPayloads buildValidatorSetReplayPayloads() {
        if (validatorRegistry == null) {
            return new ValidatorSetReplayPayloads(java.util.Collections.emptyList(), 0, 0);
        }
        List<org.nexus.consensus.pos.Validator> validators = validatorRegistry.getAllValidators();
        if (validators == null || validators.isEmpty()) {
            return new ValidatorSetReplayPayloads(java.util.Collections.emptyList(), 0, 0);
        }
        List<org.nexus.consensus.pos.Validator> selected = validators.size() > MAX_VALIDATORS_PER_REPLAY
                ? validators.subList(0, MAX_VALIDATORS_PER_REPLAY)
                : validators;
        if (selected.size() < validators.size()) {
            logger.warn("Validator-set replay truncated: {} of {} validators (limit {})",
                    selected.size(), validators.size(), MAX_VALIDATORS_PER_REPLAY);
        }
        java.util.Map<String, String> storedPayloads = java.util.Collections.emptyMap();
        if (validatorSetPersistence != null) {
            storedPayloads = validatorSetPersistence.loadSignedPayloads(MAX_VALIDATORS_PER_REPLAY);
        }
        int signedReplayed = 0;
        int legacyRebuilt = 0;
        java.util.List<byte[]> payloads = new java.util.ArrayList<>(selected.size());
        for (org.nexus.consensus.pos.Validator v : selected) {
            if (v == null || v.getAddress() == null || v.getPublicKey() == null) {
                continue;
            }
            try {
                byte[] payload = null;
                String stored = storedPayloads.get(v.getAddress());
                if (stored != null) {
                    try {
                        payload = java.util.Base64.getDecoder().decode(stored);
                    } catch (IllegalArgumentException e) {
                        logger.warn("Validator-set replay stored payload undecodable ({}): {}",
                                v.getAddress(), e.getMessage());
                    }
                }
                if (payload != null && payload.length > 1
                        && org.nexus.consensus.finality.net.ValidatorSetCodec.isValidatorSetPayload(payload)) {
                    signedReplayed++;
                } else {
                    // 无存量/损坏：退化重建（无签名，老行为）
                    payload = org.nexus.consensus.finality.net.ValidatorSetCodec.encodeAdd(
                            v.getAddress(), v.getPublicKey(),
                            v.getStakeAmount() == null ? "0" : v.getStakeAmount().toPlainString());
                    legacyRebuilt++;
                }
                payloads.add(payload);
            } catch (RuntimeException e) {
                logger.warn("Validator-set replay row failed ({}): {}", v.getAddress(), e.getMessage());
            }
        }
        return new ValidatorSetReplayPayloads(payloads, signedReplayed, legacyRebuilt);
    }

    /**
     * REST 分发入口（PLAN-032）：返回全表回放载荷（只读构建，逐字节带签名）。
     * 供 {@code GET /consensus/validator-set} 使用——rest 形态没有 grpc P2P
     * 广播通道，验证人集经此 HTTP 端点分发（与 grpc 回放同一来源）。
     */
    public java.util.List<byte[]> validatorSetReplayPayloadsForRest() {
        return buildValidatorSetReplayPayloads().payloads();
    }

    /**
     * 处理单条 validator-set 载荷（PLAN-032）：rest 客户端经 HTTP 分发到达时，
     * 复用与 grpc 接收完全相同的处理路径（验签 + 重放护栏 + 幂等注册 + 落库）。
     */
    public void onValidatorSetPayload(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        handleValidatorSet(payload);
    }

    /** grpc 全表回放（原 replayValidatorSetTable，载荷构建已抽取共用）。 */
    void replayValidatorSetTable() {
        if (server == null) {
            return;
        }
        ValidatorSetReplayPayloads replay = buildValidatorSetReplayPayloads();
        if (replay.payloads().isEmpty()) {
            return;
        }
        NexusChainOuterClass.Transactions.Builder builder = NexusChainOuterClass.Transactions.newBuilder();
        for (byte[] payload : replay.payloads()) {
            builder.addTransactions(NexusChainOuterClass.Transaction.newBuilder()
                    .setTransactionType(NexusChainOuterClass.TransactionType.VOTE)
                    .setPayload(ByteString.copyFrom(payload))
                    .build());
        }
        try {
            server.broadcast(builder.build());
            logger.info("Validator-set full-table replay sent: {} validators ({} signed payloads verbatim, {} legacy rebuilt)",
                    replay.payloads().size(), replay.signedVerbatim(), replay.legacyRebuilt());
        } catch (RuntimeException e) {
            logger.warn("Validator-set replay failed: {}", e.getMessage());
        }
    }

    private void onProposal(Context context, PeerServer server) {
        if (!allowFork) {
            return;
        }
        NexusChainOuterClass.Proposal proposal = context.getPayload().getProposal();
        Block block = Utils.parseBlock(proposal.getBlock());
        if (blockOriginTracker != null) {
            blockOriginTracker.record(block, context.getPayload().getRemote());
        }
        if (proposalCache.containsKey(block.getHashHexString())) {
            return;
        }
        proposalCache.put(block.getHashHexString(), true);
        receiveBlocks(Collections.singletonList(block));
        context.relay();
    }

    private void onStatus(Context context, PeerServer server) {
        NexusChainOuterClass.Status status = context.getPayload().getStatus();
        Block best = stateDB.getBestBlock();

        // PLAN-002：记录已知对端最高高度（本地出块抑制依据）
        long peerHeight = status.getCurrentHeight();
        if (peerHeight > knownMaxPeerHeight) {
            knownMaxPeerHeight = peerHeight;
        }
        catchUpRequestedFrom = best.nHeight;

        // 拉黑创世区块不相同的节点
        if (!Arrays.equals(genesis.getHash(), status.getGenesisHash().toByteArray())) {
            context.block();
            context.exit();
            return;
        }

        if (status.getCurrentHeight() >= best.nHeight
                && !Arrays.equals(
                status.getBestBlockHash().toByteArray(), best.getHash())
        ) {
            long stopHeight = status.getCurrentHeight();
            if (stopHeight >= best.nHeight + maxBlocksPerTransfer) {
                stopHeight = best.nHeight + maxBlocksPerTransfer - 1;
            }
            GetBlockQuery getBlockQuery = new GetBlockQuery(best.nHeight, status.getCurrentHeight());
            getBlockQuery.clip(maxBlocksPerTransfer, false);
            NexusChainOuterClass.GetBlocks req = NexusChainOuterClass.GetBlocks.newBuilder()
                    .setStartHeight(getBlockQuery.start)
                    .setStopHeight(getBlockQuery.stop)
                    .setClipDirection(NexusChainOuterClass.ClipDirection.CLIP_TAIL).build();
            logger.info("require blocks start from " + req.getStartHeight() + " stop at " + req.getStopHeight());
            server.dial(context.getPayload().getRemote(), req);
            // PLAN-033（切片 A）：记录在途窗口——加速调度据此判定"响应完成/超时"，
            // 保证在途 ≤1（顺序窗口流水线，不并发、不乱序）。
            catchUpWindowStop = getBlockQuery.stop;
            catchUpIssuedAtMillis = System.currentTimeMillis();
            catchUpRequestInFlight.set(true);
        }
    }

    private void onGetStatus(Context context, PeerServer server) {
        Block best = stateDB.getBestBlock();
        NexusChainOuterClass.Status resp = NexusChainOuterClass.Status.newBuilder()
                .setBestBlockHash(ByteString.copyFrom(best.getHash()))
                .setCurrentHeight(best.nHeight)
                .setGenesisHash(ByteString.copyFrom(genesis.getHash()))
                .build();
        context.response(resp);
        // PLAN-030（F1）：对端咨询状态时回放本节点注册表全量 ——
        // 新/重启节点靠这把"迟到验证人"补齐（多机 B 的 C 缺行注脚）。
        replayValidatorSetTable();
    }

    private synchronized void receiveBlocks(List<Block> blocks) {
        logger.info("blocks received start from " + blocks.get(0).nHeight + " stop at " + blocks.get(blocks.size() - 1).nHeight);
        blocks = blocks.subList(0, maxBlocksPerTransfer > blocks.size() ? blocks.size() : maxBlocksPerTransfer);
        List<Block> validBlocks = new ArrayList<>();
        for (Block b : blocks) {
            if (b == null || b.nHeight == 0) {
                continue;
            }
            Result res = rule.validateBlock(b);
            if (!res.isSuccess()) {
                logger.error("invalid block received reason = " + res.getMessage());
                continue;
            }
            Result resCheckPointRule = checkPointRule.validateBlock(b);
            if (!resCheckPointRule.isSuccess()) {
                logger.error("invalid block received reason = " + res.getMessage());
                continue;
            }
            validBlocks.add(b);
        }
        if (validBlocks.size() > 0) {
            BlocksCache blocksWritable = orphanBlocksManager.removeAndCacheOrphans(validBlocks);
            pendingBlocksManager.addPendingBlocks(blocksWritable);
        }
        // PLAN-033（切片 A）+PLAN-036：在途窗口完成判定——本批最高高度到达/越过请求
        // 上界即视为完成；**部分窗口也算进展**（PLAN-036 体积裁剪后单次可能只送回
        // 一部分块，越过请求起点即算推进），允许加速调度续拉下一窗口。
        if (catchUpRequestInFlight.get() && blocks.size() > 0) {
            long receivedMax = blocks.get(blocks.size() - 1).nHeight;
            if (receivedMax >= catchUpWindowStop || receivedMax > catchUpRequestedFrom) {
                catchUpRequestInFlight.set(false);
            }
        }
    }

    @Override
    public void onApplicationEvent(NewBlockMinedEvent event) {
        if (server == null) {
            return;
        }
        proposalCache.put(event.getBlock().getHashHexString(), true);
        server.broadcast(NexusChainOuterClass.Proposal.newBuilder().setBlock(Utils.encodeBlock(event.getBlock())).build());
    }
}
