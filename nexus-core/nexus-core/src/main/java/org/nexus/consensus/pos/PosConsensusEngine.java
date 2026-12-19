package org.nexus.consensus.pos;

import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.nexus.consensus.pow.ConsensusConfig;
import org.nexus.consensus.pow.EconomicModel;
import org.nexus.consensus.pow.PackageMiner;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountStoreUnavailableException;
import org.nexus.core.account.Transaction;
import org.nexus.core.event.NewBlockMinedEvent;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.validate.MerkleRule;
import org.nexus.crypto.HashUtil;
import org.nexus.db.StateDB;
import org.nexus.encoding.BigEndian;
import org.nexus.keystore.crypto.KeyPair;
import org.nexus.keystore.crypto.ed25519.Ed25519DsaSigner;
import org.nexus.keystore.crypto.ed25519.Signature;
import org.nexus.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PoS 共识引擎。
 *
 * <p>集成验证人注册、质押、提案者选取、奖励分配与惩罚机制，
 * 是 PoS 共识的编排门面。实现 {@link PosConsensus} 接口。</p>
 *
 * <p>启用条件：{@code nexus.consensus.mode=pos}。默认（dpos）不会注入本引擎，
 * 避免空实现被误注入（曾经的 {@code @Primary} 静默地雷）。</p>
 *
 * <h3>出块流程</h3>
 * <ol>
 *   <li>从 {@link StateDB} 获取最新区块，计算新区块高度</li>
 *   <li>用 {@link PosProposer} 选取当前提案者（stake-weighted）</li>
 *   <li>构造 coinbase 交易（收款人为提案者 pubkeyHash）</li>
 *   <li>复用 {@link PackageMiner} 从交易池打包交易</li>
 *   <li>构造区块头（prevHash / height / time / merkleRoot / nBits）</li>
 *   <li>用节点 Ed25519 私钥签名区块头，签名写入 {@code nNonce}(r) + blockNotice(s)</li>
 *   <li>通过 {@link ApplicationContext} 发布 {@link NewBlockMinedEvent} 触发 P2P 广播</li>
 * </ol>
 *
 * <h3>校验链</h3>
 * <ol>
 *   <li>区块非空、coinbase 存在</li>
 *   <li>提案者 ∈ 活跃验证人集合（{@link ValidatorRegistry}）</li>
 *   <li>质押满足门槛（{@link StakingService}）</li>
 *   <li>时间窗口合法（区块时间在合理范围内）</li>
 *   <li>提案者未被罚没（{@link SlashingService} / {@link ValidatorStatus}）</li>
 *   <li>区块签名验证（Ed25519 公钥验签，<b>fail-closed</b>）：公钥缺失、
 *       验签失败、验签异常一律拒绝，不存在"降级放行"路径
 *       （v1.9.3 安全修复：此前任意伪造区块均可通过校验）</li>
 * </ol>
 *
 * <h3>密钥绑定（安全约束）</h3>
 * <p>节点签名密钥必须与某个已注册 Validator 的公钥对应，否则本节点
 * {@link #propose()} 恒返回 null（拒绝出块），产出的区块也无法通过其他
 * 节点的 fail-closed 验签。当前无参构造器默认生成随机密钥，生产部署必须
 * 通过 {@link #PosConsensusEngine(KeyPair, long)} 显式注入与注册验证人对应
 * 的密钥（keystore 加载接线为后续步骤）。</p>
 *
 * @since 1.2
 */
@Component
@ConditionalOnProperty(name = "nexus.consensus.mode", havingValue = "pos")
public class PosConsensusEngine implements PosConsensus {

    private static final Logger logger = LoggerFactory.getLogger(PosConsensusEngine.class);
    private static final long STORAGE_PAUSE_LOG_INTERVAL_MS = 10_000L;

    private final AtomicLong lastStoragePauseLogAt = new AtomicLong(0);

    /** 默认出块时间窗口（秒），与 nexus.consensus.block-interval 对齐 */
    private static final long DEFAULT_BLOCK_INTERVAL_SECONDS = 30L;

    /** 允许的区块时间漂移（秒），用于校验时间窗口 */
    private static final long MAX_TIME_DRIFT_SECONDS = 10L;

    @Autowired
    private ValidatorRegistry validatorRegistry;

    @Autowired
    private StakingService stakingService;

    @Autowired
    private PosProposer proposer;

    @Autowired
    private PosRewardDistributor rewardDistributor;

    @Autowired
    private SlashingService slashingService;

    @Autowired
    private StateDB stateDB;

    @Autowired
    private NexusChainBlockChain bc;

    @Autowired
    private PackageMiner packageMiner;

    @Autowired
    private MerkleRule merkleRule;

    @Autowired
    private EconomicModel economicModel;

    @Autowired
    private ConsensusConfig consensusConfig;

    @Autowired
    private ApplicationContext applicationContext;

    /**
     * 提案者选择策略（PLAN-001 步骤 4）：{@code random}（默认）或 {@code round-robin}。
     * Spring 配置优先；兼容 `-Dnexus.consensus.proposer-strategy` JVM 参数（真机传递）。
     */
    @org.springframework.beans.factory.annotation.Value("${nexus.consensus.proposer-strategy:random}")
    private String proposerStrategy;

    /**
     * PLAN-028 view-change：固定高度槽位无块超时（秒）。
     * 指定槽位的提案者在该时长内未产出区块（死亡/被抑制），按
     * {@code (height + round) % size} 顺序轮转至下一位提案者，恢复出块活性。
     * {@code 0} 禁用轮换（维持 PLAN-007 纯高度确定性语义）。
     * 包内可见仅供同包测试直改。
     */
    @org.springframework.beans.factory.annotation.Value("${nexus.consensus.slot-timeout-seconds:5}")
    long slotTimeoutSeconds = 5L;

    /** PLAN-028 view-change 视图状态：当前视图高度（-1 = 尚未初始化）。包内可见仅供同包测试拨表。 */
    volatile long viewHeight = -1L;

    /** PLAN-028 view-change 视图状态：当前轮次（0 = 常规槽位）。包内可见仅供同包测试拨表。 */
    volatile int viewRound = 0;

    /** PLAN-028 view-change 视图状态：本视图周期起点（绝对毫秒，防累积漂移）。包内可见仅供同包测试拨表。 */
    volatile long viewStartedAtMillis = 0L;

    /** PLAN-028 view-change 状态锁（propose() 每秒一次调用，竞争极低；仅保证三元组原子推进）。 */
    private final Object viewLock = new Object();

    /** 节点签名密钥对（Ed25519），用于对区块头签名（非 final 以便 @PostConstruct 用配置密钥替换）。 */
    private KeyPair signingKeyPair;

    /**
     * 节点签名密钥配置（PLAN-008 修复：原 System.getProperty 读不到 Spring 参数
     * `--nexus.consensus.validator-private-key=` → 引擎总是随机密钥，
     * 多节点无法预注册验证人）。现由 Spring 注入，与 bootstrapper 共用。
     */
    @org.springframework.beans.factory.annotation.Value("${nexus.consensus.validator-private-key:}")
    private String configuredValidatorPrivateKeyHex;

    /** 出块时间窗口（秒） */
    private final long blockIntervalSeconds;

    public PosConsensusEngine() {
        this(KeyPair.generateEd25519KeyPair(), DEFAULT_BLOCK_INTERVAL_SECONDS);
    }

    /**
     * Spring 装配后：若配置了 {@code nexus.consensus.validator-private-key}，
     * 用配置密钥替换随机密钥（节点重启后验证人地址稳定）。
     */
    @jakarta.annotation.PostConstruct
    public void applyConfiguredKey() {
        if (configuredValidatorPrivateKeyHex == null || configuredValidatorPrivateKeyHex.isEmpty()) {
            return;
        }
        try {
            byte[] privateKey = org.apache.commons.codec.binary.Hex.decodeHex(configuredValidatorPrivateKeyHex);
            org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters bcPriv =
                    new org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(privateKey, 0);
            byte[] publicKey = bcPriv.generatePublicKey().getEncoded();
            this.signingKeyPair = new KeyPair(publicKey, privateKey);
            logger.info("PosConsensusEngine: applied configured validator key (public={})",
                    Hex.encodeHexString(publicKey));
        } catch (RuntimeException | DecoderException e) {
            logger.warn("validator-private-key parse failed, keeping random key: {}", e.getMessage());
        }
    }

    public PosConsensusEngine(KeyPair signingKeyPair, long blockIntervalSeconds) {
        this.signingKeyPair = signingKeyPair;
        this.blockIntervalSeconds = blockIntervalSeconds;
        logger.info("PosConsensusEngine initialized with Ed25519 signing key, public key = {}",
                Hex.encodeHexString(signingKeyPair.getPublicKey().getBytes()));
    }

    /**
     * 发起新区块提案。
     *
     * <p>真实出块流程：定位本节点验证人身份 → 选取提案者 → 非本节点轮次则跳过 →
     * 打包交易 → 构造区块 → 签名（失败即放弃）→ 广播。</p>
     *
     * <p>fail-closed 约束：本节点签名密钥未绑定任何已注册验证人时返回 {@code null}；
     * 本轮被选中的提案者不是本节点时返回 {@code null}（避免用自己的密钥替其他
     * 验证人签名，产出无法通过验签的区块）。</p>
     *
     * @return 提案区块；非本节点轮次、密钥未绑定验证人、无可用提案者、
     *         父区块缺失或签名失败时返回 null
     */
    @Override
    public Block propose() {
        // 0. 按签名公钥定位本节点验证人身份（fail-closed：未绑定则拒绝出块）
        Validator self = findValidatorByPublicKeyHex(
                Hex.encodeHexString(signingKeyPair.getPublicKey().getBytes()));
        if (self == null) {
            logger.warn("Propose rejected: node signing key is not bound to any registered validator");
            return null;
        }

        // 1. 获取父区块，计算新区块高度
        Block parent = stateDB.getBestBlock();
        if (parent == null) {
            logger.warn("Propose failed: no parent block available from StateDB");
            return null;
        }
        long height = parent.nHeight + 1;

        // 2. PLAN-028 view-change：高度槽位超时则轮转提案者（恢复出块活性），再选取提案者
        int round = advanceRoundIfSlotTimedOut(height);

        // 3. 选取当前提案者（stake-weighted random 或 round-robin，PLAN-001 步骤 4）
        Validator selected = selectProposerWithStrategy(height, round);
        if (selected == null) {
            logger.warn("Propose failed: no proposer selected at height {}", height);
            return null;
        }

        // 4. 轮次判定：仅当被选中的提案者是本节点时才出块（fail-closed）
        if (!self.getAddress().equals(selected.getAddress())) {
            logger.debug("Not this node's slot at height {}: selected={}, self={}",
                    height, selected.getAddress(), self.getAddress());
            return null;
        }

        logger.info("Proposing block at height {} by proposer {}", height, selected.getAddress());

        try {
            // 5. 构造区块
            Block block = buildBlock(parent, height, selected);
            if (block == null) {
                logger.warn("Propose failed: block construction failed at height {}", height);
                return null;
            }

            // 6. 提案者签名（用节点 Ed25519 私钥签名区块头；失败即放弃，不产出无法验证的区块）
            if (!signBlock(block)) {
                logger.error("Propose aborted at height {}: block signing failed (fail-closed, no fallback)",
                        height);
                return null;
            }

            // 7. P2P 广播区块（通过 Spring 事件触发 SyncManager 广播）
            broadcastBlock(block);

            // 7.1 本地采纳（单节点/自产自收闭环）：写回链推进高度，
            //     否则 stateDB.getBestBlock() 恒为 genesis、高度永不递增，
            //     epoch 边界（finality 投票）永不触发（ADR-031 决策 8 补充修复）
            try {
                if (stateDB != null && block.nHeight > 0) {
                    stateDB.writeBlock(block);
                }
            } catch (RuntimeException e) {
                logger.warn("Local adoption failed at height {}: {}", height, e.getMessage());
            }

            // 8. 分配出块奖励
            BigDecimal fees = computeBlockFees(block);
            rewardDistributor.distributeBlockReward(selected.getAddress(), fees);

            logger.info("Block proposed at height {} hash={} by proposer {}",
                    height, block.getHashHexString(), selected.getAddress());
            return block;
        } catch (AccountStoreUnavailableException e) {
            // 存储短时不可用时安全暂停提案；不回退到内存零账户，也不产生
            // 无法验证的区块。调度器会在下一轮自动重试。
            long now = System.currentTimeMillis();
            long last = lastStoragePauseLogAt.get();
            if (now - last >= STORAGE_PAUSE_LOG_INTERVAL_MS
                    && lastStoragePauseLogAt.compareAndSet(last, now)) {
                logger.warn("Propose paused at height {}: account store unavailable: {}",
                        height, e.getMessage());
            } else {
                logger.debug("Propose paused at height {}: account store unavailable", height);
            }
            return null;
        } catch (Exception e) {
            logger.error("Propose failed at height {}: {}", height, e.getMessage(), e);
            return null;
        }
    }

    /**
     * 验证区块合法性。
     *
     * <p>完整校验链：提案者 ∈ 验证人 → 质押门槛 → 时间窗口 → 未罚没 → 签名验证。</p>
     *
     * @param block 待验证区块
     * @return 验证通过返回 true；任一校验失败返回 false
     */
    @Override
    public boolean validate(Block block) {
        if (block == null) {
            logger.debug("Validate failed: block is null");
            return false;
        }
        if (block.body == null || block.body.isEmpty()) {
            logger.debug("Validate failed: block body empty at height {}", block.nHeight);
            return false;
        }

        // 1. 从 coinbase tx 提取提案者 pubkeyHash
        Transaction coinbase = block.body.get(0);
        if (coinbase == null || coinbase.to == null) {
            logger.debug("Validate failed: coinbase tx or recipient missing at height {}", block.nHeight);
            return false;
        }
        String proposerPubKeyHash = Hex.encodeHexString(coinbase.to);

        // 2. 通过 pubkeyHash 查找提案者（遍历验证人集合匹配）
        Validator proposerValidator = findValidatorByPubKeyHash(proposerPubKeyHash);
        if (proposerValidator == null) {
            logger.warn("Validate failed: proposer {} not in validator registry at height {}",
                    proposerPubKeyHash, block.nHeight);
            return false;
        }

        // 3. 校验提案者 ∈ 活跃验证人集合
        if (proposerValidator.getStatus() != ValidatorStatus.ACTIVE) {
            logger.warn("Validate failed: proposer {} is not ACTIVE (status={}) at height {}",
                    proposerPubKeyHash, proposerValidator.getStatus(), block.nHeight);
            return false;
        }

        // 4. 校验质押满足门槛
        BigDecimal stake = stakingService.getStake(proposerValidator.getAddress());
        BigDecimal minStake = validatorRegistry.getMinStakeAmount();
        if (stake.compareTo(minStake) < 0) {
            logger.warn("Validate failed: proposer {} stake {} below minimum {} at height {}",
                    proposerPubKeyHash, stake, minStake, block.nHeight);
            return false;
        }

        // 5. 校验时间窗口合法
        if (!validateTimeWindow(block)) {
            logger.warn("Validate failed: invalid time window at height {}, nTime={}",
                    block.nHeight, block.nTime);
            return false;
        }

        // 6. 校验提案者未被罚没（状态非 SLASHED 已在步骤 3 校验，这里再次确认）
        if (proposerValidator.getStatus() == ValidatorStatus.SLASHED) {
            logger.warn("Validate failed: proposer {} has been slashed at height {}",
                    proposerPubKeyHash, block.nHeight);
            return false;
        }

        // 7. 校验区块签名（Ed25519 公钥验签）
        if (!verifyBlockSignature(block, proposerValidator)) {
            logger.warn("Validate failed: signature verification failed at height {}", block.nHeight);
            return false;
        }

        logger.debug("Block validated successfully at height {} by proposer {}",
                block.nHeight, proposerPubKeyHash);
        return true;
    }

    /**
     * 对作恶验证者执行惩罚。
     *
     * @param validator 被惩罚的验证者
     */
    @Override
    public void slash(Validator validator) {
        if (validator == null) {
            return;
        }
        slashingService.slash(validator.getAddress(), SlashingService.Offense.MALICIOUS);
    }

    /**
     * 对指定验证者执行指定类型的惩罚。
     *
     * @param validator 验证者
     * @param offense   违规类型
     * @return 罚没金额
     */
    public BigDecimal slash(Validator validator, SlashingService.Offense offense) {
        if (validator == null) {
            return BigDecimal.ZERO;
        }
        return slashingService.slash(validator.getAddress(), offense);
    }

    /**
     * 选取指定高度的提案者。
     *
     * @param height 区块高度
     * @return 提案者验证人
     */
    public Validator selectProposer(long height) {
        return proposer.selectProposer(height);
    }

    /**
     * 按配置选择提案者（PLAN-001 步骤 4）：
     * {@code nexus.consensus.proposer-strategy}：
     * <ul>
     *   <li>{@code random}（默认）：权益加权随机——单节点/测试语义</li>
     *   <li>{@code round-robin}：{@code height % 活跃验证人数} 确定性轮换——
     *       多节点共享验证人集合时全网对同一高度得出同一 proposer，
     *       避免多节点同时出块冲突；PLAN-028 view-change 后按
     *       {@code (height + round) % size} 轮转</li>
     * </ul>
     */
    private Validator selectProposerWithStrategy(long height, int round) {
        // Spring 配置优先，-D JVM 参数兜底（真机 `-Dnexus.consensus.proposer-strategy=` 传递）
        String strategy = proposerStrategy != null && !proposerStrategy.isBlank()
                ? proposerStrategy
                : System.getProperty("nexus.consensus.proposer-strategy", "random");
        if ("round-robin".equalsIgnoreCase(strategy)) {
            Validator v = proposer.selectRoundRobinProposer(height, round);
            if (v != null) {
                logger.debug("Round-robin proposer at height {}: {} (round={})", height, v.getAddress(), round);
            }
            return v;
        }
        return proposer.selectProposer(height);
    }

    /**
     * PLAN-028 view-change：若当前高度槽位超时未出块，轮转至下一位提案者。
     *
     * <p>各节点独立执行（无需额外网络消息）：同一高度首先到访时重置
     * round=0；此后每 {@code slot-timeout-seconds} 递增一次 round，
     * 从而对同一 (height, round) 全网得出同一提案者序列。
     * 采用绝对周期计时（view 起点 + (round+1) × timeout），避免
     * 检测延迟导致的累积漂移。超时错过的节点在轮转经过自己时
     * 仍可接管轮次，恢复出块活性。</p>
     *
     * @param height 本节点观测到的下一个出块高度
     * @return 当前应使用的 round
     */
    int advanceRoundIfSlotTimedOut(long height) {
        if (slotTimeoutSeconds <= 0) {
            return 0;  // 显式禁用（0）：维持 PLAN-007 纯高度确定性语义
        }
        synchronized (viewLock) {
            long now = System.currentTimeMillis();
            if (height != viewHeight) {
                // 高度推进（本地 best 变化）→ 新视图周期从常规模块开始
                viewHeight = height;
                viewRound = 0;
                viewStartedAtMillis = now;
                return 0;
            }
            int currentRound = viewRound;
            long periodMillis = slotTimeoutSeconds * 1000L;
            if (now - viewStartedAtMillis >= periodMillis) {
                viewRound = currentRound + 1;
                // 周期基准 + 固定周期推进（而非重置为 now）：单次调用最多
                // 推进一轮，长时间无块由后续每秒调度持续追赶，避免一次
                // 吞掉多个周期造成与其他节点的 round 失步
                viewStartedAtMillis = viewStartedAtMillis + periodMillis;
                logger.warn("View-change: height {} advancing round to {} (slot idle beyond {}s)",
                        height, viewRound, slotTimeoutSeconds);
            }
            return viewRound;
        }
    }

    /** 测试与诊断用：当前视图轮次。 */
    int currentViewRound() {
        synchronized (viewLock) {
            return viewRound;
        }
    }

    /**
     * 向出块者分配奖励。
     *
     * @param proposerAddress 出块者地址
     * @param fees            交易手续费
     * @return 分配奖励金额
     */
    public BigDecimal rewardProposer(String proposerAddress, BigDecimal fees) {
        return rewardDistributor.distributeBlockReward(proposerAddress, fees);
    }

    // ==================== 出块辅助方法 ====================

    /**
     * 构造新区块（复用 PackageMiner 打包逻辑）。
     */
    private Block buildBlock(Block parent, long height, Validator selectedProposer) throws Exception {
        Block block = new Block();
        block.nVersion = parent.nVersion;
        block.hashPrevBlock = parent.getHash();
        block.nHeight = height;
        block.nTime = System.currentTimeMillis() / 1000;
        block.nBits = parent.nBits;
        block.nNonce = new byte[Block.HASH_SIZE];
        block.blockNotice = new byte[Block.MAX_NOTICE_LENGTH];
        block.body = new ArrayList<>();

        // 添加 coinbase 交易（收款人为提案者 pubkeyHash）
        Transaction coinbase = createCoinBase(height, selectedProposer);
        block.body.add(coinbase);

        // 从交易池打包交易（复用 PackageMiner）
        List<Transaction> packed;
        try {
            packed = packageMiner.TransferCheck(parent.getHash(), height, block);
        } catch (RuntimeException e) {
            logger.warn("PackageMiner.TransferCheck failed at height {}: {}", height, e.getMessage());
            packed = new ArrayList<>();
        }

        boolean usesExecutedFee = packed.stream()
                .anyMatch(tx -> tx.type == Transaction.Type.BATCH_TRANSFER.ordinal()
                        || tx.isStableCoinTransaction());
        // BATCH/稳定币使用精确执行手续费；其他区块保持原累加逻辑。
        for (Transaction tx : packed) {
            if (!usesExecutedFee) {
                coinbase.amount += tx.getFee();
            }
            block.body.add(tx);
        }

        coinbase.setHashCache(HashUtil.keccak256(coinbase.getRawForHash()));
        // 状态根必须由交易重放结果计算（与 PoW Miner 一致）；硬编码零根会导致
        // 每个区块在接收端 StateReplayManager 重放时必然 mismatch。
        Map<String, Object> merklemap = merkleRule.validateMerkle(
                block.body, height, block.hashPrevBlock);
        if (usesExecutedFee) {
            coinbase.amount = Math.addExact(coinbase.amount,
                    ((Number) merklemap.get("executedFee")).longValue());
            coinbase.setHashCache(HashUtil.keccak256(coinbase.getRawForHash()));
            // 手续费会改变 coinbase 的账户状态与交易哈希，必须用最终金额重新重放。
            merklemap = merkleRule.validateMerkle(block.body, height, block.hashPrevBlock);
        }
        @SuppressWarnings("unchecked")
        List<Account> accountList = (List<Account>) merklemap.get("account");
        @SuppressWarnings("unchecked")
        List<Incubator> incubatorList = (List<Incubator>) merklemap.get("incubator");
        List<PaymentStateEntry> paymentStates = (List<PaymentStateEntry>) merklemap.getOrDefault("payment", List.of());
        block.hashMerkleRoot = Block.calculateMerkleRoot(block.body);
        block.hashMerkleState = merkleRule.calculateStateRoot(accountList, paymentStates, height);
        block.hashMerkleIncubate = Block.calculateMerkleIncubate(incubatorList);

        return block;
    }

    /**
     * 创建 coinbase 交易（收款人为提案者）。
     */
    private Transaction createCoinBase(long height, Validator proposer) {
        Transaction tx = Transaction.createEmpty();
        tx.amount = economicModel.getConsensusRewardAtHeight(height);
        // 提案者 address → pubkeyHash
        try {
            tx.to = org.nexus.keystore.wallet.KeystoreAction.addressToPubkeyHash(proposer.getAddress());
        } catch (RuntimeException e) {
            logger.warn("Failed to convert proposer address to pubkeyHash: {}", e.getMessage());
            tx.to = new byte[Transaction.PUBLIC_KEY_HASH_SIZE];
        }
        return tx;
    }

    /**
     * 计算区块包含的交易手续费总额。
     */
    private BigDecimal computeBlockFees(Block block) {
        BigDecimal fees = BigDecimal.ZERO;
        if (block.body == null || block.body.size() <= 1) {
            return fees;
        }
        // 跳过 coinbase（index 0）
        for (int i = 1; i < block.body.size(); i++) {
            fees = fees.add(BigDecimal.valueOf(block.body.get(i).getFee()));
        }
        return fees;
    }

    /**
     * 对区块头签名（Ed25519）。
     *
     * <p>签名写入 {@code nNonce}(r, 32 字节) + {@code blockNotice}(s, 32 字节)。
     * 签名消息为"除 nNonce 和 blockNotice 外的区块头"。</p>
     *
     * <p>v1.9.3 安全修复：签名失败不再写入哈希指纹 fallback（该 fallback 产出
     * 永远无法通过真实验签的区块），而是返回 {@code false} 由调用方放弃出块。</p>
     *
     * @return 签名成功返回 true；失败返回 false（fail-closed）
     */
    private boolean signBlock(Block block) {
        try {
            byte[] signingData = getSigningData(block);
            Ed25519DsaSigner signer = new Ed25519DsaSigner(signingKeyPair.getPrivateKey());
            Signature signature = signer.sign(signingData);
            // r → nNonce（32 字节），s → blockNotice（32 字节）
            block.nNonce = signature.getBinaryR();
            byte[] s = signature.getBinaryS();
            // blockNotice 长度为 MAX_NOTICE_LENGTH(32)，s 也是 32 字节
            block.blockNotice = s;
            logger.debug("Block signed at height {}, signature r={} s={}",
                    block.nHeight,
                    Hex.encodeHexString(block.nNonce),
                    Hex.encodeHexString(block.blockNotice));
            return true;
        } catch (RuntimeException e) {
            logger.error("Sign block failed at height {}: {}", block.nHeight, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 广播区块（通过 Spring 事件触发 SyncManager 的 P2P 广播）。
     */
    private void broadcastBlock(Block block) {
        if (applicationContext == null) {
            logger.warn("ApplicationContext not available, skip broadcast");
            return;
        }
        try {
            applicationContext.publishEvent(new NewBlockMinedEvent(this, block));
            logger.debug("Block broadcast event published at height {}", block.nHeight);
        } catch (RuntimeException e) {
            logger.error("Broadcast block failed at height {}: {}", block.nHeight, e.getMessage(), e);
        }
    }

    // ==================== 校验辅助方法 ====================

    /**
     * 通过公钥（hex）查找验证人，用于定位本节点的验证人身份。
     *
     * @param publicKeyHex 公钥十六进制表示
     * @return 公钥匹配的验证人；未找到返回 null
     */
    private Validator findValidatorByPublicKeyHex(String publicKeyHex) {
        if (publicKeyHex == null || publicKeyHex.isEmpty()) {
            return null;
        }
        for (Validator v : validatorRegistry.getAllValidators()) {
            if (publicKeyHex.equalsIgnoreCase(v.getPublicKey())) {
                return v;
            }
        }
        return null;
    }

    /**
     * 通过 pubkeyHash 查找验证人。
     */
    private Validator findValidatorByPubKeyHash(String pubKeyHashHex) {
        if (pubKeyHashHex == null) {
            return null;
        }
        for (Validator v : validatorRegistry.getAllValidators()) {
            try {
                byte[] vPubKeyHash = org.nexus.keystore.wallet.KeystoreAction.addressToPubkeyHash(v.getAddress());
                if (pubKeyHashHex.equals(Hex.encodeHexString(vPubKeyHash))) {
                    return v;
                }
            } catch (RuntimeException e) {
                // ignore conversion errors
            }
        }
        return null;
    }

    /**
     * 校验时间窗口。
     *
     * <p>区块时间应在 [now - drift, now + drift] 范围内，
     * 且大于父区块时间。</p>
     */
    private boolean validateTimeWindow(Block block) {
        long now = System.currentTimeMillis() / 1000;
        long blockTime = block.nTime;
        if (blockTime <= 0) {
            return false;
        }
        // 允许一定的时间漂移（前后 MAX_TIME_DRIFT_SECONDS 秒）
        if (blockTime < now - MAX_TIME_DRIFT_SECONDS - blockIntervalSeconds) {
            logger.debug("Block time {} too far in past (now={})", blockTime, now);
            return false;
        }
        if (blockTime > now + MAX_TIME_DRIFT_SECONDS) {
            logger.debug("Block time {} too far in future (now={})", blockTime, now);
            return false;
        }
        return true;
    }

    /**
     * 验证区块签名（对外暴露的 public 入口，供共识校验规则链调用）。
     *
     * <p>从 coinbase 交易提取提案者 pubkeyHash → 查找提案者验证人 →
     * Ed25519 公钥验签。fail-closed：区块为空、coinbase 缺失、
     * 提案者未注册、验签失败/异常一律返回 {@code false}。</p>
     *
     * <p>本方法仅做签名验证，不重复提案者状态/质押/时间窗口校验
     *（那些由 {@link #validate(Block)} 完整校验链负责），
     * 供 {@link org.nexus.core.validate.ConsensusRule} 在 PoS 模式下
     * 接入区块接收路径的签名校验（v1.9.4 安全修复：此前
     * SyncManager.onProposal → receiveBlocks → BasicRule.validateBlock
     * 路径不校验 PoS 区块头签名）。</p>
     *
     * @param block 待验证区块
     * @return 签名验证通过返回 true；任一环节失败返回 false
     * @since 1.9.4
     */
    public boolean verifyBlockSignature(Block block) {
        if (block == null || block.body == null || block.body.isEmpty()) {
            logger.debug("Signature check failed: block or body empty");
            return false;
        }
        Transaction coinbase = block.body.get(0);
        if (coinbase == null || coinbase.to == null) {
            logger.debug("Signature check failed: coinbase or recipient missing at height {}",
                    block.nHeight);
            return false;
        }
        String proposerPubKeyHash = Hex.encodeHexString(coinbase.to);
        Validator proposerValidator = findValidatorByPubKeyHash(proposerPubKeyHash);
        if (proposerValidator == null) {
            logger.warn("Signature check failed: proposer {} not in validator registry at height {}",
                    proposerPubKeyHash, block.nHeight);
            return false;
        }
        return verifyBlockSignature(block, proposerValidator);
    }

    /**
     * 判断区块 coinbase 指向的提案者是否已在本节点验证人注册表中。
     *
     * <p>用于同步路径区分“验证人集合尚未同步”与“签名确实无效”：新节点刚接入时
     * 可能先收到区块、后收到 validator-set 广播，此时应把区块留在 pending 队列，
     * 而不是记录为签名校验 ERROR。</p>
     */
    public boolean isProposerKnown(Block block) {
        if (block == null || block.body == null || block.body.isEmpty()) {
            return false;
        }
        Transaction coinbase = block.body.get(0);
        if (coinbase == null || coinbase.to == null) {
            return false;
        }
        return findValidatorByPubKeyHash(Hex.encodeHexString(coinbase.to)) != null;
    }

    /**
     * 验证区块签名。
     *
     * <p>从 nNonce(r) + blockNotice(s) 重构 Signature，
     * 用提案者公钥验签。签名消息为"除 nNonce 和 blockNotice 外的区块头"。</p>
     *
     * <p><b>fail-closed（v1.9.3 安全修复）</b>：提案者公钥缺失、Ed25519 验签失败、
     * 验签异常三条路径一律返回 {@code false}。此前这三条路径"降级为 nNonce 非零
     * 校验"并返回 true，导致 PoS 模式下任意伪造区块都能通过共识校验。</p>
     */
    private boolean verifyBlockSignature(Block block, Validator proposerValidator) {
        // nNonce 必须非零
        if (block.nNonce == null || Arrays.areAllZeroes(block.nNonce, 0, block.nNonce.length)) {
            logger.debug("Signature check failed: nNonce is all zeroes at height {}", block.nHeight);
            return false;
        }

        // fail-closed：提案者公钥缺失则无法验签，直接拒绝
        String publicKeyHex = proposerValidator.getPublicKey();
        if (publicKeyHex == null || publicKeyHex.isEmpty()) {
            logger.warn("Signature check failed (fail-closed): proposer public key missing at height {}",
                    block.nHeight);
            return false;
        }

        try {
            // 从 nNonce + blockNotice 重构签名
            if (block.blockNotice == null || block.blockNotice.length != Block.MAX_NOTICE_LENGTH) {
                logger.debug("Signature check failed: blockNotice invalid at height {}", block.nHeight);
                return false;
            }
            byte[] sigBytes = Arrays.concatenate(block.nNonce, block.blockNotice);
            Signature signature = new Signature(sigBytes);

            // 用提案者公钥验签
            byte[] pubKeyBytes = Hex.decodeHex(publicKeyHex.toCharArray());
            org.nexus.keystore.crypto.PublicKey pubKey =
                    new org.nexus.keystore.crypto.PublicKey(pubKeyBytes);
            Ed25519DsaSigner verifier = new Ed25519DsaSigner(pubKey);

            byte[] signingData = getSigningData(block);
            boolean valid = verifier.verify(signingData, signature);
            if (!valid) {
                // fail-closed：验签失败直接拒绝
                logger.warn("Signature check failed (fail-closed): Ed25519 verify failed at height {}",
                        block.nHeight);
            }
            return valid;
        } catch (RuntimeException | DecoderException e) {
            // fail-closed：验签异常直接拒绝
            logger.warn("Signature check failed (fail-closed): verification exception at height {}: {}",
                    block.nHeight, e.getMessage());
            return false;
        }
    }

    /**
     * 计算区块头的待签名数据（除 nNonce 和 blockNotice 外）。
     */
    private byte[] getSigningData(Block block) {
        return Arrays.concatenate(
                new byte[][]{
                        BigEndian.encodeUint32(block.nVersion),
                        block.hashPrevBlock == null ? new byte[Block.HASH_SIZE] : block.hashPrevBlock,
                        block.hashMerkleRoot == null ? new byte[Block.HASH_SIZE] : block.hashMerkleRoot,
                        block.hashMerkleState == null ? new byte[Block.HASH_SIZE] : block.hashMerkleState,
                        block.hashMerkleIncubate == null ? new byte[Block.HASH_SIZE] : block.hashMerkleIncubate,
                        BigEndian.encodeUint32(block.nHeight),
                        BigEndian.encodeUint32(block.nTime),
                        block.nBits == null ? new byte[Block.HASH_SIZE] : block.nBits
                });
    }

    // ==================== Getter ====================

    public ValidatorRegistry getValidatorRegistry() {
        return validatorRegistry;
    }

    public StakingService getStakingService() {
        return stakingService;
    }

    public PosProposer getProposer() {
        return proposer;
    }

    public PosRewardDistributor getRewardDistributor() {
        return rewardDistributor;
    }

    public SlashingService getSlashingService() {
        return slashingService;
    }

    public KeyPair getSigningKeyPair() {
        return signingKeyPair;
    }

    public long getBlockIntervalSeconds() {
        return blockIntervalSeconds;
    }
}
