package org.nexus.core.payment;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.nexus.command.TransactionCheck;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.keystore.util.JsonUtils;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Deterministic cooperative CHANNEL execution with linked previous-state proofs. */
@Component
public class ChannelExecutionKernel {

    @FunctionalInterface
    public interface TransactionLookup {
        Transaction get(byte[] txHash);
    }

    public PaymentExecutionResult executeChannelOpen(
            Transaction tx, Account sender, long blockHeight) {
        if (tx == null || sender == null) {
            throw new IllegalArgumentException("channel open transaction and sender are required");
        }
        if (tx.type != Transaction.Type.CHANNEL_OPEN.ordinal()) {
            throw new IllegalArgumentException("transaction is not CHANNEL_OPEN");
        }
        if (tx.amount <= 0) {
            throw new IllegalArgumentException("channel open amount must be positive");
        }
        if (tx.to == null || tx.to.length != 20) {
            throw new IllegalArgumentException("channel counterparty must be a 20-byte hash");
        }
        requireNonce(tx, sender);
        long fee = tx.getFeeExact();
        long required = Math.addExact(tx.amount, fee);
        Account changedSender = sender.copy();
        if (changedSender.getBalance() < required) {
            throw new IllegalArgumentException("insufficient balance for channel open and fee");
        }
        changedSender.setBalance(Math.subtractExact(changedSender.getBalance(), required));
        changedSender.setNonce(tx.nonce);
        changedSender.setBlockHeight(blockHeight);

        ChannelState channel = stateFromOpen(tx);
        return new PaymentExecutionResult(
                new ArrayList<>(List.of(changedSender)),
                List.of(new PaymentStateEntry(PaymentStateEntry.Kind.CHANNEL,
                        tx.getHashHexString(), channel.toPayload())), fee);
    }

    public PaymentExecutionResult executeChannelUpdate(
            Transaction tx, Account feePayer, TransactionLookup lookup, long blockHeight) {
        ResolvedChannel previous = resolveLinkedUpdate(tx, feePayer, lookup);
        ChannelConsensusUpdate update = parseUpdate(tx);
        ChannelState next = previous.state.withUpdate(
                update.getBalance1(), update.getBalance2(), update.getNonce());
        Account changedPayer = debitFee(tx, feePayer, blockHeight);
        return new PaymentExecutionResult(
                new ArrayList<>(List.of(changedPayer)),
                List.of(new PaymentStateEntry(PaymentStateEntry.Kind.CHANNEL,
                        previous.channelId(), next.toPayload())), tx.getFeeExact());
    }

    public PaymentExecutionResult executeChannelClose(
            Transaction tx, Account feePayer, Function<byte[], Account> accountLookup,
            TransactionLookup transactionLookup, long blockHeight) {
        if (accountLookup == null) {
            throw new IllegalArgumentException("account lookup is required");
        }
        ResolvedChannel previous = resolveLinkedUpdate(tx, feePayer, transactionLookup);
        ChannelConsensusUpdate update = parseUpdate(tx);
        ChannelState next = previous.state.withUpdate(
                update.getBalance1(), update.getBalance2(), update.getNonce()).withClose(blockHeight);

        Map<String, Account> changed = new HashMap<>();
        changed.put(Hex.encodeHexString(feePayer.getPubkeyHash()), debitFee(tx, feePayer, blockHeight));
        credit(changed, previous.state.getParticipant1(), update.getBalance1(), accountLookup, blockHeight);
        credit(changed, previous.state.getParticipant2(), update.getBalance2(), accountLookup, blockHeight);
        return new PaymentExecutionResult(
                new ArrayList<>(changed.values()),
                List.of(new PaymentStateEntry(PaymentStateEntry.Kind.CHANNEL,
                        previous.channelId(), next.toPayload())), tx.getFeeExact());
    }

    private ResolvedChannel resolveLinkedUpdate(
            Transaction tx, Account feePayer, TransactionLookup lookup) {
        if (tx == null || feePayer == null || lookup == null) {
            throw new IllegalArgumentException("channel transaction, fee payer, and lookup are required");
        }
        if (tx.type != Transaction.Type.CHANNEL_UPDATE.ordinal()
                && tx.type != Transaction.Type.CHANNEL_CLOSE.ordinal()) {
            throw new IllegalArgumentException("transaction is not CHANNEL_UPDATE or CHANNEL_CLOSE");
        }
        if (tx.amount != 0 || tx.to == null || tx.to.length != 20
                || !Arrays.equals(tx.to, new byte[20])) {
            throw new IllegalArgumentException("channel update/close amount and to must be zero");
        }
        requireNonce(tx, feePayer);
        ChannelConsensusUpdate update = parseUpdate(tx);
        Transaction previousTransaction = lookup.get(decodeHash(update.getPreviousTxHash()));
        if (previousTransaction == null) {
            throw new IllegalArgumentException("previous channel transaction is missing");
        }
        ResolvedChannel previous = resolveAfter(update, previousTransaction);
        if (!Arrays.equals(update.previousState().toPayload(), previous.state.toPayload())) {
            throw new IllegalArgumentException("previous channel state does not match chain proof");
        }
        if (!update.getChannelId().equals(previous.channelId())) {
            throw new IllegalArgumentException("channelId does not match open transaction");
        }
        if (!previous.state.isParticipant(feePayer.getPubkeyHash())) {
            throw new IllegalArgumentException("fee payer is not a channel participant");
        }
        if (!Arrays.equals(previous.state.getParticipant1(), ripemd(update.publicKey1Bytes()))
                || !Arrays.equals(previous.state.getParticipant2(), ripemd(update.publicKey2Bytes()))) {
            throw new IllegalArgumentException("channel public keys do not match participants");
        }
        update.verifySignatures();
        return previous;
    }

    private static ResolvedChannel resolveAfter(
            ChannelConsensusUpdate update, Transaction previousTransaction) {
        if (previousTransaction.type == Transaction.Type.CHANNEL_OPEN.ordinal()) {
            return new ResolvedChannel(previousTransaction.getHashHexString(),
                    stateFromOpen(previousTransaction));
        }
        if (previousTransaction.type == Transaction.Type.CHANNEL_CLOSE.ordinal()) {
            throw new IllegalArgumentException("channel is already closed");
        }
        if (previousTransaction.type != Transaction.Type.CHANNEL_UPDATE.ordinal()) {
            throw new IllegalArgumentException("previous transaction is not a channel state transition");
        }
        ChannelConsensusUpdate previous = parseUpdate(previousTransaction);
        ChannelState before = previous.previousState();
        previous.verifySignatures();
        ChannelState after = before.withUpdate(
                previous.getBalance1(), previous.getBalance2(), previous.getNonce());
        if (!update.getChannelId().equals(previous.getChannelId())) {
            throw new IllegalArgumentException("channelId does not match previous update");
        }
        return new ResolvedChannel(previous.getChannelId(), after);
    }

    private static ChannelState stateFromOpen(Transaction tx) {
        if (tx.from == null || tx.from.length != 32) {
            throw new IllegalArgumentException("channel opener must be a 32-byte public key");
        }
        long lockTime = readLockTime(tx.payload);
        return new ChannelState(ripemd(tx.from), tx.to, tx.amount, 0, 0, lockTime,
                tx.height, 0, ChannelState.State.OPEN);
    }

    private static long readLockTime(byte[] payload) {
        try {
            JsonNode root = JsonUtils.readTree(new String(payload, StandardCharsets.UTF_8));
            long lockTime = root.path("lockTimeBlocks").asLong(-1);
            if (lockTime < 0) {
                throw new IllegalArgumentException("lockTimeBlocks must be non-negative");
            }
            return lockTime;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid channel open payload", e);
        }
    }

    private static ChannelConsensusUpdate parseUpdate(Transaction tx) {
        return ChannelConsensusUpdate.fromJson(tx.payload);
    }

    private static Account debitFee(Transaction tx, Account feePayer, long blockHeight) {
        long fee = tx.getFeeExact();
        Account changed = feePayer.copy();
        if (changed.getBalance() < fee) {
            throw new IllegalArgumentException("insufficient balance for channel fee");
        }
        changed.setBalance(Math.subtractExact(changed.getBalance(), fee));
        changed.setNonce(tx.nonce);
        changed.setBlockHeight(blockHeight);
        return changed;
    }

    private static void credit(Map<String, Account> changed, byte[] hash, long amount,
            Function<byte[], Account> lookup, long blockHeight) {
        String key = Hex.encodeHexString(hash);
        Account account = changed.computeIfAbsent(key, ignored -> {
            Account current = lookup.apply(hash);
            return current == null ? new Account(blockHeight, hash, 0, 0, 0, 0, 0) : current.copy();
        });
        account.setBalance(Math.addExact(account.getBalance(), amount));
        account.setBlockHeight(blockHeight);
    }

    private static void requireNonce(Transaction tx, Account account) {
        if (tx.nonce <= account.getNonce() || tx.nonce > TransactionCheck.MAX_TX_NONCE) {
            throw new IllegalArgumentException("channel transaction nonce is out of range");
        }
    }

    private static byte[] decodeHash(String hash) {
        try {
            byte[] decoded = Hex.decodeHex(hash.toCharArray());
            if (decoded.length != 32) {
                throw new IllegalArgumentException("previousTxHash must contain 32 bytes");
            }
            return decoded;
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid previousTxHash", e);
        }
    }

    private static byte[] ripemd(byte[] publicKey) {
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(publicKey));
    }

    private record ResolvedChannel(String channelId, ChannelState state) {
    }
}
