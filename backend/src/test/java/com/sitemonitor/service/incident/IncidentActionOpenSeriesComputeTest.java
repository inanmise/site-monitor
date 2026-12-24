package com.sitemonitor.service.incident;

import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.IncidentActionItemRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.Directorate;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.MemberDir;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.OrgData;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.Row;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.TeamInfo;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService.UserDir;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Açık aksiyon serisi (2026-12-24) — saf hesap: İstanbul günü sınırları, DONE / CANCELLED bitiş kuralı, kapanma süresi
 * ortalama / ortanca, eşik üstü (katı "daha yaşlı"), müdürlük kuralı sırası, takım kırılımı, kapsam. Adlar sahte, AD
 * biçiminde uzun.
 */
class IncidentActionOpenSeriesComputeTest {

    /** İstanbul 12:00, 24 Aralık 2026. */
    private static final Instant NOW = Instant.parse("2026-12-24T09:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);
    private static final Predicate<Row> ALL = r -> true;

    private long seq;

    private Row row(String status, String created, String completed, String updated, Long team, Long createdBy) {
        return row(status, created, completed, updated, team, createdBy, null);
    }

    private Row row(String status, String created, String completed, String updated, Long team, Long createdBy,
                    String due) {
        seq++;
        return IncidentActionOpenSeriesService.rowOf(new Object[]{seq, "Aksiyon " + seq, status, "HIGH", "PREVENT",
                "Ayşe Yılmaz (Dijital Kanallar Geliştirme / Kıdemli Uzman)", due, created, completed, updated,
                1000L + seq, "Olay " + seq, created, team, team == null ? null : "Kayıt T" + team, createdBy});
    }

    /** Bugünden {@code age} İstanbul günü önce, 09:00 İstanbul (06:00 UTC). */
    private static String daysAgo(int age) {
        return TODAY.minusDays(age) + "T06:00:00";
    }

    private static OrgData org(List<Row> rows) {
        return new OrgData(rows, false, Map.of(), true, true);
    }

    private static Map<String, Object> compute(OrgData org, int months, int daysOver) {
        return IncidentActionOpenSeriesService.compute(org, months, daysOver, NOW, ALL, null);
    }

    @SuppressWarnings("unchecked")
    private static int openOn(Map<String, Object> res, String day) {
        List<String> days = (List<String>) res.get("days");
        int i = days.indexOf(day);
        assertThat(i).as("gün penceresinde: %s", day).isGreaterThanOrEqualTo(0);
        return ((List<Integer>) res.get("open")).get(i);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
        return (List<Map<String, Object>>) m.get(key);
    }

    @Test
    @DisplayName("pencere: içinde bulunulan ay + (ay − 1); günler İstanbul takvim günü, son gün bugün")
    @SuppressWarnings("unchecked")
    void windowIsIstanbulMonths() {
        Map<String, Object> res = compute(org(List.of()), 3, 50);
        assertThat(res.get("from")).isEqualTo("2026-10-01");
        assertThat(res.get("to")).isEqualTo("2026-12-24");
        List<String> days = (List<String>) res.get("days");
        assertThat(days).hasSize(85).startsWith("2026-10-01").endsWith("2026-12-24");
        assertThat((List<Integer>) res.get("open")).hasSize(85).containsOnly(0);
        assertThat(IncidentActionOpenSeriesService.sinceOf(3, NOW)).isEqualTo("2026-09-30T21:00:00");
        assertThat(IncidentActionOpenSeriesService.sinceOf(6, NOW)).isEqualTo("2026-06-30T21:00:00");
        assertThat(IncidentActionOpenSeriesService.sinceOf(12, NOW)).isEqualTo("2025-12-31T21:00:00");
    }

    @Test
    @DisplayName("açık aksiyon oluşturulduğu İSTANBUL gününden bugüne sayılır (UTC 21:30 = ertesi gün 00:30)")
    void openCountedFromIstanbulDay() {
        Row a = row("OPEN", "2026-12-19T21:30:00", null, "2026-12-19T21:30:00", 1L, 1L);   // 20 Ara 00:30 İst
        Row b = row("IN_PROGRESS", "2026-12-19T20:30:00", null, "2026-12-22T10:00:00", 1L, 1L);   // 19 Ara 23:30 İst
        Map<String, Object> res = compute(org(List.of(a, b)), 3, 50);
        assertThat(openOn(res, "2026-12-18")).isZero();
        assertThat(openOn(res, "2026-12-19")).isEqualTo(1);
        assertThat(openOn(res, "2026-12-20")).isEqualTo(2);
        assertThat(openOn(res, "2026-12-24")).isEqualTo(2);
        assertThat(res.get("open_now")).isEqualTo(2);
        assertThat(res.get("estimated_end")).isEqualTo(0);
    }

    @Test
    @DisplayName("DONE kapanış gününde artık açık değil; İstanbul sınırı: UTC 21:30 kapanış o günü açık bırakır")
    void doneEndsOnCompletionDay() {
        Row done = row("DONE", "2026-12-01T10:00:00", "2026-12-10T10:00:00", "2026-12-10T10:00:00", 1L, 1L);
        Row late = row("DONE", "2026-12-01T10:00:00", "2026-12-10T21:30:00", "2026-12-10T21:30:00", 2L, 2L);
        Map<String, Object> res = compute(org(List.of(done, late)), 3, 50);
        assertThat(openOn(res, "2026-11-30")).isZero();
        assertThat(openOn(res, "2026-12-01")).isEqualTo(2);
        assertThat(openOn(res, "2026-12-09")).isEqualTo(2);
        assertThat(openOn(res, "2026-12-10")).isEqualTo(1);   // 21:30 UTC = 11 Ara 00:30 İstanbul → 10 Ara gün sonunda açık
        assertThat(openOn(res, "2026-12-11")).isZero();
        assertThat(res.get("open_now")).isEqualTo(0);
    }

    @Test
    @DisplayName("kapanış anı yazılmamış DONE → son güncelleme, estimated_end sayılır")
    void doneWithoutCompletedAtUsesUpdatedAt() {
        Row done = row("DONE", "2026-12-01T10:00:00", null, "2026-12-05T10:00:00", 1L, 1L);
        Map<String, Object> res = compute(org(List.of(done)), 3, 50);
        assertThat(openOn(res, "2026-12-04")).isEqualTo(1);
        assertThat(openOn(res, "2026-12-05")).isZero();
        assertThat(res.get("estimated_end")).isEqualTo(1);
        // kapanma süresine girmez (kapanış anı yok)
        assertThat(map(map(res, "close_time"), "overall").get("resolved")).isEqualTo(0);
    }

    @Test
    @DisplayName("CANCELLED: kapanış anı (servis iptalde yazar), yoksa son güncelleme; kapanma süresine GİRMEZ")
    void cancelledEndRule() {
        Row withCompleted = row("CANCELLED", "2026-12-01T10:00:00", "2026-12-03T10:00:00", "2026-12-15T10:00:00", 1L, 1L);
        Row noCompleted = row("CANCELLED", "2026-12-01T10:00:00", null, "2026-12-06T10:00:00", 1L, 1L);
        Map<String, Object> res = compute(org(List.of(withCompleted, noCompleted)), 3, 50);
        assertThat(openOn(res, "2026-12-02")).isEqualTo(2);
        assertThat(openOn(res, "2026-12-03")).isEqualTo(1);
        assertThat(openOn(res, "2026-12-05")).isEqualTo(1);
        assertThat(openOn(res, "2026-12-06")).isZero();
        assertThat(res.get("estimated_end")).isEqualTo(1);
        assertThat(map(map(res, "close_time"), "overall").get("resolved")).isEqualTo(0);
    }

    @Test
    @DisplayName("pencereden önce açılmış ve hâlâ açık aksiyon ilk günden itibaren sayılır; tarihsiz satır seriye girmez")
    void oldOpenCountsFromFirstDay() {
        Row old = row("OPEN", "2026-08-01T10:00:00", null, "2026-08-01T10:00:00", 1L, 1L);
        Row undated = row("OPEN", null, null, null, 1L, 1L);
        Row garbage = row("OPEN", "bozuk", null, null, 1L, 1L);
        Map<String, Object> res = compute(org(List.of(old, undated, garbage)), 3, 50);
        assertThat(openOn(res, "2026-10-01")).isEqualTo(1);
        assertThat(res.get("open_now")).isEqualTo(1);
        assertThat(res.get("undated")).isEqualTo(2);
        assertThat(res.get("rows_read")).isEqualTo(3);
    }

    @Test
    @DisplayName("kapanma süresi: kapanış ayına göre ortalama + ortanca (1 ondalık), boş ay null; ters damga bilinmiyor")
    void closeTimeMeanAndMedian() {
        List<Row> rows = new ArrayList<>();
        rows.add(row("DONE", "2026-11-01T00:00:00", "2026-11-03T00:00:00", "2026-11-03T00:00:00", 1L, 1L));   // 2,0
        rows.add(row("DONE", "2026-11-05T00:00:00", "2026-11-06T12:00:00", "2026-11-06T12:00:00", 1L, 1L));   // 1,5
        rows.add(row("DONE", "2026-11-10T00:00:00", "2026-11-20T00:00:00", "2026-11-20T00:00:00", 1L, 1L));   // 10,0
        rows.add(row("DONE", "2026-12-01T00:00:00", "2026-12-02T00:00:00", "2026-12-02T00:00:00", 2L, 2L));   // 1,0
        rows.add(row("DONE", "2026-12-02T00:00:00", "2026-12-06T00:00:00", "2026-12-06T00:00:00", 2L, 2L));   // 4,0
        rows.add(row("CANCELLED", "2026-11-01T00:00:00", "2026-11-02T00:00:00", "2026-11-02T00:00:00", 1L, 1L));
        rows.add(row("DONE", "2026-11-12T00:00:00", "2026-11-11T00:00:00", "2026-11-11T00:00:00", 1L, 1L));   // ters
        rows.add(row("DONE", "2026-09-01T00:00:00", "2026-09-10T00:00:00", "2026-12-01T00:00:00", 3L, 3L));   // pencere dışı
        Map<String, Object> ct = map(compute(org(rows), 3, 50), "close_time");
        List<Map<String, Object>> months = list(ct, "months");
        assertThat(months).extracting(m -> m.get("month")).containsExactly("2026-10", "2026-11", "2026-12");
        assertThat(months.get(0).get("resolved")).isEqualTo(0);
        assertThat(months.get(0).get("mean_days")).isNull();
        assertThat(months.get(0).get("median_days")).isNull();
        assertThat(months.get(1).get("resolved")).isEqualTo(3);
        assertThat(months.get(1).get("mean_days")).isEqualTo(4.5);
        assertThat(months.get(1).get("median_days")).isEqualTo(2.0);
        assertThat(months.get(2).get("resolved")).isEqualTo(2);
        assertThat(months.get(2).get("median_days")).isEqualTo(2.5);   // çift sayı → iki ortanın ortalaması
        Map<String, Object> overall = map(ct, "overall");
        assertThat(overall.get("resolved")).isEqualTo(5);
        assertThat(overall.get("mean_days")).isEqualTo(3.7);
        assertThat(overall.get("median_days")).isEqualTo(2.0);
        assertThat(ct.get("unknown_duration")).isEqualTo(1);
        List<Map<String, Object>> teams = list(ct, "teams");
        assertThat(teams).extracting(m -> m.get("team_id")).containsExactly(1L, 2L);
        assertThat(teams.get(0).get("resolved")).isEqualTo(3);
        assertThat(teams.get(0).get("team_name")).isEqualTo("Kayıt T1");
        assertThat(ct.get("teams_total")).isEqualTo(2);
    }

    @Test
    @DisplayName("kapanma ayı İstanbul'a göre: 30 Kas 21:30 UTC kapanış Aralık'a sayılır")
    void closeMonthFollowsIstanbul() {
        Row r = row("DONE", "2026-11-29T21:30:00", "2026-11-30T21:30:00", "2026-11-30T21:30:00", 1L, 1L);
        List<Map<String, Object>> months = list(map(compute(org(List.of(r)), 3, 50), "close_time"), "months");
        assertThat(months.get(1).get("resolved")).isEqualTo(0);
        assertThat(months.get(2).get("resolved")).isEqualTo(1);
        assertThat(months.get(2).get("mean_days")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("eşik üstü: yalnız açık ve İstanbul günüyle eşikten KATI yaşlı; yaşa göre azalan; son tarih geçti mi")
    void overThresholdIsStrict() {
        Row a51 = row("OPEN", "2026-11-03T10:00:00", null, "2026-11-03T10:00:00", 1L, 1L, "2026-12-23");
        Row a50 = row("IN_PROGRESS", "2026-11-04T10:00:00", null, "2026-11-04T10:00:00", 1L, 1L, "2026-12-24");
        Row istanbul50 = row("OPEN", "2026-11-03T21:30:00", null, "2026-11-03T21:30:00", 1L, 1L);   // 4 Kas İstanbul
        Row old = row("OPEN", daysAgo(120), null, daysAgo(120), 1L, 1L);
        Row doneOld = row("DONE", daysAgo(200), daysAgo(1), daysAgo(1), 1L, 1L);
        List<Row> rows = List.of(a51, a50, istanbul50, old, doneOld);

        Map<String, Object> over = map(compute(org(rows), 3, 50), "over");
        assertThat(over.get("threshold")).isEqualTo(50);
        assertThat(over.get("count_total")).isEqualTo(2);
        assertThat(over.get("items_total")).isEqualTo(2);
        assertThat(over.get("truncated")).isEqualTo(false);
        List<Map<String, Object>> items = list(over, "items");
        assertThat(items).extracting(m -> m.get("action_id")).containsExactly(old.actionId(), a51.actionId());
        assertThat(items.get(0).get("age_days")).isEqualTo(120L);
        assertThat(items.get(1).get("age_days")).isEqualTo(51L);
        assertThat(items.get(1).get("overdue")).isEqualTo(true);
        assertThat(items.get(1).get("due_date")).isEqualTo("2026-12-23");
        assertThat(items.get(1).get("incident_id")).isEqualTo(a51.incidentId());
        assertThat(items.get(1).get("owner_name")).isEqualTo("Ayşe Yılmaz (Dijital Kanallar Geliştirme / Kıdemli Uzman)");

        Map<String, Object> over30 = map(compute(org(rows), 3, 30), "over");
        assertThat(over30.get("count_total")).isEqualTo(4);
        List<Map<String, Object>> items30 = list(over30, "items");
        Map<String, Object> today = items30.stream().filter(m -> m.get("action_id").equals(a50.actionId())).findFirst().orElseThrow();
        assertThat(today.get("overdue")).isEqualTo(false);   // bugün son gün — geçmedi
        assertThat(today.get("age_days")).isEqualTo(50L);
        assertThat(IncidentActionOpenSeriesService.ageDays(
                IncidentActionOpenSeriesService.epochMs("2026-11-03T21:30:00"), TODAY)).isEqualTo(50L);
    }

    @Test
    @DisplayName("eşik üstü müdürlüğe göre: adet azalan, ortalama / en büyük yaş, en eski açılış, takım adları; belirsiz ayrı")
    void overByDirectorate() {
        Map<Long, TeamInfo> teams = Map.of(
                1L, new TeamInfo("Bireysel Kanallar Geliştirme ve Destek Takımı", "10", "Dijital Kanallar Müdürlüğü"),
                2L, new TeamInfo("Kurumsal Kanallar", "10", "Dijital Kanallar Müdürlüğü"),
                3L, new TeamInfo("Ödeme Sistemleri", null, null));
        Row t1a = row("OPEN", daysAgo(60), null, daysAgo(60), 1L, 1L);
        Row t1b = row("OPEN", daysAgo(70), null, daysAgo(70), 1L, 1L);
        Row t2 = row("OPEN", daysAgo(100), null, daysAgo(100), 2L, 2L);
        Row t3 = row("OPEN", daysAgo(55), null, daysAgo(55), 3L, 3L);
        Row none = row("OPEN", daysAgo(80), null, daysAgo(80), null, null);
        OrgData org = new OrgData(List.of(t1a, t1b, t2, t3, none), false, teams, true, true);
        Map<String, Object> over = map(compute(org, 3, 50), "over");
        List<Map<String, Object>> groups = list(over, "by_directorate");
        assertThat(groups).extracting(g -> g.get("key")).containsExactly("10", "unknown");
        Map<String, Object> dk = groups.get(0);
        assertThat(dk.get("name")).isEqualTo("Dijital Kanallar Müdürlüğü");
        assertThat(dk.get("count")).isEqualTo(3);
        assertThat(dk.get("mean_age_days")).isEqualTo(76.7);
        assertThat(dk.get("max_age_days")).isEqualTo(100L);
        assertThat(dk.get("oldest_created_at")).isEqualTo(t2.createdAt());
        assertThat(dk.get("teams")).isEqualTo(List.of("Bireysel Kanallar Geliştirme ve Destek Takımı", "Kurumsal Kanallar"));
        assertThat(dk.get("teams_total")).isEqualTo(2);
        Map<String, Object> unknown = groups.get(1);
        assertThat(unknown.get("name")).isNull();
        assertThat(unknown.get("count")).isEqualTo(2);
        assertThat(unknown.get("mean_age_days")).isEqualTo(67.5);
        assertThat(unknown.get("teams")).isEqualTo(List.of("Ödeme Sistemleri"));   // takımsız adsız — sayılır, listelenmez
        assertThat(unknown.get("teams_total")).isEqualTo(2);
        Map<String, Object> item = list(over, "items").get(0);
        assertThat(item.get("action_id")).isEqualTo(t2.actionId());
        assertThat(item.get("team_name")).isEqualTo("Kurumsal Kanallar");
        assertThat(item.get("directorate_key")).isEqualTo("10");
        assertThat(item.get("directorate_name")).isEqualTo("Dijital Kanallar Müdürlüğü");
        Map<String, Object> noneItem = list(over, "items").stream()
                .filter(m -> m.get("action_id").equals(none.actionId())).findFirst().orElseThrow();
        assertThat(noneItem.get("team_id")).isNull();
        assertThat(noneItem.get("directorate_key")).isEqualTo("unknown");
        assertThat(noneItem.get("directorate_name")).isNull();
        assertThat(over).doesNotContainKey("directorates_unreadable");
    }

    @Test
    @DisplayName("müdürlük okunamadı → by_directorate null + bayrak, satırlarda müdürlük null (belirsiz DEĞİL)")
    void directoratesUnreadable() {
        Row r = row("OPEN", daysAgo(90), null, daysAgo(90), 1L, 1L);
        OrgData org = new OrgData(List.of(r), false, Map.of(), true, false);
        Map<String, Object> over = map(compute(org, 3, 50), "over");
        assertThat(over).containsEntry("by_directorate", null).containsEntry("directorates_unreadable", true);
        Map<String, Object> item = list(over, "items").get(0);
        assertThat(item.get("directorate_key")).isNull();
        assertThat(item.get("directorate_name")).isNull();
    }

    @Test
    @DisplayName("takım adı: güncel ad (takımlar tablosu), yoksa olay kaydındaki ad; giren takım anahtarında kayıt adı kullanılmaz")
    void teamNameFallback() {
        Row current = row("OPEN", daysAgo(90), null, daysAgo(90), 4L, 4L);
        Row recordName = row("OPEN", daysAgo(90), null, daysAgo(90), 5L, 5L);
        Row createdOnly = row("OPEN", daysAgo(90), null, daysAgo(90), null, 6L);
        OrgData org = new OrgData(List.of(current, recordName, createdOnly), false,
                Map.of(4L, new TeamInfo("Güncel Ad", null, null)), false, true);
        Map<String, Object> res = compute(org, 3, 50);
        assertThat(IncidentActionOpenSeriesService.teamNameOf(current, org)).isEqualTo("Güncel Ad");
        assertThat(IncidentActionOpenSeriesService.teamNameOf(recordName, org)).isEqualTo("Kayıt T5");
        assertThat(IncidentActionOpenSeriesService.teamNameOf(createdOnly, org)).isNull();
        assertThat(createdOnly.teamKey()).isEqualTo("6");
        assertThat(res.get("team_names_unreadable")).isEqualTo(true);
        List<Map<String, Object>> teams = list(res, "teams");
        assertThat(teams).extracting(m -> m.get("key")).contains("4", "5", "6");
    }

    @Test
    @DisplayName("takım kırılımı: bugün en çok açığı olan 8 takım + 'other' toplamı; teams_total / teams_folded")
    void topEightPlusOther() {
        List<Row> rows = new ArrayList<>();
        for (long team = 1; team <= 10; team++) {
            for (int i = 0; i < team; i++) rows.add(row("OPEN", daysAgo(3), null, daysAgo(3), team, team));
        }
        rows.add(row("OPEN", daysAgo(3), null, daysAgo(3), null, null));
        Map<String, Object> res = compute(org(rows), 3, 50);
        List<Map<String, Object>> teams = list(res, "teams");
        assertThat(teams).hasSize(9);
        assertThat(teams.subList(0, 8)).extracting(m -> m.get("team_id")).containsExactly(10L, 9L, 8L, 7L, 6L, 5L, 4L, 3L);
        Map<String, Object> other = teams.get(8);
        assertThat(other.get("key")).isEqualTo("other");
        assertThat(other.get("open_now")).isEqualTo(4);   // takım 2 (2) + takım 1 (1) + takımsız (1)
        assertThat(other.get("teams")).isEqualTo(3);
        assertThat(res.get("teams_total")).isEqualTo(11);
        assertThat(res.get("teams_folded")).isEqualTo(3);
        assertThat(res.get("open_now")).isEqualTo(56);
    }

    @Test
    @DisplayName("takım süzgeci: 'none' yalnız takımsız; takım id'si olayın takımına, yoksa giren takıma göre")
    void teamFilter() {
        Row t1 = row("OPEN", daysAgo(3), null, daysAgo(3), 1L, 2L);
        Row created2 = row("OPEN", daysAgo(3), null, daysAgo(3), null, 2L);
        Row none = row("OPEN", daysAgo(3), null, daysAgo(3), null, null);
        OrgData org = org(List.of(t1, created2, none));
        assertThat(IncidentActionOpenSeriesService.compute(org, 3, 50, NOW, ALL, "none").get("open_now")).isEqualTo(1);
        assertThat(IncidentActionOpenSeriesService.compute(org, 3, 50, NOW, ALL, "2").get("open_now")).isEqualTo(1);
        assertThat(IncidentActionOpenSeriesService.compute(org, 3, 50, NOW, ALL, "1").get("open_now")).isEqualTo(1);
        assertThat(IncidentActionOpenSeriesService.compute(org, 3, 50, NOW, ALL, "77").get("open_now")).isEqualTo(0);
    }

    @Test
    @DisplayName("series: kapsam (olayın takımı ya da giren takım) + satır başına okuma kuralı; global görüş hepsini görür")
    @SuppressWarnings("unchecked")
    void seriesAppliesScopeAndCanRead() {
        IncidentActionItemRepository actions = mock(IncidentActionItemRepository.class);
        TeamRepository teams = mock(TeamRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        List<Object[]> raw = List.of(
                raw(1, "OPEN", 1L, 1L),
                raw(2, "OPEN", 2L, 1L),    // giren takım kapsamda
                raw(3, "OPEN", 2L, 2L),    // kapsam dışı
                raw(4, "OPEN", null, null));
        when(actions.openSeriesRows(anyBoolean(), any(), anyString(), any())).thenReturn(raw);
        when(teams.findOwnerRowsByIds(any())).thenReturn(List.of());
        IncidentActionOpenSeriesService svc = new IncidentActionOpenSeriesService(actions, teams, users);
        svc.setClock(Clock.fixed(NOW, ZoneOffset.UTC));

        Map<String, Object> scoped = svc.series(3, 50, null, false, List.of(1L), (t, c) -> true, false);
        assertThat(scoped.get("open_now")).isEqualTo(2);
        assertThat(scoped.get("rows_read")).isEqualTo(2);
        Map<String, Object> ruled = svc.series(3, 50, null, false, List.of(1L), (t, c) -> !Long.valueOf(2L).equals(t), false);
        assertThat(ruled.get("open_now")).isEqualTo(1);
        Map<String, Object> everything = svc.series(3, 50, null, true, null, null, false);
        assertThat(everything.get("open_now")).isEqualTo(4);
        Map<String, Object> empty = svc.series(3, 50, null, false, List.of(), (t, c) -> true, false);
        assertThat(empty.get("open_now")).isEqualTo(0);
        assertThat((List<Map<String, Object>>) empty.get("teams")).isEmpty();
    }

    private static Object[] raw(long id, String status, Long team, Long createdBy) {
        String created = daysAgo(5);
        return new Object[]{id, "Aksiyon " + id, status, "LOW", "OTHER", null, null, created, null, created,
                10L + id, "Olay " + id, created, team, team == null ? null : "T" + team, createdBy};
    }

    @Test
    @DisplayName("müdürlük kuralı sırası: müdür → lider → aktif üyelerin en sık müdürlüğü (eşitlikte ad) → belirsiz")
    void directorateRuleOrder() {
        var names = IncidentActionOpenSeriesService.nameOrder();
        Map<Long, UserDir> users = Map.of(
                100L, new UserDir(10L, "Dijital Kanallar Müdürlüğü"),
                101L, new UserDir(null, "  Ödeme Sistemleri Müdürlüğü "),
                102L, new UserDir(11L, "   "));
        assertThat(IncidentActionOpenSeriesService.directorateFor(100L, 101L, users, List.of(), names))
                .isEqualTo(new Directorate("10", "Dijital Kanallar Müdürlüğü"));
        // müdürün müdürlüğü boş → lider; id yok → kırpılmış ad anahtar
        assertThat(IncidentActionOpenSeriesService.directorateFor(102L, 101L, users, List.of(), names))
                .isEqualTo(new Directorate("Ödeme Sistemleri Müdürlüğü", "Ödeme Sistemleri Müdürlüğü"));
        // müdür / lider yok (silinmiş) → üyeler; eşitlikte Türkçe ada göre ("Ağ" < "Altyapı")
        List<MemberDir> tie = List.of(new MemberDir(null, "Altyapı", 3), new MemberDir(null, "Ağ", 3),
                new MemberDir(20L, "Uygulama", 2));
        assertThat(IncidentActionOpenSeriesService.directorateFor(999L, null, users, tie, names))
                .isEqualTo(new Directorate("Ağ", "Ağ"));
        // aynı müdürlük id'si farklı yazımlarla → tek grup
        List<MemberDir> grouped = List.of(new MemberDir(30L, "Kanal", 2), new MemberDir(30L, "Kanal ", 1),
                new MemberDir(null, "Başka", 2));
        assertThat(IncidentActionOpenSeriesService.directorateFor(null, null, users, grouped, names))
                .isEqualTo(new Directorate("30", "Kanal"));
        assertThat(IncidentActionOpenSeriesService.directorateFor(null, null, users, List.of(), names)).isNull();
        assertThat(IncidentActionOpenSeriesService.directorateFor(null, null, Map.of(), null, names)).isNull();
    }

    @Test
    @DisplayName("damga okuma: saniyeli, eski dakikalı biçim; bozuk değer null; satır 16 kolon değilse null")
    void parsing() {
        assertThat(IncidentActionOpenSeriesService.epochMs("2026-12-24T09:00:00"))
                .isEqualTo(Instant.parse("2026-12-24T09:00:00Z").toEpochMilli());
        assertThat(IncidentActionOpenSeriesService.epochMs("2026-12-24T09:00"))
                .isEqualTo(Instant.parse("2026-12-24T09:00:00Z").toEpochMilli());
        assertThat(IncidentActionOpenSeriesService.epochMs("2026-12-24T09:00:00.123")).isNotNull();
        assertThat(IncidentActionOpenSeriesService.epochMs("dün")).isNull();
        assertThat(IncidentActionOpenSeriesService.epochMs(null)).isNull();
        assertThat(IncidentActionOpenSeriesService.rowOf(new Object[]{1L, "x"})).isNull();
        assertThat(IncidentActionOpenSeriesService.median(List.of(3.0, 1.0, 2.0))).isEqualTo(2.0);
        assertThat(IncidentActionOpenSeriesService.round1(4.45)).isEqualTo(4.5);
        assertThat(IncidentActionOpenSeriesService.lowerBound(new long[]{10, 20, 30}, 20)).isEqualTo(1);
        assertThat(IncidentActionOpenSeriesService.lowerBound(new long[]{10, 20, 30}, 31)).isEqualTo(3);
    }

    @Test
    @DisplayName("yanıt sözleşmesi: alan adları ve kırpma bayrağı")
    void responseContract() {
        OrgData capped = new OrgData(List.of(row("OPEN", daysAgo(2), null, daysAgo(2), 1L, 1L)), true, Map.of(), true, true);
        Map<String, Object> res = compute(capped, 6, 90);
        assertThat(res).containsKeys("months", "from", "to", "days", "open", "open_now", "teams", "teams_total",
                "teams_folded", "close_time", "over", "rows_read", "capped", "estimated_end", "undated");
        assertThat(res.get("months")).isEqualTo(6);
        assertThat(res.get("capped")).isEqualTo(true);
        assertThat(map(res, "close_time")).containsKeys("months", "overall", "teams", "teams_total", "unknown_duration");
        assertThat(map(res, "over")).containsKeys("threshold", "count_total", "by_directorate", "items", "items_total",
                "truncated");
        Map<String, Object> team = list(res, "teams").get(0);
        assertThat(team).containsKeys("key", "team_id", "team_name", "open", "open_now");
    }
}
