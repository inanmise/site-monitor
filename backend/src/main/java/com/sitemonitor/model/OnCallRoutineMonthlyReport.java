package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nöbet rutini AYLIK UYUM RAPORU gönderim kaydı (2026-12-11, paket D). Satır EKLEMEK sahiplenmedir (takım × ay benzersiz) —
 * iki pod aynı ayı yollamaz; sonrası yalnız koşullu UPDATE. Yarıda kalan SENDING satırı UNKNOWN olur, yeniden gönderilmez;
 * geçici hatayla FAILED kalan satır telafi penceresinde en çok {@code MONTHLY_MAX_ATTEMPTS} denemeye dek koşullu olarak
 * yeniden sahiplenilir ({@code attempts}).
 * Kişisel veri: alıcı adresleri (yalnız gönderim kanıtı).
 */
@Entity
@Table(name = "oncall_routine_monthly_reports",
        uniqueConstraints = @UniqueConstraint(name = "uk_ormr_team_month", columnNames = {"team_id", "report_month"}),
        indexes = @Index(name = "idx_ormr_status_claimed", columnList = "status, claimed_at"))
@Data
@NoArgsConstructor
public class OnCallRoutineMonthlyReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** {@code yyyy-MM} (raporun kapsadığı ay). */
    @Column(name = "report_month", length = 7, nullable = false)
    private String reportMonth;

    /** SENDING | SENT | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 12, nullable = false)
    private String status;

    @Column(length = 32)
    private String reason;

    /** MANAGER | SCOPED_ADMINS | NONE. */
    @Column(name = "recipient_source", length = 16)
    private String recipientSource;

    @Column(length = 1000)
    private String recipients;

    @Column(name = "mail_status", length = 255)
    private String mailStatus;

    @Column(name = "on_time_pct")
    private Double onTimePct;

    @Column(name = "claimed_at", length = 19)
    private String claimedAt;

    @Column(name = "claimed_by", length = 120)
    private String claimedBy;

    @Column(name = "finished_at", length = 19)
    private String finishedAt;

    @Column(name = "created_at", length = 19, nullable = false)
    private String createdAt;

    /** Gönderim denemesi (sahiplenme 1; geçici hatadan sonraki her yeniden sahiplenme +1). NULL = eski satır (1 sayılır). */
    @Column(name = "attempts")
    private Integer attempts;

    /**
     * Sahiplenme anındaki posta konusu ({@code notification_logs.subject} ile aynı, 255'e sığdırılmış; 2026-12-24 inceleme
     * #12): bayat SENDING satırı izden kapatılırken bugünkü takım adıyla yeniden kurulmaz (takım adı değiştiyse iz
     * bulunamayıp ikinci iz yazılıyordu). NULL = eski satır (konu takımın güncel adıyla kurulur).
     */
    @Column(name = "mail_subject", length = 255)
    private String mailSubject;
}
