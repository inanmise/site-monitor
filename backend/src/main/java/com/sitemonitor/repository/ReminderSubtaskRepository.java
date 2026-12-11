package com.sitemonitor.repository;

import com.sitemonitor.model.ReminderSubtask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReminderSubtaskRepository extends JpaRepository<ReminderSubtask, Long> {

    @Query("SELECT s FROM ReminderSubtask s WHERE s.reminderId = :id ORDER BY s.sortOrder ASC, s.id ASC")
    List<ReminderSubtask> forReminder(@Param("id") Long id);

    /** Hatırlatma başına {@code [Long reminderId, Long total, Long done]} — tek gruplu okuma. */
    @Query("SELECT s.reminderId, COUNT(s), SUM(CASE WHEN s.done = true THEN 1 ELSE 0 END) FROM ReminderSubtask s "
            + "WHERE s.reminderId IN :ids GROUP BY s.reminderId")
    List<Object[]> countsFor(@Param("ids") Collection<Long> ids);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderSubtask s WHERE s.reminderId IN :ids")
    int deleteForReminders(@Param("ids") Collection<Long> ids);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderSubtask s WHERE s.id IN :ids")
    int deleteByIds(@Param("ids") Collection<Long> ids);
}
