package org.nexus.core.payment;

import org.apache.commons.codec.binary.Hex;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.crypto.HashUtil;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.crypto.ed25519.Ed25519PrivateKey;
import org.nexus.crypto.ed25519.Ed25519PublicKey;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;

import java.util.HashMap;
import java.util.Map;

/** Shared valid channel fixtures; no static keys or mutable channel state. */
public final class ChannelTestSupport {

    private ChannelTestSupport() {
    }

    public static Transaction openTx(Ed25519KeyPair participant1, Ed25519KeyPair participant2) {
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

    public static Transaction updateTx(Transaction.Type type, Transaction previous, ChannelState previousState,
            long balance1, long balance2, long nonce, Ed25519KeyPair from, long txNonce,
            Ed25519KeyPair participant1, Ed25519KeyPair participant2)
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
        assert new Ed25519PublicKey(participant1.getPublicKey().getEncoded())
                .verify(messageHash, Hex.decodeHex(update.getSignature1()));
        assert new Ed25519PublicKey(participant2.getPublicKey().getEncoded())
                .verify(messageHash, Hex.decodeHex(update.getSignature2()));

        Transaction tx = Transaction.createEmpty();
        tx.type = type.ordinal();
        tx.from = from.getPublicKey().getEncoded();
        tx.to = ChannelExecutionKernel.channelKey(channelId(previous));
        tx.nonce = txNonce;
        tx.gasPrice = 1;
        tx.amount = 0;
        tx.height = 0;
        tx.payload = update.toJson().getBytes();
        return tx;
    }

    public static String channelId(Transaction previous) {
        return previous.type == Transaction.Type.CHANNEL_OPEN.ordinal()
                ? previous.getHashHexString()
                : ChannelConsensusUpdate.fromJson(previous.payload).getChannelId();
    }

    public static ChannelState channel(PaymentExecutionResult result) {
        return ChannelState.fromPayload(result.getPaymentStates().get(0).getPayload());
    }

    public static String tipKey(Transaction transaction) {
        return Hex.encodeHexString(transaction.to);
    }

    public static ChannelExecutionKernel.ChannelTipLookup tipLookup(
            Map<String, Transaction> tips) {
        return channelKey -> tips.get(Hex.encodeHexString(channelKey));
    }

    public static Map<String, Account> accounts(PaymentExecutionResult... results) {
        Map<String, Account> accounts = new HashMap<>();
        for (PaymentExecutionResult result : results) {
            for (Account account : result.getAccounts()) {
                accounts.put(Hex.encodeHexString(account.getPubkeyHash()), account);
            }
        }
        return accounts;
    }

    public static Account account(Ed25519KeyPair participant, long nonce, long balance) {
        return new Account(0, ripemd(participant), nonce, balance, 0, 0, 0);
    }

    public static Account find(PaymentExecutionResult result, Ed25519KeyPair participant) {
        byte[] hash = ripemd(participant);
        return result.getAccounts().stream().filter(account -> java.util.Arrays.equals(
                hash, account.getPubkeyHash())).findFirst().orElseThrow();
    }

    public static String hex(Ed25519KeyPair participant) {
        return Hex.encodeHexString(ripemd(participant));
    }

    public static byte[] ripemd(Ed25519KeyPair participant) {
        return ripemd(participant.getPublicKey().getEncoded());
    }

    public static byte[] ripemd(byte[] publicKey) {
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(publicKey));
    }
}
