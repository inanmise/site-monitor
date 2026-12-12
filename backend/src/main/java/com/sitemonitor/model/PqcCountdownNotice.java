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
 * Kuantum geçişi geri sayım bildirimi talebi (2026-12-12, paket E): takım x eşik (gün) başına TEK satır
 * ({@code uk_pqccn_team_threshold}) — gönderimden ÖNCE INSERT ile sahiplenilir (iki pod / iki tur aynı eşiği iki kez
 * göndermez). Durumlar: SENDING → SENT | PARTIAL | SKIPPED | FAILED; daha küçük eşik gönderilirken henüz satırı olmayan
 * büyük eşikler COVERED yazılır (geç dağıtımda sel yok); 15 dakikadan eski SENDING → UNKNOWN (yeniden gönderilmez).
 * FAILED satır {@code attempts} tavanına kadar koşullu yeniden sahiplenilir. {@code team_id = 0} = takımsız sertifikaların
 * izi (eşik başına bir kez). Yazımlar JDBC ile ({@code PqcNoticeService}); entity yalnız tabloyu {@code ddl-auto} ile kurar.
 * Kişisel veri yok.
 */
@Entity
@Table(name = "pqc_countdown_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_pqccn_team_threshold", columnNames = {"team_id", "threshold_days"}),
        indexes = @Index(name = "idx_pqccn_state", columnList = "state"))
@Getter @Setter @NoArgsConstructor
public class PqcCountdownNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Sahip takım kimliği; 0 = takımsız sertifikalar (yalnız iz). */
    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "threshold_days", nullable = false)
    private Integer thresholdDays;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | COVERED | UNKNOWN. */
    @Column(length = 16, nullable = false)
    private String state;

    @Column(length = 255)
    private String detail;

    /** Gönderim anındaki kalan gün. */
    @Column(name = "days_left")
    private Integer daysLeft;

    /** Gönderim anındaki kritik sertifika sayısı. */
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
