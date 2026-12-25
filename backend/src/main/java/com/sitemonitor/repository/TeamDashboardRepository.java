package com.sitemonitor.repository;

import com.sitemonitor.model.TeamDashboard;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface TeamDashboardRepository extends JpaRepository<TeamDashboard, Long> {

    /** İzleyenin takımlarının yayındaki panoları — tek sorgu. */
    List<TeamDashboard> findByTeamIdIn(Collection<Long> teamIds);

    /** Takım silinince (toplu JPQL, varlık yüklemez). */
    @Modifying
    @Transactional
    @Query("DELETE FROM TeamDashboard d WHERE d.teamId = :teamId")
    int deleteForTeam(@Param("teamId") Long teamId);
}
