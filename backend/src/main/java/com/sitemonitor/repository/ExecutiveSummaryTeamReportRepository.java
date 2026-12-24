package com.sitemonitor.repository;

import com.sitemonitor.model.ExecutiveSummaryTeamReport;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Takım yönetici özeti gönderim kayıtları (takım × ay başına tek satır). */
public interface ExecutiveSummaryTeamReportRepository extends JpaRepository<ExecutiveSummaryTeamReport, Long> {

    Optional<ExecutiveSummaryTeamReport> findByTeamIdAndReportYearAndReportMonth(Long teamId, Integer reportYear,
                                                                               Integer reportMonth);

    /** Takımın geçmişi — en yeni ay önce. */
    List<ExecutiveSummaryTeamReport> findByTeamIdOrderByReportYearDescReportMonthDesc(Long teamId, Pageable pageable);

    /** Bir ayın bütün takım kayıtları (ayar listesindeki "son gönderim" sütunu — tek sorgu). */
    List<ExecutiveSummaryTeamReport> findByReportYearAndReportMonthAndTeamIdIn(Integer reportYear, Integer reportMonth,
                                                                               Collection<Long> teamIds);

    /** Koşullu YENİDEN TALEP — {@code ExecutiveSummaryReportRepository#reclaim} ile aynı sözleşme. */
    @Modifying
    @Transactional
    @Query("""
            UPDATE ExecutiveSummaryTeamReport r
               SET r.status = 'SENDING', r.attempts = :nextAttempts, r.claimedAt = :claimedAt,
                   r.triggerKind = :triggerKind, r.actor = :actor, r.sendStartedClaim = NULL, r.sendTraceName = NULL
             WHERE r.id = :id AND r.status = :expectedStatus AND r.attempts = :expectedAttempts
            """)
    int reclaim(@Param("id") Long id, @Param("expectedStatus") String expectedStatus,
                @Param("expectedAttempts") Integer expectedAttempts, @Param("nextAttempts") Integer nextAttempts,
                @Param("claimedAt") String claimedAt, @Param("triggerKind") String triggerKind,
                @Param("actor") String actor);

    /**
     * KOŞULLU bitirme (çok pod R2a, MP-42, 2026-10-22): yalnız hâlâ BU talebin ({@code claimedAt}) SENDING satırı yazılır —
     * yarıda kalan talebi devralan başka bir pod ile eski sahip birbirinin sonucunu ezmez (eskiden bütün varlık kaydediliyordu).
     * Dönen: güncellenen satır sayısı (0 = talep artık bu çağıranın değil).
     */
    @Modifying
    @Transactional
    @Query("""
            UPDATE ExecutiveSummaryTeamReport r
               SET r.status = :status, r.recipientCount = :recipients, r.chunkCount = :chunks, r.detail = :detail,
                   r.subject = :subject, r.summaryStatus = :summaryStatus, r.summaryJson = :summaryJson, r.sentAt = :sentAt
             WHERE r.id = :id AND r.status = 'SENDING' AND r.claimedAt = :claimedAt
            """)
    int finishIfClaimed(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("status") String status,
                        @Param("recipients") Integer recipients, @Param("chunks") Integer chunks, @Param("detail") String detail,
                        @Param("subject") String subject, @Param("summaryStatus") String summaryStatus,
                        @Param("summaryJson") String summaryJson, @Param("sentAt") String sentAt);

    /**
     * Gönderim BAŞLADI işareti (R2a inceleme REP-1, 2026-10-23): ilk BCC diliminden ÖNCE, yalnız hâlâ BU talebin
     * ({@code claimedAt}) SENDING satırına — işaret + iz adı + planlanan alıcı / dilim sayısı. 0 satır = talep başkasına
     * geçmiş, bu çağıran GÖNDERMEZ.
     */
    @Modifying
    @Transactional
    @Query("""
            UPDATE ExecutiveSummaryTeamReport r
               SET r.sendStartedClaim = :claimedAt, r.sendTraceName = :traceName,
                   r.recipientCount = :recipients, r.chunkCount = :chunks
             WHERE r.id = :id AND r.status = 'SENDING' AND r.claimedAt = :claimedAt
            """)
    int markSendStarted(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("traceName") String traceName,
                        @Param("recipients") Integer recipients, @Param("chunks") Integer chunks);


    /**
     * Seçilebilir pencereden eski kayıtlar ({@code yıl × 12 + ay < cutoff}). Zamanlanmış gönderim her koşuda çağırır —
     * tablo takım × 25 aydan fazla büyümez. Dönen: silinen satır sayısı.
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM ExecutiveSummaryTeamReport r WHERE (r.reportYear * 12 + r.reportMonth) < :cutoff")
    int deleteOlderThan(@Param("cutoff") int cutoff);

    /**
     * Gözden geçirmeye BIRAKMA (2026-12-10, R2): yalnız hâlâ BU talebin ({@code claimedAt}) SENDING satırı
     * {@code AWAITING_REVIEW} olur ({@code review_state = PENDING}); özet fotoğrafı saklanır, {@code sent_at} = gözden geçirmenin
     * başladığı an (kendiliğinden gönderim süresi buradan sayılır). Dönen: güncellenen satır (0 = talep başkasında).
     */
    @Modifying
    @Transactional
    @Query("""
            UPDATE ExecutiveSummaryTeamReport r
               SET r.status = 'AWAITING_REVIEW', r.reviewState = 'PENDING', r.reviewedBy = NULL, r.reviewedAt = NULL,
                   r.recipientCount = 0, r.chunkCount = 0, r.detail = :detail, r.subject = :subject,
                   r.summaryStatus = :summaryStatus, r.summaryJson = :summaryJson, r.sentAt = :sentAt
             WHERE r.id = :id AND r.status = 'SENDING' AND r.claimedAt = :claimedAt
            """)
    int finishAwaitingReview(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("detail") String detail,
                             @Param("subject") String subject, @Param("summaryStatus") String summaryStatus,
                             @Param("summaryJson") String summaryJson, @Param("sentAt") String sentAt);

    /**
     * Gözden geçirilen ayın gönderim TALEBİ (2026-12-10, R2): yalnız hâlâ okunan ({@code reviewStartedAt}) AWAITING_REVIEW
     * satırı SENDING'e çekilir ve onay damgası yazılır — iki onay / onay + kendiliğinden gönderim yarışında yalnız biri
     * 1 satır günceller. Deneme sayısı değişmez (gözden geçirme bir deneme değildir).
     */
    @Modifying
    @Transactional
    @Query("""
            UPDATE ExecutiveSummaryTeamReport r
               SET r.status = 'SENDING', r.claimedAt = :claimedAt, r.triggerKind = :triggerKind, r.actor = :actor,
                   r.reviewState = :reviewState, r.reviewedBy = :actor, r.reviewedAt = :claimedAt,
                   r.sendStartedClaim = NULL, r.sendTraceName = NULL
             WHERE r.id = :id AND r.status = 'AWAITING_REVIEW' AND r.sentAt = :reviewStartedAt
            """)
    int claimReview(@Param("id") Long id, @Param("reviewStartedAt") String reviewStartedAt,
                    @Param("claimedAt") String claimedAt, @Param("triggerKind") String triggerKind,
                    @Param("actor") String actor, @Param("reviewState") String reviewState);

    /** Gözden geçirme bekleyen ya da onaydan sonra gönderiliyor görünen satırlar (kendiliğinden gönderim / kurtarma turu). */
    List<ExecutiveSummaryTeamReport> findByStatusIn(java.util.Collection<String> statuses);

    /** Gözden geçirilmiş takım aylarının kurtarma / yeniden deneme turu (prod kapısı 2026-12-24). */
    List<ExecutiveSummaryTeamReport> findByStatusInAndReviewStateIn(java.util.Collection<String> statuses,
                                                                    java.util.Collection<String> reviewStates);
}
