package org.nexus.core.payment;

import org.nexus.encoding.BigEndian;
import org.nexus.util.ByteUtil;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;

/** Immutable canonical stablecoin position committed by POSITION entries (ADR-042). */
public final class StablePositionState {

    public static final byte VERSION = 0x01;
    public static final long MIN_COLLATERAL_RATIO = 150L;
    public static final int PAYLOAD_LENGTH = 70;
    private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100L);

    public enum State {
        HEALTHY(1), CLOSED(2);

        private final int code;

        State(int code) {
            this.code = code;
        }

        public int getCode() {
            return code;
        }

        static State fromCode(int code) {
            for (State value : values()) {
                if (value.code == code) {
                    return value;
                }
            }
            throw new IllegalArgumentException("unknown stablecoin position state: " + code);
        }
    }

    private final byte[] owner;
    private final long collateralAmount;
    private final long mintedAmount;
    private final long collateralRatio;
    private final long liquidationPrice;
    private final State state;
    private final long createdAtBlock;
    private final long lastUpdateBlock;

    public StablePositionState(byte[] owner, long collateralAmount, long mintedAmount,
            long collateralRatio, long liquidationPrice, State state,
            long createdAtBlock, long lastUpdateBlock) {
        if (owner == null || owner.length != 20 || collateralAmount < 0 || mintedAmount < 0
                || collateralRatio < 0 || liquidationPrice < 0 || state == null
                || createdAtBlock < 0 || lastUpdateBlock < createdAtBlock) {
            throw new IllegalArgumentException("invalid stablecoin position state");
        }
        if (state == State.HEALTHY) {
            if (collateralAmount <= 0 || mintedAmount <= 0
                    || collateralRatio != ratio(collateralAmount, mintedAmount)
                    || collateralRatio < MIN_COLLATERAL_RATIO
                    || liquidationPrice != liquidationPrice(collateralAmount, mintedAmount)) {
                throw new IllegalArgumentException("invalid healthy stablecoin position");
            }
        } else if (collateralAmount != 0 || mintedAmount != 0 || collateralRatio != 0
                || liquidationPrice != 0) {
            throw new IllegalArgumentException("closed stablecoin position must be empty");
        }
        this.owner = owner.clone();
        this.collateralAmount = collateralAmount;
        this.mintedAmount = mintedAmount;
        this.collateralRatio = collateralRatio;
        this.liquidationPrice = liquidationPrice;
        this.state = state;
        this.createdAtBlock = createdAtBlock;
        this.lastUpdateBlock = lastUpdateBlock;
    }

    public static StablePositionState open(byte[] owner, long collateral, long minted, long height) {
        if (collateral <= 0 || minted <= 0 || height < 0) {
            throw new IllegalArgumentException("initial collateral, mint amount, and height are invalid");
        }
        return healthy(owner, collateral, minted, height, height);
    }

    private static StablePositionState healthy(byte[] owner, long collateral, long minted,
            long createdAtBlock, long lastUpdateBlock) {
        long ratio = ratio(collateral, minted);
        if (ratio < MIN_COLLATERAL_RATIO) {
            throw new IllegalArgumentException("stablecoin collateral ratio is below 150%");
        }
        return new StablePositionState(owner, collateral, minted, ratio,
                liquidationPrice(collateral, minted), State.HEALTHY,
                createdAtBlock, lastUpdateBlock);
    }

    public StablePositionState withMint(long additionalCollateral, long additionalMinted,
            long height) {
        if (state != State.HEALTHY) {
            throw new IllegalArgumentException("stablecoin position is not open");
        }
        if (additionalCollateral <= 0 || additionalMinted <= 0) {
            throw new IllegalArgumentException("additional collateral and mint amount must be positive");
        }
        requireUpdateHeight(height);
        return healthy(owner, Math.addExact(collateralAmount, additionalCollateral),
                Math.addExact(mintedAmount, additionalMinted), createdAtBlock, height);
    }

    public Redemption withRedeem(long amount, long height) {
        if (state != State.HEALTHY) {
            throw new IllegalArgumentException("stablecoin position is not open");
        }
        if (amount <= 0 || amount > mintedAmount) {
            throw new IllegalArgumentException("redeem amount exceeds outstanding minted amount");
        }
        requireUpdateHeight(height);
        long returned = amount == mintedAmount ? collateralAmount
                : BigDecimal.valueOf(collateralAmount).multiply(BigDecimal.valueOf(amount))
                        .divide(BigDecimal.valueOf(mintedAmount), 0, RoundingMode.DOWN)
                        .longValueExact();
        if (amount == mintedAmount) {
            return new Redemption(new StablePositionState(owner, 0, 0, 0, 0,
                    State.CLOSED, createdAtBlock, height), returned);
        }
        long remainingCollateral = Math.subtractExact(collateralAmount, returned);
        long remainingMinted = Math.subtractExact(mintedAmount, amount);
        return new Redemption(healthy(owner, remainingCollateral, remainingMinted,
                createdAtBlock, height), returned);
    }

    private void requireUpdateHeight(long height) {
        if (height < lastUpdateBlock) {
            throw new IllegalArgumentException("stablecoin update height precedes previous state");
        }
    }

    private static long ratio(long collateral, long minted) {
        if (collateral <= 0 || minted <= 0) {
            throw new IllegalArgumentException("collateral and minted amount must be positive");
        }
        return BigDecimal.valueOf(collateral).multiply(ONE_HUNDRED)
                .divide(BigDecimal.valueOf(minted), 0, RoundingMode.DOWN).longValueExact();
    }

    private static long liquidationPrice(long collateral, long minted) {
        return BigDecimal.valueOf(MIN_COLLATERAL_RATIO).multiply(BigDecimal.valueOf(minted))
                .divide(BigDecimal.valueOf(collateral).multiply(ONE_HUNDRED),
                        0, RoundingMode.DOWN).longValueExact();
    }

    public byte[] toPayload() {
        return ByteUtil.merge(new byte[]{VERSION}, owner,
                BigEndian.encodeUint64(collateralAmount), BigEndian.encodeUint64(mintedAmount),
                BigEndian.encodeUint64(collateralRatio), BigEndian.encodeUint64(liquidationPrice),
                new byte[]{(byte) state.getCode()}, BigEndian.encodeUint64(createdAtBlock),
                BigEndian.encodeUint64(lastUpdateBlock));
    }

    public static StablePositionState fromPayload(byte[] payload) {
        if (payload == null || payload.length != PAYLOAD_LENGTH || payload[0] != VERSION) {
            throw new IllegalArgumentException("invalid canonical stablecoin position payload");
        }
        byte[] owner = Arrays.copyOfRange(payload, 1, 21);
        long collateral = readLong(payload, 21);
        long minted = readLong(payload, 29);
        long ratio = readLong(payload, 37);
        long liquidationPrice = readLong(payload, 45);
        State state = State.fromCode(payload[53]);
        long created = readLong(payload, 54);
        long lastUpdate = readLong(payload, 62);
        return new StablePositionState(owner, collateral, minted, ratio, liquidationPrice,
                state, created, lastUpdate);
    }

    private static long readLong(byte[] payload, int offset) {
        return BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
    }

    public byte[] getOwner() {
        return owner.clone();
    }

    public long getCollateralAmount() {
        return collateralAmount;
    }

    public long getMintedAmount() {
        return mintedAmount;
    }

    public long getCollateralRatio() {
        return collateralRatio;
    }

    public long getLiquidationPrice() {
        return liquidationPrice;
    }

    public State getState() {
        return state;
    }

    public long getCreatedAtBlock() {
        return createdAtBlock;
    }

    public long getLastUpdateBlock() {
        return lastUpdateBlock;
    }

    public record Redemption(StablePositionState state, long returnedCollateral) {
        public Redemption {
            if (state == null || returnedCollateral < 0) {
                throw new IllegalArgumentException("invalid stablecoin redemption");
            }
        }
    }
}
