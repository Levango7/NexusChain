package org.nexus.signing.mpc.whitelist;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * DB 版白名单存储（{@code mpc_address_whitelist} 表，V6）——prod 权威实现。
 *
 * <p>地址统一小写归一化后作为主键：EVM 地址大小写不敏感（checksum 大小写
 * 只是展示校验），大小写混用会造成"登记了却匹配不上"的隐性故障。</p>
 *
 * <p>读路径 {@link #contains} 是每次转账受理一次的 {@code existsById}，
 * 不再叠进程内缓存——白名单撤销必须立刻生效，缓存一致性不值这点性能。</p>
 */
@Component
public class JpaAddressWhitelistStore implements AddressWhitelistStore {

    private static final Logger log = LoggerFactory.getLogger(JpaAddressWhitelistStore.class);

    private final MpcAddressWhitelistRepository repository;

    public JpaAddressWhitelistStore(MpcAddressWhitelistRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    @Override
    public boolean contains(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        return repository.existsById(normalize(address));
    }

    @Override
    public List<Entry> list() {
        return repository.findAll().stream().map(JpaAddressWhitelistStore::toEntry).toList();
    }

    /**
     * upsert：已存在时只更新 label（created_at/created_by 保留首次登记痕迹），
     * 不存在时新建。
     */
    @Override
    @Transactional
    public Entry add(String address, String label, String operator) {
        String normalized = normalize(Objects.requireNonNull(address, "address"));
        MpcAddressWhitelistEntity entity = repository.findById(normalized).orElseGet(() -> {
            MpcAddressWhitelistEntity created = new MpcAddressWhitelistEntity(normalized);
            created.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            created.setCreatedBy(operator);
            return created;
        });
        if (label != null && !label.isBlank()) {
            entity.setLabel(label.trim());
        }
        repository.save(entity);
        log.info("MPC whitelist upsert: address={}, label={}, operator={}",
                normalized, entity.getLabel(), entity.getCreatedBy());
        return toEntry(entity);
    }

    @Override
    @Transactional
    public boolean remove(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String normalized = normalize(address);
        if (!repository.existsById(normalized)) {
            return false;
        }
        repository.deleteById(normalized);
        log.info("MPC whitelist removed: address={}", normalized);
        return true;
    }

    private static String normalize(String address) {
        return address.trim().toLowerCase(Locale.ROOT);
    }

    private static Entry toEntry(MpcAddressWhitelistEntity entity) {
        return new Entry(entity.getAddress(), entity.getLabel(),
                entity.getCreatedBy(), entity.getCreatedAt());
    }
}
