package org.nexus.core.validate;

import org.junit.jupiter.api.Test;
import org.nexus.consensus.pow.EconomicModel;
import org.nexus.core.Block;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.ChannelTestSupport;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.db.StateDB;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoinbaseRuleChannelFeeTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void channelFeeConservationFollowsExactHeight() throws Exception {
        assertTrue(rule(100).validateBlock(block()).isSuccess());

        Result before = rule(200).validateBlock(block());
        assertFalse(before.isSuccess());
        assertTrue(before.getMessage().contains("fee conservation"), before.getMessage());
    }

    private CoinbaseRule rule(long activation) {
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getBlock(any())).thenReturn(new Block());
        EconomicModel economicModel = mock(EconomicModel.class);
        when(economicModel.getConsensusRewardAtHeight(100)).thenReturn(1_000L);

        CoinbaseRule rule = new CoinbaseRule();
        ReflectionTestUtils.setField(rule, "stateDB", stateDB);
        ReflectionTestUtils.setField(rule, "economicModel", economicModel);
        ReflectionTestUtils.setField(rule, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        return rule;
    }

    private Block block() throws Exception {
        Transaction coinbase = Transaction.createEmpty();
        coinbase.amount = 171_000;
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, update,
                channel(update), 80_000, 20_000, 2, participant2, 3, participant1, participant2);

        Block block = new Block();
        block.nHeight = 100;
        block.hashPrevBlock = new byte[Block.HASH_SIZE];
        block.body = new java.util.ArrayList<>(List.of(coinbase, open, update, close));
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
