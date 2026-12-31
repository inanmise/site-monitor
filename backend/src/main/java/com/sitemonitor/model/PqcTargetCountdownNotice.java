package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Kuantum geçişi İÇ HEDEF geri sayım bildirimi talebi (paket K-D inceleme düzeltmesi, 2026-12-31): takım × iç hedef
 * tarihi × eşik (gün) başına TEK satır ({@code uk_pqctcn_team_target_threshold}). Chrome kural günü geri sayımının
 * {@link PqcCountdownNotice} satırlarından BAĞIMSIZDIR: Chrome eşiği gönderilmiş olsa da iç hedefin aynı eşiği yine
 * gönderilir ve hedef tarihi değişince eski hedefin satırları yeni hedefi engellemez (anahtar hedef tarihini taşır).
 * Durumlar ve sahiplenme kuralı {@link PqcCountdownNotice} ile aynı (gönderimden ÖNCE INSERT, SENDING → SENT | PARTIAL |
 * SKIPPED | FAILED | COVERED | UNKNOWN). Yazımlar JDBC ile ({@code PqcNoticeService}); entity yalnız tabloyu
 * {@code ddl-auto} ile kurar. Kişisel veri yok.
 */
@Entity
@Table(name = "pqc_target_countdown_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_pqctcn_team_target_threshold",
                columnNames = {"team_id", "target_date", "threshold_days"}),
        indexes = @Index(name = "idx_pqctcn_state", columnList = "state"))
@Getter @Setter @NoArgsConstructor
public class PqcTargetCountdownNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Sahip takım kimliği; 0 = takımsız sertifikalar (yalnız iz). */
    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** Sayılan iç hedef tarihi ({@code yyyy-MM-dd}, Europe/Istanbul günü). */
    @Column(name = "target_date", length = 10, nullable = false)
    private String targetDate;

    @Column(name = "threshold_days", nullable = false)
    private Integer thresholdDays;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | COVERED | UNKNOWN. */
    @Column(length = 16, nullable = false)
    private String state;

    @Column(length = 255)
    private String detail;

    @Column(name = "days_left")
    private Integer daysLeft;

    @Column(name = "cert_count")
    private Integer certCount;

    @Column(name = "attempts")
    private Integer attempts;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "claimed_by", length = 100)
    private String claimedBy;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
