package org.nexus.consensus.finality.persistence;

import org.nexus.consensus.pos.StakingService;
import org.nexus.consensus.pos.ValidatorRegistry;
import org.nexus.db.JdbcUpsert;
import org.nexus.db.SchemaMeta;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;

/**
 * 验证人集合跨节点持久化（PLAN-001 步骤 5：落库重放）。
 *
 * <p>多节点共享同一 Postgres → 验证人集合写入共享表 {@code validators_synced}，
 * 实现：</p>
 * <ul>
 *   <li><b>写</b>：本节点自举注册 / 收到对端 validator-set 广播时写库（幂等 upsert）</li>
 *   <li><b>读（重放）</b>：节点启动时从库加载全部验证人 → 注册到 {@link ValidatorRegistry}，
 *       重启后即使广播时序错失也能恢复全网验证人集合</li>
 * </ul>
 */
@Component
public class ValidatorSetPersistence {

    private static final Logger log = LoggerFactory.getLogger(ValidatorSetPersistence.class);

    /** schema 版本（批次⑥ 第 7 项）：破坏性变更必须递增并携带迁移脚本（docs/db-schema-versioning.md）。 */
    public static final int SCHEMA_VERSION = 1;

    /** 版本登记用 store 标识。 */
    static final String STORE_NAME = "validator_set";

    private final JdbcTemplate jdbc;
    private final ValidatorRegistry validatorRegistry;
    /** PLAN-021：可选注入，用于把重放出来的质押额灌进本地账本。 */
    private final StakingService stakingService;

    public ValidatorSetPersistence(@Autowired(required = false) JdbcTemplate jdbc,
                                   @Autowired(required = false) ValidatorRegistry validatorRegistry) {
        this(jdbc, validatorRegistry, null);
    }

    /**
     * 完整构造（可注入 StakingService）。
     *
     * <p>PLAN-021：注入 {@link StakingService} 是为了让 {@link #replay()} 能把
     * **质押额**也灌进本地账本 —— 少了这一步，节点虽然知道"有这些验证人"，
     * 却在权重口径上只算自己（{@code getStake()} 只读本地账本），
     * 于是总权重偏小、永远达不到 2/3 阈值（3 节点验收实测：重启节点报 1000/3000）。</p>
     */
    @Autowired
    public ValidatorSetPersistence(@Autowired(required = false) JdbcTemplate jdbc,
                                   @Autowired(required = false) ValidatorRegistry validatorRegistry,
                                   @Autowired(required = false) StakingService stakingService) {
        this.jdbc = jdbc;
        this.validatorRegistry = validatorRegistry;
        this.stakingService = stakingService;
    }

    @PostConstruct
    public void init() {
        if (jdbc == null || validatorRegistry == null) {
            log.info("ValidatorSetPersistence disabled (no jdbc/registry)");
            return;
        }
        try {
            SchemaMeta.ensure(jdbc, STORE_NAME, SCHEMA_VERSION);
            jdbc.execute("CREATE TABLE IF NOT EXISTS validators_synced ("
                + "address VARCHAR(128) PRIMARY KEY, "
                + "public_key VARCHAR(256) NOT NULL, "
                + "stake_amount VARCHAR(64) NOT NULL, "
                + "updated_at BIGINT NOT NULL)");
            // PLAN-001 签名扩展（切片 2）：重放水位列（additive-only，PG / H2 均支持
            // ADD COLUMN IF NOT EXISTS）。存量行回填 0 → 首次签名消息（nonce=毫秒）恒新。
            try {
                jdbc.execute("ALTER TABLE validators_synced "
                        + "ADD COLUMN IF NOT EXISTS nonce BIGINT NOT NULL DEFAULT 0");
            } catch (RuntimeException e) {
                // 老库/异构方言的兜底：列可能已存在或方言不支持 IF NOT EXISTS。
                // 不影响注册路径本身（nonce 读写方法均有独立异常容忍）。
                log.warn("ValidatorSetPersistence: nonce column ensure skipped: {}", e.getMessage());
            }
            // 切片 4（回放签名语义）：存"收到/自签的原始签名载荷"（base64），全表回放时
            // 逐字节复用——解决"回放重建消息无签名 ⇒ enforce 模式下晚加入节点补不到历史"。
            try {
                jdbc.execute("ALTER TABLE validators_synced "
                        + "ADD COLUMN IF NOT EXISTS signed_payload TEXT");
            } catch (RuntimeException e) {
                log.warn("ValidatorSetPersistence: signed_payload column ensure skipped: {}", e.getMessage());
            }
            log.info("ValidatorSetPersistence: schema initialized");
            replay();
        } catch (SchemaMeta.MismatchException e) {
            // 版本不匹配必须 fail-fast（不吞没）；其余初始化异常保持既有容忍语义。
            log.error("ValidatorSetPersistence: {} — 拒绝启动", e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            log.error("ValidatorSetPersistence init failed: {}", e.getMessage());
        }
    }

    /** 启动重放：从共享表加载全部验证人注册到本地 Registry（幂等）。 */
    public void replay() {
        try {
            // 2026-10-22 修复（PLAN-020 3 节点验收实证）：此前在 RowCallbackHandler 里
            // 又调了一次 rs.next() —— 该回调是"**每行调用一次**"，内部再 next() 会把
            // 游标多推一行 ⇒ **隔行丢失**（3 个验证人只重放了 2 个，第 3 个被跳过）。
            // 后果：重启节点对"谁是 proposer"判断不完整 →
            //      "unknown proposer (validator set not synchronized)" →
            //      该节点无法采纳对端区块，永久卡在缺口高度（3 节点验收中实测：
            //      C 重启后追平停在 7766，每 30 秒重试一次）。
            // 与 JdbcFinalityStateStore.reload() 是同一类坑（那里已有注释留痕）。
            jdbc.query("SELECT address, public_key, stake_amount FROM validators_synced", rs -> {
                String addr = rs.getString("address");
                if (validatorRegistry.getValidator(addr) == null) {
                    boolean ok = validatorRegistry.register(
                            addr, rs.getString("public_key"),
                            new BigDecimal(rs.getString("stake_amount")), 0.1);
                    log.info("Validator replay: address={} registered={}", addr, ok);
                }
                // PLAN-021：质押额也必须进本地账本。
                // StakingService.getStake() 只读自己的账本（不回落注册表），
                // 所以只在注册表里补登记是不够的 —— 权重口径会把这些验证人算成 0，
                // 总权重偏小 ⇒ 永远达不到 2/3 阈值 ⇒ 本节点永远无法本地补最终化。
                // seedStake 只填空账本，不会覆盖已有质押 ✔（与广播路径 SyncManager 同一做法）。
                if (stakingService != null) {
                    stakingService.seedStake(addr, new BigDecimal(rs.getString("stake_amount")));
                }
            });
        } catch (RuntimeException e) {
            log.error("ValidatorSetPersistence replay failed: {}", e.getMessage());
        }
    }

    /** 写库（本节点自举注册 / 收到广播时调用；幂等 upsert）。 */
    public void upsert(String address, String publicKey, BigDecimal stakeAmount) {
        upsert(address, publicKey, stakeAmount, 0L);
    }

    /**
     * 写库（含重放水位）。
     *
     * <p>{@code nonce} 只增不减：{@code CASE WHEN nonce < ? THEN ? ELSE nonce END}
     * 保证乱序到达（旧 nonce 晚于新 nonce）不会把水位回退——与内存 watermark
     * 的 {@code max} 语义一致（PG / H2 均支持的普通 SQL，不依赖 GREATEST）。</p>
     */
    public void upsert(String address, String publicKey, BigDecimal stakeAmount, long nonce) {
        upsert(address, publicKey, stakeAmount, nonce, null);
    }

    /**
     * 写库（含重放水位与原始签名载荷）。
     *
     * <p>{@code signedPayloadBase64}（切片 4）：收到/自签的**原始 v2 载荷**
     * （含 nonce 与签名）的 base64。全表回放时逐字节复用（见
     * {@link #loadSignedPayloads(int)}），使回放消息同样可验签——这是
     * {@code enforce} 模式的启用前置。传 {@code null} 表示本次消息无签名
     * （或老调用方），此时用 {@code COALESCE} **保留**行内已存载荷，不清空。</p>
     */
    public void upsert(String address, String publicKey, BigDecimal stakeAmount, long nonce,
                       String signedPayloadBase64) {
        if (jdbc == null || address == null || publicKey == null || stakeAmount == null) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            String stake = stakeAmount.toPlainString();
            // 可移植 upsert：PostgreSQL / H2 均支持；避免 MERGE（H2 专有）与
            // ON CONFLICT DO UPDATE（H2 2.2.224 不支持，异常会被本方法 catch 吞掉）。
            JdbcUpsert.upsert(jdbc,
                    "UPDATE validators_synced SET public_key = ?, stake_amount = ?, updated_at = ?, "
                    + "nonce = CASE WHEN nonce < ? THEN ? ELSE nonce END, "
                    + "signed_payload = COALESCE(?, signed_payload) "
                    + "WHERE address = ?",
                    new Object[]{publicKey, stake, now, nonce, nonce, signedPayloadBase64, address},
                    "INSERT INTO validators_synced(address, public_key, stake_amount, updated_at, nonce, signed_payload) "
                    + "VALUES(?,?,?,?,?,?)",
                    new Object[]{address, publicKey, stake, now, nonce, signedPayloadBase64});
        } catch (RuntimeException e) {
            log.warn("Validator upsert failed: address={}, error={}", address, e.getMessage());
        }
    }

    /**
     * 载入已存的原始签名载荷（address → base64 载荷），供全表回放逐字节复用。
     *
     * <p>无库 / 读失败返回空 map（回放退化为旧的无签名重建路径，不阻断功能）。</p>
     */
    public java.util.Map<String, String> loadSignedPayloads(int limit) {
        if (jdbc == null) {
            return java.util.Collections.emptyMap();
        }
        try {
            return jdbc.query(
                    "SELECT address, signed_payload FROM validators_synced "
                    + "WHERE signed_payload IS NOT NULL LIMIT ?",
                    rs -> {
                        java.util.Map<String, String> m = new java.util.HashMap<>();
                        while (rs.next()) {
                            String a = rs.getString(1);
                            String p = rs.getString(2);
                            if (a != null && p != null && !p.isEmpty()) {
                                m.put(a, p);
                            }
                        }
                        return m;
                    },
                    limit);
        } catch (RuntimeException e) {
            log.warn("Validator loadSignedPayloads failed: {}", e.getMessage());
            return java.util.Collections.emptyMap();
        }
    }

    /**
     * 读取某地址已见最大 nonce（重放护栏水位）。无记录 / 库不可用返回 0。
     *
     * <p>调用方（SyncManager）通常与内存 watermark 取 max 再交给
     * {@code ValidatorSetMessageVerifier} 比较。</p>
     */
    public long lastNonce(String address) {
        if (jdbc == null || address == null) {
            return 0L;
        }
        try {
            Long v = jdbc.queryForObject(
                    "SELECT nonce FROM validators_synced WHERE address = ?", Long.class, address);
            return v == null ? 0L : v;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return 0L;
        } catch (RuntimeException e) {
            log.warn("Validator lastNonce read failed: address={}, error={}", address, e.getMessage());
            return 0L;
        }
    }

    /** 移除（验证人退出时）。 */
    public void remove(String address) {
        if (jdbc == null || address == null) return;
        try {
            jdbc.update("DELETE FROM validators_synced WHERE address=?", address);
        } catch (RuntimeException e) {
            log.warn("Validator remove failed: address={}, error={}", address, e.getMessage());
        }
    }
}
