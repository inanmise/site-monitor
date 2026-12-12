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
 * Tedarikçi ana bilgisayarının GÜNLÜK ölçümü (2026-12-11, paket B): ana bilgisayar × İstanbul günü başına TEK satır
 * ({@code uq_pqcwd_host_day}). Satır ÖLÇÜMDEN ÖNCE {@code SCANNING} olarak eklenir (talep — iki pod aynı günü iki kez
 * ölçemez); sonra {@code OK | ERROR | TIMEOUT}; yarıda kalan (pod öldü) talep 30 dk sonra {@code INTERRUPTED} kapanır.
 * {@code PqcWatchScanJob} 400 günden eski satırları siler (sınırlı); ana bilgisayar silinince birlikte silinir.
 */
@Entity
@Table(name = "pqc_watch_daily",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcwd_host_day", columnNames = {"host_id", "scan_day"}),
       indexes = {@Index(name = "idx_pqcwd_day_status", columnList = "scan_day, status"),
                  @Index(name = "idx_pqcwd_team_day", columnList = "team_id, scan_day")})
@Getter @Setter @NoArgsConstructor
public class PqcWatchDaily {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "host_id", nullable = false)
    private Long hostId;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "scan_day", nullable = false, length = 10)
    private String scanDay;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "level", length = 16)
    private String level;

    @Column(name = "reasons", length = 200)
    private String reasons;

    @Column(name = "claimed_ms", nullable = false)
    private Long claimedMs;

    @Column(name = "claimed_by", length = 120)
    private String claimedBy;

    @Column(name = "finished_ms")
    private Long finishedMs;
}
