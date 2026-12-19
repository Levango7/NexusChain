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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StateDBChannelTipTest {

    private final byte[] channelKey = new byte[20];
    private final byte[] otherChannel = new byte[20];

    StateDBChannelTipTest() {
        channelKey[0] = 3;
        otherChannel[0] = 4;
    }

    @Test
    void exactForkReturnsLatestLinkedTransitionAndIgnoresOpen() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction open = channelTx(Transaction.Type.CHANNEL_OPEN, channelKey);
        Transaction first = channelTx(Transaction.Type.CHANNEL_UPDATE, channelKey);
        Transaction other = channelTx(Transaction.Type.CHANNEL_UPDATE, otherChannel);
        Block parent = block(100, confirmed.getHash(), List.of(open, first, other));
        Transaction second = channelTx(Transaction.Type.CHANNEL_CLOSE, channelKey);
        Block child = block(101, parent.getHash(), List.of(second));
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        StateDB stateDB = stateDB(confirmed, chain, parent, child);

        Transaction latest = stateDB.getLatestChannelTransaction(child.getHash(), channelKey);
        assertSame(second, latest);
        assertEquals(101, latest.height);
        Transaction parentTip = stateDB.getLatestChannelTransaction(parent.getHash(), channelKey);
        assertSame(first, parentTip);
        assertEquals(100, parentTip.height);
        assertSame(first, stateDB.getTransaction(parent.getHash(), first.getHash()));
        assertNull(stateDB.getTransaction(parent.getHash(), second.getHash()));
        assertSame(other, stateDB.getLatestChannelTransaction(child.getHash(), otherChannel));
        assertNull(stateDB.getLatestChannelTransaction(confirmed.getHash(), channelKey),
                "CHANNEL_OPEN is not a linked channel tip");
    }

    @Test
    void cachedOpenOnlyBlockIsNotATip() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction openOnly = channelTx(Transaction.Type.CHANNEL_OPEN, otherChannel);
        Block fork = block(100, confirmed.getHash(), List.of(openOnly));
        StateDB stateDB = stateDB(confirmed, mock(NexusChainBlockChain.class), fork);

        assertNull(stateDB.getLatestChannelTransaction(fork.getHash(), otherChannel));
    }

    @Test
    void siblingCacheForksKeepSameChannelTipsSeparate() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction tipA = channelTx(Transaction.Type.CHANNEL_UPDATE, channelKey);
        tipA.nonce = 1;
        Transaction tipB = channelTx(Transaction.Type.CHANNEL_CLOSE, channelKey);
        tipB.nonce = 2;
        Block forkA = block(100, confirmed.getHash(), List.of(tipA));
        Block forkB = block(100, confirmed.getHash(), List.of(tipB));
        forkA.hashMerkleRoot = Block.calculateMerkleRoot(forkA.body);
        forkB.hashMerkleRoot = Block.calculateMerkleRoot(forkB.body);
        StateDB stateDB = stateDB(confirmed, mock(NexusChainBlockChain.class), forkA, forkB);

        assertSame(tipA, stateDB.getLatestChannelTransaction(forkA.getHash(), channelKey));
        assertSame(tipB, stateDB.getLatestChannelTransaction(forkB.getHash(), channelKey));
        assertSame(tipA, stateDB.getTransaction(forkA.getHash(), tipA.getHash()));
        assertNull(stateDB.getTransaction(forkA.getHash(), tipB.getHash()));
    }

    @Test
    void confirmedBoundaryDelegatesToIndexedChainAndUnknownBlockFailsClosed() {
        Block confirmed = block(99, new byte[32], List.of());
        Transaction indexed = channelTx(Transaction.Type.CHANNEL_UPDATE, channelKey);
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getLatestChannelTransaction(any(), any())).thenAnswer(invocation -> {
            if (Arrays.equals(confirmed.getHash(), invocation.getArgument(0))) {
                return indexed;
            }
            throw new IllegalStateException("channel tip lookup requires a known block");
        });
        when(chain.getTransactionOnChain(any(), any())).thenAnswer(invocation ->
                Arrays.equals(confirmed.getHash(), invocation.getArgument(0)) ? indexed : null);
        StateDB stateDB = stateDB(confirmed, chain);

        assertSame(indexed, stateDB.getLatestChannelTransaction(
                confirmed.getHash(), channelKey));
        assertSame(indexed, stateDB.getTransaction(confirmed.getHash(), indexed.getHash()));
        assertThrows(IllegalStateException.class,
                () -> stateDB.getLatestChannelTransaction(new byte[32], channelKey));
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

    private static Transaction channelTx(Transaction.Type type, byte[] to) {
        Transaction transaction = Transaction.createEmpty();
        transaction.type = type.ordinal();
        transaction.from = new byte[32];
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
