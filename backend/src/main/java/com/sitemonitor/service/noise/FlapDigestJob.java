package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AlertOwnership;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.AlertNoiseMails;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Titreşim freninin saatlik özeti (İ2 §14, 2026-12-03). Fren {@link FlapBrake} bir açılışı tek tek bildirmediğinde
 * ({@code flap_brake = SUPPRESSED}) o açılış, açıldığı İstanbul saatinin özetine girer: saat bittikten sonra sahip takım(lar)a
 * (SY ve UG ayrı ayrı, {@link AlertOwnership}) TEK özet e-posta + takım push'u.
 *
 * <ul>
 *   <li><b>Ayar:</b> fren kapalıyken ({@link AlertNoiseSettings#KEY_FLAP_ENABLED}, varsayılan KAPALI) iş tek bellek okumasıyla
 *       döner — sorgu yok, satır yok.</li>
 *   <li><b>Tek sefer:</b> (takım, İstanbul saati) başına {@code alert_flap_digests} satırı gönderimden ÖNCE INSERT ile
 *       sahiplenilir (benzersiz kısıt {@code uk_afd_team_hour}); iş {@code scheduler_lock} {@value #LOCK} altında koşar.</li>
 *   <li><b>Gecikme:</b> bir saat, bitişinden {@link #SETTLE_MS} sonra özetlenir (saat sonundaki açılışın fren kaydı yazılmış
 *       olsun). Bekleyen saat, frenlenmiş açılışı olup henüz işlenmemiş (takım 0 "işlendi" satırı yok) saattir — en çok
 *       {@link #BACKLOG_DAYS} gün geriye, en eskisi önce, turda en çok {@link #MAX_HOURS_PER_TICK} saat (inceleme 2026-12-03
 *       ORTA-6: iş uzun süre koşmasa da bekleyen özet kaybolmaz).</li>
 *   <li><b>Fren kapatılınca:</b> önceden frenlenmiş açılışların özeti yine BİR KEZ gönderilir; kapalıyken pod başına saatte en
 *       çok bir sorgu (bekleyen saat var mı).</li>
 *   <li><b>Sistem bakımı susturması:</b> özet gönderilmez; satır SKIPPED olur ve iz bırakır (bakım boyunca titreyen alarmların
 *       özeti bakım bitince gönderilmez — susturma bilinçli sessizliktir). Bakım bitti ama telafisi bekleniyorsa özet BEKLER
 *       (telafi ilk bildirimleri gönderir; özet ondan sonra).</li>
 *   <li><b>İz:</b> özete giren her alarm için bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği);
 *       tavan üstü kalanlar için tek özet satırı (alarm kimliği 0).</li>
 *   <li><b>Yarıda kalma:</b> bir saatten eski SENDING satırı UNKNOWN olur ve iz bırakır — YENİDEN GÖNDERİLMEZ.</li>
 * </ul>
 */
@Slf4j
@Service
public class FlapDigestJob {

    public static final String TRIGGER = "FLAP_DIGEST";
    /** Takım push'unun türü ("Push bildirimlerim" / push günlüğü etiketi) — KALICI. */
    public static final String PUSH_TYPE = "FLAP_DIGEST";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "alert-flap-digest";
    static final long SETTLE_MS = 2L * 60 * 1000;
    /** Bekleyen saatlerin en çok geriye bakışı. */
    static final int BACKLOG_DAYS = 7;
    /** Bir turda işlenen en çok saat (kalan sonraki turda). */
    static final int MAX_HOURS_PER_TICK = 24;
    /** Saatin işlendiğini (bütün sahip takımlar sahiplenildi) kaydeden satırın takım kimliği. */
    static final long HOUR_DONE_TEAM = 0L;
    static final String ST_HOUR_DONE = "DONE";
    /** Fren kapalıyken bekleyen özet denetiminin pod başına aralığı. */
    static final long OFF_CHECK_MS = 60L * 60 * 1000;
    /** Özete giren ama e-posta tablosuna sığmayan ({@link #MAIL_ROWS} üstü) alarmın iz satırı eki — çözüm kararı okur. */
    public static final String UNLISTED_MARK = " · e-posta tablosunda yer almadı";
    static final long STALE_MS = 60L * 60 * 1000;
    /** Bir saatte okunan en çok alarm (bütün takımlar). */
    static final int MAX_ALERTS_PER_HOUR = 2000;
    /** Bir takımın özetine giren (iz satırı yazılan) en çok alarm; e-posta tablosu {@link #MAIL_ROWS} satır gösterir. */
    static final int MAX_PER_TEAM = 200;
    static final int MAIL_ROWS = 50;
    static final int PRUNE_DAYS = 90;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String SKIP_MUTED = "SKIPPED: sistem bakımı — titreşim özeti gönderilmedi";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String SKIP_TEAM_INACTIVE = "SKIPPED: takım pasif";
    static final String RECIPIENTS_UNREADABLE = "FAILED: alıcılar okunamadı";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — titreşim özetini gönderen pod yarıda durdu; yeniden gönderilmedi";
    /** Sahipliği okunamayan açılışın saati en çok bu kadar tur bekler (pod belleği); sonra okunabilenler gönderilir. */
    static final int OWNER_READ_MAX_TRIES = 6;
    /** Deneme sayacının en çok anahtarı (pod belleği; aşılırsa temizlenir — en kötü bir saat birkaç tur fazla bekler). */
    static final int OWNER_READ_TRIES_KEYS = 500;
    static final String STATUS_OWNER_UNREAD =
            "FAILED: alarm sahipliği okunamadı — titreşim özetine girmedi (" + OWNER_READ_MAX_TRIES + " denemede)";

    static final String SQL_CLAIM =
            "INSERT INTO alert_flap_digests (team_id, hour_key, state, alert_count, claimed_at) VALUES (?, ?, 'SENDING', ?, ?)";
    static final String SQL_FINISH =
            "UPDATE alert_flap_digests SET state = ?, detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND hour_key = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE =
            "SELECT team_id, hour_key, claimed_at FROM alert_flap_digests WHERE state = 'SENDING' AND claimed_at < ? "
            + "FETCH FIRST 100 ROWS ONLY";
    static final String SQL_STALE_CLOSE =
            "UPDATE alert_flap_digests SET state = 'UNKNOWN', detail = ?, finished_at = ? "
            + "WHERE team_id = ? AND hour_key = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_PRUNE = "DELETE FROM alert_flap_digests WHERE claimed_at < ?";
    static final String SQL_HOURS_DONE =
            "SELECT hour_key FROM alert_flap_digests WHERE team_id = 0 AND claimed_at >= ?";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HOUR_KEY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH");
    private static final DateTimeFormatter HOUR_LABEL = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final AlertEventRepository alertRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final TeamRepository teamRepo;
    private final EscalationService escalation;
    private final EmailNotificationService email;
    private final NotificationLogRepository notificationLogRepo;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.alerts.flap.digest-tick-ms:300000}")
    private long tickMs = 300_000L;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;

    public FlapDigestJob(JdbcTemplate jdbc, AppSettingsService appSettings, AlertEventRepository alertRepo,
                         CertificateInventoryRepository inventoryRepo, TeamRepository teamRepo, EscalationService escalation,
                         EmailNotificationService email, NotificationLogRepository notificationLogRepo,
                         ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.alertRepo = alertRepo;
        this.inventoryRepo = inventoryRepo;
        this.teamRepo = teamRepo;
        this.escalation = escalation;
        this.email = email;
        this.notificationLogRepo = notificationLogRepo;
        this.scheduler = scheduler;
    }

    void setPush(UserPushService push) { this.push = push; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    /** Tur sonucu (testler ve günlük için). */
    public record Result(int digests, int teamsNotified, int alerts, int stale, boolean skipped) {
        static Result off() { return new Result(0, 0, 0, 0, true); }
    }

    /** Fren kapalıyken bekleyen özet denetiminin son anı (pod belleği). */
    private volatile long lastOffCheckMs = Long.MIN_VALUE / 2;
    /** Saat anahtarı → sahiplik okumasının başarısız tur sayısı (pod belleği; saat kapanınca silinir). */
    private final Map<String, Integer> ownerReadTries = new java.util.concurrent.ConcurrentHashMap<>();

    @Scheduled(initialDelayString = "${site.monitor.alerts.flap.digest-initial-delay-ms:240000}",
            fixedDelayString = "${site.monitor.alerts.flap.digest-tick-ms:300000}")
    public void scheduledRun() {
        if (!enabled()) {
            // kapalı: saatte en çok bir kez bekleyen (önceden frenlenmiş) özet var mı diye bakılır; arada tek bellek okuması
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastOffCheckMs < OFF_CHECK_MS) return;
            lastOffCheckMs = nowMs;
            // Ucuz ön kapı (kilitsiz, yan iş açmadan): bekleyen saat yoksa kilit / yan iş / ikinci sorgu yok.
            if (pendingHours(Instant.ofEpochMilli(nowMs)).isEmpty()) return;
        }
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(60_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now()));
        } catch (RuntimeException e) {
            log.warn("Titreşim özeti turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    boolean enabled() {
        return AlertNoiseSettings.read(appSettings).flapEnabled();
    }

    /**
     * Kilit altında bir tur. Fren kapalıyken yalnız bekleyen (önceden frenlenmiş) saatler işlenir; yoksa hiçbir şey yazılmaz.
     * Bakım bitip telafisi beklenirken tur bekler (sahiplenme yok, sonraki turda).
     */
    public Result runOnce(Instant now) {
        boolean on = enabled();
        List<ZonedDateTime> hours = pendingHours(now);
        if (!on && hours.isEmpty()) return Result.off();
        int stale = expireStale(now);
        prune(now);
        boolean muted = muted();
        if (!muted && held()) return new Result(0, 0, 0, stale, false);   // telafi bekleniyor: özet sonra
        String appUrl = safeAppUrl();
        Map<Long, String> teamNames = new HashMap<>();
        int digests = 0, notified = 0, alerts = 0;
        for (ZonedDateTime hour : hours) {
            String hourKey = hour.format(HOUR_KEY);
            String from = ISO.format(hour.toInstant());
            String to = ISO.format(hour.plusHours(1).toInstant());
            List<AlertEvent> events = suppressedIn(from, to);
            if (events.isEmpty()) {
                markHourDone(hourKey, 0, ISO.format(now));
                continue;
            }
            Map<Long, List<AlertEvent>> byTeam = new LinkedHashMap<>();
            List<AlertEvent> ownerUnread = new ArrayList<>();
            for (AlertEvent e : events) {
                Set<Long> owners;
                try {
                    owners = AlertOwnership.ownerTeamIds(e, inventoryRepo);
                } catch (RuntimeException ex) {
                    log.debug("Titreşim özeti: alarm #{} sahipliği okunamadı: {}", e.getId(), ex.toString());
                    ownerUnread.add(e);
                    continue;
                }
                for (Long t : owners) byTeam.computeIfAbsent(t, k -> new ArrayList<>()).add(e);
            }
            // Sahipliği okunamayan açılış (prod kapısı 2026-12-24): saat bu turda HİÇ sahiplenilmez ve kapanmaz — o açılışın
            // takımı bu turda başka açılışlar için sahiplenilseydi sonraki turda takım satırı zaten olur ve açılış özete hiç
            // girmezdi. Pod başına OWNER_READ_MAX_TRIES deneme; sonra okunabilenler gönderilir, düşen her açılışa FAILED izi.
            boolean dropUnread = false;
            if (!ownerUnread.isEmpty()) {
                int tries = ownerReadTries.merge(hourKey, 1, Integer::sum);
                if (ownerReadTries.size() > OWNER_READ_TRIES_KEYS) ownerReadTries.clear();
                if (tries < OWNER_READ_MAX_TRIES) {
                    log.warn("Titreşim özeti: {} saatinde {} açılışın sahipliği okunamadı — saat sonraki turda yeniden ({}/{})",
                            hourKey, ownerUnread.size(), tries, OWNER_READ_MAX_TRIES);
                    continue;
                }
                dropUnread = true;
            }
            String hourLabel = hour.format(HOUR_LABEL) + "–" + hour.plusHours(1).format(DateTimeFormatter.ofPattern("HH:mm"));
            for (var entry : byTeam.entrySet()) {
                Long teamId = entry.getKey();
                List<AlertEvent> rows = entry.getValue();
                String claimedAt = ISO.format(now);
                if (!claim(teamId, hourKey, rows.size(), claimedAt)) continue;
                digests++;
                String state, detail;
                if (muted) {
                    state = ST_SKIPPED;
                    detail = SKIP_MUTED;
                    traceAlerts(rows, teamLabel(teamId, teamNames), List.of(),
                            AlertNoiseMails.flapSubject(teamLabel(teamId, teamNames), hourLabel, rows.size()), SKIP_MUTED);
                } else {
                    Outcome o;
                    try {
                        o = sendToTeam(teamId, rows, hourKey, hourLabel, appUrl, teamNames);
                    } catch (RuntimeException ex) {
                        log.warn("Titreşim özeti takım {} için gönderilemedi: {}", teamId, ex.toString());
                        String st = "FAILED: özet hazırlanamadı (" + ex.getClass().getSimpleName() + ")";
                        traceAlerts(rows, teamLabel(teamId, teamNames), List.of(),
                                AlertNoiseMails.flapSubject(teamLabel(teamId, teamNames), hourLabel, rows.size()), st);
                        o = new Outcome(ST_FAILED, st);
                    }
                    state = o.state();
                    detail = o.detail();
                    if (ST_SENT.equals(state) || ST_PARTIAL.equals(state)) notified++;
                }
                alerts += Math.min(rows.size(), MAX_PER_TEAM);
                finish(teamId, hourKey, claimedAt, state, detail, ISO.format(now));
            }
            if (dropUnread) {
                traceOwnerUnread(ownerUnread, hourLabel);
                log.warn("Titreşim özeti: {} saatinde {} açılışın sahipliği {} denemede okunamadı — özete girmedi, iz yazıldı",
                        hourKey, ownerUnread.size(), OWNER_READ_MAX_TRIES);
            }
            ownerReadTries.remove(hourKey);
            // Saatin bütün sahip takımları sahiplenildi (bu turda ya da önce): saat işlendi — bir daha okunmaz (sahipsiz
            // açılışların saati de böylece kapanır).
            markHourDone(hourKey, events.size(), ISO.format(now));
        }
        if (digests > 0) {
            log.info("Titreşim özeti: {} özet, {} takım bildirildi, {} alarm", digests, notified, alerts);
        }
        return new Result(digests, notified, alerts, stale, false);
    }

    /** Henüz oturmamış (özetlenemez) ilk İstanbul saatinin başı: bundan önceki saatler bitmiş + oturmuştur. */
    static ZonedDateTime settledLimit(Instant now) {
        return now.minusMillis(SETTLE_MS).atZone(ORG_ZONE).truncatedTo(ChronoUnit.HOURS);
    }

    /**
     * Bekleyen saatler: son {@link #BACKLOG_DAYS} günde frenlenmiş açılışı olan, bitmiş + oturmuş ve henüz işlenmemiş
     * ({@link #HOUR_DONE_TEAM} satırı yok) İstanbul saatleri — en eskisi önce, en çok {@link #MAX_HOURS_PER_TICK}. Okunamazsa
     * boş (sonraki tur yeniden dener).
     */
    List<ZonedDateTime> pendingHours(Instant now) {
        ZonedDateTime limit = settledLimit(now);
        Instant to = limit.toInstant();
        Instant from = to.minus(BACKLOG_DAYS, ChronoUnit.DAYS);
        List<String> buckets;
        try {
            buckets = alertRepo.findFlapSuppressedHourBuckets(ISO.format(from), ISO.format(to), BACKLOG_DAYS * 24 + 1);
        } catch (RuntimeException e) {
            log.debug("Titreşim özeti bekleyen saatleri okunamadı: {}", e.toString());
            return List.of();
        }
        if (buckets == null || buckets.isEmpty()) return List.of();
        java.util.Set<String> done;
        try {
            done = new java.util.HashSet<>(jdbc.queryForList(SQL_HOURS_DONE, String.class,
                    ISO.format(from.minus(1, ChronoUnit.DAYS))));
        } catch (RuntimeException e) {
            log.debug("Titreşim özeti işlenmiş saatleri okunamadı: {}", e.toString());
            return List.of();
        }
        List<ZonedDateTime> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String b : buckets) {
            if (b == null || b.length() < 13) continue;
            ZonedDateTime hour;
            try {
                hour = java.time.LocalDateTime.parse(b.substring(0, 13) + ":00:00").toInstant(ZoneOffset.UTC)
                        .atZone(ORG_ZONE).truncatedTo(ChronoUnit.HOURS);
            } catch (RuntimeException e) {
                continue;
            }
            if (!hour.isBefore(limit)) continue;
            String key = hour.format(HOUR_KEY);
            if (done.contains(key) || !seen.add(key)) continue;
            out.add(hour);
            if (out.size() >= MAX_HOURS_PER_TICK) break;
        }
        return out;
    }

    /** Saatin işlendiğini kaydeder (takım 0 satırı; benzersiz kısıt — ikinci yazım sessizce düşer). */
    void markHourDone(String hourKey, int count, String at) {
        try {
            jdbc.update("INSERT INTO alert_flap_digests (team_id, hour_key, state, alert_count, claimed_at, finished_at) "
                    + "VALUES (?, ?, '" + ST_HOUR_DONE + "', ?, ?, ?)", HOUR_DONE_TEAM, hourKey, count, at, at);
        } catch (DataIntegrityViolationException e) {
            // başka pod / önceki tur işaretledi
        } catch (RuntimeException e) {
            log.debug("Titreşim özeti saat işareti yazılamadı ({}): {}", hourKey, e.toString());
        }
    }

    private List<AlertEvent> suppressedIn(String from, String to) {
        List<Object[]> rows = alertRepo.findFlapSuppressedBetween(from, to, MAX_ALERTS_PER_HOUR);
        if (rows == null || rows.isEmpty()) return List.of();
        List<Long> ids = new ArrayList<>();
        for (Object[] r : rows) if (r != null && r.length > 0 && r[0] instanceof Number n) ids.add(n.longValue());
        if (ids.isEmpty()) return List.of();
        Map<Long, AlertEvent> byId = new HashMap<>();
        for (AlertEvent e : alertRepo.findAllById(ids)) byId.put(e.getId(), e);
        List<AlertEvent> out = new ArrayList<>();
        for (Long id : ids) { AlertEvent e = byId.get(id); if (e != null) out.add(e); }
        return out;
    }

    boolean claim(Long teamId, String hourKey, int count, String claimedAt) {
        try {
            return jdbc.update(SQL_CLAIM, teamId, hourKey, count, claimedAt) == 1;
        } catch (DataIntegrityViolationException e) {
            return false;   // başka pod / önceki tur aldı
        }
    }

    private void finish(Long teamId, String hourKey, String claimedAt, String state, String detail, String finishedAt) {
        try {
            jdbc.update(SQL_FINISH, state, clip(detail, LOG_FIELD_MAX), finishedAt, teamId, hourKey, claimedAt);
        } catch (RuntimeException e) {
            log.warn("Titreşim özeti sonucu yazılamadı (takım {}, saat {}): {}", teamId, hourKey, e.toString());
        }
    }

    record Outcome(String state, String detail) { }

    private Outcome sendToTeam(Long teamId, List<AlertEvent> all, String hourKey, String hourLabel, String appUrl,
                               Map<Long, String> teamNames) {
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
        } catch (RuntimeException ex) {
            traceAlerts(all, "Takım #" + teamId, List.of(), AlertNoiseMails.flapSubject(null, hourLabel, all.size()),
                    RECIPIENTS_UNREADABLE);
            return new Outcome(ST_FAILED, RECIPIENTS_UNREADABLE);
        }
        String teamName = team != null && team.getName() != null ? team.getName() : "Takım #" + teamId;
        teamNames.put(teamId, teamName);
        List<AlertEvent> rows = all.size() > MAX_PER_TEAM ? all.subList(0, MAX_PER_TEAM) : all;
        int overflow = all.size() - rows.size();
        String subject = AlertNoiseMails.flapSubject(teamName, hourLabel, all.size());
        if (team != null && Boolean.FALSE.equals(team.getActive())) {
            traceAlerts(rows, teamName, List.of(), subject, SKIP_TEAM_INACTIVE);
            traceOverflow(overflow, teamName, subject, SKIP_TEAM_INACTIVE);
            return new Outcome(ST_SKIPPED, SKIP_TEAM_INACTIVE);
        }
        List<String> recipients;
        boolean unreadable = false;
        try {
            recipients = escalation.teamEmailsForMonitor(teamId, null);
        } catch (RuntimeException ex) {
            log.warn("Titreşim özeti: takım {} alıcıları okunamadı: {}", teamId, ex.toString());
            recipients = List.of();
            unreadable = true;
        }
        if (recipients == null) recipients = List.of();
        String status;
        boolean delivered = false, failed = false;
        if (unreadable) {
            status = RECIPIENTS_UNREADABLE;
            failed = true;
        } else if (recipients.isEmpty()) {
            status = SKIP_NO_RECIPIENT;
        } else {
            List<AlertNoiseMails.FlapRow> mailRows = new ArrayList<>();
            for (AlertEvent e : rows.size() > MAIL_ROWS ? rows.subList(0, MAIL_ROWS) : rows) {
                mailRows.add(new AlertNoiseMails.FlapRow(e.getId(), e.getDomain(), e.getAlertType(), e.getAlertLevel(),
                        e.getCreatedAt(), Boolean.TRUE.equals(e.getResolved())));
            }
            MailDoc.Mail mail = AlertNoiseMails.flapDigest(teamName, hourLabel, mailRows, all.size() - mailRows.size(), appUrl);
            status = email.sendHtml(recipients.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            delivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            failed = status == null || status.startsWith("FAILED");
            log.info("Titreşim özeti e-postası: takım={} alarm={} alıcı={} durum={}", teamName, all.size(),
                    SecretMask.maskEmails(recipients), status);
        }
        int queued = 0;
        if (push != null) {
            try {
                String msg = all.size() + " titreşen alarm açılışı tek tek bildirilmedi (" + hourLabel + ")";
                String msgEn = all.size() + " flapping alert openings were not notified one by one (" + hourLabel + ")";
                // Kendi push türü (fırtına değil) ve kişisel aile süzgeci özetteki alarmların aileleri (inceleme ŞÜPHELİ-3)
                Map<String, Object> pr = push.enqueueTeamNoticeLocalized(teamId, TRIGGER, "WARNING", PUSH_TYPE, teamName,
                        new UserPushService.LocalizedText(msg, msgEn), "flap:" + teamId + ":" + hourKey, Set.of(),
                        UserPushService.memberFamilies(all));
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
                if (queued > 0) delivered = true;
            } catch (RuntimeException ex) {
                log.warn("Titreşim özeti push'u kuyruğa alınamadı (takım {}): {}", teamId, ex.toString());
            }
        }
        String logged = status + (queued > 0 ? " · push " + queued : "");
        traceAlerts(rows, teamName, recipients, subject, logged);
        traceOverflow(overflow, teamName, subject, logged);
        String state = delivered ? (failed ? ST_PARTIAL : ST_SENT) : failed ? ST_FAILED : ST_SKIPPED;
        return new Outcome(state, logged);
    }

    /** Özete giren her alarma bir iz satırı (alarm penceresinin bildirim geçmişi "saatlik titreşim özetine girdi" der). */
    void traceAlerts(List<AlertEvent> rows, String recipientName, Collection<String> recipients, String subject, String status) {
        List<NotificationLog> logs = new ArrayList<>();
        String sentAt = ISO.format(Instant.now());
        String to = clip(String.join(", ", recipients), LOG_FIELD_MAX);
        int i = 0;
        for (AlertEvent e : rows) {
            // e-posta tablosu ilk MAIL_ROWS alarmı listeler; kalanlar "+N" — takım onları tek tek görmedi
            String st = i++ < MAIL_ROWS ? status : clip(status, LOG_FIELD_MAX - UNLISTED_MARK.length()) + UNLISTED_MARK;
            NotificationLog n = base(sentAt, recipientName, to, subject, st);
            n.setAlertEventId(e.getId());
            logs.add(n);
        }
        try {
            if (!logs.isEmpty()) notificationLogRepo.saveAll(logs);
        } catch (RuntimeException ex) {
            log.warn("Titreşim özeti günlük satırları yazılamadı: {}", ex.getMessage());
        }
    }

    /** Sahipliği deneme tavanına dek okunamayıp özete giremeyen her açılışa bir FAILED iz satırı (kayıp sessiz değil). */
    void traceOwnerUnread(List<AlertEvent> rows, String hourLabel) {
        List<NotificationLog> out = new ArrayList<>();
        String sentAt = ISO.format(Instant.now());
        String subject = AlertNoiseMails.flapSubject(null, hourLabel, rows.size());
        for (AlertEvent e : rows) {
            NotificationLog n = base(sentAt, "Sahip takım okunamadı", "", subject, STATUS_OWNER_UNREAD);
            n.setAlertEventId(e.getId());
            out.add(n);
        }
        try {
            if (!out.isEmpty()) notificationLogRepo.saveAll(out);
        } catch (RuntimeException ex) {
            log.warn("Titreşim özeti sahiplik izi yazılamadı: {}", ex.getMessage());
        }
    }

    private void traceOverflow(int overflow, String recipientName, String subject, String status) {
        if (overflow <= 0) return;
        try {
            NotificationLog n = base(ISO.format(Instant.now()), recipientName, "", subject,
                    status + " · ayrıca " + overflow + " alarm (tek tek iz yazılmadı)");
            n.setAlertEventId(0L);
            notificationLogRepo.save(n);
        } catch (RuntimeException ex) {
            log.warn("Titreşim özeti tavan satırı yazılamadı: {}", ex.getMessage());
        }
    }

    private NotificationLog base(String sentAt, String recipientName, String to, String subject, String status) {
        NotificationLog n = new NotificationLog();
        n.setSentAt(sentAt);
        n.setRecipientName(recipientName);
        n.setRecipientEmail(to);
        n.setRecipientRole("TEAM");
        n.setSubject(subject);
        n.setEmailStatus(clip(status, LOG_FIELD_MAX));
        n.setWebhookStatus("SKIPPED");
        n.setTrigger(TRIGGER);
        n.setEmailFrom(email.getEmailFrom());
        return n;
    }

    int expireStale(Instant now) {
        String cutoff = ISO.format(now.minusMillis(STALE_MS));
        int n = 0;
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_STALE, cutoff);
        } catch (RuntimeException e) {
            log.debug("Titreşim özeti yarım talep taraması okunamadı: {}", e.toString());
            return 0;
        }
        for (Map<String, Object> r : rows) {
            Object team = r.get("team_id");
            int updated = jdbc.update(SQL_STALE_CLOSE, STATUS_RESULT_UNKNOWN, ISO.format(now), team, r.get("hour_key"),
                    r.get("claimed_at"));
            if (updated == 1) {
                n++;
                try {
                    NotificationLog l = base(ISO.format(now), "Takım #" + team, "", "Titreşim özeti · " + r.get("hour_key"),
                            STATUS_RESULT_UNKNOWN);
                    l.setAlertEventId(0L);
                    notificationLogRepo.save(l);
                } catch (RuntimeException ex) {
                    log.warn("Titreşim özeti UNKNOWN izi yazılamadı: {}", ex.getMessage());
                }
            }
        }
        if (n > 0) log.warn("Titreşim özeti: {} yarıda kalmış talep UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    private void prune(Instant now) {
        try {
            jdbc.update(SQL_PRUNE, ISO.format(now.minus(PRUNE_DAYS, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            log.debug("Titreşim özeti budaması yapılamadı: {}", e.toString());
        }
    }

    private String teamLabel(Long teamId, Map<Long, String> names) {
        String n = names.get(teamId);
        if (n != null) return n;
        try {
            Team t = teamRepo.findById(teamId).orElse(null);
            n = t != null && t.getName() != null ? t.getName() : "Takım #" + teamId;
        } catch (RuntimeException e) {
            n = "Takım #" + teamId;
        }
        names.put(teamId, n);
        return n;
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsMuted(); } catch (RuntimeException e) { return false; }
    }

    /** Susturma bitti ama telafisi bekleniyor mu (inceleme 2026-12-03 ORTA-3). */
    private boolean held() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsHeld(); } catch (RuntimeException e) { return false; }
    }

    private String safeAppUrl() {
        try { return appSettings.getString("site.monitor.app.base-url", ""); } catch (RuntimeException e) { return ""; }
    }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
