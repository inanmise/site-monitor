package com.sitemonitor.service.yearreview;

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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /** Anlık görüntü (dondurulmuş yıl) — yoksa null. {@code source}, {@code frozen_at}, {@code frozen_by_name} eklenir. */
    Map<String, Object> readSnapshot(int year) {
        List<Object[]> rows = jdbc.query("SELECT payload_json, computed_at, computed_by_name FROM year_review_snapshots "
                        + "WHERE review_year = ?",
                (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)}, year);
        if (rows.isEmpty()) return null;
        Object[] r = rows.get(0);
        Map<String, Object> payload;
        try {
            payload = JSON.readValue((String) r[0], new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (RuntimeException e) {
            log.warn("Yıl özeti anlık görüntüsü okunamadı ({}): {}", year, e.getClass().getSimpleName());
            return null;
        }
        payload.put("source", "snapshot");
        payload.put("frozen_at", r[1] == null ? null : r[1] + "Z");
        payload.put("frozen_by_name", r[2]);
        return payload;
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
     * Yeniden hesaplar. Biten yıl → anlık görüntü yazılır / güncellenir (dondurulmuş); süren yıl → önbellek yenilenir.
     * Dönüş: güncel yanıt (metinsiz).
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
            Map<String, Object> payload = compute.compute(year);
            if (year == currentYear()) {
                cache.put(year, new Cached(payload, clock.millis()));
            } else {
                writeSnapshot(year, payload, actor, true);
                cache.remove(year);
            }
            return payload;
        } finally {
            computeLock.unlock();
        }
    }

    /**
     * Biten yılı dondurur (iş tarafından): anlık görüntü yoksa hesaplayıp yazar. Zaten varsa hiçbir şey yapmaz.
     * @return yazıldıysa true
     */
    public boolean freezeIfAbsent(int year) {
        if (year < FIRST_YEAR || year >= currentYear()) return false;
        if (hasSnapshot(year)) return false;
        Map<String, Object> payload = compute.compute(year);
        if (hasUnreadable(payload) && clock.instant().isBefore(graceEnd(year))) {
            log.warn("Yıl Özeti {} dondurulmadı: okunamayan bölüm var — sonraki saatte yeniden denenecek", year);
            return false;
        }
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
    }

    /**
     * Okunamayan bölümlü sonuç yılın bitiminden sonraki ilk tam gün boyunca (2 Ocak 00:00 İstanbul'a dek) dondurulmaz;
     * sonra olduğu gibi dondurulur (genel yönetici "Yeniden hesapla" ile tazeleyebilir).
     */
    static java.time.Instant graceEnd(int year) {
        return java.time.LocalDate.of(year + 1, 1, 2).atStartOfDay(YearReviewPeriod.ZONE).toInstant();
    }

    @SuppressWarnings("unchecked")
    static boolean hasUnreadable(Map<String, Object> payload) {
        Object s = payload == null ? null : payload.get("sections");
        if (!(s instanceof Map<?, ?> sections)) return true;
        for (Object v : sections.values()) {
            if (v instanceof Map<?, ?> m && "unreadable".equals(m.get("state"))) return true;
        }
        return false;
    }

    public boolean hasSnapshot(int year) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM year_review_snapshots WHERE review_year = ?", Integer.class, year);
        return n != null && n > 0;
    }

    /** Henüz dondurulmamış biten yıllar (iş için). */
    public List<Integer> yearsToFreeze() {
        List<Integer> out = new ArrayList<>();
        int now = currentYear();
        if (now <= FIRST_YEAR) return out;
        List<Integer> have = jdbc.queryForList("SELECT review_year FROM year_review_snapshots", Integer.class);
        for (int y = FIRST_YEAR; y < now; y++) if (!have.contains(y)) out.add(y);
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
