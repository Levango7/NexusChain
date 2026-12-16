package org.nexus.bridge.verification;

import jakarta.annotation.PreDestroy;
import org.nexus.bridge.BridgeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 Web3j 的源链回执读取实现。
 *
 * <p>按 RPC 端点懒加载并复用 Web3j 客户端；应用关闭时统一 shutdown。</p>
 */
@Component
public class Web3jSourceChainReceiptReader implements SourceChainReceiptReader {

    private static final Logger log = LoggerFactory.getLogger(Web3jSourceChainReceiptReader.class);

    private final Map<String, Web3j> clients = new ConcurrentHashMap<>();

    @Override
    public SourceTxReceipt fetchReceipt(String rpcEndpoint, String txHash, long minConfirmations)
            throws BridgeException {
        if (rpcEndpoint == null || rpcEndpoint.isBlank()) {
            throw new BridgeException("SOURCE_CHAIN_NOT_CONFIGURED",
                    "源链 RPC 端点未配置，拒绝入账: txHash=" + txHash);
        }
        if (txHash == null || txHash.isBlank()) {
            throw new BridgeException("SOURCE_TX_INVALID", "源链交易哈希为空");
        }
        Web3j web3j = clients.computeIfAbsent(rpcEndpoint,
                endpoint -> Web3j.build(new HttpService(endpoint)));
        try {
            EthGetTransactionReceipt response = web3j.ethGetTransactionReceipt(txHash).send();
            if (response.hasError()) {
                throw new BridgeException("SOURCE_RPC_ERROR",
                        "源链回执查询失败: " + response.getError().getMessage());
            }
            TransactionReceipt receipt = response.getTransactionReceipt().orElse(null);
            if (receipt == null) {
                throw new BridgeException("SOURCE_TX_NOT_FOUND",
                        "源链交易不存在或尚未上链: " + txHash);
            }
            long blockNumber = toLong(receipt.getBlockNumber());
            long latestBlock = web3j.ethBlockNumber().send().getBlockNumber().longValueExact();
            long confirmations = latestBlock - blockNumber + 1;

            List<SourceTxReceipt.SourceEvent> events = new ArrayList<>();
            for (Log logItem : receipt.getLogs()) {
                events.add(new SourceTxReceipt.SourceEvent(
                        logItem.getAddress(),
                        logItem.getTopics() == null ? List.of() : List.copyOf(logItem.getTopics()),
                        logItem.getData()));
            }
            return new SourceTxReceipt(receipt.isStatusOK(), receipt.getTo(),
                    blockNumber, confirmations, events);
        } catch (IOException e) {
            throw new BridgeException("SOURCE_RPC_UNAVAILABLE",
                    "源链 RPC 不可达: " + e.getMessage(), e);
        } catch (ArithmeticException e) {
            throw new BridgeException("SOURCE_RPC_ERROR",
                    "源链区块高度解析失败: " + e.getMessage(), e);
        }
    }

    private static long toLong(BigInteger value) {
        if (value == null) {
            throw new BridgeException("SOURCE_RPC_ERROR", "源链回执缺少区块高度");
        }
        return value.longValueExact();
    }

    /** 应用关闭时释放 Web3j 连接。 */
    @PreDestroy
    public void shutdown() {
        clients.values().forEach(client -> {
            try {
                client.shutdown();
            } catch (RuntimeException e) {
                log.warn("Shutdown Web3j client failed: {}", e.getMessage());
            }
        });
        clients.clear();
    }
}
