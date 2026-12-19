package org.nexus.walletsvc.testsupport;

import org.nexus.sdk.wallet.WalletTransactionResult;

/** 测试用 WalletTransactionResult 构造器。 */
public final class WalletResults {

    private WalletResults() {
    }

    /**
     * gateway 明确「确定未动账」的 FAILED（confirmedNotExecuted=true）。
     * 只用于需要按确定失败回滚的用例；未确认的 FAILED 必须走 UNVERIFIED。
     */
    public static WalletTransactionResult confirmedFailure(String error) {
        WalletTransactionResult result = new WalletTransactionResult(
                null, WalletTransactionResult.Status.FAILED, 0, error, false);
        result.setConfirmedNotExecuted(true);
        return result;
    }
}
