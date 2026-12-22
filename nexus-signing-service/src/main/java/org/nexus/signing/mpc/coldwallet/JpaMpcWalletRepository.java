package org.nexus.signing.mpc.coldwallet;

import com.google.gson.Gson;
import org.nexus.signing.mpc.MpcWallet;
import org.nexus.signing.mpc.persistence.MpcWalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * DB 版钱包仓储（{@code mpc_wallet} 表，V9）——prod 权威实现。
 *
 * <p>bean 名故意取 {@code jpaMpcWalletRepository}：{@code InMemoryMpcWalletRepository}
 * 上的 {@code @ConditionalOnMissingBean(name = "jpaMpcWalletRepository")} 正是为它预留的。
 * 组件扫描顺序不保证条件先于内存 bean 求值，故再加 {@link Primary} 保证按类型注入时
 * 一定选中 DB 实现。</p>
 *
 * <p>为什么要持久化钱包：此前钱包只在 {@code ColdWalletMultiSigService.wallets}
 * 内存表里，重启后所有钱包报 "unknown MPC wallet"，只有 ADMIN 手工重跑 DKG
 * 才能恢复（引擎侧份额还在，仪式是幂等的，但不应把恢复责任推给人工）。
 * 注意：这里只存公开元数据，私钥份额仍在引擎侧。</p>
 */
@Repository("jpaMpcWalletRepository")
@Primary
public class JpaMpcWalletRepository implements MpcWalletRepository {

    private static final Logger log = LoggerFactory.getLogger(JpaMpcWalletRepository.class);
    private static final Gson GSON = new Gson();

    private final MpcWalletJpaRepository repository;

    public JpaMpcWalletRepository(MpcWalletJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    @Override
    public MpcWallet save(MpcWallet wallet) {
        Objects.requireNonNull(wallet, "wallet");
        Objects.requireNonNull(wallet.getWalletId(), "walletId");
        repository.save(toEntity(wallet));
        return wallet;
    }

    @Override
    public Optional<MpcWallet> findById(String walletId) {
        if (walletId == null) {
            return Optional.empty();
        }
        return repository.findById(walletId).map(JpaMpcWalletRepository::toWallet);
    }

    @Override
    public List<MpcWallet> findAll() {
        return repository.findAll().stream().map(JpaMpcWalletRepository::toWallet).toList();
    }

    @Override
    public List<MpcWallet> findByParticipant(String participantId) {
        if (participantId == null) {
            return List.of();
        }
        // 钱包数量是个位数级（每笔 DKG 建一个），全表过滤比给 JSON 列造索引更实在。
        List<MpcWallet> result = new ArrayList<>();
        for (MpcWallet w : findAll()) {
            if (w.getParticipants() != null && w.getParticipants().contains(participantId)) {
                result.add(w);
            }
        }
        return result;
    }

    @Override
    public void deleteById(String walletId) {
        repository.deleteById(walletId);
        log.info("MPC wallet deleted from DB: walletId={}", walletId);
    }

    @Override
    public boolean existsById(String walletId) {
        return walletId != null && repository.existsById(walletId);
    }

    private static MpcWalletEntity toEntity(MpcWallet w) {
        MpcWalletEntity e = new MpcWalletEntity(w.getWalletId());
        e.setParticipantsJson(GSON.toJson(w.getParticipants() == null ? List.of() : w.getParticipants()));
        e.setThreshold(w.getThreshold() == null ? 0 : w.getThreshold());
        e.setPublicKey(w.getPublicKey());
        e.setStatus(w.getStatus() == null ? MpcWallet.WalletStatus.ACTIVE.name() : w.getStatus().name());
        e.setCreatedAt(w.getCreatedAt());
        e.setLastRotatedAt(w.getLastRotatedAt());
        e.setLabel(w.getLabel());
        return e;
    }

    private static MpcWallet toWallet(MpcWalletEntity e) {
        MpcWallet w = new MpcWallet();
        w.setWalletId(e.getWalletId());
        w.setParticipants(decodeParticipants(e.getParticipantsJson()));
        w.setThreshold(e.getThreshold());
        w.setPublicKey(e.getPublicKey());
        w.setStatus(parseStatus(e.getStatus()));
        w.setCreatedAt(e.getCreatedAt());
        w.setLastRotatedAt(e.getLastRotatedAt());
        w.setLabel(e.getLabel());
        return w;
    }

    private static List<String> decodeParticipants(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        String[] ids = GSON.fromJson(json, String[].class);
        return ids == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(ids));
    }

    private static MpcWallet.WalletStatus parseStatus(String status) {
        if (status == null) {
            return MpcWallet.WalletStatus.ACTIVE;
        }
        try {
            return MpcWallet.WalletStatus.valueOf(status);
        } catch (IllegalArgumentException ex) {
            log.warn("Unknown MPC wallet status in DB, defaulting to FROZEN: {}", status);
            return MpcWallet.WalletStatus.FROZEN;
        }
    }
}
