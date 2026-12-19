package org.nexus.core;

import org.junit.jupiter.api.Test;
import org.nexus.core.account.Account;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateCommitmentStableCoinTest {

    @Test
    void stableCoinActivationIsIndependentAndSelectsV3AtExactHeight() {
        StateCommitment commitment = new StateCommitment(100, 200, 300, 400);
        assertFalse(commitment.isStableCoinActive(399));
        assertTrue(commitment.isStableCoinActive(400));
        assertTrue(commitment.isStableCoinActive(Long.MAX_VALUE));

        StateCommitment stableOnly = new StateCommitment(
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT,
                StateCommitment.DISABLED_ACTIVATION_HEIGHT, 100);
        List<Account> accounts = List.of(new Account(0, new byte[20], 0, 0, 0, 0, 0));
        assertArrayEquals(Block.calculateMerkleState(accounts),
                stableOnly.calculateMerkleState(accounts, List.of(), 99));
        assertArrayEquals(StateCommitment.calculateV3(accounts, List.of()),
                stableOnly.calculateMerkleState(accounts, List.of(), 100));
    }

    @Test
    void compatibilityConstructorsKeepStableCoinDisabled() {
        assertFalse(new StateCommitment(0).isStableCoinActive(Long.MAX_VALUE - 1));
        assertFalse(new StateCommitment(0, 0).isStableCoinActive(Long.MAX_VALUE - 1));
        assertFalse(new StateCommitment(0, 0, 0).isStableCoinActive(Long.MAX_VALUE - 1));
        assertThrows(IllegalArgumentException.class, () -> new StateCommitment(0, 0, 0, -1));
    }
}
