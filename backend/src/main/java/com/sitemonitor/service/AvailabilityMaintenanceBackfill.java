package com.sitemonitor.service;

import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.schedule.SideJob;
import com.sitemonitor.service.schema.DeferredIndexBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Planlı bakımı geçmiş erişilebilirlikten düşmek için TEK SEFERLİK geriye dönük iş (R1, 2026-12-03, §11).
 *
 * <p>Yeni sürümden sonra her kontrol satırı yazıldığı anda {@code in_maintenance} işaretini alır ({@code SchedulerService
 * .maintenanceMark}); bu iş ÖNCEKİ ham satırları, bakım pencerelerinin TANIMINDAN işaretler ve özet tablolarını
 * ({@code monitor_check_hourly / daily} — bakım sayaçları {@code maint_checks / maint_up}) üretim SQL'iyle yeniden yazar:
 * <ol>
 *   <li><b>İşaretleme</b>: bugün kayıtlı ve ETKİN her pencerenin (tek seferlik ya da yinelenen) ham verinin kapsadığı
 *       dönemdeki oluşumları ({@link MaintenanceService#occurrencesBetween}) için türün ham tablosunda, hedef anahtarı
 *       (alarm anahtarı: url / host / alan adı / ad) eşleşen izlemelerin o aralıktaki satırları — "tüm izlemeler"
 *       penceresinde türün bütün satırları — {@code in_maintenance = TRUE} olur. Koşullu ({@code IS NULL OR FALSE}): yeniden
 *       çalışma zararsız.</li>
 *   <li><b>Özet</b>: işaretli ham satırı olan 7 günlük dilimlerde özet satırları {@link AvailabilityRollupRecompute}'un dilim
 *       kuralıyla (tek işlemde sil + üretim SQL'iyle yaz) yeniden hesaplanır — bakım sayaçları dolar.</li>
 * </ol>
 *
 * <p><b>Sınırlar (bilinçli)</b>: silinmiş ya da şu an DURAKLATILMIŞ pencereler yeniden kurulamaz (geçmişi yok) — onların
 * dönemi bakım sayılmaz. Ham verinin silindiği eski özet kovaları olduğu gibi kalır (bakım düşülmeden sayılmış haliyle).
 * Durum İzleme ({@code uptime_checks.maintenance}) zaten yazıldığı anda işaretlenir ve özeti bakımı hep dışlar — dokunulmaz.
 *
 * <p>Desen {@link AvailabilityRollupRecompute} ile aynı: pod başına imleç, {@value #LOCK} kilidi, nişan kilit İÇİNDE yeniden
 * okunur ve yalnız iş bitince yazılır, başka sürüm koşan canlı pod varken (ya da okunamazken) beklenir, tur bütçesi
 * {@value #RUN_BUDGET_MS} ms, cümle başına {@value #STATEMENT_TIMEOUT_S} sn zaman aşımı, pod başına {@value #MAX_ATTEMPTS}
 * başarısız deneme. PostgreSQL dışında iş yok: nişan yazılır.
 */
@Slf4j
@Service
public class AvailabilityMaintenanceBackfill {

    /** Kalıcı nişan anahtarı — yeniden adlandırma (yeniden koşturur). */
    static final String KEY = "2026-12-03-availability-maintenance-backfill";
    static final String LOCK = "availability-maintenance-backfill";
    static final int MAX_ATTEMPTS = 24;
    static final long TICK_MS = 3_600_000L;
    static final Duration LOCK_TTL = Duration.ofMinutes(120);
    static final long RUN_BUDGET_MS = 120L * 60_000L;
    static final int STATEMENT_TIMEOUT_S = 600;
    /** Oluşum okuma parçası ({@code occurrencesBetween} 32 günle sınırlı). */
    static final int CHUNK_DAYS = 30;
    /** Pencere başına en çok oluşum (yinelenen günlük pencerede ~1 yıllık ham veri); aşılırsa WARN, kalanı işaretlenmez. */
    static final int MAX_OCCURRENCES_PER_WINDOW = 1_000;
    /** Tek {@code IN} listesinde en çok hedef anahtarı. */
    static final int MAX_TARGETS_PER_STATEMENT = 500;
    static final int SLICE_DAYS = AvailabilityRollupRecompute.SLICE_DAYS;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Ham tablo → izleme tablosu + alarm anahtarı sütunu (bakım hedefi = alarm anahtarı). {@code rollup} null = özeti yok. */
    record Source(String rollup, String raw, String monitorTable, String keyCol) {}

    static final List<Source> SOURCES = List.of(
            new Source("PORT", "port_checks", "port_monitors", "host"),
            new Source("PING", "ping_checks", "ping_monitors", "host"),
            new Source("KEYWORD", "keyword_results", "keyword_monitors", "url"),
            new Source("HTTP", "http_checks", "http_monitors", "url"),
            new Source("PAGE", "page_checks", "page_monitors", "url"),
            new Source("SCRIPTED", "scripted_checks", "scripted_monitors", "name"),
            new Source("PAGESPEED", "pagespeed_checks", "pagespeed_monitors", "url"),
            new Source("DBQUERY", "dbquery_checks", "dbquery_monitors", "name"),
            new Source(null, "dns_records", "dns_monitors", "domain"));

    enum Phase { MARK, ROLLUP }

    enum Outcome { DONE, PROGRESS, FAILED }

    /** Pod başına kaldığı yer: aşama + kaynak sırası + (özet aşamasında) sonraki dilim. */
    record Cursor(Phase phase, int source, Instant next) {}

    /** Bir bakım oluşumu: [start, end) + hedef anahtarları (boş liste + {@code all} = tüm izlemeler). */
    record Occurrence(Instant start, Instant end, boolean all, List<String> targets) {}

    private final JdbcTemplate jdbc;
    private final ObjectProvider<SchedulerService> scheduler;
    private final ObjectProvider<DeploymentHistoryService> history;
    private final ObjectProvider<MaintenanceWindowRepository> windows;
    private final ObjectProvider<MaintenanceService> maintenance;
    private final ObjectProvider<AvailabilityRollupRecompute> recompute;
    private final AtomicInteger failures = new AtomicInteger();
    private volatile boolean markerSeen;
    private volatile Cursor cursor;
    /** Test edilebilir saat (ms). */
    LongSupplier clock = System::currentTimeMillis;

    public AvailabilityMaintenanceBackfill(JdbcTemplate jdbc, ObjectProvider<SchedulerService> scheduler,
                                           ObjectProvider<DeploymentHistoryService> history,
                                           ObjectProvider<MaintenanceWindowRepository> windows,
                                           ObjectProvider<MaintenanceService> maintenance,
                                           ObjectProvider<AvailabilityRollupRecompute> recompute) {
        this.jdbc = jdbc;
        this.scheduler = scheduler;
        this.history = history;
        this.windows = windows;
        this.maintenance = maintenance;
        this.recompute = recompute;
    }

    @Scheduled(initialDelayString = "${site.monitor.availability-maintenance-backfill.initial-delay-ms:1200000}", fixedDelay = TICK_MS)
    public void run() {
        if (failures.get() >= MAX_ATTEMPTS) return;
        if (done()) return;
        if (!singleVersion()) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null) return;
        Runnable body = this::runUnderLock;
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, TICK_MS, body))) body.run();
    }

    void runUnderLock() {
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null) return;
        try {
            Optional<Outcome> r = s.callWithSchedulerLock(LOCK, LOCK_TTL, this::backfillLocked);
            if (r.isEmpty()) return;
            if (r.get() == Outcome.FAILED) noteFailure(null);
            else failures.set(0);
        } catch (RuntimeException e) {
            noteFailure(e);
        }
    }

    private void noteFailure(RuntimeException e) {
        int n = failures.incrementAndGet();
        if (n >= MAX_ATTEMPTS) {
            log.error("Planlı bakımın geçmiş erişilebilirlikten düşülmesi {} denemede tamamlanamadı — bu pod yeniden denemeyi "
                    + "bırakıyor (nişan yazılmadı; pod yeniden başlayınca ya da başka pod yeniden dener)", n, e);
        } else if (e != null) {
            log.warn("Planlı bakım geriye dönük işaretleme başarısız (bir saat sonra yeniden denenecek): {}", e.toString());
        }
    }

    /** Başka sürüm koşan canlı pod yok mu; okunamazsa "hayır". Geçmiş servisi yoksa "evet". */
    boolean singleVersion() {
        DeploymentHistoryService h = history.getIfAvailable();
        if (h == null) return true;
        var others = h.liveOtherVersions();
        if (others == null) return false;
        return others.isEmpty();
    }

    /** Nişan yazılmış mı; okunamazsa "evet" (bu tur koşmaz). */
    boolean done() {
        if (markerSeen) return true;
        try {
            jdbc.execute(StandaloneMonitorDeletionBackfill.MARKERS_DDL);
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM schema_patch_markers WHERE patch_key = ?", Integer.class, KEY);
            boolean seen = n != null && n > 0;
            if (seen) markerSeen = true;
            return seen;
        } catch (RuntimeException e) {
            log.debug("Planlı bakım geriye dönük işaretleme nişanı okunamadı: {}", e.getMessage());
            return true;
        }
    }

    Boolean postgres() {
        return DeferredIndexBuilder.postgresOrNull(jdbc.getDataSource());
    }

    /** Kilit altında: kaldığı yerden sürdürür; tümü bitince nişanı yazar. */
    Outcome backfillLocked() {
        if (done()) return Outcome.DONE;
        Boolean pg = postgres();
        if (pg == null) {
            log.warn("Planlı bakım geriye dönük işaretleme: veritabanı türü okunamadı — bir saat sonra yeniden denenecek");
            return Outcome.FAILED;
        }
        if (!pg) {
            writeMarker(0);
            return Outcome.DONE;
        }
        long started = clock.getAsLong();
        Instant now = Instant.ofEpochMilli(started);
        Instant end = now.truncatedTo(ChronoUnit.HOURS);
        Cursor c = cursor;
        long marked = 0;
        // 1) İşaretleme
        if (c == null || c.phase() == Phase.MARK) {
            List<MaintenanceWindow> ws = activeWindows();
            int startSource = c == null ? 0 : Math.max(0, c.source());
            for (int i = startSource; i < SOURCES.size(); i++) {
                Outcome pause = pauseReason(started);
                if (pause != null) {
                    cursor = new Cursor(Phase.MARK, i, null);
                    log.info("Planlı bakım geriye dönük işaretleme yarıda bırakıldı ({} tablosundan sürecek; bu turda {} satır)",
                            SOURCES.get(i).raw(), marked);
                    return pause;
                }
                Source s = SOURCES.get(i);
                Instant from = firstDay(s.raw());
                if (from == null || ws.isEmpty()) continue;
                for (Occurrence o : occurrences(ws, from, end)) marked += mark(s, o);
                cursor = new Cursor(Phase.MARK, i + 1, null);
            }
            c = new Cursor(Phase.ROLLUP, 0, null);
            cursor = c;
        }
        // 2) Özet — yalnız işaretli ham satırı olan dilimler
        AvailabilityRollupRecompute rr = recompute.getIfAvailable();
        if (rr == null) {
            log.warn("Planlı bakım geriye dönük işaretleme: özet yeniden hesap bileşeni yok — bir saat sonra yeniden denenecek");
            return Outcome.FAILED;
        }
        List<AvailabilityRollupRecompute.Unit> units = AvailabilityRollupRecompute.units();
        Instant todayStart = now.truncatedTo(ChronoUnit.DAYS);
        long written = 0;
        for (int i = Math.max(0, c.source()); i < SOURCES.size(); i++) {
            Source s = SOURCES.get(i);
            if (s.rollup() == null) continue;
            AvailabilityRollupRecompute.Unit unit = units.stream().filter(u -> s.rollup().equals(u.type())).findFirst().orElse(null);
            if (unit == null) continue;
            Instant from = rr.firstSafeDay(s.raw());
            if (from == null) continue;
            if (c.source() == i && c.next() != null && c.next().isAfter(from)) from = c.next();
            for (Instant sl = from; sl.isBefore(end); sl = sl.plus(SLICE_DAYS, ChronoUnit.DAYS)) {
                Outcome pause = pauseReason(started);
                if (pause != null) {
                    cursor = new Cursor(Phase.ROLLUP, i, sl);
                    log.info("Planlı bakım özet yeniden hesabı yarıda bırakıldı ({} {}'ten sürecek)", s.rollup(), ISO.format(sl));
                    return pause;
                }
                Instant e = sl.plus(SLICE_DAYS, ChronoUnit.DAYS);
                if (e.isAfter(end)) e = end;
                if (hasMarked(s.raw(), sl, e)) written += rr.recomputeSlice(unit, sl, e, todayStart);
                cursor = new Cursor(Phase.ROLLUP, i, e);
            }
            cursor = new Cursor(Phase.ROLLUP, i + 1, null);
        }
        writeMarker(marked);
        cursor = null;
        log.info("Planlı bakım geçmiş erişilebilirlikten düşüldü (bakım pencerelerinin tanımından; bu turda {} ham satır "
                + "işaretlendi, {} özet kovası yeniden yazıldı) — tek seferlik iş tamam", marked, written);
        return Outcome.DONE;
    }

    /** Kayıtlı ETKİN pencereler (duraklatılmış / silinmiş pencerenin geçmişi kurulamaz). Okuma hatası istisna olarak çıkar. */
    List<MaintenanceWindow> activeWindows() {
        MaintenanceWindowRepository r = windows.getIfAvailable();
        if (r == null) return List.of();
        List<MaintenanceWindow> out = r.findByActiveTrue();
        return out == null ? List.of() : out;
    }

    /** Pencerelerin [from, to) aralığıyla kesişen oluşumları (30 günlük parçalarla; pencere başına tavanlı). */
    List<Occurrence> occurrences(List<MaintenanceWindow> ws, Instant from, Instant to) {
        MaintenanceService ms = maintenance.getIfAvailable();
        if (ms == null) return List.of();
        List<Occurrence> out = new ArrayList<>();
        for (MaintenanceWindow w : ws) {
            boolean all = Boolean.TRUE.equals(w.getAllMonitors());
            List<String> targets = all ? List.of() : ms.targetsOf(w);
            if (!all && targets.isEmpty()) continue;
            int n = 0;
            java.util.Set<Instant> seen = new java.util.HashSet<>();   // parça sınırına taşan oluşum iki parçada da görünür
            outer:
            for (Instant a = from; a.isBefore(to); a = a.plus(CHUNK_DAYS, ChronoUnit.DAYS)) {
                Instant b = a.plus(CHUNK_DAYS, ChronoUnit.DAYS);
                if (b.isAfter(to)) b = to;
                for (Instant[] o : ms.occurrencesBetween(w, a, b, MAX_OCCURRENCES_PER_WINDOW)) {
                    if (!seen.add(o[0])) continue;
                    Instant s = o[0].isBefore(from) ? from : o[0];
                    Instant e = o[1].isAfter(to) ? to : o[1];
                    if (!e.isAfter(s)) continue;
                    out.add(new Occurrence(s, e, all, targets));
                    if (++n >= MAX_OCCURRENCES_PER_WINDOW) {
                        log.warn("Planlı bakım geriye dönük işaretleme: pencere #{} için {} oluşumdan fazlası işaretlenmedi",
                                w.getId(), MAX_OCCURRENCES_PER_WINDOW);
                        break outer;
                    }
                }
            }
        }
        return out;
    }

    /** Bir oluşumun ham satırlarını işaretler; işaretlenen satır sayısı. */
    long mark(Source s, Occurrence o) {
        String f = ISO.format(o.start());
        String t = ISO.format(o.end());
        if (o.all()) {
            return update(markSql(s, 0), f, t);
        }
        long n = 0;
        List<String> targets = o.targets();
        for (int i = 0; i < targets.size(); i += MAX_TARGETS_PER_STATEMENT) {
            List<String> part = targets.subList(i, Math.min(targets.size(), i + MAX_TARGETS_PER_STATEMENT));
            List<Object> args = new ArrayList<>(part.size() + 2);
            args.add(f);
            args.add(t);
            args.addAll(part);
            n += update(markSql(s, part.size()), args.toArray());
        }
        return n;
    }

    /**
     * İşaretleme cümlesi — yalnız KOD sabitleri birleştirilir (kullanıcı değeri parametredir). {@code targets} 0 = tüm
     * izlemeler. Parametre sırası: alt / üst sınır, sonra hedef anahtarları.
     */
    static String markSql(Source s, int targets) {
        String sql = "UPDATE " + s.raw() + " SET in_maintenance = TRUE WHERE checked_at >= ? AND checked_at < ? "
                + "AND (in_maintenance IS NULL OR in_maintenance = FALSE)";
        if (targets <= 0) return sql;
        return sql + " AND monitor_id IN (SELECT id FROM " + s.monitorTable() + " WHERE " + s.keyCol() + " IN ("
                + String.join(",", Collections.nCopies(targets, "?")) + "))";
    }

    /** Dilimde işaretli ham satır var mı (özet yalnız o dilimlerde yeniden yazılır). */
    boolean hasMarked(String raw, Instant from, Instant to) {
        Boolean any = jdbc.execute((ConnectionCallback<Boolean>) con -> {
            try (PreparedStatement ps = con.prepareStatement("SELECT 1 FROM " + raw
                    + " WHERE checked_at >= ? AND checked_at < ? AND in_maintenance = TRUE LIMIT 1")) {
                ps.setQueryTimeout(STATEMENT_TIMEOUT_S);
                ps.setString(1, ISO.format(from));
                ps.setString(2, ISO.format(to));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
        return Boolean.TRUE.equals(any);
    }

    /** Ham tablonun en eski gününün başı (UTC); satır yoksa null. */
    Instant firstDay(String raw) {
        String oldest = jdbc.execute((ConnectionCallback<String>) con -> {
            try (PreparedStatement ps = con.prepareStatement("SELECT MIN(checked_at) FROM " + raw)) {
                ps.setQueryTimeout(STATEMENT_TIMEOUT_S);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
        if (oldest == null || oldest.length() < 10) return null;
        try {
            return LocalDate.parse(oldest.substring(0, 10)).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Outcome pauseReason(long started) {
        SchedulerService s = scheduler.getIfAvailable();
        if (s != null && s.sideJobsStopping()) return Outcome.PROGRESS;
        if (s != null && !s.schedulerLockHeld(LOCK)) return Outcome.PROGRESS;
        if (clock.getAsLong() - started > RUN_BUDGET_MS) return Outcome.PROGRESS;
        return null;
    }

    private long update(String sql, Object... args) {
        Integer n = jdbc.execute((ConnectionCallback<Integer>) con -> update(con, sql, args));
        return n == null ? 0 : n;
    }

    private static int update(Connection con, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setQueryTimeout(STATEMENT_TIMEOUT_S);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps.executeUpdate();
        }
    }

    private void writeMarker(long marked) {
        try {
            jdbc.update("INSERT INTO schema_patch_markers (patch_key, applied_at, rows_affected) VALUES (?, ?, ?)",
                    KEY, ISO.format(Instant.ofEpochMilli(clock.getAsLong())), (int) Math.min(marked, Integer.MAX_VALUE));
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            log.debug("Planlı bakım geriye dönük işaretleme nişanı başka pod tarafından yazılmış");
        }
        markerSeen = true;
    }

    /** Test kancası: pod başına imleç. */
    Cursor cursor() { return cursor; }
}
