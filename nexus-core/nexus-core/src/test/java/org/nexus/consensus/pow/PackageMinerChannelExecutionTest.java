package org.nexus.consensus.pow;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.ChannelTestSupport;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.pool.PeningTransPool;
import org.nexus.pool.TransPool;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PackageMinerChannelExecutionTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void activeCooperativeLifecycleIsPackedAndDebitedExactlyOnce() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, update,
                channel(update), 80_000, 20_000, 2, participant2, 3, participant1, participant2);

        Map<String, AccountState> states = states();
        List<Transaction> packed = miner(100, states, open, update, close)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(3, packed.size());
        assertEquals(180_000, states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(50_000, states.get(ChannelTestSupport.hex(participant2)).getAccount().getBalance());
    }

    @Test
    void beforeActivationAndOtherPaymentTypesAreNotPacked() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Map<String, AccountState> beforeStates = states();
        List<Transaction> before = miner(200, beforeStates, open)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());
        assertTrue(before.isEmpty());
        assertEquals(300_000, beforeStates.get(ChannelTestSupport.hex(participant1))
                .getAccount().getBalance());

        Transaction mint = ChannelTestSupport.openTx(participant1, participant2);
        mint.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        mint.nonce = 2;
        Map<String, AccountState> states = states();
        List<Transaction> packed = miner(100, states, mint)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());
        assertTrue(packed.isEmpty());
    }

    @Test
    void staleBranchIsNotPackedAfterFirstUpdateWins() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction stale = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 80_000, 20_000, 2, participant2, 3, participant1, participant2);
        Map<String, AccountState> states = states();
        List<Transaction> packed = miner(100, states, open, update, stale)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(2, packed.size());
        assertEquals(100_000, states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(80_000, states.get(ChannelTestSupport.hex(participant2)).getAccount().getBalance());
    }

    private PackageMiner miner(long activation, Map<String, AccountState> states,
                               Transaction... history) throws org.apache.commons.codec.DecoderException {
        Map<String, TreeMap<Long, TransPool>> pending = new LinkedHashMap<>();
        for (Transaction transaction : history) {
            String key = Hex.encodeHexString(org.nexus.keystore.crypto.RipemdUtility.ripemd160(
                    org.nexus.keystore.crypto.SHA3Utility.keccak256(transaction.from)));
            pending.computeIfAbsent(key, ignored -> new TreeMap<>())
                    .put(transaction.nonce, new TransPool(transaction, 0, 0));
        }
        PeningTransPool pool = mock(PeningTransPool.class);
        when(pool.getAllMap()).thenReturn(pending);
        List<byte[]> hashes = new ArrayList<>();
        for (String key : pending.keySet()) {
            hashes.add(org.apache.commons.codec.binary.Hex.decodeHex(key.toCharArray()));
        }
        when(pool.getAllPubhash()).thenReturn(hashes);

        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getAccounts(any(), any())).thenReturn(states);
        when(stateDB.hasTransaction(any(), any())).thenReturn(false);
        when(stateDB.getAccount(any(), any())).thenReturn(null);
        Map<String, Transaction> transactions = new HashMap<>();
        for (Transaction transaction : history) {
            transactions.put(transaction.getHashHexString(), transaction);
        }
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getTransaction(any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(0))));

        PackageMiner miner = new PackageMiner();
        ReflectionTestUtils.setField(miner, "peningTransPool", pool);
        ReflectionTestUtils.setField(miner, "stateDB", stateDB);
        ReflectionTestUtils.setField(miner, "bc", chain);
        ReflectionTestUtils.setField(miner, "channelExecutionKernel",
                new org.nexus.core.payment.ChannelExecutionKernel());
        ReflectionTestUtils.setField(miner, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        return miner;
    }

    private Map<String, AccountState> states() {
        Map<String, AccountState> states = new HashMap<>();
        states.put(ChannelTestSupport.hex(participant1), new AccountState(
                ChannelTestSupport.account(participant1, 0, 300_000),
                new HashMap<>(), new HashMap<>()));
        states.put(ChannelTestSupport.hex(participant2), new AccountState(
                ChannelTestSupport.account(participant2, 0, 100_000),
                new HashMap<>(), new HashMap<>()));
        return states;
    }

    private static Block block() {
        Block block = new Block();
        block.nHeight = 100;
        block.body = new ArrayList<>();
        return block;
    }

    private static org.nexus.core.payment.ChannelState channel(Transaction transaction) {
        if (transaction.type == Transaction.Type.CHANNEL_OPEN.ordinal()) {
            return new org.nexus.core.payment.ChannelState(
                    ChannelTestSupport.ripemd(transaction.from), transaction.to,
                    transaction.amount, 0, 0, 100, transaction.height, 0,
                    org.nexus.core.payment.ChannelState.State.OPEN);
        }
        var update = org.nexus.core.payment.ChannelConsensusUpdate.fromJson(transaction.payload);
        return update.previousState().withUpdate(
                update.getBalance1(), update.getBalance2(), update.getNonce());
    }
}
