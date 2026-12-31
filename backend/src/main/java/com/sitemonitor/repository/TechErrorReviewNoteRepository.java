package com.sitemonitor.repository;

import com.sitemonitor.model.TechErrorReviewNote;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/**
 * PO bölüm notları (2026-12-25, UX paket B). Yazmalar hedefli koşullu sorgular — okunan varlık geri yazılmaz (eşzamanlı
 * karar / çözüm birbirini ezmez).
 */
public interface TechErrorReviewNoteRepository extends JpaRepository<TechErrorReviewNote, Long> {

    /** Raporun notları, en yeni önce (sınırlı sayfa — çağıran ters çevirir). */
    @Query("SELECT n FROM TechErrorReviewNote n WHERE n.reportId = :reportId ORDER BY n.id DESC")
    List<TechErrorReviewNote> newestFirst(@Param("reportId") Long reportId, Pageable page);

    /** Raporun taslak (gönderilmemiş) notları, yazılış sırasıyla. */
    @Query("SELECT n FROM TechErrorReviewNote n WHERE n.reportId = :reportId AND n.submittedAt IS NULL ORDER BY n.id")
    List<TechErrorReviewNote> drafts(@Param("reportId") Long reportId);

    long countByReportIdAndSubmittedAtIsNull(Long reportId);

    /** "Değişiklik iste" kazandı: taslaklar ekibe gönderildi. */
    @Modifying
    @Transactional
    @Query("UPDATE TechErrorReviewNote n SET n.submittedAt = :at WHERE n.reportId = :reportId AND n.submittedAt IS NULL")
    int submitDrafts(@Param("reportId") Long reportId, @Param("at") Instant at);

    /** Onay kazandı: taslaklar anlamsız — silinir. */
    @Modifying
    @Transactional
    @Query("DELETE FROM TechErrorReviewNote n WHERE n.reportId = :reportId AND n.submittedAt IS NULL")
    int deleteDrafts(@Param("reportId") Long reportId);

    /** Onay kazandı: önceki turların açık notları onayla birlikte kapanır. */
    @Modifying
    @Transactional
    @Query("UPDATE TechErrorReviewNote n SET n.resolvedAt = :at, n.resolvedById = :by, n.resolvedByName = :name "
            + "WHERE n.reportId = :reportId AND n.submittedAt IS NOT NULL AND n.resolvedAt IS NULL")
    int resolveAllOpen(@Param("reportId") Long reportId, @Param("at") Instant at, @Param("by") Long by, @Param("name") String name);

    /** Ekip tek notu "Çözüldü" diye kapatır — yalnız gönderilmiş ve açık not (0 satır = zaten kapalı / yok). */
    @Modifying
    @Transactional
    @Query("UPDATE TechErrorReviewNote n SET n.resolvedAt = :at, n.resolvedById = :by, n.resolvedByName = :name "
            + "WHERE n.id = :id AND n.reportId = :reportId AND n.submittedAt IS NOT NULL AND n.resolvedAt IS NULL")
    int resolveOne(@Param("id") Long id, @Param("reportId") Long reportId, @Param("at") Instant at, @Param("by") Long by,
                   @Param("name") String name);

    /** Yazarın kendi taslağını silmesi (gönderilmiş not silinmez). */
    @Modifying
    @Transactional
    @Query("DELETE FROM TechErrorReviewNote n WHERE n.id = :id AND n.reportId = :reportId AND n.submittedAt IS NULL "
            + "AND n.authorId = :by")
    int deleteOwnDraft(@Param("id") Long id, @Param("reportId") Long reportId, @Param("by") Long by);

    @Modifying
    @Transactional
    @Query("DELETE FROM TechErrorReviewNote n WHERE n.reportId = :reportId")
    int deleteAllForReport(@Param("reportId") Long reportId);

    @Modifying
    @Transactional
    @Query("DELETE FROM TechErrorReviewNote n WHERE n.reportId IN :reportIds")
    int deleteAllForReports(@Param("reportIds") Collection<Long> reportIds);
}
