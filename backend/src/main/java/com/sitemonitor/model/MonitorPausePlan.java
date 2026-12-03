package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Süreli duraklatma planı (İ2 §7, 2026-12-03): izleme başına TEK satır — "şu ana kadar duraklat". Dakikalık iş
 * ({@code MonitorAutoResumeJob}) vadesi gelen planı koşullu UPDATE ile sahiplenir (PLANNED → RESUMING), izlemeyi yeniden
 * etkinleştirir ve satırı siler. Elle sürdürme / yeniden duraklatma / izlemenin silinmesi planı düşürür. Yazımlar JDBC ile
 * ({@code MonitorPausePlanService}); varlık yalnız şemayı tanımlar.
 */
@Entity
@Table(name = "monitor_pause_plans",
        uniqueConstraints = @UniqueConstraint(name = "uk_mpp_monitor", columnNames = {"monitor_type", "monitor_id"}),
        indexes = @Index(name = "idx_mpp_resume", columnList = "state, resume_at"))
@Data
@NoArgsConstructor
public class MonitorPausePlan {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** İzleme türü ({@code http}, {@code ping}, … — {@code MonitorTypeCatalog.ORDER} anahtarı). */
    @Column(name = "monitor_type", nullable = false, length = 20)
    private String monitorType;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** Otomatik devam anı (UTC ISO, saniye). */
    @Column(name = "resume_at", nullable = false, length = 30)
    private String resumeAt;

    @Column(length = 500)
    private String reason;

    /** Duraklatanın görünen adı (planın kimin olduğunu kartta söylemek için). */
    @Column(name = "paused_by", length = 200)
    private String pausedBy;

    @Column(name = "paused_by_username", length = 100)
    private String pausedByUsername;

    @Column(name = "created_at", length = 30)
    private String createdAt;

    /** PLANNED | RESUMING | FAILED. */
    @Column(length = 16)
    private String state;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "claimed_by", length = 100)
    private String claimedBy;

    @Column(name = "attempts")
    private Integer attempts;

    @Column(name = "last_error", length = 255)
    private String lastError;
}
