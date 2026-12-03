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
 * Bakım sonu doğrulaması (İ2 §10, 2026-12-03): (pencere, oluşum bitişi) başına TEK satır — oluşum bitince INSERT ile
 * sahiplenilir (benzersiz kısıt {@code uk_mec_window_end}). Akış: WAITING (vadeler sıfırlandı, özet {@code summary_due_at}
 * anında) → SENDING (özet sahiplenildi) → SENT / PARTIAL / SKIPPED / FAILED; on dakikadan eski SENDING → UNKNOWN (yeniden
 * gönderilmez). Yazımlar JDBC ile ({@code MaintenanceEndVerifier}); varlık yalnız şemayı tanımlar. Kendi kendini budar.
 */
@Entity
@Table(name = "maintenance_end_checks",
        uniqueConstraints = @UniqueConstraint(name = "uk_mec_window_end", columnNames = {"window_id", "occurrence_end"}),
        indexes = @Index(name = "idx_mec_state", columnList = "state"))
@Data
@NoArgsConstructor
public class MaintenanceEndCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "window_id", nullable = false)
    private Long windowId;

    /** Oluşumun bitişi (UTC ISO, saniye). */
    @Column(name = "occurrence_end", nullable = false, length = 30)
    private String occurrenceEnd;

    /** WAITING | SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 16)
    private String state;

    @Column(name = "summary_due_at", length = 30)
    private String summaryDueAt;

    /** Sayılar: {@code healthy/failing/unchecked/total} (kişi verisi yok). */
    @Column(name = "counts", length = 255)
    private String counts;

    @Column(length = 255)
    private String detail;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "claimed_by", length = 100)
    private String claimedBy;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;
}
