package org.nexus.signing.mpc.coldwallet;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * 钱包行仓储（{@code mpc_wallet} 表，V9）。
 */
@Repository
public interface MpcWalletJpaRepository extends JpaRepository<MpcWalletEntity, String> {
}
