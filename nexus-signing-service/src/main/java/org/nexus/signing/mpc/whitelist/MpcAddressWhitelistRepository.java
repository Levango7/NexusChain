package org.nexus.signing.mpc.whitelist;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * MPC 出金地址白名单仓储（{@code mpc_address_whitelist} 表，V6）。
 *
 * <p>CRUD 全部由 {@link JpaRepository} 提供：读路径是 {@code existsById}
 * （转账受理时一次主键查询），写路径是 {@code save}/{@code deleteById}
 * （ADMIN 端点低频操作）。</p>
 */
@Repository
public interface MpcAddressWhitelistRepository
        extends JpaRepository<MpcAddressWhitelistEntity, String> {
}
