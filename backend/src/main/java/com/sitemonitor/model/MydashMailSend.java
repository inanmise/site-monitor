package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Sabah özeti gönderim talebi (P-D, 2026-12-25). Kişi × İstanbul günü TEKİL — gönderimden ÖNCE eklenir (iki pod aynı günü
 * yalnız bir kez gönderir). Durum: SENDING → SENT | SKIPPED | FAILED; 15 dakikadan eski SENDING UNKNOWN olur ve yeniden
 * gönderilmez.
 */
@Entity
@Table(name = "mydash_mail_sends",
        uniqueConstraints = @UniqueConstraint(name = "uq_mdms_user_day", columnNames = {"user_id", "send_day"}))
@Data
@NoArgsConstructor
public class MydashMailSend {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** İstanbul günü {@code yyyy-MM-dd}. */
    @Column(name = "send_day", length = 10, nullable = false)
    private String sendDay;

    @Column(length = 20, nullable = false)
    private String status;

    @Column(name = "mail_status", length = 255)
    private String mailStatus;

    @Column(name = "claimed_at", length = 30)
    private String claimedAt;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
