package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EmailNotificationService.MailAttachment;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.OnCallRoutineMonthlyMail;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCompliance.Tally;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.MonthlyRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.StatusCount;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.MonthlyData;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.TaskStat;
import com.sitemonitor.service.report.executive.ExecutiveSummaryTeamService;
import com.sitemonitor.service.schedule.SideJob;
import com.sitemonitor.service.SecretMask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Nöbet rutini AYLIK UYUM RAPORU (2026-12-11, paket D) — takım ayarı açıksa ({@code oncall_routine_report_settings},
 * varsayılan KAPALI) ayın 1'i 09:00 İstanbul'da önceki ayın raporu e-posta + PDF eki olarak TAKIM YÖNETİCİSİNE
 * ({@code teams.manager_id}); yoksa takımı yöneten kapsamlı müdürlere (varsayılan karar, raporda yazılı).
 *
 * <p>Zamanlama: ana tetik ({@value OnCallRoutineReportCodes#MONTHLY_CRON}) küme turu + kilit + yan iş; saatlik telafi
 * ayın 1–3'ünde (09:20 sonrası) yalnız satırı OLMAYAN takımlar için. Her takım × ay benzersiz satır ile SAHİPLENİR
 * ({@code SENDING}), gönderim sonra, sonuç koşullu yazılır. Ölü pod: 30 dakikadan eski {@code SENDING} → gönderimin izi
 * varsa izdeki sonuç, yoksa {@code UNKNOWN} + tek iz; yeniden gönderilmez (telafi penceresi dışında da saatte bir kapatılır).
 * Geçici hata (posta sunucusu reddi, hazırlama hatası) → {@code FAILED}; telafi penceresinde en çok
 * {@value OnCallRoutineReportCodes#MONTHLY_MAX_ATTEMPTS} denemeye dek koşullu yeniden sahiplenilir. Sistem bakımı
 * susturması → satır YAZILMAZ, susturma bitince pencere içinde gönderilir; pencerenin son turunda hâlâ susturulmuşsa
 * {@code SKIPPED}/{@code MAINTENANCE} + iz. Alıcılar okunamazsa satır yazılmaz, sonraki turda yeniden denenir (son turda
 * {@code FAILED}/{@code RECIPIENTS_UNREADABLE}). Her karar bir {@code notification_logs} satırı (tetik
 * {@value OnCallRoutineReportCodes#TRIGGER_MONTHLY}).
 */
@Slf4j
@Service
public class OnCallRoutineMonthlyReportJob {

    static final ZoneId TZ = ZoneId.of("Europe/Istanbul");
    static final String[] MONTHS = { "Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran", "Temmuz", "Ağustos", "Eylül",
            "Ekim", "Kasım", "Aralık" };
    static final String MAIL_OFF = "SKIPPED: e-posta kanalı kapalı";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok (takım yöneticisi ya da takımı yöneten müdür bulunamadı)";
    static final String FAILED_UNKNOWN = "FAILED: sonuç bilinmiyor — gönderen pod yarıda durdu; yeniden gönderilmedi";
    static final String FAILED_UNREADABLE = "FAILED: alıcılar okunamadı — telafi süresince denendi, rapor gönderilmedi";

    private final OnCallRoutineService svc;
    private final OnCallRoutineStore store;
    private final OnCallRoutineReportStore reports;

    @Autowired(required = false) SchedulerService scheduler;
    @Autowired(required = false) EmailNotificationService email;
    @Autowired(required = false) NotificationLogRepository notificationLogs;
    @Autowired(required = false) SystemMaintenanceService maintenance;
    @Autowired(required = false) TeamRepository teams;
    @Autowired(required = false) AppUserRepository users;
    @Autowired(required = false) ExecutiveSummaryTeamService execTeams;
    @Autowired(required = false) AppSettingsService appSettings;

    Clock clock = Clock.systemUTC();
    private volatile boolean closing;

    public OnCallRoutineMonthlyReportJob(OnCallRoutineService svc, OnCallRoutineStore store, OnCallRoutineReportStore reports) {
        this.svc = svc;
        this.store = store;
        this.reports = reports;
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    boolean stopping() {
        if (closing) return true;
        try {
            return scheduler != null && scheduler.sideJobsStopping();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Tetikler
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Scheduled(cron = OnCallRoutineReportCodes.MONTHLY_CRON, zone = "Europe/Istanbul")
    public void scheduledMonthly() {
        if (closing || !anyEnabled()) return;
        SchedulerService s = scheduler;
        String cron = OnCallRoutineReportCodes.MONTHLY_CRON;
        if (s == null) {
            runAndLog();
            return;
        }
        Runnable body = () -> s.runWithSchedulerLock(OnCallRoutineReportCodes.MONTHLY_LOCK, () -> {
            if (closing) return;
            if (!s.claimCronRound(OnCallRoutineReportCodes.MONTHLY_ROUND, cron, TZ.getId())) return;
            runAndLog();
        });
        SideJob job = SideJob.cron(OnCallRoutineReportCodes.MONTHLY_ROUND, true, null, cron, TZ.getId(),
                () -> s.cronRoundTaken(OnCallRoutineReportCodes.MONTHLY_ROUND, cron, TZ.getId()), body);
        if (!s.offloadSideJob(job)) body.run();
    }

    /** Telafi: ayın 1–3'ü, 1'inde 09:20 sonrası; saatte bir (küme turu). Yalnız satırı olmayan takımlar. */
    @Scheduled(cron = "0 25 * * * *", zone = "Europe/Istanbul")
    public void scheduledCatchUp() {
        if (closing) return;
        if (!inCatchUpWindow(LocalDateTime.ofInstant(clock.instant(), TZ))) {
            settleOutsideWindow();
            return;
        }
        if (!anyEnabled()) return;
        SchedulerService s = scheduler;
        if (s == null) {
            runAndLog();
            return;
        }
        Runnable body = () -> s.runWithSchedulerLock(OnCallRoutineReportCodes.MONTHLY_LOCK, () -> {
            if (closing) return;
            if (!s.claimRound(OnCallRoutineReportCodes.MONTHLY_CATCHUP_ROUND, 55 * 60_000L)) return;
            runAndLog();
            s.completeRound(OnCallRoutineReportCodes.MONTHLY_CATCHUP_ROUND);
        });
        if (!s.offloadSideJob(SideJob.heavy(OnCallRoutineReportCodes.MONTHLY_CATCHUP_ROUND, body))) body.run();
    }

    /**
     * Pencere dışında yarıda kalan SENDING satırı (ölü pod, ayın 3'ünden sonra) yine kapatılır (2026-12-11 inceleme #13):
     * ucuz ön okuma (tek satır), varsa kilit altında {@link #settleStale}. Gönderim yapılmaz.
     */
    void settleOutsideWindow() {
        Instant now = clock.instant();
        try {
            String before = OnCallRoutineStore.ts(now.minus(OnCallRoutineReportCodes.MONTHLY_STALE_SENDING));
            if (reports.staleMonthly(before, 1).isEmpty()) return;
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: yarıda kalanlar okunamadı: {}", e.toString());
            return;
        }
        SchedulerService s = scheduler;
        if (s == null) {
            settleStale(now);
            return;
        }
        s.runWithSchedulerLock(OnCallRoutineReportCodes.MONTHLY_LOCK, () -> {
            if (!closing) settleStale(clock.instant());
        });
    }

    /** Telafi penceresi (saf): ayın 1'i 09:20'den, 3'ünün sonuna dek. */
    static boolean inCatchUpWindow(LocalDateTime local) {
        int d = local.getDayOfMonth();
        if (d > OnCallRoutineReportCodes.MONTHLY_CATCHUP_DAYS) return false;
        return d > 1 || local.toLocalTime().isAfter(java.time.LocalTime.of(9, 19, 59));
    }

    /**
     * Bu tur, bu ay için gönderimin SON şansı mı (saf): bir saat sonraki telafi turu pencere dışındaysa evet. Bakım
     * susturması ya da okunamayan alıcılar yalnız son şansta karar satırına döner; öncesinde beklenir.
     */
    static boolean lastChance(LocalDateTime local) {
        return !inCatchUpWindow(local.plusHours(1));
    }

    boolean anyEnabled() {
        try {
            return reports.anyMonthlyEnabled();
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık rapor ön kapısı okunamadı (tablo henüz yok?): {}", e.toString());
            return false;
        }
    }

    void runAndLog() {
        try {
            Result r = run(clock.instant(), this::stopping);
            if (r.sent() + r.skipped() + r.failed() + r.unknown() > 0) {
                log.info("Nöbet rutini aylık raporu ({}): gönderilen={} atlanan={} başarısız={} yarıda kalan={}", r.month(),
                        r.sent(), r.skipped(), r.failed(), r.unknown());
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini aylık raporu turu tamamlanamadı: {}", e.toString());
        }
    }

    public record Result(String month, int sent, int skipped, int failed, int unknown) { }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gövde
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Önceki ayın raporunu satırı olmayan, ayarı açık takımlara gönderir. Asla fırlatmaz (takım başına deneme). */
    public Result run(Instant now, BooleanSupplier stop) {
        YearMonth month = YearMonth.from(LocalDate.ofInstant(now, TZ)).minusMonths(1);
        String m = month.toString();
        int unknown = settleStale(now);
        int sent = 0, skipped = 0, failed = 0;
        boolean muted = maintenance != null && maintenance.notificationsMuted();
        boolean last = lastChance(LocalDateTime.ofInstant(now, TZ));
        // Kimlik anahtarı sayfaları (inceleme #11): ilk 500 takımın ötesi sessizce hiç işlenmiyordu. Sayfa sınırı tükenirse
        // (gerçekçi değil) bir WARN; kalanlar telafi turlarında aynı sırayla sürer (satırı yazılanlar atlanır).
        Long after = null;
        for (int page = 0; ; page++) {
            if (stop.getAsBoolean()) break;
            if (page >= MONTHLY_MAX_PAGES) {
                log.warn("Nöbet rutini aylık raporu: {} sayfa ({} takım) sınırına ulaşıldı — kalan takımlar sonraki telafi "
                        + "turunda işlenir", MONTHLY_MAX_PAGES, MONTHLY_MAX_PAGES * OnCallRoutineReportCodes.MONTHLY_MAX_TEAMS);
                break;
            }
            List<Long> enabled;
            try {
                enabled = reports.monthlyEnabledTeams(after, OnCallRoutineReportCodes.MONTHLY_MAX_TEAMS);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini aylık raporu: ayarlar okunamadı: {}", e.toString());
                break;
            }
            if (enabled.isEmpty()) break;
            Map<Long, MonthlyRow> existing = reports.monthlyRows(enabled, m);
            Map<Long, MonthlyRow> retry = retryable(enabled, m, now);
            RecipientContext rc = new RecipientContext(enabled);
            for (Long teamId : enabled) {
                if (stop.getAsBoolean()) break;
                MonthlyRow prior = existing.get(teamId);
                if (prior != null && !retry.containsKey(teamId)) continue;
                try {
                    String st = one(teamId, month, now, muted, last, rc, prior);
                    switch (st) {
                        case "SENT" -> sent++;
                        case "SKIPPED" -> skipped++;
                        case "FAILED" -> failed++;
                        default -> { }
                    }
                } catch (RuntimeException e) {
                    failed++;
                    log.warn("Nöbet rutini aylık raporu: takım {} işlenemedi: {}", teamId, e.toString());
                }
            }
            if (enabled.size() < OnCallRoutineReportCodes.MONTHLY_MAX_TEAMS) break;
            after = enabled.get(enabled.size() - 1);
        }
        return new Result(m, sent, skipped, failed, unknown);
    }

    /** Bir turda okunan en çok sayfa ({@code MONTHLY_MAX_TEAMS} takımlık). */
    static final int MONTHLY_MAX_PAGES = 20;

    /** Bu ayın yeniden denenebilir FAILED satırları (takım → satır); okunamazsa boş (yeniden deneme bu tur yok). */
    Map<Long, MonthlyRow> retryable(List<Long> enabled, String month, Instant now) {
        Map<Long, MonthlyRow> out = new HashMap<>();
        try {
            String before = OnCallRoutineStore.ts(now.minus(OnCallRoutineReportCodes.MONTHLY_RETRY_SPACING));
            java.util.Set<Long> scope = new java.util.HashSet<>(enabled);
            for (MonthlyRow r : reports.retryableMonthly(month, before, OnCallRoutineReportCodes.MONTHLY_MAX_ATTEMPTS,
                    OnCallRoutineReportCodes.MONTHLY_MAX_TEAMS)) {
                if (scope.contains(r.teamId())) out.put(r.teamId(), r);
            }
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: yeniden denenecekler okunamadı: {}", e.toString());
        }
        return out;
    }

    /**
     * Yarıda kalan gönderimler (ölü pod): gönderimin izi (aynı konu, sahiplenmeden sonra) varsa satır izdeki sonuçla kapanır
     * ve İKİNCİ iz yazılmaz (2026-12-11 inceleme #10); yoksa UNKNOWN + tek iz. Hiçbiri yeniden gönderilmez.
     */
    int settleStale(Instant now) {
        int n = 0;
        try {
            String before = OnCallRoutineStore.ts(now.minus(OnCallRoutineReportCodes.MONTHLY_STALE_SENDING));
            String at = OnCallRoutineStore.ts(now);
            for (MonthlyRow r : reports.staleMonthly(before, 50)) {
                // Sahiplenme anındaki konu (takım adı sonradan değişse de izle eşleşir); eski satırda güncel adla kurulur
                String subject = r.mailSubject() != null ? r.mailSubject() : subjectOf(r.teamId(), YearMonth.parse(r.month()));
                NotificationLog prior = priorTrace(subject, r.claimedAt());
                if (prior != null && prior.getEmailStatus() != null) {
                    String ms = prior.getEmailStatus();
                    String st = statusOf(ms);
                    if (reports.settleMonthlyFromTrace(r.id(), r.claimedAt(), st, reasonOf(st, ms), ms, at) == 1) n++;
                    continue;
                }
                if (reports.markMonthlyUnknown(r.id(), r.claimedAt(), at) == 1) {
                    n++;
                    saveLog(teamName(r.teamId()), List.of(), subject, FAILED_UNKNOWN, null);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: yarıda kalanlar okunamadı: {}", e.toString());
        }
        return n;
    }

    /** Sahiplenmeden sonra bu konuyla yazılmış son aylık rapor izi (okunamazsa null — UNKNOWN yoluna düşer). */
    NotificationLog priorTrace(String subject, String claimedAt) {
        if (notificationLogs == null || claimedAt == null) return null;
        try {
            return notificationLogs.findTopByTriggerAndSubjectAndSentAtGreaterThanEqualOrderByIdDesc(
                    OnCallRoutineReportCodes.TRIGGER_MONTHLY, NotificationLog.fit(subject, 255), claimedAt).orElse(null);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: iz okunamadı: {}", e.toString());
            return null;
        }
    }

    /** Posta sonucundan satır durumu (saf). */
    static String statusOf(String mailStatus) {
        if (mailStatus == null) return "FAILED";
        if (mailStatus.startsWith("SENT") || mailStatus.startsWith("QUEUED")) return "SENT";
        return mailStatus.startsWith("SKIPPED") ? "SKIPPED" : "FAILED";
    }

    /** Satır nedeni (saf): pasif alıcıların atlaması "posta kapalı" DEĞİLDİR (2026-12-11 inceleme #14). */
    static String reasonOf(String status, String mailStatus) {
        if ("SKIPPED".equals(status)) {
            return mailStatus != null && mailStatus.startsWith(com.sitemonitor.service.InactiveRecipientGuard.STATUS_SKIPPED)
                    ? "RECIPIENT_INACTIVE" : "MAIL_OFF";
        }
        return "FAILED".equals(status) ? "ERROR" : null;
    }

    /** Tek takım (testler / eski çağıranlar): son şans değil, yeni alıcı bağlamı, önceki satır yok. */
    String one(Long teamId, YearMonth month, Instant now, boolean muted) {
        return one(teamId, month, now, muted, false, new RecipientContext(List.of(teamId)), null);
    }

    /**
     * Tek takım. Döner: SENT | SKIPPED | FAILED | LOST (başka pod sahiplendi) | WAIT (bakım susturması ya da okunamayan
     * alıcılar — satır yazılmadı, sonraki turda yeniden denenir). {@code prior}: yeniden denenecek FAILED satırı (yoksa null).
     */
    String one(Long teamId, YearMonth month, Instant now, boolean muted, boolean last, RecipientContext rc, MonthlyRow prior) {
        String m = month.toString();
        String at = OnCallRoutineStore.ts(now);
        String by = SchedulerService.instanceId();
        TeamCtx c = svc.ctx(teamId);
        String teamName = c.teamName();
        String subject = OnCallRoutineMonthlyMail.subject(teamName, monthLabel(month));
        String gate = gateReason(c, muted);
        if (gate != null) {
            // Önceki FAILED satırı varsa kapı kapalıyken dokunulmaz (bu tur yeniden deneme yok).
            if (prior != null) return "WAIT";
            // Bakım susturması: pencere bitmeden satır yazılmaz — susturma bitince gönderilir (2026-12-11 inceleme #2).
            if ("MAINTENANCE".equals(gate) && !last) return "WAIT";
            return decide(teamId, m, gate, at, by, teamName, subject);
        }

        Recipients rcpt = recipients(teamId, rc);
        if (rcpt.unreadable()) {
            // Eksik anlık görüntüyle ASLA gönderilmez; "müdür yok" da sayılmaz (2026-12-11 inceleme #4).
            if (prior != null || !last) {
                log.warn("Nöbet rutini aylık raporu: takım {} alıcıları okunamadı — sonraki turda yeniden denenecek", teamName);
                return "WAIT";
            }
            Long fid = reports.claimMonthly(teamId, m, "FAILED", "RECIPIENTS_UNREADABLE", at, by);
            if (fid == null) return "LOST";
            saveLog(teamName, List.of(), subject, FAILED_UNREADABLE, null);
            return "FAILED";
        }
        if (rcpt.emails().isEmpty()) {
            if (prior != null) return "WAIT";
            return decide(teamId, m, "NO_RECIPIENT", at, by, teamName, subject);
        }
        Long id;
        if (prior != null) {
            if (reports.reclaimMonthly(prior.id(), prior.attemptCount(), prior.finishedAt(), at, by, subject) != 1) return "LOST";
            id = prior.id();
        } else {
            id = reports.claimMonthly(teamId, m, "SENDING", null, at, by, subject);
        }
        if (id == null) return "LOST";
        String mailStatus = null;
        Double onTime = null;
        try {
            Report rep = report(c, month, now, rcpt);
            onTime = rep.data().onTimePct();
            byte[] pdf = OnCallRoutineReportPdfWriter.monthly(rep.data());
            String fileName = "nobet-rutini-uyum-" + slug(teamName) + "-" + m + ".pdf";
            MailDoc.Mail mail = OnCallRoutineMonthlyMail.build(rep.mailInfo(fileName));
            if (email == null) {
                mailStatus = "FAILED: e-posta servisi yok";
            } else {
                try {
                    mailStatus = email.sendHtml(rcpt.emails().toArray(new String[0]), null, subject, mail.html(), mail.text(),
                            null, false, List.of(new MailAttachment(fileName, pdf, "application/pdf")));
                } catch (RuntimeException e) {
                    mailStatus = "FAILED: " + e.getClass().getSimpleName();
                }
            }
            if (mailStatus == null) mailStatus = "FAILED: sonuç yok";
            String status = statusOf(mailStatus);
            String reason = reasonOf(status, mailStatus);
            saveLog(teamName, rcpt.emails(), subject, mailStatus, mail.html());
            log.info("Nöbet rutini aylık raporu: takım={} ay={} alıcı={} durum={}", teamName, m,
                    SecretMask.maskEmails(rcpt.emails()), mailStatus);
            reports.finishMonthly(id, at, status, reason, rcpt.source(), String.join(", ", rcpt.emails()), mailStatus, onTime,
                    OnCallRoutineStore.ts(clock.instant()));
            return status;
        } catch (Exception e) {
            String trace = "FAILED: aylık rapor hazırlanamadı (" + e.getClass().getSimpleName() + ")";
            if (mailStatus == null) saveLog(teamName, rcpt.emails(), subject, trace, null);
            // Posta servise teslim edildiyse (mailStatus var) satır postanın GERÇEK sonucunu alır — iz / sonuç yazımı
            // başarısız olduysa bile gönderilmiş posta "UNKNOWN" sayılmaz (2026-12-24 inceleme #13). Yazım yine düşerse satır
            // SENDING kalır → 30 dk sonra izden (varsa) ya da UNKNOWN olarak kapanır; yeniden gönderilmez.
            String status = mailStatus == null ? "FAILED" : statusOf(mailStatus);
            String reason = mailStatus == null ? "ERROR" : reasonOf(status, mailStatus);
            try {
                reports.finishMonthly(id, at, status, reason, rcpt.source(), String.join(", ", rcpt.emails()),
                        mailStatus == null ? trace : mailStatus, onTime, OnCallRoutineStore.ts(clock.instant()));
            } catch (RuntimeException ignored) {
                // satır SENDING kalır → 30 dk sonra izden ya da UNKNOWN (yeniden gönderilmez)
            }
            log.warn("Nöbet rutini aylık raporu: takım {} gönderilemedi: {}", teamName, e.toString());
            return mailStatus == null ? "FAILED" : status;
        }
    }

    /** Gönderimi engelleyen durum kodu (saf sıralama); yoksa null. */
    static String gateReason(TeamCtx c, boolean muted) {
        if (!c.teamActive()) return "TEAM_INACTIVE";
        if (!OnCallRoutineVisibility.visible(c.teamId())) return "MODULE_HIDDEN";
        if (c.deleted()) return "ROUTINE_DELETED";
        if (!c.configured()) return "NOT_CONFIGURED";
        if (muted) return "MAINTENANCE";
        return null;
    }

    /** Karar satırı (gönderim yok) + iz. */
    String decide(Long teamId, String month, String reason, String at, String by, String teamName, String subject) {
        Long id = reports.claimMonthly(teamId, month, "SKIPPED", reason, at, by);
        if (id == null) return "LOST";
        String trace = switch (reason) {
            case "MAINTENANCE" -> SystemMaintenanceService.STATUS_SKIPPED;
            case "NO_RECIPIENT" -> SKIP_NO_RECIPIENT;
            case "TEAM_INACTIVE" -> "SKIPPED: takım pasif";
            case "MODULE_HIDDEN" -> "SKIPPED: nöbet rutinleri bu takım için kapalı";
            case "ROUTINE_DELETED" -> "SKIPPED: rutin silinmiş";
            case "NOT_CONFIGURED" -> "SKIPPED: rutin tanımlanmamış";
            default -> "SKIPPED: " + reason;
        };
        saveLog(teamName, List.of(), subject, trace, null);
        return "SKIPPED";
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Alıcılar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Alıcılar: source = MANAGER | SCOPED_ADMINS | NONE; note = rapora basılan açıklama. {@code unreadable}: takım, yönetici
     * ya da müdür kapsamı okunamadı — "alıcı yok" DEĞİLDİR, gönderim yapılmaz (2026-12-11 inceleme #4).
     */
    public record Recipients(List<String> emails, String source, String note, boolean unreadable) {
        public Recipients(List<String> emails, String source, String note) {
            this(emails, source, note, false);
        }

        static Recipients unreadableNow() {
            return new Recipients(List.of(), null, null, true);
        }
    }

    /**
     * Bir tur için TOPLU okunan alıcı bilgisi (2026-12-11 inceleme #8): takımlar tek sorgu, yöneticiler tek dar sorgu
     * ({@code findOnCallPersonRows}), müdür kapsamı gerektiğinde bir kez ({@link ExecutiveSummaryTeamService#teamAdminEmailsFor}).
     * Takım başına sorgu yok. Okuma hatası "okunamadı" olarak saklanır.
     */
    final class RecipientContext {
        private final List<Long> teamIds;
        private Map<Long, Team> teamsById;
        private boolean teamsOk = true;
        private Map<Long, Object[]> managers;
        private boolean managersOk = true;
        private ExecutiveSummaryTeamService.AdminEmails admins;

        RecipientContext(java.util.Collection<Long> teamIds) {
            this.teamIds = List.copyOf(new java.util.LinkedHashSet<>(teamIds));
        }

        private void loadTeams() {
            if (teamsById != null) return;
            teamsById = new HashMap<>();
            if (teams == null) return;
            try {
                for (Team t : teams.findAllById(teamIds)) if (t != null && t.getId() != null) teamsById.put(t.getId(), t);
            } catch (RuntimeException e) {
                teamsOk = false;
                log.debug("Nöbet rutini aylık raporu: takımlar okunamadı: {}", e.toString());
            }
            managers = new HashMap<>();
            java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
            for (Team t : teamsById.values()) if (t.getManagerId() != null) ids.add(t.getManagerId());
            if (ids.isEmpty() || users == null) return;
            try {
                for (Object[] r : users.findOnCallPersonRows(ids)) {
                    if (r != null && r.length >= 5 && r[0] instanceof Number n) managers.put(n.longValue(), r);
                }
            } catch (RuntimeException e) {
                managersOk = false;
                log.debug("Nöbet rutini aylık raporu: takım yöneticileri okunamadı: {}", e.toString());
            }
        }

        private ExecutiveSummaryTeamService.AdminEmails admins() {
            if (admins == null) {
                admins = execTeams == null ? new ExecutiveSummaryTeamService.AdminEmails(Map.of(), true)
                        : execTeams.teamAdminEmailsFor(teamIds);
            }
            return admins;
        }
    }

    /** Takım yöneticisi (etkin, adresli) — yoksa takımı yöneten kapsamlı müdürler (tek takım; ekran). */
    public Recipients recipients(Long teamId) {
        return recipients(teamId, new RecipientContext(List.of(teamId)));
    }

    Recipients recipients(Long teamId, RecipientContext rc) {
        rc.loadTeams();
        if (!rc.teamsOk) return Recipients.unreadableNow();
        Team team = rc.teamsById.get(teamId);
        if (team != null && team.getManagerId() != null && users != null) {
            if (!rc.managersOk) return Recipients.unreadableNow();
            Object[] u = rc.managers.get(team.getManagerId());
            String e = u == null ? null : emailOf(u[3] == null ? null : String.valueOf(u[3]));
            if (u != null && Boolean.TRUE.equals(u[4]) && e != null) {
                String name = u[2] == null || String.valueOf(u[2]).isBlank() ? String.valueOf(u[1]) : String.valueOf(u[2]);
                return new Recipients(List.of(e), "MANAGER", "Alıcı: takım yöneticisi " + name + ".");
            }
        }
        ExecutiveSummaryTeamService.AdminEmails a = rc.admins();
        if (!a.complete()) return Recipients.unreadableNow();
        List<String> admins = a.byTeam().getOrDefault(teamId, List.of());
        if (!admins.isEmpty()) {
            return new Recipients(List.copyOf(admins), "SCOPED_ADMINS",
                    "Takımın yöneticisi tanımlı değil ya da e-postası yok; rapor takımı yöneten müdürlere gönderildi.");
        }
        return new Recipients(List.of(), "NONE", null);
    }

    private static String emailOf(String raw) {
        if (raw == null) return null;
        String e = raw.trim();
        return e.isEmpty() || !e.contains("@") ? null : e;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Rapor verisi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    record Report(MonthlyData data, OnCallRoutineMonthlyMail.Info mailInfo0) {
        OnCallRoutineMonthlyMail.Info mailInfo(String fileName) {
            OnCallRoutineMonthlyMail.Info i = mailInfo0;
            return new OnCallRoutineMonthlyMail.Info(i.teamId(), i.teamName(), i.monthLabel(), i.onTimePct(), i.prevOnTimePct(),
                    i.settled(), i.completed(), i.partial(), i.incomplete(), i.missed(), i.late(), i.problemsOpened(),
                    i.problemsResolved(), i.problemsOpenNow(), i.mostSkipped(), i.mostProblems(), i.recipientNote(), i.appUrl(),
                    fileName);
        }
    }

    /** Ayın raporu (bir takım). Sorun ve görev sayıları okunamazsa null / "okunamadı" — gönderim yine yapılır. */
    Report report(TeamCtx c, YearMonth month, Instant now, Recipients rcpt) {
        Long t = c.teamId();
        String from = month.atDay(1).toString();
        String toExcl = month.plusMonths(1).atDay(1).toString();
        String toIncl = month.atEndOfMonth().toString();
        Tally cur = tally(reports.rangeCounts(List.of(t), from, toExcl));
        Tally prev = tally(reports.rangeCounts(List.of(t), month.minusMonths(1).atDay(1).toString(), from));
        Integer opened = null, resolved = null, openNow = null;
        try {
            int[] flow = reports.problemFlow(t, from, toIncl);
            opened = flow[0];
            resolved = flow[1];
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: sorun akışı okunamadı: {}", e.toString());
        }
        try {
            Map<String, Integer> sev = reports.openProblemsBySeverity(List.of(t)).getOrDefault(t, Map.of());
            int sum = 0;
            for (Integer v : sev.values()) sum += v == null ? 0 : v;
            openNow = sum;
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini aylık raporu: açık sorunlar okunamadı: {}", e.toString());
        }
        List<TaskStat> skipped = new ArrayList<>();
        List<TaskStat> problems = new ArrayList<>();
        boolean tasksUnreadable = false;
        try {
            Map<String, int[]> byTask = new HashMap<>(); // [skipped, total]
            for (Object[] r : store.taskStateCounts(t, from, toIncl)) {
                int[] a = byTask.computeIfAbsent((String) r[0], k -> new int[2]);
                int n = (Integer) r[2];
                if (OnCallRoutineCodes.SKIPPED.equals(r[1])) a[0] += n;
                a[1] += n;
            }
            Map<String, Object[]> titles = new HashMap<>();
            for (Object[] r : store.taskTitles(t, from, toIncl)) titles.put((String) r[0], r);
            for (Map.Entry<String, int[]> e : byTask.entrySet()) {
                if (e.getValue()[0] <= 0) continue;
                Object[] tt = titles.get(e.getKey());
                skipped.add(new TaskStat(tt == null ? e.getKey() : (String) tt[1], tt == null ? null : (String) tt[2],
                        e.getValue()[0], e.getValue()[1]));
            }
            for (Object[] r : store.problemCountsByTask(t, from, toIncl)) {
                Object[] tt = titles.get((String) r[0]);
                int[] a = byTask.get((String) r[0]);
                problems.add(new TaskStat(tt == null ? (String) r[0] : (String) tt[1], tt == null ? null : (String) tt[2],
                        (Integer) r[1], a == null ? 0 : a[1]));
            }
        } catch (RuntimeException e) {
            tasksUnreadable = true;
            log.debug("Nöbet rutini aylık raporu: görev sayıları okunamadı: {}", e.toString());
        }
        skipped = top(skipped);
        problems = top(problems);
        String label = monthLabel(month);
        String gen = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").format(now.atZone(TZ));
        MonthlyData data = new MonthlyData(c.teamName(), label, gen, rcpt.note(), cur.completed(), cur.partial(),
                cur.incomplete(), cur.missed(), cur.late(), cur.onTimePct(), prev.onTimePct(), opened, resolved, openNow,
                skipped, problems, tasksUnreadable);
        List<OnCallRoutineMonthlyMail.TaskLine> ms = new ArrayList<>();
        for (TaskStat s : skipped) ms.add(new OnCallRoutineMonthlyMail.TaskLine(s.title(), s.value()));
        List<OnCallRoutineMonthlyMail.TaskLine> mp = new ArrayList<>();
        for (TaskStat s : problems) mp.add(new OnCallRoutineMonthlyMail.TaskLine(s.title(), s.value()));
        OnCallRoutineMonthlyMail.Info info = new OnCallRoutineMonthlyMail.Info(t, c.teamName(), label, cur.onTimePct(),
                prev.onTimePct(), cur.settled(), cur.completed(), cur.partial(), cur.incomplete(), cur.missed(), cur.late(), opened,
                resolved, openNow, ms, mp, rcpt.note(), baseUrl(), null);
        return new Report(data, info);
    }

    static List<TaskStat> top(List<TaskStat> in) {
        List<TaskStat> l = new ArrayList<>(in);
        l.sort((a, b) -> {
            int cmp = Integer.compare(b.value(), a.value());
            return cmp != 0 ? cmp : String.valueOf(a.title()).compareTo(String.valueOf(b.title()));
        });
        return l.subList(0, Math.min(OnCallRoutineReportCodes.MONTHLY_TOP_TASKS, l.size()));
    }

    static Tally tally(List<StatusCount> rows) {
        Tally t = Tally.EMPTY;
        for (StatusCount r : rows) t = t.add(r.status(), r.late(), r.n());
        return t;
    }

    public static String monthLabel(YearMonth m) {
        return MONTHS[m.getMonthValue() - 1] + " " + m.getYear();
    }

    String subjectOf(Long teamId, YearMonth month) {
        return OnCallRoutineMonthlyMail.subject(teamName(teamId), monthLabel(month));
    }

    String teamName(Long teamId) {
        try {
            return svc.ctx(teamId).teamName();
        } catch (RuntimeException e) {
            return "Takım";
        }
    }

    String baseUrl() {
        try {
            return appSettings == null ? "" : appSettings.getString("site.monitor.app.base-url", "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String slug(String s) {
        if (s == null) return "takim";
        StringBuilder b = new StringBuilder();
        String v = s.toLowerCase(Locale.ROOT).replace('ı', 'i').replace('ğ', 'g').replace('ü', 'u').replace('ş', 's')
                .replace('ö', 'o').replace('ç', 'c');
        for (int i = 0; i < v.length() && b.length() < 40; i++) {
            char ch = v.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) b.append(ch);
            else if (b.length() > 0 && b.charAt(b.length() - 1) != '-') b.append('-');
        }
        String out = b.toString().replaceAll("-+$", "");
        return out.isEmpty() ? "takim" : out;
    }

    Long saveLog(String teamName, List<String> recipients, String subject, String status, String html) {
        if (notificationLogs == null) return null;
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(OnCallRoutineStore.ts(clock.instant()));
            n.setRecipientName(teamName);
            n.setRecipientEmail(String.join(", ", recipients == null ? List.of() : recipients));
            n.setRecipientRole("MANAGER");
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(OnCallRoutineReportCodes.TRIGGER_MONTHLY);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            NotificationLog saved = notificationLogs.save(n);
            return saved == null ? null : saved.getId();
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini aylık rapor günlüğü yazılamadı: {}", e.toString());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Ekran
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Ayar ekranı alıcı önizlemesi pod belleğinde bu kadar tutulur (her açılışta müdür kapsamı okunmaz; 2026-12-11 #8). */
    static final long PREVIEW_CACHE_MS = 60_000L;
    private final com.sitemonitor.util.TtlMemo<Recipients> previewMemo = new com.sitemonitor.util.TtlMemo<>(256);

    /** Önizleme alıcıları (60 sn bellek; okunamayan sonuç saklanmaz). */
    Recipients previewRecipients(Long teamId) {
        return previewMemo.get(String.valueOf(teamId), PREVIEW_CACHE_MS, false, () -> recipients(teamId),
                r -> r.unreadable() ? 0L : PREVIEW_CACHE_MS);
    }

    /** Ayar ekranı: son gönderim satırı ve alıcı önizlemesi. */
    public Map<String, Object> status(Long teamId) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        try {
            MonthlyRow r = reports.latestMonthly(teamId);
            if (r == null) {
                m.put("last", null);
            } else {
                Map<String, Object> l = new java.util.LinkedHashMap<>();
                l.put("month", r.month());
                l.put("status", r.status());
                l.put("reason", r.reason());
                l.put("recipient_source", r.recipientSource());
                l.put("on_time_pct", r.onTimePct());
                l.put("finished_at", OnCallRoutineWire.z(r.finishedAt()));
                m.put("last", l);
            }
        } catch (RuntimeException e) {
            m.put("last_unavailable", true);
        }
        try {
            Recipients rc = previewRecipients(teamId);
            if (rc.unreadable()) {
                m.put("recipient_source", null);
                m.put("recipients_unreadable", true);
            } else {
                m.put("recipient_source", rc.source());
                m.put("recipient_count", rc.emails().size());
            }
        } catch (RuntimeException e) {
            m.put("recipient_source", null);
        }
        return m;
    }
}
