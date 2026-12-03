package com.sitemonitor.repository;

import com.sitemonitor.model.OnCallStartReminder;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface OnCallStartReminderRepository extends JpaRepository<OnCallStartReminder, Long> {

    boolean existsByUserIdAndTeamIdAndSlotStart(Long userId, Long teamId, String slotStart);

    /** Son durum — yalnız bu talebin (SENDING + aynı talep anı) satırı; 0 = talep el değiştirdi. */
    @Modifying
    @Transactional
    @Query("UPDATE OnCallStartReminder r SET r.status = :status, r.mailStatus = :mail, r.pushStatus = :push, r.finishedAt = :at "
            + "WHERE r.id = :id AND r.status = 'SENDING' AND r.claimedAt = :claimedAt")
    int finish(@Param("id") Long id, @Param("claimedAt") String claimedAt, @Param("status") String status,
               @Param("mail") String mail, @Param("push") String push, @Param("at") String at);

    /** Yarıda kalmış talepler (gönderen pod durdu) — sınırlı. */
    List<OnCallStartReminder> findByStatusAndClaimedAtLessThanOrderByIdAsc(String status, String before, Pageable page);

    /** Yarıda kalan talebi UNKNOWN yapar (koşullu — iki pod aynı satırı yalnız bir kez işler). */
    @Modifying
    @Transactional
    @Query("UPDATE OnCallStartReminder r SET r.status = 'UNKNOWN', r.finishedAt = :at WHERE r.id = :id AND r.status = 'SENDING'")
    int markUnknown(@Param("id") Long id, @Param("at") String at);

    /** Kendi kendini budama — {@code created_at} eşikten eski satırlar (toplu JPQL). */
    @Modifying
    @Transactional
    @Query("DELETE FROM OnCallStartReminder r WHERE r.createdAt < :before")
    int deleteCreatedBefore(@Param("before") String before);
}
