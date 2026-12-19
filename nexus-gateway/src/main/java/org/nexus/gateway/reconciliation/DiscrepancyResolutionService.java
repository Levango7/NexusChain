package org.nexus.gateway.reconciliation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 差错处理服务。
 *
 * <p>负责对账差错的分类处置、状态流转和持久化管理。处置规则：
 * <ul>
 *   <li>{@code AUTO_RESOLVE}：金额容差范围内自动解决</li>
 *   <li>{@code MANUAL_REVIEW}：需要人工审核的差错</li>
 *   <li>{@code PENDING_INVESTIGATION}：挂账待查</li>
 * </ul>
 * </p>
 *
 * <p>差错状态流转：{@code DISCOVERED → INVESTIGATING → RESOLVED/ESCALATED}</p>
 */
@Service
public class DiscrepancyResolutionService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(DiscrepancyResolutionService.class);

    /** 审计（P1 修复 2026-10-11，setter 注入）：人工补录渠道归属属数据修正，必须留痕。 */
    private org.nexus.gateway.audit.AuditLogService auditLogService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditLogService(org.nexus.gateway.audit.AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    private final ReconciliationDiscrepancyRepository discrepancyRepository;

    /**
     * 事件发布器（P0 修复 2026-10-09，可空）。
     *
     * <p>差错解决后发布 {@code DiscrepancyResolvedEvent} 供
     * {@code ReconciliationAdjustmentListener} 联动核销挂账。空（单测直接构造）时静默跳过。</p>
     */
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;

    /** 金额容差（默认 0.01 元），容差范围内的差错可自动解决 */
    @Value("${reconciliation.amount.tolerance:0.01}")
    private BigDecimal amountTolerance;

    /** 测试便捷构造：无事件发布器（退化为不发布，与旧行为一致）。 */
    public DiscrepancyResolutionService(
            ReconciliationDiscrepancyRepository discrepancyRepository) {
        this(discrepancyRepository, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DiscrepancyResolutionService(
            ReconciliationDiscrepancyRepository discrepancyRepository,
            org.springframework.context.ApplicationEventPublisher eventPublisher) {
        this.discrepancyRepository = discrepancyRepository;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 保存差错记录列表（对账引擎发现差异后批量持久化）。
     *
     * @param discrepancies 差错记录列表
     * @return 保存后的差错记录列表
     */
    @Transactional
    public List<ReconciliationDiscrepancy> saveDiscrepancies(
            List<ReconciliationDiscrepancy> discrepancies) {
        if (discrepancies == null || discrepancies.isEmpty()) {
            return List.of();
        }
        return discrepancyRepository.saveAll(discrepancies);
    }

    /**
     * 自动处置差错：对容差范围内的差错自动标记为已解决。
     *
     * <p>处置规则：
     * <ul>
     *   <li>AMOUNT_MISMATCH 且金额差异 ≤ 容差 → AUTO_RESOLVE + RESOLVED</li>
     *   <li>LONG_AMOUNT / SHORT_AMOUNT → PENDING_INVESTIGATION（挂账待查）</li>
     *   <li>STATUS_MISMATCH / INFO_MISMATCH → MANUAL_REVIEW</li>
     * </ul>
     * </p>
     *
     * @param discrepancy 待处置的差错记录
     * @return 处置后的差错记录
     */
    @Transactional
    public ReconciliationDiscrepancy autoResolve(ReconciliationDiscrepancy discrepancy) {
        if (discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.DISCOVERED) {
            return discrepancy;
        }

        switch (discrepancy.getDiscrepancyType()) {
            case AMOUNT_MISMATCH:
                if (discrepancy.getAmountDiff() != null
                        && discrepancy.getAmountDiff().compareTo(amountTolerance) <= 0) {
                    discrepancy.setResolutionType(
                            ReconciliationDiscrepancy.ResolutionType.AUTO_RESOLVE);
                    discrepancy.setStatus(ReconciliationDiscrepancy.DiscrepancyStatus.RESOLVED);
                    discrepancy.setResolutionNote(
                            "Auto-resolved: amount diff " + discrepancy.getAmountDiff()
                                    + " within tolerance " + amountTolerance);
                    discrepancy.setResolvedAt(LocalDateTime.now());
                } else {
                    discrepancy.setResolutionType(
                            ReconciliationDiscrepancy.ResolutionType.MANUAL_REVIEW);
                }
                break;

            case STATUS_MISMATCH:
            case INFO_MISMATCH:
                discrepancy.setResolutionType(
                        ReconciliationDiscrepancy.ResolutionType.MANUAL_REVIEW);
                break;

            case LONG_AMOUNT:
            case SHORT_AMOUNT:
                discrepancy.setResolutionType(
                        ReconciliationDiscrepancy.ResolutionType.PENDING_INVESTIGATION);
                break;

            default:
                discrepancy.setResolutionType(
                        ReconciliationDiscrepancy.ResolutionType.MANUAL_REVIEW);
                break;
        }

        ReconciliationDiscrepancy saved = discrepancyRepository.save(discrepancy);

        // 自动解决同样是与"解决"等价的状态终态：发布事件供挂账核销联动（P0 修复）
        if (saved.getStatus() == ReconciliationDiscrepancy.DiscrepancyStatus.RESOLVED
                && eventPublisher != null) {
            eventPublisher.publishEvent(
                    new org.nexus.gateway.reconciliation.link.DiscrepancyResolvedEvent(
                            saved, saved.getResolutionNote()));
        }
        return saved;
    }

    /**
     * 批量自动处置差错。
     *
     * @param discrepancies 差错记录列表
     * @return 处置后的差错记录列表
     */
    @Transactional
    public List<ReconciliationDiscrepancy> autoResolveBatch(
            List<ReconciliationDiscrepancy> discrepancies) {
        if (discrepancies == null || discrepancies.isEmpty()) {
            return List.of();
        }
        List<ReconciliationDiscrepancy> resolved = discrepancies.stream()
                .map(this::autoResolve)
                .collect(java.util.stream.Collectors.toList());
        return resolved;
    }

    /**
     * 开始调查差错（状态流转：DISCOVERED → INVESTIGATING）。
     *
     * @param discrepancyId 差错记录 ID
     * @return 更新后的差错记录
     * @throws IllegalStateException 如果差错状态不允许此流转
     */
    @Transactional
    public ReconciliationDiscrepancy startInvestigation(Long discrepancyId) {
        ReconciliationDiscrepancy discrepancy = findDiscrepancyById(discrepancyId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Discrepancy not found: " + discrepancyId));

        if (discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.DISCOVERED) {
            throw new IllegalStateException(
                    "Cannot start investigation: discrepancy status is "
                            + discrepancy.getStatus() + ", expected DISCOVERED");
        }

        discrepancy.setStatus(ReconciliationDiscrepancy.DiscrepancyStatus.INVESTIGATING);
        return discrepancyRepository.save(discrepancy);
    }

    /**
     * 解决差错（状态流转：INVESTIGATING → RESOLVED）。
     *
     * @param discrepancyId 差错记录 ID
     * @param resolutionNote 解决备注
     * @return 更新后的差错记录
     * @throws IllegalStateException 如果差错状态不允许此流转
     */
    @Transactional
    public ReconciliationDiscrepancy resolveDiscrepancy(Long discrepancyId, String resolutionNote) {
        ReconciliationDiscrepancy discrepancy = findDiscrepancyById(discrepancyId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Discrepancy not found: " + discrepancyId));

        if (discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.INVESTIGATING
                && discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.DISCOVERED) {
            throw new IllegalStateException(
                    "Cannot resolve: discrepancy status is "
                            + discrepancy.getStatus() + ", expected DISCOVERED or INVESTIGATING");
        }

        discrepancy.setStatus(ReconciliationDiscrepancy.DiscrepancyStatus.RESOLVED);
        discrepancy.setResolutionNote(resolutionNote);
        discrepancy.setResolvedAt(LocalDateTime.now());
        ReconciliationDiscrepancy saved = discrepancyRepository.save(discrepancy);

        // 发布差错已解决事件（P0 修复 2026-10-09）：此前该事件只有监听器没有发布方，
        // "差错解决 → 挂账自动核销"联动为死代码。监听器 @Async 用 discrepancy 的 ID
        // 反查挂账记录并核销，因此事务内直接发布即可。
        if (eventPublisher != null) {
            eventPublisher.publishEvent(
                    new org.nexus.gateway.reconciliation.link.DiscrepancyResolvedEvent(
                            saved, resolutionNote));
        }
        return saved;
    }

    /**
     * 升级差错（状态流转：INVESTIGATING → ESCALATED）。
     *
     * <p>升级意味着差错需要上级介入处理，超出当前处理人权限。</p>
     *
     * @param discrepancyId 差错记录 ID
     * @param escalationNote 升级备注
     * @return 更新后的差错记录
     * @throws IllegalStateException 如果差错状态不允许此流转
     */
    /**
     * 补录差错渠道归属（P1 修复 2026-10-11）。
     *
     * <p><b>为什么需要</b>：V94 之前落库的差错没有 {@code channel_type}，渠道退款路径
     * 对它们 fail-closed——运营看着对账单知道是微信/支付宝，却没有出口把结论告诉系统。</p>
     *
     * <p><b>两条硬约束</b>：</p>
     * <ol>
     *   <li>**仅允许 null → 有值**：已有归属的记录拒绝覆盖（防止把已归因的差错改错渠道，
     *       那会让退款退错对象——比"退不了"更严重）；</li>
     *   <li>取值只接受 WECHAT / ALIPAY（与 {@code ChannelRefundService} 的支持范围一致），
     *       其他值拒绝而不是猜。</li>
     * </ol>
     * <p>每次补录都写审计（人工数据修正必须留痕）。</p>
     *
     * @param discrepancyId 差错 ID
     * @param channelType   渠道类型（WECHAT / ALIPAY）
     * @return 更新后的差错
     * @throws IllegalArgumentException 差错不存在
     * @throws IllegalStateException    已有归属 / 渠道值不受支持
     */
    @Transactional
    public ReconciliationDiscrepancy annotateChannelType(Long discrepancyId, String channelType) {
        ReconciliationDiscrepancy discrepancy = findDiscrepancyById(discrepancyId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Discrepancy not found: " + discrepancyId));

        String channel = channelType == null ? "" : channelType.trim().toUpperCase();
        if (!"WECHAT".equals(channel) && !"ALIPAY".equals(channel)) {
            throw new IllegalStateException(
                    "不支持的渠道类型（仅 WECHAT / ALIPAY）: " + channelType);
        }
        String existing = discrepancy.getChannelType();
        if (existing != null && !existing.isBlank()) {
            throw new IllegalStateException(
                    "差错已有渠道归属，拒绝覆盖: discrepancyId=" + discrepancyId
                            + ", existing=" + existing);
        }

        discrepancy.setChannelType(channel);
        ReconciliationDiscrepancy saved = discrepancyRepository.save(discrepancy);

        if (auditLogService != null) {
            try {
                auditLogService.recordAdjust(discrepancy.getMerchantId(),
                        "DISCREPANCY_" + discrepancyId,
                        "DISCREPANCY_CHANNEL_ANNOTATED", "channel=" + channel);
            } catch (RuntimeException e) {
                log.warn("Channel annotation audit write failed (ignored): id={}, error={}",
                        discrepancyId, e.getMessage());
            }
        }
        log.info("[Discrepancy] 渠道归属补录: id={}, channel={}", discrepancyId, channel);
        return saved;
    }

    /** 待补渠道归属的差错（运营工作队列）。 */
    @Transactional(readOnly = true)
    public List<ReconciliationDiscrepancy> findWithoutChannelAttribution() {
        return discrepancyRepository.findByChannelTypeIsNull();
    }

    @Transactional
    public ReconciliationDiscrepancy escalateDiscrepancy(Long discrepancyId, String escalationNote) {
        ReconciliationDiscrepancy discrepancy = findDiscrepancyById(discrepancyId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Discrepancy not found: " + discrepancyId));

        if (discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.INVESTIGATING
                && discrepancy.getStatus() != ReconciliationDiscrepancy.DiscrepancyStatus.DISCOVERED) {
            throw new IllegalStateException(
                    "Cannot escalate: discrepancy status is "
                            + discrepancy.getStatus() + ", expected DISCOVERED or INVESTIGATING");
        }

        discrepancy.setStatus(ReconciliationDiscrepancy.DiscrepancyStatus.ESCALATED);
        discrepancy.setResolutionNote(escalationNote);
        return discrepancyRepository.save(discrepancy);
    }

    /**
     * 查询商户的所有差错记录。
     */
    public List<ReconciliationDiscrepancy> getDiscrepanciesByMerchant(Long merchantId) {
        return discrepancyRepository.findByMerchantId(merchantId);
    }

    /**
     * 按状态查询商户的差错记录。
     */
    public List<ReconciliationDiscrepancy> getDiscrepanciesByMerchantAndStatus(
            Long merchantId, ReconciliationDiscrepancy.DiscrepancyStatus status) {
        return discrepancyRepository.findByMerchantIdAndStatus(merchantId, status);
    }

    /**
     * 按差异类型查询商户的差错记录。
     */
    public List<ReconciliationDiscrepancy> getDiscrepanciesByMerchantAndType(
            Long merchantId, ReconciliationDiscrepancy.DiscrepancyType type) {
        return discrepancyRepository.findByMerchantIdAndDiscrepancyType(merchantId, type);
    }

    /**
     * 查询对账文件关联的所有差错记录。
     */
    public List<ReconciliationDiscrepancy> getDiscrepanciesByFileId(Long reconciliationFileId) {
        return discrepancyRepository.findByReconciliationFileId(reconciliationFileId);
    }

    /**
     * 按 ID 查找差错记录。
     */
    public Optional<ReconciliationDiscrepancy> findDiscrepancyById(Long id) {
        return discrepancyRepository.findById(id);
    }

    /**
     * 获取金额容差配置。
     */
    public BigDecimal getAmountTolerance() {
        return amountTolerance;
    }

    /**
     * 设置金额容差（主要用于测试）。
     */
    public void setAmountTolerance(BigDecimal amountTolerance) {
        this.amountTolerance = amountTolerance;
    }
}