package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AlertNoiseBacktestService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;

/**
 * Gürültü önerisi geri-testi (R3 Öneri 12, 2026-12-10): {@code POST /api/monitoring/noise-backtest}. SALT OKUNUR — hiçbir
 * ayarı, satırı, alarmı değiştirmez (denetim kaydı yok: {@code AuditCoverageTest} istisnası). İzin = izlemeyi görebilme
 * ({@code monitoring.read/view} + izlemenin takımı oturumun izleme okuma kapsamında); hedefte görülebilir izleme yoksa 404
 * {@code NOISE_BACKTEST_MONITOR_NOT_FOUND} (eski pod'un yol bulunamadı 404'ünden ayrılsın diye kendi kodu).
 *
 * <p>Yük sınırları (pod belleği, dbquery geri-testi şablonu): ÖNCE eşzamanlılık izni ({@value #CONCURRENCY}; doluysa beklemeden
 * 429 {@code NOISE_BACKTEST_BUSY} + {@code Retry-After}; dakika hakkı HARCANMAZ), sonra kişi başına {@value #PER_MINUTE}/dk
 * (429 {@code RATE_LIMITED} + {@code Retry-After} + {@code retry_after_seconds}). Okuma hatası 503 {@code DB_UNAVAILABLE}.
 */
@RestController
@RequestMapping("/api/monitoring")
@Slf4j
public class AlertNoiseBacktestController {

    static final int PER_MINUTE = 6;
    static final int CONCURRENCY = 2;
    static final long BUSY_RETRY_S = 5;
    static final long WINDOW_MS = 60_000;
    static final int MAX_USERS = 5_000;

    private final AlertNoiseBacktestService service;
    private final PermissionService permissionService;
    final Semaphore slots = new Semaphore(CONCURRENCY);
    private final Map<String, Deque<Long>> recent = new ConcurrentHashMap<>();
    LongSupplier nowMs = System::currentTimeMillis;

    public AlertNoiseBacktestController(AlertNoiseBacktestService service, PermissionService permissionService) {
        this.service = service;
        this.permissionService = permissionService;
    }

    @PostMapping("/noise-backtest")
    public ResponseEntity<Map<String, Object>> backtest(@RequestBody(required = false) Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<String, Object> body = raw == null ? Map.of() : raw;
        String type = str(body.get("monitor_type"));
        type = type == null ? null : type.toLowerCase(Locale.ROOT);
        if (type == null || !AlertNoiseBacktestService.types().contains(type)) {
            throw new FieldValidationException("monitor_type", Msg.t(
                    "Geri-test yalnız HTTP, Keyword, Ping, Port ve Sayfa Hızı izlemeleri için yapılabilir.",
                    "A backtest is only available for HTTP, Keyword, Ping, Port and Page Speed monitors."));
        }
        String target = str(body.get("target"));
        if (target == null || target.length() > 2000) {
            throw new FieldValidationException("target", Msg.t("Geri-test için izlenen hedef gerekli.",
                    "The monitored target is required for a backtest."));
        }
        Long monitorId = whole(body, "monitor_id", 1, Long.MAX_VALUE, Msg.t("İzleme kimliği geçersiz.", "The monitor id is invalid."));
        Long attempts = whole(body, "confirm_attempts", 0, AlertNoiseBacktestService.CANDIDATE_MAX_ATTEMPTS,
                Msg.t("Teyit sayısı 0 ile " + AlertNoiseBacktestService.CANDIDATE_MAX_ATTEMPTS + " arasında bir tam sayı olmalı.",
                        "The confirmation count must be a whole number between 0 and " + AlertNoiseBacktestService.CANDIDATE_MAX_ATTEMPTS + "."));
        Long interval = whole(body, "confirm_interval_seconds", AlertNoiseBacktestService.MIN_INTERVAL_S, AlertNoiseBacktestService.MAX_INTERVAL_S,
                Msg.t("Teyit aralığı " + AlertNoiseBacktestService.MIN_INTERVAL_S + " ile " + AlertNoiseBacktestService.MAX_INTERVAL_S
                                + " saniye arasında olmalı.",
                        "The confirmation interval must be between " + AlertNoiseBacktestService.MIN_INTERVAL_S + " and "
                                + AlertNoiseBacktestService.MAX_INTERVAL_S + " seconds."));
        Long slow = whole(body, "slow_threshold_ms", AlertNoiseBacktestService.MIN_SLOW_MS, AlertNoiseBacktestService.MAX_SLOW_MS,
                Msg.t("Yavaşlık eşiği 1 ile " + AlertNoiseBacktestService.MAX_SLOW_MS + " ms arasında bir tam sayı olmalı.",
                        "The slow threshold must be a whole number between 1 and " + AlertNoiseBacktestService.MAX_SLOW_MS + " ms."));

        final String fType = type;
        AlertNoiseBacktestService.Target t;
        try {
            t = service.resolve(fType, target, monitorId, team -> SessionScope.canViewMonitoring(session, team),
                    SessionScope.seesAllMonitoring(session));
        } catch (Exception e) {
            log.warn("Gürültü geri-testi: izleme okunamadı: {}", e.getClass().getSimpleName());
            return unavailable();
        }
        if (t == null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", false);
            m.put("code", "NOISE_BACKTEST_MONITOR_NOT_FOUND");
            m.put("error", Msg.t("Bu hedefte görebildiğiniz bir izleme bulunamadı (silinmiş ya da başka bir takımın olabilir).",
                    "No monitor you can see was found on this target (it may be deleted or belong to another team)."));
            return ResponseEntity.status(404).body(m);
        }
        // Eşzamanlılık kapısı ÖNCE: dolu kapının reddi dakika hakkından düşmez
        if (!slots.tryAcquire()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", false);
            m.put("code", "NOISE_BACKTEST_BUSY");
            m.put("error", Msg.t("Geri-test şu an yoğun (bu sunucuda aynı anda en çok " + CONCURRENCY
                            + " geri-test koşar); birkaç saniye sonra yeniden deneyin.",
                    "Backtests are busy right now (at most " + CONCURRENCY + " run at once on this server); try again in a few seconds."));
            m.put("retry_after_seconds", BUSY_RETRY_S);
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(BUSY_RETRY_S)).body(m);
        }
        try {
            long wait = takeMinute(session);
            if (wait > 0) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("success", false);
                m.put("code", "RATE_LIMITED");
                m.put("error", Msg.t("Dakikada en çok " + PER_MINUTE + " geri-test yapılabilir; " + wait + " sn sonra yeniden deneyin.",
                        "At most " + PER_MINUTE + " backtests per minute; try again in " + wait + " s."));
                m.put("retry_after_seconds", wait);
                return ResponseEntity.status(429).header("Retry-After", String.valueOf(wait)).body(m);
            }
            Map<String, Object> data;
            try {
                data = service.run(t, new AlertNoiseBacktestService.Request(fType, target, t.id(),
                        attempts == null ? null : attempts.intValue(), interval == null ? null : interval.intValue(),
                        slow == null ? null : slow.intValue()));
            } catch (Exception e) {
                log.warn("Gürültü geri-testi okunamadı ({} #{}): {}", fType, t.id(), e.getClass().getSimpleName());
                return unavailable();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", true);
            m.put("data", data);
            return ResponseEntity.ok(m);
        } finally {
            slots.release();
        }
    }

    /** Kişi başına kayan dakika; sınır doluysa beklenecek saniye (hak harcanmaz), değilse 0 (hak harcanır). */
    long takeMinute(HttpSession session) {
        Object u = session == null ? null : session.getAttribute("username");
        String key = u == null ? "?" : u.toString().toLowerCase(Locale.ROOT);
        long now = nowMs.getAsLong();
        if (recent.size() > MAX_USERS) recent.entrySet().removeIf(e -> {
            synchronized (e.getValue()) { return e.getValue().isEmpty() || e.getValue().peekLast() < now - WINDOW_MS; }
        });
        Deque<Long> dq = recent.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (dq) {
            while (!dq.isEmpty() && dq.peekFirst() <= now - WINDOW_MS) dq.pollFirst();
            if (dq.size() >= PER_MINUTE) {
                long first = dq.peekFirst();
                return Math.max(1, (first + WINDOW_MS - now + 999) / 1000);
            }
            dq.addLast(now);
            return 0;
        }
    }

    private static ResponseEntity<Map<String, Object>> unavailable() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", "DB_UNAVAILABLE");
        m.put("error", Msg.t("Kontrol geçmişi şu an okunamadı; geri-test yapılamadı. Biraz sonra yeniden deneyin.",
                "The check history could not be read right now, so the backtest did not run. Try again shortly."));
        return ResponseEntity.status(503).body(m);
    }

    private static String str(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /** Katı tam sayı: JSON sayı (kesirsiz) ya da yalnız rakam metni; yok / null → null; aralık dışı → 400 alan hatası. */
    private static Long whole(Map<String, Object> body, String key, long min, long max, String message) {
        if (!body.containsKey(key)) return null;
        Object v = body.get(key);
        if (v == null) return null;
        Long n = null;
        if (v instanceof Integer || v instanceof Long || v instanceof Short) n = ((Number) v).longValue();
        else if (v instanceof Number num) {
            double d = num.doubleValue();
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) n = (long) d;
        } else if (v instanceof String s && !s.isBlank() && s.trim().length() <= 18 && s.trim().chars().allMatch(Character::isDigit)) {
            n = Long.parseLong(s.trim());
        }
        if (n == null || n < min || n > max) throw new FieldValidationException(key, message);
        return n;
    }
}
