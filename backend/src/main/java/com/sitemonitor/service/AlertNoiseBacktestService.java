package com.sitemonitor.service;

import com.sitemonitor.service.evalstate.EvalStateSql;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Gürültü önerisi geri-testi (R3 Öneri 12, 2026-12-10): bir FLAPPING / SHORT_OUTAGES / SLOW_THRESHOLD_TIGHT önerisinin
 * hedefindeki izlemenin SON 30 GÜNÜN SAKLI kontrol satırları, aday teyit sayısı / aralığı ve aday yavaşlık eşiği ile
 * YENİDEN OYNATILIR: "şimdiki ayarla kaç alarm açılırdı, adayla kaç açılır, algılama ne kadar gecikir, hangi kısa kesintiler
 * kaçar". Sonuç YAKLAŞIKTIR — saklı satırlar zamanlanmış kontrollerin aralığında örneklenmiştir; teyit zincirinin gerçek
 * zamanlaması bilinmez. Hiçbir ayarı, satırı ya da alarmı DEĞİŞTİRMEZ.
 *
 * <p><b>Kesinti dönemi:</b> elle tetiklenen satırlar ({@code manual}) dışarıda; dönem bir ZAMANLANMIŞ (recheck olmayan) başarısız
 * satırla başlar, sonraki ilk başarılı satırla (zamanlanmış ya da teyit / kurtarma yeniden kontrolü — dönemin SONUNU bulmak için
 * yeniden kontrol satırları da okunur) biter. Alt sınır = son başarısız satır − başlangıç, üst sınır = ilk başarılı satır −
 * başlangıç (açık dönemde şimdi). Teyit kuralı: {@code c × d} saniye boyunca sürmeyen arıza alarm açmaz ({@code c = 0} →
 * hemen). Alt sınır ≥ c·d → açılırdı; üst sınır &lt; c·d → açılmazdı; arası "belirsiz" (ayrı sayılır, asla açılmış sayılmaz).
 *
 * <p><b>Yavaşlık:</b> yalnız alınabilen (başarılı) satırların süresi; dönem zamanlanmış yavaş satırla başlar, eşiğin altına
 * inen ilk satırla biter (başarısız satırlar dönemi ne uzatır ne bitirir). Ping'in yavaşlığı taban yüzdesidir — geri-test
 * desteklenmez ({@code slow.supported = false}). Sayfa Hızı'nda yalnız yük süresi eşiği ({@code max_load_ms}) denenir.
 *
 * <p><b>Sınırlar:</b> tek sorgu, ≤ {@link #MAX_ROWS} satır (en yeniler tutulur — {@code truncated}), {@link #QUERY_TIMEOUT_S} sn
 * sorgu zaman aşımı, tek izleme biçimi ({@code monitor_id IN (?, ?) … ORDER BY monitor_id DESC, checked_at DESC}). Hata =
 * istisna (çağıran 503 döner; okunamayan sonuç asla "alarm yok" değildir).
 */
@Service
@Slf4j
public class AlertNoiseBacktestService {

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    public static final int DAYS = 30;
    public static final int MAX_ROWS = 100_000;
    public static final int QUERY_TIMEOUT_S = 10;
    public static final int CANDIDATE_MAX_ATTEMPTS = 10;
    public static final int MIN_INTERVAL_S = 5, MAX_INTERVAL_S = 3600;
    public static final int MIN_SLOW_MS = 1, MAX_SLOW_MS = 600_000;
    /** Geri-test edilebilen izleme türleri (yol adları, sıra kalıcı — frontend {@code BACKTEST_TYPES} aynası). */
    public static final List<String> TYPES = List.of("http", "keyword", "ping", "port", "pagespeed");

    /** Tür → (kontrol tablosu, izleme tablosu, süre sütunu, başarısızlık ifadesi, ek satır süzgeci). */
    record Spec(String table, String monitorTable, String msCol, String failExpr, String extraFilter, boolean slowSupported,
                boolean pageSpeed) {}

    static final Map<String, Spec> SPECS = new LinkedHashMap<>();
    static {
        for (String t : TYPES) {
            MonitorSparklineService.Kind k = MonitorSparklineService.KINDS.get(t);
            boolean ping = "ping".equals(t);
            SPECS.put(t, new Spec(k.table(), k.monitorTable(), k.msCol(), k.failExpr(),
                    ping ? AvailabilityRows.PING_MEASURED : null, !ping, "pagespeed".equals(t)));
        }
    }

    private final JdbcTemplate jdbc;
    private final AlertKeyOwnershipService ownership;
    Clock clock = Clock.systemUTC();
    int maxRows = MAX_ROWS;

    @Autowired
    public AlertNoiseBacktestService(JdbcTemplate jdbc, AlertKeyOwnershipService ownership) {
        this.jdbc = EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_S);
        this.ownership = ownership;
    }

    /** Görülebilir izleme (kimlik, ad, takım) — hedefi taşıyan, türü eşleşen ve oturumun görebildiği ilk satır ya da null. */
    public record Target(String type, long id, String name, Long teamId, Boolean active) {}

    /** İstek: türün hedefi, istenen izleme kimliği (yoksa ilk görülebilir), aday değerler (null = şimdiki). */
    public record Request(String type, String target, Long monitorId, Integer attempts, Integer intervalSeconds, Integer slowMs) {}

    /**
     * Hedefteki görülebilir izlemeyi bulur. {@code monitorId} verilmişse YALNIZ o (hedefte değilse ya da görülemiyorsa null —
     * IDOR: başka hedefin izlemesi bu uçtan okunamaz). Hata = istisna.
     */
    public Target resolve(String type, String target, Long monitorId, Predicate<Long> canViewTeam) {
        return resolve(type, target, monitorId, canViewTeam, false);
    }

    /**
     * {@code teamlessVisible}: takımsız izleme yalnız TÜM izlemeyi gören oturuma açıktır (genel görüntüleyici / 7/24 —
     * {@code SessionScope.seesAllMonitoring}; liste uçlarının kuralı, 2026-12-24). Kapsamlı oturum için takımsız = 404.
     */
    public Target resolve(String type, String target, Long monitorId, Predicate<Long> canViewTeam, boolean teamlessVisible) {
        if (!SPECS.containsKey(type) || target == null || target.isBlank()) return null;
        for (AlertKeyOwnershipService.KeyMonitor km : ownership.monitorsOn(List.of(target), 50)) {
            if (!type.equals(km.type()) || km.id() == null) continue;
            if (monitorId != null && !monitorId.equals(km.id())) continue;
            if (km.teamId() == null ? !teamlessVisible : !canViewTeam.test(km.teamId())) continue;
            return new Target(type, km.id(), km.name(), km.teamId(), km.active());
        }
        return null;
    }

    /** Geri-testi koşar (okuma + oynatma). Hata = istisna. */
    public Map<String, Object> run(Target target, Request req) {
        Spec spec = SPECS.get(target.type());
        Settings cur = readSettings(spec, target.id());
        Instant now = clock.instant();
        Instant from = now.minus(Duration.ofDays(DAYS));
        List<Row> rows = readRows(spec, target.id(), from, now);
        boolean truncated = rows.size() > maxRows;
        if (truncated) rows = rows.subList(0, maxRows);
        rows = new ArrayList<>(rows);
        Collections.reverse(rows);   // eskiden yeniye

        int candAttempts = req.attempts() != null ? req.attempts() : cur.attempts();
        int candInterval = req.intervalSeconds() != null ? req.intervalSeconds() : cur.intervalSeconds();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("approximate", true);
        out.put("monitor", Map.of("type", target.type(), "id", target.id(), "name", target.name() == null ? "" : target.name()));
        out.put("days", DAYS);
        out.put("from", ISO.format(from));
        out.put("to", ISO.format(now));
        out.put("rows", rows.size());
        out.put("truncated", truncated);
        if (truncated && !rows.isEmpty()) out.put("covered_from", ISO.format(rows.get(0).t()));

        List<Episode> outages = outageEpisodes(rows, now);
        Map<String, Object> confirm = new LinkedHashMap<>();
        Map<String, Object> curOut = simulate(outages, cur.attempts(), cur.intervalSeconds());
        Map<String, Object> candOut = simulate(outages, candAttempts, candInterval);
        confirm.put("current", curOut);
        confirm.put("candidate", candOut);
        confirm.put("episodes", outages.size());
        confirm.put("extra_delay_seconds", (long) candAttempts * candInterval - (long) cur.attempts() * cur.intervalSeconds());
        confirm.put("missed_short", missed(outages, cur.attempts(), cur.intervalSeconds(), candAttempts, candInterval));
        out.put("confirm", confirm);

        Map<String, Object> slow = new LinkedHashMap<>();
        slow.put("supported", spec.slowSupported());
        if (spec.slowSupported()) {
            Integer curThr = cur.slowMs();
            Integer candThr = req.slowMs() != null ? req.slowMs() : curThr;
            slow.put("current_threshold_ms", curThr);
            slow.put("candidate_threshold_ms", candThr);
            if (curThr != null) {
                Map<String, Object> s = simulate(slowEpisodes(rows, curThr, now), cur.attempts(), cur.intervalSeconds());
                slow.put("current", s);
            } else {
                slow.put("current", null);
            }
            if (candThr != null) {
                List<Episode> ce = slowEpisodes(rows, candThr, now);
                Map<String, Object> s = simulate(ce, candAttempts, candInterval);
                slow.put("candidate", s);
            } else {
                slow.put("candidate", null);
            }
        }
        out.put("slow", slow);
        return out;
    }

    // ── Okuma ──────────────────────────────────────────────────────────────────────────────────────

    record Settings(int attempts, int intervalSeconds, Integer slowMs) {}

    Settings readSettings(Spec spec, long id) {
        String sql = spec.pageSpeed()
                ? "SELECT confirm_attempts, confirm_interval_seconds, max_load_ms AS thr, NULL AS slow_on FROM " + spec.monitorTable() + " WHERE id = ?"
                : spec.slowSupported()
                ? "SELECT confirm_attempts, confirm_interval_seconds, slow_threshold_ms AS thr, slow_response_enabled AS slow_on FROM " + spec.monitorTable() + " WHERE id = ?"
                : "SELECT confirm_attempts, confirm_interval_seconds, NULL AS thr, NULL AS slow_on FROM " + spec.monitorTable() + " WHERE id = ?";
        List<Settings> got = jdbc.query(sql, (rs, i) -> {
            int a = rs.getInt("confirm_attempts");
            if (rs.wasNull()) a = 3;
            int d = rs.getInt("confirm_interval_seconds");
            if (rs.wasNull()) d = 30;
            int thr = rs.getInt("thr");
            boolean thrNull = rs.wasNull();
            Integer slow = null;
            if (spec.pageSpeed()) {
                if (!thrNull && thr > 0) slow = thr;
            } else if (spec.slowSupported()) {
                boolean on = rs.getBoolean("slow_on");
                if (!rs.wasNull() && on && !thrNull && thr > 0) slow = thr;
            }
            return new Settings(Math.max(0, a), Math.max(0, d), slow);
        }, id);
        if (got.isEmpty()) throw new IllegalStateException("izleme satırı okunamadı");
        return got.get(0);
    }

    record Row(Instant t, boolean fail, boolean recheck, Long ms) {}

    /** En yeniden eskiye, en çok {@code maxRows + 1} satır (fazlası {@code truncated}). */
    List<Row> readRows(Spec spec, long id, Instant from, Instant to) {
        String sql = "SELECT checked_at, " + spec.failExpr() + " AS f, recheck, " + spec.msCol() + " AS ms FROM " + spec.table()
                + " WHERE monitor_id IN (?, ?) AND checked_at >= ? AND checked_at <= ?"
                + " AND " + AvailabilityRows.NOT_MANUAL
                + (spec.extraFilter() != null ? " AND " + spec.extraFilter() : "")
                + " ORDER BY monitor_id DESC, checked_at DESC LIMIT ?";
        return jdbc.query(sql, (rs, i) -> {
            Instant t = parse(rs.getString("checked_at"));
            boolean f = rs.getInt("f") == 1;
            boolean re = rs.getBoolean("recheck");
            if (rs.wasNull()) re = false;
            long ms = rs.getLong("ms");
            Long msv = rs.wasNull() ? null : ms;
            return new Row(t, f, re, msv);
        }, id, id, ISO.format(from), ISO.format(to), maxRows + 1).stream().filter(r -> r.t() != null).toList();
    }

    private static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return Instant.parse(iso.endsWith("Z") ? iso : iso + "Z"); } catch (Exception e) { return null; }
    }

    // ── Oynatma (saf) ──────────────────────────────────────────────────────────────────────────────

    /** Bir sorun dönemi: başlangıç, son kötü satır, ilk iyi satır (açıkta null). */
    record Episode(Instant start, Instant lastBad, Instant firstGood, Instant now) {
        long lowerSeconds() { return Duration.between(start, lastBad).getSeconds(); }
        long upperSeconds() { return Duration.between(start, firstGood != null ? firstGood : now).getSeconds(); }
        boolean ongoing() { return firstGood == null; }
    }

    /** Kesinti dönemleri — eskiden yeniye sıralı satırlardan. */
    static List<Episode> outageEpisodes(List<Row> rows, Instant now) {
        return episodes(rows, now, Row::fail, r -> !r.fail());
    }

    /**
     * Yavaşlık dönemleri: başarılı satırda süre eşiğin ÜSTÜNDE ise kötü, altında ya da eşitse iyi; başarısız / süresiz satır
     * nötr (dönemi ne başlatır, ne uzatır, ne bitirir).
     */
    static List<Episode> slowEpisodes(List<Row> rows, int thresholdMs, Instant now) {
        return episodes(rows, now,
                r -> !r.fail() && r.ms() != null && r.ms() > thresholdMs,
                r -> !r.fail() && r.ms() != null && r.ms() <= thresholdMs);
    }

    private static List<Episode> episodes(List<Row> rows, Instant now, Predicate<Row> bad, Predicate<Row> good) {
        List<Episode> out = new ArrayList<>();
        Instant start = null, last = null;
        for (Row r : rows) {
            if (start == null) {
                if (!r.recheck() && bad.test(r)) { start = r.t(); last = r.t(); }
                continue;
            }
            if (bad.test(r)) { last = r.t(); continue; }
            if (good.test(r)) {
                out.add(new Episode(start, last, r.t(), now));
                start = null; last = null;
            }
        }
        if (start != null) out.add(new Episode(start, last, null, now));
        return out;
    }

    enum Verdict { OPENS, NO, UNCERTAIN }

    static Verdict verdict(Episode e, int attempts, int intervalSeconds) {
        if (attempts <= 0) return Verdict.OPENS;
        long need = (long) attempts * Math.max(0, intervalSeconds);
        if (e.lowerSeconds() >= need) return Verdict.OPENS;
        if (e.upperSeconds() < need) return Verdict.NO;
        return Verdict.UNCERTAIN;
    }

    static Map<String, Object> simulate(List<Episode> eps, int attempts, int intervalSeconds) {
        int opens = 0, uncertain = 0;
        for (Episode e : eps) {
            Verdict v = verdict(e, attempts, intervalSeconds);
            if (v == Verdict.OPENS) opens++;
            else if (v == Verdict.UNCERTAIN) uncertain++;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attempts", attempts);
        m.put("interval_seconds", intervalSeconds);
        m.put("wait_seconds", (long) attempts * intervalSeconds);
        m.put("episodes", eps.size());
        m.put("alarms", opens);
        m.put("uncertain", uncertain);
        return m;
    }

    /**
     * Şimdiki ayarla KESİN açılan ama adayla KESİN açılmayan dönemler (kaçırılacak kısa kesintiler): sayı + en uzun süre (üst
     * sınır, sn) + belirsiz kalanlar.
     */
    static Map<String, Object> missed(List<Episode> eps, int curA, int curD, int candA, int candD) {
        int count = 0, uncertain = 0;
        long longest = 0;
        for (Episode e : eps) {
            if (verdict(e, curA, curD) != Verdict.OPENS) continue;
            Verdict c = verdict(e, candA, candD);
            if (c == Verdict.NO) { count++; longest = Math.max(longest, e.upperSeconds()); }
            else if (c == Verdict.UNCERTAIN) uncertain++;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", count);
        m.put("longest_seconds", count == 0 ? null : longest);
        m.put("uncertain", uncertain);
        return m;
    }

    /** Geri-test destekli türler (frontend bu listeyi okur). */
    public static Set<String> types() { return SPECS.keySet(); }
}
