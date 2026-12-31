package com.sitemonitor.service.dbquery;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.model.DbQueryCheck;
import com.sitemonitor.model.DbQueryMonitor;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.SecretCipher;
import com.sitemonitor.util.Msg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

/**
 * Bir izlemenin tek çalıştırmasını uçtan uca yürütür (sözleşme §2–§3): bağlantıyı bulur ve parolayı çözer, sorguyu YENİDEN
 * denetler ({@link DbQuerySqlGuard}), eşzamanlılık izinlerini alır (pod / bağlantı), çalıştırır ({@link DbQueryRunner}),
 * kuralları değerlendirir ({@link DbQueryEvaluator}; değişim kuralının tabanı {@code DbQueryCheckRepository
 * .findRecentScheduledOk} — {@link Run}; akıllı kuralların — olağan dışı / donmuş değer — geçmişi {@link DbQueryHistory}, TEK
 * sorgu), yavaş sorguyu işaretler, mail / alarm satırlarını seçer + maskeler, bağlantı
 * sağlığını yazar. Kontrol satırını YAZMAZ ve alarm DEĞERLENDİRMEZ (zamanlayıcının işi). Asla fırlatmaz.
 *
 * <p><b>İzinler</b> canlı ayardan okunur ({@code site.monitor.dbquery.max-concurrency}, {@code …per-connection-concurrency})
 * ve HER ZAMAN önce bağlantı, sonra pod izni alınır (2026-10-31 inceleme O1): pod iznini tutarken bağlantı izni BEKLENMEZ —
 * yavaş bir veritabanının izlemeleri pod izinlerini kapıp öteki bağlantıların izlemelerini durduramaz. Zamanlanmış
 * çalıştırmalar paylaşılan havuzlarda izin BEKLEMEZ: tarama {@link #tryReserve} ile izni bekletmeden ayırır, ayrılan
 * çalıştırma bu sınıfın kendi sınırlı havuzunda koşar ({@link #runReserved}; iş parçacıkları {@value #RUN_THREAD_PREFIX}N,
 * en çok {@value #RUN_THREADS}). Teyit / kurtarma yeniden kontrolü (MOS havuzu) izni en çok {@value #RECHECK_WAIT_MS} ms,
 * elle / deneme {@value #INTERACTIVE_WAIT_MS} ms bekler; alınamazsa çalıştırma ATLANIR ({@code SKIPPED} / {@code DB_BUSY} —
 * satır yazılmaz, alarm yok). Ayrıştırma zaman / izin sınırına takılan güvenlik denetimi de ATLAMA sayılır (yük altında
 * sahte FAIL alarmı açılmasın); gerçek red ise FAIL {@code DB_GUARD_REJECTED}'dir ve sorgu ÇALIŞMAZ.
 */
@Service
public class DbQueryCheckerService {

    private static final Logger log = LoggerFactory.getLogger(DbQueryCheckerService.class);

    public static final String STATUS_OK = "OK", STATUS_BREACH = "BREACH", STATUS_FAIL = "FAIL", STATUS_SKIPPED = "SKIPPED",
            /**
             * r177 (H-2): sorgu çalıştı ama en az bir kural KANIT EKSİKLİĞİYLE değerlendirilemedi ve karar ihlal değil — ne
             * sağlıklı ne kesinti ("değerlendirilemedi", nötr). Kontrol satırının {@code status}'u; {@code ok} = true.
             */
            STATUS_UNKNOWN = "UNKNOWN";

    /** Çalıştırıcı hata kodları (kalıcı) — {@code failure_reason}. */
    public static final String DB_UNREACHABLE = DbQueryErrors.DB_UNREACHABLE, DB_DNS = DbQueryErrors.DB_DNS,
            DB_TIMEOUT = DbQueryErrors.DB_TIMEOUT, DB_AUTH = DbQueryErrors.DB_AUTH,
            DB_SQL_ERROR = DbQueryErrors.DB_SQL_ERROR, DB_DRIVER = DbQueryErrors.DB_DRIVER,
            DB_BLOCKED = DbQueryErrors.DB_BLOCKED, DB_ACCOUNT_WRITABLE = DbQueryErrors.DB_ACCOUNT_WRITABLE;

    public static final String DB_GUARD_REJECTED = "DB_GUARD_REJECTED", DB_PROFILE_MISSING = "DB_PROFILE_MISSING",
            DB_PROFILE_OTHER_TEAM = "DB_PROFILE_OTHER_TEAM", DB_SECRET_UNREADABLE = "DB_SECRET_UNREADABLE",
            DB_BUSY = "DB_BUSY",
            /** V-A: kimlik doğrulama devresi açık — bağlanılmadı (CONFIG; kesinti sınıfı DEĞİL). Kalıcı kod. */
            DB_AUTH_BREAKER_OPEN = DbConnectionGuard.DB_AUTH_BREAKER_OPEN,
            /** V-A: bağlantının günlük çalıştırma sınırı doldu — çalıştırma ATLANDI. Kalıcı kod. */
            DB_DAILY_LIMIT = DbConnectionGuard.DB_DAILY_LIMIT,
            /** SKIPPED kodu: SiteMonitor'ün kendi tarafında beklenmeyen hata (izlenen veritabanının suçu değil — alarm yok). */
            DB_INTERNAL = "DB_INTERNAL";

    public static final String KEY_MAX_CONCURRENCY = "site.monitor.dbquery.max-concurrency",
            KEY_PER_CONNECTION = "site.monitor.dbquery.per-connection-concurrency",
            KEY_MAX_TIMEOUT = "site.monitor.dbquery.max-timeout-seconds",
            KEY_MAX_ROWS_CAP = "site.monitor.dbquery.max-rows-cap",
            KEY_MAIL_MAX_ROWS = "site.monitor.dbquery.mail-max-rows",
            KEY_MAIL_MAX_COLUMNS = "site.monitor.dbquery.mail-max-columns",
            KEY_PLAN_MODE = "site.monitor.dbquery.plan-check-mode",
            KEY_MAX_PLAN_COST = "site.monitor.dbquery.max-plan-cost",
            KEY_MAX_PLAN_ROWS = "site.monitor.dbquery.max-plan-rows",
            /** r177: yazabilen / yönetici hesap — OFF (denetleme) | WARN (denetle, uyar; varsayılan) | BLOCK (reddet). */
            KEY_WRITABLE_MODE = "site.monitor.dbquery.writable-account-mode";

    /** Yazabilen hesap ayarının değerleri. */
    public static final String WRITABLE_OFF = "OFF", WRITABLE_WARN = "WARN", WRITABLE_BLOCK = "BLOCK";

    /** Oturum uygulama adı / sorgu başı yorumu (r177, DBA izlenebilirliği): {@code SiteMonitor dbq#<id>}, deneme. */
    public static final String APP_NAME_PREFIX = "SiteMonitor dbq#", APP_NAME_TEST = "SiteMonitor dbq-test";
    /** BLOCK kipinde "salt-okur" kararının bellekte geçerlilik süresi (her çalıştırmada katalog sorgusu olmasın). */
    static final long READ_ONLY_CACHE_MS = 10L * 60 * 1000;
    static final int READ_ONLY_CACHE_MAX = 1_000;
    /** Mevsimsel taban: hedef ana en çok ± bu kadar (ve aralığın yarısı) uzaklıktaki zamanlanmış çalıştırma. */
    static final long SEASONAL_TOLERANCE_MAX_MS = 30L * 60 * 1000;

    static final long SCHEDULED_WAIT_MS = 30_000, INTERACTIVE_WAIT_MS = 10_000;
    /**
     * Teyit / kurtarma yeniden kontrolünün izin beklemesi (MOS'un paylaşılan teyit / kurtarma havuzunda koşar; 2026-10-31
     * ikinci tur O-1: 2 sn yük altında teyidi ATLATIP alarmı o dönem kaybettiriyordu). Hâlâ izin yoksa zamanlayıcı teyitte
     * zinciri başlatan zamanlanmış ölçümü kanıt sayar (ölçülemeyen teyit = ilk ölçüm geçerli), kurtarmada "atlandı" der.
     */
    static final long RECHECK_WAIT_MS = 10_000;
    /** Zamanlanmış çalıştırma havuzu: iş parçacığı adı öneki (kalıcı — günlük / iş parçacığı dökümü) ve üst sınır. */
    public static final String RUN_THREAD_PREFIX = "dbquery-run-";
    static final int RUN_THREADS = 32, RUN_QUEUE = 256;
    /** Kapanışta koşan sorguların bitmesi için en çok beklenen süre (ortak yok etme bütçesinden). */
    static final long SHUTDOWN_WAIT_MS = 1_000;

    /**
     * Çalıştırmanın türü — değişim kuralının TABANINI belirler (2026-10-31 inceleme Y1, ikinci tur O-2 / D-7).
     * <ul>
     *   <li>{@link #SCHEDULED}: önceki zamanlanmış çalıştırma (son zamanlanmış ok satırı).</li>
     *   <li>{@link #RECHECK} (teyit / kurtarma): zinciri BAŞLATAN zamanlanmış çalıştırmanın ({@link Anchor}) KULLANDIĞI
     *       taban — o satırdan önceki en yeni zamanlanmış ok satırı. Taban zincir boyunca SABİTTİR: zincir sürerken yeni
     *       zamanlanmış satır yazılsa da değişmez (aralık teyit zincirinden kısaysa ihlal eden satır taban olup "değişim yok"
     *       görünmesin). Çapa yoksa {@link #MANUAL} kuralı.</li>
     *   <li>{@link #MANUAL} ("Şimdi kontrol et"): tetikleyen = son zamanlanmış satır; taban = ondan önceki en yeni zamanlanmış
     *       ok satırı (açık değişim alarmı sahte kapanmasın). Ondan önce satır yoksa (yalnız ilk planlı çalışma koştu) son
     *       zamanlanmış satırın kendisi — kullanıcı "ilk çalıştırma" görmesin (D-7; o durumda açık değişim alarmı olamaz).</li>
     * </ul>
     * Teyit / elle satırları bant dışıdır (zamanlayıcı {@code recheck} / {@code manual} işaretiyle yazar, taban olmazlar).
     */
    public enum Run { SCHEDULED, RECHECK, MANUAL }

    /**
     * Teyit / kurtarma zincirini başlatan zamanlanmış çalıştırma (değişim tabanının çapası): satırın {@code checked_at}'i
     * (UTC ISO) ve kimliği (aynı saniyedeki satırları ayırır; bilinmiyorsa null).
     */
    public record Anchor(String checkedAt, Long checkId) {}

    /** Bekletmeden ayrılmış izin ({@link #tryReserve}); {@link #runReserved} bırakır, gönderilemezse çağıran bırakır. */
    public interface Reservation {
        /** İzni bırakır (birden çok çağrı güvenli). */
        void release();
    }
    static final int MAIL_CELL_CHARS = 200;
    public static final String MASK = "••••";
    static final int DEFAULT_TIMEOUT = 30, DEFAULT_MAX_ROWS = 1_000, MIN_TIMEOUT = 5;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param status         OK | BREACH | FAIL | SKIPPED (SKIPPED = pod / bağlantı izni alınamadı; satır yazılmaz, alarm yok)
     * @param level          NONE | WARNING | CRITICAL (BREACH seviyesi)
     * @param columnInfo     sorgunun TÜM kolonları (≤ 100) — ad + tür (satır verisi değil)
     * @param mailColumns    mail / alarm satırlarına seçilen kolonlar (mail_columns ya da ilk N)
     * @param mailRows       mail / alarm satırları: ≤ mail-max-rows × mailColumns, hücre ≤ 200 karakter, maskeli kolonlar
     *                       "••••"; YALNIZ mail_include_rows açıkken dolu — UI'ya (deneme ucu dahil) ASLA dönmez
     * @param maskedColumns  maskelenen kolon adları (mailColumns içinden)
     * @param rowsTruncated  mailRows satır / kolon sınırında kesildi
     * @param failureReason  FAIL kodu (DB_UNREACHABLE, DB_DNS, DB_TIMEOUT, DB_AUTH, DB_SQL_ERROR, DB_DRIVER, DB_BLOCKED,
     *                       DB_GUARD_REJECTED, DB_PROFILE_MISSING, DB_PROFILE_OTHER_TEAM, DB_SECRET_UNREADABLE) ya da
     *                       SKIPPED kodu (DB_BUSY — izin dolu ya da denetim süre sınırında; DB_INTERNAL — iç hata)
     * @param error          maskeli hata metni (≤ 500)
     * @param checkedAt      UTC ISO (yyyy-MM-dd'T'HH:mm:ss)
     */
    public record Result(String status, String level, long durationMs, Integer rowCount, boolean rowCountCapped,
                         List<DbQueryRunner.Column> columnInfo, List<String> mailColumns, List<List<String>> mailRows,
                         List<String> maskedColumns, boolean rowsTruncated, List<DbQueryEvaluator.RuleResult> ruleResults,
                         Double metricValue, boolean slow, String error, String failureReason, String checkedAt,
                         String sqlHash, Long profileId, String serverVersion, Map<String, String> queryWindow,
                         Long windowEndMs) {

        public Result {
            // Pencere yoksa boş harita (null değil): çağıranlar tek kuralla okur
            queryWindow = queryWindow == null ? Map.of() : queryWindow;
        }

        /** V-C öncesi biçim (sorgu penceresi yok) — yer tutucusuz sorgu ve eski çağıranlar. */
        public Result(String status, String level, long durationMs, Integer rowCount, boolean rowCountCapped,
                      List<DbQueryRunner.Column> columnInfo, List<String> mailColumns, List<List<String>> mailRows,
                      List<String> maskedColumns, boolean rowsTruncated, List<DbQueryEvaluator.RuleResult> ruleResults,
                      Double metricValue, boolean slow, String error, String failureReason, String checkedAt,
                      String sqlHash, Long profileId, String serverVersion) {
            this(status, level, durationMs, rowCount, rowCountCapped, columnInfo, mailColumns, mailRows, maskedColumns,
                    rowsTruncated, ruleResults, metricValue, slow, error, failureReason, checkedAt, sqlHash, profileId,
                    serverVersion, null, null);
        }

        /** Sorgu penceresini (yer tutucu → çözülen değer) taşıyan kopya; {@code null} = değişmez. */
        public Result withQueryWindow(Map<String, String> window) {
            if (window == null || window.isEmpty()) return this;
            return new Result(status, level, durationMs, rowCount, rowCountCapped, columnInfo, mailColumns, mailRows,
                    maskedColumns, rowsTruncated, ruleResults, metricValue, slow, error, failureReason, checkedAt, sqlHash,
                    profileId, serverVersion, Map.copyOf(window), windowEndMs);
        }
    }

    /**
     * @param verdict OK | WARN | BLOCK | UNKNOWN | OFF (ayar {@code site.monitor.dbquery.plan-check-mode} + eşikler; OFF = r177
     *                "denetlenmedi" — ayar kapalı, maliyet hiç ölçülmedi; asla "uygun" değil)
     */
    public record PlanVerdict(boolean supported, String verdict, Double cost, Double rows, String message) {}

    /** Kayıtlı parola çözülemedi (anahtar değişti / bozuk değer). */
    public static final class SecretUnreadableException extends IllegalStateException {
        public SecretUnreadableException() { super("bağlantı parolası çözülemedi"); }
    }

    private final DbConnectionProfileRepository profiles;
    private final DbQueryCheckRepository checks;
    private final SecretCipher cipher;
    private final DbQueryRunner runner;
    private final AppSettingsService settings;

    /**
     * Akıllı kuralların geçmiş okuması (dbq2 D, {@link DbQueryHistory#readAll}) — KENDİ sorgu zaman aşımıyla
     * ({@link DbQueryHistory#timed}, {@value DbQueryHistory#QUERY_TIMEOUT_SECONDS} sn; paylaşılan şablonun soket süresini
     * beklemez — D6); yokken (elle kurulan testler) geçmiş "okunamadı" sayılır (kanıt eksikliği — asla sessizce "taban
     * kuruluyor" değil).
     */
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    private final Permits podPermits = new Permits();
    /** İzin bekleme süreleri (ms) — testler kısaltır. */
    private volatile long scheduledWaitMs = SCHEDULED_WAIT_MS, interactiveWaitMs = INTERACTIVE_WAIT_MS,
            recheckWaitMs = RECHECK_WAIT_MS;
    private final Map<Long, Permits> connectionPermits = new ConcurrentHashMap<>();
    /** BLOCK kipi: bağlantı (kimlik + düzenleme anı + kullanıcı) → "salt-okur doğrulandı" anı (ms). Yalnız OLUMLU sonuç. */
    private final Map<String, Long> readOnlyConfirmed = new ConcurrentHashMap<>();
    /** Bir izin bırakıldı — {@link #awaitRelease} bekleyen taramayı uyandırır. */
    private final Object releaseSignal = new Object();
    /** Zamanlanmış çalıştırma havuzu (ilk kullanımda kurulur; kapanışta {@link #shutdown}). */
    private volatile java.util.concurrent.ThreadPoolExecutor runPool;
    private volatile boolean closing;

    public DbQueryCheckerService(DbConnectionProfileRepository profiles, DbQueryCheckRepository checks,
                                 SecretCipher cipher, DbQueryRunner runner, AppSettingsService settings) {
        this.profiles = profiles;
        this.checks = checks;
        this.cipher = cipher;
        this.runner = runner;
        this.settings = settings;
    }

    /**
     * Bağlantı koruması (V-A): kimlik doğrulama devresi, günlük çalıştırma sınırı, parola süresi kaydı. Yokken (elle kurulan
     * testler) davranış öncekiyle birebir aynıdır.
     */
    private DbConnectionGuard connGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setConnectionGuard(DbConnectionGuard connGuard) { this.connGuard = connGuard; }

    /** Akıllı kural geçmişinin okunacağı veritabanı (Spring; testler / elle kurulum da) — zaman aşımlı kopya saklanır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJdbc(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.jdbc = DbQueryHistory.timed(jdbc); }

    /** Test: geçmiş okumasının şablonu (zaman aşımı denetimi). */
    org.springframework.jdbc.core.JdbcTemplate historyJdbc() { return jdbc; }

    // ── Giriş noktaları ──────────────────────────────────────────────────────

    /** Kayıtlı izlemenin çalıştırması ({@code manual} → {@link Run#MANUAL}, değilse {@link Run#SCHEDULED}). */
    public Result check(DbQueryMonitor m, boolean manual) {
        return check(m, manual ? Run.MANUAL : Run.SCHEDULED);
    }

    /** Teyit / kurtarma yeniden kontrolü ({@link Run#RECHECK}) çapasız — taban {@link Run#MANUAL} kuralıyla. */
    public Result recheck(DbQueryMonitor m) {
        return recheck(m, null);
    }

    /**
     * Teyit / kurtarma yeniden kontrolü ({@link Run#RECHECK}): izin en çok {@value #RECHECK_WAIT_MS} ms beklenir; değişim
     * tabanı zinciri başlatan çalıştırmaya ({@code anchor}) sabitlenir.
     */
    public Result recheck(DbQueryMonitor m, Anchor anchor) {
        try {
            return execute(m, m == null ? null : m.getId(), Run.RECHECK, anchor, true, recheckWaitMs, true, null);
        } catch (RuntimeException e) {
            return internalError(m, e);
        }
    }

    /** Kayıtlı izlemenin çalıştırması; bağlantı sağlığını yazar. İzin türüne göre beklenir (sınıf belgesi). */
    public Result check(DbQueryMonitor m, Run run) {
        Run kind = run == null ? Run.SCHEDULED : run;
        long wait = switch (kind) {
            case MANUAL -> interactiveWaitMs;
            case RECHECK -> recheckWaitMs;
            case SCHEDULED -> scheduledWaitMs;
        };
        try {
            return execute(m, m == null ? null : m.getId(), kind, null, true, wait, true, null);
        } catch (RuntimeException e) {
            return internalError(m, e);
        }
    }

    /**
     * Zamanlanmış çalıştırmanın izinlerini BEKLEMEDEN ayırır — önce bağlantı, sonra pod (sınıf belgesi). İzin yoksa ya da
     * kapanış başladıysa null: tarama bu izlemeyi bir sonraki izin bırakılışında yeniden dener ({@link #awaitRelease}).
     */
    public Reservation tryReserve(DbQueryMonitor m) {
        if (closing || m == null) return null;
        return acquire(m.getProfileId(), 0);
    }

    /** Bir izin bırakılana ya da {@code ms} dolana dek bekler (tarama iş parçacığı; kesilirse bayrağı geri koyar). */
    public void awaitRelease(long ms) {
        if (ms <= 0) return;
        synchronized (releaseSignal) {
            try {
                releaseSignal.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Ayrılmış izinle zamanlanmış çalıştırmayı bu sınıfın sınırlı havuzunda koşar; sonuç gelince {@code then} (zamanlayıcının
     * kayıt adımı) aynı havuz iş parçacığında çalışır. İzin sorgu biter bitmez bırakılır. Havuz işi kabul etmezse (kapanış,
     * kuyruk dolu) izin bırakılır ve null döner — çağıran çalıştırmayı ATLANDI sayar.
     */
    public <T> java.util.concurrent.CompletableFuture<T> runReserved(DbQueryMonitor m, Reservation reservation,
                                                                     java.util.function.Function<Result, T> then) {
        if (reservation == null) return null;
        if (closing || then == null || !(reservation instanceof Lease lease)) {
            reservation.release();
            return null;
        }
        java.util.concurrent.CompletableFuture<T> f = new java.util.concurrent.CompletableFuture<>();
        try {
            runPool().execute(() -> {
                if (closing) {   // kuyrukta beklerken kapanış başladı — sorgu hiç çalıştırılmaz
                    lease.release();
                    f.cancel(false);
                    return;
                }
                Result res;
                try {
                    res = execute(m, m == null ? null : m.getId(), Run.SCHEDULED, null, true, 0, true, lease);
                } catch (RuntimeException e) {
                    res = internalError(m, e);
                } finally {
                    lease.release();
                }
                if (closing) {   // kapanış: kayıt adımı (veritabanı yazımı) koşmaz — tarama sonucu zaten düşer
                    f.cancel(false);
                    return;
                }
                try {
                    f.complete(then.apply(res));
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            lease.release();
            return null;
        }
        return f;
    }

    private java.util.concurrent.ThreadPoolExecutor runPool() {
        java.util.concurrent.ThreadPoolExecutor p = runPool;
        if (p != null) return p;
        synchronized (this) {
            if (runPool == null) {
                java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.ThreadPoolExecutor ex = new java.util.concurrent.ThreadPoolExecutor(RUN_THREADS,
                        RUN_THREADS, 60, java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(RUN_QUEUE), r -> {
                            Thread t = new Thread(r, RUN_THREAD_PREFIX + n.incrementAndGet());
                            t.setDaemon(true);
                            return t;
                        });
                ex.allowCoreThreadTimeOut(true);
                runPool = ex;
            }
            return runPool;
        }
    }

    /**
     * Kapanış: yeni çalıştırma / ayırma kabul edilmez, koşan sorgular ortak yok etme bütçesinden en çok
     * {@value #SHUTDOWN_WAIT_MS} ms beklenir, sonra kesilir. Havuz hiç kurulmadıysa ortak bütçeye dokunulmaz.
     */
    @jakarta.annotation.PreDestroy
    public void shutdown() {
        closing = true;
        java.util.concurrent.ThreadPoolExecutor p = runPool;
        if (p == null) return;
        p.shutdown();
        try {
            if (!p.awaitTermination(com.sitemonitor.config.ShutdownDeadline.waitMs(SHUTDOWN_WAIT_MS),
                    java.util.concurrent.TimeUnit.MILLISECONDS)) p.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.shutdownNow();
        }
    }

    /** İç hata (ör. SiteMonitor'ün kendi veritabanı) izlenen veritabanının kesintisi DEĞİLDİR → ATLA, alarm açma. */
    private Result internalError(DbQueryMonitor m, RuntimeException e) {
        log.warn("Veritabanı sorgu izlemesi çalıştırılamadı (#{}): {}", m == null ? null : m.getId(),
                e.getClass().getSimpleName());
        return skipped(m, null, DB_INTERNAL, Msg.t("Sorgu bu turda çalıştırılamadı (iç hata) · SiteMonitor tarafında "
                + "beklenmeyen bir hata oluştu; izlenen veritabanı sorumlu değil · Bir sonraki çalıştırmayı bekleyin; "
                + "sürerse yöneticinize bildirin.", "The query could not run this round (internal error) · An unexpected "
                + "error occurred on the SiteMonitor side; the monitored database is not to blame · Wait for the next "
                + "run; if it persists, tell your administrator."));
    }

    /**
     * Kaydetmeden deneme (form "Sorguyu dene"): taslağın bağlantısı + sorgusu + kuralları; değişim kuralı için
     * {@code previousForMonitorId} (düzenlenen izleme) verilirse onun önceki çalıştırması okunur. Bağlantı sağlığına YAZMAZ.
     * Mail satırları hiç seçilmez (deneme ucu satır verisi döndürmez).
     */
    public Result test(DbQueryMonitor draft, Long previousForMonitorId) {
        try {
            return execute(draft, previousForMonitorId, Run.SCHEDULED, null, false, interactiveWaitMs, false, null);
        } catch (RuntimeException e) {
            log.warn("Veritabanı sorgusu denenemedi: {}", e.getClass().getSimpleName());
            return skipped(draft, null, DB_INTERNAL, Msg.t("Sorgu denenemedi (iç hata) · Beklenmeyen bir hata oluştu · "
                    + "Biraz sonra yeniden deneyin.", "The query could not be tried (internal error) · An unexpected error "
                    + "occurred · Try again shortly."));
        }
    }

    /**
     * Bağlantı denemesi. {@code passwordOverride} null değilse kayıtlı parola yerine o kullanılır (formda yeni parola).
     * {@code profile.getId() != null} ve override yoksa sonuç sağlık kolonlarına yazılır.
     */
    public DbQueryRunner.ConnectionTest testConnection(DbConnectionProfile profile, String passwordOverride) {
        if (profile == null) return new DbQueryRunner.ConnectionTest(false, 0, null, msgProfileMissing(), DB_PROFILE_MISSING);
        DbConnectionSpec spec;
        try {
            spec = specOf(profile, passwordOverride);
        } catch (SecretUnreadableException e) {
            return new DbQueryRunner.ConnectionTest(false, 0, null, msgSecretUnreadable(), DB_SECRET_UNREADABLE);
        } catch (IllegalArgumentException e) {
            return new DbQueryRunner.ConnectionTest(false, 0, null, msgUnknownType(), DbQueryErrors.DB_DRIVER);
        }
        Lease lease = acquire(profile.getId(), interactiveWaitMs);
        if (lease == null) return new DbQueryRunner.ConnectionTest(false, 0, null, msgBusy(), DB_BUSY);
        boolean checkPrivileges = !WRITABLE_OFF.equals(writableMode());
        DbQueryRunner.ConnectionTest t;
        try {
            // V-A: bağlantı denemesi devre AÇIKKEN de yapılır (parolanın düzeldiğini gösteren yol) ama günlük sınıra sayılır
            if (connGuard != null && profile.getId() != null && !connGuard.countRun(profile))
                return new DbQueryRunner.ConnectionTest(false, 0, null, msgDailyLimit(profile), DB_DAILY_LIMIT);
            t = runner.test(spec.withAppName(APP_NAME_TEST), checkPrivileges);
        } finally {
            lease.release();
        }
        if (t == null) t = new DbQueryRunner.ConnectionTest(false, 0, null, null, DbQueryErrors.DB_DRIVER);
        if (t.privileges() != null && t.privileges().checked()) notePrivileges(profile, t.privileges());
        if (connGuard != null && profile.getId() != null && passwordOverride == null) {
            // Kayıtlı parolayla deneme: başarı devreyi kapatır, DB_AUTH sayaca eklenir. Formdaki yeni (kaydedilmemiş)
            // parolanın sonucu kayıtlı parolanın durumu hakkında bir şey söylemez — dokunulmaz.
            connGuard.afterAttempt(profile, t.ok() ? null : t.failureReason(),
                    DbConnectionGuard.loginWorked(t.ok(), t.failureReason()), false, "connection_test");
            if (t.passwordExpiry() != null) connGuard.recordExpiry(profile.getId(), t.passwordExpiry());
        }
        if (profile.getId() != null && passwordOverride == null) {
            String at = nowIso();
            try {
                profiles.recordTest(profile.getId(), at, t.ok(), (int) Math.min(Integer.MAX_VALUE, t.durationMs()),
                        t.error(), t.serverVersion());
            } catch (RuntimeException e) {
                log.warn("Bağlantı denemesi sonucu yazılamadı (#{}): {}", profile.getId(), e.getClass().getSimpleName());
            }
            // Yetki özeti yalnız denetim GERÇEKTEN yapıldıysa yazılır (başarısız bağlantı eski özeti silmesin)
            if (t.ok() && t.privileges() != null && t.privileges().checked()) {
                try {
                    profiles.recordPrivileges(profile.getId(), DbAccountPrivileges.toJson(t.privileges(), at));
                } catch (RuntimeException e) {
                    log.warn("Bağlantı yetki özeti yazılamadı (#{}): {}", profile.getId(), e.getClass().getSimpleName());
                }
            }
        }
        return t;
    }

    /** Tazelik kuralında saat dilimsiz değerlerin yorum dilimi (r177 ikinci tur, O-1) — IANA adı; GLOBAL_ONLY. */
    public static final String KEY_LOCAL_TIMEZONE = "site.monitor.dbquery.local-timezone";

    /** Ayardaki yerel dilim; boş / geçersiz / okunamazsa {@link DbQueryEvaluator#DEFAULT_LOCAL_ZONE}. */
    public java.time.ZoneId localZone() {
        try {
            String v = settings.getString(KEY_LOCAL_TIMEZONE, DbQueryEvaluator.DEFAULT_LOCAL_ZONE.getId());
            return DbQueryRules.validTimezone(v) ? java.time.ZoneId.of(v.trim()) : DbQueryEvaluator.DEFAULT_LOCAL_ZONE;
        } catch (RuntimeException e) {
            return DbQueryEvaluator.DEFAULT_LOCAL_ZONE;
        }
    }

    /** Yazabilen hesap ayarı (bilinmeyen / boş = WARN). */
    public String writableMode() {
        String v = settings.getString(KEY_WRITABLE_MODE, WRITABLE_WARN);
        String u = v == null ? WRITABLE_WARN : v.trim().toUpperCase(Locale.ROOT);
        return WRITABLE_OFF.equals(u) || WRITABLE_BLOCK.equals(u) ? u : WRITABLE_WARN;
    }

    /** Bağlantının bellek anahtarı (düzenleme / kullanıcı değişince eski "salt-okur" kararı geçmez). */
    private static String readOnlyKey(DbConnectionProfile p) {
        return p.getId() + "|" + p.getUpdatedAt() + "|" + p.getUsername() + "|" + p.getHost() + "|" + p.getDatabaseName();
    }

    /** Denetim sonucu belleğe: salt-okur doğrulandıysa anı yazılır, yazabilen / bilinmiyorsa silinir. */
    private void notePrivileges(DbConnectionProfile p, DbAccountPrivileges.Result r) {
        if (p == null || p.getId() == null || r == null) return;
        String key = readOnlyKey(p);
        if (Boolean.TRUE.equals(r.readOnly())) {
            if (readOnlyConfirmed.size() >= READ_ONLY_CACHE_MAX) readOnlyConfirmed.clear();
            readOnlyConfirmed.put(key, System.currentTimeMillis());
        } else {
            readOnlyConfirmed.remove(key);
        }
    }

    /** BLOCK kipinde bu çalıştırma yetkiyi oturumda denetlemeli mi (yakın zamanda salt-okur doğrulanmadıysa). */
    private boolean mustCheckWritable(DbConnectionProfile p) {
        if (!WRITABLE_BLOCK.equals(writableMode())) return false;
        Long at = p.getId() == null ? null : readOnlyConfirmed.get(readOnlyKey(p));
        return at == null || System.currentTimeMillis() - at > READ_ONLY_CACHE_MS;
    }

    public PlanVerdict planCheck(DbConnectionProfile profile, String sql) {
        if (profile == null) return new PlanVerdict(false, "UNKNOWN", null, null, msgProfileMissing());
        DbType type = DbType.parse(profile.getDbType());
        if (type == null) return new PlanVerdict(false, "UNKNOWN", null, null, msgUnknownType());
        // r177 (H-6): denetim kapalıyken karar "OFF" (denetlenmedi, nötr) — asla "OK" (uygun) değil
        if ("OFF".equals(planMode()))
            return new PlanVerdict(type != DbType.ORACLE, "OFF", null, null, Msg.t(
                    "Maliyet ön kontrolü yönetici ayarıyla kapalı — sorgunun maliyeti denetlenmedi.",
                    "The cost check is turned off by an administrator setting — the query's cost was not checked."));
        if (type == DbType.ORACLE)
            return new PlanVerdict(false, "UNKNOWN", null, null, Msg.t(
                    "Oracle'da maliyet ön kontrolü yapılamıyor · Plan okumak için veritabanına plan tablosu yazmak gerekir · "
                            + "Sorguyu \"Sorguyu dene\" ile süresine bakarak sınayın.",
                    "The cost check is not available for Oracle · Reading a plan requires writing to a plan table · "
                            + "Try the query with \"Try query\" and look at its duration."));
        String mode = planMode();
        DbQuerySqlGuard.Result guard = DbQuerySqlGuard.check(sql, type);
        if (!guard.ok())
            return new PlanVerdict(true, "UNKNOWN", null, null, Msg.t(
                    "Sorgu güvenlik denetiminden geçmedi; maliyeti ölçülmedi · Önce güvenlik uyarılarını giderin.",
                    "The query did not pass the safety check, so its cost was not measured · Fix the safety issues first."));
        DbConnectionSpec spec;
        try {
            spec = specOf(profile, null);
        } catch (SecretUnreadableException e) {
            return new PlanVerdict(true, "UNKNOWN", null, null, msgSecretUnreadable());
        }
        if (connGuard != null && DbConnectionGuard.breakerOpen(profile))
            return new PlanVerdict(true, "UNKNOWN", null, null, msgBreakerOpen(profile));
        Lease lease = acquire(profile.getId(), interactiveWaitMs);
        if (lease == null) return new PlanVerdict(true, "UNKNOWN", null, null, msgBusy());
        DbQueryRunner.PlanResult p;
        try {
            if (connGuard != null && !connGuard.countRun(profile))
                return new PlanVerdict(true, "UNKNOWN", null, null, msgDailyLimit(profile));
            p = runner.plan(spec.withAppName(APP_NAME_TEST), sql, Math.min(maxTimeout(), DEFAULT_TIMEOUT));
        } finally {
            lease.release();
        }
        if (p == null) p = new DbQueryRunner.PlanResult(true, false, null, null, null);
        // V-A: plan da kayıtlı parolayla bağlanır — parola reddi devreye sayılır, başarılı oturum sayacı sıfırlar
        // (yalnız bağlantı denendiyse: desteklenmeyen tür / boş sonuç dokunmaz; inceleme 2026-12-24)
        if (connGuard != null && p.supported() && (p.ok() || p.failureReason() != null))
            connGuard.afterAttempt(profile, p.ok() ? null : p.failureReason(),
                    DbConnectionGuard.loginWorked(p.ok(), p.failureReason()), false, "plan_check");
        if (!p.supported()) return new PlanVerdict(false, "UNKNOWN", null, null, null);
        if (!p.ok() || p.cost() == null)
            return new PlanVerdict(true, "UNKNOWN", p.cost(), p.rows(), Msg.t(
                    "Sorgu planı okunamadı" + (p.error() == null ? "" : " (" + p.error() + ")") + " · Maliyet bilinmiyor; "
                            + "kayıt engellenmez · Sorguyu \"Sorguyu dene\" ile süresine bakarak sınayın.",
                    "The query plan could not be read" + (p.error() == null ? "" : " (" + p.error() + ")") + " · The cost is "
                            + "unknown; saving is not blocked · Try the query with \"Try query\" and look at its duration."));
        double maxCost = settings.getDouble(KEY_MAX_PLAN_COST, 1_000_000d);
        double maxRows = settings.getDouble(KEY_MAX_PLAN_ROWS, 10_000_000d);
        boolean over = p.cost() > maxCost || (p.rows() != null && p.rows() > maxRows);
        if (!over) return new PlanVerdict(true, "OK", p.cost(), p.rows(), Msg.t(
                "Tahmini maliyet sınırların içinde.", "The estimated cost is within the limits."));
        String verdict = "BLOCK".equals(mode) ? "BLOCK" : "WARN";
        String c = DbQueryEvaluator.fmt(p.cost(), Msg.isEn()), mc = DbQueryEvaluator.fmt(maxCost, Msg.isEn());
        String r = p.rows() == null ? "—" : DbQueryEvaluator.fmt(p.rows(), Msg.isEn());
        String mr = DbQueryEvaluator.fmt(maxRows, Msg.isEn());
        return new PlanVerdict(true, verdict, p.cost(), p.rows(), Msg.t(
                "Sorgunun tahmini maliyeti yüksek (maliyet " + c + ", sınır " + mc + "; satır " + r + ", sınır " + mr + ") · "
                        + "Bu sorgu her çalıştığında veritabanını yorabilir · Süzgeç ekleyin, dizinli kolonlara göre "
                        + "daraltın ya da toplanmış bir görünümü okuyun.",
                "The query's estimated cost is high (cost " + c + ", limit " + mc + "; rows " + r + ", limit " + mr + ") · "
                        + "Each run may load the database · Add filters, narrow on indexed columns, or read an "
                        + "aggregated view."));
    }

    /** Profili çalıştırıcı tanımına çevirir (parola çözülür; override verilirse o). */
    public DbConnectionSpec specOf(DbConnectionProfile profile, String passwordOverride) {
        DbType type = DbType.parse(profile.getDbType());
        if (type == null) throw new IllegalArgumentException("bilinmeyen veritabanı türü");
        String password;
        if (passwordOverride != null) {
            password = passwordOverride;
        } else {
            String enc = profile.getPasswordEnc();
            if (enc == null || enc.isBlank()) {
                password = null;
            } else {
                password = cipher.decrypt(enc);
                if (password == null) throw new SecretUnreadableException();
            }
        }
        int port = profile.getPort() == null ? type.defaultPort() : profile.getPort();
        int connectMs = profile.getConnectTimeoutMs() == null ? 10_000 : profile.getConnectTimeoutMs();
        return new DbConnectionSpec(type, profile.getHost(), port, profile.getDatabaseName(), profile.getOracleMode(),
                profile.getMssqlInstance(), profile.getUsername(), password, profile.getSslMode(),
                Boolean.TRUE.equals(profile.getMssqlEncrypt()), Boolean.TRUE.equals(profile.getMssqlTrustServerCertificate()),
                Math.max(1_000, Math.min(30_000, connectMs)), DbConnectionSpec.DEFAULT_APP_NAME,
                type == DbType.ORACLE && Boolean.TRUE.equals(profile.getOracleTcps()), haOf(profile, type, port));
    }

    /** Okuma kopyası / yüksek erişilebilirlik ayarları (V-A); kayıtlı değer gevşek okunur (bozuk ek sunucu düşer). */
    static DbConnectionHa haOf(DbConnectionProfile profile, DbType type, int port) {
        List<DbConnectionHa.HostPort> extras = type == DbType.MSSQL || type == DbType.MYSQL ? List.of()
                : DbConnectionHa.parseLenient(profile.getExtraHosts(), port);
        String target = type == DbType.POSTGRESQL ? profile.getPgTargetServerType() : null;
        Boolean readOnly = type == DbType.MSSQL ? profile.getMssqlReadOnlyIntent() : null;
        boolean multiSubnet = type == DbType.MSSQL && Boolean.TRUE.equals(profile.getMssqlMultiSubnetFailover());
        if (extras.isEmpty() && target == null && readOnly == null && !multiSubnet) return DbConnectionHa.NONE;
        return new DbConnectionHa(extras, target, readOnly, multiSubnet);
    }

    // ── Akış ─────────────────────────────────────────────────────────────────

    /**
     * @param run      değişim kuralının tabanı ({@link Run}); deneme ucu {@link Run#SCHEDULED} (taslak "sıradaki çalıştırma"
     *                 gibi değerlendirilir)
     * @param reserved önceden ayrılmış izin ({@link #tryReserve}) ya da null (izin {@code waitMs} beklenerek alınır); her
     *                 yolda bırakılır
     */
    private Result execute(DbQueryMonitor m, Long previousForMonitorId, Run run, Anchor anchor, boolean recordHealth,
                           long waitMs, boolean selectMailRows, Lease reserved) {
        try {
            return executeBody(m, previousForMonitorId, run, anchor, recordHealth, waitMs, selectMailRows, reserved);
        } finally {
            if (reserved != null) reserved.release();
        }
    }

    private Result executeBody(DbQueryMonitor m, Long previousForMonitorId, Run run, Anchor anchor, boolean recordHealth,
                               long waitMs, boolean selectMailRows, Lease reserved) {
        if (m == null) return fail(null, DB_PROFILE_MISSING, msgProfileMissing(), null, null);
        DbConnectionProfile p = m.getProfileId() == null ? null : profiles.findById(m.getProfileId()).orElse(null);
        if (p == null) return fail(m, DB_PROFILE_MISSING, msgProfileMissing(), null, null);
        if (!Objects.equals(p.getTeamId(), m.getTeamId()))
            return fail(m, DB_PROFILE_OTHER_TEAM, Msg.t(
                    "Bağlantı bu izlemenin takımına ait değil · Bir izleme yalnız kendi takımının bağlantısını kullanabilir · "
                            + "İzlemede kendi takımınızın bir bağlantısını seçin.",
                    "The connection does not belong to this monitor's team · A monitor may only use its own team's "
                            + "connection · Choose a connection of your team in the monitor."), p.getId(), null);
        DbType type = DbType.parse(p.getDbType());
        if (type == null) return fail(m, DbQueryErrors.DB_DRIVER, msgUnknownType(), p.getId(), null);

        DbQuerySqlGuard.Result guard = DbQuerySqlGuard.check(m.getSqlText(), type);
        if (DbQuerySqlGuard.isTimeout(guard)) return skipped(m, p.getId(), DB_BUSY, msgBusy());
        if (!guard.ok()) {
            List<String> msgs = new ArrayList<>();
            for (DbQuerySqlGuard.Violation v : guard.violations()) {
                if (msgs.size() >= 3) break;
                msgs.add(v.message());
            }
            return fail(m, DB_GUARD_REJECTED, clip(String.join(" | ", msgs), DbQueryErrors.MAX_ERROR_CHARS), p.getId(), null);
        }
        DbConnectionSpec spec;
        try {
            spec = specOf(p, null).withAppName(m.getId() == null ? APP_NAME_TEST : APP_NAME_PREFIX + m.getId());
        } catch (SecretUnreadableException e) {
            return fail(m, DB_SECRET_UNREADABLE, msgSecretUnreadable(), p.getId(), null);
        }

        // V-A kimlik doğrulama devresi: açıkken bağlanılmaz (hesap kilitlenmesin). Zamanlanmış çalıştırma / teyit bir FAIL
        // satırı yazar (açık DBQUERY_FAIL sürer); elle "Şimdi kontrol et" ve deneme ATLANIR (kodlu ret — bir şey çalışmaz).
        // Zamanlanmış çalıştırma, bekleme dolduysa TEK yarı açık yoklama yapar — yoklama izin ve günlük sınır ALINDIKTAN
        // sonra sahiplenilir; sınır doluysa hak geri verilir (denenmeyen yoklama devreyi bir bekleme daha açık tutmasın).
        boolean probeDue = false;
        if (connGuard != null) {
            DbConnectionGuard.Gate gate = connGuard.decide(p, run == Run.SCHEDULED && recordHealth);
            if (gate == DbConnectionGuard.Gate.BLOCKED) return breakerBlocked(m, p, run, recordHealth);
            probeDue = gate == DbConnectionGuard.Gate.PROBE;
        }

        int timeout = clampInt(m.getQueryTimeoutSeconds() == null ? DEFAULT_TIMEOUT : m.getQueryTimeoutSeconds(),
                MIN_TIMEOUT, Math.max(MIN_TIMEOUT, maxTimeout()));
        int maxRows = clampInt(m.getMaxRows() == null ? DEFAULT_MAX_ROWS : m.getMaxRows(), 1,
                Math.max(1, settings.getInt(KEY_MAX_ROWS_CAP, 5_000)));
        List<DbQueryRules.Rule> rules = DbQueryRules.fromJson(m.getRulesJson());
        Set<String> masked = lowerSet(stringList(m.getMaskedColumnsJson()));
        Set<String> discard = new LinkedHashSet<>(masked);
        for (DbQueryRules.Rule r : rules) if (r.column() != null) discard.remove(r.column().trim().toLowerCase(Locale.ROOT));

        boolean wantClock = false;
        for (DbQueryRules.Rule r : rules) if (DbQueryRules.KIND_FRESHNESS.equals(r.kind())) wantClock = true;
        boolean refuseWritable = mustCheckWritable(p);
        boolean readExpiry = recordHealth && connGuard != null && connGuard.needsExpiryRead(p);
        DbQueryRunner.RunOptions opts = new DbQueryRunner.RunOptions(discard, wantClock, refuseWritable, readExpiry);
        // V-C zaman yer tutucuları: yalnız SQL gerçekten içeriyorsa çözülür (yoksa davranış ve SQL birebir aynı)
        Map<String, String> window = null;
        Long windowEndMs = null;
        DbQueryPlaceholders.Scan placeholders = DbQueryPlaceholders.scan(
                DbQuerySqlGuard.executableSql(m.getSqlText(), type), type);

        Lease lease = reserved != null ? reserved : acquire(p.getId(), waitMs);
        if (lease == null) return skipped(m, p.getId(), DB_BUSY, msgBusy());
        DbQueryRunner.QueryResult qr;
        DbConnectionGuard.ProbeClaim claim = null;
        try {
            if (probeDue) {
                claim = connGuard.claimProbe(p);
                // Yoklamayı başka pod sahiplendi (ya da yazılamadı): bu çalıştırma bağlanmaz
                if (claim == null) return breakerBlocked(m, p, run, recordHealth);
            }
            // V-A günlük sınır: bağlantı açacak her çalıştırma sayılır (atomik, küme geneli); doluysa ATLANIR
            if (connGuard != null && !connGuard.countRun(p)) {
                if (claim != null) connGuard.releaseProbe(p.getId(), claim);
                return skipped(m, p.getId(), DB_DAILY_LIMIT, msgDailyLimit(p));
            }
            if (placeholders.any()) {
                // İzin alındıktan HEMEN sonra çözülür: :now bekleme süresini içermez, bir sonraki çalıştırmanın
                // :last_run'ı bu değerdir (window_end_ms) — ardışık pencereler arasında boşluk / çakışma kalmaz
                Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                DbQueryPlaceholders.Values values = placeholderValues(m, previousForMonitorId, run, anchor, now);
                opts = opts.withPlaceholders(values, localZone());
                window = values.shown(placeholders.names());
                windowEndMs = now.toEpochMilli();
            }
            qr = runner.run(spec, m.getSqlText(), timeout, maxRows, opts);
        } finally {
            lease.release();
        }
        boolean probe = claim != null;
        if (qr == null) qr = new DbQueryRunner.QueryResult(false, 0, 0, false, List.of(), List.of(), false, null,
                DbQueryErrors.DB_DRIVER, null);
        if (refuseWritable && qr.privileges() != null) notePrivileges(p, qr.privileges());
        String at = nowIso();
        String hash = sqlHash(m.getSqlText());
        if (recordHealth) recordUse(p.getId(), at, qr);
        if (connGuard != null) {
            connGuard.afterAttempt(p, qr.ok() ? null : qr.failureReason(),
                    DbConnectionGuard.loginWorked(qr.ok(), qr.failureReason()), probe,
                    probe ? "probe" : recordHealth ? run.name().toLowerCase(Locale.ROOT) : "query_test");
            if (readExpiry && qr.passwordExpiry() != null) connGuard.recordExpiry(p.getId(), qr.passwordExpiry());
        }
        if (!qr.ok())
            return new Result(STATUS_FAIL, DbQueryEvaluator.LEVEL_NONE, qr.durationMs(), null, false, List.of(), List.of(),
                    List.of(), List.of(), false, List.of(), null, false, qr.error(), qr.failureReason(), at,
                    hash, p.getId(), qr.serverVersion(), window, windowEndMs);

        DbQueryEvaluator.Baselines base = baselines(m, previousForMonitorId, run, anchor, rules, hash);
        DbQueryEvaluator.Outcome outcome = DbQueryEvaluator.evaluate(rules, m.getRuleLogic(), qr, base, "tr", localZone());
        boolean slow = m.getSlowQueryMs() != null && m.getSlowQueryMs() > 0 && qr.durationMs() >= m.getSlowQueryMs();
        // r177 (H-2): kanıt eksikliğiyle değerlendirilemeyen kural varsa ve karar ihlal değilse durum UNKNOWN — asla OK (yeşil)
        String status = DbQueryEvaluator.LEVEL_NONE.equals(outcome.level()) && !STATUS_BREACH.equals(outcome.status())
                && outcome.inconclusive() ? STATUS_UNKNOWN : outcome.status();

        MailRows mail = selectMailRows && !Boolean.FALSE.equals(m.getMailIncludeRows())
                ? mailRows(m, qr, masked) : mailColumnsOnly(m, qr, masked);
        return new Result(status, outcome.level(), qr.durationMs(), qr.rowCount(), qr.rowCountCapped(),
                qr.columns(), mail.columns, mail.rows, mail.masked, mail.truncated, outcome.results(),
                outcome.metricValue(), slow, null, null, at, hash, p.getId(), qr.serverVersion(), window, windowEndMs);
    }

    /**
     * V-C zaman yer tutucularının değerleri. {@code :now} = çalıştırma başlangıcı; {@code :last_run} = son ZAMANLANMIŞ
     * satırın pencere sonu (sorgusu çalışmış ya da çalışamamış), {@code :last_ok_run} = son zamanlanmış ve sorgusu çalışmış
     * satırın pencere sonu ({@link #startOf}); ikisi yoksa {@code :window_start}'a düşer
     * (ilk çalıştırma). Teyit / kurtarma yeniden kontrolü ZİNCİRİ BAŞLATAN satırdan ÖNCEKİ satırları okur (pencere zincir
     * boyunca aynı kalsın); elle kontrol zamanlanmış gibi okur. Okuma hatası = düşüş değeri (asla bir sorgu kaybı değil).
     */
    private DbQueryPlaceholders.Values placeholderValues(DbQueryMonitor m, Long previousForMonitorId, Run run, Anchor anchor,
                                                         Instant now) {
        Long id = m.getId() != null ? m.getId() : previousForMonitorId;
        Instant lastRun = null, lastOk = null;
        if (id != null) {
            try {
                DbQueryCheck any;
                DbQueryCheck ok;
                if (run == Run.RECHECK && anchor != null && anchor.checkedAt() != null) {
                    long before = anchor.checkId() == null ? -1L : anchor.checkId();
                    any = checks.findScheduledBefore(id, anchor.checkedAt(), before).orElse(null);
                    ok = checks.findScheduledOkBefore(id, anchor.checkedAt(), before).orElse(null);
                } else {
                    any = checks.findLatestScheduled(id).orElse(null);
                    List<DbQueryCheck> recent = checks.findRecentScheduledOk(id);
                    ok = recent == null || recent.isEmpty() ? null : recent.get(0);
                }
                lastRun = startOf(any);
                lastOk = startOf(ok);
            } catch (RuntimeException e) {
                log.debug("dbquery yer tutucu geçmişi okunamadı (#{}): {}", id, e.getClass().getSimpleName());
            }
        }
        return DbQueryPlaceholders.resolve(now, localZone(), m.getIntervalSeconds(), lastRun, lastOk);
    }

    /**
     * Satırın pencere sonu: o çalıştırmanın kullandığı {@code :now} ({@code window_end_ms}); yer tutucusuz ya da V-C öncesi
     * satırda çalıştırma başlangıcı ({@code checked_at − duration_ms}); okunamazsa {@code null}.
     */
    static Instant startOf(DbQueryCheck c) {
        if (c == null) return null;
        if (c.getWindowEndMs() != null && c.getWindowEndMs() > 0) return Instant.ofEpochMilli(c.getWindowEndMs());
        if (c.getCheckedAt() == null) return null;
        try {
            Instant at = java.time.LocalDateTime.parse(c.getCheckedAt()).toInstant(ZoneOffset.UTC);
            Integer ms = c.getDurationMs();
            return ms == null || ms <= 0 ? at : at.minusMillis(ms);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Devre açık, bağlanılmadı: zamanlanmış çalıştırma / teyit FAIL satırı, elle kontrol / deneme ATLANIR. */
    private Result breakerBlocked(DbQueryMonitor m, DbConnectionProfile p, Run run, boolean recordHealth) {
        if (recordHealth && run != Run.MANUAL) return fail(m, DB_AUTH_BREAKER_OPEN, msgBreakerOpen(p), p.getId(), null);
        return skipped(m, p.getId(), DB_AUTH_BREAKER_OPEN, msgBreakerOpen(p));
    }

    /**
     * Bağlantı kullanım sağlığı (performans 2026-11-17 — sıcak satır): BAŞARILI çalıştırma profil başına en çok
     * {@value #USE_OK_WRITE_INTERVAL_MS} ms'de bir yazılır (aynı bağlantıyı paylaşan çok izleme her çalıştırmada aynı satırı
     * güncelliyordu). Kural SQL'de ({@code recordUseOkIfStale}): son başarılı yazımdan sonra bir HATA ya da bağlantı
     * DENEMESİ yazıldıysa başarı hemen yazılır — hangi pod yazmış olursa olsun (inceleme 2026-11-17: pod belleğindeki eski
     * seyreltme başka pod'un yazdığı hatayı görmüyor, en yeni çalıştırma başarılıyken durum 30 sn "failing" kalabiliyordu).
     * HATA her zaman HEMEN yazılır. Görünen etki: art arda başarıda {@code last_used_at} / {@code last_ok_at} /
     * {@code last_duration_ms} en çok bu kadar eski kalabilir.
     */
    private void recordUse(Long profileId, String at, DbQueryRunner.QueryResult qr) {
        if (profileId == null) return;
        int ms = (int) Math.min(Integer.MAX_VALUE, qr.durationMs());
        try {
            if (qr.ok()) {
                String cutoff = useCutoff(at);
                if (cutoff == null) profiles.recordUseOk(profileId, at, ms);
                else profiles.recordUseOkIfStale(profileId, at, ms, cutoff);
            } else {
                profiles.recordUseError(profileId, at, ms, qr.error());
            }
        } catch (RuntimeException e) {
            log.warn("Bağlantı kullanım sağlığı yazılamadı (#{}): {}", profileId, e.getClass().getSimpleName());
        }
    }

    /** {@code at} − {@value #USE_OK_WRITE_INTERVAL_MS} ms, aynı ISO biçiminde; okunamazsa {@code null} (seyreltmesiz yazılır). */
    static String useCutoff(String at) {
        if (at == null) return null;
        try {
            return ISO.format(ISO.parse(at, Instant::from).minusMillis(USE_OK_WRITE_INTERVAL_MS));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Art arda başarılı kullanımın yazım aralığı (ms) — bkz. {@link #recordUse}. */
    static final long USE_OK_WRITE_INTERVAL_MS = 30_000L;


    /**
     * Değişim kurallarının tabanları (r177): kural başına {@code previous} ya da mevsimsel taban. Bir taban YALNIZ aynı sorgu
     * özeti ({@code sql_hash}) ve aynı kural parmak izi ({@link DbQueryEvaluator#sameMeasureDefinition}) taşıyorsa kullanılır;
     * değilse {@link DbQueryEvaluator#NOTE_BASELINE_RESET} (H-1: sorgu / kolon değişince eski ölçüyle kıyaslanıp sahte
     * değişim alarmı açılmasın). Okuma hatası → {@link DbQueryEvaluator#NOTE_PREVIOUS_UNREADABLE}.
     */
    private DbQueryEvaluator.Baselines baselines(DbQueryMonitor m, Long monitorId, Run run, Anchor anchor,
                                                 List<DbQueryRules.Rule> rules, String sqlHash) {
        List<DbQueryRules.Rule> change = new ArrayList<>(), smart = new ArrayList<>();
        for (DbQueryRules.Rule r : rules) {
            if (DbQueryRules.KIND_CHANGE.equals(r.kind())) change.add(r);
            else if (DbQueryRules.isSmart(r.kind())) smart.add(r);
        }
        if (monitorId == null || (change.isEmpty() && smart.isEmpty())) return DbQueryEvaluator.Baselines.NONE;
        Map<String, Double> measures = new java.util.HashMap<>();
        Map<String, String> notes = new java.util.HashMap<>();
        Map<String, DbQueryEvaluator.History> histories = smart.isEmpty() ? Map.of()
                : smartHistories(m, monitorId, run, anchor, smart, sqlHash, notes);
        if (change.isEmpty()) return new DbQueryEvaluator.Baselines(measures, notes, histories);
        boolean needPrevious = false, needSeasonal = false;
        for (DbQueryRules.Rule r : change) {
            if (DbQueryRules.BASELINE_PREVIOUS.equals(r.change() == null ? null : r.change().baselineOrPrevious())) needPrevious = true;
            else needSeasonal = true;
        }
        if (needPrevious) {
            try {
                DbQueryCheck base = previousRow(monitorId, run, anchor);
                if (base != null) {
                    Map<String, DbQueryEvaluator.RuleResult> stored = byId(base.getRuleResultsJson());
                    boolean sameQuery = base.getSqlHash() == null || Objects.equals(base.getSqlHash(), sqlHash);
                    for (DbQueryRules.Rule r : change) {
                        if (!DbQueryRules.BASELINE_PREVIOUS.equals(r.change() == null ? null : r.change().baselineOrPrevious())) continue;
                        DbQueryEvaluator.RuleResult sr = stored.get(r.id());
                        if (sr == null) continue;   // yeni kural → ilk çalıştırma
                        if (!sameQuery || !DbQueryEvaluator.sameMeasureDefinition(sr, r)) {
                            notes.put(r.id(), DbQueryEvaluator.NOTE_BASELINE_RESET);
                        } else if (sr.measure() != null) {
                            measures.put(r.id(), sr.measure());
                        }
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Önceki çalıştırma okunamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
                for (DbQueryRules.Rule r : change) notes.putIfAbsent(r.id(), DbQueryEvaluator.NOTE_PREVIOUS_UNREADABLE);
            }
        }
        if (needSeasonal) seasonal(m, monitorId, run, anchor, change, sqlHash, measures, notes);
        return new DbQueryEvaluator.Baselines(measures, notes, histories);
    }

    /**
     * Akıllı kuralların geçmişi (dbq2 D) — TEK sorgu ({@link DbQueryHistory}). Başvuru ({@link Run}): zamanlanmış çalıştırmada
     * şimdi ve tüm zamanlanmış satırlar; teyit / kurtarmada zinciri başlatan satırdan ({@link Anchor}) ÖNCEKİ satırlar (taban
     * zincir boyunca sabit); elle kontrolde son zamanlanmış satırdan önceki satırlar (açık alarmı tetikleyen değer tabanı
     * şişirmesin). Elle / teyit satırları zaten bant dışıdır. Okuma hatası → kural başına
     * {@link DbQueryEvaluator#NOTE_PREVIOUS_UNREADABLE} (kanıt eksikliği).
     */
    private Map<String, DbQueryEvaluator.History> smartHistories(DbQueryMonitor m, Long monitorId, Run run, Anchor anchor,
                                                                 List<DbQueryRules.Rule> smart, String sqlHash,
                                                                 Map<String, String> notes) {
        try {
            if (jdbc == null) throw new IllegalStateException("geçmiş okuyucusu yok");
            String beforeAt = null;
            Long beforeId = null;
            Instant ref = Instant.now();
            if (run == Run.RECHECK && anchor != null && anchor.checkedAt() != null) {
                beforeAt = anchor.checkedAt();
                beforeId = anchor.checkId() == null ? -1L : anchor.checkId();
            } else if (run != Run.SCHEDULED) {
                DbQueryCheck trigger = checks.findLatestScheduled(monitorId).orElse(null);
                if (trigger != null && trigger.getCheckedAt() != null) {
                    beforeAt = trigger.getCheckedAt();
                    beforeId = trigger.getId() == null ? -1L : trigger.getId();
                }
            }
            if (beforeAt != null) {
                Instant at = parseIso(beforeAt);
                if (at != null) ref = at;
            }
            DbQueryHistory.Plan plan = DbQueryHistory.plan(smart, ref, m == null ? null : m.getIntervalSeconds());
            DbQueryHistory.Read read = DbQueryHistory.readAll(jdbc, monitorId, beforeAt, beforeId, plan);
            return DbQueryHistory.histories(smart, read, plan, sqlHash);
        } catch (RuntimeException e) {
            log.warn("Akıllı kural geçmişi okunamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            for (DbQueryRules.Rule r : smart) notes.putIfAbsent(r.id(), DbQueryEvaluator.NOTE_PREVIOUS_UNREADABLE);
            return Map.of();
        }
    }

    /**
     * Önceki çalıştırma tabanının satırı ({@link Run}): zamanlanmış çalıştırmada son zamanlanmış ok satırı; teyit / kurtarmada
     * çapadan (zinciri başlatan satır) önceki en yeni zamanlanmış ok satırı; elle kontrolde son zamanlanmış satırdan önceki
     * zamanlanmış ok satırı, o yoksa son zamanlanmış satırın kendisi (D-7). Satır yoksa null (ilk çalıştırma). Okuma hatası
     * fırlatır (çağıran "okunamadı" der — D3).
     */
    private DbQueryCheck previousRow(Long monitorId, Run run, Anchor anchor) {
        if (run == Run.SCHEDULED) {
            List<DbQueryCheck> recent = checks.findRecentScheduledOk(monitorId);
            return recent == null || recent.isEmpty() ? null : recent.get(0);
        }
        if (run == Run.RECHECK && anchor != null && anchor.checkedAt() != null) {
            return checks.findScheduledOkBefore(monitorId, anchor.checkedAt(),
                    anchor.checkId() == null ? -1L : anchor.checkId()).orElse(null);
        }
        DbQueryCheck trigger = checks.findLatestScheduled(monitorId).orElse(null);
        if (trigger == null) return null;
        DbQueryCheck base = checks.findScheduledOkBefore(monitorId, trigger.getCheckedAt(),
                trigger.getId() == null ? -1L : trigger.getId()).orElse(null);
        if (base == null && run == Run.MANUAL && Boolean.TRUE.equals(trigger.getOk())) base = trigger;
        return base;
    }

    /**
     * Mevsimsel taban (r177, Ö-10): hedef an = başvuru anı − 1 gün / − 7 gün; başvuru anı zamanlanmış çalıştırmada şimdi,
     * teyit / kurtarmada zinciri başlatan satır, elle kontrolde son zamanlanmış satır. Hedefin ± min(aralığın yarısı,
     * {@value #SEASONAL_TOLERANCE_MAX_MS} ms) içindeki EN YAKIN zamanlanmış ok satırı (aynı sorgu özeti + parmak izi, ölçüsü
     * dolu); yoksa {@link DbQueryEvaluator#NOTE_NO_SEASONAL_BASELINE}.
     */
    private void seasonal(DbQueryMonitor m, Long monitorId, Run run, Anchor anchor, List<DbQueryRules.Rule> change,
                          String sqlHash, Map<String, Double> measures, Map<String, String> notes) {
        Instant ref;
        try {
            ref = seasonalReference(monitorId, run, anchor);
        } catch (RuntimeException e) {
            for (DbQueryRules.Rule r : change) if (!isPrevious(r)) notes.putIfAbsent(r.id(), DbQueryEvaluator.NOTE_PREVIOUS_UNREADABLE);
            return;
        }
        long intervalMs = Math.max(60_000L, (m == null || m.getIntervalSeconds() == null ? 300L : m.getIntervalSeconds()) * 1000L);
        long tol = Math.min(SEASONAL_TOLERANCE_MAX_MS, intervalMs / 2);
        Map<String, List<DbQueryCheck>> cache = new java.util.HashMap<>();
        for (DbQueryRules.Rule r : change) {
            if (isPrevious(r)) continue;
            String mode = r.change().baselineOrPrevious();
            long back = DbQueryRules.BASELINE_LAST_WEEK.equals(mode) ? 7L * 86_400_000L : 86_400_000L;
            Instant target = ref.minusMillis(back);
            List<DbQueryCheck> rows;
            try {
                rows = cache.computeIfAbsent(mode, k -> checks.findScheduledOkBetween(monitorId,
                        ISO.format(target.minusMillis(tol)), ISO.format(target.plusMillis(tol))));
            } catch (RuntimeException e) {
                log.warn("Mevsimsel taban okunamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
                notes.put(r.id(), DbQueryEvaluator.NOTE_PREVIOUS_UNREADABLE);
                continue;
            }
            Double best = null;
            long bestGap = Long.MAX_VALUE;
            for (DbQueryCheck c : rows == null ? List.<DbQueryCheck>of() : rows) {
                if (c.getSqlHash() != null && !Objects.equals(c.getSqlHash(), sqlHash)) continue;
                DbQueryEvaluator.RuleResult sr = byId(c.getRuleResultsJson()).get(r.id());
                if (sr == null || sr.measure() == null || !DbQueryEvaluator.sameMeasureDefinition(sr, r)) continue;
                Instant at = parseIso(c.getCheckedAt());
                if (at == null) continue;
                long gap = Math.abs(at.toEpochMilli() - target.toEpochMilli());
                if (gap <= tol && gap < bestGap) { bestGap = gap; best = sr.measure(); }
            }
            if (best != null) measures.put(r.id(), best);
            else notes.put(r.id(), DbQueryEvaluator.NOTE_NO_SEASONAL_BASELINE);
        }
    }

    private Instant seasonalReference(Long monitorId, Run run, Anchor anchor) {
        if (run == Run.SCHEDULED) return Instant.now();
        if (run == Run.RECHECK && anchor != null && anchor.checkedAt() != null) {
            Instant a = parseIso(anchor.checkedAt());
            if (a != null) return a;
        }
        DbQueryCheck trigger = checks.findLatestScheduled(monitorId).orElse(null);
        Instant t = trigger == null ? null : parseIso(trigger.getCheckedAt());
        return t != null ? t : Instant.now();
    }

    private static boolean isPrevious(DbQueryRules.Rule r) {
        return r.change() == null || DbQueryRules.BASELINE_PREVIOUS.equals(r.change().baselineOrPrevious());
    }

    private static Map<String, DbQueryEvaluator.RuleResult> byId(String json) {
        Map<String, DbQueryEvaluator.RuleResult> out = new java.util.HashMap<>();
        for (DbQueryEvaluator.RuleResult r : DbQueryEvaluator.fromJson(json)) if (r.id() != null) out.putIfAbsent(r.id(), r);
        return out;
    }

    public static Instant parseIso(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return java.time.LocalDateTime.parse(s.trim().length() > 19 ? s.trim().substring(0, 19) : s.trim())
                    .toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Mail satırları ───────────────────────────────────────────────────────

    private record MailRows(List<String> columns, List<List<String>> rows, List<String> masked, boolean truncated) {}

    private MailRows mailColumnsOnly(DbQueryMonitor m, DbQueryRunner.QueryResult qr, Set<String> masked) {
        int[] idx = selectColumns(m, qr);
        List<String> names = new ArrayList<>(), maskedOut = new ArrayList<>();
        for (int i : idx) {
            String n = qr.columns().get(i).name();
            names.add(n);
            if (masked.contains(n.toLowerCase(Locale.ROOT))) maskedOut.add(n);
        }
        return new MailRows(List.copyOf(names), List.of(), List.copyOf(maskedOut), false);
    }

    private MailRows mailRows(DbQueryMonitor m, DbQueryRunner.QueryResult qr, Set<String> masked) {
        int[] idx = selectColumns(m, qr);
        if (idx.length == 0) return new MailRows(List.of(), List.of(), List.of(), qr.rowCount() > 0);
        int maxRows = Math.max(0, settings.getInt(KEY_MAIL_MAX_ROWS, 50));
        List<String> names = new ArrayList<>(), maskedOut = new ArrayList<>();
        boolean[] mask = new boolean[idx.length];
        for (int k = 0; k < idx.length; k++) {
            String n = qr.columns().get(idx[k]).name();
            names.add(n);
            mask[k] = masked.contains(n.toLowerCase(Locale.ROOT));
            if (mask[k]) maskedOut.add(n);
        }
        List<List<String>> rows = new ArrayList<>();
        List<List<Object>> src = qr.rows() == null ? List.of() : qr.rows();
        boolean truncated = false;
        for (List<Object> row : src) {
            if (rows.size() >= maxRows) { truncated = true; break; }
            List<String> out = new ArrayList<>(idx.length);
            for (int k = 0; k < idx.length; k++) {
                if (mask[k]) { out.add(MASK); continue; }
                Object v = idx[k] < row.size() ? row.get(idx[k]) : null;
                String s = DbQueryRunner.cellToText(v);
                if (s != null && s.length() > MAIL_CELL_CHARS) { s = s.substring(0, MAIL_CELL_CHARS - 1) + "…"; truncated = true; }
                out.add(s);
            }
            rows.add(java.util.Collections.unmodifiableList(out));
        }
        if (qr.rowCount() > rows.size() || qr.rowCountCapped() || qr.valuesTruncated()
                || idx.length < qr.columns().size()) truncated = true;
        return new MailRows(List.copyOf(names), List.copyOf(rows), List.copyOf(maskedOut), truncated);
    }

    /**
     * Mail kolonları: {@code mail_columns} doluysa sonuçta bulunanlar (o sırayla, tekil); hiçbiri bulunmazsa ya da boşsa
     * ilk {@code mail-max-columns} kolon.
     */
    private int[] selectColumns(DbQueryMonitor m, DbQueryRunner.QueryResult qr) {
        int max = Math.max(1, settings.getInt(KEY_MAIL_MAX_COLUMNS, 20));
        List<DbQueryRunner.Column> cols = qr.columns() == null ? List.of() : qr.columns();
        List<Integer> picked = new ArrayList<>();
        for (String want : stringList(m.getMailColumnsJson())) {
            if (picked.size() >= max) break;
            for (int i = 0; i < cols.size(); i++) {
                if (cols.get(i).name().equalsIgnoreCase(want.trim()) && !picked.contains(i)) { picked.add(i); break; }
            }
        }
        // r177 (Ö-6): "yalnız seçtiğim kolonlar" kipinde seçilen kolon yoksa mail satır tablosu YOK (yalnız sayı) — ilk N'e
        // düşülmez; bugünkü kayıtlar (FIRST_N / null) eski davranışta kalır
        boolean selectedOnly = DbQueryMonitor.MAIL_COLUMNS_SELECTED.equals(m.getMailColumnsMode());
        if (picked.isEmpty() && !selectedOnly) for (int i = 0; i < cols.size() && picked.size() < max; i++) picked.add(i);
        int[] out = new int[picked.size()];
        for (int i = 0; i < out.length; i++) out[i] = picked.get(i);
        return out;
    }

    // ── Eşzamanlılık izinleri ────────────────────────────────────────────────

    /** Canlı sınırlı izin sayacı: sınır her alışta ayardan okunur (ayar değişince hemen geçerli). */
    static final class Permits {
        private int inUse;

        synchronized boolean acquire(IntSupplier limit, long waitMs) {
            long deadline = System.currentTimeMillis() + Math.max(0, waitMs);
            while (inUse >= Math.max(1, limit.getAsInt())) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                try {
                    wait(Math.min(left, 1_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            inUse++;
            return true;
        }

        synchronized void release() {
            if (inUse > 0) inUse--;
            notifyAll();
        }

        synchronized int inUse() { return inUse; }
    }

    /** Bağlantı + pod izni; ikisi de alınamazsa hiçbiri tutulmaz. Bırakılış bekleyen taramayı uyandırır. */
    private final class Lease implements Reservation {
        private final Permits connection;
        private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();

        Lease(Permits connection) { this.connection = connection; }

        @Override
        public void release() {
            if (!released.compareAndSet(false, true)) return;
            podPermits.release();
            if (connection != null) connection.release();
            synchronized (releaseSignal) { releaseSignal.notifyAll(); }
        }
    }

    /**
     * Önce bağlantı izni (bekleyerek), sonra pod izni (kalan süreyle) — pod izni tutulurken bağlantı izni BEKLENMEZ (O1):
     * yavaş bir bağlantının izlemeleri pod izinlerini kapıp öteki bağlantıların izlemelerini durduramaz.
     */
    private Lease acquire(Long profileId, long waitMs) {
        long start = System.currentTimeMillis();
        Permits conn = null;
        if (profileId != null) {
            conn = connectionPermits.computeIfAbsent(profileId, k -> new Permits());
            if (!conn.acquire(() -> settings.getInt(KEY_PER_CONNECTION, 2), waitMs)) return null;
        }
        long left = waitMs - (System.currentTimeMillis() - start);
        if (!podPermits.acquire(() -> settings.getInt(KEY_MAX_CONCURRENCY, 4), Math.max(0, left))) {
            if (conn != null) {
                conn.release();
                synchronized (releaseSignal) { releaseSignal.notifyAll(); }
            }
            return null;
        }
        return new Lease(conn);
    }

    /** Testler: izin bekleme sürelerini kısaltır. */
    void setWaitsForTests(long scheduledMs, long interactiveMs) {
        this.scheduledWaitMs = scheduledMs;
        this.interactiveWaitMs = interactiveMs;
    }

    /** Testler: yeniden kontrolün izin beklemesini kısaltır. */
    void setRecheckWaitForTests(long ms) {
        this.recheckWaitMs = ms;
    }

    /** Testler / gözlem: bağlantının şu an tutulan izni. */
    int connectionInUse(Long profileId) {
        Permits p = profileId == null ? null : connectionPermits.get(profileId);
        return p == null ? 0 : p.inUse();
    }

    /** Testler / gözlem: şu an tutulan pod izni. */
    int podInUse() { return podPermits.inUse(); }

    // ── Yardımcılar ──────────────────────────────────────────────────────────

    private Result fail(DbQueryMonitor m, String code, String error, Long profileId, String version) {
        return new Result(STATUS_FAIL, DbQueryEvaluator.LEVEL_NONE, 0, null, false, List.of(), List.of(), List.of(),
                List.of(), false, List.of(), null, false, clip(error, DbQueryErrors.MAX_ERROR_CHARS), code, nowIso(),
                m == null ? null : sqlHash(m.getSqlText()), profileId, version);
    }

    private Result skipped(DbQueryMonitor m, Long profileId, String code, String error) {
        return new Result(STATUS_SKIPPED, DbQueryEvaluator.LEVEL_NONE, 0, null, false, List.of(), List.of(), List.of(),
                List.of(), false, List.of(), null, false, error, code, nowIso(),
                m == null ? null : sqlHash(m.getSqlText()), profileId, null);
    }

    private int maxTimeout() {
        return settings.getInt(KEY_MAX_TIMEOUT, 60);
    }

    private String planMode() {
        String v = settings.getString(KEY_PLAN_MODE, "WARN");
        String u = v == null ? "WARN" : v.trim().toUpperCase(Locale.ROOT);
        return u.equals("OFF") || u.equals("BLOCK") ? u : "WARN";
    }

    /**
     * AĞ sınıfı hata mı (DB_UNREACHABLE, DB_DNS, DB_TIMEOUT) — toplu kesinti / bastırma kuralı için (MonitoringOutageService
     * {@code isOutageClass} karşılığı). Kimlik, SQL, sürücü, engel ve denetim hataları ağ sınıfı DEĞİLDİR.
     */
    public static boolean isNetworkClass(String failureReason) {
        return failureReason != null && DbQueryErrors.NETWORK_CLASS.contains(failureReason);
    }

    /** Sorgunun SHA-256 öneki (16 hex) — değişiklik izi. */
    public static String sqlHash(String sql) {
        if (sql == null) return null;
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 16);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nowIso() {
        return ISO.format(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    private static List<String> stringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Object> list = JSON.readValue(json, new TypeReference<List<Object>>() {});
            List<String> out = new ArrayList<>();
            if (list != null) for (Object o : list) if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Set<String> lowerSet(List<String> names) {
        Set<String> out = new LinkedHashSet<>();
        for (String n : names) out.add(n.trim().toLowerCase(Locale.ROOT));
        return out;
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String msgProfileMissing() {
        return Msg.t("Bağlantı bulunamadı · İzlemenin bağlantısı silinmiş ya da seçilmemiş · İzlemede bir bağlantı seçin.",
                "The connection was not found · The monitor's connection was deleted or not chosen · Choose a connection "
                        + "in the monitor.");
    }

    private static String msgSecretUnreadable() {
        return Msg.t("Bağlantı parolası çözülemedi · Şifreleme anahtarı değişmiş ya da kayıt bozulmuş olabilir · Bağlantıda "
                        + "parolayı yeniden girip kaydedin.",
                "The connection password could not be decrypted · The encryption key may have changed or the record is "
                        + "damaged · Enter the password again in the connection and save it.");
    }

    private static String msgUnknownType() {
        return Msg.t("Bağlantının veritabanı türü tanınmıyor · Desteklenen türler: Oracle, MSSQL, PostgreSQL, MySQL / MariaDB · Bağlantıyı "
                        + "düzeltin.",
                "The connection's database type is not recognised · Supported types: Oracle, MSSQL, PostgreSQL, MySQL / MariaDB · Fix the "
                        + "connection.");
    }

    private static String msgBusy() {
        return Msg.t("Şu an çok sayıda veritabanı sorgusu çalışıyor; bu çalıştırma atlandı · Sunucu ya da bağlantı için "
                        + "eşzamanlı sorgu sınırı dolu · Bir sonraki çalıştırma kendiliğinden denenecek; elle denediyseniz "
                        + "birkaç saniye sonra yeniden deneyin.",
                "Too many database queries are running right now; this run was skipped · The concurrency limit for the "
                        + "server or the connection is full · The next run will try again by itself; if you ran it by hand, "
                        + "try again in a few seconds.");
    }

    /** V-A: devre açık — kaç kez reddedildiğini ve ne yapılacağını söyler (alarm postasında da bu metin görünür). */
    static String msgBreakerOpen(DbConnectionProfile p) {
        int n = p == null || p.getAuthFailCount() == null || p.getAuthFailCount() < 1 ? 0 : p.getAuthFailCount();
        String nTr = n > 0 ? n + " kez " : "art arda ", nEn = n > 0 ? n + " times " : "repeatedly ";
        return Msg.t("Veritabanı parolayı " + nTr + "reddetti; kimlik doğrulama devresi açık — bağlantı denenmedi · "
                        + "Hesabın kilitlenmemesi için bu bağlantıyla çalıştırmalar durduruldu · Bağlantının parolasını "
                        + "düzeltin, sonra \"Bağlantıyı dene\" ile sınayın.",
                "The database rejected the password " + nEn + "; the authentication breaker is open — no connection was "
                        + "attempted · Runs on this connection are paused so the account is not locked · Fix the "
                        + "connection's password, then test the connection.");
    }

    /** V-A: günlük çalıştırma sınırı doldu. */
    static String msgDailyLimit(DbConnectionProfile p) {
        Integer limit = DbConnectionGuard.limitOf(p);
        String l = limit == null ? "" : " (" + limit + ")";
        return Msg.t("Bağlantının günlük çalıştırma sınırı doldu" + l + " · Bugün bu bağlantıyla yeni çalıştırma yapılmaz; "
                        + "sayaç gece yarısı (İstanbul) sıfırlanır · Gerekiyorsa bağlantıda günlük sınırı yükseltin.",
                "The connection's daily run limit is reached" + l + " · No new run is made on this connection today; the "
                        + "counter resets at midnight (Istanbul) · Raise the daily limit on the connection if needed.");
    }
}
