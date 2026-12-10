package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Yönetici özetinin ay notu (R2, 2026-12-10): kapsam (kurum geneli ya da takım) × ay başına tek satır. Kapsamı yapılandıran
 * kişi yazar; posta, PDF ve ekran "Yöneticinin notu" olarak gösterir. {@code scope_key} = {@code org} | {@code team:<id>}.
 */
@Entity
@Table(name = "executive_summary_notes",
        uniqueConstraints = @UniqueConstraint(name = "uk_esn_scope_month",
                columnNames = {"scope_key", "report_year", "report_month"}))
@Data
@NoArgsConstructor
public class ExecutiveSummaryNote {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scope_key", length = 40, nullable = false)
    private String scopeKey;

    /** Takım notunda takım kimliği (kurum notunda null) — takım silinince yetim kuralı temizler. */
    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "report_year", nullable = false)
    private Integer reportYear;

    @Column(name = "report_month", nullable = false)
    private Integer reportMonth;

    @Column(name = "body", columnDefinition = "TEXT")
    private String body;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    /** UTC ISO. */
    @Column(name = "updated_at", length = 40)
    private String updatedAt;

    @Version
    private Long version;
}
