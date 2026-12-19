package org.nexus.consensus.pow;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.core.payment.StableCoinTestSupport;
import org.nexus.core.payment.StablePositionState;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.pool.PeningTransPool;
import org.nexus.pool.TransPool;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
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

class PackageMinerStableCoinExecutionTest {

    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();

    @Test
    void activeLifecycleIsPackedAndDebitedExactlyOnce() throws Exception {
        List<Transaction> transactions = lifecycle();
        Map<String, AccountState> states = states(900_000);
        List<Transaction> packed = miner(100, states, transactions)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(3, packed.size());
        assertEquals(375_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
        assertEquals(3, states.get(StableCoinTestSupport.hex(owner)).getAccount().getNonce());
    }

    @Test
    void beforeActivationAndRejectedPredecessorAreNotPacked() throws Exception {
        List<Transaction> transactions = lifecycle();
        Map<String, AccountState> beforeStates = states(900_000);
        List<Transaction> before = miner(200, beforeStates, transactions)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());
        assertTrue(before.isEmpty());
        assertEquals(900_000, beforeStates.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());

        Map<String, AccountState> poorStates = states(100_000);
        List<Transaction> rejected = miner(100, poorStates, transactions)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());
        assertTrue(rejected.isEmpty(), "children of a skipped initial mint must not resolve from pending history");
        assertEquals(100_000, poorStates.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
    }

    @Test
    void forwardReferenceIsRejectedButEarlierValidTransactionCanStillPack() throws Exception {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 2, 300_000, 100_000, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.stateAfter(mint), 50_000, 0, owner, 1, 100);
        List<Transaction> transactions = List.of(mint, redeem);
        Map<String, AccountState> states = states(500_000);
        List<Transaction> packed = miner(100, states, transactions)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(1, packed.size());
        assertEquals(mint.getHashHexString(), packed.get(0).getHashHexString());
        assertEquals(100_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
    }

    @Test
    void secondRedemptionOfSameHealthyStateIsNotPacked() throws Exception {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState opened = StableCoinTestSupport.stateAfter(mint);
        Transaction firstRedeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 100_000, 0, owner, 2, 100);
        Transaction staleRedeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 100_000, 0, owner, 3, 100);
        List<Transaction> transactions = List.of(mint, firstRedeem, staleRedeem);
        Map<String, AccountState> states = states(500_000);

        List<Transaction> packed = miner(100, states, transactions)
                .TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(2, packed.size());
        assertEquals(300_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
        assertEquals(2, states.get(StableCoinTestSupport.hex(owner)).getAccount().getNonce());
    }

    @Test
    void transactionPresentOnlyOnOldForkCanBePackedOnNewFork() throws Exception {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Map<String, AccountState> states = states(500_000);
        PackageMiner miner = miner(100, states, List.of(mint));
        StateDB stateDB = (StateDB) ReflectionTestUtils.getField(miner, "stateDB");
        // Legacy global membership says true; exact parent membership remains null after a reorg.
        when(stateDB.hasTransaction(any(), any())).thenReturn(true);

        List<Transaction> packed = miner.TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(1, packed.size());
        assertEquals(100_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
    }

    @Test
    void duplicatePendingInitialMintCanResolveFromConfirmedParent() throws Exception {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 99);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.stateAfter(mint), 50_000, 0, owner, 2, 100);
        List<Transaction> transactions = List.of(mint, redeem);
        Map<String, AccountState> states = states(100_000);
        states.get(StableCoinTestSupport.hex(owner)).getAccount().setNonce(1);
        PackageMiner miner = miner(100, states, transactions);
        StateDB stateDB = (StateDB) ReflectionTestUtils.getField(miner, "stateDB");
        when(stateDB.hasTransaction(any(), any())).thenAnswer(invocation ->
                Arrays.equals(mint.getHash(), invocation.getArgument(1)));
        when(stateDB.getTransaction(any(), any())).thenAnswer(invocation ->
                Arrays.equals(mint.getHash(), invocation.getArgument(1)) ? mint : null);

        List<Transaction> packed = miner.TransferCheck(new byte[Block.HASH_SIZE], 100, block());

        assertEquals(1, packed.size());
        assertEquals(redeem.getHashHexString(), packed.get(0).getHashHexString());
        assertEquals(150_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
    }

    private PackageMiner miner(long activation, Map<String, AccountState> states,
            List<Transaction> history) throws Exception {
        Map<String, TreeMap<Long, TransPool>> pending = new LinkedHashMap<>();
        for (Transaction transaction : history) {
            pending.computeIfAbsent(StableCoinTestSupport.hex(owner), ignored -> new TreeMap<>())
                    .put(transaction.nonce, new TransPool(transaction, 0, 0));
        }
        PeningTransPool pool = mock(PeningTransPool.class);
        when(pool.getAllMap()).thenReturn(pending);
        List<byte[]> hashes = new ArrayList<>();
        for (String key : pending.keySet()) {
            hashes.add(Hex.decodeHex(key.toCharArray()));
        }
        when(pool.getAllPubhash()).thenReturn(hashes);

        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getAccounts(any(), any())).thenReturn(states);
        when(stateDB.hasTransaction(any(), any())).thenReturn(false);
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
        ReflectionTestUtils.setField(miner, "stableCoinExecutionKernel", new StableCoinExecutionKernel());
        ReflectionTestUtils.setField(miner, "stateCommitment", new StateCommitment(
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        return miner;
    }

    private List<Transaction> lifecycle() {
        Transaction first = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction second = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                first, StableCoinTestSupport.stateAfter(first), 50_000, 150_000, owner, 2, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                second, StableCoinTestSupport.stateAfter(second), 75_000, 0, owner, 3, 100);
        return List.of(first, second, redeem);
    }

    private Map<String, AccountState> states(long balance) {
        Map<String, AccountState> states = new HashMap<>();
        states.put(StableCoinTestSupport.hex(owner), new AccountState(
                StableCoinTestSupport.account(owner, 0, balance), new HashMap<>(), new HashMap<>()));
        return states;
    }

    private static Block block() {
        Block block = new Block();
        block.nHeight = 100;
        block.body = new ArrayList<>();
        return block;
    }
}
