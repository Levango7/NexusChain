package org.nexus.command;

import org.junit.jupiter.api.Test;
import org.nexus.ApiResult.APIResult;
import org.nexus.core.Block;
import org.nexus.core.StateCommitment;
import org.nexus.core.TransactionPool;
import org.nexus.core.account.Transaction;
import org.nexus.core.payment.ChannelTestSupport;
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

class TransactionCheckChannelActivationTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void signedOpenPassesOnlyAtChannelActivationAndPoolStaysTypeSpecific() {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        open.signature = new Ed25519PrivateKey(participant1.getPrivateKey().getEncoded())
                .sign(open.getRawForSign());
        TransactionCheck check = checker(100, 99);

        APIResult before = check.TransactionFormatCheck(open.toRPCBytes(), 99);
        assertEquals(5000, before.getCode());
        assertTrue(before.getMessage().contains("not enabled"));

        APIResult active = check.TransactionFormatCheck(open.toRPCBytes(), 100);
        assertEquals(2000, active.getCode(), active.getMessage());

        TransactionPool pool = pool(100, 99);
        assertTrue(pool.add(open));
        Transaction batch = ChannelTestSupport.openTx(participant1, participant2);
        batch.type = Transaction.Type.BATCH_TRANSFER.ordinal();
        assertFalse(pool.add(batch));

        Transaction mint = ChannelTestSupport.openTx(participant1, participant2);
        mint.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        assertFalse(pool.add(mint));
    }

    @Test
    void signedUpdateRequiresValidChannelSignaturesAtAdmission() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        update.signature = new Ed25519PrivateKey(participant2.getPrivateKey().getEncoded())
                .sign(update.getRawForSign());
        TransactionCheck check = checker(100, 99);

        APIResult active = check.TransactionFormatCheck(update.toRPCBytes(), 100);
        assertEquals(2000, active.getCode(), active.getMessage());

        Transaction wrongRecipient = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE,
                open, channel(open), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        wrongRecipient.to = new byte[20];
        wrongRecipient.signature = new Ed25519PrivateKey(participant2.getPrivateKey().getEncoded())
                .sign(wrongRecipient.getRawForSign());
        APIResult recipient = check.TransactionFormatCheck(wrongRecipient.toRPCBytes(), 100);
        assertEquals(5000, recipient.getCode());
        assertTrue(recipient.getMessage().contains("channel key"), recipient.getMessage());

        var invalid = org.nexus.core.payment.ChannelConsensusUpdate.fromJson(update.payload);
        invalid.setSignature1(org.apache.commons.codec.binary.Hex.encodeHexString(new byte[64]));
        update.payload = invalid.toJson().getBytes();
        update.setHashCache(null);
        update.signature = new Ed25519PrivateKey(participant2.getPrivateKey().getEncoded())
                .sign(update.getRawForSign());
        APIResult rejected = check.TransactionFormatCheck(update.toRPCBytes(), 100);
        assertEquals(5000, rejected.getCode());
        assertTrue(rejected.getMessage().contains("Channel payload check error"), rejected.getMessage());
    }

    private static org.nexus.core.payment.ChannelState channel(Transaction open) {
        return new org.nexus.core.payment.ChannelState(
                ChannelTestSupport.ripemd(open.from), open.to, open.amount, 0, 0, 100,
                open.height, 0, org.nexus.core.payment.ChannelState.State.OPEN);
    }

    private TransactionCheck checker(long activation, long bestHeight) {
        TransactionCheck check = new TransactionCheck();
        Configuration configuration = new Configuration();
        configuration.setMin_procedurefee(0);
        ReflectionTestUtils.setField(check, "configuration", configuration);
        ReflectionTestUtils.setField(check, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        Block best = new Block();
        best.nHeight = bestHeight;
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getBestBlock()).thenReturn(best);
        ReflectionTestUtils.setField(check, "stateDB", stateDB);
        return check;
    }

    private TransactionPool pool(long activation, long bestHeight) {
        TransactionPool pool = new TransactionPool();
        ReflectionTestUtils.setField(pool, "stateCommitment",
                new StateCommitment(StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                        StateCommitment.DISABLED_ACTIVATION_HEIGHT, activation));
        Block best = new Block();
        best.nHeight = bestHeight;
        StateDB stateDB = mock(StateDB.class);
        when(stateDB.getBestBlock()).thenReturn(best);
        ReflectionTestUtils.setField(pool, "stateDB", stateDB);
        return pool;
    }
}
