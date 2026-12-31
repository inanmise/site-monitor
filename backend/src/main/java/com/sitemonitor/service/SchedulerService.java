package com.sitemonitor.service;

import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.DnsMonitor;
import com.sitemonitor.model.DnsRecord;
import com.sitemonitor.model.PortCheck;
import com.sitemonitor.model.PortMonitor;
import com.sitemonitor.model.UptimeCheck;
import com.sitemonitor.model.PageCheck;
import com.sitemonitor.model.PageResourceIssue;
import com.sitemonitor.model.PageSpeedCheck;
import com.sitemonitor.model.PageSpeedResource;
import com.sitemonitor.service.failure.CheckFailure;
import com.sitemonitor.service.failure.FailureClassText;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DnsRecordRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.NetworkOutageEventRepository;
import com.sitemonitor.repository.PortCheckRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.repository.UptimeCheckRepository;
import com.sitemonitor.repository.KeywordMonitorRepository;
import com.sitemonitor.repository.KeywordResultRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.repository.PingCheckRepository;
import com.sitemonitor.model.KeywordMonitor;
import com.sitemonitor.model.PingMonitor;
import com.sitemonitor.model.KeywordResult;
import com.sitemonitor.model.PingCheck;
import com.sitemonitor.model.HttpMonitor;
import com.sitemonitor.model.HttpCheck;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.HttpCheckRepository;
import com.sitemonitor.model.DomainMonitor;
import com.sitemonitor.model.DomainCheck;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.service.retention.RetentionCatalog;
import com.sitemonitor.service.retention.RetentionService;
import com.sitemonitor.service.schedule.SweepLeadershipChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import jakarta.annotation.PostConstruct;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SchedulerService {

    private final CertificateCheckerService checkerService;
    private final CertificateService certService;
    private final EmailNotificationService emailService;
    private final EscalationService escalationService;
    private final MaintenanceService maintenanceService;
    private final CertificateInventoryRepository inventoryRepo;

    /** Keyword özel başlıklarının şifreli kaynağı — alan enjeksiyonu (constructor/test büyütmemek için). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private KeywordHeaderSecrets keywordHeaderSecrets;
    /** Anahtar kelime içerik değişimi temeli (kw-be2 Aşama 2, §7.2) — alan enjeksiyonu; yoksa değişim ölçülür ama temel alınmaz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.keyword.content.KeywordChangeBaselineService keywordBaselines;
    /** HTTP izlemesinin şifreli başlık / Basic auth parolası (2026-10-01) — alan enjeksiyonu (aynı gerekçe); yoksa sırsız. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SecretCipher secretCipher;
    private final LatestCheckRepository latestCheckRepo;
    private final AlertThresholdRepository thresholdRepo;
    private final JdbcTemplate jdbcTemplate;
    private final UserService userService;
    private final PermissionService permissionService;
    /** Tek seferlik geçmiş geri doldurma (K5) — açılışta koşar, nişanı kendi tablosunda tutar. */
    private final MonitorHistoryBackfillService historyBackfill;
    private final DataSource dataSource;
    private final ApplicationEventPublisher eventPublisher;   // readiness gating (REFUSING/ACCEPTING_TRAFFIC)

    private final PortCheckerService portCheckerService;
    private final PortMonitorRepository portMonitorRepo;
    private final PortCheckRepository portCheckRepo;

    private final DnsCheckerService dnsCheckerService;
    private final DnsMonitorRepository dnsMonitorRepo;
    private final DnsRecordRepository dnsRecordRepo;

    private final UptimeHttpCheckerService uptimeHttpCheckerService;
    private final UptimeCheckRepository uptimeCheckRepo;
    private final MonitoringOutageService monitoringOutageService;

    private final KeywordCheckerService keywordCheckerService;
    private final KeywordMonitorRepository keywordMonitorRepo;
    private final KeywordResultRepository keywordResultRepo;

    private final PingCheckerService pingCheckerService;
    private final PingMonitorRepository pingMonitorRepo;
    private final PingCheckRepository pingCheckRepo;

    private final HttpCheckerService httpCheckerService;
    private final HttpMonitorRepository httpMonitorRepo;
    private final HttpCheckRepository httpCheckRepo;
    private final RdapDomainExpiryService rdapDomainExpiryService;
    private final ActivityLogService activityLog;   // birleşik aktivite akışı (best-effort)
    private final AuditService auditService;         // sistem olayları (schema-patch, retention-purge)
    private final FailedLoginAnomalyIncidentService failedLoginAnomalyIncidentService;   // başarısız-login anomali taraması

    /** Sürüm & dağıtım geçmişi (K2, 2026-09-10) — isteğe bağlı: bean yoksa (test bağlamı) kancalar sessizce atlanır. */
    @Autowired(required = false)
    private DeploymentHistoryService deploymentHistory;
    @Autowired(required = false)
    private com.sitemonitor.service.userref.UserPublicIds userPublicIds;
    @Autowired(required = false)
    private BuildInfo buildInfo;
    /** Tablo kayıt defteri (SQL Playground "ne zaman oluştu / son değişim", 2026-09-11) — isteğe bağlı. */
    @Autowired(required = false)
    private SchemaTableRegistryService schemaRegistry;
    /** Oturum deposu (2026-10-09): açılış temizliği + Sistem Sağlığı özeti — bean yoksa bugünkü davranış. */
    @Autowired(required = false)
    private com.sitemonitor.service.session.SessionStoreService sessionStore;
    /** HTTP/Keyword/Sayfa vekil kararı (2026-09-21) — isteğe bağlı: bean yoksa doğrudan (bugünkü davranış). */
    @Autowired(required = false)
    private ProxyPolicyService proxyPolicy;
    /**
     * Dinamik yanıt-süresi taban çizgisi (2026-11-12) — isteğe bağlı: bean yoksa (golden / round-trip harness'ı dâhil)
     * taban çizgisi HİÇ koşmaz, SLOW kararı birebir sabit-eşik yolundadır. Yalnız lider çağırır (SLOW item'ları yalnız
     * lider kurar).
     */
    @Autowired(required = false)
    private com.sitemonitor.service.baseline.BaselineService baselineService;
    /** Alan adı süre-bitişi hatırlatmaları (2026-09-22, madde E) — isteğe bağlı: bean yoksa hatırlatma yok. */
    @Autowired(required = false)
    private DomainExpiryReminderService domainReminders;
    /** Alan adı yenileme planı — yenileme görülünce otomatik kapatma (2026-09-22, madde H). */
    @Autowired(required = false)
    private DomainRenewalPlanService domainRenewalPlans;
    /** Durum (uptime) yoklaması için kurumsal vekil (2026-09-21) — isteğe bağlı: bean yoksa doğrudan. */
    @Autowired(required = false)
    private ProxySettings proxySettings;
    /** DNS/Port standalone silinmiş-işareti tek seferlik yaması (2026-09-27) — isteğe bağlı: bean yoksa (test) atlanır. */
    @Autowired(required = false)
    private StandaloneMonitorDeletionBackfill standaloneDeletionBackfill;
    /** Fırtına devri geriye dönük günlük yaması (2026-09-30) — isteğe bağlı: bean yoksa (test) atlanır. */
    @Autowired(required = false)
    private StormSuppressionBackfill stormSuppressionBackfill;
    /** Eski çöp kutusunun tek seferlik kalıcı temizliği (2026-10-07) — isteğe bağlı: bean yoksa (test) atlanır. */
    @Autowired(required = false)
    private DeletedRecordsPurge deletedRecordsPurge;

    /**
     * Tek seferlik çöp kutusu temizliği + TEK sistem denetim olayı (silinen adlar/kimlikler — forensics). Denetim işlem
     * commit olduktan SONRA yazılır: düşen ya da başka pod'a kaybedilen koşu "temizlendi" izi bırakmaz.
     */
    private void runDeletedRecordsPurge() {
        if (deletedRecordsPurge == null) return;
        try {
            DeletedRecordsPurge.Result r = deletedRecordsPurge.applyOnce();
            if (r == null) return;   // nişan var — daha önce (ya da başka pod'da) koştu
            auditService.recordSystemEvent(DeletedRecordsPurge.AUDIT_EVENT, "SYSTEM", DeletedRecordsPurge.KEY, r.auditDetail());
            log.info("Eski çöp kutusu kalıcı temizlendi: {} envanter, {} Port, {} DNS kaydı; {} alarm kapandı",
                    r.inventory().size(), r.ports().size(), r.dns().size(), r.alertsClosed());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            log.info("Eski çöp kutusu temizliğini eşzamanlı açılan başka bir pod uyguladı — bu pod atlıyor");
        } catch (Exception e) {
            log.warn("Eski çöp kutusu temizliği uygulanamadı (sonraki açılışta yeniden denenecek): {}", e.getMessage());
        }
    }
    /** 7/24 İzleme Ekibi (NOC) şema yamaları (2026-09-27) — isteğe bağlı: bean yoksa (test) atlanır. */
    @Autowired(required = false)
    private com.sitemonitor.service.noc.NocSchemaPatches nocSchemaPatches;

    private final DomainMonitorRepository domainMonitorRepo;
    private final DomainCheckRepository domainCheckRepo;
    private final DomainCheckerService domainCheckerService;

    private final NetworkOutageEventRepository networkOutageRepo;

    private final WeeklyReportReminderService weeklyReportReminderService;
    private final WeeklyAvailabilityReportService weeklyAvailabilityReportService;
    private final com.sitemonitor.service.report.CertificateInventoryReportService certificateInventoryReportService;

    private final IncidentService incidentService;

    private final AppSettingsService appSettings;

    /** Gece temizliği artık bildirimsel RetentionCatalog üzerinden koşar (2026-08). */
    private final RetentionService retentionService;

    /** Per-monitör SONRAKİ VADE zamanı (epoch ms), key "type:id" — GRID semantiği (2026-08-03; ad tarihsel,
     *  testler reflection ile bağlı). Gerçek "check frequency": vade sabit interval adımlarıyla ilerler; sweep
     *  gecikmesi kadansa taşınmaz. 2026-10-09'dan beri yalnız ÖNBELLEK: yetkili kayıt {@code monitor_check_schedule}
     *  (küme geneli, {@link #clusterDue}); "round:&lt;ad&gt;" anahtarları süpürme turlarının vadesini tutar. Bean yoksa
     *  (manuel kurulum/test) ya da DB hata verirse eskisi gibi tek kaynak budur (restart'ta sıfırlanır). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastMonitorCheckAt = new java.util.concurrent.ConcurrentHashMap<>();

    /** Küme geneli zamanlama (2026-10-09) — alan enjeksiyonu (constructor/testleri büyütmemek için). Bean yoksa
     *  (manuel kurulum/test) {@code checkDue} ve tur kapıları birebir eski bellek içi davranışla çalışır. */
    @Autowired(required = false)
    private com.sitemonitor.service.schedule.ClusterScheduleService clusterSchedule;
    /** Cron yer tutucularını tur kaydı için çözer ({@code @Scheduled} ile aynı ifade) — isteğe bağlı. */
    @Autowired(required = false)
    private org.springframework.core.env.Environment environment;
    /** Vade kararlarının saati (ms) — testler iki "pod"u ortak saatte ilerletebilsin diye alan; üretimde duvar saati. */
    private java.util.function.LongSupplier scheduleClock = System::currentTimeMillis;
    /** Küme zamanlama hatası WARN kısıtlayıcısı (son WARN anı, ms). */
    private final AtomicLong clusterScheduleWarnAt = new AtomicLong();
    /** Yenilenen iş kilidi (2026-10-21, çok pod R1-A, MP-02) — alan enjeksiyonu (G2: kurucu değişmez). Bean yoksa (manuel
     *  kurulum/test) kilit yardımcıları birebir eski yenilemesiz SQL'i koşturur. */
    @Autowired(required = false)
    private com.sitemonitor.service.schedule.ClusterLockService lockService;
    /** {@code ContextClosedEvent}'in BU bağlamdan geldiğini ayırt etmek için (bir alt bağlamın kapanışı liderliği bırakmasın). */
    @Autowired(required = false)
    private org.springframework.context.ApplicationContext applicationContext;
    /** Tur sahiplenmesinin geçici veritabanı hatasıyla düştüğü (güvenli tarafta ATLANAN) tur sayısı — System Health. */
    private final AtomicLong roundClaimFailures = new AtomicLong();
    /** Son atlanan turun adı ve anı (System Health). */
    private final AtomicReference<String> lastRoundClaimFailure = new AtomicReference<>(null);
    /** Tur sahiplenmesinin geçici hata sonrası yeniden deneme beklemeleri (ms) — testler kısaltır. */
    private long[] roundClaimRetryDelaysMs = {250L, 1_000L};

    @Autowired
    @Qualifier("certCheckExecutor")
    private org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor certCheckExecutor;

    /** Alan enjeksiyonu bilinçli: constructor'ı (ve SchedulerServiceTest kurulumunu) büyütmemek için
     *  certCheckExecutor ile aynı desen. */
    @Autowired
    private CaAutoPinService caAutoPinService;

    /** Aynı gerekçeyle alan enjeksiyonu — envanter domain-expiry cache'ini günlük tazeleyen servis. */
    @Autowired
    private DomainExpiryRefreshService domainExpiryRefreshService;

    /** Sayfa-bütünlüğü (9. tür) — constructor'ı/testini büyütmemek için alan enjeksiyonu (aynı desen). */
    @Autowired
    private PageCheckerService pageCheckerService;
    @Autowired
    private com.sitemonitor.repository.PageMonitorRepository pageMonitorRepo;
    @Autowired
    private com.sitemonitor.repository.PageCheckRepository pageCheckRepo;
    @Autowired
    private com.sitemonitor.repository.PageResourceIssueRepository pageResourceIssueRepo;

    /** Sayfa Hızı — alan enjeksiyonu (aynı desen). */
    @Autowired
    private PageSpeedCheckerService pageSpeedCheckerService;
    @Autowired
    private com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedMonitorRepo;
    @Autowired
    private com.sitemonitor.repository.PageSpeedCheckRepository pageSpeedCheckRepo;
    @Autowired
    private com.sitemonitor.repository.PageSpeedResourceRepository pageSpeedResourceRepo;
    /**
     * Sayfa Hızı taban çizgisi (inceleme B3): bant kuruluyken açık PAGESPEED_SLOW alarmının sebebini okumak için — YALNIZ o
     * durumda, tek indeksli sorgu. Yoksa (elle kurulmuş testler) sebep okunamadı sayılır ve bugünkü "kalem yok" kuralı geçer.
     */
    @Autowired(required = false)
    private com.sitemonitor.repository.AlertEventRepository pageSpeedAlertRepo;

    /** Senaryo İzleme — alan enjeksiyonu (aynı desen). */
    @Autowired
    private ScriptedCheckerService scriptedCheckerService;
    @Autowired
    private com.sitemonitor.repository.ScriptedMonitorRepository scriptedMonitorRepo;
    @Autowired
    private com.sitemonitor.repository.ScriptedCheckRepository scriptedCheckRepo;
    /** Anomali guard'ı (L3) — koşum kaydedildikten sonra izlemeyi kapatabilir. */
    @Autowired
    private ScriptedAnomalyGuard scriptedAnomalyGuard;

    /**
     * Veritabanı Sorgu İzleme (11. tür, 2026-10-31) — alan enjeksiyonu, İSTEĞE BAĞLI: elle kurulan testlerde ve dilimli
     * bağlamlarda bean yokken tarama sessizce hiçbir şey yapmaz (diğer on tür bugünküyle aynı).
     */
    @Autowired(required = false)
    private com.sitemonitor.service.dbquery.DbQueryCheckerService dbQueryCheckerService;
    @Autowired(required = false)
    private com.sitemonitor.repository.DbQueryMonitorRepository dbQueryMonitorRepo;
    @Autowired(required = false)
    private com.sitemonitor.repository.DbQueryCheckRepository dbQueryCheckRepo;
    @Autowired(required = false)
    private com.sitemonitor.repository.DbConnectionProfileRepository dbConnectionProfileRepo;
    @Autowired(required = false)
    private com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendarService;
    @Autowired(required = false)
    private com.sitemonitor.service.dbquery.DbQueryAlertRowsService dbQueryAlertRows;

    /**
     * Nabız İzleme (12. tür, 2026-11-26) — alan enjeksiyonu, İSTEĞE BAĞLI: elle kurulan testlerde ve dilimli bağlamlarda bean
     * yokken tarama sessizce hiçbir şey yapmaz (diğer on bir tür bugünküyle aynı). Pasif tür: değerlendirme bir DB okumasıdır
     * ({@link com.sitemonitor.service.heartbeat.HeartbeatSweep}), uzaktan iş (3-3 CheckJobTypes) ve elle kontrol YOK.
     */
    @Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatMonitorRepo;
    @Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatSweep heartbeatSweep;
    @Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatLifecycle heartbeatLifecycle;

    @Value("${site.monitor.username:user}")
    private String adminUsername;

    @Value("${site.monitor.password:password}")
    private String adminPassword;

    /** Stale threshold: domain not checked within this many minutes is considered stale. */
    /** Sertifika süpürme cron'u — "sonraki kontrol" hesabı da bunu okur (tek kaynak). */
    @Value("${site.monitor.scheduler.cron:0 0 * * * *}")
    private String sweepCron;

    @Value("${site.monitor.scheduler.stale-minutes:65}")
    private int staleMinutes;

    /** Lock TTL: must be > the longest possible check run but short enough that a crashed
     *  instance doesn't block the cluster for too long. */
    @Value("${site.monitor.scheduler.lock-ttl-minutes:10}")
    private int lockTtlMinutes;

    /** Sertifika süpürmesinde İLERLEMESİZ bekleme tavanı (sn) — bkz. {@link #awaitCertCheck} (2026-10-08). Tek kontrolün
     *  meşru en kötü süresinin (kayıt başına ≤ 60 sn zaman aşımı × ≤ 5 deneme + OCSP/CRL/HSTS) üstünde, cömert seçildi. */
    static final long CERT_CHECK_MAX_WAIT_SECONDS = 900L;

    @Value("${site.monitor.check.sweep-max-wait-seconds:900}")
    private long certCheckMaxWaitSeconds = CERT_CHECK_MAX_WAIT_SECONDS;

    /** Sweep-level distributed lock TTL. Kısa tutulur (2 dk) → crash sonrası kilit hızlı
     *  self-heal olur; startup temizliği (clearStaleLocksForThisHost) de ayrıca siler.
     *  İzleme sweep'leri hızlıdır; çok sayıda monitörde bir sweep bu süreyi aşarsa 2+ pod'da
     *  ikinci pod aynı turu başlatabilir → o zaman artırılır (env: SWEEP_LOCK_TTL_MINUTES). */
    @Value("${site.monitor.scheduler.sweep-lock-ttl-minutes:2}")
    private int sweepLockTtlMinutes;

    /** Açılışta ağır iş (catch-up + tam tarama) bu kadar ms geciktirilir — login/BCrypt
     *  ilk dakikada CPU'yu kapışmasın. 0 = anında (eski davranış). */
    @Value("${site.monitor.scheduler.startup-check-delay-ms:60000}")
    private long startupCheckDelayMs;

    /** Açılış tam sertifika taramasının küme geneli tekrar penceresi (2026-10-09): bu süre içinde açılan diğer pod'lar
     *  (yuvarlanan dağıtım) taramayı yinelemez. Saatlik + bayat süpürmesi arayı zaten kapatır. */
    static final long STARTUP_CHECK_DEDUPE_MS = 15L * 60 * 1000;

    /** Açılış catch-up'ının küme tur penceresi ({@code round:startup-catchup}, 2026-10-21; ad kalıcı — G6). */
    static final long STARTUP_CATCHUP_ROUND_MS = 15L * 60 * 1000;

    @Value("${site.monitor.alert.default-warning-days:30}")
    private int defaultWarningDays;

    @Value("${site.monitor.alert.default-high-days:15}")
    private int defaultHighDays;

    @Value("${site.monitor.alert.default-critical-days:7}")
    private int defaultCriticalDays;

    @Value("${site.monitor.alert.default-realert-hours:24}")
    private int defaultReAlertHours;

    /** Bulk network failure threshold — when the network-class error rate in a single
     *  run reaches or exceeds this value (AND minNetworkErrors), the run is treated as
     *  a suspected outage and downstream alarm processing is suppressed. */
    @Value("${site.monitor.network.error-rate-threshold:0.50}")
    private double networkErrorRateThreshold;

    @Value("${site.monitor.network.min-errors:3}")
    private int networkMinErrors;

    /**
     * Sistem yöneticisi bildirim adresi — varsayılanı BOŞ.
     *
     * <p>Eskiden burada gerçek bir KİŞİSEL posta kutusu vardı: ayar (Ayarlar → Genel) boş
     * bırakıldığında kurumsal izleme aracının ağ kesintisi bildirimleri o kutuya gidiyordu.
     * Aynı ayarın diğer sekiz tüketicisi ({@code AuthController}, {@code LoginHelpController},
     * {@code IssueReportController}, …) zaten boş varsayılanla çalışıp adres yokken gönderimi
     * ATLIYOR; burası tek istisnaydı. Artık sözleşme her yerde aynı: adres yoksa mail yok.
     */
    @Value("${site.monitor.system-admin.email:}")
    private String systemAdminEmail;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Envanteri pasifleşip sweep'ten düşen DNS monitörünün açık alarmları (kontrol durduğu için
     *  recovery hiç gelmez → sessizce kapatılır). MonitoringController.DNS_ALERT_TYPES ile aynı küme. */
    private static final Set<String> DNS_SKIP_ALERT_TYPES = Set.of(
            EscalationService.TYPE_DNS_FAILURE, EscalationService.TYPE_DNS_CHANGED, EscalationService.TYPE_DNS_SLOW,
            EscalationService.TYPE_DNS_UNEXPECTED, EscalationService.TYPE_DNS_INCONSISTENT);

    /** Hostname portion of the instance ID — used to clear stale locks left by previous
     *  instances on the same machine (crash/kill without running the finally block). */
    private static final String HOSTNAME   = resolveHostname();
    private static final String INSTANCE_ID = HOSTNAME + "-"
            + UUID.randomUUID().toString().replace("-", "").substring(0, 8);

    /** Örnek kimliği (BuildInfo / dağıtım kaydı bunu okur; süreç ömrü boyunca sabit). */
    public static String instanceId() { return INSTANCE_ID; }
    public static String hostname()   { return HOSTNAME; }

    // In-process guard — prevents same JVM from running two checks concurrently
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<LocalDateTime> lastRun = new AtomicReference<>();
    private final AtomicReference<String> currentRunId = new AtomicReference<>("");
    private final AtomicReference<String> lastRunId    = new AtomicReference<>("");

    // Scan statistics — updated at end of each successful scan
    private final AtomicLong    lastRunDurationMs = new AtomicLong(0);
    private final AtomicInteger lastRunTotal      = new AtomicInteger(0);
    private final AtomicInteger lastRunWarnings   = new AtomicInteger(0);
    private final AtomicInteger lastRunErrors     = new AtomicInteger(0);
    /** Son sweep BAŞARISIZ bittiyse özet (aksi halde null). Sağlık ekranında görünür ki tur
     *  sessizce yanmasın — eskiden istisna yalnız Spring'in generic log satırına düşüyordu. */
    private final AtomicReference<String> lastRunFailure = new AtomicReference<>(null);

    /**
     * Küme tarama durumu (2026-10-23, çok pod R2b, MP-34): yukarıdaki alanlar taramayı KOŞTURAN pod'un belleğiydi; Sistem
     * Sağlığı'nı başka pod yanıtlayınca "tarama 2 saattir yok" bandı, "hiç çalışmadı" ve erken biten "Şimdi çalıştır" yoklaması
     * çıkıyordu. Her tur bitişinde ({@code runCheckForDomains}'in finally'si) türün satırı {@code scan_runs}'a yazılır; okumalar
     * oradan. Bean yoksa (elle kurulum / test) aynı sınıf bu servisin JdbcTemplate'iyle kurulur; tablo okunamazsa bu pod'un
     * belleği ({@code source: "local"}).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.health.ClusterHealthStore clusterHealthStore;
    private volatile com.sitemonitor.service.health.ClusterHealthStore fallbackHealthStore;

    com.sitemonitor.service.health.ClusterHealthStore healthStore() {
        com.sitemonitor.service.health.ClusterHealthStore s = clusterHealthStore;
        if (s != null) return s;
        s = fallbackHealthStore;
        if (s == null) {
            s = new com.sitemonitor.service.health.ClusterHealthStore(jdbcTemplate);
            fallbackHealthStore = s;
        }
        return s;
    }

    /** Taramanın 2 saatten eski son koşusu (canlı kilit yokken) → {@code scan_alarm}. */
    static final long SCAN_STALE_MS = 2L * 60 * 60 * 1000;

    /** Bu pod'un kilit / kira sahip kimliği (üretimde {@link #instanceId()}; çok pod testlerinde pod başına ayrı). */
    private String ownerId() {
        return lockService != null ? lockService.owner() : INSTANCE_ID;
    }

    // Toplu ağ kesintisi durumu (2026-10-21, çok pod — MP-01): eskiden bu pod'un belleğindeydi (AtomicBoolean'lar); artık
    // veritabanı satırı durum makinesidir — CertNetworkOutageService. Bean yoksa (bağlamsız birim testi) aynı servis bu
    // sınıfın kendi bağımlılıklarıyla kurulur: davranış iki yolda da aynı (veritabanı + yönetici postası).
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.outage.CertNetworkOutageService certNetworkOutage;
    private volatile com.sitemonitor.service.outage.CertNetworkOutageService fallbackNetworkOutage;

    com.sitemonitor.service.outage.CertNetworkOutageService networkOutage() {
        com.sitemonitor.service.outage.CertNetworkOutageService s = certNetworkOutage;
        if (s != null) return s;
        s = fallbackNetworkOutage;
        if (s == null) {
            synchronized (this) {
                s = fallbackNetworkOutage;
                if (s == null) {
                    s = new com.sitemonitor.service.outage.CertNetworkOutageService(jdbcTemplate, emailService, appSettings)
                            .withSystemAdminEmailDefault(systemAdminEmail);
                    fallbackNetworkOutage = s;
                }
            }
        }
        return s;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void runOnStartup() {
        log.info("Application started [instance={}] — bootstrapping...", INSTANCE_ID);
        // Senkron bootstrap boyunca trafiği REDDET: /health/readiness 503 döner → kubelet pod'u Service
        // endpoint'lerine EKLEMEZ. Böylece soğuk-JVM + şema patch + seeding sürerken kullanıcı isteği
        // bu pod'a yönlenmez (ilk tıklama askıda kalmaz). Bitince finally'de ACCEPTING → sıcak servis.
        AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.REFUSING_TRAFFIC);
        try {
            // Tek pod + görünürlük (2026-10-01, onaylı öneri 4): yamalar PostgreSQL advisory lock altında koşar
            // (alınamazsa eskisi gibi kilitsiz); gerçek hatalar WARN + özet + sitemonitor.schema.patch.* metrikleri.
            var patchRun = patchRunner();
            patchRun.runExclusive(this::applySchemaPatches);
            patchRun.finish();
            auditService.recordSystemEvent("SCHEMA_PATCH", "SYSTEM", "db", "başlangıç şema yamaları uygulandı");
            // Silme KALICI (2026-10-07, kullanıcı kararı): eski sürümün çöp kutusu (yumuşak silinmiş envanter + bağımsız
            // Port/DNS) TEK SEFER kalıcı silinir — şema yamalarından SONRA (tüm tablolar hazır). Nişanlı, çoklu pod güvenli;
            // hata açılışı düşürmez, nişan yazılmadığı için sonraki açılış yeniden dener.
            runDeletedRecordsPurge();
            // Dağıtım kaydı: şema yamalarından SONRA (tablo/indeks hazır). Hata içeride yutulur — açılışı
            // hiçbir koşulda durdurmaz (K2). Tür (UPGRADE/RESTART/ROLLBACK) satırlardan türetilir, burada değil.
            bootstrapStep("deployment-history", () -> { if (deploymentHistory != null) deploymentHistory.recordStartup(); });
            bootstrapStep("schema-registry", () -> { if (schemaRegistry != null) schemaRegistry.tickNow(); });   // yeni tablolar first_seen alsın (liderlikten bağımsız — PF3 #9)
            // Tohumlama (2026-10-21, çok pod R1-A, MP-20): "boş mu → ekle" adımları aynı anda açılan iki pod'da yarışıyordu
            // (ilk kurulum replicaCount 2, sürüm + replika aynı helm upgrade'de). Kazanan pod'u bırakıp kaybedenin
            // ApplicationReadyEvent'inden kaçan benzersizlik istisnası açılışı düşürüyor, eşiksiz "default" eşik satırı
            // ikilenebiliyordu. Artık şema yamalarıyla AYNI advisory lock (SMSCHEMA) altında sırayla ve HER ADIM KENDİ
            // try/catch'inde: bir adımın hatası (WARN) sonrakileri ve aşağıdaki kilit / kira / kesinti adımlarını durdurmaz.
            runBootstrapSeeding();
            bootstrapStep("orphan-warning", this::warnOnOrphanedRecords);
            // Aşağıdaki adımlar tohumlamanın sonucundan bağımsız HER ZAMAN koşar (kira yenileyicisi başlamazsa pod lider
            // olamaz; eski örneğin kilitleri temizlenmezse işler TTL boyunca durur).
            bootstrapStep("stale-locks", this::clearStaleLocksForThisHost);
            bootstrapStep("stale-sweep-leader", this::clearStaleSweepLeaderOfThisHost);
            bootstrapStep("sweep-leader-renewer", this::startSweepLeaderRenewer);
            bootstrapStep("outage-restore", this::restoreOutageStateFromDb);
        } finally {
            // Senkron bootstrap bitti (başarılı ya da değil — mevcut davranış: app yine de çalışmaya
            // devam eder) → trafiğe HAZIR. Gecikmeli ağır tarama aşağıda arka planda kalır.
            if (deploymentHistory != null) deploymentHistory.markReady();   // ready_at = trafiğe hazır anı
            AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);
            log.info("Bootstrap complete — readiness=ACCEPTING_TRAFFIC [instance={}]", INSTANCE_ID);
        }
        // 2026-10-08: filtrelenen alanlara eklenen indeksler trafiğe HAZIR olduktan SONRA arka planda kurulur
        // (CONCURRENTLY, havuz dışı oturum, pod'lar arası tek kurucu, yarıda kalanı onarır) — readiness hiç beklemez;
        // kurulana kadar sorgular bugünkü gibi indekssiz çalışır. Bkz. DeferredIndexBuilder.
        try {
            deferredIndexes().startInBackground();
        } catch (Exception e) {
            log.warn("Ertelenmiş indeks kurulumu başlatılamadı (sonraki açılış yeniden dener): {}", e.getMessage());
        }
        // Ağır açılış işi (escalation catch-up + tam sertifika taraması) ANINDA
        // çalışırsa, CPU-sınırlı pod'da JVM ısınması + bu işin TLS/OCSP/CRL kriptosu
        // ilk interaktif isteği (login → BCrypt) aç bırakır → login ~1dk askıda kalır.
        // Bu yüzden tek daemon thread'e alıp startupCheckDelayMs kadar geciktiriyoruz;
        // pod Ready olur olmaz login CPU'yu serbest bulur, ağır iş JVM ısınınca başlar.
        Thread t = new Thread(this::runStartupCheck, "startup-check");
        t.setDaemon(true);
        startupCheckThread = t;
        t.start();
    }

    /** Tek pod / H2'de (advisory lock yok) aynı JVM'deki eşzamanlı tohumlamaları da sıraya sokar (çok pod testleri). */
    private static final Object BOOTSTRAP_SEED_MONITOR = new Object();

    /**
     * Açılış tohumlaması (MP-20): yönetici hesabı, opak kimlik doldurma, oturum işaretleri, geçmiş doldurma, izin
     * varsayılanları, olay seçenekleri, varsayılan eşik — bugünkü SIRAYLA, ama {@code SMSCHEMA} advisory lock altında
     * (PostgreSQL; kilit 60 sn'de alınamazsa kilitsiz — yamalarla aynı kural) ve her adım kendi try/catch'inde. Aynı anda
     * açılan ikinci pod birincinin bitirmesini bekler, "boş" değil "dolu" görür; bir adım düşse de diğerleri koşar.
     */
    void runBootstrapSeeding() {
        Runnable seeding = () -> {
            synchronized (BOOTSTRAP_SEED_MONITOR) {
                bootstrapStep("admin-bootstrap", () -> userService.ensureBootstrapped(adminUsername, adminPassword));
                // Opak kullanıcı kimliği (2026-10-08): eski hesaplara kimlik + önbellek ısıtma.
                bootstrapStep("user-public-ids", () -> { if (userPublicIds != null) userPublicIds.backfill(); });
                // In-memory oturumlar restart'ta silinir ama DB'deki activeSessionId kalır → aksi halde
                // "Aktif Oturum" sayımı şişer ve restart sonrası ilk login'de gerçekte canlı oturum
                // olmasa da "başka yerde aktif oturum" onayı çıkar. Açılışta stale işaretleri temizle.
                // JDBC deposunda (2026-10-09) oturumlar yaşar: yalnız depoda karşılığı kalmamış işaretler temizlenir.
                bootstrapStep("session-markers", () -> {
                    int cleared = sessionStore != null ? sessionStore.clearStaleActiveSessionMarkers() : userService.clearAllActiveSessions();
                    if (cleared > 0) log.info("Cleared {} stale active-session marker(s) on startup", cleared);
                });
                // Geçmiş tablosu ŞEMA YAMALARINDAN SONRA doldurulur (tablo/kolonlar hazır olmalı); hata bir sonraki başlangıçta
                // yeniden denenir.
                bootstrapStep("history-backfill", () -> {
                    int moved = historyBackfill.runOnce();
                    if (moved > 0) log.info("İzleme değişiklik geçmişi denetimden dolduruldu: {} satır", moved);
                });
                bootstrapStep("permission-defaults", permissionService::seedDefaultsIfEmpty);
                // katalogda yeni eklenen modüllerin grant'lerini backfill et
                bootstrapStep("permission-missing", permissionService::seedMissingDefaults);
                // Politika yükseltmeleri: seedMissingDefaults yalnız EKSİK satırı ekler, var olan allowed=false satırını
                // çevirmez — sonradan gevşetilen bir varsayılan mevcut kurulumlarda ancak bununla geçerli olur.
                bootstrapStep("permission-upgrades", permissionService::applyPolicyUpgrades);
                bootstrapStep("incident-options", incidentService::seedOptions);   // olay modülü varsayılan kanalları (idempotent)
                bootstrapStep("default-threshold", this::ensureDefaultThreshold);
            }
        };
        try {
            new com.sitemonitor.service.schema.SchemaPatchRunner(jdbcTemplate).runExclusive(seeding);
        } catch (Exception e) {
            log.warn("Açılış tohumlaması tamamlanamadı (sonraki açılış yeniden dener): {}", e.toString());
        }
    }

    /** Bir açılış adımı: hatası WARN olur, açılışı ve sonraki adımları durdurmaz. */
    private void bootstrapStep(String name, Runnable step) {
        try {
            step.run();
        } catch (Exception e) {
            log.warn("Açılış adımı '{}' başarısız (açılış sürüyor; sonraki açılış yeniden dener): {}", name, e.toString());
        }
    }

    /** Gecikmeli açılış işinin iş parçacığı — kapanışta kesilir ({@link #stopStartupCheck()}). */
    private volatile Thread startupCheckThread;
    /** Kapanış başladı: gecikmeli açılış işi artık başlamaz. */
    private volatile boolean startupCheckStopped;

    /**
     * Gecikmeli açılış işi: kaçırılmış günlük bildirim telafisi + tam sertifika taraması.
     *
     * <p><b>Kapanışa dayanıklı (2026-10-11).</b> İş parçacığı kapanışta durdurulmuyordu: bağlam gecikme içinde kapanınca
     * (pod durdurma, test bağlamı) süre dolduğunda KAPALI bağlamda {@code runCheck()} koşup yakalanmamış
     * {@code BeanCreationException} fırlatıyordu — CI'da bir entegrasyon testinin bağlamı kapandıktan tam 60 sn sonra o
     * sırada koşan, Awaitility'li ilgisiz bir test bu hatayla düştü. Artık kapanış başladıysa hiçbir adım başlamaz,
     * uyku kesilir ve hiçbir istisna iş parçacığından kaçmaz (kapanıştaysa DEBUG, değilse WARN; saatlik tarama telafi eder).
     */
    void runStartupCheck() {
        try {
            if (startupCheckDelayMs > 0) Thread.sleep(startupCheckDelayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        }
        if (startupCheckStopped) return;
        // Dağıtık kilit (2026-10-09): yuvarlanan dağıtımda N pod aynı anda açılıp AYNI kaçırılmış bildirimi N kez
        // gönderiyordu. Kilit başka pod'daysa bu pod atlar (o pod gönderiyor); kilit TTL'i aşan uzun bir koşuda geç
        // başlayan pod da göndermez — catch-up her alarmı göndermeden önce taze satırdan yeniden değerlendirir.
        // Küme turu (2026-10-21, çok pod R1-A, MP-03): yuvarlanan dağıtımda her yeni pod 60 sn sonra AYRI bir catch-up koşuyordu;
        // kilit tek tur boyunca tutulup bırakıldığı için birbirini izleyen açılışlar aynı alarmları yeniden değerlendiriyordu.
        // Son STARTUP_CATCHUP_ROUND_MS içinde başka bir pod koştuysa atlanır (alarm başına sahiplenme ayrıca C2'de).
        try {
            runWithSchedulerLock("startup-catchup", () -> {
                if (roundDue("startup-catchup", STARTUP_CATCHUP_ROUND_MS)) escalationService.catchUpMissedDailyAlerts();
                else log.info("Açılış catch-up atlandı — son {} dk içinde başka bir pod koşturdu [instance={}]",
                        STARTUP_CATCHUP_ROUND_MS / 60_000L, INSTANCE_ID);
            });
        }
        catch (Exception e) { log.warn("Startup catch-up (daily) failed: {}", e.getMessage()); }
        if (startupCheckStopped) return;
        // (2026-10-07) catchUpAlertsOnDeletedDomains kaldırıldı: silme kalıcı, yumuşak silinmiş envanter kalmaz.
        // Küme tur kaydı (2026-10-09): yuvarlanan dağıtımda N yeni pod'un HER BİRİ tüm sertifikaları yeniden
        // tarıyordu. Son STARTUP_CHECK_DEDUPE_MS içinde başka bir açılış taraması koştuysa bu pod atlar; tek pod'da
        // (açılışlar arası daha uzun) davranış aynı. Elle "Şimdi kontrol et" bu kayda bakmaz.
        try {
            if (roundDue("cert-startup", STARTUP_CHECK_DEDUPE_MS)) runCheck();
            else log.info("Açılış sertifika taraması atlandı — son {} dk içinde başka bir pod koşturdu [instance={}]",
                    STARTUP_CHECK_DEDUPE_MS / 60_000L, INSTANCE_ID);
        } catch (Exception e) {
            if (startupCheckStopped) log.debug("Açılış sertifika taraması kapanışta yarıda kaldı: {}", e.toString());
            else log.warn("Açılış sertifika taraması başarısız (saatlik tarama telafi eder): {}", e.getMessage());
        }
    }

    /** Kapanış: gecikmeli açılış işi artık başlamaz; uykudaysa kesilir. */
    void stopStartupCheck() {
        startupCheckStopped = true;
        Thread t = startupCheckThread;
        startupCheckThread = null;
        if (t != null && t.isAlive() && t != Thread.currentThread()) t.interrupt();
    }

    /**
     * Removes any scheduler lock left by a previous instance on THIS machine that
     * crashed or was killed before the finally block ran.
     * Locks from other hosts (different hostname prefix) are intentionally preserved
     * so rolling restarts in HA clusters don't cancel a running check on another node.
     */
    private void clearStaleLocksForThisHost() {
        try {
            int deleted = jdbcTemplate.update(
                "DELETE FROM scheduler_lock WHERE name = ? AND locked_by LIKE ?",
                "cert-check", HOSTNAME + "-%");
            // İzleme alarm pipeline'ının tip+domain bazlı kilitleri (TTL zaten
            // kendini temizler; bu sadece crash sonrası toparlanmayı hızlandırır)
            deleted += jdbcTemplate.update(
                "DELETE FROM scheduler_lock WHERE name LIKE 'mon-alert:%' AND locked_by LIKE ?",
                HOSTNAME + "-%");
            // İzleme sweep kilitleri (uptime/port/keyword/ping/dns '-sweep'). Crash sonrası
            // bu host'un bıraktığı satırı anında sil → sweep'ler TTL (2 dk) dolana kadar susmasın.
            deleted += jdbcTemplate.update(
                "DELETE FROM scheduler_lock WHERE name LIKE '%-sweep' AND locked_by LIKE ?",
                HOSTNAME + "-%");
            if (deleted > 0) {
                log.info("Cleared {} stale scheduler lock(s) from previous instance(s) on this host", deleted);
            }
        } catch (Exception e) {
            log.warn("Could not clear stale scheduler lock: {}", e.getMessage());
        }
    }

    /** Idempotent DDL patches for columns that ddl-auto=update may miss on existing tables. */
    /**
     * Kişi-webhook izleme bayrağı (notifyWebhook=false) sweep bağlamına damgalanır: alarm hunisi
     * (EscalationService.sendCombinedAlert → UserPushService.enqueueAlert) monitör nesnesini hiç
     * görmez, kararı buradan okur (SKIPPED_MONITOR_OFF). Bayrak açıkken ctx AYNEN döner — mail
     * yolunun bağlamına hiçbir şey eklenmez.
     */
    static Map<String, Object> pushCtx(Map<String, Object> ctx, Boolean notifyWebhook) {
        if (!Boolean.FALSE.equals(notifyWebhook)) return ctx;
        Map<String, Object> out = new LinkedHashMap<>(ctx == null ? Map.of() : ctx);
        out.put("push_disabled", true);
        return out;
    }

    /**
     * {@code pushCtx}'in E-POSTA eşleniği: izlemenin {@code notifyEmail} bayrağı kapalıysa ctx'e
     * {@code mail_disabled} damgası basar; {@code EscalationService.sendCombinedAlert} bunu okuyup
     * maili atlar (webhook BAĞIMSIZ koşmaya devam eder).
     *
     * <p>Bayrak bugüne kadar backend'de HİÇBİR yerde okunmuyordu — formdaki "E-mail" kutusu süstü,
     * işaretini kaldırmak mail gönderimini durdurmuyordu. {@code Boolean.FALSE.equals} null-güvenli:
     * kolonu sonradan eklenen ESKİ satırlar {@code null} taşır ve mail almaya devam eder; yalnız
     * kullanıcının BİLEREK kapattığı izlemeler susar.
     */
    static Map<String, Object> mailCtx(Map<String, Object> ctx, Boolean notifyEmail) {
        if (!Boolean.FALSE.equals(notifyEmail)) return ctx;
        Map<String, Object> out = new LinkedHashMap<>(ctx == null ? Map.of() : ctx);
        out.put("mail_disabled", true);
        return out;
    }

    /**
     * Per-monitor TEYİT/KURTARMA ayarlarını ctx'e basar — {@code MonitoringOutageService} bunları
     * okuyup alarmı N denemeden önce AÇMAZ, kurtarmayı M başarılı kontrolden önce KAPATMAZ.
     *
     * <p>DNS ve Domain türlerinde bu anahtarlar HİÇ basılmıyordu; o iki tür GLOBAL varsayılana
     * sabitliydi ("kaç kez doğrulayayım?" sorusu formda hiç sorulmuyordu). Artık izleme bazında
     * ayarlanabiliyor. null değerler yine global varsayılana düşer — mevcut izlemelerin
     * DOĞRULAMA davranışı değişmez. Tek fark KURTARMA tarafında: global varsayılan 1'dir
     * (ilk başarılı kontrolde kapat), izleme varsayılanı ise diğer yedi türle hizalı 3'tür.
     */
    private static Map<String, Object> confirmCtx(Map<String, Object> ctx, Integer attempts,
                                                  Integer attemptSec, Integer recChecks, Integer recSec) {
        Map<String, Object> out = ctx == null ? new LinkedHashMap<>() : ctx;
        out.put("monitor_confirm_attempts", attempts);
        out.put("monitor_confirm_interval_ms", attemptSec != null ? attemptSec * 1000L : null);
        out.put("monitor_recovery_checks", recChecks);
        out.put("monitor_recovery_interval_ms", recSec != null ? recSec * 1000L : null);
        return out;
    }

    @PostConstruct
    void registerStillMonitored() {
        monitoringOutageService.setStillMonitored(this::isStillMonitored);
    }

    /**
     * Teyit zinciri için hedef canlılığı: ctx'teki {@code monitor_id} ile ilgili tabloya bakar,
     * satır yoksa ya da {@code active=false} ise {@code false}. Envanter kaynaklı ACCESSIBILITY
     * domain ile envanterde aranır (aktif + silinmemiş). Envanter-türevi port/DNS satırlarında
     * envanter de canlı olmalı. Kimlik yoksa (eski/ctx'siz kalem) {@code true} — davranış değişmez.
     */
    boolean isStillMonitored(MonitoringOutageService.SweepItem item) {
        String t = item.alertType() == null ? "" : item.alertType();
        Map<String, Object> ctx = item.ctxExtra();
        Long id = ctx != null && ctx.get("monitor_id") instanceof Number n ? n.longValue() : null;
        if (EscalationService.TYPE_ACCESSIBILITY.equals(t)) return inventoryLive(item.domain());
        if (id == null) return true;
        if (t.startsWith("HTTP_") || EscalationService.TYPE_DOMAIN_EXPIRY.equals(t))
            return httpMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("PORT_"))
            return portMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())
                    && (Boolean.TRUE.equals(m.getStandalone()) || inventoryLive(m.getHost()))).orElse(false);
        if (t.startsWith("DNS_"))
            return dnsMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())
                    && (Boolean.TRUE.equals(m.getStandalone()) || inventoryLive(m.getDomain()))).orElse(false);
        if (t.startsWith("KEYWORD"))
            return keywordMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("PING_"))
            return pingMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("PAGESPEED_"))
            return pageSpeedMonitorRepo == null || pageSpeedMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("PAGE_"))
            return pageMonitorRepo == null || pageMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("SCRIPTED_"))
            return scriptedMonitorRepo == null || scriptedMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        if (t.startsWith("DBQUERY_"))
            return dbQueryMonitorRepo == null || dbQueryMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        // Nabız (2026-11-26): izleme etkin, anahtarı üretilmiş (anahtarsız iş sinyal gönderemez) ve ADI hâlâ alarm anahtarı
        // (zincir sürerken yeniden adlandırıldıysa eski adın zinciri düşer — yeni ad sonraki turda kendi zincirini açar).
        if (t.startsWith("HEARTBEAT_"))
            return heartbeatMonitorRepo == null || heartbeatMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())
                    && m.getKeyHash() != null
                    && (item.domain() == null || item.domain().equals(m.getName()))).orElse(false);
        if (t.startsWith("DOMAINMON_"))
            return domainMonitorRepo.findById(id).map(m -> Boolean.TRUE.equals(m.getActive())).orElse(false);
        return true;
    }

    private boolean inventoryLive(String domain) {
        if (domain == null) return true;
        // Elle yüklenen sertifika kaydı (2026-10-06) ağ izlemesi (erişilebilirlik, envanter türevi port/DNS) için "canlı
        // hedef" değildir — teyit zinciri onun adına koşmaz.
        return inventoryRepo.findByDomain(domain)
                .map(i -> Boolean.TRUE.equals(i.getActive()) && i.getDeletedAt() == null && !i.isManual())
                .orElse(false);
    }

    /**
     * İ1 madde 6 (2026-12-03): ham sonuçtaki arıza sınıfını ({@code failure_reason} + {@code failure_detail}) şekillenmiş
     * sonuca taşır — YALNIZ ham sonuç taşıyorsa (eski sürüm işçisi / sınıfsız sonuç → çıktı birebir eskisi).
     */
    static void copyFailureClass(Map<String, Object> raw, Map<String, Object> out) {
        if (raw == null || out == null) return;
        if (raw.get(CheckFailure.KEY_REASON) instanceof String s && !s.isBlank()) out.put(CheckFailure.KEY_REASON, s);
        if (raw.get(CheckFailure.KEY_DETAIL) instanceof String d && !d.isBlank()) out.put(CheckFailure.KEY_DETAIL, d);
    }

    /**
     * İ1 madde 6: arıza sınıfını alarm bağlamına koyar — YALNIZ {@code site.monitor.notify.failure-class} AÇIKKEN ve kod
     * katalogdaysa ({@link CheckFailure#reasonOf}). Kapalıyken bağlam bayt bayt bugünkü (eşdeğer altın kayıtlar değişmez).
     * {@code failure_detail} yalnız dolu ve tavan içindeyse (anlık görüntü anahtarı; posta yer tutucuları ondan doldurur).
     */
    void putFailureClass(Map<String, Object> ctx, Map<String, Object> r) {
        if (ctx == null || r == null || !failureClassOn()) return;
        String code = CheckFailure.reasonOf(r);
        if (code == null) return;
        ctx.put(CheckFailure.KEY_REASON, code);
        String detail = CheckFailure.detailOf(r);
        if (detail != null) ctx.put(CheckFailure.KEY_DETAIL, detail);
    }

    /** Ayar canlı okunur; okunamazsa kapalı (bugünkü davranış). */
    boolean failureClassOn() {
        try {
            return appSettings != null && appSettings.getBoolean(FailureClassText.KEY, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** İki kanal bayrağını birlikte uygular — çağrı yerlerinde tek sarmalayıcı kalsın. */
    static Map<String, Object> chanCtx(Map<String, Object> ctx, Boolean notifyEmail, Boolean notifyWebhook) {
        return mailCtx(pushCtx(ctx, notifyWebhook), notifyEmail);
    }

    /**
     * Kanal bayrakları + ALARM SEVİYESİ (2026-09-19): izlemenin seçili seviyesi ({@code alert_level}) sweep
     * bağlamına damgalanır; {@code processConfirmedOutage} bağlamdaki seviyeyi {@code levelFor} yerine kullanır.
     * Bağlam zaten bir seviye taşıyorsa (alan adı süre-bitişi/EPP durumu gibi HESAPLANAN kademe) EZİLMEZ.
     * Herkese açık (2026-11-26): nabız taraması ({@code service.heartbeat.HeartbeatSweep}) başka pakette — aynı kanal /
     * seviye damgası tek yerden.
     */
    public static Map<String, Object> chanCtx(Map<String, Object> ctx, com.sitemonitor.model.MonitorAlertPrefs m) {
        Map<String, Object> out = chanCtx(ctx, m.getNotifyEmail(), m.getNotifyWebhook());
        out.putIfAbsent("alert_level", com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        return out;
    }

    private void applySchemaPatches() {
        // DNS/Port standalone "silinmiş" ≠ "duraklatılmış" (2026-09-27, kullanıcı kararı). Nullable kolon — ddl-auto da
        // ekler ama ona güvenilmez (açık, idempotent yama). Eski pasif standalone satırların silinmiş işaretlenmesi
        // TEK SEFERLİKTİR ve kendi nişan tablosuyla korunur (her açılışta koşsaydı yükseltmeden sonra duraklatılanlar
        // silinirdi) — bkz. StandaloneMonitorDeletionBackfill. Hata açılışı durdurmaz; nişan yazılmadığı için sonraki
        // açılış yeniden dener.
        patch("ALTER TABLE port_monitors ADD COLUMN deleted_at VARCHAR(30)");
        patch("ALTER TABLE dns_monitors ADD COLUMN deleted_at VARCHAR(30)");
        // O-b2 (2026-09-29): sessiz kapanış işareti — fırtına çözümü "susturulan" üyeyi "kurtuldu" saymasın.
        // Nullable (NULL = normal kapanış); ddl-auto da ekler ama açık, idempotent yama proje geleneği.
        patch("ALTER TABLE alert_events ADD COLUMN resolved_silently BOOLEAN");
        // 2026-09-30 (prod olayı): fırtınaya sessizce bağlanmış eski alarmlara "bildirim fırtınaya devredildi" izi.
        // Tek seferlik, nişanlı; yalnız hiç bildirim satırı olmayan storm_id'li olaylara yazar.
        if (stormSuppressionBackfill != null) {
            try {
                stormSuppressionBackfill.applyOnce();
            } catch (Exception e) {
                log.warn("Fırtına devri geriye dönük günlük yaması uygulanamadı (sonraki açılışta yeniden denenecek): {}", e.getMessage());
            }
        }
        if (standaloneDeletionBackfill != null) {
            try {
                standaloneDeletionBackfill.applyOnce();
            } catch (Exception e) {
                log.warn("Standalone DNS/Port silinmiş-işareti yaması uygulanamadı (sonraki açılışta yeniden denenecek): {}",
                        e.getMessage());
            }
        }
        // Sürüm & dağıtım geçmişi (2026-09-10): BACKFILL idempotency — audit_ref tekil (NULL'lar hariç, kısmi indeks).
        // ddl-auto=update dolu tabloya UNIQUE eklemez ([[ddl-auto sessiz kısıt tuzağı]]) → açık patch.
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_deploy_audit_ref ON deployment_history(audit_ref) WHERE audit_ref IS NOT NULL");
        // Tablo kayıt defteri (entity YOK, ham DDL): SchemaTableRegistryService — first_seen / last_change.
        patch(SchemaTableRegistryService.DDL);
        // Kişi-webhook kanalı (2026-08): izleme-bazlı bayrak + kişi opt-out. Dolu tablolara
        // NOT NULL eklenmez (Hibernate yutar, kolon oluşmaz) — nullable + kod tarafında vars. true.
        patch("ALTER TABLE http_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE port_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE dns_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE keyword_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE ping_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE page_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE scripted_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        patch("ALTER TABLE domain_monitors ADD COLUMN notify_webhook BOOLEAN DEFAULT true");
        // E-posta kanal bayragi: bu uc turde HIC yoktu (form da gostermiyordu). Dolu tabloya
        // NOT NULL eklenmez — nullable + kodda vars. true; eski satirlar null kalir ve
        // null-guvenli okuma sayesinde mail almaya DEVAM eder.
        patch("ALTER TABLE dns_monitors ADD COLUMN notify_email BOOLEAN DEFAULT true");
        patch("ALTER TABLE ping_monitors ADD COLUMN notify_email BOOLEAN DEFAULT true");
        // Ping yavaşlık alarmı (göreli eşik) — üçü de nullable + DEFAULT'lu: dolu tabloda
        // ddl-auto NOT NULL kolonu SESSİZCE eklemiyor, açık patch şart (bkz. sınıf başı notu).
        patch("ALTER TABLE ping_monitors ADD COLUMN slow_response_enabled BOOLEAN DEFAULT false");
        patch("ALTER TABLE ping_monitors ADD COLUMN slow_baseline_window_minutes INTEGER DEFAULT 10");
        patch("ALTER TABLE ping_monitors ADD COLUMN slow_threshold_percent INTEGER DEFAULT 20");
        patch("ALTER TABLE domain_monitors ADD COLUMN notify_email BOOLEAN DEFAULT true");
        // Dogrulama/kurtarma alanlari DNS ve Domain turlerinde HIC yoktu: tek anlik hata
        // dogrudan alarm aciyordu, digerlerinde ise N deneme bekleniyordu. Ayni soru her
        // turde ayni sekilde sorulmali. Nullable + kodda varsayilan (3/30/3/30).
        for (String tbl : new String[]{"dns_monitors", "domain_monitors"}) {
            patch("ALTER TABLE " + tbl + " ADD COLUMN confirm_attempts INTEGER DEFAULT 3");
            patch("ALTER TABLE " + tbl + " ADD COLUMN confirm_interval_seconds INTEGER DEFAULT 30");
            patch("ALTER TABLE " + tbl + " ADD COLUMN recovery_checks INTEGER DEFAULT 3");
            patch("ALTER TABLE " + tbl + " ADD COLUMN recovery_interval_seconds INTEGER DEFAULT 30");
        }
        patch("ALTER TABLE app_users ADD COLUMN push_opt_out BOOLEAN DEFAULT false");
        // Kişi-webhook ANTI-LOOP garantisi DB seviyesindedir; ddl-auto'ya bırakılamaz. Prod
        // açılışında Hibernate 'constraint "ux_push_event_phase_user" ... does not exist, skipping'
        // yazdı: ddl-auto=update MEVCUT tabloya unique kısıt eklemeyi güvenilir biçimde yapmaz.
        // Kısıt olmazsa aynı olayın aynı fazı aynı kişiye iki kez yazılabilirdi (kod tarafındaki
        // dedupe kontrolü yarışta son sözü söyleyemez). İdempotent index — TEST satırlarında
        // alert_event_id NULL'dır ve Postgres'te NULL'lar çakışmaz, yani test tekrarı serbest kalır.
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_push_event_phase_user "
                + "ON user_push_deliveries(alert_event_id, dedupe_key, username)");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_push_scope ON user_push_scopes(scope_type, scope_key)");
        patch("ALTER TABLE certificate_checks ADD COLUMN run_id TEXT");
        patch("ALTER TABLE uptime_checks ADD COLUMN maintenance BOOLEAN DEFAULT false");
        patch("ALTER TABLE certificate_checks ADD COLUMN maintenance BOOLEAN DEFAULT false");
        // Sertifika kontrol süresi (elapsed_ms) — ölçülüyordu ama saklanmıyordu; yanıt süresi grafiği
        // bu kolonla besleniyor. Geriye dönük veri üretilemez, mevcut satırlar NULL kalır (istatistiğe girmez).
        patch("ALTER TABLE certificate_checks ADD COLUMN response_ms INTEGER");
        patch("ALTER TABLE alert_events ADD COLUMN resolved_by TEXT");
        // Manuel onay/çözüm gerekçesi — "kim ve ne zaman"ın yanına "NEDEN". Eski satırlarda NULL
        // kalır (geriye dönük üretilemez); gösterim tarafı null'ı boş blok çizmeden geçmeli.
        patch("ALTER TABLE alert_events ADD COLUMN acknowledged_note TEXT");
        patch("ALTER TABLE alert_events ADD COLUMN resolved_note TEXT");
        // Alarm fırtınası (alert storm) bağı + per-group scoping (ddl-auto zaten ekler — güvenlik ağı).
        patch("ALTER TABLE alert_events ADD COLUMN storm_id BIGINT");
        patch("ALTER TABLE alert_events ADD COLUMN oncall_emails TEXT");   // nöbetçi olarak bildirilenler (2026-10-12)
        // Haftalık nöbet bildirimi (2026-11-15) — takım kendisi açar; hepsi boş olabilir (boş = kapalı / varsayılan)
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_enabled BOOLEAN");
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_mail BOOLEAN");
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_push BOOLEAN");
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_day INTEGER");
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_time VARCHAR(5)");
        patch("ALTER TABLE oncall_schedules ADD COLUMN weekly_notice_since VARCHAR(19)");
        patch("ALTER TABLE oncall_weekly_notices ADD COLUMN mail_log_id BIGINT");   // kuyruktaki e-postanın günlük satırı (2026-11-17)
        patch("ALTER TABLE alert_events ADD COLUMN forward_emails TEXT");  // alarm iletimiyle bildirilenler (2026-11-05)
        patch("ALTER TABLE alert_events ADD COLUMN ack_expires_at VARCHAR(30)");  // süreli onay (2026-11-19)
        patch("ALTER TABLE alert_events ADD COLUMN flap_brake VARCHAR(16)");          // titreşim freni (İ2 §14)
        patch("ALTER TABLE alert_events ADD COLUMN flap_healthy_since VARCHAR(30)");  // titreşim kapanış bekletmesi (İ2 §14)
        patch("ALTER TABLE maintenance_windows ADD COLUMN verify_at_end BOOLEAN");    // bakım sonu doğrulaması (İ2 §10)
        patch("ALTER TABLE sql_query_history ADD COLUMN cancelled BOOLEAN"); // SQL Playground "Durdur" (2026-11-13)
        // Sertifika alarmında gerçek son geçerlilik anı (kapalı alarm kartı artık hesaplamaz, okur).
        patch("ALTER TABLE alert_events ADD COLUMN not_after TEXT");
        patch("ALTER TABLE alert_events ADD COLUMN group_name TEXT");
        patch("ALTER TABLE notification_logs ADD COLUMN message TEXT");
        patch("ALTER TABLE certificate_inventory ADD COLUMN team_id INTEGER");
        patch("ALTER TABLE certificate_inventory ADD COLUMN use_proxy BOOLEAN DEFAULT false");
        patch("ALTER TABLE certificate_inventory ADD COLUMN timeout_seconds INTEGER");
        patch("ALTER TABLE certificate_inventory ADD COLUMN tls_mode TEXT");
        patch("ALTER TABLE certificate_inventory ADD COLUMN check_interval_hours INTEGER");   // 2026-09-12 alan başına sıklık
        // Alan adı (registrar) süre bitişi — Alan Adı Tanılama aracı eşleşen envanter satırlarına yazar (TLS sertifika bitişinden ayrı).
        patch("ALTER TABLE certificate_inventory ADD COLUMN domain_expiry TEXT");
        patch("ALTER TABLE certificate_inventory ADD COLUMN domain_registrar TEXT");
        patch("ALTER TABLE certificate_inventory ADD COLUMN domain_expiry_checked_at TEXT");
        // Platform (2026-09-22): IIS/OpenShift/Kubernetes/Linux/… + serbest ayrıntı; ddl-auto da ekler, açık patch proje geleneği
        patch("ALTER TABLE certificate_inventory ADD COLUMN platform VARCHAR(20)");
        patch("ALTER TABLE certificate_inventory ADD COLUMN platform_detail VARCHAR(160)");
        patch("ALTER TABLE certificate_inventory ADD COLUMN data_sensitivity VARCHAR(16)");   // kuantum paket G3 (2026-12-12)
        // Elle yüklenen sertifika takibi (2026-10-06): kaynak kolonu (NULL = ağ kaydı, bugünkü davranış; 'MANUAL' = dosyadan)
        // + sürüm tablosunun indeksleri. Tablo ddl-auto ile kurulur; indeksler açık ve idempotent. Kayıt başına TEK geçerli
        // sürüm kısmi tekil indeksle korunur (yenileme eski satırı önce düşürür, sonra yenisini ekler).
        patch("ALTER TABLE certificate_inventory ADD COLUMN cert_source VARCHAR(16)");
        // Sertifika yenileme planı TABANI (2026-11-26, H paketi sertifika B5): plan anındaki sertifikanın parmak izi + bitişi —
        // "tamamlandı" = bundan farklı ve daha uzun geçerli sertifika görüldü. NULL = eski plan (eski kural).
        patch("ALTER TABLE certificate_inventory ADD COLUMN renewal_planned_fingerprint VARCHAR(128)");
        patch("ALTER TABLE certificate_inventory ADD COLUMN renewal_planned_not_after VARCHAR(40)");
        // Planın bu sürümle yazıldığı an (bağımsız inceleme): doluysa tabansız plan eski kuralla KAPANMAZ (taban benimsenir).
        patch("ALTER TABLE certificate_inventory ADD COLUMN renewal_planned_recorded_at VARCHAR(30)");
        patch("CREATE INDEX IF NOT EXISTS idx_mcv_inventory_current ON manual_certificate_versions(inventory_id, is_current)");
        patch("CREATE INDEX IF NOT EXISTS idx_mcv_fingerprint ON manual_certificate_versions(fingerprint)");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_mcv_inventory_version ON manual_certificate_versions(inventory_id, version)");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_mcv_one_current ON manual_certificate_versions(inventory_id) WHERE is_current = true");
        patch("ALTER TABLE latest_checks ADD COLUMN via TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN tls_mode_used TEXT");

        // Sertifika sağlık kontrol listesi (v20.29): anlaşılan protokol/cipher artık KALICI —
        // checker bunları üretiyordu ama saklanmıyordu, süpürme verisinden sağlık okunamıyordu.
        patch("ALTER TABLE latest_checks ADD COLUMN tls_version TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN cipher_suite TEXT");
        patch("ALTER TABLE certificate_checks ADD COLUMN tls_version TEXT");
        patch("ALTER TABLE certificate_checks ADD COLUMN cipher_suite TEXT");
        // Kuantum sonrası hibrit anahtar değişimi sondası (X25519MLKEM768): SUPPORTED / NOT_SUPPORTED / UNKNOWN.
        patch("ALTER TABLE latest_checks ADD COLUMN pq_key_exchange VARCHAR(16)");
        patch("ALTER TABLE certificate_checks ADD COLUMN pq_key_exchange VARCHAR(16)");
        // Chrome 15 Mart 2027 P-256 CA kuralı (AFFECTED / OK / UNKNOWN) + etkilenen CA adları.
        patch("ALTER TABLE latest_checks ADD COLUMN chrome_p256_ca VARCHAR(16)");
        patch("ALTER TABLE latest_checks ADD COLUMN chrome_p256_ca_subjects TEXT");
        patch("ALTER TABLE certificate_checks ADD COLUMN chrome_p256_ca VARCHAR(16)");
        patch("ALTER TABLE certificate_checks ADD COLUMN chrome_p256_ca_subjects TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN chrome_p256_ca_link VARCHAR(16)");
        patch("ALTER TABLE certificate_checks ADD COLUMN chrome_p256_ca_link VARCHAR(16)");
        patch("ALTER TABLE latest_checks ADD COLUMN tls13_supported BOOLEAN");
        patch("ALTER TABLE certificate_checks ADD COLUMN tls13_supported BOOLEAN");
        patch("ALTER TABLE latest_checks ADD COLUMN pq_kex_group VARCHAR(32)");
        patch("ALTER TABLE certificate_checks ADD COLUMN pq_kex_group VARCHAR(32)");
        // Kuantum geçişi paket F4 (2026-12-12): büyük ClientHello uyumu + STARTTLS lehçesi
        patch("ALTER TABLE latest_checks ADD COLUMN pq_hello_compat VARCHAR(16)");
        patch("ALTER TABLE certificate_checks ADD COLUMN pq_hello_compat VARCHAR(16)");
        patch("ALTER TABLE latest_checks ADD COLUMN pq_starttls VARCHAR(8)");
        patch("ALTER TABLE certificate_checks ADD COLUMN pq_starttls VARCHAR(8)");
        // Kuantum geçişi paket K-A (2026-12-24): derin PQ ölçümü — grup matrisi, düğümler, ölçüm zamanı (yalnız son durum).
        patch("ALTER TABLE latest_checks ADD COLUMN pq_groups VARCHAR(500)");
        patch("ALTER TABLE latest_checks ADD COLUMN pq_nodes TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN pq_deep_at VARCHAR(30)");
        patch("ALTER TABLE latest_checks ADD COLUMN pq_deep_claim_at VARCHAR(30)");
        // Kuantum geçişi paket K-B (2026-12-24): tedarikçi girdisinin ölçüm türü (ssh / mail / tls; NULL = port kuralı)
        patch("ALTER TABLE pqc_watch_hosts ADD COLUMN scan_kind VARCHAR(8)");
        // Uygulama katmanı satırları (istemli koşar, sonucu tarihiyle saklanır).
        patch("ALTER TABLE latest_checks ADD COLUMN mixed_content_status TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN mixed_content_at TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN hsts_status TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN hsts_at TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN hsts_note TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN mixed_content_note TEXT");
        // D1: tablo adı yanlıştı (page_speed_checks — fazladan alt çizgi); patch() istisnayı yuttuğu
        // için 6 satır SESSİZ no-op idi. Entity tablosu pagespeed_checks; ddl-auto maskeliyordu
        // ama güvenlik ağı kırıktı. PatchTableNamesTest tekrarını engelliyor.
        patch("ALTER TABLE pagespeed_checks ADD COLUMN dns_ms INTEGER");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN connect_ms INTEGER");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN tls_ms INTEGER");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN server_ms INTEGER");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN skipped_lazy INTEGER");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN breach_detail TEXT");
        // Otomatik parmak izi pini (TOFU) — sertifikanın sessizce değişmesini görünür kılar.
        patch("ALTER TABLE latest_checks ADD COLUMN pinned_fingerprint TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN pinned_at TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN previous_fingerprint TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN fingerprint_changed_at TEXT");
        // Planlı yenileme onayı (2026-09-11): kim, ne zaman, hangi parmak izini onayladı.
        patch("ALTER TABLE latest_checks ADD COLUMN fingerprint_ack_at TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN fingerprint_ack_by TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN fingerprint_ack_fingerprint TEXT");
        patch("ALTER TABLE app_users ADD COLUMN role_locked BOOLEAN DEFAULT false");
        patch("ALTER TABLE app_users ADD COLUMN org_role_locked BOOLEAN DEFAULT false");
        patch("ALTER TABLE app_users ADD COLUMN team_locked BOOLEAN DEFAULT false");   // takım kilidi (2026-09-18)
        // Giriş damgaları — kullanıcının kendi güvenlik özeti ("önceki girişiniz / son başarısız
        // deneme") + admin listesi. Mevcut satırlarda NULL/0 kalır; ilk girişte dolar.
        patch("ALTER TABLE app_users ADD COLUMN last_login_at VARCHAR(30)");
        patch("ALTER TABLE app_users ADD COLUMN last_login_ip VARCHAR(64)");
        patch("ALTER TABLE app_users ADD COLUMN last_login_method VARCHAR(16)");
        patch("ALTER TABLE app_users ADD COLUMN prev_login_at VARCHAR(30)");
        patch("ALTER TABLE app_users ADD COLUMN prev_login_ip VARCHAR(64)");
        patch("ALTER TABLE app_users ADD COLUMN prev_login_method VARCHAR(16)");
        patch("ALTER TABLE app_users ADD COLUMN last_failed_login_at VARCHAR(30)");
        patch("ALTER TABLE app_users ADD COLUMN last_failed_login_ip VARCHAR(64)");
        patch("ALTER TABLE app_users ADD COLUMN last_failed_login_reason VARCHAR(40)");
        patch("ALTER TABLE app_users ADD COLUMN failed_since_login INTEGER DEFAULT 0");
        patch("ALTER TABLE app_users ADD COLUMN failed_before_login INTEGER DEFAULT 0");
        patch("ALTER TABLE app_users ADD COLUMN tour_state TEXT");   // 2026-09-13 ürün turu durumu (JSON)
        // H paketi B4 (2026-11-26): son başarılı AD doğrulaması (ISO UTC) — AD ulaşılamazken beni-hatırla / kodla giriş
        // yalnız son 24 saatte doğrulanmış LDAP hesabına izin verir. Yalnız hedefli native UPDATE yazar; NULL = hiç.
        patch("ALTER TABLE app_users ADD COLUMN ad_verified_at VARCHAR(30)");
        // DEFAULT yalnız YENİ satırlara uygulanır; mevcut satırlar NULL kalır ve `COALESCE`suz
        // bir artış NULL'a düşerdi. Sayaçları bir kez sıfırla (idempotent).
        patch("UPDATE app_users SET failed_since_login = 0 WHERE failed_since_login IS NULL");
        patch("UPDATE app_users SET failed_before_login = 0 WHERE failed_before_login IS NULL");
        // Sentetik koşumun kurumsal çıkış vekilini kullanıp kullanmayacağı (AUTO/ON/OFF) ve
        // koşumun gerçekten vekilden geçip geçmediği. Mevcut satırlarda NULL = AUTO.
        patch("ALTER TABLE scripted_monitors ADD COLUMN use_proxy VARCHAR(10)");
        // İzleme başına kurumsal vekil kipi (2026-09-21): HTTP/Keyword/Sayfa NULL = AUTO (envanterle aynı), Sayfa Hızı NULL = OFF
        // (doğrudan). ddl-auto da ekler; açık patch proje geleneği (idempotent, kolon varsa noop).
        patch("ALTER TABLE http_monitors ADD COLUMN use_proxy VARCHAR(10)");
        // HTTP gelişmiş istek (2026-10-01, onaylı öneri 9): hepsi NULL'a izin verir, varsayılan KAPALI — mevcut satırlarda
        // istek ve karar değişmez. ddl-auto da ekler; açık patch proje geleneği (idempotent, kolon varsa noop).
        patch("ALTER TABLE http_monitors ADD COLUMN request_body TEXT");
        patch("ALTER TABLE http_monitors ADD COLUMN request_content_type VARCHAR(100)");
        patch("ALTER TABLE http_monitors ADD COLUMN custom_headers_enc TEXT");
        patch("ALTER TABLE http_monitors ADD COLUMN basic_auth_user VARCHAR(255)");
        patch("ALTER TABLE http_monitors ADD COLUMN basic_auth_pass_enc TEXT");
        patch("ALTER TABLE http_monitors ADD COLUMN slow_response_enabled BOOLEAN DEFAULT false");
        patch("ALTER TABLE http_monitors ADD COLUMN slow_threshold_ms INTEGER DEFAULT 3000");
        patch("ALTER TABLE http_monitors ADD COLUMN json_path VARCHAR(300)");
        patch("ALTER TABLE http_monitors ADD COLUMN json_expected VARCHAR(500)");
        // İ3 §15 (2026-12-03): API doğrulama kuralları (boş = eski tek JSON alanı; eski pod sütunları yok sayar)
        patch("ALTER TABLE http_monitors ADD COLUMN rules_json TEXT");
        patch("ALTER TABLE http_monitors ADD COLUMN rule_logic VARCHAR(3)");
        patch("ALTER TABLE keyword_monitors ADD COLUMN use_proxy VARCHAR(10)");
        // Keyword özel başlıkları ŞİFRELİ kolona taşınıyor (kardeşi pagespeed_monitors ile
        // aynı desen). Düz kolon göç kaynağı olarak DURUYOR; KeywordHeaderSecrets açılışta
        // bir kez şifreleyip onu NULL'lar.
        patch("ALTER TABLE keyword_monitors ADD COLUMN custom_headers_enc TEXT");
        patch("ALTER TABLE page_monitors ADD COLUMN use_proxy VARCHAR(10)");
        // Kaynak analizi bütçesi (2026-11, F1) — PageMonitor.resourceBudgetJson (NULL = bütçe yok). Varsayılansız nullable
        // kolon: PostgreSQL'de anlık.
        patch("ALTER TABLE page_monitors ADD COLUMN resource_budget_json TEXT");
        // E5 (2026-11-12): alarm için en az kırık kaynak eşiği (NULL/1 = bugünkü davranış). Varsayılanlı:
        patch("ALTER TABLE page_monitors ADD COLUMN min_broken_resources INTEGER DEFAULT 1");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN use_proxy VARCHAR(10)");
        patch("ALTER TABLE scripted_checks ADD COLUMN via_proxy BOOLEAN");
        // İsteğin faz kırılımı: k6 bunları hep üretiyordu, okunmuyordu — "request timeout"un
        // DNS mi TCP mi TLS mi TTFB mi olduğu kayıttan cevaplanamıyordu. NULL = o faza girilmedi.
        patch("ALTER TABLE scripted_checks ADD COLUMN req_blocked_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN req_connecting_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN req_tls_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN req_sending_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN req_waiting_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN req_receiving_ms BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN data_sent BIGINT");
        patch("ALTER TABLE scripted_checks ADD COLUMN data_received BIGINT");
        // Koşumun HANGİ script sürümüyle yapıldığı — sürüm↔arıza korelasyonu bu alan olmadan
        // kurulamıyordu (Sürümler sekmesi ile Kontrol Geçmişi ayrı ayrı bakılıyordu).
        patch("ALTER TABLE scripted_checks ADD COLUMN script_version VARCHAR(20)");
        // k6 sürüm geçişi (2026-10-29): koşumu yapan ikilinin sürümü — geçiş öncesi / sonrası karşılaştırma için.
        patch("ALTER TABLE scripted_checks ADD COLUMN k6_version VARCHAR(20)");
        // Aktivite ayrıntı bağlantıları (2026-11-05, aktivite zenginleştirmesi A–C): kontrol satırı, HTTP kodu, neden kodu +
        // maskeli ayrıntı, alarm / fırtına, değişiklik sırası, istek kimliği. Hepsi nullable; eski satırlar null kalır.
        patch("ALTER TABLE activity_log ADD COLUMN check_id BIGINT");
        patch("ALTER TABLE activity_log ADD COLUMN http_status INTEGER");
        patch("ALTER TABLE activity_log ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE activity_log ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE activity_log ADD COLUMN alert_event_id BIGINT");
        patch("ALTER TABLE activity_log ADD COLUMN storm_id BIGINT");
        patch("ALTER TABLE activity_log ADD COLUMN change_seq INTEGER");
        patch("ALTER TABLE activity_log ADD COLUMN request_id VARCHAR(64)");
        // Elle kontrol işareti (2026-09-29, elle kontrol alarm/fırtına/anomali tetiklemez): NULL = zamanlanmış (eski
        // satırlar). DNS tarafında değişiklik tabanı, sentetikte anomali serisi YALNIZ zamanlanmış kayıtlardan okunur.
        patch("ALTER TABLE scripted_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE dns_records ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE domain_checks ADD COLUMN manual BOOLEAN");   // DOMAINMON_CHANGED tabanı yalnız zamanlanmış satırlardan
        // Script'in güncel sürüm etiketi; geçmiş ayrı tabloda (scripted_script_versions, entity'den doğar).
        patch("ALTER TABLE scripted_monitors ADD COLUMN script_version VARCHAR(20)");
        // SCRIPTED_SLOW (opt-in yavaş koşum alarmı) — port/keyword'deki alan adlarıyla aynı.
        patch("ALTER TABLE scripted_monitors ADD COLUMN slow_response_enabled BOOLEAN DEFAULT FALSE");
        patch("ALTER TABLE scripted_monitors ADD COLUMN slow_threshold_ms INTEGER");
        // Anomali guard'ı (L3): izleme SİSTEM tarafından kapatıldıysa sebebi burada durur ve
        // ekranda kalıcı uyarı olarak görünür. Kullanıcının kendi kapattığı izlemeden ayırır.
        patch("ALTER TABLE scripted_monitors ADD COLUMN disabled_reason TEXT");
        patch("ALTER TABLE scripted_monitors ADD COLUMN disabled_at VARCHAR(40)");
        // Şablon kütüphanesi ağaç görünümünün dalı — sabit anahtar kümesi (ScriptedTemplateCategories).
        patch("ALTER TABLE scripted_templates ADD COLUMN category VARCHAR(40)");
        patch("CREATE INDEX IF NOT EXISTS idx_stpl_category ON scripted_templates(category)");

        // ── İzleme değişiklik geçmişi (ürün-görünür; audit_log AYRI ve dokunulmadan kalır) ──
        patch("""
              CREATE TABLE IF NOT EXISTS monitor_change_log(
                id BIGSERIAL PRIMARY KEY,
                resource_kind VARCHAR(20) NOT NULL,
                resource_id BIGINT NOT NULL,
                resource_name VARCHAR(255),
                seq INTEGER NOT NULL,
                event_type VARCHAR(30) NOT NULL,
                team_id BIGINT,
                actor VARCHAR(100),
                actor_id BIGINT,
                actor_name VARCHAR(255),
                ip_address VARCHAR(50),
                user_agent TEXT,
                changes TEXT,
                snapshot TEXT,
                note TEXT,
                created_at VARCHAR(30) NOT NULL)""");
        patch("CREATE INDEX IF NOT EXISTS idx_mchg_resource ON monitor_change_log(resource_kind, resource_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_mchg_team ON monitor_change_log(team_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_mchg_created ON monitor_change_log(created_at)");

        // Kimlik kolonları: "kim oluşturdu" sorusu geçmiş tablosuna bakmadan da cevaplanabilsin
        // (kart künyesi bunu okur). Geçmişten BAĞIMSIZ tutulur — biri silinse diğeri ayakta kalır.
        for (String tbl : new String[] {
                "port_monitors", "dns_monitors", "keyword_monitors", "http_monitors",
                "page_monitors", "scripted_monitors", "domain_monitors", "ping_monitors",
                "certificate_inventory" }) {
            patch("ALTER TABLE " + tbl + " ADD COLUMN created_by VARCHAR(100)");
            patch("ALTER TABLE " + tbl + " ADD COLUMN created_by_name VARCHAR(255)");
            patch("ALTER TABLE " + tbl + " ADD COLUMN created_ip VARCHAR(50)");
            patch("ALTER TABLE " + tbl + " ADD COLUMN updated_by VARCHAR(100)");
            patch("ALTER TABLE " + tbl + " ADD COLUMN updated_by_name VARCHAR(255)");
        }
        // Taslak kullanıcı+monitör başına TEK satır. monitor_id yerine metin anahtar kullanılıyor:
        // PostgreSQL unique index'te NULL'ları birbirinden farklı sayar, "yeni monitör" taslakları çoğalırdı.
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_scripted_draft_owner_key ON scripted_drafts(owner, monitor_key)");
        // ── Şablon kütüphanesi (Genel / Takım) ──────────────────────────────────────────────
        // Tablolar ddl-auto=update ile de doğar; bu patch'ler ESKİ kurulumların yükseltmesi için
        // (CLAUDE.md kuralı). team_id NULL = GENEL şablon; builtin_key benzersiz, çünkü seeder'ın
        // idempotensi ve eski `tpl:<id>` çözümü ona dayanıyor (PostgreSQL NULL'ları çakıştırmaz).
        patch("""
            CREATE TABLE IF NOT EXISTS scripted_templates (
              id BIGSERIAL PRIMARY KEY,
              name TEXT NOT NULL, name_en TEXT,
              description TEXT, description_en TEXT,
              when_to_use TEXT, when_to_use_en TEXT,
              script TEXT NOT NULL, env_json TEXT, tags TEXT,
              team_id BIGINT, source_team_name TEXT,
              promoted_at TEXT, promoted_by TEXT,
              builtin_key VARCHAR(64), builtin_seed_version INTEGER,
              active BOOLEAN NOT NULL DEFAULT TRUE,
              deleted_at TEXT, deleted_by TEXT,
              current_version VARCHAR(20),
              created_at TEXT NOT NULL, created_by TEXT NOT NULL, created_by_name TEXT,
              updated_at TEXT, updated_by TEXT, updated_by_name TEXT)""");
        patch("CREATE INDEX IF NOT EXISTS idx_stpl_team_active ON scripted_templates(team_id, active)");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_stpl_builtin_key ON scripted_templates(builtin_key)");
        patch("CREATE INDEX IF NOT EXISTS idx_stpl_name ON scripted_templates(name)");
        // Sürüm geçmişi: append-only, tam snapshot. team_id o ANDAKİ kapsamı taşır ki
        // PROMOTE/DEMOTE satırı join'siz okunabilsin.
        patch("""
            CREATE TABLE IF NOT EXISTS scripted_template_versions (
              id BIGSERIAL PRIMARY KEY,
              template_id BIGINT NOT NULL,
              sequence_no INTEGER NOT NULL,
              version VARCHAR(20) NOT NULL,
              event_type VARCHAR(16) NOT NULL,
              script TEXT, env_json TEXT, team_id BIGINT, note TEXT,
              created_at TEXT NOT NULL, created_by TEXT NOT NULL, created_by_name TEXT)""");
        patch("CREATE INDEX IF NOT EXISTS idx_stv_template_seq ON scripted_template_versions(template_id, sequence_no)");
        patch("CREATE INDEX IF NOT EXISTS idx_stv_created ON scripted_template_versions(created_at)");
        // Takım başına haftalık e-posta anahtarları (Cuma hatırlatması + Pazartesi erişilebilirlik raporu).
        // YENİ takım kapalı doğar (entity başlatıcısı false), ama MEVCUT takımlar TRUE'ya çekilir: kolon
        // eklendiğinde satırlar NULL kalır ve NULL'ı "kapalı" saymak bugün e-posta alan tüm takımları
        // yayınla birlikte sessizce susturur. Bu iki UPDATE yalnız NULL'a dokunur; kullanıcı anahtarı
        // kapattığında değer FALSE olur (NULL değil), o yüzden her açılışta koşması güvenlidir.
        patch("ALTER TABLE teams ADD COLUMN weekly_reminder_enabled BOOLEAN");
        patch("ALTER TABLE teams ADD COLUMN weekly_availability_enabled BOOLEAN");
        patch("UPDATE teams SET weekly_reminder_enabled = TRUE WHERE weekly_reminder_enabled IS NULL");
        patch("UPDATE teams SET weekly_availability_enabled = TRUE WHERE weekly_availability_enabled IS NULL");
        // Haftalık raporlar — tablolar ddl-auto=update ile oluşur; unique index güvenlik ağı
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_weekly_report_team_week ON weekly_reports(team_id, report_year, week_no)");
        // Eş zamanlı düzenleme: sürüm sayacı + yumuşak düzenleme kilidi alanları
        patch("ALTER TABLE weekly_reports ADD COLUMN version INTEGER DEFAULT 0");
        patch("ALTER TABLE weekly_reports ADD COLUMN editing_by TEXT");
        patch("ALTER TABLE weekly_reports ADD COLUMN editing_user_id BIGINT");
        patch("ALTER TABLE weekly_reports ADD COLUMN editing_heartbeat TEXT");
        patch("ALTER TABLE weekly_reports ADD COLUMN score INTEGER");   // 2026-09-13 gönderim anı skoru (liste sütunu)
        patch("ALTER TABLE weekly_reports ADD COLUMN kpi_snapshot TEXT");   // 2026-11-26 P16 gönderim anı gösterge görüntüsü
        patch("ALTER TABLE weekly_reports ADD COLUMN superseded_approval_token VARCHAR(64)");   // 2026-11-26 D4 eski bağlantı nötr sayfa
        patch("ALTER TABLE teams ADD COLUMN weekly_channels TEXT");   // 2026-09-13 takım kanal şablonu (JSON dizi)
        // 2026-09-16 modül görünürlüğü: VARSAYILAN KAPALI. Kolon dolu tabloya eklenirken NULL doğar;
        // NULL = kapalı sayılır (Boolean.TRUE.equals), ayrıca mevcut satırlar açıkça false'a çekilir.
        patch("ALTER TABLE teams ADD COLUMN weekly_reports_enabled BOOLEAN DEFAULT FALSE");
        patch("UPDATE teams SET weekly_reports_enabled = FALSE WHERE weekly_reports_enabled IS NULL");
        // Görsel takım izolasyonu — açık team_id + mevcut satırlar için backfill
        patch("ALTER TABLE weekly_report_images ADD COLUMN team_id BIGINT");
        patch("UPDATE weekly_report_images i SET team_id = "
                + "(SELECT r.team_id FROM weekly_reports r WHERE r.id = i.report_id) "
                + "WHERE i.team_id IS NULL");
        patch("ALTER TABLE escalation_contacts ADD COLUMN team_id INTEGER");
        // Zamana bağlı eskalasyon adımı (2026-10-01, opt-in): NULL/0 = bugünkü davranış (anlık bildirim); 1–1440 dk =
        // kişi yalnız alarm o kadar onaysız kalırsa EscalationStepService'ten BİR adım alır. Varsayılan YOK (NULL).
        patch("ALTER TABLE escalation_contacts ADD COLUMN delay_minutes INTEGER");
        // DATA-3 (2026-10-22): Teams Workflows webhook adresi 255 karakteri aşar (~290) — kolon TEXT'e genişler (küçük tablo;
        // SchemaDdlGuard zaten TEXT ise atlar).
        patch("ALTER TABLE escalation_contacts ALTER COLUMN webhook_url TYPE TEXT");
        // H paketi B1 (2026-11-26): kişi neden pasif — 'USER_DELETED' = bağlı kullanıcı silindi (UserService.deleteUser,
        // hedefli koşullu UPDATE). NULL = bilinmiyor / elle; eski satırlar NULL kalır.
        patch("ALTER TABLE escalation_contacts ADD COLUMN deactivated_reason VARCHAR(40)");
        // Adım kararları + tekilleştirme kilidi — UNIQUE(alarm, kişi, seviye); ddl-auto aynı tabloyu entity'den de kurar.
        patch("""
            CREATE TABLE IF NOT EXISTS alert_escalation_steps (
                id BIGSERIAL PRIMARY KEY,
                alert_event_id BIGINT NOT NULL,
                contact_id BIGINT NOT NULL,
                alert_level VARCHAR(16) NOT NULL,
                delay_minutes INTEGER,
                team_id BIGINT,
                outcome VARCHAR(16) NOT NULL,
                reason VARCHAR(300),
                sent_at VARCHAR(30) NOT NULL,
                CONSTRAINT ux_aes_event_contact_level UNIQUE (alert_event_id, contact_id, alert_level)
            )
            """);
        // Saklama süpürmesi sent_at aralığıyla siler; alarm başına okuma UNIQUE indeksin öndeki alert_event_id'sini kullanır.
        patch("CREATE INDEX IF NOT EXISTS idx_aes_sent_at ON alert_escalation_steps(sent_at)");
        // Sessiz saatler (2026-10-01, onaylı öneri 15, opt-in): takım ve kişi (push) penceresi. Hepsi NULL doğar = pencere
        // YOK = bildirim zamanı bugünküyle aynı. Varsayılan değer bilinçli olarak verilmez.
        patch("ALTER TABLE teams ADD COLUMN quiet_start VARCHAR(5)");
        patch("ALTER TABLE teams ADD COLUMN quiet_end VARCHAR(5)");
        patch("ALTER TABLE teams ADD COLUMN quiet_days VARCHAR(30)");
        patch("ALTER TABLE teams ADD COLUMN quiet_min_level VARCHAR(16)");
        patch("ALTER TABLE app_users ADD COLUMN push_quiet_start VARCHAR(5)");
        patch("ALTER TABLE app_users ADD COLUMN push_quiet_end VARCHAR(5)");
        patch("ALTER TABLE app_users ADD COLUMN push_quiet_days VARCHAR(30)");
        patch("ALTER TABLE app_users ADD COLUMN push_quiet_min_level VARCHAR(16)");
        // Kişisel bildirim tercihleri + push dili (2026-10-04, onaylı öneri 4/5) — hepsi NULL doğar = tercih YOK = bugünkü
        // davranış (seviye/aile süzgeci yok, susturma yok, push Türkçe). Varsayılan değer bilinçli olarak verilmez.
        patch("ALTER TABLE app_users ADD COLUMN push_min_level VARCHAR(16)");
        patch("ALTER TABLE app_users ADD COLUMN push_families VARCHAR(200)");
        patch("ALTER TABLE app_users ADD COLUMN push_snooze_until VARCHAR(20)");
        patch("ALTER TABLE app_users ADD COLUMN push_snooze_critical BOOLEAN");
        patch("ALTER TABLE app_users ADD COLUMN push_lang VARCHAR(5)");
        // Saat tavanı özeti (2026-10-04, onaylı öneri 2): özetlenen RATE_LIMITED satırının özet bağı + satırın dili.
        patch("ALTER TABLE user_push_deliveries ADD COLUMN overflow_summary_id BIGINT");
        patch("ALTER TABLE user_push_deliveries ADD COLUMN push_lang VARCHAR(5)");
        patch("CREATE INDEX IF NOT EXISTS idx_push_overflow ON user_push_deliveries(overflow_summary_id)");
        // Aynı kişi kuralı (2026-10-21, PushSamePersonGuard): SKIPPED_SAME_PERSON(_EXCLUDED) satırında kararın verildiği hesap.
        patch("ALTER TABLE user_push_deliveries ADD COLUMN same_person_username VARCHAR(100)");
        // Tetik kolonu 20 → 40 (2026-10-04): "DOMAIN_EXPIRY_REMINDER" (22) PostgreSQL'de "value too long" ile satırı düşürüyor,
        // writeTeamRows istisnayı yuttuğu için alan adı hatırlatma push'u İZSİZ kayboluyordu. Genişletme veri kaybı yapmaz.
        patch("ALTER TABLE user_push_deliveries ALTER COLUMN push_trigger TYPE VARCHAR(40)");
        // Ertelenen alarmlar + özet tekilleştirme kilidi — UNIQUE(alarm, takım, pencere): özet her (takım, pencere, alarm)
        // için en fazla BİR kez gider (pod/yeniden başlatma fark etmez). ddl-auto aynı tabloyu entity'den de kurar.
        patch("""
            CREATE TABLE IF NOT EXISTS quiet_digest_items (
                id BIGSERIAL PRIMARY KEY,
                alert_event_id BIGINT NOT NULL,
                team_id BIGINT NOT NULL,
                window_key VARCHAR(20) NOT NULL,
                window_end VARCHAR(30) NOT NULL,
                alert_level VARCHAR(16),
                first_trigger VARCHAR(30),
                opening_deferred BOOLEAN,
                deferred_at VARCHAR(30) NOT NULL,
                superseded_at VARCHAR(30),
                digest_sent_at VARCHAR(30),
                digest_status VARCHAR(300),
                CONSTRAINT ux_qdi_event_team_window UNIQUE (alert_event_id, team_id, window_key)
            )
            """);
        // Dakikalık işin "vakti gelmiş bekleyen" sorgusu + saklama süpürmesinin deferred_at aralığı.
        patch("CREATE INDEX IF NOT EXISTS idx_qdi_pending ON quiet_digest_items(digest_sent_at, window_end)");
        patch("CREATE INDEX IF NOT EXISTS idx_qdi_deferred_at ON quiet_digest_items(deferred_at)");
        // LDAP users carry no app password → password_hash must allow NULL on existing tables.
        patch("ALTER TABLE app_users ALTER COLUMN password_hash DROP NOT NULL");
        // Username'leri tek-bicim BUYUK harfe cek (case tutarsizligi -> ayni kullanici tek kimlik; aktif-oturum
        // sayimi/audit dogru). DB UPPER, idempotent (yalniz farkli satirlar). remember_me_tokens da hizalanir.
        patch("UPDATE app_users SET username = UPPER(username) WHERE username <> UPPER(username)");
        patch("UPDATE remember_me_tokens SET username = UPPER(username) WHERE username <> UPPER(username)");
        // Cihaz Geçmişi ekranı — remember-me token'ına cihaz meta'sı. HEPSİ NULLABLE:
        // dolu tabloya NOT NULL kolon eklemek Postgres'te reddedilir, Hibernate yutar, kolon
        // HİÇ oluşmaz ve o tabloya giden her sorgu 500 verir (projede yaşandı).
        patch("ALTER TABLE remember_me_tokens ADD COLUMN created_at TEXT");
        patch("ALTER TABLE remember_me_tokens ADD COLUMN last_used_at TEXT");
        patch("ALTER TABLE remember_me_tokens ADD COLUMN ip_address VARCHAR(64)");
        patch("ALTER TABLE remember_me_tokens ADD COLUMN ua_summary VARCHAR(128)");
        patch("ALTER TABLE remember_me_tokens ADD COLUMN ip_city VARCHAR(128)");
        patch("ALTER TABLE remember_me_tokens ADD COLUMN ip_country VARCHAR(64)");
        // Cihaz listesi username'e göre okunur; tabloda satır az ama sorgu her panel açılışında.
        patch("CREATE INDEX IF NOT EXISTS idx_rmt_username ON remember_me_tokens(username)");
        // ── Takım Bildirim Grupları ──────────────────────────────────────────────
        // Alarm e-postaları bugüne dek TEK adrese (Team.email) gidiyordu; grup o adresin
        // yerine geçen adlandırılmış alıcı listesidir. Kolonların HEPSİ NULLABLE: null =
        // "zincirin kalanı" (takım varsayılanı → Team.email), yani MEVCUT DAVRANIŞ.
        // Ayrıca dolu tabloya NOT NULL eklemek Postgres'te reddedilir, Hibernate yutar ve
        // kolon HİÇ oluşmaz (projede yaşanmış tuzak).
        for (String t : new String[]{
                "dns_monitors", "domain_monitors", "http_monitors", "keyword_monitors",
                "page_monitors", "pagespeed_monitors", "ping_monitors", "port_monitors",
                "scripted_monitors", "certificate_inventory", "alert_events" }) {
            patch("ALTER TABLE " + t + " ADD COLUMN notification_group_id BIGINT");
        }
        patch("CREATE INDEX IF NOT EXISTS idx_ng_team ON notification_groups(team_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_ng_team_default ON notification_groups(team_id, is_default)");
        // İ3 §9 (2026-12-03): bildirim grubunun Teams / Slack kanalı — şifreli adres, tür, yalnız ana makine adı (ekran)
        patch("ALTER TABLE notification_groups ADD COLUMN webhook_url_enc TEXT");
        patch("ALTER TABLE notification_groups ADD COLUMN webhook_type VARCHAR(30)");
        patch("ALTER TABLE notification_groups ADD COLUMN webhook_host VARCHAR(255)");
        // ── 7/24 İzleme Ekibi (NOC, 2026-09-27) ──────────────────────────────────
        // On izleme tablosuna NULLABLE noc_notify / noc_group_ids (null = kapalı / varsayılan gruplar) + teslim izi
        // ve arama listesinin TEKİL indeksleri. Her ifade idempotent ve kendi try/catch'inde — bkz. NocSchemaPatches.
        if (nocSchemaPatches != null) {
            try {
                nocSchemaPatches.apply();
            } catch (Exception e) {
                log.warn("7/24 şema yamaları uygulanamadı (sonraki açılışta yeniden denenecek): {}", e.getMessage());
            }
        }
        // 7/24 teslim denemesi sayacı (2026-10-09, sonsuz döngü düzeltmesi): fırtına tik'i (30 sn) başarısız açılışı her
        // turda yeniden gönderiyordu; yeniden deneme bu sayaçla tavanlanır. NULLABLE (null = eski satır, bir deneme).
        patch("ALTER TABLE noc_deliveries ADD COLUMN attempts INTEGER");

        // Sorumlu Ekipler — sertifikayı kimin yenileyeceğini gösteren dört serbest metin alanı.
        // Yönlendirmeye GİRMEZ, yalnız uyarı e-postasında ve envanter detayında gösterilir.
        // Nullable: dolu tabloya NOT NULL eklemek Postgres'te reddedilir, Hibernate yutar ve
        // kolon HİÇ oluşmaz — sonra her sorgu 500 verir (projede yaşanmış tuzak).
        for (String c : new String[]{
                "svc_mgmt_contact", "app_dev_contact", "iis_admin_contact", "waf_admin_contact" }) {
            patch("ALTER TABLE certificate_inventory ADD COLUMN " + c + " VARCHAR(300)");
        }
        // Widen varchar(255) columns to TEXT — markdown editor / long descriptions can overflow
        patch("ALTER TABLE certificate_inventory ALTER COLUMN change_description TYPE TEXT");
        patch("ALTER TABLE certificate_inventory ALTER COLUMN description TYPE TEXT");
        patch("ALTER TABLE certificate_inventory ALTER COLUMN owner TYPE TEXT");
        patch("ALTER TABLE certificate_inventory ALTER COLUMN expected_subject TYPE TEXT");
        // Distributed scheduler lock table (HA: prevents duplicate runs across instances)
        patch("""
            CREATE TABLE IF NOT EXISTS scheduler_lock(
                name TEXT NOT NULL PRIMARY KEY,
                locked_by TEXT NOT NULL,
                locked_until TEXT NOT NULL
            )
            """);
        // Küme geneli izleme vadesi + süpürme turu kaydı (2026-10-09): "bu izleme/tur şimdi koşmalı mı" kararı pod
        // belleğinden DB'ye taşındı (koşullu UPDATE ile tek sahiplenen). Tanım tek kaynakta: ClusterScheduleService.DDL.
        patch(com.sitemonitor.service.schedule.ClusterScheduleService.DDL);
        // Port monitoring tables
        patch("CREATE TABLE IF NOT EXISTS port_monitors (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, protocol TEXT NOT NULL DEFAULT 'TCP', active INTEGER NOT NULL DEFAULT 1, interval_seconds INTEGER NOT NULL DEFAULT 60, timeout_ms INTEGER NOT NULL DEFAULT 5000, created_at TEXT, updated_at TEXT)");
        patch("CREATE TABLE IF NOT EXISTS port_checks (id INTEGER PRIMARY KEY AUTOINCREMENT, monitor_id INTEGER NOT NULL, open INTEGER NOT NULL DEFAULT 0, response_ms INTEGER, checked_at TEXT, error TEXT)");
        // ip_version (Port task, PortMonitor @Column nullable=false) — ddl-auto NOT NULL kolonu MEVCUT satırlara
        // ekleyemez ("contains null values") → kolon hiç oluşmaz, port sweep SELECT'i kırılır. DEFAULT 'auto' ile
        // idempotent güvenlik ağı (mevcut satırlar dolar; diğer eklenen kolonların deseni). Port task'te atlanmıştı.
        patch("ALTER TABLE port_monitors ADD COLUMN ip_version TEXT NOT NULL DEFAULT 'auto'");
        // DNS monitoring tables
        patch("CREATE TABLE IF NOT EXISTS dns_monitors (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, domain TEXT NOT NULL, record_type TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1, interval_seconds INTEGER NOT NULL DEFAULT 300, created_at TEXT, updated_at TEXT)");
        patch("CREATE TABLE IF NOT EXISTS dns_records (id INTEGER PRIMARY KEY AUTOINCREMENT, monitor_id INTEGER NOT NULL, record_type TEXT, value TEXT, changed INTEGER NOT NULL DEFAULT 0, previous_value TEXT, checked_at TEXT)");
        patch("ALTER TABLE dns_monitors ADD COLUMN slow_threshold_ms INTEGER");   // per-monitor DNS_SLOW eşiği; null=global (ddl-auto zaten ekler — güvenlik ağı)
        patch("ALTER TABLE dns_monitors ADD COLUMN dns_change_alert_enabled BOOLEAN"); // DNS_CHANGED alarmı aç/kapa; null=açık (ddl-auto zaten ekler — güvenlik ağı)
        patch("ALTER TABLE page_checks ADD COLUMN timeout_count INTEGER");             // TIMEOUT sayacı kırıktan ayrıldı 2026-08-04 (ddl-auto zaten ekler — güvenlik ağı)
        patch("ALTER TABLE domain_monitors ADD COLUMN check_timeout_ms INTEGER"); // per-monitor RDAP timeout (ms); null=global (ddl-auto zaten ekler — güvenlik ağı)
        // Domain Kaydı (registration) — RDAP/WHOIS'ten ek alanlar (ddl-auto eski DB'yi backfill etmez → güvenlik ağı).
        patch("ALTER TABLE domain_checks ADD COLUMN registrar_iana_id TEXT");
        patch("ALTER TABLE domain_checks ADD COLUMN dnssec TEXT");
        patch("ALTER TABLE domain_checks ADD COLUMN resolved_ips TEXT");
        patch("ALTER TABLE domain_checks ADD COLUMN hostnames TEXT");
        patch("ALTER TABLE domain_monitors ADD COLUMN transfer_lock_alert BOOLEAN DEFAULT true");
        patch("ALTER TABLE domain_monitors ADD COLUMN blacklist_enabled BOOLEAN DEFAULT false");
        patch("ALTER TABLE domain_monitors ADD COLUMN change_alert BOOLEAN DEFAULT true");
        patch("ALTER TABLE domain_checks ADD COLUMN transfer_lock VARCHAR(20)");
        patch("ALTER TABLE domain_checks ADD COLUMN blacklist_status VARCHAR(20)");
        patch("ALTER TABLE domain_checks ADD COLUMN blacklist_detail TEXT");
        patch("ALTER TABLE domain_checks ADD COLUMN change_detail TEXT");
        // Alan adı yenileme planı (2026-09-22, H) — envanterdeki renewal_planned_* eşi; ddl-auto da ekler, açık patch proje geleneği.
        patch("ALTER TABLE domain_monitors ADD COLUMN renewal_planned_at VARCHAR(10)");
        patch("ALTER TABLE domain_monitors ADD COLUMN renewal_planned_by VARCHAR(100)");
        patch("ALTER TABLE domain_monitors ADD COLUMN renewal_planned_by_name VARCHAR(255)");
        patch("ALTER TABLE domain_monitors ADD COLUMN renewal_planned_note VARCHAR(500)");
        patch("ALTER TABLE domain_monitors ADD COLUMN renewal_planned_expiry VARCHAR(40)");
        // Sorun bildirimleri genelleştirmesi (2026-08): login_issue_reports artık üç kaynağı taşır
        // (LOGIN | CLIENT_ERROR | USER_REPORT) + otomatik bağlam alanları. Eski satırlar LOGIN'e backfill edilir.
        patch("ALTER TABLE login_issue_reports ADD COLUMN source TEXT");
        patch("UPDATE login_issue_reports SET source = 'LOGIN' WHERE source IS NULL");
        patch("ALTER TABLE login_issue_reports ADD COLUMN category TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN app_version TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN screen_size TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN tab_key TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN auto_context_json TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN linked_reference TEXT");
        patch("CREATE INDEX IF NOT EXISTS idx_lir_source ON login_issue_reports(source)");
        // Sorun bildirimi konuşma dizisi (2026-09-26): bildiren ↔ yönetici yorumları + durum geçişleri.
        // Rapora üç damga: son hareket / bildirenin görebileceği son yönetici hareketi / bildirenin son açışı.
        // ddl-auto dolu tabloya NOT NULL kolon eklemez ([[ddl-auto sessiz kısıt tuzağı]]) → tablo AÇIK DDL ile,
        // kolonlar nullable. Idempotent: patch() tablo/kolon varsa atlar.
        patch("""
              CREATE TABLE IF NOT EXISTS issue_report_comments(
                id BIGSERIAL PRIMARY KEY,
                report_id BIGINT NOT NULL,
                kind VARCHAR(16) NOT NULL DEFAULT 'COMMENT',
                author_username VARCHAR(100) NOT NULL,
                author_role VARCHAR(20),
                internal BOOLEAN NOT NULL DEFAULT FALSE,
                by_reporter BOOLEAN NOT NULL DEFAULT FALSE,
                body TEXT NOT NULL,
                created_at VARCHAR(30) NOT NULL)""");
        patch("CREATE INDEX IF NOT EXISTS idx_irc_report ON issue_report_comments(report_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_irc_created ON issue_report_comments(created_at)");
        patch("ALTER TABLE login_issue_reports ADD COLUMN last_activity_at VARCHAR(30)");
        patch("ALTER TABLE login_issue_reports ADD COLUMN last_admin_activity_at VARCHAR(30)");
        patch("ALTER TABLE login_issue_reports ADD COLUMN reporter_seen_at VARCHAR(30)");
        // Sorun bildirimi "Ne yaşıyorsunuz?" çoklu etki seçimi (2026-09-28) — nullable; eski satırlar null kalır.
        patch("ALTER TABLE login_issue_reports ADD COLUMN impacts TEXT");
        patch("ALTER TABLE login_issue_reports ADD COLUMN impact_other TEXT");
        // MonitoringGroupService.typeOf'ta Page/Scripted eksikti → grupları type='' ile kaydolmuştu;
        // takım+ad eşleşmesiyle doğru türe backfill (idempotent; boş-tür satır kalmayana dek zararsız).
        patch("UPDATE monitoring_groups g SET type='scripted' WHERE (g.type='' OR g.type IS NULL) AND EXISTS "
                + "(SELECT 1 FROM scripted_monitors s WHERE s.group_name = g.name AND s.team_id = g.team_id)");
        patch("UPDATE monitoring_groups g SET type='page' WHERE (g.type='' OR g.type IS NULL) AND EXISTS "
                + "(SELECT 1 FROM page_monitors p WHERE p.group_name = g.name AND p.team_id = g.team_id)");

        // ── Performans index'leri (sıcak sorgu yolları) — idempotent, PG IF NOT EXISTS ──
        // Tablolar bu noktada Hibernate ddl-auto=update ile oluşmuş durumda.
        patch("CREATE INDEX IF NOT EXISTS idx_nl_alert_event_id ON notification_logs(alert_event_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_nl_sent_at ON notification_logs(sent_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_nl_email_status ON notification_logs(email_status)");
        patch("CREATE INDEX IF NOT EXISTS idx_ec_team_role_active ON escalation_contacts(team_id, role, active)");
        patch("CREATE INDEX IF NOT EXISTS idx_ec_active ON escalation_contacts(active)");
        patch("CREATE INDEX IF NOT EXISTS idx_ci_team_active ON certificate_inventory(team_id, active)");
        patch("CREATE INDEX IF NOT EXISTS idx_ci_deleted_at ON certificate_inventory(deleted_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_dnsr_monitor_changed ON dns_records(monitor_id, changed)");
        patch("CREATE INDEX IF NOT EXISTS idx_wrm_report_id ON weekly_report_mails(report_id)");
        // Olay & Hata Geçmişi: tekil index'ler entity @Index'ten gelir; trend/filtre için bileşik.
        patch("CREATE INDEX IF NOT EXISTS idx_inc_occurred_severity ON incident_records(occurred_at, severity)");
        // Kanal kolonu + index (ddl-auto=update yeni kolonu ekler; güvenlik ağı + filtre index'i).
        patch("ALTER TABLE incident_records ADD COLUMN channel TEXT");
        patch("CREATE INDEX IF NOT EXISTS idx_inc_channel ON incident_records(channel)");
        patch("ALTER TABLE incident_records ADD COLUMN team_id BIGINT");
        patch("ALTER TABLE incident_records ADD COLUMN team_name TEXT");
        patch("CREATE INDEX IF NOT EXISTS idx_inc_team ON incident_records(team_id)");
        // Alarmdan açılan olay kaydı (2026-10-01): kaynak alarm (opsiyonel, FK yok — alarm saklama süresiyle silinse de
        // kayıt kalır) + alarm detayının "bağlı olay kaydı" sorgusu (findLinkedToAlert) için index.
        patch("ALTER TABLE incident_records ADD COLUMN alert_event_id BIGINT");
        patch("CREATE INDEX IF NOT EXISTS idx_inc_alert_event ON incident_records(alert_event_id)");
        // Teknik hata raporu konusuna içe alınacak üç opsiyonel alan (2026-11-20): teknik hata adedi, kesinti kaynaklı mı
        // (üç durumlu: null = bilinmiyor), kesinti ID. Hepsi null olabilir; eski satırlar null kalır (bilinmiyor).
        patch("ALTER TABLE incident_records ADD COLUMN tech_error_count BIGINT");
        patch("ALTER TABLE incident_records ADD COLUMN outage_related BOOLEAN");
        patch("ALTER TABLE incident_records ADD COLUMN outage_id VARCHAR(60)");
        // İyimser kilit sürümü (2026-11-20, "Sağlam Kayıt"): NULL OLAMAZ (NULL sürüm Hibernate'te "yeni kayıt" sayılır).
        // DEFAULT 0 hem mevcut satırları doldurur hem de kademeli dağıtımda bu kolonu bilmeyen eski pod'un INSERT'ine 0 verir.
        // ddl-auto aynı tanımla (entity @ColumnDefault("0") + nullable=false) önce ekler; bu satır güvenlik ağı (kolon varsa
        // hiç çalışmaz). NOT NULL + DEFAULT birlikte eklendiği için geri doldurma (UPDATE) gerekmez: mevcut satırlar 0 alır.
        patch("ALTER TABLE incident_records ADD COLUMN version BIGINT DEFAULT 0 NOT NULL");
        // Olay görseli taslak yüklemesi: yeni olay henüz kaydedilmeden görsel eklenir (incident_id=null,
        // kaydedince linkImages bağlar). Eski NOT NULL kısıtı taslakları reddediyordu → kaldır (idempotent).
        patch("ALTER TABLE incident_images ALTER COLUMN incident_id DROP NOT NULL");
        // Yönetilen seçenekler artık TAKIMA ÖZEL (team_id, ddl-auto ekler) → eski (type,opt_value) tekil
        // kısıtı kaldırılır ki aynı değer farklı takımlarda bulunabilsin (tekrarlar ensureOption kapsam
        // kontrolüyle önlenir). Constraint VE standalone index formu denenir (idempotent; hata yutulur).
        patch("ALTER TABLE incident_options DROP CONSTRAINT IF EXISTS uk_inc_opt_type_value");
        patch("DROP INDEX IF EXISTS uk_inc_opt_type_value");
        patch("CREATE INDEX IF NOT EXISTS idx_inc_opt_type ON incident_options(type)");
        // ── DB performans index'leri (hot-path sorgular; entity @Index dışında kalan eksikler) ──
        // uptime_checks: haftalık erişilebilirlik raporu domain+port+tarih-aralığı tarar (en hızlı büyüyen tablo).
        patch("CREATE INDEX IF NOT EXISTS idx_uc_domain_port_checked ON uptime_checks(domain, port, checked_at)");
        // dns_monitors: findChangedByDomain alt-sorgusu + findFirstByDomain (entity'de hiç index yok).
        patch("CREATE INDEX IF NOT EXISTS idx_dnsm_domain ON dns_monitors(domain)");
        patch("CREATE INDEX IF NOT EXISTS idx_dnsm_active ON dns_monitors(active)");
        // certificate_inventory: team_id zaten idx_ci_team_active'te; ikinci takım (UG) kapalı değil.
        patch("CREATE INDEX IF NOT EXISTS idx_ci_ugteam_active ON certificate_inventory(ug_team_id, active)");
        // port_monitors: aktif sweep taraması (findByActiveTrue).
        patch("CREATE INDEX IF NOT EXISTS idx_pm_active ON port_monitors(active)");
        // network_outage_events.source — izleme sweep'lerinin bastirma olaylari da bu tabloya
        // yaziliyor; kaynak ayrilmazsa sertifika kesintisiyle karisir (ddl-auto zaten ekler,
        // bu guvenlik agi).
        patch("ALTER TABLE network_outage_events ADD COLUMN source VARCHAR(32)");
        dedupeAndLockMonitorKeys();
        // keyword_results / ping_checks: süre-grafiği aralık taraması (monitor_id + checked_at) — bu bileşik dizinler aynı
        // zamanda monitor_id'nin TEK dizinidir (tek kolon dizinleri 2026-11-06'da kaldırıldı; RedundantIndexCleanup).
        patch("CREATE INDEX IF NOT EXISTS idx_kwr_monitor_checked ON keyword_results(monitor_id, checked_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_pingc_monitor_checked ON ping_checks(monitor_id, checked_at)");
        // Haftalık izleme göstergeleri (MonitoringWeeklyStatsService) — pencere-içi gruplu COUNT için (monitor_id, checked_at).
        patch("CREATE INDEX IF NOT EXISTS idx_portc_monitor_checked ON port_checks(monitor_id, checked_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_dnsr_monitor_checked ON dns_records(monitor_id, checked_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_dc_monitor_checked ON domain_checks(monitor_id, checked_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_hc_monitor_checked ON http_checks(monitor_id, checked_at)");
        // HTTP hata tanısı (2026-09-22): yalnız başarısız satırda dolu; ddl-auto da ekler, açık patch proje geleneği.
        patch("ALTER TABLE http_checks ADD COLUMN error_detail TEXT");
        // Keyword hata teşhisi (2026-10-04): dolu tabloya SONRADAN eklenen, hepsi NULL'lanabilir kolonlar — eski satırlar
        // NULL kalır ("ayrıntı kaydedilmemiş"), DEFAULT yok (geçmiş satırlara uydurma değer yazılmaz). ddl-auto da ekler;
        // açık patch proje kuralı (ALTER düşerse her kontrolün INSERT'i kolonsuz tabloya yazmaya çalışıp düşerdi).
        patch("ALTER TABLE keyword_results ADD COLUMN failure_reason VARCHAR(40)");
        patch("ALTER TABLE keyword_results ADD COLUMN failure_detail VARCHAR(500)");
        patch("ALTER TABLE keyword_results ADD COLUMN final_url TEXT");
        patch("ALTER TABLE keyword_results ADD COLUMN redirect_count INTEGER");
        patch("ALTER TABLE keyword_results ADD COLUMN content_type VARCHAR(200)");
        patch("ALTER TABLE keyword_results ADD COLUMN body_bytes BIGINT");
        patch("ALTER TABLE keyword_results ADD COLUMN body_truncated BOOLEAN");
        patch("ALTER TABLE keyword_results ADD COLUMN charset VARCHAR(60)");
        patch("ALTER TABLE keyword_results ADD COLUMN via VARCHAR(10)");
        patch("ALTER TABLE keyword_results ADD COLUMN hints VARCHAR(500)");
        patch("ALTER TABLE keyword_results ADD COLUMN excerpt TEXT");
        // Kontrol hata teşhisi (2026-10-05): yedi izleme türünün geçmiş tablosuna neden kodu + kompakt JSON ayrıntı. Dolu
        // tablolara SONRADAN eklenen, NULL'lanabilir, DEFAULT'suz kolonlar — eski satırlar NULL kalır ("ayrıntı
        // kaydedilmemiş"), geçmişe uydurma değer yazılmaz. ddl-auto da ekler; açık patch proje kuralı (ALTER düşerse her
        // kontrolün INSERT'i kolonsuz tabloya yazmaya çalışıp kayıt kaybolurdu). DNS'te hata metni de ilk kez saklanır.
        // Literal satırlar BİLİNÇLİ (döngü değil): SchemaPatchPostgresTest yamaları kaynaktan okuyup kolonları doğrular.
        patch("ALTER TABLE ping_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE ping_checks ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE port_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE port_checks ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE dns_records ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE dns_records ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE dns_records ADD COLUMN error TEXT");
        patch("ALTER TABLE page_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE page_checks ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE uptime_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE uptime_checks ADD COLUMN failure_detail TEXT");
        patch("ALTER TABLE domain_checks ADD COLUMN failure_reason VARCHAR(48)");
        patch("ALTER TABLE domain_checks ADD COLUMN failure_detail TEXT");
        // Alan adı düzenlenince eski alan adının satırı değişiklik tabanı olmasın (2026-11-15, DomainCheck.checkedDomain).
        patch("ALTER TABLE domain_checks ADD COLUMN checked_domain VARCHAR(255)");
        // Sorgulanan adres / port-43 sunucusu (2026-11-19, alan adı kartı bağlantısı)
        patch("ALTER TABLE domain_checks ADD COLUMN query_url VARCHAR(500)");
        patch("ALTER TABLE domain_checks ADD COLUMN query_server VARCHAR(255)");
        patch("ALTER TABLE dns_records ADD COLUMN checked_domain VARCHAR(255)");
        // Sertifika geçmişi: checker'ın hesaplayıp attığı aşama + çözümlenen IP'ler (yalnız hatalı kontrolde dolu).
        patch("ALTER TABLE certificate_checks ADD COLUMN error_stage VARCHAR(32)");
        patch("ALTER TABLE certificate_checks ADD COLUMN resolved_ips TEXT");
        // İptal durumunun NEDENİ + denemeler (2026-10-08): "UNKNOWN" tek başına sebebi söylemiyordu (adres yok / LDAP /
        // ulaşılamadı). NULL'lanabilir; eski satırlarda null = arayüz adreslerden türetir (RevocationReason.effective).
        patch("ALTER TABLE certificate_checks ADD COLUMN revocation_reason VARCHAR(40)");
        patch("ALTER TABLE certificate_checks ADD COLUMN revocation_detail TEXT");
        patch("ALTER TABLE latest_checks ADD COLUMN revocation_reason VARCHAR(40)");
        patch("ALTER TABLE latest_checks ADD COLUMN revocation_detail TEXT");
        // HSTS politikasının ayrıntısı (2026-10-08): ham başlık + max-age / includeSubDomains / preload / HTTP→HTTPS (JSON).
        patch("ALTER TABLE latest_checks ADD COLUMN hsts_policy TEXT");
        // Son bilinen bitiş (2026-12-03, S1 madde 1): son BAŞARILI okumanın bitişi / parmak izi / anı — hata kontrolü dokunmaz.
        patch("ALTER TABLE latest_checks ADD COLUMN last_ok_not_after VARCHAR(255)");
        patch("ALTER TABLE latest_checks ADD COLUMN last_ok_fingerprint VARCHAR(200)");
        patch("ALTER TABLE latest_checks ADD COLUMN last_ok_checked_at VARCHAR(255)");
        // İstek Gezgini durum kodu dağılımı (2026-09-28): dolu tabloya SONRADAN eklenen NULL'lanabilir kolon. ddl-auto
        // normalde ekler ama ona güvenilmez — ALTER düşerse her dakikanın saveAll'u kolonsuz tabloya yazmaya çalışır,
        // flushPending istisnayı yutar ve İstek Gezgini / top_endpoints KALICI boş kalırdı (2026-09-28c, B3).
        patch("ALTER TABLE http_metric_minute ADD COLUMN status_codes TEXT");
        // remember_me_tokens: saatlik expired-token temizliği (DELETE WHERE expires_at < ?).
        patch("CREATE INDEX IF NOT EXISTS idx_rmt_expires ON remember_me_tokens(expires_at)");
        // Genel Ayarlar (runtime config override'ları) — tablo ddl-auto ile oluşur; unique key güvenlik ağı.
        patch("""
            CREATE TABLE IF NOT EXISTS app_settings(
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                setting_key VARCHAR(150) NOT NULL,
                setting_value TEXT,
                updated_at VARCHAR(40),
                updated_by VARCHAR(120)
            )
            """);
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_app_settings_key ON app_settings(setting_key)");
        // ── Rename VERİ göçü (CertMonitor → SiteMonitor, geriye-uyum): app_settings anahtar önekleri ──
        // AppSettingsService.resolve() exact-match okur; bu göç olmadan tüm admin override'ları
        // (Genel Ayarlar ekranından yapılmış her değişiklik) yeni anahtar adlarında bulunamaz ve
        // sessizce varsayılana dönerdi. Idempotent: WHERE yalnız eski öneki bulur. Çakışma guard'ı:
        // yeni ad zaten varsa (yarım göç / elle eklenmiş) eski satıra dokunulmaz — ux_app_settings_key
        // ihlali yerine satır atlanır; kalanlar yine göçer.
        patch("UPDATE app_settings SET setting_key = 'site.monitor.' || substring(setting_key, 14) "
                + "WHERE setting_key LIKE 'cert.monitor.%' "                                            // geriye-uyum: eski anahtar önekinden göç
                + "AND NOT EXISTS (SELECT 1 FROM app_settings s2 "
                + "WHERE s2.setting_key = 'site.monitor.' || substring(app_settings.setting_key, 14))"); // geriye-uyum: çakışma guard'ı
        patch("UPDATE app_settings SET setting_key = 'logging.level.com.sitemonitor' || substring(setting_key, 30) "
                + "WHERE setting_key LIKE 'logging.level.com.certmonitor%' "                             // geriye-uyum: eski logger anahtarından göç
                + "AND NOT EXISTS (SELECT 1 FROM app_settings s2 "
                + "WHERE s2.setting_key = 'logging.level.com.sitemonitor' || substring(app_settings.setting_key, 30))"); // geriye-uyum: çakışma guard'ı
        // ── Alarm fırtınası (alert storm) — çok monitör birden düşünce bireysel alarmları TEK toplu bildirime indirger ──
        patch("""
            CREATE TABLE IF NOT EXISTS alert_storms(
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                scope_key VARCHAR(200) NOT NULL,
                scope_type VARCHAR(16),
                resolved BOOLEAN DEFAULT false,
                member_count INTEGER,
                root_cause VARCHAR(64),
                notified_teams TEXT,
                created_at VARCHAR(40),
                resolved_at VARCHAR(40),
                last_re_alert_at VARCHAR(40)
            )
            """);
        // Scope-başına-tek-aktif storm — atomik terfi (INSERT … ON CONFLICT DO NOTHING) bu kısmi UNIQUE indekse dayanır.
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_alert_storms_active ON alert_storms(scope_key) WHERE resolved = false");
        patch("CREATE INDEX IF NOT EXISTS idx_as_resolved ON alert_storms(resolved)");
        // O-3 geçişi (2026-09-29): eski fırtınadan sessizce taşınan takım fırtınası → eski kimlik (çözüm push'u / 7-24 açılışı).
        patch("ALTER TABLE alert_storms ADD COLUMN legacy_storm_id BIGINT");
        // 2026-09-30: fırtına ömür sınırı — son üye katılım anı (NULL = created_at esas alınır). Sessiz pencere dolunca
        // fırtına mühürlenir; kalıcı başarısız üyeler takımın yeni alarmlarını süresiz yutamaz.
        patch("ALTER TABLE alert_storms ADD COLUMN last_member_at VARCHAR(30)");
        // 2026-09-29 (A1-O1): LDAP kaynaklı profil alanlarının alan-başına kilidi (virgülle ayrılmış anahtarlar, NULL = kilit yok).
        patch("ALTER TABLE app_users ADD COLUMN locked_fields VARCHAR(400)");
        // Opak kullanıcı kimliği (2026-10-08): global admin dışındaki görüntüleyiciye sayısal id yerine döner.
        patch("ALTER TABLE app_users ADD COLUMN public_id VARCHAR(36)");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_app_users_public_id ON app_users (public_id)");
        // 2026-09-30: takım bazlı fırtına gözlem ekranı — açılış anlık görüntüsü (eşik/pencere/hedef sayısı/tetikleyen
        // alarm) ve kapanış nedeni fırtına satırında dondurulur; üyelik kalıcı tabloya yazılır (kapanışta storm_id
        // sıfırlansa da "kim hangi fırtınadaydı" geriye dönük okunabilir).
        patch("ALTER TABLE alert_storms ADD COLUMN team_id BIGINT");
        patch("ALTER TABLE alert_storms ADD COLUMN group_name VARCHAR(160)");
        patch("ALTER TABLE alert_storms ADD COLUMN threshold_unit VARCHAR(8)");
        patch("ALTER TABLE alert_storms ADD COLUMN threshold_value INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN threshold_effective INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN window_minutes INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN quiet_minutes INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN targets_at_open INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN peak_targets INTEGER");
        patch("ALTER TABLE alert_storms ADD COLUMN trigger_event_id BIGINT");
        patch("ALTER TABLE alert_storms ADD COLUMN resolve_reason VARCHAR(32)");
        // Eski takım fırtınalarına takım kimliği geriye dönük (scope_key = TEAM:<id> ya da TEAM:<id>|GROUP:<g>).
        patch("UPDATE alert_storms SET team_id = CAST(substring(scope_key from 'TEAM:([0-9]+)') AS BIGINT) "
            + "WHERE team_id IS NULL AND scope_key LIKE 'TEAM:%'");
        patch("CREATE INDEX IF NOT EXISTS idx_as_team_created ON alert_storms(team_id, created_at)");
        patch("""
            CREATE TABLE IF NOT EXISTS alert_storm_members (
                id BIGSERIAL PRIMARY KEY,
                storm_id BIGINT NOT NULL,
                alert_event_id BIGINT NOT NULL,
                joined_at VARCHAR(30) NOT NULL,
                join_kind VARCHAR(12) NOT NULL,
                announced_at VARCHAR(30),
                left_at VARCHAR(30),
                leave_kind VARCHAR(16),
                CONSTRAINT ux_asm_storm_event UNIQUE (storm_id, alert_event_id)
            )
            """);
        // storm_id tek başına indekslenmez: UNIQUE(storm_id, alert_event_id) önde storm_id ile aynı işi görür (2026-10-01)
        patch("DROP INDEX IF EXISTS idx_asm_storm");
        // ── Performans indeksleri (2026-10-01 inceleme) ──
        // Fırtına geçmişi / analizi takım süzgeçsiz: created_at aralığı + ORDER BY created_at DESC.
        patch("CREATE INDEX IF NOT EXISTS idx_as_created ON alert_storms(created_at)");
        // Gürültü analizi ve pencere sorguları alert_events'i created_at aralığıyla okur; öndeki created_at'li indeks yoktu.
        // CONCURRENTLY: büyük tabloda açılışta yazmaları kilitlemez (patch() otomatik commit'te koşar). Yarıda kalan derleme
        // INVALID indeks bırakır ve IF NOT EXISTS onu bir daha kurmaz — dağıtım sonrası pg_index.indisvalid denetlenir
        // (docs/PROD_DEPLOY_CHECKLIST.md). H2 CONCURRENTLY'yi tanımaz: düz kurulum ikinci satırda.
        patch("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ae_created_at ON alert_events(created_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_ae_created_at ON alert_events(created_at)");
        // Fırtına ayrıntısı push sayımı + UserPushService önek aramaları: dedupe_key LIKE 'storm:N:%' — C dışı collation'da
        // düz btree LIKE önekine hizmet etmez; text_pattern_ops hem = hem LIKE 'önek%' için kullanılır (PostgreSQL'e özel).
        patch("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_push_dedupe ON user_push_deliveries(dedupe_key text_pattern_ops)");
        patch("CREATE INDEX IF NOT EXISTS idx_asm_event ON alert_storm_members(alert_event_id)");
        // 2026-10-04: fırtına push'u ↔ üye alarm bağı (StormPushCoverage). Alarm detayı alarm kimliğiyle, push geçmişi /
        // teslimat günlüğü bildirim anahtarıyla (UNIQUE'in önü push_key), fırtına ayrıntısı fırtına kimliğiyle okur.
        patch("""
            CREATE TABLE IF NOT EXISTS storm_push_coverage (
                id BIGSERIAL PRIMARY KEY,
                storm_id BIGINT NOT NULL,
                team_id BIGINT,
                push_key VARCHAR(60) NOT NULL,
                notice_trigger VARCHAR(16) NOT NULL,
                alert_event_id BIGINT NOT NULL,
                created_at VARCHAR(30) NOT NULL,
                CONSTRAINT ux_spc_key_event UNIQUE (push_key, alert_event_id)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_spc_event ON storm_push_coverage(alert_event_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_spc_storm ON storm_push_coverage(storm_id)");
        // Pencere-içi açık DOWN eş sayımı (StormService.evaluate) — resolved + alert_type + created_at aralığı.
        patch("CREATE INDEX IF NOT EXISTS idx_ae_storm_scan ON alert_events(resolved, alert_type, created_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_ae_storm_id ON alert_events(storm_id)");
        // ── Büyüme/performans index'leri (DB ölçek pass 2026-07) ──
        // Haftalık KPI + incident kapanış aralığı: resolved_at range (countByLevelResolvedBetween).
        patch("CREATE INDEX IF NOT EXISTS idx_ae_resolved_at ON alert_events(resolved_at)");
        // Denetim konsolu: event_type filtresi + event_time sıralı/range (findAdvanced) — tek-kolon yerine bileşik.
        patch("CREATE INDEX IF NOT EXISTS idx_audit_type_time ON audit_log(event_type, event_time)");
        // İzleme zaman aşımı tavanı (prod kapısı Y-3): tavan eklenmeden önce yazılmış aşırı değerler sıkıştırılır.
        for (String tbl : List.of("http_monitors", "keyword_monitors", "page_monitors", "pagespeed_monitors",
                "ping_monitors", "port_monitors")) {
            patch("UPDATE " + tbl + " SET timeout_ms = 120000 WHERE timeout_ms > 120000");
            patch("UPDATE " + tbl + " SET timeout_ms = 1000 WHERE timeout_ms < 1000");
        }
        // Ekip kapsamlı Denetim Logu (2026-09-25, regresyon R9): actor_team_id eşleşmesi + event_time sırası.
        patch("CREATE INDEX IF NOT EXISTS idx_audit_actor_team_time ON audit_log(actor_team_id, event_time)");
        // Sayfa-bütünlüğü (9. tür) — LATERAL en-güncel + sorun listesi + purge güvenlik-ağı index'leri (ddl-auto ile de gelir).
        patch("CREATE INDEX IF NOT EXISTS idx_pc_monitor_checked ON page_checks(monitor_id, checked_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_pri_monitor_checked ON page_resource_issues(monitor_id, checked_at)");
        // idx_pri_check (check_id) KALDIRILDI (2026-11-06): entity'deki idx_pri_check_id'nin birebir kopyasıydı — eski
        // kurulumlarda RedundantIndexCleanup düşürür.
        patch("CREATE INDEX IF NOT EXISTS idx_sc_monitor_checked ON scripted_checks(monitor_id, checked_at)");
        // ── Yüksek-yazımlı tablolarda daha AGRESİF autovacuum — büyük tabloda varsayılan %20 ölü-tuple
        //    eşiği çok seyrek vacuum + şişme (bloat) demek; %2 scale + sabit eşikle sık, küçük vacuum/analyze.
        //    Postgres'e özgü; H2'de patch() sessiz atlar. Dış prod DB'de de çalışır (ALTER TABLE). Idempotent. ──
        // ── Sayfa Hızı: SONRADAN eklenen kolonlar ────────────────────────────────────────────
        // ddl-auto=update bunları YAPAMAZ: dolu bir tabloya "ADD COLUMN … NOT NULL" varsayılansız
        // gelince Postgres reddeder, Hibernate hatayı yutar ve kolon HİÇ oluşmaz. Sonuç 2026-08-23'te
        // yaşandı: her INSERT ve listeleme sorgusu "column bytes_truncated does not exist" ile düştü,
        // ekran "Sunucu hatası" verdi. DEFAULT ile gelen ALTER mevcut satırları da doldurur.
        patch("ALTER TABLE pagespeed_checks ADD COLUMN bytes_truncated BOOLEAN DEFAULT FALSE");
        patch("UPDATE pagespeed_checks SET bytes_truncated = FALSE WHERE bytes_truncated IS NULL");
        patch("ALTER TABLE pagespeed_resources ADD COLUMN truncated BOOLEAN DEFAULT FALSE");
        patch("UPDATE pagespeed_resources SET truncated = FALSE WHERE truncated IS NULL");
        // Sayfa Hızı zenginleştirme (2026-11-14): süre tavanı bayrağı + tür kırılımı (madde 4 / 9) ve tür bütçeleri + asgari
        // boyut (madde 11 / 12). Hepsi NULL'lanabilir, varsayılansız: eski satır = bilinmiyor (0 değil), eski pod yok sayar.
        patch("ALTER TABLE pagespeed_checks ADD COLUMN time_truncated BOOLEAN");
        for (String c : new String[]{"html_bytes", "js_bytes", "css_bytes", "img_bytes", "font_bytes", "other_bytes",
                "first_party_bytes", "third_party_bytes"}) {
            patch("ALTER TABLE pagespeed_checks ADD COLUMN " + c + " BIGINT");
        }
        for (String c : new String[]{"js_count", "css_count", "img_count", "font_count", "other_count"}) {
            patch("ALTER TABLE pagespeed_checks ADD COLUMN " + c + " INTEGER");
        }
        for (String c : new String[]{"max_js_kb", "max_img_kb", "max_font_kb", "max_third_party_kb", "min_page_kb"}) {
            patch("ALTER TABLE pagespeed_monitors ADD COLUMN " + c + " INTEGER");
        }
        // İnceleme düzeltmeleri (2026-11-14): kararsız eşikler (B1) + HTML gövdesinin inme süresi (B6d).
        patch("ALTER TABLE pagespeed_checks ADD COLUMN undecided_metrics VARCHAR(60)");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN download_ms INTEGER");
        // Sayfa Hızı 2. sürüm (2026-11-15): şelale — kaynağın isteğinin sayfa yükü başlangıcına göre atılma anı (NULL = eski satır)
        patch("ALTER TABLE pagespeed_resources ADD COLUMN start_ms INTEGER");
        // Sayfa Hızı zamanlaması (2026-11-15, madde 14): sentetik izlemeyle aynı kolonlar — hepsi null = bugünkü düz aralık
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN schedule_mode VARCHAR(10)");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN cron_expression VARCHAR(120)");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN windows_json TEXT");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN blackout_json TEXT");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN skip_holidays BOOLEAN");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN skip_dates_json TEXT");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN next_run_at VARCHAR(30)");
        // Sayfa Hızı 2c (2026-11-15, madde 10 / 13): genişletilmiş ölçüm + büyüme alarmı. Hepsi NULL'lanabilir (eski kayıt =
        // bugünkü davranış); ihlal / kararsız eşik kolonları on iki anahtarı (75 karakter) taşıyacak kadar genişletilir.
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN extended_measurement BOOLEAN");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN growth_bytes_pct INTEGER");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN growth_requests_pct INTEGER");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN growth_bytes_band BOOLEAN");
        patch("ALTER TABLE pagespeed_monitors ADD COLUMN growth_since VARCHAR(30)");   // büyüme referansı başlangıcı (inceleme 2026-11-15)
        patch("ALTER TABLE pagespeed_checks ADD COLUMN extended BOOLEAN");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE pagespeed_checks ADD COLUMN recheck BOOLEAN");
        // H paketi (2026-11-26, rapor B2): işaretsiz türlerin geçmiş satırına köken — yalnız TRUE yazılır, eski satır NULL;
        // ikisi de erişilebilirliğe girmez (AvailabilityRows). Katalog-yalnız ADD COLUMN (varsayılansız).
        patch("ALTER TABLE http_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE http_checks ADD COLUMN recheck BOOLEAN");
        patch("ALTER TABLE keyword_results ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE keyword_results ADD COLUMN recheck BOOLEAN");
        patch("ALTER TABLE port_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE port_checks ADD COLUMN recheck BOOLEAN");
        patch("ALTER TABLE ping_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE ping_checks ADD COLUMN recheck BOOLEAN");
        patch("ALTER TABLE page_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE page_checks ADD COLUMN recheck BOOLEAN");
        patch("ALTER TABLE uptime_checks ADD COLUMN manual BOOLEAN");
        patch("ALTER TABLE uptime_checks ADD COLUMN recheck BOOLEAN");
        // R1 (2026-12-03): planlı bakım işareti (yalnız TRUE yazılır, eski satır NULL). Katalog-yalnız ADD COLUMN
        // (varsayılansız). Özet tablolarının bakım sayaçları tabloları oluşturan satırlardan SONRA eklenir (aşağıda).
        for (String t : new String[]{"http_checks", "keyword_results", "port_checks", "ping_checks", "page_checks",
                "scripted_checks", "pagespeed_checks", "dbquery_checks", "dns_records"}) {
            patch("ALTER TABLE " + t + " ADD COLUMN in_maintenance BOOLEAN");
        }
        patch("ALTER TABLE pagespeed_checks ALTER COLUMN breached_metrics TYPE VARCHAR(120)");
        patch("ALTER TABLE pagespeed_checks ALTER COLUMN undecided_metrics TYPE VARCHAR(120)");
        patch("ALTER TABLE pagespeed_resources ADD COLUMN found_in TEXT");

        for (String t : new String[]{"port_checks", "ping_checks", "keyword_results", "http_checks",
                "uptime_checks", "dns_records", "certificate_checks", "activity_log", "audit_log", "notification_logs",
                "page_checks", "page_resource_issues", "scripted_checks",
                // Sayfa Hızı: kırılım tablosu her kontrolde LATEST satırlarını silip yeniden yazar →
                // ölü-tuple üretimi yüksek, agresif autovacuum şart (yoksa tablo şişer).
                "pagespeed_checks", "pagespeed_resources",
                // Veritabanı sorgu izlemesi (2026-10-31): ekle-yalnız seri, saklama budaması siler.
                "dbquery_checks"}) {
            patch("ALTER TABLE " + t + " SET (autovacuum_vacuum_scale_factor = 0.02, autovacuum_vacuum_threshold = 5000, "
                + "autovacuum_analyze_scale_factor = 0.02, autovacuum_analyze_threshold = 5000)");
        }
        // Performans 2026-11-06 (PF1 madde 8): EKLEME ağırlıklı büyük tablolarda görünürlük haritası da sık tazelensin.
        // Ölü satır üretmeyen ekleme-yalnız tabloyu autovacuum varsayılanda ancak satırların %20'si kadar ekleme olunca
        // vakumlar (PG 13+ autovacuum_vacuum_insert_scale_factor 0,2) — arada görünürlük haritası eskir, "index only scan"
        // (MAX(checked_at), sayımlar) yığına gider (Heap Fetches). %2 ile milyon satırlık tabloda ~20 bin eklemede bir.
        // SchemaDdlGuard seçenek yerindeyse atlar; PostgreSQL'e özgü (H2'de patch() sessiz atlar).
        for (String t : new String[]{"port_checks", "dns_records", "keyword_results", "ping_checks", "http_checks",
                "page_checks", "activity_log", "uptime_checks", "certificate_checks"}) {
            patch("ALTER TABLE " + t + " SET (autovacuum_vacuum_insert_scale_factor = 0.02)");
        }
        // USER artık kendi takımı için olay girer/düzenler — eski sistem-default'u (false) güncelle.
        // Yalnız sistem tarafından tohumlanmış (admin'in elle kapatmadığı) satırı çevirir; silme (incidents.delete)
        // TEAM_ADMIN/ADMIN'de kalır (seedMissingDefaults yeni resource'u doğru tohumlar).
        patch("UPDATE permission_grants SET allowed = TRUE WHERE role = 'USER' "
                + "AND resource_key = 'incidents.manage' AND action = 'edit' "
                + "AND updated_by = 'system' AND allowed = FALSE");
        // USER + TEAM_ADMIN artık kendi takımı için keyword/ping izleme oluşturur/düzenler/çalıştırır.
        // Eski sistem-default'larını (false) çevir. Silme (canManage) ve Port/DNS yazma (requireAdmin)
        // controller'da admin/takım-yöneticisinde kalır; bu yalnız rol-kapısını açar.
        patch("UPDATE permission_grants SET allowed = TRUE WHERE role IN ('USER','TEAM_ADMIN') "
                + "AND resource_key = 'monitoring.crud' AND action = 'edit' "
                + "AND updated_by = 'system' AND allowed = FALSE");
        patch("UPDATE permission_grants SET allowed = TRUE WHERE role IN ('USER','TEAM_ADMIN') "
                + "AND resource_key = 'monitoring.trigger' AND action = 'execute' "
                + "AND updated_by = 'system' AND allowed = FALSE");
        // Keyword adet/operatör koşulu — mevcut binary alert_condition → operatör+eşik backfill (idempotent).
        patch("UPDATE keyword_monitors SET match_operator='GTE', match_count=1 "
                + "WHERE match_operator IS NULL AND (alert_condition='NOT_CONTAINS' OR alert_condition IS NULL)");
        patch("UPDATE keyword_monitors SET match_operator='LTE', match_count=0 "
                + "WHERE match_operator IS NULL AND alert_condition='CONTAINS'");
        // Şemasız URL backfill (2026-08-04): "www.axess.com.tr" gibi kayıtlar kontrol edilemiyor
        // (URI host=null) ve eskiden sahte "kesinti" alarmı üretiyordu. Girişte artık normalize ediliyor;
        // burada mevcut kayıtlar bir kez düzeltilir. İdempotent: NOT LIKE '%://%' ikinci boot'ta 0 satır.
        // (a) normalize hâli aynı takımda zaten varsa dokunma, (b) aynı şemasız url'den birden fazlaysa
        // yalnız en küçük id normalize edilsin → mükerrer üretilmez.
        for (String tbl : new String[]{"page_monitors", "http_monitors"}) {
            patch("UPDATE " + tbl + " p SET url = 'https://' || p.url "
                    + "WHERE p.url IS NOT NULL AND p.url <> '' AND p.url NOT LIKE '%://%' "
                    + "AND NOT EXISTS (SELECT 1 FROM " + tbl + " b WHERE LOWER(b.url) = LOWER('https://' || p.url) "
                    + "                AND ((b.team_id IS NULL AND p.team_id IS NULL) OR b.team_id = p.team_id)) "
                    + "AND NOT EXISTS (SELECT 1 FROM " + tbl + " c WHERE c.id < p.id AND LOWER(c.url) = LOWER(p.url) "
                    + "                AND ((c.team_id IS NULL AND p.team_id IS NULL) OR c.team_id = p.team_id))");
        }
        // Keyword'de aynılık anahtarı url + keyword + takım.
        patch("UPDATE keyword_monitors p SET url = 'https://' || p.url "
                + "WHERE p.url IS NOT NULL AND p.url <> '' AND p.url NOT LIKE '%://%' "
                + "AND NOT EXISTS (SELECT 1 FROM keyword_monitors b WHERE LOWER(b.url) = LOWER('https://' || p.url) "
                + "                AND LOWER(b.keyword) = LOWER(p.keyword) "
                + "                AND ((b.team_id IS NULL AND p.team_id IS NULL) OR b.team_id = p.team_id)) "
                + "AND NOT EXISTS (SELECT 1 FROM keyword_monitors c WHERE c.id < p.id AND LOWER(c.url) = LOWER(p.url) "
                + "                AND LOWER(c.keyword) = LOWER(p.keyword) "
                + "                AND ((c.team_id IS NULL AND p.team_id IS NULL) OR c.team_id = p.team_id))");
        // Notlar/rehberler URL ile eşleşiyor (MonitorNotes target = monitör URL'i) → URL değişince öksüz
        // kalmasınlar: yalnız gerçekten normalize edilmiş bir monitöre karşılık gelen hedefler güncellenir.
        for (String tbl : new String[]{"monitor_notes", "monitor_guide"}) {
            for (String[] kind : new String[][]{{"PAGE", "page_monitors"}, {"HTTP", "http_monitors"}, {"KEYWORD", "keyword_monitors"}}) {
                patch("UPDATE " + tbl + " n SET target = 'https://' || n.target "
                        + "WHERE n.target IS NOT NULL AND n.target NOT LIKE '%://%' AND n.monitor_type = '" + kind[0] + "' "
                        + "AND EXISTS (SELECT 1 FROM " + kind[1] + " m WHERE LOWER(m.url) = LOWER('https://' || n.target)) "
                        // monitor_guide'da (monitor_type,target) UNIQUE — hedef zaten varsa dokunma (kısıt ihlali olmasın)
                        + "AND NOT EXISTS (SELECT 1 FROM " + tbl + " x WHERE x.monitor_type = n.monitor_type "
                        + "                AND LOWER(x.target) = LOWER('https://' || n.target))");
            }
        }
        // Çoklu takım üyeliği (app_user_teams): tablo @ElementCollection + ddl-auto ile oluşur.
        // Join kolonu AppUser'da pinli (user_id). Mevcut tek-takımlı kullanıcıların team_id'sini
        // üyelik tablosuna backfill et (idempotent) — yoksa eski kullanıcılar üyeliksiz kalır.
        patch("INSERT INTO app_user_teams(user_id, team_id) "
                + "SELECT id, team_id FROM app_users a WHERE a.team_id IS NOT NULL "
                + "AND NOT EXISTS (SELECT 1 FROM app_user_teams t "
                + "                WHERE t.user_id = a.id AND t.team_id = a.team_id)");
        patch("CREATE INDEX IF NOT EXISTS idx_aut_team ON app_user_teams(team_id)");
        // Takım üyeliği KAYNAK izi (2026-09-26, prod hatası: üye olmayan kullanıcı takımda görünüyordu).
        // ddl-auto yeni (boş) tabloyu PK'siyle oluşturur; bu güvenlik ağı + mevcut DB'de tablo/PK garantisi.
        // Idempotent: IF NOT EXISTS. Mevcut üyelikler için satır YAZILMAZ — kaynağı bilinmeyen = "LEGACY";
        // yanlış bir "LDAP" etiketi basmak güvenli budamanın dayanağını bozardı.
        patch("""
            CREATE TABLE IF NOT EXISTS app_user_team_sources(
                user_id BIGINT NOT NULL,
                team_id BIGINT NOT NULL,
                source VARCHAR(20) NOT NULL,
                detail VARCHAR(300),
                updated_at VARCHAR(30),
                updated_by VARCHAR(120),
                PRIMARY KEY (user_id, team_id)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_auts_team ON app_user_team_sources(team_id)");
        // Haftalık erişilebilirlik e-postası idempotency (team+yıl+hafta) — ddl-auto entity'yi de
        // oluşturur; bu güvenlik ağı + mevcut DB'lerde tablo/uniq garanti.
        patch("""
            CREATE TABLE IF NOT EXISTS weekly_availability_log(
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                team_id BIGINT NOT NULL,
                report_year INTEGER NOT NULL,
                week_no INTEGER NOT NULL,
                status VARCHAR(24),
                sent_at VARCHAR(40),
                created_at VARCHAR(40)
            )
            """);
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uk_wal_team_week ON weekly_availability_log(team_id, report_year, week_no)");

        // ── Başarısız-login anomali incident'i (mail bombardımanını önleyen durum kaydı) + tarama state'i ──
        //    ddl-auto entity'yi de oluşturur; bu güvenlik ağı + JdbcTemplate ile okunan state tablosu.
        patch("""
            CREATE TABLE IF NOT EXISTS login_anomaly_incident(
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                opened_at VARCHAR(40),
                last_alert_at VARCHAR(40),
                realert_count INTEGER DEFAULT 0,
                resolved BOOLEAN DEFAULT false,
                resolved_at VARCHAR(40),
                peak_total BIGINT DEFAULT 0,
                rules_signature VARCHAR(300),
                rule_count INTEGER DEFAULT 0,
                last_window_start VARCHAR(40),
                last_window_end VARCHAR(40),
                summary TEXT
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_lai_resolved ON login_anomaly_incident(resolved)");
        patch("CREATE INDEX IF NOT EXISTS idx_lai_opened ON login_anomaly_incident(opened_at)");
        patch("""
            CREATE TABLE IF NOT EXISTS login_anomaly_state(
                id INTEGER PRIMARY KEY,
                last_scan_at VARCHAR(40)
            )
            """);

        // ── Faz 5 (DB ölçek): günlük ROLLUP tablosu — ham kontrol serileri kısa retention'la silinse de
        //    uzun-dönem trend (günlük up/total + yanıt süresi) burada kalır. Birleşik: monitor_key =
        //    monitor_id (port/ping/keyword/http) veya domain (uptime). JdbcTemplate ile yazılır/okunur. ──
        patch("""
            CREATE TABLE IF NOT EXISTS monitor_check_daily(
                monitor_type VARCHAR(16) NOT NULL,
                monitor_key VARCHAR(255) NOT NULL,
                day VARCHAR(10) NOT NULL,
                total_checks BIGINT DEFAULT 0,
                up_checks BIGINT DEFAULT 0,
                avg_response_ms INTEGER,
                max_response_ms INTEGER,
                PRIMARY KEY (monitor_type, monitor_key, day)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_mcd_type_key_day ON monitor_check_daily(monitor_type, monitor_key, day)");

        // ── SAATLİK rollup (2026-08): ham seri kısaltıldığında günlük özet olayın SAATİNİ kaybeder.
        //    Aynı şema + 13 karakterlik kova (YYYY-MM-DDTHH). Maliyeti ham serinin ~%1,7'si. ──
        patch("""
            CREATE TABLE IF NOT EXISTS monitor_check_hourly(
                monitor_type VARCHAR(16) NOT NULL,
                monitor_key VARCHAR(255) NOT NULL,
                hour_bucket VARCHAR(13) NOT NULL,
                total_checks BIGINT DEFAULT 0,
                up_checks BIGINT DEFAULT 0,
                avg_response_ms INTEGER,
                max_response_ms INTEGER,
                PRIMARY KEY (monitor_type, monitor_key, hour_bucket)
            )
            """);
        // R1 (2026-12-03): özet tablolarında planlı bakım sayaçları — tablolar YUKARIDA oluştuktan SONRA (taze kurulumda
        // önce ALTER koşarsa tablo yok olur ve kolon hiç eklenmezdi). NULL = bu kova bakım için değerlendirilmedi.
        for (String t : new String[]{"monitor_check_daily", "monitor_check_hourly"}) {
            patch("ALTER TABLE " + t + " ADD COLUMN maint_checks BIGINT");
            patch("ALTER TABLE " + t + " ADD COLUMN maint_up BIGINT");
        }
        // idx_mch_type_key_hour KALDIRILDI (2026-11-06): birincil anahtarın (monitor_type, monitor_key, hour_bucket) birebir
        // kopyasıydı — eski kurulumlarda RedundantIndexCleanup düşürür.

        // İzleme grubu registry'si (takım + izleme TÜRÜ bazlı grup adları) — ddl-auto entity'yi de oluşturur; bu
        // güvenlik ağı + case-insensitive UNIQUE(team_id, type, name_lower) hem PG hem H2'de (name_lower app'te lower).
        patch("""
            CREATE TABLE IF NOT EXISTS monitoring_groups(
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                team_id BIGINT NOT NULL,
                type VARCHAR(16) NOT NULL,
                name VARCHAR(255) NOT NULL,
                name_lower VARCHAR(255) NOT NULL,
                created_by VARCHAR(120),
                created_at VARCHAR(40)
            )
            """);
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_mon_groups_team_type_lname ON monitoring_groups(team_id, type, name_lower)");

        // ── Sayfa kullanımı (2026-09-13, System Health kullanıcı etkinliği #1): oturum ping'i görünür
        //    sekmeyi taşır; PageUsageService bellekte biriktirip dakikada bir buraya yazar. Günlük özet,
        //    kullanıcı×sekme; ping ≈ 15 sn varlık. Retention 'page-usage-daily' (varsayılan 90 gün). ──
        patch("""
            CREATE TABLE IF NOT EXISTS page_usage_daily(
                day VARCHAR(10) NOT NULL,
                username VARCHAR(120) NOT NULL,
                tab VARCHAR(40) NOT NULL,
                pings BIGINT DEFAULT 0,
                first_seen VARCHAR(40),
                last_seen VARCHAR(40),
                PRIMARY KEY (day, username, tab)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_pud_day ON page_usage_daily(day)");
        // ── Anomali onayı (#3): audit_log append-only kalır; "gördüm/inceledim" damgası ayrı tabloda.
        //    Öksüz satırlar (audit satırı budanınca) 'anomaly-ack-orphan' kuralıyla temizlenir. ──
        patch("""
            CREATE TABLE IF NOT EXISTS login_anomaly_ack(
                audit_id BIGINT PRIMARY KEY,
                acked_by VARCHAR(120),
                acked_at VARCHAR(40),
                note VARCHAR(500)
            )
            """);
        // ── Kişisel tercihler (2026-10-02, öneri 23): kullanıcı başına TEK JSON belgesi (favoriler, açılış sekmesi,
        //    kayıtlı görünümler, tarayıcı tercihleri aynası) — UserPreference entity'si; ddl-auto'ya tek başına güvenilmez.
        //    Kullanıcı silinince öksüz satır 'user-preferences-orphan' kuralıyla temizlenir. ──
        patch("""
            CREATE TABLE IF NOT EXISTS user_preferences(
                user_id BIGINT PRIMARY KEY,
                prefs TEXT,
                updated_at VARCHAR(40)
            )
            """);
        // ── Sistem geneli toplu pasife alma kaydı (2026-10-02, kullanıcı kararı): çalıştırma başına TEK satır — kim, ne
        //    zaman, hangi ölçütle, kimleri pasife aldı (user_ids) + kişi başına TERMINATED işareti (markers, geri alma
        //    kuralının kanıtı). UserBulkOperation entity'si; silinmez (RetentionCatalog 'user-bulk-operations', BOUNDED). ──
        patch("""
            CREATE TABLE IF NOT EXISTS user_bulk_operations(
                id BIGSERIAL PRIMARY KEY,
                kind VARCHAR(32) NOT NULL,
                status VARCHAR(16) NOT NULL,
                created_at VARCHAR(30) NOT NULL,
                finished_at VARCHAR(30),
                actor VARCHAR(120),
                actor_id BIGINT,
                criteria_json TEXT,
                note VARCHAR(500),
                user_ids TEXT,
                markers TEXT,
                target_count INTEGER,
                ok_count INTEGER,
                failed_count INTEGER,
                skipped_count INTEGER,
                undone_at VARCHAR(30),
                undone_by VARCHAR(120),
                undone_by_id BIGINT,
                undo_ok_count INTEGER,
                undo_skipped_count INTEGER,
                undo_failed_count INTEGER
            )
            """);
        // ── Sistem Bakım Modu (2026-10-02, kullanıcı kararı): bakım başına TEK satır — pencere, ayarlar, kim/ne zaman,
        //    sayaçlar (kapatılan oturum, engellenen giriş, susturulan bildirim) ve yan iş damgaları. Durum ZAMANDAN türetilir.
        //    SystemMaintenanceWindow entity'si; silinmez (RetentionCatalog 'system-maintenance-windows', BOUNDED). ──
        patch("""
            CREATE TABLE IF NOT EXISTS system_maintenance_windows(
                id BIGSERIAL PRIMARY KEY,
                start_at VARCHAR(30) NOT NULL,
                end_at VARCHAR(30) NOT NULL,
                planned_start_at VARCHAR(30),
                planned_end_at VARCHAR(30),
                warn_minutes INTEGER,
                announce_hours INTEGER,
                mute_notifications BOOLEAN,
                immediate BOOLEAN,
                message_tr VARCHAR(1000),
                message_en VARCHAR(1000),
                contact VARCHAR(300),
                email_all_users BOOLEAN,
                email_team_ids VARCHAR(2000),
                email_corrections BOOLEAN,
                email_on_end BOOLEAN DEFAULT TRUE,
                revision INTEGER,
                created_at VARCHAR(30),
                created_by VARCHAR(120),
                created_by_id BIGINT,
                updated_at VARCHAR(30),
                updated_by VARCHAR(120),
                started_by VARCHAR(120),
                extended_count INTEGER,
                extended_by VARCHAR(120),
                ended_by VARCHAR(120),
                cancelled_at VARCHAR(30),
                cancelled_by VARCHAR(120),
                announce_mail_at VARCHAR(30),
                announce_mail_status VARCHAR(200),
                announce_mail_count INTEGER,
                mailed_revision INTEGER,
                correction_mail_at VARCHAR(30),
                correction_mail_count INTEGER,
                end_mail_at VARCHAR(30),
                end_mail_status VARCHAR(200),
                end_mail_count INTEGER,
                start_logged_at VARCHAR(30),
                end_logged_at VARCHAR(30),
                catch_up_at VARCHAR(30),
                caught_up_count INTEGER,
                jobs_done BOOLEAN DEFAULT FALSE,
                sessions_ended INTEGER DEFAULT 0,
                logins_blocked INTEGER DEFAULT 0,
                notifications_suppressed INTEGER DEFAULT 0
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_smw_end_at ON system_maintenance_windows(end_at)");
        // "Bakım tamamlandı" e-postası (2026-10-02, kullanıcı isteği): pencere başına seçim (varsayılan AÇIK) + tek-kez
        // sahiplenme damgaları. Tablo bu kolonlardan ÖNCE kurulmuş veritabanları için (yeni kurulumda "zaten var" = noop).
        patch("ALTER TABLE system_maintenance_windows ADD COLUMN email_on_end BOOLEAN DEFAULT TRUE");
        patch("ALTER TABLE system_maintenance_windows ADD COLUMN end_mail_at VARCHAR(30)");
        patch("ALTER TABLE system_maintenance_windows ADD COLUMN end_mail_status VARCHAR(200)");
        patch("ALTER TABLE system_maintenance_windows ADD COLUMN end_mail_count INTEGER");
        // Bakımda susturulan alarm bildirimleri — bakım × alarm başına TEK satır (bitişteki telafinin listesi).
        // SystemMaintenanceSuppression entity'si; RetentionCatalog 'system-maintenance-suppressions' (first_at).
        patch("""
            CREATE TABLE IF NOT EXISTS system_maintenance_suppressions(
                id BIGSERIAL PRIMARY KEY,
                window_id BIGINT NOT NULL,
                alert_event_id BIGINT NOT NULL,
                first_trigger VARCHAR(40),
                opening BOOLEAN,
                suppressed_count INTEGER,
                first_at VARCHAR(30),
                last_at VARCHAR(30),
                outcome VARCHAR(20),
                caught_up_at VARCHAR(30),
                CONSTRAINT uq_sms_window_alert UNIQUE (window_id, alert_event_id)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_sms_first_at ON system_maintenance_suppressions(first_at)");
        // Kodla giriş istekleri (2026-10-02, kullanıcı isteği) — istek başına TEK satır; kodun kendisi YOK (yalnız HMAC özeti).
        // LoginOtpChallenge entity'si; RetentionCatalog 'login-otp-challenges' (created_at). Sorgular dizinli ve tek satırlık:
        // IP sınırı (ip, created_at), kullanıcı sınırı / bekleme (username, created_at), başarısız doğrulama (username, last_failed_at).
        patch("""
            CREATE TABLE IF NOT EXISTS login_otp_challenges(
                id VARCHAR(36) PRIMARY KEY,
                username VARCHAR(120) NOT NULL,
                user_id BIGINT,
                channel VARCHAR(10) NOT NULL,
                code_hmac VARCHAR(64) NOT NULL,
                created_at VARCHAR(30) NOT NULL,
                expires_at VARCHAR(30) NOT NULL,
                attempts INTEGER DEFAULT 0,
                max_attempts INTEGER,
                last_failed_at VARCHAR(30),
                consumed_at VARCHAR(30),
                status VARCHAR(20),
                delivery_status VARCHAR(60),
                ip VARCHAR(64),
                user_agent VARCHAR(255)
            )
            """);
        patch("CREATE INDEX IF NOT EXISTS idx_otp_created ON login_otp_challenges(created_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_otp_ip_created ON login_otp_challenges(ip, created_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_otp_user_created ON login_otp_challenges(username, created_at)");
        patch("CREATE INDEX IF NOT EXISTS idx_otp_user_failed ON login_otp_challenges(username, last_failed_at)");
        // Bilinmeyen kullanıcı adının ilerleyici kilidi (2026-10-09) — LoginUnknownLockout / UnknownUserLockoutService.
        patch("CREATE TABLE IF NOT EXISTS login_unknown_lockouts(username_key VARCHAR(100) PRIMARY KEY, lockout_level INTEGER, lockout_until VARCHAR(30), last_lockout_at VARCHAR(30), created_at VARCHAR(30), updated_at VARCHAR(30))");
        // Kanal teknik hata raporu PO onayı bağlantı belirteçleri (2026-10-17, inceleme A2): yeni istek eskileri silmez,
        // "yerine geçti" damgalar — TechErrorApprovalToken.supersededAt (Instant → TIMESTAMP WITH TIME ZONE; NULL = geçerli istek).
        patch("ALTER TABLE tech_error_approval_tokens ADD COLUMN superseded_at TIMESTAMP WITH TIME ZONE");
        // Teknik hata raporu onay bağlantısı postası ulaştı mı (2026-10-18, hatırlatma incelemesi) — TechErrorApprovalToken.mailedAt
        // (Instant → TIMESTAMP WITH TIME ZONE; NULL = bağlantı onaylayıcıya gitmedi, hatırlatma "bağlantınız geçerli" demez).
        patch("ALTER TABLE tech_error_approval_tokens ADD COLUMN mailed_at TIMESTAMP WITH TIME ZONE");
        // Belirteci üreten sürüm mailed_at damgasını izliyor mu (inceleme 2026-10-18) — TechErrorApprovalToken.mailTracked
        // (NULL = sütundan önceki sürüm / eski pod — 20.153–20.156 mailed_at'ı damgalıyordu ama ayırt edilemez: damgasız NULL'da
        // postanın ulaşıp ulaşmadığı bilinmez sayılır, hatırlatma bilerek nötr metin kullanır).
        patch("ALTER TABLE tech_error_approval_tokens ADD COLUMN mail_tracked BOOLEAN");
        // Hatırlatma turunun ulaştığı onaylayıcılar + deneme sayısı (inceleme 2026-10-18) — TechErrorReminder.reachedIds
        // (NULL = kayıt yok; yalnız koşullu bırakma yazar). Varsayılansız nullable kolon: PostgreSQL'de anlık.
        patch("ALTER TABLE tech_error_reminders ADD COLUMN reached_ids VARCHAR(4000)");

        // Kanal başına gönderim günlüğü (2026-10-18, R18 / E22): teknik hata raporu satırlarının kanal / rapor bağı —
        // NotificationLog.techErrorChannelId / techErrorReportId (NULL = bağsız; eski satırlar günlükte görünmez). Varsayılansız
        // nullable kolon PostgreSQL'de anlık (tablo yeniden yazılmaz); sorgu DeferredIndexBuilder kataloğundaki kısmi kanal indeksiyle daralır (adı burada geçmez — kapı).
        patch("ALTER TABLE notification_logs ADD COLUMN tech_error_channel_id BIGINT");
        patch("ALTER TABLE notification_logs ADD COLUMN tech_error_report_id BIGINT");

        // Raporun kopyaladığı şablon sürümü (2026-10-18, D19 — NULL = bilinmiyor; TechErrorReportTemplateVersionBackfill
        // geçmiş olaylarından doldurur) + kanal açılışındaki şablon kaynağı (D17, sürüm geçmişinin ilk satırı).
        patch("ALTER TABLE tech_error_reports ADD COLUMN template_version INTEGER");
        // Kuyruktaki gönderim için zaten push alan kişi (2026-10-18, son inceleme) — TechErrorReport.queuedNotifiedId (NULL = yok).
        // Varsayılansız nullable kolon: PostgreSQL'de anlık.
        patch("ALTER TABLE tech_error_reports ADD COLUMN queued_notified_id BIGINT");
        patch("ALTER TABLE tech_error_template_versions ADD COLUMN source_kind VARCHAR(16)");
        patch("ALTER TABLE tech_error_template_versions ADD COLUMN source_name VARCHAR(200)");
        // Takım şablon kütüphanesi (D17): takım başına EN ÇOK BİR varsayılan — servis takım satırını kilitleyip öncekini
        // düşürür; kısmi tekil indeks PostgreSQL'de ek güvence (H2 kısmi indeksi bilmez → yama sessizce atlanır).
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_tett_one_default ON tech_error_team_templates(team_id) WHERE is_default = true");
        // Sayfa kaynak analizi (2026-10-31): izleme başına TEK çalışan tarama — iki pod aynı anda başlatırsa ikinci INSERT düşer
        // (PostgreSQL kısmi benzersiz indeks; H2'de kısmi indeks yok, servis INSERT sonrası en küçük kimlik kuralıyla eler).
        patch("CREATE UNIQUE INDEX IF NOT EXISTS ux_prs_one_running ON page_resource_scans(monitor_id) WHERE status = 'RUNNING'");
        // Kaynak analizi algoritma 2 (2026-11): yönlendirme sayısı / süresi, algoritma sürümü, iptal bayrağı — PageResourceScan
        // (NULL = eski satır). Varsayılansız nullable kolon: PostgreSQL'de anlık.
        patch("ALTER TABLE page_resource_scans ADD COLUMN redirect_count INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN redirect_ms BIGINT");
        patch("ALTER TABLE page_resource_scans ADD COLUMN algorithm_version INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN cancel_requested BOOLEAN");
        // Kaynak analizi algoritma 3 (2026-11, derin analiz): bayt dökümü, kategori puanları, kapsam (sayfa / site) — NULL = eski
        // satır. Varsayılansız nullable kolon: PostgreSQL'de anlık.
        patch("ALTER TABLE page_resource_scans ADD COLUMN js_bytes BIGINT");
        patch("ALTER TABLE page_resource_scans ADD COLUMN css_bytes BIGINT");
        patch("ALTER TABLE page_resource_scans ADD COLUMN font_bytes BIGINT");
        patch("ALTER TABLE page_resource_scans ADD COLUMN security_score INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN seo_score INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN a11y_score INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN scope VARCHAR(8)");
        patch("ALTER TABLE page_resource_scans ADD COLUMN pages_count INTEGER");
        // Çok sayfalı analizin koşu sırasındaki sayfa ilerlemesi (prs3 G, 2026-11) — NULL = tek sayfa / seçimden önce.
        patch("ALTER TABLE page_resource_scans ADD COLUMN pages_done INTEGER");
        patch("ALTER TABLE page_resource_scans ADD COLUMN pages_total INTEGER");
        // Tüm site taraması (2026-11-15): crawl biçimi ("full") + sürdürme noktası (önceki satırlar, taranan adresler, kuyruk).
        patch("ALTER TABLE page_resource_scans ADD COLUMN site_crawl VARCHAR(10)");
        patch("ALTER TABLE page_resource_scans ADD COLUMN site_checkpoint TEXT");
        // Anomali konusu görselleri (2026-10-18): yuva kimliği iss:<bölüm>:<konu>:<n> 40 karakteri aşabilir (bölüm + konu
        // kimliği 40'ar) — TechErrorReportImage.slotId 120. PostgreSQL'de VARCHAR büyütmek tabloyu yeniden yazmaz.
        patch("ALTER TABLE tech_error_report_images ALTER COLUMN slot_id TYPE VARCHAR(120)");
        // Olay kaydını rapora alma (2026-12-24): "Olay bilgileri" parçalarıyla 13 parçanın CSV'si 60 karakteri aşar
        // (hepsi seçilince ~104) — TechErrorReportIncident.PARTS_COLUMN_LENGTH 400. Büyütmek tabloyu yeniden yazmaz.
        patch("ALTER TABLE tech_error_report_incidents ALTER COLUMN parts TYPE VARCHAR(400)");
        // Nöbet rutini yumuşak silme (2026-12-02): NULL = silinmemiş (eski satırlar). Yalnız hedefli koşullu UPDATE yazar.
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN deleted_at VARCHAR(30)");
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN deleted_by_id BIGINT");
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN deleted_by_name VARCHAR(200)");
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN restored_at VARCHAR(30)");
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN restored_by_name VARCHAR(200)");
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN deleted_ranges TEXT");
        // Nöbet rutini gün kapanışı işareti + borç kalan günler (2026-12-11): NULL = eski satır (son 8 gün taranır).
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN day_closed_through VARCHAR(10)");
        patch("ALTER TABLE oncall_routine_days ADD COLUMN conditions_json VARCHAR(500)");   // nöbet rutini koşul anlık görüntüsü (2026-12-24, N-A)
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN day_close_owed VARCHAR(2000)");
        // Nöbet rutini dönem kapanışı borcu (inceleme 2026-12-11 #5): NULL = borç yok (eski satırlar).
        patch("ALTER TABLE oncall_routine_teams ADD COLUMN period_close_owed VARCHAR(2000)");
        // Nöbet rutini "Kişiye bildir" (2026-12-02): sorunun sorumlusu. NULL = atanmamış (eski satırlar).
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN assignee_id BIGINT");
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN assignee_name VARCHAR(200)");
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN reopened_at VARCHAR(30)");
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN link_kind VARCHAR(10)");
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN link_type VARCHAR(20)");
        patch("ALTER TABLE oncall_routine_problems ADD COLUMN link_ref_id BIGINT");
        // Nöbet rutini aylık raporu: geçici hatada sınırlı yeniden deneme sayacı (2026-12-11 inceleme #3)
        patch("ALTER TABLE oncall_routine_monthly_reports ADD COLUMN attempts INTEGER");
        patch("ALTER TABLE oncall_routine_monthly_reports ADD COLUMN mail_subject VARCHAR(255)");
        // Nöbet rutini vardiyaları ve görev ataması (2026-12-24, N-C): vardiya devralma anahtarı <gün>~<vardiya> 10 karakteri
        // aşar (büyütmek tabloyu yeniden yazmaz); görev satırının o günkü atananı (NULL = şablon varsayılanı, 0 = kimse).
        patch("ALTER TABLE oncall_routine_assignments ALTER COLUMN scope_key TYPE VARCHAR(60)");
        patch("ALTER TABLE oncall_routine_items ADD COLUMN assignee_id BIGINT");
        patch("ALTER TABLE oncall_routine_items ADD COLUMN assignee_name VARCHAR(200)");
        // Nöbet rutini izleme kanıtı (2026-12-25, N-B): görevden "Şimdi kontrol et" kanıtı ve tik anındaki sinyal değerleri.
        patch("ALTER TABLE oncall_routine_items ADD COLUMN evidence_json TEXT");
        patch("ALTER TABLE oncall_routine_items ADD COLUMN signals_json TEXT");
        // Nabız anahtarı yeniden görülebilir (2026-12-25): güncel anahtarın SecretCipher kopyası. NULL = eski anahtar
        // (bir kez yenilenince görülebilir olur); yalnız anahtar CAS'ları yazar.
        patch("ALTER TABLE heartbeat_monitors ADD COLUMN key_enc TEXT");
        // Nabız "çok kısa bitti" (2026-12-25, varsayılan KAPALI): izlemenin en kısa süresi ve olayın yeniden yorum gerekçesi.
        patch("ALTER TABLE heartbeat_monitors ADD COLUMN min_runtime_seconds INTEGER");
        patch("ALTER TABLE heartbeat_events ADD COLUMN reason VARCHAR(32)");

        // ── Filtrelenen alanlara eksik indeksler (2026-10-08 denetimi) — ERTELENMİŞ kurulum ──
        // Büyük, sürekli büyüyen tablolarda (uptime_checks, audit_log, activity_log, alert_events, push / bildirim
        // günlükleri…) CONCURRENTLY bile açılışı dakikalarca bekletebilir: pod bu sürede REFUSING_TRAFFIC, startup probe
        // ~300 sn sonra öldürür → INVALID indeks (IF NOT EXISTS bir daha kurmaz), --atomic sürümü geri alır. Bu yüzden
        // PostgreSQL'de burada HİÇBİR ŞEY kurulmaz; DeferredIndexBuilder pod trafiğe HAZIR olduktan sonra arka planda
        // kurar (runOnStartup). PostgreSQL dışında (H2) taşınabilir yedekler burada normal yama gibi koşar.
        // Büyük tabloya yeni indeksi buraya patch() olarak DEĞİL, DeferredIndexBuilder.CATALOG'a ekleyin.
        deferredIndexes().applyFallbacks(this::patch);

        cleanupFalseDnsChangeFlags();
        cleanupInterceptedCertPins();
        // Ping ondalıklı kayıp onarımı açılış yolunda DEĞİL (2026-10-12): indekssiz tam tarama her açılışta trafik öncesi
        // koşuyordu — rebuildPingRollupsOnce içinde, nişanlı ve kilitli (repairPingDecimalLossRows).
    }

    /**
     * GECMISE DONUK VERI DUZELTMESI — sahte DNS "DEGISTI" damgalari.
     *
     * <p><b>Neden.</b> Cozumleme bir tur basarisiz oldugunda o satirin degeri {@code ""} yaziliyor.
     * Degisiklik tespiti bos kume ile dolu kumeyi AYRIK gorup CHANGED damgasi basiyordu; oysa
     * kayit degismemis, sadece OKUNAMAMISTI. Tek bir gecici hata iki sahte damga birakiyordu
     * (dususte ve kurtulusta). Kok neden kapatildi -- ama gecmis satirlar damgayi tasimaya devam
     * ediyor ve "Degisenler" filtresi/sayaci onlari saymaya devam ederdi.
     *
     * <p><b>Kapsam DAR ve kanitlanabilir:</b> yalnizca taraflardan biri BOS olan satirlar. Yeni
     * {@code detectChange} bu satirlar icin zaten NONE donuyor, yani duzeltme gecmisi GUNCEL
     * mantikla tutarli hale getirir -- hukum degistirmez. Gercek bir degisiklik iki DOLU kume
     * gerektirdiginden bu WHERE hicbir gercek degisikligi silemez.
     *
     * <p>{@code rotated} DOKUNULMAZ: bos tarafla kesisim daima bos olur, yani bos taraf ROTATED
     * uretemez -- temizlenecek bir sey yok.
     *
     * <p>Idempotent: ilk kosudan sonra hicbir satir eslesmez. Alarm tarafina dokunmaz; manuel
     * tetikleme yolu DNS_CHANGED alarmi uretmiyordu (evaluateDnsNow yalniz DNS_FAILURE isler),
     * dolayisiyla temizlenecek sahte alarm YOK.
     */
    /**
     * GEÇMİŞE DÖNÜK VERİ DÜZELTMESİ — ondalıklı paket kaybının yanlış ayrıştırılması (2026-10-12, kullanıcı bildirimi:
     * "paket kaybı %3333").
     *
     * <p><b>Neden.</b> {@link PingCheckerService} kayıp kalıbı yalnız tam sayı arıyordu; iputils "33.3333% packet loss"
     * yazınca noktadan sonraki "3333" kayıp sayıldı → 3333 ≥ 100 → yanıt ALAN hedef "kapalı" yazıldı (hata metni
     * "Yanıt yok (%3333 paket kaybı)", neden ICMP_NO_REPLY). Kök neden ayrıştırıcıda kapatıldı.
     *
     * <p><b>Kapsam DAR ve kanıtlanabilir:</b> yalnız {@code packet_loss > 100} — gerçek bir kayıp 100'ü aşamaz, ve
     * ondalıklı her değer (0 &lt; x &lt; 100) KISMİ kayıptır → güncel kurala göre hedef ayaktaydı. Gerçek oran geri
     * çıkarılamaz ("16.6667" ile "66.6667" aynı "6667"yi bırakır) → kayıp boşaltılır. İdempotent: ilk koşudan sonra hiçbir
     * satır eşleşmez. Alarm geçmişine dokunmaz (açılmış alarmlar kayıt olarak kalır; açık olanı normal uzlaştırma kapatır).
     */
    static final String PING_DECIMAL_LOSS_REPAIR_SQL =
            "UPDATE ping_checks SET up = TRUE, packet_loss = NULL, error = NULL, failure_reason = NULL, failure_detail = NULL "
          + "WHERE packet_loss > 100";

    /** Onarılan satır sayısı; hata → -1 (çağıran nişan yazmaz, iş bir saat sonra yeniden dener). */
    private int repairPingDecimalLossRows() {
        try {
            int fixed = jdbcTemplate.update(PING_DECIMAL_LOSS_REPAIR_SQL);
            if (fixed > 0) log.info("Ping geçmişi onarıldı: {} satır ondalıklı paket kaybı yüzünden yanlışlıkla 'yanıt yok' yazılmıştı", fixed);
            return fixed;
        } catch (Exception e) {
            log.warn("Ping geçmişi onarımı başarısız (bir saat sonra yeniden denenecek): {}", e.getMessage());
            return -1;
        }
    }

    private void cleanupFalseDnsChangeFlags() {
        try {
            int fixed = jdbcTemplate.update(
                    "UPDATE dns_records SET changed = FALSE "
                  + "WHERE changed = TRUE AND (COALESCE(previous_value, '') = '' OR COALESCE(value, '') = '')");
            if (fixed > 0) {
                log.info("Sahte DNS 'değişti' damgası temizlendi: {} satır (bir tarafı boş karşılaştırma)", fixed);
            } else {
                log.debug("Sahte DNS 'değişti' damgası bulunamadı — temiz.");
            }
        } catch (Exception e) {
            // Acilis bu yuzden DURMAZ: kozmetik bir gecmis duzeltmesi, izlemenin kendisi degil.
            log.warn("Sahte DNS 'değişti' temizliği atlandı: {}", e.getMessage());
        }
    }

    /**
     * GEÇMİŞE DÖNÜK VERİ DÜZELTMESİ — araya girmeden doğan sahte sertifika "değişti" damgaları
     * ve kirlenmiş pinler.
     *
     * <p><b>Neden.</b> Otomatik pin (TOFU) farklı bir parmak izi görünce güveni sormadan yeniden
     * sabitliyordu. Bir alan adı geçici olarak yerel modeme çözüldüğünde ({@code CN=192.168.1.1},
     * kendinden imzalı) sistem bunu "sertifika değişti" saydı, modemin parmak izini SABİTLEDİ ve
     * gerçek sertifika döndüğünde İKİNCİ bir sahte damga daha bastı. Kök neden
     * {@code CertificateService.applyAutoPin} güven kapısıyla kapatıldı — ama geçmiş satırlar
     * damgayı taşımaya devam eder ve sağlık listesi kırmızı kalırdı.
     *
     * <p><b>Kapsam DAR ve kanıtlanabilir:</b> yalnız ilgili parmak izinin o domain'de
     * {@code UNTRUSTED} gözlendiği satırlar. Yeni kapı bu gözlemi zaten sabitlemezdi, yani
     * düzeltme geçmişi GÜNCEL mantıkla tutarlı hâle getirir — hüküm değiştirmez. Gerçek bir
     * yenileme iki güvenilir gözlem gerektirdiğinden bu WHERE hiçbir gerçek değişimi silemez.
     *
     * <p>İki ayrı cümle, çünkü iki ayrı hasar var: (1) pin'in KENDİSİ araya giren sertifikadan
     * geliyorsa pin tamamen temizlenir ve bir sonraki temiz kontrolde TOFU yeniden sabitler;
     * (2) yalnız ÖNCEKİ taraf kirliyse pin doğrudur, sahte damga silinir.
     *
     * <p>Idempotent: alanlar NULL'a çekildiği için ilk koşudan sonra hiçbir satır eşleşmez.
     * Hata AÇILIŞI DURDURMAZ — kozmetik bir geçmiş düzeltmesi, izlemenin kendisi değil.
     */
    private void cleanupInterceptedCertPins() {
        try {
            int poisoned = jdbcTemplate.update(
                    "UPDATE latest_checks lc SET pinned_fingerprint = NULL, pinned_at = NULL, "
                  + "previous_fingerprint = NULL, fingerprint_changed_at = NULL "
                  + "WHERE lc.pinned_fingerprint IS NOT NULL AND EXISTS ("
                  + "SELECT 1 FROM certificate_checks cc WHERE cc.domain = lc.domain "
                  + "AND cc.fingerprint = lc.pinned_fingerprint AND cc.trust_status = 'UNTRUSTED')");
            int stamps = jdbcTemplate.update(
                    "UPDATE latest_checks lc SET previous_fingerprint = NULL, fingerprint_changed_at = NULL "
                  + "WHERE lc.fingerprint_changed_at IS NOT NULL AND EXISTS ("
                  + "SELECT 1 FROM certificate_checks cc WHERE cc.domain = lc.domain "
                  + "AND cc.fingerprint = lc.previous_fingerprint AND cc.trust_status = 'UNTRUSTED')");
            if (poisoned > 0 || stamps > 0) {
                log.info("Araya girmeden doğan pin kirliliği temizlendi: {} pin sıfırlandı, {} sahte 'değişti' damgası silindi",
                        poisoned, stamps);
            } else {
                log.debug("Araya girmeden doğan sahte sertifika damgası bulunamadı — temiz.");
            }
        } catch (Exception e) {
            log.warn("Sahte sertifika 'değişti' temizliği atlandı: {}", e.getMessage());
        }
    }

    /**
     * Takımsız (team_id IS NULL) sertifika/kontak varsa yalnız UYARIR — bunlar takım-kapsamlı ekranlarda
     * görünmez. Eskiden bu kayıtlar rastgele "ilk" takıma OTOMATİK atanıyordu (özel bir "varsayılan takım"
     * yoktu; yanlış takıma atama + her açılışta yanıltıcı log riski). Artık atama YOK — yalnız görünürlük
     * uyarısı; öksüz kaydı admin bilinçli olarak elle atar. Salt-okunur (mutasyon yapmaz).
     */
    private void warnOnOrphanedRecords() {
        try {
            Long certs = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM certificate_inventory WHERE team_id IS NULL", Long.class);
            Long contacts = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM escalation_contacts WHERE team_id IS NULL", Long.class);
            long c = certs != null ? certs : 0L;
            long k = contacts != null ? contacts : 0L;
            if (c + k > 0) {
                log.warn("{} takımsız sertifika + {} takımsız kontak var — takım-kapsamlı ekranlarda görünmezler; "
                        + "elle takım atayın.", c, k);
            } else {
                log.debug("Öksüz (takımsız) kayıt yok.");
            }
        } catch (Exception e) {
            log.warn("warnOnOrphanedRecords failed: {}", e.getMessage());
        }
    }


    /**
     * Envanter-türevi port/dns monitörlerinde MÜKERRER kaydı temizler ve tekrarını DB düzeyinde
     * imkânsız kılar.
     *
     * <p>Yarış: {@code GET /monitoring/port} ve {@code /dns} eksik monitörleri istek anında
     * "lazy-provision" ediyor — check-then-act. Tabloda benzersizlik kısıtı olmadığı için 100
     * kullanıcı ekranı aynı anda açtığında aynı domain için N satır oluşabiliyordu; sonrasında o
     * domain N kat kontrol trafiği üretir ve raporlarda çift sayılır.
     *
     * <p>Sıra ÖNEMLİ: önce birleştir, sonra index. Mükerrer varken index kurulmaya çalışılsaydı
     * {@link #patch} istisnayı yutup {@code debug} loglardı (açılış patlamaz ama kısıt da hiç
     * kurulmazdı — sessiz başarısızlık). Bu yüzden sonunda kısıtın gerçekten var olduğu doğrulanır.
     *
     * <p>{@code standalone} monitörler KAPSAM DIŞI: onları kullanıcı elle ekliyor ve aynı hedefi
     * bilinçli olarak farklı ayarlarla iki kez izlemek meşru.
     */
    private void dedupeAndLockMonitorKeys() {
        // port: doğal anahtar (host, port). dns: (domain) — envanter-türevi kayıtlar daima 'A' tipli.
        mergeDuplicates("port_monitors", "port_checks", "x.host = m.host AND x.port = m.port", "host, port");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_pm_host_port ON port_monitors(host, port) "
            + "WHERE standalone IS NOT TRUE");

        mergeDuplicates("dns_monitors", "dns_records", "x.domain = m.domain", "domain");
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_dnsm_domain ON dns_monitors(domain) "
            + "WHERE standalone IS NOT TRUE");

        warnIfIndexMissing("uq_pm_host_port");
        warnIfIndexMissing("uq_dnsm_domain");

        // KULLANICI YOLU (D11): yedi izleme türünde mükerrer koruması YALNIZ uygulama katmanındaydı
        // (existsDuplicate + save, tx'siz) ve tabloların HİÇBİRİNDE karşılık gelen UNIQUE indeks
        // yoktu. "Ekle" düğmesine çift tıklama / ağ tekrarında iki istek existsDuplicate'i aynı
        // anda false okuyup ikisi de yazıyor → aynı takımda aynı hedef için İKİ monitör, iki
        // alarm, iki bildirim. Kıyas: certificate_inventory.domain DB'de unique olduğu için
        // envanter bu yarışa kapalı. İndeks kuralı existsDuplicate'in AYNISIDIR: (takım, LOWER(hedef)).
        //
        // NOT: yukarıdaki port/dns yolundan farklı olarak burada mergeDuplicates ÇAĞRILMIYOR —
        // mevcut mükerrerleri sessizce birleştirmek kullanıcının kasıtlı kayıtlarını yok edebilir.
        // Veri kirliyse CREATE UNIQUE INDEX başarısız olur, warnIfIndexMissing bunu logda söyler
        // ve ops elle temizler; indeks kurulana kadar davranış bugünküyle AYNI kalır (regresyon yok).
        uniqueMonitorTarget("uq_httpm_team_url",    "http_monitors",      "url");
        // ADMIN-3 (2026-10-22): içerik izlemesinde kural (takım, URL, ANAHTAR KELİME) — aynı sayfayı FARKLI kelimeyle izlemek
        // meşrudur (KeywordMonitorRepository.existsDuplicate). Eski (takım, LOWER(url)) indeksi ikinci kelimeyi genel bir 409
        // ile reddediyordu. Yeni indeks önce kurulur; eskisi YALNIZ yenisi varken düşürülür (yarış koruması hiç boşalmaz).
        patch("CREATE UNIQUE INDEX IF NOT EXISTS uq_kwm_team_url_kw ON keyword_monitors(team_id, LOWER(url), LOWER(keyword))");
        if (indexPresent("uq_kwm_team_url_kw")) patch("DROP INDEX IF EXISTS uq_kwm_team_url");
        warnIfIndexMissing("uq_kwm_team_url_kw");
        uniqueMonitorTarget("uq_pagem_team_url",    "page_monitors",      "url");
        uniqueMonitorTarget("uq_psm_team_url",      "pagespeed_monitors", "url");
        uniqueMonitorTarget("uq_domm_team_domain",  "domain_monitors",    "domain");
        uniqueMonitorTarget("uq_pingm_team_host",   "ping_monitors",      "host");
    }

    /** (team_id, LOWER(hedef)) benzersizliği — existsDuplicate kuralının DB karşılığı. */
    private void uniqueMonitorTarget(String indexName, String table, String targetCol) {
        patch("CREATE UNIQUE INDEX IF NOT EXISTS " + indexName
            + " ON " + table + "(team_id, LOWER(" + targetCol + "))");
        warnIfIndexMissing(indexName);
    }

    /**
     * Bir monitör tablosundaki mükerrerleri EN KÜÇÜK id'de birleştirir; çocuk satırlar korunur
     * (kontrol geçmişi silinmez, tutulan monitöre taşınır).
     *
     * @param table       monitör tablosu (dış takma ad daima {@code m})
     * @param childTable  {@code monitor_id} ile bağlı kontrol/kayıt tablosu
     * @param keyMatch    alt sorgu ({@code x}) ile dış satır ({@code m}) arasındaki anahtar eşitliği
     * @param keyCols     doğal anahtar sütunları — yalnız log metni için
     */
    private void mergeDuplicates(String table, String childTable, String keyMatch, String keyCols) {
        // Bu satırın "tutulacak" eşi: aynı anahtardaki en küçük id.
        String keepId = "SELECT min(x.id) FROM " + table + " x WHERE x.standalone IS NOT TRUE AND " + keyMatch;
        String dupFilter = "m.standalone IS NOT TRUE AND m.id > (" + keepId + ")";
        try {
            Integer dupes = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM " + table + " m WHERE " + dupFilter, Integer.class);
            if (dupes == null || dupes == 0) {
                log.debug("{}: mükerrer kayıt yok ({})", table, keyCols);
                return;
            }
            // Kaç satırın etkileneceği SİLMEDEN ÖNCE loglanır — prod verisine dokunuyoruz.
            log.warn("{}: {} mükerrer kayıt bulundu ({}) — en küçük id'de birleştiriliyor", table, dupes, keyCols);

            int moved = jdbcTemplate.update(
                    "UPDATE " + childTable + " c SET monitor_id = k.keep_id FROM ("
                  + "  SELECT m.id AS dup_id, (" + keepId + ") AS keep_id"
                  + "    FROM " + table + " m WHERE " + dupFilter
                  + ") k WHERE c.monitor_id = k.dup_id");

            int deleted = jdbcTemplate.update("DELETE FROM " + table + " m WHERE " + dupFilter);
            log.warn("{}: {} çocuk satır taşındı, {} mükerrer monitör silindi", table, moved, deleted);
        } catch (Exception e) {
            // Birleştirme başarısızsa index de kurulamaz; warnIfIndexMissing bunu görünür kılar.
            log.warn("{}: mükerrer birleştirme başarısız ({}) — benzersizlik kısıtı KURULAMAYABİLİR",
                    table, e.getMessage());
        }
    }

    /** İndeks katalogda var mı (PostgreSQL). Okunamazsa (H2 / hata) false — çağıran düşürme gibi geri alınamaz adımı atlar. */
    private boolean indexPresent(String indexName) {
        try {
            Integer n = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_indexes WHERE lower(indexname) = lower(?)", Integer.class, indexName);
            return n != null && n > 0;
        } catch (Exception e) {
            log.debug("{} varlığı okunamadı (PostgreSQL değil?): {}", indexName, e.getMessage());
            return false;
        }
    }

    /** Kısıt gerçekten kuruldu mu? {@link #patch} istisnayı yuttuğu için sessiz başarısızlık olmasın. */
    private void warnIfIndexMissing(String indexName) {
        try {
            Integer n = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_indexes WHERE lower(indexname) = lower(?)", Integer.class, indexName);
            if (n == null || n == 0) {
                log.warn("⚠ Benzersizlik kısıtı {} KURULAMADI — mükerrer monitör yarışı hâlâ mümkün", indexName);
            }
        } catch (Exception e) {
            log.debug("{} kontrolü yapılamadı (PostgreSQL değil?): {}", indexName, e.getMessage());
        }
    }

    /**
     * Idempotent şema/veri yaması — {@link com.sitemonitor.service.schema.SchemaPatchRunner#patch} (davranış aynı:
     * kolon/tablo varsa atla, hata açılışı durdurmaz; 2026-10-01'den beri gerçek hatalar WARN + sayaç).
     */
    private void patch(String ddl) {
        patchRunner().patch(ddl);
    }

    private com.sitemonitor.service.schema.SchemaPatchRunner schemaPatchRunner;

    private com.sitemonitor.service.schema.SchemaPatchRunner patchRunner() {
        if (schemaPatchRunner == null) schemaPatchRunner = new com.sitemonitor.service.schema.SchemaPatchRunner(jdbcTemplate);
        return schemaPatchRunner;
    }

    private com.sitemonitor.service.schema.DeferredIndexBuilder deferredIndexBuilder;

    /** Açılışı bekletmeyen indeksler (2026-10-08): H2'de yedekler senkron, PostgreSQL'de hazır olduktan sonra arka planda. */
    private com.sitemonitor.service.schema.DeferredIndexBuilder deferredIndexes() {
        if (deferredIndexBuilder == null) {
            deferredIndexBuilder = new com.sitemonitor.service.schema.DeferredIndexBuilder(jdbcTemplate);
        }
        return deferredIndexBuilder;
    }

    // ── Cron'lu işlerin ifadeleri — annotation ve küme tur kaydı (cronRoundDue) AYNI sabiti okur ──────────
    static final String CRON_CA_PIN_REFRESH = "${site.monitor.trust.auto-pin.refresh-cron:0 20 3 * * *}";
    static final String CRON_DOMAIN_EXPIRY_REFRESH = "${site.monitor.scheduler.domain-expiry-refresh-cron:0 15 4 * * *}";
    static final String CRON_NIGHTLY_CLEANUP = "${" + RetentionCatalog.CLEANUP_CRON_KEY + ":" + RetentionCatalog.CLEANUP_CRON_DEFAULT + "}";
    static final String CRON_WEEKLY_REPORT_REMINDER = "${site.monitor.weekly-report.reminder-cron:0 0 9 ? * FRI}";
    static final String CRON_ISSUE_REPORT_DIGEST = "${site.monitor.issue-reports.digest-cron:0 0 9 * * *}";
    static final String CRON_WEEKLY_AVAILABILITY = "${site.monitor.weekly-availability.cron:0 0 10 ? * MON}";
    static final String CRON_CRITICAL_DOMAIN = "${site.monitor.domain.critical-check-cron:0 0 16 * * *}";
    private static final String ZONE_IST = "Europe/Istanbul";

    /**
     * Toplu ağ kesintisi oranına giren hata sayısı: {@code status=error} ve sınıfı {@code DNS} / {@code NETWORK} olan sonuçlar —
     * bağlanmadan önce DNS'te ÇÖZÜLEMEYEN alan adları HARİÇ ({@link CertificateCheckerService#UNRESOLVABLE_HOST}, son inceleme
     * 2026-10-22): kaldırılmış / yanlış yazılmış host gerçek bir bulgudur, çıkış kesintisi değil; 20.165.0'da BLOCKED olarak
     * zaten sayılmıyordu. Bağlantı sırasında çözülemeyen (UnknownHost) sonuçlar eskisi gibi sayılır.
     */
    static long networkErrorCount(List<Map<String, Object>> results) {
        if (results == null) return 0;
        return results.stream()
                .filter(r -> r != null && "error".equals(r.get("status")))
                .filter(r -> !Boolean.TRUE.equals(r.get(CertificateCheckerService.UNRESOLVABLE_HOST)))
                .map(r -> r.get("error_class"))
                .filter(c -> "DNS".equals(c) || "NETWORK".equals(c))
                .count();
    }

    /**
     * Toplu kesinti kuralının taban satırları (S1 inceleme H1): YALNIZ sıklaştırmayla tura eklenen alan adları çıkarılır —
     * kural kendi aralığıyla vadesi gelen satırlar üzerinden karar verir. Küme boşsa listenin kendisi (bugünkü davranış).
     */
    static List<Map<String, Object>> outageBaseOf(List<Map<String, Object>> results, Set<String> excluded) {
        if (results == null) return List.of();
        if (excluded == null || excluded.isEmpty()) return results;
        return results.stream().filter(r -> r == null || !excluded.contains(r.get("domain"))).toList();
    }

    /** Full sweep: runs at the top of every hour (configurable via site.monitor.scheduler.cron). */
    @Scheduled(cron = "${site.monitor.scheduler.cron:0 0 * * * *}")
    public void scheduledHourlyCheck() {
        String cron = (sweepCron == null || sweepCron.isBlank()) ? "0 0 * * * *" : sweepCron;   // nextCertificateSweepAt ile aynı
        // R3-1 3e (2026-10-23): gövde yan iş koşucusunda; tarama lideri başka canlı pod varken tetiği erteler — ertelenen
        // denemede bu saatin turu başka pod'da alındıysa kilide HİÇ dokunmaz (60 sn bekleme / "kilit alınamadı" yok).
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("cert-hourly", true, "cert-hourly", cron, null, null,
                () -> scheduledHourlyCheckNow(cron)));
    }

    /** Saatlik turun gövdesi (bugünkü {@link #scheduledHourlyCheck} — kilit, tur, tarama aynen). */
    private void scheduledHourlyCheckNow(String cron) {
        // Küme tur kaydı (2026-10-09): bu saatlik tetik tek pod'da koşar. Kilit ("cert-check") yalnız çakışmayı
        // engelliyordu; geç tetiklenen pod (dolu zamanlayıcı havuzu) aynı saatin turunu bitmişken yeniden başlatabiliyordu.
        // Elle "Şimdi kontrol et" (runCheck) bu kayda bakmaz.
        // Önce kilit, SONRA tur (2026-10-21, çok pod R1-A, MP-15): eskiden tur kaydı önce tüketiliyor, ardından "cert-check"
        // kilidi başka pod'un 5 dk'lık bayat taramasında olduğu için alınamıyordu → o saatin turu kümede hiç koşmuyordu.
        // Bayat taramalar kısa sürer; kilit en çok HOURLY_LOCK_WAIT_MS boyunca yeniden denenir. Alınamazsa tur TÜKETİLMEZ.
        LockTicket lock = acquireCertCheckForHourly();
        if (lock == null) {
            log.info("Hourly scheduled check — cert-check kilidi {} sn içinde alınamadı (başka tarama sürüyor), tur tüketilmedi [instance={}]",
                    hourlyLockWaitMs / 1000, INSTANCE_ID);
            return;
        }
        boolean handedOff = false;
        try {
            if (!cronRoundDue("cert-hourly", cron, null)) {
                logSkipInfo("Hourly scheduled check — bu saatin turu başka pod'da koştu, atlanıyor [instance={}]", INSTANCE_ID);
                return;
            }
            log.info("Hourly scheduled check triggered [instance={}]", INSTANCE_ID);
            // Alan başına sıklık: vadesi gelmeyenler bu turda atlanır (elle runCheck() hepsini koşturur).
            SweepPlan plan = scheduledSweepPlan(loadDomainsFromInventory(), true);
            List<Map<String, Object>> due = plan.due();
            if (due.isEmpty()) {
                log.warn("Hourly check: no domain due (inventory empty or all on longer intervals) — skipping");
            } else {
                handedOff = true;
                // Yalnız sıklaştırmayla eklenen satırlar toplu kesinti oranına girmez (S1 inceleme H1)
                runCheckForDomains(due, true, lock, com.sitemonitor.service.health.ClusterHealthStore.KIND_HOURLY,
                        plan.tightenedOnly());   // kilidi o bırakır
            }
        } finally {
            if (!handedOff) releaseLock(lock);
        }
        // Elle yüklenen sertifikalar (2026-10-06): ağ turundan SONRA, ayrı adım + ayrı kilit (çevrim-dışı).
        runManualCertificateStep(true, null);
    }

    /** Saatlik turun "cert-check" kilidini bekleme tavanı (ms) ve deneme aralığı (ms) — testler kısaltır. */
    private long hourlyLockWaitMs = 60_000L;
    private long hourlyLockRetryMs = 5_000L;

    /** Saatlik tur: "cert-check" kilidini en çok {@link #hourlyLockWaitMs} boyunca dener; kapanış başlarsa bırakır. */
    private LockTicket acquireCertCheckForHourly() {
        long deadline = System.nanoTime() + Math.max(0L, hourlyLockWaitMs) * 1_000_000L;
        while (true) {
            LockTicket t = acquireLock("cert-check", lockTtlMinutes);
            if (t != null) return t;
            if (startupCheckStopped || System.nanoTime() >= deadline || hourlyLockRetryMs <= 0) return null;
            try {
                Thread.sleep(Math.min(hourlyLockRetryMs, Math.max(1L, (deadline - System.nanoTime()) / 1_000_000L)));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** Stale sweep: checks domains not checked within stale-minutes (configurable). */
    @Scheduled(fixedDelayString = "${site.monitor.scheduler.stale-check-interval-ms:300000}",
               initialDelayString = "${site.monitor.scheduler.stale-check-interval-ms:300000}")
    public void checkStaleInventory() {
        // Küme turu (2026-10-21, çok pod R1-A, MP-02): bayat süpürmesi her pod'da 5 dk'da bir koşuyordu (liderliğe bağlı
        // değil); N pod → N kat tetik ve uzun bir saatlik turla çakışma. Artık aralık başına kümede bir tur (iki aşamalı:
        // yarıda kalırsa koşu kirası dolunca yeniden). Sertifika taramaları liderliğe BAĞLANMAZ (yük lidere yığılmasın).
        if (!roundMayBeDue("cert-stale", staleCheckIntervalMs)) return;
        // R3-1 3e: lider, turu son 2 aralıkta başka pod aldıysa bırakır; gövde (tur sahiplenmesi dahil) yan iş koşucusunda.
        if (leaderYieldsRound("cert-stale", staleCheckIntervalMs)) return;
        // FX-SIDE #1: sabit gecikmeli — koşucu gövdeyi bu pod'daki son bitişten en erken bir aralık sonra başlatır (tek pod'da
        // kadans 20.167.0'daki gibi "bitiş + 5 dk"; tık gövdeyi koşucuya verip hemen döndüğü için aksi hâlde "tık + 5 dk" olurdu).
        runSideJob(com.sitemonitor.service.schedule.SideJob.fixedDelay("cert-stale", staleCheckIntervalMs,
                this::checkStaleInventoryClaimed));
    }

    /** Bayat süpürmesinin gövdesi: iki aşamalı tur + tarama (bugünkü {@link #checkStaleInventory} gövdesi aynen). */
    private void checkStaleInventoryClaimed() {
        if (!claimRound("cert-stale", staleCheckIntervalMs)) return;
        boolean done = false;
        try {
            checkStaleInventoryRound();
            done = true;
        } finally {
            finishSideRound("cert-stale", done);   // FX-SIDE #4: normal biten tur tamamlanma damgası bırakır (lider bırakma kanıtı)
        }
    }

    /** Bayat süpürmesinin küme tur aralığı (ms) — {@code @Scheduled} ile aynı ayar. */
    @Value("${site.monitor.scheduler.stale-check-interval-ms:300000}")
    private long staleCheckIntervalMs = 300_000L;

    private void checkStaleInventoryRound() {
        int staleMin = appSettings.getInt("site.monitor.scheduler.stale-minutes", staleMinutes);
        String cutoff = ISO.format(Instant.now().minus(staleMin, ChronoUnit.MINUTES));
        // Dar okuma (2026-12-25 inceleme): yalnız alan adları — tam LatestCheck satırları değil.
        Set<String> freshDomains = new HashSet<>(latestCheckRepo.findDomainsCheckedSince(cutoff));

        // 2026-09-12: alan başına sıklık — 65 dk'dır kontrol edilmeyen GÜNLÜK alan bayat DEĞİLDİR; aynı
        // süzgeç (dueForScheduledSweep) uygulanmazsa saatlik süpürmenin atladığı alanı 5 dk sonra stale
        // süpürmesi yakalar ve sıklık ayarı hiç çalışmaz. Satırlar artık loadDomainsFromInventory'den gelir
        // (alan başına timeout_seconds de taşınır — önceden stale süpürmesi onu düşürüyordu).
        // Sıklaştırma (S1 madde 2) bayat turda UYGULANMAZ (allowTighten=false, S1 inceleme H1): bayat tur 5 dk'da bir küçük
        // bir alt küme koşar; yalnız sıklaştırmayla seçilen kalıcı hatalı satırlar onu doldurup toplu ağ kesintisi oranını
        // aşıyor (sahte kesinti kaydı + yönetici postası, turun yeni alarmları bastırılıyor) ve ek sorgu atıyordu.
        List<Map<String, Object>> staleDomains = dueForScheduledSweep(loadDomainsFromInventory().stream()
                .filter(row -> !freshDomains.contains((String) row.get("domain")))
                .toList(), false);

        if (staleDomains.isEmpty()) {
            log.debug("Stale sweep: all active domains are fresh");
        } else {
            log.info("Stale sweep: {} domain(s) not checked in {} min", staleDomains.size(), staleMin);
            runCheckForDomains(staleDomains, false, null, com.sitemonitor.service.health.ClusterHealthStore.KIND_STALE);   // stale alt-küme → evict etme, 300 sn TTL tazelesin
        }
        // Elle yüklenen sertifikalardan bayat olanlar (2026-10-06) — aynı tazelik + sıklık süzgeci, ayrı adım.
        runManualCertificateStep(true, freshDomains);
    }

    /**
     * Gece 03:30 (Europe/Istanbul implicit — backend ISO timestamp'i UTC tutuyor
     * ama cron Spring TaskScheduler'a göre çalışır) eski log/geçmiş kayıtlarını siler.
     * Bellek/disk şişmesini önlemek için:
     *   - audit_log         → 180 gün üstü
     *   - notification_logs → 90 gün üstü
     *   - sql_query_history → 30 gün üstü
     *   - uptime_checks / certificate_checks / port_checks → 180 gün üstü (yüksek hacimli
     *     zaman serisi; daha önce HİÇ temizlenmiyordu — sınırsız büyüyordu)
     *   - dns_records → 180 gün üstü, ANCAK her monitör için en yeni (MAX(id)) satır korunur;
     *     yoksa baseline silinince sonraki kontrol sahte "değişti" üretir.
     * Tüm zaman serisi tablolarında checked_at index'li → DELETE verimli.
     * Bulk DELETE → tek transaction, kısa süreli.
     */
    /**
     * Gece 03:20 — bitişine ≤7 gün kalan (veya geçmiş) otomatik pinlenmiş CA'ları sunucudan yeniden
     * çekip gerekiyorsa döndürür ({@link CaAutoPinService#refreshExpiringPins}). PKIX trust anchor
     * geçerliliğini kontrol etmediğinden süresi dolan pin handshake'i düşürmeyebilir — proaktif
     * yenileme asıl mekanizmadır; kontrol-anı lazy re-pin yedektir.
     */
    @Scheduled(cron = CRON_CA_PIN_REFRESH, zone = ZONE_IST)
    public void runCaPinRefresh() {
        if (!caAutoPinService.isEnabled()) return;
        // R3-1 3e: lider başka canlı pod varken tetiği erteler (kısa iş — koşucuya taşınmaz).
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("ca-pin-refresh", false, "ca-pin-refresh",
                CRON_CA_PIN_REFRESH, ZONE_IST, null, this::runCaPinRefreshNow));
    }

    private void runCaPinRefreshNow() {
        if (!tryAcquireSchedulerLock("ca-pin-refresh", sweepLockTtlMinutes)) {
            logSkip("CA pin refresh skipped — lock held by another instance");
            return;
        }
        try {
            if (!cronRoundDue("ca-pin-refresh", CRON_CA_PIN_REFRESH, ZONE_IST, true)) {   // yalnız süresi yaklaşanı döndürür
                logSkip("CA pin refresh — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            int rotated = caAutoPinService.refreshExpiringPins();
            if (rotated > 0) log.info("CA pin refresh: {} pin yenilendi", rotated);
        } catch (Exception e) {
            log.warn("CA pin refresh failed: {}", e.getMessage());
        } finally {
            releaseSchedulerLock("ca-pin-refresh");
        }
    }

    /**
     * Günlük 04:15 IST — envanterin {@code domain_expiry} cache'ini RDAP/WHOIS'ten tazeler
     * ({@link DomainExpiryRefreshService#refreshAll}). Bu kolon eskiden yalnız elle "Alan Adı Tanılama"
     * ile yazılıyordu; haftalık rapor onu okuduğundan domain yenilenince bayat kalıyordu. Cuma ~09:00
     * raporundan önce çalışır → rapor güncel gün sayısını gösterir. HA: yalnız bir pod çalıştırır.
     */
    @Scheduled(cron = CRON_DOMAIN_EXPIRY_REFRESH, zone = ZONE_IST)
    public void runDomainExpiryRefresh() {
        if (!appSettings.getBoolean("site.monitor.scheduler.domain-expiry-refresh.enabled", true)) return;
        // R3-1 3e: RDAP / WHOIS ile bütün kayıtlı alan adları — lider erteler, gövde yan iş koşucusunda.
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("domain-expiry-refresh", true, "domain-expiry-refresh",
                CRON_DOMAIN_EXPIRY_REFRESH, ZONE_IST, null, this::runDomainExpiryRefreshNow));
    }

    private void runDomainExpiryRefreshNow() {
        if (!tryAcquireSchedulerLock("domain-expiry-refresh", sweepLockTtlMinutes)) {
            logSkip("Domain-expiry refresh skipped — lock held by another instance");
            return;
        }
        try {
            if (!cronRoundDue("domain-expiry-refresh", CRON_DOMAIN_EXPIRY_REFRESH, ZONE_IST)) {
                logSkip("Domain-expiry refresh — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            int n = domainExpiryRefreshService.refreshAll();
            if (n > 0) log.info("Domain-expiry refresh: {} registrable domain tazelendi", n);
        } catch (Exception e) {
            log.warn("Domain-expiry refresh failed: {}", e.getMessage());
        } finally {
            releaseSchedulerLock("domain-expiry-refresh");
        }
    }

    // zone ZORUNLU: konteynerde JVM saat dilimi GMT. Zone'suz bırakıldığında bu iş 03:30 GMT'de,
    // yani 06:30 İstanbul'da — mesai başlangıcında — koşuyordu; oysa niyet sessiz gece penceresi.
    // Kardeş günlük işlerin (auto-pin 03:20, domain-expiry 04:15, digest 09:00 …) hepsi zaten
    // Europe/Istanbul'a sabitli; bu tek istisnaydı. İfade RetentionCatalog'dan gelir (tek kaynak).
    @Scheduled(cron = CRON_NIGHTLY_CLEANUP, zone = RetentionCatalog.CLEANUP_ZONE)
    public void cleanupOldLogs() {
        // R3-1 3e: saatler süren iş — lider erteler (bu gecenin turu başka pod'da alındıysa ertelenen deneme koşmaz), gövde
        // yan iş koşucusunda (kapanışta onShutdown iş kilitlerinden ÖNCE durdurur).
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("nightly-cleanup", true, "nightly-cleanup",
                CRON_NIGHTLY_CLEANUP, RetentionCatalog.CLEANUP_ZONE, null, this::cleanupOldLogsNow));
    }

    private void cleanupOldLogsNow() {
        // HA: prod çok-replikalı (master overlay 3 pod). Kilit olmadan 3 pod aynı anda batch-DELETE +
        // rollup ON CONFLICT koşar → kilit çekişmesi/deadlock riski + 3× boşa iş. Yalnız BİR pod çalışsın.
        // TTL 60dk: batch silme (tablo başına 10dk cap) tüm tabloları için normal gecede fazlasıyla yeter.
        // Kilit meşgulse (2026-10-23, çok pod R2b — R2a inceleme isteği): yöneticinin "Şimdi çalıştır"ı (POST
        // /api/admin/retention/run) AYNI kilidi tutuyorsa gece işi (rollup + temizlik + budama) o gece hiç koşmuyordu.
        // Kilit 30 sn'de bir, en çok 15 dk yeniden denenir — bu gecenin turu başka pod'da zaten sahiplenildiyse beklenmez.
        // Bıraktığı TUTUŞTUR (LockTicket), ad değil.
        LockTicket lock = acquireNightlyCleanupLock();
        if (lock == null) return;
        try {
            // Küme tur kaydı (2026-10-09): kilit bırakıldıktan sonra geç tetiklenen pod aynı gecenin işini yinelemesin.
            if (!cronRoundDue("nightly-cleanup", CRON_NIGHTLY_CLEANUP, RetentionCatalog.CLEANUP_ZONE)) {
                logSkip("Gece temizlik/rollup — bu gecenin turu başka pod'da koştu, atlanıyor");
                return;
            }
            // ÖNCE rollup (ham kontrol serilerini özete al) — SONRA purge. Böylece ham kısa
            // retention'la silinse de uzun-dönem trend monitor_check_daily'de, olayın SAATİ ise
            // monitor_check_hourly'de korunur.
            rollupDailyStats();
            rollupHourlyStats();

            // NOT (2026-09): audit_log silinmeden önce JSONL'e arşivleme KALDIRILDI.
            // Arşiv `logs/audit-archive/*.jsonl` altına, yani `/app` içindeki konteyner yazılabilir
            // katmanına yazılıyordu; pod'da mount edilmiş volume yalnız /tmp ve /var/log ve ikisi de
            // emptyDir. Yani dosyalar bir sonraki yeniden başlatmaya kadar yaşıyordu — bu proje
            // günde birkaç kez sürüm çıkarıyor, dolayısıyla arşiv pratikte her rollout'ta
            // sıfırlanıyordu. DB'den silme ise kalıcıydı: "arşivlendi" diyen bir adım, gerçekte
            // kaydı kaybettiriyordu. Kullanıcı kararı: silinecek bir kaydı JSONL'e çevirip
            // saklamayalım. Saklama süresi artık YALNIZ site.monitor.audit.retention-days ile
            // yönetilir; daha uzun tutulması gerekiyorsa o değer büyütülür.
            // ── Temizlik: bildirimsel RetentionCatalog üzerinden ───────────────────────────────
            RetentionService.RunResult run = retentionService.runCleanup();

            if (run.holdActive()) {
                auditService.recordSystemEvent("RETENTION_HOLD_ACTIVE", "RETENTION", "cleanup",
                        "{\"skipped_policies\":" + run.items().size() + "}");
            } else {
                int auditDeleted = run.items().stream()
                        .filter(i -> "audit-log".equals(i.policyId())).mapToInt(RetentionService.ItemResult::rows)
                        .findFirst().orElse(0);
                // Retention/purge job'ın kendisi de denetlenir (silme sonrası → yeni zincir ucuna yazılır).
                auditService.recordSystemEvent("AUDIT_RETENTION_PURGE", "AUDIT_LOG", "cleanup",
                        "{\"deleted\":" + auditDeleted
                                + ",\"total_rows\":" + run.totalRows() + ",\"failed\":" + run.failedCount() + "}");
            }

            // In-memory: silinen monitörlerin checkDue anahtarları birikmesin (uzun uptime sızıntısı).
            // Küme zamanlama tablosu da aynı canlı kümeyle budanır (2026-10-09; tur satırları korunur).
            java.util.Set<String> liveMonitorKeys = collectLiveMonitorKeys();
            int pruned = pruneMonitorCheckState(liveMonitorKeys);
            int prunedSchedule = pruneClusterSchedule(liveMonitorKeys);
            log.info("Gece temizliği: {} politika, {} satır, {} hata, {} ms · checkState anahtarı={} · zamanlama satırı={}{}",
                    run.items().size(), run.totalRows(), run.failedCount(), run.durationMs(),
                    pruned, prunedSchedule, run.holdActive() ? " · LEGAL HOLD AKTİF" : "");
        } catch (Exception e) {
            log.warn("Nightly cleanup failed: {}", e.getMessage());
        } finally {
            releaseLock(lock);
        }
    }

    /** Gece temizliği kilidinin yeniden deneme aralığı ve toplam bekleme tavanı (ms) — testler kısaltır. */
    private long nightlyLockRetryMs = 30_000L;
    private long nightlyLockWaitMs = 15L * 60 * 1000;
    /** Bekleme dilimi (ms): kapanış her dilimde denetlenir — uzun bir uyku kapanışı geciktirmesin. */
    private long nightlyLockSliceMs = 1_000L;

    /**
     * Gece temizliği kilidi: alınamazsa {@link #nightlyLockRetryMs}'de bir, en çok {@link #nightlyLockWaitMs} boyunca yeniden
     * dener. Vazgeçer: bu gecenin turu başka pod'da sahiplenildiyse (normal gece — kazanan pod koşuyor), kapanış başladıysa,
     * süre dolduysa (WARN). Bekleme sınırlıdır ve dilimlidir (kapanışta en çok bir dilim gecikir).
     */
    LockTicket acquireNightlyCleanupLock() {
        long deadline = System.nanoTime() + Math.max(0L, nightlyLockWaitMs) * 1_000_000L;
        int attempts = 0;
        while (true) {
            LockTicket t = acquireLock("nightly-cleanup", 60);
            if (t != null) {
                if (attempts > 0) log.info("Gece temizlik/rollup — kilit {}. denemede alındı [instance={}]", attempts + 1, INSTANCE_ID);
                return t;
            }
            attempts++;
            if (stopping()) return null;
            if (nightlyRoundClaimedElsewhere()) {
                logSkip("Gece temizlik/rollup — bu gecenin turu başka pod'da sahiplenildi, atlanıyor");
                return null;
            }
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0 || nightlyLockRetryMs <= 0) {
                log.warn("Gece temizlik/rollup — 'nightly-cleanup' kilidi {} dk boyunca başka işteydi (yöneticinin 'Şimdi çalıştır'ı?), "
                        + "bu gece atlandı; sonraki gece telafi eder [instance={}]", Math.max(1L, nightlyLockWaitMs / 60_000L), INSTANCE_ID);
                return null;
            }
            if (attempts == 1) logSkip("Gece temizlik/rollup — lock başka pod'da, yeniden denenecek");
            if (!sleepUnlessStopping(Math.min(nightlyLockRetryMs, remainingMs))) return null;
        }
    }

    /** Bu gecenin cron turu ({@code round:nightly-cleanup}) zaten sahiplenilmiş mi (vadesi ileride). Okunamazsa false (dene). */
    private boolean nightlyRoundClaimedElsewhere() {
        if (clusterSchedule == null) return false;
        try {
            List<Long> rows = jdbcTemplate.queryForList("SELECT next_due_at FROM monitor_check_schedule WHERE monitor_key = ?",
                    Long.class, ROUND_KEY_PREFIX + "nightly-cleanup");
            return !rows.isEmpty() && rows.get(0) != null && rows.get(0) > scheduleClock.getAsLong();
        } catch (Exception e) {
            return false;
        }
    }

    /** {@code ms} kadar dilim dilim uyur; kapanış başlarsa ya da kesilirse false. */
    private boolean sleepUnlessStopping(long ms) {
        long end = System.nanoTime() + Math.max(0L, ms) * 1_000_000L;
        while (true) {
            if (stopping()) return false;
            long left = (end - System.nanoTime()) / 1_000_000L;
            if (left <= 0) return true;
            try {
                Thread.sleep(Math.max(1L, Math.min(left, Math.max(1L, nightlyLockSliceMs))));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * "Başka pod'da, atlanıyor" günlüğü (2026-10-23, çok pod R2b): üretim DEBUG koşuyor; bu satırlar her takipçi tıkında
     * (~35 iş) yazılıp günlüğü dolduruyordu. Aynı satır saatte en çok BİR kez özgün düzeyinde, aradakiler TRACE.
     */
    static final long SKIP_LOG_INTERVAL_MS = 60L * 60 * 1000;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> skipLogAt = new java.util.concurrent.ConcurrentHashMap<>();

    void logSkip(String message, Object... args) {
        logSkip(false, message, args);
    }

    void logSkipInfo(String message, Object... args) {
        logSkip(true, message, args);
    }

    private void logSkip(boolean info, String message, Object... args) {
        long now = System.currentTimeMillis();
        boolean[] first = {false};
        String key = args != null && args.length > 0 ? message + "|" + args[0] : message;
        skipLogAt.compute(key, (k, last) -> {
            if (last == null || now - last >= SKIP_LOG_INTERVAL_MS) { first[0] = true; return now; }
            return last;
        });
        if (!first[0]) log.trace(message, args);
        else if (info) log.info(message, args);
        else log.debug(message, args);
    }

    // NOT: safeDelete / safeDeleteBatched buradan KALDIRILDI (2026-08). Silme mantığı artık
    // RetentionService içinde, RetentionCatalog'daki bildirimsel politikalardan üretiliyor.

    // NOT (2026-09): rotateAuditArchive KALDIRILDI — arşiv dosyası üretilmediği için döndürülecek
    // bir dosya da yok. Bkz. yukarıdaki gece temizliği notu.

    /**
     * Günlük ROLLUP: son {@code lookback-days} TAMAMLANMIŞ günü ham kontrol serilerinden
     * {@code monitor_check_daily}'ye aggregate eder (idempotent upsert → gün tekrar hesaplanınca üzerine
     * yazar; kısa app-kapalılığı boşluklarını da self-heal eder). Purge'den ÖNCE çağrılır → ham silinse
     * de trend kalır. Postgres native (ON CONFLICT); H2'de patch/test bunu çalıştırmaz.
     */
    void rollupDailyStats() {
        try {
            int lookback = Math.max(1, appSettings.getInt("site.monitor.rollup.lookback-days", 3));
            Instant todayStartI = Instant.now().truncatedTo(ChronoUnit.DAYS);
            String to   = ISO.format(todayStartI);                                  // bugünün başı (dahil değil)
            String from = ISO.format(todayStartI.minus(lookback, ChronoUnit.DAYS)); // son N tam gün
            int p  = rollupUpsert("PORT",    "port_checks",     "open", "response_ms", from, to);
            int pg = rollupUpsert("PING",    "ping_checks",     "up",   "rtt_ms",      from, to);
            int k  = rollupUpsert("KEYWORD", "keyword_results", "ok",   "response_ms", from, to);
            int h  = rollupUpsert("HTTP",    "http_checks",     "ok",   "response_ms", from, to);
            int pi = rollupUpsert("PAGE",    "page_checks",     "ok",   "response_ms", from, to);
            int sc = rollupUpsert("SCRIPTED", "scripted_checks", "ok",  "duration_ms", from, to);
            int ps = rollupUpsert("PAGESPEED", "pagespeed_checks", "ok", "response_ms", from, to);
            // Veritabanı sorgusu: ok = sorgu ÇALIŞTI (eşik ihlali kesinti değildir, SLA'yı düşürmez); süre = sorgu süresi.
            int dq = rollupUpsert("DBQUERY", "dbquery_checks", "ok", "duration_ms", from, to);
            int u  = rollupUptime(from, to);
            log.info("Daily rollup: port={}, ping={}, keyword={}, http={}, page={}, scripted={}, pagespeed={}, dbquery={}, uptime={} ({} → {})",
                    p, pg, k, h, pi, sc, ps, dq, u, from, to);
        } catch (Exception e) {
            log.warn("Daily rollup failed: {}", e.getMessage());
        }
    }

    /**
     * SAATLİK rollup: aynı huni, kova genişliği 13 karakter ({@code YYYY-MM-DDTHH}).
     *
     * <p>Neden gerekli: ham seri kısaltıldığında (ör. 180g → 90g) günlük özet "o gün %97,4"
     * demeye devam eder ama kesintinin SAATİNİ kaybeder. Saatlik kova bu boşluğu doldurur ve
     * maliyeti ihmal edilebilir (100 monitör × 24 satır/gün ≈ ham serinin %1,7'si).
     * Kısaltma, bu katman doğrulanmadan YAPILMAZ ({@code RollupConsistencyTest}).
     */
    void rollupHourlyStats() {
        try {
            int lookback = Math.max(1, appSettings.getInt("site.monitor.rollup.lookback-days", 3));
            Instant todayStartI = Instant.now().truncatedTo(ChronoUnit.DAYS);
            String to   = ISO.format(todayStartI.plus(1, ChronoUnit.DAYS));            // bugün dahil
            String from = ISO.format(todayStartI.minus(lookback, ChronoUnit.DAYS));
            int n = rollupAllTypes(HOURLY_TABLE, HOURLY_COL, 13, from, to);
            log.info("Saatlik rollup: {} kova ({} → {})", n, from, to);
        } catch (Exception e) {
            log.warn("Saatlik rollup başarısız: {}", e.getMessage());
        }
    }

    /**
     * Saatlik kovaları GERİYE DÖNÜK doldurur — ham seri hâlâ elde olduğu için tüm saklama
     * penceresi tek seferde kurtarılabilir. Bu sayede "saatlik veri birikene kadar bekle"
     * ön koşulu ortadan kalkar: kısaltmadan önce çözünürlük zaten yedeklenmiş olur.
     * Upsert idempotenttir → tekrar çalıştırmak güvenlidir.
     *
     * @param days kaç gün geriye gidilecek
     * @return yazılan/güncellenen kova sayısı
     */
    public int backfillHourlyRollup(int days) {
        int d = Math.max(1, Math.min(days, 3650));
        String to   = ISO.format(Instant.now().plus(1, ChronoUnit.DAYS));
        String from = ISO.format(Instant.now().minus(d, ChronoUnit.DAYS));
        int n = rollupAllTypes(HOURLY_TABLE, HOURLY_COL, 13, from, to);
        log.info("Saatlik rollup geriye-doldurma: {} kova ({} gün: {} → {})", n, d, from, to);
        return n;
    }

    static final String HOURLY_TABLE = "monitor_check_hourly";
    static final String HOURLY_COL = "hour_bucket";

    /**
     * İzleme-kimlikli özet türleri: tür, ham tablo, "ayakta" kolonu, süre kolonu (H paketi 2026-11-26: tek liste —
     * saatlik / günlük özet ve tek seferlik yeniden hesap ({@code AvailabilityRollupRecompute}) aynı listeyi okur).
     * Durum İzleme (UPTIME, alan adı anahtarlı) ayrı SQL'le ({@link #uptimeUpsertSql}) özetlenir.
     */
    record RollupType(String type, String table, String upCol, String respCol) {}

    static final List<RollupType> ROLLUP_TYPES = List.of(
            new RollupType("PORT",      "port_checks",      "open", "response_ms"),
            new RollupType("PING",      "ping_checks",      "up",   "rtt_ms"),
            new RollupType("KEYWORD",   "keyword_results",  "ok",   "response_ms"),
            new RollupType("HTTP",      "http_checks",      "ok",   "response_ms"),
            new RollupType("PAGE",      "page_checks",      "ok",   "response_ms"),
            new RollupType("SCRIPTED",  "scripted_checks",  "ok",   "duration_ms"),
            new RollupType("PAGESPEED", "pagespeed_checks", "ok",   "response_ms"),
            new RollupType("DBQUERY",   "dbquery_checks",   "ok",   "duration_ms"));

    /** Sekiz izleme-kimlikli türü (Port, Ping, Keyword, HTTP, Sayfa, Sentetik, Sayfa Hızı, DB sorgusu) + Durum İzleme'yi
     *  (UPTIME, alan adı anahtarlı) tek kova genişliğiyle hedef tabloya yazar; toplam satır döner. */
    private int rollupAllTypes(String target, String bucketCol, int len, String from, String to) {
        int total = 0;
        for (RollupType t : ROLLUP_TYPES) {
            total += Math.max(0, rollupInto(target, bucketCol, len, t.type(), t.table(), t.upCol(), t.respCol(), from, to));
        }
        total += Math.max(0, rollupUptimeInto(target, bucketCol, len, from, to));
        return total;
    }

    /**
     * Ping özet yeniden hesabının nişanı (değişirse iş yeniden koşar; idempotent, zararsız). "-v2" (2026-10-12): ilk sürüm
     * geçici bir bağlantı hatasında veritabanı türünü "PostgreSQL değil" sayıp işi yapmadan nişan yazabiliyordu — o
     * ortamlarda iş bir kez daha (onarımla birlikte) koşsun.
     */
    static final String PING_ROLLUP_REBUILD_KEY = "2026-10-12-ping-rollup-rebuild-v2";

    /** Ping yeniden hesabının kilit süresi (dk) — tüm seriyi haftalık dilimlerle yeniden özetlemek varsayılan 10 dk'yı aşabilir. */
    static final int PING_ROLLUP_REBUILD_LOCK_MINUTES = 120;

    /**
     * Yeniden deneme tavanı (pod başına, inceleme 4): kalıcı bir hatada iş saatte bir bütün seriyi sonsuza dek yeniden
     * özetlemesin. Tavanda bir kez ERROR yazılır ve bu pod denemeyi bırakır (pod yeniden başlayınca ya da başka pod dener).
     */
    static final int PING_ROLLUP_REBUILD_MAX_ATTEMPTS = 24;
    private final java.util.concurrent.atomic.AtomicInteger pingRebuildFailures = new java.util.concurrent.atomic.AtomicInteger();
    /** Son başarılı haftalık dilimin sonu (pod başına) — yeniden deneme baştan değil, yarıda kalan dilimden sürer (upsert idempotent). */
    private volatile Instant pingRebuildResumeFrom;

    /**
     * TEK SEFERLİK (2026-10-12): ondalıklı paket kaybı hatasının (20.123.0'da onarılan) yanlış "kapalı" saydığı ping satırları
     * günlük / saatlik özetlerde hâlâ duruyordu — gece rollup'ı yalnız son {@code lookback-days} günü yeniler. Bu iş önce
     * satırları onarır ({@code packet_loss > 100}), sonra ping serisinin tamamını haftalık dilimlerle yeniden özetler
     * (idempotent upsert). Açılış yolunda değil: açılıştan 5 dk sonra, kendi kilidi ({@value #PING_ROLLUP_REBUILD_LOCK_MINUTES}
     * dk) altında; nişan kilit İÇİNDE yeniden okunur (başka pod bitirdiyse tekrar koşmaz) ve yalnız onarım + TÜM dilimler
     * başarılıysa yazılır — yarıda kalırsa bir saat sonra yeniden denenir. Veritabanı türü OKUNAMAZSA karar verilmez
     * (eskiden geçici bağlantı hatası "PostgreSQL değil" sayılıp nişan yazılıyor, iş kalıcı olarak atlanıyordu). PostgreSQL
     * dışında (H2) özet işi yok; onarım koşar, nişan yazılır.
     */
    @Scheduled(initialDelayString = "${site.monitor.ping-rollup-rebuild.initial-delay-ms:300000}",
               fixedDelay = PING_ROLLUP_REBUILD_TICK_MS)
    public void rebuildPingRollupsOnce() {
        if (pingRebuildFailures.get() >= PING_ROLLUP_REBUILD_MAX_ATTEMPTS) return;   // bu pod denemeyi bıraktı (bir kez ERROR)
        if (pingRollupRebuildDone()) return;
        // R3-1 3e: lider, başka canlı pod varken en çok 2 ardışık saat bırakır (sonra kendisi koşar); gövde koşucuda.
        if (leaderSkipsPingRebuild()) return;
        // FX-SIDE #1: sabit gecikmeli — tek pod'da yeniden deneme kadansı 20.167.0'daki gibi "bitiş + 1 saat".
        runSideJob(com.sitemonitor.service.schedule.SideJob.fixedDelay("ping-rollup-rebuild", PING_ROLLUP_REBUILD_TICK_MS,
                this::rebuildPingRollupsUnderLock));
    }

    /** Ping özet yeniden hesabının tık aralığı (ms, {@code @Scheduled(fixedDelay)} ve yan iş gecikmesi aynı sabit). */
    static final long PING_ROLLUP_REBUILD_TICK_MS = 3_600_000L;

    private void rebuildPingRollupsUnderLock() {
        if (!tryAcquireSchedulerLock("ping-rollup-rebuild", PING_ROLLUP_REBUILD_LOCK_MINUTES)) {
            logSkip("ping-rollup-rebuild — kilit başka pod'da, atlanıyor");
            return;
        }
        try {
            if (rebuildPingRollupsLocked()) pingRebuildFailures.set(0);
            else notePingRebuildFailure();
        } catch (Exception e) {
            log.warn("Ping özet yeniden hesabı başarısız (bir saat sonra yeniden denenecek): {}", e.toString());
            notePingRebuildFailure();
        } finally {
            releaseSchedulerLock("ping-rollup-rebuild");
        }
    }

    private void notePingRebuildFailure() {
        int n = pingRebuildFailures.incrementAndGet();
        if (n == PING_ROLLUP_REBUILD_MAX_ATTEMPTS) {
            log.error("Ping özet yeniden hesabı {} denemede tamamlanamadı — bu pod yeniden denemeyi bırakıyor (nişan yazılmadı; "
                    + "pod yeniden başlayınca ya da başka pod yeniden dener)", n);
        }
    }

    /** Nişan yazılmış mı; okunamazsa "evet" (iş bu tur koşmaz, sonraki tur yeniden bakar). */
    private boolean pingRollupRebuildDone() {
        try {
            jdbcTemplate.execute(StandaloneMonitorDeletionBackfill.MARKERS_DDL);
            Integer done = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM schema_patch_markers WHERE patch_key = ?",
                    Integer.class, PING_ROLLUP_REBUILD_KEY);
            return done != null && done > 0;
        } catch (Exception e) {
            log.debug("Ping özet yeniden hesabı nişanı okunamadı: {}", e.getMessage());
            return true;
        }
    }

    /** {@code true}: iş bitti (ya da başka pod bitirmiş); {@code false}: yarıda kaldı, yeniden denenecek. */
    private boolean rebuildPingRollupsLocked() {
        if (pingRollupRebuildDone()) return true;                  // kilidi beklerken başka pod bitirmiş olabilir
        Boolean pg = com.sitemonitor.service.schema.DeferredIndexBuilder.postgresOrNull(jdbcTemplate.getDataSource());
        if (pg == null) {
            log.warn("Ping özet yeniden hesabı: veritabanı türü okunamadı — bir saat sonra yeniden denenecek");
            return false;
        }
        int repaired = repairPingDecimalLossRows();
        if (repaired < 0) return false;
        int written = 0;
        if (pg) {
            String oldest = jdbcTemplate.queryForObject("SELECT MIN(checked_at) FROM ping_checks", String.class);
            if (oldest != null && oldest.length() >= 10) {
                Instant todayStart = Instant.now().truncatedTo(ChronoUnit.DAYS);
                // En eski ham gün saklama budamasıyla YARIM kalmıştır: o günün (ve saatlerinin) özeti eksik sayılarla
                // ezilmesin (içindeki bir kesinti özetten kaybolurdu) — ilk TAM günden başlanır, o günün özeti olduğu gibi kalır.
                Instant from = java.time.LocalDate.parse(oldest.substring(0, 10)).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                Instant resume = pingRebuildResumeFrom;
                if (resume != null && resume.isAfter(from)) from = resume;   // önceki denemenin bitirdiği dilimler yinelenmez
                for (Instant s = from; s.isBefore(todayStart.plus(1, ChronoUnit.DAYS)); s = s.plus(7, ChronoUnit.DAYS)) {
                    Instant e = s.plus(7, ChronoUnit.DAYS);
                    String f = ISO.format(s);
                    // Günlük özet yalnız TAMAMLANMIŞ günler (bugün gece rollup'ının işi); saatlik bugün dahil.
                    if (s.isBefore(todayStart)) {
                        int d = rollupInto("monitor_check_daily", "day", 10, "PING", "ping_checks", "up", "rtt_ms", f,
                                ISO.format(e.isAfter(todayStart) ? todayStart : e));
                        if (d < 0) { log.warn("Ping günlük özet yeniden hesabı yarıda kaldı ({}) — bir saat sonra yeniden denenecek", f); return false; }
                        written += d;
                    }
                    int h = rollupInto(HOURLY_TABLE, HOURLY_COL, 13, "PING", "ping_checks", "up", "rtt_ms", f, ISO.format(e));
                    if (h < 0) { log.warn("Ping saatlik özet yeniden hesabı yarıda kaldı ({}) — bir saat sonra yeniden denenecek", f); return false; }
                    written += h;
                    pingRebuildResumeFrom = e;
                }
            }
        }
        try {
            jdbcTemplate.update("INSERT INTO schema_patch_markers (patch_key, applied_at, rows_affected) VALUES (?, ?, ?)",
                    PING_ROLLUP_REBUILD_KEY, ISO.format(Instant.now()), written);
            log.info("Ping özetleri tüm seriden yeniden hesaplandı ({} kova, {} satır onarıldı) — tek seferlik iş tamam",
                    written, repaired);
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            log.debug("Ping özet yeniden hesabı nişanı başka pod tarafından yazılmış");
        }
        pingRebuildResumeFrom = null;
        return true;
    }

    // monitor_id-anahtarlı tipler (boolean up-kolonu). table/upCol/respCol yalnız KOD-kontrollü (injection yok).
    private int rollupUpsert(String type, String table, String upCol, String respCol, String from, String to) {
        return rollupInto("monitor_check_daily", "day", 10, type, table, upCol, respCol, from, to);
    }

    /** Ortak upsert hunisi — yalnız hedef tablo ve kova genişliği değişir (günlük 10, saatlik 13). */
    private int rollupInto(String targetTable, String bucketCol, int len, String type, String table,
                           String upCol, String respCol, String from, String to) {
        String sql = upsertSql(targetTable, bucketCol, len, type, table, upCol, respCol);
        try { return jdbcTemplate.update(sql, from, to); }
        catch (Exception e) { log.warn("Rollup {} ({}) failed: {}", type, targetTable, e.getMessage()); return -1; }
    }

    /** SQL üretimi ayrı: günlük ve saatlik yolun BİRE BİR aynı olduğunu test doğrudan kanıtlayabilsin
     *  (tek fark hedef tablo, kova kolonu ve kova genişliği). Tablo/kolon adları yalnız KOD-kontrollü.
     *  H paketi (2026-11-26, rapor B1 / B2): yalnız erişilebilirliğe SAYILAN satırlar özetlenir — elle tetik, teyit /
     *  kurtarma yeniden kontrolü ve ICMP'nin ölçemediği ping satırı çıkar ({@link AvailabilityRows}, kart SLA ile aynı). */
    static String upsertSql(String target, String bucketCol, int len, String type, String table,
                            String upCol, String respCol) {
        // R1 (2026-12-03): bakım sayaçları (maint_checks / maint_up) her zaman yazılır — ayar OKUYUCUDA karar verir
        // (açıkken toplamdan düşülür, kapalıyken okunmaz). Sayılan süzgecin içindeki bakım satırlarını sayar.
        String maint = AvailabilityRows.inMaintenance(table);
        String maintCols = maint == null ? "" : ", maint_checks, maint_up";
        String maintSel = maint == null ? "" : ", sum(CASE WHEN " + maint + " THEN 1 ELSE 0 END), "
            + "sum(CASE WHEN " + maint + " AND " + upCol + " THEN 1 ELSE 0 END)";
        String maintSet = maint == null ? "" : ", maint_checks = EXCLUDED.maint_checks, maint_up = EXCLUDED.maint_up";
        return "INSERT INTO " + target + " (monitor_type, monitor_key, " + bucketCol + ", total_checks, up_checks, avg_response_ms, max_response_ms" + maintCols + ") "
            + "SELECT '" + type + "', CAST(monitor_id AS varchar), substr(checked_at,1," + len + "), "
            + "count(*), sum(CASE WHEN " + upCol + " THEN 1 ELSE 0 END), "
            + "CAST(round(avg(" + respCol + ")) AS int), max(" + respCol + ")" + maintSel + " "
            + "FROM " + table + " WHERE checked_at >= ? AND checked_at < ?" + AvailabilityRows.andCounted(table) + " "
            + "GROUP BY monitor_id, substr(checked_at,1," + len + ") "
            + "ON CONFLICT (monitor_type, monitor_key, " + bucketCol + ") DO UPDATE SET "
            + "total_checks = EXCLUDED.total_checks, up_checks = EXCLUDED.up_checks, "
            + "avg_response_ms = EXCLUDED.avg_response_ms, max_response_ms = EXCLUDED.max_response_ms" + maintSet;
    }

    /**
     * R1 (2026-12-03): kontrol satırının planlı bakım işareti — hedef (alarm anahtarı: url / host / alan adı / ad) şu an bir
     * bakım penceresindeyse TRUE, değilse null (yalnız TRUE yazılır; eski satır ve bakım dışı satır NULL). Kural alarm
     * bastırmasıyla AYNI ({@link MaintenanceService#isUnderMaintenance}: "tüm izlemeler" penceresi dahil). Bellek-içi O(1);
     * hata işareti yazmaz (satır yine yazılır) — bakım hesabı ayar açıkken {@link AvailabilityRows} ile okunur.
     */
    Boolean maintenanceMark(String key) {
        try {
            return maintenanceService != null && key != null && !key.isBlank() && maintenanceService.isUnderMaintenance(key)
                    ? Boolean.TRUE : null;
        } catch (RuntimeException e) {
            log.debug("Bakım işareti okunamadı ({}): {}", SecretMask.logUrl(key), e.getClass().getSimpleName());
            return null;
        }
    }

    // Uptime: domain-anahtarlı, up = status='up', maintenance hariç.
    private int rollupUptime(String from, String to) {
        return rollupUptimeInto("monitor_check_daily", "day", 10, from, to);
    }

    private int rollupUptimeInto(String targetTable, String bucketCol, int len, String from, String to) {
        String sql = uptimeUpsertSql(targetTable, bucketCol, len);
        try { return jdbcTemplate.update(sql, from, to); }
        catch (Exception e) { log.warn("Rollup UPTIME ({}) failed: {}", targetTable, e.getMessage()); return -1; }
    }

    static String uptimeUpsertSql(String target, String bucketCol, int len) {
        return "INSERT INTO " + target + " (monitor_type, monitor_key, " + bucketCol + ", total_checks, up_checks, avg_response_ms, max_response_ms) "
            + "SELECT 'UPTIME', domain, substr(checked_at,1," + len + "), "
            + "count(*), sum(CASE WHEN status = 'up' THEN 1 ELSE 0 END), "
            + "CAST(round(avg(response_ms)) AS int), max(response_ms) "
            + "FROM uptime_checks WHERE checked_at >= ? AND checked_at < ? AND (maintenance = false OR maintenance IS NULL)"
            + AvailabilityRows.andCounted("uptime_checks") + " "   // H paketi: teyit / kurtarma satırı sayılmaz (rapor B2)
            + "GROUP BY domain, substr(checked_at,1," + len + ") "
            + "ON CONFLICT (monitor_type, monitor_key, " + bucketCol + ") DO UPDATE SET "
            + "total_checks = EXCLUDED.total_checks, up_checks = EXCLUDED.up_checks, "
            + "avg_response_ms = EXCLUDED.avg_response_ms, max_response_ms = EXCLUDED.max_response_ms";
    }

    // NOT (2026-09): archiveAuditBeforePurge + AUDIT_ARCHIVE_BATCH KALDIRILDI.
    // Silinecek denetim kaydini JSONL'e cevirip saklamiyoruz: yazilan dosya kalici olmayan
    // konteyner katmanindaydi (mount edilmis volume'lar yalniz /tmp ve /var/log, ikisi de
    // emptyDir), yani her rollout'ta kayboluyordu. "Arsivlendi" diyen bir adimin ardindan
    // satirlari KALICI olarak silmek, kaydi korumak degil kaybetmekti. Saklama suresi artik
    // yalniz site.monitor.audit.retention-days ile yonetilir.

    /**
     * Her Cuma 09:00 Europe/Istanbul — o anki ISO haftası raporunu henüz onaya
     * göndermemiş aktif SY takımlarına hatırlatma maili. HA: scheduler_lock ile
     * yalnız bir pod gönderir (TTL = cert-check ile aynı lock-ttl).
     */
    @Scheduled(cron = CRON_WEEKLY_REPORT_REMINDER, zone = ZONE_IST)
    public void scheduledWeeklyReportReminder() {
        // R3-1 3e: lider erteler (kısa iş — koşucuya taşınmaz).
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("weekly-report-reminder", false, "weekly-report-reminder",
                CRON_WEEKLY_REPORT_REMINDER, ZONE_IST, null, this::scheduledWeeklyReportReminderNow));
    }

    private void scheduledWeeklyReportReminderNow() {
        if (!tryAcquireSchedulerLock("weekly-report-reminder", lockTtlMinutes)) {
            logSkip("Haftalık rapor hatırlatması — lock başka pod'da, atlanıyor");
            return;
        }
        try {
            // Küme tur kaydı (2026-10-09): kilit bırakılınca geç tetiklenen pod hatırlatmayı İKİNCİ kez göndermesin.
            if (!cronRoundDue("weekly-report-reminder", CRON_WEEKLY_REPORT_REMINDER, ZONE_IST)) {
                logSkip("Haftalık rapor hatırlatması — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            weeklyReportReminderService.sendFridayReminders(true);   // yalnız son giriş gününde gönderir
        } catch (Exception e) {
            log.error("Haftalık rapor cuma hatırlatması başarısız: {}", e.getMessage(), e);
        } finally {
            releaseSchedulerLock("weekly-report-reminder");
        }
    }

    // Sorun bildirimleri günlük özeti — ALAN-enjeksiyon (bilinçli): SchedulerServiceTest manuel
    // kurucuyu kullanır; kurucu imzasını değiştirmemek için. Cron null-guard'lıdır.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LoginIssueMailService loginIssueMailService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.LoginIssueReportRepository loginIssueReportRepo;

    /**
     * Her gün 09:00 Europe/Istanbul — {@code site.monitor.issue-reports.daily-digest} AÇIKKEN
     * son 24 saatin USER_REPORT sorun bildirimlerini tek özet mailde Sistem Yöneticisi'ne gönderir
     * (tekil mailler o modda bilinçli atlanır — IssueReportController). HA: scheduler_lock.
     */
    @Scheduled(cron = CRON_ISSUE_REPORT_DIGEST, zone = ZONE_IST)
    public void scheduledIssueReportDigest() {
        if (!appSettings.getBoolean("site.monitor.issue-reports.daily-digest", false)) return;
        if (loginIssueMailService == null || loginIssueReportRepo == null) return;   // manuel-kurulum güvenlik ağı
        // R3-1 3e: lider erteler (kısa iş — koşucuya taşınmaz).
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("issue-report-digest", false, "issue-report-digest",
                CRON_ISSUE_REPORT_DIGEST, ZONE_IST, null, this::scheduledIssueReportDigestNow));
    }

    private void scheduledIssueReportDigestNow() {
        if (!tryAcquireSchedulerLock("issue-report-digest", lockTtlMinutes)) {
            logSkip("Sorun bildirimi özeti — lock başka pod'da, atlanıyor");
            return;
        }
        try {
            if (!cronRoundDue("issue-report-digest", CRON_ISSUE_REPORT_DIGEST, ZONE_IST)) {   // çift özet maili yok
                logSkip("Sorun bildirimi özeti — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            String adminEmail = appSettings.getString("site.monitor.system-admin.email", "");
            if (adminEmail == null || adminEmail.isBlank()) return;
            String since = ISO.format(Instant.now().minus(24, ChronoUnit.HOURS));
            var reports = loginIssueReportRepo
                    .findBySourceAndReportedAtGreaterThanEqualOrderByReportedAtDesc("USER_REPORT", since);
            if (reports.isEmpty()) return;
            List<Map<String, String>> items = new ArrayList<>();
            for (var r : reports) {
                String msg = r.getMessage() != null ? r.getMessage().strip().replaceAll("\\s+", " ") : "";
                items.add(Map.of(
                        "refCode", LoginIssueService.refCode(r),
                        "username", r.getUsername() != null ? r.getUsername() : "—",
                        "summary", msg.length() > 80 ? msg.substring(0, 80) + "…" : msg));
            }
            loginIssueMailService.dispatchDigest(adminEmail, items, "Son 24 saat");
        } catch (Exception e) {
            log.error("Sorun bildirimi günlük özeti başarısız: {}", e.getMessage(), e);
        } finally {
            releaseSchedulerLock("issue-report-digest");
        }
    }

    /**
     * Her Pazartesi 10:00 Europe/Istanbul — sertifika sahibi her aktif takıma, sahip olduğu
     * domainlerin geçen tam haftaya (Pzt–Paz) ait erişilebilirlik (availability) özeti maili.
     * Kesinti olsun olmasın gider. HA: scheduler_lock ile yalnız bir pod gönderir.
     */
    @Scheduled(cron = CRON_WEEKLY_AVAILABILITY, zone = ZONE_IST)
    public void scheduledWeeklyAvailabilityReport() {
        // R3-1 3e: lider erteler; gövde (takım başına rapor + posta) yan iş koşucusunda.
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("weekly-availability", true, "weekly-availability",
                CRON_WEEKLY_AVAILABILITY, ZONE_IST, null, this::scheduledWeeklyAvailabilityReportNow));
    }

    private void scheduledWeeklyAvailabilityReportNow() {
        if (!tryAcquireSchedulerLock("weekly-availability", lockTtlMinutes)) {
            logSkip("Haftalık erişilebilirlik raporu — lock başka pod'da, atlanıyor");
            return;
        }
        try {
            // takım × hafta sahiplenmesi (uk_wal_team_week) çift postayı önler → kayıt hatasında da koşar (CORE-2)
            if (!cronRoundDue("weekly-availability", CRON_WEEKLY_AVAILABILITY, ZONE_IST, true)) {   // çift rapor maili yok
                logSkip("Haftalık erişilebilirlik raporu — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            weeklyAvailabilityReportService.sendWeeklyReports(false);
        } catch (Exception e) {
            log.error("Haftalık erişilebilirlik raporu başarısız: {}", e.getMessage(), e);
        } finally {
            releaseSchedulerLock("weekly-availability");
        }
    }

    /** Haftalık erişilebilirlik yakalamasının saatlik tiki (İstanbul; dakika 25) — yalnız tetik gününde iş yapar. */
    static final String CRON_WEEKLY_AVAILABILITY_CATCHUP = "${site.monitor.weekly-availability.catchup-cron:0 25 * * * *}";
    /** Yakalama tetikten en erken bu kadar sonra (asıl koşu bitmiş olsun) koşar. */
    static final long WEEKLY_AVAILABILITY_CATCHUP_DELAY_MS = 20L * 60_000L;
    /** Yakalama turunun küme penceresi ({@code round:weekly-availability-catchup}; ad kalıcı — G6). */
    static final long WEEKLY_AVAILABILITY_CATCHUP_ROUND_MS = 50L * 60_000L;

    /**
     * Haftalık erişilebilirlik YAKALAMASI (2026-10-22, çok pod inceleme CORE-2 / F5): Pazartesi koşusu yarıda kalırsa
     * (SIGKILL, kapanışta yarıda kesilen takım döngüsü, tur kaydının geçici hatası) sahiplenilmemiş takımlar hiçbir satır ve
     * {@code notification_logs} izi olmadan o hafta raporsuz kalıyordu; bir sonraki koşu başka haftanındır. Tetik gününün
     * (cron {@link #CRON_WEEKLY_AVAILABILITY}, İstanbul) tetikten {@link #WEEKLY_AVAILABILITY_CATCHUP_DELAY_MS} sonrasından gün
     * sonuna dek saatte bir: yalnız bu haftanın SATIRI OLMAYAN takımlarına gönderir
     * ({@code WeeklyAvailabilityReportService.sendMissingWeeklyReports}). Asıl koşuyla aynı kilit (o sürerken atlanır),
     * kendi küme turu; takım × hafta sahiplenmesi çift postayı önler.
     */
    @Scheduled(cron = CRON_WEEKLY_AVAILABILITY_CATCHUP, zone = ZONE_IST)
    public void scheduledWeeklyAvailabilityCatchUp() {
        if (!weeklyAvailabilityCatchUpWindow(scheduleClock.getAsLong())) return;
        // R3-1 3e: lider erteler (bu saatin yakalama turu başka pod'da alındıysa ertelenen deneme koşmaz); gövde koşucuda.
        runSideJob(com.sitemonitor.service.schedule.SideJob.cron("weekly-availability-catchup", true, "weekly-availability-catchup",
                CRON_WEEKLY_AVAILABILITY_CATCHUP, ZONE_IST, null, this::scheduledWeeklyAvailabilityCatchUpNow));
    }

    private void scheduledWeeklyAvailabilityCatchUpNow() {
        if (!tryAcquireSchedulerLock("weekly-availability", lockTtlMinutes)) {
            logSkip("Haftalık erişilebilirlik yakalaması — asıl koşu / başka pod sürüyor, atlanıyor");
            return;
        }
        try {
            if (!roundDue("weekly-availability-catchup", WEEKLY_AVAILABILITY_CATCHUP_ROUND_MS)) return;
            var r = weeklyAvailabilityReportService.sendMissingWeeklyReports();
            if (r != null && r.sent() > 0) {
                log.warn("Haftalık erişilebilirlik yakalaması: asıl koşuda gönderilmemiş {} takıma rapor gönderildi", r.sent());
            }
        } catch (Exception e) {
            log.error("Haftalık erişilebilirlik yakalaması başarısız (sonraki saat yeniden dener): {}", e.getMessage(), e);
        } finally {
            releaseSchedulerLock("weekly-availability");
        }
    }

    /**
     * Yakalama penceresi: haftalık cron'un son 24 saat içindeki tetiği (İstanbul) en az {@link #WEEKLY_AVAILABILITY_CATCHUP_DELAY_MS}
     * önce geçti ve bugün o tetiğin günü. Cron çözülemezse false (asıl iş zaten kendi cron'uyla koşar).
     */
    boolean weeklyAvailabilityCatchUpWindow(long nowMs) {
        try {
            var expr = org.springframework.scheduling.support.CronExpression.parse(resolvePlaceholder(CRON_WEEKLY_AVAILABILITY));
            java.time.ZoneId ist = java.time.ZoneId.of(ZONE_IST);
            java.time.ZonedDateTime now = Instant.ofEpochMilli(nowMs).atZone(ist);
            // Son 24 saatteki EN SON tetik (haftalık cron'da en çok bir tane; sık cron'a çevrilmişse sınırlı tarama).
            java.time.ZonedDateTime trigger = null;
            java.time.ZonedDateTime t = expr.next(now.minusHours(24));
            for (int i = 0; t != null && !t.isAfter(now) && i < 48; i++) {
                trigger = t;
                t = expr.next(t);
            }
            if (trigger == null) return false;
            if (!trigger.toLocalDate().equals(now.toLocalDate())) return false;
            return nowMs - trigger.toInstant().toEpochMilli() >= WEEKLY_AVAILABILITY_CATCHUP_DELAY_MS;
        } catch (Exception e) {
            log.debug("Haftalık erişilebilirlik yakalama penceresi hesaplanamadı: {}", e.toString());
            return false;
        }
    }

    /**
     * Dağıtık kilit altında iş çalıştırır — cron'u {@code @Scheduled} yerine DİNAMİK tetikleyiciyle
     * kurulan görevler için ({@code CertInventoryReportScheduling}). Kilit başka pod'daysa iş atlanır.
     */
    /**
     * Kilit alınabildiyse işi çalıştırır ve sonucunu döner; kilit başka pod'daysa {@code Optional.empty()} (çağıran "zaten
     * çalışıyor" der). {@link #runWithSchedulerLock}'tan farkı: istisna YUTULMAZ, çağırana gider — elle tetiklenen işler
     * (2026-10-11, gizli anahtar yeniden şifreleme) sonucu ekranda gösterir. İş null dönmemeli.
     */
    public <T> java.util.Optional<T> callWithSchedulerLock(String lockName, java.util.function.Supplier<T> task) {
        return callWithLockTicket(acquireLock(lockName, lockTtlMinutes), task);
    }

    /**
     * {@link #callWithSchedulerLock(String, java.util.function.Supplier)} + açık kilit süresi (2026-10-21, çok pod R1-A):
     * yenilenen kilitte TTL yalnız "pod ölürse iş en geç ne zaman başka pod'a geçer" demektir (ör. izleyici 2 dk — ölen pod'un
     * kilidi dış ucu 503'e düşürecek kadar beklemesin). Kilit servisi yoksa dakikaya yuvarlanır.
     */
    public <T> java.util.Optional<T> callWithSchedulerLock(String lockName, java.time.Duration ttl, java.util.function.Supplier<T> task) {
        return callWithLockTicket(acquireLock(lockName, ttl), task);
    }

    private <T> java.util.Optional<T> callWithLockTicket(LockTicket lock, java.util.function.Supplier<T> task) {
        if (lock == null) return java.util.Optional.empty();
        try {
            return java.util.Optional.ofNullable(task.get());
        } finally {
            releaseLock(lock);
        }
    }

    public void runWithSchedulerLock(String lockName, Runnable task) {
        LockTicket lock = acquireLock(lockName, lockTtlMinutes);
        if (lock == null) {
            logSkip("{} — lock başka pod'da, atlanıyor", lockName);
            return;
        }
        try {
            task.run();
        } catch (Exception e) {
            log.error("{} başarısız: {}", lockName, e.getMessage(), e);
        } finally {
            releaseLock(lock);
        }
    }

    /**
     * Başarısız-login anomali taraması — 10 dk'da bir (fixedDelay). Prod çok-replikalı olduğundan
     * dağıtık kilit ZORUNLU (aksi halde her pod ayrı mail atar). Görev exception fırlatsa da scheduler
     * ölmez (try/catch); pencere-kaçırmama + cooldown/incident orkestrasyonu servis içindedir.
     */
    @Scheduled(fixedDelayString = "${site.monitor.failed-login.scan-ms:600000}",
               initialDelayString = "${site.monitor.failed-login.scan-ms:600000}")
    public void scheduledFailedLoginAnomalyScan() {
        if (!tryAcquireSchedulerLock("failed-login-anomaly", lockTtlMinutes)) {
            logSkip("Başarısız-login anomali taraması — lock başka pod'da, atlanıyor");
            return;
        }
        try {
            failedLoginAnomalyIncidentService.scan();
        } catch (Exception e) {
            log.error("Başarısız-login anomali taraması hatası (scheduler devam ediyor): {}", e.getMessage(), e);
        } finally {
            releaseSchedulerLock("failed-login-anomaly");
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /** DB-free snapshot — safe to call during JVM shutdown when JPA may be unavailable. */
    public Map<String, Object> getShutdownSnapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("instance",  INSTANCE_ID);
        m.put("running",   running.get());
        m.put("run_id",    currentRunId.get());
        m.put("last_run",  lastRun.get() != null ? lastRun.get().toString() : "never");
        return m;
    }

    public void runCheck() {
        List<Map<String, Object>> domains = loadDomainsFromInventory();
        if (domains.isEmpty()) {
            log.warn("No active domains in inventory — skipping check");
        } else {
            runCheckForDomains(domains, true, null, com.sitemonitor.service.health.ClusterHealthStore.KIND_FULL);   // tam sweep → cache evict
        }
        // Elle yüklenen sertifikalar (2026-10-06): tam tur — sıklık süzgeci yok (runCheck ile aynı kural).
        runManualCertificateStep(false, null);
    }

    /** Manuel sertifika adımının dağıtık kilidi — yalnız bir pod değerlendirir (ağ turunun "cert-check" kilidinden ayrı). */
    static final String MANUAL_CERT_LOCK = "manual-cert-sweep";

    /** Elle yüklenen sertifikaların çevrim-dışı değerlendirmesi (2026-10-06) — isteğe bağlı (test bağlamında yok). */
    @Autowired(required = false)
    private com.sitemonitor.service.manualcert.ManualCertificateEvaluationService manualCertEvaluation;

    /**
     * Elle yüklenen sertifikaların zamanlanmış değerlendirme adımı. Ağ turundan BAĞIMSIZDIR: kendi kilidi
     * ({@value #MANUAL_CERT_LOCK}), ağ kesintisi bastırması yok, ağ turunun metriklerine girmez. Manuel kayıt yoksa
     * kilit bile alınmaz (yalnız tek bir okuma).
     *
     * @param dueOnly     alan başına sıklık süzgeci uygulanır mı ({@link #dueForScheduledSweep} ile aynı eşik)
     * @param freshDomains bayat süpürmesi: bu kümede olan (taze) kayıtlar atlanır; null = süzgeç yok
     */
    void runManualCertificateStep(boolean dueOnly, Set<String> freshDomains) {
        if (manualCertEvaluation == null) return;
        try {
            List<CertificateInventory> rows = manualCertEvaluation.activeManualRows();
            if (rows.isEmpty()) return;
            if (freshDomains != null) rows = rows.stream().filter(r -> !freshDomains.contains(r.getDomain())).toList();
            if (dueOnly && !rows.isEmpty()) {
                List<Map<String, Object>> asMaps = new ArrayList<>(rows.size());
                Map<String, CertificateInventory> byDomain = new HashMap<>();
                for (CertificateInventory r : rows) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("domain", r.getDomain());
                    if (r.getCheckIntervalHours() != null) m.put("check_interval_hours", r.getCheckIntervalHours());
                    asMaps.add(m);
                    byDomain.put(r.getDomain(), r);
                }
                rows = dueForScheduledSweep(asMaps, false).stream().map(m -> byDomain.get((String) m.get("domain")))
                        .filter(java.util.Objects::nonNull).toList();
            }
            if (rows.isEmpty()) return;
            if (!tryAcquireSchedulerLock(MANUAL_CERT_LOCK, lockTtlMinutes)) {
                logSkip("Manuel sertifika adımı — kilit başka instance'da, atlanıyor");
                return;
            }
            try {
                String runId = "upload-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                manualCertEvaluation.evaluateScheduled(rows, runId);
            } finally {
                releaseSchedulerLock(MANUAL_CERT_LOCK);
            }
        } catch (Exception e) {
            log.warn("Manuel sertifika değerlendirme adımı başarısız: {}", e.toString());
        }
    }

    /**
     * @deprecated Bu metod artık scheduler turunda çağrılmıyor. Domain rename
     * sırasında {@code latest_checks}'te kalan eski domain'i boş metadata
     * (tier/ug/sy null) ile re-create ediyordu — auto-sync bug'ı.
     * Envanter UI ile yönetiliyor; çağrı kaldırıldı.
     */
    @Deprecated
    private void syncLatestChecksToInventory() {
        String now = ISO.format(Instant.now());
        latestCheckRepo.findAll().forEach(lc -> {
            if (!inventoryRepo.existsByDomain(lc.getDomain())) {
                CertificateInventory inv = new CertificateInventory();
                inv.setDomain(lc.getDomain());
                inv.setPort(443);
                inv.setActive(true);
                inv.setCreatedAt(now);
                inv.setUpdatedAt(now);
                inventoryRepo.save(inv);
                log.info("Synced {} → inventory", lc.getDomain());
            }
        });
    }

    // ── R3-4 cert run (wiring + helpers) — çok pod Sürüm 3-4 paket B (tasarım R3-4 §4.6) ──────────────────────────────
    /**
     * Parçalı sertifika taramasının koordinatörü (çok pod Sürüm 3-4) — alan enjeksiyonu, kurucu değişmez; null (elle kurulum /
     * test) = bugünkü klasik tur. Anahtar ({@code site.monitor.checks.cert-chunks.enabled}) kapalıyken {@code gather} ilk
     * deyiminde bir bellek okuması yapıp {@code null} döner → {@link #gatherCertResults} (20.170.0'ın toplaması, birebir).
     */
    @Autowired(required = false)
    private com.sitemonitor.service.certsweep.CertRunCoordinator certRunCoordinator;

    /**
     * Sertifika turunun TOPLAMA adımı — {@code runCheckForDomains}'ten SAF ayrıştırma (20.170.0'ın satırları birebir; P0 altın
     * kayıtları kanıtlar). Her satır için {@code checkAsync} bu pod'un {@code certCheckExecutor}'ına verilir, sonuçlar
     * İLERLEMEYE bağlı tavanla ({@link #awaitCertCheck}) sırayla beklenir, her harita kopyalanıp {@code run_id} eklenir. Kapanışta
     * ({@code startupCheckStopped}) kalan sonuçlar beklenmez — liste KISA döner. Bir kontrolün istisnası fırlar.
     *
     * <p>Parçalı turda aynı yöntem parça ölçücüsüdür ({@code SchedulerCertChunks}): işçi kendi parçasını, koordinatör
     * devraldığı / yeniden ölçtüğü alan adlarını bununla ölçer — tek ölçme yolu (L-3). Hiçbir satır yazmaz (L-2).
     *
     * <p>{@code public}: {@code SchedulerCertChunks} bu yöntemi Spring bean'i üzerinden çağırır ve {@code SchedulerService} bir
     * CGLIB sınıf vekilidir ({@code @Transactional} / {@code @Async}); paket içi yöntem yalnız vekil ile hedef aynı sınıf
     * yükleyicideyken hedefe yönlenir — {@code public} her zaman yönlenir (inceleme sağlamlaştırması, 2026-10-29). Aynı neden
     * {@link #certRunClosing()}, {@link #certCheckCoreSize()} ve {@link #isCoordinatingCertRun()} için geçerli.
     */
    public List<Map<String, Object>> gatherCertResults(List<Map<String, Object>> domains, String runId) {
        List<CompletableFuture<Map<String, Object>>> futures = domains.stream()
                .map(d -> checkerService.checkAsync(
                        (String) d.get("domain"),
                        (int) d.get("port"),
                        Boolean.TRUE.equals(d.get("use_proxy")),
                        blankToNull((String) d.get("tls_mode")),
                        (Integer) d.get("timeout_seconds")))
                .toList();

        // Süre tavanı (2026-10-08, "zaman aşımı olmayan servis çağrısı" denetimi): burada süresiz join vardı —
        // askıda kalan TEK bir kontrol sweep iş parçacığını, in-process "running" bayrağını (sonraki turlar
        // "already in progress" ile atlanıyordu) ve cert-check kilidini süresiz tutuyordu. Bekleme İLERLEMEYE
        // bağlıdır (bkz. awaitCertCheck): kuyrukta sırası gelmemiş ya da yavaş ama süren kontrol KESİLMEZ.
        java.util.concurrent.atomic.AtomicLong lastProgressNanos =
                new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        futures.forEach(f -> f.whenComplete((r, e) -> lastProgressNanos.set(System.nanoTime())));
        long maxWaitMs = Math.max(1L, certCheckMaxWaitSeconds) * 1000L;
        List<Map<String, Object>> results = new java.util.ArrayList<>(futures.size());
        for (int i = 0; i < futures.size(); i++) {
            if (startupCheckStopped) break;   // kapanış: kalan sonuçlar beklenmez
            Map<String, Object> r = awaitCertCheck(futures.get(i), (String) domains.get(i).get("domain"),
                    lastProgressNanos, maxWaitMs);
            Map<String, Object> m = new LinkedHashMap<>(r);
            m.put("run_id", runId);
            results.add(m);
        }
        return results;
    }

    /**
     * Parçalı tur ölçücüsü için: bu pod kapanıyor mu (bellek) — {@code startupCheckStopped || stopping()}. {@code public}: CGLIB
     * vekili (bkz. {@link #gatherCertResults}).
     */
    public boolean certRunClosing() {
        return startupCheckStopped || stopping();
    }

    /**
     * Parçalı tur ölçücüsü için: {@code certCheckExecutor}'ın GÜNCEL çekirdek sayısı (canlı ayar); havuz yoksa 0. {@code public}:
     * CGLIB vekili (bkz. {@link #gatherCertResults}).
     */
    public int certCheckCoreSize() {
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor ex = certCheckExecutor;
        return ex == null ? 0 : ex.getCorePoolSize();
    }

    /**
     * Bu iş parçacığı şu an bir sertifika turunun parçalı toplamasını KOORDİNE ediyor mu ({@code certRunCoordinator.gather}
     * çağrısı süresince) — bellek. {@code SchedulerCertChunks} lider pod'da parçaları alt gruplara böler (inceleme SW-L3) ama
     * koordinatörün kendi devraldığı / yeniden ölçtüğü alan adlarını klasik turdaki gibi bütün çekirdekle ölçer. Örnek alanı
     * (statik değil): aynı JVM'deki iki pod (testler) birbirini etkilemez.
     */
    public boolean isCoordinatingCertRun() {
        return Boolean.TRUE.equals(certRunCoordinating.get());
    }

    /** {@link #isCoordinatingCertRun()} işareti — yalnız {@code certRunCoordinator.gather} çağrısı süresince dolu. */
    private final ThreadLocal<Boolean> certRunCoordinating = new ThreadLocal<>();

    /**
     * Bu POD verilen kimlikteki sertifika turunu ŞU AN koşturuyor mu (bellek: tur sürüyor ∧ güncel tur kimliği bu) — FX2-WORKER
     * L-3 (2026-10-29): parça işçisi (başka iş parçacığı) bu pod'un koordine ettiği koşunun parçasını ölçerken
     * {@code SchedulerCertChunks} onu alt gruplara BÖLMEZ — koordinatör iş parçacığının muafiyetiyle aynı gerekçe (klasik tur da
     * lider pod'da bütün havuzu kullanır; bölmek turu ve {@code cert-check} kilidini ~3 kat uzatırdı). Parçalı koşu kimliği klasik
     * tur kimliğidir; işçi yalnız RUNNING koşuların parçalarını alır. {@code public}: CGLIB vekili (bkz.
     * {@link #gatherCertResults}).
     */
    public boolean coordinatesCertRun(String runId) {
        return runId != null && !runId.isEmpty() && running.get() && runId.equals(currentRunId.get());
    }

    /** Koordinatörün toplaması — iş parçacığını işaretleyip (SW-L3) çağırır; işaret her durumda kaldırılır. */
    private com.sitemonitor.service.certsweep.CertRunCoordinator.Gathered gatherChunked(List<Map<String, Object>> domains,
            String runId, String kind, boolean evictCaches, LockTicket certLock, Set<String> outageExcluded) {
        certRunCoordinating.set(Boolean.TRUE);
        try {
            // outageExcluded (S1 inceleme H1): koordinatörün aykırı pod sayımı ve kısmi ikinci görüş kararı da toplu kesinti
            // kuralının tabanını (outageBaseOf) kullanır — yalnız sıklaştırmayla gelen satırlar sayılmaz.
            return certRunCoordinator.gather(domains, new com.sitemonitor.service.certsweep.CertRunCoordinator.Request(
                    runId, kind, evictCaches, () -> lockStillHeld(certLock), this::certRunClosing,
                    Math.max(1L, certCheckMaxWaitSeconds) * 1000L, this::getMinNetworkErrors,
                    this::getErrorRateThreshold, outageExcluded));
        } finally {
            certRunCoordinating.remove();
        }
    }

    /** Parçalı koşunun son durumu — tur {@code finally}'sinden; hiçbir hata bayrağı ve kilidi bırakmayı atlatamaz. */
    private void finishChunkedCertRun(String chunkedRunId, boolean finished, boolean failed) {
        try {
            certRunCoordinator.finish(chunkedRunId, finished, failed);
        } catch (Throwable t) {
            log.warn("Parçalı tarama kapanışı yazılamadı (runId={}): {}", chunkedRunId, t.getClass().getSimpleName());
        }
    }
    // ── /R3-4 cert run ──

    private void runCheckForDomains(List<Map<String, Object>> domains, boolean evictCaches) {
        runCheckForDomains(domains, evictCaches, null, evictCaches
                ? com.sitemonitor.service.health.ClusterHealthStore.KIND_FULL : com.sitemonitor.service.health.ClusterHealthStore.KIND_STALE);
    }

    /**
     * @param preHeld çağıranın zaten aldığı "cert-check" kilidi (saatlik tur: önce kilit, sonra tur — MP-15); null → burada
     *                alınır. Her iki durumda kilidi bu metot bırakır.
     * @param kind    küme tarama durumundaki tür ({@code hourly} / {@code full} / {@code stale}) — turun sonucu bu satıra yazılır
     */
    private void runCheckForDomains(List<Map<String, Object>> domains, boolean evictCaches, LockTicket preHeld, String kind) {
        runCheckForDomains(domains, evictCaches, preHeld, kind, Set.of());
    }

    /**
     * @param outageExcluded YALNIZ sıklaştırmayla (S1 madde 2) tura eklenen alan adları — toplu ağ kesintisi kuralı
     *                       ({@code min-errors} / oran) bunlar OLMADAN, kendi aralığıyla vadesi gelen satırlar üzerinden
     *                       karar verir (S1 inceleme H1: kalıcı hatalı seyrek satırlar her saat tura girip oranı şişirmesin).
     *                       Kaydetme, alarm işleme ve tur toplamları değişmez. Boş küme = bugünkü davranış.
     */
    private void runCheckForDomains(List<Map<String, Object>> domains, boolean evictCaches, LockTicket preHeld, String kind,
                                    Set<String> outageExcluded) {
        // 1. In-process guard (fast fail for same JVM)
        if (!running.compareAndSet(false, true)) {
            log.warn("Check already in progress (runId={}) — skipping duplicate trigger", currentRunId.get());
            releaseLock(preHeld);
            return;
        }

        // 2. Distributed DB lock (HA: prevents duplicate across multiple instances). 2026-10-21: kilit tur boyunca YENİLENİR
        // (ClusterLockService) — uzun süren tarama artık başka pod'un bayat taramasıyla eşzamanlı koşmaz.
        LockTicket certLock = preHeld != null ? preHeld : acquireLock("cert-check", lockTtlMinutes);
        if (certLock == null) {
            running.set(false);
            logSkipInfo("Scheduler lock held by another instance [{}], skipping", INSTANCE_ID);
            return;
        }

        // syncLatestChecksToInventory() artık çağrılmıyor — domain rename
        // sırasında eski domain'i boş metadata ile re-create ediyordu.
        // Envanter UI ile yönetiliyor; yetim latest_checks kayıtları artık
        // otomatik envantere dönmesin. Metod gövdesi @Deprecated olarak duruyor.

        String runId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        currentRunId.set(runId);
        long startMs = System.currentTimeMillis();
        log.info("Certificate check started — runId={}, {} domain(s) [instance={}]",
                runId, domains.size(), INSTANCE_ID);
        // Küme tarama durumu (MP-34): tur BİTTİYSE (sonuçlar kaydedildi ya da hatayla düştü) finally'de yazılır; kapanış /
        // kilit kaybı erken dönüşleri yazmaz (tur sayılmaz — sonraki tur telafi eder).
        boolean finished = false;
        Integer runTotal = null, runWarnings = null, runErrors = null;
        String runFailure = null;
        // ── R3-4 cert run (state) ──
        String chunkedRunId = null;   // parçalı koşulduysa koşu kimliği (finally kancası); klasikte null
        // ── /R3-4 cert run ──

        try {
            // ── R3-4 cert run (gather) — toplama: parçalı koordinatör (anahtar açık + başka canlı pod) ya da klasik ──
            com.sitemonitor.service.certsweep.CertRunCoordinator.Gathered chunked = certRunCoordinator == null ? null
                    : gatherChunked(domains, runId, kind, evictCaches, certLock, outageExcluded);
            List<Map<String, Object>> results;
            if (chunked == null) {
                results = gatherCertResults(domains, runId);
            } else {
                chunkedRunId = runId;
                if (chunked.aborted()) {
                    // Parçalı tur bırakıldı (kapanış / kilit kaybı / koşu başka koordinatörce kapatıldı): klasik erken
                    // dönüşlerle aynı — hiçbir sonuç işlenmez, tarama durumu yazılmaz; koşu satırı finally'de ABANDONED olur.
                    if (com.sitemonitor.service.certsweep.CertSweepStore.OUTCOME_SHUTDOWN.equals(chunked.abortOutcome())) {
                        log.info("Kapanış başladı — sertifika taraması sonuçları işlenmeden bırakıldı (runId={}, {} / {} sonuç)",
                                runId, chunked.measured(), domains.size());
                    } else {
                        log.warn("cert-check kilidi kaybedildi — sonuçlar işlenmedi (runId={}, {} sonuç) [instance={}]",
                                runId, chunked.measured(), INSTANCE_ID);
                    }
                    return;
                }
                results = chunked.results();
            }
            // Kapanış başladıysa (2026-10-12) sonuçlar İŞLENMEZ: kaydetme, alarm ve e-posta kapanan bağlamda (bean'ler yok
            // ediliyor, tarama liderliği bırakılmış) koşmasın. Saatlik tarama yeni pod'da telafi eder.
            if (startupCheckStopped) {
                log.info("Kapanış başladı — sertifika taraması sonuçları işlenmeden bırakıldı (runId={}, {} / {} sonuç)",
                        runId, results.size(), domains.size());
                return;
            }
            // ── /R3-4 cert run ──
            // Kilit kaybedildiyse (2026-10-21, çok pod R1-A, MP-02) sonuçlar İŞLENMEZ: yenileme 0 satır buldu (yönetici zorla
            // bıraktı ya da başka pod aldı) veya yenileme aksayıp süre doldu — o pod aynı alanları tarıyor olabilir; ikimiz
            // de kaydedip alarm işlersek çift alarm / çift e-posta. Sonraki tur telafi eder.
            if (!lockStillHeld(certLock)) {
                log.warn("cert-check kilidi kaybedildi — sonuçlar işlenmedi (runId={}, {} sonuç) [instance={}]",
                        runId, results.size(), INSTANCE_ID);
                return;
            }

            results.forEach(certService::saveResult);
            // Cache evict YALNIZ veri-değiştiren tam/manuel sweep sonrası (evictCaches=true).
            // 5 dk'lık stale sweep (alt-küme, zaten 65+ dk bayat domainler) evict ETMEZ → cert
            // dashboard cache'i 300 sn TTL ile tazelenir, thundering-herd + gereksiz global evict biter.
            if (evictCaches) certService.evictAllCaches();

            long errors   = results.stream().filter(r -> "error".equals(r.get("status"))).count();
            long warnings = results.stream().filter(r -> Boolean.TRUE.equals(r.get("warning"))).count();
            List<Map<String, Object>> outageBase = outageBaseOf(results, outageExcluded);
            long networkErrors = networkErrorCount(outageBase);
            double networkErrorRate = outageBase.isEmpty() ? 0.0 : (double) networkErrors / outageBase.size();
            if (outageBase.size() != results.size()) {
                log.info("Toplu kesinti oranı {} satır üzerinden — yalnız sıklaştırmayla eklenen {} satır sayılmadı (runId={})",
                        outageBase.size(), results.size() - outageBase.size(), runId);
            }
            log.info("Check complete — runId={}, Total={}, Warning={}, Error={}, NetworkErrors={} (rate={}) [instance={}]",
                    runId, results.size(), warnings, errors, networkErrors,
                    String.format("%.2f", networkErrorRate), INSTANCE_ID);

            lastRun.set(LocalDateTime.now(ZoneOffset.UTC));
            lastRunDurationMs.set(System.currentTimeMillis() - startMs);
            lastRunTotal.set(results.size());
            lastRunFailure.set(null);   // temiz tur: önceki hata kaydı düşer
            lastRunErrors.set((int) errors);
            lastRunWarnings.set((int) warnings);
            finished = true;
            runTotal = results.size();
            runWarnings = (int) warnings;
            runErrors = (int) errors;

            int    minErrors = appSettings.getInt("site.monitor.network.min-errors", networkMinErrors);
            double rateThreshold = appSettings.getDouble("site.monitor.network.error-rate-threshold", networkErrorRateThreshold);
            boolean suspectedOutage = networkErrors >= minErrors
                                   && networkErrorRate >= rateThreshold;

            // Kesinti durumu VERİTABANINDA (2026-10-21, çok pod — MP-01): açılış = "açık kayıt yoksa ekle" (postayı yalnız
            // ekleyen pod atar), çözüm = koşullu UPDATE (postayı yalnız kapatan pod atar), bekleyen postalar satırda
            // (herhangi bir pod yeniden dener). min-errors'tan küçük tur kesintiyi KAPATAMAZ. false = bu turun yeni
            // alarmları bastırılır (şüpheli tur ya da hâlâ açık kesinti).
            boolean processAlarms = networkOutage().onRun(networkErrors, outageBase.size(), networkErrorRate,
                    suspectedOutage, minErrors, rateThreshold);

            if (!processAlarms) {
                // K1 (2026-09-29): kesinti şüphesi YENİ alarmı durdurur, doğrulanmış sağlıklı sonucun açık alarmını
                // kapatmayı DEĞİL — aksi hâlde kesinti sürdükçe düzelen alan adlarının alarmları da açık kalıyordu.
                resolveVerifiedCertAlertsQuietly(results);
            } else {
                // Cert/domain expiry izleme kapalıysa cert alarmları işlenmez (SSL kontrol + durum güncellemesi sürer);
                // K5 (2026-09-29): açık sertifika alarmları yine de düzelince kapanır (yeni alarm/yeniden uyarı yok).
                if (appSettings.getBoolean("site.monitor.expiry.alert-enabled", true)) {
                    escalationService.processResults(results);
                } else {
                    resolveVerifiedCertAlertsQuietly(results);
                }
            }

        } catch (Exception e) {
            // Eskiden yalnız finally vardı: join()/saveResult/processResults'tan çıkan beklenmedik bir
            // RuntimeException (ör. eşik alanında unboxing NPE'si) turu sessizce yakıyordu — sonuçlar
            // kaydedilmiyor, alarm işleme atlanıyor, lastRun güncellenmiyordu ve tek iz Spring'in generic
            // "Unexpected error occurred in scheduled task" satırıydı. Artık hata sahiplenilip sayılıyor;
            // scan_alarm de bu sayaç üzerinden anlamlı kalıyor.
            lastRunFailure.set(ISO.format(Instant.now()) + " — " + e.getClass().getSimpleName() + ": " + e.getMessage());
            finished = true;
            runFailure = lastRunFailure.get();
            log.error("Sertifika sweep'i BAŞARISIZ (runId={}): sonuçlar kaydedilemedi/alarm işlenemedi — {}",
                    runId, e.toString(), e);
        } finally {
            // Küme durumu kilit BIRAKILMADAN yazılır (yoklama "kilit bitti"yi görünce yeni son koşuyu okusun) ama hiçbir hata
            // (çalışma zamanı istisnası ya da Error) bayrağı ve kilidi bırakmayı atlatamaz — iç finally (inceleme H7).
            try {
                if (finished) {
                    try {
                        healthStore().recordScanRun(kind, runId, ownerId(), ISO.format(Instant.ofEpochMilli(scheduleClock.getAsLong())),
                                runTotal != null ? Long.valueOf(System.currentTimeMillis() - startMs) : null,
                                runTotal, runWarnings, runErrors, runFailure);
                    } catch (RuntimeException e) {
                        log.warn("Tarama koşusu küme durumuna yazılamadı (runId={}): {}", runId, e.toString());
                    }
                }
            } finally {
                // ── R3-4 cert run (finish) ── parçalı koşunun son durumu (klasikte tek null denetimi)
                if (chunkedRunId != null) finishChunkedCertRun(chunkedRunId, finished, runFailure != null);
                // ── /R3-4 cert run ──
                running.set(false);
                lastRunId.set(currentRunId.get());
                currentRunId.set("");
                releaseLock(certLock);
            }
        }
    }

    /**
     * Tek sertifika kontrolünün sonucunu İLERLEMEYE bağlı bir tavanla bekler (2026-10-08).
     *
     * <p><b>Neden ilerlemeye bağlı.</b> Tüm kontroller tek seferde kuyruğa atılır; havuz (20 çekirdek) onları sırayla
     * işler. Gönderim anına bağlı sabit bir tavan (diğer sweep'lerdeki 180 sn) büyük envanterde kuyrukta sırası
     * gelmemiş SAĞLAM bir kontrolü keserdi. Bu yüzden süre, turdaki HERHANGİ bir kontrolün son bitişinden (ilk an =
     * beklemenin başı) sayılır: kontroller bitmeye devam ettikçe bekleme sürer; yalnız {@code maxWaitMs} boyunca
     * hiçbir kontrol bitmezse kalan (askıda) kontrol bırakılır.
     *
     * <p><b>Anlam {@code join()} ile aynı.</b> İstisnayla biten kontrol aynen fırlatır (turun mevcut catch'i yakalar);
     * kesme bayrağı bekleme boyunca ertelenir ve sonunda geri konur. Bırakılan kontrol, checker'ın ağ zaman aşımıyla
     * AYNI biçimde ({@code status=error}, {@code error_class=NETWORK}) kaydedilir — toplu ağ kesintisi hesabı ve alarm
     * hattı onu gerçek bir bağlantı zaman aşımı gibi işler. Askıdaki iş parçacığı kendi süresiyle biter; sonucu atılır.
     */
    Map<String, Object> awaitCertCheck(CompletableFuture<Map<String, Object>> f, String domain,
                                       java.util.concurrent.atomic.AtomicLong lastProgressNanos, long maxWaitMs) {
        boolean interrupted = false;
        try {
            while (!f.isDone()) {
                long idleMs = (System.nanoTime() - lastProgressNanos.get()) / 1_000_000L;
                long remainingMs = maxWaitMs - idleMs;
                if (remainingMs <= 0) {
                    if (f.isDone()) break;
                    log.warn("Sertifika kontrolü {} sn boyunca ilerleme olmadan bitmedi — sweep beklemeyi bıraktı, "
                            + "ağ zaman aşımı olarak kaydediliyor: domain={}", maxWaitMs / 1000, domain);
                    return CertificateCheckerService.sweepWaitTimeoutResult(domain, maxWaitMs);
                }
                try {
                    f.get(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    // döngü: bu arada başka bir kontrol bittiyse kalan süre yeniden hesaplanır
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                    break;   // istisnayla bitti — aşağıdaki join() aynı istisnayı fırlatır (eski davranış)
                } catch (InterruptedException ie) {
                    interrupted = true;   // join() gibi: bekleme sürer, bayrak sonunda geri konur
                    // Kapanış kesmesi (2026-10-12): beklemeyi bırak — çağıran sonuçları işlemeden döner
                    if (startupCheckStopped) return CertificateCheckerService.sweepWaitTimeoutResult(domain, 0);
                }
            }
            return f.join();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Sertifika alarmlarının yalnız KAPANIŞ uzlaştırması (kesinti şüphesi / kapalı bildirim) — hatası sweep'i kırmaz. */
    private void resolveVerifiedCertAlertsQuietly(List<Map<String, Object>> results) {
        try {
            int n = escalationService.resolveVerifiedStaleCertAlerts(results);
            if (n > 0) log.info("Sertifika kapanış uzlaştırması: {} alan adında düzelen alarmlar kapatıldı (alarm işleme atlanmış turda)", n);
        } catch (Exception e) {
            log.warn("Sertifika kapanış uzlaştırması başarısız: {}", e.getMessage());
        }
    }

    // ── Distributed lock helpers ──────────────────────────────────────────────

    /**
     * Tries to acquire a named DB lock with a TTL.
     * Returns {@code true} if the lock was acquired by this instance,
     * {@code false} if another instance holds an unexpired lock.
     * Gracefully degrades to {@code true} (allow) if the lock table is unavailable.
     */
    public boolean tryAcquireSchedulerLock(String lockName, int ttlMinutes) {
        return acquireLock(lockName, ttlMinutes) != null;
    }

    /**
     * Alınmış iş kilidi (2026-10-21, çok pod R1-A): kilit servisi varsa onun tutuşu ({@code hold}), yoksa eski ad tabanlı
     * kilit ({@code hold == null}). Uzun işler bırakırken TUTUŞU bırakır — yönetici kilidi zorla bırakıp aynı pod yeni bir
     * koşu başlattıysa eski koşunun {@code finally}'si yenisinin kilidini silmez.
     */
    record LockTicket(String name, com.sitemonitor.service.schedule.ClusterLockService.Hold hold) {}

    /** Yenilenen kilidin süresi: istenen dakika, en çok {@code ClusterLockService.RENEWED_TTL} (en az 1 dk). */
    static java.time.Duration renewedTtl(int ttlMinutes) {
        long max = com.sitemonitor.service.schedule.ClusterLockService.RENEWED_TTL.toMinutes();
        return java.time.Duration.ofMinutes(Math.max(1L, Math.min(max, ttlMinutes)));
    }

    private LockTicket acquireLock(String lockName, int ttlMinutes) {
        if (shutdownStarted) return refusedAtShutdown(lockName);
        if (lockService != null) return acquireLock(lockName, renewedTtl(ttlMinutes));
        return legacyTryAcquireSchedulerLock(lockName, ttlMinutes) ? new LockTicket(lockName, null) : null;
    }

    private LockTicket acquireLock(String lockName, java.time.Duration ttl) {
        if (shutdownStarted) return refusedAtShutdown(lockName);
        if (lockService == null) {
            long minutes = Math.max(1L, (ttl.toSeconds() + 59) / 60);
            return legacyTryAcquireSchedulerLock(lockName, (int) Math.min(Integer.MAX_VALUE, minutes))
                    ? new LockTicket(lockName, null) : null;
        }
        return lockService.tryAcquire(lockName, ttl, com.sitemonitor.service.schedule.ClusterLockService.hardCapFor(lockName))
                .map(h -> new LockTicket(lockName, h)).orElse(null);
    }

    /**
     * Kapanış başladı ({@code ContextClosedEvent}, 2026-10-21, çok pod R1-A): Spring zamanlayıcısı kapanışta {@code @Scheduled}
     * tıklarını ~40 sn daha tetikler (aşama zaman aşımı 20 sn + bekleme 20 sn) — ölmekte olan pod YENİ bir iş kilidi, tur ya
     * da liderlik ALMAZ (süren iş adımını bitirir, kilidi yenilenir ve kapanışta bırakılır). Geri alınmaz.
     */
    private volatile boolean shutdownStarted = false;

    /**
     * Kapanış başladı mı (bu servisin bayrağı ya da kilit servisinin "yeni kilit yok" kapısı) — uzun bekleyen döngüler
     * (tur kaydı yeniden denemesi) her adımda bakar (inceleme 2026-10-22, R4).
     */
    private boolean stopping() {
        return shutdownStarted || (lockService != null && lockService.acquiringStopped());
    }

    private LockTicket refusedAtShutdown(String lockName) {
        log.debug("{} — pod kapanıyor, yeni iş başlatılmıyor [instance={}]", lockName, INSTANCE_ID);
        return null;
    }

    private void releaseLock(LockTicket lock) {
        if (lock == null) return;
        if (lock.hold() != null && lockService != null) lockService.release(lock.hold());
        else releaseSchedulerLock(lock.name());
    }

    /**
     * Kilit ŞU AN kesin bu pod'da mı (2026-10-21, çok pod R1-A, MP-02): yenileme 0 satır bulduysa (başka pod aldı, yönetici
     * zorla bıraktı) ya da yenileme aksayıp son yazılan süre geçtiyse false. Uzun iş (sertifika taraması) sonuç yazmadan önce
     * bakar. Kilit servisi yoksa (eski davranış) true.
     */
    public boolean schedulerLockHeld(String lockName) {
        return lockService == null || lockService.held(lockName);
    }

    private boolean lockStillHeld(LockTicket lock) {
        if (lock == null) return false;
        if (lock.hold() == null || lockService == null) return true;
        return lockService.held(lock.name()) && lockService.hold(lock.name()).orElse(null) == lock.hold();
    }

    /** Eski (yenilemesiz) kilit — kilit servisi yokken (manuel kurulum / test) birebir önceki davranış. */
    private boolean legacyTryAcquireSchedulerLock(String lockName, int ttlMinutes) {
        try {
            String now   = ISO.format(Instant.now());
            String until = ISO.format(Instant.now().plusSeconds(ttlMinutes * 60L));
            // Remove expired lock (safe even if already gone)
            jdbcTemplate.update(
                "DELETE FROM scheduler_lock WHERE name = ? AND locked_until < ?", lockName, now);
            // Try to insert — fails with unique-constraint violation if lock already held
            jdbcTemplate.update(
                "INSERT INTO scheduler_lock(name, locked_by, locked_until) VALUES(?, ?, ?)",
                lockName, INSTANCE_ID, until);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return false;   // kilit başka pod'da — tipli yakalama, mesaj metnine bağımlılık yok
        } catch (org.springframework.jdbc.BadSqlGrammarException e) {
            // Kilit TABLOSU yok (ör. ilk açılışta ddl-auto henüz koşmadı) — bilinçli tek-pod
            // geri düşüşü: kilitsiz çalışmak, hiç çalışmamaktan iyi.
            log.warn("Distributed lock table unavailable (HA degraded): {}", e.getMessage());
            return true;
        } catch (Exception e) {
            // D2: eskiden buradaki HER istisna (deadlock, statement-timeout, bağlantı kopması)
            // fail-open'dı → çok-pod'da geçici DB hatasında ÇİFT sweep. Mesaj-metni unique
            // kontrolü de sürücüye/dile bağımlıydı. Artık güvenli taraf: bu turu ATLA — sweep
            // periyodik, bir sonraki tur telafi eder; çift koşmanın bedeli (çift alarm/mail)
            // bir turu kaçırmaktan büyüktür.
            log.warn("Scheduler lock acquire failed — bu tur atlanıyor (güvenli taraf): {}", e.getMessage());
            return false;
        }
    }

    private void releaseSchedulerLock(String lockName) {
        if (lockService != null) {
            lockService.release(lockName);
            return;
        }
        try {
            jdbcTemplate.update(
                "DELETE FROM scheduler_lock WHERE name = ? AND locked_by = ?", lockName, INSTANCE_ID);
        } catch (Exception e) {
            log.warn("Failed to release scheduler lock '{}': {}", lockName, e.getMessage());
        }
    }

    // ── Status & helpers ──────────────────────────────────────────────────────

    /**
     * Sertifika süpürmesinin SIRADAKİ çalışma zamanı (UTC ISO) — "Sonraki kontrol" künyesinin
     * tek kaynağı.
     *
     * <p>Cron ifadesi yapılandırmadan okunur, böylece saatlik varsayılan değiştirilirse ekran da
     * onunla birlikte değişir. Ayrıştırılamayan ifade ekranı DÜŞÜRMEZ, null döner ve arayüz
     * alanı hiç çizmez. Not: {@code @Scheduled} bu ifadeyi sunucunun varsayılan saat dilimiyle
     * yorumluyor (zone verilmemiş), hesap da öyle yapılır — aksi halde gösterilen saat gerçek
     * çalışma anından kayardı.
     */
    public String nextCertificateSweepAt() {
        try {
            String cron = (sweepCron == null || sweepCron.isBlank()) ? "0 0 * * * *" : sweepCron;
            var next = org.springframework.scheduling.support.CronExpression.parse(cron)
                    .next(java.time.ZonedDateTime.now());
            return next == null ? null
                    : next.withZoneSameInstant(java.time.ZoneOffset.UTC)
                          .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
        } catch (Exception e) {
            log.debug("Sıradaki süpürme zamanı hesaplanamadı: {}", e.toString());
            return null;
        }
    }

    /**
     * Alan başına sıradaki kontrol (2026-09-12): sıklık boş/1 ise genel süpürme; değilse
     * (son kontrol + sıklık − 5 dk) anından SONRAKİ ilk süpürme tiki — dueForScheduledSweep ile aynı eşik.
     * Hiç kontrol edilmemişse/tarih bozuksa bir sonraki süpürme.
     */
    public String nextCertificateSweepAt(String domain, Integer checkIntervalHours) {
        return nextCertificateSweepAt(domain, checkIntervalHours, false);
    }

    /**
     * @param tightened kayıt sıklaştırılmış mı (S1 madde 2, {@link #certTighteningReason}) — evetse bir sonraki saatlik tur
     *                  (kendi aralığı değil).
     */
    public String nextCertificateSweepAt(String domain, Integer checkIntervalHours, boolean tightened) {
        if (checkIntervalHours == null || checkIntervalHours <= 1 || domain == null) return nextCertificateSweepAt();
        try {
            String checkedAt = latestCheckRepo.findById(domain).map(lc -> lc.getCheckedAt()).orElse(null);
            Instant last = parseIsoInstant(checkedAt);
            if (last == null) return nextCertificateSweepAt();
            // Sıklaştırılmış kayıt: 55 dk tabanından SONRAKİ ilk saatlik tur (S1 inceleme L2 — süzgeçle aynı taban;
            // "bir sonraki tur" tabanın içindeyse o tur kaydı atlar).
            Instant dueFrom = tightened
                    ? last.plus(com.sitemonitor.service.certexpiry.CertIntervalTightening.FLOOR).minusSeconds(1)
                    : last.plus(checkIntervalHours, ChronoUnit.HOURS).minus(5, ChronoUnit.MINUTES);
            // A5 D-5 (2026-09-29/30): cron alanları `from`'un DİLİMİNDE değerlendirilir; sertifika sweep'inin @Scheduled(cron)'u
            // dilim vermez → prod konteynerinde UTC'de koşar (TZ verilmiyor). İki dal da AYNI dilimi kullanır (eskiden vade
            // ilerideyse UTC, değilse sunucu dilimi — yerelde farklı iki saat). JVM varsayılanı OKUNMAZ (OrgCalendarDayGate).
            java.time.ZonedDateTime from = dueFrom.isAfter(Instant.now()) ? dueFrom.atZone(ZoneOffset.UTC) : java.time.ZonedDateTime.now(ZoneOffset.UTC);
            String cron = (sweepCron == null || sweepCron.isBlank()) ? "0 0 * * * *" : sweepCron;
            var next = org.springframework.scheduling.support.CronExpression.parse(cron).next(from);
            return next == null ? null
                    : next.withZoneSameInstant(ZoneOffset.UTC).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
        } catch (Exception e) {
            log.debug("Alan başına sıradaki süpürme hesaplanamadı: {}", e.toString());
            return nextCertificateSweepAt();
        }
    }

    public Map<String, Object> getStatus() {
        // Küme durumu (2026-10-23, çok pod R2b, MP-34): son koşu / çalışıyor mu artık veritabanından (bu pod'un belleği değil).
        ScanStatus st = clusterScanStatus();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("last_run",       st.lastRun() != null ? st.lastRun() : "Not yet run");
        m.put("next_run",       nextCertificateSweepAt());
        putActiveDomains(m);
        m.put("schedule",       "Hourly (top of every hour) + stale sweep every 5 minutes");
        m.put("running",        st.running());
        m.put("running_on",     st.runningOn());
        m.put("running_here",   running.get());
        m.put("current_run_id", currentRunId.get());
        m.put("last_run_id",    st.lastRunId() != null ? st.lastRunId() : lastRunId.get());
        m.put("instance_id",    INSTANCE_ID);
        m.put("source",         st.source());
        return m;
    }

    /**
     * Sertifika taramasının KÜME durumu (2026-10-23, çok pod R2b, MP-34).
     *
     * @param lastRun      son tamamlanan koşu (UTC {@code yyyy-MM-ddTHH:mm:ss}; tür fark etmez) — null = hiç
     * @param running      tarama ŞU AN kümede koşuyor mu: canlı {@code cert-check} kilidi ({@code locked_until} geçmemiş) ya da
     *                     bu pod'un kendi bayrağı (kilit tablosu yok / okunamadı)
     * @param runningOn    koşturan pod'un kimliği (kilit sahibi; bilinmiyorsa null)
     * @param source       {@code cluster} (veritabanı) | {@code local} (tablo okunamadı — bu pod'un belleği)
     * @param runs         tür → son koşu (yalnız {@code cluster})
     * @param lock         {@code cert-check} kilit satırının durumu (System Health "Dağıtık kilit" kartı)
     * @param lastRunAgeMs son koşunun yaşı (servisin saatiyle; bilinmiyorsa null)
     */
    public record ScanStatus(String lastRun, String lastRunKind, String lastRunBy, String lastRunId, Long durationMs,
                             Integer total, Integer warnings, Integer errors, String lastFailure, String lastFailureBy,
                             boolean running, String runningOn, String source,
                             Map<String, com.sitemonitor.service.health.ClusterHealthStore.ScanRun> runs, Map<String, Object> lock,
                             Long lastRunAgeMs) {

        /** Kilit yokken son koşu {@link #SCAN_STALE_MS}'den eski mi (System Health {@code scan_alarm}, yapılandırma sağlığı). */
        public boolean stale() {
            return !running && lastRunAgeMs != null && lastRunAgeMs >= SCAN_STALE_MS;
        }
    }

    /** Son koşunun yaşı (ms) servisin saatiyle; biçim dışı / yok → null. */
    private Long ageOf(String lastRunIso) {
        Instant at = parseIsoInstant(lastRunIso);
        return at == null ? null : Long.valueOf(Math.max(0L, scheduleClock.getAsLong() - at.toEpochMilli()));
    }

    /** Küme tarama durumu: {@code scan_runs} + canlı {@code cert-check} kilidi; tablo okunamazsa bu pod'un belleği. Fırlatmaz. */
    public ScanStatus clusterScanStatus() {
        Map<String, Object> lock = certLockState();
        boolean lockKnown = !lock.containsKey("error");
        boolean lockLive = Boolean.TRUE.equals(lock.get("held"));
        boolean runningNow = lockLive || running.get();
        String runningOn = lockLive ? (String) lock.get("locked_by") : running.get() ? ownerId() : null;
        if (!lockKnown && !running.get()) runningOn = null;
        Map<String, com.sitemonitor.service.health.ClusterHealthStore.ScanRun> runs;
        try {
            runs = healthStore().readScanRuns();
        } catch (Exception e) {
            log.debug("Küme tarama durumu okunamadı — bu pod'un belleği gösteriliyor: {}", e.toString());
            LocalDateTime lr = lastRun.get();
            String failure = lastRunFailure.get();
            Long age = lr == null ? null : Long.valueOf(Math.max(0L, java.time.Duration.between(lr, LocalDateTime.now(ZoneOffset.UTC)).toMillis()));
            return new ScanStatus(lr != null ? ISO.format(lr.toInstant(ZoneOffset.UTC)) : null, null, lr != null ? ownerId() : null,
                    lastRunId.get().isEmpty() ? null : lastRunId.get(), lastRunDurationMs.get(), lastRunTotal.get(),
                    lastRunWarnings.get(), lastRunErrors.get(), failure, failure != null ? ownerId() : null,
                    runningNow, runningOn, "local", Map.of(), lock, age);
        }
        com.sitemonitor.service.health.ClusterHealthStore.ScanRun newestRun = null;      // en yeni tamamlanan (sonuçlu) koşu
        com.sitemonitor.service.health.ClusterHealthStore.ScanRun newestFinish = null;   // en yeni biten tur (hatalı da olabilir)
        for (var r : runs.values()) {
            if (r.lastRunAt() != null && (newestRun == null || r.lastRunAt().compareTo(newestRun.lastRunAt()) > 0)) newestRun = r;
            if (r.updatedAt() != null && (newestFinish == null || r.updatedAt().compareTo(newestFinish.updatedAt()) > 0)) newestFinish = r;
        }
        String failure = newestFinish != null && newestFinish.failure() != null
                && newestFinish.updatedAt().equals(newestFinish.failureAt()) ? newestFinish.failure() : null;
        return new ScanStatus(
                newestRun == null ? null : newestRun.lastRunAt(),
                newestRun == null ? null : newestRun.kind(),
                newestRun == null ? null : newestRun.instanceId(),
                newestRun == null ? null : newestRun.runId(),
                newestRun == null ? null : newestRun.durationMs(),
                newestRun == null ? null : newestRun.total(),
                newestRun == null ? null : newestRun.warnings(),
                newestRun == null ? null : newestRun.errors(),
                failure, failure != null ? newestFinish.failureBy() : null,
                runningNow, runningOn, "cluster", runs, lock, newestRun == null ? null : ageOf(newestRun.lastRunAt()));
    }

    /**
     * {@code cert-check} kilit satırı: {@code held} = satır VAR ve süresi geçmemiş (2026-10-23 — eskiden yalnız "satır var":
     * sahibi ölmüş, süresi dolmuş satır "kilitli" görünüyordu); {@code expired} = satır var ama süresi dolmuş; biçimi
     * okunamayan süre "tutuluyor" sayılır (bilinmeyen serbest sayılmaz). Okunamazsa {@code error}.
     */
    private Map<String, Object> certLockState() {
        Map<String, Object> lockMap = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT locked_by, locked_until FROM scheduler_lock WHERE name = ?", "cert-check");
            if (rows == null || rows.isEmpty()) {
                lockMap.put("held", false);
                return lockMap;
            }
            Map<String, Object> row = rows.get(0);
            String by = row.get("locked_by") == null ? null : String.valueOf(row.get("locked_by"));
            String until = row.get("locked_until") == null ? null : String.valueOf(row.get("locked_until"));
            boolean live = lockRowLive(row);
            lockMap.put("held",        live);
            lockMap.put("expired",     !live);
            lockMap.put("locked_by",   by);
            lockMap.put("locked_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(by));
            lockMap.put("locked_until", until);
            lockMap.put("held_by_me",  live && ownerId().equals(by));
        } catch (Exception e) {
            lockMap.put("held", false);
            // İstemciye yalnız sınıf adı — ham hata metni (SQL, host, şema adı) yanıta konmaz; ayrıntı günlükte.
            log.debug("cert-check kilit satırı okunamadı: {}", e.getMessage());
            lockMap.put("error", e.getClass().getSimpleName());
        }
        return lockMap;
    }

    /** Okunamayan sağlık parçası: yalnız istisna sınıf adı yanıta girer (ham metin günlükte) — null mesajda da NPE yok. */
    private Map<String, Object> errorPart(String what, Exception e) {
        log.debug("{} okunamadı: {}", what, e.getMessage());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", e.getClass().getSimpleName());
        return m;
    }

    /**
     * Etkin envanter sayısı; okunamazsa {@code active_domains = null} + {@code active_domains_error} (istisna sınıf
     * adı) — bilinmeyen sayı 0 gösterilmez ve tüm sağlık / durum yanıtını düşürmez (2026-12-24).
     */
    private void putActiveDomains(Map<String, Object> m) {
        try {
            m.put("active_domains", inventoryRepo.countByActiveTrue());
        } catch (RuntimeException e) {
            log.debug("Etkin envanter sayısı okunamadı: {}", e.getMessage());
            m.put("active_domains", null);
            m.put("active_domains_error", e.getClass().getSimpleName());
        }
    }

    /** Kilit satırı canlı mı: süresi geçmemiş; biçimi okunamayan süre "tutuluyor" sayılır (bilinmeyen serbest sayılmaz). */
    private boolean lockRowLive(Map<String, Object> row) {
        Object until = row == null ? null : row.get("locked_until");
        Instant untilAt = until == null ? null : parseIsoInstant(String.valueOf(until));
        return untilAt == null || untilAt.toEpochMilli() >= scheduleClock.getAsLong();
    }

    private static Map<String, Object> scanRunMap(com.sitemonitor.service.health.ClusterHealthStore.ScanRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind",        r.kind());
        m.put("last_run",    r.lastRunAt());
        m.put("run_id",      r.runId());
        m.put("by",          r.instanceId());
        m.put("by_pod",      com.sitemonitor.service.health.ClusterHealthStore.podOf(r.instanceId()));
        m.put("duration_ms", r.durationMs());
        m.put("total",       r.total());
        m.put("warnings",    r.warnings());
        m.put("errors",      r.errors());
        m.put("failure",     r.failure());
        m.put("failure_at",  r.failureAt());
        m.put("failure_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(r.failureBy()));
        m.put("finished_at", r.updatedAt());
        return m;
    }

    /**
     * Sistem Sağlığı yükü. Yöntem düzeyinde transaction YOK (2026-12-24): {@code readOnly} transaction açılışta havuzdan
     * bağlantı alıyordu — veritabanı düşük / havuz doluyken tüm {@code /api/admin/system} 503 oluyor ve bellekteki
     * parçalar (JVM, havuz, görev kuyruğu) da kayboluyordu; tam o anda gerekli olanlardı. Her okuma kendi tek
     * deyimidir ve kendi hatasını kendi parçasına yazar.
     */
    public Map<String, Object> getSystemHealth() {
        Map<String, Object> h = new LinkedHashMap<>();

        // Scheduler state — KÜME (2026-10-23, çok pod R2b, MP-34): çalışıyor mu = canlı "cert-check" kilidi (hangi pod'da
        // olursa olsun), son koşu = scan_runs. Bu pod'un kendi bayrağı ayrıca (running_here).
        ScanStatus scan = clusterScanStatus();
        Map<String, Object> schedulerMap = new LinkedHashMap<>();
        schedulerMap.put("running",        scan.running());
        schedulerMap.put("running_on",     scan.runningOn());
        schedulerMap.put("running_on_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(scan.runningOn()));
        schedulerMap.put("running_here",   running.get());
        schedulerMap.put("current_run_id", currentRunId.get());
        schedulerMap.put("last_run_id",    scan.lastRunId() != null ? scan.lastRunId() : lastRunId.get());
        schedulerMap.put("last_run",       scan.lastRun());
        schedulerMap.put("last_run_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(scan.lastRunBy()));
        schedulerMap.put("status_source",  scan.source());
        // Eskiden "sonraki saat başı" varsayılıyordu; cron yapılandırılabilir olduğu için
        // (ör. yarım saatte bir) bu yanlış zaman gösterebiliyordu — artık ifadeden hesaplanıyor.
        schedulerMap.put("next_run",       nextCertificateSweepAt());
        schedulerMap.put("instance_id",    INSTANCE_ID);
        putActiveDomains(schedulerMap);
        // İzleme taramalarını koşturan pod (kira sahibi, 2026-10-09) — bean yoksa alan hiç eklenmez (eski şekil).
        Map<String, Object> leader = sweepLeaderStatus();
        if (leader != null) schedulerMap.put("sweep_leader", leader);
        // Çok pod (2026-10-21, R1-A): geçici DB hatasıyla güvenli tarafta ATLANAN tur sayısı + bu pod'un tuttuğu iş kilitleri.
        // Alanlar yalnız küme kaydı / kilit servisi varken eklenir (eski şekil korunur).
        if (clusterSchedule != null) {
            schedulerMap.put("round_claim_failures", roundClaimFailures.get());
            schedulerMap.put("last_round_claim_failure", lastRoundClaimFailure.get());
            schedulerMap.put("skipped_rounds", skippedRoundsSnapshot());
        }
        if (lockService != null) {
            try { schedulerMap.put("held_locks", lockService.status()); }
            catch (RuntimeException e) { log.debug("Kilit özeti alınamadı: {}", e.toString()); }
        }
        h.put("scheduler", schedulerMap);
        // Yanıtlayan pod (2026-10-23, çok pod R2b, MP-37a): bellek / havuz / yürütücü kartları BU pod'undur — ekran etiketler.
        h.put("served_by", ownerId());
        h.put("served_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(ownerId()));
        // Oturum deposu (2026-10-09): jdbc | memory + canlı oturum sayısı — dağıtım sonrası doğrulama için
        if (sessionStore != null) {
            try { h.put("session_store", sessionStore.status()); } catch (RuntimeException e) { log.debug("Oturum deposu özeti alınamadı: {}", e.toString()); }
        }

        // Sürüm & dağıtım (Sistem kartı): koşan sürüm/commit/ortam/çalışma süresi — detay /api/system/version.
        if (buildInfo != null) {
            BuildInfo.Snapshot b = buildInfo.get();
            Map<String, Object> build = new LinkedHashMap<>();
            build.put("version",        b.version());
            build.put("commit",         b.commitShort());
            build.put("environment",    b.environment());
            build.put("image_version",  b.imageVersion());
            build.put("helm_revision",  b.helmRevision());
            build.put("started_at",     b.jvmStartedAt());
            build.put("uptime_seconds", b.uptimeSeconds());
            h.put("build", build);
        }

        // Distributed lock state (cert-check; satır + süresi — küme gerçeği)
        h.put("lock", scan.lock());

        // Haftalık erişilebilirlik scheduler kartı — açık/duraklatılmış, cron, sıradaki/son çalışma + kilit (şu an çalışıyor mu)
        try {
            Map<String, Object> wa = new LinkedHashMap<>(weeklyAvailabilityReportService.schedulerHealth());
            boolean lockHeld = false;
            try {
                // Canlı satır (inceleme H8, cert-check ile aynı kural): ölmüş pod'un süresi dolmuş satırı "çalışıyor" sayılmaz
                List<Map<String, Object>> waRows = jdbcTemplate.queryForList(
                    "SELECT locked_by, locked_until FROM scheduler_lock WHERE name = ?", "weekly-availability");
                lockHeld = waRows != null && waRows.stream().anyMatch(this::lockRowLive);
            } catch (Exception ignore) { /* lock tablosu yoksa/erişilemezse running=false varsay */ }
            wa.put("running", lockHeld);
            h.put("weekly_availability", wa);
        } catch (Exception e) {
            h.put("weekly_availability", errorPart("Haftalık erişilebilirlik durumu", e));
        }

        // HikariCP pool stats
        try {
            if (dataSource instanceof HikariDataSource hds) {
                var pool = hds.getHikariPoolMXBean();
                Map<String, Object> poolMap = new LinkedHashMap<>();
                poolMap.put("active",   pool.getActiveConnections());
                poolMap.put("idle",     pool.getIdleConnections());
                poolMap.put("total",    pool.getTotalConnections());
                poolMap.put("waiting",  pool.getThreadsAwaitingConnection());
                poolMap.put("max_size", hds.getMaximumPoolSize());
                h.put("pool", poolMap);
            }
        } catch (Exception e) {
            h.put("pool", errorPart("Bağlantı havuzu durumu", e));
        }

        // certCheckExecutor task queue stats
        try {
            Map<String, Object> ex = new LinkedHashMap<>();
            ex.put("queue_size",      certCheckExecutor.getQueueSize());
            ex.put("queue_capacity",  certCheckExecutor.getQueueCapacity());
            ex.put("active_count",    certCheckExecutor.getActiveCount());
            ex.put("pool_size",       certCheckExecutor.getPoolSize());
            ex.put("core_pool_size",  certCheckExecutor.getCorePoolSize());
            ex.put("max_pool_size",   certCheckExecutor.getMaxPoolSize());
            ex.put("completed_tasks", certCheckExecutor.getThreadPoolExecutor().getCompletedTaskCount());
            // Doygunluk göstergeleri: taşan görev sayacı (CallerRuns) + kuyruk %80 eşiği.
            ex.put("caller_runs",     com.sitemonitor.config.WebConfig.CALLER_RUNS.get());
            ex.put("saturated",       certCheckExecutor.getQueueSize() > certCheckExecutor.getQueueCapacity() * 0.8
                                      || (certCheckExecutor.getActiveCount() >= certCheckExecutor.getMaxPoolSize()
                                          && certCheckExecutor.getQueueSize() > 0));
            ex.put("jvm_start_time", ISO.format(Instant.ofEpochMilli(
                    ManagementFactory.getRuntimeMXBean().getStartTime())));
            h.put("executor_pool", ex);
        } catch (Exception e) {
            h.put("executor_pool", errorPart("Görev kuyruğu durumu", e));
        }

        // JVM memory
        Runtime rt = Runtime.getRuntime();
        long maxMem   = rt.maxMemory();
        long totalMem = rt.totalMemory();
        long freeMem  = rt.freeMemory();
        long usedMem  = totalMem - freeMem;
        Map<String, Object> memMap = new LinkedHashMap<>();
        memMap.put("used_mb",  usedMem  / (1024 * 1024));
        memMap.put("free_mb",  freeMem  / (1024 * 1024));
        memMap.put("total_mb", totalMem / (1024 * 1024));
        memMap.put("max_mb",   maxMem   / (1024 * 1024));
        memMap.put("used_pct", maxMem > 0 ? (int)(usedMem * 100L / maxMem) : 0);
        h.put("memory", memMap);

        // Scan statistics — KÜME (MP-34): son koşu hangi pod'da olursa olsun; alarm = canlı kilit yok VE son koşu ≥ 2 saat.
        boolean scanAlarm = scan.stale();
        Map<String, Object> scanMap = new LinkedHashMap<>();
        scanMap.put("last_run",    scan.lastRun());
        scanMap.put("last_run_kind", scan.lastRunKind());
        scanMap.put("last_run_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(scan.lastRunBy()));
        scanMap.put("duration_ms", scan.durationMs() != null ? scan.durationMs() : 0L);
        scanMap.put("total",       scan.total() != null ? scan.total() : 0);
        scanMap.put("warnings",    scan.warnings() != null ? scan.warnings() : 0);
        scanMap.put("errors",      scan.errors() != null ? scan.errors() : 0);
        scanMap.put("last_failure", scan.lastFailure());   // null = son tur temiz bitti
        scanMap.put("last_failure_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(scan.lastFailureBy()));
        scanMap.put("source",      scan.source());
        Map<String, Object> runsMap = new LinkedHashMap<>();
        for (String k : List.of(com.sitemonitor.service.health.ClusterHealthStore.KIND_HOURLY,
                com.sitemonitor.service.health.ClusterHealthStore.KIND_FULL, com.sitemonitor.service.health.ClusterHealthStore.KIND_STALE)) {
            var r = scan.runs().get(k);
            if (r != null) runsMap.put(k, scanRunMap(r));
        }
        scanMap.put("runs",        runsMap);
        h.put("scan",       scanMap);
        h.put("scan_alarm", scanAlarm);

        // Denetim izi boşluğu: DB'ye yazılamayıp fallback dosyasına düşen kayıtlar. H paketi B7 (2026-11-26): her pod kendi
        // dosyasını DB okunabilir olunca kendiliğinden geri aktarır (AuditService.replayFallback); sayaç YANITLAYAN pod'un
        // dosyasıdır — hangi pod olduğu audit_fallback_pending_pod ile söylenir (küme toplamı değil).
        try {
            h.put("audit_fallback_pending", auditService.pendingFallbackAuditCount());
        } catch (Exception e) {
            h.put("audit_fallback_pending", -1L);   // bilinmiyor ≠ temiz
        }
        h.put("audit_fallback_pending_pod", AuditService.podName());

        h.put("timestamp", ISO.format(Instant.now()));
        return h;
    }

    /**
     * Force-releases the scheduler lock and resets the in-process guard. ADMIN only.
     *
     * <p><b>Bırakılan kilidin durumunu DÖNER</b> (kim tutuyordu, ne zamandan beri, hangi koşum).
     * Bu ucun varlık sebebi "takılmış bir koşum"dur ve o koşumun sahibi tanının kendisidir; kilit
     * silindikten sonra o bilgi hiçbir yerde kalmıyordu, denetim satırı da boş yazılıyordu.
     *
     * @return silinen kilit satırının alanları; kilit yoksa {@code {"held": false}}
     */
    public Map<String, Object> forceReleaseLock() {
        Map<String, Object> before = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT * FROM scheduler_lock WHERE name = ?", "cert-check");
            if (rows.isEmpty()) {
                before.put("held", false);
            } else {
                before.put("held", true);
                before.putAll(rows.get(0));
            }
        } catch (Exception e) {
            // Okunamadıysa serbest bırakma YİNE yapılır: tanı bilgisi işlemin önüne geçmez.
            before.put("held", "unknown");
            log.warn("forceReleaseLock: kilit satırı okunamadı: {}", e.getMessage());
        }
        try {
            jdbcTemplate.update("DELETE FROM scheduler_lock WHERE name = ?", "cert-check");
        } catch (Exception e) {
            log.warn("forceReleaseLock: could not delete lock row: {}", e.getMessage());
        }
        // Bu pod'un tutuşu da unutulur (2026-10-21): takılmış koşu artık "kilit bende" sanıp sonuç yazmaz, yenileyici satırı
        // geri yazmaz; yeni koşu kilidi yeniden alabilir.
        if (lockService != null) lockService.forget("cert-check");
        before.put("in_process_running_before", running.get());
        before.put("run_id_before", currentRunId.get());
        running.set(false);
        currentRunId.set("");
        log.warn("Scheduler lock force-released by admin [instance={}]", INSTANCE_ID);
        return before;
    }

    /** HTTP/Keyword/Sayfa izlemesi vekil üzerinden mi (2026-09-21)? Bean yoksa doğrudan. */
    private boolean viaProxyFor(String url, String mode) {
        return proxyPolicy != null && proxyPolicy.decide(url, mode).viaProxy();
    }

    List<Map<String, Object>> loadDomainsFromInventory() {   // paket-görünür: test
        List<CertificateInventory> items = inventoryRepo.findByActiveTrueOrderByDomainAsc();
        List<Map<String, Object>> result = new ArrayList<>();
        for (CertificateInventory item : items) {
            // Elle yüklenen sertifika (2026-10-06) ağ süpürmesine GİRMEZ: kendi çevrim-dışı adımı var
            // (runManualCertificateStep). Ağ turu, kesinti aritmetiği ve metrikleri manuel kayıt yokken bugünküyle aynı.
            if (item.isManual()) continue;
            // Map.of null DEĞER KABUL ETMEZ; zaman aşımı çoğu kayıtta boştur (global ayar
            // kullanılır) — o yüzden değiştirilebilir harita ve yalnız DOLU ise konur.
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("domain",    item.getDomain());
            row.put("port",      item.getPort());
            row.put("use_proxy", Boolean.TRUE.equals(item.getUseProxy()));
            row.put("tls_mode",  item.getTlsMode() == null ? "" : item.getTlsMode());
            if (item.getTimeoutSeconds() != null) row.put("timeout_seconds", item.getTimeoutSeconds());
            if (item.getCheckIntervalHours() != null) row.put("check_interval_hours", item.getCheckIntervalHours());
            result.add(row);
        }
        log.info("Loaded {} active domains from inventory", result.size());
        return result;
    }

    /**
     * Alan başına kontrol sıklığı (2026-09-12): {@code check_interval_hours} dolu olan alan, son kontrolünün
     * üzerinden o kadar saat geçmediyse bu süpürmeden ÇIKARILIR. Boş/1 = her süpürme (eski davranış).
     * Hiç kontrol edilmemiş alan her zaman girer. Saatlik VE stale süpürmesi bu süzgeci kullanır;
     * elle tetik ({@code runCheck()} / "Şimdi kontrol et") KULLANMAZ.
     */
    List<Map<String, Object>> dueForScheduledSweep(List<Map<String, Object>> domains) {
        return dueForScheduledSweep(domains, true);
    }

    /**
     * @param allowTighten sıklaştırma (S1 madde 2) uygulanabilir mi — elle yüklenen sertifika adımı (çevrim-dışı; sertifika
     *                     yalnız yüklemeyle değişir) {@code false} verir.
     */
    List<Map<String, Object>> dueForScheduledSweep(List<Map<String, Object>> domains, boolean allowTighten) {
        return scheduledSweepPlan(domains, allowTighten).due();
    }

    /**
     * Süpürme planı: vadesi gelen satırlar + bunlardan YALNIZ sıklaştırmayla (kendi aralığı dolmadan) eklenenlerin alan adları
     * (saatlik tur bu kümeyi toplu kesinti oranından çıkarır — S1 inceleme H1).
     */
    record SweepPlan(List<Map<String, Object>> due, Set<String> tightenedOnly) {}

    SweepPlan scheduledSweepPlan(List<Map<String, Object>> domains, boolean allowTighten) {
        Instant now = Instant.now();
        Set<String> tightenedOnly = new HashSet<>();
        List<Map<String, Object>> due = new ArrayList<>(domains.size());
        int skipped = 0;
        int tightened = 0;
        // TOPLU okuma: eskiden alan başına ayrı findById atılıyordu. Metot saatlik sweep'ten VE
        // 5 DAKİKADA BİR koşan stale sweep'inden çağrılıyor; 1000 domain'in çoğuna alan-başına
        // sıklık verildiğinde bu, 5 dakikada bir ~1000 tekil SELECT demekti. Tek pod / 100
        // eşzamanlı kullanıcı kısıtında bedava önlenebilir bir yük. Desen: enrich* teamNameMap.
        List<String> needLookup = new ArrayList<>();
        for (Map<String, Object> d : domains) {
            Integer hours = (Integer) d.get("check_interval_hours");
            if (hours != null && hours > 1 && d.get("domain") != null) needLookup.add((String) d.get("domain"));
        }
        Map<String, com.sitemonitor.model.LatestCheck> latestByDomain = new HashMap<>();
        if (!needLookup.isEmpty()) {
            for (var lc : latestCheckRepo.findAllById(needLookup))
                if (lc.getDomain() != null) latestByDomain.put(lc.getDomain(), lc);
        }
        List<Map<String, Object>> notDue = new ArrayList<>();
        for (Map<String, Object> d : domains) {
            Integer hours = (Integer) d.get("check_interval_hours");
            if (hours == null || hours <= 1) { due.add(d); continue; }
            var lc = latestByDomain.get((String) d.get("domain"));
            Instant last = parseIsoInstant(lc == null ? null : lc.getCheckedAt());
            // 5 dk tolerans: cron tam saatte, kontrol birkaç sn sürer — "23 sa 59 dk" yüzünden bir tur kaçmasın.
            if (last == null || !last.plus(hours, ChronoUnit.HOURS).minus(5, ChronoUnit.MINUTES).isAfter(now)) due.add(d);
            else notDue.add(d);
        }
        // Sıklaştırma (2026-12-03, S1 madde 2; ayar varsayılan KAPALI): aralığı dolmamış kayıt hata / açık alarm / süre /
        // plan nedeniyle her saatlik turda alınır. Ayar kapalıyken ya da aralığı dolmamış kayıt yokken HİÇ sorgu atılmaz.
        java.util.function.Function<String, String> tighten = notDue.isEmpty() || !allowTighten ? null
                : certTighteningRule(notDue.stream().map(m -> (String) m.get("domain")).toList(), latestByDomain);
        for (Map<String, Object> d : notDue) {
            String domain = (String) d.get("domain");
            var lc = latestByDomain.get(domain);
            if (tighten != null && com.sitemonitor.service.certexpiry.CertIntervalTightening.pastFloor(
                    parseIsoInstant(lc == null ? null : lc.getCheckedAt()), now) && tighten.apply(domain) != null) {
                due.add(d);
                if (domain != null) tightenedOnly.add(domain);
                tightened++;
            } else {
                skipped++;
            }
        }
        if (skipped > 0) log.info("Scheduled sweep: {} domain(s) skipped — own interval not due yet", skipped);
        if (tightened > 0) log.info("Scheduled sweep: {} domain(s) checked before their own interval — tightened (error / alert / expiry / plan)", tightened);
        return new SweepPlan(due, tightenedOnly.isEmpty() ? Set.of() : Set.copyOf(tightenedOnly));
    }

    /** Sıklaştırmanın açık sertifika alarmı okuması — isteğe bağlı (elle kurulan testlerde yok → "alarm yok" sayılır). */
    @Autowired(required = false)
    private com.sitemonitor.repository.AlertEventRepository certTightenAlertRepo;

    /**
     * Sıklaştırma kuralı (S1 madde 2): ayar kapalıyken {@code null} (sorgu YOK). Açıkken verilen alan adları için envanter
     * (tier + plan günü), açık sertifika alarmı olan alan adları ve eşikler TEKER toplu okumayla; dönen işlev alan adı →
     * neden ya da null. Okuma hatası {@code null} (sıklaştırma yok — yalnız ek kontrol eksik kalır, hiçbir kontrol atlanmaz).
     */
    java.util.function.Function<String, String> certTighteningRule(List<String> domains,
                                                                   Map<String, com.sitemonitor.model.LatestCheck> latestByDomain) {
        if (domains == null || domains.isEmpty()) return null;
        try {
            if (appSettings == null
                    || !appSettings.getBoolean(com.sitemonitor.service.certexpiry.CertIntervalTightening.KEY, false)) return null;
            Map<String, CertificateInventory> inv = new HashMap<>();
            for (CertificateInventory i : inventoryRepo.findByDomainIn(domains)) {
                if (i.getDomain() != null) inv.putIfAbsent(i.getDomain(), i);
            }
            Set<String> openAlarm = new HashSet<>();
            if (certTightenAlertRepo != null) {
                openAlarm.addAll(certTightenAlertRepo.findOpenDomainsByAlertTypes(EscalationService.CERT_ALERT_TYPES));
            }
            ThresholdResolution th = ThresholdResolution.load(thresholdRepo, null);
            Instant nowAt = Instant.now();
            java.time.LocalDate today = com.sitemonitor.service.certexpiry.CertIntervalTightening.today(nowAt);
            return domain -> {
                var lc = latestByDomain.get(domain);
                CertificateInventory i = inv.get(domain);
                // Elle yüklenen sertifika ağ süpürmesine girmez — sıklaştırma nedeni de yok (S1 inceleme L2)
                if (i != null && i.isManual()) return null;
                return com.sitemonitor.service.certexpiry.CertIntervalTightening.reason(
                        lc == null ? null : lc.getStatus(),
                        lc == null ? null : com.sitemonitor.service.certexpiry.CertIntervalTightening.daysLeft(
                                lc.getNotAfter(), lc.getDaysRemaining(), nowAt),
                        th.warningDays(i == null ? null : i.getTier()), openAlarm.contains(domain),
                        i == null ? null : i.getRenewalPlannedAt(), today);
            };
        } catch (RuntimeException e) {
            log.warn("Sertifika kontrol sıklaştırması okunamadı — bu tur yalnız kendi aralığı: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Tek kaydın sıklaştırma nedeni (sağlık paneli: "sıradaki kontrol" ve açıklama) — aynı kural; ayar kapalıyken / aralık
     * saatlikken null. Kaydın son kontrolü verilmezse okunur.
     */
    public String certTighteningReason(CertificateInventory inv, com.sitemonitor.model.LatestCheck lc) {
        if (inv == null || inv.getDomain() == null || inv.isManual()) return null;
        Integer hours = inv.getCheckIntervalHours();
        if (hours == null || hours <= 1) return null;
        Map<String, com.sitemonitor.model.LatestCheck> m = new HashMap<>();
        if (lc != null) m.put(inv.getDomain(), lc);
        var rule = certTighteningRule(List.of(inv.getDomain()), m);
        return rule == null ? null : rule.apply(inv.getDomain());
    }

    private static Instant parseIsoInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return Instant.parse(iso.endsWith("Z") ? iso : iso + "Z"); }
        catch (Exception e) {
            try { return java.time.LocalDateTime.parse(iso).toInstant(java.time.ZoneOffset.UTC); }
            catch (Exception e2) { return null; }
        }
    }

    /** Map.of rejects nulls, so inventory maps carry "" for unset tls_mode. */
    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private void ensureDefaultThreshold() {
        if (thresholdRepo.count() == 0) {
            AlertThreshold t = new AlertThreshold();
            t.setName("default");
            t.setWarningDays(defaultWarningDays);
            t.setHighDays(defaultHighDays);
            t.setCriticalDays(defaultCriticalDays);
            t.setReAlertIntervalHours(defaultReAlertHours);
            t.setActive(true);
            thresholdRepo.save(t);
            log.info("Default alert threshold created (warning={}d, high={}d, critical={}d, reAlert={}h)",
                    defaultWarningDays, defaultHighDays, defaultCriticalDays, defaultReAlertHours);
        }
    }

    /** Per-monitör kontrol sıklığı kapısı: monitör son kontrolünden bu yana intervalSeconds dolmadıysa bu
     *  sweep'te ATLA (gerçek "check frequency"). True dönerse "şimdi kontrol edildi" olarak işaretler. */
    /** checkDue() durum map'inden canlı monitör setinde OLMAYAN anahtarları atar; atılan sayıyı döner.
     *  Silinen monitörlerin "type:id" anahtarları aksi halde süresiz birikirdi (uzun uptime sızıntısı). */
    int pruneMonitorCheckState(java.util.Set<String> liveKeys) {
        int before = lastMonitorCheckAt.size();
        // Tur anahtarları ("round:…") izleme değildir — budanırsa sıradaki tık DB'den yeniden okur, yine de dokunma.
        lastMonitorCheckAt.keySet().removeIf(k -> !k.startsWith(ROUND_KEY_PREFIX) && !liveKeys.contains(k));
        return before - lastMonitorCheckAt.size();
    }

    /** Liderlik bırakılınca: izleme vade önbelleğinin izleme anahtarları atılır (tur anahtarları kalır). @return atılan sayı */
    int clearMonitorCheckState() {
        int before = lastMonitorCheckAt.size();
        lastMonitorCheckAt.keySet().removeIf(k -> !k.startsWith(ROUND_KEY_PREFIX));
        return before - lastMonitorCheckAt.size();
    }

    /** Test / tanı: izleme vade önbelleğindeki İZLEME anahtarı sayısı (tur anahtarları hariç). */
    int monitorCheckStateSize() {
        return (int) lastMonitorCheckAt.keySet().stream().filter(k -> !k.startsWith(ROUND_KEY_PREFIX)).count();
    }

    /**
     * Pod başına günlük budama (2026-10-23, çok pod R2b, MP-37d): izleme vade önbelleği eskiden yalnız gece temizliğinde —
     * 'nightly-cleanup'ı KAZANAN pod'da — budanıyordu; o geceyi hiç kazanamayan lider pod'un önbelleği silinmiş izlemelerin
     * anahtarlarıyla büyüyordu. Her pod KENDİ önbelleğini budar (kilit yok — yalnız kendi belleği). Önbellekte izleme anahtarı
     * yoksa (takipçi) veritabanına hiç gidilmez. Hata sessiz (WARN).
     */
    @Scheduled(cron = "${site.monitor.scheduler.monitor-state-prune-cron:0 50 3 * * *}", zone = ZONE_IST)
    public void pruneOwnMonitorCheckState() {
        if (stopping()) return;
        if (monitorCheckStateSize() == 0) return;
        try {
            int pruned = pruneMonitorCheckState(collectLiveMonitorKeys());
            if (pruned > 0) log.info("İzleme vade önbelleği budandı: {} silinmiş izleme anahtarı [instance={}]", pruned, INSTANCE_ID);
        } catch (Exception e) {
            log.warn("İzleme vade önbelleği budanamadı (yarın yeniden): {}", e.getMessage());
        }
    }

    /** Küme zamanlama tablosundan silinmiş izlemelerin satırlarını atar (gece temizliği, tek pod); hata sessiz. */
    private int pruneClusterSchedule(java.util.Set<String> liveKeys) {
        if (clusterSchedule == null) return 0;
        try {
            return clusterSchedule.prune(liveKeys);
        } catch (Exception e) {
            log.warn("Küme zamanlama tablosu budanamadı: {}", e.getMessage());
            return 0;
        }
    }

    /** Tüm monitör tiplerinin canlı "type:id" anahtarları (checkDue ile aynı format). Gecelik maliyet önemsiz. */
    private java.util.Set<String> collectLiveMonitorKeys() {
        java.util.Set<String> live = new java.util.HashSet<>();
        portMonitorRepo.findAll().forEach(m -> live.add("port:" + m.getId()));
        keywordMonitorRepo.findAll().forEach(m -> live.add("keyword:" + m.getId()));
        httpMonitorRepo.findAll().forEach(m -> live.add("http:" + m.getId()));
        domainMonitorRepo.findAll().forEach(m -> live.add("domain:" + m.getId()));
        pingMonitorRepo.findAll().forEach(m -> live.add("ping:" + m.getId()));
        dnsMonitorRepo.findAll().forEach(m -> live.add("dns:" + m.getId()));
        pageMonitorRepo.findAll().forEach(m -> live.add("page:" + m.getId()));
        pageSpeedMonitorRepo.findAll().forEach(m -> live.add("pagespeed:" + m.getId()));
        scriptedMonitorRepo.findAll().forEach(m -> live.add("scripted:" + m.getId()));
        if (dbQueryMonitorRepo != null) dbQueryMonitorRepo.findAll().forEach(m -> live.add("dbquery:" + m.getId()));
        return live;
    }

    /** Tek bir ağ kontrolünün sweep'te beklenebileceği en uzun süre (izleme zaman aşımı tavanı + pay). */
    static final long NETWORK_CHECK_MAX_WAIT_MS = 180_000L;

    /** Ağ kontrolünü certCheckExecutor'a (20/50, kuyruk 1000) gönderir; dönen Supplier.get() join eder
     *  ve CompletionException'ı soyar → mevcut per-monitör catch blokları orijinal hatayı aynen görür.
     *  4-thread'lik scheduling pool'u monitör sayısıyla büyüyen bloklu ağ I/O'suyla doymasın (F1, CPU
     *  denetimi). Kuyruk dolarsa CallerRunsPolicy task'ı sweep thread'inde koşturur → sweep bugünkü
     *  sıralı davranışa kendiliğinden geri düşer (backpressure); RejectedExecutionException imkânsız. */
    private <R> java.util.function.Supplier<R> startNetworkCheck(java.util.function.Supplier<R> task) {
        if (certCheckExecutor == null) return task;   // savunma (test/bootstrap)
        // Süre tavanı (prod kapısı 2026-09-25, Y-3 / eski Y21): join süresiz bekliyordu — askıda kalan tek bir
        // kontrol sweep iş parçacığını ve sonraki turları kilitlerdi. İzleme zaman aşımı en çok 120 sn
        // (MonitoringController.clampTimeoutMs); tavan bunun üstünde, yalnız gerçekten takılanı keser.
        java.util.concurrent.CompletableFuture<R> f =
                java.util.concurrent.CompletableFuture.supplyAsync(task, certCheckExecutor)
                        .orTimeout(NETWORK_CHECK_MAX_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        return () -> {
            try {
                return f.join();
            } catch (java.util.concurrent.CompletionException ce) {
                Throwable c = ce.getCause() != null ? ce.getCause() : ce;
                if (c instanceof RuntimeException re) throw re;
                if (c instanceof Error err) throw err;
                throw new RuntimeException(c);
            }
        };
    }

    /** Öksüz-alarm temizliği (monitör findAll + TÜM açık alarm taraması) her 30 sn'lik sweep'te
     *  koşmasın: amacı rename/silme sonrası takılı alarmları kapatmak — 5 dk kadans fazlasıyla
     *  yeterli (F5). İlk çağrı her zaman due (restart sonrası hemen temizlik). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastOrphanCleanupAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Value("${site.monitor.orphan-cleanup-interval-ms:300000}")
    private long orphanCleanupIntervalMs;

    private boolean orphanCleanupDue(String type) {
        long now = System.currentTimeMillis();
        Long last = lastOrphanCleanupAt.get(type);
        if (last != null && now - last < orphanCleanupIntervalMs) return false;
        lastOrphanCleanupAt.put(type, now);
        return true;
    }

    /** Manuel tetik (UI "şimdi kontrol et"): raw Thread yerine certCheckExecutor'a atılır (F4);
     *  runCheck içindeki scheduler kilidi mükerrer tetikleri no-op'lar. */
    public void triggerManualCheck() {
        certCheckExecutor.execute(this::runCheck);
    }

    /**
     * Yeni envanter eklenince ANINDA tek-domain sertifika kontrolü (async, certCheckExecutor).
     * latest_checks satırı saniyeler içinde oluşur → kalem Genel Bakış'ta gecikmeden görünür ve
     * sonraki kontrollere dahil olur (aksi halde yalnız 5-dk stale sweep / saatlik sweep yakalıyordu).
     * Hata yutulur — envanter ekleme akışını asla kırmaz.
     */
    public void checkSingleDomainAsync(String domain, int port, boolean forceProxy, String tlsMode) {
        if (certCheckExecutor == null || domain == null || domain.isBlank()) return;
        int p = port > 0 ? port : 443;
        certCheckExecutor.execute(() -> {
            try {
                Map<String, Object> result = new java.util.LinkedHashMap<>(checkerService.check(domain, p, forceProxy, tlsMode));
                result.put("run_id", "inventory-add");
                certService.saveResult(result);
                certService.evictAllCaches();
                // Alarm da ANINDA (kullanıcı isteği 2026-09-22): 14 günü kalmış bir sertifika eklendiğinde bir sonraki saatlik
                // sweep'i beklemeden aynı eskalasyon hattından geçer (eşik/tier/suppression/re-alert kuralları birebir aynı).
                // Ağ kesintisi bayrağı açıkken sweep de işlemez → burada da işlenmez; ayar kapalıysa yine atlanır.
                if (!networkOutage().isActive() && appSettings.getBoolean("site.monitor.expiry.alert-enabled", true)) {
                    try { escalationService.processResults(java.util.List.of(result)); }
                    catch (Exception e) { log.warn("Yeni envanter anında alarm değerlendirmesi başarısız {}: {}", domain, e.getMessage()); }
                }
                log.info("Yeni envanter anında kontrol edildi (alarm değerlendirmesi dâhil): {}:{}", domain, p);
            } catch (Exception e) {
                log.warn("Yeni envanter anında kontrol başarısız {}: {}", domain, e.getMessage());
            }
        });
    }

    /** GRID: nextDue'yu now'u geçene dek interval adımlarıyla ilerletir (catch-up clamp — kapalılık
     *  sonrası burst yok, tek çalıştırma + gelecekteki ilk grid noktası). Saf/statik → birim test edilir. */
    static long nextDueAfter(long nextDue, long now, long intervalMs) {
        // 2026-10-09 (sonsuz döngü savunması): eskiden "while (nextDue <= now) nextDue += interval" — veritabanındaki
        // bozuk/çok eski bir vade (0, negatif) ya da ≤ 0 aralık zamanlayıcıyı milyarlarca turda (ya da sonsuza dek)
        // dondurabilirdi. Aynı sonuç (now'dan BÜYÜK ilk ızgara noktası) tek adımda hesaplanır.
        if (nextDue > now) return nextDue;
        long step = Math.max(1L, intervalMs);
        long behind = now - nextDue;
        if (behind < 0) return now + step;                   // taşma (aşırı negatif vade): ızgara anlamsız, şimdiden başla
        return nextDue + (behind / step + 1) * step;
    }

    /** Per-monitör kontrol sıklığı kapısı — GRID semantiği (2026-08-03): map SONRAKİ VADEYİ tutar ve vade
     *  hep sabit interval adımlarıyla ilerler. Eski davranış son FİİLÎ çalıştırmayı damgalıyordu; sweep
     *  periyodu (fixedDelay + en yavaş kontrol) 60sn'yi aşınca 5 dk'lık monitör ~6+ dk'da bir koşuyordu.
     *  Grid'de gecikme bir sonraki vadeye taşınmaz → uzun vadeli ortalama tam olarak intervalSeconds olur.
     *
     *  <p>2026-10-09: karar KÜME GENELİ ({@link #clusterDue}) — vade veritabanında, sahiplenme koşullu UPDATE;
     *  çok pod'da izleme aralık başına bir kez yoklanır. Tek pod'da zamanlama aynıdır. */
    private boolean checkDue(String type, Long id, Integer intervalSeconds) {
        return checkDue(type, id, intervalSeconds, intervalSeconds);
    }

    /** {@link #checkDue(String, Long, Integer)} + ayrı NOMİNAL aralık: alan adı izlemesi her turda rastgele
     *  kısaltılmış (jitter) aralık verir; "aralık kısaltıldı mı" tespiti titremeyen taban aralığa bakmalı. */
    private boolean checkDue(String type, Long id, Integer intervalSeconds, Integer nominalSeconds) {
        if (id == null) return true;
        int sec = intervalSeconds != null && intervalSeconds > 0 ? intervalSeconds : 60;
        int nominal = nominalSeconds != null && nominalSeconds > 0 ? Math.max(nominalSeconds, sec) : sec;
        long intervalMs = sec * 1000L;
        return clusterDue(type + ":" + id, nominal * 1000L,
                (prev, nowMs) -> prev > nowMs ? nowMs + intervalMs : nextDueAfter(prev, nowMs, intervalMs));
    }

    /** Vade ilerletme kuralı: (önceki vade, şimdi) → yeni vade. İlk görüşte önceki = şimdi. */
    @FunctionalInterface
    interface DueAdvance {
        long next(long previousDue, long nowMs);
    }

    /** Süpürme turu anahtarlarının öneki (izleme anahtarlarıyla aynı tabloda; gece budamasına girmez). */
    static final String ROUND_KEY_PREFIX = com.sitemonitor.service.schedule.ClusterScheduleService.ROUND_PREFIX;

    /**
     * Küme geneli vade kapısı (2026-10-09). Önce bu pod'un önbelleği ({@link #lastMonitorCheckAt}): bilinen vade
     * gelmediyse veritabanına hiç gidilmez. Vadesi gelmiş görünüyorsa karar {@code monitor_check_schedule}'daki
     * koşullu UPDATE'tir — aynı vadeyi yalnız bir pod sahiplenir; diğer pod'lar ilerletilmiş vadeyi okuyup atlar.
     * Bean yoksa (manuel kurulum/test) ya da veritabanı hata verirse ESKİ bellek içi davranış ({@link #localDue}).
     *
     * <p>Önbellek DB'nin GERİSİNDE kalabilir ama ilerisinde olamaz (vade yalnız ileri gider; tek istisna kısaltılmış
     * aralık, o da {@code ClusterScheduleService.isDue} ile yakalanır) → "önbellek henüz değil diyorsa atla" güvenlidir.
     */
    boolean clusterDue(String key, long nominalMs, DueAdvance advance) {
        return clusterClaim(key, nominalMs, advance, 0L, null);
    }

    /**
     * {@link #clusterDue} gövdesi; {@code runLeaseMs > 0} → İKİ AŞAMALI tur sahiplenmesi (satır {@code şimdi + runLease}'e,
     * ızgara vadesi {@code runOut}'a: [0] önceki vade, [1] koşu kirasının değeri).
     *
     * <p><b>Hata kuralı (2026-10-21, çok pod R1-A, MP-11 — "güvenli taraf"):</b>
     * <ul>
     *   <li>Tablo YOK ({@link org.springframework.jdbc.BadSqlGrammarException}, ilk açılış / manuel kurulum): eski bellek içi
     *       davranış ({@link #localDue}) — izleme durmaz.</li>
     *   <li>Geçici hata (bağlantı havuzu dolu, zaman aşımı, kilitlenme): tur anahtarı ({@code round:…}) iki kez yeniden
     *       denenir ({@link #roundClaimRetryDelaysMs}), yine düşerse tur ATLANIR (false + WARN + System Health sayacı) —
     *       eskiden bellek içi karar ilk görüşte "evet" diyordu ve başka pod'un koşturduğu haftalık raporu İKİNCİ kez
     *       gönderiyordu. İzleme anahtarı yalnız bu pod liderliğin DOĞRULANMIŞ güvenli penceresindeyse yerel karara düşer
     *       (lider izlemeyi kesmez), değilse false (takipçi ikinci lider gibi yoklamaz).</li>
     * </ul>
     */
    private boolean clusterClaim(String key, long nominalMs, DueAdvance advance, long runLeaseMs, long[] runOut) {
        boolean round = key.startsWith(ROUND_KEY_PREFIX);
        long nowMs = scheduleClock.getAsLong();
        Boolean r = clusterClaimOrNull(key, nominalMs, advance, runLeaseMs, runOut,
                round && roundClaimRetryDelaysMs != null ? roundClaimRetryDelaysMs : new long[0]);
        if (r != null) return r;
        if (round) {
            noteRoundClaimFailure(key, nowMs);
            log.warn("Küme tur kaydı okunamadı ({}) — bu tur GÜVENLİ TARAFTA atlandı (başka pod koşturmuş olabilir; sonraki "
                    + "tık yeniden dener)", key);
            return false;
        }
        return withinConfirmedLeaderWindow(nowMs) && localDue(key, nowMs, advance);
    }

    /** Tur sahiplenmesi geçici hatayla düştü: sayaç + son hata (System Health). */
    private void noteRoundClaimFailure(String key, long nowMs) {
        roundClaimFailures.incrementAndGet();
        lastRoundClaimFailure.set(ISO.format(Instant.ofEpochMilli(nowMs)) + " " + key);
    }

    /**
     * {@link #clusterClaim}'in sorgu kısmı: karar (true / false) ya da {@code delays} kadar yeniden denemeden sonra hâlâ GEÇİCİ
     * hata → {@code null} (karar çağıranın — tur türüne göre koşar ya da atlar). Tablo yoksa eski yerel karar.
     */
    private Boolean clusterClaimOrNull(String key, long nominalMs, DueAdvance advance, long runLeaseMs, long[] runOut,
                                       long[] delays) {
        long nowMs = scheduleClock.getAsLong();
        if (clusterSchedule == null) return localDue(key, nowMs, advance);
        Long cached = lastMonitorCheckAt.get(key);
        if (cached != null && !com.sitemonitor.service.schedule.ClusterScheduleService.isDue(cached, nowMs, nominalMs)) {
            return false;                                        // hızlı yol: vade gelmedi, sorgu yok
        }
        Exception failure = null;
        for (int attempt = 0; attempt <= delays.length; attempt++) {
            if (attempt > 0 && !sleepQuietly(delays[attempt - 1])) break;
            // R4: yeniden deneme beklemesi (cron turunda ~30 sn) içinde kapanış başladıysa yeni tur ALINMAZ — ölmekte olan pod
            // hatırlatmayı / özeti başlatıp yarıda kesilmesin.
            if (attempt > 0 && stopping()) return false;
            try {
                com.sitemonitor.service.schedule.ClusterScheduleService.Claim claim;
                if (runLeaseMs > 0) {
                    long[] prev = {nowMs};
                    claim = clusterSchedule.claimRun(key, nowMs, nominalMs, cached, runLeaseMs, prev);
                    if (runOut != null && runOut.length >= 2) {
                        runOut[0] = prev[0];
                        runOut[1] = claim.nextDueAt() == null ? -1L : claim.nextDueAt();
                    }
                } else {
                    claim = clusterSchedule.claim(key, nowMs, nominalMs, cached, prev -> advance.next(prev, nowMs));
                }
                if (claim.nextDueAt() != null) lastMonitorCheckAt.put(key, claim.nextDueAt());
                else lastMonitorCheckAt.remove(key);             // yarış kaybedildi → sıradaki turda DB'den okunur
                return claim.due();
            } catch (org.springframework.jdbc.BadSqlGrammarException e) {
                warnClusterScheduleFallback(key, e);             // tablo yok: bilinçli eski (tek pod) davranış
                return localDue(key, nowMs, advance);
            } catch (Exception e) {
                failure = e;
            }
        }
        warnClusterScheduleFallback(key, failure == null ? new IllegalStateException("kesildi") : failure);
        return null;
    }

    /** Uyur; kesilirse bayrağı geri koyup false döner. */
    private static boolean sleepQuietly(long ms) {
        if (ms <= 0) return true;
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Eski (pod'a özel) bellek içi GRID kapısı — birebir 2026-08-03 davranışı; bean yokken ve DB hatasında. */
    private boolean localDue(String key, long nowMs, DueAdvance advance) {
        Long nextDue = lastMonitorCheckAt.get(key);
        if (nextDue == null) {                                   // ilk görüş: hemen çalıştır, grid'i başlat
            lastMonitorCheckAt.put(key, advance.next(nowMs, nowMs));
            return true;
        }
        if (nowMs < nextDue) return false;                       // vade dolmadı → bu sweep'te atla
        lastMonitorCheckAt.put(key, advance.next(nextDue, nowMs));
        return true;
    }

    /** DB'ye erişilemeyince WARN — her izleme × her tur için değil, dakikada en çok bir kez (log seli olmasın). */
    private void warnClusterScheduleFallback(String key, Exception e) {
        long now = System.currentTimeMillis();
        long last = clusterScheduleWarnAt.get();
        if (now - last >= 60_000L && clusterScheduleWarnAt.compareAndSet(last, now)) {
            if (e instanceof org.springframework.jdbc.BadSqlGrammarException) {
                log.warn("Küme zamanlama tablosu yok ({}) — bu pod bellek içi zamanlamaya düştü; çok pod'da "
                        + "aralık başına çift yoklama olabilir: {}", key, e.toString());
            } else {
                log.warn("Küme zamanlama tablosuna erişilemedi ({}) — yalnız doğrulanmış lider güvenli penceresinde yerel "
                        + "zamanlamayla sürer, takipçi yoklamaz: {}", key, e.toString());
            }
        } else {
            log.debug("Küme zamanlama hatası (bellek içi yedek): {} — {}", key, e.toString());
        }
    }

    /**
     * Sabit aralıklı süpürme TURU küme genelinde koşmalı mı (GRID, {@code periodMs})? Kilit ({@code scheduler_lock})
     * yalnız çakışmayı engeller ve turun sonunda bırakılır; bu kayıt bırakılmaz → tur bitince başka pod aynı aralıkta
     * yeniden başlatamaz. Bean yoksa her çağrı bir turdur (eski davranış: zamanlamayı {@code @Scheduled} verirdi).
     */
    private boolean roundDue(String name, long periodMs) {
        if (shutdownStarted) return false;                       // kapanıyor: yeni tur yok
        if (clusterSchedule == null) return true;
        long period = Math.max(1L, periodMs);
        return clusterDue(ROUND_KEY_PREFIX + name, period,
                (prev, nowMs) -> prev > nowMs ? nowMs + period : nextDueAfter(prev, nowMs, period));
    }

    // ── İki aşamalı tur (2026-10-21, çok pod R1-A, MP-15) ────────────────────────────────────────────────────────────

    /** Bu pod'da sahiplenilmiş ama henüz tamamlanmamış tur koşusu: anahtar, koşu kirasının değeri, ızgaradaki asıl vade. */
    private record RoundRun(String key, long leaseValue, long gridNext) {}

    /** Açık tur koşuları (ad → koşu). Aynı turun iki koşusu aynı pod'da olamaz (tur kilidi altında). */
    private final java.util.concurrent.ConcurrentHashMap<String, RoundRun> openRounds = new java.util.concurrent.ConcurrentHashMap<>();

    /** Koşu kirası: günlük (≥ 1 gün) turda en çok 30 dk, daha sıkta en çok 10 dk; hiçbir zaman turun aralığından uzun değil. */
    static long runLeaseFor(long periodMs) {
        long period = Math.max(1L, periodMs);
        long cap = period >= 86_400_000L ? 30L * 60_000L : 10L * 60_000L;
        return Math.min(period, cap);
    }

    /**
     * İki aşamalı tur sahiplenmesi (genel API, R2/R3 de kullanır): tur bu pod'a geçerse true; satır "koşu kirası"na
     * ilerletilir. Koşu başarıyla bitince {@link #completeRound} satırı ızgaradaki asıl vadeye taşır; tamamlanmayan koşu (pod
     * öldü, liderlik kaybedildi, istisna) kira dolunca yeniden vadesi gelmiş olur — tur bir gün / bir saat kaybolmaz.
     * Koşu boyunca tur kilidi YENİLENDİĞİ için kira dolsa da sahibi canlıyken ikinci koşu başlamaz. Küme kaydı yoksa her
     * çağrı bir turdur (eski davranış).
     */
    public boolean claimRound(String name, long periodMs) {
        if (shutdownStarted) return false;                       // kapanıyor: yeni tur yok
        if (clusterSchedule == null) return true;
        long period = Math.max(1L, periodMs);
        long[] run = {-1L, -1L};
        boolean due = clusterClaim(ROUND_KEY_PREFIX + name, period,
                (prev, nowMs) -> prev > nowMs ? nowMs + period : nextDueAfter(prev, nowMs, period), runLeaseFor(period), run);
        if (!due) return false;
        if (run[1] > 0) {
            long nowMs = scheduleClock.getAsLong();
            long prev = run[0];
            long grid = prev > nowMs ? nowMs + period : nextDueAfter(prev, nowMs, period);
            openRounds.put(name, new RoundRun(ROUND_KEY_PREFIX + name, run[1], grid));
        }
        return true;
    }

    /** Cron'lu tur (genel API): bu tetik küme genelinde bir kez — {@link #cronRoundDue} ile aynı (tek aşamalı). */
    public boolean claimCronRound(String name, String cronExpr, String zone) {
        return cronRoundDue(name, cronExpr, zone);
    }

    /**
     * Tur koşusunu tamamlar: satır hâlâ bu koşunun kirasındaysa ızgaradaki asıl vadeye ilerler. Açık koşu yoksa (küme kaydı
     * yok, cron turu, tablo yokken yerel karar) hiçbir şey yapmaz. Hata → satır kirada kalır, kira dolunca tur yeniden
     * koşar (en kötü bir fazla tur — kaybolan tur değil).
     */
    public void completeRound(String name) {
        RoundRun run = openRounds.remove(name);
        if (run == null || clusterSchedule == null) return;
        try {
            if (clusterSchedule.complete(run.key(), run.leaseValue(), run.gridNext())) {
                lastMonitorCheckAt.put(run.key(), run.gridNext());
            } else {
                lastMonitorCheckAt.remove(run.key());            // başka pod yeniden sahiplendi → DB'den okunur
            }
        } catch (Exception e) {
            lastMonitorCheckAt.remove(run.key());
            log.warn("Tur '{}' tamamlanamadı — koşu kirası dolunca yeniden koşar: {}", name, e.toString());
        }
    }

    /** Tur koşusu yarıda bırakıldı: tamamlanmaz → koşu kirası dolunca (bu ya da başka pod) yeniden koşar. */
    void abandonRound(String name) {
        if (openRounds.remove(name) != null) {
            log.info("Tur '{}' tamamlanmadan bırakıldı — koşu kirası dolunca yeniden koşacak [instance={}]", name, INSTANCE_ID);
        }
    }

    /** Gövde normal bittiyse (ve liderliğe bağlı turda hâlâ liderse) tamamla, değilse bırak. */
    private void finishRound(String name, boolean completed) {
        if (completed) completeRound(name);
        else abandonRound(name);
    }

    /** Yalnız önbelleğe bakan ön eleme: tur vadesi bilinen ve gelmemişse kilit/DB'ye hiç gidilmez (dakikalık tıkta). */
    private boolean roundMayBeDue(String name, long periodMs) {
        if (clusterSchedule == null) return true;
        Long cached = lastMonitorCheckAt.get(ROUND_KEY_PREFIX + name);
        return cached == null || com.sitemonitor.service.schedule.ClusterScheduleService.isDue(
                cached, scheduleClock.getAsLong(), Math.max(1L, periodMs));
    }

    /** Cron turunun bir sonraki tetiği ile arasında bırakılan pay — saat kayması ve geç tetik için. */
    static final long CRON_ROUND_SLACK_MS = 60_000L;

    /** Zamanlayıcı tetiği duvar saatine göre birkaç ms ERKEN koşabilir; "sıradaki tetik" bu payın ötesinden aranır ki
     *  09:59:59.995'te koşan 10:00 tetiği kendini sıradaki tetik sanıp kaydı ~0 ms tutmasın. */
    static final long CRON_EARLY_TOLERANCE_MS = 2_000L;

    /**
     * Cron'lu iş için tur kaydı: bu tetik (aynı planlı an) küme genelinde bir kez koşar. Kayıt bir SONRAKİ tetikten
     * {@link #CRON_ROUND_SLACK_MS} önce serbest kalır. Tüm pod'lar aynı anda tetiklenir; kilit onları sıraya sokar ama
     * bırakılınca geç kalan pod (dolu zamanlayıcı havuzu, saat kayması) işi İKİNCİ kez koşturabiliyordu (çift mail).
     * İfade çözülemezse ya da bean yoksa {@code true} (eski davranış).
     *
     * @param cronExpr çözülmüş cron ifadesi ya da {@code ${anahtar:varsayılan}} yer tutucusu
     * @param zone     {@code @Scheduled(zone=…)} ile aynı dilim; null = annotation'da dilim yok → Spring JVM dilimini
     *                 kullanır (prod konteyneri UTC, yerel geliştirme İstanbul). JVM dilimi OKUNMAZ (OrgCalendarDayGateTest):
     *                 iki aday (UTC, İstanbul) hesaplanır ve ERKEN olan tetik alınır — kayıt gerçek tetiği asla aşmaz,
     *                 meşru bir tur atlanmaz (varsayılan saatlik cron'da iki aday zaten aynı andır).
     */
    private boolean cronRoundDue(String name, String cronExpr, String zone) {
        return cronRoundDue(name, cronExpr, zone, false);
    }

    /**
     * Cron turu + tur kaydının GEÇİCİ hatasında ne olacağı (inceleme 2026-10-22, CORE-2 / F5). Cron işi günde / haftada BİR
     * tetiktir: tur kaydı tek bir geçici hatayla atlanırsa (havuz dolu) o hafta / gün kaybolur (Pazartesi raporu, Cuma
     * hatırlatması), çünkü öbür pod'lar kilidi meşgul bulup çoktan dönmüştür.
     * <ul>
     *   <li>{@code claimProtected = true} — işin kendisi öğe başına sahiplenmeyle korunuyor (yinelenen koşu çift posta
     *       ÜRETMEZ): hata → iş YİNE DE koşar (WARN). Bugün: {@code weekly-availability} (takım × hafta sahiplenmesi,
     *       {@code uk_wal_team_week}) ve {@code ca-pin-refresh} (yalnız süresi yaklaşan pin'i döndürür; ikinci koşu boş geçer).</li>
     *   <li>diğerleri (posta / ağır iş yinelenebilir: haftalık rapor hatırlatması, sorun özeti, gece temizliği, alan adı
     *       önbelleği, saatlik sertifika, 16:00 kritik alan adı): tur kaydı cron payı ({@link #CRON_ROUND_SLACK_MS})
     *       içinde {@link #cronRoundRetryDelaysMs} kadar yeniden denenir; yine düşerse atlanır ve İZ bırakır (ERROR + System
     *       Health {@code scheduler.skipped_rounds}).</li>
     * </ul>
     */
    private boolean cronRoundDue(String name, String cronExpr, String zone, boolean claimProtected) {
        if (shutdownStarted) return false;                       // kapanıyor: yeni tur yok
        if (clusterSchedule == null) return true;
        long nowMs = scheduleClock.getAsLong();
        long untilMs;
        try {
            java.time.ZoneId[] zones = zone == null
                    ? new java.time.ZoneId[] { java.time.ZoneOffset.UTC, java.time.ZoneId.of(ZONE_IST) }
                    : new java.time.ZoneId[] { java.time.ZoneId.of(zone) };
            var expr = org.springframework.scheduling.support.CronExpression.parse(resolvePlaceholder(cronExpr));
            long nextMs = Long.MAX_VALUE;
            for (java.time.ZoneId z : zones) {
                var next = expr.next(Instant.ofEpochMilli(nowMs + CRON_EARLY_TOLERANCE_MS).atZone(z));
                if (next != null) nextMs = Math.min(nextMs, next.toInstant().toEpochMilli());
            }
            if (nextMs == Long.MAX_VALUE) return true;
            untilMs = nextMs - Math.min(CRON_ROUND_SLACK_MS, Math.max(0L, nextMs - nowMs) / 2);
        } catch (Exception e) {
            log.debug("Cron turu hesaplanamadı ({}): {} — kayıtsız koşuluyor", name, e.toString());
            return true;
        }
        long until = untilMs;
        String key = ROUND_KEY_PREFIX + name;
        long[] delays = claimProtected ? roundClaimRetryDelaysMs : cronRoundRetryDelaysMs;
        Boolean r = clusterClaimOrNull(key, Math.max(1L, until - nowMs), (prev, now) -> Math.max(until, now + 1), 0L, null,
                delays == null ? new long[0] : delays);
        if (r != null) return r && !stoppingNow(name);
        noteRoundClaimFailure(key, nowMs);
        if (stoppingNow(name)) return false;
        if (claimProtected) {
            log.warn("Küme tur kaydı okunamadı ({}) — iş öğe başına sahiplenmeyle korunduğu için YİNE DE koşuluyor (yinelenen "
                    + "koşu çift gönderim üretmez) [instance={}]", key, INSTANCE_ID);
            return true;
        }
        recordSkippedRound(name, nowMs);
        return false;
    }

    /** İş başlamadan son kapanış kapısı (R4): kapanış başladıysa iş koşmaz (iz: INFO). */
    private boolean stoppingNow(String name) {
        if (!stopping()) return false;
        log.info("Cron turu '{}' koşturulmadı — pod kapanıyor (yeni iş başlamaz) [instance={}]", name, INSTANCE_ID);
        return true;
    }

    /**
     * Cron turunun kayıt hatası yüzünden atlandığı yerin İZİ (CORE-2): ERROR günlüğü + System Health
     * {@code scheduler.skipped_rounds} (pod belleği, son {@link #SKIPPED_ROUNDS_MAX} kayıt).
     */
    private void recordSkippedRound(String name, long nowMs) {
        String at = ISO.format(Instant.ofEpochMilli(nowMs));
        synchronized (skippedRounds) {
            skippedRounds.addLast(Map.of("round", name, "at", at));
            while (skippedRounds.size() > SKIPPED_ROUNDS_MAX) skippedRounds.removeFirst();
        }
        log.error("Cron turu '{}' ATLANDI — tur kaydı {} sn boyunca okunamadı (veritabanı geçici hata); bu tetiğin işi bu "
                + "turda koşmadı, elle tetiklenmesi gerekebilir [instance={}]", name, totalDelaySeconds(cronRoundRetryDelaysMs),
                INSTANCE_ID);
    }

    private static long totalDelaySeconds(long[] delays) {
        long t = 0;
        if (delays != null) for (long d : delays) t += Math.max(0L, d);
        return t / 1000;
    }

    /** Cron turu kaydının yeniden deneme beklemeleri (ms) — toplam (~30 sn) cron payının ({@link #CRON_ROUND_SLACK_MS}) içinde. */
    private long[] cronRoundRetryDelaysMs = {250L, 1_000L, 4_000L, 10_000L, 15_000L};

    /** Atlanan cron turlarının izi (System Health). */
    static final int SKIPPED_ROUNDS_MAX = 20;
    private final java.util.ArrayDeque<Map<String, Object>> skippedRounds = new java.util.ArrayDeque<>();

    /** System Health için atlanan turların kopyası. */
    private List<Map<String, Object>> skippedRoundsSnapshot() {
        synchronized (skippedRounds) {
            return new ArrayList<>(skippedRounds);
        }
    }

    // ── Tarama liderliği (2026-10-09) ────────────────────────────────────────────────────────────────────────────

    /** Kira anahtarı ({@code monitor_check_schedule}'da "lease:sweep-leader"). */
    static final String SWEEP_LEADER = "sweep-leader";

    /** Kira süresinin tabanı — tarama tıklarından (30–60 sn) güvenli payla büyük olmalı. */
    static final long MIN_SWEEP_LEADER_TTL_MS = 60_000L;

    /** Takipçi pod'un kirayı yeniden yoklama aralığı: aynı anda tıklayan taramalar tek sorguda toplansın. */
    static final long SWEEP_FOLLOWER_RECHECK_MS = 5_000L;

    /** Kira süresi (ms). Lider her {@code ttl/3}'te bir yeniler; ölürse en geç bu süre sonunda başka pod devralır. */
    @Value("${site.monitor.scheduler.sweep-leader-ttl-ms:180000}")
    private long sweepLeaderTtlMs = 180_000L;

    /** Lider, kirayı son BAŞARIYLA yazdığı bitişten bu kadar önce (geçici DB hatasında) taramayı bırakır — kira bitmeden
     *  önce durmuş olsun ki takipçi devraldığında iki lider üst üste binmesin (saat kayması + son tık payı). */
    static final long LEASE_SAFETY_MARGIN_MS = 30_000L;

    /** Tıkanmış lider (2026-10-21, çok pod R1-A, MP-24): bu süre boyunca HİÇ tarama tıkı yoksa lider kirayı bırakır. */
    static final long WEDGE_YIELD_MS = 10L * 60_000L;
    /** Bıraktıktan sonra da tık gelmezse (zamanlayıcı havuzu kilitlenmiş) canlılık BROKEN yayınlanır — kubelet yeniden başlatır. */
    static final long WEDGE_LIVENESS_MS = 30L * 60_000L;

    private final Object sweepLeaderMonitor = new Object();
    /** Son kira kararı (true = lider) ve anı (ms, bu pod'un saati); -1 = henüz sorulmadı. */
    private volatile boolean sweepLeaderHeld = false;
    private volatile long sweepLeaderCheckedAt = -1L;
    /** Liderin kirayı son BAŞARIYLA yazdığı bitiş (ms) — geçici DB hatasında liderlik yalnız {@code bu − güvenlik payı}'na dek sürer. */
    private volatile long sweepLeaderConfirmedUntil = -1L;
    /** Son BAŞARILI kira okumasının sonucu (izleyicinin DB çöküşü duyurusu için; hatalar değiştirmez). */
    private volatile boolean leaseConfirmedLeader = false;
    /**
     * Son başarılı kira gözlemi: kiranın bitişi ve O DEĞERİN OKUNDUĞU an — TEK nesnede, birlikte yazılır (inceleme 2026-10-22,
     * CORE-1). Eskiden takipçinin her {@code isSweepLeader()} çağrısı (≥ 5 sn) yalnız anı ilerletiyor, bitiş yalnız yenileyicide
     * (60 sn) okunuyordu; izleyici "kalan = bitiş − an"ı sağlıklı bir kirada bile TTL/2'nin altında görüp canlı liderin yanında
     * ikinci "veritabanı çöktü" duyurusu yapabiliyordu. null = hiç gözlenmedi.
     */
    private record ObservedLease(long atMs, long untilMs) {}
    private volatile ObservedLease observedLease = null;
    /** Bu pod'un liderliği son kazandığı an (ms) — tıkanma süresi yeni dönemin başından sayılır. */
    private volatile long sweepLeaderSince = -1L;
    /** Son tarama tıkı (14 tarama giriş metodundan herhangi biri bu pod'da çağrıldı; ms). 0 = hiç. */
    private volatile long lastSweepTickAt = 0L;
    /** Tıkanma yüzünden bırakılan liderlik bu ana dek yeniden alınmaz (2 × TTL). */
    private volatile long sweepLeaderYieldUntil = -1L;
    /** Tıkanma bırakışının anı (0 = yok) ve canlılık BROKEN yayınlandı mı. */
    private volatile long wedgeYieldedAt = 0L;
    private volatile boolean livenessBroken = false;
    /** Zarif kapanış başladı: kira bırakıldı, bu pod yeniden ALMAZ. */
    private volatile boolean sweepLeaderStopped = false;
    private final AtomicLong sweepLeaderWarnAt = new AtomicLong();
    /**
     * Kirayı tarama iş parçacıklarından BAĞIMSIZ yenileyen tek iş parçacıklı zamanlayıcı (2026-10-09). Eskiden kira yalnız
     * bir tarama "lider miyim?" diye sorduğunda yenileniyordu; 54 zamanlanmış iş 8 iş parçacığını paylaşıyor — uzun işler
     * (saatlik sertifika taraması, gece temizliği, raporlar, yavaş alan adı sorguları) 8'ini birden kira süresinden uzun
     * tutarsa kira düşüyor, liderlik pod'lar arasında el değiştiriyor ve her devirde bellekteki alarm sayaçları
     * sıfırlanıyordu. Yenileyici her {@code ttl/3}'te bir koşar; tek pod'da davranış aynı (kira hep bu pod'da).
     */
    private volatile java.util.concurrent.ScheduledExecutorService sweepLeaderRenewer;

    /**
     * Bu pod izleme taramalarını koşturmalı mı — küme genelinde TEK pod (kira sahibi) evet der (2026-10-09).
     *
     * <p><b>Neden.</b> {@code MonitoringOutageService}'in ardışık-sağlıklı sayacı ({@code recoveryUpCount}), kardeş
     * izlemenin hâlâ DOWN gözlemi ({@code downObserved}), tur/bastırma durumu pod belleğindedir. Vade kayıtları
     * yoklamayı aralık başına bire indirince yoklamalar pod'lara BÖLÜNÜYORDU: A pod'u, kardeşi yalnız B'de DOWN görülmüş
     * alarmı kapatabiliyor, B'deki DOWN A'nın "N ardışık sağlıklı" sayacını sıfırlamıyordu. Kira ile alarm hattını besleyen
     * tüm taramalar tek pod'da koşar → o servis tek pod kurulumundaki gibi resmin tamamını görür.
     *
     * <p><b>Devir = bugünkü yeniden başlatma.</b> Lider ölünce (kira {@link #sweepLeaderTtlMs} içinde yenilenmez) ya da
     * zarif kapanışta kirayı bırakınca ({@link #releaseSweepLeadership}) başka pod devralır; yeni liderin bellek içi alarm
     * durumu BOŞ başlar (teyit zincirleri, kurtarma sayaçları, kardeş gözlemleri) — tek pod'un yeniden başlatılmasında
     * bugün olanın aynısı. Vade ve tur kayıtları DB'de olduğundan devirde izlemeler topluca yeniden yoklanmaz.
     *
     * <p>Bean yoksa (manuel kurulum/test) ya da kira TABLOSU yoksa her pod lider sayılır (eski davranış). Kira sorgusu
     * GEÇİCİ hata verirse (2026-10-21, çok pod R1-A, MP-11) güvenli taraf: lider yalnız kirayı son yazdığı bitişten
     * {@link #LEASE_SAFETY_MARGIN_MS} öncesine dek taramayı sürdürür (tek pod'da izleme kesilmez), sonra durur (LOST);
     * takipçi hata anında kendini asla lider saymaz (dakikada en çok bir WARN).
     */
    boolean isSweepLeader() {
        if (shutdownStarted) return false;                       // kapanıyor (ContextClosedEvent): yeni tarama yok
        if (clusterSchedule == null) return true;
        if (sweepLeaderStopped) return false;
        long ttl = Math.max(MIN_SWEEP_LEADER_TTL_MS, sweepLeaderTtlMs);
        Boolean cached = cachedSweepLeader(scheduleClock.getAsLong(), ttl);
        if (cached != null) return cached;
        synchronized (sweepLeaderMonitor) {
            long now = scheduleClock.getAsLong();
            cached = cachedSweepLeader(now, ttl);                // başka tarama iş parçacığı az önce sordu
            if (cached != null) return cached;
            return refreshSweepLeader(now, ttl);
        }
    }

    /**
     * {@link #isSweepLeader} kararının paket dışı okuması (2026-10-10, TLS profili işi {@code tlsgrade.TlsProfileJobService}):
     * düşük sıklıklı yan işler de yalnız lider pod'da koşsun. Karar ve yedek davranış aynı (kira tablosu yoksa yerel koşu,
     * geçici hatada yalnız doğrulanmış lider güvenli penceresinde).
     */
    public boolean isSweepLeaderNow() {
        return isSweepLeader();
    }

    // ── R3-1 P0 (çok pod Sürüm 3-1, ortak sözleşme) ─────────────────────────────────────────────────────────────────
    // Yalnız uçucu alan okumaları — VERİTABANI YOK, kira yenilenmez, olay yayınlanmaz. Tüketiciler: kalıcı değerlendirme
    // durumu kaydedicisi (enqueue kapısı), yan iş yerleşimi (lider erteleme), ölçüm aktarıcısı (kurum geneli aileler).

    /**
     * Bu pod'un tarama liderliği hakkındaki SON bilinen karar — veritabanına sormadan (2026-10-23, çok pod R3-1 P0).
     * Kapanış başladıysa ({@code ContextClosedEvent}) false; küme kaydı yoksa (tek pod / elle kurulum) true;
     * aksi hâlde son kira kararı ({@code sweepLeaderHeld}) ve bu pod kirayı bırakmadıysa ({@code sweepLeaderStopped}).
     *
     * <p><b>İpucu, karar değil:</b> kira yenilenene dek (≤ TTL/3) eski değeri gösterebilir; alarm kararı hâlâ
     * {@link #isSweepLeader()} ve sonuç çiti üzerinden verilir. Kira TABLOSU yokken yerel koşu (eski davranış) bu ipucunda
     * false görünür — tüketiciler bu durumda bugünkü davranışı seçer (yazma yok, erteleme yok, aktarıcı dışa aktarır).
     */
    public boolean sweepLeaderHint() {
        if (shutdownStarted) return false;
        if (clusterSchedule == null) return true;
        return sweepLeaderHeld && !sweepLeaderStopped;
    }

    /**
     * Bu pod'un tarama liderliğini SON kazandığı an (zamanlayıcı saati, ms) — hiç kazanmadıysa {@code -1}. Yalnız
     * {@link #sweepLeaderHint()} true iken anlamlıdır (liderlik kaybedilince değer sıfırlanmaz). Küme kaydı yoksa hep
     * {@code -1}. Pod saatine bağlıdır: iki pod'un yazılarını SIRALAMAK için kullanılmaz (çit belirteci DB kuşağıdır).
     */
    public long sweepLeaderSinceMs() {
        return sweepLeaderSince;
    }
    // ── /R3-1 P0 ─────────────────────────────────────────────────────────────────────────────────────────────────────

    // ── R3-1 side jobs (çok pod Sürüm 3-1 3e, paket C) ─────────────────────────────────────────────────────────────
    // Uzun "her pod" işlerinin gövdesi pod'un yan iş koşucusunda koşar; tarama lideri başka canlı pod varken cron yan
    // işlerini erteler ve tur tabanlı ağır işleri (bayat sertifika, TLS profili, yönetici özeti telafisi) başka pod'a
    // bırakır. Kilit / tur / öğe sahiplenmeleri AYNEN gövdededir — çift koşuyu yine onlar engeller. Bean'ler yoksa (elle
    // kurulum / testler) her şey bugünkü gibi satır içi koşar.

    /** Lider erteleme / tur bırakma kuralları (R3-1 3e) — alan enjeksiyonu (G2: kurucu değişmez); null = bugünkü yerleşim. */
    @Autowired(required = false)
    private com.sitemonitor.service.schedule.SideJobPlacement sideJobPlacement;

    /** Pod başına yan iş koşucusu (R3-1 3e); null = gövdeler çağıranın iş parçacığında (bugün). */
    private volatile com.sitemonitor.service.schedule.SideJobRunner sideJobs;

    /** Ping özet yeniden hesabında liderin üst üste bıraktığı saat sayısı (pod belleği). */
    private final java.util.concurrent.atomic.AtomicInteger pingRebuildLeaderSkips = new java.util.concurrent.atomic.AtomicInteger();

    /** Liderin ping özet yeniden hesabını başka canlı pod'a bırakabileceği en çok ardışık saat (sonra kendisi koşar). */
    static final int PING_REBUILD_LEADER_MAX_SKIPS = 2;

    /** Yan iş koşucusunu bağlar (liderlik ipucu durum satırı için koşucuya verilir). */
    @Autowired(required = false)
    public void setSideJobRunner(com.sitemonitor.service.schedule.SideJobRunner runner) {
        this.sideJobs = runner;
        if (runner != null) runner.bindLeaderHint(this::sweepLeaderHint);
    }

    /** Yerleşim kuralları (testler; üretimde alan enjeksiyonu). */
    public void setSideJobPlacement(com.sitemonitor.service.schedule.SideJobPlacement placement) {
        this.sideJobPlacement = placement;
    }

    /**
     * Yan işi pod'un yerleşim kurallarına göre ÜSTLENİR mi (tasarım R3-1 §3.2): true → iş ertelendi, koşucuya verildi ya da
     * atlandı (kapanış / birleştirme) — çağıran gövdeyi KOŞMAZ; false → çağıran gövdeyi kendi iş parçacığında koşar (bugün).
     * Sıra:
     * <ol>
     *   <li>kapanış başladı ({@code ContextClosedEvent}) → atlanır (yeni iş yok);</li>
     *   <li>cron işi ve bu pod tarama lideri ve başka canlı pod VAR ve kural açık → tetik {@code cron-defer-ms} (20 sn)
     *       ertelenir; ertelenen denemede {@code alreadyDone} (yoksa {@link #cronRoundTaken} ile cron turu) "yapıldı" derse
     *       gövde koşmaz, demezse gövde (kilit + tur aynen) koşar;</li>
     *   <li>uzun iş ({@code heavy}) → koşucuya gönderilir (aynı adlı iş sürüyorsa birleştirilir = atlanır);</li>
     *   <li>diğerleri → false (satır içi).</li>
     * </ol>
     * Bir Mockito sahtesi her zaman false döner — sahte zamanlayıcıyla kurulan testlerde gövde bugünkü gibi satır içi koşar.
     */
    public boolean offloadSideJob(com.sitemonitor.service.schedule.SideJob job) {
        if (job == null) return true;
        if (shutdownStarted) {
            log.debug("Yan iş '{}' başlatılmadı — pod kapanıyor [instance={}]", job.name(), INSTANCE_ID);
            return true;
        }
        com.sitemonitor.service.schedule.SideJobRunner runner = sideJobs;
        if (runner == null || !runner.canOffload()) return false;
        com.sitemonitor.service.schedule.SideJobPlacement placement = sideJobPlacement;
        if (job.cronTriggered() && placement != null && placement.leaderShouldYield(sweepLeaderHint())) {
            long firedAt = scheduleClock.getAsLong();
            java.util.function.BooleanSupplier done = job.alreadyDone() != null ? job.alreadyDone()
                    : job.cronRound() != null ? () -> cronRoundTaken(job.cronRound(), job.cron(), job.zone())
                            || roundClaimedSince(job.cronRound(), firedAt - SIDE_JOB_CLAIM_SKEW_MS) : null;
            long delay = placement.cronDeferMs();
            // FX-SIDE #1: kısa işin ertelenen denemesi kısa cron şeridinde — uzun işler koşucuyu doldursa da zamanında başlar
            if (runner.defer(job.name(), delay, job.heavy(), done, job.body())) {
                logSkipInfo("Tarama lideri '{}' tetiğini {} sn erteledi — başka canlı pod üstlensin (R3-1) [instance={}]",
                        job.name(), delay / 1000, INSTANCE_ID);
            }
            return true;
        }
        if (job.heavy()) {
            if (job.fixedDelayMs() > 0) runner.submitAfterGap(job.name(), job.fixedDelayMs(), job.body());   // FX-SIDE #1
            else runner.submit(job.name(), job.body());
            return true;
        }
        return false;
    }

    /** {@link #offloadSideJob} üstlenmezse gövdeyi şimdi, bu iş parçacığında koşturur. */
    public void runSideJob(com.sitemonitor.service.schedule.SideJob job) {
        if (!offloadSideJob(job)) job.body().run();
    }

    /**
     * Bu cron tetiğinin turu ({@code round:<round>}) başka (ya da bu) pod'da ZATEN alındı mı — salt okunur, tek birincil anahtar
     * okuması. Alınmış tur, sıradaki tetikten cron payı kadar önceye ilerlemiştir: satırın vadesi ileride ve
     * {@link #cronRoundDue}'nun "vade gelmedi" dediği aralıkta ise true. Okunamazsa / küme kaydı yoksa false (gövde koşar —
     * kendi kilidi ve {@code cronRoundDue}'su yine karar verir, asla çift koşu değil). Sabit periyotlu turlarda
     * ({@code roundDue}) da çalışır: alınmış turun vadesi sıradaki tetikten önce ama ileridedir.
     *
     * @param zone null = cron ifadesi JVM dilimiyle tetiklenir (UTC ve İstanbul adaylarından erken olan; cronRoundDue gibi)
     */
    public boolean cronRoundTaken(String round, String cron, String zone) {
        if (clusterSchedule == null || round == null) return false;
        long nowMs = scheduleClock.getAsLong();
        try {
            com.sitemonitor.service.schedule.ClusterScheduleService.Row row = clusterSchedule.row(ROUND_KEY_PREFIX + round);
            if (row == null || row.nextDueAt() <= nowMs) return false;
            Long until = cronRoundUntil(cron, zone, nowMs);
            if (until == null) return true;                      // ifade çözülemedi: vadesi ileride = alınmış
            return !com.sitemonitor.service.schedule.ClusterScheduleService.isDue(row.nextDueAt(), nowMs,
                    Math.max(1L, until - nowMs));
        } catch (Exception e) {
            log.debug("Cron turu okunamadı ({}) — ertelenen deneme gövdeyi koşturuyor (kilit / tur karar verir): {}",
                    round, e.toString());
            return false;
        }
    }

    /**
     * Ertelenen denemenin ikinci ön denetimi: tur satırı bu tetik ATEŞLENDİKTEN sonra (pod saatleri arası
     * {@value #SIDE_JOB_CLAIM_SKEW_MS} ms pay) sahiplenildiyse bu tetik için alınmıştır. Sabit periyotlu turda
     * ({@code roundDue} — haftalık erişilebilirlik yakalaması) ızgaranın sıradaki vadesi tetikten birkaç saniye sonraya
     * düşebilir; vade okuması o zaman "alınmamış" der, sahiplenme anı demez. Önceki tetiğin sahiplenmesi (en az bir tetik aralığı
     * önce) sayılmaz.
     */
    static final long SIDE_JOB_CLAIM_SKEW_MS = 30_000L;

    /** Tur satırı {@code sinceMs}'ten sonra (sahiplenen pod'un saatiyle) sahiplenildi mi; okunamazsa false. */
    boolean roundClaimedSince(String round, long sinceMs) {
        if (clusterSchedule == null || round == null) return false;
        try {
            com.sitemonitor.service.schedule.ClusterScheduleService.Row row = clusterSchedule.row(ROUND_KEY_PREFIX + round);
            return row != null && row.claimedAt() != null && row.claimedAt() >= sinceMs;
        } catch (Exception e) {
            return false;
        }
    }

    /** {@link #cronRoundDue}'nun yazacağı vade (sıradaki tetik − pay); çözülemezse null. Yan hesaptır — kaydı değiştirmez. */
    private Long cronRoundUntil(String cronExpr, String zone, long nowMs) {
        if (cronExpr == null || cronExpr.isBlank()) return null;
        try {
            java.time.ZoneId[] zones = zone == null
                    ? new java.time.ZoneId[] { java.time.ZoneOffset.UTC, java.time.ZoneId.of(ZONE_IST) }
                    : new java.time.ZoneId[] { java.time.ZoneId.of(zone) };
            var expr = org.springframework.scheduling.support.CronExpression.parse(resolvePlaceholder(cronExpr));
            long nextMs = Long.MAX_VALUE;
            for (java.time.ZoneId z : zones) {
                var next = expr.next(Instant.ofEpochMilli(nowMs + CRON_EARLY_TOLERANCE_MS).atZone(z));
                if (next != null) nextMs = Math.min(nextMs, next.toInstant().toEpochMilli());
            }
            if (nextMs == Long.MAX_VALUE) return null;
            return nextMs - Math.min(CRON_ROUND_SLACK_MS, Math.max(0L, nextMs - nowMs) / 2);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Sabit periyotlu tur için lider bu tıkı başka pod'a BIRAKMALI mı (tasarım R3-1 §3.2): kural açık, bu pod tarama lideri,
     * başka canlı pod var VE turu son {@code 2 × periodMs} içinde BAŞKA bir sahip TAMAMLAMIŞ (takipçi bu işi gerçekten ve
     * BAŞARIYLA koşturuyor kanıtı: {@code round:<ad>:done} damgası, {@link #noteSideRoundCompleted}). Kanıt yoksa (eski
     * takipçiler, dağıtımdan sonraki ilk turlar, takipçi takıldı ya da gövdesi her turda hata verip turu bırakıyor) false —
     * lider bugünkü gibi sahiplenir; kanıt 2 periyotta eskir → geri dönüş kendiliğinden. Okuma hatası → false. Hiç fırlatmaz.
     *
     * <p><b>Neden sahiplenme değil tamamlanma (inceleme 2026-10-23, FX-SIDE #4):</b> yalnız SAHİPLENEN takipçi (gövdesi her
     * turda istisnayla biten, turu bırakan) kanıtı taze tutup lideri sonsuza dek bırakmaya zorluyordu. Bu pod'un ÖNCEKİ süreci
     * (aynı pod adı, kirli yeniden başlatma — FX-SIDE #3) başka sahip sayılmaz.
     */
    public boolean leaderYieldsRound(String round, long periodMs) {
        if (round == null || clusterSchedule == null) return false;
        com.sitemonitor.service.schedule.SideJobPlacement placement = sideJobPlacement;
        if (placement == null || !placement.leaderShouldYield(sweepLeaderHint())) return false;
        com.sitemonitor.service.schedule.ClusterScheduleService.Row done;
        try {
            done = clusterSchedule.row(com.sitemonitor.service.schedule.ClusterScheduleService.doneKey(ROUND_KEY_PREFIX + round));
        } catch (Exception e) {
            log.debug("Tur tamamlanma damgası okunamadı ({}) — lider bırakmıyor: {}", round, e.toString());
            return false;
        }
        if (done == null || done.claimedBy() == null || done.claimedAt() == null) return false;
        if (samePod(done.claimedBy(), clusterSchedule.owner())) return false;
        long age = scheduleClock.getAsLong() - done.claimedAt();
        long window = 2L * Math.max(1L, periodMs);
        if (age > window || age < -com.sitemonitor.service.schedule.ClusterScheduleService.SKEW_SLACK_MS) return false;
        com.sitemonitor.service.schedule.SideJobRunner runner = sideJobs;
        if (runner != null) runner.noteYielded(round);
        logSkip("Tarama lideri '{}' turunu bıraktı — {} sn önce başka pod ({}) tamamladı (R3-1) [instance={}]",
                round, Math.max(0L, age) / 1000, done.claimedBy(), INSTANCE_ID);
        return true;
    }

    /** İki kimlik aynı pod'un mu (aynı kimlik ya da aynı pod adı — {@code ClusterHealthStore.podOf}: kirli yeniden başlatma). */
    static boolean samePod(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        String pa = com.sitemonitor.service.health.ClusterHealthStore.podOf(a);
        return pa != null && pa.equals(com.sitemonitor.service.health.ClusterHealthStore.podOf(b));
    }

    /**
     * İki aşamalı turun sonu — yan işler (bayat sertifika, TLS profili): normal bittiyse tamamla ve tamamlanma damgasını bırak
     * ({@link #noteSideRoundCompleted}), değilse bırak.
     */
    public void finishSideRound(String name, boolean completed) {
        finishRound(name, completed);
        if (completed) noteSideRoundCompleted(name);
    }

    /**
     * Turun bu pod'da NORMAL bittiği damga ({@code round:<ad>:done}: sahip = bu pod, an = şimdi; daha yeni damga ezilmez) —
     * liderin {@link #leaderYieldsRound} kanıtı (FX-SIDE #4). Tur başına tek PK yazımı; hata yutulur (kanıt yoksa lider
     * yalnız bugünkü gibi sahiplenir — çift koşu değil). Küme kaydı yoksa hiçbir şey.
     */
    public void noteSideRoundCompleted(String name) {
        if (name == null || clusterSchedule == null) return;
        try {
            clusterSchedule.markDone(ROUND_KEY_PREFIX + name, scheduleClock.getAsLong());
        } catch (Exception e) {
            log.debug("Tur tamamlanma damgası yazılamadı ({}): {}", name, e.toString());
        }
    }

    /**
     * Öğe başına sahiplenmeyle korunan işin cron turu (FX-SIDE #2; olay aksiyonu hatırlatması): bu tetik küme genelinde bir
     * kez — {@link #claimCronRound} gibi, ama tur kaydı geçici hatayla okunamazsa iş YİNE DE koşar (WARN; yinelenen koşu çift
     * posta üretmez — {@code cronRoundDue(…, claimProtected = true)}).
     */
    public boolean claimItemProtectedCronRound(String name, String cronExpr, String zone) {
        return cronRoundDue(name, cronExpr, zone, true);
    }

    /**
     * Kapanış başladı mı (FX-SIDE #5) — uzun yan işler (TLS profili turu) adımlar arasında bakar ve kapanış başlayınca kalan
     * işi bırakıp döner; koşucu {@code onShutdown}'a vardığında boşta olur, ortak yok etme süresi bildirim boşaltmalarına kalır.
     */
    public boolean sideJobsStopping() {
        return stopping();
    }

    /**
     * Ping özet yeniden hesabı: lider başka canlı pod varken en çok {@value #PING_REBUILD_LEADER_MAX_SKIPS} ardışık saat bırakır,
     * sonra kendisi koşar (takipçi işi bitirmediyse). Lider değilse / tek pod'da sayaç sıfırlanır.
     */
    private boolean leaderSkipsPingRebuild() {
        com.sitemonitor.service.schedule.SideJobPlacement placement = sideJobPlacement;
        com.sitemonitor.service.schedule.SideJobRunner runner = sideJobs;
        if (placement != null && runner != null && runner.canOffload() && placement.leaderShouldYield(sweepLeaderHint())) {
            int n = pingRebuildLeaderSkips.incrementAndGet();
            if (n <= PING_REBUILD_LEADER_MAX_SKIPS) {
                runner.noteYielded("ping-rollup-rebuild");
                logSkip("ping-rollup-rebuild — tarama lideri bu saati başka canlı pod'a bıraktı ({}/{}) [instance={}]",
                        n, PING_REBUILD_LEADER_MAX_SKIPS, INSTANCE_ID);
                return true;
            }
        }
        pingRebuildLeaderSkips.set(0);
        return false;
    }

    /** Yan iş koşucusunu ortak yok etme süresi içinde durdurur ({@link #onShutdown}, iş kilitleri bırakılmadan önce). */
    private void stopSideJobs() {
        com.sitemonitor.service.schedule.SideJobRunner runner = sideJobs;
        if (runner == null) return;
        try {
            runner.stopAndWait();
        } catch (Exception e) {
            log.warn("Yan iş koşucusu kapanışta durdurulamadı: {}", e.getMessage());
        }
    }
    // ── /R3-1 side jobs ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Kirayı veritabanında alır / yeniler ve kararı önbelleğe yazar. {@link #sweepLeaderMonitor} altında çağrılır.
     * Karar değiştiyse (alındı / kaybedildi) {@link SweepLeadershipChangedEvent} yayınlar — kararlı durumda yayınlamaz.
     */
    private boolean refreshSweepLeader(long now, long ttl) {
        // Kapanış, dışarıdaki "durdu mu" bakışı ile bu kilit arasında başladıysa kira yeniden ALINMAZ (bırakıldıktan
        // sonra geri alıp ikinci bir GAINED yayınlamasın).
        if (sweepLeaderStopped) return false;
        // Tıkanma yüzünden bırakıldıysa (MP-24) 2 × TTL boyunca ve tarama tıkları geri gelene dek yeniden alınmaz — aksi
        // hâlde tek pod kendini hemen yeniden lider yapar, çok pod'da devralan takipçiyle yarışır.
        if (now < sweepLeaderYieldUntil || (wedgeYieldedAt > 0 && lastSweepTickAt <= wedgeYieldedAt)) {
            sweepLeaderCheckedAt = now;
            return false;
        }
        boolean held;
        try {
            held = clusterSchedule.acquireLease(SWEEP_LEADER, now, ttl);
        } catch (org.springframework.jdbc.BadSqlGrammarException e) {
            // Kira TABLOSU yok (ilk açılış / manuel kurulum): bilinçli eski davranış — bu pod YEREL koşar, olay yok.
            warnSweepLeader("Tarama liderliği kira tablosu yok — bu pod izleme taramalarını YEREL koşturuyor (çok pod'da "
                    + "alarm durumu bölünebilir): {}", e);
            leaseConfirmedLeader = true;
            return true;
        } catch (Exception e) {
            // Geçici hata (2026-10-21, çok pod R1-A, MP-11 — güvenli taraf): eskiden her pod kendini lider sayıyordu → bağlantı
            // havuzu dolan takipçi İKİNCİ lider oluyordu. Artık yalnız kirayı son yazdığı bitişin GÜVENLİ penceresindeki lider
            // sürer; pencere dolunca durur (LOST) ve takipçi asla kendini terfi ettirmez.
            boolean inWindow = sweepLeaderHeld && now < sweepLeaderConfirmedUntil - LEASE_SAFETY_MARGIN_MS;
            warnSweepLeader(inWindow
                    ? "Tarama liderliği kirası okunamadı — lider güvenli pencere içinde taramaya devam ediyor: {}"
                    : "Tarama liderliği kirası okunamadı — bu pod izleme taramalarını KOŞTURMUYOR (güvenli taraf): {}", e);
            if (!inWindow && sweepLeaderHeld) {
                sweepLeaderHeld = false;
                sweepLeaderCheckedAt = now;
                log.warn("Tarama liderliği güvenli penceresi doldu (kira yenilenemedi) — bu pod izleme taramalarını durdurdu "
                        + "[owner={}]", clusterSchedule.owner());
                publishSweepLeadership(false, now, SweepLeadershipChangedEvent.LOST);
            }
            return inWindow;
        }
        leaseConfirmedLeader = held;
        if (held) {
            sweepLeaderConfirmedUntil = now + ttl;
            observedLease = new ObservedLease(now, now + ttl);   // lider: bitişi kendisi yazdı (an + bitiş birlikte)
        }
        // Takipçi: kira bitişini bu sorgu okumaz → gözlem DEĞİŞMEZ (yalnız observeLeaseAsFollower, satırı okuyarak).
        if (held && !sweepLeaderHeld) {
            sweepLeaderSince = now;
            log.info("Tarama liderliği bu pod'da [instance={}, owner={}] — izleme taramaları burada koşar",
                    INSTANCE_ID, clusterSchedule.owner());
        } else if (!held && sweepLeaderHeld) {
            log.warn("Tarama liderliği başka pod'a geçti [owner={}] — bu pod izleme taramalarını durdurdu",
                    clusterSchedule.owner());
        }
        boolean was = sweepLeaderHeld;
        sweepLeaderHeld = held;
        sweepLeaderCheckedAt = now;
        if (held != was) {
            publishSweepLeadership(held, now, held ? SweepLeadershipChangedEvent.GAINED : SweepLeadershipChangedEvent.LOST);
        }
        return held;
    }

    /** Kira hatası WARN'u — dakikada en çok bir kez. */
    private void warnSweepLeader(String pattern, Exception e) {
        long last = sweepLeaderWarnAt.get();
        long wall = System.currentTimeMillis();
        if (wall - last >= 60_000L && sweepLeaderWarnAt.compareAndSet(last, wall)) log.warn(pattern, e.toString());
        else log.debug(pattern, e.toString());
    }

    /** Lider kirayı son yazdığı bitişin güvenli penceresinde mi (geçici DB hatasında izleme vadesinin yerel kararı için). */
    private boolean withinConfirmedLeaderWindow(long now) {
        return clusterSchedule != null && sweepLeaderHeld && !sweepLeaderStopped
                && now < sweepLeaderConfirmedUntil - LEASE_SAFETY_MARGIN_MS;
    }

    /**
     * Son BAŞARILI kira okumasına göre bu pod lider miydi (2026-10-21, çok pod R1-A, MP-09). Veritabanı hataları bu değeri
     * DEĞİŞTİRMEZ: veritabanı çökükken izleyici ({@code WatchdogService}) "veritabanı çöktü" bildirimini yalnız çöküşten
     * önce doğrulanmış lider pod'dan gönderir (N pod → N bildirim değil). Küme kaydı yoksa (tek pod) true; kapanışta false.
     */
    public boolean lastConfirmedSweepLeader() {
        if (clusterSchedule == null) return true;
        return !sweepLeaderStopped && leaseConfirmedLeader;
    }

    /**
     * Son başarılı kira gözlemi (izleyicinin takipçi yedeği için): ne zaman okundu, bu pod lider miydi, kiranın o anki
     * bitişi (takipçide satırdan okunan; okunamadıysa -1) ve kira süresi. Hiç okunmadıysa / küme kaydı yoksa null.
     */
    public record LeaseObservation(long observedAtMs, boolean leader, long leaseUntilMs, long ttlMs) {}

    public LeaseObservation sweepLeaseObservation() {
        ObservedLease o = observedLease;
        if (clusterSchedule == null || o == null) return null;
        long ttl = Math.max(MIN_SWEEP_LEADER_TTL_MS, sweepLeaderTtlMs);
        return new LeaseObservation(o.atMs(), leaseConfirmedLeader, o.untilMs(), ttl);
    }

    /**
     * Tarama tıkı (2026-10-21, çok pod R1-A, MP-24): 14 tarama giriş metodunun İLK satırı. Tıkanma ölçüsüdür — lider
     * pod'un zamanlayıcı iş parçacıkları kilitlenirse tık gelmez ve yenileyici kirayı bırakır. Liderlik ya da "izleme
     * duraklatıldı" kapısından ÖNCE çağrılır: duraklatılmış bir tür tıkanma sayılmasın, takipçi de tıklasın.
     */
    void noteSweepTick() {
        lastSweepTickAt = scheduleClock.getAsLong();
    }

    /**
     * Liderlik geçişini yayınlar (2026-10-21, çok pod P0). {@link #sweepLeaderMonitor} altında çağrılır — aynı pod'un
     * olayları sırayla dağıtılır. Dinleyici hatası yutulur (WARN): liderlik kararı ve tarama hiçbir koşulda bozulmaz.
     */
    private void publishSweepLeadership(boolean leader, long atMs, String reason) {
        // R3-3 son inceleme F1: bekletilen dönemler bu liderliğe aittir — ara liderin işlediği izlemeler yeniden sunulmasın
        retainedDue.clear();
        dbQueryRetry.clear();   // sorgu izlemesi: "meşguldü, yeniden dene" belleği de bu liderliğe aittir
        if (eventPublisher == null || clusterSchedule == null) return;
        // Liderlik bitti (2026-10-23, çok pod R2b, MP-37d): izleme vade önbelleği yalnız lider dolduruyor; takipçide işe
        // yaramaz ve gece budaması yalnız 'nightly-cleanup'ı kazanan pod'da koştuğu için silinmiş izlemelerin anahtarları
        // burada birikiyordu. Önbellek — boşalınca sıradaki vade DB'den okunur. Tur anahtarları korunur.
        if (!leader) clearMonitorCheckState();
        try {
            eventPublisher.publishEvent(new SweepLeadershipChangedEvent(leader, clusterSchedule.owner(), atMs, reason));
        } catch (Exception e) {
            log.warn("Tarama liderliği değişim olayı ({}) dinleyicisi hata verdi — liderlik kararı değişmedi: {}",
                    reason, e.toString());
        }
    }

    /** Taze karar varsa onu döner (lider: {@code ttl/3}'ten yeni yenileme; takipçi: kısa yeniden yoklama aralığı). */
    private Boolean cachedSweepLeader(long now, long ttl) {
        long at = sweepLeaderCheckedAt;
        if (at < 0) return null;
        long age = now - at;
        if (age < 0) return null;                                // saat geri gitti → yeniden sor
        if (sweepLeaderHeld) return age < ttl / 3 ? Boolean.TRUE : null;
        return age < SWEEP_FOLLOWER_RECHECK_MS ? Boolean.FALSE : null;
    }

    /**
     * Tek kapanış girişi (sınıf başına tek {@code @PreDestroy}, sıra belirli): önce gecikmeli açılış işi durdurulur (kapalı
     * bağlamda koşmasın), sonra tarama liderliği bırakılır ki takipçi pod hemen devralsın, en son manuel çalıştırma havuzu
     * kapanır (en çok 5 sn bekler).
     */
    @jakarta.annotation.PreDestroy
    void onShutdown() {
        shutdownStarted = true;
        if (lockService != null) lockService.stopAcquiring();
        stopStartupCheck();
        stopSweepLeaderRenewer();
        releaseSweepLeadership();
        shutdownManualRunPool();
        stopIntegrityProbes();   // sayfa bütünlüğü hedefli ölçümü (bulgu 4) — beklemeden
        stopSideJobs();   // R3-1 3e: yan işler (ortak süreyle) durur, kilitleri SONRA bırakılır — koşan işin kilidi bırakılmasın
        // Bu pod'un iş kilitleri (2026-10-21, çok pod R1-A, MP-08): zamanlayıcı durduktan ve manuel koşu havuzu kapandıktan
        // SONRA bırakılır — ölen pod'un kilidi işi (izleyici, eskalasyon adımları, …) süre boyunca kümede durdurmasın.
        if (lockService != null) {
            try {
                lockService.releaseAllOwn();
            } catch (Exception e) {
                log.warn("Kapanışta iş kilitleri bırakılamadı (TTL dolunca düşer): {}", e.getMessage());
            }
        }
    }

    /**
     * Kapanışın İLK anı (2026-10-21, çok pod R1-A, MP-08): {@code ContextClosedEvent} yaşam döngüsü durdurmasından (web
     * kapanışı ≤ 30 sn + yürütücü beklemeleri) ÖNCE gelir. Eskiden kira yalnız {@code @PreDestroy}'da bırakılıyordu: o ana
     * dek ayrı yenileyici kirayı tutuyor, ölmekte olan lider hiçbir şey taramadığı halde takipçi devralamıyordu — SIGKILL
     * önce gelirse takipçi 180 sn kira süresini bekliyordu. Artık açılış işi durur, yenileyici durur, kira bırakılır
     * (RELEASED); takipçi bir sonraki tıkta devralır. Süren taramanın sonuçlarını mevcut kapı ({@code sweepLeaderStopped})
     * düşürür. İş kilitleri {@link #onShutdown}'da (zamanlayıcı durduktan sonra) bırakılır. Yalnız BU bağlamın kapanışı
     * (bir alt bağlamın olayı liderliği bırakmaz); {@link #onShutdown} idempotent yedektir.
     *
     * <p><b>Yeni iş kapısı:</b> Spring zamanlayıcısı kapanışta {@code @Scheduled} tıklarını durdurmaz (aşama zaman aşımı 20 sn
     * + bekleme 20 sn ≈ 40 sn tetiklenmeye devam eder). Bu andan sonra pod YENİ kilit ({@code ClusterLockService.stopAcquiring},
     * {@link #tryAcquireSchedulerLock}, {@link #callWithSchedulerLock}), YENİ tur ({@link #claimRound}, cron / sabit turlar)
     * ve liderlik ({@link #isSweepLeader}) almaz; süren iş adımını bitirir, kilidi kapanışa dek yenilenir.
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)   // İLK dinleyici: NotifyExecutorDrain (≤ 20 sn) kirayı geciktirmesin
    public void onContextClosed(org.springframework.context.event.ContextClosedEvent event) {
        if (applicationContext != null && event != null && event.getApplicationContext() != applicationContext) return;
        // ── R3-2 handover (çok pod Sürüm 3-2, paket C; tasarım R3-2 §5.1) ──
        // Devir yalnız ayar AÇIK ve kaydedici "hazır" derken (kuşak tutuluyor, eksiksiz, çit içinde): kaydedici kapanıştan
        // sonra biten değerlendirmelerin işlemlerini de kuyruğa alır, MOS yeni girişleri ≤ 1 sn bekletir. Aksi hâlde bu
        // yöntem 20.168.1 ile birebir aynıdır (J-1) — tek fark hazır sorusunun bellek okuması.
        com.sitemonitor.service.evalstate.EvalStateSink handoverSink = evalStateSinkForHandover();
        boolean handover = handoverSink != null && askHandoverReady(handoverSink);
        if (handover) openEvalHandover(handoverSink);
        // ── /R3-2 handover ──
        // Önce yeni iş kapısı: kapanışta tetiklenmeye devam eden @Scheduled tıkları yeni kilit / tur / liderlik almasın.
        shutdownStarted = true;
        if (lockService != null) lockService.stopAcquiring();
        stopStartupCheck();
        stopSweepLeaderRenewer();
        // ── R3-2 handover: değerlendirmeler durulur (≤ 300 ms), bekleyen her işlem yazılır ve devir işareti SON deyim
        // olarak yazılır (≤ 700 ms, yardımcı iş parçacığı) — kira ANCAK bundan sonra bırakılır (halef tam katmanı yükler) ──
        if (handover) {
            boolean quiet = awaitEvalQuiet();
            // ── R3-3 FX handover (inceleme 2026-10-29, DH-L1): dağıtık sonuç boşaltıcısı kapanış başladıktan sonra kuyruktan
            // ALINMIŞ (silinmiş) satırları çit kapalıyken değerlendiremediyse devir TEMİZ değildir — işaret yazılmaz (halef yalnız
            // gözlemleri yükler). Boşaltıcı bayrağı bileti kapatmadan önce koyar; anahtar açılıştan beri kapalıyken bayrak hep
            // false (tek bellek okuması, K-1).
            if (quiet && drainerLostResultsInHandover()) quiet = false;
            // ── /R3-3 FX handover ──
            try {
                handoverSink.flushForHandover(com.sitemonitor.service.evalstate.EvalStateSink.HANDOVER_FLUSH_MS, quiet);
            } catch (Throwable e) {
                log.warn("Devir boşaltması beklenmedik hata verdi — kira yine bırakılıyor, halef en çok gözlemleri yükler: {}",
                        e.toString());
            }
        }
        try {
            releaseSweepLeadership();
        } finally {
            if (handover) endEvalHandover();
        }
        // ── /R3-2 handover ──
    }

    // ── R3-2 handover (çok pod Sürüm 3-2, paket C) — yardımcılar ────────────────────────────────────────────────────
    // Her yardımcı Throwable DAHİL yakalar (inceleme 2026-10-28, L-5): bu ilk ContextClosedEvent dinleyicisidir; buradan
    // kaçan bir Error (ör. OutOfMemoryError) shutdownStarted'ı, durdurmaları ve kiranın bırakılmasını — Spring'in çok
    // yayıncısında hata işleyicisi olmadığından sonraki dinleyicileri de (NotifyExecutorDrain, …) — atlatırdı.

    /** Kalıcı değerlendirme durumu kaydedicisi — TEMBEL (kaydedici zamanlayıcıya bağlı; döngü kurulmaz). null = yok. */
    private volatile org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.evalstate.EvalStateSink> evalStateSinkProvider;
    /** Elle bağlanan / çözülmüş kaydedici (testler; üretimde sağlayıcıdan ilk kapanışta çözülür). */
    private volatile com.sitemonitor.service.evalstate.EvalStateSink evalStateSinkForHandover;

    /** Spring: kaydedici sağlayıcısı (isteğe bağlı; bean yoksa devir adımı hiç koşmaz = 20.168.1). */
    @Autowired(required = false)
    void setEvalStateSinkProvider(
            org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.evalstate.EvalStateSink> provider) {
        this.evalStateSinkProvider = provider;
    }

    /** Elle kurulum / testler: kaydediciyi doğrudan bağlar (null = yok). */
    void setEvalStateSinkForHandover(com.sitemonitor.service.evalstate.EvalStateSink sink) {
        this.evalStateSinkForHandover = sink;
    }

    /** Bağlı kaydedici; çözülemezse null (kapanış asla düşmez, devir adımı koşmaz). */
    private com.sitemonitor.service.evalstate.EvalStateSink evalStateSinkForHandover() {
        com.sitemonitor.service.evalstate.EvalStateSink s = evalStateSinkForHandover;
        if (s != null) return s;
        org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.evalstate.EvalStateSink> p = evalStateSinkProvider;
        if (p == null) return null;
        try {
            s = p.getIfUnique();
        } catch (Throwable e) {
            return null;
        }
        if (s != null) evalStateSinkForHandover = s;
        return s;
    }

    /** Kaydedicinin bellek okuması; istisna = hazır değil (kapanış bugünkü gibi sürer). */
    private boolean askHandoverReady(com.sitemonitor.service.evalstate.EvalStateSink sink) {
        try {
            return sink.handoverReady();
        } catch (Throwable e) {
            log.warn("Devir hazırlığı okunamadı — devir adımı atlanıyor (kapanış bugünkü gibi): {}", e.toString());
            return false;
        }
    }

    /** Devri açar: kaydedici kapanıştan sonra gelen işlemleri kabul eder, MOS yeni girişleri bekletir. Hata kapanışı durdurmaz. */
    private void openEvalHandover(com.sitemonitor.service.evalstate.EvalStateSink sink) {
        try {
            sink.openHandover();
        } catch (Throwable e) {
            log.warn("Devir açılamadı (kaydedici): {}", e.toString());
        }
        if (monitoringOutageService == null) return;
        try {
            monitoringOutageService.beginEvalHandover();
        } catch (Throwable e) {
            log.warn("Devir açılamadı (değerlendirme kapısı): {}", e.toString());
        }
    }

    /** Uçuştaki değerlendirmelerin bitmesini bekler (≤ {@code HANDOVER_QUIESCE_MS}); hata / zaman aşımı = durulmadı. */
    private boolean awaitEvalQuiet() {
        if (monitoringOutageService == null) return true;
        try {
            return monitoringOutageService.awaitEvalQuiescent(com.sitemonitor.service.evalstate.EvalStateSink.HANDOVER_QUIESCE_MS);
        } catch (Throwable e) {
            log.warn("Devirde değerlendirmelerin durulması beklenemedi — işaretsiz boşaltılır: {}", e.toString());
            return false;
        }
    }

    /** Devri kapatır (MOS kapısı serbest; idempotent). Kira bırakıldıktan SONRA. */
    private void endEvalHandover() {
        if (monitoringOutageService == null) return;
        try {
            monitoringOutageService.endEvalHandover();
        } catch (Throwable e) {
            log.warn("Devir kapatılamadı (değerlendirme kapısı): {}", e.toString());
        }
    }
    // ── /R3-2 handover ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Kira yenileyicisinin bir turu (2026-10-09): tarama iş parçacıkları meşgul olsa da lider kirasını süresi dolmadan
     * yeniler; takipçide süresi dolmuş kirayı devralmayı dener. Önbelleğe bakmaz (her tur veritabanına sorar).
     *
     * <p>2026-10-21 (çok pod R1-A): lider {@link #WEDGE_YIELD_MS} boyunca hiç tarama tıkı görmediyse kirayı BIRAKIR
     * (tıkanmış lider kirayı sonsuza dek tutmasın — MP-24); bıraktıktan sonra {@link #WEDGE_LIVENESS_MS} dolup hâlâ tık
     * yoksa canlılık BROKEN yayınlanır. Takipçi kiranın o anki bitişini de okur (izleyicinin DB çöküşü yedeği için).
     */
    void renewSweepLeadership() {
        if (clusterSchedule == null || sweepLeaderStopped) return;
        long ttl = Math.max(MIN_SWEEP_LEADER_TTL_MS, sweepLeaderTtlMs);
        long now;
        boolean leader;
        synchronized (sweepLeaderMonitor) {
            if (sweepLeaderStopped) return;
            now = scheduleClock.getAsLong();
            leader = refreshSweepLeader(now, ttl);
            if (leader) leader = !yieldIfWedged(now, ttl);
        }
        if (!leader) observeLeaseAsFollower(now);
        checkWedgeLiveness(now);
    }

    /** Lider tıkanmışsa (tıklar durdu) kirayı bırakır; bıraktıysa true. {@link #sweepLeaderMonitor} altında çağrılır. */
    private boolean yieldIfWedged(long now, long ttl) {
        long tick = lastSweepTickAt;
        if (tick <= 0 || !sweepLeaderHeld) return false;          // bu pod'da hiç tarama tıkı olmadı (zamanlayıcı yok / test)
        long since = Math.max(tick, sweepLeaderSince);
        if (now - since < WEDGE_YIELD_MS) return false;
        log.warn("Tarama liderliği tıkanmış görünüyor: {} dk'dır hiçbir izleme taraması başlamadı (zamanlayıcı iş "
                + "parçacıkları dolu ya da kilitli) — kira bırakılıyor, başka pod devralsın [instance={}]",
                (now - since) / 60_000L, INSTANCE_ID);
        try {
            clusterSchedule.releaseLease(SWEEP_LEADER);
        } catch (Exception e) {
            log.warn("Tıkanmış liderin kirası bırakılamadı (kira süresi dolunca devredilir): {}", e.getMessage());
        }
        sweepLeaderHeld = false;
        leaseConfirmedLeader = false;
        sweepLeaderCheckedAt = now;
        sweepLeaderYieldUntil = now + 2 * ttl;
        wedgeYieldedAt = now;
        publishSweepLeadership(false, now, SweepLeadershipChangedEvent.LOST);
        return true;
    }

    /** Bıraktıktan sonra da tık gelmiyorsa canlılık BROKEN (bir kez); tıklar dönünce CORRECT ve bırakış unutulur. */
    private void checkWedgeLiveness(long now) {
        long yielded = wedgeYieldedAt;
        if (yielded <= 0) return;
        long tick = lastSweepTickAt;
        if (tick > yielded) {
            wedgeYieldedAt = 0L;
            if (livenessBroken) {
                livenessBroken = false;
                log.info("Tarama tıkları geri geldi — canlılık yeniden CORRECT [instance={}]", INSTANCE_ID);
                publishLiveness(org.springframework.boot.availability.LivenessState.CORRECT);
            }
            return;
        }
        if (!livenessBroken && tick > 0 && now - tick >= WEDGE_LIVENESS_MS) {
            livenessBroken = true;
            log.error("Bu pod'un zamanlayıcısı {} dk'dır hiçbir izleme taraması başlatmadı — canlılık BROKEN (kubelet pod'u "
                    + "yeniden başlatır) [instance={}]", (now - tick) / 60_000L, INSTANCE_ID);
            publishLiveness(org.springframework.boot.availability.LivenessState.BROKEN);
        }
    }

    private void publishLiveness(org.springframework.boot.availability.LivenessState state) {
        if (eventPublisher == null) return;
        try {
            AvailabilityChangeEvent.publish(eventPublisher, this, state);
        } catch (Exception e) {
            log.warn("Canlılık durumu yayınlanamadı: {}", e.toString());
        }
    }

    /** Takipçi: kiranın o anki bitişini okur (izleyicinin "lider ölmüş olabilir" yedeği). Hata gözlemi değiştirmez. */
    private void observeLeaseAsFollower(long now) {
        if (clusterSchedule == null || sweepLeaderStopped) return;
        try {
            var lease = clusterSchedule.lease(SWEEP_LEADER);
            observedLease = new ObservedLease(now, lease == null ? now : lease.untilMs());
            leaseConfirmedLeader = lease != null && clusterSchedule.owner().equals(lease.owner()) && lease.untilMs() >= now;
        } catch (Exception e) {
            log.debug("Kira gözlemi okunamadı: {}", e.toString());
        }
    }

    /**
     * Kira yenileyicisini başlatır (açılış; küme kaydı yoksa hiçbir şey yapmaz). Ayrıca alarm hattına "zamanlanmış sonuç
     * yalnız liderden" kapısını takar: kirayı kaybeden pod'un yarıda kalmış taramasının sonucu alarm durumuna yazılmaz.
     */
    void startSweepLeaderRenewer() {
        if (clusterSchedule == null || sweepLeaderRenewer != null) return;
        long ttl = Math.max(MIN_SWEEP_LEADER_TTL_MS, sweepLeaderTtlMs);
        long period = Math.max(5_000L, ttl / 3);
        java.util.concurrent.ScheduledExecutorService ex = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sweep-leader-lease");
            t.setDaemon(true);
            return t;
        });
        ex.scheduleWithFixedDelay(() -> {
            // Her şey yakalanır: zamanlanmış görev bir kez fırlatırsa ScheduledExecutorService onu BİR DAHA koşturmaz.
            try {
                renewSweepLeadership();
            } catch (Throwable t) {
                long last = sweepLeaderWarnAt.get();
                if (System.currentTimeMillis() - last >= 60_000L
                        && sweepLeaderWarnAt.compareAndSet(last, System.currentTimeMillis())) {
                    log.warn("Tarama liderliği kirası yenilenemedi (sonraki turda yeniden denenecek): {}", t.toString());
                }
            }
        }, period, period, java.util.concurrent.TimeUnit.MILLISECONDS);
        sweepLeaderRenewer = ex;
        if (monitoringOutageService != null) monitoringOutageService.setScheduledResultsFence(this::isSweepLeader);
        log.info("Tarama liderliği kira yenileyicisi başladı (her {} sn)", period / 1000);
    }

    /** Yenileyiciyi durdurur (kapanış) — kira bırakılmadan ÖNCE, kapanırken yeniden alınmasın. */
    void stopSweepLeaderRenewer() {
        java.util.concurrent.ScheduledExecutorService ex = sweepLeaderRenewer;
        if (ex == null) return;
        ex.shutdownNow();
        sweepLeaderRenewer = null;
    }

    /**
     * Zarif kapanış: kira bendeyse bırakılır ki takipçi pod bir sonraki tıkta (kira süresini beklemeden) devralsın;
     * bu pod artık kirayı yeniden almaz (kapanırken koşan bir tıkta kendini yeniden lider yapmasın).
     */
    public void releaseSweepLeadership() {
        sweepLeaderStopped = true;
        if (clusterSchedule == null) return;
        // Kilit altında: yarıda kalmış bir kira yoklaması bitmeden bırakılmaz (yoksa bırakılan kirayı geri alabilirdi)
        // ve RELEASED olayı bu pod'un son GAINED olayından sonra, TAM BİR KEZ yayınlanır (ikinci çağrı: was = false).
        synchronized (sweepLeaderMonitor) {
            try {
                if (clusterSchedule.releaseLease(SWEEP_LEADER)) {
                    log.info("Tarama liderliği kapanışta bırakıldı [instance={}]", INSTANCE_ID);
                }
            } catch (Exception e) {
                log.warn("Tarama liderliği kapanışta bırakılamadı (kira süresi dolunca devredilir): {}", e.getMessage());
            }
            boolean was = sweepLeaderHeld;
            sweepLeaderHeld = false;
            leaseConfirmedLeader = false;
            if (was) publishSweepLeadership(false, scheduleClock.getAsLong(), SweepLeadershipChangedEvent.RELEASED);
        }
    }

    /** Açılış: aynı makinedeki önceki örneğin (çökmüş) kirasını sil — tek pod'un kaba yeniden başlatması taramaları
     *  kira süresi boyunca durdurmasın ({@link #clearStaleLocksForThisHost} ile aynı varsayım). */
    private void clearStaleSweepLeaderOfThisHost() {
        if (clusterSchedule == null) return;
        try {
            if (clusterSchedule.clearLeaseOfPreviousInstance(SWEEP_LEADER, HOSTNAME + "-") > 0) {
                log.info("Bu host'taki önceki örneğin tarama liderliği kirası temizlendi");
            }
        } catch (Exception e) {
            log.warn("Önceki örneğin tarama liderliği kirası temizlenemedi: {}", e.getMessage());
        }
    }

    /** System Health için kiranın anlık durumu (bean yoksa null). */
    private Map<String, Object> sweepLeaderStatus() {
        if (clusterSchedule == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            var lease = clusterSchedule.lease(SWEEP_LEADER);
            long now = scheduleClock.getAsLong();
            m.put("owner", lease == null ? null : lease.owner());
            m.put("owner_pod", lease == null ? null : com.sitemonitor.service.health.ClusterHealthStore.podOf(lease.owner()));
            m.put("until", lease == null ? null : ISO.format(Instant.ofEpochMilli(lease.untilMs())));
            m.put("expired", lease == null || lease.untilMs() < now);
            m.put("held_by_me", lease != null && lease.untilMs() >= now && clusterSchedule.owner().equals(lease.owner()));
            m.put("renewer", sweepLeaderRenewer != null);
            // Tıkanma (MP-24): son tarama tıkı ve tıkanma yüzünden bırakılmışsa anı (bu pod'un belleği).
            long tick = lastSweepTickAt;
            m.put("last_sweep_tick", tick > 0 ? ISO.format(Instant.ofEpochMilli(tick)) : null);
            if (wedgeYieldedAt > 0) m.put("wedge_yielded_at", ISO.format(Instant.ofEpochMilli(wedgeYieldedAt)));
        } catch (Exception e) {
            log.debug("Tarama lideri kirası okunamadı: {}", e.getMessage());
            m.put("error", e.getClass().getSimpleName());
        }
        return m;
    }

    /** {@code ${anahtar:varsayılan}} → canlı değer (Environment yoksa varsayılan); düz ifade aynen döner. */
    private String resolvePlaceholder(String expr) {
        if (expr == null || !expr.startsWith("${")) return expr;
        if (environment != null) return environment.resolvePlaceholders(expr);
        int colon = expr.indexOf(':');
        int end = expr.lastIndexOf('}');
        return colon > 0 && end > colon ? expr.substring(colon + 1, end) : expr;
    }

    // ── Port / DNS / Uptime periodic checks ──────────────────────────────────

    /**
     * Tur tabanlı süpürmelerin (erişilebilirlik, günlük SSL/alan adı, derin crawl) uyanma aralığı (2026-10-09). Tur
     * aralığını artık {@code @Scheduled(fixedDelay)} değil küme tur kaydı ({@link #roundDue}) verir: her pod bu sıklıkta
     * uyanır, bellekte vadesi gelmemişse hiçbir sorgu atmadan döner. Böylece yeniden başlatılan ya da sonradan açılan
     * pod'un kendi zamanlayıcı fazı turu bir aralık daha geciktirmez (ör. saatlik turda ~2 saatlik boşluk olmaz).
     */
    static final String ROUND_TICK = "${site.monitor.scheduler.round-tick-ms:60000}";

    /** Envanter erişilebilirlik turu aralığı (ms) — UptimeIntervalDefaultTest bu varsayılanı pinler. */
    @Value("${site.monitor.uptime.interval-ms:3600000}")
    private long uptimeIntervalMs = 3_600_000L;

    /** Envanter erişilebilirlik (HTTP uptime) süpürmesi — 2026-09-19'dan beri SAATLİK: Durum İzleme kartında
     *  SSL Kontrol Geçmişi saat başı (sweepCron) dolarken HTTP Kontrol Geçmişi 5 dk'da bir doluyordu; iki geçmiş
     *  aynı sıklıkta olsun diye varsayılan 1 saate çekildi (application.properties ile aynı değer, pin:
     *  UptimeIntervalDefaultTest). DOWN teyidi bu aralıktan bağımsızdır (confirm-* parametreleri).
     *
     *  <p>2026-10-09: aralık KÜME GENELİ tur kaydıyla ({@code round:uptime}) sağlanır — kilit tur bitince bırakıldığı
     *  için 2 pod'da tur saatte iki kez koşuyordu. Metot {@link #ROUND_TICK} sıklığında uyanır. */
    @Scheduled(fixedDelayString = ROUND_TICK, initialDelayString = "60000")
    public void runUptimeChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.uptime.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!roundMayBeDue("uptime", uptimeIntervalMs)) return;   // bu pod biliyor: tur vadesi gelmedi → sorgu yok
        // HA: tüm-tur dağıtık kilit — 2+ pod'da bir turu yalnız bir pod çalıştırır (çakışma); tur kaydı tekrarı önler.
        if (!tryAcquireSchedulerLock("uptime-sweep", sweepLockTtlMinutes)) {
            logSkip("Uptime sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            if (!claimRound("uptime", uptimeIntervalMs)) return;   // bu aralığın turu (başka pod'da) zaten koştu
            // İki aşamalı tur (2026-10-21, MP-15): yalnız gövde normal biter ve pod hâlâ liderse tamamlanır; yarıda kalan tur
            // (devir, kapanış) koşu kirası dolunca yeniden koşar — bir saat kaybolmaz.
            boolean done = false;
            try {
                runUptimeChecksLocked();
                done = true;
            } finally {
                finishRound("uptime", done && isSweepLeader());
            }
        } finally {
            releaseSchedulerLock("uptime-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek uptime sweep gövdesi (bkz. runUptimeChecks). */
    private void runUptimeChecksLocked() {
        List<CertificateInventory> active = inventoryRepo.findByActiveTrueOrderByDomainAsc();
        if (active.isEmpty()) return;
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        // Faz 1: ağ kontrolleri certCheckExecutor'da paralel başlar (F1); Faz 2: sonuçlar sıralı işlenir.
        List<Map.Entry<CertificateInventory, java.util.function.Supplier<UptimeRun>>> started = new ArrayList<>();
        for (CertificateInventory inv : active) {
            if (inv.isManual()) continue;   // elle yüklenen sertifika (2026-10-06): ağ hedefi yok → erişilebilirlik yoklanmaz
            int port = inv.getPort() != null ? inv.getPort() : 443;
            started.add(Map.entry(inv, startNetworkCheck(() -> recheckUptimeRun(inv.getDomain(), port, uptimeViaProxy(inv)))));
        }
        for (var entry : started) {
            CertificateInventory inv = entry.getKey();
            int port = inv.getPort() != null ? inv.getPort() : 443;
            try {
                UptimeRun run = entry.getValue().get();
                Map<String, Object> r = run.result();
                // monitor_id = envanter kimliği (2026-11-05, aktivite zenginleştirmesi A): TLS_GRADE_DROPPED ve sertifika
                // satırlarıyla tutarlı — ayrıntı / zaman çizelgesi / ilgili satırlar bu satırı izlemeye bağlar.
                UptimeCheck row = run.row();
                activityLog.recordCheck(ActivityLogService.UPTIME, inv.getId(), inv.getDomain(),
                        inv.getDomain() + ":" + port, inv.getTeamId(), false, "scheduler", r,
                        row == null ? null : ActivityLogService.Refs.check(row.getId(), null, row.getFailureReason(),
                                row.getFailureDetail()));
                // inventory_id (H paketi 2026-11-26): alarm e-postasının bağlantısı Durum İzleme satırını açar. monitor_id
                // DEĞİL — o anahtar izleme türlerinin kimliğidir; sertifika ailesi alarmları envanter satırıyla eşleşir.
                Map<String, Object> accCtx = new LinkedHashMap<>();
                accCtx.put("port", port);
                if (inv.getId() != null) accCtx.put("inventory_id", inv.getId());
                sweep.add(new MonitoringOutageService.SweepItem(
                        EscalationService.TYPE_ACCESSIBILITY, inv.getDomain(), String.valueOf(port),
                        "up".equals(r.get("status")), (String) r.get("error"),
                        accCtx,
                        () -> recheckUptime(inv.getDomain(), port, uptimeViaProxy(inv))));
            } catch (Exception e) {
                log.warn("Uptime check failed for {}:{}: {}", inv.getDomain(), port, e.getMessage());
            }
        }
        // Erişilebilirlik alarm pipeline'ı — hatası sweep'i asla kırmasın
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_ACCESSIBILITY, sweep);
        } catch (Exception e) {
            log.warn("Uptime outage processing failed: {}", e.getMessage(), e);
        }
        log.debug("Uptime HTTP checks complete: {} domains", active.size());
    }

    /** Uptime check + uptime_checks persist'i — hem sweep hem teyit re-check'leri
     *  bu yoldan geçer (teyit izi Durum izleme geçmişinde görünür). */
    private Map<String, Object> recheckUptime(String domain, int port) {
        return recheckUptime(domain, port, false);
    }

    /**
     * Durum yoklaması envanter kaydının "Proxy üzerinden kontrol et" tercihini onurlandırır (2026-09-21):
     * sertifika kontrolüyle AYNI karar ({@code ProxySettings.useFor}: bayrak Evet + vekil tanımlı + hedef NO_PROXY'de
     * değil). Hayır olan kayıtlar bugünkü gibi doğrudan çıkar — yol yalnız envanterde Evet işaretli alan adlarında değişir.
     */
    private boolean uptimeViaProxy(CertificateInventory inv) {
        return proxySettings != null && inv != null
                && proxySettings.useFor(inv.getDomain(), Boolean.TRUE.equals(inv.getUseProxy()));
    }

    private Map<String, Object> recheckUptime(String domain, int port, boolean viaProxy) {
        return recheckUptimeRun(domain, port, viaProxy).result();
    }

    /** Uptime kontrolü + yazılan geçmiş satırı (aktivite satırının {@code check_id}'si için; yazılamadıysa satır null). */
    private record UptimeRun(Map<String, Object> result, UptimeCheck row) {}

    private UptimeRun recheckUptimeRun(String domain, int port, boolean viaProxy) {
        Map<String, Object> r = uptimeHttpCheckerService.check(domain, port, 10000, viaProxy);
        UptimeCheck saved = null;
        try {
            UptimeCheck check = new UptimeCheck();
            check.setDomain(domain);
            check.setPort(port);
            check.setStatus((String) r.getOrDefault("status", "down"));
            check.setResponseMs(r.get("response_ms") != null
                    ? ((Number) r.get("response_ms")).longValue() : null);
            check.setError((String) r.get("error"));
            check.setCheckedAt(ISO.format(Instant.now()));
            check.setMaintenance(maintenanceService.isUnderMaintenance(domain));   // bakımdaysa uptime %'den hariç
            check.setFailureReason(CheckFailure.reasonOf(r));   // hata teşhisi (2026-10-05) — yalnız "down"da dolu
            check.setFailureDetail(CheckFailure.detailOf(r));
            check.setRecheck(CheckRunContext.recheckFlag());   // H paketi: teyit / kurtarma satırı erişilebilirliğe girmez
            UptimeCheck written = uptimeCheckRepo.save(check);
            saved = written != null ? written : check;
        } catch (Exception e) {
            log.warn("Uptime kaydı yazılamadı: {}:{} — {}", domain, port, e.getMessage());
        }
        return new UptimeRun(r, saved);
    }

    @Scheduled(fixedDelayString = PORT_SWEEP_TICK, initialDelayString = "45000")
    public void runPortChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.port.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        // HA: tüm-tur dağıtık kilit — 2+ pod'da bir turu yalnız bir pod çalıştırır.
        if (!tryAcquireSchedulerLock("port-sweep", sweepLockTtlMinutes)) {
            logSkip("Port sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runPortChecksLocked();
        } finally {
            releaseSchedulerLock("port-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek port sweep gövdesi (bkz. runPortChecks). */
    private void runPortChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.PORT)) { runPortDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.PORT)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<PortMonitor> monitors = portMonitorRepo.findByActiveTrue();
        boolean cleanupDue = orphanCleanupDue("port");
        // Öksüz port alarmı temizliği: host rename/silme sonrası recovery'nin kapatamadığı açık PORT_DOWN alarmı (ping ile paritede).
        if (cleanupDue) cleanupOrphanPortAlerts();   // R3-3 B: ayrıştırıldı (dağıtık kipin lider görevleriyle ortak)
        if (monitors.isEmpty()) return;
        // Skip monitors whose host is no longer in active inventory (soft-deleted / inactive)
        // Elle yüklenen sertifika kaydı (2026-10-06) bir ağ hedefi değildir → envanter türevi port izlemesine kapı açmaz.
        Set<String> activeDomains = activeNetworkInventoryDomains();   // R3-3 B: ayrıştırıldı
        int checked = 0, skipped = 0;
        // Envanteri pasifleşen monitör hiç kontrol edilmiyor → recovery de gelmiyor. Açık alarmı sessizce
        // kapatılmazsa SONSUZA KADAR açık kalır (öksüz temizliği monitör satırı durduğu için dokunmaz).
        Set<String> skippedHosts = new LinkedHashSet<>();
        Set<String> checkableHosts = new HashSet<>();
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        // Faz 1: gating sweep thread'inde; ağ kontrolü certCheckExecutor'da paralel başlar (F1).
        List<Map.Entry<PortMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (PortMonitor m : monitors) {
            if (inventoryGated(m.getStandalone(), m.getHost(), activeDomains)) {   // standalone → envanter-skip baypas (R3-3 B: ortak kapı)
                skipped++;
                if (m.getHost() != null) skippedHosts.add(m.getHost());
                continue;
            }
            if (m.getHost() != null) checkableHosts.add(m.getHost());   // checkDue ile atlanan da KONTROL EDİLEBİLİR sayılır
            if (!classicCheckDue("port", m.getId(), m.getIntervalSeconds())) continue;   // aralığı dolmadı → bu sweep'te atla (R3-3 FX: + bekletilen dönem / klasik damga)
            started.add(Map.entry(m, startNetworkCheck(() -> recheckPort(m))));
        }
        skippedHosts.removeAll(checkableHosts);   // aynı host'u izleyen aktif monitör varsa alarmı bırak
        if (cleanupDue && !skippedHosts.isEmpty()) closeInventoryInactivePortAlerts(skippedHosts);   // R3-3 B: ayrıştırıldı
        // Faz 2: sonuçlar sweep thread'inde SIRALI işlenir — item/alarm semantiği birebir korunur.
        for (var entry : started) {
            PortMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                // ctxExtra: port/protocol + per-monitor teyit/recovery override'ları (ping/keyword ile aynı → tunable + aktif recovery)
                // Hata fırlatan monitör item üretmez — yanlış all-up resolve olmaz
                sweep.add(portSweepItem(m, r));
                baselinePortScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider)
                MonitoringOutageService.SweepItem slow = portSlowSweepItem(m, r);   // R3-3 B: ayrıştırıldı (D-7: null = kalem yok)
                if (slow != null) slowSweep.add(slow);
                checked++;
            } catch (Exception e) {
                log.warn("Port check failed for {}:{}: {}", m.getHost(), m.getPort(), e.getMessage());
            }
        }
        feedPortSweep(sweep, slowSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Port checks complete: {} monitors ({} skipped — not in active inventory)", checked, skipped);
    }

    // ── R3-3 B port (çok pod Sürüm 3-3, paket B; tasarım R3-3 §4.2) — klasik gövdeden SAF ayrıştırma ─────────────────
    // Klasik tarama ve dağıtık değerlendirici AYNI kurucuları / kapıları çağırır (K-3). Davranış 20.169.0'ın aynısı
    // (ClassicSweepGoldenTest).

    /** Öksüz port alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanPortAlerts() {
        try {
            // SİLİNMİŞ standalone satır (deleted_at, 2026-09-27) host'u "hâlâ izleniyor" saymaz — silinen
            // izlemenin açık alarmı öksüz sayılıp kapanabilsin (kalıcı silinen kardeş türlerle aynı sonuç).
            // Tek kolon okunur (PF3 #3; süzgeç sorguda: host dolu, deleted_at boş).
            java.util.Set<String> existingHosts = new java.util.HashSet<>(portMonitorRepo.findOrphanCheckKeys());
            escalationService.resolveOrphanedPortAlerts(existingHosts);
        } catch (Exception e) {
            log.warn("Öksüz port alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Envanterde aktif olmadığı için atlanan türev port izlemelerinin açık alarmları sessizce kapanır. */
    private void closeInventoryInactivePortAlerts(Set<String> skippedHosts) {
        log.info("Port izlemesi envanterde aktif olmadığı için atlandı ({}): {}", skippedHosts.size(), skippedHosts);
        for (String host : skippedHosts) {
            escalationService.resolveOpenAlertsSilently(host,
                    Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW),
                    "Sistem (envanterde aktif değil — izleme durdu)");
        }
    }

    /**
     * PORT_SLOW kalemi (klasik 2. aşamadan ayrıştırıldı): yanıt süresi eşiği (opsiyonel; özellik KAPALI → sentetik up = asılı
     * alarmı kapat; ölçülemedi / erişim hatası → {@code null}, kalem YOK — D-7).
     */
    MonitoringOutageService.SweepItem portSlowSweepItem(PortMonitor m, Map<String, Object> r) {
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON)))
            return portBaselineSlowItem(m, r);
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("port", m.getPort());
        slowCtx.put("protocol", m.getProtocol() != null ? m.getProtocol() : "TCP");
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) slowCtx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) slowCtx.put("standalone", true);
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        int slowTh = m.getSlowThresholdMs() != null ? m.getSlowThresholdMs() : 3000;
        slowCtx.put("threshold_ms", slowTh);
        Long respMs = r.get("response_ms") instanceof Number rn ? rn.longValue() : null;
        if (respMs != null) slowCtx.put("response_ms", respMs);
        boolean slowEnabled = Boolean.TRUE.equals(m.getSlowResponseEnabled());
        // D-7 (2026-09-29): port kapalı / erişim hatası / süre yok = ÖLÇÜLEMEDİ, "sağlıklı" DEĞİL → kalem üretilmez
        // (açık yavaşlık alarmı port düşükken "ÇÖZÜLDÜ" diye kapanmaz). Özellik kapalıysa sentetik "up" sürer.
        boolean measured = "up".equals(r.get("status")) && r.get("error") == null && respMs != null;
        boolean slowDown = slowEnabled && measured && respMs > slowTh;
        if (slowEnabled && !measured) return null;
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PORT_SLOW, m.getHost(),
                respMs != null ? respMs + " ms" : "slow",
                !slowDown, null,
                chanCtx(slowCtx, m), () -> evalPortSlow(m));
    }

    /** Port kesinti alarm pipeline'ı — hatası sweep'i asla kırmasın (DOWN önce, SLOW sonra; klasik sıra). */
    private void feedPortSweep(List<MonitoringOutageService.SweepItem> sweep,
                               List<MonitoringOutageService.SweepItem> slowSweep) {
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PORT_DOWN, sweep);
        } catch (Exception e) {
            log.warn("Port outage processing failed: {}", e.getMessage(), e);
        }
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PORT_SLOW, slowSweep);
        } catch (Exception e) {
            log.warn("Port slow outage processing failed: {}", e.getMessage());
        }
    }

    /** Dağıtık kipte port taramasının LİDER görevleri: öksüz temizliği + envanter dışı türev izlemelerin sessiz kapanışı. */
    private void runPortDuties() {
        // R3-3 FX (DA-L4): görevler 5 dk'da bir — izlemeler yalnız temizlik vadesindeyse okunur (her 30 sn değil; sonuç aynı)
        if (!orphanCleanupDue("port")) return;
        cleanupOrphanPortAlerts();
        List<PortMonitor> monitors = portMonitorRepo.findByActiveTrue();
        if (monitors.isEmpty()) return;
        Set<String> activeDomains = activeNetworkInventoryDomains();
        Set<String> skippedHosts = new LinkedHashSet<>();
        Set<String> checkableHosts = new HashSet<>();
        for (PortMonitor m : monitors) {
            if (inventoryGated(m.getStandalone(), m.getHost(), activeDomains)) {
                if (m.getHost() != null) skippedHosts.add(m.getHost());
            } else if (m.getHost() != null) {
                checkableHosts.add(m.getHost());
            }
        }
        skippedHosts.removeAll(checkableHosts);
        if (!skippedHosts.isEmpty()) closeInventoryInactivePortAlerts(skippedHosts);
    }
    // ── /R3-3 B port ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Port check + port_checks persist'i — sweep ve teyit re-check'leri bu
     *  yoldan geçer (teyit izi port geçmişinde görünür). {"status","error"} döner. */
    private Map<String, Object> recheckPort(PortMonitor m) {
        Map<String, Object> r = portCheckerService.check(m);
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok
        boolean open = Boolean.TRUE.equals(r.getOrDefault("open", false));
        PortCheck written = null;
        try {
            PortCheck check = new PortCheck();
            check.setMonitorId(m.getId());
            check.setOpen(open);
            check.setResponseMs(r.get("response_ms") != null ? ((Number) r.get("response_ms")).longValue() : null);
            check.setError((String) r.get("error"));
            check.setCheckedAt(ISO.format(Instant.now()));
            check.setFailureReason(CheckFailure.reasonOf(r));   // hata teşhisi (2026-10-05) — yalnız kapalıda dolu
            check.setFailureDetail(CheckFailure.detailOf(r));
            check.setRecheck(CheckRunContext.recheckFlag());   // H paketi: teyit / kurtarma satırı erişilebilirliğe girmez
            check.setInMaintenance(maintenanceMark(m.getHost()));   // R1: planlı bakım işareti
            PortCheck saved = portCheckRepo.save(check);
            written = saved != null ? saved : check;
        } catch (Exception e) {
            log.warn("Port kaydı yazılamadı: {}:{} — {}", m.getHost(), m.getPort(), e.getMessage());
        }
        activityLog.recordCheck(ActivityLogService.PORT, m.getId(), m.getName(),
                m.getHost() + ":" + m.getPort(), m.getTeamId(), false, "scheduler", r, ActivityLogService.refs(written));
        return portOutcome(r);
    }

    /** Yavaş yanıt yeniden-ölçümü (PORT_SLOW confirm/recovery re-check'i) — taze check, PortCheck PERSIST ETMEZ.
     *  {"status":"up"|"down"|"skipped","response_ms"?,"threshold_ms"} döner. slowResponseEnabled kapalı → up;
     *  erişim hatası / kapalı port / süre yok → "skipped" (D-7: ölçülemedi = kanıt yok; teyit/kurtarma zinciri saymaz). */
    private Map<String, Object> evalPortSlow(PortMonitor m) {
        Map<String, Object> out = new LinkedHashMap<>();
        int th = m.getSlowThresholdMs() != null ? m.getSlowThresholdMs() : 3000;
        out.put("threshold_ms", th);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) { out.put("status", "up"); return out; }
        Map<String, Object> r = portCheckerService.check(m);
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        if (ms != null) out.put("response_ms", ms);
        if (r.get("error") != null || !Boolean.TRUE.equals(r.get("open")) || ms == null) {
            out.put("status", "skipped");
            return out;
        }
        out.put("status", ms > th ? "down" : "up");
        return out;
    }

    // ── Keyword monitor sweep (serbest-form; envanter filtresi YOK) ──────────────
    @Scheduled(fixedDelayString = KEYWORD_SWEEP_TICK, initialDelayString = "55000")
    public void runKeywordChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.keyword.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        // HA: tüm-tur dağıtık kilit — 2+ pod'da bir turu yalnız bir pod çalıştırır.
        if (!tryAcquireSchedulerLock("keyword-sweep", sweepLockTtlMinutes)) {
            logSkip("Keyword sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runKeywordChecksLocked();
        } finally {
            releaseSchedulerLock("keyword-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek keyword sweep gövdesi (bkz. runKeywordChecks). */
    private void runKeywordChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.KEYWORD)) { runKeywordDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.KEYWORD)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<KeywordMonitor> monitors = keywordMonitorRepo.findByActiveTrue();
        // Öksüz keyword alarmı temizliği: url rename/silme sonrası recovery'nin kapatamadığı açık KEYWORD alarmı (ping ile paritede).
        if (orphanCleanupDue("keyword")) cleanupOrphanKeywordAlerts();   // R3-3 B: ayrıştırıldı
        if (monitors.isEmpty()) return;
        int checked = 0;
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        // Faz 1: gating sweep thread'inde; ağ kontrolü certCheckExecutor'da paralel başlar (F1).
        List<Map.Entry<KeywordMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (KeywordMonitor m : monitors) {
            if (!classicCheckDue("keyword", m.getId(), m.getIntervalSeconds())) continue;   // aralığı dolmadı → bu sweep'te atla (R3-3 FX)
            started.add(Map.entry(m, startNetworkCheck(() -> recheckKeyword(m, true))));
        }
        List<MonitoringOutageService.SweepItem> changeSweep = new ArrayList<>();
        // Faz 2: sonuçlar sweep thread'inde SIRALI işlenir.
        for (var entry : started) {
            KeywordMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                sweep.add(keywordSweepItem(m, r));
                baselineKeywordScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* + örnek (lider)
                MonitoringOutageService.SweepItem slow = keywordSlowSweepItem(m, r);   // R3-3 B: ayrıştırıldı (D-7: null = kalem yok)
                if (slow != null) slowSweep.add(slow);
                MonitoringOutageService.SweepItem change = keywordChangeSweepItem(m, r);   // kw-be2 Aşama 2 (§7.2): null = kalem yok
                if (change != null) changeSweep.add(change);
                checked++;
            } catch (Exception e) {
                log.warn("Keyword check failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        feedKeywordSweep(sweep, slowSweep, changeSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Keyword checks complete: {} monitors", checked);
    }

    // ── R3-3 B keyword (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ───────────────────────────────────

    /** Öksüz keyword alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanKeywordAlerts() {
        try {
            java.util.Set<String> existingUrls = new java.util.HashSet<>(keywordMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedKeywordAlerts(existingUrls);
        } catch (Exception e) {
            log.warn("Öksüz keyword alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /**
     * KEYWORD_SLOW kalemi (klasik 2. aşamadan ayrıştırıldı): yanıt süresi eşiği (opsiyonel; özellik KAPALI → sentetik up =
     * asılı alarmı kapat; ölçülemedi / HTTP hatası → {@code null}, kalem YOK — D-7).
     */
    MonitoringOutageService.SweepItem keywordSlowSweepItem(KeywordMonitor m, Map<String, Object> r) {
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON)))
            return keywordBaselineSlowItem(m, r);
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("url", m.getUrl());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        int slowTh = m.getSlowThresholdMs() != null ? m.getSlowThresholdMs() : 3000;
        slowCtx.put("threshold_ms", slowTh);
        Long respMs = r.get("response_ms") instanceof Number rn ? rn.longValue() : null;
        if (respMs != null) slowCtx.put("response_ms", respMs);
        boolean slowEnabled = Boolean.TRUE.equals(m.getSlowResponseEnabled());
        // D-7 (2026-09-29): HTTP hatası / süre yok = ÖLÇÜLEMEDİ → kalem yok (eskiden "up" sayılıp açık yavaşlık
        // alarmını hedef düşükken kapatıyordu). Özellik kapalıysa sentetik "up" asılı alarmı kapatmaya devam eder.
        // B5 (kw sözleşmesi §5.2): durum kodu kuralı AÇIKKEN yalnız KABUL EDİLEN yanıtın süresi ölçülmüş sayılır (hızlı bir 503
        // sayfası yavaşlık alarmını kapatmasın); kural kapalıyken (anahtar yok / null) bugünkü gibi.
        boolean measured = r.get("error") == null && respMs != null && !Boolean.FALSE.equals(r.get("status_accepted"));
        boolean slowDown = slowEnabled && measured && respMs > slowTh;
        if (slowEnabled && !measured) return null;
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_KEYWORD_SLOW, m.getUrl(),
                respMs != null ? respMs + " ms" : "slow",
                !slowDown, null,
                chanCtx(slowCtx, m), () -> evalKeywordSlow(m));
    }

    /** Keyword alarm pipeline'ı (KEYWORD önce, KEYWORD_SLOW sonra; klasik sıra) — hatası taramayı kırmasın. */
    private void feedKeywordSweep(List<MonitoringOutageService.SweepItem> sweep,
                                  List<MonitoringOutageService.SweepItem> slowSweep) {
        feedKeywordSweep(sweep, slowSweep, List.of());
    }

    /**
     * ... + KEYWORD_CHANGED üçüncü (kw-be2 Aşama 2, §7.2). İçerik değişimi açık izleme yoksa (liste boş) HİÇ çağrılmaz — eski
     * izlemelerin turu bugünküyle aynı kalır.
     */
    private void feedKeywordSweep(List<MonitoringOutageService.SweepItem> sweep,
                                  List<MonitoringOutageService.SweepItem> slowSweep,
                                  List<MonitoringOutageService.SweepItem> changeSweep) {
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD, sweep);
        } catch (Exception e) {
            log.warn("Keyword outage processing failed: {}", e.getMessage(), e);
        }
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD_SLOW, slowSweep);
        } catch (Exception e) {
            log.warn("Keyword slow outage processing failed: {}", e.getMessage());
        }
        if (changeSweep == null || changeSweep.isEmpty()) return;
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD_CHANGED, changeSweep);
        } catch (Exception e) {
            log.warn("Keyword content change processing failed: {}", e.getMessage());
        }
    }

    /**
     * KEYWORD_CHANGED kalemi (kw-be2 Aşama 2, §7.2 — SEVİYE tetikli): yalnız içerik değişimi açık izlemede ve değişim
     * DEĞERLENDİRİLDİYSE ({@code content_changed} true / false); temel yok / ölçülemedi / kapalı → {@code null} (kalem yok).
     * Kesinti DEĞİL (hata metni yok → ağ bastırmasına girmez); seviye izlemenin {@code alert_level}'ı.
     */
    MonitoringOutageService.SweepItem keywordChangeSweepItem(KeywordMonitor m, Map<String, Object> r) {
        if (!Boolean.TRUE.equals(m.getChangeDetect()) || !(r.get("content_changed") instanceof Boolean changed)) return null;
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        Object summary = r.get("change_summary");
        if (summary != null) {
            ctx.put("change_summary", summary);
            Integer lines = com.sitemonitor.service.keyword.content.KeywordChangeDetector.changedLines(summary);
            if (lines != null) ctx.put("changed_lines", lines);
        }
        if (r.get("baseline_taken_at") != null) ctx.put("baseline_taken_at", r.get("baseline_taken_at"));
        if (r.get("baseline_source") != null) ctx.put("baseline_source", r.get("baseline_source"));
        if (m.getChangeMask() != null && !m.getChangeMask().isBlank()) ctx.put("change_mask", m.getChangeMask());
        if (m.getChangeSelector() != null && !m.getChangeSelector().isBlank()) ctx.put("change_selector", m.getChangeSelector());
        ctx.put("checked_at", ISO.format(Instant.now()));
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_KEYWORD_CHANGED, m.getUrl(), "içerik",
                !changed, null,
                chanCtx(ctx, m), () -> evalKeywordChange(m));
    }

    /**
     * KEYWORD_CHANGED teyit / kurtarma yeniden ölçümü (§7.2): taze kontrol, SATIR YAZMAZ, temel ALMAZ; değişim değerlendirilemezse
     * (temel yok / istek tamamlanmadı / kabul dışı durum) kanıt yok → {@code skipped}.
     */
    private Map<String, Object> evalKeywordChange(KeywordMonitor m) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(m.getChangeDetect())) { out.put("status", "up"); return out; }
        Map<String, Object> r = keywordCheckerService.check(keywordSpec(m, true).toBuilder().diagnose(false).build());
        if (!(r.get("content_changed") instanceof Boolean changed)) {
            out.put("status", "skipped");
            return out;
        }
        out.put("status", changed ? "down" : "up");
        if (r.get("change_summary") != null) out.put("change_summary", r.get("change_summary"));
        return out;
    }

    /** Dağıtık kipte keyword taramasının LİDER görevi: öksüz alarm temizliği (5 dk'da bir). */
    private void runKeywordDuties() {
        if (orphanCleanupDue("keyword")) cleanupOrphanKeywordAlerts();
    }
    // ── /R3-3 B keyword ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Teyit / kurtarma yeniden kontrolü (KEYWORD kaleminin): zamanlanmış DEĞİL — temel almaz (§7.2). */
    private Map<String, Object> recheckKeyword(KeywordMonitor m) {
        return recheckKeyword(m, false);
    }

    /** Keyword check + keyword_results persist'i. Karar ({@code ok}) kontrolde verilir (kw sözleşmesi §2: durum kodu kuralı,
     *  son URL kuralı, adet koşulu, kurallar, boyut); HTTP hatası → ok=false (down). {"status","error"} döner.
     *  {@code scheduled}: zamanlanmış tur (klasik ya da dağıtık iş) — içerik değişimi temeli yoksa OTOMATİK alınır (§7.2). */
    private Map<String, Object> recheckKeyword(KeywordMonitor m, boolean scheduled) {
        // Beklentili kontrol (2026-10-04): koşul sağlanmazsa neden + ipuçları + alıntı da üretilir (ek istek YOK).
        var capture = scheduled && Boolean.TRUE.equals(m.getChangeDetect())
                ? new com.sitemonitor.service.keyword.KeywordCheckSpec.ChangeCapture() : null;
        Map<String, Object> r = keywordCheckerService.check(keywordSpec(m, true).toBuilder().changeCapture(capture).build());
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok
        if (capture != null) takeAutoBaseline(m, r, capture);   // §7.2 / §13: işçi bırakmadıysa (satırla aynı kapı)
        boolean ok = keywordOk(m, r);
        KeywordResult written = null;
        try {
            // Satır eşlemesi elle "Şimdi kontrol et" ile ORTAK (teşhis alanları iki yolda da aynı yazılsın).
            KeywordResult res = com.sitemonitor.service.keyword.KeywordResultMapper.build(m, r, ok, ISO.format(Instant.now()));
            res.setRecheck(CheckRunContext.recheckFlag());   // H paketi: teyit / kurtarma satırı erişilebilirliğe girmez
            res.setInMaintenance(maintenanceMark(m.getUrl()));   // R1: planlı bakım işareti
            KeywordResult saved = keywordResultRepo.save(res);
            written = saved != null ? saved : res;
        } catch (Exception e) {
            log.warn("Keyword kaydı yazılamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
        r.put("ok", ok);   // aktivite özeti için sağlıklı-mı bayrağı (found + adet koşulu)
        activityLog.recordCheck(ActivityLogService.KEYWORD, m.getId(), m.getName(),
                m.getUrl(), m.getTeamId(), false, "scheduler", r, ActivityLogService.refs(written));
        r.put("keyword_spec", keywordSpecHash(m));   // B13: dağıtık uygulayıcı güncel tanımla karşılaştırır
        return keywordOutcome(m, r);
    }

    /**
     * Zamanlanmış kontrolde temel yoksa (ya da başka ayarla alınmışsa) otomatik temel (iki pod → tek satır; eskimiş ayar özetli
     * satır yenilenir — kw son inceleme O-4). YALNIZ sağlıklı kontrolden ({@code ok == true}, kw son inceleme O-3): hata / bakım
     * sayfası, koşulu sağlamayan sayfa temel olmaz. Hata turu bozmaz.
     */
    void takeAutoBaseline(KeywordMonitor m, Map<String, Object> r,
                          com.sitemonitor.service.keyword.KeywordCheckSpec.ChangeCapture capture) {
        if (keywordBaselines == null || capture.snapshot() == null || !Boolean.TRUE.equals(r.get("baseline_missing"))) return;
        if (!Boolean.TRUE.equals(r.get("ok")) || r.get("error") != null) return;
        try {
            if (keywordBaselines.takeAuto(m.getId(), capture.snapshot(), capture.bytes(), capture.specHash())) {
                log.info("Anahtar kelime içerik temeli otomatik alındı: {} (#{})", SecretMask.logUrl(m.getUrl()), m.getId());
            }
        } catch (Exception e) {
            log.warn("Anahtar kelime içerik temeli alınamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    /** Güncel izlemenin kontrol tanımı özeti — özel başlıklar çözülerek ({@link #keywordSpecHash(KeywordMonitor, String)}). */
    String keywordSpecHash(KeywordMonitor m) {
        return keywordSpecHash(m, keywordHeaderSecrets == null ? null : keywordHeaderSecrets.effectiveHeaders(m));
    }

    /**
     * Kontrol tanımı özeti (B13, §13) — kural / istek / boyut / değişim ayarlarının ilk 16 onaltılığı. Dağıtık işçinin sonucu
     * GÜNCEL izlemenin özetiyle uyuşmazsa uygulayıcı düşürür (hedef parmak izi {@code url|keyword} DEĞİŞMEZ).
     *
     * <p>Hata avı 2026-11-06 H4#7: istek parmak izinin TAMAMI ({@code KeywordRequestRules.requestFingerprint} — içerik temeliyle
     * aynı yardımcı: URL, gövde, kullanıcı adı, özel başlıklar, User-Agent, yönlendirme, beklenen son URL) + şifreli parolanın
     * özeti (yeniden kayıtta değişir; parola metne hiç girmez) + etkin zaman aşımı + vekil kipi de girer. Eskiden yalnız yöntem /
     * durum kuralı / takip giriyordu: parola düzeltilmeden önce gönderilmiş işin 401'i yeni tanımın sonucu gibi uygulanıyordu.
     */
    static String keywordSpecHash(KeywordMonitor m, String headersPlain) {
        StringBuilder b = new StringBuilder();
        if (m.getRulesJson() != null && !m.getRulesJson().isBlank()) b.append("R:").append(m.getRulesJson());
        else b.append("L:").append(m.getMatchOperator()).append('|').append(m.getMatchCount()).append('|')
                .append(Boolean.TRUE.equals(m.getCaseSensitive()));
        b.append('|').append(com.sitemonitor.service.keyword.rules.KeywordRules.effectiveLogic(m.getRuleLogic()))
                .append('|').append(com.sitemonitor.service.keyword.KeywordText.scope(m.getMatchScope()))
                .append('|').append(Boolean.TRUE.equals(m.getNormalizeWs()))
                .append('|').append(com.sitemonitor.service.keyword.KeywordRequestRules.method(m.getMethod()))
                .append('|').append(m.getExpectedStatus()).append('|').append(m.getExpectedFinalUrl())
                .append('|').append(!Boolean.FALSE.equals(m.getFollowRedirects()))
                .append('|').append(m.getMinBytes()).append('|').append(m.getMaxBytes())
                .append('|').append(Boolean.TRUE.equals(m.getChangeDetect())).append('|').append(m.getChangeMask())
                .append('|').append(m.getChangeSelector())
                .append("|q:").append(com.sitemonitor.service.keyword.KeywordRequestRules.requestFingerprint(m, headersPlain))
                // ŞİFRELİ parola (düz parola özete hiç girmez); bütün dizge aşağıda SHA-256'dan geçer
                .append("|p:").append(m.getBasicAuthPassEnc() == null ? "" : m.getBasicAuthPassEnc())
                .append("|t:").append(com.sitemonitor.service.keyword.KeywordRequestRules.effectiveTimeoutMs(m.getTimeoutMs()))
                .append("|x:").append(ProxyPolicyService.normalizeMode(m.getUseProxy()));
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(b.toString().hashCode());
        }
    }

    // ── HTTP / Website monitor sweep (serbest-form; envanter filtresi YOK) ────────
    @Scheduled(fixedDelayString = HTTP_SWEEP_TICK, initialDelayString = "75000")
    public void runHttpChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.http.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!tryAcquireSchedulerLock("http-sweep", sweepLockTtlMinutes)) {
            logSkip("HTTP sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runHttpChecksLocked();
        } finally {
            releaseSchedulerLock("http-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek HTTP uptime sweep gövdesi (bkz. runHttpChecks). */
    private void runHttpChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.HTTP)) { runHttpDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.HTTP)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<HttpMonitor> monitors = httpMonitorRepo.findByActiveTrue();
        // Öksüz HTTP alarmı temizliği: url rename/silme sonrası recovery'nin kapatamadığı açık alarm (keyword/ping ile paritede).
        if (orphanCleanupDue("http")) cleanupOrphanHttpAlerts();   // R3-3 B: ayrıştırıldı
        if (monitors.isEmpty()) return;
        int checked = 0;
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        // HTTP_SLOW (2026-10-01, onaylı öneri 9): YALNIZ yavaşlık alarmını AÇIKÇA açmış izlemeler kalem üretir. Kimse
        // açmamışsa liste boş kalır ve handleSweepResults hiç çağrılmaz — bugünkü sweep'in birebir aynısı (ek sorgu yok).
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        // Faz 1: gating sweep thread'inde; ağ kontrolü certCheckExecutor'da paralel başlar (F1).
        List<Map.Entry<HttpMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (HttpMonitor m : monitors) {
            if (!classicCheckDue("http", m.getId(), m.getIntervalSeconds())) continue;   // aralığı dolmadı → bu sweep'te atla (R3-3 FX)
            started.add(Map.entry(m, startNetworkCheck(() -> recheckHttp(m))));
        }
        // Faz 2: sonuçlar sweep thread'inde SIRALI işlenir.
        for (var entry : started) {
            HttpMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                sweep.add(httpSweepItem(m, r));
                baselineHttpScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider)
                MonitoringOutageService.SweepItem slow = httpSlowSweepItem(m, r);
                if (slow != null) slowSweep.add(slow);
                checked++;
            } catch (Exception e) {
                log.warn("HTTP check failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        feedHttpSweep(sweep, slowSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("HTTP checks complete: {} monitors", checked);
    }

    // ── R3-3 B http (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ──────────────────────────────────────

    /** Öksüz HTTP alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanHttpAlerts() {
        try {
            java.util.Set<String> existingUrls = new java.util.HashSet<>(httpMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedHttpAlerts(existingUrls);
        } catch (Exception e) {
            log.warn("Öksüz HTTP alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** HTTP alarm pipeline'ı (HTTP_DOWN; HTTP_SLOW yalnız kalem varsa — klasik kural) — hatası taramayı kırmasın. */
    private void feedHttpSweep(List<MonitoringOutageService.SweepItem> sweep,
                               List<MonitoringOutageService.SweepItem> slowSweep) {
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_HTTP_DOWN, sweep);
        } catch (Exception e) {
            log.warn("HTTP outage processing failed: {}", e.getMessage(), e);
        }
        if (!slowSweep.isEmpty()) {
            try {
                monitoringOutageService.handleSweepResults(EscalationService.TYPE_HTTP_SLOW, slowSweep);
            } catch (Exception e) {
                log.warn("HTTP slow outage processing failed: {}", e.getMessage());
            }
        }
    }

    /** Dağıtık kipte HTTP taramasının LİDER görevi: öksüz alarm temizliği (5 dk'da bir). */
    private void runHttpDuties() {
        if (orphanCleanupDue("http")) cleanupOrphanHttpAlerts();
    }
    // ── /R3-3 B http ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Tek DNS monitörü için BİRİNCİL (çözümleme hatası) değerlendirme öğesi — sweep VE manuel
     *  çalıştırma bunu PAYLAŞIR. */
    private MonitoringOutageService.SweepItem dnsFailureSweepItem(DnsMonitor m, Map<String, Object> r,
                                                                  boolean success) {
        Map<String, Object> failCtx = new LinkedHashMap<>();
        failCtx.put("record_type", m.getRecordType());
        failCtx.put("monitor_id", m.getId());   // e-posta CTA deep-link (?tab=dns&monitor=<id>)
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) failCtx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) failCtx.put("standalone", true);   // standalone → alarm takıma
        if (m.getNotificationGroupId() != null) failCtx.put("notification_group_id", m.getNotificationGroupId());
        if (!success) putFailureClass(failCtx, r);   // İ1 madde 6
        // Y-A3-2 (2026-09-29): chanCtx(ctx, izleme) — kanal bayrakları + SEÇİLİ alarm seviyesi (diğer DNS alarmlarıyla parite;
        // 3-argümanlı sürüm alert_level damgalamıyor, DNS_FAILURE hep WARNING açılıyordu).
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_DNS_FAILURE, m.getDomain(), m.getRecordType(),
                success, (String) r.get("error"),
                chanCtx(confirmCtx(failCtx, m.getConfirmAttempts(), m.getConfirmIntervalSeconds(),
                        m.getRecoveryChecks(), m.getRecoveryIntervalSeconds()), m),
                () -> recheckDns(m));
    }

    // ── Ham kontrol sonucu → sweep şekli ───────────────────────────────────────────────────
    //
    // Manuel "Çalıştır" ucu kontrolü ZATEN koşup satırı kaydediyor. evaluate*Now eskiden
    // recheck*'i çağırıyordu; o da kendi kontrolünü koşup KENDİ satırını yazıyordu → tek tıkla
    // hedefe iki istek, geçmişe iki satır ve uptime yüzdesinin manuel kontrolü ÇİFT sayması.
    // Şekillendirme buraya alındı: recheck* de, manuel yol da aynı saf fonksiyonu kullanır.

    /** HTTP ham sonucu → {"status","error","http_status","response_ms"[,"config_error"]}. */
    static Map<String, Object> httpOutcome(Map<String, Object> r) {
        boolean ok = Boolean.TRUE.equals(r.get("ok"));
        // Yapılandırma hatası (URL'de host yok) kesinti DEĞİL → "up": alarm/teyit zinciri başlamaz,
        // askıda alarm varsa SESSİZCE kapanır (D-A3-6: bayrak kaleme taşınır; MonitoringOutageService.closeAlarm
        // normal "ÇÖZÜLDÜ" yolunu değil sessiz kapanışı seçer — hedef doğrulanmadı). Kontrol kaydı + hata yine yazıldı.
        boolean cfgError = Boolean.TRUE.equals(r.get("config_error"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", (ok || cfgError) ? "up" : "down");
        out.put("error", cfgError ? null : r.get("error"));
        out.put("http_status", r.get("http_status"));
        out.put("response_ms", r.get("response_ms"));
        if (cfgError) out.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);
        // JSON doğrulaması düştü (2026-10-01): yalnız bayrak taşınır — ileti "istek başarısız" yerine nedeni söylesin.
        if (Boolean.TRUE.equals(r.get("json_assertion_failed"))) out.put("json_assertion_failed", true);
        // İ1 madde 6: HTTP tablosunda neden kolonu yok — aktivite satırının kuralı (error_detail.kind, sonra hata metni)
        if (!ok && !cfgError) {
            String reason = ActivityLogService.httpReason(false, r.get("error") instanceof String e ? e : null,
                    r.get("http_status") instanceof Number n ? n.intValue() : null,
                    r.get("error_detail") instanceof String d ? d : null);
            if (reason != null) out.put(CheckFailure.KEY_REASON, reason);
        }
        return out;
    }

    /** Port ham sonucu → {"status","error","response_ms"}. */
    static Map<String, Object> portOutcome(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", Boolean.TRUE.equals(r.getOrDefault("open", false)) ? "up" : "down");
        out.put("error", r.get("error"));
        out.put("response_ms", r.get("response_ms"));
        copyFailureClass(r, out);   // İ1 madde 6: yalnız ham sonuç taşıyorsa (yoksa çıktı birebir eskisi)
        return out;
    }

    /** Ping ham sonucu → {"status","error","rtt_ms","packet_loss","na"}. D-A3-5: ICMP ölçülemedi ({@code na}) → "skipped"
     *  (ne alarm ne kapanış — eskiden "up" sayılıp ortam ICMP yetkisini kaybedince açık tüm PING_DOWN alarmlarını
     *  "✅ ÇÖZÜLDÜ" diye kapatıyordu; D-7 sınıfı "ölçülemedi ≠ sağlıklı"). */
    static Map<String, Object> pingOutcome(Map<String, Object> r) {
        boolean up = Boolean.TRUE.equals(r.getOrDefault("up", false));
        boolean na = Boolean.TRUE.equals(r.get("na"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", up ? "up" : na ? "skipped" : "down");
        out.put("error", r.get("error"));
        out.put("rtt_ms", r.get("rtt_ms"));
        out.put("packet_loss", r.get("packet_loss"));
        out.put("na", na);
        copyFailureClass(r, out);   // İ1 madde 6
        return out;
    }

    /**
     * Keyword ham sonucu → sweep şekli (dağıtık iş sonucu da budur). Karar: ham sonuçta {@code ok} varsa O (kw sözleşmesi §10.6 —
     * durum / son URL kuralı dâhil kontrolün kararı); YOKSA (eski 20.181 pod'dan gelen ham sonuç, takipçi elle sonucu) bugünkü
     * hesap: istisna yok ∧ adet koşulu. E1 (§8.1): neden / ayrıntı / ipuçları / alıntı / son URL ve {@code status_accepted}
     * taşınır (alarm postası + yavaşlık kararı).
     */
    static Map<String, Object> keywordOutcome(KeywordMonitor m, Map<String, Object> r) {
        boolean found = Boolean.TRUE.equals(r.getOrDefault("found", false));
        int count = r.get("count") instanceof Number cn ? cn.intValue() : (found ? 1 : 0);
        boolean ok = keywordOk(m, r);
        boolean cfgError = Boolean.TRUE.equals(r.get("config_error"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", (ok || cfgError) ? "up" : "down");
        out.put("error", cfgError ? null : r.get("error"));
        out.put("http_status", r.get("http_status"));
        out.put("response_ms", r.get("response_ms"));
        out.put("snippet", r.get("snippet"));
        out.put("occurrences", count);
        if (cfgError) out.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);   // D-A3-6: sessiz kapanış
        // kw sözleşmesi §8.1 / §5.2 (2026-11-05) — yalnız varsa (eski ham sonuçta anahtar yok → çıktı bugünküyle aynı)
        for (String k : KEYWORD_OUTCOME_EXTRA_KEYS) {
            Object v = r.get(k);
            if (v != null) out.put(k, v);
        }
        return out;
    }

    /** Ham sonuçtan sweep şekline TAŞINAN ek anahtarlar (kw sözleşmesi §8.1 E1 + §5.2) — sırası sabit (JSON gidiş-dönüş). */
    static final java.util.List<String> KEYWORD_OUTCOME_EXTRA_KEYS = java.util.List.of(
            "failure_reason", "failure_detail", "hints", "excerpt", "final_url", "status_accepted",
            // kw-be2 Aşama 2 (§10.6): seviye, kural özeti, içerik değişimi, tanım özeti
            "level", "rules_summary", "content_changed", "change_summary", "baseline_taken_at", "baseline_source", "keyword_spec");

    /** Kontrol kararı: ham sonuçta {@code ok} varsa o; yoksa (eski pod / eski ham sonuç) bugünkü hesap (kw sözleşmesi §10.6). */
    public static boolean keywordOk(KeywordMonitor m, Map<String, Object> r) {
        if (r.get("ok") instanceof Boolean b) return b && r.get("error") == null;
        boolean found = Boolean.TRUE.equals(r.getOrDefault("found", false));
        int count = r.get("count") instanceof Number cn ? cn.intValue() : (found ? 1 : 0);
        int threshold = m.getMatchCount() != null ? m.getMatchCount() : 1;
        return r.get("error") == null && KeywordCheckerService.evaluate(count, m.getMatchOperator(), threshold);
    }

    /** İzlemenin kontrol tanımı — zamanlanmış tur, teyit / kurtarma ve yavaşlık yeniden ölçümü AYNI tanımı kurar. */
    private com.sitemonitor.service.keyword.KeywordCheckSpec keywordSpec(KeywordMonitor m) {
        return keywordSpec(m, false);
    }

    /**
     * İzlemenin kontrol tanımı — canlı ölçüm uçları (yeni temel, eşleşme bağlamları) zamanlanmış turla AYNI tanımı kurar (sırlar,
     * vekil kararı). {@code withBaseline}: değişim açıksa temel yüklenir; {@code false} → değişim ölçülmez (çağıran açabilir).
     */
    public com.sitemonitor.service.keyword.KeywordCheckSpec keywordCheckSpec(KeywordMonitor m, boolean withBaseline) {
        return keywordSpec(m, withBaseline);
    }

    /** {@code withBaseline}: içerik değişimi açıksa karşılaştırma temeli yüklenir (bir PK okuması; okunamazsa temel yok sayılır). */
    private com.sitemonitor.service.keyword.KeywordCheckSpec keywordSpec(KeywordMonitor m, boolean withBaseline) {
        String headers = keywordHeaderSecrets == null ? null : keywordHeaderSecrets.effectiveHeaders(m);
        String pass = keywordHeaderSecrets == null ? null : keywordHeaderSecrets.basicAuthPass(m);
        var b = com.sitemonitor.service.keyword.KeywordCheckSpec.forMonitor(m, headers, pass,
                viaProxyFor(m.getUrl(), m.getUseProxy()));
        if (!withBaseline) b.changeDetect(false);   // temelsiz ölçüm (yavaşlık yeniden ölçümü): değişim parmak izi boşuna hesaplanmasın
        else if (Boolean.TRUE.equals(m.getChangeDetect()) && keywordBaselines != null && m.getId() != null) {
            try {
                b.baseline(keywordBaselines.view(m.getId()));
            } catch (Exception e) {
                log.debug("Keyword içerik temeli okunamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        return b.build();
    }

    /**
     * Manuel "Çalıştır" — DNS'in BİRİNCİL alarmını (çözümleme hatası) {@code manual=true} ile değerlendirir: elle
     * kontrol alarm AÇMAZ, yalnız düzelen çözümlemenin açık alarmı kapanabilir (2026-09-29).
     *
     * <p>Yavaş/beklenmeyen-değer/tutarsızlık alarmları KAPSAM DIŞI: her birinin kendi özel teyit
     * ayarı var (ör. yavaş için 3×60 sn) ve manuel yola taşınmaları ayrı bir ürün kararıdır;
     * onlar zamanlanmış turlarında değerlendirilmeye devam eder.
     */
    @Async("certCheckExecutor")
    public void evaluateDnsNow(DnsMonitor m, Map<String, Object> rawCheckResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DNS,
                m == null ? null : m.getId(), rawCheckResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            // HAM sonuc kullanilir: recheckDns {"status","error"} donduruyor ve "success" anahtari
            // YOK — bu yuzden success DAIMA false oluyordu, yani manuel DNS calistirmasi cozumleme
            // basarili olsa bile hata teyit zinciri baslatiyordu. Zamanlayici da (runDnsChecksLocked)
            // ham sonucun "success" anahtarina bakiyor; iki yol artik AYNI ifadeyi kullaniyor.
            Map<String, Object> r = rawCheckResult;
            boolean success = Boolean.TRUE.equals(r.get("success"));
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_DNS_FAILURE, List.of(dnsFailureSweepItem(m, r, success)), true);
        } catch (Exception e) {
            log.warn("Manuel DNS değerlendirmesi başarısız {}: {}", m.getDomain(), e.getMessage());
        }
    }

    /** Tek keyword monitörü için değerlendirme öğesi — sweep VE manuel çalıştırma bunu PAYLAŞIR. */
    private MonitoringOutageService.SweepItem keywordSweepItem(KeywordMonitor m, Map<String, Object> r) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("keyword", m.getKeyword());
        ctx.put("condition", m.getAlertCondition());
        ctx.put("operator", m.getMatchOperator());
        ctx.put("match_count", m.getMatchCount());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (r.get("http_status") != null) ctx.put("http_status", r.get("http_status"));
        if (r.get("response_ms") != null) ctx.put("response_ms", r.get("response_ms"));
        if (r.get("snippet") != null)     ctx.put("snippet", r.get("snippet"));
        if (r.get("occurrences") != null) ctx.put("occurrences", r.get("occurrences"));
        // E1 (kw sözleşmesi §8.1): alarm postası "neden + ipuçları + sayfadan alıntı + son URL" — yalnız varsa
        for (String k : new String[] { "failure_reason", "failure_detail", "hints", "excerpt", "final_url" }) {
            if (r.get(k) != null) ctx.put(k, r.get(k));
        }
        // kw-be2 Aşama 2 (§6.4): kural özeti (posta "Kural özeti" satırı) + seviye kuralın KENDİ eşiğinden geldiyse (izleme
        // seviyesine eşitse yazılmaz — chanCtx zaten aynısını koyar; eski izlemenin bağlamı bugünküyle aynı)
        if (r.get("rules_summary") != null) ctx.put("rules_summary", r.get("rules_summary"));
        if (r.get("level") instanceof String lvl
                && !lvl.equals(com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()))) {
            ctx.put("alert_level", lvl);
        }
        if (Boolean.TRUE.equals(r.get(MonitoringOutageService.CTX_CONFIG_ERROR))) ctx.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);   // D-A3-6
        String kw = m.getKeyword() != null ? m.getKeyword() : "";
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_KEYWORD, m.getUrl(),
                kw.length() > 40 ? kw.substring(0, 40) : kw,
                "up".equals(r.get("status")), (String) r.get("error"),
                chanCtx(ctx, m), () -> recheckKeyword(m));
    }

    /** Manuel "Çalıştır" — bkz. evaluatePageNow. */
    @Async("certCheckExecutor")
    public void evaluateKeywordNow(KeywordMonitor m, Map<String, Object> rawCheckResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_KEYWORD,
                m == null ? null : m.getId(), rawCheckResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            Map<String, Object> r = keywordOutcome(m, rawCheckResult);
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_KEYWORD, List.of(keywordSweepItem(m, r)), true);
            // kw-be2 Aşama 2: içerik temele döndüyse açık değişim alarmı uzlaştırılır (elle kontrol alarm AÇMAZ)
            MonitoringOutageService.SweepItem change = keywordChangeSweepItem(m, r);
            if (change != null) {
                monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD_CHANGED, List.of(change), true);
            }
        } catch (Exception e) {
            log.warn("Manuel keyword değerlendirmesi başarısız {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    /**
     * Manuel "Çalıştır" — zamanlayıcıyla AYNI kalem kurucusu. Bu dört türde tek-monitör
     * sweep kurucusu ZATEN vardı; ctx kopyalanmaz, olduğu gibi yeniden kullanılır — aksi halde
     * bir anahtar eksik kalıp alarm sessizce yanlış takıma giderdi.
     *
     * <p>{@code manual=true} (2026-09-29): elle kontrol ALARM AÇMAZ — yalnız kapanış uzlaştırması
     * (bkz. {@code MonitoringOutageService.handleSweepResults}).
     */
    @Async("certCheckExecutor")
    public void evaluatePageNow(com.sitemonitor.model.PageMonitor m, Map<String, Object> checkResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PAGE,
                m == null ? null : m.getId(), checkResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            List<MonitoringOutageService.SweepItem> down = new ArrayList<>(), integrity = new ArrayList<>();
            addPageSweepItems(m, checkResult, down, integrity, false);   // elle: hedefli kurtarma ölçümü throttle'a tabi değil
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_DOWN, down, true);
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_INTEGRITY, integrity, true);
        } catch (Exception e) {
            log.warn("Manuel sayfa değerlendirmesi başarısız {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    /** Manuel "Çalıştır" — bkz. evaluatePageNow. */
    @Async("certCheckExecutor")
    public void evaluatePageSpeedNow(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> checkResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PAGESPEED,
                m == null ? null : m.getId(), checkResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            List<MonitoringOutageService.SweepItem> down = new ArrayList<>(), slow = new ArrayList<>();
            addPageSpeedSweepItems(m, baselinePageSpeedManual(m, checkResult), down, slow);   // taban: bant kararı (#1)
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGESPEED_DOWN, down, true);
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGESPEED_SLOW, slow, true);
        } catch (Exception e) {
            log.warn("Manuel sayfa-hızı değerlendirmesi başarısız {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    /** Manuel "Çalıştır" — bkz. evaluatePageNow. */
    @Async("certCheckExecutor")
    public void evaluateScriptedNow(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> checkResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_SCRIPTED,
                m == null ? null : m.getId(), checkResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            List<MonitoringOutageService.SweepItem> fail = new ArrayList<>(), slow = new ArrayList<>();
            addScriptedSweepItems(m, baselineScriptedManual(m, checkResult), fail, slow);   // taban: bant kararı (#1)
            // Elle kontrolün başlatabileceği kurtarma zincirinin yeniden koşumları ELLE k6 kotasından (D-10).
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_SCRIPTED_FAIL, onManualK6Quota(fail), true);
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_SCRIPTED_SLOW, onManualK6Quota(slow), true);
        } catch (Exception e) {
            log.warn("Manuel senaryo değerlendirmesi başarısız {}: {}", m.getName(), e.getMessage());
        }
    }

    /**
     * Kalemlerin yeniden kontrol tedarikçisini ELLE k6 kotasına sarar (2026-09-29, D-10): elle kontrolün başlattığı
     * kurtarma zinciri havuzun son iznini almaz, zamanlanmış koşumlar aç kalmaz. Kalemin kendisi aynen korunur.
     */
    private static List<MonitoringOutageService.SweepItem> onManualK6Quota(List<MonitoringOutageService.SweepItem> items) {
        List<MonitoringOutageService.SweepItem> out = new ArrayList<>(items.size());
        for (MonitoringOutageService.SweepItem it : items) {
            java.util.function.Supplier<Map<String, Object>> r = it.recheck();
            out.add(new MonitoringOutageService.SweepItem(it.alertType(), it.domain(), it.detail(), it.up(), it.error(),
                    it.ctxExtra(), r == null ? null : () -> ScriptedCheckerService.withManualQuota(r)));
        }
        return out;
    }

    /**
     * Tek port monitörü için değerlendirme öğesi — sweep döngüsü VE manuel "Çalıştır" bunu PAYLAŞIR.
     * Manuel yol kendi ctx'ini kursaydı bir anahtar (team_id / notification_group_id) eksik kalıp
     * alarmı SESSİZCE yanlış takıma gönderebilirdi.
     */
    private MonitoringOutageService.SweepItem portSweepItem(PortMonitor m, Map<String, Object> r) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("port", m.getPort());
        ctx.put("protocol", m.getProtocol() != null ? m.getProtocol() : "TCP");
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) ctx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) ctx.put("standalone", true);
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        putFailureClass(ctx, r);   // İ1 madde 6 — ayar kapalıyken bağlam birebir eskisi
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PORT_DOWN, m.getHost(),
                m.getPort() + "/" + m.getProtocol(),
                "up".equals(r.get("status")), (String) r.get("error"),
                chanCtx(ctx, m),
                () -> recheckPort(m));
    }

    /**
     * Manuel "Çalıştır" — zamanlayıcıyla AYNI kalem kurucusu; {@code manual=true} (2026-09-29): elle kontrol
     * ALARM AÇMAZ, yalnız sağlıklı sonuç açık alarmı kapanış uzlaştırmasından geçirir.
     */
    @Async("certCheckExecutor")
    public void evaluatePortNow(PortMonitor m, Map<String, Object> rawCheckResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PORT,
                m == null ? null : m.getId(), rawCheckResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            Map<String, Object> r = portOutcome(rawCheckResult);
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_PORT_DOWN, List.of(portSweepItem(m, r)), true);
        } catch (Exception e) {
            log.warn("Manuel port değerlendirmesi başarısız {}: {}", m.getHost(), e.getMessage());
        }
    }

    /** Tek ping monitörü için değerlendirme öğesi — sweep VE manuel çalıştırma bunu PAYLAŞIR. */
    /**
     * Ping yavaşlık hükmü — GÖRECELİ eşik: ölçüm, host'un kendi son N dakikalık ortalamasının
     * %X üstündeyse yavaş.
     *
     * <p><b>Neden sabit ms değil.</b> Port izlemesindeki {@code slowThresholdMs} sabittir; ping'de
     * aynısını yapmak işe yaramaz: aynı eşik yerel bir sunucuda (2 ms) her dalgalanmada öter,
     * denizaşırı bir host'ta (180 ms) hiç ötmez. Taban çizgisi host başına kendiliğinden oluşur.
     *
     * <p><b>Sessiz kalınan haller</b> — alarm YOK. D-7 (2026-09-29): özellik kapalıyken "up" (asılı alarmı kapatır);
     * aşağıdaki ÖLÇÜLEMEYEN hallerde "skipped" (ne alarm ne kapanış — eskiden "up" dönüp açık yavaşlık alarmını host
     * DOWN iken "ÇÖZÜLDÜ" diye kapatıyordu):
     * <ul>
     *   <li>özellik kapalı (opt-in) — "up",</li>
     *   <li>ölçüm yok — host DOWN ya da ICMP kapalı: erişilemezlik PING_DOWN'ın işi, aynı olayı
     *       iki alarmla anlatmak kullanıcıyı ikinci bildirimle cezalandırır,</li>
     *   <li>taban çizgisi yetersiz ({@code SLOW_BASELINE_MIN_SAMPLES} altında örnek): tek ölçümlük
     *       bir ortalamaya göre yüzde kıyaslaması gürültüyü alarma çevirir. Yeni kurulan izleme
     *       pencere dolana kadar sessiz kalır.</li>
     * </ul>
     *
     * <p>Teyit ve kurtarma sayıları/aralıkları AYRI DEĞİL: izlemenin kendi
     * {@code confirmAttempts}/{@code recoveryChecks} ayarları burada da geçerli (ctx'e aynı
     * anahtarlarla konur), böylece tek bir sıçrama alarm üretmez ve düzelme aynı kurala uyar.
     *
     * @param rttMs bu turun ölçümü ({@code null} → ölçüm yok, sessiz kal)
     * @param until taban çizgisi penceresinin ÜST sınırı (bu ölçümün damgası; {@code null} → şimdi)
     */
    Map<String, Object> pingSlowVerdict(PingMonitor m, Long rttMs, String until) {
        Map<String, Object> out = new LinkedHashMap<>();
        int pct = m.getSlowThresholdPercent() != null ? m.getSlowThresholdPercent() : 20;
        int win = m.getSlowBaselineWindowMinutes() != null ? m.getSlowBaselineWindowMinutes() : 10;
        out.put("threshold_percent", pct);
        out.put("baseline_window_minutes", win);
        if (rttMs != null) out.put("rtt_ms", rttMs);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) {
            out.put("status", "up");
            return out;
        }
        if (rttMs == null) {   // D-7: ölçüm yok (host DOWN / ICMP kapalı) → kanıt yok
            out.put("status", "skipped");
            return out;
        }
        Instant now = Instant.now();
        String since = ISO.format(now.minusSeconds(Math.max(1, win) * 60L));
        String end = (until != null && !until.isBlank()) ? until : ISO.format(now);
        Double avg = null;
        long samples = 0;
        try {
            List<Object[]> rows = pingCheckRepo.slowBaseline(m.getId(), since, end);
            if (!rows.isEmpty() && rows.get(0) != null) {
                Object[] row = rows.get(0);
                if (row.length > 0 && row[0] instanceof Number n) avg = n.doubleValue();
                if (row.length > 1 && row[1] instanceof Number n2) samples = n2.longValue();
            }
        } catch (Exception e) {
            // Taban çizgisi okunamadıysa SESSİZ kal: ölçemediğimiz bir şey için alarm üretmeyiz.
            log.warn("Ping taban çizgisi okunamadı ({}): {}", m.getHost(), e.getMessage());
            out.put("status", "skipped");   // D-7: kıyaslanamadı → kanıt yok
            return out;
        }
        out.put("baseline_samples", samples);
        if (avg == null || avg <= 0 || samples < SLOW_BASELINE_MIN_SAMPLES) {
            out.put("status", "skipped");   // D-7: taban çizgisi yetersiz → kanıt yok
            return out;
        }
        long limit = Math.round(avg * (1 + pct / 100.0));
        out.put("baseline_ms", Math.round(avg));
        out.put("limit_ms", limit);
        out.put("status", rttMs > limit ? "down" : "up");
        return out;
    }

    /** Yavaşlık değerlendirme öğesi — PING_DOWN öğesinin kardeşi. Teyit/kurtarma re-check'i taze
     *  ölçüm alır ve ping_checks'e YAZMAZ (port deseninin aynısı: teyit turu tabanı kaydırmasın).
     *  D-7 (2026-09-29): hüküm "skipped" (ölçülemedi) ise {@code null} — kalem ÜRETİLMEZ, çağıran atlar. */
    private MonitoringOutageService.SweepItem pingSlowSweepItem(PingMonitor m, Map<String, Object> r) {
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON)))
            return pingBaselineSlowItem(m, r);
        Long rtt = r.get("rtt_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = "up".equals(r.get("status")) && !Boolean.TRUE.equals(r.get("na"));
        Map<String, Object> v = pingSlowVerdict(m, measured ? rtt : null, (String) r.get("checked_at"));
        if ("skipped".equals(v.get("status"))) return null;
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("host", m.getHost());
        ctx.put("ip_version", m.getIpVersion());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        v.forEach((k, val) -> { if (!"status".equals(k)) ctx.put(k, val); });
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PING_SLOW, m.getHost(),
                rtt != null ? rtt + " ms" : "slow",
                !"down".equals(v.get("status")), null,
                chanCtx(ctx, m), () -> evalPingSlow(m));
    }

    /** Yavaşlık yeniden-ölçümü (PING_SLOW confirm/recovery re-check'i) — taze ping, PingCheck PERSIST ETMEZ. */
    private Map<String, Object> evalPingSlow(PingMonitor m) {
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "up");
            return out;
        }
        Map<String, Object> r = pingCheckerService.check(m.getHost(), m.getIpVersion(),
                m.getPacketCount() != null ? m.getPacketCount() : 4,
                m.getTimeoutMs() != null ? m.getTimeoutMs() : 5000);
        boolean up = Boolean.TRUE.equals(r.getOrDefault("up", false));
        Long rtt = r.get("rtt_ms") instanceof Number n ? n.longValue() : null;
        return pingSlowVerdict(m, up ? rtt : null, null);
    }

    /** Yavaşlık taban çizgisi için gereken en az örnek — altında SESSİZ kalınır (bkz. pingSlowVerdict). */
    static final int SLOW_BASELINE_MIN_SAMPLES = 3;

    private MonitoringOutageService.SweepItem pingSweepItem(PingMonitor m, Map<String, Object> r) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("host", m.getHost());
        ctx.put("ip_version", m.getIpVersion());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (r.get("rtt_ms") != null)      ctx.put("rtt_ms", r.get("rtt_ms"));
        if (r.get("packet_loss") != null) ctx.put("packet_loss", r.get("packet_loss"));
        if (Boolean.TRUE.equals(r.get("na"))) ctx.put("na", true);
        // D-A3-5: ICMP ölçülemedi (ortam izin vermiyor) → kalem ÜRETİLMEZ (null): ne açar ne kapatır ne sayacı sıfırlar.
        if ("skipped".equals(r.get("status"))) return null;
        putFailureClass(ctx, r);   // İ1 madde 6
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PING_DOWN, m.getHost(), "ICMP",
                "up".equals(r.get("status")), (String) r.get("error"),
                chanCtx(ctx, m), () -> recheckPing(m));
    }

    /** Manuel "Çalıştır" — bkz. evaluatePortNow. */
    @Async("certCheckExecutor")
    public void evaluatePingNow(PingMonitor m, Map<String, Object> rawCheckResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PING,
                m == null ? null : m.getId(), rawCheckResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            Map<String, Object> r = pingOutcome(rawCheckResult);
            MonitoringOutageService.SweepItem downItem = pingSweepItem(m, r);   // D-A3-5: ICMP ölçülemediyse null
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_PING_DOWN, downItem == null ? List.of() : List.of(downItem), true);
            // Manuel "Çalıştır" yavaşlığı da değerlendirir — yalnız KAPANIŞ için (2026-09-29: elle kontrol
            // alarm açmaz); hızlanan hedefin açık yavaşlık alarmı elle kontrolde de kapanabilir. Taban açıksa bant kararı
            // (örnek yazmadan) — sabit yolun sentetik "up"ı açık bant alarmını sahte kapatmasın (hata taraması 2026-11-13 #1).
            MonitoringOutageService.SweepItem slowItem = pingSlowSweepItem(m, baselinePingManual(m, r));   // D-7: ölçülemediyse null
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_PING_SLOW, slowItem == null ? List.of() : List.of(slowItem), true);
        } catch (Exception e) {
            log.warn("Manuel ping değerlendirmesi başarısız {}: {}", m.getHost(), e.getMessage());
        }
    }

    /**
     * Tek HTTP monitörü için değerlendirme öğesi — sweep döngüsü VE manuel "Çalıştır" bunu PAYLAŞIR.
     *
     * <p>Ayrı metot olması ZORUNLU: manuel yol kendi ctx'ini kursaydı bir anahtar (ör. team_id ya da
     * notification_group_id) eksik kalabilir ve alarm SESSİZCE yanlış takıma/gruba giderdi. Tek
     * kaynak olduğu sürece iki yol sapamaz.
     */
    private MonitoringOutageService.SweepItem httpSweepItem(HttpMonitor m, Map<String, Object> r) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (r.get("http_status") != null) ctx.put("http_status", r.get("http_status"));
        if (r.get("response_ms") != null) ctx.put("response_ms", r.get("response_ms"));
        if (Boolean.TRUE.equals(r.get(MonitoringOutageService.CTX_CONFIG_ERROR))) ctx.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);   // D-A3-6
        if (Boolean.TRUE.equals(r.get("json_assertion_failed"))) ctx.put("json_assertion_failed", true);   // 2026-10-01: ileti nedeni söylesin
        // İ3 §15: kural listesi tanımlıysa postada "API Kuralları" satırı (yoksa ctx birebir aynı)
        if (m.getRulesJson() != null && !m.getRulesJson().isBlank()) {
            var apiRules = com.sitemonitor.service.http.HttpApiRules.readStoredForEvaluation(m.getRulesJson());
            String sum = com.sitemonitor.service.http.HttpApiRules.summary(apiRules,
                    com.sitemonitor.service.http.HttpApiRules.effectiveLogic(m.getRuleLogic()));
            if (sum != null) ctx.put("api_rules", sum);
        }
        putFailureClass(ctx, r);   // İ1 madde 6
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_HTTP_DOWN, m.getUrl(),
                m.getMethod() != null ? m.getMethod() : "GET",
                "up".equals(r.get("status")), (String) r.get("error"),
                chanCtx(ctx, m), () -> recheckHttp(m));
    }

    /**
     * HTTP_SLOW kalemi (2026-10-01, onaylı öneri 9) — KEYWORD_SLOW deseninin ikizi, bir farkla: yavaşlık alarmı
     * KAPALI izleme HİÇ kalem üretmez ({@code null}). Böylece özelliği kullanmayan filoda sweep ve alarm hattı
     * bugünküyle birebir aynı kalır; özellik kapatılınca açık alarm güncelleme ucunda sessizce kapanır
     * ({@code MonitoringController.updateHttp}), izleme silinince/duraklayınca da aynı tip kümesiyle kapanır.
     *
     * <p>D-7: hata / süre yok = ÖLÇÜLEMEDİ, "sağlıklı" DEĞİL → kalem yok (açık yavaşlık alarmı hedef düşükken
     * "ÇÖZÜLDÜ" diye kapanmaz). JSON doğrulaması düşen yanıt da {@code error} taşıdığı için ölçülmüş sayılmaz.
     *
     * <p>{@code detail} eşik metnidir (ölçülen süre DEĞİL): teyit zinciri anahtarı ({@code tip:alan:detail}) her
     * sweep'te değişmesin — PAGESPEED_SLOW'da yaşanan çift-zincir kusuru burada baştan kapalı.
     */
    MonitoringOutageService.SweepItem httpSlowSweepItem(HttpMonitor m, Map<String, Object> r) {
        // Dinamik taban çizgisi AÇIKSA (sweep gövdesi baseline_* enjekte etti): öğrenen bant yolu; aksi hâlde sabit eşik.
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON)))
            return httpBaselineSlowItem(m, r);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) return null;
        Long respMs = r.get("response_ms") instanceof Number rn ? rn.longValue() : null;
        boolean measured = r.get("error") == null && respMs != null;
        if (!measured) return null;
        int slowTh = httpSlowThreshold(m);
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("monitor_name", m.getName());
        slowCtx.put("url", m.getUrl());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        slowCtx.put("threshold_ms", slowTh);
        slowCtx.put("response_ms", respMs);
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_HTTP_SLOW, m.getUrl(), "> " + slowTh + " ms",
                respMs <= slowTh, null,
                chanCtx(slowCtx, m), () -> evalHttpSlow(m));
    }

    private static int httpSlowThreshold(HttpMonitor m) {
        return m.getSlowThresholdMs() != null && m.getSlowThresholdMs() > 0
                ? m.getSlowThresholdMs() : com.sitemonitor.service.http.HttpRequestRules.DEFAULT_SLOW_MS;
    }

    /** Yavaş yanıt yeniden-ölçümü (HTTP_SLOW teyit/kurtarma re-check'i) — taze istek, HttpCheck PERSIST ETMEZ.
     *  {"status":"up"|"down"|"skipped","response_ms"?,"threshold_ms"} döner. Yavaşlık kapalı → up; hata / süre yok →
     *  "skipped" (D-7: ölçülemedi = kanıt yok). JSON doğrulaması bu ölçümde YAPILMAZ (gövde boşuna tamponlanmasın). */
    private Map<String, Object> evalHttpSlow(HttpMonitor m) {
        Map<String, Object> out = new LinkedHashMap<>();
        int th = httpSlowThreshold(m);
        out.put("threshold_ms", th);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) { out.put("status", "up"); return out; }
        Map<String, Object> r = runHttpCheck(m, httpRequestOptions(m).withoutJsonAssertion());
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        if (ms != null) out.put("response_ms", ms);
        if (r.get("error") != null || ms == null) {
            out.put("status", "skipped");
            return out;
        }
        out.put("status", ms > th ? "down" : "up");
        return out;
    }

    // ── Dinamik taban çizgisi (2026-11-12) — SLOW sinyalinin "sabit eşik | öğrenen bant" kipi ──────────────────────────

    /**
     * Taban çizgisi AÇIK bir izlemenin ZAMANLANMIŞ kontrolünde (lider): bant kararını {@code r}'ye {@code baseline_*} olarak
     * enjekte eder ve örneği (değer + ihlal) yazar. Kapalı / bean yok → {@code r} değişmez, builder sabit eşik yolunu kullanır.
     * Yapılandırma açılıştan beri HİÇ okunamadıysa (durum BİLİNMİYOR — hata taraması 2026-11-13 #10) yalnız {@code CTX_ON}
     * yazılır: builder kalem üretmez (ne açar ne kapatır), sabit yolun sentetik "up"ı açık bant alarmını sahte kapatmaz; örnek
     * yazılmaz. İki yerden çağrılır (klasik sweep + dağıtık apply) — tek kaynak, ikisi sapmaz.
     */
    private void applyBaselineScheduled(String type, Long monitorId, Long respMs, boolean measured, Map<String, Object> r) {
        if (baselineService == null || monitorId == null) return;
        com.sitemonitor.service.baseline.BaselineService.State st = baselineService.state(type, monitorId);
        if (st == com.sitemonitor.service.baseline.BaselineService.State.DISABLED) return;
        // Taban çizgisi AÇIK (ya da bilinmiyor) → SLOW builder öğrenen-bant dalını alır. Bu izlemede ölçülemediyse (hata /
        // süre yok) CTX_EVALUATED YAZILMAZ → builder kalem üretmez (D-7): sabit eşiğin "up" sentetiği, hedef ölçülemezken açık
        // bant alarmını SAHTE kapatmasın. Örnek de yalnız ÖLÇÜLEN değerde yazılır.
        r.put(com.sitemonitor.service.baseline.BaselineService.CTX_ON, true);
        if (st != com.sitemonitor.service.baseline.BaselineService.State.ENABLED || respMs == null || !measured) return;
        com.sitemonitor.service.baseline.BaselineMath.Verdict v =
                baselineService.evaluateScheduled(type, monitorId, respMs, System.currentTimeMillis(), null);
        if (v == null) { r.remove(com.sitemonitor.service.baseline.BaselineService.CTX_ON); return; }   // yarış: config kapandı → sabit eşik yolu
        putBaselineVerdict(r, respMs, v);
    }

    /** Bant kararını {@code r}'ye {@code baseline_*} anahtarlarıyla yazar (zamanlanmış + elle yol ortak). */
    private static void putBaselineVerdict(Map<String, Object> r, Long respMs, com.sitemonitor.service.baseline.BaselineMath.Verdict v) {
        r.put(com.sitemonitor.service.baseline.BaselineService.CTX_VALUE, respMs);
        r.put(com.sitemonitor.service.baseline.BaselineService.CTX_EVALUATED, v.evaluated());
        if (v.level() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_LEVEL, v.level());
        if (v.mean() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_MEAN, v.mean());
        if (v.low() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_LOW, v.low());
        if (v.high() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_HIGH, v.high());
        if (v.deviation() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_DEVIATION, v.deviation());
        if (v.note() != null) r.put(com.sitemonitor.service.baseline.BaselineService.CTX_NOTE, v.note());
    }

    /**
     * ELLE "Şimdi kontrol et" sonucunun taban çizgisi bağlamı (hata taraması 2026-11-13 #1). Elle yol (ve takipçiden gelen
     * kutusundan liderin değerlendirdiği elle sonuç — ikisi de {@code evaluate*Now}'dan geçer) eskiden {@code baseline_*}
     * enjekte etmiyordu: sabit eşik yolu (yavaşlık kapalıysa sentetik "up" / eşik altı = sağlıklı) kurtarma zincirini sabit
     * recheck'le başlatıp açık BANT alarmını hedef hâlâ yavaşken "ÇÖZÜLDÜ" diye kapatıyordu. Artık taban açıksa (ya da
     * bilinmiyorsa) {@code CTX_ON} konur ve karar {@code evaluateRecheck} ile ÖRNEK YAZMADAN verilir; değerlendirilemezse (taban
     * kuruluyor / ölçülemedi / bilinmiyor) builder kalem üretmez. Kapalıysa {@code r} AYNEN döner (bugünkü davranış). Çağıranın
     * haritası değiştirilmez (elle uç onu yanıtta da döndürebilir) — kopya döner.
     */
    private Map<String, Object> baselineManual(String type, Long monitorId, Long respMs, boolean measured, Map<String, Object> r) {
        if (baselineService == null || monitorId == null || r == null) return r;
        com.sitemonitor.service.baseline.BaselineService.State st = baselineService.state(type, monitorId);
        if (st == com.sitemonitor.service.baseline.BaselineService.State.DISABLED) return r;
        Map<String, Object> out = new LinkedHashMap<>(r);
        out.put(com.sitemonitor.service.baseline.BaselineService.CTX_ON, true);
        if (st != com.sitemonitor.service.baseline.BaselineService.State.ENABLED || respMs == null || !measured) return out;
        com.sitemonitor.service.baseline.BaselineMath.Verdict v =
                baselineService.evaluateRecheck(type, monitorId, respMs, System.currentTimeMillis(), null);
        if (v == null) return r;   // yarış: config kapandı → sabit eşik yolu (bugünkü)
        putBaselineVerdict(out, respMs, v);
        return out;
    }

    /** HTTP için taban çizgisi enjeksiyonu (klasik sweep + dağıtık apply ortak). */
    private void baselineHttpScheduled(HttpMonitor m, Map<String, Object> r) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.HTTP, m.getId(), respMs,
                r.get("error") == null && respMs != null, r);
    }

    /** HTTP elle sonucu — zamanlanmışla AYNI ölçüm kuralı, örnek yazmadan ({@link #baselineManual}). */
    private Map<String, Object> baselineHttpManual(HttpMonitor m, Map<String, Object> r) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        return baselineManual(com.sitemonitor.service.baseline.BaselineTypes.HTTP, m.getId(), respMs,
                r.get("error") == null && respMs != null, r);
    }

    /**
     * Taban-çizgisi SLOW kalemi — TÜM TÜRLER ORTAK. Türün KENDİ bağlamı ({@code slowCtx}: monitor_name / anahtar / id /
     * confirm / recovery / team / group) verilir; karar, {@code detail} ve recheck ortaktır. Taban HENÜZ KURULUYORSA
     * ({@code baseline_evaluated=false}) kalem YOK (D-7: karar yok = sağlıklı değil → açık alarm sahte kapanmaz).
     * Değerlendirildiyse yavaş = bant dışı (uyarı/kritik; kritik → {@code alert_level=CRITICAL}). {@code detail} KARARLI
     * ({@code SLOW_DETAIL}) — zincir anahtarı bant kaydıkça değişmesin.
     */
    private MonitoringOutageService.SweepItem baselineSlowItem(String alertType, String domainKey,
            com.sitemonitor.model.MonitorAlertPrefs prefs, Map<String, Object> slowCtx, Map<String, Object> r,
            java.util.function.Supplier<Map<String, Object>> recheck) {
        if (!Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_EVALUATED))) return null;
        String level = (String) r.get(com.sitemonitor.service.baseline.BaselineService.CTX_LEVEL);
        boolean slow = level != null && !com.sitemonitor.service.baseline.BaselineMath.LEVEL_NONE.equals(level);
        slowCtx.put("response_ms", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_VALUE));
        slowCtx.put("baseline", true);
        slowCtx.put("baseline_mean", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_MEAN));
        slowCtx.put("baseline_high", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_HIGH));
        slowCtx.put("baseline_low", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_LOW));
        slowCtx.put("baseline_level", level);
        slowCtx.put("baseline_deviation", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_DEVIATION));
        // Kritik katsayıyı aşan sapma alarmı KRİTİK seviyede açar / açık alarmı yükseltir (dbquery ANOMALY ilkesi; hata taraması
        // 2026-11-13 #6). Uyarı aşımında seviye yazılmaz → chanCtx izlemenin kendi seviyesini koyar (sabit yolla aynı).
        if (com.sitemonitor.service.baseline.BaselineMath.LEVEL_CRITICAL.equals(level))
            slowCtx.put("alert_level", com.sitemonitor.model.MonitorAlertPrefs.LEVEL_CRITICAL);
        return new MonitoringOutageService.SweepItem(alertType, domainKey,
                com.sitemonitor.service.baseline.BaselineService.SLOW_DETAIL, !slow, null, chanCtx(slowCtx, prefs), recheck);
    }

    /**
     * Taban-çizgisi SLOW teyit/kurtarma re-check'inin ORTAK çekirdeği: ÖLÇÜLEN değer + tür → status up/down/skipped; örnek
     * YAZMAZ ({@code evaluateRecheck}). Kapalı / taban kuruluyor / ölçülemedi → "skipped" (kanıt yok). Türe özel kısım yalnız
     * canlı ölçüm (çağıran yapar).
     */
    private Map<String, Object> baselineSlowRecheck(String type, Long id, Long respMs, boolean measured) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (respMs != null) out.put("response_ms", respMs);
        if (!measured) { out.put("status", "skipped"); return out; }
        com.sitemonitor.service.baseline.BaselineMath.Verdict v = baselineService == null ? null
                : baselineService.evaluateRecheck(type, id, respMs, System.currentTimeMillis(), null);
        if (v == null || !v.evaluated()) { out.put("status", "skipped"); return out; }
        out.put("status", com.sitemonitor.service.baseline.BaselineMath.LEVEL_NONE.equals(v.level()) ? "up" : "down");
        return out;
    }

    /** HTTP_SLOW öğrenen-bant kalemi — ortak builder'a türün bağlamını verir. */
    private MonitoringOutageService.SweepItem httpBaselineSlowItem(HttpMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("monitor_name", m.getName());
        slowCtx.put("url", m.getUrl());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_HTTP_SLOW, m.getUrl(), m, slowCtx, r, () -> evalHttpSlowBaseline(m));
    }

    /** HTTP_SLOW öğrenen-bant re-check'i: taze istek ölçer, ortak çekirdeğe verir. */
    private Map<String, Object> evalHttpSlowBaseline(HttpMonitor m) {
        Map<String, Object> r = runHttpCheck(m, httpRequestOptions(m).withoutJsonAssertion());
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.HTTP, m.getId(), ms, r.get("error") == null && ms != null);
    }

    /** Taban-çizgisi enjeksiyonu için ortak "ölçüldü mü": hata yok + süre var. */
    private boolean baselineMeasured(Map<String, Object> r, Long respMs) {
        return r.get("error") == null && respMs != null;
    }

    // ── KEYWORD ─────────────────────────────────────────────────────────────
    private void baselineKeywordScheduled(KeywordMonitor m, Map<String, Object> r) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        // B5: yalnız KABUL EDİLEN yanıt geçerli bir süre örneğidir (reddedilen durum kodu tabana girmesin).
        boolean measured = baselineMeasured(r, respMs) && !Boolean.FALSE.equals(r.get("status_accepted"));
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.KEYWORD, m.getId(), respMs, measured, r);
    }

    private MonitoringOutageService.SweepItem keywordBaselineSlowItem(KeywordMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("url", m.getUrl());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_KEYWORD_SLOW, m.getUrl(), m, slowCtx, r, () -> evalKeywordSlowBaseline(m));
    }

    private Map<String, Object> evalKeywordSlowBaseline(KeywordMonitor m) {
        Map<String, Object> r = keywordCheckerService.check(keywordSpec(m).toBuilder().diagnose(false).build());
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = baselineMeasured(r, ms) && !Boolean.FALSE.equals(r.get("status_accepted"));
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.KEYWORD, m.getId(), ms, measured);
    }

    // ── PORT ────────────────────────────────────────────────────────────────
    private void baselinePortScheduled(PortMonitor m, Map<String, Object> r) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        // D-7: port açık + hata yok + süre var = geçerli ölçüm; kapalı/hatalı port tabana girmesin.
        boolean measured = "up".equals(r.get("status")) && r.get("error") == null && respMs != null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.PORT, m.getId(), respMs, measured, r);
    }

    private MonitoringOutageService.SweepItem portBaselineSlowItem(PortMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("port", m.getPort());
        slowCtx.put("protocol", m.getProtocol() != null ? m.getProtocol() : "TCP");
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) slowCtx.put("team_id", m.getTeamId());
        if (Boolean.TRUE.equals(m.getStandalone())) slowCtx.put("standalone", true);
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_PORT_SLOW, m.getHost(), m, slowCtx, r, () -> evalPortSlowBaseline(m));
    }

    private Map<String, Object> evalPortSlowBaseline(PortMonitor m) {
        Map<String, Object> r = portCheckerService.check(m);
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = r.get("error") == null && Boolean.TRUE.equals(r.get("open")) && ms != null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.PORT, m.getId(), ms, measured);
    }

    // ── PING ────────────────────────────────────────────────────────────────
    private void baselinePingScheduled(PingMonitor m, Map<String, Object> r) {
        Long rtt = r.get("rtt_ms") instanceof Number n ? n.longValue() : null;
        // Ölçülen RTT = up + ICMP ölçülebildi (na değil) + değer var; na/down tabana girmesin.
        boolean measured = "up".equals(r.get("status")) && !Boolean.TRUE.equals(r.get("na")) && rtt != null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.PING, m.getId(), rtt, measured, r);
    }

    /** Ping elle sonucu — zamanlanmışla AYNI ölçüm kuralı, örnek yazmadan. */
    private Map<String, Object> baselinePingManual(PingMonitor m, Map<String, Object> r) {
        Long rtt = r.get("rtt_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = "up".equals(r.get("status")) && !Boolean.TRUE.equals(r.get("na")) && rtt != null;
        return baselineManual(com.sitemonitor.service.baseline.BaselineTypes.PING, m.getId(), rtt, measured, r);
    }

    private MonitoringOutageService.SweepItem pingBaselineSlowItem(PingMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("monitor_name", m.getName());
        slowCtx.put("host", m.getHost());
        slowCtx.put("ip_version", m.getIpVersion());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_PING_SLOW, m.getHost(), m, slowCtx, r, () -> evalPingSlowBaseline(m));
    }

    private Map<String, Object> evalPingSlowBaseline(PingMonitor m) {
        Map<String, Object> r = pingCheckerService.check(m.getHost(), m.getIpVersion(),
                m.getPacketCount() != null ? m.getPacketCount() : 4,
                m.getTimeoutMs() != null ? m.getTimeoutMs() : 5000);
        boolean up = Boolean.TRUE.equals(r.getOrDefault("up", false));
        Long rtt = r.get("rtt_ms") instanceof Number n ? n.longValue() : null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.PING, m.getId(), rtt, up && rtt != null);
    }

    // ── PAGESPEED ───────────────────────────────────────────────────────────
    private void baselinePageSpeedScheduled(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> r) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        // Yükleme süresi = yapılandırma hatası yok + ulaşıldı + değer var; alınamayan sayfa tabana girmesin.
        boolean measured = !Boolean.TRUE.equals(r.get("config_error")) && Boolean.TRUE.equals(r.get("reachable")) && respMs != null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, m.getId(), respMs, measured, r);
    }

    /** Sayfa hızı elle sonucu — zamanlanmışla AYNI ölçüm kuralı, örnek yazmadan. */
    private Map<String, Object> baselinePageSpeedManual(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> r) {
        if (m == null || r == null) return r;   // eski davranış: builder kendi hatasını verir
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = !Boolean.TRUE.equals(r.get("config_error")) && Boolean.TRUE.equals(r.get("reachable")) && respMs != null;
        return baselineManual(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, m.getId(), respMs, measured, r);
    }

    /** Bağlamı izlemeden kuran kısa biçim (birim testleri yansımayla çağırır). */
    private MonitoringOutageService.SweepItem pageSpeedBaselineSlowItem(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> r) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        return pageSpeedBaselineSlowItem(m, r, ctx);
    }

    /**
     * Sayfa Hızı'nın taban çizgisi SLOW kalemi (2026-11-14, madde 3) — ortak {@link #baselineSlowItem}'dan AYRI, çünkü bant
     * YALNIZ yükleme süresi eşiğinin yerini alır: diğer eşikler (TTFB, boyut, istek, tür bütçeleri, asgari boyut) aynı kalemde
     * alarm üretmeye devam eder.
     * <ul>
     *   <li>Bant değerlendirildi: yavaş = bant dışı VEYA başka eşik aşıldı.</li>
     *   <li>Bant HENÜZ kuruluyor / bilinmiyor: başka eşik aşıldıysa kalem "down" (sabit eşik kanıttır); aşılmadıysa kalem YOK
     *       (D-7: yükleme hakkında karar yok — açık bir bant alarmı "sağlıklı" sayılıp sahte kapanmasın). İstisna (inceleme
     *       B3): açık PAGESPEED_SLOW alarmı YÜKLEME dışı bir eşikle açılmışsa (kayıtlı sebebinde LOAD yok) ve sayfa ölçülüp o
     *       eşikler artık içindeyse kalem "up" — yalnız bu durumda tek indeksli okumayla; sebep okunamazsa bugünkü kural.</li>
     *   <li>Kanıtlı ihlal yokken yükleme dışı bir eşik KARARSIZSA (kısmi ölçüm, ölçülemeyen TTFB — inceleme B1) kalem YOK.</li>
     * </ul>
     * Bant alarmının ölçüleri ({@code baseline_*}) yalnız bant DIŞINDAYKEN bağlama yazılır — TTFB yüzünden açılan alarm
     * postası "dinamik tabanın dışında" demesin. Teyit anahtarı PAGESPEED_SLOW'da {@code detail}'siz (MonitoringOutageService).
     */
    private MonitoringOutageService.SweepItem pageSpeedBaselineSlowItem(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> r,
                                                                       Map<String, Object> baseCtx) {
        List<String> others = pageSpeedNonLoadBreaches(r);
        List<String> undecided = pageSpeedUndecided(r, true);
        boolean evaluated = Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_EVALUATED));
        if (!evaluated && others.isEmpty()) {
            // Bant karar veremiyor (kuruluyor / bilinmiyor). Açık alarm yükleme DIŞI bir eşikle açıldıysa ve sayfa ölçülüp o
            // eşikler artık içindeyse (kararsız eşik de yoksa) alarm kapanabilmeli (inceleme B3); aksi hâlde bugünkü kural.
            if (!Boolean.TRUE.equals(r.get("reachable")) || !undecided.isEmpty() || !openPageSpeedSlowWithoutLoad(m)) return null;
        }
        String level = evaluated ? (String) r.get(com.sitemonitor.service.baseline.BaselineService.CTX_LEVEL) : null;
        boolean bandSlow = level != null && !com.sitemonitor.service.baseline.BaselineMath.LEVEL_NONE.equals(level);
        boolean slow = bandSlow || !others.isEmpty();
        // Kanıtlı ihlal yok ama yükleme dışı bir eşik kararsız (kısmi ölçüm / TTFB ölçülemedi) → "eşik içinde" denemez (B1).
        if (!slow && !undecided.isEmpty()) return null;
        Map<String, Object> slowCtx = new LinkedHashMap<>(baseCtx);
        List<String> keys = new ArrayList<>();
        if (bandSlow) keys.add(com.sitemonitor.service.page.PageSpeedRules.BREACH_LOAD);
        keys.addAll(others);
        slowCtx.put("breached_metrics", keys);
        // Eşik tablosu (inceleme B6a/b): bant kipinde SABİT yükleme satırı hiçbir zaman sebep değildir — her durumda düşer;
        // bant değerlendirildiyse yerine yönüyle bant satırı gelir (yukarı: ≤ üst · aşağı: ≥ alt · iki yön: alt – üst).
        if (r.get(PS_THRESHOLDS) != null || evaluated) {
            Object value = r.get(com.sitemonitor.service.baseline.BaselineService.CTX_VALUE);
            String band = evaluated ? pageSpeedBandThreshold(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_LOW),
                    r.get(com.sitemonitor.service.baseline.BaselineService.CTX_HIGH), pageSpeedBandDirection(m)) : null;
            String table = pageSpeedBandTable((String) r.get(PS_THRESHOLDS), band, value, bandSlow);
            if (table != null) slowCtx.put(PS_THRESHOLDS, table);
        }
        if (bandSlow) {
            slowCtx.put("response_ms", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_VALUE));
            slowCtx.put("baseline", true);
            slowCtx.put("baseline_mean", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_MEAN));
            slowCtx.put("baseline_high", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_HIGH));
            slowCtx.put("baseline_low", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_LOW));
            slowCtx.put("baseline_level", level);
            slowCtx.put("baseline_deviation", r.get(com.sitemonitor.service.baseline.BaselineService.CTX_DEVIATION));
            // Kritik katsayıyı aşan sapma alarmı KRİTİK seviyede açar (ortak bant kuralıyla aynı).
            if (com.sitemonitor.service.baseline.BaselineMath.LEVEL_CRITICAL.equals(level))
                slowCtx.put("alert_level", com.sitemonitor.model.MonitorAlertPrefs.LEVEL_CRITICAL);
        }
        // Yalnız bant kararıysa ortak bant kalemiyle AYNI kararlı detay ("dinamik taban"); başka eşik de aştıysa okunur ihlal metni
        // (teyit anahtarı PAGESPEED_SLOW'da detail'siz — değişen metin zinciri bölmez).
        String detail = others.isEmpty() ? com.sitemonitor.service.baseline.BaselineService.SLOW_DETAIL
                : pageSpeedBreachText(r, keys, bandSlow) + " eşiği aştı";
        slowCtx.put("detail", detail);
        return new MonitoringOutageService.SweepItem(EscalationService.TYPE_PAGESPEED_SLOW, m.getUrl(), detail,
                !slow, slow ? detail : null, chanCtx(slowCtx, m), () -> evalPageSpeedSlowBaseline(m));
    }

    /**
     * Taban çizgisi SLOW teyit / kurtarma yeniden ölçümü (madde 3): yükleme dışı bir eşik aşıldıysa "down" (bant kararı
     * gerekmez); değilse bant kararı (örnek YAZMAZ). Ölçülemedi / bant kuruluyor → "skipped" (kanıt yok).
     */
    private Map<String, Object> evalPageSpeedSlowBaseline(com.sitemonitor.model.PageSpeedMonitor m) {
        Map<String, Object> p = recheckPageSpeed(m, false, true);
        Long ms = p.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = !Boolean.TRUE.equals(p.get("config_error")) && Boolean.TRUE.equals(p.get("reachable")) && ms != null;
        if (measured && !pageSpeedNonLoadBreaches(p).isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("response_ms", ms);
            out.put("status", "down");
            return out;
        }
        Map<String, Object> band = baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, m.getId(), ms, measured);
        String st = band == null ? null : String.valueOf(band.get("status"));
        boolean undecided = measured && !pageSpeedUndecided(p, true).isEmpty();
        // Bant "içinde" dese de kararsız bir eşik varken "up" denmez (inceleme B1) — kanıt yok.
        if ("up".equals(st) && undecided) return pageSpeedSkipped(ms);
        // Bant kuruluyor / bilinmiyor (atlandı): alarm yükleme DIŞI bir eşikle açıldıysa ve o eşikler artık içindeyse "up" (B3).
        if ("skipped".equals(st) && measured && !undecided && openPageSpeedSlowWithoutLoad(m)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("response_ms", ms);
            out.put("status", "up");
            return out;
        }
        return band;
    }

    private static Map<String, Object> pageSpeedSkipped(Long ms) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (ms != null) out.put("response_ms", ms);
        out.put("status", "skipped");
        return out;
    }

    /** JSON bağlam okuyucu (açık alarmın kayıtlı sebebi, inceleme B3). */
    private static final com.fasterxml.jackson.databind.ObjectMapper PAGESPEED_CTX_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Bu izlemenin AÇIK PAGESPEED_SLOW alarmı yükleme DIŞI bir eşikle mi açıldı? Tek indeksli okuma, yalnız bant karar
     * veremezken çağrılır (inceleme B3). Alarm yok, sebep boş / okunamıyor ya da depo yok → false (bugünkü "kalem yok" kuralı
     * korunur — kapatma ancak kanıtla).
     *
     * <p><b>Prod kapısı düzeltmesi B3 (2026-11-15):</b> sebep eskiden YALNIZ {@code breached_metrics} bağlam anahtarından
     * okunuyordu — ama alarm bağlamı {@code EscalationService.RESOLVED_CONTEXT_KEYS} beyaz listesiyle saklanır ve o anahtar
     * listede yok: alarm bağlamında HİÇ bulunmuyordu, metot her zaman false dönüyor, alarm bant yeniden karar verene dek (saatler
     * — mevsimsel tabanda haftalar) açık kalıyordu. Artık birincil kaynak zaten saklanan eşik tablosu ({@code ps_thresholds},
     * {@code ANAHTAR \t eşik \t ölçülen \t ihlal \t alt}) — düzeltmeden ÖNCE açılmış alarmlarda da vardır. Sebep = ihlal bayrağı 1 olan
     * satırlar; {@code LOAD} (sabit yükleme eşiği) ya da {@code BAND} (yükleme bandı) varsa alarm yükleme kaynaklıdır → false.
     * Büyüme anahtarları ({@code GROWSIZE / GROWREQ / SIZEBAND}, 2026-11-15) YÜKLEME DIŞI eşik sayılır: yükleme bandından
     * bağımsız karar verilir; kararsızken çağıran zaten "up" demez. Tablo yoksa eski {@code breached_metrics} okunur.
     */
    boolean openPageSpeedSlowWithoutLoad(com.sitemonitor.model.PageSpeedMonitor m) {
        if (pageSpeedAlertRepo == null || m == null || m.getUrl() == null) return false;
        try {
            java.util.Optional<com.sitemonitor.model.AlertEvent> open =
                    pageSpeedAlertRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_PAGESPEED_SLOW);
            if (open.isEmpty() || open.get().getContextJson() == null) return false;
            List<String> keys = pageSpeedAlarmCauses(PAGESPEED_CTX_JSON.readTree(open.get().getContextJson()));
            return keys != null && !keys.isEmpty()
                    && !keys.contains(com.sitemonitor.service.page.PageSpeedRules.BREACH_LOAD) && !keys.contains("BAND");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Açık Sayfa Hızı alarmının kayıtlı sebepleri (prod kapısı düzeltmesi B3): önce {@code ps_thresholds} tablosunun ihlal
     * bayraklı satırları, tablo yoksa {@code breached_metrics} (dizi ya da virgüllü metin). Hiçbiri yoksa null (bilinmiyor).
     * Sınırlı: tablo en çok 32 satır okunur.
     */
    static List<String> pageSpeedAlarmCauses(com.fasterxml.jackson.databind.JsonNode ctx) {
        if (ctx == null) return null;
        com.fasterxml.jackson.databind.JsonNode t = ctx.get(PS_THRESHOLDS);
        if (t != null && t.isTextual() && !t.asText().isBlank()) {
            List<String> keys = new ArrayList<>();
            String[] lines = t.asText().split("\n");
            for (int i = 0; i < lines.length && i < 32; i++) {
                String[] p = lines[i].split("\t", -1);
                if (p.length >= 4 && "1".equals(p[3].trim()) && !p[0].isBlank()) keys.add(p[0].trim());
            }
            return keys;
        }
        com.fasterxml.jackson.databind.JsonNode b = ctx.get("breached_metrics");
        if (b == null || b.isNull()) return null;
        List<String> keys = new ArrayList<>();
        if (b.isArray()) { for (com.fasterxml.jackson.databind.JsonNode k : b) keys.add(k.asText()); }
        else if (b.isTextual()) { for (String k : b.asText().split(",")) if (!k.isBlank()) keys.add(k.trim()); }
        return keys;
    }

    /** İzlemenin bant yönü (up | down | both) — bellekteki yapılandırma anlık görüntüsünden; bilinmiyorsa null. */
    private String pageSpeedBandDirection(com.sitemonitor.model.PageSpeedMonitor m) {
        if (baselineService == null || m == null || m.getId() == null) return null;
        try {
            com.sitemonitor.model.MonitorBaselineConfig c =
                    baselineService.config(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, m.getId());
            return c == null ? null : c.getDirection();
        } catch (Exception e) {
            return null;
        }
    }

    /** Bant satırının eşik alanı: {@code alt|üst|yön} (posta yönüne göre yazar); hiçbiri yoksa null. */
    static String pageSpeedBandThreshold(Object low, Object high, String direction) {
        String lo = low instanceof Number n ? String.valueOf(Math.round(n.doubleValue())) : "";
        String hi = high instanceof Number n ? String.valueOf(Math.round(n.doubleValue())) : "";
        if (lo.isEmpty() && hi.isEmpty()) return null;
        return lo + "|" + hi + "|" + (direction == null ? "" : direction.trim().toLowerCase(java.util.Locale.ROOT));
    }

    // ── SCRIPTED ────────────────────────────────────────────────────────────
    private void baselineScriptedScheduled(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> r) {
        Long durMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        // Yalnız PASS koşumunun süresi geçerli; düşen / atlanan (altyapı) koşum tabana girmesin.
        boolean measured = !Boolean.TRUE.equals(r.get("skipped")) && Boolean.TRUE.equals(r.get("up")) && durMs != null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED, m.getId(), durMs, measured, r);
    }

    /** Sentetik elle sonucu — zamanlanmışla AYNI ölçüm kuralı, örnek yazmadan. */
    private Map<String, Object> baselineScriptedManual(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> r) {
        if (m == null || r == null) return r;   // eski davranış: builder kendi hatasını verir
        Long durMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = !Boolean.TRUE.equals(r.get("skipped")) && Boolean.TRUE.equals(r.get("up")) && durMs != null;
        return baselineManual(com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED, m.getId(), durMs, measured, r);
    }

    private MonitoringOutageService.SweepItem scriptedBaselineSlowItem(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("name", m.getName());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) slowCtx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_SCRIPTED_SLOW, m.getName(), m, slowCtx, r, () -> evalScriptedSlowBaseline(m));
    }

    private Map<String, Object> evalScriptedSlowBaseline(com.sitemonitor.model.ScriptedMonitor m) {
        Map<String, Object> p = recheckScripted(m, false);
        Long ms = p.get("response_ms") instanceof Number n ? n.longValue() : null;
        boolean measured = !Boolean.TRUE.equals(p.get("skipped")) && Boolean.TRUE.equals(p.get("up")) && ms != null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED, m.getId(), ms, measured);
    }

    // ── DNS ─────────────────────────────────────────────────────────────────
    private void baselineDnsScheduled(DnsMonitor m, Map<String, Object> r, boolean success) {
        Long respMs = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        // Yalnız başarılı çözümün süresi geçerli; çözümlenemeyen sorgu tabana girmesin.
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.DNS, m.getId(), respMs, success && respMs != null, r);
    }

    private MonitoringOutageService.SweepItem dnsBaselineSlowItem(DnsMonitor m, Map<String, Object> r) {
        Map<String, Object> slowCtx = new LinkedHashMap<>();
        slowCtx.put("record_type", m.getRecordType());
        slowCtx.put("monitor_id", m.getId());
        slowCtx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        slowCtx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        slowCtx.put("monitor_recovery_checks", m.getRecoveryChecks());
        slowCtx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) slowCtx.put("team_id", m.getTeamId());
        if (Boolean.TRUE.equals(m.getStandalone())) slowCtx.put("standalone", true);
        if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
        return baselineSlowItem(EscalationService.TYPE_DNS_SLOW, m.getDomain(), m, slowCtx, r, () -> evalDnsSlowBaseline(m));
    }

    private Map<String, Object> evalDnsSlowBaseline(DnsMonitor m) {
        Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.DNS, m.getId(), ms,
                Boolean.TRUE.equals(r.get("success")) && ms != null);
    }

    /** İzlemenin gelişmiş istek seçenekleri; hiçbiri yoksa {@code HttpRequestOptions.NONE} (aynı örnek). */
    private com.sitemonitor.service.http.HttpRequestOptions httpRequestOptions(HttpMonitor m) {
        return com.sitemonitor.service.http.HttpRequestOptions.forMonitor(m,
                secretCipher == null ? null : secretCipher::decrypt);
    }

    /**
     * Tek HTTP kontrolü. Eklentisiz izlemede (NONE) denetleyicinin ESKİ 7 argümanlı girişi çağrılır — istek ve karar
     * 2026-10-01 öncesinin birebir aynısı; yalnız gelişmiş alan kullanan izleme yeni girişe gider.
     */
    private Map<String, Object> runHttpCheck(HttpMonitor m, com.sitemonitor.service.http.HttpRequestOptions opts) {
        int timeout = m.getTimeoutMs() != null ? m.getTimeoutMs() : 10000;
        boolean verify = Boolean.TRUE.equals(m.getVerifySsl());
        boolean follow = !Boolean.FALSE.equals(m.getFollowRedirects());
        boolean viaProxy = viaProxyFor(m.getUrl(), m.getUseProxy());
        return opts == com.sitemonitor.service.http.HttpRequestOptions.NONE
                ? httpCheckerService.check(m.getUrl(), m.getMethod(), m.getExpectedStatus(), timeout, verify, follow, viaProxy)
                : httpCheckerService.check(m.getUrl(), m.getMethod(), m.getExpectedStatus(), timeout, verify, follow, viaProxy, opts);
    }

    /**
     * Manuel "Çalıştır" — zamanlayıcıyla AYNI kalem kurucusu, {@code manual=true} ile.
     *
     * <p><b>Elle kontrol ALARM AÇMAZ (ürün kararı 2026-09-29).</b> Eskiden hata doğrulama denemelerinden geçip
     * teyit edilince alarm AÇIYORDU; toplu "Şimdi Kontrol Et" bu yolla kuruluş geneli fırtına üretti. Artık yalnız
     * kapanış uzlaştırması: düzelme kurtarma kuralından geçer, DOWN yalnız kurtarma penceresini sıfırlar. Yeni alarm
     * sonraki zamanlanmış sweep'in normal teyit kurallarıyla açılır.
     *
     * <p>ASENKRON: kurtarma zinciri (aktif doğrulama) HTTP isteğini bekletmesin.
     */
    @Async("certCheckExecutor")
    public void evaluateHttpNow(HttpMonitor m, Map<String, Object> rawCheckResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_HTTP,
                m == null ? null : m.getId(), rawCheckResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            Map<String, Object> r = httpOutcome(rawCheckResult);
            monitoringOutageService.handleSweepResults(
                    EscalationService.TYPE_HTTP_DOWN, List.of(httpSweepItem(m, r)), true);
            // Yavaşlık da yalnız KAPANIŞ için (elle kontrol alarm açmaz). Yavaşlık kapalı / ölçülemedi → kalem yok:
            // boş liste handleSweepResults'ta anında döner (yavaşlığı kullanmayan izlemede davranış aynı).
            MonitoringOutageService.SweepItem slowItem = httpSlowSweepItem(m, baselineHttpManual(m, r));   // taban: bant kararı (#1)
            if (slowItem != null) {
                monitoringOutageService.handleSweepResults(EscalationService.TYPE_HTTP_SLOW, List.of(slowItem), true);
            }
        } catch (Exception e) {
            log.warn("Manuel HTTP değerlendirmesi başarısız {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    // ── Elle kontrol sonucunun tarama liderine iletilmesi (2026-10-21, çok pod R1-B, MP-14) ──────────────────────────

    /** Takipçi → lider elle kontrol gelen kutusu — isteğe bağlı: bean yoksa (manuel kurulum / test) her şey yerel. */
    @Autowired(required = false)
    private com.sitemonitor.service.monitoring.ManualEvalInbox manualEvalInbox;

    /** Gelen kutusu boşaltma turunun zaman bütçesi (ms) — paylaşılan zamanlayıcı havuzunu uzun tutmasın. */
    static final long MANUAL_EVAL_DRAIN_BUDGET_MS = 20_000L;

    /**
     * Elle kontrol sonucu bu pod'da mı değerlendirilmeli? Takipçi pod'da HAYIR: alarm durumu (kurtarma sayacı, kardeş DOWN
     * gözlemi, kurtarma zinciri) yalnız liderin belleğinde; takipçinin boş belleğinde değerlendirmek kardeş kuralını
     * atlatıyor (alarm kapanıp yeniden açılıyor), liderin sayacını sıfırlamıyor, takipçide liderin bilmediği bir kurtarma
     * zinciri başlatıyordu. Ham sonuç {@code monitor_eval_inbox}'a yazılır; lider {@link #drainManualEvalInbox} ile BUGÜNKÜ
     * elle kontrol kuralıyla (yalnız kapanış uzlaştırması, alarm AÇMAZ) değerlendirir. Kontrol geçmişi satırı tetik ucunda
     * zaten yazıldı.
     *
     * @return true = bu pod değerlendirmez (iletildi ya da iletilemedi — WARN); false = yerel değerlendir (lider, küme
     *         kaydı yok / tek pod, ya da gelen kutusu bean'i yok)
     */
    boolean forwardManualToLeader(String type, Long monitorId, Map<String, Object> raw) {
        if (manualEvalInbox == null || clusterSchedule == null) return false;
        if (isSweepLeader()) return false;
        // ── R3-2 (inceleme 2026-10-28, MOS M-1 yol 1): devirde okuma ayarı AÇIKKEN takipçi HER ZAMAN iletir ──
        // Liderlik el değiştirirken (eski liderin RELEASED'i ile yeni liderin ilk boşaltma turu arasında) boşaltıcı ilanı
        // kira sahibine eşit değildir; aşağıdaki kural sonucu takipçinin BOŞ belleğinde değerlendirirdi — bir DOWN'un
        // sayaç sıfırlaması kaybolur, yeni lider (TAM katman) taşınan sayaçla alarmı bir sağlıklı tur ERKEN kapatırdı. Ayar
        // açıkken sonuç gelen kutusuna yazılır (ilan yok / kira boş / yeni lider henüz boşaltmadı olsa da): yeni lider onu
        // yüklemeden SONRA boşaltır ({@link #drainManualEvalInbox} yükleme sürerken satır almaz; yükleyici kutuyu dolu
        // görürse sayaç taşımaz — yalnız gözlemler). Ayar kapalı → 20.168.1 ile birebir (aynı ifadeler, aynı günlük).
        boolean readOn = com.sitemonitor.service.evalstate.EvalStateReadSwitch.enabled(appSettings);
        // Yuvarlanan dağıtım (inceleme 2026-10-22, CORE-3 / F9 / R-4 + B1): lider ESKİ sürümse (20.164.0) gelen kutusunu
        // hiç boşaltmaz — iletilen sonuç 10 dk sonra silinir, "Şimdi kontrol et" alarmı kapatamaz. Karar YETENEĞE dayanır,
        // zamana değil: boşaltıcı ilanının sahibi tarama liderliği kirasının sahibiyse iletilir; değilse 20.164.0'daki gibi
        // YEREL değerlendirilir (elle kural: yalnız kapanış).
        if (!readOn && !evalInboxDrainerAlive()) {
            log.debug("Gelen kutusunu boşaltan lider yok (eski sürüm lider / boşaltma durdu) — elle kontrol yerel: tür={} "
                    + "izleme={}", type, monitorId);
            return false;
        }
        if (monitorId == null || raw == null) return true;
        if (manualEvalInbox.enqueue(type, monitorId, true, raw, clusterSchedule.owner())) {
            log.debug("Elle kontrol sonucu tarama liderine iletildi: tür={} izleme={}", type, monitorId);
        }
        // İletilemediyse (ManualEvalInbox WARN yazdı) takipçi YEREL değerlendirmez — bu gözlem yalnız geçmişte kalır;
        // alarm bir sonraki zamanlanmış turda liderin kuralıyla kapanır.
        return true;
    }

    /**
     * Takipçilerin ilettiği elle kontrol sonuçlarını değerlendirir — YALNIZ tarama lideri, 5 sn'de bir. Satır koşullu
     * sahiplenilir ve işlemeden hemen önce koşullu silinir: iki lider (devir anı) aynı satırı iki kez işleyemez. 10 dk'dan
     * eski sonuç değerlendirilmeden silinir; izleme silinmiş / duraklatılmışsa atlanır.
     */
    @Scheduled(fixedDelayString = "${site.monitor.manual-eval.drain-ms:5000}", initialDelayString = "30000")
    public void drainManualEvalInbox() {
        if (manualEvalInbox == null || clusterSchedule == null) return;
        if (!isSweepLeader()) {
            retireEvalInboxDrainer();
            return;
        }
        advertiseEvalInboxDrainer();
        // ── R3-2 (inceleme 2026-10-28, MOS M-1 yol 1): devirde yükleme sürerken satır ALINMAZ ── yükleyici gelen kutusunu
        // sayarken devir aralığında iletilmiş sonuçlar orada olsun (dolu kutu → TAM yerine yalnız gözlemler); satırlar
        // yükleme bittikten sonraki ilk turda değerlendirilir. İlan yine yazılır (takipçiler iletmeye devam eder). Yalnız
        // bellek; ayar kapalıyken kapı hiç kurulmaz (belirteç 0) → 20.168.1 ile birebir.
        if (evalLoadPending()) {
            log.debug("Devirde kalıcı durum yükleniyor — elle kontrol gelen kutusu bu turda boşaltılmıyor (yükleme sonrası)");
            return;
        }
        // ── R3-3 C (çok pod Sürüm 3-3 paket C, tasarım R3-3 §4.4): GAINED sonrası önce zamanlanmış sonuç birikimi ──
        // Dağıtık kontroller açılıştan beri kapalıyken tek volatile okuma, false (K-1); bean yoksa null (bugünkü davranış).
        if (checkResultDrainer != null && checkResultDrainer.holdManual()) return;
        // ── /R3-3 C ──
        String owner = clusterSchedule.owner();
        long started = System.currentTimeMillis();
        int evaluated = 0;
        int batches = 0;
        while (batches++ < 40 && System.currentTimeMillis() - started < MANUAL_EVAL_DRAIN_BUDGET_MS) {
            if (batches > 1 && evalLoadPending()) return;   // boşaltma sırasında liderlik yeniden alındıysa (R3-2)
            List<com.sitemonitor.service.monitoring.ManualEvalInbox.Row> rows =
                    manualEvalInbox.claim(owner, com.sitemonitor.service.monitoring.ManualEvalInbox.CLAIM_BATCH);
            if (rows.isEmpty()) break;
            for (com.sitemonitor.service.monitoring.ManualEvalInbox.Row row : rows) {
                if (!isSweepLeader()) {
                    log.info("Elle kontrol gelen kutusu boşaltması durdu — bu pod artık tarama lideri değil (kalan satırları "
                            + "yeni lider sahiplenir)");
                    return;
                }
                if (!row.manual()) continue;   // R3'ün zamanlanmış sonuçları — bu sürüm yalnız elle kontrolü işler
                if (!manualEvalInbox.take(row)) continue;   // kira dolmuş, başka pod sahiplenmiş
                long age = manualEvalInbox.now() - row.checkedMs();
                if (age > com.sitemonitor.service.monitoring.ManualEvalInbox.STALE_MS) {
                    log.debug("Elle kontrol sonucu eskidi ({} sn), değerlendirilmeden silindi: {}", age / 1000, row);
                    continue;
                }
                try {
                    if (dispatchManualEval(row)) evaluated++;
                } catch (Exception e) {
                    log.warn("İletilen elle kontrol değerlendirilemedi {}: {}", row, e.toString());
                }
            }
            if (rows.size() < com.sitemonitor.service.monitoring.ManualEvalInbox.CLAIM_BATCH) break;
            advertiseEvalInboxDrainer();   // uzun boşaltmada da ilan tazelensin (B1)
        }
        if (evaluated > 0) log.debug("Elle kontrol gelen kutusu: {} sonuç değerlendirildi", evaluated);
    }

    // ── R3-3 C (çok pod Sürüm 3-3 paket C) — dağıtık kontrol sonuç boşaltıcısı ─────────────────────────────────────────
    /**
     * Dağıtık kontrol sonuçlarının boşaltıcısı (tasarım R3-3 §4.3 / §4.4) — yalnız elle gelen kutusunun sıra kapısı için
     * okunur ({@link #drainManualEvalInbox}); alan enjeksiyonu (kurucu değişmez), null = bugünkü davranış.
     */
    @Autowired(required = false)
    private com.sitemonitor.service.checks.CheckResultDrainer checkResultDrainer;

    /**
     * R3-3 FX (DH-L1): boşaltıcı devirde alınmış sonuç kaybetti mi — bellek okuması. Okuma beklenmedik biçimde düşerse güvenli
     * taraf (kayıp say → işaret yazılmaz, halef en çok gözlemleri yükler).
     */
    private boolean drainerLostResultsInHandover() {
        try {
            com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
            return d != null && d.lostInHandover();
        } catch (Throwable e) {
            return true;
        }
    }
    // ── /R3-3 C ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Bu pod'un değerlendirme kapısı devirde yükleme bekliyor mu (çok pod Sürüm 3-2; {@code MonitoringOutageService.evalLoadToken()}
     * — yalnız bellek). Ayar kapalıyken kapı hiç kurulmaz → false. MOS yok / okuma hatası → false (bugünkü davranış).
     */
    boolean evalLoadPending() {
        if (monitoringOutageService == null) return false;
        try {
            return monitoringOutageService.evalLoadToken() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Gelen kutusunu boşaltan liderin İLANI (inceleme 2026-10-22, CORE-3 + B1) — {@code monitor_check_schedule} satırı
     * {@code lease:eval-inbox-drainer} (kalıcı ad) = "bu sahibin kodu gelen kutusunu boşaltır". Tarama lideri her boşaltma
     * turunda (ve uzun boşaltmada partiler arasında) satırı KOŞULSUZ kendi adına yazar ({@code ManualEvalInbox.advertiseDrainer};
     * ölmüş önceki liderin satırını beklemez). Takipçi YETENEĞE bakar, zamana değil: ilanın sahibi tarama liderliği kirasının
     * sahibiyse iletir — paylaşılan zamanlayıcı havuzu dakikalarca meşgul olsa da; ESKİ sürüm lider (20.164.0) ilan yazmaz,
     * sahipler farklıdır → takipçi 20.164.0 gibi yerel değerlendirir. {@value #EVAL_INBOX_DRAINER_TTL_MS} ms yalnız güvenlik
     * ağıdır (tarama kirası süresinin çok üstünde): lider o kadar süre hiç boşaltma turu koşmadıysa takipçiler yerel döner.
     */
    static final String EVAL_INBOX_DRAINER = "eval-inbox-drainer";
    static final long EVAL_INBOX_DRAINER_TTL_MS = 10L * 60_000;
    private volatile boolean evalInboxDrainerAdvertised;

    /** Bu pod (lider) boşaltıcı ilanını yazar / yeniler. Hata yutulur (yazılamazsa takipçiler o sürede yerel değerlendirir). */
    void advertiseEvalInboxDrainer() {
        long now = scheduleClock.getAsLong();
        if (manualEvalInbox.advertiseDrainer(EVAL_INBOX_DRAINER, clusterSchedule.owner(), now, now + EVAL_INBOX_DRAINER_TTL_MS)) {
            evalInboxDrainerAdvertised = true;
        }
    }

    /** Liderliği kaybeden pod kirasını bırakır (yeni lider beklemeden devralsın); yazmadıysa hiçbir şey yapmaz. */
    void retireEvalInboxDrainer() {
        if (!evalInboxDrainerAdvertised) return;
        evalInboxDrainerAdvertised = false;
        try {
            clusterSchedule.releaseLease(EVAL_INBOX_DRAINER);
        } catch (Exception e) {
            log.debug("Gelen kutusu boşaltıcı kirası bırakılamadı (süresi dolunca düşer): {}", e.toString());
        }
    }

    /**
     * Şu anki tarama lideri gelen kutusunu boşaltan (yeni sürüm) kodu mu koşuyor: boşaltıcı ilanının sahibi tarama
     * liderliği kirasının sahibine eşit ve ilan güvenlik ağı süresinde. İlan yok / sahip farklı (eski lider, ya da yeni
     * lider ilk turunu henüz koşmadı) / okunamadı → hayır (yerel = eski davranış).
     */
    boolean evalInboxDrainerAlive() {
        try {
            com.sitemonitor.service.schedule.ClusterScheduleService.Lease drainer = clusterSchedule.lease(EVAL_INBOX_DRAINER);
            if (drainer == null || drainer.owner() == null || drainer.untilMs() < scheduleClock.getAsLong()) return false;
            com.sitemonitor.service.schedule.ClusterScheduleService.Lease leader = clusterSchedule.lease(SWEEP_LEADER);
            return leader != null && drainer.owner().equals(leader.owner());
        } catch (Exception e) {
            log.debug("Gelen kutusu boşaltıcı kirası okunamadı — elle kontrol yerel: {}", e.toString());
            return false;
        }
    }

    /**
     * Satırı türünün elle değerlendirme girişine verir; izleme yok / pasifse false. Giriş aynı sınıftan çağrıldığı için
     * {@code @Async} vekili atlanır — değerlendirme bu iş parçacığında EŞZAMANLI koşar (triggerScriptedCheckAsync deseni).
     * Giriş liderliği yeniden sorar: bu pod bu arada kirayı kaybettiyse sonuç yeni lidere yeniden iletilir.
     * Nabız ({@code ManualEvalInbox.TYPE_HEARTBEAT}) bilerek YOK: pasif türün elle kontrolü olmaz, satırı da hiç yazılmaz.
     */
    boolean dispatchManualEval(com.sitemonitor.service.monitoring.ManualEvalInbox.Row row) {
        Map<String, Object> raw = com.sitemonitor.service.monitoring.ManualEvalInbox.parse(row.resultJson());
        long id = row.monitorId();
        switch (row.type()) {
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DNS -> {
                DnsMonitor m = dnsMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateDnsNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_KEYWORD -> {
                KeywordMonitor m = keywordMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateKeywordNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PAGE -> {
                com.sitemonitor.model.PageMonitor m = pageMonitorRepo == null ? null
                        : pageMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluatePageNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PAGESPEED -> {
                com.sitemonitor.model.PageSpeedMonitor m = pageSpeedMonitorRepo == null ? null
                        : pageSpeedMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluatePageSpeedNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_SCRIPTED -> {
                com.sitemonitor.model.ScriptedMonitor m = scriptedMonitorRepo == null ? null
                        : scriptedMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateScriptedNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DBQUERY -> {
                com.sitemonitor.model.DbQueryMonitor m = dbQueryMonitorRepo == null ? null
                        : dbQueryMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateDbQueryNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PORT -> {
                PortMonitor m = portMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluatePortNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_PING -> {
                PingMonitor m = pingMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluatePingNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_HTTP -> {
                HttpMonitor m = httpMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateHttpNow(m, raw);
            }
            case com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DOMAIN -> {
                DomainMonitor m = domainMonitorRepo.findById(id).filter(x -> Boolean.TRUE.equals(x.getActive())).orElse(null);
                if (m == null) return false;
                evaluateDomainAlarmsNow(m, raw);
            }
            default -> {
                log.warn("Elle kontrol gelen kutusunda bilinmeyen tür, atlandı: {}", row);
                return false;
            }
        }
        return true;
    }

    /** HTTP uptime check + http_checks persist'i. {"status","error","http_status","response_ms"} döner. */
    private Map<String, Object> recheckHttp(HttpMonitor m) {
        Map<String, Object> r = runHttpCheck(m, httpRequestOptions(m));
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok
        boolean ok = Boolean.TRUE.equals(r.get("ok"));
        HttpCheck written = null;
        try {
            HttpCheck res = new HttpCheck();
            res.setMonitorId(m.getId());
            res.setOk(ok);
            res.setHttpStatus(r.get("http_status") instanceof Number n ? n.intValue() : null);
            res.setResponseMs(r.get("response_ms") instanceof Number n ? n.longValue() : null);
            res.setError((String) r.get("error"));
            res.setErrorDetail(r.get("error_detail") instanceof String d ? d : null);
            res.setCheckedAt(ISO.format(Instant.now()));
            res.setRecheck(CheckRunContext.recheckFlag());   // H paketi: teyit / kurtarma satırı erişilebilirliğe girmez
            res.setInMaintenance(maintenanceMark(m.getUrl()));   // R1: planlı bakım işareti
            HttpCheck saved = httpCheckRepo.save(res);
            written = saved != null ? saved : res;
        } catch (Exception e) {
            log.warn("HTTP kaydı yazılamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
        activityLog.recordCheck(ActivityLogService.HTTP, m.getId(), m.getName(),
                m.getUrl(), m.getTeamId(), false, "scheduler", r, ActivityLogService.refs(written));
        return httpOutcome(r);
    }

    // ── Sayfa Bütünlüğü (9. tür) sweep — sık: her monitörün ANA sayfası (SINGLE_PAGE) ────────────────
    @Scheduled(fixedDelayString = PAGE_SWEEP_TICK, initialDelayString = "90000")
    public void runPageChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.page.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!tryAcquireSchedulerLock("page-sweep", sweepLockTtlMinutes)) {
            logSkip("Page sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try { runPageChecksLocked(); }
        finally { releaseSchedulerLock("page-sweep"); }
    }

    private void runPageChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.PAGE)) { runPageDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.PAGE)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<com.sitemonitor.model.PageMonitor> monitors = pageMonitorRepo.findByActiveTrue();
        if (orphanCleanupDue("page")) cleanupOrphanPageAlerts();   // R3-3 B: ayrıştırıldı
        if (monitors.isEmpty()) return;
        int checked = 0;
        // İki bağımsız alarm tipi: DOWN (ana sayfa alınamıyor) + INTEGRITY (kaynak/mixed sorunu).
        List<MonitoringOutageService.SweepItem> downSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> integritySweep = new ArrayList<>();
        List<Map.Entry<com.sitemonitor.model.PageMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (com.sitemonitor.model.PageMonitor m : monitors) {
            if (!classicCheckDue("page", m.getId(), m.getIntervalSeconds())) continue;   // R3-3 FX: + bekletilen dönem / klasik damga
            // Sık sweep her zaman ANA sayfayı (SINGLE_PAGE) kontrol eder; derin crawl ayrı günlük akışta.
            started.add(Map.entry(m, startNetworkCheck(() -> recheckPage(m, false, "SINGLE_PAGE"))));
        }
        for (var entry : started) {
            com.sitemonitor.model.PageMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                addPageSweepItems(m, r, downSweep, integritySweep, true);   // zamanlı sweep
                checked++;
            } catch (Exception e) {
                log.warn("Page check failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        feedPageSweep(downSweep, integritySweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Page checks complete: {} monitors", checked);
    }

    // ── R3-3 B page (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ──────────────────────────────────────

    /** Öksüz sayfa alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanPageAlerts() {
        try {
            java.util.Set<String> existingUrls = new java.util.HashSet<>(pageMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedPageAlerts(existingUrls);
        } catch (Exception e) {
            log.warn("Öksüz sayfa alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Sık sayfa taramasının alarm pipeline'ı (DOWN önce, INTEGRITY sonra; klasik sıra). */
    private void feedPageSweep(List<MonitoringOutageService.SweepItem> downSweep,
                               List<MonitoringOutageService.SweepItem> integritySweep) {
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_DOWN, downSweep); }
        catch (Exception e) { log.warn("Page DOWN outage processing failed: {}", e.getMessage(), e); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_INTEGRITY, integritySweep); }
        catch (Exception e) { log.warn("Page INTEGRITY outage processing failed: {}", e.getMessage(), e); }
    }

    /** Dağıtık kipte sık sayfa taramasının LİDER görevi: öksüz alarm temizliği (derin crawl turu liderde kalır). */
    private void runPageDuties() {
        if (orphanCleanupDue("page")) cleanupOrphanPageAlerts();
    }
    // ── /R3-3 B page ─────────────────────────────────────────────────────────────────────────────────────────────────

    // ── Sayfa Bütünlüğü — DERİN CRAWL: seyrek (günlük), tek site anda, düşük öncelik ──────────────────
    /** Derin crawl turu aralığı (ms) — küme tur kaydı ({@code round:page-crawl}) bununla ilerler. */
    @Value("${site.monitor.page.crawl-interval-ms:86400000}")
    private long pageCrawlIntervalMs = 86_400_000L;

    // 2026-10-09: günlük aralık küme tur kaydından (eskiden pod başına fixedDelay → her pod açılışından 2,5 dk sonra
    // ve kendi fazında ayrı bir tur; yuvarlanan dağıtımda her yeni pod tüm siteleri yeniden tarıyordu).
    @Scheduled(fixedDelayString = ROUND_TICK, initialDelayString = "150000")
    public void runPageCrawls() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.page.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!roundMayBeDue("page-crawl", pageCrawlIntervalMs)) return;
        if (!tryAcquireSchedulerLock("page-crawl", sweepLockTtlMinutes)) {
            logSkip("Page crawl — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            if (!claimRound("page-crawl", pageCrawlIntervalMs)) return;
            boolean done = false;
            try {
                runPageCrawlsLocked();
                done = true;
            } finally {
                finishRound("page-crawl", done && isSweepLeader());   // iki aşamalı tur (MP-15)
            }
        } finally {
            releaseSchedulerLock("page-crawl");
        }
    }

    /** Derin crawl turunun gövdesi (kilit ve tur sahiplenmesi altında; bkz. {@link #runPageCrawls}). */
    private void runPageCrawlsLocked() {
        List<com.sitemonitor.model.PageMonitor> crawlers = pageMonitorRepo.findByActiveTrue().stream()
                .filter(m -> "SITE_CRAWL".equalsIgnoreCase(m.getMode())).toList();
        if (crawlers.isEmpty()) return;
        List<MonitoringOutageService.SweepItem> downSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> integritySweep = new ArrayList<>();
        List<Map.Entry<com.sitemonitor.model.PageMonitor, Map<String, Object>>> crawled = new ArrayList<>();
        // Tek site anda: SIRALI (fan-out YOK) — tek-pod yük + nezaket.
        for (com.sitemonitor.model.PageMonitor m : crawlers) {
            try {
                Map<String, Object> r = recheckPage(m, false, "SITE_CRAWL");
                addPageSweepItems(m, r, downSweep, integritySweep, true);   // günlük crawl (bu dalda hedefli ölçüm zaten koşmaz)
                crawled.add(Map.entry(m, r));
            } catch (Exception e) {
                log.warn("Page crawl failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_DOWN, downSweep); }
        catch (Exception e) { log.warn("Page crawl DOWN processing failed: {}", e.getMessage(), e); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGE_INTEGRITY, integritySweep); }
        catch (Exception e) { log.warn("Page crawl INTEGRITY processing failed: {}", e.getMessage(), e); }
        for (var e : crawled) refreshOpenCrawlSource(e.getKey(), e.getValue());
        log.debug("Page crawl complete: {} sites", crawlers.size());
    }

    /**
     * Bulgu 1 (2026-11-13): günlük derin tarama hâlâ SORUNLU dediğinde açık bütünlük alarmının KAYNAĞI tazelenir — sorunlu
     * sayfalar + kırpılma bayrağı + kapsam CRAWL. Bağlam yalnız açılışta yazılıyordu: alarmdaki (en çok 5) sayfa düzelip başka
     * sayfalar kırıldığında sık taramanın hedefli ölçümü ESKİ listeye bakıp alarmı kapatıyor, sonraki günlük tarama yeniden
     * açıyordu (sahte kapanış + yeni ilk bildirim). Ana sayfa kaynaklı (HOME) açık alarm da CRAWL'a geçer: derin bulgu varken
     * ana sayfa temizliği kanıt değildir (D-7). Daha önce başlamış hedefli ölçümün sonucu bu taramadan sonra kanıt sayılmaz.
     * Hedefli yazım (yalnız bağlam, yalnız açık alarm); hata yutulur — tarama ve alarm kararı etkilenmez.
     */
    private void refreshOpenCrawlSource(com.sitemonitor.model.PageMonitor m, Map<String, Object> r) {
        if (m == null || r == null || !"SITE_CRAWL".equalsIgnoreCase(String.valueOf(r.get("check_mode")))) return;
        if (!Boolean.TRUE.equals(r.get("main_up")) || Boolean.TRUE.equals(r.get("integrity_up"))) return;
        List<String> pages = stringList(r.get("problem_pages"));
        if (pages.isEmpty()) return;
        invalidateIntegrityProbe(m.getId());
        try {
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("integrity_scope", "CRAWL");
            patch.put("problem_pages", pages);
            patch.put("problem_pages_truncated", Boolean.TRUE.equals(r.get("problem_pages_truncated")));
            Map<String, Object> owner = new LinkedHashMap<>();   // inceleme 2026-11-13 (DÜŞÜK 7): yalnız bu izlemenin alarmı
            owner.put("monitor_id", m.getId());
            if (m.getTeamId() != null) owner.put("team_id", m.getTeamId());
            escalationService.refreshOpenAlertContext(m.getUrl(), EscalationService.TYPE_PAGE_INTEGRITY, owner, patch);
        } catch (Exception e) {
            log.debug("Açık bütünlük alarmının kaynağı tazelenemedi {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }
    }

    /** Bir page kontrol sonucundan iki SweepItem (DOWN + INTEGRITY) üretip ilgili listelere ekler. */
    private void addPageSweepItems(com.sitemonitor.model.PageMonitor m, Map<String, Object> r,
                                   List<MonitoringOutageService.SweepItem> downSweep,
                                   List<MonitoringOutageService.SweepItem> integritySweep, boolean scheduledSweep) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        // E-posta detay bölümü için sayfa-özel bağlam (EmailTemplateBuilder isPage dalı okur).
        ctx.put("page_status", r.get("status"));
        ctx.put("page_mode", m.getMode());                                     // SINGLE_PAGE | SITE_CRAWL
        ctx.put("alert_third_party",   Boolean.TRUE.equals(m.getAlertThirdParty()));
        ctx.put("alert_mixed_content", !Boolean.FALSE.equals(m.getAlertMixedContent()));
        ctx.put("alert_timeout",       !Boolean.FALSE.equals(m.getAlertTimeout()));
        if (r.get("broken_resources") != null) ctx.put("broken_resources", r.get("broken_resources"));
        if (r.get("timeout_count") != null) ctx.put("timeout_count", r.get("timeout_count"));
        if (r.get("mixed_content_count") != null) ctx.put("mixed_content_count", r.get("mixed_content_count"));
        if (r.get("problem_resources") != null) ctx.put("problem_resources", r.get("problem_resources"));
        if (r.get("problem_rows") != null)  ctx.put("problem_rows",  r.get("problem_rows"));
        if (r.get("problem_total") != null) ctx.put("problem_total", r.get("problem_total"));
        // Yapılandırma hatası (URL'de host yok) kesinti DEĞİL → sentetik "up" item (upItem/upItemKeyword deseni):
        // alarm açılmaz, teyit zinciri başlamaz, askıda kalmış eski alarm varsa sessizce kapanır.
        boolean cfgError = Boolean.TRUE.equals(r.get("config_error"));
        boolean mainUp = cfgError || Boolean.TRUE.equals(r.get("main_up"));
        boolean integrityUp = cfgError || Boolean.TRUE.equals(r.get("integrity_up"));
        String err = cfgError ? null : (String) r.get("error");
        if (cfgError) ctx.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);   // D-A3-6: asılı alarm SESSİZ kapanır
        Map<String, Object> pageDownCtx = new LinkedHashMap<>(ctx);
        if (!mainUp) putFailureClass(pageDownCtx, r);   // İ1 madde 6 — yalnız sayfa kesintisi kalemi (bütünlük kalemi değil)
        downSweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PAGE_DOWN, m.getUrl(), "sayfa",
                mainUp, err, chanCtx(pageDownCtx, m),
                () -> { Map<String, Object> p = recheckPage(m, false, "SINGLE_PAGE");
                        return Map.of("status", Boolean.TRUE.equals(p.get("config_error"))
                                || Boolean.TRUE.equals(p.get("main_up")) ? "up" : "down"); }));
        Map<String, Object> integ = new LinkedHashMap<>(ctx);
        integ.put("detail", pageIntegrityDetail(r));
        // D-7 (2026-09-29): bütünlük ÖLÇÜLEMEDİYSE kalem ÜRETİLMEZ (ne açar ne kapatır ne sayacı sıfırlar):
        //  (a) ana sayfa alınamadı (yapılandırma hatası hariç) — kaynaklar hiç taranmadı; eskiden "up" sayılıp açık
        //      bütünlük alarmını sayfa çökükken "ÇÖZÜLDÜ" diye kapatıyordu;
        //  (b) SITE_CRAWL izlemesinde yalnız ANA sayfaya bakan tur (60 sn sweep / elle kontrol) "temiz" dediğinde —
        //      ana sayfanın temiz olması sitenin temiz olduğunu kanıtlamaz; günlük crawl'ın açtığı alarmı bu tur
        //      kapatıyordu. Ana sayfada BULUNAN sorun yine kanıttır (DOWN kalemi üretilir).
        //
        // O-b4 (2026-09-29) — KAYNAK-duyarlı teyit/kapanış. Bulgu kalemi kaynağını taşır (integrity_scope: HOME = ana
        // sayfa turu, CRAWL = günlük derin tarama; CRAWL'da problem_pages = sorunlu kaynak sayfalar, tavanlı) ve alarm
        // bağlamına yazılır. Yeniden ölçüm o kaynağa bakar: derin bulgu → sorunlu sayfalar; ana sayfa bulgusu → ana
        // sayfa. Crawl izlemesinde ana sayfa temizse kalem YALNIZ açık alarm ana sayfa kaynaklıysa üretilir (aynı kaynak
        // kanıtı); crawl kaynaklı alarm için ana sayfa temizliği kanıt değildir (D-7 kuralı korunur).
        boolean crawlMonitor = "SITE_CRAWL".equalsIgnoreCase(m.getMode());
        boolean crawlCheck = "SITE_CRAWL".equalsIgnoreCase(String.valueOf(r.get("check_mode")));
        boolean integrityMeasured = cfgError || Boolean.TRUE.equals(r.get("main_up"));
        if (!integrityMeasured) return;
        integ.put("integrity_scope", crawlCheck ? "CRAWL" : "HOME");
        List<String> problemPages = crawlCheck && !integrityUp ? stringList(r.get("problem_pages")) : List.of();
        // Bulgu 1/2 (2026-11-13): tarama 5'ten FAZLA sayfada sorun bulduysa liste kırpılmıştır — bayrak alarm bağlamına
        // yazılır (hedefli kapanış kapısı). İnceleme 2026-11-13 (ORTA 2): açılış teyidi listeye girmeyen sayfaların tarama
        // bulgusunu yeniden ölçülen sorunlara ekler (recheckIntegrityPages) — eşik yalnız ilk 5 sayfayla ölçülmez.
        boolean pagesTruncated = !problemPages.isEmpty() && Boolean.TRUE.equals(r.get("problem_pages_truncated"));
        List<PageCheckerService.ResourceIssue> unlisted = pagesTruncated ? unlistedIssuesOf(r) : List.of();
        if (!problemPages.isEmpty()) {
            integ.put("problem_pages", problemPages);
            integ.put("problem_pages_truncated", pagesTruncated);
        }
        java.util.function.Supplier<Map<String, Object>> homeRecheck = () -> {
            Map<String, Object> p = recheckPage(m, false, "SINGLE_PAGE");
            if (Boolean.TRUE.equals(p.get("config_error"))) return Map.of("status", "up");
            if (!Boolean.TRUE.equals(p.get("main_up"))) return Map.of("status", "skipped");
            return Map.of("status", Boolean.TRUE.equals(p.get("integrity_up")) ? "up" : "down");
        };
        java.util.function.Supplier<Map<String, Object>> recheck;
        if (cfgError) {
            recheck = homeRecheck;
        } else if (!integrityUp) {
            // Bulgu: kaynağı yeniden ölç (derin → sorunlu sayfalar; ana sayfa → ana sayfa).
            recheck = problemPages.isEmpty() ? homeRecheck : () -> recheckIntegrityPages(m, problemPages, unlisted);
        } else if (!crawlMonitor) {
            recheck = homeRecheck;   // SINGLE_PAGE izlemesi: ana sayfa kapsamın tamamı
        } else if (crawlCheck) {
            // Tam crawl temiz → kurtarma doğrulaması açık alarmın KAYNAĞINA bakar (tembel: yalnız zincir koşunca okunur).
            // Tam taramanın kendisi temiz olduğundan (kanıt tam) kırpılmış listenin temizliği burada yeterlidir.
            recheck = () -> {
                List<String> openPages = openIntegrityProblemPages(m);
                return openPages.isEmpty() ? homeRecheck.get() : recheckIntegrityPages(m, openPages, List.of());
            };
        } else {
            // Crawl izlemesinde yalnız ANA SAYFA turu temiz. D-7: ana sayfa temizliği tüm sitenin temiz olduğunu
            // KANITLAMAZ. Açık alarm ANA SAYFA kaynaklıysa ana sayfa kanıttır (recheck = homeRecheck, eski davranış).
            // CRAWL kaynaklıysa: ESKİDEN burada return ediliyordu → alarm yalnız bir sonraki TEMİZ GÜNLÜK crawl'a
            // kadar (kaynak dalgalıysa GÜNLERCE) açık kalıp elle kapatılmak zorunda kalıyordu.
            // FIX (oto-çözülme, 2026-11-12): açık CRAWL alarmının KENDİ sorunlu sayfalarını HEDEFLİ yeniden ölç
            // (günlük crawl'ın kurtarma ölçümüyle AYNI kanıt — ana sayfaya değil, gerçek sorunlu sayfalara bakar).
            // Hepsi temizse sağlıklı kalem üret → kurtarma zinciri dakikalar içinde kapatır. Hâlâ sorunlu / ölçülemez
            // ise kalem ÜRETME (açılış/yeniden-uyarı davranışı değişmez; günlük crawl yine yeniden doğrular) — yalnız
            // KAPANIŞ yeteneği eklenir, flapping yok (kurtarma zinciri recoveryChecks kadar üst üste temiz ister).
            Map<String, Object> openCtx = openIntegrityContext(m);
            String scope = openCtx == null ? null : String.valueOf(openCtx.get("integrity_scope"));
            if ("HOME".equals(scope)) {
                recheck = homeRecheck;   // ana sayfa kaynaklı alarm: ana sayfa kapsamın tamamı
            } else {
                List<String> openPages = "CRAWL".equals(scope) ? stringList(openCtx.get("problem_pages")) : List.of();
                // Bulgu 1 (2026-11-13): kırpılmış sorunlu-sayfa listesi (taramada 5'ten fazla sorunlu sayfa vardı) KISMİ
                // kanıttır — listedeki sayfaların temizlenmesi diğerlerinin temiz olduğunu kanıtlamaz (D-7). Kapanış yalnız
                // TEMİZ günlük taramaya kalır. Bayraksız eski alarmda tam 5 sayfa = kırpılmış olabilir → aynı tutucu karar.
                if (openPages.isEmpty() || integrityPagesTruncated(openCtx, openPages)) {
                    invalidateIntegrityProbe(m.getId());
                    return;   // alarm yok / kaynaksız eski alarm / kısmi kanıt → günlük crawl kapatır (D-7)
                }
                // Perf (2026-11-12 inceleme): zamanlı sweep'te hedefli kurtarma ölçümü HER tıkta değil, izleme başına en
                // çok kurtarma kadencesinde (taban 120 sn) koşar. Ölçüm yapılmayan tık MOS kurtarma sayacı için NÖTRdür
                // (reconcileRecoveries yalnız KALEM GELEN anahtarı işler) → kapanış biraz yavaşlar ama sağlam kalır, D-7 ve
                // flapping korunur. Bulgu 4 (2026-11-13): ölçüm artık bu çağrının İÇİNDE koşmaz (5 sayfa × 120 sn sık tarama
                // döngüsünü, dağıtık sonuç boşaltıcısını ve elle değerlendirmeyi dakikalarca tutuyordu) — ayrı sınırlı
                // yürütücüde başlar, sonucu bu izlemenin SONRAKİ değerlendirmesinde okunur (takeIntegrityProbe).
                String probe = takeIntegrityProbe(m, openPages, scheduledSweep);
                if (!"up".equals(probe)) return;   // ölçüm sürüyor / hâlâ sorunlu / ölçülemedi → kalem yok
                integ.put("integrity_scope", "CRAWL");                 // kurtarma kalemi kaynağı taşır (tutarlılık)
                integ.put("problem_pages", openPages);
                recheck = () -> recheckIntegrityPages(m, openPages, List.of());   // kurtarma zinciri de hedefli sayfaları ölçer
            }
        }
        integritySweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PAGE_INTEGRITY, m.getUrl(), pageIntegrityDetail(r),
                integrityUp, integrityUp ? null : pageIntegrityDetail(r), chanCtx(integ, m), recheck));
    }

    /** O-b4: açık PAGE_INTEGRITY alarmının bağlamı (yoksa null) — kaynak-duyarlı kapanış kararı için. */
    private Map<String, Object> openIntegrityContext(com.sitemonitor.model.PageMonitor m) {
        try {
            return escalationService.openAlertContext(m.getUrl(), EscalationService.TYPE_PAGE_INTEGRITY);
        } catch (Exception e) {
            log.debug("Açık bütünlük alarmı bağlamı okunamadı {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            return null;
        }
    }

    /** Açık CRAWL kaynaklı bütünlük alarmının sorunlu sayfaları; yoksa boş (→ ana sayfa doğrulaması, eski davranış). */
    private List<String> openIntegrityProblemPages(com.sitemonitor.model.PageMonitor m) {
        Map<String, Object> c = openIntegrityContext(m);
        if (c == null || !"CRAWL".equals(String.valueOf(c.get("integrity_scope")))) return List.of();
        return stringList(c.get("problem_pages"));
    }

    /** FIX oto-çözülme (2026-11-12 inceleme) throttle: izleme başına son HEDEFLİ kurtarma ölçümünün zamanı — yalnız
     *  zamanlı sweep'te okunur/yazılır (elle kontrol throttle'a tabi değil). Lider değişiminde harita sıfırlanır
     *  (en fazla bir fazladan ölçüm); giriş sayısı yalnız açık CRAWL alarmı olan izlemelerle sınırlı (küçük). */
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> integrityRecoveryProbeAt = new java.util.concurrent.ConcurrentHashMap<>();

    /** Zamanlı sweep: bu izlemenin açık CRAWL alarmı için hedefli kurtarma ölçümünün vakti geldi mi? İzleme başına en çok
     *  {@code max(120 sn, recoveryIntervalSeconds)}'de bir true döner. İlk çağrı DAİMA koşar (harita boş). */
    private boolean integrityRecoveryProbeDue(com.sitemonitor.model.PageMonitor m) {
        if (m == null || m.getId() == null) return true;
        long now = System.currentTimeMillis();
        long periodMs = Math.max(120_000L,
                m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : 120_000L);
        Long prev = integrityRecoveryProbeAt.get(m.getId());
        if (prev != null && now - prev < periodMs) return false;
        integrityRecoveryProbeAt.put(m.getId(), now);
        return true;
    }

    /** Bulgu 1: açık alarm bağlamındaki sorunlu-sayfa listesi kırpılmış mı. Bayrak yoksa (eski alarm) tavan dolu liste
     *  kırpılmış SAYILIR — bilinmeyen kısmi kanıt sağlık kanıtı olamaz. */
    static boolean integrityPagesTruncated(Map<String, Object> ctx, List<String> pages) {
        Object f = ctx == null ? null : ctx.get("problem_pages_truncated");
        if (f instanceof Boolean b) return b;
        if (f != null) return Boolean.parseBoolean(String.valueOf(f));
        return pages != null && pages.size() >= INTEGRITY_RECHECK_MAX_PAGES;
    }

    /**
     * Bulgu 4 (2026-11-13): sık taramanın HEDEFLİ kurtarma ölçümü (açık CRAWL alarmının sorunlu sayfaları, en çok 5 sayfa ×
     * izlemenin süre tavanı) değerlendirme döngüsünün DIŞINDA koşar. İzleme başına en çok bir ölçüm sürer; biten ölçümün
     * sonucu bu izlemenin bir SONRAKİ değerlendirmesinde (klasik tarama tıkı, dağıtık sonuç uygulaması ya da elle kontrol)
     * okunup tüketilir. Sonuç yalnız AYNI sayfa listesi, AYNI liderlik dönemi ve tazelik sınırı içinde geçerlidir
     * ({@link #integrityProbeTtlMs}); günlük taramanın yeni bulgusu eski ölçümü geçersiz kılar ({@link #refreshOpenCrawlSource}).
     * Kapanış kuralları değişmez: "up" sonucu kurtarma kalemini üretir, kapanışı yine kurtarma zinciri (taze ölçümlerle) verir.
     *
     * <p>İnceleme 2026-11-13 (ORTA 3): tazelik ölçümün BİTTİĞİ andan sayılır (kuyrukta bekleme sonucu bayatlatmaz) ve izleme
     * başına UÇUŞTA tek iş vardır — bayatlamış (sayfa listesi / liderlik değişti, günlük tarama geçersiz kıldı) ama henüz
     * bitmemiş iş varken aynı izleme için yenisi gönderilmez (çift trafik yok); bitince sonucu atılır, sıradaki başlar.
     * Yalnız {@link #INTEGRITY_PROBE_STUCK_MS}'den uzun SÜREN (kuyrukta beklemeyen) iş takılı sayılıp bırakılır.
     */
    record IntegrityProbe(List<String> pages, long leaderSince,
                          java.util.concurrent.atomic.AtomicLong startedAt,
                          java.util.concurrent.atomic.AtomicBoolean invalid,
                          java.util.concurrent.CompletableFuture<ProbeResult> result) {
        IntegrityProbe(List<String> pages, long leaderSince) {
            this(pages, leaderSince, new java.util.concurrent.atomic.AtomicLong(),
                    new java.util.concurrent.atomic.AtomicBoolean(), new java.util.concurrent.CompletableFuture<>());
        }
    }

    /** Hedefli ölçümün sonucu ve BİTİŞ anı (tazelik buradan sayılır). */
    record ProbeResult(String status, long finishedAt) {}

    private final java.util.concurrent.ConcurrentHashMap<Long, IntegrityProbe> integrityProbes = new java.util.concurrent.ConcurrentHashMap<>();
    /** Hedefli ölçüm yürütücüsü — ilk ölçümde kurulur (sınırlı: {@value #INTEGRITY_PROBE_THREADS} iş parçacığı, kuyruk
     *  {@value #INTEGRITY_PROBE_QUEUE}); testler aynı iş parçacığında çalıştıran yürütücü koyar. */
    private volatile java.util.concurrent.Executor integrityProbeExecutor;
    /** Hedefli ölçümün saati (tazelik / takılma hesabı) — testler sabit saat koyar. */
    private volatile java.util.function.LongSupplier integrityProbeClock = System::currentTimeMillis;
    static final int INTEGRITY_PROBE_THREADS = 2;
    static final int INTEGRITY_PROBE_QUEUE = 64;
    /** Hedefli ölçüm sonucunun asgari geçerlilik süresi (bitişten); izleme aralığı uzunsa 2 × aralık + 60 sn. */
    static final long INTEGRITY_PROBE_MIN_TTL_MS = 10 * 60_000L;
    /** Başlamış ölçümün takılı sayıldığı süre — süre tavanları (5 sayfa × izlemenin wall-clock tavanı) bunun çok altında. */
    static final long INTEGRITY_PROBE_STUCK_MS = 30 * 60_000L;

    static long integrityProbeTtlMs(com.sitemonitor.model.PageMonitor m) {
        long interval = m != null && m.getIntervalSeconds() != null && m.getIntervalSeconds() > 0 ? m.getIntervalSeconds() : 300;
        return Math.max(INTEGRITY_PROBE_MIN_TTL_MS, 2 * interval * 1000L + 60_000L);
    }

    /**
     * Hedefli ölçümün HAZIR sonucunu tüketir ya da (sırası geldiyse) yeni ölçüm başlatır — çağıranı asla ölçüm kadar
     * bekletmez. Döner: {@code "up" | "down" | "skipped"} (sonuç hazır) ya da {@code null} (ölçüm sürüyor / başlatılmadı).
     */
    private String takeIntegrityProbe(com.sitemonitor.model.PageMonitor m, List<String> pages, boolean scheduledSweep) {
        Long id = m.getId();
        if (id == null) return null;
        long now = integrityProbeClock.getAsLong();
        long leaderSince = sweepLeaderSinceMs();
        IntegrityProbe p = integrityProbes.get(id);
        if (p != null) {
            if (!p.result().isDone()) {
                long started = p.startedAt().get();
                if (started == 0L || now < started || now - started <= INTEGRITY_PROBE_STUCK_MS) return null;   // uçuşta
                integrityProbes.remove(id, p);   // takılı: süre tavanlarını çok aştı → bırakılır, yenisi başlayabilir
                log.warn("Hedefli kurtarma ölçümü {} dakikadır bitmedi, bırakıldı: {}", (now - started) / 60_000L, SecretMask.logUrl(m.getUrl()));
            } else {
                // Gerileme taraması 2026-11-13 (bulgu 2): biten sonucu YALNIZ girdiyi silen iş parçacığı tüketir. Elle
                // değerlendirme (@Async) ile sık tarama tıkı aynı ölçümü görürse ikisi de "up" dönüp kurtarma sayacını tek
                // ölçümden iki kez ilerletmesin — kaybeden kanıtsız döner (kalem yok, yeni ölçüm de başlatmaz).
                if (!integrityProbes.remove(id, p)) return null;
                ProbeResult done = p.result().getNow(null);
                boolean fresh = done != null && !p.invalid().get() && p.pages().equals(pages)
                        && p.leaderSince() == leaderSince && now >= done.finishedAt()
                        && now - done.finishedAt() <= integrityProbeTtlMs(m);
                if (fresh && "up".equals(done.status())) return "up";
                // bayat / hâlâ sorunlu / ölçülemedi → kalem yok; sıradaki ölçüm (kadansa uygunsa) hemen başlar — kapanış
                // sonuç başına bir değerlendirme aralığı geç kalmasın
            }
        }
        if (stopping() || (scheduledSweep && !integrityRecoveryProbeDue(m))) return null;
        IntegrityProbe np = new IntegrityProbe(List.copyOf(pages), leaderSince);
        if (integrityProbes.putIfAbsent(id, np) != null) return null;
        try {
            integrityProbeExecutor().execute(() -> runIntegrityProbe(m, np));
        } catch (RuntimeException e) {   // kuyruk dolu / kapanıyor → bu tık ölçüm yok, sonraki tık yeniden dener
            integrityProbes.remove(id, np);
            log.debug("Hedefli kurtarma ölçümü kuyruğa alınamadı {}: {}", SecretMask.logUrl(m.getUrl()), e.toString());
            return null;
        }
        if (np.result().isDone()) {   // aynı iş parçacığında koşan yürütücü (test) ya da anında biten ölçüm
            if (!integrityProbes.remove(id, np)) return null;   // bulgu 2: başka bir değerlendirme bu sonucu zaten tüketti
            ProbeResult r = np.result().getNow(null);
            return r != null && !np.invalid().get() ? r.status() : null;
        }
        return null;
    }

    /** Hedefli ölçüm görevi (yürütücüde). İnceleme 2026-11-13 (DÜŞÜK 4): kuyrukta beklerken kapanış başladıysa ÖLÇMEZ. */
    private void runIntegrityProbe(com.sitemonitor.model.PageMonitor m, IntegrityProbe p) {
        p.startedAt().set(integrityProbeClock.getAsLong());
        String status;
        if (stopping()) {
            status = "skipped";   // pod kapanıyor → yeni ağ trafiği yok; sonuç zaten kanıt sayılmaz
        } else {
            try {
                status = String.valueOf(recheckIntegrityPages(m, p.pages(), List.of()).get("status"));
            } catch (Throwable t) {
                log.debug("Hedefli kurtarma ölçümü başarısız {}: {}", SecretMask.logUrl(m.getUrl()), t.toString());
                status = "skipped";   // ölçülemedi → kalem yok (alarm açık kalır, günlük crawl doğrular)
            }
        }
        p.result().complete(new ProbeResult(status, integrityProbeClock.getAsLong()));
    }

    /**
     * Bu izlemenin hedefli ölçümü artık kanıt sayılmaz (günlük tarama yeni bulgu yazdı / kapanış hedefi kalmadı). Bitmiş girdi
     * silinir; UÇUŞTAKİ girdi yerinde kalır (geçersiz işaretli) — bitmeden aynı izleme için ikinci iş gönderilmez.
     */
    private void invalidateIntegrityProbe(Long id) {
        if (id == null) return;
        IntegrityProbe p = integrityProbes.get(id);
        if (p == null) return;
        p.invalid().set(true);
        if (p.result().isDone()) integrityProbes.remove(id, p);
    }

    private java.util.concurrent.Executor integrityProbeExecutor() {
        java.util.concurrent.Executor ex = integrityProbeExecutor;
        if (ex != null) return ex;
        synchronized (integrityProbes) {
            if (integrityProbeExecutor == null) {
                java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                        INTEGRITY_PROBE_THREADS, INTEGRITY_PROBE_THREADS, 60, java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(INTEGRITY_PROBE_QUEUE), r -> {
                            Thread t = new Thread(r, "page-integrity-probe-" + n.incrementAndGet());
                            t.setDaemon(true);
                            return t;
                        });
                pool.allowCoreThreadTimeOut(true);
                integrityProbeExecutor = pool;
            }
            return integrityProbeExecutor;
        }
    }

    /** Kapanış: hedefli ölçüm havuzu BEKLEMEDEN kesilir (ortak kapanış bütçesine dokunmaz; sonuç zaten kanıt sayılmaz). */
    private void stopIntegrityProbes() {
        if (integrityProbeExecutor instanceof java.util.concurrent.ExecutorService es) es.shutdownNow();
        integrityProbes.clear();
    }

    private static List<String> stringList(Object v) {
        if (!(v instanceof java.util.Collection<?> c)) return List.of();
        return c.stream().filter(java.util.Objects::nonNull).map(String::valueOf)
                .filter(s -> !s.isBlank()).distinct().limit(INTEGRITY_RECHECK_MAX_PAGES).toList();
    }

    /**
     * Sayfa Bütünlüğü kontrolünün NEDENİ (2026-10-05, hata teşhisi): CONFIG_ERROR → yapılandırma; ana sayfa alınamadı →
     * çekimin istisnasından sınıflandırılmış neden (yoksa HTTP kodu / metin); sayfa geldi ama kaynaklar sorunlu (DEGRADED
     * ya da ok=false) → kırık / zaman aşımı / güvensiz kaynak. Sağlıklı satırda null. Yalnız ÜST VERİ — ok/status zaten
     * belirlendi; asla fırlatmaz.
     */
    static CheckFailure pageFailure(PageCheckerService.PageCheckResult res, String pageStatus, boolean mainUp, boolean ok,
                                    int broken, int timeouts, String url, boolean viaProxy, int timeoutMs) {
        try {
            if (res == null) return null;
            CheckFailure f;
            if ("CONFIG_ERROR".equals(pageStatus)) {
                f = res.failure() != null ? res.failure()
                        : CheckFailure.of(com.sitemonitor.service.failure.CheckFailureReason.CONFIG_ERROR);
            } else if (!mainUp) {
                f = res.failure() != null ? res.failure()
                        : res.httpStatus() != null && res.httpStatus() > 0
                            ? com.sitemonitor.service.failure.CheckFailureClassifier.forHttpStatus(res.httpStatus(), null)
                            : CheckFailure.of(com.sitemonitor.service.failure.CheckFailureClassifier.fromMessage(res.error()));
                f.withIfAbsent("target", com.sitemonitor.service.page.PageFetchCore.hostOf(url))
                        .withIfAbsent("via", viaProxy ? "proxy" : "direct")
                        .withIfAbsent("timeout_ms", timeoutMs)
                        .withIfAbsent("http_status", res.httpStatus());
            } else if ("DEGRADED".equals(pageStatus) || !ok) {
                f = com.sitemonitor.service.failure.CheckFailureClassifier.forPageResources(
                        broken, timeouts, res.mixedContentCount(), res.totalResources());
                if (f != null && res.pagesCrawled() > 1) f.with("pages_crawled", res.pagesCrawled());
            } else {
                return null;
            }
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Sayfa Hızı ölçümünün NEDENİ (2026-10-05): yalnız sayfa alınamadığında (DOWN) ya da yapılandırma hatasında
     * (CONFIG_ERROR) — eşik aşımı (SLOW) bir kesinti değildir, neden yazılmaz. Asla fırlatmaz.
     */
    static CheckFailure pageSpeedFailure(PageSpeedCheckerService.Result res, String url, boolean viaProxy, Integer timeoutMs) {
        try {
            if (res == null || res.reachable()) return null;
            boolean cfg = "CONFIG_ERROR".equals(res.status());
            CheckFailure f = res.failure() != null ? res.failure()
                    : cfg ? CheckFailure.of(com.sitemonitor.service.failure.CheckFailureReason.CONFIG_ERROR)
                    : res.statusCode() != null && res.statusCode() > 0
                        ? com.sitemonitor.service.failure.CheckFailureClassifier.forHttpStatus(res.statusCode(), null)
                        : CheckFailure.of(com.sitemonitor.service.failure.CheckFailureClassifier.fromMessage(res.error()));
            if (!cfg) {
                f.withIfAbsent("target", com.sitemonitor.service.page.PageFetchCore.hostOf(url))
                        .withIfAbsent("via", viaProxy ? "proxy" : "direct")
                        .withIfAbsent("timeout_ms", timeoutMs)
                        .withIfAbsent("http_status", res.statusCode());
            }
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    private static String pageIntegrityDetail(Map<String, Object> r) {
        Object broken = r.getOrDefault("broken_resources", 0);
        Object timeouts = r.getOrDefault("timeout_count", 0);
        Object mixed = r.getOrDefault("mixed_content_count", 0);
        return broken + " kırık, " + timeouts + " zaman aşımı, " + mixed + " mixed content";
    }

    /**
     * Bir sayfa-bütünlüğü kontrolü: motoru çalıştırır, page_checks + page_resource_issues + activity_log yazar.
     * {@code effectiveMode} sık sweep'te "SINGLE_PAGE", günlük crawl'da "SITE_CRAWL" (m.mode'u geçersiz kılar).
     * Döner: {status, main_up, integrity_up, error, http_status, response_ms, broken_resources, mixed_content_count}.
     */
    private Map<String, Object> recheckPage(com.sitemonitor.model.PageMonitor m, boolean manual, String effectiveMode) {
        int timeout = m.getTimeoutMs() != null ? m.getTimeoutMs() : 4000;
        int slow = m.getSlowResourceMs() != null ? m.getSlowResourceMs() : 2000;
        int conc = m.getResourceConcurrency() != null ? m.getResourceConcurrency() : 5;
        int maxCheckSec = appSettings.getInt("site.monitor.page.max-check-seconds", 120);   // wall-clock üst sınır (H1/M1)
        boolean pageViaProxy = viaProxyFor(m.getUrl(), m.getUseProxy());
        PageCheckerService.PageCheckResult res = pageCheckerService.check(
                m.getUrl(), effectiveMode, timeout, slow, conc,
                m.getExcludePatterns(),
                m.getCrawlDepth() != null ? m.getCrawlDepth() : 2,
                m.getCrawlMaxPages() != null ? m.getCrawlMaxPages() : 50,
                maxCheckSec, pageViaProxy);
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok

        // Alarm-uygunluk YALNIZ e-posta geçidi (tabloda her sorun görünür). countsForAlarm: BLOCKED/SLOW hiç,
        // LINK yalnız 404/410 (dış link 5xx/timeout alarm üretmez — Q1), yüklenen alt-kaynak broken/timeout.
        // TIMEOUT, MIXED_CONTENT gibi AYRI kovaya alınır → monitör başına alertTimeout toggle'ı ile geçitlenir.
        boolean alertTimeout = !Boolean.FALSE.equals(m.getAlertTimeout());       // varsayılan true (mevcut davranış)
        // O-b4: bulgunun KAYNAK sayfaları (alarm-uygun sorunların bulunduğu sayfalar, tavanlı) — teyit/kurtarma yeniden
        // ölçümü bulgunun kaynağına bakar (derin crawl bulgusu ana sayfayla "geçici" sayılmasın).
        // E5 (2026-11-12): alarm-uygunluk minBrokenResources eşiğiyle kümülatif karar (varsayılan 1 = eski davranış).
        boolean alarmWorthy = PageCheckerService.resultAlarmWorthy(m, res.issues());
        List<String> problemPages = List.of();
        boolean problemPagesTruncated = false;
        List<PageCheckerService.ResourceIssue> unlistedIssues = List.of();
        if (alarmWorthy) {
            // Bulgu 1/2 (2026-11-13): sayfa başına alarm-uygun sorun sayısı; 5'ten fazla sorunlu sayfa varsa EN ÇOK sorunlu 5
            // sayfa seçilir (teyit ölçümünün eşiği görebilme şansı en yüksek) ve liste "kırpılmış" işaretlenir.
            java.util.LinkedHashMap<String, Integer> perPage = new java.util.LinkedHashMap<>();
            for (PageCheckerService.ResourceIssue i : res.issues()) {
                if (!issueAlarmWorthy(m, i)) continue;
                perPage.merge(integritySourcePage(m, i), 1, Integer::sum);
            }
            problemPages = integrityProblemPages(perPage);
            problemPagesTruncated = perPage.size() > INTEGRITY_RECHECK_MAX_PAGES;
            if (problemPagesTruncated) {
                // İnceleme 2026-11-13 (ORTA 2): listeye GİRMEYEN sayfaların alarm-uygun sorunları — teyit ölçümü onları yeniden
                // ölçemez; açılış kararında taramanın bulgusu olarak sayılır (yalnız bellek içi, alarm bağlamına yazılmaz).
                java.util.Set<String> listed = new java.util.HashSet<>(problemPages);
                unlistedIssues = res.issues().stream().filter(i -> issueAlarmWorthy(m, i))
                        .filter(i -> !listed.contains(integritySourcePage(m, i))).toList();
            }
        }
        boolean mainUp = res.mainReachable();
        boolean integrityUp = !mainUp || !alarmWorthy;   // ana sayfa down iken ayrı bütünlük alarmı üretme

        // KIRIK ve ZAMAN AŞIMI artık AYRI sayaçlar (2026-08-04) — çıkarma matematiği yok.
        // Toggle KAPALI iken timeout'lar "Bozulmuş" durumundan düşer (tabloda/sayaçta yine görünürler).
        int brokenCount  = res.brokenResources();
        int timeoutCount = res.timeoutResources();
        String pageStatus = res.status();
        if (!alertTimeout && timeoutCount > 0
                && mainUp && brokenCount == 0 && res.mixedContentCount() == 0) pageStatus = "OK";

        String ts = ISO.format(Instant.now());
        PageCheck pageWritten = null;
        try {
            PageCheck pc = new PageCheck();
            pc.setMonitorId(m.getId());
            pc.setOk(mainUp && !alarmWorthy);
            pc.setStatus(pageStatus);
            pc.setHttpStatus(res.httpStatus());
            pc.setResponseMs(res.responseMs());
            pc.setTotalResources(res.totalResources());
            pc.setBrokenResources(brokenCount);
            pc.setTimeoutCount(timeoutCount);
            pc.setMixedContentCount(res.mixedContentCount());
            pc.setPagesCrawled(res.pagesCrawled());
            pc.setContentHash(res.contentHash());
            pc.setBodyBytes(res.bodyBytes());
            pc.setError(res.error());
            pc.setCheckedAt(ts);
            // Hata teşhisi (2026-10-05): DOWN / CONFIG_ERROR / DEGRADED satırın nedeni — ok/status yukarıdaki gibi.
            CheckFailure pf = pageFailure(res, pageStatus, mainUp, mainUp && !alarmWorthy, brokenCount, timeoutCount,
                    m.getUrl(), pageViaProxy, timeout);
            if (pf != null) {
                pc.setFailureReason(pf.code());
                pc.setFailureDetail(pf.json());
            }
            // H paketi (2026-11-26, rapor B2): elle tetik ve teyit / kurtarma satırı erişilebilirliğe girmez — yalnız TRUE yazılır
            if (manual) pc.setManual(Boolean.TRUE);
            pc.setRecheck(CheckRunContext.recheckFlag());
            pc.setInMaintenance(maintenanceMark(m.getUrl()));   // R1: planlı bakım işareti
            PageCheck savedPc = pageCheckRepo.save(pc);
            pageWritten = savedPc != null ? savedPc : pc;
            if (!res.issues().isEmpty()) {
                List<PageResourceIssue> rows = new ArrayList<>();
                for (PageCheckerService.ResourceIssue i : res.issues()) {
                    PageResourceIssue row = new PageResourceIssue();
                    row.setCheckId(pc.getId());
                    row.setMonitorId(m.getId());
                    row.setResourceUrl(i.resourceUrl());
                    row.setResourceType(i.resourceType());
                    row.setSourcePage(i.sourcePage());
                    row.setIssueType(i.issueType());
                    row.setFirstParty(i.firstParty());
                    row.setHttpStatus(i.httpStatus());
                    row.setDurationMs(i.durationMs());
                    row.setCheckedAt(ts);
                    rows.add(row);
                }
                pageResourceIssueRepo.saveAll(rows);
            }
        } catch (Exception e) {
            log.warn("Sayfa kaydı yazılamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }

        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("status", pageStatus);
        activity.put("ok", mainUp && !alarmWorthy);
        activity.put("http_status", res.httpStatus());
        activity.put("response_ms", res.responseMs());
        activity.put("total_resources", res.totalResources());
        activity.put("broken_resources", brokenCount);
        activity.put("timeout_count", timeoutCount);
        activity.put("mixed_content_count", res.mixedContentCount());
        activity.put("pages_crawled", res.pagesCrawled());
        if (res.error() != null) activity.put("error", res.error());
        activityLog.recordCheck(ActivityLogService.PAGE, m.getId(), m.getName(),
                m.getUrl(), m.getTeamId(), manual, manual ? "manual" : "scheduler", activity,
                ActivityLogService.refs(pageWritten));

        // E-posta "Sorunlu Kaynaklar" bölümü için ilk ≤10 sorun. Toggle KAPALI iken timeout satırları listede öne
        // çıkmasın (shownIssues'ten çıkar). İki biçim: problem_resources (okunaklı, geriye-uyum) + problem_rows
        // (tab-delimited "tür\tURL\tHTTP" — EmailTemplateBuilder hizalı tablo kurar; tab URL'de asla geçmez).
        List<PageCheckerService.ResourceIssue> shownIssues = alertTimeout ? res.issues()
                : res.issues().stream().filter(i -> !"TIMEOUT".equals(i.issueType())).toList();
        // Bulgu 6 (2026-11-13): alarmı TETİKLEYEN kaynaklar öne (sıra kararlı) — ilk 10 satırı yavaş / belirsiz kaynaklar
        // doldurup asıl kırık kaynağı "+N daha"nın arkasına itmesin.
        shownIssues = shownIssues.stream()
                .sorted(java.util.Comparator.comparingInt((PageCheckerService.ResourceIssue i) -> issueAlarmWorthy(m, i) ? 0 : 1))
                .toList();
        final int PROBLEM_LIMIT = 10;
        String problemList = null, problemRows = null;
        int problemTotal = shownIssues.size();
        if (!shownIssues.isEmpty()) {
            StringBuilder probs = new StringBuilder();
            StringBuilder rows = new StringBuilder();
            int shown = 0;
            for (PageCheckerService.ResourceIssue i : shownIssues) {
                if (shown >= PROBLEM_LIMIT) { probs.append("… +").append(problemTotal - shown).append(" daha"); break; }
                String http = i.httpStatus() != null ? String.valueOf(i.httpStatus()) : "";
                probs.append(i.issueType()).append(" · ").append(i.resourceUrl());
                if (!http.isEmpty()) probs.append(" (HTTP ").append(http).append(')');
                probs.append('\n');
                rows.append(i.issueType()).append('\t').append(i.resourceUrl()).append('\t').append(http).append('\n');
                shown++;
            }
            problemList = probs.toString().trim();
            problemRows = rows.toString().trim();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", pageStatus);
        out.put("main_up", mainUp);
        out.put("integrity_up", integrityUp);
        out.put("check_mode", effectiveMode);   // D-7: bütünlük hükmünün kapsamı (SINGLE_PAGE ana sayfa / SITE_CRAWL site)
        // Yapılandırma hatası (şemasız/host'suz URL): kontrol kaydı + hata mesajı yazılır ama ALARM AÇILMAZ
        // (addPageSweepItems bu bayrakla up=true üretir) — kesinti değil, düzeltmesi kullanıcı elindedir.
        if ("CONFIG_ERROR".equals(res.status())) out.put("config_error", true);
        out.put("error", res.error());
        out.put("http_status", res.httpStatus());
        out.put("response_ms", res.responseMs());
        out.put("broken_resources", brokenCount);
        out.put("timeout_count", timeoutCount);
        out.put("mixed_content_count", res.mixedContentCount());
        if (problemList != null) out.put("problem_resources", problemList);
        if (problemRows != null) { out.put("problem_rows", problemRows); out.put("problem_total", problemTotal); }
        if (mainUp && !problemPages.isEmpty()) {
            out.put("problem_pages", new ArrayList<>(problemPages));
            if (problemPagesTruncated) {
                out.put("problem_pages_truncated", true);
                if (!unlistedIssues.isEmpty()) out.put(INTEGRITY_UNLISTED_ISSUES, unlistedIssues);
            }
        }
        return out;
    }

    /** Sorunun KAYNAK sayfası (sayfa başına sayım ve listeye girme kararı için tek kural). */
    private static String integritySourcePage(com.sitemonitor.model.PageMonitor m, PageCheckerService.ResourceIssue i) {
        return i.sourcePage() != null && !i.sourcePage().isBlank() ? i.sourcePage() : m.getUrl();
    }

    /**
     * İnceleme 2026-11-13 (ORTA 2): kırpılmış listede teyit ölçümünün göremeyeceği (listeye girmeyen sayfalardaki) alarm-uygun
     * tarama bulguları — yalnız günlük taramanın BELLEK İÇİ sonucunda (lider; dağıtık işe ve alarm bağlamına girmez).
     */
    static final String INTEGRITY_UNLISTED_ISSUES = "integrity_unlisted_issues";

    private static List<PageCheckerService.ResourceIssue> unlistedIssuesOf(Map<String, Object> r) {
        if (!(r.get(INTEGRITY_UNLISTED_ISSUES) instanceof java.util.Collection<?> c)) return List.of();
        return c.stream().filter(PageCheckerService.ResourceIssue.class::isInstance)
                .map(PageCheckerService.ResourceIssue.class::cast).toList();
    }

    /** O-b4: bir bütünlük bulgusunun teyit/kurtarma yeniden ölçümünde bakılan AZAMİ kaynak sayfa (tek pod maliyet tavanı). */
    static final int INTEGRITY_RECHECK_MAX_PAGES = 5;

    /**
     * Bulgu 1/2 (2026-11-13): sorunlu sayfa listesi — en çok {@link #INTEGRITY_RECHECK_MAX_PAGES} sayfa. Tavanı aşarsa EN ÇOK
     * alarm-uygun sorun taşıyan sayfalar seçilir (eşit sayıda ilk görülen önce), seçilenler ilk görülme sırasıyla döner.
     */
    static List<String> integrityProblemPages(java.util.LinkedHashMap<String, Integer> perPage) {
        if (perPage == null || perPage.isEmpty()) return List.of();
        if (perPage.size() <= INTEGRITY_RECHECK_MAX_PAGES) return new ArrayList<>(perPage.keySet());
        java.util.Set<String> keep = perPage.keySet().stream()
                .sorted(java.util.Comparator.comparingInt((String p) -> perPage.get(p)).reversed())   // kararlı: eşitte ilk görülen
                .limit(INTEGRITY_RECHECK_MAX_PAGES)
                .collect(java.util.stream.Collectors.toSet());
        return perPage.keySet().stream().filter(keep::contains).toList();
    }

    /**
     * Tek sorun alarm-uygun mu? countsForAlarm (BLOCKED/SLOW hiç; LINK yalnız 404/410; alt-kaynak broken/timeout) + izleme
     * anahtarları: MIXED_CONTENT alertMixedContent (varsayılan açık), TIMEOUT alertTimeout (varsayılan açık), üçüncü taraf
     * yalnız alertThirdParty ile. Tam tur ({@link #recheckPage}) ve kaynak yeniden ölçümü ({@link #recheckIntegrityPages})
     * AYNI kuralı kullanır.
     */
    private static boolean issueAlarmWorthy(com.sitemonitor.model.PageMonitor m, PageCheckerService.ResourceIssue i) {
        // Kural tek kopya (2026-10-05): uçtan uca tanılama da aynısını okur.
        return PageCheckerService.issueAlarmWorthy(m, i);
    }

    /**
     * O-b4 (2026-09-29): SITE_CRAWL bulgusunun KAYNAK sayfalarını yeniden ölçer — teyit ve kurtarma kanıtı bulgunun
     * geldiği yerden alınır. Eskiden derin bulgu (ör. /urunler sayfasındaki kırık görsel) teyit zincirinde yalnız ANA
     * sayfayla yeniden ölçülüyor, ana sayfa temiz olduğundan "geçici dalgalanma" sayılıyor ve alarm HİÇ açılmıyordu.
     *
     * <p>Kaydetmez (page_checks / etkinlik yazmaz — kısmi ölçüm izlemenin son kontrol satırını bozmasın). En fazla
     * {@link #INTEGRITY_RECHECK_MAX_PAGES} sayfa, her biri SINGLE_PAGE (sayfa + kaynakları), izlemenin zaman aşımı ve
     * wall-clock tavanıyla. Hüküm: herhangi bir sayfada alarm-uygun sorun → "down"; hepsi ölçüldü ve temiz → "up";
     * sayfa kaldırıldıysa (404/410) o kaynağın bulgusu artık sunulmuyor → temiz sayılır; ölçülemeyen sayfa (zaman aşımı,
     * 5xx, engelli) varsa ve sorun bulunmadıysa → "skipped" (ölçülemedi ≠ sağlıklı).
     *
     * <p>Bulgu 2 (2026-11-13): sorunlar kaynak adresiyle TEKİLLEŞTİRİLİR — derin tarama da kaynağı site genelinde bir kez
     * sayar; ortak şablon kaynağı her sayfada ayrı sayılınca tek kırık kaynakla eşik aşılıyor, kurtarma "down" kalıyordu.
     *
     * <p>İnceleme 2026-11-13 (ORTA 2): {@code unlisted} = kırpılmış listede (taramada 5'ten fazla sorunlu sayfa) teyidin
     * yeniden ölçemediği sayfaların TARAMA bulguları. Yalnız AÇILIŞ teyidinde verilir ve yeniden ölçülen sorunlara (adresle
     * tekil) eklenir: toplam eşiği aşıyorsa "down" — eskiden eşik en sorunlu 5 sayfanın toplamından büyükse ya da ilk 5 sayfa
     * düzelip 6.+ bozuk kaldıysa teyit "skipped" deyip zinciri iptal ediyor, alarm her gün yeniden HİÇ açılmıyordu. Ölçülmeyen
     * sayfalar kötümser sayıldığı hâlde eşik tutmuyorsa bulgu artık geçerli değildir → "up" (geçici). KAPANIŞ tarafında
     * kullanılmaz (boş liste): kırpılmış listenin temizliği sağlığı kanıtlamaz; kapanış temiz günlük taramaya kalır (D-7).
     */
    private Map<String, Object> recheckIntegrityPages(com.sitemonitor.model.PageMonitor m, List<String> pages,
                                                      java.util.Collection<PageCheckerService.ResourceIssue> unlisted) {
        int timeout = m.getTimeoutMs() != null ? m.getTimeoutMs() : 4000;
        int slow = m.getSlowResourceMs() != null ? m.getSlowResourceMs() : 2000;
        int conc = m.getResourceConcurrency() != null ? m.getResourceConcurrency() : 5;
        int maxCheckSec = appSettings.getInt("site.monitor.page.max-check-seconds", 120);
        int unmeasured = 0;
        // E5: eşik (minBrokenResources) kümülatif uygulanır → sayfa sayfa kısa-devre YOK, tüm sorunlar toplanır.
        java.util.LinkedHashMap<String, PageCheckerService.ResourceIssue> found = new java.util.LinkedHashMap<>();
        java.util.Set<String> remeasuredClean = new java.util.HashSet<>();   // listedeki sayfalarda yüklenip TEMİZ çıkanlar
        for (String page : pages.stream().filter(java.util.Objects::nonNull).distinct()
                .limit(INTEGRITY_RECHECK_MAX_PAGES).toList()) {
            PageCheckerService.PageCheckResult res = pageCheckerService.check(
                    page, "SINGLE_PAGE", timeout, slow, conc, m.getExcludePatterns(),
                    0, 1, maxCheckSec, viaProxyFor(page, m.getUseProxy()));
            if (res == null || "CONFIG_ERROR".equals(res.status())) { unmeasured++; continue; }
            if (!res.mainReachable()) {
                Integer hs = res.httpStatus();
                if (hs == null || (hs != 404 && hs != 410)) unmeasured++;   // 404/410 = kaynak sayfa kaldırıldı
                continue;
            }
            for (PageCheckerService.ResourceIssue i : res.issues()) {
                found.putIfAbsent(i.resourceUrl() != null ? i.resourceUrl() : "", i);   // site genelinde tekil (tarama gibi)
            }
            remeasuredClean.addAll(res.cleanResources());
        }
        int remeasured = found.size();
        if (unlisted != null) {
            for (PageCheckerService.ResourceIssue i : unlisted) {
                if (i == null) continue;
                String key = i.resourceUrl() != null ? i.resourceUrl() : "";
                // Gerileme taraması 2026-11-13 (bulgu 1): tarama paylaşılan kaynağı İLK görüldüğü (listeye girmeyen) sayfaya
                // atfeder. Aynı adres listedeki bir sayfada yeniden ölçülüp TEMİZ yüklendiyse taramanın bayat kopyası artık
                // kanıt değildir → sayılmaz. Yeniden ölçülmeyen adresin sorunu ise kötümser sayılmaya devam eder.
                if (remeasuredClean.contains(key)) continue;
                found.putIfAbsent(key, i);   // yeniden ölçülen kazanır
            }
        }
        if (PageCheckerService.resultAlarmWorthy(m, found.values()))
            return Map.of("status", "down", "error", found.size() > remeasured
                    ? "kaynak sayfalarda sorun sürüyor (yeniden ölçülemeyen sayfaların tarama bulgusu dahil)"
                    : "kaynak sayfalarda sorun sürüyor");
        return unmeasured > 0 ? Map.of("status", "skipped", "error", unmeasured + " kaynak sayfa ölçülemedi")
                              : Map.of("status", "up");
    }

    /** Manuel tetik (controller) — H1: DAİMA SINGLE_PAGE. Inline SITE_CRAWL request thread'ini dakikalarca
     *  tutup Tomcat worker'larını tüketebilir; derin crawl yalnız günlük runPageCrawls akışında koşar. */
    public Map<String, Object> triggerPageCheck(com.sitemonitor.model.PageMonitor m) {
        return recheckPage(m, true, "SINGLE_PAGE");
    }

    // ── Sayfa Hızı sweep ────────────────────────────────────────────────────────────────────
    // Aralık tabanı 5 dk olduğu için sweep dakikada bir uyanıp yalnız vakti gelenleri ölçer (checkDue).
    @Scheduled(fixedDelayString = PAGESPEED_SWEEP_TICK, initialDelayString = "120000")
    public void runPageSpeedChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.pagespeed.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!tryAcquireSchedulerLock("pagespeed-sweep", sweepLockTtlMinutes)) {
            logSkip("Sayfa hızı sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try { runPageSpeedChecksLocked(); }
        finally { releaseSchedulerLock("pagespeed-sweep"); }
    }

    private void runPageSpeedChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED)) { runPageSpeedDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<com.sitemonitor.model.PageSpeedMonitor> monitors = pageSpeedMonitorRepo.findByActiveTrue();
        if (orphanCleanupDue("pagespeed")) cleanupOrphanPageSpeedAlerts();   // R3-3 B: ayrıştırıldı
        if (monitors.isEmpty()) return;
        int checked = 0;
        // İKİ BAĞIMSIZ alarm tipi: DOWN (sayfa hiç alınamadı — kesinti) + SLOW (eşik aşıldı — kesinti DEĞİL).
        // Ayrı sweep listeleri şart: aynı listeye konsalardı yavaş sayfa uptime'ı düşürürdü.
        List<MonitoringOutageService.SweepItem> downSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        List<Map.Entry<com.sitemonitor.model.PageSpeedMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        Set<java.time.LocalDate> holidays = null;   // Sayfa Hızı 2. sürüm madde 14: yalnız zamanlamalı izleme varken okunur
        for (com.sitemonitor.model.PageSpeedMonitor m : monitors) {
            boolean due;
            if (ScriptedSchedule.hasPlan(m)) {   // pencere / yasak / tatil / cron → plan (sentetik izlemenin kuralı)
                if (holidays == null) holidays = dbQueryHolidays();
                due = pageSpeedPlanDue(m.getId(), ScriptedSchedule.specOf(m), m.getNextRunAt(), holidays, true);
            } else {
                due = classicCheckDue("pagespeed", m.getId(), pageSpeedDueInterval(m.getIntervalSeconds()));   // R3-3 B: ortak kural (R3-3 FX)
            }
            if (!due) continue;
            started.add(Map.entry(m, startNetworkCheck(() -> recheckPageSpeed(m, false))));
        }
        for (var entry : started) {
            com.sitemonitor.model.PageSpeedMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                baselinePageSpeedScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider)
                addPageSpeedSweepItems(m, r, downSweep, slowSweep);
                checked++;
            } catch (Exception e) {
                log.warn("Sayfa hızı ölçümü başarısız {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        feedPageSpeedSweep(downSweep, slowSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Sayfa hızı ölçümleri tamam: {} izleme", checked);
    }

    // ── R3-3 B pagespeed (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ─────────────────────────────────

    /** Öksüz sayfa hızı alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanPageSpeedAlerts() {
        try {
            java.util.Set<String> existingUrls = new java.util.HashSet<>(pageSpeedMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedPageSpeedAlerts(existingUrls);
        } catch (Exception e) {
            log.warn("Öksüz sayfa hızı alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Sayfa hızının vade aralığı (sn): ayarlı aralık türün alt / üst sınırına kırpılır (klasik ve gönderici ortak). */
    static int pageSpeedDueInterval(Integer intervalSeconds) {
        return com.sitemonitor.service.page.PageSpeedRules.clampInterval(intervalSeconds);
    }

    /** Sayfa hızı alarm pipeline'ı (DOWN önce, SLOW sonra; klasik sıra). */
    private void feedPageSpeedSweep(List<MonitoringOutageService.SweepItem> downSweep,
                                    List<MonitoringOutageService.SweepItem> slowSweep) {
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGESPEED_DOWN, downSweep); }
        catch (Exception e) { log.warn("Sayfa hızı DOWN işlenemedi: {}", e.getMessage(), e); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_PAGESPEED_SLOW, slowSweep); }
        catch (Exception e) { log.warn("Sayfa hızı SLOW işlenemedi: {}", e.getMessage(), e); }
    }

    /** Dağıtık kipte sayfa hızı taramasının LİDER görevi: öksüz alarm temizliği (5 dk'da bir). */
    private void runPageSpeedDuties() {
        if (orphanCleanupDue("pagespeed")) cleanupOrphanPageSpeedAlerts();
    }
    // ── /R3-3 B pagespeed ────────────────────────────────────────────────────────────────────────────────────────────

    private void addPageSpeedSweepItems(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> r,
                                        List<MonitoringOutageService.SweepItem> downSweep,
                                        List<MonitoringOutageService.SweepItem> slowSweep) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        ctx.put("pagespeed_status", r.get("status"));
        for (String k : new String[]{"response_ms", "ttfb_ms", "total_bytes", "request_count",
                "http_status", "bytes_truncated"}) {
            if (r.get(k) != null) ctx.put(k, r.get(k));
        }
        if (r.get("breached") != null) ctx.put("breached_metrics", r.get("breached"));
        if (r.get("heavy_rows") != null) { ctx.put("heavy_rows", r.get("heavy_rows")); ctx.put("heavy_total", r.get("heavy_total")); }
        // Sayfa Hızı alarm postası (2026-11-14, madde 1): eşik tablosu + faz süreleri + ölçümün kısmi olduğu. Anahtarlar
        // "ps_" önekli — anlık görüntü listesine (RESOLVED_CONTEXT_KEYS) başka türlerin bağlamına dokunmadan girsin.
        if (r.get(PS_THRESHOLDS) != null) ctx.put(PS_THRESHOLDS, r.get(PS_THRESHOLDS));
        String phases = pageSpeedPhasesText(r);
        if (phases != null) ctx.put(PS_PHASES, phases);
        if (Boolean.TRUE.equals(r.get("time_truncated")) || Boolean.TRUE.equals(r.get("capped"))
                || Boolean.TRUE.equals(r.get("bytes_truncated"))) ctx.put(PS_PARTIAL, true);

        // Yapılandırma hatası (URL'de host yok) kesinti DEĞİL → sentetik "up" item: alarm açılmaz,
        // teyit zinciri başlamaz, askıda kalmış eski alarm varsa sessizce kapanır.
        boolean cfgError = Boolean.TRUE.equals(r.get("config_error"));
        boolean up = cfgError || Boolean.TRUE.equals(r.get("reachable"));
        boolean withinThresholds = cfgError || !up || Boolean.TRUE.equals(r.get("within_thresholds"));
        String err = cfgError ? null : (String) r.get("error");
        if (cfgError) ctx.put(MonitoringOutageService.CTX_CONFIG_ERROR, true);   // D-A3-6: asılı alarm SESSİZ kapanır

        downSweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PAGESPEED_DOWN, m.getUrl(), "sayfa hızı",
                up, err, chanCtx(new LinkedHashMap<>(ctx), m),
                () -> { Map<String, Object> p = recheckPageSpeed(m, false, true);
                        return Map.of("status", Boolean.TRUE.equals(p.get("config_error"))
                                || Boolean.TRUE.equals(p.get("reachable")) ? "up" : "down"); }));

        // Taban çizgisi AÇIK → öğrenen bant YALNIZ yükleme süresi eşiğinin yerini alır (2026-11-14, madde 3); TTFB / boyut / istek /
        // tür bütçeleri / asgari boyut eşikleri alarm üretmeye DEVAM eder — tek SLOW kalemi, ihlal delili hepsini sayar.
        // Eskiden bant açılınca diğer eşikler sessizce susuyordu (izleme yalnız yükleme süresine bakıyordu).
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON))) {
            MonitoringOutageService.SweepItem bi = pageSpeedBaselineSlowItem(m, r, ctx);
            if (bi != null) slowSweep.add(bi);
            return;
        }
        // Sayfa alınamıyorken AYRI bir yavaşlık alarmı üretme: çökmüş bir sayfayı "yavaş" diye ikinci kez raporlamak
        // gürültüdür. D-7 (2026-09-29): ama "alınamadı" SAĞLIKLI da DEĞİLDİR — eskiden SLOW kalemi "up" sayılıp açık
        // yavaşlık alarmını sayfa çökükken "ÇÖZÜLDÜ" diye kapatıyordu. Artık ölçüm yoksa kalem ÜRETİLMEZ; yeniden ölçüm
        // "skipped" döner. Yapılandırma hatası sentetik "up" ile asılı alarmı kapatmaya devam eder.
        if (!cfgError && !up) return;
        // Kısmi ölçüm (inceleme B1): ihlal kanıtlanmadı ama tanımlı bir eşik kararsız (alt sınır eşiğin altında, TTFB
        // ölçülemedi) → "eşik içinde" DENEMEZ; kalem ÜRETİLMEZ (D-7 deseni) — açık bayt-bütçesi alarmı gerçek boyut
        // bilinmezken sahte "ÇÖZÜLDÜ" ile kapanmasın. Kanıtlı bir ihlal varsa kalem yine "down"dur.
        if (!cfgError && withinThresholds && !pageSpeedUndecided(r, false).isEmpty()) return;
        String slowDetail = pageSpeedBreachDetail(r);
        Map<String, Object> slowCtx = new LinkedHashMap<>(ctx);
        slowCtx.put("detail", slowDetail);
        slowSweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_PAGESPEED_SLOW, m.getUrl(), slowDetail,
                withinThresholds, withinThresholds ? null : slowDetail, chanCtx(slowCtx, m),
                () -> pageSpeedSlowRecheck(recheckPageSpeed(m, false, true))));
    }

    /**
     * Sabit eşikli SLOW teyit / kurtarma kararı (inceleme B1): yapılandırma hatası → up; sayfa alınamadı → skipped (D-7);
     * kanıtlı ihlal → down; ihlal yok ama kararsız eşik var → skipped (kanıt yok — "up" deyip alarmı kapatmaz); aksi up.
     */
    static Map<String, Object> pageSpeedSlowRecheck(Map<String, Object> p) {
        if (Boolean.TRUE.equals(p.get("config_error"))) return Map.of("status", "up");
        if (!Boolean.TRUE.equals(p.get("reachable"))) return Map.of("status", "skipped");
        if (!Boolean.TRUE.equals(p.get("within_thresholds"))) return Map.of("status", "down");
        return Map.of("status", pageSpeedUndecided(p, false).isEmpty() ? "up" : "skipped");
    }

    /** Ölçümün kararsız eşikleri ({@code undecided}); {@code bandMode}: taban çizgisi açık → yükleme eşiği bandındır, atlanır. */
    static List<String> pageSpeedUndecided(Map<String, Object> r, boolean bandMode) {
        List<String> out = new ArrayList<>();
        if (r != null && r.get("undecided") instanceof List<?> list) {
            for (Object o : list) {
                String k = String.valueOf(o);
                if (bandMode && com.sitemonitor.service.page.PageSpeedRules.BREACH_LOAD.equals(k)) continue;
                out.add(k);
            }
        }
        return out;
    }

    /** Aşılan eşikleri okunur tek satıra çevirir (e-posta konusu ve alarm detayı). */
    private static String pageSpeedBreachDetail(Map<String, Object> r) {
        Object breached = r.get("breached");
        if (!(breached instanceof List<?> list) || list.isEmpty()) return "eşikler içinde";
        List<String> keys = new ArrayList<>();
        for (Object b : list) keys.add(String.valueOf(b));
        return pageSpeedBreachText(r, keys, false) + " eşiği aştı";
    }

    /** Anahtar listesi → "yükleme 5300 ms · TTFB 800 ms · JS 900 KB" (alt sınır "≥" ile). {@code band}: yükleme bant kararıyla. */
    private static String pageSpeedBreachText(Map<String, Object> r, List<String> keys, boolean band) {
        boolean lower = Boolean.TRUE.equals(r.get("bytes_truncated")) || Boolean.TRUE.equals(r.get("time_truncated"))
                || Boolean.TRUE.equals(r.get("capped"));
        String ge = lower ? "≥ " : "";
        List<String> parts = new ArrayList<>();
        for (String k : keys) {
            switch (k) {
                case "LOAD" -> parts.add("yükleme " + r.getOrDefault("response_ms", "?") + " ms" + (band ? " dinamik tabanın dışında" : ""));
                case "TTFB" -> parts.add("TTFB " + r.getOrDefault("ttfb_ms", "?") + " ms");
                // Kırpılmış ölçümde rakam alt sınırdır; e-postada da "≥" ile gösterilir ki
                // alarmı okuyan kişi eksik bir sayıya bakıp yanlış karar vermesin.
                // "≥" TEK kural (inceleme B6c): bayt / süre / kaynak tavanı — PageSpeedRules.lowerBoundFor ile aynı.
                case "SIZE" -> parts.add("boyut " + ge + kb(r.get("total_bytes")) + " KB");
                case "REQUESTS" -> parts.add(r.getOrDefault("request_count", "?") + " istek");
                case "MINSIZE" -> parts.add("boyut " + kb(r.get("total_bytes")) + " KB (beklenenden küçük)");
                case "JS" -> parts.add("JS " + ge + kb(r.get("js_bytes")) + " KB");
                case "IMG" -> parts.add("görsel " + ge + kb(r.get("img_bytes")) + " KB");
                case "FONT" -> parts.add("yazı tipi " + ge + kb(r.get("font_bytes")) + " KB");
                case "THIRD" -> parts.add("üçüncü taraf " + ge + kb(r.get("third_party_bytes")) + " KB");
                // Büyüme (2026-11-15): önceki haftanın medyanına göre
                case "GROWSIZE" -> parts.add("boyut " + ge + kb(r.get("total_bytes")) + " KB (önceki hafta medyanı "
                        + kb(r.get("growth_median_bytes")) + " KB" + growthPctText(r.get("total_bytes"), r.get("growth_median_bytes")) + ")");
                case "GROWREQ" -> parts.add(r.getOrDefault("request_count", "?") + " istek (önceki hafta medyanı "
                        + r.getOrDefault("growth_median_requests", "?") + growthPctText(r.get("request_count"), r.get("growth_median_requests")) + ")");
                case "SIZEBAND" -> parts.add("boyut " + ge + kb(r.get("total_bytes")) + " KB öğrenilen bandın üstünde");
                default -> parts.add(k);
            }
        }
        return String.join(" · ", parts);
    }

    /** Alarm bağlamı anahtarları (Sayfa Hızı postası, 2026-11-14) — EscalationService.RESOLVED_CONTEXT_KEYS'te. */
    static final String PS_THRESHOLDS = "ps_thresholds";
    static final String PS_PHASES = "ps_phases";
    static final String PS_PARTIAL = "ps_partial";

    /**
     * Faz süreleri TSV ({@code ad\tms}, ölçülen fazlar): dns / connect / tls / server faz probunun SON adımından (taze
     * bağlantı, izlemenin koşullarıyla; server = TTFB), download = HTML gövdesinin GERÇEK istekte inmesi ({@code download_ms}).
     * Hiçbiri yoksa null.
     */
    static String pageSpeedPhasesText(Map<String, Object> r) {
        StringBuilder sb = new StringBuilder();
        for (String[] p : new String[][]{{"dns", "dns_ms"}, {"connect", "connect_ms"}, {"tls", "tls_ms"}, {"server", "server_ms"}}) {
            if (r.get(p[1]) instanceof Number n) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(p[0]).append('\t').append(n.longValue());
            }
        }
        // İndirme fazı = GERÇEK istekte HTML gövdesinin inme süresi (download_ms; inceleme B6d — eskiden html_ms − ttfb_ms
        // farkı SSRF kapısının DNS süresini de taşıyordu ve TTFB artık başka bir bağlantıdan ölçülüyor).
        if (r.get("download_ms") instanceof Number dl) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("download").append('\t').append(dl.longValue());
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** Yükleme DIŞINDAKİ aşılan eşikler (taban çizgisi açıkken yükleme eşiğinin yerini bant alır — madde 3). */
    private static List<String> pageSpeedNonLoadBreaches(Map<String, Object> r) {
        List<String> out = new ArrayList<>();
        if (r.get("breached") instanceof List<?> list) {
            for (Object b : list) {
                String k = String.valueOf(b);
                if (!com.sitemonitor.service.page.PageSpeedRules.BREACH_LOAD.equals(k)) out.add(k);
            }
        }
        return out;
    }

    /**
     * Bant kipinde eşik tablosu (inceleme B6a): SABİT yükleme satırı DÜŞER (bant kipinde sebep olamaz); {@code band} doluysa
     * (bant değerlendirildi) en başa {@code BAND\talt|üst|yön\tölçülen\tihlal\t0} satırı gelir. Kalan satır yoksa null.
     */
    static String pageSpeedBandTable(String table, String band, Object value, boolean bandSlow) {
        StringBuilder sb = new StringBuilder();
        if (band != null) {
            sb.append("BAND").append('\t').append(band)
              .append('\t').append(value instanceof Number v ? String.valueOf(v.longValue()) : "")
              .append('\t').append(bandSlow ? '1' : '0').append('\t').append('0');
        }
        if (table != null) {
            for (String line : table.split("\n")) {
                if (line.isBlank() || line.startsWith("LOAD\t")) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** " +25 %" — şimdiki değerin medyana göre büyümesi (aşağı yuvarlı); hesaplanamıyorsa boş. */
    static String growthPctText(Object now, Object median) {
        if (!(now instanceof Number n) || !(median instanceof Number md) || md.longValue() <= 0) return "";
        long pct = Math.floorDiv((n.longValue() - md.longValue()) * 100L, md.longValue());
        return ", " + (pct >= 0 ? "+" : "") + pct + " %";
    }

    /**
     * Büyüme referansının geçmişi (2026-11-15, madde 13): önceki 7 günün ({@code now − 7 gün, now]}) TAM (sayfa alındı, kaynak /
     * bayt / süre tavanına takılmadı), aynı KİPTEKİ ({@code extended}), ZAMANLANMIŞ (elle / teyit değil) ölçümleri — yeniden
     * eskiye. Tek sınırlı sorgu ({@link com.sitemonitor.service.page.PageSpeedRules#GROWTH_READ_LIMIT}, 5 sn zaman aşımı); hata
     * → null (BİLİNMİYOR; WARN saatte bir).
     */
    List<com.sitemonitor.service.page.PageSpeedRules.GrowthSample> pageSpeedGrowthSamples(Long monitorId, boolean extended) {
        GrowthRead r = pageSpeedGrowthRead(monitorId, extended, null);
        return r == null ? null : r.samples();
    }

    /**
     * Büyüme referansı okuması: örnekler + okuma sınıra takılmadı mı ({@code complete} — bant kontrollü uyumu için) + pencere
     * TAM 7 günü mü kapsadı ({@code fullWindow}: tamamlandı ve başı {@code growth_since} ile kısalmadı — inceleme 2026-11-17;
     * {@link com.sitemonitor.service.page.PageSpeedRules.Growth#notComparable}).
     */
    record GrowthRead(List<com.sitemonitor.service.page.PageSpeedRules.GrowthSample> samples, boolean complete, boolean fullWindow) {
        GrowthRead(List<com.sitemonitor.service.page.PageSpeedRules.GrowthSample> samples, boolean complete) {
            this(samples, complete, false);
        }
    }

    /**
     * Pencerenin başı (inceleme 2026-11-15): {@code max(şimdi − 7 gün, growthSince)} — ölçüm TANIMI değişince (URL, kip, hariç
     * tutma, UA, başlıklar, kimlik) eski tanımın ölçümleri yeni tanımın referansı olmaz. ISO metinleri aynı biçimde (sözlük
     * sırası = zaman sırası).
     */
    static String growthWindowStart(Instant now, String growthSince) {
        String weekAgo = ISO.format(now.minusMillis(com.sitemonitor.service.page.PageSpeedRules.GROWTH_WINDOW_MS));
        return growthSince != null && growthSince.compareTo(weekAgo) > 0 ? growthSince : weekAgo;
    }

    GrowthRead pageSpeedGrowthRead(Long monitorId, boolean extended, String growthSince) {
        if (pageSpeedCheckRepo == null || monitorId == null) return null;
        Instant now = Instant.now();
        try {
            int limit = com.sitemonitor.service.page.PageSpeedRules.GROWTH_READ_LIMIT;
            String from = growthWindowStart(now, growthSince);
            List<Object[]> rows = pageSpeedCheckRepo.growthWindow(monitorId, from, ISO.format(now), limit);
            boolean complete = rows == null || rows.size() < limit;
            // Tam pencere: okuma sınıra takılmadı VE baş tanım değişimiyle kısalmadı (önceki 7 günün tamamı okundu)
            String weekAgo = ISO.format(now.minusMillis(com.sitemonitor.service.page.PageSpeedRules.GROWTH_WINDOW_MS));
            boolean fullWindow = complete && (growthSince == null || growthSince.compareTo(weekAgo) <= 0);
            return new GrowthRead(pageSpeedGrowthSamplesOf(rows, extended), complete, fullWindow);
        } catch (Exception e) {
            long t = System.currentTimeMillis();
            if (t - lastGrowthWarnMs > 3_600_000L) {
                lastGrowthWarnMs = t;
                log.warn("Sayfa hızı büyüme referansı okunamadı (izleme {}) — büyüme eşikleri bu ölçümde bilinmiyor: {}",
                        monitorId, e.getClass().getSimpleName());
            }
            return null;
        }
    }

    private volatile long lastGrowthWarnMs;

    /** Ham satırlar → örnekler (saf; süzme kuralı tek yerde). Satır: totalBytes, requestCount, breached, ok, capped, bytesTruncated, timeTruncated, extended, manual, recheck. */
    static List<com.sitemonitor.service.page.PageSpeedRules.GrowthSample> pageSpeedGrowthSamplesOf(List<Object[]> rows, boolean extended) {
        List<com.sitemonitor.service.page.PageSpeedRules.GrowthSample> out = new ArrayList<>();
        if (rows == null) return out;
        for (Object[] r : rows) {
            if (r == null || r.length < 10) continue;
            if (!Boolean.TRUE.equals(r[3])) continue;                                   // sayfa alınamadı
            if (Boolean.TRUE.equals(r[4]) || Boolean.TRUE.equals(r[5]) || Boolean.TRUE.equals(r[6])) continue;   // kısmi
            if (Boolean.TRUE.equals(r[7]) != extended) continue;                       // başka kip
            if (Boolean.TRUE.equals(r[8]) || Boolean.TRUE.equals(r[9])) continue;      // elle / teyit
            if (!(r[0] instanceof Number b) || !(r[1] instanceof Number q)) continue;
            String breached = r[2] == null ? "" : r[2].toString();
            boolean band = false;
            for (String k : breached.split(",")) if (com.sitemonitor.service.page.PageSpeedRules.BREACH_SIZEBAND.equals(k.trim())) band = true;
            out.add(new com.sitemonitor.service.page.PageSpeedRules.GrowthSample(b.longValue(), q.intValue(), band));
        }
        return out;
    }

    private static String kb(Object bytes) {
        if (!(bytes instanceof Number n)) return "?";
        return String.valueOf(n.longValue() / 1024);
    }

    /**
     * Bir sayfa hızı ölçümü: motoru çalıştırır, pagespeed_checks + pagespeed_resources + activity_log yazar.
     * Döner: {status, reachable, within_thresholds, breached, error, http_status, response_ms, ttfb_ms,
     * total_bytes, request_count}.
     */
    private Map<String, Object> recheckPageSpeed(com.sitemonitor.model.PageSpeedMonitor m, boolean manual) {
        return recheckPageSpeed(m, manual, false);
    }

    /**
     * {@code recheck} (2026-11-15, Sayfa Hızı 2c): teyit / kurtarma yeniden ölçümü — satır {@code recheck=true} yazılır ve
     * büyüme referansına girmez (referans yalnız ZAMANLANMIŞ ölçümlerden).
     */
    private Map<String, Object> recheckPageSpeed(com.sitemonitor.model.PageSpeedMonitor m, boolean manual, boolean recheck) {
        // Delil dondurma KENAR-tetiklidir: bunun icin ONCEKI olcumun ihlal durumu, yeni kayit
        // yazilmadan ONCE okunur (tek indeksli sorgu).
        boolean wasBreached = pageSpeedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(m.getId())
                .map(prev -> prev.getBreachedMetrics() != null && !prev.getBreachedMetrics().isBlank())
                .orElse(false);
        PageSpeedCheckerService.Result res = pageSpeedCheckerService.check(m);
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok
        // Büyüme alarmı (2026-11-15, madde 13): yalnız eşik tanımlıysa önceki 7 günün TAM, aynı kipteki zamanlanmış ölçümleri
        // okunur (sınırlı, zaman aşımlı tek sorgu) ve eşikler büyüme referansıyla yeniden değerlendirilir. Okunamazsa büyüme
        // eşikleri BİLİNMİYOR kalır (ihlal de sağlık da değil).
        if (res != null && res.reachable() && PageSpeedCheckerService.growthConfigured(m)) {
            GrowthRead gr = pageSpeedGrowthRead(m.getId(), res.extended(), m.getGrowthSince());
            res = PageSpeedCheckerService.withGrowth(res, m, gr == null ? null : gr.samples(), gr != null && gr.complete(),
                    gr != null && gr.fullWindow());
            // F4 kuralı (inceleme 2026-11-15): büyüme okuması (≤ 5 sn + havuz beklemesi) sırasında işçi işi bırakmış olabilir —
            // bırakılan iş geçmiş satırı yazmaz.
            if (workerJobAbandoned()) return abandonedCheckJob();
        }
        boolean cfgError = "CONFIG_ERROR".equals(res.status());
        boolean reachable = res.reachable();
        String ts = ISO.format(Instant.now());

        PageSpeedCheck speedWritten = null;
        try {
            PageSpeedCheck pc = new PageSpeedCheck();
            pc.setMonitorId(m.getId());
            pc.setCheckedAt(ts);
            // ok = SAYFA ALINABİLDİ Mİ. Eşik aşımı burayı FALSE YAPMAZ — yoksa yavaş sayfa uptime'ı düşürürdü.
            pc.setOk(reachable);
            pc.setStatusCode(res.statusCode());
            // TTFB = faz probunun SON adımındaki sunucu fazı (inceleme B2); ölçülemediyse NULL (bilinmiyor, 0 değil).
            pc.setTtfbMs(res.serverTtfbMs());
            pc.setHtmlMs((int) res.htmlMs());
            pc.setResponseMs((int) res.totalMs());
            pc.setTotalBytes(res.totalBytes());
            pc.setRequestCount(res.requestCount());
            pc.setFailedCount(res.failedCount());
            pc.setCapped(res.capped());
            pc.setBytesTruncated(res.bytesTruncated());
            // Süre tavanı + tür kırılımı (2026-11-14, madde 4 / 9) — yalnız sayfa alınabildiğinde (DOWN'da bilinmiyor = null).
            if (reachable) {
                pc.setTimeTruncated(res.timeTruncated());
                PageSpeedCheckerService.TypeBreakdown bd = res.breakdown();
                if (bd != null) {
                    pc.setHtmlBytes(bd.htmlBytes());
                    pc.setJsBytes(bd.jsBytes());     pc.setJsCount(bd.jsCount());
                    pc.setCssBytes(bd.cssBytes());   pc.setCssCount(bd.cssCount());
                    pc.setImgBytes(bd.imgBytes());   pc.setImgCount(bd.imgCount());
                    pc.setFontBytes(bd.fontBytes()); pc.setFontCount(bd.fontCount());
                    pc.setOtherBytes(bd.otherBytes()); pc.setOtherCount(bd.otherCount());
                    pc.setFirstPartyBytes(bd.firstPartyBytes());
                    pc.setThirdPartyBytes(bd.thirdPartyBytes());
                }
            }
            pc.setBreachedMetrics(com.sitemonitor.service.page.PageSpeedRules.joinBreaches(res.breached()));
            if (reachable) {
                pc.setUndecidedMetrics(com.sitemonitor.service.page.PageSpeedRules.joinBreaches(res.undecided()));
                pc.setDownloadMs(res.downloadMs() == null ? null : (int) Math.min(Integer.MAX_VALUE, res.downloadMs()));
            }
            // TTFB faz kırılımı: sıçramanın hangi fazdan geldiği sonradan da okunabilsin.
            pc.setDnsMs(res.phases().dnsMs());
            pc.setConnectMs(res.phases().connectMs());
            pc.setTlsMs(res.phases().tlsMs());
            pc.setServerMs(res.phases().serverMs());
            pc.setSkippedLazy(res.skippedLazy());
            // Sayfa Hızı 2c (2026-11-15): ölçüm kipi ve ölçüm türü — yalnız true yazılır (null = klasik kip / zamanlanmış)
            if (res.extended()) pc.setExtended(true);
            if (manual) pc.setManual(true);
            if (recheck) pc.setRecheck(true);
            pc.setInMaintenance(maintenanceMark(m.getUrl()));   // R1: planlı bakım işareti
            // İhlal delili ÖLÇÜM ANINDAKİ eşikle donar; izleme sonradan düzenlenirse geçmiş
            // satır yine doğru sayıyı gösterir.
            // TTFB delili GERÇEK isteğin ilk baytıdır (madde 2) — eşiğin değerlendirdiği sayının aynısı.
            pc.setBreachDetail(com.sitemonitor.service.page.PageSpeedRules.breachDetail(m, res.breached(), res.measurement()));
            pc.setErrorMessage(res.error());
            // Hata teşhisi (2026-10-05): DOWN ile CONFIG_ERROR artık ayırt edilir (ikisi de ok=false); SLOW'da neden yok.
            if (!reachable) {
                CheckFailure psf = pageSpeedFailure(res, m.getUrl(), pageSpeedCheckerService.viaProxyFor(m),
                        m.getTimeoutMs() != null && m.getTimeoutMs() > 0 ? m.getTimeoutMs() : null);
                if (psf != null) {
                    pc.setFailureReason(psf.code());
                    pc.setFailureDetail(psf.json());
                }
            }
            PageSpeedCheck savedSpeed = pageSpeedCheckRepo.save(pc);
            speedWritten = savedSpeed != null ? savedSpeed : pc;
            writeResourceBreakdown(m, pc, res, ts, wasBreached);
        } catch (Exception e) {
            log.warn("Sayfa hızı kaydı yazılamadı: {} — {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
        }

        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("status", res.status());
        activity.put("ok", reachable);
        activity.put("http_status", res.statusCode());
        activity.put("response_ms", res.totalMs());
        activity.put("ttfb_ms", res.serverTtfbMs());
        activity.put("total_bytes", res.totalBytes());
        activity.put("request_count", res.requestCount());
        if (res.error() != null) activity.put("error", res.error());
        activityLog.recordCheck(ActivityLogService.PAGESPEED, m.getId(), m.getName(),
                m.getUrl(), m.getTeamId(), manual, manual ? "manual" : "scheduler", activity,
                ActivityLogService.refs(speedWritten));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", res.status());
        out.put("reachable", reachable);
        out.put("within_thresholds", res.breached().isEmpty());
        out.put("breached", res.breached());
        // Kararsız eşikler (inceleme B1): ihlal yokken biri bile varsa ölçüm "eşik içinde" SAYILMAZ (kalem / teyit bilinmiyor).
        out.put("undecided", res.undecided() == null ? List.of() : res.undecided());
        if (cfgError) out.put("config_error", true);
        out.put("error", res.error());
        out.put("http_status", res.statusCode());
        out.put("response_ms", res.totalMs());
        out.put("ttfb_ms", res.serverTtfbMs());
        out.put("dns_ms", res.phases().dnsMs());
        out.put("connect_ms", res.phases().connectMs());
        out.put("tls_ms", res.phases().tlsMs());
        out.put("server_ms", res.phases().serverMs());
        out.put("skipped_lazy", res.skippedLazy());
        out.put("total_bytes", res.totalBytes());
        // Toplam ALT SINIR mı: arayüz "≥" ile gösteriyor, e-posta detayı da bunu okuyor.
        out.put("bytes_truncated", res.bytesTruncated());
        out.put("request_count", res.requestCount());
        // Sayfa Hızı 2c (2026-11-15): genişletilmiş kip ve büyüme referansı — yalnız varsa (eski çıktı birebir)
        if (res.extended()) out.put("extended", true);
        if (res.growth() != null) {
            out.put("growth_samples", res.growth().samples());
            if (res.growth().enough() && res.growth().medianBytes() != null) out.put("growth_median_bytes", res.growth().medianBytes());
            if (res.growth().enough() && res.growth().medianRequests() != null) out.put("growth_median_requests", res.growth().medianRequests());
        }
        // 2026-11-14 (Sayfa Hızı zenginleştirme): kısmi ölçüm bayrakları, HTML süresi, tür kırılımı ve eşik tablosu (alarm postası).
        if (reachable) {
            out.put("html_ms", res.htmlMs());
            if (res.downloadMs() != null) out.put("download_ms", res.downloadMs());
            out.put("capped", res.capped());
            out.put("time_truncated", res.timeTruncated());
            PageSpeedCheckerService.TypeBreakdown bd = res.breakdown();
            if (bd != null) {
                out.put("js_bytes", bd.jsBytes());
                out.put("img_bytes", bd.imgBytes());
                out.put("font_bytes", bd.fontBytes());
                out.put("third_party_bytes", bd.thirdPartyBytes());
            }
            String table = com.sitemonitor.service.page.PageSpeedRules.thresholdTable(m, res.measurement(), res.breached());
            if (table != null) out.put(PS_THRESHOLDS, table);
        }
        // E-posta "En ağır kaynaklar" bölümü: tab-delimited "tür\tURL\tKB" (tab URL'de asla geçmez).
        if (!res.resources().isEmpty()) {
            List<PageSpeedCheckerService.Measured> heavy = new ArrayList<>(res.resources());
            heavy.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
            StringBuilder rows = new StringBuilder();
            int shown = 0;
            for (PageSpeedCheckerService.Measured x : heavy) {
                if (shown >= HEAVY_LIMIT) break;
                // Sorgu dizgisi MASKELİ (2026-11-14): kaynak adresleri postaya / alarm anlık görüntüsüne giriyor.
                rows.append(PageSpeedCheckerService.normalizeType(x.type())).append('\t')
                    .append(com.sitemonitor.service.SecretMask.maskUrlQuery(x.url())).append('\t').append(x.bytes() / 1024).append('\n');
                shown++;
            }
            out.put("heavy_rows", rows.toString().trim());
            out.put("heavy_total", heavy.size());
        }
        return out;
    }

    private static final int HEAVY_LIMIT = 10;

    /**
     * Kaynak kırılımını yazar. LATEST satırları, YENİSİ VARSA silinip yeniden yazılır (tablo izleme
     * sayısıyla orantılı kalır, kontrol sayısıyla DEĞİL). İhlalin BAŞLADIĞI ölçümde aynı satırlar
     * BREACH işaretiyle ikinci kez KALICI yazılır — "geçen salı neden yavaşladı" sorusu sonradan da
     * cevaplanabilsin diye. İhlal SÜRERKEN tekrar dondurulmaz (bkz. gövdedeki gerekçe).
     *
     * <p>BİLİNÇLİ OLARAK {@code @Transactional} DEĞİL (BO4/O1, bug regresyon 2026-09-27): bu metot aynı
     * sınıftan ({@code recheckPageSpeed}) çağrılıyor; buradaki anotasyon Spring proxy'sinden geçmediği için
     * hiç devreye girmiyordu ve "tek tx" sanılan sil + yaz iki ayrı commit'ti. Atomiklik artık
     * {@link com.sitemonitor.repository.PageSpeedResourceRepository#replaceLatest} (repository proxy'si) içinde.
     */
    void writeResourceBreakdown(com.sitemonitor.model.PageSpeedMonitor m, PageSpeedCheck pc,
                                PageSpeedCheckerService.Result res, String ts, boolean wasBreached) {
        // SİL + YAZ TEK TX: saveAll düşerse (yüzlerce satır, bağlantı/timeout) LATEST kırılımı silinmiş
        // KALMAMALI — replaceLatest ikisini tek transaction'da yapar, hata olursa eski kırılım yerinde durur.
        // Kırılım YOKSA (sayfa alınamadı / yapılandırma hatası) mevcut LATEST satırlarına DOKUNULMAZ.
        // Önce silip sonra dönmek, tek bir başarısız kontrolde son iyi kırılımı KALICI olarak
        // siliyordu — yani kullanıcı "bozulmadan önce sayfa neye benziyordu" diye baktığı ANDA
        // tablo boşalıyordu. Satırlar kendi `checked_at`'ini taşıyor, arayüz de onu gösteriyor;
        // eski kırılımı tutmak yanıltıcı değil, tek bilgi kaynağı.
        if (res.resources().isEmpty()) return;
        // KENAR-TETIKLI: delil yalnizca ihlal BASLADIGI anda dondurulur, ihlal SURDUGU her kontrolde
        // degil. Aksi halde kalici yavas bir sayfa 30 dk'da bir 500 kalici satir yazar — gunde
        // ~24.000 satir, 90 gunluk saklamayla tek izleme icin milyonlarca satir. Sorulan soru
        // "ne zaman bozuldu" oldugu icin bozulma ANI zaten yeterli; ihlal surerken kirilim
        // LATEST'te canli duruyor.
        boolean breached = !res.breached().isEmpty() && !wasBreached;
        List<PageSpeedResource> rows = new ArrayList<>(res.resources().size() * (breached ? 2 : 1));
        for (PageSpeedCheckerService.Measured x : res.resources()) {
            rows.add(resourceRow(m, pc, x, ts, PageSpeedResource.KEEP_LATEST));
            if (breached) rows.add(resourceRow(m, pc, x, ts, PageSpeedResource.KEEP_BREACH));
        }
        pageSpeedResourceRepo.replaceLatest(m.getId(), rows);
    }

    private static PageSpeedResource resourceRow(com.sitemonitor.model.PageSpeedMonitor m, PageSpeedCheck pc,
                                                 PageSpeedCheckerService.Measured x, String ts, String reason) {
        PageSpeedResource row = new PageSpeedResource();
        row.setMonitorId(m.getId());
        row.setCheckId(pc.getId());
        row.setCheckedAt(ts);
        row.setUrl(x.url());
        row.setType(PageSpeedCheckerService.normalizeType(x.type()));
        row.setBytes(x.bytes());
        row.setDurationMs((int) x.durationMs());
        row.setStartMs(x.startMs() == null ? null : (int) Math.min(Integer.MAX_VALUE, x.startMs()));
        row.setFoundIn(x.foundIn());   // genişletilmiş ölçüm: başvuran stil (null = HTML öğesi / klasik kip)
        row.setStatusCode(x.statusCode());
        row.setThirdParty(x.thirdParty());
        row.setTruncated(x.truncated());
        row.setKeepReason(reason);
        return row;
    }

    /** Manuel tetik (controller). */
    public Map<String, Object> triggerPageSpeedCheck(com.sitemonitor.model.PageSpeedMonitor m) {
        return recheckPageSpeed(m, true);
    }

    // ── Veritabanı Sorgu İzleme (11. tür, 2026-10-31) — lider-yalnız tarama ────────────────────────────────────────────
    //
    // Dağıtık kontrollerin (çok pod Sürüm 3-3) DIŞINDA: tarama, teyit / kurtarma ve değerlendirme yalnız tarama liderinde.
    // Vade izlemenin KENDİ zamanlamasından (aralık ya da cron + izinli / yasak pencereler + tatil + ek tarihler,
    // Europe/Istanbul) gelir: plan dbquery_monitors.next_run_at'te tutulur (her vadede hedefli UPDATE), küme genelinde tek
    // çalıştırmayı monitor_check_schedule anahtarı "dbquery:<id>" (clusterDue CAS) sağlar. Pencere dışında / uygun an yokken
    // sorgu ÇALIŞMAZ, alarm durumu değişmez. Tarama izinleri BEKLEMEDEN ayırır (önce bağlantı, sonra pod —
    // DbQueryCheckerService.tryReserve) ve ayrılan çalıştırmalar motorun kendi sınırlı havuzunda ("dbquery-run-N") koşar;
    // paylaşılan certCheckExecutor'a iş gitmez (2026-10-31 inceleme O1). İzin {@link #DBQUERY_ADMISSION_WAIT_MS} içinde
    // ayrılamayan çalıştırma ATLANIR (SKIPPED): ne kontrol satırı ne alarm; izleme sonraki tıklarda (≤ DBQUERY_RETRY_MAX
    // kez, yalnız izinli anda — O2) yeniden denenir, ardışık atlamalar izleme satırına sayılır (O5 — genel bakış
    // "gecikmiş" gösterir).

    /** Zamanlama hesabının dikişi — üretimde motorun saf {@link com.sitemonitor.service.dbquery.DbQuerySchedule}'ı; testte sahte. */
    interface DbQueryScheduling {
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec specOf(com.sitemonitor.model.DbQueryMonitor m);
        Instant nextAfter(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant after, Set<java.time.LocalDate> holidays);
        boolean allowedAt(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant t, Set<java.time.LocalDate> holidays);
    }

    static final DbQueryScheduling DBQUERY_SCHEDULE = new DbQueryScheduling() {
        @Override public com.sitemonitor.service.dbquery.DbQuerySchedule.Spec specOf(com.sitemonitor.model.DbQueryMonitor m) {
            return com.sitemonitor.service.dbquery.DbQuerySchedule.of(m);
        }
        @Override public Instant nextAfter(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant after,
                                           Set<java.time.LocalDate> holidays) {
            return com.sitemonitor.service.dbquery.DbQuerySchedule.nextAfter(spec, after, holidays);
        }
        @Override public boolean allowedAt(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant t,
                                           Set<java.time.LocalDate> holidays) {
            return com.sitemonitor.service.dbquery.DbQuerySchedule.allowedAt(spec, t, holidays);
        }
    };

    /** Test dikişi: zamanlama hesabı. */
    DbQueryScheduling dbQueryScheduling = DBQUERY_SCHEDULE;

    /** CRON tetiği bu kadar gecikmişse (lider yoktu, pod yeniden başladı) KAÇIRILMIŞ sayılır — geç çalıştırılmaz. */
    static final long DBQUERY_CRON_CATCHUP_MS = 15L * 60 * 1000;
    /** Meşgul (SKIPPED) sonuçtan sonra sonraki tıklarda en çok kaç kez yeniden denenir — sonra sonraki dönem beklenir. */
    static final int DBQUERY_RETRY_MAX = 20;
    /** "Hiç çalışmaz" planı: küme anahtarının uzak vadesi (ufuk ~366 gün). */
    static final long DBQUERY_NEVER_MS = 366L * 24 * 3600 * 1000;
    /** Bir taramada izin ayırma için en çok beklenen süre — dolunca ayrılamayanlar ATLANIR (sonraki tık yeniden dener). */
    static final long DBQUERY_ADMISSION_WAIT_MS = 30_000;
    /** İzin ayırma döngüsünün tek bekleme dilimi (bir izin bırakılınca daha erken uyanır). */
    static final long DBQUERY_ADMISSION_POLL_MS = 200;

    /** Test dikişi: izin ayırma için en çok beklenen süre. */
    long dbQueryAdmissionWaitMs = DBQUERY_ADMISSION_WAIT_MS;

    /** Tarama tıkı (ms) — CRON planı sıfırlanınca geri bakışın genişliği (2 tık; D-1). */
    @Value("${site.monitor.dbquery.interval-ms:30000}")
    long dbQueryTickMs = 30_000L;

    /** Meşgul sonuçla dönemi harcanmış izlemeler → kaç kez yeniden denendi (lider belleği, liderlik değişince silinir). */
    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> dbQueryRetry = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Saf vade kararı.
     *
     * @param run     şimdi çalıştır
     * @param next    yazılacak bir sonraki plan (null = uygun an yok / hiç çalışmaz)
     * @param write   {@code next_run_at} değişti — hedefli UPDATE yazılmalı
     * @param reason  karar gerekçesi (günlük / test): due, not_yet, outside_window, missed, first, never, replanned
     */
    record DbQueryDuePlan(boolean run, Instant next, boolean write, String reason) {}

    /**
     * Bir izlemenin bu tıktaki vade kararı (saf — zamanlama dikişi ve saat dışarıdan).
     *
     * <ul>
     *   <li>Plan yok (ilk görüş / zamanlama değişti): ARALIK kipinde şimdi izinliyse hemen çalışır; değilse (ve CRON'da)
     *       sonraki uygun an planlanır. CRON'da {@code cronFirstFloor}'dan SONRA ve şimdiye dek bir tetik düştüyse (plan
     *       sıfırlama ile bu tık arasında — 2026-10-31 ikinci tur D-1) o tetik kaybolmaz: izinliyse şimdi çalışır. Taban
     *       çağıranın işidir: şimdi − 2 tık, ama son zamanlanmış çalıştırmadan önce değil (o tetik zaten koştuysa yeniden
     *       koşmaz).</li>
     *   <li>Plan ileride: beklenir — ama zamanlama kısaltıldıysa (şimdiki tanımın sonraki anı plandan önce) yeniden planlanır.</li>
     *   <li>Plan geldi: şimdi izin dışındaysa (pencere / yasak / tatil sonradan değişti) çalışmaz, sonraki uygun ana kayar;
     *       CRON tetiği {@link #DBQUERY_CRON_CATCHUP_MS}'ten fazla geciktiyse kaçırılmış sayılır (geç çalıştırılmaz).</li>
     *   <li>ARALIK kipinde sonraki plan IZGARADAN gelir (2026-10-31 inceleme O6): önceki plan + k × aralık, şimdiyi geçen ilk
     *       nokta (o an izinli değilse ondan sonraki ilk izinli an) — tarama gecikmesi bir sonraki vadeye taşınmaz, birden çok
     *       aralık geç kalınca kaçırılanlar telafi edilmez, ileri atlanır.</li>
     * </ul>
     */
    static DbQueryDuePlan dbQueryPlan(DbQueryScheduling sch, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec,
                                      String storedNext, Instant now, Set<java.time.LocalDate> holidays) {
        return dbQueryPlan(sch, spec, storedNext, now, holidays, null);
    }

    /** @param cronFirstFloor plan yokken CRON tetiğine geri bakış tabanı (null = geri bakış yok) — sınıf belgesi. */
    static DbQueryDuePlan dbQueryPlan(DbQueryScheduling sch, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec,
                                      String storedNext, Instant now, Set<java.time.LocalDate> holidays,
                                      Instant cronFirstFloor) {
        Instant planned = parseUtc(storedNext);
        boolean cron = com.sitemonitor.model.DbQueryMonitor.MODE_CRON.equalsIgnoreCase(spec == null ? null : spec.mode());
        Instant upcoming = safeNext(sch, spec, now, holidays);
        if (planned == null) {
            if (!cron && safeAllowed(sch, spec, now, holidays)) return new DbQueryDuePlan(true, upcoming, true, "first");
            if (cron && cronFirstFloor != null && cronFirstFloor.isBefore(now)) {
                Instant missedTick = safeNext(sch, spec, cronFirstFloor, holidays);
                if (missedTick != null && !missedTick.isAfter(now) && safeAllowed(sch, spec, now, holidays))
                    return new DbQueryDuePlan(true, upcoming, true, "first");
            }
            return new DbQueryDuePlan(false, upcoming, upcoming != null || storedNext != null, upcoming == null ? "never" : "first");
        }
        if (planned.isAfter(now)) {
            if (upcoming == null) return new DbQueryDuePlan(false, null, true, "never");
            // Zamanlama kısaltıldı: şimdiki tanımın sonraki anı plandan belirgin biçimde önce → yeniden planla.
            if (upcoming.isBefore(planned.minusSeconds(60))) return new DbQueryDuePlan(false, upcoming, true, "replanned");
            return new DbQueryDuePlan(false, planned, false, "not_yet");
        }
        if (cron && now.toEpochMilli() - planned.toEpochMilli() > DBQUERY_CRON_CATCHUP_MS) {
            return new DbQueryDuePlan(false, upcoming, true, "missed");
        }
        Instant next = cron ? upcoming : gridNext(sch, spec, planned, now, holidays);
        if (!safeAllowed(sch, spec, now, holidays)) return new DbQueryDuePlan(false, next, true, "outside_window");
        return new DbQueryDuePlan(true, next, true, "due");
    }

    /**
     * ARALIK kipinin ızgara vadesi (O6): {@code planned + k × aralık} (k ≥ 1, şimdiyi geçen ilk nokta); o an izinli değilse
     * ondan sonraki ilk izinli an. Aralık okunamazsa şimdiden sonraki ilk an (eski davranış).
     */
    static Instant gridNext(DbQueryScheduling sch, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant planned,
                            Instant now, Set<java.time.LocalDate> holidays) {
        Integer iv = spec == null ? null : spec.intervalSeconds();
        if (iv == null || iv <= 0 || planned == null || planned.isAfter(now)) return safeNext(sch, spec, now, holidays);
        long ivMs = iv * 1000L;
        long behind = now.toEpochMilli() - planned.toEpochMilli();
        long k = behind / ivMs + 1;
        Instant candidate = planned.plusMillis(k * ivMs);
        // nextAfter(after) = ilk izinli an ≥ after + aralık — "after" = aday − aralık → ilk izinli an ≥ aday
        return safeNext(sch, spec, candidate.minusMillis(ivMs), holidays);
    }

    private static Instant safeNext(DbQueryScheduling sch, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec,
                                    Instant after, Set<java.time.LocalDate> holidays) {
        try { return spec == null ? null : sch.nextAfter(spec, after, holidays); }
        catch (RuntimeException e) { return null; }   // bozuk tanım = uygun an yok (fırlatmaz sözleşmesine ek savunma)
    }

    private static boolean safeAllowed(DbQueryScheduling sch, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec,
                                       Instant t, Set<java.time.LocalDate> holidays) {
        try { return spec != null && sch.allowedAt(spec, t, holidays); }
        catch (RuntimeException e) { return false; }
    }

    private static Instant parseUtc(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return java.time.LocalDateTime.parse(iso.trim().replace(' ', 'T').replace("Z", ""),
                    java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
    }

    /** Tatil takvimi (60 sn özet); servis yoksa / okunamazsa boş — "tatil yok" sayılır, izleme çalışır. */
    private Set<java.time.LocalDate> dbQueryHolidays() {
        try { return holidayCalendarService == null ? Set.of() : holidayCalendarService.days(); }
        catch (Exception e) { return Set.of(); }
    }

    @Scheduled(fixedDelayString = DBQUERY_SWEEP_TICK, initialDelayString = "100000")
    public void runDbQueryChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.dbquery.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği: alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (dbQueryMonitorRepo == null || dbQueryCheckerService == null) return;
        if (!tryAcquireSchedulerLock("dbquery-sweep", sweepLockTtlMinutes)) {
            logSkip("Veritabanı sorgu sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try { runDbQueryChecksLocked(); }
        finally { releaseSchedulerLock("dbquery-sweep"); }
    }

    /**
     * Nabız İzleme değerlendirme tıkı (12. tür, 2026-11-26) — 16. izleme tarama girişi. Pasif tür: hiçbir hedefe istek
     * atılmaz, tur bir DB okumasıdır ({@link com.sitemonitor.service.heartbeat.HeartbeatSweep#run}).
     *
     * <ul>
     *   <li>İLK deyim {@code noteSweepTick()} (MP-24 tıkanma ölçüsü — liderlik kapısından ÖNCE), sonra liderlik, sonra
     *       {@code heartbeat-sweep} kilidi (diğer taramalarla aynı TTL).</li>
     *   <li>{@code alert-enabled=false} iken ERKEN DÖNÜLMEZ (dbquery'den farklı): MOS kapalı türü sessiz uzlaştırmaya çevirir,
     *       açık alarmlar kapanmaya devam eder.</li>
     *   <li>MUAF: 3-3 dağıtık kontrol türü DEĞİL ({@code CheckJobTypes.ALL}'da yok — classicSweepTickExpression /
     *       classicSweepAlertTypes / checkTypeToggleKey dışı), elle kontrol yok (dispatchManualEval / evaluate*Now /
     *       forwardManualToLeader dışı; {@code ManualEvalInbox.TYPE_HEARTBEAT} yalnız RecheckRefs için sabit).</li>
     * </ul>
     */
    @Scheduled(fixedDelayString = HEARTBEAT_SWEEP_TICK, initialDelayString = "105000")
    public void runHeartbeatChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik kapısından ÖNCE
        if (!isSweepLeader()) return;   // tarama liderliği: alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (heartbeatSweep == null) return;
        if (!tryAcquireSchedulerLock(HEARTBEAT_SWEEP_LOCK, sweepLockTtlMinutes)) {
            logSkip("Nabız sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try { runHeartbeatChecksLocked(); }
        finally { releaseSchedulerLock(HEARTBEAT_SWEEP_LOCK); }
    }

    /** Nabız taramasının kilit adı — kalıcı. */
    static final String HEARTBEAT_SWEEP_LOCK = "heartbeat-sweep";

    private void runHeartbeatChecksLocked() {
        if (orphanCleanupDue("heartbeat")) cleanupOrphanHeartbeatAlerts();
        heartbeatSweep.run();   // asla fırlatmaz
    }

    /** Öksüz nabız alarmı temizliği (ad değişimi / silme sonrası; kimlik = izleme adı — aktif + pasif tüm adlar). */
    private void cleanupOrphanHeartbeatAlerts() {
        if (heartbeatMonitorRepo == null) return;
        try {
            java.util.Set<String> names = new java.util.HashSet<>(heartbeatMonitorRepo.findOrphanCheckKeys());
            escalationService.resolveOrphanedHeartbeatAlerts(names);
        } catch (Exception e) {
            log.warn("Öksüz nabız alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /**
     * Tatil takvimi değişti (tatil kaydı / tohum / 10 yıl doldurma): tatillerde beklemeyen etkin nabız izlemelerinin vade
     * önbelleği silinir ({@link com.sitemonitor.service.heartbeat.HeartbeatLifecycle#calendarChanged}). Karar vermez — tarama
     * her turda yeniden hesaplar; yalnız arayüz önbelleği taze kalsın. Hata fırlatmaz.
     */
    public void heartbeatCalendarChanged() {
        com.sitemonitor.service.heartbeat.HeartbeatLifecycle l = heartbeatLifecycle;
        if (l == null) return;
        try {
            l.calendarChanged();
        } catch (RuntimeException e) {
            log.warn("Tatil değişimi nabız izlemelerine işlenemedi — tarama sonraki turda yeniden hesaplar: {}",
                    e.getClass().getSimpleName());
        }
    }

    private void runDbQueryChecksLocked() {
        List<com.sitemonitor.model.DbQueryMonitor> monitors = dbQueryMonitorRepo.findByActiveTrue();
        if (orphanCleanupDue("dbquery")) cleanupOrphanDbQueryAlerts();
        // O2: duraklatılan / silinen izlemenin "yeniden dene" girişi düşer — yeniden açıldığında zamanlamaya bakmadan koşmasın.
        Set<Long> activeIds = new java.util.HashSet<>();
        for (com.sitemonitor.model.DbQueryMonitor m : monitors) if (m.getId() != null) activeIds.add(m.getId());
        dbQueryRetry.keySet().retainAll(activeIds);
        if (monitors.isEmpty()) return;
        Set<java.time.LocalDate> holidays = dbQueryHolidays();
        List<com.sitemonitor.model.DbQueryMonitor> due = new ArrayList<>();
        for (com.sitemonitor.model.DbQueryMonitor m : monitors) {
            try {
                if (dbQueryDue(m, holidays)) due.add(m);
            } catch (Exception e) {
                log.warn("Veritabanı sorgu izlemesi vadesi hesaplanamadı ({}): {}", m.getName(), e.getClass().getSimpleName());
            }
        }
        List<Map.Entry<com.sitemonitor.model.DbQueryMonitor, java.util.function.Supplier<Map<String, Object>>>> started =
                admitDbQueryRuns(due);
        int checked = 0, skipped = 0, limited = 0;
        List<MonitoringOutageService.SweepItem> fail = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> threshold = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slow = new ArrayList<>();
        for (var entry : started) {
            com.sitemonitor.model.DbQueryMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                if (Boolean.TRUE.equals(r.get("skipped"))
                        && com.sitemonitor.service.dbquery.DbConnectionGuard.DB_DAILY_LIMIT.equals(r.get("failure_reason"))) {
                    // V-A: bağlantının günlük sınırı doldu — dönem bilerek atlanır (yeniden deneme YOK, satır / alarm yok);
                    // izleme satırı nedeni taşır (kart "günlük sınır doldu" der, asla yeşil değil)
                    noteDbQueryLimited(m);
                    limited++;
                    continue;
                }
                if (Boolean.TRUE.equals(r.get("skipped"))) {
                    // Altyapı atlaması (izin yok / iç hata) hedefin arızası DEĞİL: satır / alarm yok, dönem korunur.
                    noteDbQuerySkipped(m);
                    skipped++;
                    continue;
                }
                noteDbQueryRan(m);
                baselineDbQueryScheduled(m, r);   // V-C: sorgu süresi tabanı açıksa r'ye baseline_* + örnek (lider)
                addDbQuerySweepItems(m, r, fail, threshold, slow, true);
                checked++;
            } catch (Exception e) {
                log.warn("Veritabanı sorgu kontrolü başarısız {}: {}", m.getName(), e.getClass().getSimpleName());
            }
        }
        if (skipped > 0)
            log.info("Veritabanı sorgu sweep: {} kontrol eşzamanlılık sınırı nedeniyle bu tur ATLANDI — sonraki tıkta yeniden "
                    + "denenecek (site.monitor.dbquery.max-concurrency / per-connection-concurrency)", skipped);
        if (limited > 0)
            log.info("Veritabanı sorgu sweep: {} kontrol bağlantının günlük çalıştırma sınırı dolduğu için ATLANDI — sayaç "
                    + "gece yarısı (İstanbul) sıfırlanır", limited);
        feedDbQuerySweep(fail, threshold, slow);
        log.debug("Veritabanı sorgu kontrolleri tamam: {} izleme", checked);
    }

    /**
     * İzin ayırma (O1): vadesi gelen her izleme için izni BEKLEMEDEN ayırmayı dener (önce bağlantı, sonra pod); ayrılan
     * çalıştırma motorun sınırlı havuzunda başlar. Ayrılamayanlar bir izin bırakılana dek (dilim
     * {@link #DBQUERY_ADMISSION_POLL_MS}) yalnız BU tarama iş parçacığında bekler — başka hiçbir iş parçacığı izin
     * beklemez; {@link #dbQueryAdmissionWaitMs} dolunca ya da kapanış başlayınca kalanlar ATLANIR. Sonuçlar vade sırasıyla.
     */
    private List<Map.Entry<com.sitemonitor.model.DbQueryMonitor, java.util.function.Supplier<Map<String, Object>>>> admitDbQueryRuns(
            List<com.sitemonitor.model.DbQueryMonitor> due) {
        Map<com.sitemonitor.model.DbQueryMonitor, java.util.function.Supplier<Map<String, Object>>> admitted =
                new java.util.IdentityHashMap<>();
        List<com.sitemonitor.model.DbQueryMonitor> waiting = new ArrayList<>(due);
        long deadline = System.nanoTime() + Math.max(0L, dbQueryAdmissionWaitMs) * 1_000_000L;
        while (!waiting.isEmpty()) {
            for (java.util.Iterator<com.sitemonitor.model.DbQueryMonitor> it = waiting.iterator(); it.hasNext(); ) {
                com.sitemonitor.model.DbQueryMonitor m = it.next();
                com.sitemonitor.service.dbquery.DbQueryCheckerService.Reservation r = dbQueryCheckerService.tryReserve(m);
                if (r == null) continue;
                it.remove();
                admitted.put(m, startDbQueryRun(m, r));
            }
            if (waiting.isEmpty() || stopping() || System.nanoTime() >= deadline) break;
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            dbQueryCheckerService.awaitRelease(Math.max(1L, Math.min(DBQUERY_ADMISSION_POLL_MS, leftMs)));
            if (Thread.currentThread().isInterrupted()) break;
        }
        List<Map.Entry<com.sitemonitor.model.DbQueryMonitor, java.util.function.Supplier<Map<String, Object>>>> out = new ArrayList<>();
        for (com.sitemonitor.model.DbQueryMonitor m : due) {
            java.util.function.Supplier<Map<String, Object>> s = admitted.get(m);
            if (s == null) s = () -> dbQuerySkippedResult(null, null);   // izin ayrılamadı → ATLANDI
            out.add(Map.entry(m, s));
        }
        return out;
    }

    /** Ayrılmış izinle çalıştırmayı başlatır; havuz kabul etmezse (kapanış / kuyruk dolu) ATLANDI. Bekleme süre tavanlı. */
    private java.util.function.Supplier<Map<String, Object>> startDbQueryRun(com.sitemonitor.model.DbQueryMonitor m,
            com.sitemonitor.service.dbquery.DbQueryCheckerService.Reservation reservation) {
        java.util.concurrent.CompletableFuture<Map<String, Object>> f;
        try {
            f = dbQueryCheckerService.runReserved(m, reservation, res -> recordDbQueryRun(m, res,
                    com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.SCHEDULED));
        } catch (RuntimeException e) {
            reservation.release();
            f = null;
        }
        if (f == null) return () -> dbQuerySkippedResult(null, null);
        java.util.concurrent.CompletableFuture<Map<String, Object>> capped =
                f.orTimeout(NETWORK_CHECK_MAX_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        return () -> {
            try {
                return capped.join();
            } catch (java.util.concurrent.CompletionException | java.util.concurrent.CancellationException ce) {
                Throwable c = ce.getCause() != null ? ce.getCause() : ce;
                if (c instanceof RuntimeException re) throw re;
                if (c instanceof Error err) throw err;
                throw new RuntimeException(c);
            }
        };
    }

    /** Atlanan çalıştırma (O2 / O5): yeniden dene sayacı (≤ {@link #DBQUERY_RETRY_MAX}, sonra WARN) + izleme satırında ardışık atlama. */
    private void noteDbQuerySkipped(com.sitemonitor.model.DbQueryMonitor m) {
        Long id = m.getId();
        if (id == null) return;
        int n = dbQueryRetry.merge(id, 1, Integer::sum);
        if (n > DBQUERY_RETRY_MAX) {
            dbQueryRetry.remove(id);
            log.warn("Veritabanı sorgu izlemesi '{}' {} kez art arda ATLANDI (eşzamanlılık sınırı / iç hata) — bu dönem "
                    + "çalıştırılamadı, bir sonraki planlı çalışma beklenecek (site.monitor.dbquery.max-concurrency / "
                    + "per-connection-concurrency)", m.getName(), DBQUERY_RETRY_MAX);
        }
        try {
            String now = ISO.format(Instant.ofEpochMilli(scheduleClock.getAsLong()));
            dbQueryMonitorRepo.markDbQuerySkipped(id, now);
            m.setSkippedRuns((m.getSkippedRuns() == null ? 0 : m.getSkippedRuns()) + 1);
            if (m.getSkippedSince() == null) m.setSkippedSince(now);
        } catch (Exception e) {
            log.debug("Sorgu izlemesinin atlanma sayacı yazılamadı ({}): {}", m.getName(), e.toString());
        }
    }

    /** V-A: günlük sınır nedeniyle atlanan dönem — yeniden dene girişi YOK; ardışık atlama + neden izleme satırına yazılır. */
    private void noteDbQueryLimited(com.sitemonitor.model.DbQueryMonitor m) {
        Long id = m.getId();
        if (id == null) return;
        dbQueryRetry.remove(id);
        try {
            String now = ISO.format(Instant.ofEpochMilli(scheduleClock.getAsLong()));
            dbQueryMonitorRepo.markDbQuerySkippedFor(id, now, com.sitemonitor.service.dbquery.DbConnectionGuard.DB_DAILY_LIMIT);
            m.setSkippedRuns((m.getSkippedRuns() == null ? 0 : m.getSkippedRuns()) + 1);
            if (m.getSkippedSince() == null) m.setSkippedSince(now);
        } catch (Exception e) {
            log.debug("Sorgu izlemesinin günlük sınır atlaması yazılamadı ({}): {}", m.getName(), e.toString());
        }
    }

    /** Çalıştırma gerçekleşti (OK / ihlal / hata): yeniden dene girişi ve ardışık atlama düşer. */
    private void noteDbQueryRan(com.sitemonitor.model.DbQueryMonitor m) {
        clearDbQuerySkipState(m, true);
    }

    /**
     * İzlemenin bu tıkta çalışıp çalışmayacağı: meşgul sonuçla bekletilen dönem → evet, ama YALNIZ şimdi izinliyse
     * (pencere / yasak pencere / tatil — O2; değilse giriş düşer, olağan plan karar verir); değilse plan kararı
     * ({@link #dbQueryPlan}) + küme genelinde tek sahiplenme. Plan değiştiyse {@code next_run_at} hedefli UPDATE ile yazılır;
     * plan sıfırdan kurulduysa ya da öne çekildiyse (zamanlama / tatil değişti) küme anahtarı da sıfırlanır (O3).
     */
    boolean dbQueryDue(com.sitemonitor.model.DbQueryMonitor m, Set<java.time.LocalDate> holidays) {
        if (m.getId() == null) return false;
        Instant now = Instant.ofEpochMilli(scheduleClock.getAsLong());
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec;
        try { spec = dbQueryScheduling.specOf(m); }
        catch (RuntimeException e) { spec = null; }
        if (dbQueryRetry.containsKey(m.getId())) {
            if (safeAllowed(dbQueryScheduling, spec, now, holidays)) return true;   // harcanan dönem — izinli anda yeniden dene
            dbQueryRetry.remove(m.getId());   // artık izin dışı: yasak pencerede / tatilde sorgu çalışmaz
        }
        Instant cronFloor = parseUtc(m.getNextRunAt()) == null && spec != null
                && com.sitemonitor.model.DbQueryMonitor.MODE_CRON.equalsIgnoreCase(spec.mode()) ? dbQueryCronFirstFloor(m, now) : null;
        DbQueryDuePlan plan = dbQueryPlan(dbQueryScheduling, spec, m.getNextRunAt(), now, holidays, cronFloor);
        // O3: plan sıfırdan kuruldu (zamanlama değişti) ya da öne çekildi (tatil silindi, aralık kısaldı) — küme anahtarı ESKİ
        // vadede kalırsa yeni planın ilk tetiği "henüz değil" görünür ve kaybolurdu (ör. günlük 18:00 → 09:00).
        if (plan.write() && ("first".equals(plan.reason()) || "replanned".equals(plan.reason()))) {
            resetDbQueryClusterKey(m.getId());
        }
        // D-6: plan sıfırdan kuruldu ya da dönem kaçırıldı (duraklat / devam, lider yokluğu) — eski "atlandı" dizisi artık bu
        // izlemenin durumu değil; genel bakış onu sonraki tetiğe dek "gecikmiş" göstermesin.
        if ("first".equals(plan.reason()) || "missed".equals(plan.reason())) clearDbQuerySkipState(m, true);
        if (plan.run()) {
            long nowMs = now.toEpochMilli();
            long nextMs = plan.next() != null ? plan.next().toEpochMilli() : nowMs + DBQUERY_NEVER_MS;
            // Nominal = kendi sonraki planımıza uzaklık: başka pod'un aynı plana yazdığı vade "kısaltılmış aralık" sayılmaz
            // (çift çalıştırma yok); daha UZAK bir eski vade (zamanlama kısaltıldı) ise kısaltma sayılır ve sahiplenilir.
            long nominal = Math.max(60_000L, nextMs - nowMs);
            if (!clusterDue("dbquery:" + m.getId(), nominal, (prev, ms) -> nextMs)) return false;
        }
        if (plan.write()) writeDbQueryNextRun(m, plan.next());
        return plan.run();
    }

    /**
     * CRON planı sıfırlanınca geri bakış tabanı (D-1): şimdi − 2 tık, ama son ZAMANLANMIŞ çalıştırmanın satırından önce değil
     * (satır sorgu bitince yazılır ≥ tetik anı → o tetik geri bakışa girmez, çift çalıştırma olmaz). Son satır okunamazsa
     * geri bakış YOK (null — çift çalıştırma riskine girilmez).
     */
    private Instant dbQueryCronFirstFloor(com.sitemonitor.model.DbQueryMonitor m, Instant now) {
        Instant floor = now.minusMillis(2 * Math.max(1_000L, dbQueryTickMs));
        if (dbQueryCheckRepo == null) return floor;
        try {
            Instant last = dbQueryCheckRepo.findLatestScheduled(m.getId())
                    .map(com.sitemonitor.model.DbQueryCheck::getCheckedAt).map(SchedulerService::parseUtc).orElse(null);
            return last != null && last.isAfter(floor) ? last : floor;
        } catch (Exception e) {
            log.debug("Sorgu izlemesinin son çalıştırması okunamadı ({}): {}", m.getName(), e.toString());
            return null;
        }
    }

    /**
     * Ardışık atlama sayacı (ve {@code dropRetry} ise "yeniden dene" girişi) düşer (D-6) — veritabanına yalnız bir atlama
     * varken yazılır (tıkta yazma yok); hata yutulur.
     */
    private void clearDbQuerySkipState(com.sitemonitor.model.DbQueryMonitor m, boolean dropRetry) {
        if (m == null || m.getId() == null) return;
        if (dropRetry) dbQueryRetry.remove(m.getId());
        boolean had = (m.getSkippedRuns() != null && m.getSkippedRuns() > 0) || m.getSkippedSince() != null;
        if (!had || dbQueryMonitorRepo == null) return;
        try {
            dbQueryMonitorRepo.clearDbQuerySkipped(m.getId());
            m.setSkippedRuns(0);
            m.setSkippedSince(null);
        } catch (Exception e) {
            log.debug("Sorgu izlemesinin atlanma sayacı temizlenemedi ({}): {}", m.getName(), e.toString());
        }
    }

    /**
     * Bakım sonu doğrulaması (İ2 §10): izlemenin küme vadesini sıfırlar — sonraki tarama tikinde (dağıtık kipte gönderim
     * tikinde) ilk görüş olarak hemen kontrol edilir. Bu pod'un önbelleği de temizlenir; çağıran TARAMA LİDERİ olmalıdır
     * (önbellek liderinkidir). Planlı (zamanlamalı) izlemelerde planın sonraki koşusu geçerlidir — anahtarın silinmesi zararsızdır.
     *
     * @return sıfırlandı mı (hata = false, yutulur)
     */
    public boolean forceMonitorDue(String type, Long monitorId) {
        if (type == null || monitorId == null) return false;
        String key = type + ":" + monitorId;
        lastMonitorCheckAt.remove(key);
        if (clusterSchedule == null) return true;
        try {
            clusterSchedule.forget(key);
            return true;
        } catch (Exception e) {
            log.debug("İzlemenin küme vadesi sıfırlanamadı ({}): {}", key, e.getClass().getSimpleName());
            return false;
        }
    }

    /** Küme vadesi anahtarını unutur (bu pod'un önbelleği + {@code monitor_check_schedule} satırı); hata yutulur. */
    private void resetDbQueryClusterKey(Long monitorId) {
        if (monitorId == null) return;
        String key = "dbquery:" + monitorId;
        lastMonitorCheckAt.remove(key);
        if (clusterSchedule == null) return;
        try {
            clusterSchedule.forget(key);
        } catch (Exception e) {
            log.warn("Veritabanı sorgu izlemesinin küme vadesi sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
        }
    }

    /**
     * İzlemenin zamanlaması değişti (güncelleme / geri yükleme — controller çağırır; K6): bir sonraki plan hedefli UPDATE ile
     * silinir ({@code next_run_at = NULL}), küme vadesi ve "yeniden dene" girişi sıfırlanır → sonraki tıkta plan YENİ
     * tanımdan kurulur (ARALIK kipinde şimdi izinliyse hemen çalışır, CRON'da sonraki tetik planlanır). Hiçbir pod'da
     * fırlatmaz. {@code DbQueryMonitor.nextRunAt} varlık kaydıyla yazılmaz (updatable = false) — sıfırlama YALNIZ bununla.
     */
    public void dbQueryScheduleChanged(long monitorId) {
        dbQueryRetry.remove(monitorId);
        if (dbQueryMonitorRepo != null) {
            try {
                dbQueryMonitorRepo.updateNextRunAt(monitorId, null);
            } catch (Exception e) {
                log.warn("Veritabanı sorgu izlemesinin planı sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            }
            clearDbQuerySkipped(monitorId);   // D-6: eski tanımın "atlandı" dizisi yeni plana taşınmaz
        }
        resetDbQueryClusterKey(monitorId);
    }

    /**
     * İzleme duraklatıldı ya da devam ettirildi (tekil / toplu — controller çağırır; ikinci tur D-6): ardışık atlama sayacı
     * ve "yeniden dene" girişi sıfırlanır — devamda izleme eski meşguliyet döneminin atlamalarıyla "gecikmiş" görünmez,
     * eski dönemin yeniden denemesi de koşmaz. Plana dokunmaz (devamda kaçırılan CRON tetiği "missed", aralık kipi izinli ilk
     * tıkta çalışır). Hata fırlatmaz.
     */
    public void dbQueryActiveChanged(long monitorId) {
        dbQueryRetry.remove(monitorId);
        clearDbQuerySkipped(monitorId);
    }

    /** Hedefli sayaç sıfırlama (bellekteki varlık olmadan — controller yolları); hata yutulur. */
    private void clearDbQuerySkipped(long monitorId) {
        if (dbQueryMonitorRepo == null) return;
        try {
            dbQueryMonitorRepo.clearDbQuerySkipped(monitorId);
        } catch (Exception e) {
            log.debug("Sorgu izlemesinin atlanma sayacı temizlenemedi (#{}): {}", monitorId, e.toString());
        }
    }

    /**
     * Tatil takvimi değişti (tatil kaydı sonrası — controller çağırır; K6): tatile bakan etkin izlemelerin planı yeniden
     * kurulur. CRON kipinde plan silinir ({@code next_run_at = NULL} → sonraki tıkta yeni takvimle sonraki tetik planlanır,
     * çalıştırmadan), küme vadesi sıfırlanır. ARALIK kipinde plan SİLİNMEZ (silmek izlemeyi o an bir kez fazladan
     * çalıştırır ve ızgarayı bozardı): tatilden çıkarılan gün plandan önceyse tarama "replanned" yolunda öne çeker (küme
     * vadesiyle birlikte), eklenen tatil vade anında "izin dışı" sayılır. Takvim önbelleği tatil servisi tarafından
     * tazelenir. Hata fırlatmaz.
     */
    public void dbQueryCalendarChanged() {
        if (dbQueryMonitorRepo == null) return;
        List<com.sitemonitor.model.DbQueryMonitor> active;
        try {
            active = dbQueryMonitorRepo.findByActiveTrue();
        } catch (Exception e) {
            log.warn("Tatil değişimi: veritabanı sorgu izlemeleri okunamadı — planlar sonraki tıkta kendiliğinden düzelir: {}",
                    e.getClass().getSimpleName());
            return;
        }
        int replanned = 0;
        for (com.sitemonitor.model.DbQueryMonitor m : active) {
            if (m.getId() == null || !Boolean.TRUE.equals(m.getSkipHolidays())) continue;
            if (com.sitemonitor.model.DbQueryMonitor.MODE_CRON.equalsIgnoreCase(m.getScheduleMode())) {
                try {
                    dbQueryMonitorRepo.updateNextRunAt(m.getId(), null);
                } catch (Exception e) {
                    log.warn("Tatil değişimi: izlemenin planı sıfırlanamadı (#{}): {}", m.getId(), e.getClass().getSimpleName());
                    continue;
                }
            }
            resetDbQueryClusterKey(m.getId());
            replanned++;
        }
        if (replanned > 0) log.info("Tatil takvimi değişti: {} veritabanı sorgu izlemesinin planı yeniden kurulacak", replanned);
    }

    private void writeDbQueryNextRun(com.sitemonitor.model.DbQueryMonitor m, Instant next) {
        String iso = next == null ? null : ISO.format(next);
        if (java.util.Objects.equals(iso, m.getNextRunAt())) return;
        try {
            dbQueryMonitorRepo.updateNextRunAt(m.getId(), iso);
            m.setNextRunAt(iso);
        } catch (Exception e) {
            log.warn("Veritabanı sorgu izlemesinin sonraki çalışması yazılamadı ({}): {}", m.getName(), e.getClass().getSimpleName());
        }
    }

    /** Öksüz sorgu alarmı temizliği (ad değişimi / silme sonrası; kimlik = izleme adı). */
    private void cleanupOrphanDbQueryAlerts() {
        try {
            java.util.Set<String> names = new java.util.HashSet<>(dbQueryMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon (SQL / kural JSON okunmaz)
            escalationService.resolveOrphanedDbQueryAlerts(names);
        } catch (Exception e) {
            log.warn("Öksüz veritabanı sorgu alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Sorgu alarm hattı — sıra: FAIL (kesinti) → THRESHOLD (iş kuralı) → SLOW; her biri kendi teyit / kurtarma yaşam döngüsü. */
    private void feedDbQuerySweep(List<MonitoringOutageService.SweepItem> fail,
                                  List<MonitoringOutageService.SweepItem> threshold,
                                  List<MonitoringOutageService.SweepItem> slow) {
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_FAIL, fail); }
        catch (Exception e) { log.warn("Veritabanı sorgu FAIL işlenemedi: {}", e.getMessage(), e); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_THRESHOLD, threshold); }
        catch (Exception e) { log.warn("Veritabanı sorgu THRESHOLD işlenemedi: {}", e.getMessage(), e); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_SLOW, slow); }
        catch (Exception e) { log.warn("Veritabanı sorgu SLOW işlenemedi: {}", e.getMessage(), e); }
    }

    /**
     * Bir sorgu sonucundan alarm kalemleri — zamanlanmış tarama ve elle değerlendirme ORTAK kurucusu (ctx kopyalanmaz).
     *
     * <ul>
     *   <li>DBQUERY_FAIL: up = sorgu çalıştı (OK ya da ihlal). Seviye izlemenin alarm seviyesi. Hata metni
     *       {@code [KOD] …} (kesinti sınıfı koddan).</li>
     *   <li>DBQUERY_THRESHOLD: yalnız sorgu ÇALIŞTIYSA ve karar KESİNSE (hata ya da değerlendirilemeyen kural "kural sağlandı"
     *       demek değildir — {@link com.sitemonitor.service.dbquery.DbQueryAlarmText#thresholdVerdict}, inceleme D3: kalem
     *       üretilmez, alarm ne açılır ne kanıtsız kapanır). Seviye KURALIN seviyesi (WARNING / CRITICAL); detay kural özeti
     *       (ölçülen değeri taşır → teyit anahtarına girmez). Hata metni {@code [DB_THRESHOLD] özet} — ihlal bir kesinti
     *       değildir, toplu ağ kesintisi bastırmasına girmez (inceleme Y2: kodsuz özet "timeout" sözcüğüyle ağ hatası
     *       sanılıyordu).</li>
     *   <li>DBQUERY_SLOW: eşik tanımlıysa ve sorgu çalıştıysa; eşik kapalıysa sentetik "up" (asılı alarm kapanır). Hata
     *       metni yok (kesinti sınıfı değil).</li>
     * </ul>
     * SKIPPED sonuç hiçbir kalem üretmez. SATIR VERİSİ bağlama KONMAZ (bkz. {@code DbQueryAlertRowsService}). Teyit /
     * kurtarma yeniden kontrolleri {@link com.sitemonitor.service.dbquery.DbQueryCheckerService.Run#RECHECK} ile koşar
     * (bant dışı satır, onaylanan çalıştırmanın değişim tabanı — inceleme Y1).
     */
    private void addDbQuerySweepItems(com.sitemonitor.model.DbQueryMonitor m, Map<String, Object> r,
                                      List<MonitoringOutageService.SweepItem> fail,
                                      List<MonitoringOutageService.SweepItem> threshold,
                                      List<MonitoringOutageService.SweepItem> slow, boolean scheduled) {
        if (r == null || Boolean.TRUE.equals(r.get("skipped"))) return;
        // İkinci tur O-2: teyit / kurtarmanın değişim tabanı zinciri BAŞLATAN zamanlanmış çalıştırmaya sabitlenir (çapa).
        // Elle değerlendirmenin kalemlerinde çapa yok — taban elle kontrol kuralıyla (son zamanlanmış satır tetikleyen).
        com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor anchor = scheduled
                ? new com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor(str(r.get("checked_at")),
                        r.get("check_id") instanceof Number cid ? cid.longValue() : null)
                : null;
        String status = r.get("status") == null ? null : String.valueOf(r.get("status"));
        boolean ran = !com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(status) && status != null;
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (m.getPurpose() != null && !m.getPurpose().isBlank()) ctx.put("purpose", m.getPurpose().trim());
        ctx.put("dbquery_status", status);
        for (String k : new String[]{"profile_name", "db_type", "duration_ms", "row_count", "row_count_capped",
                "metric_value", "checked_at", "rule_results", "rule_summary", "error", "failure_reason", "query_window"}) {
            if (r.get(k) != null) ctx.put(k, r.get(k));
        }
        if (r.get("level") != null) ctx.put("breach_level", r.get("level"));
        // Taze tarama bağlamı işareti (whitelist'te YOK → alarm anlık görüntüsüne girmez): e-posta yeniden uyarıda son
        // çalıştırmayı okur, açılışta bu bağlamı.
        if (r.get("checked_at") != null) ctx.put(EscalationService.CTX_DBQUERY_FRESH, r.get("checked_at"));

        String fdetail = "sorgu";
        String ferr = ran ? null : com.sitemonitor.service.dbquery.DbQueryAlarmText.itemError(
                str(r.get("failure_reason")), str(r.get("error")));
        // r177 (H-2): sorgu çalıştı ama kurallar ardışık N zamanlanmış çalıştırmada YAPILANDIRMA sorunuyla değerlendirilemedi
        // (kolon yok / sayı değil / zaman damgası değil …) — izleme sessizce ölmesin: FAIL kalemi düşer, kodu
        // DB_RULE_UNEVALUABLE (CONFIG sınıfı — toplu kesinti bastırmasına girmez). Elle değerlendirmede sayaç yok: sonuç
        // değerlendirilemiyorsa kalem düşer (elle kontrol alarm AÇMAZ, ama açık alarmı kanıtsız da kapatmaz).
        int unknownLimit = dbQueryUnknownAlertRuns();
        List<String> unevaluable = ran && unknownLimit > 0 ? dbQueryUnevaluableNotes(r) : List.of();
        int unknownRuns = r.get("unknown_runs") instanceof Number un ? un.intValue() : 0;
        boolean unevaluableDown = !unevaluable.isEmpty() && (!scheduled || unknownRuns >= unknownLimit);
        Map<String, Object> fctx = new LinkedHashMap<>(ctx);
        if (unevaluableDown) {
            ferr = com.sitemonitor.service.dbquery.DbQueryAlarmText.unevaluableError(unevaluable, scheduled ? unknownRuns : 1);
            fctx.put("failure_reason", com.sitemonitor.service.dbquery.DbQueryAlarmText.RULE_UNEVALUABLE_CODE);
            fctx.put("error", ferr.substring(ferr.indexOf(']') + 1).trim());
            fctx.put("unevaluable_notes", unevaluable);
        }
        boolean fup = ran && !unevaluableDown;
        // İkinci tur O-1: zamanlanmış sorgu hatasının TEYİDİ ölçülemezse (izin yok / iç hata) zincir iptal edilmez — ilk
        // ölçüm (bu kalemin kendisi) kanıt sayılır; kurtarmada (up kalem) ölçülemeyen kontrol "atlandı" kalır.
        Map<String, Object> failEvidence = scheduled && !fup ? dbQueryDownEvidence(ferr, null, null) : null;
        fail.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_DBQUERY_FAIL, m.getName(), fdetail, fup, ferr, chanCtx(fctx, m),
                () -> { Map<String, Object> p = recheckDbQuery(m, com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.RECHECK, anchor);
                        if (Boolean.TRUE.equals(p.get("skipped")))
                            return dbQueryUnmeasured(m, EscalationService.TYPE_DBQUERY_FAIL, p, failEvidence);
                        boolean ok = !com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(p.get("status"));
                        if (!ok) return Map.of("status", "down", "error", com.sitemonitor.service.dbquery.DbQueryAlarmText.itemError(
                                str(p.get("failure_reason")), str(p.get("error"))));
                        // Yeniden ölçüm de değerlendirilemiyorsa iyileşme KANITI değildir — ama yalnız ardışık değerlendirilemeyen
                        // çalıştırma eşiği DOLMUŞSA düşük kalır (r177 ikinci tur D-1): eşik dolmadan teyit DB_RULE_UNEVALUABLE
                        // alarmı açmasın (geçici sorgu hatasının teyidi, sorgu düzelip kural değerlendirilemezse)
                        List<String> again = unknownLimit > 0 && unknownRuns >= unknownLimit ? dbQueryUnevaluableNotes(p) : List.of();
                        return again.isEmpty() ? Map.of("status", "up")
                                : Map.of("status", "down", "error",
                                        com.sitemonitor.service.dbquery.DbQueryAlarmText.unevaluableError(again, 1)); }));

        if (!ran) return;   // sorgu çalışmadı: eşik / süre hakkında KANIT yok — kalem üretilmez (açık alarm kanıtsız kapanmaz)

        String verdict = dbQueryThresholdVerdict(m, r);
        if (!com.sitemonitor.service.dbquery.DbQueryAlarmText.VERDICT_UNKNOWN.equals(verdict)) {
            boolean breach = com.sitemonitor.service.dbquery.DbQueryAlarmText.VERDICT_BREACH.equals(verdict);
            String summary = str(r.get("rule_summary"));
            String tdetail = summary != null ? summary : (breach ? "kural ihlali" : "kurallar sağlandı");
            Map<String, Object> tctx = new LinkedHashMap<>(ctx);
            tctx.put("detail", tdetail);
            String lvl = str(r.get("level"));
            if (breach && (com.sitemonitor.service.dbquery.DbQueryEvaluator.LEVEL_CRITICAL.equals(lvl)
                    || com.sitemonitor.service.dbquery.DbQueryEvaluator.LEVEL_WARNING.equals(lvl))) {
                tctx.put("alert_level", lvl);   // eşik alarmının seviyesi KURALDAN (chanCtx izlemenin seviyesini EZMEZ — putIfAbsent)
            }
            threshold.add(new MonitoringOutageService.SweepItem(
                    EscalationService.TYPE_DBQUERY_THRESHOLD, m.getName(), tdetail, !breach,
                    breach ? com.sitemonitor.service.dbquery.DbQueryAlarmText.thresholdError(tdetail) : null,
                    chanCtx(tctx, m),
                    () -> evalDbQueryThreshold(m, anchor, scheduled && breach ? dbQueryDownEvidence(
                            com.sitemonitor.service.dbquery.DbQueryAlarmText.thresholdError(tdetail), null, null) : null)));
        }

        // V-C: sorgu süresi dinamik tabanı AÇIK (ya da durumu bilinmiyor) → sabit eşik yerine öğrenen bant. Taban kuruluyor /
        // süre ölçülmedi → kalem YOK (D-7: açık bant alarmı sahte kapanmaz, sabit eşiğin "up" sentetiği kullanılmaz).
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON))) {
            MonitoringOutageService.SweepItem bi = baselineSlowItem(EscalationService.TYPE_DBQUERY_SLOW, m.getName(), m,
                    new LinkedHashMap<>(ctx), r, () -> evalDbQuerySlowBaseline(m, anchor));
            if (bi != null) slow.add(bi);
            return;
        }
        Integer slowTh = m.getSlowQueryMs() != null && m.getSlowQueryMs() > 0 ? m.getSlowQueryMs() : null;
        Long durMs = r.get("duration_ms") instanceof Number dn ? dn.longValue() : null;
        if (slowTh != null && durMs == null) return;   // eşik açık ama süre ölçülmedi — kanıt yok, kalem yok
        boolean slowDown = slowTh != null && durMs >= slowTh;
        Map<String, Object> sctx = new LinkedHashMap<>(ctx);
        if (slowTh != null) sctx.put("threshold_ms", slowTh);
        Map<String, Object> slowEvidence = scheduled && slowDown ? dbQueryDownEvidence(null, durMs, slowTh) : null;
        slow.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_DBQUERY_SLOW, m.getName(), durMs != null ? durMs + " ms" : "süre",
                !slowDown, null, chanCtx(sctx, m),
                () -> evalDbQuerySlow(m, anchor, slowEvidence)));
    }

    /** Ardışık değerlendirilemeyen çalıştırma alarmının eşiği (r177) — 0 = kapalı, en çok 20. */
    int dbQueryUnknownAlertRuns() {
        int v = appSettings.getInt("site.monitor.dbquery.unknown-alert-runs", 3);
        return Math.max(0, Math.min(20, v));
    }

    /** Ham sonucun yapılandırma sorunuyla değerlendirilemeyen kural notları (r177). */
    @SuppressWarnings("unchecked")
    private static List<String> dbQueryUnevaluableNotes(Map<String, Object> r) {
        if (r == null || r.get("rule_results") == null) return List.of();
        List<Map<String, Object>> rules = new ArrayList<>();
        if (r.get("rule_results") instanceof List<?> l) {
            for (Object o : l) if (o instanceof Map<?, ?> mm) rules.add((Map<String, Object>) mm);
        }
        return com.sitemonitor.service.dbquery.DbQueryAlarmText.unevaluableNotes(rules);
    }

    /** Ham sonucun eşik kararı (D3): BREACH | OK | UNKNOWN — kural sonuçları ve izlemenin birleşimi (ANY / ALL). */
    @SuppressWarnings("unchecked")
    private static String dbQueryThresholdVerdict(com.sitemonitor.model.DbQueryMonitor m, Map<String, Object> r) {
        List<Map<String, Object>> rules = new ArrayList<>();
        if (r.get("rule_results") instanceof List<?> l) {
            for (Object o : l) if (o instanceof Map<?, ?> mm) rules.add((Map<String, Object>) mm);
        }
        return com.sitemonitor.service.dbquery.DbQueryAlarmText.thresholdVerdict(str(r.get("status")), rules, m.getRuleLogic());
    }

    /**
     * Teyit / kurtarma yeniden kontrolü ÖLÇÜLEMEDİ (izin yok / iç hata — satır yazılmadı). Teyitte ({@code evidence} = zinciri
     * başlatan zamanlanmış çalıştırmanın DOWN sonucu) ilk ölçüm kanıt sayılır ve döner (ikinci tur O-1: yük altında zincir
     * iptal edilip alarm o dönem — günlük cron'da bir gün — kaybolmasın); kurtarmada "skipped" (kapanış kanıt ister).
     */
    /** Zinciri başlatan zamanlanmış ölçümün teyit kanıtı ({@code status = down}; boş alanlar yazılmaz). */
    private static Map<String, Object> dbQueryDownEvidence(String error, Long durationMs, Integer thresholdMs) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "down");
        if (error != null) out.put("error", error);
        if (durationMs != null) out.put("duration_ms", durationMs);
        if (thresholdMs != null) out.put("threshold_ms", thresholdMs);
        return java.util.Collections.unmodifiableMap(out);
    }

    private Map<String, Object> dbQueryUnmeasured(com.sitemonitor.model.DbQueryMonitor m, String alertType,
                                                  Map<String, Object> p, Map<String, Object> evidence) {
        if (evidence == null) return Map.of("status", "skipped", "error", String.valueOf(p.get("error")));
        log.info("Veritabanı sorgu teyidi ölçülemedi ({}) — zinciri başlatan zamanlanmış ölçüm kanıt sayıldı: {} [{}]",
                p.get("failure_reason"), m.getName(), alertType);
        return evidence;
    }

    /**
     * Eşik yeniden ölçümü (teyit / kurtarma): çalışmadı / karar kesin değil → skipped (kanıt yok); ölçülemedi (izin yok) →
     * teyitte zamanlanmış ihlal ({@code evidence}), kurtarmada skipped.
     */
    private Map<String, Object> evalDbQueryThreshold(com.sitemonitor.model.DbQueryMonitor m,
                                                     com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor anchor, Map<String, Object> evidence) {
        Map<String, Object> p = recheckDbQuery(m, com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.RECHECK, anchor);
        if (Boolean.TRUE.equals(p.get("skipped")))
            return dbQueryUnmeasured(m, EscalationService.TYPE_DBQUERY_THRESHOLD, p, evidence);
        if (com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(p.get("status")))
            return Map.of("status", "skipped", "error", "sorgu çalıştırılamadı — kural ölçülemedi");
        String verdict = dbQueryThresholdVerdict(m, p);
        if (com.sitemonitor.service.dbquery.DbQueryAlarmText.VERDICT_UNKNOWN.equals(verdict))
            return Map.of("status", "skipped", "error", "kural değerlendirilemedi — karar verilemedi");
        if (com.sitemonitor.service.dbquery.DbQueryAlarmText.VERDICT_BREACH.equals(verdict))
            return Map.of("status", "down", "error", com.sitemonitor.service.dbquery.DbQueryAlarmText.thresholdError(
                    str(p.get("rule_summary"))));
        return Map.of("status", "up");
    }

    /**
     * Yavaş sorgu yeniden ölçümü (teyit / kurtarma): eşik kapalı → up; sorgu hatası → skipped (kanıt yok); ölçülemedi (izin
     * yok) → teyitte zamanlanmış yavaş ölçüm ({@code evidence}), kurtarmada skipped.
     */
    private Map<String, Object> evalDbQuerySlow(com.sitemonitor.model.DbQueryMonitor m,
                                                com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor anchor, Map<String, Object> evidence) {
        Integer th = m.getSlowQueryMs() != null && m.getSlowQueryMs() > 0 ? m.getSlowQueryMs() : null;
        if (th == null) return Map.of("status", "up");
        Map<String, Object> p = recheckDbQuery(m, com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.RECHECK, anchor);
        if (Boolean.TRUE.equals(p.get("skipped"))) return dbQueryUnmeasured(m, EscalationService.TYPE_DBQUERY_SLOW, p, evidence);
        if (com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(p.get("status")))
            return Map.of("status", "skipped", "error", "sorgu çalıştırılamadı — süre ölçülemedi");
        Long ms = p.get("duration_ms") instanceof Number n ? n.longValue() : null;
        if (ms == null) return Map.of("status", "skipped", "error", "süre ölçülemedi");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", ms >= th ? "down" : "up");
        out.put("duration_ms", ms);
        out.put("threshold_ms", th);
        return out;
    }

    // ── DBQUERY (V-C, 2026-12-31) ────────────────────────────────────────────
    /** Sorgu ÇALIŞTI (FAIL / atlama değil) ve süre var → tabana girer; eşik ihlali / değerlendirilemeyen çalıştırma da ölçümdür. */
    private static boolean dbQueryDurationMeasured(Map<String, Object> r, Long durMs) {
        return r != null && durMs != null && !Boolean.TRUE.equals(r.get("skipped"))
                && !com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(r.get("status"));
    }

    private void baselineDbQueryScheduled(com.sitemonitor.model.DbQueryMonitor m, Map<String, Object> r) {
        if (m == null || r == null) return;
        Long durMs = r.get("duration_ms") instanceof Number n ? n.longValue() : null;
        applyBaselineScheduled(com.sitemonitor.service.baseline.BaselineTypes.DBQUERY, m.getId(), durMs,
                dbQueryDurationMeasured(r, durMs), r);
    }

    /** Elle sonuç — zamanlanmışla AYNI ölçüm kuralı, örnek yazmadan (kopya döner; taban kapalıysa harita aynen). */
    private Map<String, Object> baselineDbQueryManual(com.sitemonitor.model.DbQueryMonitor m, Map<String, Object> r) {
        if (m == null || r == null) return r;
        Long durMs = r.get("duration_ms") instanceof Number n ? n.longValue() : null;
        return baselineManual(com.sitemonitor.service.baseline.BaselineTypes.DBQUERY, m.getId(), durMs,
                dbQueryDurationMeasured(r, durMs), r);
    }

    /** DBQUERY_SLOW bant kaleminin teyit / kurtarma yeniden ölçümü — örnek yazmaz; ölçülemedi / kuruluyor → skipped. */
    private Map<String, Object> evalDbQuerySlowBaseline(com.sitemonitor.model.DbQueryMonitor m,
                                                        com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor anchor) {
        Map<String, Object> p = recheckDbQuery(m, com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.RECHECK, anchor);
        Long ms = p.get("duration_ms") instanceof Number n ? n.longValue() : null;
        return baselineSlowRecheck(com.sitemonitor.service.baseline.BaselineTypes.DBQUERY, m.getId(), ms,
                dbQueryDurationMeasured(p, ms));
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    /** Elle ({@code true} → {@link com.sitemonitor.service.dbquery.DbQueryCheckerService.Run#MANUAL}) ya da zamanlanmış çalıştırma. */
    Map<String, Object> recheckDbQuery(com.sitemonitor.model.DbQueryMonitor m, boolean manual) {
        return recheckDbQuery(m, manual ? com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.MANUAL
                : com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.SCHEDULED);
    }

    /**
     * Bir sorgu çalıştırması (izin türe göre beklenerek — elle ve teyit / kurtarma 10 sn): motoru koşturur, sonucu
     * {@link #recordDbQueryRun} ile kaydeder. Zamanlanmış tarama bunu DEĞİL ayrılmış izinli yolu kullanır
     * ({@link #admitDbQueryRuns}).
     */
    Map<String, Object> recheckDbQuery(com.sitemonitor.model.DbQueryMonitor m,
                                       com.sitemonitor.service.dbquery.DbQueryCheckerService.Run run) {
        return recheckDbQuery(m, run, null);
    }

    /** @param anchor teyit / kurtarmanın değişim tabanı çapası (zinciri başlatan zamanlanmış satır; null = elle kuralı) */
    Map<String, Object> recheckDbQuery(com.sitemonitor.model.DbQueryMonitor m,
                                       com.sitemonitor.service.dbquery.DbQueryCheckerService.Run run,
                                       com.sitemonitor.service.dbquery.DbQueryCheckerService.Anchor anchor) {
        com.sitemonitor.service.dbquery.DbQueryCheckerService.Result res;
        try {
            res = switch (run) {
                case MANUAL -> dbQueryCheckerService.check(m, true);
                case RECHECK -> dbQueryCheckerService.recheck(m, anchor);
                case SCHEDULED -> dbQueryCheckerService.check(m, false);
            };
        } catch (Exception e) {
            // Motor fırlatmaz sözleşmesi — yine de bozulursa hedefin arızası sayılmaz (satır / alarm yok).
            log.warn("Veritabanı sorgu motoru beklenmedik hata verdi ({}): {}", m.getName(), e.getClass().getSimpleName());
            res = null;
        }
        return recordDbQueryRun(m, res, run);
    }

    /** Atlanan çalıştırmanın ham sonucu — hiçbir şey yazılmaz. */
    private static Map<String, Object> dbQuerySkippedResult(String error, String reason) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_SKIPPED);
        out.put("skipped", true);
        out.put("ok", null);   // BİLİNMİYOR — ne çalıştı ne düştü
        out.put("error", error != null ? error : "kontrol yürütülemedi");
        out.put("failure_reason", reason != null ? reason : "DB_BUSY");
        return out;
    }

    /**
     * Bir sorgu çalıştırmasının kaydı: {@code dbquery_checks} + aktivite yazar, mail satırlarını bu pod'un belleğine alır
     * (alarm bildiriminde alarmla saklanır). SKIPPED (izin yok) → hiçbir şey yazılmaz. Satır türü: zamanlanmış, elle
     * ({@code manual = true}) ya da teyit / kurtarma ({@code recheck = true}) — son ikisi bant dışıdır (değişim kuralının
     * tabanı olmaz, inceleme Y1).
     *
     * <p>Döner (ham sonuç — elle "Şimdi kontrol et" ucu ve takipçiden lidere iletilen değerlendirme de bunu kullanır;
     * SATIR VERİSİ İÇERMEZ): {@code status} (OK | BREACH | FAIL | SKIPPED), {@code skipped}, {@code ok} (sorgu çalıştı;
     * SKIPPED'da null), {@code level} (NONE | WARNING | CRITICAL), {@code duration_ms}, {@code row_count},
     * {@code row_count_capped}, {@code metric_value}, {@code slow}, {@code slow_query_ms}, {@code rule_results}
     * (API biçimi), {@code rule_summary}, {@code error} (maskeli), {@code failure_reason}, {@code checked_at} (UTC ISO),
     * {@code sql_hash}, {@code profile_id}, {@code profile_name}, {@code db_type}, {@code check_id}.
     */
    Map<String, Object> recordDbQueryRun(com.sitemonitor.model.DbQueryMonitor m,
                                         com.sitemonitor.service.dbquery.DbQueryCheckerService.Result res,
                                         com.sitemonitor.service.dbquery.DbQueryCheckerService.Run run) {
        boolean manual = run == com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.MANUAL;
        boolean recheck = run == com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.RECHECK;
        if (res == null || com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_SKIPPED.equals(res.status())) {
            return dbQuerySkippedResult(res != null ? res.error() : null, res != null ? res.failureReason() : null);
        }
        boolean failed = com.sitemonitor.service.dbquery.DbQueryCheckerService.STATUS_FAIL.equals(res.status());
        String ts = res.checkedAt() != null && !res.checkedAt().isBlank() ? res.checkedAt() : ISO.format(Instant.now());
        List<Map<String, Object>> rules = com.sitemonitor.service.dbquery.DbQueryAlarmText.toApi(res.ruleResults());
        String level = failed ? com.sitemonitor.service.dbquery.DbQueryEvaluator.LEVEL_NONE
                : (res.level() != null ? res.level() : com.sitemonitor.service.dbquery.DbQueryEvaluator.LEVEL_NONE);
        Long checkId = null;
        try {
            com.sitemonitor.model.DbQueryCheck c = new com.sitemonitor.model.DbQueryCheck();
            c.setMonitorId(m.getId());
            c.setCheckedAt(ts);
            c.setOk(!failed);   // ok = sorgu ÇALIŞTI — eşik ihlali kesinti değildir (SLA / sparkline düşmez)
            c.setStatus(res.status());
            c.setBreachLevel(level);
            c.setDurationMs((int) Math.min(Integer.MAX_VALUE, Math.max(0L, res.durationMs())));
            c.setRowCount(res.rowCount());
            c.setRowCountCapped(res.rowCountCapped());
            c.setMetricValue(res.metricValue());
            c.setRuleResultsJson(com.sitemonitor.service.dbquery.DbQueryAlarmText.toJson(res.ruleResults()));
            c.setSlow(res.slow());
            c.setManual(manual);
            c.setRecheck(recheck);
            c.setInMaintenance(maintenanceMark(m.getName()));   // R1: planlı bakım işareti
            c.setSqlHash(res.sqlHash() != null ? res.sqlHash() : m.getSqlHash());
            c.setWindowEndMs(res.windowEndMs());
            c.setErrorMessage(res.error());
            c.setFailureReason(res.failureReason());
            checkId = dbQueryCheckRepo == null ? null : dbQueryCheckRepo.save(c).getId();
        } catch (Exception e) {
            log.warn("Veritabanı sorgu kontrol kaydı yazılamadı: {} — {}", m.getName(), e.getClass().getSimpleName());
        }
        // Alarm anındaki satırlar: bu pod'un belleğinde (izleme başına en güncel) — alarm bildiriminde alarmla saklanır.
        // Belleği YALNIZ zamanlanmış çalıştırma değiştirir / siler (ikinci tur D-3): teyit / kurtarma ve elle kontrolün sağlıklı
        // sonucu, teyit sürerken açılış postasının satırlarını silmesin.
        if (dbQueryAlertRows != null && run == com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.SCHEDULED) {
            try { dbQueryAlertRows.remember(m.getId(), res); }
            catch (Exception e) { log.debug("Sorgu satırları belleğe alınamadı ({}): {}", m.getName(), e.toString()); }
        }
        // r177 (H-2): ardışık YAPILANDIRMA sorunuyla değerlendirilemeyen ZAMANLANMIŞ çalıştırma sayacı (hedefli UPDATE; elle /
        // teyit satırları sayacı değiştirmez). Sorgu hatası (FAIL) sayacı değiştirmez — o ayrı bir alarm.
        int unknownRuns = m.getUnknownRuns() == null ? 0 : m.getUnknownRuns();
        if (run == com.sitemonitor.service.dbquery.DbQueryCheckerService.Run.SCHEDULED && !failed) {
            boolean config = false;
            for (com.sitemonitor.service.dbquery.DbQueryEvaluator.RuleResult rr : res.ruleResults() == null
                    ? List.<com.sitemonitor.service.dbquery.DbQueryEvaluator.RuleResult>of() : res.ruleResults()) {
                if (rr != null && !rr.evaluated()
                        && com.sitemonitor.service.dbquery.DbQueryEvaluator.isConfigUnevaluable(rr.kind(), rr.note())) config = true;
            }
            if (config) {
                unknownRuns++;
                if (dbQueryMonitorRepo != null && m.getId() != null) {
                    try { dbQueryMonitorRepo.markDbQueryUnknown(m.getId()); }
                    catch (Exception e) { log.debug("Değerlendirilemeyen çalıştırma sayacı yazılamadı ({}): {}", m.getName(), e.toString()); }
                }
            } else if (unknownRuns > 0) {
                unknownRuns = 0;
                if (dbQueryMonitorRepo != null && m.getId() != null) {
                    try { dbQueryMonitorRepo.clearDbQueryUnknown(m.getId()); }
                    catch (Exception e) { log.debug("Değerlendirilemeyen çalıştırma sayacı sıfırlanamadı ({}): {}", m.getName(), e.toString()); }
                }
            }
            m.setUnknownRuns(unknownRuns);
        }
        // D-6: elle kontrol çalıştı → izleme çalışabiliyor; eski "atlandı" dizisi "gecikmiş" göstermesin. Atlanan zamanlanmış
        // dönemin "yeniden dene" girişi KALIR (elle kontrol alarm açmaz — o dönemin değerlendirmesi zamanlanmış çalıştırmada).
        if (manual) clearDbQuerySkipState(m, false);
        String profileName = null, dbType = null;
        Long profileId = res.profileId() != null ? res.profileId() : m.getProfileId();
        if (profileId != null && dbConnectionProfileRepo != null) {
            try {
                var p = dbConnectionProfileRepo.findById(profileId).orElse(null);
                if (p != null) { profileName = p.getName(); dbType = p.getDbType(); }
            } catch (Exception e) {
                log.debug("Sorgu bağlantısı okunamadı ({}): {}", profileId, e.toString());
            }
        }

        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("status", res.status());
        activity.put("ok", !failed);
        activity.put("level", level);
        activity.put("response_ms", res.durationMs());
        if (res.rowCount() != null) activity.put("row_count", res.rowCount());
        if (res.rowCountCapped()) activity.put("row_count_capped", true);
        if (res.metricValue() != null) activity.put("metric_value", res.metricValue());
        if (res.error() != null) activity.put("error", res.error());
        if (res.failureReason() != null) activity.put("failure_reason", res.failureReason());
        activityLog.recordCheck(ActivityLogService.DBQUERY, m.getId(), m.getName(),
                profileName != null ? profileName : m.getName(), m.getTeamId(), manual, manual ? "manual" : "scheduler", activity,
                ActivityLogService.Refs.check(checkId, null, res.failureReason(), null));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", res.status());
        out.put("skipped", false);
        out.put("ok", !failed);
        out.put("level", level);
        out.put("duration_ms", res.durationMs());
        out.put("row_count", res.rowCount());
        out.put("row_count_capped", res.rowCountCapped());
        out.put("metric_value", res.metricValue());
        out.put("slow", res.slow());
        out.put("slow_query_ms", m.getSlowQueryMs());
        out.put("rule_results", rules);
        out.put("rule_summary", failed ? null : com.sitemonitor.service.dbquery.DbQueryAlarmText.breachSummary(rules));
        out.put("error", res.error());
        out.put("failure_reason", res.failureReason());
        out.put("checked_at", ts);
        out.put("sql_hash", res.sqlHash() != null ? res.sqlHash() : m.getSqlHash());
        out.put("unknown_runs", unknownRuns);
        out.put("profile_id", profileId);
        if (profileName != null) out.put("profile_name", profileName);
        if (dbType != null) out.put("db_type", dbType);
        if (checkId != null) out.put("check_id", checkId);
        // V-C: zaman yer tutucularının çözülen değerleri ("sorgu penceresi") — yalnız SQL yer tutucu içeriyorsa
        if (res.queryWindow() != null && !res.queryWindow().isEmpty())
            out.put("query_window", com.sitemonitor.service.dbquery.DbQueryPlaceholders.windowText(res.queryWindow()));
        return out;
    }

    /** Elle "Şimdi kontrol et": tek çalıştırma + kontrol satırı; dönen ham sonuç {@link #evaluateDbQueryNow}'a verilir. */
    public Map<String, Object> triggerDbQueryCheck(com.sitemonitor.model.DbQueryMonitor m) {
        return recheckDbQuery(m, true);
    }

    /** Elle değerlendirme (manual=true: alarm AÇMAZ, yalnız kapanış uzlaştırması) — aynı sonuçla, ikinci çalıştırma yok. */
    @Async("certCheckExecutor")
    public void evaluateDbQueryNow(com.sitemonitor.model.DbQueryMonitor m, Map<String, Object> checkResult) {
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DBQUERY,
                m == null ? null : m.getId(), checkResult)) return;   // çok pod R1-B: takipçi → lider
        try {
            List<MonitoringOutageService.SweepItem> fail = new ArrayList<>(), threshold = new ArrayList<>(), slow = new ArrayList<>();
            addDbQuerySweepItems(m, baselineDbQueryManual(m, checkResult), fail, threshold, slow, false);   // V-C: bant kararı
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_FAIL, fail, true);
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_THRESHOLD, threshold, true);
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_DBQUERY_SLOW, slow, true);
        } catch (Exception e) {
            log.warn("Manuel veritabanı sorgu değerlendirmesi başarısız {}: {}", m == null ? null : m.getName(),
                    e.getClass().getSimpleName());
        }
    }

    // ── Senaryo İzleme (10. tür) — k6 alt süreç sweep'i (bounded executor, scheduler'ı bloklamaz) ──────
    @Scheduled(fixedDelayString = SCRIPTED_SWEEP_TICK, initialDelayString = "95000")
    public void runScriptedChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.scripted.enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        // k6 yoksa PERİYODİK yeniden dene ve SUS-MA. Eskiden burada koşulsuz `return` vardı ve
        // probeK6 yalnız @PostConstruct'ta çalışıyordu: k6'yı taşıyan volume/sidecar geç hazır olursa
        // sentetik izleme sessizce kalıcı ölüyordu (kontrol yok, alarm yok, kayıt yok, log yok).
        if (!scriptedCheckerService.ensureProbed()) {
            if (scriptedMonitorRepo.countByActiveTrue() > 0)
                // Neden metni (inceleme 2026-10-30, L6): ikili VAR ama sürümü desteklenmiyorsa "bulunamadı" denmez.
                log.warn("[K6] Sentetik izleme YÜRÜTÜLMÜYOR — {}. Aktif sentetik monitörler "
                        + "kontrol edilmiyor; scripted.k6.available metriği 0.", k6UnavailableReason());
            return;
        }
        if (!tryAcquireSchedulerLock("scripted-sweep", sweepLockTtlMinutes)) {
            logSkip("Scripted sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try { runScriptedChecksLocked(); }
        finally { releaseSchedulerLock("scripted-sweep"); }
    }

    /** Taklit servislerde (birim testleri) metin yoksa eski sabit metin. */
    private String k6UnavailableReason() {
        String r = scriptedCheckerService.unavailableReason();
        return r == null || r.isBlank() ? "k6 bulunamadı" : r;
    }

    private void runScriptedChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED)) { runScriptedDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<com.sitemonitor.model.ScriptedMonitor> monitors = scriptedMonitorRepo.findByActiveTrue();
        if (orphanCleanupDue("scripted")) cleanupOrphanScriptedAlerts();   // R3-3 B: ayrıştırıldı
        pruneRetainedScripted(monitors);   // k6r B3: duraklatılan izlemenin geri verilen dönemi düşer (harita boşsa tek okuma)
        if (monitors.isEmpty()) return;
        // k6 süreçleri checker'ın SINIRLI havuzunda koşar; submit() ayrı executor'a atar → scheduler bloklanmaz.
        List<Map.Entry<com.sitemonitor.model.ScriptedMonitor, java.util.concurrent.Future<ScriptedCheckerService.ScriptedResult>>> started = new ArrayList<>();
        Set<java.time.LocalDate> holidays = null;   // k6r D2: yalnız zamanlamalı izleme varken okunur (bugünkü yolda hiç)
        for (com.sitemonitor.model.ScriptedMonitor m : monitors) {
            boolean due;
            if (ScriptedSchedule.hasPlan(m)) {   // k6r D2: pencere / yasak / tatil / cron → plan (dbquery kuralı)
                if (holidays == null) holidays = dbQueryHolidays();
                due = scriptedPlanDue(m.getId(), ScriptedSchedule.specOf(m), m.getNextRunAt(), holidays, true);
            } else {
                due = classicCheckDue("scripted", m.getId(), m.getIntervalSeconds());   // R3-3 FX: + bekletilen dönem / klasik damga
            }
            if (!due) continue;
            started.add(Map.entry(m, scriptedCheckerService.submit(m)));
        }
        int checked = 0, skipped = 0, retained = 0;
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        for (var entry : started) {
            com.sitemonitor.model.ScriptedMonitor m = entry.getKey();
            try {
                // Bekleme süresi checker'ın permit beklemesinden KISA OLAMAZ: kısa olursa koşum arka
                // planda tamamlanır ama sonucu hiçbir yere yazılmaz (satır yok, checked_at eskir,
                // alarm çıkmaz) ve monitör ekranda sessizce donar. Tek kaynak: maxWaitSeconds().
                ScriptedCheckerService.ScriptedResult res =
                        entry.getValue().get(ScriptedCheckerService.maxWaitSeconds() + 15,
                                java.util.concurrent.TimeUnit.SECONDS);
                // Altyapı atlaması hedefin arızası DEĞİL: ne kayıt yazılır (uptime kirlenmesin)
                // ne alarm zincirine girer. Aksi halde pool-size darlığı 100 monitörlük filoda
                // toplu YANLIŞ alarm üretiyordu.
                if (ScriptedCheckerService.isSkipped(res)) {
                    skipped++;
                    if (transientScriptedSkip(res)) { retainScriptedPeriod(m); retained++; }   // k6r B3 (+ #2: yalnız GEÇİCİ atlama)
                    continue;
                }
                Map<String, Object> r = persistScripted(m, res, false);
                baselineScriptedScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider)
                addScriptedSweepItems(m, r, sweep, slowSweep);
                checked++;
            } catch (java.util.concurrent.TimeoutException te) {
                // Future'ı BIRAKMA: iptal edilmezse k6 süreci ve permit'i tutmaya devam eder.
                entry.getValue().cancel(true);
                skipped++;
                retainScriptedPeriod(m);   // k6r B3: kayıt yazılmadı → dönem geri verilir
                retained++;
                log.warn("Senaryo sonucu {} sn içinde gelmedi, koşum iptal edildi: {} — bu tur kontrol yazılmadı",
                        ScriptedCheckerService.maxWaitSeconds() + 15, m.getName());
            } catch (Exception e) {
                log.warn("Scripted check failed for {}: {}", m.getName(), e.getMessage());
            }
        }
        if (skipped > 0)
            log.warn("Senaryo sweep: {} kontrol YÜRÜTÜLEMEDİ (k6 havuzu dolu / k6 yok). Kapasite ≈ "
                    + "pool-size × aralık ÷ koşum süresi; scripted.k6.skipped sayacına bakın. {} dönem geri verildi — "
                    + "sonraki tıkta yeniden denenecek.", skipped, retained);
        feedScriptedSweep(sweep, slowSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Scripted checks complete: {} monitors", checked);
    }

    // ── R3-3 B scripted (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ──────────────────────────────────

    /** Öksüz senaryo alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanScriptedAlerts() {
        try {
            java.util.Set<String> names = new java.util.HashSet<>(scriptedMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon (betik / env okunmaz)
            escalationService.resolveOrphanedScriptedAlerts(names);
        } catch (Exception e) {
            log.warn("Öksüz senaryo alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Senaryo alarm pipeline'ı (FAIL önce, SLOW sonra; klasik sıra). */
    private void feedScriptedSweep(List<MonitoringOutageService.SweepItem> sweep,
                                   List<MonitoringOutageService.SweepItem> slowSweep) {
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_SCRIPTED_FAIL, sweep); }
        catch (Exception e) { log.warn("Scripted outage processing failed: {}", e.getMessage(), e); }
        // Yavas kosum alarmi AYRI pipeline: kesinti alarmindan bagimsiz acilir/kapanir (PORT_SLOW deseni).
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_SCRIPTED_SLOW, slowSweep); }
        catch (Exception e) { log.warn("Scripted slow outage processing failed: {}", e.getMessage()); }
    }

    /** Dağıtık kipte senaryo taramasının LİDER görevi: öksüz alarm temizliği (5 dk'da bir). */
    private void runScriptedDuties() {
        if (orphanCleanupDue("scripted")) cleanupOrphanScriptedAlerts();
    }
    // ── /R3-3 B scripted ─────────────────────────────────────────────────────────────────────────────────────────────

    // ── k6r B3 + D2 (2026-10-31): atlanan dönem + zamanlama penceresi / cron ───────────────────────────────────────────

    /**
     * Klasik kipte YÜRÜTÜLEMEYEN koşum (havuz dolu / k6 yok → SKIPPED, ya da sonuç bekleme süresinde gelmedi) dönemini GERİ
     * VERİR (k6r B3): vade ({@code checkDue}) bu tıkta harcanmıştı, kayıt yazılmadı — izleme bir sonraki aralığa dek denenmezdi
     * (havuz darlığında aralığın katları kadar seyrek, sessizce). Dağıtık kipin bekletme haritası ({@link #retainDue}) kullanılır:
     * bir sonraki tıkta {@code classicCheckDue} / {@link #scriptedPlanDue} dönemi BİR KEZ yeniden sunar; yine atlanırsa yine
     * geri verilir (dönem başına sınır yok, tık başına bir deneme). Bekletme {@code CHECK_RETAIN_MAX_MS}'te düşer, liderlik
     * değişince silinir.
     */
    private void retainScriptedPeriod(com.sitemonitor.model.ScriptedMonitor m) {
        if (m == null || m.getId() == null) return;
        try {
            retainDue(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED, List.of(m.getId()));
        } catch (RuntimeException e) {
            log.debug("Senaryo dönemi geri verilemedi ({}): {}", m.getName(), e.toString());
        }
    }

    /**
     * Atlama GEÇİCİ mi (k6r inceleme #2): havuz dolu / sıra beklemesi / kesinti → evet (bir sonraki tık yeniden dener). Dosya
     * okuma engeli ({@code SCRIPT_FILE_READ_BLOCKED}) ve k6 yok / desteklenmiyor ({@code K6_UNAVAILABLE}) KALICIDIR: geri
     * verilseydi her tık bir izin beklemesi, bir atlama sayacı ve yanıltıcı bir "yeniden denenecek" satırı üretirdi —
     * izleme olağan aralığında yeniden denenir.
     */
    static boolean transientScriptedSkip(ScriptedCheckerService.ScriptedResult res) {
        String reason = res == null || res.details() == null ? null : res.details().failureReason();
        if (reason == null) return true;
        return !com.sitemonitor.service.failure.CheckFailureReason.SCRIPT_FILE_READ_BLOCKED.name().equals(reason)
                && !com.sitemonitor.service.failure.CheckFailureReason.K6_UNAVAILABLE.name().equals(reason);
    }

    /** Aktif olmayan (duraklatılan / silinen) izlemenin geri verilen dönemi düşer — devamda zamanlamaya bakmadan koşmasın. */
    private void pruneRetainedScripted(List<com.sitemonitor.model.ScriptedMonitor> active) {
        if (retainedDue.isEmpty()) return;
        java.util.concurrent.ConcurrentHashMap<Long, Long> kept = retainedDue.get(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED);
        if (kept == null || kept.isEmpty()) return;
        Set<Long> ids = new java.util.HashSet<>();
        for (com.sitemonitor.model.ScriptedMonitor m : active) if (m.getId() != null) ids.add(m.getId());
        kept.keySet().retainAll(ids);
        if (kept.isEmpty()) retainedDue.remove(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED, kept);
    }

    /**
     * Zamanlamalı (pencere / yasak pencere / tatil / ek tarih / cron) senaryonun bu tıktaki vadesi (k6r D2) — veritabanı sorgu
     * izlemesinin kuralı ({@link #dbQueryPlan}, saf) ve küme anahtarı {@code scripted:<id>} (klasik vadeyle AYNI anahtar: kip
     * değişince ikinci bir anahtar doğmaz). Hem klasik gövde hem dağıtık gönderim bunu çağırır.
     *
     * <ul>
     *   <li>Geri verilen dönem (atlanan koşum / gönderilemeyen iş) şimdi İZİNLİYSE yeniden sunulur; izin dışıysa düşer
     *       (pencere dışında, tatilde koşulmaz) ve olağan plan karar verir.</li>
     *   <li>Plan ilk kez kuruldu ya da öne çekildi → küme anahtarı sıfırlanır (eski aralık vadesi yeni planın ilk tetiğini
     *       yutmasın); plan değiştiyse {@code next_run_at} hedefli UPDATE ile yazılır.</li>
     *   <li>Çalıştırma kararı kümede tek pod'da: anahtarın sonraki vadesi kendi planımızın sonraki anıdır.</li>
     * </ul>
     *
     * @param classic klasik gövde mi (dağıtık sonuç boşaltıcısına "klasik kontrol başladı" damgası — {@code classicCheckDue} gibi)
     */
    boolean scriptedPlanDue(Long id, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, String storedNext,
                            Set<java.time.LocalDate> holidays, boolean classic) {
        if (id == null) return false;
        String type = com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED;
        Instant now = Instant.ofEpochMilli(scheduleClock.getAsLong());
        if (!retainedDue.isEmpty() && consumeRetainedDue(type, id)) {
            if (safeAllowed(dbQueryScheduling, spec, now, holidays)) {
                if (classic) noteScriptedClassicCheck(id);
                return true;
            }
        }
        Instant cronFloor = parseUtc(storedNext) == null && spec != null
                && com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(spec.mode())
                ? scriptedCronFirstFloor(id, now) : null;
        DbQueryDuePlan plan = dbQueryPlan(dbQueryScheduling, spec, storedNext, now, holidays, cronFloor);
        boolean reset = plan.write() && ("first".equals(plan.reason()) || "replanned".equals(plan.reason()));
        if (reset) {
            // k6r inceleme #5: planı kuran / öne çeken yalnız KOŞULLU yazımı kazanan çağırandır (okunan değer → yeni plan).
            // Klasik gövde ile gönderim aynı anda "first" görürse ikisi de anahtarı sıfırlayıp koşardı (iki koşum); kaybeden
            // ne anahtara dokunur ne koşar — sonraki tık güncel planı okur.
            if (!casScriptedNextRun(id, storedNext, plan.next())) return false;
            resetScriptedClusterKey(id);
        }
        if (plan.run()) {
            long nowMs = now.toEpochMilli();
            long nextMs = plan.next() != null ? plan.next().toEpochMilli() : nowMs + DBQUERY_NEVER_MS;
            long nominal = Math.max(60_000L, nextMs - nowMs);
            if (!clusterDue(type + ":" + id, nominal, (prev, ms) -> nextMs)) return false;
        }
        if (plan.write() && !reset) writeScriptedNextRun(id, storedNext, plan.next());
        if (plan.run() && classic) noteScriptedClassicCheck(id);
        return plan.run();
    }

    /** Koşullu plan yazımı (#5): saklı değer hâlâ okunan değerse yazar; kazanıldıysa true. Hata = kaybedildi (koşulmaz). */
    private boolean casScriptedNextRun(Long id, String storedNext, Instant next) {
        String iso = next == null ? null : ISO.format(next);
        try {
            int n = storedNext == null ? scriptedMonitorRepo.updateNextRunAtIfNull(id, iso)
                    : scriptedMonitorRepo.updateNextRunAtIfEquals(id, storedNext, iso);
            return n > 0;
        } catch (Exception e) {
            log.warn("Senaryonun planı kurulamadı (#{}): {} — sonraki tıkta yeniden denenecek", id, e.getClass().getSimpleName());
            return false;
        }
    }

    /** {@code classicCheckDue} ile aynı damga: devirden önce alınmış dağıtık sonuç bu klasik kontrolün gerisinde kalırsa düşer. */
    private void noteScriptedClassicCheck(Long id) {
        com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
        if (d != null) d.noteClassicCheck(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED, id);
    }

    /**
     * CRON planı sıfırlanınca geri bakış tabanı ({@link #dbQueryCronFirstFloor} ile aynı kural): şimdi − 2 tık, ama son
     * ZAMANLANMIŞ koşumun satırından önce değil. Son satır okunamazsa geri bakış YOK (çift koşum riskine girilmez).
     */
    private Instant scriptedCronFirstFloor(Long id, Instant now) {
        long tick = Math.max(1_000L, classicSweepTickMs(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED));
        Instant floor = now.minusMillis(2 * tick);
        if (scriptedCheckRepo == null) return floor;
        try {
            List<com.sitemonitor.model.ScriptedCheck> last = scriptedCheckRepo.findRecentScheduledByMonitorId(id, 1);
            Instant at = last == null || last.isEmpty() ? null : parseUtc(last.get(0).getCheckedAt());
            return at != null && at.isAfter(floor) ? at : floor;
        } catch (Exception e) {
            log.debug("Senaryonun son koşumu okunamadı (#{}): {}", id, e.toString());
            return null;
        }
    }

    private void writeScriptedNextRun(Long id, String storedNext, Instant next) {
        String iso = next == null ? null : ISO.format(next);
        if (java.util.Objects.equals(iso, storedNext)) return;
        try {
            scriptedMonitorRepo.updateNextRunAt(id, iso);
        } catch (Exception e) {
            log.warn("Senaryonun sonraki koşumu yazılamadı (#{}): {}", id, e.getClass().getSimpleName());
        }
    }

    /** Küme vadesi anahtarını unutur ({@code scripted:<id>}; bu pod'un önbelleği + satır); hata yutulur. */
    private void resetScriptedClusterKey(Long monitorId) {
        if (monitorId == null) return;
        String key = com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED + ":" + monitorId;
        lastMonitorCheckAt.remove(key);
        if (clusterSchedule == null) return;
        try {
            clusterSchedule.forget(key);
        } catch (Exception e) {
            log.warn("Senaryonun küme vadesi sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
        }
    }

    /**
     * Senaryonun zamanlaması değişti (güncelleme / geri yükleme — controller, YALNIZ önce ya da sonra zamanlamalı ise çağırır;
     * k6r D2): plan silinir ({@code next_run_at = NULL}), küme vadesi ve geri verilen dönem sıfırlanır → sonraki tıkta plan
     * YENİ tanımdan kurulur (aralık kipinde şimdi izinliyse hemen, CRON'da sonraki tetik). Fırlatmaz.
     */
    public void scriptedScheduleChanged(long monitorId) {
        java.util.concurrent.ConcurrentHashMap<Long, Long> kept = retainedDue.get(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED);
        if (kept != null) kept.remove(monitorId);
        if (scriptedMonitorRepo != null) {
            try {
                scriptedMonitorRepo.updateNextRunAt(monitorId, null);
            } catch (Exception e) {
                log.warn("Senaryonun planı sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            }
        }
        resetScriptedClusterKey(monitorId);
    }

    /**
     * Tatil takvimi değişti (k6r D2 — {@link #dbQueryCalendarChanged} ile aynı kural, tatil denetleyicisi çağırır): tatile
     * bakan aktif senaryolarda CRON planı silinir (sonraki tıkta yeni takvimle sonraki tetik planlanır, çalıştırmadan), küme
     * vadesi sıfırlanır; aralık kipinde plan silinmez (öne çekilme "replanned" yolunda, eklenen tatil vade anında "izin
     * dışı"). Fırlatmaz.
     */
    public void scriptedCalendarChanged() {
        if (scriptedMonitorRepo == null) return;
        List<Object[]> rows;
        try {
            rows = scriptedMonitorRepo.findHolidayScheduledRows();
        } catch (Exception e) {
            log.warn("Tatil değişimi: senaryo izlemeleri okunamadı — planlar sonraki tıkta kendiliğinden düzelir: {}",
                    e.getClass().getSimpleName());
            return;
        }
        int replanned = 0;
        for (Object[] r : rows == null ? List.<Object[]>of() : rows) {
            Long id = rowLong(r, 0);
            if (id == null) continue;
            Object mode = r.length > 1 ? r[1] : null;
            if (mode != null && com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(String.valueOf(mode).trim())) {
                try {
                    scriptedMonitorRepo.updateNextRunAt(id, null);
                } catch (Exception e) {
                    log.warn("Tatil değişimi: senaryonun planı sıfırlanamadı (#{}): {}", id, e.getClass().getSimpleName());
                    continue;
                }
            }
            resetScriptedClusterKey(id);
            replanned++;
        }
        if (replanned > 0) log.info("Tatil takvimi değişti: {} senaryo izlemesinin planı yeniden kurulacak", replanned);
    }
    // ── /k6r B3 + D2 ─────────────────────────────────────────────────────────────────────────────────────────────────

    // ── Sayfa Hızı zamanlaması (2026-11-15, Sayfa Hızı 2. sürüm madde 14) ─────────────────────────────────────────────
    // Kural sentetik izlemeninkiyle (scriptedPlanDue) AYNI: saf plan dbQueryPlan, küme anahtarı "pagespeed:<id>" (klasik vadeyle
    // aynı anahtar), planı kuran / öne çeken yalnız koşullu yazımı kazanan; tekrar kontrolleri ve "Şimdi kontrol et" plana
    // bakmaz. Sentetik yöntemlerine dokunulmadı (risk ayrımı) — burada aynı adımlar Sayfa Hızı deposuyla.

    /** Zamanlamalı Sayfa Hızı izlemesinin bu tıktaki vadesi (klasik gövde ve dağıtık gönderim çağırır). */
    boolean pageSpeedPlanDue(Long id, com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, String storedNext,
                             Set<java.time.LocalDate> holidays, boolean classic) {
        if (id == null) return false;
        String type = com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED;
        Instant now = Instant.ofEpochMilli(scheduleClock.getAsLong());
        if (!retainedDue.isEmpty() && consumeRetainedDue(type, id)) {
            // Plan sıfırlanmışsa (next_run_at NULL — zamanlama başka podda değişti) bekletilen dönem ESKİ tanımındır: kısa yol
            // kullanılmaz, karar aşağıdaki planla verilir (aksi hâlde art arda iki tıkta iki ölçüm — inceleme L4, 2026-11-15)
            if (parseUtc(storedNext) != null && safeAllowed(dbQueryScheduling, spec, now, holidays)) {
                if (classic) notePageSpeedClassicCheck(id);
                return true;
            }
        }
        Instant cronFloor = parseUtc(storedNext) == null && spec != null
                && com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(spec.mode())
                ? pageSpeedCronFirstFloor(id, now) : null;
        DbQueryDuePlan plan = dbQueryPlan(dbQueryScheduling, spec, storedNext, now, holidays, cronFloor);
        boolean reset = plan.write() && ("first".equals(plan.reason()) || "replanned".equals(plan.reason()));
        if (reset) {
            // Klasik gövde ile gönderim aynı anda "first" görürse yalnız koşullu yazımı kazanan anahtarı sıfırlar ve ölçer
            if (!casPageSpeedNextRun(id, storedNext, plan.next())) return false;
            resetPageSpeedClusterKey(id);
        }
        if (plan.run()) {
            long nowMs = now.toEpochMilli();
            long nextMs = plan.next() != null ? plan.next().toEpochMilli() : nowMs + DBQUERY_NEVER_MS;
            long nominal = Math.max(60_000L, nextMs - nowMs);
            if (!clusterDue(type + ":" + id, nominal, (prev, ms) -> nextMs)) return false;
        }
        if (plan.write() && !reset) writePageSpeedNextRun(id, storedNext, plan.next());
        if (plan.run() && classic) notePageSpeedClassicCheck(id);
        return plan.run();
    }

    private boolean casPageSpeedNextRun(Long id, String storedNext, Instant next) {
        String iso = next == null ? null : ISO.format(next);
        try {
            int n = storedNext == null ? pageSpeedMonitorRepo.updateNextRunAtIfNull(id, iso)
                    : pageSpeedMonitorRepo.updateNextRunAtIfEquals(id, storedNext, iso);
            return n > 0;
        } catch (Exception e) {
            log.warn("Sayfa Hızı izlemesinin planı kurulamadı (#{}): {} — sonraki tıkta yeniden denenecek", id, e.getClass().getSimpleName());
            return false;
        }
    }

    private void notePageSpeedClassicCheck(Long id) {
        com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
        if (d != null) d.noteClassicCheck(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED, id);
    }

    /**
     * CRON planı sıfırlanınca geri bakış tabanı: şimdi − 2 tık, ama son ölçüm satırından önce değil (Sayfa Hızı ölçüm satırı
     * zamanlanmış / elle ayrımı taşımaz — elle bir ölçüm de taban sayılır: kaçan tetik koşulmaz, çift ölçüm olmaz). Son satır
     * okunamazsa geri bakış YOK.
     */
    private Instant pageSpeedCronFirstFloor(Long id, Instant now) {
        long tick = Math.max(1_000L, classicSweepTickMs(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED));
        Instant floor = now.minusMillis(2 * tick);
        if (pageSpeedCheckRepo == null) return floor;
        try {
            Instant at = pageSpeedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id)
                    .map(c -> parseUtc(c.getCheckedAt())).orElse(null);
            return at != null && at.isAfter(floor) ? at : floor;
        } catch (Exception e) {
            log.debug("Sayfa Hızı izlemesinin son ölçümü okunamadı (#{}): {}", id, e.toString());
            return null;
        }
    }

    private void writePageSpeedNextRun(Long id, String storedNext, Instant next) {
        String iso = next == null ? null : ISO.format(next);
        if (java.util.Objects.equals(iso, storedNext)) return;
        try {
            // Koşullu (inceleme L5, 2026-11-15): tık okuduktan sonra kullanıcı zamanlamayı değiştirip planı sıfırladıysa eski
            // tanımın sonraki zamanı yeni planın üstüne yazılmaz — satır değişmişse yazım 0 satır, sonraki tık yeni planı kurar
            if (storedNext == null) pageSpeedMonitorRepo.updateNextRunAtIfNull(id, iso);
            else pageSpeedMonitorRepo.updateNextRunAtIfEquals(id, storedNext, iso);
        } catch (Exception e) {
            log.warn("Sayfa Hızı izlemesinin sonraki ölçümü yazılamadı (#{}): {}", id, e.getClass().getSimpleName());
        }
    }

    private void resetPageSpeedClusterKey(Long monitorId) {
        if (monitorId == null) return;
        String key = com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED + ":" + monitorId;
        lastMonitorCheckAt.remove(key);
        if (clusterSchedule == null) return;
        try {
            clusterSchedule.forget(key);
        } catch (Exception e) {
            log.warn("Sayfa Hızı izlemesinin küme vadesi sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
        }
    }

    /**
     * Sayfa Hızı izlemesinin zamanlaması değişti (güncelleme / geri yükleme — controller YALNIZ önce ya da sonra zamanlamalı
     * ise çağırır): plan silinir, küme vadesi ve geri verilen dönem sıfırlanır → sonraki tıkta plan YENİ tanımdan kurulur.
     * Fırlatmaz.
     */
    public void pageSpeedScheduleChanged(long monitorId) {
        java.util.concurrent.ConcurrentHashMap<Long, Long> kept = retainedDue.get(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED);
        if (kept != null) kept.remove(monitorId);
        if (pageSpeedMonitorRepo != null) {
            try {
                pageSpeedMonitorRepo.updateNextRunAt(monitorId, null);
            } catch (Exception e) {
                log.warn("Sayfa Hızı izlemesinin planı sıfırlanamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            }
        }
        resetPageSpeedClusterKey(monitorId);
    }

    /**
     * Tatil takvimi değişti (sentetik izlemenin kuralı): tatile bakan aktif izlemelerde CRON planı silinir, küme vadesi
     * sıfırlanır; aralık kipinde plan silinmez. Fırlatmaz.
     */
    public void pageSpeedCalendarChanged() {
        if (pageSpeedMonitorRepo == null) return;
        List<Object[]> rows;
        try {
            rows = pageSpeedMonitorRepo.findHolidayScheduledRows();
        } catch (Exception e) {
            log.warn("Tatil değişimi: Sayfa Hızı izlemeleri okunamadı — planlar sonraki tıkta kendiliğinden düzelir: {}",
                    e.getClass().getSimpleName());
            return;
        }
        int replanned = 0;
        for (Object[] r : rows == null ? List.<Object[]>of() : rows) {
            Long id = rowLong(r, 0);
            if (id == null) continue;
            Object mode = r.length > 1 ? r[1] : null;
            if (mode != null && com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(String.valueOf(mode).trim())) {
                try {
                    pageSpeedMonitorRepo.updateNextRunAt(id, null);
                } catch (Exception e) {
                    log.warn("Tatil değişimi: Sayfa Hızı izlemesinin planı sıfırlanamadı (#{}): {}", id, e.getClass().getSimpleName());
                    continue;
                }
            }
            resetPageSpeedClusterKey(id);
            replanned++;
        }
        if (replanned > 0) log.info("Tatil takvimi değişti: {} Sayfa Hızı izlemesinin planı yeniden kurulacak", replanned);
    }
    // ── /Sayfa Hızı zamanlaması ──────────────────────────────────────────────────────────────────────────────────────

    /** Bir senaryo kontrol sonucundan SweepItem üretir: SCRIPTED_FAIL (up=PASS) ve opsiyonel SCRIPTED_SLOW. */
    private void addScriptedSweepItems(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> r,
                                       List<MonitoringOutageService.SweepItem> sweep,
                                       List<MonitoringOutageService.SweepItem> slowSweep) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("name", m.getName());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", m.getConfirmAttempts());
        ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() != null ? m.getConfirmIntervalSeconds() * 1000L : null);
        ctx.put("monitor_recovery_checks", m.getRecoveryChecks());
        ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() != null ? m.getRecoveryIntervalSeconds() * 1000L : null);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        ctx.put("scripted_status", r.get("status"));
        if (r.get("checks_failed") != null) ctx.put("checks_failed", r.get("checks_failed"));
        if (r.get("output_tail") != null) ctx.put("output_tail", r.get("output_tail"));
        if (r.get("failed_checks") != null) ctx.put("failed_checks", r.get("failed_checks"));
        // Sebep e-posta şablonuna da geçsin: "Başarısız Check'ler" listesi NEYİN düştüğünü söyler,
        // NEDEN düştüğünü değil (bağlantı reddi / DNS / TLS / istek zaman aşımı).
        if (r.get("error") != null) ctx.put("error", r.get("error"));
        boolean up = Boolean.TRUE.equals(r.get("up"));
        String detail = (String) r.get("detail");
        Map<String, Object> failCtx = new LinkedHashMap<>(ctx);
        if (!up) putFailureClass(failCtx, r);   // İ1 madde 6 — yavaşlık kalemine taşınmaz
        sweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_SCRIPTED_FAIL, m.getName(), detail,
                up, up ? null : detail, chanCtx(failCtx, m),
                () -> { Map<String, Object> p = recheckScripted(m, false);
                        // "skipped" ÜÇÜNCÜ bir cevap: kontrol yürütülemediyse ne up ne down deriz.
                        // "down" desek havuz darlığı sahte kesinti TEYİT ederdi; "up" desek gerçek
                        // bir kesintiyi sessizce kapatırdı. Teyit zinciri bunu kanıt saymaz.
                        if (Boolean.TRUE.equals(p.get("skipped")))
                            return Map.of("status", "skipped", "error", String.valueOf(p.get("error")));
                        return Map.of("status", Boolean.TRUE.equals(p.get("up")) ? "up" : "down"); }));

        // Taban çizgisi AÇIK → sabit eşik yerine öğrenen bant yolu (CTX_ON yalnız ölçülen = PASS + süre olduğunda set edilir).
        if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON))) {
            MonitoringOutageService.SweepItem bi = scriptedBaselineSlowItem(m, r);
            if (bi != null) slowSweep.add(bi);
            return;
        }
        // ── SCRIPTED_SLOW (opt-in) ───────────────────────────────────────────────────────────
        // Ozellik KAPALIYSA sentetik "up" uretilir: boylece daha once acilmis bir SLOW alarmi asili kalmaz.
        // Ozellik aciksa ve kosum DUSTUYSE ya da sure yoksa kalem HIC uretilmez (O-2, asagida) — "olculemedi"
        // saglikli sayilmaz. Dusen kosumda sure anlamsizdir (timeout'ta tavan degeri olcerdik); o durumu
        // SCRIPTED_FAIL anlatir, SLOW ikinci kez bagirmaz.
        Map<String, Object> slowCtx = new LinkedHashMap<>(ctx);
        int slowTh = slowThresholdFor(m);
        slowCtx.put("threshold_ms", slowTh);
        // persistScripted sureyi "response_ms" adiyla dondurur (tum turlerde ortak ad);
        // alarm ctx'inde ise sentetigin dilinde "duration_ms" olarak tasinir.
        Long durMs = r.get("response_ms") instanceof Number dn ? dn.longValue() : null;
        if (durMs != null) slowCtx.put("duration_ms", durMs);
        boolean slowEnabled = Boolean.TRUE.equals(m.getSlowResponseEnabled());
        // O-2 (2026-09-29): "ölçülemedi" SAĞLIKLI DEĞİLDİR. Özellik açıkken koşum düştüyse (süre anlamsız) ya da süre
        // yoksa SLOW kalemi ÜRETİLMEZ — ne sayacı artırır ne sıfırlar; açık SLOW alarmı, FAIL alarmının sürdüğü sırada
        // kanıtsız "ÇÖZÜLDÜ" diye kapanmaz. Özellik kapalıysa sentetik "up" (asılı kalmış alarmı kapatır) aynen sürer.
        if (slowEnabled && (!up || durMs == null)) return;
        boolean slowDown = slowEnabled && up && durMs != null && durMs > slowTh;
        slowSweep.add(new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_SCRIPTED_SLOW, m.getName(),
                durMs != null ? durMs + " ms" : "slow",
                !slowDown, null, chanCtx(slowCtx, m),
                () -> evalScriptedSlow(m)));
    }

    /** SCRIPTED_SLOW esigi (ms): monitorde bos ise genel ayar, o da yoksa 15000. */
    private int slowThresholdFor(com.sitemonitor.model.ScriptedMonitor m) {
        if (m.getSlowThresholdMs() != null && m.getSlowThresholdMs() > 0) return m.getSlowThresholdMs();
        return appSettings.getInt("site.monitor.scripted.slow-threshold-ms", 15000);
    }

    /**
     * Yavas kosum yeniden-olcumu (SCRIPTED_SLOW teyit/recovery re-check'i) — TAZE kosum.
     *
     * <p>Uc cevap uretir, ikisi degil: kontrol yurutulemediyse (k6 havuzu dolu / k6 yok)
     * {@code "skipped"} doner ve teyit zinciri kanit saymaz. "down" desek havuz darligi sahte bir
     * yavaslik TEYIT ederdi; "up" desek gercek bir yavaslamayi sessizce kapatirdi.
     * Alarmi kapali monitor → "up". DUSEN kosum → "skipped" (O-2, 2026-09-29: sure anlamsiz = kanit yok; eskiden
     * "up" donup kurtarma zincirinde acik SLOW alarmini senaryo FAIL iken kapatiyordu).
     */
    private Map<String, Object> evalScriptedSlow(com.sitemonitor.model.ScriptedMonitor m) {
        Map<String, Object> out = new LinkedHashMap<>();
        int th = slowThresholdFor(m);
        out.put("threshold_ms", th);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) { out.put("status", "up"); return out; }
        Map<String, Object> p = recheckScripted(m, false);
        if (Boolean.TRUE.equals(p.get("skipped"))) {
            out.put("status", "skipped");
            out.put("error", String.valueOf(p.get("error")));
            return out;
        }
        Long ms = p.get("response_ms") instanceof Number n ? n.longValue() : null;
        if (ms != null) out.put("duration_ms", ms);
        if (!Boolean.TRUE.equals(p.get("up")) || ms == null) {   // O-2: dusen/olculemeyen kosum → kanit yok
            out.put("status", "skipped");
            out.put("error", "koşum başarısız — süre ölçülemedi");
            return out;
        }
        out.put("status", ms > th ? "down" : "up");
        return out;
    }

    /** k6'yı çalıştır + ScriptedCheck yaz + activity + out map. (Manuel tetik + SweepItem recheck lambda kullanır.) */
    public Map<String, Object> recheckScripted(com.sitemonitor.model.ScriptedMonitor m, boolean manual) {
        // D-10 (2026-09-29): elle koşum ve elle kontrolün başlattığı kurtarma zinciri ELLE k6 kotasından koşar
        // (havuzun son izni zamanlanmış koşumlara kalır); zincirin satırları da elle kökenli işaretlenir.
        boolean manualOrigin = manual || ScriptedCheckerService.manualQuotaActive();
        // k6r inceleme #1 (2026-10-31): manual=false çağrısı TEYİT / KURTARMA zincirinin yeniden kontrolüdür (sweep kalemi
        // lambdası, yavaşlık teyidi) — satır recheck=true yazılır; anomali serisi ve "zamanlanmış koşum" metrikleri saymaz.
        return persistScripted(m, manual ? scriptedCheckerService.runManual(m) : scriptedCheckerService.run(m), manualOrigin,
                !manual);
    }

    private Map<String, Object> persistScripted(com.sitemonitor.model.ScriptedMonitor m,
                                                ScriptedCheckerService.ScriptedResult res, boolean manual) {
        return persistScripted(m, res, manual, false);
    }

    /** @param recheck teyit / kurtarma zinciri yeniden kontrolü (satır {@code recheck=true}; anomali serisi saymaz). */
    private Map<String, Object> persistScripted(com.sitemonitor.model.ScriptedMonitor m,
                                                ScriptedCheckerService.ScriptedResult res, boolean manual, boolean recheck) {
        // Kontrol YÜRÜTÜLEMEDİYSE (k6 yok / havuz dolu) hiçbir şey kaydedilmez: uptime serisine
        // sahte bir başarısızlık, alarm zincirine sahte bir kanıt girmesin. Çağıran "skipped"
        // görür; manuel tetikte kullanıcıya sebep, teyit zincirinde ise zinciri iptal ettirir.
        if (ScriptedCheckerService.isSkipped(res)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", ScriptedCheckerService.STATUS_SKIPPED);
            out.put("skipped", true);
            out.put("up", null);              // BİLİNMİYOR — ne up ne down
            out.put("error", res.error());
            log.warn("Senaryo kontrolü yürütülemedi ({}): {}", m.getName(), res.error());
            return out;
        }
        // ok ile up BİLİNÇLİ olarak ayrışır — CONFIG_ERROR'da (http/page türleri) uygulanan aynı desen.
        //   ok  = "bu koşum doğrulanmış sağlık üretti mi?"  → uptime serisine ve rollup'a gider
        //   up  = "hedef çökük mü, birini çağıralım mı?"    → alarm zincirine gider
        // NO_CHECKS (script koştu ama hiçbir şey doğrulamadı) yapılandırma kusurudur: kayıt hatalı
        // sayılır (uptime düşer, sessiz başarı riski kapanır) ama kimse çağrılmaz — hedef pekâlâ
        // sağlıklı olabilir. no-checks-policy=FAIL ile alarm da açılabilir.
        boolean ok = res.ok();
        boolean noChecks = "NO_CHECKS".equals(res.status());
        boolean up = ok || (noChecks && !scriptedCheckerService.noChecksAlarms());
        String ts = ISO.format(java.time.Instant.now());
        com.sitemonitor.model.ScriptedCheck scriptedWritten = null;
        try {
            com.sitemonitor.model.ScriptedCheck c = new com.sitemonitor.model.ScriptedCheck();
            c.setMonitorId(m.getId());
            c.setOk(ok);
            c.setStatus(res.status());
            c.setDurationMs(res.durationMs());
            c.setExitCode(res.exitCode());
            c.setChecksPassed(res.checksPassed());
            c.setChecksFailed(res.checksFailed());
            c.setIterationMs(res.iterationMs());
            c.setHttpReqAvgMs(res.httpReqAvgMs());
            c.setHttpReqP95Ms(res.httpReqP95Ms());
            c.setChecksJson(res.checksJson());
            c.setOutputTail(res.outputTail());
            c.setError(res.error());
            c.setManual(manual);   // 2026-09-29: anomali serisi yalnız zamanlanmış koşumları sayar
            if (recheck) c.setRecheck(Boolean.TRUE);   // k6r inceleme #1: zincir adımı (zamanlanmış koşum NULL kalır)
            c.setInMaintenance(maintenanceMark(m.getName()));   // R1: planlı bakım işareti
            c.setViaProxy(res.viaProxy());
            c.setScriptVersion(m.getScriptVersion());
            c.setK6Version(fitK6Version(res.k6Version()));
            // Koşum verisi (2026-10-31, k6 inceleme D1): adımlar, eşikler, TLS, neden kodu, bağlam — MASKELİ üretildi.
            var d = res.details();
            if (d != null) {
                c.setStepsJson(d.stepsJson());
                c.setStepsTruncated(d.stepsTruncated() ? Boolean.TRUE : null);
                c.setThresholdsJson(d.thresholdsJson());
                c.setTlsJson(d.tlsJson());
                c.setFailureReason(fitFailureReason(d.failureReason()));
                c.setFailureDetail(d.failureDetail());
                c.setContextJson(d.contextJson());
            }
            var ph = res.phases();
            if (ph != null) {
                c.setReqBlockedMs(ph.blockedMs());
                c.setReqConnectingMs(ph.connectingMs());
                c.setReqTlsMs(ph.tlsMs());
                c.setReqSendingMs(ph.sendingMs());
                c.setReqWaitingMs(ph.waitingMs());
                c.setReqReceivingMs(ph.receivingMs());
                c.setDataSent(ph.dataSent());
                c.setDataReceived(ph.dataReceived());
            }
            c.setCheckedAt(ts);
            com.sitemonitor.model.ScriptedCheck savedScripted = scriptedCheckRepo.save(c);
            scriptedWritten = savedScripted != null ? savedScripted : c;
        } catch (Exception e) {
            log.warn("Senaryo kaydı yazılamadı: {} — {}", m.getName(), e.getMessage());
        }

        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("status", res.status());
        activity.put("ok", ok);          // aktivite akışı SAĞLIĞI kaydeder, alarm kararını değil
        activity.put("checks_passed", res.checksPassed());
        activity.put("checks_failed", res.checksFailed());
        activity.put("response_ms", res.durationMs());
        if (res.error() != null) activity.put("error", res.error());
        activityLog.recordCheck(ActivityLogService.SCRIPTED, m.getId(), m.getName(), m.getName(),
                m.getTeamId(), manual, manual ? "manual" : "scheduler", activity, ActivityLogService.refs(scriptedWritten));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", res.status());
        out.put("up", up);
        out.put("error", res.error());
        out.put("detail", scriptedDetail(res));
        out.put("response_ms", res.durationMs());
        if (res.checksFailed() != null) out.put("checks_failed", res.checksFailed());
        if (res.outputTail() != null) out.put("output_tail", res.outputTail());
        out.put("failed_checks", failedCheckNames(res.checksJson()));

        // ── L3: anomali guard'ı — KAYIT YAZILDIKTAN SONRA ────────────────────────────────
        // Sıra önemli: guard ardışık zaman aşımı serisini `scripted_checks` üzerinden okuyor,
        // yani bu koşumun satırı DB'de olmalı. ELLE koşum guard'ı TETİKLEMEZ (2026-09-29): izlemeyi
        // kapatma + KRİTİK bildirim yalnız zamanlanmış koşumlardan (bkz. ScriptedAnomalyGuard.evaluate).
        // Guard bir GÜVENLİK AĞI'dır, kontrol hattının bir parçası değil: buradaki bir arıza
        // koşumun kaydedilmesini ya da sweep sonucunun üretilmesini ASLA engellememeli.
        // (Guard'ın kendi içi de sessiz; bu ikinci kemer enjeksiyonun hiç yapılmadığı yolları
        // da kapsıyor — aksi halde tek bir null bütün senaryo sweep'ini sessizce düşürürdü.)
        try {
            String disabled = scriptedAnomalyGuard == null ? null : scriptedAnomalyGuard.evaluate(m, res, manual, recheck);
            if (disabled != null) {
                out.put("disabled", true);
                out.put("disabled_reason", disabled);
            }
        } catch (Exception e) {
            log.warn("Anomali guard'ı çalıştırılamadı ({}): {}", m.getName(), e.toString());
        }
        return out;
    }

    /** Neden kodu yalnız katalogdaysa ve kolona (VARCHAR(40)) sığıyorsa yazılır. */
    static String fitFailureReason(String code) {
        if (code == null || code.isBlank() || code.length() > 40) return null;
        return com.sitemonitor.service.failure.CheckFailureReason.CODES.contains(code) ? code : null;
    }

    /** k6 sürüm metni kolona (VARCHAR(20)) sığsın — bilinmeyen biçimde uzun bir çıktı kaydı düşürmesin. */
    static String fitK6Version(String v) {
        if (v == null || v.isBlank()) return null;
        String s = v.strip();
        return s.length() <= 20 ? s : s.substring(0, 20);
    }

    /**
     * "FAIL — 3✓/1✗ — Request Failed … request timeout" gibi kısa insan-okur özet.
     *
     * <p>SEBEP, check sayacı olsa da eklenir. Eskiden yalnız {@code checksFailed == null} iken
     * ekleniyordu; oysa en sık gerçek arıza biçiminde (istek düştü → check'ler de düştü) sayaç DOLU
     * olur ve nöbetçiye giden alarmda sebep hiç yer almazdı: "sentetik testi başarısız — 1✓/2✗"
     * deyip susuyordu (2026-08: 288 koşum boyunca "request timeout" e-postaya hiç girmedi).
     */
    static String scriptedDetail(ScriptedCheckerService.ScriptedResult res) {
        StringBuilder sb = new StringBuilder(res.status());
        if (res.checksPassed() != null || res.checksFailed() != null)
            sb.append(" — ").append(res.checksPassed() != null ? res.checksPassed() : 0).append("✓/")
              .append(res.checksFailed() != null ? res.checksFailed() : 0).append("✗");
        if (res.error() != null) sb.append(" — ").append(oneLine(res.error()));
        return sb.toString();
    }

    private static final int DETAIL_MAX_CHARS = 300;

    /**
     * Çok satırlı hata metnini alarm başlığına sığacak TEK satıra indirir.
     *
     * <p>Bu değer alarm {@code detail}'ine ve oradan e-postaya gidiyor. {@code error} artık çok
     * satırlı bir Babel kod çerçevesi taşıyabiliyor (sözdizimi hatalarında, 8+ satır); tamamını
     * alarm başlığına koymak hem maili hem bildirim listesini bozar. Tam metin zaten
     * {@code output_tail} ile ayrı alanda taşınıyor.
     *
     * <p>İlk İKİ satır alınır, tek satır değil: {@code summarizeError} birinci satıra yalnız
     * etiketi ({@code "script çalışma-zamanı hatası (çıkış 107):"}) koyuyor, asıl sebep ikinci
     * satırda. Yalnız ilki alınsaydı alarm hatanın ne olduğunu hiç söylemezdi.
     */
    static String oneLine(String error) {
        String[] all = error.split("\\R");
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (String raw : all) {
            String s = raw.strip();
            if (s.isEmpty()) continue;
            if (used == 2) { sb.append(" …"); break; }
            if (used > 0) sb.append(' ');
            sb.append(s);
            used++;
        }
        String out = sb.toString();
        return out.length() > DETAIL_MAX_CHARS ? out.substring(0, DETAIL_MAX_CHARS) + " …" : out;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper SCRIPTED_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** checksJson'dan başarısız check adları (mail "başarısız check listesi" için). */
    private String failedCheckNames(String checksJson) {
        if (checksJson == null || checksJson.isBlank()) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode arr = SCRIPTED_JSON.readTree(checksJson);
            List<String> failed = new ArrayList<>();
            if (arr.isArray()) for (com.fasterxml.jackson.databind.JsonNode n : arr)
                if (!n.path("passed").asBoolean(true)) failed.add(n.path("name").asText(""));
            return failed.isEmpty() ? null : String.join("\n", failed);
        } catch (Exception e) { return null; }
    }

    /** Manuel tetik (controller). */
    public Map<String, Object> triggerScriptedCheck(com.sitemonitor.model.ScriptedMonitor m) {
        return recheckScripted(m, true);
    }

    /**
     * Manuel "Şimdi Çalıştır" için sanal-thread havuzu.
     *
     * <p>Gerçek eşzamanlılık zaten {@code ScriptedCheckerService}'in semaforuyla (pool-size,
     * varsayılan 2) sınırlı; burada bekleyen thread'ler yalnız park eder. Sanal thread oldukları
     * için maliyetleri ihmal edilebilir, ayrıca monitör başına manuel-tetik cooldown'u (varsayılan
     * 20 sn) kuyruğun şişmesini engelliyor.
     */
    private final java.util.concurrent.ExecutorService manualRunPool =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Kapanışta havuzu kapat (2026-08-20 bellek denetimi). Üretimde etkisi ~sıfırdır (JVM zaten
     * ölüyor, sanal thread'ler daemon); değeri TEST ve context-refresh senaryolarındadır: kapatılmayan
     * her havuz, süit boyunca açılıp kapanan onlarca Spring context'inde arkasında iş parçacığı ve
     * bağlı nesne bırakır. Kod tabanındaki diğer tüm executor'lar (@PreDestroy'lu MonitoringOutage,
     * EmailNotification, PageChecker, ScriptedChecker, HttpChecker) bu deseni izliyor; burası
     * eksik kalmıştı.
     */
    void shutdownManualRunPool() {
        manualRunPool.shutdown();
        try {
            if (!manualRunPool.awaitTermination(com.sitemonitor.config.ShutdownDeadline.waitMs(5_000L), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                manualRunPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            manualRunPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Manuel kontrolü İSTEK THREAD'İNİN DIŞINDA başlatır ve {@link Future} döner.
     *
     * <p>Neden gerekli: senaryo kontrolü script'in kendi timeout'u kadar sürebiliyor (tavan 180 sn).
     * Senkron çalıştırıldığında HTTP isteği o kadar bloke kalıyor ve ters-vekil (NetScaler) daha
     * önce kopartıyordu: kullanıcı <b>504 "Gateway timeout"</b> görüyor, oysa kontrol sorunsuz
     * koşup kaydediliyor. Yani buton, işi başarıyla yaptığı hâlde hata veriyordu.
     *
     * <p>{@code recheckScripted} zaten arka plan sweep'inden çağrılıyor; istek bağlamına bağımlı
     * değildir. İstisnalar burada loglanır, yutulmaz.
     */
    public Future<Map<String, Object>> triggerScriptedCheckAsync(com.sitemonitor.model.ScriptedMonitor m) {
        // Aktivite satırının aktörü + istek kimliği (2026-11-05): koşum sanal iş parçacığında — oturum orada okunamaz.
        ActivityLogService.Context activityContext = ActivityLogService.captureContext();
        return manualRunPool.submit(() -> {
            try {
                Map<String, Object> r = activityContext.call(() -> recheckScripted(m, true));
                // Değerlendirme BURADA yapılır, ucun beklemesinden BAĞIMSIZ olarak. Eskiden uç ayrıca
                // evaluateScriptedNow(m) çağırıyordu; o da kendi k6 koşumunu başlatıyordu → tek tıkla
                // İKİ süreç, iki ScriptedCheck satırı, iki permit. Yarışta recheckScripted "skipped"
                // dönünce teyit zinciri "kanıt yok ⇒ iptal" deyip alarmı sessizce düşürüyordu.
                // Uç kısa bekleme sonunda zaman aşımına düşse bile alarm değerlendirmesi kaybolmaz.
                // O-2 (2026-09-29): koşum YÜRÜTÜLEMEDİYSE (k6 havuzu dolu / k6 yok) değerlendirme YOK — zamanlanmış
                // sweep'in kuralı (SKIPPED kaleme girmez). Eskiden FAIL kalemi DOWN sayılıyor (sahte kardeş gözlemi)
                // ve SLOW kalemi "sağlıklı" sayılıp açık SCRIPTED_SLOW alarmını kanıtsız kapatabiliyordu.
                if (Boolean.TRUE.equals(r.get("skipped"))) {
                    log.info("Elle senaryo koşumu yürütülemedi — alarm değerlendirmesi atlandı: {} — {}", m.getName(), r.get("error"));
                } else {
                    evaluateScriptedNow(m, r);
                }
                return r;
            } catch (RuntimeException e) {
                log.error("Manuel senaryo kontrolü başarısız (monitor={} id={})", m.getName(), m.getId(), e);
                throw e;
            }
        });
    }

    // ── HTTP SSL + Domain (WHOIS/RDAP) yavaş sweep'i — sıcak uptime döngüsünden AYRI (tek-pod perf) ──
    /** HTTP SSL + alan adı turu aralığı (ms) — küme tur kaydı ({@code round:http-ssl-domain}) bununla ilerler. */
    @Value("${site.monitor.http.ssl-domain-interval-ms:86400000}")
    private long httpSslDomainIntervalMs = 86_400_000L;

    // 2026-10-09: günlük aralık küme tur kaydından (bkz. ROUND_TICK) — RDAP sorguları pod başına yinelenmesin.
    @Scheduled(fixedDelayString = ROUND_TICK, initialDelayString = "120000")
    public void runHttpSslDomainChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.http.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!roundMayBeDue("http-ssl-domain", httpSslDomainIntervalMs)) return;
        if (!tryAcquireSchedulerLock("http-ssl-domain-sweep", sweepLockTtlMinutes)) {
            logSkip("HTTP SSL/Domain sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            if (!claimRound("http-ssl-domain", httpSslDomainIntervalMs)) return;
            boolean done = false;
            try {
                runHttpSslDomainChecksLocked();
                done = true;
            } finally {
                finishRound("http-ssl-domain", done && isSweepLeader());   // iki aşamalı tur (MP-15)
            }
        } finally {
            releaseSchedulerLock("http-ssl-domain-sweep");
        }
    }

    /** Yavaş döngü: SSL (cert checker) + Domain (RDAP) değerlendirir; her ikisi de teyitsiz eşik durumu.
     *  Toggle kapalıysa lingering alarmı kurtarmak için sentetik "up" gönderilir. */
    private void runHttpSslDomainChecksLocked() {
        List<HttpMonitor> monitors = httpMonitorRepo.findByActiveTrue();
        if (monitors.isEmpty()) return;
        List<MonitoringOutageService.SweepItem> sslSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> domainSweep = new ArrayList<>();
        // Faz 1: SSL değerlendirmesi paralel başlar (F1); Domain (RDAP) SIRALI kalır (registry-dostu —
        // domain sweep'lerindeki bilinçli seri akışla aynı gerekçe). Toggle kapalıysa task başlatılmaz.
        List<java.util.AbstractMap.SimpleEntry<HttpMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (HttpMonitor m : monitors) {
            boolean sslOn = Boolean.TRUE.equals(m.getCheckSslErrors()) || Boolean.TRUE.equals(m.getSslExpiryReminders());
            started.add(new java.util.AbstractMap.SimpleEntry<>(m, sslOn ? startNetworkCheck(() -> evalHttpSsl(m)) : null));
        }
        // Faz 2: sıralı işleme — SSL exception'ı o monitörün domain eval'ini bugünkü gibi atlatır (tek try).
        for (var entry : started) {
            HttpMonitor m = entry.getKey();
            try {
                if (entry.getValue() != null) {
                    Map<String, Object> ev = entry.getValue().get();
                    Map<String, Object> ctx = sslDomainCtx(m);
                    if (ev.get("ssl_days_remaining") != null) ctx.put("ssl_days_remaining", ev.get("ssl_days_remaining"));
                    if (ev.get("detail") != null) ctx.put("detail", ev.get("detail"));
                    // O-A3-2: "skipped" (veri yok) kalem ÜRETMEZ — ne açar ne kapatır ne sayacı sıfırlar.
                    if (!"skipped".equals(ev.get("status"))) sslSweep.add(new MonitoringOutageService.SweepItem(
                            EscalationService.TYPE_HTTP_SSL, m.getUrl(),
                            String.valueOf(ev.getOrDefault("detail", "SSL")),
                            "up".equals(ev.get("status")), (String) ev.get("error"),
                            chanCtx(ctx, m), () -> evalHttpSsl(m)));
                } else {
                    sslSweep.add(upItem(EscalationService.TYPE_HTTP_SSL, m, "SSL"));   // toggle kapalı → lingering alarmı kurtar
                }
                if (Boolean.TRUE.equals(m.getDomainExpiryReminders())) {
                    Map<String, Object> ev = evalHttpDomain(m);
                    Map<String, Object> ctx = sslDomainCtx(m);
                    if (ev.get("domain") != null) ctx.put("domain", ev.get("domain"));
                    if (ev.get("domain_days_remaining") != null) ctx.put("domain_days_remaining", ev.get("domain_days_remaining"));
                    if (!"skipped".equals(ev.get("status"))) domainSweep.add(new MonitoringOutageService.SweepItem(   // O-A3-2
                            EscalationService.TYPE_DOMAIN_EXPIRY, m.getUrl(),
                            String.valueOf(ev.getOrDefault("domain", "domain")),
                            "up".equals(ev.get("status")), (String) ev.get("error"),
                            chanCtx(ctx, m), () -> evalHttpDomain(m)));
                } else {
                    domainSweep.add(upItem(EscalationService.TYPE_DOMAIN_EXPIRY, m, "domain"));
                }
            } catch (Exception e) {
                log.warn("HTTP SSL/Domain check failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_HTTP_SSL, sslSweep); }
        catch (Exception e) { log.warn("HTTP SSL outage processing failed: {}", e.getMessage()); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_DOMAIN_EXPIRY, domainSweep); }
        catch (Exception e) { log.warn("Domain expiry outage processing failed: {}", e.getMessage()); }
        log.debug("HTTP SSL/Domain checks complete: {} monitors", monitors.size());
    }

    /** SSL/Domain sweep'i için ortak ctx — eşik durumu (teyitsiz/anında) + takım yönlendirme. */
    private Map<String, Object> sslDomainCtx(HttpMonitor m) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", 0);   // eşik durumu — re-check churn'ü yok, anında
        ctx.put("monitor_recovery_checks", 1);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        return ctx;
    }

    /** Toggle kapalı monitör için sentetik "up" SweepItem (lingering alarm kurtarma). */
    private MonitoringOutageService.SweepItem upItem(String type, HttpMonitor m, String detail) {
        return new MonitoringOutageService.SweepItem(type, m.getUrl(), detail, true, null,
                sslDomainCtx(m), SchedulerService::upStatus);
    }

    /**
     * Port/DNS alarm bağlamının takım damgası (ürün kararı 2026-09-28, "envanter gibi UG'ye de gitsin"): YALNIZ bağımsız
     * (kullanıcının eklediği, {@code standalone=true}) satırda takım damgalanır. Envanter türevli satır takımını
     * envanterden kopyalasa da DAMGALANMAZ — damga alarmı "bağımsız izleme" yapar ({@code EscalationService.isStandalone}):
     * UG takımı düşer, UYARI yalnız takıma gider. Damgasız türev alarmda takım + UG, sertifika alarmındaki gibi alan adı →
     * envanterden CANLI çözülür (kopyalanmış sütun bayatlasa bile). Kanonik ayırt edici {@code standalone} bayrağı —
     * 7/24 dizini ({@code NocMonitorDirectory}) de aynı bayrağa bakar.
     */
    static Long alarmTeamOf(Boolean standalone, Long teamId) {
        return Boolean.TRUE.equals(standalone) ? teamId : null;
    }

    private static Map<String, Object> upStatus() {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("status", "up");
        return u;
    }

    /**
     * Sunulan sertifikanın GÜVENLİK kusuru — HTTP/Keyword SSL dalı için.
     *
     * <p>Sertifika izlemesindeki kararla aynı çekirdeğe ({@code CertificateHealthRules.securityFlags})
     * ve AYNI ayarlara bağlıdır: ayarlar kapalıyken davranış bugünküyle birebir aynı kalır.
     *
     * @return alarm detayı ya da null (kusur yok / ayar kapalı)
     */
    private String sslSecurityDetail(Map<String, Object> cr) {
        Object sanRaw = cr.get("san");
        java.util.List<String> san = sanRaw instanceof java.util.List<?> l
                ? l.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList()
                : java.util.List.of();
        var flags = CertificateHealthRules.securityFlags(
                (String) cr.get("domain"), san, (String) cr.get("trust_status"));
        if (flags.contains(CertificateHealthRules.FLAG_HOSTNAME_MISMATCH)
                && appSettings.getBoolean(EscalationService.SETTING_ALERT_HOSTNAME_MISMATCH, true)) {
            return "Sertifika bu alan adını kapsamıyor";
        }
        if (flags.contains(CertificateHealthRules.FLAG_UNTRUSTED_CA)
                && appSettings.getBoolean(EscalationService.SETTING_ALERT_UNTRUSTED, false)) {
            return "Sertifika güvenilir bir CA'ya bağlanmıyor";
        }
        return null;
    }

    /** HTTP monitörünün URL host'u için TLS sertifika değerlendirmesi (checkSslErrors + sslExpiryReminders).
     *  {"status":"up"|"down","error"?,"ssl_days_remaining"?,"detail"?} döner. */
    private Map<String, Object> evalHttpSsl(HttpMonitor m) {
        String host = RdapDomainExpiryService.extractHost(m.getUrl());
        Map<String, Object> out = new LinkedHashMap<>();
        if (host == null || host.isBlank()) { out.put("status", "up"); return out; }   // host yok → alarm yok
        Map<String, Object> cr = checkerService.check(host, 443, false, null);
        String status = String.valueOf(cr.get("status"));                     // valid | warning | error
        String chain = String.valueOf(cr.getOrDefault("chain_status", ""));
        Integer days = cr.get("days_remaining") instanceof Number n ? n.intValue() : null;
        boolean problem = false;
        String detail = null;
        if (Boolean.TRUE.equals(m.getCheckSslErrors())) {
            if ("error".equals(status))       { problem = true; detail = "TLS erişim/doğrulama hatası"; }
            else if ("BROKEN".equals(chain))  { problem = true; detail = "Sertifika zinciri bozuk"; }
            else if ("REVOKED".equals(chain)) { problem = true; detail = "Sertifika iptal edilmiş"; }
            else {
                // Sertifika izlemesiyle AYNI hüküm: süresi uzak ama bu host için kabul edilemez bir
                // sertifika (tarayıcının reddettiği şekil) buradan da kaçıyordu.
                String sec = sslSecurityDetail(cr);
                if (sec != null) { problem = true; detail = sec; }
            }
        }
        if (!problem && Boolean.TRUE.equals(m.getSslExpiryReminders()) && days != null) {
            int threshold = maxDays(m.getSslReminderDays(), 30);
            if (days <= threshold) { problem = true; detail = "Sertifika bitişine " + days + " gün"; }
        }
        out.put("status", sslVerdict(problem, Boolean.TRUE.equals(m.getCheckSslErrors()), status, days));
        if (days != null) out.put("ssl_days_remaining", days);
        if (detail != null) out.put("detail", detail);
        if ("error".equals(status)) out.put("error", cr.get("error"));
        return out;
    }

    /**
     * O-A3-2 (2026-09-29, O-5/D-7'nin HTTP/İçerik kardeşi): SSL alt alarmında "veri yok = sağlıklı" YOK. Yalnız hatırlatma
     * açıkken ({@code checkSslErrors} kapalı) TLS bağlantısı düşer ya da gün hesaplanamazsa hüküm {@code "skipped"} — kalem
     * üretilmez / yeniden ölçüm kanıt sayılmaz; eskiden "up" olup açık bitiş alarmını geçici TLS hatasında "ÇÖZÜLDÜ" diye
     * kapatıyor, ertesi gün yeniden açıyordu. TLS hatası uyarısı açıksa hata zaten DOWN (problem).
     */
    static String sslVerdict(boolean problem, boolean checkSslErrors, String status, Integer days) {
        if (problem) return "down";
        if (!checkSslErrors && ("error".equals(status) || days == null)) return "skipped";
        return "up";
    }

    /** O-A3-2: alan adı bitişi alt alarmı — gün yoksa (RDAP/WHOIS düştü) "skipped", eşik içindeyse "down", değilse "up". */
    static String domainExpiryVerdict(Integer days, int threshold) {
        if (days == null) return "skipped";
        return days <= threshold ? "down" : "up";
    }

    /** HTTP monitörünün domain'i için registrar (WHOIS/RDAP) bitiş değerlendirmesi (domainExpiryReminders).
     *  {"status":"up"|"down"|"skipped","error"?,"domain"?,"domain_days_remaining"?} döner. days null (unknown) → "skipped"
     *  (O-A3-2: veri yok ≠ sağlıklı — kalem üretilmez, açık alarm kanıtsız kapanmaz). */
    private Map<String, Object> evalHttpDomain(HttpMonitor m) {
        Map<String, Object> rd = rdapDomainExpiryService.check(m.getUrl());
        Integer days = rd.get("days_remaining") instanceof Number n ? n.intValue() : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", rd.get("domain"));
        if (days != null) out.put("domain_days_remaining", days);
        out.put("status", domainExpiryVerdict(days, maxDays(m.getDomainReminderDays(), 30)));
        if (days == null && rd.get("error") != null) out.put("error", rd.get("error"));
        return out;
    }

    /** CSV gün eşiklerinden en büyüğü ("30,14,7" → 30); parse edilemezse fallback. */
    private static int maxDays(String csv, int fallback) {
        if (csv == null || csv.isBlank()) return fallback;
        int max = -1;
        for (String p : csv.split(",")) {
            try { max = Math.max(max, Integer.parseInt(p.trim())); } catch (NumberFormatException ignore) {}
        }
        return max > 0 ? max : fallback;
    }

    /** Yavaş yanıt yeniden-ölçümü (KEYWORD_SLOW confirm/recovery re-check'i) — taze fetch, KeywordResult PERSIST ETMEZ.
     *  {"status":"up"|"down"|"skipped","response_ms"?,"threshold_ms"} döner. slowResponseEnabled kapalı → up;
     *  HTTP hatası / süre yok → "skipped" (D-7: yavaşlık ölçülemedi = kanıt yok). */
    private Map<String, Object> evalKeywordSlow(KeywordMonitor m) {
        Map<String, Object> out = new LinkedHashMap<>();
        int th = m.getSlowThresholdMs() != null ? m.getSlowThresholdMs() : 3000;
        out.put("threshold_ms", th);
        if (!Boolean.TRUE.equals(m.getSlowResponseEnabled())) { out.put("status", "up"); return out; }
        // Teşhissiz tanım: yalnız süre gerekir (neden / ipucu hesaplanmaz).
        Map<String, Object> r = keywordCheckerService.check(keywordSpec(m).toBuilder().diagnose(false).build());
        Long ms = r.get("response_ms") instanceof Number n ? n.longValue() : null;
        if (ms != null) out.put("response_ms", ms);
        // HTTP hatası / kabul edilmeyen durum (kural açıkken, B5) → yavaşlık değerlendirilemez → kanıt yok
        if (r.get("error") != null || ms == null || Boolean.FALSE.equals(r.get("status_accepted"))) {
            out.put("status", "skipped");
            return out;
        }
        out.put("status", ms > th ? "down" : "up");
        return out;
    }

    // ── Keyword SSL + Domain yavaş sweep'i — HTTP'den AYRI tiplerle (KEYWORD_SSL / KEYWORD_DOMAIN_EXPIRY) ──
    /** Keyword SSL + alan adı turu aralığı (ms) — küme tur kaydı ({@code round:keyword-ssl-domain}) bununla ilerler. */
    @Value("${site.monitor.keyword.ssl-domain-interval-ms:86400000}")
    private long keywordSslDomainIntervalMs = 86_400_000L;

    // 2026-10-09: günlük aralık küme tur kaydından (bkz. ROUND_TICK).
    @Scheduled(fixedDelayString = ROUND_TICK, initialDelayString = "150000")
    public void runKeywordSslDomainChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.keyword.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!roundMayBeDue("keyword-ssl-domain", keywordSslDomainIntervalMs)) return;
        if (!tryAcquireSchedulerLock("keyword-ssl-domain-sweep", sweepLockTtlMinutes)) {
            logSkip("Keyword SSL/Domain sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            if (!claimRound("keyword-ssl-domain", keywordSslDomainIntervalMs)) return;
            boolean done = false;
            try {
                runKeywordSslDomainChecksLocked();
                done = true;
            } finally {
                finishRound("keyword-ssl-domain", done && isSweepLeader());   // iki aşamalı tur (MP-15)
            }
        } finally {
            releaseSchedulerLock("keyword-ssl-domain-sweep");
        }
    }

    /** Keyword monitörleri için yavaş SSL+Domain döngüsü — runHttpSslDomainChecksLocked aynası, AYRI alarm tipleriyle. */
    private void runKeywordSslDomainChecksLocked() {
        List<KeywordMonitor> monitors = keywordMonitorRepo.findByActiveTrue();
        if (monitors.isEmpty()) return;
        List<MonitoringOutageService.SweepItem> sslSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> domainSweep = new ArrayList<>();
        // Faz 1: SSL değerlendirmesi paralel başlar (F1); Domain (RDAP) SIRALI kalır (registry-dostu).
        List<java.util.AbstractMap.SimpleEntry<KeywordMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (KeywordMonitor m : monitors) {
            boolean sslOn = Boolean.TRUE.equals(m.getCheckSslErrors()) || Boolean.TRUE.equals(m.getSslExpiryReminders());
            started.add(new java.util.AbstractMap.SimpleEntry<>(m, sslOn ? startNetworkCheck(() -> evalKeywordSsl(m)) : null));
        }
        // Faz 2: sıralı işleme — SSL exception'ı o monitörün domain eval'ini bugünkü gibi atlatır (tek try).
        for (var entry : started) {
            KeywordMonitor m = entry.getKey();
            try {
                if (entry.getValue() != null) {
                    Map<String, Object> ev = entry.getValue().get();
                    Map<String, Object> ctx = keywordSslDomainCtx(m);
                    if (ev.get("ssl_days_remaining") != null) ctx.put("ssl_days_remaining", ev.get("ssl_days_remaining"));
                    if (ev.get("detail") != null) ctx.put("detail", ev.get("detail"));
                    if (!"skipped".equals(ev.get("status"))) sslSweep.add(new MonitoringOutageService.SweepItem(   // O-A3-2
                            EscalationService.TYPE_KEYWORD_SSL, m.getUrl(),
                            String.valueOf(ev.getOrDefault("detail", "SSL")),
                            "up".equals(ev.get("status")), (String) ev.get("error"),
                            chanCtx(ctx, m), () -> evalKeywordSsl(m)));
                } else {
                    sslSweep.add(upItemKeyword(EscalationService.TYPE_KEYWORD_SSL, m, "SSL"));   // toggle kapalı → lingering kurtar
                }
                if (Boolean.TRUE.equals(m.getDomainExpiryReminders())) {
                    Map<String, Object> ev = evalKeywordDomain(m);
                    Map<String, Object> ctx = keywordSslDomainCtx(m);
                    if (ev.get("domain") != null) ctx.put("domain", ev.get("domain"));
                    if (ev.get("domain_days_remaining") != null) ctx.put("domain_days_remaining", ev.get("domain_days_remaining"));
                    if (!"skipped".equals(ev.get("status"))) domainSweep.add(new MonitoringOutageService.SweepItem(   // O-A3-2
                            EscalationService.TYPE_KEYWORD_DOMAIN_EXPIRY, m.getUrl(),
                            String.valueOf(ev.getOrDefault("domain", "domain")),
                            "up".equals(ev.get("status")), (String) ev.get("error"),
                            chanCtx(ctx, m), () -> evalKeywordDomain(m)));
                } else {
                    domainSweep.add(upItemKeyword(EscalationService.TYPE_KEYWORD_DOMAIN_EXPIRY, m, "domain"));
                }
            } catch (Exception e) {
                log.warn("Keyword SSL/Domain check failed for {}: {}", SecretMask.logUrl(m.getUrl()), e.getMessage());
            }
        }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD_SSL, sslSweep); }
        catch (Exception e) { log.warn("Keyword SSL outage processing failed: {}", e.getMessage()); }
        try { monitoringOutageService.handleSweepResults(EscalationService.TYPE_KEYWORD_DOMAIN_EXPIRY, domainSweep); }
        catch (Exception e) { log.warn("Keyword domain expiry outage processing failed: {}", e.getMessage()); }
        log.debug("Keyword SSL/Domain checks complete: {} monitors", monitors.size());
    }

    /** Keyword SSL/Domain sweep ortak ctx — eşik durumu (teyitsiz/anında) + takım yönlendirme. */
    private Map<String, Object> keywordSslDomainCtx(KeywordMonitor m) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("url", m.getUrl());
        ctx.put("monitor_id", m.getId());
        ctx.put("monitor_confirm_attempts", 0);   // eşik durumu — re-check churn'ü yok, anında
        ctx.put("monitor_recovery_checks", 1);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        return ctx;
    }

    /** Toggle kapalı keyword monitörü için sentetik "up" SweepItem (lingering alarm kurtarma). */
    private MonitoringOutageService.SweepItem upItemKeyword(String type, KeywordMonitor m, String detail) {
        return new MonitoringOutageService.SweepItem(type, m.getUrl(), detail, true, null,
                keywordSslDomainCtx(m), SchedulerService::upStatus);
    }

    /** Keyword monitörünün URL host'u için TLS sertifika değerlendirmesi — evalHttpSsl aynası. */
    private Map<String, Object> evalKeywordSsl(KeywordMonitor m) {
        String host = RdapDomainExpiryService.extractHost(m.getUrl());
        Map<String, Object> out = new LinkedHashMap<>();
        if (host == null || host.isBlank()) { out.put("status", "up"); return out; }   // host yok → alarm yok
        Map<String, Object> cr = checkerService.check(host, 443, false, null);
        String status = String.valueOf(cr.get("status"));                     // valid | warning | error
        String chain = String.valueOf(cr.getOrDefault("chain_status", ""));
        Integer days = cr.get("days_remaining") instanceof Number n ? n.intValue() : null;
        boolean problem = false;
        String detail = null;
        if (Boolean.TRUE.equals(m.getCheckSslErrors())) {
            if ("error".equals(status))       { problem = true; detail = "TLS erişim/doğrulama hatası"; }
            else if ("BROKEN".equals(chain))  { problem = true; detail = "Sertifika zinciri bozuk"; }
            else if ("REVOKED".equals(chain)) { problem = true; detail = "Sertifika iptal edilmiş"; }
            else {
                // Sertifika izlemesiyle AYNI hüküm: süresi uzak ama bu host için kabul edilemez bir
                // sertifika (tarayıcının reddettiği şekil) buradan da kaçıyordu.
                String sec = sslSecurityDetail(cr);
                if (sec != null) { problem = true; detail = sec; }
            }
        }
        if (!problem && Boolean.TRUE.equals(m.getSslExpiryReminders()) && days != null) {
            int threshold = maxDays(m.getSslReminderDays(), 30);
            if (days <= threshold) { problem = true; detail = "Sertifika bitişine " + days + " gün"; }
        }
        out.put("status", sslVerdict(problem, Boolean.TRUE.equals(m.getCheckSslErrors()), status, days));   // O-A3-2
        if (days != null) out.put("ssl_days_remaining", days);
        if (detail != null) out.put("detail", detail);
        if ("error".equals(status)) out.put("error", cr.get("error"));
        return out;
    }

    /** Keyword monitörünün domain'i için registrar (WHOIS/RDAP) bitiş değerlendirmesi — evalHttpDomain aynası (O-A3-2: veri yok → "skipped"). */
    private Map<String, Object> evalKeywordDomain(KeywordMonitor m) {
        Map<String, Object> rd = rdapDomainExpiryService.check(m.getUrl());
        Integer days = rd.get("days_remaining") instanceof Number n ? n.intValue() : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", rd.get("domain"));
        if (days != null) out.put("domain_days_remaining", days);
        out.put("status", domainExpiryVerdict(days, maxDays(m.getDomainReminderDays(), 30)));
        if (days == null && rd.get("error") != null) out.put("error", rd.get("error"));
        return out;
    }

    // ── Domain (alan adı) süre-bitişi sweep'i — günlük + jitter; RDAP/WHOIS (DomainCheckerService) ──
    @Scheduled(fixedDelayString = "${site.monitor.domain.interval-ms:3600000}", initialDelayString = "90000")
    public void runDomainChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.domain.alert-enabled", true)) return;
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!tryAcquireSchedulerLock("domain-sweep", sweepLockTtlMinutes)) {
            logSkip("Domain sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runDomainChecksLocked();
        } finally {
            releaseSchedulerLock("domain-sweep");
        }
    }

    // ── Kritik domain ikinci günlük kontrolü — YALNIZ son kontrolünde eşik-altı (days_remaining ≤ threshold) aktif domainler ──
    //    Amaç: kritik bir domain gün içinde YENİLENİRSE (bitiş uzarsa) açık DOMAINMON_EXPIRY alarmı ertesi sabahki
    //    sweep'i beklemeden aynı gün (16:00) otomatik kapansın; durum taze kalsın.
    //    Ayrı scheduler_lock anahtarı ("domain-critical-sweep") ile HA'da tek pod çalışır — günlük "domain-sweep" ile çakışmaz.
    //    evaluateDomainAlarms (zamanlanmış kip) reAlert dedupe'unu koruduğundan HÂLÂ kritik domain için İKİNCİ bir bildirim ÜRETMEZ:
    //    yalnız durumu günceller / yenilenmişse alarmı kapatır.
    @Scheduled(cron = CRON_CRITICAL_DOMAIN, zone = ZONE_IST)
    public void runCriticalDomainChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.domain.alert-enabled", true)) return;            // domain izleme duraklatıldı → hiç kontrol yok
        if (!appSettings.getBoolean("site.monitor.domain.critical-check-enabled", true)) return;   // ikinci kontrol ops kill-switch
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        if (!tryAcquireSchedulerLock("domain-critical-sweep", sweepLockTtlMinutes)) {
            logSkip("Kritik domain sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            // Küme tur kaydı (2026-10-09): az domainli hızlı tur kilidi saniyeler içinde bırakır; geç tetiklenen pod
            // aynı 16:00 turunu (RDAP/WHOIS sorguları + domain_checks satırları) yinelemesin.
            if (!cronRoundDue("domain-critical-sweep", CRON_CRITICAL_DOMAIN, ZONE_IST)) {
                logSkip("Kritik domain sweep — bu tetiğin turu başka pod'da koştu, atlanıyor");
                return;
            }
            runCriticalDomainChecksLocked();
        } finally {
            releaseSchedulerLock("domain-critical-sweep");
        }
    }

    /** Son kontrolünde days_remaining ≤ eşik olan aktif domainleri ikinci kez kontrol eder.
     *  RDAP dostu: günlük sweep ile AYNI sıralı akış (paralellik yok; RdapDomainClient 429-retry içeride).
     *  Her domain için yeni bir domain_checks satırı yazılır (aynı gün 2 satır — beklenen, dedupe yok). */
    private void runCriticalDomainChecksLocked() {
        int threshold = appSettings.getInt("site.monitor.domain.critical-check-threshold-days", 7);
        // Son kontrol days_remaining ≤ eşik olan monitör id'leri (tek toplu sorgu — N+1 yok)
        java.util.Set<Long> criticalIds = domainCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null && c.getDaysRemaining() != null && c.getDaysRemaining() <= threshold)
                .map(DomainCheck::getMonitorId)
                .collect(java.util.stream.Collectors.toSet());
        if (criticalIds.isEmpty()) {
            log.debug("Kritik domain ikinci kontrolü: eşik (≤{}g) altında domain yok", threshold);
            return;
        }
        List<DomainMonitor> monitors = domainMonitorRepo.findByActiveTrue().stream()
                .filter(m -> criticalIds.contains(m.getId()))
                .toList();
        int checked = 0, renewed = 0;
        for (DomainMonitor m : monitors) {
            try {
                Map<String, Object> r = domainCheckerService.check(m);   // yeni domain_checks satırı persist eder
                if (domainReminders != null) domainReminders.evaluate(m, r);   // zamanlanmış tur eşik hatırlatmasını değerlendirir (elle kontrol DEĞİL, 2026-09-29)
                if (domainRenewalPlans != null) domainRenewalPlans.onCheckResult(m, r);   // yenileme görüldüyse plan kapanır
                evaluateDomainAlarms(m, r, false);                       // ZAMANLANMIŞ tur: yenilendiyse EXPIRY alarmı kapanır; hâlâ kritikse reAlert dedupe → yeni bildirim YOK
                Integer days = r.get("days_remaining") instanceof Number n ? n.intValue() : null;
                int warn = m.getWarningDays() != null ? m.getWarningDays() : 30;
                if (days != null && days > warn) renewed++;
                checked++;
            } catch (Exception e) {
                log.warn("Kritik domain kontrolü başarısız: {} — {}", m.getDomain(), e.getMessage());
            }
        }
        log.info("Kritik domain ikinci kontrolü tamam: {} domain (eşik ≤{}g), {} yenilenmiş", checked, threshold, renewed);
    }

    /** Domain izleme her tip için AYRI sweep üretir: UNKNOWN / EXPIRY / STATUS(EPP) / CHANGED. */
    private void runDomainChecksLocked() {
        List<DomainMonitor> monitors = domainMonitorRepo.findByActiveTrue();
        try {
            java.util.Set<String> existing = new java.util.HashSet<>(domainMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedDomainMonAlerts(existing);
        } catch (Exception e) {
            log.warn("Öksüz domain alarmı temizliği başarısız: {}", e.getMessage());
        }
        if (monitors.isEmpty()) return;
        List<MonitoringOutageService.SweepItem> expirySweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> unknownSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> statusSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> changedSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> lockSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> blacklistSweep = new ArrayList<>();
        int checked = 0;
        for (DomainMonitor m : monitors) {
            // Nominal = titremesiz taban aralık (jitter her turda farklı kısaltır; küme kapısı "aralık kısaltıldı" sanmasın).
            if (!checkDue("domain", m.getId(), jitteredInterval(m.getIntervalSeconds()),
                    m.getIntervalSeconds() != null ? m.getIntervalSeconds() : 86400)) continue;
            try {
                Map<String, Object> r = domainCheckerService.check(m);   // DomainCheck persist eder
                checked++;
                if (domainReminders != null) domainReminders.evaluate(m, r);   // eşik hatırlatmaları (bir kez / eşik / bitiş)
                if (domainRenewalPlans != null) domainRenewalPlans.onCheckResult(m, r);   // yenileme görüldüyse plan kapanır
                addDomainSweepItems(m, r, unknownSweep, expirySweep, statusSweep, changedSweep,
                        lockSweep, blacklistSweep);
            } catch (Exception e) {
                log.warn("Domain check failed for {}: {}", m.getDomain(), e.getMessage());
            }
        }
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_UNKNOWN, unknownSweep);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_EXPIRY, expirySweep);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_STATUS, statusSweep);
        // Çok pod R1-B (MP-13): karar verilmemiş önceki değişiklikler de (vadesi gelmemiş izlemelerinkiler dahil) — kararı
        // alarm hattı change_state'e yazar; tur yarıda kalırsa satır PENDING kalır, sonraki tik yeniden dener.
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_CHANGED, withPendingDomainChanges(monitors, changedSweep));
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, lockSweep);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_BLACKLIST, blacklistSweep);
        log.debug("Domain checks complete: {} monitors", checked);
    }

    /** Tek domain kontrol sonucundan 4 tipin (UNKNOWN/EXPIRY/STATUS/CHANGED) sweep item'larını üretir.
     *  Sweep döngüsü ve manuel "Şimdi Kontrol Et" (evaluateDomainAlarmsNow) AYNI mantığı paylaşsın diye ayrıldı. */
    private void addDomainSweepItems(DomainMonitor m, Map<String, Object> r,
            List<MonitoringOutageService.SweepItem> unknownSweep,
            List<MonitoringOutageService.SweepItem> expirySweep,
            List<MonitoringOutageService.SweepItem> statusSweep,
            List<MonitoringOutageService.SweepItem> changedSweep,
            List<MonitoringOutageService.SweepItem> lockSweep,
            List<MonitoringOutageService.SweepItem> blacklistSweep) {
        String status = String.valueOf(r.get("status"));
        Integer days = r.get("days_remaining") instanceof Number n ? n.intValue() : null;
        boolean eppCritical = Boolean.TRUE.equals(r.get("epp_critical"));
        boolean eppWarn = Boolean.TRUE.equals(r.get("epp_warn"));
        boolean changed = Boolean.TRUE.equals(r.get("changed"));
        int warn = m.getWarningDays() != null ? m.getWarningDays() : 30;
        int crit = m.getCriticalDays() != null ? m.getCriticalDays() : 7;

        // UNKNOWN — "veri yok" kendi başına alarm (körlük)
        unknownSweep.add(domainItem(EscalationService.TYPE_DOMAINMON_UNKNOWN, m, r, !"UNKNOWN".equals(status), null));   // izleme seviyesi
        // EXPIRY — gün eşiği. Seviye kartın DURUMU ile HİZALI olmalı (DomainCheckerService: days≤crit→CRITICAL,
        // crit<days≤warn→WARNING); aksi halde 25 günlük (WARNING durumundaki) bir monitör mailde "YÜKSEK" görünür.
        // O-5 (2026-09-29): "doğrulanamadı" ≠ "düzeldi". Veri yoksa (RDAP/WHOIS düştü → status UNKNOWN, gün null)
        // EXPIRY/STATUS kalemi ÜRETİLMEZ — ne açar ne kapatır ne sayacı sıfırlar. Eskiden gün null → "up" sayılıyor,
        // tek bir RDAP zaman aşımı KRİTİK EXPIRY/STATUS alarmını "✅ ÇÖZÜLDÜ" diye kapatıyor, sonraki başarılı sorgu
        // yeni INITIAL açıyordu (flap + çift bildirim). Körlüğü DOMAINMON_UNKNOWN anlatır.
        boolean hasData = !"UNKNOWN".equals(status);
        // L-M2 (2026-10-22): kritik eşik uyarı eşiğinden BÜYÜK girilmişse (crit > warn) kart KRİTİK gösterirken alarm hiç
        // açılmıyordu — DOWN eşiği iki eşiğin büyüğüdür (yeniden kontrol de aynı kural: domainExpiryDown).
        boolean expiryDown = days != null && domainExpiryDown(days, warn, crit);
        String expiryLevel = (days != null && (days < 0 || days <= crit)) ? "CRITICAL" : "WARNING";
        if (hasData && days != null)
            expirySweep.add(domainItem(EscalationService.TYPE_DOMAINMON_EXPIRY, m, r, !expiryDown, expiryLevel));
        // STATUS — EPP kodları. D-b5 (2026-09-29): WHOIS/.tr yedeğinde BOŞ statü listesi "kod yok" değil "okunamadı"dır —
        // kalem üretilmez (açık STATUS alarmı kanıtsız kapanmaz). RDAP'ta liste standarttır (boş = kod yok, ölçülü).
        if (eppStatusMeasured(r))
            statusSweep.add(domainItem(EscalationService.TYPE_DOMAINMON_STATUS, m, r,
                    !(eppCritical || eppWarn), eppCritical ? "CRITICAL" : "HIGH"));
        // CHANGED — yalnız değişimde (up gönderilmez → manuel ack'e kadar açık; hijack sinyali)
        if (changed && !Boolean.FALSE.equals(m.getChangeAlert()))
            changedSweep.add(domainItem(EscalationService.TYPE_DOMAINMON_CHANGED, m, r, false, null));   // izleme seviyesi (2026-09-19)
        // TRANSFER_LOCK — YALNIZ kesin "NONE" alarm üretir. UNKNOWN (WHOIS/.tr, veri yok) alarm üretmez: kilidi
        // doğrulayamamak, kilit olmadığı anlamına GELMEZ — ama kilidin VAR olduğu anlamına da gelmez (O-5): UNKNOWN'da
        // kalem ÜRETİLMEZ (açık alarm kanıtsız kapanmaz). Anahtar kapalıysa sentetik "up" asılı alarmı kapatır.
        boolean lockAlertOn = !Boolean.FALSE.equals(m.getTransferLockAlert());
        if (!lockAlertOn || !"UNKNOWN".equals(String.valueOf(r.get("transfer_lock"))))
            lockSweep.add(domainItem(EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, m, r,
                    !(isLockMissing(r) && lockAlertOn), null));
        // BLACKLIST — yalnız LISTED alarm üretir. Doğrulanamayan bir sorgudan alarm üretmek, kurumsal resolver
        // kısıtında tüm envanteri sahte alarma boğardı. O-5: UNKNOWN (sorgu başarısız) kalem ÜRETMEZ — açık kara liste
        // alarmı kanıtsız kapanmaz; SKIPPED (özellik kapalı / liste yok) sentetik "up" ile asılı alarmı kapatır.
        Object bl = r.get("blacklist_status");
        if (!DnsblCheckerService.UNKNOWN.equals(bl))
            blacklistSweep.add(domainItem(EscalationService.TYPE_DOMAINMON_BLACKLIST, m, r,
                    !DnsblCheckerService.LISTED.equals(bl), null));
    }

    /**
     * Elle "Şimdi Kontrol Et" (ve Kayıt sekmesinin canlı sorgusu) sonrası TEK domain için değerlendirme — {@code r} =
     * domainCheckerService.check(m) sonucu (aynı sonuç tekrar kontrol edilmez).
     *
     * <p><b>Elle kontrol ALARM AÇMAZ (ürün kararı 2026-09-29).</b> Eskiden bu giriş sweep ile AYNI (işaretsiz) hatta
     * giriyor, WARNING/CRITICAL/UNKNOWN görülünce alarm + e-posta anında üretiyordu; dokuz türün TEK işaretsiz elle
     * girişiydi. Artık yalnız kapanış uzlaştırması işler (yenilenen alan adının açık alarmı kapanabilir); yeni alarm,
     * yeniden uyarı ve fırtına sonraki zamanlanmış sweep'in işidir. Zamanlanmış kritik ikinci kontrol
     * ({@link #runCriticalDomainChecks}) işaretsiz {@link #evaluateDomainAlarms} yolunu kullanır.
     */
    public void evaluateDomainAlarmsNow(DomainMonitor m, Map<String, Object> r) {
        // Çok pod (R1-B, MP-14): takipçide değerlendirilmez — ham sonuç tarama liderine iletilir (bkz. forwardManualToLeader).
        if (forwardManualToLeader(com.sitemonitor.service.monitoring.ManualEvalInbox.TYPE_DOMAIN,
                m == null ? null : m.getId(), r)) return;
        evaluateDomainAlarms(m, r, true);
    }

    /** Tek domain alarm değerlendirmesi — {@code manual=true} elle kontrol (yalnız kapanış), false zamanlanmış tur. */
    private void evaluateDomainAlarms(DomainMonitor m, Map<String, Object> r, boolean manual) {
        if (m == null || r == null) return;
        if (!appSettings.getBoolean("site.monitor.domain.alert-enabled", true)) return;
        List<MonitoringOutageService.SweepItem> unknown = new ArrayList<>(), expiry = new ArrayList<>(),
                status = new ArrayList<>(), changed = new ArrayList<>(),
                lock = new ArrayList<>(), blacklist = new ArrayList<>();
        addDomainSweepItems(m, r, unknown, expiry, status, changed, lock, blacklist);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_UNKNOWN, unknown, manual);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_EXPIRY, expiry, manual);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_STATUS, status, manual);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_CHANGED, changed, manual);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, lock, manual);
        handleDomainSweep(EscalationService.TYPE_DOMAINMON_BLACKLIST, blacklist, manual);
    }

    /**
     * D-b5: EPP statüsü ÖLÇÜLDÜ mü? Sorgu veri döndürdüyse (status ≠ UNKNOWN) ve kaynak RDAP ailesiyse (RDAP / RDAP_REGISTRY
     * / RDAP_ORG — statü listesi standarttır, boş liste = kod yok) ya da liste doluysa. WHOIS/.tr yedeğinde boş liste
     * "okunamadı"dır: ne alarm açar ne kapatır.
     */
    private static boolean eppStatusMeasured(Map<String, Object> r) {
        if ("UNKNOWN".equals(String.valueOf(r.get("status")))) return false;
        if (String.valueOf(r.get("source")).toUpperCase(java.util.Locale.ROOT).startsWith("RDAP")) return true;
        return r.get("status_codes") instanceof List<?> l && !l.isEmpty();
    }

    /** Alan adı bitişi DOWN mu: kalan gün iki eşiğin BÜYÜĞÜNÜN altında / eşit (L-M2 — kritik &gt; uyarı girilebilir). */
    static boolean domainExpiryDown(int days, int warn, int crit) {
        return days <= Math.max(warn, crit);
    }

    /** Kilit KESİN yok mu? UNKNOWN (WHOIS/.tr, veri yok) alarm üretmez — kural: doğrulanamadı ≠ yok. */
    private static boolean isLockMissing(Map<String, Object> r) {
        return "NONE".equals(String.valueOf(r.get("transfer_lock")));
    }

    private void handleDomainSweep(String type, List<MonitoringOutageService.SweepItem> sweep) {
        handleDomainSweep(type, sweep, false);
    }

    private void handleDomainSweep(String type, List<MonitoringOutageService.SweepItem> sweep, boolean manual) {
        try {
            if (manual) monitoringOutageService.handleSweepResults(type, sweep, true);
            else monitoringOutageService.handleSweepResults(type, sweep);
        }
        catch (Exception e) { log.warn("Domain outage processing failed [{}]: {}", type, e.getMessage()); }
    }

    /** Günlük kontrolleri güne yayan jitter — istenen aralıktan rastgele (≤6 saat veya ¼) daha erken due yapar. */
    private static int jitteredInterval(Integer intervalSeconds) {
        int base = intervalSeconds != null ? intervalSeconds : 86400;
        int maxJitter = Math.min(base / 4, 6 * 3600);
        if (maxJitter <= 0) return base;
        return base - java.util.concurrent.ThreadLocalRandom.current().nextInt(maxJitter + 1);
    }

    private MonitoringOutageService.SweepItem domainItem(String type, DomainMonitor m, Map<String, Object> r, boolean up, String level) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());   // subject standardı: ad > çıplak URL
        ctx.put("domain", m.getDomain());
        ctx.put("monitor_id", m.getId());
        if (level != null) ctx.put("alert_level", level);   // null → izlemenin seçili seviyesi (chanCtx)
        // EşİK durumları (EXPIRY/STATUS/CHANGED) anında alarm açar: "30 gün kaldı" sorusunu
        // 30 sn sonra tekrar sormak cevabı değiştirmez, yalnızca alarmı geciktirir.
        // UNKNOWN farklıdır — sorgu BAŞARISIZ demektir ve bu gerçekten geçici olabilir;
        // yalnız orada izlemenin kendi doğrulama ayarı uygulanır (aksi halde formdaki alan
        // hiçbir şey yapmayan bir süs olurdu — notify_email hatasının aynısı).
        boolean transientType = EscalationService.TYPE_DOMAINMON_UNKNOWN.equals(type);
        ctx.put("monitor_confirm_attempts", transientType ? m.getConfirmAttempts() : Integer.valueOf(0));
        if (transientType && m.getConfirmIntervalSeconds() != null)
            ctx.put("monitor_confirm_interval_ms", m.getConfirmIntervalSeconds() * 1000L);
        ctx.put("monitor_recovery_checks", transientType ? m.getRecoveryChecks() : Integer.valueOf(1));
        // ALERTS-10 (2026-10-22): UNKNOWN'da formun kurtarma ARALIĞI da uygulanır — yoksa kurtarma pasif kalıyor, günlük alan
        // adı kadansında N sağlıklı tur bekleniyor ve alarm RDAP döndükten ~2 gün sonra kapanıyordu.
        if (transientType && m.getRecoveryIntervalSeconds() != null)
            ctx.put("monitor_recovery_interval_ms", m.getRecoveryIntervalSeconds() * 1000L);
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (r.get("days_remaining") != null) ctx.put("days", r.get("days_remaining"));
        if (r.get("expiry_date") != null) ctx.put("expiry_date", r.get("expiry_date"));
        if (r.get("registrar") != null) ctx.put("registrar", r.get("registrar"));
        if (r.get("source") != null) ctx.put("source", r.get("source"));
        if (r.get("status_codes") instanceof List<?> l && !l.isEmpty())
            ctx.put("status_codes", l.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")));
        if (r.get("nameservers") instanceof List<?> ns && !ns.isEmpty())
            ctx.put("nameservers", ns.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")));
        ctx.put("checked_at", r.get("checked_at") != null ? r.get("checked_at") : ISO.format(Instant.now()));
        if (r.get("change_detail") != null) ctx.put("change_detail", r.get("change_detail"));
        if (r.get("transfer_lock") != null) ctx.put("transfer_lock", r.get("transfer_lock"));
        if (r.get("blacklist_status") != null) ctx.put("blacklist_status", r.get("blacklist_status"));
        if (r.get("blacklist_detail") != null) ctx.put("blacklist_detail", r.get("blacklist_detail"));
        if (r.get("blacklist_hits") != null) ctx.put("blacklist_hits", r.get("blacklist_hits"));
        if (r.get("blacklist_delta") != null) ctx.put("blacklist_delta", r.get("blacklist_delta"));
        if (r.get("error") != null) ctx.put("last_error", r.get("error"));
        return new MonitoringOutageService.SweepItem(type, m.getDomain(), m.getDomain(),
                up, (String) r.get("error"), chanCtx(ctx, m), () -> recheckDomainFor(m, type));
    }

    private Map<String, Object> recheckDomainFor(DomainMonitor m, String type) {
        // Teyit/kurtarma yeniden kontrolü zamanlanmış değişiklik TABANI olmaz (2026-09-29): satır taban dışı yazılır —
        // aksi hâlde UNKNOWN teyidi sırasında görülen bir değişiklik sonraki turda yutulurdu (DOMAINMON_CHANGED açılmazdı).
        Map<String, Object> r = domainCheckerService.checkRecheck(m);
        String status = String.valueOf(r.get("status"));
        Integer days = r.get("days_remaining") instanceof Number n ? n.intValue() : null;
        int warn = m.getWarningDays() != null ? m.getWarningDays() : 30;
        int crit = m.getCriticalDays() != null ? m.getCriticalDays() : 7;
        boolean hasData = !"UNKNOWN".equals(status);
        boolean lockAlertOn = !Boolean.FALSE.equals(m.getTransferLockAlert());
        // D-b4 (2026-09-29): yeniden kontrol VERİ getirmediyse hüküm "skipped" (null) — sweep kalemi kuralının (O-5/D-b5)
        // aynası. Eskiden gün yok → EXPIRY "up", boş WHOIS statüsü → STATUS "up", kilit/kara liste UNKNOWN → "up"
        // sayılıyor; kurtarma zinciri açık alarmı tek bir RDAP zaman aşımıyla "ÇÖZÜLDÜ" diye kapatabiliyordu.
        String verdict;   // "up" | "down" | "skipped" (ölçülemedi)
        switch (type) {
            case EscalationService.TYPE_DOMAINMON_UNKNOWN -> verdict = hasData ? "up" : "down";
            case EscalationService.TYPE_DOMAINMON_EXPIRY -> verdict = (!hasData || days == null) ? "skipped"
                    : (domainExpiryDown(days, warn, crit) ? "down" : "up");
            case EscalationService.TYPE_DOMAINMON_STATUS -> verdict = !eppStatusMeasured(r) ? "skipped"
                    : (Boolean.TRUE.equals(r.get("epp_critical")) || Boolean.TRUE.equals(r.get("epp_warn")) ? "down" : "up");
            // Yeni tipler BURAYA da yazılmalı: default -> "up" onları sessizce "düzeldi" sayar
            // ve alarm hiç açılmazdı.
            case EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK -> verdict = !lockAlertOn ? "up"
                    : "UNKNOWN".equals(String.valueOf(r.get("transfer_lock"))) ? "skipped"
                    : (isLockMissing(r) ? "down" : "up");
            case EscalationService.TYPE_DOMAINMON_BLACKLIST -> verdict =
                    DnsblCheckerService.UNKNOWN.equals(r.get("blacklist_status")) ? "skipped"
                    : (DnsblCheckerService.LISTED.equals(r.get("blacklist_status")) ? "down" : "up");
            default -> verdict = "up";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", verdict);
        out.put("error", r.get("error"));
        return out;
    }

    // ── Ping monitor sweep (serbest-form; envanter filtresi YOK) ─────────────────
    @Scheduled(fixedDelayString = PING_SWEEP_TICK, initialDelayString = "65000")
    public void runPingChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.ping.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        // HA: tüm-tur dağıtık kilit — 2+ pod'da bir turu (öksüz-alarm temizliği dahil) yalnız bir pod çalıştırır.
        if (!tryAcquireSchedulerLock("ping-sweep", sweepLockTtlMinutes)) {
            logSkip("Ping sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runPingChecksLocked();
        } finally {
            releaseSchedulerLock("ping-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek ping sweep gövdesi (bkz. runPingChecks). */
    private void runPingChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.PING)) { runPingDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.PING)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        List<PingMonitor> monitors = pingMonitorRepo.findByActiveTrue();
        // Öksüz ping alarmı temizliği: host rename/silme sonrası recovery'nin asla kapatamadığı açık
        // PING_DOWN alarmlarını kapat (aktif+pasif TÜM mevcut host'lara göre). Aktif izleme yoksa da çalışır.
        if (orphanCleanupDue("ping")) cleanupOrphanPingAlerts();   // R3-3 B: ayrıştırıldı
        if (monitors.isEmpty()) return;
        int checked = 0;
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        // Yavaşlık AYRI pipeline: PING_DOWN ile aynı listede taşınsaydı tek bir alarm türü iki
        // farklı olayı (erişilemiyor / yavaşladı) anlatır, biri diğerini kapatırdı (port deseni).
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        // Faz 1: gating sweep thread'inde; ağ kontrolü certCheckExecutor'da paralel başlar (F1).
        List<Map.Entry<PingMonitor, java.util.function.Supplier<Map<String, Object>>>> started = new ArrayList<>();
        for (PingMonitor m : monitors) {
            if (!classicCheckDue("ping", m.getId(), m.getIntervalSeconds())) continue;   // aralığı dolmadı → bu sweep'te atla (R3-3 FX)
            started.add(Map.entry(m, startNetworkCheck(() -> recheckPing(m))));
        }
        // Faz 2: sonuçlar sweep thread'inde SIRALI işlenir.
        for (var entry : started) {
            PingMonitor m = entry.getKey();
            try {
                Map<String, Object> r = entry.getValue().get();
                MonitoringOutageService.SweepItem downItem = pingSweepItem(m, r);   // D-A3-5: ICMP ölçülemediyse null
                if (downItem != null) sweep.add(downItem);
                baselinePingScheduled(m, r);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider)
                MonitoringOutageService.SweepItem slowItem = pingSlowSweepItem(m, r);   // D-7: ölçülemediyse null
                if (slowItem != null) slowSweep.add(slowItem);
                checked++;
            } catch (Exception e) {
                log.warn("Ping check failed for {}: {}", m.getHost(), e.getMessage());
            }
        }
        feedPingSweep(sweep, slowSweep);   // R3-3 B: ayrıştırıldı (dağıtık değerlendiriciyle ortak)
        log.debug("Ping checks complete: {} monitors", checked);
    }

    // ── R3-3 B ping (çok pod Sürüm 3-3, paket B) — klasik gövdeden SAF ayrıştırma ──────────────────────────────────────

    /** Öksüz ping alarmı temizliği (klasik gövdeden ayrıştırıldı; dağıtık kipte lider görevi). */
    private void cleanupOrphanPingAlerts() {
        try {
            java.util.Set<String> existingHosts = new java.util.HashSet<>(pingMonitorRepo.findOrphanCheckKeys());   // PF3 #3: tek kolon
            escalationService.resolveOrphanedPingAlerts(existingHosts);
        } catch (Exception e) {
            log.warn("Öksüz ping alarmı temizliği başarısız: {}", e.getMessage());
        }
    }

    /** Ping alarm pipeline'ı (DOWN önce, SLOW sonra; klasik sıra). */
    private void feedPingSweep(List<MonitoringOutageService.SweepItem> sweep,
                               List<MonitoringOutageService.SweepItem> slowSweep) {
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PING_DOWN, sweep);
        } catch (Exception e) {
            log.warn("Ping outage processing failed: {}", e.getMessage(), e);
        }
        try {
            monitoringOutageService.handleSweepResults(EscalationService.TYPE_PING_SLOW, slowSweep);
        } catch (Exception e) {
            log.warn("Ping slow outage processing failed: {}", e.getMessage());
        }
    }

    /** Dağıtık kipte ping taramasının LİDER görevi: öksüz alarm temizliği (5 dk'da bir). */
    private void runPingDuties() {
        if (orphanCleanupDue("ping")) cleanupOrphanPingAlerts();
    }
    // ── /R3-3 B ping ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Ping check + ping_checks persist'i. N/A (ortam ICMP'ye izin vermiyor) → DOWN sayılmaz
     *  (yanlış alarm önlemek için status=up); kayıt up=false + error ile tutulur. */
    private Map<String, Object> recheckPing(PingMonitor m) {
        String persistedAt = null;
        Map<String, Object> r = pingCheckerService.check(m.getHost(), m.getIpVersion(),
                m.getPacketCount() != null ? m.getPacketCount() : 4,
                m.getTimeoutMs() != null ? m.getTimeoutMs() : 5000);
        if (workerJobAbandoned()) return abandonedCheckJob();   // R3-3 son inceleme F4: işçi bıraktı → geçmiş satırı yok
        boolean up = Boolean.TRUE.equals(r.getOrDefault("up", false));
        boolean na = Boolean.TRUE.equals(r.get("na"));
        PingCheck pingWritten = null;
        try {
            PingCheck check = new PingCheck();
            check.setMonitorId(m.getId());
            check.setUp(up);
            check.setRttMs(r.get("rtt_ms") instanceof Number n ? n.longValue() : null);
            check.setPacketLoss(r.get("packet_loss") instanceof Number n ? n.intValue() : null);
            check.setError((String) r.get("error"));
            check.setCheckedAt(ISO.format(Instant.now()));
            // Hata teşhisi (2026-10-05): ICMP'nin bu pod'da olmaması (na) artık ICMP_UNAVAILABLE olarak kalıcı — satır
            // yine up=false (geçmiş/oran davranışı aynı), ama "hedef çöktü" ile karışmaz.
            check.setFailureReason(CheckFailure.reasonOf(r));
            check.setFailureDetail(CheckFailure.detailOf(r));
            check.setRecheck(CheckRunContext.recheckFlag());   // H paketi: teyit / kurtarma satırı erişilebilirliğe girmez
            check.setInMaintenance(maintenanceMark(m.getHost()));   // R1: planlı bakım işareti
            PingCheck savedPing = pingCheckRepo.save(check);
            pingWritten = savedPing != null ? savedPing : check;
            persistedAt = check.getCheckedAt();
        } catch (Exception e) {
            log.warn("Ping kaydı yazılamadı: {} — {}", m.getHost(), e.getMessage());
        }
        activityLog.recordCheck(ActivityLogService.PING, m.getId(), m.getName(),
                m.getHost(), m.getTeamId(), false, "scheduler", r, ActivityLogService.refs(pingWritten));
        Map<String, Object> out = pingOutcome(r);
        // Taban çizgisi bu ölçümün KENDİSİNİ içermemeli: kayıt zaten yazıldı, pencerenin üst
        // sınırı olarak damgası taşınır (yoksa ölçüm kendi ortalamasını yukarı çekip sapmayı gizler).
        if (persistedAt != null) out.put("checked_at", persistedAt);
        return out;
    }

    @Scheduled(fixedDelayString = DNS_SWEEP_TICK, initialDelayString = "60000")
    public void runDnsChecks() {
        noteSweepTick();   // tıkanma ölçüsü (MP-24): liderlik / duraklatma kapısından ÖNCE
        if (!appSettings.getBoolean("site.monitor.dns.alert-enabled", true)) return;   // izleme duraklatıldı → kontrol+alarm yok
        if (!isSweepLeader()) return;   // tarama liderliği (2026-10-09): alarm hattını besleyen taramalar küme genelinde TEK pod'da
        // HA: tüm-tur dağıtık kilit — 2+ pod'da bir turu yalnız bir pod çalıştırır.
        if (!tryAcquireSchedulerLock("dns-sweep", sweepLockTtlMinutes)) {
            logSkip("DNS sweep — lock başka instance'da, atlanıyor");
            return;
        }
        try {
            runDnsChecksLocked();
        } finally {
            releaseSchedulerLock("dns-sweep");
        }
    }

    /** Tüm-tur kilit içinde çalışan gerçek DNS sweep gövdesi (bkz. runDnsChecks). */
    private void runDnsChecksLocked() {
        if (distributedMode(com.sitemonitor.service.checks.CheckJobTypes.DNS)) { runDnsDuties(); return; }   // R3-3 B: dağıtık kip → yalnız lider görevleri
        if (classicHeldForDrain(com.sitemonitor.service.checks.CheckJobTypes.DNS)) return;   // R3-3 FX (DH-M1 c): devir birikimi önce, dönem harcanmaz
        requeuePendingDnsChanges();
        List<DnsMonitor> monitors = dnsMonitorRepo.findByActiveTrue();
        if (monitors.isEmpty()) return;
        // Skip monitors whose domain is no longer in active inventory (soft-deleted / inactive)
        // Elle yüklenen sertifika kaydı (2026-10-06) bir ağ hedefi değildir → envanter türevi DNS izlemesine kapı açmaz.
        Set<String> activeDomains = activeNetworkInventoryDomains();   // R3-3 B: ayrıştırıldı
        String now = ISO.format(Instant.now());
        int checked = 0, skipped = 0;
        boolean cleanupDue = orphanCleanupDue("dns");
        // Envanteri pasifleşen monitör hiç kontrol edilmiyor → recovery de gelmiyor; açık alarm sessizce
        // kapatılmazsa sonsuza kadar açık kalır (port sweep'iyle aynı desen).
        Set<String> skippedDomains = new LinkedHashSet<>();
        Set<String> checkableDomains = new HashSet<>();
        List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> slowSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> unexpectedSweep = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> inconsistentSweep = new ArrayList<>();
        List<MonitoringOutageService.DnsChange> changes = new ArrayList<>();
        DnsSweepSettings settings = dnsSweepSettings();   // R3-3 B: ayrıştırıldı (aynı ayar okumaları, aynı sıra)
        List<String> dnsResolvers = settings.resolvers();
        // Faz 1: gating sweep thread'inde; ana DNS sorgusu + (opt-in) propagation sorgusu monitör başına
        // iki bağımsız task olarak certCheckExecutor'da paralel başlar (F1).
        record DnsStarted(DnsMonitor m,
                          java.util.function.Supplier<Map<String, Object>> main,
                          java.util.function.Supplier<Map<String, Object>> prop) {}
        List<DnsStarted> started = new ArrayList<>();
        for (DnsMonitor m : monitors) {
            // Standalone monitör (DNS sayfasından eklenen, sertifikadan bağımsız) envanter-skip'i baypas eder.
            if (inventoryGated(m.getStandalone(), m.getDomain(), activeDomains)) {   // R3-3 B: ortak kapı
                skipped++;
                if (m.getDomain() != null) skippedDomains.add(m.getDomain());
                continue;
            }
            if (m.getDomain() != null) checkableDomains.add(m.getDomain());   // checkDue ile atlanan da KONTROL EDİLEBİLİR
            if (!classicCheckDue("dns", m.getId(), m.getIntervalSeconds())) continue;   // aralığı dolmadı → bu sweep'te atla (port/ping/keyword ile paritede; R3-3 FX)
            var main = startNetworkCheck(() -> dnsCheckerService.check(m.getDomain(), m.getRecordType()));
            var prop = dnsPropagationWanted(m, dnsResolvers)   // R3-3 B: ortak kural
                    ? startNetworkCheck(() -> dnsCheckerService.checkPropagation(m.getDomain(), m.getRecordType(), dnsResolvers))
                    : null;
            started.add(new DnsStarted(m, main, prop));
        }
        skippedDomains.removeAll(checkableDomains);   // aynı domain'i izleyen aktif monitör varsa alarmı bırak
        if (cleanupDue && !skippedDomains.isEmpty()) closeInventoryInactiveDnsAlerts(skippedDomains);   // R3-3 B: ayrıştırıldı
        // Faz 2: sonuçlar sweep thread'inde SIRALI işlenir — prevOk okuma/DnsRecord save/değişiklik
        // tespiti/item kurulumu birebir korunur; iki ayrı try/catch aynen (ana warn, propagation debug).
        for (DnsStarted st : started) {
            DnsMonitor m = st.m();
            try {
                Map<String, Object> r = st.main().get();
                DnsPersisted p = persistDnsRecord(m, r, now);   // R3-3 B: ayrıştırıldı (taban + dns_records + etkinlik)
                addDnsMainItems(m, r, p, settings, sweep, slowSweep, unexpectedSweep, changes);   // R3-3 B: ayrıştırıldı
                checked++;
            } catch (Exception e) {
                log.warn("DNS check failed for {} {}: {}", m.getRecordType(), m.getDomain(), e.getMessage());
            }
            // Çoklu-resolver tutarlılık (propagation) — OPT-IN: yalnız propagationCheck açık monitörlerde.
            // Domain'i her public resolver'a AYRI sorar; cevaplar farklıysa DNS_INCONSISTENT (teyitli; oto-kapanır).
            if (st.prop() != null) {
                try {
                    inconsistentSweep.add(dnsInconsistentSweepItem(m, st.prop().get(), dnsResolvers));   // R3-3 B: ayrıştırıldı
                } catch (Exception ex) {
                    log.debug("DNS propagation check failed for {}: {}", m.getDomain(), ex.getMessage());
                }
            }
        }
        feedDnsSweep(sweep, slowSweep, changes, unexpectedSweep, inconsistentSweep);   // R3-3 B: ayrıştırıldı
        log.debug("DNS checks complete: {} monitors ({} skipped — not in active inventory)", checked, skipped);
    }

    // ── R3-3 B dns (çok pod Sürüm 3-3, paket B; tasarım R3-3 §4.1 / §4.2) — klasik gövdeden SAF ayrıştırma ────────────
    // Klasik 2. aşama = persistDnsRecord (taban + dns_records + etkinlik) + addDnsMainItems (kalemler + DnsChange) +
    // dnsInconsistentSweepItem; dağıtık iş gövdesi (runDnsJob) aynı persistDnsRecord'u, değerlendirici (addDnsResultItems)
    // aynı kurucuları çağırır. Bir sonucun TÜM kalemleri aynı handleDnsSweep çağrısında kalır (MOS günlük yeniden uyarı kuralı).

    /** DNS taramasının tur başına okunan ayarları (klasik sırayla okunur). */
    record DnsSweepSettings(int slowThresholdMs, int slowConfirmAttempts, int slowConfirmIntervalMs, List<String> resolvers) {}

    /** DNS taramasının ayarları — klasik gövdedeki okumaların AYNISI (eşik, teyit sayısı / aralığı, çözümleyici listesi). */
    DnsSweepSettings dnsSweepSettings() {
        int slowThresholdMs       = appSettings.getInt("site.monitor.dns.slow-threshold-ms", 1500);
        int slowConfirmAttempts   = appSettings.getInt("site.monitor.dns.slow-confirm-attempts", 3);
        int slowConfirmIntervalMs = appSettings.getInt("site.monitor.dns.slow-confirm-interval-ms", 60000);
        // Çoklu-resolver tutarlılık (propagation) için public resolver listesi (opt-in monitörlerde kullanılır).
        List<String> dnsResolvers = java.util.Arrays.stream(
                        appSettings.getString("site.monitor.dns.resolvers", "8.8.8.8,1.1.1.1,9.9.9.9").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new DnsSweepSettings(slowThresholdMs, slowConfirmAttempts, slowConfirmIntervalMs, dnsResolvers);
    }

    /** Yayılım (çoklu çözümleyici) sorgusu yapılır mı — izlemede açık VE en az iki çözümleyici var. */
    static boolean dnsPropagationWanted(DnsMonitor m, List<String> dnsResolvers) {
        return Boolean.TRUE.equals(m.getPropagationCheck()) && dnsResolvers != null && dnsResolvers.size() >= 2;
    }

    /** Envanterde aktif olmadığı için atlanan türev DNS izlemelerinin açık alarmları sessizce kapanır. */
    private void closeInventoryInactiveDnsAlerts(Set<String> skippedDomains) {
        log.info("DNS izlemesi envanterde aktif olmadığı için atlandı ({}): {}", skippedDomains.size(), skippedDomains);
        for (String domain : skippedDomains) {
            escalationService.resolveOpenAlertsSilently(domain, DNS_SKIP_ALERT_TYPES,
                    "Sistem (envanterde aktif değil — izleme durdu)");
        }
    }

    /**
     * Bir DNS sorgusunun kalıcılaştırılmış hâli: başarı, değerler, değişiklik tabanı (son ZAMANLANMIŞ başarılı kayıt) ve
     * kaydın zaman damgası ({@code checkedAt} — DNS_CHANGED kararı (izleme, damga) ile anahtarlanır).
     */
    record DnsPersisted(boolean success, List<String> values, String valueStr, String prevValue, boolean changed,
                        boolean rotated, String checkedAt) {}

    /**
     * Değişiklik tabanı bu izlemenin ŞİMDİKİ hedefine mi ait (2026-11-19): kayıt tipi aynı ve (kayıtta varsa) alan adı aynı
     * (harf duyarsız). NULL alanlar eski kayıttır → o parça kıyaslanmaz (bugünkü kural).
     */
    public static boolean sameDnsTarget(DnsRecord prev, DnsMonitor m) {
        if (prev == null || m == null) return false;
        if (prev.getRecordType() != null && m.getRecordType() != null
                && !prev.getRecordType().equalsIgnoreCase(m.getRecordType())) return false;
        return prev.getCheckedDomain() == null || m.getDomain() == null || prev.getCheckedDomain().equalsIgnoreCase(m.getDomain());
    }

    /**
     * Taban okuma + {@code dns_records} kaydı ({@code change_state} dahil) + etkinlik — klasik 2. aşamanın kalıcılaştırma
     * bölümü (ayrıştırıldı; dağıtık işte işçi pod'da koşar). Kayıt hatası FIRLATIR (klasik: o izleme kalem üretmez).
     */
    DnsPersisted persistDnsRecord(DnsMonitor m, Map<String, Object> r, String now) {
        boolean success = Boolean.TRUE.equals(r.get("success"));
        @SuppressWarnings("unchecked")
        List<String> values = (List<String>) r.getOrDefault("values", List.of());
        String valueStr = String.join("\n", values);

        // Değişiklik tespiti SADECE başarılı sorguda ve son BAŞARILI
        // kayda karşı yapılır — aksi halde dolu→boş(hata) geçişi sahte
        // CHANGED üretir (DNS_FAILURE her seferinde DNS_CHANGED'i tetiklerdi).
        // Taban YALNIZ ZAMANLANMIŞ kayıtlardan (2026-09-29): elle kontrol yeni değeri kaydediyordu ve sweep
        // onu taban alınca değişikliği "yok" sayıyordu — tek bir "Şimdi kontrol et" DNS_CHANGED alarmını
        // KALICI olarak yutuyordu. Elle kontrol alarm açmaz; değişikliği sweep kendi kurallarıyla alarmlar.
        DnsRecord prevOk = success
                ? dnsRecordRepo.findLatestScheduledSuccessful(m.getId()).orElse(null)
                : null;
        // Taban BAŞKA bir alan adının / kayıt tipinin kaydıysa (izleme düzenlendi ya da envanter yeniden adlandırıldı)
        // karşılaştırma yok (2026-11-19): eski adın değerleri yeni adın değerleriyle sahte DNS_CHANGED açıyordu. Bu kayıt
        // sonraki turun tabanı olur. checked_domain NULL = eski kayıt → yalnız kayıt tipi kıyaslanır (o hep yazılıyordu).
        if (prevOk != null && !sameDnsTarget(prevOk, m)) prevOk = null;
        String prevValue = prevOk != null ? prevOk.getValue() : null;
        // CDN rotasyonu (2026-11-18): eski + yeni değerlerin tamamı aynı CDN'in yayımlanmış aralığındaysa ROTATED (alarm yok).
        DnsCheckerService.ChangeKind kind = success
                ? DnsCheckerService.detectChange(prevValue, valueStr, dnsCheckerService.cdnRotationEnabled())
                : DnsCheckerService.ChangeKind.NONE;
        boolean changed = kind == DnsCheckerService.ChangeKind.CHANGED;
        boolean rotated = kind == DnsCheckerService.ChangeKind.ROTATED;

        DnsRecord record = new DnsRecord();
        record.setMonitorId(m.getId());
        record.setRecordType(m.getRecordType());
        record.setCheckedDomain(m.getDomain());
        record.setValue(valueStr);
        record.setChanged(changed);
        record.setRotated(rotated);
        record.setPreviousValue(prevValue);
        record.setCheckedAt(now);
        record.setTtl(r.get("ttl") instanceof Number tn ? tn.longValue() : null);
        record.setResponseMs(r.get("response_ms") instanceof Number rn ? rn.longValue() : null);
        record.setInMaintenance(maintenanceMark(m.getDomain()));   // R1: planlı bakım işareti
        // Hata teşhisi (2026-10-05): başarısız sorgunun hata metni + nedeni ilk kez saklanır. YALNIZ !success'te
        // yazılır; value ('' = başarısız), changed/rotated ve değişiklik tabanı yukarıdaki gibi DEĞİŞMEDİ.
        if (!success) DnsCheckerService.applyFailure(record, r);
        // Çok pod R1-B (MP-13): bu satır sonraki turun TABANI olur — değişiklik bir daha algılanmaz. Karar verilene
        // dek satır PENDING bekler; teyit zinciri yarıda kalırsa (liderlik devri, kapı, kapanış) tarama lideri
        // sonraki turda yeniden kuyruğa alır (requeuePendingDnsChanges). Alarmlanmayacak değişiklik (izlemede
        // kapalı, beklenen-değer içinde, tür bildirimleri kapalı) baştan SUPPRESSED.
        if (changed) record.setChangeState(dnsChangeWillAlarm(m, values)
                ? com.sitemonitor.service.monitoring.ChangeStates.PENDING
                : com.sitemonitor.service.monitoring.ChangeStates.SUPPRESSED);
        DnsRecord savedRecord = dnsRecordRepo.save(record);
        activityLog.recordCheck(ActivityLogService.DNS, m.getId(), m.getName(),
                m.getDomain() + " " + m.getRecordType(), m.getTeamId(), false, "scheduler", r,
                ActivityLogService.refs(savedRecord != null ? savedRecord : record));
        return new DnsPersisted(success, values, valueStr, prevValue, changed, rotated, now);
    }

    /**
     * Bir DNS sorgusundan DNS_FAILURE + (başarılıysa) DNS_SLOW + (beklenen değer kilidi varsa) DNS_UNEXPECTED kalemleri ve
     * (değiştiyse, alarmlanacaksa) {@code DnsChange} — klasik 2. aşamanın kalem bölümü (ayrıştırıldı).
     */
    void addDnsMainItems(DnsMonitor m, Map<String, Object> r, DnsPersisted p, DnsSweepSettings settings,
                         List<MonitoringOutageService.SweepItem> sweep,
                         List<MonitoringOutageService.SweepItem> slowSweep,
                         List<MonitoringOutageService.SweepItem> unexpectedSweep,
                         List<MonitoringOutageService.DnsChange> changes) {
        boolean success = p.success();
        List<String> values = p.values();
        String valueStr = p.valueStr();
        String prevValue = p.prevValue();
        String now = p.checkedAt();
        int slowThresholdMs = settings.slowThresholdMs();
        int slowConfirmAttempts = settings.slowConfirmAttempts();
        int slowConfirmIntervalMs = settings.slowConfirmIntervalMs();

        baselineDnsScheduled(m, r, success);   // taban çizgisi açıksa r'ye baseline_* enjekte eder + örnek yazar (lider; addDnsMainItems yalnız zamanlanmış yolda)

        sweep.add(dnsFailureSweepItem(m, r, success));

        // YAVAŞ/TIMEOUT'lu çözümleme: çözüm BAŞARILI ama response_ms eşiği aşıyor (primary DNS timeout
        // → fallback). Ayrı DNS_SLOW alarmı; 1 dk arayla 3 yeniden ölçümde de yavaşsa doğrulanır (ctxExtra).
        if (success) {
            // Taban çizgisi AÇIK → sabit eşik yerine öğrenen bant yolu (CTX_ON yalnız başarılı çözümde set edilir).
            if (Boolean.TRUE.equals(r.get(com.sitemonitor.service.baseline.BaselineService.CTX_ON))) {
                MonitoringOutageService.SweepItem bi = dnsBaselineSlowItem(m, r);
                if (bi != null) slowSweep.add(bi);
            } else {
            long responseMs = r.get("response_ms") instanceof Number rn2 ? rn2.longValue() : 0L;
            int effSlow = m.getSlowThresholdMs() != null ? m.getSlowThresholdMs() : slowThresholdMs;  // per-monitor eşik ?? global
            boolean slow = responseMs > effSlow;
            Map<String, Object> slowCtx = new LinkedHashMap<>();
            slowCtx.put("record_type", m.getRecordType());
            slowCtx.put("monitor_id", m.getId());   // D-b2: sahiplik (Y-1) + kardeş gözlemi + e-posta derin linki
            slowCtx.put("response_ms", responseMs);
            slowCtx.put("slow_threshold_ms", effSlow);
            slowCtx.put("monitor_confirm_attempts", slowConfirmAttempts);
            slowCtx.put("monitor_confirm_interval_ms", (long) slowConfirmIntervalMs);
            if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) slowCtx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) slowCtx.put("standalone", true);   // yalnız bağımsız → alarm takıma
            if (m.getNotificationGroupId() != null) slowCtx.put("notification_group_id", m.getNotificationGroupId());
            slowSweep.add(new MonitoringOutageService.SweepItem(
                    EscalationService.TYPE_DNS_SLOW, m.getDomain(), m.getRecordType(),
                    !slow, slow ? responseMs + " ms" : null,
                    chanCtx(slowCtx, m), () -> recheckDnsSlow(m, effSlow)));
            }
        }

        // BEKLENEN-DEĞER KİLİDİ: sabitlenen "beklenen değer"de OLMAYAN bir değer çözümlenirse
        // DNS_UNEXPECTED (esnek/hijack-odaklı). State alarmı: değer beklenene dönünce oto-kapanır.
        if (success && m.getExpectedValue() != null && !m.getExpectedValue().isBlank()) {
            List<String> unexpected = DnsCheckerService.unexpectedValues(m.getExpectedValue(), values);
            Map<String, Object> unexpCtx = new LinkedHashMap<>();
            unexpCtx.put("record_type", m.getRecordType());
            unexpCtx.put("monitor_id", m.getId());   // D-b2
            unexpCtx.put("unexpected_values", unexpected);
            unexpCtx.put("expected_values", DnsCheckerService.splitLines(m.getExpectedValue()));
            if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) unexpCtx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) unexpCtx.put("standalone", true);   // yalnız bağımsız → alarm takıma
            if (m.getNotificationGroupId() != null) unexpCtx.put("notification_group_id", m.getNotificationGroupId());
            unexpectedSweep.add(new MonitoringOutageService.SweepItem(
                    EscalationService.TYPE_DNS_UNEXPECTED, m.getDomain(), m.getRecordType(),
                    unexpected.isEmpty(), unexpected.isEmpty() ? null : String.join(", ", unexpected),
                    chanCtx(confirmCtx(unexpCtx, m.getConfirmAttempts(), m.getConfirmIntervalSeconds(), m.getRecoveryChecks(), m.getRecoveryIntervalSeconds()), m), () -> recheckDnsUnexpected(m)));
        }

        if (p.changed()) {
            // Bastırma (kayıt yine changed=true saklanır; yalnız alarm hattı atlanır):
            //  1) monitör bazlı aç/kapa (null=açık), 2) beklenen-set flip'i — canlı değerlerin TAMAMI
            //  kullanıcının sabitlediği beklenen listedeyse (iç/dış IP split-horizon gidip-gelmesi).
            boolean changeAlertOn = !Boolean.FALSE.equals(m.getDnsChangeAlertEnabled());
            boolean expectedFlip  = DnsCheckerService.withinExpected(m.getExpectedValue(), values);
            if (changeAlertOn && !expectedFlip) {
                log.warn("DNS change detected for {} {}: was='{}' now='{}'",
                        m.getRecordType(), m.getDomain(), prevValue, valueStr);
                // DNS_CHANGED artık 3× teyitli: değişiklik ardışık kontrollerde kalıcıysa alarmlanır
                // (geçici/rotasyon baseline'a dönerse iptal). Baseline = değişiklik öncesi bilinen-iyi değer.
                changes.add(new MonitoringOutageService.DnsChange(
                        m.getDomain(), m.getRecordType(), prevValue, valueStr, now, alarmTeamOf(m.getStandalone(), m.getTeamId()),
                        m.getNotificationGroupId(),
                        () -> recheckDnsChanged(m, prevValue),
                        m.getNotifyEmail(), m.getNotifyWebhook(),   // kanal bayrakları diğer 8 kalemle parite
                        Boolean.TRUE.equals(m.getStandalone()) ? Boolean.TRUE : null,   // O1: bağımsız işareti
                        m.getId(),   // D-b2: olayı açan izleme (sahiplik + günlük yeniden uyarı kaydı)
                        m.getAlertLevel()));   // Y-A3-2: izlemenin seçili seviyesi (changeCtx → alert_level)
            } else {
                log.info("DNS change suppressed for {} {} ({}): was='{}' now='{}'",
                        m.getRecordType(), m.getDomain(),
                        changeAlertOn ? "expected-flip" : "alert-disabled", prevValue, valueStr);
            }
        }
    }

    /** Çoklu-çözümleyici yayılım sonucundan DNS_INCONSISTENT kalemi (klasik 2. aşamadan ayrıştırıldı). */
    MonitoringOutageService.SweepItem dnsInconsistentSweepItem(DnsMonitor m, Map<String, Object> prop,
                                                               List<String> dnsResolvers) {
        boolean inconsistent = Boolean.TRUE.equals(prop.get("inconsistent"));
        @SuppressWarnings("unchecked")
        Map<String, String> perResolver = (Map<String, String>) prop.getOrDefault("per_resolver", Map.of());
        String detail = perResolver.entrySet().stream()
                .map(en -> en.getKey() + "→" + en.getValue()).collect(Collectors.joining(" | "));
        Map<String, Object> incCtx = new LinkedHashMap<>();
        incCtx.put("record_type", m.getRecordType());
        incCtx.put("monitor_id", m.getId());   // D-b2
        incCtx.put("resolver_detail", detail);
        if (alarmTeamOf(m.getStandalone(), m.getTeamId()) != null) incCtx.put("team_id", m.getTeamId()); if (Boolean.TRUE.equals(m.getStandalone())) incCtx.put("standalone", true);   // yalnız bağımsız → alarm takıma
        if (m.getNotificationGroupId() != null) incCtx.put("notification_group_id", m.getNotificationGroupId());
        return new MonitoringOutageService.SweepItem(
                EscalationService.TYPE_DNS_INCONSISTENT, m.getDomain(), m.getRecordType(),
                !inconsistent, inconsistent ? detail : null,
                chanCtx(confirmCtx(incCtx, m.getConfirmAttempts(), m.getConfirmIntervalSeconds(), m.getRecoveryChecks(), m.getRecoveryIntervalSeconds()), m), () -> recheckDnsPropagation(m, dnsResolvers));
    }

    /** DNS alarm pipeline'ı (hata + değişiklik + beklenmeyen + tutarsızlık) — TEK çağrı; hatası taramayı kırmasın. */
    private void feedDnsSweep(List<MonitoringOutageService.SweepItem> sweep,
                              List<MonitoringOutageService.SweepItem> slowSweep,
                              List<MonitoringOutageService.DnsChange> changes,
                              List<MonitoringOutageService.SweepItem> unexpectedSweep,
                              List<MonitoringOutageService.SweepItem> inconsistentSweep) {
        try {
            monitoringOutageService.handleDnsSweep(sweep, slowSweep, changes, unexpectedSweep, inconsistentSweep);
        } catch (Exception e) {
            log.warn("DNS outage processing failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Dağıtık kipte DNS taramasının LİDER görevleri: bekleyen değişikliklerin yeniden kuyruğu + süre dolumu geçişi
     * ({@link #requeuePendingDnsChanges}) ve envanter dışı türev izlemelerin sessiz kapanışı.
     */
    private void runDnsDuties() {
        requeuePendingDnsChanges();
        List<DnsMonitor> monitors = dnsMonitorRepo.findByActiveTrue();
        if (monitors.isEmpty()) return;
        if (!orphanCleanupDue("dns")) return;
        Set<String> activeDomains = activeNetworkInventoryDomains();
        Set<String> skippedDomains = new LinkedHashSet<>();
        Set<String> checkableDomains = new HashSet<>();
        for (DnsMonitor m : monitors) {
            if (inventoryGated(m.getStandalone(), m.getDomain(), activeDomains)) {
                if (m.getDomain() != null) skippedDomains.add(m.getDomain());
            } else if (m.getDomain() != null) {
                checkableDomains.add(m.getDomain());
            }
        }
        skippedDomains.removeAll(checkableDomains);
        if (!skippedDomains.isEmpty()) closeInventoryInactiveDnsAlerts(skippedDomains);
    }
    // ── /R3-3 B dns ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** DNS teyit re-check'i — BİLEREK DnsRecord persist ETMEZ: dns_records
     *  değişiklik-tespiti state'idir, 30 sn'lik teyit satırları kirletir. */
    private Map<String, Object> recheckDns(DnsMonitor m) {
        Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", Boolean.TRUE.equals(r.get("success")) ? "up" : "down");
        out.put("error", r.get("error"));
        return out;
    }

    /** DNS_SLOW teyit re-check'i: çözüm başarılı ama hâlâ yavaş (response_ms > eşik) ise "down" (teyit sürer);
     *  hızlandıysa "up". Çözülemiyorsa "skipped" (D-b4, 2026-09-29): süre ÖLÇÜLEMEDİ — eskiden "up" sayılıp kurtarma
     *  zinciri yavaşlık alarmını ad çözülemezken "ÇÖZÜLDÜ" diye kapatıyordu; başarısızlık DNS_FAILURE'ın işi. */
    private Map<String, Object> recheckDnsSlow(DnsMonitor m, int thresholdMs) {
        Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
        boolean success = Boolean.TRUE.equals(r.get("success"));
        long responseMs = r.get("response_ms") instanceof Number rn ? rn.longValue() : 0L;
        boolean slow = success && responseMs > thresholdMs;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", !success ? "skipped" : slow ? "down" : "up");
        out.put("error", slow ? responseMs + " ms" : (String) r.get("error"));
        return out;
    }

    /** DNS_CHANGED teyit re-check'i: canlı değer HÂLÂ pre-change baseline'dan AYRIK (CHANGED) ise "down"
     *  (değişiklik kalıcı → teyit sürer → alarm); baseline'a dönmüş / rotasyon / çözülemiyorsa "up"
     *  (geçici → alarm üretilmez). Baseline = değişikliğin önceki (bilinen-iyi) değeri. */
    private Map<String, Object> recheckDnsChanged(DnsMonitor m, String baseline) {
        Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
        boolean success = Boolean.TRUE.equals(r.get("success"));
        @SuppressWarnings("unchecked")
        List<String> values = (List<String>) r.getOrDefault("values", List.of());
        boolean stillChanged = success
                && DnsCheckerService.detectChange(baseline, String.join("\n", values), dnsCheckerService.cdnRotationEnabled())
                   == DnsCheckerService.ChangeKind.CHANGED;
        Map<String, Object> out = new LinkedHashMap<>();
        // D-c1 (2026-09-29): değişiklik BAŞARILI bir sorguyla gözlemlendi; teyitte ad ÇÖZÜLEMEMESİ geri dönüş kanıtı değildir
        // (ad sunucusu geçişlerinde geçici SERVFAIL tam da bu anlarda olur). Eskiden "up" = "geçici dalgalanma" sayılıp
        // zincir iptal ediliyordu; tur tabanı yeni değere geçtiği için değişiklik bir daha algılanmıyor, DNS_CHANGED KALICI
        // yutuluyordu. "skipped" de zinciri iptal eder (aynı kayıp) → çözülemeyen deneme "sürüyor" (down) sayılır.
        out.put("status", !success || stillChanged ? "down" : "up");
        out.put("error", !success ? "çözümlenemedi (değişiklik gözlemi korunur)" : stillChanged ? "changed" : null);
        return out;
    }

    // ── Kenar tetikli değişikliklerin kalıcı kararı (2026-10-21, çok pod R1-B, MP-13) ────────────────────────────────

    /** Değişiklik alarm hattına girer mi: izlemede açık (null = açık), beklenen-değer sapması değil, tür bildirimi açık. */
    private boolean dnsChangeWillAlarm(DnsMonitor m, List<String> liveValues) {
        return !Boolean.FALSE.equals(m.getDnsChangeAlertEnabled())
                && !DnsCheckerService.withinExpected(m.getExpectedValue(), liveValues)
                && appSettings.getBoolean("site.monitor.dns.alert-enabled", true);
    }

    /** Okuma kalıbı: ISO saniye ({@code checked_at} biçimi). */
    private static String isoAgo(long ms) {
        return ISO.format(Instant.now().minusMillis(ms));
    }

    /**
     * Karar verilmemiş (PENDING) DNS değişikliklerini yeniden teyide alır — tarama liderinin her DNS turunun İLK işi.
     *
     * <p>Değişmiş satır kaydedildiği anda sonraki turun tabanıdır: teyit zinciri (3 × 30 sn, bellekte) liderlik devrinde,
     * kapıda ya da kapanışta yarıda kalırsa değişiklik eskiden SONSUZA DEK kayboluyordu. Burada 2 saatten genç bekleyen
     * satırdan değişiklik yeniden kurulur (taban = satırın önceki değeri, yeniden kontrol = {@link #recheckDnsChanged}) ve
     * {@code MonitoringOutageService.requeueDnsChanges} ile teyide verilir (zincir bu pod'da zaten sürüyorsa atlanır).
     * Daha eski satır EXPIRED ({@code notification_logs} izi, satır başına bir kez); izlemesi silinmiş / pasif / envanteri
     * pasif ya da alarmı artık kapalı satır SUPPRESSED. Sorgu yalnız işlenebilir aralığı (+ pay) okur ve bekleyen satırların
     * kısmi dizinine uyar (koşul düz metin 'PENDING' — bağlı parametreyle genel plan kısmi dizini kullanamazdı); kolon
     * henüz yoksa (ilk açılış saniyeleri) sessizce atlanır.
     */
    void requeuePendingDnsChanges() {
        if (monitoringOutageService == null) return;
        expireStalePendingChanges("dns_records", EscalationService.TYPE_DNS_CHANGED,
                com.sitemonitor.service.monitoring.ChangeStates.DNS_REQUEUE_MAX_AGE_MS);
        List<Map<String, Object>> rows;
        try {
            // "value" tırnaklı: H2'de anahtar sözcük (NON_KEYWORDS olmadan); PostgreSQL'de aynı kolon.
            rows = jdbcTemplate.queryForList("SELECT id, monitor_id, previous_value, \"value\" AS dns_value, checked_at, checked_domain "
                            + "FROM dns_records "
                            // ORDER BY checked_at: bekleyenlerin kısmi dizini / checked_at dizininde aralık taraması (büyük
                            // tablo — id sırası tüm tabloyu tarayabilirdi; bekleyen satır yokken bile)
                            + "WHERE change_state = '" + com.sitemonitor.service.monitoring.ChangeStates.PENDING + "' "
                            + "AND checked_at >= ? ORDER BY checked_at LIMIT "
                            + com.sitemonitor.service.monitoring.ChangeStates.REQUEUE_BATCH,
                    isoAgo(com.sitemonitor.service.monitoring.ChangeStates.DNS_REQUEUE_LOOKBACK_MS));
        } catch (Exception e) {
            log.debug("Bekleyen DNS değişiklikleri okunamadı (kolon / tablo henüz yok olabilir): {}", e.toString());
            return;
        }
        if (rows == null || rows.isEmpty()) return;
        String expireBefore = isoAgo(com.sitemonitor.service.monitoring.ChangeStates.DNS_REQUEUE_MAX_AGE_MS);
        List<MonitoringOutageService.DnsChange> changes = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            try {
                long id = ((Number) row.get("id")).longValue();
                Long monitorId = row.get("monitor_id") instanceof Number n ? n.longValue() : null;
                String at = row.get("checked_at") == null ? null : String.valueOf(row.get("checked_at"));
                DnsMonitor m = monitorId == null ? null : dnsMonitorRepo.findById(monitorId).orElse(null);
                if (at == null || at.compareTo(expireBefore) < 0) {
                    // F6: koşullu EXPIRED — yalnız satırı güncelleyen pod izi yazar (satır başına tek iz).
                    if (decidePendingRow("dns_records", id, com.sitemonitor.service.monitoring.ChangeStates.EXPIRED)) {
                        monitoringOutageService.traceChangeExpired(EscalationService.TYPE_DNS_CHANGED,
                                m == null ? null : m.getDomain(), monitorId, at,
                                com.sitemonitor.service.monitoring.ChangeStates.DNS_REQUEUE_MAX_AGE_MS);
                    }
                    continue;
                }
                String value = row.get("dns_value") == null ? "" : String.valueOf(row.get("dns_value"));
                String prev = row.get("previous_value") == null ? null : String.valueOf(row.get("previous_value"));
                boolean live = m != null && Boolean.TRUE.equals(m.getActive())
                        && (Boolean.TRUE.equals(m.getStandalone()) || inventoryLive(m.getDomain()));
                // Satır başka alan adının (izleme o arada yeniden adlandırıldı): eski taban yeni alan adıyla kıyaslanmaz
                // (2026-11-19, yayın sonrası düzeltme — yarıda kalmış zincir sahte DNS_CHANGED açıyordu).
                Object cd = row.get("checked_domain");
                boolean otherTarget = m != null && cd != null && m.getDomain() != null && !cd.toString().equalsIgnoreCase(m.getDomain());
                if (!live || otherTarget || !dnsChangeWillAlarm(m, DnsCheckerService.splitLines(value))) {
                    decidePendingRow("dns_records", id, com.sitemonitor.service.monitoring.ChangeStates.SUPPRESSED);
                    continue;
                }
                final DnsMonitor mon = m;
                final String baseline = prev;
                changes.add(new MonitoringOutageService.DnsChange(
                        m.getDomain(), m.getRecordType(), prev, value, at, alarmTeamOf(m.getStandalone(), m.getTeamId()),
                        m.getNotificationGroupId(),
                        () -> recheckDnsChanged(mon, baseline),
                        m.getNotifyEmail(), m.getNotifyWebhook(),
                        Boolean.TRUE.equals(m.getStandalone()) ? Boolean.TRUE : null,
                        m.getId(), m.getAlertLevel()));
            } catch (Exception e) {
                log.warn("Bekleyen DNS değişikliği yeniden kuyruğa alınamadı ({}): {}", row.get("id"), e.toString());
            }
        }
        if (changes.isEmpty()) return;
        try {
            monitoringOutageService.requeueDnsChanges(changes);
        } catch (Exception e) {
            log.warn("Bekleyen DNS değişiklikleri teyide verilemedi: {}", e.getMessage(), e);
        }
    }

    /** Tablo → son süre dolumu geçişinin anı (ms, zamanlama saati); 0 = bu pod'da hiç koşmadı. */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastPendingExpiryPassMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Süre dolumu geçişi (inceleme 2026-10-22, R3): okuma penceresinin DIŞINDA kalmış bekleyen satırlar — alt zaman sınırı
     * YOK — koşullu EXPIRED olur ve her biri bir {@code notification_logs} izi bırakır (yalnız satırı güncelleyen pod).
     * Pod başına {@code ChangeStates.EXPIRY_PASS_INTERVAL_MS}'de bir, geçiş başına en çok {@code REQUEUE_BATCH} satır.
     * {@code dns_records}'ta yalnız bekleyenlerin kısmi dizini geçerliyken koşar (yoksa büyük tablo baştan taranırdı;
     * pencere içindeki 2–3 saatlik satırları ana okuma yine kapatır); {@code domain_checks} küçük ({@code checked_at} dizini).
     */
    void expireStalePendingChanges(String table, String alertType, long maxAgeMs) {
        if (monitoringOutageService == null) return;
        long now = scheduleClock.getAsLong();
        Long last = lastPendingExpiryPassMs.get(table);
        if (last != null && now - last < com.sitemonitor.service.monitoring.ChangeStates.EXPIRY_PASS_INTERVAL_MS) return;
        if ("dns_records".equals(table) && !com.sitemonitor.service.monitoring.ChangeStates.dnsPendingIndexUsable(jdbcTemplate)) {
            log.debug("Bekleyen DNS değişiklikleri süre dolumu geçişi atlandı — kısmi dizin henüz hazır değil");
            return;
        }
        lastPendingExpiryPassMs.put(table, now);
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList("SELECT id, monitor_id, checked_at FROM " + table + " WHERE change_state = '"
                            + com.sitemonitor.service.monitoring.ChangeStates.PENDING + "' AND checked_at < ? "
                            + "ORDER BY checked_at LIMIT " + com.sitemonitor.service.monitoring.ChangeStates.REQUEUE_BATCH,
                    isoAgo(maxAgeMs));
        } catch (Exception e) {
            log.debug("Süresi dolan bekleyen değişiklikler okunamadı ({}): {}", table, e.toString());
            return;
        }
        if (rows == null) return;
        for (Map<String, Object> row : rows) {
            try {
                long id = ((Number) row.get("id")).longValue();
                Long monitorId = row.get("monitor_id") instanceof Number n ? n.longValue() : null;
                String at = row.get("checked_at") == null ? null : String.valueOf(row.get("checked_at"));
                if (!decidePendingRow(table, id, com.sitemonitor.service.monitoring.ChangeStates.EXPIRED)) continue;
                String domain = null;
                if (monitorId != null) {
                    domain = "dns_records".equals(table)
                            ? dnsMonitorRepo.findById(monitorId).map(DnsMonitor::getDomain).orElse(null)
                            : domainMonitorRepo.findById(monitorId).map(DomainMonitor::getDomain).orElse(null);
                }
                monitoringOutageService.traceChangeExpired(alertType, domain, monitorId, at, maxAgeMs);
            } catch (Exception e) {
                log.warn("Süresi dolan bekleyen değişiklik kapatılamadı ({} {}): {}", table, row.get("id"), e.toString());
            }
        }
    }

    /** Bekleyen satıra koşullu karar (yalnız PENDING iken). @return yazıldı mı */
    private boolean decidePendingRow(String table, long id, String state) {
        try {
            return jdbcTemplate.update("UPDATE " + table + " SET change_state = ? WHERE id = ? AND change_state = ?",
                    state, id, com.sitemonitor.service.monitoring.ChangeStates.PENDING) > 0;
        } catch (Exception e) {
            log.debug("Değişiklik kararı yazılamadı ({} #{}): {}", table, id, e.toString());
            return false;
        }
    }

    /**
     * Alan adı turunun DOMAINMON_CHANGED kalemleri + karar verilmemiş (PENDING) önceki değişiklikler (R1-B, MP-13) —
     * izlemenin vadesi gelmemiş olsa da. Değişmiş satır kaydedilir kaydedilmez tabandır; tur sonundaki değerlendirme
     * liderlik devrinde / kapıda düşerse değişiklik eskiden kayboluyordu. Bu turda yeni yazılan satır (zaten kalemde) tekrar
     * eklenmez; 6 saatten eski satır EXPIRED, izlemesi pasif / alarmı kapalı satır SUPPRESSED. Kararı alarm hattı yazar
     * ({@code MonitoringOutageService.markChange}).
     */
    private List<MonitoringOutageService.SweepItem> withPendingDomainChanges(List<DomainMonitor> monitors,
                                                                            List<MonitoringOutageService.SweepItem> fresh) {
        List<MonitoringOutageService.SweepItem> out = new ArrayList<>(fresh);
        expireStalePendingChanges("domain_checks", EscalationService.TYPE_DOMAINMON_CHANGED,
                com.sitemonitor.service.monitoring.ChangeStates.DOMAIN_REQUEUE_MAX_AGE_MS);
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList("SELECT id, monitor_id, checked_at, change_detail, registrar, days_remaining, "
                            + "expiry_date, source, status_codes, nameservers, transfer_lock FROM domain_checks "
                            + "WHERE change_state = '" + com.sitemonitor.service.monitoring.ChangeStates.PENDING + "' "
                            + "AND checked_at >= ? ORDER BY checked_at LIMIT "
                            + com.sitemonitor.service.monitoring.ChangeStates.REQUEUE_BATCH,
                    isoAgo(com.sitemonitor.service.monitoring.ChangeStates.DOMAIN_REQUEUE_LOOKBACK_MS));
        } catch (Exception e) {
            log.debug("Bekleyen alan adı değişiklikleri okunamadı (kolon / tablo henüz yok olabilir): {}", e.toString());
            return out;
        }
        if (rows == null || rows.isEmpty()) return out;
        Set<String> inSweep = new HashSet<>();
        for (MonitoringOutageService.SweepItem it : fresh) {
            Map<String, Object> c = it.ctxExtra();
            if (c != null) inSweep.add(c.get("monitor_id") + "|" + c.get("checked_at"));
        }
        Map<Long, DomainMonitor> active = new HashMap<>();
        for (DomainMonitor m : monitors) if (m.getId() != null && Boolean.TRUE.equals(m.getActive())) active.put(m.getId(), m);
        String expireBefore = isoAgo(com.sitemonitor.service.monitoring.ChangeStates.DOMAIN_REQUEUE_MAX_AGE_MS);
        for (Map<String, Object> row : rows) {
            try {
                long id = ((Number) row.get("id")).longValue();
                Long monitorId = row.get("monitor_id") instanceof Number n ? n.longValue() : null;
                String at = row.get("checked_at") == null ? null : String.valueOf(row.get("checked_at"));
                if (inSweep.contains(monitorId + "|" + at)) continue;
                DomainMonitor m = monitorId == null ? null : active.get(monitorId);
                if (at == null || at.compareTo(expireBefore) < 0) {
                    // F6: koşullu EXPIRED — yalnız satırı güncelleyen pod izi yazar (satır başına tek iz).
                    if (decidePendingRow("domain_checks", id, com.sitemonitor.service.monitoring.ChangeStates.EXPIRED)
                            && monitoringOutageService != null) {
                        DomainMonitor dm = m != null ? m
                                : monitorId == null ? null : domainMonitorRepo.findById(monitorId).orElse(null);
                        monitoringOutageService.traceChangeExpired(EscalationService.TYPE_DOMAINMON_CHANGED,
                                dm == null ? null : dm.getDomain(), monitorId, at,
                                com.sitemonitor.service.monitoring.ChangeStates.DOMAIN_REQUEUE_MAX_AGE_MS);
                    }
                    continue;
                }
                if (m == null || Boolean.FALSE.equals(m.getChangeAlert())) {
                    decidePendingRow("domain_checks", id, com.sitemonitor.service.monitoring.ChangeStates.SUPPRESSED);
                    continue;
                }
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("checked_at", at);
                r.put("change_detail", row.get("change_detail"));
                r.put("registrar", row.get("registrar"));
                r.put("days_remaining", row.get("days_remaining") instanceof Number d ? d.intValue() : null);
                r.put("expiry_date", row.get("expiry_date"));
                r.put("source", row.get("source"));
                r.put("status_codes", csvList(row.get("status_codes")));
                r.put("nameservers", csvList(row.get("nameservers")));
                r.put("transfer_lock", row.get("transfer_lock"));
                log.info("Bekleyen alan adı değişikliği yeniden değerlendirmeye alındı (liderlik devri / yarıda kalan tur): "
                        + "{} izleme={} tespit={}", m.getDomain(), m.getId(), at);
                out.add(domainItem(EscalationService.TYPE_DOMAINMON_CHANGED, m, r, false, null));
            } catch (Exception e) {
                log.warn("Bekleyen alan adı değişikliği yeniden kuyruğa alınamadı ({}): {}", row.get("id"), e.toString());
            }
        }
        return out;
    }

    private static List<String> csvList(Object v) {
        if (v == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String s : String.valueOf(v).split(",")) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    /** DNS_UNEXPECTED teyit re-check'i: canlı sonuçta hâlâ BEKLENMEYEN değer varsa "down" (alarm sürer); değer
     *  beklenene dönmüşse "up". Çözülemiyorsa "skipped" (D-b4): değer ÖLÇÜLEMEDİ — eskiden "up" sayılıp olası ele
     *  geçirme alarmı ad çözülemezken kapanıyordu; başarısızlık DNS_FAILURE'ın işi. */
    private Map<String, Object> recheckDnsUnexpected(DnsMonitor m) {
        Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
        boolean success = Boolean.TRUE.equals(r.get("success"));
        @SuppressWarnings("unchecked")
        List<String> values = (List<String>) r.getOrDefault("values", List.of());
        List<String> unexpected = success ? DnsCheckerService.unexpectedValues(m.getExpectedValue(), values) : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", !success ? "skipped" : !unexpected.isEmpty() ? "down" : "up");
        out.put("error", unexpected.isEmpty() ? null : String.join(", ", unexpected));
        return out;
    }

    /** DNS_INCONSISTENT teyit re-check'i: resolver'lar arası hâlâ tutarsızsa "down" (alarm sürer);
     *  aynılaştıysa "up" (alarm kapanır — propagation gecikmesi geçti). */
    private Map<String, Object> recheckDnsPropagation(DnsMonitor m, List<String> resolvers) {
        Map<String, Object> prop = dnsCheckerService.checkPropagation(m.getDomain(), m.getRecordType(), resolvers);
        boolean inconsistent = Boolean.TRUE.equals(prop.get("inconsistent"));
        @SuppressWarnings("unchecked")
        Map<String, String> perResolver = (Map<String, String>) prop.getOrDefault("per_resolver", Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", inconsistent ? "down" : "up");
        out.put("error", inconsistent ? perResolver.toString() : null);
        return out;
    }

    private static String resolveHostname() {
        return resolveHostname(() -> {
            try { return InetAddress.getLocalHost().getHostName(); }
            catch (Exception e) { return null; }
        }, System::getenv, () -> UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    }

    /**
     * Örnek kimliğinin host kısmı (2026-10-21, çok pod R1-A, MP-21). Eskiden ad çözülemezse SABİT "node" dönüyordu: birden
     * çok pod'da çözüm düşerse hepsi "node-…" olur, açılış temizliği ({@code clearStaleLocksForThisHost},
     * {@code clearStaleSweepLeaderOfThisHost} — "aynı host'un önceki örneği" varsayımı) CANLI pod'ların kilitlerini ve tarama
     * liderliği kirasını silerdi (iki lider). Sıra: makine adı → {@code HOSTNAME} → {@code POD_NAME} ortam değişkeni (Kubernetes
     * pod adı) → rastgele kimlik (hiçbir başka pod'la eşleşmez; önceki örneğin kilidi yalnız TTL ile düşer).
     */
    static String resolveHostname(java.util.function.Supplier<String> localHost,
                                  java.util.function.Function<String, String> env,
                                  java.util.function.Supplier<String> random) {
        String h = clean(localHost.get());
        if (h == null) h = clean(env.apply("HOSTNAME"));
        if (h == null) h = clean(env.apply("POD_NAME"));
        if (h == null) h = "host-" + random.get();
        return h;
    }

    /** Boş / anlamsız (localhost) adı eler, LIKE kalıbında anlamı olan karakterleri ({@code % _}) kaldırır. */
    private static String clean(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace("%", "").replace("_", "-");
        if (s.isEmpty() || "localhost".equalsIgnoreCase(s) || "node".equalsIgnoreCase(s)) return null;
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    // ── Network outage state — getters used by ExtendedHealthService ──────────
    // Hepsi veritabanından (CertNetworkOutageService, pod başına ≤ 10 sn ezber) — bütün pod'lar aynı cevabı verir (MP-01).

    public boolean isNetworkOutageActive() { return networkOutage().snapshot().active(); }
    public String  getNetworkOutageDetectedAt() { return networkOutage().snapshot().detectedAt(); }
    public String  getNetworkOutageResolvedAt() { return networkOutage().snapshot().resolvedAt(); }
    public double  getNetworkLastErrorRate() { return networkOutage().snapshot().lastErrorRate(); }
    public int     getNetworkLastNetworkErrors() { return networkOutage().snapshot().lastNetworkErrors(); }
    public int     getNetworkLastTotal() { return networkOutage().snapshot().lastTotal(); }
    public double  getErrorRateThreshold() { return appSettings.getDouble("site.monitor.network.error-rate-threshold", networkErrorRateThreshold); }
    public int     getMinNetworkErrors() { return appSettings.getInt("site.monitor.network.min-errors", networkMinErrors); }
    public boolean isPendingAdminAlertEmail() { return networkOutage().snapshot().pendingAlertEmail(); }
    public boolean isPendingAdminResolvedEmail() { return networkOutage().snapshot().pendingResolvedEmail(); }

    /** Tek okumalık durum (Sistem Sağlığı ağ kartı alanları aynı andan gelsin). */
    public com.sitemonitor.service.outage.CertNetworkOutageService.Snapshot networkOutageSnapshot() {
        return networkOutage().snapshot();
    }

    /**
     * Açılışta çağrılır (2026-10-21'den beri yalnız günlük): durum artık veritabanında — bellek "geri yüklenmez", ilk okuma
     * açık kaydı zaten görür. Önceki yeniden başlatmadan açık kalan kesinti varsa bilgi satırı yazılır.
     */
    private void restoreOutageStateFromDb() {
        try {
            com.sitemonitor.service.outage.CertNetworkOutageService.Snapshot s = networkOutage().snapshot();
            if (s.active()) log.info("Açık ağ kesintisi kaydı var (detected_at={}) — durum veritabanından okunuyor", s.detectedAt());
        } catch (Exception e) {
            log.warn("Failed to read outage state from DB: {}", e.getMessage());
        }
    }

    // ══ R3-3 B — dağıtık izleme kontrolleri (çok pod Sürüm 3-3, paket B; tasarım R3-3 §3.5 / §3.6 / §4.1 / §4.2 / §5.3) ══
    // Ana anahtar KAPALIYKEN (varsayılan) bu bölgelerin hiçbiri veritabanına gitmez, iş parçacığı / görev başlatmaz, günlük
    // satırı yazmaz (K-1): sekiz klasik tarama girişinin tek satırlık kapısı {@link #distributedMode} bir bellek okumasıyla
    // false döner; gönderim tıkı ancak anahtar ilk kez açık görüldüğünde kaydedilir ({@code DistributedChecks.whenActivated}).

    // ── R3-3 B shared — klasik gövdeyle gönderici / değerlendiricinin ORTAK kapıları ─────────────────────────────────────

    /**
     * Envanter türevi Port / DNS izlemesi bu turda ATLANIR mı: bağımsız ({@code standalone}) değil VE hedefi (host / alan adı)
     * aktif AĞ envanterinde yok. Klasik tarama, gönderici ve değerlendirici AYNI kuralı kullanır.
     */
    static boolean inventoryGated(Boolean standalone, String target, Set<String> activeDomains) {
        return !Boolean.TRUE.equals(standalone) && !activeDomains.contains(target);
    }

    /**
     * Aktif AĞ envanteri (elle yüklenen sertifika kaydı ağ hedefi değildir) — klasik Port / DNS taramasının okuması.
     * Yalnız alan adı kolonu okunur (2026-11-06, performans PF3 #2: port taraması 30 sn'de bir TÜM envanter varlıklarını
     * okuyordu); süzgeç {@link CertificateInventoryRepository#findActiveDomains} ile aynı (aktif, MANUAL değil) — İzleme
     * Panosu da aynı sorguyu kullanır, kural tek yerde.
     */
    Set<String> activeNetworkInventoryDomains() {
        return new HashSet<>(inventoryRepo.findActiveDomains());
    }

    /** Gönderici / değerlendiricinin envanter önbelleği süresi (ms) — tasarım §3.5 "30 sn önbellekli küme". */
    static final long ACTIVE_NETWORK_CACHE_MS = 30_000L;

    private record CachedDomains(long atMs, Set<String> domains) {}

    private volatile CachedDomains activeNetworkDomainsCache;

    /** {@link #activeNetworkInventoryDomains} — en çok {@link #ACTIVE_NETWORK_CACHE_MS} eski (yalnız dağıtık kipte okunur). */
    Set<String> cachedActiveNetworkDomains() {
        long now = scheduleClock.getAsLong();
        CachedDomains c = activeNetworkDomainsCache;
        if (c != null && now >= c.atMs() && now - c.atMs() < ACTIVE_NETWORK_CACHE_MS) return c.domains();
        Set<String> d = activeNetworkInventoryDomains();
        activeNetworkDomainsCache = new CachedDomains(now, d);
        return d;
    }

    /**
     * Türün izleme anahtarı (kapalı → kontrol yok, alarm yok): {@code site.monitor.<tür>.alert-enabled}, k6 için
     * {@code scripted.enabled}. Yalnız 3-3 iş türleri; nabız ({@code heartbeat}) bilerek DIŞARIDA — anahtarı MOS
     * {@code alertEnabled}'da okunur ve kapalıyken bile tarama koşar (sessiz uzlaştırma).
     */
    static String checkTypeToggleKey(String type) {
        return com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED.equals(type)
                ? "site.monitor.scripted.enabled" : "site.monitor." + type + ".alert-enabled";
    }

    private boolean checkTypeEnabled(String type) {
        return appSettings.getBoolean(checkTypeToggleKey(type), true);
    }

    // Klasik tarama tıklarının @Scheduled ifadeleri — TEK kaynak: sekiz giriş bu sabitleri kullanır, dağıtık değerlendirici
    // aynı ifadeyi çözüp MOS'a klasik tur kadansını bildirir (R3-3 B-MOS; pencere / kaydedilen tur aralığı klasikle aynı).
    static final String PORT_SWEEP_TICK = "${site.monitor.port.interval-ms:30000}";
    static final String KEYWORD_SWEEP_TICK = "${site.monitor.keyword.interval-ms:30000}";
    static final String HTTP_SWEEP_TICK = "${site.monitor.http.interval-ms:30000}";
    static final String PAGE_SWEEP_TICK = "${site.monitor.page.interval-ms:60000}";
    static final String PAGESPEED_SWEEP_TICK = "${site.monitor.pagespeed.interval-ms:60000}";
    static final String SCRIPTED_SWEEP_TICK = "${site.monitor.scripted.interval-ms:60000}";
    /** Veritabanı sorgu izlemesi tarama tıkı (sözleşme §4) — izleme vadesi kendi zamanlamasından gelir (aralık / cron). */
    static final String DBQUERY_SWEEP_TICK = "${site.monitor.dbquery.interval-ms:30000}";
    /**
     * Nabız İzleme değerlendirme tıkı (2026-11-26; açılış özelliği, katalogda yok — {@code HeartbeatSettings.PROP_INTERVAL_MS}).
     * Klasik / dağıtık tür DEĞİL: {@link #classicSweepTickExpression} bunu bilerek DÖNDÜRMEZ (nabız 3-3 iş türü değildir).
     */
    static final String HEARTBEAT_SWEEP_TICK = "${site.monitor.heartbeat.interval-ms:15000}";
    static final String PING_SWEEP_TICK = "${site.monitor.ping.interval-ms:30000}";
    static final String DNS_SWEEP_TICK = "${site.monitor.dns.interval-ms:300000}";

    /** Türün klasik {@code @Scheduled} tık ifadesi (bilinmeyen tür → null). */
    static String classicSweepTickExpression(String type) {
        if (type == null) return null;
        return switch (type) {
            case com.sitemonitor.service.checks.CheckJobTypes.PORT -> PORT_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.PING -> PING_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.HTTP -> HTTP_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.KEYWORD -> KEYWORD_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.PAGE -> PAGE_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED -> PAGESPEED_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.DNS -> DNS_SWEEP_TICK;
            case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED -> SCRIPTED_SWEEP_TICK;
            default -> null;
        };
    }

    /** Türün klasik taramasının beslediği alarm türleri (değerlendiricinin çağrı sırasıyla). */
    static List<String> classicSweepAlertTypes(String type) {
        if (type == null) return List.of();
        return switch (type) {
            case com.sitemonitor.service.checks.CheckJobTypes.PORT ->
                    List.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW);
            case com.sitemonitor.service.checks.CheckJobTypes.PING ->
                    List.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW);
            case com.sitemonitor.service.checks.CheckJobTypes.HTTP ->
                    List.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SLOW);
            case com.sitemonitor.service.checks.CheckJobTypes.KEYWORD ->
                    List.of(EscalationService.TYPE_KEYWORD, EscalationService.TYPE_KEYWORD_SLOW,
                            EscalationService.TYPE_KEYWORD_CHANGED);
            case com.sitemonitor.service.checks.CheckJobTypes.PAGE ->
                    List.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY);
            case com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED ->
                    List.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW);
            case com.sitemonitor.service.checks.CheckJobTypes.DNS ->
                    List.of(EscalationService.TYPE_DNS_FAILURE, EscalationService.TYPE_DNS_SLOW,
                            EscalationService.TYPE_DNS_UNEXPECTED, EscalationService.TYPE_DNS_INCONSISTENT);
            case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED ->
                    List.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW);
            default -> List.of();
        };
    }

    private final java.util.concurrent.ConcurrentHashMap<String, Long> classicTickMemo = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Türün klasik tıkı (ms) — {@code @Scheduled} ile AYNI ifade, AYNI çözüm: ortam yer tutucuyu çözer (yoksa ifadenin
     * varsayılanı), değer Spring'in fixedDelayString ayrıştırıcısıyla (milisaniye birimi) okunur. Çözülemezse 0 (ipucu
     * yok). Açılışta okunan değer gibi pod başına bir kez hesaplanır.
     */
    long classicSweepTickMs(String type) {
        String expr = classicSweepTickExpression(type);
        if (expr == null) return 0L;
        return classicTickMemo.computeIfAbsent(type, t -> resolveTickMs(expr));
    }

    long resolveTickMs(String expression) {
        String raw;
        try {
            raw = environment != null ? environment.resolvePlaceholders(expression) : null;
        } catch (RuntimeException e) {
            raw = null;
        }
        if (raw == null || raw.contains("${")) raw = placeholderDefault(expression);
        if (raw == null || raw.isBlank()) return 0L;
        try {
            java.time.Duration d = org.springframework.format.datetime.standard.DurationFormatterUtils.detectAndParse(
                    raw.trim(), org.springframework.format.annotation.DurationFormat.Unit.MILLIS);
            return d == null ? 0L : Math.max(0L, d.toMillis());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** Yer tutucunun varsayılanı: anahtar:varsayılan biçiminde iki nokta ile kapanış arası (yoksa null). */
    static String placeholderDefault(String expression) {
        if (expression == null) return null;
        int start = expression.indexOf("${");
        int colon = start < 0 ? -1 : expression.indexOf(':', start);
        int end = expression.lastIndexOf('}');
        return start >= 0 && colon > start && end > colon ? expression.substring(colon + 1, end) : null;
    }

    /** Dağıtık değerlendirmede türün her alarm türü için MOS'a klasik tur kadansını bildirir (çağrıdan hemen önce). */
    private void noteClassicCadence(String type) {
        long tick = classicSweepTickMs(type);
        if (tick <= 0) return;
        for (String alertType : classicSweepAlertTypes(type)) monitoringOutageService.noteRoundCadence(alertType, tick);
    }
    // ── /R3-3 B shared ───────────────────────────────────────────────────────────────────────────────────────────────

    // ── R3-3 dispatch (paket B; tasarım §3.6 / §5.3) ─────────────────────────────────────────────────────────────────

    /** Gönderim tıkının küme kilidi (her pod aynı adı kullanır; ad kalıcı). */
    static final String CHECK_DISPATCH_LOCK = "check-dispatch";
    /** Son canlı işçi sighting'inden sonra dağıtık kipte kalınan süre (ms; tasarım §5.3 histerezis). */
    static final long DISTRIBUTED_MODE_HOLD_MS = 60_000L;
    /** Biçme turunun en çok sildiği iş. */
    static final int CHECK_REAP_LIMIT = 200;
    /** Gönderim / biçme WARN'larının en sık aralığı (ms). */
    static final long CHECK_WARN_INTERVAL_MS = 60_000L;

    /** Ana anahtar + tür listesi (bellek okumaları) — alan enjeksiyonu (kurucu değişmez); null = klasik (bugün). */
    private volatile com.sitemonitor.service.checks.DistributedChecks distributedChecks;
    /** İş kuyruğu (paket A) — tembel çözülür (bağımlılık döngüsü kurmaz); yoksa gönderim yok. */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.checks.CheckJobStore> checkJobStoreProvider;
    /** Canlı işçi kaydı (paket A) — tembel çözülür; yoksa (ya da okunamazsa) her tür KLASİK. */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.checks.CheckWorkerRegistry> checkWorkerRegistryProvider;
    /** {@code @Scheduled} havuzunun zamanlayıcısı — gönderim tıkı ona kaydedilir (yoksa kendi cin iş parçacığı). */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<org.springframework.scheduling.TaskScheduler> taskSchedulerProvider;

    private volatile java.util.concurrent.ScheduledFuture<?> checkDispatchTask;

    /** Tür başına kip durumu (histerezis); tür hiç dağıtık olmadıysa kayıt YOK (anahtar kapalı = boş harita). */
    private final java.util.concurrent.ConcurrentHashMap<String, CheckModeState> checkModes = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CheckModeState {
        boolean distributed;
        long lastSightingMs;
    }

    private final AtomicLong checkJobsDispatched = new AtomicLong();
    private final AtomicLong checkDispatchFailures = new AtomicLong();
    private final AtomicLong checkJobsLost = new AtomicLong();
    private final AtomicLong checkDispatchWarnAt = new AtomicLong();
    private final AtomicLong checkReapWarnAt = new AtomicLong();

    // ── R3-3 FX dispatch-health (inceleme 2026-10-29, FX-EVAL DA-M1 / DH-M2 / QW-L7) ──
    /** Bir türün ART ARDA bu kadar gönderim turu düşerse tür {@link #DISTRIBUTED_MODE_HOLD_MS} boyunca klasik. */
    static final int CHECK_DISPATCH_FAILURES_TO_HOLD = 2;
    /** Hiçbir tür dağıtık değilken ve son biçme boş döndüyse biçme en az bu aralıkla (ms) koşar (QW-L7). */
    static final long CHECK_REAP_MIN_EVERY_MS = 60_000L;
    /** Gönderilemeyen (vadesi {@code checkDue} ile harcanmış) izlemelerin en uzun bekletilmesi (ms) — sonra düşer. */
    static final long CHECK_RETAIN_MAX_MS = 600_000L;
    /** Tür başına bekletilen izleme sayısının üst sınırı. */
    static final int CHECK_RETAIN_MAX_IDS = 50_000;

    /** Tür başına gönderim sağlığı — tür hiç düşmediyse kayıt YOK (anahtar kapalı = boş harita). */
    private final java.util.concurrent.ConcurrentHashMap<String, DispatchHealth> dispatchHealth = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class DispatchHealth {
        int consecutiveFailures;
        long holdUntilMs = Long.MIN_VALUE;
    }

    /**
     * Gönderilemeyen dönemler (DA-M1): {@code checkDue} vadeyi ilerletti ama {@code dispatch} düştü → kimlik (tür → izleme →
     * bekletme anı) burada kalır; sonraki gönderim (ya da tür klasiğe döndüyse klasik gövde, {@link #classicCheckDue}) dönemi
     * yeniden sunar — dönem kaybolmaz ({@code ON CONFLICT DO NOTHING} tekrar sunmayı güvenli kılar). Anahtar kapalıyken boş —
     * TEK istisna (k6r B3, 2026-10-31): klasik senaryo gövdesi yürütülemeyen (SKIPPED / sonuç gelmedi) koşumun dönemini de buraya
     * koyar ({@code retainScriptedPeriod}); bir sonraki tık yeniden sunar.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<Long, Long>> retainedDue =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong checkDispatchHolds = new AtomicLong();
    /** Son biçmenin anı (zamanlayıcı saati; {@code Long.MIN_VALUE} = hiç) ve boş dönüp dönmediği (QW-L7). */
    private volatile long lastCheckReapAtMs = Long.MIN_VALUE;
    private volatile boolean lastCheckReapEmpty;
    private final AtomicBoolean noDrainerWarned = new AtomicBoolean();
    // ── /R3-3 FX dispatch-health ──

    /**
     * Ana anahtarı bağlar ve gönderim tıkının TEMBEL başlatıcısını kaydeder (yalnız bellek): tık ancak anahtar açılıştan sonra
     * ilk kez açık görüldüğünde kurulur — anahtar kapalıyken hiç görev yok (K-1).
     */
    @Autowired(required = false)
    public void setDistributedChecks(com.sitemonitor.service.checks.DistributedChecks checks) {
        this.distributedChecks = checks;
        if (checks != null) checks.whenActivated(CHECK_DISPATCH_LOCK, this::startCheckDispatchTick);
    }

    /** Testler / elle kurulum: kuyruk ve işçi kaydı (null = yok). */
    void setCheckJobInfrastructure(com.sitemonitor.service.checks.CheckJobStore store,
                                   com.sitemonitor.service.checks.CheckWorkerRegistry registry) {
        this.checkJobStoreProvider = fixedProvider(store);
        this.checkWorkerRegistryProvider = fixedProvider(registry);
    }

    private static <T> org.springframework.beans.factory.ObjectProvider<T> fixedProvider(T value) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public T getObject() {
                if (value == null) throw new org.springframework.beans.factory.NoSuchBeanDefinitionException("r33");
                return value;
            }

            @Override
            public T getObject(Object... args) {
                return getObject();
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }
        };
    }

    private com.sitemonitor.service.checks.CheckJobStore checkJobStore() {
        var p = checkJobStoreProvider;
        try {
            return p == null ? null : p.getIfAvailable();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private com.sitemonitor.service.checks.CheckWorkerRegistry checkWorkerRegistry() {
        var p = checkWorkerRegistryProvider;
        try {
            return p == null ? null : p.getIfAvailable();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Gönderim tıkını bir kez kurar ({@code DistributedChecks} başlatıcısı; olay iş parçacığında, beklemesiz). */
    synchronized void startCheckDispatchTick() {
        if (checkDispatchTask != null || shutdownStarted) return;
        com.sitemonitor.service.checks.DistributedChecks dc = distributedChecks;
        if (dc == null) return;
        long delay = dc.tuning().dispatchMs();
        org.springframework.scheduling.TaskScheduler ts = null;
        try {
            ts = taskSchedulerProvider == null ? null : taskSchedulerProvider.getIfUnique();
        } catch (RuntimeException e) {
            ts = null;
        }
        if (ts != null) {
            checkDispatchTask = ts.scheduleWithFixedDelay(this::dispatchCheckJobsSafely,
                    Instant.now().plusMillis(delay), java.time.Duration.ofMillis(delay));
        } else {
            // Yalnız zamanlayıcı bean'i olmayan (elle kurulan) düzende: görev iptal edilince iş parçacığı 1 sn içinde söner
            java.util.concurrent.ScheduledThreadPoolExecutor ex = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, CHECK_DISPATCH_LOCK);
                t.setDaemon(true);
                return t;
            });
            ex.setRemoveOnCancelPolicy(true);
            ex.setKeepAliveTime(1, java.util.concurrent.TimeUnit.SECONDS);
            ex.allowCoreThreadTimeOut(true);
            checkDispatchTask = ex.scheduleWithFixedDelay(this::dispatchCheckJobsSafely, delay, delay,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        log.info("Dağıtık kontrol gönderimi kuruldu (her {} ms; yalnız tarama lideri gönderir)", delay);
    }

    private void dispatchCheckJobsSafely() {
        try {
            dispatchCheckJobs();
        } catch (Throwable t) {
            log.warn("Dağıtık kontrol gönderim turu başarısız: {}", t.getClass().getSimpleName());
        }
    }

    /**
     * Gönderim tıkı (tasarım §3.6): anahtar kapalı / kapanış → hemen döner (bellek); yalnız tarama lideri, {@code check-dispatch}
     * kilidi altında, DAĞITIK kipteki her tür için klasik kapılar + {@code checkDue} (küme vade CAS'ı) → tek {@code dispatch}.
     * Sonra biçme (iki kez sahiplenilip tamamlanmamış işler düşer).
     */
    public void dispatchCheckJobs() {
        com.sitemonitor.service.checks.DistributedChecks dc = distributedChecks;
        if (dc == null || stopping()) return;
        if (!dc.anyDistributed()) {
            // R3-3 FX (DH-M1 a): tık yalnız anahtar bir kez açık görüldükten sonra kurulur — kapalı görüş belleğe yazılır,
            // yeniden açılınca önceki dönemin bekleyen sonuçlarına taban konur. Anahtar açılıştan beri kapalıyken bu tık yok (K-1).
            com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
            if (d != null) d.noteSwitch(false);
            return;
        }
        com.sitemonitor.service.checks.CheckJobStore store = checkJobStore();
        if (store == null) return;
        if (!sweepLeaderHint() || !isSweepLeader()) return;   // ipucu (bellek) önce — kapanan / kirayı bırakan pod göndermez
        // R3-3 FX (DH-M1 a): taban HER göndermeden önce — yeni her işin oluşturma anı tabanın üstünde.
        com.sitemonitor.service.checks.CheckResultDrainer drainer = checkResultDrainer;
        if (drainer != null) drainer.applyFloorIfPending();
        // R3-3 FX (QW-L7): kip kilitten ÖNCE — hiçbir tür dağıtık değil ve son biçme boşsa kilit + biçme her 5 sn'de
        // koşmasın; anahtar açıkken biçme yine en az CHECK_REAP_MIN_EVERY_MS'de bir.
        List<String> modes = new ArrayList<>();
        for (String type : com.sitemonitor.service.checks.CheckJobTypes.ALL) {
            if (stopping()) return;
            if (distributedMode(type)) modes.add(type);
        }
        long nowMs = scheduleClock.getAsLong();
        boolean reapDue = !lastCheckReapEmpty || lastCheckReapAtMs == Long.MIN_VALUE || nowMs < lastCheckReapAtMs
                || nowMs - lastCheckReapAtMs >= CHECK_REAP_MIN_EVERY_MS;
        if (modes.isEmpty() && !reapDue) return;
        if (!tryAcquireSchedulerLock(CHECK_DISPATCH_LOCK, sweepLockTtlMinutes)) {
            logSkip("Kontrol gönderimi — kilit başka instance'da, atlanıyor");
            return;
        }
        try {
            for (String type : modes) {
                if (stopping()) break;
                try {
                    dispatchCheckJobsOf(type, store);
                    noteDispatchOk(type);
                } catch (RuntimeException e) {
                    checkDispatchFailures.incrementAndGet();
                    boolean held = noteDispatchFailure(type, e);
                    if (!held && rateLimited(checkDispatchWarnAt)) {
                        log.warn("Kontrol işleri gönderilemedi ({}) — vadesi gelen izlemeler sonraki tıkta yeniden sunulur: {}",
                                type, e.getClass().getSimpleName());
                    }
                }
            }
            if (!stopping()) reapCheckJobs(store);
        } finally {
            releaseSchedulerLock(CHECK_DISPATCH_LOCK);
        }
    }

    /** Başarılı gönderim turu: tür ardışık hata sayacı sıfırlanır (kayıt yoksa dokunulmaz — bellek). */
    private void noteDispatchOk(String type) {
        DispatchHealth h = dispatchHealth.get(type);
        if (h == null) return;
        synchronized (h) {
            h.consecutiveFailures = 0;
        }
    }

    /**
     * Düşen gönderim turu (DA-M1): {@value #CHECK_DISPATCH_FAILURES_TO_HOLD} ardışık hata → tür {@link #DISTRIBUTED_MODE_HOLD_MS}
     * boyunca klasik (bir WARN); bekletilen dönemleri klasik gövde sunar. Tablo yok / okunamıyor da artık fırlar (paket A) —
     * sessiz 0 sayılmaz.
     *
     * @return tür şimdi bekletmeye geçti (WARN yazıldı)
     */
    private boolean noteDispatchFailure(String type, RuntimeException e) {
        DispatchHealth h = dispatchHealth.computeIfAbsent(type, k -> new DispatchHealth());
        synchronized (h) {
            h.consecutiveFailures++;
            if (h.consecutiveFailures < CHECK_DISPATCH_FAILURES_TO_HOLD) return false;
            h.consecutiveFailures = 0;
            h.holdUntilMs = scheduleClock.getAsLong() + DISTRIBUTED_MODE_HOLD_MS;
        }
        checkDispatchHolds.incrementAndGet();
        log.warn("Kontrol işleri art arda {} kez gönderilemedi ({}) — tür {} sn klasik taramaya döner, gönderilemeyen "
                        + "dönemleri klasik tarama koşar: {}", CHECK_DISPATCH_FAILURES_TO_HOLD, type,
                DISTRIBUTED_MODE_HOLD_MS / 1000, e.getClass().getSimpleName());
        return true;
    }

    /** Tür gönderim hatası yüzünden bekletmede mi (bellek; kayıt yoksa false). */
    private boolean dispatchHeld(String type, long nowMs) {
        if (dispatchHealth.isEmpty()) return false;
        DispatchHealth h = dispatchHealth.get(type);
        if (h == null) return false;
        synchronized (h) {
            return h.holdUntilMs != Long.MIN_VALUE && nowMs < h.holdUntilMs && nowMs >= h.holdUntilMs - DISTRIBUTED_MODE_HOLD_MS;
        }
    }

    /** Gönderilemeyen izlemeleri bekletir (vadeleri harcandı) — tür başına sınırlı. */
    private void retainDue(String type, List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        long now = scheduleClock.getAsLong();
        java.util.concurrent.ConcurrentHashMap<Long, Long> m = retainedDue.computeIfAbsent(type,
                k -> new java.util.concurrent.ConcurrentHashMap<>());
        m.values().removeIf(at -> at == null || now < at || now - at > CHECK_RETAIN_MAX_MS);   // süresi dolanlar düşer
        for (Long id : ids) {
            if (id == null) continue;
            if (m.size() >= CHECK_RETAIN_MAX_IDS && !m.containsKey(id)) break;
            m.putIfAbsent(id, now);
        }
    }

    /** Bekletilen izleme var ve süresi dolmadıysa tüketir (true). Harita boşsa tek okuma (K-1: anahtar kapalıyken hep boş). */
    private boolean consumeRetainedDue(String type, Long id) {
        if (retainedDue.isEmpty() || id == null) return false;
        java.util.concurrent.ConcurrentHashMap<Long, Long> m = retainedDue.get(type);
        if (m == null) return false;
        Long at = m.remove(id);
        if (at == null) return false;
        long now = scheduleClock.getAsLong();
        return now >= at && now - at <= CHECK_RETAIN_MAX_MS;
    }

    /**
     * Klasik gövdenin vade kapısı (R3-3 FX): bugünkü {@code checkDue} + (yalnız dağıtıktan dönüşte) gönderilemeyen dönem +
     * boşaltıcıya "klasik kontrol başladı" damgası (DH-M1 b). Anahtar kapalıyken {@code checkDue} ile birebir: harita boş,
     * boşaltıcı kurulmadı → iki bellek okuması.
     */
    private boolean classicCheckDue(String type, Long id, Integer intervalSeconds) {
        // R3-3 son inceleme F3: gönderim vadeyi max(aralık, klasik tık) ile yazar (DA-M2) — anahtar AÇIKKEN klasik gövde de
        // "aralık kısaltıldı" denetimini aynı nominalle yapar; yoksa tür klasiğe dönünce (ör. DNS 60 sn aralık, 300 sn tık)
        // gönderimin yazdığı vade "kısaltılmış" sayılır ve izleme hemen yeniden kontrol edilir. Gönderim hiç kurulmadıysa (anahtar
        // açılıştan beri kapalı) tek bellek okuması, bugünkü çağrı (K-1).
        com.sitemonitor.service.checks.DistributedChecks dcs = checkDispatchTask == null ? null : distributedChecks;
        boolean due = dcs != null && dcs.anyDistributed()
                ? checkDue(type, id, intervalSeconds, dispatchIntervalSeconds(type, intervalSeconds))
                : checkDue(type, id, intervalSeconds);
        if (!retainedDue.isEmpty() && consumeRetainedDue(type, id)) due = true;
        if (due) {
            com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
            if (d != null) d.noteClassicCheck(type, id);
        }
        return due;
    }

    /** Klasik bekletmenin (DH-M1 c) en uzun beklemesi (ms) — boşaltıcı birikimi yetişirse gövde aynı tıkta sürer. */
    static final long CLASSIC_CATCHUP_WAIT_MS = 2_000L;
    /** Test dikişi: bekleme süresi (ms). */
    long classicCatchUpWaitMs = CLASSIC_CATCHUP_WAIT_MS;

    /**
     * GAINED sonrası dağıtık sonuç birikimi henüz boşaltılmadıysa klasik gövde DÖNEM HARCAMADAN döner (DH-M1 c): önce en çok
     * {@link #CLASSIC_CATCHUP_WAIT_MS} beklenir (boşaltıcı yükleme biter bitmez {@code CATCHUP_POLL_MS}'de bir alır — çoğu
     * zaman birikim bu sürede biter, DNS'in 300 sn'lik tıkı kaçmaz), hâlâ bekletiyorsa gövde döner; sonraki tık kontrol eder.
     * Anahtar açılıştan beri kapalıyken boşaltıcı kurulmadı → tek volatile okuma, false (K-1).
     */
    private boolean classicHeldForDrain(String type) {
        com.sitemonitor.service.checks.CheckResultDrainer d = checkResultDrainer;
        if (d == null || !d.holdClassic()) return false;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, classicCatchUpWaitMs));
        while (System.nanoTime() < deadline && !stopping()) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (!d.holdClassic()) return false;
        }
        d.noteClassicHeld();
        log.debug("Klasik {} taraması bu tıkta atlandı — devirden önceki dağıtık sonuçlar önce değerlendiriliyor (dönem harcanmadı)",
                type);
        return true;
    }

    private static boolean rateLimited(AtomicLong lastAt) {
        long now = System.currentTimeMillis();
        long last = lastAt.get();
        return now - last >= CHECK_WARN_INTERVAL_MS && lastAt.compareAndSet(last, now);
    }

    /**
     * Bir türün vadesi gelen izlemelerini gönderir (klasik kapılarla AYNI: tür anahtarı, k6 yoklaması, envanter türevi
     * Port / DNS kapısı, sayfa hızı aralık kırpması; vade = klasik taramanın {@code checkDue} anahtarı ve CAS'ı).
     *
     * @return eklenen iş sayısı
     */
    int dispatchCheckJobsOf(String type, com.sitemonitor.service.checks.CheckJobStore store) {
        if (!checkTypeEnabled(type)) return 0;   // izleme duraklatıldı (klasik giriş de döner)
        if (com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED.equals(type)
                && (scriptedCheckerService == null || !scriptedCheckerService.ensureProbed())) return 0;   // klasik: k6 yoksa koşum yok
        // R3-3 FX (DA-M1): vadesi harcanmış ama gönderilemeyen kimlikler (bu tur ya da önceki düşen tur) — istisnada bekletilir,
        // sonraki tık / klasik gövde dönemi yeniden sunar (dönem kaybolmaz).
        List<Long> due = new ArrayList<>();
        try {
            collectDueCheckJobIds(type, due);
            if (due.isEmpty()) return 0;
            int n = store.dispatch(type, due, checkJobLeaseMs(type), INSTANCE_ID);
            checkJobsDispatched.addAndGet(Math.max(0, n));
            java.util.concurrent.ConcurrentHashMap<Long, Long> kept = retainedDue.get(type);
            if (kept != null) {
                for (Long id : due) kept.remove(id);
                if (kept.isEmpty()) retainedDue.remove(type, kept);
            }
            return n;
        } catch (RuntimeException e) {
            List<Long> unsent = due;
            if (e instanceof com.sitemonitor.service.checks.CheckJobStore.PartialDispatchException p && !p.committed().isEmpty()) {
                // son inceleme F1: yazılmış parçalar yeniden SUNULMAZ (bitip alınmış işler aynı dönemde ikinci kez koşardı)
                java.util.Set<Long> written = new java.util.HashSet<>(p.committed());
                unsent = new ArrayList<>(due.size());
                for (Long id : due) if (!written.contains(id)) unsent.add(id);
                java.util.concurrent.ConcurrentHashMap<Long, Long> kept = retainedDue.get(type);
                if (kept != null) {
                    for (Long id : written) kept.remove(id);
                    if (kept.isEmpty()) retainedDue.remove(type, kept);
                }
            }
            retainDue(type, unsent);
            throw e;
        }
    }

    /**
     * Gönderim kirası (ms; R3-3 FX QW-M2): sayfa / sayfa hızı için CANLI {@code max-check-seconds} ayarından
     * ({@link com.sitemonitor.service.checks.CheckJobTypes#leaseMs(String, int)}; sayfa hızı gövdesi gibi en az 10 sn), diğerleri
     * sabit kira. İşçinin zaman aşımı (kira − 10 sn) satırdaki kirayı izler.
     */
    long checkJobLeaseMs(String type) {
        if (com.sitemonitor.service.checks.CheckJobTypes.PAGE.equals(type)) {
            return com.sitemonitor.service.checks.CheckJobTypes.leaseMs(type,
                    appSettings.getInt("site.monitor.page.max-check-seconds", 120));
        }
        if (com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED.equals(type)) {
            return com.sitemonitor.service.checks.CheckJobTypes.leaseMs(type,
                    Math.max(10, appSettings.getInt("site.monitor.pagespeed.max-check-seconds", 120)));
        }
        return com.sitemonitor.service.checks.CheckJobTypes.leaseMs(type);
    }

    /**
     * Dağıtık kipin vade aralığı (sn; R3-3 FX DA-M2): {@code max(izlemenin aralığı, türün klasik tıkı)} — klasik tarama bir
     * izlemeyi tık başına en çok bir kez kontrol eder (ör. 60 sn'lik DNS izlemesi 300 sn'lik tıkta 300 sn'de bir); dağıtık kip
     * kontrol sıklığını DEĞİŞTİRMEZ. Tık {@code @Scheduled} ifadesinin aynısından çözülür ({@link #classicSweepTickMs}).
     */
    int dispatchIntervalSeconds(String type, Integer intervalSeconds) {
        int sec = intervalSeconds != null && intervalSeconds > 0 ? intervalSeconds : 60;   // checkDue'nun varsayılanı
        long tickMs = classicSweepTickMs(type);
        long tickSec = tickMs <= 0 ? 0L : (tickMs + 999L) / 1000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(sec, tickSec));
    }

    /** Hafif okuma (izdüşüm) + klasik kapılar + {@code checkDue}: bu tıkta gönderilecek izleme kimlikleri. */
    List<Long> dueCheckJobIds(String type) {
        List<Long> ids = new ArrayList<>();
        collectDueCheckJobIds(type, ids);
        return ids;
    }

    /**
     * {@link #dueCheckJobIds} gövdesi — kimlikleri {@code ids}'e EKLER (istisnada o ana dek vadesi harcananlar çağıranda kalır).
     * Envanter türevi satır varsa aktif ağ envanteri HERHANGİ bir {@code checkDue}'dan ÖNCE okunur (DA-L2: okuma düşerse hiçbir
     * vade harcanmamış olur). Bekletilen kimlik ({@link #retainDue}) kapılardan geçerse yeniden sunulur.
     */
    private void collectDueCheckJobIds(String type, List<Long> ids) {
        switch (type) {
            case com.sitemonitor.service.checks.CheckJobTypes.PORT, com.sitemonitor.service.checks.CheckJobTypes.DNS -> {
                boolean port = com.sitemonitor.service.checks.CheckJobTypes.PORT.equals(type);
                List<Object[]> rows = port ? portMonitorRepo.findCheckDispatchRows() : dnsMonitorRepo.findCheckDispatchRows();
                Set<String> active = null;
                for (Object[] row : rows) {   // DA-L2: önce oku, sonra sahiplen
                    if (rowLong(row, 0) != null && !(row.length > 2 && Boolean.TRUE.equals(row[2]))) {
                        active = cachedActiveNetworkDomains();
                        break;
                    }
                }
                for (Object[] row : rows) {
                    Long id = rowLong(row, 0);
                    if (id == null) continue;
                    Boolean standalone = row.length > 2 && row[2] instanceof Boolean b ? b : null;
                    String target = row.length > 3 && row[3] != null ? String.valueOf(row[3]) : null;
                    if (!Boolean.TRUE.equals(standalone) && inventoryGated(standalone, target, active)) continue;
                    addIfDue(type, id, dispatchIntervalSeconds(type, rowInt(row, 1)), ids);
                }
            }
            case com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED -> {
                // Sayfa Hızı 2. sürüm madde 14: zamanlamalı izleme gönderimde de plana uyar (klasik gövdeyle aynı karar)
                Set<java.time.LocalDate> holidays = null;
                for (Object[] row : pageSpeedMonitorRepo.findCheckDispatchRows()) {
                    Long id = rowLong(row, 0);
                    if (id == null) continue;
                    if (ScriptedSchedule.rowHasPlan(row)) {
                        if (holidays == null) holidays = dbQueryHolidays();
                        if (pageSpeedPlanDue(id, ScriptedSchedule.specOfRow(row), ScriptedSchedule.rowNextRunAt(row), holidays, false))
                            ids.add(id);
                    } else {
                        addIfDue(type, id, dispatchIntervalSeconds(type, pageSpeedDueInterval(rowInt(row, 1))), ids);
                    }
                }
            }
            case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED -> {
                // k6r D2: zamanlamalı senaryo gönderimde de plana uyar (klasik gövdeyle aynı karar); düz aralık bugünkü yol
                Set<java.time.LocalDate> holidays = null;
                for (Object[] row : scriptedMonitorRepo.findCheckDispatchRows()) {
                    Long id = rowLong(row, 0);
                    if (id == null) continue;
                    if (ScriptedSchedule.rowHasPlan(row)) {
                        if (holidays == null) holidays = dbQueryHolidays();
                        if (scriptedPlanDue(id, ScriptedSchedule.specOfRow(row), ScriptedSchedule.rowNextRunAt(row), holidays, false))
                            ids.add(id);
                    } else {
                        addIfDue(type, id, dispatchIntervalSeconds(type, rowInt(row, 1)), ids);
                    }
                }
            }
            default -> {
                for (Object[] row : simpleDispatchRows(type)) {
                    Long id = rowLong(row, 0);
                    if (id != null) addIfDue(type, id, dispatchIntervalSeconds(type, rowInt(row, 1)), ids);
                }
            }
        }
    }

    /** {@code checkDue} (vade bu dönem harcanır) ya da bekletilen dönem → kimlik eklenir (tek kez). */
    private void addIfDue(String type, Long id, int intervalSeconds, List<Long> ids) {
        boolean due = checkDue(type, id, intervalSeconds);
        if (!retainedDue.isEmpty() && consumeRetainedDue(type, id)) due = true;
        if (due) ids.add(id);
    }

    private List<Object[]> simpleDispatchRows(String type) {
        return switch (type) {
            case com.sitemonitor.service.checks.CheckJobTypes.PING -> pingMonitorRepo.findCheckDispatchRows();
            case com.sitemonitor.service.checks.CheckJobTypes.HTTP -> httpMonitorRepo.findCheckDispatchRows();
            case com.sitemonitor.service.checks.CheckJobTypes.KEYWORD -> keywordMonitorRepo.findCheckDispatchRows();
            case com.sitemonitor.service.checks.CheckJobTypes.PAGE -> pageMonitorRepo.findCheckDispatchRows();
            case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED -> scriptedMonitorRepo.findCheckDispatchRows();
            default -> List.of();
        };
    }

    private static Long rowLong(Object[] row, int i) {
        return row != null && row.length > i && row[i] instanceof Number n ? n.longValue() : null;
    }

    private static Integer rowInt(Object[] row, int i) {
        return row != null && row.length > i && row[i] instanceof Number n ? n.intValue() : null;
    }

    /** Biçme: kirası dolmuş ve iki kez sahiplenilmiş işler silinir; dakikada en çok bir WARN (tasarım §3.2 "Reaper"). */
    private void reapCheckJobs(com.sitemonitor.service.checks.CheckJobStore store) {
        List<com.sitemonitor.service.checks.CheckJobRow> reaped;
        try {
            reaped = store.reap(CHECK_REAP_LIMIT);
        } catch (RuntimeException e) {
            lastCheckReapEmpty = false;   // R3-3 FX (QW-L7): başarısız biçme "boş" sayılmaz — sonraki tıkta yeniden
            log.debug("Kontrol işi biçmesi başarısız (sonraki tıkta yeniden): {}", e.toString());
            return;
        }
        lastCheckReapAtMs = scheduleClock.getAsLong();
        lastCheckReapEmpty = reaped == null || reaped.isEmpty();
        if (reaped == null || reaped.isEmpty()) return;
        checkJobsLost.addAndGet(reaped.size());
        if (rateLimited(checkReapWarnAt)) {
            com.sitemonitor.service.checks.CheckJobRow f = reaped.get(0);
            log.warn("Kontrol işi {} kez sahiplenildi, tamamlanmadı — düşürüldü ({}, {}){}", f.attempts(), f.type(),
                    f.monitorId(), reaped.size() > 1 ? " — bu turda toplam " + reaped.size() + " iş" : "");
        }
    }

    /**
     * Türün bu pod'daki kipi (tasarım §5.3): ayar açık ∧ tür listede ∧ bu pod tarama lideri ∧ BAŞKA en az bir canlı işçi bu
     * türü sahiplenebiliyor. Histerezis: ilk sighting'de dağıtığa geçer, {@link #DISTRIBUTED_MODE_HOLD_MS} boyunca sighting
     * olmazsa klasiğe döner; işçi kaydı okunamazsa ({@code UNKNOWN}) HEMEN klasik. Geçişler bir kez INFO yazılır.
     *
     * <p><b>K-1:</b> ayar kapalıyken (ya da bean yokken) yalnız bellek okur ve — tür hiç dağıtık olmadıysa — durum kaydı
     * bile oluşturmaz; liderlik ve işçi kaydı hiç sorulmaz. Bu pod gönderemiyorsa (kuyruk yok / gönderim tıkı kurulmadı) da
     * klasik — klasik giriş kontrolü ancak birisi gönderecekse bırakır.
     */
    boolean distributedMode(String type) {
        com.sitemonitor.service.checks.DistributedChecks dc = distributedChecks;
        if (dc == null || !dc.distributedType(type)) return toClassicMode(type);
        // İpucu (bellek) ÖNCE: kapanış başladı / kira bırakıldı → asla dağıtık (gönderim yok); sonra doğrulanmış liderlik.
        if (!sweepLeaderHint() || !isSweepLeader()) return toClassicMode(type);
        // Bu pod GÖNDEREMİYORSA (kuyruk bean'i yok, gönderim tıkı kurulamadı) asla dağıtık: aksi hâlde klasik giriş kontrolü
        // bırakır ve kimse göndermez — izleme sessizce dururdu.
        if (checkDispatchTask == null || checkJobStore() == null) return toClassicMode(type);
        // ── R3-3 FX pipeline (inceleme 2026-10-29, DA-M1 / DH-M2): boru hattının İKİ ucu da sağlıklı olmalı ──
        // (1) gönderim: art arda düşen turlar → tür DISTRIBUTED_MODE_HOLD_MS klasik (tablo yok / okunamıyor dahil);
        // (2) boşaltma: bu pod sonuçları alıp değerlendirebiliyor (kuruldu, GAINED görüldü, işbirlikçiler var, alma sağlıklı).
        // Aksi hâlde tür sessizce hiç kontrol edilmez / değerlendirilmezdi ve DONE satırları yığılırdı.
        if (dispatchHeld(type, scheduleClock.getAsLong())) return toClassicMode(type, "gönderim düşüyor");
        com.sitemonitor.service.checks.CheckResultDrainer drainer = checkResultDrainer;
        if (drainer == null) {
            if (noDrainerWarned.compareAndSet(false, true)) {
                log.warn("Dağıtık kontroller açık ama bu pod'da sonuç boşaltıcısı yok — türler klasik taramada kalır");
            }
            return toClassicMode(type, "sonuç boşaltıcısı yok");
        }
        if (!drainer.canDrain()) return toClassicMode(type, "sonuçlar boşaltılamıyor");
        // ── /R3-3 FX pipeline ──
        com.sitemonitor.service.checks.CheckWorkerRegistry registry = checkWorkerRegistry();
        int live;
        try {
            live = registry == null ? com.sitemonitor.service.checks.CheckWorkerRegistry.UNKNOWN : registry.liveOtherWorkers(type);
        } catch (RuntimeException e) {
            live = com.sitemonitor.service.checks.CheckWorkerRegistry.UNKNOWN;
        }
        long now = scheduleClock.getAsLong();
        if (live < 1 && checkModes.get(type) == null) return false;   // hiç dağıtık olmadı, işçi de yok: durum kaydı açma
        CheckModeState s = checkModes.computeIfAbsent(type, k -> new CheckModeState());
        synchronized (s) {
            if (live >= 1) {
                s.lastSightingMs = now;
                if (!s.distributed) {
                    s.distributed = true;
                    log.info("Dağıtık kontroller: {} artık dağıtık (canlı işçi: {})", type, live);
                }
                return true;
            }
            if (s.distributed && live != com.sitemonitor.service.checks.CheckWorkerRegistry.UNKNOWN
                    && now >= s.lastSightingMs && now - s.lastSightingMs < DISTRIBUTED_MODE_HOLD_MS) {
                return true;   // histerezis: kısa süreli işçi yokluğu kipi oynatmaz
            }
            if (s.distributed) {
                s.distributed = false;
                log.info("Dağıtık kontroller: {} artık klasik (canlı işçi: {})", type,
                        live == com.sitemonitor.service.checks.CheckWorkerRegistry.UNKNOWN ? "bilinmiyor" : String.valueOf(live));
            }
            return false;
        }
    }

    /** Klasik kip kararı: tür daha önce dağıtıksa geçişi bir kez yazar; hiç dağıtık olmadıysa yalnız bir harita okuması. */
    private boolean toClassicMode(String type) {
        return toClassicMode(type, "ayar kapalı ya da bu pod lider değil");
    }

    /** {@link #toClassicMode(String)} — geçiş satırı verilen nedeni yazar (R3-3 FX: boru hattı nedenleri). */
    private boolean toClassicMode(String type, String reason) {
        CheckModeState s = checkModes.get(type);
        if (s == null) return false;
        synchronized (s) {
            if (s.distributed) {
                s.distributed = false;
                log.info("Dağıtık kontroller: {} artık klasik ({})", type, reason);
            }
        }
        return false;
    }

    /**
     * Dağıtık kontrollerin bu pod'daki görünümü (Sistem Sağlığı, paket D; yalnız bellek): tür → {@code distributed} /
     * {@code classic} (son karar; histerezis dahil) ve sayaçlar (açılıştan beri).
     */
    public Map<String, Object> distributedCheckStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> modes = new LinkedHashMap<>();
        for (String type : com.sitemonitor.service.checks.CheckJobTypes.ALL) {
            CheckModeState s = checkModes.get(type);
            boolean d;
            if (s == null) d = false;
            else synchronized (s) { d = s.distributed; }
            modes.put(type, d ? "distributed" : "classic");
        }
        out.put("mode", modes);
        out.put("dispatch_active", checkDispatchTask != null);
        out.put("dispatched", checkJobsDispatched.get());
        out.put("dispatch_failures", checkDispatchFailures.get());
        out.put("lost", checkJobsLost.get());
        out.put("applied", checkResultsApplied.get());
        out.put("dropped_inactive", checkResultsDroppedInactive.get());
        out.put("dropped_target", checkResultsDroppedTarget.get());
        out.put("dropped_toggle", checkResultsDroppedToggle.get());
        out.put("dropped_inventory", checkResultsDroppedInventory.get());
        out.put("no_result", checkResultsNoResult.get());
        // R3-3 FX (inceleme 2026-10-29) — eklemeli alanlar
        long now = scheduleClock.getAsLong();
        List<String> held = new ArrayList<>();
        for (String type : com.sitemonitor.service.checks.CheckJobTypes.ALL) if (dispatchHeld(type, now)) held.add(type);
        out.put("dispatch_held", held);
        out.put("dispatch_holds", checkDispatchHolds.get());
        long retained = 0;
        for (var m : retainedDue.values()) retained += m.size();
        out.put("retained", retained);
        return out;
    }
    // ── /R3-3 dispatch ───────────────────────────────────────────────────────────────────────────────────────────────

    // ── R3-3 jobs (paket B; tasarım §4.1 / §3.5) — işçi pod'da koşan iş gövdeleri ─────────────────────────────────────

    /**
     * Bir kontrol işinin gövdesi ({@code CheckJobRunner} — işçi bir {@code ObjectProvider} üzerinden çağırır): izlemeyi YENİDEN
     * okur (yalnız aktif) ve klasik taramanın tedarikçi gövdesini AYNEN koşar — kontrol + geçmiş satırı + etkinlik, ŞEKİLLİ
     * çıktı + hedef parmak izi. Tür anahtarı kapalı / izleme yok / pasif → {@code inactive} (kontrol YAPILMAZ). İstisna →
     * {@code failed} (yalnız sınıf adı). {@code MonitoringOutageService}'i ÇAĞIRMAZ (K-2).
     */
    public Map<String, Object> runCheckJob(String type, long monitorId) {
        try {
            if (!com.sitemonitor.service.checks.CheckJobTypes.isKnown(type)) {
                return com.sitemonitor.service.checks.CheckJobRunner.failed(new IllegalArgumentException());
            }
            if (!checkTypeEnabled(type)) return com.sitemonitor.service.checks.CheckJobRunner.inactive();
            Map<String, Object> out = switch (type) {
                case com.sitemonitor.service.checks.CheckJobTypes.PORT -> portMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckPort(m), portCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.PING -> pingMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckPing(m), pingCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.HTTP -> httpMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckHttp(m), httpCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.KEYWORD -> keywordMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckKeyword(m, true), keywordCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.PAGE -> pageMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckPage(m, false, "SINGLE_PAGE"), pageCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED -> pageSpeedMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(recheckPageSpeed(m, false), pageSpeedCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.DNS -> dnsMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> withCheckTarget(runDnsJob(m, dnsSweepSettings().resolvers()), dnsCheckTarget(m))).orElse(null);
                case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED -> scriptedMonitorRepo.findById(monitorId)
                        .filter(m -> Boolean.TRUE.equals(m.getActive()))
                        .map(m -> {
                            ScriptedCheckerService.ScriptedResult run = scriptedCheckerService.run(m);
                            // R3-3 FX (DA-L3): işçi zaman aşımında kesti → geç koşum scripted_checks'e / anormallik
                            // korumasının sayacına yazılmaz (satır zaten worker_timeout ile tamamlandı)
                            if (checkJobAbandoned()) {
                                return com.sitemonitor.service.checks.CheckJobRunner.failed(new InterruptedException());
                            }
                            return withCheckTarget(persistScripted(m, run, false), scriptedCheckTarget(m));
                        }).orElse(null);
                default -> null;
            };
            return out != null ? out : com.sitemonitor.service.checks.CheckJobRunner.inactive();
        } catch (Exception e) {
            log.warn("Dağıtık kontrol işi koşamadı ({} #{}): {}", type, monitorId, e.getClass().getSimpleName());
            return com.sitemonitor.service.checks.CheckJobRunner.failed(e);
        }
    }

    /**
     * R3-3 FX (DA-L3 + FX-QUEUE sözleşmesi): işçi bu işi bıraktı mı — zaman aşımında gövde KESİLİR; kesme bayrağı gövdedeki bir
     * {@code catch} tarafından temizlenmiş olsa da {@link com.sitemonitor.service.checks.CheckWorker#currentJobAbandoned()}
     * doğru yanıtlar. İşçi dışında (klasik tarama, elle kontrol) her zaman false — yalnız iş yolu çağırır.
     */
    static boolean checkJobAbandoned() {
        return Thread.currentThread().isInterrupted() || com.sitemonitor.service.checks.CheckWorker.currentJobAbandoned();
    }

    /**
     * Klasikle ORTAK kontrol gövdeleri ({@code recheckPort|Keyword|Http|Ping|Page|PageSpeed}) için bırakılma: yalnız işçi yuvasında
     * koşan bir işte ({@link com.sitemonitor.service.checks.CheckWorker#inCheckJob()}) — klasik tarama, teyit / kurtarma zinciri
     * ve elle kontrol iş parçacıklarında (kesme bayrağı kapanışta kalmış olsa da) davranış 20.169.0 ile aynı.
     */
    static boolean workerJobAbandoned() {
        return com.sitemonitor.service.checks.CheckWorker.inCheckJob() && checkJobAbandoned();
    }

    /**
     * Bırakılmış işin dönüşü (R3-3 son inceleme F4): işçi zaman aşımında satırı {@code worker_timeout} ile tamamladı ve gövdeyi
     * kesti — kesmenin ürettiği "başarısız" ölçüm geçmişe (kart SLA'sı, mini grafik) yazılmaz; dönüş zaten atılır.
     */
    private static Map<String, Object> abandonedCheckJob() {
        return com.sitemonitor.service.checks.CheckJobRunner.failed(new InterruptedException());
    }

    private static Map<String, Object> withCheckTarget(Map<String, Object> result, String target) {
        Map<String, Object> out = result == null ? new LinkedHashMap<>() : new LinkedHashMap<>(result);
        out.put(com.sitemonitor.service.checks.CheckJobRunner.KEY_TARGET, target);
        return out;
    }

    // Hedef parmak izleri (tasarım §3.5) — değerlendirici güncel varlığınkiyle karşılaştırır; uyuşmazsa sonuç düşer.
    static String portCheckTarget(PortMonitor m) { return m.getHost() + "|" + m.getPort() + "|" + m.getProtocol(); }
    /**
     * HTTP işinin hedef parmak izi: adres + yöntem (+ API kuralları tanımlıysa {@code |r:<16 onaltılı>}, İ3 bağımsız inceleme
     * #12 — keyword H4#7 deseni): eski kurallarla ölçülmüş bir işin sonucu yeni tanıma uygulanmaz ({@code dropped_target}).
     * Kuralsız izlemenin parmak izi DEĞİŞMEZ (eski sürümlerle aynı).
     */
    static String httpCheckTarget(HttpMonitor m) {
        String base = m.getUrl() + "|" + m.getMethod();
        String rules = httpRulesFingerprint(m);
        return rules == null ? base : base + "|r:" + rules;
    }

    /** API doğrulama tanımının (kural listesi + birleşim + eski tek JSON alanı) özeti; hiçbiri yoksa {@code null}. */
    static String httpRulesFingerprint(HttpMonitor m) {
        boolean hasRules = m.getRulesJson() != null && !m.getRulesJson().isBlank();
        boolean hasJson = m.getJsonPath() != null && !m.getJsonPath().isBlank();
        if (!hasRules && !hasJson) return null;
        String spec = (hasRules ? "R:" + m.getRulesJson() + "|" + com.sitemonitor.service.http.HttpApiRules.effectiveLogic(m.getRuleLogic()) : "")
                + (hasJson ? "|J:" + m.getJsonPath() + "|" + m.getJsonExpected() : "");
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(spec.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(spec.hashCode());
        }
    }
    static String keywordCheckTarget(KeywordMonitor m) { return m.getUrl() + "|" + m.getKeyword(); }
    static String pingCheckTarget(PingMonitor m) { return m.getHost() + "|" + m.getIpVersion(); }
    static String dnsCheckTarget(DnsMonitor m) { return m.getDomain() + "|" + m.getRecordType(); }
    static String pageCheckTarget(com.sitemonitor.model.PageMonitor m) { return String.valueOf(m.getUrl()); }
    /**
     * Sayfa hızı işinin hedef parmak izi: adres (+ genişletilmiş ölçüm açıksa {@code |ext}, 2026-11-15) — eski ayarla ölçülmüş
     * sonuç ({@code dropped_target}) uygulanmaz. Klasik kipte değer birebir eskisi (sürümler arası iş uyumu).
     */
    static String pageSpeedCheckTarget(com.sitemonitor.model.PageSpeedMonitor m) {
        return String.valueOf(m.getUrl()) + (PageSpeedCheckerService.extendedOf(m) ? "|ext" : "");
    }
    static String scriptedCheckTarget(com.sitemonitor.model.ScriptedMonitor m) { return m.getName() + "|" + m.getScriptVersion(); }

    /** DNS iş sonucunun anahtarları (değerlendirici {@link #addDnsResultItems} okur). */
    static final String DNS_JOB_MAIN = "main";
    static final String DNS_JOB_MAIN_FAILED = "main_failed";
    static final String DNS_JOB_PROP = "prop";
    static final String DNS_JOB_PROP_FAILED = "prop_failed";

    /**
     * DNS işi (klasik 1. aşama sorguları + 2. aşamanın kalıcılaştırma bölümü, ayrıştırılmış {@link #persistDnsRecord}):
     * {@code {main: <ham sorgu>, prev_value, value, changed, rotated, checked_at, prop?: <yayılım>}}. Ana sorgu ya da kayıt
     * düşerse {@code main_failed} (sınıf adı; klasik: o izleme ana kalem üretmez), yayılım düşerse {@code prop_failed}.
     */
    Map<String, Object> runDnsJob(DnsMonitor m, List<String> dnsResolvers) {
        Map<String, Object> out = new LinkedHashMap<>();
        String now = ISO.format(Instant.now());
        try {
            Map<String, Object> r = dnsCheckerService.check(m.getDomain(), m.getRecordType());
            // R3-3 FX (DA-L3): işçi zaman aşımında gövdeyi KESER (satır worker_timeout ile tamamlandı, sonraki dönem işi başka
            // işçide koşabilir) — geç dönen sorgu dns_records'a (PENDING değişiklik dahil) yazmaz; kesme bayrağı korunur.
            if (checkJobAbandoned()) {
                out.put(DNS_JOB_MAIN_FAILED, InterruptedException.class.getSimpleName());
                return out;
            }
            DnsPersisted p = persistDnsRecord(m, r, now);
            out.put(DNS_JOB_MAIN, r);
            out.put("prev_value", p.prevValue());
            out.put("value", p.valueStr());
            out.put("changed", p.changed());
            out.put("rotated", p.rotated());
            out.put("checked_at", p.checkedAt());
        } catch (Exception e) {
            log.warn("DNS check failed for {} {}: {}", m.getRecordType(), m.getDomain(), e.getMessage());
            out.put(DNS_JOB_MAIN_FAILED, e.getClass().getSimpleName());
        }
        if (dnsPropagationWanted(m, dnsResolvers) && !checkJobAbandoned()) {
            try {
                out.put(DNS_JOB_PROP, dnsCheckerService.checkPropagation(m.getDomain(), m.getRecordType(), dnsResolvers));
            } catch (Exception ex) {
                log.debug("DNS propagation check failed for {}: {}", m.getDomain(), ex.getMessage());
                out.put(DNS_JOB_PROP_FAILED, ex.getClass().getSimpleName());
            }
        }
        return out;
    }
    // ── /R3-3 jobs ───────────────────────────────────────────────────────────────────────────────────────────────────

    // ── R3-3 apply (paket B; tasarım §4.2, K-3) — liderde: sonuç → klasik kurucular → MonitoringOutageService ──────────

    private final AtomicLong checkResultsApplied = new AtomicLong();
    private final AtomicLong checkResultsDroppedInactive = new AtomicLong();
    private final AtomicLong checkResultsDroppedTarget = new AtomicLong();
    private final AtomicLong checkResultsDroppedToggle = new AtomicLong();
    private final AtomicLong checkResultsDroppedInventory = new AtomicLong();
    private final AtomicLong checkResultsNoResult = new AtomicLong();

    /**
     * Bir DALGAYI değerlendirir ({@code CheckResultApplier}; çağıran paket C: lider, MOS bileti içinde, id sırası, (tür,
     * izleme) başına ≤ 1 sonuç). Tür başına: tür anahtarı kapalıysa hepsi düşer; varlıklar toplu okunur ({@code findAllById});
     * izleme yok / pasif, hedef parmak izi uyuşmuyor, envanter türevi Port / DNS hedefi aktif ağ envanterinde değil → düşer;
     * kalanlar klasik 2. aşamanın AYNI kurucularıyla kaleme döner ve klasik sırada (DOWN önce SLOW) zamanlanmış
     * {@code handleSweepResults} / DNS için dalga başına TEK {@code handleDnsSweep}. Kalemlerin yeniden kontrol kapanışları
     * burada okunan varlık üzerine kurulur (yeniden kontroller liderde). Tür başına yakalar; fırlatmaz.
     */
    public void applyCheckResults(List<com.sitemonitor.service.checks.CheckResultRow> wave) {
        if (wave == null || wave.isEmpty()) return;
        Map<String, List<com.sitemonitor.service.checks.CheckResultRow>> byType = new HashMap<>();
        for (com.sitemonitor.service.checks.CheckResultRow row : wave) {
            if (row == null || !com.sitemonitor.service.checks.CheckJobTypes.isKnown(row.type())) continue;
            byType.computeIfAbsent(row.type(), k -> new ArrayList<>()).add(row);
        }
        for (String type : com.sitemonitor.service.checks.CheckJobTypes.ALL) {
            List<com.sitemonitor.service.checks.CheckResultRow> rows = byType.get(type);
            if (rows == null || rows.isEmpty()) continue;
            try {
                applyCheckResultsOf(type, rows);
            } catch (RuntimeException e) {
                log.warn("Dağıtık kontrol sonuçları değerlendirilemedi ({}, {} sonuç): {}", type, rows.size(),
                        e.getClass().getSimpleName());
            }
        }
    }

    private void applyCheckResultsOf(String type, List<com.sitemonitor.service.checks.CheckResultRow> rows) {
        if (!checkTypeEnabled(type)) {
            checkResultsDroppedToggle.addAndGet(rows.size());
            return;
        }
        switch (type) {
            case com.sitemonitor.service.checks.CheckJobTypes.PORT -> {
                var entries = resolveCheckResults(rows, portMonitorRepo::findAllById, PortMonitor::getId,
                        PortMonitor::getActive, SchedulerService::portCheckTarget,
                        m -> Boolean.TRUE.equals(m.getStandalone()) || cachedActiveNetworkDomains().contains(m.getHost()));
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>();
                for (var e : entries) {
                    PortMonitor m = e.getKey();
                    try {
                        sweep.add(portSweepItem(m, e.getValue()));
                        baselinePortScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        MonitoringOutageService.SweepItem slow = portSlowSweepItem(m, e.getValue());
                        if (slow != null) slowSweep.add(slow);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Port check failed for {}:{}: {}", m.getHost(), m.getPort(), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.PORT);   // R3-3 B-MOS: pencere = klasik
                feedPortSweep(sweep, slowSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.PING -> {
                var entries = resolveCheckResults(rows, pingMonitorRepo::findAllById, PingMonitor::getId,
                        PingMonitor::getActive, SchedulerService::pingCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>();
                for (var e : entries) {
                    PingMonitor m = e.getKey();
                    try {
                        MonitoringOutageService.SweepItem downItem = pingSweepItem(m, e.getValue());
                        if (downItem != null) sweep.add(downItem);
                        baselinePingScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        MonitoringOutageService.SweepItem slowItem = pingSlowSweepItem(m, e.getValue());
                        if (slowItem != null) slowSweep.add(slowItem);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Ping check failed for {}: {}", m.getHost(), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.PING);   // R3-3 B-MOS: pencere = klasik
                feedPingSweep(sweep, slowSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.HTTP -> {
                var entries = resolveCheckResults(rows, httpMonitorRepo::findAllById, HttpMonitor::getId,
                        HttpMonitor::getActive, SchedulerService::httpCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>();
                for (var e : entries) {
                    HttpMonitor m = e.getKey();
                    try {
                        sweep.add(httpSweepItem(m, e.getValue()));
                        baselineHttpScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        MonitoringOutageService.SweepItem slow = httpSlowSweepItem(m, e.getValue());
                        if (slow != null) slowSweep.add(slow);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("HTTP check failed for {}: {}", SecretMask.logUrl(m.getUrl()), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.HTTP);   // R3-3 B-MOS: pencere = klasik
                feedHttpSweep(sweep, slowSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.KEYWORD -> {
                var entries = resolveCheckResults(rows, keywordMonitorRepo::findAllById, KeywordMonitor::getId,
                        KeywordMonitor::getActive, SchedulerService::keywordCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>(),
                        changeSweep = new ArrayList<>();
                for (var e : entries) {
                    KeywordMonitor m = e.getKey();
                    // B13 (§12): işçi ESKİ tanımla ölçtüyse (kural / istek / boyut / değişim ayarı arada değişti) sonuç düşer;
                    // anahtar YOKSA (eski işçi) eşleşmiş sayılır — karışık pod'da eski sonuçlar düşmesin
                    Object spec = e.getValue().get("keyword_spec");
                    if (spec != null && !String.valueOf(spec).equals(keywordSpecHash(m))) {
                        checkResultsDroppedTarget.incrementAndGet();
                        continue;
                    }
                    try {
                        sweep.add(keywordSweepItem(m, e.getValue()));
                        baselineKeywordScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        MonitoringOutageService.SweepItem slow = keywordSlowSweepItem(m, e.getValue());
                        if (slow != null) slowSweep.add(slow);
                        MonitoringOutageService.SweepItem change = keywordChangeSweepItem(m, e.getValue());
                        if (change != null) changeSweep.add(change);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Keyword check failed for {}: {}", SecretMask.logUrl(m.getUrl()), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.KEYWORD);   // R3-3 B-MOS: pencere = klasik
                feedKeywordSweep(sweep, slowSweep, changeSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.PAGE -> {
                var entries = resolveCheckResults(rows, pageMonitorRepo::findAllById, com.sitemonitor.model.PageMonitor::getId,
                        com.sitemonitor.model.PageMonitor::getActive, SchedulerService::pageCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> downSweep = new ArrayList<>(), integritySweep = new ArrayList<>();
                for (var e : entries) {
                    com.sitemonitor.model.PageMonitor m = e.getKey();
                    try {
                        addPageSweepItems(m, e.getValue(), downSweep, integritySweep, true);   // dağıtık zamanlı sonuç uygulama
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Page check failed for {}: {}", SecretMask.logUrl(m.getUrl()), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.PAGE);   // R3-3 B-MOS: pencere = klasik
                feedPageSweep(downSweep, integritySweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED -> {
                var entries = resolveCheckResults(rows, pageSpeedMonitorRepo::findAllById,
                        com.sitemonitor.model.PageSpeedMonitor::getId, com.sitemonitor.model.PageSpeedMonitor::getActive,
                        SchedulerService::pageSpeedCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> downSweep = new ArrayList<>(), slowSweep = new ArrayList<>();
                for (var e : entries) {
                    com.sitemonitor.model.PageSpeedMonitor m = e.getKey();
                    try {
                        baselinePageSpeedScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        addPageSpeedSweepItems(m, e.getValue(), downSweep, slowSweep);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Sayfa hızı ölçümü başarısız {}: {}", SecretMask.logUrl(m.getUrl()), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.PAGESPEED);   // R3-3 B-MOS: pencere = klasik
                feedPageSpeedSweep(downSweep, slowSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED -> {
                var entries = resolveCheckResults(rows, scriptedMonitorRepo::findAllById,
                        com.sitemonitor.model.ScriptedMonitor::getId, com.sitemonitor.model.ScriptedMonitor::getActive,
                        SchedulerService::scriptedCheckTarget, null);
                if (entries.isEmpty()) return;
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>();
                for (var e : entries) {
                    com.sitemonitor.model.ScriptedMonitor m = e.getKey();
                    // Altyapı atlaması (k6 havuzu dolu / k6 yok) hedefin arızası DEĞİL: klasik gibi kalem üretilmez.
                    if (Boolean.TRUE.equals(e.getValue().get("skipped"))) continue;
                    try {
                        baselineScriptedScheduled(m, e.getValue());   // dağıtık apply (lider) — klasikle ortak
                        addScriptedSweepItems(m, e.getValue(), sweep, slowSweep);
                        checkResultsApplied.incrementAndGet();
                    } catch (Exception ex) {
                        log.warn("Scripted check failed for {}: {}", m.getName(), ex.getMessage());
                    }
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.SCRIPTED);   // R3-3 B-MOS: pencere = klasik
                feedScriptedSweep(sweep, slowSweep);
            }
            case com.sitemonitor.service.checks.CheckJobTypes.DNS -> {
                var entries = resolveCheckResults(rows, dnsMonitorRepo::findAllById, DnsMonitor::getId,
                        DnsMonitor::getActive, SchedulerService::dnsCheckTarget,
                        m -> Boolean.TRUE.equals(m.getStandalone()) || cachedActiveNetworkDomains().contains(m.getDomain()));
                if (entries.isEmpty()) return;
                DnsSweepSettings settings = dnsSweepSettings();
                List<MonitoringOutageService.SweepItem> sweep = new ArrayList<>(), slowSweep = new ArrayList<>(),
                        unexpectedSweep = new ArrayList<>(), inconsistentSweep = new ArrayList<>();
                List<MonitoringOutageService.DnsChange> changes = new ArrayList<>();
                for (var e : entries) {
                    addDnsResultItems(e.getKey(), e.getValue(), settings, sweep, slowSweep, unexpectedSweep,
                            inconsistentSweep, changes);
                    checkResultsApplied.incrementAndGet();
                }
                noteClassicCadence(com.sitemonitor.service.checks.CheckJobTypes.DNS);   // R3-3 B-MOS: pencere = klasik
                feedDnsSweep(sweep, slowSweep, changes, unexpectedSweep, inconsistentSweep);   // dalga başına TEK çağrı
            }
            default -> { /* bilinmeyen tür: applyCheckResults süzdü */ }
        }
    }

    /**
     * Bir türün sonuçlarını çözer ve doğrular: sonuç taşımayan ({@code failed} / {@code worker_timeout} / {@code inactive})
     * atlanır; varlıklar TEK toplu okumayla gelir; yok / pasif, hedef parmak izi farklı, ağ kapısı (envanter türevi Port / DNS)
     * kapalı → düşer (sayaçlı). Satır sırası korunur.
     */
    private <M> List<Map.Entry<M, Map<String, Object>>> resolveCheckResults(
            List<com.sitemonitor.service.checks.CheckResultRow> rows,
            java.util.function.Function<List<Long>, List<M>> loader,
            java.util.function.Function<M, Long> idOf,
            java.util.function.Function<M, Boolean> activeOf,
            java.util.function.Function<M, String> targetOf,
            java.util.function.Predicate<M> networkGate) {
        List<Map.Entry<com.sitemonitor.service.checks.CheckResultRow, Map<String, Object>>> carried = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (com.sitemonitor.service.checks.CheckResultRow row : rows) {
            Map<String, Object> res = row.result();
            if (!com.sitemonitor.service.checks.CheckJobRunner.carriesResult(res)) {
                checkResultsNoResult.incrementAndGet();
                continue;
            }
            carried.add(Map.entry(row, res));
            ids.add(row.monitorId());
        }
        if (carried.isEmpty()) return List.of();
        Map<Long, M> byId = new HashMap<>();
        List<M> loaded = loader.apply(ids);
        if (loaded != null) for (M m : loaded) if (m != null && idOf.apply(m) != null) byId.put(idOf.apply(m), m);
        List<Map.Entry<M, Map<String, Object>>> out = new ArrayList<>();
        for (var c : carried) {
            M m = byId.get(c.getKey().monitorId());
            if (m == null || !Boolean.TRUE.equals(activeOf.apply(m))) {
                checkResultsDroppedInactive.incrementAndGet();
                continue;
            }
            Object target = c.getValue().get(com.sitemonitor.service.checks.CheckJobRunner.KEY_TARGET);
            if (target == null || !String.valueOf(target).equals(targetOf.apply(m))) {
                checkResultsDroppedTarget.incrementAndGet();
                log.debug("Dağıtık kontrol sonucu düştü: hedef değişti ({})", c.getKey().monitorKey());
                continue;
            }
            if (networkGate != null && !networkGate.test(m)) {
                checkResultsDroppedInventory.incrementAndGet();
                continue;
            }
            out.add(new java.util.AbstractMap.SimpleImmutableEntry<>(m, c.getValue()));
        }
        return out;
    }

    /**
     * Bir DNS iş sonucundan kalemler (tasarım §4.2): {@code main} → kalıcılaştırılmış hâl yeniden kurulur ve klasik
     * {@link #addDnsMainItems}; {@code prop} → {@link #dnsInconsistentSweepItem}. İki ayrı yakalama klasikteki gibi.
     */
    @SuppressWarnings("unchecked")
    void addDnsResultItems(DnsMonitor m, Map<String, Object> res, DnsSweepSettings settings,
                           List<MonitoringOutageService.SweepItem> sweep,
                           List<MonitoringOutageService.SweepItem> slowSweep,
                           List<MonitoringOutageService.SweepItem> unexpectedSweep,
                           List<MonitoringOutageService.SweepItem> inconsistentSweep,
                           List<MonitoringOutageService.DnsChange> changes) {
        if (res.get(DNS_JOB_MAIN) instanceof Map<?, ?> mainRaw) {
            try {
                Map<String, Object> r = (Map<String, Object>) mainRaw;
                Object vals = r.getOrDefault("values", List.of());
                List<String> values = vals instanceof List<?> l
                        ? l.stream().map(v -> v == null ? null : String.valueOf(v)).toList() : List.of();
                Object value = res.get("value");
                DnsPersisted p = new DnsPersisted(Boolean.TRUE.equals(r.get("success")), values,
                        value == null ? String.join("\n", values) : String.valueOf(value),
                        res.get("prev_value") == null ? null : String.valueOf(res.get("prev_value")),
                        Boolean.TRUE.equals(res.get("changed")), Boolean.TRUE.equals(res.get("rotated")),
                        res.get("checked_at") == null ? null : String.valueOf(res.get("checked_at")));
                addDnsMainItems(m, r, p, settings, sweep, slowSweep, unexpectedSweep, changes);
            } catch (Exception e) {
                log.warn("DNS check failed for {} {}: {}", m.getRecordType(), m.getDomain(), e.getMessage());
            }
        }
        // R3-3 FX (DA-L1): yayılım kalemi yalnız GÜNCEL izleme hâlâ yayılım denetimi istiyorsa — kuyruktaki bir sonuç, kullanıcının
        // az önce kapattığı denetimi (alarmı sessizce kapandı) yeniden açmasın (klasik yarış tek kontrol süresiyle sınırlıydı).
        if (res.get(DNS_JOB_PROP) instanceof Map<?, ?> propRaw && dnsPropagationWanted(m, settings.resolvers())) {
            try {
                inconsistentSweep.add(dnsInconsistentSweepItem(m, (Map<String, Object>) propRaw, settings.resolvers()));
            } catch (Exception ex) {
                log.debug("DNS propagation check failed for {}: {}", m.getDomain(), ex.getMessage());
            }
        }
    }
    // ── /R3-3 apply ──────────────────────────────────────────────────────────────────────────────────────────────────
}
