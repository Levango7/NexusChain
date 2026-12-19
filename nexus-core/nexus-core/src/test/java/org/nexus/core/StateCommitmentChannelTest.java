package org.nexus.core;

import org.junit.jupiter.api.Test;
import org.nexus.core.account.Account;
import org.nexus.core.payment.ChannelState;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateCommitmentChannelTest {

    @Test
    void channelAndBatchActivationAreIndependent() {
        StateCommitment commitment = new StateCommitment(100, 200, 300);

        assertFalse(commitment.isV2Active(99));
        assertTrue(commitment.isV2Active(100));
        assertFalse(commitment.isV3Active(199));
        assertTrue(commitment.isV3Active(200));
        assertFalse(commitment.isChannelActive(299));
        assertTrue(commitment.isChannelActive(300));

        byte[] account = new byte[20];
        account[0] = 1;
        Account changed = new Account(100, account, 0, 1, 0, 0, 0);
        ChannelState channel = new ChannelState(account, account, 1, 0, 0, 0, 100, 0,
                ChannelState.State.OPEN);
        PaymentStateEntry entry = new PaymentStateEntry(
                PaymentStateEntry.Kind.CHANNEL, "channel", channel.toPayload());

        assertArrayEquals(Block.calculateMerkleState(List.of(changed)),
                commitment.calculateMerkleState(List.of(changed), List.of(), 99));
        assertArrayEquals(StateCommitment.calculateV2(List.of(changed)),
                commitment.calculateMerkleState(List.of(changed), List.of(), 100));
        assertArrayEquals(StateCommitment.calculateV3(List.of(changed), List.of(entry)),
                commitment.calculateMerkleState(List.of(changed), List.of(entry), 300));
    }

    @Test
    void legacyTwoArgumentConstructorKeepsChannelsDisabled() {
        StateCommitment commitment = new StateCommitment(100, 200);
        assertFalse(commitment.isChannelActive(Long.MAX_VALUE - 1));
        assertTrue(commitment.isV3Active(200));
    }
}
