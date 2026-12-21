package org.nexus.gateway.refund;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Explicit migration link for a terminal legacy RefundRequest. It is evidence
 * only: it never creates or executes a refund and never changes payment balances.
 */
@Entity
@Table(name = "legacy_refund_migrations")
public class LegacyRefundMigration {

    @Id
    @Column(name = "legacy_refund_id", nullable = false)
    private Long legacyRefundId;

    @Column(name = "orchestrated_payment_id", nullable = false, length = 64)
    private String orchestratedPaymentId;

    @Column(name = "orchestrated_refund_id", length = 64)
    private String orchestratedRefundId;

    @Column(name = "migration_type", nullable = false, length = 48)
    private String migrationType;

    @Column(length = 512)
    private String note;

    @Column(name = "created_by", nullable = false, length = 128)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Long getLegacyRefundId() { return legacyRefundId; }
    public void setLegacyRefundId(Long legacyRefundId) { this.legacyRefundId = legacyRefundId; }
    public String getOrchestratedPaymentId() { return orchestratedPaymentId; }
    public void setOrchestratedPaymentId(String orchestratedPaymentId) { this.orchestratedPaymentId = orchestratedPaymentId; }
    public String getOrchestratedRefundId() { return orchestratedRefundId; }
    public void setOrchestratedRefundId(String orchestratedRefundId) { this.orchestratedRefundId = orchestratedRefundId; }
    public String getMigrationType() { return migrationType; }
    public void setMigrationType(String migrationType) { this.migrationType = migrationType; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
