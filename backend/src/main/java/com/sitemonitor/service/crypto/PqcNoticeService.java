package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.ActivityLogService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.PqcNoticeMail;
import com.sitemonitor.service.schedule.SideJob;
import com.sitemonitor.service.techerror.TechErrorReportSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Kuantum geçişi paket E (2026-12-12) — geri sayım ve gerileme bildirimleri. Yeni alarm türü DEĞİLDİR.
 *
 * <p>Tek yan iş ({@value #LOCK} kilidi altında, saatlik): <b>(1) eşleştirme</b> → <b>(2) gerileme bildirimleri</b> →
 * <b>(3) geri sayım bildirimleri</b>. {@code ContextClosedEvent} sonrası yeni adım başlamaz.
 *
 * <ul>
 *   <li><b>Eşleştirme:</b> Tüm Sertifikalar'ın önbellekli listesi ({@code getAllLatestForTeams(null)}) + {@link PqcReadiness}
 *       seviyesi; sertifika başına son KARARA BAĞLANMIŞ seviye {@code pqc_level_status}'ta (alan adı anahtar). İlk görülen
 *       sertifika yalnız tabanı yazar; kötüleşme REGRESS (bildirilir), iyileşme IMPROVE (yalnız kayıt) satırı doğurur;
 *       UNKNOWN / NOT_APPLICABLE hiçbir şey değiştirmez ({@link PqcNoticeRules#compare}). Yazım koşullu (görülen seviye).</li>
 *   <li><b>Gerileme bildirimi:</b> PENDING satırlar koşullu UPDATE ile SENDING sahiplenilir, takım başına (SY ve UG ayrı) TEK
 *       özet e-posta + takım push'u; satır SENT | PARTIAL | SKIPPED | FAILED ile biter. Ayar kapalıyken doğan / bekleyen
 *       satır SKIPPED olur (sonradan gönderilmez).</li>
 *   <li><b>Geri sayım:</b> Chrome kuralına kalan gün ({@link PqcNoticeRules#daysLeft}) bir eşiğe (varsayılan 90/60/30/14/7)
 *       indiğinde KRİTİK sertifikası olan her sahip takıma tek özet. Takım x eşik satırı gönderimden ÖNCE INSERT ile
 *       sahiplenilir; daha büyük, gönderilmemiş eşikler COVERED yazılır (geç dağıtımda sel yok). Kural yürürlüğe girince
 *       (kalan gün ≤ 0) hiçbir şey. FAILED en çok {@value #MAX_ATTEMPTS} denemeye kadar {@value #RETRY_GAP_MS} ms sonra koşullu
 *       yeniden sahiplenilir.</li>
 *   <li><b>Yarıda kalma:</b> {@value #STALE_MS} ms'den eski SENDING (gönderen pod öldü) → UNKNOWN + bir
 *       {@code notification_logs} izi; YENİDEN GÖNDERİLMEZ.</li>
 *   <li><b>Sistem bakımı:</b> susturma (ya da bitiş telafisi) sürerken sahiplenme YOK — bildirimler sonra gider.</li>
 *   <li><b>İz:</b> her gönderim kararı TEK {@code notification_logs} satırı (tetik {@value #TRIGGER_COUNTDOWN} /
 *       {@value #TRIGGER_REGRESSION}, alarm kimliği 0). Pasif takıma gönderilmez; pasif kişinin adresini e-posta hunisi,
 *       push'unu alıcı çözücü düşürür.</li>
 * </ul>
 */
@Slf4j
@Service
public class PqcNoticeService {

    /** Ayar anahtarları (GLOBAL_ONLY, canlı). */
    public static final String KEY_COUNTDOWN = "site.monitor.pqc.countdown-notice";
    public static final String KEY_COUNTDOWN_DAYS = "site.monitor.pqc.countdown-days";
    public static final String KEY_REGRESSION = "site.monitor.pqc.regression-notice";
    /** Düzelme bildirimi (paket G1): Kritik / Riskli → Hazır olan sertifikalar sahip takımlara bildirilir. */
    public static final String KEY_RECOVERY = "site.monitor.pqc.recovery-notice";

    public static final String TRIGGER_COUNTDOWN = "PQC_COUNTDOWN";
    public static final String TRIGGER_REGRESSION = "PQC_REGRESSION";
    /** Düzelme bildirimi tetiği (paket G1, 2026-12-12) — kalıcı ad. */
    public static final String TRIGGER_RECOVERY = "PQC_RECOVERY";
    /** Push türü (push günlüğü / "Push bildirimlerim" etiketi). */
    public static final String PUSH_TYPE = "PQC";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    public static final String LOCK = "pqc-notices";

    static final long STALE_MS = 15L * 60 * 1000;
    static final long RETRY_GAP_MS = 30L * 60 * 1000;
    static final int MAX_ATTEMPTS = 3;
    /** Bir turda en çok bu kadar bekleyen gerileme satırı. */
    static final int MAX_PENDING = 500;
    /** Bir turda okunan en çok taban satırı. */
    static final int MAX_STATUS = 50_000;
    /** Bir turda budanan en çok taban satırı. */
    static final int MAX_PRUNE = 5_000;
    static final int CHUNK = 500;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_PENDING = "PENDING";
    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_COVERED = "COVERED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String SKIP_NO_TEAM = "SKIPPED: takım yok";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String SKIP_TEAM_INACTIVE = "SKIPPED: takım pasif";
    static final String SKIP_OFF = "bildirim kapalı";
    static final String SKIP_MAIL_OFF = "SKIPPED: e-posta kanalı kapalı (takım ayarı)";
    static final String RECIPIENTS_UNREADABLE = "FAILED: alıcılar okunamadı";
    /** Takım adresi yok ve üye adresleri okunamadı (2026-12-24 üye yedeği). */
    static final String MEMBERS_UNREADABLE = "FAILED: üye adresleri okunamadı";
    /** Üye yedeğiyle giden e-postanın günlük satırındaki alıcı adı eki. */
    static final String MEMBERS_SUFFIX = " (üyeler)";
    /** Üye yedeğinde en çok bu kadar kişisel adres (büyük takımda tek postaya sınır). */
    static final int MAX_MEMBER_EMAILS = 50;
    /** Etkinlik akışı eylemleri (2026-12-24) — kalıcı, arayüz {@code act.ac.<kod>}. */
    public static final String ACTION_REGRESSED = "PQC_LEVEL_REGRESSED";
    public static final String ACTION_IMPROVED = "PQC_LEVEL_IMPROVED";
    static final String SQL_INVENTORY_ID = "SELECT id FROM certificate_inventory WHERE domain = ? ORDER BY id FETCH FIRST 1 ROWS ONLY";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — gönderen pod yarıda durdu; yeniden gönderilmedi";
    static final String DETAIL_COVERED = "daha küçük eşik gönderildi";

    // ── SQL ──
    static final String SQL_STATUS_ALL = "SELECT domain, level FROM pqc_level_status ORDER BY domain FETCH FIRST "
            + (MAX_STATUS + 1) + " ROWS ONLY";
    static final String SQL_STATUS_SEED = "INSERT INTO pqc_level_status (domain, level, updated_at) VALUES (?, ?, ?) "
            + "ON CONFLICT DO NOTHING";
    static final String SQL_STATUS_MOVE =
            "UPDATE pqc_level_status SET level = ?, updated_at = ? WHERE domain = ? AND level = ?";
    static final String SQL_STATUS_DELETE = "DELETE FROM pqc_level_status WHERE domain = ?";
    static final String SQL_CHANGE_INSERT = "INSERT INTO pqc_level_changes (domain, team_id, ug_team_id, from_level, to_level, "
            + "kind, changed_at, notify_state, notify_detail, issuer) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    static final String SQL_CHANGE_OFF = "UPDATE pqc_level_changes SET notify_state = 'SKIPPED', notify_detail = ?, "
            + "notified_at = ? WHERE notify_state = 'PENDING' AND kind = ?";
    static final String SQL_CHANGE_PENDING = "SELECT id, domain, team_id, ug_team_id, from_level, to_level, issuer "
            + "FROM pqc_level_changes WHERE notify_state = 'PENDING' AND kind = ? ORDER BY id FETCH FIRST " + MAX_PENDING
            + " ROWS ONLY";
    static final String SQL_CHANGE_CLAIM = "UPDATE pqc_level_changes SET notify_state = 'SENDING', notified_at = ? "
            + "WHERE id = ? AND notify_state = 'PENDING'";
    static final String SQL_CHANGE_FINISH = "UPDATE pqc_level_changes SET notify_state = ?, notify_detail = ?, notified_at = ? "
            + "WHERE id = ? AND notify_state = 'SENDING' AND notified_at = ?";
    static final String SQL_CHANGE_STALE = "SELECT id, domain, kind, notified_at FROM pqc_level_changes "
            + "WHERE notify_state = 'SENDING' AND notified_at < ? ORDER BY id FETCH FIRST 100 ROWS ONLY";
    static final String SQL_CHANGE_UNKNOWN = "UPDATE pqc_level_changes SET notify_state = 'UNKNOWN', notify_detail = ? "
            + "WHERE id = ? AND notify_state = 'SENDING' AND notified_at = ?";

    static final String SQL_CD_ALL = "SELECT team_id, threshold_days, state, attempts, claimed_at FROM pqc_countdown_notices "
            + "ORDER BY team_id, threshold_days FETCH FIRST 20000 ROWS ONLY";
    static final String SQL_CD_CLAIM = "INSERT INTO pqc_countdown_notices (team_id, threshold_days, state, detail, days_left, "
            + "cert_count, attempts, claimed_at, claimed_by, finished_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    static final String SQL_CD_FINISH = "UPDATE pqc_countdown_notices SET state = ?, detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_CD_RECLAIM = "UPDATE pqc_countdown_notices SET state = 'SENDING', attempts = ?, claimed_at = ?, "
            + "claimed_by = ?, days_left = ?, cert_count = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'FAILED' AND claimed_at = ?";
    static final String SQL_CD_STALE = "SELECT team_id, threshold_days, claimed_at FROM pqc_countdown_notices "
            + "WHERE state = 'SENDING' AND claimed_at < ? ORDER BY team_id FETCH FIRST 100 ROWS ONLY";
    static final String SQL_CD_UNKNOWN = "UPDATE pqc_countdown_notices SET state = 'UNKNOWN', detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ?";

    // İç hedef geri sayımı (K-D inceleme düzeltmesi): ayrı tablo, anahtar hedef tarihini taşır. Hedef parametresi HER
    // ifadede SONDA durur (Chrome ifadeleriyle aynı parametre sırası + sonda hedef — bkz. Track.args).
    static final String SQL_TCD_ALL = "SELECT team_id, threshold_days, state, attempts, claimed_at FROM pqc_target_countdown_notices "
            + "WHERE target_date = ? ORDER BY team_id, threshold_days FETCH FIRST 20000 ROWS ONLY";
    static final String SQL_TCD_CLAIM = "INSERT INTO pqc_target_countdown_notices (team_id, threshold_days, state, detail, days_left, "
            + "cert_count, attempts, claimed_at, claimed_by, finished_at, created_at, target_date) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    static final String SQL_TCD_FINISH = "UPDATE pqc_target_countdown_notices SET state = ?, detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ? AND target_date = ?";
    static final String SQL_TCD_RECLAIM = "UPDATE pqc_target_countdown_notices SET state = 'SENDING', attempts = ?, claimed_at = ?, "
            + "claimed_by = ?, days_left = ?, cert_count = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'FAILED' AND claimed_at = ? AND target_date = ?";
    static final String SQL_TCD_STALE = "SELECT team_id, threshold_days, claimed_at, target_date FROM pqc_target_countdown_notices "
            + "WHERE state = 'SENDING' AND claimed_at < ? ORDER BY team_id FETCH FIRST 100 ROWS ONLY";
    static final String SQL_TCD_UNKNOWN = "UPDATE pqc_target_countdown_notices SET state = 'UNKNOWN', detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ? AND target_date = ?";

    /**
     * Geri sayım izi: Chrome kural günü ({@code target == null}, {@code pqc_countdown_notices}) ya da iç hedef
     * ({@code pqc_target_countdown_notices}, anahtar = takım × hedef × eşik). İki iz birbirinin eşiğini engellemez.
     */
    record Track(String all, String claim, String finish, String reclaim, String target, String dedupePrefix) {
        static final Track CHROME = new Track(SQL_CD_ALL, SQL_CD_CLAIM, SQL_CD_FINISH, SQL_CD_RECLAIM, null, "pqc-cd:");

        static Track internal(java.time.LocalDate target) {
            String t = target.toString();
            return new Track(SQL_TCD_ALL, SQL_TCD_CLAIM, SQL_TCD_FINISH, SQL_TCD_RECLAIM, t, "pqc-cdt:" + t + ":");
        }

        /** Chrome ifadesinin parametreleri; iç hedefte sonuna hedef tarihi eklenir. */
        Object[] args(Object... base) {
            if (target == null) return base;
            Object[] out = java.util.Arrays.copyOf(base, base.length + 1);
            out[base.length] = target;
            return out;
        }
    }

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final EscalationService escalation;
    private final EmailNotificationService email;
    private final NotificationLogRepository notificationLogRepo;
    private final TeamRepository teamRepo;
    private final CertificateService certService;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.pqc.notice-tick-ms:3600000}")
    private long tickMs = 3_600_000L;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;
    /** Üye e-posta yedeği (2026-12-24): push hedef kitlesinin aktif hesaplarının adresleri — isteğe bağlı. */
    @Autowired(required = false) private AppUserRepository appUserRepo;
    @Autowired(required = false) private InactiveRecipientGuard inactiveGuard;
    /** Seviye değişikliğinin etkinlik akışı satırı (2026-12-24) — isteğe bağlı. */
    @Autowired(required = false) private ActivityLogService activityLog;

    public PqcNoticeService(JdbcTemplate jdbc, AppSettingsService appSettings, EscalationService escalation,
                            EmailNotificationService email, NotificationLogRepository notificationLogRepo,
                            TeamRepository teamRepo, CertificateService certService,
                            ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.escalation = escalation;
        this.email = email;
        this.notificationLogRepo = notificationLogRepo;
        this.teamRepo = teamRepo;
        this.certService = certService;
        this.scheduler = scheduler;
    }

    /** Test kancaları. */
    void setPush(UserPushService push) { this.push = push; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }
    void setAppUserRepo(AppUserRepository r) { this.appUserRepo = r; }
    void setInactiveGuard(InactiveRecipientGuard g) { this.inactiveGuard = g; }
    void setActivityLog(ActivityLogService a) { this.activityLog = a; }

    /** Tur sonucu (testler ve günlük). */
    public record Result(int seeded, int regressions, int improvements, int regressionTeams, int countdownTeams,
                         int stale, boolean muted, boolean skipped, int recoveryTeams) {
        /** Paket E biçimi (düzelme takımı 0). */
        public Result(int seeded, int regressions, int improvements, int regressionTeams, int countdownTeams,
                      int stale, boolean muted, boolean skipped) {
            this(seeded, regressions, improvements, regressionTeams, countdownTeams, stale, muted, skipped, 0);
        }
        static Result none() { return new Result(0, 0, 0, 0, 0, 0, false, true); }
    }

    enum Delivery { DELIVERED, FAILED, NONE }

    /**
     * Bir takıma gönderimin ayrıntısı (2026-12-24, seviye geçmişi): teslim sonucu + e-posta kodu
     * ({@link PqcNotifyDetail} {@code MAIL_*}) + üye adresi sayısı + kuyruğa alınan push sayısı.
     */
    record TeamResult(Delivery delivery, String mail, int members, int push) {
        PqcNotifyDetail.Team forTeam(long teamId) { return new PqcNotifyDetail.Team(teamId, mail, members, push); }
    }

    // ── zamanlama ──

    @Scheduled(initialDelayString = "${site.monitor.pqc.notice-initial-delay-ms:480000}",
            fixedDelayString = "${site.monitor.pqc.notice-tick-ms:3600000}")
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
            log.warn("Kuantum geçişi bildirim turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    private boolean stopping() {
        SchedulerService s = scheduler.getIfAvailable();
        return s != null && s.sideJobsStopping();
    }

    /** Kilit altında bir tur: eşleştirme → gerileme bildirimleri → geri sayım. */
    public Result runOnce(Instant now) {
        List<CertificateDto> rows;
        try {
            rows = certService.getAllLatestForTeams(null);
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi bildirimi: sertifika listesi okunamadı (sonraki turda): {}", e.toString());
            return Result.none();
        }
        if (rows == null) return Result.none();
        int[] rec = reconcile(rows, now);
        if (stopping()) return new Result(rec[0], rec[1], rec[2], 0, 0, 0, false, false);
        int stale = expireStale(now);
        if (muted()) {
            log.debug("Kuantum geçişi bildirimi: sistem bakımı susturması / telafisi sürüyor — bu tur sahiplenme yok");
            return new Result(rec[0], rec[1], rec[2], 0, 0, stale, true, false);
        }
        String appUrl = safeAppUrl();
        int regTeams = notifyRegressions(now, appUrl);
        if (stopping()) return new Result(rec[0], rec[1], rec[2], regTeams, 0, stale, false, false);
        int recTeams = notifyRecoveries(now, appUrl);
        if (stopping()) return new Result(rec[0], rec[1], rec[2], regTeams, 0, stale, false, false, recTeams);
        int cdTeams = countdown(rows, now, appUrl);
        return new Result(rec[0], rec[1], rec[2], regTeams, cdTeams, stale, false, false, recTeams);
    }

    // ── (1) eşleştirme ──

    /** Dönüş: {tabanlanan, gerileme, iyileşme}. */
    int[] reconcile(List<CertificateDto> rows, Instant now) {
        Map<String, String> stored = new HashMap<>();
        List<Map<String, Object>> st;
        try {
            st = jdbc.queryForList(SQL_STATUS_ALL);
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi bildirimi: seviye tabanı okunamadı (bu tur eşleştirme yok): {}", e.toString());
            return new int[] {0, 0, 0};
        }
        boolean capped = st.size() > MAX_STATUS;
        if (capped) {
            st = st.subList(0, MAX_STATUS);
            log.warn("Kuantum geçişi bildirimi: seviye tabanı {} satırı aştı — fazlası bu tur karşılaştırılmadı", MAX_STATUS);
        }
        for (Map<String, Object> r : st) {
            if (r.get("domain") != null) stored.put(String.valueOf(r.get("domain")), r.get("level") == null ? null : String.valueOf(r.get("level")));
        }
        boolean notifyOn = regressionEnabled();
        boolean recoveryOn = recoveryEnabled();
        String at = ISO.format(now);
        int seeded = 0, regressed = 0, improved = 0;
        Set<String> seen = new HashSet<>();
        for (CertificateDto d : rows) {
            if (d == null || d.getDomain() == null || !seen.add(d.getDomain())) continue;
            String domain = d.getDomain();
            String level = d.getPqcLevel();
            String prev = stored.get(domain);
            if (prev == null && capped) continue;   // tabanı okunmamış olabilir — bu tur dokunma
            PqcNoticeRules.Change c = PqcNoticeRules.compare(prev, level);
            try {
                switch (c) {
                    case SEED -> seeded += jdbc.update(SQL_STATUS_SEED, domain, level, at);
                    case REGRESS, IMPROVE -> {
                        if (jdbc.update(SQL_STATUS_MOVE, level, at, domain, prev) != 1) break;   // aynı anda değişti
                        boolean reg = c == PqcNoticeRules.Change.REGRESS;
                        // Düzelme (paket G1): yalnız Kritik / Riskli → Hazır bildirilir; diğer iyileşme yalnız kayıt
                        // (notify_state boş). Sürümden önce yazılmış IMPROVE satırları boş kalır — hiç gönderilmez.
                        boolean recovery = !reg && PqcNoticeRules.isRecovery(prev, level);
                        boolean on = reg ? notifyOn : recoveryOn;
                        Long[] owners = owners(d);
                        try {
                            jdbc.update(SQL_CHANGE_INSERT, domain, owners[0], owners[1], prev, level,
                                    reg ? KIND_REGRESS : KIND_IMPROVE, at,
                                    reg || recovery ? (on ? ST_PENDING : ST_SKIPPED) : null,
                                    (reg || recovery) && !on ? SKIP_OFF : null, clip(issuerOf(d), LOG_FIELD_MAX));
                        } catch (RuntimeException ex) {
                            // Değişim satırı yazılamadı: taban geri alınır → sonraki tur aynı değişimi yeniden görür
                            jdbc.update(SQL_STATUS_MOVE, prev, at, domain, level);
                            throw ex;
                        }
                        if (reg) regressed++; else improved++;
                        // Etkinlik akışı (2026-12-24): her değişim bir satır — yazılamazsa eşleştirme sürer
                        recordActivity(domain, owners[0], prev, level, reg);
                    }
                    default -> { }
                }
            } catch (RuntimeException e) {
                log.warn("Kuantum geçişi seviye tabanı yazılamadı ({}): {}", domain, e.toString());
            }
        }
        // Artık listede olmayan (silinen / pasifleşen) sertifikanın tabanı budanır — boş liste (geçici okuma) budamaz.
        if (!rows.isEmpty() && !capped) {
            int pruned = 0;
            for (String domain : stored.keySet()) {
                if (seen.contains(domain)) continue;
                if (pruned >= MAX_PRUNE) break;
                try { pruned += jdbc.update(SQL_STATUS_DELETE, domain); } catch (RuntimeException e) { break; }
            }
        }
        if (regressed + improved > 0 || seeded > 0) {
            log.info("Kuantum geçişi seviye eşleştirmesi: {} yeni taban, {} gerileme, {} iyileşme", seeded, regressed, improved);
        }
        return new int[] {seeded, regressed, improved};
    }

    /**
     * Seviye değişikliğinin etkinlik akışı satırı: tür {@code CERT}, izleme kimliği envanter kaydı (bulunamazsa boş,
     * hedef alan adı), özet {@code PQ <ÖNCE> → <SONRA>} (arayüz seviye adlarına çevirir). Hiçbir hata eşleştirmeyi
     * durdurmaz — satır yalnız kayıttır, karar okumaz.
     */
    void recordActivity(String domain, Long teamId, String from, String to, boolean regressed) {
        if (activityLog == null) return;
        try {
            Long inventoryId = null;
            try {
                inventoryId = jdbc.query(SQL_INVENTORY_ID, rs -> rs.next() ? Long.valueOf(rs.getLong(1)) : null, domain);
            } catch (RuntimeException e) {
                log.debug("Kuantum seviye değişikliği: envanter kimliği okunamadı ({}): {}", domain, e.toString());
            }
            activityLog.recordLifecycle(ActivityLogService.CERT, inventoryId, domain, domain, teamId,
                    regressed ? "PQC_LEVEL_REGRESSED" : "PQC_LEVEL_IMPROVED", "system", "PQ " + from + " → " + to);
        } catch (RuntimeException e) {
            log.debug("Kuantum seviye değişikliği etkinlik satırı yazılamadı ({}): {}", domain, e.toString());
        }
    }

    /** {SY, UG} — UG yalnız SY'den farklıysa. */
    static Long[] owners(CertificateDto d) {
        List<Long> ids = d.getOwnerTeamIds();
        Long sy = d.getTeamId();
        Long ug = null;
        if (ids != null && !ids.isEmpty()) {
            if (sy == null) sy = ids.get(0);
            for (Long id : ids) {
                if (id != null && !id.equals(sy)) { ug = id; break; }
            }
        }
        return new Long[] {sy, ug};
    }

    /** Zinciri etkileyen ilk CA (varsa) ya da veren CA'nın adı. */
    static String issuerOf(CertificateDto d) {
        List<String> subs = d.pqcCaSubjectsValue();
        if (subs != null) {
            for (String s : subs) if (s != null && !s.isBlank()) return s;
        }
        if (d.getIssuerCn() != null && !d.getIssuerCn().isBlank()) return d.getIssuerCn();
        return d.getIssuer();
    }

    // ── (2) gerileme bildirimleri ──

    record Change(long id, String domain, Long teamId, Long ugTeamId, String from, String to, String issuer) { }

    static final String KIND_REGRESS = "REGRESS";
    static final String KIND_IMPROVE = "IMPROVE";

    /** Dönüş: bildirimi ulaşan takım sayısı. */
    int notifyRegressions(Instant now, String appUrl) {
        return notifyChanges(now, appUrl, false);
    }

    /** Düzelme bildirimleri (paket G1): Kritik / Riskli → Hazır. Dönüş: bildirimi ulaşan takım sayısı. */
    int notifyRecoveries(Instant now, String appUrl) {
        return notifyChanges(now, appUrl, true);
    }

    private int notifyChanges(Instant now, String appUrl, boolean recovery) {
        String at = ISO.format(now);
        String kind = recovery ? KIND_IMPROVE : KIND_REGRESS;
        String trigger = recovery ? TRIGGER_RECOVERY : TRIGGER_REGRESSION;
        if (!(recovery ? recoveryEnabled() : regressionEnabled())) {
            try { jdbc.update(SQL_CHANGE_OFF, SKIP_OFF, at, kind); } catch (RuntimeException e) { /* sonraki tur */ }
            return 0;
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_CHANGE_PENDING, kind);
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi {} satırları okunamadı (sonraki turda): {}", recovery ? "düzelme" : "gerileme", e.toString());
            return 0;
        }
        if (rows.isEmpty()) return 0;
        List<Change> claimed = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            if (jdbc.update(SQL_CHANGE_CLAIM, at, id) != 1) continue;   // başka tur aldı
            claimed.add(new Change(id, String.valueOf(r.get("domain")), longOrNull(r.get("team_id")), longOrNull(r.get("ug_team_id")),
                    str(r.get("from_level")), str(r.get("to_level")), str(r.get("issuer"))));
        }
        if (claimed.isEmpty()) return 0;
        Map<Long, List<Change>> byTeam = new LinkedHashMap<>();
        List<Change> teamless = new ArrayList<>();
        for (Change c : claimed) {
            Set<Long> owners = ownerTeams(c);
            if (owners.isEmpty()) teamless.add(c);
            for (Long t : owners) byTeam.computeIfAbsent(t, k -> new ArrayList<>()).add(c);
        }
        Map<Long, Map<Long, TeamResult>> outcome = new HashMap<>();
        int delivered = 0;
        for (var e : byTeam.entrySet()) {
            if (stopping()) break;   // kalanlar SENDING kalır → 15 dk sonra UNKNOWN (yeniden gönderilmez)
            List<PqcNoticeMail.Row> mailRows = e.getValue().stream().map(PqcNoticeService::row).toList();
            String ids = e.getValue().stream().map(c -> String.valueOf(c.id())).reduce((a, b) -> a + "," + b).orElse("");
            TeamResult d;
            try {
                d = recovery
                        ? sendToTeamDetailed(e.getKey(), TRIGGER_RECOVERY,
                                name -> PqcNoticeMail.recoverySubject(name, mailRows, false),
                                name -> PqcNoticeMail.recovery(name, mailRows, appUrl, false),
                                PqcNoticeMail.recoveryPush(mailRows, false), PqcNoticeMail.recoveryPush(mailRows, true),
                                "WARNING", mailRows.size() == 1 ? mailRows.get(0).domain() : null,
                                "pqc-rec:" + e.getKey() + ":" + ids, true, true)
                        : sendToTeamDetailed(e.getKey(), TRIGGER_REGRESSION,
                                name -> PqcNoticeMail.regressionSubject(name, mailRows, false),
                                name -> PqcNoticeMail.regression(name, mailRows, appUrl, false),
                                PqcNoticeMail.regressionPush(mailRows, false), PqcNoticeMail.regressionPush(mailRows, true),
                                mailRows.stream().anyMatch(r -> PqcReadiness.CRITICAL.equals(r.toLevel())) ? "HIGH" : "WARNING",
                                mailRows.size() == 1 ? mailRows.get(0).domain() : null,
                                "pqc-reg:" + e.getKey() + ":" + ids, true, true);
            } catch (RuntimeException ex) {
                log.warn("Kuantum geçişi {} bildirimi takım {} için gönderilemedi: {}", recovery ? "düzelme" : "gerileme",
                        e.getKey(), ex.toString());
                saveLog("Takım #" + e.getKey(), List.of(), recovery ? PqcNoticeMail.recoverySubject(null, mailRows, false)
                                : PqcNoticeMail.regressionSubject(null, mailRows, false),
                        "FAILED: bildirim hazırlanamadı (" + ex.getClass().getSimpleName() + ")", trigger);
                d = new TeamResult(Delivery.FAILED, PqcNotifyDetail.MAIL_ERROR, 0, 0);
            }
            if (d.delivery() == Delivery.DELIVERED) delivered++;
            for (Change c : e.getValue()) outcome.computeIfAbsent(c.id(), k -> new LinkedHashMap<>()).put(e.getKey(), d);
        }
        String finishedAt = ISO.format(now);
        for (Change c : teamless) {
            saveLog("-", List.of(), recovery ? PqcNoticeMail.recoverySubject(null, List.of(row(c)), false)
                    : PqcNoticeMail.regressionSubject(null, List.of(row(c)), false), SKIP_NO_TEAM, trigger);
            finishChange(c.id(), ST_SKIPPED, SKIP_NO_TEAM, finishedAt, at);
        }
        for (Change c : claimed) {
            if (c.teamId() == null && c.ugTeamId() == null) continue;
            Map<Long, TeamResult> m = outcome.get(c.id());
            // Durdurulan tur: sahip takımlardan biri bile denenmediyse satır SENDING kalır → 15 dk sonra UNKNOWN
            // (denenmeyen takıma hiç gitmedi; SENT yazmak onu yok saymak olurdu).
            if (m == null || !m.keySet().containsAll(ownerTeams(c))) continue;
            String[] sd = rowState(m.values().stream().map(TeamResult::delivery).toList());
            // Ayrıntı kodlanır (2026-12-24): takım başına e-posta sonucu, üye sayısı, push sayısı — geçmiş ekranı okur
            finishChange(c.id(), sd[0], encodeTeams(m), finishedAt, at);
        }
        return delivered;
    }

    /** Değişimin sahip takımları (SY, varsa UG). */
    static Set<Long> ownerTeams(Change c) {
        Set<Long> owners = new LinkedHashSet<>();
        if (c.teamId() != null) owners.add(c.teamId());
        if (c.ugTeamId() != null) owners.add(c.ugTeamId());
        return owners;
    }

    /** Satır durumu: hepsi ulaştı → SENT; bir kısmı → PARTIAL; deneyip hiç ulaşmadı → FAILED; denenmedi → SKIPPED. */
    static String[] rowState(Collection<Delivery> ds) {
        long total = ds.size();
        long ok = ds.stream().filter(d -> d == Delivery.DELIVERED).count();
        long failed = ds.stream().filter(d -> d == Delivery.FAILED).count();
        if (total > 0 && ok == total) return new String[] {ST_SENT, null};
        if (ok > 0) return new String[] {ST_PARTIAL, "bazı takımlara ulaşmadı"};
        if (failed > 0) return new String[] {ST_FAILED, "hiçbir takıma ulaşmadı"};
        return new String[] {ST_SKIPPED, SKIP_NO_RECIPIENT};
    }

    static String encodeTeams(Map<Long, TeamResult> m) {
        List<PqcNotifyDetail.Team> teams = new ArrayList<>();
        for (var e : m.entrySet()) teams.add(e.getValue().forTeam(e.getKey()));
        return PqcNotifyDetail.encode(teams);
    }

    private void finishChange(long id, String state, String detail, String finishedAt, String claimedAt) {
        try {
            jdbc.update(SQL_CHANGE_FINISH, state, clip(detail, LOG_FIELD_MAX), finishedAt, id, claimedAt);
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi gerileme sonucu yazılamadı (#{}): {}", id, e.toString());
        }
    }

    private static PqcNoticeMail.Row row(Change c) {
        return new PqcNoticeMail.Row(c.domain(), null, null, c.from(), c.to(), c.issuer());
    }

    // ── (3) geri sayım ──

    /** Dönüş: bildirimi ulaşan takım sayısı. */
    int countdown(List<CertificateDto> rows, Instant now, String appUrl) {
        if (!countdownEnabled()) return 0;
        // Paket K-D: kurum iç hedef tarihi (gelecekteyse) geri sayımın hedefi olur; geçmişse Chrome kural günü.
        java.time.LocalDate internal = countdownInternalTarget(now);
        long daysLeft = internal != null ? PqcNoticeRules.daysLeft(now, internal) : PqcNoticeRules.daysLeft(now);
        if (daysLeft <= 0) return 0;   // kural yürürlükte — geri sayım bitti
        Set<Integer> thresholds = PqcNoticeRules.parseLenient(safeString(KEY_COUNTDOWN_DAYS, PqcNoticeRules.DEFAULT_DAYS_CSV));
        Integer pick = pickThreshold(daysLeft, thresholds);
        if (pick == null) return 0;

        Map<Long, List<CertificateDto>> byTeam = new LinkedHashMap<>();
        List<CertificateDto> teamless = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (CertificateDto d : rows) {
            if (d == null || d.getDomain() == null || !PqcReadiness.CRITICAL.equals(d.getPqcLevel()) || !seen.add(d.getDomain())) continue;
            Long[] o = owners(d);
            if (o[0] == null && o[1] == null) { teamless.add(d); continue; }
            if (o[0] != null) byTeam.computeIfAbsent(o[0], k -> new ArrayList<>()).add(d);
            if (o[1] != null) byTeam.computeIfAbsent(o[1], k -> new ArrayList<>()).add(d);
        }
        if (byTeam.isEmpty() && teamless.isEmpty()) return 0;

        // İç hedef ile Chrome kural günü ayrı izlerdir: biri diğerinin eşiğini engellemez, hedef değişince eski hedefin
        // satırları yeni hedefi engellemez (K-D inceleme düzeltmesi).
        Track track = internal != null ? Track.internal(internal) : Track.CHROME;
        Map<Long, Map<Integer, Map<String, Object>>> existing = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(track.all(), track.args())) {
                Long t = longOrNull(r.get("team_id"));
                Object th = r.get("threshold_days");
                if (t == null || !(th instanceof Number n)) continue;
                existing.computeIfAbsent(t, k -> new HashMap<>()).put(n.intValue(), r);
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi geri sayım satırları okunamadı (sonraki turda): {}", e.toString());
            return 0;
        }
        String at = ISO.format(now);
        String instance = clip(SchedulerService.instanceId(), 100);
        int delivered = 0;

        if (!teamless.isEmpty()) {
            Map<Integer, Map<String, Object>> ex = existing.getOrDefault(0L, Map.of());
            PqcNoticeRules.Countdown dec = PqcNoticeRules.decideCountdown(daysLeft, thresholds, ex.keySet());
            if (dec.send() != null && insertRow(track, 0L, dec.send(), ST_SKIPPED, SKIP_NO_TEAM, daysLeft, teamless.size(), at, instance, at)) {
                saveLog("-", List.of(), PqcNoticeMail.countdownSubject(null, daysLeft, teamless.size(), false, internal), SKIP_NO_TEAM,
                        TRIGGER_COUNTDOWN);
                for (Integer c : dec.cover()) insertRow(track, 0L, c, ST_COVERED, DETAIL_COVERED, daysLeft, teamless.size(), at, instance, at);
            }
        }

        for (var e : byTeam.entrySet()) {
            if (stopping()) break;
            Long team = e.getKey();
            List<CertificateDto> certs = e.getValue();
            Map<Integer, Map<String, Object>> ex = existing.getOrDefault(team, Map.of());
            PqcNoticeRules.Countdown dec = PqcNoticeRules.decideCountdown(daysLeft, thresholds, ex.keySet());
            int attempt;
            int threshold;
            if (dec.send() != null) {
                if (!insertRow(track, team, dec.send(), ST_SENDING, null, daysLeft, certs.size(), at, instance, null)) continue;
                for (Integer c : dec.cover()) insertRow(track, team, c, ST_COVERED, DETAIL_COVERED, daysLeft, certs.size(), at, instance, at);
                attempt = 1;
                threshold = dec.send();
            } else {
                // Eşik zaten satırlı: yalnız FAILED + deneme hakkı + aralık dolmuşsa koşullu yeniden sahiplenme
                Map<String, Object> r = ex.get(pick);
                if (r == null || !ST_FAILED.equals(str(r.get("state")))) continue;
                int attempts = r.get("attempts") instanceof Number n ? n.intValue() : 1;
                String seenAt = str(r.get("claimed_at"));
                if (attempts >= MAX_ATTEMPTS || seenAt == null || seenAt.compareTo(ISO.format(now.minusMillis(RETRY_GAP_MS))) >= 0) continue;
                if (jdbc.update(track.reclaim(), track.args(attempts + 1, at, instance, (int) daysLeft, certs.size(), team, pick, seenAt)) != 1) {
                    continue;
                }
                attempt = attempts + 1;
                threshold = pick;
            }
            Delivery d;
            List<PqcNoticeMail.Row> mailRows = certs.stream()
                    .sorted((a, b) -> {
                        int ta = a.getTier() == null ? 9 : a.getTier(), tb = b.getTier() == null ? 9 : b.getTier();
                        return ta != tb ? Integer.compare(ta, tb) : a.getDomain().compareTo(b.getDomain());
                    })
                    .limit(PqcNoticeMail.MAX_ROWS)
                    .map(c -> new PqcNoticeMail.Row(c.getDomain(), c.getPort(), c.getTier(), null, c.getPqcLevel(), issuerOf(c)))
                    .toList();
            int total = certs.size();
            try {
                d = sendToTeam(team, TRIGGER_COUNTDOWN,
                        name -> PqcNoticeMail.countdownSubject(name, daysLeft, total, false, internal),
                        name -> PqcNoticeMail.countdown(name, daysLeft, threshold, mailRows, total, appUrl, false, internal),
                        PqcNoticeMail.countdownPush(daysLeft, total, false, internal),
                        PqcNoticeMail.countdownPush(daysLeft, total, true, internal),
                        daysLeft <= 14 ? "HIGH" : "WARNING", null,
                        track.dedupePrefix() + team + ":" + threshold + (attempt > 1 ? ":r" + attempt : ""));
            } catch (RuntimeException ex2) {
                log.warn("Kuantum geçişi geri sayım bildirimi takım {} için gönderilemedi: {}", team, ex2.toString());
                saveLog("Takım #" + team, List.of(), PqcNoticeMail.countdownSubject(null, daysLeft, total, false, internal),
                        "FAILED: bildirim hazırlanamadı (" + ex2.getClass().getSimpleName() + ")", TRIGGER_COUNTDOWN);
                d = Delivery.FAILED;
            }
            if (d == Delivery.DELIVERED) delivered++;
            String[] sd = rowState(List.of(d));
            if (d == Delivery.FAILED && attempt < MAX_ATTEMPTS) sd[1] = "yeniden denenecek (deneme " + attempt + " / " + MAX_ATTEMPTS + ")";
            try {
                jdbc.update(track.finish(), track.args(sd[0], clip(sd[1], LOG_FIELD_MAX), ISO.format(now), team, threshold, at));
            } catch (RuntimeException ex3) {
                log.warn("Kuantum geçişi geri sayım sonucu yazılamadı (takım {}): {}", team, ex3.toString());
            }
        }
        if (delivered > 0) log.info("Kuantum geçişi geri sayım bildirimi: {} gün kaldı, {} takıma ulaştı", daysLeft, delivered);
        return delivered;
    }

    /**
     * Geri sayımın hedefi olacak iç hedef: ayarlı ve BUGÜNDEN SONRA ise o gün, yoksa null (Chrome kural günü).
     * İç hedefin eşik satırları ayrı tablodadır ve anahtar hedef tarihini taşır (takım × hedef × eşik): hedef değişince yeni
     * hedefin eşikleri yeniden gönderilir, Chrome geri sayımının satırları etkilenmez.
     */
    java.time.LocalDate countdownInternalTarget(Instant now) {
        java.time.LocalDate internal = PqcTarget.internal(appSettings);
        if (internal == null) return null;
        return PqcNoticeRules.daysLeft(now, internal) > 0 ? internal : null;
    }

    /** {@code d ≤ t} olan en küçük eşik. */
    static Integer pickThreshold(long daysLeft, Collection<Integer> thresholds) {
        for (Integer t : new TreeSet<>(thresholds)) if (t != null && daysLeft <= t) return t;
        return null;
    }

    /** INSERT ile sahiplen; benzersiz kısıt ihlali = zaten var (başka pod / tur). */
    boolean insertRow(Long team, int threshold, String state, String detail, long daysLeft, int certs, String claimedAt,
                      String instance, String finishedAt) {
        return insertRow(Track.CHROME, team, threshold, state, detail, daysLeft, certs, claimedAt, instance, finishedAt);
    }

    boolean insertRow(Track track, Long team, int threshold, String state, String detail, long daysLeft, int certs,
                      String claimedAt, String instance, String finishedAt) {
        try {
            return jdbc.update(track.claim(), track.args(team, threshold, state, clip(detail, LOG_FIELD_MAX), (int) daysLeft, certs, 1,
                    claimedAt, instance, finishedAt, claimedAt)) == 1;
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
    }

    // ── yarıda kalma ──

    /** 15 dakikadan eski SENDING → UNKNOWN + iz (koşullu UPDATE'i kazanan pod yazar). Yeniden gönderilmez. */
    int expireStale(Instant now) {
        String cutoff = ISO.format(now.minusMillis(STALE_MS));
        String at = ISO.format(now);
        int n = 0;
        try {
            for (Map<String, Object> r : jdbc.queryForList(SQL_CD_STALE, cutoff)) {
                if (jdbc.update(SQL_CD_UNKNOWN, STATUS_RESULT_UNKNOWN, at, r.get("team_id"), r.get("threshold_days"),
                        r.get("claimed_at")) == 1) {
                    n++;
                    saveLog("Takım #" + r.get("team_id"), List.of(),
                            "[Site Monitor] Kuantum geçişi geri sayımı · " + r.get("threshold_days") + " gün eşiği",
                            STATUS_RESULT_UNKNOWN, TRIGGER_COUNTDOWN);
                }
            }
            for (Map<String, Object> r : jdbc.queryForList(SQL_CHANGE_STALE, cutoff)) {
                if (jdbc.update(SQL_CHANGE_UNKNOWN, STATUS_RESULT_UNKNOWN, r.get("id"), r.get("notified_at")) == 1) {
                    n++;
                    boolean rec = KIND_IMPROVE.equals(str(r.get("kind")));
                    saveLog("-", List.of(), (rec ? "[Site Monitor] Kuantum hazırlığı düzeldi: " : "[Site Monitor] Kuantum hazırlığı geriledi: ")
                                    + r.get("domain"), STATUS_RESULT_UNKNOWN, rec ? TRIGGER_RECOVERY : TRIGGER_REGRESSION);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi yarıda kalan bildirimleri okunamadı (sonraki turda): {}", e.toString());
        }
        // İç hedef geri sayımı ayrı tablodadır; kendi denemesi (tablo henüz yoksa diğer kısımlar etkilenmez).
        try {
            for (Map<String, Object> r : jdbc.queryForList(SQL_TCD_STALE, cutoff)) {
                if (jdbc.update(SQL_TCD_UNKNOWN, STATUS_RESULT_UNKNOWN, at, r.get("team_id"), r.get("threshold_days"),
                        r.get("claimed_at"), r.get("target_date")) == 1) {
                    n++;
                    saveLog("Takım #" + r.get("team_id"), List.of(),
                            "[Site Monitor] Kuantum geçişi iç hedef geri sayımı · " + r.get("threshold_days") + " gün eşiği",
                            STATUS_RESULT_UNKNOWN, TRIGGER_COUNTDOWN);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi iç hedef geri sayımının yarıda kalan bildirimleri okunamadı (sonraki turda): {}", e.toString());
        }
        if (n > 0) log.warn("Kuantum geçişi bildirimi: {} yarıda kalmış talep UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    // ── gönderim ──

    /** Takıma tek özet: e-posta (alıcı varsa) + takım push'u. Her karar bir {@code notification_logs} satırı. */
    Delivery sendToTeam(Long teamId, String trigger, Function<String, String> subjectFor, Function<String, MailDoc.Mail> mailFor,
                        String pushTr, String pushEn, String pushLevel, String pushName, String dedupe) {
        return sendToTeam(teamId, trigger, subjectFor, mailFor, pushTr, pushEn, pushLevel, pushName, dedupe, true, true);
    }

    /** Kanal anahtarlı biçim (paket G1 haftalık özet): kapalı kanal denenmez; e-posta kapalıysa iz "e-posta kapalı" der. */
    Delivery sendToTeam(Long teamId, String trigger, Function<String, String> subjectFor, Function<String, MailDoc.Mail> mailFor,
                        String pushTr, String pushEn, String pushLevel, String pushName, String dedupe,
                        boolean mailOn, boolean pushOn) {
        return sendToTeamDetailed(teamId, trigger, subjectFor, mailFor, pushTr, pushEn, pushLevel, pushName, dedupe,
                mailOn, pushOn).delivery();
    }

    /**
     * Ayrıntılı biçim (2026-12-24): teslim sonucuna ek olarak e-posta kodu, üye adresi sayısı ve push sayısı. Takım adresi /
     * varsayılan grubu YOKSA e-posta, takım push'unu alan (ya da alacak) aktif üyelerin kişisel adreslerine gider
     * ({@link #memberEmails}); günlük satırının alıcı adı {@code <takım> (üyeler)} der. Takım adresi varsa bugünkü yol.
     */
    TeamResult sendToTeamDetailed(Long teamId, String trigger, Function<String, String> subjectFor,
                                  Function<String, MailDoc.Mail> mailFor, String pushTr, String pushEn, String pushLevel,
                                  String pushName, String dedupe, boolean mailOn, boolean pushOn) {
        String teamName;
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
            teamName = team != null && team.getName() != null ? team.getName() : "Takım #" + teamId;
        } catch (RuntimeException ex) {
            saveLog("Takım #" + teamId, List.of(), subjectFor.apply(null), RECIPIENTS_UNREADABLE, trigger);
            return new TeamResult(Delivery.FAILED, PqcNotifyDetail.MAIL_UNREADABLE, 0, 0);
        }
        String subject = subjectFor.apply(teamName);
        if (team != null && Boolean.FALSE.equals(team.getActive())) {
            saveLog(teamName, List.of(), subject, SKIP_TEAM_INACTIVE, trigger);
            return new TeamResult(Delivery.NONE, PqcNotifyDetail.MAIL_TEAM_INACTIVE, 0, 0);
        }
        List<String> recipients;
        boolean unreadable = false;
        try {
            recipients = escalation.teamEmailsForMonitor(teamId, null);
        } catch (RuntimeException ex) {
            log.warn("Kuantum geçişi bildirimi: takım {} alıcıları okunamadı: {}", teamId, ex.toString());
            recipients = List.of();
            unreadable = true;
        }
        if (recipients == null) recipients = List.of();
        // Üye yedeği (2026-12-24): takım adresi / varsayılan grup yoksa push'u alan aktif üyelerin kişisel adresleri
        boolean toMembers = false;
        boolean membersUnreadable = false;
        if (mailOn && !unreadable && recipients.isEmpty()) {
            try {
                List<String> members = memberEmails(teamId, pushLevel);
                if (!members.isEmpty()) {
                    recipients = members;
                    toMembers = true;
                }
            } catch (RuntimeException ex) {
                log.warn("Kuantum geçişi bildirimi: takım {} üye adresleri okunamadı: {}", teamId, ex.toString());
                membersUnreadable = true;
            }
        }
        String status;
        String mailCode;
        boolean delivered = false, attempted = false;
        if (!mailOn) {
            status = SKIP_MAIL_OFF;
            mailCode = PqcNotifyDetail.MAIL_OFF;
        } else if (unreadable) {
            status = RECIPIENTS_UNREADABLE;
            mailCode = PqcNotifyDetail.MAIL_UNREADABLE;
            attempted = true;
        } else if (membersUnreadable) {
            status = MEMBERS_UNREADABLE;
            mailCode = PqcNotifyDetail.MAIL_UNREADABLE;
            attempted = true;
        } else if (recipients.isEmpty()) {
            status = SKIP_NO_RECIPIENT;
            mailCode = PqcNotifyDetail.MAIL_NO_RECIPIENT;
        } else {
            MailDoc.Mail mail = mailFor.apply(teamName);
            status = email.sendHtml(recipients.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            delivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            attempted = status == null || !status.startsWith("SKIPPED");
            mailCode = PqcNotifyDetail.mailCode(status, toMembers);
            log.info("Kuantum geçişi e-postası ({}): takım={}{} alıcı={} durum={}", trigger, teamName,
                    toMembers ? MEMBERS_SUFFIX : "", SecretMask.maskEmails(recipients), status);
        }
        int queued = 0;
        if (push != null && pushOn) {
            try {
                Map<String, Object> pr = push.enqueueTeamNoticeLocalized(teamId, trigger, pushLevel, "PQC",
                        pushName == null ? teamName : pushName, new UserPushService.LocalizedText(pushTr, pushEn), dedupe, Set.of());
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
                if (queued > 0) delivered = true;
            } catch (RuntimeException ex) {
                log.warn("Kuantum geçişi push'u kuyruğa alınamadı (takım {}): {}", teamId, ex.toString());
            }
        }
        saveLog(toMembers ? teamName + MEMBERS_SUFFIX : teamName, recipients, subject,
                (status == null ? "?" : status) + (queued > 0 ? " · push " + queued : ""), trigger);
        Delivery d = delivered ? Delivery.DELIVERED : attempted ? Delivery.FAILED : Delivery.NONE;
        return new TeamResult(d, mailCode, toMembers ? recipients.size() : 0, queued);
    }

    /**
     * Takım adresi olmayan takımda e-postanın gideceği kişisel adresler: takım push'unun hedef kitlesi
     * ({@link UserPushService#teamNoticeAudience} — rol grupları, opt-out, seviye, susturma, aile; push'u alan ya da
     * alacak kişiler) → aktif hesapların teslim edilebilir e-postası, yalnız pasif hesaplara ait adresler düşer,
     * büyük-küçük harf duyarsız tekilleştirilir, en çok {@value #MAX_MEMBER_EMAILS}. Push servisi / kullanıcı deposu yoksa
     * boş liste (bugünkü "alıcı yok"). Okuma hatası çağırana fırlar (iz "üye adresleri okunamadı" der).
     */
    List<String> memberEmails(Long teamId, String pushLevel) {
        if (push == null || appUserRepo == null || teamId == null) return List.of();
        List<String> usernames = push.teamNoticeAudience(teamId, pushLevel, PUSH_TYPE);
        if (usernames == null || usernames.isEmpty()) return List.of();
        List<String> upper = new ArrayList<>();
        Set<String> seenUser = new HashSet<>();
        for (String u : usernames) {
            if (u == null || u.isBlank()) continue;
            String k = u.trim().toUpperCase(Locale.ROOT);
            if (seenUser.add(k)) upper.add(k);
        }
        Map<String, String> emailByUser = new HashMap<>();
        for (int i = 0; i < upper.size(); i += CHUNK) {
            for (Object[] r : appUserRepo.findActiveEmailRowsByUpperUsernames(upper.subList(i, Math.min(upper.size(), i + CHUNK)))) {
                if (r == null || r.length < 2 || r[0] == null || r[1] == null) continue;
                emailByUser.put(String.valueOf(r[0]).trim().toUpperCase(Locale.ROOT), String.valueOf(r[1]).trim());
            }
        }
        List<String> out = new ArrayList<>();
        Set<String> seenMail = new HashSet<>();
        for (String k : upper) {                       // push hedef kitlesinin sırası korunur
            String e = emailByUser.get(k);
            if (e == null || !TechErrorReportSender.isDeliverable(e)) continue;
            if (inactiveGuard != null) {
                try {
                    if (inactiveGuard.isInactiveOnlyEmail(e)) continue;
                } catch (RuntimeException ex) {
                    log.debug("Kuantum geçişi üye adresi pasif denetimi okunamadı: {}", ex.toString());
                }
            }
            if (!seenMail.add(e.toLowerCase(Locale.ROOT))) continue;
            out.add(e);
            if (out.size() >= MAX_MEMBER_EMAILS) break;
        }
        return out;
    }

    void saveLog(String recipientName, Collection<String> recipients, String subject, String status, String trigger) {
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
            n.setTrigger(trigger);
            n.setEmailFrom(email.getEmailFrom());
            notificationLogRepo.save(n);
        } catch (RuntimeException e) {
            log.warn("Kuantum geçişi bildirim günlük kaydı yazılamadı: {}", e.getMessage());
        }
    }

    // ── ayarlar ──

    boolean countdownEnabled() { return safeBool(KEY_COUNTDOWN, true); }

    boolean regressionEnabled() { return safeBool(KEY_REGRESSION, true); }

    boolean recoveryEnabled() { return safeBool(KEY_RECOVERY, true); }

    private boolean safeBool(String key, boolean def) {
        try { return appSettings.getBoolean(key, def); } catch (RuntimeException e) { return def; }
    }

    private String safeString(String key, String def) {
        try {
            String v = appSettings.getString(key, def);
            return v == null ? def : v;
        } catch (RuntimeException e) { return def; }
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try {
            return systemMaintenance.notificationsMuted() || systemMaintenance.notificationsHeld();
        } catch (RuntimeException e) { return false; }
    }

    private String safeAppUrl() { return safeString("site.monitor.app.base-url", ""); }

    private static Long longOrNull(Object o) { return o instanceof Number n ? n.longValue() : null; }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
