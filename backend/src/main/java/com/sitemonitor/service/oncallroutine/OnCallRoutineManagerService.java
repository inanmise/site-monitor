package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.oncallroutine.OnCallRoutineCompliance.Tally;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.StatusCount;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TodaySummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Nöbet rutinleri TAKIMLAR ARASI YÖNETİCİ PANOSU ve GÖREV ETKİNLİK ANALİZİ (2026-12-11, paket D).
 *
 * <h2>Pano</h2>
 * Kurum verisi ({@link Snapshot}) yapılandırılmış ve etkin, silinmemiş, modülü AÇIK takımlar için bellekte
 * {@link OnCallRoutineReportCodes#MANAGER_CACHE_MS} tutulur; kapsam süzgeci HER çağrıda ({@link #view}). Hesap SABİT sayıda
 * sorgu: takım satırları + bağlamlar ({@code ctxsByName}), bugünkü özet ({@code todaySummaries} — sabit), açık sorunlar
 * (önem başına, tek gruplu), uyum (son 30 gün + önceki 30 gün, tek gruplu) ve 12 haftalık eğilim (tek gruplu). Okunamayan
 * parça {@code null} + bayrak — bilinmeyen ASLA yeşil değildir; eksik parçalı hesap yalnız
 * {@link OnCallRoutineReportCodes#MANAGER_FRESH_MIN_MS} tutulur.
 *
 * <h2>Etkinlik</h2>
 * Son 90 gün: görev × durum, görev başına sorun, görev başlıkları (üç gruplu sorgu, mevcut istatistik ifadeleri).
 */
@Slf4j
@Service
public class OnCallRoutineManagerService {

    private final OnCallRoutineService svc;
    private final OnCallRoutineStore store;
    private final OnCallRoutineReportStore reports;

    /** Saat (testlerde sabitlenir). */
    LongSupplier clock = System::currentTimeMillis;

    final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private volatile Snapshot cached;
    /** Boş bellekte hesap kilidini bekleme sınırı (PublicPqcSummaryController deseni); dolunca null → çağıran 503. */
    static final long LOCK_WAIT_MS = 2_500L;
    /** Başarısız hesap bu süre hatırlanır — veritabanı kesintisinde her istek yeniden hesaplamaya kalkmaz. */
    static final long FAILURE_BACKOFF_MS = 10_000L;
    /** Kilit bekleme sınırı (testlerde kısaltılır). */
    long lockWaitMs = LOCK_WAIT_MS;
    /**
     * Hesap yapılamadığında (başka istek hesaplıyor, geri çekilme, hata) eldeki görüntü en çok {@code maxAgeMs} + bu süre
     * eskiyse döner; daha eskiyse {@code null} (2026-12-24 inceleme: veritabanı uzun süre okunamazken eski görüntü sınırsız
     * dönüyor, dışa aktarıcı `source_up` 1 ile bayat nöbet rutini serileri yazıyordu).
     */
    static final long STALE_GRACE_MS = 60_000L;
    private volatile long failedAt = Long.MIN_VALUE;

    public OnCallRoutineManagerService(OnCallRoutineService svc, OnCallRoutineStore store, OnCallRoutineReportStore reports) {
        this.svc = svc;
        this.store = store;
        this.reports = reports;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kurum verisi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Bir takımın pano satırı (değişmez). Bilinmeyen alan null. */
    public record TeamCard(Long teamId, String teamName, String todayState, LocalDate today, Integer required, Integer resolved,
                           Integer overdue, String responsibleName, String nonWorkdayReason, String holidayName,
                           Map<String, Integer> problemsOpen, Tally cur, Tally prev, Map<String, Tally> weekly) { }

    /** Kurum anlık görüntüsü. */
    public record Snapshot(long computedAtMs, Instant at, LocalDate today, List<TeamCard> teams, boolean truncated,
                           boolean todayFailed, boolean problemsFailed, boolean complianceFailed, boolean trendFailed,
                           List<String> weeks) {
        public boolean partial() {
            return todayFailed || problemsFailed || complianceFailed || trendFailed;
        }
    }

    /**
     * Önbellekli kurum verisi. {@code maxAgeMs} = kabul edilen en eski hesap; eksik parçalı hesap ayrıca
     * {@link OnCallRoutineReportCodes#MANAGER_FRESH_MIN_MS}'den eski değilse kullanılır. Tek hesap aynı anda; başka bir istek
     * hesaplarken eldeki (eski) anlık görüntü varsa BEKLEMEDEN o döner (2026-12-11 inceleme, başarım — yanıt kendi
     * {@code as_of}'unu taşır); hiç görüntü yoksa kilit en çok {@link #LOCK_WAIT_MS} beklenir (2026-12-24: sınırsız
     * {@code lock()} istek iş parçacıklarını kilitlenen bir hesabın arkasında bekletiyordu) — alınamazsa {@code null}.
     * Başarısız hesap {@link #FAILURE_BACKOFF_MS} boyunca hatırlanır; o sürede ve hesap hata verdiğinde de eldeki (eski)
     * görüntü — en çok {@code maxAgeMs} + {@link #STALE_GRACE_MS} eskiyse —, değilse {@code null} döner. {@code null} = "okunamadı" — çağıran 503 verir, asla boş pano uydurulmaz.
     */
    public Snapshot snapshot(long maxAgeMs) {
        Snapshot c = cached;
        long now = clock.getAsLong();
        if (usable(c, now, maxAgeMs)) return c;
        boolean locked;
        try {
            locked = c != null ? lock.tryLock()
                    : lock.tryLock(Math.max(0, lockWaitMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return recentOrNull(c, now, maxAgeMs);
        }
        if (!locked) return recentOrNull(c, now, maxAgeMs);
        try {
            c = cached;
            now = clock.getAsLong();
            if (usable(c, now, maxAgeMs)) return c;
            long since = now - failedAt;
            if (failedAt != Long.MIN_VALUE && since >= 0 && since < FAILURE_BACKOFF_MS) return recentOrNull(c, now, maxAgeMs);
            Snapshot s;
            try {
                s = compute();
            } catch (RuntimeException e) {
                failedAt = now;
                log.warn("Nöbet rutini yönetici panosu hesaplanamadı: {}", e.getClass().getSimpleName());
                return recentOrNull(c, now, maxAgeMs);
            }
            failedAt = Long.MIN_VALUE;
            cached = s;
            return s;
        } finally {
            lock.unlock();
        }
    }

    /** Hesap yapılamadığında dönebilecek görüntü: en çok {@code maxAgeMs + STALE_GRACE_MS} eski, değilse null. */
    static Snapshot recentOrNull(Snapshot c, long now, long maxAgeMs) {
        if (c == null) return null;
        long age = now - c.computedAtMs();
        return age >= 0 && age <= maxAgeMs + STALE_GRACE_MS ? c : null;
    }

    static boolean usable(Snapshot c, long now, long maxAgeMs) {
        if (c == null) return false;
        long age = now - c.computedAtMs();
        if (age < 0) return false;
        long limit = c.partial() ? Math.min(maxAgeMs, OnCallRoutineReportCodes.MANAGER_FRESH_MIN_MS) : maxAgeMs;
        return age <= limit;
    }

    /** Önbelleği düşürür (testler). */
    void invalidate() {
        cached = null;
    }

    Snapshot compute() {
        long startedMs = clock.getAsLong();
        Instant at = svc.now();
        LocalDate today = svc.today();
        // 1) Takımlar: şablonu olan, etkin, silinmemiş, modülü açık (ada göre ilkleri)
        // Yalnız kimlikler (inceleme 2026-12-24): şablon JSON'u okunmaz; etkin + silinmemiş süzgeci SQL'de. Tarama sınırı
        // aşılırsa (bir fazla istenir) pano "kesildi" der; pasif takımlar ada göre kesmeden ÖNCE düşer (yer tüketmez).
        int scanMax = OnCallRoutineReportCodes.MANAGER_MAX_TEAMS * 2;
        List<Long> scanned = store.liveConfiguredTeamIds(null, scanMax + 1);
        boolean scanCut = scanned.size() > scanMax;
        List<Long> ids = new ArrayList<>();
        for (Long id : scanCut ? scanned.subList(0, scanMax) : scanned) {
            if (id != null && OnCallRoutineVisibility.visible(id)) ids.add(id);
        }
        OnCallRoutineService.CtxPage page = svc.ctxsByName(ids, OnCallRoutineReportCodes.MANAGER_MAX_TEAMS, true);
        List<TeamCtx> ctxs = new ArrayList<>();
        for (TeamCtx c : page.ctxs()) if (c.teamActive()) ctxs.add(c);
        List<Long> teamIds = ctxs.stream().map(TeamCtx::teamId).toList();

        // 2) Bugün
        Map<Long, TodaySummary> todays = null;
        boolean todayFailed = false;
        try {
            todays = svc.todaySummaries(ctxs);
        } catch (RuntimeException e) {
            todayFailed = true;
            log.warn("Nöbet rutini yönetici panosu: bugünkü durum okunamadı: {}", e.toString());
        }
        // 3) Açık sorunlar (önem başına)
        Map<Long, Map<String, Integer>> problems = null;
        boolean problemsFailed = false;
        try {
            problems = reports.openProblemsBySeverity(teamIds);
        } catch (RuntimeException e) {
            problemsFailed = true;
            log.warn("Nöbet rutini yönetici panosu: açık sorunlar okunamadı: {}", e.toString());
        }
        // 4) Uyum: son 30 gün (bugün hariç) + önceki 30 gün
        int days = OnCallRoutineReportCodes.COMPLIANCE_DAYS;
        LocalDate curFrom = today.minusDays(days);
        LocalDate prevFrom = today.minusDays(2L * days);
        Map<Long, Tally[]> win = null;
        boolean complianceFailed = false;
        try {
            win = new HashMap<>();
            for (StatusCount r : reports.windowCounts(teamIds, curFrom.toString(), prevFrom.toString(), today.toString())) {
                Tally[] t = win.computeIfAbsent(r.teamId(), k -> new Tally[] {Tally.EMPTY, Tally.EMPTY});
                int idx = "1".equals(r.bucket()) ? 0 : 1;
                t[idx] = t[idx].add(r.status(), r.late(), r.n());
            }
        } catch (RuntimeException e) {
            win = null;
            complianceFailed = true;
            log.warn("Nöbet rutini yönetici panosu: uyum okunamadı: {}", e.toString());
        }
        // 5) Haftalık eğilim (son 12 hafta, bu hafta dahil — bugün hariç)
        List<String> weeks = weekKeys(today, OnCallRoutineReportCodes.TREND_WEEKS);
        Map<Long, Map<String, Tally>> weekly = null;
        boolean trendFailed = false;
        try {
            weekly = new HashMap<>();
            Set<String> wanted = new HashSet<>(weeks);
            for (StatusCount r : reports.weeklyCounts(teamIds, weeks.get(0), today.toString())) {
                if (!wanted.contains(r.bucket())) continue;
                weekly.computeIfAbsent(r.teamId(), k -> new HashMap<>())
                        .merge(r.bucket(), Tally.EMPTY.add(r.status(), r.late(), r.n()), Tally::plus);
            }
        } catch (RuntimeException e) {
            weekly = null;
            trendFailed = true;
            log.warn("Nöbet rutini yönetici panosu: eğilim okunamadı: {}", e.toString());
        }

        List<TeamCard> cards = new ArrayList<>();
        for (TeamCtx c : ctxs) {
            TodaySummary s = todays == null ? null : todays.get(c.teamId());
            String state;
            Integer required = null, resolved = null, overdue = null;
            String resp = null;
            if (todayFailed) {
                state = "UNKNOWN";
            } else if (s == null) {
                state = c.enabled() ? "UNKNOWN" : "PAUSED";
            } else {
                required = s.progress().required();
                resolved = s.progress().resolved();
                overdue = s.progress().overdue();
                resp = s.responsible() == null ? null : s.responsible().name();
                state = todayState(s.status(), required, overdue);
            }
            Tally[] w = win == null ? null : win.getOrDefault(c.teamId(), new Tally[] {Tally.EMPTY, Tally.EMPTY});
            Map<String, Tally> wk = weekly == null ? null : weekly.getOrDefault(c.teamId(), Map.of());
            Map<String, Integer> pr = problems == null ? null : problems.getOrDefault(c.teamId(), Map.of());
            cards.add(new TeamCard(c.teamId(), c.teamName(), state, today, required, resolved, overdue, resp,
                    c.nonWorkdayReason(today), c.holidayName(today), pr, w == null ? null : w[0], w == null ? null : w[1], wk));
        }
        return new Snapshot(startedMs, at, today, List.copyOf(cards), page.truncated() || scanCut, todayFailed, problemsFailed,
                complianceFailed, trendFailed, weeks);
    }

    /** Gün durumundan pano durumu. */
    static String todayState(String status, int required, int overdue) {
        if (status == null) return "UNKNOWN";
        return switch (status) {
            case OnCallRoutineCodes.DAY_COMPLETED -> "COMPLETED";
            case OnCallRoutineCodes.DAY_COMPLETED_PARTIAL -> "COMPLETED_PARTIAL";
            case OnCallRoutineCodes.DAY_MISSED -> "MISSED";
            case OnCallRoutineCodes.DAY_INCOMPLETE -> "INCOMPLETE";
            case OnCallRoutineCodes.DAY_NOT_WORKDAY -> "NOT_WORKDAY";
            case OnCallRoutineCodes.DAY_PAUSED, OnCallRoutineCodes.DAY_DELETED -> "PAUSED";
            case OnCallRoutineCodes.DAY_OPEN, OnCallRoutineCodes.DAY_NONE -> overdue > 0 ? "OVERDUE"
                    : required <= 0 ? "NOTHING_DUE" : "OPEN";
            default -> "UNKNOWN";
        };
    }

    /** Son {@code n} haftanın Pazartesi anahtarları (eski → yeni, bu hafta dahil). */
    static List<String> weekKeys(LocalDate today, int n) {
        LocalDate monday = OnCallRoutineCalendar.monday(today);
        List<String> out = new ArrayList<>(n);
        for (int i = n - 1; i >= 0; i--) out.add(monday.minusWeeks(i).toString());
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görünüm (kapsam süzgeci her çağrıda)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** {@code allowed} null = bütün takımlar (kurum geneli görüntüleyici). */
    public Map<String, Object> view(Snapshot s, Set<Long> allowed) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Integer> states = new LinkedHashMap<>();
        for (String st : OnCallRoutineReportCodes.TODAY_STATES) states.put(st, 0);
        Tally total = Tally.EMPTY;
        Tally totalPrev = Tally.EMPTY;
        int openTotal = 0, openHigh = 0;
        for (TeamCard c : s.teams()) {
            if (allowed != null && !allowed.contains(c.teamId())) continue;
            states.merge(c.todayState(), 1, Integer::sum);
            if (c.cur() != null) total = total.plus(c.cur());
            if (c.prev() != null) totalPrev = totalPrev.plus(c.prev());
            if (c.problemsOpen() != null) {
                for (Integer v : c.problemsOpen().values()) openTotal += v == null ? 0 : v;
                openHigh += c.problemsOpen().getOrDefault("HIGH", 0);
            }
            rows.add(row(c, s.weeks()));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("teams", rows.size());
        summary.put("today", states);
        summary.put("problems_open", s.problemsFailed() ? null : openTotal);
        summary.put("problems_high", s.problemsFailed() ? null : openHigh);
        summary.put("on_time_pct", s.complianceFailed() ? null : total.onTimePct());
        summary.put("on_time_pct_prev", s.complianceFailed() ? null : totalPrev.onTimePct());
        summary.put("settled_days", s.complianceFailed() ? null : total.settled());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", OnCallRoutineWire.z(OnCallRoutineStore.ts(s.at())));
        out.put("today", s.today().toString());
        out.put("window_days", OnCallRoutineReportCodes.COMPLIANCE_DAYS);
        out.put("weeks", s.weeks());
        out.put("summary", summary);
        out.put("teams", rows);
        out.put("truncated", s.truncated());
        out.put("today_unavailable", s.todayFailed());
        out.put("problems_unavailable", s.problemsFailed());
        out.put("compliance_unavailable", s.complianceFailed());
        out.put("trend_unavailable", s.trendFailed());
        return out;
    }

    static Map<String, Object> row(TeamCard c, List<String> weeks) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", c.teamId());
        m.put("team_name", c.teamName());
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("state", c.todayState());
        t.put("required", c.required());
        t.put("resolved", c.resolved());
        t.put("overdue", c.overdue());
        t.put("non_workday_reason", c.nonWorkdayReason());
        t.put("holiday_name", c.holidayName());
        m.put("today", t);
        m.put("responsible_name", c.responsibleName());
        if (c.problemsOpen() == null) {
            m.put("problems_open", null);
        } else {
            Map<String, Object> p = new LinkedHashMap<>();
            int sum = 0;
            for (String sev : OnCallRoutineCodes.SEVERITIES) {
                int v = c.problemsOpen().getOrDefault(sev, 0);
                p.put(sev, v);
                sum += v;
            }
            p.put("total", sum);
            m.put("problems_open", p);
        }
        m.put("compliance", c.cur() == null ? null : tallyWire(c.cur()));
        m.put("on_time_pct_prev", c.prev() == null ? null : c.prev().onTimePct());
        m.put("delta", c.cur() == null || c.prev() == null ? null
                : OnCallRoutineCompliance.delta(c.cur().onTimePct(), c.prev().onTimePct()));
        if (c.weekly() == null) {
            m.put("trend", null);
        } else {
            List<Map<String, Object>> tr = new ArrayList<>();
            for (String w : weeks) {
                Tally x = c.weekly().getOrDefault(w, Tally.EMPTY);
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("week", w);
                p.put("on_time_pct", x.onTimePct());
                p.put("settled", x.settled());
                tr.add(p);
            }
            m.put("trend", tr);
        }
        return m;
    }

    public static Map<String, Object> tallyWire(Tally t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("on_time_pct", t.onTimePct());
        m.put("settled", t.settled());
        m.put("on_time", t.onTime());
        m.put("completed", t.completed());
        m.put("partial", t.partial());
        m.put("incomplete", t.incomplete());
        m.put("missed", t.missed());
        m.put("late", t.late());
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görev etkinlik analizi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Görev etkinliği (son {@code days} gün, bugün dahil). Üç gruplu sorgu; şablondaki görevler için öneri. */
    public Map<String, Object> effectiveness(TeamCtx c, int days) {
        LocalDate to = svc.today();
        LocalDate from = to.minusDays(Math.max(1, days) - 1L);
        String f = from.toString();
        String t = to.toString();
        Map<String, int[]> byTask = new LinkedHashMap<>(); // [done, skipped, missed, pending]
        for (Object[] r : store.taskStateCounts(c.teamId(), f, t)) {
            int[] a = byTask.computeIfAbsent((String) r[0], k -> new int[4]);
            int n = (Integer) r[2];
            switch (String.valueOf(r[1])) {
                case OnCallRoutineCodes.DONE -> a[0] += n;
                case OnCallRoutineCodes.SKIPPED -> a[1] += n;
                case OnCallRoutineCodes.MISSED -> a[2] += n;
                default -> a[3] += n;
            }
        }
        Map<String, Integer> probs = new HashMap<>();
        for (Object[] r : store.problemCountsByTask(c.teamId(), f, t)) probs.put((String) r[0], (Integer) r[1]);
        Map<String, Object[]> titles = new HashMap<>();
        for (Object[] r : store.taskTitles(c.teamId(), f, t)) titles.put((String) r[0], r);
        Set<String> inTemplate = templateTaskIds(c);

        List<Map<String, Object>> tasks = new ArrayList<>();
        List<Map<String, Object>> review = new ArrayList<>();
        for (Map.Entry<String, int[]> e : byTask.entrySet()) {
            int[] a = e.getValue();
            int settled = a[0] + a[1] + a[2];
            int p = probs.getOrDefault(e.getKey(), 0);
            Object[] tt = titles.get(e.getKey());
            boolean current = inTemplate == null || inTemplate.contains(e.getKey());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("task_id", e.getKey());
            m.put("title", tt == null ? null : tt[1]);
            m.put("section_title", tt == null ? null : tt[2]);
            m.put("frequency", tt == null ? null : tt[3]);
            m.put("in_template", inTemplate == null ? null : current);
            m.put("occurrences", settled + a[3]);
            m.put("done", a[0]);
            m.put("skipped", a[1]);
            m.put("missed", a[2]);
            m.put("problems", p);
            m.put("skip_pct", OnCallRoutineCompliance.pct(a[1], settled));
            List<String> reasons = reviewReasons(settled, a[1], p);
            m.put("reasons", reasons);
            tasks.add(m);
            if (current && !reasons.isEmpty()) review.add(m);
        }
        review.sort((x, y) -> Integer.compare((Integer) y.get("occurrences"), (Integer) x.get("occurrences")));
        List<Map<String, Object>> catchers = new ArrayList<>();
        for (Map<String, Object> m : tasks) if ((Integer) m.get("problems") > 0) catchers.add(m);
        catchers.sort((x, y) -> {
            int cmp = Integer.compare((Integer) y.get("problems"), (Integer) x.get("problems"));
            return cmp != 0 ? cmp : String.valueOf(x.get("title")).compareTo(String.valueOf(y.get("title")));
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", f);
        out.put("to", t);
        out.put("days", days);
        out.put("rules", rules());
        out.put("review", review);
        out.put("top_catchers", catchers.subList(0, Math.min(OnCallRoutineReportCodes.TOP_CATCHERS, catchers.size())));
        out.put("tasks_seen", tasks.size());
        out.put("template_unreadable", inTemplate == null);
        return out;
    }

    /** Öneri kuralı (saf). {@code settled} = yapılan + atlanan + kaçırılan. */
    static List<String> reviewReasons(int settled, int skipped, int problems) {
        List<String> out = new ArrayList<>();
        if (settled >= OnCallRoutineReportCodes.NO_PROBLEM_MIN_OCCURRENCES && problems == 0) {
            out.add(OnCallRoutineReportCodes.REASON_NO_PROBLEMS);
        }
        if (settled >= OnCallRoutineReportCodes.MOSTLY_SKIPPED_MIN_OCCURRENCES
                && (long) skipped * 100 >= (long) settled * OnCallRoutineReportCodes.MOSTLY_SKIPPED_PCT) {
            out.add(OnCallRoutineReportCodes.REASON_MOSTLY_SKIPPED);
        }
        return out;
    }

    static Map<String, Object> rules() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("no_problem_min_occurrences", OnCallRoutineReportCodes.NO_PROBLEM_MIN_OCCURRENCES);
        m.put("mostly_skipped_min_occurrences", OnCallRoutineReportCodes.MOSTLY_SKIPPED_MIN_OCCURRENCES);
        m.put("mostly_skipped_pct", OnCallRoutineReportCodes.MOSTLY_SKIPPED_PCT);
        return m;
    }

    /** Şablondaki (etkin) görev kimlikleri; şablon okunamıyorsa null (öneri bütün görevlere bakar, "bilinmiyor"). */
    static Set<String> templateTaskIds(TeamCtx c) {
        if (c.template() == null || c.templateUnreadable()) return null;
        try {
            Set<String> ids = new HashSet<>();
            for (OnCallRoutineTemplate.Section s : c.template().sections()) {
                for (OnCallRoutineTemplate.Task task : s.tasks()) if (task.active()) ids.add(task.id());
            }
            return Collections.unmodifiableSet(ids);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
