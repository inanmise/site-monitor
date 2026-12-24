package com.sitemonitor.service.access;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.adsync.UserLifecycleSettings;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.TeamAccessExpiryMail;
import com.sitemonitor.service.schedule.SideJob;
import com.sitemonitor.service.userlife.DirectoryModel;
import com.sitemonitor.service.userlife.UserLifecycleQueries;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Süresi yaklaşan erişim paylaşımı hatırlatması (Y2, 2026-12-03; VARSAYILAN KAPALI — kapalı = bugünkü davranış, tık tek bellek
 * okuması). Her gün {@value #CRON} (İstanbul) tetiği, yan iş koşucusunda, {@code scheduler_lock} {@value #NAME} + küme cron
 * turu altında:
 * <ol>
 *   <li>Süresi 7 gün içinde dolan CANLI paylaşımlar okunur (en çok {@value #MAX_ROWS});</li>
 *   <li>Aşama: kalan İstanbul günü ≤ 7 ve &gt; 1 → "7", ≤ 1 → "1". Her paylaşım × aşama BİR KEZ, gönderimden ÖNCE koşullu
 *       UPDATE ile sahiplenilir ({@code expiry_notice_<aşama>_for = expires_at}; süre uzatılırsa yeni tarih için yeniden);</li>
 *   <li>Alıcı: sahip takımın yöneticileri (lider / takım yöneticisi / AD müdürü — global yöneticiler hariç) ve KİŞİ
 *       paylaşımında alan kişi; adres başı TEK özet posta (aynı adresi paylaşan hesapların satırları birleşir); her karar bir
 *       {@code notification_logs} satırı (tetik
 *       {@value #TRIGGER}); sistem bakımı susturması → satır YOK sahiplenilmez, SKIPPED izi (aşama penceresi sürerse ertesi
 *       gün gider).</li>
 * </ol>
 */
@Slf4j
@Service
public class TeamAccessExpiryNoticeService {

    /** Kilit / cron turu / yan iş adı — KALICI. */
    public static final String NAME = "team-access-expiry-notice";
    public static final String TRIGGER = "TEAM_ACCESS_EXPIRY";
    static final String CRON = "0 10 9 * * *";
    static final String ZONE = "Europe/Istanbul";
    static final int MAX_ROWS = 2000;
    static final ZoneId IST = ZoneId.of(ZONE);
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    public record Result(int grants, int claimed, int mails, int skipped) { }

    private final AppSettingsService settings;
    private final NamedParameterJdbcTemplate jdbc;
    private final UserLifecycleQueries q;
    private final EmailNotificationService email;
    private final NotificationLogRepository logs;
    private SchedulerService scheduler;
    private SystemMaintenanceService maintenance;
    private Clock clock = Clock.systemUTC();

    public TeamAccessExpiryNoticeService(AppSettingsService settings, JdbcTemplate jdbc, UserLifecycleQueries q,
                                         EmailNotificationService email, NotificationLogRepository logs) {
        this.settings = settings;
        this.jdbc = new NamedParameterJdbcTemplate(com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(jdbc, 10));
        this.q = q;
        this.email = email;
        this.logs = logs;
    }

    @Autowired(required = false)
    void setScheduler(@Lazy SchedulerService scheduler) { this.scheduler = scheduler; }

    @Autowired(required = false)
    void setMaintenance(@Lazy SystemMaintenanceService maintenance) { this.maintenance = maintenance; }

    void setClock(Clock clock) { this.clock = clock; }

    @Scheduled(cron = CRON, zone = ZONE)
    public void tick() {
        if (!settings.getBoolean(UserLifecycleSettings.KEY_GRANT_NOTICE, false)) return;
        Runnable body = this::runLocked;
        SideJob job = SideJob.cron(NAME, true, NAME, CRON, ZONE, null, body);
        if (scheduler == null || !scheduler.offloadSideJob(job)) body.run();
    }

    void runLocked() {
        if (scheduler == null) {
            run();
            return;
        }
        scheduler.runWithSchedulerLock(NAME, () -> {
            if (!scheduler.claimItemProtectedCronRound(NAME, CRON, ZONE)) return;
            run();
        });
    }

    record Candidate(long id, long ownerTeamId, String granteeType, Long granteeTeamId, Long granteeUserId, String level,
                     String expiresAt, String notice7For, String notice1For) { }

    /** Bir tur (kilit çağıranda); testler doğrudan çağırır. Ayar kapalıysa hiçbir şey okumaz. */
    public Result run() {
        if (!settings.getBoolean(UserLifecycleSettings.KEY_GRANT_NOTICE, false)) return new Result(0, 0, 0, 0);
        Instant now = Instant.now(clock);
        List<Candidate> rows = jdbc.query("SELECT id, owner_team_id, grantee_type, grantee_team_id, grantee_user_id, access_level, "
                        + "expires_at, expiry_notice_7_for, expiry_notice_1_for FROM team_access_grants "
                        + "WHERE expires_at IS NOT NULL AND expires_at > :now AND expires_at <= :horizon ORDER BY id LIMIT :lim",
                new MapSqlParameterSource().addValue("now", ISO.format(now))
                        .addValue("horizon", ISO.format(now.plus(8, ChronoUnit.DAYS))).addValue("lim", MAX_ROWS),
                (rs, i) -> new Candidate(rs.getLong("id"), rs.getLong("owner_team_id"), rs.getString("grantee_type"),
                        UserLifecycleQueries.longOrNull(rs, "grantee_team_id"), UserLifecycleQueries.longOrNull(rs, "grantee_user_id"),
                        rs.getString("access_level"), rs.getString("expires_at"), rs.getString("expiry_notice_7_for"),
                        rs.getString("expiry_notice_1_for")));
        if (rows.isEmpty()) return new Result(0, 0, 0, 0);
        LocalDate today = LocalDate.ofInstant(now, IST);
        boolean muted = muted();
        DirectoryModel dir = DirectoryModel.load(q);
        // Alıcı → satırlar (yönetici görünümü / alan kişi görünümü ayrı)
        Map<Long, List<TeamAccessExpiryMail.Row>> forManager = new LinkedHashMap<>();
        Map<Long, List<TeamAccessExpiryMail.Row>> forGrantee = new LinkedHashMap<>();
        int claimed = 0, skipped = 0;
        for (Candidate c : rows) {
            String stage = stageOf(c.expiresAt(), today);
            if (stage == null) continue;
            String already = "7".equals(stage) ? c.notice7For() : c.notice1For();
            if (c.expiresAt().equals(already)) continue;
            var owner = dir.teams().get(c.ownerTeamId());
            if (owner == null || !owner.active()) continue;                 // paylaşım uygulanmıyor
            if (muted) {
                skipped++;
                continue;                                                    // sahiplenilmez → pencere sürerse ertesi gün
            }
            if (claim(c.id(), stage, c.expiresAt()) != 1) continue;          // başka pod / tur
            claimed++;
            LocalDate day = istanbulDay(c.expiresAt());
            long left = day == null ? 0 : ChronoUnit.DAYS.between(today, day);
            String grantee = granteeText(dir, c);
            TeamAccessExpiryMail.Row row = new TeamAccessExpiryMail.Row(owner.name(), grantee, c.level(),
                    day == null ? null : day.toString(), Math.max(0, left));
            for (Long m : dir.scopedManagersOf(c.ownerTeamId())) forManager.computeIfAbsent(m, k -> new ArrayList<>()).add(row);
            if ("USER".equals(c.granteeType()) && c.granteeUserId() != null) {
                forGrantee.computeIfAbsent(c.granteeUserId(), k -> new ArrayList<>()).add(row);
            }
        }
        if (muted && skipped > 0) {
            saveLog("-", "", "[Site Monitor] Erişim paylaşımı süresi doluyor", "TEAM_MANAGER", "SKIPPED: sistem bakımı (" + skipped
                    + " paylaşım)");
        }
        String base = settings.getString("site.monitor.app.base-url", "");
        // Alıcılar görünüm × adres başına BİRLEŞTİRİLİR: aynı adresi paylaşan iki hesap (aynı kişinin iki hesabı, farklı takımları
        // yönetiyor) tek posta alır ve ikinci hesabın satırları düşmez; aynı paylaşım iki kez yazılmaz.
        Map<String, Target> targets = new LinkedHashMap<>();
        for (var en : forManager.entrySet()) collect(targets, dir.user(en.getKey()), en.getValue(), false);
        for (var en : forGrantee.entrySet()) collect(targets, dir.user(en.getKey()), en.getValue(), true);
        int mails = 0;
        for (Target t : targets.values()) mails += send(t.to, t.rows, t.asGrantee, base) ? 1 : 0;
        if (claimed > 0) log.info("Erişim paylaşımı süre hatırlatması: {} paylaşım, {} posta", claimed, mails);
        return new Result(rows.size(), claimed, mails, skipped);
    }

    /** Bir adrese (görünüm başına) giden tek posta: ilk hesabın adıyla, tüm hesapların satırları (aynı satır bir kez). */
    private static final class Target {
        final UserRow to;
        final boolean asGrantee;
        final List<TeamAccessExpiryMail.Row> rows = new ArrayList<>();
        final Set<TeamAccessExpiryMail.Row> seenRows = Collections.newSetFromMap(new IdentityHashMap<>());

        Target(UserRow to, boolean asGrantee) {
            this.to = to;
            this.asGrantee = asGrantee;
        }

        void add(List<TeamAccessExpiryMail.Row> more) {
            for (TeamAccessExpiryMail.Row r : more) if (seenRows.add(r)) rows.add(r);
        }
    }

    /** Gönderilebilir alıcıyı adres başına toplar; gönderilemeyen (yok / pasif / adressiz) hemen iz bırakır. */
    private void collect(Map<String, Target> targets, UserRow to, List<TeamAccessExpiryMail.Row> rows, boolean asGrantee) {
        String role = asGrantee ? "GRANTEE" : "TEAM_MANAGER";
        String subject = TeamAccessExpiryMail.subject(rows);
        if (to == null) {
            saveLog("-", "", subject, role, "SKIPPED: kullanıcı yok");
            return;
        }
        if (!to.active()) {
            saveLog(to.name(), to.email(), subject, role, "SKIPPED: pasif kullanıcı");
            return;
        }
        String addr = to.email() == null ? "" : to.email().strip();
        if (addr.isBlank()) {
            saveLog(to.name(), "", subject, role, "SKIPPED: e-posta adresi yok");
            return;
        }
        targets.computeIfAbsent(role + ":" + addr.toLowerCase(Locale.ROOT), k -> new Target(to, asGrantee)).add(rows);
    }

    private boolean send(UserRow to, List<TeamAccessExpiryMail.Row> rows, boolean asGrantee, String base) {
        String role = asGrantee ? "GRANTEE" : "TEAM_MANAGER";
        String subject = TeamAccessExpiryMail.subject(rows);
        String addr = to.email().strip();
        String status;
        try {
            MailDoc.Mail mail = TeamAccessExpiryMail.build(to.name(), rows, asGrantee, base);
            String st = email.sendHtml(new String[] {addr}, null, subject, mail.html(), mail.text(), null, false, null);
            status = st == null ? "FAILED: yanıt yok" : st;
        } catch (RuntimeException e) {
            // Ham istisna metni (sunucu / SMTP ayrıntısı) günlüğe yazılmaz — yalnız sınıf adı.
            status = "FAILED: " + e.getClass().getSimpleName();
        }
        saveLog(to.name(), addr, subject, role, status);
        return status.startsWith("SENT") || status.startsWith("QUEUED");
    }

    int claim(long id, String stage, String expiresAt) {
        String col = "7".equals(stage) ? "expiry_notice_7_for" : "expiry_notice_1_for";
        return jdbc.update("UPDATE team_access_grants SET " + col + " = :exp WHERE id = :id AND expires_at = :exp "
                        + "AND (" + col + " IS NULL OR " + col + " <> :exp)",
                new MapSqlParameterSource().addValue("id", id).addValue("exp", expiresAt));
    }

    /** Aşama: kalan İstanbul günü ≤ 1 → "1"; ≤ 7 → "7"; aksi null. Süresi geçmiş → null. */
    static String stageOf(String expiresAt, LocalDate today) {
        LocalDate day = istanbulDay(expiresAt);
        if (day == null) return null;
        long left = ChronoUnit.DAYS.between(today, day);
        if (left < 0) return null;
        if (left <= 1) return "1";
        if (left <= 7) return "7";
        return null;
    }

    static LocalDate istanbulDay(String utcIso) {
        if (utcIso == null || utcIso.length() < 19) return null;
        try {
            return LocalDateTime.parse(utcIso.substring(0, 19)).atOffset(ZoneOffset.UTC).atZoneSameInstant(IST).toLocalDate();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String granteeText(DirectoryModel dir, Candidate c) {
        if ("TEAM".equals(c.granteeType())) {
            String n = dir.teamName(c.granteeTeamId());
            return (n == null ? "Takım #" + c.granteeTeamId() : n) + " (takım)";
        }
        UserRow u = dir.user(c.granteeUserId());
        return u == null ? "Silinmiş kullanıcı" : u.name();
    }

    private boolean muted() {
        try {
            return maintenance != null && maintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    void saveLog(String name, String to, String subject, String role, String status) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(ISO.format(Instant.now(clock)));
            n.setRecipientName(clip(name == null ? "" : name, 255));
            n.setRecipientEmail(to == null ? "" : to);
            n.setRecipientRole(role);
            n.setSubject(clip(subject, 500));
            n.setEmailStatus(clip(status, 250));
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(TRIGGER);
            n.setEmailFrom(email.getEmailFrom());
            logs.save(n);
        } catch (RuntimeException e) {
            log.warn("Erişim paylaşımı hatırlatma günlüğü yazılamadı: {}", e.getMessage());
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
