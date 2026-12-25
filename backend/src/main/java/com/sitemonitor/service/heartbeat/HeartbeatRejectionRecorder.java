package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatRejection;
import com.sitemonitor.repository.HeartbeatRejectionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Var olan bir nabız izlemesine gelen REDDEDİLMİŞ isteklerin kaydı (2026-12-25) — "iş sinyal gönderiyor ama SiteMonitor
 * görmüyor" sorusunun cevabı. Yalnız genel kimliği VAR OLAN bir izlemeyi gösteren reddi kaydeder; bilinmeyen kimlik asla
 * (tarayıcı / saldırgan gürültüsü tabloya girmez).
 *
 * <p>Sınırlar: pod belleğinde izleme × gerekçe × kaynak başına dakikada en çok 1 satır ({@link #DEDUPE_MS}; ≤
 * {@link #DEDUPE_MAX_KEYS} anahtar, dolunca o istek kaydedilmez), veritabanında izleme başına en yeni {@link #KEEP} satır
 * (her yazımdan sonra budanır — iki pod aynı dakikada yazsa da üst sınır budur). Yazım alım işleminin DIŞINDA, kısa sorgu
 * zaman aşımıyla yapılır; her hata yutulur (ret yanıtı değişmez). Anahtar, gövde ve ileti asla saklanmaz.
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

    private final HeartbeatRejectionRepository repo;
    private final HeartbeatClock clock;
    private final Map<String, Long> recent = new ConcurrentHashMap<>();
    private volatile long lastPruneMs;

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
            if (!claim("m:" + monitorId + "|" + reason + "|" + ip, now)) return;
            write(monitorId, reason, signal, ip, userAgent, presentedKey, now);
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
            if (!claim("p:" + publicId + "|" + reason + "|" + ip, now)) return;
            Long monitorId = lookup.apply(publicId);
            if (monitorId == null) return;
            write(monitorId, reason, signal, ip, userAgent, presentedKey, now);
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
        repo.save(r);
        prune(monitorId);
    }

    /** İzlemenin en yeni {@link #KEEP} satırı dışındakileri siler (iki deyim, dizinli). */
    void prune(Long monitorId) {
        List<Long> cut = repo.cutoffId(monitorId, KEEP);
        if (cut != null && !cut.isEmpty() && cut.get(0) != null) repo.deleteUpTo(monitorId, cut.get(0));
    }

    /** Test kancası: bellekteki damga sayısı. */
    int dedupeSize() {
        return recent.size();
    }
}
