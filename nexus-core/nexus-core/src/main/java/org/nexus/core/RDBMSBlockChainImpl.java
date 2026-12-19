/*
 * Copyright (c) [2018]
 * This file is part of the java-nexuscore
 *
 * The java-nexuscore is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The java-nexuscore is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with the java-nexuscore. If not, see <http://www.gnu.org/licenses/>.
 */

package org.nexus.core;

import org.apache.commons.codec.binary.Hex;
import org.apache.commons.dbcp2.BasicDataSource;
import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.util.Assert;
import org.nexus.Start;
import org.nexus.util.Arrays;
import org.nexus.core.account.Transaction;
import org.nexus.core.orm.BlockMapper;
import org.nexus.core.orm.TransactionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.stream.Collectors;

/**
 * @author sal 1564319846@qq.com
 * block query/write based on relational database with concurrently safety
 */
@Component
public class RDBMSBlockChainImpl implements NexusChainBlockChain {
    private JdbcTemplate tmpl;
    private TransactionTemplate txTmpl;
    private Block genesis;

    private static final Logger logger = LoggerFactory.getLogger(RDBMSBlockChainImpl.class);

    /**
     * Candidate cap for index-first fork lookups. When exceeded, the lookup
     * falls back to the ancestor scan so correctness never depends on the cap.
     */
    private static final int MAX_LOOKUP_CANDIDATES = 256;

    /** Immutable header rows; a bounded LRU avoids repeated ancestor-walk queries. */
    private static final int ANCESTOR_CACHE_SIZE = 50_000;
    private Map<String, Ancestor> ancestorCache =
            new ConcurrentLinkedHashMap.Builder<String, Ancestor>()
                    .maximumWeightedCapacity(ANCESTOR_CACHE_SIZE).build();

    private <T> T getOne(List<T> res) {
        if (res.size() == 0) {
            return null;
        }
        return res.get(0);
    }

    private void createTableAndIndices(BasicDataSource basicDataSource) throws Exception {
        String ddl = "ddl.sql";
        Resource resource;
        try {
            resource = new ClassPathResource(ddl);
        } catch (RuntimeException e) {
            resource = new FileSystemResource(ddl);
        }
        assert resource.exists();
        ScriptUtils.executeSqlScript(basicDataSource.getConnection(), resource);
    }

    public void clearData() {
        tmpl.batchUpdate("drop table if exists header",
                "drop table if exists transaction",
                "drop table if exists transaction_index",
                "drop table if exists account",
                "drop table if exists incubator_state");
        ancestorCache.clear();
    }

    // get block body
    private List<Transaction> getBlockBody(Block header) {
        if (header == null) {
            return new ArrayList<>();
        }
        return tmpl.query("select tx.*, ti.block_hash, h.height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where ti.block_hash = ? order by ti.tx_index", new Object[]{header.getHash()}, new TransactionMapper());
    }

    private Block getBlockFromHeader(Block block) {
        if (block == null) {
            return null;
        }
        block.body = getBlockBody(block);
        return block;
    }

    // reduce ios
    private List<Block> getBlocksFromHeaders(List<Block> headers) {
        if (headers.size() == 0) {
            return new ArrayList<>();
        }
        Map<String, Block> cache = new HashMap<>();
        for (Block b : headers) {
            cache.put(b.getHashHexString(), b);
            b.body = new ArrayList<>();
        }
        NamedParameterJdbcTemplate namedParameterJdbcTemplate =
                new NamedParameterJdbcTemplate(tmpl);
        Map<String, Object> paramMap = new HashMap<>();
        paramMap.put("blocksHash", headers.stream().map(Block::getHash).collect(Collectors.toList()));
        List<Transaction> transactions = namedParameterJdbcTemplate.query("select tx.*, ti.block_hash, h.height from transaction as tx inner join transaction_index as ti on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where ti.block_hash in (:blocksHash) order by ti.tx_index", paramMap, new TransactionMapper());
        for (Transaction tx : transactions) {
            cache.get(Hex.encodeHexString(tx.blockHash)).body.add(tx);
        }
        return cache.values().stream().sorted(Comparator.comparingLong(x -> x.nHeight)).collect(Collectors.toList());
    }

    // write header with total weight
    private void writeHeader(Block header) {
        // PLAN-013b：共享 PG 幂等写——多节点共享链状态时，B 写 A 已落库的块
        // （同 block_hash）会主键冲突（真机实证 duplicate key violates unique
        // constraint → propose 中断）。ON CONFLICT DO NOTHING 幂等跳过。
        tmpl.update("insert into header " +
                        "(block_hash, version, hash_prev_block, " +
                        "hash_merkle_root, hash_merkle_state, hash_merkle_incubate," +
                        "height, created_at, nonce, nBits," +
                        "block_notice, is_canonical, total_weight) values (?,?,?,?,?,?,?,?,?,?,?,?,?) " +
                        "ON CONFLICT DO NOTHING",
                header.getHash(), header.nVersion, header.hashPrevBlock,
                header.hashMerkleRoot, header.hashMerkleState, header.hashMerkleIncubate, header.nHeight,
                header.nTime, header.nNonce, header.nBits,
                header.blockNotice, true, header.totalWeight);
    }

    private void writeBody(Block block) {
        if (block.body == null || block.size() == 0) {
            return;
        }
        List<Object[]> args0 = new ArrayList<>();
        for (int i = 0; i < block.body.size(); i++) {
            Transaction tx = block.body.get(i);
            args0.add(new Object[]{
                    tx.version,
                    tx.getHash(), tx.type, tx.nonce,
                    tx.from, tx.gasPrice, tx.amount,
                    tx.payload, tx.signature, tx.to
            });
        }

        // 写入 transaction 表
        // 使用 "on conflict do nothing"（不指定列）以同时兼容 PostgreSQL 和 H2
        tmpl.batchUpdate("insert into transaction (" +
                "version, tx_hash, type, nonce, " +
                "\"from\", gas_price, amount, " +
                "payload, signature, \"to\") VALUES (?, ?,?,?,?,?,?,?,?,?) on conflict do nothing", args0);

        List<Object[]> args = new ArrayList<>();
        for (int i = 0; i < block.body.size(); i++) {
            Transaction tx = block.body.get(i);
            args.add(new Object[]{
                    block.getHash(), tx.getHash(), i
            });
        }

        // 写入 transaction_index 表（PLAN-013b 幂等：共享 PG 下 B 写 A 已落库块的索引
        // 会主键冲突——真机实证 duplicate key on transaction_index_pk）
        tmpl.batchUpdate("insert into transaction_index (block_hash, tx_hash, tx_index) values (?,?,?) "
                + "on conflict do nothing", args);
    }


    private boolean dbHasGenesis() {
        return tmpl.queryForObject("select count(*) from header where height = 0 limit 1", new Object[]{}, Integer.class) > 0;
    }


    public void writeGenesis(Block genesis) {
        // null pointer execption
        txTmpl.execute((TransactionStatus status) -> {
            writeHeader(genesis);
            writeBody(genesis);
            return null;
        });
    }

    public RDBMSBlockChainImpl() {

    }

    public boolean hasBlock(byte[] hash) {
        return tmpl.queryForObject("select count(*) from header where block_hash = ? limit 1", new Object[]{hash}, Integer.class) > 0;
    }

    @Autowired
    public RDBMSBlockChainImpl(
            JdbcTemplate tmpl,
            TransactionTemplate txTmpl,
            Block genesis,
            ApplicationContext ctx,
            @Value("${spring.datasource.username}") String databaseUserName,
            @Value("${clear-data}") boolean clearData,
            BasicDataSource basicDataSource
    ) throws Exception {
        this.tmpl = tmpl;
        this.txTmpl = txTmpl;
        this.genesis = genesis;

        if (clearData) {
            clearData();
        }

        createTableAndIndices(basicDataSource);
        //增加account vote字段
        if (databaseUserName != null && !databaseUserName.equals("")) {
            // === REQ-17 安全加固：SQL 注入修复 ===
            // 白名单校验：仅允许字母、数字、下划线（PostgreSQL 标识符安全字符集）
            // 双保险：白名单 + 严格格式校验，杜绝任意字符拼接导致 SQL 注入
            if (!databaseUserName.matches("^[a-zA-Z0-9_]+$")) {
                throw new IllegalArgumentException(
                    "Invalid database user name: must match ^[a-zA-Z0-9_]+$. Got: '"
                    + databaseUserName + "'");
            }
            String sql = "ALTER TABLE account OWNER TO " + databaseUserName;
            // 属主变更只在 PostgreSQL 上有意义：建表用户本来就是属主，这行是历史遗留的显式兜底。
            // 非 PostgreSQL（H2 等嵌入式库，用于本地/独立存储联调）不支持 OWNER TO 语法，
            // 这里降级为告警而不是让节点起不来（属主错误只影响跨用户授权，不影响本节点读写）。
            try {
                tmpl.execute(sql);//更换属主
            } catch (org.springframework.jdbc.BadSqlGrammarException e) {
                logger.warn("Skip '{}' (unsupported by this database): {}", sql, e.getMessage());
            }
        }

        tmpl.execute("ALTER TABLE account ADD COLUMN IF NOT EXISTS vote int8 not null DEFAULT 0");

        // 重构表
        // refactorTables();


        if (!dbHasGenesis()) {
            writeGenesis(genesis);
            return;
        }

        // 发现数据库的创世区块和配置文件的创世区块不一样
        Block dbGenesis = getCanonicalHeader(0);
        if (!Arrays.areEqual(dbGenesis.getHash(), genesis.getHash())) {
            throw new Exception("the genesis in db and genesis in config is not equal");
        }
    }

    @Override
    public Block currentHeader() {
        return getOne(tmpl.query("select * from header order by total_weight desc limit 1", new BlockMapper()));
    }

    @Override
    public Block currentBlock() {
        return getBlockFromHeader(currentHeader());
    }

    @Override
    public Block getHeader(byte[] hash) {
        return getOne(tmpl.query("select * from header where block_hash = ?", new Object[]{hash}, new BlockMapper()));
    }

    @Override
    public Block getBlock(byte[] hash) {
        return getBlockFromHeader(getHeader(hash));
    }

    @Override
    public List<Block> getHeaders(long startHeight, int headersCount) {
        return tmpl.query("select * from header where height >= ? and height <= ? order by height limit ?", new Object[]{startHeight, startHeight + headersCount - 1, headersCount}, new BlockMapper());
    }

    private List<Block> getHeaders(long startHeight, long stopHeight) {
        return tmpl.query("select * from header where height >= ? and height <= ? order by height", new Object[]{startHeight, stopHeight}, new BlockMapper());
    }

    @Override
    public List<Block> getBlocks(long startHeight, int headersCount) {
        return getBlocksFromHeaders(getHeaders(startHeight, headersCount));
    }

    @Override
    public List<Block> getBlocks(long startHeight, long stopHeight) {
        return getBlocksFromHeaders(tmpl.query("select * from header where height >= ? and height <= ? order by height", new Object[]{startHeight, stopHeight}, new BlockMapper()));
    }

    @Override
    public List<Block> getBlocks(long startHeight, long stopHeight, int sizeLimit) {
        return getBlocksFromHeaders(tmpl.query("select * from header where height >= ? and height <= ? order by height limit ?", new Object[]{startHeight, stopHeight, sizeLimit}, new BlockMapper()));
    }

    @Override
    public List<Block> getBlocks(long startHeight, long stopHeight, int sizeLimit, boolean clipInitial) {
        if (!clipInitial) {
            return getBlocks(startHeight, stopHeight, sizeLimit);
        }
        List<Block> blocks = getBlocksFromHeaders(tmpl.query("select * from header where height >= ? and height <= ? order by height desc limit ?", new Object[]{startHeight, stopHeight, sizeLimit}, new BlockMapper()));
        if (blocks.size() == 0) {
            return blocks;
        }
        Collections.reverse(blocks);
        return blocks;
    }

    @Override
    public Block getCanonicalHeader(long num) {
        return getOne(tmpl.query("select * from header where height = ? order by total_weight desc limit 1", new Object[]{num}, new BlockMapper()));
    }

    @Override
    public List<Block> getCanonicalHeaders(long start, int size) {
        return tmpl.query("select * from (select h.*, ROW_NUMBER() OVER (PARTITION BY h.height ORDER BY h.total_weight DESC) as _rn from header h where h.height < ? and h.height >= ?) t where t._rn = 1 order by t.height", new Object[]{start + size, start}, new BlockMapper());
    }

    @Override
    public Block getCanonicalBlock(long num) {
        return getBlockFromHeader(getCanonicalHeader(num));
    }

    @Override
    public Block getGenesis() {
        return genesis;
    }

    @Override
    public List<Block> getCanonicalBlocks(long start, int size) {
        List<Block> headers = getCanonicalHeaders(start, size);
        return getBlocksFromHeaders(headers);
    }

    @Override
    public boolean isCanonical(byte[] hash) {
        return tmpl.queryForObject("select is_canonical from header where block_hash = ?", new Object[]{hash}, Boolean.class);
    }

    @Override
    public synchronized boolean writeBlock(Block block) {
        Block parentHeader = getBlock(block.hashPrevBlock);

        if (parentHeader == null) {
            return false;
        }

        long ptw = parentHeader.totalWeight;
        block.totalWeight = block.weight + ptw;

        Boolean result = txTmpl.execute((TransactionStatus status) -> {
            try {
                writeHeader(block);
                writeBody(block);
            } catch (RuntimeException e) {
                logger.error("RDBMSBlockChainImpl: uncaught exception", e);
                status.setRollbackOnly();
                logger.error("RDBMSBlockChainImpl: uncaught exception", e);
                return false;
            }
            return true;
        });
        return Optional.ofNullable(result).orElse(false);
    }


    @Override
    public Block findAncestorHeader(byte[] blockHash, long ancestorHeight) {
        Block b = getAncestorHeaders(blockHash, ancestorHeight).get(0);
        if (Start.ENABLE_ASSERTION) {
            Assert.isTrue(b.nHeight == ancestorHeight, "wrong ancestor height");
        }
        return b;
    }

    @Override
    public Block findAncestorBlock(byte[] blockHash, long minimumAncestorHeight) {
        return getBlockFromHeader(findAncestorHeader(blockHash, minimumAncestorHeight));
    }

    @Override
    public List<Block> getAncestorHeaders(byte[] blockHash, long minimumAncestorHeight) {
        Block block = getHeader(blockHash);
        if (block == null) {
            return new ArrayList<>();
        }
        List<Block> blocks = new BlocksCache(getHeaders(minimumAncestorHeight, block.nHeight)).getAncestors(block);

        if (Start.ENABLE_ASSERTION) {
            Assert.isTrue(blocks.size() == block.nHeight - minimumAncestorHeight + 1, "ancestors height invalid");
            Assert.isTrue(blocks.get(0).nHeight == minimumAncestorHeight, "wrong ancestor height");
        }
        return blocks;
    }

    @Override
    public List<Block> getAncestorBlocks(byte[] blockHash, long minimumAncestorHeight) {
        List<Block> headers = getAncestorHeaders(blockHash, minimumAncestorHeight);
        return getBlocksFromHeaders(headers);
    }

    @Override
    public long getCurrentTotalWeight() {
        return tmpl.queryForObject("select max(total_weight) from header", null, Long.class);
    }

    @Override
    public boolean hasTransaction(byte[] txHash) {
        return tmpl.queryForObject("select count(*) from transaction as tx " +
                "where tx.tx_hash = ? limit 1", new Object[]{txHash}, Integer.class) > 0;
    }

    @Override
    public Transaction getTransaction(byte[] txHash) {
        return getOne(tmpl.query(
                "select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                        "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.tx_hash = ?", new Object[]{txHash}, new TransactionMapper()));
    }

    @Override
    public Transaction getTransactionOnChain(byte[] blockHash, byte[] txHash) {
        Ancestor start = readAncestor(blockHash);
        if (start == null) {
            throw new IllegalStateException("transaction lookup requires a known block");
        }
        List<Transaction> candidates = findTransactionCandidates(txHash);
        if (candidates.size() > MAX_LOOKUP_CANDIDATES) {
            return scanTransactionOnChain(blockHash, txHash);
        }
        return firstCandidateOnAncestorChain(start, candidates);
    }

    private Transaction scanTransactionOnChain(byte[] blockHash, byte[] txHash) {
        Ancestor current = readAncestor(blockHash);
        while (current != null) {
            Transaction transaction = getOne(tmpl.query(
                    "select tx.*, ti.block_hash as block_hash, ? as height "
                            + "from transaction as tx inner join transaction_index as ti "
                            + "on tx.tx_hash = ti.tx_hash where ti.block_hash = ? and tx.tx_hash = ?",
                    new Object[]{current.height(), current.blockHash(), txHash}, new TransactionMapper()));
            if (transaction != null) {
                return transaction;
            }
            if (current.height() == 0) {
                return null;
            }
            Ancestor parent = readAncestor(current.parentHash());
            if (parent == null) {
                throw new IllegalStateException("exact-fork lookup ancestor is missing");
            }
            if (parent.height() >= current.height()) {
                throw new IllegalStateException("ancestor height is not strictly decreasing");
            }
            current = parent;
        }
        return null;
    }

    private List<Transaction> findTransactionCandidates(byte[] txHash) {
        return tmpl.query(
                "select tx.*, ti.block_hash as block_hash, h.height as height "
                        + "from transaction as tx inner join transaction_index as ti "
                        + "on ti.tx_hash = tx.tx_hash inner join header as h "
                        + "on ti.block_hash = h.block_hash where tx.tx_hash = ? "
                        + "order by h.height desc, ti.tx_index desc limit ?",
                new Object[]{txHash, MAX_LOOKUP_CANDIDATES + 1}, new TransactionMapper());
    }

    public Transaction getTransactionByTo(byte[] publicKeyHash) {
        return getOne(tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.to = ? limit 1", new Object[]{publicKeyHash}, new TransactionMapper()));
    }

    @Override
    public Block getLastConfirmedBlock() {
        try {
            Long height = tmpl.queryForObject("select max(height) from header", Long.class);
            if (height == null) {
                return null;
            }
            return getCanonicalBlock(height);
        } catch (RuntimeException e) {
            return genesis;
        }
    }

    @Async
    public void writeBlocksAsync(List<Block> blocks) {
        for (Block b : blocks) {
            writeBlock(b);
        }
    }

    public boolean hasPayload(int type, byte[] payload) {
        return tmpl.queryForObject("select count(*) from transaction as tx where tx.type = ? and tx.payload = ?  limit 1", new Object[]{type, payload}, Integer.class) > 0;
    }

    // 删除孤块


    @Override
    public Transaction getLatestStableCoinTransaction(
            byte[] blockHash, byte[] publicKey, byte[] positionKey) {
        Ancestor start = readAncestor(blockHash);
        if (start == null) {
            throw new IllegalStateException("stablecoin tip lookup requires a known block");
        }
        List<Transaction> candidates = findStableCoinCandidates(publicKey, positionKey);
        if (candidates.size() > MAX_LOOKUP_CANDIDATES) {
            return scanLatestStableCoinTransaction(blockHash, publicKey, positionKey);
        }
        return firstCandidateOnAncestorChain(start, candidates);
    }

    private Transaction scanLatestStableCoinTransaction(
            byte[] blockHash, byte[] publicKey, byte[] positionKey) {
        Ancestor current = readAncestor(blockHash);
        while (current != null) {
            Transaction transaction = getOne(tmpl.query(
                    "select tx.*, ti.block_hash as block_hash, ? as height "
                            + "from transaction as tx inner join transaction_index as ti "
                            + "on tx.tx_hash = ti.tx_hash where ti.block_hash = ? "
                            + "and tx.\"from\" = ? and tx.\"to\" = ? and tx.type in (?, ?) "
                            + "order by ti.tx_index desc limit 1",
                    new Object[]{current.height(), current.blockHash(), publicKey, positionKey,
                            Transaction.Type.MINT_STABLECOIN.ordinal(),
                            Transaction.Type.REDEEM_STABLECOIN.ordinal()}, new TransactionMapper()));
            if (transaction != null) {
                return transaction;
            }
            if (current.height() == 0) {
                return null;
            }
            Ancestor parent = readAncestor(current.parentHash());
            if (parent == null) {
                throw new IllegalStateException("exact-fork lookup ancestor is missing");
            }
            if (parent.height() >= current.height()) {
                throw new IllegalStateException("ancestor height is not strictly decreasing");
            }
            current = parent;
        }
        return null;
    }

    private List<Transaction> findStableCoinCandidates(byte[] publicKey, byte[] positionKey) {
        return tmpl.query(
                "select tx.*, ti.block_hash as block_hash, h.height as height "
                        + "from transaction as tx inner join transaction_index as ti "
                        + "on ti.tx_hash = tx.tx_hash inner join header as h "
                        + "on ti.block_hash = h.block_hash "
                        + "where tx.\"from\" = ? and tx.\"to\" = ? and tx.type in (?, ?) "
                        + "order by h.height desc, ti.tx_index desc limit ?",
                new Object[]{publicKey, positionKey,
                        Transaction.Type.MINT_STABLECOIN.ordinal(),
                        Transaction.Type.REDEEM_STABLECOIN.ordinal(),
                        MAX_LOOKUP_CANDIDATES + 1}, new TransactionMapper());
    }

    private Ancestor readAncestor(byte[] blockHash) {
        if (blockHash == null) {
            return null;
        }
        String key = Hex.encodeHexString(blockHash);
        Ancestor cached = ancestorCache.get(key);
        if (cached != null) {
            return cached;
        }
        Ancestor ancestor = getOne(tmpl.query("select block_hash, hash_prev_block, height from header "
                        + "where block_hash = ?", new Object[]{blockHash},
                (rs, rowNum) -> new Ancestor(rs.getBytes("block_hash"),
                        rs.getBytes("hash_prev_block"), rs.getLong("height"))));
        if (ancestor != null) {
            ancestorCache.put(key, ancestor);
        }
        return ancestor;
    }

    @Override
    public Transaction getLatestChannelTransaction(byte[] blockHash, byte[] channelKey) {
        Ancestor start = readAncestor(blockHash);
        if (start == null) {
            throw new IllegalStateException("channel tip lookup requires a known block");
        }
        List<Transaction> candidates = findChannelCandidates(channelKey);
        if (candidates.size() > MAX_LOOKUP_CANDIDATES) {
            return scanLatestChannelTransaction(blockHash, channelKey);
        }
        return firstCandidateOnAncestorChain(start, candidates);
    }

    private Transaction scanLatestChannelTransaction(byte[] blockHash, byte[] channelKey) {
        Ancestor current = readAncestor(blockHash);
        if (current == null) {
            throw new IllegalStateException("channel tip lookup requires a known block");
        }
        while (current != null) {
            Transaction transaction = getOne(tmpl.query(
                    "select tx.*, ti.block_hash as block_hash, ? as height "
                            + "from transaction as tx inner join transaction_index as ti "
                            + "on tx.tx_hash = ti.tx_hash where ti.block_hash = ? "
                            + "and tx.\"to\" = ? and tx.type in (?, ?) "
                            + "order by ti.tx_index desc limit 1",
                    new Object[]{current.height(), current.blockHash(), channelKey,
                            Transaction.Type.CHANNEL_UPDATE.ordinal(),
                            Transaction.Type.CHANNEL_CLOSE.ordinal()}, new TransactionMapper()));
            if (transaction != null) {
                return transaction;
            }
            if (current.height() == 0) {
                return null;
            }
            Ancestor parent = readAncestor(current.parentHash());
            if (parent == null) {
                throw new IllegalStateException("channel tip lookup ancestor is missing");
            }
            if (parent.height() >= current.height()) {
                throw new IllegalStateException("ancestor height is not strictly decreasing");
            }
            current = parent;
        }
        return null;
    }

    private List<Transaction> findChannelCandidates(byte[] channelKey) {
        return tmpl.query(
                "select tx.*, ti.block_hash as block_hash, h.height as height "
                        + "from transaction as tx inner join transaction_index as ti "
                        + "on ti.tx_hash = tx.tx_hash inner join header as h "
                        + "on ti.block_hash = h.block_hash where tx.\"to\" = ? "
                        + "and tx.type in (?, ?) "
                        + "order by h.height desc, ti.tx_index desc limit ?",
                new Object[]{channelKey,
                        Transaction.Type.CHANNEL_UPDATE.ordinal(),
                        Transaction.Type.CHANNEL_CLOSE.ordinal(),
                        MAX_LOOKUP_CANDIDATES + 1}, new TransactionMapper());
    }

    /**
     * Walk the exact ancestor chain once, advancing a height-descending candidate
     * cursor in lockstep. Cost O(ancestor steps + candidates) instead of
     * O(candidates × ancestor steps). Candidates on sibling forks never match.
     */
    private Transaction firstCandidateOnAncestorChain(
            Ancestor start, List<Transaction> candidates) {
        int index = 0;
        Ancestor cursor = start;
        while (cursor != null) {
            while (index < candidates.size() && candidates.get(index).height > cursor.height()) {
                index++;
            }
            while (index < candidates.size() && candidates.get(index).height == cursor.height()) {
                Transaction candidate = candidates.get(index++);
                if (Arrays.areEqual(candidate.blockHash, cursor.blockHash())) {
                    return candidate;
                }
            }
            if (index >= candidates.size()) {
                // No lower-height candidate remains: nothing can match below this point.
                return null;
            }
            if (cursor.height() == 0) {
                return null;
            }
            Ancestor parent = readAncestor(cursor.parentHash());
            if (parent == null) {
                throw new IllegalStateException("exact-fork lookup ancestor is missing");
            }
            if (parent.height() >= cursor.height()) {
                throw new IllegalStateException("ancestor height is not strictly decreasing");
            }
            cursor = parent;
        }
        return null;
    }

    private record Ancestor(byte[] blockHash, byte[] parentHash, long height) {
    }

    @Override
    public List<Transaction> getTransactionsByFrom(byte[] publicKey, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                    "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.from = ? order by height, ti.tx_index offset ? limit ?", new Object[]{publicKey, offset, limit}, new TransactionMapper());
    }

    @Override
    public List<Transaction> getTransactionsByFromAndType(int type, byte[] publicKey, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                    "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.type = ? and  tx.from = ?  order by height, ti.tx_index offset ? limit ?", new Object[]{type, publicKey, offset, limit}, new TransactionMapper());
    }

    @Override
    public List<Transaction> getTransactionsByTo(byte[] publicKeyHash, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.to = ? order by height, ti.tx_index offset ? limit ?", new Object[]{publicKeyHash, offset, limit}, new TransactionMapper());
    }

    @Override
    public List<Transaction> getTransactionsByToAndType(int type, byte[] publicKeyHash, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.type = ? and tx.to = ? order by height, ti.tx_index offset ? limit ?", new Object[]{type, publicKeyHash, offset, limit}, new TransactionMapper());
    }

    @Override
    public List<Transaction> getTransactionsByFromAndTo(byte[] from, byte[] to, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.from = ? and tx.to =? order by height, ti.tx_index offset ? limit ?", new Object[]{from, to, offset, limit}, new TransactionMapper());
    }

    @Override
    public List<Transaction> getTransactionsByFromToAndType(int type, byte[] from, byte[] to, int offset, int limit) {
        return tmpl.query("select tx.*, ti.block_hash as block_hash, h.height as height from transaction as tx inner join transaction_index as ti " +
                "on tx.tx_hash = ti.tx_hash inner join header as h on ti.block_hash = h.block_hash where tx.type =? and tx.from = ? and tx.to =? order by height, ti.tx_index offset ? limit ?", new Object[]{type, from, to, offset, limit}, new TransactionMapper());
    }

    @Override
    public long countBlocksAfter(long timestamp) {
        return tmpl.queryForObject("select count(*) from header where created_at > ?", new Object[]{timestamp}, Long.class);
    }

    // 重构关系表，删除孤快，冗余 transaction_index 中字段到 transaction 表
    private void refactorTables() {
        // 判断是否已经重构过了
        if (tmpl.queryForObject("SELECT count(*) " +
                "FROM information_schema.columns " +
                "WHERE table_name = 'transaction' and column_name = 'block_hash'", Integer.class) > 0) {
            return;
        }


        // 增加列
        tmpl.update("ALTER TABLE \"transaction\" ADD COLUMN IF NOT EXISTS block_hash bytea DEFAULT null");
        tmpl.update("ALTER TABLE \"transaction\" ADD COLUMN IF NOT EXISTS height bigint NOT NULL DEFAULT 0");
        tmpl.update("ALTER TABLE \"transaction\" ADD COLUMN IF NOT EXISTS tx_index bigint NOT NULL DEFAULT 0");

        // 增加索引
        tmpl.batchUpdate(
                "create index if not exists transaction_height_index on \"transaction\" (height desc)",
                "create index if not exists transaction_block_hash_index on \"transaction\" (block_hash)",
                "create index if not exists transaction_tx_index_index on \"transaction\" (tx_index)"
        );

        // 对字段进行冗余
        tmpl.update("update \"transaction\" as t set block_hash = (select ti.block_hash from transaction_index as ti where ti.tx_hash = t.tx_hash limit 1)");
        tmpl.update("update \"transaction\" as t set tx_index = (select ti.tx_index from transaction_index as ti where ti.tx_hash = t.tx_hash limit 1)");
        tmpl.update("update \"transaction\" as t set height = (select h.height from header as h where h.block_hash = t.block_hash limit 1)");
    }

}
