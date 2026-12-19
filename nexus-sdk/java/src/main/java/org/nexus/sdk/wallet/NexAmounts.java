package org.nexus.sdk.wallet;

import java.math.BigDecimal;

/**
 * NEX 金额精度与最小单位换算的唯一口径。
 *
 * <p>NexusChain 原生资产最小单位是 satoshi（1 NEX = 100,000,000），
 * 而钱包账本使用 DECIMAL(36,18)。两者必须显式对齐：</p>
 * <ul>
 *   <li>业务金额最多 8 位小数（尾部 0 不计），超过即拒绝，不做静默舍入；</li>
 *   <li>构造链上交易时先乘 1e8，再要求结果为整数 satoshi；非整数直接抛错，
 *       绝不 {@code longValue()} 截断。</li>
 * </ul>
 */
public final class NexAmounts {

    /** NEX 小数位（1 satoshi = 1e-8 NEX）。 */
    public static final int SCALE = 8;

    /** 1 NEX 对应的 satoshi 数。 */
    public static final long SATOSHI_PER_NEX = 100_000_000L;

    /** 账本 DECIMAL(36,18)：18 位小数 + 18 位整数。 */
    private static final int MAX_SCALE = 18;
    private static final int MAX_INTEGER_DIGITS = 18;
    private static final int MAX_PRECISION = MAX_SCALE + MAX_INTEGER_DIGITS;

    /** 链上 satoshi 用 long 表示，NEX 金额上限即 Long.MAX_VALUE satoshi。 */
    private static final BigDecimal MAX_NEX = BigDecimal.valueOf(Long.MAX_VALUE, SCALE);

    private NexAmounts() {
    }

    /**
     * 廉价边界检查：必须在任何 {@code toPlainString()/movePointRight/toBigInteger}
     * 之前执行，否则 {@code 1e-1000000000} 这类指数会在格式化/大数运算时耗尽内存。
     */
    private static void requireRepresentable(BigDecimal amount, String field) {
        String name = field == null ? "amount" : field;
        int scale = amount.scale();
        int precision = amount.precision();
        if (scale > MAX_SCALE || scale < -MAX_INTEGER_DIGITS || precision > MAX_PRECISION) {
            throw new IllegalArgumentException(name + " is out of supported range");
        }
        long integerDigits = (long) precision - (long) scale;
        if (integerDigits > MAX_INTEGER_DIGITS) {
            throw new IllegalArgumentException(name + " is out of supported range");
        }
    }

    /**
     * 校验金额最多 8 位有效小数（忽略尾部 0），且不超出 DECIMAL(36,18)。
     *
     * @throws IllegalArgumentException 金额为空、越界或小数位超过 8
     */
    public static BigDecimal requireAtMost8Decimals(BigDecimal amount, String field) {
        String name = field == null ? "amount" : field;
        if (amount == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        // 先去掉尾部 0，再判 scale：19 位尾零的 1.000... 仍属合法 8 位内金额；
        // 指数炸弹（1E-1000000000）的 scale 不会被 stripTrailingZeros 消掉，防护不减弱。
        BigDecimal normalized = amount.stripTrailingZeros();
        requireRepresentable(normalized, name);
        if (normalized.compareTo(MAX_NEX) > 0 || normalized.compareTo(MAX_NEX.negate()) < 0) {
            throw new IllegalArgumentException(name + " exceeds the NEX satoshi range");
        }
        if (normalized.scale() > SCALE) {
            throw new IllegalArgumentException(
                    name + " must have at most " + SCALE + " decimal places (NEX precision): "
                            + normalized.toString());
        }
        return amount;
    }

    /**
     * 转成整数 satoshi；金额存在超过 8 位的小数（或超出 long）时抛错，绝不截断。
     */
    public static long toSatoshiExact(BigDecimal amount) {
        if (amount == null) {
            throw new IllegalArgumentException("amount is required");
        }
        BigDecimal normalized = amount.stripTrailingZeros();
        requireRepresentable(normalized, "amount");
        BigDecimal satoshi = normalized.movePointRight(SCALE);
        try {
            return satoshi.toBigIntegerExact().longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                    "amount is not a whole number of satoshi (max " + SCALE
                            + " decimal places): " + normalized.toString(), e);
        }
    }

    /** satoshi → NEX（scale=8）。 */
    public static BigDecimal fromSatoshi(long satoshi) {
        return BigDecimal.valueOf(satoshi, SCALE);
    }
}
