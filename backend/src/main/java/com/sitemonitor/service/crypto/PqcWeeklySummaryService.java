package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.mail.PqcWeeklyMail;
import com.sitemonitor.service.oncall.OnCallWeeklyNoticeSlots;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Kuantum geçişi haftalık takım özeti (2026-12-12, paket G1). Takım kendisi açar (varsayılan KAPALI); gün / saat / kanal
 * takımın ayarıdır ({@code pqc_weekly_settings}). Desen = haftalık nöbet bildirimi:
 *
 * <ul>
 *   <li><b>Sahiplenme önce:</b> takım × ISO hafta başına tek satır ({@code pqc_weekly_notices}, {@code uk_pqcwn_team_week})
 *       gönderimden ÖNCE INSERT ile — iki pod / iki tur aynı haftayı iki kez göndermez.</li>
 *   <li><b>Telafi penceresi:</b> dilimden sonra dilimin İstanbul gününün sonuna kadar (en az 1 saat); pencere kaçarsa ve
 *       ayar o dilimden önce açıksa bir {@code SKIPPED / MISSED} satırı + iz.</li>
 *   <li><b>Sistem bakımı susturması:</b> sahiplenme yok, pencere içinde beklenir; pencere susturmalı kapanırsa
 *       {@code SKIPPED / MAINTENANCE} + iz.</li>
 *   <li><b>Yarıda kalan:</b> 15 dakikadan eski {@code SENDING} → {@code UNKNOWN} + bir iz, yeniden gönderilmez.</li>
 *   <li><b>Yeniden deneme:</b> yalnız {@code FAILED} (hiçbir kanal ulaşmadı), pencere içinde 10 dk arayla en çok 3 deneme.</li>
 *   <li>Her karar bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği 0). Alarm türü YOK.</li>
 * </ul>
 *
 * İçerik {@link PqcWeeklyMail}: takımın SY ∪ UG sertifikalarının seviye sayıları (Kuantum Geçişi sayfasıyla aynı önbellekli
 * liste), geçen haftaya göre değişim ({@code pqc_daily} SY kovası — yalnız UG olunan sertifikalar bu karşılaştırmada yoktur ve
 * metin bunu adetle söyler; okunamazsa söylenir, asla 0), son 7 günün
 * iyileşme / gerileme sayısı ({@code pqc_level_changes}), kalan gün ve ilk 5 kritik sertifika.
 */
@Slf4j
@Service
public class PqcWeeklySummaryService {

    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    public static final String LOCK = "pqc-weekly-summary";
    /** Bildirim tetiği — yayından sonra DEĞİŞTİRİLMEZ. */
    public static final String TRIGGER = "PQC_WEEKLY";

    public static final int DEFAULT_DAY = 1;
    public static final String DEFAULT_TIME = "09:00";

    /** Sebep kodları (kalıcı; arayüz {@code pqc.weekly.reason.<KOD>}). */
    public static final String R_NO_TEAM = "NO_TEAM";
    public static final String R_TEAM_INACTIVE = "TEAM_INACTIVE";
    public static final String R_CHANNELS_OFF = "CHANNELS_OFF";
    public static final String R_NO_CERTS = "NO_CERTS";
    public static final String R_NO_RECIPIENT = "NO_RECIPIENT";
    public static final String R_MAINTENANCE = "MAINTENANCE";
    public static final String R_MISSED = "MISSED";
    public static final String R_INTERRUPTED = "INTERRUPTED";
    public static final String R_ERROR = "ERROR";
    public static final List<String> REASONS = List.of(R_NO_TEAM, R_TEAM_INACTIVE, R_CHANNELS_OFF, R_NO_CERTS, R_NO_RECIPIENT,
            R_MAINTENANCE, R_MISSED, R_INTERRUPTED, R_ERROR);

    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String TRACE_NO_TEAM = "SKIPPED: takım yok";
    static final String TRACE_TEAM_INACTIVE = "SKIPPED: takım pasif";
    static final String TRACE_CHANNELS_OFF = "SKIPPED: kanallar kapalı (takım ayarı)";
    static final String TRACE_NO_CERTS = "SKIPPED: takımın sertifikası yok";
    static final String TRACE_MISSED = "SKIPPED: zamanı kaçırıldı — gönderilmedi";
    static final String TRACE_MAINTENANCE = "SKIPPED: sistem bakımı";
    static final String TRACE_UNKNOWN = "FAILED: sonuç bilinmiyor — gönderen pod durdu; yeniden gönderilmedi";

    static final long STALE_MS = 15L * 60 * 1000;
    static final long RETRY_GAP_MS = 10L * 60 * 1000;
    static final int MAX_ATTEMPTS = 3;
    static final int MAX_TEAMS = 2000;
    static final int KEEP_DAYS = 400;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    static final int MUTED_MEMORY_MAX = 5000;

    // ── SQL ──
    static final String SQL_ANY_ENABLED = "SELECT team_id FROM pqc_weekly_settings WHERE enabled = TRUE FETCH FIRST 1 ROWS ONLY";
    static final String SQL_ANY_STALE = "SELECT id FROM pqc_weekly_notices WHERE status = 'SENDING' AND claimed_at < ? "
            + "FETCH FIRST 1 ROWS ONLY";
    static final String SQL_ENABLED = "SELECT team_id, mail_on, push_on, send_day, send_time, since FROM pqc_weekly_settings "
            + "WHERE enabled = TRUE ORDER BY team_id FETCH FIRST " + MAX_TEAMS + " ROWS ONLY";
    static final String SQL_SETTINGS_ONE = "SELECT team_id, enabled, mail_on, push_on, send_day, send_time, since, updated_at, "
            + "updated_by FROM pqc_weekly_settings WHERE team_id = ?";
    static final String SQL_SETTINGS_INSERT = "INSERT INTO pqc_weekly_settings (team_id, enabled, mail_on, push_on, send_day, "
            + "send_time, since, updated_at, updated_by) VALUES (?, FALSE, TRUE, TRUE, ?, ?, NULL, ?, ?) ON CONFLICT DO NOTHING";
    static final String SQL_NOTICES_FOR_WEEKS = "SELECT team_id, week_key, status, reason, attempts, claimed_at, finished_at "
            + "FROM pqc_weekly_notices WHERE week_key IN (?, ?)";
    static final String SQL_CLAIM = "INSERT INTO pqc_weekly_notices (team_id, week_key, slot_at, status, reason, attempts, "
            + "claimed_at, claimed_by, finished_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    static final String SQL_RECLAIM = "UPDATE pqc_weekly_notices SET status = 'SENDING', reason = NULL, attempts = ?, "
            + "claimed_at = ?, claimed_by = ?, finished_at = NULL "
            + "WHERE team_id = ? AND week_key = ? AND status = 'FAILED' AND attempts = ? AND claimed_at = ?";
    static final String SQL_FINISH = "UPDATE pqc_weekly_notices SET status = ?, reason = ?, finished_at = ? "
            + "WHERE team_id = ? AND week_key = ? AND status = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE = "SELECT team_id, week_key, claimed_at FROM pqc_weekly_notices "
            + "WHERE status = 'SENDING' AND claimed_at < ? ORDER BY team_id FETCH FIRST 100 ROWS ONLY";
    static final String SQL_UNKNOWN = "UPDATE pqc_weekly_notices SET status = 'UNKNOWN', reason = ?, finished_at = ? "
            + "WHERE team_id = ? AND week_key = ? AND status = 'SENDING' AND claimed_at = ?";
    static final String SQL_PRUNE = "DELETE FROM pqc_weekly_notices WHERE created_at < ?";
    static final String SQL_DAILY_LATEST = "SELECT MAX(snap_day) FROM pqc_daily WHERE team_key = 0 AND snap_day <= ?";
    static final String SQL_DAILY_ROWS = "SELECT snap_day, team_key, critical_count, ready_count FROM pqc_daily "
            + "WHERE snap_day IN (?, ?) AND team_key IN (0, ?)";
    static final String SQL_CHANGES = "SELECT kind, COUNT(*) AS n FROM pqc_level_changes WHERE changed_at >= ? "
            + "AND (team_id = ? OR ug_team_id = ?) GROUP BY kind";

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final TeamRepository teamRepo;
    private final CertificateService certService;
    private final PqcNoticeService notices;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.pqc.weekly.tick-ms:60000}")
    private long tickMs = 60_000L;

    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;

    /** Susturma içinde penceresi açık olan (takım:hafta) anahtarları — pencere susturmalı kapanırsa MAINTENANCE. */
    private final Set<String> mutedWeeks = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;

    public PqcWeeklySummaryService(JdbcTemplate jdbc, AppSettingsService appSettings, TeamRepository teamRepo,
                                   CertificateService certService, PqcNoticeService notices,
                                   ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.teamRepo = teamRepo;
        this.certService = certService;
        this.notices = notices;
        this.scheduler = scheduler;
    }

    /** Test kancası. */
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() { closing = true; }

    /** Tur sonucu (testler ve günlük). */
    public record Result(int sent, int skipped, int failed, int stale, boolean muted) {
        static Result idle() { return new Result(0, 0, 0, 0, false); }
    }

    // ── zamanlama ──

    @Scheduled(initialDelayString = "${site.monitor.pqc.weekly.initial-delay-ms:90000}",
            fixedDelayString = "${site.monitor.pqc.weekly.tick-ms:60000}")
    public void scheduledTick() {
        if (closing) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        if (!anyWork(Instant.now())) return;
        Runnable body = () -> {
            try {
                s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now()));
            } catch (RuntimeException e) {
                log.warn("Kuantum haftalık özet turu başarısız (sonraki turda yeniden): {}", e.toString());
            }
        };
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(10_000L, tickMs), body))) body.run();
    }

    /** Ucuz ön kapı: açık takım ya da yarıda kalan talep yoksa kilit / yan iş yok. Okuma hatası → çalış. */
    boolean anyWork(Instant now) {
        try {
            if (!jdbc.queryForList(SQL_ANY_ENABLED).isEmpty()) return true;
            return !jdbc.queryForList(SQL_ANY_STALE, iso(now.minusMillis(STALE_MS))).isEmpty();
        } catch (RuntimeException e) {
            return true;
        }
    }

    private boolean stopping() {
        if (closing) return true;
        SchedulerService s = scheduler.getIfAvailable();
        return s != null && s.sideJobsStopping();
    }

    /** Kilit altında bir tur. */
    public Result runOnce(Instant now) {
        int stale = expireStale(now);
        prune(now);
        List<Map<String, Object>> enabled;
        try {
            enabled = jdbc.queryForList(SQL_ENABLED);
        } catch (RuntimeException e) {
            log.warn("Kuantum haftalık özet ayarları okunamadı (sonraki turda): {}", e.toString());
            return new Result(0, 0, 0, stale, false);
        }
        if (enabled.isEmpty()) return new Result(0, 0, 0, stale, false);
        List<String> weekKeys = OnCallWeeklyNoticeSlots.candidateWeekKeys(now);
        Map<String, Map<String, Object>> existing = new HashMap<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList(SQL_NOTICES_FOR_WEEKS, weekKeys.get(0), weekKeys.get(1))) {
                existing.put(r.get("team_id") + ":" + r.get("week_key"), r);
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum haftalık özet kayıtları okunamadı (sonraki turda): {}", e.toString());
            return new Result(0, 0, 0, stale, false);
        }
        boolean muted = muted();
        Lazy<List<CertificateDto>> certs = new Lazy<>(() -> certService.getAllLatestForTeams(null));
        DailyContext daily = new DailyContext(now);
        int sent = 0, skipped = 0, failed = 0;
        for (Map<String, Object> r : enabled) {
            if (stopping()) break;
            Long teamId = longOrNull(r.get("team_id"));
            if (teamId == null) continue;
            OnCallWeeklyNoticeSlots.Settings st = settingsOf(r);
            Instant since = OnCallWeeklyNoticeSlots.parseIso(str(r.get("since")));
            for (Instant slot : OnCallWeeklyNoticeSlots.candidates(now, st.day(), st.time())) {
                if (now.isBefore(slot)) continue;
                String week = OnCallWeeklyNoticeSlots.weekKey(slot);
                String key = teamId + ":" + week;
                Instant end = OnCallWeeklyNoticeSlots.catchUpEnd(slot);
                Map<String, Object> row = existing.get(key);
                if (row != null) {
                    if (!muted && now.isBefore(end) && retryable(row, now)) {
                        int attempt = intOr(row.get("attempts"), 1) + 1;
                        String claimedAt = iso(now);
                        if (jdbc.update(SQL_RECLAIM, attempt, claimedAt, instance(), teamId, week, intOr(row.get("attempts"), 1),
                                str(row.get("claimed_at"))) == 1) {
                            String out = send(teamId, st, week, attempt, claimedAt, now, certs, daily);
                            if (ST_SENT.equals(out)) sent++; else if (ST_FAILED.equals(out)) failed++; else skipped++;
                        }
                    }
                    mutedWeeks.remove(key);
                    continue;
                }
                if (!now.isBefore(end)) {
                    // pencere kapandı, satır yok: ayar dilimden önce açıksa iz bırak (susturma içinde açık kaldıysa bakım)
                    boolean wasMuted = mutedWeeks.remove(key);
                    if (since != null && since.isAfter(slot)) continue;
                    String reason = wasMuted || muted ? R_MAINTENANCE : R_MISSED;
                    if (insertFinal(teamId, week, slot, reason, now)) {
                        notices.saveLog(teamName(teamId), List.of(), subjectStub(teamId),
                                R_MAINTENANCE.equals(reason) ? TRACE_MAINTENANCE : TRACE_MISSED, TRIGGER);
                        skipped++;
                    }
                    continue;
                }
                if (muted) {
                    if (mutedWeeks.size() < MUTED_MEMORY_MAX) mutedWeeks.add(key);
                    continue;
                }
                if (!st.mail() && !st.push()) {
                    if (insertFinal(teamId, week, slot, R_CHANNELS_OFF, now)) {
                        notices.saveLog(teamName(teamId), List.of(), subjectStub(teamId), TRACE_CHANNELS_OFF, TRIGGER);
                        skipped++;
                    }
                    continue;
                }
                String claimedAt = iso(now);
                if (!claim(teamId, week, slot, claimedAt, now)) continue;   // başka pod / tur aldı
                String out = send(teamId, st, week, 1, claimedAt, now, certs, daily);
                if (ST_SENT.equals(out)) sent++; else if (ST_FAILED.equals(out)) failed++; else skipped++;
            }
        }
        return new Result(sent, skipped, failed, stale, muted);
    }

    public static boolean retryable(Map<String, Object> row, Instant now) {
        if (!ST_FAILED.equals(str(row.get("status")))) return false;
        if (intOr(row.get("attempts"), 1) >= MAX_ATTEMPTS) return false;
        Instant claimed = OnCallWeeklyNoticeSlots.parseIso(str(row.get("claimed_at")));
        return claimed == null || !now.isBefore(claimed.plusMillis(RETRY_GAP_MS));
    }

    /** Sahiplenilmiş haftayı gönderir; dönüş = son durum (SENT / SKIPPED / FAILED). */
    String send(Long teamId, OnCallWeeklyNoticeSlots.Settings st, String week, int attempt, String claimedAt, Instant now,
                Lazy<List<CertificateDto>> certs, DailyContext daily) {
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
        } catch (RuntimeException e) {
            notices.saveLog("Takım #" + teamId, List.of(), subjectStub(teamId), PqcNoticeService.RECIPIENTS_UNREADABLE, TRIGGER);
            return finish(teamId, week, claimedAt, ST_FAILED, R_ERROR, now);
        }
        if (team == null) {
            notices.saveLog("Takım #" + teamId, List.of(), subjectStub(teamId), TRACE_NO_TEAM, TRIGGER);
            return finish(teamId, week, claimedAt, ST_SKIPPED, R_NO_TEAM, now);
        }
        String name = team.getName() == null ? "Takım #" + teamId : team.getName();
        if (Boolean.FALSE.equals(team.getActive())) {
            notices.saveLog(name, List.of(), subjectStub(teamId), TRACE_TEAM_INACTIVE, TRIGGER);
            return finish(teamId, week, claimedAt, ST_SKIPPED, R_TEAM_INACTIVE, now);
        }
        try {
            List<CertificateDto> rows = certs.get();
            if (rows == null) throw new IllegalStateException("liste yok");
            PqcWeeklyMail.Summary sum = summarize(teamId, rows, now, daily);
            if (sum.total() == 0) {
                notices.saveLog(name, List.of(), PqcWeeklyMail.subject(name, sum, false), TRACE_NO_CERTS, TRIGGER);
                return finish(teamId, week, claimedAt, ST_SKIPPED, R_NO_CERTS, now);
            }
            String appUrl = safeAppUrl();
            PqcNoticeService.Delivery d = notices.sendToTeam(teamId, TRIGGER,
                    n -> PqcWeeklyMail.subject(n, sum, false),
                    n -> PqcWeeklyMail.build(n, sum, appUrl, false),
                    PqcWeeklyMail.push(sum, false), PqcWeeklyMail.push(sum, true),
                    "WARNING", null, "pqc-wk:" + teamId + ":" + week + (attempt > 1 ? ":r" + attempt : ""),
                    st.mail(), st.push());
            return switch (d) {
                case DELIVERED -> finish(teamId, week, claimedAt, ST_SENT, null, now);
                case FAILED -> finish(teamId, week, claimedAt, ST_FAILED, R_ERROR, now);
                case NONE -> finish(teamId, week, claimedAt, ST_SKIPPED, R_NO_RECIPIENT, now);
            };
        } catch (RuntimeException e) {
            log.warn("Kuantum haftalık özeti hazırlanamadı (takım {}): {}", teamId, e.toString());
            notices.saveLog(name, List.of(), subjectStub(teamId),
                    "FAILED: özet hazırlanamadı (" + e.getClass().getSimpleName() + ")", TRIGGER);
            return finish(teamId, week, claimedAt, ST_FAILED, R_ERROR, now);
        }
    }

    // ── içerik ──

    /** Takımın (SY ∪ UG) özeti. Liste Kuantum Geçişi sayfasıyla aynı önbellekli kaynak. */
    PqcWeeklyMail.Summary summarize(Long teamId, List<CertificateDto> rows, Instant now, DailyContext daily) {
        Map<String, Integer> levels = new LinkedHashMap<>();
        for (String l : PqcReadiness.LEVELS) levels.put(l, 0);
        List<CertificateDto> critical = new ArrayList<>();
        int total = 0, ugOnly = 0;
        for (CertificateDto d : rows) {
            if (d == null || !owns(d, teamId)) continue;
            total++;
            if (!teamId.equals(d.getTeamId())) ugOnly++;   // takım bu sertifikada yalnız UG — günlük geçmişte (SY kovası) yok
            String level = d.getPqcLevel() == null || !levels.containsKey(d.getPqcLevel()) ? PqcReadiness.UNKNOWN : d.getPqcLevel();
            levels.merge(level, 1, Integer::sum);
            if (PqcReadiness.CRITICAL.equals(level)) critical.add(d);
        }
        critical.sort(Comparator.comparing((CertificateDto d) -> d.getTier() == null ? Integer.MAX_VALUE : d.getTier())
                .thenComparing(d -> d.getDomain() == null ? "" : d.getDomain()));
        List<PqcWeeklyMail.Row> top = critical.stream().limit(PqcWeeklyMail.TOP)
                .map(d -> new PqcWeeklyMail.Row(d.getDomain(), d.getPort(), d.getTier(), caOf(d))).toList();
        Integer improved = null, regressed = null;
        try {
            int imp = 0, reg = 0;
            for (Map<String, Object> r : jdbc.queryForList(SQL_CHANGES, iso(now.minusSeconds(7L * 86_400)), teamId, teamId)) {
                int n = r.get("n") instanceof Number num ? num.intValue() : 0;
                if (PqcNoticeService.KIND_IMPROVE.equals(str(r.get("kind")))) imp += n;
                else if (PqcNoticeService.KIND_REGRESS.equals(str(r.get("kind")))) reg += n;
            }
            improved = imp;
            regressed = reg;
        } catch (RuntimeException e) {
            log.warn("Kuantum haftalık özeti: seviye değişiklikleri okunamadı (takım {}): {}", teamId, e.toString());
        }
        // Değişim günlük geçmişin SY kovasından; seviye sayıları SY ∪ UG — yalnız UG olunan sertifika adedi metinde söylenir.
        PqcWeeklyMail.Delta delta = daily.delta(teamId);
        if (delta.ok()) delta = delta.withUgOnly(ugOnly);
        return new PqcWeeklyMail.Summary(levels, total, PqcNoticeRules.daysLeft(now), delta, improved, regressed, top);
    }

    static boolean owns(CertificateDto d, Long teamId) {
        List<Long> owners = d.getOwnerTeamIds();
        if (owners != null && !owners.isEmpty()) return owners.contains(teamId);
        return teamId.equals(d.getTeamId());
    }

    private static String caOf(CertificateDto d) {
        List<String> subj = d.pqcCaSubjectsValue();
        if (subj != null && !subj.isEmpty() && subj.get(0) != null) return subj.get(0);
        return d.getIssuer();
    }

    /** Günlük görüntü bağlamı: tur başına en son gün bir kez okunur; takım başına iki gün. */
    final class DailyContext {
        private final Instant now;
        private boolean loaded;
        private String latest;
        private boolean unreadable;

        DailyContext(Instant now) { this.now = now; }

        PqcWeeklyMail.Delta delta(Long teamId) {
            if (!loaded) {
                loaded = true;
                try {
                    latest = jdbc.queryForObject(SQL_DAILY_LATEST, String.class,
                            OnCallWeeklyNoticeSlots.localDate(now).toString());
                } catch (RuntimeException e) {
                    unreadable = true;
                    log.warn("Kuantum haftalık özeti: günlük geçmiş okunamadı: {}", e.toString());
                }
            }
            if (unreadable) return PqcWeeklyMail.Delta.unreadable();
            if (latest == null) return PqcWeeklyMail.Delta.none();
            String prev;
            try {
                prev = LocalDate.parse(latest).minusDays(7).toString();
            } catch (RuntimeException e) {
                return PqcWeeklyMail.Delta.none();
            }
            Map<String, int[]> org = new HashMap<>(), team = new HashMap<>();
            try {
                for (Map<String, Object> r : jdbc.queryForList(SQL_DAILY_ROWS, latest, prev, teamId)) {
                    int[] v = {intOr(r.get("critical_count"), 0), intOr(r.get("ready_count"), 0)};
                    long key = r.get("team_key") instanceof Number n ? n.longValue() : -99;
                    (key == 0 ? org : team).put(str(r.get("snap_day")), v);
                }
            } catch (RuntimeException e) {
                log.warn("Kuantum haftalık özeti: günlük geçmiş okunamadı (takım {}): {}", teamId, e.toString());
                return PqcWeeklyMail.Delta.unreadable();
            }
            if (!org.containsKey(latest) || !org.containsKey(prev)) return PqcWeeklyMail.Delta.none();
            int[] now0 = team.getOrDefault(latest, new int[] {0, 0});
            int[] prev0 = team.getOrDefault(prev, new int[] {0, 0});
            return new PqcWeeklyMail.Delta("ok", now0[0], prev0[0], now0[1], prev0[1]);
        }
    }

    // ── ayarlar (görünüm + yazım) ──

    /** Ayar görünümü; satır yoksa varsayılanlar (kapalı). */
    public record View(long teamId, boolean enabled, boolean mail, boolean push, int day, String time, String updatedAt,
                       String updatedBy) {
        public OnCallWeeklyNoticeSlots.Settings settings() {
            return new OnCallWeeklyNoticeSlots.Settings(enabled, mail, push, day, time);
        }
    }

    /** Yalnız gönderilen alanlar (null = değişmez). */
    public record Patch(Boolean enabled, Boolean mail, Boolean push, Integer day, String time) { }

    public View view(long teamId) {
        List<Map<String, Object>> rows = jdbc.queryForList(SQL_SETTINGS_ONE, teamId);
        return rows.isEmpty() ? defaults(teamId) : viewOf(rows.get(0));
    }

    /** Birden çok takımın ayarı ve son haftalık kaydı (ekran) — iki sorgu. */
    public Map<Long, View> views(Collection<Long> teamIds) {
        Map<Long, View> out = new LinkedHashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        List<Long> ids = new ArrayList<>(teamIds);
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            String in = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            for (Map<String, Object> r : jdbc.queryForList("SELECT team_id, enabled, mail_on, push_on, send_day, send_time, since, "
                    + "updated_at, updated_by FROM pqc_weekly_settings WHERE team_id IN (" + in + ")", chunk.toArray())) {
                View v = viewOf(r);
                out.put(v.teamId(), v);
            }
        }
        for (Long id : ids) out.putIfAbsent(id, defaults(id));
        return out;
    }

    /** Takımların aday haftalarındaki kayıtları ("son sonuç" ve sıradaki gönderim). */
    public Map<Long, List<Map<String, Object>>> recentNotices(Collection<Long> teamIds, Instant now) {
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        List<String> keys = OnCallWeeklyNoticeSlots.nextWeekKeys(now);
        List<Long> ids = new ArrayList<>(teamIds);
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            List<Object> args = new ArrayList<>(keys);
            args.addAll(chunk);
            String in = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            for (Map<String, Object> r : jdbc.queryForList("SELECT team_id, week_key, status, reason, attempts, claimed_at, "
                    + "finished_at FROM pqc_weekly_notices WHERE week_key IN (?, ?, ?, ?) AND team_id IN (" + in + ") "
                    + "ORDER BY week_key", args.toArray())) {
                Long t = longOrNull(r.get("team_id"));
                if (t != null) out.computeIfAbsent(t, k -> new ArrayList<>()).add(r);
            }
        }
        return out;
    }

    /** Hafta bitti mi (gönderildi / atlandı / yeniden denenmeyecek)? Sıradaki gönderim hesabı için. */
    public static boolean weekDone(Map<String, Object> row, Instant now) {
        return row != null && !retryable(row, now);
    }

    /**
     * Ayarı yazar (yalnız değişen sütunlar, hedefli UPDATE). Dönüş = değişen alan adları (boş = hiçbir şey yazılmadı).
     * Doğrulama çağıranda (denetleyici) yapılır.
     */
    public List<String> save(long teamId, Patch p, String actor, Instant now) {
        String at = iso(now);
        jdbc.update(SQL_SETTINGS_INSERT, teamId, DEFAULT_DAY, DEFAULT_TIME, at, clip(actor, 200));
        View cur = view(teamId);
        List<String> changed = new ArrayList<>();
        if (p.enabled() != null && p.enabled() != cur.enabled()) {
            jdbc.update("UPDATE pqc_weekly_settings SET enabled = ? WHERE team_id = ?", p.enabled(), teamId);
            changed.add("enabled");
        }
        if (p.mail() != null && p.mail() != cur.mail()) {
            jdbc.update("UPDATE pqc_weekly_settings SET mail_on = ? WHERE team_id = ?", p.mail(), teamId);
            changed.add("mail");
        }
        if (p.push() != null && p.push() != cur.push()) {
            jdbc.update("UPDATE pqc_weekly_settings SET push_on = ? WHERE team_id = ?", p.push(), teamId);
            changed.add("push");
        }
        if (p.day() != null && p.day() != cur.day()) {
            jdbc.update("UPDATE pqc_weekly_settings SET send_day = ? WHERE team_id = ?", p.day(), teamId);
            changed.add("day");
        }
        if (p.time() != null && !p.time().equals(cur.time())) {
            jdbc.update("UPDATE pqc_weekly_settings SET send_time = ? WHERE team_id = ?", p.time(), teamId);
            changed.add("time");
        }
        if (changed.isEmpty()) return changed;
        boolean scheduleMoved = changed.contains("enabled") || changed.contains("day") || changed.contains("time");
        if (scheduleMoved) jdbc.update("UPDATE pqc_weekly_settings SET since = ? WHERE team_id = ?", at, teamId);
        jdbc.update("UPDATE pqc_weekly_settings SET updated_at = ?, updated_by = ? WHERE team_id = ?", at, clip(actor, 200), teamId);
        return changed;
    }

    private static View defaults(long teamId) {
        return new View(teamId, false, true, true, DEFAULT_DAY, DEFAULT_TIME, null, null);
    }

    private static View viewOf(Map<String, Object> r) {
        long id = r.get("team_id") instanceof Number n ? n.longValue() : 0L;
        Integer day = r.get("send_day") instanceof Number n ? n.intValue() : null;
        String time = str(r.get("send_time"));
        return new View(id, Boolean.TRUE.equals(r.get("enabled")), !Boolean.FALSE.equals(r.get("mail_on")),
                !Boolean.FALSE.equals(r.get("push_on")),
                OnCallWeeklyNoticeSlots.validDay(day) ? day : DEFAULT_DAY,
                OnCallWeeklyNoticeSlots.validTime(time) ? time : DEFAULT_TIME, str(r.get("updated_at")), str(r.get("updated_by")));
    }

    private static OnCallWeeklyNoticeSlots.Settings settingsOf(Map<String, Object> r) {
        Integer day = r.get("send_day") instanceof Number n ? n.intValue() : null;
        String time = str(r.get("send_time"));
        return new OnCallWeeklyNoticeSlots.Settings(true, !Boolean.FALSE.equals(r.get("mail_on")),
                !Boolean.FALSE.equals(r.get("push_on")),
                OnCallWeeklyNoticeSlots.validDay(day) ? day : DEFAULT_DAY,
                OnCallWeeklyNoticeSlots.validTime(time) ? time : DEFAULT_TIME);
    }

    // ── satır yazımları ──

    boolean claim(Long teamId, String week, Instant slot, String claimedAt, Instant now) {
        try {
            return jdbc.update(SQL_CLAIM, teamId, week, iso(slot), ST_SENDING, null, 1, claimedAt, instance(), null, iso(now)) == 1;
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
    }

    boolean insertFinal(Long teamId, String week, Instant slot, String reason, Instant now) {
        String at = iso(now);
        try {
            return jdbc.update(SQL_CLAIM, teamId, week, iso(slot), ST_SKIPPED, reason, 0, at, instance(), at, at) == 1;
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
    }

    private String finish(Long teamId, String week, String claimedAt, String status, String reason, Instant now) {
        for (int i = 0; i < 2; i++) {
            try {
                jdbc.update(SQL_FINISH, status, reason, iso(now), teamId, week, claimedAt);
                return status;
            } catch (RuntimeException e) {
                log.warn("Kuantum haftalık özet sonucu yazılamadı (takım {}, {}): {}", teamId, week, e.toString());
            }
        }
        return status;
    }

    /** 15 dakikadan eski SENDING → UNKNOWN + bir iz (koşullu UPDATE'i kazanan pod yazar). Yeniden gönderilmez. */
    int expireStale(Instant now) {
        int n = 0;
        try {
            for (Map<String, Object> r : jdbc.queryForList(SQL_STALE, iso(now.minusMillis(STALE_MS)))) {
                Long team = longOrNull(r.get("team_id"));
                if (jdbc.update(SQL_UNKNOWN, R_INTERRUPTED, iso(now), team, r.get("week_key"), r.get("claimed_at")) == 1) {
                    n++;
                    notices.saveLog(team == null ? "-" : teamName(team), List.of(), subjectStub(team), TRACE_UNKNOWN, TRIGGER);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum haftalık özet yarıda kalan kayıtları okunamadı (sonraki turda): {}", e.toString());
        }
        if (n > 0) log.warn("Kuantum haftalık özeti: {} yarıda kalmış talep UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    private void prune(Instant now) {
        try {
            jdbc.update(SQL_PRUNE, iso(now.minusSeconds(KEEP_DAYS * 86_400L)));
        } catch (RuntimeException e) {
            log.debug("Kuantum haftalık özet budaması yapılamadı: {}", e.toString());
        }
    }

    // ── yardımcılar ──

    private String teamName(Long teamId) {
        try {
            Team t = teamRepo.findById(teamId).orElse(null);
            return t != null && t.getName() != null ? t.getName() : "Takım #" + teamId;
        } catch (RuntimeException e) {
            return "Takım #" + teamId;
        }
    }

    private static String subjectStub(Long teamId) {
        return "[Site Monitor] Haftalık kuantum özeti" + (teamId == null ? "" : " · takım #" + teamId);
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try {
            return systemMaintenance.notificationsMuted() || systemMaintenance.notificationsHeld();
        } catch (RuntimeException e) { return false; }
    }

    private String safeAppUrl() {
        try {
            String v = appSettings.getString("site.monitor.app.base-url", "");
            return v == null ? "" : v;
        } catch (RuntimeException e) { return ""; }
    }

    private static String instance() {
        try {
            return clip(SchedulerService.instanceId(), 100);
        } catch (RuntimeException e) {
            return "?";
        }
    }

    static String iso(Instant at) { return OnCallWeeklyNoticeSlots.iso(at); }

    private static Long longOrNull(Object o) { return o instanceof Number n ? n.longValue() : null; }

    private static int intOr(Object o, int def) { return o instanceof Number n ? n.intValue() : def; }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }

    /** Tembel, tur başına tek okuma (yalnız sırası gelen takım varsa sertifika listesi okunur). */
    static final class Lazy<T> {
        private final Supplier<T> loader;
        private boolean done;
        private T value;
        private RuntimeException error;

        Lazy(Supplier<T> loader) { this.loader = loader; }

        T get() {
            if (!done) {
                done = true;
                try { value = loader.get(); } catch (RuntimeException e) { error = e; }
            }
            if (error != null) throw error;
            return value;
        }
    }
}
