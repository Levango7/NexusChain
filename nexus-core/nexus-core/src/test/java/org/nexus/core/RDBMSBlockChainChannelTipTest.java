package org.nexus.core;

import org.h2.jdbcx.JdbcDataSource;
import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nexus.core.account.Transaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real H2 rows: channel tips never cross sibling forks or include OPEN. */
class RDBMSBlockChainChannelTipTest {

    private final byte[] channelKey = bytes(20, 3);
    private JdbcTemplate jdbc;
    private RDBMSBlockChainImpl chain;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:channel_tip_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        dataSource.setUser("sa");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table header ("
                + "block_hash bytea primary key, hash_prev_block bytea not null, "
                + "height bigint not null, is_canonical boolean not null)");
        jdbc.execute("create table transaction ("
                + "version smallint, tx_hash bytea primary key, type smallint, nonce bigint, "
                + "\"from\" bytea, gas_price bigint, amount bigint, payload bytea, "
                + "signature bytea, \"to\" bytea)");
        jdbc.execute("create table transaction_index ("
                + "block_hash bytea not null, tx_hash bytea not null, tx_index integer, "
                + "primary key(block_hash, tx_hash))");
        chain = new RDBMSBlockChainImpl();
        ReflectionTestUtils.setField(chain, "tmpl", jdbc);
    }

    @Test
    void siblingForksAndOpenTransactionsCannotProvideChannelTips() {
        byte[] genesis = bytes(32, 10);
        byte[] forkA = bytes(32, 11);
        byte[] forkB = bytes(32, 12);
        byte[] childA = bytes(32, 13);
        byte[] root = bytes(32, 9);
        insertHeader(root, new byte[32], 0, true);
        insertHeader(genesis, root, 99, true);
        insertHeader(forkA, genesis, 100, true);
        insertHeader(forkB, genesis, 100, false);
        insertHeader(childA, forkA, 101, true);

        Transaction open = channelTx(20, Transaction.Type.CHANNEL_OPEN);
        Transaction updateA = channelTx(21, Transaction.Type.CHANNEL_UPDATE);
        Transaction updateB = channelTx(22, Transaction.Type.CHANNEL_UPDATE);
        Transaction latestB = channelTx(23, Transaction.Type.CHANNEL_CLOSE);
        Transaction childUpdateA = channelTx(24, Transaction.Type.CHANNEL_UPDATE);
        insertTransaction(open, genesis, 0);
        insertTransaction(updateA, forkA, 0);
        insertTransaction(updateB, forkB, 0);
        insertTransaction(latestB, forkB, 1);
        insertTransaction(childUpdateA, childA, 0);

        assertTx(updateA, chain.getLatestChannelTransaction(forkA, channelKey));
        assertTx(latestB, chain.getLatestChannelTransaction(forkB, channelKey));
        assertTx(childUpdateA, chain.getLatestChannelTransaction(childA, channelKey));
        assertTx(updateA, chain.getTransactionOnChain(forkA, updateA.getHash()));
        assertNull(chain.getTransactionOnChain(forkA, updateB.getHash()));
        assertNull(chain.getTransactionOnChain(forkA, bytes(32, 77)),
                "a hash absent from every fork returns null without scanning");
        assertNull(chain.getLatestChannelTransaction(genesis, channelKey),
                "CHANNEL_OPEN must never be returned as a linked channel tip");
        assertNull(chain.getLatestChannelTransaction(forkA, bytes(20, 9)));
    }

    @Test
    void duplicateTransactionHashUsesNearestAncestorHeight() {
        byte[] genesis = bytes(32, 30);
        byte[] child = bytes(32, 31);
        insertHeader(genesis, new byte[32], 90, true);
        insertHeader(child, genesis, 91, true);
        Transaction update = channelTx(32, Transaction.Type.CHANNEL_UPDATE);
        insertTransaction(update, genesis, 0);
        jdbc.update("insert into transaction_index(block_hash, tx_hash, tx_index) values(?,?,?)",
                child, update.getHash(), 0);

        Transaction resolved = chain.getTransactionOnChain(child, update.getHash());
        assertTx(update, resolved);
        assertEquals(91, resolved.height);
        assertEquals(90, chain.getTransactionOnChain(genesis, update.getHash()).height);
    }

    @Test
    void sameBlockTipUsesHighestTransactionIndex() {
        byte[] root = bytes(32, 50);
        byte[] fork = bytes(32, 51);
        insertHeader(root, new byte[32], 0, true);
        insertHeader(fork, root, 10, true);
        Transaction first = channelTx(52, Transaction.Type.CHANNEL_UPDATE);
        Transaction second = channelTx(53, Transaction.Type.CHANNEL_CLOSE);
        insertTransaction(first, fork, 0);
        insertTransaction(second, fork, 1);

        assertTx(second, chain.getLatestChannelTransaction(fork, channelKey));
    }

    @Test
    void sameHeightSiblingTipIsNotReturnedForEmptyFork() {
        byte[] root = bytes(32, 60);
        byte[] forkA = bytes(32, 61);
        byte[] forkB = bytes(32, 62);
        insertHeader(root, new byte[32], 0, true);
        insertHeader(forkA, root, 100, true);
        insertHeader(forkB, root, 100, false);
        insertTransaction(channelTx(63, Transaction.Type.CHANNEL_UPDATE), forkA, 0);

        assertNull(chain.getLatestChannelTransaction(forkB, channelKey));
    }

    private static final int MAX_CANDIDATES = 256;

    @Test
    void moreThanCandidateCapFallsBackToAncestorScan() {
        byte[] root = h32(1);
        insertHeader(root, new byte[32], 0, true);
        byte[] targetBlock = h32(2);
        insertHeader(targetBlock, root, 1, true);
        Transaction target = channelTx(100, Transaction.Type.CHANNEL_UPDATE);
        insertTransaction(target, targetBlock, 0);

        byte[] prev = targetBlock;
        for (int height = 2; height <= 300; height++) {
            byte[] block = h32(1000 + height);
            insertHeader(block, prev, height, true);
            prev = block;
        }
        // 257 higher-height candidates on a sibling fork force the >cap fallback.
        for (int i = 0; i < MAX_CANDIDATES + 1; i++) {
            byte[] sibling = h32(5000 + i);
            insertHeader(sibling, root, 10 + i, false);
            insertTransaction(channelTx(2000 + i, Transaction.Type.CHANNEL_UPDATE), sibling, 0);
        }

        assertTx(target, chain.getLatestChannelTransaction(prev, channelKey));
    }

    @Test
    void ancestorCacheIsBoundedAndClearedWithData() {
        byte[] root = h32(1);
        insertHeader(root, new byte[32], 0, true);
        byte[] targetBlock = h32(2);
        insertHeader(targetBlock, root, 1, true);
        Transaction target = channelTx(100, Transaction.Type.CHANNEL_UPDATE);
        insertTransaction(target, targetBlock, 0);

        byte[] prev = targetBlock;
        for (int height = 2; height <= 12; height++) {
            byte[] block = h32(1000 + height);
            insertHeader(block, prev, height, true);
            prev = block;
        }

        assertTx(target, chain.getLatestChannelTransaction(prev, channelKey));
        Map<?, ?> populated = (Map<?, ?>) ReflectionTestUtils.getField(chain, "ancestorCache");
        assertFalse(populated.isEmpty());

        Map<String, Object> tiny = new ConcurrentLinkedHashMap.Builder<String, Object>()
                .maximumWeightedCapacity(2).build();
        ReflectionTestUtils.setField(chain, "ancestorCache", tiny);
        assertTx(target, chain.getLatestChannelTransaction(prev, channelKey));
        assertTrue(tiny.size() <= 2, "ancestor cache must stay bounded");

        chain.clearData();
        assertTrue(tiny.isEmpty(), "clearData must drop cached ancestor rows");
    }

    @Test
    void transactionAndStableCoinLookupsFailClosedOnUnknownBlock() {
        assertThrows(IllegalStateException.class,
                () -> chain.getTransactionOnChain(bytes(32, 99), bytes(32, 98)));
        assertThrows(IllegalStateException.class,
                () -> chain.getLatestStableCoinTransaction(bytes(32, 99), bytes(32, 97), bytes(20, 96)));
    }

    @Test
    void unknownBlockOrMissingAncestorFailsClosed() {
        assertThrows(IllegalStateException.class,
                () -> chain.getLatestChannelTransaction(bytes(32, 99), channelKey));

        byte[] candidateBlock = bytes(32, 39);
        byte[] orphan = bytes(32, 40);
        byte[] child = bytes(32, 41);
        insertHeader(candidateBlock, bytes(32, 97), 90, false);
        insertHeader(orphan, bytes(32, 98), 100, false);
        insertHeader(child, orphan, 101, true);
        insertTransaction(channelTx(42, Transaction.Type.CHANNEL_UPDATE), candidateBlock, 0);
        assertThrows(IllegalStateException.class,
                () -> chain.getLatestChannelTransaction(child, channelKey));
    }

    private Transaction channelTx(int seed, Transaction.Type type) {
        Transaction transaction = Transaction.createEmpty();
        transaction.type = type.ordinal();
        transaction.nonce = seed;
        transaction.from = bytes(32, seed);
        transaction.to = channelKey;
        transaction.gasPrice = 1;
        transaction.amount = 100;
        transaction.signature = new byte[64];
        return transaction;
    }

    private void insertHeader(byte[] hash, byte[] parent, long height, boolean canonical) {
        jdbc.update("insert into header(block_hash, hash_prev_block, height, is_canonical) values(?,?,?,?)",
                hash, parent, height, canonical);
    }

    private void insertTransaction(Transaction transaction, byte[] blockHash, int index) {
        jdbc.update("insert into transaction(version, tx_hash, type, nonce, \"from\", gas_price, "
                        + "amount, payload, signature, \"to\") values(?,?,?,?,?,?,?,?,?,?)",
                transaction.version, transaction.getHash(), transaction.type, transaction.nonce,
                transaction.from, transaction.gasPrice, transaction.amount, transaction.payload,
                transaction.signature, transaction.to);
        jdbc.update("insert into transaction_index(block_hash, tx_hash, tx_index) values(?,?,?)",
                blockHash, transaction.getHash(), index);
    }

    private static void assertTx(Transaction expected, Transaction actual) {
        assertArrayEquals(expected.getHash(), actual.getHash());
        assertArrayEquals(expected.from, actual.from);
        assertArrayEquals(expected.to, actual.to);
    }

    private static byte[] h32(int seed) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) seed;
        bytes[1] = (byte) (seed >>> 8);
        return bytes;
    }

    private static byte[] bytes(int length, int seed) {
        byte[] bytes = new byte[length];
        bytes[0] = (byte) seed;
        return bytes;
    }
}
