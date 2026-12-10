package com.sitemonitor.service.report.executive;

import com.sitemonitor.service.OutageCalendar;
import com.sitemonitor.service.OutageCalendarService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2 (2026-12-10) yönetici özeti bölümlerinin saf kuralları: kesintiler (hedef başına birleştirme, kırpma, ortanca),
 * 12 aylık eğilim (karar, çeyrek ortalamaları, "veri yok" asla 0 değil).
 */
class R2SectionsPureTest {

    private static final long MIN = 60_000L;
    private static final long WIN_START = 1_000_000L * MIN;
    private static final long WIN_END = WIN_START + 30L * 24 * 60 * MIN;

    private static OutageCalendarService.OwnedInterval oi(String domain, long start, Long end, String level, Long alertId,
                                                           Long team) {
        return new OutageCalendarService.OwnedInterval(new OutageCalendar.Interval(start, end, level),
                team == null ? Set.of() : Set.of(team), alertId, domain, "HTTP_DOWN", team);
    }

    @Test
    @DisplayName("kesinti: aynı hedefin çakışan / bitişik aralıkları tek kesinti, kötü seviye kalır, alarm kimlikleri birikir")
    void episodesMergePerTarget() {
        List<OutageCalendarService.OwnedInterval> in = List.of(
                oi("a.example.com", WIN_START + 10 * MIN, WIN_START + 40 * MIN, "WARNING", 1L, 7L),
                oi("a.example.com", WIN_START + 40 * MIN, WIN_START + 70 * MIN, "CRITICAL", 2L, 7L),   // bitişik
                oi("a.example.com", WIN_START + 200 * MIN, WIN_START + 210 * MIN, "HIGH", 3L, 7L),     // ayrı
                oi("b.example.com", WIN_START + 15 * MIN, WIN_START + 20 * MIN, "HIGH", 4L, 8L));
        List<OutageSection.Episode> eps = OutageSection.episodes(in, WIN_START, WIN_END, null);
        assertThat(eps).hasSize(3);
        OutageSection.Episode first = eps.get(0);
        assertThat(first.target()).isEqualTo("a.example.com");
        assertThat(first.minutes()).isEqualTo(60);
        assertThat(first.level()).isEqualTo("CRITICAL");
        assertThat(first.alertIds()).containsExactly(1L, 2L);
        assertThat(first.teamId()).isEqualTo(7L);
        assertThat(eps).extracting(OutageSection.Episode::target).containsExactly("a.example.com", "a.example.com", "b.example.com");
    }

    @Test
    @DisplayName("kesinti: pencereye kırpılır; aydan önce biten ve sonra açılan atılır; açık kesinti pencere sonuna sayılır")
    void episodesClipToWindow() {
        List<OutageCalendarService.OwnedInterval> in = List.of(
                oi("x", WIN_START - 100 * MIN, WIN_START - 10 * MIN, "HIGH", 1L, null),   // önce bitti
                oi("y", WIN_START - 30 * MIN, WIN_START + 30 * MIN, "HIGH", 2L, null),    // kırpılır → 30 dk
                oi("z", WIN_END + MIN, null, "HIGH", 3L, null),                           // sonra açıldı
                oi("w", WIN_END - 5 * MIN, null, "CRITICAL", 4L, null));                  // açık → 5 dk, sürüyor
        List<OutageSection.Episode> eps = OutageSection.episodes(in, WIN_START, WIN_END, null);
        assertThat(eps).extracting(OutageSection.Episode::target).containsExactly("y", "w");
        assertThat(eps.get(0).minutes()).isEqualTo(30);
        assertThat(eps.get(1).minutes()).isEqualTo(5);
        assertThat(eps.get(1).ongoing()).isTrue();
        assertThat(eps.get(0).teamId()).isNull();
    }

    @Test
    @DisplayName("kesinti: takım kapsamında takım kapsam takımıdır; ortanca tek / çift; en uzun ilk sırada")
    void scopeMedianTop() {
        List<OutageSection.Episode> eps = OutageSection.episodes(List.of(
                oi("a", WIN_START, WIN_START + 5 * MIN, "HIGH", 1L, 9L),
                oi("b", WIN_START, WIN_START + 50 * MIN, "HIGH", 2L, 9L)), WIN_START, WIN_END, 4L);
        assertThat(eps).allSatisfy(e -> assertThat(e.teamId()).isEqualTo(4L));
        assertThat(OutageSection.top(eps).get(0).target()).isEqualTo("b");
        assertThat(OutageSection.median(List.of())).isNull();
        assertThat(OutageSection.median(List.of(5L, 1L, 3L))).isEqualTo(3.0);
        assertThat(OutageSection.median(List.of(4L, 1L, 3L, 2L))).isEqualTo(2.5);
    }

    private static ExecutiveTrendService.Row row(String month, String source, Double avail, Long alarms) {
        Map<String, Number> v = new LinkedHashMap<>();
        for (String k : ExecutiveTrendService.METRICS) v.put(k, null);
        v.put("availability", avail);
        v.put("alarms", alarms);
        return new ExecutiveTrendService.Row(month, source, v);
    }

    @Test
    @DisplayName("eğilim: hiç veri yoksa NO_DATA; düşüş uyarı, yükseliş iyi; 'veri yok' ay 0 sayılmaz")
    void trendVerdicts() {
        List<ExecutiveTrendService.Row> none = new ArrayList<>();
        for (int i = 11; i >= 0; i--) none.add(row(YearMonth.of(2026, 9).minusMonths(i).toString(), "none", null, null));
        SectionResult empty = TrendSection.evaluate(YearMonth.of(2026, 9), none, false);
        assertThat(empty.verdicts().get(0).code()).isEqualTo("NO_DATA");
        assertThat(kpi(empty, "alarms_12m")).isNull();

        List<ExecutiveTrendService.Row> down = new ArrayList<>(none);
        down.set(0, row(YearMonth.of(2025, 10).toString(), "snapshot", 99.9, 10L));
        down.set(11, row("2026-09", "live", 98.5, 3L));
        SectionResult d = TrendSection.evaluate(YearMonth.of(2026, 9), down, true);
        assertThat(d.verdicts().get(0).code()).isEqualTo("AVAILABILITY_DOWN");
        assertThat(kpi(d, "alarms_12m")).isEqualTo(13L);
        assertThat(kpi(d, "months_with_data")).isEqualTo(2);
        assertThat(d.notes()).extracting(SectionResult.Note::code).contains("TEAM_SCOPE");

        List<ExecutiveTrendService.Row> up = new ArrayList<>(none);
        up.set(0, row(YearMonth.of(2025, 10).toString(), "snapshot", 98.0, 1L));
        up.set(11, row("2026-09", "live", 99.5, 1L));
        assertThat(TrendSection.evaluate(YearMonth.of(2026, 9), up, false).verdicts().get(0).code()).isEqualTo("AVAILABILITY_UP");

        List<ExecutiveTrendService.Row> flat = new ArrayList<>(none);
        flat.set(0, row(YearMonth.of(2025, 10).toString(), "snapshot", 99.5, 1L));
        flat.set(11, row("2026-09", "live", 99.501, 1L));
        assertThat(TrendSection.evaluate(YearMonth.of(2026, 9), flat, false).verdicts().get(0).code()).isEqualTo("AVAILABILITY_FLAT");
    }

    @Test
    @DisplayName("çeyrek: alarm yalnız tüm aylar biliniyorsa toplam; diğerleri verili ayların ortalaması; kaç ay verili söylenir")
    void quarters() {
        List<ExecutiveTrendService.Row> rows = List.of(
                row("2026-07", "snapshot", 99.0, 4L),
                row("2026-08", "none", null, null),
                row("2026-09", "live", 98.0, 2L),
                row("2026-10", "live", 97.0, 1L));
        List<Map<String, Object>> q = ExecutiveTrendService.quarters(rows);
        assertThat(q).hasSize(2);
        assertThat(q.get(0)).containsEntry("quarter", "2026-Q3").containsEntry("months", 3)
                .containsEntry("months_with_data", 2).containsEntry("availability", 98.5);
        assertThat(q.get(0).get("alarms")).isNull();
        assertThat(q.get(1)).containsEntry("quarter", "2026-Q4").containsEntry("alarms", 1L);
        assertThat(q.get(1).get("mttr")).isNull();
    }

    private static Object kpi(SectionResult s, String code) {
        return s.kpis().stream().filter(k -> code.equals(k.code())).findFirst().map(SectionResult.Kpi::value).orElse(null);
    }
}
