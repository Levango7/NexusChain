package org.nexus.signing.mpc.whitelist;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MPC 出金地址白名单存储端口。
 *
 * <p>为什么不直接在 {@code MpcApprovalPolicy} 里持有 {@code Set}：白名单必须
 * 跨实例共享、重启不丢（prod 3 副本 + 滚动发布），而审批策略是纯内存组件。
 * 抽成端口后：</p>
 * <ul>
 *   <li>Spring 运行时注入 {@link JpaAddressWhitelistStore}（DB 权威）；</li>
 *   <li>无 Spring 场景（单元测试 / 非托管构造）用
 *       {@link InMemoryAddressWhitelistStore}，不改变既有测试构造方式。</li>
 * </ul>
 *
 * <p><b>归一化契约</b>：所有实现必须把地址统一成小写（EVM hex 大小写不敏感），
 * 写入与查询两侧一致——否则 checksum 大小写不同会导致"登记了却校验不过"。</p>
 */
public interface AddressWhitelistStore {

    /**
     * 地址是否在白名单内（大小写不敏感）。
     *
     * @param address 出金地址；null 视为不在白名单
     */
    boolean contains(String address);

    /** 全量清单（审计/展示用，按登记时间升序由实现自行保证或忽略顺序）。 */
    List<Entry> list();

    /**
     * 登记（upsert）一个地址。
     *
     * @param address  出金地址
     * @param label    备注（可为 null；非空时覆盖旧值）
     * @param operator 操作人（JWT subject，可为 null）
     * @return 登记后的行
     */
    Entry add(String address, String label, String operator);

    /**
     * 撤销准入。
     *
     * @return true = 确实删除了；false = 本来就不在白名单（幂等）
     */
    boolean remove(String address);

    /** 白名单行（不可变视图）。 */
    record Entry(String address, String label, String createdBy, LocalDateTime createdAt) {
    }
}
