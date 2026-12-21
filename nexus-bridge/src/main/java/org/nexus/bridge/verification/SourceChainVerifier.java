package org.nexus.bridge.verification;

import org.nexus.bridge.BridgeException;
import org.nexus.bridge.BurnRequest;
import org.nexus.bridge.LockRequest;
import org.nexus.bridge.config.BridgeChainProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;

/**
 * 源链入账验证器（P0 修复：桥不验源链）。
 *
 * <p>在 {@code lock}/{@code burn} 落库前，按 {@code sourceTxHash} 拉取源链回执并校验：</p>
 * <ol>
 *   <li>回执存在且交易执行成功（status=1）</li>
 *   <li>交易目标为配置的桥合约地址</li>
 *   <li>确认数达到 {@code min-confirmations}</li>
 *   <li>日志中包含对应事件（Locked / Burned），且事件来自桥合约</li>
 *   <li>事件参数与请求一致：金额、用户地址、目标地址、目标链 ID</li>
 * </ol>
 *
 * <p>任一不满足即抛 {@link BridgeException}（fail-closed），不产生可入账记录。
 * 沙箱环境可通过 {@code nexus.bridge.source-verification.enabled=false} 关闭。</p>
 */
@Component
public class SourceChainVerifier {

    private static final Logger log = LoggerFactory.getLogger(SourceChainVerifier.class);

    private final BridgeSourceVerificationProperties properties;
    private final BridgeChainProperties chainProperties;
    private final SourceChainReceiptReader receiptReader;

    public SourceChainVerifier(BridgeSourceVerificationProperties properties,
                               BridgeChainProperties chainProperties,
                               SourceChainReceiptReader receiptReader) {
        this.properties = properties;
        this.chainProperties = chainProperties;
        this.receiptReader = receiptReader;
    }

    /**
     * 校验 LOCK 请求对应的源链锁定交易。
     */
    public void verifyLock(LockRequest request) {
        if (!properties.isEnabled()) {
            return;
        }
        BridgeChainProperties.Chain chain = requireChain(request.getSourceChainId(), "LOCK");
        String contract = requireContract(chain.getContractAddress(),
                request.getSourceChainId(), "LOCK");
        // 代币地址未配置时 fail-fast（不发起 RPC）——事件 token 校验的前置条件。
        requireTokenAddress(chain, request.getSourceChainId(), "LOCK", request.getSourceTxHash());
        SourceTxReceipt receipt = loadAndCheck(receiptReader, chain, request.getSourceTxHash());
        SourceTxReceipt.SourceEvent event = requireEvent(receipt, contract,
                properties.getLockEventTopic(), "Locked", request.getSourceTxHash());

        List<String> topics = event.topics() == null ? List.of() : event.topics();
        // Locked(address indexed token, address indexed locker, address recipient,
        //        uint256 amount, uint256 targetChainId, bytes32 nonce)
        // topics[1] = token：必须等于配置的 NEX 代币合约地址。合约层 lock() 接受任意
        // ERC20 的 transferFrom，不校验 token 则假币 Locked 事件可骗过入账（fail-closed）。
        requireAddressTopic(topics, 1,
                requireTokenAddress(chain, request.getSourceChainId(), "LOCK", request.getSourceTxHash()),
                "token", request.getSourceTxHash());
        requireAddressTopic(topics, 2, request.getUserAddress(), "locker", request.getSourceTxHash());
        String data = normalizeHex(event.data());
        requireWordAddress(data, 0, request.getTargetAddress(), "recipient", request.getSourceTxHash());
        requireWordAmount(data, 1, request.getAmount(), "amount", request.getSourceTxHash());

        Long expectedTargetChainId = resolveEvmChainId(request.getTargetChainId());
        if (expectedTargetChainId == null) {
            throw new BridgeException("SOURCE_TX_CHAIN_MISMATCH",
                    "无法解析目标链 chainId，拒绝入账: targetChainId=" + request.getTargetChainId()
                            + ", txHash=" + request.getSourceTxHash());
        }
        requireWordAmount(data, 2, expectedTargetChainId, "targetChainId",
                request.getSourceTxHash());

        log.info("[BridgeVerify] LOCK verified: chain={}, txHash={}, amount={}, confirmations={}",
                request.getSourceChainId(), request.getSourceTxHash(),
                request.getAmount(), receipt.confirmations());
    }

    /**
     * 校验 BURN 请求对应的目标链销毁交易。
     *
     * <p>销毁发生在 {@code targetChainId} 指定的链上，因此回执从该链读取。</p>
     */
    public void verifyBurn(BurnRequest request) {
        if (!properties.isEnabled()) {
            return;
        }
        BridgeChainProperties.Chain chain = requireChain(request.getTargetChainId(), "BURN");
        String contract = chain.getTargetContractAddress() != null
                && !chain.getTargetContractAddress().isBlank()
                ? chain.getTargetContractAddress()
                : requireContract(chain.getContractAddress(), request.getTargetChainId(), "BURN");
        // 代币地址未配置时 fail-fast（不发起 RPC）——事件 token 校验的前置条件。
        requireTokenAddress(chain, request.getTargetChainId(), "BURN", request.getSourceTxHash());
        SourceTxReceipt receipt = loadAndCheck(receiptReader, chain, request.getSourceTxHash());
        SourceTxReceipt.SourceEvent event = requireEvent(receipt, contract,
                properties.getBurnEventTopic(), "Burned", request.getSourceTxHash());

        List<String> topics = event.topics() == null ? List.of() : event.topics();
        // Burned(address indexed token, address indexed burner, address targetRecipient,
        //        uint256 amount, bytes32 indexed nonce)
        // topics[1] = token：与 LOCK 同理，假币 Burned 不可通过校验（fail-closed）。
        requireAddressTopic(topics, 1,
                requireTokenAddress(chain, request.getTargetChainId(), "BURN", request.getSourceTxHash()),
                "token", request.getSourceTxHash());
        requireAddressTopic(topics, 2, request.getUserAddress(), "burner", request.getSourceTxHash());
        String data = normalizeHex(event.data());
        requireWordAddress(data, 0, request.getTargetAddress(), "targetRecipient",
                request.getSourceTxHash());
        requireWordAmount(data, 1, request.getAmount(), "amount", request.getSourceTxHash());

        log.info("[BridgeVerify] BURN verified: chain={}, txHash={}, amount={}, confirmations={}",
                request.getTargetChainId(), request.getSourceTxHash(),
                request.getAmount(), receipt.confirmations());
    }

    // ==================== 内部校验 ====================

    private SourceTxReceipt loadAndCheck(SourceChainReceiptReader reader,
                                         BridgeChainProperties.Chain chain, String txHash) {
        SourceTxReceipt receipt = reader.fetchReceipt(chain.getRpcEndpoint(), txHash,
                properties.getMinConfirmations());
        if (!receipt.success()) {
            throw new BridgeException("SOURCE_TX_FAILED",
                    "源链交易执行失败（status=0），拒绝入账: " + txHash);
        }
        if (receipt.confirmations() < properties.getMinConfirmations()) {
            throw new BridgeException("SOURCE_TX_NOT_FINAL",
                    "源链交易确认数不足: " + receipt.confirmations()
                            + " < " + properties.getMinConfirmations() + ", txHash=" + txHash);
        }
        return receipt;
    }

    private static SourceTxReceipt.SourceEvent requireEvent(SourceTxReceipt receipt,
                                                             String contract,
                                                             String topic,
                                                             String eventName,
                                                             String txHash) {
        if (!addressEquals(receipt.to(), contract)) {
            throw new BridgeException("SOURCE_TX_WRONG_CONTRACT",
                    "源链交易目标不是桥合约: to=" + receipt.to()
                            + ", expected=" + contract + ", txHash=" + txHash);
        }
        String expectedTopic = normalizeHex(topic);
        for (SourceTxReceipt.SourceEvent event : receipt.events()) {
            if (!addressEquals(event.address(), contract)) {
                continue;
            }
            List<String> topics = event.topics();
            if (topics == null || topics.isEmpty()) {
                continue;
            }
            if (normalizeHex(topics.get(0)).equals(expectedTopic)) {
                return event;
            }
        }
        throw new BridgeException("SOURCE_TX_EVENT_MISSING",
                "源链回执缺少 " + eventName + " 事件: txHash=" + txHash);
    }

    private BridgeChainProperties.Chain requireChain(String chainId, String op) {
        BridgeChainProperties.Chain chain = resolveChain(chainId);
        if (chain == null) {
            throw new BridgeException("SOURCE_CHAIN_UNSUPPORTED",
                    op + " 源链未配置，拒绝入账: chainId=" + chainId);
        }
        if (chain.getRpcEndpoint() == null || chain.getRpcEndpoint().isBlank()) {
            throw new BridgeException("SOURCE_CHAIN_NOT_CONFIGURED",
                    op + " 源链 RPC 未配置，拒绝入账: chainId=" + chainId);
        }
        return chain;
    }

    private BridgeChainProperties.Chain resolveChain(String chainId) {
        if (chainId == null) {
            return null;
        }
        return switch (chainId.toLowerCase(Locale.ROOT)) {
            case "ethereum", "eth" -> chainProperties.getEthereum();
            case "bsc", "bnb" -> chainProperties.getBsc();
            case "polygon" -> chainProperties.getPolygon();
            case "avalanche", "avax" -> chainProperties.getAvalanche();
            default -> null;
        };
    }

    private Long resolveEvmChainId(String chainIdOrName) {
        if (chainIdOrName == null || chainIdOrName.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(chainIdOrName.trim());
        } catch (NumberFormatException ignored) {
            // 非数字，按链名查配置
        }
        BridgeChainProperties.Chain chain = resolveChain(chainIdOrName);
        return chain == null ? null : chain.getEvmChainId();
    }

    private static String requireContract(String contract, String chainId, String op) {
        if (contract == null || contract.isBlank()) {
            throw new BridgeException("SOURCE_CONTRACT_NOT_CONFIGURED",
                    op + " 未配置源链桥合约地址，拒绝入账: chainId=" + chainId);
        }
        return contract;
    }

    /**
     * Locked/Burned 事件的 topics[1] 是 indexed token 地址（见各事件签名注释）。
     * 必须与链配置的 NEX 代币合约地址一致；链未配置 nexus-token-address 时
     * 直接拒绝（fail-closed）——否则任意 ERC20 的 lock/burn 事件都能通过校验。
     */
    private static String requireTokenAddress(BridgeChainProperties.Chain chain,
                                              String chainId, String op, String txHash) {
        String token = chain.getNexusTokenAddress();
        if (token == null || token.isBlank()) {
            throw new BridgeException("SOURCE_TX_TOKEN_UNCONFIGURED",
                    "链配置缺少 nexus-token-address，无法校验事件代币地址（fail-closed）: "
                            + "op=" + op + ", chainId=" + chainId + ", txHash=" + txHash);
        }
        return token;
    }

    private static void requireAddressTopic(List<String> topics, int index,
                                            String expected, String field, String txHash) {
        String actual = index < topics.size() ? topics.get(index) : null;
        String actualAddress = actual == null || actual.length() < 42
                ? null
                : "0x" + normalizeHex(actual).substring(24);
        if (!addressEquals(actualAddress, expected)) {
            throw new BridgeException("SOURCE_TX_FIELD_MISMATCH",
                    "源链事件 " + field + " 不匹配: actual=" + actualAddress
                            + ", expected=" + expected + ", txHash=" + txHash);
        }
    }

    private static void requireWordAddress(String data, int wordIndex, String expected,
                                           String field, String txHash) {
        String word = readWord(data, wordIndex, field, txHash);
        String actual = "0x" + word.substring(24);
        if (!addressEquals(actual, expected)) {
            throw new BridgeException("SOURCE_TX_FIELD_MISMATCH",
                    "源链事件 " + field + " 不匹配: actual=" + actual
                            + ", expected=" + expected + ", txHash=" + txHash);
        }
    }

    private static void requireWordAmount(String data, int wordIndex, long expected,
                                          String field, String txHash) {
        String word = readWord(data, wordIndex, field, txHash);
        BigInteger actual = new BigInteger(word, 16);
        if (!actual.equals(BigInteger.valueOf(expected))) {
            throw new BridgeException("SOURCE_TX_FIELD_MISMATCH",
                    "源链事件 " + field + " 不匹配: actual=" + actual
                            + ", expected=" + expected + ", txHash=" + txHash);
        }
    }

    private static String readWord(String data, int wordIndex, String field, String txHash) {
        String hex = normalizeHex(data);
        int start = wordIndex * 64;
        if (hex.length() < start + 64) {
            throw new BridgeException("SOURCE_TX_EVENT_MALFORMED",
                    "源链事件 data 长度不足，无法校验 " + field + ": txHash=" + txHash);
        }
        return hex.substring(start, start + 64);
    }

    private static boolean addressEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return normalizeAddress(left).equals(normalizeAddress(right));
    }

    /** 地址归一化：去 0x、小写、左侧补零到 40 位（非 EVM 长度原样保留，必然不相等）。 */
    private static String normalizeAddress(String address) {
        String hex = normalizeHex(address);
        if (hex.length() > 40) {
            return hex;
        }
        return "0".repeat(40 - hex.length()) + hex;
    }

    private static String normalizeHex(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("0x") ? trimmed.substring(2) : trimmed;
    }
}
