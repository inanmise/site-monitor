package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Kişisel nöbet başlangıç hatırlatmasının TALEP satırı (İ3 §12, 2026-12-03): kişi × takım × nöbet başlangıcı başına EN ÇOK
 * bir gönderim (tekil kısıt — iki pod aynı hatırlatmayı iki kez göndermez). Önce SENDING yazılır (talep), sonra gönderilir,
 * sonra son durum koşullu yazılır; 15 dk'dan eski SENDING = gönderen pod durdu → UNKNOWN (yeniden gönderilmez).
 */
@Entity
@Table(name = "oncall_start_reminders",
       uniqueConstraints = @UniqueConstraint(name = "uq_ocsr_user_team_slot", columnNames = {"user_id", "team_id", "slot_start"}))
@Data
@NoArgsConstructor
public class OnCallStartReminder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** Nöbet başlangıcı, UTC {@code yyyy-MM-ddTHH:mm:ss}. */
    @Column(name = "slot_start", nullable = false, length = 30)
    private String slotStart;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN */
    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "mail_status", length = 255)
    private String mailStatus;

    @Column(name = "push_status", length = 40)
    private String pushStatus;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
