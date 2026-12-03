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
 *       FAILED — kartta "otomatik devam başarısız" ve nedeni görünür, günlüğe WARN düşer; kullanıcı elle açar ya da planı
 *       kaldırır.</li>
 *   <li><b>Elle sürdürme (inceleme 2026-12-03, ORTA-7):</b> izleme herhangi bir yoldan açılınca (tekil düzenleme, toplu
 *       düzenleme, geçmişten geri alma) {@link MonitorHistoryService} planı HEMEN siler; liste kart rozetini plan kurulduktan
 *       sonra elle sürdürülen izleme için göstermez. Saatlik temizlik silinmiş / açık izlemenin PLANNED ya da FAILED planını
 *       siler (RESUMING'e dokunmaz).</li>
 *   <li><b>Plan yenileme:</b> var olan satır koşullu UPDATE ile yenilenir; o an işlenen (taze RESUMING) satırın üzerine
 *       yazılmaz ({@link PlanBusyException} → 409).</li>
 *   <li><b>Yetki:</b> devam iç sistem yoludur ({@link SystemHttpSession#GRANTS}) — yetki matrisindeki ADMIN satırına bağlı
 *       değildir; değişiklik geçmişi ve {@code MONITOR_UPDATE} denetimi yine yazılır.</li>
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
    /**
     * Başarısız devamın neden KODLARI (kalıcı; {@code last_error} sütununa yalnız bunlardan biri yazılır, kart TR / EN cümleye
     * çevirir — hata sözleşmesi: ham teknik metin istemciye gitmez). İstisna sınıfı / HTTP ayrıntısı yalnız günlüğe yazılır.
     */
    public static final String ERR_PERMISSION = "PERMISSION";
    public static final String ERR_VALIDATION = "VALIDATION";
    public static final String ERR_CONFLICT = "CONFLICT";
    public static final String ERR_UNAVAILABLE = "UNAVAILABLE";
    public static final String ERR_INTERNAL = "INTERNAL";
    public static final List<String> ERROR_CODES = List.of(ERR_PERMISSION, ERR_VALIDATION, ERR_CONFLICT, ERR_UNAVAILABLE,
            ERR_INTERNAL);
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
    static final String SQL_HAS_DUE = "SELECT id FROM monitor_pause_plans WHERE (state = 'PLANNED' AND resume_at <= ?) "
            + "OR (state = 'RESUMING' AND claimed_at < ?) LIMIT 1";
    static final String SQL_HAS_PRUNABLE = "SELECT id FROM monitor_pause_plans WHERE state <> 'RESUMING' LIMIT 1";
    static final String SQL_PRUNE_ROWS = "SELECT id, monitor_type, monitor_id, state FROM monitor_pause_plans "
            + "WHERE state <> 'RESUMING' ORDER BY id LIMIT " + 2000;
    static final String SQL_PRUNE_DELETE = "DELETE FROM monitor_pause_plans WHERE id = ? AND state = ?";
    /** Var olan planı yeniler — o an işlenen (taze RESUMING) satırın üzerine YAZMAZ (inceleme 2026-12-03, DÜŞÜK-1). */
    static final String SQL_REPLACE = "UPDATE monitor_pause_plans SET resume_at = ?, reason = ?, paused_by = ?, "
            + "paused_by_username = ?, created_at = ?, state = 'PLANNED', claimed_at = NULL, claimed_by = NULL, attempts = 0, "
            + "last_error = NULL WHERE id = ? AND (state <> 'RESUMING' OR claimed_at < ?)";
    /** Saatlik temizlik aralığı (silinmiş / açık izlemenin planı). */
    static final long PRUNE_EVERY_MS = 3_600_000L;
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
    /** Son saatlik temizlik (pod belleği; kaçırılırsa bir sonraki turda yapılır). */
    private volatile long lastPruneMs = Long.MIN_VALUE;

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
            case "port" -> { if (portRepo != null) {
                    var rows = portRepo.findAllById(list);
                    Map<String, Long> inv = inventoryTeams(rows.stream().filter(m -> !Boolean.TRUE.equals(m.getStandalone()))
                            .map(m -> m.getHost()).toList());
                    rows.forEach(m -> out.put(m.getId(), new Target(type, m.getId(),
                            nameOr(m.getName(), m.getHost() + (m.getPort() == null ? "" : ":" + m.getPort())),
                            effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId(), inv), on(m.getActive()))));
                } }
            case "dns" -> { if (dnsRepo != null) {
                    var rows = dnsRepo.findAllById(list);
                    Map<String, Long> inv = inventoryTeams(rows.stream().filter(m -> !Boolean.TRUE.equals(m.getStandalone()))
                            .map(m -> m.getDomain()).toList());
                    rows.forEach(m -> out.put(m.getId(), new Target(type, m.getId(), nameOr(m.getName(), m.getDomain()),
                            effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId(), inv), on(m.getActive()))));
                } }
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

    /** Toplu okuma için aynı kural: envanter takımları tek {@code findByDomainIn} ile önceden okunur (satır başına sorgu yok). */
    private static Long effectiveTeam(String domain, Boolean standalone, Long stored, Map<String, Long> inventoryTeams) {
        if (Boolean.TRUE.equals(standalone) || domain == null) return stored;
        Long invTeam = inventoryTeams.get(domain);
        return invTeam != null ? invTeam : stored;
    }

    /** Alan adı → envanter takımı (inceleme 2026-12-03, DÜŞÜK-3: Port / DNS listesinde N+1 yerine tek sorgu). */
    private Map<String, Long> inventoryTeams(java.util.Collection<String> domains) {
        Map<String, Long> out = new java.util.HashMap<>();
        if (inventoryRepo == null || domains == null) return out;
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        for (String d : domains) if (d != null) keys.add(d);
        if (keys.isEmpty()) return out;
        for (CertificateInventory inv : inventoryRepo.findByDomainIn(keys)) {
            if (inv.getDomain() != null && inv.getTeamId() != null) out.putIfAbsent(inv.getDomain(), inv.getTeamId());
        }
        return out;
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
     *
     * <p>Var olan satır KOŞULLU güncellenir ({@link #SQL_REPLACE}): otomatik devam işinin o an işlediği (taze RESUMING) satırın
     * üzerine yazılmaz — {@link PlanBusyException}. Satır arada silinmişse yeni satır eklenir; eşzamanlı iki ekleme benzersiz
     * dizinde çakışırsa kazananın satırı yeniden okunur (en çok 3 deneme).
     */
    public MonitorPausePlan upsert(String type, Long id, Instant resumeAt, String reason, String pausedBy, String pausedByUsername) {
        Instant now = clock.get();
        String nowIso = ISO.format(now);
        String staleCut = ISO.format(now.minus(Duration.ofMinutes(STALE_MINUTES)));
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<MonitorPausePlan> existing = plans.findByMonitorTypeAndMonitorId(type, id);
            if (existing.isPresent()) {
                MonitorPausePlan p = existing.get();
                if (resumingNow(p, now)) throw new PlanBusyException();
                int n = jdbc.update(SQL_REPLACE, ISO.format(resumeAt), reason, pausedBy, pausedByUsername, nowIso,
                        p.getId(), staleCut);
                if (n != 1) continue;   // arada silindi ya da işlenmeye başladı: yeniden oku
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
                return p;
            }
            MonitorPausePlan p = new MonitorPausePlan();
            p.setMonitorType(type);
            p.setMonitorId(id);
            p.setResumeAt(ISO.format(resumeAt));
            p.setReason(reason);
            p.setPausedBy(pausedBy);
            p.setPausedByUsername(pausedByUsername);
            p.setCreatedAt(nowIso);
            p.setState(STATE_PLANNED);
            p.setAttempts(0);
            try {
                return plans.saveAndFlush(p);
            } catch (DataIntegrityViolationException race) {
                // aynı izlemeye eşzamanlı ikinci plan: kazananın satırını okuyup koşullu olarak yenile
            }
        }
        throw new PlanBusyException();
    }

    /** İzlemenin planı şu an otomatik devam işince işleniyor mu (taze RESUMING)? Denetleyici duraklatmadan önce sorar. */
    public boolean resumingNow(String type, Long id) {
        return plans.findByMonitorTypeAndMonitorId(type, id).map(p -> resumingNow(p, clock.get())).orElse(false);
    }

    private static boolean resumingNow(MonitorPausePlan p, Instant now) {
        if (!STATE_RESUMING.equals(p.getState())) return false;
        String claimed = p.getClaimedAt();
        return claimed == null || claimed.compareTo(ISO.format(now.minus(Duration.ofMinutes(STALE_MINUTES)))) >= 0;
    }

    /** Plan o an otomatik devam işince işleniyor — üzerine yazılmadı (denetleyici 409 döner). */
    public static class PlanBusyException extends RuntimeException {
        public PlanBusyException() {
            super("pause plan is being resumed");
        }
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

    /**
     * Plan kurulduktan SONRA elle sürdürülmüş izlemeler (liste rozeti; inceleme 2026-12-03, ORTA-7) — kart, geçersiz planı
     * "… devam edecek" diye göstermez. Tür başına tek toplu sorgu (1000'lik dilimler); okunamazsa boş küme (plan gösterilir,
     * iş vadesinde yine geçersiz sayar).
     */
    public java.util.Set<Long> resumedSincePlan(String type, List<MonitorPausePlan> rows) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        String kind = historyKind(type);
        if (kind == null || rows == null || rows.isEmpty()) return out;
        Map<Long, String> createdById = new java.util.HashMap<>();
        String since = null;
        for (MonitorPausePlan p : rows) {
            if (p.getMonitorId() == null || p.getCreatedAt() == null) continue;
            createdById.merge(p.getMonitorId(), p.getCreatedAt(), (a, b) -> a.compareTo(b) <= 0 ? a : b);
            if (since == null || p.getCreatedAt().compareTo(since) < 0) since = p.getCreatedAt();
        }
        if (since == null) return out;
        List<Long> ids = List.copyOf(createdById.keySet());
        try {
            for (int i = 0; i < ids.size(); i += 1000) {
                List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 1000));
                for (Object[] r : changeLog.lastActiveChangeByIds(kind, chunk, since, MonitorChangeLogRepository.ACTIVE_RESUMED)) {
                    Long id = ((Number) r[0]).longValue();
                    String last = r[1] == null ? null : r[1].toString();
                    String created = createdById.get(id);
                    if (last != null && created != null && last.compareTo(created) >= 0) out.add(id);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Süreli duraklatma listesi: elle sürdürme okunamadı ({}): {}", type, e.toString());
            return java.util.Set.of();
        }
        return out;
    }

    // ── Otomatik devam ────────────────────────────────────────────────────────────────────────────────────────────

    /** Tur sonucu (testler + günlük). {@code pruned} = saatlik temizlikte silinen planlar. */
    public record Result(int resumed, int voided, int failed, int retried, int pruned) {
        public Result(int resumed, int voided, int failed, int retried) {
            this(resumed, voided, failed, retried, 0);
        }
    }

    @Scheduled(initialDelayString = "${site.monitor.monitor-pause.resume-initial-delay-ms:120000}",
            fixedDelayString = "${site.monitor.monitor-pause.resume-tick-ms:60000}")
    public void scheduledRun() {
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        // Ucuz ön kapı (inceleme 2026-12-03, DÜŞÜK-4): vadesi gelmiş plan yoksa ve saatlik temizlik zamanı değilse kilit
        // alınmaz, yan iş kurulmaz — boş kümede dakikada tek indeksli okuma.
        if (!hasWork(clock.get())) return;
        Runnable body = () -> {
            try {
                s.callWithSchedulerLock(LOCK, () -> runOnce(clock.get()));
            } catch (RuntimeException e) {
                log.warn("Süreli duraklatma otomatik devam turu başarısız (sonraki turda yeniden): {}", e.toString());
            }
        };
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(30_000L, tickMs), body))) body.run();
    }

    /** Tur gerekiyor mu? Okuma hatası = gerekiyor (kilitli tur kendi hatasını günlüğe yazar). */
    boolean hasWork(Instant now) {
        try {
            String nowIso = ISO.format(now);
            String staleCut = ISO.format(now.minus(Duration.ofMinutes(STALE_MINUTES)));
            if (!jdbc.queryForList(SQL_HAS_DUE, nowIso, staleCut).isEmpty()) return true;
            return pruneDue(now) && !jdbc.queryForList(SQL_HAS_PRUNABLE).isEmpty();
        } catch (RuntimeException e) {
            return true;
        }
    }

    private boolean pruneDue(Instant now) {
        return lastPruneMs == Long.MIN_VALUE || now.toEpochMilli() - lastPruneMs >= PRUNE_EVERY_MS;
    }

    /**
     * Saatlik temizlik (inceleme 2026-12-03, ORTA-7): izlemesi silinmiş ya da yeniden açılmış PLANNED / FAILED planlar silinir
     * (koşullu: okunan durum hâlâ aynıysa). RESUMING'e dokunulmaz. Tür başına tek toplu okuma; en çok 2000 satır.
     */
    int prune(Instant now) {
        lastPruneMs = now.toEpochMilli();
        List<Map<String, Object>> rows = jdbc.queryForList(SQL_PRUNE_ROWS);
        if (rows.isEmpty()) return 0;
        Map<String, List<Map<String, Object>>> byType = new java.util.LinkedHashMap<>();
        for (Map<String, Object> r : rows) byType.computeIfAbsent(str(r.get("monitor_type")), k -> new java.util.ArrayList<>()).add(r);
        int deleted = 0;
        for (var e : byType.entrySet()) {
            String type = e.getKey();
            if (!supported(type)) continue;
            java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
            for (Map<String, Object> r : e.getValue()) ids.add(((Number) r.get("monitor_id")).longValue());
            Map<Long, Target> targets = readAll(type, ids);
            for (Map<String, Object> r : e.getValue()) {
                Target t = targets.get(((Number) r.get("monitor_id")).longValue());
                if (t != null && !t.active()) continue;
                deleted += jdbc.update(SQL_PRUNE_DELETE, ((Number) r.get("id")).longValue(), str(r.get("state")));
            }
        }
        if (deleted > 0) log.info("Süreli duraklatma: silinmiş ya da yeniden açılmış izlemelerin {} planı temizlendi", deleted);
        return deleted;
    }

    /** Bir tur: vadesi geçmiş (ya da yarıda kalmış) planları sahiplenip işler; saatte bir eski planları temizler. */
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
        int pruned = 0;
        if (pruneDue(now) && (s == null || !s.sideJobsStopping())) {
            try {
                pruned = prune(now);
            } catch (RuntimeException e) {
                log.warn("Süreli duraklatma planları temizlenemedi (bir saat sonra yeniden): {}", e.toString());
            }
        }
        return new Result(resumed, voided, failed, retried, pruned);
    }

    enum Outcome { RESUMED, VOIDED, FAILED, RETRY }

    Outcome resumeOne(Long planId, String type, Long monitorId, String createdAt, String claimAt) {
        String code;     // sütuna yazılan neden kodu (ERROR_CODES)
        String detail;   // yalnız günlük: HTTP durumu + ucun metni ya da istisna sınıfı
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
                code = ERR_UNAVAILABLE;
                detail = "güncelleme ucu kullanılamıyor";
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
                code = errorCodeOf(st);
                detail = "HTTP " + st + errorText(res);
            }
        } catch (RuntimeException e) {
            code = ERR_INTERNAL;
            detail = e.getClass().getSimpleName();
        }
        String logged = code + " — " + (detail.length() > 300 ? detail.substring(0, 299) + "…" : detail);
        int n = jdbc.update(SQL_RELEASE, MAX_ATTEMPTS, code, planId, claimAt);
        if (n == 1) {
            Integer attempts = jdbc.query("SELECT attempts FROM monitor_pause_plans WHERE id = ?",
                    rs -> rs.next() ? rs.getInt(1) : null, planId);
            if (attempts != null && attempts >= MAX_ATTEMPTS) {
                log.warn("Süreli duraklatma: {} #{} {} denemede otomatik devam ettirilemedi — plan BAŞARISIZ, elle açılmalı: {}",
                        type, monitorId, attempts, logged);
                return Outcome.FAILED;
            }
        }
        log.warn("Süreli duraklatma: {} #{} otomatik devam ettirilemedi (sonraki turda yeniden): {}", type, monitorId, logged);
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

    /** {@link #historyKind} tersi — değişiklik geçmişi anahtarından plan türü; desteklenmeyen anahtar {@code null}. */
    public static String typeOfHistoryKind(String kind) {
        if (kind == null) return null;
        for (String t : TYPES) if (kind.equals(historyKind(t))) return t;
        return null;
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

    /** Tekil güncelleme ucunun HTTP durumu → neden kodu (404 buraya gelmez: plan geçersiz sayılır). */
    static String errorCodeOf(int status) {
        if (status == 401 || status == 403) return ERR_PERMISSION;
        if (status == 400 || status == 422) return ERR_VALIDATION;
        if (status == 409) return ERR_CONFLICT;
        if (status == 429 || status == 502 || status == 503 || status == 504) return ERR_UNAVAILABLE;
        return ERR_INTERNAL;
    }

    /** Kayıtlı {@code last_error} → istemciye giden kod; tanınmayan / eski serbest metin {@link #ERR_INTERNAL} (ham metin gitmez). */
    public static String errorCodeForClient(String stored) {
        if (stored == null || stored.isBlank()) return null;
        return ERROR_CODES.contains(stored) ? stored : ERR_INTERNAL;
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
