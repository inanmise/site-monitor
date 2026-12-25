package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.DbQueryCheck;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.AlertLiveContextService;
import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.dbquery.DbQueryEvaluator;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import com.sitemonitor.service.heartbeat.HeartbeatClock;
import com.sitemonitor.service.heartbeat.HeartbeatEvaluator;
import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Nöbet rutini görev kanıtı (N-B, 2026-12-25): bağlı izlemenin SON sonucundan kanıt haritası üretir ve otomatik tamamlama
 * için "sağlıklı mı" kararını verir. Yalnız okur — hiçbir şey yazmaz, alarm açmaz. Veritabanı sorgusu kanıtı ASLA satır,
 * ölçülen değer ya da kural "gelen" değeri taşımaz: yalnız durum, süre, satır sayısı, geçen / toplam kural sayısı ve
 * (maskelenmiş) hata metni.
 */
@Slf4j
@Service
public class OnCallRoutineMonitorEvidence {

    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    /** "Şimdi kontrol et" sonrası okunan satırın en az bu kadar taze olması gerekir (aynı podun saati — küçük pay). */
    static final long FRESH_SLACK_MS = 5_000L;
    static final int NAME_MAX = 200;

    @Autowired(required = false) AlertLiveContextService live;
    @Autowired(required = false) DbQueryCheckRepository dbQueryChecks;
    @Autowired(required = false) HeartbeatMonitorRepository heartbeats;
    @Autowired(required = false) HeartbeatClock heartbeatClock;
    @Autowired(required = false) HolidayCalendarService holidays;
    @Autowired(required = false) AlertEventRepository alerts;

    /** Okuma sonucu: kanıt ya da (taze sonuç yok / okunamadı) neden. */
    public record Read(Map<String, Object> evidence, String pending) {
        static Read of(Map<String, Object> ev) {
            return new Read(ev, null);
        }

        static Read pending(String reason) {
            return new Read(null, reason);
        }
    }

    /** Ortak alanlar: tür (küçük harf), kimlik, ad. */
    static Map<String, Object> base(NocMonitorDirectory.Row row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("monitor_type", row.type().name().toLowerCase(Locale.ROOT));
        m.put("monitor_id", row.id());
        String name = row.name() == null ? "" : row.name().strip();
        m.put("monitor_name", name.length() > NAME_MAX ? name.substring(0, NAME_MAX) : name);
        return m;
    }

    /**
     * Elle tetiklenen kontrolden SONRA son satırı okur (SSL ve nabız hariç). {@code notBefore}'dan eski satır = bu kontrolün
     * sonucu değil → kanıt yok ({@code pending: "no_result"}). Okuma hatası → durum "unknown" kanıtı (asla yeşil değil).
     */
    public Read afterTrigger(NocMonitorDirectory.Row row, Instant notBefore) {
        if (row.type() == NocType.DBQUERY) return dbQuery(row, notBefore);
        if (row.type() == NocType.HEARTBEAT) return Read.of(heartbeat(row));
        Map<String, Object> last;
        try {
            last = live == null ? null : live.lastCheck(row.type().name().toLowerCase(Locale.ROOT), row.id());
        } catch (AlertLiveContextService.Unreadable e) {
            return Read.of(unknown(row, "Kontrol sonucu okunamadı."));
        }
        if (last == null) return Read.pending("no_result");
        String at = last.get("last_check_at") instanceof String s ? s : null;
        if (notBefore != null && !freshSince(at, notBefore)) return Read.pending("no_result");
        Map<String, Object> m = base(row);
        m.put("checked_at", at);
        String status = OnCallRoutineEvidence.status(last.get("status"));
        m.put("status", status);
        Object err = last.get("error_short");
        if (err != null && !"up".equals(status)) m.put("summary", OnCallRoutineEvidence.summary(String.valueOf(err)));
        if (last.get("response_ms") instanceof Number n) m.put("response_ms", n.longValue());
        if (last.get("days_left") instanceof Number n) m.put("days_left", n.intValue());
        return Read.of(m);
    }

    /** Veritabanı sorgusu: son satırdan durum + sayılar; satır verisi, ölçülen değer ve kural değerleri YOK. */
    Read dbQuery(NocMonitorDirectory.Row row, Instant notBefore) {
        DbQueryCheck c;
        try {
            c = dbQueryChecks == null ? null : dbQueryChecks.findTopByMonitorIdOrderByCheckedAtDesc(row.id()).orElse(null);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini kanıtı: sorgu sonucu okunamadı (#{}): {}", row.id(), e.getClass().getSimpleName());
            return Read.of(unknown(row, "Kontrol sonucu okunamadı."));
        }
        if (c == null) return Read.pending("no_result");
        if (notBefore != null && !freshSince(c.getCheckedAt(), notBefore)) return Read.pending("no_result");
        return Read.of(dbQueryEvidence(row, c));
    }

    static Map<String, Object> dbQueryEvidence(NocMonitorDirectory.Row row, DbQueryCheck c) {
        Map<String, Object> m = base(row);
        m.put("checked_at", c.getCheckedAt());
        String status = dbQueryStatus(c.getStatus(), c.getOk());
        m.put("status", status);
        if (!"up".equals(status) && c.getErrorMessage() != null && !c.getErrorMessage().isBlank()) {
            m.put("summary", OnCallRoutineEvidence.summary(c.getErrorMessage()));
        }
        if (c.getDurationMs() != null && c.getDurationMs() >= 0) m.put("duration_ms", c.getDurationMs().longValue());
        if (c.getRowCount() != null && c.getRowCount() >= 0) m.put("row_count", c.getRowCount());
        if (Boolean.TRUE.equals(c.getRowCountCapped())) m.put("row_count_capped", true);
        if (c.getRuleResultsJson() != null && !c.getRuleResultsJson().isBlank()) {
            try {
                List<DbQueryEvaluator.RuleResult> rr = DbQueryEvaluator.fromJson(c.getRuleResultsJson());
                if (rr != null && !rr.isEmpty()) {
                    int passed = 0;
                    for (DbQueryEvaluator.RuleResult r : rr) if (r.evaluated() && r.passed()) passed++;
                    m.put("rules_passed", passed);
                    m.put("rules_total", rr.size());
                }
            } catch (RuntimeException ignored) {
                // okunamayan kural sonucu sayılmaz
            }
        }
        if (c.getId() != null) m.put("check_id", c.getId());
        return m;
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

    /** SSL: "Şimdi kontrol et" yanıtının {@code data} alanından (sertifika kontrol ucu). */
    public static Map<String, Object> certificate(NocMonitorDirectory.Row row, Map<?, ?> data) {
        Map<String, Object> m = base(row);
        if (data == null) {
            m.put("status", "unknown");
            return m;
        }
        Object at = data.get("checked_at");
        if (at != null) m.put("checked_at", String.valueOf(at));
        Integer days = data.get("days_remaining") instanceof Number n ? n.intValue() : null;
        String raw = data.get("status") == null ? "" : String.valueOf(data.get("status")).trim().toLowerCase(Locale.ROOT);
        String status = switch (raw) {
            case "valid" -> "up";
            case "warning", "critical" -> "warn";
            case "error", "expired" -> "down";
            default -> "unknown";
        };
        if (days != null && days < 0) status = "down";
        m.put("status", status);
        if (days != null) m.put("days_left", days);
        Object err = data.get("error");
        if (err != null && !"up".equals(status) && !String.valueOf(err).isBlank()) {
            m.put("summary", OnCallRoutineEvidence.summary(String.valueOf(err)));
        }
        return m;
    }

    /** Nabız: dış istek yok — saklanan durumdan karar (pasif / bekleniyor / anahtarsız → bilinmiyor). */
    public Map<String, Object> heartbeat(NocMonitorDirectory.Row row) {
        HeartbeatMonitor hb;
        try {
            hb = heartbeats == null ? null : heartbeats.findById(row.id()).orElse(null);
        } catch (RuntimeException e) {
            return unknown(row, "Nabız durumu okunamadı.");
        }
        if (hb == null) return unknown(row, null);
        HeartbeatEvaluator.Verdict v = verdict(hb);
        Map<String, Object> m = base(row);
        if (hb.getLastTerminalMs() != null) m.put("checked_at", iso(hb.getLastTerminalMs()));
        String status;
        if (v == null || !Boolean.TRUE.equals(hb.getActive())) status = "unknown";
        else if (v.hasProblem()) status = "down";
        else status = switch (v.state()) {
            case HeartbeatEvaluator.STATE_UP, HeartbeatEvaluator.STATE_RUNNING -> "up";
            default -> "unknown";
        };
        m.put("status", status);
        if ("down".equals(status) && hb.getLastMessage() != null && !hb.getLastMessage().isBlank()) {
            m.put("summary", OnCallRoutineEvidence.summary(hb.getLastMessage()));
        }
        return m;
    }

    HeartbeatEvaluator.Verdict verdict(HeartbeatMonitor hb) {
        try {
            long now = heartbeatClock == null ? System.currentTimeMillis() : heartbeatClock.nowMs();
            return HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(hb), now, safeHolidays());
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini kanıtı: nabız değerlendirilemedi (#{}): {}", hb.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    private Set<LocalDate> safeHolidays() {
        try {
            Set<LocalDate> d = holidays == null ? null : holidays.days();
            return d == null ? Set.of() : d;
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    static Map<String, Object> unknown(NocMonitorDirectory.Row row, String summary) {
        Map<String, Object> m = base(row);
        m.put("status", "unknown");
        if (summary != null) m.put("summary", summary);
        return m;
    }

    // ── Otomatik tamamlama ────────────────────────────────────────────────────────────────────

    /**
     * İzleme {@code day} günü {@code from}–{@code to} penceresinde (Europe/Istanbul) SAĞLIKLI bir sonuç bildirdiyse kanıt;
     * değilse {@code null}. Sağlıklı = izleme etkin, son zamanlanmış sonuç (elle / yeniden kontrol değil) "up" ve penceredeki,
     * izlemenin anahtarında açık alarm yok (nabız: o gün pencerede başarılı sinyal + sorunsuz değerlendirme). Okunamayan her
     * parça → {@code null} (otomatik tik atılmaz).
     */
    public Map<String, Object> healthyIn(NocMonitorDirectory.Row row, LocalDate day, LocalTime from, LocalTime to) {
        if (row == null || !row.active() || row.type() == NocType.SSL) return null;
        Instant start = LocalDateTime.of(day, from == null ? LocalTime.MIN : from).atZone(ZONE).toInstant();
        Instant end = to == null ? day.plusDays(1).atStartOfDay(ZONE).toInstant()
                : LocalDateTime.of(day, to).atZone(ZONE).toInstant();
        if (!end.isAfter(start)) return null;
        Map<String, Object> ev;
        if (row.type() == NocType.HEARTBEAT) {
            ev = heartbeatHealthy(row, start, end);
        } else if (row.type() == NocType.DBQUERY) {
            ev = dbQueryHealthy(row, start, end);
        } else {
            ev = liveHealthy(row, start, end);
        }
        if (ev == null || !noOpenAlarm(row)) return null;
        ev.put("auto", true);
        return ev;
    }

    private Map<String, Object> liveHealthy(NocMonitorDirectory.Row row, Instant start, Instant end) {
        Map<String, Object> last;
        try {
            last = live == null ? null : live.lastCheck(row.type().name().toLowerCase(Locale.ROOT), row.id());
        } catch (AlertLiveContextService.Unreadable e) {
            return null;
        }
        if (last == null || Boolean.TRUE.equals(last.get("manual")) || Boolean.TRUE.equals(last.get("recheck"))) return null;
        if (!"up".equals(last.get("status"))) return null;
        String at = last.get("last_check_at") instanceof String s ? s : null;
        if (!within(at, start, end)) return null;
        Map<String, Object> m = base(row);
        m.put("checked_at", at);
        m.put("status", "up");
        if (last.get("response_ms") instanceof Number n) m.put("response_ms", n.longValue());
        if (last.get("days_left") instanceof Number n) m.put("days_left", n.intValue());
        return m;
    }

    private Map<String, Object> dbQueryHealthy(NocMonitorDirectory.Row row, Instant start, Instant end) {
        DbQueryCheck c;
        try {
            c = dbQueryChecks == null ? null : dbQueryChecks.findTopByMonitorIdOrderByCheckedAtDesc(row.id()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
        if (c == null || Boolean.TRUE.equals(c.getManual()) || Boolean.TRUE.equals(c.getRecheck())) return null;
        if (!"up".equals(dbQueryStatus(c.getStatus(), c.getOk())) || !within(c.getCheckedAt(), start, end)) return null;
        return dbQueryEvidence(row, c);
    }

    private Map<String, Object> heartbeatHealthy(NocMonitorDirectory.Row row, Instant start, Instant end) {
        HeartbeatMonitor hb;
        try {
            hb = heartbeats == null ? null : heartbeats.findById(row.id()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
        if (hb == null || !Boolean.TRUE.equals(hb.getActive()) || hb.getLastSuccessMs() == null) return null;
        long ok = hb.getLastSuccessMs();
        if (ok < start.toEpochMilli() || ok >= end.toEpochMilli()) return null;
        // son sonuç başarısız ya da değerlendirmede sorun varsa sağlıklı değil
        if (hb.getLastTerminalMs() != null && hb.getLastTerminalMs() > ok) return null;
        HeartbeatEvaluator.Verdict v = verdict(hb);
        if (v == null || v.hasProblem()) return null;
        Map<String, Object> m = base(row);
        m.put("checked_at", iso(ok));
        m.put("status", "up");
        return m;
    }

    /** İzlemenin anahtarında (küçük harf) türün alarm tiplerinden açık alarm yok mu. Okunamazsa false. */
    boolean noOpenAlarm(NocMonitorDirectory.Row row) {
        if (alerts == null) return false;
        String key = alarmKey(row);
        Set<String> types = MonitorTypeCatalog.ALERT_TYPES.get(row.type().name().toLowerCase(Locale.ROOT));
        if (key == null || key.isBlank() || types == null || types.isEmpty()) return false;
        try {
            return alerts.countOpenForKey(key, types) == 0;
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini otomatik tamamlama: açık alarm okunamadı ({}): {}", row.key(), e.getClass().getSimpleName());
            return false;
        }
    }

    /** Alarm anahtarı = {@code NocMonitorDirectory.keyOf} kuralı (port: host, dns: alan adı, ad anahtarlı türler: ad). */
    static String alarmKey(NocMonitorDirectory.Row r) {
        String k = switch (r.type()) {
            case PORT -> r.target() == null || r.target().lastIndexOf(':') < 0 ? r.target()
                    : r.target().substring(0, r.target().lastIndexOf(':'));
            case DNS -> r.target() == null ? null : r.target().replaceFirst(" [(][^)]*[)]$", "");
            case SCRIPTED, DBQUERY, HEARTBEAT, SSL -> r.name();
            default -> r.target();
        };
        return k == null ? null : k.toLowerCase(Locale.ROOT);
    }

    // ── Zaman ────────────────────────────────────────────────────────────────────────────────

    static Instant parse(String at) {
        if (at == null || at.isBlank()) return null;
        String s = at.strip().replace(' ', 'T');
        try {
            return java.time.OffsetDateTime.parse(s).toInstant();
        } catch (RuntimeException ignored) {
            // bölgesiz UTC (uygulamanın saklama biçimi)
        }
        try {
            return Instant.parse(OnCallRoutineWire.z(s));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Okunabilir ve {@code notBefore − pay}'dan eski mi (okunamayan zaman eski sayılmaz). */
    static boolean olderThan(String at, Instant notBefore) {
        Instant t = parse(at);
        return t != null && t.isBefore(notBefore.minusMillis(FRESH_SLACK_MS));
    }

    /**
     * "Şimdi kontrol et" sonrası okunan satır bu kontrolün sonucu mu: zamanı OKUNABİLİR ve {@code notBefore − pay}'dan eski
     * değil. Okunamayan / boş zaman taze sayılmaz (eski bir "up" satırı bu kontrolün kanıtı diye yazılmaz).
     */
    static boolean freshSince(String at, Instant notBefore) {
        return parse(at) != null && !olderThan(at, notBefore);
    }

    static boolean within(String at, Instant start, Instant end) {
        Instant t = parse(at);
        return t != null && !t.isBefore(start) && t.isBefore(end);
    }

    static String iso(long ms) {
        return OnCallRoutineStore.ts(Instant.ofEpochMilli(ms));
    }
}
