package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Titreşim freninin saatlik özeti (İ2 §14, 2026-12-03): (takım, İstanbul saati) başına TEK satır — özetten ÖNCE INSERT ile
 * sahiplenilir (benzersiz kısıt {@code uk_afd_team_hour}; iki pod / iki tur aynı özeti iki kez göndermez). SENDING → SENT /
 * PARTIAL / SKIPPED / FAILED; bir saatten eski SENDING → UNKNOWN (yeniden gönderilmez). Yazımlar JDBC ile
 * ({@code FlapDigestJob}); varlık yalnız şemayı tanımlar. Kendi kendini budar (90 günden eski satırlar).
 */
@Entity
@Table(name = "alert_flap_digests",
        uniqueConstraints = @UniqueConstraint(name = "uk_afd_team_hour", columnNames = {"team_id", "hour_key"}))
@Data
@NoArgsConstructor
public class AlertFlapDigest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** Özetin kapsadığı İstanbul saati: {@code yyyy-MM-ddTHH} (yerel saat başı). */
    @Column(name = "hour_key", nullable = false, length = 16)
    private String hourKey;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(length = 16)
    private String state;

    @Column(name = "alert_count")
    private Integer alertCount;

    @Column(length = 255)
    private String detail;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;
}
