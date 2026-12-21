package org.nexus.signing.mpc.whitelist;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 内存版白名单存储——仅供单元测试 / 无 Spring 容器的构造场景。
 *
 * <p><b>不注册为 Spring bean</b>：prod/dev 的权威实现是
 * {@link JpaAddressWhitelistStore}（DB 共享、重启不丢）；若两者同时是 bean，
 * 依赖注入就会歧义，且有人可能误用内存版上线（3 副本各自不同白名单）。</p>
 */
public class InMemoryAddressWhitelistStore implements AddressWhitelistStore {

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    @Override
    public boolean contains(String address) {
        return address != null && !address.isBlank() && entries.containsKey(normalize(address));
    }

    @Override
    public List<Entry> list() {
        return List.copyOf(entries.values());
    }

    @Override
    public Entry add(String address, String label, String operator) {
        String normalized = normalize(address);
        Entry previous = entries.get(normalized);
        String effectiveLabel = (label == null || label.isBlank())
                ? (previous == null ? null : previous.label())
                : label.trim();
        Entry entry = new Entry(normalized, effectiveLabel,
                previous == null ? operator : previous.createdBy(),
                previous == null ? LocalDateTime.now(ZoneOffset.UTC) : previous.createdAt());
        entries.put(normalized, entry);
        return entry;
    }

    @Override
    public boolean remove(String address) {
        return address != null && entries.remove(normalize(address)) != null;
    }

    private static String normalize(String address) {
        return address.trim().toLowerCase(Locale.ROOT);
    }
}
