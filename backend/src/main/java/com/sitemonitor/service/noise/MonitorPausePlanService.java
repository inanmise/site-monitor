package com.sitemonitor.service.noise;

import com.sitemonitor.controller.MonitoringController;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.MonitorPausePlan;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DbQueryMonitorRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.KeywordMonitorRepository;
import com.sitemonitor.repository.MonitorChangeLogRepository;
import com.sitemonitor.repository.MonitorPausePlanRepository;
import com.sitemonitor.repository.PageMonitorRepository;
import com.sitemonitor.repository.PageSpeedMonitorRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.repository.ScriptedMonitorRepository;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Süreli duraklatma ve otomatik devam (İ2 §7, 2026-12-03; kullanıcı eylemi — ayar yok).
 *
 * <p>İzleme başına tek plan ({@code monitor_pause_plans}, benzersiz tür × kimlik). Duraklatma ve devam her zaman TEKİL
 * güncelleme ucundan ({@code MonitoringController.update<Tür>}, gövde yalnız {@code active}) geçer — yetki, değişiklik
 * geçmişi, {@code MONITOR_UPDATE} denetimi, alarm kapatma ve türe özgü kancalar (nabız yeniden kurulumu, sorgu planı …)
 * elle yapılan duraklatma / devam ile BİREBİR aynıdır.
 *
 * <ul>
 *   <li><b>Otomatik devam:</b> dakikalık iş, kümede tek pod ({@code scheduler_lock} {@value #LOCK}); vadesi geçmiş PLANNED
 *       satırı koşullu UPDATE ile sahiplenir (PLANNED → RESUMING, deneme + 1), izlemeyi açar, satırı siler. Pod'lar
 *       kapalıyken kaçırılan devam sonraki turda yapılır (vade geçmiş satır hâlâ PLANNED).</li>
 *   <li><b>Geçersiz plan (devam YOK, satır silinir):</b> izleme silinmiş, zaten açık, ya da plan kurulduktan SONRA elle
 *       sürdürülmüş (değişiklik geçmişinde {@code active} kapalı → açık satırı) — sonradan süresiz duraklatılan izleme plan
 *       saatinde kendiliğinden açılmaz.</li>
 *   <li><b>Yarıda kalan:</b> {@value #STALE_MINUTES} dakikadan eski RESUMING yeniden sahiplenilir; işlem idempotent (izleme
 *       zaten açıksa satır silinir).</li>
 *   <li><b>Hata:</b> devam ucu reddederse plan PLANNED'a döner ({@code last_error}); {@value #MAX_ATTEMPTS} denemeden sonra
 *       FAILED — kartta "otomatik devam başarısız" görünür, kullanıcı elle açar ya da planı kaldırır.</li>
 * </ul>
 */
@Slf4j
@Service
public class MonitorPausePlanService {

    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "monitor-auto-resume";
    /** Süreli duraklatmanın desteklendiği türler (izleme sayfası anahtarları). */
    public static final List<String> TYPES = List.of("http", "keyword", "page", "pagespeed", "ping", "port", "dns",
            "domain", "scripted", "dbquery", "heartbeat");
    public static final String STATE_PLANNED = "PLANNED";
    public static final String STATE_RESUMING = "RESUMING";
    public static final String STATE_FAILED = "FAILED";
    static final int STALE_MINUTES = 10;
    static final int MAX_ATTEMPTS = 10;
    static final int BATCH = 100;
    /** Devam anı sınırları: en erken 1 dakika sonra, en geç 90 gün sonra. */
    public static final long MIN_AHEAD_SECONDS = 60;
    public static final long MAX_AHEAD_DAYS = 90;
    public static final int REASON_MAX = 500;
    /** Otomatik devamın aktör adı (değişiklik geçmişi / denetim). */
    static final String RESUME_ACTOR = "SiteMonitor (süreli duraklatma)";

    static final String SQL_DUE = "SELECT id, monitor_type, monitor_id, created_at, state, claimed_at FROM monitor_pause_plans "
            + "WHERE (state = 'PLANNED' AND resume_at <= ?) OR (state = 'RESUMING' AND claimed_at < ?) "
            + "ORDER BY resume_at, id LIMIT " + BATCH;
    static final String SQL_CLAIM = "UPDATE monitor_pause_plans SET state = 'RESUMING', claimed_at = ?, claimed_by = ?, "
            + "attempts = COALESCE(attempts, 0) + 1 WHERE id = ? AND state = ? AND COALESCE(claimed_at, '') = ?";
    static final String SQL_DELETE_OWN = "DELETE FROM monitor_pause_plans WHERE id = ? AND state = 'RESUMING' AND claimed_at = ?";
    static final String SQL_RELEASE = "UPDATE monitor_pause_plans SET state = CASE WHEN COALESCE(attempts, 0) >= ? "
            + "THEN 'FAILED' ELSE 'PLANNED' END, claimed_at = NULL, claimed_by = NULL, last_error = ? "
            + "WHERE id = ? AND state = 'RESUMING' AND claimed_at = ?";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final MonitorPausePlanRepository plans;
    private final MonitorChangeLogRepository changeLog;
    private final ObjectProvider<SchedulerService> scheduler;
    private final ObjectProvider<MonitoringController> monitoring;
    private final JdbcTemplate jdbc;

    @Autowired(required = false) HttpMonitorRepository httpRepo;
    @Autowired(required = false) KeywordMonitorRepository keywordRepo;
    @Autowired(required = false) PageMonitorRepository pageRepo;
    @Autowired(required = false) PageSpeedMonitorRepository pageSpeedRepo;
    @Autowired(required = false) PingMonitorRepository pingRepo;
    @Autowired(required = false) PortMonitorRepository portRepo;
    @Autowired(required = false) DnsMonitorRepository dnsRepo;
    @Autowired(required = false) DomainMonitorRepository domainRepo;
    @Autowired(required = false) ScriptedMonitorRepository scriptedRepo;
    @Autowired(required = false) DbQueryMonitorRepository dbQueryRepo;
    @Autowired(required = false) HeartbeatMonitorRepository heartbeatRepo;
    @Autowired(required = false) CertificateInventoryRepository inventoryRepo;

    @Value("${site.monitor.monitor-pause.resume-tick-ms:60000}")
    private long tickMs = 60_000L;

    /** Saat (testlerde ilerletilir). */
    Supplier<Instant> clock = Instant::now;

    public MonitorPausePlanService(MonitorPausePlanRepository plans, MonitorChangeLogRepository changeLog,
                                   ObjectProvider<SchedulerService> scheduler, ObjectProvider<MonitoringController> monitoring,
                                   DataSource dataSource) {
        this.plans = plans;
        this.changeLog = changeLog;
        this.scheduler = scheduler;
        this.monitoring = monitoring;
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(15);
    }

    // ── İzleme okuma ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Planın baktığı izleme: ad (kart / denetim), ETKİN takım (envanter türevi Port / DNS'te envanterinki), açık mı. */
    public record Target(String type, Long id, String name, Long teamId, boolean active) {}

    public static boolean supported(String type) {
        return type != null && TYPES.contains(type);
    }

    /** Türün izlemesini okur; tür desteklenmiyorsa ya da izleme yoksa boş. */
    public Optional<Target> read(String type, Long id) {
        if (!supported(type) || id == null) return Optional.empty();
        return switch (type) {
            case "http" -> httpRepo == null ? Optional.empty() : httpRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())));
            case "keyword" -> keywordRepo == null ? Optional.empty() : keywordRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())));
            case "page" -> pageRepo == null ? Optional.empty() : pageRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())));
            case "pagespeed" -> pageSpeedRepo == null ? Optional.empty() : pageSpeedRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())));
            case "ping" -> pingRepo == null ? Optional.empty() : pingRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getHost()), m.getTeamId(), on(m.getActive())));
            case "port" -> portRepo == null ? Optional.empty() : portRepo.findById(id)
                    .map(m -> new Target(type, m.getId(),
                            nameOr(m.getName(), m.getHost() + (m.getPort() == null ? "" : ":" + m.getPort())),
                            effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()), on(m.getActive())));
            case "dns" -> dnsRepo == null ? Optional.empty() : dnsRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getDomain()),
                            effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()), on(m.getActive())));
            case "domain" -> domainRepo == null ? Optional.empty() : domainRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), nameOr(m.getName(), m.getDomain()), m.getTeamId(), on(m.getActive())));
            case "scripted" -> scriptedRepo == null ? Optional.empty() : scriptedRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())));
            case "dbquery" -> dbQueryRepo == null ? Optional.empty() : dbQueryRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())));
            case "heartbeat" -> heartbeatRepo == null ? Optional.empty() : heartbeatRepo.findById(id)
                    .map(m -> new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())));
            default -> Optional.empty();
        };
    }

    /**
     * Bir türün birden çok izlemesi tek {@code findAllById} ile (planlar listesi; satır başına sorgu yok — Port / DNS'te envanter
     * türevi satırın etkin takımı için ayrıca envanter okunur).
     */
    public Map<Long, Target> readAll(String type, java.util.Collection<Long> ids) {
        Map<Long, Target> out = new java.util.HashMap<>();
        if (!supported(type) || ids == null || ids.isEmpty()) return out;
        List<Long> list = List.copyOf(ids);
        switch (type) {
            case "http" -> { if (httpRepo != null) httpRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())))); }
            case "keyword" -> { if (keywordRepo != null) keywordRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())))); }
            case "page" -> { if (pageRepo != null) pageRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())))); }
            case "pagespeed" -> { if (pageSpeedRepo != null) pageSpeedRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getUrl()), m.getTeamId(), on(m.getActive())))); }
            case "ping" -> { if (pingRepo != null) pingRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getHost()), m.getTeamId(), on(m.getActive())))); }
            case "port" -> { if (portRepo != null) portRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getHost() + (m.getPort() == null ? "" : ":" + m.getPort())),
                            effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()), on(m.getActive())))); }
            case "dns" -> { if (dnsRepo != null) dnsRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getDomain()),
                            effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()), on(m.getActive())))); }
            case "domain" -> { if (domainRepo != null) domainRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), nameOr(m.getName(), m.getDomain()), m.getTeamId(), on(m.getActive())))); }
            case "scripted" -> { if (scriptedRepo != null) scriptedRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())))); }
            case "dbquery" -> { if (dbQueryRepo != null) dbQueryRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())))); }
            case "heartbeat" -> { if (heartbeatRepo != null) heartbeatRepo.findAllById(list).forEach(m -> out.put(m.getId(),
                    new Target(type, m.getId(), m.getName(), m.getTeamId(), on(m.getActive())))); }
            default -> { }
        }
        return out;
    }

    /** {@code MonitoringController.effectiveTeamFrom} kuralı birebir: bağımsız satır ya da alan adı yok → saklanan takım. */
    private Long effectiveTeam(String domain, Boolean standalone, Long stored) {
        if (Boolean.TRUE.equals(standalone) || domain == null || inventoryRepo == null) return stored;
        CertificateInventory inv = inventoryRepo.findByDomain(domain).orElse(null);
        Long invTeam = inv == null ? null : inv.getTeamId();
        return invTeam != null ? invTeam : stored;
    }

    private static boolean on(Boolean active) {
        return !Boolean.FALSE.equals(active);
    }

    private static String nameOr(String name, String fallback) {
        return name == null || name.isBlank() ? fallback : name;
    }

    // ── Plan kur / kaldır / oku ───────────────────────────────────────────────────────────────────────────────────

    /**
     * Planı yazar (varsa ESKİSİNİN YERİNE: yeni vade, deneme 0, durum PLANNED). İzlemeyi duraklatmak çağıranın işidir (önce
     * duraklat, sonra plan) — plan kurulma anı {@code created_at}, "sonradan elle sürdürüldü mü" sorusunun başlangıcıdır.
     */
    public MonitorPausePlan upsert(String type, Long id, Instant resumeAt, String reason, String pausedBy, String pausedByUsername) {
        String nowIso = ISO.format(clock.get());
        for (int attempt = 0; attempt < 2; attempt++) {
            MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId(type, id).orElseGet(MonitorPausePlan::new);
            p.setMonitorType(type);
            p.setMonitorId(id);
            p.setResumeAt(ISO.format(resumeAt));
            p.setReason(reason);
            p.setPausedBy(pausedBy);
            p.setPausedByUsername(pausedByUsername);
            p.setCreatedAt(nowIso);
            p.setState(STATE_PLANNED);
            p.setClaimedAt(null);
            p.setClaimedBy(null);
            p.setAttempts(0);
            p.setLastError(null);
            try {
                return plans.saveAndFlush(p);
            } catch (DataIntegrityViolationException race) {
                // aynı izlemeye eşzamanlı ikinci plan: kazananın satırını okuyup üzerine yaz (son yazan kazanır)
                if (attempt == 1) throw race;
            }
        }
        throw new IllegalStateException("unreachable");
    }

    /** Planı kaldırır (izleme duraklatılmış kalır). Silinen satır varsa {@code true}. */
    public boolean cancel(String type, Long id) {
        return plans.deletePlan(type, id) > 0;
    }

    public Optional<MonitorPausePlan> find(String type, Long id) {
        return plans.findByMonitorTypeAndMonitorId(type, id);
    }

    public List<MonitorPausePlan> forType(String type) {
        return plans.findForType(type);
    }

    // ── Otomatik devam ────────────────────────────────────────────────────────────────────────────────────────────

    /** Tur sonucu (testler + günlük). */
    public record Result(int resumed, int voided, int failed, int retried) {}

    @Scheduled(initialDelayString = "${site.monitor.monitor-pause.resume-initial-delay-ms:120000}",
            fixedDelayString = "${site.monitor.monitor-pause.resume-tick-ms:60000}")
    public void scheduledRun() {
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> {
            try {
                s.callWithSchedulerLock(LOCK, () -> runOnce(clock.get()));
            } catch (RuntimeException e) {
                log.warn("Süreli duraklatma otomatik devam turu başarısız (sonraki turda yeniden): {}", e.toString());
            }
        };
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(30_000L, tickMs), body))) body.run();
    }

    /** Bir tur: vadesi geçmiş (ya da yarıda kalmış) planları sahiplenip işler. */
    public Result runOnce(Instant now) {
        String nowIso = ISO.format(now);
        String staleCut = ISO.format(now.minus(Duration.ofMinutes(STALE_MINUTES)));
        List<Map<String, Object>> due = jdbc.queryForList(SQL_DUE, nowIso, staleCut);
        int resumed = 0, voided = 0, failed = 0, retried = 0;
        SchedulerService s = scheduler.getIfAvailable();
        for (Map<String, Object> row : due) {
            if (s != null && s.sideJobsStopping()) break;
            Long planId = ((Number) row.get("id")).longValue();
            String type = str(row.get("monitor_type"));
            Long monitorId = ((Number) row.get("monitor_id")).longValue();
            String createdAt = str(row.get("created_at"));
            String seenState = str(row.get("state"));
            String seenClaim = Objects.toString(row.get("claimed_at"), "");
            String claimAt = ISO.format(now);
            if (jdbc.update(SQL_CLAIM, claimAt, SchedulerService.instanceId(), planId, seenState, seenClaim) != 1) continue;
            switch (resumeOne(planId, type, monitorId, createdAt, claimAt)) {
                case RESUMED -> resumed++;
                case VOIDED -> voided++;
                case FAILED -> failed++;
                case RETRY -> retried++;
            }
        }
        if (resumed + voided + failed > 0) {
            log.info("Süreli duraklatma: {} izleme otomatik devam etti, {} plan geçersiz sayıldı, {} plan başarısız",
                    resumed, voided, failed);
        }
        return new Result(resumed, voided, failed, retried);
    }

    enum Outcome { RESUMED, VOIDED, FAILED, RETRY }

    Outcome resumeOne(Long planId, String type, Long monitorId, String createdAt, String claimAt) {
        String error;
        try {
            Optional<Target> target = read(type, monitorId);
            if (target.isEmpty()) return voidPlan(planId, claimAt, type, monitorId, "izleme silinmiş");
            if (target.get().active()) return voidPlan(planId, claimAt, type, monitorId, "izleme zaten açık");
            String kind = historyKind(type);
            if (kind != null && createdAt != null
                    && changeLog.existsActiveChangeSince(kind, monitorId, createdAt, MonitorChangeLogRepository.ACTIVE_RESUMED)) {
                return voidPlan(planId, claimAt, type, monitorId, "plan kurulduktan sonra elle sürdürülmüş");
            }
            MonitoringController mc = monitoring.getIfAvailable();
            if (mc == null) {
                error = "güncelleme ucu kullanılamıyor";
            } else {
                ResponseEntity<Map<String, Object>> res = update(mc, type, monitorId, Map.of("active", Boolean.TRUE),
                        new SystemHttpSession(RESUME_ACTOR));
                int st = res == null ? 500 : res.getStatusCode().value();
                if (st >= 200 && st < 300) {
                    jdbc.update(SQL_DELETE_OWN, planId, claimAt);
                    log.info("Süreli duraklatma bitti: {} #{} otomatik olarak yeniden izlemeye alındı", type, monitorId);
                    return Outcome.RESUMED;
                }
                if (st == 404) return voidPlan(planId, claimAt, type, monitorId, "izleme silinmiş");
                error = "HTTP " + st + errorText(res);
            }
        } catch (RuntimeException e) {
            error = e.getClass().getSimpleName();
        }
        String fitted = error.length() > 255 ? error.substring(0, 254) + "…" : error;
        int n = jdbc.update(SQL_RELEASE, MAX_ATTEMPTS, fitted, planId, claimAt);
        if (n == 1) {
            Integer attempts = jdbc.query("SELECT attempts FROM monitor_pause_plans WHERE id = ?",
                    rs -> rs.next() ? rs.getInt(1) : null, planId);
            if (attempts != null && attempts >= MAX_ATTEMPTS) {
                log.warn("Süreli duraklatma: {} #{} {} denemede otomatik devam ettirilemedi — plan BAŞARISIZ, elle açılmalı: {}",
                        type, monitorId, attempts, fitted);
                return Outcome.FAILED;
            }
        }
        log.warn("Süreli duraklatma: {} #{} otomatik devam ettirilemedi (sonraki turda yeniden): {}", type, monitorId, fitted);
        return Outcome.RETRY;
    }

    private Outcome voidPlan(Long planId, String claimAt, String type, Long monitorId, String why) {
        jdbc.update(SQL_DELETE_OWN, planId, claimAt);
        log.info("Süreli duraklatma planı geçersiz ({} #{}): {} — devam ettirilmedi", type, monitorId, why);
        return Outcome.VOIDED;
    }

    /** Türün değişiklik geçmişi anahtarı ({@code MonitorHistoryService}). */
    static String historyKind(String type) {
        return switch (type) {
            case "http" -> MonitorHistoryService.HTTP;
            case "keyword" -> MonitorHistoryService.KEYWORD;
            case "page" -> MonitorHistoryService.PAGE;
            case "pagespeed" -> MonitorHistoryService.PAGESPEED;
            case "ping" -> MonitorHistoryService.PING;
            case "port" -> MonitorHistoryService.PORT;
            case "dns" -> MonitorHistoryService.DNS;
            case "domain" -> MonitorHistoryService.DOMAIN;
            case "scripted" -> MonitorHistoryService.SCRIPTED;
            case "dbquery" -> MonitorHistoryService.DBQUERY;
            case "heartbeat" -> MonitorHistoryService.HEARTBEAT;
            default -> null;
        };
    }

    /** Türün TEKİL güncelleme ucu. Duraklatma (denetleyici) ve devam (iş) aynı yolu kullanır. */
    public static ResponseEntity<Map<String, Object>> update(MonitoringController mc, String type, Long id,
                                                             Map<String, Object> body, HttpSession session) {
        return switch (type) {
            case "http" -> mc.updateHttp(id, body, session);
            case "keyword" -> mc.updateKeyword(id, body, session);
            case "page" -> mc.updatePage(id, body, session);
            case "pagespeed" -> mc.updatePageSpeed(id, body, session);
            case "ping" -> mc.updatePing(id, body, session);
            case "port" -> mc.updatePort(id, body, session);
            case "dns" -> mc.updateDns(id, body, session);
            case "domain" -> mc.updateDomain(id, body, session);
            case "scripted" -> mc.updateScripted(id, body, session);
            case "dbquery" -> mc.updateDbQuery(id, body, session);
            case "heartbeat" -> mc.updateHeartbeat(id, body, session);
            default -> throw new IllegalArgumentException(type);
        };
    }

    private static String errorText(ResponseEntity<Map<String, Object>> res) {
        Object e = res == null || res.getBody() == null ? null : res.getBody().get("error");
        return e == null ? "" : " — " + e;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    /** UTC ISO saniye biçimi (planların ve değişiklik geçmişinin ortak biçimi). */
    public static String iso(Instant t) {
        return ISO.format(t);
    }
}
