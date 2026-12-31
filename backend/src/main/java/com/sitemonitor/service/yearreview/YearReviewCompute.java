package com.sitemonitor.service.yearreview;

import com.sitemonitor.service.AvailabilityPolicy;
import com.sitemonitor.service.ReleaseIndexService;
import com.sitemonitor.service.RenewalForecastService;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.service.loginstats.LoginChannel;
import com.sitemonitor.service.report.executive.YearRenewalCounter;
import com.sitemonitor.service.retention.RetentionCatalog;
import com.sitemonitor.service.retention.RetentionService;
import com.sitemonitor.util.AvailabilityMath;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * YIL ÖZETİ hesaplaması (2026-12-31) — bir İstanbul takvim yılının kurum geneli rakamları.
 *
 * <h2>Kurallar</h2>
 * <ul>
 *   <li>Her rakamın TEK tanımı vardır ve yanıtta kapsamıyla gelir (ör. denetim kaydının tutulduğu ilk gün, ekran kullanımının
 *       kapsadığı günler). Bir bölüm okunamazsa {@code state: "unreadable"} döner (sıfır ya da "sorun yok" asla); bölümün
 *       içindeki tek bir değer okunamazsa değer {@code null} ve {@code errors} haritasında adı geçer.</li>
 *   <li>Satır başına sorgu YOK: her bölüm gruplanmış, sınırlı sorgular kullanır; her deyimin {@link #QUERY_TIMEOUT_SECONDS}
 *       sn sorgu zaman aşımı vardır (kendi {@code JdbcTemplate}'i — paylaşılan şablona dokunulmaz).</li>
 *   <li>Zaman: veritabanı damgaları UTC metindir; gün / ay / saat İstanbul'a (UTC+3) çevrilerek sayılır. İstanbul günüyle
 *       saklanan tablolar ({@code page_usage_monthly}, nöbet günleri) doğrudan gün metniyle süzülür.</li>
 *   <li>Kişi verisi: en çok giriş yapan kullanıcılar SUNUCUDA maskelenir ({@link YearReviewMask}); tam ad / e-posta /
 *       sicil hiçbir alanda dönmez.</li>
 * </ul>
 */
@Slf4j
@Service
public class YearReviewCompute {

    public static final int QUERY_TIMEOUT_SECONDS = 15;
    static final int LOGIN_ROW_CAP = 500_000;
    static final int ALARM_ROW_CAP = 300_000;
    static final int REPORT_ROW_CAP = 100_000;
    static final int TOP_USERS = 10;
    static final int TOP_SCREENS = 10;
    static final int TOP_ALARM_TYPES = 8;
    /** Ekran süresi tahmini: istemci her 15 sn'de bir ping atar ({@code PageUsageService.PING_SECONDS}). */
    static final int PING_SECONDS = 15;

    /** İzleme türü → tablo (sıra = arayüz sırası; adlar kalıcı). Sertifika envanteri ayrıca sayılır. */
    static final Map<String, String> MONITOR_TABLES;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("http", "http_monitors");
        m.put("keyword", "keyword_monitors");
        m.put("page", "page_monitors");
        m.put("pagespeed", "pagespeed_monitors");
        m.put("ping", "ping_monitors");
        m.put("port", "port_monitors");
        m.put("dns", "dns_monitors");
        m.put("domain", "domain_monitors");
        m.put("scripted", "scripted_monitors");
        m.put("dbquery", "dbquery_monitors");
        m.put("heartbeat", "heartbeat_monitors");
        MONITOR_TABLES = Collections.unmodifiableMap(m);
    }

    /** Giriş kanalları (yanıt sırası) + yöntemi okunamayan satırlar. */
    static final List<String> METHOD_KEYS = List.of("LDAP", "LOCAL", "OTP_PUSH", "OTP_EMAIL", "REMEMBER_ME", "UNKNOWN");

    private static final String METHOD_CASE = "CASE"
            + " WHEN detail LIKE '%\"method\":\"LDAP\"%' THEN 'LDAP'"
            + " WHEN detail LIKE '%\"method\":\"LOCAL\"%' OR detail LIKE '%\"method\":\"PASSWORD\"%' THEN 'LOCAL'"
            + " WHEN detail LIKE '%\"method\":\"OTP_PUSH\"%' THEN 'OTP_PUSH'"
            + " WHEN detail LIKE '%\"method\":\"OTP_EMAIL\"%' THEN 'OTP_EMAIL'"
            + " WHEN detail LIKE '%\"method\":\"REMEMBER_ME\"%' THEN 'REMEMBER_ME'"
            + " ELSE 'NONE' END";

    static final String SQL_LOGINS = "SELECT a, h, m, COUNT(*) AS n FROM (SELECT actor AS a, SUBSTRING(event_time, 1, 13) AS h, "
            + METHOD_CASE + " AS m FROM audit_log WHERE event_type = 'LOGIN' AND actor IS NOT NULL "
            + "AND event_time >= ? AND event_time < ?) x GROUP BY a, h, m LIMIT ?";
    static final String SQL_FIRST_LOGINS = "SELECT a, MIN(t) FROM (SELECT actor AS a, event_time AS t FROM audit_log "
            + "WHERE event_type = 'LOGIN' AND actor IS NOT NULL AND event_time < ?) x GROUP BY a ORDER BY a LIMIT ?";
    static final String SQL_AUDIT_FROM = "SELECT MIN(event_time) FROM audit_log WHERE event_type = 'LOGIN'";
    static final String SQL_USERS = "SELECT username, auth_source, team_id, active FROM app_users";
    static final String SQL_TEAMS = "SELECT id, name, active FROM teams";

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired(required = false)
    private ReleaseIndexService releases;
    @Autowired(required = false)
    private RenewalForecastService renewalForecast;
    @Autowired(required = false)
    private AvailabilityPolicy availabilityPolicy;
    @Autowired(required = false)
    private RetentionService retentionService;

    @Autowired
    public YearReviewCompute(JdbcTemplate base) {
        this(base, Clock.systemUTC());
    }

    YearReviewCompute(JdbcTemplate base, Clock clock) {
        this.jdbc = EvalStateSql.withQueryTimeout(base, QUERY_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    void setReleases(ReleaseIndexService r) { this.releases = r; }
    void setRenewalForecast(RenewalForecastService r) { this.renewalForecast = r; }
    void setAvailabilityPolicy(AvailabilityPolicy p) { this.availabilityPolicy = p; }
    void setRetentionService(RetentionService r) { this.retentionService = r; }

    /** Satır sınırları (testler küçük değer verir; üretimde sabitler). */
    private int loginRowCap = LOGIN_ROW_CAP;
    private int reportRowCap = REPORT_ROW_CAP;

    void setRowCaps(int login, int report) {
        this.loginRowCap = login;
        this.reportRowCap = report;
    }

    /** Bir yılın bütün bölümleri. Yıl bugün sürüyorsa {@code live: true} ve gelecek aylar {@code null}. */
    public Map<String, Object> compute(int year) {
        Instant now = clock.instant();
        YearReviewPeriod p = new YearReviewPeriod(year);
        boolean live = YearReviewPeriod.currentYear(now) == year;
        Ctx ctx = new Ctx(p, now, live);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("year", year);
        out.put("live", live);
        out.put("computed_at", YearReviewPeriod.ISO.format(now) + "Z");
        Map<String, Object> period = new LinkedHashMap<>();
        period.put("from", p.firstDay());
        period.put("to", p.lastDay());
        period.put("through", live ? now.atZone(YearReviewPeriod.ZONE).toLocalDate().toString() : p.lastDay());
        out.put("period", period);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("usage", section("usage", () -> usage(ctx)));
        s.put("screens", section("screens", () -> screens(ctx)));
        s.put("monitoring", section("monitoring", () -> monitoring(ctx)));
        s.put("alarms", section("alarms", () -> alarms(ctx)));
        s.put("notifications", section("notifications", () -> notifications(ctx)));
        s.put("certificates", section("certificates", () -> certificates(ctx)));
        s.put("processes", section("processes", () -> processes(ctx)));
        s.put("thanks", section("thanks", () -> thanks(ctx)));
        s.put("product", section("product", () -> product(ctx)));
        out.put("sections", s);
        return out;
    }

    // ── Kullanım ────────────────────────────────────────────────────────────────

    Map<String, Object> usage(Ctx ctx) {
        YearReviewPeriod p = ctx.period;
        List<Object[]> rows = jdbc.query(SQL_LOGINS, (rs, i) -> new Object[]{rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getLong(4)}, p.fromUtc(), p.toUtc(), loginRowCap + 1);
        boolean truncated = rows.size() > loginRowCap;
        if (truncated) rows = rows.subList(0, loginRowCap);
        Map<String, UserRow> users = ctx.users();
        long sessions = 0;
        long estimated = 0;
        Map<String, Long> perUser = new HashMap<>();
        Map<String, Long> methods = new LinkedHashMap<>();
        for (String k : METHOD_KEYS) methods.put(k, 0L);
        long[][] heat = new long[7][24];
        long[] monthSessions = new long[12];
        List<Set<String>> monthUsers = new ArrayList<>();
        for (int i = 0; i < 12; i++) monthUsers.add(new HashSet<>());
        Map<LocalDate, Long> perDay = new TreeMap<>();
        for (Object[] r : rows) {
            String user = lower((String) r[0]);
            LocalDateTime local = YearReviewPeriod.local((String) r[1]);
            long n = (Long) r[3];
            if (user == null || !p.contains(local)) continue;
            sessions += n;
            perUser.merge(user, n, Long::sum);
            String m = (String) r[2];
            if (m == null || "NONE".equals(m)) {
                UserRow u = users == null ? null : users.get(user);
                m = u == null ? "UNKNOWN" : LoginChannel.ofAccountSource(u.authSource).name();
                if (u != null) estimated += n;
            }
            methods.merge(methods.containsKey(m) ? m : "UNKNOWN", n, Long::sum);
            heat[local.getDayOfWeek().getValue() - 1][local.getHour()] += n;
            int mo = local.getMonthValue() - 1;
            monthSessions[mo] += n;
            monthUsers.get(mo).add(user);
            perDay.merge(local.toLocalDate(), n, Long::sum);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        out.put("users", perUser.size());
        out.put("sessions", sessions);
        out.put("avg_sessions", perUser.isEmpty() ? null : round1((double) sessions / perUser.size()));
        LocalDate busiest = null;
        long busiestN = 0;
        for (Map.Entry<LocalDate, Long> e : perDay.entrySet()) {
            if (e.getValue() > busiestN) { busiest = e.getKey(); busiestN = e.getValue(); }
        }
        if (busiest != null) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("day", busiest.toString());
            b.put("weekday", busiest.getDayOfWeek().getValue());
            b.put("sessions", busiestN);
            out.put("busiest_day", b);
        } else {
            out.put("busiest_day", null);
        }
        // İlk kez giren kullanıcılar (denetim kaydının tutulduğu ilk günden beri).
        int[] newByMonth = null;
        String auditFrom = null;
        try {
            auditFrom = istanbulDay(jdbc.queryForObject(SQL_AUDIT_FROM, String.class));
            List<Object[]> firsts = jdbc.query(SQL_FIRST_LOGINS, (rs, i) -> new Object[]{rs.getString(1), rs.getString(2)},
                    p.toUtc(), loginRowCap + 1);
            // Sınır + 1 okunur: sınır aşıldıysa bazı kullanıcıların ilk girişi okunmadı — yeni kullanıcı sayısı alt sınırdır.
            if (firsts.size() > loginRowCap) {
                firsts = firsts.subList(0, loginRowCap);
                out.put("new_users_truncated", true);
            }
            Map<String, String> firstOf = new HashMap<>();
            for (Object[] f : firsts) {
                String u = lower((String) f[0]);
                if (u == null || f[1] == null) continue;
                firstOf.merge(u, (String) f[1], (x, y) -> x.compareTo(y) <= 0 ? x : y);
            }
            newByMonth = new int[12];
            for (String t : firstOf.values()) {
                LocalDateTime l = YearReviewPeriod.local(t);
                if (p.contains(l)) newByMonth[l.getMonthValue() - 1]++;
            }
        } catch (RuntimeException e) {
            errors.put("new_users", e.getClass().getSimpleName());
        }
        out.put("audit_from", auditFrom);
        List<Map<String, Object>> monthly = new ArrayList<>();
        long newTotal = 0;
        for (int i = 0; i < 12; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", monthKey(ctx.period.year(), i));
            boolean future = ctx.futureMonth(i);
            m.put("users", future ? null : monthUsers.get(i).size());
            m.put("sessions", future ? null : monthSessions[i]);
            m.put("new_users", future || newByMonth == null ? null : newByMonth[i]);
            if (newByMonth != null && !future) newTotal += newByMonth[i];
            monthly.add(m);
        }
        out.put("monthly", monthly);
        out.put("new_users_total", newByMonth == null ? null : newTotal);
        out.put("methods", methods);
        out.put("methods_estimated", estimated);
        List<List<Long>> heatmap = new ArrayList<>();
        for (long[] d : heat) {
            List<Long> row = new ArrayList<>(24);
            for (long v : d) row.add(v);
            heatmap.add(row);
        }
        out.put("heatmap", heatmap);
        // En çok giriş yapan 10 kişi — maskeli ad + takım adı.
        Map<Long, String> teams = safeTeams(ctx, errors);
        List<Map.Entry<String, Long>> ranked = new ArrayList<>(perUser.entrySet());
        ranked.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (Map.Entry<String, Long> e : ranked.subList(0, Math.min(TOP_USERS, ranked.size()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user", YearReviewMask.mask(e.getKey()));
            UserRow u = users == null ? null : users.get(e.getKey());
            m.put("team", u == null || u.teamId == null || teams == null ? null : teams.get(u.teamId));
            m.put("sessions", e.getValue());
            top.add(m);
        }
        out.put("top_users", top);
        // Takım başına etkin kullanıcı oranı (birincil takım; etkin üyeler).
        if (users != null && teams != null) {
            Map<Long, int[]> perTeam = new HashMap<>();
            for (Map.Entry<String, UserRow> e : users.entrySet()) {
                UserRow u = e.getValue();
                if (!u.active || u.teamId == null || !teams.containsKey(u.teamId)) continue;
                int[] c = perTeam.computeIfAbsent(u.teamId, k -> new int[2]);
                c[0]++;
                if (perUser.containsKey(e.getKey())) c[1]++;
            }
            List<Map<String, Object>> tr = new ArrayList<>();
            for (Map.Entry<Long, int[]> e : perTeam.entrySet()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("team", teams.get(e.getKey()));
                m.put("members", e.getValue()[0]);
                m.put("active", e.getValue()[1]);
                m.put("pct", e.getValue()[0] == 0 ? null : round1(100.0 * e.getValue()[1] / e.getValue()[0]));
                tr.add(m);
            }
            tr.sort(Comparator.<Map<String, Object>, Integer>comparing(m -> (Integer) m.get("active")).reversed()
                    .thenComparing(m -> String.valueOf(m.get("team"))));
            out.put("teams", tr);
        } else {
            out.put("teams", null);
            errors.putIfAbsent("teams", "unreadable");
        }
        out.put("truncated", truncated);
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Ekran kullanımı ─────────────────────────────────────────────────────────

    Map<String, Object> screens(Ctx ctx) {
        int y = ctx.period.year();
        List<Object[]> rows = jdbc.query("SELECT usage_month, tab, person_days, pings, unique_users, first_day, last_day "
                        + "FROM page_usage_monthly WHERE usage_month >= ? AND usage_month <= ?",
                (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getInt(5),
                        rs.getString(6), rs.getString(7)}, y + "-01", y + "-12");
        Map<String, Object> out = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            out.put("state", "empty");
            return out;
        }
        Map<String, long[]> perTab = new HashMap<>();
        Integer[] monthPeople = new Integer[12];
        long totalDays = 0;
        long totalPings = 0;
        String first = null, last = null;
        for (Object[] r : rows) {
            String month = (String) r[0];
            String tab = (String) r[1];
            int mi = monthIndex(month);
            if (mi < 0) continue;
            first = minStr(first, (String) r[5]);
            last = maxStr(last, (String) r[6]);
            if ("*".equals(tab)) {
                monthPeople[mi] = (Integer) r[4];
                continue;
            }
            long[] c = perTab.computeIfAbsent(tab, k -> new long[3]);
            c[0] += (Long) r[2];
            c[1] += (Long) r[3];
            c[2] = Math.max(c[2], (Integer) r[4]);
            totalDays += (Long) r[2];
            totalPings += (Long) r[3];
        }
        List<Map.Entry<String, long[]>> ranked = new ArrayList<>(perTab.entrySet());
        ranked.sort(Comparator.<Map.Entry<String, long[]>>comparingLong(e -> e.getValue()[0]).reversed()
                .thenComparing(Map.Entry::getKey));
        List<Map<String, Object>> top = new ArrayList<>();
        for (Map.Entry<String, long[]> e : ranked.subList(0, Math.min(TOP_SCREENS, ranked.size()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tab", e.getKey());
            m.put("visits", e.getValue()[0]);
            m.put("hours", round1(e.getValue()[1] * PING_SECONDS / 3600.0));
            m.put("people", e.getValue()[2]);
            top.add(m);
        }
        List<Map<String, Object>> monthly = new ArrayList<>();
        int peak = 0;
        for (int i = 0; i < 12; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", monthKey(y, i));
            m.put("people", monthPeople[i]);
            if (monthPeople[i] != null) peak = Math.max(peak, monthPeople[i]);
            monthly.add(m);
        }
        out.put("state", "ok");
        out.put("covered_from", first);
        out.put("covered_to", last);
        out.put("screens_used", perTab.size());
        out.put("visits", totalDays);
        out.put("hours", round1(totalPings * PING_SECONDS / 3600.0));
        out.put("peak_people", peak);
        out.put("top", top);
        out.put("monthly", monthly);
        return out;
    }

    // ── İzleme ──────────────────────────────────────────────────────────────────

    Map<String, Object> monitoring(Ctx ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        List<Map<String, Object>> types = new ArrayList<>();
        long total = 0, active = 0;
        boolean complete = true;
        for (Map.Entry<String, String> e : MONITOR_TABLES.entrySet()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("type", e.getKey());
            try {
                long[] c = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(CASE WHEN active = TRUE THEN 1 ELSE 0 END), 0) "
                        + "FROM " + e.getValue(), (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)});
                t.put("total", c[0]);
                t.put("active", c[1]);
                total += c[0];
                active += c[1];
            } catch (RuntimeException ex) {
                t.put("total", null);
                t.put("active", null);
                errors.put(e.getKey(), ex.getClass().getSimpleName());
                complete = false;
            }
            types.add(t);
        }
        Map<String, Object> cert = new LinkedHashMap<>();
        cert.put("type", "cert");
        try {
            long[] c = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(CASE WHEN active = TRUE THEN 1 ELSE 0 END), 0) "
                    + "FROM certificate_inventory", (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)});
            cert.put("total", c[0]);
            cert.put("active", c[1]);
            total += c[0];
            active += c[1];
        } catch (RuntimeException ex) {
            cert.put("total", null);
            cert.put("active", null);
            errors.put("cert", ex.getClass().getSimpleName());
            complete = false;
        }
        types.add(cert);
        out.put("types", types);
        out.put("total", total);
        out.put("active", active);
        out.put("complete", complete);
        // Kontroller + erişilebilirlik — günlük özet. monitor_check_daily günleri UTC günleridir (saatlik roll-up'tan
        // UTC tarihine göre toplanır); İstanbul yılıyla 3 saatlik kayma kabul edildi, ekran bunu not olarak söyler
        // ("İzleme sayıları UTC günlerine göre"). Hesap değişmez.
        int y = ctx.period.year();
        try {
            List<Object[]> rows = jdbc.query("SELECT t, mo, SUM(tc), SUM(uc), SUM(mc), SUM(mu) FROM (SELECT monitor_type AS t, "
                            + "SUBSTRING(day, 1, 7) AS mo, total_checks AS tc, up_checks AS uc, COALESCE(maint_checks, 0) AS mc, "
                            + "COALESCE(maint_up, 0) AS mu FROM monitor_check_daily WHERE day >= ? AND day <= ?) x GROUP BY t, mo",
                    (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                            rs.getLong(6)}, y + "-01-01", y + "-12-31");
            boolean exclude = availabilityPolicy != null && availabilityPolicy.excludeMaintenance();
            long checks = 0, aTotal = 0, aUp = 0;
            long[] monthChecks = new long[12];
            Map<String, long[]> perType = new TreeMap<>();
            for (Object[] r : rows) {
                String type = (String) r[0];
                int mi = monthIndex((String) r[1]);
                long tc = (Long) r[2], uc = (Long) r[3], mc = (Long) r[4], mu = (Long) r[5];
                checks += tc;
                if (mi >= 0) monthChecks[mi] += tc;
                long[] pt = perType.computeIfAbsent(type == null ? "?" : type, k -> new long[3]);
                pt[0] += tc;
                if ("heartbeat".equals(type)) continue;
                long t = exclude ? tc - mc : tc;
                long u = exclude ? uc - mu : uc;
                aTotal += Math.max(0, t);
                aUp += Math.max(0, u);
                pt[1] += Math.max(0, t);
                pt[2] += Math.max(0, u);
            }
            out.put("checks", checks);
            out.put("utc_days", true);
            out.put("availability_pct", AvailabilityMath.pct(aTotal, aUp, 2));
            out.put("maintenance_excluded", exclude);
            List<Map<String, Object>> monthly = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("month", monthKey(y, i));
                m.put("checks", ctx.futureMonth(i) ? null : monthChecks[i]);
                monthly.add(m);
            }
            out.put("checks_monthly", monthly);
            List<Map<String, Object>> byType = new ArrayList<>();
            for (Map.Entry<String, long[]> e : perType.entrySet()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", e.getKey());
                m.put("checks", e.getValue()[0]);
                m.put("availability_pct", "heartbeat".equals(e.getKey()) ? null
                        : AvailabilityMath.pct(e.getValue()[1], e.getValue()[2], 2));
                byType.add(m);
            }
            out.put("checks_by_type", byType);
        } catch (RuntimeException ex) {
            out.put("checks", null);
            out.put("availability_pct", null);
            errors.put("checks", ex.getClass().getSimpleName());
        }
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Alarmlar ────────────────────────────────────────────────────────────────

    Map<String, Object> alarms(Ctx ctx) {
        YearReviewPeriod p = ctx.period;
        List<Object[]> rows = jdbc.query("SELECT alert_type, alert_level, created_at, acknowledged_at, resolved_at, "
                        + "resolved_silently FROM alert_events WHERE created_at >= ? AND created_at < ? LIMIT ?",
                (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getObject(6)}, p.fromUtc(), p.toUtc(), ALARM_ROW_CAP + 1);
        boolean truncated = rows.size() > ALARM_ROW_CAP;
        if (truncated) rows = rows.subList(0, ALARM_ROW_CAP);
        Map<String, Long> byLevel = new LinkedHashMap<>();
        byLevel.put("CRITICAL", 0L);
        byLevel.put("HIGH", 0L);
        byLevel.put("WARNING", 0L);
        Map<String, Long> byType = new HashMap<>();
        long[] monthly = new long[12];
        List<Long> mtta = new ArrayList<>();
        List<Long> mttr = new ArrayList<>();
        for (Object[] r : rows) {
            String level = r[1] == null ? "WARNING" : ((String) r[1]).toUpperCase(Locale.ROOT);
            byLevel.merge(byLevel.containsKey(level) ? level : "WARNING", 1L, Long::sum);
            byType.merge(r[0] == null ? "?" : (String) r[0], 1L, Long::sum);
            LocalDateTime l = YearReviewPeriod.local((String) r[2]);
            if (l != null && p.contains(l)) monthly[l.getMonthValue() - 1]++;
            Instant c = YearReviewPeriod.instant((String) r[2]);
            Instant ack = YearReviewPeriod.instant((String) r[3]);
            Instant res = YearReviewPeriod.instant((String) r[4]);
            if (c != null && ack != null && !ack.isBefore(c)) mtta.add(ChronoUnit.SECONDS.between(c, ack));
            boolean silent = Boolean.TRUE.equals(asBool(r[5]));
            if (c != null && res != null && !silent && !res.isBefore(c)) mttr.add(ChronoUnit.SECONDS.between(c, res));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        out.put("opened", rows.size());
        try {
            out.put("closed", jdbc.queryForObject("SELECT COUNT(*) FROM alert_events WHERE resolved = TRUE "
                    + "AND resolved_at >= ? AND resolved_at < ?", Long.class, p.fromUtc(), p.toUtc()));
        } catch (RuntimeException ex) {
            out.put("closed", null);
            errors.put("closed", ex.getClass().getSimpleName());
        }
        out.put("by_level", byLevel);
        List<Map.Entry<String, Long>> ranked = new ArrayList<>(byType.entrySet());
        ranked.sort(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (Map.Entry<String, Long> e : ranked.subList(0, Math.min(TOP_ALARM_TYPES, ranked.size()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", e.getKey());
            m.put("count", e.getValue());
            top.add(m);
        }
        out.put("top_types", top);
        out.put("monthly", monthlyList(ctx, monthly, "opened"));
        out.put("mtta_minutes", minutes(median(mtta)));
        out.put("mtta_avg_minutes", minutes(avg(mtta)));
        out.put("mtta_sample", mtta.size());
        out.put("mttr_minutes", minutes(median(mttr)));
        out.put("mttr_avg_minutes", minutes(avg(mttr)));
        out.put("mttr_sample", mttr.size());
        out.put("covered_from", istanbulDay(optionalString("SELECT MIN(created_at) FROM alert_events", errors, "covered_from")));
        out.put("truncated", truncated);
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Bildirimler ─────────────────────────────────────────────────────────────

    Map<String, Object> notifications(Ctx ctx) {
        YearReviewPeriod p = ctx.period;
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        out.put("email", optionalLong("SELECT COUNT(*) FROM notification_logs WHERE email_status = 'SENT' "
                + "AND sent_at >= ? AND sent_at < ?", errors, "email", p.fromUtc(), p.toUtc()));
        out.put("email_from", istanbulDay(optionalString("SELECT MIN(sent_at) FROM notification_logs", errors, "email_from")));
        out.put("push", optionalLong("SELECT COUNT(*) FROM user_push_deliveries WHERE status = 'SENT' "
                + "AND created_at >= ? AND created_at < ?", errors, "push", p.fromUtc(), p.toUtc()));
        out.put("push_from", istanbulDay(optionalString("SELECT MIN(created_at) FROM user_push_deliveries", errors, "push_from")));
        out.put("noc", optionalLong("SELECT COUNT(*) FROM noc_deliveries WHERE status LIKE 'SENT%' "
                + "AND created_at >= ? AND created_at < ?", errors, "noc", p.fromUtc(), p.toUtc()));
        out.put("storm_prevented", optionalLong("SELECT COUNT(DISTINCT alert_event_id) FROM alert_storm_members "
                + "WHERE joined_at >= ? AND joined_at < ?", errors, "storm_prevented", p.fromUtc(), p.toUtc()));
        out.put("storm_from", istanbulDay(optionalString("SELECT MIN(joined_at) FROM alert_storm_members", errors, "storm_from")));
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Sertifikalar ────────────────────────────────────────────────────────────

    Map<String, Object> certificates(Ctx ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Set<String> domains = new HashSet<>();
        try {
            long manual = 0;
            List<Object[]> inv = jdbc.query("SELECT domain, cert_source FROM certificate_inventory WHERE active = TRUE",
                    (rs, i) -> new Object[]{rs.getString(1), rs.getString(2)});
            for (Object[] r : inv) {
                if ("MANUAL".equalsIgnoreCase((String) r[1])) manual++;
                else if (r[0] != null) domains.add((String) r[0]);
            }
            out.put("network", domains.size());
            out.put("uploaded", manual);
        } catch (RuntimeException ex) {
            out.put("network", null);
            out.put("uploaded", null);
            errors.put("inventory", ex.getClass().getSimpleName());
        }
        Instant from = ctx.period.start();
        Instant to = ctx.period.end().isAfter(ctx.now) ? ctx.now : ctx.period.end();
        int retentionDays = retentionDays("series-certificate", 180);
        Instant floor = ctx.now.minus(retentionDays, ChronoUnit.DAYS);
        boolean clamped = floor.isAfter(from);
        if (clamped) from = floor;
        Map<String, Object> ren = new LinkedHashMap<>();
        if (renewalForecast == null || errors.containsKey("inventory")) {
            ren.put("renewals", null);
            errors.put("renewals", "unavailable");
        } else if (!from.isBefore(to) && clamped) {
            // Saklama tabanı dönemin sonundan sonra: bu yılın yenilemelerini gösteren satırlar artık yok.
            // 0 değil "okunamadı" (kalıcı neden — dondurmayı bekletmez).
            ren.put("renewals", null);
            ren.put("before_expiry", null);
            ren.put("after_expiry", null);
            ren.put("lapses", null);
            errors.put("renewals", "retention");
        } else if (!from.isBefore(to)) {
            ren.put("renewals", 0);
            ren.put("before_expiry", 0);
            ren.put("after_expiry", 0);
            ren.put("lapses", 0);
        } else {
            try {
                YearRenewalCounter.Counts c = YearRenewalCounter.count(renewalForecast.sharedRenewalGroups(), domains, from, to);
                ren.put("renewals", c.renewals());
                ren.put("before_expiry", c.beforeExpiry());
                ren.put("after_expiry", c.afterExpiry());
                ren.put("lapses", c.lapses());
            } catch (RuntimeException ex) {
                ren.put("renewals", null);
                errors.put("renewals", ex.getClass().getSimpleName());
            }
        }
        ren.put("from", from.atZone(YearReviewPeriod.ZONE).toLocalDate().toString());
        ren.put("clamped", clamped);
        ren.put("retention_days", retentionDays);
        out.put("renewals", ren);
        try {
            Map<String, Long> grades = new TreeMap<>();
            jdbc.query("SELECT grade, COUNT(*) FROM tls_grade_status WHERE grade IS NOT NULL GROUP BY grade",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> grades.put(rs.getString(1), rs.getLong(2)));
            out.put("tls_grades", grades);
        } catch (RuntimeException ex) {
            out.put("tls_grades", null);
            errors.put("tls_grades", ex.getClass().getSimpleName());
        }
        try {
            List<Map<String, Object>> pq = jdbc.query("SELECT snap_day, critical_count, risk_count, partial_count, ready_count, "
                    + "unknown_count, na_count FROM pqc_daily WHERE team_key = 0 ORDER BY snap_day DESC LIMIT 1", (rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("day", rs.getString(1));
                        m.put("CRITICAL", rs.getInt(2));
                        m.put("RISK", rs.getInt(3));
                        m.put("PARTIAL", rs.getInt(4));
                        m.put("READY", rs.getInt(5));
                        m.put("UNKNOWN", rs.getInt(6));
                        m.put("NOT_APPLICABLE", rs.getInt(7));
                        return m;
                    });
            out.put("quantum", pq.isEmpty() ? null : pq.get(0));
        } catch (RuntimeException ex) {
            out.put("quantum", null);
            errors.put("quantum", ex.getClass().getSimpleName());
        }
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Süreçler ve takımlar ────────────────────────────────────────────────────

    Map<String, Object> processes(Ctx ctx) {
        YearReviewPeriod p = ctx.period;
        int y = p.year();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        out.put("incidents", optionalLong("SELECT COUNT(*) FROM incident_records WHERE occurred_at >= ? AND occurred_at < ?",
                errors, "incidents", p.fromUtc(), p.toUtc()));
        out.put("postmortems", optionalLong("SELECT COUNT(*) FROM incident_postmortems WHERE published_at >= ? "
                + "AND published_at < ?", errors, "postmortems", p.fromUtc(), p.toUtc()));
        try {
            long[] a = new long[3];
            jdbc.query("SELECT status, COUNT(*) FROM incident_action_items WHERE created_at >= ? AND created_at < ? GROUP BY status",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        String st = rs.getString(1);
                        long n = rs.getLong(2);
                        a[0] += n;
                        if ("DONE".equals(st)) a[1] += n;
                        else if ("OPEN".equals(st) || "IN_PROGRESS".equals(st)) a[2] += n;
                    }, p.fromUtc(), p.toUtc());
            out.put("actions", a[0]);
            out.put("actions_done", a[1]);
            out.put("actions_open", a[2]);
        } catch (RuntimeException ex) {
            out.put("actions", null);
            out.put("actions_done", null);
            out.put("actions_open", null);
            errors.put("actions", ex.getClass().getSimpleName());
        }
        out.put("weekly_reports", optionalLong("SELECT COUNT(*) FROM weekly_reports WHERE report_year = ? AND status = 'APPROVED'",
                errors, "weekly_reports", y));
        try {
            long[] c = jdbc.queryForObject("SELECT COUNT(*), COUNT(DISTINCT channel_id) FROM tech_error_reports "
                    + "WHERE report_year = ? AND last_sent_at IS NOT NULL", (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, y);
            out.put("channel_reports", c[0]);
            out.put("channel_report_channels", c[1]);
        } catch (RuntimeException ex) {
            out.put("channel_reports", null);
            out.put("channel_report_channels", null);
            errors.put("channel_reports", ex.getClass().getSimpleName());
        }
        try {
            long[] c = jdbc.queryForObject("SELECT COUNT(*), COUNT(DISTINCT team_id) FROM oncall_routine_days "
                    + "WHERE routine_day >= ? AND routine_day <= ? AND status IN ('COMPLETED', 'COMPLETED_PARTIAL')",
                    (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, p.firstDay(), p.lastDay());
            out.put("routine_days", c[0]);
            out.put("routine_teams", c[1]);
        } catch (RuntimeException ex) {
            out.put("routine_days", null);
            out.put("routine_teams", null);
            errors.put("routine_days", ex.getClass().getSimpleName());
        }
        out.put("reminders_done", optionalLong("SELECT COUNT(*) FROM reminder_completions WHERE done_at >= ? AND done_at < ?",
                errors, "reminders_done", p.fromUtc(), p.toUtc()));
        out.put("teams", optionalLong("SELECT COUNT(*) FROM teams WHERE active IS NULL OR active = TRUE", errors, "teams"));
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Teşekkür ────────────────────────────────────────────────────────────────

    Map<String, Object> thanks(Ctx ctx) {
        YearReviewPeriod p = ctx.period;
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Map<String, UserRow> users = ctx.users();
        Map<Long, String> teams = safeTeams(ctx, errors);
        try {
            List<Object[]> rows = jdbc.query("SELECT category, username FROM login_issue_reports WHERE source = 'USER_REPORT' "
                            + "AND reported_at >= ? AND reported_at < ? ORDER BY reported_at, id LIMIT ?",
                    (rs, i) -> new Object[]{rs.getString(1), rs.getString(2)}, p.fromUtc(), p.toUtc(), reportRowCap + 1);
            if (rows.size() > reportRowCap) {
                rows = rows.subList(0, reportRowCap);
                out.put("feedback_truncated", true);
            }
            Map<String, Long> cats = new TreeMap<>();
            Set<String> people = new HashSet<>();
            Set<String> feedbackTeams = new java.util.TreeSet<>(java.text.Collator.getInstance(Locale.forLanguageTag("tr")));
            for (Object[] r : rows) {
                cats.merge(r[0] == null || ((String) r[0]).isBlank() ? "OTHER" : ((String) r[0]).toUpperCase(Locale.ROOT),
                        1L, Long::sum);
                String u = lower((String) r[1]);
                if (u == null) continue;
                people.add(u);
                UserRow ur = users == null ? null : users.get(u);
                if (ur != null && ur.teamId != null && teams != null && teams.get(ur.teamId) != null) {
                    feedbackTeams.add(teams.get(ur.teamId));
                }
            }
            out.put("feedback", rows.size());
            out.put("feedback_people", people.size());
            out.put("feedback_categories", cats);
            out.put("feedback_teams", new ArrayList<>(feedbackTeams));
        } catch (RuntimeException ex) {
            out.put("feedback", null);
            errors.put("feedback", ex.getClass().getSimpleName());
        }
        // Yıl içinde en az bir üyesi giriş yapan takımlar (birincil takım).
        try {
            List<String> actors = jdbc.query("SELECT DISTINCT actor FROM audit_log WHERE event_type = 'LOGIN' "
                    + "AND actor IS NOT NULL AND event_time >= ? AND event_time < ? ORDER BY actor LIMIT ?",
                    (rs, i) -> rs.getString(1), p.fromUtc(), p.toUtc(), loginRowCap + 1);
            if (actors.size() > loginRowCap) {
                actors = actors.subList(0, loginRowCap);
                out.put("teams_truncated", true);
            }
            if (users == null || teams == null) throw new IllegalStateException("users");
            Set<String> names = new java.util.TreeSet<>(java.text.Collator.getInstance(Locale.forLanguageTag("tr")));
            for (String a : actors) {
                UserRow u = users.get(lower(a));
                if (u != null && u.teamId != null && teams.get(u.teamId) != null) names.add(teams.get(u.teamId));
            }
            out.put("teams", new ArrayList<>(names));
            out.put("team_count", names.size());
        } catch (RuntimeException ex) {
            out.put("teams", null);
            out.put("team_count", null);
            errors.put("teams", ex.getClass().getSimpleName());
        }
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    // ── Ürün gelişimi ───────────────────────────────────────────────────────────

    Map<String, Object> product(Ctx ctx) {
        if (releases == null || !releases.loaded()) throw new IllegalStateException("release index");
        int y = ctx.period.year();
        long[] monthly = new long[12];
        long count = 0, feat = 0, fix = 0, perf = 0;
        String firstV = null, firstAt = null, lastV = null, lastAt = null;
        for (ReleaseIndexService.Release r : releases.all()) {
            Instant at = parseInstant(r.releasedAt());
            if (at == null) continue;
            LocalDate d = at.atZone(YearReviewPeriod.ZONE).toLocalDate();
            if (d.getYear() != y) continue;
            count++;
            monthly[d.getMonthValue() - 1]++;
            Map<String, Integer> c = r.counts() == null ? Map.of() : r.counts();
            feat += c.getOrDefault("feat", 0);
            fix += c.getOrDefault("fix", 0);
            perf += c.getOrDefault("perf", 0);
            if (firstAt == null || d.toString().compareTo(firstAt) < 0) { firstAt = d.toString(); firstV = r.version(); }
            if (lastAt == null || d.toString().compareTo(lastAt) >= 0) { lastAt = d.toString(); lastV = r.version(); }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("releases", count);
        out.put("feat", feat);
        out.put("fix", fix);
        out.put("perf", perf);
        out.put("first_version", firstV);
        out.put("first_at", firstAt);
        out.put("last_version", lastV);
        out.put("last_at", lastAt);
        out.put("monthly", monthlyList(ctx, monthly, "releases"));
        return out;
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────

    /** Bir bölümü çalıştırır; hata → {@code unreadable} (istisna sınıfı adıyla, ileti asla). */
    Map<String, Object> section(String name, Supplier<Map<String, Object>> body) {
        try {
            Map<String, Object> m = body.get();
            if (!m.containsKey("state")) {
                Map<String, Object> withState = new LinkedHashMap<>();
                withState.put("state", "ok");
                withState.putAll(m);
                return withState;
            }
            return m;
        } catch (RuntimeException e) {
            log.warn("Yıl özeti bölümü okunamadı ({}): {}", name, e.getClass().getSimpleName());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", "unreadable");
            m.put("error", e.getClass().getSimpleName());
            return m;
        }
    }

    private Long optionalLong(String sql, Map<String, String> errors, String key, Object... args) {
        try {
            return jdbc.queryForObject(sql, Long.class, args);
        } catch (RuntimeException e) {
            errors.put(key, e.getClass().getSimpleName());
            return null;
        }
    }

    private String optionalString(String sql, Map<String, String> errors, String key) {
        try {
            return jdbc.queryForObject(sql, String.class);
        } catch (RuntimeException e) {
            errors.put(key, e.getClass().getSimpleName());
            return null;
        }
    }

    private Map<Long, String> safeTeams(Ctx ctx, Map<String, String> errors) {
        Map<Long, String> t = ctx.teams();
        if (t == null) errors.putIfAbsent("team_names", "unreadable");
        return t;
    }

    private int retentionDays(String policyId, int fallback) {
        if (retentionService == null) return fallback;
        try {
            return RetentionCatalog.byId(policyId).map(retentionService::effectiveDays).orElse(fallback);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private List<Map<String, Object>> monthlyList(Ctx ctx, long[] values, String field) {
        List<Map<String, Object>> out = new ArrayList<>(12);
        for (int i = 0; i < 12; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", monthKey(ctx.period.year(), i));
            m.put(field, ctx.futureMonth(i) ? null : values[i]);
            out.add(m);
        }
        return out;
    }

    static String monthKey(int year, int monthIndex) {
        return String.format(Locale.ROOT, "%04d-%02d", year, monthIndex + 1);
    }

    /** {@code yyyy-MM} → 0..11, okunamazsa -1. */
    static int monthIndex(String month) {
        if (month == null || month.length() < 7) return -1;
        try {
            int m = Integer.parseInt(month.substring(5, 7));
            return m >= 1 && m <= 12 ? m - 1 : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String istanbulDay(String utcText) {
        LocalDateTime l = YearReviewPeriod.local(utcText);
        return l == null ? null : l.toLocalDate().toString();
    }

    static Long median(List<Long> v) {
        if (v.isEmpty()) return null;
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    static Long avg(List<Long> v) {
        if (v.isEmpty()) return null;
        long sum = 0;
        for (long x : v) sum += x;
        return sum / v.size();
    }

    static Double minutes(Long seconds) {
        return seconds == null ? null : round1(seconds / 60.0);
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static Boolean asBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return null;
    }

    private static String lower(String s) {
        if (s == null) return null;
        String t = s.strip();
        return t.isEmpty() ? null : t.toLowerCase(Locale.ROOT);
    }

    private static String minStr(String a, String b) {
        if (b == null) return a;
        return a == null || b.compareTo(a) < 0 ? b : a;
    }

    private static String maxStr(String a, String b) {
        if (b == null) return a;
        return a == null || b.compareTo(a) > 0 ? b : a;
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso);
        } catch (RuntimeException e) {
            return YearReviewPeriod.instant(iso);
        }
    }

    /** Kullanıcı satırı (birincil takım; kaynak; etkin mi). */
    record UserRow(String authSource, Long teamId, boolean active) { }

    /** Bir hesaplamanın paylaşılan okumaları (bir kez, tembel). */
    final class Ctx {
        final YearReviewPeriod period;
        final Instant now;
        final boolean live;
        private boolean usersRead, teamsRead;
        private Map<String, UserRow> users;
        private Map<Long, String> teams;

        Ctx(YearReviewPeriod period, Instant now, boolean live) {
            this.period = period;
            this.now = now;
            this.live = live;
        }

        /** Canlı yılda bugünden sonraki aylar bilinmez ({@code null}), sıfır değildir. */
        boolean futureMonth(int monthIndex) {
            return live && monthIndex + 1 > now.atZone(YearReviewPeriod.ZONE).getMonthValue();
        }

        Map<String, UserRow> users() {
            if (!usersRead) {
                usersRead = true;
                try {
                    Map<String, UserRow> m = new HashMap<>();
                    jdbc.query(SQL_USERS, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        String u = lower(rs.getString(1));
                        if (u == null) return;
                        long team = rs.getLong(3);
                        Long teamId = rs.wasNull() ? null : team;
                        Object a = rs.getObject(4);
                        boolean active = a == null || Boolean.TRUE.equals(asBool(a));
                        m.put(u, new UserRow(rs.getString(2), teamId, active));
                    });
                    users = m;
                } catch (RuntimeException e) {
                    log.debug("Yıl özeti: kullanıcılar okunamadı: {}", e.getClass().getSimpleName());
                    users = null;
                }
            }
            return users;
        }

        Map<Long, String> teams() {
            if (!teamsRead) {
                teamsRead = true;
                try {
                    Map<Long, String> m = new HashMap<>();
                    jdbc.query(SQL_TEAMS, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        Object a = rs.getObject(3);
                        if (a != null && !Boolean.TRUE.equals(asBool(a))) return;
                        m.put(rs.getLong(1), rs.getString(2));
                    });
                    teams = m;
                } catch (RuntimeException e) {
                    teams = null;
                }
            }
            return teams;
        }
    }

    /** Test kancası: haftanın günü sırası (Pzt = 0). */
    static int weekdayIndex(DayOfWeek d) {
        return d.getValue() - 1;
    }
}
