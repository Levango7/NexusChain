package org.nexus.core.payment;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.nexus.crypto.HashUtil;
import org.nexus.crypto.ed25519.Ed25519PublicKey;
import org.nexus.encoding.BigEndian;
import org.nexus.keystore.util.JsonUtils;
import org.nexus.util.ByteUtil;

import java.nio.charset.StandardCharsets;

/** Signed update with an O(1) canonical previous-state proof (ADR-041). */
public final class ChannelConsensusUpdate {

    private static final String DOMAIN = "NEXUS-CHANNEL-UPDATE-v1";

    private String channelId;
    private String previousTxHash;
    private String previousState;
    private long nonce;
    private long balance1;
    private long balance2;
    private String publicKey1;
    private String publicKey2;
    private String signature1;
    private String signature2;

    public static ChannelConsensusUpdate create(ChannelState previous, String channelId,
            String previousTxHash, long nonce, long balance1, long balance2,
            byte[] publicKey1, byte[] publicKey2, byte[] signature1, byte[] signature2) {
        ChannelConsensusUpdate update = new ChannelConsensusUpdate();
        update.channelId = channelId;
        update.previousTxHash = previousTxHash;
        update.previousState = Hex.encodeHexString(previous.toPayload());
        update.nonce = nonce;
        update.balance1 = balance1;
        update.balance2 = balance2;
        update.publicKey1 = Hex.encodeHexString(publicKey1);
        update.publicKey2 = Hex.encodeHexString(publicKey2);
        update.signature1 = Hex.encodeHexString(signature1);
        update.signature2 = Hex.encodeHexString(signature2);
        return update;
    }

    public static ChannelConsensusUpdate fromJson(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("channel update payload is empty");
        }
        return JsonUtils.fromJson(new String(payload, StandardCharsets.UTF_8),
                ChannelConsensusUpdate.class);
    }

    public String toJson() {
        return JsonUtils.toJson(this);
    }

    public ChannelState previousState() {
        try {
            return ChannelState.fromPayload(Hex.decodeHex(previousState.toCharArray()));
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid previous channel state", e);
        }
    }

    public byte[] publicKey1Bytes() {
        return decode(publicKey1);
    }

    public byte[] publicKey2Bytes() {
        return decode(publicKey2);
    }

    public byte[] signature1Bytes() {
        return decode(signature1);
    }

    public byte[] signature2Bytes() {
        return decode(signature2);
    }

    public void verifySignatures() {
        try {
            byte[] message = getMessageToSign();
            byte[] hash = HashUtil.keccak256(message);
            if (!new Ed25519PublicKey(publicKey1Bytes()).verify(hash, signature1Bytes())
                    || !new Ed25519PublicKey(publicKey2Bytes()).verify(hash, signature2Bytes())) {
                throw new IllegalArgumentException("channel signature verification failed");
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("channel signature verification failed", e);
        }
    }

    @JsonIgnore
    public byte[] getMessageToSign() {
        byte[] channel = channelId.getBytes(StandardCharsets.UTF_8);
        byte[] previous = decode(previousTxHash);
        if (previous.length != 32) {
            throw new IllegalArgumentException("previousTxHash must contain 32 bytes");
        }
        return ByteUtil.merge(
                DOMAIN.getBytes(StandardCharsets.UTF_8), new byte[]{0},
                BigEndian.encodeUint16(channel.length), channel, previous,
                BigEndian.encodeUint64(nonce), BigEndian.encodeUint64(balance1),
                BigEndian.encodeUint64(balance2));
    }

    private static byte[] decode(String value) {
        try {
            if (value == null) {
                throw new IllegalArgumentException("missing channel update field");
            }
            return Hex.decodeHex(value.toCharArray());
        } catch (DecoderException e) {
            throw new IllegalArgumentException("invalid channel update hex", e);
        }
    }

    public String getChannelId() {
        return channelId;
    }

    public String getPreviousTxHash() {
        return previousTxHash;
    }

    public long getNonce() {
        return nonce;
    }

    public long getBalance1() {
        return balance1;
    }

    public long getBalance2() {
        return balance2;
    }

    public String getPreviousState() {
        return previousState;
    }

    public void setPreviousState(String previousState) {
        this.previousState = previousState;
    }

    public String getPublicKey1() {
        return publicKey1;
    }

    public void setPublicKey1(String publicKey1) {
        this.publicKey1 = publicKey1;
    }

    public String getPublicKey2() {
        return publicKey2;
    }

    public void setPublicKey2(String publicKey2) {
        this.publicKey2 = publicKey2;
    }

    public String getSignature1() {
        return signature1;
    }

    public void setSignature1(String signature1) {
        this.signature1 = signature1;
    }

    public String getSignature2() {
        return signature2;
    }

    public void setSignature2(String signature2) {
        this.signature2 = signature2;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public void setPreviousTxHash(String previousTxHash) {
        this.previousTxHash = previousTxHash;
    }

    public void setNonce(long nonce) {
        this.nonce = nonce;
    }

    public void setBalance1(long balance1) {
        this.balance1 = balance1;
    }

    public void setBalance2(long balance2) {
        this.balance2 = balance2;
    }
}
