package com.sitemonitor.service.noise;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AlertKeyOwnershipService;
import com.sitemonitor.service.AlertLiveContextService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.MaintenanceService;
import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.AlertNoiseMails;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bakım sonu doğrulaması ve özeti (İ2 §10, 2026-12-03). Bakım penceresi formundaki "Bitişte doğrula ve özet gönder"
 * seçeneği (pencere başına, VARSAYILAN KAPALI; {@code maintenance_windows.verify_at_end}) açıksa, pencerenin her oluşumu
 * bittiğinde:
 *
 * <ol>
 *   <li>oluşum {@code maintenance_end_checks} satırıyla sahiplenilir (benzersiz {@code uk_mec_window_end}; iki pod / iki tur
 *       aynı oluşumu iki kez işlemez) ve hedef izlemelerin küme vadesi sıfırlanır — sonraki tarama tikinde hemen kontrol
 *       edilirler ({@link SchedulerService#forceMonitorDue}; planlı izlemelerde planın koşusu geçerli);</li>
 *   <li>bitişten {@link #SUMMARY_DELAY_MS} sonra her hedefin bitişten SONRAKİ son kontrolü okunur (sağlıklı / sorunlu /
 *       henüz kontrol edilmedi) ve pencereyi açan kişiye + sahip takımın adresine TEK özet e-posta, takıma push gider.</li>
 * </ol>
 *
 * İş yalnız TARAMA LİDERİNDE koşar (vade önbelleği liderindir) ve {@code scheduler_lock} {@value #LOCK} altında. Her karar bir
 * {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği 0). Otuz dakikadan eski SENDING satırı UNKNOWN olur,
 * yeniden gönderilmez. Sistem bakımı susturması açıkken özet gönderilmez (iz bırakır); susturma bitip telafisi beklenirken özet
 * bekler. Bitişin üzerinden {@link #LOOKBACK_MS} geçmiş oluşum (pod'lar kapalıydı) işlenmez.
 *
 * <p><b>Kapsam (inceleme 2026-12-03 ORTA-8):</b> özet yalnız pencerenin SAHİP takımının ETKİN izlemelerini listeler (sahipsiz
 * pencerede yalnız takımsız izlemeler) — aynı hedef anahtarını taşıyan başka takımın izlemesi ve açık alarmı özete girmez
 * (özet takım posta kutusuna gider). Duraklatılmış izleme "bekliyor" sayılmaz, listede olmaz (yalnız sayısı yazılır); son
 * kontrolü okunamayan izleme "okunamadı" durumundadır, "bekliyor" değil.
 */
@Slf4j
@Service
public class MaintenanceEndVerifier {

    public static final String TRIGGER = "MAINTENANCE_VERIFY";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "maintenance-end-verify";
    static final long SUMMARY_DELAY_MS = 5L * 60 * 1000;
    static final long LOOKBACK_MS = 2L * 60 * 60 * 1000;
    static final long STALE_MS = 30L * 60 * 1000;
    static final int MAX_MONITORS = 200;
    static final int MAIL_ROWS = 50;
    static final int PRUNE_DAYS = 90;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    /** Bitişte zorla kontrol edilen ve özette listelenen aileler (sertifika saatlik taramada, alan adı günlük, nabız sinyal bekler). */
    static final Set<String> VERIFIED_FAMILIES =
            Set.of("http", "keyword", "ping", "port", "dns", "page", "pagespeed", "scripted", "dbquery");

    public static final String ST_WAITING = "WAITING";
    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String SKIP_WINDOW_GONE = "SKIPPED: bakım penceresi silindi — doğrulama özeti gönderilmedi";
    static final String SKIP_OPTION_OFF = "SKIPPED: bitişte doğrulama seçeneği kapatıldı — özet gönderilmedi";
    static final String SKIP_MUTED = "SKIPPED: sistem bakımı — bakım sonu doğrulama özeti gönderilmedi";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — bakım sonu özetini gönderen pod yarıda durdu; yeniden gönderilmedi";

    static final String SQL_CLAIM =
            "INSERT INTO maintenance_end_checks (window_id, occurrence_end, state, summary_due_at, claimed_at, claimed_by) "
            + "VALUES (?, ?, 'WAITING', ?, ?, ?)";
    static final String SQL_DUE =
            "SELECT id, window_id, occurrence_end FROM maintenance_end_checks WHERE state = 'WAITING' AND summary_due_at <= ? "
            + "ORDER BY id FETCH FIRST 50 ROWS ONLY";
    static final String SQL_SEND_CLAIM =
            "UPDATE maintenance_end_checks SET state = 'SENDING', claimed_at = ?, claimed_by = ? WHERE id = ? AND state = 'WAITING'";
    static final String SQL_FINISH =
            "UPDATE maintenance_end_checks SET state = ?, counts = ?, detail = ?, finished_at = ? "
            + "WHERE id = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE =
            "SELECT id, claimed_at FROM maintenance_end_checks WHERE state = 'SENDING' AND claimed_at < ? FETCH FIRST 50 ROWS ONLY";
    static final String SQL_STALE_CLOSE =
            "UPDATE maintenance_end_checks SET state = 'UNKNOWN', detail = ?, finished_at = ? "
            + "WHERE id = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_PRUNE = "DELETE FROM maintenance_end_checks WHERE occurrence_end < ?";
    static final String SQL_ANY_CHECK = "SELECT id FROM maintenance_end_checks FETCH FIRST 1 ROWS ONLY";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final MaintenanceWindowRepository windows;
    private final MaintenanceService maintenance;
    private final AlertKeyOwnershipService keyOwnership;
    private final AlertLiveContextService liveContext;
    private final AlertEventRepository alertRepo;
    private final TeamRepository teamRepo;
    private final AppUserRepository userRepo;
    private final EscalationService escalation;
    private final EmailNotificationService email;
    private final NotificationLogRepository notificationLogRepo;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.maintenance.verify-tick-ms:60000}")
    private long tickMs = 60_000L;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;
    @Autowired(required = false) private com.sitemonitor.repository.CertificateInventoryRepository inventoryRepo;

    public MaintenanceEndVerifier(JdbcTemplate jdbc, AppSettingsService appSettings, MaintenanceWindowRepository windows,
                                  MaintenanceService maintenance, AlertKeyOwnershipService keyOwnership,
                                  AlertLiveContextService liveContext, AlertEventRepository alertRepo, TeamRepository teamRepo,
                                  AppUserRepository userRepo, EscalationService escalation, EmailNotificationService email,
                                  NotificationLogRepository notificationLogRepo, ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.windows = windows;
        this.maintenance = maintenance;
        this.keyOwnership = keyOwnership;
        this.liveContext = liveContext;
        this.alertRepo = alertRepo;
        this.teamRepo = teamRepo;
        this.userRepo = userRepo;
        this.escalation = escalation;
        this.email = email;
        this.notificationLogRepo = notificationLogRepo;
        this.scheduler = scheduler;
    }

    void setPush(UserPushService p) { this.push = p; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }
    void setInventoryRepo(com.sitemonitor.repository.CertificateInventoryRepository r) { this.inventoryRepo = r; }

    /** Pencerenin kapsamındaki izleme mi: sahip takımınki (sahipsiz pencerede takımsız). */
    static boolean inScope(Long ownerTeam, Long monitorTeam) {
        return ownerTeam != null ? ownerTeam.equals(monitorTeam) : monitorTeam == null;
    }

    /** Tur sonucu. */
    public record Result(int claimed, int forced, int summaries, int stale) { }

    @Scheduled(initialDelayString = "${site.monitor.maintenance.verify-initial-delay-ms:180000}",
            fixedDelayString = "${site.monitor.maintenance.verify-tick-ms:60000}")
    public void scheduledRun() {
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping() || !s.sweepLeaderHint()) return;
        // Ucuz ön kapı (inceleme 2026-12-03, DÜŞÜK-4): doğrulamalı pencere ve bekleyen satır yoksa kilit alınmaz.
        if (!hasWork()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(30_000L, tickMs), body))) body.run();
    }

    /** Tur gerekiyor mu: etkin doğrulamalı pencere ya da herhangi bir doğrulama satırı var mı. Okuma hatası = gerekiyor. */
    boolean hasWork() {
        try {
            return windows.existsByVerifyAtEndTrueAndActiveTrue() || !jdbc.queryForList(SQL_ANY_CHECK).isEmpty();
        } catch (RuntimeException e) {
            return true;
        }
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now(), s));
        } catch (RuntimeException e) {
            log.warn("Bakım sonu doğrulama turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    /** Kilit altında bir tur: biten oluşumları sahiplen + izlemeleri zorla, vadesi gelen özetleri gönder. */
    public Result runOnce(Instant now, SchedulerService s) {
        int stale = expireStale(now);
        int claimed = 0, forced = 0;
        List<MaintenanceWindow> verifyWindows = windows.findByVerifyAtEndTrueAndActiveTrue();
        for (MaintenanceWindow w : verifyWindows) {
            if (Boolean.TRUE.equals(w.getAllMonitors())) continue;   // kayıtta reddedilir; elle yazılmış eski kayda karşı
            for (Instant[] occ : maintenance.occurrencesBetween(w, now.minusMillis(LOOKBACK_MS), now, 10)) {
                Instant end = occ[1];
                if (end.isAfter(now) || !end.isAfter(now.minusMillis(LOOKBACK_MS))) continue;
                if (!claim(w.getId(), end, now)) continue;
                claimed++;
                forced += forceTargets(w, s);
                log.info("Bakım sonu doğrulaması: '{}' penceresinin {} bitişi — hedefler yeniden kontrole alındı, özet {} dk sonra",
                        w.getName(), ISO.format(end), SUMMARY_DELAY_MS / 60_000);
            }
        }
        int summaries = 0;
        // Susturma bitti ama telafisi bekleniyor (inceleme 2026-12-03 ORTA-3): özet bekler, satır WAITING kalır.
        boolean holdSummaries = !muted() && held();
        for (Map<String, Object> r : holdSummaries ? List.<Map<String, Object>>of() : jdbc.queryForList(SQL_DUE, ISO.format(now))) {
            Long id = ((Number) r.get("id")).longValue();
            Long windowId = r.get("window_id") instanceof Number n ? n.longValue() : null;
            String end = String.valueOf(r.get("occurrence_end"));
            String claimAt = ISO.format(now);
            if (jdbc.update(SQL_SEND_CLAIM, claimAt, SchedulerService.instanceId(), id) != 1) continue;
            String[] out;
            try {
                out = summarize(windowId, end);
            } catch (RuntimeException e) {
                log.warn("Bakım sonu özeti hazırlanamadı (doğrulama #{}): {}", id, e.toString());
                String st = "FAILED: özet hazırlanamadı (" + e.getClass().getSimpleName() + ")";
                saveLog("-", List.of(), "Bakım sonu doğrulaması", st);
                out = new String[]{ST_FAILED, null, st};
            }
            finish(id, claimAt, out[0], out[1], out[2], ISO.format(now));
            summaries++;
        }
        prune(now);
        return new Result(claimed, forced, summaries, stale);
    }

    boolean claim(Long windowId, Instant end, Instant now) {
        try {
            return jdbc.update(SQL_CLAIM, windowId, ISO.format(end), ISO.format(end.plusMillis(SUMMARY_DELAY_MS)),
                    ISO.format(now), SchedulerService.instanceId()) == 1;
        } catch (DataIntegrityViolationException e) {
            return false;
        }
    }

    /** Hedef izlemelerin vadesi sıfırlanır — sonraki tikte kontrol edilirler. */
    private int forceTargets(MaintenanceWindow w, SchedulerService s) {
        int n = 0;
        try {
            for (AlertKeyOwnershipService.KeyMonitor m : keyOwnership.monitorsOn(maintenance.targetsOf(w), MAX_MONITORS)) {
                if (!VERIFIED_FAMILIES.contains(m.type()) || m.id() == null) continue;
                if (!inScope(w.getTeamId(), m.teamId()) || Boolean.FALSE.equals(m.active())) continue;
                if (s != null && s.forceMonitorDue(m.type(), m.id())) n++;
            }
        } catch (RuntimeException e) {
            log.warn("Bakım sonu doğrulaması: '{}' hedefleri okunamadı — izlemeler normal sıralarında kontrol edilir: {}",
                    w.getName(), e.toString());
        }
        return n;
    }

    /** Özet: [state, counts, detail]. */
    String[] summarize(Long windowId, String occurrenceEnd) {
        MaintenanceWindow w = windowId == null ? null : windows.findById(windowId).orElse(null);
        if (w == null) {
            saveLog("-", List.of(), "Bakım sonu doğrulaması", SKIP_WINDOW_GONE);
            return new String[]{ST_SKIPPED, null, SKIP_WINDOW_GONE};
        }
        String windowName = w.getName();
        if (!Boolean.TRUE.equals(w.getVerifyAtEnd())) {
            saveLog(windowName, List.of(), "Bakım sonu doğrulaması: " + windowName, SKIP_OPTION_OFF);
            return new String[]{ST_SKIPPED, null, SKIP_OPTION_OFF};
        }
        List<String> keys = maintenance.targetsOf(w);
        Long ownerTeam = w.getTeamId();
        List<AlertNoiseMails.VerifyRow> rows = new ArrayList<>();
        int paused = 0;
        for (AlertKeyOwnershipService.KeyMonitor m : keyOwnership.monitorsOn(keys, MAX_MONITORS)) {
            if (!VERIFIED_FAMILIES.contains(m.type()) || m.id() == null) continue;
            if (!inScope(ownerTeam, m.teamId())) continue;           // başka takımın izlemesi özete girmez
            if (Boolean.FALSE.equals(m.active())) { paused++; continue; }   // duraklatılmış: kontrol edilmez, "bekliyor" değil
            String state = "unchecked";
            String checkedAt = null;
            try {
                Map<String, Object> last = liveContext.lastCheck(m.type(), m.id());
                checkedAt = last == null ? null : (String) last.get("last_check_at");
                if (checkedAt != null && checkedAt.compareTo(occurrenceEnd) > 0) {
                    Object st = last.get("status");
                    if ("up".equals(st)) state = "healthy";
                    else if ("down".equals(st) || "warn".equals(st)) state = "failing";
                }
            } catch (RuntimeException e) {
                state = "unreadable";   // okunamadı — "henüz kontrol edilmedi" denmez
                checkedAt = null;
                log.debug("Bakım sonu doğrulaması: {} #{} son kontrolü okunamadı", m.type(), m.id());
            }
            rows.add(new AlertNoiseMails.VerifyRow(m.name() == null ? m.key() : m.name(), MonitorTypeCatalog.label(m.type()),
                    state, checkedAt));
        }
        int openAlarms = openAlarmsInScope(keys, ownerTeam);
        long healthy = rows.stream().filter(r -> "healthy".equals(r.state())).count();
        long failing = rows.stream().filter(r -> "failing".equals(r.state())).count();
        long unreadable = rows.stream().filter(r -> "unreadable".equals(r.state())).count();
        long unchecked = rows.size() - healthy - failing - unreadable;
        String counts = formatCounts(rows.size(), healthy, failing, unchecked, openAlarms, unreadable, paused);
        String subject = AlertNoiseMails.verifySubject(windowName, (int) failing, (int) unchecked, (int) unreadable);
        if (muted()) {
            saveLog(windowName, List.of(), subject, SKIP_MUTED);
            return new String[]{ST_SKIPPED, counts, SKIP_MUTED};
        }
        List<String> recipients = new ArrayList<>();
        String teamName = null;
        if (w.getCreatedBy() != null) {
            try {
                AppUser u = userRepo.findByUsernameAndActiveTrue(w.getCreatedBy()).orElse(null);
                if (u != null && u.getEmail() != null && !u.getEmail().isBlank()) recipients.add(u.getEmail().trim());
            } catch (RuntimeException e) {
                log.debug("Bakım sonu doğrulaması: pencereyi açan kişi okunamadı: {}", e.toString());
            }
        }
        if (w.getTeamId() != null) {
            try {
                Team t = teamRepo.findById(w.getTeamId()).orElse(null);
                teamName = t != null ? t.getName() : null;
                if (t == null || !Boolean.FALSE.equals(t.getActive())) {
                    for (String e : escalation.teamEmailsForMonitor(w.getTeamId(), null)) {
                        if (e != null && !e.isBlank() && recipients.stream().noneMatch(x -> x.equalsIgnoreCase(e.trim()))) {
                            recipients.add(e.trim());
                        }
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Bakım sonu doğrulaması: takım {} alıcıları okunamadı: {}", w.getTeamId(), e.toString());
            }
        }
        String status;
        boolean delivered = false, failed = false;
        if (recipients.isEmpty()) {
            status = SKIP_NO_RECIPIENT;
        } else {
            List<AlertNoiseMails.VerifyRow> mailRows = new ArrayList<>(rows);
            mailRows.sort((a, b) -> rank(a.state()) - rank(b.state()));
            int omitted = Math.max(0, mailRows.size() - MAIL_ROWS);
            if (omitted > 0) mailRows = mailRows.subList(0, MAIL_ROWS);
            MailDoc.Mail mail = AlertNoiseMails.verifySummary(windowName, occurrenceEnd, mailRows, openAlarms, omitted, paused,
                    safeAppUrl());
            status = email.sendHtml(recipients.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            delivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            failed = status == null || status.startsWith("FAILED");
            log.info("Bakım sonu özeti: pencere='{}' alıcı={} durum={} ({})", windowName, SecretMask.maskEmails(recipients), status, counts);
        }
        int queued = 0;
        if (push != null && w.getTeamId() != null) {
            try {
                String msg = windowName + " bakımı bitti — " + healthy + " sağlıklı, " + failing + " sorunlu, " + unchecked + " bekliyor"
                        + (unreadable > 0 ? ", " + unreadable + " okunamadı" : "");
                String msgEn = windowName + " maintenance ended — " + healthy + " healthy, " + failing + " failing, "
                        + unchecked + " pending" + (unreadable > 0 ? ", " + unreadable + " unreadable" : "");
                Map<String, Object> pr = push.enqueueTeamNoticeLocalized(w.getTeamId(), TRIGGER, failing > 0 ? "HIGH" : "WARNING",
                        "MAINTENANCE", windowName, new UserPushService.LocalizedText(msg, msgEn),
                        "mverify:" + w.getId() + ":" + occurrenceEnd, Set.of());
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
                if (queued > 0) delivered = true;
            } catch (RuntimeException ex) {
                log.warn("Bakım sonu özeti push'u kuyruğa alınamadı (pencere {}): {}", w.getId(), ex.toString());
            }
        }
        String logged = status + (queued > 0 ? " · push " + queued : "");
        saveLog(teamName != null ? teamName : windowName, recipients, subject, logged);
        String state = delivered ? (failed ? ST_PARTIAL : ST_SENT) : failed ? ST_FAILED : ST_SKIPPED;
        return new String[]{state, counts, logged};
    }

    private static int rank(String state) {
        return "failing".equals(state) ? 0 : "unreadable".equals(state) ? 1 : "unchecked".equals(state) ? 2 : 3;
    }

    /**
     * Kapsamdaki açık alarm sayısı (ORTA-8): hedef anahtarlardaki açık alarmlardan sahip takımı pencerenin sahibi olanlar
     * ({@link com.sitemonitor.service.AlertOwnership}); sahipsiz pencerede sahipsiz alarmlar. Okunamazsa {@code -1}.
     */
    int openAlarmsInScope(List<String> keys, Long ownerTeam) {
        if (keys == null || keys.isEmpty()) return 0;
        try {
            Map<String, com.sitemonitor.model.CertificateInventory> inv = new java.util.HashMap<>();
            int n = 0;
            for (com.sitemonitor.model.AlertEvent e : alertRepo.findTop500ByResolvedFalseAndDomainIn(keys)) {
                Set<Long> owners;
                if (inventoryRepo != null && e.getDomain() != null && com.sitemonitor.service.AlertOwnership.routesLikeInventory(e)) {
                    com.sitemonitor.model.CertificateInventory ci = inv.computeIfAbsent(e.getDomain(),
                            d -> inventoryRepo.findByDomain(d).orElse(null));
                    owners = com.sitemonitor.service.AlertOwnership.ownerTeamIds(e, ci == null ? null : ci.getTeamId(),
                            ci == null ? null : ci.getUgTeamId());
                } else {
                    owners = com.sitemonitor.service.AlertOwnership.ownerTeamIds(e, null, null);
                }
                if (ownerTeam != null ? owners.contains(ownerTeam) : owners.isEmpty()) n++;
            }
            return n;
        } catch (RuntimeException e) {
            log.debug("Bakım sonu doğrulaması: açık alarm sayısı okunamadı: {}", e.toString());
            return -1;   // bilinmiyor — postada not yazılmaz, ekranda "—"
        }
    }

    /**
     * Sayıların saklama biçimi (dil bağımsız, ekran kendi dilinde yazar): {@code t=5;h=3;f=1;u=1;a=2;x=0;p=1} — toplam,
     * sağlıklı, sorunlu, bekleyen (bitişten sonra henüz kontrol edilmemiş), açık alarm, son kontrolü okunamayan, listelenmeyen
     * duraklatılmış izleme. Açık alarm okunamazsa {@code a=-1}.
     */
    static String formatCounts(long total, long healthy, long failing, long unchecked, long openAlarms, long unreadable,
                               long paused) {
        return "t=" + total + ";h=" + healthy + ";f=" + failing + ";u=" + unchecked + ";a=" + openAlarms
                + ";x=" + unreadable + ";p=" + paused;
    }

    static String formatCounts(long total, long healthy, long failing, long unchecked, long openAlarms) {
        return formatCounts(total, healthy, failing, unchecked, openAlarms, 0, 0);
    }

    /** {@link #formatCounts} → {@code {total, healthy, failing, unchecked, open_alarms}}; okunamayan / eski biçim → {@code null}. */
    public static Map<String, Long> parseCounts(String counts) {
        if (counts == null || counts.isBlank() || counts.length() > 255) return null;
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        for (String part : counts.split(";", 8)) {
            int eq = part.indexOf('=');
            if (eq <= 0) return null;
            String k = switch (part.substring(0, eq)) {
                case "t" -> "total";
                case "h" -> "healthy";
                case "f" -> "failing";
                case "u" -> "unchecked";
                case "a" -> "open_alarms";
                case "x" -> "unreadable";
                case "p" -> "paused";
                default -> null;
            };
            if (k == null) continue;
            try {
                long v = Long.parseLong(part.substring(eq + 1).trim());
                out.put(k, k.equals("open_alarms") && v < 0 ? null : v);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out.containsKey("total") ? out : null;
    }

    private void finish(Long id, String claimedAt, String state, String counts, String detail, String finishedAt) {
        try {
            jdbc.update(SQL_FINISH, state, clip(counts, LOG_FIELD_MAX), clip(detail, LOG_FIELD_MAX), finishedAt, id, claimedAt);
        } catch (RuntimeException e) {
            log.warn("Bakım sonu doğrulaması sonucu yazılamadı (#{}): {}", id, e.toString());
        }
    }

    void saveLog(String recipientName, Collection<String> recipients, String subject, String status) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now()));
            n.setRecipientName(recipientName);
            n.setRecipientEmail(clip(String.join(", ", recipients), LOG_FIELD_MAX));
            n.setRecipientRole("COMBINED");
            n.setSubject(subject);
            n.setEmailStatus(clip(status, LOG_FIELD_MAX));
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            n.setEmailFrom(email.getEmailFrom());
            notificationLogRepo.save(n);
        } catch (RuntimeException e) {
            log.warn("Bakım sonu doğrulaması günlük satırı yazılamadı: {}", e.getMessage());
        }
    }

    int expireStale(Instant now) {
        int n = 0;
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_STALE, ISO.format(now.minusMillis(STALE_MS)));
        } catch (RuntimeException e) {
            log.debug("Bakım sonu doğrulaması yarım talep taraması okunamadı: {}", e.toString());
            return 0;
        }
        for (Map<String, Object> r : rows) {
            if (jdbc.update(SQL_STALE_CLOSE, STATUS_RESULT_UNKNOWN, ISO.format(now), r.get("id"), r.get("claimed_at")) == 1) {
                n++;
                saveLog("-", List.of(), "Bakım sonu doğrulaması #" + r.get("id"), STATUS_RESULT_UNKNOWN);
            }
        }
        if (n > 0) log.warn("Bakım sonu doğrulaması: {} yarıda kalmış özet UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    private void prune(Instant now) {
        try {
            jdbc.update(SQL_PRUNE, ISO.format(now.minus(PRUNE_DAYS, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            log.debug("Bakım sonu doğrulaması budaması yapılamadı: {}", e.toString());
        }
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsMuted(); } catch (RuntimeException e) { return false; }
    }

    /** Susturma sürüyor ya da bitip telafisi bekleniyor mu (inceleme 2026-12-03 ORTA-3). */
    private boolean held() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsHeld(); } catch (RuntimeException e) { return false; }
    }

    private String safeAppUrl() {
        try { return appSettings.getString("site.monitor.app.base-url", ""); } catch (RuntimeException e) { return ""; }
    }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }

    /** Test kolaylığı: süre sabitinin dakika karşılığı. */
    static long summaryDelayMinutes() { return Duration.ofMillis(SUMMARY_DELAY_MS).toMinutes(); }
}
