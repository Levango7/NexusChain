package org.nexus.core.payment;

import org.nexus.encoding.BigEndian;
import org.nexus.util.ByteUtil;

import java.util.Arrays;

/** Immutable canonical channel state committed by CHANNEL entries (ADR-041). */
public final class ChannelState {

    public static final byte VERSION = 0x01;
    private static final int PAYLOAD_LENGTH = 90;

    public enum State {
        OPEN(1), CLOSED(2);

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
            throw new IllegalArgumentException("unknown channel state: " + code);
        }
    }

    private final byte[] participant1;
    private final byte[] participant2;
    private final long balance1;
    private final long balance2;
    private final long nonce;
    private final long lockTime;
    private final long openBlockHeight;
    private final long closeBlockHeight;
    private final State state;

    public ChannelState(byte[] participant1, byte[] participant2, long balance1, long balance2,
                        long nonce, long lockTime, long openBlockHeight, long closeBlockHeight,
                        State state) {
        if (participant1 == null || participant1.length != 20
                || participant2 == null || participant2.length != 20) {
            throw new IllegalArgumentException("channel participants must be 20-byte hashes");
        }
        if (balance1 < 0 || balance2 < 0 || nonce < 0 || lockTime < 0
                || openBlockHeight < 0 || closeBlockHeight < 0 || state == null) {
            throw new IllegalArgumentException("invalid channel state");
        }
        this.participant1 = participant1.clone();
        this.participant2 = participant2.clone();
        this.balance1 = balance1;
        this.balance2 = balance2;
        this.nonce = nonce;
        this.lockTime = lockTime;
        this.openBlockHeight = openBlockHeight;
        this.closeBlockHeight = closeBlockHeight;
        this.state = state;
    }

    public byte[] getParticipant1() {
        return participant1.clone();
    }

    public byte[] getParticipant2() {
        return participant2.clone();
    }

    public long getBalance1() {
        return balance1;
    }

    public long getBalance2() {
        return balance2;
    }

    public long getNonce() {
        return nonce;
    }

    public long getLockTime() {
        return lockTime;
    }

    public long getOpenBlockHeight() {
        return openBlockHeight;
    }

    public long getCloseBlockHeight() {
        return closeBlockHeight;
    }

    public State getState() {
        return state;
    }

    public long getTotalBalance() {
        return Math.addExact(balance1, balance2);
    }

    public boolean isParticipant(byte[] hash) {
        return Arrays.equals(participant1, hash) || Arrays.equals(participant2, hash);
    }

    public ChannelState withUpdate(long newBalance1, long newBalance2, long newNonce) {
        if (state != State.OPEN) {
            throw new IllegalArgumentException("channel is not open");
        }
        if (newNonce != Math.addExact(nonce, 1L)) {
            throw new IllegalArgumentException("channel nonce must increase by exactly one");
        }
        if (newBalance1 < 0 || newBalance2 < 0
                || Math.addExact(newBalance1, newBalance2) != getTotalBalance()) {
            throw new IllegalArgumentException("channel balance conservation failed");
        }
        return new ChannelState(participant1, participant2, newBalance1, newBalance2, newNonce,
                lockTime, openBlockHeight, closeBlockHeight, state);
    }

    public ChannelState withClose(long height) {
        if (state != State.OPEN) {
            throw new IllegalArgumentException("channel is not open");
        }
        if (height < openBlockHeight) {
            throw new IllegalArgumentException("close height precedes open height");
        }
        return new ChannelState(participant1, participant2, balance1, balance2, nonce,
                lockTime, openBlockHeight, height, State.CLOSED);
    }

    public byte[] toPayload() {
        return ByteUtil.merge(
                new byte[]{VERSION, (byte) state.getCode()}, participant1, participant2,
                BigEndian.encodeUint64(balance1), BigEndian.encodeUint64(balance2),
                BigEndian.encodeUint64(nonce), BigEndian.encodeUint64(lockTime),
                BigEndian.encodeUint64(openBlockHeight), BigEndian.encodeUint64(closeBlockHeight));
    }

    public static ChannelState fromPayload(byte[] payload) {
        if (payload == null || payload.length != PAYLOAD_LENGTH || payload[0] != VERSION) {
            throw new IllegalArgumentException("invalid canonical channel payload");
        }
        int offset = 2;
        byte[] participant1 = Arrays.copyOfRange(payload, offset, offset + 20);
        offset += 20;
        byte[] participant2 = Arrays.copyOfRange(payload, offset, offset + 20);
        offset += 20;
        long balance1 = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        offset += 8;
        long balance2 = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        offset += 8;
        long nonce = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        offset += 8;
        long lockTime = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        offset += 8;
        long openHeight = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        offset += 8;
        long closeHeight = BigEndian.decodeUint64(Arrays.copyOfRange(payload, offset, offset + 8));
        return new ChannelState(participant1, participant2, balance1, balance2, nonce, lockTime,
                openHeight, closeHeight, State.fromCode(payload[1]));
    }
}
