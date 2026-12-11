package com.sitemonitor.repository;

import com.sitemonitor.model.ReminderCompletion;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReminderCompletionRepository extends JpaRepository<ReminderCompletion, Long> {

    @Query("SELECT c FROM ReminderCompletion c WHERE c.reminderId = :reminderId ORDER BY c.id DESC")
    List<ReminderCompletion> findRecent(@Param("reminderId") Long reminderId, Pageable page);

    /** Sınır: verilen kimlikten eski satırlar silinir (en yeniler kalır). */
    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderCompletion c WHERE c.reminderId = :reminderId AND c.id < :keepFrom")
    int pruneOlder(@Param("reminderId") Long reminderId, @Param("keepFrom") Long keepFrom);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderCompletion c WHERE c.reminderId IN :ids")
    int deleteForReminders(@Param("ids") Collection<Long> ids);
}
