package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Teknik hata raporunda PO'nun bölüm notu (2026-12-25, UX turu paket B — "PO onaydan önce bölüme not düşüp 'değişiklik
 * iste' diyebilsin"). Not raporun bir bölümüne (isteğe bağlı bir alanına) bağlıdır.
 *
 * <p>Yaşam döngüsü: onay BEKLERKEN onaylayıcı notu yazar → TASLAK ({@code submitted_at} boş; yalnız onaylayıcılar
 * görür). "Değişiklik iste" (red yolu) kazanınca taslaklar GÖNDERİLİR ({@code submitted_at} = karar anı; rapor okuyan
 * herkes görür) ve karar postasında bölüm bölüm listelenir. Onay kazanınca taslaklar silinir, açık gönderilmiş notlar
 * onayla birlikte KAPANIR. Ekip bir notu "Çözüldü" diye kapatabilir ({@code resolved_at}).
 *
 * <p>Takım / kanal kimliği tutulmaz (takım taşımada güncellenecek denormalize sütun yok): rapor silinince aynı işlemde
 * silinir, yetim satırı saklama kuralı temizler. Kişi kimlikleri dışarı verilmez, yalnız yazıldığı andaki ad.
 */
@Entity
@Table(name = "tech_error_review_notes",
        indexes = @Index(name = "idx_terevn_report", columnList = "report_id, id"))
@Data
@NoArgsConstructor
public class TechErrorReviewNote {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "report_id", nullable = false)
    private Long reportId;

    @Column(name = "section_id", nullable = false, length = 64)
    private String sectionId;

    /** İsteğe bağlı: bölümün bir alanı (ölçüm alanı). */
    @Column(name = "field_id", length = 64)
    private String fieldId;

    @Column(nullable = false, length = 1000)
    private String note;

    @JsonIgnore
    @Column(name = "author_id")
    private Long authorId;

    @Column(name = "author_name", length = 200)
    private String authorName;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** Boş = taslak (karar verilmedi); dolu = "Değişiklik iste" ile ekibe gönderildi. */
    @Column(name = "submitted_at")
    private Instant submittedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @JsonIgnore
    @Column(name = "resolved_by_id")
    private Long resolvedById;

    @Column(name = "resolved_by_name", length = 200)
    private String resolvedByName;
}
