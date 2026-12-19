package org.nexus.sdk.wallet;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** NEX 金额精度与 satoshi 换算的唯一口径测试。 */
class NexAmountsTest {

    @Test
    void toSatoshiExact_convertsEightDecimalAmounts() {
        assertEquals(150_000_000L, NexAmounts.toSatoshiExact(new BigDecimal("1.5")));
        assertEquals(1L, NexAmounts.toSatoshiExact(new BigDecimal("0.00000001")));
        assertEquals(-1L, NexAmounts.toSatoshiExact(new BigDecimal("-0.00000001")));
    }

    @Test
    void toSatoshiExact_rejectsSubSatoshiInsteadOfTruncating() {
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.toSatoshiExact(new BigDecimal("0.000000001")));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.toSatoshiExact(new BigDecimal("1.000000009")));
    }

    @Test
    void requireAtMost8Decimals_ignoresTrailingZerosButRejectsNinthDecimal() {
        assertEquals(new BigDecimal("1.000000000"),
                NexAmounts.requireAtMost8Decimals(new BigDecimal("1.000000000"), "amount"));
        assertEquals(new BigDecimal("1.0000000000000000000"),
                NexAmounts.requireAtMost8Decimals(
                        new BigDecimal("1.0000000000000000000"), "amount"));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.requireAtMost8Decimals(new BigDecimal("1.000000001"), "amount"));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.requireAtMost8Decimals(null, "amount"));
    }

    @Test
    void transferFee_isServiceChargeInNex() {
        assertEquals(0, new BigDecimal("0.002").compareTo(TxUtils.transferFeeNex()));
    }

    @Test
    void rejectsExtremeExponentsBeforeFormattingOrBigIntegerWork() {
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.requireAtMost8Decimals(
                        new BigDecimal("1E-1000000000"), "amount"));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.requireAtMost8Decimals(
                        new BigDecimal("1E+2000000000"), "amount"));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.toSatoshiExact(new BigDecimal("1E+2000000000")));
        assertThrows(IllegalArgumentException.class,
                () -> NexAmounts.requireAtMost8Decimals(new BigDecimal("1E+18"), "amount"));
    }
}
