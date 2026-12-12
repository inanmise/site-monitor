package com.sitemonitor.controller;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import com.sitemonitor.service.crypto.PqcReadiness;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Herkese açık {@code /check} sayfasının kurum geneli kuantum geçişi ÖZETİ (2026-12-12, kullanıcı isteği: "/check sayfası
 * üzerinden de quantum sayfasındaki verilere ulaşılabilsin"; kullanıcı, kurum geneli SAYILARIN oturumsuz yayınlanmasını
 * açıkça kabul etti): {@code GET /api/public/pqc-summary}.
 *
 * <p><b>Yalnız sayılar.</b> Yanıt {@code deadline}, {@code days_left}, {@code total} (yalnız ağ sertifikaları — yüklenen
 * ({@code NOT_APPLICABLE}) hariç), {@code levels} (CRITICAL / RISK / PARTIAL / READY / UNKNOWN) ve {@code generated_at}
 * taşır; alan adı, takım, CA, neden, kapsam ya da sertifika başına hiçbir veri YOKTUR — çıktı kaynaktan kopyalanmaz,
 * bu sınıfta sıfırdan kurulur ({@link #summarize}).
 *
 * <p>Kaynak, oturumlu Kuantum Geçişi sayfasının kurum geneli ({@code scope=all}) hesabıdır
 * ({@link PqcOverviewService#overview}, önbellekli liste — ek sorgu yok); sonuç {@code site.monitor.public-check.pqc-summary-cache-ms}
 * (60 sn) bellekte tutulur; aynı anda TEK hesap yapılır. <b>Tek kural:</b> bellekte bir özet VARSA (taze ya da bayat) her
 * istek onu alır — hesap kilidi meşgulken, hata sonrası geri çekilme süresince ve yenileme başarısız olduğunda da; 503
 * ({@code PQC_SUMMARY_UNAVAILABLE}, asla sıfırlar) YALNIZ hiç özet yokken döner (ilk hesap başarısız, geri çekilme
 * sürüyor ya da ilk hesap {@link #LOCK_WAIT_MS} içinde bitmedi). Kilit beklemesi sınırlıdır: oturumsuz istekler
 * veritabanında takılan bir hesabın ardında süresiz bekleyip Tomcat iş parçacıklarını tutamaz. Hata
 * {@link #FAILURE_BACKOFF_MS} boyunca hatırlanır — veritabanı kesintisinde her istek yeniden hesaplamaya kalkmaz.
 * {@code days_left} bellekten değil her istekte İstanbul gününe göre yeniden hesaplanır (gece yarısı bayat kalmaz).
 *
 * <p><b>Kapılar.</b> {@code site.monitor.public-check.enabled=false} → 404 (öteki /check uçları gibi gövdesiz).
 * Yönetici ayarı {@code site.monitor.public-check.pqc-summary} (GLOBAL_ONLY, varsayılan açık) kapalıysa ya da
 * OKUNAMAZSA → 404 {@code PQC_SUMMARY_DISABLED} (dışa açık yüzey: belirsizlikte kapalı). Oran sınırı yoktur: yanıt
 * bellekten gelir, dış bağlantı ve istek başına sorgu yapmaz.
 */
@Slf4j
@RestController
public class PublicPqcSummaryController {

    public static final String PATH = "/api/public/pqc-summary";
    public static final String KEY_ENABLED = "site.monitor.public-check.pqc-summary";
    /** Yanıttaki seviyeler — yüklenen sertifika ({@code NOT_APPLICABLE}) yok; sıra {@link PqcReadiness#LEVELS} ile aynı. */
    public static final List<String> LEVELS = List.of(PqcReadiness.CRITICAL, PqcReadiness.RISK, PqcReadiness.PARTIAL,
            PqcReadiness.READY, PqcReadiness.UNKNOWN);
    /** Okuma hatası bu süre hatırlanır (yeniden hesaplanmaz). */
    static final long FAILURE_BACKOFF_MS = 10_000L;
    /** Boş bellekte hesap kilidini bekleme sınırı; dolunca 503 (bayat özet varsa o). */
    static final long LOCK_WAIT_MS = 2_500L;
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    private final PqcOverviewService overviewService;
    private AppSettingsService appSettings;

    @Value("${site.monitor.public-check.enabled:true}")
    boolean enabled = true;

    @Value("${site.monitor.public-check.pqc-summary-cache-ms:60000}")
    long cacheMs = 60_000L;

    LongSupplier clock = System::currentTimeMillis;
    long lockWaitMs = LOCK_WAIT_MS;

    private record Snapshot(Map<String, Object> data, long at) {}

    private volatile Snapshot cached;
    private volatile long failedAt = Long.MIN_VALUE;
    private final ReentrantLock computeLock = new ReentrantLock();

    public PublicPqcSummaryController(PqcOverviewService overviewService) {
        this.overviewService = overviewService;
    }

    @Autowired(required = false)
    void setAppSettings(AppSettingsService appSettings) {
        this.appSettings = appSettings;
    }

    @GetMapping(PATH)
    public ResponseEntity<Map<String, Object>> summary() {
        if (!enabled) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        if (!summaryEnabled()) {
            return fail(HttpStatus.NOT_FOUND, "PQC_SUMMARY_DISABLED", Msg.t(
                    "Kurum kuantum geçişi özeti bu kurulumda kapalı.",
                    "The organisation quantum transition summary is turned off on this installation."));
        }
        Map<String, Object> data;
        try {
            data = snapshot();
        } catch (RuntimeException e) {
            log.warn("Herkese açık kuantum özeti okunamadı: {}", e.getClass().getSimpleName());
            data = null;
        }
        if (data == null) {
            return fail(HttpStatus.SERVICE_UNAVAILABLE, "PQC_SUMMARY_UNAVAILABLE", Msg.t(
                    "Kurum kuantum geçişi özeti şu an okunamadı — biraz sonra yeniden deneyin.",
                    "The organisation quantum transition summary could not be read right now — try again shortly."));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deadline", data.get("deadline"));
        out.put("days_left", daysLeft(clock.getAsLong()));
        out.putAll(data);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", out);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** Yönetici ayarı; okunamazsa KAPALI (oturumsuz dışa açık yüzey). Ayar servisi yoksa (dilim testleri) açık. */
    private boolean summaryEnabled() {
        if (appSettings == null) return true;
        try {
            return appSettings.getBoolean(KEY_ENABLED, true);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Bellekli özet. Taze kayıt varsa döner. Yoksa hesap kilidi en çok {@link #lockWaitMs} beklenir; alınamazsa bayat kayıt
     * (varsa) ya da null. Kilit alındıysa: geri çekilme süresindeyse bayat kayıt / null; değilse hesap — başarısız olursa
     * hata hatırlanır ve yine bayat kayıt / null döner (çağıran null'da 503 verir). Tek kural: özet varsa o döner.
     */
    Map<String, Object> snapshot() {
        Snapshot s = cached;
        long now = clock.getAsLong();
        if (s != null && fresh(s, now)) return s.data();
        boolean locked;
        try {
            locked = s != null ? computeLock.tryLock() : computeLock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return s == null ? null : s.data();
        }
        if (!locked) return s == null ? null : s.data();
        try {
            s = cached;
            now = clock.getAsLong();
            if (s != null && fresh(s, now)) return s.data();
            Map<String, Object> stale = s == null ? null : s.data();
            if (failedAt != Long.MIN_VALUE && now - failedAt < FAILURE_BACKOFF_MS) return stale;
            Map<String, Object> data;
            try {
                data = summarize(overviewService.overview(null, false));
            } catch (RuntimeException e) {
                log.warn("Herkese açık kuantum özeti okunamadı: {}", e.getClass().getSimpleName());
                data = null;
            }
            if (data == null) {
                failedAt = now;
                return stale;
            }
            failedAt = Long.MIN_VALUE;
            cached = new Snapshot(data, now);
            return data;
        } finally {
            computeLock.unlock();
        }
    }

    /** Son tarihe kalan gün — İstanbul takvim günü, her istekte (PqcOverviewService ile aynı kural). */
    static long daysLeft(long nowMs) {
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(ORG_ZONE).toLocalDate();
        return ChronoUnit.DAYS.between(today, PqcOverviewService.DEADLINE);
    }

    private boolean fresh(Snapshot s, long now) {
        return cacheMs > 0 && now - s.at() < cacheMs;
    }

    /**
     * SAF: kurum geneli özetten yalnız sayıları sıfırdan kurar. Kaynak yoksa ya da seviye sayıları okunamıyorsa null
     * (çağıran 503 döner — asla sıfır uydurulmaz).
     */
    static Map<String, Object> summarize(Map<String, Object> overview) {
        if (overview == null || !(overview.get("levels") instanceof Map<?, ?> lv)) return null;
        Map<String, Object> levels = new LinkedHashMap<>();
        long total = 0;
        for (String level : LEVELS) {
            if (!(lv.get(level) instanceof Number n)) return null;
            long v = Math.max(0, n.longValue());
            levels.put(level, v);
            total += v;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deadline", PqcOverviewService.DEADLINE.toString());
        out.put("total", total);
        out.put("levels", levels);
        Object gen = overview.get("generated_at");
        out.put("generated_at", gen instanceof String g && !g.isBlank() ? g : Instant.now().toString());
        return out;
    }

    private static ResponseEntity<Map<String, Object>> fail(HttpStatus status, String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", code);
        m.put("error", message);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(m);
    }
}
