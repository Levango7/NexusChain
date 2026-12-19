package org.nexus.core.validate;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.command.IncubatorAddress;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.db.StateDB;
import org.nexus.core.payment.ChannelState;
import org.nexus.core.payment.ChannelTestSupport;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MerkleRuleChannelExecutionTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void sameBlockOpenUpdateCloseProducesConservedAccountsAndOneFinalChannelEntry() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, update,
                channel(update), 80_000, 20_000, 2, participant2, 3, participant1, participant2);
        MerkleRule rule = rule(100, open, update);

        Map<String, Object> replay = rule.validateMerkle(List.of(open, update, close), 100);
        @SuppressWarnings("unchecked")
        List<Account> accounts = (List<Account>) replay.get("account");
        @SuppressWarnings("unchecked")
        List<PaymentStateEntry> payments = (List<PaymentStateEntry>) replay.get("payment");

        assertEquals(180_000, find(accounts, participant1).getBalance());
        assertEquals(50_000, find(accounts, participant2).getBalance());
        assertEquals(170_000L, ((Number) replay.get("executedFee")).longValue());
        assertEquals(1, payments.size());
        ChannelState closed = ChannelState.fromPayload(payments.get(0).getPayload());
        assertEquals(ChannelState.State.CLOSED, closed.getState());
        assertEquals(open.getHashHexString(), payments.get(0).getId());

        Block block = new Block();
        block.nHeight = 100;
        block.hashMerkleState = rule.calculateStateRoot(accounts, payments, 100);
        block.hashMerkleIncubate = Block.calculateMerkleIncubate(List.of());
        assertTrue(rule.verifyStateRoots(block, accounts, List.of(), payments).isSuccess());
    }

    @Test
    void crossBlockStaleUpdateIsRejectedAfterFirstUpdateWins() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction stale = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 80_000, 20_000, 2, participant2, 3, participant1, participant2);
        MerkleRule rule = rule(100, open, update);

        assertThrows(IllegalArgumentException.class,
                () -> rule.validateMerkle(List.of(stale), 110, new byte[32]));
    }

    @Test
    void channelActivationDoesNotEnableBatchOrOtherPaymentTypes() {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        MerkleRule before = rule(200, open);
        assertThrows(IllegalArgumentException.class,
                () -> before.validateMerkle(List.of(open), 100));

        MerkleRule active = rule(100, open);
        Transaction mint = Transaction.createEmpty();
        mint.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        mint.from = open.from;
        mint.to = open.to;
        mint.nonce = 2;
        mint.gasPrice = 1;
        mint.amount = 1;
        mint.payload = new byte[]{1};
        assertThrows(IllegalArgumentException.class,
                () -> active.validateMerkle(List.of(mint), 100));

        Transaction batch = Transaction.createEmpty();
        batch.type = Transaction.Type.BATCH_TRANSFER.ordinal();
        batch.from = open.from;
        batch.to = open.to;
        batch.nonce = 2;
        batch.gasPrice = 1;
        batch.amount = 1;
        batch.payload = new byte[]{1};
        assertThrows(IllegalArgumentException.class,
                () -> active.validateMerkle(List.of(batch), 100));
    }

    private MerkleRule rule(long activation, Transaction... history) {
        AccountDB accountDB = mock(AccountDB.class);
        when(accountDB.selectaccount(any())).thenAnswer(invocation -> {
            byte[] hash = invocation.getArgument(0);
            if (Arrays.equals(hash, IncubatorAddress.resultpubhash())) {
                return new Account(0, IncubatorAddress.resultpubhash(), 0, 0, 0, 0, 0);
            }
            if (Arrays.equals(hash, ChannelTestSupport.ripemd(participant1))) {
                return ChannelTestSupport.account(participant1, 0, 300_000);
            }
            if (Arrays.equals(hash, ChannelTestSupport.ripemd(participant2))) {
                return ChannelTestSupport.account(participant2, 0, 100_000);
            }
            return null;
        });
        Map<String, Transaction> transactions = new HashMap<>();
        for (Transaction transaction : history) {
            transactions.put(transaction.getHashHexString(), transaction);
        }
        NexusChainBlockChain chain = mock(NexusChainBlockChain.class);
        when(chain.getTransaction(any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(0))));

        MerkleRule rule = new MerkleRule("validator",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        ReflectionTestUtils.setField(rule, "accountDB", accountDB);
        ReflectionTestUtils.setField(rule, "incubatorDB", mock(IncubatorDB.class));
        ReflectionTestUtils.setField(rule, "nexusBlockChain", chain);
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getTransaction(any(), any())).thenAnswer(invocation ->
                transactions.get(Hex.encodeHexString((byte[]) invocation.getArgument(1))));
        when(stateDB.getLatestChannelTransaction(any(), any())).thenAnswer(invocation -> {
            byte[] key = invocation.getArgument(1);
            Transaction latest = null;
            for (Transaction transaction : history) {
                if ((transaction.type == Transaction.Type.CHANNEL_UPDATE.ordinal()
                        || transaction.type == Transaction.Type.CHANNEL_CLOSE.ordinal())
                        && Arrays.equals(transaction.to, key)) {
                    latest = transaction;
                }
            }
            return latest;
        });
        ReflectionTestUtils.setField(rule, "stateDB", stateDB);
        return rule;
    }

    private static ChannelState channel(Transaction transaction) {
        if (transaction.type == Transaction.Type.CHANNEL_OPEN.ordinal()) {
            return new ChannelState(ChannelTestSupport.ripemd(transaction.from), transaction.to,
                    transaction.amount, 0, 0, 100, transaction.height, 0, ChannelState.State.OPEN);
        }
        var update = org.nexus.core.payment.ChannelConsensusUpdate.fromJson(transaction.payload);
        ChannelState updated = update.previousState().withUpdate(
                update.getBalance1(), update.getBalance2(), update.getNonce());
        if (transaction.type == Transaction.Type.CHANNEL_CLOSE.ordinal()) {
            return updated.withClose(transaction.height);
        }
        return updated;
    }

    private static ChannelState channel(PaymentExecutionResult result) {
        return ChannelTestSupport.channel(result);
    }

    private static Account find(List<Account> accounts, Ed25519KeyPair participant) {
        return accounts.stream().filter(account -> Arrays.equals(
                ChannelTestSupport.ripemd(participant), account.getPubkeyHash()))
                .findFirst().orElseThrow();
    }
}
