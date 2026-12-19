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
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.ChannelTestSupport;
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

class AccountRuleChannelExecutionTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void exactHeightAccountValidationUsesCooperativeKernel() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, update,
                channel(update), 80_000, 20_000, 2, participant2, 3, participant1, participant2);
        Map<String, AccountState> states = states();
        Map<String, Transaction> history = new HashMap<>();
        history.put(open.getHashHexString(), open);
        history.put(update.getHashHexString(), update);

        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getAccounts(any(), any())).thenReturn(states);
        when(stateDB.getAccount(any(), any())).thenReturn(null);
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getTransaction(any())).thenAnswer(invocation ->
                history.get(Hex.encodeHexString((byte[]) invocation.getArgument(0))));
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
        ReflectionTestUtils.setField(rule, "channelExecutionKernel", new ChannelExecutionKernel());
        ReflectionTestUtils.setField(rule, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, 100));

        Block block = new Block();
        block.nHeight = 100;
        block.hashPrevBlock = new byte[Block.HASH_SIZE];
        block.body = new ArrayList<>(List.of(open, update, close));
        Result result = rule.validateBlock(block);

        assertTrue(result.isSuccess(), result.getMessage());
        assertEquals(180_000, states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(50_000, states.get(ChannelTestSupport.hex(participant2)).getAccount().getBalance());
    }

    @Test
    void sameBlockBranchCannotConsumeOpenAfterUpdateAdvancedTip() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction stale = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 80_000, 20_000, 2, participant2, 3, participant1, participant2);
        Map<String, AccountState> states = states();
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getAccounts(any(), any())).thenReturn(states);
        when(stateDB.getAccount(any(), any())).thenReturn(null);
        TransactionCheck check = mock(TransactionCheck.class);
        when(check.TransactionFormatCheck(any(byte[].class), anyLong()))
                .thenAnswer(ignored -> APIResult.newSuccess(null));
        when(check.TransactionVerify(any(), any(), any()))
                .thenAnswer(ignored -> APIResult.newSuccess(null));
        WhitelistTransaction whitelist = mock(WhitelistTransaction.class);
        when(whitelist.IsUnchecked(anyString())).thenReturn(false);
        AccountRule rule = new AccountRule("exchange");
        ReflectionTestUtils.setField(rule, "stateDB", stateDB);
        ReflectionTestUtils.setField(rule, "nexusBlockChain", mock(NexusChainBlockChain.class));
        ReflectionTestUtils.setField(rule, "transactionCheck", check);
        ReflectionTestUtils.setField(rule, "whitelistTransaction", whitelist);
        ReflectionTestUtils.setField(rule, "peningTransPool", mock(PeningTransPool.class));
        ReflectionTestUtils.setField(rule, "channelExecutionKernel", new ChannelExecutionKernel());
        ReflectionTestUtils.setField(rule, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, 100));

        Block block = new Block();
        block.nHeight = 100;
        block.hashPrevBlock = new byte[Block.HASH_SIZE];
        block.body = new ArrayList<>(List.of(open, update, stale));
        Result result = rule.validateBlock(block);

        assertFalse(result.isSuccess());
        assertEquals(100_000, states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(80_000, states.get(ChannelTestSupport.hex(participant2)).getAccount().getBalance());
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
