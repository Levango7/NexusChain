package org.nexus.signing.mpc.whitelist;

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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link JpaAddressWhitelistStore} 单元测试（纯 Mockito，不起 Spring 上下文）。
 *
 * <p>重点断言：地址小写归一化（EVM checksum 大小写不敏感）、upsert 保留首次
 * 登记痕迹（created_at/created_by 不被后续登记覆盖）、撤销的幂等语义。</p>
 */
@ExtendWith(MockitoExtension.class)
class JpaAddressWhitelistStoreTest {

    /** checksum 混合大小写形态。 */
    private static final String MIXED = "0xAbCdEf0123456789aBcDeF0123456789AbCdEf01";
    /** 归一化后的存储形态。 */
    private static final String LOWER = MIXED.toLowerCase(java.util.Locale.ROOT);

    @Mock
    private MpcAddressWhitelistRepository repository;

    private JpaAddressWhitelistStore store;

    @BeforeEach
    void setUp() {
        store = new JpaAddressWhitelistStore(repository);
    }

    @Test
    @DisplayName("contains：大小写不敏感（查询前统一小写）")
    void containsIsCaseInsensitive() {
        when(repository.existsById(LOWER)).thenReturn(true);
        assertTrue(store.contains(MIXED));
        assertTrue(store.contains("  " + MIXED + "  "));
    }

    @Test
    @DisplayName("contains：null / 空白 → false，且不查库")
    void containsNullReturnsFalseWithoutQuery() {
        assertFalse(store.contains(null));
        assertFalse(store.contains("  "));
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("add 新地址：新建实体，写 UTC 时间与操作人，label 去空白")
    void addNewEntryCreatesRow() {
        when(repository.findById(LOWER)).thenReturn(Optional.empty());
        ArgumentCaptor<MpcAddressWhitelistEntity> captor =
                ArgumentCaptor.forClass(MpcAddressWhitelistEntity.class);

        AddressWhitelistStore.Entry entry = store.add("  " + MIXED + "  ", "  treasury  ", "ops");

        verify(repository).save(captor.capture());
        MpcAddressWhitelistEntity saved = captor.getValue();
        assertEquals(LOWER, saved.getAddress());
        assertEquals("treasury", saved.getLabel());
        assertEquals("ops", saved.getCreatedBy());
        assertNotNull(saved.getCreatedAt());
        assertEquals(LOWER, entry.address());
    }

    @Test
    @DisplayName("add 已存在：保留 created_at/created_by，只更新 label")
    void addExistingKeepsRegistrationTrace() {
        MpcAddressWhitelistEntity existing = new MpcAddressWhitelistEntity(LOWER);
        LocalDateTime created = LocalDateTime.of(2026, 1, 1, 0, 0);
        existing.setCreatedAt(created);
        existing.setCreatedBy("first-admin");
        existing.setLabel("old");
        when(repository.findById(LOWER)).thenReturn(Optional.of(existing));

        store.add(MIXED, "new-label", "second-admin");

        // 复用原实体（非新建覆盖）：登记痕迹保留
        verify(repository).save(existing);
        assertEquals(created, existing.getCreatedAt());
        assertEquals("first-admin", existing.getCreatedBy());
        assertEquals("new-label", existing.getLabel());
    }

    @Test
    @DisplayName("add 空 label：不覆盖已有 label")
    void addBlankLabelKeepsExisting() {
        MpcAddressWhitelistEntity existing = new MpcAddressWhitelistEntity(LOWER);
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        existing.setLabel("keep-me");
        when(repository.findById(LOWER)).thenReturn(Optional.of(existing));

        store.add(MIXED, "   ", "ops");

        assertEquals("keep-me", existing.getLabel());
        verify(repository).save(existing);
    }

    @Test
    @DisplayName("remove 不存在：返回 false，不删库（幂等）")
    void removeMissingReturnsFalse() {
        when(repository.existsById(LOWER)).thenReturn(false);
        assertFalse(store.remove(MIXED));
        verify(repository, never()).deleteById(anyString());
    }

    @Test
    @DisplayName("remove 存在：返回 true，按小写主键删除")
    void removeExistingDeletesByNormalizedKey() {
        when(repository.existsById(LOWER)).thenReturn(true);
        assertTrue(store.remove(MIXED));
        verify(repository).deleteById(LOWER);
    }

    @Test
    @DisplayName("remove null → false，不查库")
    void removeNullReturnsFalse() {
        assertFalse(store.remove(null));
        verifyNoInteractions(repository);
    }
}
