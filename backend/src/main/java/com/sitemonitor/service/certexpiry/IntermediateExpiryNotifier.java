package com.sitemonitor.service.certexpiry;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.IntermediateExpiryMail;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.SecretMask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ara sertifika bitiş bildirimi (2026-12-03, S1 madde 12) — TLS notu düşüş bildirimi deseninde, takım başına özet.
 *
 * <p>Yaprak sertifika uzun süre geçerliyken sunucunun gönderdiği zincirdeki ara (yaprak olmayan) sertifika
 * {@link #KEY_DAYS} gün (varsayılan 30) içinde dolacaksa sahip takım(lar)a (SY ve UG ayrı ayrı) TEK özet e-posta + takım
 * üyelerine push. Yeni alarm türü DEĞİLDİR (sertifika alarm kümesine dokunulmaz); dolmuş ara sertifika zaten zinciri
 * kırar ({@code CHAIN_BROKEN} alarmı) — bu bildirim yalnız henüz dolmamış olanlar içindir.
 *
 * <ul>
 *   <li><b>Ayar:</b> {@link #KEY} (varsayılan KAPALI) kapalıyken iş tek bellek okumasıyla döner — sorgu yok, satır yok.</li>
 *   <li><b>Tek sefer:</b> (alan adı, ara sertifika seri no, eşik) başına {@code cert_intermediate_notices} satırı göndermeden
 *       ÖNCE INSERT ile sahiplenilir (benzersiz kısıt); iş {@code scheduler_lock} {@value #LOCK} altında koşar → iki pod /
 *       iki tur aynı bildirimi göndermez. Ara sertifika değişince (yeni seri) yeni değerlendirme.</li>
 *   <li><b>Sistem bakımı susturması:</b> susturma açıkken sahiplenme YAPILMAZ — bildirim susturma bitince gider (ara sertifika
 *       hâlâ eşik içindeyse).</li>
 *   <li><b>İz:</b> her takım kararı bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği 0):
 *       gönderim durumu, "SKIPPED: takım yok", "SKIPPED: alıcı yok", "FAILED: alıcılar okunamadı".</li>
 *   <li><b>Yarıda kalma:</b> bir saatten eski SENDING satırı (gönderen pod öldü) {@code UNKNOWN} olur ve bir iz bırakır —
 *       YENİDEN GÖNDERİLMEZ (e-posta çıkmış olabilir).</li>
 * </ul>
 */
@Slf4j
@Service
public class IntermediateExpiryNotifier {

    /** Ayar anahtarları (GLOBAL_ONLY, canlı). */
    public static final String KEY = "site.monitor.cert.intermediate-notice";
    public static final String KEY_DAYS = "site.monitor.cert.intermediate-notice-days";
    public static final int DEFAULT_DAYS = 30;
    public static final String TRIGGER = "CERT_INTERMEDIATE_EXPIRY";
    static final String LOCK = "cert-intermediate-notice";
    /** SENDING bu kadar eskiyse gönderen pod durmuş sayılır. */
    static final long STALE_MS = 60L * 60 * 1000;
    /** Tek turda en çok bu kadar aday (fazlası sonraki tura). */
    static final int MAX_CANDIDATES = 500;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_SENDING = "SENDING";
    public static final String ST_SENT = "SENT";
    public static final String ST_PARTIAL = "PARTIAL";
    public static final String ST_SKIPPED = "SKIPPED";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_UNKNOWN = "UNKNOWN";

    static final String SKIP_NO_TEAM = "SKIPPED: takım yok";
    static final String SKIP_NO_RECIPIENT = "SKIPPED: alıcı yok";
    static final String SKIP_TEAM_INACTIVE = "SKIPPED: takım pasif";
    static final String RECIPIENTS_UNREADABLE = "FAILED: alıcılar okunamadı";
    static final String STATUS_RESULT_UNKNOWN =
            "FAILED: sonuç bilinmiyor — gönderen pod yarıda durdu; yeniden gönderilmedi";

    static final String SQL_CANDIDATES =
            "SELECT domain, chain_details FROM latest_checks WHERE intermediate_days_remaining IS NOT NULL "
            + "AND intermediate_days_remaining <= ? AND (status IS NULL OR status <> 'error') AND chain_details IS NOT NULL "
            + "AND domain > ? ORDER BY domain LIMIT ?";
    static final String SQL_CLAIM =
            "INSERT INTO cert_intermediate_notices (domain, serial_key, threshold_days, intermediate_subject, not_after, "
            + "days_remaining, team_id, ug_team_id, state, claimed_at, claimed_by, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'SENDING', ?, ?, ?)";
    static final String SQL_EXISTS =
            "SELECT COUNT(*) FROM cert_intermediate_notices WHERE domain = ? AND serial_key = ? AND threshold_days = ?";
    static final String SQL_FINISH =
            "UPDATE cert_intermediate_notices SET state = ?, detail = ?, finished_at = ? "
            + "WHERE domain = ? AND serial_key = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE =
            "SELECT domain, serial_key, threshold_days, claimed_at FROM cert_intermediate_notices "
            + "WHERE state = 'SENDING' AND claimed_at < ? FETCH FIRST 100 ROWS ONLY";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final AppSettingsService appSettings;
    private final EscalationService escalation;
    private final EmailNotificationService email;
    private final NotificationLogRepository notificationLogRepo;
    private final TeamRepository teamRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final ObjectProvider<SchedulerService> scheduler;

    /**
     * Aday taramasının imleci (pod belleği, alan adı): bir tur en çok {@link #MAX_CANDIDATES} satır okur; sonraki tur
     * kaldığı yerden devam eder, liste bitince başa döner. İmleç olmadan zaten sahiplenilmiş ilk 500 satır her turu
     * doldurur ve sıralamada sonra gelen alan adları HİÇ bildirilmezdi (2026-12-03 inceleme).
     */
    private volatile String cursor = "";
    /** Tur başına aday tavanı (test kancası; üretimde {@link #MAX_CANDIDATES}). */
    int maxCandidates = MAX_CANDIDATES;

    @Autowired(required = false) private UserPushService push;
    @Autowired(required = false) private SystemMaintenanceService systemMaintenance;

    public IntermediateExpiryNotifier(JdbcTemplate jdbc, AppSettingsService appSettings, EscalationService escalation,
                                      EmailNotificationService email, NotificationLogRepository notificationLogRepo,
                                      TeamRepository teamRepo, CertificateInventoryRepository inventoryRepo,
                                      ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.appSettings = appSettings;
        this.escalation = escalation;
        this.email = email;
        this.notificationLogRepo = notificationLogRepo;
        this.teamRepo = teamRepo;
        this.inventoryRepo = inventoryRepo;
        this.scheduler = scheduler;
    }

    /** Test kancası. */
    void setPush(UserPushService push) { this.push = push; }
    void setSystemMaintenance(SystemMaintenanceService s) { this.systemMaintenance = s; }

    /** Tur sonucu (testler ve günlük için). */
    public record Result(int claimed, int alreadyClaimed, int teamsNotified, int expiredStale, boolean skipped) {
        static Result off() { return new Result(0, 0, 0, 0, true); }
    }

    /** Bir aday: zincirdeki tek ara sertifika. */
    record Candidate(String domain, String serialKey, String subject, String notAfter, int days, Long teamId, Long ugTeamId) {}

    @Scheduled(initialDelayString = "${site.monitor.cert.intermediate-notice.initial-delay-ms:420000}",
            fixedDelayString = "${site.monitor.cert.intermediate-notice.tick-ms:3600000}")
    public void scheduledRun() {
        if (!enabled()) return;   // kapalı: tek bellek okuması, sorgu yok
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now()));
        } catch (RuntimeException e) {
            log.warn("Ara sertifika bitiş bildirimi turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }

    boolean enabled() {
        try {
            return appSettings.getBoolean(KEY, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    int thresholdDays() {
        int d;
        try { d = appSettings.getInt(KEY_DAYS, DEFAULT_DAYS); } catch (RuntimeException e) { d = DEFAULT_DAYS; }
        return d < 1 || d > 365 ? DEFAULT_DAYS : d;
    }

    /** Kilit altında bir tur. Ayar kapalı ya da sistem bakımı susturması açıkken sorgu yapmadan döner. */
    public Result runOnce(Instant now) {
        if (!enabled()) return Result.off();
        if (muted()) {
            log.debug("Ara sertifika bitiş bildirimi: sistem bakımı susturması açık — bu tur sahiplenme yok");
            return Result.off();
        }
        int stale = expireStale(now);
        int threshold = thresholdDays();
        List<Candidate> candidates = candidates(threshold, now);
        List<Candidate> claimed = new ArrayList<>();
        int already = 0;
        String claimedAt = ISO.format(now);
        for (Candidate c : candidates) {
            if (claim(c, threshold, claimedAt)) claimed.add(c); else already++;
        }
        if (claimed.isEmpty()) return new Result(0, already, 0, stale, false);

        // Takım başına grupla (SY ve UG ayrı; aynı takım bir kez). Takımsız satır iz bırakır.
        Map<Long, List<Candidate>> byTeam = new LinkedHashMap<>();
        List<Candidate> teamless = new ArrayList<>();
        for (Candidate c : claimed) {
            Set<Long> owners = owners(c);
            if (owners.isEmpty()) { teamless.add(c); continue; }
            for (Long t : owners) byTeam.computeIfAbsent(t, k -> new ArrayList<>()).add(c);
        }
        String appUrl = safeAppUrl();
        Map<Candidate, List<Delivery>> outcomes = new HashMap<>();
        int notified = 0;
        for (var e : byTeam.entrySet()) {
            Delivery d;
            try {
                d = sendToTeam(e.getKey(), e.getValue(), appUrl);
            } catch (RuntimeException ex) {
                log.warn("Ara sertifika bitiş bildirimi takım {} için gönderilemedi: {}", e.getKey(), ex.toString());
                saveLog("Takım #" + e.getKey(), List.of(), "Ara sertifika bitişi",
                        "FAILED: bildirim hazırlanamadı (" + ex.getClass().getSimpleName() + ")");
                d = Delivery.FAILED;
            }
            if (d == Delivery.DELIVERED) notified++;
            for (Candidate c : e.getValue()) outcomes.computeIfAbsent(c, k -> new ArrayList<>()).add(d);
        }
        String finishedAt = ISO.format(now);
        for (Candidate c : teamless) {
            saveLog("-", List.of(), IntermediateExpiryMail.subject(null, List.of(row(c))), SKIP_NO_TEAM);
            finish(c, threshold, claimedAt, ST_SKIPPED, SKIP_NO_TEAM, finishedAt);
        }
        for (var e : outcomes.entrySet()) {
            String[] st = rowState(e.getValue());
            finish(e.getKey(), threshold, claimedAt, st[0], st[1], finishedAt);
        }
        log.info("Ara sertifika bitiş bildirimi: {} yeni ara sertifika, {} takım bildirildi (eşik {} gün)", claimed.size(), notified, threshold);
        return new Result(claimed.size(), already, notified, stale, false);
    }

    enum Delivery { DELIVERED, FAILED, NONE }

    /** Satırın son durumu: tüm sahip takımlar ulaştı → SENT; bir kısmı → PARTIAL; hiç denenmedi → SKIPPED; aksi FAILED. */
    static String[] rowState(List<Delivery> ds) {
        long delivered = ds.stream().filter(d -> d == Delivery.DELIVERED).count();
        long failed = ds.stream().filter(d -> d == Delivery.FAILED).count();
        if (delivered == ds.size()) return new String[] {ST_SENT, null};
        if (delivered > 0) return new String[] {ST_PARTIAL, "bazı takımlara ulaşmadı"};
        if (failed > 0) return new String[] {ST_FAILED, "hiçbir takıma ulaşmadı"};
        return new String[] {ST_SKIPPED, SKIP_NO_RECIPIENT};
    }

    /** Eşik içindeki, henüz dolmamış ara sertifikalar — etkin envanter satırlarına bağlı. */
    List<Candidate> candidates(int threshold, Instant now) {
        String from = cursor == null ? "" : cursor;
        int max = Math.max(1, maxCandidates);
        List<Map<String, Object>> rows = jdbc.queryForList(SQL_CANDIDATES, threshold, from, max + 1);
        if (rows.size() > max) {
            rows = rows.subList(0, max);
            cursor = String.valueOf(rows.get(rows.size() - 1).get("domain"));
            log.info("Ara sertifika bitiş bildirimi: aday sayısı {} üstünde — sonraki tur {} sonrasından devam eder", max, cursor);
        } else {
            cursor = "";   // sona gelindi: sonraki tur baştan
        }
        if (rows.isEmpty()) return List.of();
        Map<String, String> chainByDomain = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Object d = r.get("domain"), ch = r.get("chain_details");
            if (d != null && ch != null) chainByDomain.put(String.valueOf(d), String.valueOf(ch));
        }
        Map<String, CertificateInventory> invByDomain = new HashMap<>();
        for (CertificateInventory inv : inventoryRepo.findByDomainIn(chainByDomain.keySet())) {
            if (inv != null && Boolean.TRUE.equals(inv.getActive()) && inv.getDeletedAt() == null) invByDomain.put(inv.getDomain(), inv);
        }
        List<Candidate> out = new ArrayList<>();
        for (var e : chainByDomain.entrySet()) {
            CertificateInventory inv = invByDomain.get(e.getKey());
            if (inv == null) continue;   // envanterde etkin değil — bildirilmez
            out.addAll(fromChain(e.getKey(), e.getValue(), threshold, now, inv.getTeamId(), inv.getUgTeamId()));
        }
        return out;
    }

    /** Zincir JSON'undan eşik içindeki, dolmamış yaprak-olmayan sertifikalar (en çok 10 girdi okunur). */
    static List<Candidate> fromChain(String domain, String chainJson, int threshold, Instant now, Long teamId, Long ugTeamId) {
        if (chainJson == null || chainJson.isBlank() || chainJson.length() > 200_000) return List.of();
        JsonNode arr;
        try { arr = JSON.readTree(chainJson); } catch (RuntimeException e) { return List.of(); }
        if (arr == null || !arr.isArray()) return List.of();
        List<Candidate> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int n = 0;
        for (JsonNode e : arr) {
            if (++n > 10) break;
            if (e == null || !e.isObject()) continue;
            // Yaprak, dolmuş (CHAIN_BROKEN alarmı işler) ve sunucunun gönderdiği kendinden imzalı kök atlanır: istemci kökü
            // kendi güven deposundan alır; "ara sertifika" bildirimi kök için yanıltıcı olurdu.
            if (e.path("is_leaf").asBoolean(false) || e.path("expired").asBoolean(false)
                    || e.path("is_root").asBoolean(false)) continue;
            String notAfter = textOrNull(e.get("not_after"));
            Integer days = CertLastKnown.daysUntil(notAfter, now);   // okuma anında — kontrol eski olabilir
            if (days == null || days < 0 || days > threshold) continue;
            String serial = textOrNull(e.get("serial_number"));
            String key = serial == null || serial.isBlank() ? "na:" + notAfter : serial.trim();
            if (key.length() > 128) key = key.substring(0, 128);
            if (!seen.add(key)) continue;
            out.add(new Candidate(domain, key, textOrNull(e.get("subject")), notAfter, days, teamId, ugTeamId));
        }
        return out;
    }

    /** Gönderimden önce sahiplen: INSERT; benzersiz kısıt ihlali = zaten sahiplenilmiş/gönderilmiş. */
    boolean claim(Candidate c, int threshold, String claimedAt) {
        try {
            Integer n = jdbc.queryForObject(SQL_EXISTS, Integer.class, c.domain(), c.serialKey(), threshold);
            if (n != null && n > 0) return false;
            return jdbc.update(SQL_CLAIM, c.domain(), c.serialKey(), threshold, clip(c.subject(), 500), c.notAfter(), c.days(),
                    c.teamId(), c.ugTeamId(), claimedAt, clip(SchedulerService.instanceId(), 100), claimedAt) == 1;
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
    }

    private void finish(Candidate c, int threshold, String claimedAt, String state, String detail, String finishedAt) {
        try {
            jdbc.update(SQL_FINISH, state, clip(detail, LOG_FIELD_MAX), finishedAt, c.domain(), c.serialKey(), threshold, claimedAt);
        } catch (RuntimeException e) {
            // Yazılamadı: satır SENDING kalır → bir saat sonra UNKNOWN (yeniden gönderilmez)
            log.warn("Ara sertifika bildirim sonucu yazılamadı ({}): {}", c.domain(), e.toString());
        }
    }

    /** Bir saatten eski SENDING → UNKNOWN + iz (yalnız koşullu UPDATE'i kazanan pod yazar). Yeniden gönderilmez. */
    int expireStale(Instant now) {
        String cutoff = ISO.format(now.minusMillis(STALE_MS));
        int n = 0;
        for (Map<String, Object> r : jdbc.queryForList(SQL_STALE, cutoff)) {
            String domain = String.valueOf(r.get("domain"));
            int updated = jdbc.update("UPDATE cert_intermediate_notices SET state = 'UNKNOWN', detail = ?, finished_at = ? "
                            + "WHERE domain = ? AND serial_key = ? AND threshold_days = ? AND state = 'SENDING' AND claimed_at = ?",
                    STATUS_RESULT_UNKNOWN, ISO.format(now), domain, r.get("serial_key"), r.get("threshold_days"), r.get("claimed_at"));
            if (updated == 1) {
                n++;
                saveLog("-", List.of(), "Ara sertifika bitişi: " + domain, STATUS_RESULT_UNKNOWN);
            }
        }
        if (n > 0) log.warn("Ara sertifika bitiş bildirimi: {} yarıda kalmış talep UNKNOWN yapıldı (yeniden gönderilmedi)", n);
        return n;
    }

    private Set<Long> owners(Candidate c) {
        Set<Long> s = new LinkedHashSet<>();
        if (c.teamId() != null) s.add(c.teamId());
        if (c.ugTeamId() != null) s.add(c.ugTeamId());
        return s;
    }

    private static IntermediateExpiryMail.Row row(Candidate c) {
        return new IntermediateExpiryMail.Row(c.domain(), c.subject(), c.notAfter(), c.days());
    }

    /** Takıma tek özet: e-posta (alıcı varsa) + üyelere push. */
    private Delivery sendToTeam(Long teamId, List<Candidate> rows, String appUrl) {
        String teamName;
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
            teamName = team != null && team.getName() != null ? team.getName() : "Takım #" + teamId;
        } catch (RuntimeException ex) {
            saveLog("Takım #" + teamId, List.of(), "Ara sertifika bitişi", RECIPIENTS_UNREADABLE);
            return Delivery.FAILED;
        }
        List<IntermediateExpiryMail.Row> mailRows = rows.stream().map(IntermediateExpiryNotifier::row).toList();
        String subject = IntermediateExpiryMail.subject(teamName, mailRows);
        // Pasif takım bildirilmez (diğer takım bildirimleri gibi) — karar iz bırakır
        if (team != null && Boolean.FALSE.equals(team.getActive())) {
            saveLog(teamName, List.of(), subject, SKIP_TEAM_INACTIVE);
            return Delivery.NONE;
        }
        List<String> recipients;
        boolean unreadable = false;
        try {
            recipients = escalation.teamEmailsForMonitor(teamId, null);
        } catch (RuntimeException ex) {
            log.warn("Ara sertifika bitiş bildirimi: takım {} alıcıları okunamadı: {}", teamId, ex.toString());
            recipients = List.of();
            unreadable = true;
        }
        if (recipients == null) recipients = List.of();
        String status;
        boolean delivered = false, attempted = false;
        if (unreadable) {
            status = RECIPIENTS_UNREADABLE;
            attempted = true;
        } else if (recipients.isEmpty()) {
            status = SKIP_NO_RECIPIENT;
        } else {
            MailDoc.Mail mail = IntermediateExpiryMail.build(teamName, mailRows, appUrl);
            status = email.sendHtml(recipients.toArray(new String[0]), null, subject, mail.html(), mail.text(), null, false, null);
            delivered = status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
            attempted = status == null || !status.startsWith("SKIPPED");
            log.info("Ara sertifika bitiş e-postası: takım={} sertifika={} alıcı={} durum={}", teamName, rows.size(),
                    SecretMask.maskEmails(recipients), status);
        }
        int queued = 0;
        if (push != null) {
            try {
                int nearest = rows.stream().mapToInt(Candidate::days).min().orElse(0);
                Candidate first = rows.get(0);
                String msg = rows.size() == 1
                        ? first.domain() + " ara sertifikası " + (nearest <= 0 ? "bugün bitiyor" : nearest + " gün sonra bitiyor")
                        : rows.size() + " sertifikanın ara sertifikası yakında bitiyor (en yakını " + nearest + " gün)";
                String msgEn = rows.size() == 1
                        ? "Intermediate certificate of " + first.domain() + (nearest <= 0 ? " expires today" : " expires in " + nearest + " days")
                        : "Intermediate certificates of " + rows.size() + " certificates expire soon (nearest " + nearest + " days)";
                String dedupe = "cin:" + teamId + ":" + rows.stream().map(c -> c.domain() + "/" + c.serialKey())
                        .reduce((a, b) -> a + "," + b).orElse("");
                Map<String, Object> pr = push.enqueueTeamNoticeLocalized(teamId, TRIGGER, nearest <= 7 ? "HIGH" : "WARNING", "CERT",
                        rows.size() == 1 ? first.domain() : teamName, new UserPushService.LocalizedText(msg, msgEn), dedupe, Set.of());
                queued = pr != null && pr.get("queued") instanceof Number num ? num.intValue() : 0;
                if (queued > 0) delivered = true;
            } catch (RuntimeException ex) {
                log.warn("Ara sertifika bitiş push'u kuyruğa alınamadı (takım {}): {}", teamId, ex.toString());
            }
        }
        saveLog(teamName, recipients, subject, status + (queued > 0 ? " · push " + queued : ""));
        if (delivered) return Delivery.DELIVERED;
        return attempted ? Delivery.FAILED : Delivery.NONE;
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
            log.warn("Ara sertifika bitiş bildirimi günlük kaydı yazılamadı: {}", e.getMessage());
        }
    }

    private boolean muted() {
        if (systemMaintenance == null) return false;
        try { return systemMaintenance.notificationsMuted(); } catch (RuntimeException e) { return false; }
    }

    private String safeAppUrl() {
        try { return appSettings.getString("site.monitor.app.base-url", ""); } catch (RuntimeException e) { return ""; }
    }

    private static String textOrNull(JsonNode n) {
        return n == null || n.isNull() || n.isMissingNode() ? null : n.asText();
    }

    static String clip(String v, int max) {
        if (v == null || v.length() <= max) return v;
        return v.substring(0, Math.max(0, max - 1)) + "…";
    }
}
