package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Sertifika başına son bilinen KARARA BAĞLANMIŞ kuantum hazırlık seviyesi (2026-12-12, paket E — gerileme bildiriminin
 * karşılaştırma tabanı). Anahtar envanter alan adıdır (önbellekli sertifika listesi envanter kimliği taşımaz).
 * UNKNOWN / NOT_APPLICABLE asla yazılmaz (ölçüm eksikliği tabanı bozmaz). Yazımlar JDBC ile, yalnız seviye DEĞİŞİNCE
 * ({@code PqcNoticeService}); entity yalnız tabloyu kurar. Envanterden silinen alan adının satırı her turda budanır
 * (RetentionCatalog yetim kuralı da var). Kişisel veri yok.
 */
@Entity
@Table(name = "pqc_level_status")
@Getter @Setter @NoArgsConstructor
public class PqcLevelStatus {

    @Id
    @Column(name = "domain", length = 255)
    private String domain;

    /** READY | PARTIAL | RISK | CRITICAL. */
    @Column(name = "level", length = 16, nullable = false)
    private String level;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;
}
