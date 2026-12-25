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
 * Tedarikçi izleme listesi (2026-12-11, kuantum geçişi paket B): TAKIMA ait dış ana bilgisayar (envanterde olması gerekmez).
 * Takım × ad × port TEKİL ({@code uq_pqcwh_team_host}); takım başına en çok 200. {@code PqcWatchScanJob} her gün bir kez
 * ölçer; son sonuç {@code last_*} sütunlarında, günlük seviye {@code pqc_watch_daily}'de. Bildirim / alarm ÜRETMEZ.
 * {@code last_*} yalnız iş tarafından hedefli UPDATE ile yazılır. Takım silinince yetim satır saklama kuralıyla silinir.
 */
@Entity
@Table(name = "pqc_watch_hosts",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcwh_team_host", columnNames = {"team_id", "host", "port"}),
       indexes = @Index(name = "idx_pqcwh_team", columnList = "team_id"))
@Getter @Setter @NoArgsConstructor
public class PqcWatchHost {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "host", nullable = false, length = 253)
    private String host;

    @Column(name = "port", nullable = false)
    private Integer port;

    /**
     * Ölçüm türü (2026-12-24, paket K-B): {@code ssh} / {@code mail} (MX) açıkça; {@code tls} yalnız port 22'deki açık
     * TLS girdisi için; NULL = port 22 ise SSH, değilse TLS (paket B satırları). Yalnız ekleme yazar.
     */
    @Column(name = "scan_kind", length = 8)
    private String scanKind;

    @Column(name = "use_proxy", nullable = false)
    private Boolean useProxy;

    @Column(name = "note", length = 200)
    private String note;

    @Column(name = "created_ms", nullable = false)
    private Long createdMs;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;

    @Column(name = "updated_ms", nullable = false)
    private Long updatedMs;

    @Column(name = "last_scan_ms")
    private Long lastScanMs;

    @Column(name = "last_status", length = 16)
    private String lastStatus;

    @Column(name = "last_level", length = 16)
    private String lastLevel;

    @Column(name = "last_result_json", columnDefinition = "TEXT")
    private String lastResultJson;
}
