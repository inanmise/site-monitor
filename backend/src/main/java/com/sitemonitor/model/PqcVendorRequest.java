package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Tedarikçi / dış taraf takibi (2026-12-12, kuantum geçişi paket G2): envanterde {@code external_vendor = true} olan ve
 * kuantum seviyesi CRITICAL / RISK olan bir kayıt için tedarikçiden istenen düzeltmenin takibi. Envanter kaydı başına
 * TEK satır ({@code uq_pqcvr_inventory}). Tablo hiçbir bildirim / alarm üretmez.
 *
 * <p>Yazma YALNIZ {@code PqcVendorService} hedefli JDBC ifadeleriyle: ekleme (tekil kısıt yarışı kazananı belirler) ve
 * {@code version} koşullu güncelleme (iyimser kilit — eski sürümle gelen kayıt 409 alır, eşzamanlı başka bir düzenlemenin
 * değeri ezilmez). {@code team_id} kaydın SY takımının kopyasıdır (takım taşıma / silme temizliği için); okuma ve yazma
 * kapısı her zaman envanterin GÜNCEL takımını kullanır. Envanter kaydı kalıcı silinince satır aynı işlemde silinir
 * ({@code PermanentDeletionService}); yarıda kalan için yetim saklama kuralı {@code pqc-vendor-requests-orphan}.
 */
@Entity
@Table(name = "pqc_vendor_requests",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqcvr_inventory", columnNames = {"inventory_id"}),
       indexes = @Index(name = "idx_pqcvr_team", columnList = "team_id"))
@Getter @Setter @NoArgsConstructor
public class PqcVendorRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "inventory_id", nullable = false)
    private Long inventoryId;

    @Column(name = "team_id")
    private Long teamId;

    /** Kaydın alan adı (yazma anındaki kopya; denetim ve yetim satır teşhisi için). */
    @Column(name = "domain", length = 255)
    private String domain;

    /** {@code PqcVendorService.STATUSES} (adlar kalıcı). */
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "vendor_name", length = 200)
    private String vendorName;

    @Column(name = "vendor_contact", length = 300)
    private String vendorContact;

    /** Son temas günü {@code yyyy-MM-dd} (İstanbul takvimi). */
    @Column(name = "last_contact_date", length = 10)
    private String lastContactDate;

    /** Tedarikçinin söz verdiği / beklenen gün {@code yyyy-MM-dd}. */
    @Column(name = "expected_date", length = 10)
    private String expectedDate;

    @Column(name = "note", length = 1000)
    private String note;

    @Column(name = "created_at", nullable = false, length = 30)
    private String createdAt;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;

    @Column(name = "updated_at", nullable = false, length = 30)
    private String updatedAt;

    @Column(name = "updated_by_name", length = 200)
    private String updatedByName;

    /** İyimser kilit: her yazmada +1, istemci okuduğu sürümü geri gönderir (farklıysa 409). */
    @Version
    @Column(name = "version", nullable = false)
    private Long version;
}
