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
 * Kuantum geçişi hazırlığının GÜNLÜK görüntüsü (2026-12-11, paket D2 — eğilim / burn-down).
 *
 * <p>Gün × kova başına TEK satır ({@code uq_pqcd_day_team}): {@code team_key} = sorumlu (SY) takım kimliği, {@code 0} = kurum,
 * {@code -1} = takımsız. Tüm Sertifikalar ve Kuantum Geçişi sayfası sertifikayı yalnız SY takımında saydığı için takım
 * kovaları ÜST ÜSTE BİNMEZ: kapsamlı kullanıcının serisi görebildiği kovaların toplamıdır. Seviye sayıları
 * {@code PqcReadiness} seviyeleri. Yazım {@code INSERT … ON CONFLICT DO NOTHING}; {@code PqcSnapshotJob} her yazımda
 * {@value com.sitemonitor.service.crypto.PqcDailyService#KEEP_DAYS} günden eski satırı siler → SINIRLI tablo. Kişisel veri yok.
 *
 * <p>Satırlar JDBC ile yazılır / okunur (repository yok); entity yalnız tabloyu {@code ddl-auto} ile kurar.
 */
@Entity
@Table(name = "pqc_daily",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcd_day_team", columnNames = {"snap_day", "team_key"}),
       indexes = @Index(name = "idx_pqcd_team_day", columnList = "team_key, snap_day"))
@Getter @Setter @NoArgsConstructor
public class PqcDaily {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Europe/Istanbul takvim günü ({@code yyyy-MM-dd}). */
    @Column(name = "snap_day", nullable = false, length = 10)
    private String snapDay;

    /** SY takım kimliği; 0 = kurum, -1 = takımsız. */
    @Column(name = "team_key", nullable = false)
    private Long teamKey;

    @Column(name = "critical_count", nullable = false)
    private Integer criticalCount;

    @Column(name = "risk_count", nullable = false)
    private Integer riskCount;

    @Column(name = "partial_count", nullable = false)
    private Integer partialCount;

    @Column(name = "ready_count", nullable = false)
    private Integer readyCount;

    @Column(name = "unknown_count", nullable = false)
    private Integer unknownCount;

    @Column(name = "na_count", nullable = false)
    private Integer naCount;

    /** UTC ISO yazım anı. */
    @Column(name = "created_at", length = 30)
    private String createdAt;
}
