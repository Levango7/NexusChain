package org.nexus.core.validate;

import org.junit.jupiter.api.Test;
import org.nexus.consensus.pow.EconomicModel;
import org.nexus.core.Block;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.StableCoinTestSupport;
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

class CoinbaseRuleStableCoinFeeTest {

    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();

    @Test
    void stableCoinFeeConservationFollowsExactHeight() {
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
        ReflectionTestUtils.setField(rule, "stateCommitment", new StateCommitment(
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        return rule;
    }

    private Block block() {
        Transaction first = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction second = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                first, StableCoinTestSupport.stateAfter(first), 50_000, 150_000, owner, 2, 100);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                second, StableCoinTestSupport.stateAfter(second), 75_000, 0, owner, 3, 100);
        Transaction coinbase = Transaction.createEmpty();
        coinbase.amount = 301_000;
        Block block = new Block();
        block.nHeight = 100;
        block.hashPrevBlock = new byte[Block.HASH_SIZE];
        block.body = new java.util.ArrayList<>(List.of(coinbase, first, second, redeem));
        return block;
    }
}
