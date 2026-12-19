package org.nexus.walletsvc.approval;

/**
 * 提现单不存在（单号从未创建，或已超出保留期被清理）。
 *
 * <p>2026-12-17 状态码细分时引入：人工核对（reconcile）此前把「单号不存在」
 * 与「状态不允许核对」都收敛成 {@link WithdrawalStateException} → 409。
 * 但两者对调用方的含义完全不同：</p>
 * <ul>
 *   <li>单号不存在 → 调用方拿错了 ID（404，重试无意义，应检查来源）；</li>
 *   <li>状态冲突（已裁决 / 仍是 PENDING）→ 记录存在但状态已变（409，可提示刷新列表）。</li>
 * </ul>
 * <p>若同为 409，运营无法区分「我查错单号」和「别人已经核对过」，
 * 前者会诱导反复刷新重试。</p>
 *
 * <p>刻意**不继承** {@link IllegalArgumentException}：那会与「参数缺失/非法 → 400」
 * 的处理器语义重叠，异常解析优先级一旦变化就会退化成 400。</p>
 */
public class WithdrawalNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public WithdrawalNotFoundException(String message) {
        super(message);
    }
}
