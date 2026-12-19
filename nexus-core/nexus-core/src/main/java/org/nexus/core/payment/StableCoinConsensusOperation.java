package org.nexus.core.payment;

import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.nexus.keystore.util.JsonUtils;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Stablecoin operation payload with an O(1) canonical previous-state proof. */
public final class StableCoinConsensusOperation {

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern POSITION_ID = Pattern.compile("pos-[0-9a-f]{64}");
    private static final Pattern PREVIOUS_STATE = Pattern.compile("[0-9a-f]{140}");

    public enum OperationType {
        MINT, REDEEM
    }

    private OperationType operationType;
    private String positionId;
    private String previousTxHash;
    private String previousState;
    private Long collateral;

    public static StableCoinConsensusOperation initialMint(long collateral) {
        StableCoinConsensusOperation operation = new StableCoinConsensusOperation();
        operation.operationType = OperationType.MINT;
        operation.collateral = collateral;
        operation.validate();
        return operation;
    }

    public static StableCoinConsensusOperation mint(String positionId, String previousTxHash,
            StablePositionState previousState, long collateral) {
        StableCoinConsensusOperation operation = linked(
                OperationType.MINT, positionId, previousTxHash, previousState);
        operation.collateral = collateral;
        operation.validate();
        return operation;
    }

    public static StableCoinConsensusOperation redeem(String positionId, String previousTxHash,
            StablePositionState previousState) {
        StableCoinConsensusOperation operation = linked(
                OperationType.REDEEM, positionId, previousTxHash, previousState);
        operation.validate();
        return operation;
    }

    private static StableCoinConsensusOperation linked(OperationType type, String positionId,
            String previousTxHash, StablePositionState previousState) {
        if (previousState == null) {
            throw new IllegalArgumentException("previous stablecoin state is required");
        }
        StableCoinConsensusOperation operation = new StableCoinConsensusOperation();
        operation.operationType = type;
        operation.positionId = positionId;
        operation.previousTxHash = previousTxHash;
        operation.previousState = Hex.encodeHexString(previousState.toPayload());
        return operation;
    }

    public static StableCoinConsensusOperation fromJson(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("stablecoin operation payload is empty");
        }
        try {
            StableCoinConsensusOperation operation = JsonUtils.fromJson(
                    new String(payload, StandardCharsets.UTF_8), StableCoinConsensusOperation.class);
            operation.validate();
            return operation;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid stablecoin operation payload", e);
        }
    }

    public String toJson() {
        validate();
        return JsonUtils.toJson(this);
    }

    private void validate() {
        if (operationType == null) {
            throw new IllegalArgumentException("stablecoin operationType is required");
        }
        if (operationType == OperationType.MINT) {
            if (collateral == null || collateral <= 0) {
                throw new IllegalArgumentException("mint collateral must be positive");
            }
        } else if (collateral != null) {
            throw new IllegalArgumentException("redeem must not contain collateral");
        }

        boolean anyPrevious = positionId != null || previousTxHash != null || previousState != null;
        if (!anyPrevious) {
            if (operationType != OperationType.MINT) {
                throw new IllegalArgumentException("redeem requires a previous position state");
            }
            return;
        }
        if (positionId == null || !POSITION_ID.matcher(positionId).matches()
                || previousTxHash == null || !HASH.matcher(previousTxHash).matches()
                || previousState == null || !PREVIOUS_STATE.matcher(previousState).matches()) {
            throw new IllegalArgumentException("incomplete or non-canonical stablecoin state link");
        }
        previousState();
    }

    public boolean hasPrevious() {
        return previousTxHash != null;
    }

    public StablePositionState previousState() {
        if (previousState == null) {
            throw new IllegalArgumentException("previous stablecoin state is missing");
        }
        try {
            return StablePositionState.fromPayload(Hex.decodeHex(previousState.toCharArray()));
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid previous stablecoin state", e);
        }
    }

    public byte[] previousTxHashBytes() {
        if (previousTxHash == null || !HASH.matcher(previousTxHash).matches()) {
            throw new IllegalArgumentException("previousTxHash must be 32 lowercase hex bytes");
        }
        try {
            return Hex.decodeHex(previousTxHash.toCharArray());
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid previousTxHash", e);
        }
    }

    public OperationType getOperationType() {
        return operationType;
    }

    public void setOperationType(OperationType operationType) {
        this.operationType = operationType;
    }

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    public String getPreviousTxHash() {
        return previousTxHash;
    }

    public void setPreviousTxHash(String previousTxHash) {
        this.previousTxHash = previousTxHash;
    }

    public String getPreviousState() {
        return previousState;
    }

    public void setPreviousState(String previousState) {
        this.previousState = previousState;
    }

    public Long getCollateral() {
        return collateral;
    }

    public void setCollateral(Long collateral) {
        this.collateral = collateral;
    }
}
