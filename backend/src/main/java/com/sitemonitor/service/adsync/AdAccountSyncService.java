package com.sitemonitor.service.adsync;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.model.AdAccountSyncRun;
import com.sitemonitor.model.LdapSettings;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AdAccountSyncRunRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.LdapDirectoryService;
import com.sitemonitor.service.LdapDirectoryService.AccountSession;
import com.sitemonitor.service.LdapDirectoryService.DirectoryUnavailableException;
import com.sitemonitor.service.LdapDirectoryService.SyncEntry;
import com.sitemonitor.service.LdapSettingsService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.mail.AdAccountSyncMail;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.schedule.SideJob;
import com.sitemonitor.service.userlife.DirectoryModel;
import com.sitemonitor.service.userlife.UserImpactService;
import com.sitemonitor.service.userlife.UserLifecycleQueries;
import com.sitemonitor.service.userlife.UserLifecycleQueries.SyncCandidate;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Gece AD hesap eşitlemesi (Y2, 2026-12-03; KULLANICI KARARI: AD'de devre dışı / bulunamayan / süresi dolmuş LDAP hesapları
 * OTOMATİK pasife alınır, yöneticiler bilgilendirilir; AD okunamazsa HİÇBİR şey yapılmaz).
 *
 * <p><b>Akış (tek pod).</b> Dakikalık tık CANLI cron'u ({@link UserLifecycleSettings#KEY_CRON}, Europe/Istanbul) okur; tetik
 * dakikasıysa gövde yan iş koşucusunda ({@code SideJob}), {@code scheduler_lock} {@value #NAME} altında ve küme cron turu
 * ({@code round:}{@value #NAME}) alındıysa koşar — iki pod aynı tetikte koşmaz.
 * <ol>
 *   <li>Kapı: ayar açık, LDAP {@code enabled} + host + base DN dolu (değilse SKIPPED satırı);</li>
 *   <li>Aday: etkin LDAP hesapları (en çok {@value #MAX_ACCOUNTS}; fazlası → tur durur), kurulumdaki bootstrap yönetici ve
 *       YEREL hesaplar asla aday değildir;</li>
 *   <li>OKUMA AŞAMASI: TEK dizin bağlantısı, kişi başı parola girişinin AYNI araması ({@code loginEntry}). Herhangi bir okuma
 *       hatası, zaman bütçesi ({@value #TIME_BUDGET_MS} ms) ya da kapanış → tur durur, HİÇBİR hesap değişmez;</li>
 *   <li>EŞİK: etkilenen ≥ en az VE oran &gt; yüzde → tur durur (ABORTED / THRESHOLD), global yöneticilere uyarı postası;</li>
 *   <li>YAZMA AŞAMASI: her kişi yeniden okunur (hâlâ etkin + LDAP + bootstrap değil) ve {@code UserService.updateUser(active
 *       = false)} ile pasife alınır (TERMINATED oturum, belirteç silme — kişi tek yoldan çıkar); sistem denetimi
 *       {@code USER_AD_SYNC_DEACTIVATE}; liste turun içinde satıra yazılır;</li>
 *   <li>BİLDİRİM: satır sahiplenilir ({@code notify_state} NULL → SENDING), global yöneticilere tüm liste, takım yöneticisine
 *       YALNIZ yönettiği takımların kişileri + kişi başı ayrılış etkisi; her karar bir {@code notification_logs} satırı
 *       (tetik {@value #TRIGGER}); sistem bakımı susturması → SKIPPED satırı.</li>
 * </ol>
 * Koşucu pod ölürse: sonraki tur, 1 saatten eski RUNNING satırı INTERRUPTED yapar ve listesindeki kişilerin bildirimini
 * (sahiplenilmemişse) tamamlar; tur kapanıp bildirimi sahiplenilmeden ölürse bildirimi sonraki tur gönderir (2 günden eski
 * ise yalnız SKIPPED izi); bildirim sahiplenilip sonucu yazılmadan ölürse satır UNKNOWN + iz olur, yeniden gönderilmez. Fark raporu (e-posta / telefon / unvan / ad / birim) yalnız ALAN ANAHTARLARIYLA saklanır.
 */
@Slf4j
@Service
public class AdAccountSyncService {

    /** Kilit, cron turu ve yan iş adı — KALICI. */
    public static final String NAME = "ad-account-sync";
    /** Elle tetik yan iş adı — KALICI. */
    public static final String MANUAL_NAME = "ad-account-sync-manual";
    public static final String TRIGGER = "AD_ACCOUNT_SYNC";
    public static final String ZONE = "Europe/Istanbul";
    public static final int MAX_ACCOUNTS = 20_000;
    public static final long TIME_BUDGET_MS = 30 * 60_000L;
    public static final int MAX_DRIFT_ROWS = 2_000;
    public static final int KEEP_RUNS = 90;
    public static final long STALE_MS = 60 * 60_000L;
    /** Kapanmış turun bildirimi bu süre içinde sahiplenilmediyse sonuçlayan pod öldü sayılır (sonraki tur tamamlar). */
    public static final long NOTIFY_SETTLE_MS = 10 * 60_000L;
    /** Bundan eski, bildirimi hiç gönderilmemiş tur artık bildirilmez (eski pasife almalar için geç posta yok) — iz kalır. */
    public static final long NOTIFY_MAX_AGE_MS = 2 * 24 * 60 * 60_000L;
    static final String STATUS_NOTIFY_TOO_OLD =
            "SKIPPED: bildirim zamanı geçti — turun bildirimi gönderilemeden pod durmuştu; 2 günden eski, gönderilmedi";
    /** Yarıda kalmış bildirim izi — yeniden gönderilmez. */
    public static final String STATUS_NOTIFY_UNKNOWN =
            "FAILED: sonuç bilinmiyor — bildirimi gönderen pod yarıda durdu; yeniden gönderilmedi";
    /** Bağlama hesabı parolası bu kadar gün içinde dolacaksa uyar. */
    public static final int BIND_WARN_DAYS = 14;
    /** Bu kadar ya da daha çok hesabın HEPSİ AD'de bulunamazsa tur okunamamış sayılır (hiçbir hesap değişmez). */
    public static final int ALL_MISSING_MIN = 2;

    public static final String OUT_OK = "OK";
    public static final String OUT_THRESHOLD = "THRESHOLD";
    public static final String OUT_UNREADABLE = "DIRECTORY_UNREADABLE";
    public static final String OUT_NOT_CONFIGURED = "NOT_CONFIGURED";
    public static final String OUT_SETTING_OFF = "SETTING_OFF";
    public static final String OUT_TOO_MANY = "TOO_MANY";
    public static final String OUT_TIME = "TIME_BUDGET";
    public static final String OUT_STOPPING = "STOPPING";
    public static final String OUT_LOCK_BUSY = "LOCK_BUSY";
    public static final String OUT_ERROR = "ERROR";
    /** Kalıcı sonuç kodları (arayüz {@code adsync.outcome.<kod>}). */
    public static final List<String> OUTCOMES = List.of(OUT_OK, OUT_THRESHOLD, OUT_UNREADABLE, OUT_NOT_CONFIGURED,
            OUT_SETTING_OFF, OUT_TOO_MANY, OUT_TIME, OUT_STOPPING, OUT_LOCK_BUSY, OUT_ERROR, "POD_STOPPED");

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final AppSettingsService settings;
    private final LdapSettingsService ldapSettings;
    private final LdapDirectoryService ldap;
    private final UserLifecycleQueries q;
    private final UserService userService;
    private final AuditService audit;
    private final AdAccountSyncRunRepository runs;
    private final EmailNotificationService email;
    private final NotificationLogRepository logs;
    private final UserImpactService impactService;
    private final ObjectMapper json = new ObjectMapper();

    private SchedulerService scheduler;
    private SystemMaintenanceService maintenance;
    private String bootstrapUsername;
    private Clock clock = Clock.systemUTC();
    private Supplier<AccountSession> sessionOpener;
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String lastCronWarned;

    public AdAccountSyncService(AppSettingsService settings, LdapSettingsService ldapSettings, LdapDirectoryService ldap,
                                UserLifecycleQueries q, UserService userService, AuditService audit,
                                AdAccountSyncRunRepository runs, EmailNotificationService email, NotificationLogRepository logs,
                                UserImpactService impactService) {
        this.settings = settings;
        this.ldapSettings = ldapSettings;
        this.ldap = ldap;
        this.q = q;
        this.userService = userService;
        this.audit = audit;
        this.runs = runs;
        this.email = email;
        this.logs = logs;
        this.impactService = impactService;
        this.sessionOpener = ldap::openAccountSession;
    }

    @Autowired(required = false)
    void setScheduler(@Lazy SchedulerService scheduler) { this.scheduler = scheduler; }

    @Autowired(required = false)
    void setMaintenance(@Lazy SystemMaintenanceService maintenance) { this.maintenance = maintenance; }

    @Value("${site.monitor.username:admin}")
    void setBootstrapUsername(String u) { this.bootstrapUsername = u; }

    void setClock(Clock clock) { this.clock = clock; }

    void setSessionOpener(Supplier<AccountSession> opener) { this.sessionOpener = opener; }

    @EventListener(ContextClosedEvent.class)
    void onContextClosed() { closing.set(true); }

    // ── Sonuç ──────────────────────────────────────────────────────────────────────────

    public record RunResult(Long runId, String status, String outcome, int ldapUsers, int affected, int deactivated, int drift) { }

    // ── Tetik ──────────────────────────────────────────────────────────────────────────

    /** Dakikalık tık: canlı cron'un tetik dakikasıysa gövde yan iş koşucusuna verilir. Kapalı / LDAP yok → tek bellek okuması. */
    @Scheduled(cron = "0 * * * * *", zone = ZONE)
    public void tick() {
        if (closing.get()) return;
        if (!settings.getBoolean(UserLifecycleSettings.KEY_ENABLED, true)) return;
        String cron = liveCron();
        if (!fireMinute(cron, Instant.now(clock))) return;
        Runnable body = () -> runLocked("SCHEDULED", "system", false, cron);
        SideJob job = SideJob.cron(NAME, true, NAME, cron, ZONE, null, body);
        if (scheduler == null || !scheduler.offloadSideJob(job)) body.run();
    }

    /** Elle başlatma (yönetici; kuru koşu dâhil). Koşuyorsa {@code false}. Gövde yan iş koşucusunda. */
    public boolean startManual(String actor, boolean dryRun) {
        if (closing.get() || running.get()) return false;
        AdAccountSyncRun open = latestOpen();
        if (open != null) return false;
        Runnable body = () -> runLocked("MANUAL", actor, dryRun, null);
        SideJob job = SideJob.heavy(MANUAL_NAME, body);
        if (scheduler == null || !scheduler.offloadSideJob(job)) body.run();
        return true;
    }

    /** Kilit (+ zamanlı turda cron turu) altında gövde. Kilit başka pod'da → elle turda iz satırı. */
    void runLocked(String trigger, String actor, boolean dryRun, String cron) {
        if (scheduler == null) {
            run(trigger, actor, dryRun);
            return;
        }
        var r = scheduler.callWithSchedulerLock(NAME, java.time.Duration.ofMinutes(3), () -> {
            if (cron != null && !scheduler.claimItemProtectedCronRound(NAME, cron, ZONE)) return "ROUND_TAKEN";
            run(trigger, actor, dryRun);
            return "RAN";
        });
        if (r.isEmpty() && "MANUAL".equals(trigger)) record(trigger, actor, AdAccountSyncRun.SKIPPED, OUT_LOCK_BUSY, null);
    }

    // ── Gövde ──────────────────────────────────────────────────────────────────────────

    /** Bir tur (kilit çağıran tarafından alınmış olmalı; testler doğrudan çağırır). */
    public RunResult run(String trigger, String actor, boolean dryRun) {
        if (!running.compareAndSet(false, true)) return new RunResult(null, AdAccountSyncRun.SKIPPED, OUT_LOCK_BUSY, 0, 0, 0, 0);
        try {
            settleStale();
            prune();
            return runInner(trigger, actor, dryRun);
        } finally {
            running.set(false);
        }
    }

    private RunResult runInner(String trigger, String actor, boolean dryRun) {
        if (!dryRun && "SCHEDULED".equals(trigger) && !settings.getBoolean(UserLifecycleSettings.KEY_ENABLED, true)) {
            return record(trigger, actor, AdAccountSyncRun.SKIPPED, OUT_SETTING_OFF, null);
        }
        LdapSettings s;
        try {
            s = ldapSettings.getOrDefaults();
        } catch (RuntimeException e) {
            return record(trigger, actor, AdAccountSyncRun.ABORTED, OUT_UNREADABLE, "LDAP ayarı okunamadı");
        }
        if (s == null || !Boolean.TRUE.equals(s.getEnabled()) || blank(s.getHost()) || blank(s.getBaseDn())) {
            return record(trigger, actor, AdAccountSyncRun.SKIPPED, OUT_NOT_CONFIGURED, null);
        }
        Instant start = Instant.now(clock);
        AdAccountSyncRun run = new AdAccountSyncRun();
        run.setStartedAt(ISO.format(start));
        run.setStatus(AdAccountSyncRun.RUNNING);
        run.setTriggerKind(trigger);
        run.setTriggeredBy(clip(actor, 120));
        run.setPod(clip(SchedulerService.hostname(), 120));
        int pct = UserLifecycleSettings.clamp(settings.getInt(UserLifecycleSettings.KEY_MAX_PCT, UserLifecycleSettings.DEFAULT_MAX_PCT),
                UserLifecycleSettings.PCT_MIN, UserLifecycleSettings.PCT_MAX, UserLifecycleSettings.DEFAULT_MAX_PCT);
        int min = UserLifecycleSettings.clamp(settings.getInt(UserLifecycleSettings.KEY_MAX_MIN, UserLifecycleSettings.DEFAULT_MAX_MIN),
                UserLifecycleSettings.MIN_MIN, UserLifecycleSettings.MIN_MAX, UserLifecycleSettings.DEFAULT_MAX_MIN);
        run.setThresholdPct(pct);
        run.setThresholdMin(min);
        run = runs.save(run);
        long runId = run.getId();

        // ── Adaylar ──
        List<SyncCandidate> candidates;
        try {
            candidates = q.activeLdapUsers(MAX_ACCOUNTS);
        } catch (RuntimeException e) {
            return finish(run, AdAccountSyncRun.FAILED, OUT_ERROR, "Kullanıcılar okunamadı: " + e.getClass().getSimpleName());
        }
        if (candidates.size() > MAX_ACCOUNTS) {
            run.setLdapUsers(candidates.size());
            return finish(run, AdAccountSyncRun.ABORTED, OUT_TOO_MANY, null);
        }
        String boot = bootstrapUsername == null ? "" : bootstrapUsername.strip();
        candidates = candidates.stream().filter(c -> !c.username().strip().equalsIgnoreCase(boot)).toList();
        run.setLdapUsers(candidates.size());

        // ── OKUMA AŞAMASI (yazma yok) ──
        long deadline = start.toEpochMilli() + TIME_BUDGET_MS;
        List<Map<String, Object>> affected = new ArrayList<>();
        List<Map<String, Object>> drift = new ArrayList<>();
        int driftTotal = 0, disabled = 0, notFound = 0, expired = 0, checked = 0;
        String bindExp = null;
        AccountSession session;
        try {
            session = sessionOpener.get();
        } catch (DirectoryUnavailableException e) {
            return finish(run, AdAccountSyncRun.ABORTED, OUT_UNREADABLE, clip(e.getMessage(), 280));
        } catch (RuntimeException e) {
            return finish(run, AdAccountSyncRun.ABORTED, OUT_UNREADABLE, e.getClass().getSimpleName());
        }
        try (session) {
            for (SyncCandidate c : candidates) {
                if (stopping()) {
                    run.setChecked(checked);
                    return finish(run, AdAccountSyncRun.ABORTED, OUT_STOPPING, null);
                }
                if (clock.millis() > deadline) {
                    run.setChecked(checked);
                    return finish(run, AdAccountSyncRun.ABORTED, OUT_TIME, null);
                }
                SyncEntry e;
                try {
                    e = session.lookup(c.username());
                } catch (DirectoryUnavailableException ex) {
                    run.setChecked(checked);
                    return finish(run, AdAccountSyncRun.ABORTED, OUT_UNREADABLE, clip(ex.getMessage(), 280));
                }
                checked++;
                String reason = AdAccountSyncRules.reasonOf(e, Instant.now(clock));
                if (reason != null) {
                    switch (reason) {
                        case AdAccountSyncRules.REASON_DISABLED -> disabled++;
                        case AdAccountSyncRules.REASON_NOT_FOUND -> notFound++;
                        default -> expired++;
                    }
                    affected.add(personRow(c, reason));
                    continue;
                }
                List<String> fields = AdAccountSyncRules.driftOf(c, e);
                if (!fields.isEmpty()) {
                    driftTotal++;
                    if (drift.size() < MAX_DRIFT_ROWS) {
                        Map<String, Object> d = new LinkedHashMap<>();
                        d.put("id", c.id());
                        d.put("username", c.username());
                        d.put("name", c.displayName());
                        d.put("team_id", c.teamId());
                        d.put("fields", fields);
                        drift.add(d);
                    }
                }
            }
            Instant be = session.bindPasswordExpiresAt();
            bindExp = be == null ? null : ISO.format(be);
        } catch (RuntimeException e) {
            run.setChecked(checked);
            return finish(run, AdAccountSyncRun.ABORTED, OUT_UNREADABLE, e.getClass().getSimpleName());
        }
        run.setChecked(checked);
        // Hiçbir hesap AD'de bulunamadıysa (≥ 2 hesap) bu bir "okuma" sonucu değildir: arama tabanı / filtre değişmiş ya da
        // bağlama hesabının okuma yetkisi kalkmış olabilir — kullanıcı kararı "AD okunamazsa hiçbir şey yapılmaz". Küçük
        // kurumlarda (aday < en az eşiği) oran eşiği bunu yakalamaz; bu ayrı koruma hesapların toplu pasife alınmasını önler.
        if (checked >= ALL_MISSING_MIN && notFound == checked) {
            run.setNotFoundCount(notFound);
            return finish(run, AdAccountSyncRun.ABORTED, OUT_UNREADABLE,
                    "AD'de hiçbir hesap bulunamadı — arama tabanı / filtre ya da bağlama hesabının okuma yetkisi denetlenmeli");
        }
        run.setDisabledCount(disabled);
        run.setNotFoundCount(notFound);
        run.setExpiredCount(expired);
        run.setDriftCount(driftTotal);
        run.setDriftJson(toJson(drift));
        run.setBindPasswordExpiresAt(bindExp);
        run.setCandidatesJson(toJson(affected));

        // ── EŞİK ──
        if (AdAccountSyncRules.thresholdExceeded(affected.size(), candidates.size(), pct, min)) {
            RunResult rr = finish(run, AdAccountSyncRun.ABORTED, OUT_THRESHOLD, null);
            if (!dryRun) {
                audit.recordSystemEvent("USER_AD_SYNC_ABORT", "AD_SYNC", String.valueOf(runId), AuditDetail.of(
                        "affected", affected.size(), "ldap_users", candidates.size(), "max_pct", pct, "min_count", min));
                notifyAborted(runId, affected, candidates.size(), pct, min);
            }
            return rr;
        }
        if (dryRun) {
            return finish(run, AdAccountSyncRun.DRY_RUN, OUT_OK, null);
        }

        // ── YAZMA AŞAMASI ──
        List<Map<String, Object>> done = new ArrayList<>();
        UserImpactService.Analysis impact = null;
        try {
            Set<Long> ids = new LinkedHashSet<>();
            for (Map<String, Object> a : affected) ids.add(((Number) a.get("id")).longValue());
            if (!ids.isEmpty()) impact = impactService.analyze(ids);   // ÖNCE: pasife almadan, kişinin bıraktığı boşluk
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi: etki analizi okunamadı — bildirim etkisiz gider: {}", e.toString());
        }
        for (Map<String, Object> a : affected) {
            if (stopping()) break;     // kalan kişiler bir sonraki turda (hâlâ etkin oldukları için yeniden aday)
            long id = ((Number) a.get("id")).longValue();
            try {
                if (!stillEligible(id, boot)) continue;
                userService.updateUser(id, null, null, null, null, null, false, null);
                audit.recordSystemEvent("USER_AD_SYNC_DEACTIVATE", "USER", String.valueOf(id), AuditDetail.of(
                        "username", a.get("username"), "reason", a.get("reason"), "run_id", runId));
                done.add(a);
                runs.writeDeactivated(runId, toJson(done), done.size());
            } catch (RuntimeException e) {
                log.warn("AD eşitlemesi: hesap pasife alınamadı (id {}): {}", id, e.toString());
            }
        }
        run.setDeactivatedCount(done.size());
        RunResult rr = finish(run, AdAccountSyncRun.DONE, OUT_OK, null);
        notifyDeactivated(runId, done, impact);
        log.info("AD hesap eşitlemesi: {} etkin AD hesabı, {} pasife alındı, {} alanında fark var [run {}]",
                candidates.size(), done.size(), driftTotal, runId);
        return rr;
    }

    private boolean stillEligible(long id, String boot) {
        List<UserRow> rows = q.users(List.of(id));
        if (rows.isEmpty()) return false;
        UserRow u = rows.get(0);
        return u.active() && u.ldap() && !u.username().strip().equalsIgnoreCase(boot);
    }

    private static Map<String, Object> personRow(SyncCandidate c, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("username", c.username());
        m.put("name", c.displayName());
        m.put("team_id", c.teamId());
        m.put("reason", reason);
        return m;
    }

    // ── Bildirim ──────────────────────────────────────────────────────────────────────

    /** Pasife alınanların bildirimi — satır sahiplenmesiyle EN ÇOK BİR KEZ. */
    void notifyDeactivated(long runId, List<Map<String, Object>> done, UserImpactService.Analysis impact) {
        if (done == null || done.isEmpty()) {
            runs.markNotifyNone(runId);
            return;
        }
        if (runs.claimNotify(runId) != 1) return;    // başka pod / tur sahiplendi
        String state = "SENT";
        try {
            DirectoryModel dir = DirectoryModel.load(q);
            Map<Long, String> teamNames = new LinkedHashMap<>();
            dir.teams().forEach((id, t) -> teamNames.put(id, t.name()));
            List<AdAccountSyncMail.Person> people = new ArrayList<>();
            Map<Long, Long> teamOf = new LinkedHashMap<>();
            for (Map<String, Object> a : done) {
                long id = ((Number) a.get("id")).longValue();
                Long team = a.get("team_id") instanceof Number n ? n.longValue() : null;
                teamOf.put(id, team);
                List<String> lines = new ArrayList<>();
                int critical = 0;
                UserImpactService.UserImpact ui = impact == null ? null : impact.byUser().get(id);
                if (ui != null) {
                    for (UserImpactService.Item it : ui.items()) {
                        String line = AdAccountSyncMail.impactLine(it, teamNames);
                        if (line == null) continue;
                        if (UserImpactService.SEV_CRITICAL.equals(it.severity())) critical++;
                        if (lines.size() < 6) lines.add(line);
                    }
                } else if (impact == null) {
                    lines.add("etki okunamadı");
                }
                people.add(new AdAccountSyncMail.Person(str(a.get("username")), str(a.get("name")), str(a.get("reason")),
                        team == null ? null : teamNames.get(team), lines, critical));
            }
            String base = settings.getString("site.monitor.app.base-url", "");
            boolean muted = muted();
            String subjectAll = AdAccountSyncMail.subjectDeactivated(people.size());
            // Alıcılar adres başına BİRLEŞTİRİLİR: aynı adresi paylaşan hesaplar (aynı kişinin iki hesabı) tek posta alır; global
            // yönetici adresi tüm listeyi alır, takım yöneticisi hesaplarının kişileri birleşir (ikinci hesabın takımı düşmez).
            Map<String, Recipient> byAddr = new LinkedHashMap<>();
            // Global yöneticiler: tüm liste
            for (UserRow u : dir.users()) {
                if (!u.active() || !dir.globalAdmin(u)) continue;
                Recipient r = recipientFor(byAddr, u, true, subjectAll);
                if (r != null) r.global = true;
            }
            // Takım yöneticileri: yalnız yönettiği takımların kişileri
            Map<Long, Set<Integer>> byManager = new LinkedHashMap<>();
            for (int i = 0; i < done.size(); i++) {
                Long team = teamOf.get(((Number) done.get(i).get("id")).longValue());
                if (team == null) continue;
                for (Long mgr : dir.scopedManagersOf(team)) {
                    byManager.computeIfAbsent(mgr, k -> new LinkedHashSet<>()).add(i);
                }
            }
            for (Map.Entry<Long, Set<Integer>> en : byManager.entrySet()) {
                UserRow m = dir.user(en.getKey());
                if (m == null || !m.active() || dir.globalAdmin(m)) continue;
                Recipient r = recipientFor(byAddr, m, false,
                        AdAccountSyncMail.subjectDeactivated(en.getValue().size()));
                if (r != null) r.people.addAll(en.getValue());
            }
            int sent = 0;
            for (Recipient r : byAddr.values()) {
                List<AdAccountSyncMail.Person> list = new ArrayList<>();
                if (r.global) list.addAll(people);
                else for (Integer i : new TreeSet<>(r.people)) list.add(people.get(i));
                sent += sendOne(r.to, r.addr, list, r.global, base, muted, runId) ? 1 : 0;
            }
            if (muted) state = "SKIPPED";
            log.info("AD eşitlemesi bildirimi: {} alıcıya gönderildi [run {}]", sent, runId);
        } catch (RuntimeException e) {
            state = "FAILED";
            log.warn("AD eşitlemesi bildirimi hazırlanamadı [run {}]: {}", runId, e.toString());
            saveLog("-", "", AdAccountSyncMail.subjectDeactivated(done.size()), "SYSTEM_ADMIN",
                    "FAILED: bildirim hazırlanamadı (" + e.getClass().getSimpleName() + ")");
        } finally {
            runs.finishNotify(runId, state);
        }
    }

    /** Bir adrese giden tek posta (ilk hesabın adıyla); global ise tüm liste, değilse birleşen kişi sıraları. */
    private static final class Recipient {
        final UserRow to;
        final String addr;
        boolean global;
        final Set<Integer> people = new LinkedHashSet<>();

        Recipient(UserRow to, String addr) {
            this.to = to;
            this.addr = addr;
        }
    }

    /** Adressiz hesap hemen iz bırakır ({@code null}); aksi adres başına tek alıcı (büyük-küçük harf duyarsız). */
    private Recipient recipientFor(Map<String, Recipient> byAddr, UserRow u, boolean global, String subject) {
        String addr = u.email() == null ? "" : u.email().strip();
        if (addr.isBlank()) {
            saveLog(u.name(), "", subject, global ? "SYSTEM_ADMIN" : "TEAM_MANAGER", "SKIPPED: e-posta adresi yok");
            return null;
        }
        return byAddr.computeIfAbsent(addr.toLowerCase(Locale.ROOT), k -> new Recipient(u, addr));
    }

    private boolean sendOne(UserRow to, String addr, List<AdAccountSyncMail.Person> people, boolean global, String base,
                            boolean muted, long runId) {
        String role = global ? "SYSTEM_ADMIN" : "TEAM_MANAGER";
        String subject = AdAccountSyncMail.subjectDeactivated(people.size());
        if (muted) {
            saveLog(to.name(), addr, subject, role, "SKIPPED: sistem bakımı");
            return false;
        }
        String status;
        try {
            MailDoc.Mail mail = AdAccountSyncMail.deactivated(to.name(), people, global, bindNote(runId), base);
            String st = email.sendHtml(new String[] {addr}, null, subject, mail.html(), mail.text(), null, false, null);
            status = st == null ? "FAILED: yanıt yok" : st;
        } catch (RuntimeException e) {
            status = "FAILED: " + e.getClass().getSimpleName();   // ham istisna metni günlüğe yazılmaz
        }
        saveLog(to.name(), addr, subject, role, status);
        return status.startsWith("SENT") || status.startsWith("QUEUED");
    }

    void notifyAborted(long runId, List<Map<String, Object>> affected, int total, int pct, int min) {
        try {
            DirectoryModel dir = DirectoryModel.load(q);
            Map<Long, String> teamNames = new LinkedHashMap<>();
            dir.teams().forEach((id, t) -> teamNames.put(id, t.name()));
            List<AdAccountSyncMail.Person> sample = new ArrayList<>();
            for (Map<String, Object> a : affected) {
                if (sample.size() >= 20) break;
                Long team = a.get("team_id") instanceof Number n ? n.longValue() : null;
                sample.add(new AdAccountSyncMail.Person(str(a.get("username")), str(a.get("name")), str(a.get("reason")),
                        team == null ? null : teamNames.get(team), List.of(), 0));
            }
            String base = settings.getString("site.monitor.app.base-url", "");
            boolean muted = muted();
            Set<String> seen = new HashSet<>();
            String subject = AdAccountSyncMail.subjectAborted();
            for (UserRow u : dir.users()) {
                if (!u.active() || !dir.globalAdmin(u)) continue;
                String addr = u.email() == null ? "" : u.email().strip();
                if (addr.isBlank()) {
                    saveLog(u.name(), "", subject, "SYSTEM_ADMIN", "SKIPPED: e-posta adresi yok");
                    continue;
                }
                if (!seen.add(addr.toLowerCase(Locale.ROOT))) continue;
                if (muted) {
                    saveLog(u.name(), addr, subject, "SYSTEM_ADMIN", "SKIPPED: sistem bakımı");
                    continue;
                }
                String status;
                try {
                    MailDoc.Mail mail = AdAccountSyncMail.aborted(u.name(), affected.size(), total, pct, min, sample, base);
                    String st = email.sendHtml(new String[] {addr}, null, subject, mail.html(), mail.text(), null, false, null);
                    status = st == null ? "FAILED: yanıt yok" : st;
                } catch (RuntimeException e) {
                    status = "FAILED: " + e.getClass().getSimpleName();   // ham istisna metni günlüğe yazılmaz
                }
                saveLog(u.name(), addr, subject, "SYSTEM_ADMIN", status);
            }
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi durdurma uyarısı gönderilemedi [run {}]: {}", runId, e.toString());
        }
    }

    /** Bağlama hesabı parola uyarı cümlesi (≤ {@value #BIND_WARN_DAYS} gün); yoksa null. */
    private String bindNote(long runId) {
        try {
            AdAccountSyncRun r = runs.findById(runId).orElse(null);
            String at = r == null ? null : r.getBindPasswordExpiresAt();
            if (at == null) return null;
            Instant exp = Instant.parse(at.endsWith("Z") ? at : at + "Z");
            long days = ChronoUnit.DAYS.between(Instant.now(clock), exp);
            if (days > BIND_WARN_DAYS) return null;
            return days < 0 ? "AD bağlama hesabının parolasının süresi dolmuş görünüyor — LDAP ayarındaki parolayı yenileyin."
                    : "AD bağlama hesabının parolası " + days + " gün içinde dolacak — dolduğunda giriş ve eşitleme durur. Parolayı "
                    + "yenileyip LDAP ayarına kaydedin.";
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Yarım kalan turlar / saklama ──────────────────────────────────────────────────

    /**
     * Yarım kalanları sonuçlar (kilit altında, tur başında): (1) sahiplenilip sonucu yazılmamış bildirim (gönderen pod öldü)
     * → UNKNOWN + tek iz, YENİDEN GÖNDERİLMEZ; (2) 1 saatten eski RUNNING satır → INTERRUPTED + (sahiplenilmemişse)
     * listesindeki kişilerin bildirimi; (3) kapanmış (DONE / INTERRUPTED) ama bildirimi hiç sahiplenilmemiş tur (sonuçlayan
     * pod bildirimden önce öldü) → bildirim şimdi sahiplenilip gönderilir.
     */
    void settleStale() {
        try {
            String notifyBefore = ISO.format(Instant.now(clock).minusMillis(STALE_MS));
            for (AdAccountSyncRun r : runs.findStaleNotify(notifyBefore, PageRequest.of(0, 10))) {
                if (runs.markNotifyUnknown(r.getId()) != 1) continue;
                log.warn("AD eşitlemesi: yarıda kalmış bildirim UNKNOWN yapıldı, yeniden gönderilmedi (run {})", r.getId());
                saveLog("-", "", AdAccountSyncMail.subjectDeactivated(n(r.getDeactivatedCount())), "SYSTEM_ADMIN",
                        STATUS_NOTIFY_UNKNOWN);
            }
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi: yarıda kalan bildirimler okunamadı: {}", e.toString());
        }
        try {
            String before = ISO.format(Instant.now(clock).minusMillis(STALE_MS));
            for (AdAccountSyncRun r : runs.findStaleRunning(before, PageRequest.of(0, 10))) {
                if (runs.settleStale(r.getId(), ISO.format(Instant.now(clock))) != 1) continue;
                List<Map<String, Object>> done = parseList(r.getDeactivatedJson());
                log.warn("AD eşitlemesi: yarım kalmış tur kapatıldı (run {}, {} kişi pasife alınmıştı)", r.getId(), done.size());
                notifyDeactivated(r.getId(), done, safeImpact(done));
            }
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi: yarım kalan turlar okunamadı: {}", e.toString());
        }
        try {
            String before = ISO.format(Instant.now(clock).minusMillis(NOTIFY_SETTLE_MS));
            String tooOld = ISO.format(Instant.now(clock).minusMillis(NOTIFY_MAX_AGE_MS));
            for (AdAccountSyncRun r : runs.findUnnotified(before, PageRequest.of(0, 10))) {
                List<Map<String, Object>> done = parseList(r.getDeactivatedJson());
                if (!done.isEmpty() && r.getFinishedAt() != null && r.getFinishedAt().compareTo(tooOld) < 0) {
                    if (runs.claimNotify(r.getId()) != 1) continue;
                    saveLog("-", "", AdAccountSyncMail.subjectDeactivated(done.size()), "SYSTEM_ADMIN", STATUS_NOTIFY_TOO_OLD);
                    runs.finishNotify(r.getId(), "SKIPPED");
                    continue;
                }
                if (!done.isEmpty()) {
                    log.warn("AD eşitlemesi: bildirimi gönderilmemiş tur tamamlanıyor (run {}, {} kişi)", r.getId(), done.size());
                }
                notifyDeactivated(r.getId(), done, safeImpact(done));   // sahiplenme koşullu — yalnız bir pod gönderir
            }
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi: bildirimi bekleyen turlar okunamadı: {}", e.toString());
        }
    }

    private UserImpactService.Analysis safeImpact(List<Map<String, Object>> done) {
        try {
            Set<Long> ids = new LinkedHashSet<>();
            for (Map<String, Object> a : done) ids.add(((Number) a.get("id")).longValue());
            return ids.isEmpty() ? null : impactService.analyze(ids);
        } catch (RuntimeException e) {
            return null;
        }
    }

    void prune() {
        try {
            List<AdAccountSyncRun> keep = runs.findByOrderByIdDesc(PageRequest.of(KEEP_RUNS - 1, 1));
            if (!keep.isEmpty()) runs.deleteOlderThan(keep.get(0).getId());
        } catch (RuntimeException e) {
            log.debug("AD eşitlemesi: budama atlandı: {}", e.toString());
        }
    }

    // ── Okuma yüzü ────────────────────────────────────────────────────────────────────

    public List<AdAccountSyncRun> recent(int n) {
        return runs.findByOrderByIdDesc(PageRequest.of(0, Math.max(1, Math.min(50, n))));
    }

    /** Son fark raporunu taşıyan tur (DONE / DRY_RUN / eşikte durmuş — okuma aşaması tamamlanmış). */
    public AdAccountSyncRun latestWithDrift() {
        List<AdAccountSyncRun> l = runs.findByStatusInOrderByIdDesc(
                List.of(AdAccountSyncRun.DONE, AdAccountSyncRun.DRY_RUN, AdAccountSyncRun.ABORTED), PageRequest.of(0, 20));
        for (AdAccountSyncRun r : l) if (r.getDriftJson() != null) return r;
        return null;
    }

    public AdAccountSyncRun latestOpen() {
        try {
            List<AdAccountSyncRun> l = runs.findByStatusInOrderByIdDesc(List.of(AdAccountSyncRun.RUNNING), PageRequest.of(0, 1));
            if (l.isEmpty()) return null;
            AdAccountSyncRun r = l.get(0);
            String before = ISO.format(Instant.now(clock).minusMillis(STALE_MS));
            return r.getStartedAt() != null && r.getStartedAt().compareTo(before) < 0 ? null : r;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public boolean isRunningHere() { return running.get(); }

    public boolean ldapConfigured() {
        try {
            LdapSettings s = ldapSettings.getOrDefaults();
            return s != null && Boolean.TRUE.equals(s.getEnabled()) && !blank(s.getHost()) && !blank(s.getBaseDn());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Canlı cron (geçersiz → varsayılan + bir kez WARN). */
    public String liveCron() {
        String raw = settings.getString(UserLifecycleSettings.KEY_CRON, UserLifecycleSettings.DEFAULT_CRON);
        String v = raw == null || raw.isBlank() ? UserLifecycleSettings.DEFAULT_CRON : raw.strip();
        if (UserLifecycleSettings.validCron(v)) return v;
        if (!v.equals(lastCronWarned)) {
            lastCronWarned = v;
            log.warn("AD eşitlemesi cron ifadesi geçersiz ('{}') — varsayılan {} kullanılıyor", v, UserLifecycleSettings.DEFAULT_CRON);
        }
        return UserLifecycleSettings.DEFAULT_CRON;
    }

    /** Sıradaki tetik (İstanbul); hesaplanamaz → null. */
    public String nextFire() {
        try {
            ZonedDateTime n = CronExpression.parse(liveCron()).next(ZonedDateTime.now(clock.withZone(ZoneId.of(ZONE))));
            return n == null ? null : ISO.format(n.toInstant());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code now} cron'un tetik dakikasında mı (dakikanın başından bu yana bir tetik geçti). */
    static boolean fireMinute(String cron, Instant now) {
        try {
            ZonedDateTime t = now.atZone(ZoneId.of(ZONE));
            ZonedDateTime from = t.truncatedTo(ChronoUnit.MINUTES).minusSeconds(1);
            ZonedDateTime n = CronExpression.parse(cron).next(from);
            return n != null && !n.isAfter(t.truncatedTo(ChronoUnit.MINUTES).plusSeconds(59));
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Yardımcılar ───────────────────────────────────────────────────────────────────

    private boolean stopping() {
        if (closing.get()) return true;
        try {
            return scheduler != null && scheduler.sideJobsStopping();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean muted() {
        try {
            return maintenance != null && maintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private RunResult record(String trigger, String actor, String status, String outcome, String error) {
        AdAccountSyncRun r = new AdAccountSyncRun();
        r.setStartedAt(ISO.format(Instant.now(clock)));
        r.setFinishedAt(r.getStartedAt());
        r.setStatus(status);
        r.setOutcome(outcome);
        r.setTriggerKind(trigger);
        r.setTriggeredBy(clip(actor, 120));
        r.setPod(clip(SchedulerService.hostname(), 120));
        r.setError(clip(error, 300));
        try {
            r = runs.save(r);
            runs.markNotifyNone(r.getId());
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi turu kaydedilemedi: {}", e.toString());
        }
        return new RunResult(r.getId(), status, outcome, 0, 0, 0, 0);
    }

    private RunResult finish(AdAccountSyncRun run, String status, String outcome, String error) {
        run.setStatus(status);
        run.setOutcome(outcome);
        run.setFinishedAt(ISO.format(Instant.now(clock)));
        run.setError(clip(error, 300));
        try {
            runs.save(run);
            if (!AdAccountSyncRun.DONE.equals(status)) runs.markNotifyNone(run.getId());
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi turu sonuçlanamadı (run {}): {}", run.getId(), e.toString());
        }
        int affected = n(run.getDisabledCount()) + n(run.getNotFoundCount()) + n(run.getExpiredCount());
        return new RunResult(run.getId(), status, outcome, n(run.getLdapUsers()), affected, n(run.getDeactivatedCount()),
                n(run.getDriftCount()));
    }

    void saveLog(String name, String to, String subject, String role, String status) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(clip(name == null ? "" : name, 255));
            n.setRecipientEmail(to);
            n.setRecipientRole(role);
            n.setSubject(clip(subject, 500));
            n.setEmailStatus(clip(status, 250));
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            n.setEmailFrom(email.getEmailFrom());
            logs.save(n);
        } catch (RuntimeException e) {
            log.warn("AD eşitlemesi bildirim günlüğü yazılamadı: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> parseList(String raw) {
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        try {
            return json.readValue(raw, new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private String toJson(Collection<?> v) {
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static int n(Integer v) { return v == null ? 0 : v; }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
