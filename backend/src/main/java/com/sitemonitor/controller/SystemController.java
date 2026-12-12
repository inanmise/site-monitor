package com.sitemonitor.controller;

import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.DbAnalyticsService;
import com.sitemonitor.service.ExtendedHealthService;
import com.sitemonitor.service.HttpMetricsQueryService;
import com.sitemonitor.service.HttpMetricsService;
import com.sitemonitor.service.MetricsService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.UserActivityService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.WeeklyAvailabilityReportService;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/system")
@RequiredArgsConstructor
public class SystemController {

    private final SchedulerService      schedulerService;
    private final MetricsService        metricsService;
    private final HttpMetricsService    httpMetricsService;
    private final HttpMetricsQueryService httpMetricsQueryService;
    private final ExtendedHealthService extendedHealthService;
    private final UserActivityService   userActivityService;
    private final DbAnalyticsService    dbAnalyticsService;
    private final UserService           userService;
    private final RememberMeService     rememberMeService;
    private final PermissionService permissionService;
    private final WeeklyAvailabilityReportService weeklyAvailabilityReportService;
    private final com.sitemonitor.service.report.CertificateInventoryReportService certificateInventoryReportService;
    private final com.sitemonitor.service.AppSettingsService appSettingsService;
    private final AuditService auditService;

    /** Bu pod'un önbellek yolu (2026-10-23, çok pod R2b, N1) — Küme kartı "bu pod" bölümü; bean yoksa alan eklenmez. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.cache.CacheBus cacheBus;

    /**
     * Çok pod Sürüm 3-1 (2026-10-23, paket B) — Küme kartı: bu pod'un kalıcı değerlendirme durumu kaydedicisi, kümenin son
     * doğrulama gözlemi ve bu pod'un yan iş koşucusu. Hepsi isteğe bağlı; bean yoksa alan eklenmez / "bilinmiyor" gösterilir.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.evalstate.EvalStateSink evalStateSink;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.health.ClusterHealthStore clusterHealthStore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.schedule.SideJobRunner sideJobRunner;
    /** Yan işlerin "başka canlı pod" gözleminin bu pod'da son görülen hâli (R3-1 inceleme L4; yalnız bellek). */
    private final ClusterRuntimeHealth.OtherPodSeen sideJobOtherPodSeen = new ClusterRuntimeHealth.OtherPodSeen();
    /**
     * Çok pod Sürüm 3-3 (2026-10-29, paket D1) — Küme kartı "Dağıtık kontroller": ana anahtar, tür kipleri, iş kuyruğu,
     * işçiler ve bu pod'un işçisi / sonuç boşaltıcısı. Hepsi isteğe bağlı; anahtar kapalıyken yalnız {@code {enabled: false}}
     * (bellek, sorgu yok — K-1).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.DistributedChecks distributedChecks;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.CheckJobStore checkJobStore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.CheckWorkerRegistry checkWorkerRegistry;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.CheckWorker checkWorker;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.CheckResultDrainer checkResultDrainer;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.checks.DbClock checkDbClock;
    /**
     * Çok pod Sürüm 3-4 (2026-10-29, paket C1) — Küme kartı "Parçalı sertifika taraması" + tarama kartının
     * {@code scan.chunked} / {@code scan.last_mode} alanları. Anahtar kapalıyken yalnız {@code cert_chunks = {enabled: false}}
     * (bellek, sorgu yok — L-1); depo yoksa (bean yok) açıkken "okunamadı".
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.certsweep.CertChunking certChunking;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.certsweep.CertSweepStore certSweepStore;
    /** Doğrulama aralığı (kaydedicinin açılış ayarı) — gözlemin "eski" eşiği bunun 3 katı. */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.eval-state.verify-ms:300000}")
    private long evalVerifyMs = 300_000L;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @GetMapping
    public ResponseEntity<Map<String, Object>> getHealth(HttpSession session) {
        // İzin kapısı (2026-10-22, UIA-D11): kardeş okuma uçlarıyla aynı — matristen system_health.read geri alınan kullanıcı
        // kilit sahibi pod'u, sürüm / commit'i, SMTP / tarama / yürütücü / oturum deposu istatistiklerini okumaya devam ediyordu.
        permissionService.require(session, "system_health.read", "view");
        Map<String, Object> data = new LinkedHashMap<>(schedulerService.getSystemHealth());
        data.put("smtp",      extendedHealthService.getSmtpStats());
        data.put("db_ms",     extendedHealthService.measureDbResponseMs());
        data.put("heartbeat", extendedHealthService.getHeartbeatStatus());
        data.put("network",   extendedHealthService.getNetworkStatus());
        data.put("domain_expiry", extendedHealthService.getDomainExpirySourceStatus());
        // Gece temizliği kendi kendini izler: "N saattir çalışmadı" / hatalı politika sinyali.
        data.put("cleanup",   extendedHealthService.getCleanupStatus());
        // Kuantum geçişi F3 (2026-12-12): gömülü Chrome Root Store kataloğunun künyesi ve tazeliği — yalnız sabitler, G/Ç yok
        data.put("pqc_catalog", com.sitemonitor.service.crypto.ChromeRootStore.catalogStatus(
                java.time.LocalDate.now(java.time.ZoneId.of("Europe/Istanbul"))));
        if (cacheBus != null) {
            try { data.put("cache_bus", cacheBus.status()); }
            catch (RuntimeException e) { data.put("cache_bus", Map.of("error", e.getClass().getSimpleName())); }
        }
        // Çok pod R3-1: kalıcı değerlendirme durumu (bu pod + küme doğrulaması) ve bu pod'un yan işleri — okuma hatası alanı
        // "bilinmiyor" yapar, yanıtı düşürmez
        if (evalStateSink != null || clusterHealthStore != null) {
            // Çok pod Sürüm 3-2 (eklenti): bu pod okuma ayarını açık görüyor mu (bellek okuması; hata = kapalı)
            try { data.put("eval_state", ClusterRuntimeHealth.evalState(evalStateSink, clusterHealthStore, System.currentTimeMillis(), evalVerifyMs,
                    schedulerService.sweepLeaderHint(),
                    com.sitemonitor.service.evalstate.EvalStateReadSwitch.enabled(appSettingsService))); }
            catch (RuntimeException e) { data.put("eval_state", Map.of("error", e.getClass().getSimpleName())); }
        }
        if (sideJobRunner != null) {
            try { data.put("side_jobs", ClusterRuntimeHealth.sideJobs(sideJobRunner, sideJobOtherPodSeen, System.currentTimeMillis())); }
            catch (RuntimeException e) { data.put("side_jobs", Map.of("error", e.getClass().getSimpleName())); }
        }
        // Çok pod R3-3 (eklenti): dağıtık kontroller — anahtar kapalıyken {enabled: false} (bellek, sorgu yok)
        if (distributedChecks != null) {
            try { data.put("check_jobs", ClusterRuntimeHealth.checkJobs(new ClusterRuntimeHealth.CheckJobsSources(distributedChecks,
                    checkJobStore, checkWorkerRegistry, checkWorker, checkResultDrainer, checkDbClock, schedulerService), System.currentTimeMillis())); }
            catch (RuntimeException e) { data.put("check_jobs", Map.of("error", e.getClass().getSimpleName())); }
        }
        // Çok pod R3-4 (eklenti): parçalı sertifika taraması — anahtar kapalıyken {enabled: false} (bellek, sorgu yok — L-1)
        if (certChunking != null) {
            try { CertChunksHealth.apply(data, new CertChunksHealth.Sources(certChunking, certSweepStore, schedulerService)); }
            catch (RuntimeException e) { data.put("cert_chunks", Map.of("error", e.getClass().getSimpleName())); }
        }
        return ok(Map.of("data", data));
    }

    /**
     * Yanıtlayan pod (2026-10-23, çok pod R2b, MP-37a): JVM grafikleri ve HTTP özeti bu pod'un BELLEĞİNDEN gelir ve
     * Sistem Sağlığı'nın ana isteğinden AYRI istekle — başka pod'a düşebilir. Ekran her bölümü yanıtlayan pod'la etiketler.
     */
    private static void putServedBy(Map<String, Object> body) {
        body.put("served_by", SchedulerService.instanceId());
        body.put("served_by_pod", com.sitemonitor.service.health.ClusterHealthStore.podOf(SchedulerService.instanceId()));
    }

    // IZIN KAPISI (system_health.read): asagidaki dort uc `session` parametresini ALIYOR ama
    // hic kullanmiyordu — AuthInterceptor yalniz kimlik dogruluyor, `/api/admin/**` onekinin
    // rol kapisi YOK. Yani izin matrisinden `system_health.read` geri alinsa bile bu dortlu
    // veri dondurmeye devam ediyordu (smtp-logs: her takimin alici e-postasi + alarm govdesi).
    // Tier bilincli olarak `heartbeat-timeline` ile ayni: requireSystemRead DEGIL, cunku Sistem
    // Sagligi sekmesi tum rollere acik (Nav `show: true`) ve `system_health.read` USER
    // varsayilanlarinda VAR — admin/AUDIT daraltmasi ekrani siradan kullaniciya kirardi.
    //
    // ISTISNA smtp-logs (2026-09-28, A3): bu uc TAKIM SUZGECSIZ tum posta gunlugunu (her takimin alici
    // adresi/adi, konu, alarm govdesi) donduruyordu ve 7/24 satirlarini maskelemiyordu. Arayuz bu ucu
    // artik KULLANMIYOR — Sistem Sagligi -> SMTP Gonderim Logu `/api/admin/smtp-log/*` (SmtpLogController,
    // satir bazinda takim kapsami) uzerinden okur. Bu yuzden eski uc GLOBAL GORUCUYE (admin/AUDIT) daraltildi;
    // kapsamli mudur / TEAM_ADMIN / USER 403 alir. 7/24 satirlari servis tarafinda maskelenir.
    @GetMapping("/smtp-logs")
    public ResponseEntity<Map<String, Object>> getSmtpLogs(
            @RequestParam(defaultValue = "30") int days,
            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        if (!SessionScope.isGlobalViewer(session))
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Tüm takımların posta günlüğü yalnız global görüntüleyiciye açık; SMTP Gönderim Logu ekranını kullanın",
                    "The organisation-wide mail log is available to global viewers only; use the SMTP Delivery Log screen"));
        int d = Math.max(1, Math.min(days, 365));
        return ok(Map.of(
                "data", extendedHealthService.getSmtpFailures(d),
                "days", d));
    }

    @GetMapping("/db-stats")
    public ResponseEntity<Map<String, Object>> getDbStats(HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of("data", extendedHealthService.getTableStats()));
    }

    @GetMapping("/metrics")
    public ResponseEntity<Map<String, Object>> getMetrics(HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", metricsService.getHistory());
        putServedBy(body);
        return ok(body);
    }

    @GetMapping("/http-metrics")
    public ResponseEntity<Map<String, Object>> getHttpMetrics(HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", httpMetricsService.getSummary());
        data.put("history", httpMetricsService.getHistory());
        // 2026-09-28 (ek, geriye uyumlu): son 24 saatin en yavaş / en çok hata veren uçları — kalıcı seriden,
        // dakikada en çok bir kez hesaplanır. Veritabanı sorunu bellek-içi özeti DÜŞÜRMESİN: alan null döner,
        // bölüm listeleri gizler (özet kartları ve grafikler yine çizilir).
        Object top = null;
        try {
            top = httpMetricsQueryService.topEndpoints();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(SystemController.class)
                    .warn("[HTTP-METRICS] top endpoints unavailable: {}", e.getClass().getSimpleName());
        }
        data.put("top_endpoints", top);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", data);
        putServedBy(body);
        data.put("served_by", body.get("served_by"));
        data.put("served_by_pod", body.get("served_by_pod"));
        return ok(body);
    }

    /**
     * İstek Gezgini (2026-09-28): aralıktaki TÜM uçların tablosu (uç başına p50/p95/p99, durum sınıfları, son
     * görülme) + endpoint/method süzgecine uyan istekler için zaman serisi, özet ve durum kodu dağılımı — tek akış
     * taramasıyla. from/to UTC ISO (Z'siz); aralık en çok 31 güne kırpılır ({@code clamped}). Uç adları yöntem +
     * yol ŞABLONUdur (sorgu dizesi, kimlik, belirteç taşımaz — HttpMetricsAggregate.safeEndpoint). Kapı diğer
     * HTTP metrik uçlarıyla aynı: {@code system_health.read} (Sistem Sağlığı her kademeye açık, 2026-09-19).
     */
    @GetMapping("/http-metrics/overview")
    public ResponseEntity<Map<String, Object>> httpMetricOverview(
            @RequestParam String from, @RequestParam String to,
            @RequestParam(required = false) String endpoint,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String granularity,
            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of("data", httpMetricsQueryService.overview(from, to, endpoint, method, granularity)));
    }

    /** Kalıcı HTTP metrikleri — aralıktaki endpoint listesi (seçici + özet). from/to UTC ISO. */
    @GetMapping("/http-metrics/endpoints")
    public ResponseEntity<Map<String, Object>> httpMetricEndpoints(
            @RequestParam String from, @RequestParam String to, HttpSession session) {
        // 2026-09-19: Sistem Sağlığı'ndaki her bölüm her kademeye açık → salt-okuma, permission kapısı yeter.
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of("data", httpMetricsQueryService.endpoints(from, to)));
    }

    /** Kalıcı HTTP metrikleri — zaman serisi + özet (count/errors/avg/p50/p95/p99). from/to UTC ISO;
     *  endpoint boş → tüm endpoint'ler ("Tümü"); granularity = minute|hour (boş → aralığa göre otomatik). */
    @GetMapping("/http-metrics/series")
    public ResponseEntity<Map<String, Object>> httpMetricSeries(
            @RequestParam String from, @RequestParam String to,
            @RequestParam(required = false) String endpoint,
            @RequestParam(required = false) String granularity,
            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of("data", httpMetricsQueryService.series(from, to, endpoint, granularity)));
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Map<String, Object>> triggerHeartbeat(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        extendedHealthService.recordHeartbeat();
        return ok(Map.of("data", extendedHealthService.getHeartbeatStatus()));
    }

    @GetMapping("/heartbeat-timeline")
    public ResponseEntity<Map<String, Object>> heartbeatTimeline(
            @RequestParam(defaultValue = "1") int days,
            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of(
            "data", extendedHealthService.getHeartbeatTimeline(days)));
    }

    @DeleteMapping("/scheduler-lock")
    public ResponseEntity<Map<String, Object>> forceReleaseLock(HttpSession session) {
        requireAdmin(session);   // sistem-geneli yıkıcı işlem → admin-only (defense-in-depth)
        permissionService.require(session, "system_health.scheduler_lock", "execute"); // dedike + sensitive (matriste görünür)
        // Kilidi KIMIN tuttugu, birakildiktan sonra hicbir yerde kalmiyordu — oysa bu ucun
        // varlik sebebi "takilmis bir kosum" ve o kosumun sahibi tanının kendisi.
        var lockBefore = schedulerService.forceReleaseLock();
        auditService.recordAction("SCHEDULER_LOCK_RELEASE", session, "SCHEDULER", "lock",
                com.sitemonitor.service.AuditDetail.ofMap(lockBefore), null);
        return ok(Map.of("message", "Scheduler lock released"));
    }

    /** Kullanıcı / oturum izleme — aktif oturumlar, login serileri, top/anomali/peak (tek payload).
     *  2026-09-19 (ürün kararı): Sistem Sağlığı'ndaki HER bölüm her kademeye açık → salt-okuma uçlar yalnız
     *  {@code system_health.read} ister; sicil no kapsamlı kullanıcıda maskeli kalır (UserActivityService),
     *  oturum sonlandırma (AuthController) ve anomali onayı admin/AUDIT'te kalır. */
    @GetMapping("/user-activity")
    public ResponseEntity<Map<String, Object>> getUserActivity(HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of(
                "data", maskIdentity(
                        maskEmployeeIds(userActivityService.getOverview(), SessionScope.isGlobalAdmin(session)),
                        identityVisible(session), (String) session.getAttribute("username"))));
    }

    /**
     * Giriş IP'si / coğrafi konum / tarayıcı parmak izi yalnız GLOBAL admin ve AUDIT'e döner.
     *
     * <p>Sicil maskesiyle aynı ilke, farklı kapı: sicil yalnız global admin'in, kimlik izi
     * denetim verisidir ve proje bunu iki yerde zaten yazmış — {@code AuditController.userDeviceLogins}
     * aynı veriyi {@code requireAuditAccess} ile kapatıyor, {@code AppUser.lastLoginIp} ise
     * {@code @JsonIgnore} ("işaretlenmezse IP'ler TEAM_ADMIN'e de açılırdı"). Bu uçlar 2026-09-19
     * ürün kararıyla her kademeye AÇIK olduğundan kapatmak yerine alan düşürülür: bölüm görünür
     * kalır, kimlik izi payload'da hiç olmaz.
     */
    static boolean identityVisible(HttpSession session) {
        return IdentityMask.visibleTo(session);   // tek kaynak (değişiklik geçmişi uçları da oradan okur)
    }

    /** Kimlik izi taşıyan alanları payload'ın HER derinliğinden düşürür (liste / Map / iç içe); {@code top_sources}
     *  gibi IP anahtarlı listeler tümüyle düşer. {@code selfUsername} doluysa o kişinin kendi satırı korunur
     *  (kullanıcı kendi giriş geçmişini görebilir). Alan listesi ve gerekçe: {@link IdentityMask} (tek kaynak).
     *  2026-09-28c (B1): eski sürüm yalnız dört üst düzey LİSTEYİ geziyordu — top_sources, details.*, heatmaps[].cells
     *  ve Map olan anomalies.recent her kademeye açık gidiyordu. */
    static Map<String, Object> maskIdentity(Map<String, Object> payload, boolean visible, String selfUsername) {
        return IdentityMask.apply(payload, visible, selfUsername);
    }

    /**
     * Sicil numarası yalnız GLOBAL admin'e döner (TeamBadge/üye listesi beyaz listesiyle aynı ilke: sicil ASLA
     * kapsamlı kullanıcıya sızmaz). Uç her kademeye açılınca (2026-09-19) arayüzdeki "maskeli" gösterimi
     * yetmez — payload'da hiç olmamalı. Özet önbellekli (paylaşılan) olduğu için kopya üzerinde silinir.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> maskEmployeeIds(Map<String, Object> overview, boolean globalAdmin) {
        if (globalAdmin || overview == null) return overview;
        Map<String, Object> copy = new LinkedHashMap<>(overview);
        // 2026-09-20: login_status (kullanıcı dizini) de sicil taşır → aynı maske.
        for (String key : new String[]{"active_users", "login_status"}) {
            if (!(overview.get(key) instanceof List<?> users)) continue;
            List<Object> masked = new java.util.ArrayList<>(users.size());
            for (Object u : users) {
                if (u instanceof Map<?, ?> m) { Map<String, Object> c = new LinkedHashMap<>((Map<String, Object>) m); c.remove("employee_id"); masked.add(c); }
                else masked.add(u);
            }
            copy.put(key, masked);
        }
        return copy;
    }

    /** Veritabanı analitiği — top kullanıcı/SQL, yavaş sorgular, tablolar, seri, bağlantılar (tek payload).
     *  days = pencere (1/7/30). */
    @GetMapping("/db-analytics")
    public ResponseEntity<Map<String, Object>> dbAnalytics(
            @RequestParam(defaultValue = "7") int days, HttpSession session) {
        permissionService.require(session, "system_health.read", "view");   // 2026-09-19: her kademe (salt-okuma)
        // 2026-09-28c (B2): SQL metni / hata iletisi / çalıştıran kullanıcı adı yalnız global admin + AUDIT'e. Maske
        // paylaşılan 60 sn önbellekten SONRA, çağıran oturuma göre kopya üzerinde (sonuç yerinde değiştirilmez).
        return ok(Map.of(
                "data", DbAnalyticsService.maskSqlText(dbAnalyticsService.getOverview(days), identityVisible(session))));
    }

    /** Esnek login serisi — grafik aralık seçimi (1g/7g/30g), gün-navigasyonu ve zoom için.
     *  from/to UTC ISO; granularity = day|hour|minute. */
    @GetMapping("/user-activity/series")
    public ResponseEntity<Map<String, Object>> loginSeries(
            @RequestParam String from,
            @RequestParam String to,
            @RequestParam(defaultValue = "day") String granularity,
            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");   // 2026-09-19: her kademe (salt-okuma)
        return ok(Map.of(
                "data", userActivityService.getLoginSeries(from, to, granularity)));
    }

    /**
     * Atıl hesaplar TAM listesi (2026-10-09): yoklanan özet ({@code /user-activity}, 30 sn'de bir, Sistem Sağlığı'nın her
     * bölümünde) atıl satırları eski tavanda (500) tutar; "Atıl hesaplar" penceresi açılınca bu uç {rows (≤ 5000), meta}
     * döner. Kapı ve maske özetle AYNI: {@code system_health.read} (2026-09-19 kararı — KPI kartı ve ilk 500 satır zaten
     * her kademeye açık; daha dar kapı pencereyi kapsamlı müdüre kırık gösterirdi), kimlik izi maskesi (satırlar zaten
     * iz taşımaz — savunma derinliği) ve kullanıcı kimliği global olmayanlara opak (UserRefResponseAdvice).
     */
    @GetMapping("/user-activity/dormant")
    public ResponseEntity<Map<String, Object>> dormantAccounts(HttpSession session) {
        permissionService.require(session, "system_health.read", "view");
        return ok(Map.of("data", maskIdentity(userActivityService.getDormantAccounts(),
                identityVisible(session), (String) session.getAttribute("username"))));
    }

    /** Kullanıcı zaman çizelgesi (#3): son 30 gün login/anomali olayları — oturum detay modalı. */
    @GetMapping("/user-activity/user/{username}")
    public ResponseEntity<Map<String, Object>> userTimeline(@PathVariable String username,
                                                            @RequestParam(defaultValue = "20") int limit,
                                                            HttpSession session) {
        permissionService.require(session, "system_health.read", "view");   // 2026-09-19: her kademe (salt-okuma)
        // Kimlik izi kapısı: bu uç SATIR BAŞINA ip/şehir/ülke/user-agent döndürüyor, yani kardeşi
        // AuditController.userDeviceLogins'in requireAuditAccess ile koruduğu veriyi. Kapsam ürün
        // kararı gereği açık kalıyor, alanlar düşürülüyor. Kendi kaydını herkes tam görür.
        boolean self = username != null && username.equalsIgnoreCase((String) session.getAttribute("username"));
        // Aynı kapı (IdentityMask): başkasının zaman çizelgesinde olay satırları (events / anomalies) HER derinlikte
        // süzülür; yanıt identity_masked bayrağını taşır → arayüz "gizli" durumunu çizer.
        return ok(Map.of("data", maskIdentity(
                userActivityService.userTimeline(username, Math.min(100, Math.max(1, limit))),
                self || identityVisible(session), null)));
    }

    /** Anomali onayı (#3): "gördüm/inceledim" damgası (+ not). acknowledge=false → onayı kaldır. Denetime yazılır. */
    @PostMapping("/user-activity/anomalies/{auditId}/ack")
    public ResponseEntity<Map<String, Object>> ackAnomaly(@PathVariable long auditId,
                                                          @RequestBody(required = false) Map<String, Object> body,
                                                          HttpSession session) {
        requireSystemRead(session);
        permissionService.require(session, "system_health.read", "view");
        boolean ack = body == null || body.get("acknowledge") == null || Boolean.parseBoolean(String.valueOf(body.get("acknowledge")));
        String note = body != null && body.get("note") != null ? String.valueOf(body.get("note")) : null;
        String actor = String.valueOf(session.getAttribute("username"));
        Map<String, Object> stamp = userActivityService.acknowledgeAnomaly(auditId, actor, note, ack);
        auditService.recordAction("LOGIN_ANOMALY_ACK", session, "AUDIT_LOG", String.valueOf(auditId),
                (ack ? "acknowledged" : "cleared") + (note != null && !note.isBlank() ? ": " + note : ""), null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("audit_id", auditId); out.put("acknowledged", ack); out.put("ack", stamp);
        return ok(out);
    }

    /** Admin: bir kullanıcının aktif oturumunu uzaktan sonlandır (kick) + remember-me token'larını iptal.
     *  #10: isteğe bağlı gerekçe denetim satırına yazılır; kendi oturumunu kapatma reddedilir. */
    @PostMapping("/terminate-session")
    public ResponseEntity<Map<String, Object>> terminateSession(
            @RequestBody Map<String, String> body, HttpSession session) {
        requireAdmin(session);   // sistem-geneli yıkıcı işlem → admin-only (defense-in-depth)
        permissionService.require(session, "system_health.terminate", "execute"); // dedike + sensitive (matriste görünür)
        String username = body != null ? body.get("username") : null;
        if (username == null || username.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", "username required", "timestamp", now()));
        }
        String self = String.valueOf(session.getAttribute("username"));
        if (self.equalsIgnoreCase(username.trim())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", "cannot terminate own session", "timestamp", now()));
        }
        String reason = body.get("reason");
        userService.terminateActiveSession(username);
        rememberMeService.invalidateAllForUser(username);
        auditService.recordAction("SESSION_TERMINATE", session, "USER", username,
                username + (reason != null && !reason.isBlank() ? " — " + reason.trim() : ""), null);
        return ok(Map.of("username", username));
    }

    /** Admin: haftalık erişilebilirlik raporunu ŞİMDİ tetikle (Pazartesi'yi beklemeden; geçen tam hafta penceresi).
     *  Elle koşu ({@code sendWeeklyReports(true)}, 2026-10-21 çok pod MP-40): yalnız bu hafta HENÜZ gönderilmemiş takımlara
     *  gider (SENT atlanır; FAILED / alıcı yok / e-posta kanalı kapalı yeniden denenir) ve bayat SENDING'i (pod gönderirken
     *  öldü) devralır. Eskiden "force" idi, her takıma yeniden gönderirdi; bilinçli yeniden gönderim = Ayarlar'daki test
     *  gönderimi (takım adresine). */
    @PostMapping("/weekly-availability/run")
    public ResponseEntity<Map<String, Object>> runWeeklyAvailability(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        var result = weeklyAvailabilityReportService.sendWeeklyReports(true);
        // Sonuc yazilir: "rapor kosuldu" tek basina, kac takima gitti / gonderim tuttu mu
        // sorularini cevaplamiyordu.
        auditService.recordAction("WEEKLY_AVAILABILITY_RUN", session, "REPORT", "weekly-availability",
                com.sitemonitor.service.AuditDetail.of("result", result, "trigger", "manual"), null);
        return ok(Map.of("data", result));
    }

    /** Admin: haftalık erişilebilirlik durum kartı (genel anahtar + cron + raporlanan hafta + mail kitlesi). */
    @GetMapping("/weekly-availability/status")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilityStatus(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");   // peer uçlarla tutarlı (admin-only)
        var data = weeklyAvailabilityReportService.status();
        return ok(Map.of("data", data));
    }

    /** Admin: bir takımın geçen haftalık raporunu GÖNDERMEDEN önizle (executive HTML + çözülmüş alıcılar). */
    @GetMapping("/weekly-availability/preview")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilityPreview(
            @RequestParam Long teamId,
            @RequestParam(required = false) Integer weekOffset, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        try {
            var data = weeklyAvailabilityReportService.preview(teamId, weekOffset);
            return ok(Map.of("data", data));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", e.getMessage(), "timestamp", now()));
        }
    }

    /**
     * Admin: haftalık kesinti PDF'ini GÖNDERMEDEN indir — mail ekinin birebir aynısı.
     *
     * <p>Yetki HTML önizlemesiyle AYNI ({@code system_health.actions}); PDF farklı bir kapı
     * olmamalı. Takım kapsamı servis katmanında zaten uygulanır.
     */
    @GetMapping("/weekly-availability/outage-pdf")
    public ResponseEntity<byte[]> weeklyOutagePdf(
            @RequestParam Long teamId,
            @RequestParam(required = false) Integer weekOffset, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        try {
            byte[] pdf = weeklyAvailabilityReportService.outagePdf(teamId, weekOffset);
            if (pdf.length == 0) {
                // Üretim düştü (loglandı). Bozuk/0 baytlık bir dosya indirtmektense açıkça hata dön.
                return ResponseEntity.status(503).build();
            }
            String fileName = weeklyAvailabilityReportService.outagePdfFileName(teamId, weekOffset);
            return ResponseEntity.ok()
                    .header("Content-Type", "application/pdf")
                    .header("Content-Disposition", "attachment; filename=\"" + fileName + "\"")
                    .body(pdf);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    /** Admin: seçilen takımın raporunu yalnız verilen test adresine gönder (toplu gönderim DEĞİL). */
    @PostMapping("/weekly-availability/send-test")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilitySendTest(
            @RequestBody Map<String, Object> body, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        Object teamIdRaw = body != null ? body.get("teamId") : null;
        String email = body != null && body.get("email") != null ? body.get("email").toString().trim() : "";
        // ReDoS (2026-10-09): uzunluk DÜZENLİ İFADEDEN ÖNCE — kalıp uzun girdide karesel geri izler.
        if (teamIdRaw == null || email.isBlank() || email.length() > 254
                || !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", "teamId ve geçerli email gerekli", "timestamp", now()));
        }
        Long teamId = Long.valueOf(teamIdRaw.toString());
        try {
            String status = weeklyAvailabilityReportService.sendTest(teamId, email);
            // Başarı = posta GİTTİ ya da teslim kuyruğunda (UIA-C2): kanal kapalı (SKIPPED_DISABLED) / alıcı pasif (SKIPPED: …)
            // eskiden "başarılı" sayılıyor, ekran "test raporu gönderildi" diyordu.
            boolean ok = com.sitemonitor.service.report.CertificateInventoryReportService.delivered(status);
            auditService.recordAction("WEEKLY_AVAILABILITY_TEST", session, "REPORT", String.valueOf(teamId),
                    "test → " + email, null);
            return ResponseEntity.ok(Map.of("success", ok, "data", Map.of("status", status == null ? "" : status),
                    "message", status == null ? "" : status, "timestamp", now()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", e.getMessage(), "timestamp", now()));
        }
    }

    /** Admin: arşivlenmiş giden haftalık erişilebilirlik mailleri (geçmişe dönük inceleme). */
    @GetMapping("/weekly-availability/history")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilityHistory(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "false") boolean includeTest,
            HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        var data = weeklyAvailabilityReportService.history(limit, includeTest);
        return ok(Map.of("data", data));
    }

    /** Admin: tek bir arşiv kaydının tam içeriği (saklanan HTML — önizleme modal'ında gösterilir). */
    @GetMapping("/weekly-availability/history/{id}")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilityHistoryItem(
            @PathVariable Long id, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        try {
            var data = weeklyAvailabilityReportService.historyItem(id);
            return ok(Map.of("data", data));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", e.getMessage(), "timestamp", now()));
        }
    }

    /** Admin: haftalık erişilebilirlik e-postasını genel olarak aç/kapa (duraklat). */
    @PutMapping("/weekly-availability/enabled")
    public ResponseEntity<Map<String, Object>> weeklyAvailabilitySetEnabled(
            @RequestBody Map<String, Object> body, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        boolean enabled = body != null && Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        String actor = session != null ? (String) session.getAttribute("username") : null;
        weeklyAvailabilityReportService.setEnabled(enabled, actor != null ? actor : "admin");
        auditService.recordAction("WEEKLY_AVAILABILITY_TOGGLE", session, "REPORT", "weekly-availability",
                enabled ? "enabled" : "disabled", null);
        return ok(Map.of("data", Map.of("enabled", enabled)));
    }

    // ── Aylık sertifika envanteri raporu ──────────────────────────────────────
    // Yetki: haftalık erişilebilirlik uçlarıyla AYNI (requireAdmin + system_health.actions).
    // Yeni bir izin anahtarı eklenmedi — PermissionCatalog'da anahtar eklemek mevcut grant'leri
    // yeniden seed'lemediği için ayrı bir anahtar sessizce "kimsede yok" durumuna düşerdi.

    /** Admin: aylık envanter raporu durum kartı (aç/kapa, alıcılar, sonraki çalışma, son gönderim). */
    @GetMapping("/cert-inventory-report/status")
    public ResponseEntity<Map<String, Object>> certInventoryStatus(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        return ok(Map.of("data", certificateInventoryReportService.status()));
    }

    /** Admin: raporu GÖNDERMEDEN önizle (gönderimle aynı üreticiden HTML). */
    @GetMapping("/cert-inventory-report/preview")
    public ResponseEntity<Map<String, Object>> certInventoryPreview(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        return ok(Map.of("data", Map.of("html", certificateInventoryReportService.preview())));
    }

    /** Admin: raporu ŞİMDİ gönder (son cumayı beklemeden). force=true → idempotency atlanır. */
    @PostMapping("/cert-inventory-report/run")
    public ResponseEntity<Map<String, Object>> certInventoryRun(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        var result = certificateInventoryReportService.sendMonthlyReport(true);
        String outcome = com.sitemonitor.service.report.CertificateInventoryReportService.historyStatus(result.status());
        auditService.recordAction("CERT_INVENTORY_REPORT_RUN", session, "REPORT", "cert-inventory-report",
                result.rows() + " kayıt · " + result.findings() + " bulgu · " + outcome, null);
        // Gerçek sonuç (K9): ham posta durumu (status) + indirgenmiş sonuç (outcome: SENT / QUEUED / SKIPPED / FAILED /
        // NO_RECIPIENT). Ekran başarıyı yalnız SENT'ten türetir.
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", result.status());
        data.put("outcome", outcome);
        data.put("rows", result.rows());
        data.put("findings", result.findings());
        data.put("to", result.to());
        data.put("subject", result.subject());
        return ok(Map.of("data", data));
    }

    /** Admin: raporu yalnız verilen test adresine gönder (aylık idempotency kaydı YAZILMAZ). */
    @PostMapping("/cert-inventory-report/send-test")
    public ResponseEntity<Map<String, Object>> certInventorySendTest(
            @RequestBody Map<String, Object> body, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        String email = body != null && body.get("email") != null ? body.get("email").toString().trim() : "";
        if (email.length() > 254 || !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {   // ReDoS: önce uzunluk
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false, "error", "Geçerli bir e-posta adresi gerekli", "timestamp", now()));
        }
        var result = certificateInventoryReportService.sendTest(email);
        // UIA-C2 / K9: yalnız SENT ya da teslim kuyruğu (QUEUED…) başarıdır — SKIPPED (kanal kapalı, alıcı pasif) değil.
        boolean okStatus = com.sitemonitor.service.report.CertificateInventoryReportService.delivered(result.status());
        auditService.recordAction("CERT_INVENTORY_REPORT_TEST", session, "REPORT", "cert-inventory-report",
                "test → " + email, null);
        return ResponseEntity.ok(Map.of("success", okStatus, "data", result,
                "message", result.status() == null ? "" : result.status(), "timestamp", now()));
    }

    /** Admin: aylık gönderim arşivi (yıl/ay, durum, kayıt ve bulgu sayısı). */
    @GetMapping("/cert-inventory-report/history")
    public ResponseEntity<Map<String, Object>> certInventoryHistory(
            @RequestParam(defaultValue = "24") int limit, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        return ok(Map.of("data", certificateInventoryReportService.history(limit)));
    }

    /** Admin: aylık raporu aç/kapa ve alıcıları güncelle. */
    @PutMapping("/cert-inventory-report/settings")
    public ResponseEntity<Map<String, Object>> certInventorySaveSettings(
            @RequestBody Map<String, Object> body, HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "system_health.actions", "execute");
        String actor = session != null ? (String) session.getAttribute("username") : null;
        String who = actor != null ? actor : "admin";

        Map<String, String> values = new java.util.LinkedHashMap<>();
        if (body != null && body.containsKey("enabled")) {
            values.put(com.sitemonitor.service.report.CertificateInventoryReportService.ENABLED_KEY,
                    String.valueOf(Boolean.parseBoolean(String.valueOf(body.get("enabled")))));
        }
        // "recipients" artık EK adreslerdir — asıl alıcılar sertifika sahibi takımlardan türetilir.
        if (body != null && body.containsKey("recipients")) {
            values.put(com.sitemonitor.service.report.CertificateInventoryReportService.EXTRA_TO_KEY,
                    String.valueOf(body.get("recipients")).trim());
        }
        if (body != null && body.containsKey("cc")) {
            values.put(com.sitemonitor.service.report.CertificateInventoryReportService.CC_KEY,
                    String.valueOf(body.get("cc")).trim());
        }
        // Zamanlama ayrı yoldan kaydedilir: geçersiz cron reddedilmeli (sessizce hiç çalışmayan
        // bir tetikleyici, aylarca fark edilmeyen bir arıza olurdu).
        if (body != null && body.containsKey("cron")) {
            try {
                certificateInventoryReportService.setCron(String.valueOf(body.get("cron")), who);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false, "error", e.getMessage(), "timestamp", now()));
            }
        }
        if (!values.isEmpty()) appSettingsService.save(Map.of("values", values), who);
        auditService.recordAction("CERT_INVENTORY_REPORT_SETTINGS", session, "REPORT", "cert-inventory-report",
                String.join(", ", values.keySet()), null);
        return ok(Map.of("data", certificateInventoryReportService.status()));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void requireAdmin(HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException("Admin access required");
        }
    }

    /** Salt-okuma izleme: global admin veya AUDIT (System Health sekmesini gören kitle). */
    private void requireSystemRead(HttpSession session) {
        String role = session != null ? (String) session.getAttribute("systemRole") : null;
        if (!SessionScope.isGlobalAdmin(session) && !"AUDIT".equals(role)) {
            throw new SecurityException("Admin or audit access required");
        }
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        Map<String, Object> response = new LinkedHashMap<>(body);
        response.put("success", true);
        response.put("timestamp", now());
        return ResponseEntity.ok(response);
    }

    private String now() {
        return ISO.format(Instant.now());
    }
}
