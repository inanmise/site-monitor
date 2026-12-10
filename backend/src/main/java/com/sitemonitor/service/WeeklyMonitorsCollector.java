package com.sitemonitor.service;

import com.sitemonitor.service.report.executive.AvailabilitySection;
import com.sitemonitor.util.AvailabilityMath;
import com.sitemonitor.util.TtlMemo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Haftalık erişilebilirlik postasının "İzlemeler" bölümü (R2, 2026-12-10): takımın BAĞIMSIZ izlemelerinin (envanter türevi
 * Port / DNS satırları hariç — onlar alan adı satırlarında) hafta içi erişilebilirliği. Kaynak saatlik özet
 * ({@code monitor_check_hourly}) — sayım kuralı {@code AvailabilityRows} (elle / yeniden deneme / ölçülemeyen ping sayılmaz),
 * bakım düşümü {@link AvailabilityPolicy} (R1). DNS ve alan adı izlemesinin saatlik özeti yoktur; bölüme girmez.
 *
 * <p>Ayar {@value #KEY} (varsayılan KAPALI): kapalıyken bu sınıf hiç çağrılmaz — posta ve alıcı kitlesi birebir aynı.
 * Okuma hatası → {@code null} (bölüm çizilmez, rapor yine gider). Maliyet sabit: kurum geneli pano satırları (bellekli) +
 * hafta başına tek gruplu sorgu (iki haftanın toplamı, tek tarama).
 */
@Slf4j
@Service
public class WeeklyMonitorsCollector {

    public static final String KEY = "site.monitor.weekly-availability.include-monitors";
    public static final int WORST_LIMIT = 10;

    private final MonitoringOverviewService overviewService;
    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;

    @Autowired(required = false)
    private AvailabilityPolicy availabilityPolicy;

    public WeeklyMonitorsCollector(MonitoringOverviewService overviewService, JdbcTemplate jdbc,
                                   AppSettingsService appSettings) {
        this.overviewService = overviewService;
        this.jdbc = jdbc;
        this.appSettings = appSettings;
    }

    void setAvailabilityPolicy(AvailabilityPolicy p) { this.availabilityPolicy = p; }

    /** Pano tür anahtarı → saatlik özet tür adı (DNS / alan adı / nabız yok). */
    static final Map<String, String> ROLLUP = Map.of("http", "HTTP", "ping", "PING", "port", "PORT", "keyword", "KEYWORD",
            "page", "PAGE", "pagespeed", "PAGESPEED", "scripted", "SCRIPTED", "dbquery", "DBQUERY");

    /** Ayar açık mı (okunamazsa kapalı — bugünkü posta). */
    public boolean enabled() {
        try {
            return appSettings.getBoolean(KEY, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public record Row(Long id, String type, String name, Double pct, Double prevPct, long checks, long failed) { }
    public record TypeRow(String type, int monitors, Double pct) { }
    public record Weekly(List<Row> worst, List<TypeRow> types, int monitorCount, int measuredCount, Double pct,
                         Double prevPct, boolean maintenanceExcluded) { }

    /** Takımın izleme referansı (pano satırı). */
    record Ref(Long id, String type, String name) { }

    /** Takımın bağımsız, etkin ve saatlik özeti olan izlemeleri (pano satırlarından; okunamazsa istisna). */
    @SuppressWarnings("unchecked")
    List<Ref> refs(Long teamId) {
        Map<String, Object> ov = overviewService.build(TtlMemo.scopeKey(true, null), t -> true, true,
                MonitoringOverviewService.ORG_SUMMARY_WINDOW_HOURS, false);
        List<Map<String, Object>> rows = ov != null && ov.get("monitors") instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();
        List<Ref> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (r == null || Boolean.TRUE.equals(r.get("deleted"))) continue;
            if (Boolean.FALSE.equals(r.get("standalone"))) continue;           // envanter türevi
            if (!Boolean.TRUE.equals(r.get("active"))) continue;
            String type = String.valueOf(r.get("type"));
            if (!ROLLUP.containsKey(type) || r.get("id") == null) continue;
            Object tid = r.get("team_id");
            if (!(tid instanceof Number n) || n.longValue() != teamId) continue;
            out.add(new Ref(((Number) r.get("id")).longValue(), type,
                    r.get("name") == null ? "#" + r.get("id") : String.valueOf(r.get("name"))));
        }
        return out;
    }

    /** Takımın bağımsız izlemesi var mı (envanteri olmayan takımın postası; okunamazsa false). */
    public boolean hasMonitors(Long teamId) {
        try {
            return teamId != null && !refs(teamId).isEmpty();
        } catch (RuntimeException e) {
            log.warn("Haftalık erişilebilirlik: takım {} izlemeleri okunamadı: {}", teamId, e.toString());
            return false;
        }
    }

    /**
     * Haftanın izleme özeti. {@code fromUtc} / {@code toUtc}: hafta sınırları (UTC ISO). Önceki hafta = 7 gün öncesi.
     * İzleme yoksa ya da okunamazsa null.
     */
    public Weekly collect(Long teamId, String fromUtc, String toUtc) {
        try {
            List<Ref> refs = refs(teamId);
            if (refs.isEmpty()) return null;
            String cur = bucket(fromUtc), end = bucket(toUtc);
            String prev = bucket(java.time.LocalDateTime.parse(stripZ(fromUtc)).minusDays(7).toString());
            boolean ex = AvailabilityPolicy.excludes(availabilityPolicy);
            String t = AvailabilitySection.totalExpr(ex), u = AvailabilitySection.upExpr(ex);
            String sql = "SELECT monitor_type, monitor_key, "
                    + "SUM(CASE WHEN hour_bucket >= ? THEN " + t + " ELSE 0 END) AS cur_total, "
                    + "SUM(CASE WHEN hour_bucket >= ? THEN " + u + " ELSE 0 END) AS cur_up, "
                    + "SUM(CASE WHEN hour_bucket < ? THEN " + t + " ELSE 0 END) AS prev_total, "
                    + "SUM(CASE WHEN hour_bucket < ? THEN " + u + " ELSE 0 END) AS prev_up "
                    + "FROM monitor_check_hourly WHERE hour_bucket >= ? AND hour_bucket < ? "
                    + "AND monitor_type IN ('HTTP','PING','PORT','KEYWORD','PAGE','PAGESPEED','SCRIPTED','DBQUERY') "
                    + "GROUP BY monitor_type, monitor_key";
            Map<String, long[]> sums = new HashMap<>();
            jdbc.query(sql, rs -> {
                String k = rs.getString(1) + "|" + (rs.getString(2) == null ? "" : rs.getString(2).trim());
                sums.put(k, new long[]{ rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6) });
            }, cur, cur, cur, cur, prev, end);
            return summarize(refs, sums, ex);
        } catch (RuntimeException e) {
            log.warn("Haftalık erişilebilirlik: takım {} izleme özeti okunamadı — bölüm atlanır: {}", teamId, e.toString());
            return null;
        }
    }

    /** Saf: izleme toplamlarından bölüm (birim testleri). */
    static Weekly summarize(List<Ref> refs, Map<String, long[]> sums, boolean ex) {
        List<Row> rows = new ArrayList<>();
        Map<String, long[]> byType = new LinkedHashMap<>();
        Map<String, Integer> countByType = new LinkedHashMap<>();
        long tot = 0, ok = 0, ptot = 0, pok = 0;
        int measured = 0;
        for (Ref r : refs) {
            long[] s = sums.getOrDefault(ROLLUP.get(r.type()) + "|" + r.id(), new long[4]);
            countByType.merge(r.type(), 1, Integer::sum);
            long[] bt = byType.computeIfAbsent(r.type(), k -> new long[2]);
            bt[0] += s[0];
            bt[1] += s[1];
            if (s[0] > 0) measured++;
            tot += s[0]; ok += s[1]; ptot += s[2]; pok += s[3];
            rows.add(new Row(r.id(), r.type(), r.name(), AvailabilityMath.pct(s[0], s[1], 3),
                    AvailabilityMath.pct(s[2], s[3], 3), s[0], s[0] - s[1]));
        }
        rows.sort(Comparator.comparing((Row r) -> r.pct() == null ? Double.MAX_VALUE : r.pct())
                .thenComparing(Row::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        List<Row> worst = new ArrayList<>();
        for (Row r : rows) {
            if (r.pct() == null || worst.size() >= WORST_LIMIT) continue;
            worst.add(r);
        }
        List<TypeRow> types = new ArrayList<>();
        for (Map.Entry<String, long[]> e : byType.entrySet()) {
            types.add(new TypeRow(e.getKey(), countByType.get(e.getKey()), AvailabilityMath.pct(e.getValue()[0], e.getValue()[1], 3)));
        }
        return new Weekly(worst, types, refs.size(), measured, AvailabilityMath.pct(tot, ok, 3),
                AvailabilityMath.pct(ptot, pok, 3), ex);
    }

    /** UTC ISO → saat kovası ("2026-08-31T21"). */
    static String bucket(String utcIso) {
        String s = stripZ(utcIso);
        return s.length() >= 13 ? s.substring(0, 13) : s;
    }

    private static String stripZ(String s) {
        return s == null ? "" : s.endsWith("Z") ? s.substring(0, s.length() - 1) : s;
    }
}
