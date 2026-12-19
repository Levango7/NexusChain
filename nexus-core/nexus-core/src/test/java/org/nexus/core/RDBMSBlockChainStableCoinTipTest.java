package org.nexus.core;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nexus.core.account.Transaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Real H2 rows: recursive queries must never cross sibling forks. */
class RDBMSBlockChainStableCoinTipTest {

    private final byte[] owner = bytes(32, 1);
    private final byte[] positionKey = bytes(20, 2);
    private JdbcTemplate jdbc;
    private RDBMSBlockChainImpl chain;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:stablecoin_tip_" + UUID.randomUUID().toString().replace("-", "")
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
    void siblingForksCannotProvidePreviousTransactionsOrPositionTips() {
        byte[] genesis = bytes(32, 10);
        byte[] forkA = bytes(32, 11);
        byte[] forkB = bytes(32, 12);
        byte[] childA = bytes(32, 13);
        insertHeader(genesis, new byte[32], 99, true);
        insertHeader(forkA, genesis, 100, true);
        insertHeader(forkB, genesis, 100, false);
        insertHeader(childA, forkA, 101, true);

        Transaction initial = stableTx(20, Transaction.Type.MINT_STABLECOIN);
        Transaction redeemA = stableTx(21, Transaction.Type.REDEEM_STABLECOIN);
        Transaction redeemB = stableTx(22, Transaction.Type.REDEEM_STABLECOIN);
        Transaction childRedeemA = stableTx(23, Transaction.Type.REDEEM_STABLECOIN);
        Transaction latestInB = stableTx(24, Transaction.Type.MINT_STABLECOIN);
        insertTransaction(initial, genesis, 0);
        insertTransaction(redeemA, forkA, 0);
        insertTransaction(redeemB, forkB, 0);
        insertTransaction(latestInB, forkB, 1);
        insertTransaction(childRedeemA, childA, 0);

        assertTx(redeemA, chain.getLatestStableCoinTransaction(forkA, owner, positionKey));
        assertTx(latestInB, chain.getLatestStableCoinTransaction(forkB, owner, positionKey));
        assertTx(childRedeemA, chain.getLatestStableCoinTransaction(childA, owner, positionKey));
        assertTx(redeemA, chain.getLatestStableCoinTransaction(forkA, owner, positionKey));

        assertTx(initial, chain.getTransactionOnChain(forkA, initial.getHash()));
        assertTx(redeemB, chain.getTransactionOnChain(forkB, redeemB.getHash()));
        assertNull(chain.getTransactionOnChain(forkA, redeemB.getHash()));
        assertNull(chain.getTransactionOnChain(forkB, redeemA.getHash()));
        assertNull(chain.getLatestStableCoinTransaction(forkA, bytes(32, 9), positionKey));
    }

    @Test
    void duplicateTransactionHashUsesNearestAncestorHeight() {
        byte[] genesis = bytes(32, 30);
        byte[] child = bytes(32, 31);
        insertHeader(genesis, new byte[32], 90, true);
        insertHeader(child, genesis, 91, true);
        Transaction initial = stableTx(32, Transaction.Type.MINT_STABLECOIN);
        insertTransaction(initial, genesis, 0);
        jdbc.update("insert into transaction_index(block_hash, tx_hash, tx_index) values(?,?,?)",
                child, initial.getHash(), 0);

        Transaction resolved = chain.getTransactionOnChain(child, initial.getHash());
        assertTx(initial, resolved);
        assertEquals(91, resolved.height);
        Transaction parent = chain.getTransactionOnChain(genesis, initial.getHash());
        assertEquals(90, parent.height);
    }

    private Transaction stableTx(int seed, Transaction.Type type) {
        Transaction transaction = Transaction.createEmpty();
        transaction.type = type.ordinal();
        transaction.nonce = seed;
        transaction.from = owner;
        transaction.to = positionKey;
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

    private static byte[] bytes(int length, int seed) {
        byte[] bytes = new byte[length];
        bytes[0] = (byte) seed;
        return bytes;
    }
}
