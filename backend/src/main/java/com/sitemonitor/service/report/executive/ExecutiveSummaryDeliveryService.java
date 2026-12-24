package com.sitemonitor.service.report.executive;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.ExecutiveReportRow;
import com.sitemonitor.model.ExecutiveSummaryReport;
import com.sitemonitor.model.ExecutiveSummaryTeamReport;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.ExecutiveSummaryReportRepository;
import com.sitemonitor.repository.ExecutiveSummaryTeamReportRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.mail.ExecutiveSummaryMail;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.report.ExecutiveSummaryPdfWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * AYLIK YÖNETİCİ ÖZETİ GÖNDERİMİ (2026-10-10).
 *
 * <h2>Zamanlama ve "tam bir kez"</h2>
 * <ul>
 *   <li>Varsayılan KAPALI (opt-in, {@link ExecutiveSummarySettings#ENABLED_KEY}). Zamanlanmış tetik
 *       ({@code ExecutiveSummaryScheduling}, canlı cron, varsayılan ayın 1'i 09:00 TR) {@code scheduler_lock}
 *       "executive-summary" altında {@link #runScheduled} çağırır; kapsadığı ay = ÖNCEKİ takvim ayı.</li>
 *   <li>Ay başına TEK kayıt ({@code executive_summary_reports}, UNIQUE yıl×ay): ilk talep INSERT, sonraki talepler koşullu
 *       UPDATE ({@code reclaim}). İki pod aynı anda gelirse yalnız biri talep eder; SENT/PARTIAL bir ay zamanlanmış yoldan
 *       ASLA ikinci kez gitmez.</li>
 *   <li>Saatlik telafi ({@link #catchUp}): bu ayın planlı anından sonraki {@value #CATCH_UP_HOURS} saat içinde, önceki ay
 *       gönderilmemişse (kayıt yok — pod kapalıydı) ya da yeniden denenebilir durumdaysa (FAILED / NO_RECIPIENT /
 *       SKIPPED_MAIL_OFF / SKIPPED_DISABLED) ve deneme sayısı {@value #MAX_ATTEMPTS}'ün altındaysa gönderir.</li>
 *   <li><b>Yarıda kalan SENDING (çok pod R2a, MP-42, 2026-10-22; inceleme REP-1, 2026-10-23):</b> ilk BCC diliminden
 *       ÖNCE kayda kalıcı bir "gönderim başladı" işareti yazılır ({@code send_started_claim} = talep anı, iz adı, planlanan
 *       alıcı / dilim sayısı — koşullu UPDATE; yazılamazsa HİÇBİR dilim gönderilmez). Talebi {@link #STALE_SENDING}'den eski
 *       SENDING kaydı telafide işarete ve izlere ({@code notification_logs}) göre kapanır: işaret YOK ve dilim izi yok →
 *       posta hiç gitmedi: kayıt koşullu FAILED olur ve aynı telafi yeniden gönderir; işaret VAR ve planlanan dilimlerin
 *       HEPSİNİN sonuç izi var → sonuç izlerden yazılır (hepsi başarısızsa FAILED — telafi yeniden dener; gerçekten hiçbiri
 *       gitmedi); işaret var ama izler eksik (DB kesintisinde iz yazılamadı, pod dilim ortasında öldü) ya da işaretsiz iz
 *       (eski sürüm pod) → SONUÇ BİLİNMİYOR: PARTIAL + {@code FAILED: sonuç bilinmiyor …} izi, YENİDEN GÖNDERİLMEZ (en çok bir
 *       kez; yönetici "Şimdi gönder" ile karar verir). İzler iz adıyla aranır — takım sonradan yeniden adlandırılsa da bulunur.
 *       Bitirme yazımı koşulludur ({@code claimed_at}) ve {@value #FINISH_TRIES} kez denenir.</li>
 *   <li><b>Deneme aralığı:</b> zamanlanmış / telafi yolu son talebi {@link #MIN_RECLAIM_SPACING}'ten yeni bir kaydı yeniden
 *       talep etmez (aynı saatte geç kalan ikinci pod deneme hakkını boşa harcamasın); elle gönderim bekletmez.</li>
 * </ul>
 *
 * <h2>Takım özetleri (2026-10-10, kullanıcı isteği: "takım bazlı yönetici ayarlaması")</h2>
 * Aynı tetik, kurum özetinden SONRA, gönderimi açık her AKTİF takım için o takımın özetini o takımın alıcılarına gönderir
 * ({@link ExecutiveSummaryTeamService}). Kurum özetinin açık/kapalı olması takım özetlerini etkilemez. Her takım × ay
 * {@code executive_summary_team_reports}'ta aynı "tam bir kez" kapısından geçer; bir takımın hatası diğerlerini durdurmaz.
 * Takım sayısı kadar döngü (sınırlı); kurum geneli ham veri koşu başına bir kez okunur
 * ({@link ExecutiveSummaryService#newRunShared()}). Kapalı takım için kayıt yazılmaz (gürültü olmasın).
 *
 * <h2>Alıcılar</h2>
 * Kurum: açık adres listesi + (ayar açıksa) aktif GLOBAL yöneticilerin adresleri; takım: takım ayarı. Küçük harf tekil.
 * Pasif kullanıcıya ait adres düşer ({@code InactiveRecipientGuard}; huni de ayrıca süzer). Posta GİZLİ alıcılarla (BCC),
 * {@value #BCC_CHUNK}'lük dilimlerle gider; ek: PDF.
 *
 * <h2>İz ("gönderilmeyen bildirim nedenini söyler")</h2>
 * Her dilim {@code notification_logs}'a (tetik {@code EXECUTIVE_SUMMARY}) yazılır; alıcı yoksa {@code SKIPPED: alıcı yok}
 * satırı; özet kapalıyken zamanlanmış koşu ayın kaydına {@code SKIPPED_DISABLED} bırakır. Test gönderimi
 * ({@code EXECUTIVE_SUMMARY_TEST}) yalnız isteyen yöneticinin KENDİ adresine gider ve ay kaydına dokunmaz.
 * Sistem bakımı susturması diğer raporlarda olduğu gibi bu postaya UYGULANMAZ (alarm bildirimi değildir).
 */
@Slf4j
@Service
public class ExecutiveSummaryDeliveryService {

    public static final int BCC_CHUNK = 100;
    public static final int MAX_ATTEMPTS = 3;
    public static final int CATCH_UP_HOURS = 72;
    public static final String TRIGGER = "EXECUTIVE_SUMMARY";
    public static final String TRIGGER_TEST = "EXECUTIVE_SUMMARY_TEST";
    /** Ayın gece özeti henüz yazılmadı (sonraki ayın 1'i 06:00 öncesi) — zamanlanmış yol bekler, telafi sonra gönderir. */
    public static final String DATA_PENDING = "DATA_PENDING";
    /** Elle takım gönderimi: alıcılar (takım / ayar / üye / müdür) okunamadı — hiçbir şey gönderilmedi. */
    public static final String RECIPIENTS_UNAVAILABLE = "RECIPIENTS_UNAVAILABLE";
    /** Test postası sınırı: yönetici başına {@value #TEST_LIMIT} / {@value #TEST_WINDOW_MS} ms. */
    /** Gözden geçirme izi ve "hazır, gözden geçir" postasının tetik adı (R2, 2026-12-10; ad kalıcı). */
    public static final String TRIGGER_REVIEW = "EXECUTIVE_SUMMARY_REVIEW";
    /** Gözden geçirilmeyen ay bu kadar gün sonra kendiliğinden gönderilir (kullanıcı kararı 2026-12-10). */
    public static final int REVIEW_AUTO_SEND_DAYS = 3;
    /** {@code review_state}: bekliyor / yapılandırıcı onayladı / süre dolunca kendiliğinden (adlar kalıcı). */
    public static final String REVIEW_PENDING = "PENDING";
    public static final String REVIEW_APPROVED = "APPROVED";
    public static final String REVIEW_AUTO = "AUTO";
    /** Onay isteği: ay gözden geçirme beklemiyor (sonuç kodu). */
    public static final String NOT_AWAITING = "NOT_AWAITING";
    public static final int TEST_LIMIT = 3;
    public static final long TEST_WINDOW_MS = 10 * 60_000L;

    static final Set<String> RETRYABLE = Set.of(ExecutiveSummaryReport.FAILED, ExecutiveSummaryReport.NO_RECIPIENT,
            ExecutiveSummaryReport.SKIPPED_MAIL_OFF, ExecutiveSummaryReport.SKIPPED_DISABLED);
    private static final DateTimeFormatter UTC_ISO = ExecutiveSummaryContext.UTC_ISO;

    private final ExecutiveSummaryService summaryService;
    private final ExecutiveSummarySettings settings;
    private final ExecutiveSummaryReportRepository reportRepo;
    private final EmailNotificationService emailService;
    private final NotificationLogRepository notificationLogRepo;
    private final AppUserRepository userRepo;
    private final UserService userService;
    private final AppSettingsService appSettings;

    @Autowired(required = false)
    private InactiveRecipientGuard inactiveGuard;

    /** Takım özetleri (birim testlerinde yoksa takım yolu kapalıdır; kurum yolu birebir aynı çalışır). */
    @Autowired(required = false)
    private ExecutiveSummaryTeamService teamService;

    @Autowired(required = false)
    private ExecutiveSummaryTeamReportRepository teamReportRepo;

    /**
     * Yarıda kalan talebin dilim izleri ({@code notification_logs}) bununla okunur (R2a, MP-42). Yoksa (birim testleri) yarıda
     * kalan SENDING kaydı eski kuraldaki gibi yalnız elle devralınır.
     */
    @Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    void setJdbc(org.springframework.jdbc.core.JdbcTemplate j) { this.jdbc = j; }

    /** Ay notu (R2): yoksa (birim testleri) posta notsuzdur — çıktı 2026-12-10 öncesiyle birebir. */
    @Autowired(required = false)
    private ExecutiveSummaryNoteService noteService;

    void setNoteService(ExecutiveSummaryNoteService n) { this.noteService = n; }

    /** Kendiliğinden gönderimin sistem denetim satırı (yoksa yazılmaz). */
    @Autowired(required = false)
    private com.sitemonitor.service.AuditService auditService;

    private final Map<String, Deque<Long>> testTimes = new ConcurrentHashMap<>();

    public ExecutiveSummaryDeliveryService(ExecutiveSummaryService summaryService, ExecutiveSummarySettings settings,
                                           ExecutiveSummaryReportRepository reportRepo, EmailNotificationService emailService,
                                           NotificationLogRepository notificationLogRepo, AppUserRepository userRepo,
                                           @org.springframework.context.annotation.Lazy UserService userService,
                                           AppSettingsService appSettings) {
        this.summaryService = summaryService;
        this.settings = settings;
        this.reportRepo = reportRepo;
        this.emailService = emailService;
        this.notificationLogRepo = notificationLogRepo;
        this.userRepo = userRepo;
        this.userService = userService;
        this.appSettings = appSettings;
    }

    void setInactiveGuard(InactiveRecipientGuard g) { this.inactiveGuard = g; }

    void setTeamParts(ExecutiveSummaryTeamService teamService, ExecutiveSummaryTeamReportRepository teamReportRepo) {
        this.teamService = teamService;
        this.teamReportRepo = teamReportRepo;
    }

    /** Takım yolu kurulu mu (Spring bağlamında her zaman; bean'siz birim testinde hayır). */
    public boolean teamsAvailable() { return teamService != null && teamReportRepo != null; }

    /** Gönderim sonucu. {@code status} kayıt durumu ya da atlama kodu (ALREADY_SENT, IN_PROGRESS, DISABLED, NOT_DUE …). */
    public record Result(String status, String month, int recipients, int chunks, String detail) { }

    /**
     * Çözülmüş alıcılar: adresler + kaynak sayıları + pasif olduğu için düşenler. {@code complete=false}: global yöneticiler
     * okunamadı — önizleme yine çizilir, gönderim YAPILMAZ (eksik listeyle ayı "gönderildi" diye kapatmaz).
     */
    public record Recipients(List<String> emails, int explicitCount, int adminCount, int droppedInactive, boolean complete) {
        public boolean isEmpty() { return emails.isEmpty(); }
    }

    /** Gönderimin alıcı kümesi (kurum ya da takım): adresler + pasif olduğu için düşen sayısı. */
    record Audience(List<String> emails, int droppedInactive) {
        boolean isEmpty() { return emails.isEmpty(); }
    }

    // ── Kayıt yuvaları (kurum geneli / takım) ───────────────────────────────────────────────────────────────────────

    /** Ay kaydının deposu — kurum geneli ve takım kayıtları aynı talep / bitirme mantığını paylaşır. */
    interface Slot {
        /** Günlük ve iz etiketi ("kurum geneli" / "takım #5 Ödeme"). */
        String label();
        /** {@code notification_logs.recipient_name}. */
        String traceName();
        ExecutiveReportRow find(YearMonth m);
        ExecutiveReportRow newRow(YearMonth m);
        ExecutiveReportRow saveAndFlush(ExecutiveReportRow r);
        void save(ExecutiveReportRow r);
        int reclaim(Long id, String expectedStatus, Integer expectedAttempts, Integer nextAttempts, String claimedAt,
                    String triggerKind, String actor);
        /** Koşullu bitirme (R2a, MP-42): satırın alanları {@code row}'dan; yalnız hâlâ {@code claimedAt} talebiyse. */
        int finishIfClaimed(ExecutiveReportRow row, String claimedAt);
        /** "Gönderim başladı" işareti (R2a inceleme REP-1): yalnız hâlâ {@code claimedAt} talebinin SENDING satırına. */
        int markSendStarted(ExecutiveReportRow row, String claimedAt, int recipients, int chunks);
        /** Kapsamın takımı (kurum = null). */
        default Long teamId() { return null; }
        /** Gönderim öncesi gözden geçirme açık mı (R2). */
        default boolean reviewEnabled() { return false; }
        /** Talep edilmiş SENDING satırını AWAITING_REVIEW'a çeker (R2) — yalnız hâlâ {@code claimedAt} talebiyse. */
        default int finishAwaitingReview(ExecutiveReportRow r, String claimedAt, String detail, String subject,
                                         String summaryStatus, String summaryJson, String startedAt) {
            throw new UnsupportedOperationException();
        }
        /** Gözden geçirilen ayın gönderim talebi (R2): yalnız hâlâ {@code startedAt} anlı AWAITING_REVIEW satırı. */
        default int claimReview(Long id, String startedAt, String claimedAt, String triggerKind, String actor, String state) {
            throw new UnsupportedOperationException();
        }
    }

    private final Slot orgSlot = new Slot() {
        @Override public String label() { return "kurum geneli"; }
        @Override public String traceName() { return "Yönetici Özeti"; }
        @Override public ExecutiveReportRow find(YearMonth m) {
            return reportRepo.findByReportYearAndReportMonth(m.getYear(), m.getMonthValue()).orElse(null);
        }
        @Override public ExecutiveReportRow newRow(YearMonth m) {
            ExecutiveSummaryReport r = new ExecutiveSummaryReport();
            r.setReportYear(m.getYear());
            r.setReportMonth(m.getMonthValue());
            return r;
        }
        @Override public ExecutiveReportRow saveAndFlush(ExecutiveReportRow r) {
            return reportRepo.saveAndFlush((ExecutiveSummaryReport) r);
        }
        @Override public void save(ExecutiveReportRow r) { reportRepo.save((ExecutiveSummaryReport) r); }
        @Override public int reclaim(Long id, String st, Integer exp, Integer next, String at, String trig, String actor) {
            return reportRepo.reclaim(id, st, exp, next, at, trig, actor);
        }
        @Override public int finishIfClaimed(ExecutiveReportRow r, String claimedAt) {
            return reportRepo.finishIfClaimed(r.getId(), claimedAt, r.getStatus(), r.getRecipientCount(), r.getChunkCount(),
                    r.getDetail(), r.getSubject(), r.getSummaryStatus(), r.getSummaryJson(), r.getSentAt());
        }
        @Override public int markSendStarted(ExecutiveReportRow r, String claimedAt, int recipients, int chunks) {
            return reportRepo.markSendStarted(r.getId(), claimedAt, traceName(), recipients, chunks);
        }
        @Override public boolean reviewEnabled() { return settings.reviewEnabled(); }
        @Override public int finishAwaitingReview(ExecutiveReportRow r, String claimedAt, String detail, String subject,
                                                  String summaryStatus, String summaryJson, String startedAt) {
            return reportRepo.finishAwaitingReview(r.getId(), claimedAt, detail, subject, summaryStatus, summaryJson, startedAt);
        }
        @Override public int claimReview(Long id, String startedAt, String claimedAt, String trig, String actor, String state) {
            return reportRepo.claimReview(id, startedAt, claimedAt, trig, actor, state);
        }
    };

    private Slot teamSlot(Long teamId, String teamName) {
        String name = teamName == null || teamName.isBlank() ? "#" + teamId : teamName;
        return new Slot() {
            @Override public String label() { return "takım #" + teamId + " " + name; }
            @Override public String traceName() { return clip("Yönetici Özeti · " + name, 200); }
            @Override public ExecutiveReportRow find(YearMonth m) {
                return teamReportRepo.findByTeamIdAndReportYearAndReportMonth(teamId, m.getYear(), m.getMonthValue())
                        .orElse(null);
            }
            @Override public ExecutiveReportRow newRow(YearMonth m) {
                ExecutiveSummaryTeamReport r = new ExecutiveSummaryTeamReport();
                r.setTeamId(teamId);
                r.setReportYear(m.getYear());
                r.setReportMonth(m.getMonthValue());
                return r;
            }
            @Override public ExecutiveReportRow saveAndFlush(ExecutiveReportRow r) {
                return teamReportRepo.saveAndFlush((ExecutiveSummaryTeamReport) r);
            }
            @Override public void save(ExecutiveReportRow r) { teamReportRepo.save((ExecutiveSummaryTeamReport) r); }
            @Override public int reclaim(Long id, String st, Integer exp, Integer next, String at, String trig, String actor) {
                return teamReportRepo.reclaim(id, st, exp, next, at, trig, actor);
            }
            @Override public int finishIfClaimed(ExecutiveReportRow r, String claimedAt) {
                return teamReportRepo.finishIfClaimed(r.getId(), claimedAt, r.getStatus(), r.getRecipientCount(),
                        r.getChunkCount(), r.getDetail(), r.getSubject(), r.getSummaryStatus(), r.getSummaryJson(), r.getSentAt());
            }
            @Override public int markSendStarted(ExecutiveReportRow r, String claimedAt, int recipients, int chunks) {
                return teamReportRepo.markSendStarted(r.getId(), claimedAt, traceName(), recipients, chunks);
            }
            @Override public Long teamId() { return teamId; }
            @Override public boolean reviewEnabled() { return teamService != null && teamService.reviewEnabled(teamId); }
            @Override public int finishAwaitingReview(ExecutiveReportRow r, String claimedAt, String detail, String subject,
                                                      String summaryStatus, String summaryJson, String startedAt) {
                return teamReportRepo.finishAwaitingReview(r.getId(), claimedAt, detail, subject, summaryStatus, summaryJson,
                        startedAt);
            }
            @Override public int claimReview(Long id, String startedAt, String claimedAt, String trig, String actor, String state) {
                return teamReportRepo.claimReview(id, startedAt, claimedAt, trig, actor, state);
            }
        };
    }

    // ── Alıcılar (kurum) ────────────────────────────────────────────────────────────────────────────────────────────

    public Recipients recipients() {
        Map<String, String> out = new LinkedHashMap<>();
        int explicit = 0, admins = 0, dropped = 0;
        boolean complete = true;
        for (String e : settings.explicitRecipients()) {
            if (isInactiveOnly(e)) { dropped++; continue; }
            if (out.putIfAbsent(e.toLowerCase(Locale.ROOT), e) == null) explicit++;
        }
        if (settings.includeGlobalAdmins()) {
            try {
                for (AppUser u : userRepo.findByActiveTrueOrderByUsernameAsc()) {
                    if (!Boolean.TRUE.equals(u.getActive())) continue;
                    Boolean global = globalAdminOrNull(u);
                    if (global == null) { complete = false; continue; }   // kapsamı okunamadı: sessizce düşmez (2026-10-12)
                    if (!global) continue;
                    String e = u.getEmail() == null ? null : u.getEmail().trim();
                    if (e == null || e.isEmpty() || !e.contains("@")) continue;
                    if (out.putIfAbsent(e.toLowerCase(Locale.ROOT), e) == null) admins++;
                }
            } catch (Exception ex) {
                complete = false;
                log.warn("Yönetici özeti: global yöneticiler okunamadı: {}", ex.toString());
            }
        }
        return new Recipients(List.copyOf(out.values()), explicit, admins, dropped, complete);
    }

    private boolean isInactiveOnly(String email) {
        try {
            return inactiveGuard != null && inactiveGuard.isInactiveOnlyEmail(email);
        } catch (Exception e) {
            return false;
        }
    }

    /** Global yönetici: ADMIN + takım kapsamı yok (yerel ADMIN her zaman; LDAP ADMIN kapsamı varsa müdürdür). */
    boolean isGlobalAdmin(AppUser u) {
        return Boolean.TRUE.equals(globalAdminOrNull(u));   // belirsizse kurum geneli rapor GİTMEZ (sızıntıdan iyidir)
    }

    /** {@link #isGlobalAdmin} — kapsam okunamazsa null (çağıran alıcı listesini "eksik" işaretler). */
    Boolean globalAdminOrNull(AppUser u) {
        if (u == null || !"ADMIN".equals(u.getSystemRole())) return false;
        if (!"LDAP".equalsIgnoreCase(u.getAuthSource())) return true;
        try {
            return userService.computeViewTeamIds(u) == null;
        } catch (Exception e) {
            log.warn("Yönetici özeti: {} yöneticisinin kapsamı okunamadı: {}", u.getUsername(), e.toString());
            return null;
        }
    }

    // ── Zamanlanmış / telafi / elle ─────────────────────────────────────────────────────────────────────────────────

    /**
     * Zamanlanmış tetik: önceki ayın özeti. Kurum özeti kapalıysa ayın kaydına SKIPPED_DISABLED bırakır (yalnız ilk kez);
     * ardından gönderimi açık takımların özetleri. Dönen: kurum sonucunun aynısı.
     */
    public Result runScheduled() {
        YearMonth month = summaryService.defaultMonth();
        try {
            if (!settings.enabled()) {
                // Kapalı izi verinin hazır olmasını beklemez (gönderim yok) — eskiden 06:00 öncesi zamanlamada hiç yazılmıyordu
                recordDisabled(month);
                log.info("Aylık yönetici özeti kapalı ({}=false) — {} için gönderim yapılmadı", ExecutiveSummarySettings.ENABLED_KEY, month);
            }
            if (!ExecutiveSummaryService.dataReady(month, summaryService.now())) {
                // Zamanlama gece özetinden önceye kurulmuş (ör. 1'i 01:00): ay eksik görüntüyle KAPANMAZ — saatlik telafi
                // {@value ExecutiveSummaryService#DATA_READY_HOUR}:00'dan sonra gönderir (2026-10-12).
                log.info("Aylık yönetici özeti {}: gece özeti henüz yazılmadı — telafi {}:00'dan sonra gönderecek", month,
                        ExecutiveSummaryService.DATA_READY_HOUR);
                return new Result(DATA_PENDING, month.toString(), 0, 0, null);
            }
            Result org = settings.enabled() ? deliverOrgSafely(month, "SCHEDULED")
                    : new Result("DISABLED", month.toString(), 0, 0, "Yönetici özeti kapalı");
            runTeams(month, "SCHEDULED", false);
            return org;
        } finally {
            pruneTeamReports();   // budama her tetikte (veri bekleniyor dönüşünde de — 2026-10-12)
        }
    }

    /** Saatlik telafi (sınıf belgesi). Kurum ve takım yolları birbirinden bağımsızdır. */
    public Result catchUp() {
        try {
            releaseDueReviews();   // gözden geçirme süresi dolan aylar (R2) — telafi penceresinden bağımsız
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: gözden geçirme turu yarıda kaldı: {}", e.toString());
        }
        try {
            retryReviewed();   // gözden geçirilmiş ayların kurtarma / yeniden denemesi — telafi penceresinden bağımsız
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: gözden geçirilmiş aylar yeniden denenemedi: {}", e.toString());
        }
        boolean orgOn = settings.enabled();
        boolean teamsOn = teamsAvailable() && teamService.anyEnabled();
        if (!orgOn && !teamsOn) return new Result("DISABLED", null, 0, 0, null);
        Instant now = summaryService.now();
        YearMonth cur = summaryService.currentMonth();
        Instant planned = plannedFireThisMonth(cur, settings.cron());
        YearMonth month = cur.minusMonths(1);
        if (planned == null || planned.isAfter(now)) return new Result("NOT_DUE", month.toString(), 0, 0, null);
        if (Duration.between(planned, now).toHours() >= CATCH_UP_HOURS) {
            return new Result("WINDOW_CLOSED", month.toString(), 0, 0, null);
        }
        if (!ExecutiveSummaryService.dataReady(month, now)) return new Result(DATA_PENDING, month.toString(), 0, 0, null);
        Result org;
        if (!orgOn) {
            org = new Result("DISABLED", month.toString(), 0, 0, null);
        } else {
            ExecutiveSummaryReport row = reportRepo.findByReportYearAndReportMonth(month.getYear(), month.getMonthValue()).orElse(null);
            if (row != null && ExecutiveReportRow.SENDING.equals(row.getStatus())) {
                // Yarıda kalan talep (R2a, MP-42): izlere göre kapatılır; hiçbir dilim gitmediyse yeniden gönderilir
                org = recoverStaleSending(orgSlot, row, month, () -> deliverOrgSafely(month, "CATCH_UP"));
            } else if (row != null && (!RETRYABLE.contains(row.getStatus()) || attempts(row) >= MAX_ATTEMPTS)) {
                org = new Result("NOTHING_TO_DO", month.toString(), 0, 0, row.getStatus());
            } else {
                org = deliverOrgSafely(month, "CATCH_UP");
            }
        }
        if (teamsOn) runTeams(month, "CATCH_UP", true);
        return org;
    }

    /** Kurum gönderimi — beklenmeyen istisna takım özetlerini DURDURMAZ (2026-10-12; takım döngüsü her koşulda koşar). */
    private Result deliverOrgSafely(YearMonth month, String trigger) {
        try {
            return deliver(month, trigger, "system", false);
        } catch (RuntimeException e) {
            log.error("Aylık yönetici özeti {} (kurum, {}) beklenmeyen hata — takım özetleri yine gönderilecek: {}", month, trigger, e.toString(), e);
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, "unexpected: " + e.getClass().getSimpleName());
        }
    }

    /** Elle gönderim (global yönetici, "Şimdi gönder"): kayıt durumundan bağımsız gönderir; yalnız süren gönderim engeller. */
    public Result sendNow(YearMonth month, String actor) {
        // Alıcılar TALEPTEN ÖNCE (deliver içinde, bütün kurum yolları için). Takım yolu (sendTeamNow) da aynı sırayla.
        return deliver(month, "MANUAL", actor == null ? "admin" : actor, true);
    }

    /** Takımın elle gönderimi (global yönetici ya da takımın müdürü — kapı denetleyicide). */
    public Result sendTeamNow(Long teamId, YearMonth month, String actor) {
        if (!teamsAvailable()) return new Result("DISABLED", month.toString(), 0, 0, null);
        Map<Long, ExecutiveSummaryTeamService.Recipients> rc;
        try {
            rc = teamService.recipientsFor(List.of(teamId));
        } catch (RuntimeException e) {
            log.warn("Takım yönetici özeti elle gönderilemedi (takım {} / {}): {}", teamId, month, e.toString());
            return new Result(RECIPIENTS_UNAVAILABLE, month.toString(), 0, 0, null);
        }
        ExecutiveSummaryTeamService.Recipients r = rc.get(teamId);
        if (r == null) return new Result("TEAM_INACTIVE", month.toString(), 0, 0, null);
        return deliverTeam(teamId, teamService.teamName(teamId), month, "MANUAL", actor == null ? "admin" : actor, true,
                r, summaryService.newRunShared());
    }

    /**
     * Gönderimi açık takımların özetleri. {@code catchUpOnly}: yalnız kaydı olmayan ya da yeniden denenebilir durumdaki
     * takımlar (telafi). Takım başına hata günlüğe yazılır, sıradaki takım sürer.
     */
    void runTeams(YearMonth month, String trigger, boolean catchUpOnly) {
        if (!teamsAvailable()) return;
        List<Long> ids = teamService.enabledTeamIds();
        if (ids.isEmpty()) return;
        Map<Long, ExecutiveSummaryTeamService.Recipients> recipients;
        try {
            recipients = teamService.recipientsFor(ids);
        } catch (RuntimeException e) {
            // Kayıt açılmadı → telafi (saatlik, 72 sa) yeniden dener; varsayılan / eksik alıcıyla gönderilmez.
            log.warn("Takım yönetici özetleri {} ({}) bu turda gönderilmedi — alıcılar okunamadı, telafi yeniden deneyecek: {}",
                    month, trigger, e.toString());
            trace(teamsTraceSlot(), "—", null, null,
                    clip("SKIPPED: takım alıcıları okunamadı — telafi yeniden deneyecek (" + ids.size() + " takım)", 250), TRIGGER);
            return;
        }
        Map<String, Object> shared = summaryService.newRunShared();
        Map<Long, String> names;
        try {
            names = summaryService.teamNames();
        } catch (RuntimeException e) {
            names = Map.of();   // yalnız etiket — takımın özeti hesaplanamazsa kendi kaydı FAILED olur, telafi dener
        }
        int sent = 0, skipped = 0, failed = 0;
        for (Long id : ids) {
            ExecutiveSummaryTeamService.Recipients rc = recipients.get(id);
            if (rc == null) { skipped++; continue; }            // silinmiş ya da pasif takım
            try {
                if (catchUpOnly) {
                    ExecutiveSummaryTeamReport row = teamReportRepo.findByTeamIdAndReportYearAndReportMonth(id,
                            month.getYear(), month.getMonthValue()).orElse(null);
                    if (row != null && ExecutiveReportRow.SENDING.equals(row.getStatus())) {
                        // Yarıda kalan takım talebi (R2a, MP-42): izlere göre kapatılır; hiçbir dilim gitmediyse yeniden gönderilir
                        final Long teamId = id;
                        final String teamName = names.get(id);
                        Result r = recoverStaleSending(teamSlot(id, teamName), row, month,
                                () -> deliverTeam(teamId, teamName, month, trigger, "system", false, rc, shared));
                        if (ExecutiveReportRow.SENT.equals(r.status()) || ExecutiveReportRow.PARTIAL.equals(r.status())) sent++;
                        else skipped++;
                        continue;
                    }
                    if (row != null && (!RETRYABLE.contains(row.getStatus()) || attempts(row) >= MAX_ATTEMPTS)) {
                        skipped++;
                        continue;
                    }
                }
                Result r = deliverTeam(id, names.get(id), month, trigger, "system", false, rc, shared);
                if (ExecutiveReportRow.SENT.equals(r.status()) || ExecutiveReportRow.PARTIAL.equals(r.status())) sent++;
                else skipped++;
            } catch (Exception e) {
                failed++;
                log.warn("Takım yönetici özeti gönderilemedi (takım {} / {}): {}", id, month, e.toString(), e);
            }
        }
        log.info("Takım yönetici özetleri {} ({}): {} takım — {} gönderildi, {} atlandı, {} hata", month, trigger,
                ids.size(), sent, skipped, failed);
    }

    /** Seçilebilir pencereden (24 ay) eski takım kayıtlarını siler — tablo takım × 25 aydan fazla büyümez. */
    void pruneTeamReports() {
        if (noteService != null) {
            int nn = noteService.pruneOlderThan(summaryService.currentMonth().minusMonths(ExecutiveSummaryService.MAX_MONTHS_BACK));
            if (nn > 0) log.info("Yönetici özeti: {} eski ay notu silindi", nn);
        }
        if (teamReportRepo == null) return;
        try {
            YearMonth cutoff = summaryService.currentMonth().minusMonths(ExecutiveSummaryService.MAX_MONTHS_BACK);
            int n = teamReportRepo.deleteOlderThan(cutoff.getYear() * 12 + cutoff.getMonthValue());
            if (n > 0) log.info("Takım yönetici özeti: {} eski kayıt silindi (< {})", n, cutoff);
        } catch (Exception e) {
            log.warn("Takım yönetici özeti eski kayıtları silinemedi: {}", e.toString());
        }
    }

    /** Bu ayın planlı ilk tetiği (cron ayın başından itibaren). Geçersiz cron → varsayılan. */
    static Instant plannedFireThisMonth(YearMonth cur, String cron) {
        ZonedDateTime start = cur.atDay(1).atStartOfDay(ExecutiveSummaryContext.IST).minusSeconds(1);
        ZonedDateTime next;
        try {
            next = CronExpression.parse(cron).next(start);
        } catch (Exception e) {
            next = CronExpression.parse(ExecutiveSummarySettings.DEFAULT_CRON).next(start);
        }
        if (next == null || !YearMonth.from(next).equals(cur)) return null;
        return next.toInstant();
    }

    private static int attempts(ExecutiveReportRow r) {
        return r.getAttempts() == null ? 0 : r.getAttempts();
    }

    /**
     * Kurum ayı kaydı TALEP edilir (tam bir kez), sonra özet + PDF + BCC dilimleri.
     *
     * <p>Alıcı listesi TALEPTEN ÖNCE okunur (inceleme 4, 2026-10-12 — eskiden yalnız elle gönderimde): global yönetici
     * listesi okunamazsa zamanlanmış / telafi gönderimi de ayı talep ETMEZ — deneme hakkı yanmaz, kayıt FAILED'e dönmez,
     * saatlik telafi yeniden dener; iz satırı yazılır. Okunan liste gönderimde kullanılır (ikinci okuma yok).
     */
    Result deliver(YearMonth month, String trigger, String actor, boolean force) {
        // Ay zaten gönderilmiş / gönderiliyorsa (zamanlanmış yeniden tetik) alıcı okunmaz — talep edilemeyecek ay için
        // yanıltıcı "okunamadı" izi yazılmasın (inceleme 5). Sonuç satırın kendisinden döner, talep DENENMEZ (inceleme 6:
        // arada elle gönderim satırı FAILED yaparsa talep edip özeti hesaplayıp alıcısız "yarıda kesildi" yazabiliyordu)
        ExecutiveReportRow settledRow = force ? null : orgSlot.find(month);
        if (settled(settledRow)) {
            String cs = settledRow.getStatus();
            String st = unclaimableStatus(cs);
            log.info("Aylık yönetici özeti {} ({}) — {} ({}), gönderim yapılmadı", month, orgSlot.label(), st, cs);
            return new Result(st, month.toString(), 0, 0, cs);
        }
        Recipients pre = recipients();
        if (!pre.complete()) {
            // İz ay başına pod'da BİR KEZ (saatlik telafi 72 satır yazmasın); günlük her denemede
            if (recipientsTraced.add(month)) {
                trace(orgSlot, "—", null, null, "SKIPPED: global yöneticiler okunamadı — gönderilmedi", TRIGGER);
            }
            log.warn("Aylık yönetici özeti {} (kurum, {}): global yöneticiler okunamadı — talep edilmedi, telafi yeniden dener",
                    month, trigger);
            return new Result(RECIPIENTS_UNAVAILABLE, month.toString(), 0, 0, null);
        }
        recipientsTraced.remove(month);
        return deliverTo(orgSlot, month, trigger, actor, force, () -> summaryService.compute(month),
                () -> new Audience(pre.emails(), pre.droppedInactive()),
                ExecutiveSummarySettings.RECIPIENTS_KEY + " ve global yönetici seçeneği");
    }

    /** Alıcı okunamadı izi yazılmış aylar (pod başına; ay başına tek iz). */
    private final Set<YearMonth> recipientsTraced = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Ay kaydı talep edilemeyecek durumda mı: gönderildi, kısmen gönderildi ya da gönderiliyor. */
    private static boolean settled(ExecutiveReportRow row) {
        if (row == null) return false;
        String s = row.getStatus();
        return ExecutiveReportRow.SENT.equals(s) || ExecutiveReportRow.PARTIAL.equals(s) || ExecutiveReportRow.SENDING.equals(s)
                || ExecutiveReportRow.AWAITING_REVIEW.equals(s);
    }

    /** Talep edilemeyen ayın sonuç kodu: gönderiliyor → IN_PROGRESS, gözden geçirme bekliyor → AWAITING_REVIEW. */
    private static String unclaimableStatus(String cs) {
        if (cs == null || ExecutiveReportRow.SENDING.equals(cs)) return "IN_PROGRESS";
        if (ExecutiveReportRow.AWAITING_REVIEW.equals(cs)) return ExecutiveReportRow.AWAITING_REVIEW;
        if (ExecutiveReportRow.SENT.equals(cs) || ExecutiveReportRow.PARTIAL.equals(cs)) return "ALREADY_SENT";
        return "NOT_CLAIMED";
    }

    /** Takım ayı kaydı TALEP edilir, sonra takım özeti + PDF + BCC dilimleri (takımın alıcılarına). */
    Result deliverTeam(Long teamId, String teamName, YearMonth month, String trigger, String actor, boolean force,
                       ExecutiveSummaryTeamService.Recipients rc, Map<String, Object> shared) {
        return deliverTo(teamSlot(teamId, teamName), month, trigger, actor, force,
                () -> summaryService.compute(month, teamId, shared),
                () -> new Audience(rc.emails(), rc.droppedInactive()), "takım alıcı ayarı");
    }

    private Result deliverTo(Slot slot, YearMonth month, String trigger, String actor, boolean force,
                             Supplier<ExecutiveSummary> computer, Supplier<Audience> audience, String recipientsHint) {
        ExecutiveReportRow row = claim(slot, month, trigger, actor, force);
        if (row == null) {
            ExecutiveReportRow cur = slot.find(month);
            // SENDING / yarış → IN_PROGRESS; gönderilmiş → ALREADY_SENT; deneme tavanı dolmuş ya da başka pod yeniden talep
            // etmiş (koşullu UPDATE 0 satır) → NOT_CLAIMED.
            String cs = cur == null ? null : cur.getStatus();
            String st = unclaimableStatus(cs);
            log.info("Aylık yönetici özeti {} ({}) — {} ({}), gönderim yapılmadı", month, slot.label(), st,
                    cur == null ? "-" : cur.getStatus());
            return new Result(st, month.toString(), 0, 0, cur == null ? null : cur.getStatus());
        }
        ExecutiveSummary summary;
        try {
            summary = computer.get();
        } catch (Exception e) {
            log.error("Aylık yönetici özeti {} ({}) hesaplanamadı: {}", month, slot.label(), e.toString(), e);
            trace(slot, "—", null, null, "FAILED: özet hesaplanamadı (" + e.getClass().getSimpleName() + ")", TRIGGER);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, "Özet hesaplanamadı: " + e.getClass().getSimpleName(), null, null);
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, "summary");
        }
        List<String> broken = failedSections(summary);
        if (!force && !broken.isEmpty() && attempts(row) < MAX_ATTEMPTS && !lastCatchUpChance(month)) {
            // Zamanlanmış / telafi (2026-10-12): hesaplanamayan bölümle gönderilen ay o yarım görüntüyle KAPANIRDI. Kayıt
            // FAILED olur, telafi bir saat sonra yeniden dener; SON denemede elde olanla gönderilir (rapor hiç gitmemekten
            // iyidir — hatalı bölüm postada ve sayfada "hesaplanamadı" diye görünür). Elle gönderim her zaman gönderir.
            String why = "Bölüm hesaplanamadı (" + String.join(", ", broken) + ") — telafi yeniden deneyecek";
            log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why);
            trace(slot, "—", null, null, clip("SKIPPED: " + why, 250), TRIGGER);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, why, null, null);
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, why);
        }
        Audience rc;
        try {
            rc = audience.get();
        } catch (RuntimeException e) {
            String why = "Alıcılar okunamadı: " + e.getClass().getSimpleName();
            log.error("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why, e);
            trace(slot, "—", null, null, clip("FAILED: " + why, 250), TRIGGER);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, why, null, summary);
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, why);
        }
        String subject = ExecutiveSummaryMail.subject(summary);
        if (rc.isEmpty()) {
            String why = "SKIPPED: alıcı yok" + (rc.droppedInactive() > 0 ? " (" + rc.droppedInactive() + " pasif kullanıcı adresi düştü)" : "");
            trace(slot, "—", subject, null, why, TRIGGER);
            finish(slot, row, ExecutiveReportRow.NO_RECIPIENT, 0, 0, why, subject, summary);
            log.warn("Aylık yönetici özeti {} ({}): alıcı yok ({}) — gönderilmedi", month, slot.label(), recipientsHint);
            return new Result(ExecutiveReportRow.NO_RECIPIENT, month.toString(), 0, 0, why);
        }
        if (!force && row.getReviewState() == null && reviewOn(slot)) {
            return holdForReview(slot, row, month, summary, subject);
        }
        return sendClaimed(slot, row, month, trigger, withCurrentNote(slot, month, summary), rc);
    }

    /** Gözden geçirme açık mı (okunamazsa kapalı — WARN). */
    private boolean reviewOn(Slot slot) {
        try {
            return slot.reviewEnabled();
        } catch (RuntimeException e) {
            log.warn("Aylık yönetici özeti ({}): gözden geçirme ayarı okunamadı — gönderim beklemeden sürüyor: {}", slot.label(),
                    e.toString());
            return false;
        }
    }

    /** Ayın notu özete eklenir (not servisi yoksa / not boşsa özet değişmez). */
    ExecutiveSummary withCurrentNote(Slot slot, YearMonth month, ExecutiveSummary summary) {
        if (noteService == null || summary == null) return summary;
        ExecutiveSummary.Note n = noteService.noteFor(slot.teamId(), month);
        return n == null ? summary.withNote(null) : summary.withNote(n);
    }

    /** Talep edilmiş ayın postası + PDF + BCC dilimleri ve koşullu bitirme (talep / gözden geçirme sonrası ortak yol). */
    private Result sendClaimed(Slot slot, ExecutiveReportRow row, YearMonth month, String trigger, ExecutiveSummary summary,
                               Audience rc) {
        Map<String, Integer> statuses = new LinkedHashMap<>();
        int chunks = 0;
        int recipientCount = 0;
        try {
        String subject = ExecutiveSummaryMail.subject(summary);
        byte[] pdf = ExecutiveSummaryPdfWriter.render(summary);
        String fileName = ExecutiveSummaryPdfWriter.fileName(summary);
        MailDoc.Mail mail = ExecutiveSummaryMail.build(summary, baseUrl(), ExecFormat.stamp(summaryService.now()),
                pdf.length > 0 ? fileName : null);
        List<EmailNotificationService.MailAttachment> attachments = pdf.length > 0
                ? List.of(new EmailNotificationService.MailAttachment(fileName, pdf, "application/pdf")) : List.of();

        List<String> to = rc.emails();
        recipientCount = to.size();
        int planned = (to.size() + BCC_CHUNK - 1) / BCC_CHUNK;
        String notStarted = markSendStarted(slot, row, to.size(), planned);
        if (notStarted != null) {
            // İşaret yazılmadan HİÇBİR dilim gitmez (R2a inceleme REP-1): yarıda kalan kayıtta "işaret yok" = posta gitmedi.
            trace(slot, "—", subject, null, clip(notStarted, 250), TRIGGER);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, clip(notStarted, 500), subject, summary);
            log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), notStarted);
            return new Result(notStarted.startsWith("SKIPPED") ? "NOT_CLAIMED" : ExecutiveReportRow.FAILED, month.toString(),
                    0, 0, notStarted);
        }
        for (int i = 0; i < to.size(); i += BCC_CHUNK) {
            List<String> chunk = to.subList(i, Math.min(to.size(), i + BCC_CHUNK));
            chunks++;
            String st;
            try {
                st = emailService.sendHtmlBccWithAttachments(chunk.toArray(new String[0]), subject, mail.html(),
                        mail.text(), attachments);
            } catch (Exception e) {
                st = "FAILED: " + e.getClass().getSimpleName();
            }
            trace(slot, "BCC×" + chunk.size() + ": " + String.join(", ", chunk), subject, chunks == 1 ? mail.html() : null, st, TRIGGER);
            statuses.merge(statusKey(st), chunk.size(), Integer::sum);
        }
        String detail = detail(statuses) + (pdf.length > 0 ? "" : " · PDF eki üretilemedi");
        String finalStatus = finalStatus(statuses);
        finish(slot, row, finalStatus, to.size(), chunks, detail, subject, summary);
        log.info("Aylık yönetici özeti {} ({} / {}): {} alıcı, {} dilim → {}", month, slot.label(), trigger, to.size(), chunks, detail);
        return new Result(finalStatus, month.toString(), to.size(), chunks, detail);
        } catch (RuntimeException e) {
            // Talep edilmiş kayıt SENDING'de KALMAZ (2026-10-12): kalırsa telafi atlar, "Şimdi gönder" sonsuza dek "sürüyor" der.
            // Gitmiş dilim varsa PARTIAL (yeniden gönderim elle), hiç gitmediyse FAILED (telafi yeniden dener).
            String st = statuses.isEmpty() ? ExecutiveReportRow.FAILED : finalStatus(statuses);
            if (ExecutiveReportRow.SENT.equals(st)) st = ExecutiveReportRow.PARTIAL;
            String why = "Gönderim yarıda kesildi: " + e.getClass().getSimpleName() + (statuses.isEmpty() ? "" : " · " + detail(statuses));
            log.error("Aylık yönetici özeti {} ({}) gönderimi yarıda kesildi: {}", month, slot.label(), e.toString(), e);
            trace(slot, "—", null, null, clip("FAILED: " + why, 250), TRIGGER);
            finish(slot, row, st, recipientCount, chunks, why, null, summary);
            return new Result(st, month.toString(), recipientCount, chunks, why);
        }
    }

    // ── Gönderim öncesi gözden geçirme (R2, 2026-12-10) ─────────────────────────────────────────────────────────────

    /**
     * Talep edilmiş ayı göndermek yerine AWAITING_REVIEW'a çeker (koşullu — yalnız bu talep), hesaplanan özeti saklar ve
     * kapsamın yapılandırıcılarına "hazır, gözden geçir" postası gönderir. Onay ({@link #approve}) ya da
     * {@value #REVIEW_AUTO_SEND_DAYS} gün sonra kendiliğinden gönderim ({@link #releaseDueReviews}) aynı talep yolundan gider.
     */
    private Result holdForReview(Slot slot, ExecutiveReportRow row, YearMonth month, ExecutiveSummary summary, String subject) {
        String startedAt = UTC_ISO.format(summaryService.now());
        String detail = "Gözden geçirme bekliyor — " + REVIEW_AUTO_SEND_DAYS + " gün içinde onaylanmazsa kendiliğinden gönderilir";
        int n;
        try {
            n = slot.finishAwaitingReview(row, row.getClaimedAt(), detail, clip(subject, 300), summary.status(),
                    ExecutiveSummaryService.toJson(summary), startedAt);
        } catch (RuntimeException e) {
            // Bekleme durumu yazılamadı: ay gönderilmeden FAILED olur, telafi yeniden dener (gözden geçirme yine istenir)
            String why = "Gözden geçirme durumu yazılamadı: " + e.getClass().getSimpleName();
            log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, why, subject, null);
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, why);
        }
        if (n != 1) return new Result("NOT_CLAIMED", month.toString(), 0, 0, null);
        trace(slot, "—", subject, null, clip("SKIPPED: " + detail, 250), TRIGGER);
        notifyReviewers(slot, month, summary, startedAt);
        log.info("Aylık yönetici özeti {} ({}): gözden geçirme bekliyor", month, slot.label());
        return new Result(ExecutiveReportRow.AWAITING_REVIEW, month.toString(), 0, 0, detail);
    }

    /** Gözden geçirmenin kendiliğinden gönderim anı (bekleme başlangıcı + {@value #REVIEW_AUTO_SEND_DAYS} gün). Okunamazsa null. */
    public static Instant reviewAutoSendAt(ExecutiveReportRow row) {
        if (row == null || row.getSentAt() == null || row.getSentAt().isBlank()) return null;
        try {
            String at = row.getSentAt();
            return java.time.LocalDateTime.parse(at.length() > 19 ? at.substring(0, 19) : at).toInstant(java.time.ZoneOffset.UTC)
                    .plus(Duration.ofDays(REVIEW_AUTO_SEND_DAYS));
        } catch (Exception e) {
            return null;
        }
    }

    /** "Hazır, gözden geçir" postası — kapsamın yapılandırıcılarına (BCC). Her karar bir iz satırı bırakır. */
    private void notifyReviewers(Slot slot, YearMonth month, ExecutiveSummary summary, String startedAt) {
        try {
            List<String> to = reviewers(slot);
            Instant auto = Instant.parse(startedAt.endsWith("Z") ? startedAt : startedAt + "Z").plus(Duration.ofDays(REVIEW_AUTO_SEND_DAYS));
            MailDoc.Mail mail = com.sitemonitor.service.mail.ExecutiveSummaryReviewMail.build(summary, baseUrl(),
                    ExecFormat.stamp(auto), REVIEW_AUTO_SEND_DAYS);
            String subj = com.sitemonitor.service.mail.ExecutiveSummaryReviewMail.subject(summary);
            if (to.isEmpty()) {
                trace(slot, "—", subj, null, "SKIPPED: gözden geçirecek kimse yok (adresli yapılandırıcı yok)",
                        TRIGGER_REVIEW);
                return;
            }
            String st;
            try {
                st = emailService.sendHtmlBccWithAttachments(to.toArray(new String[0]), subj, mail.html(), mail.text(),
                        List.of());
            } catch (Exception e) {
                st = "FAILED: " + e.getClass().getSimpleName();
            }
            trace(slot, "BCC×" + to.size() + ": " + String.join(", ", to), subj, mail.html(), st, TRIGGER_REVIEW);
        } catch (RuntimeException e) {
            log.warn("Aylık yönetici özeti {} ({}): gözden geçirme postası hazırlanamadı: {}", month, slot.label(), e.toString());
            trace(slot, "—", null, null, clip("FAILED: gözden geçirme postası hazırlanamadı (" + e.getClass().getSimpleName() + ")", 250),
                    TRIGGER_REVIEW);
        }
    }

    /** Gözden geçirebilecekler: aktif global yöneticiler (+ takımda takımı yöneten müdürler); pasif-yalnız adresler düşer. */
    List<String> reviewers(Slot slot) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (AppUser u : userRepo.findByActiveTrueOrderByUsernameAsc()) {
                if (!Boolean.TRUE.equals(u.getActive()) || !Boolean.TRUE.equals(globalAdminOrNull(u))) continue;
                String e = u.getEmail() == null ? null : u.getEmail().trim();
                if (e != null && !e.isEmpty() && e.contains("@")) out.putIfAbsent(e.toLowerCase(Locale.ROOT), e);
            }
        } catch (RuntimeException ex) {
            // Okunamayan liste "kimse yok" değildir: çağıran "postası hazırlanamadı" izini yazar (3 gün kuralı yine işler)
            log.warn("Yönetici özeti: gözden geçirecek global yöneticiler okunamadı: {}", ex.toString());
            throw ex;
        }
        if (slot.teamId() != null && teamService != null) {
            for (String e : teamService.teamAdminEmails(slot.teamId())) out.putIfAbsent(e.toLowerCase(Locale.ROOT), e);
        }
        List<String> list = new ArrayList<>();
        for (String e : out.values()) if (!isInactiveOnly(e)) list.add(e);
        return list;
    }

    /**
     * "Onayla ve gönder" (kapı denetleyicide): ay AWAITING_REVIEW değilse {@value #NOT_AWAITING}. İki onay / onay +
     * kendiliğinden gönderim yarışında koşullu talebi kazanan gönderir.
     */
    public Result approve(Long teamId, YearMonth month, String actor) {
        Slot slot = teamId == null ? orgSlot : teamsAvailable() ? teamSlot(teamId, teamService.teamName(teamId)) : null;
        if (slot == null) return new Result("DISABLED", month.toString(), 0, 0, null);
        ExecutiveReportRow row = slot.find(month);
        if (row == null || !ExecutiveReportRow.AWAITING_REVIEW.equals(row.getStatus())) {
            return new Result(NOT_AWAITING, month.toString(), 0, 0, row == null ? null : row.getStatus());
        }
        return sendReviewed(slot, row, month, "REVIEW_APPROVED", actor == null ? "admin" : actor, REVIEW_APPROVED);
    }

    /**
     * Süresi dolan gözden geçirmeleri gönderir (saatlik telafi turunda, küme başına bir kez). Kapsam arada kapatıldıysa ay
     * gönderilmeden SKIPPED_DISABLED olur. Dönen: işlenen satır sayısı.
     */
    public int releaseDueReviews() {
        Instant now = summaryService.now();
        int done = 0;
        try {
            for (ExecutiveSummaryReport row : reportRepo.findByStatusIn(List.of(ExecutiveReportRow.AWAITING_REVIEW))) {
                Instant due = reviewAutoSendAt(row);
                if (due == null || due.isAfter(now)) continue;
                YearMonth m = YearMonth.of(row.getReportYear(), row.getReportMonth());
                if (!settings.enabled()) { closeDisabledReview(orgSlot, row, m); done++; continue; }
                sendReviewed(orgSlot, row, m, "REVIEW_AUTO", "system", REVIEW_AUTO);
                done++;
            }
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: süresi dolan gözden geçirmeler okunamadı (kurum): {}", e.toString());
        }
        if (!teamsAvailable()) return done;
        try {
            List<ExecutiveSummaryTeamReport> rows = teamReportRepo.findByStatusIn(List.of(ExecutiveReportRow.AWAITING_REVIEW));
            if (rows.isEmpty()) return done;
            Map<Long, String> names;
            try {
                names = summaryService.teamNames();
            } catch (RuntimeException e) {
                names = Map.of();
            }
            Set<Long> enabled = new java.util.HashSet<>(teamService.enabledTeamIds());
            for (ExecutiveSummaryTeamReport row : rows) {
                Instant due = reviewAutoSendAt(row);
                if (due == null || due.isAfter(now)) continue;
                YearMonth m = YearMonth.of(row.getReportYear(), row.getReportMonth());
                Slot slot = teamSlot(row.getTeamId(), names.get(row.getTeamId()));
                if (!enabled.contains(row.getTeamId())) { closeDisabledReview(slot, row, m); done++; continue; }
                sendReviewed(slot, row, m, "REVIEW_AUTO", "system", REVIEW_AUTO);
                done++;
            }
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: süresi dolan gözden geçirmeler okunamadı (takımlar): {}", e.toString());
        }
        return done;
    }

    /** Gözden geçirme beklerken kapatılan kapsam: ay gönderilmeden SKIPPED_DISABLED (koşullu talep + iz). */
    private void closeDisabledReview(Slot slot, ExecutiveReportRow row, YearMonth month) {
        String claimedAt = UTC_ISO.format(summaryService.now());
        if (slot.claimReview(row.getId(), row.getSentAt(), claimedAt, "REVIEW_AUTO", "system", REVIEW_AUTO) != 1) return;
        String why = "Gözden geçirme beklerken özet kapatıldı — gönderilmedi";
        finishRow(slot, row, claimedAt, ExecutiveReportRow.SKIPPED_DISABLED, 0, 0, why, row.getSubject(), null);
        trace(slot, "—", row.getSubject(), null, "SKIPPED: " + why, TRIGGER);
    }

    /**
     * Gözden geçirilmiş (onaylanmış / kendiliğinden bırakılmış) ayların kurtarma ve yeniden denemesi (prod kapısı
     * 2026-12-24). Bırakma çoğu kez telafi penceresinden ({@value #CATCH_UP_HOURS} sa) SONRA olur (bekleme
     * {@value #REVIEW_AUTO_SEND_DAYS} gün); pencereye bağlı telafi bu satırları hiç görmediği için FAILED kalan ay bir daha
     * denenmiyor, yarıda kalan SENDING hiç kapanmıyordu. Burada PENCEREDEN BAĞIMSIZ: yarıda kalan SENDING
     * {@link #recoverStaleSending} kurallarıyla kapatılır (hiç dilim gitmediyse saklı özetle yeniden gönderilir, sonuç
     * bilinmiyorsa yeniden gönderilmez), FAILED satır {@value #MAX_ATTEMPTS} denemeye kadar saklı özetle yeniden gönderilir
     * (deneme aralığı {@link #MIN_RECLAIM_SPACING}). Kapsamı kapatılmış ay gönderilmez; bırakmadan bu yana
     * {@value #CATCH_UP_HOURS} saatten eski satıra dokunulmaz (eski bir ay birden gönderilmesin). Dönen: işlenen satır.
     */
    int retryReviewed() {
        Instant now = summaryService.now();
        List<String> statuses = List.of(ExecutiveReportRow.SENDING, ExecutiveReportRow.FAILED);
        List<String> states = List.of(REVIEW_APPROVED, REVIEW_AUTO);
        int done = 0;
        try {
            if (settings.enabled()) {
                for (ExecutiveSummaryReport row : reportRepo.findByStatusInAndReviewStateIn(statuses, states)) {
                    if (retryReviewedRow(orgSlot, row, now)) done++;
                }
            }
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: gözden geçirilmiş aylar yeniden denenemedi (kurum): {}", e.toString());
        }
        if (!teamsAvailable()) return done;
        try {
            List<ExecutiveSummaryTeamReport> rows = teamReportRepo.findByStatusInAndReviewStateIn(statuses, states);
            if (rows.isEmpty()) return done;
            Map<Long, String> names;
            try {
                names = summaryService.teamNames();
            } catch (RuntimeException e) {
                names = Map.of();
            }
            Set<Long> enabled = new java.util.HashSet<>(teamService.enabledTeamIds());
            for (ExecutiveSummaryTeamReport row : rows) {
                if (!enabled.contains(row.getTeamId())) continue;   // kapsam kapalı — gönderilmez
                if (retryReviewedRow(teamSlot(row.getTeamId(), names.get(row.getTeamId())), row, now)) done++;
            }
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti: gözden geçirilmiş aylar yeniden denenemedi (takımlar): {}", e.toString());
        }
        return done;
    }

    /** Tek gözden geçirilmiş satır (sınıf belgesi {@link #retryReviewed}). İşlendiyse true. */
    private boolean retryReviewedRow(Slot slot, ExecutiveReportRow row, Instant now) {
        String state = row.getReviewState();
        if (!REVIEW_APPROVED.equals(state) && !REVIEW_AUTO.equals(state)) return false;
        if (!atWithin(row.getReviewedAt(), now, Duration.ofHours(CATCH_UP_HOURS))) return false;
        YearMonth month;
        try {
            month = YearMonth.of(row.getReportYear(), row.getReportMonth());
        } catch (RuntimeException e) {
            return false;
        }
        String trigger = row.getTriggerKind() != null && row.getTriggerKind().startsWith("REVIEW_")
                ? row.getTriggerKind() : "REVIEW_AUTO";
        if (ExecutiveReportRow.SENDING.equals(row.getStatus())) {
            if (!staleSending(row, now)) return false;   // hâlâ sürüyor
            recoverStaleSending(slot, row, month, () -> resendReviewed(slot, row, month, trigger));
            return true;
        }
        if (!ExecutiveReportRow.FAILED.equals(row.getStatus())) return false;
        if (attempts(row) >= MAX_ATTEMPTS || claimedWithin(row, now, MIN_RECLAIM_SPACING)) return false;
        resendReviewed(slot, row, month, trigger);
        return true;
    }

    /** FAILED gözden geçirilmiş satırı koşullu yeniden talep eder (deneme + 1) ve saklı özetle gönderir. */
    private Result resendReviewed(Slot slot, ExecutiveReportRow row, YearMonth month, String trigger) {
        int prev = attempts(row);
        if (prev >= MAX_ATTEMPTS) return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, "attempts");
        String claimedAt = UTC_ISO.format(summaryService.now());
        int n;
        try {
            if (row.getAttempts() == null) {
                row.setAttempts(0);
                slot.saveAndFlush(row);
            }
            n = slot.reclaim(row.getId(), ExecutiveReportRow.FAILED, prev, prev + 1, claimedAt, trigger, "system");
        } catch (RuntimeException e) {
            log.warn("Aylık yönetici özeti {} ({}): gözden geçirilmiş ay yeniden talep edilemedi: {}", month, slot.label(), e.toString());
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, "claim");
        }
        if (n != 1) return new Result("NOT_CLAIMED", month.toString(), 0, 0, null);
        row.setStatus(ExecutiveReportRow.SENDING);
        row.setAttempts(prev + 1);
        row.setClaimedAt(claimedAt);
        row.setTriggerKind(trigger);
        row.setActor("system");
        log.info("Aylık yönetici özeti {} ({}): gözden geçirilmiş ay yeniden deneniyor ({}/{})", month, slot.label(), prev + 1,
                MAX_ATTEMPTS);
        return sendStoredSummary(slot, row, month, trigger);
    }

    /** Gözden geçirilen ayı koşullu talep edip saklı özetle (+ güncel not) gönderir. */
    private Result sendReviewed(Slot slot, ExecutiveReportRow row, YearMonth month, String triggerKind, String actor,
                                String state) {
        String claimedAt = UTC_ISO.format(summaryService.now());
        int n;
        try {
            n = slot.claimReview(row.getId(), row.getSentAt(), claimedAt, triggerKind, actor, state);
        } catch (RuntimeException e) {
            log.warn("Aylık yönetici özeti {} ({}): gözden geçirme talebi yazılamadı: {}", month, slot.label(), e.toString());
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, "claim");
        }
        if (n != 1) return new Result("NOT_CLAIMED", month.toString(), 0, 0, null);
        row.setStatus(ExecutiveReportRow.SENDING);
        row.setClaimedAt(claimedAt);
        row.setTriggerKind(triggerKind);
        row.setActor(actor);
        if (REVIEW_AUTO.equals(state) && auditService != null) {
            try {
                auditService.recordSystemEvent("EXECUTIVE_SUMMARY_REVIEW_AUTO", "executive-summary", month.toString(),
                        slot.label());
            } catch (RuntimeException ignored) { /* denetim gönderimi durdurmaz */ }
        }
        return sendStoredSummary(slot, row, month, triggerKind);
    }

    /**
     * Talep edilmiş (SENDING) gözden geçirilmiş ayı saklı özetle (+ güncel not) kapsamın GÜNCEL alıcılarına gönderir — onay /
     * kendiliğinden bırakma ve yeniden deneme ({@link #retryReviewed}) ortak yolu.
     */
    private Result sendStoredSummary(Slot slot, ExecutiveReportRow row, YearMonth month, String triggerKind) {
        ExecutiveSummary summary = ExecutiveSummaryService.fromJson(row.getSummaryJson());
        if (summary == null) {
            try {
                summary = slot.teamId() == null ? summaryService.compute(month) : summaryService.compute(month, slot.teamId(), null);
            } catch (RuntimeException e) {
                String why = "Özet hesaplanamadı: " + e.getClass().getSimpleName();
                trace(slot, "—", null, null, clip("FAILED: " + why, 250), TRIGGER);
                finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, why, null, null);
                return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, why);
            }
        }
        Audience rc;
        try {
            rc = audienceOf(slot);
        } catch (RuntimeException e) {
            rc = null;
        }
        if (rc == null) {
            String why = "Alıcılar okunamadı — gönderilmedi; telafi ya da elle gönderim yeniden dener";
            trace(slot, "—", null, null, clip("FAILED: " + why, 250), TRIGGER);
            finish(slot, row, ExecutiveReportRow.FAILED, 0, 0, why, null, summary);
            return new Result(RECIPIENTS_UNAVAILABLE, month.toString(), 0, 0, why);
        }
        String subject = ExecutiveSummaryMail.subject(summary);
        if (rc.isEmpty()) {
            String why = "SKIPPED: alıcı yok";
            trace(slot, "—", subject, null, why, TRIGGER);
            finish(slot, row, ExecutiveReportRow.NO_RECIPIENT, 0, 0, why, subject, summary);
            return new Result(ExecutiveReportRow.NO_RECIPIENT, month.toString(), 0, 0, why);
        }
        return sendClaimed(slot, row, month, triggerKind, withCurrentNote(slot, month, summary), rc);
    }

    /** Kapsamın güncel alıcıları (gözden geçirme sonrası gönderim). Okunamazsa / eksikse null. */
    private Audience audienceOf(Slot slot) {
        if (slot.teamId() == null) {
            Recipients r = recipients();
            return r.complete() ? new Audience(r.emails(), r.droppedInactive()) : null;
        }
        if (!teamsAvailable()) return null;
        ExecutiveSummaryTeamService.Recipients r = teamService.recipientsFor(List.of(slot.teamId())).get(slot.teamId());
        return r == null ? null : new Audience(r.emails(), r.droppedInactive());
    }

    /** Ekran için ayın gözden geçirme durumu (kayıt yoksa / okunamazsa null). */
    public Map<String, Object> reviewInfo(Long teamId, YearMonth month) {
        try {
            Slot slot = teamId == null ? orgSlot : teamsAvailable() ? teamSlot(teamId, null) : null;
            if (slot == null) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", reviewOn(slot));
            ExecutiveReportRow row = slot.find(month);
            m.put("status", row == null ? null : row.getStatus());
            m.put("state", row == null ? null : row.getReviewState());
            m.put("reviewed_by", row == null ? null : row.getReviewedBy());
            m.put("reviewed_at", row == null ? null : row.getReviewedAt());
            boolean awaiting = row != null && ExecutiveReportRow.AWAITING_REVIEW.equals(row.getStatus());
            m.put("awaiting", awaiting);
            Instant due = awaiting ? reviewAutoSendAt(row) : null;
            m.put("auto_send_at", due == null ? null : UTC_ISO.format(due) + "Z");
            m.put("auto_send_days", REVIEW_AUTO_SEND_DAYS);
            return m;
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti gözden geçirme durumu okunamadı: {}", e.toString());
            return null;
        }
    }

    /**
     * Telafinin SON şansı mı (2026-10-12): bir saat sonraki tur {@link #CATCH_UP_HOURS} penceresinin dışına düşecekse hatalı
     * bölümle de gönderilir — yoksa geç başlayan bir ay (ör. özet pencere içinde geç açıldı) hiç gitmezdi.
     */
    boolean lastCatchUpChance(YearMonth month) {
        try {
            Instant planned = plannedFireThisMonth(month.plusMonths(1), settings.cron());
            if (planned == null) return false;
            return Duration.between(planned, summaryService.now()).toHours() >= CATCH_UP_HOURS - 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** Takım döngüsü düzeyindeki iz (tek takıma bağlanamayan karar). */
    private Slot teamsTraceSlot() {
        return new Slot() {
            @Override public String label() { return "takımlar"; }
            @Override public String traceName() { return "Yönetici Özeti · takımlar"; }
            @Override public ExecutiveReportRow find(YearMonth m) { return null; }
            @Override public ExecutiveReportRow newRow(YearMonth m) { throw new UnsupportedOperationException(); }
            @Override public ExecutiveReportRow saveAndFlush(ExecutiveReportRow r) { throw new UnsupportedOperationException(); }
            @Override public void save(ExecutiveReportRow r) { throw new UnsupportedOperationException(); }
            @Override public int reclaim(Long id, String st, Integer exp, Integer next, String at, String trig, String actor) {
                throw new UnsupportedOperationException();
            }
            @Override public int finishIfClaimed(ExecutiveReportRow r, String claimedAt) { throw new UnsupportedOperationException(); }
            @Override public int markSendStarted(ExecutiveReportRow r, String claimedAt, int recipients, int chunks) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /** Hesaplanamayan bölümlerin anahtarları (sırasıyla). */
    static List<String> failedSections(ExecutiveSummary summary) {
        List<String> out = new ArrayList<>();
        if (summary == null || summary.sections() == null) return out;
        for (SectionResult s : summary.sections()) {
            if (s != null && SectionResult.ERROR.equals(s.status())
                    && !ExecutiveSummaryService.OPTIONAL_SECTION_KEYS.contains(s.key())) out.add(s.key());
        }
        return out;
    }

    static String statusKey(String st) {
        if (st == null || st.startsWith("FAILED")) return "FAILED";
        if (st.startsWith("QUEUED_RETRY")) return "QUEUED_RETRY";
        if (st.startsWith("SKIPPED_DISABLED")) return "SKIPPED_DISABLED";
        if (st.startsWith("SKIPPED")) return "SKIPPED";
        return "SENT";
    }

    /** Dilim sonuçlarından kayıt durumu: hepsi gitti → SENT; hiçbiri → FAILED / SKIPPED_MAIL_OFF; karışık → PARTIAL. */
    static String finalStatus(Map<String, Integer> statuses) {
        int ok = statuses.getOrDefault("SENT", 0) + statuses.getOrDefault("QUEUED_RETRY", 0);
        int total = statuses.values().stream().mapToInt(Integer::intValue).sum();
        if (total == 0) return ExecutiveReportRow.FAILED;
        if (ok == total) return ExecutiveReportRow.SENT;
        if (ok > 0) return ExecutiveReportRow.PARTIAL;
        if (statuses.getOrDefault("SKIPPED_DISABLED", 0) == total) return ExecutiveReportRow.SKIPPED_MAIL_OFF;
        return ExecutiveReportRow.FAILED;
    }

    private static String detail(Map<String, Integer> statuses) {
        StringBuilder sb = new StringBuilder();
        statuses.forEach((k, v) -> sb.append(sb.length() == 0 ? "" : ", ").append(k).append(" ×").append(v));
        return sb.toString();
    }

    /** Kurum ayı kaydını talep eder (eski imza — testler). */
    ExecutiveSummaryReport claim(YearMonth month, String trigger, String actor, boolean force) {
        return (ExecutiveSummaryReport) claim(orgSlot, month, trigger, actor, force);
    }

    /**
     * Ay kaydını talep eder: yoksa INSERT (UNIQUE — yarışı kaybeden düşer), varsa koşullu UPDATE. Zamanlanmış yol yalnız
     * yeniden denenebilir durumları alır; elle yol SENDING dışında her durumu alır. Talep edilemezse null.
     */
    ExecutiveReportRow claim(Slot slot, YearMonth month, String trigger, String actor, boolean force) {
        String now = UTC_ISO.format(summaryService.now());
        ExecutiveReportRow row = slot.find(month);
        if (row == null) {
            ExecutiveReportRow r = slot.newRow(month);
            r.setStatus(ExecutiveReportRow.SENDING);
            r.setAttempts(1);
            r.setTriggerKind(trigger);
            r.setActor(actor);
            r.setClaimedAt(now);
            r.setCreatedAt(now);
            try {
                return slot.saveAndFlush(r);
            } catch (DataIntegrityViolationException e) {
                log.info("Aylık yönetici özeti {} ({}): kayıt başka pod tarafından talep edildi", month, slot.label());
                return null;
            }
        }
        String status = row.getStatus();
        // SENDING kaydı yalnız ELLE gönderimle ve talep anı STALE_SENDING'den eskiyse devralınır (pod çöktü / yarıda kaldı);
        // zamanlanmış / telafi yolu SENDING'e hiç dokunmaz (çift gönderim riski) — 2026-10-12.
        if (ExecutiveReportRow.SENDING.equals(status) && !(force && staleSending(row, summaryService.now()))) return null;
        if (!force && (!RETRYABLE.contains(status) || attempts(row) >= MAX_ATTEMPTS)) return null;
        // Deneme aralığı (R2a, MP-42): son talepten MIN_RECLAIM_SPACING geçmeden zamanlanmış / telafi yolu yeniden talep etmez
        if (!force && claimedWithin(row, summaryService.now(), MIN_RECLAIM_SPACING)) return null;
        int prevAttempts = attempts(row);
        if (row.getAttempts() == null) {
            // Eski/boş deneme sayısı: koşullu UPDATE'in eşitliği null'da çalışmaz → önce sıfırla.
            row.setAttempts(0);
            slot.saveAndFlush(row);
        }
        int n = slot.reclaim(row.getId(), status, prevAttempts, prevAttempts + 1, now, trigger, actor);
        if (n != 1) return null;
        row.setStatus(ExecutiveReportRow.SENDING);
        row.setAttempts(prevAttempts + 1);
        row.setClaimedAt(now);
        row.setTriggerKind(trigger);
        row.setActor(actor);
        return row;
    }

    /** Elle devralma eşiği: bu süreden eski SENDING talebi yarıda kalmış sayılır. */
    static final Duration STALE_SENDING = Duration.ofHours(1);

    /** Zamanlanmış / telafi yolunun aynı kaydı yeniden talep etmesi için en az aralık (R2a, MP-42). */
    static final Duration MIN_RECLAIM_SPACING = Duration.ofMinutes(30);

    /** Koşullu bitirme yazımının deneme sayısı (R2a, MP-42). */
    static final int FINISH_TRIES = 3;

    /** Talep anı {@code window}'dan yeni mi (talep anı yoksa / okunamazsa hayır). */
    static boolean claimedWithin(ExecutiveReportRow row, Instant now, Duration window) {
        return atWithin(row.getClaimedAt(), now, window);
    }

    /** UTC {@code yyyy-MM-ddTHH:mm:ss} anı {@code window}'dan yeni mi (yoksa / okunamazsa hayır). */
    static boolean atWithin(String at, Instant now, Duration window) {
        if (at == null || at.isBlank()) return false;
        try {
            Instant claimed = java.time.LocalDateTime.parse(at.length() > 19 ? at.substring(0, 19) : at).toInstant(java.time.ZoneOffset.UTC);
            return Duration.between(claimed, now).compareTo(window) < 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * "Gönderim başladı" işaretini yazar (R2a inceleme REP-1). Başarı → {@code null}; değilse iz / kayıt durumu metni (bu
     * çağıran HİÇBİR dilim göndermez): talep başkasına geçti ({@code SKIPPED: …}) ya da işaret {@value #FINISH_TRIES}
     * denemede yazılamadı ({@code FAILED: …}).
     */
    private String markSendStarted(Slot slot, ExecutiveReportRow row, int recipients, int chunks) {
        String claimedAt = row.getClaimedAt();
        Exception last = null;
        for (int i = 1; i <= FINISH_TRIES; i++) {
            try {
                int n = slot.markSendStarted(row, claimedAt, recipients, chunks);
                return n == 1 ? null : "SKIPPED: talep başka bir gönderime geçmiş — bu pod göndermedi";
            } catch (Exception e) {
                last = e;
                log.warn("Aylık yönetici özeti ({}): gönderim işareti yazılamadı (deneme {}/{}): {}", slot.label(), i,
                        FINISH_TRIES, e.toString());
                if (i < FINISH_TRIES) {
                    try {
                        Thread.sleep(200L * i);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        return "FAILED: gönderim başlatılamadı — başlangıç işareti yazılamadı, hiçbir dilim gönderilmedi ("
                + (last == null ? "kesildi" : last.getClass().getSimpleName()) + ")";
    }

    /**
     * Yarıda kalan SENDING kaydı (R2a, MP-42; inceleme REP-1; sınıf belgesi). Talep {@link #STALE_SENDING}'den yeni → hâlâ
     * sürüyor (IN_PROGRESS). İz okunamaz → eski kural (IN_PROGRESS; elle devralınır). Bu talep için işaret yok + dilim izi yok
     * → posta gitmedi: kayıt koşullu FAILED olur ve {@code resend} (normal talep yolu) yeniden dener; deneme hakkı dolmuşsa
     * FAILED kalır. İşaret var + planlanan dilimlerin HEPSİNİN izi var → sonuç izlerden. Diğer her durum (izler eksik,
     * işaretsiz iz) → sonuç bilinmiyor: PARTIAL, yeniden gönderilmez. Her karar bir iz satırı bırakır; iki pod yarışırsa
     * koşullu yazımı kazanan karar verir.
     */
    Result recoverStaleSending(Slot slot, ExecutiveReportRow row, YearMonth month, Supplier<Result> resend) {
        Instant now = summaryService.now();
        if (!staleSending(row, now)) return new Result("IN_PROGRESS", month.toString(), 0, 0, row.getStatus());
        String claimedAt = row.getClaimedAt();
        boolean started = claimedAt != null && !claimedAt.isBlank() && claimedAt.equals(row.getSendStartedClaim());
        String traceName = started && row.getSendTraceName() != null && !row.getSendTraceName().isBlank()
                ? row.getSendTraceName() : slot.traceName();
        List<String[]> traces = chunkTraces(slot, traceName, claimedAt);
        if (traces == null) return new Result("IN_PROGRESS", month.toString(), 0, 0, row.getStatus());
        if (started || !traces.isEmpty()) {
            Map<String, Integer> statuses = new LinkedHashMap<>();
            int traced = 0;
            for (String[] t : traces) {
                int n = chunkSize(t[0]);
                traced += n;
                statuses.merge(statusKey(t[1]), Math.max(1, n), Integer::sum);
            }
            int plannedChunks = started && row.getChunkCount() != null ? row.getChunkCount() : 0;
            int plannedRecipients = started && row.getRecipientCount() != null ? row.getRecipientCount() : traced;
            boolean complete = started && plannedChunks > 0 && traces.size() >= plannedChunks;
            String st;
            String why;
            String traceStatus;
            if (complete) {
                // Bütün dilimlerin sonucu biliniyor: kayıt izlerden (hepsi başarısızsa FAILED — gerçekten hiçbiri gitmedi,
                // telafi yeniden dener)
                st = finalStatus(statuses);
                why = "Gönderen pod sonucu yazamadan durdu — planlanan " + plannedChunks + " dilimin hepsinin izi var, sonuç "
                        + "izlerden yazıldı (" + detail(statuses) + ")";
                traceStatus = "SKIPPED: " + why;
            } else {
                // Bir dilim izi yazılamadan gitmiş olabilir (DB kesintisi, dilim ortasında ölen pod, eski sürüm pod) —
                // "hepsi gitti" de "hiçbiri gitmedi" de denemez: yeniden GÖNDERİLMEZ (en çok bir kez)
                st = ExecutiveReportRow.PARTIAL;
                why = "Sonuç bilinmiyor — "
                        + (started ? "planlanan " + plannedChunks + " dilimin yalnız " + traces.size() + " tanesinin sonucu yazılı"
                                   : traces.size() + " dilimin sonucu yazılı, toplam dilim sayısı bilinmiyor")
                        + "; yeniden gönderilmedi (elle karar verin)"
                        + (statuses.isEmpty() ? "" : " (" + detail(statuses) + ")");
                traceStatus = "FAILED: " + why;
            }
            if (finishRow(slot, row, claimedAt, st, complete ? traced : plannedRecipients, traces.size(), why,
                    row.getSubject(), null) == 1) {
                trace(slot, "—", null, null, clip(traceStatus, 250), TRIGGER);
                log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why);
            }
            return new Result(st, month.toString(), complete ? traced : plannedRecipients, traces.size(), why);
        }
        if (attempts(row) >= MAX_ATTEMPTS) {
            String why = "Gönderen pod yarıda durdu — hiçbir dilim gitmedi; deneme hakkı doldu (elle gönderin)";
            if (finishRow(slot, row, claimedAt, ExecutiveReportRow.FAILED, 0, 0, why, row.getSubject(), null) == 1) {
                trace(slot, "—", null, null, clip("FAILED: " + why, 250), TRIGGER);
                log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why);
            }
            return new Result(ExecutiveReportRow.FAILED, month.toString(), 0, 0, why);
        }
        String why = "Gönderen pod yarıda durdu — hiçbir dilim gitmedi; yeniden deneniyor";
        if (finishRow(slot, row, claimedAt, ExecutiveReportRow.FAILED, 0, 0, why, row.getSubject(), null) != 1) {
            return new Result("IN_PROGRESS", month.toString(), 0, 0, row.getStatus());   // başka pod karar verdi
        }
        trace(slot, "—", null, null, clip("SKIPPED: " + why, 250), TRIGGER);
        log.warn("Aylık yönetici özeti {} ({}): {}", month, slot.label(), why);
        return resend.get();
    }

    /**
     * Talepten bu yana yazılmış DİLİM izleri ({@code [alıcı alanı, durum]}; alıcı alanı {@code "BCC×n: …"}), iz adıyla
     * ({@code traceName} — işaretle saklanan ad; yoksa yuvanın bugünkü adı). Okunamazsa {@code null}.
     */
    private List<String[]> chunkTraces(Slot slot, String traceName, String claimedAt) {
        if (jdbc == null || claimedAt == null || claimedAt.isBlank()) return null;
        try {
            List<String[]> rows = jdbc.query("SELECT recipient_email, email_status FROM notification_logs "
                            + "WHERE trigger = ? AND recipient_name = ? AND sent_at >= ?",
                    (rs, i) -> new String[] { rs.getString(1), rs.getString(2) }, TRIGGER, traceName, claimedAt);
            List<String[]> out = new ArrayList<>();
            for (String[] r : rows) if (r[0] != null && r[0].startsWith("BCC×")) out.add(r);
            return out;
        } catch (RuntimeException e) {
            log.warn("Aylık yönetici özeti ({}): dilim izleri okunamadı — yarıda kalan kayıt elle devralınır: {}", slot.label(), e.toString());
            return null;
        }
    }

    /** {@code "BCC×12: a@x, …"} → 12 (okunamazsa 0). */
    static int chunkSize(String recipients) {
        if (recipients == null || !recipients.startsWith("BCC×")) return 0;
        int colon = recipients.indexOf(':');
        if (colon < 0) return 0;
        try {
            return Integer.parseInt(recipients.substring(4, colon).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static boolean staleSending(ExecutiveReportRow row, Instant now) {
        String at = row.getClaimedAt();
        if (at == null || at.isBlank()) return true;
        try {
            Instant claimed = java.time.LocalDateTime.parse(at.length() > 19 ? at.substring(0, 19) : at).toInstant(java.time.ZoneOffset.UTC);
            return Duration.between(claimed, now).compareTo(STALE_SENDING) >= 0;
        } catch (Exception e) {
            return true;
        }
    }

    private void finish(Slot slot, ExecutiveReportRow row, String status, int recipients, int chunks, String detail,
                        String subject, ExecutiveSummary summary) {
        finishRow(slot, row, row.getClaimedAt(), status, recipients, chunks, detail, subject, summary);
    }

    /**
     * Kaydı KOŞULLU bitirir (R2a, MP-42): yalnız hâlâ {@code claimedAt} talebinin SENDING satırıysa. Yazım hatası
     * {@value #FINISH_TRIES} kez denenir (bir DB anlık kesintisi dilimler gittikten sonra kaydı SENDING'de bırakmasın);
     * yine yazılamazsa satır SENDING kalır ve telafi izlere göre kapatır (yeniden göndermeden). Dönen: güncellenen satır (0 =
     * talep başkasında / yazılamadı).
     */
    int finishRow(Slot slot, ExecutiveReportRow row, String claimedAt, String status, int recipients, int chunks, String detail,
                  String subject, ExecutiveSummary summary) {
        try {
            row.setStatus(status);
            row.setRecipientCount(recipients);
            row.setChunkCount(chunks);
            row.setDetail(clip(detail, 500));
            row.setSubject(clip(subject, 300));
            if (summary != null) {
                row.setSummaryStatus(summary.status());
                row.setSummaryJson(ExecutiveSummaryService.toJson(summary));
            }
            row.setSentAt(UTC_ISO.format(summaryService.now()));
        } catch (Exception e) {
            log.warn("Aylık yönetici özeti kaydı hazırlanamadı ({}): {}", slot.label(), e.toString());
        }
        for (int i = 1; i <= FINISH_TRIES; i++) {
            try {
                int n = slot.finishIfClaimed(row, claimedAt);
                if (n == 0) {
                    log.warn("Aylık yönetici özeti kaydı yazılmadı ({}): talep başka bir gönderime geçmiş (talep anı {})",
                            slot.label(), claimedAt);
                }
                return n;
            } catch (Exception e) {
                log.warn("Aylık yönetici özeti kaydı yazılamadı ({}, deneme {}/{}): {}", slot.label(), i, FINISH_TRIES, e.toString());
                if (i < FINISH_TRIES) {
                    try {
                        Thread.sleep(200L * i);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return 0;
                    }
                }
            }
        }
        return 0;
    }

    /** Kapalıyken zamanlanmış koşu: kurum ayının kaydı yoksa SKIPPED_DISABLED (iz). */
    void recordDisabled(YearMonth month) {
        try {
            if (reportRepo.findByReportYearAndReportMonth(month.getYear(), month.getMonthValue()).isPresent()) return;
            String now = UTC_ISO.format(summaryService.now());
            ExecutiveSummaryReport r = new ExecutiveSummaryReport();
            r.setReportYear(month.getYear());
            r.setReportMonth(month.getMonthValue());
            r.setStatus(ExecutiveSummaryReport.SKIPPED_DISABLED);
            r.setAttempts(0);
            r.setTriggerKind("SCHEDULED");
            r.setActor("system");
            r.setDetail("Yönetici özeti kapalı (varsayılan) — zamanlanmış gönderim yapılmadı");
            r.setCreatedAt(now);
            r.setSentAt(now);
            reportRepo.saveAndFlush(r);
        } catch (DataIntegrityViolationException e) {
            log.debug("Aylık yönetici özeti {}: kapalı kaydı başka podda yazıldı", month);
        } catch (Exception e) {
            log.warn("Aylık yönetici özeti kapalı kaydı yazılamadı: {}", e.toString());
        }
    }

    // ── Test gönderimi ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Test sonucu: durum + hedef adres (maskesiz değil — yalnız isteyenin kendi adresi). */
    public record TestResult(boolean ok, String status, String email) { }

    /** Yönetici başına kayan pencere sınırı — sınır aşıldıysa false. */
    public boolean allowTest(String username) {
        long now = System.currentTimeMillis();
        Deque<Long> q = testTimes.computeIfAbsent(username == null ? "?" : username, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() >= TEST_WINDOW_MS) q.pollFirst();
            if (q.size() >= TEST_LIMIT) return false;
            q.addLast(now);
            return true;
        }
    }

    /** İsteyen kullanıcının e-posta adresi (yoksa null). */
    public String emailOf(String username) {
        if (username == null) return null;
        try {
            return userRepo.findByUsername(username).map(AppUser::getEmail)
                    .map(String::trim).filter(e -> !e.isEmpty() && e.contains("@")).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Kurum test postası: yalnız {@code email}'e, ay kaydı YAZILMAZ; iz {@code EXECUTIVE_SUMMARY_TEST}. */
    public TestResult sendTest(YearMonth month, String email) {
        return sendTestOf(orgSlot, summaryService.compute(month), month, email);
    }

    /** Takım test postası: takım özeti, yalnız isteyenin {@code email}'ine; ay kaydı YAZILMAZ. */
    public TestResult sendTeamTest(Long teamId, YearMonth month, String email) {
        String name = teamsAvailable() ? teamService.teamName(teamId) : null;
        return sendTestOf(teamSlot(teamId, name), summaryService.compute(month, teamId, null), month, email);
    }

    private TestResult sendTestOf(Slot slot, ExecutiveSummary summary, YearMonth month, String email) {
        byte[] pdf = ExecutiveSummaryPdfWriter.render(summary);
        String fileName = ExecutiveSummaryPdfWriter.fileName(summary);
        MailDoc.Mail mail = ExecutiveSummaryMail.build(summary, baseUrl(), ExecFormat.stamp(summaryService.now()),
                pdf.length > 0 ? fileName : null);
        String subject = "[TEST] " + ExecutiveSummaryMail.subject(summary);
        List<EmailNotificationService.MailAttachment> attachments = pdf.length > 0
                ? List.of(new EmailNotificationService.MailAttachment(fileName, pdf, "application/pdf")) : List.of();
        String st;
        try {
            st = emailService.sendHtmlWithAttachments(new String[]{ email }, null, subject, mail.html(), null, attachments);
        } catch (Exception e) {
            st = "FAILED: " + e.getClass().getSimpleName();
        }
        trace(slot, email, subject, mail.html(), st, TRIGGER_TEST);
        String key = statusKey(st);
        return new TestResult("SENT".equals(key) || "QUEUED_RETRY".equals(key), st, email);
    }

    // ── Geçmiş ──────────────────────────────────────────────────────────────────────────────────────────────────────

    public List<Map<String, Object>> history(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ExecutiveSummaryReport r : reportRepo.findAllByOrderByReportYearDescReportMonthDesc(
                PageRequest.of(0, Math.max(1, Math.min(limit, 36))))) {
            out.add(ExecutiveSummaryTeamService.historyRow(r));
        }
        return out;
    }

    /** Ayar ekranı: alıcı önizlemesi (sayılar + adresler — yalnız global yöneticiye döner) + sonraki çalışmalar. */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>(settings.toMap());
        Recipients rc = recipients();
        m.put("recipient_count", rc.emails().size());
        m.put("recipient_explicit", rc.explicitCount());
        m.put("recipient_admins", rc.adminCount());
        m.put("recipient_dropped_inactive", rc.droppedInactive());
        m.put("recipient_complete", rc.complete());   // false: global yöneticiler okunamadı — sayı eksik olabilir
        m.put("recipient_preview", rc.emails().subList(0, Math.min(20, rc.emails().size())));
        m.put("next_runs", nextRuns(settings.cron(), 3));
        m.put("bcc_chunk", BCC_CHUNK);
        m.put("history", history(12));
        return m;
    }

    /** Cron'un sıradaki N çalışması (UTC ISO). */
    public List<String> nextRuns(String cron, int n) {
        List<String> out = new ArrayList<>();
        try {
            CronExpression ce = CronExpression.parse(cron);
            ZonedDateTime cursor = summaryService.now().atZone(ExecutiveSummaryContext.IST);
            for (int i = 0; i < n; i++) {
                cursor = ce.next(cursor);
                if (cursor == null) break;
                out.add(UTC_ISO.format(cursor.toInstant()));
            }
        } catch (Exception ignored) { /* geçersiz cron → boş */ }
        return out;
    }

    /** Takımların ortak zamanlaması (takım ayar ekranı — kurum cron'u ile aynı). */
    public List<String> nextRuns() {
        return nextRuns(settings.cron(), 3);
    }

    // ── İz ──────────────────────────────────────────────────────────────────────────────────────────────────────────

    private void trace(Slot slot, String recipients, String subject, String html, String status, String trigger) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);                       // rapor postasının alarmı yok (diğer raporlarla aynı nöbetçi)
            n.setRecipientEmail(clip(recipients, 250));
            n.setRecipientName(slot.traceName());
            n.setRecipientRole("REPORT");
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(trigger);
            n.setEmailFrom(emailService.fromAddress());
            n.setSentAt(UTC_ISO.format(summaryService.now()));
            notificationLogRepo.save(n);
        } catch (Exception e) {
            log.warn("Yönetici özeti gönderim izi yazılamadı: {}", e.toString());
        }
    }

    private String baseUrl() {
        try {
            String url = appSettings.getString("site.monitor.app.base-url", "");
            return url == null || url.isBlank() ? null : url.trim().replaceAll("/+$", "");
        } catch (Exception e) {
            return null;
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
