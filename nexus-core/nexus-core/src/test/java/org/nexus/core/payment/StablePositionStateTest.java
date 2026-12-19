package org.nexus.core.payment;

import org.junit.jupiter.api.Test;
import org.nexus.encoding.BigEndian;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StablePositionStateTest {

    private static byte[] owner() {
        byte[] owner = new byte[20];
        Arrays.fill(owner, (byte) 7);
        return owner;
    }

    @Test
    void canonicalHealthyAndClosedPayloadsRoundTrip() {
        StablePositionState opened = StablePositionState.open(owner(), 300_000, 100_000, 100);
        assertEquals(70, opened.toPayload().length);
        assertEquals(300, opened.getCollateralRatio());
        assertEquals(0, opened.getLiquidationPrice());
        assertArrayEquals(opened.toPayload(),
                StablePositionState.fromPayload(opened.toPayload()).toPayload());

        StablePositionState closed = opened.withRedeem(100_000, 120).state();
        assertEquals(StablePositionState.State.CLOSED, closed.getState());
        assertArrayEquals(closed.toPayload(),
                StablePositionState.fromPayload(closed.toPayload()).toPayload());
    }

    @Test
    void ownerIsDefensivelyCopied() {
        byte[] owner = owner();
        StablePositionState state = StablePositionState.open(owner, 300_000, 100_000, 100);
        owner[0] = 99;
        assertEquals(7, state.getOwner()[0]);
        byte[] returned = state.getOwner();
        returned[1] = 99;
        assertEquals(7, state.getOwner()[1]);
    }

    @Test
    void mintAndPartialRedeemConserveCollateralAndDebt() {
        StablePositionState opened = StablePositionState.open(owner(), 300_000, 100_000, 100);
        StablePositionState minted = opened.withMint(150_000, 50_000, 110);
        assertEquals(450_000, minted.getCollateralAmount());
        assertEquals(150_000, minted.getMintedAmount());
        assertEquals(100, minted.getCreatedAtBlock());
        assertEquals(110, minted.getLastUpdateBlock());

        StablePositionState.Redemption redemption = minted.withRedeem(50_000, 120);
        assertEquals(150_000, redemption.returnedCollateral());
        assertEquals(300_000, redemption.state().getCollateralAmount());
        assertEquals(100_000, redemption.state().getMintedAmount());
        assertEquals(300, redemption.state().getCollateralRatio());
    }

    @Test
    void partialRedeemRoundsReturnedCollateralDownWithoutReducingRatio() {
        StablePositionState opened = StablePositionState.open(owner(), 1_000, 600, 100);
        assertEquals(166, opened.getCollateralRatio());
        StablePositionState.Redemption redemption = opened.withRedeem(1, 101);
        assertEquals(1, redemption.returnedCollateral());
        assertEquals(999, redemption.state().getCollateralAmount());
        assertEquals(599, redemption.state().getMintedAmount());
        assertEquals(166, redemption.state().getCollateralRatio());
    }

    @Test
    void fullRedeemReturnsEveryUnitAndClosesPosition() {
        StablePositionState opened = StablePositionState.open(owner(), 300_000, 100_000, 100);
        StablePositionState.Redemption redemption = opened.withRedeem(100_000, 120);
        assertEquals(300_000, redemption.returnedCollateral());
        assertEquals(StablePositionState.State.CLOSED, redemption.state().getState());
        assertEquals(0, redemption.state().getCollateralAmount());
        assertEquals(0, redemption.state().getMintedAmount());
        assertEquals(0, redemption.state().getCollateralRatio());
        assertThrows(IllegalArgumentException.class, () -> redemption.state().withRedeem(1, 121));
        assertThrows(IllegalArgumentException.class, () -> redemption.state().withMint(300, 100, 121));
    }

    @Test
    void ratioBoundaryOverflowAndHeightRegressionFailClosed() {
        assertEquals(150, StablePositionState.open(owner(), 15_000, 10_000, 100)
                .getCollateralRatio());
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.open(owner(), 14_999, 10_000, 100));
        assertThrows(ArithmeticException.class,
                () -> StablePositionState.open(owner(), Long.MAX_VALUE, 1, 100));
        StablePositionState opened = StablePositionState.open(owner(), 300_000, 100_000, 100);
        assertThrows(ArithmeticException.class, () -> opened.withMint(Long.MAX_VALUE, 1, 101));
        assertThrows(IllegalArgumentException.class, () -> opened.withMint(150_000, 50_000, 99));
        assertThrows(IllegalArgumentException.class, () -> opened.withRedeem(1, 99));
        assertThrows(IllegalArgumentException.class, () -> opened.withRedeem(100_001, 101));
    }

    @Test
    void malformedOrNonCanonicalPayloadIsRejected() {
        StablePositionState opened = StablePositionState.open(owner(), 300_000, 100_000, 100);
        byte[] payload = opened.toPayload();
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.fromPayload(Arrays.copyOf(payload, 69)));
        byte[] wrongVersion = payload.clone();
        wrongVersion[0] = 2;
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.fromPayload(wrongVersion));
        byte[] wrongState = payload.clone();
        wrongState[53] = 3;
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.fromPayload(wrongState));
        byte[] wrongRatio = payload.clone();
        byte[] encodedRatio = BigEndian.encodeUint64(299);
        System.arraycopy(encodedRatio, 0, wrongRatio, 37, 8);
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.fromPayload(wrongRatio));
        assertThrows(IllegalArgumentException.class,
                () -> StablePositionState.fromPayload(null));
    }

    @Test
    void derivedFieldsAndClosedInvariantsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> new StablePositionState(
                owner(), 300_000, 100_000, 299, 0,
                StablePositionState.State.HEALTHY, 100, 100));
        assertThrows(IllegalArgumentException.class, () -> new StablePositionState(
                owner(), 300_000, 100_000, 300, 1,
                StablePositionState.State.HEALTHY, 100, 100));
        assertThrows(IllegalArgumentException.class, () -> new StablePositionState(
                owner(), 1, 0, 0, 0, StablePositionState.State.CLOSED, 100, 100));
        assertThrows(IllegalArgumentException.class, () -> new StablePositionState(
                owner(), 0, 0, 0, 0, StablePositionState.State.CLOSED, 100, 99));
    }
}
