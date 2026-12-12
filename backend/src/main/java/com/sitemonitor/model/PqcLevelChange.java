package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Kuantum hazırlık seviyesi değişim günlüğü (2026-12-12, paket E). {@code kind} REGRESS (kötüleşme — bildirilir) ya da
 * IMPROVE (iyileşme — yalnız kayıt, {@code notify_state} boş). Gerileme satırı {@code PENDING} doğar; bildirim turu
 * koşullu UPDATE ile PENDING → SENDING sahiplenir ve SENT | PARTIAL | SKIPPED | FAILED ile bitirir; 15 dakikadan eski
 * SENDING → UNKNOWN (yeniden gönderilmez). Bildirim kapalıyken doğan satır doğrudan SKIPPED. Yazımlar JDBC ile
 * ({@code PqcNoticeService}). Saklama: sertifika kontrol serisiyle aynı pencere. Kişisel veri yok.
 */
@Entity
@Table(name = "pqc_level_changes",
        indexes = {
                @Index(name = "idx_pqclc_notify", columnList = "notify_state"),
                @Index(name = "idx_pqclc_changed", columnList = "changed_at")
        })
@Getter @Setter @NoArgsConstructor
public class PqcLevelChange {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "domain", length = 255, nullable = false)
    private String domain;

    /** Sorumlu (SY) takım. */
    @Column(name = "team_id")
    private Long teamId;

    /** Uygulama geliştirici (UG) takım. */
    @Column(name = "ug_team_id")
    private Long ugTeamId;

    @Column(name = "from_level", length = 16)
    private String fromLevel;

    @Column(name = "to_level", length = 16)
    private String toLevel;

    /** REGRESS | IMPROVE. */
    @Column(name = "kind", length = 10, nullable = false)
    private String kind;

    @Column(name = "changed_at", length = 30, nullable = false)
    private String changedAt;

    /** PENDING | SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN; IMPROVE satırında boş. */
    @Column(name = "notify_state", length = 16)
    private String notifyState;

    @Column(name = "notify_detail", length = 255)
    private String notifyDetail;

    /** Sahiplenme anı (SENDING), sonra bitiş anı. */
    @Column(name = "notified_at", length = 30)
    private String notifiedAt;

    /** Sertifikayı veren CA (bilgi, e-posta tablosu). */
    @Column(name = "issuer", length = 255)
    private String issuer;
}
