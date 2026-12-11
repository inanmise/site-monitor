package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hatırlatma bildiriminin TALEP satırı (2026-12-11): hatırlatma × tür × başvuru başına EN ÇOK bir gönderim (tekil kısıt —
 * iki pod aynı bildirimi iki kez göndermez). Önce SENDING yazılır (talep), sonra gönderilir, sonra son durum koşullu yazılır;
 * 15 dk'dan eski SENDING = gönderen pod durdu → UNKNOWN + tek iz (yeniden GÖNDERİLMEZ). Hiçbir şey ulaşmadan FAILED olan
 * satır en çok üç denemeye kadar yeniden talep edilebilir. {@code cycle_target}: talep anındaki hedef — saklama kuralı açık
 * döngünün talebini silmez (silinirse gevşek ön uyarı yeniden gönderilirdi).
 */
@Entity
@Table(name = "reminder_notices",
       uniqueConstraints = @UniqueConstraint(name = "uq_remn_reminder_kind_ref", columnNames = {"reminder_id", "kind", "ref_key"}),
       indexes = {
               @Index(name = "idx_remn_status_claimed", columnList = "status, claimed_at"),
               @Index(name = "idx_remn_created", columnList = "created_at")
       })
@Data
@NoArgsConstructor
public class ReminderNotice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reminder_id", nullable = false)
    private Long reminderId;

    /** PRE | DUE | OVERDUE | ESCALATE | VALIDITY */
    @Column(nullable = false, length = 16)
    private String kind;

    @Column(name = "ref_key", nullable = false, length = 60)
    private String refKey;

    @Column(name = "cycle_target", length = 10)
    private String cycleTarget;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN */
    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "mail_status", length = 255)
    private String mailStatus;

    @Column(name = "push_status", length = 40)
    private String pushStatus;

    @Column
    private Integer attempts;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
