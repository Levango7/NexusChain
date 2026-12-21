package org.nexus.bridge.verification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Hash;

/**
 * 源链入账验证配置（P0：桥不验源链修复）。
 *
 * <p>背景：{@code lock}/{@code burn} 此前只信任调用方传入的 {@code sourceTxHash}，
 * 仅做去重，不校验源链上是否真的发生了对应金额、收款人、目标链的锁定/销毁事件。
 * 攻击者可以伪造一个从未上链的 hash 直接触发目标链 mint/unlock。</p>
 *
 * <p>本配置控制入账前的源链回执校验。生产必须保持 {@code enabled=true}；
 * 仅在本地无真实链的沙箱/单测装配中允许关闭。</p>
 */
@Component
@ConfigurationProperties(prefix = "nexus.bridge.source-verification")
public class BridgeSourceVerificationProperties {

    /** BridgeSource.Locked(address,address,address,uint256,uint256,bytes32) 的事件签名。 */
    public static final String LOCKED_EVENT_SIGNATURE =
            "Locked(address,address,address,uint256,uint256,bytes32)";

    /** BridgeTarget.Burned(address,address,address,uint256,bytes32) 的事件签名。 */
    public static final String BURNED_EVENT_SIGNATURE =
            "Burned(address,address,address,uint256,bytes32)";

    /** 是否在 lock/burn 入账前校验源链回执。生产必须为 true。 */
    private boolean enabled = true;

    /** 源链交易需要达到的确认数（回执块之后的区块数 + 1）。 */
    private int minConfirmations = 12;

    /** Locked 事件 topic0，默认由事件签名计算，可覆盖以适配合约升级。 */
    private String lockEventTopic = Hash.sha3String(LOCKED_EVENT_SIGNATURE);

    /** Burned 事件 topic0，默认由事件签名计算，可覆盖以适配合约升级。 */
    private String burnEventTopic = Hash.sha3String(BURNED_EVENT_SIGNATURE);

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getMinConfirmations() { return minConfirmations; }
    public void setMinConfirmations(int minConfirmations) { this.minConfirmations = minConfirmations; }

    public String getLockEventTopic() { return lockEventTopic; }
    public void setLockEventTopic(String lockEventTopic) { this.lockEventTopic = lockEventTopic; }

    public String getBurnEventTopic() { return burnEventTopic; }
    public void setBurnEventTopic(String burnEventTopic) { this.burnEventTopic = burnEventTopic; }
}
