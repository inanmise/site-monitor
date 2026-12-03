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
 * Ara sertifika bitiş bildirimi talebi (2026-12-03, S1 madde 12): (alan adı, ara sertifika seri no, eşik gün) başına TEK
 * satır — gönderimden ÖNCE INSERT ile sahiplenilir (benzersiz kısıt ikinci pod'u / ikinci turu durdurur). Durum yalnız
 * koşullu UPDATE ile ilerler: SENDING → SENT / PARTIAL / SKIPPED / FAILED; bir saatten eski SENDING (gönderen pod öldü) →
 * UNKNOWN (yeniden gönderilmez). Yazımlar JDBC ile ({@code IntermediateExpiryNotifier}); varlık yalnız şemayı tanımlar.
 */
@Entity
@Table(name = "cert_intermediate_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_cin_domain_serial_thr", columnNames = {"domain", "serial_key", "threshold_days"}),
        indexes = {
                @Index(name = "idx_cin_state", columnList = "state"),
                @Index(name = "idx_cin_created", columnList = "created_at")
        })
@Data
@NoArgsConstructor
public class CertIntermediateNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String domain;

    /** Ara sertifikanın seri numarası (onaltılık); bilinmiyorsa "na:" + bitiş anı. */
    @Column(name = "serial_key", nullable = false, length = 128)
    private String serialKey;

    @Column(name = "threshold_days", nullable = false)
    private Integer thresholdDays;

    @Column(name = "intermediate_subject", length = 500)
    private String intermediateSubject;

    @Column(name = "not_after", length = 40)
    private String notAfter;

    @Column(name = "days_remaining")
    private Integer daysRemaining;

    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "ug_team_id")
    private Long ugTeamId;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 16)
    private String state;

    @Column(length = 255)
    private String detail;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "claimed_by", length = 100)
    private String claimedBy;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
