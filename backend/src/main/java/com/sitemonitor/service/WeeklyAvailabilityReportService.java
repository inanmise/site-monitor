package com.sitemonitor.service;

import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.EmailNotificationService.AvailabilityRow;
import com.sitemonitor.service.EmailNotificationService.AvailabilitySummary;
import com.sitemonitor.service.report.WeeklyOutageReportService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.util.*;

/**
 * Haftalık erişilebilirlik (availability) e-postası — sertifika sahibi (CertificateInventory.team_id)
 * her AKTİF takıma, sahip olduğu domainlerin GEÇEN TAM HAFTAYA (Pzt 00:00 – Paz 23:59:59, Europe/Istanbul)
 * ait erişilebilirlik özetini executive bir mailde gönderir. Kesinti olsun olmasın gönderilir;
 * kesinti yaşayanlar ayrıca vurgulanır. Tetikleme + HA lock {@link SchedulerService}'tedir; bu servis
 * saf hesap + mail oluşturma/gönderme yapar (test edilebilir). Idempotency: weekly_availability_log.
 */
@Slf4j
@Service
public class WeeklyAvailabilityReportService {

    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String[] MONTHS_TR = {"Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran",
            "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım", "Aralık"};

    private final TeamRepository teamRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final UptimeCheckRepository uptimeCheckRepo;
    private final LatestCheckRepository latestCheckRepo;
    private final EscalationContactRepository contactRepo;
    private final AppUserRepository userRepo;
    private final EmailNotificationService emailService;
    private final NotificationLogRepository notificationLogRepo;
    private final WeeklyAvailabilityLogRepository walRepo;
    private final AppSettingsService appSettings;
    private final WeeklyOutageReportService outageReportService;
    /** Sayfa Hızı bölümü (K10) — SERVİS değil DEPO enjekte edilir. Bu sınıfa bir SERVİS eklemek
     *  dairesel referans üretiyor ve uygulama hiç açılmıyor; depolar o zincire girmez. */
    private final com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedMonitorRepo;
    private final com.sitemonitor.repository.PageSpeedCheckRepository pageSpeedCheckRepo;
    /** Alan adı bitişleri bölümü (2026-09-22, madde G) — DEPO enjeksiyonu, isteğe bağlı (yapıcı büyümez, eski test kurulumları kırılmaz). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainMonitorRepository domainMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainCheckRepository domainCheckRepo;
    /** Pasif kullanıcı süzgeci (2026-10-02, kullanıcı kararı): pasif kullanıcıya bağlı PO/TECH/MANAGER kişisi CC'ye
     *  girmez. Alan enjeksiyonu, isteğe bağlı (yapıcı büyümez); null ise liste aynen. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InactiveRecipientGuard inactiveGuard;

    void setInactiveGuard(InactiveRecipientGuard guard) { this.inactiveGuard = guard; }

    /** İzlemeler bölümü (2026-12-10, R2 öneri 4): ayar ({@link WeeklyMonitorsCollector#KEY}) kapalıysa ya da bean
     *  yoksa posta ve kitle bugünküyle birebir aynı. Alan enjeksiyonu, isteğe bağlı. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WeeklyMonitorsCollector monitorsCollector;

    void setMonitorsCollector(WeeklyMonitorsCollector c) { this.monitorsCollector = c; }

    /** Ayar açık mı (bean yok / okunamaz → kapalı). */
    private boolean monitorsOn() {
        return monitorsCollector != null && monitorsCollector.enabled();
    }

    /** Envanteri olmayan takımın da postası gider mi: ayar açık ve takımın bağımsız izlemesi var. */
    private boolean mailsForMonitors(Long teamId) {
        return monitorsOn() && monitorsCollector.hasMonitors(teamId);
    }

    /** Haftanın izleme özeti (ayar kapalı / okunamaz → null = bölüm çizilmez). */
    private WeeklyMonitorsCollector.Weekly collectMonitors(Team team, Window w) {
        if (!monitorsOn()) return null;
        return monitorsCollector.collect(team.getId(), w.fromUtc(), w.toUtc());
    }
    /** "Sürüm & Dağıtım" satırı (E2). @Lazy — aşağıdaki yapıcı notuna bak. */
    private final DeploymentHistoryService deploymentHistory;

    /**
     * Yapıcı ELLE yazıldı ({@code @RequiredArgsConstructor} değil): {@code deploymentHistory}
     * parametresi {@code @Lazy} olmak zorunda ve Lombok bu ek açıklamayı yapıcı parametresine
     * KOPYALAMAZ. Bu sınıfa bir SERVİS eklemek daha önce dairesel referans üretip uygulamayı hiç
     * açılmaz hale getirdi (WeeklyOutageReportService'teki aynı desen); {@code @Lazy} proxy'si
     * zinciri kurulum anında keser, ilk çağrıda gerçek bean çözülür.
     */
    public WeeklyAvailabilityReportService(
            TeamRepository teamRepo,
            CertificateInventoryRepository inventoryRepo,
            UptimeCheckRepository uptimeCheckRepo,
            LatestCheckRepository latestCheckRepo,
            EscalationContactRepository contactRepo,
            AppUserRepository userRepo,
            EmailNotificationService emailService,
            NotificationLogRepository notificationLogRepo,
            WeeklyAvailabilityLogRepository walRepo,
            AppSettingsService appSettings,
            WeeklyOutageReportService outageReportService,
            com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedMonitorRepo,
            com.sitemonitor.repository.PageSpeedCheckRepository pageSpeedCheckRepo,
            @org.springframework.context.annotation.Lazy DeploymentHistoryService deploymentHistory) {
        this.teamRepo = teamRepo;
        this.inventoryRepo = inventoryRepo;
        this.uptimeCheckRepo = uptimeCheckRepo;
        this.latestCheckRepo = latestCheckRepo;
        this.contactRepo = contactRepo;
        this.userRepo = userRepo;
        this.emailService = emailService;
        this.notificationLogRepo = notificationLogRepo;
        this.walRepo = walRepo;
        this.appSettings = appSettings;
        this.outageReportService = outageReportService;
        this.pageSpeedMonitorRepo = pageSpeedMonitorRepo;
        this.pageSpeedCheckRepo = pageSpeedCheckRepo;
        this.deploymentHistory = deploymentHistory;
    }

    @Value("${site.monitor.weekly-availability.enabled:true}")
    private boolean enabledDefault;

    @Value("${site.monitor.weekly-availability.cron:0 0 10 ? * MON}")
    private String cronExpr;

    private static final String ENABLED_KEY = "site.monitor.weekly-availability.enabled";

    /**
     * Koşu özeti. {@code sent} = posta servisine teslim edildi (SENT / QUEUED_RETRY); {@code failed} = posta servisi
     * FAILED döndü ya da rapor hazırlanamadı; {@code skippedMailOff} = posta kanalı kapalı (SKIPPED_*);
     * {@code skippedInProgress} = takım bu hafta için başka bir koşuda (başka pod) gönderiliyor ya da yarışı kaybetti;
     * {@code interrupted} = yarıda kalmış (bayat SENDING) gönderim — zamanlanmış koşu DEVRALMAZ, yalnız elle koşu.
     */
    public record SendResult(int teams, int sent, int skippedNoDomains, int skippedNoRecipient, int skippedDone,
                             int skippedDisabled, int failed, int skippedMailOff, int skippedInProgress,
                             int interrupted) {
        /** Geriye uyumlu 6 alanlı kurucu (yeni sayaçlar 0). */
        public SendResult(int teams, int sent, int skippedNoDomains, int skippedNoRecipient, int skippedDone,
                          int skippedDisabled) {
            this(teams, sent, skippedNoDomains, skippedNoRecipient, skippedDone, skippedDisabled, 0, 0, 0, 0);
        }
    }

    // ── Takım × hafta sahiplenmesi (2026-10-21, çok pod MP-40) ──────────────────────────────────────────────────────
    /** Gönderim sürüyor — sahiplenme damgası {@code sent_at}'te. */
    static final String ST_SENDING = "SENDING";
    static final String ST_SENT = "SENT";
    static final String ST_FAILED = "FAILED";
    static final String ST_SKIPPED = "SKIPPED";
    static final String ST_NO_RECIPIENT = "NO_RECIPIENT";
    /** Bu kadar dakikadan eski SENDING = yarıda kalmış (pod öldü / yeniden başladı). Yalnız ELLE koşu devralır. */
    static final long STALE_SENDING_MINUTES = 30;
    /** Durum kartı: bayat SENDING satırı bu adla gösterilir (veritabanına yazılmaz). */
    static final String ST_INTERRUPTED = "INTERRUPTED";

    /** Sahiplenme / bayatlık kararlarının saati — testler sabitler. */
    private java.time.Clock clock = java.time.Clock.systemUTC();

    void useClock(java.time.Clock c) { this.clock = c; }

    /** Geçen tam ISO hafta penceresi (Europe/Istanbul → UTC ISO sınırlar). */
    public record Window(String fromUtc, String toUtc, Instant windowEnd, int year, int week, String weekLabel) {}

    /**
     * Tek takımlık rapor (gönderilmeden önce hazır): satırlar, özet, konu, HTML, çözülmüş alıcılar
     * ve kesinti eki verisi.
     *
     * <p>{@code outage} burada taşınıyor çünkü gövdedeki "ek" bandının ekin İÇERİĞİNİ (kaç alarm,
     * kaçı açık) yazması gerekiyor; yani veri HTML'den ÖNCE toplanmak zorunda. Aynı veri sonra
     * PDF'i çizmek için yeniden kullanılıyor — iki kez toplansaydı bütün alarm sorguları tek podda
     * iki kez koşardı. Toplama başarısızsa {@code null} olur ve mail eksiz gider.
     */
    public record TeamReport(List<AvailabilityRow> rows, AvailabilitySummary summary,
                             String subject, String html, String[] to, String[] cc,
                             WeeklyOutageReportService.WeeklyOutageData outage) {}

    /** Önizleme yanıtı (göndermeden). */
    public record PreviewResult(String html, String teamName, String weekLabel,
                                List<String> to, List<String> cc, int domainCount, boolean noRecipients) {}

    /** Önizleme hafta seçici için bir seçenek (offset = kaç hafta öncesi). */
    public record WeekOption(int offset, String label, boolean current, boolean emailed) {}

    /** Durum sayfası: genel anahtar + cron + raporlanan hafta + mail kitlesi + önizleme hafta seçenekleri. */
    public record StatusResult(boolean enabled, String cron, String weekLabel,
                               List<TeamStatus> teams, List<WeekOption> weeks) {}
    public record TeamStatus(Long id, String name, int domainCount, List<String> to, List<String> cc,
                             String lastStatus, String lastSentAt) {}

    /** Arşivlenmiş giden mail satırı (liste — HTML gövdesi YOK, hafif). */
    public record ArchivedMail(Long id, String sentAt, String team, String to, String cc,
                               String subject, String status, String trigger) {}
    /** Arşivlenmiş giden mailin tam içeriği (önizleme — HTML dahil). */
    public record ArchivedMailDetail(Long id, String sentAt, String team, String to, String cc,
                                     String subject, String status, String trigger, String html) {}

    private static final List<String> ARCHIVE_TRIGGERS =
            List.of("WEEKLY_AVAILABILITY", "WEEKLY_AVAILABILITY_TEST");

    /**
     * Geçen tam haftanın raporunu takımlara gönderir — takım × hafta başına EN ÇOK BİR KEZ (2026-10-21, çok pod MP-40).
     *
     * <p><b>Takım başına bağımsız:</b> metot işlem içinde DEĞİL. Her takım kendi adımlarında kesinleşir: önce
     * {@code weekly_availability_log} satırı SENDING olarak sahiplenilir (yeni satır INSERT — {@code uk_wal_team_week}
     * ikinci pod'u durdurur; var olan satır koşullu UPDATE), sonra rapor + posta, sonra SENT / FAILED / SKIPPED /
     * NO_RECIPIENT. Bir takımın istisnası yalnız o takımı FAILED yapar, kalanlar gönderilir; daha önce gönderilmiş
     * takımların izi (satır + {@code notification_logs}) geri alınmaz. Eskiden TEK işlem tüm takımları kapsıyordu: bir
     * hata ya da pod durması gönderilmiş takımların SENT satırlarını da geri alıyordu ve yeniden koşu onlara İKİNCİ kez
     * posta atıyordu.
     *
     * <p><b>Kim neyi atlar:</b> SENT satırı → atlanır (her iki kip; bilinçli yeniden gönderim = Ayarlar'daki test
     * gönderimi). Taze SENDING (≤ {@value #STALE_SENDING_MINUTES} dk) → başka koşu gönderiyor, atlanır. Bayat SENDING
     * (pod gönderirken öldü; posta GİTMİŞ olabilir) → zamanlanmış koşu DEVRALMAZ (en çok bir kez kuralı; uyarı + sayaç),
     * yalnız ELLE koşu devralır. FAILED / NO_RECIPIENT / SKIPPED → yeniden denenir (posta gitmemişti).
     *
     * <p><b>İz:</b> sahiplenilen her takımın kararı {@code notification_logs}'a yazılır (trigger
     * {@code WEEKLY_AVAILABILITY}): gönderim sonucu, {@code SKIPPED: alıcı yok}, {@code FAILED: rapor hazırlanamadı (…)}.
     *
     * @param manual true = elle koşu ({@code POST …/weekly-availability/run}): yalnız EKSİK takımlar (eskiden "force",
     *               herkese yeniden gönderirdi) + bayat SENDING devralınır. false = zamanlanmış (Pazartesi cron'u).
     */
    public SendResult sendWeeklyReports(boolean manual) {
        return send(manual, false);
    }

    /**
     * Yakalama (2026-10-22, çok pod inceleme CORE-2 / F5): bu haftanın satırı HİÇ olmayan takımlara zamanlanmış kipte
     * gönderir — Pazartesi koşusu yarıda kaldıysa (SIGKILL, kapanış, tur kaydının geçici hatası) sahiplenilmemiş takımlar
     * izsiz kalıyordu. Satırı olan takıma (SENT / SENDING / FAILED / NO_RECIPIENT / SKIPPED) DOKUNMAZ — başarısızlar elle
     * koşuyla, yarıda kalanlar elle devralmayla yönetilir; satırsız takım yine takım × hafta sahiplenmesinden geçer (yarışan
     * iki koşu tek posta). Satır listesi okunamazsa istisna (yakalama bu tur koşmaz, sonraki tik yeniden dener).
     */
    public SendResult sendMissingWeeklyReports() {
        return send(false, true);
    }

    private SendResult send(boolean manual, boolean onlyMissing) {
        if (!isEnabled()) {
            log.info("Haftalık erişilebilirlik raporu devre dışı (weekly-availability.enabled=false) — atlandı");
            return new SendResult(0, 0, 0, 0, 0, 0);
        }

        Window w = lastFullWeekWindow();
        java.util.Set<Long> withRow = new java.util.HashSet<>();
        if (onlyMissing) {
            for (WeeklyAvailabilityLog l : walRepo.findByReportYearAndWeekNo(w.year(), w.week())) {
                if (l.getTeamId() != null) withRow.add(l.getTeamId());
            }
        }
        List<Team> teams = teamRepo.findByActiveTrueOrderByNameAsc();
        int[] c = new int[Outcome.values().length];

        for (Team team : teams) {
            if (onlyMissing && withRow.contains(team.getId())) {
                c[Outcome.DONE.ordinal()]++;                     // satırı var — yakalama dokunmaz
                continue;
            }
            Outcome o;
            try {
                o = sendTeam(team, w, manual);
            } catch (Exception e) {
                // sendTeam kendi hatalarını yakalar; buraya düşen beklenmeyen bir hata DİĞER takımları durdurmaz.
                o = Outcome.FAILED;
                log.error("Haftalık erişilebilirlik: takım {} ({}) işlenemedi — diğer takımlar sürüyor: {}",
                        team.getName(), team.getId(), e.toString(), e);
            }
            c[o.ordinal()]++;
        }

        SendResult result = new SendResult(teams.size(), c[Outcome.SENT.ordinal()], c[Outcome.NO_DOMAINS.ordinal()],
                c[Outcome.NO_RECIPIENT.ordinal()], c[Outcome.DONE.ordinal()], c[Outcome.DISABLED.ordinal()],
                c[Outcome.FAILED.ordinal()], c[Outcome.MAIL_OFF.ordinal()], c[Outcome.IN_PROGRESS.ordinal()],
                c[Outcome.INTERRUPTED.ordinal()]);
        log.info("Haftalık erişilebilirlik raporu tamamlandı ({}): {} takım → gönderilen={}, başarısız={}, domain'siz={}, "
                + "alıcısız={}, zaten gönderilmiş={}, rapor kapalı={}, posta kapalı={}, başka koşuda={}, yarıda kalmış={}",
                manual ? "elle" : onlyMissing ? "yakalama" : "zamanlanmış", result.teams(), result.sent(), result.failed(), result.skippedNoDomains(),
                result.skippedNoRecipient(), result.skippedDone(), result.skippedDisabled(), result.skippedMailOff(),
                result.skippedInProgress(), result.interrupted());
        if (result.interrupted() > 0) {
            log.warn("Haftalık erişilebilirlik: {} takımın gönderimi yarıda kalmış (SENDING, {} dk'dan eski) — posta gitmiş "
                    + "olabilir; zamanlanmış koşu yeniden GÖNDERMEZ. Gerekirse elle koşu (POST /api/admin/system/"
                    + "weekly-availability/run) devralır.", result.interrupted(), STALE_SENDING_MINUTES);
        }
        return result;
    }

    /** Takım başına karar. */
    enum Outcome { SENT, FAILED, NO_RECIPIENT, NO_DOMAINS, DISABLED, DONE, MAIL_OFF, IN_PROGRESS, INTERRUPTED }

    /** Tek takım: sahiplen → hazırla → gönder → kapat. Sahiplenmeden sonraki her hata FAILED olarak kapanır. */
    private Outcome sendTeam(Team team, Window w, boolean manual) {
        // Takım başına opt-in (Takım Yönetimi'ndeki anahtar). Filtre repo sorgusuna DEĞİL buraya konur —
        // findByActiveTrueOrderByNameAsc'i başka akışlar da kullanıyor.
        if (!Boolean.TRUE.equals(team.getWeeklyAvailabilityEnabled())) return Outcome.DISABLED;

        List<CertificateInventory> domains;
        try {
            domains = uptimeInventory(team.getId());
        } catch (Exception e) {
            // Sahiplenme yok → satır yazılmaz, sonraki koşu yeniden dener (posta gitmedi). Karar yine de iz bırakır.
            log.warn("Haftalık erişilebilirlik: takım {} ({}) envanteri okunamadı — atlandı: {}",
                    team.getName(), team.getId(), e.toString());
            saveNotificationLog(team, new String[0], null, fallbackSubject(team, w), null,
                    "FAILED: envanter okunamadı (" + e.getClass().getSimpleName() + ")", "WEEKLY_AVAILABILITY");
            return Outcome.FAILED;
        }
        if ((domains == null || domains.isEmpty()) && !mailsForMonitors(team.getId())) return Outcome.NO_DOMAINS;
        if (domains == null) domains = List.of();

        Claim claim = claim(team, w, manual);
        if (claim.outcome() != null) return claim.outcome();

        String[] to = new String[0];
        String[] cc = null;
        String subject = fallbackSubject(team, w);
        String html = null;
        String status;
        try {
            TeamReport report = buildTeamReport(team, w, domains);
            subject = report.subject();
            html = report.html();
            if (report.to().length == 0) {
                saveNotificationLog(team, to, null, subject, html, "SKIPPED: alıcı yok", "WEEKLY_AVAILABILITY");
                finish(team, w, claim.stamp(), ST_NO_RECIPIENT);
                log.warn("Haftalık erişilebilirlik atlandı (alıcı yok): team={} ({})", team.getName(), team.getId());
                return Outcome.NO_RECIPIENT;
            }
            to = report.to();
            cc = report.cc();
            List<EmailNotificationService.MailAttachment> attachments = outageAttachment(team, w, report);
            status = emailService.sendHtmlWithAttachments(to, cc.length > 0 ? cc : null,
                    subject, html, null, attachments);
        } catch (Exception e) {
            status = "FAILED: rapor hazırlanamadı/gönderilemedi (" + e.getClass().getSimpleName() + ")";
            log.warn("Haftalık erişilebilirlik: takım {} ({}) gönderilemedi: {}", team.getName(), team.getId(), e.toString());
        }
        saveNotificationLog(team, to, cc, subject, html, status, "WEEKLY_AVAILABILITY");
        String finalState = finalState(status);
        finish(team, w, claim.stamp(), finalState);
        log.info("Haftalık erişilebilirlik: team={} week={} domains={} to={} cc={} status={}",
                team.getName(), w.weekLabel(), domains.size(), SecretMask.maskEmails(to), SecretMask.maskEmails(cc), status);
        return switch (finalState) {
            case ST_SENT -> Outcome.SENT;
            case ST_SKIPPED -> Outcome.MAIL_OFF;
            default -> Outcome.FAILED;
        };
    }

    /** Posta servisi sonucu → satırın son durumu. SENT / QUEUED_RETRY = SENT (yeniden denemeyi posta servisi sürdürür). */
    static String finalState(String mailStatus) {
        if (mailStatus == null) return ST_FAILED;
        if ("SENT".equals(mailStatus) || mailStatus.startsWith("QUEUED_RETRY")) return ST_SENT;
        if (mailStatus.startsWith("SKIPPED")) return ST_SKIPPED;
        return ST_FAILED;
    }

    private static String fallbackSubject(Team team, Window w) {
        return "[Site Monitor] " + team.getName() + " — Haftalık Erişilebilirlik (" + w.weekLabel() + ")";
    }

    /** Sahiplenme sonucu: {@code outcome} null ise sahiplenildi ve {@code stamp} = sahiplenme damgası. */
    record Claim(Outcome outcome, String stamp) { }

    /**
     * Takım × hafta satırını SENDING olarak sahiplenir. Yeni satır: INSERT (eş zamanlı ikinci INSERT benzersizlikten
     * düşer → kaybeden). Var olan: okunan (durum, damga) üzerinden koşullu UPDATE. SENT ve taze SENDING sahiplenilmez;
     * bayat SENDING yalnız elle koşuda devralınır.
     */
    private Claim claim(Team team, Window w, boolean manual) {
        Instant now = clock.instant();
        String stamp = UTC_ISO.format(now);
        Optional<WeeklyAvailabilityLog> prev = walRepo.findByTeamIdAndReportYearAndWeekNo(team.getId(), w.year(), w.week());
        if (prev.isEmpty()) {
            WeeklyAvailabilityLog row = new WeeklyAvailabilityLog();
            row.setTeamId(team.getId());
            row.setReportYear(w.year());
            row.setWeekNo(w.week());
            row.setStatus(ST_SENDING);
            row.setSentAt(stamp);
            row.setCreatedAt(stamp);
            try {
                walRepo.save(row);
                return new Claim(null, stamp);
            } catch (org.springframework.dao.DataIntegrityViolationException e) {
                // Aynı anda başka bir pod / koşu aynı takımı sahiplendi — o gönderir.
                log.info("Haftalık erişilebilirlik: takım {} ({}) bu hafta başka bir koşuda gönderiliyor — atlandı",
                        team.getName(), team.getId());
                return new Claim(Outcome.IN_PROGRESS, null);
            }
        }
        WeeklyAvailabilityLog p = prev.get();
        String st = p.getStatus();
        if (ST_SENT.equals(st)) return new Claim(Outcome.DONE, null);
        if (ST_SENDING.equals(st)) {
            boolean stale = isStale(p.getSentAt(), now);
            if (!stale) return new Claim(Outcome.IN_PROGRESS, null);
            if (!manual) {
                log.warn("Haftalık erişilebilirlik: takım {} ({}) gönderimi yarıda kalmış (SENDING, damga={}) — "
                        + "zamanlanmış koşu yeniden göndermez (posta gitmiş olabilir)", team.getName(), team.getId(), p.getSentAt());
                return new Claim(Outcome.INTERRUPTED, null);
            }
            log.warn("Haftalık erişilebilirlik: yarıda kalmış gönderim ELLE devralınıyor — takım {} ({}), damga={}",
                    team.getName(), team.getId(), p.getSentAt());
        }
        int n = walRepo.claimExisting(team.getId(), w.year(), w.week(),
                st == null ? "-" : st, p.getSentAt() == null ? "-" : p.getSentAt(), stamp);
        if (n == 0) {
            log.info("Haftalık erişilebilirlik: takım {} ({}) satırı bu arada değişti (başka koşu) — atlandı",
                    team.getName(), team.getId());
            return new Claim(Outcome.IN_PROGRESS, null);
        }
        return new Claim(null, stamp);
    }

    /** SENDING damgası {@value #STALE_SENDING_MINUTES} dakikadan eski mi (okunamayan damga = bayat). */
    private static boolean isStale(String sentAt, Instant now) {
        Instant t = parse(sentAt);
        return t == null || t.isBefore(now.minus(Duration.ofMinutes(STALE_SENDING_MINUTES)));
    }

    /** Sahiplenmeyi kapatır; satır bu arada devralındıysa (bayat sayılıp elle koşu) dokunmaz, uyarır. */
    private void finish(Team team, Window w, String claimStamp, String state) {
        try {
            int n = walRepo.finishClaim(team.getId(), w.year(), w.week(), claimStamp, state, UTC_ISO.format(clock.instant()));
            if (n == 0) {
                log.warn("Haftalık erişilebilirlik: takım {} ({}) sahiplenmesi bu arada devralınmış — son durum ({}) yazılmadı",
                        team.getName(), team.getId(), state);
            }
        } catch (Exception e) {
            log.warn("weekly_availability_log son durumu yazılamadı (team={} {}-W{} → {}): {}",
                    team.getId(), w.year(), w.week(), state, e.getMessage());
        }
    }

    public boolean isEnabled() {
        return appSettings.getBoolean(ENABLED_KEY, enabledDefault);
    }

    /** Genel aç/kapa anahtarını kalıcı yaz (Genel Ayarlar ile aynı kalıcılık + canlı cache refresh). */
    public void setEnabled(boolean enabled, String actor) {
        appSettings.save(Map.of("values", Map.of(ENABLED_KEY, String.valueOf(enabled))), actor);
        log.info("Haftalık erişilebilirlik anahtarı {} → {}", enabled ? "AÇILDI" : "KAPATILDI", actor);
    }

    // ── Pencere + tek takım rapor üretimi ────────────────────────────────────────

    /** Geçen tam ISO hafta (Pzt 00:00 – Paz 23:59:59, Europe/Istanbul) → gerçek e-postanın raporladığı pencere. */
    Window lastFullWeekWindow() {
        return windowForOffset(1);
    }

    /**
     * {@code offset} hafta öncesinin penceresi (Europe/Istanbul → UTC ISO sınırlar).
     * offset==0 → İÇİNDE BULUNULAN hafta: Pzt 00:00'dan ŞU ANA kadar (kısmi veri; yalnız önizleme).
     * offset>=1 → o kadar hafta önceki TAM hafta (Pzt 00:00 – Paz 23:59:59). offset=1 = gerçek e-postanın haftası.
     */
    Window windowForOffset(int offset) {
        LocalDate thisMonday = LocalDate.now(IST).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate monday = thisMonday.minusWeeks(offset);
        LocalDate sunday = monday.plusDays(6);
        ZonedDateTime fromZ = monday.atStartOfDay(IST);
        Instant end = (offset == 0)
                ? Instant.now()                                       // bu hafta: yalnız şu ana kadarki veri
                : sunday.atTime(23, 59, 59).atZone(IST).toInstant();  // tamamlanmış hafta
        int year = monday.get(WeekFields.ISO.weekBasedYear());
        int week = monday.get(WeekFields.ISO.weekOfWeekBasedYear());
        // Availability 7/24 izlenir → etiket TAM haftayı (Pzt–Paz) gösterir; haftalık RAPOR modülünün
        // Pzt–Cum (iş haftası) etiketini KULLANMA — yoksa "15–21 veri" ama "15–19 etiket" tutarsızlığı olur.
        return new Window(UTC_ISO.format(fromZ.toInstant()), UTC_ISO.format(end),
                end, year, week, weekRangeLabel(monday, sunday));
    }

    /** Önizleme hafta seçici seçenekleri: offset 0 (bu hafta, kısmi) … 8 (son 8 tam hafta). */
    List<WeekOption> weekOptions() {
        List<WeekOption> opts = new ArrayList<>();
        for (int offset = 0; offset <= 8; offset++) {
            Window w = windowForOffset(offset);
            opts.add(new WeekOption(offset, w.weekLabel(), offset == 0, offset == 1));
        }
        return opts;
    }

    // ── KPI şeridi (WeeklyReportKpiService) için — belirli ISO (yıl, hafta) penceresi + takım uptime%'i ──

    /** Belirli bir ISO (yıl, hafta)'nın Pazartesi'si. LocalDate.of(y,1,4) daima ISO 1. haftadadır → yıl sınırı normalize olur. */
    public static LocalDate mondayOfIsoWeek(int isoYear, int isoWeek) {
        return LocalDate.of(isoYear, 1, 4)
                .with(WeekFields.ISO.weekOfWeekBasedYear(), isoWeek)
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    /** Verilen Pazartesi'den TAM hafta penceresi (Pzt 00:00 – Paz 23:59:59, Europe/Istanbul → UTC ISO sınırlar);
     *  sınırlar {@code uptime_checks.checked_at} / {@code alert_events.created_at} string formatıyla hizalı. */
    public Window windowForMonday(LocalDate monday) {
        LocalDate sunday = monday.plusDays(6);
        Instant from = monday.atStartOfDay(IST).toInstant();
        Instant end = sunday.atTime(23, 59, 59).atZone(IST).toInstant();
        int year = monday.get(WeekFields.ISO.weekBasedYear());
        int week = monday.get(WeekFields.ISO.weekOfWeekBasedYear());
        return new Window(UTC_ISO.format(from), UTC_ISO.format(end), end, year, week, weekRangeLabel(monday, sunday));
    }

    /** KPI: verilen pencerede takımın (SY team_id) ortalama uptime %'i + özeti — buildTeamReport'un hesap çekirdeği,
     *  HTML/alıcı üretmeden (KPI şeridi + hafta-üstü delta için). Uptime kaynağı = HTTP uptime_checks (port/DNS hariç). */
    public AvailabilitySummary weeklyUptime(Long teamId, Window w) {
        return weeklyUptime(teamId, w, null);
    }

    /**
     * Takımın erişilebilirlik raporuna giren envanter satırları (aktif + silinmemiş). Elle yüklenen sertifika kayıtları
     * (2026-10-06) HARİÇ: ağ hedefi yok, erişilebilirlik yoklanmaz — rapora "veri yok" satırı olarak girmesinler.
     * Manuel kayıt yoksa liste bugünküyle aynı.
     */
    private List<CertificateInventory> uptimeInventory(Long teamId) {
        List<CertificateInventory> all = inventoryRepo.findByTeamIdAndActiveTrueAndDeletedAtIsNullOrderByDomainAsc(teamId);
        if (all == null || all.stream().noneMatch(CertificateInventory::isManual)) return all;
        return all.stream().filter(inv -> !inv.isManual()).toList();
    }

    /** {@code tierOnly} verilirse yalnız o tier'daki (CertificateInventory.tier) domainler dahil — sağlık skoru
     *  tier-1 uptime'ı için. null → tüm aktif domainler. computeRow/summarize çekirdeği aynen kullanılır. */
    public AvailabilitySummary weeklyUptime(Long teamId, Window w, Integer tierOnly) {
        List<CertificateInventory> domains =
                uptimeInventory(teamId);
        Map<String, Integer> certDays = certDaysByDomain(domains);
        List<CertificateInventory> scope = tierOnly == null ? domains
                : domains.stream().filter(inv -> tierOnly.equals(inv.getTier())).toList();
        return summarize(rowsFor(scope, w, certDays));
    }

    /** Tek sorguda okunan en çok domain (BO5/O15): sorgu sayısı ~N/{@value}'ye iner, bir parçanın satırları
     *  (saatlik kontrol + kesintideki 30 sn'lik kurtarma denemeleri) bellekte sınırlı kalır — tek pod, OOM = kesinti. */
    static final int UPTIME_CHUNK = 50;

    /** (domain, port) bileşik anahtarı — dizeye paketlenmez (ayırıcı çakışması; bkz. source-control-bytes kuralı). */
    private record DomainPort(String domain, int port) { }

    /**
     * Pencere içindeki erişilebilirlik satırları, envanter sırasıyla — TOPLU okuma (BO5/O15, 2026-09-28). Eskiden domain
     * başına bir {@code findByDomainAndPort...} sorgusu atılıyordu (200 domain = 200 sorgu; {@code WeeklyReportKpiService}
     * bunu ekran isteğinde DÖRT kez koşturuyor). Artık {@value #UPTIME_CHUNK}'lik parça başına TEK sorgu; satırlar
     * (domain, port) ile gruplanır, envanterin portu seçilir. Hesap çekirdeği ({@link #computeRow}) değişmedi.
     */
    List<AvailabilityRow> rowsFor(List<CertificateInventory> domains, Window w, Map<String, Integer> certDays) {
        List<AvailabilityRow> rows = new ArrayList<>(domains.size());
        for (int i = 0; i < domains.size(); i += UPTIME_CHUNK) {
            List<CertificateInventory> part = domains.subList(i, Math.min(i + UPTIME_CHUNK, domains.size()));
            Set<String> names = new LinkedHashSet<>();
            for (CertificateInventory inv : part) if (inv.getDomain() != null) names.add(inv.getDomain());
            Map<DomainPort, List<UptimeCheck>> byKey = new HashMap<>();
            if (!names.isEmpty()) {
                for (UptimeCheck c : uptimeCheckRepo.findWindowForDomains(names, w.fromUtc(), w.toUtc())) {
                    byKey.computeIfAbsent(new DomainPort(c.getDomain(), c.getPort() == null ? 443 : c.getPort()), k -> new ArrayList<>()).add(c);
                }
            }
            for (CertificateInventory inv : part) {
                int port = inv.getPort() != null ? inv.getPort() : 443;
                List<UptimeCheck> checks = byKey.getOrDefault(new DomainPort(inv.getDomain(), port), List.of());
                rows.add(computeRow(inv.getDomain(), checks, w.windowEnd(), certDays.get(inv.getDomain())));
            }
        }
        return rows;
    }

    /**
     * GEÇEN haftanın ortalama erişilebilirliği ("geçen haftaya göre" çipi, 2026-09-28) — ham satır taşınmadan, (domain,
     * port) başına [toplam, up] sayımıyla ({@code countWindowForDomains}, bakım hariç). Yüzde + ortalama kuralı
     * {@link #computeRow}/{@link #summarize} ile AYNI; parça başına tek sorgu. Patlarsa null → çip çizilmez, rapor gider.
     */
    Double previousWeekAvg(List<CertificateInventory> domains, Window w) {
        try {
            Window prev = windowForMonday(mondayOfIsoWeek(w.year(), w.week()).minusWeeks(1));
            Map<DomainPort, long[]> counts = new HashMap<>();
            for (int i = 0; i < domains.size(); i += UPTIME_CHUNK) {
                Set<String> names = new LinkedHashSet<>();
                for (CertificateInventory inv : domains.subList(i, Math.min(i + UPTIME_CHUNK, domains.size())))
                    if (inv.getDomain() != null) names.add(inv.getDomain());
                if (names.isEmpty()) continue;
                for (Object[] r : uptimeCheckRepo.countWindowForDomains(names, prev.fromUtc(), prev.toUtc())) {
                    if (r[0] == null || !(r[1] instanceof Number port)) continue;
                    counts.put(new DomainPort(String.valueOf(r[0]), port.intValue()),
                            new long[]{ r[2] instanceof Number total ? total.longValue() : 0L, r[3] instanceof Number up ? up.longValue() : 0L });
                }
            }
            List<AvailabilityRow> rows = new ArrayList<>(domains.size());
            for (CertificateInventory inv : domains) {
                long[] c = counts.get(new DomainPort(inv.getDomain(), inv.getPort() != null ? inv.getPort() : 443));
                Double pct = c == null || c[0] == 0 ? null : com.sitemonitor.util.AvailabilityMath.pct(c[0], c[1], 2);
                rows.add(new AvailabilityRow(inv.getDomain(), pct, 0, 0, 0, null, null, null));
            }
            return summarize(rows).avgAvailabilityPct();
        } catch (Exception e) {
            log.warn("Haftalık rapor geçen hafta ortalaması hesaplanamadı (değişim çipi atlanır): {}", e.toString());
            return null;
        }
    }

    /** Tek domain için son {@code hours} saatteki erişilebilirlik satırı (recovery e-postası özeti). Kaynak = HTTP
     *  uptime_checks (port/DNS hariç); örnek yoksa availabilityPct=null döner. computeRow çekirdeği aynen kullanılır
     *  (bakım-farkında). EscalationService bunu çağırır → döngüsel bağımlılık yok (WeeklyAvail EscalationService'e bağlı değil). */
    public AvailabilityRow availabilityLastHours(String domain, long hours) {
        Instant now = Instant.now();
        String fromUtc = UTC_ISO.format(now.minus(Duration.ofHours(hours)));
        String toUtc = UTC_ISO.format(now);
        int port = inventoryRepo.findByDomain(domain).map(CertificateInventory::getPort).orElse(443);
        List<UptimeCheck> checks = uptimeCheckRepo
                .findByDomainAndPortAndCheckedAtBetweenOrderByCheckedAtAsc(domain, port, fromUtc, toUtc);
        Integer certDays = latestCheckRepo.findById(domain).map(LatestCheck::getDaysRemaining).orElse(null);
        return computeRow(domain, checks, now, certDays);
    }

    /** "15–21 Haziran 2026" / "29 Haziran – 5 Temmuz 2026" / "29 Aralık 2025 – 4 Ocak 2026" (Pzt–Paz, dahil). */
    static String weekRangeLabel(LocalDate from, LocalDate to) {
        String mFrom = MONTHS_TR[from.getMonthValue() - 1];
        String mTo = MONTHS_TR[to.getMonthValue() - 1];
        if (from.getYear() != to.getYear()) {
            return from.getDayOfMonth() + " " + mFrom + " " + from.getYear() + " – "
                    + to.getDayOfMonth() + " " + mTo + " " + to.getYear();
        }
        if (from.getMonthValue() != to.getMonthValue()) {
            return from.getDayOfMonth() + " " + mFrom + " – "
                    + to.getDayOfMonth() + " " + mTo + " " + to.getYear();
        }
        return from.getDayOfMonth() + "–" + to.getDayOfMonth() + " " + mTo + " " + to.getYear();
    }

    /** Tek takım için availability satırlarını hesaplar, HTML + konu + çözülmüş alıcıları kurar (GÖNDERMEZ). */
    /**
     * Domain → kalan sertifika günü, TEK sorguda.
     *
     * <p>Eskiden döngü içinde domain başına {@code latestCheckRepo.findById} atılıyordu: 200
     * domain'li bir takımın haftalık raporu ~200 ek tekil SELECT demekti ve
     * {@code WeeklyReportKpiService} bunu EKRAN İSTEĞİ içinde çağırıyor — N+1 kullanıcı
     * isteğinde patlıyordu. Desen: enrich* teamNameMap toplu-haritası.
     */
    private Map<String, Integer> certDaysByDomain(List<CertificateInventory> domains) {
        return certDaysOf(latestByDomain(domains));
    }

    /** Domain → son kontrol, TEK toplu sorguda ({@code findAllById}); sertifika günü ve zayıf algoritma aynı haritadan beslenir. */
    private Map<String, LatestCheck> latestByDomain(List<CertificateInventory> domains) {
        Set<String> keys = new LinkedHashSet<>();
        for (CertificateInventory inv : domains) if (inv.getDomain() != null) keys.add(inv.getDomain());
        Map<String, LatestCheck> out = new HashMap<>();
        if (keys.isEmpty()) return out;
        for (LatestCheck lc : latestCheckRepo.findAllById(keys))
            if (lc.getDomain() != null) out.put(lc.getDomain(), lc);
        return out;
    }

    private static Map<String, Integer> certDaysOf(Map<String, LatestCheck> latest) {
        Map<String, Integer> out = new HashMap<>();
        for (Map.Entry<String, LatestCheck> e : latest.entrySet()) out.put(e.getKey(), e.getValue().getDaysRemaining());
        return out;
    }

    TeamReport buildTeamReport(Team team, Window w, List<CertificateInventory> domains) {
        Map<String, LatestCheck> latest = latestByDomain(domains);
        List<AvailabilityRow> rows = rowsFor(domains, w, certDaysOf(latest));
        // En kötü availability üstte (null = veri yok, en sona)
        rows.sort(Comparator.comparing(r -> r.availabilityPct() == null ? Double.MAX_VALUE : r.availabilityPct()));

        AvailabilitySummary summary = summarize(rows);
        String[] to = resolveTo(team);
        String[] cc = resolveCc(team.getId(), to);
        String subject = "[Site Monitor] " + team.getName() + " — Haftalık Erişilebilirlik (" + w.weekLabel() + ")";

        // Kesinti verisi HTML'den ÖNCE toplanır: gövdedeki ek bandı ekin içeriğini yazıyor.
        WeeklyOutageReportService.WeeklyOutageData outage = collectOutage(team, w, rows);
        EmailNotificationService.AttachmentInfo att = outage == null ? null
                : new EmailNotificationService.AttachmentInfo(
                        WeeklyOutageReportService.fileName(team.getName(), w),
                        outage.totalAlarms(), outage.stillOpenCount(), outage.affectedTargets(),
                        MonitorTypeCatalog.ORDER.size());

        EmailNotificationService.PageSpeedWeekly pageSpeed = collectPageSpeed(team, w);
        EmailNotificationService.DeploymentWeekly deployments = collectDeployments(w);
        EmailNotificationService.WeakAlgoWeekly weak = collectWeakAlgo(domains, latest);
        EmailNotificationService.DomainExpiryWeekly domExp = collectDomainExpiry(team);
        com.sitemonitor.service.mail.WeeklyAvailabilityMail.Insights insights;
        try {
            insights = insightsFor(team, w, previousWeekAvg(domains, w), outage);
        } catch (Exception e) {
            // Zenginleştirme (değişim çipi, alarm/tür bölümleri) raporun tamamlayıcısıdır — düşerse rapor onsuz gider.
            log.warn("Haftalık rapor özet bağlamı üretilemedi (team={} week={}) — alarm/tür bölümleri atlanır: {}",
                    team.getName(), w.weekLabel(), e.toString());
            insights = null;
        }
        WeeklyMonitorsCollector.Weekly monitors = collectMonitors(team, w);
        String html = monitors == null
                ? emailService.buildWeeklyAvailabilityHtml(
                        team.getName(), w.weekLabel(), rows, summary, att, pageSpeed, deployments, weak, domExp, insights)
                : emailService.buildWeeklyAvailabilityHtml(
                        team.getName(), w.weekLabel(), rows, summary, att, pageSpeed, deployments, weak, domExp, insights,
                        monitors);
        return new TeamReport(rows, summary, subject, html, to, cc, outage);
    }

    // ── E-posta bağlamı (yeniden tasarım 2026-09-28) ─────────────────────────────

    /**
     * E-postanın hafta bağlamı + alarm/tür özeti. Alarm tarafı kesinti verisinden (ekteki PDF ile AYNI kaynak, ikinci
     * sorgu YOK) türetilir; {@code outage} null ise (toplama düştü) alarm bölümleri çizilmez ama hafta bağlamı ve
     * geçen haftaya göre değişim yine gider. Alarm Geçmişi süzgeci günleri kurum saatiyle (Pzt–Paz).
     */
    static com.sitemonitor.service.mail.WeeklyAvailabilityMail.Insights insightsFor(
            Team team, Window w, Double prevAvg, WeeklyOutageReportService.WeeklyOutageData outage) {
        LocalDate monday = mondayOfIsoWeek(w.year(), w.week());
        return new com.sitemonitor.service.mail.WeeklyAvailabilityMail.Insights(team == null ? null : team.getId(),
                w.year(), w.week(), monday.toString(), monday.plusDays(6).toString(), prevAvg,
                outage == null ? null : alarmsOf(outage));
    }

    /**
     * Alarm özeti: toplamlar kesinti verisinin kendi alanlarından; MTTR = ÇÖZÜLMÜŞ alarmların ortalama süresi (açılış →
     * çözüm, dakika; AlertNoiseService'teki tanımla aynı); tür başına alarm süresi = o türün alarmlarının HAFTAYA DÜŞEN
     * dakikalarının toplamı (çakışanlar ayrı sayılır — e-postada böyle yazılır). Alarm listesi {@code longest}
     * (haftaya düşen süreye göre sıralı, PDF'in "en uzun" tablosuyla aynı).
     *
     * <p>D-7 / D-c11 (2026-09-29): SESSİZ kapanan alarm ({@code resolved_silently} — izleme silindi / duraklatıldı / envanter
     * pasif / tür bildirimi kapalı) kurtarma DEĞİLDİR: "çözülen" sayısına ve MTTR paydasına girmez ({@code OutageRow.recovered}).
     * Not: takılı kurtarma sonrası uzlaştırmayla kapanan hayalet alarmın {@code resolved_at}'i kapanış anıdır (gerçek
     * iyileşme anı değil); geçmiş satırlar düzeltilemez — MTTR "otomatik uzlaştırmayla kapananlar dâhil" okunmalı.
     */
    static com.sitemonitor.service.mail.WeeklyAvailabilityMail.Alarms alarmsOf(WeeklyOutageReportService.WeeklyOutageData o) {
        long resolvedMinutes = 0;
        int resolved = 0;
        Map<String, Long> minutesByType = new HashMap<>();
        for (WeeklyOutageReportService.TypeGroup g : o.groups()) {
            for (WeeklyOutageReportService.OutageRow r : g.rows()) {
                if (r.recovered()) { resolvedMinutes += r.durationMin(); resolved++; }
                if (r.monitorType() != null) minutesByType.merge(r.monitorType(), r.weekDurationMin(), Long::sum);
            }
        }
        Long mttr = resolved == 0 ? null : Math.round((double) resolvedMinutes / resolved);
        List<com.sitemonitor.service.mail.WeeklyAvailabilityMail.TypeRow> types = new ArrayList<>();
        for (MonitoringWeeklyStatsService.TypeStats t : o.typeStats()) {
            if (t.activeMonitors() == 0 && t.totalChecks() == 0 && t.alarmsOpened() == 0 && t.alarmsOpen() == 0) continue;
            types.add(new com.sitemonitor.service.mail.WeeklyAvailabilityMail.TypeRow(MonitorTypeCatalog.label(t.type()),
                    t.activeMonitors(), t.totalChecks(), t.successRate(), t.successRateDelta(),
                    t.alarmsOpened(), t.alarmsOpen(), minutesByType.getOrDefault(t.type(), 0L)));
        }
        List<com.sitemonitor.service.mail.WeeklyAvailabilityMail.IncidentRow> incidents = new ArrayList<>();
        for (WeeklyOutageReportService.OutageRow r : o.longest()) {
            String note = r.resolvedNote() != null && !r.resolvedNote().isBlank() ? r.resolvedNote()
                    : r.acknowledgedNote() != null && !r.acknowledgedNote().isBlank() ? r.acknowledgedNote() : null;
            incidents.add(new com.sitemonitor.service.mail.WeeklyAvailabilityMail.IncidentRow(r.alertId(),
                    r.monitorType() == null ? "Diğer" : MonitorTypeCatalog.label(r.monitorType()),
                    com.sitemonitor.service.noc.NocMailComposer.problemLabel(r.alertType(), null), r.target(), r.level(),
                    com.sitemonitor.service.noc.NocMailComposer.levelTr(r.level()), WeeklyOutageReportService.shortStamp(r.startedAt()),
                    r.stillOpen(), r.carriedOver(), r.durationMin(), r.weekDurationMin(), note));
        }
        return new com.sitemonitor.service.mail.WeeklyAvailabilityMail.Alarms(o.totalAlarms(), o.alarmsOpenedThisWeek(),
                o.alarmsPrevWeek(), o.stillOpenCount(), o.carriedOverCount(), o.affectedTargets(), mttr, resolved, types, incidents);
    }

    /**
     * Rapor penceresindeki dağıtım özeti (E2): koşan ortamın türetilmiş geçiş listesinden
     * {@code started_at ∈ [from, to]} satırlar sayılır. Dağıtım = UPGRADE/ROLLBACK/CHANGED/FIRST_SEEN,
     * yeniden başlatma = RESTART, geri alma = ROLLBACK (dağıtıma da dahil). Sürüm aralığı haftanın
     * ilk geçişinin ÖNCEKİ sürümünden son geçişin sürümüne. Zaman damgaları ISO-UTC dize; pencere
     * sınırları 'Z' taşımaz, satırlar taşır — karşılaştırma öncesi 'Z' soyulur.
     *
     * <p>Patlarsa {@code null} döner ve rapor bu satır OLMADAN gider (sayfa hızı / ek ile aynı ilke).
     */
    /** Alan adı bitişleri (2026-09-22, madde G): takımın aktif alan adı izlemeleri, 90 gün içinde bitenler + kilitsizler.
     *  Depo yoksa ya da patlarsa {@code null} → rapor bu bölüm OLMADAN gider (sayfa hızı ile aynı ilke). */
    EmailNotificationService.DomainExpiryWeekly collectDomainExpiry(Team team) {
        if (domainMonitorRepo == null || domainCheckRepo == null || team == null) return null;
        try {
            final int window = 90;
            Map<Long, com.sitemonitor.model.DomainCheck> latest = new HashMap<>();
            for (com.sitemonitor.model.DomainCheck c : domainCheckRepo.findLatestPerMonitor())
                if (c.getMonitorId() != null) latest.putIfAbsent(c.getMonitorId(), c);
            // Takvim günü KURUM saatiyle: UTC ile "bugün" gece 00:00-03:00 arasında bir gün
            // geride kalıyor ve 90 günlük pencerenin kenarındaki alan adı raporda bir hafta
            // daha "bitmiyor" görünüyordu. Kardeş yüzeyler (yenileme tahmini, zayıf algoritma)
            // kurum dilimini kullanıyor.
            String today = java.time.LocalDate.now(IST).toString();   // sınıfın MEVCUT kurum-zonu sabiti
            List<EmailNotificationService.DomainExpiryWeeklyRow> rows = new ArrayList<>();
            int count = 0, unlocked = 0;
            for (com.sitemonitor.model.DomainMonitor m : domainMonitorRepo.findByActiveTrue()) {
                if (m.getTeamId() == null || !m.getTeamId().equals(team.getId())) continue;
                count++;
                com.sitemonitor.model.DomainCheck c = latest.get(m.getId());
                if (c != null && "NONE".equals(c.getTransferLock())) unlocked++;
                Integer d = c != null ? c.getDaysRemaining() : null;
                boolean overdue = m.getRenewalPlannedAt() != null && m.getRenewalPlannedAt().compareTo(today) < 0;
                if ((d != null && d <= window) || overdue)
                    rows.add(new EmailNotificationService.DomainExpiryWeeklyRow(m.getDomain(), d, c != null ? c.getExpiryDate() : null,
                            c != null ? c.getRegistrar() : null, c != null ? c.getTransferLock() : null, m.getRenewalPlannedAt(), overdue));
            }
            rows.sort(Comparator.comparing((EmailNotificationService.DomainExpiryWeeklyRow r) -> r.daysRemaining() == null ? Integer.MAX_VALUE : r.daysRemaining()));
            if (rows.size() > 12) rows = new ArrayList<>(rows.subList(0, 12));
            return new EmailNotificationService.DomainExpiryWeekly(rows, count, window, unlocked);
        } catch (Exception e) {
            log.warn("Haftalık rapor alan adı bölümü üretilemedi: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Zayıf algoritma satırı (2026-09-12) — DEPO ile hesaplanır (WeakAlgorithmReportService enjekte
     * edilmez: bu sınıfa servis eklemek dairesel referans üretir). Hüküm ortak yardımcıdan.
     */
    EmailNotificationService.WeakAlgoWeekly collectWeakAlgo(List<CertificateInventory> domains) {
        try {
            return collectWeakAlgo(domains, latestByDomain(domains));
        } catch (Exception e) {
            log.warn("Haftalık rapor zayıf-algoritma satırı hesaplanamadı (bant atlanır): {}", e.toString());
            return null;
        }
    }

    /** {@code latest} = {@link #latestByDomain} haritası (TOPLU okuma, BO5/O15 — eskiden domain başına {@code findById}). */
    EmailNotificationService.WeakAlgoWeekly collectWeakAlgo(List<CertificateInventory> domains, Map<String, LatestCheck> latest) {
        try {
            List<String> names = domains.stream().map(CertificateInventory::getDomain).filter(Objects::nonNull).toList();
            int[] ws = WeakAlgorithmReportService.weakAndScannedFor(names, latestCheckRepo.findWeakAlgorithmCandidates(), latest);
            return new EmailNotificationService.WeakAlgoWeekly(ws[0], ws[1]);
        } catch (Exception e) {
            log.warn("Haftalık rapor zayıf-algoritma satırı hesaplanamadı (bant atlanır): {}", e.toString());
            return null;
        }
    }

    EmailNotificationService.DeploymentWeekly collectDeployments(Window w) {
        try {
            String env = deploymentHistory.currentEnvironment();
            List<DeploymentHistoryService.Derived> all = deploymentHistory.derivedFor(env);
            if (all == null) all = List.of();
            String from = stripZ(w.fromUtc()), to = stripZ(w.toUtc());
            int deployments = 0, restarts = 0, rollbacks = 0;
            String fromVersion = null, toVersion = null;
            for (DeploymentHistoryService.Derived d : all) {
                String at = stripZ(d.row().getStartedAt());
                if (at == null || at.compareTo(from) < 0 || at.compareTo(to) > 0) continue;
                switch (d.kind()) {
                    case RESTART -> { if (d.countedRestart()) restarts++; }   // ek replika / dağıtım yeniden başlatma sayılmaz (çok pod R2b, MP-37e)
                    case UNKNOWN -> { /* sürümsüz backfill satırı — sayılmaz */ }
                    default -> {
                        deployments++;
                        if (d.kind() == DeploymentHistoryService.Kind.ROLLBACK) rollbacks++;
                        if (fromVersion == null) fromVersion = d.previousVersion();
                        toVersion = d.row().getVersion();
                    }
                }
            }
            return new EmailNotificationService.DeploymentWeekly(deployments, fromVersion, toVersion, restarts, rollbacks);
        } catch (Exception e) {
            log.warn("Haftalık rapor dağıtım satırı toplanamadı (rapor satırsız gider): {}", e.toString());
            return null;
        }
    }

    private static String stripZ(String iso) {
        if (iso == null) return null;
        return iso.endsWith("Z") ? iso.substring(0, iso.length() - 1) : iso;
    }

    /** Haftalık rapordaki en yavaş sayfa sayısı — tablo okunur kalsın diye kısa tutulur. */
    private static final int PAGESPEED_TOP_N = 5;

    /**
     * Takımın Sayfa Hızı özeti: en yavaş {@value #PAGESPEED_TOP_N} sayfa + geçen haftaya göre değişim.
     *
     * <p>Patlarsa {@code null} döner ve rapor bu bölüm OLMADAN tam olarak gider — haftalık rapor bir
     * yan bölüm yüzünden hiç gitmemezlik etmemeli (kesinti ekiyle aynı ilke).
     */
    private EmailNotificationService.PageSpeedWeekly collectPageSpeed(Team team, Window w) {
        try {
            List<com.sitemonitor.model.PageSpeedMonitor> monitors = pageSpeedMonitorRepo.findByActiveTrue().stream()
                    .filter(m -> team.getId().equals(m.getTeamId()))
                    .toList();
            if (monitors.isEmpty()) return null;
            List<Long> ids = monitors.stream().map(com.sitemonitor.model.PageSpeedMonitor::getId).toList();

            Map<Long, Object[]> cur = summaryById(ids, w.fromUtc(), w.toUtc());
            // Geçen hafta: aynı uzunlukta, bir hafta geriye kaydırılmış pencere.
            String prevFrom = shiftWeek(w.fromUtc());
            String prevTo = shiftWeek(w.toUtc());
            Map<Long, Object[]> prev = summaryById(ids, prevFrom, prevTo);

            List<EmailNotificationService.PageSpeedWeeklyRow> rows = new ArrayList<>();
            int breachedMonitors = 0;
            for (com.sitemonitor.model.PageSpeedMonitor m : monitors) {
                Object[] c = cur.get(m.getId());
                if (c == null) continue;                       // bu hafta hiç ölçüm yok → satır yazma
                Long avg = asLongRounded(c[2]);
                long breaches = c[3] instanceof Number n ? n.longValue() : 0L;
                if (breaches > 0) breachedMonitors++;
                Object[] pr = prev.get(m.getId());
                rows.add(new EmailNotificationService.PageSpeedWeeklyRow(
                        m.getName(), m.getUrl(), avg, pr == null ? null : asLongRounded(pr[2]), breaches));
            }
            if (rows.isEmpty()) return null;
            rows.sort((a, b) -> Long.compare(b.avgLoadMs() == null ? -1 : b.avgLoadMs(),
                                             a.avgLoadMs() == null ? -1 : a.avgLoadMs()));
            List<EmailNotificationService.PageSpeedWeeklyRow> top =
                    rows.subList(0, Math.min(rows.size(), PAGESPEED_TOP_N));
            return new EmailNotificationService.PageSpeedWeekly(
                    List.copyOf(top), monitors.size(), breachedMonitors);
        } catch (Exception e) {
            log.warn("Haftalık sayfa hızı bölümü toplanamadı (team={} week={}) — rapor bu bölüm OLMADAN gidiyor: {}",
                    team.getName(), w.weekLabel(), e.toString());
            return null;
        }
    }

    /** [monitorId, sayı, ort ms, ihlal sayısı] satırlarını id'ye göre indeksler. */
    private Map<Long, Object[]> summaryById(List<Long> ids, String from, String to) {
        Map<Long, Object[]> out = new java.util.HashMap<>();
        for (Object[] r : pageSpeedCheckRepo.weeklySummary(ids, from, to)) {
            if (r[0] instanceof Number n) out.put(n.longValue(), r);
        }
        return out;
    }

    private static Long asLongRounded(Object v) {
        return v instanceof Number n ? Math.round(n.doubleValue()) : null;
    }

    /**
     * ISO-UTC damgasını tam BİR HAFTA geriye kaydırır (pencere uzunluğu korunur).
     *
     * <p>Biçim AÇIKÇA verilir: {@code LocalDateTime.toString()} saniye sıfırsa onu DÜŞÜRÜR
     * ({@code 2026-08-10T00:00}). Kontrol damgaları veritabanında hep saniyeli saklandığı ve
     * karşılaştırma METİNSEL yapıldığı için bu, geçen-hafta penceresini sessizce kaydırırdı. */
    private static final java.time.format.DateTimeFormatter WINDOW_ISO =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    static String shiftWeek(String isoUtc) {
        return java.time.LocalDateTime.parse(isoUtc).minusWeeks(1).format(WINDOW_ISO);
    }

    /** Kesinti verisini toplar; patlarsa {@code null} döner ve rapor eksiz ama TAM olarak gider. */
    private WeeklyOutageReportService.WeeklyOutageData collectOutage(
            Team team, Window w, List<AvailabilityRow> rows) {
        try {
            return outageReportService.collect(team, w, rows);
        } catch (Exception e) {
            log.warn("Haftalık kesinti verisi toplanamadı (team={} week={}) — mail EK OLMADAN gidiyor: {}",
                    team.getName(), w.weekLabel(), e.toString(), e);
            return null;
        }
    }

    /**
     * Haftanın kesinti detayı PDF'i — mail eki.
     *
     * <p>Kesinti YAŞANMAYAN haftalarda da eklenir (kullanıcı kararı): rapor arşivi her hafta bir
     * dosya içerecek şekilde tutarlı kalsın ve "ek gelmedi, unutuldu mu?" sorusu doğmasın.
     *
     * <p>Erişilebilirlik satırları PARAMETRE olarak geçiliyor: {@code buildTeamReport} onları
     * zaten hesapladı; toplayıcının yeniden hesaplaması tüm uptime sorgularını ikinci kez
     * koşturmak olurdu (tek pod, 200-1000+ domain).
     *
     * <p>Toplama ya da çizim herhangi bir sebeple patlarsa boş liste döner ve <b>mail ek olmadan
     * yine gider</b>. Haftalık rapor bir ek hatası yüzünden hiç gitmemezlik etmemeli.
     */
    private List<EmailNotificationService.MailAttachment> outageAttachment(Team team, Window w, TeamReport report) {
        if (report.outage() == null) return List.of();   // toplama düşmüş, gövde zaten ekten söz etmiyor
        try {
            byte[] pdf = outageReportService.pdf(report.outage());
            if (pdf.length == 0) return List.of();
            return List.of(new EmailNotificationService.MailAttachment(
                    WeeklyOutageReportService.fileName(team.getName(), w), pdf, "application/pdf"));
        } catch (Exception e) {
            log.warn("Haftalık kesinti eki hazırlanamadı (team={} week={}) — mail EK OLMADAN gidiyor: {}",
                    team.getName(), w.weekLabel(), e.toString(), e);
            return List.of();
        }
    }

    // ── Önizleme / test / durum (Ayarlar sayfası) ────────────────────────────────

    /** Geriye uyumlu: hafta belirtilmezse geçen tam hafta (e-posta ile giden). */
    public PreviewResult preview(Long teamId) {
        return preview(teamId, null);
    }

    /**
     * Tek takımın haftalık raporunu GÖNDERMEDEN üretir (Ayarlar → önizleme).
     * weekOffset: 0 = bu hafta (kısmi), 1 = geçen tam hafta (e-posta ile giden), null → 1. [0,8] aralığına kırpılır.
     */
    public PreviewResult preview(Long teamId, Integer weekOffset) {
        Team team = teamRepo.findById(teamId)
                .orElseThrow(() -> new IllegalArgumentException("Takım bulunamadı: " + teamId));
        int offset = weekOffset != null ? Math.max(0, Math.min(weekOffset, 8)) : 1;
        Window w = windowForOffset(offset);
        List<CertificateInventory> domains =
                uptimeInventory(teamId);
        TeamReport report = buildTeamReport(team, w, domains);
        return new PreviewResult(report.html(), team.getName(), w.weekLabel(),
                List.of(report.to()), List.of(report.cc()), domains.size(), report.to().length == 0);
    }

    /** Seçilen takımın raporunu YALNIZ verilen test adresine gönderir (cc yok; idempotency log'una yazmaz). */
    public String sendTest(Long teamId, String email) {
        Team team = teamRepo.findById(teamId)
                .orElseThrow(() -> new IllegalArgumentException("Takım bulunamadı: " + teamId));
        Window w = lastFullWeekWindow();
        List<CertificateInventory> domains =
                uptimeInventory(teamId);
        TeamReport report = buildTeamReport(team, w, domains);
        String subject = "[Site Monitor][TEST] " + team.getName() + " — Haftalık Erişilebilirlik (" + w.weekLabel() + ")";
        String[] to = { email };
        // Test maili gerçek mailin AYNISI olmalı — eki taşımasaydı PDF ancak pazartesi sabahı
        // görülebilirdi, yani göndermeden önce doğrulanamazdı.
        String status = emailService.sendHtmlWithAttachments(to, null, subject, report.html(), null,
                outageAttachment(team, w, report));
        saveNotificationLog(team, to, null, subject, report.html(), status, "WEEKLY_AVAILABILITY_TEST");
        log.info("Haftalık erişilebilirlik TEST maili: team={} week={} to={} status={}",
                team.getName(), w.weekLabel(), SecretMask.maskEmails(email), status);
        return status;
    }

    /**
     * Kesinti PDF'ini GÖNDERMEDEN üretir (Ayarlar → önizleme; ekin indirilebilir hâli).
     *
     * <p>Neden ayrı bir yol var: eki doğrulamanın tek yolu mail göndermek olsaydı, PDF'e bakmak
     * için ya pazartesiyi beklemek ya da gerçek bir adrese test maili atmak gerekirdi. Önizleme
     * ikisini de gereksiz kılar.
     *
     * @param weekOffset 0 = bu hafta (kısmi), 1 = geçen tam hafta (e-posta ile giden); [0,8] aralığına kırpılır
     * @return PDF baytları; üretim düşerse boş dizi (çağıran 503/uyarı döndürür)
     */
    public byte[] outagePdf(Long teamId, Integer weekOffset) {
        Team team = teamRepo.findById(teamId)
                .orElseThrow(() -> new IllegalArgumentException("Takım bulunamadı: " + teamId));
        int offset = weekOffset != null ? Math.max(0, Math.min(weekOffset, 8)) : 1;
        Window w = windowForOffset(offset);
        List<CertificateInventory> domains =
                uptimeInventory(teamId);
        TeamReport report = buildTeamReport(team, w, domains);
        // buildTeamReport veriyi ZATEN topladı (gövdedeki ek bandı için) — yeniden toplamak
        // bütün alarm sorgularını ikinci kez koşturmak olurdu.
        return report.outage() == null ? new byte[0] : outageReportService.pdf(report.outage());
    }

    /** Önizleme/indirme için ek dosya adı — mailde gidenle AYNI ad. */
    public String outagePdfFileName(Long teamId, Integer weekOffset) {
        Team team = teamRepo.findById(teamId)
                .orElseThrow(() -> new IllegalArgumentException("Takım bulunamadı: " + teamId));
        int offset = weekOffset != null ? Math.max(0, Math.min(weekOffset, 8)) : 1;
        return WeeklyOutageReportService.fileName(team.getName(), windowForOffset(offset));
    }

    /** Ayarlar durum kartı: genel anahtar + cron + raporlanan hafta + mail kitlesindeki takımlar (≥1 domain). */
    public StatusResult status() {
        Window w = lastFullWeekWindow();
        List<TeamStatus> teamStatuses = new ArrayList<>();
        for (Team team : teamRepo.findByActiveTrueOrderByNameAsc()) {
            // Kart "gerçek mail kitlesi"ni gösterir: takım anahtarı kapalıysa o takıma mail gitmiyor.
            if (!Boolean.TRUE.equals(team.getWeeklyAvailabilityEnabled())) continue;
            List<CertificateInventory> domains =
                    uptimeInventory(team.getId());
            if (domains.isEmpty() && !mailsForMonitors(team.getId())) continue; // gerçek mail kitlesi
            String[] to = resolveTo(team);
            String[] cc = resolveCc(team.getId(), to);
            Optional<WeeklyAvailabilityLog> prev =
                    walRepo.findByTeamIdAndReportYearAndWeekNo(team.getId(), w.year(), w.week());
            teamStatuses.add(new TeamStatus(team.getId(), team.getName(), domains.size(),
                    List.of(to), List.of(cc),
                    prev.map(this::displayStatus).orElse(null),
                    prev.map(WeeklyAvailabilityLog::getSentAt).orElse(null)));
        }
        return new StatusResult(isEnabled(), cronExpr, w.weekLabel(), teamStatuses, weekOptions());
    }

    /** Kartta gösterilen durum: bayat SENDING (pod gönderirken durdu) {@value #ST_INTERRUPTED} olarak; diğerleri aynen. */
    String displayStatus(WeeklyAvailabilityLog l) {
        if (l == null) return null;
        if (ST_SENDING.equals(l.getStatus()) && isStale(l.getSentAt(), clock.instant())) return ST_INTERRUPTED;
        return l.getStatus();
    }

    /** Arşiv listesi: gönderilmiş haftalık erişilebilirlik mailleri (en yeni üstte). includeTest → test maillerini de getir. */
    public List<ArchivedMail> history(int limit, boolean includeTest) {
        List<String> triggers = includeTest ? ARCHIVE_TRIGGERS : List.of("WEEKLY_AVAILABILITY");
        int cap = Math.max(1, Math.min(limit, 500));
        return notificationLogRepo.findByTriggerInOrderBySentAtDesc(triggers, PageRequest.of(0, cap))
                .stream()
                .map(n -> new ArchivedMail(n.getId(), n.getSentAt(), n.getRecipientName(),
                        n.getRecipientEmail(), n.getCc(), n.getSubject(), n.getEmailStatus(), n.getTrigger()))
                .toList();
    }

    /**
     * System Health kartı: scheduler işinin durumu — açık/duraklatılmış, cron, sıradaki çalışma,
     * ve son zamanlanmış çalışmanın özeti (weekly_availability_log'tan; restart/multi-pod dayanıklı).
     */
    public Map<String, Object> schedulerHealth() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", isEnabled());
        m.put("cron", cronExpr);
        // Sıradaki çalışma — cron'dan (Europe/Istanbul) → UTC ISO
        try {
            ZonedDateTime next = CronExpression.parse(cronExpr).next(ZonedDateTime.now(IST));
            m.put("next_run", next != null ? UTC_ISO.format(next.toInstant()) : null);
        } catch (Exception e) {
            m.put("next_run", null);
        }
        // Son çalışma — en yeni weekly_availability_log kaydı + o (yıl,hafta) için özet
        Optional<WeeklyAvailabilityLog> last = walRepo.findTopByOrderBySentAtDesc();
        if (last.isPresent()) {
            WeeklyAvailabilityLog l = last.get();
            List<WeeklyAvailabilityLog> group = walRepo.findByReportYearAndWeekNo(l.getReportYear(), l.getWeekNo());
            long sent     = group.stream().filter(x -> "SENT".equals(x.getStatus())).count();
            // Yarıda kalmış (bayat SENDING) gönderim de başarısız sayılır — sağlık kartı "uyarı" göstersin (2026-10-21).
            long failed   = group.stream().filter(x -> (x.getStatus() != null && x.getStatus().startsWith("FAIL"))
                    || ST_INTERRUPTED.equals(displayStatus(x))).count();
            long noRecip  = group.stream().filter(x -> "NO_RECIPIENT".equals(x.getStatus())).count();
            LocalDate lrMon = LocalDate.of(l.getReportYear(), 1, 4)
                    .with(WeekFields.ISO.weekOfWeekBasedYear(), l.getWeekNo())
                    .with(DayOfWeek.MONDAY);
            m.put("last_run_at", l.getSentAt());
            m.put("last_run_week", weekRangeLabel(lrMon, lrMon.plusDays(6)));
            m.put("last_run_year", l.getReportYear());
            m.put("last_run_week_no", l.getWeekNo());
            m.put("last_run_sent", sent);
            m.put("last_run_failed", failed);
            m.put("last_run_no_recipient", noRecip);
            m.put("last_run_teams", group.size());
        } else {
            m.put("last_run_at", null);
        }
        return m;
    }

    /** Tek bir arşiv kaydının tam içeriği (HTML gövdesi dahil). Yalnız haftalık erişilebilirlik trigger'ları. */
    public ArchivedMailDetail historyItem(Long id) {
        NotificationLog n = notificationLogRepo.findById(id)
                .filter(x -> ARCHIVE_TRIGGERS.contains(x.getTrigger()))
                .orElseThrow(() -> new IllegalArgumentException("Arşiv kaydı bulunamadı: " + id));
        return new ArchivedMailDetail(n.getId(), n.getSentAt(), n.getRecipientName(), n.getRecipientEmail(),
                n.getCc(), n.getSubject(), n.getEmailStatus(), n.getTrigger(), n.getMessage());
    }

    // ── Hesaplama ───────────────────────────────────────────────────────────────

    AvailabilityRow computeRow(String domain, List<UptimeCheck> ordered, Instant windowEnd, Integer certDays) {
        // Bakım (maintenance=true) satırları uptime %'sinden + yanıt sürelerinden HARİÇ tutulur (nonMaint).
        List<UptimeCheck> nonMaint = ordered.stream().filter(c -> !Boolean.TRUE.equals(c.getMaintenance())).toList();
        int total = nonMaint.size();
        if (total == 0) {
            return new AvailabilityRow(domain, null, 0, 0, 0, null, null, certDays);
        }
        long up = nonMaint.stream().filter(WeeklyAvailabilityReportService::isUp).count();
        // 2 ondalık hassasiyet; hiç down örnek varsa (up<total) asla 100.00 gösterme — yuvarlama
        // tek bir kesinti örneğini (örn. 2015/2016 = %99.95) yanıltıcı şekilde %100'e çekmesin.
        double pct = com.sitemonitor.util.AvailabilityMath.pct(total, up, 2);   // tek kural (O-5)

        // Yanıt süreleri (yalnız up + responseMs dolu) — bakım hariç
        List<Long> resp = nonMaint.stream()
                .filter(WeeklyAvailabilityReportService::isUp)
                .map(UptimeCheck::getResponseMs)
                .filter(Objects::nonNull)
                .sorted()
                .toList();
        Long avg = resp.isEmpty() ? null : Math.round(resp.stream().mapToLong(Long::longValue).average().orElse(0));
        Long p95 = percentile(resp, 95);

        // Kesinti blokları (ardışık down)
        int outageCount = 0;
        long totalDownMs = 0, longestMs = 0;
        boolean inDown = false;
        boolean outagePaused = false;   // down iken bakıma girdi, henüz kurtarılmadı — bkz. M2-COUNT
        Instant downStart = null;
        // Kesinti blokları TÜM satırlar üzerinde yürünür. Bir bakım satırı, sürmekte olan kesintinin
        // SÜRESİNİ dondurur (bakım dakikaları downMin/longest'e girmez, M2) ama kesintiyi KAPATMAZ:
        // bakımdan sonra hâlâ down ise bu AYNI kesintinin devamıdır, yeni bir kesinti değil (M2-COUNT).
        // Yalnız araya gerçek bir kurtarma (up) girdiğinde kesinti biter → sonraki down yeni kesintidir.
        for (UptimeCheck c : ordered) {
            Instant t = parse(c.getCheckedAt());
            if (Boolean.TRUE.equals(c.getMaintenance())) {
                if (inDown) {   // süreyi bakım başında dondur; kesinti kimliğini koru (kapatma)
                    long d = durationMs(downStart, t);
                    totalDownMs += d; longestMs = Math.max(longestMs, d);
                    inDown = false; downStart = null; outagePaused = true;
                }
                continue;   // bakım süresi kesintiye sayılmaz
            }
            if (!isUp(c)) {
                if (!inDown) {
                    inDown = true; downStart = t;
                    if (outagePaused) outagePaused = false;   // bakım sonrası devam → aynı kesinti, TEKRAR sayma
                    else outageCount++;                       // yeni kesinti
                }
            } else {   // up örneği — sürmekte/beklemekte olan kesinti (varsa) çözüldü
                if (inDown) {
                    long d = durationMs(downStart, t);
                    totalDownMs += d; longestMs = Math.max(longestMs, d);
                    inDown = false; downStart = null;
                }
                outagePaused = false;   // bakımda beklerken kurtarma geldi → kesinti kapandı
            }
        }
        if (inDown) { // pencere sonuna kadar sürüyor
            long d = durationMs(downStart, windowEnd);
            totalDownMs += d; longestMs = Math.max(longestMs, d);
        }
        long downMin = Math.round(totalDownMs / 60000.0);
        long longestMin = Math.round(longestMs / 60000.0);
        return new AvailabilityRow(domain, pct, outageCount, downMin, longestMin, avg, p95, certDays);
    }

    private AvailabilitySummary summarize(List<AvailabilityRow> rows) {
        List<AvailabilityRow> withData = rows.stream().filter(r -> r.availabilityPct() != null).toList();
        Double avg = withData.isEmpty() ? null
                : Math.round(withData.stream().mapToDouble(AvailabilityRow::availabilityPct).average().orElse(0) * 100.0) / 100.0;
        // Domainlerden biri bile %100 değilse ortalama da yanıltıcı şekilde 100.00 gösterilmesin.
        if (avg != null && avg >= 100.0 && withData.stream().anyMatch(r -> r.availabilityPct() < 100.0)) avg = 99.99;
        AvailabilityRow best = withData.stream().max(Comparator.comparingDouble(AvailabilityRow::availabilityPct)).orElse(null);
        AvailabilityRow worst = withData.stream().min(Comparator.comparingDouble(AvailabilityRow::availabilityPct)).orElse(null);
        int downCount = (int) rows.stream().filter(r -> r.outageCount() > 0).count();
        Integer nearestCert = rows.stream().map(AvailabilityRow::certDaysRemaining)
                .filter(Objects::nonNull).min(Integer::compareTo).orElse(null);
        return new AvailabilitySummary(rows.size(), withData.size(), avg,
                best != null ? best.domain() : null, best != null ? best.availabilityPct() : null,
                worst != null ? worst.domain() : null, worst != null ? worst.availabilityPct() : null,
                downCount, nearestCert);
    }

    // ── Alıcı çözümü ──────────────────────────────────────────────────────────────

    private String[] resolveTo(Team team) {
        String email = team.getEmail() != null ? team.getEmail().trim() : "";
        if (!email.isBlank()) return new String[]{email};
        // Takım kutusu yoksa: CC adaylarından ilkini TO yap (aşağıda resolveCc bunu dışlamaz —
        // hiç alıcı kalmasın diye burada erkenden ele alıyoruz).
        List<String> cc = collectCc(team.getId());
        return cc.isEmpty() ? new String[0] : new String[]{cc.get(0)};
    }

    private String[] resolveCc(Long teamId, String[] to) {
        Set<String> exclude = new HashSet<>();
        for (String t : to) exclude.add(t.toLowerCase());
        List<String> cc = new ArrayList<>();
        for (String e : collectCc(teamId)) {
            if (exclude.add(e.toLowerCase())) cc.add(e);
        }
        return cc.toArray(new String[0]);
    }

    /** Haftalık raporun CC rolleri: PO → TECH (takımın eskalasyon kontağı, 2026-09-22) → MANAGER. CLEVEL bilinçli DIŞARIDA
     *  (yalnız kritik eskalasyonda devreye girer; rutin haftalık özet üst kademeye gitmez). */
    static final List<String> CC_ROLES = List.of("PO", "TECH", "MANAGER");

    /** Takımın PO + TECH + MANAGER eskalasyon kontak e-postaları (dedup); hiç kontak yoksa orgRole=PO kullanıcılar. */
    private List<String> collectCc(Long teamId) {
        Set<String> seen = new HashSet<>();
        List<String> out = new ArrayList<>();
        for (String role : CC_ROLES) {
            List<EscalationContact> cs = contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, role);
            if (inactiveGuard != null) cs = inactiveGuard.withoutInactive(cs, "haftalık erişilebilirlik CC takım " + teamId);
            for (EscalationContact c : cs) {
                addEmail(out, seen, c.getEmail());
            }
        }
        if (out.isEmpty()) {
            for (AppUser u : userRepo.findByTeamIdAndOrgRoleAndActiveTrue(teamId, "PO")) {
                addEmail(out, seen, u.getEmail());
            }
        }
        return out;
    }

    private static void addEmail(List<String> out, Set<String> seen, String email) {
        if (email == null) return;
        String e = email.trim();
        if (!e.isBlank() && seen.add(e.toLowerCase())) out.add(e);
    }

    // ── Kayıt ─────────────────────────────────────────────────────────────────────

    private void saveNotificationLog(Team team, String[] to, String[] cc, String subject, String html, String status, String trigger) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L); // sentinel: alert kaynaklı DEĞİL (kolon NOT NULL) — aksi halde insert düşer, arşiv oluşmaz
            n.setSentAt(UTC_ISO.format(Instant.now()));
            n.setRecipientName(team.getName());
            n.setRecipientEmail(String.join(", ", to));
            n.setRecipientRole("COMBINED");
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(trigger);
            n.setEmailFrom(emailService.getEmailFrom());
            if (cc != null && cc.length > 0) n.setCc(String.join(", ", cc));
            notificationLogRepo.save(n);
        } catch (Exception e) {
            log.warn("Haftalık erişilebilirlik NotificationLog kaydı başarısız: {}", e.getMessage());
        }
    }

    // ── Yardımcılar ────────────────────────────────────────────────────────────────

    private static boolean isUp(UptimeCheck c) { return "up".equalsIgnoreCase(c.getStatus()); }

    private static Long percentile(List<Long> sortedAsc, double p) {
        if (sortedAsc.isEmpty()) return null;
        int idx = (int) Math.ceil(p / 100.0 * sortedAsc.size()) - 1;
        idx = Math.max(0, Math.min(idx, sortedAsc.size() - 1));
        return sortedAsc.get(idx);
    }

    private static long durationMs(Instant from, Instant to) {
        if (from == null || to == null) return 0;
        long d = to.toEpochMilli() - from.toEpochMilli();
        return Math.max(0, d);
    }

    private static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return Instant.parse(iso.endsWith("Z") ? iso : iso + "Z"); }
        catch (Exception e) { return null; }
    }
}
