package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * "Kişiye bildir" gönderiminin bir alıcısı (2026-12-02). Gönderim İDDİA ile yapılır: {@code state} PENDING → SENDING
 * (koşullu UPDATE, {@code claimed_at}) → DONE; 15 dk SENDING kalan satır UNKNOWN olur ve yeniden gönderilmez. Kanal sonuçları
 * {@code mail_state} / {@code push_state} (gönderimde ön karar: SKIPPED + neden). {@code seen_at} alıcının "Gördüm" onayı;
 * {@code reminded_at} tek hatırlatmanın iddiası. Yalnız düz SQL yazar.
 */
@Entity
@Table(name = "oncall_routine_share_recipients",
        indexes = {
                @Index(name = "idx_orsr_share", columnList = "share_id"),
                @Index(name = "idx_orsr_user_seen", columnList = "user_id, seen_at"),
                @Index(name = "idx_orsr_state_claimed", columnList = "state, claimed_at"),
                @Index(name = "idx_orsr_mail_due", columnList = "mail_state, mail_due_at"),
                // sorun kartı "Bildirilenler" / görülmemiş / önceki alıcılar / yanıt postası aralığı (problem_id IN …)
                @Index(name = "idx_orsr_problem", columnList = "problem_id, id"),
                // hatırlatma adayları (son 24 sa aralığı, her tur) + saklama (AGE created_at)
                @Index(name = "idx_orsr_created", columnList = "created_at"),
                // takılı hatırlatma (SENDING → UNKNOWN)
                @Index(name = "idx_orsr_remind", columnList = "remind_state, reminded_at")
        })
@Data
@NoArgsConstructor
public class OnCallRoutineShareRecipient {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "share_id", nullable = false)
    private Long shareId;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** Gönderimin türü (sorgular birleştirme yapmasın diye kopya): SHARE | ASSIGN | RESOLVED | REPLY. */
    @Column(length = 12, nullable = false)
    private String kind;

    /** Gönderimin sorunu (yanıt özeti ve tekrar sınırı için kopya). */
    @Column(name = "problem_id")
    private Long problemId;

    @JsonIgnore
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "user_name", length = 200)
    private String userName;

    /** Takım dışı alıcı (rutin erişimi yok — yalnız bildirim). */
    @Column(nullable = false)
    private Boolean external = false;

    /** PENDING | SENDING | DONE | UNKNOWN. */
    @Column(length = 12, nullable = false)
    private String state;

    /** PENDING | WAIT | SENDING | SENT | QUEUED | SKIPPED | FAILED | UNKNOWN. */
    @Column(name = "mail_state", length = 12)
    private String mailState;

    @Column(name = "mail_reason", length = 32)
    private String mailReason;

    @Column(name = "mail_status", length = 255)
    private String mailStatus;

    @Column(name = "mail_due_at", length = 19)
    private String mailDueAt;

    @Column(name = "mail_at", length = 19)
    private String mailAt;

    @Column(name = "mail_log_id")
    private Long mailLogId;

    /** PENDING | SENT | SKIPPED | FAILED. */
    @Column(name = "push_state", length = 12)
    private String pushState;

    @Column(name = "push_reason", length = 32)
    private String pushReason;

    @Column(name = "seen_at", length = 19)
    private String seenAt;

    @Column(name = "reminded_at", length = 19)
    private String remindedAt;

    /** SENDING | SENT | SKIPPED | FAILED | UNKNOWN | MUTED. */
    @Column(name = "remind_state", length = 12)
    private String remindState;

    @Column(name = "claimed_at", length = 19)
    private String claimedAt;

    @Column(name = "claimed_by", length = 120)
    private String claimedBy;

    @Column(name = "finished_at", length = 19)
    private String finishedAt;

    @Column(name = "created_at", length = 19, nullable = false)
    private String createdAt;
}
