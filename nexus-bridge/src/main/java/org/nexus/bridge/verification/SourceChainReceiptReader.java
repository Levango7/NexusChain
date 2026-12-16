package org.nexus.bridge.verification;

import org.nexus.bridge.BridgeException;

/**
 * 读取源链交易回执。真实实现走 Web3j；测试可注入 fake。
 */
public interface SourceChainReceiptReader {

    /**
     * 拉取源链交易回执。
     *
     * @param rpcEndpoint     源链 RPC 端点
     * @param txHash          源链交易哈希
     * @param minConfirmations 期望的最小确认数（实现方用于计算 confirmations）
     * @return 回执领域视图
     * @throws BridgeException 交易不存在、RPC 不可达或回执解析失败
     */
    SourceTxReceipt fetchReceipt(String rpcEndpoint, String txHash, long minConfirmations)
            throws BridgeException;
}
