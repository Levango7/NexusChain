package org.nexus.db;

import org.junit.jupiter.api.Test;
import org.nexus.core.Block;
import org.nexus.core.BlocksCache;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.account.Transaction;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StateDBStableCoinTipTest {

    private final byte[] owner = new byte[32];
    private final byte[] otherOwner = new byte[32];
    private final byte[] positionKey = new byte[20];
    private final byte[] otherPosition = new byte[20];

    StateDBStableCoinTipTest() {
        owner[0] = 1;
        otherOwner[0] = 2;
        positionKey[0] = 3;
        otherPosition[0] = 4;
    }

    @Test
    void exactForkReturnsLatestMatchingTransactionAndSkipsOtherKeys() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction first = stableTx(Transaction.Type.MINT_STABLECOIN, owner, positionKey);
        Transaction other = stableTx(Transaction.Type.REDEEM_STABLECOIN, otherOwner, otherPosition);
        Block parent = block(100, confirmed.getHash(), List.of(first, other));
        Transaction second = stableTx(Transaction.Type.REDEEM_STABLECOIN, owner, positionKey);
        Block child = block(101, parent.getHash(), List.of(second));
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        StateDB stateDB = stateDB(confirmed, chain, parent, child);

        Transaction latest = stateDB.getLatestStableCoinTransaction(child.getHash(), owner, positionKey);
        assertSame(second, latest);
        assertEquals(101, latest.height);
        Transaction parentTip = stateDB.getLatestStableCoinTransaction(parent.getHash(), owner, positionKey);
        assertSame(first, parentTip);
        assertEquals(100, parentTip.height);
        assertSame(first, stateDB.getTransaction(parent.getHash(), first.getHash()));
        assertNull(stateDB.getTransaction(parent.getHash(), second.getHash()),
                "a child transaction is not an ancestor of its parent");
        assertNull(stateDB.getLatestStableCoinTransaction(child.getHash(), owner, otherPosition));
        assertNull(stateDB.getLatestStableCoinTransaction(child.getHash(), otherOwner, positionKey));
    }

    @Test
    void siblingCacheForksKeepIdenticalOwnerAndPositionTipsSeparate() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction tipA = stableTx(Transaction.Type.REDEEM_STABLECOIN, owner, positionKey);
        tipA.nonce = 1;
        Transaction tipB = stableTx(Transaction.Type.REDEEM_STABLECOIN, owner, positionKey);
        tipB.nonce = 2;
        Block forkA = block(100, confirmed.getHash(), List.of(tipA));
        Block forkB = block(100, confirmed.getHash(), List.of(tipB));
        forkA.hashMerkleRoot = Block.calculateMerkleRoot(forkA.body);
        forkB.hashMerkleRoot = Block.calculateMerkleRoot(forkB.body);
        StateDB stateDB = stateDB(confirmed, mock(NexusChainBlockChain.class), forkA, forkB);

        assertSame(tipA, stateDB.getLatestStableCoinTransaction(forkA.getHash(), owner, positionKey));
        assertSame(tipB, stateDB.getLatestStableCoinTransaction(forkB.getHash(), owner, positionKey));
        assertSame(tipA, stateDB.getTransaction(forkA.getHash(), tipA.getHash()));
        assertNull(stateDB.getTransaction(forkA.getHash(), tipB.getHash()));
    }

    @Test
    void confirmedBoundaryDelegatesToIndexedChainAndUnknownBlockFailsClosed() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction indexed = stableTx(Transaction.Type.REDEEM_STABLECOIN, owner, positionKey);
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getLatestStableCoinTransaction(any(), any(), any())).thenAnswer(invocation ->
                Arrays.equals(confirmed.getHash(), invocation.getArgument(0)) ? indexed : null);
        when(chain.getTransactionOnChain(any(), any())).thenAnswer(invocation ->
                Arrays.equals(confirmed.getHash(), invocation.getArgument(0)) ? indexed : null);
        StateDB stateDB = stateDB(confirmed, chain);

        assertSame(indexed, stateDB.getLatestStableCoinTransaction(
                confirmed.getHash(), owner, positionKey));
        assertSame(indexed, stateDB.getTransaction(confirmed.getHash(), indexed.getHash()));
        assertNull(stateDB.getLatestStableCoinTransaction(new byte[32], owner, positionKey));
    }

    private static StateDB stateDB(Block confirmed, NexusChainBlockChain chain, Block... cached) {
        StateDB stateDB = new StateDB(1, 1, 1, 1, 1);
        BlocksCache blocksCache = new BlocksCache();
        for (Block block : cached) {
            blocksCache.addBlock(block);
        }
        ReflectionTestUtils.setField(stateDB, "latestConfirmed", confirmed);
        ReflectionTestUtils.setField(stateDB, "blocksCache", blocksCache);
        ReflectionTestUtils.setField(stateDB, "bc", chain);
        return stateDB;
    }

    private static Transaction stableTx(Transaction.Type type, byte[] from, byte[] to) {
        Transaction transaction = Transaction.createEmpty();
        transaction.type = type.ordinal();
        transaction.from = from;
        transaction.to = to;
        return transaction;
    }

    private static Block block(long height, byte[] parentHash, List<Transaction> body) {
        Block block = new Block();
        block.nHeight = height;
        block.hashPrevBlock = parentHash;
        block.body = new ArrayList<>(body);
        return block;
    }
}
