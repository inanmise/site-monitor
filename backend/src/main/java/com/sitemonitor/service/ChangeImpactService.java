package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.util.AvailabilityMath;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Değişiklik geçmişindeki bir güncellemenin ETKİSİ (R3 öneri 8, 2026-12-10): değişiklikten önceki ve sonraki EŞİT
 * pencerede (en çok 7 gün; geçen süre daha kısaysa simetrik kısalır) açılan alarm sayısı, erişilebilirlik (saatlik özet,
 * {@link AvailabilityRows} kuralı + açıksa planlı bakım düşülür) ve ortalama yanıt süresi.
 *
 * <p>Pencereler TAM UTC saatleri: değişikliğin olduğu saat iki tarafa da girmez (o saatin özeti karışık). Önce:
 * {@code [Th − W, Th)}, sonra: {@code [Th + 1 sa, Th + 1 sa + W)}, W = min(168 sa, şimdiki tam saate kalan). W
 * {@value #MIN_WINDOW_HOURS} saatten kısaysa {@code early} ("henüz erken") — uydurma yüzde YOK.
 *
 * <p>Salt okunur; sabit sorgu sayısı: tek özet sorgusu + alarm anahtarı başına bir sorgu (en çok 3 anahtar). Sonuç pod
 * belleğinde {@value #CACHE_MS} ms saklanır (anahtar = değişiklik + pencere + bakım kuralı; okuma hatası saklanmaz).
 */
@Slf4j
@org.springframework.stereotype.Service
public class ChangeImpactService {

    public static final int MAX_WINDOW_HOURS = 168;
    public static final int MIN_WINDOW_HOURS = 24;
    /** Alarm sayımında okunan en çok satır (anahtar başına) — aşılırsa {@code capped}. */
    static final int ALARM_ROW_CAP = 1000;
    static final long CACHE_MS = 5 * 60_000L;
    static final int CACHE_MAX = 1000;
    static final int QUERY_TIMEOUT_S = 10;

    /** Durum kodları (kalıcı; frontend {@code chg.impact.state.<code>}). */
    public static final String MEASURED = "measured", EARLY = "early", UNSUPPORTED = "unsupported";

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH").withZone(ZoneOffset.UTC);

    /** Bir izlemenin etki hesabı girdisi. {@code rollupType} null = saatlik özeti olmayan tür (DNS, alan adı, nabız). */
    public record Target(String rollupType, String rollupKey, Collection<String> alarmKeys, Collection<String> alertTypes,
                         Map<String, Object> owner) {}

    private record Cached(long expiresAt, Map<String, Object> value) {}

    private final JdbcTemplate jdbc;
    private final AlertEventRepository alerts;
    private final AvailabilityPolicy policy;
    private final Map<String, Cached> memo = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ChangeImpactService(JdbcTemplate jdbc, AlertEventRepository alerts,
                               org.springframework.beans.factory.ObjectProvider<AvailabilityPolicy> policy) {
        this(jdbc, alerts, policy.getIfAvailable());
    }

    public ChangeImpactService(JdbcTemplate jdbc, AlertEventRepository alerts, AvailabilityPolicy policy) {
        this.jdbc = jdbc == null ? null : EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_S);
        this.alerts = alerts;
        this.policy = policy;
    }

    /** Pencere uzunluğu (saat): {@code min(168, tam saatlerde kalan)}; negatifse 0. */
    static int windowHours(Instant changeAt, Instant now) {
        Instant th = changeAt.truncatedTo(ChronoUnit.HOURS);
        Instant afterStart = th.plus(1, ChronoUnit.HOURS);
        Instant nowHour = now.truncatedTo(ChronoUnit.HOURS);
        long h = Duration.between(afterStart, nowHour).toHours();
        return (int) Math.max(0, Math.min(MAX_WINDOW_HOURS, h));
    }

    /** Okuma tarafı: değişikliğin etkisi. {@code alarmsAllowed} false → alarm bölümü hiç hesaplanmaz. */
    public Map<String, Object> impact(String memoKey, Instant changeAt, Instant now, Target target, boolean alarmsAllowed) {
        int w = windowHours(changeAt, now);
        Instant th = changeAt.truncatedTo(ChronoUnit.HOURS);
        Instant bFrom = th.minus(w, ChronoUnit.HOURS), aFrom = th.plus(1, ChronoUnit.HOURS), aTo = aFrom.plus(w, ChronoUnit.HOURS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window_hours", w);
        out.put("min_hours", MIN_WINDOW_HOURS);
        out.put("change_hour", HOUR.format(th));
        if (w < MIN_WINDOW_HOURS) {
            out.put("state", EARLY);
            // Ne zaman ölçülebilir: değişiklik saati + 1 sa + 24 sa
            out.put("measurable_at", ISO.format(aFrom.plus(MIN_WINDOW_HOURS, ChronoUnit.HOURS)) + "Z");
            return out;
        }
        boolean excludeMaint = policy != null && policy.excludeMaintenance();
        String key = memoKey + "|" + HOUR.format(th) + "|" + w + "|" + (excludeMaint ? 1 : 0) + "|" + (alarmsAllowed ? 1 : 0);
        long nowMs = System.currentTimeMillis();
        Cached c = memo.get(key);
        if (c != null && c.expiresAt() > nowMs) return c.value();

        out.put("state", MEASURED);
        out.put("before", Map.of("from", ISO.format(bFrom) + "Z", "to", ISO.format(th) + "Z"));
        out.put("after", Map.of("from", ISO.format(aFrom) + "Z", "to", ISO.format(aTo) + "Z"));
        boolean failed = false;
        if (alarmsAllowed) {
            Map<String, Object> a = alarms(target, bFrom, th, aFrom, aTo);
            if (a == null) failed = true;
            out.put("alarms", a);
        }
        if (target.rollupType() == null) {
            out.put("availability", Map.of("unavailable", "no_rollup"));
        } else {
            Map<String, Object>[] r = rollup(target, bFrom, th, aFrom, aTo, excludeMaint);
            if (r == null) {
                failed = true;
                out.put("availability", null);
                out.put("response", null);
            } else {
                out.put("availability", r[0]);
                out.put("response", r[1]);
            }
        }
        if (!failed) {
            if (memo.size() >= CACHE_MAX) memo.clear();
            memo.put(key, new Cached(nowMs + CACHE_MS, out));
        }
        return out;
    }

    /** Önce / sonra penceresinde AÇILAN alarm sayısı (sahiplik süzgecinden geçen); okunamazsa null. */
    Map<String, Object> alarms(Target t, Instant bFrom, Instant bTo, Instant aFrom, Instant aTo) {
        if (alerts == null || t.alarmKeys() == null || t.alarmKeys().isEmpty() || t.alertTypes() == null
                || t.alertTypes().isEmpty()) {
            return counts(0, 0, false);
        }
        String from = ISO.format(bFrom), to = ISO.format(aTo);
        String bTos = ISO.format(bTo), aFroms = ISO.format(aFrom);
        Set<Long> seen = new HashSet<>();
        long before = 0, after = 0;
        boolean capped = false;
        try {
            for (String k : t.alarmKeys()) {
                if (k == null || k.isBlank()) continue;
                List<AlertEvent> rows = alerts.findOverlappingNewest(k, t.alertTypes(), from, to,
                        PageRequest.of(0, ALARM_ROW_CAP));
                if (rows.size() >= ALARM_ROW_CAP) capped = true;
                for (AlertEvent e : rows) {
                    if (e.getId() != null && !seen.add(e.getId())) continue;
                    if (t.owner() != null && !EscalationService.closableBy(e, t.owner())) continue;
                    String at = e.getCreatedAt();
                    if (at == null) continue;
                    if (at.compareTo(from) >= 0 && at.compareTo(bTos) < 0) before++;
                    else if (at.compareTo(aFroms) >= 0 && at.compareTo(to) < 0) after++;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Değişiklik etkisi: alarm sayımı okunamadı: {}", ex.getClass().getSimpleName());
            return null;
        }
        return counts(before, after, capped);
    }

    static Map<String, Object> counts(long before, long after, boolean capped) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("before", before);
        m.put("after", after);
        m.put("change_pct", before > 0 ? (int) Math.round(100.0 * (after - before) / before) : null);
        if (capped) m.put("capped", true);
        return m;
    }

    /** Saatlik özetten iki taraf: [erişilebilirlik, yanıt]; okunamazsa null. */
    @SuppressWarnings("unchecked")
    Map<String, Object>[] rollup(Target t, Instant bFrom, Instant bTo, Instant aFrom, Instant aTo, boolean excludeMaint) {
        if (jdbc == null) return null;
        String bf = HOUR.format(bFrom), bt = HOUR.format(bTo), af = HOUR.format(aFrom), at = HOUR.format(aTo);
        long[] tot = new long[2], up = new long[2];
        double[] msSum = new double[2];
        long[] msW = new long[2];
        boolean[] maintSeen = new boolean[1];
        try {
            jdbc.query("SELECT hour_bucket, total_checks, up_checks, avg_response_ms, maint_checks, maint_up "
                            + "FROM monitor_check_hourly WHERE monitor_type = ? AND monitor_key = ? "
                            + "AND hour_bucket >= ? AND hour_bucket < ?",
                    rs -> {
                        String hb = rs.getString(1);
                        int side;
                        if (hb.compareTo(bf) >= 0 && hb.compareTo(bt) < 0) side = 0;
                        else if (hb.compareTo(af) >= 0 && hb.compareTo(at) < 0) side = 1;
                        else return;
                        long total = rs.getLong(2), ok = rs.getLong(3);
                        int ms = rs.getInt(4);
                        boolean msNull = rs.wasNull();
                        long mc = rs.getLong(5), mu = rs.getLong(6);
                        if (!msNull && total > 0) {
                            msSum[side] += (double) ms * total;
                            msW[side] += total;
                        }
                        if (excludeMaint && mc > 0) {
                            maintSeen[0] = true;
                            total = Math.max(0, total - mc);
                            ok = Math.max(0, ok - mu);
                        }
                        tot[side] += total;
                        up[side] += ok;
                    },
                    t.rollupType(), t.rollupKey(), bf, at);
        } catch (RuntimeException ex) {
            log.warn("Değişiklik etkisi: saatlik özet okunamadı: {}", ex.getClass().getSimpleName());
            return null;
        }
        Map<String, Object> avail = new LinkedHashMap<>();
        Double b = AvailabilityMath.pct(tot[0], up[0], 2), a = AvailabilityMath.pct(tot[1], up[1], 2);
        avail.put("before_pct", b);
        avail.put("after_pct", a);
        avail.put("delta_points", b == null || a == null ? null : Math.round((a - b) * 100.0) / 100.0);
        avail.put("checks_before", tot[0]);
        avail.put("checks_after", tot[1]);
        if (excludeMaint) avail.put("maintenance_excluded", true);
        if (maintSeen[0]) avail.put("maintenance_seen", true);
        Map<String, Object> resp = new LinkedHashMap<>();
        Integer rb = msW[0] > 0 ? (int) Math.round(msSum[0] / msW[0]) : null;
        Integer ra = msW[1] > 0 ? (int) Math.round(msSum[1] / msW[1]) : null;
        resp.put("before_ms", rb);
        resp.put("after_ms", ra);
        resp.put("change_pct", rb == null || ra == null || rb == 0 ? null : (int) Math.round(100.0 * (ra - rb) / rb));
        return new Map[]{avail, resp};
    }

    /** Test kancası. */
    void clearMemo() {
        memo.clear();
    }
}
