package com.sitemonitor.service;

import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.repository.DnsRecordRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.HttpCheckRepository;
import com.sitemonitor.repository.KeywordResultRepository;
import com.sitemonitor.repository.PageCheckRepository;
import com.sitemonitor.repository.PageSpeedCheckRepository;
import com.sitemonitor.repository.PingCheckRepository;
import com.sitemonitor.repository.PortCheckRepository;
import com.sitemonitor.repository.ScriptedCheckRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Alarm penceresinin "Şu an" kartı (İ1 madde 2, 2026-12-03): alarmın izlemesinin SON kontrolü — tür başına mevcut tek satırlık
 * "son kontrol" sorgusu ({@code findTopByMonitorIdOrderByCheckedAtDesc}, tek izleme kalıbı — Performans kuralları). Yalnız okur;
 * hiçbir kontrol çalıştırmaz, alarm kararına dokunmaz.
 *
 * <p>Biçim: {@code {last_check_at, status: up|down|warn|unknown, error_short?, failure_reason?, manual?, recheck?}}. Bilinmeyen
 * tür (sertifika ailesi, nabız — tetik ucu yok) ya da hiç kontrol yok → {@code null}; okuma hatası → {@link Unreadable}
 * (çağıran {@code live_error} yazar — "kontrol yok" demez). Depolar alan enjeksiyonuyla isteğe bağlı: elle kurulan testlerde
 * eksik olan tür {@code null} döner.
 */
@Service
public class AlertLiveContextService {

    private static final Logger log = LoggerFactory.getLogger(AlertLiveContextService.class);

    /** Kısa hata metninin üst sınırı (kart tek satır özet gösterir; tam metin Kontrol Geçmişi'nde). */
    static final int ERROR_MAX = 200;

    @Autowired(required = false) HttpCheckRepository httpRepo;
    @Autowired(required = false) KeywordResultRepository keywordRepo;
    @Autowired(required = false) PingCheckRepository pingRepo;
    @Autowired(required = false) PortCheckRepository portRepo;
    @Autowired(required = false) DnsRecordRepository dnsRepo;
    @Autowired(required = false) PageCheckRepository pageRepo;
    @Autowired(required = false) PageSpeedCheckRepository pageSpeedRepo;
    @Autowired(required = false) ScriptedCheckRepository scriptedRepo;
    @Autowired(required = false) DbQueryCheckRepository dbQueryRepo;
    @Autowired(required = false) DomainCheckRepository domainRepo;

    /** Son kontrol okunamadı — çağıran {@code live_error: true} yazar. */
    public static final class Unreadable extends RuntimeException {
        public Unreadable(Throwable cause) { super(cause == null ? null : cause.getClass().getSimpleName(), cause, false, false); }
    }

    /** "Şimdi kontrol et" tetik ucu olan aileler — nabızın (kontrol yok, sinyal bekler) ve sertifikanın burada yeri yok. */
    public static boolean checkable(String family) {
        return family != null && switch (family) {
            case "http", "keyword", "ping", "port", "dns", "page", "pagespeed", "scripted", "dbquery", "domain" -> true;
            default -> false;
        };
    }

    /**
     * {@code family} + izleme kimliği → son kontrolün özeti; yoksa {@code null}.
     *
     * @throws Unreadable veritabanı okunamadı
     */
    public Map<String, Object> lastCheck(String family, Long monitorId) {
        if (family == null || monitorId == null) return null;
        try {
            return switch (family) {
                case "http" -> httpRepo == null ? null : httpRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), tri(c.getOk()), c.getError(), null, c.getManual(), c.getRecheck())).orElse(null);
                case "keyword" -> keywordRepo == null ? null : keywordRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), c.getOk() != null ? tri(c.getOk()) : tri(c.getFound()), c.getError(),
                                c.getFailureReason(), c.getManual(), c.getRecheck())).orElse(null);
                case "ping" -> pingRepo == null ? null : pingRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), tri(c.getUp()), c.getError(), c.getFailureReason(), c.getManual(), c.getRecheck()))
                        .orElse(null);
                case "port" -> portRepo == null ? null : portRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), tri(c.getOpen()), c.getError(), c.getFailureReason(), c.getManual(), c.getRecheck()))
                        .orElse(null);
                case "dns" -> dnsRepo == null ? null : dnsRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), c.getError() == null || c.getError().isBlank() ? "up" : "down", c.getError(),
                                c.getFailureReason(), c.getManual(), null)).orElse(null);
                case "page" -> pageRepo == null ? null : pageRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), pageStatus(c.getStatus(), c.getOk()), c.getError(), c.getFailureReason(),
                                c.getManual(), c.getRecheck())).orElse(null);
                case "pagespeed" -> pageSpeedRepo == null ? null : pageSpeedRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), Boolean.FALSE.equals(c.getOk()) ? "down"
                                        : (c.getBreachedMetrics() != null && !c.getBreachedMetrics().isBlank() ? "warn" : tri(c.getOk())),
                                c.getErrorMessage(), c.getFailureReason(), c.getManual(), c.getRecheck())).orElse(null);
                case "scripted" -> scriptedRepo == null ? null : scriptedRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), scriptedStatus(c.getStatus(), c.getOk()), c.getError(), c.getFailureReason(),
                                c.getManual(), c.getRecheck())).orElse(null);
                case "dbquery" -> dbQueryRepo == null ? null : dbQueryRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), dbQueryStatus(c.getStatus(), c.getOk()), c.getErrorMessage(),
                                c.getFailureReason(), c.getManual(), c.getRecheck())).orElse(null);
                case "domain" -> domainRepo == null ? null : domainRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), domainStatus(c.getStatus()), c.getError(), c.getFailureReason(),
                                c.getManual(), null)).orElse(null);
                default -> null;
            };
        } catch (RuntimeException e) {
            log.debug("Alarm canlı bağlamı okunamadı ({} #{}): {}", family, monitorId, e.getClass().getSimpleName());
            throw new Unreadable(e);
        }
    }

    static String tri(Boolean ok) {
        return ok == null ? "unknown" : ok ? "up" : "down";
    }

    static String pageStatus(String status, Boolean ok) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "DOWN", "FAIL", "FAILED", "ERROR" -> "down";
            case "DEGRADED", "WARN", "WARNING" -> "warn";
            case "OK", "UP", "HEALTHY" -> "up";
            default -> tri(ok);
        };
    }

    static String scriptedStatus(String status, Boolean ok) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "PASS" -> "up";
            case "FAIL", "ERROR", "TIMEOUT" -> "down";
            case "WARNING", "NO_CHECKS" -> "warn";
            case "SKIPPED" -> "unknown";
            default -> tri(ok);
        };
    }

    static String dbQueryStatus(String status, Boolean ok) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "OK" -> "up";
            case "BREACH" -> "warn";
            case "FAIL" -> "down";
            case "UNKNOWN" -> "unknown";
            default -> Boolean.FALSE.equals(ok) ? "down" : "unknown";
        };
    }

    static String domainStatus(String status) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "VALID", "OK" -> "up";
            case "WARNING" -> "warn";
            case "CRITICAL", "EXPIRED" -> "down";
            default -> "unknown";
        };
    }

    private static Map<String, Object> row(String checkedAt, String status, String error, String reason, Boolean manual, Boolean recheck) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("last_check_at", checkedAt);
        m.put("status", status == null ? "unknown" : status);
        String e = shortError(error);
        if (e != null && !"up".equals(status)) m.put("error_short", e);
        if (reason != null && !reason.isBlank()) m.put("failure_reason", reason.trim());
        if (Boolean.TRUE.equals(manual)) m.put("manual", true);
        if (Boolean.TRUE.equals(recheck)) m.put("recheck", true);
        return m;
    }

    /** Tek satır, sorgu dizgisi maskeli (adresteki gizli parametre sızmasın), {@value #ERROR_MAX} karakterle sınırlı. */
    static String shortError(String error) {
        if (error == null) return null;
        String t = error.strip();
        if (t.isEmpty()) return null;
        int nl = t.indexOf('\n');
        if (nl > 0) t = t.substring(0, nl).strip();
        if (t.length() > 4 * ERROR_MAX) t = t.substring(0, 4 * ERROR_MAX);   // maskeleme girdisi de sınırlı
        t = SecretMask.maskUrlQuery(t);
        if (t.length() > ERROR_MAX) {
            int cut = ERROR_MAX - 1;
            if (Character.isLowSurrogate(t.charAt(cut))) cut--;
            t = t.substring(0, cut) + "…";
        }
        return t;
    }
}
