package com.sitemonitor.repository;

import com.sitemonitor.model.ReminderNotice;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReminderNoticeRepository extends JpaRepository<ReminderNotice, Long> {

    /** Bu turun adaylarının mevcut talepleri — kimlik + başvuru kümesiyle sınırlı (çağıran 500'lük parçalar). */
    @Query("SELECT n FROM ReminderNotice n WHERE n.reminderId IN :ids AND n.refKey IN :refs")
    List<ReminderNotice> findClaims(@Param("ids") Collection<Long> ids, @Param("refs") Collection<String> refs);

    /** Son durum — yalnız bu talebin (SENDING + aynı talep anı) satırı; 0 = talep el değiştirdi. */
    @Modifying
    @Transactional
    @Query("UPDATE ReminderNotice n SET n.status = :status, n.mailStatus = :mail, n.pushStatus = :push, n.finishedAt = :at "
            + "WHERE n.id = :id AND n.status = 'SENDING' AND n.claimedAt = :claimedAt")
    int finish(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("status") String status,
               @Param("mail") String mail, @Param("push") String push, @Param("at") String at);

    /**
     * Başarısız (hiçbir kanal ulaşmadı) talebi yeniden talep eder — koşullu: hâlâ FAILED, deneme sınırın altında, son deneme
     * {@code before}'dan eski. 1 = bu tur gönderir; 0 = başka pod aldı ya da sınır doldu.
     */
    @Modifying
    @Transactional
    @Query("UPDATE ReminderNotice n SET n.status = 'SENDING', n.claimedAt = :claimedAt, n.attempts = n.attempts + 1 "
            + "WHERE n.id = :id AND n.status = 'FAILED' AND n.attempts < :maxAttempts AND n.finishedAt < :before")
    int reclaim(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("maxAttempts") int maxAttempts,
                @Param("before") String before);

    boolean existsByStatus(String status);

    /** Yeniden denenebilir başarısız talepler (deneme sınırı altında, son denemesi {@code before}'dan eski) — sınırlı. */
    @Query("SELECT n FROM ReminderNotice n WHERE n.status = 'FAILED' AND n.attempts < :maxAttempts AND n.finishedAt < :before "
            + "ORDER BY n.id ASC")
    List<ReminderNotice> findRetryable(@Param("maxAttempts") int maxAttempts, @Param("before") String before, Pageable page);

    /** Saklama: verilen andan eski kapanmış talepler (yalnız SENDING dışı). */
    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderNotice n WHERE n.createdAt < :before AND n.status <> 'SENDING'")
    int deleteFinishedBefore(@Param("before") String before);

    /** Yarıda kalmış talepler (gönderen pod durdu) — sınırlı. */
    List<ReminderNotice> findByStatusAndClaimedAtLessThanOrderByIdAsc(String status, String before, Pageable page);

    /** Yarıda kalan talebi UNKNOWN yapar (koşullu — iki pod aynı satırı yalnız bir kez işler). */
    @Modifying
    @Transactional
    @Query("UPDATE ReminderNotice n SET n.status = 'UNKNOWN', n.finishedAt = :at WHERE n.id = :id AND n.status = 'SENDING'")
    int markUnknown(@Param("id") Long id, @Param("at") String at);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderNotice n WHERE n.reminderId IN :ids")
    int deleteForReminders(@Param("ids") Collection<Long> ids);
}
