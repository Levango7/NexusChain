package org.nexus.consensus.finality;

import org.apache.commons.codec.binary.Hex;
import org.nexus.consensus.pos.PosConsensusEngine;
import org.nexus.consensus.pos.StakingService;
import org.nexus.consensus.pos.Validator;
import org.nexus.consensus.pos.ValidatorRegistry;
import org.nexus.consensus.pos.ValidatorStatus;
import org.nexus.keystore.crypto.KeyPair;
import org.nexus.keystore.wallet.KeystoreAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 验证人节点启动引导器（NexFinality 多节点闭环的最后拼图）。
 *
 * <p><b>解决的问题</b>：{@link PosConsensusEngine} 默认生成<b>随机签名密钥</b>
 * （无 keystore 注入接线，README 自述为待办），且其 `propose()` 要求引擎公钥
 * 与某注册验证人对应，否则恒返回 null（拒绝出块）→ 无法真实出块 → 无法驱动
 * 最终性投票。</p>
 *
 * <p><b>方案</b>：应用启动就绪后，读取引擎的 {@code getSigningKeyPair()}，
 * 用其公钥推导本节点验证人地址，自动注册到 {@link ValidatorRegistry} 并质押
 * （自举为本节点验证人）。据此：</p>
 * <ul>
 *   <li>单节点：出块 → epoch 边界自动投票 → 100% 权重 → 立即 FINALIZED 闭环</li>
 *   <li>多节点：各节点自举注册 + P2P 广播投票加权 → 跨节点汇聚最终化</li>
 * </ul>
 *
 * <p>启用条件：{@code nexus.finality.self-register=true}（默认 true）且 pos 模式。
 * 尚未接入 keystore 文件加载（生产需将配置密钥替换随机密钥，见 ADR-031）。</p>
 */
@Component
@ConditionalOnProperty(name = "nexus.consensus.mode", havingValue = "pos")
public class ValidatorNodeBootstrapper implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(ValidatorNodeBootstrapper.class);

    private final PosConsensusEngine engine;
    private final ValidatorRegistry validatorRegistry;
    private final StakingService stakingService;
    private final FinalityCoordinator finalityCoordinator;
    private final org.nexus.p2p.PeerServer peerServer;
    private final org.nexus.consensus.finality.persistence.ValidatorSetPersistence validatorSetPersistence;
    private final boolean selfRegisterEnabled;
    private final BigDecimal selfStake;

    public ValidatorNodeBootstrapper(PosConsensusEngine engine,
                                     ValidatorRegistry validatorRegistry,
                                     StakingService stakingService,
                                     FinalityCoordinator finalityCoordinator,
                                     @org.springframework.beans.factory.annotation.Autowired(required = false)
                                     org.nexus.p2p.PeerServer peerServer,
                                     @org.springframework.beans.factory.annotation.Autowired(required = false)
                                     org.nexus.consensus.finality.persistence.ValidatorSetPersistence validatorSetPersistence,
                                     @Value("${nexus.finality.self-register:true}") boolean selfRegisterEnabled,
                                     @Value("${nexus.finality.self-stake:1000}") BigDecimal selfStake) {
        this.engine = engine;
        this.validatorRegistry = validatorRegistry;
        this.stakingService = stakingService;
        this.finalityCoordinator = finalityCoordinator;
        this.peerServer = peerServer;
        this.validatorSetPersistence = validatorSetPersistence;
        this.selfRegisterEnabled = selfRegisterEnabled;
        this.selfStake = selfStake;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!selfRegisterEnabled) {
            log.info("ValidatorNodeBootstrapper disabled (nexus.finality.self-register=false)");
            return;
        }
        KeyPair keyPair = engine.getSigningKeyPair();
        if (keyPair == null) {
            log.error("Self-register aborted: engine has no signing key pair");
            return;
        }
        String pubHex = Hex.encodeHexString(keyPair.getPublicKey().getBytes());
        String address = KeystoreAction.pubkeyToAddress(keyPair.getPublicKey().getBytes(), (byte) 0x01);

        // 幂等自举注册（已存在则跳过，但广播照常进行——全网需要认识本节点）
        if (validatorRegistry.getValidator(address) == null) {
            boolean ok = validatorRegistry.register(address, pubHex, selfStake, 0.1);
            if (!ok) {
                log.error("Self-register FAILED: address={} stake={}", address, selfStake);
                return;
            }
            Validator v = validatorRegistry.getValidator(address);
            if (v != null && v.getStatus() != ValidatorStatus.ACTIVE) {
                v.setStatus(ValidatorStatus.ACTIVE);
            }
        }
        // 注册表可能从 PG/快照恢复（validator 已存在），但 StakingService 账本为空；
        // seedStake 幂等填充，避免重复累加注册表里的初始质押。
        stakingService.seedStake(address, selfStake);
        // 点亮最终性投票链路：协调器需知道本节点地址才能对检查点投票
        if (finalityCoordinator != null) {
            finalityCoordinator.setSelfValidatorAddress(address);
            // P0-1 审计修复：注入投票签名密钥对（Ed25519，公钥=注册表登记的 pubHex）
            if (keyPair != null && keyPair.getPrivateKey() != null && keyPair.getPublicKey() != null) {
                finalityCoordinator.setVoteSigningKeyPair(
                        new org.nexus.crypto.ed25519.Ed25519PrivateKey(keyPair.getPrivateKey().getBytes()),
                        new org.nexus.crypto.ed25519.Ed25519PublicKey(keyPair.getPublicKey().getBytes()));
            }
        }
        // PLAN-001 签名扩展（切片 2）：对 add 载荷签名（Ed25519，规范串），
        // nonce 取毫秒时间戳（单调递增；重播同一载荷时保持不变——对端只应生效一次）。
        // 签名失败降级为无签名广播（不阻断启动；接收端按 v1 兼容路径处理）。
        long nonce = System.currentTimeMillis();
        String stakeStr = selfStake.toPlainString();
        String signature = null;
        try {
            byte[] priv = keyPair.getPrivateKey() == null ? null : keyPair.getPrivateKey().getBytes();
            if (priv != null) {
                signature = new org.nexus.sync.validator.ValidatorSetSignatureVerifier().sign(
                        org.nexus.consensus.finality.net.ValidatorSetCodec.canonicalSigningBytes(
                                org.nexus.consensus.finality.net.ValidatorSetCodec.ACTION_ADD,
                                address, pubHex, stakeStr, nonce),
                        org.apache.commons.codec.binary.Hex.encodeHexString(priv));
            }
        } catch (RuntimeException e) {
            log.warn("Validator-set signing failed (broadcast unsigned): {}", e.getMessage());
        }
        // PLAN-001 步骤 3：向 P2P 全网广播本节点验证人信息（跨节点同步）
        byte[] msg = org.nexus.consensus.finality.net.ValidatorSetCodec.encodeAdd(
                address, pubHex, stakeStr, nonce, signature);
        // PLAN-001 步骤 5：本节点验证人写入共享表（重启后全网可重放）；带 nonce 落库。
        // 切片 4：自签载荷原文落库——本节点参与对端全表回放时逐字节复用（enforce 前置）。
        if (validatorSetPersistence != null) {
            String storedPayload = signature == null
                    ? null : java.util.Base64.getEncoder().encodeToString(msg);
            validatorSetPersistence.upsert(address, pubHex, selfStake, nonce, storedPayload);
        }
        broadcastValidatorSet(msg);
        // 多次延迟重发（PLAN-009）：对端可能后启动/握手未完成，广播在连接建立前
        // 静默丢弃——单次 10s 重发不足（真机观察 B 未收 A 广播）。
        // 10s/30s/60s 三次覆盖不同启动时序的握手窗口。
        for (long delay : new long[]{10_000, 30_000, 60_000}) {
            long d = delay;
            new Thread(() -> {
                try {
                    Thread.sleep(d);
                } catch (InterruptedException ignored) {
                }
                broadcastValidatorSet(msg);
            }, "validator-set-rebroadcast-" + d).start();
        }

        log.info("✅ Self-registered as validator: address={} pub={} stake={} (finality coordinator armed, validator-set broadcast)",
                address, pubHex, selfStake);
    }

    /** 通过 P2P 广播验证人集合消息（TRANSACTIONS 通道旁路交易）。 */
    private void broadcastValidatorSet(byte[] payload) {
        if (peerServer == null) {
            log.warn("PeerServer not available; validator-set broadcast skipped (single-node mode)");
            return;
        }
        try {
            org.nexus.p2p.NexusChainOuterClass.Transaction tx = org.nexus.p2p.NexusChainOuterClass.Transaction.newBuilder()
                    .setTransactionType(org.nexus.p2p.NexusChainOuterClass.TransactionType.VOTE)
                    .setPayload(com.google.protobuf.ByteString.copyFrom(payload))
                    .build();
            org.nexus.p2p.NexusChainOuterClass.Transactions msg = org.nexus.p2p.NexusChainOuterClass.Transactions.newBuilder()
                    .addTransactions(tx)
                    .build();
            peerServer.broadcast(msg);
            log.info("Validator-set broadcast sent: {} bytes", payload.length);
        } catch (RuntimeException e) {
            log.warn("Validator-set broadcast failed: {}", e.getMessage());
        }
    }
}