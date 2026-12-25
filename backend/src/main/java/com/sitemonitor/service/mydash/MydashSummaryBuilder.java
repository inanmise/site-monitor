package com.sitemonitor.service.mydash;

import com.sitemonitor.controller.SessionScope;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.MonitoringOverviewService;
import com.sitemonitor.service.OpenAlertsSummaryService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.UserPreferencesService;
import com.sitemonitor.service.noc.NocCallLogService;
import com.sitemonitor.util.TtlMemo;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static com.sitemonitor.service.mydash.MydashSummary.AlertRow;
import static com.sitemonitor.service.mydash.MydashSummary.AlertsData;
import static com.sitemonitor.service.mydash.MydashSummary.Block;
import static com.sitemonitor.service.mydash.MydashSummary.CertRow;
import static com.sitemonitor.service.mydash.MydashSummary.CertsData;
import static com.sitemonitor.service.mydash.MydashSummary.MonitorRow;
import static com.sitemonitor.service.mydash.MydashSummary.MonitorsData;
import static com.sitemonitor.service.mydash.MydashSummary.ViewLink;

/**
 * Sabah özetinin içeriğini KİŞİNİN KENDİ oturumuyla kurar (P-D, 2026-12-25). Kaynaklar ekrandaki uçlarla AYNI servisler ve
 * AYNI kapsam kuralları: açık alarmlar = {@code /api/me/open-alerts} (alarm okuma izni; global görüntüleyici / 7-24 konsolu
 * tümü, diğerleri görüş + paylaşım takımları), izleme sağlığı = {@code /api/monitoring/overview} (izleme okuma izni),
 * sertifikalar = {@code /api/certificates} + {@code /api/stats} (izleme görüş kapsamı). Kapsam asla genişletilmez; okunamayan
 * blok {@link MydashSummary.State#UNREADABLE} olur (0 yazılmaz). Panom kutu kapsamı (R3 kutu başına takım / tür süzgeci)
 * postada UYGULANMAZ — blok kişinin tüm görüş kapsamını özetler (sayfa ve kılavuz bunu söyler).
 */
@Slf4j
@Component
public class MydashSummaryBuilder {

    static final int TOP = 5;
    static final int CERT_DAYS = 30;

    private final PermissionService permissions;
    private final OpenAlertsSummaryService openAlerts;
    private final MonitoringOverviewService overview;
    private final CertificateService certificates;
    private final UserPreferencesService preferences;
    private NocCallLogService nocCallLog;

    public MydashSummaryBuilder(PermissionService permissions, OpenAlertsSummaryService openAlerts,
                                MonitoringOverviewService overview, CertificateService certificates,
                                UserPreferencesService preferences) {
        this.permissions = permissions;
        this.openAlerts = openAlerts;
        this.overview = overview;
        this.certificates = certificates;
        this.preferences = preferences;
    }

    @Autowired(required = false)
    void setNocCallLog(NocCallLogService nocCallLog) { this.nocCallLog = nocCallLog; }

    /** Seçilebilir pano: kimlik + ad (ad null = ana pano, adsız). */
    public record BoardOption(String id, String name) { }

    /** Seçilen panonun kutuları. */
    record Board(String name, boolean fallback, List<String> types) { }

    /** Kişinin panoları (ana pano + ek panolar; takım panoları seçilemez — kişinin kendi düzeni değil). */
    public static List<BoardOption> boards(Map<String, Object> prefs) {
        List<BoardOption> out = new ArrayList<>();
        Map<?, ?> main = prefs == null ? null : prefs.get(UserPreferencesService.DASHBOARD) instanceof Map<?, ?> m ? m : null;
        out.add(new BoardOption(UserPreferencesService.MAIN_DASHBOARD_ID, main == null ? null : str(main.get("name"))));
        if (main != null && main.get(UserPreferencesService.DASHBOARDS_KEY) instanceof List<?> extras) {
            int n = 0;
            for (Object o : extras) {
                if (++n > UserPreferencesService.MAX_DASHBOARDS) break;
                if (o instanceof Map<?, ?> b && b.get("id") instanceof String id
                        && MydashMailRules.DASHBOARD_ID.matcher(id).matches()
                        && !UserPreferencesService.MAIN_DASHBOARD_ID.equals(id)
                        && !id.startsWith(UserPreferencesService.TEAM_DASHBOARD_PREFIX)) {
                    out.add(new BoardOption(id, str(b.get("name"))));
                }
            }
        }
        return out;
    }

    /** İstenen pano (yoksa / takım panosuysa ana pano + {@code fallback}); kutusu olmayan ana pano = varsayılan düzen. */
    static Board board(Map<String, Object> prefs, String dashboardId) {
        Map<?, ?> main = prefs == null ? null : prefs.get(UserPreferencesService.DASHBOARD) instanceof Map<?, ?> m ? m : null;
        String want = dashboardId == null || dashboardId.isBlank() ? UserPreferencesService.MAIN_DASHBOARD_ID : dashboardId;
        if (!UserPreferencesService.MAIN_DASHBOARD_ID.equals(want) && main != null
                && main.get(UserPreferencesService.DASHBOARDS_KEY) instanceof List<?> extras) {
            for (Object o : extras) {
                if (o instanceof Map<?, ?> b && want.equals(b.get("id"))) {
                    return new Board(str(b.get("name")), false, typesOf(b.get("widgets"), List.of()));
                }
            }
        }
        boolean fallback = !UserPreferencesService.MAIN_DASHBOARD_ID.equals(want);
        if (main == null) return new Board(null, fallback, MydashMailRules.DEFAULT_TYPES);
        return new Board(str(main.get("name")), fallback,
                main.containsKey("widgets") ? typesOf(main.get("widgets"), MydashMailRules.DEFAULT_TYPES) : MydashMailRules.DEFAULT_TYPES);
    }

    private static List<String> typesOf(Object widgets, List<String> whenMissing) {
        if (!(widgets instanceof List<?> list)) return whenMissing;
        List<String> out = new ArrayList<>();
        int n = 0;
        for (Object o : list) {
            if (++n > 100) break;
            if (o instanceof Map<?, ?> w && w.get("type") instanceof String t && !t.isBlank()) out.add(t);
        }
        return out;
    }

    private static String str(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * Özeti kurar.
     *
     * @param session kişinin oturumu ({@link MydashSessionFactory#forUser}) — izinler ve kapsam buradan
     * @param base    uygulama kök adresi ({@link MydashMailRules#base}); null → görünüm bağlantısı yazılmaz
     */
    public MydashSummary build(HttpSession session, long userId, String dashboardId, List<MydashMailRules.ViewRef> views, String base) {
        Map<String, Object> prefs;
        try {
            prefs = preferences.get(userId).prefs();
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: tercihler okunamadı (kişi {}): {}", userId, e.toString());
            prefs = null;
        }
        Board board = board(prefs, dashboardId);
        boolean wantAlerts = false, wantMonitors = false, wantCerts = false;
        int other = 0;
        for (String t : board.types()) {
            if (MydashMailRules.ALERT_WIDGETS.contains(t)) wantAlerts = true;
            else if (MydashMailRules.MONITOR_WIDGETS.contains(t)) wantMonitors = true;
            else if (MydashMailRules.CERT_WIDGETS.contains(t)) wantCerts = true;
            else other++;
        }
        Block<AlertsData> alerts = wantAlerts ? alerts(session) : null;
        Block<MonitorsData> monitors = wantMonitors ? monitors(session) : null;
        Block<CertsData> certs = wantCerts ? certs(session) : null;
        List<ViewLink> links = new ArrayList<>();
        int missing = 0;
        if (views != null && !views.isEmpty()) {
            Map<?, ?> saved = prefs != null && prefs.get(UserPreferencesService.SAVED_VIEWS) instanceof Map<?, ?> sv ? sv : null;
            for (MydashMailRules.ViewRef ref : views) {
                Map<?, ?> params = paramsOf(saved, ref);
                if (params == null) { missing++; continue; }
                Map<String, Object> p = new LinkedHashMap<>();
                params.forEach((k, v) -> { if (k instanceof String ks) p.put(ks, v); });
                links.add(new ViewLink(ref.list(), ref.name(), MydashMailRules.viewUrl(base, ref.list(), p)));
            }
        }
        return new MydashSummary(board.name(), board.fallback(), alerts, monitors, certs, other, links, missing);
    }

    /** Kayıtlı görünümün parametreleri; görünüm (ya da liste) artık yoksa {@code null}. */
    static Map<?, ?> paramsOf(Map<?, ?> saved, MydashMailRules.ViewRef ref) {
        if (saved == null || ref == null || !MydashMailRules.VIEW_LISTS.contains(ref.list())) return null;
        if (!(saved.get(ref.list()) instanceof List<?> list)) return null;
        for (Object o : list) {
            if (o instanceof Map<?, ?> v && ref.name().equals(v.get("name"))) {
                return v.get("params") instanceof Map<?, ?> p ? p : Map.of();
            }
        }
        return null;
    }

    // ── Açık alarmlar ───────────────────────────────────────────────────────────────────────────────────────────────

    Block<AlertsData> alerts(HttpSession session) {
        if (!permissions.allows(session, "alerts.read", "view")) return Block.noAccess();
        try {
            boolean seesAll = SessionScope.isGlobalViewer(session) || (nocCallLog != null && nocCallLog.seesAllAlerts(session));
            Map<String, Object> data = openAlerts.cached(seesAll, SessionScope.viewTeamIdsWithGrants(session), false);
            return Block.ok(alertsOf(data));
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: açık alarmlar okunamadı: {}", e.toString());
            return Block.unreadable();
        }
    }

    static AlertsData alertsOf(Map<String, Object> data) {
        long total = num(data.get("total"));
        long critical = 0, high = 0, warning = 0, unacked = 0;
        List<AlertRow> rows = new ArrayList<>();
        if (data.get("tabs") instanceof Map<?, ?> tabs) {
            for (Map.Entry<?, ?> e : tabs.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> tab)) continue;
                String page = String.valueOf(e.getKey());
                unacked += num(tab.get("unacked"));
                if (tab.get("levels") instanceof Map<?, ?> lv) {
                    critical += num(lv.get("critical"));
                    high += num(lv.get("high"));
                    warning += num(lv.get("warning"));
                }
                if (tab.get("items") instanceof List<?> items) {
                    for (Object o : items) {
                        if (o instanceof Map<?, ?> it) {
                            rows.add(new AlertRow(page, str(it.get("domain")), str(it.get("alert_level")),
                                    str(it.get("created_at")), Boolean.TRUE.equals(it.get("acknowledged"))));
                        }
                    }
                }
            }
        }
        rows.sort(Comparator.comparingInt((AlertRow r) -> levelRank(r.level()))
                .thenComparing(AlertRow::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return new AlertsData(total, critical, high, warning, unacked, List.copyOf(rows.subList(0, Math.min(TOP, rows.size()))));
    }

    static int levelRank(String level) {
        if (level == null) return 3;
        return switch (level) {
            case "CRITICAL" -> 0;
            case "HIGH" -> 1;
            case "WARNING" -> 2;
            default -> 3;
        };
    }

    // ── İzleme sağlığı ──────────────────────────────────────────────────────────────────────────────────────────────

    Block<MonitorsData> monitors(HttpSession session) {
        if (!permissions.allows(session, "monitoring.read", "view")) return Block.noAccess();
        try {
            boolean global = SessionScope.seesAllMonitoring(session);
            String scopeKey = TtlMemo.scopeKey(global, SessionScope.viewTeamIdsWithGrants(session));
            Predicate<Long> canView = teamId -> SessionScope.canViewMonitoring(session, teamId);
            Map<String, Object> data = overview.build(scopeKey, canView, global, 24);
            if (data == null) return Block.unreadable();
            return Block.ok(monitorsOf(data));
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: izleme özeti okunamadı: {}", e.toString());
            return Block.unreadable();
        }
    }

    static MonitorsData monitorsOf(Map<String, Object> data) {
        Map<?, ?> totals = data.get("totals") instanceof Map<?, ?> t ? t : Map.of();
        boolean partial = Boolean.TRUE.equals(data.get("alerts_unavailable"));
        if (data.get("types") instanceof List<?> types) {
            for (Object o : types) {
                if (o instanceof Map<?, ?> ty && (Boolean.TRUE.equals(ty.get("unavailable"))
                        || Boolean.TRUE.equals(ty.get("checks_unavailable")) || Boolean.TRUE.equals(ty.get("stats_unavailable")))) {
                    partial = true;
                }
            }
        }
        List<MonitorRow> rows = new ArrayList<>();
        if (data.get("monitors") instanceof List<?> monitors) {
            for (Object o : monitors) {
                if (!(o instanceof Map<?, ?> m)) continue;
                if (!Boolean.TRUE.equals(m.get("active")) || Boolean.TRUE.equals(m.get("deleted"))
                        || Boolean.TRUE.equals(m.get("inventory_inactive"))) continue;
                String status = str(m.get("status"));
                if (!"down".equals(status) && !"stale".equals(status)) continue;
                rows.add(new MonitorRow(str(m.get("type")), str(m.get("name")), status, str(m.get("team_name"))));
            }
        }
        rows.sort(Comparator.comparingInt((MonitorRow r) -> "down".equals(r.status()) ? 0 : 1)
                .thenComparing(MonitorRow::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        Double rate = totals.get("success_rate_window") instanceof Number n ? n.doubleValue() : null;
        return new MonitorsData(num(totals.get("active")), num(totals.get("down")), num(totals.get("stale")),
                num(totals.get("unknown")), rate, List.copyOf(rows.subList(0, Math.min(TOP, rows.size()))), partial);
    }

    // ── Sertifikalar ────────────────────────────────────────────────────────────────────────────────────────────────

    Block<CertsData> certs(HttpSession session) {
        try {
            List<Long> scope = SessionScope.monitoringViewTeamIds(session);
            Map<String, Object> stats = certificates.getStatsForTeams(scope);
            List<CertificateDto> latest = certificates.getAllLatestForTeams(scope);
            if (stats == null || latest == null) return Block.unreadable();
            return Block.ok(certsOf(stats, latest));
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: sertifikalar okunamadı: {}", e.toString());
            return Block.unreadable();
        }
    }

    static CertsData certsOf(Map<String, Object> stats, List<CertificateDto> latest) {
        List<CertRow> rows = new ArrayList<>();
        for (CertificateDto c : latest) {
            if (c == null || c.getDaysRemaining() == null || c.getDaysRemaining() > CERT_DAYS) continue;
            rows.add(new CertRow(c.getDomain(), c.getDaysRemaining(), c.getTeamName()));
        }
        rows.sort(Comparator.comparing(CertRow::daysRemaining)
                .thenComparing(CertRow::domain, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return new CertsData(num(stats.get("total_certificates")), num(stats.get("expired")),
                num(stats.get("expiring_in_7_days")), num(stats.get("expiring_in_30_days")), num(stats.get("error_count")),
                List.copyOf(rows.subList(0, Math.min(TOP, rows.size()))));
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
