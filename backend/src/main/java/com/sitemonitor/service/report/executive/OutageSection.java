package com.sitemonitor.service.report.executive;

import com.sitemonitor.repository.IncidentPostmortemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.OutageCalendar;
import com.sitemonitor.service.OutageCalendarService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.sitemonitor.service.report.executive.SectionResult.*;

/**
 * (h) AYIN KESİNTİLERİ (2026-12-10, R2 — uçtan uca öneri 3). Ayın KESİNTİ ailesi alarmları
 * ({@code EscalationService.DOWN_ALERT_TYPES}) — Kesinti Takvimi ile AYNI veri ve sahiplik kuralı
 * ({@link OutageCalendarService#monthData}, kurum geneli ay verisi 60 sn bellekli; yeni alarm sorgusu yok).
 *
 * <h2>Kesinti = hedef başına birleştirilmiş aralık</h2>
 * Aynı hedefin (alarm anahtarı — URL / host / alan adı / ad) çakışan ya da bitişik kesinti alarmları TEK kesintidir
 * (Kesinti Takvimi'nin birleşim kuralı; aynı hostta ping + port alarmı bir kez sayılır). Aralık aya ve "şimdi"ye kırpılır;
 * hâlâ açık alarm "sürüyor" olarak şimdiye kadar sayılır. Süre yukarı yuvarlanan dakikadır (sıfır uzunluklu kesinti 0 dk).
 * "Toplam süre" hedeflerin sürelerinin toplamıdır (iki hedef aynı anda düşerse ikisi de sayılır).
 *
 * <h2>Kapsam</h2>
 * Kurum: sahipli + sahipsiz bütün kesintiler. Takım: sahip takımlarından biri kapsam takımı olan kesinti aralıkları
 * ({@code AlertOwnership.ownerTeamIds}).
 *
 * <h2>Olay kaydı</h2>
 * En uzun {@value #TOP_LIMIT} kesintinin alarmlarından açılmış olay kaydı (ilk kayıt) ve postmortem durumu — iki sabit sorgu
 * (≤ {@value #INCIDENT_ID_CAP} alarm kimliği). Bu okuma başarısız olursa tablo bağlantısız gösterilir, not düşülür.
 *
 * <h2>İsteğe bağlı bölüm</h2>
 * Okuma hatası bölümü "hesaplanamadı" yapar ama zamanlanmış gönderimi DURDURMAZ
 * ({@link ExecutiveSummaryService#OPTIONAL_SECTION_KEYS}).
 */
@Slf4j
@Component
public class OutageSection implements ExecutiveSummarySection {

    public static final String KEY = "outages";
    static final int ORDER = 15;
    static final String TITLE = "Ayın kesintileri";
    static final int TOP_LIMIT = 10;
    static final int INCIDENT_ID_CAP = 50;

    private final OutageCalendarService calendar;

    @Autowired(required = false)
    IncidentRecordRepository incidentRepo;
    @Autowired(required = false)
    IncidentPostmortemRepository postmortemRepo;

    public OutageSection(OutageCalendarService calendar) {
        this.calendar = calendar;
    }

    @Override public String key() { return KEY; }
    @Override public int order() { return ORDER; }
    @Override public String title() { return TITLE; }

    /** Bir hedefin birleştirilmiş kesintisi. */
    record Episode(String target, String monitorType, long startMs, long endMs, boolean ongoing, String level,
                   Long teamId, List<Long> alertIds) {
        long minutes() { return OutageCalendar.ceilMinutes(endMs - startMs); }
    }

    @Override
    public SectionResult compute(ExecutiveSummaryContext ctx) {
        OutageCalendarService.MonthData data = calendar.monthData(ctx.month());
        List<OutageCalendarService.OwnedInterval> mine = new ArrayList<>();
        for (OutageCalendarService.OwnedInterval oi : data.intervals()) {
            if (!ctx.teamScoped() || oi.owners().contains(ctx.scopeTeamId())) mine.add(oi);
        }
        if (!ctx.teamScoped() && data.unowned() != null) mine.addAll(data.unowned());
        List<Episode> episodes = episodes(mine, ctx.from().toEpochMilli(), ctx.measuredUntil().toEpochMilli(),
                ctx.teamScoped() ? ctx.scopeTeamId() : null);
        Map<Long, Long[]> incidents = incidentLinks(episodes);
        return evaluate(ctx, episodes, incidents, data.truncated(), incidents == null);
    }

    /**
     * Hedef başına birleştirme (saf). Aralıklar {@code [winStart, winEnd]} penceresine kırpılır; pencereyle kesişmeyen
     * aralık atılır. Çakışan / bitişik parçalar tek kesintidir.
     */
    static List<Episode> episodes(List<OutageCalendarService.OwnedInterval> intervals, long winStart, long winEnd,
                                  Long scopeTeam) {
        Map<String, List<OutageCalendarService.OwnedInterval>> byTarget = new LinkedHashMap<>();
        for (OutageCalendarService.OwnedInterval oi : intervals) {
            if (oi == null || oi.interval() == null) continue;
            String target = oi.domain() == null ? "—" : oi.domain();
            byTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(oi);
        }
        List<Episode> out = new ArrayList<>();
        for (Map.Entry<String, List<OutageCalendarService.OwnedInterval>> e : byTarget.entrySet()) {
            List<OutageCalendarService.OwnedInterval> list = new ArrayList<>(e.getValue());
            list.sort(Comparator.comparingLong(o -> o.interval().startMs()));
            Episode cur = null;
            for (OutageCalendarService.OwnedInterval oi : list) {
                long s = oi.interval().startMs();
                boolean open = oi.interval().endMs() == null;
                long en = open ? winEnd : oi.interval().endMs();
                if (s >= winEnd) continue;                            // ay (ya da şimdi) bittikten sonra açıldı
                if (Math.max(en, s + 1) <= winStart) continue;          // aydan önce bitti
                long cs = Math.max(s, winStart);
                long ce = Math.max(cs, Math.min(en, winEnd));
                Long team = teamOf(oi, scopeTeam);
                if (cur != null && cs <= cur.endMs()) {
                    List<Long> ids = new ArrayList<>(cur.alertIds());
                    if (oi.alertId() != null) ids.add(oi.alertId());
                    cur = new Episode(cur.target(), cur.monitorType(), cur.startMs(), Math.max(cur.endMs(), ce),
                            cur.ongoing() || (open && ce >= cur.endMs()), worse(cur.level(), oi.interval().level()),
                            cur.teamId() != null ? cur.teamId() : team, ids);
                } else {
                    if (cur != null) out.add(cur);
                    List<Long> ids = new ArrayList<>();
                    if (oi.alertId() != null) ids.add(oi.alertId());
                    cur = new Episode(e.getKey(), MonitorTypeCatalog.pageOfAlert(oi.alertType()), cs, ce, open,
                            oi.interval().level(), team, ids);
                }
            }
            if (cur != null) out.add(cur);
        }
        return out;
    }

    private static Long teamOf(OutageCalendarService.OwnedInterval oi, Long scopeTeam) {
        if (scopeTeam != null) return scopeTeam;
        if (oi.stampTeamId() != null && (oi.owners().isEmpty() || oi.owners().contains(oi.stampTeamId()))) {
            return oi.stampTeamId();
        }
        Long min = null;
        for (Long t : oi.owners()) if (t != null && (min == null || t < min)) min = t;
        return min;
    }

    private static String worse(String a, String b) {
        return OutageCalendar.levelRank(b) > OutageCalendar.levelRank(a) ? b : a;
    }

    /** En uzun kesintilerin alarm kimlikleri → [olay kaydı, postmortem var mı (1/0) ile durum] — null = okunamadı. */
    Map<Long, Long[]> incidentLinks(List<Episode> episodes) {
        if (incidentRepo == null) return Map.of();
        Set<Long> ids = new LinkedHashSet<>();
        for (Episode ep : top(episodes)) {
            for (Long id : ep.alertIds()) {
                if (ids.size() >= INCIDENT_ID_CAP) break;
                if (id != null) ids.add(id);
            }
        }
        if (ids.isEmpty()) return Map.of();
        try {
            Map<Long, Long[]> out = new HashMap<>();
            for (Object[] r : incidentRepo.findIdsLinkedToAlerts(ids)) {
                if (r == null || r.length < 2 || !(r[0] instanceof Number a) || !(r[1] instanceof Number i)) continue;
                out.putIfAbsent(a.longValue(), new Long[] { i.longValue() });
            }
            return out;
        } catch (RuntimeException ex) {
            log.warn("Yönetici özeti kesinti bölümü: olay kaydı bağlantıları okunamadı — {}", ex.getClass().getSimpleName());
            return null;
        }
    }

    Map<Long, String> postmortemStatus(Set<Long> incidentIds) {
        if (postmortemRepo == null || incidentIds.isEmpty()) return Map.of();
        try {
            Map<Long, String> out = new HashMap<>();
            for (Object[] r : postmortemRepo.statusForBounded(incidentIds)) {
                if (r == null || r.length < 2 || !(r[0] instanceof Number n)) continue;
                out.put(n.longValue(), r[1] == null ? null : String.valueOf(r[1]));
            }
            return out;
        } catch (RuntimeException ex) {
            log.warn("Yönetici özeti kesinti bölümü: postmortem durumu okunamadı — {}", ex.getClass().getSimpleName());
            return null;
        }
    }

    static List<Episode> top(List<Episode> episodes) {
        List<Episode> sorted = new ArrayList<>(episodes);
        sorted.sort(Comparator.comparingLong((Episode e) -> -(e.endMs() - e.startMs()))
                .thenComparingLong(Episode::startMs).thenComparing(Episode::target));
        return sorted.subList(0, Math.min(TOP_LIMIT, sorted.size()));
    }

    static Double median(List<Long> values) {
        if (values.isEmpty()) return null;
        List<Long> v = new ArrayList<>(values);
        v.sort(Long::compare);
        int n = v.size();
        return n % 2 == 1 ? v.get(n / 2).doubleValue() : (v.get(n / 2 - 1) + v.get(n / 2)) / 2.0;
    }

    SectionResult evaluate(ExecutiveSummaryContext ctx, List<Episode> episodes, Map<Long, Long[]> incidents,
                           boolean truncated, boolean incidentsUnreadable) {
        SectionResult.Builder b = SectionResult.builder(KEY, ORDER, TITLE).headlineKpi("outage_count");
        long total = 0;
        List<Long> mins = new ArrayList<>();
        int ongoing = 0;
        for (Episode e : episodes) {
            long m = e.minutes();
            total += m;
            mins.add(m);
            if (e.ongoing()) ongoing++;
        }
        Double median = median(mins);
        Set<String> targets = new LinkedHashSet<>();
        for (Episode e : episodes) targets.add(e.target());

        if (episodes.isEmpty()) {
            b.status(OK).verdict("NONE", T_OK, "Bu ay kesinti alarmı yok.");
        } else {
            b.status(ATTENTION).verdict("SUMMARY", T_WARN, episodes.size() + " kesinti (" + targets.size()
                    + " hedef), toplam " + ExecFormat.minutes((double) total) + "; ortanca süre "
                    + ExecFormat.minutes(median) + ".", episodes.size(), targets.size(), minutes((double) total),
                    minutes(median));
            if (ongoing > 0) {
                b.verdict("ONGOING", T_BAD, ongoing + " kesinti hâlâ sürüyor.", ongoing);
            }
        }
        b.kpi(new Kpi("outage_count", "Kesinti", episodes.size(), "int", episodes.isEmpty() ? T_OK : T_WARN,
                "hedef başına birleştirilmiş", List.of(), null, null, null));
        b.kpi(new Kpi("total_minutes", "Toplam süre", (double) total, "minutes", total == 0 ? T_OK : T_WARN,
                "hedeflerin süreleri toplamı", List.of(), null, null, null));
        b.kpi(new Kpi("median_minutes", "Ortanca süre", median, "minutes", T_NEUTRAL, "kesinti başına",
                List.of(), null, null, null));
        b.kpi(new Kpi("targets", "Etkilenen hedef", targets.size(), "int", T_NEUTRAL, "izleme hedefi",
                List.of(), null, null, null));

        Map<Long, String> names = ctx.teamNames();
        if (names == null) names = Map.of();
        List<Episode> longest = top(episodes);
        Set<Long> incidentIds = new LinkedHashSet<>();
        Map<Episode, Long> incidentOf = new HashMap<>();
        if (incidents != null) {
            for (Episode e : longest) {
                for (Long a : e.alertIds()) {
                    Long[] i = incidents.get(a);
                    if (i != null) { incidentOf.put(e, i[0]); incidentIds.add(i[0]); break; }
                }
            }
        }
        Map<Long, String> pm = postmortemStatus(incidentIds);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Episode e : longest) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("start", ExecutiveSummaryContext.UTC_ISO.format(Instant.ofEpochMilli(e.startMs())));
            r.put("duration", (double) e.minutes());
            r.put("target", e.target());
            r.put("monitor_type", e.monitorType());
            r.put("team", e.teamId() == null ? null : names.get(e.teamId()));
            r.put("team_id", e.teamId());
            r.put("level", e.level());
            Long inc = incidentOf.get(e);
            r.put("incident", inc == null ? null : "#" + inc);
            r.put("incident_id", inc);
            r.put("postmortem", inc == null ? null : pm == null ? "UNKNOWN" : pm.getOrDefault(inc, "NONE"));
            r.put("state", e.ongoing() ? T_BAD : T_WARN);
            rows.add(r);
        }
        b.table(new Table("longest", "En uzun kesintiler", List.of(
                new Column("start", "Başlangıç", "datetime"),
                new Column("duration", "Süre", "minutes"),
                new Column("target", "Hedef", "text"),
                new Column("monitor_type", "İzleme türü", "monitor_type"),
                new Column("team", "Takım", "team"),
                new Column("level", "Seviye", "alert_level"),
                new Column("incident", "Olay kaydı", "text"),
                new Column("postmortem", "Postmortem", "pm_status")),
                rows, episodes.size(), "Bu ay kesinti alarmı yok."));
        if (ongoing > 0) b.note("ONGOING_COUNTED", "Hâlâ süren kesintiler " + ExecFormat.stamp(ctx.measuredUntil())
                + " anına kadar sayıldı.", datetime(ExecutiveSummaryContext.UTC_ISO.format(ctx.measuredUntil())));
        if (truncated) b.note("TRUNCATED", "Ayın kesinti alarmları satır tavanını aştı; en eski "
                + OutageCalendarService.MAX_ROWS + " alarm sayıldı.", OutageCalendarService.MAX_ROWS);
        if (incidentsUnreadable || pm == null) b.note("INCIDENTS_UNREADABLE",
                "Olay kaydı bağlantıları okunamadı; tablo bağlantısız gösteriliyor.");
        if (ctx.teamScoped()) b.note("TEAM_SCOPE", "Takımın sahip olduğu kesinti alarmları (damga takımı ya da envanter "
                + "kaydının SY / UG takımı); sahipsiz alarmlar takım özetine girmez.");
        b.data("count", episodes.size()).data("total_minutes", total).data("median_minutes", median)
                .data("targets", targets.size()).data("ongoing", ongoing);
        return b.build();
    }
}
