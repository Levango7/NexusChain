package org.nexus.signing.approval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * DB 版审批人登记（{@code signing_approval_approver} 表，V7）——prod 权威实现。
 *
 * <p>标识只裁首尾空白、<b>不小写化</b>：JWT subject 大小写敏感，把
 * {@code Alice@nexus} 与 {@code alice@nexus} 合并成一行会让"登记了却匹配不上"
 * 变成"登记了却把别人放进来"，两种方向的错误都不能接受。</p>
 *
 * <p>读路径 {@link #contains} 是每次审批决策一次的 {@code existsById}，
 * 不叠进程内缓存——撤销审批资格必须立刻生效（尤其离职场景），
 * 缓存一致性不值这点性能。</p>
 */
@Component
public class JpaApproverRegistry implements ApproverRegistry {

    private static final Logger log = LoggerFactory.getLogger(JpaApproverRegistry.class);

    private final SigningApprovalApproverRepository repository;

    public JpaApproverRegistry(SigningApprovalApproverRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    @Override
    public boolean contains(String approver) {
        if (approver == null || approver.isBlank()) {
            return false;
        }
        return repository.existsById(approver.trim());
    }

    @Override
    public List<Entry> list() {
        return repository.findAll().stream().map(JpaApproverRegistry::toEntry).toList();
    }

    /**
     * upsert：已存在时只更新 label（created_at/created_by 保留首次登记痕迹），
     * 不存在时新建。
     */
    @Override
    @Transactional
    public Entry add(String approver, String label, String operator) {
        String normalized = Objects.requireNonNull(approver, "approver").trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("approver is required");
        }
        SigningApprovalApproverEntity entity = repository.findById(normalized).orElseGet(() -> {
            SigningApprovalApproverEntity created = new SigningApprovalApproverEntity(normalized);
            created.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            created.setCreatedBy(operator);
            return created;
        });
        if (label != null && !label.isBlank()) {
            entity.setLabel(label.trim());
        }
        repository.save(entity);
        log.info("审批人登记 upsert: approver={}, label={}, operator={}",
                normalized, entity.getLabel(), entity.getCreatedBy());
        return toEntry(entity);
    }

    @Override
    @Transactional
    public boolean remove(String approver) {
        if (approver == null || approver.isBlank()) {
            return false;
        }
        String normalized = approver.trim();
        if (!repository.existsById(normalized)) {
            return false;
        }
        repository.deleteById(normalized);
        log.info("审批人资格撤销: approver={}", normalized);
        return true;
    }

    private static Entry toEntry(SigningApprovalApproverEntity entity) {
        return new Entry(entity.getApprover(), entity.getLabel(),
                entity.getCreatedBy(), entity.getCreatedAt());
    }
}
