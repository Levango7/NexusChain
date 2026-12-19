package org.nexus.core.payment;

import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.nexus.command.TransactionCheck;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** Deterministic collateral-position execution with current-tip and previous-state proofs. */
@Component
public class StableCoinExecutionKernel {

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern POSITION_ID = Pattern.compile("pos-[0-9a-f]{64}");
    private static final byte[] ZERO_HASH = new byte[20];

    @FunctionalInterface
    public interface PositionTipLookup {
        Transaction get(byte[] publicKey, byte[] positionKey);
    }

    public PaymentExecutionResult executeMint(Transaction tx, Account sender,
            ChannelExecutionKernel.TransactionLookup transactionLookup,
            PositionTipLookup positionTipLookup, long blockHeight) {
        StableCoinConsensusOperation operation = requireTransaction(
                tx, sender, Transaction.Type.MINT_STABLECOIN, blockHeight);
        byte[] owner = requireSenderOwner(tx, sender);
        long collateral = operation.getCollateral();
        long fee = tx.getFeeExact();
        long required = Math.addExact(collateral, fee);

        String positionId;
        StablePositionState next;
        if (operation.hasPrevious()) {
            ResolvedPosition previous = resolveLinked(
                    tx, owner, operation, transactionLookup, positionTipLookup);
            positionId = previous.positionId();
            next = previous.state().withMint(collateral, tx.amount, blockHeight);
        } else {
            positionId = positionId(tx.getHashHexString());
            next = StablePositionState.open(owner, collateral, tx.amount, blockHeight);
        }

        Account changedSender = sender.copy();
        if (changedSender.getBalance() < required) {
            throw new IllegalArgumentException("insufficient balance for stablecoin collateral and fee");
        }
        changedSender.setBalance(Math.subtractExact(changedSender.getBalance(), required));
        changedSender.setNonce(tx.nonce);
        changedSender.setBlockHeight(blockHeight);
        return result(changedSender, positionId, next, fee);
    }

    public PaymentExecutionResult executeRedeem(Transaction tx, Account sender,
            ChannelExecutionKernel.TransactionLookup transactionLookup,
            PositionTipLookup positionTipLookup, long blockHeight) {
        StableCoinConsensusOperation operation = requireTransaction(
                tx, sender, Transaction.Type.REDEEM_STABLECOIN, blockHeight);
        if (!operation.hasPrevious()) {
            throw new IllegalArgumentException("redeem requires a linked position");
        }
        byte[] owner = requireSenderOwner(tx, sender);
        ResolvedPosition previous = resolveLinked(
                tx, owner, operation, transactionLookup, positionTipLookup);
        StablePositionState.Redemption redemption = previous.state().withRedeem(tx.amount, blockHeight);

        long fee = tx.getFeeExact();
        Account changedSender = sender.copy();
        if (changedSender.getBalance() < fee) {
            throw new IllegalArgumentException("insufficient balance for stablecoin redeem fee");
        }
        changedSender.setBalance(Math.subtractExact(changedSender.getBalance(), fee));
        changedSender.setBalance(Math.addExact(changedSender.getBalance(), redemption.returnedCollateral()));
        changedSender.setNonce(tx.nonce);
        changedSender.setBlockHeight(blockHeight);
        return result(changedSender, previous.positionId(), redemption.state(), fee);
    }

    public static String positionId(String initialMintTxHash) {
        if (initialMintTxHash == null || !HASH.matcher(initialMintTxHash).matches()) {
            throw new IllegalArgumentException("initial mint transaction hash must be canonical");
        }
        return "pos-" + initialMintTxHash;
    }

    /** Index key for linked operations; the full position id remains authenticated by the payload. */
    public static byte[] positionKey(String positionId) {
        if (positionId == null || !POSITION_ID.matcher(positionId).matches()) {
            throw new IllegalArgumentException("stablecoin positionId must be canonical");
        }
        try {
            return Arrays.copyOf(Hex.decodeHex(positionId.substring(4).toCharArray()), 20);
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid stablecoin positionId", e);
        }
    }

    public static String positionTipKey(byte[] publicKey, byte[] positionKey) {
        if (publicKey == null || publicKey.length != 32
                || positionKey == null || positionKey.length != 20) {
            throw new IllegalArgumentException("invalid stablecoin position tip key");
        }
        return Hex.encodeHexString(publicKey) + ":" + Hex.encodeHexString(positionKey);
    }

    private static PaymentExecutionResult result(Account changedSender, String positionId,
            StablePositionState state, long fee) {
        return new PaymentExecutionResult(
                new ArrayList<>(List.of(changedSender)),
                List.of(new PaymentStateEntry(
                        PaymentStateEntry.Kind.POSITION, positionId, state.toPayload())), fee);
    }

    private static ResolvedPosition resolveLinked(Transaction tx, byte[] owner,
            StableCoinConsensusOperation operation,
            ChannelExecutionKernel.TransactionLookup transactionLookup,
            PositionTipLookup positionTipLookup) {
        if (transactionLookup == null || positionTipLookup == null) {
            throw new IllegalArgumentException("stablecoin transaction and position tip lookups are required");
        }
        Transaction previousTransaction = transactionLookup.get(operation.previousTxHashBytes());
        if (previousTransaction == null
                || !operation.getPreviousTxHash().equals(previousTransaction.getHashHexString())) {
            throw new IllegalArgumentException("previous stablecoin transaction is missing or mismatched");
        }
        ResolvedPosition previous = resolveAfter(operation.getPositionId(), previousTransaction);
        if (!Arrays.equals(owner, previous.state().getOwner())) {
            throw new IllegalArgumentException("stablecoin sender is not the position owner");
        }
        if (!Arrays.equals(operation.previousState().toPayload(), previous.state().toPayload())) {
            throw new IllegalArgumentException("previous stablecoin state does not match chain proof");
        }
        requireCurrentTip(tx, operation, previousTransaction, positionTipLookup);
        if (tx.height < previous.state().getLastUpdateBlock()) {
            throw new IllegalArgumentException("stablecoin transition height precedes previous state");
        }
        return previous;
    }

    /** A historical proof is valid only while it is still the exact position tip on this fork. */
    private static void requireCurrentTip(Transaction tx, StableCoinConsensusOperation operation,
            Transaction previousTransaction, PositionTipLookup positionTipLookup) {
        Transaction latest = positionTipLookup.get(tx.from, positionKey(operation.getPositionId()));
        if (latest != null) {
            if (!operation.getPreviousTxHash().equals(latest.getHashHexString())) {
                throw new IllegalArgumentException("stablecoin previous state is stale and already consumed");
            }
            return;
        }
        StableCoinConsensusOperation previous = StableCoinConsensusOperation.fromJson(previousTransaction.payload);
        if (previous.hasPrevious()
                || !operation.getPositionId().equals(positionId(previousTransaction.getHashHexString()))) {
            throw new IllegalArgumentException("stablecoin position tip is missing or not the initial mint");
        }
    }

    private static ResolvedPosition resolveAfter(String expectedPositionId,
            Transaction previousTransaction) {
        if (previousTransaction.type != Transaction.Type.MINT_STABLECOIN.ordinal()
                && previousTransaction.type != Transaction.Type.REDEEM_STABLECOIN.ordinal()) {
            throw new IllegalArgumentException("previous transaction is not a stablecoin transition");
        }
        requireEnvelope(previousTransaction);
        StableCoinConsensusOperation previous = StableCoinConsensusOperation.fromJson(
                previousTransaction.payload);
        StableCoinConsensusOperation.OperationType expectedOperation =
                previousTransaction.type == Transaction.Type.MINT_STABLECOIN.ordinal()
                        ? StableCoinConsensusOperation.OperationType.MINT
                        : StableCoinConsensusOperation.OperationType.REDEEM;
        if (previous.getOperationType() != expectedOperation) {
            throw new IllegalArgumentException("stablecoin payload does not match transaction type");
        }
        requireRecipient(previousTransaction, previous);
        byte[] owner = ownerOf(previousTransaction);
        String positionId;
        StablePositionState after;
        if (previous.getOperationType() == StableCoinConsensusOperation.OperationType.MINT) {
            if (previous.hasPrevious()) {
                requireLinkedPosition(expectedPositionId, previous);
                StablePositionState before = previous.previousState();
                requireOwner(owner, before);
                after = before.withMint(previous.getCollateral(), previousTransaction.amount,
                        previousTransaction.height);
                positionId = previous.getPositionId();
            } else {
                positionId = positionId(previousTransaction.getHashHexString());
                after = StablePositionState.open(owner, previous.getCollateral(),
                        previousTransaction.amount, previousTransaction.height);
            }
        } else {
            requireLinkedPosition(expectedPositionId, previous);
            StablePositionState before = previous.previousState();
            requireOwner(owner, before);
            after = before.withRedeem(previousTransaction.amount, previousTransaction.height).state();
            positionId = previous.getPositionId();
        }
        if (!expectedPositionId.equals(positionId)) {
            throw new IllegalArgumentException("positionId does not match the stablecoin chain proof");
        }
        return new ResolvedPosition(positionId, after);
    }

    private static void requireLinkedPosition(String expectedPositionId,
            StableCoinConsensusOperation operation) {
        if (!operation.hasPrevious() || !expectedPositionId.equals(operation.getPositionId())) {
            throw new IllegalArgumentException("stablecoin position chain is inconsistent");
        }
    }

    private static StableCoinConsensusOperation requireTransaction(Transaction tx, Account sender,
            Transaction.Type expectedType, long blockHeight) {
        if (tx == null || sender == null) {
            throw new IllegalArgumentException("stablecoin transaction and sender are required");
        }
        if (tx.type != expectedType.ordinal()) {
            throw new IllegalArgumentException("unexpected stablecoin transaction type");
        }
        if (blockHeight < 0 || (tx.height != 0 && tx.height != blockHeight)) {
            throw new IllegalArgumentException("stablecoin transaction height conflicts with execution height");
        }
        // RPC/P2P encodings do not carry height; pin the authoritative block height before
        // creating state so a later resolveAfter observes exactly the same transition.
        tx.height = blockHeight;
        requireEnvelope(tx);
        requireNonce(tx, sender);
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.fromJson(tx.payload);
        StableCoinConsensusOperation.OperationType expectedOperation =
                expectedType == Transaction.Type.MINT_STABLECOIN
                        ? StableCoinConsensusOperation.OperationType.MINT
                        : StableCoinConsensusOperation.OperationType.REDEEM;
        if (operation.getOperationType() != expectedOperation) {
            throw new IllegalArgumentException("stablecoin payload does not match transaction type");
        }
        requireRecipient(tx, operation);
        return operation;
    }

    private static void requireEnvelope(Transaction tx) {
        if (tx.amount <= 0) {
            throw new IllegalArgumentException("stablecoin mint/redeem amount must be positive");
        }
        if (tx.to == null || tx.to.length != 20) {
            throw new IllegalArgumentException("stablecoin transaction recipient must be 20 bytes");
        }
        if (tx.getFeeExact() < 0) {
            throw new IllegalArgumentException("stablecoin fee must be non-negative");
        }
        ownerOf(tx);
    }

    private static void requireRecipient(Transaction tx, StableCoinConsensusOperation operation) {
        byte[] expected = operation.hasPrevious() ? positionKey(operation.getPositionId()) : ZERO_HASH;
        if (!Arrays.equals(tx.to, expected)) {
            throw new IllegalArgumentException(operation.hasPrevious()
                    ? "linked stablecoin transaction must address its position key"
                    : "initial stablecoin mint recipient must be zero");
        }
    }

    private static byte[] requireSenderOwner(Transaction tx, Account sender) {
        byte[] owner = ownerOf(tx);
        if (!Arrays.equals(owner, sender.getPubkeyHash())) {
            throw new IllegalArgumentException("sender account does not match transaction public key");
        }
        return owner;
    }

    private static void requireOwner(byte[] owner, StablePositionState state) {
        if (!Arrays.equals(owner, state.getOwner())) {
            throw new IllegalArgumentException("stablecoin position owner changed across transitions");
        }
    }

    private static byte[] ownerOf(Transaction tx) {
        if (tx.from == null || tx.from.length != 32) {
            throw new IllegalArgumentException("stablecoin sender must be a 32-byte public key");
        }
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from));
    }

    private static void requireNonce(Transaction tx, Account account) {
        if (tx.nonce <= account.getNonce() || tx.nonce > TransactionCheck.MAX_TX_NONCE) {
            throw new IllegalArgumentException("stablecoin transaction nonce is out of range");
        }
    }

    private record ResolvedPosition(String positionId, StablePositionState state) {
    }
}
