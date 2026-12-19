package org.nexus.command;

import org.junit.jupiter.api.Test;
import org.nexus.ApiResult.APIResult;
import org.nexus.core.Block;
import org.nexus.core.StateCommitment;
import org.nexus.core.TransactionPool;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.StableCoinTestSupport;
import org.nexus.core.payment.StablePositionState;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.crypto.ed25519.Ed25519PrivateKey;
import org.nexus.db.StateDB;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TransactionCheckStableCoinActivationTest {

    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();

    @Test
    void signedInitialMintPassesOnlyAtStableCoinActivationAndChecksExactBalance() {
        Transaction mint = signed(StableCoinTestSupport.initialMintTx(
                owner, 1, 300_000, 100_000, 100));
        TransactionCheck check = checker(100, 99);

        APIResult before = check.TransactionFormatCheck(mint.toRPCBytes(), 99);
        assertEquals(5000, before.getCode());
        assertTrue(before.getMessage().contains("not enabled"));
        APIResult active = check.TransactionFormatCheck(mint.toRPCBytes(), 100);
        assertEquals(2000, active.getCode(), active.getMessage());

        APIResult exactBalance = check.TransactionVerify(mint,
                StableCoinTestSupport.account(owner, 0, 400_000), null);
        assertEquals(2000, exactBalance.getCode(), exactBalance.getMessage());
        APIResult insufficient = check.TransactionVerify(mint,
                StableCoinTestSupport.account(owner, 0, 399_999), null);
        assertEquals(5000, insufficient.getCode());

        TransactionPool beforePool = pool(100, 98);
        assertFalse(beforePool.add(mint));
        TransactionPool activePool = pool(100, 99);
        assertTrue(activePool.add(mint));
        Transaction channel = StableCoinTestSupport.initialMintTx(owner, 2, 300_000, 100_000, 100);
        channel.type = Transaction.Type.CHANNEL_OPEN.ordinal();
        channel.signature = new byte[64];
        channel.signature[0] = 1;
        assertFalse(activePool.add(channel));
    }

    @Test
    void linkedRedeemHasExplicitVerifySuccessAndFeeBalanceCheck() {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState opened = StableCoinTestSupport.stateAfter(mint);
        Transaction redeem = signed(StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, opened, 50_000, 0, owner, 2, 110));
        TransactionCheck check = checker(100, 109);
        APIResult active = check.TransactionFormatCheck(redeem.toRPCBytes(), 110);
        assertEquals(2000, active.getCode(), active.getMessage());
        APIResult verified = check.TransactionVerify(redeem,
                StableCoinTestSupport.account(owner, 1, 100_000), null);
        assertEquals(2000, verified.getCode(), verified.getMessage());
        APIResult poor = check.TransactionVerify(redeem,
                StableCoinTestSupport.account(owner, 1, 99_999), null);
        assertEquals(5000, poor.getCode());
    }

    @Test
    void badRatioRecipientAndPayloadTypeAreRejectedWithValidOuterSignature() {
        TransactionCheck check = checker(100, 99);
        Transaction badRatio = signed(StableCoinTestSupport.initialMintTx(
                owner, 1, 149_999, 100_000, 100));
        APIResult ratio = check.TransactionFormatCheck(badRatio.toRPCBytes(), 100);
        assertEquals(5000, ratio.getCode());
        assertTrue(ratio.getMessage().contains("Stablecoin payload"), ratio.getMessage());

        Transaction wrongRecipient = StableCoinTestSupport.initialMintTx(
                owner, 1, 300_000, 100_000, 100);
        wrongRecipient.to = new byte[20];
        wrongRecipient.to[0] = 1;
        signed(wrongRecipient);
        APIResult recipient = check.TransactionFormatCheck(wrongRecipient.toRPCBytes(), 100);
        assertEquals(5000, recipient.getCode());
        assertTrue(recipient.getMessage().contains("recipient does not match"), recipient.getMessage());

        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Transaction mismatch = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.stateAfter(mint), 50_000, 0, owner, 2, 100);
        mismatch.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        signed(mismatch);
        APIResult payload = check.TransactionFormatCheck(mismatch.toRPCBytes(), 100);
        assertEquals(5000, payload.getCode());
        assertTrue(payload.getMessage().contains("Stablecoin payload"), payload.getMessage());
    }

    private Transaction signed(Transaction tx) {
        tx.setHashCache(null);
        tx.signature = new Ed25519PrivateKey(owner.getPrivateKey().getEncoded())
                .sign(tx.getRawForSign());
        return tx;
    }

    private TransactionCheck checker(long activation, long bestHeight) {
        TransactionCheck check = new TransactionCheck();
        Configuration configuration = new Configuration();
        configuration.setMin_procedurefee(0);
        ReflectionTestUtils.setField(check, "configuration", configuration);
        ReflectionTestUtils.setField(check, "stateCommitment", commitment(activation));
        ReflectionTestUtils.setField(check, "stateDB", stateDB(bestHeight));
        return check;
    }

    private TransactionPool pool(long activation, long bestHeight) {
        TransactionPool pool = new TransactionPool();
        ReflectionTestUtils.setField(pool, "stateCommitment", commitment(activation));
        ReflectionTestUtils.setField(pool, "stateDB", stateDB(bestHeight));
        return pool;
    }

    private static StateCommitment commitment(long activation) {
        return new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation);
    }

    private static StateDB stateDB(long bestHeight) {
        Block best = new Block();
        best.nHeight = bestHeight;
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getBestBlock()).thenReturn(best);
        return stateDB;
    }
}
