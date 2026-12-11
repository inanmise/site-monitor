package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Takımın nöbet rutini RAPOR ayarları (2026-12-11, paket D): aylık uyum raporu açık mı (varsayılan KAPALI — satır yoksa
 * kapalı). Takım başına TEK satır; yalnız koşullu UPDATE / INSERT … ON CONFLICT ile yazılır.
 */
@Entity
@Table(name = "oncall_routine_report_settings")
@Data
@NoArgsConstructor
public class OnCallRoutineReportSetting {

    @Id
    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "monthly_report", nullable = false)
    private Boolean monthlyReport = false;

    @Column(name = "updated_by_name", length = 200)
    private String updatedByName;

    @Column(name = "updated_at", length = 19)
    private String updatedAt;
}
