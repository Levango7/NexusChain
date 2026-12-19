package org.nexus.core.payment;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StableCoinExecutionKernelTest {

    private final StableCoinExecutionKernel kernel = new StableCoinExecutionKernel();
    private final Ed25519KeyPair owner = Ed25519.generateKeyPair();
    private final Ed25519KeyPair other = Ed25519.generateKeyPair();

    @Test
    void mintMintRedeemLifecycleConservesFundsAndProducesCanonicalPosition() {
        Chain chain = new Chain();
        Transaction firstMint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Account initial = StableCoinTestSupport.account(owner, 0, 900_000);
        PaymentExecutionResult opened = kernel.executeMint(
                firstMint, initial, chain.transactions(), chain.tips(), 100);
        chain.addInitial(firstMint);
        assertEquals(500_000, opened.getAccounts().get(0).getBalance());
        assertEquals(900_000, initial.getBalance(), "input account must not be mutated");
        assertEquals(100_000, opened.getExecutedFee());
        StablePositionState openedState = StableCoinTestSupport.state(opened);
        String positionId = StableCoinTestSupport.positionId(firstMint);
        assertEquals(positionId, opened.getPaymentStates().get(0).getId());
        assertEquals(PaymentStateEntry.Kind.POSITION, opened.getPaymentStates().get(0).getKind());

        Transaction secondMint = StableCoinTestSupport.linkedTx(Transaction.Type.MINT_STABLECOIN,
                firstMint, openedState, 50_000, 150_000, owner, 2, 110);
        PaymentExecutionResult minted = kernel.executeMint(secondMint,
                opened.getAccounts().get(0), chain.transactions(), chain.tips(), 110);
        chain.addLinked(secondMint);
        assertEquals(250_000, minted.getAccounts().get(0).getBalance());
        StablePositionState mintedState = StableCoinTestSupport.state(minted);
        assertEquals(450_000, mintedState.getCollateralAmount());
        assertEquals(150_000, mintedState.getMintedAmount());

        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                secondMint, mintedState, 75_000, 0, owner, 3, 120);
        PaymentExecutionResult redeemed = kernel.executeRedeem(redeem,
                minted.getAccounts().get(0), chain.transactions(), chain.tips(), 120);
        assertEquals(375_000, redeemed.getAccounts().get(0).getBalance());
        StablePositionState redeemedState = StableCoinTestSupport.state(redeemed);
        assertEquals(225_000, redeemedState.getCollateralAmount());
        assertEquals(75_000, redeemedState.getMintedAmount());
        assertEquals(positionId, redeemed.getPaymentStates().get(0).getId());
        assertEquals(600_000, redeemed.getAccounts().get(0).getBalance()
                + redeemedState.getCollateralAmount(), "only the three fees leave owner plus locked collateral");
    }

    @Test
    void fullRedeemClosesPositionAndClosedPositionCannotBeReused() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        PaymentExecutionResult opened = kernel.executeMint(mint,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100);
        chain.addInitial(mint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.state(opened), 100_000, 0, owner, 2, 110);
        PaymentExecutionResult closed = kernel.executeRedeem(
                redeem, opened.getAccounts().get(0), chain.transactions(), chain.tips(), 110);
        chain.addLinked(redeem);
        assertEquals(300_000, closed.getAccounts().get(0).getBalance());
        assertEquals(StablePositionState.State.CLOSED, StableCoinTestSupport.state(closed).getState());

        Transaction secondRedeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                redeem, StableCoinTestSupport.state(closed), 1, 0, owner, 3, 120);
        Account before = closed.getAccounts().get(0);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(
                secondRedeem, before, chain.transactions(), chain.tips(), 120));
        assertEquals(300_000, before.getBalance());

        Transaction newPosition = StableCoinTestSupport.initialMintTx(owner, 3, 150_000, 50_000, 120);
        PaymentExecutionResult reopened = kernel.executeMint(
                newPosition, before, chain.transactions(), chain.tips(), 120);
        assertFalse(StableCoinTestSupport.positionId(newPosition)
                .equals(StableCoinTestSupport.positionId(mint)));
        assertEquals(50_000, reopened.getAccounts().get(0).getBalance());
    }

    @Test
    void sameHealthyPreviousStateCannotBeRedeemedTwice() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        PaymentExecutionResult opened = kernel.executeMint(mint,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100);
        chain.addInitial(mint);
        StablePositionState healthy = StableCoinTestSupport.state(opened);
        Transaction firstRedeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, healthy, 100_000, 0, owner, 2, 110);
        PaymentExecutionResult closed = kernel.executeRedeem(firstRedeem,
                opened.getAccounts().get(0), chain.transactions(), chain.tips(), 110);
        chain.addLinked(firstRedeem);

        Transaction staleDoubleRedeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, healthy, 100_000, 0, owner, 3, 120);
        Account afterFirst = closed.getAccounts().get(0);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> kernel.executeRedeem(staleDoubleRedeem, afterFirst,
                        chain.transactions(), chain.tips(), 120));
        assertTrue(error.getMessage().contains("stale"), error.getMessage());
        assertEquals(300_000, afterFirst.getBalance(), "second redemption must not create collateral");
        assertEquals(2, afterFirst.getNonce());
    }

    @Test
    void replayProducesIdenticalV3Root() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        PaymentExecutionResult opened = kernel.executeMint(mint,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100);
        chain.addInitial(mint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.state(opened), 50_000, 0, owner, 2, 110);
        PaymentExecutionResult first = kernel.executeRedeem(redeem,
                opened.getAccounts().get(0), chain.transactions(), chain.tips(), 110);
        PaymentExecutionResult second = kernel.executeRedeem(redeem,
                opened.getAccounts().get(0), chain.transactions(), chain.tips(), 110);
        assertArrayEquals(StateCommitment.calculateV3(first.getAccounts(), first.getPaymentStates()),
                StateCommitment.calculateV3(second.getAccounts(), second.getPaymentStates()));
    }

    @Test
    void wrongPreviousStatePositionIdOrOwnerIsRejectedWithoutMutation() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        PaymentExecutionResult opened = kernel.executeMint(mint,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100);
        chain.addInitial(mint);
        StablePositionState openedState = StableCoinTestSupport.state(opened);
        Account sender = opened.getAccounts().get(0);

        StablePositionState tampered = openedState.withMint(150_000, 50_000, 105);
        Transaction wrongState = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, tampered, 50_000, 0, owner, 2, 110);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(
                wrongState, sender, chain.transactions(), chain.tips(), 110));
        assertEquals(100_000, sender.getBalance());

        Transaction otherMint = StableCoinTestSupport.initialMintTx(owner, 9, 300_000, 100_000, 100);
        StableCoinConsensusOperation wrongId = StableCoinConsensusOperation.redeem(
                StableCoinTestSupport.positionId(otherMint), mint.getHashHexString(), openedState);
        wrongState.payload = wrongId.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        wrongState.to = StableCoinExecutionKernel.positionKey(wrongId.getPositionId());
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(
                wrongState, sender, chain.transactions(), chain.tips(), 110));

        Transaction wrongOwner = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, openedState, 50_000, 0, other, 1, 110);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(wrongOwner,
                StableCoinTestSupport.account(other, 0, 100_000), chain.transactions(), chain.tips(), 110));
    }

    @Test
    void missingPreviousTransactionOrTipLookupIsRejected() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState state = StableCoinTestSupport.stateAfter(mint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, state, 50_000, 0, owner, 2, 110);
        Account sender = StableCoinTestSupport.account(owner, 1, 100_000);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(
                redeem, sender, chain.transactions(), chain.tips(), 110));
        chain.addInitial(mint);
        assertThrows(IllegalArgumentException.class,
                () -> kernel.executeRedeem(redeem, sender, chain.transactions(), null, 110));
    }

    @Test
    void insufficientFundsBadRatioAndSenderMismatchAreAtomic() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        Account poor = StableCoinTestSupport.account(owner, 0, 399_999);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(
                mint, poor, chain.transactions(), chain.tips(), 100));
        assertEquals(399_999, poor.getBalance());
        assertEquals(0, poor.getNonce());

        Transaction underCollateralized = StableCoinTestSupport.initialMintTx(
                owner, 1, 149_999, 100_000, 100);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(underCollateralized,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100));
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(mint,
                StableCoinTestSupport.account(other, 0, 500_000), chain.transactions(), chain.tips(), 100));
    }

    @Test
    void negativeFeeAndExecutionHeightMismatchAreRejectedBeforeAccounting() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        mint.gasPrice = -1;
        Account sender = StableCoinTestSupport.account(owner, 0, 500_000);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(
                mint, sender, chain.transactions(), chain.tips(), 100));
        assertEquals(500_000, sender.getBalance());

        mint.gasPrice = 1;
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(
                mint, sender, chain.transactions(), chain.tips(), 101));
        assertEquals(500_000, sender.getBalance());

        Transaction rpcDecoded = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 0);
        PaymentExecutionResult executed = kernel.executeMint(
                rpcDecoded, sender, chain.transactions(), chain.tips(), 100);
        assertEquals(100, rpcDecoded.height);
        assertEquals(100, StableCoinTestSupport.state(executed).getLastUpdateBlock());
    }

    @Test
    void negativeRedeemFeeCannotIncreaseBalance() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        PaymentExecutionResult opened = kernel.executeMint(mint,
                StableCoinTestSupport.account(owner, 0, 500_000), chain.transactions(), chain.tips(), 100);
        chain.addInitial(mint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, StableCoinTestSupport.state(opened), 50_000, 0, owner, 2, 110);
        redeem.gasPrice = -1;
        Account sender = opened.getAccounts().get(0);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(
                redeem, sender, chain.transactions(), chain.tips(), 110));
        assertEquals(100_000, sender.getBalance());
        assertEquals(1, sender.getNonce());
    }

    @Test
    void transactionAndPayloadTypeMismatchIsRejected() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState state = StableCoinTestSupport.stateAfter(mint);
        Transaction mismatched = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, state, 50_000, 0, owner, 2, 110);
        mismatched.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        assertThrows(IllegalArgumentException.class, () -> kernel.executeMint(mismatched,
                StableCoinTestSupport.account(owner, 1, 300_000), chain.transactions(), chain.tips(), 110));
    }

    @Test
    void previousTransactionPayloadTypeMismatchIsRejected() {
        Chain chain = new Chain();
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState state = StableCoinTestSupport.stateAfter(mint);
        Transaction redeem = StableCoinTestSupport.linkedTx(Transaction.Type.REDEEM_STABLECOIN,
                mint, state, 50_000, 0, owner, 2, 110);
        mint.type = Transaction.Type.REDEEM_STABLECOIN.ordinal();
        chain.addInitial(mint);
        assertThrows(IllegalArgumentException.class, () -> kernel.executeRedeem(redeem,
                StableCoinTestSupport.account(owner, 1, 100_000), chain.transactions(), chain.tips(), 110));
    }

    @Test
    void payloadRoundTripRejectsIncompleteLinksUnexpectedCollateralAndUppercaseState() {
        Transaction mint = StableCoinTestSupport.initialMintTx(owner, 1, 300_000, 100_000, 100);
        StablePositionState state = StableCoinTestSupport.stateAfter(mint);
        StableCoinConsensusOperation redeem = StableCoinConsensusOperation.redeem(
                StableCoinTestSupport.positionId(mint), mint.getHashHexString(), state);
        StableCoinConsensusOperation parsed = StableCoinConsensusOperation.fromJson(
                redeem.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(parsed.hasPrevious());
        assertArrayEquals(state.toPayload(), parsed.previousState().toPayload());
        parsed.setCollateral(1L);
        assertThrows(IllegalArgumentException.class, parsed::toJson);
        parsed.setCollateral(null);
        parsed.setPreviousState(parsed.getPreviousState().toUpperCase(java.util.Locale.ROOT));
        assertThrows(IllegalArgumentException.class, parsed::toJson);
        parsed.setPreviousState(org.apache.commons.codec.binary.Hex.encodeHexString(state.toPayload()));
        parsed.setPreviousTxHash(null);
        assertThrows(IllegalArgumentException.class, parsed::toJson);
    }

    private static final class Chain {
        private final Map<String, Transaction> history = new HashMap<>();
        private final Map<String, Transaction> positionTips = new HashMap<>();

        void addInitial(Transaction transaction) {
            history.put(transaction.getHashHexString(), transaction);
        }

        void addLinked(Transaction transaction) {
            addInitial(transaction);
            positionTips.put(StableCoinTestSupport.tipKey(transaction), transaction);
        }

        ChannelExecutionKernel.TransactionLookup transactions() {
            return hash -> history.get(Hex.encodeHexString(hash));
        }

        StableCoinExecutionKernel.PositionTipLookup tips() {
            return StableCoinTestSupport.tipLookup(positionTips);
        }
    }
}
