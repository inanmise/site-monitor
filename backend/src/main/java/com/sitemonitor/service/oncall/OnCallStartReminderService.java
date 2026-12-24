package com.sitemonitor.service.oncall;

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
    /**
     * Tercih okuma imleci (pod belleği): bir tur en çok {@link #MAX_PREFS_PER_TICK} tercih okur; sayfa dolduysa sonraki tur
     * son kullanıcı kimliğinden devam eder, dolmadıysa başa döner. Böylece tavanı aşan tercihler de birkaç turda bir
     * okunur (hatırlatma penceresi ≥ 15 dk, tur 60 sn). Pod ölünce sıfırlanır — talep satırı aynı dilimi iki kez göndermez.
     */
    private volatile long prefCursor = Long.MIN_VALUE;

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

    /** Tur aralığı = yan iş koşucusundaki sabit gecikme (bu pod'daki son turun bitişi + aralık). */
    @Value("${site.monitor.oncall.start-reminder.tick-ms:60000}")
    long tickMs = 60_000L;

    /**
     * Zamanlanmış tık — ucuz kapı: hiç açık tercih yoksa tek {@code exists} sorgusu, kilit yok. Gövde (kilit + tur) pod'un
     * YAN İŞ koşucusunda koşar ({@code SideJob.fixedDelay}; İ3 bağımsız inceleme #4) — e-posta gönderimi paylaşılan 8 iş
     * parçacıklı {@code @Scheduled} havuzunu tutmaz. Koşucu yoksa / üstlenmezse (sahte zamanlayıcı) satır içi.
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
        Runnable body = () -> {
            if (!closing) s.runWithSchedulerLock(LOCK_NAME, this::tickAndLog);
        };
        if (!s.offloadSideJob(com.sitemonitor.service.schedule.SideJob.fixedDelay(LOCK_NAME, tickMs, body))) body.run();
    }

    /** Hatırlatma alıcısı — dar satır (fotoğraf okunmaz). */
    record Recipient(Long id, String username, String displayName, String email, Boolean active, Boolean pushOptOut,
                     String pushLang) {
        String name() {
            return displayName != null && !displayName.isBlank() ? displayName : username;
        }
    }

    /** Kimlik → alıcı, 500'lük parçalarla tek dar okuma (kişi başına {@code findById} yok). Okunamazsa boş. */
    private Map<Long, Recipient> recipients(java.util.Collection<Long> ids) {
        Map<Long, Recipient> out = new HashMap<>();
        List<Long> all = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(ids));
        for (int i = 0; i < all.size(); i += 500) {
            for (Object[] r : users.findOnCallReminderRows(all.subList(i, Math.min(all.size(), i + 500)))) {
                if (r == null || r.length < 7 || !(r[0] instanceof Number id)) continue;
                out.put(id.longValue(), new Recipient(id.longValue(), (String) r[1], (String) r[2], (String) r[3],
                        (Boolean) r[4], (Boolean) r[5], (String) r[6]));
            }
        }
        return out;
    }

    /** Bu turda gönderilecek bir hatırlatma adayı. */
    private record Candidate(Recipient user, OnCallReminderPref pref, OnCallService.PersonalSlot slot) { }

    private void tickAndLog() {
        TickResult r = tick(Instant.now(clock));
        if (r.sent() + r.skipped() + r.failed() + r.unknown() > 0) {
            log.info("Nöbet başlangıç hatırlatması turu: {} gönderildi, {} atlandı, {} başarısız, {} yarıda kalmış",
                    r.sent(), r.skipped(), r.failed(), r.unknown());
        }
    }

    /**
     * Bir tur (kilit çağıranda). Sorgu sayısı SABİT (İ3 bağımsız inceleme #4): tercihler + alıcılar (dar, 500'lük parça) +
     * çizelge bağlamı (etkin çizelgeler + yer değiştirmeler, BİR kez) + aday takımlar; açık alarm sayısı yalnız gönderilecek
     * hatırlatmanın takımı için.
     */
    public TickResult tick(Instant now) {
        int sent = 0, skipped = 0, failed = 0, unknown = sweepStale(now);
        prune(now);
        List<OnCallReminderPref> list;
        try {
            list = prefs.findByEnabledTrueAndUserIdGreaterThanOrderByUserIdAsc(prefCursor, PageRequest.of(0, MAX_PREFS_PER_TICK));
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatma tercihleri okunamadı — tur atlandı: {}", e.toString());
            return new TickResult(0, 0, 0, unknown);
        }
        // Sayfa dolduysa sonraki tur son kimlikten devam eder; dolmadıysa başa döner. İmleç yalnız tur bu sayfayı gerçekten
        // işlediğinde ilerler (kişiler / çizelgeler okunamazsa aynı sayfa sonraki turda yeniden denenir).
        long nextCursor = list.size() >= MAX_PREFS_PER_TICK && list.get(list.size() - 1) != null
                && list.get(list.size() - 1).getUserId() != null
                ? list.get(list.size() - 1).getUserId() : Long.MIN_VALUE;
        List<OnCallReminderPref> wanted = new java.util.ArrayList<>();
        for (OnCallReminderPref p : list) {
            if (p == null || p.getUserId() == null || !MINUTES.contains(p.getMinutesBefore())) continue;
            if (Boolean.TRUE.equals(p.getPush()) || Boolean.TRUE.equals(p.getMail())) wanted.add(p);
        }
        if (wanted.isEmpty()) {
            prefCursor = nextCursor;
            return new TickResult(0, 0, 0, unknown);
        }
        Map<Long, Recipient> people;
        OnCallService.PersonalContext ctx;
        try {
            people = recipients(wanted.stream().map(OnCallReminderPref::getUserId).toList());
            ctx = onCall.personalContext(now.minusSeconds(1));
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması için kişiler / çizelgeler okunamadı — tur atlandı: {}", e.toString());
            return new TickResult(0, 0, 0, unknown);
        }
        List<Candidate> candidates = new java.util.ArrayList<>();
        for (OnCallReminderPref p : wanted) {
            if (closing || (scheduler != null && scheduler.sideJobsStopping())) break;
            Recipient u = people.get(p.getUserId());
            if (u == null || Boolean.FALSE.equals(u.active())) continue;   // pasif / silinmiş: hatırlatma yok
            Instant windowEnd = now.plus(Duration.ofMinutes(p.getMinutesBefore()));
            OnCallService.PersonalTimeline tl;
            try {
                tl = onCall.personalSlots(ctx, u.id(), now.minusSeconds(1), windowEnd.plusSeconds(1));
            } catch (RuntimeException e) {
                log.debug("Nöbet dilimleri hesaplanamadı (kişi {}): {}", u.id(), e.toString());
                continue;
            }
            for (OnCallService.PersonalSlot slot : tl.slots()) {
                if (slot.inProgress() || slot.start().isBefore(now) || slot.start().isAfter(windowEnd)) continue;
                // Kişi bu andan hemen önce de AYNI takımda nöbetçiyse (kendi rotasyon diliminin ardından gelen kendi yer
                // değiştirmesi ya da tersi) nöbeti BAŞLAMIYOR, sürüyor — "nöbetiniz başlıyor" yanlış olur (inceleme #6)
                if (u.id().equals(ctx.userAt(slot.teamId(), slot.start().minusMillis(1)))) continue;
                candidates.add(new Candidate(u, p, slot));
            }
        }
        if (candidates.isEmpty()) {
            prefCursor = nextCursor;
            return new TickResult(0, 0, 0, unknown);
        }
        // Pasif ya da silinmiş takımın dilimine hatırlatma yok (inceleme #7) — aday takımlar tek okumayla
        Map<Long, Team> teamById = new HashMap<>();
        try {
            for (Team t : teams.findAllById(candidates.stream().map(c -> c.slot().teamId()).distinct().toList())) {
                if (t != null && t.getId() != null) teamById.put(t.getId(), t);
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması için takımlar okunamadı — tur atlandı: {}", e.toString());
            return new TickResult(0, 0, 0, unknown);
        }
        // İmleç ancak bütün okumalar (kişiler, çizelgeler, takımlar) başarılıysa ilerler (2026-12-24 inceleme): takımlar
        // okunamazsa aynı sayfa sonraki turda yeniden denenir. Gönderim döngüsünün kendisi talep satırlarıyla korunur.
        prefCursor = nextCursor;
        Map<Long, java.util.Optional<Long>> openByTeam = new HashMap<>();
        for (Candidate c : candidates) {
            if (closing || (scheduler != null && scheduler.sideJobsStopping())) break;
            Team team = teamById.get(c.slot().teamId());
            if (team == null || Boolean.FALSE.equals(team.getActive())) continue;
            Long open = openByTeam.computeIfAbsent(team.getId(), k -> java.util.Optional.ofNullable(openAlertsOf(k))).orElse(null);
            String name = team.getName() == null || team.getName().isBlank() ? "Takım #" + team.getId() : team.getName();
            String outcome = remind(c.user(), c.pref(), c.slot(), now, open, name);
            switch (outcome) {
                case "SENT", "PARTIAL" -> sent++;
                case "SKIPPED" -> skipped++;
                case "FAILED" -> failed++;
                default -> { /* zaten talep edilmiş */ }
            }
        }
        return new TickResult(sent, skipped, failed, unknown);
    }

    /** Talep → gönder → son durum. Dönüş: SENT | PARTIAL | SKIPPED | FAILED | CLAIMED_ELSEWHERE. */
    String remind(Recipient u, OnCallReminderPref p, OnCallService.PersonalSlot slot, Instant now, Long open, String teamName) {
        String slotKey = ISO.format(slot.start());
        String claimedAt = ISO.format(now);
        OnCallStartReminder row = new OnCallStartReminder();
        row.setUserId(u.id());
        row.setTeamId(slot.teamId());
        row.setSlotStart(slotKey);
        row.setStatus("SENDING");
        row.setClaimedAt(claimedAt);
        row.setCreatedAt(claimedAt);
        try {
            if (reminders.existsByUserIdAndTeamIdAndSlotStart(u.id(), slot.teamId(), slotKey)) return "CLAIMED_ELSEWHERE";
            row = reminders.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            return "CLAIMED_ELSEWHERE";   // başka pod / tur talep etti
        } catch (RuntimeException e) {
            log.warn("Nöbet hatırlatması talep edilemedi (kişi {}, takım {}): {}", u.id(), slot.teamId(), e.toString());
            return "CLAIMED_ELSEWHERE";
        }
        boolean en = PushI18n.isEn(u.pushLang());
        // Metin GERÇEK kalan süreyi söyler: tercih yeni açıldıysa ya da pod bir süre durduysa dilim seçilen süreden daha yakın
        // olabilir ("60 dk sonra" demek yanlış olurdu).
        OnCallStartReminderMail.Info info = new OnCallStartReminderMail.Info(u.name(), teamName, slot.start(), slot.end(),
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
                String addr = u.email() == null ? "" : u.email().trim();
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
                            List.of(new UserPushService.DirectRecipient(u.username(), u.name(),
                                    Boolean.TRUE.equals(u.pushOptOut()), u.pushLang(), null)),
                            slot.teamId(), TRIGGER, "WARNING", PUSH_TYPE, teamName, text,
                            "oncall-start:" + slot.teamId() + ":" + u.id() + ":" + slotKey);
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
            log.warn("Nöbet hatırlatması gönderilemedi (kişi {}, takım {}): {}", u.id(), slot.teamId(), e.toString());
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
                    Recipient u = recipients(List.of(r.getUserId())).get(r.getUserId());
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

    /**
     * Takımın SAHİBİ olduğu açık alarm sayısı — {@code AlertOwnership} kuralı (İ3 bağımsız inceleme #8): damga + envanter
     * gibi yönlenen alarmlarda alan adının envanter SY / UG takımı (damgasız sertifika / erişilebilirlik / envanter türevi
     * Port-DNS alarmları da sayılır; başka takımın bağımsız izlemesi envanterden sahip almaz). Okunamazsa null (postada sayı
     * yazılmaz, 0 denmez).
     */
    Long openAlertsOf(Long teamId) {
        if (alertEvents == null || teamId == null) return null;
        try {
            java.util.Set<Long> ids = new java.util.HashSet<>();
            for (Object[] r : alertEvents.findOpenOwnershipRowsForTeam(teamId)) {
                if (r == null || r.length < 4 || !(r[0] instanceof Number id)) continue;
                Long stamp = r[1] instanceof Number t ? t.longValue() : null;
                boolean owned = teamId.equals(stamp);
                if (!owned) {
                    com.sitemonitor.model.AlertEvent ev = new com.sitemonitor.model.AlertEvent();
                    ev.setTeamId(stamp);
                    ev.setAlertType(r[2] == null ? null : String.valueOf(r[2]));
                    ev.setContextJson(r[3] == null ? null : String.valueOf(r[3]));
                    owned = com.sitemonitor.service.AlertOwnership.routesLikeInventory(ev);   // alan adı sorguda takımın envanterinde
                }
                if (owned) ids.add(id.longValue());
            }
            return (long) ids.size();
        } catch (RuntimeException e) {
            log.debug("Nöbet hatırlatması: açık alarm sayısı okunamadı (takım {}): {}", teamId, e.toString());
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

    private void saveLog(Recipient u, String subject, String status, String html) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(u.name());
            n.setRecipientEmail(u.email() == null ? "" : u.email());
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
