package org.nexus.core.validate;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.ApiResult.APIResult;
import org.nexus.command.TransactionCheck;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.StateCommitment;
import org.nexus.core.WhitelistTransaction;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.core.payment.StableCoinTestSupport;
import org.nexus.core.payment.StablePositionState;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.pool.PeningTransPool;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccountRuleStableCoinExecutionTest {

    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();

    @Test
    void exactHeightAccountValidationUsesStableCoinKernel() {
        List<Transaction> transactions = lifecycle();
        Map<String, AccountState> states = states();
        AccountRule rule = rule(100, states, transactions);
        Block block = block(100, transactions);

        Result result = rule.validateBlock(block);

        assertTrue(result.isSuccess(), result.getMessage());
        assertEquals(375_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
        assertEquals(3, states.get(StableCoinTestSupport.hex(owner)).getAccount().getNonce());
    }

    @Test
    void beforeActivationAndForwardReferenceFailWithoutAccountMutation() {
        List<Transaction> transactions = lifecycle();
        Map<String, AccountState> beforeStates = states();
        Result before = rule(200, beforeStates, transactions).validateBlock(block(100, transactions));
        assertFalse(before.isSuccess());
        assertEquals(900_000, beforeStates.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());

        Map<String, AccountState> forwardStates = states();
        List<Transaction> forward = List.of(transactions.get(2), transactions.get(1), transactions.get(0));
        Result rejected = rule(100, forwardStates, transactions).validateBlock(block(100, forward));
        assertFalse(rejected.isSuccess());
        assertEquals(900_000, forwardStates.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance());
    }

    @Test
    void attackerBlockCannotRedeemSameHealthyStateTwice() {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState opened = StableCoinTestSupport.stateAfter(mint);
        Transaction first = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 100_000, 0, owner, 2, 100);
        Transaction second = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 100_000, 0, owner, 3, 100);
        List<Transaction> transactions = List.of(mint, first, second);
        Map<String, AccountState> states = states();
        states.get(StableCoinTestSupport.hex(owner)).getAccount().setBalance(500_000);

        Result result = rule(100, states, transactions).validateBlock(block(100, transactions));

        assertFalse(result.isSuccess());
        assertEquals(300_000, states.get(StableCoinTestSupport.hex(owner)).getAccount().getBalance(),
                "the rejected second redemption must not credit collateral again");
    }

    private AccountRule rule(long activation, Map<String, AccountState> states,
            List<Transaction> history) {
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getAccounts(any(), any())).thenReturn(states);
        Map<String, Transaction> transactions = new HashMap<>();
        for (Transaction transaction : history) {
            transactions.put(transaction.getHashHexString(), transaction);
        }
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getTransaction(any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(0))));
        TransactionCheck check = mock(TransactionCheck.class);
        when(check.TransactionFormatCheck(any(byte[].class), anyLong()))
                .thenAnswer(ignored -> APIResult.newSuccess(null));
        when(check.TransactionVerify(any(), any(), any()))
                .thenAnswer(ignored -> APIResult.newSuccess(null));
        WhitelistTransaction whitelist = mock(WhitelistTransaction.class);
        when(whitelist.IsUnchecked(anyString())).thenReturn(false);

        AccountRule rule = new AccountRule("exchange");
        ReflectionTestUtils.setField(rule, "stateDB", stateDB);
        ReflectionTestUtils.setField(rule, "nexusBlockChain", chain);
        ReflectionTestUtils.setField(rule, "transactionCheck", check);
        ReflectionTestUtils.setField(rule, "whitelistTransaction", whitelist);
        ReflectionTestUtils.setField(rule, "peningTransPool", mock(PeningTransPool.class));
        ReflectionTestUtils.setField(rule, "stableCoinExecutionKernel", new StableCoinExecutionKernel());
        ReflectionTestUtils.setField(rule, "stateCommitment", new StateCommitment(
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        return rule;
    }

    private List<Transaction> lifecycle() {
        Transaction first = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction second = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                first, StableCoinTestSupport.stateAfter(first), 50_000, 150_000, owner, 2, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                second, StableCoinTestSupport.stateAfter(second), 75_000, 0, owner, 3, 100);
        return List.of(first, second, redeem);
    }

    private Map<String, AccountState> states() {
        Map<String, AccountState> states = new HashMap<>();
        states.put(StableCoinTestSupport.hex(owner), new AccountState(
                StableCoinTestSupport.account(owner, 0, 900_000), new HashMap<>(), new HashMap<>()));
        return states;
    }

    private static Block block(long height, List<Transaction> transactions) {
        Block block = new Block();
        block.nHeight = height;
        block.hashPrevBlock = new byte[Block.HASH_SIZE];
        block.body = new ArrayList<>(transactions);
        return block;
    }
}
