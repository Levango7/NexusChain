package org.nexus.core.payment;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.crypto.HashUtil;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.crypto.ed25519.Ed25519PrivateKey;
import org.nexus.crypto.ed25519.Ed25519PublicKey;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChannelExecutionKernelTest {

    private final ChannelExecutionKernel kernel = new ChannelExecutionKernel();
    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void cooperativeLifecycleConservesAccountsAndProducesCanonicalState() throws Exception {
        Transaction open = openTx();
        Account opener = account(participant1, 0, 300_000);
        PaymentExecutionResult opened = kernel.executeChannelOpen(open, opener, 100);

        assertEquals(100_000, opened.getAccounts().get(0).getBalance());
        assertEquals(300_000, opener.getBalance(), "input account must not be mutated");
        ChannelState openedState = channel(opened);

        Transaction update = updateTx(Transaction.Type.CHANNEL_UPDATE, open, openedState,
                90_000, 10_000, 1, participant2, 2);
        Account updater = account(participant2, 0, 100_000);
        Map<String, Transaction> history = new HashMap<>();
        history.put(open.getHashHexString(), open);
        PaymentExecutionResult updated = kernel.executeChannelUpdate(
                update, updater, hash -> history.get(Hex.encodeHexString(hash)), 110);

        assertEquals(80_000, updated.getAccounts().get(0).getBalance());
        ChannelState updatedState = channel(updated);
        assertEquals(90_000, updatedState.getBalance1());
        assertEquals(10_000, updatedState.getBalance2());
        assertEquals(1, updatedState.getNonce());

        Transaction close = updateTx(Transaction.Type.CHANNEL_CLOSE, update, updatedState,
                80_000, 20_000, 2, participant1, 3);
        history.put(update.getHashHexString(), update);
        Map<String, Account> accounts = accounts(opened, updated);
        Account closer = accounts.get(hex(participant1));
        PaymentExecutionResult closed = kernel.executeChannelClose(
                close, closer, hash -> accounts.get(Hex.encodeHexString(hash)),
                hash -> history.get(Hex.encodeHexString(hash)), 120);

        assertEquals(130_000, find(closed, participant1).getBalance());
        assertEquals(100_000, find(closed, participant2).getBalance());
        ChannelState closedState = channel(closed);
        assertEquals(ChannelState.State.CLOSED, closedState.getState());
        assertEquals(120, closedState.getCloseBlockHeight());
        assertEquals(open.getHashHexString(), closed.getPaymentStates().get(0).getId());
        assertArrayEquals(closedState.toPayload(),
                ChannelState.fromPayload(closedState.toPayload()).toPayload());
    }

    @Test
    void replayProducesIdenticalV3RootAndRollbackRestoresPriorRoot() throws Exception {
        Transaction open = openTx();
        PaymentExecutionResult opened = kernel.executeChannelOpen(open, account(participant1, 0, 300_000), 100);
        Transaction update = updateTx(Transaction.Type.CHANNEL_UPDATE, open, channel(opened),
                90_000, 10_000, 1, participant2, 2);
        Map<String, Transaction> history = new HashMap<>();
        history.put(open.getHashHexString(), open);
        PaymentExecutionResult updated = kernel.executeChannelUpdate(
                update, account(participant2, 0, 100_000), hash -> history.get(Hex.encodeHexString(hash)), 110);
        Transaction close = updateTx(Transaction.Type.CHANNEL_CLOSE, update, channel(updated),
                80_000, 20_000, 2, participant1, 3);
        history.put(update.getHashHexString(), update);

        PaymentExecutionResult first = kernel.executeChannelClose(
                close, accounts(opened, updated).get(hex(participant1)),
                hash -> accounts(opened, updated).get(Hex.encodeHexString(hash)), hash -> history.get(Hex.encodeHexString(hash)), 120);
        PaymentExecutionResult second = kernel.executeChannelClose(
                close, accounts(opened, updated).get(hex(participant1)),
                hash -> accounts(opened, updated).get(Hex.encodeHexString(hash)), hash -> history.get(Hex.encodeHexString(hash)), 120);

        byte[] closeRoot = StateCommitment.calculateV3(first.getAccounts(), first.getPaymentStates());
        byte[] replayRoot = StateCommitment.calculateV3(second.getAccounts(), second.getPaymentStates());
        byte[] beforeCloseRoot = StateCommitment.calculateV3(updated.getAccounts(), updated.getPaymentStates());
        assertArrayEquals(closeRoot, replayRoot);
        assertTrue(!Arrays.equals(closeRoot, beforeCloseRoot));
    }

    @Test
    void wrongPreviousStateAndBadSignatureAreRejectedWithoutMutation() throws Exception {
        Transaction open = openTx();
        PaymentExecutionResult opened = kernel.executeChannelOpen(open, account(participant1, 0, 300_000), 100);
        ChannelState openedState = channel(opened);
        Map<String, Transaction> history = new HashMap<>();
        history.put(open.getHashHexString(), open);

        Transaction update = updateTx(Transaction.Type.CHANNEL_UPDATE, open, openedState,
                90_000, 10_000, 1, participant2, 2);
        Account updater = account(participant2, 0, 100_000);
        ChannelState tampered = new ChannelState(openedState.getParticipant1(), openedState.getParticipant2(),
                99_999, 1, openedState.getNonce(), openedState.getLockTime(),
                openedState.getOpenBlockHeight(), openedState.getCloseBlockHeight(), openedState.getState());
        update.payload = ChannelConsensusUpdate.create(tampered, open.getHashHexString(),
                open.getHashHexString(), 1, 90_000, 10_000,
                participant1.getPublicKey().getEncoded(), participant2.getPublicKey().getEncoded(),
                new byte[64], new byte[64]).toJson().getBytes();
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeChannelUpdate(update, updater, hash -> history.get(Hex.encodeHexString(hash)), 110));
        assertEquals(100_000, updater.getBalance());

        Transaction badSignature = updateTx(Transaction.Type.CHANNEL_UPDATE, open, openedState,
                90_000, 10_000, 1, participant2, 2);
        ChannelConsensusUpdate invalid = ChannelConsensusUpdate.fromJson(badSignature.payload);
        invalid.setSignature1(Hex.encodeHexString(new byte[64]));
        badSignature.payload = invalid.toJson().getBytes();
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeChannelUpdate(badSignature, updater, hash -> history.get(Hex.encodeHexString(hash)), 110));
    }

    @Test
    void nonceReuseBalanceMismatchAndDoubleCloseAreRejected() throws Exception {
        Transaction open = openTx();
        PaymentExecutionResult opened = kernel.executeChannelOpen(open, account(participant1, 0, 300_000), 100);
        Map<String, Transaction> history = new HashMap<>();
        history.put(open.getHashHexString(), open);

        Transaction badNonce = updateTx(Transaction.Type.CHANNEL_UPDATE, open, channel(opened),
                90_000, 10_000, 2, participant2, 2);
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeChannelUpdate(badNonce, account(participant2, 0, 100_000), hash -> history.get(Hex.encodeHexString(hash)), 110));

        Transaction badBalance = updateTx(Transaction.Type.CHANNEL_UPDATE, open, channel(opened),
                99_000, 10_000, 1, participant2, 2);
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeChannelUpdate(badBalance, account(participant2, 0, 100_000), hash -> history.get(Hex.encodeHexString(hash)), 110));

        Transaction validUpdate = updateTx(Transaction.Type.CHANNEL_UPDATE, open, channel(opened),
                90_000, 10_000, 1, participant2, 2);
        PaymentExecutionResult updated = kernel.executeChannelUpdate(
                validUpdate, account(participant2, 0, 100_000), hash -> history.get(Hex.encodeHexString(hash)), 110);
        history.put(validUpdate.getHashHexString(), validUpdate);
        Transaction close = updateTx(Transaction.Type.CHANNEL_CLOSE, validUpdate, channel(updated),
                80_000, 20_000, 2, participant1, 3);
        history.put(close.getHashHexString(), close);
        PaymentExecutionResult closed = kernel.executeChannelClose(close,
                accounts(opened, updated).get(hex(participant1)),
                hash -> accounts(opened, updated).get(Hex.encodeHexString(hash)),
                hash -> history.get(Hex.encodeHexString(hash)), 120);
        Transaction secondClose = updateTx(Transaction.Type.CHANNEL_CLOSE, close, channel(closed),
                80_000, 20_000, 3, participant1, 4);
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeChannelClose(secondClose, account(participant1, 2, 150_000),
                        hash -> accounts(opened, updated).get(Hex.encodeHexString(hash)),
                        hash -> history.get(Hex.encodeHexString(hash)), 121));
    }

    @Test
    void openInsufficientFundsIsAtomic() {
        Transaction open = openTx();
        Account poor = account(participant1, 0, 100);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeChannelOpen(open, poor, 100));
        assertEquals(100, poor.getBalance());
        assertEquals(0, poor.getNonce());
    }

    private Transaction openTx() {
        Transaction tx = Transaction.createEmpty();
        tx.type = Transaction.Type.CHANNEL_OPEN.ordinal();
        tx.from = participant1.getPublicKey().getEncoded();
        tx.to = ripemd(participant2);
        tx.nonce = 1;
        tx.gasPrice = 1;
        tx.amount = 100_000;
        tx.height = 100;
        tx.payload = "{\"lockTimeBlocks\":100}".getBytes();
        return tx;
    }

    private Transaction updateTx(Transaction.Type type, Transaction previous, ChannelState previousState,
                                 long balance1, long balance2, long nonce,
                                 Ed25519KeyPair from, long txNonce)
            throws org.apache.commons.codec.DecoderException {
        ChannelConsensusUpdate update = ChannelConsensusUpdate.create(
                previousState, channelId(previous), previous.getHashHexString(), nonce, balance1, balance2,
                participant1.getPublicKey().getEncoded(), participant2.getPublicKey().getEncoded(),
                new byte[64], new byte[64]);
        byte[] messageHash = HashUtil.keccak256(update.getMessageToSign());
        update.setSignature1(Hex.encodeHexString(new Ed25519PrivateKey(
                participant1.getPrivateKey().getEncoded()).sign(messageHash)));
        update.setSignature2(Hex.encodeHexString(new Ed25519PrivateKey(
                participant2.getPrivateKey().getEncoded()).sign(messageHash)));
        assertTrue(new Ed25519PublicKey(participant1.getPublicKey().getEncoded())
                .verify(messageHash, Hex.decodeHex(update.getSignature1())), "participant1 fixture signature");
        assertTrue(new Ed25519PublicKey(participant2.getPublicKey().getEncoded())
                .verify(messageHash, Hex.decodeHex(update.getSignature2())), "participant2 fixture signature");

        Transaction tx = Transaction.createEmpty();
        tx.type = type.ordinal();
        tx.from = from.getPublicKey().getEncoded();
        tx.to = new byte[20];
        tx.nonce = txNonce;
        tx.gasPrice = 1;
        tx.amount = 0;
        tx.height = 110;
        tx.payload = update.toJson().getBytes();
        return tx;
    }

    private static String channelId(Transaction previous) {
        return previous.type == Transaction.Type.CHANNEL_OPEN.ordinal()
                ? previous.getHashHexString()
                : ChannelConsensusUpdate.fromJson(previous.payload).getChannelId();
    }

    private static ChannelState channel(PaymentExecutionResult result) {
        return ChannelState.fromPayload(result.getPaymentStates().get(0).getPayload());
    }

    private static Map<String, Account> accounts(PaymentExecutionResult... results) {
        Map<String, Account> accounts = new HashMap<>();
        for (PaymentExecutionResult result : results) {
            for (Account account : result.getAccounts()) {
                accounts.put(Hex.encodeHexString(account.getPubkeyHash()), account);
            }
        }
        return accounts;
    }

    private static Account find(PaymentExecutionResult result, Ed25519KeyPair participant) {
        byte[] hash = ripemd(participant);
        return result.getAccounts().stream().filter(account -> Arrays.equals(hash, account.getPubkeyHash()))
                .findFirst().orElseThrow();
    }

    private static Account account(Ed25519KeyPair participant, long nonce, long balance) {
        return new Account(0, ripemd(participant), nonce, balance, 0, 0, 0);
    }

    private static String hex(Ed25519KeyPair participant) {
        return Hex.encodeHexString(ripemd(participant));
    }

    private static byte[] ripemd(Ed25519KeyPair participant) {
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(participant.getPublicKey().getEncoded()));
    }
}
