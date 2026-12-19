package org.nexus.core.payment;

import org.apache.commons.codec.binary.Hex;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;

/** Shared stablecoin fixtures; every test generates its own keys and linked state. */
public final class StableCoinTestSupport {

    private StableCoinTestSupport() {
    }

    public static Transaction initialMintTx(Ed25519KeyPair owner, long nonce,
            long collateral, long minted, long height) {
        Transaction tx = baseTx(Transaction.Type.MINT_STABLECOIN, owner, nonce, minted, height);
        tx.payload = StableCoinConsensusOperation.initialMint(collateral)
                .toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return tx;
    }

    public static Transaction linkedTx(Transaction.Type type, Transaction previous,
            StablePositionState previousState, long amount, long collateral,
            Ed25519KeyPair owner, long nonce, long height) {
        if (type != Transaction.Type.MINT_STABLECOIN && type != Transaction.Type.REDEEM_STABLECOIN) {
            throw new IllegalArgumentException("unsupported stablecoin fixture type");
        }
        String positionId = positionId(previous);
        StableCoinConsensusOperation operation = type == Transaction.Type.MINT_STABLECOIN
                ? StableCoinConsensusOperation.mint(positionId, previous.getHashHexString(),
                        previousState, collateral)
                : StableCoinConsensusOperation.redeem(positionId, previous.getHashHexString(),
                        previousState);
        Transaction tx = baseTx(type, owner, nonce, amount, height);
        tx.to = StableCoinExecutionKernel.positionKey(positionId);
        tx.payload = operation.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return tx;
    }

    private static Transaction baseTx(Transaction.Type type, Ed25519KeyPair owner,
            long nonce, long amount, long height) {
        Transaction tx = Transaction.createEmpty();
        tx.type = type.ordinal();
        tx.from = owner.getPublicKey().getEncoded();
        tx.to = new byte[20];
        tx.nonce = nonce;
        tx.gasPrice = 1;
        tx.amount = amount;
        tx.height = height;
        return tx;
    }

    public static String positionId(Transaction transaction) {
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.fromJson(transaction.payload);
        return operation.hasPrevious() ? operation.getPositionId()
                : StableCoinExecutionKernel.positionId(transaction.getHashHexString());
    }

    public static StablePositionState stateAfter(Transaction transaction) {
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.fromJson(transaction.payload);
        if (operation.getOperationType() == StableCoinConsensusOperation.OperationType.MINT) {
            if (operation.hasPrevious()) {
                return operation.previousState().withMint(
                        operation.getCollateral(), transaction.amount, transaction.height);
            }
            return StablePositionState.open(ripemd(transaction.from),
                    operation.getCollateral(), transaction.amount, transaction.height);
        }
        return operation.previousState().withRedeem(transaction.amount, transaction.height).state();
    }

    public static StablePositionState state(PaymentExecutionResult result) {
        return StablePositionState.fromPayload(result.getPaymentStates().get(0).getPayload());
    }

    public static String tipKey(Transaction transaction) {
        return StableCoinExecutionKernel.positionTipKey(transaction.from, transaction.to);
    }

    public static StableCoinExecutionKernel.PositionTipLookup tipLookup(
            java.util.Map<String, Transaction> tips) {
        return (publicKey, positionKey) -> tips.get(
                StableCoinExecutionKernel.positionTipKey(publicKey, positionKey));
    }

    public static Account account(Ed25519KeyPair owner, long nonce, long balance) {
        return new Account(0, ripemd(owner), nonce, balance, 0, 0, 0);
    }

    public static String hex(Ed25519KeyPair owner) {
        return Hex.encodeHexString(ripemd(owner));
    }

    public static byte[] ripemd(Ed25519KeyPair owner) {
        return ripemd(owner.getPublicKey().getEncoded());
    }

    public static byte[] ripemd(byte[] publicKey) {
        return RipemdUtility.ripemd160(SHA3Utility.keccak256(publicKey));
    }
}
