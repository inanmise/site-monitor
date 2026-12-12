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
 * Kuantum geçişi TOPLU taraması (2026-12-11, paket B) — kişinin yapıştırdığı ≤ 200 ana bilgisayarın tek seferlik ölçümü.
 * KİŞİSEL: yalnız başlatan görür ({@code owner_user_id}). Durum makinesi {@code RUNNING → DONE | CANCELLED | INTERRUPTED |
 * FAILED}; yazımlar JDBC ile koşullu ({@code PqcBulkScanService}). {@code active_owner} yalnız RUNNING iken sahibin kimliğini
 * taşır ve TEKİLDİR ({@code uq_pqcbs_active_owner}) — iki pod / iki sekme aynı kişiye ikinci taramayı başlatamaz.
 * {@code heartbeat_ms} koşan pod'un nabzı; eskiyen RUNNING satırı okunurken {@code INTERRUPTED} kapatılır. 30 günden eski
 * satırlar her yeni taramada silinir (sınırlı).
 *
 * <p>Satırlar JDBC ile yazılır / okunur; entity yalnız tabloyu {@code ddl-auto} ile kurar.
 */
@Entity
@Table(name = "pqc_bulk_scans",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcbs_active_owner", columnNames = {"active_owner"}),
       indexes = @Index(name = "idx_pqcbs_owner_created", columnList = "owner_user_id, created_ms"))
@Getter @Setter @NoArgsConstructor
public class PqcBulkScan {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_user_id", nullable = false)
    private Long ownerUserId;

    @Column(name = "owner_name", length = 200)
    private String ownerName;

    /** RUNNING iken sahibin kimliği, bitince NULL (kişi başına tek koşan tarama). */
    @Column(name = "active_owner")
    private Long activeOwner;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "end_reason", length = 24)
    private String endReason;

    @Column(name = "use_proxy", nullable = false)
    private Boolean useProxy;

    @Column(name = "total_count", nullable = false)
    private Integer totalCount;

    @Column(name = "done_count", nullable = false)
    private Integer doneCount;

    @Column(name = "invalid_count", nullable = false)
    private Integer invalidCount;

    /** Hedefler: [{i, h, p}] (≤ 200). */
    @Column(name = "targets_json", nullable = false, columnDefinition = "TEXT")
    private String targetsJson;

    @Column(name = "cancel_requested", nullable = false)
    private Boolean cancelRequested;

    @Column(name = "pod", length = 120)
    private String pod;

    @Column(name = "created_ms", nullable = false)
    private Long createdMs;

    @Column(name = "heartbeat_ms", nullable = false)
    private Long heartbeatMs;

    @Column(name = "finished_ms")
    private Long finishedMs;
}
