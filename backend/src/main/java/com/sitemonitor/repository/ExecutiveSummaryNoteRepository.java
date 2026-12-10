package com.sitemonitor.repository;

import com.sitemonitor.model.ExecutiveSummaryNote;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/** Yönetici özeti ay notları (kapsam × ay başına tek satır). */
public interface ExecutiveSummaryNoteRepository extends JpaRepository<ExecutiveSummaryNote, Long> {

    Optional<ExecutiveSummaryNote> findByScopeKeyAndReportYearAndReportMonth(String scopeKey, Integer reportYear,
                                                                             Integer reportMonth);

    /** Seçilebilir pencereden (24 ay) eski notlar — yıl×12+ay karşılaştırması. */
    @Transactional
    @Modifying
    @Query("DELETE FROM ExecutiveSummaryNote n WHERE (n.reportYear * 12 + n.reportMonth) < :ym")
    int deleteOlderThan(@Param("ym") int yearTimes12PlusMonth);
}
