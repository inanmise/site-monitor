package com.sitemonitor.service.yearreview;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Yıl Özeti (2026-12-31): yıl listesi, yılın verisi (süren yıl canlı + bellek önbelleği, biten yıl dondurulmuş anlık
 * görüntüden), yeniden hesaplama ve dondurma. Hesap {@link YearReviewCompute}'ta; burada yalnız önbellek, anlık görüntü
 * ({@code year_review_snapshots}) ve metin bindirmesi var.
 *
 * <p>Önbellek: yıl başına bir hesap, {@link #CACHE_MS} (10 dk) geçerli; {@code fresh} isteği en erken {@link #FRESH_MIN_MS}
 * (30 sn) sonra yeniden hesaplatır. Aynı anda tek hesap ({@link #computeLock}, en çok {@link #LOCK_WAIT_MS} beklenir);
 * meşgulken eski hesap döner, hiç yoksa {@link BusyException} (denetleyici 503 + Retry-After).
 */
@Slf4j
@Service
public class YearReviewService {

    /** İlk sürüm 2026-05-16 — daha önceki yılın verisi yok. */
    public static final int FIRST_YEAR = 2026;
    public static final long CACHE_MS = 10 * 60_000L;
    public static final long FRESH_MIN_MS = 30_000L;
    public static final long LOCK_WAIT_MS = 3_000L;
    /** Yıl durumu (API, kalıcı). */
    public static final String STATE_LIVE = "live";
    public static final String STATE_FROZEN = "frozen";
    public static final String STATE_PENDING = "pending_freeze";
    /**
     * Biten yıl en erken yeni yılın 1 Ocak'ında bu saatte (İstanbul) dondurulur: izleme sayıları {@code monitor_check_daily}
     * (UTC günleri) tablosundan okunur ve 31 Aralık UTC günü ancak gece temizliğinde (03:00 İstanbul) yazılır.
     */
    public static final LocalTime FREEZE_NOT_BEFORE = LocalTime.of(6, 0);
    /** Okunamayan / eksik bölümlü sonuç ve eksik izleme günü bu ana dek (2 Ocak, aynı saat) beklenir. */
    public static final LocalTime GRACE_END_TIME = LocalTime.of(6, 0);
    /** İç {@code errors} değerlerinden kalıcı olanlar (yeniden hesapla düzeltmez): saklama süresi dışında kalan veri. */
    static final Set<String> PERMANENT_ERRORS = Set.of("retention");
    /** İzleme bölümüne eklenen işaret: 31 Aralık günlük özeti dondurma anında henüz yazılmamıştı. */
    static final String ERR_LAST_DAY = "last_day";
    static final String ERR_NOT_READY = "not_ready";

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final YearReviewCompute compute;
    private final YearReviewTexts texts;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();
    private final ReentrantLock computeLock = new ReentrantLock();

    @Autowired
    public YearReviewService(YearReviewCompute compute, YearReviewTexts texts, JdbcTemplate base) {
        this(compute, texts, base, Clock.systemUTC());
    }

    YearReviewService(YearReviewCompute compute, YearReviewTexts texts, JdbcTemplate base, Clock clock) {
        this.compute = compute;
        this.texts = texts;
        this.jdbc = EvalStateSql.withQueryTimeout(base, YearReviewCompute.QUERY_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    /** Hesap şu an yapılamıyor (başka bir hesap sürüyor ve elde eski sonuç yok). */
    public static class BusyException extends RuntimeException {
        public BusyException() {
            super(Msg.t("Yıl özeti şu an hesaplanıyor. Birkaç saniye sonra yeniden deneyin.",
                    "The year in review is being calculated right now. Try again in a few seconds."));
        }
    }

    record Cached(Map<String, Object> payload, long atMs) { }

    public int currentYear() {
        return YearReviewPeriod.currentYear(clock.instant());
    }

    public boolean validYear(int year) {
        return year >= FIRST_YEAR && year <= currentYear();
    }

    /** Seçilebilir yıllar, yeniden eskiye: {@code year}, {@code state}, {@code computed_at} (anlık görüntü varsa). */
    public List<Map<String, Object>> years() {
        Map<Integer, Object[]> snaps = new HashMap<>();
        try {
            jdbc.query("SELECT review_year, computed_at, frozen FROM year_review_snapshots", rs -> {
                snaps.put(rs.getInt(1), new Object[]{rs.getString(2), rs.getBoolean(3)});
            });
        } catch (RuntimeException e) {
            log.warn("Yıl özeti anlık görüntüleri okunamadı: {}", e.getClass().getSimpleName());
        }
        int now = currentYear();
        List<Map<String, Object>> out = new ArrayList<>();
        for (int y = now; y >= FIRST_YEAR; y--) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("year", y);
            Object[] s = snaps.get(y);
            if (y == now) m.put("state", STATE_LIVE);
            else m.put("state", s != null && Boolean.TRUE.equals(s[1]) ? STATE_FROZEN : STATE_PENDING);
            m.put("computed_at", s == null ? null : s[0] + "Z");
            out.add(m);
        }
        return out;
    }

    /**
     * Yılın verisi + metinler. Biten yılın anlık görüntüsü varsa oradan ({@code source: snapshot}); yoksa canlı hesap
     * ({@code pending_freeze: true}). Süren yıl canlı ({@code source: live}).
     */
    public Map<String, Object> get(int year, boolean fresh, String lang) {
        if (!validYear(year)) {
            throw new CodedNotFoundException("YEAR_REVIEW_NOT_FOUND", Msg.t(
                    "Bu yıl için özet yok. " + FIRST_YEAR + " ile bu yıl arasında bir yıl seçin.",
                    "There is no summary for this year. Pick a year between " + FIRST_YEAR + " and this year."));
        }
        Map<String, Object> out;
        boolean current = year == currentYear();
        Map<String, Object> snap = current ? null : readSnapshot(year);
        if (snap != null) {
            out = new LinkedHashMap<>(snap);
        } else {
            out = new LinkedHashMap<>(cached(year, fresh));
            out.put("source", "live");
            if (!current) out.put("pending_freeze", true);
        }
        overlayTexts(out, year, lang);
        return out;
    }

    /**
     * Anlık görüntü (dondurulmuş yıl) — yoksa null. {@code source}, {@code frozen_at}, {@code recomputed} (bir genel
     * yönetici yeniden hesapladıysa true; iş dondurduysa false) ve {@code frozen_by_name} eklenir. Ad yalnız genel
     * yöneticiye gider — denetleyici diğer okuyuculardan kaldırır.
     */
    Map<String, Object> readSnapshot(int year) {
        List<Object[]> rows = jdbc.query("SELECT payload_json, computed_at, computed_by_name FROM year_review_snapshots "
                        + "WHERE review_year = ?",
                (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)}, year);
        if (rows.isEmpty()) return null;
        Object[] r = rows.get(0);
        Map<String, Object> payload = parsePayload(year, (String) r[0]);
        if (payload == null) return null;
        payload.put("source", "snapshot");
        payload.put("frozen_at", r[1] == null ? null : r[1] + "Z");
        payload.put("recomputed", r[2] != null);
        payload.put("frozen_by_name", r[2]);
        return payload;
    }

    private static Map<String, Object> parsePayload(int year, String json) {
        if (json == null) return null;
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (RuntimeException e) {
            log.warn("Yıl özeti anlık görüntüsü okunamadı ({}): {}", year, e.getClass().getSimpleName());
            return null;
        }
    }

    /** Saklanan anlık görüntünün ham yükü (ek alansız) — yoksa ya da okunamazsa null. */
    private Map<String, Object> storedPayload(int year) {
        List<String> rows = jdbc.query("SELECT payload_json FROM year_review_snapshots WHERE review_year = ?",
                (rs, i) -> rs.getString(1), year);
        return rows.isEmpty() ? null : parsePayload(year, rows.get(0));
    }

    private void overlayTexts(Map<String, Object> out, int year, String lang) {
        try {
            out.put("texts", texts.read(year, lang).toMap());
        } catch (RuntimeException e) {
            log.warn("Yıl özeti metinleri okunamadı ({}): {}", year, e.getClass().getSimpleName());
            out.put("texts", null);
            out.put("texts_error", true);
        }
    }

    private Map<String, Object> cached(int year, boolean fresh) {
        long now = clock.millis();
        Cached c = cache.get(year);
        if (c != null && usable(c, now, fresh)) return c.payload();
        boolean locked = false;
        try {
            locked = computeLock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            if (c != null) return c.payload();
            throw new BusyException();
        }
        try {
            Cached again = cache.get(year);
            if (again != null && again != c && usable(again, clock.millis(), false)) return again.payload();
            Map<String, Object> fresh1 = compute.compute(year);
            cache.put(year, new Cached(fresh1, clock.millis()));
            return fresh1;
        } finally {
            computeLock.unlock();
        }
    }

    private static boolean usable(Cached c, long now, boolean fresh) {
        long age = now - c.atMs();
        if (age < 0) return false;
        if (age >= CACHE_MS) return false;
        return !fresh || age < FRESH_MIN_MS;
    }

    /**
     * Yeniden hesaplar (yalnız genel yönetici). Süren yıl → önbellek yenilenir. Biten yıl:
     * <ul>
     *   <li>{@link #graceEnd} öncesi ve anlık görüntü varsa → tam yeniden hesap, anlık görüntü güncellenir.</li>
     *   <li>{@link #graceEnd} sonrası ve anlık görüntü varsa → veri artık tam elde olmadığı için YALNIZ okunamayan / eksik
     *       bölümler tazelenir, diğerleri olduğu gibi kalır; tazelenecek bölüm yoksa 409 {@code YEAR_REVIEW_FROZEN},
     *       hiçbir şey değişmez. Yanıta {@code refreshed_sections} (tazelenen bölüm adları) eklenir.</li>
     *   <li>Anlık görüntü yoksa → hesaplanır; dondurma koşulları sağlanıyorsa ({@link #freezeIfAbsent} ile aynı) yazılır,
     *       sağlanmıyorsa yalnız önbelleğe konur (iş sonra dondurur).</li>
     * </ul>
     * Dönüş: hesaplanan / birleştirilen yük (metinsiz).
     */
    public Map<String, Object> recompute(int year, String actor) {
        if (!validYear(year)) {
            throw new CodedNotFoundException("YEAR_REVIEW_NOT_FOUND", Msg.t("Bu yıl için özet yok.",
                    "There is no summary for this year."));
        }
        boolean locked = false;
        try {
            locked = computeLock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) throw new BusyException();
        try {
            if (year == currentYear()) {
                Map<String, Object> payload = compute.compute(year);
                cache.put(year, new Cached(payload, clock.millis()));
                return payload;
            }
            Instant now = clock.instant();
            boolean afterGrace = !now.isBefore(graceEnd(year));
            boolean exists = hasSnapshot(year);
            Map<String, Object> stored = exists ? storedPayload(year) : null;
            if (exists && afterGrace && stored != null) return refreshFrozen(year, stored, actor);
            Map<String, Object> payload = compute.compute(year);
            boolean ready = monitoringDayReady(year);
            if (!exists) {
                boolean canFreeze = !now.isBefore(freezeNotBefore(year))
                        && (afterGrace || (ready && !hasRetryable(payload)));
                if (!canFreeze) {
                    cache.put(year, new Cached(payload, clock.millis()));
                    return payload;
                }
            }
            if (!ready) payload = markMonitoringPartial(payload);
            writeSnapshot(year, payload, actor, true);
            cache.remove(year);
            return payload;
        } finally {
            computeLock.unlock();
        }
    }

    /**
     * Süresi geçmiş dondurulmuş yıl: yalnız okunamayan / eksik bölümleri yeni hesapla değiştirir (yeni bölüm daha az
     * sorunluysa). Tazelenecek bölüm yoksa hesap bile yapılmaz, 409 döner.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> refreshFrozen(int year, Map<String, Object> stored, String actor) {
        Map<String, Object> storedSections = stored.get("sections") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new LinkedHashMap<>();
        List<String> retryable = new ArrayList<>();
        for (Map.Entry<String, Object> e : storedSections.entrySet()) {
            if (problems(e.getValue()) > 0) retryable.add(e.getKey());
        }
        if (!(stored.get("sections") instanceof Map<?, ?>)) retryable.add("*");
        if (retryable.isEmpty()) {
            throw new CodedConflictException("YEAR_REVIEW_FROZEN", Msg.t(
                    year + " yılı dondurulmuş ve tüm bölümleri okunmuş. Ham verinin bir kısmı artık saklanmadığı için yeniden "
                            + "hesaplanamaz; özet olduğu gibi kalır.",
                    year + " is frozen and every section was read. Part of the raw data is no longer kept, so it cannot be "
                            + "recalculated; the summary stays as it is."));
        }
        Map<String, Object> fresh = compute.compute(year);
        if (!monitoringDayReady(year)) fresh = markMonitoringPartial(fresh);
        Map<String, Object> freshSections = fresh.get("sections") instanceof Map<?, ?> fm
                ? (Map<String, Object>) fm : Map.of();
        Map<String, Object> merged = new LinkedHashMap<>(stored);
        Map<String, Object> mergedSections = new LinkedHashMap<>(storedSections);
        List<String> refreshed = new ArrayList<>();
        boolean wholeStoredBroken = retryable.contains("*");
        for (Map.Entry<String, Object> e : freshSections.entrySet()) {
            String name = e.getKey();
            if (!wholeStoredBroken && !retryable.contains(name)) continue;
            if (problems(e.getValue()) < problems(storedSections.get(name))) {
                mergedSections.put(name, e.getValue());
                refreshed.add(name);
            }
        }
        merged.put("sections", mergedSections);
        if (!refreshed.isEmpty()) {
            writeSnapshot(year, merged, actor, true);
            cache.remove(year);
        }
        merged.put("refreshed_sections", refreshed);
        return merged;
    }

    /**
     * Biten yılı dondurur (iş tarafından): anlık görüntü yoksa hesaplayıp yazar. Zaten varsa hiçbir şey yapmaz.
     * Kurallar: yeni yılın 1 Ocak'ı {@link #FREEZE_NOT_BEFORE} (İstanbul) öncesi dondurulmaz; izleme günlük özetinde yılın
     * son günü ({@code y-12-31}, UTC) henüz yoksa ya da okunamayan / eksik bölüm varsa {@link #graceEnd}'e dek beklenir
     * (saatlik yeniden denenir); süre dolunca olduğu gibi dondurulur, eksik son gün izleme bölümüne
     * {@code errors.last_day = not_ready} olarak yazılır. Hesap {@link #computeLock} altında; kilit meşgulse false.
     * @return yazıldıysa true
     */
    public boolean freezeIfAbsent(int year) {
        if (year < FIRST_YEAR || year >= currentYear()) return false;
        if (clock.instant().isBefore(freezeNotBefore(year))) return false;
        if (hasSnapshot(year)) return false;
        boolean locked = false;
        try {
            locked = computeLock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) return false;
        try {
            if (hasSnapshot(year)) return false;
            boolean afterGrace = !clock.instant().isBefore(graceEnd(year));
            boolean ready = monitoringDayReady(year);
            if (!ready && !afterGrace) {
                log.info("Yıl Özeti {} dondurulmadı: izleme günlük özetinde {}-12-31 henüz yok — sonraki saatte yeniden "
                        + "denenecek", year, year);
                return false;
            }
            Map<String, Object> payload = compute.compute(year);
            if (hasRetryable(payload) && !afterGrace) {
                log.warn("Yıl Özeti {} dondurulmadı: okunamayan ya da eksik bölüm var — sonraki saatte yeniden denenecek",
                        year);
                return false;
            }
            if (!ready) payload = markMonitoringPartial(payload);
            String json = JSON.writeValueAsString(payload);
            String now = YearReviewPeriod.ISO.format(clock.instant());
            try {
                int rows = jdbc.update("INSERT INTO year_review_snapshots (review_year, payload_json, computed_at, "
                        + "computed_by_name, frozen) VALUES (?, ?, ?, NULL, TRUE)", year, json, now);
                cache.remove(year);
                return rows == 1;
            } catch (DataIntegrityViolationException e) {
                return false;
            }
        } finally {
            computeLock.unlock();
        }
    }

    /** Biten yılın en erken dondurulabileceği an: yeni yılın 1 Ocak'ı {@link #FREEZE_NOT_BEFORE} (İstanbul). */
    static Instant freezeNotBefore(int year) {
        return LocalDate.of(year + 1, 1, 1).atTime(FREEZE_NOT_BEFORE).atZone(YearReviewPeriod.ZONE).toInstant();
    }

    /**
     * Bekleme sonu: 2 Ocak {@link #GRACE_END_TIME} (İstanbul). Öncesinde okunamayan / eksik bölümlü sonuç ve eksik izleme
     * günü dondurulmaz, dondurulmuş yıl baştan yeniden hesaplanabilir; sonrasında olduğu gibi dondurulur ve yeniden
     * hesap yalnız okunamayan / eksik bölümleri tazeler.
     */
    static Instant graceEnd(int year) {
        return LocalDate.of(year + 1, 1, 2).atTime(GRACE_END_TIME).atZone(YearReviewPeriod.ZONE).toInstant();
    }

    /**
     * Bölümün sorun sayısı: harita değil ya da {@code state=unreadable} → {@link Integer#MAX_VALUE}; aksi halde kalıcı
     * olmayan her iç {@code errors} değeri + değeri {@code true} olan her {@code truncated} / {@code *_truncated} anahtarı.
     * 0 = tam okunmuş.
     */
    static int problems(Object section) {
        if (!(section instanceof Map<?, ?> m) || "unreadable".equals(m.get("state"))) return Integer.MAX_VALUE;
        int n = 0;
        if (m.get("errors") instanceof Map<?, ?> errs) {
            for (Object v : errs.values()) if (!PERMANENT_ERRORS.contains(String.valueOf(v))) n++;
        }
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            if ((k.equals("truncated") || k.endsWith("_truncated")) && Boolean.TRUE.equals(e.getValue())) n++;
        }
        return n;
    }

    /** Bölüm yeniden denenmeli mi (okunamadı ya da eksik). */
    static boolean sectionNeedsRetry(Object section) {
        return problems(section) > 0;
    }

    /** Yükte okunamayan ya da eksik (iç {@code errors}, {@code truncated}) bölüm var mı; bölümler yoksa true. */
    static boolean hasRetryable(Map<String, Object> payload) {
        Object s = payload == null ? null : payload.get("sections");
        if (!(s instanceof Map<?, ?> sections)) return true;
        for (Object v : sections.values()) if (sectionNeedsRetry(v)) return true;
        return false;
    }

    /**
     * İzleme günlük özetinde yılın son günü ({@code y-12-31}) yazıldı mı. Tabloda o yıla ait hiç satır yoksa (izleme yok)
     * ya da tablo okunamıyorsa true — bekletecek bir şey yok. Sorgular yalnız dondurma / yeniden hesap sırasında koşar.
     */
    boolean monitoringDayReady(int year) {
        try {
            if (!jdbc.queryForList("SELECT 1 FROM monitor_check_daily WHERE day = ? LIMIT 1", Integer.class,
                    year + "-12-31").isEmpty()) return true;
            return jdbc.queryForList("SELECT 1 FROM monitor_check_daily WHERE day >= ? AND day < ? LIMIT 1", Integer.class,
                    year + "-01-01", year + "-12-31").isEmpty();
        } catch (RuntimeException e) {
            log.debug("Yıl Özeti {}: izleme günlük özeti okunamadı ({})", year, e.getClass().getSimpleName());
            return true;
        }
    }

    /** İzleme bölümünü eksik işaretler ({@code errors.last_day = not_ready}); yük ve bölüm kopyalanır. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> markMonitoringPartial(Map<String, Object> payload) {
        if (payload == null || !(payload.get("sections") instanceof Map<?, ?> s)) return payload;
        Object mon = s.get("monitoring");
        if (!(mon instanceof Map<?, ?> monMap) || "unreadable".equals(monMap.get("state"))) return payload;
        Map<String, Object> copyMon = new LinkedHashMap<>((Map<String, Object>) monMap);
        Map<String, Object> errs = copyMon.get("errors") instanceof Map<?, ?> e
                ? new LinkedHashMap<>((Map<String, Object>) e) : new LinkedHashMap<>();
        errs.put(ERR_LAST_DAY, ERR_NOT_READY);
        copyMon.put("errors", errs);
        Map<String, Object> copySections = new LinkedHashMap<>((Map<String, Object>) s);
        copySections.put("monitoring", copyMon);
        Map<String, Object> out = new LinkedHashMap<>(payload);
        out.put("sections", copySections);
        return out;
    }

    public boolean hasSnapshot(int year) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM year_review_snapshots WHERE review_year = ?", Integer.class, year);
        return n != null && n > 0;
    }

    /** Henüz dondurulmamış ve dondurma zamanı gelmiş biten yıllar (iş için). */
    public List<Integer> yearsToFreeze() {
        List<Integer> out = new ArrayList<>();
        int now = currentYear();
        if (now <= FIRST_YEAR) return out;
        Instant at = clock.instant();
        List<Integer> have = jdbc.queryForList("SELECT review_year FROM year_review_snapshots", Integer.class);
        for (int y = FIRST_YEAR; y < now; y++) {
            if (!have.contains(y) && !at.isBefore(freezeNotBefore(y))) out.add(y);
        }
        return out;
    }

    private void writeSnapshot(int year, Map<String, Object> payload, String actor, boolean frozen) {
        String json = JSON.writeValueAsString(payload);
        String now = YearReviewPeriod.ISO.format(clock.instant());
        String who = actor == null ? null : (actor.length() > 200 ? actor.substring(0, 200) : actor);
        int rows = jdbc.update("UPDATE year_review_snapshots SET payload_json = ?, computed_at = ?, computed_by_name = ?, "
                + "frozen = ? WHERE review_year = ?", json, now, who, frozen, year);
        if (rows == 1) return;
        try {
            jdbc.update("INSERT INTO year_review_snapshots (review_year, payload_json, computed_at, computed_by_name, frozen) "
                    + "VALUES (?, ?, ?, ?, ?)", year, json, now, who, frozen);
        } catch (DataIntegrityViolationException e) {
            jdbc.update("UPDATE year_review_snapshots SET payload_json = ?, computed_at = ?, computed_by_name = ?, "
                    + "frozen = ? WHERE review_year = ?", json, now, who, frozen, year);
        }
    }

    /** Test kolaylığı: önbelleği boşaltır. */
    void clearCache() {
        cache.clear();
    }
}
