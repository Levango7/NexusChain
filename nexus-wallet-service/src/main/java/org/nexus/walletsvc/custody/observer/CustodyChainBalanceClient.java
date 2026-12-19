package org.nexus.walletsvc.custody.observer;

import java.math.BigDecimal;

/** 只读链上余额来源；observer 只调用它，不触碰账本。 */
public interface CustodyChainBalanceClient {

    /**
     * 查询平台托管地址的原生资产余额。
     *
     * @param address 平台托管地址（NEX 原生地址）
     * @return 余额，单位 NEX（最多 8 位小数）
     */
    BigDecimal nativeBalance(String address);
}
