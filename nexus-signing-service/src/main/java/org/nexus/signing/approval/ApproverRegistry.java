package org.nexus.signing.approval;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 大额签名审批人登记存储端口（#129 的运维写入路径）。
 *
 * <p>为什么不沿用单一 {@code nexus.approval.approver-whitelist} 启动配置：审批人是
 * 运行期会变的人员集合（入职/离职/轮岗），而 prod 两套拓扑（Helm values-prod、
 * docker-compose.prod.yml）此前都没设该变量 ⇒ fail-closed 把所有决策拒死，且
 * 想改一次名单就要改部署资产 + 滚动发布。抽成端口后：</p>
 * <ul>
 *   <li>Spring 运行时注入 {@link JpaApproverRegistry}（DB 权威，跨副本共享、重启不丢）；</li>
 *   <li>无 Spring 场景（单元测试 / 非托管构造）用 {@link InMemoryApproverRegistry}，
 *       不改变既有测试的构造方式。</li>
 * </ul>
 *
 * <p><b>归一化契约</b>：实现只做首尾空白裁剪，<b>不做大小写归一化</b>——审批人标识是
 * JWT subject（邮箱/账号），大小写可能承载身份区分；这与 EVM 地址白名单
 * （{@code AddressWhitelistStore}，大小写不敏感必须小写化）刻意不同。</p>
 *
 * <p>与启动配置的关系：生效清单 = 配置里的逗号分隔项 ∪ 本端口登记项
 * （见 {@link SigningApprovalService#approverDenialReason}），保留配置来源是为了
 * 让"名单进代码评审"的部署方式继续可用。</p>
 */
public interface ApproverRegistry {

    /**
     * 标识是否为已登记审批人（大小写敏感，忽略首尾空白）。
     *
     * @param approver 审批人标识；null/空白视为未登记
     */
    boolean contains(String approver);

    /** 全量清单（审计/展示用）。 */
    List<Entry> list();

    /**
     * 登记（upsert）一个审批人。
     *
     * @param approver 审批人标识（JWT subject）
     * @param label    备注（可为 null；非空时覆盖旧值）
     * @param operator 操作人（JWT subject，可为 null）
     * @return 登记后的行
     */
    Entry add(String approver, String label, String operator);

    /**
     * 撤销审批资格。
     *
     * @return true = 确实删除了；false = 本来就不在名单（幂等）
     */
    boolean remove(String approver);

    /** 审批人登记行（不可变视图）。 */
    record Entry(String approver, String label, String createdBy, LocalDateTime createdAt) {
    }
}
