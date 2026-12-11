package com.sitemonitor.service.report.executive;

import com.sitemonitor.service.oncallroutine.OnCallRoutineCompliance;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCompliance.Tally;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.StatusCount;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.TeamRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sitemonitor.service.report.executive.SectionResult.*;

/**
 * (j) NÖBET RUTİNİ UYUMU (2026-12-11, paket D). Ayın sonuçlanan iş günlerinde zamanında tamamlanma oranı (aylık uyum
 * raporuyla AYNI kural — {@link OnCallRoutineCompliance}), kaçırılan gün ve rapor anındaki açık sorun. Kaynak: rutini
 * tanımlı, etkin, silinmemiş takımların gün satırları (tek gruplu sorgu, bu ay + önceki ay) ve açık sorunlar (tek gruplu).
 * Takım kapsamında yalnız o takım; kurum kapsamında en düşük uyumlu takımlar tabloda.
 *
 * <p>İsteğe bağlı bölüm: okuma hatası bölümü "hesaplanamadı" yapar, zamanlanmış gönderimi DURDURMAZ.
 */
@Slf4j
@Component
public class OnCallRoutineSection implements ExecutiveSummarySection {

    public static final String KEY = "oncall-routine";
    static final int ORDER = 75;
    static final String TITLE = "Nöbet rutini uyumu";
    static final int LIST_LIMIT = 15;
    /** Bu oranın altı dikkat, {@link #CRITICAL_BELOW} altı kritik. */
    static final double ATTENTION_BELOW = 90.0;
    static final double CRITICAL_BELOW = 75.0;

    private final OnCallRoutineStore store;
    private final OnCallRoutineReportStore reports;

    public OnCallRoutineSection(OnCallRoutineStore store, OnCallRoutineReportStore reports) {
        this.store = store;
        this.reports = reports;
    }

    @Override public String key() { return KEY; }
    @Override public int order() { return ORDER; }
    @Override public String title() { return TITLE; }

    /** En çok okunan rutin takımı; fazlası sessizce düşmez — özet bölümüne not düşer (2026-12-11 inceleme #12). */
    static final int MAX_TEAMS = 1000;

    record Raw(List<Long> teams, Map<Long, Tally> cur, Map<Long, Tally> prev, Map<Long, Integer> openProblems,
               boolean truncated) {
        Raw(List<Long> teams, Map<Long, Tally> cur, Map<Long, Tally> prev, Map<Long, Integer> openProblems) {
            this(teams, cur, prev, openProblems, false);
        }
    }

    @Override
    public SectionResult compute(ExecutiveSummaryContext ctx) {
        YearMonth m = ctx.month();
        Raw raw = ctx.shared("oncall-routine:raw:" + m, () -> {
            List<Long> ids = new ArrayList<>();
            List<TeamRow> rows = store.configuredTeams(MAX_TEAMS + 1);
            boolean truncated = rows.size() > MAX_TEAMS;
            for (TeamRow r : truncated ? rows.subList(0, MAX_TEAMS) : rows) {
                if (r == null || r.teamId() == null || r.deleted() || !r.enabled()) continue;
                // Modülün kapalı olduğu takım (Ayarlar → Nöbet rutinleri görünürlüğü) özete girmez.
                if (!OnCallRoutineVisibility.visible(r.teamId())) continue;
                ids.add(r.teamId());
            }
            String from = m.atDay(1).toString();
            String toExcl = m.plusMonths(1).atDay(1).toString();
            String prevFrom = m.minusMonths(1).atDay(1).toString();
            Map<Long, Tally> cur = tallies(reports.rangeCounts(ids, from, toExcl));
            Map<Long, Tally> prev = tallies(reports.rangeCounts(ids, prevFrom, from));
            Map<Long, Integer> open = new HashMap<>();
            for (Map.Entry<Long, Map<String, Integer>> e : reports.openProblemsBySeverity(ids).entrySet()) {
                int sum = 0;
                for (Integer v : e.getValue().values()) sum += v == null ? 0 : v;
                open.put(e.getKey(), sum);
            }
            return new Raw(ids, cur, prev, open, truncated);
        });
        List<Long> teams = new ArrayList<>();
        for (Long t : raw.teams()) if (!ctx.teamScoped() || ctx.scopeTeamId().equals(t)) teams.add(t);
        return evaluate(ctx, teams, raw);
    }

    static Map<Long, Tally> tallies(List<StatusCount> rows) {
        Map<Long, Tally> out = new HashMap<>();
        for (StatusCount r : rows) out.merge(r.teamId(), Tally.EMPTY.add(r.status(), r.late(), r.n()), Tally::plus);
        return out;
    }

    SectionResult evaluate(ExecutiveSummaryContext ctx, List<Long> teams, Raw raw) {
        SectionResult.Builder b = SectionResult.builder(KEY, ORDER, TITLE).headlineKpi("on_time");
        Tally cur = Tally.EMPTY, prev = Tally.EMPTY;
        int open = 0;
        for (Long t : teams) {
            cur = cur.plus(raw.cur().getOrDefault(t, Tally.EMPTY));
            prev = prev.plus(raw.prev().getOrDefault(t, Tally.EMPTY));
            open += raw.openProblems().getOrDefault(t, 0);
        }
        Double pct = cur.onTimePct();
        Double prevPct = prev.onTimePct();
        Double delta = OnCallRoutineCompliance.delta(pct, prevPct);
        if (teams.isEmpty()) {
            b.status(NO_DATA).verdict("NO_ROUTINES", T_NEUTRAL, "Nöbet rutini tanımlı ve etkin takım yok.");
        } else if (pct == null) {
            b.status(NO_DATA).verdict("NO_SETTLED", T_NEUTRAL, "Ayda sonuçlanan nöbet rutini günü yok.");
        } else {
            b.status(pct < CRITICAL_BELOW ? CRITICAL : pct < ATTENTION_BELOW ? ATTENTION : OK);
            b.verdict("ON_TIME", pct < ATTENTION_BELOW ? T_WARN : T_OK, "Sonuçlanan " + cur.settled() + " iş gününün "
                    + ExecFormat.pct(pct, 1) + " kadarı zamanında tamamlandı.", cur.settled(), pct(pct));
            if (cur.missed() > 0) {
                b.verdict("MISSED", T_BAD, cur.missed() + " iş günü kaçırıldı (hiçbir zorunlu görev yapılmadı).", cur.missed());
            }
        }
        b.kpi(new Kpi("on_time", "Zamanında tamamlanma", pct, "pct",
                pct == null ? T_NEUTRAL : pct < CRITICAL_BELOW ? T_BAD : pct < ATTENTION_BELOW ? T_WARN : T_OK,
                "sonuçlanan iş günü", List.of(), delta, delta == null ? null : "pp",
                delta == null ? null : delta >= 0 ? T_OK : T_BAD));
        b.kpi(new Kpi("settled", "Sonuçlanan gün", cur.settled(), "int", T_NEUTRAL, "tamamlanan, eksik ya da kaçırılan",
                List.of(), null, null, null));
        b.kpi(new Kpi("missed", "Kaçırılan gün", cur.missed(), "int", cur.missed() > 0 ? T_BAD : T_OK,
                "hiçbir zorunlu görev yapılmadı", List.of(), null, null, null));
        b.kpi(new Kpi("open_problems", "Açık sorun", open, "int", open > 0 ? T_WARN : T_OK, "rapor anında",
                List.of(), null, null, null));
        if (!ctx.teamScoped()) {
            Map<Long, String> names = ctx.teamNames();
            if (names == null) names = Map.of();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Long t : teams) {
                Tally c = raw.cur().getOrDefault(t, Tally.EMPTY);
                if (c.settled() == 0) continue;
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("team", names.get(t));
                r.put("team_id", t);
                r.put("routine_on_time", c.onTimePct());
                r.put("prev", raw.prev().getOrDefault(t, Tally.EMPTY).onTimePct());
                r.put("missed_days", c.missed());
                r.put("open_problems", raw.openProblems().getOrDefault(t, 0));
                Double p = c.onTimePct();
                r.put("state", p == null ? T_NEUTRAL : p < CRITICAL_BELOW ? T_BAD : p < ATTENTION_BELOW ? T_WARN : T_OK);
                rows.add(r);
            }
            int total = rows.size();
            rows.sort((x, y) -> Double.compare(d(x.get("routine_on_time")), d(y.get("routine_on_time"))));
            b.table(new Table("teams", "En düşük uyumlu takımlar", List.of(
                    new Column("team", "Takım", "team"),
                    new Column("routine_on_time", "Zamanında", "pct"),
                    new Column("prev", "Önceki ay", "pct"),
                    new Column("missed_days", "Kaçırılan gün", "int"),
                    new Column("open_problems", "Açık sorun", "int"),
                    new Column("state", "Durum", "status")),
                    rows.subList(0, Math.min(LIST_LIMIT, total)), total, "Ayda sonuçlanan günü olan takım yok."));
        }
        b.note("METHOD", "Zamanında tamamlanma = (tamamlanan + eksiklerle tamamlanan − geç tamamlanan) ÷ sonuçlanan iş günü. "
                + "Hafta sonu, tatil, duraklatılmış ve silinmiş günler sayılmaz. Açık sorun rapor anındaki değerdir.");
        if (ctx.teamScoped()) b.note("TEAM_SCOPE", "Yalnız takımın kendi nöbet rutini.");
        if (raw.truncated() && !ctx.teamScoped()) {
            b.note("TRUNCATED", "Rutin kurulu takım sayısı " + MAX_TEAMS + " sınırını aşıyor; yalnız ilk " + MAX_TEAMS
                    + " takım hesaba katıldı.", MAX_TEAMS);
        }
        b.data("on_time_pct", pct).data("prev_on_time_pct", prevPct).data("settled", cur.settled())
                .data("missed", cur.missed()).data("open_problems", open).data("teams", teams.size());
        return b.build();
    }

    private static double d(Object o) {
        return o instanceof Number n ? n.doubleValue() : Double.MAX_VALUE;
    }
}
