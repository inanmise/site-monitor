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
 * Ara sertifika bitiş bildirimi talebi (2026-12-03, S1 madde 12): (alan adı, ara sertifika seri no) başına TEK satır —
 * gönderimden ÖNCE INSERT ile sahiplenilir (benzersiz kısıt ikinci pod'u / ikinci turu durdurur; eşik anahtarın parçası
 * DEĞİLDİR — eşik değişince yeniden bildirim gitmez, S1 inceleme L9). Durum yalnız koşullu UPDATE ile ilerler: SENDING →
 * SENT / PARTIAL / SKIPPED / FAILED ya da RETRY (ulaşılamayan takım yeniden denenir, {@code attempts} tavanına kadar —
 * S1 inceleme M3) → SENDING …; bir saatten eski SENDING (gönderen pod öldü) → UNKNOWN (yeniden gönderilmez). Saklama
 * {@code not_after} üzerinden (ara sertifika dolmadan satır silinmez — S1 inceleme M4). Yazımlar JDBC ile
 * ({@code IntermediateExpiryNotifier}); varlık yalnız şemayı tanımlar.
 */
@Entity
@Table(name = "cert_intermediate_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_cin_domain_serial", columnNames = {"domain", "serial_key"}),
        indexes = {
                @Index(name = "idx_cin_state", columnList = "state"),
                @Index(name = "idx_cin_not_after", columnList = "not_after")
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

    /** İlk sahiplenmedeki eşik (bilgi; dedupe anahtarının parçası değil). */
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

    /** SENDING | RETRY | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 16)
    private String state;

    /** Deneme sayısı (ilk gönderim 1); yeniden denemede koşullu UPDATE ile artar. */
    @Column(name = "attempts")
    private Integer attempts;

    /** Takım başına son sonuç: {@code 1:D,2:F} (D ulaştı, F ulaşılamadı — yeniden denenir, N denenmedi). */
    @Column(name = "team_results", length = 255)
    private String teamResults;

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
