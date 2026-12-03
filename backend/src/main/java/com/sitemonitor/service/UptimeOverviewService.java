package com.sitemonitor.service;

import com.sitemonitor.model.UptimeCheck;
import com.sitemonitor.repository.UptimeCheckRepository;
import com.sitemonitor.util.TtlMemo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * İzleme Panosu ve Durum Sayfasının "Durum İzleme" (erişilebilirlik) türü (R1, 2026-12-03, öneri §6). Satır = ETKİN, elle
 * yüklenmemiş envanter kaydı; durum = son {@code uptime_checks} satırı + açık ACCESSIBILITY alarmı; "gecikmiş" = son kontrol
 * tarama aralığının ({@value #SCAN_INTERVAL_SECONDS} sn) {@code MonitoringOverviewService.STALE_FACTOR} katından eski;
 * görünürlük SY ∪ UG (envanter satırının iki takımından biri görüş kapsamındaysa).
 *
 * <p><b>Neden ayrı:</b> {@code MonitoringOverviewService.build} kurum geneli okuyucularla (bekçi bayat oranı, giriş sayfası
 * "sağlıklı izleme", Grafana aileleri) paylaşılır; tür yalnız EKRAN çıktısına eklenir ({@link #merge}) — o okuyucuların
 * sayıları değişmez. Kurum geneli ham veri {@code site.monitor.monitoring-overview.cache-ms} (30 sn) belleklenir; görüş
 * kapsamı süzgeci her çağrıda bellekte uygulanır. Sorgu sayısı sabittir (envanter, son kontroller, pencere toplamı, açık
 * alarmlar, çözülen alarmlar).
 */
@Slf4j
@Service
public class UptimeOverviewService {

    public static final String TYPE = "uptime";
    /** Durum İzleme tarama aralığı — saatlik erişilebilirlik turu. */
    static final int SCAN_INTERVAL_SECONDS = 3600;
    static final long FRESH_MIN_MS = 5_000;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    static final String INVENTORY_SQL = "SELECT id, domain, port, team_id, ug_team_id, group_name FROM certificate_inventory "
            + "WHERE active = TRUE AND (cert_source IS NULL OR cert_source <> 'MANUAL') ORDER BY domain";
    static final String OPEN_SQL = "SELECT domain, alert_level, acknowledged, created_at FROM alert_events "
            + "WHERE resolved = FALSE AND alert_type = 'ACCESSIBILITY'";
    static final String RECOVERED_SQL = "SELECT team_id, COUNT(*) FROM alert_events WHERE alert_type = 'ACCESSIBILITY' "
            + "AND resolved = TRUE AND resolved_at >= ? AND (resolved_silently IS NULL OR resolved_silently = FALSE) GROUP BY team_id";

    /** Pencere toplamı — Durum İzleme özetiyle aynı satırlar: bakım her zaman hariç + elle / teyit satırı sayılmaz. */
    static String statsSql() {
        return "SELECT domain, COUNT(*), SUM(CASE WHEN status = 'up' THEN 1 ELSE 0 END), AVG(response_ms) FROM uptime_checks "
                + "WHERE checked_at >= ? AND (maintenance IS NULL OR maintenance = FALSE)"
                + AvailabilityRows.andCounted("uptime_checks") + " GROUP BY domain";
    }

    record Inv(long id, String domain, Integer port, Long teamId, Long ugTeamId, String group) {}
    record Open(String level, String since, boolean acknowledged) {}

    /** Kurum geneli ham veri (pencere başına belleklenir). */
    record Org(List<Inv> inventory, Map<String, UptimeCheck> latest, Map<String, long[]> stats,
               Map<String, List<Open>> open, List<long[]> recovered, Map<Long, String> teamNames, boolean inventoryUnavailable,
               boolean checksUnavailable, boolean statsUnavailable, boolean alertsUnavailable) {}

    private final JdbcTemplate jdbc;
    private final UptimeCheckRepository uptimeRepo;
    private final TtlMemo<Org> memo = new TtlMemo<>(8);

    @Value("${site.monitor.monitoring-overview.cache-ms:30000}")
    long cacheMs;

    public UptimeOverviewService(JdbcTemplate jdbc, UptimeCheckRepository uptimeRepo) {
        this.jdbc = jdbc;
        this.uptimeRepo = uptimeRepo;
    }

    /** Kurum geneli ham veri — pencere ({@code hours}) başına bellek; {@code fresh} belleği en fazla 5 sn'de bir atlar. */
    Org org(int hours, boolean fresh) {
        int h = Math.max(1, Math.min(hours, 24 * 30));
        long ttl = fresh ? Math.min(cacheMs, FRESH_MIN_MS) : cacheMs;
        return memo.get("h" + h, ttl, false, () -> load(h));
    }

    Org load(int hours) {
        Instant now = Instant.now();
        String from = ISO.format(now.minus(hours, ChronoUnit.HOURS));
        List<Inv> inv = new ArrayList<>();
        boolean invFail = false, checksFail = false, statsFail = false, alertsFail = false;
        try {
            jdbc.query(INVENTORY_SQL, rs -> {
                String d = rs.getString("domain");
                if (d == null || d.isBlank()) return;
                int port = rs.getInt("port");
                Integer p = rs.wasNull() ? null : port;
                long team = rs.getLong("team_id");
                Long t = rs.wasNull() ? null : team;
                long ug = rs.getLong("ug_team_id");
                Long u = rs.wasNull() ? null : ug;
                inv.add(new Inv(rs.getLong("id"), d.trim(), p, t, u, rs.getString("group_name")));
            });
        } catch (RuntimeException e) {
            log.warn("Durum İzleme envanteri okunamadı: {}", e.getClass().getSimpleName());
            invFail = true;
        }
        Map<String, UptimeCheck> latest = new HashMap<>();
        try {
            for (UptimeCheck c : uptimeRepo.findLatestPerDomainPort()) {
                if (c == null || c.getDomain() == null) continue;
                // Anahtar alan adı + port: aynı alan adının başka bir portu (ör. 8443) kartın 443 durumunu ezmesin.
                latest.putIfAbsent(latestKey(c.getDomain(), c.getPort()), c);
            }
        } catch (RuntimeException e) {
            log.debug("Durum İzleme son kontrolleri okunamadı: {}", e.getClass().getSimpleName());
            checksFail = true;
        }
        Map<String, long[]> stats = new HashMap<>();
        try {
            jdbc.query(statsSql(), rs -> {
                String d = rs.getString(1);
                if (d == null) return;
                double avg = rs.getDouble(4);
                long a = rs.wasNull() ? -1L : Math.round(avg);
                stats.put(d.trim().toLowerCase(Locale.ROOT), new long[]{rs.getLong(2), rs.getLong(3), a});
            }, from);
        } catch (RuntimeException e) {
            log.debug("Durum İzleme pencere sayımı okunamadı: {}", e.getClass().getSimpleName());
            statsFail = true;
        }
        Map<String, List<Open>> open = new HashMap<>();
        List<long[]> recovered = new ArrayList<>();
        try {
            jdbc.query(OPEN_SQL, rs -> {
                String d = rs.getString("domain");
                if (d == null) return;
                open.computeIfAbsent(d.trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(new Open(rs.getString("alert_level"), rs.getString("created_at"), rs.getBoolean("acknowledged")));
            });
            jdbc.query(RECOVERED_SQL, rs -> {
                long t = rs.getLong(1);
                recovered.add(new long[]{rs.wasNull() ? -1L : t, rs.getLong(2)});
            }, from);
        } catch (RuntimeException e) {
            log.debug("Durum İzleme açık alarmları okunamadı: {}", e.getClass().getSimpleName());
            alertsFail = true;
        }
        Map<Long, String> names = new HashMap<>();
        try {
            jdbc.query("SELECT id, name FROM teams", rs -> { names.put(rs.getLong(1), rs.getString(2)); });
        } catch (RuntimeException e) {
            log.debug("Durum İzleme takım adları okunamadı: {}", e.getClass().getSimpleName());
        }
        return new Org(List.copyOf(inv), latest, stats, open, recovered, names, invFail, checksFail, statsFail, alertsFail);
    }

    /** Görünür satırlar + tür özeti. {@code rows} izleme panosu satır şekli (tür {@value #TYPE}, kimlik = envanter kimliği). */
    public Map<String, Object> summarize(Predicate<Long> canViewTeam, boolean seesAllAlerts, Map<Long, String> teamNames,
                                         int hours, boolean fresh, List<Map<String, Object>> rows) {
        Org o = org(hours, fresh);
        Instant now = Instant.now();
        long total = 0, down = 0, stale = 0, unknown = 0, checks = 0, failed = 0, openAlerts = 0, openCritical = 0;
        double avgSum = 0; long avgWeight = 0;
        String lastChecked = null;
        for (Inv inv : o.inventory()) {
            if (!visible(canViewTeam, inv)) continue;
            String key = inv.domain().toLowerCase(Locale.ROOT);
            UptimeCheck c = o.latest().get(latestKey(inv.domain(), inv.port()));
            List<Open> open = o.open().getOrDefault(key, List.of());
            String checkedAt = c == null ? null : c.getCheckedAt();
            String status;
            if (c == null) status = "unknown";
            else if (!open.isEmpty() || !"up".equalsIgnoreCase(c.getStatus())) status = "down";
            else if (MonitoringOverviewService.isStale(checkedAt, SCAN_INTERVAL_SECONDS, now)) status = "stale";
            else status = "up";
            total++;
            if ("down".equals(status)) down++;
            if ("stale".equals(status)) stale++;
            if ("unknown".equals(status)) unknown++;
            String level = null, since = null;
            boolean acked = !open.isEmpty();
            for (Open e : open) {
                if (rank(e.level()) > rank(level)) level = e.level();
                if (e.since() != null && (since == null || e.since().compareTo(since) < 0)) since = e.since();
                if (!e.acknowledged()) acked = false;
                if ("CRITICAL".equalsIgnoreCase(e.level())) openCritical++;
            }
            openAlerts += open.size();
            long[] st = o.stats().get(key);
            long rc = st == null ? 0 : st[0], rf = st == null ? 0 : Math.max(0, st[0] - st[1]);
            checks += rc; failed += rf;
            Long avg = st != null && st[2] >= 0 ? st[2] : null;
            if (avg != null && rc > 0) { avgSum += (double) avg * rc; avgWeight += rc; }
            if (checkedAt != null && (lastChecked == null || checkedAt.compareTo(lastChecked) > 0)) lastChecked = checkedAt;
            if (rows != null) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", TYPE);
                row.put("id", inv.id());
                row.put("name", inv.domain());
                row.put("target", inv.domain());
                row.put("team_id", inv.teamId());
                row.put("team_name", inv.teamId() == null ? null
                        : teamNames.getOrDefault(inv.teamId(), o.teamNames().get(inv.teamId())));
                row.put("active", true);
                row.put("deleted", false);
                row.put("standalone", false);
                row.put("inventory_inactive", false);
                row.put("status", status);
                row.put("last_checked_at", checkedAt);
                row.put("last_ok", c == null ? null : "up".equalsIgnoreCase(c.getStatus()));
                row.put("response_ms", c == null ? null : c.getResponseMs());
                row.put("last_error", c == null ? null : c.getError());
                row.put("interval_seconds", SCAN_INTERVAL_SECONDS);
                row.put("open_alerts", open.size());
                row.put("open_alert_level", level);
                row.put("open_since", since);
                row.put("open_acknowledged", acked);
                row.put("checks_window", rc);
                row.put("failed_window", rf);
                row.put("success_rate_window", MonitoringOverviewService.successRate(rc, rf));
                row.put("avg_response_ms_window", avg);
                row.put("group_name", inv.group());
                row.put("ug_team_id", inv.ugTeamId());
                row.put("port", inv.port());
                rows.add(row);
            }
        }
        long resolved = 0;
        for (long[] r : o.recovered()) {
            Long team = r[0] < 0 ? null : r[0];
            if (seesAllAlerts || (team != null && canViewTeam.test(team))) resolved += r[1];
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", TYPE);
        t.put("total", total); t.put("active", total); t.put("paused", 0L); t.put("deleted", 0L);
        t.put("inventory_inactive", 0L); t.put("orphans", 0L);
        t.put("down", down); t.put("stale", stale); t.put("unknown", unknown);
        t.put("checks_window", checks); t.put("failed_window", failed);
        t.put("success_rate_window", MonitoringOverviewService.successRate(checks, failed));
        t.put("avg_response_ms_window", avgWeight > 0 ? Math.round(avgSum / avgWeight) : null);
        t.put("open_alerts", openAlerts); t.put("open_critical", openCritical);
        t.put("last_checked_at", lastChecked);
        t.put("resolved_window", resolved);
        if (o.inventoryUnavailable()) t.put("unavailable", true);
        if (o.checksUnavailable()) t.put("checks_unavailable", true);
        if (o.statsUnavailable()) t.put("stats_unavailable", true);
        if (o.alertsUnavailable()) t.put("alerts_unavailable", true);
        return t;
    }

    /** Kurum geneli satırlar (durum sayfası; kapsam süzgeci izdüşümde). */
    public List<Map<String, Object>> orgRows(Map<Long, String> teamNames, int hours, boolean fresh) {
        List<Map<String, Object>> rows = new ArrayList<>();
        summarize(team -> true, true, teamNames, hours, fresh, rows);
        return rows;
    }

    /**
     * Ekran yanıtı: paylaşılan pano haritasının KOPYASI — Durum İzleme türü sona eklenir, satırlar ve toplamlar güncellenir.
     * Girdi harita (bellekteki paylaşılan kayıt) DEĞİŞTİRİLMEZ. Okuma hatası türün kendi işaretiyle görünür.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> merge(Map<String, Object> built, Predicate<Long> canViewTeam, boolean seesAllAlerts,
                                     int hours, boolean fresh) {
        if (built == null) return null;
        Map<Long, String> teamNames = teamNamesOf(built);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> type;
        try {
            type = summarize(canViewTeam, seesAllAlerts, teamNames, hours, fresh, rows);
        } catch (RuntimeException e) {
            log.warn("Durum İzleme türü panoya eklenemedi: {}", e.getClass().getSimpleName());
            return built;
        }
        Map<String, Object> out = new LinkedHashMap<>(built);
        List<Map<String, Object>> types = new ArrayList<>(built.get("types") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of());
        types.add(type);
        out.put("types", types);
        List<Map<String, Object>> monitors = new ArrayList<>(built.get("monitors") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of());
        monitors.addAll(rows);
        out.put("monitors", monitors);
        Map<String, Object> totals = new LinkedHashMap<>(built.get("totals") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
        for (String k : List.of("total", "active", "paused", "inventory_inactive", "orphans", "deleted", "down", "stale", "unknown",
                "checks_window", "failed_window", "open_alerts", "open_critical", "resolved_window")) {
            long base = totals.get(k) instanceof Number n ? n.longValue() : 0L;
            long add = type.get(k) instanceof Number n ? n.longValue() : 0L;
            totals.put(k, base + add);
        }
        totals.put("success_rate_window", MonitoringOverviewService.successRate(
                ((Number) totals.get("checks_window")).longValue(), ((Number) totals.get("failed_window")).longValue()));
        Object lc = type.get("last_checked_at");
        if (lc instanceof String s && (!(totals.get("last_checked_at") instanceof String cur) || s.compareTo(cur) > 0))
            totals.put("last_checked_at", s);
        out.put("totals", totals);
        return out;
    }

    /** Pano satırlarındaki takım adları (ek sorgu yok); Durum İzleme satırının takımı orada yoksa ad boş kalır. */
    @SuppressWarnings("unchecked")
    private static Map<Long, String> teamNamesOf(Map<String, Object> built) {
        Map<Long, String> out = new HashMap<>();
        if (built.get("monitors") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && m.get("team_id") instanceof Number id && m.get("team_name") instanceof String n)
                    out.putIfAbsent(id.longValue(), n);
            }
        }
        return out;
    }

    /** Son kontrol anahtarı: küçük harf alan adı + port (port yoksa 443 — tarama varsayılanı). */
    static String latestKey(String domain, Integer port) {
        return domain.trim().toLowerCase(Locale.ROOT) + ":" + (port == null ? 443 : port);
    }

    static boolean visible(Predicate<Long> canViewTeam, Inv inv) {
        return (inv.teamId() != null && canViewTeam.test(inv.teamId()))
                || (inv.ugTeamId() != null && canViewTeam.test(inv.ugTeamId()))
                || (inv.teamId() == null && inv.ugTeamId() == null && canViewTeam.test(null));
    }

    private static int rank(String level) {
        if (level == null) return -1;
        return switch (level.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 4;
            case "HIGH" -> 3;
            case "WARNING" -> 2;
            case "LOW" -> 1;
            default -> 0;
        };
    }
}
