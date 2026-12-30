package com.sitemonitor.service.mydash;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.MydashMailSend;
import com.sitemonitor.model.MydashMailSubscription;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MydashMailSendRepository;
import com.sitemonitor.repository.MydashMailSubscriptionRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PushI18n;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.MydashSummaryMail;
import jakarta.servlet.http.HttpSession;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Kişisel Panom sabah özeti (P-D, 2026-12-25). VARSAYILAN KAPALI: yalnız {@code mydash_mail_subscriptions}'ta açık aboneliği
 * olan kişiye, seçtiği saatte (Türkiye saati; isteğe bağlı yalnız hafta içi) seçtiği panonun özet sayıları + liste kutularının
 * ilk satırları + en çok 5 kayıtlı görünüm bağlantısı. İçerik KİŞİNİN KENDİ izin ve kapsamıyla kurulur
 * ({@link MydashSessionFactory} + {@link MydashSummaryBuilder}) — başka kimsenin verisi girmez, kapsam genişlemez.
 *
 * <p><b>Çok pod:</b> tur {@code scheduler_lock} {@value #LOCK_NAME} altında, yan iş koşucusunda; her gönderim önce
 * {@code mydash_mail_sends} satırıyla TALEP edilir (kişi × Türkiye günü tekil) → gönder → koşullu son durum. 15 dk'dan eski
 * SENDING satırı UNKNOWN olur, tek bir {@code FAILED: sonuç bilinmiyor} izi yazılır, ASLA yeniden gönderilmez.
 * Sistem bakımı susturması talep almadan bekler; pencere kapanmak üzereyken (son 10 dk) o günün özeti SKIPPED izlenir.
 * Pasif kişi / e-postası olmayan kişi o gün için bir kez SKIPPED izlenir; silinmiş kişinin aboneliği kaldırılır. Her karar
 * tek bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alertEventId 0); posta gövdesi SAKLANMAZ (kişisel
 * kapsam verisi SMTP günlüğünde durmaz — yeniden gönderim {@code NO_BODY} ile reddedilir).
 */
@Slf4j
@Service
public class MydashMailService {

    /** Kalıcı adlar — değiştirme. */
    public static final String LOCK_NAME = "mydash-mail-summary";
    public static final String TRIGGER = "MYDASH_SUMMARY";

    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final Duration STALE_SENDING = Duration.ofMinutes(15);
    static final Duration RETENTION = Duration.ofDays(60);
    /** Sistem bakımı susturmasında bekleme sınırı: pencerenin son 10 dakikasında o günün özeti SKIPPED izlenir. */
    static final Duration MAINT_LAST_CHANCE = Duration.ofMinutes(10);
    static final int SUB_PAGE = 500;
    static final int MAX_SUBS_PER_TICK = 5000;
    static final int MAX_SENDS_PER_TICK = 200;
    static final int ID_CHUNK = 500;

    static final String SKIPPED_INACTIVE = "SKIPPED: pasif kullanıcı";
    static final String SKIPPED_NO_EMAIL = "SKIPPED: kişinin e-posta adresi yok";
    static final String SKIPPED_MAINTENANCE = "SKIPPED: sistem bakımı";
    static final String SKIPPED_DELETED = "SKIPPED: kullanıcı silinmiş — abonelik kaldırıldı";
    static final String SKIPPED_NO_MAIL_SERVICE = "SKIPPED: e-posta servisi yok";
    static final String FAILED_UNKNOWN = "FAILED: sonuç bilinmiyor — gönderen pod durdu; yeniden gönderilmedi";

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final MydashMailSubscriptionRepository subs;
    private final MydashMailSendRepository sends;
    private final AppUserRepository users;
    private final MydashSessionFactory sessions;
    private final MydashSummaryBuilder builder;
    private final NotificationLogRepository notificationLogs;

    @Autowired(required = false)
    private SchedulerService scheduler;
    @Autowired(required = false)
    private EmailNotificationService email;
    @Autowired(required = false)
    private SystemMaintenanceService systemMaintenance;

    @Value("${site.monitor.app.base-url:}")
    String appUrl = "";

    /** Önyükleme anahtarı — kapalıysa tur hiçbir şey yapmaz (abonelik ayarı yine kaydedilir, ekran "kapalı" der). */
    @Value("${site.monitor.mydash.mail.enabled:true}")
    boolean serviceEnabled = true;

    @Value("${site.monitor.mydash.mail.tick-ms:60000}")
    long tickMs = 60_000L;

    Clock clock = Clock.systemUTC();

    private volatile boolean closing;
    private volatile long lastPruneMs;
    /** Pod başına sayfa imleci: tur sınırına takılırsa bir sonraki tur kaldığı yerden sürer. */
    private volatile long cursor = Long.MIN_VALUE;

    public MydashMailService(MydashMailSubscriptionRepository subs, MydashMailSendRepository sends, AppUserRepository users,
                             MydashSessionFactory sessions, MydashSummaryBuilder builder,
                             NotificationLogRepository notificationLogs) {
        this.subs = subs;
        this.sends = sends;
        this.users = users;
        this.sessions = sessions;
        this.builder = builder;
        this.notificationLogs = notificationLogs;
    }

    void setScheduler(SchedulerService s) { this.scheduler = s; }
    void setEmail(EmailNotificationService e) { this.email = e; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    public boolean serviceEnabled() { return serviceEnabled; }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() { closing = true; }

    /**
     * Dakikalık tik. Açık abonelik yoksa tek bir varlık sorgusu (kilit yok). Gövde yan iş koşucusunda kilit altında koşar —
     * paylaşılan 8 parçacıklı {@code @Scheduled} havuzunu tutmaz. Koşucu yoksa / üstlenmezse (sahte zamanlayıcı) satır içi.
     */
    @Scheduled(fixedDelayString = "${site.monitor.mydash.mail.tick-ms:60000}",
               initialDelayString = "${site.monitor.mydash.mail.initial-delay-ms:110000}")
    public void scheduledTick() {
        if (closing || !serviceEnabled) return;
        try {
            if (!subs.existsByEnabledTrue() && !sends.existsByStatus(ST_SENDING)) return;
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: abonelik okunamadı: {}", e.getClass().getSimpleName());
            return;
        }
        SchedulerService s = scheduler;
        if (s == null) { tickAndLog(); return; }
        Runnable body = () -> { if (!closing) s.runWithSchedulerLock(LOCK_NAME, this::tickAndLog); };
        if (!s.offloadSideJob(com.sitemonitor.service.schedule.SideJob.fixedDelay(LOCK_NAME, tickMs, body))) body.run();
    }

    /** Tur sonucu (testler için). */
    public record Counts(int sent, int skipped, int failed, int unknown, int waited) { }

    private void tickAndLog() {
        Counts c = tick(Instant.now(clock));
        if (c.sent() + c.skipped() + c.failed() + c.unknown() > 0) {
            log.info("Sabah özeti turu: {} gönderildi, {} atlandı, {} başarısız, {} sonucu bilinmiyor, {} bakımda bekliyor",
                    c.sent(), c.skipped(), c.failed(), c.unknown(), c.waited());
        }
    }

    /** Alıcının dar satırı. */
    record Recipient(Long id, String username, String displayName, String email, Boolean active, String pushLang) {
        String name() { return displayName != null && !displayName.isBlank() ? displayName : username; }
    }

    private boolean stopping() {
        return closing || (scheduler != null && scheduler.sideJobsStopping());
    }

    /** Bir tur (kilit altında). Paket görünürlüğü testler içindir. */
    Counts tick(Instant now) {
        int unknown = sweepStale(now);
        settleQueued();
        prune(now);
        int sent = 0, skipped = 0, failed = 0, waited = 0, attempts = 0, read = 0;
        long cur = cursor;
        boolean capped = false;
        outer:
        while (read < MAX_SUBS_PER_TICK) {
            List<MydashMailSubscription> page;
            try {
                page = subs.findByEnabledTrueAndUserIdGreaterThanOrderByUserIdAsc(cur, PageRequest.of(0, SUB_PAGE));
            } catch (RuntimeException e) {
                log.warn("Sabah özeti: abonelikler okunamadı — tur atlandı: {}", e.getClass().getSimpleName());
                return new Counts(sent, skipped, failed, unknown, waited);
            }
            if (page.isEmpty()) { cur = Long.MIN_VALUE; break; }
            read += page.size();
            Map<Long, MydashMailRules.Due> due = new LinkedHashMap<>();
            Map<Long, MydashMailSubscription> byUser = new HashMap<>();
            for (MydashMailSubscription s : page) {
                MydashMailRules.Due d = MydashMailRules.due(s.getSendTime(), !Boolean.FALSE.equals(s.getWeekdaysOnly()), now);
                if (d != null) { due.put(s.getUserId(), d); byUser.put(s.getUserId(), s); }
            }
            Set<Long> claimed;
            Map<Long, Recipient> recipients;
            try {
                claimed = claimedOf(due);
                List<Long> open = new ArrayList<>();
                for (Long id : due.keySet()) if (!claimed.contains(id)) open.add(id);
                recipients = recipients(open);
            } catch (RuntimeException e) {
                log.warn("Sabah özeti: alıcılar okunamadı — tur atlandı: {}", e.getClass().getSimpleName());
                return new Counts(sent, skipped, failed, unknown, waited);
            }
            for (Map.Entry<Long, MydashMailRules.Due> en : due.entrySet()) {
                Long uid = en.getKey();
                if (claimed.contains(uid)) continue;
                if (stopping()) { capped = true; cur = uid - 1; break outer; }
                if (attempts >= MAX_SENDS_PER_TICK) { capped = true; cur = uid - 1; break outer; }
                attempts++;
                String outcome = handle(byUser.get(uid), en.getValue(), recipients.get(uid), now);
                switch (outcome) {
                    case ST_SENT -> sent++;
                    case ST_SKIPPED -> skipped++;
                    case ST_FAILED -> failed++;
                    case "WAIT" -> waited++;
                    default -> { }
                }
            }
            cur = page.get(page.size() - 1).getUserId();
            if (page.size() < SUB_PAGE) { cur = Long.MIN_VALUE; break; }
        }
        if (!capped && read >= MAX_SUBS_PER_TICK) {
            // Sınıra takıldı: sonraki tur buradan sürer.
            capped = true;
        }
        cursor = capped ? cur : Long.MIN_VALUE;
        return new Counts(sent, skipped, failed, unknown, waited);
    }

    private Set<Long> claimedOf(Map<Long, MydashMailRules.Due> due) {
        Map<String, List<Long>> byDay = new HashMap<>();
        for (Map.Entry<Long, MydashMailRules.Due> e : due.entrySet()) {
            byDay.computeIfAbsent(e.getValue().day().toString(), k -> new ArrayList<>()).add(e.getKey());
        }
        Set<Long> out = new HashSet<>();
        for (Map.Entry<String, List<Long>> e : byDay.entrySet()) {
            List<Long> ids = e.getValue();
            for (int i = 0; i < ids.size(); i += ID_CHUNK) {
                out.addAll(sends.findClaimedUserIds(e.getKey(), ids.subList(i, Math.min(ids.size(), i + ID_CHUNK))));
            }
        }
        return out;
    }

    private Map<Long, Recipient> recipients(List<Long> ids) {
        Map<Long, Recipient> out = new HashMap<>();
        for (int i = 0; i < ids.size(); i += ID_CHUNK) {
            for (Object[] r : users.findOnCallReminderRows(ids.subList(i, Math.min(ids.size(), i + ID_CHUNK)))) {
                Long id = (Long) r[0];
                out.put(id, new Recipient(id, (String) r[1], (String) r[2], (String) r[3], (Boolean) r[4], (String) r[6]));
            }
        }
        return out;
    }

    /** Bir abonenin bugünkü kararı. Dönüş: SENT / SKIPPED / FAILED / WAIT / ELSEWHERE. */
    String handle(MydashMailSubscription sub, MydashMailRules.Due due, Recipient r, Instant now) {
        Long uid = sub.getUserId();
        String day = due.day().toString();
        if (r == null) {
            // Kişi silinmiş: aboneliği kaldır (yalnız kaldıran pod iz yazar).
            try {
                if (subs.deleteByUser(uid) == 1) {
                    sends.deleteByUser(uid);
                    saveLog("Kullanıcı #" + uid, null, null, SKIPPED_DELETED);
                    return ST_SKIPPED;
                }
            } catch (RuntimeException e) {
                log.warn("Sabah özeti: silinmiş kişinin aboneliği kaldırılamadı (user={}): {}", uid, e.getClass().getSimpleName());
            }
            return "ELSEWHERE";
        }
        String addr = r.email() == null ? "" : r.email().trim();
        boolean en = PushI18n.isEn(r.pushLang());
        String subject = MydashSummaryMail.subject(due.day(), en);
        if (Boolean.FALSE.equals(r.active())) {
            // Pasif hesap: talep her gün yazılır; iz yalnız pasifliğin ilk günü (gürültü yok).
            boolean repeat = previouslyInactive(uid, day);
            MydashMailSend c = claim(uid, day, ST_SKIPPED, SKIPPED_INACTIVE, subject, now);
            if (c == null) return "ELSEWHERE";
            if (!repeat) saveLog(r.name(), addr, subject, SKIPPED_INACTIVE);
            return ST_SKIPPED;
        }
        if (muted()) {
            if (now.plus(MAINT_LAST_CHANCE).isBefore(due.windowEnd())) return "WAIT";
            return claimSkipped(uid, day, r, addr, subject, SKIPPED_MAINTENANCE, now);
        }
        if (addr.isEmpty() || !addr.contains("@")) {
            return claimSkipped(uid, day, r, null, subject, SKIPPED_NO_EMAIL, now);
        }
        MydashMailSend claim = claim(uid, day, ST_SENDING, null, subject, now);
        if (claim == null) return "ELSEWHERE";
        try {
            Optional<AppUser> full = users.findById(uid);
            if (full.isEmpty() || Boolean.FALSE.equals(full.get().getActive())) {
                saveLog(r.name(), addr, subject, SKIPPED_INACTIVE);
                finish(claim, ST_SKIPPED, SKIPPED_INACTIVE, null, now);
                return ST_SKIPPED;
            }
            HttpSession session = sessions.forUser(full.get());
            String base = MydashMailRules.base(appUrl);
            MydashSummary summary = builder.build(session, uid, sub.getDashboardId(),
                    MydashMailRules.parseViews(sub.getSavedViews()), base);
            MailDoc.Mail m = MydashSummaryMail.build(new MydashSummaryMail.Info(summary, r.name(), due.day(), base), en);
            String status = email == null ? SKIPPED_NO_MAIL_SERVICE
                    : email.sendHtml(new String[]{addr}, null, subject, m.html(), m.text(), null, false, null);
            if (status == null) status = "FAILED: e-posta sonucu alınamadı";
            Long logId = saveLog(r.name(), addr, subject, status);
            String fin = statusOf(status);
            finish(claim, fin, status, logId, now);
            return fin;
        } catch (RuntimeException e) {
            String status = "FAILED: sabah özeti hazırlanamadı (" + e.getClass().getSimpleName() + ")";
            log.warn("Sabah özeti gönderilemedi (user={}): {}", uid, e.getClass().getSimpleName());
            saveLog(r.name(), addr, subject, status);
            finish(claim, ST_FAILED, status, null, now);
            return ST_FAILED;
        }
    }

    /** Posta sonucunun talep durumu: SENT / QUEUED → SENT, SKIPPED → SKIPPED, diğerleri FAILED. */
    static String statusOf(String mailStatus) {
        if (mailStatus == null) return ST_FAILED;
        if (mailStatus.startsWith("SENT") || mailStatus.startsWith("QUEUED")) return ST_SENT;
        return mailStatus.startsWith("SKIPPED") ? ST_SKIPPED : ST_FAILED;
    }

    /** Kişinin bir önceki talebi de "pasif kullanıcı" ile mi atlandı (okunamazsa hayır — iz yazılır). */
    private boolean previouslyInactive(Long uid, String day) {
        try {
            return sends.findTopByUserIdAndSendDayLessThanOrderBySendDayDesc(uid, day)
                    .map(s -> ST_SKIPPED.equals(s.getStatus()) && SKIPPED_INACTIVE.equals(s.getMailStatus()))
                    .orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String claimSkipped(Long uid, String day, Recipient r, String addr, String subject, String status, Instant now) {
        MydashMailSend c = claim(uid, day, ST_SKIPPED, status, subject, now);
        if (c == null) return "ELSEWHERE";
        saveLog(r.name(), addr, subject, status);
        return ST_SKIPPED;
    }

    /** Talep: (kişi, gün) satırı yoksa ekle. Başka pod aldıysa / okunamadıysa null. */
    private MydashMailSend claim(Long uid, String day, String status, String mailStatus, String subject, Instant now) {
        try {
            if (sends.existsByUserIdAndSendDay(uid, day)) return null;
            MydashMailSend row = new MydashMailSend();
            row.setUserId(uid);
            row.setSendDay(day);
            row.setStatus(status);
            row.setMailStatus(clip(mailStatus, 255));
            row.setMailSubject(clip(subject, 255));
            String at = ISO.format(now);
            row.setClaimedAt(at);
            row.setCreatedAt(at);
            if (!ST_SENDING.equals(status)) row.setFinishedAt(at);
            return sends.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            return null;
        } catch (RuntimeException e) {
            log.warn("Sabah özeti talebi yazılamadı (user={}): {}", uid, e.getClass().getSimpleName());
            return null;
        }
    }

    /** Talebin sonucu — 3 deneme (100 / 300 ms arayla); yazılamazsa SENDING kalır, eskime kuralı bitirir. */
    private void finish(MydashMailSend claim, String status, String mailStatus, Long logId, Instant now) {
        long[] waits = {0L, 100L, 300L};
        for (int i = 0; i < waits.length; i++) {
            if (waits[i] > 0) {
                try {
                    Thread.sleep(waits[i]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                sends.finishWithLog(claim.getId(), claim.getClaimedAt(), status, clip(mailStatus, 255),
                        ISO.format(now), logId);
                return;
            } catch (RuntimeException e) {
                if (i == waits.length - 1) {
                    log.warn("Sabah özeti sonucu yazılamadı (id={}): {}", claim.getId(), e.getClass().getSimpleName());
                }
            }
        }
    }

    /**
     * Kuyruğa giren (QUEUED) postaların gerçek sonucu: posta servisinin yeniden deneme
     * sonucu günlük satırına yazılır; talep satırı oradan koşullu olarak sonuçlanır.
     */
    int settleQueued() {
        int n = 0;
        try {
            for (MydashMailSend s : sends.findQueued(PageRequest.of(0, 100))) {
                String logStatus = notificationLogs.findEmailStatusById(s.getMailLogId()).orElse(null);
                if (logStatus == null || logStatus.startsWith("QUEUED")) continue;
                String fin = statusOf(logStatus);
                n += sends.settleQueued(s.getId(), s.getStatus(), s.getMailStatus(), fin, clip(logStatus, 255));
            }
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: kuyruktaki gönderimler sonuçlandırılamadı: {}", e.getClass().getSimpleName());
        }
        return n;
    }

    /** 15 dk'dan eski SENDING → UNKNOWN + tek iz (yeniden gönderilmez). */
    int sweepStale(Instant now) {
        int n = 0;
        try {
            List<MydashMailSend> stale = sends.findByStatusAndClaimedAtLessThanOrderByIdAsc(ST_SENDING,
                    ISO.format(now.minus(STALE_SENDING)), PageRequest.of(0, 100));
            for (MydashMailSend s : stale) {
                if (sends.markUnknown(s.getId(), ISO.format(now)) == 1) {
                    n++;
                    String name = "Kullanıcı #" + s.getUserId();
                    String addr = null;
                    try {
                        List<Object[]> rows = users.findOnCallReminderRows(List.of(s.getUserId()));
                        if (!rows.isEmpty()) {
                            Object[] r = rows.get(0);
                            Recipient rec = new Recipient((Long) r[0], (String) r[1], (String) r[2], (String) r[3],
                                    (Boolean) r[4], (String) r[6]);
                            name = rec.name();
                            addr = rec.email();
                        }
                    } catch (RuntimeException ignore) { /* iz adsız yazılır */ }
                    if (!alreadyTraced(s)) saveLog(name, addr, s.getMailSubject(), FAILED_UNKNOWN);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: yarım kalan gönderimler okunamadı: {}", e.getClass().getSimpleName());
        }
        return n;
    }

    /** Ölen pod gönderimini günlüğe yazıp sonuçlandıramadan durduysa ikinci (çelişen) iz yazılmaz. */
    private boolean alreadyTraced(MydashMailSend s) {
        if (s.getMailSubject() == null || s.getClaimedAt() == null) return false;
        try {
            return notificationLogs.existsByTriggerAndSubjectAndSentAtGreaterThanEqual(
                    TRIGGER, s.getMailSubject(), s.getClaimedAt());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void prune(Instant now) {
        long ms = now.toEpochMilli();
        if (ms - lastPruneMs < 3_600_000L) return;
        lastPruneMs = ms;
        try {
            sends.deleteCreatedBefore(ISO.format(now.minus(RETENTION)));
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: eski gönderim satırları silinemedi: {}", e.getClass().getSimpleName());
        }
    }

    private boolean muted() {
        try {
            // Susturma bittikten sonra telafi sürerken de bekle (notificationsHeld susturmayı da kapsar).
            return systemMaintenance != null
                    && (systemMaintenance.notificationsMuted() || systemMaintenance.notificationsHeld());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Kişinin son gönderim satırı (ayar ekranı için; okunamazsa boş). */
    public Optional<MydashMailSend> lastSend(Long userId) {
        try {
            return sends.findTopByUserIdOrderByIdDesc(userId);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Kişinin bugünkü gönderiminin Türkiye günü (sonraki gönderim hesabı için). */
    public static LocalDate dayOf(MydashMailSend s) {
        try { return s == null || s.getSendDay() == null ? null : LocalDate.parse(s.getSendDay()); }
        catch (RuntimeException e) { return null; }
    }

    private Long saveLog(String name, String addr, String subject, String status) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(name);
            n.setRecipientEmail(addr == null ? "" : addr);
            n.setRecipientRole("SELF");
            n.setSubject(subject);
            n.setMessage(null);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            return notificationLogs.save(n).getId();
        } catch (RuntimeException e) {
            log.warn("Sabah özeti izi yazılamadı: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private static String clip(String v, int max) {
        if (v == null) return null;
        return v.length() <= max ? v : v.substring(0, max);
    }
}
