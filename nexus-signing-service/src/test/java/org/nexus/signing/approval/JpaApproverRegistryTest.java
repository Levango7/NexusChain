package org.nexus.signing.approval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link JpaApproverRegistry} 单元测试（纯 Mockito，不起 Spring 上下文）。
 *
 * <p>重点断言：只裁首尾空白、<b>不小写化</b>（JWT subject 大小写敏感，与
 * {@code JpaAddressWhitelistStore} 的地址归一化刻意相反）、upsert 保留首次登记痕迹、
 * 撤销幂等。</p>
 */
@ExtendWith(MockitoExtension.class)
class JpaApproverRegistryTest {

    private static final String APPROVER = "Alice@nexus";

    @Mock
    private SigningApprovalApproverRepository repository;

    private JpaApproverRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new JpaApproverRegistry(repository);
    }

    @Test
    @DisplayName("contains：裁掉首尾空白，但不做大小写归一化")
    void containsTrimsButKeepsCase() {
        when(repository.existsById(APPROVER)).thenReturn(true);

        assertTrue(registry.contains("  " + APPROVER + "  "));
        assertFalse(registry.contains("alice@nexus"), "查询侧不得把标识小写化");

        verify(repository).existsById(APPROVER);
        verify(repository).existsById("alice@nexus");
    }

    @Test
    @DisplayName("contains：null / 空白 → false，且不查库")
    void containsNullReturnsFalseWithoutQuery() {
        assertFalse(registry.contains(null));
        assertFalse(registry.contains("   "));
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("add 新标识：新建实体，写 UTC 时间与操作人，label 去空白")
    void addNewEntryCreatesRow() {
        when(repository.findById(APPROVER)).thenReturn(Optional.empty());
        ArgumentCaptor<SigningApprovalApproverEntity> captor =
                ArgumentCaptor.forClass(SigningApprovalApproverEntity.class);

        ApproverRegistry.Entry entry = registry.add("  " + APPROVER + "  ", "  财务  ", "ops");

        verify(repository).save(captor.capture());
        SigningApprovalApproverEntity saved = captor.getValue();
        assertEquals(APPROVER, saved.getApprover(), "只裁空白，不改大小写");
        assertEquals("财务", saved.getLabel());
        assertEquals("ops", saved.getCreatedBy());
        assertNotNull(saved.getCreatedAt());
        assertEquals(APPROVER, entry.approver());
    }

    @Test
    @DisplayName("add 已存在：保留 created_at/created_by，只更新 label")
    void addExistingKeepsRegistrationTrace() {
        SigningApprovalApproverEntity existing = new SigningApprovalApproverEntity(APPROVER);
        LocalDateTime created = LocalDateTime.of(2026, 1, 1, 0, 0);
        existing.setCreatedAt(created);
        existing.setCreatedBy("first-admin");
        existing.setLabel("old");
        when(repository.findById(APPROVER)).thenReturn(Optional.of(existing));

        registry.add(APPROVER, "new-label", "second-admin");

        verify(repository).save(existing);
        assertEquals(created, existing.getCreatedAt());
        assertEquals("first-admin", existing.getCreatedBy());
        assertEquals("new-label", existing.getLabel());
    }

    @Test
    @DisplayName("add 空 label：不覆盖已有 label")
    void addBlankLabelKeepsExisting() {
        SigningApprovalApproverEntity existing = new SigningApprovalApproverEntity(APPROVER);
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        existing.setLabel("keep-me");
        when(repository.findById(APPROVER)).thenReturn(Optional.of(existing));

        registry.add(APPROVER, "   ", "ops");

        assertEquals("keep-me", existing.getLabel());
        verify(repository).save(existing);
    }

    @Test
    @DisplayName("add 空白标识 → IllegalArgumentException，不落库")
    void addBlankApproverRejected() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> registry.add("   ", null, "ops"));
        verify(repository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("remove 不存在：返回 false，不删库（幂等）")
    void removeMissingReturnsFalse() {
        when(repository.existsById(APPROVER)).thenReturn(false);
        assertFalse(registry.remove(APPROVER));
        verify(repository, never()).deleteById(anyString());
    }

    @Test
    @DisplayName("remove 存在：返回 true，按裁剪后的标识删除")
    void removeExistingDeletesByNormalizedKey() {
        when(repository.existsById(APPROVER)).thenReturn(true);
        assertTrue(registry.remove("  " + APPROVER + "  "));
        verify(repository).deleteById(APPROVER);
    }

    @Test
    @DisplayName("remove null → false，不查库")
    void removeNullReturnsFalse() {
        assertFalse(registry.remove(null));
        verifyNoInteractions(repository);
    }
}
