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
 * Kuantum geçişi kabul edilmiş risk / istisna kaydı (2026-12-24, paket K-D): bir envanter kaydı için "bu sertifikanın
 * P-256 CA geçişini şimdilik yapmıyoruz" kararı — gerekçe, sorumlu kişi (takımın etkin üyesi) ve bitiş günü (≤ 2 yıl).
 * Envanter kaydı başına TEK satır ({@code uq_pqce_inventory}). Tablo hiçbir bildirim / alarm üretmez; bitmemiş istisnası
 * olan sertifika Kuantum Geçişi özetinde AYRI sayılır ("kabul edilmiş risk"), bitmiş istisna normal sayıma döner.
 *
 * <p>Yazma YALNIZ {@code PqcExceptionService} hedefli JDBC ifadeleriyle (ekleme — tekil kısıt yarışı kazananı belirler —
 * ve {@code version} koşullu güncelleme / silme). {@code team_id} kaydın SY takımının kopyasıdır (takım taşıma / silme
 * temizliği için); okuma ve yazma kapısı her zaman envanterin GÜNCEL takımını kullanır. Envanter kaydı kalıcı silinince
 * satır aynı işlemde silinir ({@code PermanentDeletionService}); yarıda kalan için yetim saklama kuralı
 * {@code pqc-exceptions-orphan}. {@code owner_user_id} iç kimliktir (yanıtta {@code UserRefWire} opak kimliğe çevirir).
 */
@Entity
@Table(name = "pqc_exceptions",
       uniqueConstraints = @UniqueConstraint(name = "uq_pqce_inventory", columnNames = {"inventory_id"}),
       indexes = @Index(name = "idx_pqce_team", columnList = "team_id"))
@Getter @Setter @NoArgsConstructor
public class PqcException {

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

    @Column(name = "reason", nullable = false, length = 500)
    private String reason;

    /** Sorumlu kişi (iç kimlik; kaydın takımının etkin üyesi olarak seçilir). */
    @Column(name = "owner_user_id")
    private Long ownerUserId;

    /** Bitiş günü {@code yyyy-MM-dd} (İstanbul takvimi; o gün dâhil geçerli). */
    @Column(name = "end_date", nullable = false, length = 10)
    private String endDate;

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
