package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nöbet rutini DENETİM İZİ RAPORU kaydı (2026-12-11, paket D): üretilen her PDF'in numarası, kapsamı, oluşturanı ve iki
 * SHA-256 özeti — {@code file_sha256} dosyanın baytları (doğrulama: "değiştirilmemiş"), {@code data_sha256} PDF'e basılan
 * veri özeti (dosya üretilmeden önce hesaplanır). Kurumsal e-imza DEĞİLDİR; SiteMonitor'ün kendi kaydıdır. Takım silinse de
 * kayıt kalır (takım adı satırda) — yalnız saklama süresiyle silinir.
 */
@Entity
@Table(name = "oncall_routine_audit_reports",
        uniqueConstraints = @UniqueConstraint(name = "uk_orar_uid", columnNames = "report_uid"),
        indexes = {
                @Index(name = "idx_orar_file_sha", columnList = "file_sha256"),
                @Index(name = "idx_orar_data_sha", columnList = "data_sha256"),
                @Index(name = "idx_orar_team_created", columnList = "team_id, created_at")
        })
@Data
@NoArgsConstructor
public class OnCallRoutineAuditReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "report_uid", length = 40, nullable = false)
    private String reportUid;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "team_name", length = 255)
    private String teamName;

    @Column(name = "from_day", length = 10, nullable = false)
    private String fromDay;

    @Column(name = "to_day", length = 10, nullable = false)
    private String toDay;

    @Column(name = "created_by_id")
    private Long createdById;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;

    @Column(name = "created_at", length = 19, nullable = false)
    private String createdAt;

    @Column(name = "data_sha256", length = 64, nullable = false)
    private String dataSha256;

    @Column(name = "file_sha256", length = 64, nullable = false)
    private String fileSha256;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "row_count")
    private Integer rowCount;
}
