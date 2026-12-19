package org.nexus.consensus.finality;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nexus.consensus.finality.persistence.FinalityStateStore;
import org.nexus.consensus.finality.persistence.InMemoryFinalityStateStore;
import org.nexus.consensus.pos.StakingService;
import org.nexus.consensus.pos.StakingServiceImpl;
import org.nexus.consensus.pos.Validator;
import org.nexus.consensus.pos.ValidatorRegistry;
import org.nexus.consensus.pos.ValidatorStatus;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-1 专项：最终性状态持久化与重启恢复。
 *
 * <p>验证节点重启后（新 FinalityGadget 实例 + 同一存储），
 * 已最终化的检查点不丢失——这是"已确认不可逆结算"的诚信底线。</p>
 */
class FinalityStatePersistenceTest {

    private static final byte[] CP1 = new byte[]{1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
    private static final byte[] CP2 = new byte[]{9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9};

    private ValidatorRegistry registry;
    private StakingService staking;

    /** P0-1 修复后：投票必须携带与注册表一致的 Ed25519 公钥+真实签名才能计票。 */
    private final Map<String, org.nexus.crypto.ed25519.Ed25519KeyPair> validatorKeys = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        validatorKeys.clear();
        registry = new ValidatorRegistry(new BigDecimal("100"), 100);
        staking = new StakingServiceImpl();
        injectRegistryIntoStaking();
        addValidator("v1", 300);
        addValidator("v2", 300);
        addValidator("v3", 300);
    }

    private void injectRegistryIntoStaking() {
        injectRegistryIntoStaking(staking, registry);
    }

    private void injectRegistryIntoStaking(StakingService targetStaking, ValidatorRegistry targetRegistry) {
        try {
            var f = StakingServiceImpl.class.getDeclaredField("validatorRegistry");
            f.setAccessible(true);
            f.set(targetStaking, targetRegistry);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void addValidator(String addr, int stake) {
        org.nexus.crypto.ed25519.Ed25519KeyPair kp = org.nexus.crypto.ed25519.Ed25519.generateKeyPair();
        validatorKeys.put(addr, kp);
        registry.register(addr, org.apache.commons.codec.binary.Hex.encodeHexString(
                kp.getPublicKey().getEncoded()), new BigDecimal(stake), 0.1);
        Validator v = registry.getValidator(addr);
        v.setStatus(ValidatorStatus.ACTIVE);
        staking.stake(addr, new BigDecimal(stake));
    }

    /**
     * 构造带真实 Ed25519 签名与公钥的投票（P0-1 审计修复后对齐生产路径）。
     * 载荷格式与 {@link Vote#signingPayload()} 一致：epoch(8B BE) || checkpointHash。
     */
    private Vote vote(String validator, long epoch, byte[] cp) {
        org.nexus.crypto.ed25519.Ed25519KeyPair kp = validatorKeys.get(validator);
        if (kp == null) {
            throw new IllegalStateException("validator not registered: " + validator);
        }
        byte[] payload = ByteBuffer.allocate(8 + cp.length).putLong(epoch).put(cp).array();
        byte[] pub = kp.getPublicKey().getEncoded();
        try {
            byte[] sig = kp.getPrivateKey().sign(payload);
            return new Vote(epoch, cp, validator, sig, pub);
        } catch (Exception e) {
            throw new RuntimeException("Ed25519 signing failed", e);
        }
    }

    @Test
    void finalizedCheckpointSurvivesNodeRestart() {
        FinalityStateStore store = new InMemoryFinalityStateStore();

        // 第一个"节点"：达成 epoch1 最终化
        FinalityGadget node1 = new FinalityGadget(registry, staking, store);
        node1.submitVote(vote("v1", 1, CP1));
        node1.submitVote(vote("v2", 1, CP1));
        assertTrue(node1.isFinalized(1, CP1), "2/3 权重后 epoch1 应最终化");

        // 模拟节点重启：新实例 + 同一持久化存储
        FinalityGadget node2 = new FinalityGadget(registry, staking, store);

        assertTrue(node2.isFinalized(1, CP1), "重启后已最终化检查点必须不丢失");
        FinalityRecord rec = node2.getFinality(1, CP1);
        assertEquals(new BigDecimal("600"), rec.getVotedWeight(), "恢复后投票权重一致");
        assertEquals(67, rec.progressPercent());
    }

    @Test
    void voteRecordsRestoredForEquivocationContinuity() {
        FinalityStateStore store = new InMemoryFinalityStateStore();

        // 节点 1 收到部分投票并最终化
        FinalityGadget node1 = new FinalityGadget(registry, staking, store);
        node1.submitVote(vote("v1", 1, CP1));
        node1.submitVote(vote("v2", 1, CP1));
        node1.submitVote(vote("v3", 1, CP1));

        // 节点 2（重启）：v1 对同一 epoch 投不同检查点 → 应被识别为双签（非活跃投票被拒）
        FinalityGadget node2 = new FinalityGadget(registry, staking, store);
        node2.submitVote(vote("v1", 1, CP2));

        // v1 的 CP1 投票从 store 恢复，CP2 投票 → 双签检测（无 slash 服务时仅记录证据）
        assertFalse(node2.getDetectedEquivocations().isEmpty(),
                "重启后双签证据链路不应断裂");
        // epoch1 不因 CP2 的混入而受影响：CP1 仍最终化
        assertTrue(node2.isFinalized(1, CP1));
    }

    @Test
    void restoredWeightSelfHealsAfterStakingBootstrap() {
        FinalityStateStore store = new InMemoryFinalityStateStore();
        FinalityGadget node1 = new FinalityGadget(registry, staking, store);
        node1.submitVote(vote("v1", 1, CP1));
        node1.submitVote(vote("v2", 1, CP1));
        assertTrue(node1.isFinalized(1, CP1));

        // 模拟 Spring 重启早期：FinalityGadget 先构造，验证人/质押账本尚未装载。
        ValidatorRegistry emptyRegistry = new ValidatorRegistry(new BigDecimal("100"), 100);
        StakingService emptyStaking = new StakingServiceImpl();
        injectRegistryIntoStaking(emptyStaking, emptyRegistry);
        FinalityGadget node2 = new FinalityGadget(emptyRegistry, emptyStaking, store);
        assertTrue(node2.isFinalized(1, CP1), "最终化事实应先恢复");
        assertEquals(0, node2.getFinality(1, CP1).getVotedWeight().longValue(),
                "质押未装载时权重暂为 0");

        // StakingService 完成自举后，查询路径应按已恢复的 voters 自愈权重。
        for (String addr : new String[]{"v1", "v2"}) {
            var kp = validatorKeys.get(addr);
            emptyRegistry.register(addr,
                    org.apache.commons.codec.binary.Hex.encodeHexString(kp.getPublicKey().getEncoded()),
                    new BigDecimal("300"), 0.1);
            Validator v = emptyRegistry.getValidator(addr);
            v.setStatus(ValidatorStatus.ACTIVE);
            emptyStaking.stake(addr, new BigDecimal("300"));
        }

        FinalityRecord healed = node2.getEpochProgress(1);
        assertNotNull(healed);
        assertEquals(new BigDecimal("600"), healed.getVotedWeight(), "恢复后权重应自愈");
        assertTrue(healed.isFinalized());
    }

    @Test
    void noVotesNoRestoration() {
        FinalityStateStore store = new InMemoryFinalityStateStore();
        FinalityGadget fresh = new FinalityGadget(registry, staking, store);
        assertFalse(fresh.isFinalized(1, CP1));
        assertEquals(0, fresh.getEpochProgress(1) == null ? 0 : fresh.getEpochProgress(1).getVotedWeight().longValue());
    }
}
