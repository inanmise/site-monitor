package com.sitemonitor.service;

import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DnsRecordRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.HttpCheckRepository;
import com.sitemonitor.repository.KeywordResultRepository;
import com.sitemonitor.repository.PageCheckRepository;
import com.sitemonitor.repository.PageSpeedCheckRepository;
import com.sitemonitor.repository.PingCheckRepository;
import com.sitemonitor.repository.PortCheckRepository;
import com.sitemonitor.repository.PortMonitorRepository;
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
 * <p>Biçim: {@code {last_check_at, status: up|down|warn|unknown, error_short?, failure_reason?, manual?, recheck?, response_ms?,
 * days_left?}} (ham; alarm penceresi {@link #forAlarm} ile alarm türüne göre okunur hâle getirir — kesinti dışı türde
 * {@code up} → {@code ran}). Bilinmeyen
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

    // Türev Port / DNS satırının ETKİN takımı ("Şimdi kontrol et" ucunun kuralı — İ1 inceleme L1)
    @Autowired(required = false) PortMonitorRepository portMonitorRepo;
    @Autowired(required = false) DnsMonitorRepository dnsMonitorRepo;
    @Autowired(required = false) CertificateInventoryRepository inventoryRepo;

    /** Ham satırın yanıt süresi (ms) — {@link #forAlarm} yalnız YAVAŞLIK alarmında bırakır. */
    public static final String KEY_RESPONSE_MS = "response_ms";
    /** Ham satırın kalan günü (alan adı kaydı) — {@link #forAlarm} yalnız SÜRE DOLUMU alarmında bırakır. */
    public static final String KEY_DAYS_LEFT = "days_left";
    /**
     * Kesinti dışı alarmda sağlıklı son kontrolün durumu (İ1 inceleme M1): "kontrol çalıştı" — NÖTR, asla yeşil değil. Yavaşlık,
     * sertifika / süre, DNS değişikliği, içerik değişikliği, iş kuralı ihlali gibi alarmlarda kontrolün "başarılı" olması alarmın
     * düzeldiği anlamına gelmez (yavaş ama ayakta site, geçerli ama yakında dolacak sertifika, başarılı ama değişmiş DNS cevabı).
     */
    public static final String STATUS_RAN = "ran";

    /**
     * Ham son kontrolü ALARM türüne göre okunur hâle getirir (İ1 inceleme M1, saf). Yalnız kesinti ailesindeki alarmda
     * ({@link EscalationService#DOWN_ALERT_TYPES}) son kontrolün kararı alarmın sorusunu yanıtlar — orada {@code up} yeşil kalır.
     * Diğer her türde (bilinmeyen / null tür dahil) {@code up} → {@value #STATUS_RAN} (nötr); başarısız / uyarı / bilinmeyen kararlar
     * olduğu gibi kalır (hiçbiri yeşil değil). Aileye özgü kısa değer yalnız ucuzsa ve satırda varsa: yavaşlık alarmında
     * {@value #KEY_RESPONSE_MS}, süre dolumu alarmında {@value #KEY_DAYS_LEFT}; başka türde bu ham alanlar silinir.
     */
    public static Map<String, Object> forAlarm(Map<String, Object> raw, String alertType) {
        if (raw == null) return null;
        Map<String, Object> out = new LinkedHashMap<>(raw);
        Object ms = out.remove(KEY_RESPONSE_MS);
        Object days = out.remove(KEY_DAYS_LEFT);
        if (outageType(alertType)) return out;
        if ("up".equals(out.get("status"))) out.put("status", STATUS_RAN);
        if (alertType != null && alertType.endsWith("_SLOW") && ms != null) out.put(KEY_RESPONSE_MS, ms);
        if (alertType != null && alertType.contains("EXPIRY") && days != null) out.put(KEY_DAYS_LEFT, days);
        return out;
    }

    /** Alarm kesinti ailesinden mi (son kontrolün sağlıklı kararı alarmın düzeldiğini söyler mi). */
    public static boolean outageType(String alertType) {
        return alertType != null && EscalationService.DOWN_ALERT_TYPES.contains(alertType);
    }

    /**
     * "Şimdi kontrol et" ucunun İZİN kaynağı (İ1 inceleme L1) — {@code MonitoringController}'ın {@code /<tür>/{id}/check} uçlarıyla
     * birebir: sentetik {@code monitoring.scripted/execute}, diğerleri {@code monitoring.trigger/execute}
     * ({@code AlertLiveTriggerGateTest} kaynağı okuyarak eşitler).
     */
    public static String triggerPermission(String family) {
        return "scripted".equals(family) ? "monitoring.scripted" : "monitoring.trigger";
    }

    /** Tetik ucunda etkin (envanter) takımı kullanan aileler — {@code MonitoringController} {@code effectiveTeam(...)}. */
    public static final java.util.Set<String> DERIVED_TEAM_FAMILIES = java.util.Set.of("port", "dns");

    /**
     * İzlemenin tetik ucunda kullanılan ETKİN takımı (İ1 inceleme L1): envanterden türetilmiş Port / DNS satırının takımı
     * envanter kaydının takımıdır ({@code MonitoringController.effectiveTeamFrom} ile aynı kural: bağımsız satır ya da anahtar
     * yok → saklanan takım; envanter takımı doluysa o, değilse saklanan takım). Diğer aileler satır takımını döndürür. Okuma
     * hatasında satır takımı (tetik ucu da aynı anda okuyamaz).
     */
    public Long effectiveTeam(String family, Long monitorId, Long rowTeam) {
        if (monitorId == null || family == null || !DERIVED_TEAM_FAMILIES.contains(family)) return rowTeam;
        try {
            String key;
            Boolean standalone;
            Long stored;
            if ("port".equals(family)) {
                if (portMonitorRepo == null) return rowTeam;
                var m = portMonitorRepo.findById(monitorId).orElse(null);
                if (m == null) return rowTeam;
                key = m.getHost(); standalone = m.getStandalone(); stored = m.getTeamId();
            } else {
                if (dnsMonitorRepo == null) return rowTeam;
                var m = dnsMonitorRepo.findById(monitorId).orElse(null);
                if (m == null) return rowTeam;
                key = m.getDomain(); standalone = m.getStandalone(); stored = m.getTeamId();
            }
            if (Boolean.TRUE.equals(standalone) || key == null || inventoryRepo == null) return stored;
            Long invTeam = inventoryRepo.findByDomain(key).map(i -> i.getTeamId()).orElse(null);
            return invTeam != null ? invTeam : stored;
        } catch (RuntimeException e) {
            log.debug("Alarm canlı bağlamı — etkin takım okunamadı ({} #{}): {}", family, monitorId, e.getClass().getSimpleName());
            return rowTeam;
        }
    }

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
                        .map(c -> row(c.getCheckedAt(), tri(c.getOk()), c.getError(), null, c.getManual(), c.getRecheck(),
                                c.getResponseMs(), null)).orElse(null);
                case "keyword" -> keywordRepo == null ? null : keywordRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), c.getOk() != null ? tri(c.getOk()) : tri(c.getFound()), c.getError(),
                                c.getFailureReason(), c.getManual(), c.getRecheck(), c.getResponseMs(), null)).orElse(null);
                case "ping" -> pingRepo == null ? null : pingRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), tri(c.getUp()), c.getError(), c.getFailureReason(), c.getManual(), c.getRecheck(),
                                c.getRttMs(), null)).orElse(null);
                case "port" -> portRepo == null ? null : portRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), tri(c.getOpen()), c.getError(), c.getFailureReason(), c.getManual(), c.getRecheck(),
                                c.getResponseMs(), null)).orElse(null);
                case "dns" -> dnsRepo == null ? null : dnsRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), c.getError() == null || c.getError().isBlank() ? "up" : "down", c.getError(),
                                c.getFailureReason(), c.getManual(), null, c.getResponseMs(), null)).orElse(null);
                case "page" -> pageRepo == null ? null : pageRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), pageStatus(c.getStatus(), c.getOk()), c.getError(), c.getFailureReason(),
                                c.getManual(), c.getRecheck(), c.getResponseMs(), null)).orElse(null);
                case "pagespeed" -> pageSpeedRepo == null ? null : pageSpeedRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), Boolean.FALSE.equals(c.getOk()) ? "down"
                                        : (c.getBreachedMetrics() != null && !c.getBreachedMetrics().isBlank() ? "warn" : tri(c.getOk())),
                                c.getErrorMessage(), c.getFailureReason(), c.getManual(), c.getRecheck(), c.getResponseMs(), null))
                        .orElse(null);
                case "scripted" -> scriptedRepo == null ? null : scriptedRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), scriptedStatus(c.getStatus(), c.getOk()), c.getError(), c.getFailureReason(),
                                c.getManual(), c.getRecheck(), c.getDurationMs(), null)).orElse(null);
                case "dbquery" -> dbQueryRepo == null ? null : dbQueryRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), dbQueryStatus(c.getStatus(), c.getOk()), c.getErrorMessage(),
                                c.getFailureReason(), c.getManual(), c.getRecheck(), c.getDurationMs(), null)).orElse(null);
                case "domain" -> domainRepo == null ? null : domainRepo.findTopByMonitorIdOrderByCheckedAtDesc(monitorId)
                        .map(c -> row(c.getCheckedAt(), domainStatus(c.getStatus()), c.getError(), c.getFailureReason(),
                                c.getManual(), null, null, c.getDaysRemaining())).orElse(null);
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

    private static Map<String, Object> row(String checkedAt, String status, String error, String reason, Boolean manual, Boolean recheck,
                                           Number timeMs, Integer daysLeft) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("last_check_at", checkedAt);
        m.put("status", status == null ? "unknown" : status);
        String e = shortError(error);
        if (e != null && !"up".equals(status)) m.put("error_short", e);
        if (reason != null && !reason.isBlank()) m.put("failure_reason", reason.trim());
        if (Boolean.TRUE.equals(manual)) m.put("manual", true);
        if (Boolean.TRUE.equals(recheck)) m.put("recheck", true);
        if (timeMs != null && timeMs.longValue() >= 0) m.put(KEY_RESPONSE_MS, timeMs.longValue());
        if (daysLeft != null) m.put(KEY_DAYS_LEFT, daysLeft);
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
