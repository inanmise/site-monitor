package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.DomainCheck;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.MonitorSchedule;
import com.sitemonitor.model.UserPushDelivery;
import com.sitemonitor.model.WeakAlgorithmException;
import com.sitemonitor.repository.ActivityLogRepository;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.MonitorChangeLogRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.UserPushDeliveryRepository;
import com.sitemonitor.repository.WeakAlgorithmExceptionRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.KeywordMonitorRepository;
import com.sitemonitor.repository.PageMonitorRepository;
import com.sitemonitor.repository.PageSpeedMonitorRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.repository.ScriptedMonitorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * "Sizin için — bugün" panelinin İZLEME kartları (2026-09-19; zayıf-algoritma istisnası kartının
 * yerine, kullanıcı seçimi): kararsız (flapping) · yavaşlayan · sessiz/bayat · alan adı kaydı dolan;
 * ve aynı gün eklenen iki kart daha: teslim edilemeyen bildirim (24 sa) · sertifika sağlık bulguları.
 * Dokuz izleme türünü activity_log (tek kaynak) + izleme tabloları üstünden okur.
 *
 * <p>Hesap TÜM takımlar için bir kez yapılır ve 60 sn önbelleğe alınır ({@code today-monitors});
 * takım görünürlüğü {@link TodayPanelService} tarafında satır bazında süzülür — panel her kullanıcıda
 * 2 dk'da bir yoklandığından 100 kullanıcı × 4 tarama yerine dakikada 1 tarama.
 * Her kart kendi try/catch'inde: biri düşerse diğerleri çizilir.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TodayMonitorInsightsService {

    /** Kararsız: son 24 saatte UP↔DOWN geçiş sayısı eşiği. */
    static final int FLAP_WINDOW_HOURS = 24, FLAP_MIN_TRANSITIONS = 3;
    /** Yavaşlayan: son 24 saat ortalaması, önceki 6 günün tabanına göre ≥1,5× VE ≥100 ms (10→16 ms gürültüsü elensin); iki tarafta da ≥3 örnek. */
    static final double SLOW_RATIO = 1.5;
    static final long SLOW_MIN_DELTA_MS = 100;
    static final int SLOW_MIN_SAMPLES = 3, SLOW_BASELINE_DAYS = 7;
    /** Bayat: son kontrol 2×aralığı (taban 5 dk) aşmış aktif izleme; 7 gün geriye bakılır (idx_act_time), daha eskisi "7+ gündür yok". */
    static final int STALE_FACTOR = 2, STALE_FLOOR_SEC = 300, STALE_LOOKBACK_DAYS = 7;
    /** Alan adı kaydı: 30 gün altı (ve dolmuş). */
    static final int DOMAIN_DAYS = 30;
    /** Teslim edilemeyen bildirim penceresi (saat). */
    static final int NOTIFY_WINDOW_HOURS = 24;
    /** "Susturulmuş ve bakımda" (2026-09-23): bu kadar saat içinde başlayacak bakım da listelenir. */
    static final int MAINT_SOON_HOURS = 24;
    /** … ve bu kadar gün içinde süresi dolacak zayıf-algoritma istisnası (dolunca bulgu geri gelir). */
    static final int EXCEPTION_SOON_DAYS = 7;
    /** "Son 24 saatte" şeridi penceresi (saat). */
    static final int RECENT_WINDOW_HOURS = 24;
    /** Sağlık bulgusu: FAIL satırlar; "expiry" kendi kartında (30 gün altı sertifika) → hariç. Bunlar KRİTİK sayılır. */
    static final Set<String> HEALTH_CRITICAL_KEYS = Set.of("revocation", "trust", "sanMatch", "chain");
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    /** Yavaşlama için whois gecikmesi anlamsız → DOMAIN dışarıda. */
    private static final Set<String> SLOW_TYPES = Set.of("HTTP", "PORT", "PING", "DNS", "KEYWORD", "PAGE", "PAGESPEED", "SCRIPTED",
            "DBQUERY");

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final ActivityLogRepository activityRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final NotificationLogRepository notificationLogRepo;
    private final UserPushDeliveryRepository pushDeliveryRepo;
    private final AlertEventRepository alertEventRepo;
    private final LatestCheckRepository latestCheckRepo;
    private final WeakAlgorithmExceptionRepository exceptionRepo;
    private final CertificateHealthService healthService;
    private final DomainCheckRepository domainCheckRepo;
    private final HttpMonitorRepository httpRepo;
    private final PortMonitorRepository portRepo;
    private final PingMonitorRepository pingRepo;
    private final DnsMonitorRepository dnsRepo;
    private final KeywordMonitorRepository keywordRepo;
    private final PageMonitorRepository pageRepo;
    private final PageSpeedMonitorRepository pageSpeedRepo;
    /** Veritabanı sorgu izlemesi (11. tür, 2026-10-31) — alan enjeksiyonu, isteğe bağlı (yapıcıyla kurulan testler bozulmasın). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryMonitorRepository dbQueryRepo;
    /** Nabız izleme (12. tür, 2026-11-26) — alan enjeksiyonu, isteğe bağlı. "Bayat" kuralı alarmla aynı (LATE). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatRepo;
    private final ScriptedMonitorRepository scriptedRepo;
    /** Tatil takvimi — zamanlamalı sentetik izlemenin "kaçırılan planlı koşum" kuralı için (k6r inceleme #3); isteğe bağlı. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendar;
    private final DomainMonitorRepository domainRepo;
    private final MaintenanceWindowRepository maintenanceRepo;
    private final MaintenanceService maintenanceService;
    private final MonitorChangeLogRepository changeLogRepo;

    /**
     * "Yavaşlayan" kartının TABAN ortalamasının (önceki 6 gün) bellek ömrü (ms) — performans 2026-11-06 (PF1 #5 / PF2 #5).
     * Taban penceresi yavaş kayar ama sorgusu 6 günün tüm başarılı kontrollerini topluyordu (yerel ≈ 220 ms, görüntü her
     * 60 sn'de bir doluyor). Bu süre içinde aynı taban kullanılır (pencere en çok bu kadar kayar); "bugün" ortalaması her
     * dolumda okunur. 0 → kapalı (elle kurulan birim testlerinin varsayılanı).
     */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.today.baseline-cache-ms:600000}")
    long baselineCacheMs;

    /** Bellekteki taban: hesaplandığı an (görüntünün {@code now}'ı, ms) + "TYPE:id" → {ortalama, adet}. */
    private record Baseline(long atMs, Map<String, double[]> byMonitor) {}
    private volatile Baseline baselineCache;

    /**
     * Tüm takımlar için hesaplanmış listeler. Satırlar {@code team_id} ve {@code domain} taşır (süzme için).
     * {@code paused}: duraklatılmış izlemeler (2026-09-23'e kadar yalnız TÜM takımların SAYISIYDI — kapsam
     * sızıntısı; artık satır, süzme panelde). {@code maintenance}/{@code exceptions}: "Susturulmuş ve bakımda"
     * kartı. {@code recent}: son 24 saat şeridi — {@code opened}/{@code resolved} (alarm) ve {@code renewed}
     * (sertifika) satırları.
     */
    public record Snapshot(List<Map<String, Object>> flapping, List<Map<String, Object>> slow,
                           List<Map<String, Object>> stale, List<Map<String, Object>> paused, List<Map<String, Object>> domains,
                           int domainsExpired, List<Map<String, Object>> notifications, List<Map<String, Object>> health,
                           List<Map<String, Object>> maintenance, List<Map<String, Object>> exceptions,
                           Map<String, List<Map<String, Object>>> recent) { }

    @Cacheable(value = "today-monitors", sync = true)
    public Snapshot snapshot() {
        return snapshot(Instant.now());
    }

    /** Test edilebilir çekirdek — {@code now} enjekte edilir (kayan pencere, sabit fixture tarihi YOK). */
    public Snapshot snapshot(Instant now) {
        Map<String, MonitorSchedule> monitors = loadMonitors();
        List<LatestCheck> latest = loadLatest();
        List<Map<String, Object>> flapping = safe(() -> flapping(now, monitors));
        List<Map<String, Object>> slow = safe(() -> slow(now, monitors));
        Set<String> activeDomains = activeInventoryDomains();
        List<Map<String, Object>> stale = safe(() -> stale(now, monitors, activeDomains));
        List<Map<String, Object>> paused = safe(() -> paused(now, monitors, activeDomains));
        int[] expired = {0};
        List<Map<String, Object>> domains = safe(() -> domains(monitors, expired));
        List<Map<String, Object>> notifications = safe(() -> notifications(now));
        List<Map<String, Object>> health = safe(() -> health(now, latest));
        List<Map<String, Object>> maintenance = safe(() -> maintenance(now));
        List<Map<String, Object>> exceptions = safe(() -> exceptions(now));
        Map<String, List<Map<String, Object>>> recent = new LinkedHashMap<>();
        recent.put("opened", safe(() -> openedSince(now)));
        recent.put("resolved", safe(() -> resolvedSince(now)));
        recent.put("renewed", safe(() -> renewedSince(now, latest)));
        return new Snapshot(flapping, slow, stale, paused, domains, expired[0], notifications, health, maintenance, exceptions, recent);
    }

    private List<LatestCheck> loadLatest() {
        try { return latestCheckRepo.findAll(); }
        catch (Exception e) { log.debug("today/monitors latest_checks okunamadı: {}", e.toString()); return List.of(); }
    }

    private static List<Map<String, Object>> safe(Supplier<List<Map<String, Object>>> s) {
        try { return s.get(); }
        catch (Exception e) { log.debug("today/monitors kartı atlandı: {}", e.toString()); return List.of(); }
    }

    static String key(String type, Long id) { return type + ":" + id; }

    private Map<String, MonitorSchedule> loadMonitors() {
        Map<String, MonitorSchedule> out = new HashMap<>();
        List<Supplier<List<? extends MonitorSchedule>>> sources = List.of(
                httpRepo::findAll, portRepo::findAll, pingRepo::findAll, dnsRepo::findAll, keywordRepo::findAll,
                pageRepo::findAll, pageSpeedRepo::findAll, scriptedRepo::findAll, domainRepo::findAll);
        if (dbQueryRepo != null || heartbeatRepo != null) {
            List<Supplier<List<? extends MonitorSchedule>>> all = new ArrayList<>(sources);
            if (dbQueryRepo != null) all.add(dbQueryRepo::findAll);
            if (heartbeatRepo != null) all.add(heartbeatRepo::findAll);
            sources = all;
        }
        for (Supplier<List<? extends MonitorSchedule>> src : sources) {
            // SİLİNMİŞ DNS/Port standalone satır (deleted_at, 2026-09-27) hiçbir kartta yoktur — eskiden silme =
            // duraklatma olduğu için silinen izlemeler "Duraklatılmış" kartında görünüyordu.
            try { for (MonitorSchedule m : src.get()) if (m.getId() != null && !m.scheduleDeleted()) out.put(key(m.scheduleType(), m.getId()), m); }
            catch (Exception e) { log.debug("today/monitors izleme listesi okunamadı: {}", e.toString()); }
        }
        return out;
    }

    /** Aktif envanter alanları — envanter-türevi DNS/Port izlemesi bunların dışındaysa süpürme onu atlar (öksüz), bayat sayılmaz. */
    private Set<String> activeInventoryDomains() {
        Set<String> out = new HashSet<>();
        try { inventoryRepo.findByActiveTrueOrderByDomainAsc().forEach(i -> { if (i.getDomain() != null) out.add(i.getDomain().toLowerCase()); }); }
        catch (Exception e) { log.debug("today/monitors envanter okunamadı: {}", e.toString()); }
        return out;
    }

    /** Ortak satır başı: tür, id, ad, hedef, alan (görünürlük), takım. */
    private static Map<String, Object> row(MonitorSchedule m) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", m.scheduleType()); r.put("monitor_id", m.getId()); r.put("name", m.getName());
        r.put("target", m.scheduleTarget()); r.put("domain", hostOf(m.scheduleTarget()));
        r.put("team_id", m.getTeamId());
        return r;
    }

    /** URL/host:port → çıplak host (envanter alanıyla eşleşsin; takımsız DNS/Port izlemeleri buradan görünür olur). */
    static String hostOf(String target) {
        if (target == null || target.isBlank()) return null;
        String s = target.trim();
        int i = s.indexOf("://"); if (i >= 0) s = s.substring(i + 3);
        int slash = s.indexOf('/'); if (slash >= 0) s = s.substring(0, slash);
        int at = s.lastIndexOf('@'); if (at >= 0) s = s.substring(at + 1);
        if (!s.startsWith("[")) { int colon = s.indexOf(':'); if (colon >= 0) s = s.substring(0, colon); }
        return s.isBlank() ? null : s.toLowerCase();
    }

    private static boolean bad(String status) { return "ERROR".equals(status) || "TIMEOUT".equals(status); }

    // ── 1) Kararsız (flapping) ──────────────────────────────────────────────────────────────
    private List<Map<String, Object>> flapping(Instant now, Map<String, MonitorSchedule> monitors) {
        String since = ISO.format(now.minus(Duration.ofHours(FLAP_WINDOW_HOURS)));
        Map<String, List<Long>> idsByType = new LinkedHashMap<>();
        for (Object[] r : activityRepo.monitorsWithFailureSince(since))
            idsByType.computeIfAbsent((String) r[0], k -> new ArrayList<>()).add(((Number) r[1]).longValue());
        List<Map<String, Object>> items = new ArrayList<>();
        for (var e : idsByType.entrySet()) {
            String type = e.getKey();
            Long curId = null; Boolean prevBad = null; int transitions = 0; String lastStatus = null, lastTime = null;
            List<Object[]> seq = activityRepo.statusSequence(type, e.getValue(), since);
            for (int i = 0; i <= seq.size(); i++) {
                Object[] r = i < seq.size() ? seq.get(i) : null;
                Long id = r == null ? null : ((Number) r[0]).longValue();
                if (r == null || !id.equals(curId)) {
                    if (curId != null && transitions >= FLAP_MIN_TRANSITIONS) {
                        MonitorSchedule m = monitors.get(key(type, curId));
                        if (m != null && Boolean.TRUE.equals(m.getActive())) {
                            Map<String, Object> row = row(m);
                            row.put("transitions", transitions); row.put("last_status", bad(lastStatus) ? "DOWN" : "UP"); row.put("last_time", lastTime);
                            items.add(row);
                        }
                    }
                    if (r == null) break;
                    curId = id; prevBad = null; transitions = 0;
                }
                boolean b = bad((String) r[2]);
                if (prevBad != null && prevBad != b) transitions++;
                prevBad = b; lastStatus = (String) r[2]; lastTime = (String) r[1];
            }
        }
        items.sort(Comparator.<Map<String, Object>>comparingInt(m -> -(Integer) m.get("transitions"))
                .thenComparing(m -> String.valueOf(m.get("name"))));
        return items;
    }

    // ── 2) Yavaşlayan ────────────────────────────────────────────────────────────────────────
    private List<Map<String, Object>> slow(Instant now, Map<String, MonitorSchedule> monitors) {
        String dayAgo = ISO.format(now.minus(Duration.ofHours(24)));
        String baseFrom = ISO.format(now.minus(Duration.ofDays(SLOW_BASELINE_DAYS)));
        Map<String, double[]> today = avg(activityRepo.avgResponseByMonitor(dayAgo, "9999-12-31T23:59:59"));
        Map<String, double[]> base = baseline(now, baseFrom, dayAgo);
        List<Map<String, Object>> items = new ArrayList<>();
        for (var e : today.entrySet()) {
            double[] t = e.getValue(), b = base.get(e.getKey());
            if (b == null || t[1] < SLOW_MIN_SAMPLES || b[1] < SLOW_MIN_SAMPLES || b[0] <= 0) continue;
            if (t[0] < b[0] * SLOW_RATIO || t[0] - b[0] < SLOW_MIN_DELTA_MS) continue;
            MonitorSchedule m = monitors.get(e.getKey());
            if (m == null || !Boolean.TRUE.equals(m.getActive()) || !SLOW_TYPES.contains(m.scheduleType())) continue;
            Map<String, Object> row = row(m);
            row.put("today_ms", Math.round(t[0])); row.put("baseline_ms", Math.round(b[0]));
            row.put("ratio", Math.round(t[0] / b[0] * 10) / 10.0); row.put("samples", (int) t[1]);
            items.add(row);
        }
        items.sort(Comparator.comparingDouble((Map<String, Object> m) -> -(Double) m.get("ratio")));
        return items;
    }

    /**
     * Taban ortalaması — {@link #baselineCacheMs} içinde hesaplanmışsa bellekten (saat geri gittiyse yeniden). Okuma hatası
     * belleğe yazılmaz (çağıran kartı atlar; sonraki dolum yeniden dener).
     */
    private Map<String, double[]> baseline(Instant now, String baseFrom, String dayAgo) {
        long nowMs = now.toEpochMilli();
        Baseline b = baselineCache;
        if (baselineCacheMs > 0 && b != null && nowMs >= b.atMs() && nowMs - b.atMs() < baselineCacheMs) return b.byMonitor();
        Map<String, double[]> fresh = avg(activityRepo.avgResponseByMonitor(baseFrom, dayAgo));
        if (baselineCacheMs > 0) baselineCache = new Baseline(nowMs, java.util.Collections.unmodifiableMap(fresh));
        return fresh;
    }

    /** (tür, id, avg, count) satırları → "TYPE:id" → {avg, count}. */
    private static Map<String, double[]> avg(List<Object[]> rows) {
        Map<String, double[]> out = new HashMap<>();
        for (Object[] r : rows) {
            if (r[2] == null) continue;
            out.put(key((String) r[0], ((Number) r[1]).longValue()),
                    new double[]{((Number) r[2]).doubleValue(), ((Number) r[3]).doubleValue()});
        }
        return out;
    }

    // ── 3) Sessiz / bayat ────────────────────────────────────────────────────────────────────
    private List<Map<String, Object>> stale(Instant now, Map<String, MonitorSchedule> monitors, Set<String> activeDomains) {
        Instant sinceAt = now.minus(Duration.ofDays(STALE_LOOKBACK_DAYS));
        String since = ISO.format(sinceAt);
        Map<String, String> last = new HashMap<>();
        // Performans 2026-11-06 (PF1 #5): izleme başına ilişkili MAX (idx_act_type_mon_time) — 7 günü topluca okumaz.
        for (Object[] r : activityRepo.lastCheckPerMonitor(since))
            if (r[2] != null) last.put(key((String) r[0], ((Number) r[1]).longValue()), (String) r[2]);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<LocalDate> hbHolidays = null;   // nabız satırı varken bir kez okunur
        for (MonitorSchedule m : monitors.values()) {
            if (!Boolean.TRUE.equals(m.getActive())) continue;   // duraklatılmış → kendi kartında (paused)
            // Nabız (12. tür, 2026-11-26): "bayat" = alarmla AYNI kural (HeartbeatEvaluator — LATE sorunu). Aralığın katı ya da
            // planlı koşum kuralı burada YANLIŞ olurdu: sinyali iş gönderir, pencere / cron dışında beklemek gecikme değildir.
            // PlannedSchedule dalından ÖNCE (nabız izlemesi de PlannedSchedule'dır).
            if (m instanceof com.sitemonitor.model.HeartbeatMonitor hb) {
                if (hbHolidays == null) hbHolidays = holidays();
                Map<String, Object> row = heartbeatStaleRow(hb, now, hbHolidays);
                if (row != null) items.add(row);
                continue;
            }
            // Envanter-türevi DNS/Port: alanı aktif envanterde değilse süpürme BİLEREK atlıyor (öksüz) → bayat değil.
            if (!m.scheduleStandalone() && !activeDomains.contains(String.valueOf(hostOf(m.scheduleTarget())))) continue;
            int interval = m.getIntervalSeconds() != null && m.getIntervalSeconds() > 0 ? m.getIntervalSeconds() : STALE_FLOOR_SEC;
            long thresholdSec = Math.max((long) interval * STALE_FACTOR, STALE_FLOOR_SEC);
            String lastAt = last.get(key(m.scheduleType(), m.getId()));
            // Veritabanı sorgusu (2026-10-31): vade kendi zamanlamasından (cron / pencere / tatil) — aralığın katı kuralı
            // gece / hafta sonu bekleyen izlemeyi "bayat" sayardı. Planlı çalışma (next_run_at) + pay geçmediyse bayat değil.
            // Zamanlamalı sentetik izleme (k6r D2, 2026-10-31): aynı planlı koşum kuralı — pencere dışında beklemek bayatlık değil
            // Sayfa Hızı zamanlaması (2026-11-15, madde 14) da aynı kural
            if (m instanceof com.sitemonitor.model.PlannedSchedule sm && ScriptedSchedule.hasPlan(sm)) {
                // Pencerede kontrol yoksa: izleme pencere İÇİNDE yaratıldıysa yaratılış anından ölçülür (koşmayan yeni izleme de
                // planlı koşumu kaçırınca gecikmiş görünür — k6r inceleme #3, bilinmeyen yeşil olmasın); pencereden ÖNCE
                // yaratıldıysa son kontrol bilinmez (aylık cron 7 günlük pencerede kontrol göstermeyebilir) → yalnız plan kuralı.
                Instant createdAt = parse(sm.getCreatedAt());
                String lastOrCreated = lastAt != null ? lastAt
                        : createdAt != null && createdAt.isAfter(sinceAt) ? sm.getCreatedAt() : null;
                if (!MonitoringOverviewService.isScriptedStale(sm, lastOrCreated, now, holidays())) continue;
                Instant ref = lastAt != null ? parse(lastAt)
                        : sm.getCreatedAt() != null ? parse(sm.getCreatedAt()) : parse(sm.getNextRunAt());
                if (ref == null) continue;
                Map<String, Object> row = row(m);
                row.put("last_check", lastAt); row.put("age_min", Duration.between(ref, now).getSeconds() / 60);
                row.put("never", lastAt == null); row.put("interval_sec", interval);
                row.put("expected_min", MonitoringOverviewService.DBQUERY_STALE_GRACE_SECONDS / 60);
                items.add(row);
                continue;
            }
            if (m instanceof com.sitemonitor.model.DbQueryMonitor dq) {
                if (!MonitoringOverviewService.isDbQueryStale(dq, now)) continue;
                Instant ref = lastAt != null ? parse(lastAt) : parse(dq.getNextRunAt());
                if (ref == null) continue;
                Map<String, Object> row = row(m);
                row.put("last_check", lastAt); row.put("age_min", Duration.between(ref, now).getSeconds() / 60);
                row.put("never", lastAt == null); row.put("interval_sec", interval);
                row.put("expected_min", MonitoringOverviewService.DBQUERY_STALE_GRACE_SECONDS / 60);
                items.add(row);
                continue;
            }
            Instant created = parse(m.getCreatedAt());
            // Pencerede kontrol yok: pencereden ÖNCE yaratılmışsa "7+ gündür kontrol yok" (yaş pencereyle sınırlı —
            // tam tarih için tüm tabloyu taramayız); pencerede yaratılmışsa yaratılış anından ölç ("hiç kontrol edilmedi").
            boolean never = lastAt == null && created != null && created.isAfter(sinceAt);
            Instant ref = lastAt != null ? parse(lastAt) : (created == null || created.isBefore(sinceAt) ? sinceAt : created);
            if (ref == null) continue;
            long ageSec = Duration.between(ref, now).getSeconds();
            if (ageSec <= thresholdSec) continue;
            Map<String, Object> row = row(m);
            row.put("last_check", lastAt); row.put("age_min", ageSec / 60); row.put("never", never);
            row.put("interval_sec", interval); row.put("expected_min", thresholdSec / 60);
            items.add(row);
        }
        items.sort(Comparator.comparingLong((Map<String, Object> m) -> -(Long) m.get("age_min")));
        return items;
    }

    /**
     * Nabız izlemesinin "bayat" satırı (2026-11-26): değerlendirici LATE sorunu bildirirse (anahtarı olan etkin izleme, son
     * andan sonra sonuç sinyali yok, izinli bir çalışmanın içinde değil) satır; aksi halde null. {@code last_check} = son SONUÇ
     * sinyali (SUCCESS / FAIL); hiç gelmediyse null + {@code never}; yaş son sonuçtan (yoksa kurulma anından); beklenen =
     * aralık + tolerans (dk, yukarı yuvarlanır); {@code late_by_min} = son andan bu yana geçen süre. Karar hesaplanamazsa null.
     */
    static Map<String, Object> heartbeatStaleRow(com.sitemonitor.model.HeartbeatMonitor m, Instant now, Set<LocalDate> holidays) {
        if (m == null || now == null) return null;
        long nowMs = now.toEpochMilli();
        com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict v;
        try {
            v = com.sitemonitor.service.heartbeat.HeartbeatEvaluator.evaluate(
                    com.sitemonitor.service.heartbeat.HeartbeatEvaluator.of(m), nowMs, holidays == null ? Set.of() : holidays);
        } catch (Exception e) {
            log.debug("today/monitors nabız kararı hesaplanamadı (#{}): {}", m.getId(), e.toString());
            return null;
        }
        if (!v.problems().contains(com.sitemonitor.service.heartbeat.HeartbeatEvaluator.PROBLEM_LATE)) return null;
        Long last = m.getLastTerminalMs();
        long refMs = last != null ? last : m.getArmedMs() != null ? m.getArmedMs() : nowMs;
        int interval = m.getIntervalSeconds() != null && m.getIntervalSeconds() > 0
                ? m.getIntervalSeconds() : com.sitemonitor.model.HeartbeatMonitor.DEFAULT_INTERVAL_SECONDS;
        int grace = m.getGraceSeconds() != null && m.getGraceSeconds() >= 0
                ? m.getGraceSeconds() : com.sitemonitor.model.HeartbeatMonitor.DEFAULT_GRACE_SECONDS;
        Map<String, Object> row = row(m);
        row.put("last_check", last == null ? null : com.sitemonitor.service.heartbeat.HeartbeatAlarmText.iso(last));
        row.put("age_min", Math.max(0L, (nowMs - refMs) / 60_000L));
        row.put("never", last == null);
        row.put("interval_sec", interval);
        row.put("expected_min", ((long) interval + grace + 59) / 60);
        row.put("late_by_min", v.lateBySeconds() / 60);
        return row;
    }

    /** Tatil günleri (servis 60 sn bellekli); okunamaz / servis yok → boş küme. */
    private Set<LocalDate> holidays() {
        com.sitemonitor.service.dbquery.HolidayCalendarService h = holidayCalendar;
        if (h == null) return Set.of();
        try {
            Set<LocalDate> d = h.days();
            return d == null ? Set.of() : d;
        } catch (Exception e) {
            return Set.of();
        }
    }

    static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso).toInstant(ZoneOffset.UTC); }
        catch (Exception e) { return null; }
    }

    // ── 5) Teslim edilemeyen bildirim (24 sa) ───────────────────────────────────────────────
    /** E-posta / webhook (notification_logs, alarm üstünden takım+alan) + push (user_push_deliveries, takım). Yeni üstte. */
    private List<Map<String, Object>> notifications(Instant now) {
        String since = ISO.format(now.minus(Duration.ofHours(NOTIFY_WINDOW_HOURS)));
        List<Map<String, Object>> items = new ArrayList<>();
        // Performans 2026-11-06 (PF2 #6): gövdesiz satırlar — posta HTML'i (satır başına onlarca KB) okunmaz. Sütunlar:
        // alertEventId, sentAt, recipientEmail, subject, emailStatus, webhookStatus.
        List<Object[]> logs = notificationLogRepo.findStatusRowsSince(since);
        Set<Long> eventIds = new HashSet<>();
        for (Object[] n : logs) if (n[0] != null && (failed((String) n[4]) || failed((String) n[5]))) eventIds.add(((Number) n[0]).longValue());
        Map<Long, AlertEvent> events = new HashMap<>();
        if (!eventIds.isEmpty()) for (AlertEvent e : alertEventRepo.findAllById(eventIds)) events.put(e.getId(), e);
        for (Object[] n : logs) {
            Long eventId = n[0] == null ? null : ((Number) n[0]).longValue();
            AlertEvent e = eventId == null ? null : events.get(eventId);
            String target = (String) n[2], at = (String) n[1], subject = (String) n[3], mail = (String) n[4], hook = (String) n[5];
            if (failed(mail)) items.add(notifyRow("EMAIL", target, mail, at, subject, e, eventId));
            if (failed(hook)) items.add(notifyRow("WEBHOOK", target, hook, at, subject, e, eventId));
        }
        for (UserPushDelivery d : pushDeliveryRepo.findByStatusAndCreatedAtGreaterThanEqualOrderByIdDesc("FAILED", since)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("channel", "PUSH"); r.put("target", d.getDisplayName() != null ? d.getDisplayName() : d.getUsername());
            r.put("error", trim(d.getError() != null ? d.getError() : (d.getHttpStatus() != null ? "HTTP " + d.getHttpStatus() : "FAILED"), 160));
            r.put("at", d.getSentAt() != null ? d.getSentAt() : d.getCreatedAt()); r.put("subject", d.getTitle());
            r.put("alert_event_id", d.getAlertEventId()); r.put("domain", null); r.put("monitor_name", d.getMonitorName());
            r.put("team_id", d.getTeamId());
            items.add(r);
        }
        items.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("at"))).reversed());
        return items;
    }

    private static boolean failed(String status) { return status != null && status.toUpperCase().startsWith("FAILED"); }

    private static Map<String, Object> notifyRow(String channel, String target, String status, String at, String subject, AlertEvent e, Long eventId) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("channel", channel); r.put("target", target);
        String err = status == null ? "FAILED" : status.replaceFirst("(?i)^FAILED:?\\s*", "");
        r.put("error", trim(err.isBlank() ? "FAILED" : err, 160));
        r.put("at", at); r.put("subject", subject); r.put("alert_event_id", eventId);
        r.put("domain", e == null ? null : e.getDomain()); r.put("monitor_name", e == null ? null : e.getAlertType());
        r.put("team_id", e == null ? null : e.getTeamId());
        return r;
    }

    private static String trim(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max - 1) + "…"); }

    // ── 6) Sertifika sağlık bulguları ────────────────────────────────────────────────────────
    /**
     * Aktif envanterdeki her alan için {@link CertificateHealthService#evaluate} — FAIL satırlar bulgu ("expiry" hariç:
     * kendi kartı var). Süresi dolmamış zayıf-algoritma istisnası "signature"/"keySize" bulgularını SUSTURUR (bilinçli
     * kabul edilmiş risk; süresi dolunca bulgu yeniden görünür — kaldırılan istisna kartının işlevi buraya taşındı).
     */
    private List<Map<String, Object>> health(Instant now, List<LatestCheck> latestRows) {
        Map<String, LatestCheck> latest = new HashMap<>();
        for (LatestCheck lc : latestRows) if (lc.getDomain() != null) latest.put(lc.getDomain(), lc);
        String today = now.atZone(IST).toLocalDate().toString();
        Set<String> silenced = new HashSet<>();
        for (WeakAlgorithmException ex : exceptionRepo.findAll())
            if (ex.getDomain() != null && (ex.getUntil() == null || ex.getUntil().compareTo(today) >= 0)) silenced.add(ex.getDomain());
        ThresholdResolution thRes = healthService.thresholdResolution();   // tier bazlı (2026-09-20)
        List<Map<String, Object>> items = new ArrayList<>();
        for (CertificateInventory inv : inventoryRepo.findByActiveTrueOrderByDomainAsc()) {
            LatestCheck lc = latest.get(inv.getDomain());
            if (lc == null) continue;
            List<Map<String, Object>> findings = new ArrayList<>();
            boolean critical = false;
            int[] th = CertificateHealthService.thresholdDays(thRes, inv.getTier());
            for (CertificateHealthService.HealthRow row : healthService.evaluate(lc, inv, false, th[0], th[1]).rows()) {
                if (row.status() != CertificateHealthRules.Status.FAIL || "expiry".equals(row.key())) continue;
                if (silenced.contains(inv.getDomain()) && ("signature".equals(row.key()) || "keySize".equals(row.key()))) continue;
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("key", row.key()); f.put("value_key", row.valueKey()); f.put("value_args", row.valueArgs());
                findings.add(f);
                if (HEALTH_CRITICAL_KEYS.contains(row.key())) critical = true;
            }
            if (findings.isEmpty()) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("domain", inv.getDomain()); r.put("team_id", inv.getTeamId());
            r.put("findings", findings); r.put("critical", critical); r.put("silenced", silenced.contains(inv.getDomain()));
            items.add(r);
        }
        items.sort(Comparator.<Map<String, Object>>comparingInt(m -> Boolean.TRUE.equals(m.get("critical")) ? 0 : 1)
                .thenComparingInt(m -> -((List<?>) m.get("findings")).size())
                .thenComparing(m -> String.valueOf(m.get("domain"))));
        return items;
    }

    // ── 7) Susturulmuş ve bakımda (2026-09-23) ──────────────────────────────────────────────
    // Diğer kartlar bir sorun OLDUĞUNDA uyarır; bu kart sistemin BİLEREK sustuğu yerleri gösterir —
    // unutulmuş bir duraklatma, haftalarca kimse fark etmeden izlemenin kapalı kalması demektir.

    /**
     * Duraklatılmış izlemeler — en uzun süredir duraklatılan üstte. "Ne zamandır": değişiklik geçmişinde
     * {@code active} alanının son değiştiği an ({@code paused_since_exact=true}); geçmiş yoksa (eski kayıt)
     * izlemenin son güncellenmesi (yaklaşık); o da yoksa bilinmiyor (null, listenin sonunda).
     * Envanter-türevi öksüz DNS/Port satırı sayılmaz (bayat kartıyla aynı kural: liste uçları da göstermez).
     */
    private List<Map<String, Object>> paused(Instant now, Map<String, MonitorSchedule> monitors, Set<String> activeDomains) {
        List<MonitorSchedule> list = new ArrayList<>();
        for (MonitorSchedule m : monitors.values()) {
            if (Boolean.TRUE.equals(m.getActive())) continue;
            if (!m.scheduleStandalone() && !activeDomains.contains(String.valueOf(hostOf(m.scheduleTarget())))) continue;
            list.add(m);
        }
        if (list.isEmpty()) return List.of();
        Map<String, String> changed = new HashMap<>();
        try {
            Set<Long> ids = new HashSet<>();
            for (MonitorSchedule m : list) ids.add(m.getId());
            for (Object[] r : changeLogRepo.lastActiveChange(ids))
                if (r[2] != null) changed.put(key((String) r[0], ((Number) r[1]).longValue()), (String) r[2]);
        } catch (Exception e) { log.debug("today/monitors duraklatma geçmişi okunamadı: {}", e.toString()); }
        List<Map<String, Object>> items = new ArrayList<>();
        for (MonitorSchedule m : list) {
            String exact = changed.get(key(m.scheduleType(), m.getId()));
            Instant at = parse(exact != null ? exact : m.getUpdatedAt());
            Map<String, Object> row = row(m);
            row.put("kind", "PAUSED");
            row.put("paused_since", at == null ? null : ISO.format(at));
            row.put("paused_days", at == null ? null : Math.max(0, Duration.between(at, now).toDays()));
            row.put("paused_since_exact", exact != null);
            items.add(row);
        }
        items.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("paused_since"), Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(m -> String.valueOf(m.get("name"))));
        return items;
    }

    /**
     * Şu an süren ya da {@link #MAINT_SOON_HOURS} saat içinde başlayacak bakım pencereleri — süren üstte.
     * Occurrence kuralı {@link MaintenanceService}'ten (DST-güvenli; sayfa ve alarm bastırma ile aynı hesap).
     * {@code public}: bakım sayfasıyla AYNI görünürlük — tüm-monitör ve takımsız pencere herkesin alarmını
     * bastırabildiği için herkese görünür ("alarm neden gelmiyor" sorusu cevapsız kalmasın).
     */
    private List<Map<String, Object>> maintenance(Instant now) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (MaintenanceWindow w : maintenanceRepo.findByActiveTrue()) {
            Instant end = maintenanceService.activeEndAt(w, now);
            String next = end == null ? maintenanceService.nextOccurrence(w, now) : null;
            Instant nextAt = parse(next);
            if (end == null && (nextAt == null || nextAt.isAfter(now.plus(Duration.ofHours(MAINT_SOON_HOURS))))) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", end != null ? "MAINT_ACTIVE" : "MAINT_SOON");
            r.put("window_id", w.getId()); r.put("name", w.getName());
            r.put("until", end == null ? null : ISO.format(end));
            r.put("next_start", next);
            r.put("duration_min", w.getDurationMinutes());
            r.put("recurrence", w.getRecurrence() == null ? "NONE" : w.getRecurrence());
            r.put("target_count", maintenanceService.targetCount(w));
            r.put("team_id", w.getTeamId()); r.put("domain", null);
            r.put("public", Boolean.TRUE.equals(w.getAllMonitors()) || w.getTeamId() == null);
            items.add(r);
        }
        items.sort(Comparator.comparingInt((Map<String, Object> m) -> "MAINT_ACTIVE".equals(m.get("kind")) ? 0 : 1)
                .thenComparing(m -> String.valueOf(m.get("MAINT_ACTIVE".equals(m.get("kind")) ? "until" : "next_start"))));
        return items;
    }

    /**
     * {@link #EXCEPTION_SOON_DAYS} gün içinde süresi dolacak zayıf-algoritma istisnaları — dolunca sağlık
     * bulgusu geri gelir; takım önceden yenilemeye ya da sertifikayı değiştirmeye karar verebilsin.
     * Süresiz istisna ({@code until} boş) dolmaz → listelenmez. Takım envanterden.
     */
    private List<Map<String, Object>> exceptions(Instant now) {
        LocalDate today = now.atZone(IST).toLocalDate(), limit = today.plusDays(EXCEPTION_SOON_DAYS);
        Map<String, Long> domainTeam = new HashMap<>();
        for (CertificateInventory i : inventoryRepo.findByActiveTrueOrderByDomainAsc())
            if (i.getDomain() != null) domainTeam.put(i.getDomain(), i.getTeamId());
        List<Map<String, Object>> items = new ArrayList<>();
        for (WeakAlgorithmException ex : exceptionRepo.findAll()) {
            if (ex.getDomain() == null || ex.getUntil() == null || ex.getUntil().length() < 10) continue;
            LocalDate until;
            try { until = LocalDate.parse(ex.getUntil().substring(0, 10)); } catch (Exception e) { continue; }
            if (until.isBefore(today) || until.isAfter(limit)) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", "EXCEPTION"); r.put("domain", ex.getDomain()); r.put("until", until.toString());
            r.put("days_left", ChronoUnit.DAYS.between(today, until));
            r.put("reason", trim(ex.getReason(), 160)); r.put("team_id", domainTeam.get(ex.getDomain()));
            items.add(r);
        }
        items.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("until")).thenComparing(m -> (String) m.get("domain")));
        return items;
    }

    // ── 8) Son 24 saat şeridi (2026-09-23, "dünden bugüne") ─────────────────────────────────
    /** Pencerede AÇILAN alarmlar (sonradan çözülmüş olsa da) — kimlik + görünürlük alanları. */
    private List<Map<String, Object>> openedSince(Instant now) {
        String since = ISO.format(now.minus(Duration.ofHours(RECENT_WINDOW_HOURS)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertEvent e : alertEventRepo.findByCreatedAtGreaterThanEqualOrderByCreatedAtDesc(since)) out.add(alertIdent(e));
        return out;
    }

    /** Pencerede ÇÖZÜLEN alarmlar. */
    private List<Map<String, Object>> resolvedSince(Instant now) {
        String since = ISO.format(now.minus(Duration.ofHours(RECENT_WINDOW_HOURS)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertEvent e : alertEventRepo.findByResolvedAtGreaterThanEqual(since))
            if (Boolean.TRUE.equals(e.getResolved())) out.add(alertIdent(e));
        return out;
    }

    private static Map<String, Object> alertIdent(AlertEvent e) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", e.getId()); r.put("team_id", e.getTeamId()); r.put("domain", e.getDomain()); r.put("level", e.getAlertLevel());
        return r;
    }

    /**
     * Pencerede sertifikası YENİLENEN alanlar: sabitlenmiş parmak izinin değiştiği an
     * ({@code fingerprintChangedAt}; ilk sabitleme bir yenileme değildir ve bu alanı yazmaz).
     */
    private List<Map<String, Object>> renewedSince(Instant now, List<LatestCheck> latest) {
        Instant since = now.minus(Duration.ofHours(RECENT_WINDOW_HOURS));
        List<Map<String, Object>> out = new ArrayList<>();
        for (LatestCheck lc : latest) {
            Instant at = parse(lc.getFingerprintChangedAt());
            if (lc.getDomain() == null || at == null || at.isBefore(since) || at.isAfter(now)) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("domain", lc.getDomain()); r.put("team_id", null); r.put("at", ISO.format(at));
            out.add(r);
        }
        return out;
    }

    // ── 4) Alan adı kaydı dolan ──────────────────────────────────────────────────────────────
    private List<Map<String, Object>> domains(Map<String, MonitorSchedule> monitors, int[] expired) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (DomainCheck c : domainCheckRepo.findLatestPerMonitor()) {
            if (c.getMonitorId() == null || c.getDaysRemaining() == null || c.getDaysRemaining() > DOMAIN_DAYS) continue;
            MonitorSchedule m = monitors.get(key("DOMAIN", c.getMonitorId()));
            if (m == null || !Boolean.TRUE.equals(m.getActive())) continue;
            if (c.getDaysRemaining() < 0) expired[0]++;
            Map<String, Object> row = row(m);
            row.put("days", c.getDaysRemaining()); row.put("expiry_date", c.getExpiryDate()); row.put("registrar", c.getRegistrar());
            items.add(row);
        }
        items.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("days")));
        return items;
    }
}
