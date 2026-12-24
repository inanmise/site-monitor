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
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
 * <p>Yaprak sertifika uzun süre geçerliyken zincirdeki ara (yaprak olmayan) sertifika {@link #KEY_DAYS} gün (varsayılan 30)
 * içinde dolacaksa sahip takım(lar)a (SY ve UG ayrı ayrı) TEK özet e-posta + takım üyelerine push. Yeni alarm türü DEĞİLDİR
 * (sertifika alarm kümesine dokunulmaz); dolmuş ara sertifika zaten zinciri kırar ({@code CHAIN_BROKEN} alarmı) — bu bildirim
 * yalnız henüz dolmamış olanlar içindir.
 *
 * <ul>
 *   <li><b>Ayar:</b> {@link #KEY} (varsayılan KAPALI) kapalıyken iş tek bellek okumasıyla döner — sorgu yok, satır yok.</li>
 *   <li><b>Tek sefer:</b> (alan adı, ara sertifika seri no) başına {@code cert_intermediate_notices} satırı göndermeden ÖNCE
 *       INSERT ile sahiplenilir (benzersiz kısıt {@code uk_cin_domain_serial}); iş {@code scheduler_lock} {@value #LOCK}
 *       altında koşar → iki pod / iki tur aynı bildirimi göndermez. Eşik ayarı anahtarın parçası DEĞİLDİR (S1 inceleme L9):
 *       eşiği değiştirmek daha önce bildirilen ara sertifikaları yeniden göndermez. Ara sertifika değişince (yeni seri)
 *       yeni değerlendirme.</li>
 *   <li><b>Geçici hata yeniden denenir (S1 inceleme M3, TLS düşüş deseni):</b> bir takıma hiçbir kanaldan ulaşılamadıysa
 *       (takım / alıcı okunamadı, e-posta FAILED ve push kuyruğa girmedi, gönderim hatası) satır {@code RETRY} olur, takım
 *       sonucu {@code team_results}'ta kalır; {@link #RETRY_GAP_MS} sonra koşullu UPDATE ile yeniden sahiplenilir ve YALNIZ
 *       ulaşılamayan takıma gönderilir. Deneme sayısı veritabanında ({@code attempts}; pod yeniden başlasa da sıfırlanmaz);
 *       {@link #MAX_ATTEMPTS}. denemeden sonra vazgeçilir ve her ulaşılamayan takım için bir {@code notification_logs} izi
 *       ({@link #STATUS_GAVE_UP}). Ara sertifika bu arada dolduysa ya da envanter kaydı pasifleştiyse yeniden denenmez, iz
 *       bırakılır.</li>
 *   <li><b>Sistem bakımı susturması:</b> susturma açıkken sahiplenme YAPILMAZ (yeniden deneme de) — bildirim susturma bitince
 *       gider (ara sertifika hâlâ eşik içindeyse).</li>
 *   <li><b>İz:</b> her takım kararı bir {@code notification_logs} satırı (tetik {@value #TRIGGER}, alarm kimliği 0).</li>
 *   <li><b>Yarıda kalma:</b> bir saatten eski SENDING satırı (gönderen pod öldü) {@code UNKNOWN} olur ve bir iz bırakır —
 *       YENİDEN GÖNDERİLMEZ (e-posta çıkmış olabilir).</li>
 *   <li><b>Yüklenen sertifika (S1 inceleme L12):</b> dosyadan izlenen kaydın bağlı olduğu bir sunucu yoktur — metin
 *       "yenilenmiş zinciri yükleyin" der.</li>
 *   <li><b>Saklama (S1 inceleme M4):</b> satır, ara sertifikanın bitişi ({@code not_after}, her zaman dolu, UTC ISO)
 *       geçip {@link #KEY_RETENTION} gün daha geçmeden silinmez — ara sertifika dolmadan satır silinip ikinci bildirim
 *       gitmez.</li>
 *   <li><b>Paylaşılan zamanlayıcı havuzu tutulmaz (S1 inceleme L6):</b> tur pod'un yan iş koşucusunda koşar.</li>
 * </ul>
 */
@Slf4j
@Service
public class IntermediateExpiryNotifier {

    /** Ayar anahtarları (GLOBAL_ONLY, canlı). */
    public static final String KEY = "site.monitor.cert.intermediate-notice";
    public static final String KEY_DAYS = "site.monitor.cert.intermediate-notice-days";
    /** Saklama: ara sertifikanın bitişinden bu kadar gün sonra satır silinir (RetentionCatalog). */
    public static final String KEY_RETENTION = "site.monitor.cert.intermediate-notice.retention-days";
    public static final int DEFAULT_DAYS = 30;
    public static final String TRIGGER = "CERT_INTERMEDIATE_EXPIRY";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "cert-intermediate-notice";
    /** SENDING bu kadar eskiyse gönderen pod durmuş sayılır. */
    static final long STALE_MS = 60L * 60 * 1000;
    /** Ulaşılamayan takıma yeniden deneme aralığı (son denemeden itibaren). */
    static final long RETRY_GAP_MS = 30L * 60 * 1000;
    /** Toplam deneme tavanı (ilk gönderim dahil). */
    static final int MAX_ATTEMPTS = 6;
    /** Tek turda en çok bu kadar aday (fazlası sonraki tura). */
    static final int MAX_CANDIDATES = 500;
    /** Tek turda en çok bu kadar yeniden deneme satırı. */
    static final int MAX_RETRIES = 100;
    static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int LOG_FIELD_MAX = 255;

    public static final String ST_SENDING = "SENDING";
    public static final String ST_RETRY = "RETRY";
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
    static final String STATUS_GAVE_UP =
            "FAILED: ara sertifika bildirimi " + MAX_ATTEMPTS + " denemede takıma ulaşmadı — vazgeçildi";
    static final String SKIP_RETRY_EXPIRED = "SKIPPED: ara sertifika doldu — yeniden denenmedi";
    static final String SKIP_RETRY_INACTIVE = "SKIPPED: envanter kaydı pasif ya da silinmiş — yeniden denenmedi";

    static final String SQL_CANDIDATES =
            "SELECT domain, chain_details FROM latest_checks WHERE intermediate_days_remaining IS NOT NULL "
            + "AND intermediate_days_remaining <= ? AND (status IS NULL OR status <> 'error') AND chain_details IS NOT NULL "
            + "AND domain > ? ORDER BY domain LIMIT ?";
    static final String SQL_CLAIM =
            "INSERT INTO cert_intermediate_notices (domain, serial_key, threshold_days, intermediate_subject, not_after, "
            + "days_remaining, team_id, ug_team_id, state, attempts, claimed_at, claimed_by, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'SENDING', 1, ?, ?, ?)";
    static final String SQL_EXISTS =
            "SELECT COUNT(*) FROM cert_intermediate_notices WHERE domain = ? AND serial_key = ?";
    static final String SQL_FINISH =
            "UPDATE cert_intermediate_notices SET state = ?, detail = ?, finished_at = ?, team_results = ? "
            + "WHERE domain = ? AND serial_key = ? AND state = 'SENDING' AND claimed_at = ?";
    static final String SQL_STALE =
            "SELECT domain, serial_key, claimed_at FROM cert_intermediate_notices "
            + "WHERE state = 'SENDING' AND claimed_at < ? FETCH FIRST 100 ROWS ONLY";
    static final String SQL_RETRY_DUE =
            "SELECT domain, serial_key, intermediate_subject, not_after, team_id, ug_team_id, team_results, attempts, claimed_at "
            + "FROM cert_intermediate_notices WHERE state = 'RETRY' AND claimed_at < ? ORDER BY claimed_at "
            + "FETCH FIRST " + MAX_RETRIES + " ROWS ONLY";
    /** Yeniden deneme sahiplenmesi: koşullu (görülen claimed_at) — iki pod aynı satırı iki kez göndermez. */
    static final String SQL_RETRY_CLAIM =
            "UPDATE cert_intermediate_notices SET state = 'SENDING', attempts = ?, claimed_at = ?, claimed_by = ? "
            + "WHERE domain = ? AND serial_key = ? AND state = 'RETRY' AND claimed_at = ?";
    /** Yeniden denenmeden kapatma (ara sertifika doldu / envanter pasif): koşullu. */
    static final String SQL_RETRY_CLOSE =
            "UPDATE cert_intermediate_notices SET state = ?, detail = ?, finished_at = ? "
            + "WHERE domain = ? AND serial_key = ? AND state = 'RETRY' AND claimed_at = ?";
    /**
     * Gönderime geçmeden beklenmeyen hata (2026-12-24): yeniden denemeye sahiplenilen satır önceki deneme sayısı ve
     * zamanıyla RETRY'a geri döner (bir sonraki tur yeniden dener; SENDING'de kalıp bir saat sonra UNKNOWN olmaz).
     */
    static final String SQL_RELEASE_RETRY =
            "UPDATE cert_intermediate_notices SET state = 'RETRY', attempts = ?, claimed_at = ? "
            + "WHERE domain = ? AND serial_key = ? AND state = 'SENDING' AND claimed_at = ?";
    /** Aynı durumda bu turda yeni sahiplenilen satır silinir — sonraki tur sıfırdan sahiplenir. */
    static final String SQL_RELEASE_NEW =
            "DELETE FROM cert_intermediate_notices WHERE domain = ? AND serial_key = ? AND state = 'SENDING' AND claimed_at = ?";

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

    /** Yan iş aralığı (ms) — {@code @Scheduled} ile aynı değer. */
    @Value("${site.monitor.cert.intermediate-notice.tick-ms:3600000}")
    private long tickMs = 3_600_000L;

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
    public record Result(int claimed, int alreadyClaimed, int teamsNotified, int expiredStale, boolean skipped,
                         int retried, int gaveUp) {
        static Result off() { return new Result(0, 0, 0, 0, true, 0, 0); }
    }

    /**
     * Bir gönderim birimi: zincirdeki tek ara sertifika. {@code attempt} = bu turdaki deneme numarası (1 = ilk gönderim),
     * {@code uploaded} = dosyadan izlenen (manuel) kayıt.
     */
    record Candidate(String domain, String serialKey, String subject, String notAfter, int days, Long teamId, Long ugTeamId,
                     boolean uploaded, int attempt) {
        Candidate(String domain, String serialKey, String subject, String notAfter, int days, Long teamId, Long ugTeamId) {
            this(domain, serialKey, subject, notAfter, days, teamId, ugTeamId, false, 1);
        }
    }

    @Scheduled(initialDelayString = "${site.monitor.cert.intermediate-notice.initial-delay-ms:420000}",
            fixedDelayString = "${site.monitor.cert.intermediate-notice.tick-ms:3600000}")
    public void scheduledRun() {
        if (!enabled()) return;   // kapalı: tek bellek okuması, sorgu yok
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        // Gövde (DB döngüsü + e-posta gönderimleri) paylaşılan 8 iş parçacıklı havuzda değil, yan iş koşucusunda (L6);
        // kilit aynı. Koşucu yoksa (elle kurulan testler) gövde burada koşar.
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(60_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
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
        String claimedAt = ISO.format(now);

        // Her gönderim biriminin bu turda gidilecek takımları ve önceki tur sonuçları (yeniden denemede).
        Map<Candidate, Set<Long>> targets = new LinkedHashMap<>();
        Map<Candidate, Map<Long, Delivery>> previous = new HashMap<>();
        Map<Long, String> teamNames = new HashMap<>();

        // Adaylar sahiplenmeden ÖNCE okunur (2026-12-24): okuma hatasında hiçbir satır SENDING'e alınmamış olur.
        List<Candidate> candidates = candidates(threshold, now);
        List<Candidate> teamless = new ArrayList<>();
        List<Claimed> undo = new ArrayList<>();
        int retried, claimed = 0, already = 0;
        try {
            retried = claimRetries(now, claimedAt, targets, previous, teamNames, undo);
            for (Candidate c : candidates) {
                if (!claim(c, threshold, claimedAt)) { already++; continue; }
                undo.add(new Claimed(c.domain(), c.serialKey(), 0, null));
                claimed++;
                Set<Long> owners = owners(c);
                if (owners.isEmpty()) teamless.add(c); else targets.put(c, owners);
            }
        } catch (RuntimeException e) {
            // Gönderime geçilmedi: sahiplenilen satırlar geri bırakılır (yeniden deneme → RETRY, yeni → silinir).
            releaseClaims(undo, claimedAt);
            throw e;
        }
        if (targets.isEmpty() && teamless.isEmpty()) return new Result(0, already, 0, stale, false, retried, 0);

        // Takım başına tek özet (SY ve UG ayrı; aynı takım bir kez; yeni + yeniden denenen satırlar birlikte).
        Map<Long, List<Candidate>> byTeam = new LinkedHashMap<>();
        for (var e : targets.entrySet()) {
            for (Long t : e.getValue()) byTeam.computeIfAbsent(t, k -> new ArrayList<>()).add(e.getKey());
        }
        String appUrl = safeAppUrl();
        Map<Candidate, Map<Long, Delivery>> outcomes = new LinkedHashMap<>();
        int notified = 0;
        for (var e : byTeam.entrySet()) {
            Delivery d;
            try {
                d = sendToTeam(e.getKey(), e.getValue(), appUrl, teamNames);
            } catch (RuntimeException ex) {
                log.warn("Ara sertifika bitiş bildirimi takım {} için gönderilemedi: {}", e.getKey(), ex.toString());
                saveLog(teamNames.getOrDefault(e.getKey(), "Takım #" + e.getKey()), List.of(), "Ara sertifika bitişi",
                        "FAILED: bildirim hazırlanamadı (" + ex.getClass().getSimpleName() + ")");
                d = Delivery.FAILED;
            }
            if (d == Delivery.DELIVERED) notified++;
            for (Candidate c : e.getValue()) outcomes.computeIfAbsent(c, k -> new LinkedHashMap<>()).put(e.getKey(), d);
        }
        String finishedAt = ISO.format(now);
        for (Candidate c : teamless) {
            saveLog("-", List.of(), IntermediateExpiryMail.subject(null, List.of(row(c))), SKIP_NO_TEAM);
            finish(c, claimedAt, ST_SKIPPED, SKIP_NO_TEAM, null, finishedAt);
        }
        int gaveUp = 0;
        for (Candidate c : targets.keySet()) {
            Map<Long, Delivery> merged = new LinkedHashMap<>(previous.getOrDefault(c, Map.of()));
            merged.putAll(outcomes.getOrDefault(c, Map.of()));
            Decision dec = decide(merged, c.attempt());
            if (dec.gaveUp()) {
                gaveUp++;
                for (var r : merged.entrySet()) {
                    if (r.getValue() != Delivery.FAILED) continue;
                    saveLog(teamNames.getOrDefault(r.getKey(), "Takım #" + r.getKey()), List.of(),
                            IntermediateExpiryMail.subject(null, List.of(row(c))), STATUS_GAVE_UP);
                }
                log.warn("Ara sertifika bitiş bildirimi {} denemede ulaşmadı — vazgeçildi ({} / {})", c.attempt(), c.domain(), c.serialKey());
            }
            finish(c, claimedAt, dec.state(), dec.detail(), encode(merged), finishedAt);
        }
        log.info("Ara sertifika bitiş bildirimi: {} yeni ara sertifika, {} yeniden deneme, {} takım bildirildi (eşik {} gün)",
                claimed, retried, notified, threshold);
        return new Result(claimed, already, notified, stale, false, retried, gaveUp);
    }

    enum Delivery { DELIVERED, FAILED, NONE }

    /** Satır kararı. {@code gaveUp} = ulaşılamayan takım için deneme tavanı doldu (iz yazılır). */
    record Decision(String state, String detail, boolean gaveUp) { }

    /**
     * Satırın bu turdaki son durumu (takım → sonuç, ilk denemeden bu yana birleşik):
     * hepsi ulaştı → SENT; ulaşılamayan (FAILED) takım varsa ve deneme tavanı dolmadıysa → RETRY; tavan dolduysa →
     * ulaşan varsa PARTIAL, yoksa FAILED (vazgeçildi); ulaşılamayan yok ama bir kısmı denenmedi (pasif takım, alıcı yok) →
     * PARTIAL; hiçbiri denenmedi → SKIPPED.
     */
    static Decision decide(Map<Long, Delivery> results, int attempts) {
        long total = results.size();
        long delivered = results.values().stream().filter(d -> d == Delivery.DELIVERED).count();
        long failed = results.values().stream().filter(d -> d == Delivery.FAILED).count();
        if (total > 0 && delivered == total) return new Decision(ST_SENT, null, false);
        if (failed > 0) {
            if (attempts < MAX_ATTEMPTS) {
                return new Decision(ST_RETRY, "yeniden denenecek (deneme " + attempts + " / " + MAX_ATTEMPTS + ")", false);
            }
            return new Decision(delivered > 0 ? ST_PARTIAL : ST_FAILED,
                    attempts + " denemede " + (delivered > 0 ? "bazı takımlara" : "hiçbir takıma") + " ulaşmadı — vazgeçildi", true);
        }
        if (delivered > 0) return new Decision(ST_PARTIAL, "bazı takımlara ulaşmadı", false);
        return new Decision(ST_SKIPPED, SKIP_NO_RECIPIENT, false);
    }

    /** Eski imza (testler): sıralı sonuç listesi, ilk deneme. */
    static String[] rowState(List<Delivery> ds) {
        Map<Long, Delivery> m = new LinkedHashMap<>();
        long i = 0;
        for (Delivery d : ds) m.put(++i, d);
        Decision dec = decide(m, 1);
        return new String[] {dec.state(), dec.detail()};
    }

    /** {@code 1:D,2:F} biçimi. */
    static String encode(Map<Long, Delivery> results) {
        if (results == null || results.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (var e : results.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue().name().charAt(0));
        }
        return clip(sb.toString(), LOG_FIELD_MAX);
    }

    /** {@link #encode} tersine; bozuk parça yok sayılır, en çok 10 takım. */
    static Map<Long, Delivery> decode(String s) {
        Map<Long, Delivery> out = new LinkedHashMap<>();
        if (s == null || s.isBlank()) return out;
        int n = 0;
        for (String part : s.split(",")) {
            if (++n > 10) break;
            int i = part.indexOf(':');
            if (i <= 0 || i == part.length() - 1) continue;
            try {
                long team = Long.parseLong(part.substring(0, i).trim());
                char c = part.charAt(i + 1);
                Delivery d = c == 'D' ? Delivery.DELIVERED : c == 'F' ? Delivery.FAILED : c == 'N' ? Delivery.NONE : null;
                if (d != null) out.put(team, d);
            } catch (NumberFormatException ignored) {
                // bozuk parça
            }
        }
        return out;
    }

    /**
     * Zamanı gelmiş RETRY satırlarını koşullu UPDATE ile yeniden sahiplenir; yalnız ulaşılamayan (FAILED) takımlar hedef olur.
     * Ara sertifika dolduysa ya da envanter kaydı pasif / silinmişse yeniden denenmez: satır kapanır, her ulaşılamayan takım
     * için iz kalır. Okuma hatası: bu tur yeniden deneme yok (sonraki tur).
     */
    int claimRetries(Instant now, String claimedAt, Map<Candidate, Set<Long>> targets,
                     Map<Candidate, Map<Long, Delivery>> previous, Map<Long, String> teamNames) {
        return claimRetries(now, claimedAt, targets, previous, teamNames, null);
    }

    /** Bu turda sahiplenilen satır: {@code prevClaimedAt} null = yeni sahiplenme; değilse yeniden denemenin önceki hâli. */
    record Claimed(String domain, String serial, int prevAttempts, String prevClaimedAt) { }

    /** Gönderime geçmeden hata: her satır kendi koşullu sorgusuyla geri bırakılır; biri yazılamazsa diğerleri yine denenir. */
    private void releaseClaims(List<Claimed> undo, String claimedAt) {
        for (Claimed c : undo) {
            try {
                if (c.prevClaimedAt() == null) {
                    jdbc.update(SQL_RELEASE_NEW, c.domain(), c.serial(), claimedAt);
                } else {
                    jdbc.update(SQL_RELEASE_RETRY, c.prevAttempts(), c.prevClaimedAt(), c.domain(), c.serial(), claimedAt);
                }
            } catch (RuntimeException e) {
                // Geri bırakılamadı: satır SENDING kalır → bir saat sonra UNKNOWN + iz (yeniden gönderilmez)
                log.warn("Ara sertifika bildirimi sahiplenmesi geri bırakılamadı ({} / {}): {}", c.domain(), c.serial(), e.toString());
            }
        }
    }

    int claimRetries(Instant now, String claimedAt, Map<Candidate, Set<Long>> targets,
                     Map<Candidate, Map<Long, Delivery>> previous, Map<Long, String> teamNames, List<Claimed> undo) {
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SQL_RETRY_DUE, ISO.format(now.minusMillis(RETRY_GAP_MS)));
        } catch (RuntimeException e) {
            log.warn("Ara sertifika bildirimi yeniden deneme satırları okunamadı (sonraki turda): {}", e.toString());
            return 0;
        }
        if (rows.isEmpty()) return 0;
        Set<String> domains = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) domains.add(String.valueOf(r.get("domain")));
        Map<String, CertificateInventory> invByDomain = new HashMap<>();
        try {
            for (CertificateInventory inv : inventoryRepo.findByDomainIn(domains)) {
                if (inv != null && Boolean.TRUE.equals(inv.getActive()) && inv.getDeletedAt() == null) invByDomain.put(inv.getDomain(), inv);
            }
        } catch (RuntimeException e) {
            log.warn("Ara sertifika bildirimi yeniden denemesi: envanter okunamadı (sonraki turda): {}", e.toString());
            return 0;
        }
        String finishedAt = ISO.format(now);
        int n = 0;
        for (Map<String, Object> r : rows) {
            String domain = String.valueOf(r.get("domain"));
            String serial = String.valueOf(r.get("serial_key"));
            String seenAt = String.valueOf(r.get("claimed_at"));
            String notAfter = r.get("not_after") == null ? null : String.valueOf(r.get("not_after"));
            Map<Long, Delivery> prev = decode(r.get("team_results") == null ? null : String.valueOf(r.get("team_results")));
            Set<Long> failedTeams = new LinkedHashSet<>();
            for (var e : prev.entrySet()) if (e.getValue() == Delivery.FAILED) failedTeams.add(e.getKey());
            int attempts = r.get("attempts") instanceof Number num ? num.intValue() : 1;
            Integer days = CertLastKnown.daysUntil(notAfter, now);
            CertificateInventory inv = invByDomain.get(domain);
            String closeReason = failedTeams.isEmpty() ? SKIP_NO_RECIPIENT
                    : days == null || days < 0 ? SKIP_RETRY_EXPIRED
                    : inv == null ? SKIP_RETRY_INACTIVE : null;
            if (closeReason != null) {
                boolean anyDelivered = prev.values().stream().anyMatch(d -> d == Delivery.DELIVERED);
                String state = anyDelivered ? ST_PARTIAL : failedTeams.isEmpty() ? ST_SKIPPED : ST_FAILED;
                int closed = jdbc.update(SQL_RETRY_CLOSE, state, clip(closeReason, LOG_FIELD_MAX), finishedAt, domain, serial, seenAt);
                if (closed == 1) {
                    for (Long t : failedTeams) saveLog("Takım #" + t, List.of(), "Ara sertifika bitişi: " + domain, closeReason);
                }
                continue;
            }
            int claimed = jdbc.update(SQL_RETRY_CLAIM, attempts + 1, claimedAt, clip(SchedulerService.instanceId(), 100),
                    domain, serial, seenAt);
            if (claimed != 1) continue;   // başka pod aldı / durum değişti
            if (undo != null) undo.add(new Claimed(domain, serial, attempts, seenAt));
            Long team = r.get("team_id") instanceof Number t ? t.longValue() : null;
            Long ug = r.get("ug_team_id") instanceof Number u ? u.longValue() : null;
            String subject = r.get("intermediate_subject") == null ? null : String.valueOf(r.get("intermediate_subject"));
            Candidate c = new Candidate(domain, serial, subject, notAfter, days, team, ug, inv.isManual(), attempts + 1);
            targets.put(c, failedTeams);
            previous.put(c, prev);
            n++;
        }
        return n;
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
            out.addAll(fromChain(e.getKey(), e.getValue(), threshold, now, inv.getTeamId(), inv.getUgTeamId(), inv.isManual()));
        }
        return out;
    }

    /** Zincir JSON'undan eşik içindeki, dolmamış yaprak-olmayan sertifikalar (en çok 10 girdi okunur). */
    static List<Candidate> fromChain(String domain, String chainJson, int threshold, Instant now, Long teamId, Long ugTeamId) {
        return fromChain(domain, chainJson, threshold, now, teamId, ugTeamId, false);
    }

    static List<Candidate> fromChain(String domain, String chainJson, int threshold, Instant now, Long teamId, Long ugTeamId,
                                     boolean uploaded) {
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
            String rawNotAfter = textOrNull(e.get("not_after"));
            Instant at = CertLastKnown.parse(rawNotAfter);
            Integer days = CertLastKnown.daysUntil(rawNotAfter, now);   // okuma anında — kontrol eski olabilir
            if (at == null || days == null || days < 0 || days > threshold) continue;
            // Saklama kuralı not_after'ı metin olarak keser: her zaman aynı biçimde (UTC, saniye) yazılır.
            String notAfter = ISO.format(at);
            String serial = textOrNull(e.get("serial_number"));
            String key = serial == null || serial.isBlank() ? "na:" + notAfter : serial.trim();
            if (key.length() > 128) key = key.substring(0, 128);
            if (!seen.add(key)) continue;
            out.add(new Candidate(domain, key, textOrNull(e.get("subject")), notAfter, days, teamId, ugTeamId, uploaded, 1));
        }
        return out;
    }

    /** Gönderimden önce sahiplen: INSERT; benzersiz kısıt ihlali = zaten sahiplenilmiş/gönderilmiş. */
    boolean claim(Candidate c, int threshold, String claimedAt) {
        try {
            Integer n = jdbc.queryForObject(SQL_EXISTS, Integer.class, c.domain(), c.serialKey());
            if (n != null && n > 0) return false;
            return jdbc.update(SQL_CLAIM, c.domain(), c.serialKey(), threshold, clip(c.subject(), 500), c.notAfter(), c.days(),
                    c.teamId(), c.ugTeamId(), claimedAt, clip(SchedulerService.instanceId(), 100), claimedAt) == 1;
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
    }

    private void finish(Candidate c, String claimedAt, String state, String detail, String teamResults, String finishedAt) {
        try {
            jdbc.update(SQL_FINISH, state, clip(detail, LOG_FIELD_MAX), finishedAt, teamResults, c.domain(), c.serialKey(), claimedAt);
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
                            + "WHERE domain = ? AND serial_key = ? AND state = 'SENDING' AND claimed_at = ?",
                    STATUS_RESULT_UNKNOWN, ISO.format(now), domain, r.get("serial_key"), r.get("claimed_at"));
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
        return new IntermediateExpiryMail.Row(c.domain(), c.subject(), c.notAfter(), c.days(), c.uploaded());
    }

    /** Takıma tek özet: e-posta (alıcı varsa) + üyelere push. */
    private Delivery sendToTeam(Long teamId, List<Candidate> rows, String appUrl, Map<Long, String> teamNames) {
        String teamName;
        Team team;
        try {
            team = teamRepo.findById(teamId).orElse(null);
            teamName = team != null && team.getName() != null ? team.getName() : "Takım #" + teamId;
        } catch (RuntimeException ex) {
            saveLog("Takım #" + teamId, List.of(), "Ara sertifika bitişi", RECIPIENTS_UNREADABLE);
            return Delivery.FAILED;
        }
        teamNames.put(teamId, teamName);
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
                int attempt = rows.stream().mapToInt(Candidate::attempt).max().orElse(1);
                Candidate first = rows.get(0);
                String label = first.domain() + (first.uploaded() ? " (yüklenen)" : "");
                String labelEn = first.domain() + (first.uploaded() ? " (uploaded)" : "");
                String msg = rows.size() == 1
                        ? label + " ara sertifikası " + (nearest <= 0 ? "bugün bitiyor" : nearest + " gün sonra bitiyor")
                        : rows.size() + " sertifikanın ara sertifikası yakında bitiyor (en yakını " + nearest + " gün)";
                String msgEn = rows.size() == 1
                        ? "Intermediate certificate of " + labelEn + (nearest <= 0 ? " expires today" : " expires in " + nearest + " days")
                        : "Intermediate certificates of " + rows.size() + " certificates expire soon (nearest " + nearest + " days)";
                // Yeniden denemede yeni anahtar: ilk denemenin atlanan / sınırlanan push satırları yeni denemeyi durdurmaz.
                String dedupe = "cin:" + teamId + ":" + rows.stream().map(c -> c.domain() + "/" + c.serialKey())
                        .reduce((a, b) -> a + "," + b).orElse("") + (attempt > 1 ? ":r" + attempt : "");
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
