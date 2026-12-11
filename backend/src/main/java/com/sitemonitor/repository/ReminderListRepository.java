package com.sitemonitor.repository;

import com.sitemonitor.model.ReminderList;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface ReminderListRepository extends JpaRepository<ReminderList, Long> {

    @Query("SELECT l FROM ReminderList l WHERE l.ownerType = 'USER' AND l.ownerUserId = :userId ORDER BY l.id ASC")
    List<ReminderList> findPersonal(@Param("userId") Long userId);

    @Query("SELECT l FROM ReminderList l WHERE l.ownerType = 'TEAM' AND l.teamId IN :teamIds ORDER BY l.id ASC")
    List<ReminderList> findForTeams(@Param("teamIds") Collection<Long> teamIds);

    @Query("SELECT l FROM ReminderList l WHERE l.ownerType = 'TEAM' ORDER BY l.id ASC")
    List<ReminderList> findAllTeamOwned();

    @Query("SELECT COUNT(l) FROM ReminderList l WHERE l.ownerType = 'TEAM' AND l.teamId = :teamId")
    long countForTeam(@Param("teamId") Long teamId);

    @Query("SELECT COUNT(l) FROM ReminderList l WHERE l.ownerType = 'USER' AND l.ownerUserId = :userId")
    long countPersonal(@Param("userId") Long userId);

    @Query("SELECT l FROM ReminderList l WHERE l.ownerType = 'TEAM' AND l.teamId = :teamId")
    List<ReminderList> listsOfTeam(@Param("teamId") Long teamId);

    @Modifying
    @Transactional
    @Query("UPDATE ReminderList l SET l.teamId = :to, l.version = l.version + 1 WHERE l.ownerType = 'TEAM' AND l.teamId = :from")
    int moveTeam(@Param("from") Long from, @Param("to") Long to);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderList l WHERE l.ownerType = 'TEAM' AND l.teamId = :teamId")
    int deleteForTeam(@Param("teamId") Long teamId);

    @Modifying
    @Transactional
    @Query("DELETE FROM ReminderList l WHERE l.ownerType = 'USER' AND l.ownerUserId = :userId")
    int deleteForUser(@Param("userId") Long userId);
}
