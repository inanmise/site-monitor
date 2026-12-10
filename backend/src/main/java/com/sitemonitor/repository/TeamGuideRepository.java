package com.sitemonitor.repository;

import com.sitemonitor.model.TeamGuide;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TeamGuideRepository extends JpaRepository<TeamGuide, Long> {

    Optional<TeamGuide> findByTeamIdAndFamily(Long teamId, String family);

    /** Bildirim yolu: sahip takımların (SY + UG) o aileye ait kılavuzları — tek sorgu. */
    List<TeamGuide> findByTeamIdInAndFamily(Collection<Long> teamIds, String family);

    List<TeamGuide> findByTeamIdOrderByFamilyAsc(Long teamId);

    /** Takım silinince (toplu JPQL, varlık yüklemez). */
    @Modifying
    @Transactional
    @Query("DELETE FROM TeamGuide g WHERE g.teamId = :teamId")
    int deleteByTeamId(@Param("teamId") Long teamId);
}
