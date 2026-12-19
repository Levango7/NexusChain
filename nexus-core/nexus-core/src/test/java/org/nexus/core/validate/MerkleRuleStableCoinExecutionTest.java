package org.nexus.core.validate;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.command.IncubatorAddress;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.payment.StableCoinTestSupport;
import org.nexus.core.payment.StablePositionState;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.db.StateDB;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MerkleRuleStableCoinExecutionTest {

    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();

    @Test
    void linkedLifecycleReplayProducesLatestPositionAndExactFees() throws Exception {
        List<Transaction> transactions = lifecycle();
        Account sender = StableCoinTestSupport.account(owner, 0, 900_000);
        MerkleRule rule = rule(100, sender, transactions);

        Map<String, Object> replay = rule.validateMerkle(transactions, 100);
        List<Account> accounts = accounts(replay);
        List<PaymentStateEntry> payments = payments(replay);
        assertEquals(375_000, find(accounts, StableCoinTestSupport.ripemd(owner)).getBalance());
        assertEquals(3, find(accounts, StableCoinTestSupport.ripemd(owner)).getNonce());
        assertEquals(300_000L, replay.get("executedFee"));
        assertEquals(1, payments.size());
        assertEquals(StableCoinTestSupport.positionId(transactions.get(0)), payments.get(0).getId());
        StablePositionState latest = StablePositionState.fromPayload(payments.get(0).getPayload());
        assertEquals(225_000, latest.getCollateralAmount());
        assertEquals(75_000, latest.getMintedAmount());

        Block block = new Block();
        block.nHeight = 100;
        block.hashMerkleState = rule.calculateStateRoot(accounts, payments, 100);
        block.hashMerkleIncubate = Block.calculateMerkleIncubate(List.of());
        assertTrue(rule.verifyStateRoots(block, accounts, List.of(), payments).isSuccess());
        find(accounts, StableCoinTestSupport.ripemd(owner)).setBalance(1);
        assertFalse(rule.verifyStateRoots(block, accounts, List.of(), payments).isSuccess());
    }

    @Test
    void beforeActivationAndForwardReferenceAreRejectedAndRollbackRestoresLegacyRoot() throws Exception {
        List<Transaction> transactions = lifecycle();
        Account sender = StableCoinTestSupport.account(owner, 0, 900_000);
        MerkleRule active = rule(100, sender, transactions);
        assertThrows(IllegalArgumentException.class,
                () -> active.validateMerkle(transactions, 99));
        assertThrows(IllegalArgumentException.class,
                () -> active.validateMerkle(List.of(transactions.get(2), transactions.get(1),
                        transactions.get(0)), 100));

        Map<String, Object> empty = active.validateMerkle(List.of(), 99);
        byte[] legacyRoot = active.calculateStateRoot(accounts(empty), payments(empty), 99);
        Map<String, Object> post = active.validateMerkle(transactions, 100);
        byte[] activeRoot = active.calculateStateRoot(accounts(post), payments(post), 100);
        assertFalse(Arrays.equals(legacyRoot, activeRoot));
        Map<String, Object> replay = active.validateMerkle(transactions, 100);
        assertArrayEquals(activeRoot,
                active.calculateStateRoot(accounts(replay), payments(replay), 100));
        assertArrayEquals(legacyRoot,
                active.calculateStateRoot(accounts(empty), payments(empty), 99));
    }

    @Test
    void independentInitialMintsCannotOverwriteEachOther() throws Exception {
        Transaction first = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction second = StableCoinTestSupport.initialMintTx(owner, 2, 300_000, 100_000, 100);
        List<Transaction> transactions = List.of(first, second);
        MerkleRule rule = rule(100, StableCoinTestSupport.account(owner, 0, 900_000), transactions);
        Map<String, Object> replay = rule.validateMerkle(transactions, 100);
        assertEquals(2, payments(replay).size());
        assertEquals(100_000, find(accounts(replay), StableCoinTestSupport.ripemd(owner)).getBalance());
    }

    @Test
    void crossBlockTipAdvancesAndStaleRedeemIsRejected() throws Exception {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState opened = StableCoinTestSupport.stateAfter(mint);
        Transaction secondMint = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                mint, opened, 50_000, 150_000, owner, 2, 110);
        MerkleRule mintRule = rule(100, StableCoinTestSupport.account(owner, 1, 500_000),
                List.of(mint), null);
        Map<String, Object> mintReplay = mintRule.validateMerkle(List.of(secondMint), 110, new byte[32]);
        assertEquals(250_000, find(accounts(mintReplay), StableCoinTestSupport.ripemd(owner)).getBalance());

        StablePositionState minted = StableCoinTestSupport.stateAfter(secondMint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                secondMint, minted, 150_000, 0, owner, 3, 120);
        MerkleRule redeemRule = rule(100, StableCoinTestSupport.account(owner, 2, 250_000),
                List.of(mint, secondMint), secondMint);
        Map<String, Object> redeemReplay = redeemRule.validateMerkle(List.of(redeem), 120, new byte[32]);
        assertEquals(600_000, find(accounts(redeemReplay), StableCoinTestSupport.ripemd(owner)).getBalance());

        Transaction stale = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 100_000, 0, owner, 4, 130);
        MerkleRule staleRule = rule(100, StableCoinTestSupport.account(owner, 3, 600_000),
                List.of(mint, secondMint, redeem), redeem);
        assertThrows(IllegalArgumentException.class,
                () -> staleRule.validateMerkle(List.of(stale), 130, new byte[32]));
    }

    @Test
    void externalForkInitialMintAndMissingParentContextAreRejected() {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.stateAfter(mint), 100_000, 0, owner, 2, 110);
        MerkleRule rule = rule(100, StableCoinTestSupport.account(owner, 1, 100_000),
                List.of(mint), null);
        StateDB stateDB = (StateDB) ReflectionTestUtils.getField(rule, "stateDB");
        org.mockito.Mockito.doReturn(null).when(stateDB).getTransaction(any(), any());

        // The global chain mock still contains mint, but it is not on this parent fork.
        assertThrows(IllegalArgumentException.class,
                () -> rule.validateMerkle(List.of(redeem), 110, new byte[32]));
        assertThrows(IllegalArgumentException.class,
                () -> rule.validateMerkle(List.of(redeem), 110));
    }

    private List<Transaction> lifecycle() {
        Transaction first = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction second = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                first, StableCoinTestSupport.stateAfter(first), 50_000, 150_000, owner, 2, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                second, StableCoinTestSupport.stateAfter(second), 75_000, 0, owner, 3, 100);
        return List.of(first, second, redeem);
    }

    private MerkleRule rule(long activation, Account sender, List<Transaction> history) {
        return rule(activation, sender, history, null);
    }

    private MerkleRule rule(long activation, Account sender, List<Transaction> history,
            Transaction canonicalTip) {
        AccountDB accountDB = mock(AccountDB.class);
        when(accountDB.selectaccount(any())).thenAnswer(invocation -> {
            byte[] hash = invocation.getArgument(0);
            if (Arrays.equals(hash, IncubatorAddress.resultpubhash())) {
                return new Account(0, IncubatorAddress.resultpubhash(), 0, 0, 0, 0, 0);
            }
            return Arrays.equals(hash, sender.getPubkeyHash()) ? sender : null;
        });
        Map<String, Transaction> transactions = new HashMap<>();
        for (Transaction transaction : history) {
            transactions.put(transaction.getHashHexString(), transaction);
        }
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getTransaction(any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(0))));
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getTransaction(any(), any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(1))));
        when(stateDB.getLatestStableCoinTransaction(any(), any(), any())).thenAnswer(invocation -> {
            byte[] publicKey = invocation.getArgument(1);
            byte[] positionKey = invocation.getArgument(2);
            return canonicalTip != null && Arrays.equals(canonicalTip.from, publicKey)
                    && Arrays.equals(canonicalTip.to, positionKey) ? canonicalTip : null;
        });
        MerkleRule rule = new MerkleRule("validator", new StateCommitment(
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        ReflectionTestUtils.setField(rule, "accountDB", accountDB);
        ReflectionTestUtils.setField(rule, "incubatorDB", mock(IncubatorDB.class));
        ReflectionTestUtils.setField(rule, "nexusBlockChain", chain);
        ReflectionTestUtils.setField(rule, "stateDB", stateDB);
        return rule;
    }

    @SuppressWarnings("unchecked")
    private static List<Account> accounts(Map<String, Object> replay) {
        return (List<Account>) replay.get("account");
    }

    @SuppressWarnings("unchecked")
    private static List<PaymentStateEntry> payments(Map<String, Object> replay) {
        return (List<PaymentStateEntry>) replay.get("payment");
    }

    private static Account find(List<Account> accounts, byte[] hash) {
        return accounts.stream().filter(account -> Arrays.equals(hash, account.getPubkeyHash()))
                .findFirst().orElseThrow();
    }
}
