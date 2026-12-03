package com.sitemonitor.service.oncall;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.OnCallReminderPref;
import com.sitemonitor.model.OnCallStartReminder;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.OnCallReminderPrefRepository;
import com.sitemonitor.repository.OnCallStartReminderRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PushI18n;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.OnCallStartReminderMail;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03). VARSAYILAN KAPALI: yalnız {@code oncall_reminder_prefs}'te
 * açık tercihi olan kişiye, kendi nöbet diliminin başlangıcından {@code minutes_before} dakika önce push ve / veya e-posta.
 * Takım bildirimleri (haftalık nöbet bildirimi, alarm yönlendirmesi) DEĞİŞMEZ.
 *
 * <p><b>Çok pod:</b> tur {@code scheduler_lock} {@value #LOCK_NAME} altında; her gönderim önce
 * {@code oncall_start_reminders} satırıyla TALEP edilir (kişi × takım × başlangıç tekil) → gönder → koşullu son durum. 15 dk'dan
 * eski SENDING = gönderen pod durdu → UNKNOWN + tek iz satırı, yeniden GÖNDERİLMEZ. Her karar bir {@code notification_logs}
 * satırı (tetik {@value #TRIGGER}). Sistem bakımı susturması → SKIPPED + iz (o dilim için bir daha denenmez). Pasif / silinmiş
 * hesap işlenmez. Hesap haftalık nöbet bildirimiyle AYNI ({@link OnCallService#personalSlots}).
 */
@Slf4j
@Service
public class OnCallStartReminderService {

    public static final String LOCK_NAME = "oncall-start-reminder";
    public static final String TRIGGER = "ONCALL_START";
    static final String PUSH_TYPE = "ONCALL";
    /** İzinli "kaç dakika önce" değerleri (ekran seçicisi aynı listeyi gösterir). */
    public static final List<Integer> MINUTES = List.of(15, 30, 60, 120, 240, 480);
    static final Duration STALE_SENDING = Duration.ofMinutes(15);
    static final int MAX_PREFS_PER_TICK = 1000;
    static final Duration RETENTION = Duration.ofDays(30);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    static final String SKIPPED_MAINTENANCE = "SKIPPED: sistem bakımı";
    static final String SKIPPED_NO_EMAIL = "SKIPPED: kişinin e-posta adresi yok";
    static final String FAILED_UNKNOWN = "FAILED: sonuç bilinmiyor — gönderen pod durdu; yeniden gönderilmedi";

    private final OnCallReminderPrefRepository prefs;
    private final OnCallStartReminderRepository reminders;
    private final OnCallService onCall;
    private final AppUserRepository users;
    private final TeamRepository teams;
    private final NotificationLogRepository notificationLogs;

    @Autowired(required = false) private SchedulerService scheduler;
    @Autowired(required = false) private EmailNotificationService email;
    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;
    @Autowired(required = false) private AlertEventRepository alertEvents;

    @Value("${site.monitor.app.base-url:}")
    String appUrl = "";

    /** Test kancası. */
    Clock clock = Clock.systemUTC();
    private volatile boolean closing;
    private volatile long lastPruneMs;

    public OnCallStartReminderService(OnCallReminderPrefRepository prefs, OnCallStartReminderRepository reminders,
                                      OnCallService onCall, AppUserRepository users, TeamRepository teams,
                                      NotificationLogRepository notificationLogs) {
        this.prefs = prefs;
        this.reminders = reminders;
        this.onCall = onCall;
        this.users = users;
        this.teams = teams;
        this.notificationLogs = notificationLogs;
    }

    void setScheduler(SchedulerService s) { this.scheduler = s; }
    void setEmail(EmailNotificationService e) { this.email = e; }
    void setPush(UserPushService p) { this.push = p; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }
    void setAlertEvents(AlertEventRepository a) { this.alertEvents = a; }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    /** Tur sonucu (log + test). */
    public record TickResult(int sent, int skipped, int failed, int unknown) { }

    /**
     * Zamanlanmış tık — ucuz kapı: hiç açık tercih yoksa tek {@code exists} sorgusu, kilit yok. Gövde kilit altında, hafif
     * (kişi başına bir zaman çizelgesi hesabı + seyrek gönderim) olduğu için paylaşılan havuzda koşar.
     */
    @Scheduled(fixedDelayString = "${site.monitor.oncall.start-reminder.tick-ms:60000}",
               initialDelayString = "${site.monitor.oncall.start-reminder.initial-delay-ms:100000}")
    public void scheduledTick() {
        if (closing) return;
        try {
            if (!prefs.existsByEnabledTrue()) return;
        } catch (RuntimeException e) {
            log.debug("Nöbet hatırlatma tercihleri okunamadı: {}", e.toString());
            return;
        }
        SchedulerService s = scheduler;
        if (s == null) { tickAndLog(); return; }
        s.runWithSchedulerLock(LOCK_NAME, this::tickAndLog);
    }

    private void tickAndLog() {
        TickResult r = tick(Instant.now(clock));
        if (r.sent() + r.skipped() + r.failed() + r.unknown() > 0) {
            log.info("Nöbet başlangıç hatırlatması turu: {} gönderildi, {} atlandı, {} başarısız, {} yarıda kalmış",
                    r.sent(), r.skipped(), r.failed(), r.unknown());
        }
    }

    /** Bir tur (kilit çağıranda). */
    public TickResult tick(Instant now) {
        int sent = 0, skipped = 0, failed = 0, unknown = sweepStale(now);
        prune(now);
        List<OnCallReminderPref> list;
        try {
            list = prefs.findByEnabledTrueOrderByUserIdAsc(PageRequest.of(0, MAX_PREFS_PER_TICK));
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatma tercihleri okunamadı — tur atlandı: {}", e.toString());
            return new TickResult(0, 0, 0, unknown);
        }
        Map<Long, Long> openByTeam = null;
        for (OnCallReminderPref p : list) {
            if (closing || (scheduler != null && scheduler.sideJobsStopping())) break;
            if (!MINUTES.contains(p.getMinutesBefore())) continue;
            boolean wantPush = Boolean.TRUE.equals(p.getPush()), wantMail = Boolean.TRUE.equals(p.getMail());
            if (!wantPush && !wantMail) continue;
            AppUser u;
            try {
                u = users.findById(p.getUserId()).orElse(null);
            } catch (RuntimeException e) {
                continue;
            }
            if (u == null || Boolean.FALSE.equals(u.getActive())) continue;   // pasif / silinmiş: hatırlatma yok
            Instant windowEnd = now.plus(Duration.ofMinutes(p.getMinutesBefore()));
            OnCallService.PersonalTimeline tl;
            try {
                tl = onCall.personalSlots(u.getId(), now.minusSeconds(1), windowEnd.plusSeconds(1));
            } catch (RuntimeException e) {
                log.debug("Nöbet dilimleri hesaplanamadı (kişi {}): {}", u.getId(), e.toString());
                continue;
            }
            for (OnCallService.PersonalSlot slot : tl.slots()) {
                if (slot.inProgress() || slot.start().isBefore(now) || slot.start().isAfter(windowEnd)) continue;
                if (openByTeam == null) openByTeam = openAlertsByTeam();
                String outcome = remind(u, p, slot, now, openByTeam);
                switch (outcome) {
                    case "SENT", "PARTIAL" -> sent++;
                    case "SKIPPED" -> skipped++;
                    case "FAILED" -> failed++;
                    default -> { /* zaten talep edilmiş */ }
                }
            }
        }
        return new TickResult(sent, skipped, failed, unknown);
    }

    /** Talep → gönder → son durum. Dönüş: SENT | PARTIAL | SKIPPED | FAILED | CLAIMED_ELSEWHERE. */
    String remind(AppUser u, OnCallReminderPref p, OnCallService.PersonalSlot slot, Instant now, Map<Long, Long> openByTeam) {
        String slotKey = ISO.format(slot.start());
        String claimedAt = ISO.format(now);
        OnCallStartReminder row = new OnCallStartReminder();
        row.setUserId(u.getId());
        row.setTeamId(slot.teamId());
        row.setSlotStart(slotKey);
        row.setStatus("SENDING");
        row.setClaimedAt(claimedAt);
        row.setCreatedAt(claimedAt);
        try {
            if (reminders.existsByUserIdAndTeamIdAndSlotStart(u.getId(), slot.teamId(), slotKey)) return "CLAIMED_ELSEWHERE";
            row = reminders.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            return "CLAIMED_ELSEWHERE";   // başka pod / tur talep etti
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması talep edilemedi (kişi {}, takım {}): {}", u.getId(), slot.teamId(), e.toString());
            return "CLAIMED_ELSEWHERE";
        }
        String teamName = teamName(slot.teamId());
        boolean en = PushI18n.isEn(u.getPushLang());
        Long open = openByTeam == null ? null : openByTeam.getOrDefault(slot.teamId(), openByTeam.isEmpty() ? null : 0L);
        // Metin GERÇEK kalan süreyi söyler: tercih yeni açıldıysa ya da pod bir süre durduysa dilim seçilen süreden daha yakın
        // olabilir ("60 dk sonra" demek yanlış olurdu).
        OnCallStartReminderMail.Info info = new OnCallStartReminderMail.Info(displayName(u), teamName, slot.start(), slot.end(),
                leadMinutes(now, slot.start()), open, appUrl);
        String subject = OnCallStartReminderMail.subject(info, false);
        String status, mailStatus = null, pushStatus = null;
        try {
            if (muted()) {
                saveLog(u, subject, SKIPPED_MAINTENANCE, null);
                finish(row, claimedAt, "SKIPPED", SKIPPED_MAINTENANCE, "skipped");
                return "SKIPPED";
            }
            boolean pushOk = false, mailOk = false, anyFail = false;
            String html = null;
            if (Boolean.TRUE.equals(p.getMail())) {
                String addr = u.getEmail() == null ? "" : u.getEmail().trim();
                if (addr.isEmpty() || !addr.contains("@")) {
                    mailStatus = SKIPPED_NO_EMAIL;
                } else if (email == null) {
                    mailStatus = "SKIPPED: e-posta servisi yok";
                } else {
                    MailDoc.Mail m = OnCallStartReminderMail.build(info, en);
                    html = m.html();
                    mailStatus = email.sendHtml(new String[]{addr}, null, OnCallStartReminderMail.subject(info, en), m.html(),
                            m.text(), null, false, null);
                    if (mailStatus == null) mailStatus = "FAILED: e-posta sonucu alınamadı";
                    if (mailStatus.startsWith("SENT") || mailStatus.startsWith("QUEUED")) mailOk = true;
                    else if (mailStatus.startsWith("FAILED")) anyFail = true;
                }
            }
            if (Boolean.TRUE.equals(p.getPush())) {
                if (push == null) {
                    pushStatus = "off";
                } else {
                    UserPushService.LocalizedText text = new UserPushService.LocalizedText(
                            OnCallStartReminderMail.pushText(info, false), OnCallStartReminderMail.pushText(info, true));
                    Map<String, Object> pr = push.enqueueDirectLocalized(
                            List.of(new UserPushService.DirectRecipient(u.getUsername(), displayName(u),
                                    Boolean.TRUE.equals(u.getPushOptOut()), u.getPushLang(), null)),
                            slot.teamId(), TRIGGER, "WARNING", PUSH_TYPE, teamName, text,
                            "oncall-start:" + slot.teamId() + ":" + u.getId() + ":" + slotKey);
                    int queued = pr.get("queued") instanceof Number n ? n.intValue() : 0;
                    pushOk = queued > 0;
                    pushStatus = pushOk ? "queued" : "skipped";
                }
            }
            status = (pushOk || mailOk) ? (anyFail ? "PARTIAL" : "SENT") : (anyFail ? "FAILED" : "SKIPPED");
            String logStatus = (mailStatus == null ? "SKIPPED: e-posta kapalı (kişisel tercih)" : mailStatus)
                    + " · push: " + (pushStatus == null ? "kapalı" : pushStatus);
            saveLog(u, subject, logStatus, html);
            finish(row, claimedAt, status, mailStatus, pushStatus);
            return status;
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması gönderilemedi (kişi {}, takım {}): {}", u.getId(), slot.teamId(), e.toString());
            saveLog(u, subject, "FAILED: nöbet hatırlatması hazırlanamadı (" + e.getClass().getSimpleName() + ")", null);
            finish(row, claimedAt, "FAILED", mailStatus, pushStatus);
            return "FAILED";
        }
    }

    /** Yarıda kalmış talepler → UNKNOWN + tek iz (koşullu UPDATE'i kazanan pod yazar); yeniden gönderilmez. */
    int sweepStale(Instant now) {
        int n = 0;
        try {
            List<OnCallStartReminder> stale = reminders.findByStatusAndClaimedAtLessThanOrderByIdAsc("SENDING",
                    ISO.format(now.minus(STALE_SENDING)), PageRequest.of(0, 100));
            for (OnCallStartReminder r : stale) {
                if (reminders.markUnknown(r.getId(), ISO.format(now)) == 1) {
                    n++;
                    AppUser u = users.findById(r.getUserId()).orElse(null);
                    if (u != null) saveLog(u, "[Site Monitor] Nöbet hatırlatması", FAILED_UNKNOWN, null);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Yarıda kalmış nöbet hatırlatmaları okunamadı: {}", e.toString());
        }
        return n;
    }

    private void prune(Instant now) {
        long ms = now.toEpochMilli();
        if (ms - lastPruneMs < Duration.ofHours(1).toMillis()) return;
        lastPruneMs = ms;
        try {
            reminders.deleteCreatedBefore(ISO.format(now.minus(RETENTION)));
        } catch (RuntimeException e) {
            log.debug("Eski nöbet hatırlatma satırları budanamadı: {}", e.toString());
        }
    }

    private void finish(OnCallStartReminder row, String claimedAt, String status, String mail, String push) {
        try {
            reminders.finish(row.getId(), claimedAt, status, clip(mail, 255), clip(push, 40), ISO.format(Instant.now(clock)));
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması son durumu yazılamadı (satır {}): {}", row.getId(), e.toString());
        }
    }

    /** Takım → açık (damgalı) alarm sayısı; okunamazsa null (postada "okunamadı" yazılır, 0 denmez). */
    private Map<Long, Long> openAlertsByTeam() {
        if (alertEvents == null) return null;
        try {
            Map<Long, Long> m = new HashMap<>();
            for (Object[] r : alertEvents.countOpenByTeam()) {
                if (r[0] instanceof Number t && r[1] instanceof Number c) m.put(t.longValue(), c.longValue());
            }
            m.putIfAbsent(-1L, 0L);   // okundu işareti: boş harita "okunamadı" ile karışmasın
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean muted() {
        try {
            return systemMaintenance != null && systemMaintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String teamName(Long teamId) {
        try {
            return teams.findById(teamId).map(Team::getName).filter(n -> !n.isBlank()).orElse("Takım #" + teamId);
        } catch (RuntimeException e) {
            return "Takım #" + teamId;
        }
    }

    private static String displayName(AppUser u) {
        return u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : u.getUsername();
    }

    private void saveLog(AppUser u, String subject, String status, String html) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(displayName(u));
            n.setRecipientEmail(u.getEmail() == null ? "" : u.getEmail());
            n.setRecipientRole("ONCALL");
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            notificationLogs.save(n);
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması günlük kaydı yazılamadı: {}", e.toString());
        }
    }

    /** Başlangıca kalan dakika (en yakın dakikaya; en az 1). */
    static int leadMinutes(Instant now, Instant start) {
        long sec = Math.max(0, Duration.between(now, start).toSeconds());
        return (int) Math.max(1, Math.round(sec / 60.0));
    }

    private static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
