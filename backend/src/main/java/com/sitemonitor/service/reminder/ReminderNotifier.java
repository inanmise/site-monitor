package com.sitemonitor.service.reminder;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Reminder;
import com.sitemonitor.model.ReminderList;
import com.sitemonitor.model.ReminderNotice;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.ReminderListRepository;
import com.sitemonitor.repository.ReminderNoticeRepository;
import com.sitemonitor.repository.ReminderRepository;
import com.sitemonitor.repository.ReminderSubtaskRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushRecipientResolver;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.ReminderMail;
import com.sitemonitor.service.schedule.SideJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hatırlatma bildirim işi (2026-12-11). Dakikalık tık; ucuz kapı (etkin hatırlatma yoksa tek {@code exists}); gövde pod'un yan
 * iş koşucusunda {@code scheduler_lock} {@value #LOCK_NAME} altında (küme genelinde tek tur). Her hatırlatma için
 * {@link ReminderRules#mainDue} / {@link ReminderRules#escalation} / {@link ReminderRules#validity} anı hesaplanır; anı
 * hatırlatmanın {@code notified_*} sütunundan farklıysa TALEP (tekil satır) yazılır, sonra gönderilir, sonra son durum koşullu
 * yazılır (SENDING → SENT | PARTIAL | SKIPPED | FAILED). 15 dk'dan eski SENDING → UNKNOWN + tek iz, yeniden gönderilmez;
 * FAILED en çok {@value #MAX_ATTEMPTS} deneme, 10 dk arayla. Sistem bakımı susturması: talep yazılmaz (bakım bitince gönderilir).
 * {@code ContextClosedEvent} sonrası yeni iş başlamaz. Her karar bir {@code notification_logs} satırı.
 */
@Service
public class ReminderNotifier {

    private static final Logger log = LoggerFactory.getLogger(ReminderNotifier.class);

    public static final String LOCK_NAME = "reminders-notify";
    /** Push türü (push günlüğünde "Hatırlatma"). */
    public static final String PUSH_TYPE = "REMINDER";
    public static final String TRIGGER_PRE = "REMINDER_PRE";
    public static final String TRIGGER_DUE = "REMINDER_DUE";
    public static final String TRIGGER_OVERDUE = "REMINDER_OVERDUE";
    public static final String TRIGGER_ESCALATION = "REMINDER_ESCALATION";
    public static final String TRIGGER_VALIDITY = "REMINDER_VALIDITY";

    static final int MAX_ATTEMPTS = 3;
    static final int PAGE = 1000;
    static final int MAX_ROWS_PER_TICK = 20_000;
    static final int MAX_SENDS_PER_TICK = 500;
    static final Duration STALE_SENDING = Duration.ofMinutes(15);
    static final Duration RETRY_AFTER = Duration.ofMinutes(10);

    static final String SKIPPED_MAINTENANCE = "SKIPPED: sistem bakımı";
    static final String SKIPPED_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String SKIPPED_MAIL_OFF = "SKIPPED: e-posta kapalı (hatırlatma ayarı)";
    static final String FAILED_UNKNOWN = "FAILED: sonuç bilinmiyor — gönderen pod durdu; yeniden gönderilmedi";
    static final String SKIPPED_NOT_OPEN = "SKIPPED: hatırlatma artık açık değil";
    static final String SKIPPED_STALE_TARGET = "SKIPPED: hedef değişti — eski döneme ait bildirim gönderilmedi";
    static final String SKIPPED_STALE_VALIDITY = "SKIPPED: geçerlilik zaten teyit edildi — eski soru gönderilmedi";
    static final String SKIPPED_PRE_SUPERSEDED = "SKIPPED: hedef anı geldi — ön uyarının yerini hedef bildirimi aldı";
    static final String SKIPPED_DUE_SUPERSEDED = "SKIPPED: hedef günü geçti — hedef bildiriminin yerini gecikme bildirimi aldı";
    /** Gece yarısını geçen gecikme denemesi: o günün gecikme bildirimi (yeni gün sayısıyla) yerini alır — aynı gün ikinci posta yok. */
    static final String SKIPPED_OVERDUE_SUPERSEDED = "SKIPPED: gün değişti — önceki günün gecikme bildiriminin yerini bugünkü aldı";
    /** Hatırlatmada iki kanal da kapalı: kimseye gönderilmedi (sorumlu / takım çözülmez, "ulaşılamıyor" denmez). */
    static final String SKIPPED_ALL_OFF = "SKIPPED: e-posta ve push kapalı (hatırlatma ayarı)";

    private final ReminderRepository reminders;
    private final ReminderNoticeRepository notices;
    private final ReminderSubtaskRepository subtasks;
    private final ReminderListRepository lists;
    private final TeamRepository teams;
    private final AppUserRepository users;
    private final NotificationLogRepository notificationLogs;
    private final ReminderService service;

    @Autowired(required = false) private SchedulerService scheduler;
    @Autowired(required = false) private EmailNotificationService email;
    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private EscalationService escalation;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;

    @Value("${site.monitor.app.base-url:}")
    String appUrl = "";

    @Value("${site.monitor.reminders.tick-ms:60000}")
    long tickMs = 60_000L;

    Clock clock = Clock.systemUTC();
    private volatile boolean closing;

    public ReminderNotifier(ReminderRepository reminders, ReminderNoticeRepository notices, ReminderSubtaskRepository subtasks,
                            ReminderListRepository lists, TeamRepository teams, AppUserRepository users,
                            NotificationLogRepository notificationLogs, ReminderService service) {
        this.reminders = reminders;
        this.notices = notices;
        this.subtasks = subtasks;
        this.lists = lists;
        this.teams = teams;
        this.users = users;
        this.notificationLogs = notificationLogs;
        this.service = service;
    }

    void setScheduler(SchedulerService s) { this.scheduler = s; }
    void setEmail(EmailNotificationService e) { this.email = e; }
    void setPush(UserPushService p) { this.push = p; }
    void setEscalation(EscalationService e) { this.escalation = e; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    public record TickResult(int sent, int skipped, int failed, int unknown, int muted) { }

    @Scheduled(fixedDelayString = "${site.monitor.reminders.tick-ms:60000}",
               initialDelayString = "${site.monitor.reminders.initial-delay-ms:90000}")
    public void scheduledTick() {
        if (closing) return;
        try {
            if (!reminders.existsByStatus(ReminderRules.STATUS_ACTIVE) && !notices.existsByStatus("SENDING")) return;
        } catch (RuntimeException e) {
            log.debug("Hatırlatmalar okunamadı: {}", e.toString());
            return;
        }
        SchedulerService s = scheduler;
        if (s == null) { tickAndLog(); return; }
        Runnable body = () -> {
            if (!closing && !s.sideJobsStopping()) s.runWithSchedulerLock(LOCK_NAME, this::tickAndLog);
        };
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK_NAME, tickMs, body))) body.run();
    }

    private void tickAndLog() {
        TickResult r = tick(Instant.now(clock));
        if (r.sent() + r.skipped() + r.failed() + r.unknown() > 0) {
            log.info("Hatırlatma turu: {} gönderildi, {} atlandı, {} başarısız, {} yarıda kalmış", r.sent(), r.skipped(),
                    r.failed(), r.unknown());
        }
    }

    private boolean stopping() {
        return closing || (scheduler != null && scheduler.sideJobsStopping());
    }

    /** Tur imleci (yalnız adalet için, pod belleği): bir önceki tur sınıra takıldıysa kaldığı kimlik; 0 = baştan. */
    volatile long cursor = 0;

    /** Bir tur (kilit çağıranda). Satırlar dar okunur; gönderimler tur başına sınırlı. */
    public TickResult tick(Instant now) {
        int unknown = sweepStale(now);
        if (!service.enabled()) return new TickResult(0, 0, 0, unknown, 0);
        int sent = 0, skipped = 0, failed = 0, muted = 0, sends = 0;
        boolean mute = muted();
        LocalTime st = service.sendTime();
        // Adil sırayla: tur önceki turun kaldığı kimlikten başlar, sona gelince BİR kez başa sarar — tur sınırı (satır /
        // gönderim) dolduğunda kalan satırlar bir sonraki turda önce işlenir (20 000'i aşan envanterde açlık yok).
        final long start = cursor;
        long after = start;
        boolean wrapped = start == 0;
        boolean capped = false;
        int read = 0;
        outer:
        while (true) {
            if (read >= MAX_ROWS_PER_TICK) { capped = true; break; }
            if (stopping()) break;
            List<Object[]> rows;
            try {
                rows = reminders.findActiveRows(after, PageRequest.of(0, PAGE));
            } catch (RuntimeException e) {
                log.warn("Hatırlatma adayları okunamadı — tur atlandı: {}", e.toString());
                break;
            }
            if (rows.isEmpty()) {
                if (wrapped) break;
                wrapped = true; after = 0; continue;
            }
            for (Object[] x : rows) {
                long xid = ((Number) x[0]).longValue();
                if (wrapped && start > 0 && xid > start) break outer;   // sarıldı, başlangıca varıldı
                read++;
                after = xid;
                List<Plan> plans;
                try {
                    plans = plansFor(x, st, now);
                } catch (RuntimeException e) {
                    // Bozuk tek satır turu durdurmaz: bu hatırlatma atlanır, diğerleri işlenir.
                    log.warn("Hatırlatma planı çıkarılamadı (hatırlatma {}): {}", xid, e.toString());
                    continue;
                }
                if (plans.isEmpty()) continue;
                if (mute) { muted += plans.size(); continue; }   // bakım: talep YOK, bakım bitince gönderilir
                for (Plan p : plans) {
                    if (stopping()) break outer;
                    if (sends >= MAX_SENDS_PER_TICK) { capped = true; after = xid - 1; break outer; }
                    String status;
                    try {
                        status = claimAndSend(p, now);
                    } catch (RuntimeException e) {
                        log.warn("Hatırlatma bildirimi işlenemedi (hatırlatma {}): {}", xid, e.toString());
                        status = null;
                    }
                    if (status == null) continue;
                    sends++;
                    switch (status) {
                        case "SENT", "PARTIAL" -> sent++;
                        case "SKIPPED" -> skipped++;
                        default -> failed++;
                    }
                }
            }
            if (rows.size() < PAGE) {
                if (wrapped) break;
                wrapped = true; after = 0;
            }
        }
        cursor = capped ? Math.max(0, after) : 0;
        if (!mute && !stopping()) failed += retryFailed(now);
        return new TickResult(sent, skipped, failed, unknown, muted);
    }

    /** Talep planı: hangi hatırlatma, hangi tür, hangi başvuru; {@code column} işaret sütunu. */
    record Plan(long reminderId, ReminderRules.Moment moment, String column) { }

    static List<Plan> plansFor(Object[] x, LocalTime st, Instant now) {
        long id = ((Number) x[0]).longValue();
        String owner = (String) x[1];
        LocalDate due = ReminderRules.storedDate((String) x[4]);
        String time = (String) x[5];
        String leadsCsv = (String) x[6];
        Instant scheduled = parse((String) x[7]);
        List<Plan> out = new ArrayList<>(3);
        ReminderRules.Moment m = ReminderRules.mainDue(due, time, st,
                leadsCsv == null ? ReminderRules.DEFAULT_LEADS : ReminderRules.storedLeads(leadsCsv), scheduled, now);
        // notified_main hedefe daha yakın bir uyarıyı (küçük gün sayılı ön uyarı / hedef / gecikme) gösteriyorsa daha gevşek ön
        // uyarı bir daha düşmez — eski talep satırı saklama süresiyle silinmiş, gün listesinden bir değer çıkarılmış olsa da.
        if (m != null && !m.ref().equals(x[8]) && !ReminderRules.staleWarning(m, (String) x[8])) out.add(new Plan(id, m, "main"));
        if (ReminderRules.OWNER_TEAM.equals(owner)) {
            ReminderRules.Moment e = ReminderRules.escalation(due, time, st, scheduled, now);
            if (e != null && !e.ref().equals(x[9])) out.add(new Plan(id, e, "esc"));
        }
        if (!ReminderRules.validityApplies(x.length > 13 ? (String) x[13] : null, due)) return out;
        LocalDate anchor = ReminderRules.storedDate((String) x[11]);
        if (anchor == null && x[12] instanceof String c) {
            Instant ci = parse(c);
            if (ci != null) anchor = ReminderRules.today(ci);
        }
        ReminderRules.Moment v = ReminderRules.validity(anchor, st, now);
        if (v != null && !v.ref().equals(x[10])) out.add(new Plan(id, v, "val"));
        return out;
    }

    /** Talep + gönderim. null = talep başkasında / zaten vardı (sayılmaz). */
    String claimAndSend(Plan p, Instant now) {
        String claimedAt = ISO(now);
        ReminderNotice n = new ReminderNotice();
        n.setReminderId(p.reminderId());
        n.setKind(p.moment().kind());
        n.setRefKey(p.moment().ref());
        n.setCycleTarget(cycleOf(p.moment().ref()));
        n.setStatus("SENDING");
        n.setAttempts(1);
        n.setClaimedAt(claimedAt);
        n.setCreatedAt(claimedAt);
        ReminderNotice row;
        try {
            row = notices.saveAndFlush(n);
        } catch (DataIntegrityViolationException dup) {
            mark(p);   // başka pod / önceki tur talep etmiş — işaret sütununu güncelle, bir daha bakılmasın
            return null;
        } catch (RuntimeException e) {
            log.debug("Hatırlatma talebi yazılamadı ({}): {}", p.reminderId(), e.toString());
            return null;
        }
        mark(p);
        return send(row, claimedAt, now);
    }

    private void mark(Plan p) {
        try {
            switch (p.column()) {
                case "main" -> reminders.markMain(p.reminderId(), p.moment().ref());
                case "esc" -> reminders.markEsc(p.reminderId(), p.moment().ref());
                default -> reminders.markVal(p.reminderId(), p.moment().ref());
            }
        } catch (RuntimeException e) {
            log.debug("Hatırlatma işaret sütunu yazılamadı ({}): {}", p.reminderId(), e.toString());
        }
    }

    record Person(Long id, String username, String name, String email, boolean active, boolean pushOptOut, String lang) { }

    /** Talep edilmiş bildirimi gönderir ve son durumu yazar. */
    String send(ReminderNotice row, String claimedAt, Instant now) {
        String trigger = triggerOf(row.getKind());
        String mailStatus = null, pushStatus = null;
        String subject = null, logSubject = null;
        boolean mailOk = false, pushOk = false;
        try {
            // Okuma da denemenin içinde: veritabanı hatası talebi SENDING'de bırakmaz, FAILED (yeniden denenir) olur.
            Reminder r = reminders.findById(row.getReminderId()).orElse(null);
            String fallbackSubject = "[Site Monitor] Hatırlatma #" + row.getReminderId();
            if (r == null || !ReminderRules.STATUS_ACTIVE.equals(r.getStatus())) {
                saveLog(trigger, fallbackSubject, "-", "", SKIPPED_NOT_OPEN, null, now);
                finish(row, claimedAt, "SKIPPED", SKIPPED_NOT_OPEN, null, now);
                return "SKIPPED";
            }
            LocalTime st = service.sendTime();
            LocalDate due = ReminderRules.storedDate(r.getDueDate());
            // Talep eski döneme aitse (bu arada tamamlandı / tarihi ya da saati değişti) gönderilmez — yeni tarihten "N gündür
            // gecikiyor" (ya da eksi gün) kurulmaz.
            String stale = staleReason(row, r, due, st, now);
            if (stale != null) {
                saveLog(trigger, fallbackSubject, "-", "", stale, null, now);
                finish(row, claimedAt, "SKIPPED", stale, null, now);
                return "SKIPPED";
            }
            boolean personal = ReminderRules.OWNER_USER.equals(r.getOwnerType());
            String teamName = null;
            Team team = null;
            if (!personal && r.getTeamId() != null) {
                team = teams.findById(r.getTeamId()).orElse(null);
                teamName = team == null ? null : team.getName();
            }
            String listName = null;
            if (r.getListId() != null) listName = lists.findById(r.getListId()).map(ReminderList::getName).orElse(null);
            int total = 0, done = 0;
            for (Object[] c : subtasks.countsFor(List.of(r.getId()))) {
                total = ((Number) c[1]).intValue();
                done = c[2] == null ? 0 : ((Number) c[2]).intValue();
            }
            long daysLeft = due == null ? 0 : ChronoUnit.DAYS.between(ReminderRules.today(now), due);
            ReminderMail.Info info = new ReminderMail.Info(row.getKind(), r.getId(), r.getTitle(), r.getNotes(), r.getUrl(),
                    listName, r.getPriority(), r.isFlagged(), due == null ? null : ReminderRules.fmt(due, r.getDueTime()),
                    daysLeft, teamName, personal, total, done, appUrl);
            subject = ReminderMail.subject(info, false);
            // Kişisel hatırlatmanın başlığı gönderim günlüğüne / push satırına / uygulama günlüğüne YAZILMAZ (yalnız sahibine
            // giden e-postada) — günlükler yöneticiye açık.
            logSubject = ReminderMail.logSubject(info);
            boolean escalate = ReminderRules.KIND_ESCALATE.equals(row.getKind());
            boolean validity = ReminderRules.KIND_VALIDITY.equals(row.getKind());
            boolean wantMail = r.isNotifyMail() || escalate || validity;
            boolean wantPush = r.isNotifyPush() && !escalate && !validity;
            if (!wantMail && !(wantPush && push != null)) {
                // İki kanal da kapalı: alıcı çözülmez — "sorumlu ulaşılamıyor, takıma gönderildi" gibi yanlış bir karar yazılmaz.
                String off = wantPush ? SKIPPED_MAIL_OFF + " · push: off" : SKIPPED_ALL_OFF;
                saveLog(trigger, logSubject, "-", "", off, null, now);
                finish(row, claimedAt, "SKIPPED", wantPush ? SKIPPED_MAIL_OFF : SKIPPED_ALL_OFF, wantPush ? "off" : null, now);
                return "SKIPPED";
            }
            List<Person> direct = new ArrayList<>();
            boolean teamNotice = false;
            String unreachable = null;
            String level = r.isFlagged() ? "HIGH" : "WARNING";
            Map<String, String> respSkips = null;
            if (escalate) {
                Person m = manager(team);
                if (m != null) direct.add(m);
            } else if (personal) {
                Person o = person(r.getOwnerUserId());
                if (o != null && o.active()) direct.add(o);
            } else {
                Person resp = r.getResponsibleUserId() == null ? null : person(r.getResponsibleUserId());
                boolean teamOpen = team != null && !Boolean.FALSE.equals(team.getActive());
                if (resp != null && resp.active() && team != null && service.isMember(resp.id(), team.getId())) {
                    // Kişisel push kuralı (susturma / seviye / sessiz saat) sorumlunun push'unu düşürüyorsa push ona ULAŞMAZ
                    // (2026-12-24 inceleme): yalnız opt-out'a bakılırsa e-postası olmayan / e-postası kapalı hatırlatmada
                    // sorumlu "ulaşılabilir" sayılıyor, push atlanıyor ve takıma hiç söylenmiyordu.
                    boolean pushWanted = wantPush && push != null;
                    if (pushWanted) respSkips = personalSkips(List.of(resp), level, now);
                    boolean pushOpen = pushWanted && !skippedFor(respSkips, resp);
                    if (reachable(resp, wantMail, pushOpen)) {
                        direct.add(resp);
                    } else if (teamOpen) {
                        // Sorumlu üye ama bu bildirimi alamaz (e-postası yok, push kapalı / reddetmiş): takıma gider.
                        teamNotice = true;
                        unreachable = resp.name();
                    }
                } else if (teamOpen) {
                    teamNotice = true;
                }
            }
            boolean anyFail = false;
            String html = null;

            if (wantMail) {
                List<String> to = new ArrayList<>();
                if (teamNotice) {
                    if (escalation != null) {
                        try {
                            to.addAll(escalation.teamEmailsForMonitor(team.getId(), null));
                        } catch (RuntimeException e) {
                            mailStatus = "FAILED: alıcılar okunamadı";
                            anyFail = true;
                        }
                    }
                } else {
                    for (Person p : direct) if (p.email() != null && p.email().contains("@")) to.add(p.email().trim());
                }
                if (mailStatus == null) {
                    if (to.isEmpty()) {
                        mailStatus = SKIPPED_NO_RECIPIENT;
                    } else if (email == null) {
                        mailStatus = "SKIPPED: e-posta servisi yok";
                    } else if (personal && email.mailDisabled()) {
                        // E-posta kapalı: posta servisinin "Email devre dışı … KONU=<başlık>" günlük satırı yazılmasın.
                        mailStatus = "SKIPPED_DISABLED";
                    } else {
                        MailDoc.Mail m = ReminderMail.build(info, false);
                        html = m.html();
                        mailStatus = email.sendHtml(to.toArray(new String[0]), null, subject, m.html(), m.text(), null, false, null);
                        if (mailStatus == null) mailStatus = "FAILED: e-posta sonucu alınamadı";
                        if (mailStatus.startsWith("SENT") || mailStatus.startsWith("QUEUED")) mailOk = true;
                        else if (mailStatus.startsWith("FAILED")) anyFail = true;
                    }
                }
            } else {
                mailStatus = SKIPPED_MAIL_OFF;
            }

            if (wantPush && push != null) {
                // Takım hatırlatmasında başlık kişinin push tavanına sığdırılır; zaman + durum düşmez (servis sondan keser).
                int limit = push.messageCharLimit();
                UserPushService.LocalizedText text = new UserPushService.LocalizedText(ReminderMail.pushMessage(info, false, limit),
                        ReminderMail.pushMessage(info, true, limit));
                String key = "rem:" + r.getId() + ":" + row.getRefKey();
                Map<String, Object> pr;
                if (teamNotice) {
                    pr = push.enqueueTeamNoticeLocalized(team.getId(), trigger, level, PUSH_TYPE,
                            ReminderMail.pushTitle(info, false), text, key, Set.of());
                } else if (!direct.isEmpty()) {
                    // Kişisel push kuralları (prod kapısı 2026-12-24): seviye / susturma / kişisel sessiz saat — süzülen kişi
                    // nedeniyle satır alır (sessiz kayıp yok). Opt-out DirectRecipient'ta ayrı taşınır.
                    Map<String, String> skips = respSkips != null ? respSkips : personalSkips(direct, level, now);
                    List<UserPushService.DirectRecipient> rec = new ArrayList<>();
                    for (Person p : direct) {
                        String skip = p.username() == null ? null : skips.get(p.username().trim().toUpperCase(java.util.Locale.ROOT));
                        rec.add(new UserPushService.DirectRecipient(p.username(), p.name(), p.pushOptOut(), p.lang(), skip));
                    }
                    pr = push.enqueueDirectLocalized(rec, r.getTeamId(), trigger, level, PUSH_TYPE,
                            ReminderMail.pushTitle(info, false), text, key);
                } else {
                    pr = Map.of();
                }
                int queued = pr.get("queued") instanceof Number q ? q.intValue() : 0;
                // Aynı anahtarla satırı ZATEN olan kişi (yanıtı kaybolan önceki deneme) teslim sayılır — ikinci push yok.
                boolean dup = pr.get("duplicate_usernames") instanceof java.util.Collection<?> dc && !dc.isEmpty();
                pushOk = queued > 0 || dup;
                pushStatus = pushOk ? "queued" : "skipped";
            } else if (wantPush) {
                pushStatus = "off";
            }

            String status = (pushOk || mailOk) ? (anyFail ? "PARTIAL" : "SENT") : (anyFail ? "FAILED" : "SKIPPED");
            // Kişisel postanın 421 kuyruğu da QUEUED_RETRY yazılır: posta servisi sonucu konunun "#<id>"e kadarki kısmıyla
            // (= logSubject) bu satıra yazar; sonuç gelmezse yetim süpürücü her kuyruk satırı gibi kapatır.
            String logStatus = mailStatus + (pushStatus == null ? "" : " · push: " + pushStatus);
            // Kişisel hatırlatmanın içeriği (notlar, bağlantı, alt görevler) gönderim günlüğüne YAZILMAZ — yalnız sahibine ait;
            // gövdesiz satır SMTP günlüğünden yeniden gönderilemez (NO_BODY).
            String label = recipientLabel(teamNotice, teamName, direct);
            if (unreachable != null) label = label + " (sorumlu " + unreachable + " ulaşılamıyor — takıma gönderildi)";
            saveLog(trigger, logSubject, label, recipientEmails(direct), logStatus, personal ? null : html, now);
            finish(row, claimedAt, status, mailStatus, pushStatus, now);
            return status;
        } catch (RuntimeException e) {
            // Bir kanal TESLİM ettiyse (e-posta gitti / push kuyruğa girdi) sonuç FAILED yazılmaz — FAILED yeniden denenir ve
            // ikinci e-posta / push gönderirdi. Yalnız hiçbir şey ulaşmadıysa FAILED (yeniden denenebilir).
            boolean delivered = mailOk || pushOk;
            String status = delivered ? "PARTIAL" : "FAILED";
            log.warn("Hatırlatma gönderilemedi (hatırlatma {}, {}): {}", row.getReminderId(), row.getKind(), e.toString());
            String cls = e.getClass().getSimpleName();
            String logStatus = delivered
                    ? (mailStatus == null ? "-" : mailStatus) + (pushOk ? " · push: queued" : "")
                            + " · sonra hata (" + cls + ") — kısmen gönderildi, yeniden gönderilmeyecek"
                    : "FAILED: hatırlatma hazırlanamadı (" + cls + ")";
            saveLog(trigger, logSubject == null ? "[Site Monitor] Hatırlatma #" + row.getReminderId() : logSubject, "-", "",
                    logStatus, null, now);
            finish(row, claimedAt, status, mailStatus, delivered && pushOk ? "queued" : pushStatus, now);
            return status;
        }
    }

    /**
     * Doğrudan alıcıların kişisel push süzgeci — kullanıcı adı (BÜYÜK harf) → atlama nedeni. Tek dar okuma (fotoğraf yok);
     * okunamazsa boş (bugünkü davranış: push kişiye gider, kişisel kural uygulanmaz).
     */
    Map<String, String> personalSkips(List<Person> direct, String level, Instant now) {
        java.util.Set<String> upper = new java.util.LinkedHashSet<>();
        for (Person p : direct) {
            if (p.username() != null && !p.username().isBlank()) upper.add(p.username().trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (upper.isEmpty()) return Map.of();
        Map<String, String> out = new java.util.HashMap<>();
        try {
            for (Object[] row : users.findPushPrefRowsByUpperUsernames(upper)) {
                com.sitemonitor.model.AppUser u = UserPushRecipientResolver.pushPrefUser(row);
                if (u.getUsername() == null) continue;
                String skip = UserPushRecipientResolver.personalSkip(u, level, null, now);
                if (skip != null) out.put(u.getUsername().trim().toUpperCase(java.util.Locale.ROOT), skip);
            }
        } catch (RuntimeException e) {
            log.debug("Hatırlatma push tercihleri okunamadı (kural uygulanmadan gönderilir): {}", e.toString());
        }
        return out;
    }

    /** Kişinin push'u kişisel kural nedeniyle atlanıyor mu ({@link #personalSkips} sonucundan). */
    static boolean skippedFor(Map<String, String> skips, Person p) {
        if (skips == null || skips.isEmpty() || p.username() == null) return false;
        return skips.containsKey(p.username().trim().toUpperCase(java.util.Locale.ROOT));
    }

    /** Sorumlu bu bildirimi alabilir mi: istenen kanallardan en az biri ona ulaşır. */
    static boolean reachable(Person p, boolean wantMail, boolean wantPush) {
        boolean mail = wantMail && p.email() != null && p.email().contains("@");
        boolean pushable = wantPush && !p.pushOptOut() && p.username() != null && !p.username().isBlank();
        return mail || pushable;
    }

    /**
     * Talep eski bir döneme mi ait: hedef bildirimlerinde başvurunun hedefi hatırlatmanın BUGÜNKÜ hedefinden farklıysa
     * (tamamlanıp sonraki döneme geçti, tarihi / saati değişti → {@link #SKIPPED_STALE_TARGET}); ön uyarı hedef ANI geldikten
     * sonra ({@link #SKIPPED_PRE_SUPERSEDED}), gecikme hedef anından önce ({@link #SKIPPED_STALE_TARGET}), hedef bildirimi
     * hedef GÜNÜ geçtikten sonra ({@link #SKIPPED_DUE_SUPERSEDED}); geçerlilik sorusunda çapa değiştiyse (teyit edildi).
     * Dönüş: iz metni ya da null (geçerli).
     */
    static String staleReason(ReminderNotice row, Reminder r, LocalDate due, LocalTime st, Instant now) {
        String kind = row.getKind();
        if (ReminderRules.KIND_VALIDITY.equals(kind)) {
            if (!ReminderRules.validityApplies(r.getRepeatUnit(), due)) return SKIPPED_STALE_VALIDITY;
            LocalDate anchor = ReminderRules.storedDate(r.getValidConfirmedAt());
            if (anchor == null && r.getCreatedAt() != null) {
                Instant ci = parse(r.getCreatedAt());
                if (ci != null) anchor = ReminderRules.today(ci);
            }
            return anchor != null && ("val:" + anchor).equals(row.getRefKey()) ? null : SKIPPED_STALE_VALIDITY;
        }
        String target = ReminderRules.targetKey(due, r.getDueTime(), st);
        if (target == null || !target.equals(ReminderRules.refTarget(row.getRefKey()))) return SKIPPED_STALE_TARGET;
        Instant dueAt = ReminderRules.dueMoment(due, r.getDueTime(), st);
        // Ön uyarı / gecikme hedef ANINA göre (takvim gününe göre değil): 23:30'luk hatırlatmanın 1 günlük ön uyarısı gece
        // yarısından sonra (sistem bakımı bitti, yeniden deneme) hâlâ geçerli; hedef anı geldiyse yerini hedef bildirimi aldı.
        if (ReminderRules.KIND_PRE.equals(kind) && !now.isBefore(dueAt)) return SKIPPED_PRE_SUPERSEDED;
        if (ReminderRules.KIND_OVERDUE.equals(kind) && now.isBefore(dueAt)) return SKIPPED_STALE_TARGET;
        // Gecikme günü değiştiyse (deneme gece yarısını geçti) bugünün gecikme bildirimi — yeni gün sayısıyla — yerini alır:
        // dünkü denemenin "k gündür" postası bugün gidip bugünün anında ikinci bir posta daha gitmez.
        if (ReminderRules.KIND_OVERDUE.equals(kind)) {
            Long k = ReminderRules.overdueDay(row.getRefKey());
            long today = Math.min(ChronoUnit.DAYS.between(due, ReminderRules.today(now)), ReminderRules.MAX_OVERDUE_DAYS);
            if (k == null || k != today) return SKIPPED_OVERDUE_SUPERSEDED;
        }
        // Hedef bildirimi yalnız hedef GÜNÜNDE: ertesi güne kalan bir deneme geçmiş günün "zamanı geldi" postasını atmaz,
        // o günün gecikme bildirimi (ReminderRules.mainDue) yerini alır.
        if (ReminderRules.KIND_DUE.equals(kind) && ReminderRules.today(now).isAfter(due)) return SKIPPED_DUE_SUPERSEDED;
        return null;
    }

    /**
     * Talep satırının {@code cycle_target}'ı: başvurudaki hedefin GÜNÜ (sütun 10 karakter); geçerlilikte çapa günü. Yalnız
     * bilgi amaçlı yazılır; eskimiş talep kararı {@link #staleReason} ile başvurudan verilir.
     */
    static String cycleOf(String ref) {
        String t = ref != null && ref.startsWith("val:") ? ref.substring(4) : ReminderRules.refTarget(ref);
        if (t == null) return null;
        return t.length() > 10 ? t.substring(0, 10) : t;
    }

    /** Yönetici (etkin), yoksa lider (etkin); ikisi de yoksa null. */
    private Person manager(Team team) {
        if (team == null) return null;
        Person m = team.getManagerId() == null ? null : person(team.getManagerId());
        if (m != null && m.active()) return m;
        Person l = team.getLeaderId() == null ? null : person(team.getLeaderId());
        return l != null && l.active() ? l : null;
    }

    private Person person(Long id) {
        if (id == null) return null;
        List<Object[]> rows = users.findOnCallReminderRows(List.of(id));
        if (rows.isEmpty()) return null;
        Object[] x = rows.get(0);
        String dn = x[2] instanceof String s && !s.isBlank() ? s : (String) x[1];
        return new Person((Long) x[0], (String) x[1], dn, (String) x[3], Boolean.TRUE.equals(x[4]), Boolean.TRUE.equals(x[5]),
                (String) x[6]);
    }

    /** Yarıda kalmış talepler → UNKNOWN + tek iz; yeniden gönderilmez. */
    int sweepStale(Instant now) {
        int n = 0;
        try {
            List<ReminderNotice> stale = notices.findByStatusAndClaimedAtLessThanOrderByIdAsc("SENDING",
                    ISO(now.minus(STALE_SENDING)), PageRequest.of(0, 100));
            for (ReminderNotice r : stale) {
                if (notices.markUnknown(r.getId(), ISO(now)) == 1) {
                    n++;
                    saveLog(triggerOf(r.getKind()), "[Site Monitor] Hatırlatma #" + r.getReminderId(), "-", "", FAILED_UNKNOWN,
                            null, now);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Yarıda kalmış hatırlatma talepleri okunamadı: {}", e.toString());
        }
        return n;
    }

    /** FAILED talepleri (≤ 3 deneme, 10 dk arayla) yeniden gönderir — koşullu yeniden talep. */
    int retryFailed(Instant now) {
        int failed = 0;
        try {
            List<ReminderNotice> rows = notices.findRetryable(MAX_ATTEMPTS, ISO(now.minus(RETRY_AFTER)), PageRequest.of(0, 50));
            for (ReminderNotice row : rows) {
                if (stopping()) break;
                String claimedAt = ISO(now);
                if (notices.reclaim(row.getId(), claimedAt, MAX_ATTEMPTS, ISO(now.minus(RETRY_AFTER))) != 1) continue;
                if ("FAILED".equals(send(row, claimedAt, now))) failed++;
            }
        } catch (RuntimeException e) {
            log.debug("Başarısız hatırlatmalar okunamadı: {}", e.toString());
        }
        return failed;
    }

    private void finish(ReminderNotice row, String claimedAt, String status, String mail, String push, Instant now) {
        try {
            notices.finish(row.getId(), claimedAt, status, clip(mail, 255), clip(push, 40), ISO(now));
        } catch (RuntimeException e) {
            log.warn("Hatırlatma son durumu yazılamadı (satır {}): {}", row.getId(), e.toString());
        }
    }

    private boolean muted() {
        try {
            return systemMaintenance != null && systemMaintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void saveLog(String trigger, String subject, String name, String addresses, String status, String html, Instant now) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(LOG_TS.format(now));
            n.setRecipientName(name);
            n.setRecipientEmail(addresses == null ? "" : addresses);
            n.setRecipientRole("REMINDER");
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(trigger);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            notificationLogs.save(n);
        } catch (RuntimeException e) {
            log.warn("Hatırlatma günlük kaydı yazılamadı: {}", e.toString());
        }
    }

    static String recipientLabel(boolean team, String teamName, List<Person> direct) {
        if (team) return teamName == null ? "Takım" : teamName;
        if (direct.isEmpty()) return "-";
        List<String> names = new ArrayList<>();
        for (Person p : direct) names.add(p.name());
        return String.join(", ", names);
    }

    static String recipientEmails(List<Person> direct) {
        List<String> out = new ArrayList<>();
        for (Person p : direct) if (p.email() != null) out.add(p.email());
        return String.join(", ", out);
    }

    static String triggerOf(String kind) {
        return switch (kind == null ? "" : kind) {
            case ReminderRules.KIND_PRE -> TRIGGER_PRE;
            case ReminderRules.KIND_DUE -> TRIGGER_DUE;
            case ReminderRules.KIND_OVERDUE -> TRIGGER_OVERDUE;
            case ReminderRules.KIND_ESCALATE -> TRIGGER_ESCALATION;
            default -> TRIGGER_VALIDITY;
        };
    }

    static Instant parse(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Instant.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code notification_logs.sent_at} biçimi (diğer işlerle aynı: bölge eksiz UTC). */
    private static final java.time.format.DateTimeFormatter LOG_TS =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

    static String ISO(Instant at) {
        return ReminderService.ISO.format(at.truncatedTo(ChronoUnit.SECONDS));
    }

    private static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
