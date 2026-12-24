package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.UserPushDeliveryRepository;
import com.sitemonitor.service.AlertOwnership;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.MaintenanceService;
import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.StormService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.WebhookService;
import com.sitemonitor.service.mail.AlertNoiseMails;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kimseye ulaşmayan alarm için güvenlik ağı (İ2 §11, 2026-12-03; VARSAYILAN KAPALI). Kullanıcı kararı: hiçbir kanaldan
 * (e-posta, push, webhook, 7/24) teslim edilmemiş YÜKSEK / KRİTİK alarm → sahip takımın lideri + o anki nöbetçisi; ikisi de
 * yoksa global yöneticiler. ALARM BAŞINA BİR KEZ. Sahipsiz alarm (takım yok) ağa girmez — "sahipsiz alarm hiçbir şey göndermez"
 * kuralı korunur (karar satırı yazılır).
 *
 * <ul>
 *   <li><b>Aday:</b> açık, onaysız, seviyesi eşik ve üstü, {@code grace} dakikadan eski (en çok {@link #LOOKBACK_HOURS} saat),
 *       titreşim freninin bilerek susturmadığı ve ağa henüz girmemiş alarm; son bildirim girişimi de ({@code last_re_alert_at})
 *       {@code grace} dakikadan eski olmalı (girişimin sonucu henüz yazılmamış olabilir).</li>
 *   <li><b>Bekle (satır yok):</b> ilk bildirimi tamamlanmamış, aktif fırtına üyesi, bakım penceresinde, e-postası kuyrukta
 *       (421 yeniden denemesi), sessiz saat özetini bekleyen, push'u bir saatten kısa süredir PENDING alarm; sistem bakımı
 *       susturması açıkken ya da bitip telafisi beklenirken tur hiç sahiplenmez (telafi ertelenen ilk bildirimleri gönderir).
 *       Adaylar imleçle sayfalanır: bekleyenler sonrakileri aç bırakmaz.</li>
 *   <li><b>Bilerek kapalı kanal:</b> izlemenin e-postası VE push'u kapalıysa ({@code mail_disabled} + {@code push_disabled})
 *       ağ tetiklenmez — "kimse duymadı" değil, "kimse duymasın" kararıdır; karar satırı bir kez yazılır.</li>
 *   <li><b>Teslim edildi:</b> herhangi bir SENT e-posta / webhook satırı (sahiplenme bildirimi, otomatik yükseltme ve ağ
 *       satırları hariç) ya da SENT push → {@code DELIVERED} işareti (bildirim yok; aday listesi küçük kalır).</li>
 *   <li><b>Tek sefer:</b> {@code alert_unreached_notices} satırı gönderimden ÖNCE INSERT ile sahiplenilir (benzersiz
 *       {@code uk_aun_alert}); iş {@code scheduler_lock} {@value #LOCK} altında. On dakikadan eski SENDING → UNKNOWN + iz,
 *       YENİDEN GÖNDERİLMEZ.</li>
 *   <li><b>İz:</b> her karar alarm kimliğiyle bir {@code notification_logs} satırı (tetik {@value #TRIGGER}); bu satırlar
 *       alarmın teslimi sayılmaz.</li>
 * </ul>
 * Push kişisel tercih süzgecinden GEÇMEZ (güvenlik ağı; opt-out uygulanır) — haftalık rapor müdür push'u gibi.
 */
@Slf4j
@Service
public class UnreachedAlertNet {

    public static final String TRIGGER = "UNREACHED_NET";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "alert-unreached-net";
    static final int LOOKBACK_HOURS = 48;
    static final int BATCH = 200;
    static final long STALE_MS = 10L * 60 * 1000;
    static final long PUSH_PENDING_MAX_MS = 60L * 60 * 1000;
    static final int MAX_REASONS = 5;
    static final int PRUNE_DAYS = 90;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_DELIVERED = "DELIVERED";
    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    public static final String AUD_LEADER_ONCALL = "LEADER_ONCALL";
    public static final String AUD_GLOBAL_ADMINS = "GLOBAL_ADMINS";

    static final String SKIP_OWNERLESS = "SKIPPED: sahipsiz alarm — kimseye ulaşmayan alarm ağına girmez";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: kimseye ulaşmayan alarm — lider, nöbetçi ve global yönetici yok";
    static final String SKIP_CHANNELS_OFF =
            "SKIPPED: izlemenin e-posta ve push bildirimleri bilerek kapalı — kimseye ulaşmayan alarm ağı tetiklenmedi";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — ulaşmayan alarm bildirimini gönderen pod yarıda durdu; yeniden gönderilmedi";

    /** Alarmın teslimi sayılmayan tetikler (karar / ağ satırları). */
    static final Set<String> IGNORED_TRIGGERS = Set.of("ACK_NOTICE", TRIGGER, "AUTO_RAISE");

    static final String SQL_CLAIM =
            "INSERT INTO alert_unreached_notices (alert_event_id, state, claimed_at, claimed_by, created_at) "
            + "VALUES (?, 'SENDING', ?, ?, ?)";
    static final String SQL_MARK_DELIVERED =
            "INSERT INTO alert_unreached_notices (alert_event_id, state, finished_at, created_at) VALUES (?, 'DELIVERED', ?, ?)";
    static final String SQL_FINISH =
            "UPDATE alert_unreached_notices SET state = ?, audience = ?, detail = ?, finished_at = ? "
            + "WHERE alert_event_id = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE =
            "SELECT alert_event_id, claimed_at FROM alert_unreached_notices WHERE state = 'SENDING' AND claimed_at < ? "
            + "FETCH FIRST 100 ROWS ONLY";
    static final String SQL_STALE_CLOSE =
            "UPDATE alert_unreached_notices SET state = 'UNKNOWN', detail = ?, finished_at = ? "
            + "WHERE alert_event_id = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_PRUNE = "DELETE FROM alert_unreached_notices WHERE created_at < ?";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    /** Aday imleci (pod belleği; createdAt + id). Sayfa tam dolmadıysa başa döner. */
    /** Sayfa boyu (testlerde küçültülür). */
    int batch = BATCH;
    private volatile String cursorTs = "";
    private volatile long cursorId = 0L;

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final AlertEventRepository alertRepo;
    private final NotificationLogRepository notificationLogRepo;
    private final UserPushDeliveryRepository pushRepo;
    private final AppUserRepository userRepo;
    private final TeamRepository teamRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final EmailNotificationService email;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.alerts.unreached-net.tick-ms:60000}")
    private long tickMs = 60_000L;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;
    @Autowired(required = false) private OnCallService onCall;
    @Autowired(required = false) private StormService storms;
    @Autowired(required = false) private MaintenanceService maintenance;

    public UnreachedAlertNet(JdbcTemplate jdbc, AppSettingsService appSettings, AlertEventRepository alertRepo,
                             NotificationLogRepository notificationLogRepo, UserPushDeliveryRepository pushRepo,
                             AppUserRepository userRepo, TeamRepository teamRepo, CertificateInventoryRepository inventoryRepo,
                             EmailNotificationService email, ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.alertRepo = alertRepo;
        this.notificationLogRepo = notificationLogRepo;
        this.pushRepo = pushRepo;
        this.userRepo = userRepo;
        this.teamRepo = teamRepo;
        this.inventoryRepo = inventoryRepo;
        this.email = email;
        this.scheduler = scheduler;
    }

    void setPush(UserPushService p) { this.push = p; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }
    void setOnCall(OnCallService s) { this.onCall = s; }
    void setStorms(StormService s) { this.storms = s; }
    void setMaintenance(MaintenanceService s) { this.maintenance = s; }

    /** Tur sonucu. */
    public record Result(int notified, int delivered, int skipped, int waiting, int stale, boolean off) {
        static Result offResult() { return new Result(0, 0, 0, 0, 0, true); }
    }

    @Scheduled(initialDelayString = "${site.monitor.alerts.unreached-net.initial-delay-ms:200000}",
            fixedDelayString = "${site.monitor.alerts.unreached-net.tick-ms:60000}")
    public void scheduledRun() {
        if (!AlertNoiseSettings.read(appSettings).netEnabled()) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(30_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now()));
        } catch (RuntimeException e) {
            log.warn("Kimseye ulaşmayan alarm ağı turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    // ── Teslim kanıtı (saf) ──────────────────────────────────────────────────────────────────────────────

    public enum Verdict { DELIVERED, WAIT, UNREACHED }

    public record Evidence(Verdict verdict, List<String> reasons) { }

    /**
     * Alarmın bildirim kayıtlarından teslim kararı. {@code logRows} = [alertEventId, emailStatus, webhookStatus, trigger],
     * {@code pushRows} = [alertEventId, status, createdAt]. Herhangi bir SENT → DELIVERED; sonucu henüz belli olmayan
     * (kuyrukta e-posta, sessiz saat özeti, taze PENDING push) → WAIT; aksi UNREACHED + nedenler (en çok {@link #MAX_REASONS}).
     */
    public static Evidence evaluate(List<Object[]> logRows, List<Object[]> pushRows, Instant now) {
        boolean wait = false, quietDeferred = false, digestSeen = false;
        Set<String> reasons = new LinkedHashSet<>();
        for (Object[] r : logRows == null ? List.<Object[]>of() : logRows) {
            String trigger = str(r, 3);
            if (trigger != null && IGNORED_TRIGGERS.contains(trigger)) continue;
            String es = str(r, 1), ws = str(r, 2);
            if (es != null && es.startsWith("SENT")) return new Evidence(Verdict.DELIVERED, List.of());
            // 202 "ACCEPTED" (Teams Workflows) da teslime verildi sayılır — akış çalışmadan döner ama alarm kanala ulaştı.
            if (ws != null && (ws.startsWith("SENT") || WebhookService.handedOver(ws))) return new Evidence(Verdict.DELIVERED, List.of());
            if (es != null && es.startsWith("QUEUED")) wait = true;
            if ("QUIET_HOURS".equals(trigger)) quietDeferred = true;
            if ("QUIET_DIGEST".equals(trigger)) digestSeen = true;
            if (es != null && !es.isBlank()) reasons.add("E-posta: " + clip(es, 120));
            if (ws != null && !ws.isBlank() && !"SKIPPED".equals(ws)) reasons.add("Webhook: " + clip(ws, 120));
        }
        for (Object[] r : pushRows == null ? List.<Object[]>of() : pushRows) {
            String st = str(r, 1);
            if (st == null) continue;
            if ("SENT".equals(st)) return new Evidence(Verdict.DELIVERED, List.of());
            if ("PENDING".equals(st) || "QUEUED".equals(st)) {
                Instant at = parse(str(r, 2));
                if (at == null || Duration.between(at, now).toMillis() < PUSH_PENDING_MAX_MS) wait = true;
                else reasons.add("Push: teslim bekliyor (bir saatten uzun)");
                continue;
            }
            reasons.add("Push: " + st);
        }
        if (quietDeferred && !digestSeen) wait = true;
        if (wait) return new Evidence(Verdict.WAIT, List.of());
        List<String> out = new ArrayList<>(reasons);
        if (out.isEmpty()) out.add("Bildirim kaydı yok");
        return new Evidence(Verdict.UNREACHED, out.size() > MAX_REASONS ? out.subList(0, MAX_REASONS) : out);
    }

    // ── Tur ──────────────────────────────────────────────────────────────────────────────────────────────

    public Result runOnce(Instant now) {
        AlertNoiseSettings.Config cfg = AlertNoiseSettings.read(appSettings);
        if (!cfg.netEnabled()) return Result.offResult();
        if (held()) {
            log.debug("Kimseye ulaşmayan alarm ağı: sistem bakımı susturması (ya da telafisi) sürüyor — bu tur sahiplenme yok");
            return Result.offResult();
        }
        int stale = expireStale(now);
        prune(now);
        List<String> levels = "CRITICAL".equals(cfg.netMinLevel()) ? List.of("CRITICAL") : List.of("HIGH", "CRITICAL");
        String graceCut = ISO.format(now.minus(cfg.netGraceMinutes(), ChronoUnit.MINUTES));
        String from = ISO.format(now.minus(LOOKBACK_HOURS, ChronoUnit.HOURS));
        List<AlertEvent> candidates = alertRepo.findUnreachedNetCandidates(levels, from, graceCut, cursorTs, cursorId,
                PageRequest.of(0, batch));
        if (candidates.size() < batch) {
            cursorTs = "";
            cursorId = 0L;
        } else {
            AlertEvent last = candidates.get(candidates.size() - 1);
            cursorTs = last.getCreatedAt() == null ? "" : last.getCreatedAt();
            cursorId = last.getId() == null ? 0L : last.getId();
        }
        if (candidates.isEmpty()) return new Result(0, 0, 0, 0, stale, false);

        // Toplu okuma: kayıtlar ve push satırları aday başına sorgu atmadan.
        List<Long> ids = candidates.stream().map(AlertEvent::getId).toList();
        Map<Long, List<Object[]>> logs = new HashMap<>();
        Map<Long, List<Object[]>> pushes = new HashMap<>();
        for (Object[] r : notificationLogRepo.findDeliveryRowsByAlertIds(ids)) {
            if (r[0] instanceof Number n) logs.computeIfAbsent(n.longValue(), k -> new ArrayList<>()).add(r);
        }
        for (Object[] r : pushRepo.findStatusRowsByAlertIds(ids)) {
            if (r[0] instanceof Number n) pushes.computeIfAbsent(n.longValue(), k -> new ArrayList<>()).add(r);
        }
        String appUrl = safeAppUrl();
        int notified = 0, delivered = 0, skipped = 0, waiting = 0;
        for (AlertEvent ev : candidates) {
            try {
                if (ev.getLastReAlertAt() == null || ev.getLastReAlertAt().compareTo(graceCut) > 0) { waiting++; continue; }
                if (ev.getStormId() != null && storms != null && storms.isActive(ev.getStormId())) { waiting++; continue; }
                if (ev.getDomain() != null && maintenance != null && maintenance.isUnderMaintenance(ev.getDomain())) {
                    waiting++;
                    continue;
                }
                Evidence evd = evaluate(logs.getOrDefault(ev.getId(), List.of()), pushes.getOrDefault(ev.getId(), List.of()), now);
                if (evd.verdict() == Verdict.WAIT) { waiting++; continue; }
                if (evd.verdict() == Verdict.DELIVERED) {
                    markDelivered(ev.getId(), now);
                    delivered++;
                    continue;
                }
                String claimedAt = ISO.format(now);
                if (channelsDeliberatelyOff(ev)) {
                    // İzlemenin e-postası VE push'u bilerek kapalı: ağ tetiklenmez; karar bir kez yazılır, aday listesinden çıkar
                    if (!claim(ev.getId(), claimedAt)) continue;
                    saveLog(ev.getId(), "-", List.of(), subjectOf(ev), SKIP_CHANNELS_OFF, "-");
                    finish(ev.getId(), claimedAt, ST_SKIPPED, null, SKIP_CHANNELS_OFF, ISO.format(now));
                    skipped++;
                    continue;
                }
                if (!claim(ev.getId(), claimedAt)) continue;
                String[] out = notify(ev, evd.reasons(), appUrl);
                finish(ev.getId(), claimedAt, out[0], out[1], out[2], ISO.format(now));
                if (ST_SENT.equals(out[0]) || ST_PARTIAL.equals(out[0])) notified++; else skipped++;
            } catch (RuntimeException e) {
                log.warn("Kimseye ulaşmayan alarm ağı: alarm #{} değerlendirilemedi: {}", ev.getId(), e.toString());
            }
        }
        if (notified > 0) log.warn("Kimseye ulaşmayan alarm ağı: {} alarm lider / nöbetçi / yöneticilere bildirildi", notified);
        return new Result(notified, delivered, skipped, waiting, stale, false);
    }

    boolean claim(Long alertId, String claimedAt) {
        try {
            return jdbc.update(SQL_CLAIM, alertId, claimedAt, SchedulerService.instanceId(), claimedAt) == 1;
        } catch (DataIntegrityViolationException e) {
            return false;
        }
    }

    private void markDelivered(Long alertId, Instant now) {
        try {
            jdbc.update(SQL_MARK_DELIVERED, alertId, ISO.format(now), ISO.format(now));
        } catch (DataIntegrityViolationException e) {
            // başka tur / pod işaretledi ya da sahiplendi
        }
    }

    private void finish(Long alertId, String claimedAt, String state, String audience, String detail, String finishedAt) {
        try {
            jdbc.update(SQL_FINISH, state, audience, clip(detail, LOG_FIELD_MAX), finishedAt, alertId, claimedAt);
        } catch (RuntimeException e) {
            log.warn("Kimseye ulaşmayan alarm ağı sonucu yazılamadı (alarm #{}): {}", alertId, e.toString());
        }
    }

    /** Alıcı kişi satırı. */
    record Person(Long id, String username, String displayName, String email, boolean pushOptOut, String lang) { }

    /** Bildirim: [state, audience, detail]. */
    String[] notify(AlertEvent ev, List<String> reasons, String appUrl) {
        Set<Long> owners;
        try {
            owners = AlertOwnership.ownerTeamIds(ev, inventoryRepo);
        } catch (RuntimeException ex) {
            String st = "FAILED: alarm sahipliği okunamadı (" + ex.getClass().getSimpleName() + ")";
            saveLog(ev.getId(), "-", List.of(), subjectOf(ev), st, "-");
            return new String[]{ST_FAILED, null, st};
        }
        if (owners == null || owners.isEmpty()) {
            saveLog(ev.getId(), "-", List.of(), subjectOf(ev), SKIP_OWNERLESS, "-");
            return new String[]{ST_SKIPPED, null, SKIP_OWNERLESS};
        }
        List<String> teamNames = new ArrayList<>();
        Set<Long> personIds = new LinkedHashSet<>();
        for (Long t : owners) {
            Team team = teamRepo.findById(t).orElse(null);
            teamNames.add(team != null && team.getName() != null ? team.getName() : "Takım #" + t);
            if (team != null && !Boolean.FALSE.equals(team.getActive()) && team.getLeaderId() != null) personIds.add(team.getLeaderId());
        }
        if (onCall != null) {
            try {
                for (OnCallService.OnCallPerson p : onCall.currentFor(owners).values()) {
                    if (p != null && p.active() && p.userId() != null) personIds.add(p.userId());
                }
            } catch (RuntimeException e) {
                log.debug("Ulaşmayan alarm ağı: nöbetçi okunamadı: {}", e.toString());
            }
        }
        List<Person> people = personIds.isEmpty() ? List.of() : people(userRepo.findNetRecipientRowsByIds(personIds));
        String audience = AUD_LEADER_ONCALL;
        if (people.isEmpty()) {
            audience = AUD_GLOBAL_ADMINS;
            people = people(userRepo.findActiveGlobalAdminContactRows());
        }
        String subject = AlertNoiseMails.unreachedSubject(ev.getDomain(), ev.getId());
        if (people.isEmpty()) {
            saveLog(ev.getId(), String.join(", ", teamNames), List.of(), subject, SKIP_NO_RECIPIENT, audience);
            return new String[]{ST_SKIPPED, audience, SKIP_NO_RECIPIENT};
        }
        List<String> emails = new ArrayList<>();
        for (Person p : people) {
            if (p.email() != null && !p.email().isBlank() && !emails.contains(p.email().trim())) emails.add(p.email().trim());
        }
        String status;
        boolean delivered = false, failed = false;
        if (emails.isEmpty()) {
            status = "SKIPPED: alıcıların e-posta adresi yok";
        } else {
            MailDoc.Mail mail = AlertNoiseMails.unreached(ev.getId(), ev.getDomain(), ev.getAlertType(), ev.getAlertLevel(),
                    ev.getCreatedAt(), teamNames, reasons, audience, appUrl);
            status = email.sendHtml(emails.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            delivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            failed = status == null || status.startsWith("FAILED");
            log.warn("Kimseye ulaşmayan alarm #{} bildirildi: kitle={} alıcı={} durum={}", ev.getId(), audience,
                    SecretMask.maskEmails(emails), status);
        }
        int queued = 0;
        if (push != null) {
            try {
                List<UserPushService.DirectRecipient> recips = new ArrayList<>();
                for (Person p : people) {
                    if (p.username() != null) recips.add(new UserPushService.DirectRecipient(p.username(), p.displayName(),
                            p.pushOptOut(), p.lang() == null ? "tr" : p.lang()));
                }
                String target = ev.getDomain() == null ? "#" + ev.getId() : ev.getDomain();
                String msg = target + " alarmı (#" + ev.getId() + ") kimseye ulaşmadı — " + AlertNoiseMails.levelWord(ev.getAlertLevel());
                String msgEn = "Alert for " + target + " (#" + ev.getId() + ") reached nobody — " + ev.getAlertLevel();
                Map<String, Object> pr = push.enqueueDirectLocalized(recips, owners.iterator().next(), TRIGGER,
                        ev.getAlertLevel(), MonitorTypeCatalog.typeOfAlert(ev.getAlertType()), target,
                        new UserPushService.LocalizedText(msg, msgEn), "unreached:" + ev.getId());
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
                if (queued > 0) delivered = true;
            } catch (RuntimeException ex) {
                log.warn("Ulaşmayan alarm push'u kuyruğa alınamadı (alarm #{}): {}", ev.getId(), ex.toString());
            }
        }
        String logged = status + (queued > 0 ? " · push " + queued : "");
        List<String> names = people.stream().map(p -> p.displayName() != null ? p.displayName() : p.username()).toList();
        saveLog(ev.getId(), String.join(", ", names), emails, subject, logged, audience);
        String state = delivered ? (failed ? ST_PARTIAL : ST_SENT) : failed ? ST_FAILED : ST_SKIPPED;
        return new String[]{state, audience, logged};
    }

    private static List<Person> people(List<Object[]> rows) {
        List<Person> out = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (Object[] r : rows == null ? List.<Object[]>of() : rows) {
            if (r == null || r.length < 6 || !(r[0] instanceof Number n) || !seen.add(n.longValue())) continue;
            out.add(new Person(n.longValue(), str(r, 1), str(r, 2), str(r, 3), Boolean.TRUE.equals(r[4]), str(r, 5)));
        }
        return out;
    }

    private static String subjectOf(AlertEvent ev) {
        return AlertNoiseMails.unreachedSubject(ev.getDomain(), ev.getId());
    }

    void saveLog(Long alertId, String recipientName, List<String> recipients, String subject, String status, String audience) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(alertId);
            n.setSentAt(ISO.format(Instant.now()));
            n.setRecipientName(recipientName);
            n.setRecipientEmail(clip(String.join(", ", recipients), LOG_FIELD_MAX));
            n.setRecipientRole(audience);
            n.setSubject(subject);
            n.setEmailStatus(clip(status, LOG_FIELD_MAX));
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            n.setEmailFrom(email.getEmailFrom());
            notificationLogRepo.save(n);
        } catch (RuntimeException e) {
            log.warn("Ulaşmayan alarm ağı günlük satırı yazılamadı: {}", e.getMessage());
        }
    }

    int expireStale(Instant now) {
        int n = 0;
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_STALE, ISO.format(now.minusMillis(STALE_MS)));
        } catch (RuntimeException e) {
            log.debug("Ulaşmayan alarm ağı yarım talep taraması okunamadı: {}", e.toString());
            return 0;
        }
        for (Map<String, Object> r : rows) {
            Object id = r.get("alert_event_id");
            if (jdbc.update(SQL_STALE_CLOSE, STATUS_RESULT_UNKNOWN, ISO.format(now), id, r.get("claimed_at")) == 1) {
                n++;
                Long aid = id instanceof Number num ? num.longValue() : null;
                saveLog(aid, "-", List.of(), "Kimseye ulaşmayan alarm #" + aid, STATUS_RESULT_UNKNOWN, "-");
            }
        }
        if (n > 0) log.warn("Ulaşmayan alarm ağı: {} yarıda kalmış talep UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    private void prune(Instant now) {
        try {
            jdbc.update(SQL_PRUNE, ISO.format(now.minus(PRUNE_DAYS, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            log.debug("Ulaşmayan alarm ağı budaması yapılamadı: {}", e.toString());
        }
    }

    /** Susturma sürüyor ya da bitip telafisi bekleniyor mu (inceleme 2026-12-03 ORTA-3: ağ telafiyi bekler). */
    private boolean held() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsHeld(); } catch (RuntimeException e) { return false; }
    }

    /**
     * İzlemenin e-posta VE push bildirimi alarm anında bilerek kapalı mıydı (alarm bağlamı {@code mail_disabled} +
     * {@code push_disabled}). Bağlam okunamazsa false (ağ bugünkü gibi çalışır).
     */
    static boolean channelsDeliberatelyOff(AlertEvent ev) {
        String json = ev == null ? null : ev.getContextJson();
        if (json == null || json.isBlank()) return false;
        try {
            tools.jackson.databind.JsonNode n = JSON.readTree(json);
            return n.path("mail_disabled").asBoolean(false) && n.path("push_disabled").asBoolean(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String safeAppUrl() {
        try { return appSettings.getString("site.monitor.app.base-url", ""); } catch (RuntimeException e) { return ""; }
    }

    private static String str(Object[] r, int i) {
        return r != null && r.length > i && r[i] != null ? r[i].toString() : null;
    }

    private static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
