package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import jakarta.annotation.PreDestroy;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Kuantum geçişi TOPLU taraması (2026-12-11, paket B). Kişi ≤ {@value PqcHostList#MAX_HOSTS} ana bilgisayar yapıştırır;
 * her biri {@link PqcHostProbe} ile (paket A motoru) ölçülür. KİŞİSEL: yalnız başlatan okur / durdurur.
 *
 * <p><b>Çok pod.</b> Durum veritabanında ({@code pqc_bulk_scans} + {@code pqc_bulk_results}): ilerleme okuması başka bir
 * pod'a düşse de aynı satırları okur. Taramayı başlatan pod koşturur; {@value #HEARTBEAT_MS} ms'de bir nabız yazar. Nabzı
 * {@value #STALE_MS} ms'den eski RUNNING satırı (pod öldü) okunurken koşullu UPDATE ile {@code INTERRUPTED / STALE}
 * kapanır. Kişi başına tek koşan tarama {@code active_owner} tekil kısıtıyla (iki pod / iki sekme yarışında biri 409).
 *
 * <p><b>Sınırlar.</b> Kişi başına saatte {@value #PER_HOUR} tarama (kümede ortak sayaç — üçüncü taraf ana bilgisayarlara
 * trafik), pod başına {@value #MAX_PER_POD} eşzamanlı tarama, tarama başına {@value #CONCURRENCY} paralel ölçüm, ana
 * bilgisayar başına {@value #HOST_CAP_MS} ms, bütün tarama {@value #DEADLINE_MS} ms. {@code ContextClosedEvent} sonrası
 * yeni tarama başlamaz, koşanlar ilk dilimde durur ve {@code INTERRUPTED / SHUTDOWN} yazar.
 *
 * <p><b>SSH ve e-posta (paket K-B, 2026-12-24).</b> Satır {@code ssh://host[:port]} (ya da çıplak {@code host:22}) ise
 * {@link SshPqService} anahtar değişimini, {@code mx:alanadi} ise {@link PqcMailProbe} alan adının MX sunucularının
 * STARTTLS SMTP anahtar değişimini ölçer. Sonuç satırı {@link PqcProtocols} sözlüğüyle yazılır; seviye sütunu bir
 * önek ({@code S:} / {@code M:}) taşır, böylece TLS seviye sayımları bu satırları saymaz. Bir alan adının ilk MX
 * sunucusundan sonraki her MX, taramanın ana bilgisayar sınırından ({@value PqcHostList#MAX_HOSTS}) bir yer tüketir;
 * kalmayınca o MX {@code HOST_LIMIT} ile ölçülmeden listelenir. Hiçbiri sertifikanın PQC seviyesini değiştirmez.
 */
@Slf4j
@Service
public class PqcBulkScanService {

    public static final int PER_HOUR = 10;
    public static final int MAX_PER_POD = 2;
    public static final int CONCURRENCY = 6;
    public static final long DEADLINE_MS = 15 * 60_000L;
    public static final long HOST_CAP_MS = 90_000L;
    public static final long HEARTBEAT_MS = 5_000L;
    public static final long STALE_MS = 60_000L;
    public static final long KEEP_MS = 30L * 24 * 3_600_000L;
    public static final int LIST_LIMIT = 20;
    static final int PRUNE_BATCH = 200;
    static final String RATE_SCOPE = "pqc-bulk-scan";
    /**
     * Her deyimin sorgu zaman aşımı (sn, 2026-12-24 prod kapısı): koordinatörün nabız / sonuç / bitiş yazımları ve okuma
     * uçları bir kilit beklemesinde havuzun soket süresince asılı kalmasın. Ayrı şablon, aynı veri kaynağı (işlemlere katılır).
     */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String CANCELLED = "CANCELLED";
    public static final String INTERRUPTED = "INTERRUPTED";
    public static final String FAILED = "FAILED";
    /** Bitiş nedenleri (kalıcı; arayüz {@code pqb.end.<kod>}). */
    public static final List<String> END_REASONS = List.of("DEADLINE", "CANCELLED", "SHUTDOWN", "STALE", "ERROR");

    /** Başlatma sonucu. */
    public enum Outcome { STARTED, NO_HOSTS, RUNNING_EXISTS, RATE_LIMITED, BUSY, CLOSING }

    public record StartResult(Outcome outcome, Map<String, Object> scan, PqcHostList.Parsed parsed, long retryAfterSeconds,
                              Long runningId) {}

    static final ObjectMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final PqcHostProbe probe;
    /** Paket K-B: SSH ve e-posta (MX) sondaları; yoksa (elle kurulan testler) o türler "ölçülemedi" yazılır. */
    private SshPqService ssh;
    private PqcMailProbe mail;
    private com.sitemonitor.service.lockout.RateLimitCounterService limiter;
    private final Semaphore podSlots = new Semaphore(MAX_PER_POD);
    private final ExecutorService coordinators = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pqc-bulk-coord-" + COORD.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger COORD = new AtomicInteger();
    /** Bu pod'da koşan taramalar → yerel iptal işareti (nabzı beklemeden durur). */
    private final Map<Long, Boolean> localCancel = new ConcurrentHashMap<>();
    volatile boolean closing;
    LongSupplier clock = System::currentTimeMillis;

    @Value("${site.monitor.pqc.scan.enabled:true}")
    boolean enabled = true;

    public PqcBulkScanService(JdbcTemplate jdbc, PqcHostProbe probe) {
        this.jdbc = com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_SECONDS);
        this.probe = probe;
    }

    /** Test dikişi: deyimlerin sorgu zaman aşımı (sn); paylaşılan şablonda -1. */
    int queryTimeoutSeconds() {
        return jdbc.getQueryTimeout();
    }

    /**
     * Nabız / bayatlık / zaman damgaları VERİTABANI saatiyle (inceleme 2026-12-12): pod saatleri arasındaki kayma bir
     * pod'un koşan taramasını başka pod'un okumasında "bayat" saymasın. Bean yoksa (elle kurulan testler) pod saati.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDbClock(com.sitemonitor.service.checks.DbClock dbClock) {
        if (dbClock != null) this.clock = dbClock::nowMs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSsh(SshPqService ssh) {
        this.ssh = ssh;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMail(PqcMailProbe mail) {
        this.mail = mail;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLimiter(com.sitemonitor.service.lockout.RateLimitCounterService limiter) {
        this.limiter = limiter;
    }

    static final String SQL_INSERT = "INSERT INTO pqc_bulk_scans(owner_user_id, owner_name, active_owner, status, use_proxy, "
            + "total_count, done_count, invalid_count, targets_json, cancel_requested, pod, created_ms, heartbeat_ms) "
            + "VALUES (?, ?, ?, 'RUNNING', ?, ?, 0, ?, ?, FALSE, ?, ?, ?)";
    static final String SQL_HEARTBEAT = "UPDATE pqc_bulk_scans SET heartbeat_ms = ?, done_count = ? "
            + "WHERE id = ? AND status = 'RUNNING' AND cancel_requested = FALSE";
    static final String SQL_FINISH = "UPDATE pqc_bulk_scans SET status = ?, end_reason = ?, finished_ms = ?, done_count = ?, "
            + "active_owner = NULL WHERE id = ? AND status = 'RUNNING'";
    static final String SQL_SETTLE_STALE = "UPDATE pqc_bulk_scans SET status = 'INTERRUPTED', end_reason = 'STALE', "
            + "finished_ms = ?, active_owner = NULL WHERE status = 'RUNNING' AND heartbeat_ms < ? AND owner_user_id = ?";
    /** Sahibi geri dönmese de bayat RUNNING satırı kapanır (budama / periyodik süpürme; ≤ PRUNE_BATCH id). */
    static final String SQL_STALE_IDS = "SELECT id FROM pqc_bulk_scans WHERE status = 'RUNNING' AND heartbeat_ms < ? "
            + "ORDER BY id LIMIT " + PRUNE_BATCH;
    static final String SQL_CANCEL = "UPDATE pqc_bulk_scans SET cancel_requested = TRUE "
            + "WHERE id = ? AND owner_user_id = ? AND status = 'RUNNING'";
    static final String SQL_CANCEL_STALE = "UPDATE pqc_bulk_scans SET status = 'CANCELLED', end_reason = 'CANCELLED', "
            + "finished_ms = ?, active_owner = NULL WHERE id = ? AND owner_user_id = ? AND status = 'RUNNING' AND heartbeat_ms < ?";
    static final String SQL_RESULT = "INSERT INTO pqc_bulk_results(scan_id, idx, host, port, level, status, result_json, "
            + "created_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
    static final String SQL_COLS = "id, owner_user_id, owner_name, status, end_reason, use_proxy, total_count, done_count, "
            + "invalid_count, cancel_requested, created_ms, heartbeat_ms, finished_ms";

    // ── Başlatma ─────────────────────────────────────────────────────────────────────────────────────────────────

    public StartResult start(long ownerId, String ownerName, String text, boolean useProxy) {
        return start(ownerId, ownerName, text, useProxy, false);
    }

    /**
     * @param nodes paket K-A: her A/AAAA adresini ayrıca ölç (yük dengeleyici düğümleri; vekilden geçen kayıtta yapılmaz)
     */
    public StartResult start(long ownerId, String ownerName, String text, boolean useProxy, boolean nodes) {
        PqcHostList.Parsed parsed = PqcHostList.parse(text);
        if (!enabled || closing) return new StartResult(Outcome.CLOSING, null, parsed, 0, null);
        if (parsed.entries().isEmpty()) return new StartResult(Outcome.NO_HOSTS, null, parsed, 0, null);
        long now = clock.getAsLong();
        settleStale(now);
        prune(now);
        jdbc.update(SQL_SETTLE_STALE, now, now - STALE_MS, ownerId);
        Long running = runningId(ownerId);
        if (running != null) return new StartResult(Outcome.RUNNING_EXISTS, null, parsed, 0, running);

        String rateKey = com.sitemonitor.service.lockout.RateLimitCounterService.key(RATE_SCOPE, String.valueOf(ownerId));
        var limit = new com.sitemonitor.service.lockout.RateLimitCounterService.Limit(3_600_000L, PER_HOUR, 3_600_000L);
        com.sitemonitor.service.lockout.RateLimitCounterService.State taken = null;
        if (limiter != null) {
            // blok sürerken deneme SAYILMAZ (reddedilen istek bloğu uzatmaz): önce yalnız oku
            long blocked = limiter.blockedSeconds(rateKey);
            if (blocked > 0) return new StartResult(Outcome.RATE_LIMITED, null, parsed, blocked, null);
            taken = limiter.hit(rateKey, limit);
            if (taken.attempts() > PER_HOUR) {
                limiter.release(rateKey, limit, taken);
                long wait = Math.max(1L, (taken.blockedUntil() - now + 999) / 1000);
                return new StartResult(Outcome.RATE_LIMITED, null, parsed, wait, null);
            }
        }
        if (!podSlots.tryAcquire()) {
            if (limiter != null) limiter.release(rateKey, limit, taken);
            return new StartResult(Outcome.BUSY, null, parsed, 5, null);
        }
        long id;
        List<PqcScanRunner.Target> targets = new ArrayList<>();
        for (int i = 0; i < parsed.entries().size(); i++) {
            PqcHostList.Entry e = parsed.entries().get(i);
            targets.add(new PqcScanRunner.Target(i, e.host(), e.port(), useProxy, e.kind()));
        }
        try {
            id = insert(ownerId, ownerName, useProxy, targets, parsed.errors().size(), now);
        } catch (DataIntegrityViolationException dup) {
            podSlots.release();
            if (limiter != null) limiter.release(rateKey, limit, taken);
            return new StartResult(Outcome.RUNNING_EXISTS, null, parsed, 0, runningId(ownerId));
        } catch (RuntimeException e) {
            podSlots.release();
            if (limiter != null) limiter.release(rateKey, limit, taken);
            throw e;
        }
        localCancel.put(id, Boolean.FALSE);
        try {
            coordinators.execute(() -> coordinate(id, targets, nodes));
        } catch (RejectedExecutionException e) {
            localCancel.remove(id);
            podSlots.release();
            jdbc.update(SQL_FINISH, FAILED, "ERROR", clock.getAsLong(), 0, id);
        }
        return new StartResult(Outcome.STARTED, summary(id), parsed, 0, id);
    }

    private long insert(long ownerId, String ownerName, boolean useProxy, List<PqcScanRunner.Target> targets,
                        int invalid, long now) {
        List<Map<String, Object>> tj = new ArrayList<>();
        for (PqcScanRunner.Target t : targets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("i", t.index());
            m.put("h", t.host());
            m.put("p", t.port());
            if (PqcProtocols.isProtocol(t.kind())) m.put("k", t.kind());
            tj.add(m);
        }
        String targetsJson = JSON.writeValueAsString(tj);
        String name = ownerName == null ? null : (ownerName.length() > 200 ? ownerName.substring(0, 200) : ownerName);
        String pod = SchedulerService.instanceId();
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(SQL_INSERT, new String[] {"id"});
            ps.setLong(1, ownerId);
            ps.setString(2, name);
            ps.setLong(3, ownerId);
            ps.setBoolean(4, useProxy);
            ps.setInt(5, targets.size());
            ps.setInt(6, invalid);
            ps.setString(7, targetsJson);
            ps.setString(8, pod == null ? null : (pod.length() > 120 ? pod.substring(0, 120) : pod));
            ps.setLong(9, now);
            ps.setLong(10, now);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) throw new IllegalStateException("pqc_bulk_scans id");
        return key.longValue();
    }

    private Long runningId(long ownerId) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM pqc_bulk_scans WHERE owner_user_id = ? AND status = 'RUNNING' "
                + "ORDER BY id DESC", Long.class, ownerId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ── Koşturma (başlatan pod, tek koordinatör iş parçacığı) ─────────────────────────────────────────────────────

    void coordinate(long id, List<PqcScanRunner.Target> targets) {
        coordinate(id, targets, false);
    }

    void coordinate(long id, List<PqcScanRunner.Target> targets, boolean nodes) {
        AtomicInteger done = new AtomicInteger();
        long[] lastBeat = {clock.getAsLong()};
        boolean[] lost = {false};
        PqcScanRunner.End end = PqcScanRunner.End.STOPPED;
        String status = INTERRUPTED;
        String reason = "ERROR";
        // MX genişlemesi ana bilgisayar sınırından düşer (paket K-B): ek MX sunucuları için ortak havuz
        AtomicInteger mxPool = new AtomicInteger(Math.max(0, PqcHostList.MAX_HOSTS - targets.size()));
        try {
            long deadline = clock.getAsLong() + DEADLINE_MS;
            java.util.function.BooleanSupplier halted = () -> closing || Boolean.TRUE.equals(localCancel.get(id));
            end = PqcScanRunner.run(targets, CONCURRENCY, deadline, HOST_CAP_MS, () -> {
                if (halted.getAsBoolean()) return true;
                long now = clock.getAsLong();
                if (now - lastBeat[0] >= HEARTBEAT_MS) {
                    lastBeat[0] = now;
                    if (jdbc.update(SQL_HEARTBEAT, now, done.get(), id) == 0) { lost[0] = true; return true; }
                }
                return false;
            }, t -> probeTarget(t, deadline, mxPool, halted, nodes), (t, res) -> {
                saveResult(id, t, res);
                done.incrementAndGet();
            }, clock);
            if (end == PqcScanRunner.End.COMPLETE) { status = DONE; reason = null; }
            else if (end == PqcScanRunner.End.DEADLINE) { status = DONE; reason = "DEADLINE"; }
            else if (closing) { status = INTERRUPTED; reason = "SHUTDOWN"; }
            else if (Boolean.TRUE.equals(localCancel.get(id)) || cancelRequested(id)) { status = CANCELLED; reason = "CANCELLED"; }
            else if (lost[0]) { status = INTERRUPTED; reason = "STALE"; }
        } catch (RuntimeException e) {
            log.warn("Kuantum toplu taraması yarıda kaldı (#{}): {}", id, e.getClass().getSimpleName());
            status = FAILED;
            reason = "ERROR";
        } finally {
            try {
                jdbc.update(SQL_FINISH, status, reason, clock.getAsLong(), done.get(), id);
            } catch (RuntimeException e) {
                log.warn("Kuantum toplu taraması sonlandırılamadı (#{}): {}", id, e.getClass().getSimpleName());
            }
            localCancel.remove(id);
            podSlots.release();
        }
        log.info("Kuantum toplu taraması #{} bitti: {} ({}), {}/{} ana bilgisayar", id, status, reason, done.get(), targets.size());
    }

    /**
     * Türüne göre ölçüm (paket K-B). E-posta girdisi ana bilgisayar tavanından 5 sn önce ve tarama bitişinden önce
     * kendini bitirir; ek MX sunucuları {@code mxPool}'dan yuva alır.
     */
    Map<String, Object> probeTarget(PqcScanRunner.Target t, long scanDeadline, AtomicInteger mxPool,
                                    java.util.function.BooleanSupplier halted) {
        return probeTarget(t, scanDeadline, mxPool, halted, false);
    }

    Map<String, Object> probeTarget(PqcScanRunner.Target t, long scanDeadline, AtomicInteger mxPool,
                                    java.util.function.BooleanSupplier halted, boolean nodes) {
        String k = t.kind();
        if (PqcHostList.KIND_SSH.equals(k)) {
            return ssh == null ? PqcProtocols.unmeasured(k, t.host(), t.port(), "error", "probe_failed")
                    : ssh.probe(t.host(), t.port(), t.useProxy());
        }
        if (PqcHostList.KIND_MAIL.equals(k)) {
            if (mail == null) return PqcProtocols.unmeasured(k, t.host(), t.port(), "error", "probe_failed");
            long budget = Math.min(HOST_CAP_MS - 5_000L, scanDeadline - clock.getAsLong());
            return mail.probe(t.host(), t.useProxy(), budget, () -> takeSlot(mxPool), halted);
        }
        // nodes kapalıyken eski 3'lü çağrı (paket K-A öncesi davranış; düğüm ölçümü istenmedi)
        return nodes ? probe.probe(t.host(), t.port(), t.useProxy(), true) : probe.probe(t.host(), t.port(), t.useProxy());
    }

    /** SAF: havuzdan bir yuva (0'ın altına inmez). */
    static boolean takeSlot(AtomicInteger pool) {
        return pool.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0;
    }

    private boolean cancelRequested(long id) {
        try {
            Boolean b = jdbc.queryForObject("SELECT cancel_requested FROM pqc_bulk_scans WHERE id = ?", Boolean.class, id);
            return Boolean.TRUE.equals(b);
        } catch (RuntimeException e) {
            return false;
        }
    }

    void saveResult(long scanId, PqcScanRunner.Target t, Map<String, Object> res) {
        String json = JSON.writeValueAsString(res);
        String level = PqcProtocols.isProtocol(t.kind())
                ? PqcProtocols.levelColumn(t.kind(), PqcProtocols.verdictOf(res))
                : res.get("level") instanceof String s ? s : PqcReadiness.UNKNOWN;
        String status = res.get("status") instanceof String s ? s : "error";
        jdbc.update(SQL_RESULT, scanId, t.index(), t.host(), t.port(), level, status, json, clock.getAsLong());
    }

    // ── Okuma / iptal ────────────────────────────────────────────────────────────────────────────────────────────

    /** Kişinin son taramaları (≤ {@value #LIST_LIMIT}) + seviye sayıları (tek gruplu sorgu). */
    public List<Map<String, Object>> list(long ownerId) {
        long now = clock.getAsLong();
        jdbc.update(SQL_SETTLE_STALE, now, now - STALE_MS, ownerId);
        List<Map<String, Object>> rows = jdbc.query("SELECT " + SQL_COLS + " FROM pqc_bulk_scans WHERE owner_user_id = ? "
                + "ORDER BY created_ms DESC, id DESC LIMIT " + LIST_LIMIT, (rs, i) -> row(rs), ownerId);
        if (rows.isEmpty()) return rows;
        Map<Long, Map<String, Integer>> counts = new LinkedHashMap<>();
        List<Object> ids = new ArrayList<>();
        for (Map<String, Object> r : rows) ids.add(r.get("id"));
        String in = String.join(", ", Collections.nCopies(ids.size(), "?"));
        jdbc.query("SELECT scan_id, level, COUNT(*) FROM pqc_bulk_results WHERE scan_id IN (" + in + ") GROUP BY scan_id, level",
                rs -> {
                    counts.computeIfAbsent(rs.getLong(1), k -> new LinkedHashMap<>())
                            .put(rs.getString(2) == null ? PqcReadiness.UNKNOWN : rs.getString(2), rs.getInt(3));
                }, ids.toArray());
        for (Map<String, Object> r : rows) {
            Map<String, Integer> c = counts.getOrDefault((Long) r.get("id"), Map.of());
            Map<String, Integer> levels = new LinkedHashMap<>();
            for (String l : PqcReadiness.LEVELS) levels.put(l, c.getOrDefault(l, 0));
            r.put("levels", levels);
            r.put("protocols", protocolCounts(c));
        }
        return rows;
    }

    /**
     * SAF (paket K-B): {@code level} sütunu sayılarından SSH / e-posta karar sayıları. Yalnız satırı olan türler yazılır
     * (TLS-only taramada boş harita); her türde bütün kararlar sıfır dahil.
     */
    static Map<String, Map<String, Integer>> protocolCounts(Map<String, Integer> byLevel) {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        for (var e : byLevel.entrySet()) {
            String kind = PqcProtocols.kindOfColumn(e.getKey());
            if (kind == null) continue;
            Map<String, Integer> m = out.computeIfAbsent(kind, k -> {
                Map<String, Integer> z = new LinkedHashMap<>();
                for (String v : PqcProtocols.VERDICTS) z.put(v, 0);
                return z;
            });
            m.merge(PqcProtocols.verdictOfColumn(e.getKey()), e.getValue(), Integer::sum);
        }
        Map<String, Map<String, Integer>> ordered = new LinkedHashMap<>();
        for (String k : List.of(PqcHostList.KIND_SSH, PqcHostList.KIND_MAIL)) if (out.containsKey(k)) ordered.put(k, out.get(k));
        return ordered;
    }

    /** Tek tarama (yalnız sahibi; yoksa null) + {@code after}'dan sonraki sonuç satırları. */
    public Map<String, Object> get(long ownerId, long id, long afterResultId) {
        long now = clock.getAsLong();
        jdbc.update(SQL_SETTLE_STALE, now, now - STALE_MS, ownerId);
        List<Map<String, Object>> rows = jdbc.query("SELECT " + SQL_COLS + ", targets_json FROM pqc_bulk_scans "
                + "WHERE id = ? AND owner_user_id = ?", (rs, i) -> {
                    Map<String, Object> m = row(rs);
                    m.put("_targets", rs.getString("targets_json"));
                    return m;
                }, id, ownerId);
        if (rows.isEmpty()) return null;
        Map<String, Object> scan = rows.get(0);
        String targetsJson = (String) scan.remove("_targets");
        List<Map<String, Object>> results = new ArrayList<>();
        long[] lastId = {Math.max(0L, afterResultId)};
        Set<Integer> doneIdx = new HashSet<>();
        jdbc.query("SELECT id, idx, result_json FROM pqc_bulk_results WHERE scan_id = ? AND id > ? ORDER BY id",
                rs -> {
                    long rid = rs.getLong(1);
                    lastId[0] = Math.max(lastId[0], rid);
                    Map<String, Object> m = readMap(rs.getString(3));
                    m.put("i", rs.getInt(2));
                    results.add(m);
                }, id, Math.max(0L, afterResultId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scan", scan);
        out.put("results", results);
        out.put("last_id", lastId[0]);
        boolean finished = !RUNNING.equals(scan.get("status"));
        out.put("complete", finished);
        if (finished) {
            // bitmiş taramada ölçülmeyen hedefler (süre / iptal / kapanış) ADIYLA listelenir — sessiz düşme yok
            jdbc.query("SELECT idx FROM pqc_bulk_results WHERE scan_id = ?", rs -> { doneIdx.add(rs.getInt(1)); }, id);
            List<Map<String, Object>> missing = new ArrayList<>();
            String why = scan.get("end_reason") instanceof String s ? s.toLowerCase(Locale.ROOT) : "unknown";
            for (Map<String, Object> t : readList(targetsJson)) {
                int i = t.get("i") instanceof Number n ? n.intValue() : -1;
                if (i < 0 || doneIdx.contains(i)) continue;
                String h = String.valueOf(t.get("h"));
                int p = t.get("p") instanceof Number n ? n.intValue() : PqcHostList.DEFAULT_PORT;
                String k = t.get("k") instanceof String ks && PqcProtocols.isProtocol(ks) ? ks : PqcHostList.KIND_TLS;
                Map<String, Object> m = PqcProtocols.isProtocol(k) ? PqcProtocols.unmeasured(k, h, p, "not_scanned", why)
                        : PqcHostProbe.unmeasured(h, p, "not_scanned", why);
                m.put("i", i);
                missing.add(m);
            }
            out.put("not_scanned", missing);
        }
        return out;
    }

    /** İptal: sahibin koşan taraması. Koşturan pod nabzı ölü ise burada doğrudan kapatılır. false = yok / bitmiş. */
    public boolean cancel(long ownerId, long id) {
        long now = clock.getAsLong();
        // Önce sahiplik (koşullu UPDATE): yerel durdurma bayrağı YALNIZ sahibin isteği eşleşince kurulur —
        // başkasının iptal isteği (yanıtı "bulunamadı") taramayı bu pod'da durdurmamalı
        int n = jdbc.update(SQL_CANCEL, id, ownerId);
        int stale = jdbc.update(SQL_CANCEL_STALE, now, id, ownerId, now - STALE_MS);
        if ((n > 0 || stale > 0) && localCancel.containsKey(id)) localCancel.put(id, Boolean.TRUE);
        return n > 0;
    }

    /** Tarama özeti (başlatma yanıtı). */
    Map<String, Object> summary(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + SQL_COLS + " FROM pqc_bulk_scans WHERE id = ?",
                (rs, i) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Periyodik süpürme (her pod; koşullu UPDATE / DELETE idempotent): nabzı ölmüş RUNNING satırları kapanır (sahibi hiç
     * geri dönmese de {@code active_owner} kilidi kalkar) ve eski taramalar budanır. Sınırlı (≤ 2 × PRUNE_BATCH satır).
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${site.monitor.pqc.scan.sweep-ms:600000}",
            initialDelayString = "${site.monitor.pqc.scan.sweep-initial-delay-ms:300000}")
    public void sweep() {
        if (closing) return;
        long now = clock.getAsLong();
        settleStale(now);
        prune(now);
    }

    /** Sahipten bağımsız: bayat RUNNING satırları INTERRUPTED / STALE. Hata yutulur. */
    public int settleStale(long now) {
        try {
            List<Long> ids = jdbc.queryForList(SQL_STALE_IDS, Long.class, now - STALE_MS);
            if (ids.isEmpty()) return 0;
            String in = String.join(", ", Collections.nCopies(ids.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(now);
            args.add(now - STALE_MS);
            args.addAll(ids);
            return jdbc.update("UPDATE pqc_bulk_scans SET status = 'INTERRUPTED', end_reason = 'STALE', finished_ms = ?, "
                    + "active_owner = NULL WHERE status = 'RUNNING' AND heartbeat_ms < ? AND id IN (" + in + ")", args.toArray());
        } catch (RuntimeException e) {
            log.debug("Kuantum toplu tarama bayat süpürmesi: {}", e.getMessage());
            return 0;
        }
    }

    /** 30 günden eski bitmiş taramalar (≤ {@value #PRUNE_BATCH} / çağrı) ve sonuçları silinir. Hata yutulur. */
    public int prune(long now) {
        try {
            List<Long> ids = jdbc.queryForList("SELECT id FROM pqc_bulk_scans WHERE created_ms < ? AND status <> 'RUNNING' "
                    + "ORDER BY id LIMIT " + PRUNE_BATCH, Long.class, now - KEEP_MS);
            if (ids.isEmpty()) return 0;
            String in = String.join(", ", Collections.nCopies(ids.size(), "?"));
            jdbc.update("DELETE FROM pqc_bulk_results WHERE scan_id IN (" + in + ")", ids.toArray());
            return jdbc.update("DELETE FROM pqc_bulk_scans WHERE id IN (" + in + ")", ids.toArray());
        } catch (RuntimeException e) {
            log.debug("Kuantum toplu tarama budaması: {}", e.getMessage());
            return 0;
        }
    }

    private Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("owner_name", rs.getString("owner_name"));
        m.put("status", rs.getString("status"));
        m.put("end_reason", rs.getString("end_reason"));
        m.put("use_proxy", rs.getBoolean("use_proxy"));
        m.put("total", rs.getInt("total_count"));
        m.put("done", rs.getInt("done_count"));
        m.put("invalid_count", rs.getInt("invalid_count"));
        m.put("cancel_requested", rs.getBoolean("cancel_requested"));
        m.put("created_at", Instant.ofEpochMilli(rs.getLong("created_ms")).toString());
        long fin = rs.getLong("finished_ms");
        m.put("finished_at", rs.wasNull() ? null : Instant.ofEpochMilli(fin).toString());
        m.put("heartbeat_age_ms", Math.max(0L, clock.getAsLong() - rs.getLong("heartbeat_ms")));
        return m;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> readMap(String json) {
        try {
            Object o = JSON.readValue(json == null ? "{}" : json, Map.class);
            return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> readList(String json) {
        try {
            Object o = JSON.readValue(json == null ? "[]" : json, List.class);
            List<Map<String, Object>> out = new ArrayList<>();
            if (o instanceof List<?> l) for (Object x : l) if (x instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Kapanış: yalnız bayrak (bekleme / veritabanı yok) — koşan koordinatörler ilk dilimde durur. */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    @PreDestroy
    void destroy() {
        closing = true;
        coordinators.shutdownNow();
    }
}
