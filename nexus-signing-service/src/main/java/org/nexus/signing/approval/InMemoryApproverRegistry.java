package org.nexus.signing.approval;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 内存版审批人登记——仅供单元测试 / 无 Spring 容器的构造场景。
 *
 * <p><b>不注册为 Spring bean</b>：prod/dev 的权威实现是 {@link JpaApproverRegistry}
 * （DB 共享、重启不丢）。若两者同时是 bean，注入会歧义，且有人可能误用内存版上线
 * ⇒ 3 个副本各持一份名单，"在 pod A 登记、在 pod B 被拒"。</p>
 */
public class InMemoryApproverRegistry implements ApproverRegistry {

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    @Override
    public boolean contains(String approver) {
        String normalized = normalize(approver);
        return normalized != null && entries.containsKey(normalized);
    }

    @Override
    public List<Entry> list() {
        return List.copyOf(entries.values());
    }

    @Override
    public Entry add(String approver, String label, String operator) {
        String normalized = normalize(approver);
        if (normalized == null) {
            throw new IllegalArgumentException("approver is required");
        }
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
    public boolean remove(String approver) {
        String normalized = normalize(approver);
        return normalized != null && entries.remove(normalized) != null;
    }

    /** JWT subject 大小写敏感，只裁首尾空白（与地址白名单的小写归一化刻意不同）。 */
    private static String normalize(String approver) {
        return approver == null || approver.isBlank() ? null : approver.trim();
    }
}
