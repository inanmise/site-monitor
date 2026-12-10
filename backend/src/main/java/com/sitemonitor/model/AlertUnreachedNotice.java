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
 * Kimseye ulaşmayan alarm ağı talebi (İ2 §11, 2026-12-03): alarm başına TEK satır — bildirimden ÖNCE INSERT ile
 * sahiplenilir (benzersiz kısıt {@code uk_aun_alert}: iki pod / iki tur aynı alarmı iki kez bildirmez). Durum yalnız koşullu
 * UPDATE ile ilerler: SENDING → SENT / PARTIAL / SKIPPED / FAILED; on dakikadan eski SENDING (gönderen pod öldü) → UNKNOWN
 * (yeniden gönderilmez). Yazımlar JDBC ile ({@code UnreachedAlertNet}); varlık yalnız şemayı tanımlar. Kendi kendini budar
 * (90 günden eski satırlar).
 */
@Entity
@Table(name = "alert_unreached_notices",
        uniqueConstraints = @UniqueConstraint(name = "uk_aun_alert", columnNames = {"alert_event_id"}),
        indexes = @Index(name = "idx_aun_state", columnList = "state"))
@Data
@NoArgsConstructor
public class AlertUnreachedNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "alert_event_id", nullable = false)
    private Long alertEventId;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 16)
    private String state;

    /** Alıcı kaynağı: LEADER_ONCALL | GLOBAL_ADMINS | NONE. */
    @Column(name = "audience", length = 20)
    private String audience;

    /** Teslim durumu özeti (kişi verisi yok). */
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
