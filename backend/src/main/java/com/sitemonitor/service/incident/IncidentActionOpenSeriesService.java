package com.sitemonitor.service.incident;

import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.IncidentActionItemRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.util.TtlMemo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Collator;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Açık postmortem aksiyonlarının zaman serisi (2026-12-24) — {@code GET /api/incidents/actions/open-series}.
 *
 * <ul>
 *   <li><b>Okuma:</b> kurum geneli TEK dar izdüşüm ({@link IncidentActionItemRepository#openSeriesRows}, ≤ {@link #MAX_ROWS}
 *       satır, 15 sn) + müdürlük kuralı için sabit sayıda dar sorgu (takım sahipleri, kişi müdürlükleri, üye dağılımı —
 *       1000'lik parçalar). Satır başına sorgu YOK. Sonuç {@code site.monitor.incidents.action-open-series.cache-ms}
 *       (60 sn) bellekte; görüş kapsamı ve takım süzgeci her çağrıda bellekte uygulanır. {@code fresh} → en çok 5 sn.
 *       Takım adı / müdürlük okunamazsa sonuç belleğe yazılmaz.</li>
 *   <li><b>Açık sayılma:</b> başlangıç = oluşturma; bitiş = DONE / CANCELLED için kapanış anı ({@code completed_at} —
 *       servis iptalde de yazar), yoksa son güncelleme ({@code estimated_end} sayılır); OPEN / IN_PROGRESS hâlâ açık.
 *       İstanbul günü D için uç = min(ertesi gün başı, şimdi); sayı = başlangıç ≤ uç ve (açık ya da bitiş &gt; uç).</li>
 *   <li><b>Kapanma süresi:</b> yalnız DONE + {@code completed_at} (iptal sayılmaz), kapanış ayına göre; ortalama ve
 *       ortanca gün (1 ondalık).</li>
 *   <li><b>Eşik üstü:</b> hâlâ açık ve İstanbul takvim günüyle {@code days_over}'dan YAŞLI aksiyonlar; müdürlüğe göre
 *       gruplanır (müdür → lider → aktif üyelerin en sık müdürlüğü → belirsiz).</li>
 * </ul>
 */
@Service
public class IncidentActionOpenSeriesService {

    private static final Logger log = LoggerFactory.getLogger(IncidentActionOpenSeriesService.class);

    public static final List<Integer> MONTH_CHOICES = List.of(3, 6, 12);
    public static final int DEFAULT_MONTHS = 6;
    public static final List<Integer> DAYS_OVER_CHOICES = List.of(30, 50, 90);
    public static final int DEFAULT_DAYS_OVER = 50;
    /** Okunan en çok satır; fazlası {@code capped}. */
    public static final int MAX_ROWS = 100_000;
    /** Takım kırılımında ayrı çizilen en çok takım; kalanı {@link #OTHER_TEAMS}. */
    public static final int TOP_TEAMS = 8;
    /** Kapanma süresinde listelenen en çok takım. */
    public static final int CLOSE_TIME_TEAMS = 20;
    /** Eşik üstü listesinde dönen en çok aksiyon. */
    public static final int MAX_OVER_ITEMS = 500;
    /** Müdürlük satırında listelenen en çok takım adı. */
    public static final int DIRECTORATE_TEAM_NAMES = 10;
    /** Takımsız aksiyonların anahtarı (ne olayın takımı ne giren takım var). */
    public static final String NO_TEAM = "none";
    /** Kırılıma sığmayan takımların toplamı. */
    public static final String OTHER_TEAMS = "other";
    /** Müdürlüğü belirlenemeyen takımların anahtarı. */
    public static final String UNKNOWN_DIRECTORATE = "unknown";

    static final long FRESH_MIN_MS = 5_000;
    static final int IN_CHUNK = 1_000;
    static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static final long DAY_MS = 86_400_000L;
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Set<String> OPEN = Set.of("OPEN", "IN_PROGRESS");

    private final IncidentActionItemRepository actions;
    private final TeamRepository teams;
    private final AppUserRepository users;

    @Value("${site.monitor.incidents.action-open-series.cache-ms:60000}")
    long cacheMs;

    private volatile Clock clock = Clock.systemUTC();
    private final TtlMemo<OrgData> memo = new TtlMemo<>(16, () -> clock.millis());

    public IncidentActionOpenSeriesService(IncidentActionItemRepository actions, TeamRepository teams,
                                           AppUserRepository users) {
        this.actions = actions;
        this.teams = teams;
        this.users = users;
    }

    /** Test kancası. */
    void setClock(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** Test kancası: belleği boşaltır. */
    void invalidate() {
        memo.clear();
    }

    // ── Veri tipleri ───────────────────────────────────────────────────────────────────────────────────────────

    /** Önceden çözümlenmiş aksiyon satırı. {@code startMs} / {@code endMs} null = damga okunamadı. */
    record Row(long actionId, String title, String status, String priority, String kind, String ownerName,
               String dueDate, String createdAt, String completedAt, String updatedAt,
               Long incidentId, String incidentTitle, String incidentOccurredAt,
               Long teamId, String teamName, Long createdByTeamId,
               Long startMs, Long endMs, Long completedMs, boolean open, boolean endEstimated) {

        /** Kırılım takımı: olayın takımı, yoksa giren takım. */
        Long keyTeamId() {
            return teamId != null ? teamId : createdByTeamId;
        }

        String teamKey() {
            Long id = keyTeamId();
            return id == null ? NO_TEAM : String.valueOf(id);
        }

        boolean dated() {
            return startMs != null && (open || endMs != null);
        }
    }

    /** Takımın güncel adı ve müdürlüğü ({@code directorateKey} null = belirsiz). */
    record TeamInfo(String name, String directorateKey, String directorateName) {}

    record UserDir(Long mudurlukId, String name) {}

    record MemberDir(Long mudurlukId, String name, long count) {}

    record Directorate(String key, String name) {}

    record OrgData(List<Row> rows, boolean capped, Map<Long, TeamInfo> teams, boolean teamsReadable,
                   boolean directoratesReadable) {
        boolean partial() {
            return !teamsReadable || !directoratesReadable;
        }
    }

    // ── Giriş ──────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * @param teamKey null = tüm takımlar; {@link #NO_TEAM}; ya da takım id'si (metin)
     * @param all     kapsam süzgeci yok (global görüntüleyici / 7/24)
     * @param scope   {@code all = false} iken görülebilen takımlar
     * @param canRead satır başına olay kaydı okuma kuralı (olayın takımı, giren takım); null = yalnız kapsam
     */
    public Map<String, Object> series(int months, int daysOver, String teamKey, boolean all, Collection<Long> scope,
                                      BiPredicate<Long, Long> canRead, boolean fresh) {
        Instant now = clock.instant();
        String since = sinceOf(months, now);
        long ttl = fresh && cacheMs > 0 ? Math.min(cacheMs, FRESH_MIN_MS) : cacheMs;
        OrgData org = memo.get(months + "|" + since, ttl, false, () -> load(since),
                d -> d.partial() ? 0L : Long.MAX_VALUE);
        Set<Long> sc = scope == null ? Set.of() : new HashSet<>(scope);
        Predicate<Row> visible = r -> {
            if (all) return true;
            boolean inScope = (r.teamId() != null && sc.contains(r.teamId()))
                    || (r.createdByTeamId() != null && sc.contains(r.createdByTeamId()));
            return inScope && (canRead == null || canRead.test(r.teamId(), r.createdByTeamId()));
        };
        return compute(org, months, daysOver, now, visible, teamKey);
    }

    /** Pencere başı: içinde bulunulan ayın ilk günü − (ay − 1), İstanbul gece yarısı, UTC damga metni. */
    static String sinceOf(int months, Instant now) {
        LocalDate first = firstDay(months, now);
        return ISO.format(first.atStartOfDay(IST).toInstant());
    }

    static LocalDate firstDay(int months, Instant now) {
        LocalDate today = now.atZone(IST).toLocalDate();
        return today.withDayOfMonth(1).minusMonths(Math.max(1, months) - 1L);
    }

    // ── Okuma ──────────────────────────────────────────────────────────────────────────────────────────────────

    OrgData load(String since) {
        List<Object[]> raw;
        try {
            raw = actions.openSeriesRows(false, List.of(-1L), since, PageRequest.of(0, MAX_ROWS + 1));
        } catch (RuntimeException e) {
            throw new DataAccessResourceFailureException("Açık aksiyon serisi okunamadı", e);
        }
        boolean capped = raw.size() > MAX_ROWS;
        List<Row> rows = new ArrayList<>(Math.min(raw.size(), MAX_ROWS));
        for (int i = 0; i < raw.size() && i < MAX_ROWS; i++) {
            Row r = rowOf(raw.get(i));
            if (r != null) rows.add(r);
        }
        Set<Long> teamIds = new TreeSet<>();
        for (Row r : rows) {
            if (r.teamId() != null) teamIds.add(r.teamId());
            if (r.createdByTeamId() != null) teamIds.add(r.createdByTeamId());
        }
        Map<Long, Object[]> owners = new HashMap<>();
        boolean teamsOk = true;
        if (!teamIds.isEmpty()) {
            try {
                for (List<Long> chunk : chunks(teamIds)) {
                    for (Object[] t : teams.findOwnerRowsByIds(chunk)) {
                        if (t != null && t.length >= 4 && t[0] instanceof Number id) owners.put(id.longValue(), t);
                    }
                }
            } catch (RuntimeException e) {
                teamsOk = false;
                log.warn("Açık aksiyon serisi: takım satırları okunamadı — adlar olay kaydından, müdürlük bilinmiyor: {}",
                        e.toString());
            }
        }
        boolean dirOk = teamsOk;
        Map<Long, UserDir> userDirs = new HashMap<>();
        Map<Long, List<MemberDir>> members = new HashMap<>();
        if (teamsOk && !owners.isEmpty()) {
            try {
                Set<Long> userIds = new TreeSet<>();
                for (Object[] t : owners.values()) {
                    if (t[2] instanceof Number m) userIds.add(m.longValue());
                    if (t[3] instanceof Number l) userIds.add(l.longValue());
                }
                for (List<Long> chunk : chunks(userIds)) {
                    for (Object[] u : users.findDirectorateRowsByIds(chunk)) {
                        if (u == null || u.length < 3 || !(u[0] instanceof Number id)) continue;
                        userDirs.put(id.longValue(), new UserDir(longOrNull(u[1]), str(u[2])));
                    }
                }
                Set<Long> needMembers = new TreeSet<>();
                for (Map.Entry<Long, Object[]> en : owners.entrySet()) {
                    Object[] t = en.getValue();
                    if (fromUser(userOf(t[2], userDirs)) == null && fromUser(userOf(t[3], userDirs)) == null) {
                        needMembers.add(en.getKey());
                    }
                }
                for (List<Long> chunk : chunks(needMembers)) {
                    for (Object[] m : users.countMemberDirectoratesByTeam(chunk)) {
                        if (m == null || m.length < 4 || !(m[0] instanceof Number tid)) continue;
                        long count = m[3] instanceof Number c ? c.longValue() : 0L;
                        members.computeIfAbsent(tid.longValue(), k -> new ArrayList<>())
                                .add(new MemberDir(longOrNull(m[1]), str(m[2]), count));
                    }
                }
            } catch (RuntimeException e) {
                dirOk = false;
                log.warn("Açık aksiyon serisi: müdürlük bilgisi okunamadı: {}", e.toString());
            }
        }
        Comparator<String> names = nameOrder();
        Map<Long, TeamInfo> infos = new HashMap<>();
        for (Map.Entry<Long, Object[]> en : owners.entrySet()) {
            Object[] t = en.getValue();
            Directorate d = dirOk
                    ? directorateFor(longOrNull(t[2]), longOrNull(t[3]), userDirs, members.get(en.getKey()), names)
                    : null;
            infos.put(en.getKey(), new TeamInfo(str(t[1]), d == null ? null : d.key(), d == null ? null : d.name()));
        }
        return new OrgData(List.copyOf(rows), capped, Map.copyOf(infos), teamsOk, dirOk);
    }

    private static UserDir userOf(Object id, Map<Long, UserDir> dirs) {
        return id instanceof Number n ? dirs.get(n.longValue()) : null;
    }

    /** Ham izdüşüm satırı (16 kolon) → {@link Row}; bozuk satır null. */
    static Row rowOf(Object[] r) {
        if (r == null || r.length < 16 || !(r[0] instanceof Number id)) return null;
        String status = str(r[2]);
        String createdAt = str(r[7]);
        String completedAt = str(r[8]);
        String updatedAt = str(r[9]);
        boolean open = status != null && OPEN.contains(status);
        Long start = epochMs(createdAt);
        Long completed = epochMs(completedAt);
        Long end = null;
        boolean estimated = false;
        if (!open) {
            if (completed != null) {
                end = completed;
            } else {
                end = epochMs(updatedAt);
                estimated = end != null;
            }
        }
        return new Row(id.longValue(), str(r[1]), status, str(r[3]), str(r[4]), str(r[5]), str(r[6]),
                createdAt, completedAt, updatedAt, longOrNull(r[10]), str(r[11]), str(r[12]),
                longOrNull(r[13]), str(r[14]), longOrNull(r[15]), start, end, completed, open, estimated);
    }

    // ── Müdürlük kuralı ───────────────────────────────────────────────────────────────────────────────────────

    /**
     * Takımın müdürlüğü — değer veren İLK kural: 1) takım müdürü, 2) takım lideri, 3) aktif üyelerin (birincil takım) en
     * sık müdürlüğü (eşitlikte ada göre), 4) null = belirsiz. Anahtar = müdürlük id'si, yoksa kırpılmış ad.
     */
    static Directorate directorateFor(Long managerId, Long leaderId, Map<Long, UserDir> users,
                                      List<MemberDir> members, Comparator<String> names) {
        Directorate d = fromUser(managerId == null || users == null ? null : users.get(managerId));
        if (d != null) return d;
        d = fromUser(leaderId == null || users == null ? null : users.get(leaderId));
        if (d != null) return d;
        if (members == null || members.isEmpty()) return null;
        Map<String, Long> counts = new LinkedHashMap<>();
        Map<String, String> bestName = new HashMap<>();
        Map<String, Long> bestNameCount = new HashMap<>();
        Comparator<String> order = names == null ? Comparator.naturalOrder() : names;
        for (MemberDir m : members) {
            String n = trimToNull(m.name());
            if (n == null || m.count() <= 0) continue;
            String key = m.mudurlukId() != null ? String.valueOf(m.mudurlukId()) : n;
            counts.merge(key, m.count(), Long::sum);
            Long prev = bestNameCount.get(key);
            if (prev == null || m.count() > prev || (m.count() == prev && order.compare(n, bestName.get(key)) < 0)) {
                bestName.put(key, n);
                bestNameCount.put(key, m.count());
            }
        }
        String winner = null;
        for (Map.Entry<String, Long> en : counts.entrySet()) {
            if (winner == null) {
                winner = en.getKey();
                continue;
            }
            long c = en.getValue();
            long w = counts.get(winner);
            int byName = order.compare(bestName.get(en.getKey()), bestName.get(winner));
            if (c > w || (c == w && (byName < 0 || (byName == 0 && en.getKey().compareTo(winner) < 0)))) {
                winner = en.getKey();
            }
        }
        return winner == null ? null : new Directorate(winner, bestName.get(winner));
    }

    static Directorate fromUser(UserDir u) {
        if (u == null) return null;
        String n = trimToNull(u.name());
        if (n == null) return null;
        return new Directorate(u.mudurlukId() != null ? String.valueOf(u.mudurlukId()) : n, n);
    }

    // ── Hesap (saf) ───────────────────────────────────────────────────────────────────────────────────────────

    static Map<String, Object> compute(OrgData org, int months, int daysOver, Instant now, Predicate<Row> visible,
                                       String teamKey) {
        LocalDate today = now.atZone(IST).toLocalDate();
        LocalDate first = firstDay(months, now);
        int n = (int) ChronoUnit.DAYS.between(first, today) + 1;
        long nowMs = now.toEpochMilli();
        long[] bound = new long[n];
        List<String> days = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            LocalDate d = first.plusDays(i);
            days.add(d.toString());
            bound[i] = Math.min(d.plusDays(1).atStartOfDay(IST).toInstant().toEpochMilli(), nowMs);
        }

        List<Row> mine = new ArrayList<>();
        for (Row r : org.rows()) {
            if (!visible.test(r)) continue;
            if (teamKey != null && !teamKey.equals(r.teamKey())) continue;
            mine.add(r);
        }

        int[] diff = new int[n + 1];
        Map<String, int[]> teamDiffs = new LinkedHashMap<>();
        Map<String, String> teamNames = new HashMap<>();
        Map<String, Long> teamIdsByKey = new HashMap<>();
        int estimated = 0;
        int undated = 0;
        for (Row r : mine) {
            if (r.endEstimated()) estimated++;
            if (!r.dated()) {
                undated++;
                continue;
            }
            long s = Math.min(r.startMs(), nowMs);
            int a = lowerBound(bound, s);
            int b = r.open() ? n - 1 : lowerBound(bound, r.endMs()) - 1;
            if (a > b || a >= n) continue;
            diff[a]++;
            diff[b + 1]--;
            String key = r.teamKey();
            int[] td = teamDiffs.computeIfAbsent(key, k -> new int[n + 1]);
            td[a]++;
            td[b + 1]--;
            teamIdsByKey.putIfAbsent(key, r.keyTeamId());
            if (teamNames.get(key) == null) {
                String nm = teamNameOf(r, org);
                if (nm != null) teamNames.put(key, nm);
            }
        }
        int[] open = prefix(diff, n);

        Comparator<String> names = nameOrder();
        List<Map<String, Object>> teamRows = new ArrayList<>();
        for (Map.Entry<String, int[]> en : teamDiffs.entrySet()) {
            int[] series = prefix(en.getValue(), n);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", en.getKey());
            m.put("team_id", teamIdsByKey.get(en.getKey()));
            m.put("team_name", teamNames.get(en.getKey()));
            m.put("open", toList(series));
            m.put("open_now", n == 0 ? 0 : series[n - 1]);
            m.put("_peak", peak(series));
            m.put("_series", series);
            teamRows.add(m);
        }
        teamRows.sort((x, y) -> {
            int c = Integer.compare((int) y.get("open_now"), (int) x.get("open_now"));
            if (c != 0) return c;
            c = Integer.compare((int) y.get("_peak"), (int) x.get("_peak"));
            if (c != 0) return c;
            c = compareNullableNames((String) x.get("team_name"), (String) y.get("team_name"), names);
            if (c != 0) return c;
            return ((String) x.get("key")).compareTo((String) y.get("key"));
        });
        List<Map<String, Object>> teamsOut = new ArrayList<>();
        int[] other = new int[n];
        int folded = 0;
        for (int i = 0; i < teamRows.size(); i++) {
            Map<String, Object> m = teamRows.get(i);
            int[] series = (int[]) m.remove("_series");
            m.remove("_peak");
            if (i < TOP_TEAMS) {
                teamsOut.add(m);
            } else {
                folded++;
                for (int d = 0; d < n; d++) other[d] += series[d];
            }
        }
        if (folded > 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", OTHER_TEAMS);
            m.put("team_id", null);
            m.put("team_name", null);
            m.put("open", toList(other));
            m.put("open_now", n == 0 ? 0 : other[n - 1]);
            m.put("teams", folded);
            teamsOut.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("months", months);
        out.put("from", first.toString());
        out.put("to", today.toString());
        out.put("days", days);
        out.put("open", toList(open));
        out.put("open_now", n == 0 ? 0 : open[n - 1]);
        out.put("teams", teamsOut);
        out.put("teams_total", teamRows.size());
        out.put("teams_folded", folded);
        out.put("close_time", closeTime(mine, org, first, today, names));
        out.put("over", over(mine, org, daysOver, today, names));
        out.put("rows_read", mine.size());
        out.put("capped", org.capped());
        out.put("estimated_end", estimated);
        out.put("undated", undated);
        if (!org.teamsReadable()) out.put("team_names_unreadable", true);
        return out;
    }

    private static Map<String, Object> closeTime(List<Row> mine, OrgData org, LocalDate first, LocalDate today,
                                                 Comparator<String> names) {
        YearMonth fm = YearMonth.from(first);
        YearMonth lm = YearMonth.from(today);
        Map<YearMonth, List<Double>> perMonth = new LinkedHashMap<>();
        for (YearMonth ym = fm; !ym.isAfter(lm); ym = ym.plusMonths(1)) perMonth.put(ym, new ArrayList<>());
        List<Double> all = new ArrayList<>();
        Map<String, List<Double>> perTeam = new LinkedHashMap<>();
        Map<String, Long> teamIds = new HashMap<>();
        Map<String, String> teamNames = new HashMap<>();
        int unknown = 0;
        for (Row r : mine) {
            if (!"DONE".equals(r.status()) || r.completedMs() == null) continue;
            YearMonth ym = YearMonth.from(Instant.ofEpochMilli(r.completedMs()).atZone(IST));
            List<Double> bucket = perMonth.get(ym);
            if (bucket == null) continue;
            if (r.startMs() == null || r.completedMs() < r.startMs()) {
                unknown++;
                continue;
            }
            double daysOpen = (r.completedMs() - r.startMs()) / (double) DAY_MS;
            bucket.add(daysOpen);
            all.add(daysOpen);
            String key = r.teamKey();
            perTeam.computeIfAbsent(key, k -> new ArrayList<>()).add(daysOpen);
            teamIds.putIfAbsent(key, r.keyTeamId());
            if (teamNames.get(key) == null) {
                String nm = teamNameOf(r, org);
                if (nm != null) teamNames.put(key, nm);
            }
        }
        List<Map<String, Object>> monthsOut = new ArrayList<>();
        for (Map.Entry<YearMonth, List<Double>> en : perMonth.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", en.getKey().toString());
            putStats(m, en.getValue());
            monthsOut.add(m);
        }
        Map<String, Object> overall = new LinkedHashMap<>();
        putStats(overall, all);
        List<Map<String, Object>> teamsOut = new ArrayList<>();
        for (Map.Entry<String, List<Double>> en : perTeam.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", en.getKey());
            m.put("team_id", teamIds.get(en.getKey()));
            m.put("team_name", teamNames.get(en.getKey()));
            putStats(m, en.getValue());
            teamsOut.add(m);
        }
        teamsOut.sort((x, y) -> {
            int c = Integer.compare((int) y.get("resolved"), (int) x.get("resolved"));
            if (c != 0) return c;
            c = compareNullableNames((String) x.get("team_name"), (String) y.get("team_name"), names);
            if (c != 0) return c;
            return ((String) x.get("key")).compareTo((String) y.get("key"));
        });
        int teamsTotal = teamsOut.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("months", monthsOut);
        out.put("overall", overall);
        out.put("teams", new ArrayList<>(teamsOut.subList(0, Math.min(CLOSE_TIME_TEAMS, teamsOut.size()))));
        out.put("teams_total", teamsTotal);
        out.put("unknown_duration", unknown);
        return out;
    }

    private static Map<String, Object> over(List<Row> mine, OrgData org, int daysOver, LocalDate today,
                                            Comparator<String> names) {
        String todayStr = today.toString();
        record Over(Row row, long age) {}
        List<Over> list = new ArrayList<>();
        for (Row r : mine) {
            if (!r.open() || r.startMs() == null) continue;
            long age = ageDays(r.startMs(), today);
            if (age > daysOver) list.add(new Over(r, age));
        }
        list.sort((x, y) -> {
            int c = Long.compare(y.age(), x.age());
            if (c != 0) return c;
            c = Long.compare(x.row().startMs(), y.row().startMs());
            if (c != 0) return c;
            return Long.compare(x.row().actionId(), y.row().actionId());
        });
        boolean dirOk = org.directoratesReadable();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < list.size() && i < MAX_OVER_ITEMS; i++) {
            Over o = list.get(i);
            Row r = o.row();
            Directorate d = dirOk ? directorateOf(r, org) : null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("action_id", r.actionId());
            m.put("title", r.title());
            m.put("status", r.status());
            m.put("priority", r.priority());
            m.put("kind", r.kind());
            m.put("owner_name", r.ownerName());
            m.put("due_date", r.dueDate());
            m.put("overdue", r.dueDate() != null && !r.dueDate().isBlank() && r.dueDate().compareTo(todayStr) < 0);
            m.put("age_days", o.age());
            m.put("created_at", r.createdAt());
            m.put("incident_id", r.incidentId());
            m.put("incident_title", r.incidentTitle());
            m.put("incident_occurred_at", r.incidentOccurredAt());
            m.put("team_id", r.keyTeamId());
            m.put("team_name", teamNameOf(r, org));
            m.put("directorate_key", dirOk ? (d == null ? UNKNOWN_DIRECTORATE : d.key()) : null);
            m.put("directorate_name", d == null ? null : d.name());
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("threshold", daysOver);
        out.put("count_total", list.size());
        if (dirOk) {
            out.put("by_directorate", byDirectorate(list.stream().map(Over::row).toList(),
                    list.stream().mapToLong(Over::age).toArray(), org, names));
        } else {
            out.put("by_directorate", null);
            out.put("directorates_unreadable", true);
        }
        out.put("items", items);
        out.put("items_total", list.size());
        out.put("truncated", list.size() > MAX_OVER_ITEMS);
        return out;
    }

    private static List<Map<String, Object>> byDirectorate(List<Row> rows, long[] ages, OrgData org,
                                                           Comparator<String> names) {
        final class Acc {
            String name;
            int count;
            long ageSum;
            long maxAge;
            Row oldest;
            final Map<String, int[]> teamCounts = new LinkedHashMap<>();
            final Map<String, String> teamNames = new HashMap<>();
        }
        Map<String, Acc> groups = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            Directorate d = directorateOf(r, org);
            String key = d == null ? UNKNOWN_DIRECTORATE : d.key();
            Acc a = groups.computeIfAbsent(key, k -> new Acc());
            if (a.name == null && d != null) a.name = d.name();
            a.count++;
            a.ageSum += ages[i];
            a.maxAge = Math.max(a.maxAge, ages[i]);
            if (a.oldest == null || r.startMs() < a.oldest.startMs()) a.oldest = r;
            String tk = r.teamKey();
            a.teamCounts.computeIfAbsent(tk, k -> new int[1])[0]++;
            if (a.teamNames.get(tk) == null) {
                String nm = teamNameOf(r, org);
                if (nm != null) a.teamNames.put(tk, nm);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Acc> en : groups.entrySet()) {
            Acc a = en.getValue();
            List<String> teamKeys = new ArrayList<>(a.teamCounts.keySet());
            teamKeys.sort((x, y) -> {
                int c = Integer.compare(a.teamCounts.get(y)[0], a.teamCounts.get(x)[0]);
                if (c != 0) return c;
                c = compareNullableNames(a.teamNames.get(x), a.teamNames.get(y), names);
                return c != 0 ? c : x.compareTo(y);
            });
            List<String> teamList = new ArrayList<>();
            for (String tk : teamKeys) {
                String nm = a.teamNames.get(tk);
                if (nm == null) continue;
                if (teamList.size() >= DIRECTORATE_TEAM_NAMES) break;
                teamList.add(nm);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", en.getKey());
            m.put("name", UNKNOWN_DIRECTORATE.equals(en.getKey()) && a.name == null ? null : a.name);
            m.put("count", a.count);
            m.put("mean_age_days", round1(a.ageSum / (double) a.count));
            m.put("max_age_days", a.maxAge);
            m.put("oldest_created_at", a.oldest == null ? null : a.oldest.createdAt());
            m.put("teams", teamList);
            m.put("teams_total", a.teamCounts.size());
            out.add(m);
        }
        out.sort((x, y) -> {
            int c = Integer.compare((int) y.get("count"), (int) x.get("count"));
            if (c != 0) return c;
            c = Double.compare((double) y.get("mean_age_days"), (double) x.get("mean_age_days"));
            if (c != 0) return c;
            c = compareNullableNames((String) x.get("name"), (String) y.get("name"), names);
            return c != 0 ? c : ((String) x.get("key")).compareTo((String) y.get("key"));
        });
        return out;
    }

    private static Directorate directorateOf(Row r, OrgData org) {
        Long id = r.keyTeamId();
        if (id == null) return null;
        TeamInfo t = org.teams().get(id);
        if (t == null || t.directorateKey() == null) return null;
        return new Directorate(t.directorateKey(), t.directorateName());
    }

    /** Güncel takım adı (takımlar tablosu), yoksa olay kaydındaki ad (yalnız olayın kendi takımıysa). */
    static String teamNameOf(Row r, OrgData org) {
        Long id = r.keyTeamId();
        if (id == null) return null;
        TeamInfo t = org.teams().get(id);
        if (t != null && t.name() != null) return t.name();
        return id.equals(r.teamId()) ? r.teamName() : null;
    }

    // ── Yardımcılar ───────────────────────────────────────────────────────────────────────────────────────────

    /** İstanbul takvim günüyle yaş: oluşturma günü ile bugün arasındaki gün sayısı. */
    static long ageDays(long startMs, LocalDate today) {
        LocalDate created = Instant.ofEpochMilli(startMs).atZone(IST).toLocalDate();
        return Math.max(0L, ChronoUnit.DAYS.between(created, today));
    }

    /** Sıralı dizide {@code v}'den büyük-eşit ilk öğenin indisi (yoksa uzunluk). */
    static int lowerBound(long[] a, long v) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < v) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private static int[] prefix(int[] diff, int n) {
        int[] out = new int[n];
        int run = 0;
        for (int i = 0; i < n; i++) {
            run += diff[i];
            out[i] = run;
        }
        return out;
    }

    private static int peak(int[] s) {
        int p = 0;
        for (int v : s) p = Math.max(p, v);
        return p;
    }

    private static List<Integer> toList(int[] a) {
        List<Integer> out = new ArrayList<>(a.length);
        for (int v : a) out.add(v);
        return out;
    }

    private static void putStats(Map<String, Object> m, List<Double> values) {
        m.put("resolved", values.size());
        if (values.isEmpty()) {
            m.put("mean_days", null);
            m.put("median_days", null);
            return;
        }
        double sum = 0;
        for (double v : values) sum += v;
        m.put("mean_days", round1(sum / values.size()));
        m.put("median_days", round1(median(values)));
    }

    static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(null);
        int size = sorted.size();
        if (size == 0) return 0;
        return size % 2 == 1 ? sorted.get(size / 2) : (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2.0;
    }

    static double round1(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0;
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    /** Saklanan UTC damga ({@code yyyy-MM-ddTHH:mm:ss[...]} ya da eski {@code yyyy-MM-ddTHH:mm}) → epoch ms; okunamazsa null. */
    static Long epochMs(String s) {
        if (s == null) return null;
        String t = s.trim();
        try {
            if (t.length() >= 19) return LocalDateTime.parse(t.substring(0, 19)).toInstant(ZoneOffset.UTC).toEpochMilli();
            if (t.length() == 16) return LocalDateTime.parse(t + ":00").toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    static Comparator<String> nameOrder() {
        Collator c = Collator.getInstance(Locale.forLanguageTag("tr"));
        c.setStrength(Collator.SECONDARY);
        return c::compare;
    }

    private static int compareNullableNames(String a, String b, Comparator<String> names) {
        if (a == null && b == null) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        return names.compare(a, b);
    }

    private static List<List<Long>> chunks(Collection<Long> ids) {
        List<List<Long>> out = new ArrayList<>();
        List<Long> cur = new ArrayList<>(Math.min(IN_CHUNK, ids.size()));
        for (Long id : ids) {
            if (id == null) continue;
            cur.add(id);
            if (cur.size() == IN_CHUNK) {
                out.add(cur);
                cur = new ArrayList<>(IN_CHUNK);
            }
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long longOrNull(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
