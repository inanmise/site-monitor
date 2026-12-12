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
 * Kuantum geçişi haftalık takım özeti gönderim kaydı (2026-12-12, paket G1) — takım × ISO hafta başına TEK satır
 * ({@code uk_pqcwn_team_week}). Satır gönderimden ÖNCE {@code SENDING} olarak eklenir (ikinci pod / ikinci tur
 * benzersiz kısıtta durur) ve sonuçla kapanır: SENT / SKIPPED / FAILED. 15 dakikadan eski {@code SENDING} (pod öldü)
 * YENİDEN GÖNDERİLMEZ, {@code UNKNOWN} olur. Yalnız {@code FAILED} (hiçbir kanal ulaşmadı) telafi penceresi içinde
 * 10 dakika arayla en çok 3 kez yeniden denenir. {@code reason} kodları kalıcıdır (bkz. servis).
 *
 * <p>{@code week_key} = dilimin İstanbul tarihinin ISO haftası Pazartesi'si ("yyyy-MM-dd"). Yazımlar JDBC ile; entity
 * yalnız tabloyu kurar. Kişisel veri yok.
 */
@Entity
@Table(name = "pqc_weekly_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_pqcwn_team_week", columnNames = {"team_id", "week_key"}),
        indexes = @Index(name = "idx_pqcwn_status", columnList = "status"))
@Getter @Setter @NoArgsConstructor
public class PqcWeeklyNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "week_key", nullable = false, length = 10)
    private String weekKey;

    @Column(name = "slot_at", length = 30)
    private String slotAt;

    /** SENDING | SENT | SKIPPED | FAILED | UNKNOWN. */
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "reason", length = 32)
    private String reason;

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
