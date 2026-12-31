package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatRejection;
import com.sitemonitor.repository.HeartbeatRejectionRepository;
import com.sitemonitor.service.evalstate.EvalStateSql;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Var olan bir nabız izlemesine gelen REDDEDİLMİŞ isteklerin kaydı (2026-12-25) — "iş sinyal gönderiyor ama SiteMonitor
 * görmüyor" sorusunun cevabı. Yalnız genel kimliği VAR OLAN bir izlemeyi gösteren reddi kaydeder; bilinmeyen kimlik asla
 * (tarayıcı / saldırgan gürültüsü tabloya girmez).
 *
 * <p>Sınırlar: pod belleğinde izleme × gerekçe × kaynak başına dakikada en çok 1 satır ({@link #DEDUPE_MS}; ≤
 * {@link #DEDUPE_MAX_KEYS} anahtar, dolunca o istek kaydedilmez), veritabanında izleme başına en yeni {@link #KEEP} satır
 * (her yazımdan sonra budanır — iki pod aynı dakikada yazsa da üst sınır budur). Kaynak adresi her değişen bir saldırgan
 * dedupe'u aşamasın diye ayrıca yazım bütçesi vardır: izleme başına pod başına dakikada en çok
 * {@link #MONITOR_WRITES_PER_MINUTE} satır, pod başına dakikada en çok {@link #POD_WRITES_PER_MINUTE} yazım (kimlik yolunda
 * izleme okumadan ÖNCE düşülür — bilinmeyen kimliklerle sel veritabanına okuma yağdırmaz). Kaynak adresi yalnız geçerli
 * bir IPv4 / IPv6 sabitiyse saklanır ve anahtara girer; başka her şey "bilinmiyor" sayılır. Yazım alım işleminin DIŞINDA,
 * kısa sorgu zaman aşımıyla yapılır; her hata yutulur (ret yanıtı değişmez). Anahtar, gövde ve ileti asla saklanmaz.
 */
@Slf4j
@Service
public class HeartbeatRejectionRecorder {

    /** Gerekçe kodları — KALICI (ön yüz {@code hbm.rej.reason.*}, kapı {@code hbmServerContract.test.js}). */
    public static final String REASON_KEY_MISSING = "KEY_MISSING", REASON_KEY_INVALID = "KEY_INVALID",
            REASON_KEY_IN_URL = "KEY_IN_URL", REASON_SOURCE_DENIED = "SOURCE_DENIED", REASON_RATE_LIMITED = "RATE_LIMITED";
    public static final List<String> REASONS = List.of(REASON_KEY_MISSING, REASON_KEY_INVALID, REASON_KEY_IN_URL,
            REASON_SOURCE_DENIED, REASON_RATE_LIMITED);

    /** İzleme başına tutulan en yeni satır sayısı. */
    public static final int KEEP = 20;
    static final long DEDUPE_MS = 60_000L;
    static final int DEDUPE_MAX_KEYS = 10_000;
    static final long PRUNE_EVERY_MS = 1_000L;
    static final int UA_MAX = 200, IP_MAX = 50;
    /** İzleme başına, pod başına dakikada en çok yazılan ret satırı (kaynak adresi değişse de). */
    static final int MONITOR_WRITES_PER_MINUTE = 10;
    /** Pod başına dakikada en çok ret yazımı / kimlik okuması (tüm izlemeler). */
    static final int POD_WRITES_PER_MINUTE = 600;
    static final long BUDGET_WINDOW_MS = 60_000L;
    /** IPv6 sabitinin en uzun metin biçimi (IPv4 eşlemeli adres dahil). */
    static final int IP_LITERAL_MAX = 45;

    /** Ekleme / budama deyimlerinin sorgu zaman aşımı (sn). */
    static final int WRITE_TIMEOUT_SECONDS = 3;
    static final String SQL_INSERT = "INSERT INTO heartbeat_rejections "
            + "(monitor_id, rejected_at, rejected_ms, reason, signal, source_ip, user_agent) VALUES (?, ?, ?, ?, ?, ?, ?)";
    static final String SQL_CUTOFF =
            "SELECT id FROM heartbeat_rejections WHERE monitor_id = ? ORDER BY id DESC LIMIT 1 OFFSET ?";
    static final String SQL_DELETE_UP_TO = "DELETE FROM heartbeat_rejections WHERE monitor_id = ? AND id <= ?";

    private final HeartbeatRejectionRepository repo;
    private final HeartbeatClock clock;
    private volatile JdbcTemplate writeJdbc;
    private final Map<String, Long> recent = new ConcurrentHashMap<>();
    private volatile long lastPruneMs;
    private final Object budgetLock = new Object();
    /** İzleme kimliği → {pencere başı, sayı}; {@code budgetLock} altında. */
    private final Map<Long, long[]> monitorBudget = new HashMap<>();
    private long podWindowStart;
    private int podCount;
    private long lastBudgetPruneMs;

    public HeartbeatRejectionRecorder(HeartbeatRejectionRepository repo, HeartbeatClock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    /** Şimdi (veritabanı saatine çapalı; saat yoksa pod saati). */
    long now() {
        try {
            return clock == null ? System.currentTimeMillis() : clock.nowMs();
        } catch (RuntimeException e) {
            return System.currentTimeMillis();
        }
    }

    /** Anahtar bu dakika damgalandı mı — DAMGALAMAZ (salt okuma). */
    boolean seen(String key, long nowMs) {
        if (key == null) return false;
        Long prev = recent.get(key);
        return prev != null && nowMs - prev < DEDUPE_MS && nowMs >= prev;
    }

    /**
     * Bu anahtar bu dakika yazılabilir mi — yazılabiliyorsa anahtarı DAMGALAR (aynı pod aynı dakikada ikinci kez yazmaz).
     * Harita doluysa (saniyede en çok bir kez) süresi geçenleri temizler; hâlâ doluysa kayıt atlanır.
     */
    boolean claim(String key, long nowMs) {
        if (key == null) return false;
        Long prev = recent.get(key);
        if (prev != null && nowMs - prev < DEDUPE_MS && nowMs >= prev) return false;
        if (prev == null && recent.size() >= DEDUPE_MAX_KEYS) {
            if (nowMs - lastPruneMs >= PRUNE_EVERY_MS || nowMs < lastPruneMs) {
                lastPruneMs = nowMs;
                for (Iterator<Map.Entry<String, Long>> it = recent.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, Long> e = it.next();
                    if (nowMs - e.getValue() >= DEDUPE_MS || nowMs < e.getValue()) it.remove();
                }
            }
            if (recent.size() >= DEDUPE_MAX_KEYS) return false;
        }
        if (prev == null) return recent.putIfAbsent(key, nowMs) == null;
        return recent.replace(key, prev, nowMs);
    }

    /** Bilinen izlemenin reddi (anahtar doğrulandıktan / izleme okunduktan sonraki ret yolları). */
    public void rejectedKnown(Long monitorId, String reason, String signal, String ip, String userAgent, String presentedKey) {
        if (monitorId == null || !REASONS.contains(reason)) return;
        try {
            long now = now();
            String nip = normalizeIp(ip);
            if (!claim("m:" + monitorId + "|" + reason + "|" + (nip == null ? "?" : nip), now)) return;
            if (!takeMonitorBudget(monitorId, now) || !takePodBudget(now)) return;
            write(monitorId, reason, signal, nip, userAgent, presentedKey, now);
        } catch (RuntimeException e) {
            log.debug("nabız ret kaydı atlandı (izleme={}, gerekçe={}): {}", monitorId, reason, e.getClass().getSimpleName());
        }
    }

    /**
     * İzleme okunmadan önceki ret yolları (anahtar yok / adreste): kimlik geçerli biçimdeyse ve bu dakika bu (kimlik × gerekçe
     * × kaynak) için yazılmadıysa izlemeyi okur; izleme YOKSA hiçbir şey yazılmaz.
     */
    public void rejectedByPublicId(String publicId, String reason, String signal, String ip, String userAgent,
                                   String presentedKey, java.util.function.Function<String, Long> lookup) {
        if (!REASONS.contains(reason) || !HeartbeatKeys.validPublicId(publicId) || lookup == null) return;
        try {
            long now = now();
            String nip = normalizeIp(ip);
            String key = "p:" + publicId + "|" + reason + "|" + (nip == null ? "?" : nip);
            // Damgasız ön bakış: bu dakika zaten yazıldıysa okuma bile yapılmaz.
            if (seen(key, now)) return;
            // Pod bütçesi izleme OKUNMADAN önce düşülür: bilinmeyen kimliklerle sel veritabanına okuma yağdırmaz.
            if (!takePodBudget(now)) return;
            Long monitorId = lookup.apply(publicId);
            if (monitorId == null) return;
            // Damga YALNIZ var olan izleme için vurulur — rastgele kimlikler dedupe haritasını doldurup gerçek
            // retlerin kaydını engelleyemez.
            if (!claim(key, now)) return;
            if (!takeMonitorBudget(monitorId, now)) return;
            write(monitorId, reason, signal, nip, userAgent, presentedKey, now);
        } catch (RuntimeException e) {
            log.debug("nabız ret kaydı atlandı (gerekçe={}): {}", reason, e.getClass().getSimpleName());
        }
    }

    private void write(Long monitorId, String reason, String signal, String ip, String userAgent, String presentedKey,
                       long now) {
        HeartbeatRejection r = new HeartbeatRejection();
        r.setMonitorId(monitorId);
        r.setRejectedMs(now);
        r.setRejectedAt(HeartbeatAlarmText.iso(now));
        r.setReason(reason);
        r.setSignal(signal == null ? null : HeartbeatIngestService.fit(signal, 10));
        r.setSourceIp(ip == null ? null : HeartbeatIngestService.fit(ip, IP_MAX));
        String ua = HeartbeatMessage.cleanUserAgent(userAgent);
        r.setUserAgent(ua == null ? null : HeartbeatMessage.clean(ua, presentedKey, UA_MAX));
        JdbcTemplate j = writeJdbc;
        if (j != null) {
            // Üretim yolu: ekleme + budama kendi kısa sorgu zaman aşımıyla (kilit beklemesi alım yolunu oyalamaz).
            j.update(SQL_INSERT, r.getMonitorId(), r.getRejectedAt(), r.getRejectedMs(), r.getReason(), r.getSignal(),
                    r.getSourceIp(), r.getUserAgent());
        } else {
            repo.save(r);
        }
        prune(monitorId);
    }

    /** İzlemenin en yeni {@link #KEEP} satırı dışındakileri siler (iki deyim, dizinli). */
    void prune(Long monitorId) {
        JdbcTemplate j = writeJdbc;
        List<Long> cut = j != null
                ? j.queryForList(SQL_CUTOFF, Long.class, monitorId, KEEP)
                : repo.cutoffId(monitorId, KEEP);
        if (cut == null || cut.isEmpty() || cut.get(0) == null) return;
        if (j != null) j.update(SQL_DELETE_UP_TO, monitorId, cut.get(0));
        else repo.deleteUpTo(monitorId, cut.get(0));
    }

    /**
     * Üretimde ekleme ve budama {@link #WRITE_TIMEOUT_SECONDS} sn sorgu zaman aşımlı kendi şablonuyla yapılır; şablon yoksa
     * (elle kurulmuş testler) depo yolu kullanılır.
     */
    @Autowired(required = false)
    public void setJdbcTemplate(JdbcTemplate jdbc) {
        this.writeJdbc = jdbc == null ? null : EvalStateSql.withQueryTimeout(jdbc, WRITE_TIMEOUT_SECONDS);
    }

    /** Test kancası: yazım şablonu (null = depo yolu). */
    JdbcTemplate writeJdbc() {
        return writeJdbc;
    }

    /** İzleme başına dakikalık yazım bütçesi (pod belleği; dolu harita saniyede bir temizlenir, hâlâ doluysa yazılmaz). */
    boolean takeMonitorBudget(Long monitorId, long nowMs) {
        if (monitorId == null) return false;
        synchronized (budgetLock) {
            long[] b = monitorBudget.get(monitorId);
            if (b == null) {
                if (monitorBudget.size() >= DEDUPE_MAX_KEYS) {
                    if (nowMs - lastBudgetPruneMs >= PRUNE_EVERY_MS || nowMs < lastBudgetPruneMs) {
                        lastBudgetPruneMs = nowMs;
                        monitorBudget.values().removeIf(w -> nowMs - w[0] >= BUDGET_WINDOW_MS || nowMs < w[0]);
                    }
                    if (monitorBudget.size() >= DEDUPE_MAX_KEYS) return false;
                }
                monitorBudget.put(monitorId, new long[]{nowMs, 1});
                return true;
            }
            if (nowMs - b[0] >= BUDGET_WINDOW_MS || nowMs < b[0]) {
                b[0] = nowMs;
                b[1] = 1;
                return true;
            }
            if (b[1] >= MONITOR_WRITES_PER_MINUTE) return false;
            b[1]++;
            return true;
        }
    }

    /** Pod başına dakikalık yazım / kimlik okuma bütçesi. */
    boolean takePodBudget(long nowMs) {
        synchronized (budgetLock) {
            if (nowMs - podWindowStart >= BUDGET_WINDOW_MS || nowMs < podWindowStart) {
                podWindowStart = nowMs;
                podCount = 0;
            }
            if (podCount >= POD_WRITES_PER_MINUTE) return false;
            podCount++;
            return true;
        }
    }

    /**
     * Kaynak adresi yalnız geçerli bir IPv4 / IPv6 sabitiyse döner (IPv6 küçük harfle); boş, uzun ya da başka her şey null
     * ("bilinmiyor"). Ad çözümlemesi yapmaz.
     */
    static String normalizeIp(String ip) {
        if (ip == null) return null;
        String s = ip.trim();
        if (s.isEmpty() || s.length() > IP_LITERAL_MAX) return null;
        if (isIpv4(s)) return s;
        if (isIpv6(s)) return s.toLowerCase(Locale.ROOT);
        return null;
    }

    static boolean isIpv4(String s) {
        int parts = 0, digits = 0, value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                if (digits == 0) return false;
                parts++;
                digits = 0;
                value = 0;
            } else if (c >= '0' && c <= '9') {
                if (++digits > 3) return false;
                value = value * 10 + (c - '0');
                if (value > 255) return false;
            } else {
                return false;
            }
        }
        return digits > 0 && parts == 3;
    }

    static boolean isIpv6(String s) {
        int colons = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':') colons++;
            else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '.')) return false;
        }
        if (colons < 2 || colons > 7) return false;
        // IPv4 eşlemeli son parça (::ffff:10.0.0.1) varsa geçerli bir IPv4 olmalı.
        int lastColon = s.lastIndexOf(':');
        String tail = s.substring(lastColon + 1);
        if (tail.indexOf('.') >= 0) return isIpv4(tail);
        return s.indexOf('.') < 0;
    }

    /** Test kancası: bellekteki damga sayısı. */
    int dedupeSize() {
        return recent.size();
    }
}
