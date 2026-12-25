package com.sitemonitor.controller;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.SecretCipher;
import com.sitemonitor.service.heartbeat.HeartbeatKeys;
import com.sitemonitor.service.lockout.PersistedRowLimits;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nabız izleme sinyal anahtarını YENİDEN gösterir (2026-12-25, kullanıcı isteği: "Nabız anahtarı oluşturulması sonrasında
 * anahtara tekrar erişilebilsin.").
 *
 * <p>{@code POST /api/monitoring/heartbeat/{id}/key/reveal} → {@code {key, key_hint, created_at}}. POST (GET değil):
 * önbelleğe alınmaz, önceden getirilmez; yanıt {@code no-store} + {@code Pragma: no-cache}. Anahtarın şifreli kopyası
 * ({@code heartbeat_monitors.key_enc}, SecretCipher {@code enc:v1:}) yalnız burada çözülür; alım (genel uç) yine YALNIZ özeti
 * karşılaştırır. Önceki (örtüşen) anahtarın kopyası yoktur — gösterilemez.
 *
 * <p><b>Kim görebilir</b> — {@link #canReveal}: anahtarı yenileme kuralıyla AYNI ({@code monitoring.crud/edit} + izlemenin
 * KENDİ takımı, {@code SessionScope.canOperateTeamOwn}); takım erişim paylaşımı ve 7/24 ASLA. Görülemeyen izleme 404,
 * görülüp gösterilemeyen 403 {@code HEARTBEAT_KEY_OWN_TEAM}.
 *
 * <p><b>Yanıtlar</b>: anahtar yok → 404 {@code HEARTBEAT_NO_KEY}; bu sürümden önce üretilmiş anahtar (kopya yok) ya da kopya
 * güncel anahtara ait değil (eski sürüm bir pod'un yenilemesi) → 409 {@code HEARTBEAT_KEY_NOT_STORED} ("bir kez yenileyin");
 * kopya çözülemiyor (şifreleme anahtarı değişmiş) → 409 {@code HEARTBEAT_KEY_UNREADABLE}; kullanıcı başına dakikada
 * {@value #MAX_PER_MINUTE}, saatte {@value #MAX_PER_HOUR} → 429 {@code RATE_LIMITED} + {@code Retry-After}. Sınır KÜME
 * geneli: başarılı gösterimler denetim kaydından sayılır ({@link PersistedRowLimits#heartbeatKeyReveals}; yazım eşzamanlı),
 * sonra pod belleğindeki kuyruk (sayım okunamazsa tek kapı odur). Bilgi vermeyen ret (404 / 409) kotayı HARCAMAZ.
 * Başarılı her gösterim denetlenir ({@code HEARTBEAT_KEY_REVEAL}, Güvenlik: izleme kimliği + adı, takım, anahtar İPUCU —
 * anahtar ASLA). Anahtar günlüğe, hata gövdesine ya da değişiklik geçmişine yazılmaz; {@code RequestLoggingFilter}
 * {@code /api/monitoring/heartbeat} gövdelerini hiç yazmaz.
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring/heartbeat")
@RequiredArgsConstructor
public class HeartbeatKeyRevealController {

    static final int MAX_PER_MINUTE = 10;
    static final int MAX_PER_HOUR = 30;
    static final long MINUTE_MS = 60_000L;
    static final long HOUR_MS = 3_600_000L;

    private final HeartbeatMonitorRepository repo;
    private final SecretCipher secretCipher;
    private final PermissionService permissionService;
    private final AuditService auditService;

    /** Kullanıcı → son bir saatteki kabul edilmiş denemelerin zamanları (pod başına; en çok {@value #MAX_PER_HOUR}). */
    private final ConcurrentHashMap<String, Deque<Long>> attempts = new ConcurrentHashMap<>();

    /** Küme geneli sayım — isteğe bağlı ({@code @WebMvcTest} dilimlerinde yok → yalnız pod kuyruğu). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PersistedRowLimits rowLimits;

    /** Test kancası. */
    void setRowLimits(PersistedRowLimits r) { this.rowLimits = r; }

    /**
     * Bu oturum {@code teamId} takımının nabız anahtarını görebilir mi — uç kapısı ve satır bayrağı ({@code can_reveal_key},
     * {@code MonitoringController.withHeartbeatFlags}) aynı kural: izin + KENDİ takım. Paylaşım / 7/24 bu listeye girmez.
     */
    public static boolean canReveal(HttpSession session, boolean permission, Long teamId) {
        return permission && SessionScope.canOperateTeamOwn(session, teamId);
    }

    @ExceptionHandler(DbQueryApiException.class)
    public ResponseEntity<Map<String, Object>> onApiError(DbQueryApiException e) {
        ResponseEntity<Map<String, Object>> r = e.toResponse();
        return ResponseEntity.status(r.getStatusCode()).headers(r.getHeaders())
                .cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(r.getBody());
    }

    @PostMapping("/{id}/key/reveal")
    public ResponseEntity<Map<String, Object>> reveal(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        HeartbeatMonitor m = repo.findById(id).orElse(null);
        // Göremediği izlemenin varlığı da sızmasın: yok ile görünmez aynı 404
        if (m == null || !SessionScope.canViewMonitoring(session, m.getTeamId()))
            throw new DbQueryApiException(404, "NOT_FOUND", Msg.t(
                    "Nabız izlemesi bulunamadı; silinmiş ya da sizin kapsamınızın dışında olabilir.",
                    "The heartbeat monitor wasn't found; it may have been deleted or be outside your scope."));
        if (!canReveal(session, true, m.getTeamId())) throw MonitoringController.hbKeyOwnTeam();
        if (m.getKeyHash() == null)
            throw new DbQueryApiException(404, "HEARTBEAT_NO_KEY", Msg.t(
                    "Bu izlemenin henüz bir sinyal anahtarı yok. Bağlantı sekmesinden \"Anahtar oluştur\" ile üretin.",
                    "This monitor has no signal key yet. Create one with \"Create key\" on the Connection tab."));
        String enc = m.getKeyEnc();
        if (enc == null || enc.isBlank()) throw notStored();

        // Önce kota (aşan istek anahtarı çözdürmez); sonradan çıkan bilgi vermeyen 409 ayrılan yeri GERİ verir
        long now = System.currentTimeMillis();
        String user = userKey(session);
        long retryAfterSec = clusterRetryAfter(session, now);
        boolean acquired = false;
        if (retryAfterSec <= 0) {
            retryAfterSec = tryAcquire(user, now);
            acquired = retryAfterSec <= 0;
        }
        if (retryAfterSec > 0) {
            throw DbQueryApiException.tooMany("RATE_LIMITED", Msg.t(
                    "Çok sık anahtar gösterimi — kullanıcı başına dakikada en çok " + MAX_PER_MINUTE + ", saatte en çok "
                            + MAX_PER_HOUR + " kez. " + retryAfterSec + " sn sonra yeniden deneyin.",
                    "Too many key reveals — at most " + MAX_PER_MINUTE + " per minute and " + MAX_PER_HOUR
                            + " per hour per user. Try again in " + retryAfterSec + " s."), retryAfterSec);
        }

        String key = secretCipher.decrypt(enc);
        if (key == null) {
            if (acquired) refund(user, now);
            throw new DbQueryApiException(409, "HEARTBEAT_KEY_UNREADABLE", Msg.t(
                    "Kayıtlı anahtar çözülemedi — şifreleme anahtarı değişmiş olabilir. Anahtarı yenileyin; yeni anahtar yeniden "
                            + "görüntülenebilir olur.",
                    "The stored key couldn't be decrypted — the encryption key may have changed. Rotate the key; the new key can "
                            + "be viewed again."));
        }
        // Kopya GÜNCEL anahtara mı ait: eski sürüm bir pod yenilediyse (kopyayı yazmaz) eski kopya kalmış olabilir
        if (!sameHash(HeartbeatKeys.hash(key), m.getKeyHash())) {
            if (acquired) refund(user, now);
            throw notStored();
        }

        auditService.recordAction("HEARTBEAT_KEY_REVEAL", session, "HEARTBEAT_MONITOR", String.valueOf(m.getId()), m.getName(),
                AuditDetail.of("monitor_id", m.getId(), "team_id", m.getTeamId(), "hint", m.getKeyHint()));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("key", key);
        data.put("key_hint", m.getKeyHint());
        data.put("created_at", m.getKeyCreatedAt());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }

    private static DbQueryApiException notStored() {
        return new DbQueryApiException(409, "HEARTBEAT_KEY_NOT_STORED", Msg.t(
                "Bu anahtar yeniden görüntülenebilir biçimde saklanmadı (anahtar görüntüleme gelmeden önce üretilmiş). Anahtarı bir "
                        + "kez yenileyin; yeni anahtar sonradan da görüntülenebilir. Yenilerken örtüşme süresi seçerseniz işler eski "
                        + "anahtarla çalışmaya devam eder.",
                "This key wasn't stored in a viewable form (it was created before key viewing existed). Rotate the key once; the new "
                        + "key can be viewed later too. Choose an overlap when rotating so jobs keep working with the old key."));
    }

    private static boolean sameHash(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Kayan pencere: kabul edilirse 0, aksi hâlde yeniden denemeye kalan saniye (≥ 1). Dakikalık VE saatlik sınır aynı
     * kuyruktan okunur. Harita sınırlıdır.
     */
    long tryAcquire(String key, long now) {
        synchronized (attempts) {
            if (attempts.size() > 1_000) {
                attempts.entrySet().removeIf(e -> {
                    Deque<Long> dq = e.getValue();
                    while (!dq.isEmpty() && now - dq.peekFirst() >= HOUR_MS) dq.pollFirst();
                    return dq.isEmpty();
                });
                if (attempts.size() > 10_000) attempts.clear();
            }
            Deque<Long> dq = attempts.computeIfAbsent(key, x -> new ArrayDeque<>());
            while (!dq.isEmpty() && now - dq.peekFirst() >= HOUR_MS) dq.pollFirst();
            if (dq.size() >= MAX_PER_HOUR) return secondsUntil(dq.peekFirst() + HOUR_MS, now);
            int inMinute = 0;
            Long oldestInMinute = null;
            for (java.util.Iterator<Long> it = dq.descendingIterator(); it.hasNext(); ) {
                long ts = it.next();
                if (now - ts >= MINUTE_MS) break;
                inMinute++;
                oldestInMinute = ts;
            }
            if (inMinute >= MAX_PER_MINUTE) return secondsUntil(oldestInMinute + MINUTE_MS, now);
            dq.addLast(now);
            return 0;
        }
    }

    /** {@link #tryAcquire} ile ayrılan yeri geri verir (anahtar dönmeyen 409'larda kota harcanmaz). */
    void refund(String key, long at) {
        synchronized (attempts) {
            Deque<Long> dq = attempts.get(key);
            if (dq == null) return;
            dq.removeLastOccurrence(at);
            if (dq.isEmpty()) attempts.remove(key);
        }
    }

    /** Küme geneli sınır: son dakika / saatteki BAŞARILI gösterimler denetim kaydından; okunamazsa 0 (pod kuyruğu karar verir). */
    long clusterRetryAfter(HttpSession session, long now) {
        if (rowLimits == null || session == null) return 0L;
        Long uid = longAttr(session.getAttribute("userId"));
        Object u = session.getAttribute("username");
        PersistedRowLimits.Window w = rowLimits.heartbeatKeyReveals(uid, u == null ? null : u.toString(), now, MINUTE_MS, HOUR_MS);
        if (w == null) return 0L;
        if (w.hour() >= MAX_PER_HOUR && w.hourOldestMs() != null) return secondsUntil(w.hourOldestMs() + HOUR_MS + 1_000L, now);
        if (w.minute() >= MAX_PER_MINUTE && w.minuteOldestMs() != null) return secondsUntil(w.minuteOldestMs() + MINUTE_MS + 1_000L, now);
        return 0L;
    }

    private static Long longAttr(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long secondsUntil(long at, long now) {
        return Math.max(1L, (at - now + 999L) / 1000L);
    }

    private static String userKey(HttpSession session) {
        Object uid = session != null ? session.getAttribute("userId") : null;
        if (uid != null) return "u:" + uid;
        Object u = session != null ? session.getAttribute("username") : null;
        return u != null ? "n:" + u : "s:" + (session != null ? session.getId() : "anon");
    }
}
