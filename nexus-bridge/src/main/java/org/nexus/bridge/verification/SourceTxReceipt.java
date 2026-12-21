package org.nexus.bridge.verification;

import java.util.List;

/**
 * 源链交易回执的领域视图（与 Web3j 解耦，便于校验逻辑单测）。
 *
 * @param success       交易执行是否成功（回执 status）
 * @param to            交易目标合约地址
 * @param blockNumber   交易所在区块高度
 * @param confirmations 当前确认数（最新块高 - 交易块高 + 1）
 * @param events        交易日志
 */
public record SourceTxReceipt(boolean success,
                              String to,
                              long blockNumber,
                              long confirmations,
                              List<SourceEvent> events) {

    /**
     * 单条交易日志。
     *
     * @param address 产生日志的合约地址
     * @param topics  indexed 参数（topics[0] 为事件签名）
     * @param data    非 indexed 参数（32 字节 word 序列的 hex）
     */
    public record SourceEvent(String address, List<String> topics, String data) {
    }
}
