package com.sitemonitor.service.dbquery;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.DbPasswordExpiryMail;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Veritabanı bağlantı hesabının parolası yakında doluyor bildirimi (2026-12-24, V-A madde 2).
 *
 * <p>Bağlantı denemesi ve günün ilk başarılı çalıştırması hesabın parola bitişini okuyup bağlantı satırına yazar
 * ({@link DbConnectionGuard#recordExpiry}). Bu iş saatte bir (yan iş koşucusunda, {@code scheduler_lock} {@value #LOCK})
 * 14 gün içinde dolacak hesapları bulur ve sahip takıma (takım adresi / varsayılan bildirim grubu + takım push'u) eşik başına
 * BİR bildirim gönderir — 14, 3 ve 1 gün ({@link DbPasswordExpiry#threshold}); aynı bitiş değeri için bir eşik bir kez,
 * parola yenilenip bitiş değişince sıfırdan.
 *
 * <ul>
 *   <li><b>Göndermeden önce sahiplen:</b> bağlantı satırında koşullu UPDATE ({@code claimPasswordNotice}); iki pod aynı
 *       eşiği iki kez göndermez. Sonuç koşullu yazılır (sahiplenme damgası).</li>
 *   <li><b>Sistem bakımı susturması:</b> susturma ya da yakalama sürerken sahiplenme yapılmaz — susturma bitince gider.</li>
 *   <li><b>Yarıda kalma:</b> {@link #STALE_MS}'den eski SENDING → {@code UNKNOWN} + bir iz (yalnız koşullu UPDATE'i kazanan
 *       pod yazar); YENİDEN GÖNDERİLMEZ.</li>
 *   <li><b>İz:</b> her karar bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği 0).</li>
 *   <li><b>En çok bir kez:</b> başarısız (FAILED) gönderim yeniden denenmez — sonraki eşik yine gider.</li>
 * </ul>
 */
@Slf4j
@Service
public class DbPasswordExpiryNotifier {

    public static final String TRIGGER = "DBQUERY_PASSWORD_EXPIRY";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "dbquery-password-notice";
    /** SENDING bu kadar eskiyse gönderen pod durmuş sayılır. */
    static final long STALE_MS = 15L * 60 * 1000;
    /** En çok bu kadar gün kala bildirilir (en gevşek eşik). */
    static final int MAX_DAYS = 14;
    /** Tek turda en çok bu kadar bağlantı. */
    static final int MAX_CANDIDATES = 500;
    /** Aday okuma sayfası ve sayfa sınırı (bir turda en çok PAGE_SIZE × MAX_PAGES satır okunur). */
    static final int PAGE_SIZE = 500;
    static final int MAX_PAGES = 20;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String SKIP_NO_TEAM = "SKIPPED: takım yok";
    static final String SKIP_TEAM_INACTIVE = "SKIPPED: takım pasif";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String RECIPIENTS_UNREADABLE = "FAILED: alıcılar okunamadı";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — gönderen pod yarıda durdu; yeniden gönderilmedi";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final DbConnectionProfileRepository profiles;
    private final AppSettingsService appSettings;
    private final EscalationService escalation;
    private final EmailNotificationService email;
    private final NotificationLogRepository notificationLogRepo;
    private final TeamRepository teamRepo;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.dbquery.password-notice.tick-ms:3600000}")
    private long tickMs = 3_600_000L;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;

    public DbPasswordExpiryNotifier(DbConnectionProfileRepository profiles, AppSettingsService appSettings,
                                    EscalationService escalation, EmailNotificationService email,
                                    NotificationLogRepository notificationLogRepo, TeamRepository teamRepo,
                                    ObjectProvider<SchedulerService> scheduler) {
        this.profiles = profiles;
        this.appSettings = appSettings;
        this.escalation = escalation;
        this.email = email;
        this.notificationLogRepo = notificationLogRepo;
        this.teamRepo = teamRepo;
        this.scheduler = scheduler;
    }

    /** Test kancaları. */
    void setPush(UserPushService push) { this.push = push; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    /** Tur sonucu (test + günlük). */
    public record Result(int claimed, int alreadyClaimed, int sent, int stale, boolean muted) { }

    @Scheduled(initialDelayString = "${site.monitor.dbquery.password-notice.initial-delay-ms:540000}",
            fixedDelayString = "${site.monitor.dbquery.password-notice.tick-ms:3600000}")
    public void scheduledRun() {
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(60_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now()));
        } catch (RuntimeException e) {
            log.warn("Veritabanı parola bitiş bildirimi turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    /** Kilit altında bir tur. Susturma açıkken sahiplenme yok (yarıda kalanlar yine kapatılır). */
    public Result runOnce(Instant now) {
        int stale = expireStale(now);
        if (muted()) {
            log.debug("Veritabanı parola bitiş bildirimi: sistem bakımı susturması açık — bu tur sahiplenme yok");
            return new Result(0, 0, 0, stale, true);
        }
        String until = ISO.format(now.plus(java.time.Duration.ofDays(MAX_DAYS + 1L)));
        int claimed = 0, already = 0, sent = 0, attempts = 0;
        String appUrl = safeAppUrl();
        long afterId = 0L;
        // Kimlik sırasıyla sayfa sayfa (≤ MAX_PAGES × PAGE_SIZE satır); sınır yalnız SAHİPLENME DENEMELERİNİ sayar —
        // bu eşiği zaten bildirilmiş satırlar sayılmaz, yeni bir adayın önünü kesmez (inceleme 2026-12-24).
        scan:
        for (int page = 0; page < MAX_PAGES; page++) {
            List<Object[]> rows = profiles.findPasswordNoticeCandidates(until, afterId,
                    org.springframework.data.domain.PageRequest.of(0, PAGE_SIZE));
            if (rows == null || rows.isEmpty()) break;
            for (Object[] r : rows) {
                Long rowId = asLong(r[0]);
                if (rowId != null && rowId > afterId) afterId = rowId;
                if (attempts >= MAX_CANDIDATES) break scan;
                Result one = consider(r, now, appUrl);
                if (one == null) continue;
                attempts++;
                claimed += one.claimed();
                already += one.alreadyClaimed();
                sent += one.sent();
            }
            if (rows.size() < PAGE_SIZE) break;
        }
        if (claimed > 0 || stale > 0) {
            log.info("Veritabanı parola bitiş bildirimi: {} bağlantı sahiplenildi, {} gönderildi, {} yarıda kalan kapatıldı",
                    claimed, sent, stale);
        }
        return new Result(claimed, already, sent, stale, false);
    }

    /**
     * Tek aday satır: eşiği bu bitiş için zaten bildirilmişse ya da hesaplanamıyorsa {@code null} (sahiplenme denemesi
     * yok, sınıra sayılmaz); aksi halde sahiplenmeyi dener ve sonucu (0/1 sayılar) döner.
     */
    private Result consider(Object[] r, Instant now, String appUrl) {
        Long id = asLong(r[0]);
        String expiresAt = str(r[7]);
        Instant exp = DbConnectionGuard.parse(expiresAt);
        if (id == null || exp == null) return null;
        Long days = DbPasswordExpiry.daysLeft(exp, now);
        Integer threshold = DbPasswordExpiry.threshold(days);
        if (threshold == null) return null;
        // Bu bitiş değeri için bu eşik (ya da daha sıkısı) zaten sahiplenildiyse: hiç denenmez (sorgu yok)
        String seenExp = str(r[8]);
        Integer seenThreshold = r[9] instanceof Number num ? num.intValue() : null;
        if (expiresAt.equals(seenExp) && seenThreshold != null && seenThreshold <= threshold) return null;
        String claimAt = ISO.format(now);
        int won;
        try {
            won = profiles.claimPasswordNotice(id, expiresAt, threshold, claimAt);
        } catch (RuntimeException e) {
            log.warn("Veritabanı parola bitiş bildirimi sahiplenilemedi (bağlantı {}): {}", id, e.toString());
            return new Result(0, 0, 0, 0, false);
        }
        if (won != 1) return new Result(0, 1, 0, 0, false);
        DbPasswordExpiryMail.Info info = new DbPasswordExpiryMail.Info(str(r[2]), str(r[3]), str(r[4]),
                r[5] instanceof Number p ? p.intValue() : null, str(r[6]), expiresAt, days);
        String state;
        try {
            state = sendToTeam(asLong(r[1]), id, threshold, info, appUrl);
        } catch (RuntimeException e) {
            log.warn("Veritabanı parola bitiş bildirimi gönderilemedi (bağlantı {}): {}", id, e.toString());
            saveLog("Takım #" + asLong(r[1]), List.of(), DbPasswordExpiryMail.subject(info.connectionName(), days),
                    "FAILED: bildirim hazırlanamadı (" + e.getClass().getSimpleName() + ")");
            state = ST_FAILED;
        }
        finish(id, claimAt, state);
        return new Result(1, 0, ST_SENT.equals(state) || ST_PARTIAL.equals(state) ? 1 : 0, 0, false);
    }

    /** Takıma bildirim: e-posta (alıcı varsa) + takım push'u. Dönen değer satırın son durumu. */
    String sendToTeam(Long teamId, Long profileId, int threshold, DbPasswordExpiryMail.Info info, String appUrl) {
        String subject = DbPasswordExpiryMail.subject(info.connectionName(), info.daysLeft());
        if (teamId == null) {
            saveLog("-", List.of(), subject, SKIP_NO_TEAM);
            return ST_SKIPPED;
        }
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
        } catch (RuntimeException e) {
            saveLog("Takım #" + teamId, List.of(), subject, RECIPIENTS_UNREADABLE);
            return ST_FAILED;
        }
        if (team == null) {
            saveLog("Takım #" + teamId, List.of(), subject, SKIP_NO_TEAM);
            return ST_SKIPPED;
        }
        String teamName = team.getName() == null || team.getName().isBlank() ? "Takım #" + teamId : team.getName();
        if (Boolean.FALSE.equals(team.getActive())) {
            saveLog(teamName, List.of(), subject, SKIP_TEAM_INACTIVE);
            return ST_SKIPPED;
        }
        List<String> recipients;
        boolean unreadable = false;
        try {
            recipients = escalation.teamEmailsForMonitor(teamId, null);
        } catch (RuntimeException e) {
            log.warn("Veritabanı parola bitiş bildirimi: takım {} alıcıları okunamadı: {}", teamId, e.toString());
            recipients = List.of();
            unreadable = true;
        }
        if (recipients == null) recipients = List.of();
        String status;
        boolean mailDelivered = false, mailFailed = false;
        if (unreadable) {
            status = RECIPIENTS_UNREADABLE;
            mailFailed = true;
        } else if (recipients.isEmpty()) {
            status = SKIP_NO_RECIPIENT;
        } else {
            MailDoc.Mail mail = DbPasswordExpiryMail.build(teamName, info, appUrl);
            status = email.sendHtml(recipients.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            mailDelivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            mailFailed = !mailDelivered && (status == null || !status.startsWith("SKIPPED"));
            log.info("Veritabanı parola bitiş e-postası: takım={} bağlantı={} alıcı={} durum={}", teamName, profileId,
                    SecretMask.maskEmails(recipients), status);
        }
        int queued = 0;
        boolean pushFailed = false;
        if (push != null) {
            try {
                long d = info.daysLeft();
                String name = info.connectionName() == null ? "#" + profileId : info.connectionName();
                String msg = name + " bağlantısının veritabanı parolası "
                        + (d < 0 ? "doldu" : d == 0 ? "bugün doluyor" : d + " gün sonra doluyor");
                String msgEn = "Database password of connection " + name
                        + (d < 0 ? " has expired" : d == 0 ? " expires today" : " expires in " + d + (d == 1 ? " day" : " days"));
                String dedupe = "dbpw:" + profileId + ":" + info.expiresAt() + ":" + threshold;
                Map<String, Object> pr = push.enqueueTeamNoticeLocalized(teamId, TRIGGER, d <= 3 ? "HIGH" : "WARNING",
                        "DBQUERY", name, new UserPushService.LocalizedText(msg, msgEn), dedupe, Set.of());
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
            } catch (RuntimeException e) {
                pushFailed = true;
                log.warn("Veritabanı parola bitiş push'u kuyruğa alınamadı (takım {}): {}", teamId, e.toString());
            }
        }
        saveLog(teamName, recipients, subject, status + (queued > 0 ? " · push " + queued : pushFailed ? " · push hatası" : ""));
        boolean delivered = mailDelivered || queued > 0;
        if (delivered) return mailFailed || pushFailed ? ST_PARTIAL : ST_SENT;
        return mailFailed || pushFailed ? ST_FAILED : ST_SKIPPED;
    }

    private void finish(Long id, String claimAt, String state) {
        try {
            profiles.finishPasswordNotice(id, claimAt, state);
        } catch (RuntimeException e) {
            // Yazılamadı: SENDING kalır → STALE_MS sonra UNKNOWN (yeniden gönderilmez)
            log.warn("Veritabanı parola bitiş bildirim sonucu yazılamadı (bağlantı {}): {}", id, e.toString());
        }
    }

    /** Eskimiş SENDING → UNKNOWN + iz (yalnız koşullu UPDATE'i kazanan yazar). Yeniden gönderilmez. */
    int expireStale(Instant now) {
        List<Object[]> rows;
        try {
            rows = profiles.findStalePasswordNotices(ISO.format(now.minusMillis(STALE_MS)));
        } catch (RuntimeException e) {
            log.warn("Veritabanı parola bitiş bildirimi: yarıda kalan sahiplenmeler okunamadı: {}", e.toString());
            return 0;
        }
        int n = 0;
        for (Object[] r : rows) {
            Long id = asLong(r[0]);
            String seenAt = str(r[3]);
            if (id == null || seenAt == null) continue;
            int won;
            try {
                won = profiles.finishPasswordNotice(id, seenAt, ST_UNKNOWN);
            } catch (RuntimeException e) {
                continue;
            }
            if (won == 1) {
                n++;
                saveLog("-", List.of(), "[Site Monitor] Veritabanı hesabının parolası: " + (str(r[2]) == null ? "#" + id : str(r[2])),
                        STATUS_RESULT_UNKNOWN);
            }
        }
        if (n > 0) log.warn("Veritabanı parola bitiş bildirimi: {} yarıda kalmış gönderim UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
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
            log.warn("Veritabanı parola bitiş bildirimi günlük kaydı yazılamadı: {}", e.getMessage());
        }
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try {
            return systemMaintenance.notificationsMuted() || systemMaintenance.notificationsHeld();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String safeAppUrl() {
        try { return appSettings.getString("site.monitor.app.base-url", ""); } catch (RuntimeException e) { return ""; }
    }

    private static Long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
