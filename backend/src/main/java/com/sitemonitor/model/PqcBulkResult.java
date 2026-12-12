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
 * Toplu taramanın ana bilgisayar başına sonucu (2026-12-11, paket B): tarama × hedef sırası başına TEK satır
 * ({@code uq_pqcbr_scan_idx}). {@code result_json} = {@code PqcHostProbe.compact} özeti (≤ birkaç KB, kişisel veri yok).
 * Tarama silinince birlikte silinir; yetim satır saklama kuralıyla temizlenir.
 */
@Entity
@Table(name = "pqc_bulk_results",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcbr_scan_idx", columnNames = {"scan_id", "idx"}),
       indexes = @Index(name = "idx_pqcbr_scan_id", columnList = "scan_id, id"))
@Getter @Setter @NoArgsConstructor
public class PqcBulkResult {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false)
    private Long scanId;

    @Column(name = "idx", nullable = false)
    private Integer idx;

    @Column(name = "host", nullable = false, length = 253)
    private String host;

    @Column(name = "port", nullable = false)
    private Integer port;

    @Column(name = "level", length = 16)
    private String level;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "result_json", nullable = false, columnDefinition = "TEXT")
    private String resultJson;

    @Column(name = "created_ms", nullable = false)
    private Long createdMs;
}
