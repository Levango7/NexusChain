package org.nexus.db;

import com.google.protobuf.InvalidProtocolBufferException;
import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.nexus.Start;
import org.nexus.command.IncubatorAddress;
import org.nexus.consensus.pow.ProposersFactory;
import org.nexus.core.Block;
import org.nexus.core.BlocksCache;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.command.TransactionCheck;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.AccountStoreUnavailableException;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.BatchTransferPayload;
import org.nexus.core.payment.ChannelConsensusUpdate;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.StableCoinConsensusOperation;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.keystore.wallet.KeystoreAction;
import org.nexus.core.event.AccountUpdateFailedEvent;
import org.nexus.core.event.AccountUpdatedEvent;
import org.nexus.core.event.NewBestBlockEvent;
import org.nexus.core.event.NewBlockEvent;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.incubator.RateTable;
import org.nexus.core.validate.MerkleRule;
import org.nexus.encoding.BigEndian;
import org.nexus.encoding.JSONEncodeDecoder;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.protobuf.tcp.command.HatchModel;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

@Component
public class StateDB implements ApplicationListener<AccountUpdatedEvent> {
    private static final Logger logger = LoggerFactory.getLogger(StateDB.class);
    private static final JSONEncodeDecoder codec = new JSONEncodeDecoder();
    private static final int BLOCKS_PER_UPDATE_LOWER_BOUNDS = 4096;
    private static final int MAX_BATCH_RECIPIENTS = 100;
    private static final long MAX_BATCH_TOTAL_AMOUNT = 100_000_000_000L;
    private static final int PAYMENT_PAYLOAD_CACHE_SIZE = 4096;

    // 区块相对于已持久化的账本产生状态变更的账户
    // block hash -> public key hash -> account
    private Map<String, Map<String, AccountState>> cache;

    // 已解析并做过廉价一致性校验的支付扩展 payload，避免按账户重复 JSON 解析。
    private final Map<String, Object> paymentPayloadCache =
            new ConcurrentLinkedHashMap.Builder<String, Object>()
                    .maximumWeightedCapacity(PAYMENT_PAYLOAD_CACHE_SIZE).build();

    // 区块的后续确认
    private Map<String, Set<String>> confirms;

    // 最少确认数量
    private Map<String, Integer> leastConfirms;

    // 最新确认的区块
    private Block latestConfirmed;

    // 事务缓存
    // block hash -> transaction hashes
    private Map<String, Set<String>> transactionIndex;

    /** 区块写库失败聚合统计（PLAN-039 / roadmap #29 ①：跳块与超时可观测化）。 */
    private final BlockWriteStats blockWriteStats = new BlockWriteStats();

    private static final Base64.Encoder encodeNr = Base64.getEncoder();
    public static final int CACHE_SIZE = 512;

    @Autowired
    private NexusChainBlockChain bc;

    @Autowired
    private AccountDB accountDB;

    @Autowired
    private IncubatorDB incubatorDB;

    @Autowired
    private RateTable rateTable;

    @Autowired
    private MerkleRule merkleRule;

    @Autowired
    private ApplicationContext ctx;

    @Autowired
    private Block genesis;

    /**
     * 共识模式（PLAN-005）：pos 模式下 leastConfirms 按活跃验证人数计算，
     * 而非 DPoS proposer 时间表（后者在 PoS 自举单验证人场景导致 confirms
     * 永不达标 → 区块不落 PG → 多节点无法共享链状态）。
     * 审计修复：默认值对齐主配置/ConsensusConfig 的 dpos（原为 pow）。
     */
    @org.springframework.beans.factory.annotation.Value("${nexus.consensus.mode:dpos}")
    private String consensusMode;

    /** 验证人注册表（PoS leastConfirms 计算来源；可选注入，单测/无共识节点为 null）。 */
    @Autowired(required = false)
    private org.nexus.consensus.pos.ValidatorRegistry validatorRegistry;

    public ValidatorStateFactory getValidatorStateFactory() {
        return validatorStateFactory;
    }

    public TargetStateFactory getTargetStateFactory() {
        return targetStateFactory;
    }

    public ProposersFactory getProposersFactory() {
        return proposersFactory;
    }

    @Autowired
    private ValidatorStateFactory validatorStateFactory;

    @Autowired
    private TargetStateFactory targetStateFactory;

    @Autowired
    private ProposersFactory proposersFactory;

    @Value("${nexus.consensus.blocks-per-era}")
    int blocksPerEra;

    private ReadWriteLock readWriteLock;

    // 写入但未确认的区块
    private BlocksCache blocksCache;

    // 正在同步状态到数据库的区块
    private Block pendingBlock;

    @Override
    public void onApplicationEvent(AccountUpdatedEvent event) {
        // null-guard: pendingBlock may be null if a stale event arrives
        if (pendingBlock == null || !Arrays.equals(event.getBlock().getHash(), pendingBlock.getHash())) {
            return;
        }
        {
            // 接收到状态更新完成事件后，将这个区块标记为状态已更新完成
            // 清除缓存
            blocksCache.getAll()
                    .stream().filter(b -> b.nHeight <= pendingBlock.nHeight
                    && !Arrays.equals(b.getHash(), pendingBlock.getHash()))
                    .map(b -> {
                        List<Block> toDelete = blocksCache.getDescendantBlocks(b);
                        toDelete.add(b);
                        return toDelete;
                    })
                    .forEach(blocks -> blocks.forEach(this::deleteCache));
            deleteCache(pendingBlock);
            latestConfirmed = pendingBlock;
            pendingBlock = null;
            logger.info("update account at height " + event.getBlock().nHeight + " to db success");
        }
    }

    public void deleteCache(Block b) {
        blocksCache.deleteBlock(b);
        cache.remove(b.getHashHexString());
        confirms.remove(b.getHashHexString());
        leastConfirms.remove(b.getHashHexString());
        transactionIndex.remove(b.getHashHexString());
    }

    /**
     * 分叉回滚（PLAN-003）：从本地最佳块沿父链回滚到目标高度（含），
     * 清理 blocksCache 与全部索引。回滚后 best 回到分叉点。
     *
     * <p>仅回滚内存缓存层（LevelDB/PG 持久化的 header 记录由链切换
     * 写入长链时以最新为准覆盖）；供 {@code ReorgManager} 在采纳更长分叉链前调用。</p>
     *
     * @param targetHeight 回滚目标高度（低于该高度的块保留）
     * @return 实际回滚的区块数
     */
    public int rollbackTo(long targetHeight) {
        return rollbackTo(targetHeight, false);
    }

    /**
     * 回滚缓存并同步回卷 latestConfirmed 水位。仅供已经同步删除持久化账户/孵化器
     * 行的 state-root 不一致处置路径使用；普通重组必须用 {@link #rollbackTo(long)}，
     * 不能把未持久化的 forkPoint 提升为确认水位。
     */
    public int rollbackToAndRewindConfirmed(long targetHeight) {
        return rollbackTo(targetHeight, true);
    }

    private int rollbackTo(long targetHeight, boolean rewindConfirmed) {
        this.readWriteLock.writeLock().lock();
        try {
            int rolledBack = 0;
            Block cur = getBestBlock();
            while (cur != null && cur.nHeight > targetHeight) {
                Block parent = getBlock(cur.hashPrevBlock);
                deleteCache(cur);
                cur = parent;
                rolledBack++;
            }
            if (rolledBack > 0) {
                if (rewindConfirmed && cur != null) {
                    // 调用方已删除 target 以上的持久化状态行，水位必须跟随回卷。
                    latestConfirmed = cur;
                }
                // 普通回滚只删除缓存块：latestConfirmed 是账户已落库的边界，
                // 不能把未确认的 forkPoint 提升为它，否则 getAccountUnsafe 会
                // 当成已落库区块并读到更早的数据库账户状态。
                logger.info("rollbackTo({}): rolled back {} blocks, best now height {}",
                        targetHeight, rolledBack, cur == null ? 0 : cur.nHeight);
            }
            return rolledBack;
        } finally {
            this.readWriteLock.writeLock().unlock();
        }
    }

    /**
     * 在全局写锁内执行处置动作（PLAN-014 Phase 2）：回滚 + 状态行清理需要与
     * 出块/确认（{@link #writeBlock}）及并行回滚互斥；锁可重入，
     * 允许动作内部再调用 {@link #rollbackTo(long)} 等加锁方法。
     */
    public void executeUnderWriteLock(Runnable action) {
        this.readWriteLock.writeLock().lock();
        try {
            action.run();
        } finally {
            this.readWriteLock.writeLock().unlock();
        }
    }

    public StateDB(
            @Value("${nexus.consensus.blocks-per-era}") int blocksPerEra,
            @Value("${nexus.allow-miner-joins-era}") int allowMinersJoinEra,
            @Value("${nexus.consensus.block-interval}") int blockInterval,
            @Value("${nexus.block-interval-switch-era}") long blockIntervalSwitchEra,
            @Value("${nexus.block-interval-switch-to}") int blockIntervalSwitchTo
    ) {
        this.readWriteLock = new ReentrantReadWriteLock();
        this.cache = new ConcurrentLinkedHashMap.Builder<String, Map<String, AccountState>>()
                .maximumWeightedCapacity(CACHE_SIZE).build();
        this.blocksCache = new BlocksCache(CACHE_SIZE);
        this.transactionIndex = new HashMap<>();
        this.confirms = new HashMap<>();
        this.leastConfirms = new HashMap<>();

        if (allowMinersJoinEra < 0) {
            logger.info("miners join is disabled");
        } else {
            logger.info("miners join is enabled, allow miners join at height " + (allowMinersJoinEra * blocksPerEra + 1));
        }
        logger.info("initial block interval is " + blockInterval);
        if (blockIntervalSwitchEra >= 0) {
            logger.info("switch block interval to " + blockIntervalSwitchTo + " at height " + (blockIntervalSwitchEra * blocksPerEra + 1));
        }
    }

    @PostConstruct
    public void init() {
        readWriteLock.writeLock().lock();
        try {
            initUnsafe();
        } finally {
            readWriteLock.writeLock().unlock();
        }
    }

    private void initUnsafe() {
        proposersFactory.setStateDB(this);
        validatorStateFactory.setStateDB(this);
        targetStateFactory.setStateDB(this);

        this.latestConfirmed = bc.getLastConfirmedBlock();
        Block last = genesis;
        int blocksPerUpdate = 0;
        while (blocksPerUpdate < BLOCKS_PER_UPDATE_LOWER_BOUNDS) {
            blocksPerUpdate += blocksPerEra;
        }
        while (true) {
            List<Block> blocks = bc.getCanonicalBlocks(last.nHeight + 1, blocksPerUpdate);
            int size = blocks.size();
            if (size < blocksPerEra) {
                break;
            }
            if (Start.ENABLE_ASSERTION) {
                Assert.isTrue(Arrays.equals(last.getHash(), blocks.get(0).hashPrevBlock)
                        && isChain(blocks), "get blocks from database failed"
                );
            }
            while (blocks.size() >= blocksPerEra) {
                validatorStateFactory.initCache(last, blocks.subList(0, blocksPerEra));
                targetStateFactory.initCache(last, blocks.subList(0, blocksPerEra));
                proposersFactory.initCache(last, blocks.subList(0, blocksPerEra));
                last = blocks.get(blocksPerEra - 1);
                blocks = blocks.subList(blocksPerEra, blocks.size());
            }
        }
    }

    public Block getBestBlock() {
        this.readWriteLock.readLock().lock();
        try {
            return getBestBlockUnsafe();
        } finally {
            this.readWriteLock.readLock().unlock();
        }
    }

    private Block getBestBlockUnsafe() {
        return blocksCache.getLeaves().stream()
                .max((a, b) -> {
                    if (a.nHeight != b.nHeight) {
                        return Long.compare(a.nHeight, b.nHeight);
                    }
                    // pow 更小的占优势
                    return -BigEndian.decodeUint256(Block.calculatePOWHash(a))
                            .compareTo(
                                    BigEndian.decodeUint256(Block.calculatePOWHash(b))
                            );
                })
                .orElse(this.latestConfirmed);
    }

    private Block getHeaderUnsafe(byte[] hash) {
        if (Arrays.equals(latestConfirmed.getHash(), hash)) {
            return this.latestConfirmed;
        }
        return Optional.ofNullable(blocksCache.getBlock(hash))
                .orElseGet(() -> bc.getHeader(hash));
    }

    public Block getHeader(byte[] hash) {
        this.readWriteLock.readLock().lock();
        try {
            return getHeaderUnsafe(hash);
        } finally {
            this.readWriteLock.readLock().unlock();
        }
    }

    public Block findAncestorHeader(byte[] hash, long height) {
        this.readWriteLock.readLock().lock();
        try {
            Block bHeader = getHeaderUnsafe(hash);
            if (bHeader.nHeight < height) {
                return null;
            }
            while (bHeader != null && bHeader.nHeight != height) {
                bHeader = getHeaderUnsafe(bHeader.hashPrevBlock);
            }
            return bHeader;
        } finally {
            this.readWriteLock.readLock().unlock();
        }

    }

    public List<Block> getAncestorBlocks(byte[] bhash, long anum) {
        this.readWriteLock.readLock().lock();
        try {
            Block b = blocksCache.getBlock(bhash);
            if (Arrays.equals(bhash, this.latestConfirmed.getHash())) {
                b = this.latestConfirmed;
            }
            if (b == null) {
                return bc.getAncestorBlocks(bhash, anum);
            }
            BlocksCache res = new BlocksCache();
            List<Block> blocks = blocksCache.getAncestors(b)
                    .stream().filter(bl -> bl.nHeight >= anum).collect(toList());
            res.addBlocks(blocks);
            res.addBlocks(bc.getAncestorBlocks(res.getAll().get(0).hashPrevBlock, anum));
            List<Block> all = res.getAll();

            if (Start.ENABLE_ASSERTION) {
                Assert.isTrue(all.size() == (b.nHeight - anum + 1) &&
                        all.get(0).nHeight == anum &&
                        isChain(all), "get ancestors failed"
                );
            }
            return all;
        } finally {
            this.readWriteLock.readLock().unlock();
        }
    }

    public static boolean isChain(List<Block> blocks) {
        for (int i = 0; i < blocks.size() - 1; i++) {
            byte[] h1 = blocks.get(i).getHash();
            byte[] h2 = blocks.get(i + 1).hashPrevBlock;
            if (!Arrays.equals(h1, h2)) {
                return false;
            }
        }
        return true;
    }

    public boolean hasBlockInCache(byte[] hash) {
        this.readWriteLock.readLock().lock();
        try {
            return blocksCache.hasBlock(hash);
        } finally {
            this.readWriteLock.readLock().unlock();
        }
    }

    public Block getBlock(byte[] hash) {
        this.readWriteLock.readLock().lock();
        try {
            if (Arrays.equals(latestConfirmed.getHash(), hash)) {
                return this.latestConfirmed;
            }
            return Optional.ofNullable(blocksCache.getBlock(hash))
                    .orElseGet(() -> bc.getBlock(hash));
        } finally {
            this.readWriteLock.readLock().unlock();
        }

    }

    public boolean hasBlock(byte[] hash) {
        readWriteLock.readLock().lock();
        try {
            return blocksCache.hasBlock(hash) ||
                    Arrays.equals(latestConfirmed.getHash(), hash) ||
                    bc.hasBlock(hash);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public boolean hasTransaction(byte[] blockHash, byte[] transactionHash) {
        readWriteLock.readLock().lock();
        try {
            return hasTransactionUnsafe(blockHash, transactionHash);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private boolean hasTransactionUnsafe(byte[] blockHash, byte[] transactionHash) {
        if (Arrays.equals(latestConfirmed.getHash(), blockHash)) {
            return bc.hasTransaction(transactionHash);
        }
        String key = Hex.encodeHexString(blockHash);
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return true;
        }
        if (transactionIndex.containsKey(key) && transactionIndex.get(key).contains(Hex.encodeHexString(transactionHash))) {
            return true;
        }
        return hasTransactionUnsafe(b.hashPrevBlock, transactionHash);
    }

    public Transaction getTransaction(byte[] blockHash, byte[] txHash) {
        readWriteLock.readLock().lock();
        try {
            return getTransactionUnsafe(blockHash, txHash);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private Transaction getTransactionUnsafe(byte[] blockHash, byte[] txHash) {
        if (Arrays.equals(latestConfirmed.getHash(), blockHash)) {
            return bc.getTransactionOnChain(blockHash, txHash);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return bc.getTransactionOnChain(blockHash, txHash);
        }
        if (b.body == null) {
            return getTransactionUnsafe(b.hashPrevBlock, txHash);
        }
        for (Transaction t : b.body) {
            if (Arrays.equals(t.getHash(), txHash)) {
                t.height = b.nHeight;
                return t;
            }
        }
        return getTransactionUnsafe(b.hashPrevBlock, txHash);
    }

    /** Latest linked stablecoin transition on the exact parent fork, including cached blocks. */
    public Transaction getLatestStableCoinTransaction(
            byte[] blockHash, byte[] publicKey, byte[] positionKey) {
        readWriteLock.readLock().lock();
        try {
            return getLatestStableCoinTransactionUnsafe(blockHash, publicKey, positionKey);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private Transaction getLatestStableCoinTransactionUnsafe(
            byte[] blockHash, byte[] publicKey, byte[] positionKey) {
        if (Arrays.equals(latestConfirmed.getHash(), blockHash)) {
            return bc.getLatestStableCoinTransaction(blockHash, publicKey, positionKey);
        }
        Block block = blocksCache.getBlock(blockHash);
        if (block == null) {
            return bc.getLatestStableCoinTransaction(blockHash, publicKey, positionKey);
        }
        if (block.body != null) {
            for (int i = block.body.size() - 1; i >= 0; i--) {
                Transaction transaction = block.body.get(i);
                if ((transaction.type == Transaction.Type.MINT_STABLECOIN.ordinal()
                        || transaction.type == Transaction.Type.REDEEM_STABLECOIN.ordinal())
                        && Arrays.equals(transaction.from, publicKey)
                        && Arrays.equals(transaction.to, positionKey)) {
                    transaction.height = block.nHeight;
                    return transaction;
                }
            }
        }
        return getLatestStableCoinTransactionUnsafe(block.hashPrevBlock, publicKey, positionKey);
    }

    /** Latest linked channel transition on the exact parent fork, including cached blocks. */
    public Transaction getLatestChannelTransaction(byte[] blockHash, byte[] channelKey) {
        readWriteLock.readLock().lock();
        try {
            return getLatestChannelTransactionUnsafe(blockHash, channelKey);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private Transaction getLatestChannelTransactionUnsafe(byte[] blockHash, byte[] channelKey) {
        if (Arrays.equals(latestConfirmed.getHash(), blockHash)) {
            return bc.getLatestChannelTransaction(blockHash, channelKey);
        }
        Block block = blocksCache.getBlock(blockHash);
        if (block == null) {
            return bc.getLatestChannelTransaction(blockHash, channelKey);
        }
        if (block.body != null) {
            for (int i = block.body.size() - 1; i >= 0; i--) {
                Transaction transaction = block.body.get(i);
                if ((transaction.type == Transaction.Type.CHANNEL_UPDATE.ordinal()
                        || transaction.type == Transaction.Type.CHANNEL_CLOSE.ordinal())
                        && Arrays.equals(transaction.to, channelKey)) {
                    transaction.height = block.nHeight;
                    return transaction;
                }
            }
        }
        return getLatestChannelTransactionUnsafe(block.hashPrevBlock, channelKey);
    }

    public boolean hasPayload(byte[] hash, int type, byte[] payload) {
        readWriteLock.readLock().lock();
        try {
            return hasPayloadUnsafe(hash, type, payload);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private boolean hasPayloadUnsafe(byte[] blockHash, int type, byte[] payload) {
        if (Arrays.equals(latestConfirmed.getHash(), blockHash)) {
            return bc.hasPayload(type, payload);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return true;
        }
        for (Transaction t : b.body) {
            if (t.payload != null && t.type == type && Arrays.equals(t.payload, payload)) {
                return true;
            }
        }
        return hasPayloadUnsafe(b.hashPrevBlock, type, payload);
    }

    /**
     * 计算区块确认所需的最小确认数（PLAN-005）：
     * <ul>
     *   <li><b>pos 模式</b>：按活跃验证人数 × 2/3，至少 1——自举单验证人即可确认，
     *       解决 PoS 下区块永不落 PG（共享链状态失效）问题</li>
     *   <li><b>pow/dpos 模式</b>：按 DPoS proposer 时间表（原语义）</li>
     * </ul>
     */
    private int computeLeastConfirms(Block block) {
        if ("pos".equalsIgnoreCase(consensusMode)) {
            int active = 0;
            if (validatorRegistry != null) {
                java.util.List<org.nexus.consensus.pos.Validator> vals = validatorRegistry.getActiveValidators();
                if (vals != null) {
                    active = vals.size();
                }
            }
            return Math.max(1, (int) Math.ceil(active * 2.0 / 3));
        }
        return (int) Math.ceil(
                proposersFactory.getProposers(getBlock(block.hashPrevBlock)).size() * 2.0 / 3);
    }

    public Block getLastConfirmed() {
        return latestConfirmed;
    }

    /**
     * 区块写库失败聚合快照（PLAN-039）。
     *
     * <p>只读、不依赖数据库；供 {@code GET /consensus/block-writer} 观测。</p>
     */
    public BlockWriteStats blockWriteStats() {
        return blockWriteStats;
    }

    // 写入区块
    public void writeBlock(Block block) {
        this.readWriteLock.writeLock().lock();
        try {
            // 这个区块所在高度已经被确认了
            if (block.nHeight <= latestConfirmed.nHeight) {
                return;
            }
            // 判断是否是孤块
            if (!Arrays.equals(this.latestConfirmed.getHash(), block.hashPrevBlock) && !blocksCache.hasBlock(block.hashPrevBlock)) {
                return;
            }
            // 已经写入过的区块
            if (blocksCache.hasBlock(block.getHash())) {
                return;
            }
            blocksCache.addBlock(block);

            // 写入事务索引
            if (!transactionIndex.containsKey(block.getHashHexString())) {
                transactionIndex.put(block.getHashHexString(), new HashSet<>());
            }
            block.body.forEach(t -> {
                t.height = block.nHeight;
                t.blockHash = block.getHash();
                transactionIndex.get(block.getHashHexString()).add(t.getHashHexString());
            });

            leastConfirms.put(block.getHashHexString(), computeLeastConfirms(block));
            List<Block> ancestors = blocksCache.getAncestors(block);
            for (Block b : ancestors) {
                if (!confirms.containsKey(b.getHashHexString())) {
                    confirms.put(b.getHashHexString(), new HashSet<>());
                }
                // 区块不能确认自己
                if (Arrays.equals(b.getHash(), block.getHash())) {
                    continue;
                }
                confirms.get(b.getHashHexString()).add(Hex.encodeHexString(block.body.get(0).to));
            }
            Collections.reverse(ancestors);

            // 试图查找被确认的区块，找到则更新到 db
            List<Block> confirmedAncestors = new ArrayList<>();
            for (int i = 0; i < ancestors.size(); i++) {
                Block b = ancestors.get(i);
                if (confirms.get(b.getHashHexString()).size() < leastConfirms.get(b.getHashHexString())) {
                    continue;
                }
                if (block.nHeight - b.nHeight < 3) {
                    continue;
                }
                // 发现有可以确认的区块
                confirmedAncestors = ancestors.subList(i, ancestors.size());
                Collections.reverse(confirmedAncestors);
                break;
            }

            if (confirmedAncestors.size() == 0) {
                return;
            }

            // 更新到 db
            for (int i = 0; i < confirmedAncestors.size(); ) {
                Block b = confirmedAncestors.get(i);
                // CAS 锁，等待上一个区块状态更新成功（带超时，防死锁）
                long waitDeadline = System.currentTimeMillis() + 60_000L;
                while (pendingBlock != null) {
                    if (System.currentTimeMillis() > waitDeadline) {
                        blockWriteStats.recordStateUpdateTimeout(pendingBlock.nHeight);
                        logger.error("Timed out waiting for pendingBlock state update at height "
                                + pendingBlock.nHeight + " — clearing to avoid deadlock.");
                        pendingBlock = null;
                        break;
                    }
                    try { Thread.sleep(100L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    logger.info("wait for account at" + new String(codec.encodeBlock(pendingBlock)) + " updated...");
                }
                boolean writeResult = bc.writeBlock(b);
                if (!writeResult) {
                    blockWriteStats.recordWriteFailure(b.nHeight);
                    // A2 修复（2026-08-31 交付前审计）：写失败不再无限重试。
                    // 原实现 continue 不自增 i → 同一块永久重试，且本循环持全局写锁
                    // —— 单块 DB 写失败即永久挂死整个节点。
                    // 现记录失败并跳过该块（交由后续确认轮次重新收集/重写），
                    // 释放锁让节点继续可用；后续轮次若 DB 恢复将补写该高度区间。
                    logger.error("write block at height " + b.nHeight + " to database failed, "
                            + "skipping this block (will be retried on next confirmation pass) "
                            + "to avoid holding global write lock forever");
                    i++;
                    continue;
                }
                logger.info("write block at height " + b.nHeight + " to db success");
                pendingBlock = b;
                ctx.publishEvent(new NewBlockEvent(this, b));
                ctx.publishEvent(new NewBestBlockEvent(this, b));
                i++;
            }
            long finalWaitDeadline = System.currentTimeMillis() + 60_000L;
            while (pendingBlock != null) {
                if (System.currentTimeMillis() > finalWaitDeadline) {
                    blockWriteStats.recordStateUpdateTimeout(pendingBlock.nHeight);
                    logger.error("Timed out waiting for final pendingBlock state update at height "
                            + pendingBlock.nHeight + " — clearing to avoid deadlock.");
                    pendingBlock = null;
                    break;
                }
                try { Thread.sleep(100L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                logger.info("wait for account at" + new String(codec.encodeBlock(pendingBlock)) + " updated...");
            }
        } finally {
            this.readWriteLock.writeLock().unlock();
        }
    }

    // 获取包含未确认的区块
    public List<Block> getBlocks(long startHeight, long stopHeight, int sizeLimit, boolean clipInitial) {
        if (sizeLimit == 0 || startHeight > stopHeight) {
            return new ArrayList<>();
        }
        this.readWriteLock.readLock().lock();
        try {
            BlocksCache c = new BlocksCache();
            // 从数据库获取一部分
            if (startHeight < latestConfirmed.nHeight) {
                c.addBlocks(bc.getBlocks(startHeight, stopHeight, sizeLimit, clipInitial));
            }
            List<Block> blocks = blocksCache.getAll();
            blocks.add(latestConfirmed);

            // 从 forkdb 获取一部分
            blocks.stream().filter((b) -> b.nHeight >= startHeight && b.nHeight <= stopHeight)
                    .forEach(c::addBlock);

            // 按需进行裁剪
            List<Block> all = c.getAll();
            if (sizeLimit > all.size() || sizeLimit < 0) {
                sizeLimit = all.size();
            }
            if (clipInitial) {
                return all.subList(all.size() - sizeLimit, all.size());
            }
            return all.subList(0, sizeLimit);
        } finally {
            this.readWriteLock.readLock().unlock();
        }
    }

    public AccountState getAccount(byte[] blockHash, byte[] publicKeyHash) {
        readWriteLock.readLock().lock();
        try {
            return getAccountUnsafe(blockHash, publicKeyHash);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private Map<String, AccountState> getAccountsUnsafe(byte[] blockHash, Collection<byte[]> publicKeyHashes) {
        Map<String, AccountState> res = new HashMap<>();
        for (byte[] h : publicKeyHashes) {
            AccountState account = getAccountUnsafe(blockHash, h);
            if (account == null) {
                return null;
            }
            res.put(Hex.encodeHexString(h), account);
        }
        return res;
    }

    public Map<String, AccountState> getAccounts(byte[] blockHash, Collection<byte[]> publicKeyHashes) {
        readWriteLock.writeLock().lock();
        try {
            return getAccountsUnsafe(blockHash, publicKeyHashes);
        } finally {
            readWriteLock.writeLock().unlock();
        }
    }

    // 获取到某一区块（包含该区块)的某个账户的状态，用于对后续区块的事务进行验证
    private AccountState getAccountUnsafe(byte[] blockHash, byte[] publicKeyHash) {

        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return getAccount(publicKeyHash);
        }
        Block header = blocksCache.getBlock(blockHash);
        if (header == null || header.nHeight < latestConfirmed.nHeight) {
            return null;
        }
        // 判断新的区块是否在 main fork 上面;
//        Block ancestor = blocksCache.getAncestor(header, latestConfirmed.nHeight);
//        if (ancestor == null || !Arrays.equals(latestConfirmed.getHash(), ancestor.getHash())) {
//            return null;
//        }
        // 判断是否在缓存中
        String blockKey = Hex.encodeHexString(blockHash);
        String accountKey = Hex.encodeHexString(publicKeyHash);
        if (cache.containsKey(blockKey) && cache.get(blockKey).containsKey(accountKey)) {
            return cache.get(blockKey).get(accountKey).copy();
        }
        // 如果缓存不存在则进行回溯
        AccountState account = getAccountUnsafe(header.hashPrevBlock, publicKeyHash);
        if (account == null) {
            boolean confirmedParent = Arrays.equals(header.hashPrevBlock, latestConfirmed.getHash());
            if (!confirmedParent && blocksCache.getBlock(header.hashPrevBlock) == null) {
                // 父块不在本分叉可解析范围内：该分叉不可用，按既有约定返回 null。
                return null;
            }
            // 父块在缓存/已确认范围内却拿不到状态：这是确定性重放缺口，
            // 不是存储短时故障，交给上层按不可用链拒绝而不是无限重试。
            throw new CachedBlockReplayException(
                    "cached block ancestor state unavailable at height " + header.nHeight);
        }
        Block block = blocksCache.getBlock(blockHash);
        // 把这个区块的事务应用到上一个区块获取的 account，生成新的 account
        for (Transaction tx : block.body) {
            tx.height = block.nHeight;
        }
        AccountState res = applyTransactions(block.body, account.copy());
        if (res == null) {
            // 确定性重放失败：不缓存 null，也不伪装成存储故障；由调用方按无效区块拒绝。
            logger.error("cached block account replay failed at height " + block.nHeight
                    + " for account " + accountKey);
            return null;
        }
        if (!cache.containsKey(blockKey)) {
            cache.put(blockKey, new ConcurrentHashMap<>());
        }
        cache.get(blockKey).put(accountKey, res);
        return res.copy();
    }

    // 获取已经持久化的账户
    private AccountState getAccount(byte[] publicKeyHash) {
        Optional<Account> account = accountDB.hasAccount(publicKeyHash);
        AccountState accountState = account.map(x -> {
            AccountState accountState1 = new AccountState();
            accountState1.setAccount(x);
            return accountState1;
        }).orElse(new AccountState(publicKeyHash));

        List<Incubator> incubatorList = incubatorDB.selectList(publicKeyHash);
        Map<String, Incubator> inester = new HashMap<>();
        if (incubatorList.size() > 0) {
            inester = incubatorList.stream().collect(toMap(i -> Hex.encodeHexString(i.getTxid_issue()), i -> i));
        }
        accountState.setInterestMap(inester);
        List<Incubator> shareList = incubatorDB.selectShareList(publicKeyHash);
        Map<String, Incubator> share = new HashMap<>();
        if (shareList.size() > 0) {
            share = shareList.stream().collect(toMap(i -> Hex.encodeHexString(i.getTxid_issue()), i -> i));
        }
        accountState.setShareMap(share);
        return accountState;
    }

    public List<Block> getAll() {
        readWriteLock.readLock().lock();
        try {
            return blocksCache.getAll();
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public long AverageFee(){
        List<Block> list=getBestChain(10);
        List<Transaction> transactionList=new ArrayList<>();
        list.stream().map(m->m.body).filter(f->f!=null).forEach(f->transactionList.addAll(f));
        Set<Long> longSet=transactionList.stream()
                .filter(transaction -> transaction.type!=Transaction.Type.COINBASE.ordinal())
                .map(Transaction::getFee).collect(toSet());
        if(longSet.size()==0){
            return 0;
        }
        long total=longSet.stream().reduce(Long::sum).orElse(0L);
        return total/longSet.size();
    }

    // get the best chain of forkdb
    public List<Block> getBestChain(int limit) {
        readWriteLock.readLock().lock();
        try {
            List<Block> blocks = blocksCache.getAllForks().get(0);
            if (blocks.size() >= limit) return blocks.subList(0, limit);
            long toFetch = limit- blocks.size();
            List<Block> fetched = bc.getHeaders(blocks.get(0).nHeight - toFetch, (int) toFetch);
            fetched.addAll(blocks);
            return fetched;
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    // count blocks after timestamp
    public long countBlocksAfter(long timestamp) {
        readWriteLock.readLock().lock();
        try {
            return blocksCache.getAll().stream().filter(x -> x.nTime >= timestamp).count() +
                    bc.countBlocksAfter(timestamp);
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    // average blocks interval
    public double averageBlocksInterval() {
        readWriteLock.readLock().lock();
        try {
            List<Block> best = blocksCache.getAllForks().get(0);
            if (best.size() >= 10) {
                best = best.subList(0, 10);
                BigDecimal bd = new BigDecimal((best.get(best.size() - 1).nTime - best.get(0).nTime) / (9.0));
                return bd.setScale(2,BigDecimal.ROUND_HALF_UP).doubleValue();
            }
            long toFetch = 10 - best.size();
            List<Block> fetched = bc.getHeaders(best.get(0).nHeight - toFetch, (int) toFetch);
            BigDecimal bd = new BigDecimal((best.get(best.size() - 1).nTime - fetched.get(0).nTime) / (9.0));
            return bd.setScale(2,BigDecimal.ROUND_HALF_UP).doubleValue();
        } finally {
            readWriteLock.readLock().unlock();
        }
    }


    private AccountState applyCoinbase(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        // 如果该账户不是 coinbase 地址退出
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance += tx.amount;
        account.setBalance(balance);
//        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);
        return accountState;
    }

    private AccountState applyTransfer(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        long balance;
        if (Arrays.equals(RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from)), account.getPubkeyHash())) {
            balance = account.getBalance();
            balance -= tx.amount;
            balance -= tx.getFee();
            account.setBalance(balance);
            account.setNonce(tx.nonce);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        if (Arrays.equals(tx.to, account.getPubkeyHash())) {
            balance = account.getBalance();
            balance += tx.amount;
            account.setBalance(balance);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        return accountState;
    }

    private AccountState applyIncubate(Transaction tx, AccountState accountState) throws InvalidProtocolBufferException, DecoderException {
        Account account = accountState.getAccount();
        HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(tx.payload);
        int days = payloadproto.getType();
        String sharpub = payloadproto.getSharePubkeyHash();
        long balance;
        if (Arrays.equals(tx.to, account.getPubkeyHash())) {
            balance = account.getBalance();
            balance -= tx.getFee();
            balance -= tx.amount;
            long incub = account.getIncubatecost();
            incub += tx.amount;
            account.setBalance(balance);
            account.setIncubatecost(incub);
            account.setNonce(tx.nonce);
            account.setBlockHeight(tx.height);
            Incubator incubator = new Incubator(tx.to, tx.getHash(), tx.height, tx.amount, tx.getInterest(tx.height, rateTable, days), tx.height, days);
            Map<String, Incubator> maps = accountState.getInterestMap();
            maps.put(Hex.encodeHexString(tx.getHash()), incubator);
            accountState.setInterestMap(maps);
            accountState.setAccount(account);
        }
        if (sharpub != null && !sharpub.equals("")) {
            byte[] sharepublic = Hex.decodeHex(sharpub.toCharArray());
            if (Arrays.equals(sharepublic, account.getPubkeyHash())) {
                Incubator share = new Incubator(sharepublic, tx.getHash(), tx.height, tx.amount, days, tx.getShare(tx.height, rateTable, days), tx.height);
                Map<String, Incubator> sharemaps = accountState.getShareMap();
                sharemaps.put(Hex.encodeHexString(tx.getHash()), share);
                accountState.setShareMap(sharemaps);
            }
        }
        if (Arrays.equals(IncubatorAddress.resultpubhash(), account.getPubkeyHash())) {
            balance = account.getBalance();
            balance -= tx.amount;
            long nonce = account.getNonce();
            nonce++;
            account.setBalance(balance);
            account.setNonce(nonce);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        return accountState;
    }

    private AccountState applyExtractInterest(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        long balance;
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        balance = account.getBalance();
        balance -= tx.getFee();
        balance += tx.amount;
        account.setBalance(balance);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);

        Map<String, Incubator> map = accountState.getInterestMap();
        Incubator incubator = map.get(Hex.encodeHexString(tx.payload));
        if (incubator == null) {
            logger.info("Interest payload:" + Hex.encodeHexString(tx.payload) + "--->tx:" + tx.getHashHexString());
            return accountState;
        }
        incubator = merkleRule.UpdateExtIncuator(tx, tx.height, incubator);
        map.put(Hex.encodeHexString(tx.payload), incubator);
        accountState.setInterestMap(map);
        return accountState;
    }

    private AccountState applyExtractSharingProfit(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance -= tx.getFee();
        balance += tx.amount;
        account.setBalance(balance);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);

        Map<String, Incubator> map = accountState.getShareMap();
        Incubator incubator = map.get(Hex.encodeHexString(tx.payload));
        if (incubator == null) {
            logger.info("Share payload:" + Hex.encodeHexString(tx.payload) + "--->tx:" + tx.getHashHexString());
            return accountState;
        }
        incubator = merkleRule.UpdateExtIncuator(tx, tx.height, incubator);
        map.put(Hex.encodeHexString(tx.payload), incubator);
        accountState.setShareMap(map);
        return accountState;
    }

    private static byte[] senderHash(Transaction tx) {
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from));
    }

    private static boolean isSender(Transaction tx, Account account) {
        return account.getPubkeyHash() != null
                && Arrays.equals(senderHash(tx), account.getPubkeyHash());
    }

    private static void requireSenderEnvelope(Transaction tx, long amount, boolean allowAmount) {
        if (tx.from == null || tx.from.length != 32) {
            throw new IllegalArgumentException("cached replay sender public key is invalid");
        }
        if (tx.to == null || tx.to.length != 20) {
            throw new IllegalArgumentException("cached replay recipient is invalid");
        }
        if (!allowAmount && amount != 0) {
            throw new IllegalArgumentException("cached replay amount must be zero");
        }
        if (allowAmount && amount <= 0) {
            throw new IllegalArgumentException("cached replay amount must be positive");
        }
        if (tx.getFeeExact() < 0) {
            throw new IllegalArgumentException("cached replay fee must be non-negative");
        }
    }

    private static void applySenderDebit(Transaction tx, Account account, long debit) {
        if (tx.nonce <= account.getNonce() || tx.nonce > TransactionCheck.MAX_TX_NONCE) {
            throw new IllegalArgumentException("cached replay sender nonce is out of range");
        }
        if (account.getBalance() < debit) {
            throw new IllegalArgumentException("cached replay has insufficient sender balance");
        }
        account.setBalance(Math.subtractExact(account.getBalance(), debit));
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
    }

    private static void applyCredit(Transaction tx, Account account, long credit) {
        long balance = Math.addExact(account.getBalance(), credit);
        if (balance < 0) {
            throw new IllegalArgumentException("cached replay would produce a negative balance");
        }
        account.setBalance(balance);
        account.setBlockHeight(tx.height);
    }

    private record ParsedChannelUpdate(ChannelConsensusUpdate update, byte[] channelKey,
                                       String participant1Hex, String participant2Hex) {
    }

    private record ParsedBatch(long total, Map<String, Long> creditsByHash) {
    }

    private ParsedChannelUpdate channelUpdate(Transaction tx) {
        String key = "channel:" + tx.getHashHexString();
        Object cached = paymentPayloadCache.get(key);
        if (cached instanceof ParsedChannelUpdate parsed) {
            return parsed;
        }
        ChannelConsensusUpdate update = ChannelConsensusUpdate.fromJson(tx.payload);
        if (update == null) {
            throw new IllegalArgumentException("cached channel payload is missing");
        }
        update.verifySignatures();
        ParsedChannelUpdate parsed = new ParsedChannelUpdate(
                update,
                ChannelExecutionKernel.channelKey(update.getChannelId()),
                Hex.encodeHexString(RipemdUtility.ripemd160(
                        SHA3Utility.keccak256(update.publicKey1Bytes()))),
                Hex.encodeHexString(RipemdUtility.ripemd160(
                        SHA3Utility.keccak256(update.publicKey2Bytes()))));
        paymentPayloadCache.put(key, parsed);
        return parsed;
    }

    private ParsedBatch batchPayload(Transaction tx) {
        String key = "batch:" + tx.getHashHexString();
        Object cached = paymentPayloadCache.get(key);
        if (cached instanceof ParsedBatch parsed) {
            return parsed;
        }
        List<BatchTransferPayload.TransferItem> items = BatchTransferPayload.parse(tx.payload);
        BatchTransferPayload.validate(items, MAX_BATCH_RECIPIENTS, MAX_BATCH_TOTAL_AMOUNT);
        long total = BatchTransferPayload.getTotalAmount(items);
        if (tx.amount != total) {
            throw new IllegalArgumentException("cached replay batch amount does not match payload total");
        }
        Map<String, Long> credits = new HashMap<>();
        for (BatchTransferPayload.TransferItem item : items) {
            if (KeystoreAction.verifyAddress(item.getAddress()) != 0) {
                throw new IllegalArgumentException("cached replay batch recipient address is invalid");
            }
            String recipientHex = Hex.encodeHexString(
                    KeystoreAction.addressToPubkeyHash(item.getAddress()));
            credits.merge(recipientHex, item.getAmount(), Math::addExact);
        }
        ParsedBatch parsed = new ParsedBatch(total, Map.copyOf(credits));
        paymentPayloadCache.put(key, parsed);
        return parsed;
    }

    private StableCoinConsensusOperation stableOperation(
            Transaction tx, Transaction.Type expectedType) {
        String key = "stable:" + tx.getHashHexString();
        Object cached = paymentPayloadCache.get(key);
        StableCoinConsensusOperation operation;
        if (cached instanceof StableCoinConsensusOperation cachedOperation) {
            operation = cachedOperation;
        } else {
            operation = StableCoinConsensusOperation.fromJson(tx.payload);
            if (operation == null) {
                throw new IllegalArgumentException("cached stablecoin payload is missing");
            }
            StableCoinConsensusOperation.OperationType expected =
                    expectedType == Transaction.Type.MINT_STABLECOIN
                            ? StableCoinConsensusOperation.OperationType.MINT
                            : StableCoinConsensusOperation.OperationType.REDEEM;
            if (operation.getOperationType() != expected) {
                throw new IllegalArgumentException("cached stablecoin payload type mismatch");
            }
            requireSenderEnvelope(tx, tx.amount, true);
            byte[] expectedTo = operation.hasPrevious()
                    ? StableCoinExecutionKernel.positionKey(operation.getPositionId())
                    : new byte[20];
            if (!Arrays.equals(tx.to, expectedTo)) {
                throw new IllegalArgumentException("cached stablecoin recipient does not match position key");
            }
            paymentPayloadCache.put(key, operation);
        }
        return operation;
    }

    /** Cached-parent materialization for CHANNEL_OPEN: sender pays amount + fee. */
    private AccountState applyChannelOpen(Transaction tx, AccountState accountState) {
        requireSenderEnvelope(tx, tx.amount, true);
        Account account = accountState.getAccount();
        if (!isSender(tx, account)) {
            return accountState;
        }
        applySenderDebit(tx, account, Math.addExact(tx.amount, tx.getFeeExact()));
        accountState.setAccount(account);
        return accountState;
    }

    /** Cached-parent materialization for CHANNEL_UPDATE: only the fee payer changes. */
    private AccountState applyChannelUpdate(Transaction tx, AccountState accountState) {
        requireSenderEnvelope(tx, tx.amount, false);
        ParsedChannelUpdate parsed = channelUpdate(tx);
        if (!Arrays.equals(tx.to, parsed.channelKey())) {
            throw new IllegalArgumentException("cached channel update does not address its channel key");
        }
        String txSenderHex = Hex.encodeHexString(senderHash(tx));
        if (!txSenderHex.equals(parsed.participant1Hex())
                && !txSenderHex.equals(parsed.participant2Hex())) {
            throw new IllegalArgumentException("cached channel fee payer is not a participant");
        }
        Account account = accountState.getAccount();
        if (account.getPubkeyHash() == null
                || !txSenderHex.equals(Hex.encodeHexString(account.getPubkeyHash()))) {
            return accountState;
        }
        applySenderDebit(tx, account, tx.getFeeExact());
        accountState.setAccount(account);
        return accountState;
    }

    /** Cached-parent materialization for CHANNEL_CLOSE: fee plus signed final balances. */
    private AccountState applyChannelClose(Transaction tx, AccountState accountState) {
        requireSenderEnvelope(tx, tx.amount, false);
        ParsedChannelUpdate parsed = channelUpdate(tx);
        if (!Arrays.equals(tx.to, parsed.channelKey())) {
            throw new IllegalArgumentException("cached channel close does not address its channel key");
        }
        Account account = accountState.getAccount();
        if (account.getPubkeyHash() == null) {
            return accountState;
        }
        String accountHex = Hex.encodeHexString(account.getPubkeyHash());
        String txSenderHex = Hex.encodeHexString(senderHash(tx));
        if (!txSenderHex.equals(parsed.participant1Hex())
                && !txSenderHex.equals(parsed.participant2Hex())) {
            throw new IllegalArgumentException("cached channel fee payer is not a participant");
        }
        boolean sender = accountHex.equals(txSenderHex);
        boolean participant1 = accountHex.equals(parsed.participant1Hex());
        boolean participant2 = accountHex.equals(parsed.participant2Hex());
        if (!sender && !participant1 && !participant2) {
            return accountState;
        }
        if (sender && account.getBalance() < tx.getFeeExact()) {
            throw new IllegalArgumentException("cached replay has insufficient balance for channel fee");
        }
        if (sender && (tx.nonce <= account.getNonce()
                || tx.nonce > TransactionCheck.MAX_TX_NONCE)) {
            throw new IllegalArgumentException("cached replay sender nonce is out of range");
        }
        ChannelConsensusUpdate update = parsed.update();
        long delta = sender ? Math.negateExact(tx.getFeeExact()) : 0L;
        if (participant1) {
            delta = Math.addExact(delta, update.getBalance1());
        }
        if (participant2) {
            delta = Math.addExact(delta, update.getBalance2());
        }
        applyCredit(tx, account, delta);
        if (sender) {
            account.setNonce(tx.nonce);
        }
        accountState.setAccount(account);
        return accountState;
    }

    /** Cached-parent materialization for BATCH_TRANSFER: sender debit plus recipient credits. */
    private AccountState applyBatchTransfer(Transaction tx, AccountState accountState) {
        requireSenderEnvelope(tx, tx.amount, true);
        ParsedBatch parsed = batchPayload(tx);
        Account account = accountState.getAccount();
        if (account.getPubkeyHash() == null) {
            return accountState;
        }
        String accountHex = Hex.encodeHexString(account.getPubkeyHash());
        boolean sender = isSender(tx, account);
        Long credit = parsed.creditsByHash().get(accountHex);
        if (!sender && credit == null) {
            return accountState;
        }
        if (sender) {
            applySenderDebit(tx, account, Math.addExact(parsed.total(), tx.getFeeExact()));
        }
        if (credit != null) {
            applyCredit(tx, account, credit);
        }
        accountState.setAccount(account);
        return accountState;
    }

    /** Cached-parent materialization for MINT_STABLECOIN: collateral and fee leave the sender. */
    private AccountState applyStableCoinMint(Transaction tx, AccountState accountState) {
        StableCoinConsensusOperation operation = stableOperation(
                tx, Transaction.Type.MINT_STABLECOIN);
        Account account = accountState.getAccount();
        if (!isSender(tx, account)) {
            return accountState;
        }
        applySenderDebit(tx, account,
                Math.addExact(operation.getCollateral(), tx.getFeeExact()));
        accountState.setAccount(account);
        return accountState;
    }

    /** Cached-parent materialization for REDEEM_STABLECOIN: signed previous state yields the return. */
    private AccountState applyStableCoinRedeem(Transaction tx, AccountState accountState) {
        StableCoinConsensusOperation operation = stableOperation(
                tx, Transaction.Type.REDEEM_STABLECOIN);
        Account account = accountState.getAccount();
        if (!isSender(tx, account)) {
            return accountState;
        }
        if (account.getBalance() < tx.getFeeExact()) {
            throw new IllegalArgumentException("cached replay has insufficient balance for redeem fee");
        }
        if (tx.nonce <= account.getNonce() || tx.nonce > TransactionCheck.MAX_TX_NONCE) {
            throw new IllegalArgumentException("cached replay sender nonce is out of range");
        }
        long returned = operation.previousState()
                .withRedeem(tx.amount, tx.height).returnedCollateral();
        applyCredit(tx, account, Math.subtractExact(returned, tx.getFeeExact()));
        account.setNonce(tx.nonce);
        accountState.setAccount(account);
        return accountState;
    }

    // 调用前先执行深拷贝
    public AccountState applyTransaction(Transaction tx, AccountState accountState) throws Exception {
        int type = tx.type;
        switch (type) {
            case 0x00:
                return applyCoinbase(tx, accountState);
            case 0x01:
                return applyTransfer(tx, accountState);
            case 0x02:
                return applyVote(tx, accountState);
            case 0x03:
                return applyDeposit(tx, accountState);
            case 0x09:
                return applyIncubate(tx, accountState);
            case 0x0a:
                return applyExtractInterest(tx, accountState);
            case 0x0b:
                return applyExtractSharingProfit(tx, accountState);
            case 0x0c:
                return applyExtractCost(tx, accountState);
            case 0x0d:
                return applyCancelVote(tx, accountState);
            case 0x0e:
                return applyMortgage(tx, accountState);
            case 0x0f:
                return applyCancelMortgage(tx, accountState);
            case 0x10:
                return applyChannelOpen(tx, accountState);
            case 0x11:
                return applyChannelUpdate(tx, accountState);
            case 0x12:
                return applyChannelClose(tx, accountState);
            case 0x13:
                return applyBatchTransfer(tx, accountState);
            case 0x14:
                return applyStableCoinMint(tx, accountState);
            case 0x15:
                return applyStableCoinRedeem(tx, accountState);
            default:
                throw new Exception("unsupported transaction type: " + Transaction.Type.values()[type].toString());
        }
    }

    private AccountState applyExtractCost(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance -= tx.getFee();
        balance += tx.amount;
        long incub = account.getIncubatecost();
        incub -= tx.amount;
        account.setBalance(balance);
        account.setIncubatecost(incub);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);

        Map<String, Incubator> map = accountState.getInterestMap();
        Incubator incubator = map.get(Hex.encodeHexString(tx.payload));
        if (incubator == null) {
            logger.info("Cost payload:" + Hex.encodeHexString(tx.payload) + "--->tx:" + tx.getHashHexString());
            return accountState;
        }
        incubator.setCost(0);
        incubator.setHeight(tx.height);
        map.put(Hex.encodeHexString(tx.payload), incubator);
        accountState.setInterestMap(map);
        return accountState;
    }

    private AccountState applyDeposit(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance -= tx.getFee();
        account.setBalance(balance);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);
        return accountState;
    }

    private AccountState applyVote(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        long balance;
        if (Arrays.equals(RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from)), account.getPubkeyHash())) {
            balance = account.getBalance();
            balance -= tx.amount;
            balance -= tx.getFee();
            account.setBalance(balance);
            account.setNonce(tx.nonce);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        if (Arrays.equals(tx.to, account.getPubkeyHash())) {
            long vote = account.getVote();
            vote += tx.amount;
            account.setVote(vote);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        return accountState;
    }

    private AccountState applyCancelVote(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        long balance;
        if (Arrays.equals(RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from)), account.getPubkeyHash())) {
            balance = account.getBalance();
            balance += tx.amount;
            balance -= tx.getFee();
            account.setBalance(balance);
            account.setNonce(tx.nonce);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        if (Arrays.equals(tx.to, account.getPubkeyHash())) {
            long vote = account.getVote();
            vote -= tx.amount;
            account.setVote(vote);
            account.setBlockHeight(tx.height);
            accountState.setAccount(account);
        }
        return accountState;
    }

    public AccountState applyMortgage(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance -= tx.getFee();
        balance -= tx.amount;
        long mortgage = account.getMortgage();
        mortgage += tx.amount;
        account.setBalance(balance);
        account.setMortgage(mortgage);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);
        return accountState;
    }

    private AccountState applyCancelMortgage(Transaction tx, AccountState accountState) {
        Account account = accountState.getAccount();
        if (!Arrays.equals(tx.to, account.getPubkeyHash())) {
            return accountState;
        }
        long balance = account.getBalance();
        balance -= tx.getFee();
        long mortgage = account.getMortgage();
        mortgage -= tx.amount;
        account.setBalance(balance);
        account.setMortgage(mortgage);
        account.setNonce(tx.nonce);
        account.setBlockHeight(tx.height);
        accountState.setAccount(account);
        return accountState;
    }

    public AccountState applyTransactions(List<Transaction> txs, AccountState account) {
        for (Transaction transaction : txs) {
            try {
                if (account == null) {
                    return null;
                }
                account = applyTransaction(transaction, account);
            } catch (AccountStoreUnavailableException | org.springframework.dao.DataAccessException e) {
                // 真实存储故障必须保留重试语义，不能降级成"无效区块"。
                throw e;
            } catch (Exception e) {
                logger.error("applyTransaction failed, aborting batch", e);
                return null;
            }

        }
        return account;
    }

    public List<Transaction> getTransactionsByTo(byte[] publicKeyHash, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByTo(best.getHash(), publicKeyHash, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public List<Transaction> getTransactionsByFrom(byte[] publicKey, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByFrom(best.getHash(), publicKey, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public List<Transaction> getTransactionsByFromAndTo(byte[] from, byte[] to, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByFromAndTo(best.getHash(), from, to, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public List<Transaction> getTransactionsByToAndType(int type, byte[] publicKeyHash, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByToAndType(type, best.getHash(), publicKeyHash, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public List<Transaction> getTransactionsByFromAndType(int type, byte[] publicKey, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByFromAndType(type, best.getHash(), publicKey, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    public List<Transaction> getTransactionsByFromToAndType(int type, byte[] from, byte[] to, int offset, int limit) {
        readWriteLock.readLock().lock();
        try {
            Block best = getBestBlockUnsafe();
            return getTransactionsByFromToAndType(type, best.getHash(), from, to, offset, limit).stream().limit(limit).collect(toList());
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    private List<Transaction> getTransactionsByTo(byte[] blockHash, byte[] publicKeyHash, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByTo(publicKeyHash, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByTo(b.hashPrevBlock, publicKeyHash, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> Arrays.equals(tx.to, publicKeyHash)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByTo(b.hashPrevBlock, publicKeyHash, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

    private List<Transaction> getTransactionsByFrom(byte[] blockHash, byte[] publicKey, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByFrom(publicKey, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByFrom(b.hashPrevBlock, publicKey, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> Arrays.equals(tx.from, publicKey)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByFrom(b.hashPrevBlock, publicKey, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

    private List<Transaction> getTransactionsByFromAndTo(byte[] blockHash, byte[] from, byte[] to, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByFromAndTo(from, to, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByFromAndTo(b.hashPrevBlock, from, to, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> Arrays.equals(tx.from, from) && Arrays.equals(tx.to, to)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByFromAndTo(b.hashPrevBlock, from, to, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

    private List<Transaction> getTransactionsByToAndType(int type, byte[] blockHash, byte[] publicKeyHash, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByToAndType(type, publicKeyHash, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByToAndType(type, b.hashPrevBlock, publicKeyHash, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> tx.type == type && Arrays.equals(tx.to, publicKeyHash)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByToAndType(type, b.hashPrevBlock, publicKeyHash, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

    private List<Transaction> getTransactionsByFromAndType(int type, byte[] blockHash, byte[] publicKey, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByFromAndType(type, publicKey, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByFromAndType(type, b.hashPrevBlock, publicKey, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> tx.type == type && Arrays.equals(tx.from, publicKey)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByFromAndType(type, b.hashPrevBlock, publicKey, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

    private List<Transaction> getTransactionsByFromToAndType(int type, byte[] blockHash, byte[] from, byte[] to, int offset, int limit) {
        if (Arrays.equals(blockHash, latestConfirmed.getHash())) {
            return bc.getTransactionsByFromToAndType(type, from, to, offset, limit);
        }
        Block b = blocksCache.getBlock(blockHash);
        if (b == null) {
            return new ArrayList<>();
        }
        if (b.body == null) {
            return getTransactionsByFromToAndType(type, b.hashPrevBlock, from, to, offset, limit);
        }
        List<Transaction> transactions = b.body.stream().filter(tx -> tx.type == type && Arrays.equals(tx.from, from) && Arrays.equals(tx.to, to)).collect(toList());
        List<Transaction> transactionsPrevBlocks = getTransactionsByFromToAndType(type, b.hashPrevBlock, from, to, offset, limit);
        transactionsPrevBlocks.addAll(transactions);
        return transactionsPrevBlocks;
    }

}
