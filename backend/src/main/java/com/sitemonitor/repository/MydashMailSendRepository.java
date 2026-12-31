package com.sitemonitor.repository;

import com.sitemonitor.model.MydashMailSend;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface MydashMailSendRepository extends JpaRepository<MydashMailSend, Long> {

    boolean existsByUserIdAndSendDay(Long userId, String sendDay);

    /** Ucuz kapı: yarım kalmış talep var mı (abonelik kapansa da UNKNOWN süpürmesi koşsun). */
    boolean existsByStatus(String status);

    /** Verilen gün için talebi olan kişiler (tek sorgu; çağıran boş koleksiyon göndermez). */
    @Query("SELECT s.userId FROM MydashMailSend s WHERE s.sendDay = :day AND s.userId IN :ids")
    List<Long> findClaimedUserIds(@Param("day") String day, @Param("ids") Collection<Long> ids);

    /** Kişinin son talebi (ayarlar ekranındaki "son gönderim" satırı). */
    Optional<MydashMailSend> findTopByUserIdOrderByIdDesc(Long userId);

    /** Son durum — yalnız bu talebin (SENDING + aynı talep anı) satırı; 0 = talep el değiştirdi. */
    @Modifying
    @Transactional
    @Query("UPDATE MydashMailSend s SET s.status = :status, s.mailStatus = :mail, s.finishedAt = :at "
            + "WHERE s.id = :id AND s.status = 'SENDING' AND s.claimedAt = :claimedAt")
    int finish(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("status") String status,
               @Param("mail") String mail, @Param("at") String at);

    /** {@link #finish} + gönderimin günlük satırı kimliği (kuyruktaki postanın sonucu sonradan buradan okunur). */
    @Modifying
    @Transactional
    @Query("UPDATE MydashMailSend s SET s.status = :status, s.mailStatus = :mail, s.finishedAt = :at, s.mailLogId = :logId "
            + "WHERE s.id = :id AND s.status = 'SENDING' AND s.claimedAt = :claimedAt")
    int finishWithLog(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("status") String status,
                      @Param("mail") String mail, @Param("at") String at, @Param("logId") Long logId);

    /** Posta sunucusu kuyruğuna alınmış, günlük satırı bilinen gönderimler (sınırlı). */
    @Query("SELECT s FROM MydashMailSend s WHERE s.status = 'SENT' AND s.mailStatus LIKE 'QUEUED%' "
            + "AND s.mailLogId IS NOT NULL ORDER BY s.id ASC")
    List<MydashMailSend> findQueued(Pageable page);

    /** Kuyruktaki postanın gerçek sonucunu yazar — yalnız okunan durum + posta durumu hâlâ yerindeyse. */
    @Modifying
    @Transactional
    @Query("UPDATE MydashMailSend s SET s.status = :status, s.mailStatus = :mail "
            + "WHERE s.id = :id AND s.status = :seenStatus AND s.mailStatus = :seenMail")
    int settleQueued(@Param("id") Long id, @Param("seenStatus") String seenStatus, @Param("seenMail") String seenMail,
                     @Param("status") String status, @Param("mail") String mail);

    /** Kişinin verilen günden önceki son talebi (pasif hesap izinin her gün tekrarlanmaması için). */
    Optional<MydashMailSend> findTopByUserIdAndSendDayLessThanOrderBySendDayDesc(Long userId, String sendDay);

    /** Yarıda kalmış talepler (gönderen pod durdu) — sınırlı. */
    List<MydashMailSend> findByStatusAndClaimedAtLessThanOrderByIdAsc(String status, String before, Pageable page);

    /** Yarıda kalan talebi UNKNOWN yapar (koşullu — iki pod aynı satırı yalnız bir kez işler). */
    @Modifying
    @Transactional
    @Query("UPDATE MydashMailSend s SET s.status = 'UNKNOWN', s.finishedAt = :at WHERE s.id = :id AND s.status = 'SENDING'")
    int markUnknown(@Param("id") Long id, @Param("at") String at);

    /** Kendi kendini budama — {@code created_at} eşikten eski satırlar (toplu JPQL). */
    @Modifying
    @Transactional
    @Query("DELETE FROM MydashMailSend s WHERE s.createdAt < :before")
    int deleteCreatedBefore(@Param("before") String before);

    /** Silinen kişinin talepleri (toplu JPQL). */
    @Modifying
    @Transactional
    @Query("DELETE FROM MydashMailSend s WHERE s.userId = :userId")
    int deleteByUser(@Param("userId") Long userId);
}
