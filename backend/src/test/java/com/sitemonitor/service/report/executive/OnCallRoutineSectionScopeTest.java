package com.sitemonitor.service.report.executive;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.TeamRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Yönetici özeti nöbet rutini bölümü (2026-12-11 inceleme #12): modülü kapalı takım özete girmez; okunan takım sınırı
 * aşılırsa bölüm bunu NOTLA söyler (sessizce eksik veri yok).
 */
class OnCallRoutineSectionScopeTest {

    @AfterEach
    void reset() {
        OnCallRoutineVisibility.setCurrent(null);
    }

    static TeamRow row(long teamId) {
        return new TeamRow(teamId, teamId, "{}", 1, 1, null, null, "{}", 1, null, null, true, "2026-01-01", null, null, null,
                null, null, null, List.of());
    }

    @Test
    @DisplayName("modülü kapalı takım okunmaz; sınır aşılınca TRUNCATED notu")
    @SuppressWarnings("unchecked")
    void hiddenTeamsAndTruncation() {
        OnCallRoutineStore store = mock(OnCallRoutineStore.class);
        List<Long> rows = new ArrayList<>();
        for (long i = 1; i <= OnCallRoutineSection.MAX_TEAMS + 1; i++) rows.add(i);
        when(store.liveConfiguredTeamIds(any(), anyInt())).thenReturn(rows);
        OnCallRoutineReportStore reports = mock(OnCallRoutineReportStore.class);
        when(reports.rangeCounts(anyCollection(), anyString(), anyString())).thenReturn(List.of());
        when(reports.openProblemsBySeverity(anyCollection())).thenReturn(Map.of());
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq(OnCallRoutineVisibility.KEY_TEAM_IDS), anyString())).thenReturn("1,2");
        OnCallRoutineVisibility.setCurrent(new OnCallRoutineVisibility(settings));

        SectionResult s = new OnCallRoutineSection(store, reports).compute(ExecTestSupport.ctx());
        assertThat(ExecTestSupport.noteCodes(s)).contains("TRUNCATED");
        verify(store).liveConfiguredTeamIds(null, OnCallRoutineSection.MAX_TEAMS + 1);
        verify(store, never()).configuredTeams(anyInt());
        ArgumentCaptor<Collection<Long>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(reports, atLeastOnce()).rangeCounts(ids.capture(), anyString(), anyString());
        assertThat(ids.getValue()).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    @DisplayName("sınırın altında not yok")
    void noTruncationNote() {
        OnCallRoutineStore store = mock(OnCallRoutineStore.class);
        when(store.liveConfiguredTeamIds(any(), anyInt())).thenReturn(List.of(1L));
        OnCallRoutineReportStore reports = mock(OnCallRoutineReportStore.class);
        when(reports.rangeCounts(anyCollection(), anyString(), anyString())).thenReturn(List.of());
        when(reports.openProblemsBySeverity(anyCollection())).thenReturn(Map.of());
        SectionResult s = new OnCallRoutineSection(store, reports).compute(ExecTestSupport.ctx());
        assertThat(ExecTestSupport.noteCodes(s)).doesNotContain("TRUNCATED");
    }
}
