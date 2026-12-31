package com.sitemonitor.controller;

import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.CheckHistoryService;
import com.sitemonitor.service.CheckHistoryService.CsvColumn;
import com.sitemonitor.service.DnsCheckerService;
import com.sitemonitor.service.DomainLiveLookupLimiter;
import com.sitemonitor.service.ActivityLogService;
import com.sitemonitor.service.AuditDiff;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.PageSpeedCheckerService;
import com.sitemonitor.service.DomainExpiryReminderService;
import com.sitemonitor.service.PortCheckerService;
import com.sitemonitor.service.KeywordCheckerService;
import com.sitemonitor.service.PingCheckerService;
import com.sitemonitor.service.HttpCheckerService;
import com.sitemonitor.service.DomainCheckerService;
import com.sitemonitor.service.PublicSuffixService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.MonitoringOutageService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.MonitoringGroupService;
import com.sitemonitor.service.dbquery.DbConnectionProfileService;
import com.sitemonitor.service.dbquery.DbQueryCheckerService;
import com.sitemonitor.service.dbquery.DbQueryEvaluator;
import com.sitemonitor.service.dbquery.DbQueryRules;
import com.sitemonitor.service.dbquery.DbQueryRunner;
import com.sitemonitor.service.dbquery.DbQuerySchedule;
import com.sitemonitor.service.dbquery.DbQuerySqlGuard;
import com.sitemonitor.service.dbquery.DbType;
import com.sitemonitor.service.http.HttpRequestOptions;
import com.sitemonitor.service.http.HttpRequestRules;
import com.sitemonitor.util.MonitorUrls;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import org.springframework.data.domain.PageRequest;

import java.util.*;
import java.util.stream.Collectors;
import java.util.Optional;

@Slf4j
@RestController
@RequestMapping("/api/monitoring")
@RequiredArgsConstructor
public class MonitoringController {

    /** Kurum saat dilimi — "bugün" kararları (vade gecikmesi vb.) burada verilir.
     *  Kardeş yüzeyler RenewalForecastService/CertificateCardExtrasService ile aynı. */
    private static final java.time.ZoneId ORG_ZONE = java.time.ZoneId.of("Europe/Istanbul");

    /** Ekip üyesi kapsamı (Monitor Changes, 2026-09-25). Opsiyonel: @WebMvcTest bağlamlarında depo yok —
     *  yokken kapsam yalnız takım koşuluna düşer (TeamActorScope.ofTeams). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.AppUserRepository appUserRepo;

    private final LatestCheckRepository latestCheckRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final CertificateCheckRepository certCheckRepo;
    private final UptimeCheckRepository uptimeCheckRepo;
    private final MonitoringGroupService monitoringGroupService;

    private final PortMonitorRepository portMonitorRepo;
    private final PortCheckRepository portCheckRepo;
    private final PortCheckerService portChecker;

    private final DnsMonitorRepository dnsMonitorRepo;
    private final DnsRecordRepository dnsRecordRepo;
    private final DnsCheckerService dnsChecker;

    private final KeywordMonitorRepository keywordMonitorRepo;
    /** Keyword özel başlıklarının şifreli kaynağı (O7) — düz değer hiçbir yüzeye çıkmaz. */
    private final com.sitemonitor.service.KeywordHeaderSecrets keywordHeaderSecrets;
    private final KeywordResultRepository keywordResultRepo;
    private final KeywordCheckerService keywordChecker;

    private final PingMonitorRepository pingMonitorRepo;
    private final PingCheckRepository pingCheckRepo;
    private final PingCheckerService pingChecker;

    private final HttpMonitorRepository httpMonitorRepo;
    private final HttpCheckRepository httpCheckRepo;
    private final HttpCheckerService httpChecker;

    private final DomainMonitorRepository domainMonitorRepo;
    private final DomainCheckRepository domainCheckRepo;
    /** Hatırlatma izleri (2026-09-22) — alan enjeksiyonu: @WebMvcTest bağlamında mock'lanmadan da yüklensin (schedulerService deseni). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainExpiryReminderRepository domainReminderRepo;
    /** Takım etiket kataloğu (2026-09-22) — aynı isteğe bağlı enjeksiyon deseni. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.MonitoringTagService monitoringTags;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DomainExpiryReminderService domainReminders;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.DomainRenewalPlanService domainRenewalPlans;   // yenileme planı (2026-09-22, H)
    /** Kayıt alanı kapsama önbelleği (2026-12-03, S1 inceleme L11): alan adı izlemesi yazımından sonra düşürülür. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.RegistrableCoverageService registrableCoverage;
    /**
     * Açık alarmın anahtar taşıması HEDEFLİ (2026-10-23, çok pod R2b · F) — isteğe bağlı: @WebMvcTest diliminde yoktur ve
     * yol bugünküyle aynıdır ({@link #rekeyOpenAlarm}).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.AlertEventFieldWriter alertFieldWriter;

    /** SSH kuantum denetimi (2026-12-24, kuantum geçişi paket K-B) — isteğe bağlı: @WebMvcTest diliminde yoktur (503). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.crypto.SshPqService sshPq;

    /**
     * Sentetik izlemenin adı değişince açık alarmının anahtarı ({@code domain} = ad) yeni ada taşınır — R2b · F'den beri yalnız
     * {@code domain} kolonu, yalnız alarm hâlâ AÇIKSA: okunan alarm bütünüyle kaydedilirdi; okumadan sonra kapanmış alarm
     * ({@code resolved = false} geri yazılarak) yeniden açılır, arada yazılmış onay / damga geri alınırdı. Okunan varlık
     * değiştirilmez. Yazıcı yokken eski yol.
     */
    private void rekeyOpenAlarm(com.sitemonitor.model.AlertEvent a, String newKey) {
        com.sitemonitor.service.AlertEventFieldWriter w = alertFieldWriter;
        if (w == null || a.getId() == null || newKey == null) {
            a.setDomain(newKey);
            alertEventRepo.save(a);
            return;
        }
        w.writeValues(a.getId(), Map.of("domain", newKey), true);
    }
    private final DomainCheckerService domainChecker;
    private final PublicSuffixService publicSuffixService;
    private final ActivityLogService activityLog;   // birleşik aktivite akışı (yaşam döngüsü olayları, best-effort)
    private final AuditService auditService;         // denetim (kim ne yaptı) — kurcalanamaz kayıt
    private final MonitorHistoryService monitorHistory;   // ürün-görünür değişiklik geçmişi (audit'in YANINA yazar)
    private final com.sitemonitor.repository.MonitorChangeLogRepository changeLogRepo;

    /**
     * Kullanıcının yazdığı opsiyonel "değişiklik nedeni" — yalnız geçmiş satırına girer, monitörü
     * DEĞİŞTİRMEZ. Zorunlu değildir; boşsa zaman çizelgesinde hiç gösterilmez.
     */
    private static String changeNote(Map<String, Object> body) {
        Object v = body == null ? null : body.get("changeNote");
        String s = v == null ? null : v.toString().trim();
        return s == null || s.isEmpty() ? null : s;
    }

    /**
     * Yapılandırma değişikliğini Activity akışına da düşer ({@code CONFIG_CHANGED}).
     *
     * <p>Neden iki yere yazıyoruz: Activity akışı "bu monitörde ne oldu" sorusunun TEK zaman
     * çizelgesi — kontroller, alarmlar ve yaşam döngüsü orada yan yana duruyor. Ayar değişikliği
     * orada görünmezse "sabah 9'da alarm başladı" ile "8:55'te eşik değişti" arasındaki bağ
     * kurulamaz. Satır yalnız ÖZET taşır; tam eski→yeni farkı değişiklik geçmişindedir.
     *
     * <p>Geçmiş satırı yazılmadıysa (hiçbir alan değişmemiş) burada da olay üretilmez.
     */
    private void noteConfigChanged(com.sitemonitor.model.MonitorChangeLog row, String activityType,
                                   String target, HttpSession session) {
        if (row == null || !MonitorHistoryService.UPDATE.equals(row.getEventType())) return;
        var fields = MonitorHistoryService.changedFields(row.getChanges());
        if (fields.isEmpty()) return;
        // 2026-11-05 (aktivite zenginleştirmesi C): satır değişiklik kaydının seq'ini taşır (ayrıntı sayfası alan bazlı farkı
        // var olan change ucundan okur); active değiştiyse EK olarak PAUSED / RESUMED satırı.
        activityLog.recordConfigChange(activityType, row.getResourceId(), row.getResourceName(), target,
                row.getTeamId(), actor(session), String.join(", ", fields), row.getSeq(), row.getChanges());
    }

    /**
     * Aktivite satırının hedefi — türün kontrol / yaşam döngüsü satırlarıyla AYNI biçim (port {@code host:port}, DNS
     * {@code alan tür}, URL'li türler URL, ping host, alan adı, sentetik / sorgu izlemesi ad). Geri yükleme satırı izleme
     * adını hedef yazıyordu: arama, host gruplaması ve kök neden yanlış hedefe bağlıyordu (aktivite inceleme D12).
     */
    static String activityTargetOf(Object entity) {
        return switch (entity) {
            case PortMonitor m -> m.getHost() + ":" + m.getPort();
            case DnsMonitor m -> m.getDomain() + " " + m.getRecordType();
            case KeywordMonitor m -> m.getUrl();
            case HttpMonitor m -> m.getUrl();
            case PageMonitor m -> m.getUrl();
            case PageSpeedMonitor m -> m.getUrl();
            case DomainMonitor m -> m.getDomain();
            case PingMonitor m -> m.getHost();
            case ScriptedMonitor m -> m.getName();
            case DbQueryMonitor m -> m.getName();
            case HeartbeatMonitor m -> m.getName();
            case null, default -> null;
        };
    }

    /** Değişiklik geçmişi satırının seq bağı (yazılmadıysa null). */
    private static ActivityLogService.Refs changeRefs(com.sitemonitor.model.MonitorChangeLog row) {
        return row == null || row.getSeq() == null ? null : ActivityLogService.Refs.change(row.getSeq());
    }

    /** İzleme güncellemelerinde before/after diff için snapshot alınacak alanlar (tür-üstü superset; olmayan getter → null, gürültü yaratmaz). */
    private static final String[] MON_FIELDS = {
        "name", "host", "port", "url", "domain", "recordType", "keyword", "expectedValue", "expect",
        "expectedStatus", "method", "matchOperator", "matchCount", "active", "teamId", "groupName", "tags", "alertLevel",
        "intervalSeconds", "timeoutMs", "warningDays", "criticalDays", "protocol", "verifySsl", "followRedirects", "useProxy",
        "mode", "crawlDepth", "crawlMaxPages", "excludePatterns", "slowResourceMs", "alertThirdParty", "alertMixedContent", "alertTimeout", "minBrokenResources", "resourceConcurrency",
        "notificationGroupId", "nocNotify", "nocGroupIds",
        "transferLockAlert", "blacklistEnabled", "changeAlert", "notifyEmail", "notifyWebhook", "renewalPlannedAt", "renewalPlannedNote",
        // Teyit/kurtarma ayarlari: 6 noktanin 5'inde vardi (patch, create, update, gosterim, form)
        // ama DIFF'te yoktu. Yalniz bu alanlari degistiren bir duzenleme AuditDiff'te bos donuyor,
        // noteConfigChanged erken cikiyor ve denetim kaydi / izleme gecmisi / aktivite akisi
        // HICBIR iz tasimiyordu.
        "confirmAttempts", "confirmIntervalSeconds", "recoveryChecks", "recoveryIntervalSeconds",
        // Kimlik alani degisince envanter bagi kopar (bkz. detachIfIdentityChanged) — bu, kullaniciya
        // gorunen bir davranis degisikligi oldugu icin audit ve degisiklik gecmisinde de yer almali.
        "standalone"
    };

    /**
     * Monitorun bildirim grubu alani (null = takim varsayilani -> Team.email).
     *
     * <p>Iki kural burada birlesiyor:
     * <ul>
     *   <li><b>Sahiplik:</b> baska takimin grubu SECILEMEZ. Kabul edilseydi bir takim, bir
     *       monitoru digerinin nobetci listesine yonlendirebilirdi -- hem yanlis yonlendirme
     *       hem de o takimin adres listesini dolayli ogrenme yolu.</li>
     *   <li><b>Takim degisimi:</b> monitor baska takima tasinirsa gruba DOKUNULMAZSA damga eski
     *       takimda kalirdi ve alarmlar artik ilgisiz bir ekibe giderdi. Govdede grup gelmediyse
     *       mevcut deger takimla uyumlulugu acisindan SUZULUR; uymuyorsa null'a duser (takim
     *       varsayilani), sessiz bir yanlis yonlendirme yerine.</li>
     * </ul>
     */
    /*
     * ÇAĞRI SIRASI ZORUNLU: bu metot NİHAİ takımla çağrılmalıdır.
     *
     * Dört create ucunda (keyword/http/domain/ping) çağrı `m.setTeamId(teamId)`'den ÖNCE
     * geliyordu; `m` yeni nesne olduğu için `m.getTeamId()` null'dı, `ownedByTeam` daima false
     * kalıyordu ve aşağıdaki "başka takımın grubu" dalı fırlıyordu. Sonuç: bildirim grubu SEÇEREK
     * izleme oluşturmak her seferinde 400 veriyordu — üstelik mesaj gerçek dışıydı, grup
     * kullanıcının kendi takımınındı. Diğer beş tür doğru sıradaydı.
     *
     * Dokuz update ucunda ise çağrı `resolveTeamChange`'den ÖNCEydi: grup ESKİ takıma göre
     * doğrulanıp izleme sonra yeni takıma taşınıyordu, yani {teamId: B, group: A'nın grubu} tek
     * istekte kabul ediliyordu — tam da aşağıdaki yorumun yasakladığı şey.
     *
     * Kapı: NotificationGroupOrderingTest kaynağı tarar; her iki satırı da içeren bir metotta
     * setTeamId önce gelmezse kırılır.
     */
    private Long applyNotificationGroup(Map<String, Object> body, Long teamId, Long current) {
        boolean supplied = body != null && body.containsKey("notificationGroupId");
        Object raw = supplied ? body.get("notificationGroupId") : null;
        Long requested = supplied
                ? (raw instanceof Number n2 ? n2.longValue() : null)
                : current;
        if (requested == null) return null;
        var g = notificationGroupRepo.findById(requested).orElse(null);
        boolean ownedByTeam = g != null && teamId != null && teamId.equals(g.getTeamId());

        if (ownedByTeam && Boolean.TRUE.equals(g.getActive())) return requested;

        // BASKA TAKIMIN grubu: gercek bir hata -- acikca reddet. Kabul edilseydi bir takim, bir
        // monitoru digerinin nobetci listesine yonlendirebilirdi.
        //
        // Grup HIC YOKSA (g == null) reddetmiyoruz: gruplar artik KALICI siliniyor, dolayisiyla
        // "form acikken grup silindi" normal bir yaris hali. Kullaniciya 400 vermek, silinen
        // grubu tasiyan monitorun butun duzenlemelerini kilitlerdi.
        if (supplied && g != null && !ownedByTeam) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t("Seçilen bildirim grubu bu takıma ait değil — izlemenin takımına ait bir grup seçin.",
                    "The selected notification group does not belong to this team — choose a group of the monitor team."));
        }

        // KENDI takiminin SILINMIS grubu: kullanici hatasi degil, normal yasam dongusu. Grup
        // silindiginde onu kullanan monitorler kaliyor ve formda "(silinmis)" rozetiyle gorunuyor.
        // Burada 400 firlatmak, grubu silen kisinin o monitorlerin BUTUN duzenlemelerini
        // kilitlemesi olurdu (interval degistirmek bile imkansizlasirdi). Zarifce zincirin
        // kalanina duseriz: takim varsayilani -> Team.email.
        log.info("Bildirim grubu {} artik gecerli degil (takim {}) - izleme takim varsayilanina dusuruldu",
                requested, teamId);
        return null;
    }

    /** 7/24 İzleme Ekibi (NOC) alanları (2026-09-27) — isteğe bağlı: @WebMvcTest bağlamında yokken yalnız biçim doğrulanır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocMonitorService nocMonitors;

    /**
     * 7/24 alanlarını (camelCase {@code nocNotify}, {@code nocGroupIds}) izlemeye uygular — on türün TEK yolu
     * ({@code NocMonitorService.applyFromBody}). Gövdede OLMAYAN anahtar yazılmaz: alanı bilmeyen bir istemcinin
     * düzenlemesi 7/24 bildirimini sessizce kapatmasın. Var olmayan grup kimliği sessizce düşer (form açıkken
     * silinmiş grup — normal yarış; bildirim grubundaki silinmiş-grup kuralıyla aynı gerekçe).
     */
    private void applyNoc(Map<String, Object> body, com.sitemonitor.model.NocTarget m) {
        com.sitemonitor.service.noc.NocMonitorService.applyFromBody(m, body, nocMonitors);
    }

    private final TeamRepository teamRepo;
    /** Monitore secilen bildirim grubunun sahipligini dogrulamak icin (baska takimin grubu REDDEDILIR). */
    private final com.sitemonitor.repository.NotificationGroupRepository notificationGroupRepo;
    private final AlertEventRepository alertEventRepo;

    /** domain/host → sorumlu takım adı (izleme ekranlarında takım gösterimi/filtresi). */
    private final CertificateService certificateService;
    private final PermissionService permissionService;
    private final EscalationService escalationService;
    private final AppSettingsService appSettings;
    /** Saklama süreleri tek kaynaktan (RetentionCatalog) — history kırpması onunla senkron. */
    private final com.sitemonitor.service.retention.RetentionService retentionService;
    /** Dinamik taban çizgisi yapılandırması (2026-11-12) — isteğe bağlı: bean yoksa (dilim testleri) uçlar 501 döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.baseline.BaselineConfigService baselineConfigService;
    /** Canlı teyit durumu ("Teyit denemesi X/N") — detay modalı 30sn'de bir poll eder. */
    private final MonitoringOutageService monitoringOutageService;

    /** Manuel domain "Şimdi Kontrol Et" sonrası alarm değerlendirmesi için (sweep ile aynı mantık).
     *  @Lazy: SchedulerService ağır bean; olası wiring döngüsünü kır (ExtendedHealthService ile aynı desen). */
    @org.springframework.context.annotation.Lazy
    @org.springframework.beans.factory.annotation.Autowired
    private SchedulerService schedulerService;

    /**
     * Bağımsız Port/DNS izlemesinin KALICI silinmesi (2026-10-07, kullanıcı kararı) — isteğe bağlı: dilimli test bağlamında
     * bean yoksa standalone silme 500 verir; üretimde her zaman vardır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.PermanentDeletionService permanentDeletion;

    private com.sitemonitor.service.PermanentDeletionService requireDeletion() {
        if (permanentDeletion == null) throw new IllegalStateException("PermanentDeletionService yok");
        return permanentDeletion;
    }

    /** Sayfa-bütünlüğü (9. tür) — @RequiredArgsConstructor'ı büyütmemek için alan enjeksiyonu (schedulerService deseni). */
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageMonitorRepository pageMonitorRepo;
    /** Sayfa Bütünlüğü kaynak analizi (2026-10-31) — izleme silinince taramaları da silinir; dilim testlerinde yok. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.page.scan.PageResourceScanService pageResourceScans;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageCheckRepository pageCheckRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageResourceIssueRepository pageResourceIssueRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.PageCheckerService pageChecker;
    /** Sayfa Hızı — aynı desen (alan enjeksiyonu). */
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageSpeedCheckRepository pageSpeedCheckRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.PageSpeedResourceRepository pageSpeedResourceRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.PageSpeedCheckerService pageSpeedChecker;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.ScriptedMonitorRepository scriptedMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.ScriptedCheckRepository scriptedCheckRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.ScriptedCheckerService scriptedChecker;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.ProxySettings proxySettings;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.ProxyPolicyService proxyPolicy;   // HTTP/Keyword/Sayfa vekil kararı (2026-09-21)
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.SsrfGuard ssrfGuard;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.ScriptedScriptVersionRepository scriptedVersionRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.repository.ScriptedDraftRepository scriptedDraftRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.SecretCipher secretCipher;
    /**
     * Veritabanı Sorgu İzleme (11. tür, 2026-10-31) — İSTEĞE BAĞLI alan enjeksiyonu: @WebMvcTest dilimleri (motor servisleri
     * yüklenmez) bunları mock'lamadan da açılır; yokken dbquery uçları 503 {@code DBQUERY_UNAVAILABLE} döner.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbQueryMonitorRepository dbQueryMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbQueryCheckRepository dbQueryCheckRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbQueryAlertRowsRepository dbQueryAlertRowsRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.DbQueryAlertRowsService dbQueryAlertRowsService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbConnectionProfileRepository dbConnectionRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbQueryCheckerService dbQueryChecker;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendar;
    /** V-A bağlantı koruması (kimlik doğrulama devresi + günlük sınır); yokken (dilimli testler) ön kontrol yapılmaz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.DbConnectionGuard dbConnectionGuard;
    /** "Sorguyu dene" + "Maliyeti denetle" saatlik KÜME sayacı (inceleme 2026-10-31, K3) — dilimli testlerde yok (sınır yok). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.DbQueryTestQuota dbQueryTestQuota;
    /** Kontrol Geçmişi v2 ortak motoru (sayfalı aralık + filtre + histogram + alarm eşleme + CSV). */
    @org.springframework.beans.factory.annotation.Autowired
    private com.sitemonitor.service.CheckHistoryService checkHistoryService;

    /** Manuel sayfa-kontrol tetikleri için per-monitör cooldown zamanı (H1c rate-limit; in-memory, monitör sayısıyla sınırlı). */
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> pageManualTriggerAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> scriptedManualTriggerAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> pageSpeedManualTriggerAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** "Şimdi Dene" bekleme damgası — OTURUM niteliğinde tutulur (harita tutmak sızıntı olurdu). */
    private static final String PAGESPEED_TEST_AT = "pagespeedTestAt";

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    // ── Helpers ──────────────────────────────────────────────────────────────

    private ResponseEntity<Map<String, Object>> ok(Object data) {
        return ResponseEntity.ok(Map.of("success", true, "data", data, "timestamp", ISO.format(Instant.now())));
    }

    /** Yeni monitör formları için per-tip VARSAYILAN kontrol aralığı (sn) + request timeout (ms).
     *  Genel Ayarlar → Kontrol Sıklığı'ndan canlı ayarlanır; create-modal'lar bunu ön-doldurur. */
    @GetMapping("/defaults")
    public ResponseEntity<Map<String, Object>> monitorDefaults(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        return ok(Map.of(
            "ping",    Map.of("intervalSeconds", appSettings.getInt("site.monitor.ping.default-interval-seconds", 60),
                              "timeoutMs",        appSettings.getInt("site.monitor.ping.default-timeout-ms", 5000)),
            "keyword", Map.of("intervalSeconds", appSettings.getInt("site.monitor.keyword.default-interval-seconds", 60),
                              "timeoutMs",        appSettings.getInt("site.monitor.keyword.default-timeout-ms", 10000),
                              "slowThresholdMs",  appSettings.getInt("site.monitor.keyword.default-slow-ms", 3000),
                              "caseSensitive",    false),
            "port",    Map.of("intervalSeconds", appSettings.getInt("site.monitor.port.default-interval-seconds", 300),
                              "timeoutMs",        appSettings.getInt("site.monitor.port.default-timeout-ms", 5000),
                              "slowThresholdMs",  appSettings.getInt("site.monitor.port.default-slow-ms", 3000)),
            "dns",     Map.of("intervalSeconds", appSettings.getInt("site.monitor.dns.default-interval-seconds", 300)),
            "http",    Map.of("intervalSeconds", appSettings.getInt("site.monitor.http.default-interval-seconds", 300),
                              "timeoutMs",        appSettings.getInt("site.monitor.http.default-timeout-ms", 10000)),
            "domain",  Map.of("intervalSeconds", appSettings.getInt("site.monitor.domain.default-interval-seconds", 86400),
                              "warningDays",      appSettings.getInt("site.monitor.domain.default-warning-days", 30),
                              "criticalDays",     appSettings.getInt("site.monitor.domain.default-critical-days", 7),
                              "thresholds",       appSettings.getString("site.monitor.domain.default-thresholds", "60,30,14,7,3,1")),
            "page",    Map.of("intervalSeconds",     appSettings.getInt("site.monitor.page.default-interval-seconds", 300),
                              "timeoutMs",           appSettings.getInt("site.monitor.page.default-timeout-ms", 4000),
                              "slowResourceMs",      appSettings.getInt("site.monitor.page.default-slow-ms", 2000),
                              "resourceConcurrency", appSettings.getInt("site.monitor.page.resource-concurrency", 5),
                              "crawlDepth",          appSettings.getInt("site.monitor.page.default-crawl-depth", 2),
                              "crawlMaxPages",       appSettings.getInt("site.monitor.page.default-crawl-max-pages", 50)),
            "scripted", Map.of("intervalSeconds", appSettings.getInt("site.monitor.scripted.default-interval-seconds", 300),
                              "timeoutSeconds",   appSettings.getInt("site.monitor.scripted.default-timeout-seconds", 60)),
            "pagespeed", Map.of("intervalSeconds",     appSettings.getInt("site.monitor.pagespeed.default-interval-seconds", 1800),
                              "timeoutMs",           appSettings.getInt("site.monitor.pagespeed.default-timeout-ms", 10000),
                              "resourceConcurrency", appSettings.getInt("site.monitor.pagespeed.resource-concurrency", 5),
                              // Aralık tabanı: form bunun altına inemez (sunucu da uygular).
                              "minIntervalSeconds",  com.sitemonitor.model.PageSpeedMonitor.MIN_INTERVAL_SECONDS),
            "dbquery", dbQueryDefaults()
        ));
    }

    /** Veritabanı sorgu izlemesi form varsayılanları ve tavanları (dbquery-api.md §1 — snake_case anahtarlar). */
    private Map<String, Object> dbQueryDefaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        int maxTimeout = Math.max(5, Math.min(120, appSettings.getInt("site.monitor.dbquery.max-timeout-seconds", 60)));
        int maxRows = Math.max(1, Math.min(5000, appSettings.getInt("site.monitor.dbquery.max-rows-cap", 5000)));
        m.put("interval_seconds", 300);
        m.put("query_timeout_seconds", Math.min(30, maxTimeout));
        m.put("max_rows", Math.min(1000, maxRows));
        m.put("confirm_attempts", 1);
        m.put("confirm_interval_seconds", 30);
        m.put("recovery_checks", 1);
        m.put("recovery_interval_seconds", 60);
        m.put("max_timeout_seconds", maxTimeout);
        m.put("max_rows_cap", maxRows);
        m.put("min_interval_seconds", Math.max(60, Math.min(86_400, appSettings.getInt("site.monitor.dbquery.min-interval-seconds", 60))));
        m.put("mail_max_rows", Math.max(1, Math.min(50, appSettings.getInt("site.monitor.dbquery.mail-max-rows", 50))));
        m.put("mail_max_columns", Math.max(1, Math.min(20, appSettings.getInt("site.monitor.dbquery.mail-max-columns", 20))));
        m.put("plan_check_mode", appSettings.getString("site.monitor.dbquery.plan-check-mode", "WARN"));
        return m;
    }

    /** Write endpoints are admin-only — USER role gets a 403 via GlobalExceptionHandler. */
    private void requireAdmin(HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException("Admin access required");
        }
    }

    // Read-scope guard for history endpoints — takım-kapsamlı görüntüleme (BOLA/IDOR önler). İzin yoksa 403 gövdesi, aksi null.
    // İZLEME OKUMA kapsamı (2026-10-04): 7/24 operatörü her takımın geçmişini/serisini okur — bu yardımcıyı yalnız GET
    // uçları çağırır; bu sınıftaki yazma/çalıştırma kapıları canOperateTeam/canManage'tır ve operatörü TANIMAZ.
    private ResponseEntity<Map<String, Object>> denyIfNotViewable(HttpSession session, Long teamId) {
        return SessionScope.canViewMonitoring(session, teamId) ? null : forbidden("Bu izlemeyi görüntüleme yetkiniz yok");
    }

    // ── Dinamik taban çizgisi (2026-11-12) — yanıt-süresi anomalisi (izleme-başına opt-in, 7 tür ortak uç) ──────────────

    /**
     * Bir izlemenin taban-çizgisi için çözümü: ETKİN takım (yetki kapıları), alarm anahtarı (url/host/domain/ad), SLOW alarm tipi
     * ve sahiplik bağlamı (sessiz kapanış yalnız bu izlemenin olayını kapatsın).
     */
    private record BaselineRef(Long teamId, String key, String slowType, Map<String, Object> owner) {}

    /**
     * Tür + kimlikten izlemeyi yükler; yoksa / desteklenmeyen tür → null. Alarm anahtarı her türün SLOW kaleminin domain'i.
     * Port / DNS'te takım ETKİN takımdır ({@link #effectiveTeam} — türev satırda envanterin takımı; listedeki {@code can_edit} de
     * ondan): saklanan takımla yetki vermek envanteri taşınmış türev satırda eski takıma GET/PUT izni veriyor, yeni sahibi
     * dışarıda bırakıyordu (hata taraması 2026-11-13 #5).
     */
    private BaselineRef resolveBaselineMonitor(String type, Long id) {
        return switch (type == null ? "" : type) {
            case com.sitemonitor.service.baseline.BaselineTypes.HTTP -> httpMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getUrl(), EscalationService.TYPE_HTTP_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.KEYWORD -> keywordMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getUrl(), EscalationService.TYPE_KEYWORD_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.PING -> pingMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getHost(), EscalationService.TYPE_PING_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.PORT -> portMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()), m.getHost(),
                            EscalationService.TYPE_PORT_SLOW, ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId())))
                    .orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED -> pageSpeedMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getUrl(), EscalationService.TYPE_PAGESPEED_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED -> scriptedMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getName(), EscalationService.TYPE_SCRIPTED_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.DNS -> dnsMonitorRepo.findById(id)
                    .map(m -> new BaselineRef(effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()), m.getDomain(),
                            EscalationService.TYPE_DNS_SLOW, ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId())))
                    .orElse(null);
            case com.sitemonitor.service.baseline.BaselineTypes.DBQUERY -> dbqRepo().findById(id)
                    .map(m -> new BaselineRef(m.getTeamId(), m.getName(), EscalationService.TYPE_DBQUERY_SLOW,
                            ownerCtx(m.getId(), m.getTeamId(), null))).orElse(null);
            default -> null;
        };
    }

    /**
     * Bir izlemenin dinamik taban çizgisi yapılandırması. Okuma: {@code monitoring.read} + izlemenin takımını görüntüleyebilme.
     * Yapılandırma yoksa öntanımlı + {@code defaults:true}; {@code sample_count} tanılama içindir. Desteklenen türler:
     * http/keyword/ping/port/pagespeed/scripted/dns/dbquery ({@code BaselineTypes}).
     */
    @GetMapping("/baseline/{type}/{id}")
    public ResponseEntity<Map<String, Object>> getBaseline(@PathVariable String type, @PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        if (baselineConfigService == null) return notImplemented();
        if (!com.sitemonitor.service.baseline.BaselineTypes.supported(type)) return notFound("Bilinmeyen izleme türü");
        BaselineRef ref = resolveBaselineMonitor(type, id);
        if (ref == null) return notFound("İzleme bulunamadı");
        ResponseEntity<Map<String, Object>> deny = denyIfNotViewable(session, ref.teamId());
        if (deny != null) return deny;
        return ok(baselineConfigService.view(type, id));
    }

    /**
     * İzlemenin dinamik taban çizgisini kaydeder. Yazma: {@code monitoring.crud} + takımı işletebilme ({@link #canOperateTeam}).
     * Alan hatası → 400 {@code VALIDATION_FAILED}. Aç↔kapa geçişinde bu izlemenin açık SLOW alarmları sessizce kapanır (bant
     * kipinin zincir anahtarı sabit eşiğinkinden farklı — askıda kalmasın); kapatmada örnekler {@link BaselineConfigService}'te
     * silinir.
     */
    @PutMapping("/baseline/{type}/{id}")
    public ResponseEntity<Map<String, Object>> putBaseline(@PathVariable String type, @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (baselineConfigService == null) return notImplemented();
        if (!com.sitemonitor.service.baseline.BaselineTypes.supported(type)) return notFound("Bilinmeyen izleme türü");
        BaselineRef ref = resolveBaselineMonitor(type, id);
        if (ref == null) return notFound("İzleme bulunamadı");
        ResponseEntity<Map<String, Object>> hidden = hiddenMonitor(session, ref.teamId());
        if (hidden != null) return hidden;
        if (!canOperateTeam(session, ref.teamId())) return forbidden("Bu izleme üzerinde yetkiniz yok");
        var res = baselineConfigService.save(type, id, body == null ? java.util.Map.of() : body);
        if (!res.ok()) {
            var first = res.errors().entrySet().iterator().next();
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(first.getKey(), first.getValue());
        }
        if (res.transition() && ref.key() != null)
            escalationService.resolveOpenAlertsSilently(ref.key(), java.util.Set.of(ref.slowType()),
                    "Sistem (taban çizgisi değişti)", ref.owner());
        auditService.recordAction("MONITOR_UPDATE", session, "BaselineConfig", type + ":" + id, ref.key(),
                "{\"baseline_enabled\":" + res.nowEnabled() + "}");
        return ok(baselineConfigService.view(type, id));
    }

    private ResponseEntity<Map<String, Object>> notImplemented() {
        return ResponseEntity.status(501).body(java.util.Map.of("success", false, "code", "NOT_IMPLEMENTED",
                "error", com.sitemonitor.util.Msg.t("Dinamik taban çizgisi bu sürümde kullanılamıyor.",
                        "Dynamic baseline is not available in this version.")));
    }

    /**
     * History aralığının üst sınırı = o türün GERÇEK saklama süresi. Artık burada sabit yok:
     * değer {@code RetentionCatalog}'dan okunur, yani ekranın kırpması ile gece temizliğinin sildiği
     * tek kaynaktan gelir. (Eskiden çoğu tür 180'e sabitti ve "cleanup ile elle senkron tutulur"
     * notuyla sürüklenmeye açıktı — ayar değişince ekran eski davranmaya devam ediyordu.)
     */
    private int historyRetentionDays(String kind) {
        return retentionService.historyRetentionDays(kind, 180);
    }

    /** Eski/serbest {@code days} paramını TOLERANSLI çevirir: sayı değilse ("custom", "", "abc")
     *  null döner → days sugar devre dışı, from/to veya varsayılan aralık kullanılır. Sıkı
     *  {@code Integer} bağlama, "Özel Aralık" akışında days=custom gelince 500 üretiyordu (2026-08). */
    private static Integer parseDaysSafe(String days) {
        if (days == null || days.isBlank()) return null;
        try {
            int d = Integer.parseInt(days.trim());
            return d > 0 ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Kontrol Geçmişi v2 ortak yürütücüsü: izin + takım denetimi + resolve + (JSON zarfı | CSV akışı).
     *  Not: history'ler artık response-series ile aynı require("monitoring.read") kapısını da taşır. */
    private <T> ResponseEntity<?> runHistory(HttpSession session, Long teamId,
            com.sitemonitor.service.CheckHistoryService.Source<T> src, String kind,
            String alertKey, Set<String> alertTypes,
            String from, String to, String days, String status, int page, int size, String format,
            String csvBase, List<com.sitemonitor.service.CheckHistoryService.CsvColumn<T>> csvCols,
            jakarta.servlet.http.HttpServletResponse response) {
        permissionService.require(session, "monitoring.read", "view");
        var deny = denyIfNotViewable(session, teamId);
        if (deny != null) return deny;
        var r = checkHistoryService.resolve(
                new com.sitemonitor.service.CheckHistoryService.Query(from, to, parseDaysSafe(days), status, page, size),
                historyRetentionDays(kind));
        if ("csv".equalsIgnoreCase(format)) {
            try {
                checkHistoryService.writeCsv(src, r, csvBase, csvCols, response);
                return null;   // yanıt yazıldı — HttpEntityMethodProcessor null'u "tamamlandı" sayar
            } catch (java.io.IOException e) {
                throw new RuntimeException("CSV yazımı başarısız", e);
            }
        }
        return ok(checkHistoryService.execute(src, r, alertKey, alertTypes));
    }

    // ── Değişiklik geçmişi (kim, ne zaman, hangi IP'den, neyi değiştirdi) ────────────────────

    /**
     * Bir kaynağın geçmişi. Kapsam: {@code monitoring.read} + kaynağın takımına
     * {@link SessionScope#canView}.
     *
     * <p>Takım SON geçmiş satırından okunur, canlı kayıttan DEĞİL. İki sebep: (1) silinmiş bir
     * kaynağın geçmişi de okunabilmeli — canlı satır yok; (2) her takım değişimi zaten bir geçmiş
     * satırı üretiyor, yani son satırın takımı güncel takımdır. Hiç satır yoksa yetkilendirilecek
     * bir şey de yok: boş liste döner (varlık sızdırmaz).
     */
    @GetMapping("/changes/{kind}/{id}")
    public ResponseEntity<Map<String, Object>> resourceChanges(
            @PathVariable String kind, @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            HttpSession session, jakarta.servlet.http.HttpServletRequest request) {
        permissionService.require(session, "monitoring.read", "view");
        String resolved = MonitorHistoryService.KIND_BY_PATH.get(kind == null ? "" : kind.toLowerCase(Locale.ROOT));
        if (resolved == null) return badRequest("Bilinmeyen kaynak türü: " + kind);

        var last = changeLogRepo.findTopByResourceKindAndResourceIdOrderByCreatedAtDesc(resolved, id);
        if (last.isEmpty()) return ok(Map.of("changes", List.of(), "total", 0));
        if (!SessionScope.canViewMonitoring(session, last.get().getTeamId())) {
            // IDOR: yabancı takımın geçmişi 404 döner (403 "var ama giremezsin" bilgisini sızdırır).
            auditService.recordSecurityEvent("CHANGE_LOG_DENIED", request, session, "MONITOR_CHANGE",
                    resolved + ":" + id, "Yetkisiz geçmiş erişimi");
            return notFound("Kayıt bulunamadı");
        }

        var pg = changeLogRepo.findByResourceKindAndResourceIdOrderByCreatedAtDescIdDesc(
                resolved, id, PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200))));
        Map<String, Object> out = new LinkedHashMap<>();
        // Liste yanıtı snapshot TAŞIMAZ: satır başı 1-2 KB, 25 satırda yanıtı gereksiz şişirirdi.
        out.put("changes", pg.getContent().stream().map(r -> changeRow(r, false)).toList());
        out.put("total", pg.getTotalElements());
        out.put("page", pg.getNumber());
        out.put("size", pg.getSize());
        // Eylemi yapanın IP / tarayıcısı kimlik izidir (2026-09-28c): yalnız global admin + AUDIT ve kişinin kendi satırı.
        return ok(IdentityMask.forSession(out, session));
    }

    /** Tek olayın TAM detayı — snapshot dâhil ("şu tarihte bu izleme nasıldı"). */
    @GetMapping("/changes/{kind}/{id}/{seq}")
    public ResponseEntity<Map<String, Object>> changeDetail(
            @PathVariable String kind, @PathVariable Long id, @PathVariable Integer seq, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        String resolved = MonitorHistoryService.KIND_BY_PATH.get(kind == null ? "" : kind.toLowerCase(Locale.ROOT));
        if (resolved == null) return badRequest("Bilinmeyen kaynak türü: " + kind);

        return changeLogRepo.findByResourceKindAndResourceIdAndSeq(resolved, id, seq)
                .filter(r -> SessionScope.canViewMonitoring(session, r.getTeamId()))
                .map(r -> {
                    Map<String, Object> m = changeRow(r, true);
                    // Derin bağlantı (`ch_id`) ayrıntıyı bu uçtan açar — listedeki satırla AYNI silinmiş hükmünü taşımalı,
                    // yoksa sonradan silinen izlemeye ölü "İzlemeye git" bağlantısı çizilir (2026-09-28, regresyon B1).
                    m.put("resource_deleted", deletedKeys(List.of(r.getResourceKind()), List.of(r.getResourceId()))
                            .contains(r.getResourceKind() + ":" + r.getResourceId()));
                    return ok(IdentityMask.forSession(m, session));   // kimlik izi kapısı (2026-09-28c)
                })
                .orElse(notFound("Kayıt bulunamadı"));
    }

    /** Değişiklik etkisi (R3 öneri 8) — elle kurulan dilim testlerinde yok: uç 404 döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.ChangeImpactService changeImpactService;

    /**
     * Bir güncellemenin etkisi (R3 öneri 8, 2026-12-10): değişiklikten önceki / sonraki eşit pencerede açılan alarm,
     * erişilebilirlik ve ortalama yanıt ({@link com.sitemonitor.service.ChangeImpactService}). Kapı: {@code monitoring.read}
     * + satırın takımı görülebilir (yoksa 404, geçmiş listesiyle aynı); alarm bölümü yalnız {@code alerts.read/view}
     * ile. Yalnız izleme türlerinin UPDATE / RESTORE satırları ölçülür; diğerleri {@code state: unsupported}. Silinmiş
     * izleme {@code state: unsupported, reason: monitor_gone}. Salt okunur, denetim kaydı yok.
     */
    @GetMapping("/changes/{kind}/{id}/{seq}/impact")
    public ResponseEntity<Map<String, Object>> changeImpact(
            @PathVariable String kind, @PathVariable Long id, @PathVariable Integer seq, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        String resolved = MonitorHistoryService.KIND_BY_PATH.get(kind == null ? "" : kind.toLowerCase(Locale.ROOT));
        if (resolved == null) return badRequest("Bilinmeyen kaynak türü: " + kind);
        var rowOpt = changeLogRepo.findByResourceKindAndResourceIdAndSeq(resolved, id, seq)
                .filter(r -> SessionScope.canViewMonitoring(session, r.getTeamId()));
        if (rowOpt.isEmpty() || changeImpactService == null) return notFound("Kayıt bulunamadı");
        var row = rowOpt.get();
        String ev = row.getEventType();
        if (!MonitorHistoryService.UPDATE.equals(ev) && !MonitorHistoryService.RESTORE.equals(ev)) {
            return ok(Map.of("state", com.sitemonitor.service.ChangeImpactService.UNSUPPORTED, "reason", "event"));
        }
        Object entity = findRestorable(resolved, id).orElse(null);
        com.sitemonitor.service.ChangeImpactService.Target target = entity == null ? null : impactTarget(resolved, entity, row.getChanges());
        if (target == null) {
            return ok(Map.of("state", com.sitemonitor.service.ChangeImpactService.UNSUPPORTED,
                    "reason", entity == null ? "monitor_gone" : "kind"));
        }
        java.time.Instant at;
        try {
            at = java.time.LocalDateTime.parse(row.getCreatedAt()).toInstant(java.time.ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return ok(Map.of("state", com.sitemonitor.service.ChangeImpactService.UNSUPPORTED, "reason", "time"));
        }
        boolean alarms = permissionService.allows(session, "alerts.read", "view");
        Map<String, Object> out = new LinkedHashMap<>(changeImpactService.impact(resolved + ":" + id + ":" + seq, at,
                java.time.Instant.now(), target, alarms));
        if (!alarms) out.put("alarms_hidden", true);
        return ok(out);
    }

    /** Etki hesabının girdisi: özet türü / anahtarı + alarm anahtarları (şimdiki + değişikliğin eski / yeni değeri). */
    private com.sitemonitor.service.ChangeImpactService.Target impactTarget(String kind, Object entity, String changesJson) {
        String rollup = switch (kind) {
            case MonitorHistoryService.PORT, MonitorHistoryService.PING, MonitorHistoryService.KEYWORD,
                 MonitorHistoryService.HTTP, MonitorHistoryService.PAGE, MonitorHistoryService.SCRIPTED,
                 MonitorHistoryService.PAGESPEED, MonitorHistoryService.DBQUERY -> kind;
            default -> null;   // DNS, alan adı, nabız: saatlik özet yok
        };
        String keyField;
        String key;
        Set<String> types;
        Map<String, Object> owner;
        Long monitorId;
        RestoreAlarmKey rk = restoreAlarmKey(kind, entity);
        if (rk != null) {
            keyField = rk.keyField();
            key = rk.key();
            types = rk.types();
            owner = rk.owner();
            monitorId = idOfMonitor(entity);
        } else if (entity instanceof com.sitemonitor.model.ScriptedMonitor m) {
            keyField = "name"; key = m.getName(); monitorId = m.getId();
            types = Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW);
            owner = ownerCtx(m.getId(), m.getTeamId(), null);
        } else if (entity instanceof DbQueryMonitor m) {
            keyField = "name"; key = m.getName(); monitorId = m.getId();
            types = DBQUERY_ALERT_TYPES;
            owner = ownerCtx(m.getId(), m.getTeamId(), null);
        } else if (entity instanceof HeartbeatMonitor m) {
            keyField = "name"; key = m.getName(); monitorId = m.getId();
            types = HB_ALERT_TYPES;
            owner = ownerCtx(m.getId(), m.getTeamId(), null);
        } else {
            return null;
        }
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        if (key != null && !key.isBlank()) keys.add(key);
        keys.addAll(changedKeyValues(changesJson, keyField));
        return new com.sitemonitor.service.ChangeImpactService.Target(rollup, monitorId == null ? null : String.valueOf(monitorId),
                List.copyOf(keys), types, owner);
    }

    private static Long idOfMonitor(Object entity) {
        try {
            Object v = entity.getClass().getMethod("getId").invoke(entity);
            return v instanceof Long l ? l : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** Değişiklik JSON'undaki anahtar alanının {@code from} / {@code to} değerleri (en çok 2; çözülemezse boş). */
    static List<String> changedKeyValues(String json, String field) {
        if (json == null || field == null || json.isBlank() || json.length() > 500_000) return List.of();
        try {
            com.fasterxml.jackson.databind.JsonNode n = SCRIPTED_MAPPER.readTree(json);
            com.fasterxml.jackson.databind.JsonNode f = n == null ? null : n.get(field);
            if (f == null || !f.isObject()) return List.of();
            List<String> out = new ArrayList<>(2);
            for (String side : new String[]{"from", "to"}) {
                com.fasterxml.jackson.databind.JsonNode v = f.get(side);
                if (v != null && v.isTextual() && !v.asText().isBlank()) out.add(v.asText());
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Geri yüklemede HİÇ yazılmayan alanlar (gerekçe restoreChange içinde). */
    private static final Set<String> RESTORE_SKIP = Set.of("teamId", "groupName", "standalone");
    /** Sentetik izlemede ayrıca script/description: snapshot'ta kırpılırlar, betik sürüm geçmişinden döner. */
    private static final Set<String> RESTORE_SKIP_SCRIPTED =
            Set.of("teamId", "groupName", "standalone", "script", "description");

    /** Geri döndürülebilir türler → (kayıt bul, kaydet, snapshot alanları). Diğerleri 400 alır. */
    private java.util.Optional<?> findRestorable(String kind, Long id) {
        return switch (kind) {
            case MonitorHistoryService.PORT -> findLivePort(id);
            case MonitorHistoryService.DNS -> findLiveDns(id);
            case MonitorHistoryService.KEYWORD -> keywordMonitorRepo.findById(id);
            case MonitorHistoryService.HTTP -> httpMonitorRepo.findById(id);
            case MonitorHistoryService.PAGE -> pageMonitorRepo.findById(id);
            case MonitorHistoryService.PAGESPEED -> pageSpeedMonitorRepo.findById(id);
            case MonitorHistoryService.DBQUERY -> dbQueryMonitorRepo == null ? java.util.Optional.empty() : dbQueryMonitorRepo.findById(id);
            case MonitorHistoryService.HEARTBEAT -> heartbeatMonitorRepo == null ? java.util.Optional.empty() : heartbeatMonitorRepo.findById(id);
            case MonitorHistoryService.SCRIPTED -> scriptedMonitorRepo.findById(id);
            case MonitorHistoryService.DOMAIN -> domainMonitorRepo.findById(id);
            case MonitorHistoryService.PING -> pingMonitorRepo.findById(id);
            default -> java.util.Optional.empty();
        };
    }

    /** Canlı varlığın ETKİN takımı — Port/DNS çift kaynaklı olduğu için effectiveTeam'den geçer. */
    private Long liveTeamOf(String kind, Object entity) {
        return switch (kind) {
            case MonitorHistoryService.PORT -> {
                var m = (com.sitemonitor.model.PortMonitor) entity;
                yield effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId());
            }
            case MonitorHistoryService.DNS -> {
                var m = (com.sitemonitor.model.DnsMonitor) entity;
                yield effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId());
            }
            case MonitorHistoryService.KEYWORD   -> ((com.sitemonitor.model.KeywordMonitor) entity).getTeamId();
            case MonitorHistoryService.HTTP      -> ((com.sitemonitor.model.HttpMonitor) entity).getTeamId();
            case MonitorHistoryService.PAGE      -> ((com.sitemonitor.model.PageMonitor) entity).getTeamId();
            case MonitorHistoryService.PAGESPEED -> ((com.sitemonitor.model.PageSpeedMonitor) entity).getTeamId();
            case MonitorHistoryService.DBQUERY   -> ((DbQueryMonitor) entity).getTeamId();
            case MonitorHistoryService.HEARTBEAT -> ((HeartbeatMonitor) entity).getTeamId();
            case MonitorHistoryService.SCRIPTED  -> ((com.sitemonitor.model.ScriptedMonitor) entity).getTeamId();
            case MonitorHistoryService.DOMAIN    -> ((com.sitemonitor.model.DomainMonitor) entity).getTeamId();
            case MonitorHistoryService.PING      -> ((com.sitemonitor.model.PingMonitor) entity).getTeamId();
            // Bilinmeyen tür → null: canManage(null) fail-closed davranır.
            default -> null;
        };
    }

    private void saveRestored(String kind, Object entity) {
        switch (kind) {
            case MonitorHistoryService.PORT -> portMonitorRepo.save((com.sitemonitor.model.PortMonitor) entity);
            case MonitorHistoryService.DNS -> dnsMonitorRepo.save((com.sitemonitor.model.DnsMonitor) entity);
            case MonitorHistoryService.KEYWORD -> keywordMonitorRepo.save((com.sitemonitor.model.KeywordMonitor) entity);
            case MonitorHistoryService.HTTP -> httpMonitorRepo.save((com.sitemonitor.model.HttpMonitor) entity);
            case MonitorHistoryService.PAGE -> pageMonitorRepo.save((com.sitemonitor.model.PageMonitor) entity);
            case MonitorHistoryService.PAGESPEED -> pageSpeedMonitorRepo.save((com.sitemonitor.model.PageSpeedMonitor) entity);
            case MonitorHistoryService.DBQUERY -> dbqRepo().save((DbQueryMonitor) entity);
            case MonitorHistoryService.HEARTBEAT -> hbRepo().save((HeartbeatMonitor) entity);
            case MonitorHistoryService.SCRIPTED -> scriptedMonitorRepo.save((com.sitemonitor.model.ScriptedMonitor) entity);
            case MonitorHistoryService.DOMAIN -> domainMonitorRepo.save((com.sitemonitor.model.DomainMonitor) entity);
            case MonitorHistoryService.PING -> pingMonitorRepo.save((com.sitemonitor.model.PingMonitor) entity);
            default -> throw new IllegalArgumentException("geri alınamaz tür: " + kind);
        }
    }

    /**
     * Bir izlemeyi geçmişteki bir andaki ayarlarına geri döndürür (K6).
     *
     * <p><b>Geçmiş EZİLMEZ:</b> eski satırlar durur, işlemin kendisi {@code RESTORE} olaylı YENİ
     * bir satır olarak eklenir. "Geri alma"nın da bir değişiklik olduğu ve kimin yaptığının
     * kaydedilmesi gerektiği için — sentetik script sürümlerindeki RESTORE deseninin aynısı.
     *
     * <p>Takım ve kimlik alanlarına DOKUNULMAZ: takım taşımak ayrı bir yetki kararıdır ve yanlışlıkla
     * "eski hâline dön" ile yapılmamalıdır. Maskeli (gizli) alanlar da geri yazılmaz; atlananlar
     * yanıtta bildirilir.
     */
    @PostMapping("/changes/{kind}/{id}/{seq}/restore")
    public ResponseEntity<Map<String, Object>> restoreChange(
            @PathVariable String kind, @PathVariable Long id, @PathVariable Integer seq,
            @RequestBody(required = false) Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        String resolved = MonitorHistoryService.KIND_BY_PATH.get(kind == null ? "" : kind.toLowerCase(Locale.ROOT));
        if (resolved == null) return badRequest("Bilinmeyen kaynak türü: " + kind);
        // Sentetik izleme k6 = keyfi kod: oluşturma/güncelleme monitoring.scripted/edit ister
        // (USER'a kapalı). Geri yükleme de bir güncellemedir — monitoring.crud ile atlatılamaz.
        if (MonitorHistoryService.SCRIPTED.equals(resolved))
            permissionService.require(session, "monitoring.scripted", "edit");

        var rowOpt = changeLogRepo.findByResourceKindAndResourceIdAndSeq(resolved, id, seq);
        if (rowOpt.isEmpty()) return notFound("Kayıt bulunamadı");
        var row = rowOpt.get();
        // ÖN FİLTRE (ucuz): geçmiş satırının takımı. Tek başına YETMEZ (aşağıya bakın) ama
        // yetkisiz çağrıyı kaydın varlığını sızdırmadan 403 ile keser.
        if (!SessionScope.canDeleteTeamResource(session, row.getTeamId())) return forbidden("Bu izleme üzerinde yetkiniz yok");
        if (row.getSnapshot() == null || row.getSnapshot().isBlank())
            return badRequest("Bu olayda geri yüklenecek bir durum kaydı yok");

        var entityOpt = findRestorable(resolved, id);
        if (entityOpt.isEmpty()) return notFound("İzleme bulunamadı ya da bu tür geri alınamıyor");
        Object entity = entityOpt.get();
        // YETKİLİ KAPI CANLI KAYITTAN KURULUR. Eskiden YALNIZ geçmiş satırının teamId'sine bakılıyordu,
        // ama o, kaydın YAZILDIĞI andaki takımdır ve izlemenin takımı resolveTeamChange ile
        // değişebiliyor: X izlemesi A takımındayken düzenlenir (geçmiş satırı teamId=A), sonra B
        // takımına aktarılır; A'nın yöneticisi eski seq ile restore çağırdığında kapı A'ya bakıp
        // geçiyor ve B takımının CANLI monitörünün url/interval/expectedStatus/active alanlarını
        // geri sarıyordu. Geçmiş satırının takımı yalnız OKUMA için doğru kaynaktır.
        Long liveTeam = liveTeamOf(resolved, entity);
        if (!SessionScope.canDeleteTeamResource(session, liveTeam))
            return forbidden("Bu izleme üzerinde yetkiniz yok");
        // Takım erişim paylaşımı (inceleme 5): geri yükleme de bir güncellemedir — bildirim YÖNLENDİRMESİ (e-posta /
        // webhook, seviye, grup, 7/24) paylaşımla değiştirilemez. Bu alanlar paylaşımla geri yükleyende atlanır ve yanıtta
        // söylenir (sessiz değil). k6 da öteki türler gibi geri yüklenir (2026-10-16).
        boolean routingLocked = !SessionScope.canOperateTeamOwn(session, liveTeam);

        String[] fields = MonitorHistoryService.SCRIPTED.equals(resolved) ? SCRIPTED_FIELDS
                : MonitorHistoryService.PAGESPEED.equals(resolved) ? PAGESPEED_FIELDS
                : MonitorHistoryService.DBQUERY.equals(resolved) ? DBQUERY_FIELDS
                : MonitorHistoryService.HEARTBEAT.equals(resolved) ? HEARTBEAT_FIELDS
                : MonitorHistoryService.KEYWORD.equals(resolved) ? KEYWORD_RESTORE_FIELDS : MON_FIELDS;
        Map<String, Object> before = AuditDiff.snapshot(entity, fields);
        Map<String, Object> snapshot;
        try {
            snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readValue(row.getSnapshot(), Map.class);
        } catch (Exception e) {
            return badRequest("Durum kaydı okunamadı");
        }
        // teamId: takım taşımak ayrı bir karar. groupName: grup kaydı silinmiş olabilir.
        // standalone: KİMLİK/YETKİ alanı — envanter-türevi DNS'i düzenlemek/silmek requireAdmin
        // isterken restore yalnız canManage istiyor. Geri yüklenebilseydi bir TEAM_ADMIN monitörün
        // yetki sınıfını çevirebilir (ve kısmi unique index ile çakışıp 500 üretebilirdi).
        // script/description (yalnız SENTETİK): snapshot'ta 512 karakterde kırpılırlar; betik kendi
        // sürüm geçmişinden (script versions → RESTORE) geri yüklenir, buradan YAZILMAZ.
        Set<String> skip = new java.util.HashSet<>(MonitorHistoryService.SCRIPTED.equals(resolved) ? RESTORE_SKIP_SCRIPTED : RESTORE_SKIP);
        List<String> routingSkipped = new ArrayList<>();
        boolean dbqKind = MonitorHistoryService.DBQUERY.equals(resolved);
        boolean kwKind = MonitorHistoryService.KEYWORD.equals(resolved);
        // Nabız (2026-11-26): anahtar ipucu geri YAZILMAZ — anahtar yalnız anahtar ucuyla değişir (ipucu geri dönerse yanlış
        // anahtarı anlatırdı; kolon zaten güncellenemez). İzinli kaynaklar güvenlik alanıdır: paylaşımla geri yüklenmez.
        boolean hbKind = MonitorHistoryService.HEARTBEAT.equals(resolved);
        if (hbKind) skip.add("keyHint");
        if (routingLocked) {
            for (String f : fields) {
                // Veritabanı sorgu izlemesinin bağlantısı, sorgusu, kuralları ve mail içeriği (inceleme 2026-10-31, K2) takım
                // belgesidir — paylaşımla geri yüklenmez (güncellemeyle aynı küme: DBQUERY_SHARED_LOCKED). Anahtar kelime
                // izlemesinin posta konusu şablonu da (kw sözleşmesi §8.3: KEYWORD_SHARED_LOCKED).
                if (SHARED_NOTIFY_KEYS.contains(f) || (dbqKind && DBQUERY_SHARED_LOCKED.containsValue(f))
                        || (kwKind && KEYWORD_SHARED_LOCKED.contains(f)) || (hbKind && "allowedSourcesJson".equals(f))) {
                    skip.add(f);
                    // Yalnız kayıttakinden FARKLI olan "geri yüklenmedi" sayılır (inceleme 6): durum kaydı her alanı (null
                    // dâhil) taşıdığı için eskiden her geri yüklemede altı alan "atlandı" deniyordu
                    // Kayıplı (512 karakterde kırpılmış / maskeli) değer zaten geri yazılamaz — "paylaşım yüzünden atlandı" denmez
                    Object snapVal = snapshot.get(f);
                    boolean lossy = AuditDiff.MASK.equals(snapVal) || AuditDiff.isLossy(snapVal);
                    if (snapshot.containsKey(f) && !lossy && !sameNotifyValue(f, snapVal, before.get(f))) routingSkipped.add(f);
                }
            }
        }
        // Anahtar kelime kural listesi (kw son inceleme D-5 / O-2): durum kaydındaki kural listesi KAYIPLIYSA (512 karakterde
        // kırpılmış) ya da paylaşımla geri yükleyende kritik eşikleri (alarm seviyesi) değiştirecekse kural listesi VE ona aynalı
        // eski koşul alanları birlikte atlanır — biri yazılıp öteki kalırsa ayna bozulurdu.
        List<String> skippedFields = new ArrayList<>();
        // Hata avı 2026-11-06 H4#4: kural listesinden ÖNCEKİ (20.183 öncesi) geçmiş kaydında rulesJson anahtarı hiç yok. Kural
        // listeli izlemeye böyle bir kayıt geri yüklenince eski koşul alanları (keyword / işleç / adet / harf) yazılıyor ama kural
        // listesi olduğu gibi kalıyordu — ayna bozuluyordu (kart bir kuralı, kontrol başkasını anlatırdı). Kural alanlarının hepsi
        // atlanır ve yanıtta söylenir.
        if (kwKind && entity instanceof KeywordMonitor kwl && !snapshot.containsKey("rulesJson")
                && kwl.getRulesJson() != null && !kwl.getRulesJson().isBlank()) {
            skip.addAll(KEYWORD_RULE_RESTORE_FIELDS);
            skippedFields.add("rules");
        }
        if (kwKind && entity instanceof KeywordMonitor kwm && snapshot.containsKey("rulesJson")) {
            Object snapRules = snapshot.get("rulesJson");
            boolean lossyRules = AuditDiff.MASK.equals(snapRules) || AuditDiff.isLossy(snapRules);
            boolean levelLocked = !lossyRules && routingLocked && !keywordCriticalMap(snapRules == null ? null : snapRules.toString())
                    .equals(keywordCriticalMap(kwm.getRulesJson()));
            if (lossyRules) {
                skip.addAll(KEYWORD_RULE_RESTORE_FIELDS);
                skippedFields.add("rules");
            } else if (levelLocked) {
                skip.addAll(KEYWORD_RULE_RESTORE_FIELDS);
                routingSkipped.add("rulesJson");
            }
        }
        // İstek parmak izi geri yüklemeden ÖNCE (hata avı 2026-11-06 H4#3: istek tanımı geri dönerse içerik temeli geçersiz)
        String kwPrevRequestFp = entity instanceof KeywordMonitor kwBefore ? keywordRequestFingerprint(kwBefore) : null;
        // Dinamik taban hedefi geri yüklemeden ÖNCE (hata taraması 2026-11-13 #7: güncellemeyle aynı örnek temizliği)
        String baselineTargetBefore = baselineTargetOf(resolved, entity);
        List<Object> psGrowthDefBefore = entity instanceof com.sitemonitor.model.PageSpeedMonitor psPre ? pageSpeedGrowthDefinition(psPre) : null;
        var result = MonitorHistoryService.applySnapshot(entity, snapshot, fields, skip);
        List<String> maskedSkipped = result.get(1);
        if (!skippedFields.isEmpty()) maskedSkipped = maskedSkipped.stream().filter(f -> !"rulesJson".equals(f)).toList();

        // "Yazılan alan" ile "DEĞİŞEN alan" aynı şey değil: snapshot güncel değerin aynısını
        // taşıyorsa applySnapshot onu yine yazar. Karar farka bakmalı — aksi halde hiçbir şeyin
        // değişmediği bir geri alma da RESTORE satırı üretir ve kullanıcıya "N alan döndü"
        // denirdi. Entity bu noktada DETACHED (findById kendi kısa transaction'ında kapandı),
        // yani kaydetmeden dönmek veritabanına hiçbir şey yazmaz.
        Map<String, Object> after = AuditDiff.snapshot(entity, fields);
        // O-1 (kw son inceleme): geri yükleme izlemenin KAYNAĞINI değiştiriyorsa kayıtlı sırlar yeni sunucuya gitmez — geri yükleme
        // parola giremez, kayıtlı parola SİLİNİR (yanıtta secrets_cleared, geçmiş / denetimde yalnız "temizlendi" işareti); yöneticinin
        // özel başlıkları varsa ve geri yükleyen global yönetici değilse 403 (güncellemeyle aynı metin).
        List<String> secretsCleared = new ArrayList<>();
        if (entity instanceof KeywordMonitor kwr && before.get("url") != null && kwr.getUrl() != null
                && !com.sitemonitor.service.keyword.KeywordRequestRules.sameOrigin(before.get("url").toString(), kwr.getUrl())) {
            if (!SessionScope.isGlobalAdmin(session) && keywordHeaderSecrets.hasHeaders(kwr)) {
                throw new SecurityException(keywordHeadersMoveMessage());
            }
            if (keywordHeaderSecrets.hasBasicAuthPass(kwr)) {
                keywordHeaderSecrets.clearBasicAuthPass(kwr);
                secretsCleared.add("basicAuthPass");
                before.put("basicAuthCleared", false);
                after.put("basicAuthCleared", true);
            }
        }
        String effective = AuditDiff.diff(before, after);
        if (effective == null && !routingSkipped.isEmpty()) {
            // Tek fark bildirim ayarlarıysa "fark yok" denmez — neden yapılamadığı söylenir. Veritabanı sorgu izlemesinde
            // atlanan alanlar arasında sorgu / bağlantı / kural / mail içeriği varsa ileti onları anar (inceleme 2026-10-31, D5:
            // yalnız bağlantı farklıyken "fark yalnız bildirim ayarlarında" deniyordu)
            if (dbqKind && routingSkipped.stream().anyMatch(DBQUERY_SHARED_LOCKED::containsValue)) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu kayıttaki fark yalnız takım erişim paylaşımıyla geri yüklenemeyen alanlarda (sorgu, bağlantı, kurallar, "
                                + "mail içeriği ya da bildirim ayarları); bunları izlemenin takımı geri yükleyebilir.",
                        "This entry differs only in fields that can't be restored through team access sharing (query, connection, "
                                + "rules, mail content or notification settings); the monitor's team can restore them."));
            }
            if (hbKind && routingSkipped.contains("allowedSourcesJson")) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu kayıttaki fark yalnız takım erişim paylaşımıyla geri yüklenemeyen alanlarda (izinli kaynaklar ya da bildirim "
                                + "ayarları); bunları izlemenin takımı geri yükleyebilir.",
                        "This entry differs only in fields that can't be restored through team access sharing (allowed sources or "
                                + "notification settings); the monitor's team can restore them."));
            }
            if (kwKind && routingSkipped.contains("rulesJson")) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu kayıttaki fark yalnız takım erişim paylaşımıyla geri yüklenemeyen alanlarda (kuralların kritik eşiği — alarm "
                                + "seviyesi — ya da bildirim ayarları); bunları izlemenin takımı geri yükleyebilir.",
                        "This entry differs only in fields that can't be restored through team access sharing (a rule's critical "
                                + "threshold — the alert level — or notification settings); the monitor's team can restore them."));
            }
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu kayıttaki fark yalnız bildirim ayarlarında; bildirim ayarları takım erişim paylaşımıyla geri yüklenemez.",
                    "This entry differs only in notification settings, which can't be restored through team access sharing."));
        }
        if (effective == null)
            return badRequest("Geri yüklenecek bir fark yok — ayarlar zaten o andaki gibi");
        List<String> applied = MonitorHistoryService.changedFields(effective);

        // Sayfa Hızı (2026-11-14, inceleme B8): geri yükleme güncellemeyle aynı "asgari ≤ azami boyut" kuralına uyar — eski bir
        // kayıt (asgari boyut yokken) daha küçük bir azami boyut taşıyorsa bugünkü asgari boyutla çelişebilir; çelişirse 400,
        // HİÇBİR ŞEY yazılmaz (varlık ayrık, kaydedilmeden dönülür). Aksi hâlde izleme kalıcı SIZE ya da MINSIZE alarmı verirdi.
        if (entity instanceof com.sitemonitor.model.PageSpeedMonitor psr
                && (applied.contains("minPageKb") || applied.contains("maxPageKb"))
                && psr.getMinPageKb() != null && psr.getMaxPageKb() != null
                && psr.getMinPageKb() > 0 && psr.getMaxPageKb() > 0 && psr.getMinPageKb() > psr.getMaxPageKb()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("minPageKb",
                    com.sitemonitor.util.Msg.t(
                            "Bu kayda geri dönülemez: o andaki azami sayfa boyutu bugünkü asgari sayfa boyutundan küçük. "
                                    + "Önce asgari boyutu düzenleyin, sonra yeniden deneyin.",
                            "This entry can't be restored: its maximum page size is smaller than today's minimum page size. "
                                    + "Edit the minimum size first, then try again."));
        }

        // Nabız "çok kısa bitti" eşiği (2026-12-31, inceleme): geri yükleme kaydetmeyle AYNI "en kısa < en uzun çalışma
        // süresi" kuralına uyar — eski bir kayıt bugünkü en uzun süreyle çelişen bir en kısa süre (ya da tersi) taşıyorsa her
        // çalışma ya "çok kısa" ya "süresini aştı" sayılırdı; 400 field=min_runtime_seconds, HİÇBİR ŞEY yazılmaz.
        if (entity instanceof HeartbeatMonitor hbr
                && (applied.contains("minRuntimeSeconds") || applied.contains("maxRuntimeSeconds"))
                && hbr.getMinRuntimeSeconds() != null && hbr.getMaxRuntimeSeconds() != null
                && hbr.getMinRuntimeSeconds() >= hbr.getMaxRuntimeSeconds()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("min_runtime_seconds",
                    com.sitemonitor.util.Msg.t(
                            "Bu kayda geri dönülemez: o andaki en kısa çalışma süresi en uzun çalışma süresinden küçük değil. "
                                    + "Önce en kısa ya da en uzun süreyi düzenleyin, sonra yeniden deneyin.",
                            "This entry can't be restored: its minimum run time is not shorter than the maximum run time. "
                                    + "Edit the minimum or the maximum first, then try again."));
        }

        // DNS beklenen-değer ağ aralığı (2026-11-18, inceleme): geri yükleme güncellemeyle AYNI kurala uyar — liste ya da kayıt
        // tipi geri dönüyorsa sonuç doğrulanır (ör. tip AAAA'ya dönerken liste IPv4 aralığı taşıyorsa her değer DNS_UNEXPECTED
        // açardı); 400 field=expectedValue, HİÇBİR ŞEY yazılmaz (varlık ayrık).
        if (entity instanceof DnsMonitor dnsr && (applied.contains("expectedValue") || applied.contains("recordType"))) {
            try {
                requireValidDnsExpected(dnsr.getExpectedValue(), dnsr.getRecordType());
            } catch (com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException e) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("expectedValue",
                        com.sitemonitor.util.Msg.t("Bu kayda geri dönülemez: ", "This entry can't be restored: ") + e.getMessage());
            }
        }
        // Sentetik izlemede alarm ANAHTARI izleme ADIDIR (2026-10-16, inceleme): geri yükleme güncellemeyle aynı kuralları
        // uygular — ad takım içinde tekil, ad değişirse açık alarm yeni ada taşınır, duraklatmaya dönülürse açık alarm kapanır.
        // Aksi halde eski adla "hayalet" alarm kalıyordu (paylaşımla geri yükleme de bu yolu kullanır).
        com.sitemonitor.model.ScriptedMonitor k6 = entity instanceof com.sitemonitor.model.ScriptedMonitor sm ? sm : null;
        String k6OldName = k6 != null && before.get("name") != null ? before.get("name").toString() : null;
        if (k6 != null && k6OldName != null && !k6OldName.equals(k6.getName())
                && scriptedMonitorRepo.existsDuplicate(k6.getName(), k6.getTeamId(), k6.getId()))
            return badRequest("Bu ad bu takımda zaten kullanılıyor; bu kayda geri dönülemez.");
        // A5 (2026-11-15): alan adı izlemesinin geri yüklemesi oluşturma / güncellemeyle AYNI mükerrer kuralına uyar — aynı takımda
        // aynı alan adına ikinci izleme (iki hatırlatma serisi, iki alarm kaynağı) oluşamaz; 400 field=domain, HİÇBİR ŞEY yazılmaz.
        DomainMonitor domainE = entity instanceof DomainMonitor dmr ? dmr : null;
        String domainBefore = domainE != null && before.get("domain") != null ? before.get("domain").toString() : null;
        if (domainE != null && domainBefore != null && domainE.getDomain() != null && !domainBefore.equalsIgnoreCase(domainE.getDomain())
                && domainMonitorRepo.existsDuplicate(domainE.getDomain(), domainE.getTeamId(), domainE.getId())) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain", com.sitemonitor.util.Msg.t(
                    "Bu kayda geri dönülemez: bu alan adı bu takımda zaten izleniyor.",
                    "This entry can't be restored: this domain is already monitored by this team."));
        }
        // Duraklatılmış izleme geri yüklemeyle YENİDEN açılıyorsa anomali kapatmasının sebebi düşer (updateScripted ile
        // aynı kural) — yoksa etkin izlemenin üstünde "anomali nedeniyle kapatıldı" bandı kalırdı
        if (k6 != null && Boolean.FALSE.equals(before.get("active")) && Boolean.TRUE.equals(k6.getActive())
                && k6.getDisabledReason() != null) {
            k6.setDisabledReason(null);
            k6.setDisabledAt(null);
        }
        // k6r D2: zamanlama alanlarından biri geri döndüyse tanım bugünkü kurallarla doğrulanır (geçersizse 400, geri yükleme
        // yapılmaz) ve etkin aralık yeniden hesaplanır; plan kayıttan sonra sıfırlanır
        boolean k6ScheduleChanged = k6 != null && applied.stream().anyMatch(com.sitemonitor.service.ScriptedSchedule.PROPS::contains);
        boolean k6PlannedBefore = k6 != null && com.sitemonitor.service.ScriptedSchedule.hasPlan(before.get("scheduleMode"),
                before.get("windowsJson"), before.get("blackoutJson"), before.get("skipHolidays"), before.get("skipDatesJson"));
        if (k6ScheduleChanged) restoreScriptedSchedule(k6);
        // Sayfa Hızı zamanlaması (madde 14): sentetikle aynı kural — geçersiz tanım 400, plan kayıttan sonra sıfırlanır
        com.sitemonitor.model.PageSpeedMonitor psE = entity instanceof com.sitemonitor.model.PageSpeedMonitor pm ? pm : null;
        boolean psScheduleChanged = psE != null && applied.stream().anyMatch(com.sitemonitor.service.ScriptedSchedule.PROPS::contains);
        boolean psPlannedBefore = psE != null && com.sitemonitor.service.ScriptedSchedule.hasPlan(before.get("scheduleMode"),
                before.get("windowsJson"), before.get("blackoutJson"), before.get("skipHolidays"), before.get("skipDatesJson"));
        if (psScheduleChanged) restorePageSpeedSchedule(psE);

        // Veritabanı sorgu izlemesi (2026-10-31): geri yükleme güncellemeyle AYNI kuralları uygular — ad tekil (alarm
        // anahtarı, tüm takımlarda), bağlantı aynı takımın, sorgu bugünkü güvenlik kurallarından geçmeli (kurallar sıkılaşmış olabilir), zamanlama
        // geçerli; etkin aralık ve sorgu özeti yeniden hesaplanır. Kırpılmış (uzun) sorgu zaten geri yazılmaz (kayıplı değer).
        DbQueryMonitor dbq = entity instanceof DbQueryMonitor dm ? dm : null;
        String dbqOldName = dbq != null && before.get("name") != null ? before.get("name").toString() : null;
        // Maliyet ön kontrolü (BLOCK → 400) güncellemeyle aynı (inceleme 2026-10-31, D5); WARN / bilinmiyor yanıtta plan_warning
        DbQueryCheckerService.PlanVerdict dbqPlan = dbq != null ? restoreDbQueryChecks(dbq, before) : null;
        // Zamanlama alanlarından biri geri döndüyse eski plan (next_run_at) geçersiz (inceleme 2026-10-31, D5 / K6): sıfırlama
        // zamanlayıcının hedefli yazımıyla yapılır — bağlantı noktası dbqRestoredScheduleChanged.
        boolean dbqScheduleChanged = dbq != null && applied.stream().anyMatch(DBQUERY_SCHEDULE_PROPS::contains);
        // Nabız izlemesi (2026-11-26): ad tüm takımlarda tekil (alarm anahtarı), zamanlama bugünkü kurallarla doğrulanır (geçersizse
        // 400, HİÇBİR ŞEY yazılmaz — varlık ayrık); kayıttan sonra vade önbelleği silinir, etkinlik / ad değişimi güncellemeyle aynı.
        HeartbeatMonitor hb = entity instanceof HeartbeatMonitor hm ? hm : null;
        String hbOldName = hb != null && before.get("name") != null ? before.get("name").toString() : null;
        boolean hbNameChanged = hb != null && hbOldName != null && !hbOldName.equals(hb.getName());
        if (hbNameChanged && hbRepo().existsDuplicateName(hb.getName(), hb.getId())) throw hbDuplicateName();
        boolean hbSchedChanged = hb != null && applied.stream().anyMatch(com.sitemonitor.service.ScriptedSchedule.PROPS::contains);
        if (hbSchedChanged) restoreHeartbeatSchedule(hb);
        boolean hbDueReset = hb != null && (hbSchedChanged || applied.contains("graceSeconds"));
        // Geri alma da bir GÜNCELLEMEDİR: kaydın "son değiştiren/son değişiklik" künyesi
        // güncellenmezse kart, geri almayı yapan kişiyi ve zamanı hiç göstermez.
        touchUpdated(entity, session);
        // Sayfa hızı ölçüm tanımı değiştiyse büyüme referansı KAYITTAN ÖNCE sıfırlanır (güncellemeyle aynı sıra ve gerekçe)
        if (entity instanceof com.sitemonitor.model.PageSpeedMonitor psNow) pageSpeedResetGrowthIfChanged(id, psGrowthDefBefore, psNow);
        if (dbq != null) {
            // Ad tüm takımlarda tekil (K1): ad geri dönüyorsa denetim + kayıt aynı ad kilidi altında; yarış = 409
            boolean nameChanged = dbqOldName != null && !dbqOldName.equals(dbq.getName());
            dbqUniqueSave(dbq.getName(), dbq.getId(), nameChanged, () -> { saveRestored(resolved, entity); return dbq; });
        } else if (hb != null) {
            hbUniqueSave(hb.getName(), hb.getId(), hbNameChanged, () -> { saveRestored(resolved, entity); return hb; });
        } else {
            saveRestored(resolved, entity);
        }
        clearBaselineSamplesIfTargetChanged(resolved, id, baselineTargetBefore, entity);
        if (psScheduleChanged && psE.getId() != null && (psPlannedBefore || com.sitemonitor.service.ScriptedSchedule.hasPlan(psE))) pageSpeedReplan(psE.getId());
        if (dbqScheduleChanged) dbqRestoredScheduleChanged(dbq);
        if (dbq != null && dbq.getId() != null && before.get("active") instanceof Boolean wasOn
                && !wasOn.equals(Boolean.TRUE.equals(dbq.getActive()))) dbqActiveChanged(dbq.getId());
        if (dbq != null) {
            Map<String, Object> owner = ownerCtx(dbq.getId(), dbq.getTeamId(), null);
            closeAlertsOnPause(before.get("active") instanceof Boolean b ? b : null, dbq.getActive(),
                    dbqOldName != null ? dbqOldName : dbq.getName(), DBQUERY_ALERT_TYPES, owner);
            if (dbqOldName != null && !dbqOldName.equals(dbq.getName())) rekeyDbQueryAlarms(dbq, dbqOldName);
        } else if (hb != null) {
            if (hbDueReset) hbScheduleChanged(hb.getId());
            Boolean hbWasActive = before.get("active") instanceof Boolean wa ? wa : null;
            closeAlertsOnPause(hbWasActive, hb.getActive(), hbOldName != null ? hbOldName : hb.getName(), HB_ALERT_TYPES,
                    ownerCtx(hb.getId(), hb.getTeamId(), null));
            if (hbWasActive != null && hbWasActive.booleanValue() != Boolean.TRUE.equals(hb.getActive()))
                hbActiveChanged(hb.getId(), Boolean.TRUE.equals(hb.getActive()));
            if (hbNameChanged) rekeyHeartbeatAlarms(hb, hbOldName);
        } else if (k6 != null) {
            if (k6ScheduleChanged && k6.getId() != null
                    && (k6PlannedBefore || com.sitemonitor.service.ScriptedSchedule.hasPlan(k6))) scriptedReplan(k6.getId());   // k6r D2
            Map<String, Object> owner = ownerCtx(k6.getId(), k6.getTeamId(), null);
            Set<String> k6Types = Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW);
            if (k6OldName != null && !k6OldName.equals(k6.getName())) {
                for (String t : k6Types) {
                    for (com.sitemonitor.model.AlertEvent a : alertEventRepo.findOpenAlerts(k6OldName, t)) {
                        if (!EscalationService.closableBy(a, owner)) continue;
                        rekeyOpenAlarm(a, k6.getName());
                    }
                }
            }
            closeAlertsOnPause(before.get("active") instanceof Boolean b ? b : null, k6.getActive(), k6.getName(), k6Types, owner);
        } else {
            applyRestoreAlarmRules(resolved, entity, before);   // A3: eski alan adının DOMAINMON_* alarmları (birebir fark) burada kapanır
            if (entity instanceof KeywordMonitor km) {   // kw-be2 §7.2: geri yükleme güncellemeyle aynı kural
                Object bu = before.get("url");
                keywordChangeSettingsChanged(km, before.get("changeDetect") instanceof Boolean bd ? bd : null,
                        before.get("changeMask") == null ? null : before.get("changeMask").toString(),
                        before.get("changeSelector") == null ? null : before.get("changeSelector").toString(),
                        kwPrevRequestFp, bu != null && !bu.toString().equals(km.getUrl()));
            }
        }
        auditService.recordAction("MONITOR_RESTORE", session, resolved + "_MONITOR", String.valueOf(id),
                row.getResourceName(), effective);
        var restoreRow = monitorHistory.record(resolved, id, row.getResourceName(), row.getTeamId(),
                MonitorHistoryService.RESTORE, before, after,
                "#" + seq + " numaralı kayda geri döndürüldü" + noteSuffix(body), session);
        // A3 + LOW 7: alan adı (harf dışında) değiştiyse eski alan adının yenileme planı kaldırılır — geçmişte RESTORE satırından SONRA
        if (domainE != null && domainBefore != null && domainE.getDomain() != null && !domainBefore.equalsIgnoreCase(domainE.getDomain()))
            clearPlanForDomainChange(domainE, domainBefore, session);
        // Aktivite (2026-11-05, aktivite zenginleştirmesi C): geri yükleme bir yapılandırma değişikliğidir — akışta
        // CONFIG_CHANGED (geri yüklemenin kendi değişiklik kaydına bağlı) + active değiştiyse PAUSED / RESUMED. Eskiden akışta
        // hiç görünmüyordu. Yalnız izleme türleri (envanter kaydının değişikliği sertifika satırı değil).
        if (restoreRow != null && restoreRow.getChanges() != null) {
            String activityType = MonitorHistoryService.INVENTORY.equals(resolved) ? null : resolved;
            var fieldsChanged = MonitorHistoryService.changedFields(restoreRow.getChanges());
            if (activityType != null && !fieldsChanged.isEmpty()) {
                String restoreTarget = activityTargetOf(entity);
                activityLog.recordConfigChange(activityType, id, restoreRow.getResourceName(),
                        restoreTarget != null ? restoreTarget : restoreRow.getResourceName(), liveTeam, actor(session), "#" + seq + " geri yüklendi: " + String.join(", ", fieldsChanged),
                        restoreRow.getSeq(), restoreRow.getChanges());
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("restored", true);
        out.put("fields", applied);
        // Atlananlar SESSİZ kalmamalı: kullanıcı parolanın eski değerine dönmediğini bilmeli.
        out.put("skipped_masked", maskedSkipped);
        if (!routingSkipped.isEmpty()) out.put("skipped_routing", routingSkipped);
        if (!skippedFields.isEmpty()) out.put("skipped_fields", skippedFields);   // kw D-5: kayıplı kural listesi geri yüklenmedi
        if (!secretsCleared.isEmpty()) out.put("secrets_cleared", secretsCleared);   // kw O-1: kaynak değişti, parola silindi
        if (dbqPlan != null) out.put("plan_warning", dbqPlanApi(dbqPlan));
        return ok(out);
    }

    /**
     * Dinamik taban çizgisinin ölçtüğü HEDEF (hata taraması 2026-11-13 #7) — güncelleme yollarının örnek temizleme kuralıyla
     * aynı: HTTP / içerik / sayfa hızı URL, ping host, port host:port, DNS alan adı (küçük harf), sentetik betik + ortam (ad değişimi
     * hedefi değiştirmez). Taban çizgisi olmayan tür → null.
     */
    private static String baselineTargetOf(String kind, Object entity) {
        return switch (kind) {
            case MonitorHistoryService.HTTP -> ((HttpMonitor) entity).getUrl();
            case MonitorHistoryService.KEYWORD -> ((KeywordMonitor) entity).getUrl();
            case MonitorHistoryService.PAGESPEED -> {
                // Ölçüm kipi yük süresi düzeyini değiştirir (inceleme 2026-11-15) — güncellemeyle aynı kural
                var m = (com.sitemonitor.model.PageSpeedMonitor) entity;
                yield Boolean.TRUE.equals(m.getExtendedMeasurement()) ? m.getUrl() + "|ext" : m.getUrl();
            }
            case MonitorHistoryService.PING -> ((com.sitemonitor.model.PingMonitor) entity).getHost();
            case MonitorHistoryService.PORT -> {
                var m = (com.sitemonitor.model.PortMonitor) entity;
                yield m.getHost() + ":" + m.getPort();
            }
            case MonitorHistoryService.DNS -> {
                String d = ((DnsMonitor) entity).getDomain();
                yield d == null ? null : d.toLowerCase(Locale.ROOT);
            }
            case MonitorHistoryService.SCRIPTED -> {
                var m = (com.sitemonitor.model.ScriptedMonitor) entity;
                yield String.valueOf(m.getScript()) + "|env|" + m.getEnvJson();
            }
            case MonitorHistoryService.DBQUERY -> {
                // Sorgu süresi tabanı (V-C): sorgu metni + bağlantı + ikinci taraf hedef (ad değişimi hedefi değiştirmez)
                var m = (DbQueryMonitor) entity;
                yield dbqBaselineTarget(m);
            }
            default -> null;
        };
    }

    /** Geri yükleme taban çizgisinin hedefini değiştirdiyse eski yanıt-süresi örnekleri yeni hedefe karışmasın — temizle. */
    private void clearBaselineSamplesIfTargetChanged(String kind, Long id, String before, Object entity) {
        if (baselineConfigService == null || before == null || id == null) return;
        String after = baselineTargetOf(kind, entity);
        if (Objects.equals(before, after)) return;
        String type = switch (kind) {
            case MonitorHistoryService.HTTP -> com.sitemonitor.service.baseline.BaselineTypes.HTTP;
            case MonitorHistoryService.KEYWORD -> com.sitemonitor.service.baseline.BaselineTypes.KEYWORD;
            case MonitorHistoryService.PAGESPEED -> com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED;
            case MonitorHistoryService.PING -> com.sitemonitor.service.baseline.BaselineTypes.PING;
            case MonitorHistoryService.PORT -> com.sitemonitor.service.baseline.BaselineTypes.PORT;
            case MonitorHistoryService.DNS -> com.sitemonitor.service.baseline.BaselineTypes.DNS;
            case MonitorHistoryService.SCRIPTED -> com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED;
            case MonitorHistoryService.DBQUERY -> com.sitemonitor.service.baseline.BaselineTypes.DBQUERY;
            default -> null;
        };
        if (type != null) baselineConfigService.clearSamples(type, id);
    }

    /** Geri yüklemede alarm kuralı için izlemenin alarm anahtarı, türleri ve sahiplik bağlamı (güncelleme yollarıyla aynı). */
    private record RestoreAlarmKey(String keyField, String key, Set<String> types, Map<String, Object> owner, Boolean active) {}

    private static RestoreAlarmKey restoreAlarmKey(String kind, Object entity) {
        return switch (kind) {
            case MonitorHistoryService.PORT -> {
                var m = (com.sitemonitor.model.PortMonitor) entity;
                yield new RestoreAlarmKey("host", m.getHost(), Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW),
                        ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()), m.getActive());
            }
            case MonitorHistoryService.DNS -> {
                var m = (DnsMonitor) entity;
                yield new RestoreAlarmKey("domain", m.getDomain(), DNS_ALERT_TYPES,
                        ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()), m.getActive());
            }
            case MonitorHistoryService.KEYWORD -> {
                var m = (com.sitemonitor.model.KeywordMonitor) entity;
                yield new RestoreAlarmKey("url", m.getUrl(), KEYWORD_ALERT_TYPES,
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            case MonitorHistoryService.HTTP -> {
                var m = (HttpMonitor) entity;
                yield new RestoreAlarmKey("url", m.getUrl(), Set.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SSL,
                        EscalationService.TYPE_HTTP_SLOW, EscalationService.TYPE_DOMAIN_EXPIRY),
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            case MonitorHistoryService.PAGE -> {
                var m = (com.sitemonitor.model.PageMonitor) entity;
                yield new RestoreAlarmKey("url", m.getUrl(), Set.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY),
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            case MonitorHistoryService.PAGESPEED -> {
                var m = (com.sitemonitor.model.PageSpeedMonitor) entity;
                yield new RestoreAlarmKey("url", m.getUrl(), Set.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW),
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            case MonitorHistoryService.DOMAIN -> {
                var m = (com.sitemonitor.model.DomainMonitor) entity;
                yield new RestoreAlarmKey("domain", m.getDomain(), DOMAINMON_ALERT_TYPES,
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            case MonitorHistoryService.PING -> {
                var m = (com.sitemonitor.model.PingMonitor) entity;
                yield new RestoreAlarmKey("host", m.getHost(), Set.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW),
                        ownerCtx(m.getId(), m.getTeamId(), null), m.getActive());
            }
            default -> null;
        };
    }

    /**
     * ALERTS-8 / ADMIN-2 (2026-10-22): geri yükleme bir GÜNCELLEMEDİR — güncelleme yolunun alarm kuralları her türde uygulanır
     * (eskiden yalnız k6'da): duraklatılmış bir duruma dönülürse bu izlemenin açık alarmları sessizce kapanır (duraklatılan
     * izleme taranmaz, alarm sonsuza dek açık kalırdı); DNS alan adı / ping host'u değiştiyse ESKİ anahtarın alarmları kapanır
     * (DNS'in öksüz temizliği yok). DNS'te beklenen-değer kilidi kalkıyorsa DNS_UNEXPECTED de kapanır (ALERTS-9).
     */
    private void applyRestoreAlarmRules(String kind, Object entity, Map<String, Object> before) {
        RestoreAlarmKey k = restoreAlarmKey(kind, entity);
        if (k == null || before == null) return;
        String oldKey = before.get(k.keyField()) == null ? null : before.get(k.keyField()).toString();
        // DNS alan adı küçük harfe normalleşir (güncelleme yolu equalsIgnoreCase); diğer anahtarlar birebir saklanır.
        boolean keyChanged = oldKey != null && k.key() != null
                && (MonitorHistoryService.DNS.equals(kind) ? !oldKey.equalsIgnoreCase(k.key()) : !oldKey.equals(k.key()));
        if (keyChanged && (MonitorHistoryService.DNS.equals(kind) || MonitorHistoryService.PING.equals(kind)
                || MonitorHistoryService.KEYWORD.equals(kind) || MonitorHistoryService.DOMAIN.equals(kind))) {
            // B7 (kw sözleşmesi §12): anahtar kelime izlemesinde alarm anahtarı URL — eski URL'nin açık alarmları kapanır.
            // A3 (2026-11-15): alan adı izlemesinde de — eski alan adının DOMAINMON_* alarmları hemen sessiz kapanır.
            escalationService.resolveOpenAlertsSilently(oldKey, k.types(),
                    MonitorHistoryService.DNS.equals(kind) ? "Sistem (domain değişti)"
                            : MonitorHistoryService.DOMAIN.equals(kind) ? DOMAIN_CHANGED_BY
                            : MonitorHistoryService.KEYWORD.equals(kind) ? KEYWORD_URL_CHANGED_BY : "Sistem (host değişti)", k.owner());
        }
        closeAlertsOnPause(before.get("active") instanceof Boolean b ? b : null, k.active(),
                keyChanged ? oldKey : k.key(), k.types(), k.owner());
        if (keyChanged && MonitorHistoryService.DNS.equals(kind) && permanentDeletion != null && entity instanceof DnsMonitor dm) {
            permanentDeletion.markDnsTargetChanged(dm.getId(), oldKey);   // geri yükleme de alan adını değiştirebilir (2026-11-19)
        }
        if (MonitorHistoryService.DNS.equals(kind)) {
            Object prevExpected = before.get("expectedValue");
            DnsMonitor dns = (DnsMonitor) entity;
            closeDisabledDnsChecks(dns, prevExpected == null ? null : prevExpected.toString(), dns.getPropagationCheck());   // yayılım geri yüklenmez
        }
    }

    /**
     * Geri yüklenen veritabanı sorgu izlemesinin doğrulaması (kaydetmeden ÖNCE): ad tekilliği (tüm takımlarda, K1), bağlantının
     * takımı, sorgu güvenliği, zamanlama ve maliyet ön kontrolü (BLOCK → 400, güncellemeyle aynı — inceleme 2026-10-31, D5).
     * İhlal 400 / 409 (geri yükleme yapılmaz); geçerse etkin aralık ve sorgu özeti yeniden hesaplanır.
     *
     * @return maliyet uyarısı (WARN / bilinmiyor; sorgu değişmediyse ya da denetim kapalıysa {@code null})
     */
    private DbQueryCheckerService.PlanVerdict restoreDbQueryChecks(DbQueryMonitor m, Map<String, Object> before) {
        Object oldName = before.get("name");
        if (oldName != null && !oldName.toString().equals(m.getName()) && dbqRepo().existsDuplicateName(m.getName(), m.getId())) {
            throw dbqDuplicateName();
        }
        DbConnectionProfile p = m.getProfileId() == null ? null : dbQueryConnRepo().findById(m.getProfileId()).orElse(null);
        if (p == null || !Objects.equals(p.getTeamId(), m.getTeamId())) {
            throw DbQueryApiException.field("DBQUERY_CONNECTION_OTHER_TEAM", "profile_id", com.sitemonitor.util.Msg.t(
                    "Bu kaydın bağlantısı artık yok ya da izlemenin takımına ait değil; geri yüklenemez.",
                    "This entry's connection no longer exists or doesn't belong to the monitor's team, so it can't be restored."));
        }
        boolean queryChanged = !Objects.equals(before.get("sqlText"), m.getSqlText())
                || !Objects.equals(String.valueOf(before.get("profileId")), String.valueOf(m.getProfileId()));
        Map<String, String> errs = new LinkedHashMap<>();
        List<Map<String, Object>> violations = dbqGuard(m, p, queryChanged, errs);
        throwDbqErrors(errs, violations, null);
        DbQuerySchedule.Spec spec = DbQuerySchedule.of(m);
        List<DbQuerySchedule.FieldError> problems = DbQuerySchedule.validate(spec, dbqMinInterval(), Instant.now(), dbqHolidays());
        if (problems != null && !problems.isEmpty()) {
            Map<String, String> se = new LinkedHashMap<>();
            String code = null;
            for (DbQuerySchedule.FieldError fe : problems) {
                se.putIfAbsent(fe.field() == null ? "schedule" : fe.field(), fe.message());
                if (code == null && DBQUERY_SCHEDULE_CODES.contains(fe.code())) code = fe.code();
            }
            throwDbqErrors(se, null, code);
        }
        DbQueryCheckerService.PlanVerdict plan = queryChanged ? dbqPlanOnSave(p, m.getSqlText()) : null;
        DbQuerySchedule.apply(spec, m, Instant.now(), dbqHolidays());
        m.setSqlHash(dbqSqlHash(m.getSqlText()));
        return plan;
    }

    /** Geri yüklemede değişen zamanlama alanları (varlık özelliği adları — {@code MonitorHistoryService.changedFields}). */
    private static final Set<String> DBQUERY_SCHEDULE_PROPS = Set.of("scheduleMode", "intervalSeconds", "cronExpression",
            "windowsJson", "blackoutJson", "skipHolidays", "skipDatesJson");

    /**
     * Geri yükleme bir zamanlama alanını değiştirdi (inceleme 2026-10-31, D5 / K6): eski plan ({@code next_run_at}) geçersizdir.
     * Sıfırlama zamanlayıcının hedefli yazımıdır ({@code SchedulerService.dbQueryScheduleChanged}, çalışma zamanı ajanının
     * eklediği metot) — entegratör buraya bağlar. O bağlanana dek plan bir sonraki vade hesabında yenilenir (yeni tanım bir
     * sonraki planlamada uygulanır).
     */
    private void dbqRestoredScheduleChanged(DbQueryMonitor m) {
        if (m != null && m.getId() != null) dbqReplan(m.getId());
    }

    /**
     * Zamanlaması değişen izlemenin planını sıfırlar ({@code next_run_at} + {@code dbquery:<id>} küme vadesi). Hata kaydı
     * bozmaz: plan en geç bir sonraki vade hesabında yenilenir (öne çekilen plan "replanned" yoluyla da düzelir).
     */
    /** Duraklatma / devam ettirme sonrası zamanlayıcı durumu ({@code SchedulerService.dbQueryActiveChanged} — fırlatmaz). */
    private void dbqActiveChanged(long monitorId) {
        try {
            if (schedulerService != null) schedulerService.dbQueryActiveChanged(monitorId);
        } catch (RuntimeException e) {
            log.warn("Veritabanı sorgu izlemesi #{}: duraklatma / devam zamanlayıcıya işlenemedi: {}", monitorId, e.getClass().getSimpleName());
        }
    }

    private void dbqReplan(long monitorId) {
        try {
            if (schedulerService != null) schedulerService.dbQueryScheduleChanged(monitorId);
        } catch (RuntimeException e) {
            log.warn("Veritabanı sorgu izlemesi #{}: zamanlama değişikliği plana işlenemedi — bir sonraki vade hesabında yenilenir: {}",
                    monitorId, e.getClass().getSimpleName());
        }
    }

    /** Geri almada kimlik + zaman künyesi. {@code setUpdatedAt} olmayan türde sessizce geçer. */
    private void touchUpdated(Object entity, HttpSession session) {
        monitorHistory.stampUpdated(entity, session);
        try {
            entity.getClass().getMethod("setUpdatedAt", String.class)
                    .invoke(entity, ISO.format(Instant.now()));
        } catch (Exception ignored) {
            // kolon yok → künye yok; geri alma yine tamamlanır
        }
    }

    private static String noteSuffix(Map<String, Object> body) {
        String note = changeNote(body);
        return note == null ? "" : " — " + note;
    }

    /**
     * Tüm izlemelerin değişiklikleri — yönetici konsolunun tek noktadan sayfalanan akışı.
     *
     * <p>Global admin/AUDIT her şeyi görür; diğer roller {@code viewTeamIds} kesişimiyle sınırlanır.
     * Ekran 2026-08-27'de TÜM takım kullanıcılarına açıldı — kapsam mantığı bu gün için baştan
     * doğru yazılmıştı, uç yeniden yazılmadı.
     *
     * <p><b>{@code teamId} bir SÜZGEÇTİR, kapsam değil.</b> Kapsam koruması ({@code teamScopeAll} /
     * {@code teamIds}) sorguda ayrıca AND'lendiği için yabancı bir takım id'si zaten veri
     * sızdıramaz; yine de sessizce BOŞ liste dönmek yanlış cevap olurdu — kullanıcı süzgecin
     * çalıştığını sanır, o takımda hiç değişiklik olmadığı sonucuna varırdı. Kapsam dışı id
     * açıkça 403 alır.
     *
     * <p>Süzgeç ÜÇ sorguya birden geçer (liste + özet şerit + tür kartları). Yalnız listeye
     * geçseydi yönetici bir takım seçtiğinde rakamlar listeyle çelişirdi.
     */
    @GetMapping("/changes/recent")
    public ResponseEntity<Map<String, Object>> recentChanges(
            @RequestParam(required = false) String kind, @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String actor, @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String q, @RequestParam(required = false) Long resourceId,
            @RequestParam(defaultValue = "true") boolean counts,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");

        // Kapsam DIŞI takım süzgeci: 403. Burada 404 kullanılmaz — takımın varlığı zaten
        // GET /teams ile bilinen bir şey, gizlenecek bir varlık yok (resourceChanges'teki
        // varlık-gizleme gerekçesi bu uçta geçerli değil).
        if (teamId != null && !SessionScope.canViewMonitoring(session, teamId))
            return forbidden("Bu takımın değişikliklerini görme yetkiniz yok");

        ChangeScope cs = changeScope(session, teamId);
        if (cs == null) return ok(Map.of("changes", List.of(), "total", 0));
        TeamActorScope sc = cs.sc(), fl = cs.fl();
        boolean all = cs.all();

        String kindKey = kind == null || kind.isBlank() ? null
                : MonitorHistoryService.KIND_BY_PATH.getOrDefault(kind.toLowerCase(Locale.ROOT), kind.toUpperCase(Locale.ROOT));
        // Duraklatma / sürdürme ayrı olay tipi DEĞİL (active alanını çeviren güncelleme): olay süzgeci
        // desene çevrilir, olay tipi süzgeci kalkar (geri almayla duraklatılan izleme de sayılsın).
        String ev = blankToNull(eventType);
        String activeLike = null;
        if (EVENT_PAUSE.equalsIgnoreCase(String.valueOf(ev))) { activeLike = MonitorChangeLogRepository.ACTIVE_PAUSED; ev = null; }
        else if (EVENT_RESUME.equalsIgnoreCase(String.valueOf(ev))) { activeLike = MonitorChangeLogRepository.ACTIVE_RESUMED; ev = null; }
        var pg = changeLogRepo.search(kindKey, ev, blankToNull(actor), teamId,
                fl.actorIds(), fl.actorNames(),
                blankToNull(from), blankToNull(to), blankToNull(q), resourceId, activeLike,
                all, sc.teamIds(), sc.actorIds(), sc.actorNames(),
                PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200))));

        // Satırın izlemesi SONRADAN silindiyse (ve geri gelmediyse) ekran ölü bağlantı çizmesin — sayfa başına tek sorgu.
        Set<String> deleted = deletedKeys(
                pg.getContent().stream().map(com.sitemonitor.model.MonitorChangeLog::getResourceKind).toList(),
                pg.getContent().stream().map(com.sitemonitor.model.MonitorChangeLog::getResourceId).toList());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changes", pg.getContent().stream().map(r -> {
            Map<String, Object> m = changeRow(r, false);
            m.put("resource_deleted", deleted.contains(r.getResourceKind() + ":" + r.getResourceId()));
            return m;
        }).toList());
        out.put("total", pg.getTotalElements());
        out.put("page", pg.getNumber());
        out.put("size", pg.getSize());
        // counts=false: sayfa çevirmek iki toplama sorgusunu yeniden koşturmasın — konsol sayaçları artık
        // /changes/summary'den (pencere/takım değişince bir kez) okuyor. Varsayılan true: eski çağıranlar aynı yanıtı alır.
        if (counts) {
            out.put("event_counts", eventCounts(blankToNull(from), blankToNull(to), teamId, all, sc, fl));
            out.put("kind_counts", kindCounts(blankToNull(from), blankToNull(to), teamId, all, sc, fl));
        }
        return ok(IdentityMask.forSession(out, session));   // kimlik izi kapısı (2026-09-28c)
    }

    /** Olay süzgecinin türetilmiş değerleri — {@code active} alanını çeviren güncellemeler. */
    static final String EVENT_PAUSE = "PAUSE";
    static final String EVENT_RESUME = "RESUME";
    /** Günlük eğrinin geriye bakabileceği en uzun süre (saatlik kova sayısını sınırlar: ≤ 2160). */
    static final int SUMMARY_DAILY_MAX_DAYS = 90;
    /** "En çok değişen izlemeler" kartındaki satır sayısı. */
    static final int SUMMARY_TOP_RESOURCES = 5;
    /** Kişi süzgecinin seçenek tavanı (kart ilk beşini gösterir). */
    static final int SUMMARY_ACTORS_MAX = 100;

    /**
     * İzleme Değişiklikleri özet kartları (2026-09-28) — seçili pencere + takım için TEK çağrı: olay dağılımı
     * (+ türetilmiş duraklatma/sürdürme), tür kırılımı, günlük eğri, en çok değişen izlemeler, değişiklik yapan kişiler.
     *
     * <p>Liste ucundan AYRI: sayfa çevirmek / tür-olay-kişi-arama süzgeci değiştirmek kartları yeniden hesaplatmaz
     * (tek pod, 100 eşzamanlı kullanıcı). Kapsam, takım süzgeci ve 403 kuralı liste ucuyla
     * BİREBİR aynı ({@link #changeScope}); kartlar listeyle çelişmesin diye aynı tarih ve takım daraltmasını alır.
     *
     * <p>{@code tz}: günlük eğri İSTEMCİNİN takvim gününe kurulur (IANA adı; geçersizse kurum saat dilimi). Sunucu
     * saatlik UTC kovaları toplar — gün sınırını SQL'de UTC'den kesmek İstanbul'da gece yarısı–03:00'ü önceki güne
     * yazardı.
     */
    @GetMapping("/changes/summary")
    public ResponseEntity<Map<String, Object>> changesSummary(
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String tz,
            HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        if (teamId != null && !SessionScope.canViewMonitoring(session, teamId))
            return forbidden("Bu takımın değişikliklerini görme yetkiniz yok");

        Map<String, Object> out = new LinkedHashMap<>();
        ChangeScope cs = changeScope(session, teamId);
        if (cs == null) {
            out.put("total", 0);
            out.put("event_counts", Map.of());
            out.put("kind_counts", Map.of());
            out.put("daily", List.of());
            out.put("top_resources", List.of());
            out.put("actors", List.of());
            return ok(out);
        }
        TeamActorScope sc = cs.sc(), fl = cs.fl();
        boolean all = cs.all();
        String f = blankToNull(from), tt = blankToNull(to);

        Map<String, Object> events = eventCounts(f, tt, teamId, all, sc, fl);
        long total = events.values().stream().mapToLong(v -> v instanceof Number n ? n.longValue() : 0L).sum();
        // Duraklatma/sürdürme GÜNCELLEMELERİN alt kümesi — toplama eklenmez, ayrı anahtar olarak gelir.
        events.put(EVENT_PAUSE, changeLogRepo.countActiveToggles(MonitorChangeLogRepository.ACTIVE_PAUSED, f, tt, teamId,
                fl.actorIds(), fl.actorNames(), all, sc.teamIds(), sc.actorIds(), sc.actorNames()));
        events.put(EVENT_RESUME, changeLogRepo.countActiveToggles(MonitorChangeLogRepository.ACTIVE_RESUMED, f, tt, teamId,
                fl.actorIds(), fl.actorNames(), all, sc.teamIds(), sc.actorIds(), sc.actorNames()));
        out.put("total", total);
        out.put("event_counts", events);
        out.put("kind_counts", kindCounts(f, tt, teamId, all, sc, fl));

        // Günlük eğri: pencerenin en yeni SUMMARY_DAILY_MAX_DAYS günü (pencere daha kısaysa pencerenin kendisi).
        java.time.ZoneId zone = parseZone(tz);
        String floor = ISO.format(Instant.now().minus(SUMMARY_DAILY_MAX_DAYS, ChronoUnit.DAYS));
        String since = f == null || f.compareTo(floor) < 0 ? floor : f;
        Map<String, Long> daily = new TreeMap<>();
        for (Object[] row : changeLogRepo.countByHour(since, tt, teamId,
                fl.actorIds(), fl.actorNames(), all, sc.teamIds(), sc.actorIds(), sc.actorNames())) {
            String day = localDayOfHour(String.valueOf(row[0]), zone);
            if (day != null) daily.merge(day, ((Number) row[1]).longValue(), Long::sum);
        }
        out.put("daily_since", localDayOfHour(since.length() >= 13 ? since.substring(0, 13) : since, zone));
        out.put("daily", daily.entrySet().stream()
                .map(e -> Map.<String, Object>of("day", e.getKey(), "count", e.getValue())).toList());

        // En çok değişen izlemeler: ad/takım kapsamdaki EN YENİ satırdan (tek findAllById), silinmiş bilgisi tek sorgu.
        List<Object[]> top = changeLogRepo.topResources(f, tt, teamId, fl.actorIds(), fl.actorNames(),
                all, sc.teamIds(), sc.actorIds(), sc.actorNames(), PageRequest.of(0, SUMMARY_TOP_RESOURCES));
        Map<Long, com.sitemonitor.model.MonitorChangeLog> latest = latestRows(top, 3);
        Set<String> deleted = deletedKeys(top.stream().map(r -> String.valueOf(r[0])).toList(),
                top.stream().map(r -> ((Number) r[1]).longValue()).toList());
        Map<Long, String> teamNames = top.isEmpty() ? Map.of() : teamNameMap();
        List<Map<String, Object>> resources = new ArrayList<>();
        for (Object[] r : top) {
            var row = latest.get(((Number) r[3]).longValue());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", String.valueOf(r[0]));
            m.put("resource_id", ((Number) r[1]).longValue());
            m.put("resource_name", row == null ? null : row.getResourceName());
            m.put("team_id", row == null ? null : row.getTeamId());
            m.put("team_name", row == null || row.getTeamId() == null ? null : teamNames.get(row.getTeamId()));
            m.put("count", ((Number) r[2]).longValue());
            m.put("deleted", deleted.contains(r[0] + ":" + r[1]));
            resources.add(m);
        }
        out.put("top_resources", resources);

        // Kişiler: kart ilk beşini, kişi süzgeci tamamını (tavanlı) kullanır. Ad-soyad en yeni satırdan.
        List<Object[]> actors = changeLogRepo.topActors(f, tt, teamId, fl.actorIds(), fl.actorNames(),
                all, sc.teamIds(), sc.actorIds(), sc.actorNames(), PageRequest.of(0, SUMMARY_ACTORS_MAX));
        Map<Long, com.sitemonitor.model.MonitorChangeLog> actorRows = latestRows(actors, 2);
        List<Map<String, Object>> people = new ArrayList<>();
        for (Object[] a : actors) {
            var row = actorRows.get(((Number) a[2]).longValue());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("actor", String.valueOf(a[0]));
            m.put("actor_id", row == null ? null : row.getActorId());
            m.put("actor_name", row == null ? null : row.getActorName());
            m.put("count", ((Number) a[1]).longValue());
            people.add(m);
        }
        out.put("actors", people);
        return ok(out);
    }

    /** Konsol uçlarının (liste + özet) ortak kapsamı; {@code null} = kapsam boş, hiçbir şey görünmez. */
    private record ChangeScope(boolean all, TeamActorScope sc, TeamActorScope fl) {}

    private ChangeScope changeScope(HttpSession session, Long teamId) {
        boolean all = SessionScope.seesAllMonitoring(session);
        List<Long> view = SessionScope.viewTeamIdsWithGrants(session);   // + erişim paylaşımı (2026-10-12)
        if (!all && (view == null || view.isEmpty())) return null;
        // Kapsam (2026-09-25): izlemenin takımı VEYA değişikliği yapan ekip üyesi — takımı boş satırlar
        // (envanter türevi / sentetik) takım arkadaşının değişikliği olarak da görünür. Boş IN listeleri
        // kukla değerle korunur (TeamActorScope).
        TeamActorScope sc;
        if (all) sc = TeamActorScope.unrestricted();
        else {
            // Aktör dalı (takımsız satır + o takım üyesinin değişikliği) KENDİ görüş kapsamıyla (2026-10-12): paylaşım
            // takımının üyelerinin başka takımların takımsız izlemelerinde yaptığı değişiklikler sızmasın. Paylaşılan
            // takımlar yalnız takım dalına eklenir.
            List<Long> own = SessionScope.viewTeamIds(session);
            TeamActorScope actors = TeamActorScope.ofTeams(own == null ? view : own, appUserRepo);
            sc = new TeamActorScope(false, view, actors.actorIds(), actors.actorNames());
        }
        // Takım SÜZGECİ aynı kuralla: o takımın izlemesi VEYA o takım üyesinin değişikliği.
        TeamActorScope fl = teamId == null ? TeamActorScope.unrestricted() : TeamActorScope.ofTeams(List.of(teamId), appUserRepo);
        return new ChangeScope(all, sc, fl);
    }

    /** Özet şerit: olay tipi → adet (seçili pencere + kapsam + takım süzgeci). */
    private Map<String, Object> eventCounts(String from, String to, Long teamId, boolean all, TeamActorScope sc, TeamActorScope fl) {
        Map<String, Object> counts = new LinkedHashMap<>();
        for (Object[] row : changeLogRepo.countByEventType(from, to, teamId,
                fl.actorIds(), fl.actorNames(), all, sc.teamIds(), sc.actorIds(), sc.actorNames())) {
            counts.put(String.valueOf(row[0]), row[1]);
        }
        return counts;
    }

    /**
     * Tür kartları: (tür → olay → adet). Sayfalanan listeden türetilemez (o yalnız görünen
     * sayfayı taşır); kartlar seçili zaman penceresinin TAMAMINI özetler.
     */
    private Map<String, Map<String, Object>> kindCounts(String from, String to, Long teamId, boolean all, TeamActorScope sc, TeamActorScope fl) {
        Map<String, Map<String, Object>> byKind = new LinkedHashMap<>();
        for (Object[] row : changeLogRepo.countByKindAndEventType(from, to, teamId,
                fl.actorIds(), fl.actorNames(), all, sc.teamIds(), sc.actorIds(), sc.actorNames())) {
            byKind.computeIfAbsent(String.valueOf(row[0]), k -> new LinkedHashMap<>())
                  .put(String.valueOf(row[1]), row[2]);
        }
        return byKind;
    }

    /**
     * "TÜR:id" kümesi — verilen kaynaklardan ŞU AN silinmiş olanlar: en son geçmiş satırı DELETE olanlar
     * ({@link MonitorChangeLogRepository#findDeletedAmong}; geri yükleme / aynı kimlikle yeniden oluşturma / sürdürme
     * hükmü kaldırır). Liste, özet kartı ve tekil ayrıntı AYNI kuralı buradan alır. Boş listede sorgu açılmaz.
     *
     * <p>Canlı tabloya bakılmaz, geçmiş tablosu esas: silme ve geri gelme yollarının hepsi buraya satır yazıyor
     * (envanter çöp kutusu DELETE/RESTORE, standalone DNS canlandırma CREATE, türev Port/DNS sürdürme UPDATE) ve
     * canlı kontrol 12 türün her birine ayrı, "silinmiş" anlamı farklı (kalıcı silme / deleted_at / çöp kutusu /
     * duraklatma) bir sorgu demekti.
     */
    private Set<String> deletedKeys(Collection<String> kinds, Collection<Long> ids) {
        Set<String> kindSet = new LinkedHashSet<>();
        for (String k : kinds) if (k != null) kindSet.add(k);
        Set<Long> uniq = new LinkedHashSet<>();
        for (Long id : ids) if (id != null) uniq.add(id);
        if (uniq.isEmpty() || kindSet.isEmpty()) return Set.of();
        Set<String> out = new HashSet<>();
        List<Object[]> rows = changeLogRepo.findDeletedAmong(kindSet, uniq);
        for (Object[] r : rows == null ? List.<Object[]>of() : rows) out.add(r[0] + ":" + r[1]);
        return out;
    }

    /** Toplama satırlarının {@code idCol} sütunundaki satır kimlikleri → satırlar (tek sorgu). */
    private Map<Long, com.sitemonitor.model.MonitorChangeLog> latestRows(List<Object[]> agg, int idCol) {
        if (agg == null || agg.isEmpty()) return Map.of();
        List<Long> ids = agg.stream().map(r -> ((Number) r[idCol]).longValue()).toList();
        Map<Long, com.sitemonitor.model.MonitorChangeLog> out = new HashMap<>();
        List<com.sitemonitor.model.MonitorChangeLog> rows = changeLogRepo.findAllById(ids);
        for (var r : rows == null ? List.<com.sitemonitor.model.MonitorChangeLog>of() : rows) out.put(r.getId(), r);
        return out;
    }

    /** İstemcinin IANA saat dilimi; boş/geçersizse kurum saat dilimi (sessiz — eğri yine çizilir). */
    private static java.time.ZoneId parseZone(String tz) {
        if (tz == null || tz.isBlank() || tz.length() > 64) return ORG_ZONE;
        try { return java.time.ZoneId.of(tz.trim()); } catch (Exception e) { return ORG_ZONE; }
    }

    /** UTC saat kovası ("yyyy-MM-ddTHH") → verilen dilimde yerel gün ("yyyy-MM-dd"); bozuksa null. */
    static String localDayOfHour(String hourKey, java.time.ZoneId zone) {
        try {
            return LocalDateTime.parse(hourKey.substring(0, 13) + ":00:00", LDT)
                    .atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate().toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Geçmiş satırının API biçimi. {@code changes}/{@code snapshot} HAM JSON metni olarak taşınır. */
    private Map<String, Object> changeRow(com.sitemonitor.model.MonitorChangeLog r, boolean withSnapshot) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", r.getSeq());
        m.put("kind", r.getResourceKind());
        m.put("resource_id", r.getResourceId());
        m.put("resource_name", r.getResourceName());
        m.put("event_type", r.getEventType());
        m.put("team_id", r.getTeamId());
        m.put("team_name", r.getTeamId() == null ? null : teamNameMap().get(r.getTeamId()));
        m.put("actor", r.getActor());
        m.put("actor_id", r.getActorId());
        m.put("actor_name", r.getActorName());
        m.put("ip_address", r.getIpAddress());
        m.put("user_agent", r.getUserAgent());
        m.put("changes", r.getChanges());
        m.put("note", r.getNote());
        m.put("at", r.getCreatedAt());
        if (withSnapshot) m.put("snapshot", r.getSnapshot());
        return m;
    }

    /** Oturum sahibinin kendi takımı (session "teamId"). */
    private static Long sessionTeamId(HttpSession session) {
        Object v = session != null ? session.getAttribute("teamId") : null;
        if (v instanceof Number n) return n.longValue();
        if (v != null) { try { return Long.valueOf(v.toString().trim()); } catch (Exception ignored) {} }
        return null;
    }

    /**
     * Liste satırlarına {@code can_check} (2026-09-29): bu oturum bu izlemeyi ELLE KONTROL edebilir mi — tetik ucunun
     * ({@code POST …/{id}/check}) kapısıyla AYNI kural ({@link SessionScope#canOperateTeam}, satırın ETKİN takımı
     * {@code team_id}). Arayüz toplu "Şimdi Kontrol Et (N)" sayacını ve kuyruğunu buna göre kurar: kapsamlı yönetici (AD
     * ADMIN, rol dizesi "ADMIN" ama takım kapsamlı) görebildiği ama çalıştıramadığı satırı (ör. UG takımı olarak gördüğü
     * envanter-türevi Port/DNS) sayıya katmaz ve 403 yemez. Kural yalnız burada; arayüz rol dizesinden türetmez.
     */
    private static List<Map<String, Object>> withCheckFlag(HttpSession session, List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            Object t = row.get("team_id");
            Long team = t instanceof Number n ? Long.valueOf(n.longValue()) : null;
            // 2026-10-12 (takım erişim paylaşımı): üç bayrak üç uç kapısıyla AYNI — çalıştır (tetik/tanıla), düzenle
            // (güncelle), sil. Arayüz düğmeleri rol dizesinden değil bunlardan çizer.
            row.put("can_check", SessionScope.canExecuteTeam(session, team));
            boolean edit = SessionScope.canOperateTeam(session, team);
            row.put("can_edit", edit);
            row.put("can_delete", SessionScope.canDeleteTeamResource(session, team));
            // Yalnız paylaşımla görülen satır (2026-10-12): okuma rozeti / sekmeler için; diğerinde alan YOK
            if (SessionScope.viewableOnlyByGrant(session, team)) row.put("shared_access", true);
            else row.remove("shared_access");
            // Düzenleyebilir ama KENDİ kapsamı değil (yalnız paylaşımla yazıyor) → takım ve bildirim yönlendirmesi kilitli
            // (inceleme 5). Sunucu korumasıyla (guardSharedNotificationFields / resolveTeamChange) AYNI ölçüt: görebildiği
            // ama yönetemediği takıma paylaşımla yazan AUDIT / kapsamlı yönetici de kilitli form görür, 403 yemez.
            if (edit && !SessionScope.canOperateTeamOwn(session, team)) row.put("routing_locked", true);
            else row.remove("routing_locked");
        }
        return rows;
    }

    /**
     * Bildirim YÖNLENDİRMESİ alanları — paylaşımla yazan kişi değiştiremez. {@code criticalDays} (inceleme 6): alan adı
     * izlemesinde alarm SEVİYESİNİ belirler (kalan gün ≤ eşik → CRITICAL → eskalasyon kişileri + nöbetçi) — alarm
     * seviyesinin karşılığı. Bu alanı taşımayan türde gövdeden düşer.
     */
    private static final List<String> SHARED_NOTIFY_KEYS =
            List.of("notifyEmail", "notifyWebhook", "notificationGroupId", "nocNotify", "nocGroupIds", "alertLevel", "criticalDays");

    /**
     * Takım erişim paylaşımı (2026-10-12): bildirim YÖNLENDİRMESİ paylaşılmaz. Kayda yalnız paylaşımla yazabilen kişinin
     * gövdesindeki bildirim alanları (e-posta / webhook anahtarı, bildirim grubu, 7/24) KAYITLI değerle aynıysa gövdeden
     * düşürülür (tam yük gönderen form), farklıysa 403. Kendi kapsamıyla (üyelik / yönetim) yazan kullanıcıda hiçbir şey
     * değişmez. Varlıkta olmayan alan (tür o ayarı taşımıyor) yok sayılır.
     */
    static void guardSharedNotificationFields(HttpSession session, Long teamId, Map<String, Object> body, Object entity) {
        if (body == null || entity == null || SessionScope.canOperateTeamOwn(session, teamId)) return;
        org.springframework.beans.BeanWrapper bw = new org.springframework.beans.BeanWrapperImpl(entity);
        for (String key : SHARED_NOTIFY_KEYS) {
            if (!body.containsKey(key)) continue;
            if (!bw.isReadableProperty(key)) { body.remove(key); continue; }
            if (!sameNotifyValue(key, body.get(key), bw.getPropertyValue(key))) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Takım erişim paylaşımıyla bildirim ayarları (e-posta / webhook, alarm seviyesi, kritik gün eşiği, bildirim grubu, 7/24) "
                                + "değiştirilemez; bunları izlemenin takımı değiştirebilir.",
                        "Notification settings (email / webhook, alert level, critical-days threshold, notification group, 24/7) can't be "
                                + "changed through team access sharing; the monitor's team can change them."));
            }
            body.remove(key);
        }
    }

    /** Gönderilen ile kayıtlı bildirim değeri aynı mı — varsayılan / boş eşdeğerleri normalleştirilir. */
    static boolean sameNotifyValue(String key, Object sent, Object stored) {
        return switch (key) {
            // e-posta / webhook: null = açık (gönderim tarafı !Boolean.FALSE.equals ile okur)
            case "notifyEmail", "notifyWebhook" -> !Boolean.FALSE.equals(sent) == !Boolean.FALSE.equals(stored);
            // 7/24: null = kapalı
            case "nocNotify" -> Boolean.TRUE.equals(sent) == Boolean.TRUE.equals(stored);
            // Alarm seviyesi (eskalasyon kontaklarının alıcıya girip girmediği): null / geçersiz / WARNING = WARNING
            case "alertLevel" -> java.util.Objects.equals(com.sitemonitor.model.MonitorAlertPrefs.normalize(sent),
                    com.sitemonitor.model.MonitorAlertPrefs.normalize(stored));
            case "notificationGroupId" -> java.util.Objects.equals(groupIdOf(sent), groupIdOf(stored));
            // Veritabanı sorgu izlemesinin bağlantısı (geri yükleme karşılaştırması): durum kaydı JSON'u Integer, canlı kayıt Long
            case "profileId" -> java.util.Objects.equals(groupIdOf(sent), groupIdOf(stored));
            // Kritik gün eşiği: yalnız SAYI uygulanır (applyDomainFields, en az 1) — sayı olmayan gönderim kaydı değiştirmez
            // kayıtlı null = 7 (DomainCheckerService / DomainExpiryReminderService ile aynı; form da `?? 7` gönderir)
            case "criticalDays" -> !(sent instanceof Number n)
                    || Math.max(1, n.intValue()) == (stored instanceof Number s ? s.intValue() : 7);
            // 7/24 grupları KÜME olarak: "2,1" ile [1, 2] aynı seçim
            case "nocGroupIds" -> new java.util.TreeSet<>(com.sitemonitor.service.noc.NocGroupIds.fromBody(sent))
                    .equals(new java.util.TreeSet<>(com.sitemonitor.service.noc.NocGroupIds.fromBody(stored)));
            default -> java.util.Objects.equals(sent, stored);
        };
    }

    /** Bildirim grubu kimliği: sayı ya da sayısal metin → Long; boş → null; başka değer kendisi (eşleşmez). */
    private static Object groupIdOf(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return Long.valueOf(n.longValue());
        String s = v.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return s;
        }
    }

    /**
     * Liste satırlarına {@code can_diagnose} (2026-10-05, ping / port / DNS uçtan uca tanılaması + alan adı "Sorun Tanıla"):
     * {@code can_check} + {@code diagnostics.run/execute} — tanılama ucunun ({@code NetworkMonitorDiagnosticsController},
     * alan adında {@code POST /api/admin/diagnostics/domain-expiry}) kapısıyla AYNI kural; HTTP/keyword listesiyle aynı
     * desen. İzin istek başına BİR KEZ değerlendirilir, ek sorgu yok. EK alan.
     */
    private List<Map<String, Object>> withDiagnoseFlag(HttpSession session, List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = withCheckFlag(session, rows);
        boolean diagPerm = permissionService.allows(session, "diagnostics.run", "execute");
        for (Map<String, Object> row : out) row.put("can_diagnose", diagPerm && Boolean.TRUE.equals(row.get("can_check")));
        return out;
    }

    /** Serbest-form izleme (keyword/ping) üzerinde yazma/çalıştırma kapsamı:
     *  global admin → her takım; TEAM_ADMIN → yönetim kapsamındaki takımlar; USER → kendi takımı. */
    /** Tetik / tanılama kapısı (2026-10-12): işletebilen ya da takım erişim paylaşımında EXECUTE+ ({@link SessionScope#canExecuteTeam}). */
    private boolean canExecuteTeam(HttpSession session, Long teamId) {
        return SessionScope.canExecuteTeam(session, teamId);
    }

    private boolean canOperateTeam(HttpSession session, Long teamId) {
        // Kural TEK kaynakta (2026-09-27): 7/24 aç/kapa ucu (NocController) da aynı kapıyı kullanıyor.
        // USER: ÜYESİ olduğu HER takım (2026-09-18) — eskiden yalnız birincil takımdı; çok takımlı
        // kullanıcı ikincil takımına izleme ekleyemiyor, seçtiği takım sessizce birincile düşüyordu.
        return SessionScope.canOperateTeam(session, teamId);
    }

    /**
     * Bir izlemenin ETKİN takımı — yetki ve gösterim için TEK doğruluk kaynağı.
     *
     * <p>Envanter-türevi satırın ({@code standalone != true}) takımı ENVANTERİN takımıdır.
     * Satırdaki {@code team_id} yalnız lazy-provision anında kopyalanır ve bir daha ASLA
     * tazelenmez: ne {@code transferInventory}, ne {@code updateInventory}, ne
     * {@code MonitoringGroupBackfill} (yalnız NULL doldurur), ne de bir zamanlanmış iş dokunur.
     *
     * <p>Sonuç, envanter başka takıma taşındığında ikiye bölünen bir gerçeklikti: liste satırı
     * YENİ takımın adını yazıyordu (ad domain→envanter eşlemesinden geliyor) ama {@code team_id}
     * ESKİ takımdı. Yeni takım kendi kaydını düzenleyemiyor (403, kartta düğme çizilmiyor —
     * dba22f1a'nın düzelttiği şikâyetin aynısı), eski takım ise listede göremediği satırı id ile
     * yönetmeye devam edebiliyordu.
     *
     * <p>Ad ile kimliği AYNI kaynaktan beslemek bu ayrışmayı yapısal olarak imkânsız kılar:
     * {@code enrich*} bu değeri {@code team_id} olarak döndürür, yetki kapıları da aynı değeri
     * kullanır, dolayısıyla frontend'in {@code isOwnTeam} karşılaştırması kendiliğinden doğrular.
     *
     * <p>Standalone satır envanterden bağımsızdır; onun takımı kendi alanıdır. Envanter kaydı
     * yoksa (silinmiş/pasif) saklanan değere düşülür — kapsamı daraltmak yetkiyi kaybettirirdi.
     */
    private Long effectiveTeam(String domain, Boolean standalone, Long storedTeamId) {
        if (Boolean.TRUE.equals(standalone) || domain == null) return storedTeamId;
        return effectiveTeamFrom(domain, standalone, storedTeamId, inventoryRepo.findByDomain(domain).orElse(null));
    }

    /**
     * {@link #effectiveTeam}'in envanter satırı ZATEN elde olan sürümü (2026-11-06, performans PF2 #3): Port / DNS listesi
     * satır başına {@code findByDomain} koşuyordu (N+1); liste envanteri zaten belleğe okuduğu için türev satırın envanter
     * kaydı ({@code inv} — alan adı {@code domain} ile birebir aynı satır) çağıran tarafından verilir. Kural birebir: bağımsız
     * satır ya da alan adı yok → saklanan takım; envanter satırının takımı doluysa o, değilse saklanan takım.
     */
    static Long effectiveTeamFrom(String domain, Boolean standalone, Long storedTeamId, CertificateInventory inv) {
        if (Boolean.TRUE.equals(standalone) || domain == null) return storedTeamId;
        Long invTeam = inv == null ? null : inv.getTeamId();
        return invTeam != null ? invTeam : storedTeamId;
    }

    /**
     * Port ve DNS mükerrer kapıları TAKIMLAR ARASIDIR (2026-09-28 incelemesi; diğer yedi tür takım başınadır):
     * host:port ve (alan adı, kayıt tipi) kurulum genelinde tekil. Engelleyen izlemenin SAHİBİ takımı iletide
     * ADIYLA söylenir — envanter mükerrer 409'uyla aynı ilke, kullanıcı kime başvuracağını bilsin. KARAR değişmez;
     * sahibi çözülemezse çağıran eski iletiyi kullanır ({@code null}).
     */
    private String teamNameOf(Long teamId) {
        return teamId == null ? null : teamRepo.findById(teamId).map(Team::getName).orElse(null);
    }

    /** host:port mükerrer iletisi — aktif engelleyen önce, yoksa duraklatılmış standalone; {@code excludeId} (düzenlenen) hariç. */
    private String portDuplicateMsg(String host, int port, Long excludeId, String fallback) {
        String owner = java.util.stream.Stream.concat(
                        portMonitorRepo.findByHostAndPortAndActiveTrue(host, port).stream(),
                        portMonitorRepo.findByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull(host, port).stream())
                .filter(r -> excludeId == null || !excludeId.equals(r.getId()))
                .map(r -> teamNameOf(effectiveTeam(r.getHost(), r.getStandalone(), r.getTeamId())))
                .filter(Objects::nonNull).findFirst().orElse(null);
        if (owner == null) return fallback;
        return com.sitemonitor.util.Msg.t(
                "Bu host:port zaten '" + owner + "' ekibi tarafından izleniyor; mükerrer port izlemesi oluşturulamaz. "
                        + "İzlemenin sizin ekibinizde olması gerekiyorsa o ekiple ya da bir global yöneticiyle görüşün.",
                "This host:port is already monitored by the '" + owner + "' team; a duplicate port monitor can't be created. "
                        + "If the monitor should belong to your team, contact that team or a global administrator.");
    }

    /** (alan adı, kayıt tipi) mükerrer iletisi — standalone DNS izlemesinin takımı kendi alanıdır. */
    private String dnsDuplicateMsg(DnsMonitor clash, String fallback) {
        String owner = teamNameOf(clash.getTeamId());
        if (owner == null) return fallback;
        return Boolean.FALSE.equals(clash.getActive())
                ? com.sitemonitor.util.Msg.t(
                    "Bu (domain, kayıt tipi) için '" + owner + "' ekibinin duraklatılmış bir izlemesi var; yenisini eklemek yerine onu sürdürün (ekibiniz değilse o ekiple görüşün).",
                    "There's a paused monitor for this (domain, record type) belonging to the '" + owner + "' team; resume it instead of adding a new one (if it isn't your team, contact that team).")
                : com.sitemonitor.util.Msg.t(
                    "Bu (domain, kayıt tipi) zaten '" + owner + "' ekibi tarafından izleniyor; mükerrer DNS monitörü oluşturulamaz. "
                            + "İzlemenin sizin ekibinizde olması gerekiyorsa o ekiple ya da bir global yöneticiyle görüşün.",
                    "This (domain, record type) is already monitored by the '" + owner + "' team; a duplicate DNS monitor can't be created. "
                            + "If the monitor should belong to your team, contact that team or a global administrator.");
    }

    /**
     * Duraklatma (active true→false) açık alarmları SESSİZCE kapatır — envanterin
     * {@code closeAlertsOnDeactivate} eşleniği. Dokuz izleme türünde yoktu: sweep'ler
     * {@code findByActiveTrue} yüklediğinden duraklatılan monitörün ne kurtarması ne re-alert'i
     * koşuyor, açık olay alarm geçmişi/olaylar/haftalık kesinti rollup'ında süresi büyüyerek
     * SONSUZA kadar açık kalıyordu.
     */
    private void closeAlertsOnPause(Boolean wasActive, Object nextActive, String key, Set<String> types,
                                    Map<String, Object> ownerCtx) {
        if (Boolean.TRUE.equals(wasActive) && Boolean.FALSE.equals(nextActive) && key != null) {
            escalationService.resolveOpenAlertsSilently(key, types, "Sistem (izleme duraklatıldı)", ownerCtx);
        }
    }

    /**
     * D-b1 (2026-09-29): izlemenin sahiplik bağlamı — sweep kalemlerinin yazdığıyla aynı ({@code monitor_id}; bağımsız
     * izlemede {@code team_id} / {@code standalone}). Silme / duraklatma / anahtar değişikliği yalnız BU izlemenin olayını
     * kapatır ({@link EscalationService#resolveOpenAlertsSilently(String, java.util.Collection, String, Map)}); aynı
     * anahtardaki başka takımın olayı açık kalır.
     */
    private static Map<String, Object> ownerCtx(Long monitorId, Long teamId, Boolean standalone) {
        Map<String, Object> c = new java.util.HashMap<>();
        if (monitorId != null) c.put("monitor_id", monitorId);
        if (teamId != null) c.put("team_id", teamId);
        if (Boolean.TRUE.equals(standalone)) c.put("standalone", true);
        return c;
    }

    /** Port/DNS: takım damgası YALNIZ bağımsız izlemede (SchedulerService.alarmTeamOf ile aynı kural). */
    private static Map<String, Object> ownerCtxDual(Long monitorId, Boolean standalone, Long teamId) {
        return ownerCtx(monitorId, Boolean.TRUE.equals(standalone) ? teamId : null, standalone);
    }

    /** Oluştururken hedef takımı çözer: global admin istediğini (veya takımsız) atar; diğerleri
     *  yalnız iş görebildikleri bir takıma — değilse kendi takımlarına düşer. */
    private Long resolveWriteTeam(HttpSession session, Map<String, Object> body) {
        Long requested = body.get("teamId") instanceof Number n ? n.longValue() : null;
        if (SessionScope.isGlobalAdmin(session)) return requireExistingTeam(requested);
        if (requested != null && canOperateTeam(session, requested)) return requested;
        // Açıkça istenen ama iş görülemeyen takım: SESSİZCE birincile düşmek yerine reddet (2026-09-18).
        // Kullanıcı "X takımına ekledim" sanıp Y'de bulurdu; eski istemciler teamId göndermez → etkilenmez.
        if (requested != null) throw new SecurityException("Bu takıma izleme ekleme yetkiniz yok");
        return sessionTeamId(session);
    }

    /**
     * Takım kimliği gerçekten var mı (2026-09-28, O3): silinmiş/uydurma takıma yazılan izleme "sahipli" görünür ama
     * alarmı ne takım adresine ne kişiye gider → 400. Global yönetici dalında (kapsamlı kullanıcı zaten kendi kapsamındaki
     * takımlarla sınırlı — keşif sızıntısı yok).
     */
    private Long requireExistingTeam(Long teamId) {
        if (teamId != null && !teamRepo.existsById(teamId)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Seçilen takım bulunamadı — geçerli bir takım seçin.", "The selected team doesn't exist — choose a valid team."));
        }
        return teamId;
    }

    /** Güncellemede takım değişimini çözer: admin serbest; diğerleri yalnız iş görebildikleri
     *  bir takıma taşıyabilir — yetkisiz/null hedef yok sayılır (mevcut takım korunur). */
    private Long resolveTeamChange(HttpSession session, Long current, Object requestedRaw) {
        Long requested = requestedRaw instanceof Number n ? n.longValue() : null;
        // Takım ZORUNLU: admin bile null'a çekemez → null gelirse mevcut takım korunur.
        if (SessionScope.isGlobalAdmin(session)) {
            // Takım DEĞİŞİYORSA hedef gerçekten var olmalı (2026-09-28): silinmiş/uydurma kimliğe taşınan izleme
            // sahipsiz kalır — alarmı ne takım adresine ne kişiye gider. Değişmeyen takım denetlenmez.
            if (requested != null && !requested.equals(current)) requireExistingTeam(requested);
            return requested != null ? requested : current;
        }
        if (requested == null || requested.equals(current)) return current;
        // Paylaşımı olmayan kullanıcı: eski kural AYNEN (hedefi işletebiliyorsa taşınır, değilse sessizce yok sayılır)
        if (SessionScope.grantViewTeamIds(session).isEmpty()) {
            return canOperateTeam(session, requested) ? requested : current;
        }
        // Takım DEĞİŞİMİ erişim paylaşımıyla yapılamaz (2026-10-12): hem eski hem yeni takımda KENDİ kapsamı (üyelik /
        // yönetim) gerekir. EDIT paylaşımı alan kişi paylaşan takımın izlemesini kendi takımına taşıyamaz, kendi
        // izlemesini de paylaşan takıma itemez.
        if (SessionScope.canOperateTeamOwn(session, requested)
                && (current == null || SessionScope.canOperateTeamOwn(session, current))) return requested;
        // Reddin sebebi paylaşımsa SESSİZ KALINMAZ: istemci "kaydedildi" deyip takımı değişmemiş bırakmasın → 403 (hiçbir
        // alan kaydedilmez — çağıran kaydetmeden önce burada durur).
        boolean grantInvolved = (current != null && !SessionScope.canOperateTeamOwn(session, current))
                || SessionScope.canOperateTeam(session, requested);
        if (grantInvolved) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Takım erişim paylaşımıyla açılan izlemenin takımı değiştirilemez; paylaşılan takıma da izleme taşınamaz. "
                            + "Takım değişikliğini kaydın takımından biri ya da takım yöneticisi yapabilir.",
                    "A monitor opened through team access sharing can't be moved to another team, and monitors can't be moved into a "
                            + "sharing team. Someone in the record's team or a team manager can change the team."));
        }
        return current;
    }

    /** Grup createdBy / audit için oturum kullanıcı adı. */
    private static String actor(HttpSession session) {
        Object u = session != null ? session.getAttribute("username") : null;
        return u != null ? u.toString() : "system";
    }

    private ResponseEntity<Map<String, Object>> notFound(String msg) {
        return ResponseEntity.status(404).body(Map.of("success", false, "error", msg));
    }

    /**
     * Görünmeyen izleme YOK sayılır (kapı incelemesi 2026-11-15): çalıştırma / yazma uçları önce görüş kapsamını
     * ({@link SessionScope#canViewMonitoring}) sorar — görünmeyen izleme 404 (403 varlığı sızdırıyordu; kimliği tahmin eden
     * kullanıcı başka takımın izlemesinin VARLIĞINI öğreniyordu, her deneme bir ACCESS_DENIED kaydı yazıyordu). Görünüp
     * çalıştırılamayan izleme (VIEW paylaşımı, 7/24 operatörü) 403 kalır. {@code PageResourceImageController} deseni.
     * Görünüyorsa null.
     */
    private ResponseEntity<Map<String, Object>> hiddenMonitor(HttpSession session, Long teamId) {
        return SessionScope.canViewMonitoring(session, teamId) ? null
                : notFound(com.sitemonitor.util.Msg.t("İzleme bulunamadı", "Monitor not found"));
    }

    /**
     * "k6 yok" yanıtının metni (2026-10-30): desteklenmeyen sürüm (ör. 0.49) "bulunamadı" demez. Elle kurulan / taklit
     * servislerde metin yoksa eski sabit metin.
     */
    private String k6UnavailableMessage() {
        String m = scriptedChecker.unavailableMessage();
        return m != null && !m.isBlank() ? m
                : com.sitemonitor.util.Msg.t("k6 bulunamadı — Sentetik İzleme devre dışı (bu ortamda k6 binary'si yok).",
                        "k6 not found — Synthetic Monitoring is disabled (there is no k6 binary in this environment).");
    }

    private ResponseEntity<Map<String, Object>> badRequest(String msg) {
        return ResponseEntity.badRequest().body(Map.of("success", false, "error", msg));
    }

    private ResponseEntity<Map<String, Object>> forbidden(String msg) {
        return ResponseEntity.status(403).body(Map.of("success", false, "error", msg));
    }

    /**
     * Ping host'u (2026-10-08, güvenlik denetimi): host doğrudan {@code ping} argv'sine gider; '-' ile başlayan değer
     * ping'e SEÇENEK olarak geçerdi. Yeni girdi ana bilgisayar adı / IPv4 / IPv6 olmalı → aksi 400 VALIDATION_FAILED
     * ({@code fields.host}). Koşumda '-' ile başlayan saklı host ayrıca reddedilir ({@link PingCheckerService#check}).
     */
    private static void requireValidPingHost(String host) {
        if (PingCheckerService.startsWithDash(host)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("host", com.sitemonitor.util.Msg.t(
                    "Host '-' ile başlayamaz (ping komutu bunu bir seçenek olarak okur). Bir ana bilgisayar adı (ör. sunucu.ornek.com) ya da IP adresi girin.",
                    "The host can’t start with '-' (the ping command would read it as an option). Enter a host name (e.g. server.example.com) or an IP address."));
        }
        if (!PingCheckerService.isValidHost(host)) {
            String shown = host == null ? "" : host.replaceAll("\\p{Cntrl}", "?");
            if (shown.length() > 80) shown = shown.substring(0, 80) + "…";
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("host", com.sitemonitor.util.Msg.t(
                    "Host geçersiz: '" + shown + "'. Yalnız ana bilgisayar adı (ör. sunucu.ornek.com) ya da IP adresi girin — https://, yol, port ya da boşluk olmadan.",
                    "Invalid host: '" + shown + "'. Enter only a host name (e.g. server.example.com) or an IP address — without https://, a path, a port or spaces."));
        }
    }

    /**
     * Grup + etiket zorunlu (2026-09-18, ürün kararı): "grup bilgisi olmayan izleme olmamalı, etiketi
     * olmayan izleme olmamalı". Dokuz tür + envanter aynı kuralı uygular. Oluşturmada alan YOK ya da
     * boş → 400; güncellemede yalnız GÖNDERİLİP boş bırakılmışsa 400 (kısmi PUT'lar — ör. excludePatterns —
     * anahtarı hiç taşımaz, onlara dokunulmaz). Sunucu tarafı kapı: form doğrulaması atlanabilir.
     */
    private ResponseEntity<Map<String, Object>> requireGroupAndTags(Map<String, Object> body, boolean create) {
        boolean groupMissing = create ? blank(body.get("groupName")) : (body.containsKey("groupName") && blank(body.get("groupName")));
        if (groupMissing) return badRequest("Grup seçimi zorunludur; izleme kaydedilemez.");
        boolean tagsMissing = create ? blank(body.get("tags")) : (body.containsKey("tags") && blank(body.get("tags")));
        if (tagsMissing) return badRequest("En az bir etiket zorunludur; izleme kaydedilemez.");
        return null;
    }

    private static boolean blank(Object o) {
        return o == null || o.toString().isBlank();
    }

    /** URL alan türlerde (sayfa/http/keyword) host çıkarılamayan girdi reddedilir — şemasız URL
     *  kontrol edilemez ve eskiden sessizce "kesinti" alarmı üretiyordu (2026-08-04). */
    private static final String INVALID_URL_MSG =
            "Geçersiz URL: geçerli bir host yok (örn. https://example.com)";

    // ── İzleme Grupları — TAKIM + izleme TÜRÜ bazlı; kullanıcı yalnız KENDİ takım(lar)ının gruplarını görür/rename eder ──

    /** Kapsam-filtreli grup listesi (form autocomplete + yönetim). teamId/type ile daraltılır — server-side team filtresi. */
    @GetMapping("/groups")
    public ResponseEntity<Map<String, Object>> listGroups(
            @RequestParam(required = false) Long teamId, @RequestParam(required = false) String type, HttpSession session) {
        permissionService.require(session, "monitoring.group", "view");
        List<Long> scope = SessionScope.monitoringViewTeamIds(session);   // null = global admin / 7/24 operatörü (tüm takımlar)
        if (teamId != null && !SessionScope.seesAllMonitoring(session) && (scope == null || !scope.contains(teamId)))
            return forbidden("Bu takımın gruplarını görme yetkiniz yok");
        return ok(monitoringGroupService.listForScope(scope, teamId, blank(type) ? null : type.trim()));
    }

    /** Takımın kullanımdaki etiketleri (tüm izleme türleri + envanter) — form autocomplete (2026-09-22). Aynı yetki kapısı: takım görünür olmalı. */
    @GetMapping("/tags")
    public ResponseEntity<Map<String, Object>> listTags(@RequestParam Long teamId, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        if (!SessionScope.canViewMonitoring(session, teamId)) return forbidden("Bu takımın etiketlerini görme yetkiniz yok");
        return ok(monitoringTags == null ? List.of() : monitoringTags.listForTeam(teamId));
    }

    /** Bir grubu (registry id) yeniden adlandırır — yalnız o türün monitörleri + o türün alarm geçmişi (takım-scope). */
    @PutMapping("/groups/{id}")
    public ResponseEntity<Map<String, Object>> renameGroup(
            @PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.group", "edit");
        String newName = body.get("new_name") == null ? "" : body.get("new_name").toString();
        int affected = monitoringGroupService.rename(id, newName, session);   // 403/409/400 GlobalExceptionHandler'dan
        // F3 (2026-09-28): "cert" türü certRepo.renameGroupForTeam ile envanteri yeniden yazar — sertifika kartları
        // (cert-latest, 300 sn) eski grup adıyla kalıyordu. Başka bean'in public metodu → proxy üzerinden işler.
        certificateService.evictAllCaches();
        return ok(Map.of("affected", affected));
    }

    private static final Set<String> KW_OPERATORS = Set.of("GTE", "LTE", "EQ", "GT", "LT");
    private static final Set<String> DNS_RECORD_TYPES = Set.of("A", "AAAA", "CNAME", "MX", "TXT", "NS");
    /** Aktif-alarm rozeti + domain-rename temizliği için DNS alarm tipleri. */
    private static final Set<String> DNS_ALERT_TYPES = Set.of(
            EscalationService.TYPE_DNS_FAILURE, EscalationService.TYPE_DNS_CHANGED, EscalationService.TYPE_DNS_SLOW,
            EscalationService.TYPE_DNS_UNEXPECTED, EscalationService.TYPE_DNS_INCONSISTENT);

    /**
     * DNS beklenen-değer listesindeki ağ aralığı (CIDR) satırları (2026-11-18, {@link com.sitemonitor.service.dns.DnsExpectedValues}):
     * geçersiz aralık, kayıt tipine uymayan aile, çok geniş aralık ya da A / AAAA dışı kayıtta aralık → 400
     * {@code VALIDATION_FAILED}, alan {@code expectedValue}. Değer satırları eskisi gibi doğrulanmaz.
     */
    static void requireValidDnsExpected(String joined, String recordType) {
        com.sitemonitor.service.dns.DnsExpectedValues.Problem p =
                com.sitemonitor.service.dns.DnsExpectedValues.check(joined, recordType);
        if (p == null) return;
        String line = p.line().length() > 80 ? p.line().substring(0, 80) + "…" : p.line();
        int v4 = com.sitemonitor.service.dns.DnsExpectedValues.MIN_PREFIX_V4;
        int v6 = com.sitemonitor.service.dns.DnsExpectedValues.MIN_PREFIX_V6;
        String msg = switch (p.code()) {
            case com.sitemonitor.service.dns.DnsExpectedValues.CODE_FAMILY -> com.sitemonitor.util.Msg.t(
                    "\"" + line + "\" aralığı kayıt tipine uymuyor: A kaydında IPv4, AAAA kaydında IPv6 aralığı yazın.",
                    "The range \"" + line + "\" does not match the record type: use an IPv4 range for A and an IPv6 range for AAAA.");
            case com.sitemonitor.service.dns.DnsExpectedValues.CODE_TOO_BROAD -> com.sitemonitor.util.Msg.t(
                    "\"" + line + "\" aralığı çok geniş; kilit anlamsızlaşır. IPv4'te en az /" + v4 + ", IPv6'da en az /" + v6
                            + " kullanın (ör. 188.114.96.0/20).",
                    "The range \"" + line + "\" is too broad and would make the lock meaningless. Use at least /" + v4
                            + " for IPv4 and /" + v6 + " for IPv6 (e.g. 188.114.96.0/20).");
            case com.sitemonitor.service.dns.DnsExpectedValues.CODE_RECORD_TYPE -> com.sitemonitor.util.Msg.t(
                    "\"" + line + "\" bir ağ aralığı; aralıklar yalnız A ve AAAA kayıtlarında kullanılabilir. Bu kayıt tipinde"
                            + " beklenen değeri tam olarak yazın.",
                    "\"" + line + "\" is a network range; ranges work only for A and AAAA records. For this record type,"
                            + " write the exact expected value.");
            default -> com.sitemonitor.util.Msg.t(
                    "\"" + line + "\" geçerli bir ağ aralığı değil. Biçim adres/önek olmalı, örneğin 188.114.96.0/20 ya da"
                            + " 2a06:98c0::/29.",
                    "\"" + line + "\" is not a valid network range. Use address/prefix, for example 188.114.96.0/20 or"
                            + " 2a06:98c0::/29.");
        };
        throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("expectedValue", msg);
    }

    /**
     * ALERTS-9 (2026-10-22): DNS beklenen-değer kilidi ya da yayılım (çoklu resolver) denetimi AÇIK → KAPALI olunca o denetimin
     * açık alarmı (DNS_UNEXPECTED / DNS_INCONSISTENT) sessizce kapanır — kapalı denetim sweep kalemi üretmez, kurtarma yolu onu
     * hiç kapatamazdı (HTTP_SLOW kapatılınca aynı kural). Yalnız BU izlemenin olayı (D-b1).
     */
    private void closeDisabledDnsChecks(DnsMonitor m, String prevExpected, Boolean prevPropagation) {
        Map<String, Object> owner = ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId());
        boolean hadExpected = prevExpected != null && !prevExpected.isBlank();
        boolean hasExpected = m.getExpectedValue() != null && !m.getExpectedValue().isBlank();
        if (hadExpected && !hasExpected) {
            escalationService.resolveOpenAlertsSilently(m.getDomain(), Set.of(EscalationService.TYPE_DNS_UNEXPECTED),
                    "Sistem (beklenen değer kilidi kapatıldı)", owner);
        }
        if (Boolean.TRUE.equals(prevPropagation) && !Boolean.TRUE.equals(m.getPropagationCheck())) {
            escalationService.resolveOpenAlertsSilently(m.getDomain(), Set.of(EscalationService.TYPE_DNS_INCONSISTENT),
                    "Sistem (yayılım denetimi kapatıldı)", owner);
        }
    }

    /** Keyword adet koşulunu (operator + matchCount) body'den uygular; legacy 'condition' desteklenir;
     *  alertCondition (NOT NULL) operatörden türetilir. */
    /** Per-monitor teyit parametreleri için makul sınırlar (kullanıcı girişi). */
    private static int clampAttempts(int v) { return Math.max(0, Math.min(10, v)); }   // 0 = immediate (teyitsiz)
    private static int clampInterval(int v) { return Math.max(10, Math.min(600, v)); }
    private static int clampRecovery(int v) { return Math.max(1, Math.min(20, v)); }   // 1 = ilk up'ta kapat
    /** DNS_SLOW per-monitor eşiği (ms) — boş/geçersiz = null (global kullanılır); makul aralığa (100..60000) kırpılır. */
    private static Integer clampSlow(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        try {
            int v = o instanceof Number n ? n.intValue() : Integer.parseInt(o.toString().trim());
            return Math.max(100, Math.min(60000, v));
        } catch (Exception e) { return null; }
    }

    /** Port kontrol tipi — gecerli degilse TCP'ye duser. */
    private static final Set<String> PORT_TYPES = Set.of("TCP", "TLS", "HTTP", "BANNER", "UDP");
    private static String normalizePortType(Object o) {
        if (o == null) return "TCP";
        String s = o.toString().trim().toUpperCase();
        return PORT_TYPES.contains(s) ? s : "TCP";
    }

    /** HTTP metodu — geçerli değilse GET'e düşer. */
    private static final Set<String> HTTP_METHODS = Set.of("GET", "HEAD", "POST");
    private static String normalizeHttpMethod(Object o) {
        if (o == null) return "GET";
        String s = o.toString().trim().toUpperCase();
        return HTTP_METHODS.contains(s) ? s : "GET";
    }

    private void applyKeywordCondition(KeywordMonitor m, Map<String, Object> body) {
        // B10 (kw sözleşmesi §6.1): anlamsız koşul ("en az 0 kez", "0 kezden az", tavan üstü) kayıtta 400 matchCount — yalnız
        // DEĞİŞEN koşul denetlenir (saklı eski değer düzenlenebilir kalır ve çalışmada değerlendirilmeye devam eder)
        if (body.get("operator") != null || body.get("matchCount") instanceof Number) {
            String newOp = body.get("operator") != null ? body.get("operator").toString().toUpperCase() : m.getMatchOperator();
            if (newOp == null || !KW_OPERATORS.contains(newOp)) newOp = "GTE";
            Integer newN = body.get("matchCount") instanceof Number n ? Integer.valueOf(Math.max(0, n.intValue())) : m.getMatchCount();
            String oldOp = m.getMatchOperator() == null ? "GTE" : m.getMatchOperator();
            Integer oldN = m.getMatchCount() == null ? Integer.valueOf(1) : m.getMatchCount();
            if (!newOp.equals(oldOp) || !java.util.Objects.equals(newN == null ? Integer.valueOf(1) : newN, oldN)) {
                com.sitemonitor.service.keyword.rules.KeywordRules.requireMeaningfulLegacy(newOp, newN);
            }
        }
        if (body.get("operator") != null) {
            String op = body.get("operator").toString().toUpperCase();
            m.setMatchOperator(KW_OPERATORS.contains(op) ? op : "GTE");
        }
        if (body.get("matchCount") instanceof Number n) m.setMatchCount(Math.max(0, n.intValue()));
        else if (body.get("operator") == null && body.get("condition") != null) {
            if ("CONTAINS".equals(body.get("condition").toString())) { m.setMatchOperator("LTE"); m.setMatchCount(0); }
            else { m.setMatchOperator("GTE"); m.setMatchCount(1); }
        }
        String op = m.getMatchOperator() != null ? m.getMatchOperator() : "GTE";
        int n = m.getMatchCount() != null ? m.getMatchCount() : 1;
        // B12 (kw sözleşmesi): "hiç geçmemeli" tek kural — LT 1 de dâhil (kart / sınıflandırıcı / posta ile aynı)
        boolean absent = com.sitemonitor.service.keyword.KeywordFailureClassifier.isAbsenceRule(op, n);
        m.setAlertCondition(absent ? "CONTAINS" : "NOT_CONTAINS");
    }

    // ── Uptime Overview ───────────────────────────────────────────────────────

    /**
     * Org geneli envanter görünürlüğü (2026-09-26) — Durum İzleme de aynı ayara bağlı. İsteğe bağlı enjeksiyon:
     * @WebMvcTest dilimlerinde bean yoksa {@code scope=all} {@code mine}'a düşer ve geçmiş uçları bugünkü
     * takım kapsamında kalır. Port/DNS listeleri ve diğer izleme sayfaları bunu OKUMAZ (takım kapsamlı kalır).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.InventoryVisibility inventoryVisibility;

    /**
     * Durum İzleme özeti.
     *
     * <p>{@code scope}: {@code mine} (varsayılan — bugünkü kapsam: SY ya da UG takımı görüş alanında) |
     * {@code all} (2026-09-26: ayar açık ve {@code inventory.list/view} izni varsa TÜM aktif envanter; salt
     * okunur). Kart başına {@code team_id} + {@code can_manage} ({@link SessionScope#canWriteInventory},
     * küme istek başına bir kez). Toplu sorgular (latest/uptime/agregasyon) kapsamdan bağımsız zaten tek
     * seferde çekiliyor — {@code all} ek sorgu eklemez.
     */
    @GetMapping("/uptime/overview")
    public ResponseEntity<Map<String, Object>> uptimeOverview(
            @RequestParam(defaultValue = "mine") String scope, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        List<LatestCheck> latestChecks = latestCheckRepo.findAllByOrderByDomainAsc();
        Map<String, LatestCheck> checkMap = latestChecks.stream()
                .collect(Collectors.toMap(LatestCheck::getDomain, lc -> lc));

        // IDOR: envanter satirlari takim kapsamina TABI (listPort/listDns ile ayni kapi).
        // Bu ucun dondurdugu satir da host/port + takim adi + SSL bitisi + kesinti sayaclari
        // tasiyor; kardesleri suzulurken burasi atlanmisti (bkz. inventoryViewable).
        // Org geneli okuma (scope=all) bu süzgeci BİLİNÇLİ atlar — kararı InventoryVisibility verir.
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        // Elle yüklenen sertifika (2026-10-06) bir ağ hedefi değil — erişilebilirlik ekranında satırı yok.
        List<CertificateInventory> inventory = inventoryRepo.findByActiveTrueOrderByDomainAsc().stream()
                .filter(inv -> !inv.isManual())
                .filter(inv -> all || inventoryViewable(session, inv)).toList();
        java.util.function.Predicate<Long> writable = SessionScope.inventoryWriteTest(session);
        Map<String, String> teamMap = certificateService.domainTeamNameMap();

        String cutoff30d = ISO.format(Instant.now().minus(30, ChronoUnit.DAYS));
        String cutoff15d = ISO.format(Instant.now().minus(15, ChronoUnit.DAYS));
        String cutoff7d  = ISO.format(Instant.now().minus(7,  ChronoUnit.DAYS));
        String cutoff1d  = ISO.format(Instant.now().minus(1,  ChronoUnit.DAYS));
        String cutoff24h = ISO.format(Instant.now().minus(24, ChronoUnit.HOURS));

        // Son 24 saat HTTP-OK: domain başına [total, upCount] SQL agregasyonu — 24h TÜM satırları
        // JVM'e yüklemek yerine (500 domain'de ~144k satır heap yükü giderildi). httpOk = up==total.
        Map<String, Boolean> httpOkByDomain = new HashMap<>();
        for (Object[] row : uptimeCheckRepo.aggregateHttpOkSince(cutoff24h)) {
            long total = ((Number) row[1]).longValue();
            long up    = ((Number) row[2]).longValue();
            httpOkByDomain.put((String) row[0], up == total);   // GROUP BY → total ≥ 1
        }

        // En güncel uptime kontrolü (domain:port) — tek sorgu (eski: domain başına findTop... → N+1).
        Map<String, UptimeCheck> latestUptime = uptimeCheckRepo.findLatestPerDomainPort().stream()
                .collect(Collectors.toMap(u -> u.getDomain() + ":" + u.getPort(), u -> u, (a, b) -> a));

        // Uptime % / incident özetleri — domain başına tüm-tablo taraması yerine iki gruplu DB sorgusu.
        Map<String, long[]> agg30 = aggregateByDomain(certCheckRepo.aggregateStatusCountsSince(cutoff30d));
        Map<String, long[]> agg15 = aggregateByDomain(certCheckRepo.aggregateStatusCountsSince(cutoff15d));
        Map<String, long[]> agg7  = aggregateByDomain(certCheckRepo.aggregateStatusCountsSince(cutoff7d));
        Map<String, long[]> agg1  = aggregateByDomain(certCheckRepo.aggregateStatusCountsSince(cutoff1d));

        List<Map<String, Object>> result = new ArrayList<>();
        for (CertificateInventory inv : inventory) {
            String domain = inv.getDomain();
            LatestCheck lc = checkMap.get(domain);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("domain", domain);
            // H paketi (2026-11-26, deneyim 1–2): alarm e-postasının ?tab=uptime&monitor=<envanter id> bağlantısı kartı bu
            // kimlikle açar (ek sorgu yok — satır zaten envanterden).
            item.put("inventory_id", inv.getId());
            item.put("port",   inv.getPort());
            item.put("team_id", inv.getTeamId());
            item.put("team_name", teamMap.get(domain));
            // Salt okunur kart mı? (2026-09-26) — arayüz başka takımın kartında eylemleri gizler; sunucu yine
            // de her eylem ucunda kendi kapısını uygular (tanılama: özgün görüş kapsamı).
            item.put("can_manage", writable.test(inv.getTeamId()));
            // Yalnız erişim paylaşımıyla görülen satır (2026-10-12): salt okunur yabancı kart DEĞİL; kontrol EXECUTE+ ister
            if (SessionScope.viewableOnlyByGrant(session, inv.getTeamId())) {
                item.put("shared_access", true);
                item.put("can_check", SessionScope.canExecuteTeam(session, inv.getTeamId()));
            }
            // Grup / etiket / kademe (2026-09-18): Durum İzleme grup-etiket filtresi + kart çipleri.
            item.put("group_name", inv.getGroupName());
            item.put("tags", inv.getTags());
            item.put("tier", inv.getTier());

            int port = inv.getPort() != null ? inv.getPort() : 443;
            Optional<UptimeCheck> uc = Optional.ofNullable(latestUptime.get(domain + ":" + port));

            // HTTP-OK: son 24h kontrolleri varsa hepsi "up" mı? (kayıt yoksa null → gösterme)
            Boolean httpOk = httpOkByDomain.get(domain);   // domain 24h'te yoksa null (aynı semantik)
            item.put("http_ok", httpOk);

            if (lc == null) {
                item.put("status",           uc.map(UptimeCheck::getStatus).orElse("unknown"));
                item.put("response_ms",      uc.map(UptimeCheck::getResponseMs).orElse(null));
                item.put("uptime_checked_at",uc.map(UptimeCheck::getCheckedAt).orElse(null));
                item.put("ssl_checked_at",   null);
                item.put("ssl_valid_days",   null);
                item.put("ssl_not_after",    null);
                item.put("uptime_7d",        null);
                item.put("uptime_30d",       null);
                item.put("incidents_1d",     0);
                item.put("incidents_7d",     0);
                item.put("incidents_15d",    0);
                item.put("incidents_30d",    0);
                result.add(item);
                continue;
            }

            String sslStatus = "error".equals(lc.getStatus()) ? "down" : "up";
            item.put("status",           uc.map(UptimeCheck::getStatus).orElse(sslStatus));
            item.put("response_ms",      uc.map(UptimeCheck::getResponseMs).orElse(null));
            item.put("uptime_checked_at",uc.map(UptimeCheck::getCheckedAt).orElse(null));
            item.put("ssl_checked_at",   lc.getCheckedAt());
            item.put("ssl_valid_days",   lc.getDaysRemaining());
            item.put("ssl_not_after",    lc.getNotAfter());

            // Uptime % — önceden hesaplanan domain-bazlı toplam/hata sayılarından (kayıt yoksa 100% / 0 olay).
            long[] s30 = agg30.get(domain);
            long[] s15 = agg15.get(domain);
            long[] s7  = agg7.get(domain);
            long[] s1  = agg1.get(domain);
            // A5 O-1 (2026-09-29): kontrolü olmayan alan "%100" DEĞİL, null ("—") — AvailabilityMath sözleşmesi (veri yok ≠ %100).
            item.put("uptime_7d",  s7  == null ? null : uptimePct(s7[0],  s7[1]));
            item.put("uptime_30d", s30 == null ? null : uptimePct(s30[0], s30[1]));
            item.put("incidents_1d",  s1  == null ? 0L : s1[1]);
            item.put("incidents_7d",  s7  == null ? 0L : s7[1]);
            item.put("incidents_15d", s15 == null ? 0L : s15[1]);
            item.put("incidents_30d", s30 == null ? 0L : s30[1]);

            result.add(item);
        }

        // Zarf: ok(...) ile aynı alanlar + etkin kapsam ve ayar durumu (arayüz "Tüm takımlar" anahtarını
        // yalnız ayar açıkken çizer; yanıttaki scope GERÇEKTE uygulananı söyler).
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", result);
        body.put("scope", all ? com.sitemonitor.service.InventoryVisibility.SCOPE_ALL : com.sitemonitor.service.InventoryVisibility.SCOPE_MINE);
        body.put("visible_to_all", inventoryVisibility != null && inventoryVisibility.enabledFor(session));
        body.put("timestamp", ISO.format(Instant.now()));
        return ResponseEntity.ok(body);
    }

    /** aggregateStatusCountsSince satırlarını domain → [toplam, hata] map'ine indeksle. */
    private static Map<String, long[]> aggregateByDomain(List<Object[]> rows) {
        Map<String, long[]> m = new HashMap<>();
        for (Object[] r : rows) {
            m.put((String) r[0], new long[]{ ((Number) r[1]).longValue(), ((Number) r[2]).longValue() });
        }
        return m;
    }

    /**
     * toplam/hata → uptime yüzdesi ("error" dışı = up).
     *
     * <p>Formül {@code WeeklyAvailabilityReportService}'teki kardeşiyle BİREBİR aynı olmak
     * zorunda: aynı monitör için iki yüzey farklı sayı gösteriyordu. Burası 1 ondalıkla
     * yuvarlıyor ve korumasızdı — 2000 kontrolde 1 hata {@code 999.5 → Math.round → 1000 → 100.0}
     * veriyordu, yani izleme listesinde AYNI satır {@code uptime_30d: 100.0} ile
     * {@code incidents_30d: 1} gösteriyor, haftalık rapor ise aynı monitör için 99.95 diyordu.
     *
     * <p>İki değişiklik: 2 ondalık hassasiyet (kardeşle aynı) ve "hiç down örneği varsa asla
     * 100 gösterme" koruması. Arayüz bu alanı ham basıyor (UptimePage {@code {item.uptime_7d}%}),
     * ek bir yuvarlama katmanı yok — yani 99.99 ekrana da 99.99 olarak çıkar.
     */
    static Double uptimePct(long total, long errors) {
        if (total <= 0) return null;   // A5 O-1: 0 kontrol → bilinmiyor (null), "%100" değil
        return com.sitemonitor.util.AvailabilityMath.pct(total, total - errors, 2);   // tek kural (O-5)
    }

    /** Normalize date/datetime strings to full ISO-8601 (19 chars) for "from" range end. */
    private static String normalizeFrom(String s) {
        if (s == null) return s;
        if (s.length() == 10) return s + "T00:00:00";   // date only  → start of day
        if (s.length() == 16) return s + ":00";          // HH:MM      → :00 seconds
        return s;
    }

    /** Normalize date/datetime strings to full ISO-8601 (19 chars) for "to" range end. */
    private static String normalizeTo(String s) {
        if (s == null) return s;
        if (s.length() == 10) return s + "T23:59:59";   // date only  → end of day
        if (s.length() == 16) return s + ":59";          // HH:MM      → :59 seconds
        return s;
    }

    /** Saatlik uptime çubukları. Kardeş uçlar (/http-history, /ssl-history) gibi takım denetimi yapar
     *  ve {@code hours} kırpılır: eskiden imzada HttpSession bile yoktu (başka takımın geçmişi okunabiliyordu)
     *  ve hours sınırsızdı — {@code hours=200000} tek worker'ı dakikalarca meşgul eden 10⁹ karşılaştırma
     *  üretiyordu (aşağıdaki döngü saat başına tüm listeyi tarıyor). */
    private static final int UPTIME_HISTORY_MAX_HOURS = 24 * 90;   // 90 gün: grafik önayarlarının tavanı

    @GetMapping("/uptime/{domain}/history")
    public ResponseEntity<Map<String, Object>> uptimeHistory(
            @PathVariable String domain, HttpSession session,
            @RequestParam(defaultValue = "24") int hours) {

        var deny = denyIfDomainNotReadable(session, domain);   // salt okuma — org geneli görünürlük (2026-09-26)
        if (deny != null) return deny;
        hours = Math.max(1, Math.min(hours, UPTIME_HISTORY_MAX_HOURS));

        String cutoff = ISO.format(Instant.now().minus(hours, ChronoUnit.HOURS));
        String nowIso = ISO.format(Instant.now());
        // Domain-kapsamlı sorgu (idx_cc_domain_ts) — tüm cert_checks tablosunu yükleyip
        // in-memory domain filtrelemek yerine; tek domain'in geçmişi.
        List<CertificateCheck> checks = certCheckRepo.findByDomainAndDateRange(domain, cutoff, nowIso, 5000).stream()
                .sorted(Comparator.comparing(CertificateCheck::getCheckedAt))
                .toList();

        // Build hourly bars
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<Map<String, Object>> bars = new ArrayList<>();
        for (int i = hours - 1; i >= 0; i--) {
            LocalDateTime hourStart = now.minusHours(i).truncatedTo(ChronoUnit.HOURS);
            LocalDateTime hourEnd   = hourStart.plusHours(1);
            String startStr = hourStart.atZone(ZoneOffset.UTC).format(ISO);
            String endStr   = hourEnd.atZone(ZoneOffset.UTC).format(ISO);

            List<CertificateCheck> hourChecks = checks.stream()
                    .filter(c -> c.getCheckedAt() != null
                            && c.getCheckedAt().compareTo(startStr) >= 0
                            && c.getCheckedAt().compareTo(endStr) < 0)
                    .toList();

            Map<String, Object> bar = new LinkedHashMap<>();
            bar.put("hour", startStr);
            if (hourChecks.isEmpty()) {
                bar.put("status", "unknown");
                bar.put("response_ms", null);
            } else {
                boolean anyError = hourChecks.stream().anyMatch(c -> "error".equals(c.getStatus()));
                bar.put("status", anyError ? "down" : "up");
                bar.put("response_ms", null);
            }
            bars.add(bar);
        }

        // Response time series (individual check points)
        List<Map<String, Object>> responseTimes = checks.stream()
                .map(c -> {
                    Map<String, Object> pt = new LinkedHashMap<>();
                    pt.put("ts", c.getCheckedAt());
                    pt.put("status", c.getStatus());
                    return pt;
                })
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("domain", domain);
        data.put("hours",  hours);
        data.put("bars",   bars);
        data.put("response_times", responseTimes);

        return ok(data);
    }

    // ── HTTP Uptime History ───────────────────────────────────────────────────

    @GetMapping("/uptime/{domain}/http-history")
    public ResponseEntity<?> uptimeHttpHistory(
            @PathVariable String domain, HttpSession session,
            @RequestParam(defaultValue = "443") int port,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        // Eskiden session bile almıyordu (BOLA) — artık envanter takımı üzerinden görüntüleme denetimi var.
        // 2026-09-26: salt okuma, org geneli görünürlükte başka takımın kaydı da okunur (alarm katmanı hariç).
        var access = readDomain(session, domain);
        if (access.deny() != null) return access.deny();
        var src = new CheckHistoryService.Source<UptimeCheck>() {
            public org.springframework.data.domain.Page<UptimeCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? uptimeCheckRepo.findByDomainAndPortAndStatusNotAndCheckedAtBetween(domain, port, "up", f, t, p)
                            : uptimeCheckRepo.findByDomainAndPortAndCheckedAtBetween(domain, port, f, t, p);
            }
            public long total(String f, String t) { return uptimeCheckRepo.countByDomainAndPortAndCheckedAtBetween(domain, port, f, t); }
            public long fail(String f, String t) { return uptimeCheckRepo.countByDomainAndPortAndStatusNotAndCheckedAtBetween(domain, port, "up", f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return uptimeCheckRepo.historyHistogram(domain, port, f, t, len); }
            public List<Object[]> bounds() { return uptimeCheckRepo.historyBounds(domain, port); }
        };
        var r = checkHistoryService.resolve(new CheckHistoryService.Query(from, to, parseDaysSafe(days), status, page, size),
                historyRetentionDays("uptime"));
        if ("csv".equalsIgnoreCase(format)) {
            try {
                checkHistoryService.writeCsv(src, r, "uptime-http-" + domain, List.of(
                        new CsvColumn<>("checked_at", UptimeCheck::getCheckedAt),
                        new CsvColumn<>("status", UptimeCheck::getStatus),
                        new CsvColumn<>("response_ms", UptimeCheck::getResponseMs),
                        new CsvColumn<>("error", UptimeCheck::getError)), response);
                return null;
            } catch (java.io.IOException e) { throw new RuntimeException("CSV yazımı başarısız", e); }
        }
        // Alarm katmanı yalnız KENDİ kapsamındaki kayıtta: alarmlar takım kapsamlı kalır (kullanıcı kararı).
        return ok(checkHistoryService.execute(src, r, access.own() ? domain : null, Set.of(EscalationService.TYPE_ACCESSIBILITY)));
    }

    // ── SSL Certificate History ───────────────────────────────────────────────

    @GetMapping("/uptime/{domain}/ssl-history")
    public ResponseEntity<?> uptimeSslHistory(
            @PathVariable String domain, HttpSession session,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        var access = readDomain(session, domain);   // salt okuma — org geneli görünürlük (2026-09-26)
        if (access.deny() != null) return access.deny();
        var src = new CheckHistoryService.Source<CertificateCheck>() {
            public org.springframework.data.domain.Page<CertificateCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? certCheckRepo.findByDomainAndStatusAndCheckedAtBetween(domain, "error", f, t, p)
                            : certCheckRepo.findByDomainAndCheckedAtBetween(domain, f, t, p);
            }
            public long total(String f, String t) { return certCheckRepo.countByDomainAndCheckedAtBetween(domain, f, t); }
            public long fail(String f, String t) { return certCheckRepo.countByDomainAndStatusAndCheckedAtBetween(domain, "error", f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return certCheckRepo.historyHistogram(domain, f, t, len); }
            public List<Object[]> bounds() { return certCheckRepo.historyBounds(domain); }
        };
        var r = checkHistoryService.resolve(new CheckHistoryService.Query(from, to, parseDaysSafe(days), status, page, size),
                historyRetentionDays("ssl"));
        if ("csv".equalsIgnoreCase(format)) {
            try {
                checkHistoryService.writeCsv(src, r, "uptime-ssl-" + domain, List.of(
                        new CsvColumn<>("checked_at", CertificateCheck::getCheckedAt),
                        new CsvColumn<>("status", CertificateCheck::getStatus),
                        new CsvColumn<>("days_remaining", CertificateCheck::getDaysRemaining),
                        new CsvColumn<>("error", CertificateCheck::getError)), response);
                return null;
            } catch (java.io.IOException e) { throw new RuntimeException("CSV yazımı başarısız", e); }
        }
        // Alarm katmanı yalnız KENDİ kapsamındaki kayıtta (alarmlar takım kapsamlı kalır).
        return ok(checkHistoryService.execute(src, r, access.own() ? domain : null, EscalationService.CERT_ALERT_TYPES));
    }

    /**
     * Sertifika yanıt süresi grafiği — diğer yedi türle AYNI huni (resolveRange → responseSeriesRaw →
     * buildResponseSeries). İki seri taşır: ana seri kontrol süresi (ms, response_ms kolonu yeni olduğu
     * için ileriye dönük dolar) + yardımcı seri "days" (kalan gün, 180 günlük geçmişten dolu gelir).
     * Yetki BİLE BİLE ssl-history ile aynı: yalnız readDomain (salt okuma kapısı). permissionService.require(
     * "monitoring.read") EKLENMEZ — sertifikayı görüp geçmişini açabilen kullanıcı grafikte 403 almamalı.
     * Yol adı "/ssl/response-series": sözleşme testi "/response-series" ile biten uçları sayar.
     */
    @GetMapping("/uptime/{domain}/ssl/response-series")
    public ResponseEntity<?> uptimeSslResponseSeries(
            @PathVariable String domain, HttpSession session,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days) {
        var deny = denyIfDomainNotReadable(session, domain);   // salt okuma — org geneli görünürlük (2026-09-26)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        // Geçmiş sekmesiyle tutarlılık: seri de retention penceresine kırpılır, aksi halde 180 gün
        // öncesi özel aralık seçildiğinde sessizce boş grafik çıkardı (geçmiş sekmesi uyarı basıyor).
        String clampedFrom = clampToRetention(range[0], historyRetentionDays("ssl"));
        return ok(buildResponseSeries(
                certCheckRepo.responseSeriesRaw(domain, clampedFrom, range[1], SERIES_RAW_CAP),
                clampedFrom, range[1], "days"));
    }

    /**
     * Domain-anahtarlı uptime/ssl geçmişi OKUMA kapısının sonucu. {@code deny} null değilse o yanıt döner;
     * {@code own} false ise çağıran kaydı yalnız org geneli görünürlükle okuyor (alarm katmanı verilmez).
     */
    private record DomainRead(ResponseEntity<Map<String, Object>> deny, boolean own) {}

    /** Domain-anahtarlı uptime/ssl geçmişi için takım denetimi: envanter kaydının teamId VEYA ugTeamId'si
     *  görüntülenebilir olmalı (izleme monitörlerindeki denyIfNotViewable'ın domain karşılığı) — ya da
     *  (2026-09-26) org geneli görünürlük açık ve kayıt silinmemiş. Bu uçların HEPSİ salt okumadır. */
    private DomainRead readDomain(HttpSession session, String domain) {
        var inv = inventoryRepo.findByDomain(domain).orElse(null);
        if (inv == null) return new DomainRead(notFound("Domain envanterde bulunamadı"), false);
        if (inventoryViewable(session, inv)) return new DomainRead(null, true);
        if (inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv)) return new DomainRead(null, false);
        return new DomainRead(forbidden("Bu domain'in geçmişini görüntüleme yetkiniz yok"), false);
    }

    private ResponseEntity<Map<String, Object>> denyIfDomainNotReadable(HttpSession session, String domain) {
        return readDomain(session, domain).deny();
    }

    /**
     * Envanter satırı bu oturumun görüş kapsamında mı — sorumlu (SY) VEYA uç gözetim (UG) takımı.
     *
     * <p>{@link #readDomain}'in (kendi kapsamı dalı) LISTE karşılığı. {@code listPort}/{@code listDns}
     * envanter döngüsü bu kapıyı atladığı için {@code monitoring.read} yetkisi olan HERKES tüm
     * envanter alan adlarını (host:port, takım adı, son kontrol, açık alarm) görüyordu — oysa aynı
     * metodun standalone döngüsü ve diğer yedi liste ucu süzüyordu. Kapı artık TEK yerde.
     */
    private boolean inventoryViewable(HttpSession session, CertificateInventory inv) {
        if (inv == null) return false;
        if (SessionScope.canViewMonitoring(session, inv.getTeamId())) return true;
        return inv.getUgTeamId() != null && SessionScope.canViewMonitoring(session, inv.getUgTeamId());
    }

    /**
     * Lazy-provision yarışından sonra port monitör haritasını DB'den tazeler.
     *
     * <p>Kaybeden istekte transaction geri alınır: bizim eklediğimiz satırların HİÇBİRİ kalmaz.
     * Bu yüzden haritayı sıfırdan kurmak şart — kısmi güncelleme yapsaydık kazananın yarattığı
     * satırlar eksik kalır ve liste o domainleri hiç göstermezdi.
     */
    private void reloadPortMonitors(Map<String, PortMonitor> monitorByKey) {
        monitorByKey.clear();
        for (PortMonitor m : portMonitorRepo.findAll()) {
            if (Boolean.TRUE.equals(m.getStandalone())) continue;
            monitorByKey.merge(m.getHost() + ":" + m.getPort(), m, (a, b) -> a.getId() <= b.getId() ? a : b);
        }
    }

    /**
     * Id ile CANLI Port izlemesi (2026-09-27): SİLİNMİŞ standalone satır ({@code deleted_at}) bulunamaz sayılır —
     * güncelleme/sürdürme, silme, "şimdi kontrol et", geçmiş, yanıt serisi ve geri alma 404 döner. Duraklatılmış
     * satır CANLIDIR (sürdürme bu uçtan yapılır). Envanter-türevi satırda deleted_at hiç yazılmaz.
     */
    private java.util.Optional<PortMonitor> findLivePort(Long id) {
        return portMonitorRepo.findById(id).filter(m -> m.getDeletedAt() == null);
    }

    /** {@link #findLivePort} DNS ikizi. */
    private java.util.Optional<DnsMonitor> findLiveDns(Long id) {
        return dnsMonitorRepo.findById(id).filter(m -> m.getDeletedAt() == null);
    }

    /** {@link #reloadPortMonitors} ile aynı gerekçe — DNS tarafı. */
    private void reloadDnsMonitors(Map<String, DnsMonitor> monitorByDomain) {
        monitorByDomain.clear();
        for (DnsMonitor m : dnsMonitorRepo.findAll()) {
            if (Boolean.TRUE.equals(m.getStandalone())) continue;
            monitorByDomain.merge(m.getDomain(), m, (a, b) -> a.getId() <= b.getId() ? a : b);
        }
    }

    // ── Port Monitors ─────────────────────────────────────────────────────────

    @GetMapping("/port")
    public ResponseEntity<Map<String, Object>> listPort(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        // Elle yüklenen sertifika (2026-10-06) ağ hedefi değil → envanter türevi izleme ne oluşturulur ne listelenir.
        List<CertificateInventory> inventory = inventoryRepo.findByActiveTrueOrderByDomainAsc().stream()
                .filter(inv -> !inv.isManual()).toList();
        String now = ISO.format(Instant.now());

        // Tüm monitörleri tek sorguda yükle, host:port ile indeksle (en küçük id = findFirst...OrderByIdAsc).
        Map<String, PortMonitor> monitorByKey = new HashMap<>();
        for (PortMonitor m : portMonitorRepo.findAll()) {
            if (Boolean.TRUE.equals(m.getStandalone())) continue;   // standalone'lar envantere bağlı değil — ayrı işlenir
            monitorByKey.merge(m.getHost() + ":" + m.getPort(), m, (a, b) -> a.getId() <= b.getId() ? a : b);
        }

        // Eksik domainler için monitörleri tek batch insert'te lazy-provision et (eski: döngüde tek tek save).
        List<PortMonitor> toCreate = new ArrayList<>();
        for (CertificateInventory inv : inventory) {
            int invPort = inv.getPort() != null ? inv.getPort() : 443;
            String key = inv.getDomain() + ":" + invPort;
            if (!monitorByKey.containsKey(key)) {
                PortMonitor m = new PortMonitor();
                m.setName(inv.getDomain());
                m.setHost(inv.getDomain());
                m.setTeamId(inv.getTeamId());   // envanter-türevi: takım envanter domain'inden (takım zorunlu)
                m.setPort(invPort);
                m.setProtocol("TCP");
                m.setActive(true);
                m.setIntervalSeconds(300);
                m.setTimeoutMs(5000);
                m.setCreatedAt(now);
                m.setUpdatedAt(now);
                monitorByKey.put(key, m);
                toCreate.add(m);
            }
        }
        if (!toCreate.isEmpty()) {
            // Benzersizlik kısıtı (uq_pm_host_port) artık DB'de: eşzamanlı iki istek aynı domaini
            // görürse biri çakışır. Kaybeden istek 500 almaz — tabloyu YENİDEN OKUR ve kazananın
            // satırlarını kullanır. Kısıt olmadan bu yol sessizce N mükerrer monitör üretiyordu.
            try {
                portMonitorRepo.saveAll(toCreate);
            } catch (org.springframework.dao.DataIntegrityViolationException race) {
                log.debug("Port monitör lazy-provision yarışı — yeniden okunuyor: {}", race.getMessage());
                reloadPortMonitors(monitorByKey);
            }
        }

        // Her monitör için en güncel kontrol — tek toplu sorgu (eski: monitör başına findTop... → N+1).
        Map<Long, PortCheck> latestByMonitor = portCheckRepo.findLatestPerMonitor().stream()
                .filter(pc -> pc.getMonitorId() != null)
                .collect(Collectors.toMap(PortCheck::getMonitorId, pc -> pc, (a, b) -> a));

        Map<String, String> teamMap = certificateService.domainTeamNameMap();
        Map<Long, String> teamById = teamNameMap();
        List<PortMonitor> standaloneMonitors = portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull();   // duraklatılmış DÂHİL, silinmiş HARİÇ (2026-09-27)
        // Açık PORT_DOWN alarmları host→AlertEvent (envanter + standalone host'ları) — liste rozeti, tek sorgu.
        // IDOR: yalnız görüş kapsamındaki envanter satırları listelenir (bkz. inventoryViewable).
        List<CertificateInventory> visibleInventory = inventory.stream()
                .filter(inv -> inventoryViewable(session, inv)).toList();
        Set<String> alarmHosts = new HashSet<>();
        for (CertificateInventory inv : visibleInventory) alarmHosts.add(inv.getDomain());
        for (PortMonitor m : standaloneMonitors) if (m.getHost() != null) alarmHosts.add(m.getHost());
        Map<String, AlertEvent> portAlarms = openAlarmsByDomain(alarmHosts, EscalationService.TYPE_PORT_DOWN);
        List<Map<String, Object>> result = new ArrayList<>();
        for (CertificateInventory inv : visibleInventory) {
            int invPort = inv.getPort() != null ? inv.getPort() : 443;
            PortMonitor monitor = monitorByKey.get(inv.getDomain() + ":" + invPort);
            // Yarış sonrası hâlâ eksikse SATIRI ATLA. Eskiden burada monitor DAİMA dolu varsayılıyordu
            // ve provision başarısız olsa NPE → 500 olurdu: tüm liste, tek bir domain yüzünden ölürdü.
            if (monitor == null) continue;
            PortCheck latest = monitor.getId() != null ? latestByMonitor.get(monitor.getId()) : null;
            // Etkin takım yüklü envanter satırından (PF2 #3 — satır başına findByDomain yok): host == inv.getDomain() (anahtar eşleşmesi).
            result.add(enrichPort(monitor, latest, teamMap, teamById, portAlarms.get(monitor.getHost()),
                    effectiveTeamFrom(monitor.getHost(), monitor.getStandalone(), monitor.getTeamId(), inv)));
        }
        // Standalone (envanterden bağımsız) port monitörleri — envanter döngüsünde yok; takım görüşüne göre ekle.
        for (PortMonitor m : standaloneMonitors) {
            if (!SessionScope.canViewMonitoring(session, m.getTeamId())) continue;
            PortCheck latest = m.getId() != null ? latestByMonitor.get(m.getId()) : null;
            result.add(enrichPort(m, latest, teamMap, teamById, portAlarms.get(m.getHost()),
                    effectiveTeamFrom(m.getHost(), m.getStandalone(), m.getTeamId(), null)));   // bağımsız → kendi takımı
        }
        return ok(withDiagnoseFlag(session, result));
    }

    @PostMapping("/port")
    public ResponseEntity<Map<String, Object>> createPort(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("host"))) return badRequest("host zorunlu");
        if (!(body.get("port") instanceof Number)) return badRequest("port zorunlu");
        String host = body.get("host").toString().trim().toLowerCase(java.util.Locale.ROOT);   // envanterle aynı anahtar (küçük harf)
        int port = ((Number) body.get("port")).intValue();
        if (port < 1 || port > 65535) return badRequest("port 1-65535 aralığında olmalı");
        if (!blank(body.get("sendData"))) requireAdmin(session);   // ham payload → yalnız admin (iç-servis SSRF payload'u)
        // Aynı host:port zaten AKTİF izleniyorsa tekrar ekleme (otomatik :443 kayıtlarıyla çakışmayı da önler).
        // findFirst…ByIdAsc EN ESKİ satırı döndürüyordu: o satır soft-delete (active=false) ise daha
        // yeni aktif kopya guard'a görünmüyor, üçüncü aktif kopya oluşuyordu (iki kontrol, iki alarm
        // akışı). "Herhangi bir aktif var mı?" sorusu doğrudan DB'de.
        if (portMonitorRepo.existsByHostAndPortAndActiveTrue(host, port))
            return badRequest(portDuplicateMsg(host, port, null, "Bu host:port zaten izleniyor"));   // sahibi takım adıyla (2026-09-28)
        // DURAKLATILMIŞ standalone kopya da engeldir (2026-09-27): artık listede görünüyor; ikinci satır açmak yerine
        // kullanıcı onu sürdürmeli. Silinen izleme engel DEĞİLDİR: silme KALICI (2026-10-07) — satır yok; eski sürümden
        // kalmış yumuşak silinmiş satır da sayılmaz (sorgu deleted_at IS NULL) ve tek seferlik temizlikle gider.
        if (portMonitorRepo.existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull(host, port))
            return badRequest(portDuplicateMsg(host, port, null, "Bu host:port için duraklatılmış bir izleme var; yenisini eklemek yerine onu sürdürün"));
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null)
            return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.PortMonitor());
        String now = ISO.format(Instant.now());
        PortMonitor m = new PortMonitor();
        m.setName(blank(body.get("name")) ? host : body.get("name").toString().trim());
        m.setHost(host);
        m.setPort(port);
        m.setProtocol(normalizePortType(body.get("protocol")));
        m.setExpect(blank(body.get("expect")) ? null : body.get("expect").toString().trim());
        m.setSendData(blank(body.get("sendData")) ? null : body.get("sendData").toString());
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        m.setStandalone(true);          // kullanıcı-eklediği → envanterden bağımsız; her zaman listelenir + kontrol edilir
        m.setTeamId(teamId);
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
        if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyPortFeatureFields(m, body);
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        monitorHistory.stampCreated(m, session);
        PortMonitor saved = portMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "PORT_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim kaydı create'te changes=null geçiyor (bilinçli, güvenlik kaydı
        // "ne oldu"yu yazar). Ürün geçmişi ise "hangi değerlerle doğdu" sorusunu cevaplamak
        // zorunda — snapshot BURADA alınır.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.PORT, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.PORT, saved.getId(), saved.getName(),
                saved.getHost() + ":" + saved.getPort(), teamId, "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichPort(saved, null, certificateService.domainTeamNameMap(), teamNameMap(),
                alertEventRepo.findOpenAlert(saved.getHost(), EscalationService.TYPE_PORT_DOWN).orElse(null)));
    }

    @PutMapping("/port/{id}")
    public ResponseEntity<Map<String, Object>> updatePort(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = findLivePort(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return findLivePort(id).map(m -> {
            if (!canOperateTeam(session, effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId())))
                return forbidden("Bu izleme üzerinde yetkiniz yok");
            guardSharedNotificationFields(session, effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()), body, m);
            // Takım değişimi YAN ETKİDEN ÖNCE çözülür (inceleme 5): paylaşım kaynaklı 403, duraklatmanın alarm kapatması
            // gibi bir yan etki olduktan sonra gelmesin ("hiçbir şey kaydedilmez" sözü). Envanter türevi satır listede
            // ETKİN takımla gelir (enrichPort): gövdedeki takım o takımsa taşıma değil hizalamadır — yukarıda yetkisi zaten
            // doğrulanan takım; kayıtlı takımı farklı (eski / boş) türev satır yersiz 403 vermesin (inceleme 7)
            final Long _effTeam = effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId());
            final Long _reqTeam = body.get("teamId") instanceof Number _rn ? Long.valueOf(_rn.longValue()) : null;
            final Long _nextTeam = !body.containsKey("teamId") ? m.getTeamId()
                    : !Boolean.TRUE.equals(m.getStandalone()) && _reqTeam != null && _reqTeam.equals(_effTeam) ? _reqTeam
                    : resolveTeamChange(session, m.getTeamId(), body.get("teamId"));
            final String  _prevHost = m.getHost();
            final Integer _prevPort = m.getPort();
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("host")            != null) m.setHost(((String) body.get("host")).trim().toLowerCase(java.util.Locale.ROOT));
            if (body.get("port")            != null) {
                int np = ((Number) body.get("port")).intValue();
                if (np < 1 || np > 65535) return badRequest("port 1-65535 aralığında olmalı");
                m.setPort(np);
            }
            // Mükerrer koruması: createPort ve updateDns bu guard'ı taşıyor, updatePort taşımıyordu →
            // kullanıcı mevcut bir monitörün host/port'unu başkasınınkiyle aynı yapabiliyordu.
            // DB kısıtı da yakalamaz (uq_pm_host_port … WHERE standalone IS NOT TRUE).
            if (!eqHost(_prevHost, m.getHost()) || !Objects.equals(_prevPort, m.getPort())) {
                boolean dup = portMonitorRepo.existsByHostAndPortAndActiveTrueAndIdNot(m.getHost(), m.getPort(), id)
                        || portMonitorRepo.existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNullAndIdNot(
                                m.getHost(), m.getPort(), id);   // duraklatılmış standalone kopya da (2026-09-27)
                if (dup) return badRequest(portDuplicateMsg(m.getHost(), m.getPort(), id, "Bu host:port zaten izleniyor"));
            }
            if (body.get("protocol")        != null) m.setProtocol(normalizePortType(body.get("protocol")));
            if (body.containsKey("expect"))    m.setExpect(blank(body.get("expect")) ? null : body.get("expect").toString().trim());
            if (body.containsKey("sendData")) {
                if (!blank(body.get("sendData"))) requireAdmin(session);   // ham payload → yalnız admin (iç-servis SSRF payload'u)
                m.setSendData(blank(body.get("sendData")) ? null : body.get("sendData").toString());
            }
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getHost(), Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW), ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()));
            if (body.get("active")          != null) m.setActive((Boolean) body.get("active"));
            if (body.containsKey("teamId"))    m.setTeamId(_nextTeam);
            if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            // Envanter türevi satırın alarmı ENVANTER takımına gider (etkin takım): bildirim grubu o takımın olmalı —
            // kayıtlı (eski) takımla denetlemek, formun sunduğu etkin takım grubunu reddediyordu (2026-11-19)
            m.setNotificationGroupId(applyNotificationGroup(body,
                    Boolean.TRUE.equals(m.getStandalone()) || _effTeam == null ? m.getTeamId() : _effTeam, m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
            if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            applyPortFeatureFields(m, body);
            boolean detached = detachIfIdentityChanged(m, _prevHost, _prevPort);
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            PortMonitor saved = portMonitorRepo.save(m);
            if (detached && baselineConfigService != null)   // host/port (taban çizgisi hedefi) değişti → eski örnekler karışmasın
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.PORT, saved.getId());
            auditService.recordAction("MONITOR_UPDATE", session, "PORT_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, MON_FIELDS)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.PORT, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.PORT, saved.getHost() + ":" + saved.getPort(), session);
            Map<String, Object> item = enrichPort(saved, portCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    certificateService.domainTeamNameMap(), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getHost(), EscalationService.TYPE_PORT_DOWN).orElse(null));
            item.put("detached_from_inventory", detached);
            return ok(item);
        }).orElse(notFound("Port monitor not found"));
    }

    @DeleteMapping("/port/{id}")
    public ResponseEntity<Map<String, Object>> deletePort(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = findLivePort(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return findLivePort(id).map(m -> {
            // Silme kapısı kardeşlerin yedisiyle aynı: canManage (TEAM_ADMIN+). Port, DNS ile
            // birlikte canOperateTeam kullanan iki aykırıydı; arayüz zaten USER'a silme
            // göstermiyordu, dolayısıyla bu yalnız API-only boşluğu kapatır.
            Long team = effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId());
            if (!SessionScope.canDeleteTeamResource(session, team)) return forbidden("Bu izleme üzerinde yetkiniz yok");
            boolean standalone = Boolean.TRUE.equals(m.getStandalone());
            if (standalone) {
                // 2026-10-07 (kullanıcı kararı): bağımsız izleme silmesi KALICI — diğer yedi türle aynı. Açık alarmları
                // (yalnız BU izlemenin) sessizce kapanır, kontrol serisi / özetleri / tanılamaları ve satır tek işlemde gider.
                // Eskiden deleted_at yazılıyordu (görünmez ama DB'de duran satır).
                requireDeletion().deleteStandalonePort(m);
                if (baselineConfigService != null)
                    baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.PORT, id);   // taban çizgisi config + örnekler (kalıcı silme)
            } else {
                // Envanter-türevi satırın "silmesi" duraklatmadır (envanterle yaşar; envanter kaydı silinince o da gider).
                // ALERTS-7 (2026-10-22): duraklatma güncellemedeki gibi BU izlemenin açık alarmlarını sessizce kapatır —
                // duraklatılan satır taranmaz, öksüz temizliği duraklatılmış host'u "var" sayar: alarm sonsuza dek açık
                // kalıyor ve aynı host'taki başka takımın gerçek alarmını da engelliyordu (Y-1 yabancı sahip).
                escalationService.resolveOpenAlertsSilently(m.getHost(),
                        Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW),
                        "Sistem (izleme duraklatıldı)", ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()));
                m.setActive(false);
                m.setUpdatedAt(ISO.format(Instant.now()));
                monitorHistory.stampUpdated(m, session);
                portMonitorRepo.save(m);
            }
            auditService.recordAction("MONITOR_DELETE", session, "PORT_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.PORT, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, MON_FIELDS),
                    standalone ? "kalıcı silme" : null, session);
            activityLog.recordLifecycle(ActivityLogService.PORT, m.getId(), m.getName(),
                    m.getHost() + ":" + m.getPort(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true, "permanent", standalone));
        }).orElse(notFound("Port monitor not found"));
    }

    @GetMapping("/port/{id}/history")
    public ResponseEntity<?> portHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        PortMonitor mon = findLivePort(id).orElse(null);
        if (mon == null) return notFound("Port monitor not found");
        var src = new CheckHistoryService.Source<PortCheck>() {
            public org.springframework.data.domain.Page<PortCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? portCheckRepo.findByMonitorIdAndOpenFalseAndCheckedAtBetween(id, f, t, p)
                            : portCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return portCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return portCheckRepo.countByMonitorIdAndOpenFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return portCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return portCheckRepo.historyBounds(id); }
        };
        return runHistory(session, effectiveTeam(mon.getHost(), mon.getStandalone(), mon.getTeamId()), src, "port",
                mon.getHost(), Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW),
                from, to, days, status, page, size, format, "port-history-" + id, List.of(
                new CsvColumn<>("checked_at", PortCheck::getCheckedAt),
                new CsvColumn<>("open", PortCheck::getOpen),
                new CsvColumn<>("response_ms", PortCheck::getResponseMs),
                new CsvColumn<>("error", PortCheck::getError)), response);
    }

    @PostMapping("/port/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerPort(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return findLivePort(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()));
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId())))
                return forbidden("Bu izleme üzerinde yetkiniz yok");
            Map<String, Object> r = portChecker.check(m);
            String now = ISO.format(Instant.now());
            PortCheck check = new PortCheck();
            check.setMonitorId(m.getId());
            check.setOpen(Boolean.TRUE.equals(r.get("open")));   // kardeşleriyle aynı: null-güvenli (SchedulerService:2806, bu dosya:1575)
            check.setResponseMs(r.get("response_ms") != null ? ((Number) r.get("response_ms")).longValue() : null);
            check.setError((String) r.get("error"));
            check.setCheckedAt(now);
            // Hata teşhisi (2026-10-05) — zamanlanmış turla AYNI kopyalama (SchedulerService.recheckPort)
            check.setFailureReason(com.sitemonitor.service.failure.CheckFailure.reasonOf(r));
            check.setFailureDetail(com.sitemonitor.service.failure.CheckFailure.detailOf(r));
            check.setManual(Boolean.TRUE);   // H paketi (2026-11-26, rapor B2): elle tetik erişilebilirliğe girmez
            PortCheck savedCheck = portCheckRepo.save(check);
            // Aktivite (2026-11-05, aktivite zenginleştirmesi): elle kontrol akışa MANUAL_CHECK + oturumdaki kullanıcı +
            // istek kimliği olarak düşer (eskiden hiç yazılmıyordu). Yalnız satır — alarm kararına dokunmaz.
            activityLog.recordCheck(ActivityLogService.PORT, m.getId(), m.getName(), m.getHost() + ":" + m.getPort(),
                    m.getTeamId(), true, actor(session), r, ActivityLogService.refs(savedCheck != null ? savedCheck : check));
            auditService.recordAction("MONITOR_TRIGGER", session, "PORT_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // ...ve ARDINDAN elle değerlendirme ASENKRON başlar (manual=true). 2026-09-29 ürün kararı: elle kontrol
            // ALARM AÇMAZ, eskalasyon / yeniden uyarı / fırtına tetiklemez — yalnız sağlıklı sonuç açık alarmı kapanış
            // kuralından geçirir. Toplu "Şimdi Kontrol Et" eskiden bu yolla teyit zinciri + alarm + kuruluş geneli fırtına
            // üretiyordu. Yeni alarm sonraki zamanlanmış turun normal teyit kurallarıyla açılır.
            schedulerService.evaluatePortNow(m, r);   // AYNI sonuç — ikinci kontrol/kayıt YOK
            return ok(enrichPort(m, check, certificateService.domainTeamNameMap(), teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getHost(), EscalationService.TYPE_PORT_DOWN).orElse(null)));
        }).orElse(notFound("Port monitor not found"));
    }

    /** SSH kuantum denetimi açılabilen port izlemesi: port 22, ham TCP (TCP / BANNER). */
    static boolean sshPqEligible(PortMonitor m) {
        if (m == null || m.getPort() == null || m.getPort() != com.sitemonitor.service.crypto.PqcHostList.SSH_PORT) return false;
        String p = m.getProtocol() == null ? "TCP" : m.getProtocol().trim().toUpperCase(java.util.Locale.ROOT);
        return "TCP".equals(p) || "BANNER".equals(p);
    }

    /**
     * Port 22 izlemesinde SSH kuantum (hibrit anahtar değişimi) denetimi (2026-12-24, kuantum geçişi paket K-B): YALNIZ
     * istenince — zamanlanmış tur yok, alarm yok, kontrol geçmişi satırı yok, hiçbir şey saklanmaz. Kimlik doğrulama
     * YAPILMAZ: tanıtım satırı + sunucunun ilk ikili paketi (KEXINIT) okunur, bağlantı kapanır (sunucu günlüğüne
     * "kimlik doğrulamadan önce kapandı" satırı düşer). Kapı "Şimdi kontrol et" ile aynı ({@code monitoring.trigger}
     * execute + çalıştırma kapsamı; görünmeyen izleme 404). Kişi başına dakikada 6, pod başına aynı anda 4.
     */
    @PostMapping("/port/{id}/ssh-pq")
    public ResponseEntity<Map<String, Object>> portSshPq(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return findLivePort(id).map(m -> {
            Long team = effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId());
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, team);
            if (hiddenResp != null) return hiddenResp;
            if (!canExecuteTeam(session, team)) {
                return forbidden(com.sitemonitor.util.Msg.t("Bu izleme üzerinde yetkiniz yok", "You have no permission on this monitor"));
            }
            if (!sshPqEligible(m)) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("success", false);
                b.put("code", "PQC_SSH_NOT_SSH_PORT");
                b.put("error", com.sitemonitor.util.Msg.t("SSH kuantum denetimi yalnız port 22'deki TCP / BANNER izlemelerinde açılır.",
                        "The SSH quantum check is available only on TCP / BANNER monitors on port 22."));
                return ResponseEntity.badRequest().body(b);
            }
            if (sshPq == null) {
                return ResponseEntity.status(503).header("Retry-After", "10").body(Map.<String, Object>of("success", false,
                        "code", "PQC_SSH_UNAVAILABLE", "error", com.sitemonitor.util.Msg.t(
                                "SSH kuantum denetimi bu sunucuda şu an kullanılamıyor; biraz sonra yeniden deneyin.",
                                "The SSH quantum check is not available on this server right now; try again shortly.")));
            }
            // izlemenin KENDİ vekil kararı (port denetiminin kuralı: AUTO / ON / OFF + NO_PROXY) — vekil gerekiyorsa SSH
            // ölçülmez (PROXY), bağlanılmaz; IP sürümü (v4 / v6 / auto) adres seçimini süzer
            com.sitemonitor.service.ProxyPolicyService.Decision pd = portChecker.proxyDecision(m.getHost(), m.getProtocol(), m.getUseProxy());
            boolean viaProxy = pd != null && pd.viaProxy();
            String user = actor(session);
            com.sitemonitor.service.crypto.SshPqService.Gate gate = sshPq.acquire(user);
            switch (gate) {
                case RATE_LIMITED -> {
                    long wait = sshPq.retryAfterSeconds(user);
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("success", false);
                    b.put("code", "RATE_LIMITED");
                    b.put("error", com.sitemonitor.util.Msg.t("Dakikada en çok " + com.sitemonitor.service.crypto.SshPqService.MANUAL_PER_MINUTE
                                    + " SSH denetimi yapabilirsiniz; " + wait + " sn sonra yeniden deneyin.",
                            "You can run at most " + com.sitemonitor.service.crypto.SshPqService.MANUAL_PER_MINUTE
                                    + " SSH checks a minute; try again in " + wait + " s."));
                    b.put("retry_after_seconds", wait);
                    return ResponseEntity.status(429).header("Retry-After", String.valueOf(wait)).body(b);
                }
                case BUSY -> {
                    return sshPqBusy();
                }
                case CLOSING -> {
                    return ResponseEntity.status(503).header("Retry-After", "10").body(Map.<String, Object>of("success", false,
                            "code", "PQC_SSH_UNAVAILABLE", "error", com.sitemonitor.util.Msg.t(
                                    "SSH kuantum denetimi şu an başlatılamıyor (sunucu yeniden başlıyor); biraz sonra yeniden deneyin.",
                                    "The SSH quantum check cannot be started right now (the server is restarting); try again shortly.")));
                }
                default -> { }
            }
            Map<String, Object> r;
            try {
                // denetim dış bağlantıdan ÖNCE (testPort deseni): "kim sunucuya nereye bağlanmasını söyledi"
                auditService.recordAction("PQC_SSH_CHECK", session, "PORT_MONITOR", String.valueOf(m.getId()),
                        AuditDetail.of("host", m.getHost(), "port", m.getPort()), null);
            } catch (RuntimeException e) {
                sshPq.release();
                throw e;
            }
            try {
                // pod yuvasını probeManual bırakır (ölçüm iş parçacığı gerçekten bitince)
                r = new LinkedHashMap<>(sshPq.probeManual(m.getHost(), m.getPort(), viaProxy, m.getIpVersion()));
            } catch (com.sitemonitor.service.crypto.SshPqService.BusyException busy) {
                return sshPqBusy();
            }
            r.put("checked_at", ISO.format(Instant.now()));
            r.put("monitor_id", m.getId());
            return ok(r);
        }).orElse(notFound(com.sitemonitor.util.Msg.t("Port izlemesi bulunamadı", "Port monitor not found")));
    }

    /** 429 PQC_SSH_BUSY — pod'un elle SSH denetim yuvaları dolu. */
    private static ResponseEntity<Map<String, Object>> sshPqBusy() {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("success", false);
        b.put("code", "PQC_SSH_BUSY");
        b.put("error", com.sitemonitor.util.Msg.t("Sunucu şu an başka SSH denetimleri koşuyor; birkaç saniye sonra yeniden deneyin.",
                "The server is running other SSH checks right now; try again in a few seconds."));
        b.put("retry_after_seconds", 5);
        return ResponseEntity.status(429).header("Retry-After", "5").body(b);
    }

    /** Kaydetmeden canli kontrol — formdaki tip/expect/sendData ile bir kez calistirir; ne dondugunu + alarm
     *  kosulunun (open) saglanip saglanmadigini doner. Kayit olusturmaz/guncellemez. */
    @PostMapping("/port/test")
    public ResponseEntity<Map<String, Object>> testPort(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (blank(body.get("host"))) return badRequest("host zorunlu");
        if (!(body.get("port") instanceof Number)) return badRequest("port zorunlu");
        String host = body.get("host").toString().trim();
        int port = ((Number) body.get("port")).intValue();
        if (port < 1 || port > 65535) return badRequest("port 1-65535 araliginda olmali");
        int timeoutMs = clampTimeoutMs(body.get("timeoutMs"), 5000);   // N3: test ucu da tavanlı
        String type = normalizePortType(body.get("protocol"));
        String send = blank(body.get("sendData")) ? null : body.get("sendData").toString();
        if (send != null) requireAdmin(session);   // ham payload (BANNER/UDP arbitrary bayt) → yalnız admin (iç-servis SSRF payload'u)
        String expect = blank(body.get("expect")) ? null : body.get("expect").toString().trim();
        // Denetim: dış bağlantıdan ÖNCE. Bu uç sunucudan keyfi host:port'a el sıkışması açtırır;
        // "kim sunucuya neye bağlanmasını söyledi" sorusu, çağrı timeout'a düşse de cevaplanmalı.
        // Payload İÇERİĞİ yazılmaz (iç-servis komutu olabilir) — yalnız varlığı.
        auditService.recordAction("MONITOR_TEST", session, "PORT_MONITOR", "test",
                AuditDetail.of("host", host, "port", port, "protocol", type,
                        "send_data", send != null, "expect", expect != null), null);
        String ipVersion = body.get("ipVersion") != null && java.util.Set.of("v4", "v6", "auto").contains(body.get("ipVersion").toString())
                ? body.get("ipVersion").toString() : "auto";
        // Vekil (2026-09-24): formdaki tercihle aynı karar — kaydedince zamanlayıcının gideceği yol test edilsin.
        com.sitemonitor.service.ProxyPolicyService.Decision pd = portChecker.proxyDecision(host, type, body.get("useProxy") == null ? null : body.get("useProxy").toString());
        if (pd == null) pd = com.sitemonitor.service.ProxyPolicyService.Decision.direct("monitor");
        Map<String, Object> r = portChecker.check(host, port, timeoutMs, type, send, expect, ipVersion, pd.viaProxy());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type",          type);
        out.put("via",           r.getOrDefault("via", "direct"));
        out.put("proxy_bypassed", pd.bypassed());
        out.put("proxy_refused", Boolean.TRUE.equals(r.get("proxy_refused")));
        out.put("open",          Boolean.TRUE.equals(r.get("open")));   // kontrol gecti mi (acik/eslesti)
        out.put("condition_met", Boolean.TRUE.equals(r.get("open")));   // alarm kosulu = kontrolun gecmesi
        out.put("response_ms",   r.get("response_ms"));
        out.put("detail",        r.get("detail"));                      // donen: HTTP durum / banner / TLS surumu
        out.put("error",         r.get("error"));
        out.put("expect",        expect);
        return ok(out);
    }

    private Map<String, Object> enrichPort(PortMonitor m, PortCheck latest, Map<String, String> teamMap, Map<Long, String> teamById, AlertEvent openAlarm) {
        return enrichPort(m, latest, teamMap, teamById, openAlarm, effectiveTeam(m.getHost(), m.getStandalone(), m.getTeamId()));
    }

    /** {@code effTeam}: satırın ETKİN takımı ({@link #effectiveTeam} / liste yolunda {@link #effectiveTeamFrom}). */
    private Map<String, Object> enrichPort(PortMonitor m, PortCheck latest, Map<String, String> teamMap, Map<Long, String> teamById,
                                           AlertEvent openAlarm, Long effTeam) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",              m.getId());
        item.put("name",            m.getName());
        item.put("host",            m.getHost());
        // Manuel eklenen kayıt takımı teamId'den; otomatik üretilen (teamId=null) kayıt domain→takım haritasından.
        // team_id ile team_name AYNI kaynaktan (effectiveTeam) — bkz. enrichDns.
        item.put("team_id",         effTeam);
        item.put("notification_group_id",         m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",       m.getTeamId() != null ? teamById.get(m.getTeamId()) : teamMap.get(m.getHost()));
        item.put("group_name",      m.getGroupName());
        item.put("port",            m.getPort());
        item.put("protocol",        m.getProtocol());
        item.put("expect",          m.getExpect());
        item.put("send_data",       m.getSendData());
        item.put("active",          m.getActive());
        item.put("interval_seconds",m.getIntervalSeconds());
        item.put("timeout_ms",      m.getTimeoutMs());
        item.put("confirm_attempts",          m.getConfirmAttempts());
        item.put("confirm_interval_seconds",  m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("tags",                      m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",              m.getNotifyEmail());
        item.put("notify_webhook",              m.getNotifyWebhook());
        item.put("slow_response_enabled",     m.getSlowResponseEnabled());
        item.put("slow_threshold_ms",         m.getSlowThresholdMs());
        item.put("ip_version",                m.getIpVersion());
        putPortProxyFields(item, m);
        item.put("standalone",      m.getStandalone());
        item.put("created_at",      m.getCreatedAt());
        item.put("updated_at",      m.getUpdatedAt());
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            item.put("status",      latest.getOpen() ? "open" : "closed");
            item.put("response_ms", latest.getResponseMs());
            item.put("checked_at",  latest.getCheckedAt());
            item.put("error",       latest.getError());
        } else {
            item.put("status",      "unknown");
            item.put("response_ms", null);
            item.put("checked_at",  null);
            item.put("error",       null);
        }
        return item;
    }

    /** Ortak: port feature alanlarını (tags/notifyEmail/slow-response/ipVersion) body'den uygular. */
    /**
     * Envanter-turevi bir monitorun KIMLIK alani degistiyse envanter bagini kopar.
     *
     * <p><b>Neden sart.</b> {@code listPort}/{@code listDns} envanter-turevi monitoru
     * {@code host:port} (DNS'te {@code domain}) DEGERININ KENDISIYLE eslestiriyor. Kullanici hedefi
     * degistirince o anahtar ortadan kalkar, liste envanter domain'ini "eksik" sanar ve ESKI hedefle
     * yepyeni bir monitor uretip kaydeder. Kullanicinin duzenlemesi geri donmus gorunur (sessiz veri
     * kaybi) ve her duzenleme bir satir daha dogurur.
     *
     * <p>Kullanici hedefi envanterdekinden baska bir yere cevirdiyse o satir artik envantere bagli
     * degildir — {@code standalone}'un tanimi zaten budur. Envanter domain'i bir sonraki listede
     * yeniden turetilir: bu DOGRU davranis, cunku envanterde duran domain'in kapsamasi surmelidir.
     * Fark su ki artik kullanicinin kaydini EZEREK degil, yaninda oluyor.
     *
     * @return baglantinin bu istekte koparilmis olup olmadigi (arayuz kullaniciyi bilgilendirir)
     */
    /** Host/alan adı karşılaştırması — DNS harf duyarsızdır. */
    private static boolean eqHost(String a, String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }

    private static boolean detachIfIdentityChanged(PortMonitor m, String prevHost, Integer prevPort) {
        if (Boolean.TRUE.equals(m.getStandalone())) return false;
        // equalsIgnoreCase: "Example.com" → "example.com" AYNI hedeftir. Duyarlı karşılaştırma
        // yalnız harf kasası değişen bir düzenlemede envanter bağını koparıp mükerrer satır
        // doğuruyordu — düzeltmenin engellemeyi amaçladığı sınıfın ta kendisi. updateDns'in
        // guard'ı (:1608) aynı soruyu zaten equalsIgnoreCase ile soruyor.
        if (eqHost(prevHost, m.getHost()) && Objects.equals(prevPort, m.getPort())) return false;
        m.setStandalone(true);
        return true;
    }

    /** {@link #detachIfIdentityChanged(PortMonitor, String, Integer)} DNS ikizi — kimlik = domain. */
    private static boolean detachIfIdentityChanged(DnsMonitor m, String prevDomain) {
        if (Boolean.TRUE.equals(m.getStandalone())) return false;
        if (eqHost(prevDomain, m.getDomain())) return false;
        m.setStandalone(true);
        return true;
    }

    private void applyPortFeatureFields(PortMonitor m, Map<String, Object> body) {
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail")         instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")          instanceof Boolean b) m.setNotifyWebhook(b);
        if (body.get("slowResponseEnabled") instanceof Boolean b) m.setSlowResponseEnabled(b);
        if (body.get("slowThresholdMs")     instanceof Number n)  m.setSlowThresholdMs(Math.max(1, n.intValue()));
        if (body.get("ipVersion") != null) {
            String v = body.get("ipVersion").toString().trim();
            m.setIpVersion(java.util.Set.of("v4", "v6", "auto").contains(v) ? v : "auto");
        }
        // Vekil tercihi (2026-09-24): null/bilinmeyen = OFF — mevcut port izlemelerinin yolu değişmez.
        if (body.containsKey("useProxy")) m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeModeDefaultOff(body.get("useProxy")));
    }

    /** Port satırına vekil alanları (2026-09-24): HTTP kartıyla aynı adlar + UDP'nin vekilden geçemediği bilgisi. */
    private void putPortProxyFields(Map<String, Object> item, PortMonitor m) {
        String mode = com.sitemonitor.service.ProxyPolicyService.normalizeModeDefaultOff(m.getUseProxy());
        item.put("use_proxy",       mode);
        // OFF (mevcut tüm kayıtlar): rozet alanı YOK — kart meta proxy_effective görünce "Doğrudan" rozeti ekler; mevcut
        // port kartlarının görünümü değişmesin. Vekil yalnız bilinçle seçildiğinde kartta görünür.
        if (com.sitemonitor.service.ProxyPolicyService.OFF.equals(mode)) return;
        com.sitemonitor.service.ProxyPolicyService.Decision d = portChecker.proxyDecision(m.getHost(), m.getProtocol(), mode);
        if (d == null) return;
        boolean udp = d.wanted() && "UDP".equalsIgnoreCase(String.valueOf(m.getProtocol()));
        item.put("proxy_effective", d.via());
        // UDP: vekil istendi ama geçemez — "NO_PROXY/tanımsız" demek yanlış neden olurdu; kaynak "udp"
        item.put("proxy_source",    udp ? "udp" : d.source());
        item.put("proxy_bypassed",  !udp && d.bypassed());
        item.put("proxy_udp",       udp);
    }

    /**
     * Port formunun vekil bilgisi (2026-09-24): vekil tanımlı mı ve CONNECT tüneline izin verilen portlar — kullanıcı
     * vekil seçerken hangi portların vekilden denetlenebileceğini formda görür.
     */
    @GetMapping("/port/proxy-info")
    public ResponseEntity<Map<String, Object>> portProxyInfo(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured",    portChecker.proxyConfigured());
        out.put("connect_ports", portChecker.proxyConnectPorts());
        return ok(out);
    }

    // ── DNS Monitors ──────────────────────────────────────────────────────────

    @GetMapping("/dns")
    public ResponseEntity<Map<String, Object>> listDns(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        // Elle yüklenen sertifika (2026-10-06) ağ hedefi değil → envanter türevi izleme ne oluşturulur ne listelenir.
        List<CertificateInventory> inventory = inventoryRepo.findByActiveTrueOrderByDomainAsc().stream()
                .filter(inv -> !inv.isManual()).toList();
        String now = ISO.format(Instant.now());

        // Tüm monitörleri tek sorguda yükle, domain ile indeksle (en küçük id = findFirst...OrderByIdAsc).
        Map<String, DnsMonitor> monitorByDomain = new HashMap<>();
        for (DnsMonitor m : dnsMonitorRepo.findAll()) {
            if (Boolean.TRUE.equals(m.getStandalone())) continue;   // standalone'lar envantere bağlı değil — ayrı işlenir
            monitorByDomain.merge(m.getDomain(), m, (a, b) -> a.getId() <= b.getId() ? a : b);
        }

        // Eksik domainler için monitörleri tek batch insert'te lazy-provision et (eski: döngüde tek tek save).
        List<DnsMonitor> toCreate = new ArrayList<>();
        for (CertificateInventory inv : inventory) {
            if (!monitorByDomain.containsKey(inv.getDomain())) {
                DnsMonitor m = new DnsMonitor();
                m.setName(inv.getDomain());
                m.setDomain(inv.getDomain());
                m.setTeamId(inv.getTeamId());   // envanter-türevi: takım envanter domain'inden (takım zorunlu)
                m.setRecordType("A");
                m.setActive(true);
                m.setIntervalSeconds(300);
                m.setCreatedAt(now);
                m.setUpdatedAt(now);
                monitorByDomain.put(inv.getDomain(), m);
                toCreate.add(m);
            }
        }
        if (!toCreate.isEmpty()) {
            try {
                dnsMonitorRepo.saveAll(toCreate);
            } catch (org.springframework.dao.DataIntegrityViolationException race) {
                log.debug("DNS monitör lazy-provision yarışı — yeniden okunuyor: {}", race.getMessage());
                reloadDnsMonitors(monitorByDomain);
            }
        }

        // Her monitör için en güncel kayıt — tek toplu sorgu (eski: monitör başına findTop... → N+1).
        Map<Long, DnsRecord> latestByMonitor = dnsRecordRepo.findLatestPerMonitor().stream()
                .filter(r -> r.getMonitorId() != null)
                .collect(Collectors.toMap(DnsRecord::getMonitorId, r -> r, (a, b) -> a));

        Map<String, String> teamMap = certificateService.domainTeamNameMap();
        Map<Long, String> teamById = teamNameMap();
        List<DnsMonitor> standaloneMonitors = dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull();   // duraklatılmış DÂHİL, silinmiş HARİÇ (2026-09-27)
        // Açık DNS alarmlarını tek sorguda çek → satırlarda aktif-alarm rozeti (envanter + standalone domainleri).
        // IDOR: yalnız görüş kapsamındaki envanter satırları listelenir (bkz. inventoryViewable).
        List<CertificateInventory> visibleInventory = inventory.stream()
                .filter(inv -> inventoryViewable(session, inv)).toList();
        Set<String> alarmDomains = new HashSet<>();
        for (CertificateInventory inv : visibleInventory) alarmDomains.add(inv.getDomain());
        for (DnsMonitor m : standaloneMonitors) if (m.getDomain() != null) alarmDomains.add(m.getDomain());
        Map<String, AlertEvent> dnsAlarms = openDnsAlarmsByDomain(alarmDomains);
        List<Map<String, Object>> result = new ArrayList<>();
        for (CertificateInventory inv : visibleInventory) {
            DnsMonitor monitor = monitorByDomain.get(inv.getDomain());
            if (monitor == null) continue;   // yarış sonrası eksikse satırı atla (bkz. port yolu)
            DnsRecord latest = monitor.getId() != null ? latestByMonitor.get(monitor.getId()) : null;
            // Etkin takım yüklü envanter satırından (PF2 #3 — satır başına findByDomain yok): domain == inv.getDomain() (anahtar eşleşmesi).
            result.add(enrichDns(monitor, latest, teamMap, teamById, dnsAlarms.get(inv.getDomain()),
                    effectiveTeamFrom(monitor.getDomain(), monitor.getStandalone(), monitor.getTeamId(), inv)));
        }
        // Standalone (sertifikadan bağımsız) monitörler — envanter döngüsünde yok; takım görüş kapsamına göre ekle.
        for (DnsMonitor m : standaloneMonitors) {
            if (!SessionScope.canViewMonitoring(session, m.getTeamId())) continue;
            DnsRecord latest = m.getId() != null ? latestByMonitor.get(m.getId()) : null;
            result.add(enrichDns(m, latest, teamMap, teamById, dnsAlarms.get(m.getDomain()),
                    effectiveTeamFrom(m.getDomain(), m.getStandalone(), m.getTeamId(), null)));   // bağımsız → kendi takımı
        }
        return ok(withDiagnoseFlag(session, result));
    }

    /** DNS sayfasından STANDALONE (sertifikadan bağımsız) monitör oluşturur. monitoring.crud yetkili
     *  kullanıcı ekler; monitör + alarm resolveWriteTeam ile kullanıcının takımına atanır. */
    @PostMapping("/dns")
    public ResponseEntity<Map<String, Object>> createDns(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("domain")))     return badRequest("domain zorunludur");
        if (blank(body.get("recordType"))) return badRequest("recordType zorunludur");
        String domain = body.get("domain").toString().trim().toLowerCase(java.util.Locale.ROOT);   // envanterle aynı anahtar
        String recordType = body.get("recordType").toString().trim().toUpperCase();
        if (!DNS_RECORD_TYPES.contains(recordType)) return badRequest("Geçersiz DNS kayıt tipi: " + recordType);
        // Aynı (domain, recordType) standalone monitör zaten varsa hata dön; sessizce mevcut kaydı
        // dönmek "kaydedildi" izlenimi verip Kopyala akışını fark edilmeden boşa düşürüyordu (Ping/Port ile aynı davranış).
        // CANLI satır (aktif YA DA duraklatılmış — duraklatılan listede görünür, kullanıcı onu sürdürmeli) ENGELDİR.
        //
        // 2026-10-07 (kullanıcı kararı: silme KALICI): silinen izleme satırıyla birlikte gider, dolayısıyla engel olamaz ve
        // CANLANDIRILMAZ — her ekleme TEMİZ yeni satırdır. (Eskiden yumuşak silinmiş satır kimliği + ilk oluşturma künyesiyle
        // canlandırılıyordu; eski sürümden kalan böyle bir satır tek seferlik temizlikle kalıcı silinir ve sorgu onu zaten
        // saymaz: deleted_at IS NULL.)
        DnsMonitor live = dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull(domain, recordType)
                .orElse(null);
        if (live != null) return badRequest(dnsDuplicateMsg(live, Boolean.TRUE.equals(live.getActive())   // sahibi takım adıyla (2026-09-28)
                ? "Bu (domain, kayıt tipi) için zaten bir izleme var; mükerrer DNS monitörü oluşturulamaz."
                : "Bu (domain, kayıt tipi) için duraklatılmış bir izleme var; yenisini eklemek yerine onu sürdürün."));
        String now = ISO.format(Instant.now());
        DnsMonitor m = new DnsMonitor();   // varsayılan ayarlarla; deletedAt = null
        m.setName(blank(body.get("name")) ? domain : body.get("name").toString().trim());
        m.setDomain(domain);
        m.setRecordType(recordType);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        m.setStandalone(true);                          // sertifikadan bağımsız → envanter-skip'i baypas eder
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null)
            return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.DnsMonitor());
        m.setTeamId(teamId);   // alarm yönlendirme + liste kapsamı için takım
        Object ev = body.get("expectedValue");          // beklenen-değer kilidi (opsiyonel)
        requireValidDnsExpected(ev == null ? null : ev.toString(), recordType);   // ağ aralığı satırları (2026-11-18)
        m.setExpectedValue(ev != null && !ev.toString().isBlank() ? ev.toString().trim() : null);
        m.setPropagationCheck(Boolean.TRUE.equals(body.get("propagationCheck")));   // çoklu-resolver tutarlılık (opt-in)
        m.setSlowThresholdMs(clampSlow(body.get("slowThresholdMs")));               // per-monitor yavaş eşiği (boş=global)
        if (body.get("dnsChangeAlertEnabled") != null)                              // DNS_CHANGED aç/kapa (null=açık)
            m.setDnsChangeAlertEnabled(Boolean.TRUE.equals(body.get("dnsChangeAlertEnabled")));
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));   // mantıksal grup (serbest-form)
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        // Kanal bayraklari burada HIC okunmuyordu: "Kopyala" akisinda e-posta/webhook KAPALI bir
        // izlemenin kopyasi ACIK doguyordu — kullanicinin bilincli tercihi sessizce kayboluyordu.
        if (body.get("notifyEmail")   instanceof Boolean nb) m.setNotifyEmail(nb);
        if (body.get("notifyWebhook") instanceof Boolean wb) m.setNotifyWebhook(wb);
        // KIRPMA sunucuda: diger yedi tur clampAttempts/clampInterval/clampRecovery kullaniyor,
        // DNS ve Domain'de sinir yalnizca FORMDA vardi. API'ye dogrudan
        // confirmIntervalSeconds=2000000000 gonderilirse teyit zinciri pratikte sonsuza ertelenir
        // ve o izlemenin kesinti alarmi HIC acilmaz — hicbir hata satiri da dusmez.
        if (body.get("confirmAttempts")         instanceof Number cn) m.setConfirmAttempts(clampAttempts(cn.intValue()));
        if (body.get("confirmIntervalSeconds")  instanceof Number cn) m.setConfirmIntervalSeconds(clampInterval(cn.intValue()));
        if (body.get("recoveryChecks")          instanceof Number cn) m.setRecoveryChecks(clampRecovery(cn.intValue()));
        if (body.get("recoveryIntervalSeconds") instanceof Number cn) m.setRecoveryIntervalSeconds(clampInterval(cn.intValue()));
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        DnsMonitor saved = dnsMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "DNS_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.DNS, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.DNS, saved.getId(), saved.getName(),
                saved.getDomain() + " " + saved.getRecordType(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichDns(saved, null, certificateService.domainTeamNameMap(), teamNameMap(), openDnsAlarm(saved.getDomain())));
    }

    @PutMapping("/dns/{id}")
    public ResponseEntity<Map<String, Object>> updateDns(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = findLiveDns(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return findLiveDns(id).map(m -> {
            // Kapı, sekiz kardeş türle AYNI: izlemenin takımı üzerinde yetki (bkz. updatePort).
            //
            // Eskiden envanter-türevi satır requireAdmin istiyordu ve DNS bunu yapan TEK türdü.
            // Koruyucu bir değeri yoktu: envanter-türevi DNS kaydı takımını ENVANTERDEN alıyor
            // (lazy-provision: setTeamId(inv.getTeamId())), yani aynı takım yöneticisi zaten aynı
            // domainin Port izlemesini ve envanter kaydının KENDİSİNİ yönetebiliyordu. Tek ürettiği
            // sonuç, arayüzde açıklamasız bir çıkmazdı: kart üzerindeki bütün düğmeler kayboluyor,
            // kullanıcı bunu yetki kuralı değil ARIZA sanıyordu.
            if (!canOperateTeam(session, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId())))
                return forbidden("Bu monitörü düzenleme yetkiniz yok");
            guardSharedNotificationFields(session, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()), body, m);
            // Takım değişimi YAN ETKİDEN (alan adı değişince alarm kapatma) ÖNCE çözülür (inceleme 5); yalnız BAĞIMSIZ satırda —
            // türetilmiş satır envanterin takımını izler, gövdedeki takım zaten yok sayılır (inceleme 6: yersiz 403 vermesin)
            final Long _nextTeam = Boolean.TRUE.equals(m.getStandalone()) && body.containsKey("teamId")
                    ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
            // Kayıt tipi izin listesi (2026-10-08): createDns/testDns'teki DNS_RECORD_TYPES güncellemede yoktu — "SOA"/"x"
            // gibi değerler saklanıp her taramada hata üretiyordu. Yan etkilerden (alarm kapatma) ÖNCE; saklı değerle AYNI
            // gelen eski tip muaf (eski kayıt düzenlenebilir kalır).
            if (body.get("recordType") != null) {
                String rt = body.get("recordType").toString().trim().toUpperCase(java.util.Locale.ROOT);
                if (!DNS_RECORD_TYPES.contains(rt) && !rt.equalsIgnoreCase(String.valueOf(m.getRecordType()).trim())) {
                    String shown = rt.length() > 20 ? rt.substring(0, 20) + "…" : rt;
                    throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("recordType", com.sitemonitor.util.Msg.t(
                            "Geçersiz DNS kayıt tipi: '" + shown + "'. Şunlardan birini seçin: A, AAAA, CNAME, MX, TXT, NS.",
                            "Invalid DNS record type: '" + shown + "'. Choose one of: A, AAAA, CNAME, MX, TXT, NS."));
                }
            }
            // Beklenen-değer ağ aralığı satırları (2026-11-18) — yan etkilerden ÖNCE. Liste ve kayıt tipi kayıtlı hâliyle
            // AYNIYSA yeniden doğrulanmaz (eski kayıt düzenlenebilir kalır); biri değiştiyse etkin hâliyle doğrulanır.
            {
                String nextType = body.get("recordType") != null
                        ? body.get("recordType").toString().trim().toUpperCase(java.util.Locale.ROOT) : m.getRecordType();
                Object rawExpected = body.containsKey("expectedValue") ? body.get("expectedValue") : m.getExpectedValue();
                String nextExpected = rawExpected != null && !rawExpected.toString().isBlank() ? rawExpected.toString().trim() : null;
                boolean expectedChanged = !java.util.Objects.equals(nextExpected, m.getExpectedValue());
                boolean typeChanged = !String.valueOf(nextType).trim().equalsIgnoreCase(String.valueOf(m.getRecordType()).trim());
                if (expectedChanged || typeChanged) requireValidDnsExpected(nextExpected, nextType);
            }
            final String _prevDomain = m.getDomain();
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("domain") != null) {
                String newDomain = ((String) body.get("domain")).trim().toLowerCase(java.util.Locale.ROOT);
                if (m.getDomain() != null && !m.getDomain().equalsIgnoreCase(newDomain)) {
                    String finalType = body.get("recordType") != null
                            ? ((String) body.get("recordType")).trim().toUpperCase() : m.getRecordType();
                    // (domain, kayıt tipi) mükerrer guard — yalnız standalone (envanter-türevinde domain envanterle bağlı)
                    DnsMonitor clash = Boolean.TRUE.equals(m.getStandalone())
                            ? dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull(newDomain, finalType)
                                 .filter(x -> !x.getId().equals(id)).orElse(null)
                            : null;
                    if (clash != null) return badRequest(dnsDuplicateMsg(clash, "Bu (domain, kayıt tipi) için zaten bir monitör var"));
                    // Domain DEĞİŞTİ → eski domain'in açık DNS alarmlarını sessizce kapat: aksi halde recovery yeni
                    // domain'e döner, eski-domain alarmı öksüz kalır ve asla resolve edilmez (takılı alarm).
                    escalationService.resolveOpenAlertsSilently(m.getDomain(), DNS_ALERT_TYPES, "Sistem (domain değişti)",
                            ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()));   // D-b1: yalnız bu izlemenin olayı
                }
                m.setDomain(newDomain);
            }
            if (body.get("recordType")      != null) m.setRecordType(((String) body.get("recordType")).trim().toUpperCase(java.util.Locale.ROOT));
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getDomain(), DNS_ALERT_TYPES, ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()));
            if (body.get("active")          != null) m.setActive((Boolean) body.get("active"));
            if (body.get("notifyEmail")   instanceof Boolean b) m.setNotifyEmail(b);
            if (body.get("notifyWebhook")   instanceof Boolean b) m.setNotifyWebhook(b);
            // KIRPMA: createDns kirpiyor, updateDns kirpmiyordu — ayni sinifin son halkasi.
            if (body.get("confirmAttempts")         instanceof Number cn) m.setConfirmAttempts(clampAttempts(cn.intValue()));
            if (body.get("confirmIntervalSeconds")  instanceof Number cn) m.setConfirmIntervalSeconds(clampInterval(cn.intValue()));
            if (body.get("recoveryChecks")          instanceof Number cn) m.setRecoveryChecks(clampRecovery(cn.intValue()));
            if (body.get("recoveryIntervalSeconds") instanceof Number cn) m.setRecoveryIntervalSeconds(clampInterval(cn.intValue()));
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (Boolean.TRUE.equals(m.getStandalone()) && body.containsKey("teamId"))
                m.setTeamId(_nextTeam);
            final String _prevExpected = m.getExpectedValue();
            final Boolean _prevPropagation = m.getPropagationCheck();
            if (body.containsKey("expectedValue")) {   // beklenen-değer kilidi (boş = kilit kapalı)
                Object ev = body.get("expectedValue");
                m.setExpectedValue(ev != null && !ev.toString().isBlank() ? ev.toString().trim() : null);
            }
            if (body.containsKey("propagationCheck"))   // çoklu-resolver tutarlılık (opt-in)
                m.setPropagationCheck(Boolean.TRUE.equals(body.get("propagationCheck")));
            closeDisabledDnsChecks(m, _prevExpected, _prevPropagation);
            if (body.containsKey("slowThresholdMs"))    // per-monitor yavaş eşiği (boş=global)
                m.setSlowThresholdMs(clampSlow(body.get("slowThresholdMs")));
            if (body.containsKey("dnsChangeAlertEnabled"))   // DNS_CHANGED aç/kapa (null=açık)
                m.setDnsChangeAlertEnabled(Boolean.TRUE.equals(body.get("dnsChangeAlertEnabled")));
            if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
            // Envanter türevi DNS satırının alarmı envanter (etkin) takımına gider — grup o takımın olmalı (2026-11-19)
            m.setNotificationGroupId(applyNotificationGroup(body, Boolean.TRUE.equals(m.getStandalone()) ? m.getTeamId()
                    : effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            boolean detached = detachIfIdentityChanged(m, _prevDomain);
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            DnsMonitor saved = dnsMonitorRepo.save(m);
            if (detached && baselineConfigService != null)   // alan adı (taban çizgisi hedefi) değişti → eski örnekler karışmasın
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.DNS, saved.getId());
            // Alan adı değişti → eski alan adının son kaydı değişiklik tabanı olmasın, bekleyen değişiklik bastırılır (2026-11-19)
            if (permanentDeletion != null && _prevDomain != null && saved.getDomain() != null
                    && !_prevDomain.equalsIgnoreCase(saved.getDomain())) {
                permanentDeletion.markDnsTargetChanged(saved.getId(), _prevDomain);
            }
            auditService.recordAction("MONITOR_UPDATE", session, "DNS_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, MON_FIELDS)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.DNS, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.DNS, saved.getDomain() + " " + saved.getRecordType(), session);
            Map<String, Object> item = enrichDns(saved, dnsRecordRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    certificateService.domainTeamNameMap(), teamNameMap(), openDnsAlarm(saved.getDomain()));
            item.put("detached_from_inventory", detached);
            return ok(item);
        }).orElse(notFound("DNS monitor not found"));
    }

    @DeleteMapping("/dns/{id}")
    public ResponseEntity<Map<String, Object>> deleteDns(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = findLiveDns(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return findLiveDns(id).map(m -> {
            // KAPI: silme, kardeşlerin YEDİSİNDE olduğu gibi canManage — yani TEAM_ADMIN ve üstü.
            // dba22f1a bunu canOperateTeam'e çekmişti; o, sıradan USER'ı da kendi takımı için
            // geçirir ve silme sütununu 9 türün 7'sinden ayırırdı. USER kaybetmiyor: kendi satırını
            // düzenleyebiliyor ve formdaki "aktif" anahtarıyla duraklatabiliyor.
            Long team = effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId());
            if (!SessionScope.canDeleteTeamResource(session, team)) return forbidden("Bu monitörü silme yetkiniz yok");
            // Envanter-türevi satırda silme = DURAKLATMA (kart düğmesi "İzlemeyi durdur (envanter-türevi kayıt silinmez)"
            // vaadini verir; satır envanterle yaşar, envanter kaydı silinince o da gider).
            //
            // 2026-10-07 (kullanıcı kararı: "silme işlemi her şekilde kalıcı olsun"): bağımsız satırda silme KALICI — diğer
            // yedi türle aynı. Açık alarmları (yalnız BU izlemenin) sessizce kapanır, DNS kayıt serisi / tanılamaları ve
            // satır tek işlemde gider; aynı domain+tip yeniden eklenince TEMİZ yeni satır açılır (canlandırma kaldırıldı).
            // Not: updateDns'teki detachIfIdentityChanged türev satırı alan adı değişince standalone yapar — o andan sonra
            // satır gerçekten bağımsız bir izlemedir ve silmesi de kalıcıdır (kullanıcı onay penceresinde bunu görür).
            boolean standalone = Boolean.TRUE.equals(m.getStandalone());
            if (standalone) {
                requireDeletion().deleteStandaloneDns(m);
                if (baselineConfigService != null)
                    baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.DNS, id);   // taban çizgisi config + örnekler (kalıcı silme)
            } else {
                // ALERTS-7 (2026-10-22): duraklatma BU izlemenin açık DNS alarmlarını sessizce kapatır (Port ile aynı gerekçe;
                // DNS'in öksüz temizliği de yok — alarm hiç kapanmıyordu).
                escalationService.resolveOpenAlertsSilently(m.getDomain(), DNS_ALERT_TYPES,
                        "Sistem (izleme duraklatıldı)", ownerCtxDual(m.getId(), m.getStandalone(), m.getTeamId()));
                m.setActive(false);
                m.setUpdatedAt(ISO.format(Instant.now()));
                dnsMonitorRepo.save(m);
            }
            auditService.recordAction("MONITOR_DELETE", session, "DNS_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.DNS, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, MON_FIELDS),
                    standalone ? "kalıcı silme" : null, session);
            activityLog.recordLifecycle(ActivityLogService.DNS, m.getId(), m.getName(),
                    m.getDomain() + " " + m.getRecordType(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true, "permanent", standalone));
        }).orElse(notFound("DNS monitor not found"));
    }

    @GetMapping("/dns/{id}/history")
    public ResponseEntity<?> dnsHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "false") boolean changedOnly,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        DnsMonitor mon = findLiveDns(id).orElse(null);
        if (mon == null) return notFound("DNS monitor not found");
        String effStatus = changedOnly ? "changed" : status;   // eski changedOnly paramı geriye-uyum sugar'ı
        // Hata teşhisi (2026-10-05): DNS'te iki süzgeç — "changed" (Değişenler, eskisi gibi; sayaç counts.fail) ve "fail"
        // (Başarısız sorgu: boş değer; sayaç counts.errors). Eskiden status=fail da "Değişenler"e düşüyordu.
        boolean failedLookups = "fail".equalsIgnoreCase(effStatus);
        var src = new CheckHistoryService.Source<DnsRecord>() {
            public org.springframework.data.domain.Page<DnsRecord> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                if (fail && failedLookups) return dnsRecordRepo.findFailedByMonitorIdBetween(id, f, t, p);
                return fail ? dnsRecordRepo.findChangedByMonitorIdBetween(id, f, t, p)
                            : dnsRecordRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return dnsRecordRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return dnsRecordRepo.countChangedByMonitorIdBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return !fail || !failedLookups; }   // PF2 #10: "başarısız sorgu" kipinde sayfa ≠ fail() (değişenler)
            @Override public Long errors(String f, String t) { return dnsRecordRepo.countFailedByMonitorIdBetween(id, f, t); }
            public List<Object[]> histogram(String f, String t, int len) { return dnsRecordRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return dnsRecordRepo.historyBounds(id); }
        };
        return runHistory(session, effectiveTeam(mon.getDomain(), mon.getStandalone(), mon.getTeamId()), src, "dns",
                mon.getDomain(), Set.of(EscalationService.TYPE_DNS_FAILURE, EscalationService.TYPE_DNS_CHANGED,
                        EscalationService.TYPE_DNS_SLOW, EscalationService.TYPE_DNS_UNEXPECTED,
                        EscalationService.TYPE_DNS_INCONSISTENT),
                from, to, days, effStatus, page, size, format, "dns-history-" + id, List.of(
                new CsvColumn<>("checked_at", DnsRecord::getCheckedAt),
                new CsvColumn<>("record_type", DnsRecord::getRecordType),
                new CsvColumn<>("value", DnsRecord::getValue),
                new CsvColumn<>("changed", DnsRecord::getChanged),
                new CsvColumn<>("rotated", DnsRecord::getRotated),
                new CsvColumn<>("ttl", DnsRecord::getTtl),
                new CsvColumn<>("response_ms", DnsRecord::getResponseMs)), response);
    }

    @PostMapping("/dns/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerDns(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return findLiveDns(id).map(m -> {
            // Kapı, sekiz kardeş türle AYNI: izlemenin takımı üzerinde yetki. Burada eskiden
            // requireAdmin vardı ve DNS bu konuda dokuz türün TEK istisnasıydı; hiçbir yerde
            // gerekçesi yazılı değildi. "Şimdi kontrol et" salt-okunur bir işlemdir (DNS sorgusu
            // atıp sonucu kaydeder) ve aynı kullanıcı aynı domainin Port izlemesini zaten
            // tetikleyebiliyordu. Zararı da ölçülmüştü: takım yöneticisi toplu kontrole bastığında
            // her satır 403 dönüyor ve GlobalExceptionHandler her biri için ACCESS_DENIED denetim
            // kaydı yazıyordu — 40 monitörlük sayfada tek tıklama 40 sahte güvenlik olayı.
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()));
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId())))
                return forbidden("Bu izleme üzerinde yetkiniz yok");
            Map<String, Object> r = dnsChecker.check(m.getDomain(), m.getRecordType());
            String now = ISO.format(Instant.now());

            @SuppressWarnings("unchecked")
            List<String> values = (List<String>) r.getOrDefault("values", List.of());
            String valueStr = String.join("\n", values);

            // Degisiklik tespiti SADECE basarili sorguda ve son BASARILI kayda karsi yapilir.
            //
            // ONCEDEN: son kayit (findTopByMonitorId...) alINIyordu -- basarisiz kayitlar DAHIL.
            // Cozumleme bir kez basarisiz olunca o satirin degeri "" olarak yaziliyor; bir sonraki
            // BASARILI elle kontrol bos kumeyle karsilastirilinca kumeler AYRIK oluyor ve satir
            // "DEGISTI!" damgasini yiyordu -- oysa IP hic degismemisti, arada sadece bir cozumleme
            // hatasi vardi. Tersi de olurdu: dolu -> bos(hata) gecisi de sahte CHANGED uretirdi,
            // yani her gecici DNS hatasi IKI sahte degisiklik doguruyordu.
            //
            // SchedulerService bu duzeltmeyi zaten tasiyordu (bkz. ayni gerekce oradaki yorumda);
            // elle tetikleme yolu ikizi olmasina ragmen guncellenmemisti. Iki yol artik birebir.
            boolean dnsOk = Boolean.TRUE.equals(r.get("success"));
            DnsRecord prev = dnsOk
                    ? dnsRecordRepo.findTopByMonitorIdAndValueNotOrderByCheckedAtDesc(m.getId(), "").orElse(null)
                    : null;
            // Taban başka alan adının / kayıt tipinin kaydıysa kıyas yok (2026-11-19, zamanlanmış turla aynı kural)
            if (prev != null && !SchedulerService.sameDnsTarget(prev, m)) prev = null;
            String prevValue = prev != null ? prev.getValue() : null;
            DnsCheckerService.ChangeKind kind = dnsOk
                    ? DnsCheckerService.detectChange(prevValue, valueStr, dnsChecker.cdnRotationEnabled())
                    : DnsCheckerService.ChangeKind.NONE;

            DnsRecord record = new DnsRecord();
            record.setMonitorId(m.getId());
            record.setRecordType(m.getRecordType());
            record.setCheckedDomain(m.getDomain());
            record.setValue(valueStr);
            // ELLE kayıt DEĞİŞİKLİK OLAYI SAYILMAZ (2026-09-29, D-9): değişiklik olayı (ve DNS_CHANGED alarmı) zamanlanmış
            // turun işidir — elle kayıt changed/rotated işaretleseydi aynı değişiklik geçmişte, "Sadece Değişenler"
            // süzgecinde, histogramda ve haftalık sayımda İKİ kez görünürdü. Görülen fark previous_value'da kalır.
            if (kind != DnsCheckerService.ChangeKind.NONE)
                log.info("Elle DNS kontrolü değişiklik gördü (olay zamanlanmış turda kaydedilir): {} {} — '{}' → '{}'",
                        m.getRecordType(), m.getDomain(), prevValue, valueStr);
            record.setChanged(false);
            record.setRotated(false);
            record.setPreviousValue(prevValue);
            record.setCheckedAt(now);
            record.setTtl(r.get("ttl") instanceof Number n ? n.longValue() : null);
            record.setResponseMs(r.get("response_ms") instanceof Number rn ? rn.longValue() : null);
            // ELLE kayıt (2026-09-29): geçmişte görünür, ama zamanlanmış değişiklik tespitinin TABANI olmaz — aksi hâlde
            // bu kontrolün gördüğü yeni değer sweep'in DNS_CHANGED algısını kalıcı olarak yutardı.
            record.setManual(true);
            // Hata teşhisi (2026-10-05): başarısız sorgunun hata metni + nedeni — zamanlanmış turla AYNI yardımcı.
            if (!dnsOk) DnsCheckerService.applyFailure(record, r);
            DnsRecord savedRecord = dnsRecordRepo.save(record);
            activityLog.recordCheck(ActivityLogService.DNS, m.getId(), m.getName(), m.getDomain() + " " + m.getRecordType(),
                    m.getTeamId(), true, actor(session), r, ActivityLogService.refs(savedRecord != null ? savedRecord : record));
            auditService.recordAction("MONITOR_TRIGGER", session, "DNS_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // ...ve ARDINDAN elle değerlendirme ASENKRON başlar (manual=true). 2026-09-29 ürün kararı: elle kontrol
            // ALARM AÇMAZ, eskalasyon / yeniden uyarı / fırtına tetiklemez — yalnız sağlıklı sonuç açık alarmı kapanış
            // kuralından geçirir. Toplu "Şimdi Kontrol Et" eskiden bu yolla teyit zinciri + alarm + kuruluş geneli fırtına
            // üretiyordu. Yeni alarm sonraki zamanlanmış turun normal teyit kurallarıyla açılır.
            schedulerService.evaluateDnsNow(m, r);   // AYNI sonuç — ikinci çözümleme YOK
            Map<String, Object> out = enrichDns(m, record, certificateService.domainTeamNameMap(), teamNameMap(), openDnsAlarm(m.getDomain()));
            // Yanıt bu kontrolün GÖRDÜĞÜNÜ söyler (koşum tablosunun "Değişti" sütunu); kalıcı satır olay sayılmaz (D-9).
            out.put("changed", kind == DnsCheckerService.ChangeKind.CHANGED);
            out.put("rotated", kind == DnsCheckerService.ChangeKind.ROTATED);
            return ok(out);
        }).orElse(notFound("DNS monitor not found"));
    }

    /** Domain için tüm temel kayıt tipleri + SOA + authoritative NS — detail modal'da kullanılır. */
    @GetMapping("/dns/{id}/details")
    public ResponseEntity<Map<String, Object>> dnsDetails(@PathVariable Long id, HttpSession session) {
        // IDOR: bu uc oturum parametresi bile tasimadan findById donuyordu — id artirarak baska
        // takimin DNS yapilandirmasi + her cagride CANLI DNS sorgusu + resolver yapilandirmasi
        // okunabiliyordu. Kardes uclar (/history, /response-series, /check) hep korumaliydi.
        permissionService.require(session, "monitoring.read", "view");
        return findLiveDns(id).map(m -> {
            var deny = denyIfNotViewable(session, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()));   // IDOR (H3)
            if (deny != null) return deny;
            Map<String, Object> data = new LinkedHashMap<>(dnsChecker.enrichedQuery(m.getDomain()));
            data.put("monitor", enrichDns(m, dnsRecordRepo.findTopByMonitorIdOrderByCheckedAtDesc(m.getId()).orElse(null), certificateService.domainTeamNameMap(), teamNameMap(), openDnsAlarm(m.getDomain())));
            data.put("slow_threshold_ms", m.getSlowThresholdMs() != null ? m.getSlowThresholdMs()
                    : appSettings.getInt("site.monitor.dns.slow-threshold-ms", 1500));   // per-monitor ?? global — grafik eşik çizgisi
            // Çözümleyici şeffaflığı: sorguların hangi DNS sunucularına gittiği (OS zinciri, sıralı) +
            // propagation modunda ayrıca sorgulanan public resolver listesi. Per-yanıt atıf mümkün değil
            // (ExtendedResolver) — yapılandırma raporlanır.
            Map<String, Object> resolverCfg = new LinkedHashMap<>(dnsChecker.resolverConfigInfo());
            resolverCfg.put("propagation_enabled", Boolean.TRUE.equals(m.getPropagationCheck()));
            resolverCfg.put("propagation_resolvers", java.util.Arrays.stream(
                            appSettings.getString("site.monitor.dns.resolvers", "8.8.8.8,1.1.1.1,9.9.9.9").split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList());
            data.put("resolver_config", resolverCfg);
            return ResponseEntity.ok(Map.of("success", true, "data", data));
        }).orElse(notFound("DNS monitor not found"));
    }

    private Map<String, Object> enrichDns(DnsMonitor m, DnsRecord latest,
                                          Map<String, String> teamMap, Map<Long, String> teamById,
                                          AlertEvent openAlarm) {
        return enrichDns(m, latest, teamMap, teamById, openAlarm, effectiveTeam(m.getDomain(), m.getStandalone(), m.getTeamId()));
    }

    /** {@code effTeam}: satırın ETKİN takımı ({@link #effectiveTeam} / liste yolunda {@link #effectiveTeamFrom}). */
    private Map<String, Object> enrichDns(DnsMonitor m, DnsRecord latest,
                                          Map<String, String> teamMap, Map<Long, String> teamById,
                                          AlertEvent openAlarm, Long effTeam) {
        Map<String, Object> item = new LinkedHashMap<>();
        boolean standalone = Boolean.TRUE.equals(m.getStandalone());
        item.put("id",              m.getId());
        item.put("name",            m.getName());
        item.put("domain",          m.getDomain());
        item.put("standalone",      standalone);
        // team_id ile team_name AYNI kaynaktan gelir (effectiveTeam): türev satırda ikisi de
        // envanterin takımı. Eskiden ad tazeydi ama kimlik bayattı; frontend isOwnTeam
        // karşılaştırması bu yüzden transferden sonra yanlış sonuç veriyordu.
        item.put("team_id",         effTeam);
        item.put("notification_group_id",         m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("expected_value",  m.getExpectedValue());
        item.put("propagation_check", Boolean.TRUE.equals(m.getPropagationCheck()));
        item.put("dns_change_alert_enabled", !Boolean.FALSE.equals(m.getDnsChangeAlertEnabled()));   // etkin değer (null=açık)
        item.put("group_name",      m.getGroupName());
        item.put("tags",            m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        // Standalone monitör takımını teamId'den çöz (envantere bağlı değil); envanter-türevi domain→envanter eşlemesinden.
        item.put("team_name",       standalone && m.getTeamId() != null
                ? teamById.get(m.getTeamId()) : teamMap.get(m.getDomain()));
        item.put("record_type",     m.getRecordType());
        item.put("active",          m.getActive());
        item.put("notify_email",   m.getNotifyEmail());
        item.put("notify_webhook", m.getNotifyWebhook());
        item.put("confirm_attempts",          m.getConfirmAttempts());
        item.put("confirm_interval_seconds",  m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("interval_seconds",m.getIntervalSeconds());
        item.put("created_at",      m.getCreatedAt());
        item.put("updated_at",      m.getUpdatedAt());
        item.put("slow_threshold_ms",  m.getSlowThresholdMs());     // null = global eşik
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            item.put("value",        latest.getValue());
            // Değişim kartta "önceki → şimdiki" gösterilsin (2026-09-27): kayıtta vardı ama listeye hiç konmuyordu.
            item.put("previous_value", latest.getPreviousValue());
            item.put("changed",      latest.getChanged());
            item.put("rotated",      Boolean.TRUE.equals(latest.getRotated()));
            String rotationCdn = latest.getRotationCdn();   // 2026-11-18: rotasyon bir CDN'in aralığındaysa sağlayıcı adı
            if (rotationCdn != null) item.put("rotation_cdn", rotationCdn);
            item.put("checked_at",   latest.getCheckedAt());
            item.put("ttl",          latest.getTtl());
            item.put("response_ms",  latest.getResponseMs());
        } else {
            item.put("value",        null);
            item.put("previous_value", null);
            item.put("changed",      false);
            item.put("rotated",      false);
            item.put("checked_at",   null);
            item.put("ttl",          null);
            item.put("response_ms",  null);
        }
        return item;
    }

    // ── Keyword Monitors (serbest-form) ───────────────────────────────────────

    @GetMapping("/keyword")
    public ResponseEntity<Map<String, Object>> listKeyword(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, KeywordResult> latest = keywordResultRepo.findLatestPerMonitor().stream()
                .filter(r -> r.getMonitorId() != null)
                .collect(Collectors.toMap(KeywordResult::getMonitorId, r -> r, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        boolean admin = SessionScope.isGlobalAdmin(session);
        // IDOR (H2): yalnız görüntülenebilir takımların monitörleri (global admin → hepsi).
        List<KeywordMonitor> all = keywordMonitorRepo.findAllByOrderByNameAsc();
        List<KeywordMonitor> monitors = all.stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Map<String, AlertEvent> alarms = openAlarmsByDomain(
                monitors.stream().map(KeywordMonitor::getUrl).collect(Collectors.toSet()),
                EscalationService.TYPE_KEYWORD);
        // Aynı URL'yi izleyen diğer izlemeler (kw sözleşmesi karar 4 / B6): tek okumadan, görünür / gizli sayı.
        Map<String, List<KeywordMonitor>> byUrl = keywordUrlGroups(all);
        // kw-be2 §10.1: içerik değişimi açık izlemelerin temelleri TEK okumada (satır başına sorgu YOK)
        Map<Long, com.sitemonitor.model.KeywordChangeBaseline> baselineMap = keywordBaselinesFor(monitors);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichKeyword(m, latest.get(m.getId()), teams, alarms.get(m.getUrl()), admin,
                        sameUrlCounts(session, m, byUrl), baselineMap)).toList();
        List<Map<String, Object>> rows = withCheckFlag(session, result);
        // can_diagnose (2026-10-04, keyword uçtan uca tanılama): can_check + diagnostics.run/execute — tanılama ucunun
        // (KeywordDiagnosticsController) kapısıyla AYNI kural, HTTP listesiyle aynı desen. EK alan.
        boolean diagPerm = permissionService.allows(session, "diagnostics.run", "execute");
        for (Map<String, Object> row : rows) row.put("can_diagnose", diagPerm && Boolean.TRUE.equals(row.get("can_check")));
        return ok(rows);
    }

    @PostMapping("/keyword")
    public ResponseEntity<Map<String, Object>> createKeyword(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        KwRulesPatch rulesPatch = normalizeKeywordRulesBody(body);   // kw-be2 §6.6: kural listesi + eski alan aynası (gövdeye)
        if (blank(body.get("url")) || blank(body.get("keyword"))) return badRequest("url ve keyword zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.KeywordMonitor());
        guardSharedKeywordFields(session, teamId, body, new com.sitemonitor.model.KeywordMonitor());   // posta konusu (kw §8.3)
        guardSharedKeywordLevel(session, teamId, rulesPatch, new com.sitemonitor.model.KeywordMonitor());   // kritik eşik (O-2)
        // Mükerrer koruması (diğer türlerle aynı desen): aynılık anahtarı url + keyword + takım —
        // aynı URL'i FARKLI kelimeyle izlemek meşrudur, engellenmez.
        // Şemasız URL kontrol edilemez (host çıkarılamaz) → mükerrer kontrolünden ÖNCE normalize et,
        // aksi halde "x.com" ile mevcut "https://x.com" eşleşmez ve kayıttan sonra ikisi aynı URL olur.
        String kwUrl = MonitorUrls.normalize(body.get("url").toString());
        if (!MonitorUrls.isCheckable(kwUrl)) return badRequest(INVALID_URL_MSG);
        String kwWord = body.get("keyword").toString().trim();
        if (keywordMonitorRepo.existsDuplicate(kwUrl, kwWord, teamId, null))
            return badRequest("Bu URL ve anahtar kelime bu takımda zaten izleniyor; mükerrer keyword monitörü oluşturulamaz.");
        String now = ISO.format(Instant.now());
        KeywordMonitor m = new KeywordMonitor();
        m.setName((String) body.get("name"));
        m.setUrl(kwUrl);
        m.setKeyword((String) body.get("keyword"));
        // Başlıklar ŞİFRELİ saklanır ve yazma GLOBAL ADMIN'e kapalıdır (kardeşi
        // applyPageSpeedFields:3617 ile aynı desen). Admin olmayanın gönderdiği alan sessizce YOK
        // SAYILIR — hata değil: takım kullanıcısı formu kaydettiğinde admin'in koyduğu başlıklar
        // silinmesin. Serbest başlık iç servislere yetki/SSRF yüzeyi açar.
        if (body.get("customHeaders") != null && SessionScope.isGlobalAdmin(session))
            keywordHeaderSecrets.store(m, (String) body.get("customHeaders"));
        if (body.containsKey("useProxy")) m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeMode(body.get("useProxy")));
        applyKeywordCondition(m, body);
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setTeamId(teamId);
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        applyKeywordTimeout(m, body);   // kw §5.1 / B13: 1–60 sn, dışı 400 timeoutMs
        if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyKeywordFeatureFields(m, body);
        applyKeywordRequestFields(m, body);   // kw §5 / §4.3 / §8.3: kapsam, istek, durum / son URL kuralı, posta konusu
        applyKeywordRulesPatch(m, rulesPatch);    // kw-be2 §6: kurallar + birleşim
        applyKeywordContentFields(m, body);       // kw-be2 §7: boyut + içerik değişimi
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        KeywordMonitor saved = keywordMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "KEYWORD_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.KEYWORD, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, keywordSnapshot(saved), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.KEYWORD, saved.getId(), saved.getName(),
                saved.getUrl(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichKeyword(saved, null, teamNameMap(), null, SessionScope.isGlobalAdmin(session),
                sameUrlCounts(session, saved, keywordUrlGroups(keywordMonitorRepo.findAll()))));
    }

    @PutMapping("/keyword/{id}")
    public ResponseEntity<Map<String, Object>> updateKeyword(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        KwRulesPatch rulesPatch = normalizeKeywordRulesBody(body);   // kw-be2 §6.6: kural listesi + eski alan aynası (gövdeye)
        java.util.Map<String, Object> _before = keywordMonitorRepo.findById(id).map(MonitoringController::keywordSnapshot).orElse(null);
        return keywordMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            guardSharedKeywordFields(session, m.getTeamId(), body, m);        // ... ve posta konusu şablonunu (kw §8.3)
            guardSharedKeywordLevel(session, m.getTeamId(), rulesPatch, m);  // ... ve kuralların kritik eşiğini (O-2)
            guardKeywordLegacyOnly(body, rulesPatch, m);                      // D-5: kural listeli izlemede tek başına eski koşul
            String previousUrl = m.getUrl();
            Boolean prevActive = m.getActive();
            Boolean prevChangeDetect = m.getChangeDetect();
            String prevChangeMask = m.getChangeMask();
            String prevChangeSelector = m.getChangeSelector();
            String prevRequestFp = keywordRequestFingerprint(m);   // hata avı 2026-11-06 H4#3: istek değişince temel geçersiz
            // Edit ile mükerrere dönüşmeyi de engelle (ping PUT'undaki desen; excludeId = kendisi).
            String intendedUrl  = body.get("url")     != null ? MonitorUrls.normalize(body.get("url").toString()) : m.getUrl();
            String intendedWord = body.get("keyword") != null ? body.get("keyword").toString().trim() : m.getKeyword();
            Long intendedTeam   = body.containsKey("teamId")
                    ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
            if (body.get("url") != null && !MonitorUrls.isCheckable(intendedUrl)) return badRequest(INVALID_URL_MSG);
            guardKeywordOriginChange(session, m, body, intendedUrl);   // O-1: kayıtlı sırlar yeni sunucuya gitmez
            if (intendedUrl != null && intendedWord != null
                    && keywordMonitorRepo.existsDuplicate(intendedUrl, intendedWord, intendedTeam, id))
                return badRequest("Bu URL ve anahtar kelime bu takımda zaten izleniyor; mükerrer keyword monitörü oluşturulamaz.");
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("url")             != null) m.setUrl(intendedUrl);
            if (body.get("keyword")         != null) m.setKeyword((String) body.get("keyword"));
            if (body.containsKey("customHeaders") && SessionScope.isGlobalAdmin(session))
                keywordHeaderSecrets.store(m, (String) body.get("customHeaders"));
            if (body.containsKey("useProxy"))         m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeMode(body.get("useProxy")));
            if (body.get("operator") != null || body.get("matchCount") != null || body.get("condition") != null) applyKeywordCondition(m, body);
            if (body.containsKey("groupName"))       m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("teamId"))          m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            if (body.get("active")          != null) m.setActive((Boolean) body.get("active"));
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            applyKeywordTimeout(m, body);   // kw §5.1 / B13: 1–60 sn, dışı 400 timeoutMs
            if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            applyKeywordFeatureFields(m, body);
            applyKeywordRequestFields(m, body);   // kw §5 / §4.3 / §8.3
            applyKeywordRulesPatch(m, rulesPatch);    // kw-be2 §6
            applyKeywordContentFields(m, body);       // kw-be2 §7
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            KeywordMonitor saved = keywordMonitorRepo.save(m);
            // Duraklatma: bu izlemenin TÜM keyword alarm türleri sessizce kapanır (katalog kümesi — yeni türler kendiliğinden).
            // URL de değiştiyse kapanacak olaylar ESKİ anahtardadır. Hata avı 2026-11-06 H4#6: KAYITTAN SONRA — eskiden bütün
            // doğrulamalardan (zaman aşımı, istek alanları, kurallar, içerik ayarları) ÖNCE koşuyordu; 400 dönen bir güncelleme
            // alarmları kapatıyor ama izleme etkin kalıyordu (sonraki tur yeniden açıp bildirim gönderiyordu).
            closeAlertsOnPause(prevActive, body.get("active"), previousUrl, KEYWORD_ALERT_TYPES,
                    ownerCtx(saved.getId(), saved.getTeamId(), null));
            // B7 (kw sözleşmesi §12): alarm anahtarı URL — URL değişince ESKİ anahtarın açık alarmları (tüm keyword türleri)
            // sessizce kapanır; yalnız BU izlemenin olayı (ownerCtx). Eskiden öksüz temizliğine (5 dk) kalıyordu ve aynı URL'yi
            // başka izleme kullanıyorsa hiç kapanmıyordu. Duraklatıldıysa yukarıda zaten kapandı.
            if (previousUrl != null && !previousUrl.equals(saved.getUrl()) && Boolean.TRUE.equals(saved.getActive())) {
                escalationService.resolveOpenAlertsSilently(previousUrl, KEYWORD_ALERT_TYPES, KEYWORD_URL_CHANGED_BY,
                        ownerCtx(saved.getId(), saved.getTeamId(), null));
            }
            if (previousUrl != null && !previousUrl.equals(saved.getUrl()) && baselineConfigService != null)   // URL (taban çizgisi hedefi) değişti → yanıt-süresi örnekleri karışmasın
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.KEYWORD, saved.getId());
            // kw-be2 §7.2: değişim kapatıldı / maske / seçici değişti (ya da URL değişti) → eski temel geçersiz: silinir, açık
            // KEYWORD_CHANGED sessizce kapanır; sonraki zamanlanmış kontrol yeni temeli otomatik alır
            keywordChangeSettingsChanged(saved, prevChangeDetect, prevChangeMask, prevChangeSelector, prevRequestFp,
                    previousUrl != null && !previousUrl.equals(saved.getUrl()));
            Map<String, Object> after = keywordSnapshot(saved);
            auditService.recordAction("MONITOR_UPDATE", session, "KEYWORD_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, after));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.KEYWORD, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, after, changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.KEYWORD, saved.getUrl(), session);
            return ok(enrichKeyword(saved, keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getUrl(), EscalationService.TYPE_KEYWORD).orElse(null),
                    SessionScope.isGlobalAdmin(session),
                    sameUrlCounts(session, saved, keywordUrlGroups(keywordMonitorRepo.findAll()))));
        }).orElse(notFound("Keyword monitor not found"));
    }

    @DeleteMapping("/keyword/{id}")
    public ResponseEntity<Map<String, Object>> deleteKeyword(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = keywordMonitorRepo.findById(id).map(MonitoringController::keywordSnapshot).orElse(null);
        return keywordMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            // Silme kaynaklı kapanma: açık alarmları sessizce resolved'a geçir (çözüldü maili YOK). B7 (kw sözleşmesi §12): TÜM
            // keyword türleri (yavaşlık / SSL / alan adı da) — eskiden yalnız KEYWORD kapanıyor, yan alarmlar öksüz temizliğine
            // kalıyordu (aynı URL'yi başka izleme kullanıyorsa hiç kapanmıyordu).
            escalationService.resolveOpenAlertsSilently(m.getUrl(),
                    KEYWORD_ALERT_TYPES, "Sistem (izleme silindi)",
                    ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1: yalnız bu izlemenin olayı
            keywordMonitorRepo.delete(m);   // hard delete — "Sil" listeden kaldırır ("Aktif" toggle ayrı)
            deleteKeywordBaseline(m.getId());   // kw-be2 §3.3: içerik temeli de (öksüz kuralı yedek)
            if (baselineConfigService != null)
                baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.KEYWORD, id);   // yanıt-süresi taban çizgisi config + örnekler
            auditService.recordAction("MONITOR_DELETE", session, "KEYWORD_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.KEYWORD, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, keywordSnapshot(m), null, session);
            activityLog.recordLifecycle(ActivityLogService.KEYWORD, m.getId(), m.getName(),
                    m.getUrl(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Keyword monitor not found"));
    }

    @GetMapping("/keyword/{id}/history")
    public ResponseEntity<?> keywordHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        KeywordMonitor mon = keywordMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Keyword monitor not found");
        var src = new CheckHistoryService.Source<KeywordResult>() {
            public org.springframework.data.domain.Page<KeywordResult> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? keywordResultRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p)
                            : keywordResultRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return keywordResultRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return keywordResultRepo.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return keywordResultRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return keywordResultRepo.historyBounds(id); }
        };
        return runHistory(session, mon.getTeamId(), src, "keyword",
                mon.getUrl(), KEYWORD_ALERT_TYPES,
                from, to, days, status, page, size, format, "keyword-history-" + id, List.of(
                new CsvColumn<>("checked_at", KeywordResult::getCheckedAt),
                new CsvColumn<>("ok", KeywordResult::getOk),
                new CsvColumn<>("found", KeywordResult::getFound),
                new CsvColumn<>("occurrences", KeywordResult::getOccurrences),
                new CsvColumn<>("http_status", KeywordResult::getHttpStatus),
                new CsvColumn<>("response_ms", KeywordResult::getResponseMs),
                new CsvColumn<>("error", KeywordResult::getError),
                // Hata teşhisi (2026-10-04) — EK sütunlar sonda (mevcut sütun sırası değişmedi)
                new CsvColumn<>("failure_reason", KeywordResult::getFailureReason),
                new CsvColumn<>("failure_detail", KeywordResult::getFailureDetail),
                new CsvColumn<>("final_url", KeywordResult::getFinalUrl),
                new CsvColumn<>("redirect_count", KeywordResult::getRedirectCount),
                new CsvColumn<>("content_type", KeywordResult::getContentType),
                new CsvColumn<>("body_bytes", KeywordResult::getBodyBytes),
                new CsvColumn<>("body_truncated", KeywordResult::getBodyTruncated),
                new CsvColumn<KeywordResult>("hints", kr -> String.join(" ", kr.getHints())),
                // kw sözleşmesi §10.4 — sona eklenir (sıra korunur)
                new CsvColumn<>("decoded_charset", KeywordResult::getDecodedCharset),
                new CsvColumn<>("match_scope", KeywordResult::getMatchScope),
                // kw-be2 Aşama 2 (§10.4) — sona eklenir (sıra korunur); rule_results sıkı JSON
                new CsvColumn<>("breach_level", KeywordResult::getBreachLevel),
                new CsvColumn<>("content_changed", KeywordResult::getContentChanged),
                new CsvColumn<>("rule_results", KeywordResult::getRuleResultsJson),
                new CsvColumn<>("change_note", KeywordResult::getChangeNote)), response);   // kw son inceleme O-3 / D-7 (sona)
    }

    @PostMapping("/keyword/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerKeyword(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return keywordMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            // Beklentili kontrol (2026-10-04): zamanlanmış turla AYNI tanım (kw sözleşmesi §13) ve AYNI karar ({@code ok} kontrolde).
            Map<String, Object> r = keywordChecker.check(keywordSpecFor(m));
            boolean ok = com.sitemonitor.service.SchedulerService.keywordOk(m, r);
            KeywordResult res = com.sitemonitor.service.keyword.KeywordResultMapper.build(m, r, ok, ISO.format(Instant.now()));
            res.setManual(Boolean.TRUE);   // H paketi (2026-11-26, rapor B2): elle tetik erişilebilirliğe girmez
            KeywordResult savedRes = keywordResultRepo.save(res);
            Map<String, Object> activityResult = new LinkedHashMap<>(r);
            activityResult.put("ok", ok);   // zamanlanmış turla aynı: aktivite özeti için sağlıklı-mı bayrağı
            activityLog.recordCheck(ActivityLogService.KEYWORD, m.getId(), m.getName(), m.getUrl(), m.getTeamId(), true,
                    actor(session), activityResult, ActivityLogService.refs(savedRes != null ? savedRes : res));
            auditService.recordAction("MONITOR_TRIGGER", session, "KEYWORD_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // ...ve ARDINDAN elle değerlendirme ASENKRON başlar (manual=true). 2026-09-29 ürün kararı: elle kontrol
            // ALARM AÇMAZ, eskalasyon / yeniden uyarı / fırtına tetiklemez — yalnız sağlıklı sonuç açık alarmı kapanış
            // kuralından geçirir. Toplu "Şimdi Kontrol Et" eskiden bu yolla teyit zinciri + alarm + kuruluş geneli fırtına
            // üretiyordu. Yeni alarm sonraki zamanlanmış turun normal teyit kurallarıyla açılır.
            schedulerService.evaluateKeywordNow(m, r);   // AYNI sonuç — ikinci kontrol/kayıt YOK
            return ok(enrichKeyword(m, res, teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_KEYWORD).orElse(null),
                    SessionScope.isGlobalAdmin(session),
                    sameUrlCounts(session, m, keywordUrlGroups(keywordMonitorRepo.findAll()))));
        }).orElse(notFound("Keyword monitor not found"));
    }

    /**
     * Canlı koşul testi — kaydetmeden, formdaki değerlerle (url/keyword/operator/matchCount)
     * URL'yi çekip koşulun sağlanıp sağlanmadığını döndürür. "Test" butonu kullanır.
     */
    @PostMapping("/keyword/test")
    public ResponseEntity<Map<String, Object>> testKeyword(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        KwRulesPatch rulesPatch = normalizeKeywordRulesBody(body);   // kw-be2 §10.2: kurallar kayıtla AYNI doğrulamadan
        String url = body.get("url") != null ? MonitorUrls.normalize(body.get("url").toString()) : "";
        String keyword = body.get("keyword") != null ? body.get("keyword").toString() : "";
        if (url.isEmpty() || keyword.isEmpty()) return badRequest("url ve keyword zorunlu");
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        String op = body.get("operator") != null ? body.get("operator").toString() : "GTE";
        if (!KW_OPERATORS.contains(op)) op = "GTE";
        int threshold = body.get("matchCount") instanceof Number mn ? mn.intValue() : 1;
        // Test ucu tavanlı (N3); kw §5.1: izleme zaman aşımı 1–60 sn — fazlası çalışmada zaten 60 sn'ye kırpılır.
        int timeoutMs = com.sitemonitor.service.keyword.KeywordRequestRules.effectiveTimeoutMs(clampTimeoutMs(body.get("timeoutMs"), 10000));
        // Özel başlık YALNIZ global admin (kardeşleriyle aynı kural: keyword create/update, HTTP test, PageSpeed) —
        // aksi hâlde "Test" ucu, kaydetmede reddedilen keyfi başlıkla (Host, Authorization …) istek attırırdı.
        boolean admin = SessionScope.isGlobalAdmin(session);
        String customHeaders = admin && body.get("customHeaders") != null ? body.get("customHeaders").toString() : null;
        boolean caseSensitive = Boolean.TRUE.equals(body.get("caseSensitive"));
        // kw §10.2: istek / kapsam / kural alanları kayıtla AYNI doğrulamadan geçer (geçersizse 400 + alan) — test, kaydedilemeyecek
        // bir istekle koşmaz. Değerler geçici bir izleme nesnesinde toplanır; kayıt YAPILMAZ.
        KeywordMonitor probe = new KeywordMonitor();
        probe.setUrl(url);
        probe.setKeyword(keyword);
        probe.setCaseSensitive(caseSensitive);
        probe.setMatchOperator(op);
        probe.setMatchCount(threshold);
        probe.setTimeoutMs(timeoutMs);
        String customErr = com.sitemonitor.service.http.HttpRequestRules.validateHeaders(customHeaders);
        if (customErr != null) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("customHeaders", customErr);
        applyKeywordRequestFieldsTo(probe, body);
        applyKeywordRulesPatch(probe, rulesPatch);   // kw-be2 §10.2: kurallar + boyut (değişim HARİÇ)
        applyKeywordSizeFields(probe, body);
        if (body.containsKey("alertLevel")) probe.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));
        String basicAuthPass = body.get("basicAuthPass") instanceof String bp && !bp.isEmpty() ? bp : null;
        // Kayıtlı sırrı kullanma (kw §10.2 — useSaved ⊆ [basicAuthPass, customHeaders]): istek o sırrı taşımıyorsa ve çağıran
        // izlemeyi DÜZENLEYEBİLİYORSA (başlık için ayrıca global admin) kayıtlı değer kullanılır; düzenleyemiyorsa 403, izleme
        // görünmüyorsa 404. Sırrın kendisi yanıtta / denetimde ASLA yer almaz.
        List<String> usedSaved = new ArrayList<>();
        java.util.Set<String> wantSaved = new java.util.LinkedHashSet<>();
        if (body.get("useSaved") instanceof java.util.Collection<?> us) {
            for (Object o : us) if (o != null) wantSaved.add(o.toString());
        }
        wantSaved.retainAll(KEYWORD_TEST_SAVED_SECRETS);
        if (!wantSaved.isEmpty()) {
            Long monitorId = body.get("monitorId") instanceof Number n ? n.longValue() : null;
            KeywordMonitor saved = monitorId == null ? null : keywordMonitorRepo.findById(monitorId).orElse(null);
            if (saved == null || !SessionScope.canViewMonitoring(session, saved.getTeamId())) return notFound("Keyword monitor not found");
            if (!canOperateTeam(session, saved.getTeamId())) return forbidden(com.sitemonitor.util.Msg.t(
                    "Bu izlemenin kayıtlı sırlarıyla test yapma yetkiniz yok (izlemeyi düzenleyebilen kullanıcılar kullanabilir).",
                    "You can't test with this monitor's saved secrets (only users who can edit the monitor can)."));
            boolean savedHeaders = wantSaved.contains("customHeaders") && customHeaders == null;
            boolean savedPass = wantSaved.contains("basicAuthPass") && basicAuthPass == null;
            if (savedHeaders && !admin) return forbidden(com.sitemonitor.util.Msg.t(
                    "Kayıtlı özel başlıklarla yalnız global yöneticiler test yapabilir.",
                    "Only global administrators can test with the saved custom headers."));
            // Y-1 (kw son inceleme): kayıtlı sır YALNIZ izlemenin kendi kaynağına (şema + host + port) gider — test URL'si başka
            // sunucuya çevrilip kayıtlı parola / başlık oraya gönderilemesin (EDIT paylaşımı ya da takım düzenleyicisi).
            if ((savedHeaders || savedPass)
                    && !com.sitemonitor.service.keyword.KeywordRequestRules.sameOrigin(url, saved.getUrl())) {
                throw new DbQueryApiException(403, KEYWORD_SAVED_SECRET_ORIGIN, com.sitemonitor.util.Msg.t(
                        "Kayıtlı parola / başlıklar yalnız izlemenin kendi adresine gönderilir — başka adresi denemek için parolayı "
                                + "yeniden girin.",
                        "The saved password / headers are only sent to the monitor's own address — to try another address, enter "
                                + "the password again."));
            }
            if (savedHeaders) {
                customHeaders = keywordHeaderSecrets.effectiveHeaders(saved);
                if (customHeaders != null) usedSaved.add("customHeaders");
            }
            if (savedPass) {
                basicAuthPass = keywordHeaderSecrets.basicAuthPass(saved);
                if (basicAuthPass != null) {
                    usedSaved.add("basicAuthPass");
                    // Kayıtlı parola kayıtlı KULLANICI ADIYLA gider (gövdedeki kullanıcı adı yok sayılır — Y-1)
                    probe.setBasicAuthUser(saved.getBasicAuthUser());
                }
            }
        }
        // N1: oturum başına tek eşzamanlı test — istek iş parçacığı havuzu tek oturumca tüketilemesin.
        String slot = testSlot(session, "keyword");
        if (!TEST_IN_FLIGHT.add(slot)) return testBusy();
        Map<String, Object> r;
        com.sitemonitor.service.ProxyPolicyService.Decision kpd;
        try {
            // Başlıkların / gövdenin / parolanın İÇERİĞİ yazılmaz: sır taşıyabilirler. Hedef URL'in query'si de düşer.
            auditService.recordAction("MONITOR_TEST", session, "KEYWORD_MONITOR", "test",
                    AuditDetail.of("url", AuditDetail.safeTarget(url), "operator", op,
                            "match_count", threshold, "custom_headers", customHeaders != null,
                            "method", com.sitemonitor.service.keyword.KeywordRequestRules.method(probe.getMethod()),
                            "request_body", probe.getRequestBody() != null, "basic_auth", probe.getBasicAuthUser() != null,
                            "used_saved", usedSaved), null);
            kpd = proxyDecision(url, body.get("useProxy"));
            // Beklenti (operatör + eşik) verilir: koşul sağlanmazsa neden + "neden bulunamadı" ipuçları + maskeli alıntı da
            // gelir (2026-10-04, formdaki "Test" de kontrol geçmişindeki teşhisi göstersin). Ek istek atılmaz.
            r = keywordChecker.check(com.sitemonitor.service.keyword.KeywordCheckSpec
                    .forMonitor(probe, customHeaders, basicAuthPass, kpd.viaProxy()).build());
        } finally {
            TEST_IN_FLIGHT.remove(slot);
        }
        int count = r.get("count") instanceof Number cn ? cn.intValue() : 0;
        boolean met = com.sitemonitor.service.SchedulerService.keywordOk(probe, r);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("occurrences",   count);
        out.put("condition_met", met);
        out.put("ok",            met);   // kw §10.2: ok = condition_met (kontrolün tüm kararı: durum / son URL kuralı dâhil)
        out.put("http_status",   r.get("http_status"));
        out.put("response_ms",   r.get("response_ms"));
        out.put("snippet",       r.get("snippet"));
        out.put("error",         r.get("error"));
        out.put("via",           r.getOrDefault("via", kpd.via()));
        out.put("proxy_source",  kpd.source());
        out.put("phrase",        KeywordCheckerService.opPhrase(op, threshold));
        // Hata teşhisi (2026-10-04, ek alanlar — eski alanlar aynen): kontrol geçmişindeki satırla AYNI anahtarlar, form
        // "Test" sonucunu geçmişteki teşhis paneliyle çizer. Koşul sağlandıysa neden / ipucu / alıntı yoktur.
        for (String k : new String[] { "failure_reason", "failure_detail", "hints", "excerpt", "final_url", "redirect_count",
                "content_type", "body_bytes", "body_truncated", "charset" }) {
            if (r.get(k) != null) out.put(k, r.get(k));
        }
        // kw §10.2 — ek anahtarlar (eskiler AYNEN)
        out.put("decoded_charset", r.get("decoded_charset"));
        out.put("match_scope",     r.get("match_scope"));
        out.put("status_accepted", r.get("status_accepted"));
        out.put("final_url_ok",    r.get("final_url_ok"));
        out.put("used_saved",      usedSaved);
        // kw-be2 Aşama 2 (§10.2): kural sonuçları, ihlal seviyesi, boyut kuralı, kural özeti
        out.put("rule_results",    r.get("rule_results") != null ? r.get("rule_results") : List.of());
        out.put("level",           r.get("level"));
        out.put("size_ok",         r.get("size_ok"));
        out.put("rules_summary",   r.get("rules_summary"));
        if (met) { out.remove("failure_reason"); out.remove("failure_detail"); out.remove("hints"); out.remove("excerpt"); }
        return ok(out);
    }

    /**
     * Ad-hoc ping testi — kaydetmeden, formdaki host/parametrelerle bir kez ping atar; ping atılabildi mi (sent)
     * ve koşul (erişilebilirlik = up) sağlandı mı döndürür. "Test" butonu kullanır.
     */
    @PostMapping("/ping/test")
    public ResponseEntity<Map<String, Object>> testPing(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        String host = body.get("host") != null ? body.get("host").toString().trim() : "";
        if (host.isEmpty()) return badRequest("host zorunlu");
        requireValidPingHost(host);   // 2026-10-08: kayıtla aynı kural
        String ipVersion = body.get("ipVersion") != null ? body.get("ipVersion").toString() : "auto";
        int count     = body.get("packetCount") instanceof Number cn ? cn.intValue() : 4;
        int timeoutMs = clampTimeoutMs(body.get("timeoutMs"), 5000);   // N3: test ucu da tavanlı
        auditService.recordAction("MONITOR_TEST", session, "PING_MONITOR", "test",
                AuditDetail.of("host", host, "ip_version", ipVersion, "packet_count", count), null);
        Map<String, Object> r = pingChecker.check(host, ipVersion, Math.max(1, Math.min(count, 10)), timeoutMs);
        boolean na = Boolean.TRUE.equals(r.get("na"));
        boolean up = Boolean.TRUE.equals(r.get("up"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent",          !na);          // ping atılabildi mi (ICMP ortamı uygun mu)
        out.put("up",            up);
        out.put("condition_met", up);           // ping koşulu = host erişilebilir
        out.put("rtt_ms",        r.get("rtt_ms"));
        out.put("packet_loss",   r.get("packet_loss"));
        out.put("na",            na);
        out.put("error",         r.get("error"));
        return ok(out);
    }

    /**
     * Ad-hoc DNS testi — kaydetmeden, formdaki domain/recordType ile bir kez çözümler; değer/ttl/response_ms,
     * yavaş mı (eşik) ve beklenen-değere göre beklenmeyen değer var mı döndürür. "Test" butonu kullanır.
     * URL girilirse toHostname ile çıplak host ayıklanır (P0). KAYIT OLUŞTURMAZ.
     */
    @PostMapping("/dns/test")
    public ResponseEntity<Map<String, Object>> testDns(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (blank(body.get("domain"))) return badRequest("domain zorunlu");
        String domain = body.get("domain").toString().trim();
        String recordType = body.get("recordType") != null ? body.get("recordType").toString().trim().toUpperCase() : "A";
        if (!DNS_RECORD_TYPES.contains(recordType)) return badRequest("Geçersiz DNS kayıt tipi: " + recordType);
        Object evCheck = body.get("expectedValue");
        requireValidDnsExpected(evCheck == null ? null : evCheck.toString(), recordType);   // ağ aralığı satırları (2026-11-18)
        auditService.recordAction("MONITOR_TEST", session, "DNS_MONITOR", "test",
                AuditDetail.of("domain", domain, "record_type", recordType), null);
        Map<String, Object> r = dnsChecker.check(domain, recordType);
        @SuppressWarnings("unchecked")
        List<String> values = (List<String>) r.getOrDefault("values", List.of());
        boolean success = Boolean.TRUE.equals(r.get("success"));
        long responseMs = r.get("response_ms") instanceof Number rn ? rn.longValue() : 0L;
        Integer slowThr = clampSlow(body.get("slowThresholdMs"));
        int effSlow = slowThr != null ? slowThr : appSettings.getInt("site.monitor.dns.slow-threshold-ms", 1500);
        Object ev = body.get("expectedValue");
        List<String> unexpected = success
                ? DnsCheckerService.unexpectedValues(ev != null ? ev.toString() : null, values) : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success",     success);
        out.put("host",        DnsCheckerService.toHostname(domain));   // çözümlenen çıplak host (URL girildiyse ayıklanmış)
        out.put("values",      values);
        out.put("ttl",         r.get("ttl"));
        out.put("response_ms", responseMs);
        out.put("slow",        success && responseMs > effSlow);
        out.put("unexpected",  unexpected);
        out.put("error",       r.get("error"));
        return ok(out);
    }

    // ── Yanıt-süresi / RTT grafiği (detay modalı "Süre Grafiği" sekmesi) ─────
    private static final int SERIES_RAW_CAP = 50_000;   // heap koruması (tek-pod): 200k→50k; grafik p95 için yeterli
    private static final DateTimeFormatter LDT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    @GetMapping("/keyword/{id}/response-series")
    public ResponseEntity<Map<String, Object>> keywordResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        KeywordMonitor kmon = keywordMonitorRepo.findById(id).orElse(null);
        if (kmon == null) return notFound("Keyword monitor not found");
        var deny = denyIfNotViewable(session, kmon.getTeamId());   // IDOR (H3)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                keywordResultRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));
        putSeriesMarks(out, session, MonitorHistoryService.KEYWORD, kmon.getId(), kmon.getUrl(), KEYWORD_ALERT_TYPES,
                ownerCtx(kmon.getId(), kmon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    @GetMapping("/ping/{id}/response-series")
    public ResponseEntity<Map<String, Object>> pingResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        PingMonitor pmon = pingMonitorRepo.findById(id).orElse(null);
        if (pmon == null) return notFound("Ping monitor not found");
        var deny = denyIfNotViewable(session, pmon.getTeamId());   // IDOR (H3)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                pingCheckRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], true));
        putSeriesMarks(out, session, MonitorHistoryService.PING, pmon.getId(), pmon.getHost(),
                Set.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW),
                ownerCtx(pmon.getId(), pmon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    @GetMapping("/port/{id}/response-series")
    public ResponseEntity<Map<String, Object>> portResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        PortMonitor pomon = findLivePort(id).orElse(null);
        if (pomon == null) return notFound("Port monitor not found");
        // Yazma kardeşleri (PUT/check/DELETE) effectiveTeam kullanır: envanter-türevi satırın team_id'si
        // transferde tazelenmez → eski takım geçmişi okumaya devam ediyor, yeni takım 403 alıyordu.
        var deny = denyIfNotViewable(session, effectiveTeam(pomon.getHost(), pomon.getStandalone(), pomon.getTeamId()));   // IDOR (H3)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                portCheckRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));   // withLoss=false — port'ta paket kaybı yok
        putSeriesMarks(out, session, MonitorHistoryService.PORT, pomon.getId(), pomon.getHost(),
                Set.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_PORT_SLOW),
                ownerCtxDual(pomon.getId(), pomon.getStandalone(), pomon.getTeamId()), range[0], range[1], null);
        return ok(out);
    }

    @GetMapping("/dns/{id}/response-series")
    public ResponseEntity<Map<String, Object>> dnsResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        DnsMonitor dmon = findLiveDns(id).orElse(null);
        if (dmon == null) return notFound("DNS monitor not found");
        var deny = denyIfNotViewable(session, effectiveTeam(dmon.getDomain(), dmon.getStandalone(), dmon.getTeamId()));   // IDOR (H3)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                dnsRecordRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));   // withLoss=false — DNS'te paket kaybı yok
        putSeriesMarks(out, session, MonitorHistoryService.DNS, dmon.getId(), dmon.getDomain(), DNS_ALERT_TYPES,
                ownerCtxDual(dmon.getId(), dmon.getStandalone(), dmon.getTeamId()), range[0], range[1], null);
        return ok(out);
    }

    /** from/to verilmişse onları (to normalize), yoksa son `days` günü kullan. */
    private String[] resolveRange(String from, String to, int days) {
        String toIso   = (to != null && !to.isBlank())    ? normalizeTo(to) : ISO.format(Instant.now());
        String fromIso = (from != null && !from.isBlank()) ? from
                : ISO.format(Instant.now().minus(Math.max(1, Math.min(days, 365)), ChronoUnit.DAYS));
        return new String[]{ fromIso, toIso };
    }

    /** Retention clamp — {@code CheckHistoryService.resolve} içindeki kuralın aynısı: {@code from},
     *  saklama penceresinin gerisine inemez. Geçmiş sekmesi bunu zaten uyguluyor; seri ucu da uygulasın
     *  ki aynı özel aralıkta tablo dolu / grafik boş gibi bir tutarsızlık çıkmasın. */
    private static String clampToRetention(String from, int retentionDays) {
        String minFrom = ISO.format(Instant.now().minus(retentionDays, ChronoUnit.DAYS));
        return (from != null && from.compareTo(minFrom) < 0) ? minFrom : from;
    }

    /** Aralık genişliğine göre kova anahtarı uzunluğu: ≤48s → 10-dk(15), ≤31g → saat(13), üstü → gün(10). */
    private static int bucketKeyLen(String from, String to) {
        try {
            long hours = java.time.Duration.between(LocalDateTime.parse(from, LDT), LocalDateTime.parse(to, LDT)).toHours();
            // <= 6 saat: DAKİKA hassasiyeti — her kontrol kendi noktası olur. 10 dakikalık kovada
            // 10 dakikada bir koşan bir izlemenin ölçümleri ortalamaya karışıyor ve kullanıcı
            // "hangi anda ne oldu" sorusunu grafikten cevaplayamıyordu.
            if (hours <= 6) return 16;
            if (hours <= 48) return 15;
            if (hours <= 31 * 24) return 13;
            return 10;
        } catch (Exception e) { return 13; }
    }

    /** Kova anahtarını (kısaltılmış ISO) tam ISO timestamp'e açar (grafik x-ekseni). */
    private static String bucketIso(String key, int keyLen) {
        return switch (keyLen) {
            case 16 -> key + ":00";         // ...THH:mm → ...THH:mm:00
            case 15 -> key + "0:00";        // ...THH:m → ...THH:m0:00
            case 13 -> key + ":00:00";      // ...THH   → ...THH:00:00
            default -> key + "T00:00:00";   // yyyy-MM-dd → ...T00:00:00
        };
    }

    /** Ham [checkedAt, süre, durum(up/ok)[, paket kaybı]] satırlarını kovalar:
     *  her kovada avg/min/max/p95/count/down[+loss]. Null süreler istatistiğe katılmaz; down durumdan sayılır. */
    private Map<String, Object> buildResponseSeries(List<Object[]> rows, String from, String to, boolean withLoss) {
        return buildResponseSeries(rows, from, to, withLoss ? "loss" : null);
    }

    /** {@code auxKey}: 4. ham kolonun çıktı adı — ping'de "loss" (paket kaybı), sertifikada "days"
     *  (kalan gün). null ⇒ yardımcı seri yok. Boolean imza bunu "loss" ile çağırır (yedi çağıran aynı). */
    private Map<String, Object> buildResponseSeries(List<Object[]> rows, String from, String to, String auxKey) {
        boolean withLoss = auxKey != null;
        int keyLen = bucketKeyLen(from, to);
        Map<String, List<Long>> values = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Integer> downs = new HashMap<>();
        Map<String, long[]> loss = withLoss ? new HashMap<>() : null;
        for (Object[] r : rows) {
            String ts = (String) r[0];
            if (ts == null || ts.length() < keyLen) continue;
            String key = ts.substring(0, keyLen);
            counts.merge(key, 1, Integer::sum);
            if (r[1] instanceof Number v) values.computeIfAbsent(key, k -> new ArrayList<>()).add(v.longValue());
            if (!Boolean.TRUE.equals(r[2])) downs.merge(key, 1, Integer::sum);
            if (withLoss && r.length > 3 && r[3] instanceof Number pl) {
                long[] a = loss.computeIfAbsent(key, k -> new long[2]);
                a[0] += pl.longValue(); a[1]++;
            }
        }
        List<Map<String, Object>> series = new ArrayList<>();
        long downTotal = 0;
        for (String key : new TreeSet<>(counts.keySet())) {
            List<Long> vs = values.get(key);
            int down = downs.getOrDefault(key, 0);
            downTotal += down;
            Map<String, Object> pt = new LinkedHashMap<>();
            pt.put("ts",    bucketIso(key, keyLen));
            pt.put("count", counts.getOrDefault(key, 0));
            pt.put("down",  down);
            if (vs != null && !vs.isEmpty()) {
                List<Long> sorted = vs.stream().sorted().toList();
                pt.put("avg", Math.round(sorted.stream().mapToLong(Long::longValue).average().orElse(0)));
                pt.put("min", sorted.get(0));
                pt.put("max", sorted.get(sorted.size() - 1));
                pt.put("p95", sorted.get((int) Math.ceil(0.95 * sorted.size()) - 1));
            } else {
                pt.put("avg", null); pt.put("min", null); pt.put("max", null); pt.put("p95", null);
            }
            if (withLoss) {
                long[] a = loss.get(key);
                pt.put(auxKey, a != null && a[1] > 0 ? Math.round((double) a[0] / a[1]) : null);
            }
            series.add(pt);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("series",     series);
        out.put("bucket",     keyLen == 16 ? "minute" : keyLen == 15 ? "10m" : keyLen == 13 ? "hour" : "day");
        out.put("unit",       "ms");
        out.put("from",       from);
        out.put("to",         to);
        out.put("total",      rows.size());
        out.put("down_total", downTotal);
        out.put("capped",     rows.size() >= SERIES_RAW_CAP);
        return out;
    }

    /** {@code baselineMap}: liste ucunun önceden okuduğu temeller; {@code null} → tek satır yanıtı, gerekirse tek PK okuması. */
    private Map<String, Object> enrichKeyword(KeywordMonitor m, KeywordResult latest, Map<Long, String> teams,
                                              AlertEvent openAlarm, boolean admin, int[] sameUrl,
                                              Map<Long, com.sitemonitor.model.KeywordChangeBaseline> baselineMap) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",               m.getId());
        item.put("name",             m.getName());
        item.put("url",              m.getUrl());
        item.put("keyword",          m.getKeyword());
        putProxyFields(item, m.getUrl(), m.getUseProxy());
        item.put("condition",        m.getAlertCondition());
        item.put("operator",         m.getMatchOperator());
        item.put("match_count",      m.getMatchCount());
        item.put("group_name",       m.getGroupName());
        item.put("team_id",          m.getTeamId());
        item.put("notification_group_id",          m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",        m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",           m.getActive());
        item.put("interval_seconds", m.getIntervalSeconds());
        item.put("timeout_ms",       m.getTimeoutMs());
        item.put("confirm_attempts",         m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        // DÜZ DEĞER ASLA DÖNMEZ (kardeşi pagespeed :3689-3691 ile aynı): uç yalnız
        // monitoring.read + takım görünürlüğü istiyor ve alana Authorization/X-Api-Key yazılıyor.
        item.put("has_custom_headers",        keywordHeaderSecrets.hasHeaders(m));
        item.put("custom_header_names",       admin ? keywordHeaderSecrets.headerNames(m) : List.of());
        item.put("case_sensitive",            m.getCaseSensitive());
        // ── kw sözleşmesi §10.1 (2026-11-05) — eşleşme kapsamı, gelişmiş istek, kurallar, posta konusu (ETKİN değerler) ──
        item.put("match_scope",               com.sitemonitor.service.keyword.KeywordText.scope(m.getMatchScope()));
        item.put("normalize_ws",              Boolean.TRUE.equals(m.getNormalizeWs()));
        item.put("method",                    com.sitemonitor.service.keyword.KeywordRequestRules.method(m.getMethod()));
        item.put("request_body",              m.getRequestBody());
        item.put("request_content_type",      m.getRequestContentType());
        item.put("basic_auth_user",           m.getBasicAuthUser());
        item.put("has_basic_auth_pass",       keywordHeaderSecrets.hasBasicAuthPass(m));   // parola ASLA dönmez (write-only)
        item.put("user_agent_mode",           com.sitemonitor.service.keyword.KeywordRequestRules.userAgentMode(m.getUserAgentMode()));
        item.put("user_agent",                m.getUserAgent());
        item.put("expected_status",           m.getExpectedStatus());   // null = kapalı (durum kodu karara girmez)
        item.put("expected_final_url",        m.getExpectedFinalUrl());
        item.put("follow_redirects",          !Boolean.FALSE.equals(m.getFollowRedirects()));
        item.put("mail_subject_template",     m.getMailSubjectTemplate());
        item.put("same_url_count",            sameUrl == null ? 0 : sameUrl[0]);   // aynı URL, görebildiği diğer izlemeler
        item.put("same_url_hidden_count",     sameUrl == null ? 0 : sameUrl[1]);   // göremediği takımlardaki (yalnız sayı)
        item.put("tags",                      m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",              m.getNotifyEmail());
        item.put("notify_webhook",              m.getNotifyWebhook());
        item.put("slow_response_enabled",     m.getSlowResponseEnabled());
        item.put("slow_threshold_ms",         m.getSlowThresholdMs());
        item.put("check_ssl_errors",          m.getCheckSslErrors());
        item.put("ssl_expiry_reminders",      m.getSslExpiryReminders());
        item.put("domain_expiry_reminders",   m.getDomainExpiryReminders());
        item.put("ssl_reminder_days",         m.getSslReminderDays());
        item.put("domain_reminder_days",      m.getDomainReminderDays());
        // ── kw-be2 Aşama 2 (§10.1): ETKİN kurallar (eski izlemede kural #1'den türetilmiş tek kural, id r1), boyut, değişim ──
        item.put("rules",             com.sitemonitor.service.keyword.rules.KeywordRules.toApi(
                com.sitemonitor.service.keyword.rules.KeywordRules.effective(m.getRulesJson(), m.getKeyword(), m.getMatchOperator(),
                        m.getMatchCount(), m.getCaseSensitive())));
        item.put("rules_custom",      m.getRulesJson() != null && !m.getRulesJson().isBlank());
        item.put("rule_logic",        com.sitemonitor.service.keyword.rules.KeywordRules.effectiveLogic(m.getRuleLogic()));
        item.put("min_bytes",         m.getMinBytes());
        item.put("max_bytes",         m.getMaxBytes());
        item.put("change_detect",     Boolean.TRUE.equals(m.getChangeDetect()));
        item.put("change_mask",       com.sitemonitor.service.keyword.content.ContentMasker.toList(m.getChangeMask()));
        item.put("change_selector",   m.getChangeSelector());
        item.put("change_baseline",   changeBaselineOf(m, baselineMap));   // anahtar HEP var (null = temel bekleniyor / kapalı)
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            item.put("status",      latest.getError() != null ? "error" : (Boolean.TRUE.equals(latest.getOk()) ? "up" : "down"));
            item.put("found",       latest.getFound());
            item.put("occurrences", latest.getOccurrences());
            item.put("ok",          latest.getOk());
            item.put("http_status", latest.getHttpStatus());
            item.put("response_ms", latest.getResponseMs());
            item.put("snippet",     latest.getSnippet());
            item.put("error",       latest.getError());
            item.put("checked_at",  latest.getCheckedAt());
            // Hata teşhisi (2026-10-04) — EK alanlar: kart "Sayfa okunamadı" yerine kısa nedeni gösterir. Eski satırda null.
            item.put("failure_reason", latest.getFailureReason());
            item.put("failure_detail", latest.getFailureDetail());
            item.put("hints",          latest.getHints());
            item.put("body_truncated", latest.getBodyTruncated());
            item.put("decoded_charset", latest.getDecodedCharset());   // kw §10.1
            item.put("final_url",       latest.getFinalUrl());
            item.put("rule_results",    latest.getRuleResults());     // kw-be2 §10.1 (eski izlemede boş liste)
            item.put("breach_level",    latest.getBreachLevel());
            item.put("body_bytes",      latest.getBodyBytes());
            item.put("content_changed", latest.getContentChanged());
            item.put("change_note", latest.getChangeNote());   // kw son inceleme O-3 / D-7: değişim bu kontrolde neden ölçülmedi
        } else {
            item.put("status", "unknown");
            item.put("found", null); item.put("occurrences", null); item.put("ok", null); item.put("http_status", null);
            item.put("response_ms", null); item.put("snippet", null); item.put("error", null); item.put("checked_at", null);
            item.put("failure_reason", null); item.put("failure_detail", null); item.put("hints", List.of()); item.put("body_truncated", null);
            item.put("decoded_charset", null); item.put("final_url", null);
            item.put("rule_results", List.of()); item.put("breach_level", null); item.put("body_bytes", null);
            item.put("content_changed", null);
            item.put("change_note", null);
        }
        return item;
    }

    private Map<String, Object> enrichKeyword(KeywordMonitor m, KeywordResult latest, Map<Long, String> teams,
                                              AlertEvent openAlarm, boolean admin, int[] sameUrl) {
        return enrichKeyword(m, latest, teams, openAlarm, admin, sameUrl, null);
    }

    /** Liste ucu için temeller (yalnız değişimi açık izlemeler; okunamazsa boş — satır "temel bekleniyor" der). */
    private Map<Long, com.sitemonitor.model.KeywordChangeBaseline> keywordBaselinesFor(List<KeywordMonitor> monitors) {
        if (keywordBaselines == null || monitors == null) return Map.of();
        List<Long> ids = monitors.stream().filter(k -> Boolean.TRUE.equals(k.getChangeDetect()))
                .map(KeywordMonitor::getId).filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) return Map.of();
        try {
            return keywordBaselines.byMonitorIds(ids);
        } catch (RuntimeException e) {
            log.warn("İçerik temelleri okunamadı: {}", e.getMessage());
            return Map.of();
        }
    }

    /** Satırın {@code change_baseline}'ı: değişim açık ve temel GÜNCEL ayarla alınmışsa {taken_at, taken_by_name, source, bytes}. */
    private Map<String, Object> changeBaselineOf(KeywordMonitor m, Map<Long, com.sitemonitor.model.KeywordChangeBaseline> preloaded) {
        if (!Boolean.TRUE.equals(m.getChangeDetect()) || m.getId() == null || keywordBaselines == null) return null;
        com.sitemonitor.model.KeywordChangeBaseline b;
        try {
            b = preloaded != null ? preloaded.get(m.getId()) : keywordBaselines.findSummary(m.getId()).orElse(null);   // metinsiz (perf 2026-11-17)
        } catch (RuntimeException e) {
            return null;
        }
        if (b == null) return null;
        String spec = keywordChangeSpecHash(m);   // istek tanımı dahil (hata avı 2026-11-06 H4#3)
        if (!spec.equals(b.getSpecHash())) return null;
        return com.sitemonitor.service.keyword.content.KeywordChangeBaselineService.toApi(b, false);
    }

    // ── kw sözleşmesi (2026-11-05) — anahtar kelime izlemesi: istek alanları, paylaşım kilidi, geçmiş, aynı URL ──────────

    /** Anahtar kelime izlemesinin TÜM alarm türleri — katalogdan (yeni tür, ör. içerik değişimi, kendiliğinden girer). */
    private static final Set<String> KEYWORD_ALERT_TYPES = com.sitemonitor.service.MonitorTypeCatalog.ALERT_TYPES.get("keyword");

    /** URL değişince eski anahtarın alarmını kapatan "çözen" damgası (B7). */
    private static final String KEYWORD_URL_CHANGED_BY = "Sistem (URL değişti)";

    /** Test ucunda kayıtlı değeri kullanılabilecek sırlar (kw §10.2 {@code useSaved}). */
    private static final Set<String> KEYWORD_TEST_SAVED_SECRETS = Set.of("basicAuthPass", "customHeaders");

    /** Paylaşımla (yalnız erişim izniyle) düzenleyenin DEĞİŞTİREMEDİĞİ keyword alanları (kw §8.3 / §10.7). */
    private static final Set<String> KEYWORD_SHARED_LOCKED = Set.of("mailSubjectTemplate");

    /** Paylaşım kilidinin hata kodu (kw son inceleme O-2) — posta konusu ve kuralların kritik eşiği (alarm seviyesi). */
    static final String KEYWORD_SHARED_LOCKED_CODE = "KEYWORD_SHARED_LOCKED";
    /** Kayıtlı sırrın başka kaynağa gönderilmesi reddi (kw son inceleme Y-1). */
    static final String KEYWORD_SAVED_SECRET_ORIGIN = "KEYWORD_SAVED_SECRET_ORIGIN";

    /**
     * Kural listesine bağlı (aynalı) eski koşul alanları — geri yüklemede kural listesiyle BİRLİKTE yazılır ya da birlikte atlanır
     * (kw son inceleme D-5 / O-2: kayıplı ya da kilitli kural listesi atlanıp eski alanlar yazılırsa ayna bozulurdu).
     */
    private static final Set<String> KEYWORD_RULE_RESTORE_FIELDS = Set.of("rulesJson", "ruleLogic", "keyword", "matchOperator",
            "matchCount", "alertCondition", "caseSensitive");

    /** Eski koşul gövde anahtarları (D-5: kural listeli izlemede tek başına gönderilemez). */
    private static final List<String> KEYWORD_LEGACY_CONDITION_KEYS = List.of("keyword", "operator", "matchCount", "condition",
            "caseSensitive");

    /** Kuralların kritik eşik eşlemesi: kural kimliği → kritik eşik (yalnız kritik eşiği olan kurallar). */
    static Map<String, com.sitemonitor.service.keyword.rules.KeywordRule.Threshold> keywordCriticalMap(String rulesJson) {
        Map<String, com.sitemonitor.service.keyword.rules.KeywordRule.Threshold> out = new java.util.TreeMap<>();
        if (rulesJson == null || rulesJson.isBlank()) return out;
        for (com.sitemonitor.service.keyword.rules.KeywordRule r : com.sitemonitor.service.keyword.rules.KeywordRules.readStored(rulesJson)) {
            if (r != null && r.critical() != null) out.put(r.id(), r.critical());
        }
        return out;
    }

    /**
     * Paylaşımla yazan alarm SEVİYESİNİ değiştiremez (kw son inceleme O-2): kural kimliği → kritik eşik eşlemesi kayıtlıyla
     * aynıysa sessizce geçer (kurallar, mantık, desenler paylaşımla düzenlenebilir kalır); ekleme / silme / değer farkı → 403
     * {@code KEYWORD_SHARED_LOCKED} alan {@code rules}. Kendi kapsamıyla yazanda hiçbir şey denetlenmez. Yeni kayıt (paylaşım
     * takımına) kayıtlı = kritiksiz kabul edilir.
     */
    static void guardSharedKeywordLevel(HttpSession session, Long teamId, KwRulesPatch patch, KeywordMonitor stored) {
        if (patch == null || stored == null || !patch.rulesPresent() || SessionScope.canOperateTeamOwn(session, teamId)) return;
        if (keywordCriticalMap(patch.rulesJson()).equals(keywordCriticalMap(stored.getRulesJson()))) return;
        String msg = com.sitemonitor.util.Msg.t(
                "Takım erişim paylaşımıyla kuralların kritik eşiği (alarm seviyesi) değiştirilemez; bunu izlemenin takımı değiştirebilir. "
                        + "Kuralları, mantığı ve desenleri değiştirebilirsiniz.",
                "A rule's critical threshold (the alert level) can't be changed through team access sharing; the monitor's team "
                        + "can change it. You can still change the rules, the logic and the patterns.");
        throw new DbQueryApiException(403, KEYWORD_SHARED_LOCKED_CODE, msg, Map.of("rules", msg), null);
    }

    /**
     * D-5 (kw son inceleme): kural listesi kullanan izlemede ({@code rules_json} dolu) gövde {@code rules} taşımadan yalnız eski
     * koşul alanlarını (kelime, işleç, adet, koşul, harf duyarlılığı) gönderirse: kayıtlı aynayla AYNI değer sessizce düşer (tam
     * yük gönderen eski form), FARKLI değer 400 {@code VALIDATION_FAILED} alan {@code rules} — değerlendirme kural listesinden
     * yapıldığı için düzenleme sessizce etkisiz kalırdı (ve mükerrer denetimi bayat aynaya bakardı).
     */
    static void guardKeywordLegacyOnly(Map<String, Object> body, KwRulesPatch patch, KeywordMonitor stored) {
        if (body == null || stored == null || patch == null || patch.rulesPresent()) return;
        if (stored.getRulesJson() == null || stored.getRulesJson().isBlank()) return;
        for (String key : KEYWORD_LEGACY_CONDITION_KEYS) {
            if (!body.containsKey(key)) continue;
            if (!sameLegacyValue(key, body.get(key), stored)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("rules", com.sitemonitor.util.Msg.t(
                        "Bu izleme kural listesi kullanıyor — koşulu kural düzenleyicisinden değiştirin (kelime / işleç / adet tek "
                                + "başına değiştirilemez).",
                        "This monitor uses a rule list — change the condition in the rule editor (the keyword / operator / count "
                                + "can't be changed on their own)."));
            }
            body.remove(key);
        }
    }

    private static boolean sameLegacyValue(String key, Object sent, KeywordMonitor m) {
        return switch (key) {
            case "keyword" -> sent != null && m.getKeyword() != null && sent.toString().trim().equals(m.getKeyword().trim());
            case "operator" -> {
                String s = sent == null ? "GTE" : sent.toString().trim().toUpperCase(Locale.ROOT);
                String st = m.getMatchOperator() == null ? "GTE" : m.getMatchOperator();
                yield s.equals(st);
            }
            case "matchCount" -> {
                int st = m.getMatchCount() == null ? 1 : m.getMatchCount();
                yield sent instanceof Number n ? n.intValue() == st : sent == null;
            }
            case "condition" -> sent == null || m.getAlertCondition() == null
                    || sent.toString().trim().equalsIgnoreCase(m.getAlertCondition());
            case "caseSensitive" -> !(sent instanceof Boolean b) || b == Boolean.TRUE.equals(m.getCaseSensitive());
            default -> true;
        };
    }

    /**
     * O-1 (kw son inceleme): güncelleme izlemenin KAYNAĞINI (şema + host + port) değiştiriyorsa kayıtlı sırlar yeni sunucuya
     * gitmez — dbquery emsali: kayıtlı Basic auth parolası varsa ve gövdede yeni parola yoksa (ya da parola / kullanıcı
     * temizlenmiyorsa) 400 {@code basicAuthPass}; yöneticinin tanımladığı özel başlıklar varsa ve yazan global yönetici değilse
     * 400 {@code url} (global yöneticide başlıklar kalır).
     */
    void guardKeywordOriginChange(HttpSession session, KeywordMonitor m, Map<String, Object> body, String intendedUrl) {
        if (body.get("url") == null || m.getUrl() == null
                || com.sitemonitor.service.keyword.KeywordRequestRules.sameOrigin(m.getUrl(), intendedUrl)) return;
        boolean newPass = body.get("basicAuthPass") instanceof String bp && !bp.isEmpty();
        boolean clearing = Boolean.TRUE.equals(body.get("clearBasicAuthPass"))
                || (body.containsKey("basicAuthUser") && kwStr(body.get("basicAuthUser")) == null);
        if (!newPass && !clearing && keywordHeaderSecrets.hasBasicAuthPass(m)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("basicAuthPass", com.sitemonitor.util.Msg.t(
                    "Adres başka bir sunucuya değişti — kayıtlı parola yeni adrese gönderilmez, parolayı yeniden girin.",
                    "The address moved to another server — the saved password is not sent to the new address; enter the password again."));
        }
        if (!SessionScope.isGlobalAdmin(session) && keywordHeaderSecrets.hasHeaders(m)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("url", keywordHeadersMoveMessage());
        }
    }

    static String keywordHeadersMoveMessage() {
        return com.sitemonitor.util.Msg.t(
                "Bu izlemede bir yöneticinin tanımladığı özel başlıklar var; adresi başka sunucuya taşımak için genel yönetici gerekir.",
                "This monitor has custom headers set by an administrator; moving the address to another server needs a global administrator.");
    }

    /**
     * Keyword'e özgü geçmiş / denetim alanları (B2, kw sözleşmesi §12) — MON_FIELDS'e EKLENİR. Eskiden harf duyarlılığı, yavaşlık
     * eşiği, SSL / alan adı hatırlatmaları ve başlık değişikliği hiçbir yerde iz bırakmıyor, geri de yüklenemiyordu. Sırlar
     * değer olarak yazılmaz: {@code basicAuthPassEnc} AuditDiff'te maskelenir; {@code customHeadersEnc} anlık görüntüde
     * {@code customHeadersSecret} adına taşınır ({@link #keywordSnapshot}) ve maskelenir — değişiklik ŞİFRELİ metin farkından
     * algılanır. be2'nin alan adları ŞİMDİDEN listede: getter yoksa değer null (gürültü yok), Aşama 2'de kendiliğinden dolar.
     */
    private static final String[] KEYWORD_EXTRA_FIELDS = {
            "caseSensitive", "slowResponseEnabled", "slowThresholdMs", "checkSslErrors", "sslExpiryReminders",
            "domainExpiryReminders", "sslReminderDays", "domainReminderDays", "customHeadersEnc",
            "matchScope", "normalizeWs", "requestBody", "requestContentType", "basicAuthUser", "basicAuthPassEnc",
            "userAgentMode", "userAgent", "expectedFinalUrl", "mailSubjectTemplate",
            "rulesJson", "ruleLogic", "minBytes", "maxBytes", "changeDetect", "changeMask", "changeSelector" };
    private static final String[] KEYWORD_FIELDS = java.util.stream.Stream.concat(
            java.util.Arrays.stream(MON_FIELDS), java.util.Arrays.stream(KEYWORD_EXTRA_FIELDS)).toArray(String[]::new);
    /**
     * Geri yüklemede yazılabilen keyword alanları: sırlar HARİÇ (şifreli değer geçmişten geri yazılmaz; anlık görüntüde zaten
     * maskeli — listede olsalar her geri yüklemede "atlandı" gürültüsü çıkardı). Kayıplı (512 karakterde kırpılmış) değer
     * {@code MonitorHistoryService.applySnapshot}'ta atlanır ve yanıtta {@code skipped_masked} olarak söylenir.
     */
    private static final String[] KEYWORD_RESTORE_FIELDS = java.util.Arrays.stream(KEYWORD_FIELDS)
            .filter(f -> !"customHeadersEnc".equals(f) && !"basicAuthPassEnc".equals(f)).toArray(String[]::new);

    /** Keyword izlemesinin geçmiş / denetim anlık görüntüsü — şifreli başlık metni maskelenen anahtara taşınır (HTTP deseni). */
    static Map<String, Object> keywordSnapshot(KeywordMonitor m) {
        Map<String, Object> s = AuditDiff.snapshot(m, KEYWORD_FIELDS);
        if (s.containsKey("customHeadersEnc")) s.put("customHeadersSecret", s.remove("customHeadersEnc"));
        return s;
    }

    /**
     * Paylaşımla düzenleyen (takımı kendi kapsamında değil) keyword'e özgü kilitli alanları değiştiremez (kw §8.3): gönderilen
     * değer kayıtlıyla aynıysa gövdeden düşer, farklıysa 403. Kendi kapsamıyla düzenleyende hiçbir şey değişmez.
     * ({@link #guardSharedNotificationFields} ortak kümeye DOKUNULMAZ — bu küme keyword'e özel.)
     */
    static void guardSharedKeywordFields(HttpSession session, Long teamId, Map<String, Object> body, KeywordMonitor stored) {
        if (body == null || stored == null || SessionScope.canOperateTeamOwn(session, teamId)) return;
        if (body.containsKey("mailSubjectTemplate")) {
            Object sent = body.get("mailSubjectTemplate");
            String s1 = sent == null || sent.toString().isBlank() ? null : sent.toString().trim();
            String s2 = stored.getMailSubjectTemplate() == null || stored.getMailSubjectTemplate().isBlank()
                    ? null : stored.getMailSubjectTemplate().trim();
            if (!java.util.Objects.equals(s1, s2)) {
                String msg = com.sitemonitor.util.Msg.t(
                        "Takım erişim paylaşımıyla alarm postasının konu şablonu değiştirilemez; bunu izlemenin takımı değiştirebilir.",
                        "The alert mail subject template can't be changed through team access sharing; the monitor's team can change it.");
                throw new DbQueryApiException(403, KEYWORD_SHARED_LOCKED_CODE, msg, Map.of("mailSubjectTemplate", msg), null);
            }
            body.remove("mailSubjectTemplate");
        }
    }

    /** Zaman aşımı (kw §5.1 / B13): 1–60 sn, dışı 400 {@code timeoutMs}. Saklı eski (&gt; 60 sn) değer çalışmada 60 sn'ye kırpılır. */
    private static void applyKeywordTimeout(KeywordMonitor m, Map<String, Object> body) {
        if (!(body.get("timeoutMs") instanceof Number tmo)) return;
        long v = tmo.longValue();
        // Kayıtlı değerle aynı gelen değer yeniden doğrulanmaz (eski kayıt — ör. 120 sn — düzenlenebilir kalır; çalışmada
        // zaten 60 sn'ye kırpılır, KeywordRequestRules.effectiveTimeoutMs).
        if (m.getTimeoutMs() != null && m.getTimeoutMs().longValue() == v) return;
        String err = com.sitemonitor.service.keyword.KeywordRequestRules.validateTimeoutMs(v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v);
        if (err != null) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("timeoutMs", err);
        m.setTimeoutMs((int) v);
    }

    /** Kayıt: istek / kapsam / kural / posta konusu alanları (doğrula + uygula) + Basic auth parolası (write-only). */
    private void applyKeywordRequestFields(KeywordMonitor m, Map<String, Object> body) {
        applyKeywordRequestFieldsTo(m, body);
        // Basic auth parolası — HTTP'nin write-only deseni: boş gelirse dokunma, dolu → şifrele, clearBasicAuthPass → sil,
        // kullanıcı adı temizlenince parola da düşer (tek başına anlamsız).
        if (Boolean.TRUE.equals(body.get("clearBasicAuthPass"))) keywordHeaderSecrets.clearBasicAuthPass(m);
        if (body.get("basicAuthPass") instanceof String bp && !bp.isEmpty()) keywordHeaderSecrets.storeBasicAuthPass(m, bp);
        if (m.getBasicAuthUser() == null) keywordHeaderSecrets.clearBasicAuthPass(m);
    }

    /**
     * Sırsız istek / kapsam / kural / posta konusu alanlarını doğrular ve uygular (kayıt ve test ucu ORTAK — kw §10.1 / §10.2).
     * Yalnız gövdede GELEN anahtar yazılır; boş dize → NULL. "Bugünkü" değerler NULL saklanır (RAW kapsam, GET, varsayılan UA,
     * yönlendirme takibi açık, normalleştirme kapalı) — NULL = bugünkü davranış, eski pod ve geçmiş farkı gürültüsüz.
     * Geçersiz değer → 400 {@code VALIDATION_FAILED} + alan (istek anahtarı).
     */
    private static void applyKeywordRequestFieldsTo(KeywordMonitor m, Map<String, Object> body) {
        if (body.containsKey("matchScope")) {
            String v = kwStr(body.get("matchScope"));
            fieldCheck("matchScope", com.sitemonitor.service.keyword.KeywordRequestRules.validateMatchScope(v));
            m.setMatchScope(com.sitemonitor.service.keyword.KeywordText.SCOPE_VISIBLE.equalsIgnoreCase(v == null ? "" : v.trim())
                    ? com.sitemonitor.service.keyword.KeywordText.SCOPE_VISIBLE : null);
        }
        if (body.containsKey("normalizeWs")) m.setNormalizeWs(Boolean.TRUE.equals(body.get("normalizeWs")) ? Boolean.TRUE : null);
        if (body.containsKey("method")) {
            String v = kwStr(body.get("method"));
            fieldCheck("method", com.sitemonitor.service.keyword.KeywordRequestRules.validateMethod(v));
            m.setMethod("POST".equalsIgnoreCase(v == null ? "" : v.trim()) ? "POST" : null);
        }
        if (body.containsKey("requestBody")) {
            Object raw = body.get("requestBody");
            String v = raw == null || raw.toString().isEmpty() ? null : raw.toString();
            fieldCheck("requestBody", com.sitemonitor.service.http.HttpRequestRules.validateBody(v));
            m.setRequestBody(v);
        }
        if (body.containsKey("requestContentType")) {
            String v = kwStr(body.get("requestContentType"));
            fieldCheck("requestContentType", com.sitemonitor.service.http.HttpRequestRules.validateContentType(v));
            m.setRequestContentType(v == null ? null : v.trim());
        }
        if (body.containsKey("basicAuthUser")) {
            String v = kwStr(body.get("basicAuthUser"));
            fieldCheck("basicAuthUser", com.sitemonitor.service.http.HttpRequestRules.validateBasicAuthUser(v));
            m.setBasicAuthUser(v == null ? null : v.trim());
        }
        if (body.get("basicAuthPass") instanceof String bp) {
            fieldCheck("basicAuthPass", com.sitemonitor.service.http.HttpRequestRules.validateBasicAuthPass(bp));
        }
        if (body.containsKey("userAgentMode")) {
            String v = kwStr(body.get("userAgentMode"));
            fieldCheck("userAgentMode", com.sitemonitor.service.keyword.KeywordRequestRules.validateUserAgentMode(v));
            String mode = com.sitemonitor.service.keyword.KeywordRequestRules.userAgentMode(v);
            m.setUserAgentMode(com.sitemonitor.service.keyword.KeywordRequestRules.UA_DEFAULT.equals(mode) ? null : mode);
        }
        if (body.containsKey("userAgent")) {
            String v = kwStr(body.get("userAgent"));
            fieldCheck("userAgent", com.sitemonitor.service.keyword.KeywordRequestRules.validateUserAgent(v));
            m.setUserAgent(v == null ? null : v.trim());
        }
        if (com.sitemonitor.service.keyword.KeywordRequestRules.UA_CUSTOM.equals(m.getUserAgentMode())
                && (m.getUserAgent() == null || m.getUserAgent().isBlank())) {
            fieldCheck("userAgent", com.sitemonitor.util.Msg.t("Özel User-Agent kipinde User-Agent değeri boş olamaz.",
                    "The User-Agent value can't be empty in custom User-Agent mode."));
        }
        if (body.containsKey("expectedStatus")) {
            String v = kwStr(body.get("expectedStatus"));
            fieldCheck("expectedStatus", com.sitemonitor.service.keyword.KeywordRequestRules.validateExpectedStatus(v));
            m.setExpectedStatus(com.sitemonitor.service.keyword.KeywordRequestRules.canonicalExpectedStatus(v));
        }
        if (body.containsKey("expectedFinalUrl")) {
            String v = kwStr(body.get("expectedFinalUrl"));
            fieldCheck("expectedFinalUrl", com.sitemonitor.service.keyword.KeywordRequestRules.validateExpectedFinalUrl(v));
            m.setExpectedFinalUrl(v == null ? null : v.trim());
        }
        if (body.containsKey("followRedirects")) m.setFollowRedirects(Boolean.FALSE.equals(body.get("followRedirects")) ? Boolean.FALSE : null);
        if (body.containsKey("mailSubjectTemplate")) {
            String v = kwStr(body.get("mailSubjectTemplate"));
            fieldCheck("mailSubjectTemplate", com.sitemonitor.service.keyword.KeywordRequestRules.validateMailSubjectTemplate(v));
            m.setMailSubjectTemplate(v == null ? null : v.trim());
        }
    }

    /** Boş / yalnız boşluk → null; değilse metin (kırpılmamış — çağıran kırpar). */
    private static String kwStr(Object o) {
        if (o == null) return null;
        String s = o.toString();
        return s.isBlank() ? null : s;
    }

    /** Doğrulama iletisi varsa 400 VALIDATION_FAILED + alan. */
    private static void fieldCheck(String field, String error) {
        if (error != null) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(field, error);
    }

    /** Kayıtlı izlemenin kontrol tanımı (tetik / "Şimdi kontrol et") — zamanlanmış turla AYNI kurucu. İçerik değişimi açıksa
     *  temel yüklenir (karşılaştırma — elle kontrol temel ALMAZ, §7.2). */
    private com.sitemonitor.service.keyword.KeywordCheckSpec keywordSpecFor(KeywordMonitor m) {
        var b = com.sitemonitor.service.keyword.KeywordCheckSpec.forMonitor(m, keywordHeaderSecrets.effectiveHeaders(m),
                keywordHeaderSecrets.basicAuthPass(m), viaProxy(m.getUrl(), m.getUseProxy()));
        if (Boolean.TRUE.equals(m.getChangeDetect()) && keywordBaselines != null && m.getId() != null) {
            try {
                b.baseline(keywordBaselines.view(m.getId()));
            } catch (Exception e) {
                log.debug("Keyword içerik temeli okunamadı: {}", e.getMessage());
            }
        }
        return b.build();
    }

    // ── kw-be2 Aşama 2 (2026-11-05): kurallar, boyut, içerik değişimi ─────────────────────────────────────────────────

    /** İçerik değişimi temeli — alan enjeksiyonu (dilim testlerinde yoksa: temel silme / gösterme atlanır). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.keyword.content.KeywordChangeBaselineService keywordBaselines;

    /** Değişim ayarı değişince açık KEYWORD_CHANGED'i kapatan "çözen" damgası (§7.2). */
    static final String KEYWORD_CHANGE_SETTINGS_BY = "Sistem (değişim ayarı değişti)";

    /** Gövdedeki kural listesinin doğrulanmış hâli: {@code rules} / {@code ruleLogic} anahtarı geldi mi + saklanacak değer. */
    record KwRulesPatch(boolean rulesPresent, String rulesJson, boolean logicPresent, String logic) {}

    /**
     * §6.6: {@code rules} gövdede ve dolu → doğrulanır (400 {@code rules[i].x}), kural #1 eski alanlara AYNALANIR (gövdeye
     * {@code keyword} / {@code operator} / {@code matchCount} / {@code caseSensitive}) — mükerrer kontrolü, alarm metni, eski pod ve
     * eski istemci tutarlı; basit tek kural (metin, sayfa, kritik yok, etiket yok) → {@code rules_json} NULL. {@code rules} null /
     * {@code []} → {@code rules_json} temizlenir, eski alanlar gövdeden.
     */
    static KwRulesPatch normalizeKeywordRulesBody(Map<String, Object> body) {
        boolean rulesPresent = body.containsKey("rules");
        String json = null;
        if (rulesPresent) {
            List<com.sitemonitor.service.keyword.rules.KeywordRule> rules = com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(body.get("rules"));
            if (rules != null && !rules.isEmpty()) {
                var mirror = com.sitemonitor.service.keyword.rules.KeywordRules.legacyMirror(rules);
                body.put("keyword", mirror.keyword());
                body.put("operator", mirror.operator());
                body.put("matchCount", mirror.matchCount());
                body.put("caseSensitive", mirror.caseSensitive());
                body.remove("condition");
                json = com.sitemonitor.service.keyword.rules.KeywordRules.isSimple(rules) ? null : com.sitemonitor.service.keyword.rules.KeywordRules.toJson(rules);
            }
        }
        boolean logicPresent = body.containsKey("ruleLogic");
        String logic = logicPresent ? com.sitemonitor.service.keyword.rules.KeywordRules.parseLogic(body.get("ruleLogic")) : null;
        return new KwRulesPatch(rulesPresent, json, logicPresent, logic);
    }

    /** Kural listesi + birleşim — "VE" varsayılanı NULL saklanır (NULL = AND, eski pod uyumu). */
    static void applyKeywordRulesPatch(KeywordMonitor m, KwRulesPatch p) {
        if (p == null) return;
        if (p.rulesPresent()) m.setRulesJson(p.rulesJson());
        if (p.logicPresent()) m.setRuleLogic(com.sitemonitor.service.keyword.rules.KeywordRules.LOGIC_OR.equals(p.logic()) ? com.sitemonitor.service.keyword.rules.KeywordRules.LOGIC_OR : null);
    }

    /** Boyut sınırları (§7.1): 1 – 2 000 000, min ≤ max — yalnız gelen anahtar değişir, öteki kayıttaki değerle denetlenir. */
    static void applyKeywordSizeFields(KeywordMonitor m, Map<String, Object> body) {
        if (!body.containsKey("minBytes") && !body.containsKey("maxBytes")) return;
        Object min = body.containsKey("minBytes") ? body.get("minBytes") : m.getMinBytes();
        Object max = body.containsKey("maxBytes") ? body.get("maxBytes") : m.getMaxBytes();
        var l = com.sitemonitor.service.keyword.content.KeywordSizeCheck.validate(min, max);
        m.setMinBytes(l.minBytes());
        m.setMaxBytes(l.maxBytes());
    }

    /** Boyut + içerik değişimi alanları (§7) — değişim kapalı NULL saklanır; maske kanonik CSV; seçici kayıtta doğrulanır. */
    static void applyKeywordContentFields(KeywordMonitor m, Map<String, Object> body) {
        applyKeywordSizeFields(m, body);
        if (body.containsKey("changeDetect")) m.setChangeDetect(Boolean.TRUE.equals(body.get("changeDetect")) ? Boolean.TRUE : null);
        if (body.containsKey("changeMask")) m.setChangeMask(com.sitemonitor.service.keyword.content.KeywordChangeSettings.mask(body.get("changeMask")));
        if (body.containsKey("changeSelector")) {
            Object raw = body.get("changeSelector");
            String stored = m.getChangeSelector();
            // kayıttakiyle aynı gelen seçici yeniden doğrulanmaz (kural sıkılaşsa da eski kayıt düzenlenebilir kalır)
            if (raw == null || stored == null || !stored.equals(raw.toString().trim())) {
                m.setChangeSelector(com.sitemonitor.service.keyword.content.KeywordChangeSettings.selector(raw));
            }
        }
    }

    /** Kayıtlı izlemenin içerik temeli özeti ({@code spec_hash}) — özel başlıklar çözülerek; kontrolün hesapladığıyla aynı değer. */
    private String keywordChangeSpecHash(KeywordMonitor m) {
        return com.sitemonitor.service.keyword.content.KeywordChangeDetector.specHashFor(m, keywordHeaders(m));
    }

    /** Kayıtlı izlemenin istek parmak izi (içerik temeli ve tanım özeti — hata avı 2026-11-06 H4#3). */
    private String keywordRequestFingerprint(KeywordMonitor m) {
        return com.sitemonitor.service.keyword.KeywordRequestRules.requestFingerprint(m, keywordHeaders(m));
    }

    /** Çözülmüş özel başlıklar (yalnız parmak izi için; asla dönmez / yazılmaz); çözülemezse null. */
    private String keywordHeaders(KeywordMonitor m) {
        if (keywordHeaderSecrets == null || m == null) return null;
        try {
            return keywordHeaderSecrets.effectiveHeaders(m);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Değişim ayarı değişti (kapatıldı / açıldı / maske / seçici / İSTEK tanımı — hata avı 2026-11-06 H4#3) ya da URL değişti →
     * temel silinir + bu izlemenin açık KEYWORD_CHANGED'i sessizce kapanır (§7.2; URL değişiminde eski anahtarınki B7 ile zaten
     * kapandı). {@code prevRequest}: değişiklikten ÖNCEKİ istek parmak izi ({@link #keywordRequestFingerprint}). Hata kaydı bozmaz.
     */
    void keywordChangeSettingsChanged(KeywordMonitor saved, Boolean prevDetect, String prevMask, String prevSelector,
                                      String prevRequest, boolean urlChanged) {
        boolean changed = com.sitemonitor.service.keyword.content.KeywordChangeSettings.settingsChanged(prevDetect, prevMask,
                prevSelector, prevRequest, saved.getChangeDetect(), saved.getChangeMask(), saved.getChangeSelector(),
                keywordRequestFingerprint(saved));
        if (!changed && !(urlChanged && Boolean.TRUE.equals(prevDetect))) return;
        deleteKeywordBaseline(saved.getId());
        try {
            escalationService.resolveOpenAlertsSilently(saved.getUrl(), Set.of(EscalationService.TYPE_KEYWORD_CHANGED),
                    KEYWORD_CHANGE_SETTINGS_BY, ownerCtx(saved.getId(), saved.getTeamId(), null));
        } catch (RuntimeException e) {
            log.warn("İçerik değişimi alarmı kapatılamadı (izleme {}): {}", saved.getId(), e.getMessage());
        }
    }

    private void deleteKeywordBaseline(Long monitorId) {
        if (keywordBaselines == null || monitorId == null) return;
        try {
            keywordBaselines.delete(monitorId);
        } catch (RuntimeException e) {
            log.warn("İçerik temeli silinemedi (izleme {}): {}", monitorId, e.getMessage());
        }
    }

    /**
     * Aynı URL karşılaştırma anahtarı (kw karar 4): {@code MonitorUrls.normalize}; YALNIZ şema + host küçük harfe çevrilir — yol /
     * sorgu / parça harfe DUYARLI (kw son inceleme D-6: {@code /Urun} ile {@code /urun} farklı sayfalar olabilir, ikisine yanlış
     * "aynı URL" uyarısı çıkmasın). Geçersiz → null.
     */
    static String keywordUrlKey(String url) {
        if (url == null || url.isBlank() || url.length() > 2000) return null;
        String n = MonitorUrls.normalize(url);
        if (!MonitorUrls.isCheckable(n)) return null;
        n = n.trim();
        int sch = n.indexOf("://");
        if (sch < 0) return n;
        int end = n.length();
        for (int i = sch + 3; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        return n.substring(0, end).toLowerCase(Locale.ROOT) + n.substring(end);
    }

    /** İzlemeleri aynı-URL anahtarına göre gruplar (tek okuma; liste ucu ve tek satır yanıtları ortak). */
    private static Map<String, List<KeywordMonitor>> keywordUrlGroups(List<KeywordMonitor> all) {
        Map<String, List<KeywordMonitor>> out = new java.util.HashMap<>();
        if (all == null) return out;
        for (KeywordMonitor k : all) {
            String key = keywordUrlKey(k.getUrl());
            if (key != null) out.computeIfAbsent(key, x -> new ArrayList<>()).add(k);
        }
        return out;
    }

    /** {görebildiği diğer izleme sayısı, göremediği takımlardaki sayı} — yalnız sayı, ad / takım SIZDIRILMAZ. */
    private static int[] sameUrlCounts(HttpSession session, KeywordMonitor m, Map<String, List<KeywordMonitor>> byUrl) {
        String key = keywordUrlKey(m.getUrl());
        List<KeywordMonitor> group = key == null ? null : byUrl.get(key);
        int visible = 0, hidden = 0;
        if (group != null) {
            for (KeywordMonitor o : group) {
                if (java.util.Objects.equals(o.getId(), m.getId())) continue;
                if (SessionScope.canViewMonitoring(session, o.getTeamId())) visible++; else hidden++;
            }
        }
        return new int[] { visible, hidden };
    }

    /**
     * Aynı URL'yi izleyen diğer anahtar kelime izlemeleri (kw karar 4 / §10.3) — form uyarısı. Görünür izlemeler (≤ 20, ada göre)
     * ad + takım + kelime ile; göremediği takımlardakiler YALNIZ SAYI ({@code hidden_count}). URL geçersiz → boş liste.
     */
    @GetMapping("/keyword/same-url")
    public ResponseEntity<Map<String, Object>> keywordSameUrl(@RequestParam(required = false) String url,
                                                              @RequestParam(required = false) Long excludeId,
                                                              HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<String, Object> out = new LinkedHashMap<>();
        String key = keywordUrlKey(url);
        out.put("url", key == null ? url : MonitorUrls.normalize(url).trim());
        List<Map<String, Object>> visible = new ArrayList<>();
        int hidden = 0;
        if (key != null) {
            Map<Long, String> teams = null;
            // 2026-11-17 perf: dar satır [id, name, teamId, keyword, active, url] — tam varlıklar (başlıklar, gövde, kurallar) okunmaz
            for (Object[] k : keywordMonitorRepo.findSameUrlRows()) {
                if (k == null || k.length < 6) continue;
                Long id = k[0] instanceof Number n ? n.longValue() : null;
                Long teamId = k[2] instanceof Number n ? n.longValue() : null;
                if (excludeId != null && excludeId.equals(id)) continue;
                if (!key.equals(keywordUrlKey((String) k[5]))) continue;
                if (!SessionScope.canViewMonitoring(session, teamId)) { hidden++; continue; }
                if (visible.size() >= 20) continue;
                if (teams == null) teams = teamNameMap();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("name", k[1]);
                row.put("team_name", teamId != null ? teams.get(teamId) : null);
                row.put("keyword", k[3]);
                row.put("active", k[4]);
                visible.add(row);
            }
        }
        out.put("monitors", visible);
        out.put("hidden_count", hidden);
        return ok(out);
    }

    /** Ortak: keyword feature alanlarını (caseSensitive/tags/notify/slow/SSL-Domain toggle'ları + gün eşikleri) body'den uygular. */
    private void applyKeywordFeatureFields(KeywordMonitor m, Map<String, Object> body) {
        if (body.get("caseSensitive")         instanceof Boolean b) m.setCaseSensitive(b);
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail")           instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")            instanceof Boolean b) m.setNotifyWebhook(b);
        if (body.get("slowResponseEnabled")   instanceof Boolean b) m.setSlowResponseEnabled(b);
        if (body.get("slowThresholdMs")       instanceof Number n)  m.setSlowThresholdMs(Math.max(1, n.intValue()));
        if (body.get("checkSslErrors")        instanceof Boolean b) m.setCheckSslErrors(b);
        if (body.get("sslExpiryReminders")    instanceof Boolean b) m.setSslExpiryReminders(b);
        if (body.get("domainExpiryReminders") instanceof Boolean b) m.setDomainExpiryReminders(b);
        if (!blank(body.get("sslReminderDays")))    m.setSslReminderDays(body.get("sslReminderDays").toString().trim());
        if (!blank(body.get("domainReminderDays"))) m.setDomainReminderDays(body.get("domainReminderDays").toString().trim());
    }

    // ── HTTP / Website Monitors (serbest-form) ────────────────────────────────

    /**
     * HTTP'ye özgü geçmiş/denetim alanları (2026-10-01, onaylı öneri 9) — MON_FIELDS'e EKLENİR (bkz. HTTP_FIELDS).
     * Sırlar değer olarak yazılmaz: {@code basicAuthPassEnc} AuditDiff'te "_pass_" diye maskelenir; {@code customHeadersEnc}
     * anlık görüntüde {@code customHeadersSecret} adına taşınır ({@link #httpSnapshot}) ve "secret" diye maskelenir —
     * değişiklik ŞİFRELİ metin farkından algılanır, çıktıda yalnız {@code ***} görünür. Geri yükleme (restore) bu
     * alanlara DOKUNMAZ (MON_FIELDS ile sınırlı kalır): gövde 512 karakterde kırpılmış olabilir, sırlar maskelidir.
     */
    private static final String[] HTTP_EXTRA_FIELDS = {
            "requestBody", "requestContentType", "basicAuthUser", "basicAuthPassEnc", "customHeadersEnc",
            "slowResponseEnabled", "slowThresholdMs", "jsonPath", "jsonExpected", "rulesJson", "ruleLogic" };
    private static final String[] HTTP_FIELDS = java.util.stream.Stream.concat(
            java.util.Arrays.stream(MON_FIELDS), java.util.Arrays.stream(HTTP_EXTRA_FIELDS)).toArray(String[]::new);

    /** HTTP izlemesinin geçmiş/denetim anlık görüntüsü — şifreli başlık metni adı maskelenen anahtara taşınır. */
    static Map<String, Object> httpSnapshot(HttpMonitor m) {
        Map<String, Object> s = AuditDiff.snapshot(m, HTTP_FIELDS);
        if (s.containsKey("customHeadersEnc")) s.put("customHeadersSecret", s.remove("customHeadersEnc"));
        return s;
    }

    @GetMapping("/http")
    public ResponseEntity<Map<String, Object>> listHttp(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, HttpCheck> latest = httpCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(HttpCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        boolean admin = SessionScope.isGlobalAdmin(session);
        // IDOR (H2): yalnız görüntülenebilir takımların monitörleri (global admin → hepsi).
        List<HttpMonitor> monitors = httpMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        // TEK sorgu, iki tür: HTTP_DOWN (kart alarmı — eskisiyle aynı) + HTTP_SLOW (2026-10-01 yavaşlık rozeti).
        java.util.Set<String> urls = monitors.stream().map(HttpMonitor::getUrl).collect(Collectors.toSet());
        List<AlertEvent> open = urls.isEmpty() ? List.of() : alertEventRepo.findOpenByDomainIn(urls);
        Map<String, AlertEvent> alarms = openOfType(open, EscalationService.TYPE_HTTP_DOWN);
        Map<String, AlertEvent> slowAlarms = openOfType(open, EscalationService.TYPE_HTTP_SLOW);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichHttp(m, latest.get(m.getId()), teams, alarms.get(m.getUrl()),
                        slowAlarms.get(m.getUrl()), admin)).toList();
        List<Map<String, Object>> rows = withCheckFlag(session, result);
        // can_diagnose (2026-10-02, HTTP uçtan uca tanılama): can_check + diagnostics.run/execute — tanılama ucunun
        // (HttpDiagnosticsController.requireDiagnose) kapısıyla AYNI kural. EK alan; mevcut alanların hiçbiri değişmedi.
        boolean diagPerm = permissionService.allows(session, "diagnostics.run", "execute");
        for (Map<String, Object> row : rows) row.put("can_diagnose", diagPerm && Boolean.TRUE.equals(row.get("can_check")));
        return ok(rows);
    }

    /** Açık alarm listesinden tek türün alan→olay haritası ({@link #openAlarmsByDomain} ile aynı birleştirme kuralı). */
    private static Map<String, AlertEvent> openOfType(List<AlertEvent> open, String alertType) {
        if (open == null || open.isEmpty()) return Map.of();
        return open.stream()
                .filter(e -> alertType.equals(e.getAlertType()) && e.getDomain() != null)
                .collect(Collectors.toMap(AlertEvent::getDomain, e -> e, (a, b) -> a));
    }

    /**
     * Gelişmiş istek alanlarının KAYIT ANI doğrulaması (2026-10-01) — ilk hata istek dilinde, yoksa {@code null}.
     * Yalnız gövdede GELEN alanlar sınanır (eksik alan = dokunma). Özel başlıklar yalnız global admin'de sınanır:
     * diğer rollerde alan zaten yok sayılıyor (Anahtar Kelime / Sayfa Hızı deseni).
     *
     * @param method   kaydedilecek ETKİN yöntem (gövdeden ya da mevcut kayıttan)
     * @param jsonPath kaydedilecek ETKİN JSON yolu
     */
    private static String validateHttpAdvanced(Map<String, Object> body, boolean admin, String method, String jsonPath) {
        String err = null;
        if (admin && body.containsKey("customHeaders")) err = HttpRequestRules.validateHeaders(strOrNull(body.get("customHeaders")));
        if (err == null && body.containsKey("requestBody")) err = HttpRequestRules.validateBody(strOrNull(body.get("requestBody")));
        if (err == null && body.containsKey("requestContentType")) err = HttpRequestRules.validateContentType(strOrNull(body.get("requestContentType")));
        if (err == null && body.containsKey("basicAuthUser")) err = HttpRequestRules.validateBasicAuthUser(strOrNull(body.get("basicAuthUser")));
        if (err == null && body.containsKey("basicAuthPass")) err = HttpRequestRules.validateBasicAuthPass(strOrNull(body.get("basicAuthPass")));
        if (err == null && body.containsKey("jsonPath")) err = HttpRequestRules.validateJsonPath(strOrNull(body.get("jsonPath")));
        if (err == null && body.containsKey("jsonExpected")) err = HttpRequestRules.validateJsonExpected(strOrNull(body.get("jsonExpected")));
        if (err == null && body.get("slowThresholdMs") instanceof Number n) err = HttpRequestRules.validateSlowThreshold(n.intValue());
        if (err == null) err = HttpRequestRules.validateJsonWithMethod(method, jsonPath);
        return err;
    }

    /**
     * API doğrulama kuralları (İ3 §15) — gövdede {@code rules} VARSA sıkı ayrıştırılır (400 {@code rules[N].<alan>}),
     * yoksa {@code null} (eski istemci: kurallara dokunulmaz). {@code ruleLogic} aynı kurala uyar.
     */
    private static List<com.sitemonitor.service.http.HttpApiRules.Rule> requestApiRules(Map<String, Object> body) {
        if (!body.containsKey("rules")) return null;
        Object raw = body.get("rules");
        return raw == null ? List.of() : com.sitemonitor.service.http.HttpApiRules.parseRequest(raw);
    }

    /**
     * Kaydedilecek ETKİN JSON yolu — gövdede kural listesi varsa onun eski alanlara aynası (tek JSON EQ / EXISTS kuralı),
     * yoksa {@link #effectiveJsonPath}.
     */
    private static String effectiveHttpJsonPath(Map<String, Object> body, List<com.sitemonitor.service.http.HttpApiRules.Rule> rules,
                                                String logic, String current) {
        if (rules == null) return effectiveJsonPath(body, current);
        var mirror = com.sitemonitor.service.http.HttpApiRules.legacyMirror(rules, logic);
        return mirror == null ? null : mirror.path();
    }

    /** Kural listesinin yöntemle uyumu (HEAD'de gövde isteyen kural yok) — uyumsuzsa 400 alan {@code rules}. */
    private static void requireRulesFitMethod(String method, List<com.sitemonitor.service.http.HttpApiRules.Rule> rules) {
        String err = com.sitemonitor.service.http.HttpApiRules.validateWithMethod(method, rules);
        if (err != null) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("rules", err);
    }

    /**
     * Kuralları uygular: tek JSON EQ / EXISTS kuralı ESKİ iki alana normalleşir ({@code rules_json} boş — eski pod da aynı
     * kararı verir); gerçek liste {@code rules_json}'a yazılır ve eski iki alan boşalır; boş liste ikisini de temizler.
     * {@code rules} anahtarı yoksa yalnız {@code ruleLogic} (gelmişse) güncellenir.
     */
    private static void applyHttpApiRules(HttpMonitor m, List<com.sitemonitor.service.http.HttpApiRules.Rule> rules, String logic) {
        if (rules == null) {
            if (logic != null && m.getRulesJson() != null) m.setRuleLogic(com.sitemonitor.service.http.HttpApiRules.LOGIC_OR.equals(logic) ? logic : null);
            return;
        }
        String eff = logic != null ? logic : com.sitemonitor.service.http.HttpApiRules.effectiveLogic(m.getRuleLogic());
        var mirror = com.sitemonitor.service.http.HttpApiRules.legacyMirror(rules, eff);
        if (rules.isEmpty() || mirror != null) {
            m.setRulesJson(null);
            m.setRuleLogic(null);
            m.setJsonPath(mirror == null ? null : mirror.path());
            m.setJsonExpected(mirror == null ? null : mirror.expected());
            return;
        }
        m.setRulesJson(com.sitemonitor.service.http.HttpApiRules.toJson(rules));
        m.setRuleLogic(com.sitemonitor.service.http.HttpApiRules.LOGIC_OR.equals(eff) ? eff : null);
        m.setJsonPath(null);
        m.setJsonExpected(null);
    }

    private static String strOrNull(Object v) { return v == null ? null : v.toString(); }

    /** Gövdeden HTTP ETKİN JSON yolu: gövdede varsa o (boş → null), yoksa mevcut değer. */
    private static String effectiveJsonPath(Map<String, Object> body, String current) {
        if (!body.containsKey("jsonPath")) return current;
        Object v = body.get("jsonPath");
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }

    /**
     * Gelişmiş istek alanlarını uygular — Sayfa Hızı'nın write-only sır deseni: parola alanı hiç gelmediyse dokunma,
     * BOŞ geldiyse mevcut şifreli değeri KORU, doluysa şifreleyip değiştir; kullanıcı adı temizlenince parola da düşer.
     * Özel başlıklar YALNIZ global admin (diğerinde sessizce yok sayılır — admin'in koyduğu başlıklar silinmez).
     */
    private void applyHttpAdvancedFields(HttpMonitor m, Map<String, Object> body, HttpSession session) {
        if (body.containsKey("requestBody")) m.setRequestBody(blank(body.get("requestBody")) ? null : body.get("requestBody").toString());
        if (body.containsKey("requestContentType")) m.setRequestContentType(blank(body.get("requestContentType")) ? null : body.get("requestContentType").toString().trim());
        if (body.containsKey("basicAuthUser")) m.setBasicAuthUser(blank(body.get("basicAuthUser")) ? null : body.get("basicAuthUser").toString().trim());
        if (body.containsKey("basicAuthPass") && body.get("basicAuthPass") != null && !body.get("basicAuthPass").toString().isEmpty()) {
            m.setBasicAuthPassEnc(secretCipher.encrypt(body.get("basicAuthPass").toString()));
        }
        if (m.getBasicAuthUser() == null) m.setBasicAuthPassEnc(null);
        if (Boolean.TRUE.equals(body.get("clearBasicAuthPass"))) m.setBasicAuthPassEnc(null);
        if (body.containsKey("customHeaders") && SessionScope.isGlobalAdmin(session)) {
            String raw = blank(body.get("customHeaders")) ? null : body.get("customHeaders").toString().trim();
            m.setCustomHeadersEnc(raw == null ? null : secretCipher.encrypt(raw));
        }
        if (body.get("slowResponseEnabled") instanceof Boolean b) m.setSlowResponseEnabled(b);
        if (body.get("slowThresholdMs") instanceof Number n) m.setSlowThresholdMs(n.intValue());
        if (body.containsKey("jsonPath")) m.setJsonPath(effectiveJsonPath(body, null));
        if (body.containsKey("jsonExpected")) m.setJsonExpected(blank(body.get("jsonExpected")) ? null : body.get("jsonExpected").toString().trim());
    }

    /** Kayıtlı izlemenin gelişmiş istek seçenekleri (sırlar çözülmüş); eklentisizse NONE. */
    private HttpRequestOptions httpOptions(HttpMonitor m) {
        return HttpRequestOptions.forMonitor(m, secretCipher::decrypt);
    }

    /** Eklentisiz izlemede denetleyicinin ESKİ girişi — istek/karar 2026-10-01 öncesiyle birebir. */
    private Map<String, Object> runHttpCheck(String url, String method, String expected, int timeoutMs,
                                             boolean verifySsl, boolean followRedirects, boolean viaProxy,
                                             HttpRequestOptions opts) {
        return opts == null || opts == HttpRequestOptions.NONE
                ? httpChecker.check(url, method, expected, timeoutMs, verifySsl, followRedirects, viaProxy)
                : httpChecker.check(url, method, expected, timeoutMs, verifySsl, followRedirects, viaProxy, opts);
    }

    /** Başlık ADLARI (değerler jeton taşıyabilir) — yalnız global admin'e. */
    private List<String> httpHeaderNames(HttpMonitor m) {
        if (m.getCustomHeadersEnc() == null || m.getCustomHeadersEnc().isBlank()) return List.of();
        try {
            return List.copyOf(HttpRequestRules.parseHeaders(secretCipher.decrypt(m.getCustomHeadersEnc())).keySet());
        } catch (Exception e) {
            return List.of();
        }
    }

    @PostMapping("/http")
    public ResponseEntity<Map<String, Object>> createHttp(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("url"))) return badRequest("url zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.HttpMonitor());
        String url = MonitorUrls.normalize(body.get("url").toString());   // şemasız girdiye https:// eklenir
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        // API doğrulama kuralları (İ3 §15) — gövdede yoksa null (eski istemci; davranış birebir)
        List<com.sitemonitor.service.http.HttpApiRules.Rule> apiRules = requestApiRules(body);
        String apiLogic = com.sitemonitor.service.http.HttpApiRules.parseLogic(body.get("ruleLogic"));
        {   // gelişmiş istek alanları (2026-10-01) — yalnız gövdede gelenler sınanır; eklentisiz gövdede hiçbir şey değişmez
            String advErr = validateHttpAdvanced(body, SessionScope.isGlobalAdmin(session),
                    normalizeHttpMethod(body.get("method")), effectiveHttpJsonPath(body, apiRules, apiLogic, null));
            if (advErr != null) return badRequest(advErr);
            requireRulesFitMethod(normalizeHttpMethod(body.get("method")), apiRules);
        }
        if (httpMonitorRepo.existsDuplicate(url, teamId, null))           // mükerrer kontrolü normalize edilmiş değerle
            return badRequest("Bu URL bu takımda zaten izleniyor; mükerrer HTTP monitörü oluşturulamaz.");
        String now = ISO.format(Instant.now());
        HttpMonitor m = new HttpMonitor();
        m.setName(blank(body.get("name")) ? url : body.get("name").toString());
        m.setUrl(url);
        m.setMethod(normalizeHttpMethod(body.get("method")));
        if (!blank(body.get("expectedStatus"))) m.setExpectedStatus(body.get("expectedStatus").toString().trim());
        if (body.get("followRedirects") instanceof Boolean b) m.setFollowRedirects(b);
        if (body.get("verifySsl")       instanceof Boolean b) m.setVerifySsl(b);
        if (body.containsKey("useProxy"))  m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeMode(body.get("useProxy")));
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setTeamId(teamId);
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        m.setActive(true);                                                // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean ab) m.setActive(ab);    // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
        if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyHttpFeatureFields(m, body);
        applyHttpAdvancedFields(m, body, session);
        applyHttpApiRules(m, apiRules, apiLogic);
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        HttpMonitor saved = httpMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "HTTP_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.HTTP, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, httpSnapshot(saved), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.HTTP, saved.getId(), saved.getName(),
                saved.getUrl(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichHttp(saved, null, teamNameMap(), null, null, SessionScope.isGlobalAdmin(session)));
    }

    @PutMapping("/http/{id}")
    public ResponseEntity<Map<String, Object>> updateHttp(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = httpMonitorRepo.findById(id).map(MonitoringController::httpSnapshot).orElse(null);
        return httpMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            // API doğrulama kuralları (İ3 §15) — gövdede yoksa null (kayıtlı kurallar korunur)
            List<com.sitemonitor.service.http.HttpApiRules.Rule> apiRules = requestApiRules(body);
            String apiLogic = com.sitemonitor.service.http.HttpApiRules.parseLogic(body.get("ruleLogic"));
            {   // gelişmiş istek alanları (2026-10-01) — hiçbir şeye dokunmadan ÖNCE; eklentisiz gövdede no-op
                String effMethod = body.get("method") != null ? normalizeHttpMethod(body.get("method")) : m.getMethod();
                String advErr = validateHttpAdvanced(body, SessionScope.isGlobalAdmin(session), effMethod,
                        effectiveHttpJsonPath(body, apiRules, apiLogic, m.getJsonPath()));
                if (advErr != null) return badRequest(advErr);
                // yöntem değişip kayıtlı gövde-kuralı HEAD'e düşmesin: etkin liste = gövdedeki ya da kayıtlı
                requireRulesFitMethod(effMethod, apiRules != null ? apiRules
                        : com.sitemonitor.service.http.HttpApiRules.readStored(m.getRulesJson()));
            }
            boolean slowWasOn = Boolean.TRUE.equals(m.getSlowResponseEnabled());
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("url")             != null) {
                String u = MonitorUrls.normalize(body.get("url").toString());
                if (!MonitorUrls.isCheckable(u)) return badRequest(INVALID_URL_MSG);
                m.setUrl(u);
            }
            if (body.get("method")          != null) m.setMethod(normalizeHttpMethod(body.get("method")));
            if (!blank(body.get("expectedStatus"))) m.setExpectedStatus(body.get("expectedStatus").toString().trim());
            if (body.get("followRedirects") instanceof Boolean b) m.setFollowRedirects(b);
            if (body.get("verifySsl")       instanceof Boolean b) m.setVerifySsl(b);
            if (body.containsKey("useProxy"))  m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeMode(body.get("useProxy")));
            if (body.containsKey("groupName"))       m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("teamId"))          m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getUrl(), Set.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SSL, EscalationService.TYPE_HTTP_SLOW, EscalationService.TYPE_DOMAIN_EXPIRY), ownerCtx(m.getId(), m.getTeamId(), null));
            if (body.get("active")          instanceof Boolean b) m.setActive(b);
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
            if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            applyHttpFeatureFields(m, body);
            applyHttpAdvancedFields(m, body, session);
            applyHttpApiRules(m, apiRules, apiLogic);
            // Yavaş yanıt alarmı KAPATILDIYSA (açık→kapalı) bu izlemenin açık HTTP_SLOW olayı sessizce kapanır: kapalı izleme
            // sweep'te yavaşlık kalemi üretmez (bugünkü davranış korunsun diye), yani kurtarma yolu onu kapatamazdı.
            if (slowWasOn && !Boolean.TRUE.equals(m.getSlowResponseEnabled())) {
                escalationService.resolveOpenAlertsSilently(m.getUrl(), Set.of(EscalationService.TYPE_HTTP_SLOW),
                        "Sistem (yavaş yanıt alarmı kapatıldı)", ownerCtx(m.getId(), m.getTeamId(), null));
            }
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            HttpMonitor saved = httpMonitorRepo.save(m);
            // URL (taban çizgisinin anahtarı) değiştiyse eski yanıt-süresi örnekleri yeni hedefe karışmasın — temizle.
            if (baselineConfigService != null && _before != null && _before.get("url") != null
                    && !_before.get("url").toString().equals(saved.getUrl()))
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.HTTP, saved.getId());
            auditService.recordAction("MONITOR_UPDATE", session, "HTTP_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, httpSnapshot(saved)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.HTTP, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, httpSnapshot(saved), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.HTTP, saved.getUrl(), session);
            AlertEvent slowOpen = Boolean.TRUE.equals(saved.getSlowResponseEnabled())
                    ? alertEventRepo.findOpenAlert(saved.getUrl(), EscalationService.TYPE_HTTP_SLOW).orElse(null) : null;
            return ok(enrichHttp(saved, httpCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getUrl(), EscalationService.TYPE_HTTP_DOWN).orElse(null),
                    slowOpen, SessionScope.isGlobalAdmin(session)));
        }).orElse(notFound("HTTP monitor not found"));
    }

    @DeleteMapping("/http/{id}")
    public ResponseEntity<Map<String, Object>> deleteHttp(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = httpMonitorRepo.findById(id).map(MonitoringController::httpSnapshot).orElse(null);
        return httpMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            escalationService.resolveOpenAlertsSilently(m.getUrl(),
                    Set.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SSL, EscalationService.TYPE_HTTP_SLOW,
                            EscalationService.TYPE_DOMAIN_EXPIRY),
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            if (baselineConfigService != null)
                baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.HTTP, id);   // taban çizgisi config + örnekler
            httpMonitorRepo.delete(m);
            auditService.recordAction("MONITOR_DELETE", session, "HTTP_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.HTTP, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, httpSnapshot(m), null, session);
            activityLog.recordLifecycle(ActivityLogService.HTTP, m.getId(), m.getName(),
                    m.getUrl(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("HTTP monitor not found"));
    }

    @GetMapping("/http/{id}/history")
    public ResponseEntity<?> httpHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        HttpMonitor mon = httpMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("HTTP monitor not found");
        var src = new CheckHistoryService.Source<HttpCheck>() {
            public org.springframework.data.domain.Page<HttpCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? httpCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p)
                            : httpCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return httpCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return httpCheckRepo.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return httpCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return httpCheckRepo.historyBounds(id); }
        };
        return runHistory(session, mon.getTeamId(), src, "http",
                mon.getUrl(), Set.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SSL,
                        EscalationService.TYPE_HTTP_SLOW, EscalationService.TYPE_DOMAIN_EXPIRY),
                from, to, days, status, page, size, format, "http-history-" + id, List.of(
                new CsvColumn<>("checked_at", HttpCheck::getCheckedAt),
                new CsvColumn<>("ok", HttpCheck::getOk),
                new CsvColumn<>("http_status", HttpCheck::getHttpStatus),
                new CsvColumn<>("response_ms", HttpCheck::getResponseMs),
                new CsvColumn<>("error", HttpCheck::getError)), response);
    }

    @PostMapping("/http/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerHttp(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return httpMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            // İLK kontrol burada koşar: kullanıcı sonucu ANINDA görsün (kart boş dönmesin).
            // Gelişmiş istek alanı yoksa (NONE) denetleyicinin eski girişi — istek/karar birebir eskisi (2026-10-01).
            Map<String, Object> r = runHttpCheck(m.getUrl(), m.getMethod(), m.getExpectedStatus(),
                    m.getTimeoutMs() != null ? m.getTimeoutMs() : 10000,
                    Boolean.TRUE.equals(m.getVerifySsl()), !Boolean.FALSE.equals(m.getFollowRedirects()), viaProxy(m.getUrl(), m.getUseProxy()),
                    httpOptions(m));
            HttpCheck res = new HttpCheck();
            res.setMonitorId(m.getId());
            res.setOk(Boolean.TRUE.equals(r.get("ok")));
            res.setHttpStatus(r.get("http_status") instanceof Number n ? n.intValue() : null);
            res.setResponseMs(r.get("response_ms") instanceof Number n ? n.longValue() : null);
            res.setError((String) r.get("error"));
            res.setErrorDetail(r.get("error_detail") instanceof String d ? d : null);
            res.setCheckedAt(ISO.format(Instant.now()));
            res.setManual(Boolean.TRUE);   // H paketi (2026-11-26, rapor B2): elle tetik erişilebilirliğe girmez
            HttpCheck savedRes = httpCheckRepo.save(res);
            activityLog.recordCheck(ActivityLogService.HTTP, m.getId(), m.getName(), m.getUrl(), m.getTeamId(), true,
                    actor(session), r, ActivityLogService.refs(savedRes != null ? savedRes : res));
            auditService.recordAction("MONITOR_TRIGGER", session, "HTTP_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // ...ve ARDINDAN elle değerlendirme ASENKRON başlar (manual=true). 2026-09-29 ürün kararı: elle kontrol
            // ALARM AÇMAZ, eskalasyon / yeniden uyarı / fırtına tetiklemez — yalnız sağlıklı sonuç açık alarmı kapanış
            // kuralından geçirir. Toplu "Şimdi Kontrol Et" eskiden bu yolla teyit zinciri + alarm + kuruluş geneli fırtına
            // üretiyordu. Yeni alarm sonraki zamanlanmış turun normal teyit kurallarıyla açılır.
            // Senkron beklenemez: doğrulama varsayılan 3 × 30 sn sürer.
            schedulerService.evaluateHttpNow(m, r);   // AYNI sonuç — ikinci kontrol/kayıt YOK
            AlertEvent slowOpen = Boolean.TRUE.equals(m.getSlowResponseEnabled())
                    ? alertEventRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_HTTP_SLOW).orElse(null) : null;
            return ok(enrichHttp(m, res, teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_HTTP_DOWN).orElse(null),
                    slowOpen, SessionScope.isGlobalAdmin(session)));
        }).orElse(notFound("HTTP monitor not found"));
    }

    /** Ad-hoc HTTP testi — kaydetmeden, formdaki url/method/expectedStatus ile bir kez istek atar. */
    @PostMapping("/http/test")
    public ResponseEntity<Map<String, Object>> testHttp(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        String url = body.get("url") != null ? MonitorUrls.normalize(body.get("url").toString()) : "";
        if (url.isEmpty()) return badRequest("url zorunlu");
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        String method = normalizeHttpMethod(body.get("method"));
        String expected = !blank(body.get("expectedStatus")) ? body.get("expectedStatus").toString().trim() : "200-399";
        int timeoutMs = clampTimeoutMs(body.get("timeoutMs"), 10000);   // N3: test ucu da tavanlı
        boolean verifySsl = Boolean.TRUE.equals(body.get("verifySsl"));
        boolean followRedirects = !Boolean.FALSE.equals(body.get("followRedirects"));
        // Gelişmiş istek alanları (2026-10-01): kayıtla AYNI doğrulama; deneme YALNIZ formda yazılı değerleri kullanır
        // (kayıtlı parola/başlık okunmaz — Sayfa Hızı denemesiyle aynı). Alan yoksa istek eskisinin birebir aynısı.
        boolean admin = SessionScope.isGlobalAdmin(session);
        List<com.sitemonitor.service.http.HttpApiRules.Rule> apiRules = requestApiRules(body);
        String apiLogic = com.sitemonitor.service.http.HttpApiRules.parseLogic(body.get("ruleLogic"));
        String advErr = validateHttpAdvanced(body, admin, method, effectiveHttpJsonPath(body, apiRules, apiLogic, null));
        if (advErr != null) return badRequest(advErr);
        requireRulesFitMethod(method, apiRules);
        HttpRequestOptions opts = testHttpOptions(body, admin, apiRules, apiLogic);
        com.sitemonitor.service.ProxyPolicyService.Decision pd = proxyDecision(url, body.get("useProxy"));
        // N1: oturum başına tek eşzamanlı test — istek iş parçacığı havuzu tek oturumca tüketilemesin.
        String slot = testSlot(session, "http");
        if (!TEST_IN_FLIGHT.add(slot)) return testBusy();
        Map<String, Object> r;
        try {
            // `verify_ssl=false` denetimde AÇIKÇA görünür: doğrulamayı kapatarak yapılan bir prob,
            // güvenlik incelemesinde diğerlerinden farklı bir sorudur.
            auditService.recordAction("MONITOR_TEST", session, "HTTP_MONITOR", "test",
                    AuditDetail.of("url", AuditDetail.safeTarget(url), "method", method,
                            "expected", expected, "verify_ssl", verifySsl,
                            "follow_redirects", followRedirects, "via", pd.via()), null);
            r = runHttpCheck(url, method, expected, timeoutMs, verifySsl, followRedirects, pd.viaProxy(), opts);
        } finally {
            TEST_IN_FLIGHT.remove(slot);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("via",             r.getOrDefault("via", pd.via()));
        out.put("proxy_source",    pd.source());
        out.put("http_status",     r.get("http_status"));
        out.put("response_ms",     r.get("response_ms"));
        out.put("condition_met",   Boolean.TRUE.equals(r.get("ok")));
        out.put("expected_status", expected);
        out.put("error",           r.get("error"));
        out.put("error_detail",    r.get("error_detail"));   // form testinde de tanı paneli (2026-09-22)
        if (Boolean.TRUE.equals(r.get("json_assertion_failed"))) out.put("json_assertion_failed", true);
        return ok(out);
    }

    /** Form denemesi için seçenekler — yalnız gövdede yazılı değerler (sırlar düz gelir, hiçbir yere yazılmaz). */
    private static HttpRequestOptions testHttpOptions(Map<String, Object> body, boolean admin) {
        return testHttpOptions(body, admin, null, null);
    }

    /** Form denemesi — kural listesi (İ3 §15) gövdede varsa o değerlendirilir: tek JSON kuralı eski iki alana aynalanır. */
    private static HttpRequestOptions testHttpOptions(Map<String, Object> body, boolean admin,
                                                      List<com.sitemonitor.service.http.HttpApiRules.Rule> rules, String logic) {
        String jsonPath = effectiveJsonPath(body, null);
        String jsonExpected = blank(body.get("jsonExpected")) ? null : body.get("jsonExpected").toString().trim();
        com.sitemonitor.service.http.HttpApiRules.RuleSet set = null;
        if (rules != null) {
            String eff = logic != null ? logic : com.sitemonitor.service.http.HttpApiRules.LOGIC_AND;
            var mirror = com.sitemonitor.service.http.HttpApiRules.legacyMirror(rules, eff);
            jsonPath = mirror == null ? null : mirror.path();
            jsonExpected = mirror == null ? null : mirror.expected();
            if (mirror == null && !rules.isEmpty()) set = new com.sitemonitor.service.http.HttpApiRules.RuleSet(rules, eff);
        }
        HttpRequestOptions o = new HttpRequestOptions(
                admin ? strOrNull(body.get("customHeaders")) : null,
                blank(body.get("basicAuthUser")) ? null : body.get("basicAuthUser").toString().trim(),
                strOrNull(body.get("basicAuthPass")),
                strOrNull(body.get("requestBody")),
                blank(body.get("requestContentType")) ? null : body.get("requestContentType").toString().trim(),
                jsonPath, jsonExpected, set);
        return o.isEmpty() ? HttpRequestOptions.NONE : o;
    }

    @GetMapping("/http/{id}/response-series")
    public ResponseEntity<Map<String, Object>> httpResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        HttpMonitor hmon = httpMonitorRepo.findById(id).orElse(null);
        if (hmon == null) return notFound("HTTP monitor not found");
        var deny = denyIfNotViewable(session, hmon.getTeamId());   // IDOR (H3)
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                httpCheckRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));
        putSeriesMarks(out, session, MonitorHistoryService.HTTP, hmon.getId(), hmon.getUrl(),
                Set.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_HTTP_SSL, EscalationService.TYPE_HTTP_SLOW,
                        EscalationService.TYPE_DOMAIN_EXPIRY),
                ownerCtx(hmon.getId(), hmon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    /** Ortak: HTTP feature alanlarını (tags, notify, SSL/Domain toggle'ları + gün eşikleri) body'den uygular. */
    /** Vekil kararı (2026-09-21) — bean yoksa (test bağlamı) doğrudan. */
    private com.sitemonitor.service.ProxyPolicyService.Decision proxyDecision(String url, Object mode) {
        if (proxyPolicy == null) return com.sitemonitor.service.ProxyPolicyService.Decision.direct("none");
        return proxyPolicy.decide(url, com.sitemonitor.service.ProxyPolicyService.normalizeMode(mode));
    }
    private boolean viaProxy(String url, String mode) { return proxyDecision(url, mode).viaProxy(); }

    /** Liste satırına vekil alanları: tercih, etkin karar ve kaynağı (kart rozeti + form ipucu). */
    private void putProxyFields(Map<String, Object> item, String url, String mode) {
        putProxyFieldsNormalized(item, url, com.sitemonitor.service.ProxyPolicyService.normalizeMode(mode));
    }

    /**
     * @param normalizedMode çağıranın kuralıyla normalize edilmiş kip (HTTP/Keyword/Sayfa: null→AUTO; Sayfa Hızı: null→OFF)
     */
    private void putProxyFieldsNormalized(Map<String, Object> item, String url, String normalizedMode) {
        com.sitemonitor.service.ProxyPolicyService.Decision d = proxyPolicy == null
                ? com.sitemonitor.service.ProxyPolicyService.Decision.direct("none")
                : proxyPolicy.decide(url, normalizedMode);
        item.put("use_proxy",        normalizedMode);
        item.put("proxy_effective",  d.via());
        item.put("proxy_source",     d.source());
        item.put("proxy_bypassed",   d.bypassed());
    }

    /** Sayfa Hızı satırı: varsayılan OFF (2026-09-21) — mevcut kayıtlar (null) doğrudan görünür. */
    private void putPageSpeedProxyFields(Map<String, Object> item, com.sitemonitor.model.PageSpeedMonitor m) {
        putProxyFieldsNormalized(item, m.getUrl(), com.sitemonitor.service.ProxyPolicyService.normalizeModeDefaultOff(m.getUseProxy()));
    }

    private void applyHttpFeatureFields(HttpMonitor m, Map<String, Object> body) {
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail")           instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")            instanceof Boolean b) m.setNotifyWebhook(b);
        if (body.get("checkSslErrors")        instanceof Boolean b) m.setCheckSslErrors(b);
        if (body.get("sslExpiryReminders")    instanceof Boolean b) m.setSslExpiryReminders(b);
        if (body.get("domainExpiryReminders") instanceof Boolean b) m.setDomainExpiryReminders(b);
        if (!blank(body.get("sslReminderDays")))    m.setSslReminderDays(body.get("sslReminderDays").toString().trim());
        if (!blank(body.get("domainReminderDays"))) m.setDomainReminderDays(body.get("domainReminderDays").toString().trim());
    }

    private Map<String, Object> enrichHttp(HttpMonitor m, HttpCheck latest, Map<Long, String> teams, AlertEvent openAlarm,
                                           AlertEvent slowAlarm, boolean admin) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",               m.getId());
        item.put("name",             m.getName());
        item.put("url",              m.getUrl());
        item.put("method",           m.getMethod());
        item.put("expected_status",  m.getExpectedStatus());
        item.put("follow_redirects", m.getFollowRedirects());
        item.put("verify_ssl",       m.getVerifySsl());
        putProxyFields(item, m.getUrl(), m.getUseProxy());
        item.put("group_name",       m.getGroupName());
        item.put("team_id",          m.getTeamId());
        item.put("notification_group_id",          m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",        m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",           m.getActive());
        item.put("interval_seconds", m.getIntervalSeconds());
        item.put("timeout_ms",       m.getTimeoutMs());
        item.put("confirm_attempts",         m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("tags",                      m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",              m.getNotifyEmail());
        item.put("notify_webhook",              m.getNotifyWebhook());
        item.put("check_ssl_errors",          m.getCheckSslErrors());
        item.put("ssl_expiry_reminders",      m.getSslExpiryReminders());
        item.put("domain_expiry_reminders",   m.getDomainExpiryReminders());
        item.put("ssl_reminder_days",         m.getSslReminderDays());
        item.put("domain_reminder_days",      m.getDomainReminderDays());
        // Gelişmiş istek (2026-10-01, onaylı öneri 9). SIRLAR ASLA dönmez (şifreli hâli bile): yalnız "kayıtlı mı"
        // bayrakları ve — yalnız global admin'e — başlık ADLARI (Sayfa Hızı / Anahtar Kelime ile aynı adlandırma).
        item.put("request_body",          m.getRequestBody());
        item.put("request_content_type",  m.getRequestContentType());
        item.put("basic_auth_user",       m.getBasicAuthUser());
        item.put("has_basic_auth_pass",   m.getBasicAuthPassEnc() != null && !m.getBasicAuthPassEnc().isBlank());
        item.put("has_custom_headers",    m.getCustomHeadersEnc() != null && !m.getCustomHeadersEnc().isBlank());
        item.put("custom_header_names",   admin ? httpHeaderNames(m) : List.of());
        item.put("slow_response_enabled", Boolean.TRUE.equals(m.getSlowResponseEnabled()));
        item.put("slow_threshold_ms",     m.getSlowThresholdMs());
        item.put("json_path",             m.getJsonPath());
        item.put("json_expected",         m.getJsonExpected());
        // API doğrulama kuralları (İ3 §15): ETKİN liste — kayıtlı kurallar, yoksa eski tek JSON alanından türetilen kural
        item.put("rules", com.sitemonitor.service.http.HttpApiRules.toApi(
                com.sitemonitor.service.http.HttpApiRules.effective(m.getRulesJson(), m.getJsonPath(), m.getJsonExpected())));
        item.put("rule_logic", com.sitemonitor.service.http.HttpApiRules.effectiveLogic(m.getRuleLogic()));
        item.put("slow_alarm",            slowAlarm != null);
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            // JSON doğrulaması (2026-10-01): yanıt GELDİ (durum kodu var) ama gövde doğrulanamadı → "down" + neden; "error"
            // yalnız yanıt hiç gelmediğinde (bugüne dek her hata satırında durum kodu boştu — eski satırlar aynı okunur).
            boolean jsonFail = latest.getError() != null
                    && (latest.getError().startsWith(com.sitemonitor.service.http.JsonAssertion.FAIL_PREFIX)
                        || latest.getError().startsWith(com.sitemonitor.service.http.HttpApiRules.FAIL_PREFIX));
            item.put("status",      latest.getError() != null && !(jsonFail && latest.getHttpStatus() != null) ? "error"
                                    : (Boolean.TRUE.equals(latest.getOk()) ? "up" : "down"));
            item.put("ok",          latest.getOk());
            item.put("http_status", latest.getHttpStatus());
            item.put("response_ms", latest.getResponseMs());
            item.put("error",       latest.getError());
            item.put("checked_at",  latest.getCheckedAt());
            if (jsonFail) item.put("json_assertion_failed", true);
        } else {
            item.put("status", "unknown");
            item.put("ok", null); item.put("http_status", null);
            item.put("response_ms", null); item.put("error", null); item.put("checked_at", null);
        }
        return item;
    }

    /** Alarm anahtarı → görüş takımları (teyit süzgeci, A4). İsteğe bağlı enjeksiyon (inventoryVisibility deseni):
     *  @WebMvcTest diliminde bean yoksa global olmayan görüntüleyiciye liste BOŞ döner — kapalı-güvenli. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.AlertKeyOwnershipService alertKeyOwnership;

    /** Takipçi pod'un teyit listesi (çok pod Sürüm 3-2, D-2) — isteğe bağlı; null = MOS belleği (bugünkü davranış). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.evalstate.ActiveConfirmationsService activeConfirmations;

    /** Canlı teyit zincirleri — "Teyit denemesi X/N" (tüm izleme türleri; domain= ile filtrelenebilir).
     *  Detay modalları 30sn'de bir poll eder; yazma yok, in-memory durumun anlık görüntüsü.
     *  KAPSAM (2026-09-28, A4): zincirler bellekte takımsız tutulur ve uç onları süzmeden döndürüyordu —
     *  {@code monitoring.read} taşıyan HERKES her takımın o an düşen hedeflerini görüyordu. Global görüntüleyici
     *  (admin/AUDIT) hepsini, diğerleri yalnız anahtarı görüş kapsamındaki bir takıma ait zincirleri görür
     *  (anahtar → takım: {@link com.sitemonitor.service.AlertKeyOwnershipService}, envanterin UG takımı dâhil).
     *  Boş listede sahiplik sorgusu KOŞMAZ — 30 sn'lik yoklamanın olağan hâli bedava kalır. */
    @GetMapping("/confirmations")
    public ResponseEntity<Map<String, Object>> confirmations(
            @RequestParam(required = false) String domain, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        String domainFilter = domain != null && !domain.isBlank() ? domain.trim() : null;
        // Çok pod Sürüm 3-2 (D-2): takipçide okuma ayarı açıkken liste monitor_confirmations'tan (her pod aynı); lider / ayar
        // kapalı / hata → bellek (20.168.1 ile birebir). Bean yoksa (dilim testleri) bellek.
        List<Map<String, Object>> rows = activeConfirmations != null ? activeConfirmations.list(domainFilter)
                : monitoringOutageService.activeConfirmations(domainFilter);
        if (rows == null || rows.isEmpty() || SessionScope.seesAllMonitoring(session)) return ok(rows == null ? List.of() : rows);
        Map<String, Set<Long>> viewers;
        try {
            Set<String> keys = new HashSet<>();
            for (Map<String, Object> r : rows) if (r.get("domain") != null) keys.add(r.get("domain").toString());
            viewers = alertKeyOwnership == null ? Map.of() : alertKeyOwnership.viewerTeams(keys);
        } catch (Exception e) {
            log.debug("Teyit süzgeci sahiplik çözümü düştü — kapalı-güvenli boş liste: {}", e.toString());
            viewers = Map.of();
        }
        Map<String, Set<Long>> v = viewers;
        return ok(rows.stream()
                .filter(r -> r.get("domain") != null && v.getOrDefault(r.get("domain").toString(), Set.of()).stream()
                        .anyMatch(t -> SessionScope.canViewMonitoring(session, t)))
                .toList());
    }

    // ── Sayfa Bütünlüğü (Page Integrity) Monitors — 9. tür (serbest-form) ─────
    @GetMapping("/page")
    public ResponseEntity<Map<String, Object>> listPage(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, com.sitemonitor.model.PageCheck> latest = pageCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(com.sitemonitor.model.PageCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        // IDOR (H2): yalnız oturumun görüntüleyebildiği takımların monitörleri (global admin → hepsi).
        List<com.sitemonitor.model.PageMonitor> monitors = pageMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Set<String> urls = monitors.stream().map(com.sitemonitor.model.PageMonitor::getUrl).collect(Collectors.toSet());
        Map<String, AlertEvent> down = openAlarmsByDomain(urls, EscalationService.TYPE_PAGE_DOWN);
        Map<String, AlertEvent> integ = openAlarmsByDomain(urls, EscalationService.TYPE_PAGE_INTEGRITY);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichPage(m, latest.get(m.getId()), teams,
                        down.getOrDefault(m.getUrl(), integ.get(m.getUrl())))).toList();
        // can_diagnose (2026-10-05, Sayfa Bütünlüğü uçtan uca tanılaması): can_check + diagnostics.run/execute
        return ok(withDiagnoseFlag(session, result));
    }

    @PostMapping("/page")
    public ResponseEntity<Map<String, Object>> createPage(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("url"))) return badRequest("url zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.PageMonitor());
        String url = MonitorUrls.normalize(body.get("url").toString());   // şemasız girdiye https:// eklenir
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        if (pageMonitorRepo.existsDuplicate(url, teamId, null))           // mükerrer kontrolü normalize edilmiş değerle
            return badRequest("Bu URL bu takımda zaten izleniyor; mükerrer sayfa monitörü oluşturulamaz.");
        requirePageMinBroken(body, null);   // bulgu 9: kayıttan / grup oluşturmadan ÖNCE alan hatası
        String now = ISO.format(Instant.now());
        com.sitemonitor.model.PageMonitor m = new com.sitemonitor.model.PageMonitor();
        m.setName(blank(body.get("name")) ? url : body.get("name").toString());
        m.setUrl(url);
        m.setTeamId(teamId);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
        if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyPageFeatureFields(m, body);
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        com.sitemonitor.model.PageMonitor saved = pageMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "PAGE_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.PAGE, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.PAGE, saved.getId(), saved.getName(),
                saved.getUrl(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichPage(saved, null, teamNameMap(), null));
    }

    @PutMapping("/page/{id}")
    public ResponseEntity<Map<String, Object>> updatePage(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = pageMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return pageMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            requirePageMinBroken(body, m.getMinBrokenResources());   // bulgu 9: alarm kapatma / kayıttan ÖNCE alan hatası
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("url")             != null) {
                String u = MonitorUrls.normalize(body.get("url").toString());
                if (!MonitorUrls.isCheckable(u)) return badRequest(INVALID_URL_MSG);
                m.setUrl(u);
            }
            if (body.containsKey("groupName"))       m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("teamId"))          m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getUrl(), Set.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY), ownerCtx(m.getId(), m.getTeamId(), null));
            if (body.get("active")          instanceof Boolean b) m.setActive(b);
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
            if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            applyPageFeatureFields(m, body);
            m.setUpdatedAt(ISO.format(Instant.now()));
            com.sitemonitor.model.PageMonitor saved = pageMonitorRepo.save(m);
            auditService.recordAction("MONITOR_UPDATE", session, "PAGE_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, MON_FIELDS)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.PAGE, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.PAGE, saved.getUrl(), session);
            return ok(enrichPage(saved, pageCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getUrl(), EscalationService.TYPE_PAGE_DOWN)
                            .or(() -> alertEventRepo.findOpenAlert(saved.getUrl(), EscalationService.TYPE_PAGE_INTEGRITY)).orElse(null)));
        }).orElse(notFound("Sayfa monitörü bulunamadı"));
    }

    @DeleteMapping("/page/{id}")
    public ResponseEntity<Map<String, Object>> deletePage(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = pageMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return pageMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            escalationService.resolveOpenAlertsSilently(m.getUrl(),
                    Set.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY),
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            pageMonitorRepo.delete(m);
            if (pageResourceScans != null) pageResourceScans.deleteForMonitor(m.getId());   // nesne adresleri + kişi adı
            auditService.recordAction("MONITOR_DELETE", session, "PAGE_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.PAGE, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, MON_FIELDS), null, session);
            activityLog.recordLifecycle(ActivityLogService.PAGE, m.getId(), m.getName(),
                    m.getUrl(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Sayfa monitörü bulunamadı"));
    }

    @GetMapping("/page/{id}/history")
    public ResponseEntity<?> pageHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        com.sitemonitor.model.PageMonitor mon = pageMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa monitörü bulunamadı");
        var src = new CheckHistoryService.Source<com.sitemonitor.model.PageCheck>() {
            public org.springframework.data.domain.Page<com.sitemonitor.model.PageCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? pageCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p)
                            : pageCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return pageCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return pageCheckRepo.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return pageCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return pageCheckRepo.historyBounds(id); }
        };
        return runHistory(session, mon.getTeamId(), src, "page",
                mon.getUrl(), Set.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY),
                from, to, days, status, page, size, format, "page-history-" + id, List.of(
                new CsvColumn<>("checked_at", com.sitemonitor.model.PageCheck::getCheckedAt),
                new CsvColumn<>("ok", com.sitemonitor.model.PageCheck::getOk),
                new CsvColumn<>("status", com.sitemonitor.model.PageCheck::getStatus),
                new CsvColumn<>("http_status", com.sitemonitor.model.PageCheck::getHttpStatus),
                new CsvColumn<>("response_ms", com.sitemonitor.model.PageCheck::getResponseMs),
                new CsvColumn<>("total_resources", com.sitemonitor.model.PageCheck::getTotalResources),
                new CsvColumn<>("broken_resources", com.sitemonitor.model.PageCheck::getBrokenResources),
                new CsvColumn<>("timeout_count", com.sitemonitor.model.PageCheck::getTimeoutCount),
                new CsvColumn<>("mixed_content_count", com.sitemonitor.model.PageCheck::getMixedContentCount),
                new CsvColumn<>("error", com.sitemonitor.model.PageCheck::getError)), response);
    }

    /** Sorunlu-kaynak listesi — pencere içindeki ÇOK kontrolü (yalnız son değil) checked_at DESC + SQL-LIMIT'li
     *  döndürür; frontend'deki "Zaman" kolonu + kontrol-arası ayraç bunları ayrıştırır. Filtre: issueType, tarih. */
    @GetMapping("/page/{id}/issues")
    public ResponseEntity<Map<String, Object>> pageIssues(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String issueType, @RequestParam(required = false) Integer days,
            @RequestParam(defaultValue = "500") int limit, @RequestParam(required = false) Long checkId) {
        com.sitemonitor.model.PageMonitor mon = pageMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa monitörü bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());
        if (deny != null) return deny;
        // Bulgu 7 (2026-11-13): kontrol geçmişinde açılan TEK kontrolün sorunları (kontrol kimliğiyle, idx_pri_check_id) —
        // pencere listesi en yeni 500 satırla sınırlı; eski bir kontrolün listesi oradan eksik okunuyordu. Yalnız bu izlemenin
        // satırları döner (başka izlemenin kontrol kimliği sızmaz).
        if (checkId != null) {
            return ok(pageResourceIssueRepo.findByCheckIdOrderByIdAsc(checkId).stream()
                    .filter(r -> id.equals(r.getMonitorId())).limit(5000).toList());
        }
        String since = (days != null && days > 0) ? ISO.format(Instant.now().minus(days, ChronoUnit.DAYS)) : null;
        String type = blank(issueType) ? null : issueType.toString().trim().toUpperCase();
        int cap = Math.max(1, Math.min(limit, 5000));
        return ok(pageResourceIssueRepo.findFiltered(id, type, since, cap));
    }

    @PostMapping("/page/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerPage(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return pageMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            // H1c: per-monitör cooldown — sayfa kontrolü (main + N kaynak) pahalıdır; art arda tetik request-thread'i tüketmesin.
            long nowMs = System.currentTimeMillis();
            long cooldownMs = appSettings.getInt("site.monitor.page.manual-cooldown-seconds", 20) * 1000L;
            Long prev = pageManualTriggerAt.get(id);
            if (prev != null && nowMs - prev < cooldownMs) {
                return ResponseEntity.status(429).body(Map.<String, Object>of("success", false,
                        "error", "Bu monitör için çok sık manuel kontrol; " + (cooldownMs / 1000) + " sn bekleyin."));
            }
            pageManualTriggerAt.put(id, nowMs);
            Map<String, Object> pageResult = schedulerService.triggerPageCheck(m);   // tam kontrol + persist
            auditService.recordAction("MONITOR_TRIGGER", session, "PAGE_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // Elle değerlendirme (manual=true — 2026-09-29: alarm AÇMAZ, yalnız kapanış uzlaştırması) aynı sonuçla
            // yapılır; ayrı bir kontrol koşulmaz (sentetikte triggerScriptedCheckAsync içinde — ikinci k6 koşumu YOK).
            schedulerService.evaluatePageNow(m, pageResult);   // AYNI sonuç — ikinci TAM TARAMA yok
            return ok(enrichPage(m, pageCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_PAGE_DOWN)
                            .or(() -> alertEventRepo.findOpenAlert(m.getUrl(), EscalationService.TYPE_PAGE_INTEGRITY)).orElse(null)));
        }).orElse(notFound("Sayfa monitörü bulunamadı"));
    }

    /** Ad-hoc sayfa testi — kaydetmeden, formdaki url ile tek SINGLE_PAGE bütünlük kontrolü. */
    @PostMapping("/page/test")
    public ResponseEntity<Map<String, Object>> testPage(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        String url = body.get("url") != null ? MonitorUrls.normalize(body.get("url").toString()) : "";
        if (url.isEmpty()) return badRequest("url zorunlu");
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        int timeoutMs = clampTimeoutMs(body.get("timeoutMs"), 4000);   // N3: test ucu da tavanlı
        com.sitemonitor.service.ProxyPolicyService.Decision ppd = proxyDecision(url, body.get("useProxy"));
        auditService.recordAction("MONITOR_TEST", session, "PAGE_MONITOR", "test",
                AuditDetail.of("url", AuditDetail.safeTarget(url), "via", ppd.via()), null);
        com.sitemonitor.service.PageCheckerService.PageCheckResult r = pageChecker.test(url, timeoutMs, ppd.viaProxy());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("via",                 ppd.via());
        out.put("proxy_source",        ppd.source());
        out.put("status",              r.status());
        out.put("main_reachable",      r.mainReachable());
        out.put("http_status",         r.httpStatus());
        out.put("response_ms",         r.responseMs());
        out.put("total_resources",     r.totalResources());
        out.put("broken_resources",    r.brokenResources());
        out.put("timeout_count",       r.timeoutResources());
        out.put("mixed_content_count", r.mixedContentCount());
        out.put("error",               r.error());
        List<Map<String, Object>> issues = new ArrayList<>();
        for (var i : r.issues()) {
            Map<String, Object> im = new LinkedHashMap<>();
            im.put("resource_url", i.resourceUrl()); im.put("resource_type", i.resourceType());
            im.put("issue_type", i.issueType()); im.put("first_party", i.firstParty());
            im.put("http_status", i.httpStatus()); im.put("duration_ms", i.durationMs());
            issues.add(im);
        }
        out.put("issues", issues);
        return ok(out);
    }

    @GetMapping("/page/{id}/response-series")
    public ResponseEntity<Map<String, Object>> pageResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageMonitor mon = pageMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa monitörü bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR (H3): başka takımın serisi okunamaz
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        // Seri değeri = kırık kaynak sayısı (buildResponseSeries yeniden kullanılır; frontend "kırık kaynak" etiketler).
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                pageCheckRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));
        putSeriesMarks(out, session, MonitorHistoryService.PAGE, mon.getId(), mon.getUrl(),
                Set.of(EscalationService.TYPE_PAGE_DOWN, EscalationService.TYPE_PAGE_INTEGRITY),
                ownerCtx(mon.getId(), mon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }


    // ── Sayfa Hızı (Page Speed) Monitors ─────────────────────────────────────
    //
    // Snapshot alanları: MON_FIELDS ortak alanları KAPSAMAZ (bu türe özgü eşikler/gelişmiş alanlar var).
    // basicAuthPassEnc ve customHeadersEnc listede BİLİNÇLİ duruyor: AuditDiff.isSensitive onları
    // maskeliyor (SecretMask "_pass_"/"cipher" segmentleri), böylece geçmişte "parola değişti" görünür
    // ama DEĞERİ görünmez. Listeden çıkarmak değişikliği tamamen görünmez yapardı.
    private static final String[] PAGESPEED_FIELDS = {
            "name", "url", "active", "teamId", "groupName", "intervalSeconds", "timeoutMs",
            "maxLoadMs", "maxTtfbMs", "maxPageKb", "maxRequests",
            "userAgent", "sendDnt", "useProxy", "excludeTrackers", "trackerPatterns",
            "basicAuthUser", "basicAuthPassEnc", "customHeadersEnc", "resourceConcurrency",
            "confirmAttempts", "confirmIntervalSeconds", "recoveryChecks", "recoveryIntervalSeconds",
            "tags", "notifyEmail", "notifyWebhook", "nocNotify", "nocGroupIds",
            // 2026-11-14 (Sayfa Hızı zenginleştirme, madde 7): alarm seviyesi ve bildirim grubu değişiklik geçmişine / denetime
            // HİÇ girmiyordu (alan listesinde yoktu) — biri seviyeyi CRITICAL'e çekse geçmişte iz kalmıyordu.
            "alertLevel", "notificationGroupId",
            // Madde 11 / 12: tür bütçeleri ve asgari sayfa boyutu eşiği
            "maxJsKb", "maxImgKb", "maxFontKb", "maxThirdPartyKb", "minPageKb",
            // 2026-11-15 (Sayfa Hızı 2. sürüm madde 14): zamanlama penceresi / cron (sentetik izlemeyle aynı kolonlar)
            "scheduleMode", "cronExpression", "windowsJson", "blackoutJson", "skipHolidays", "skipDatesJson",
            // 2026-11-15 (Sayfa Hızı 2c, madde 10 / 13): genişletilmiş ölçüm + büyüme alarmı
            "extendedMeasurement", "growthBytesPct", "growthRequestsPct", "growthBytesBand" };

    @GetMapping("/pagespeed")
    public ResponseEntity<Map<String, Object>> listPageSpeed(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, com.sitemonitor.model.PageSpeedCheck> latest = pageSpeedCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(com.sitemonitor.model.PageSpeedCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        // IDOR: yalnız oturumun görüntüleyebildiği takımların izlemeleri (global admin → hepsi).
        List<com.sitemonitor.model.PageSpeedMonitor> monitors = pageSpeedMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Set<String> urls = monitors.stream().map(com.sitemonitor.model.PageSpeedMonitor::getUrl).collect(Collectors.toSet());
        Map<String, AlertEvent> down = openAlarmsByDomain(urls, EscalationService.TYPE_PAGESPEED_DOWN);
        Map<String, AlertEvent> slow = openAlarmsByDomain(urls, EscalationService.TYPE_PAGESPEED_SLOW);
        boolean admin = SessionScope.isGlobalAdmin(session);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichPageSpeed(m, latest.get(m.getId()), teams,
                        down.getOrDefault(m.getUrl(), slow.get(m.getUrl())), admin)).toList();
        // can_diagnose (2026-10-05, Sayfa Hızı uçtan uca tanılaması): can_check + diagnostics.run/execute
        return ok(withDiagnoseFlag(session, result));
    }

    @PostMapping("/pagespeed")
    public ResponseEntity<Map<String, Object>> createPageSpeed(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("url"))) return badRequest("url zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.PageSpeedMonitor());
        requirePageSpeedBudgets(body, null);   // tür bütçeleri + asgari boyut (2026-11-14): 400 alan hatası, yan etkiden ÖNCE
        requirePageSpeedGrowth(body, null);    // büyüme alarmı (2026-11-15): 400 alan hatası, yan etkiden ÖNCE
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec psSched = pageSpeedScheduleOrThrow(body, null);   // madde 14: 400, yan etkiden ÖNCE
        String url = MonitorUrls.normalize(body.get("url").toString());   // şemasız girdiye https:// eklenir
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        if (pageSpeedMonitorRepo.existsDuplicate(url, teamId, null))
            return badRequest("Bu URL bu takımda zaten hız açısından izleniyor; mükerrer izleme oluşturulamaz.");
        String now = ISO.format(Instant.now());
        com.sitemonitor.model.PageSpeedMonitor m = new com.sitemonitor.model.PageSpeedMonitor();
        m.setName(blank(body.get("name")) ? url : body.get("name").toString());
        m.setUrl(url);
        m.setTeamId(teamId);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        // Genişletilmiş ölçüm (2026-11-15, madde 10): YENİ izleme varsayılan AÇIK doğar; gövde açıkça false derse kapalı
        // (Kopyala klasik kaynağın kipini taşır). Mevcut izlemelere dokunulmaz (null = kapalı).
        m.setExtendedMeasurement(true);
        applyPageSpeedFields(m, body, session);
        if (psSched != null) applyPageSpeedSchedule(psSched, m);   // madde 14: kolonlar + etkin aralık
        m.setGrowthSince(now);   // büyüme referansı bu tanımla başlar (inceleme 2026-11-15)
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        com.sitemonitor.model.PageSpeedMonitor saved = pageSpeedMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "PAGESPEED_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.PAGESPEED, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, PAGESPEED_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.PAGESPEED, saved.getId(), saved.getName(),
                saved.getUrl(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichPageSpeed(saved, null, teamNameMap(), null, SessionScope.isGlobalAdmin(session)));
    }

    @PutMapping("/pagespeed/{id}")
    public ResponseEntity<Map<String, Object>> updatePageSpeed(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        Map<String, Object> _before = pageSpeedMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, PAGESPEED_FIELDS)).orElse(null);
        return pageSpeedMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            requirePageSpeedBudgets(body, m);   // tür bütçeleri + asgari boyut (2026-11-14): alarm kapatma / kayıttan ÖNCE
            requirePageSpeedGrowth(body, m);    // büyüme alarmı (2026-11-15): alarm kapatma / kayıttan ÖNCE
            // Madde 14: zamanlama doğrulaması da alarm kapatma / kayıttan ÖNCE; plan sıfırlama kararı için önceki tanım
            com.sitemonitor.service.dbquery.DbQuerySchedule.Spec psSched = pageSpeedScheduleOrThrow(body, m);
            com.sitemonitor.model.PageSpeedMonitor psBefore = pageSpeedScheduleCopy(m);
            // Ölçüm tanımı + kip DEĞİŞİMDEN ÖNCE (inceleme 2026-11-15): büyüme referansı ve dinamik yük tabanı bunlara bağlı
            List<Object> psGrowthDefBefore = pageSpeedGrowthDefinition(m);
            boolean psExtBefore = Boolean.TRUE.equals(m.getExtendedMeasurement());
            if (body.get("name") != null) m.setName((String) body.get("name"));
            if (body.get("url")  != null) {
                String u = MonitorUrls.normalize(body.get("url").toString());
                if (!MonitorUrls.isCheckable(u)) return badRequest(INVALID_URL_MSG);
                m.setUrl(u);
            }
            if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("teamId"))    m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getUrl(), Set.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW), ownerCtx(m.getId(), m.getTeamId(), null));
            if (body.get("active") instanceof Boolean b) m.setActive(b);
            applyPageSpeedFields(m, body, session);
            if (psSched != null) applyPageSpeedSchedule(psSched, m, psBefore);   // madde 14 (aynı CRON planı: etkin aralık korunur)
            m.setUpdatedAt(ISO.format(Instant.now()));
            // Referans sıfırlama KAYITTAN ÖNCE (ayrı, hedefli yazım): yazım düşerse kayıt da yapılmaz (500, tutarlı); kayıt düşerse
            // gereksiz bir sıfırlama kalır (temkinli taraf) — tersi "kaydedildi ama eski referansla sahte büyüme alarmı" olurdu
            pageSpeedResetGrowthIfChanged(m.getId(), psGrowthDefBefore, m);
            com.sitemonitor.model.PageSpeedMonitor saved = pageSpeedMonitorRepo.save(m);
            boolean psReplanned = pageSpeedReplanIfChanged(psBefore, saved);   // madde 14: önce ya da sonra zamanlamalıysa plan sıfırlanır
            boolean psUrlChanged = _before != null && _before.get("url") != null && !_before.get("url").toString().equals(saved.getUrl());
            // Ölçüm kipi de yük süresinin DÜZEYİNİ değiştirir (genişletilmiş = CSS içi kaynaklar + ertelenen görseller): kip
            // değişince dinamik yük tabanının eski örnekleri yeni düzeye karışmasın — URL değişimiyle aynı (inceleme 2026-11-15)
            boolean psModeChanged = psExtBefore != Boolean.TRUE.equals(saved.getExtendedMeasurement());
            if (baselineConfigService != null && (psUrlChanged || psModeChanged))   // taban çizgisi hedefi değişti → eski örnekler karışmasın
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, saved.getId());
            auditService.recordAction("MONITOR_UPDATE", session, "PAGESPEED_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, PAGESPEED_FIELDS)));
            var changeRow = monitorHistory.record(MonitorHistoryService.PAGESPEED, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, PAGESPEED_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.PAGESPEED, saved.getUrl(), session);
            Map<String, Object> row = enrichPageSpeed(saved, pageSpeedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    openPageSpeedAlarm(saved.getUrl()), SessionScope.isGlobalAdmin(session));
            if (psReplanned) row.put("next_run_at", null);   // plan sıfırlandı: varlıktaki eski plan gösterilmez
            return ok(row);
        }).orElse(notFound("Sayfa hızı izlemesi bulunamadı"));
    }

    /** ÜÇ tablo (kaynak kırılımı → ölçüm serisi → monitör) TEK tx'te siliniyor: metotta
     *  @Transactional yokken üçü ayrı ayrı commit ediyordu ve pagespeed_checks 180 gün saklandığı
     *  için ikinci silme lock/statement timeout'a düşerse kaynak kırılımı ZATEN kalıcı gitmiş,
     *  monitör hâlâ duruyor ve kullanıcı 500 alıyordu. Ters sırada ise öksüz keep_reason='LATEST'
     *  satırları retention'ın yaş kuralı dışında kalıp sonsuza kadar birikiyordu.
     *  Desen kalıcı envanter silmesinde de (PermanentDeletionService) uygulanıyor. */
    @org.springframework.transaction.annotation.Transactional
    @DeleteMapping("/pagespeed/{id}")
    public ResponseEntity<Map<String, Object>> deletePageSpeed(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> _before = pageSpeedMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, PAGESPEED_FIELDS)).orElse(null);
        return pageSpeedMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            escalationService.resolveOpenAlertsSilently(m.getUrl(),
                    Set.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW),
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            // Ölçüm serisi ve kaynak kırılımı da gider — yoksa aynı id yeniden kullanıldığında
            // yeni izlemeye eski izlemenin geçmişi yapışırdı.
            pageSpeedResourceRepo.deleteByMonitorId(m.getId());
            pageSpeedCheckRepo.deleteByMonitorId(m.getId());
            pageSpeedMonitorRepo.delete(m);
            if (baselineConfigService != null)
                baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.PAGESPEED, id);   // taban çizgisi config + örnekler
            auditService.recordAction("MONITOR_DELETE", session, "PAGESPEED_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.PAGESPEED, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, PAGESPEED_FIELDS), null, session);
            activityLog.recordLifecycle(ActivityLogService.PAGESPEED, m.getId(), m.getName(),
                    m.getUrl(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Sayfa hızı izlemesi bulunamadı"));
    }

    @GetMapping("/pagespeed/{id}/history")
    public ResponseEntity<?> pageSpeedHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var src = new CheckHistoryService.Source<com.sitemonitor.model.PageSpeedCheck>() {
            public org.springframework.data.domain.Page<com.sitemonitor.model.PageSpeedCheck> page(
                    String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? pageSpeedCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p)
                            : pageSpeedCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return pageSpeedCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return pageSpeedCheckRepo.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return pageSpeedCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return pageSpeedCheckRepo.historyBounds(id); }
        };
        // "Hata" filtresi ok=false demektir: eşik aşımı (SLOW) BURAYA GİRMEZ — o bir kesinti değil,
        // ayrı bir kolonda (breached_metrics) taşınır.
        return runHistory(session, mon.getTeamId(), src, "pagespeed",
                mon.getUrl(), Set.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW),
                from, to, days, status, page, size, format, "pagespeed-history-" + id, List.of(
                new CsvColumn<>("checked_at", com.sitemonitor.model.PageSpeedCheck::getCheckedAt),
                new CsvColumn<>("ok", com.sitemonitor.model.PageSpeedCheck::getOk),
                new CsvColumn<>("http_status", com.sitemonitor.model.PageSpeedCheck::getStatusCode),
                new CsvColumn<>("ttfb_ms", com.sitemonitor.model.PageSpeedCheck::getTtfbMs),
                new CsvColumn<>("response_ms", com.sitemonitor.model.PageSpeedCheck::getResponseMs),
                new CsvColumn<>("total_bytes", com.sitemonitor.model.PageSpeedCheck::getTotalBytes),
                new CsvColumn<>("request_count", com.sitemonitor.model.PageSpeedCheck::getRequestCount),
                new CsvColumn<>("failed_count", com.sitemonitor.model.PageSpeedCheck::getFailedCount),
                new CsvColumn<>("bytes_truncated", com.sitemonitor.model.PageSpeedCheck::getBytesTruncated),
                new CsvColumn<>("breached_metrics", com.sitemonitor.model.PageSpeedCheck::getBreachedMetrics),
                // İhlal delili: hangi eşik neydi, ölçülen neydi — dışa aktarımda da taşınmalı,
                // yoksa CSV'ye bakan kişi "eşik aşıldı"nın sebebini yine göremez.
                new CsvColumn<>("breach_detail", com.sitemonitor.model.PageSpeedCheck::getBreachDetail),
                new CsvColumn<>("dns_ms", com.sitemonitor.model.PageSpeedCheck::getDnsMs),
                new CsvColumn<>("connect_ms", com.sitemonitor.model.PageSpeedCheck::getConnectMs),
                new CsvColumn<>("tls_ms", com.sitemonitor.model.PageSpeedCheck::getTlsMs),
                new CsvColumn<>("server_ms", com.sitemonitor.model.PageSpeedCheck::getServerMs),
                new CsvColumn<>("error", com.sitemonitor.model.PageSpeedCheck::getErrorMessage),
                // 2026-11-14 (Sayfa Hızı zenginleştirme, madde 4 / 8 / 9): kısmi ölçüm bayrakları, gizli kalan ölçüler, tür kırılımı.
                // Boş hücre = bilinmiyor (eski satır), 0 değil.
                new CsvColumn<>("capped", com.sitemonitor.model.PageSpeedCheck::getCapped),
                new CsvColumn<>("time_truncated", com.sitemonitor.model.PageSpeedCheck::getTimeTruncated),
                new CsvColumn<>("html_ms", com.sitemonitor.model.PageSpeedCheck::getHtmlMs),
                new CsvColumn<>("skipped_lazy", com.sitemonitor.model.PageSpeedCheck::getSkippedLazy),
                new CsvColumn<>("html_bytes", com.sitemonitor.model.PageSpeedCheck::getHtmlBytes),
                new CsvColumn<>("js_bytes", com.sitemonitor.model.PageSpeedCheck::getJsBytes),
                new CsvColumn<>("js_count", com.sitemonitor.model.PageSpeedCheck::getJsCount),
                new CsvColumn<>("css_bytes", com.sitemonitor.model.PageSpeedCheck::getCssBytes),
                new CsvColumn<>("css_count", com.sitemonitor.model.PageSpeedCheck::getCssCount),
                new CsvColumn<>("img_bytes", com.sitemonitor.model.PageSpeedCheck::getImgBytes),
                new CsvColumn<>("img_count", com.sitemonitor.model.PageSpeedCheck::getImgCount),
                new CsvColumn<>("font_bytes", com.sitemonitor.model.PageSpeedCheck::getFontBytes),
                new CsvColumn<>("font_count", com.sitemonitor.model.PageSpeedCheck::getFontCount),
                new CsvColumn<>("other_bytes", com.sitemonitor.model.PageSpeedCheck::getOtherBytes),
                new CsvColumn<>("other_count", com.sitemonitor.model.PageSpeedCheck::getOtherCount),
                new CsvColumn<>("first_party_bytes", com.sitemonitor.model.PageSpeedCheck::getFirstPartyBytes),
                new CsvColumn<>("third_party_bytes", com.sitemonitor.model.PageSpeedCheck::getThirdPartyBytes),
                new CsvColumn<>("undecided_metrics", com.sitemonitor.model.PageSpeedCheck::getUndecidedMetrics),
                new CsvColumn<>("download_ms", com.sitemonitor.model.PageSpeedCheck::getDownloadMs),
                // 2026-11-15 (Sayfa Hızı 2c): ölçüm kipi ve türü — boş = klasik kip / zamanlanmış
                new CsvColumn<>("extended", com.sitemonitor.model.PageSpeedCheck::getExtended),
                new CsvColumn<>("manual", com.sitemonitor.model.PageSpeedCheck::getManual),
                new CsvColumn<>("recheck", com.sitemonitor.model.PageSpeedCheck::getRecheck)), response);
    }

    @PostMapping("/pagespeed/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerPageSpeed(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return pageSpeedMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            // Per-monitör cooldown: bir ölçüm ana sayfa + onlarca kaynak isteği demek; art arda tetik
            // request-thread'lerini tüketir (sayfa bütünlüğündeki H1c ile aynı gerekçe).
            long nowMs = System.currentTimeMillis();
            long cooldownMs = appSettings.getInt("site.monitor.pagespeed.manual-cooldown-seconds", 30) * 1000L;
            Long prev = pageSpeedManualTriggerAt.get(id);
            if (prev != null && nowMs - prev < cooldownMs) {
                return ResponseEntity.status(429).body(Map.<String, Object>of("success", false,
                        "error", "Bu izleme için çok sık manuel ölçüm; " + (cooldownMs / 1000) + " sn bekleyin."));
            }
            pageSpeedManualTriggerAt.put(id, nowMs);
            Map<String, Object> speedResult = schedulerService.triggerPageSpeedCheck(m);   // tam ölçüm + persist
            auditService.recordAction("MONITOR_TRIGGER", session, "PAGESPEED_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // Elle değerlendirme (manual=true — 2026-09-29: alarm AÇMAZ, yalnız kapanış uzlaştırması) aynı sonuçla
            // yapılır; ayrı bir kontrol koşulmaz (sentetikte triggerScriptedCheckAsync içinde — ikinci k6 koşumu YOK).
            schedulerService.evaluatePageSpeedNow(m, speedResult);   // AYNI sonuç — ikinci ölçüm yok
            return ok(enrichPageSpeed(m, pageSpeedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    teamNameMap(), openPageSpeedAlarm(m.getUrl()), SessionScope.isGlobalAdmin(session)));
        }).orElse(notFound("Sayfa hızı izlemesi bulunamadı"));
    }

    /** Kaydetmeden canlı deneme — formdaki değerlerle tek ölçüm; DB'ye hiçbir şey yazmaz. */
    @PostMapping("/pagespeed/test")
    public ResponseEntity<Map<String, Object>> testPageSpeed(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        String url = body.get("url") != null ? MonitorUrls.normalize(body.get("url").toString()) : "";
        if (url.isEmpty()) return badRequest("url zorunlu");
        if (!MonitorUrls.isCheckable(url)) return badRequest(INVALID_URL_MSG);
        // OTURUM BAZLI bekleme. Kayıtlı ölçümün ("/pagespeed/{id}/check") cooldown'u var ama bu ucun
        // yoktu — oysa AYNI işi yapıyor: ana sayfa + yüzlerce alt kaynak GET'i, gövdeler dahil (kardeş
        // "/page/test" yalnız HEAD attığı için ucuz, bu değil). Tek pod 100 eşzamanlı kullanıcıya
        // hizmet ediyor; "Şimdi Dene"ye üst üste basmak istek thread'lerini ve bant genişliğini
        // tüketebiliyordu. Anahtar oturumun KENDİSİNDE tutulur: harita yok → sızıntı da yok.
        long nowMs = System.currentTimeMillis();
        // Kayitli olcumun 30 sn'sinden AYRI ve daha kisa: burasi form doldururken kullaniliyor,
        // kullanici URL'i duzeltip tekrar denemek istiyor. 10 sn ust uste tiklamayi keser ama
        // mesru kullanimi engellemez.
        long testCooldownMs = appSettings.getInt("site.monitor.pagespeed.test-cooldown-seconds", 10) * 1000L;
        Object prevTest = session.getAttribute(PAGESPEED_TEST_AT);
        if (prevTest instanceof Long p && nowMs - p < testCooldownMs) {
            return ResponseEntity.status(429).body(Map.<String, Object>of("success", false,
                    "error", "Çok sık deneme; " + (testCooldownMs / 1000) + " sn bekleyin."));
        }
        session.setAttribute(PAGESPEED_TEST_AT, nowMs);
        com.sitemonitor.model.PageSpeedMonitor draft = new com.sitemonitor.model.PageSpeedMonitor();
        draft.setUrl(url);
        applyPageSpeedFields(draft, body, session);
        // Denemede eşik DEĞERLENDİRİLMEZ (checker null eşikle çağrılır) — kullanıcı önce ham ölçümü görsün,
        // eşiği ona bakarak koysun.
        auditService.recordAction("MONITOR_TEST", session, "PAGESPEED_MONITOR", "test",
                AuditDetail.of("url", AuditDetail.safeTarget(url)), null);
        com.sitemonitor.service.ProxyPolicyService.Decision psd = proxyPolicy == null
                ? com.sitemonitor.service.ProxyPolicyService.Decision.direct("none")
                : proxyPolicy.decide(url, com.sitemonitor.service.ProxyPolicyService.normalizeModeDefaultOff(draft.getUseProxy()));
        PageSpeedCheckerService.Result r = pageSpeedChecker.test(draft);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("via",            psd.via());
        out.put("proxy_source",   psd.source());
        out.put("status",         r.status());
        out.put("reachable",      r.reachable());
        out.put("http_status",    r.statusCode());
        out.put("ttfb_ms",        r.serverTtfbMs());   // sunucu fazı (inceleme B2); null = ölçülemedi
        out.put("html_ms",        r.htmlMs());
        out.put("download_ms",    r.downloadMs());
        out.put("response_ms",    r.totalMs());
        out.put("total_bytes",    r.totalBytes());
        out.put("request_count",  r.requestCount());
        out.put("failed_count",   r.failedCount());
        out.put("capped",         r.capped());
        out.put("bytes_truncated", r.bytesTruncated());
        // 2026-11-14: süre tavanı, faz kırılımı (bilgi), atlanan lazy kaynak ve tür kırılımı — deneme sonucu da tam görünsün
        out.put("time_truncated", r.timeTruncated());
        out.put("skipped_lazy",   r.skippedLazy());
        out.put("dns_ms",         r.phases() == null ? null : r.phases().dnsMs());
        out.put("connect_ms",     r.phases() == null ? null : r.phases().connectMs());
        out.put("tls_ms",         r.phases() == null ? null : r.phases().tlsMs());
        out.put("server_ms",      r.phases() == null ? null : r.phases().serverMs());
        putBreakdown(out, r.breakdown());
        out.put("extended",       r.extended());   // 2026-11-15: deneme genişletilmiş kipte mi ölçüldü
        out.put("error",          r.error());
        List<Map<String, Object>> rows = new ArrayList<>();
        List<PageSpeedCheckerService.Measured> heavy = new ArrayList<>(r.resources());
        heavy.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
        for (PageSpeedCheckerService.Measured x : heavy.subList(0, Math.min(heavy.size(), 25))) {
            rows.add(measuredToMap(x));
        }
        out.put("resources", rows);
        return ok(out);
    }

    /**
     * Kaynak kırılımı: son ölçüm (LATEST) ya da bir eşik-ihlali anının donmuş delili (checkId ile).
     * Ayrıca hangi ihlal anlarının delili olduğu listelenir ki arayüz "o güne bak" diyebilsin.
     */
    @GetMapping("/pagespeed/{id}/resources")
    public ResponseEntity<Map<String, Object>> pageSpeedResources(@PathVariable Long id,
            @RequestParam(required = false) Long checkId,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String type, @RequestParam(required = false) String party,
            @RequestParam(defaultValue = "false") boolean failed, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR: başka takımın kırılımı okunamaz
        if (deny != null) return deny;
        // Sunucu tarafı sayfalama (2026-11-14, madde 6): 50 satır tavanı kalktı. Eski istemci (page yok) ilk sayfayı `limit`
        // boyunda alır — davranışı aynı. Sorgu izleme kimliğiyle sınırlı: başka izlemenin checkId'siyle satır / sayı sızmaz.
        int pageSize = Math.max(1, Math.min(size != null ? size : limit, PAGESPEED_RES_PAGE_MAX));
        int pageNo = Math.max(0, page == null ? 0 : page);
        ResFilter flt = ResFilter.of(type, party, failed);
        org.springframework.data.domain.Pageable pg = PageRequest.of(pageNo, pageSize);
        var p = checkId != null
                ? pageSpeedResourceRepo.checkPage(id, checkId, flt.allTypes(), flt.types(), flt.party(), flt.failed(), pg)
                : pageSpeedResourceRepo.latestPage(id, flt.allTypes(), flt.types(), flt.party(), flt.failed(), pg);
        // Kirpma GORUNUR olmali: süzgeçsiz toplam (kırılımdaki tüm kaynaklar) + süzgeçli toplam ayrı ayrı döner.
        long total = checkId != null
                ? pageSpeedResourceRepo.countByMonitorIdAndCheckId(id, checkId)
                : pageSpeedResourceRepo.countByMonitorIdAndKeepReason(id, com.sitemonitor.model.PageSpeedResource.KEEP_LATEST);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resources", p.getContent().stream().filter(r -> id.equals(r.getMonitorId())).map(this::resourceToMap).toList());
        out.put("total", total);
        out.put("filtered_total", p.getTotalElements());
        out.put("page", p.getNumber());
        out.put("size", pageSize);
        out.put("facets", resourceFacets(checkId != null ? pageSpeedResourceRepo.checkFacets(id, checkId)
                : pageSpeedResourceRepo.latestFacets(id)));
        out.put("breaches", pageSpeedBreachList(id));
        return ok(out);
    }

    /**
     * Şelale (2026-11-15, Sayfa Hızı 2. sürüm madde 16 / 17): bir ölçümün (varsayılan son ölçüm; {@code checkId} ile bir ihlal
     * anı) ana HTML fazları ve kaynakları, isteğin ATILDIĞI ana göre sıralı, en çok {@value #PAGESPEED_WATERFALL_MAX} satır
     * ({@code truncated}). Kapı kaynak listesiyle aynı ({@code monitoring.read/view} + izlemeyi görme). Kaynakların
     * {@code start_ms}'i bu sürümden önce yazılmamıştır → {@code has_start: false} (arayüz şelale çizmez, söyler).
     * {@code check}: ölçüm satırı silinmişse (saklama) null — fazlar bilinmiyor.
     */
    @GetMapping("/pagespeed/{id}/waterfall")
    public ResponseEntity<Map<String, Object>> pageSpeedWaterfall(@PathVariable Long id,
            @RequestParam(required = false) Long checkId, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        Long target = checkId != null ? checkId : pageSpeedResourceRepo.latestCheckId(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("check_id", target);
        if (target == null) {
            out.put("check", null);
            out.put("resources", List.of());
            out.put("total", 0);
            out.put("truncated", false);
            out.put("has_start", false);
            out.put("breaches", pageSpeedBreachList(id));
            return ok(out);
        }
        List<com.sitemonitor.model.PageSpeedResource> rows =
                pageSpeedResourceRepo.waterfall(id, target, PAGESPEED_WATERFALL_MAX + 1);
        boolean truncated = rows.size() > PAGESPEED_WATERFALL_MAX;
        if (truncated) rows = rows.subList(0, PAGESPEED_WATERFALL_MAX);
        com.sitemonitor.model.PageSpeedCheck c = pageSpeedCheckRepo.findById(target)
                .filter(x -> id.equals(x.getMonitorId())).orElse(null);
        if (c == null) {
            out.put("check", null);
        } else {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("checked_at", c.getCheckedAt());
            cm.put("ttfb_ms", c.getTtfbMs());
            cm.put("html_ms", c.getHtmlMs());
            cm.put("download_ms", c.getDownloadMs());
            cm.put("response_ms", c.getResponseMs());
            cm.put("dns_ms", c.getDnsMs());
            cm.put("connect_ms", c.getConnectMs());
            cm.put("tls_ms", c.getTlsMs());
            cm.put("server_ms", c.getServerMs());
            cm.put("total_bytes", c.getTotalBytes());
            cm.put("html_bytes", c.getHtmlBytes());
            cm.put("request_count", c.getRequestCount());
            cm.put("failed_count", c.getFailedCount());
            cm.put("time_truncated", c.getTimeTruncated());
            // Alt sınır bayraklarının üçü de (inceleme 2026-11-15): kaynak tavanı ve bayt tavanı da ölçümü kısmi yapar
            cm.put("capped", c.getCapped());
            cm.put("bytes_truncated", c.getBytesTruncated());
            // Ölçüm kipi (2026-11-15): kipleri farklı iki ölçümün toplamları karşılaştırılamaz (arayüz yön göstermez)
            cm.put("extended", Boolean.TRUE.equals(c.getExtended()));
            out.put("check", cm);
        }
        out.put("resources", rows.stream().filter(r -> id.equals(r.getMonitorId())).map(this::resourceToMap).toList());
        out.put("total", pageSpeedResourceRepo.countByMonitorIdAndCheckId(id, target));
        out.put("truncated", truncated);
        out.put("has_start", rows.stream().anyMatch(r -> r.getStartMs() != null));
        // İhlal anları (seçici) — şelale sekmesi bunun için ağır kaynak listesi ucunu (sayfa + iki sayım + süzgeç sayaçları)
        // ayrıca çağırmasın: tek sınırlı sorgu (inceleme 2026-11-17). Eski pod alanı göndermez → istemci eski uca düşer.
        out.put("breaches", pageSpeedBreachList(id));
        return ok(out);
    }

    /** İzlemenin donmuş ihlal anları (en yeniden eskiye, en çok 20): {@code [{check_id, checked_at}]}. */
    private List<Map<String, Object>> pageSpeedBreachList(Long id) {
        return pageSpeedResourceRepo.breachSnapshots(id, 20).stream()
                .map(a -> Map.<String, Object>of("check_id", a[0], "checked_at", a[1])).toList();
    }

    /** Şelalede dönen en çok kaynak (ölçümün kaynak tavanı ayarı 2000 varsayılan; tarayıcı çizimi bu sayıda akıcı kalır). */
    static final int PAGESPEED_WATERFALL_MAX = 2_000;

    /**
     * Seçili ölçümün (son ölçüm ya da bir ihlal anı) TÜM kaynakları CSV olarak (2026-11-14, madde 6) — 1000'lik sayfalarla
     * AKITILIR (bellekte tüm liste tutulmaz), satır sayısı ölçümün kendi kaynak tavanıyla sınırlı + {@value #PAGESPEED_RES_CSV_MAX}
     * güvenlik tavanı. Sütunlar hücre kaçışlı (formül nötr). {@code truncated}: o kaynağın bayt sayımı tavanda kesildi (≥).
     */
    @GetMapping("/pagespeed/{id}/resources/export")
    public ResponseEntity<?> pageSpeedResourcesCsv(@PathVariable Long id, @RequestParam(required = false) Long checkId,
            @RequestParam(required = false) String type, @RequestParam(required = false) String party,
            @RequestParam(defaultValue = "false") boolean failed,
            HttpSession session, jakarta.servlet.http.HttpServletResponse response) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        ResFilter flt = ResFilter.of(type, party, failed);
        // Son ölçüm seçiliyse kontrol kimliği BİR KEZ okunur ve o ölçüm sayfalanır (inceleme B5): LATEST üzerinde ofsetle
        // sayfalamak, araya giren yeni bir ölçümün (replaceLatest) satırlarını eskilerle karıştırıyordu.
        final Long snapshot = checkId != null ? checkId : pageSpeedResourceRepo.latestCheckId(id);
        try {
            response.setStatus(200);
            response.setContentType("text/csv;charset=UTF-8");
            response.setHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"pagespeed-resources-"
                    + id + (checkId != null ? "-" + checkId : "") + ".csv\"");
            java.io.Writer w = new java.io.OutputStreamWriter(response.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8);
            w.write(0xFEFF);
            w.write(com.sitemonitor.util.Csv.row("url", "type", "bytes", "truncated", "duration_ms", "http_status",
                    "third_party", "failed", "checked_at", "found_in"));
            int rows = 0;
            for (int pno = 0; rows < PAGESPEED_RES_CSV_MAX; pno++) {
                org.springframework.data.domain.Pageable pg = PageRequest.of(pno, 1000);
                if (snapshot == null) break;   // kırılım yok → yalnız başlık satırı
                var chunk = pageSpeedResourceRepo.checkPage(id, snapshot, flt.allTypes(), flt.types(), flt.party(), flt.failed(), pg)
                        .getContent();
                if (chunk.isEmpty()) break;
                for (com.sitemonitor.model.PageSpeedResource r : chunk) {
                    if (!id.equals(r.getMonitorId())) continue;
                    boolean f = r.getStatusCode() == null || r.getStatusCode() >= 400;
                    w.write(com.sitemonitor.util.Csv.row(r.getUrl(), r.getType(), r.getBytes(), Boolean.TRUE.equals(r.getTruncated()),
                            r.getDurationMs(), r.getStatusCode(), Boolean.TRUE.equals(r.getThirdParty()), f, r.getCheckedAt(),
                            r.getFoundIn()));
                    if (++rows >= PAGESPEED_RES_CSV_MAX) break;
                }
                if (chunk.size() < 1000) break;
            }
            w.flush();
            return null;   // yanıt yazıldı
        } catch (java.io.IOException e) {
            throw new RuntimeException("CSV yazımı başarısız", e);
        }
    }

    /** Kaynak listesinin sayfa boyutu tavanı (arayüz 25 / 50 / 100 seçer). */
    static final int PAGESPEED_RES_PAGE_MAX = 200;
    /** CSV güvenlik tavanı — kaynak tavanı ayarının en büyük değeri (10000) kadar. */
    static final int PAGESPEED_RES_CSV_MAX = 10_000;

    /** Kaynak süzgeci: tür kovası (all|js|css|img|font|other), taraf (all|first|third), yalnız alınamayan. */
    public record ResFilter(boolean allTypes, java.util.List<String> types, int party, boolean failed) {
        public static ResFilter of(String type, String party, boolean failed) {
            java.util.List<String> types = switch (type == null ? "" : type.toLowerCase(Locale.ROOT)) {
                case "js" -> java.util.List.of("JS");
                case "css" -> java.util.List.of("CSS");
                case "img" -> java.util.List.of("IMG", "FAVICON");
                case "font" -> java.util.List.of("FONT");
                case "other" -> java.util.List.of("IFRAME", "OTHER");
                default -> null;
            };
            int p = switch (party == null ? "" : party.toLowerCase(Locale.ROOT)) {
                case "first" -> 1;
                case "third" -> 2;
                default -> 0;
            };
            // IN listesi asla boş geçilmez (bazı sürücüler "IN ()" sözdizimini reddeder); tümü seçiliyken bayrak kısa devre yapar.
            return new ResFilter(types == null, types == null ? java.util.List.of("OTHER") : types, p, failed);
        }
    }

    /** Gruplu sayaçlar → {type: {js, css, img, font, other}, party: {first, third}, failed}. */
    private static Map<String, Object> resourceFacets(List<Object[]> rows) {
        Map<String, Long> types = new LinkedHashMap<>();
        for (String b : new String[]{"js", "css", "img", "font", "other"}) types.put(b, 0L);
        long first = 0, third = 0, failedN = 0;
        for (Object[] r : rows) {
            long n = r[3] instanceof Number x ? x.longValue() : 0L;
            String bucket = PageSpeedCheckerService.bucketOf(r[0] == null ? null : r[0].toString());
            types.merge(bucket, n, Long::sum);
            if (Boolean.TRUE.equals(r[1])) third += n; else first += n;
            if (r[2] instanceof Number fv && fv.intValue() == 1) failedN += n;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", types);
        out.put("party", Map.of("first", first, "third", third));
        out.put("failed", failedN);
        return out;
    }

    /**
     * Grafik serisi — {@code metric} ile hangi metriğin çizileceği seçilir.
     * Sunucu satırları TEK sorguda okur ve istenen kolonu projekte eder; metrik değiştirmek yeni bir
     * tablo taraması üretmez.
     */
    @GetMapping("/pagespeed/{id}/response-series")
    public ResponseEntity<Map<String, Object>> pageSpeedSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "load") String metric, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        int col = switch (metric == null ? "" : metric.toLowerCase(java.util.Locale.ROOT)) {
            case "ttfb" -> 2;
            case "size" -> 3;       // bayt → arayüz KB'ye çevirir
            case "requests" -> 4;
            default -> 1;           // load (toplam yükleme süresi)
        };
        // seriesRaw: [checkedAt, responseMs, ttfbMs, totalBytes, requestCount, ok]
        List<Object[]> raw = pageSpeedCheckRepo.seriesRaw(id, range[0], range[1], SERIES_RAW_CAP);
        List<Object[]> projected = new ArrayList<>(raw.size());
        for (Object[] r : raw) {
            // BAŞARISIZ ölçümün değeri seriye GİRMEZ (null geçilir, buildResponseSeries onu atlar).
            // Alınamayan bir sayfa 0 bayt / 0 istek olarak kaydediliyor; bunları çizmek grafiği
            // aşağı çekip "sayfa hafifledi" gibi okutur. Kesinti zaten AYRI kırmızı işaretle
            // gösteriliyor (üçüncü kolon ok bayrağı), yani bilgi kaybolmuyor — yalnız yanlış
            // yere, ortalamanın içine karışmıyor.
            boolean up = Boolean.TRUE.equals(r[5]);
            projected.add(new Object[]{ r[0], up ? r[col] : null, r[5] });
        }
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(projected, range[0], range[1], false));
        out.put("metric", metric);
        // Ölçüm kipi değişimleri (2026-11-15, madde 10): grafiğin olay katmanında NÖTR işaret — iki yanındaki toplamlar
        // karşılaştırılamaz. Yalnız sayfa alınabilen ölçümler arasında; bu izlemede hiç değişim yoksa boş liste.
        putSeriesMarks(out, session, MonitorHistoryService.PAGESPEED, mon.getId(), mon.getUrl(),
                Set.of(EscalationService.TYPE_PAGESPEED_DOWN, EscalationService.TYPE_PAGESPEED_SLOW),
                ownerCtx(mon.getId(), mon.getTeamId(), null), range[0], range[1], pageSpeedModeChanges(raw, 6, 5));
        return ok(out);
    }

    /**
     * Ölçüm kipi değişimleri (2026-11-15, Sayfa Hızı 2c): satırlar YENİDEN ESKİYE gelir ({@code [0]} = zaman); {@code extCol}
     * kip kolonu, {@code okCol} "sayfa alındı" kolonu. Eskiden yeniye yürünür, alınabilen ardışık iki ölçümün kipi farklıysa
     * {@code {at, event: "MODE", fields: ["extendedMeasurement"], extended}} — grafiğin olay katmanı biçimi. Kolonu olmayan satır
     * (eski test / sürüm) atlanır; en çok 100 işaret (en yeniler).
     */
    static List<Map<String, Object>> pageSpeedModeChanges(List<Object[]> rowsNewestFirst, int extCol, int okCol) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rowsNewestFirst == null) return out;
        Boolean prev = null;
        for (int i = rowsNewestFirst.size() - 1; i >= 0; i--) {
            Object[] r = rowsNewestFirst.get(i);
            if (r == null || r.length <= Math.max(extCol, okCol) || !Boolean.TRUE.equals(r[okCol])) continue;
            boolean ext = Boolean.TRUE.equals(r[extCol]);
            if (prev != null && prev != ext) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("at", r[0] == null ? null : r[0].toString());
                c.put("event", "MODE");
                c.put("fields", List.of("extendedMeasurement"));
                c.put("extended", ext);
                out.add(c);
            }
            prev = ext;
        }
        return out.size() > 100 ? new ArrayList<>(out.subList(out.size() - 100, out.size())) : out;
    }

    /**
     * Tür kırılımı zaman serisi (2026-11-14, madde 15): aralık genişliğine göre kovalanmış (dakika / 10 dk / saat / gün —
     * yanıt süresi grafiğiyle aynı kova kuralı) ORTALAMA bayt — html / js / css / img / font / other. Kovadaki hiçbir satırda
     * kırılım yoksa (eski satır, alınamayan sayfa) değerler null: grafik boşluk çizer, 0 değil. Yükleme yolu tek sorgu, tavanlı.
     */
    @GetMapping("/pagespeed/{id}/type-series")
    public ResponseEntity<Map<String, Object>> pageSpeedTypeSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.PageSpeedMonitor mon = pageSpeedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sayfa hızı izlemesi bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        int len = bucketKeyLen(range[0], range[1]);
        List<Object[]> raw = pageSpeedCheckRepo.typeSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP);
        // satırlar yeniden eskiye gelir → eskiden yeniye kovala
        java.util.TreeMap<String, long[]> sums = new java.util.TreeMap<>();   // [html, js, css, img, font, other, n]
        for (int i = raw.size() - 1; i >= 0; i--) {
            Object[] r = raw.get(i);
            String ts = r[0] == null ? null : r[0].toString();
            if (ts == null) continue;
            String key = ts.length() > len ? ts.substring(0, len) : ts;
            long[] acc = sums.computeIfAbsent(key, k -> new long[7]);
            if (!(r[1] instanceof Number)) continue;   // kırılım yok → yalnız kova var (boşluk)
            for (int c = 0; c < 6; c++) acc[c] += r[1 + c] instanceof Number n ? n.longValue() : 0L;
            acc[6]++;
        }
        List<Map<String, Object>> points = new ArrayList<>(sums.size());
        String[] names = {"html", "js", "css", "img", "font", "other"};
        sums.forEach((k, acc) -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("ts", bucketIso(k, len));
            for (int c = 0; c < 6; c++) p.put(names[c], acc[6] == 0 ? null : Math.round(acc[c] / (double) acc[6]));
            p.put("n", acc[6]);
            points.add(p);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("points", points);
        // Ölçüm kipi değişimleri (2026-11-15): grafik altında nötr not — toplamlar iki yanda karşılaştırılamaz
        out.put("mode_changes", pageSpeedModeChanges(raw, 7, 8));
        out.put("bucket_len", len);
        out.put("from", range[0]);
        out.put("to", range[1]);
        out.put("truncated", raw.size() >= SERIES_RAW_CAP);
        return ok(out);
    }

    /**
     * İzleme zaman aşımı tavanı: [1 sn, 120 sn] (prod kapısı 2026-09-25, Y-3). Keyword/HTTP/Port/Sayfa yazma
     * yollarında üst sınır yoktu: `timeoutMs=2147483647` + bağlantıyı kabul edip yanıt vermeyen hedef, sweep
     * iş parçacığını takıp TÜM takımların alarm hattını durduruyordu. Kardeş kural PageSpeed'deydi.
     * Kaydetmeden çalışan beş {@code /…/test} ucu da aynı tavanı kullanır (N3): istek iş parçacığında
     * senkron koştukları için sınırsız değer bir Tomcat iş parçacığını süresiz tutuyordu.
     */
    static int clampTimeoutMs(int v) { return Math.max(1000, Math.min(120_000, v)); }

    /** Gövdedeki {@code timeoutMs} → tavanlı değer; yoksa/sayı değilse {@code dflt}. */
    static int clampTimeoutMs(Object raw, int dflt) {
        return raw instanceof Number n ? clampTimeoutMs(n.intValue()) : dflt;
    }

    /**
     * Kaydetmeden çalışan HTTP / Keyword test uçları için OTURUM başına tek eşzamanlı istek
     * (prod kapısı 2026-09-25, N1). İki uç da istek iş parçacığında senkron koşar; aynı oturumdan
     * art arda gönderilen istekler (yavaş ya da akış yapan bir hedefe) Tomcat havuzunu (100) tüketip
     * tek pod'u herkese kapatabiliyordu. Anahtar istek bitince {@code finally} ile silinir — sızıntı yok.
     * Paket görünür: testler yuvayı dolu gösterebilsin.
     */
    static final java.util.Set<String> TEST_IN_FLIGHT = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static String testSlot(HttpSession session, String kind) { return session.getId() + "|" + kind; }

    private static ResponseEntity<Map<String, Object>> testBusy() {
        return ResponseEntity.status(429).body(Map.<String, Object>of("success", false,
                "error", "Bu oturumda bir test zaten sürüyor — bitmesini bekleyin."));
    }

    /** Ortak: sayfa hızına özgü alanları clamp'li uygular. Şifreli alanlar write-only desende yazılır. */
    private void applyPageSpeedFields(com.sitemonitor.model.PageSpeedMonitor m, Map<String, Object> body, HttpSession session) {
        // Aralık tabanı SUNUCUDA da uygulanır: form atlanabilir, uç atlanamaz.
        if (body.get("intervalSeconds") instanceof Number n)
            m.setIntervalSeconds(com.sitemonitor.service.page.PageSpeedRules.clampInterval(n.intValue()));
        if (body.get("timeoutMs") instanceof Number n) m.setTimeoutMs(clampTimeoutMs(n.intValue()));

        // Eşikler: 4'ü de opsiyonel. Açıkça null gönderilirse eşik KALDIRILIR (kullanıcı vazgeçebilmeli).
        applyThreshold(body, "maxLoadMs",   m::setMaxLoadMs);
        applyThreshold(body, "maxTtfbMs",   m::setMaxTtfbMs);
        applyThreshold(body, "maxPageKb",   m::setMaxPageKb);
        applyThreshold(body, "maxRequests", m::setMaxRequests);
        // Tür bütçeleri + asgari boyut (2026-11-14, madde 11 / 12) — biçim requirePageSpeedBudgets'te doğrulandı; burada yalnız uygulanır.
        applyKbThreshold(body, "maxJsKb",         m::setMaxJsKb);
        applyKbThreshold(body, "maxImgKb",        m::setMaxImgKb);
        applyKbThreshold(body, "maxFontKb",       m::setMaxFontKb);
        applyKbThreshold(body, "maxThirdPartyKb", m::setMaxThirdPartyKb);
        applyKbThreshold(body, "minPageKb",       m::setMinPageKb);
        // Genişletilmiş ölçüm + büyüme alarmı (2026-11-15, madde 10 / 13) — biçim requirePageSpeedGrowth'ta doğrulandı
        // TRUE ya da null (inceleme 2026-11-15): kapalı kip 2c öncesi izlemelerle AYNI değerde (null) saklanır — eski bir
        // izlemenin ilk düzenlemesinde formun gönderdiği false geçmişe / denetime sahte "— → Hayır" satırı yazmasın
        if (body.get("extendedMeasurement") instanceof Boolean b) m.setExtendedMeasurement(b ? Boolean.TRUE : null);
        applyGrowthPct(body, "growthBytesPct",    m::setGrowthBytesPct);
        applyGrowthPct(body, "growthRequestsPct", m::setGrowthRequestsPct);
        if (body.containsKey("growthBytesBand")) m.setGrowthBytesBand(Boolean.TRUE.equals(body.get("growthBytesBand")) ? Boolean.TRUE : null);

        if (body.containsKey("userAgent")) m.setUserAgent(blank(body.get("userAgent")) ? null : body.get("userAgent").toString().trim());
        if (body.get("sendDnt") instanceof Boolean b) m.setSendDnt(b);
        // Vekil kipi (2026-09-21): anahtar yoksa dokunma (mevcut kayıt korunur); null/boş/bilinmeyen → OFF (varsayılan doğrudan)
        if (body.containsKey("useProxy")) m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeModeDefaultOff(body.get("useProxy")));
        if (body.get("excludeTrackers") instanceof Boolean b) m.setExcludeTrackers(b);
        if (body.containsKey("trackerPatterns")) m.setTrackerPatterns(blank(body.get("trackerPatterns")) ? null : body.get("trackerPatterns").toString());
        if (body.get("resourceConcurrency") instanceof Number n) m.setResourceConcurrency(Math.max(1, Math.min(20, n.intValue())));

        if (body.get("confirmAttempts") instanceof Number n)         m.setConfirmAttempts(clampAttempts(n.intValue()));
        if (body.get("confirmIntervalSeconds") instanceof Number n)  m.setConfirmIntervalSeconds(clampInterval(n.intValue()));
        if (body.get("recoveryChecks") instanceof Number n)          m.setRecoveryChecks(clampRecovery(n.intValue()));
        if (body.get("recoveryIntervalSeconds") instanceof Number n) m.setRecoveryIntervalSeconds(clampInterval(n.intValue()));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail") instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")  instanceof Boolean b) m.setNotifyWebhook(b);

        if (body.containsKey("basicAuthUser")) m.setBasicAuthUser(blank(body.get("basicAuthUser")) ? null : body.get("basicAuthUser").toString().trim());
        // Write-only sır deseni (scripted env emsali): alan hiç gelmediyse dokunma, BOŞ geldiyse mevcut
        // şifreli değeri KORU, dolu geldiyse şifreleyip değiştir. Aksi halde her form kaydı parolayı silerdi.
        if (body.containsKey("basicAuthPass") && !blank(body.get("basicAuthPass"))) {
            m.setBasicAuthPassEnc(secretCipher.encrypt(body.get("basicAuthPass").toString()));
        }
        // Kullanıcı adı temizlendiyse parola da anlamsız kalır — birlikte düşsünler.
        if (m.getBasicAuthUser() == null) m.setBasicAuthPassEnc(null);
        if (Boolean.TRUE.equals(body.get("clearBasicAuthPass"))) m.setBasicAuthPassEnc(null);

        // Özel başlıklar YALNIZ global admin: serbest başlık iç servislere yetki/SSRF yüzeyi açar.
        // Admin olmayan kullanıcının gönderdiği alan sessizce YOK SAYILIR (hata değil) — mevcut değer korunur,
        // böylece takım kullanıcısı formu kaydettiğinde admin'in koyduğu başlıklar silinmez.
        if (body.containsKey("customHeaders") && SessionScope.isGlobalAdmin(session)) {
            String raw = blank(body.get("customHeaders")) ? null : body.get("customHeaders").toString();
            m.setCustomHeadersEnc(raw == null ? null : secretCipher.encrypt(raw));
        }
    }

    /**
     * Büyüme referansının bağlı olduğu ÖLÇÜM TANIMI (inceleme 2026-11-15): URL, ölçüm kipi, izleyici hariç tutma + desenleri,
     * User-Agent, özel başlıklar, temel kimlik. Başlık / parola ŞİFRELİ değerle karşılaştırılır — form bunları yalnız yazılınca
     * gönderir; aynı değer yeniden yazılırsa referans (temkinli tarafta) sıfırlanır.
     */
    static List<Object> pageSpeedGrowthDefinition(com.sitemonitor.model.PageSpeedMonitor m) {
        if (m == null) return null;
        return java.util.Arrays.asList(m.getUrl(), Boolean.TRUE.equals(m.getExtendedMeasurement()),
                Boolean.TRUE.equals(m.getExcludeTrackers()), m.getTrackerPatterns(), m.getUserAgent(),
                m.getCustomHeadersEnc(), m.getBasicAuthUser(), m.getBasicAuthPassEnc());
    }

    /**
     * Ölçüm tanımı değiştiyse büyüme referansı "şimdi"den başlar (hedefli UPDATE — varlık kaydı bu kolonu yazmaz): eski
     * sayfanın / eski kipin ölçümleri yeni tanımın 7 günlük referansı olmaz, eşik ve bant yeni ölçümler birikene dek karar
     * vermez (D-7). Okunamayan önceki tanım (null) değişmiş sayılmaz.
     */
    private void pageSpeedResetGrowthIfChanged(Long id, List<Object> before, com.sitemonitor.model.PageSpeedMonitor after) {
        if (id == null || before == null || after == null) return;
        if (Objects.equals(before, pageSpeedGrowthDefinition(after))) return;
        pageSpeedMonitorRepo.updateGrowthSince(id, ISO.format(Instant.now()));
    }

    /** Büyüme yüzdesi: sayı (1–1000) → tam sayı, açık null / boş → kapalı, yoksa dokunma. Doğrulama {@link #requirePageSpeedGrowth}. */
    private static void applyGrowthPct(Map<String, Object> body, String key, java.util.function.Consumer<Integer> setter) {
        if (!body.containsKey(key)) return;
        Object v = body.get(key);
        if (v == null || (v instanceof String s && s.isBlank())) { setter.accept(null); return; }
        if (v instanceof Number n && n.doubleValue() >= com.sitemonitor.service.page.PageSpeedRules.GROWTH_PCT_MIN
                && n.doubleValue() <= com.sitemonitor.service.page.PageSpeedRules.GROWTH_PCT_MAX) setter.accept(n.intValue());
    }

    static final String[] PAGESPEED_GROWTH_FIELDS = {"growthBytesPct", "growthRequestsPct"};

    /**
     * Büyüme alarmı yüzdeleri (2026-11-15, madde 13): 1 ile 1000 arası TAM sayı ya da boş (kapalı). Gelmeyen ya da kayıtlı
     * değerle AYNI alan yeniden denetlenmez (eski kayıt düzenlenebilir kalır). {@code growthBytesBand} / {@code extendedMeasurement}
     * yalnız mantıksal kabul eder. Hata → 400 {@code VALIDATION_FAILED} + alan. Yan etkiden ÖNCE çağrılır.
     */
    static void requirePageSpeedGrowth(Map<String, Object> body, com.sitemonitor.model.PageSpeedMonitor stored) {
        if (body == null) return;
        for (String key : PAGESPEED_GROWTH_FIELDS) {
            if (!body.containsKey(key)) continue;
            Object v = body.get(key);
            if (v == null || (v instanceof String s && s.isBlank())) continue;
            Integer old = stored == null ? null
                    : "growthBytesPct".equals(key) ? stored.getGrowthBytesPct() : stored.getGrowthRequestsPct();
            if (v instanceof Number n && old != null && n.doubleValue() == old.doubleValue()) continue;
            boolean ok = v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                    && n.doubleValue() >= com.sitemonitor.service.page.PageSpeedRules.GROWTH_PCT_MIN
                    && n.doubleValue() <= com.sitemonitor.service.page.PageSpeedRules.GROWTH_PCT_MAX;
            if (!ok) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(key,
                    com.sitemonitor.util.Msg.t("Büyüme eşiği 1 ile 1000 arasında bir tam sayı (yüzde) olmalı ya da boş bırakılmalı.",
                            "The growth threshold must be a whole percentage between 1 and 1000, or left empty."));
        }
        for (String key : new String[]{"growthBytesBand", "extendedMeasurement"}) {
            if (!body.containsKey(key)) continue;
            Object v = body.get(key);
            if (v != null && !(v instanceof Boolean)) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(key,
                    com.sitemonitor.util.Msg.t("Bu alan açık ya da kapalı olmalı.", "This field must be on or off."));
        }
    }

    /** KB eşiği (yeni alanlar): sayı → tam sayı, açık null / boş → kaldır, yoksa dokunma. Doğrulama {@link #requirePageSpeedBudgets}. */
    private static void applyKbThreshold(Map<String, Object> body, String key, java.util.function.Consumer<Integer> setter) {
        if (!body.containsKey(key)) return;
        Object v = body.get(key);
        if (v == null || (v instanceof String s && s.isBlank())) { setter.accept(null); return; }
        if (v instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() <= PAGESPEED_KB_MAX) setter.accept(n.intValue());
    }

    /** Tür bütçesi / asgari boyut üst sınırı (KB) — 10 GB; daha büyük değer bir yazım hatasıdır. */
    static final int PAGESPEED_KB_MAX = 10_000_000;
    static final String[] PAGESPEED_KB_FIELDS = {"maxJsKb", "maxImgKb", "maxFontKb", "maxThirdPartyKb", "minPageKb"};

    /**
     * Tür bütçeleri ve asgari sayfa boyutu (2026-11-14, madde 11 / 12): 0 ile {@value #PAGESPEED_KB_MAX} arası TAM sayı (KB) ya
     * da boş; asgari boyut azami boyuttan büyük olamaz. Gelmeyen ya da kayıtlı değerle AYNI alan yeniden denetlenmez (eski kayıt
     * düzenlenebilir kalır). Hata → 400 {@code VALIDATION_FAILED} + alan. Yan etkiden ÖNCE çağrılır.
     */
    static void requirePageSpeedBudgets(Map<String, Object> body, com.sitemonitor.model.PageSpeedMonitor stored) {
        if (body == null) return;
        for (String key : PAGESPEED_KB_FIELDS) {
            if (!body.containsKey(key)) continue;
            Object v = body.get(key);
            if (v == null || (v instanceof String s && s.isBlank())) continue;
            Integer old = stored == null ? null : storedKb(stored, key);
            if (v instanceof Number n && old != null && n.doubleValue() == old.doubleValue()) continue;
            boolean ok = v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                    && n.doubleValue() >= 0 && n.doubleValue() <= PAGESPEED_KB_MAX;
            if (!ok) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(key,
                    com.sitemonitor.util.Msg.t("Bu eşik 0 ile 10.000.000 arasında bir tam sayı (KB) olmalı ya da boş bırakılmalı.",
                            "This threshold must be a whole number of KB between 0 and 10,000,000, or left empty."));
        }
        if (!body.containsKey("minPageKb") && !body.containsKey("maxPageKb")) return;
        Integer min = body.containsKey("minPageKb") ? kbOf(body.get("minPageKb")) : stored == null ? null : stored.getMinPageKb();
        Integer max = body.containsKey("maxPageKb") ? kbOf(body.get("maxPageKb")) : stored == null ? null : stored.getMaxPageKb();
        Integer oldMin = stored == null ? null : stored.getMinPageKb();
        Integer oldMax = stored == null ? null : stored.getMaxPageKb();
        boolean changed = !java.util.Objects.equals(min, oldMin) || !java.util.Objects.equals(max, oldMax);
        if (changed && min != null && max != null && min > 0 && max > 0 && min > max)
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("minPageKb",
                    com.sitemonitor.util.Msg.t("Asgari sayfa boyutu azami sayfa boyutundan büyük olamaz.",
                            "The minimum page size cannot be larger than the maximum page size."));
    }

    private static Integer kbOf(Object v) {
        return v instanceof Number n ? Integer.valueOf(n.intValue()) : null;
    }

    private static Integer storedKb(com.sitemonitor.model.PageSpeedMonitor m, String key) {
        return switch (key) {
            case "maxJsKb" -> m.getMaxJsKb();
            case "maxImgKb" -> m.getMaxImgKb();
            case "maxFontKb" -> m.getMaxFontKb();
            case "maxThirdPartyKb" -> m.getMaxThirdPartyKb();
            case "minPageKb" -> m.getMinPageKb();
            default -> null;
        };
    }

    /** Tür kırılımı → yanıt anahtarları (madde 9); kırılım yoksa hiç yazılmaz (bilinmiyor ≠ 0). */
    private static void putBreakdown(Map<String, Object> out, PageSpeedCheckerService.TypeBreakdown b) {
        if (b == null) return;
        out.put("html_bytes", b.htmlBytes());
        out.put("js_bytes", b.jsBytes());       out.put("js_count", b.jsCount());
        out.put("css_bytes", b.cssBytes());     out.put("css_count", b.cssCount());
        out.put("img_bytes", b.imgBytes());     out.put("img_count", b.imgCount());
        out.put("font_bytes", b.fontBytes());   out.put("font_count", b.fontCount());
        out.put("other_bytes", b.otherBytes()); out.put("other_count", b.otherCount());
        out.put("first_party_bytes", b.firstPartyBytes());
        out.put("third_party_bytes", b.thirdPartyBytes());
    }

    /** Eşik alanı: sayı → uygula (negatif 0'a kırpılır), açık null → eşiği kaldır, yoksa dokunma. */
    private void applyThreshold(Map<String, Object> body, String key, java.util.function.Consumer<Integer> setter) {
        if (!body.containsKey(key)) return;
        Object v = body.get(key);
        if (v == null || (v instanceof String s && s.isBlank())) { setter.accept(null); return; }
        if (v instanceof Number n) setter.accept(Math.max(0, n.intValue()));
    }

    private AlertEvent openPageSpeedAlarm(String url) {
        return alertEventRepo.findOpenAlert(url, EscalationService.TYPE_PAGESPEED_DOWN)
                .or(() -> alertEventRepo.findOpenAlert(url, EscalationService.TYPE_PAGESPEED_SLOW)).orElse(null);
    }

    private Map<String, Object> measuredToMap(PageSpeedCheckerService.Measured x) {
        Map<String, Object> im = new LinkedHashMap<>();
        im.put("url", x.url());
        im.put("type", PageSpeedCheckerService.normalizeType(x.type()));
        im.put("bytes", x.bytes());
        im.put("duration_ms", x.durationMs());
        im.put("http_status", x.statusCode());
        im.put("third_party", x.thirdParty());
        im.put("failed", x.failed());
        im.put("truncated", x.truncated());
        if (x.foundIn() != null) im.put("found_in", x.foundIn());   // genişletilmiş ölçüm: başvuran stil
        return im;
    }

    private Map<String, Object> resourceToMap(com.sitemonitor.model.PageSpeedResource r) {
        Map<String, Object> im = new LinkedHashMap<>();
        im.put("url", r.getUrl());
        im.put("type", r.getType());
        im.put("bytes", r.getBytes());
        im.put("duration_ms", r.getDurationMs());
        // Şelale (2026-11-15): isteğin sayfa yükü başlangıcına göre atılma anı; eski satırda null
        im.put("start_ms", r.getStartMs());
        im.put("check_id", r.getCheckId());
        im.put("http_status", r.getStatusCode());
        im.put("third_party", r.getThirdParty());
        im.put("truncated", Boolean.TRUE.equals(r.getTruncated()));
        // Alınamadı mı (ölçüm motorunun kuralı: durum kodu yok ya da ≥ 400) — süzgeçle aynı tanım (2026-11-14)
        im.put("failed", r.getStatusCode() == null || r.getStatusCode() >= 400);
        im.put("checked_at", r.getCheckedAt());
        // Genişletilmiş ölçüm (2026-11-15): kaynağı başvuran stil dosyası (satır içi stil → sayfa); null = HTML öğesi / eski satır
        im.put("found_in", r.getFoundIn());
        return im;
    }

    private Map<String, Object> enrichPageSpeed(com.sitemonitor.model.PageSpeedMonitor m,
                                                com.sitemonitor.model.PageSpeedCheck latest,
                                                Map<Long, String> teams, AlertEvent openAlarm, boolean admin) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",                   m.getId());
        item.put("name",                 m.getName());
        item.put("url",                  m.getUrl());
        item.put("group_name",           m.getGroupName());
        item.put("team_id",              m.getTeamId());
        item.put("notification_group_id",              m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",            m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",               m.getActive());
        item.put("interval_seconds",     m.getIntervalSeconds());
        item.put("timeout_ms",           m.getTimeoutMs());
        item.put("max_load_ms",          m.getMaxLoadMs());
        // Madde 14: zamanlama alanları (schedule_mode, cron_expression, windows, blackouts, skip_holidays, skip_dates,
        // next_run_at — yalnız zamanlamalı izlemede —, effective_interval_seconds); düz aralıkta INTERVAL + boş listeler
        for (Map.Entry<String, Object> e : com.sitemonitor.service.ScriptedSchedule.api(m).entrySet())
            if (!"interval_seconds".equals(e.getKey())) item.put(e.getKey(), e.getValue());
        item.put("max_ttfb_ms",          m.getMaxTtfbMs());
        item.put("max_page_kb",          m.getMaxPageKb());
        item.put("max_requests",         m.getMaxRequests());
        // Tür bütçeleri + asgari boyut (2026-11-14, madde 11 / 12)
        item.put("max_js_kb",            m.getMaxJsKb());
        item.put("max_img_kb",           m.getMaxImgKb());
        item.put("max_font_kb",          m.getMaxFontKb());
        item.put("max_third_party_kb",   m.getMaxThirdPartyKb());
        item.put("min_page_kb",          m.getMinPageKb());
        // Genişletilmiş ölçüm + büyüme alarmı (2026-11-15, madde 10 / 13) — null = kapalı
        item.put("extended_measurement", Boolean.TRUE.equals(m.getExtendedMeasurement()));
        item.put("growth_bytes_pct",     m.getGrowthBytesPct());
        item.put("growth_requests_pct",  m.getGrowthRequestsPct());
        item.put("growth_bytes_band",    Boolean.TRUE.equals(m.getGrowthBytesBand()));
        item.put("user_agent",           m.getUserAgent());
        item.put("send_dnt",             m.getSendDnt());
        item.put("exclude_trackers",     m.getExcludeTrackers());
        item.put("tracker_patterns",     m.getTrackerPatterns());
        item.put("resource_concurrency", m.getResourceConcurrency());
        putPageSpeedProxyFields(item, m);
        item.put("basic_auth_user",      m.getBasicAuthUser());
        // Parola ASLA (şifreli hâli bile) dönmez — arayüz yalnız "kayıtlı mı" bilgisine ihtiyaç duyar.
        item.put("has_basic_auth_pass",  m.getBasicAuthPassEnc() != null && !m.getBasicAuthPassEnc().isBlank());
        item.put("has_custom_headers",   m.getCustomHeadersEnc() != null && !m.getCustomHeadersEnc().isBlank());
        // Başlık ADLARI yalnız admin'e ve yalnız AD olarak — değerler jeton taşıyabilir.
        item.put("custom_header_names",  admin ? customHeaderNames(m) : List.of());
        item.put("confirm_attempts",         m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("tags",                      m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",              m.getNotifyEmail());
        item.put("notify_webhook",              m.getNotifyWebhook());
        item.put("created_at",                m.getCreatedAt());
        item.put("created_by_name",           m.getCreatedByName());
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        // Bütçe tanımlı mı (inceleme F7): hiçbir eşik / tür bütçesi / asgari boyut yoksa "bütçe tanımlı değil" — kart, ayrıntı
        // ve kutu bunu "uyumlu" saymaz.
        item.put("budget_defined", com.sitemonitor.service.page.PageSpeedRules.budgetDefined(m));
        if (latest != null) {
            item.put("status",         Boolean.FALSE.equals(latest.getOk()) ? "DOWN"
                                       : (blank(latest.getBreachedMetrics()) ? "OK" : "SLOW"));
            item.put("ok",             latest.getOk());
            item.put("http_status",    latest.getStatusCode());
            item.put("ttfb_ms",        latest.getTtfbMs());
            item.put("html_ms",        latest.getHtmlMs());
            item.put("response_ms",    latest.getResponseMs());
            item.put("total_bytes",    latest.getTotalBytes());
            item.put("request_count",  latest.getRequestCount());
            item.put("failed_count",   latest.getFailedCount());
            item.put("capped",         latest.getCapped());
            item.put("bytes_truncated", Boolean.TRUE.equals(latest.getBytesTruncated()));
            // 2026-11-14 (madde 4 / 8 / 9): süre tavanı (null = eski satır, bilinmiyor), saklanan ama gösterilmeyen ölçüler
            // (faz kırılımı yalnız bilgi — TTFB eşiği gerçek isteğe bakar), tür kırılımı (null = bilinmiyor; ASLA 0 sayılmaz).
            item.put("time_truncated", latest.getTimeTruncated());
            item.put("dns_ms",         latest.getDnsMs());
            item.put("connect_ms",     latest.getConnectMs());
            item.put("tls_ms",         latest.getTlsMs());
            item.put("server_ms",      latest.getServerMs());
            item.put("skipped_lazy",   latest.getSkippedLazy());
            item.put("breach_detail",  latest.getBreachDetail());
            item.put("html_bytes",     latest.getHtmlBytes());
            item.put("js_bytes",       latest.getJsBytes());     item.put("js_count",    latest.getJsCount());
            item.put("css_bytes",      latest.getCssBytes());    item.put("css_count",   latest.getCssCount());
            item.put("img_bytes",      latest.getImgBytes());    item.put("img_count",   latest.getImgCount());
            item.put("font_bytes",     latest.getFontBytes());   item.put("font_count",  latest.getFontCount());
            item.put("other_bytes",    latest.getOtherBytes());  item.put("other_count", latest.getOtherCount());
            item.put("first_party_bytes", latest.getFirstPartyBytes());
            item.put("third_party_bytes", latest.getThirdPartyBytes());
            item.put("breached_metrics", blank(latest.getBreachedMetrics()) ? List.of()
                                       : List.of(latest.getBreachedMetrics().split(",")));
            // İnceleme düzeltmeleri (2026-11-14): kararı verilemeyen eşikler (kısmi ölçüm / ölçülemeyen TTFB — B1) ve HTML
            // gövdesinin gerçek istekte inme süresi (B6d). Anahtar HEP yazılır (boş liste / null) — yeni sunucu işareti.
            item.put("undecided_metrics", blank(latest.getUndecidedMetrics()) ? List.of()
                                       : List.of(latest.getUndecidedMetrics().split(",")));
            item.put("download_ms",    latest.getDownloadMs());
            // Son ölçümün kipi (2026-11-15): genişletilmiş mi (null = klasik ya da eski satır)
            item.put("extended",       Boolean.TRUE.equals(latest.getExtended()));
            item.put("error",          latest.getErrorMessage());
            item.put("last_check",     latest.getCheckedAt());
        }
        return item;
    }

    /** Şifreli başlık bloğundan yalnız AD listesi (değer yok). Çözülemezse boş liste. */
    private List<String> customHeaderNames(com.sitemonitor.model.PageSpeedMonitor m) {
        if (m.getCustomHeadersEnc() == null || m.getCustomHeadersEnc().isBlank()) return List.of();
        try {
            return List.copyOf(com.sitemonitor.service.page.PageSpeedRules
                    .parseHeaders(secretCipher.decrypt(m.getCustomHeadersEnc())).keySet());
        } catch (Exception e) {
            return List.of();
        }
    }
    /**
     * Bulgu 9 (2026-11-13): "Alarm için en az kırık kaynak" 1–100 arası TAM sayı olmalı — sınır dışı değer eskiden sessizce
     * kırpılıyordu (150 → 100). Gövdede gelmediyse ya da kayıtlı değerle aynıysa denetlenmez (eski kayıt düzenlenebilir
     * kalır). Yan etkiden (alarm kapatma, kayıt) ÖNCE çağrılır → 400 VALIDATION_FAILED + alan {@code minBrokenResources}.
     */
    private static void requirePageMinBroken(Map<String, Object> body, Integer stored) {
        if (body == null || body.get("minBrokenResources") == null) return;   // gelmedi / null = dokunma (eski davranış)
        Object v = body.get("minBrokenResources");
        if (v instanceof Number n && stored != null && n.doubleValue() == stored.doubleValue()) return;
        boolean ok = v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                && n.doubleValue() >= 1 && n.doubleValue() <= 100;
        if (!ok) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("minBrokenResources",
                com.sitemonitor.util.Msg.t("Alarm için en az kırık kaynak 1 ile 100 arasında bir tam sayı olmalı.",
                        "Minimum broken resources for an alert must be a whole number between 1 and 100."));
    }

    /** Ortak: sayfa-özel alanları (mode, crawl derinlik/limit, exclude, slow, alertThirdParty, concurrency,
     *  tags, notifyEmail) body'den clamp'li uygular. */
    private void applyPageFeatureFields(com.sitemonitor.model.PageMonitor m, Map<String, Object> body) {
        if (!blank(body.get("mode"))) {
            String mode = body.get("mode").toString().trim().toUpperCase();
            m.setMode("SITE_CRAWL".equals(mode) ? "SITE_CRAWL" : "SINGLE_PAGE");
        }
        if (body.get("crawlDepth")    instanceof Number n) m.setCrawlDepth(Math.max(0, Math.min(5, n.intValue())));
        if (body.get("crawlMaxPages") instanceof Number n) m.setCrawlMaxPages(Math.max(1, Math.min(500, n.intValue())));
        if (body.containsKey("excludePatterns")) m.setExcludePatterns(blank(body.get("excludePatterns")) ? null : body.get("excludePatterns").toString());
        if (body.containsKey("useProxy")) m.setUseProxy(com.sitemonitor.service.ProxyPolicyService.normalizeMode(body.get("useProxy")));
        if (body.get("slowResourceMs") instanceof Number n) m.setSlowResourceMs(Math.max(100, n.intValue()));
        if (body.get("alertThirdParty") instanceof Boolean b) m.setAlertThirdParty(b);
        if (body.get("alertMixedContent") instanceof Boolean b) m.setAlertMixedContent(b);
        if (body.get("alertTimeout") instanceof Boolean b) m.setAlertTimeout(b);
        // E5: alarm eşiği — sınır dışı değer artık SESSİZCE kırpılmaz, kayıttan önce alan hatası verir (requirePageMinBroken);
        // buradaki kırpma yalnız savunma (doğrulanmış değeri değiştirmez).
        if (body.get("minBrokenResources") instanceof Number n) m.setMinBrokenResources(Math.max(1, Math.min(100, n.intValue())));
        if (body.get("resourceConcurrency") instanceof Number n) m.setResourceConcurrency(Math.max(1, Math.min(20, n.intValue())));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail") instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")  instanceof Boolean b) m.setNotifyWebhook(b);
    }

    private Map<String, Object> enrichPage(com.sitemonitor.model.PageMonitor m, com.sitemonitor.model.PageCheck latest,
                                           Map<Long, String> teams, AlertEvent openAlarm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",                   m.getId());
        item.put("name",                 m.getName());
        item.put("url",                  m.getUrl());
        item.put("mode",                 m.getMode());
        item.put("crawl_depth",          m.getCrawlDepth());
        item.put("crawl_max_pages",      m.getCrawlMaxPages());
        item.put("exclude_patterns",     m.getExcludePatterns());
        putProxyFields(item, m.getUrl(), m.getUseProxy());
        item.put("slow_resource_ms",     m.getSlowResourceMs());
        item.put("alert_third_party",    m.getAlertThirdParty());
        item.put("alert_mixed_content",  m.getAlertMixedContent());
        item.put("alert_timeout",        m.getAlertTimeout());
        item.put("min_broken_resources", m.getMinBrokenResources());   // E5: alarm eşiği (en az kırık kaynak)
        item.put("resource_concurrency", m.getResourceConcurrency());
        item.put("group_name",           m.getGroupName());
        item.put("team_id",              m.getTeamId());
        item.put("notification_group_id",              m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",            m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",               m.getActive());
        item.put("interval_seconds",     m.getIntervalSeconds());
        item.put("timeout_ms",           m.getTimeoutMs());
        item.put("confirm_attempts",         m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("tags",                      m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",              m.getNotifyEmail());
        item.put("notify_webhook",              m.getNotifyWebhook());
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            item.put("status",              latest.getStatus());   // OK | DEGRADED | DOWN
            item.put("ok",                  latest.getOk());
            item.put("http_status",         latest.getHttpStatus());
            item.put("response_ms",         latest.getResponseMs());
            item.put("total_resources",     latest.getTotalResources());
            item.put("broken_resources",    latest.getBrokenResources());
            item.put("timeout_count",       latest.getTimeoutCount());   // null = 2026-08-04 öncesi kayıt (kırığa dahildi)
            item.put("mixed_content_count", latest.getMixedContentCount());
            item.put("pages_crawled",       latest.getPagesCrawled());
            item.put("error",               latest.getError());
            item.put("checked_at",          latest.getCheckedAt());
        } else {
            item.put("status", "unknown");
            item.put("ok", null); item.put("http_status", null); item.put("response_ms", null);
            item.put("total_resources", null); item.put("broken_resources", null);
            item.put("timeout_count", null);
            item.put("mixed_content_count", null); item.put("pages_crawled", null);
            item.put("error", null); item.put("checked_at", null);
        }
        return item;
    }

    // ── Veritabanı Sorgu İzleme (11. tür, 2026-10-31) ─────────────────────────
    //
    // Kayıtlı bir bağlantıda (DbConnectionProfile — takım belgesi) YALNIZ okuyan bir SELECT çalıştırır, sonucu kurallarla
    // değerlendirir. Sorgu kayıtta, denemede ve her çalıştırmada DbQuerySqlGuard'dan geçer. Kullanıcı SELECT SONUCUNU arayüzde
    // GÖREMEZ: hiçbir uç satır verisi döndürmez ("Sorguyu dene" yalnız sayı / süre / kural sonucu / kolon adı). Alarm anahtarı
    // izleme ADIDIR (TÜM takımlarda tekil — inceleme 2026-10-31, K1): ad değişince açık alarmlar yeni ada taşınır.
    //
    // Gövde anahtarları sözleşmede (dbquery-api.md §1) snake_case'tir; ortak yardımcılar (bildirim grubu, 7/24, paylaşım koruması,
    // takım çözümü, değişiklik notu) camelCase okur → dbqBody ortak anahtarları camelCase'e çevirir (iki biçim de kabul).
    // Türe özgü alanlar dbqVal ile önce snake, yoksa camel okunur.
    //
    // Snapshot alanları: MON_FIELDS kapsamaz (türe özgü). sqlHash türetilmiştir (geri yüklenmez, kayıtta yeniden hesaplanır).

    private static final String[] DBQUERY_FIELDS = {
            "name", "active", "teamId", "groupName", "tags", "profileId", "purpose", "sqlText",
            "scheduleMode", "intervalSeconds", "cronExpression", "windowsJson", "blackoutJson", "skipHolidays", "skipDatesJson",
            "queryTimeoutSeconds", "maxRows", "rulesJson", "ruleLogic", "slowQueryMs",
            "mailIncludeRows", "mailColumnsJson", "maskedColumnsJson", "mailSubjectTemplate", "mailColumnsMode",
            "confirmAttempts", "confirmIntervalSeconds", "recoveryChecks", "recoveryIntervalSeconds",
            "alertLevel", "notifyEmail", "notifyWebhook", "notificationGroupId", "nocNotify", "nocGroupIds" };

    /** Alarm türleri (EscalationService sabitleri) — rozet, silme, duraklatma, yeniden anahtarlama. */
    private static final Set<String> DBQUERY_ALERT_TYPES = Set.of(EscalationService.TYPE_DBQUERY_FAIL,
            EscalationService.TYPE_DBQUERY_THRESHOLD, EscalationService.TYPE_DBQUERY_SLOW);
    /** Aktivite akışı türü (ActivityLogService.DBQUERY ile aynı değer — kalıcı). */
    static final String ACT_DBQUERY = "DBQUERY";
    /** "Sorguyu dene" / "Maliyeti denetle" bekleme damgaları — OTURUM niteliği (Long; harita tutmak sızıntı olurdu). */
    static final String DBQUERY_TEST_AT = "dbqueryTestAt";
    static final String DBQUERY_PLAN_AT = "dbqueryPlanAt";
    static final int DBQUERY_TEST_COOLDOWN_SECONDS = 10, DBQUERY_PLAN_COOLDOWN_SECONDS = 5;
    static final int DBQUERY_PURPOSE_MIN = 5, DBQUERY_PURPOSE_MAX = 2000, DBQUERY_NAME_MAX = 200,
            DBQUERY_SUBJECT_MAX = 200, DBQUERY_MAIL_COLUMNS_MAX = 20, DBQUERY_MASKED_COLUMNS_MAX = 50, DBQUERY_COLUMN_NAME_MAX = 128;
    static final int DBQUERY_SLOW_MIN_MS = 100, DBQUERY_SLOW_MAX_MS = 600_000;
    /** Zamanlama alanları (gövde anahtarı → hata alanı). */
    private static final List<String> DBQUERY_SCHEDULE_KEYS = List.of("schedule_mode", "interval_seconds", "cron_expression",
            "windows", "blackouts", "skip_holidays", "skip_dates");
    private static final Set<String> DBQUERY_SCHEDULE_FIELDS = Set.of("schedule", "schedule_mode", "interval_seconds",
            "cron_expression", "windows", "blackouts", "skip_dates");
    private static final Set<String> DBQUERY_SCHEDULE_CODES = Set.of("DBQUERY_CRON_TOO_FREQUENT", "DBQUERY_SCHEDULE_NEVER_RUNS");

    /** Ortak (yardımcıların camelCase okuduğu) anahtarlar: snake → camel. */
    private static final Map<String, String> DBQ_COMMON_KEYS = Map.ofEntries(
            Map.entry("team_id", "teamId"), Map.entry("group_name", "groupName"),
            Map.entry("notification_group_id", "notificationGroupId"), Map.entry("noc_notify", "nocNotify"),
            Map.entry("noc_group_ids", "nocGroupIds"), Map.entry("alert_level", "alertLevel"),
            Map.entry("notify_email", "notifyEmail"), Map.entry("notify_webhook", "notifyWebhook"),
            Map.entry("confirm_attempts", "confirmAttempts"), Map.entry("confirm_interval_seconds", "confirmIntervalSeconds"),
            Map.entry("recovery_checks", "recoveryChecks"), Map.entry("recovery_interval_seconds", "recoveryIntervalSeconds"),
            Map.entry("change_note", "changeNote"));

    private final java.util.concurrent.ConcurrentHashMap<Long, Long> dbQueryManualTriggerAt = new java.util.concurrent.ConcurrentHashMap<>();

    @ExceptionHandler(DbQueryApiException.class)
    public ResponseEntity<Map<String, Object>> onDbQueryApiError(DbQueryApiException e) {
        return e.toResponse();
    }

    @GetMapping("/dbquery")
    public ResponseEntity<Map<String, Object>> listDbQuery(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        DbQueryMonitorRepository repo = dbqRepo();
        Map<Long, DbQueryCheck> latest = dbqLatest();
        Map<Long, String> teams = teamNameMap();
        // IDOR: yalnız oturumun görüntüleyebildiği takımların izlemeleri (global admin → hepsi; paylaşım / 7/24 okuma dahil)
        List<DbQueryMonitor> monitors = repo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Map<Long, AlertEvent> alarms = openDbQueryAlarms(monitors);
        Map<Long, DbConnectionProfile> profiles = dbqProfiles(monitors);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichDbQuery(m, latest.get(m.getId()), teams, alarms.get(m.getId()),
                        profiles.get(m.getProfileId()), dbqProfileDetail(session, m.getTeamId())))
                .collect(Collectors.toCollection(ArrayList::new));
        // dbq2 C1: kartın değer eğilimi — görünen izlemeler için tek gruplu sorgu (60 sn bellek); değer yoksa alan yok
        Map<Long, Map<String, Object>> trends = dbqValueTrends(monitors);
        for (Map<String, Object> item : result) {
            Map<String, Object> tr = item.get("id") instanceof Number n ? trends.get(n.longValue()) : null;
            if (tr != null) item.put("value_trend", tr);
        }
        return ok(withCheckFlag(session, result));
    }

    // ── dbq2 C1: kart değer eğilimi (2026-11-05) ─────────────────────────────

    /** İzleme başına değer eğilimi belleği — liste 30 sn'de bir yoklanır, saatlik kovalar yavaş değişir. */
    private record DbqTrendEntry(long at, Map<String, Object> trend) {}
    private final java.util.concurrent.ConcurrentHashMap<Long, DbqTrendEntry> dbqTrendCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** Tek uçuş (dbq2 inceleme D7): bayat girdileri aynı anda yalnız bir istek okur. */
    private final java.util.concurrent.locks.ReentrantLock dbqTrendRefresh = new java.util.concurrent.locks.ReentrantLock();
    static final long DBQUERY_TREND_CACHE_MS = 60_000;
    static final int DBQUERY_TREND_CACHE_MAX = 20_000, DBQUERY_TREND_CHUNK = 500;
    /**
     * İstek iş parçacığındaki okuma bütçesi: başka istek okurken en çok bu kadar beklenir (sonra bayat değer); okuma bu süreyi
     * aşarsa kalan parçalar okunmaz (sorgunun kendi zaman aşımı depoda — {@code valueTrendBuckets} 3 sn).
     */
    static final long DBQUERY_TREND_BUDGET_MS = 3_000;

    /**
     * Görünen izlemelerin değer eğilimi ({@link com.sitemonitor.service.dbquery.DbQueryValueTrend}): bellekte tazesi
     * olmayanlar için TEK gruplu sorgu (500 izleme / parça). Tek uçuş: bayat girdileri aynı anda yalnız bir istek okur;
     * eşzamanlı istek okumanın bitmesini en çok {@value #DBQUERY_TREND_BUDGET_MS} ms bekler ve belleği yeniden okur (aynı
     * küme için ikinci sorgu yok), süre dolarsa bayat değeri döndürür. Okunamazsa / süre aşılırsa bayat değer kalır, yoksa
     * eğilim yazılmaz (bilinmiyor ≠ düz) ve belleğe girmez. Değeri olmayan izlemenin "yok" sonucu da bellektedir.
     */
    private Map<Long, Map<String, Object>> dbqValueTrends(List<DbQueryMonitor> monitors) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (monitors == null || monitors.isEmpty() || dbQueryCheckRepo == null) return out;
        long t0 = System.currentTimeMillis();
        List<Long> stale = dbqTrendFromCache(monitors, out, t0);
        if (stale.isEmpty()) return out;
        boolean locked;
        try {
            locked = dbqTrendRefresh.tryLock(DBQUERY_TREND_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return out;
        }
        if (!locked) return out;   // başka istek okuyor ve bütçe doldu — bayat değerler
        try {
            // Kilidi beklerken başka istek okuduysa bellek tazedir: yalnız HÂLÂ bayat olanlar sorgulanır
            stale = dbqTrendFromCache(monitors, out, System.currentTimeMillis());
            if (stale.isEmpty()) return out;
            Instant now = Instant.now();
            long nowMs = now.toEpochMilli();
            String from = com.sitemonitor.service.dbquery.DbQueryValueTrend.fromIso(now);
            Map<Long, Map<String, Double>> byMonitor = new HashMap<>();
            List<Long> read = new ArrayList<>();
            try {
                for (int i = 0; i < stale.size(); i += DBQUERY_TREND_CHUNK) {
                    if (i > 0 && System.currentTimeMillis() - t0 > DBQUERY_TREND_BUDGET_MS) break;   // kalan parçalar sonraki yoklamada
                    List<Long> chunk = stale.subList(i, Math.min(stale.size(), i + DBQUERY_TREND_CHUNK));
                    for (Object[] r : dbQueryCheckRepo.valueTrendBuckets(chunk, from)) {
                        if (r == null || r.length < 3 || !(r[0] instanceof Number id) || r[1] == null || !(r[2] instanceof Number v)) continue;
                        byMonitor.computeIfAbsent(id.longValue(), k -> new HashMap<>()).put(r[1].toString(), v.doubleValue());
                    }
                    read.addAll(chunk);
                }
            } catch (RuntimeException e) {
                log.warn("Veritabanı sorgu izlemesi değer eğilimi okunamadı: {}", e.getClass().getSimpleName());
                return out;
            }
            if (dbqTrendCache.size() + read.size() > DBQUERY_TREND_CACHE_MAX) dbqTrendCache.clear();
            for (Long id : read) {
                Map<String, Object> tr = com.sitemonitor.service.dbquery.DbQueryValueTrend.build(byMonitor.get(id), now);
                dbqTrendCache.put(id, new DbqTrendEntry(nowMs, tr));
                if (tr != null) out.put(id, tr);
                else out.remove(id);
            }
            return out;
        } finally {
            dbqTrendRefresh.unlock();
        }
    }

    /** Bellekteki eğilimleri {@code out}'a yazar (bayat olanı da — yenilenemezse o gösterilir); tazelenmesi gerekenleri döndürür. */
    private List<Long> dbqTrendFromCache(List<DbQueryMonitor> monitors, Map<Long, Map<String, Object>> out, long nowMs) {
        List<Long> stale = new ArrayList<>();
        for (DbQueryMonitor m : monitors) {
            if (m.getId() == null) continue;
            DbqTrendEntry e = dbqTrendCache.get(m.getId());
            if (e != null && e.trend() != null) out.put(m.getId(), e.trend());
            if (e == null || nowMs - e.at() < 0 || nowMs - e.at() >= DBQUERY_TREND_CACHE_MS) stale.add(m.getId());
        }
        return stale;
    }

    @PostMapping("/dbquery")
    public ResponseEntity<Map<String, Object>> createDbQuery(@RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("name"))) throw DbQueryApiException.field(null, "name", com.sitemonitor.util.Msg.t(
                "İzlemeye bir ad verin — alarm ve mail bu adla anılır.", "Give the monitor a name — alarms and mails use this name."));
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşımla erişilen takımda YENİ izleme yok (inceleme 2026-10-31, K2): izleme takımın bağlantısıyla çalışır ve
        // bağlantı takımın kendi belgesidir — Kopyala da bu uçtan geçer (paylaşım takımına kopyalanamaz).
        if (!SessionScope.canOperateTeamOwn(session, teamId)) throw dbqGrantTeam(com.sitemonitor.util.Msg.t(
                "Paylaşımla erişilen takımda veritabanı sorgu izlemesi oluşturulamaz — bağlantılar takımın kendi belgesidir.",
                "A database query monitor can't be created in a team you reach through access sharing — connections belong to the team itself."));
        // Paylaşım takımına YENİ kayıt: bildirim yönlendirmesi varsayılan dışında seçilemez (öteki türlerle aynı kural)
        guardSharedNotificationFields(session, teamId, body, new DbQueryMonitor());
        DbQueryMonitorRepository repo = dbqRepo();
        DbQueryMonitor m = new DbQueryMonitor();
        m.setName(body.get("name").toString().trim());
        m.setTeamId(teamId);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        Map<String, String> errs = new LinkedHashMap<>();
        DbConnectionProfile profile = resolveDbqProfile(session, body, m, errs);
        applyDbQueryFields(m, body, true, errs);
        DbqSchedule sched = dbqSchedule(m, body, true, errs);
        dbqRuleRetention(m, sched, errs);
        List<Map<String, Object>> violations = dbqGuard(m, profile, true, errs);
        throwDbqErrors(errs, violations, sched.code());
        // Ad TÜM takımlarda tekil (K1) — erken ret (maliyet ön kontrolüne gitmeden); kesin karar kayıtta ad kilidi altında
        if (repo.existsDuplicateName(m.getName(), null)) throw dbqDuplicateName();
        DbQueryCheckerService.PlanVerdict plan = dbqPlanOnSave(profile, m.getSqlText());
        if (sched.spec() != null) DbQuerySchedule.apply(sched.spec(), m, Instant.now(), dbqHolidays());
        m.setSqlHash(dbqSqlHash(m.getSqlText()));
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır
        String now = ISO.format(Instant.now());
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        monitorHistory.stampCreated(m, session);
        monitorHistory.stampUpdated(m, session);
        dbqRequireAccountAllowed(profile);
        DbQueryMonitor saved = dbqUniqueSave(m.getName(), null, true, () -> repo.save(m));
        auditService.recordAction("MONITOR_CREATE", session, "DBQUERY_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                AuditDiff.diff(null, AuditDiff.snapshot(saved, DBQUERY_FIELDS)));
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.DBQUERY, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, DBQUERY_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ACT_DBQUERY, saved.getId(), saved.getName(), saved.getName(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        Map<String, Object> out = enrichDbQuery(saved, null, teamNameMap(), null, profile, dbqProfileDetail(session, saved.getTeamId()));
        withCheckFlag(session, List.of(out));
        if (plan != null) out.put("plan_warning", dbqPlanApi(plan));
        out.put("warnings", dbqWarnings(saved, profile, null));
        return ok(out);
    }

    @PutMapping("/dbquery/{id}")
    public ResponseEntity<Map<String, Object>> updateDbQuery(@PathVariable Long id, @RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400
        DbQueryMonitorRepository repo = dbqRepo();
        DbQueryMonitor m = repo.findById(id).orElse(null);
        if (m == null) return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
        Map<String, Object> _before = AuditDiff.snapshot(m, DBQUERY_FIELDS);
        guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
        // Bağlantı, sorgu, kurallar ve mail içeriği takım belgesidir (inceleme 2026-10-31, K2): paylaşımla yazan kişi
        // değiştiremez — aynı değer gövdeden düşer, farklı değer 403 (ad / grup / etiket / zamanlama / amaç serbest).
        guardSharedDbQueryFields(session, m, body);
        String oldName = m.getName();
        Boolean wasActive = m.getActive();
        String oldSql = m.getSqlText();
        Long oldProfile = m.getProfileId();
        String oldRules = m.getRulesJson();
        List<Object> oldSchedule = dbqScheduleColumns(m);
        String intendedName = body.get("name") != null ? body.get("name").toString().trim() : oldName;
        if (intendedName == null || intendedName.isBlank()) throw DbQueryApiException.field(null, "name", com.sitemonitor.util.Msg.t(
                "İzlemeye bir ad verin — alarm ve mail bu adla anılır.", "Give the monitor a name — alarms and mails use this name."));
        Long intendedTeam = body.containsKey("teamId") ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
        // Ad TÜM takımlarda TEKİLDİR (alarm anahtarı, K1): yalnız ad DEĞİŞİYORSA denetlenir (takım değişimi adı değiştirmez).
        boolean nameChanged = !intendedName.equals(oldName);
        if (nameChanged && repo.existsDuplicateName(intendedName, id)) throw dbqDuplicateName();
        m.setName(intendedName);
        if (body.containsKey("teamId")) m.setTeamId(intendedTeam);
        Map<String, String> errs = new LinkedHashMap<>();
        DbConnectionProfile profile = resolveDbqProfile(session, body, m, errs);
        applyDbQueryFields(m, body, false, errs);
        DbqSchedule sched = dbqSchedule(m, body, false, errs);
        // Saklama denetimi yalnız kurallar ya da zamanlama değiştiyse (değişmeyen kayıtlı değer yeniden denetlenmez)
        if (!Objects.equals(oldRules, m.getRulesJson()) || sched.spec() != null) dbqRuleRetention(m, sched, errs);
        boolean queryChanged = !Objects.equals(oldSql, m.getSqlText()) || !Objects.equals(oldProfile, m.getProfileId());
        List<Map<String, Object>> violations = dbqGuard(m, profile, queryChanged, errs);
        throwDbqErrors(errs, violations, sched.code());
        DbQueryCheckerService.PlanVerdict plan = queryChanged ? dbqPlanOnSave(profile, m.getSqlText()) : null;
        if (queryChanged) dbqRequireAccountAllowed(profile);
        if (sched.spec() != null) DbQuerySchedule.apply(sched.spec(), m, Instant.now(), dbqHolidays());
        // Zamanlama değişti: eski plan (next_run_at + küme vadesi) geçersiz — zamanlayıcı yeni tanımdan baştan planlar
        // ("first"). next_run_at updatable=false: sıfırlama kayıttan SONRA zamanlayıcının hedefli yazımıyla (dbQueryScheduleChanged).
        boolean scheduleChanged = !oldSchedule.equals(dbqScheduleColumns(m));
        m.setSqlHash(dbqSqlHash(m.getSqlText()));
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır
        // Duraklatma açık alarmları sessizce kapatır — ESKİ ad anahtarıyla (ad aynı istekte değişse de)
        closeAlertsOnPause(wasActive, body.get("active"), oldName, DBQUERY_ALERT_TYPES, ownerCtx(m.getId(), m.getTeamId(), null));
        if (body.get("active") instanceof Boolean b) m.setActive(b);
        m.setUpdatedAt(ISO.format(Instant.now()));
        monitorHistory.stampUpdated(m, session);
        DbQueryMonitor saved = dbqUniqueSave(m.getName(), id, nameChanged, () -> repo.save(m));
        if (scheduleChanged) dbqReplan(saved.getId());
        // V-C: sorgu ya da bağlantı değişti — sorgu süresi tabanının eski örnekleri yeni tanıma taşınmaz
        if (queryChanged && baselineConfigService != null)
            baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.DBQUERY, saved.getId());
        // r177: sorgu / bağlantı / kurallar değişti — eski tanımın "değerlendirilemedi" dizisi yeni tanıma taşınmaz
        if (queryChanged || !Objects.equals(oldRules, saved.getRulesJson())) dbqClearUnknown(saved);
        // Duraklat / devam: atlama sayacı ve bekleyen "yeniden dene" girişi sıfırlanır (eski dönem devamda koşmasın)
        if (!Objects.equals(Boolean.TRUE.equals(wasActive), Boolean.TRUE.equals(saved.getActive()))) dbqActiveChanged(saved.getId());
        // Ad değişti: açık alarm(lar) yeni ada taşınır — YALNIZ bu izlemenin olayı (EscalationService.closableBy)
        if (oldName != null && !oldName.equals(saved.getName())) rekeyDbQueryAlarms(saved, oldName);
        auditService.recordAction("MONITOR_UPDATE", session, "DBQUERY_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                AuditDiff.diff(_before, AuditDiff.snapshot(saved, DBQUERY_FIELDS)));
        var changeRow = monitorHistory.record(MonitorHistoryService.DBQUERY, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, DBQUERY_FIELDS), changeNote(body), session);
        noteConfigChanged(changeRow, ACT_DBQUERY, saved.getName(), session);
        Map<String, Object> out = enrichDbQuery(saved, dbqCheckRepo().findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                teamNameMap(), openDbQueryAlarms(List.of(saved)).get(saved.getId()), profile, dbqProfileDetail(session, saved.getTeamId()));
        withCheckFlag(session, List.of(out));
        if (plan != null) out.put("plan_warning", dbqPlanApi(plan));
        out.put("warnings", dbqWarnings(saved, profile, null));
        return ok(out);
    }

    /** Zamanlama kolonları (değişti mi karşılaştırması — next_run_at sıfırlanır). */
    private static List<Object> dbqScheduleColumns(DbQueryMonitor m) {
        return java.util.Arrays.asList(m.getScheduleMode(), m.getIntervalSeconds(), m.getCronExpression(), m.getWindowsJson(),
                m.getBlackoutJson(), m.getSkipHolidays(), m.getSkipDatesJson());
    }

    /** Kalıcı silme: kontroller + alarm anı satırları + izleme TEK işlemde; açık alarmlar sessizce kapanır (yalnız bu izlemenin). */
    @org.springframework.transaction.annotation.Transactional
    @DeleteMapping("/dbquery/{id}")
    public ResponseEntity<Map<String, Object>> deleteDbQuery(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        DbQueryMonitorRepository repo = dbqRepo();
        DbQueryMonitor m = repo.findById(id).orElse(null);
        if (m == null) return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
        Map<String, Object> _before = AuditDiff.snapshot(m, DBQUERY_FIELDS);
        escalationService.resolveOpenAlertsSilently(m.getName(), DBQUERY_ALERT_TYPES, "Sistem (izleme silindi)",
                ownerCtx(m.getId(), m.getTeamId(), null));
        if (dbQueryAlertRowsRepo != null) dbQueryAlertRowsRepo.deleteByMonitorId(m.getId());
        if (dbQueryAlertRowsService != null) dbQueryAlertRowsService.forget(m.getId());   // lider belleğindeki son satırlar
        dbqCheckRepo().deleteByMonitorId(m.getId());
        repo.delete(m);
        dbqRemoveBaselineAfterCommit(m.getId());   // V-C: sorgu süresi tabanı (yapılandırma + örnekler) — silme commit olunca
        dbQueryManualTriggerAt.remove(m.getId());   // elle kontrol bekleme damgası silinen izlemede kalmasın (inceleme 2026-10-31, D8)
        auditService.recordAction("MONITOR_DELETE", session, "DBQUERY_MONITOR", String.valueOf(m.getId()), m.getName(), null);
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.DBQUERY, m.getId(), m.getName(), m.getTeamId(),
                MonitorHistoryService.DELETE, _before, null, null, session);
        activityLog.recordLifecycle(ACT_DBQUERY, m.getId(), m.getName(), m.getName(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
        return ok(Map.of("deleted", true));
    }

    @PostMapping("/dbquery/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerDbQuery(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        DbQueryMonitor m = dbqRepo().findById(id).orElse(null);
        if (m == null) return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
        if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
        if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
        // İzleme başına bekleme: her elle kontrol hedef veritabanına bir sorgu demek; art arda tetik onu yormasın.
        long nowMs = System.currentTimeMillis();
        long cooldownMs = Math.max(1, appSettings.getInt("site.monitor.dbquery.manual-cooldown-seconds", 20)) * 1000L;
        Long prev = dbQueryManualTriggerAt.get(id);
        if (prev != null && nowMs - prev < cooldownMs) {
            long wait = (cooldownMs - (nowMs - prev) + 999) / 1000;
            throw DbQueryApiException.tooMany("RATE_LIMITED", com.sitemonitor.util.Msg.t(
                    "Bu izleme için çok sık elle kontrol; " + wait + " sn sonra yeniden deneyin.",
                    "Too many manual checks for this monitor; try again in " + wait + " s."), wait);
        }
        // V-A: devre açık / günlük sınır dolu → kodlu ret, hiçbir şey çalışmaz, saatlik hak harcanmaz
        dbqConnectionGate(m.getProfileId() == null ? null : dbQueryConnRepo().findById(m.getProfileId()).orElse(null));
        // Kullanıcı başına KÜME çapında saatlik sınır (inceleme ikinci tur, O-3): elle kontrolün yanıtı da kural değerlerini
        // (rule_results) taşır — "Sorguyu dene" ve "Maliyeti denetle" ile AYNI sayaç; EXECUTE paylaşımıyla tetikleyen de sayılır.
        // İzleme damgası sayaçtan SONRA yazılır: sınır doluysa izleme beklemesi hiç başlamaz.
        var quotaTicket = dbqHourlyQuota(session, null);
        dbQueryManualTriggerAt.put(id, nowMs);
        Map<String, Object> result = schedulerService.triggerDbQueryCheck(m);   // tek çalıştırma + kontrol satırı
        // Pod / bağlantı izni alınamadı (eşzamanlılık dolu) — kontrol YÜRÜTÜLMEDİ, satır yazılmadı: bekleme ve saatlik hak geri verilir.
        if (result != null && DbQueryCheckerService.STATUS_SKIPPED.equals(String.valueOf(result.get("status")))) {
            dbQueryManualTriggerAt.remove(id, nowMs);
            dbqHourlyRefund(quotaTicket);
            dbqSkippedRefusal(result.get("failure_reason"), result.get("error"));
            throw DbQueryApiException.tooMany("DBQUERY_BUSY", com.sitemonitor.util.Msg.t(
                    "Veritabanı şu an başka sorguları çalıştırıyor (eşzamanlılık sınırı dolu); kontrol yapılmadı. Birkaç saniye sonra yeniden deneyin.",
                    "The database is busy with other queries (concurrency limit reached); the check didn't run. Try again in a few seconds."), 10);
        }
        auditService.recordAction("MONITOR_TRIGGER", session, "DBQUERY_MONITOR", String.valueOf(m.getId()), m.getName(), null);
        // Elle değerlendirme (manual=true: alarm AÇMAZ, yalnız kapanış uzlaştırması) AYNI sonuçla — ikinci sorgu YOK
        schedulerService.evaluateDbQueryNow(m, result);
        Map<String, Object> out = enrichDbQuery(m, dbqCheckRepo().findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                teamNameMap(), openDbQueryAlarms(List.of(m)).get(m.getId()),
                dbQueryConnRepo().findById(m.getProfileId() == null ? -1L : m.getProfileId()).orElse(null),
                dbqProfileDetail(session, m.getTeamId()));
        withCheckFlag(session, List.of(out));
        return ok(out);
    }

    /**
     * Kaydetmeden deneme ("Sorguyu dene") — taslağın bağlantısı + sorgusu + kurallarıyla tek çalıştırma; hiçbir şey yazmaz.
     * Yanıtta SATIR VERİSİ YOK (ilke: izleme bir veri çekme aracı değildir): yalnız durum, süre, satır sayısı, kolon ADLARI,
     * kural sonuçları ve güvenlik denetimi. Oturum başına {@value #DBQUERY_TEST_COOLDOWN_SECONDS} sn bekleme (dakikada ≤ 6) +
     * kullanıcı başına KÜME çapında saatlik sınır ({@code site.monitor.dbquery.test-per-hour}, "Maliyeti denetle" ve "Şimdi
     * kontrol et" ile ortak sayaç — inceleme 2026-10-31, K3 / O-3): deneme başına ≤ {@value DbQueryRules#MAX_RULES} kural
     * değeri, saatte N deneme. Yürütülmeyen (meşgul) deneme sayılmaz (D-5).
     */
    @PostMapping("/dbquery/test")
    public ResponseEntity<Map<String, Object>> testDbQuery(@RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        // Bağlantı ve (varsa) izleme KENDİ kapsamla kullanılabilmeli (K2): değişim kuralının "önceki çalıştırması" monitor_id'nin
        // izlemesinden okunur — paylaşımla erişilen izleme 403, görülemeyen 404 (dbqUsableProfile)
        DbConnectionProfile profile = dbqUsableProfile(session, body);
        Long monitorId = dbqLong(dbqVal(body, "monitor_id"));
        DbQueryMonitor draft = new DbQueryMonitor();
        draft.setName("test");
        draft.setTeamId(profile.getTeamId());
        draft.setProfileId(profile.getId());
        draft.setMailIncludeRows(false);   // deneme mail / alarm satırı seçmez — satır verisi bellekte bile tutulmasın
        Map<String, String> errs = new LinkedHashMap<>();
        if (!dbqHas(body, "sql_text")) errs.put("sql_text", com.sitemonitor.util.Msg.t("Denenecek sorguyu yazın.", "Write the query to test."));
        applyDbQueryFields(draft, body, false, errs);
        errs.remove("purpose");            // deneme amaç istemez
        draft.setMailIncludeRows(false);
        List<Map<String, Object>> violations = dbqGuard(draft, profile, true, errs);
        throwDbqErrors(errs, violations, null);
        dbqConnectionGate(profile);
        dbqCooldown(session, DBQUERY_TEST_AT, DBQUERY_TEST_COOLDOWN_SECONDS);
        var quotaTicket = dbqHourlyQuota(session, DBQUERY_TEST_AT);
        auditService.recordAction("MONITOR_TEST", session, "DBQUERY_MONITOR", "test",
                AuditDetail.of("kind", "query", "profile_id", profile.getId(), "db_type", profile.getDbType(),
                        "sql_len", draft.getSqlText() == null ? 0 : draft.getSqlText().length(),
                        "sql_hash", dbqSqlHash(draft.getSqlText())), null);
        DbQueryCheckerService.Result r = dbqChecker().test(draft, monitorId);
        if (r != null && DbQueryCheckerService.STATUS_SKIPPED.equals(r.status())) {
            // Deneme YÜRÜTÜLMEDİ (izin alınamadı): oturum beklemesi ve saatlik hak geri verilir (D-5)
            session.removeAttribute(DBQUERY_TEST_AT);
            dbqHourlyRefund(quotaTicket);
            dbqSkippedRefusal(r.failureReason(), r.error());
            throw DbQueryApiException.tooMany("DBQUERY_BUSY", com.sitemonitor.util.Msg.t(
                    "Veritabanı şu an başka sorguları çalıştırıyor (eşzamanlılık sınırı dolu); deneme yapılmadı. Birkaç saniye sonra yeniden deneyin.",
                    "The database is busy with other queries (concurrency limit reached); the test didn't run. Try again in a few seconds."), 10);
        }
        Map<String, Object> out = dbqTestResult(r);
        // r177 (Ö-6): sonuç kolonlarından hassas olabilenler (maskeli olmayan) — maske ÖNERİSİ; satır verisi yok
        List<String> resultCols = new ArrayList<>();
        if (r != null && r.columnInfo() != null) for (DbQueryRunner.Column c : r.columnInfo()) resultCols.add(c.name());
        out.put("suggested_masks", dbqSuggestedMasks(resultCols, draft));
        // Uyarılar izlemenin KAYDEDİLECEK ayarıyla (deneme kendisi satır seçmez): "satırları maile ekle" gövdedeki değer
        // (yoksa açık); mail kolonu kipi gönderilmediyse yeni izlemede SELECTED, var olan izlemede bugünkü davranış (FIRST_N)
        Object rowsRaw = dbqVal(body, "mail_include_rows");
        draft.setMailIncludeRows(!(Boolean.FALSE.equals(rowsRaw) || "false".equalsIgnoreCase(String.valueOf(rowsRaw))));
        if (!dbqHas(body, "mail_columns_mode") && monitorId == null) draft.setMailColumnsMode(DbQueryMonitor.MAIL_COLUMNS_SELECTED);
        out.put("warnings", dbqWarnings(draft, profile, r == null || r.columnInfo() == null || r.columnInfo().isEmpty() ? null : resultCols));
        draft.setMailIncludeRows(false);
        DbQuerySqlGuard.Result g = dbqGuardResult(draft.getSqlText(), profile);
        Map<String, Object> guard = new LinkedHashMap<>();
        guard.put("ok", g != null && g.ok());
        guard.put("violations", com.sitemonitor.service.dbquery.DbQueryTemplateService.violations(g));
        guard.put("tables", g == null || g.tables() == null ? List.of() : g.tables());
        out.put("guard", guard);
        if (Boolean.TRUE.equals(dbqVal(body, "with_plan"))) out.put("plan", dbqPlanApi(dbqPlan(profile, draft.getSqlText())));
        return ok(out);
    }

    /** Canlı yazım denetimi (veritabanına GİTMEZ) — istemci 400 ms geciktirir. */
    @PostMapping("/dbquery/sql-check")
    public ResponseEntity<Map<String, Object>> dbQuerySqlCheck(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Object sqlRaw = body == null ? null : body.get("sql");
        String sql = sqlRaw == null ? "" : sqlRaw.toString();
        // Uzunluk ayrıştırmadan ÖNCE kesilir (CLAUDE.md "no unbounded … on untrusted data")
        if (sql.length() > 2 * DbQuerySqlGuard.MAX_SQL_CHARS) throw DbQueryApiException.field(null, "sql", com.sitemonitor.util.Msg.t(
                "Sorgu çok uzun (en çok " + DbQuerySqlGuard.MAX_SQL_CHARS + " karakter).", "The query is too long (at most " + DbQuerySqlGuard.MAX_SQL_CHARS + " characters)."));
        DbType type = DbType.parse(body == null || body.get("db_type") == null ? null : body.get("db_type").toString());
        DbQuerySqlGuard.Result g;
        try (var ticket = dbqInteractive(session, com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Kind.CHECK)) {
            g = DbQuerySqlGuard.check(sql, type == null ? DbType.POSTGRESQL : type);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", g != null && g.ok());
        out.put("violations", com.sitemonitor.service.dbquery.DbQueryTemplateService.violations(g));
        out.put("tables", g == null || g.tables() == null ? List.of() : g.tables());
        out.put("db_type", (type == null ? DbType.POSTGRESQL : type).name());
        // r177: biçim uyarıları (engellemez) — SELECT *; gövdede kurallar varsa COUNT tuzağı
        List<DbQueryRules.Rule> rules = List.of();
        if (body != null && body.get("rules") instanceof List<?> rl && rl.size() <= DbQueryRules.MAX_RULES) {
            DbQueryRules.Parsed parsed = DbQueryRules.fromApi(rl);
            if (parsed.rules() != null) rules = parsed.rules();
        }
        out.put("warnings", dbqShapeWarnings(g == null ? null : g.shape(), rules));
        return ok(out);
    }

    /**
     * Tek tıkla güvenli düzeltme (2026-11-05, dbq2 B2): {@code ADD_NOLOCK} (MSSQL) ve {@code ADD_ROW_LIMIT} önerileri
     * ({@link com.sitemonitor.service.dbquery.DbQuerySqlFix}). Veritabanına GİTMEZ, saatlik deneme kotasını harcamaz, kayıt
     * değiştirmez (denetim yok — {@code AuditCoverageTest.EXEMPT}). İzin = deneme ucu izni ({@code monitoring.crud/edit}).
     * Önerilen her sorgu sunucuda güvenlik denetiminden GEÇER; geçmeyen öneri dönmez ({@code skipped} nedeniyle).
     */
    @PostMapping("/dbquery/sql-fix")
    public ResponseEntity<Map<String, Object>> dbQuerySqlFix(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Object sqlRaw = body == null ? null : body.get("sql");
        String sql = sqlRaw == null ? "" : sqlRaw.toString();
        // Uzunluk çözümlemeden ÖNCE kesilir (CLAUDE.md "no unbounded … on untrusted data")
        if (sql.length() > 2 * DbQuerySqlGuard.MAX_SQL_CHARS) throw DbQueryApiException.field(null, "sql", com.sitemonitor.util.Msg.t(
                "Sorgu çok uzun (en çok " + DbQuerySqlGuard.MAX_SQL_CHARS + " karakter).", "The query is too long (at most " + DbQuerySqlGuard.MAX_SQL_CHARS + " characters)."));
        Integer limit = com.sitemonitor.service.dbquery.DbQuerySqlFix.rowLimitOrNull(body == null ? null : body.get("row_limit"));
        if (limit == null) throw DbQueryApiException.field(null, "row_limit", com.sitemonitor.util.Msg.t(
                "Satır sınırı " + com.sitemonitor.service.dbquery.DbQuerySqlFix.MIN_ROW_LIMIT + " ile "
                        + com.sitemonitor.service.dbquery.DbQuerySqlFix.MAX_ROW_LIMIT + " arasında bir tam sayı olmalı.",
                "The row limit must be a whole number between " + com.sitemonitor.service.dbquery.DbQuerySqlFix.MIN_ROW_LIMIT
                        + " and " + com.sitemonitor.service.dbquery.DbQuerySqlFix.MAX_ROW_LIMIT + "."));
        // dbq2 inceleme D10: tür ZORUNLU — PostgreSQL varsayılırsa MSSQL sorgusuna LIMIT önerilir (SQL Server'da çalışmaz)
        DbType type = DbType.parse(body == null || body.get("db_type") == null ? null : body.get("db_type").toString());
        if (type == null) throw DbQueryApiException.field(null, "db_type", com.sitemonitor.util.Msg.t(
                "Veritabanı türü gerekli (POSTGRESQL, MSSQL, ORACLE ya da MYSQL).", "The database type is required (POSTGRESQL, MSSQL, ORACLE or MYSQL)."));
        com.sitemonitor.service.dbquery.DbQuerySqlFix.Result r;
        try (var ticket = dbqInteractive(session, com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Kind.FIX)) {
            r = com.sitemonitor.service.dbquery.DbQuerySqlFix.fixes(sql, type, limit);
        }
        List<Map<String, Object>> fixes = new ArrayList<>();
        for (var f : r.fixes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", f.code());
            m.put("sql", f.sql());
            m.put("changed", f.changed());
            m.put("note", f.note());
            List<Map<String, Object>> edits = new ArrayList<>();
            for (var e : f.edits()) {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("at", e.at());
                em.put("line", e.line());
                em.put("column", e.column());
                em.put("text", e.text());
                edits.add(em);
            }
            m.put("edits", edits);
            fixes.add(m);
        }
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (var sk : r.skipped()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", sk.code());
            m.put("reason", sk.reason());
            m.put("note", sk.note());
            skipped.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fixes", fixes);
        out.put("skipped", skipped);
        out.put("db_type", (type == null ? DbType.POSTGRESQL : type).name());
        out.put("row_limit", limit);
        return ok(out);
    }

    /** "Maliyeti denetle" — planı okur, sorguyu ÇALIŞTIRMAZ (PostgreSQL EXPLAIN / MSSQL SHOWPLAN; Oracle desteklenmez). */
    @PostMapping("/dbquery/plan-check")
    public ResponseEntity<Map<String, Object>> dbQueryPlanCheck(@RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        if (!dbqHas(body, "sql_text") && body.containsKey("sql")) body.put("sql_text", body.get("sql"));
        DbConnectionProfile profile = dbqUsableProfile(session, body);
        String sql = body.get("sql_text") == null ? "" : body.get("sql_text").toString();
        DbQueryMonitor probe = new DbQueryMonitor();
        probe.setSqlText(sql);
        Map<String, String> errs = new LinkedHashMap<>();
        if (sql.isBlank()) errs.put("sql_text", com.sitemonitor.util.Msg.t("Denetlenecek sorguyu yazın.", "Write the query to check."));
        List<Map<String, Object>> violations = sql.isBlank() ? null : dbqGuard(probe, profile, true, errs);
        throwDbqErrors(errs, violations, null);
        dbqConnectionGate(profile);
        dbqCooldown(session, DBQUERY_PLAN_AT, DBQUERY_PLAN_COOLDOWN_SECONDS);
        dbqHourlyQuota(session, DBQUERY_PLAN_AT);
        auditService.recordAction("MONITOR_TEST", session, "DBQUERY_MONITOR", "test",
                AuditDetail.of("kind", "plan", "profile_id", profile.getId(), "db_type", profile.getDbType(),
                        "sql_len", sql.length(), "sql_hash", dbqSqlHash(sql)), null);
        return ok(dbqPlanApi(dbqPlan(profile, sql)));
    }

    /** Zamanlama önizlemesi: sonraki 10 çalışma (UTC ISO) + etkin aralık; hesap saf (veritabanına gitmez). */
    @PostMapping("/dbquery/schedule-preview")
    public ResponseEntity<Map<String, Object>> dbQuerySchedulePreview(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<String, Object> src = new LinkedHashMap<>();
        for (String k : DBQUERY_SCHEDULE_KEYS) if (body != null && dbqHas(body, k)) src.put(k, dbqVal(body, k));
        Instant now = Instant.now();
        java.util.Set<java.time.LocalDate> holidays = dbqHolidays();
        DbQuerySchedule.Spec spec = DbQuerySchedule.fromApi(src);
        List<DbQuerySchedule.FieldError> errors = DbQuerySchedule.validate(spec, dbqMinInterval(), now, holidays);
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> errOut = new ArrayList<>();
        boolean neverRuns = false;
        for (DbQuerySchedule.FieldError fe : errors == null ? List.<DbQuerySchedule.FieldError>of() : errors) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("field", fe.field());
            e.put("code", fe.code());
            e.put("message", fe.message());
            errOut.add(e);
            if ("DBQUERY_SCHEDULE_NEVER_RUNS".equals(fe.code())) neverRuns = true;
        }
        List<String> next = new ArrayList<>();
        Long effective = null;
        if (errOut.isEmpty()) {
            for (Instant t : DbQuerySchedule.nextRuns(spec, now, 10, holidays)) next.add(ISO.format(t));
            effective = DbQuerySchedule.effectiveIntervalSeconds(spec, now, holidays);
            neverRuns = next.isEmpty();
        }
        out.put("valid", errOut.isEmpty());
        out.put("errors", errOut);
        out.put("next", next);
        out.put("effective_interval_seconds", effective);
        out.put("never_runs", neverRuns);
        return ok(out);
    }

    @GetMapping("/dbquery/{id}/history")
    public ResponseEntity<?> dbQueryHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(required = false) String only,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        // İzin denetimi varlık denetiminden ÖNCE: yetkisiz çağıran id sayımı yapamasın
        permissionService.require(session, "monitoring.read", "view");
        DbQueryMonitor mon = dbqRepo().findById(id).orElse(null);
        if (mon == null) return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        DbQueryCheckRepository checks = dbqCheckRepo();
        // Ortak geçmiş kutucukları ("Hatalı" + erişilebilirlik) ve status=fail süzgeci = YALNIZ çalıştırılamayan sorgu (ok=false):
        // kural ihlali bir kesinti değildir (kart SLA'sı, sparkline ve günlük özetle aynı ölçü). Sayfanın kendi "yalnız sorunlu"
        // anahtarı (only=problem) listeyi ihlal YA DA hata (status <> 'OK') satırlarına süzer; sayaçlar değişmez.
        boolean onlyProblem = "problem".equalsIgnoreCase(only);
        String effStatus = onlyProblem || "fail".equalsIgnoreCase(only) ? "fail" : status;
        var src = new CheckHistoryService.Source<Map<String, Object>>() {
            public org.springframework.data.domain.Page<Map<String, Object>> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                var rows = !fail ? checks.findByMonitorIdAndCheckedAtBetween(id, f, t, p)
                        : onlyProblem ? checks.findByMonitorIdAndStatusNotAndCheckedAtBetween(id, DbQueryCheck.STATUS_OK, f, t, p)
                        : checks.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p);
                return rows.map(MonitoringController::dbqCheckRow);
            }
            public long total(String f, String t) { return checks.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return checks.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return !fail || !onlyProblem; }   // PF2 #10: "sorunlu" süzgecinde sayfa (status ≠ OK) ≠ fail() (ok = false)
            public Long errors(String f, String t) { return checks.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            public List<Object[]> histogram(String f, String t, int len) { return checks.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return checks.historyBounds(id); }
        };
        List<CsvColumn<Map<String, Object>>> cols = List.of(
                new CsvColumn<>("checked_at", r -> r.get("checked_at")),
                new CsvColumn<>("ok", r -> r.get("ok")),
                new CsvColumn<>("status", r -> r.get("status")),
                new CsvColumn<>("breach_level", r -> r.get("breach_level")),
                new CsvColumn<>("duration_ms", r -> r.get("duration_ms")),
                new CsvColumn<>("row_count", r -> r.get("row_count")),
                new CsvColumn<>("row_count_capped", r -> r.get("row_count_capped")),
                new CsvColumn<>("metric_value", r -> r.get("metric_value")),
                new CsvColumn<>("slow", r -> r.get("slow")),
                new CsvColumn<>("manual", r -> r.get("manual")),
                new CsvColumn<>("failure_reason", r -> r.get("failure_reason")),
                new CsvColumn<>("error", r -> r.get("error")));
        return runHistory(session, mon.getTeamId(), src, "dbquery", mon.getName(), DBQUERY_ALERT_TYPES,
                from, to, days, effStatus, page, size, format, "dbquery-history-" + id, cols, response);
    }

    /**
     * Grafik serisi — {@code metric}: {@code duration} (varsayılan, sorgu süresi ms), {@code value} (ilk sayısal kuralın ölçtüğü
     * değer) ya da {@code rows} (dönen satır). Aynı huniden (buildResponseSeries) geçer; HATA (FAIL) çalıştırmasının değeri seriye
     * GİRMEZ (kesinti ayrı işaretle sayılır). Kova noktalarına ek: {@code row_count} / {@code metric_value} ortalaması ve kovanın
     * en kötü durumu ({@code status}: FAIL > BREACH > OK).
     */
    @GetMapping("/dbquery/{id}/response-series")
    public ResponseEntity<Map<String, Object>> dbQuerySeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "duration") String metric, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        DbQueryMonitor mon = dbqRepo().findById(id).orElse(null);
        if (mon == null) return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        String m = metric == null ? "duration" : metric.toLowerCase(java.util.Locale.ROOT);
        int col = switch (m) { case "value" -> 3; case "rows" -> 2; default -> 1; };
        // seriesRaw: [checkedAt, durationMs, rowCount, metricValue, ok, status]
        List<Object[]> raw = dbqCheckRepo().seriesRaw(id, range[0], range[1], SERIES_RAW_CAP);
        List<Object[]> projected = new ArrayList<>(raw.size());
        for (Object[] r : raw) {
            boolean up = !Boolean.FALSE.equals(r[4]);
            Object v = up ? r[col] : null;
            projected.add(new Object[]{ r[0], v instanceof Number n ? Long.valueOf(Math.round(n.doubleValue())) : null, up });
        }
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(projected, range[0], range[1], false));
        dbqDecorateSeries(out, raw, range[0], range[1]);
        out.put("metric", "value".equals(m) || "rows".equals(m) ? m : "duration");
        // r177 (Ö-8): ölçülen değer grafiğinde eşik çizgileri — değeri belirleyen (ilk sayısal) kuralın uyarı / kritik eşikleri
        if ("value".equals(m)) out.put("thresholds", dbqSeriesThresholds(mon));
        if ("rows".equals(m)) out.put("unit", "rows");
        else if ("value".equals(m)) out.put("unit", "value");
        // dbq2 C2: grafikte gölgeli alarm dönemleri + değişiklik işaretleri (okunamazsa null — asla uydurma boş liste)
        putSeriesMarks(out, session, MonitorHistoryService.DBQUERY, mon.getId(), mon.getName(), DBQUERY_ALERT_TYPES,
                ownerCtx(mon.getId(), mon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    /** Grafik eklerinin üst sınırı (alarm dönemi / değişiklik işareti). */
    static final int DBQUERY_SERIES_MARKS_MAX = 200;

    /**
     * Aralıkla KESİŞEN bu izlemenin alarmları ({@code findOverlappingNewest} — Kontrol Geçmişi ile aynı kural, veritabanında
     * sınırlı okuma): {@code [{from, to, level, type}]}, eskiden yeniye, en yeni {@value #DBQUERY_SERIES_MARKS_MAX}. Alarm anahtarı
     * türün anahtarıdır (url / host / domain / ad); sahiplik bağlamı başka (silinmiş, aynı anahtarlı) izlemenin alarmını eler.
     * {@code to} null = hâlâ açık. Okunamazsa null. (dbq2 C2 → İ1 madde 5, 2026-12-03: tüm türler.)
     */
    private List<Map<String, Object>> seriesAlarms(Long monitorId, String key, java.util.Collection<String> types,
            Map<String, Object> owner, String from, String to) {
        if (key == null || key.isBlank() || types == null || types.isEmpty()) return List.of();
        try {
            List<AlertEvent> rows = new ArrayList<>();
            // Veritabanında sınırlı (D12): en yeni 2 × üst sınır satır — sahiplik süzgecinin elediği (aynı anahtarlı, silinmiş başka
            // izlemenin) alarmlara pay; süzgeçten sonra en çok üst sınır kadar
            for (AlertEvent a : alertEventRepo.findOverlappingNewest(key, types, from, to,
                    org.springframework.data.domain.PageRequest.of(0, 2 * DBQUERY_SERIES_MARKS_MAX))) {
                if (owner != null && !EscalationService.closableBy(a, owner)) continue;
                rows.add(a);
                if (rows.size() >= DBQUERY_SERIES_MARKS_MAX) break;   // sorgu yeniden eskiye — en yeniler kalır
            }
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (int i = rows.size() - 1; i >= 0; i--) {
                AlertEvent a = rows.get(i);
                boolean resolved = Boolean.TRUE.equals(a.getResolved());
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("from", a.getCreatedAt());
                // Kapanmış ama kapanış anı yazılmamış eski satır "hâlâ açık" görünmesin: dönem açılış anında biter
                r.put("to", resolved ? (a.getResolvedAt() != null ? a.getResolvedAt() : a.getCreatedAt()) : null);
                r.put("level", a.getAlertLevel());
                r.put("type", a.getAlertType());
                out.add(r);
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("İzleme grafiği alarm dönemleri okunamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Aralıktaki değişiklik geçmişi satırları: {@code [{at, event, fields}]}, eskiden yeniye, en yeni
     * {@value #DBQUERY_SERIES_MARKS_MAX}; {@code fields} = değişen alanların ANAHTARLARI (değer YOK — sorgu metni, kural, parola
     * izi gönderilmez). Okunamazsa null.
     */
    private List<Map<String, Object>> seriesChanges(String kind, Long monitorId, String from, String to) {
        if (monitorId == null || kind == null) return List.of();
        try {
            List<Object[]> rows = changeLogRepo.changeMarks(kind, monitorId, from, to, DBQUERY_SERIES_MARKS_MAX);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (int i = rows.size() - 1; i >= 0; i--) {
                Object[] r = rows.get(i);
                if (r == null || r.length < 3) continue;
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("at", r[0]);
                c.put("event", r[1]);
                c.put("fields", dbqChangedFields(r[2] == null ? null : r[2].toString()));
                out.add(c);
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("İzleme grafiği değişiklik işaretleri okunamadı (#{}): {}", monitorId, e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Grafik olay katmanı (İ1 madde 5): alarm dönemleri YALNIZ alarm okuma izni ({@code alerts.read/view}) olan oturuma eklenir —
     * izni olmayanın yanıtında {@code alarms} anahtarı hiç yoktur (grafik bugünkü gibi alarm katmanı çizmez; "okunamadı" da demez).
     * Değişiklik işaretleri izlemenin okuma kapısıyla (çağıran zaten denetledi) gelir. {@code extraChanges} (Sayfa Hızı ölçüm kipi)
     * değişiklik listesine ZAMANA göre eklenir; değişiklik okunamazsa {@code changes} null kalır (kip işaretleri de çizilmez —
     * yarım liste "olay yok" sanılmasın).
     */
    private void putSeriesMarks(Map<String, Object> out, HttpSession session, String changeKind, Long monitorId, String key,
            java.util.Collection<String> types, Map<String, Object> owner, String from, String to,
            List<Map<String, Object>> extraChanges) {
        if (permissionService.allows(session, "alerts.read", "view")) {
            out.put("alarms", seriesAlarms(monitorId, key, types, owner, from, to));
        }
        List<Map<String, Object>> changes = seriesChanges(changeKind, monitorId, from, to);
        if (changes != null && extraChanges != null && !extraChanges.isEmpty()) {
            List<Map<String, Object>> merged = new ArrayList<>(changes);
            merged.addAll(extraChanges);
            merged.sort(java.util.Comparator.comparing(m -> String.valueOf(m.get("at"))));
            if (merged.size() > DBQUERY_SERIES_MARKS_MAX) merged = new ArrayList<>(merged.subList(merged.size() - DBQUERY_SERIES_MARKS_MAX, merged.size()));
            changes = merged;
        }
        out.put("changes", changes);
    }

    /** Değişiklik JSON'unun ({@code {"alan":{"from":…,"to":…}}}) üst düzey anahtarları — en çok 100; çözülemezse boş. */
    static List<String> dbqChangedFields(String json) {
        if (json == null || json.isBlank() || json.length() > 500_000) return List.of();
        try {
            com.fasterxml.jackson.databind.JsonNode n = SCRIPTED_MAPPER.readTree(json);
            if (n == null || !n.isObject()) return List.of();
            List<String> out = new ArrayList<>();
            java.util.Iterator<String> it = n.fieldNames();
            while (it.hasNext() && out.size() < 100) out.add(it.next());
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Eşik denemesi: kullanıcı başına (bu pod) son 1 dk'daki başlangıçlar — yük sınırı (veritabanına gitmez). */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<Long>> dbqBacktestStarts =
            new java.util.concurrent.ConcurrentHashMap<>();
    static final int DBQUERY_BACKTEST_PER_MINUTE = 6;
    /** Eşik denemesinin okuduğu en çok satır (90 gün × dakikalık izleme sığar) ve süre bütçesi. */
    static final int DBQUERY_BACKTEST_MAX_ROWS = 150_000, DBQUERY_BACKTEST_PAGE = 2_000;
    static final long DBQUERY_BACKTEST_BUDGET_MS = 15_000;
    /** Eşik denemesinde tutulan satırların karakter tavanı (kural JSON'u + karma) — bellek sınırı; aşınca en eski kısım kesilir. */
    static final long DBQUERY_BACKTEST_MAX_CHARS = 32L * 1024 * 1024;
    /** Okuma süre bütçesi (ms) ve satır tavanı — testte değiştirilebilir. */
    long dbqBacktestBudgetMs = DBQUERY_BACKTEST_BUDGET_MS;
    int dbqBacktestMaxRows = DBQUERY_BACKTEST_MAX_ROWS;
    static final Set<Integer> DBQUERY_BACKTEST_DAYS = Set.of(7, 30, 90);
    /**
     * Pod başına aynı anda koşan eşik denemesi (arka uç inceleme 2026-11-15): bir deneme okuduğu satırları değerlendirmeden
     * önce bellekte tutar (≤ {@value #DBQUERY_BACKTEST_MAX_ROWS} satır / {@value #DBQUERY_BACKTEST_MAX_CHARS} karakter ≈
     * 100 MB) — kullanıcı başına dakika sınırı tek başına birkaç kullanıcının aynı anda yarım GB tutmasını önlemez. Dolu →
     * beklemeden 429 {@code DBQUERY_BACKTEST_BUSY} + {@code Retry-After}; reddedilen istek kullanıcının dakika hakkını harcamaz.
     */
    static final int DBQUERY_BACKTEST_CONCURRENCY = 2;
    static final long DBQUERY_BACKTEST_BUSY_RETRY_S = 5;
    /** Yük sınırı (pod belleği) — testte izinler tutulabilir. */
    final java.util.concurrent.Semaphore dbqBacktestSlots = new java.util.concurrent.Semaphore(DBQUERY_BACKTEST_CONCURRENCY);

    /**
     * Geriye dönük eşik denemesi (r177, Ö-8): SAKLI zamanlanmış çalıştırmaların kural ölçümleri YENİ kurallarla yeniden
     * değerlendirilir ({@link com.sitemonitor.service.dbquery.DbQueryBacktest}) — veritabanına sorgu YOK, satır verisi YOK.
     * İzin = izlemeyi düzenleme ({@code monitoring.crud/edit} + takımı işletebilme; paylaşımla EDIT de); görülemeyen izleme
     * 404. Saatlik deneme hakkından DÜŞMEZ; pod başına kullanıcı başına {@value #DBQUERY_BACKTEST_PER_MINUTE}/dk yük sınırı.
     * Gövde {@code {rules, rule_logic, days}} (kurallar / birleşim yoksa izlemenin kayıtlıları; gün 7 | 30 | 90).
     */
    @PostMapping("/dbquery/{id}/backtest")
    public ResponseEntity<Map<String, Object>> dbQueryBacktest(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> raw,
                                                               HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        DbQueryMonitor mon = dbqRepo().findById(id).orElse(null);
        if (mon == null || !SessionScope.canViewMonitoring(session, mon.getTeamId())) {
            return notFound(com.sitemonitor.util.Msg.t("Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
        }
        if (!canOperateTeam(session, mon.getTeamId())) throw new SecurityException(com.sitemonitor.util.Msg.t(
                "Bu izlemenin eşiklerini deneme yetkiniz yok — izlemeyi düzenleyebilen kişi deneyebilir.",
                "You can't try thresholds on this monitor — whoever can edit the monitor can."));
        Map<String, Object> body = raw == null ? new LinkedHashMap<>() : dbqBody(raw);
        Map<String, String> errs = new LinkedHashMap<>();
        int days = 30;
        Object dv = dbqVal(body, "days");
        if (dv != null) {
            Integer d = dbqInt(dv);
            if (d == null || !DBQUERY_BACKTEST_DAYS.contains(d)) {
                errs.put("days", com.sitemonitor.util.Msg.t("Deneme süresi 7, 30 ya da 90 gün olmalı.", "The period must be 7, 30 or 90 days."));
            } else {
                days = d;
            }
        }
        List<DbQueryRules.Rule> rules;
        if (dbqHas(body, "rules")) {
            Object rr = dbqVal(body, "rules");
            if (rr instanceof List<?> l && l.size() > DbQueryRules.MAX_RULES) {
                errs.put("rules", com.sitemonitor.util.Msg.t("En çok " + DbQueryRules.MAX_RULES + " kural eklenebilir.",
                        "At most " + DbQueryRules.MAX_RULES + " rules can be added."));
                rules = List.of();
            } else {
                DbQueryRules.Parsed parsed = DbQueryRules.fromApi(rr == null ? List.of() : rr);
                if (parsed.errors() != null) for (DbQueryRules.FieldError fe : parsed.errors()) errs.putIfAbsent(fe.field(), fe.message());
                rules = parsed.rules() == null ? List.of() : parsed.rules();
            }
        } else {
            rules = DbQueryRules.fromJson(mon.getRulesJson());
        }
        String logic = mon.getRuleLogic() == null ? DbQueryMonitor.LOGIC_ANY : mon.getRuleLogic();
        if (dbqHas(body, "rule_logic")) {
            Object v = dbqVal(body, "rule_logic");
            String sl = v == null ? DbQueryMonitor.LOGIC_ANY : v.toString().trim().toUpperCase(java.util.Locale.ROOT);
            if (!DbQueryMonitor.LOGIC_ANY.equals(sl) && !DbQueryMonitor.LOGIC_ALL.equals(sl)) {
                errs.put("rule_logic", com.sitemonitor.util.Msg.t("Kural birleşimi ANY (herhangi biri) ya da ALL (hepsi) olmalı.",
                        "The rule logic must be ANY (any rule) or ALL (all rules)."));
            } else {
                logic = sl;
            }
        }
        if (rules.isEmpty() && !errs.containsKey("rules") && errs.keySet().stream().noneMatch(k -> k.startsWith("rules")))
            errs.put("rules", com.sitemonitor.util.Msg.t("Denenecek en az bir kural gerekli.", "At least one rule is needed to try."));
        throwDbqErrors(errs, null, null);
        // Eşzamanlılık kapısı ÖNCE: dolu kapının reddi dakika hakkından düşmez; hak dolu ise izin hemen bırakılır
        if (!dbqBacktestSlots.tryAcquire()) {
            throw DbQueryApiException.tooMany("DBQUERY_BACKTEST_BUSY", com.sitemonitor.util.Msg.t(
                    "Eşik denemesi şu an yoğun (bu sunucuda aynı anda en çok " + DBQUERY_BACKTEST_CONCURRENCY
                            + " deneme koşar); birkaç saniye sonra yeniden deneyin.",
                    "Threshold tries are busy right now (at most " + DBQUERY_BACKTEST_CONCURRENCY
                            + " run at once on this server); try again in a few seconds."), DBQUERY_BACKTEST_BUSY_RETRY_S);
        }
        try {
            dbqBacktestRate(session);
            return dbqRunBacktest(id, mon, rules, logic, days);
        } finally {
            dbqBacktestSlots.release();
        }
    }

    /** Eşik denemesinin okuma + değerlendirme gövdesi — çağıran eşzamanlılık iznini tutar. */
    private ResponseEntity<Map<String, Object>> dbqRunBacktest(Long id, DbQueryMonitor mon, List<DbQueryRules.Rule> rules,
                                                               String logic, int days) {
        Instant now = Instant.now();
        Instant from = now.minus(java.time.Duration.ofDays(days));
        DbQueryCheckRepository checks = dbqCheckRepo();
        // Geri bakış (dbq2 inceleme D1): mevsimsel kurallar ZAMANLA, mevsimsiz akıllı kurallar canlıyla AYNI çalıştırma SAYISIYLA
        long lookback = com.sitemonitor.service.dbquery.DbQueryBacktest.lookbackMs(rules, mon.getIntervalSeconds());
        Instant readStart = from.minusMillis(lookback);
        int lookbackRuns = com.sitemonitor.service.dbquery.DbQueryBacktest.lookbackRuns(rules);
        if (lookbackRuns > 0) {
            List<String> before = checks.backtestRunsBefore(id, ISO.format(from),
                    PageRequest.of(0, lookbackRuns));
            Instant oldest = before == null || before.isEmpty() ? null
                    : com.sitemonitor.service.dbquery.DbQueryCheckerService.parseIso(before.get(before.size() - 1));
            if (oldest != null && oldest.isBefore(readStart)) readStart = oldest;
        }
        String readFrom = ISO.format(readStart);
        // Okuma YENİDEN ESKİYE (kapı incelemesi 2026-11-15): satır tavanı, bellek tavanı ya da süre bütçesi biterse kesilen
        // EN ESKİ kısımdır — en yeni çalıştırmalar her zaman değerlendirilir. Okunan satırlar (checked_at, id) sırasına dizilip
        // beslenir (deneme ileri yönlü durumludur; bellek tavanı + pod başına eşzamanlılık kapısı). Sayfalar
        // (monitor_id, checked_at) dizininden okunur.
        boolean truncated = false;
        List<Object[]> buf = new ArrayList<>();
        long chars = 0;
        String upper = DbQueryCheckRepository.BACKTEST_NO_UPPER;
        String lastHash = null;   // ardışık satırların sorgu karması çoğunlukla aynı → tek nesne tutulur (bellek)
        long deadline = System.currentTimeMillis() + dbqBacktestBudgetMs;
        read:
        while (true) {
            List<Object[]> page;
            try {
                page = checks.backtestPageDesc(id, readFrom, upper, DBQUERY_BACKTEST_PAGE);
            } catch (org.springframework.dao.DataAccessException e) {
                if (buf.isEmpty()) throw e;   // ilk sayfa okunamadı: deneme yapılamadı (hata yanıtı)
                log.info("Eşik denemesi sayfası okunamadı (izleme {}): {} — okunan en yeni {} satır değerlendirilir",
                        id, e.getClass().getSimpleName(), buf.size());
                truncated = true;
                break;
            }
            if (page == null || page.isEmpty()) break;
            boolean full = page.size() >= DBQUERY_BACKTEST_PAGE;
            int keep = page.size();
            String last = page.get(keep - 1)[1] == null ? null : page.get(keep - 1)[1].toString();
            if (full && last != null) {
                // Sondaki aynı anlı satırlar bırakılır; sonraki sayfa o andan (dahil) başlar → aynı saniyedeki satır kaybolmaz
                while (keep > 0 && last.equals(String.valueOf(page.get(keep - 1)[1]))) keep--;
                if (keep == 0) {   // tüm sayfa aynı saniye (tek izlemede olanaksız): ilerleme yok → kısmi bitir
                    truncated = true;
                    break;
                }
            }
            for (int i = 0; i < keep; i++) {
                Object[] r = page.get(i);
                if (buf.size() >= dbqBacktestMaxRows || chars >= DBQUERY_BACKTEST_MAX_CHARS) {
                    truncated = true;   // tavan dolu ve daha eski satır var
                    // En eski saniye ya tamamen alınır ya hiç (inceleme 2026-11-15): aynı anlı satırlar sorguda sırasız
                    // gelir; kesim o saniyenin ortasına düşerse hangisinin kaldığı değişirdi. Hepsi silinecekse dokunulmaz.
                    String cutAt = String.valueOf(r[1]);
                    int k = buf.size();
                    while (k > 0 && cutAt.equals(String.valueOf(buf.get(k - 1)[1]))) k--;
                    if (k > 0) buf.subList(k, buf.size()).clear();
                    break read;
                }
                if (r[4] != null && r[4].equals(lastHash)) r[4] = lastHash;
                else lastHash = r[4] == null ? null : r[4].toString();
                r[3] = null;   // durum metni denemede kullanılmaz
                buf.add(r);
                chars += 64L + (r[4] == null ? 0 : r[4].toString().length()) + (r[5] == null ? 0 : r[5].toString().length());
            }
            if (!full) break;
            upper = last;
            if (System.currentTimeMillis() > deadline) {
                truncated = true;
                break;
            }
        }
        // Zaman sırası (checked_at, id) — aynı saniyedeki satırlar kimlikle sıralanır (inceleme 2026-11-15: sayfa sorgusu
        // aynı anlı satırları belirsiz sırada döner; değişim kuralının "önceki" satırı denemeden denemeye değişebilirdi)
        buf.sort(BACKTEST_ROW_ORDER);
        com.sitemonitor.service.dbquery.DbQueryBacktest bt = new com.sitemonitor.service.dbquery.DbQueryBacktest(
                rules, logic, dbqSqlHash(mon.getSqlText()), from, mon.getIntervalSeconds());
        for (int i = 0; i < buf.size(); i++) {
            Object[] r = buf.get(i);
            buf.set(i, null);   // beslenen satır bırakılır (bellek)
            long rid = r[0] instanceof Number n ? n.longValue() : 0L;
            Instant at = com.sitemonitor.service.dbquery.DbQueryCheckerService.parseIso(r[1] == null ? null : r[1].toString());
            bt.accept(new com.sitemonitor.service.dbquery.DbQueryBacktest.Row(rid, at, !Boolean.FALSE.equals(r[2]),
                    r[4] == null ? null : r[4].toString(), DbQueryEvaluator.fromJson(r[5] == null ? null : r[5].toString())));
        }
        Map<String, Object> out = bt.report(truncated);
        out.put("days", days);
        return ok(out);
    }

    /** Eşik denemesi satırlarının besleme sırası: {@code checked_at} artan, eşitlikte {@code id} artan. */
    static final java.util.Comparator<Object[]> BACKTEST_ROW_ORDER = (a, b) -> {
        int c = String.valueOf(a[1]).compareTo(String.valueOf(b[1]));
        if (c != 0) return c;
        long ia = a[0] instanceof Number n ? n.longValue() : 0L;
        long ib = b[0] instanceof Number n ? n.longValue() : 0L;
        return Long.compare(ia, ib);
    };

    /**
     * Etkileşimli sorgu denetimi kapısı (dbq2 inceleme O3): {@code sql-check} / {@code sql-fix} zamanlanmış çalıştırmalarla
     * aynı ayrıştırma iznini paylaşır — kapı en az bir izni zamanlanmışa bırakır (dolu → beklemeden 429 {@code DBQUERY_BUSY})
     * ve kullanıcı başına dakikalık sınır koyar (429 {@code RATE_LIMITED}). Pod belleği, yük sınırı. Testte değiştirilebilir.
     */
    com.sitemonitor.service.dbquery.DbQueryInteractiveGate dbqInteractiveGate =
            com.sitemonitor.service.dbquery.DbQueryInteractiveGate.shared();

    private com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Ticket dbqInteractive(HttpSession session,
            com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Kind kind) {
        Object u = session == null ? null : session.getAttribute("username");
        var d = dbqInteractiveGate.tryEnter(u == null ? null : u.toString(), kind);
        if (d.admitted()) return d.ticket();
        long wait = d.retryAfterSeconds();
        if (com.sitemonitor.service.dbquery.DbQueryInteractiveGate.CODE_BUSY.equals(d.refusedCode()))
            throw DbQueryApiException.tooMany("DBQUERY_BUSY", com.sitemonitor.util.Msg.t(
                    "Sorgu denetimi şu an yoğun; birkaç saniye sonra yeniden deneyin.",
                    "The query check is busy right now; try again in a few seconds."), wait);
        throw DbQueryApiException.tooMany("RATE_LIMITED", com.sitemonitor.util.Msg.t(
                "Çok sık sorgu denetimi; " + wait + " sn sonra yeniden deneyin.",
                "Too many query checks; try again in " + wait + " s."), wait);
    }

    /** Eşik denemesi yük sınırı (kullanıcı başına, bu pod, kayan 1 dk) — 429 RATE_LIMITED + Retry-After. */
    private void dbqBacktestRate(HttpSession session) {
        Object u = session == null ? null : session.getAttribute("username");
        String key = u == null ? "?" : u.toString();
        long now = System.currentTimeMillis();
        java.util.ArrayDeque<Long> q = dbqBacktestStarts.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() >= 60_000L) q.pollFirst();
            if (q.size() >= DBQUERY_BACKTEST_PER_MINUTE) {
                long wait = Math.max(1, (60_000L - (now - q.peekFirst()) + 999) / 1000);
                throw DbQueryApiException.tooMany("RATE_LIMITED", com.sitemonitor.util.Msg.t(
                        "Çok sık eşik denemesi; " + wait + " sn sonra yeniden deneyin.",
                        "Too many threshold tries; try again in " + wait + " s."), wait);
            }
            q.addLast(now);
        }
        if (dbqBacktestStarts.size() > 10_000) dbqBacktestStarts.clear();
    }

    /**
     * Seri yanıtı eşik çizgileri (r177): değeri belirleyen kural = ilk sayısal kural (metin eşleşmesi değil). Her seviye bir
     * satır {@code {rule_id, label, level, value, low, high}} (tek değer ya da aralık). Kural yoksa boş liste.
     */
    static List<Map<String, Object>> dbqSeriesThresholds(DbQueryMonitor mon) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (DbQueryRules.Rule r : DbQueryRules.fromJson(mon == null ? null : mon.getRulesJson())) {
            if (DbQueryRules.KIND_TEXT_MATCH.equals(r.kind())) continue;
            for (String level : List.of("WARNING", "CRITICAL")) {
                DbQueryRules.Threshold t = "WARNING".equals(level) ? r.warning() : r.critical();
                if (t == null || (t.value() == null && !t.isRange())) continue;
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("rule_id", r.id());
                e.put("label", r.label() != null ? r.label() : com.sitemonitor.service.dbquery.DbQueryAlarmText.kindLabel(r.kind()));
                e.put("level", level);
                e.put("value", t.value());
                e.put("low", t.isRange() ? t.low() : null);
                e.put("high", t.isRange() ? t.high() : null);
                out.add(e);
            }
            break;   // yalnız değeri belirleyen kural
        }
        return out;
    }

    /** Uyarı kodları (r177, kalıcı — ön yüz {@code dbq.warn.<KOD>}). */
    static final String DBQ_WARN_ROW_COUNT_ON_AGGREGATE = "ROW_COUNT_ON_AGGREGATE", DBQ_WARN_SELECT_STAR = "SELECT_STAR",
            DBQ_WARN_SENSITIVE_UNMASKED = "SENSITIVE_UNMASKED";

    /** Sorgu biçimi uyarıları: {@code SELECT *}; tek satırlık toplama + satır sayısı kuralı (COUNT tuzağı, H-5). */
    static List<Map<String, Object>> dbqShapeWarnings(DbQuerySqlGuard.Shape shape, List<DbQueryRules.Rule> rules) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (shape == null || !shape.known()) return out;
        if (shape.singleRowAggregate()) {
            List<String> ids = new ArrayList<>();
            for (DbQueryRules.Rule r : rules == null ? List.<DbQueryRules.Rule>of() : rules) {
                boolean rowCount = DbQueryRules.KIND_ROW_COUNT.equals(r.kind())
                        || (DbQueryRules.KIND_CHANGE.equals(r.kind()) && r.change() != null && "ROW_COUNT".equals(r.change().of()));
                if (rowCount) ids.add(r.id());
            }
            if (!ids.isEmpty()) {
                Map<String, Object> w = new LinkedHashMap<>();
                w.put("code", DBQ_WARN_ROW_COUNT_ON_AGGREGATE);
                w.put("rule_ids", ids);
                w.put("columns", shape.columns());
                w.put("message", com.sitemonitor.util.Msg.t(
                        "Sorgu GROUP BY'sız bir toplama (COUNT, SUM …) — her zaman TEK satır döndürür; \"satır sayısı\" kuralı hiç "
                                + "tetiklenmez · Kuralı \"kolon değeri\" türüne çevirin (sonuç kolonunun değeri).",
                        "The query is an aggregate without GROUP BY (COUNT, SUM …) — it always returns ONE row, so a \"row count\" "
                                + "rule never fires · Change the rule to a \"column value\" rule (the value of the result column)."));
                out.add(w);
            }
        }
        if (shape.selectStar()) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("code", DBQ_WARN_SELECT_STAR);
            w.put("message", com.sitemonitor.util.Msg.t(
                    "Sorgu SELECT * kullanıyor — tablo kolonları değişince kurallar bozulabilir ve yeni kolonlar alarm mailine girer "
                            + "· Gereken kolonları adlarıyla yazın.",
                    "The query uses SELECT * — when the table's columns change, rules may break and new columns enter the alarm "
                            + "mail · List the columns you need by name."));
            out.add(w);
        }
        return out;
    }

    /**
     * Kayıt / deneme uyarıları (engellemez): biçim uyarıları + hassas kolon maskesiz mailde (Ö-6). Mail kolonları: deneme
     * sonucundaki gerçek kolonlar ({@code resultColumns}) ya da sorgu metninin dış SELECT kolonları; SELECTED kipinde yalnız
     * seçilenler, FIRST_N'de seçilenler ya da (seçim yoksa) ilk N. Hassas + maskesiz kolon varsa {@code SENSITIVE_UNMASKED}.
     */
    private List<Map<String, Object>> dbqWarnings(DbQueryMonitor m, DbConnectionProfile profile, List<String> resultColumns) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (m == null) return out;
        DbQuerySqlGuard.Result g = m.getSqlText() == null || m.getSqlText().isBlank() || profile == null ? null
                : dbqGuardResult(m.getSqlText(), profile);
        DbQuerySqlGuard.Shape shape = g == null ? null : g.shape();
        out.addAll(dbqShapeWarnings(shape, DbQueryRules.fromJson(m.getRulesJson())));
        // dbq2 inceleme O1: mevsimsel anomali + günü / haftayı bölmeyen aralık → eşleşme nadir (engellemez)
        out.addAll(DbQueryRules.smartWarnings(DbQueryRules.fromJson(m.getRulesJson()), m.getIntervalSeconds()));
        if (Boolean.FALSE.equals(m.getMailIncludeRows())) return out;
        List<String> known = resultColumns != null ? resultColumns : shape == null || !shape.known() ? List.of() : shape.columns();
        List<String> mailCols = dbqEffectiveMailColumns(m, known);
        java.util.Set<String> masked = new java.util.HashSet<>();
        for (Object o : dbqJsonList(m.getMaskedColumnsJson())) if (o != null) masked.add(o.toString().trim().toLowerCase(java.util.Locale.ROOT));
        List<String> exposed = new ArrayList<>();
        for (String c : com.sitemonitor.service.dbquery.DbQuerySensitiveColumns.filter(mailCols)) {
            if (!masked.contains(c.trim().toLowerCase(java.util.Locale.ROOT))) exposed.add(c);
        }
        if (!exposed.isEmpty()) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("code", DBQ_WARN_SENSITIVE_UNMASKED);
            w.put("columns", exposed);
            w.put("message", com.sitemonitor.util.Msg.t(
                    "Alarm mailine maskesiz gidebilecek kişisel / gizli veri kolonları var (" + String.join(", ", exposed) + ") · "
                            + "Bu kolonları maskeleyin ya da mail kolonlarından çıkarın.",
                    "Personal / secret data columns may go to the alarm mail unmasked (" + String.join(", ", exposed) + ") · "
                            + "Mask these columns or remove them from the mail columns."));
            out.add(w);
        }
        return out;
    }

    /** Maile girecek kolonlar (kipe göre) — bilinen kolon adları üstünden. */
    private List<String> dbqEffectiveMailColumns(DbQueryMonitor m, List<String> known) {
        List<String> chosen = new ArrayList<>();
        for (Object o : dbqJsonList(m.getMailColumnsJson())) if (o != null && !o.toString().isBlank()) chosen.add(o.toString().trim());
        boolean selectedOnly = DbQueryMonitor.MAIL_COLUMNS_SELECTED.equals(m.getMailColumnsMode());
        if (selectedOnly) return chosen;
        List<String> picked = new ArrayList<>();
        for (String c : chosen) for (String k : known) if (k.equalsIgnoreCase(c) && !picked.contains(k)) picked.add(k);
        if (!picked.isEmpty() || (!chosen.isEmpty() && known.isEmpty())) return picked.isEmpty() ? chosen : picked;
        int max = Math.max(1, Math.min(20, appSettings.getInt("site.monitor.dbquery.mail-max-columns", 20)));
        return known.size() <= max ? known : known.subList(0, max);
    }

    /** Deneme sonucunun kolonlarından maskelenmesi önerilenler (hassas ad + henüz maskeli değil). */
    private static List<String> dbqSuggestedMasks(List<String> resultColumns, DbQueryMonitor draft) {
        java.util.Set<String> masked = new java.util.HashSet<>();
        for (Object o : dbqJsonList(draft == null ? null : draft.getMaskedColumnsJson()))
            if (o != null) masked.add(o.toString().trim().toLowerCase(java.util.Locale.ROOT));
        List<String> out = new ArrayList<>();
        for (String c : com.sitemonitor.service.dbquery.DbQuerySensitiveColumns.filter(resultColumns)) {
            if (!masked.contains(c.trim().toLowerCase(java.util.Locale.ROOT))) out.add(c);
        }
        return out;
    }

    /**
     * Yazabilen hesap kipi BLOCK (r177, Ö-1): bağlantının SON denemesi hesabın yazabildiğini gösterdiyse kayıt 400
     * {@code DB_ACCOUNT_WRITABLE} (alan {@code profile_id}). Hiç denenmemiş / okunamamış bağlantı burada engellenmez —
     * çalıştırma anında oturumda denetlenir.
     */
    private void dbqRequireAccountAllowed(DbConnectionProfile profile) {
        if (profile == null || dbQueryChecker == null) return;
        if (!DbQueryCheckerService.WRITABLE_BLOCK.equals(dbQueryChecker.writableMode())) return;
        if (!com.sitemonitor.service.dbquery.DbAccountPrivileges.storedWritable(profile.getLastPrivilegesJson())) return;
        throw DbQueryApiException.field(DbQueryCheckerService.DB_ACCOUNT_WRITABLE, "profile_id", com.sitemonitor.util.Msg.t(
                "Bu bağlantının hesabı yazma / yönetici yetkisine sahip; yönetici ayarı bu tür hesaplarla izlemeyi engelliyor · "
                        + "DBA'dan yalnız okuma yetkili bir hesap isteyin, bağlantıya girip \"Bağlantıyı dene\" ile doğrulayın.",
                "This connection's account has write / administrator rights; an administrator setting blocks monitors with such "
                        + "accounts · Ask your DBA for a read-only account, enter it in the connection and verify it with \"Test connection\"."));
    }

    /** Değerlendirilemeyen çalıştırma sayacı sıfırlanır (tanım değişti) — hata kaydı bozmaz. */
    private void dbqClearUnknown(DbQueryMonitor m) {
        if (m == null || m.getId() == null || m.getUnknownRuns() == null || m.getUnknownRuns() == 0) return;
        try {
            dbqRepo().clearDbQueryUnknown(m.getId());
        } catch (RuntimeException e) {
            log.warn("Veritabanı sorgu izlemesi #{}: değerlendirilemeyen çalıştırma sayacı sıfırlanamadı: {}", m.getId(),
                    e.getClass().getSimpleName());
        }
    }

    // ── Veritabanı sorgu izlemesi — yardımcılar ──────────────────────────────

    private DbQueryMonitorRepository dbqRepo() {
        if (dbQueryMonitorRepo == null) throw dbqUnavailable();
        return dbQueryMonitorRepo;
    }

    private DbQueryCheckRepository dbqCheckRepo() {
        if (dbQueryCheckRepo == null) throw dbqUnavailable();
        return dbQueryCheckRepo;
    }

    private DbConnectionProfileRepository dbQueryConnRepo() {
        if (dbConnectionRepo == null) throw dbqUnavailable();
        return dbConnectionRepo;
    }

    /**
     * V-A ön kontrolü (saatlik haktan ÖNCE): bağlantının kimlik doğrulama devresi açıksa 409 {@code DBQUERY_AUTH_BREAKER_OPEN},
     * günlük çalıştırma sınırı doluysa 429 {@code DBQUERY_DAILY_LIMIT} (Retry-After = İstanbul gece yarısı). Kesin karar
     * çalıştırıcıdadır; bu kontrol kullanıcıya hiçbir şey çalışmadan net bir yanıt verir.
     */
    private void dbqConnectionGate(DbConnectionProfile p) {
        if (p == null || dbConnectionGuard == null) return;
        if (com.sitemonitor.service.dbquery.DbConnectionGuard.breakerOpen(p)) throw dbqBreakerRefusal(p.getAuthFailCount());
        if (dbConnectionGuard.limitReached(p)) throw dbqDailyLimitRefusal(com.sitemonitor.service.dbquery.DbConnectionGuard.limitOf(p));
    }

    /** Çalıştırıcı ATLADI (yarış: ön kontrolden sonra devre açıldı / sınır doldu) — kodlu ret; diğer nedenler çağırana kalır. */
    private void dbqSkippedRefusal(Object reason, Object error) {
        if (com.sitemonitor.service.dbquery.DbConnectionGuard.DB_AUTH_BREAKER_OPEN.equals(reason)) throw dbqBreakerRefusal(null);
        if (com.sitemonitor.service.dbquery.DbConnectionGuard.DB_DAILY_LIMIT.equals(reason)) throw dbqDailyLimitRefusal(null);
    }

    private static DbQueryApiException dbqBreakerRefusal(Integer count) {
        String n = count == null || count < 1 ? "" : " (" + count + ")";
        Map<String, Object> extra = new LinkedHashMap<>();
        if (count != null && count > 0) extra.put("auth_fail_count", count);
        return DbQueryApiException.conflict("DBQUERY_AUTH_BREAKER_OPEN", null, com.sitemonitor.util.Msg.t(
                "Bağlantının parolası art arda reddedildi" + n + "; kimlik doğrulama devresi açık — hiçbir şey çalıştırılmadı · "
                        + "Hesabın kilitlenmemesi için bu bağlantı yeniden denenmiyor · Bağlantıda parolayı düzeltin, sonra "
                        + "\"Bağlantıyı dene\" ile sınayın.",
                "The connection's password was rejected repeatedly" + n + "; the authentication breaker is open — nothing "
                        + "was run · The connection is not retried so the account is not locked · Fix the password on the "
                        + "connection, then test the connection."), extra);
    }

    private DbQueryApiException dbqDailyLimitRefusal(Integer limit) {
        long wait = dbConnectionGuard == null ? 3600 : dbConnectionGuard.secondsToMidnight();
        String l = limit == null ? "" : " (" + limit + ")";
        return DbQueryApiException.tooMany("DBQUERY_DAILY_LIMIT", com.sitemonitor.util.Msg.t(
                "Bağlantının günlük çalıştırma sınırı doldu" + l + "; hiçbir şey çalıştırılmadı · Sayaç gece yarısı "
                        + "(İstanbul) sıfırlanır · Gerekiyorsa bağlantıda günlük sınırı yükseltin.",
                "The connection's daily run limit is reached" + l + "; nothing was run · The counter resets at midnight "
                        + "(Istanbul) · Raise the daily limit on the connection if needed."), wait);
    }

    private DbQueryCheckerService dbqChecker() {
        if (dbQueryChecker == null) throw dbqUnavailable();
        return dbQueryChecker;
    }

    private static DbQueryApiException dbqUnavailable() {
        return new DbQueryApiException(503, "DBQUERY_UNAVAILABLE", com.sitemonitor.util.Msg.t(
                "Veritabanı sorgu izlemesi bu sunucuda hazır değil; birkaç dakika sonra yeniden deneyin.",
                "Database query monitoring isn't ready on this server; try again in a few minutes."));
    }

    /**
     * Ad çakışması (K1, inceleme 2026-10-31): alarm anahtarı izleme ADIDIR ve alarm geçmişi / rehber / bastırma adla eşlenir —
     * takım içi tekillik başka takımın aynı adlı izlemesinin alarmlarını karıştırıyordu. Ad TÜM takımlarda tekil.
     */
    static DbQueryApiException dbqDuplicateName() {
        return DbQueryApiException.conflict("DUPLICATE_RECORD", "name", com.sitemonitor.util.Msg.t(
                "Bu ad başka bir veritabanı sorgu izlemesinde kullanılıyor — alarmlar adla eşlendiği için ad tüm takımlarda tekil olmalı.",
                "This name is already used by another database query monitor — alarms are matched by name, so the name must be unique across all teams."), null);
    }

    /** Paylaşımla erişilen takımda (ya da onun izlemesiyle) bağlantı gerektiren işlem: 403 {@code DBQUERY_GRANT_TEAM} (K2). */
    static DbQueryApiException dbqGrantTeam(String message) {
        return new DbQueryApiException(403, "DBQUERY_GRANT_TEAM", message);
    }

    /** Ad kilidi şeritleri (pod içi yarış; pod'lar arası yarışı PostgreSQL'de {@code ux_dbqm_name_lower} keser). */
    private static final Object[] DBQ_NAME_LOCKS = new Object[64];
    static {
        for (int i = 0; i < DBQ_NAME_LOCKS.length; i++) DBQ_NAME_LOCKS[i] = new Object();
    }

    /**
     * Ad tekilliğinin KESİN kararı + kayıt (K1): {@code checkName} ise denetim ve kayıt aynı ad şeridi kilidi altında (aynı pod'da
     * iki eşzamanlı kayıt → biri 409); veritabanı tekil indeksi ihlali (başka pod, PostgreSQL {@code ux_dbqm_name_lower}) de
     * AYNI 409'a çevrilir. Ad değişmiyorsa (yalnız başka alan) denetim yok — eski kaydın ilgisiz düzenlemesi reddedilmesin.
     */
    private <T> T dbqUniqueSave(String name, Long excludeId, boolean checkName, java.util.function.Supplier<T> save) {
        if (!checkName || name == null) return dbqTranslateNameViolation(save);
        String key = name.trim().toLowerCase(java.util.Locale.ROOT);
        synchronized (DBQ_NAME_LOCKS[Math.floorMod(key.hashCode(), DBQ_NAME_LOCKS.length)]) {
            if (dbqRepo().existsDuplicateName(name, excludeId)) throw dbqDuplicateName();
            return dbqTranslateNameViolation(save);
        }
    }

    private static <T> T dbqTranslateNameViolation(java.util.function.Supplier<T> save) {
        try {
            return save.get();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (dbqNameViolation(e)) throw dbqDuplicateName();
            throw e;
        }
    }

    /**
     * Tekil indeks ihlali mi ({@code ux_dbqm_name_lower} ya da SQLSTATE 23505 — tabloda birincil anahtar dışında başka tekil kısıt
     * yok). Neden zinciri sınırlı yürünür ({@code CauseChain.MAX_DEPTH}).
     */
    static boolean dbqNameViolation(Throwable t) {
        Throwable c = t;
        for (int causeDepth = 0; c != null && causeDepth < com.sitemonitor.util.CauseChain.MAX_DEPTH; causeDepth++, c = c.getCause()) {
            if (c instanceof org.springframework.dao.DuplicateKeyException) return true;
            if (c instanceof java.sql.SQLException se && "23505".equals(se.getSQLState())) return true;
            if (c instanceof org.hibernate.exception.ConstraintViolationException cv
                    && ("23505".equals(cv.getSQLState()) || dbqNamesIndex(cv.getConstraintName()))) return true;
            if (dbqNamesIndex(c.getMessage())) return true;
        }
        return false;
    }

    private static boolean dbqNamesIndex(String s) {
        return s != null && s.toLowerCase(java.util.Locale.ROOT).contains(com.sitemonitor.service.dbquery.DbQueryMonitorSchemaPatch.NAME_INDEX);
    }

    /**
     * Paylaşımla (team access grant) yazana KİLİTLİ alanlar (K2): tel adı → varlık özelliği (geri yükleme atlaması). Bağlantı,
     * sorgu, kurallar (alarm SEVİYESİ kuraldan gelir), maskeleme ve mail içeriği takımın belgesidir; ad / grup / etiket / amaç /
     * zamanlama / teyit-kurtarma serbest. Standart yönlendirme alanları ayrıca {@link #SHARED_NOTIFY_KEYS} ile kilitli.
     */
    static final Map<String, String> DBQUERY_SHARED_LOCKED;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("profile_id", "profileId");
        m.put("sql_text", "sqlText");
        m.put("rules", "rulesJson");
        m.put("rule_logic", "ruleLogic");
        m.put("masked_columns", "maskedColumnsJson");
        m.put("mail_include_rows", "mailIncludeRows");
        m.put("mail_columns", "mailColumnsJson");
        m.put("mail_subject_template", "mailSubjectTemplate");
        m.put("mail_columns_mode", "mailColumnsMode");
        m.put("slow_query_ms", "slowQueryMs");
        m.put("query_timeout_seconds", "queryTimeoutSeconds");
        m.put("max_rows", "maxRows");
        DBQUERY_SHARED_LOCKED = java.util.Collections.unmodifiableMap(m);
    }

    /**
     * {@link #guardSharedNotificationFields}'in dbquery karşılığı (K2): yalnız paylaşımla yazan kişide — kilitli alan KAYITLI
     * değerle aynıysa gövdeden düşer (tam yük gönderen form), farklıysa 403. Kendi kapsamıyla yazanda hiçbir şey değişmez.
     */
    void guardSharedDbQueryFields(HttpSession session, DbQueryMonitor m, Map<String, Object> body) {
        if (body == null || m == null || SessionScope.canOperateTeamOwn(session, m.getTeamId())) return;
        for (String key : DBQUERY_SHARED_LOCKED.keySet()) {
            if (!dbqHas(body, key)) continue;
            if (!dbqSameLocked(key, dbqVal(body, key), m)) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Takım erişim paylaşımıyla veritabanı sorgu izlemesinin bağlantısı, sorgusu, kuralları, sınırları ve mail içeriği "
                                + "(gösterilen / maskelenen kolonlar, konu) değiştirilemez; bunları izlemenin takımı değiştirebilir.",
                        "The connection, query, rules, limits and mail content (shown / masked columns, subject) of a database query "
                                + "monitor can't be changed through team access sharing; the monitor's team can change them."));
            }
            body.remove(key);
            body.remove(dbqCamel(key));
        }
    }

    /** Gönderilen değer, uygulanınca kayıtlıyla AYNI sonucu mu verir — uygulama kuralıyla (applyDbQueryFields) aynı normalleştirme. */
    private boolean dbqSameLocked(String key, Object sent, DbQueryMonitor m) {
        switch (key) {
            case "profile_id":
                return Objects.equals(dbqLong(sent), m.getProfileId());
            case "sql_text":
                return Objects.equals(sent == null ? null : sent.toString(), m.getSqlText());
            case "rules": {
                if (sent instanceof List<?> l && l.size() > DbQueryRules.MAX_RULES) return false;
                DbQueryRules.Parsed p = DbQueryRules.fromApi(sent == null ? List.of() : sent);
                if (p == null || (p.errors() != null && !p.errors().isEmpty())) return false;
                List<DbQueryRules.Rule> stored = DbQueryRules.fromJson(m.getRulesJson());
                return Objects.equals(p.rules() == null ? List.of() : p.rules(), stored == null ? List.of() : stored);
            }
            case "rule_logic": {
                String s = sent == null ? DbQueryMonitor.LOGIC_ANY : sent.toString().trim().toUpperCase(java.util.Locale.ROOT);
                String st = m.getRuleLogic() == null ? DbQueryMonitor.LOGIC_ANY : m.getRuleLogic();
                return s.equals(st);
            }
            case "masked_columns":
            case "mail_columns": {
                int max = "masked_columns".equals(key) ? DBQUERY_MASKED_COLUMNS_MAX : DBQUERY_MAIL_COLUMNS_MAX;
                Map<String, String> e1 = new LinkedHashMap<>();
                String a = dbqColumnList(sent, max, key, e1);
                if (!e1.isEmpty()) return false;
                String storedJson = "masked_columns".equals(key) ? m.getMaskedColumnsJson() : m.getMailColumnsJson();
                String b = dbqColumnList(storedJson == null ? null : dbqJsonList(storedJson), Integer.MAX_VALUE, key, new LinkedHashMap<>());
                return Objects.equals(a, b);
            }
            case "mail_include_rows":
                // Yalnız Boolean uygulanır (applyDbQueryFields); başka değer kaydı değiştirmez. Kayıtlı null = açık.
                return !(sent instanceof Boolean b) || b == !Boolean.FALSE.equals(m.getMailIncludeRows());
            case "mail_subject_template": {
                String s = sent == null ? null : sent.toString().trim();
                if (s != null && s.isEmpty()) s = null;
                return Objects.equals(s, m.getMailSubjectTemplate());
            }
            case "mail_columns_mode":
                return Objects.equals(dbqMailMode(sent, m.getMailColumnsMode()), dbqMailMode(m.getMailColumnsMode(), null));
            case "slow_query_ms":
                return Objects.equals(dbqInt(sent), m.getSlowQueryMs());
            case "query_timeout_seconds": {
                int maxTimeout = Math.max(5, Math.min(120, appSettings.getInt("site.monitor.dbquery.max-timeout-seconds", 60)));
                Integer v = dbqInt(sent);
                return Objects.equals(v == null ? Integer.valueOf(Math.min(30, maxTimeout)) : v, m.getQueryTimeoutSeconds());
            }
            case "max_rows": {
                int cap = Math.max(1, Math.min(5000, appSettings.getInt("site.monitor.dbquery.max-rows-cap", 5000)));
                Integer v = dbqInt(sent);
                return Objects.equals(v == null ? Integer.valueOf(Math.min(1000, cap)) : v, m.getMaxRows());
            }
            default:
                return false;
        }
    }

    /** Ortak anahtarları camelCase'e çevirir (snake gelirse); camel varsa o kazanır. Türe özgü anahtarlara dokunmaz. */
    static Map<String, Object> dbqBody(Map<String, Object> raw) {
        Map<String, Object> b = new LinkedHashMap<>();
        if (raw != null) b.putAll(raw);
        for (Map.Entry<String, String> e : DBQ_COMMON_KEYS.entrySet()) {
            if (!b.containsKey(e.getKey())) continue;
            Object v = b.remove(e.getKey());
            if (!b.containsKey(e.getValue())) b.put(e.getValue(), v);
        }
        return b;
    }

    /** Türe özgü anahtar: önce snake_case, yoksa camelCase. */
    static Object dbqVal(Map<String, Object> b, String snake) {
        if (b.containsKey(snake)) return b.get(snake);
        return b.get(dbqCamel(snake));
    }

    static boolean dbqHas(Map<String, Object> b, String snake) {
        return b.containsKey(snake) || b.containsKey(dbqCamel(snake));
    }

    private static String dbqCamel(String snake) {
        StringBuilder sb = new StringBuilder(snake.length());
        boolean up = false;
        for (int i = 0; i < snake.length(); i++) {
            char c = snake.charAt(i);
            if (c == '_') { up = true; continue; }
            sb.append(up ? Character.toUpperCase(c) : c);
            up = false;
        }
        return sb.toString();
    }

    static Long dbqLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Sayı alanı: null / boş → {@code null}; sayı değilse {@link Integer#MIN_VALUE} (aralık denetimi yakalar). */
    private static Integer dbqInt(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return Integer.MIN_VALUE;
        }
    }

    /**
     * İzlemenin bağlantısını çözer ve izlemeye yazar. Bağlantı AYNI takımın olmalı (oluştur / güncelle / takım değişimi): başka
     * takımın bağlantısı 400 {@code DBQUERY_CONNECTION_OTHER_TEAM}; görülemeyen ya da olmayan bağlantı "bulunamadı" (varlık
     * sızmaz). Bağlantıyı DEĞİŞTİRMEK takımı kendi kapsamıyla işletmeyi ister (paylaşım açmaz).
     */
    private DbConnectionProfile resolveDbqProfile(HttpSession session, Map<String, Object> body, DbQueryMonitor m,
                                                  Map<String, String> errs) {
        boolean sent = dbqHas(body, "profile_id");
        Long requested = sent ? dbqLong(dbqVal(body, "profile_id")) : m.getProfileId();
        if (requested == null) {
            errs.put("profile_id", com.sitemonitor.util.Msg.t("Bir veritabanı bağlantısı seçin.", "Choose a database connection."));
            return null;
        }
        DbConnectionProfile p = dbQueryConnRepo().findById(requested).orElse(null);
        boolean changed = !requested.equals(m.getProfileId());
        if (p == null || (changed && !DbConnectionProfileService.canRead(session, p.getTeamId())
                && !Objects.equals(p.getTeamId(), m.getTeamId()))) {
            errs.put("profile_id", com.sitemonitor.util.Msg.t(
                    "Seçilen bağlantı bulunamadı; silinmiş olabilir. Listeden bir bağlantı seçin.",
                    "The selected connection wasn't found; it may have been deleted. Choose a connection from the list."));
            return null;
        }
        if (!Objects.equals(p.getTeamId(), m.getTeamId())) {
            throw DbQueryApiException.field("DBQUERY_CONNECTION_OTHER_TEAM", "profile_id", com.sitemonitor.util.Msg.t(
                    "İzleme ve bağlantı aynı takımın olmalı; izlemenin takımından bir bağlantı seçin (takım değişince bağlantı da yeni takımdan seçilir).",
                    "The monitor and its connection must belong to the same team; choose a connection of the monitor's team (when the team changes, choose a connection of the new team too)."));
        }
        if (changed && !DbConnectionProfileService.canWrite(session, p.getTeamId())) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu bağlantıyı kullanma yetkiniz yok — yalnız bağlantının takımı seçebilir.",
                    "You can't use this connection — only the connection's team can choose it."));
        }
        m.setProfileId(requested);
        return p;
    }

    /**
     * "Sorguyu dene" / "Maliyeti denetle": bağlantı kayıtlı olmalı ve KENDİ kapsamla kullanılabilmeli
     * ({@link DbConnectionProfileService#canWrite}). Paylaşımla düzenleyenin "izlemenin kendi bağlantısıyla" denemesi (eski
     * {@code viaMonitor} dalı) KALDIRILDI (inceleme 2026-10-31, Y2 / K2): deneme her kural değerini döndürür — paylaşan takımın
     * veritabanı kimliği başka takımın veri okuma aracına dönüşüyordu. {@code monitor_id} verilirse (değişim kuralının önceki
     * çalıştırması o izlemeden okunur) izleme de kendi kapsamla işletilebilmeli: görülemiyorsa 404, yalnız paylaşımla
     * erişiliyorsa 403 {@code DBQUERY_GRANT_TEAM}.
     */
    private DbConnectionProfile dbqUsableProfile(HttpSession session, Map<String, Object> body) {
        Long monitorId = dbqLong(dbqVal(body, "monitor_id"));
        if (monitorId != null) {
            DbQueryMonitor mon = dbqRepo().findById(monitorId).orElse(null);
            if (mon == null || !SessionScope.canViewMonitoring(session, mon.getTeamId())) {
                throw new DbQueryApiException(404, "NOT_FOUND", com.sitemonitor.util.Msg.t(
                        "Veritabanı sorgu izlemesi bulunamadı.", "Database query monitor not found."));
            }
            if (!DbConnectionProfileService.canWrite(session, mon.getTeamId())) throw dbqGrantTeam(com.sitemonitor.util.Msg.t(
                    "Bu izlemede sorguyu yalnız izlemenin kendi takımı deneyebilir ve maliyetini denetleyebilir — bağlantılar takımın "
                            + "kendi belgesidir, erişim paylaşımı bunu açmaz. Kayıtlı sorguyu \"Şimdi kontrol et\" ile çalıştırabilirsiniz.",
                    "Only the monitor's own team can test this query or check its cost — connections belong to the team itself and "
                            + "access sharing doesn't open them. You can run the saved query with \"Check now\"."));
        }
        Long pid = dbqLong(dbqVal(body, "profile_id"));
        if (pid == null) throw DbQueryApiException.field(null, "profile_id", com.sitemonitor.util.Msg.t(
                "Bir veritabanı bağlantısı seçin.", "Choose a database connection."));
        DbConnectionProfile p = dbQueryConnRepo().findById(pid).orElse(null);
        if (p == null || !DbConnectionProfileService.canRead(session, p.getTeamId())) {
            throw DbQueryApiException.field(null, "profile_id", com.sitemonitor.util.Msg.t(
                    "Seçilen bağlantı bulunamadı; silinmiş olabilir. Listeden bir bağlantı seçin.",
                    "The selected connection wasn't found; it may have been deleted. Choose a connection from the list."));
        }
        if (!DbConnectionProfileService.canWrite(session, p.getTeamId())) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu bağlantıyı kullanma yetkiniz yok — yalnız bağlantının takımı kullanabilir.",
                    "You can't use this connection — only the connection's team can use it."));
        }
        return p;
    }

    /** Türe özgü alanları uygular (yalnız GELEN anahtarlar; oluşturmada zorunlular denetlenir). Hata alan alan toplanır. */
    private void applyDbQueryFields(DbQueryMonitor m, Map<String, Object> body, boolean create, Map<String, String> errs) {
        if (dbqHas(body, "purpose") || create) {
            Object v = dbqVal(body, "purpose");
            String s = v == null ? null : v.toString().trim();
            if (s == null || s.length() < DBQUERY_PURPOSE_MIN || s.length() > DBQUERY_PURPOSE_MAX) {
                errs.put("purpose", com.sitemonitor.util.Msg.t(
                        "\"Bu alarm ne için?\" sorusunu " + DBQUERY_PURPOSE_MIN + "–" + DBQUERY_PURPOSE_MAX + " karakterle yanıtlayın — mail ve alarm ayrıntısında görünür.",
                        "Answer \"What is this alarm for?\" in " + DBQUERY_PURPOSE_MIN + "–" + DBQUERY_PURPOSE_MAX + " characters — it appears in the mail and the alarm detail."));
            } else {
                m.setPurpose(s);
            }
        }
        if (dbqHas(body, "sql_text") || create) {
            Object v = dbqVal(body, "sql_text");
            String s = v == null ? null : v.toString();
            if (s == null || s.isBlank()) {
                errs.put("sql_text", com.sitemonitor.util.Msg.t("Çalıştırılacak SELECT sorgusunu yazın.", "Write the SELECT query to run."));
            } else {
                m.setSqlText(s);
            }
        }
        int maxTimeout = Math.max(5, Math.min(120, appSettings.getInt("site.monitor.dbquery.max-timeout-seconds", 60)));
        if (dbqHas(body, "query_timeout_seconds")) {
            Integer v = dbqInt(dbqVal(body, "query_timeout_seconds"));
            if (v == null) m.setQueryTimeoutSeconds(Math.min(30, maxTimeout));
            else if (v < 5 || v > maxTimeout) errs.put("query_timeout_seconds", com.sitemonitor.util.Msg.t(
                    "Sorgu zaman aşımı 5–" + maxTimeout + " sn arasında olmalı.", "The query timeout must be between 5 and " + maxTimeout + " s."));
            else m.setQueryTimeoutSeconds(v);
        } else if (create && m.getQueryTimeoutSeconds() != null && m.getQueryTimeoutSeconds() > maxTimeout) {
            m.setQueryTimeoutSeconds(maxTimeout);
        }
        int maxRowsCap = Math.max(1, Math.min(5000, appSettings.getInt("site.monitor.dbquery.max-rows-cap", 5000)));
        if (dbqHas(body, "max_rows")) {
            Integer v = dbqInt(dbqVal(body, "max_rows"));
            if (v == null) m.setMaxRows(Math.min(1000, maxRowsCap));
            else if (v < 1 || v > maxRowsCap) errs.put("max_rows", com.sitemonitor.util.Msg.t(
                    "Okunacak en çok satır 1–" + maxRowsCap + " arasında olmalı.", "The maximum rows to read must be between 1 and " + maxRowsCap + "."));
            else m.setMaxRows(v);
        } else if (create && m.getMaxRows() != null && m.getMaxRows() > maxRowsCap) {
            m.setMaxRows(maxRowsCap);
        }
        if (dbqHas(body, "rule_logic")) {
            Object v = dbqVal(body, "rule_logic");
            String s = v == null ? DbQueryMonitor.LOGIC_ANY : v.toString().trim().toUpperCase(java.util.Locale.ROOT);
            if (!DbQueryMonitor.LOGIC_ANY.equals(s) && !DbQueryMonitor.LOGIC_ALL.equals(s)) {
                errs.put("rule_logic", com.sitemonitor.util.Msg.t("Kural birleşimi ANY (herhangi biri) ya da ALL (hepsi) olmalı.",
                        "The rule logic must be ANY (any rule) or ALL (all rules)."));
            } else {
                m.setRuleLogic(s);
            }
        }
        if (dbqHas(body, "rules") || create) {
            Object rawRules = dbqVal(body, "rules");
            if (rawRules instanceof List<?> l && l.size() > DbQueryRules.MAX_RULES) {
                errs.put("rules", com.sitemonitor.util.Msg.t("En çok " + DbQueryRules.MAX_RULES + " kural eklenebilir.",
                        "At most " + DbQueryRules.MAX_RULES + " rules can be added."));
            } else {
                DbQueryRules.Parsed parsed = DbQueryRules.fromApi(rawRules == null ? List.of() : rawRules);
                if (parsed.errors() != null && !parsed.errors().isEmpty()) {
                    for (DbQueryRules.FieldError fe : parsed.errors()) errs.putIfAbsent(fe.field(), fe.message());
                } else {
                    m.setRulesJson(DbQueryRules.toJson(parsed.rules() == null ? List.of() : parsed.rules()));
                }
            }
        }
        if (dbqHas(body, "slow_query_ms")) {
            Integer v = dbqInt(dbqVal(body, "slow_query_ms"));
            if (v == null) m.setSlowQueryMs(null);
            else if (v < DBQUERY_SLOW_MIN_MS || v > DBQUERY_SLOW_MAX_MS) errs.put("slow_query_ms", com.sitemonitor.util.Msg.t(
                    "Yavaş sorgu eşiği " + DBQUERY_SLOW_MIN_MS + "–" + DBQUERY_SLOW_MAX_MS + " ms arasında olmalı (boş = kapalı).",
                    "The slow query threshold must be between " + DBQUERY_SLOW_MIN_MS + " and " + DBQUERY_SLOW_MAX_MS + " ms (empty = off)."));
            else m.setSlowQueryMs(v);
        }
        if (dbqVal(body, "mail_include_rows") instanceof Boolean b) m.setMailIncludeRows(b);
        if (dbqHas(body, "mail_columns")) {
            String json = dbqColumnList(dbqVal(body, "mail_columns"), DBQUERY_MAIL_COLUMNS_MAX, "mail_columns", errs);
            if (!errs.containsKey("mail_columns")) m.setMailColumnsJson(json);
        }
        if (dbqHas(body, "masked_columns")) {
            String json = dbqColumnList(dbqVal(body, "masked_columns"), DBQUERY_MASKED_COLUMNS_MAX, "masked_columns", errs);
            if (!errs.containsKey("masked_columns")) m.setMaskedColumnsJson(json);
        }
        // r177 (Ö-6): mail kolonları kipi — YENİ izlemede varsayılan SELECTED (yalnız seçilen kolonlar); var olan kayıtlar
        // null = FIRST_N (bugünkü davranış). Geçersiz değer alan hatası.
        if (dbqHas(body, "mail_columns_mode")) {
            Object v = dbqVal(body, "mail_columns_mode");
            String mode = v == null ? null : v.toString().trim().toUpperCase(java.util.Locale.ROOT);
            if (mode == null || mode.isEmpty()) {
                m.setMailColumnsMode(create ? DbQueryMonitor.MAIL_COLUMNS_SELECTED : m.getMailColumnsMode());
            } else if (!DbQueryMonitor.MAIL_COLUMNS_FIRST_N.equals(mode) && !DbQueryMonitor.MAIL_COLUMNS_SELECTED.equals(mode)) {
                errs.put("mail_columns_mode", com.sitemonitor.util.Msg.t(
                        "Mail kolonları kipi FIRST_N (seçilenler, yoksa ilk kolonlar) ya da SELECTED (yalnız seçilenler) olmalı.",
                        "The mail columns mode must be FIRST_N (chosen ones, otherwise the first columns) or SELECTED (only the chosen ones)."));
            } else {
                m.setMailColumnsMode(mode);
            }
        } else if (create && m.getMailColumnsMode() == null) {
            m.setMailColumnsMode(DbQueryMonitor.MAIL_COLUMNS_SELECTED);
        }
        if (dbqHas(body, "mail_subject_template")) {
            Object v = dbqVal(body, "mail_subject_template");
            String s = v == null ? null : v.toString().trim();
            if (s != null && (s.length() > DBQUERY_SUBJECT_MAX || dbqHasControl(s))) {
                errs.put("mail_subject_template", com.sitemonitor.util.Msg.t(
                        "Mail konusu en çok " + DBQUERY_SUBJECT_MAX + " karakter olabilir ve satır sonu içeremez.",
                        "The mail subject can be at most " + DBQUERY_SUBJECT_MAX + " characters and can't contain line breaks."));
            } else {
                m.setMailSubjectTemplate(s == null || s.isEmpty() ? null : s);
            }
        }
        if (body.get("confirmAttempts") instanceof Number n)         m.setConfirmAttempts(clampAttempts(n.intValue()));
        if (body.get("confirmIntervalSeconds") instanceof Number n)  m.setConfirmIntervalSeconds(clampInterval(n.intValue()));
        if (body.get("recoveryChecks") instanceof Number n)          m.setRecoveryChecks(clampRecovery(n.intValue()));
        if (body.get("recoveryIntervalSeconds") instanceof Number n) m.setRecoveryIntervalSeconds(clampInterval(n.intValue()));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));
        if (body.get("notifyEmail") instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook") instanceof Boolean b) m.setNotifyWebhook(b);
        if (m.getName() != null && (m.getName().length() > DBQUERY_NAME_MAX || dbqHasControl(m.getName()))) {
            errs.put("name", com.sitemonitor.util.Msg.t(
                    "Ad en çok " + DBQUERY_NAME_MAX + " karakter olabilir ve satır sonu içeremez.",
                    "The name can be at most " + DBQUERY_NAME_MAX + " characters and can't contain line breaks."));
        }
    }

    /** Kolon adı listesi → JSON (tekilleşmiş, sıralı); geçersizse alan hatası ve null. Boş liste = null (varsayılan). */
    private static String dbqColumnList(Object raw, int max, String field, Map<String, String> errs) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) {
            errs.put(field, com.sitemonitor.util.Msg.t("Kolon adları liste olarak gönderilmeli.", "Column names must be sent as a list."));
            return null;
        }
        if (list.size() > max) {
            errs.put(field, com.sitemonitor.util.Msg.t("En çok " + max + " kolon seçilebilir.", "At most " + max + " columns can be chosen."));
            return null;
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (Object o : list) {
            String s = o == null ? "" : o.toString().trim();
            if (s.isEmpty() || s.length() > DBQUERY_COLUMN_NAME_MAX || dbqHasControl(s)) {
                errs.put(field, com.sitemonitor.util.Msg.t(
                        "Kolon adı boş olamaz, en çok " + DBQUERY_COLUMN_NAME_MAX + " karakter olabilir.",
                        "A column name can't be empty and can be at most " + DBQUERY_COLUMN_NAME_MAX + " characters."));
                return null;
            }
            out.add(s);
        }
        if (out.isEmpty()) return null;
        try {
            return SCRIPTED_MAPPER.writeValueAsString(new ArrayList<>(out));
        } catch (Exception e) {
            errs.put(field, com.sitemonitor.util.Msg.t("Kolon listesi okunamadı.", "The column list couldn't be read."));
            return null;
        }
    }

    /** Kip değeri (gönderilen ya da kayıtlı) → etkin kip; boş / bilinmeyen = {@code fallback} ya da FIRST_N. */
    private static String dbqMailMode(Object v, String fallback) {
        String s = v == null ? null : v.toString().trim().toUpperCase(java.util.Locale.ROOT);
        if (DbQueryMonitor.MAIL_COLUMNS_SELECTED.equals(s) || DbQueryMonitor.MAIL_COLUMNS_FIRST_N.equals(s)) return s;
        return fallback != null ? dbqMailMode(fallback, null) : DbQueryMonitor.MAIL_COLUMNS_FIRST_N;
    }

    private static boolean dbqHasControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) return true;
        }
        return false;
    }

    /** Zamanlama: tanım (gelen anahtarlar mevcut kaydın üstüne) + doğrulama. Gönderilmediyse (güncelleme) dokunulmaz. */
    private record DbqSchedule(DbQuerySchedule.Spec spec, String code) {}

    private DbqSchedule dbqSchedule(DbQueryMonitor m, Map<String, Object> body, boolean create, Map<String, String> errs) {
        boolean any = create;
        for (String k : DBQUERY_SCHEDULE_KEYS) if (dbqHas(body, k)) { any = true; break; }
        if (!any) return new DbqSchedule(null, null);
        Map<String, Object> merged = create ? new LinkedHashMap<>() : new LinkedHashMap<>(dbqScheduleApi(m));
        for (String k : DBQUERY_SCHEDULE_KEYS) if (dbqHas(body, k)) merged.put(k, dbqVal(body, k));
        if (create && !merged.containsKey("schedule_mode")) merged.put("schedule_mode", DbQueryMonitor.MODE_INTERVAL);
        if (create && !merged.containsKey("interval_seconds") && DbQueryMonitor.MODE_INTERVAL.equals(String.valueOf(merged.get("schedule_mode"))))
            merged.put("interval_seconds", 300);
        DbQuerySchedule.Spec spec = DbQuerySchedule.fromApi(merged);
        List<DbQuerySchedule.FieldError> problems = DbQuerySchedule.validate(spec, dbqMinInterval(), Instant.now(), dbqHolidays());
        String code = null;
        if (problems != null) {
            for (DbQuerySchedule.FieldError fe : problems) {
                errs.putIfAbsent(fe.field() == null ? "schedule" : fe.field(), fe.message());
                if (code == null && DBQUERY_SCHEDULE_CODES.contains(fe.code())) code = fe.code();
            }
        }
        return new DbqSchedule(problems == null || problems.isEmpty() ? spec : null, code);
    }

    private int dbqMinInterval() {
        return Math.max(60, Math.min(86_400, appSettings.getInt("site.monitor.dbquery.min-interval-seconds", 60)));
    }

    private java.util.Set<java.time.LocalDate> dbqHolidays() {
        return holidayCalendar == null ? java.util.Set.of() : holidayCalendar.days();
    }

    /**
     * Akıllı kural tabanı saklama süresi içinde dolabilir mi (dbq2 inceleme O1): dolamayacaksa {@code rules[N].min_samples}
     * alan hatası. Aralık = gövdedeki geçerli zamanlamanın ETKİN aralığı (CRON: ortanca), yoksa kayıtlı aralık. Kural alan
     * hatası zaten varsa atlanır.
     */
    private void dbqRuleRetention(DbQueryMonitor m, DbqSchedule sched, Map<String, String> errs) {
        for (String k : errs.keySet()) if (k.startsWith("rules")) return;
        Integer interval = m.getIntervalSeconds();
        if (sched != null && sched.spec() != null) {
            try {
                interval = DbQuerySchedule.columns(sched.spec(), Instant.now(), dbqHolidays()).intervalSeconds();
            } catch (RuntimeException e) {
                // zamanlama hatası kendi alanında bildirilir
            }
        }
        int days = Math.max(1, appSettings.getInt("site.monitor.metrics.dbquery.retention-days", 180));
        for (DbQueryRules.FieldError fe : DbQueryRules.retentionErrors(DbQueryRules.fromJson(m.getRulesJson()), interval, days))
            errs.putIfAbsent(fe.field(), fe.message());
    }

    /**
     * Sorgu güvenlik denetimi (KATI): ihlalde alan hatası ({@code sql_text}) + ihlal listesi. {@code changed} false ise (güncelleme,
     * sorgu ve bağlantı aynı) yeniden denetlenmez — eski kaydın ilgisiz düzenlemesi reddedilmesin (çalıştırma her seferinde denetler).
     */
    private List<Map<String, Object>> dbqGuard(DbQueryMonitor m, DbConnectionProfile profile, boolean changed, Map<String, String> errs) {
        if (!changed || profile == null || m.getSqlText() == null || m.getSqlText().isBlank()) return null;
        DbQuerySqlGuard.Result g = dbqGuardResult(m.getSqlText(), profile);
        if (g != null && g.ok()) return null;
        List<Map<String, Object>> v = com.sitemonitor.service.dbquery.DbQueryTemplateService.violations(g);
        String first = v.isEmpty() ? null : String.valueOf(v.get(0).get("message"));
        errs.put("sql_text", com.sitemonitor.util.Msg.t(
                "Sorgu güvenlik denetiminden geçmedi" + (first == null ? "." : ": " + first),
                "The query didn't pass the safety check" + (first == null ? "." : ": " + first)));
        return v;
    }

    /**
     * Silinen izlemenin sorgu süresi tabanını silme işlemi commit olduktan SONRA kendi işleminde temizler (V-C) — bir
     * temizlik hatası silmeyi geri almaz, geri alınan silme tabanı silmez ({@code PermanentDeletionService} deseni).
     */
    private void dbqRemoveBaselineAfterCommit(Long id) {
        if (baselineConfigService == null || id == null) return;
        Runnable job = () -> {
            try {
                baselineConfigService.removeInOwnTransaction(com.sitemonitor.service.baseline.BaselineTypes.DBQUERY, id);
            } catch (RuntimeException e) {
                log.warn("Silinen DB sorgu izlemesinin süre tabanı temizlenemedi (#{}): {}", id, e.getClass().getSimpleName());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { job.run(); }
                    });
        } else job.run();
    }

    /** Sorgu süresi dinamik tabanının hedefi (V-C): bağlantı + sorgu metni — değişirse eski örnekler silinir. */
    static String dbqBaselineTarget(DbQueryMonitor m) {
        return String.valueOf(m.getProfileId()) + "|" + (m.getSqlText() == null ? "" : m.getSqlText());
    }

    private static DbQuerySqlGuard.Result dbqGuardResult(String sql, DbConnectionProfile profile) {
        DbType type = profile == null ? null : DbType.parse(profile.getDbType());
        return DbQuerySqlGuard.check(sql, type == null ? DbType.POSTGRESQL : type);
    }

    /**
     * Toplanan alan hatalarını tek yanıtla fırlatır. Kod: yalnız sorgu reddiyse {@code DBQUERY_SQL_REJECTED}; yalnız zamanlama
     * hatasıysa ve kodu belirliyse o ({@code DBQUERY_CRON_TOO_FREQUENT} / {@code DBQUERY_SCHEDULE_NEVER_RUNS}); aksi
     * {@code VALIDATION_FAILED}. İhlal listesi her durumda {@code violations} olarak taşınır (form satırları işaretler).
     */
    private static void throwDbqErrors(Map<String, String> errs, List<Map<String, Object>> violations, String scheduleCode) {
        if (errs.isEmpty()) return;
        String code;
        String message;
        if (violations != null && errs.size() == 1 && errs.containsKey("sql_text")) {
            code = "DBQUERY_SQL_REJECTED";
            message = errs.get("sql_text");
        } else if (scheduleCode != null && DBQUERY_SCHEDULE_FIELDS.containsAll(errs.keySet())) {
            code = scheduleCode;
            message = errs.values().iterator().next();
        } else {
            code = "VALIDATION_FAILED";
            message = com.sitemonitor.util.Msg.t("İzleme kaydedilemedi: işaretli alanları düzeltin.",
                    "The monitor couldn't be saved: fix the marked fields.");
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        if (violations != null) extra.put("violations", violations);
        throw new DbQueryApiException(400, code, message, errs, extra);
    }

    /** Kayıtta maliyet ön kontrolü: BLOCK → 400; WARN / bilinmiyor → kayıt olur, uyarı döner; ayar OFF → hiç sorulmaz. */
    private DbQueryCheckerService.PlanVerdict dbqPlanOnSave(DbConnectionProfile profile, String sql) {
        String mode = appSettings.getString("site.monitor.dbquery.plan-check-mode", "WARN");
        if (mode == null || "OFF".equalsIgnoreCase(mode.trim()) || profile == null || sql == null || sql.isBlank()) return null;
        DbQueryCheckerService.PlanVerdict pv = dbqPlan(profile, sql);
        if (pv == null) return null;
        if ("BLOCK".equals(pv.verdict())) {
            Map<String, String> f = new LinkedHashMap<>();
            String msg = com.sitemonitor.util.Msg.t(
                    "Sorgunun tahmini maliyeti izin verilen sınırın üstünde; kaydedilmedi. Sorguyu daraltın (WHERE, indeksli kolon, daha az satır) ya da bir yöneticiye başvurun.",
                    "The query's estimated cost is above the allowed limit, so it wasn't saved. Narrow the query (WHERE, indexed columns, fewer rows) or ask an administrator.");
            f.put("sql_text", msg);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("plan", dbqPlanApi(pv));
            throw new DbQueryApiException(400, "DBQUERY_PLAN_TOO_COSTLY", msg, f, extra);
        }
        return "OK".equals(pv.verdict()) ? null : pv;
    }

    /** Plan okuması asla düşmez: motor hatası → bilinmiyor (engellemez, uyarır). */
    private DbQueryCheckerService.PlanVerdict dbqPlan(DbConnectionProfile profile, String sql) {
        try {
            DbQueryCheckerService.PlanVerdict pv = dbqChecker().planCheck(profile, sql);
            return pv != null ? pv : new DbQueryCheckerService.PlanVerdict(false, "UNKNOWN", null, null, null);
        } catch (DbQueryApiException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Sorgu maliyet ön kontrolü okunamadı (bağlantı {}): {}", profile.getId(), e.getClass().getSimpleName());
            return new DbQueryCheckerService.PlanVerdict(false, "UNKNOWN", null, null, com.sitemonitor.util.Msg.t(
                    "Sorgu planı okunamadı; maliyet bilinmiyor.", "The query plan couldn't be read; the cost is unknown."));
        }
    }

    private static Map<String, Object> dbqPlanApi(DbQueryCheckerService.PlanVerdict pv) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (pv == null) return m;
        m.put("supported", pv.supported());
        m.put("verdict", pv.verdict());
        m.put("cost", pv.cost());
        m.put("rows", pv.rows());
        m.put("message", pv.message());
        return m;
    }

    /**
     * Saatlik KÜME sayacı (K3; "Şimdi kontrol et" de — O-3): oturum / izleme beklemesinden SONRA sorulur — sınır aşımında 429
     * {@code RATE_LIMITED}; o zaman oturum damgası geri alınır (bir sonraki tıklama saatlik iletiyi görsün, 10 sn'lik "çok sık"
     * iletisini değil; {@code cooldownKey} null = oturum damgası yok). Sayaç bean'i yokken (dilimli testler) sınır yok.
     *
     * @return sayılan deneme — yürütülmezse (motor meşgul) {@link #dbqHourlyRefund} ile geri verilir (D-5); bean yoksa null
     */
    private com.sitemonitor.service.dbquery.DbQueryTestQuota.Ticket dbqHourlyQuota(HttpSession session, String cooldownKey) {
        if (dbQueryTestQuota == null) return null;
        try {
            return dbQueryTestQuota.consume(session);
        } catch (DbQueryApiException e) {
            if (cooldownKey != null) session.removeAttribute(cooldownKey);
            throw e;
        }
    }

    /** Yürütülmeyen denemenin saatlik hakkını geri verir (inceleme D-5; "deneme yapılmadı" denirken hak düşmesin). */
    private void dbqHourlyRefund(com.sitemonitor.service.dbquery.DbQueryTestQuota.Ticket ticket) {
        if (dbQueryTestQuota == null || ticket == null) return;
        try {
            dbQueryTestQuota.refund(ticket);
        } catch (RuntimeException e) {
            log.warn("Saatlik deneme hakkı geri verilemedi: {}", e.getClass().getSimpleName());
        }
    }

    /** Oturum başına bekleme (Long öznitelik) — 429 RATE_LIMITED + retry_after_seconds. */
    private static void dbqCooldown(HttpSession session, String key, int seconds) {
        long now = System.currentTimeMillis();
        long windowMs = seconds * 1000L;
        Object prev = session.getAttribute(key);
        if (prev instanceof Long p && now - p < windowMs) {
            long wait = (windowMs - (now - p) + 999) / 1000;
            throw DbQueryApiException.tooMany("RATE_LIMITED", com.sitemonitor.util.Msg.t(
                    "Çok sık deneme; " + wait + " sn sonra yeniden deneyin.", "Too many tests; try again in " + wait + " s."), wait);
        }
        session.setAttribute(key, Long.valueOf(now));
    }

    /** Sorgunun SHA-256 öneki (16 hex) — değişiklik izi. */
    static String dbqSqlHash(String sql) {
        if (sql == null) return null;
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /** Ad değişti: bu izlemenin açık alarmları yeni ada taşınır (sahiplik: EscalationService.closableBy). */
    private void rekeyDbQueryAlarms(DbQueryMonitor m, String oldName) {
        Map<String, Object> owner = ownerCtx(m.getId(), m.getTeamId(), null);
        for (String t : DBQUERY_ALERT_TYPES) {
            for (AlertEvent a : alertEventRepo.findOpenAlerts(oldName, t)) {
                if (!EscalationService.closableBy(a, owner)) continue;
                rekeyOpenAlarm(a, m.getName());
            }
        }
    }

    /** İzleme → açık alarmı (FAIL > THRESHOLD > SLOW, sonra seviye) — tek sorgu; ad tüm takımlarda tekil, sahiplik bağlamdan. */
    private Map<Long, AlertEvent> openDbQueryAlarms(List<DbQueryMonitor> monitors) {
        Set<String> names = monitors.stream().map(DbQueryMonitor::getName).filter(Objects::nonNull).collect(Collectors.toSet());
        if (names.isEmpty()) return Map.of();
        List<AlertEvent> open = alertEventRepo.findOpenByDomainIn(names).stream()
                .filter(e -> DBQUERY_ALERT_TYPES.contains(e.getAlertType())).toList();
        if (open.isEmpty()) return Map.of();
        Map<Long, AlertEvent> out = new HashMap<>();
        for (DbQueryMonitor m : monitors) {
            Map<String, Object> owner = ownerCtx(m.getId(), m.getTeamId(), null);
            open.stream()
                    .filter(a -> m.getName() != null && m.getName().equals(a.getDomain()) && EscalationService.closableBy(a, owner))
                    .max(java.util.Comparator.comparingInt((AlertEvent a) -> dbqTypeRank(a.getAlertType())).thenComparingInt(MonitoringController::sev))
                    .ifPresent(a -> out.put(m.getId(), a));
        }
        return out;
    }

    private static int dbqTypeRank(String t) {
        if (EscalationService.TYPE_DBQUERY_FAIL.equals(t)) return 3;
        if (EscalationService.TYPE_DBQUERY_THRESHOLD.equals(t)) return 2;
        return 1;
    }

    private Map<Long, DbQueryCheck> dbqLatest() {
        try {
            return dbqCheckRepo().findLatestPerMonitor().stream()
                    .filter(c -> c.getMonitorId() != null)
                    .collect(Collectors.toMap(DbQueryCheck::getMonitorId, c -> c, (a, b) -> a));
        } catch (DbQueryApiException e) {
            throw e;
        } catch (RuntimeException e) {
            // Son çalıştırma okunamadı: liste yine döner, satırlarda "son çalıştırma" alanları YOK (bilinmiyor ≠ sağlıklı)
            log.warn("Veritabanı sorgu izlemesi son çalıştırmaları okunamadı: {}", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    private Map<Long, DbConnectionProfile> dbqProfiles(List<DbQueryMonitor> monitors) {
        Set<Long> ids = monitors.stream().map(DbQueryMonitor::getProfileId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) return Map.of();
        Map<Long, DbConnectionProfile> out = new HashMap<>();
        for (DbConnectionProfile p : dbQueryConnRepo().findAllById(ids)) out.put(p.getId(), p);
        return out;
    }

    /**
     * Bağlantı ayrıntısı (sunucu / port / veritabanı) bağlantıyı GÖREBİLENE — bağlantı ucuyla TEK kural
     * ({@link DbConnectionProfileService#canRead}: kendi kapsam ya da global görüntüleyici). 7/24 operatörü ve paylaşım okuyucusu
     * yalnız ad + tür görür (inceleme 2026-10-31, Y1 / K5: 7/24 operatörü her takımın bağlantı adresini izleme listesinden
     * okuyordu; bağlantı takım belgesidir, 7/24 de paylaşım da açmaz).
     */
    private static boolean dbqProfileDetail(HttpSession session, Long teamId) {
        return DbConnectionProfileService.canRead(session, teamId);
    }

    /** Saklı zamanlama JSON'ları → API biçimi (gevşek okuma; bozuk kolon boş liste). */
    private static Map<String, Object> dbqScheduleApi(DbQueryMonitor m) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("schedule_mode", m.getScheduleMode() == null ? DbQueryMonitor.MODE_INTERVAL : m.getScheduleMode());
        s.put("interval_seconds", m.getIntervalSeconds());
        s.put("cron_expression", m.getCronExpression());
        s.put("windows", dbqJsonList(m.getWindowsJson()));
        s.put("blackouts", dbqJsonList(m.getBlackoutJson()));
        s.put("skip_holidays", Boolean.TRUE.equals(m.getSkipHolidays()));
        s.put("skip_dates", dbqJsonList(m.getSkipDatesJson()));
        return s;
    }

    private static List<Object> dbqJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            @SuppressWarnings("unchecked")
            List<Object> l = SCRIPTED_MAPPER.readValue(json, List.class);
            return l == null ? List.of() : l;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Kontrol satırının kural sonuçları (saklı JSON) — gevşek okuma; anahtarlar tek sözcük (id, label, kind, actual …). */
    private static List<Object> dbqRuleResults(String json) {
        return dbqJsonList(json);
    }

    /** Kontrol geçmişi satırı (dbquery-api.md §1 history) — satır VERİSİ yok. */
    public static Map<String, Object> dbqCheckRow(DbQueryCheck c) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", c.getId());
        r.put("checked_at", c.getCheckedAt());
        r.put("ok", c.getOk());
        r.put("status", c.getStatus());
        r.put("breach_level", c.getBreachLevel());
        r.put("duration_ms", c.getDurationMs());
        r.put("row_count", c.getRowCount());
        r.put("row_count_capped", Boolean.TRUE.equals(c.getRowCountCapped()));
        r.put("metric_value", c.getMetricValue());
        r.put("slow", Boolean.TRUE.equals(c.getSlow()));
        r.put("manual", Boolean.TRUE.equals(c.getManual()));
        // Teyit / kurtarma yeniden kontrolü (bant dışı — değişim kuralının tabanına girmez)
        r.put("recheck", Boolean.TRUE.equals(c.getRecheck()));
        r.put("error", c.getErrorMessage());
        r.put("failure_reason", c.getFailureReason());
        r.put("rule_results", dbqRuleResults(c.getRuleResultsJson()));
        return r;
    }

    /** "Sorguyu dene" yanıtı — {@code mailRows} (satır verisi) ASLA yanıta girmez. */
    private static Map<String, Object> dbqTestResult(DbQueryCheckerService.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (r == null) {
            out.put("status", DbQueryCheck.STATUS_FAIL);
            out.put("error", com.sitemonitor.util.Msg.t("Deneme sonucu alınamadı.", "No test result was returned."));
            out.put("columns", List.of());
            out.put("rule_results", List.of());
            return out;
        }
        out.put("status", r.status());
        out.put("breach_level", r.level());
        out.put("duration_ms", r.durationMs());
        out.put("row_count", r.rowCount());
        out.put("row_count_capped", r.rowCountCapped());
        out.put("slow", r.slow());
        List<Map<String, Object>> cols = new ArrayList<>();
        if (r.columnInfo() != null) {
            for (DbQueryRunner.Column c : r.columnInfo()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("name", c.name());
                cm.put("type", c.type());
                cols.add(cm);
            }
        }
        out.put("columns", cols);
        List<Map<String, Object>> rules = new ArrayList<>();
        if (r.ruleResults() != null) for (DbQueryEvaluator.RuleResult x : r.ruleResults()) rules.add(dbqRuleResultApi(x));
        out.put("rule_results", rules);
        out.put("metric_value", r.metricValue());
        out.put("error", r.error());
        out.put("failure_reason", r.failureReason());
        if (r.queryWindow() != null && !r.queryWindow().isEmpty()) out.put("query_window", r.queryWindow());
        return out;
    }

    /**
     * Deneme ucunun kural sonucu — kontrol geçmişi / liste satırlarıyla AYNI alan listesi (tek yer
     * {@link DbQueryAlarmText#ruleResultApi}: parmak izi + akıllı kural taban özeti dahil; dbq2 D, 2026-11-05).
     */
    static Map<String, Object> dbqRuleResultApi(DbQueryEvaluator.RuleResult x) {
        return com.sitemonitor.service.dbquery.DbQueryAlarmText.ruleResultApi(x);
    }

    /** Kova noktalarına ek alanlar: ortalama satır sayısı / ölçülen değer ve kovanın en kötü durumu. */
    private void dbqDecorateSeries(Map<String, Object> out, List<Object[]> raw, String from, String to) {
        Object series = out.get("series");
        if (!(series instanceof List<?> list) || list.isEmpty()) return;
        int keyLen = bucketKeyLen(from, to);
        Map<String, double[]> rows = new HashMap<>();     // [toplam, adet]
        Map<String, double[]> values = new HashMap<>();
        Map<String, Integer> worst = new HashMap<>();      // 0 OK, 1 UNKNOWN, 2 BREACH, 3 FAIL
        for (Object[] r : raw) {
            String ts = (String) r[0];
            if (ts == null || ts.length() < keyLen) continue;
            String key = ts.substring(0, keyLen);
            if (r[2] instanceof Number n) { double[] a = rows.computeIfAbsent(key, k -> new double[2]); a[0] += n.doubleValue(); a[1]++; }
            if (r[3] instanceof Number n) { double[] a = values.computeIfAbsent(key, k -> new double[2]); a[0] += n.doubleValue(); a[1]++; }
            int rank = Boolean.FALSE.equals(r[4]) || DbQueryCheck.STATUS_FAIL.equals(r[5]) ? 3
                    : DbQueryCheck.STATUS_BREACH.equals(r[5]) ? 2 : DbQueryCheck.STATUS_UNKNOWN.equals(r[5]) ? 1 : 0;
            worst.merge(key, rank, Math::max);
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> pt)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) pt;
            String ts = String.valueOf(p.get("ts"));
            if (ts.length() < keyLen) continue;
            String key = ts.substring(0, keyLen);
            double[] rc = rows.get(key);
            double[] mv = values.get(key);
            p.put("row_count", rc == null || rc[1] == 0 ? null : Math.round(rc[0] / rc[1]));
            p.put("metric_value", mv == null || mv[1] == 0 ? null : mv[0] / mv[1]);
            Integer w = worst.get(key);
            p.put("status", w == null ? null : w == 3 ? DbQueryCheck.STATUS_FAIL : w == 2 ? DbQueryCheck.STATUS_BREACH
                    : w == 1 ? DbQueryCheck.STATUS_UNKNOWN : DbQueryCheck.STATUS_OK);
        }
    }

    /**
     * Liste / kayıt yanıtı satırı (dbquery-api.md §1 Row). Standart alanlar (takım, grup, bildirim, 7/24, teyit / kurtarma) öteki
     * türlerle aynı; bağlantı yalnız ÖZET (parola / kullanıcı adı YOK; paylaşımla görene sunucu ayrıntısı da yok). Son çalıştırma
     * yoksa durum alanları yazılmaz (ön yüz "henüz çalışmadı" der — bilinmiyor ≠ sağlıklı).
     */
    private Map<String, Object> enrichDbQuery(DbQueryMonitor m, DbQueryCheck latest, Map<Long, String> teams,
                                              AlertEvent openAlarm, DbConnectionProfile profile, boolean profileDetail) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",                    m.getId());
        item.put("name",                  m.getName());
        item.put("active",                m.getActive());
        item.put("team_id",               m.getTeamId());
        item.put("team_name",             m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("group_name",            m.getGroupName());
        item.put("tags",                  m.getTags());
        item.put("notification_group_id", m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("alert_level",           com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email",          m.getNotifyEmail());
        item.put("notify_webhook",        m.getNotifyWebhook());
        item.put("confirm_attempts",          m.getConfirmAttempts());
        item.put("confirm_interval_seconds",  m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("created_at",            m.getCreatedAt());
        item.put("created_by_name",       m.getCreatedByName());
        item.put("updated_at",            m.getUpdatedAt());
        item.put("updated_by_name",       m.getUpdatedByName());
        item.put("active_alarm",          openAlarm != null);
        item.put("alarm_level",           openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged",    openAlarm != null ? openAlarm.getAcknowledged() : null);
        item.put("alarm_type",            openAlarm != null ? openAlarm.getAlertType() : null);
        item.put("profile_id",            m.getProfileId());
        if (profile != null && Objects.equals(profile.getTeamId(), m.getTeamId())) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", profile.getId());
            p.put("name", profile.getName());
            p.put("db_type", profile.getDbType());
            p.put("host", profileDetail ? profile.getHost() : null);
            p.put("port", profileDetail ? profile.getPort() : null);
            p.put("database_name", profileDetail ? profile.getDatabaseName() : null);
            item.put("profile", p);
        } else {
            item.put("profile", null);
            item.put("profile_missing", m.getProfileId() != null);
        }
        item.put("purpose",               m.getPurpose());
        item.put("sql_text",              m.getSqlText());
        item.put("query_timeout_seconds", m.getQueryTimeoutSeconds());
        item.put("max_rows",              m.getMaxRows());
        item.put("rule_logic",            m.getRuleLogic() == null ? DbQueryMonitor.LOGIC_ANY : m.getRuleLogic());
        item.put("slow_query_ms",         m.getSlowQueryMs());
        item.put("rules",                 com.sitemonitor.service.dbquery.DbQueryTemplateService.rulesApi(m.getRulesJson()));
        item.putAll(dbqScheduleApi(m));
        item.put("next_run_at",           m.getNextRunAt());
        // Ardışık atlanan çalışma (izin / meşguliyet) — 600 sn'yi aşan atlama genel bakışta "gecikmiş" sayılır
        item.put("skipped_runs",          m.getSkippedRuns() == null ? 0 : m.getSkippedRuns());
        item.put("skip_reason",           m.getSkipReason());
        item.put("skipped_since",         m.getSkippedSince());
        item.put("mail_include_rows",     !Boolean.FALSE.equals(m.getMailIncludeRows()));
        item.put("mail_columns",          dbqJsonList(m.getMailColumnsJson()));
        item.put("masked_columns",        dbqJsonList(m.getMaskedColumnsJson()));
        item.put("mail_subject_template", m.getMailSubjectTemplate());
        item.put("mail_columns_mode",     dbqMailMode(m.getMailColumnsMode(), null));
        // r177: ardışık yapılandırma sorunuyla değerlendirilemeyen zamanlanmış çalıştırma (eşiğe ulaşınca DB_RULE_UNEVALUABLE)
        item.put("unknown_runs",          m.getUnknownRuns() == null ? 0 : m.getUnknownRuns());
        if (latest != null) {
            item.put("status",            latest.getStatus());
            item.put("breach_level",      latest.getBreachLevel());
            item.put("ok",                latest.getOk());
            item.put("duration_ms",       latest.getDurationMs());
            item.put("row_count",         latest.getRowCount());
            item.put("row_count_capped",  Boolean.TRUE.equals(latest.getRowCountCapped()));
            item.put("metric_value",      latest.getMetricValue());
            item.put("slow",              Boolean.TRUE.equals(latest.getSlow()));
            item.put("error",             latest.getErrorMessage());
            item.put("failure_reason",    latest.getFailureReason());
            item.put("last_check",        latest.getCheckedAt());
            item.put("rule_results",      dbqRuleResults(latest.getRuleResultsJson()));
        }
        return item;
    }

    // ── Senaryo İzleme (Scripted Check / k6) — 10. tür (serbest-form) ──────────
    private static final com.fasterxml.jackson.databind.ObjectMapper SCRIPTED_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    @GetMapping("/scripted")
    public ResponseEntity<Map<String, Object>> listScripted(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, com.sitemonitor.model.ScriptedCheck> latest = scriptedCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(com.sitemonitor.model.ScriptedCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        List<com.sitemonitor.model.ScriptedMonitor> monitors = scriptedMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Set<String> names = monitors.stream().map(com.sitemonitor.model.ScriptedMonitor::getName).collect(Collectors.toSet());
        Map<String, AlertEvent> open = openAlarmsByDomain(names, EscalationService.TYPE_SCRIPTED_FAIL);
        // Yavas kosum alarmi kartta da gorunsun; FAIL (kesinti) varsa O oncelikli — iki rozet
        // yerine tek ve en severe olani gosterilir (DNS rozetindeki karar ile ayni).
        Map<String, AlertEvent> slowOpen = openAlarmsByDomain(names, EscalationService.TYPE_SCRIPTED_SLOW);
        // "Hiç başarılı olmamış" monitörler — tek toplu sorgu (monitör başına sorgu YOK).
        // Bu ayrım arıza ile yapılandırma kusurunu ayırır: 288 koşumun 288'i düşen bir monitör
        // "bir şey bozuldu" değil "hiç çalışmadı" demektir (2026-08 saha vakası).
        Set<Long> everPassed = new java.util.HashSet<>(scriptedCheckRepo.monitorIdsWithSuccess());
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> {
                    AlertEvent al = open.getOrDefault(m.getName(), slowOpen.get(m.getName()));
                    Map<String, Object> item = enrichScripted(m, latest.get(m.getId()), teams, al);
                    // Hiç koşmamış monitör "hiç başarılı olmamış" SAYILMAZ — henüz denenmedi.
                    item.put("never_succeeded", latest.get(m.getId()) != null && !everPassed.contains(m.getId()));
                    return item;
                }).toList();
        // Son koşumun TLS hostlarına sertifika durumu — sayfa başına TEK toplu okuma (2026-10-31, k6 inceleme D1).
        decorateScriptedTls(result, session);
        Map<String, Object> out = new LinkedHashMap<>();
        // Satır bayrakları öteki sekiz türle AYNI (2026-10-16, kullanıcı kararı: paylaşımda k6 da tam düzenlenir —
        // "yetki verdiği kişi aynı o ekipteki gibi"; 2026-10-12'deki "k6 paylaşımla düzenlenmez" istisnası kaldırıldı)
        out.put("monitors", withRevealFlag(session, withCheckFlag(session, result)));
        out.put("k6_available", scriptedChecker.isAvailable());
        out.put("k6_version", scriptedChecker.version());
        // Etkin ikili bulundu ama sürümü desteklenmiyorsa (en az v2.0.0; 2026-10-30) o sürüm — ekran "bulunamadı" yerine
        // "desteklenmiyor" der. Yoksa alan hiç yazılmaz.
        String unsupported = scriptedChecker.unsupportedVersion();
        if (unsupported != null) out.put("k6_unsupported_version", unsupported);
        // Vekilin ETKİN durumu — "AUTO seçtim, demek ki vekilden geçiyor" varsayımı yanlış olabiliyor:
        // Go, NO_PROXY listesindeki her girdiyi SONEK olarak uygular (`akbank.com` ⇒ tüm alt alanlar),
        // yani eşleşen hedefler AUTO'da bile doğrudan çıkar. Bu iki alan, formda kararın gerçekte ne
        // olacağını gösterebilmek için var (2026-08: dört sürüm boyunca yanlış teşhise sebep oldu).
        out.put("proxy_configured", proxySettings.enabled());
        out.put("no_proxy", proxySettings.noProxyList());
        boolean canManage = permissionService.allows((String) session.getAttribute("systemRole"), "monitoring.scripted", "edit");
        out.put("can_manage", canManage);
        return ok(out);
    }

    @PostMapping("/scripted")
    public ResponseEntity<Map<String, Object>> createScripted(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");   // ADMIN + TEAM_ADMIN (PO) — k6 = keyfi kod
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("name"))) return badRequest("ad zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşımla yazılabilen takımda yeni kayıt bildirim yönlendirmesini varsayılanda bırakır (öteki türlerle aynı)
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.ScriptedMonitor());
        if (blank(body.get("groupName"))) return badRequest("Grup seçimi zorunludur; izleme oluşturulamıyor.");
        String name = body.get("name").toString().trim();
        if (scriptedMonitorRepo.existsDuplicate(name, teamId, null))
            return badRequest("Bu ad bu takımda zaten kullanılıyor; mükerrer izleme oluşturulamaz.");
        String scanErr = scanScriptOrError(body.get("script"));
        if (scanErr != null) return badRequest(scanErr);
        var diag = validateScripted(body.get("script"), body.get("env"), body.get("timeoutSeconds"));
        if (diag.blocked()) return badRequest(diag.blocking());
        // Env adı/boyutu (2026-10-08): ayrılmış ad (K6_*, GO*, *PROXY*, SSL_*, PATH …), geçersiz biçim, > 50 değişken
        // ya da > 8192 karakterlik değer → 400 VALIDATION_FAILED (fields.env). Hiçbir yan etkiden ÖNCE.
        com.sitemonitor.service.ScriptedEnvPolicy.validateForSave(body.get("env"), Map.of());
        // k6r D2: zamanlama penceresi / cron — gövdede varsa doğrulanır (hiçbir yan etkiden ÖNCE); yoksa bugünkü yol
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec k6Sched = scriptedScheduleOrThrow(body, null);
        String now = ISO.format(Instant.now());
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setName(name);
        m.setTeamId(teamId);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyScriptedFields(m, body, null);
        if (k6Sched != null) com.sitemonitor.service.ScriptedSchedule.apply(k6Sched, m, Instant.now(), scriptedHolidays());   // k6r D2
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        monitorHistory.stampCreated(m, session);
        com.sitemonitor.model.ScriptedMonitor saved = scriptedMonitorRepo.save(m);
        // İlk sürüm: 1.0.0 (seq 0). Etiket monitör satırına da yazılır ki liste/rozet sürüm
        // tablosunu sorgulamak zorunda kalmasın.
        saved.setScriptVersion(writeScriptVersion(saved, "CREATE", null, str(body.get("versionNote")), session));
        saved = scriptedMonitorRepo.save(saved);
        clearDraft(session, String.valueOf(saved.getId()));
        clearDraft(session, "new");                 // "yeni monitör" taslağı artık gerçek kayda dönüştü
        auditService.recordAction("MONITOR_CREATE", session, "SCRIPTED_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                AuditDiff.diff(null, AuditDiff.snapshot(saved, SCRIPTED_FIELDS)));
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.SCRIPTED, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, SCRIPTED_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.SCRIPTED, saved.getId(), saved.getName(), saved.getName(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        // Uyarılar YANITTA taşınır, istekte değil: kaydetme payload'ının şekli değişmez
        // (frontend testi create payload'ını tam eşitlikle pinliyor).
        Map<String, Object> out = new LinkedHashMap<>(enrichScripted(saved, null, teamNameMap(), null));
        withRevealFlag(session, List.of(out));
        List<String> warnings = withFileReadWarning(body.get("script"), diag.warnings());
        if (!warnings.isEmpty()) out.put("warnings", warnings);
        return ok(out);
    }

    @PutMapping("/scripted/{id}")
    public ResponseEntity<Map<String, Object>> updateScripted(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = scriptedMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, SCRIPTED_FIELDS)).orElse(null);
        String scanErr = scanScriptOrError(body.get("script"));
        if (scanErr != null) return badRequest(scanErr);
        // Uyarılar CREATE'te olduğu gibi UPDATE yanıtında da taşınmalı: kullanıcı script'ini
        // düzenlerken (asıl düzeltme anı) "__ENV tanımsız", "doğrulama atlandı" gibi uyarıları
        // görmezse o uyarılar pratikte hiç görünmez.
        var diag = body.get("script") != null
                ? validateScripted(body.get("script"), body.get("env"), body.get("timeoutSeconds"))
                : new com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics(null, java.util.List.of());
        if (diag.blocked()) return badRequest(diag.blocking());
        return scriptedMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            if (body.containsKey("groupName") && blank(body.get("groupName"))) return badRequest("Grup seçimi zorunludur.");
            // Env doğrulaması (2026-10-08) — ad değişikliği/alarm taşıma gibi yan etkilerden ÖNCE. Monitörde ZATEN kayıtlı
            // adlar biçim kurallarından muaf (eski kayıt düzenlenebilir kalır); koşumu etkileyen ayrılmış adlar her zaman 400.
            if (body.containsKey("env"))
                com.sitemonitor.service.ScriptedEnvPolicy.validateForSave(body.get("env"), storedEnvValues(m.getEnvJson()));
            // k6r D2: zamanlama (gövdede varsa) — doğrulama yan etkilerden ÖNCE; önceki tanım plan sıfırlama kararı için saklanır
            com.sitemonitor.service.dbquery.DbQuerySchedule.Spec k6Sched = scriptedScheduleOrThrow(body, m);
            com.sitemonitor.model.ScriptedMonitor schedBefore = scheduleCopy(m);
            String oldName = m.getName();
            // Ad takım içinde TEKİLDİR (create ile aynı kural): alarm anahtarı monitör adı olduğu için aynı takımda iki
            // aynı adlı izleme alarmlarını paylaşırdı. Yalnız ad ya da takım DEĞİŞİYORSA denetlenir — eski mükerrer kayıtların
            // ilgisiz düzenlemesi (aralık vb.) reddedilmesin.
            String intendedName = body.get("name") != null ? body.get("name").toString().trim() : oldName;
            Long intendedTeam = body.containsKey("teamId")
                    ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
            if (intendedName != null
                    && (!intendedName.equals(oldName) || !Objects.equals(intendedTeam, m.getTeamId()))
                    && scriptedMonitorRepo.existsDuplicate(intendedName, intendedTeam, id))
                return badRequest("Bu ad bu takımda zaten kullanılıyor; mükerrer izleme oluşturulamaz.");
            if (body.get("name")   != null) m.setName(body.get("name").toString().trim());
            // Rename: scripted alarm anahtarı monitör ADI (diğer türlerde gerçek hedef URL/host) — ad
            // değişirse açık SCRIPTED_FAIL alarmının bağı kopar (delete akışı 'resolveOpenAlertsSilently'
            // ile telafi ediyor ama rename etmiyordu). Açık alarmı yeni ada taşı — YALNIZ bu izlemenin
            // olayını: ad yalnız takım içinde tekil, aynı addaki BAŞKA takımın açık alarmı taşınmaz
            // (sahiplik kuralı silme/duraklatmadakiyle aynı: EscalationService.closableBy).
            if (oldName != null && !oldName.equals(m.getName())) {
                Map<String, Object> owner = ownerCtx(m.getId(), m.getTeamId(), null);
                for (String t : List.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW)) {
                    for (com.sitemonitor.model.AlertEvent a : alertEventRepo.findOpenAlerts(oldName, t)) {
                        if (!EscalationService.closableBy(a, owner)) continue;
                        rekeyOpenAlarm(a, m.getName());
                    }
                }
            }
            if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("teamId"))    m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            if (body.get("active") instanceof Boolean b) {
                // Kullanıcı izlemeyi YENİDEN AÇIYORSA anomali kapatmasının sebebi düşer: uyarı,
                // düzeltilmiş bir izlemenin üstünde sonsuza kadar asılı kalmamalı. Kapatma kararı
                // aktivite akışında ve denetim kaydında zaten kalıcıdır.
                if (b && Boolean.FALSE.equals(m.getActive()) && m.getDisabledReason() != null) {
                    log.info("Anomali ile kapatılan izleme kullanıcı tarafından yeniden açıldı: {} ({})",
                            m.getName(), actor(session));
                    m.setDisabledReason(null);
                    m.setDisabledAt(null);
                }
                closeAlertsOnPause(m.getActive(), body.get("active"), m.getName(), Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW), ownerCtx(m.getId(), m.getTeamId(), null));
                m.setActive(b);
            }
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (body.get("confirmAttempts") != null)         m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null)  m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)          m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            String oldScript = m.getScript();
            String oldEnv = m.getEnvJson();
            applyScriptedFields(m, body, m.getEnvJson());
            if (k6Sched != null) com.sitemonitor.service.ScriptedSchedule.apply(k6Sched, m, Instant.now(), scriptedHolidays(), schedBefore);   // k6r D2 (aynı CRON planı: etkin aralık korunur)
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            com.sitemonitor.model.ScriptedMonitor saved = scriptedMonitorRepo.save(m);
            if (baselineConfigService != null   // script / env (ölçülen = taban çizgisi hedefi) değişti → eski süre örnekleri karışmasın (ad değişimi hedefi değiştirmez)
                    && (!java.util.Objects.equals(oldScript, saved.getScript()) || !java.util.Objects.equals(oldEnv, saved.getEnvJson())))
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED, saved.getId());
            // k6r D2: zamanlama değiştiyse plan sıfırlanır — yanıt da sıfırlanmış planı söyler (inceleme #6; eski plan değil)
            boolean k6Replanned = scriptedReplanIfChanged(schedBefore, saved);
            // Sürüm YALNIZ içerik (script/env) değişince yazılır: aralık/timeout gibi ayar
            // düzenlemeleri sürüm geçmişini gereksiz satırlarla şişirmemeli.
            if (contentChanged(oldScript, oldEnv, saved)) {
                String ev = blank(body.get("restoredFrom")) ? "EDIT" : "RESTORE";
                String note = blank(body.get("restoredFrom")) ? str(body.get("versionNote"))
                        : str(body.get("restoredFrom")) + " sürümünden geri yüklendi";
                saved.setScriptVersion(writeScriptVersion(saved, ev, str(body.get("bumpType")), note, session));
                saved = scriptedMonitorRepo.save(saved);
            }
            // Taslak YALNIZ formun içeriği (betik / env) kaydedilince silinir: toplu düzenleme (aralık, etiket) ya da toplu
            // duraklatma gövdesi betik taşımaz — kullanıcının kaydedilmemiş taslağı sessizce silinmesin (2026-11-19)
            if (body.containsKey("script") || body.containsKey("env")) clearDraft(session, String.valueOf(saved.getId()));
            auditService.recordAction("MONITOR_UPDATE", session, "SCRIPTED_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, SCRIPTED_FIELDS)));
            // Script SÜRÜM geçmişi (scripted_script_versions) ile bu AYRI şeylerdir: orası script
            // gövdesinin sürümlerini, burası yapılandırmanın (aralık/eşik/takım/aktiflik) geçmişini
            // tutar. İkisi de aynı monitörde ama farklı sorulara cevap verir.
            var changeRow = monitorHistory.record(MonitorHistoryService.SCRIPTED, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, SCRIPTED_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.SCRIPTED, saved.getName(), session);
            if (k6Replanned) saved.setNextRunAt(null);   // inceleme #6: yanıt sıfırlanmış planı söyler, eskisini değil
            Map<String, Object> out = new LinkedHashMap<>(enrichScripted(saved,
                    scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getName(), EscalationService.TYPE_SCRIPTED_FAIL).orElse(null)));
            withRevealFlag(session, List.of(out));
            List<String> warnings = withFileReadWarning(body.get("script"), diag.warnings());
            if (!warnings.isEmpty()) out.put("warnings", warnings);
            return ok(out);
        }).orElse(notFound("Sentetik izleme bulunamadı"));
    }

    // ── Sürüm geçmişi ────────────────────────────────────────────────────────

    /** Sürüm listesi — script GÖVDESİ hariç (yüzlerce sürümde yanıt şişmesin); önizleme ayrı uçtan. */
    @GetMapping("/scripted/{id}/versions")
    public ResponseEntity<Map<String, Object>> scriptedVersions(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        var mon = scriptedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sentetik izleme bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());
        if (deny != null) return deny;
        // Sürüm başına koşum karnesi TEK sorguyla, döngüden ÖNCE: satır başına sayım N+1 olurdu.
        Map<String, long[]> stats = versionRunStats(scriptedCheckRepo.runStatsByScriptVersion(id));
        List<Map<String, Object>> rows = scriptedVersionRepo.findByMonitorIdOrderBySequenceNoDesc(id).stream()
                .map(v -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("id", v.getId());
                    r.put("version", v.getVersion());
                    r.put("sequence_no", v.getSequenceNo());
                    r.put("event_type", v.getEventType());
                    r.put("note", v.getNote());
                    r.put("created_at", v.getCreatedAt());
                    r.put("created_by", v.getCreatedBy());
                    r.put("script_chars", v.getScript() == null ? 0 : v.getScript().length());
                    r.put("current", v.getVersion() != null && v.getVersion().equals(mon.getScriptVersion()));
                    // "Bu sürüm sahada ne yaptı?" — bozuk sürüm listede kırmızı görünsün.
                    long[] st = stats.get(v.getVersion());
                    r.put("run_count",  st == null ? 0L : st[0]);
                    r.put("fail_count", st == null ? 0L : st[1]);
                    return r;
                }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("versions", rows);
        out.put("current_version", mon.getScriptVersion());
        return ok(out);
    }

    /**
     * {@code [sürüm, koşum, hata]} satırlarını sürüm→sayaç haritasına çevirir.
     *
     * <p>Saf/statik: Spring context'i olmadan test edilir. Sürüm dizeleri monitör başına
     * benzersizdir ({@code nextVersion} kesin artan), o yüzden dizeyle anahtarlamak güvenli.
     * Null sürüm atılır (sürümleme öncesi kayıtlar hiçbir sürümün karnesine yazılmamalı).
     */
    static Map<String, long[]> versionRunStats(List<Object[]> rows) {
        Map<String, long[]> out = new LinkedHashMap<>();
        if (rows == null) return out;
        for (Object[] r : rows) {
            if (r == null || r.length < 3 || r[0] == null) continue;
            long total = r[1] instanceof Number n ? n.longValue() : 0L;
            long fail  = r[2] instanceof Number n ? n.longValue() : 0L;
            out.put(String.valueOf(r[0]), new long[]{ total, fail });
        }
        return out;
    }

    /** Tek sürümün gövdesi — önizleme ve "editöre yükle" için. */
    @GetMapping("/scripted/{id}/versions/{versionId}")
    public ResponseEntity<Map<String, Object>> scriptedVersionDetail(@PathVariable Long id, @PathVariable Long versionId,
                                                                     HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        var mon = scriptedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sentetik izleme bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());
        if (deny != null) return deny;
        var v = scriptedVersionRepo.findById(versionId).orElse(null);
        // Başka monitörün sürüm id'siyle içerik çekilememeli (yetki sınırı monitör üzerinden kuruluyor).
        if (v == null || !id.equals(v.getMonitorId())) return notFound("Sürüm bulunamadı");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", v.getId());
        out.put("version", v.getVersion());
        out.put("event_type", v.getEventType());
        out.put("note", v.getNote());
        out.put("created_at", v.getCreatedAt());
        out.put("created_by", v.getCreatedBy());
        out.put("script", v.getScript());
        out.put("env", envForClient(v.getEnvJson()));   // secret değerler düz metin DÖNMEZ
        return ok(out);
    }

    // ── Otomatik taslak ──────────────────────────────────────────────────────

    /**
     * Taslak upsert — otomatik kaydetme buraya gelir.
     *
     * <p>DİKKAT: {@code PUT /scripted/{id}} KULLANILAMAZ; o uç her çağrıda {@code validateScripted}
     * ile bir k6 alt süreci başlatıyor. 30 saniyede bir otomatik kayıt bunu tetikleseydi k6 havuzu
     * (pool-size 2) tükenir ve gerçek izleme koşumları sıraya girerdi. Bu uç DOĞRULAMA YAPMAZ:
     * taslak yarım/bozuk script içerebilir, amaç yalnız kaybolmamasıdır.
     */
    // POST da kabul edilir: sekme kapanırken `navigator.sendBeacon` YALNIZ POST atabiliyor ve
    // beacon, fetch'in iptal edildiği o anda taslağı kurtaran son şans.
    @RequestMapping(value = "/scripted/draft", method = { RequestMethod.PUT, RequestMethod.POST })
    public ResponseEntity<Map<String, Object>> saveScriptedDraft(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");
        String owner = actor(session);
        String key = draftKey(body.get("monitorKey"));
        var draft = scriptedDraftRepo.findByOwnerAndMonitorKey(owner, key)
                .orElseGet(com.sitemonitor.model.ScriptedDraft::new);
        draft.setOwner(owner);
        draft.setMonitorKey(key);
        draft.setMonitorId("new".equals(key) ? null : Long.valueOf(key));
        draft.setMonitorName(str(body.get("monitorName")));
        draft.setFormJson(str(body.get("formJson")));
        draft.setUpdatedAt(ISO.format(Instant.now()));
        scriptedDraftRepo.save(draft);
        return ok(Map.of("monitor_key", key, "updated_at", draft.getUpdatedAt()));
    }

    /** Kullanıcının KENDİ taslakları — "devam et" şeridi ve düzenleme modalı bunu okur. */
    @GetMapping("/scripted/drafts")
    public ResponseEntity<Map<String, Object>> myScriptedDrafts(HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");
        List<Map<String, Object>> rows = scriptedDraftRepo.findByOwnerOrderByUpdatedAtDesc(actor(session)).stream()
                .map(d -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("monitor_key", d.getMonitorKey());
                    r.put("monitor_id", d.getMonitorId());
                    r.put("monitor_name", d.getMonitorName());
                    r.put("form_json", d.getFormJson());
                    r.put("updated_at", d.getUpdatedAt());
                    return r;
                }).toList();
        return ok(Map.of("drafts", rows));
    }

    /**
     * Kullanıcının açıkça istediği silme — sessiz DEĞİL.
     *
     * <p>Silinemezse 500 döner ki arayüz "taslak silindi" deyip uyarıyı geri getirmesin
     * (yaşanan hata: türetilmiş silme sorgusu tx'siz düşüyordu, {@link #clearDraft} yutuyordu,
     * kullanıcı her açılışta aynı taslak uyarısını görüyordu).
     */
    @DeleteMapping("/scripted/draft/{monitorKey}")
    public ResponseEntity<Map<String, Object>> deleteScriptedDraft(@PathVariable String monitorKey, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");
        // Kalıcı silme; taslak k6 script gövdesi taşıyabilir. Gövde denetime YAZILMAZ (sırlar
        // env'de olabilir), ne silindiği yazılır.
        auditService.recordAction("SCRIPTED_DRAFT_DELETE", session, "SCRIPTED_MONITOR",
                draftKey(monitorKey), AuditDetail.of("monitor_key", draftKey(monitorKey)), null);
        scriptedDraftRepo.deleteByOwnerAndMonitorKey(actor(session), draftKey(monitorKey));
        return ok(Map.of("deleted", true));
    }

    /** Gövdeden metin okuma — null/boş güvenli (JSON alanları Object olarak geliyor). */
    private static String str(Object raw) {
        if (raw == null) return null;
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /** {@code "new"} ya da sayısal monitör id'si; başka her şey {@code "new"}e düşer (yol parametresi güvenliği). */
    private static String draftKey(Object raw) {
        String s = raw == null ? "" : raw.toString().trim();
        return s.matches("\\d+") ? s : "new";
    }

    /**
     * Kayıt BAŞARILI olduktan sonra taslağı düşürür — sessiz, çünkü asıl işlem (monitör kaydı)
     * bitti ve onu geri almak taslaktan daha kötü. Kullanıcının açıkça bastığı silme bu yoldan
     * GEÇMEZ ({@link #deleteScriptedDraft} hatayı yüzeye çıkarır).
     *
     * <p>Log seviyesi WARN: buranın düşmesi artık bir arıza belirtisidir. DEBUG'ta iken tam da bu
     * gizlendi — silme tx'siz koştuğu için her seferinde patlıyordu ve kimse görmüyordu.
     */
    private void clearDraft(HttpSession session, String monitorKey) {
        try {
            scriptedDraftRepo.deleteByOwnerAndMonitorKey(actor(session), monitorKey);
        } catch (Exception e) {
            log.warn("Taslak silinemedi ({}): {}", monitorKey, e.toString());
        }
    }

    @DeleteMapping("/scripted/{id}")
    public ResponseEntity<Map<String, Object>> deleteScripted(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "edit");
        // HARD delete: satır silindikten SONRA snapshot alınamaz, şimdi al.
        Map<String, Object> _before = scriptedMonitorRepo.findById(id)
                .map(x -> AuditDiff.snapshot(x, SCRIPTED_FIELDS)).orElse(null);
        return scriptedMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            escalationService.resolveOpenAlertsSilently(m.getName(),
                    Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW),
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            scriptedMonitorRepo.delete(m);
            if (baselineConfigService != null)
                baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.SCRIPTED, id);   // taban çizgisi config + örnekler
            // Taslaklar monitörle birlikte düşer (öksüz taslak "devam et" şeridinde hayalet üretirdi).
            // Sürüm geçmişi BİLİNÇLİ olarak silinmez: silinen bir monitörün script'i denetim değeri
            // taşır; öksüz satırlar retention kuralıyla temizlenir.
            try { scriptedDraftRepo.deleteByMonitorId(m.getId()); }
            catch (Exception e) { log.warn("Monitör taslakları silinemedi: {}", e.toString()); }
            auditService.recordAction("MONITOR_DELETE", session, "SCRIPTED_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // HARD delete: satır gitti ama geçmişi KALIR — silinen bir izlemenin neye benzediği
            // denetim değeri taşır (sürüm geçmişindeki aynı karar). Öksüz satırlar retention'la gider.
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.SCRIPTED, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, null, null, session);
            activityLog.recordLifecycle(ActivityLogService.SCRIPTED, m.getId(), m.getName(), m.getName(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Sentetik izleme bulunamadı"));
    }

    @GetMapping("/scripted/{id}/history")
    public ResponseEntity<?> scriptedHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        // İzin denetimi varlık denetiminden ÖNCE (scriptedResponseSeries ile aynı sıra): tersi
        // yapılınca yetkisiz çağıran var olan id'ye 403, olmayana 404 alıp id sayımı yapabiliyordu.
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.ScriptedMonitor mon = scriptedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sentetik izleme bulunamadı");
        var src = new CheckHistoryService.Source<com.sitemonitor.model.ScriptedCheck>() {
            public org.springframework.data.domain.Page<com.sitemonitor.model.ScriptedCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                var rows = fail ? scriptedCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t, p)
                                : scriptedCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
                // checks_json bu yanıtla izlemeyi GÖREN herkese gider (paylaşımla görenler dahil): maskelemeden önceki
                // koşumlar da gizli değerleri göstermesin (inceleme 2026-10-16). Satırlar depo çağrısından KOPUK döner
                // (salt-okunur işlem kapandı) — alanı değiştirmek veritabanına yazılmaz.
                List<String> secrets = rows.getContent().stream().anyMatch(c -> c.getChecksJson() != null && !c.getChecksJson().isBlank())
                        ? scriptedChecker.secretValues(mon) : List.of();
                if (!secrets.isEmpty()) {
                    for (com.sitemonitor.model.ScriptedCheck c : rows.getContent())
                        c.setChecksJson(com.sitemonitor.service.SecretMask.maskValues(c.getChecksJson(), secrets));
                }
                return rows;
            }
            public long total(String f, String t) { return scriptedCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return scriptedCheckRepo.countByMonitorIdAndOkFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return scriptedCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return scriptedCheckRepo.historyBounds(id); }
        };
        ResponseEntity<?> resp = runHistory(session, mon.getTeamId(), src, "scripted",
                mon.getName(), Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW),
                from, to, days, status, page, size, format, "scripted-history-" + id, List.of(
                new CsvColumn<>("checked_at", com.sitemonitor.model.ScriptedCheck::getCheckedAt),
                new CsvColumn<>("ok", com.sitemonitor.model.ScriptedCheck::getOk),
                new CsvColumn<>("status", com.sitemonitor.model.ScriptedCheck::getStatus),
                new CsvColumn<>("duration_ms", com.sitemonitor.model.ScriptedCheck::getDurationMs),
                new CsvColumn<>("checks_passed", com.sitemonitor.model.ScriptedCheck::getChecksPassed),
                new CsvColumn<>("checks_failed", com.sitemonitor.model.ScriptedCheck::getChecksFailed),
                // Son üç sürümde eklenen sinyaller CSV'ye girmiyordu; dışa aktarım tabloda duran
                // veriyi taşımalı — dışarıda analiz eden kullanıcı faz kırılımını ve hangi script
                // sürümüyle koşulduğunu göremiyordu (PAGE aynı sürümde alan başına kolon almıştı).
                new CsvColumn<>("exit_code", com.sitemonitor.model.ScriptedCheck::getExitCode),
                new CsvColumn<>("script_version", com.sitemonitor.model.ScriptedCheck::getScriptVersion),
                new CsvColumn<>("k6_version", com.sitemonitor.model.ScriptedCheck::getK6Version),
                new CsvColumn<>("via_proxy", com.sitemonitor.model.ScriptedCheck::getViaProxy),
                new CsvColumn<>("req_blocked_ms", com.sitemonitor.model.ScriptedCheck::getReqBlockedMs),
                new CsvColumn<>("req_connecting_ms", com.sitemonitor.model.ScriptedCheck::getReqConnectingMs),
                new CsvColumn<>("req_tls_ms", com.sitemonitor.model.ScriptedCheck::getReqTlsMs),
                new CsvColumn<>("req_waiting_ms", com.sitemonitor.model.ScriptedCheck::getReqWaitingMs),
                new CsvColumn<>("data_sent", com.sitemonitor.model.ScriptedCheck::getDataSent),
                new CsvColumn<>("data_received", com.sitemonitor.model.ScriptedCheck::getDataReceived),
                new CsvColumn<>("failure_reason", com.sitemonitor.model.ScriptedCheck::getFailureReason),
                new CsvColumn<>("error", com.sitemonitor.model.ScriptedCheck::getError)), response);
        return withScriptedRunFields(resp, session);
    }

    /** Satırı tel biçimine çeviren eşleyici (snake_case — Spring'in JSON adlandırmasıyla aynı). */
    private static final com.fasterxml.jackson.databind.ObjectMapper SCRIPTED_ROW_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);

    /** Ham JSON kolonları — satırda yerine ayrıştırılmış alanlar yazılır. */
    private static final List<String> SCRIPTED_RAW_RUN_COLUMNS =
            List.of("steps_json", "steps_truncated", "thresholds_json", "tls_json", "failure_reason", "failure_detail",
                    "context_json");

    /**
     * Kontrol geçmişi satırlarına koşum verisi alanları (2026-10-31, k6 inceleme D1): {@code steps}, {@code thresholds},
     * {@code tls} (sertifika durumu sayfa başına tek okumayla), {@code failure_reason}, {@code failure_detail},
     * {@code run_context}. Eski satır alanları taşımaz. CSV yanıtı (gövde null) ve hata yanıtları dokunulmadan döner.
     */
    @SuppressWarnings("unchecked")
    private ResponseEntity<?> withScriptedRunFields(ResponseEntity<?> resp, HttpSession session) {
        if (resp == null || !(resp.getBody() instanceof Map<?, ?> body) || !(body.get("data") instanceof Map<?, ?> data)
                || !(data.get("items") instanceof List<?> items)) return resp;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object o : items) {
            if (!(o instanceof com.sitemonitor.model.ScriptedCheck c)) continue;
            rows.add(scriptedHistoryRow(c));
        }
        decorateScriptedTls(rows, session);
        ((Map<String, Object>) data).put("items", rows);
        return resp;
    }

    /**
     * Sentetik kontrol geçmişi satırının tel biçimi (ham koşum kolonları yerine ayrıştırılmış alanlar; {@code recheck} yalnız
     * true iken). Geçmiş ucu ve aktivite ayrıntısı (2026-11-05) AYNI eşleyiciyi kullanır. {@code checks_json} maskelemesi ve
     * TLS sertifika durumu çağıranın işidir.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> scriptedHistoryRow(com.sitemonitor.model.ScriptedCheck c) {
        Map<String, Object> row = SCRIPTED_ROW_MAPPER.convertValue(c, LinkedHashMap.class);
        SCRIPTED_RAW_RUN_COLUMNS.forEach(row::remove);
        // Teyit / kurtarma yeniden kontrolü (k6r inceleme #1) — alan YALNIZ true iken taşınır (eski / zamanlanmış satır yok)
        if (!Boolean.TRUE.equals(c.getRecheck())) row.remove("recheck");
        row.putAll(com.sitemonitor.service.scripted.ScriptedRunView.fields(c));
        return row;
    }

    /**
     * {@code tls} girdilerine {@code cert_state} / {@code cert} — envanter + son sertifika kontrolü TEK toplu okumayla;
     * {@code cert} yalnız izleyen o envanter satırının SY ya da UG takımını izleme kapsamında okuyabiliyorsa.
     */
    private void decorateScriptedTls(List<Map<String, Object>> rows, HttpSession session) {
        try {
            com.sitemonitor.service.scripted.ScriptedRunView.decorateTls(rows,
                    new com.sitemonitor.service.scripted.ScriptedRunView.CertLookup() {
                        public List<com.sitemonitor.model.CertificateInventory> inventory(java.util.Collection<String> hosts) {
                            return inventoryRepo.findByDomainIn(hosts);
                        }
                        public List<com.sitemonitor.model.LatestCheck> latest(java.util.Collection<String> domains) {
                            return latestCheckRepo.findByDomainIn(domains);
                        }
                    },
                    inv -> SessionScope.canViewMonitoring(session, inv.getTeamId())
                            || (inv.getUgTeamId() != null && SessionScope.canViewMonitoring(session, inv.getUgTeamId())));
        } catch (Exception e) {
            log.debug("Senaryo TLS sertifika durumu eklenemedi: {}", e.toString());
        }
    }

    /** Adım trendinde en çok bu kadar koşum (yeniden eskiye). */
    private static final int STEP_SERIES_MAX_ROWS = 2000;

    /**
     * Adım trendi (2026-10-31, k6 inceleme D1) — yalnız ZAMANLANMIŞ koşumlar, en çok {@value #STEP_SERIES_MAX_ROWS} satır,
     * en sık ≤ 15 adım: {@code {steps: [{name, points: [{ts, duration_ms, failed}]}], truncated, from, to, days}}.
     * Okuma kapısı {@code response-series} ile aynı.
     */
    @GetMapping("/scripted/{id}/step-series")
    public ResponseEntity<Map<String, Object>> scriptedStepSeries(@PathVariable Long id,
            @RequestParam(defaultValue = "7") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.ScriptedMonitor mon = scriptedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sentetik izleme bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());
        if (deny != null) return deny;
        int d = Math.max(1, Math.min(30, days));
        String[] range = resolveRange(null, null, d);
        List<Object[]> rows = scriptedCheckRepo.stepSeriesRaw(id, range[0], range[1], STEP_SERIES_MAX_ROWS + 1);
        boolean truncated = rows.size() > STEP_SERIES_MAX_ROWS;
        if (truncated) rows = rows.subList(0, STEP_SERIES_MAX_ROWS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steps", com.sitemonitor.service.scripted.ScriptedRunView.stepSeries(rows, null));
        out.put("truncated", truncated);
        out.put("from", range[0]);
        out.put("to", range[1]);
        out.put("days", d);
        return ok(out);
    }

    @PostMapping("/scripted/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerScripted(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "execute");
        return scriptedMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            long nowMs = System.currentTimeMillis();
            long cooldownMs = appSettings.getInt("site.monitor.scripted.manual-cooldown-seconds", 20) * 1000L;
            Long prev = scriptedManualTriggerAt.get(id);
            if (prev != null && nowMs - prev < cooldownMs) {
                return ResponseEntity.status(429).body(Map.<String, Object>of("success", false,
                        "error", "Bu monitör için çok sık manuel çalıştırma; " + (cooldownMs / 1000) + " sn bekleyin."));
            }
            scriptedManualTriggerAt.put(id, nowMs);
            auditService.recordAction("MONITOR_TRIGGER", session, "SCRIPTED_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // Elle değerlendirme (manual=true — 2026-09-29: alarm AÇMAZ, yalnız kapanış uzlaştırması) aynı sonuçla
            // yapılır; ayrı bir kontrol koşulmaz (sentetikte triggerScriptedCheckAsync içinde — ikinci k6 koşumu YOK).

            // Kontrol istek thread'inin DIŞINDA koşar; burada yalnız SINIRLI süre beklenir.
            // Senaryo kontrolü script timeout'u kadar sürebiliyor (tavan 180 sn) ve senkron
            // beklemek ters-vekilin 504'üne yakalanıyordu: kullanıcı hata görüyor, oysa kontrol
            // koşup kaydediliyor. Hızlı script'lerde (çoğunluk) davranış aynı kalsın diye tamamen
            // asenkron da yapılmadı — kısa bekleme sonucu yine anında döndürür.
            var fut = schedulerService.triggerScriptedCheckAsync(m);
            // Anahtar checker ile ORTAK: elle koşumun sıra beklemesi bundan kısa tutulur → "yürütülmedi" buraya yetişir (O-b3).
            int waitSecs = Math.max(1, appSettings.getInt(com.sitemonitor.service.ScriptedCheckerService.MANUAL_WAIT_KEY,
                    com.sitemonitor.service.ScriptedCheckerService.MANUAL_WAIT_DEFAULT_SEC));
            boolean queued = false;
            String skippedReason = null;
            try {
                Map<String, Object> r = fut.get(waitSecs, java.util.concurrent.TimeUnit.SECONDS);
                // Kontrol YÜRÜTÜLEMEDİYSE kayıt yazılmaz; sebebi söylemezsek kullanıcı ekranda ESKİ
                // sonucu görür ve "çalıştır"a bastığını sanır. Hata değil bilgi: hedefte sorun yok.
                if (r != null && Boolean.TRUE.equals(r.get("skipped")))
                    skippedReason = String.valueOf(r.get("error"));
            } catch (java.util.concurrent.TimeoutException te) {
                queued = true;              // koşum sürüyor; iptal ETME — arka planda tamamlansın
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                queued = true;
            } catch (java.util.concurrent.ExecutionException ee) {
                log.warn("Manuel senaryo kontrolü hata verdi (id={}): {}", id, String.valueOf(ee.getCause()));
            }

            Map<String, Object> out = new LinkedHashMap<>(enrichScripted(m,
                    scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getName(), EscalationService.TYPE_SCRIPTED_FAIL).orElse(null)));
            decorateScriptedTls(List.of(out), session);
            if (queued) out.put("queued", true);
            if (skippedReason != null) {
                out.put("skipped", true);
                out.put("skipped_reason", skippedReason);
                // Elle k6 kotası doluysa (D-10) arayüz sebebi kendi dilinde söyler (sunucu metni yalnız Türkçe yedek).
                if (com.sitemonitor.service.ScriptedCheckerService.MANUAL_POOL_BUSY.equals(skippedReason))
                    out.put("skipped_code", "MANUAL_POOL_BUSY");
            }
            return ok(out);
        }).orElse(notFound("Sentetik izleme bulunamadı"));
    }

    /** "Test Çalıştır" kullanıcı başına sınırı (2026-10-31, k6 inceleme A4) — pod belleği, yük sınırı. */
    private final com.sitemonitor.service.scripted.ScriptedTestLimiter scriptedTestLimiter =
            new com.sitemonitor.service.scripted.ScriptedTestLimiter();
    /** Alan adı Kayıt sekmesi canlı sorgusunun yük sınırı (2026-11-15, A4) — pod belleği. */
    final DomainLiveLookupLimiter domainLiveLimiter = new DomainLiveLookupLimiter();

    /**
     * Ad-hoc test — kaydetmeden, formdaki script + env ile tek çalıştırma; sonucu + (maskeli) çıktıyı döndürür.
     *
     * <p>Sıra (2026-10-31, k6 inceleme A4 / A1 / A6 / B1): izin → boyut tavanı → env biçimi → dosya okuma (BLOCK → 400
     * {@code file_reads}) → uzak import SSRF → kayıtlı gizli değerler ({@code keep}) → {@code validateScript} (kayıtla AYNI
     * kurallar; engelleyici bulgu 400, uyarılar yanıtta {@code warnings}) → kullanıcı başına eşzamanlı 1 + dakikada
     * {@value com.sitemonitor.service.scripted.ScriptedTestLimiter#PER_MINUTE} (429 {@code RATE_LIMITED} +
     * {@code Retry-After}) → koşum ELLE KOTADAN (izleme havuzunun son izni zamanlanmış koşumlara kalır).
     *
     * <p>Gövde (camelCase): {@code script}, {@code timeoutSeconds}, {@code useProxy}, {@code env} [{name, value, secret,
     * keep?}], {@code monitorId?}. {@code keep: true} + boş değer + {@code secret: true} satırı, {@code monitorId}'nin GÜNCEL
     * env'indeki aynı adlı kayıtlı gizli değerle koşar — çağıran o izlemeyi DÜZENLEYEBİLMELİ (PUT ile aynı kapı). Yanıt
     * {@code kept_secrets} [adlar] taşır (eski pod taşımaz; arayüz bunu "kayıtlı değerler gönderilemedi" diye söyler).
     */
    @PostMapping("/scripted/test")
    public ResponseEntity<Map<String, Object>> testScripted(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "execute");
        if (!scriptedChecker.isAvailable())
            return badRequest(k6UnavailableMessage());
        String script = body.get("script") != null ? body.get("script").toString() : "";
        if (script.isBlank()) return badRequest("script zorunlu");
        // Boyut tavanı HER metin taramasından önce (kayıtla aynı tavan ve ileti).
        if (script.length() > com.sitemonitor.service.ScriptedSafetyRules.MAX_SCRIPT_CHARS) {
            throw DbQueryApiException.field(null, "script",
                    com.sitemonitor.service.ScriptedSafetyRules.tooLargeMessage(script.length()));
        }
        Integer timeout = body.get("timeoutSeconds") instanceof Number tn ? tn.intValue() : null;
        // Ayrılmış env adı (2026-10-08): koşum onu yok sayacağı için test de reddeder — test sonucu kaydedilmiş monitörün
        // koşumuyla aynı kalsın (biçim/sayı kuralları kayıtta; test hiçbir şey yazmaz). NUL içeren değer de 400 (A7).
        com.sitemonitor.service.ScriptedEnvPolicy.validateForTest(body.get("env"));
        // Dosya okuma (A1): BLOCK'ta 400 + bulgular — "yürütülmedi" (SKIPPED) değil, kullanıcı formda düzeltsin.
        List<String> fileReads = com.sitemonitor.service.ScriptedCheckerService.scanFileReads(script);
        if (!fileReads.isEmpty() && scriptedChecker.fileReadBlocking()) {
            String msg = com.sitemonitor.util.Msg.t(
                    "Betik dosya okuyor ya da yazıyor (" + String.join(", ", fileReads) + "). Güvenlik ayarı gereği böyle bir "
                            + "betik çalıştırılmaz; veriyi ortam değişkeniyle (__ENV) ya da betiğin içinde verin.",
                    "The script reads or writes files (" + String.join(", ", fileReads) + "). By security policy such a "
                            + "script is not run; pass the data as an environment variable (__ENV) or inside the script.");
            Map<String, String> f = new LinkedHashMap<>();
            f.put("script", msg);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("file_reads", fileReads);
            throw new DbQueryApiException(400, "VALIDATION_FAILED", msg, f, extra);
        }
        // Uzak import SSRF (A6): kayıtla aynı kural.
        String importBlock = scriptedChecker.blockedRemoteImport(script);
        if (importBlock != null) throw DbQueryApiException.field(null, "script", remoteImportMessage(importBlock));
        // Kayıtlı gizli değerler (B1).
        ScriptedTestEnv testEnv = resolveTestEnv(body, session);
        // Kayıt doğrulamasının AYNISI (A4): güvenlik kuralları + __ENV denetimi + k6 archive sözdizimi.
        var diag = scriptedChecker.validateScript(script, testEnv.names(), timeout);
        if (diag.blocked()) throw DbQueryApiException.field(null, "script", diag.blocking());
        // Kullanıcı başına sınır (A4) — doğrulamadan SONRA: düzeltilecek bir hata kotayı yemesin.
        var decision = scriptedTestLimiter.tryAcquire(testUserKey(session));
        if (!decision.allowed()) {
            throw DbQueryApiException.tooMany("RATE_LIMITED", decision.concurrent()
                    ? com.sitemonitor.util.Msg.t("Önceki testiniz hâlâ sürüyor — bitmesini bekleyin.",
                            "Your previous test is still running — wait for it to finish.")
                    : com.sitemonitor.util.Msg.t("Çok sık test: dakikada en çok "
                                    + com.sitemonitor.service.scripted.ScriptedTestLimiter.PER_MINUTE + " test. "
                                    + decision.retryAfterSeconds() + " sn sonra yeniden deneyin.",
                            "Too many tests: at most " + com.sitemonitor.service.scripted.ScriptedTestLimiter.PER_MINUTE
                                    + " tests per minute. Try again in " + decision.retryAfterSeconds() + " s."),
                    decision.retryAfterSeconds());
        }
        // MONITOR_TRIGGER değil MONITOR_TEST: tetikleme KAYITLI bir monitörü zorla koşturur (kontrol
        // satırı yazar, alarm açabilir); ad-hoc test hiçbir şey yazmaz ama sunucudan dışarı bağlantı
        // açar. İkisini tek türde tutup yalnız resource_id="test" ile ayırmak, hiçbir filtrenin
        // göstermediği bir konvansiyona bel bağlamaktı. Script GÖVDESİ yazılmaz, ölçüsü + özeti yazılır (A4: adli iz —
        // kim hangi betiği denedi, SHA-256 ile eşleştirilebilir) ve dosya okuma bulguları.
        auditService.recordAction("MONITOR_TEST", session, "SCRIPTED_MONITOR", "test",
                AuditDetail.of("kind", "ad-hoc", "script_len", script.length(),
                        "script_sha256", sha256Hex(script),
                        "file_reads", fileReads.isEmpty() ? null : String.join(", ", fileReads),
                        "monitor_id", testEnv.monitorId(),
                        "kept_secrets", testEnv.kept().isEmpty() ? null : testEnv.kept().size(),
                        "use_proxy", normalizeUseProxy(body.get("useProxy"))), null);
        try (var ticket = decision.ticket()) {
            // Test koşumu da monitörün vekil tercihini kullanır: aksi halde "Test Çalıştır" yeşil,
            // kaydedilmiş koşum kırmızı olur ve fark teşhis edilemez.
            com.sitemonitor.service.ScriptedCheckerService.ScriptedResult r =
                    scriptedChecker.testRun(script, testEnv.env(), timeout, normalizeUseProxy(body.get("useProxy")));
            Map<String, Object> out = scriptedResultMap(r, session);
            List<String> warnings = new ArrayList<>(diag.warnings());
            if (!fileReads.isEmpty()) warnings = withFileReadWarning(script, warnings);
            out.put("warnings", warnings);
            out.put("kept_secrets", testEnv.kept());
            return ok(out);
        }
    }

    /** Test env'i: koşacak değişkenler, ad listesi (doğrulama için), kayıtlı değerle doldurulanlar ve izleme kimliği. */
    private record ScriptedTestEnv(List<com.sitemonitor.service.ScriptedCheckerService.EnvVar> env, List<String> names,
                                   List<String> kept, Long monitorId) {}

    /**
     * Test gövdesindeki env satırları (B1). Değerler düz metindir (henüz şifrelenmedi); {@code secret} işaretliler çıktıda
     * maskelenir. {@code keep: true} + boş değer + gizli satır: {@code monitorId}'nin GÜNCEL env'indeki kayıtlı değer —
     * kapı PUT {@code /scripted/{id}} ile aynı (yoksa 403), izleme yok / görünmüyor 404, ad bulunamadı 400 alan {@code env},
     * çözülemedi 409 {@code SECRET_UNREADABLE}. Kayıtlı değer hiçbir yere yazılmaz.
     */
    private ScriptedTestEnv resolveTestEnv(Map<String, Object> body, HttpSession session) {
        List<com.sitemonitor.service.ScriptedCheckerService.EnvVar> env = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> keepNames = new ArrayList<>();
        if (body.get("env") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> e)) continue;
                Object nm = e.get("name");
                if (nm == null || nm.toString().isBlank()) continue;
                String name = nm.toString().trim();
                String value = e.get("value") == null ? "" : e.get("value").toString();
                boolean secret = Boolean.TRUE.equals(e.get("secret")) || "true".equals(String.valueOf(e.get("secret")));
                boolean keep = Boolean.TRUE.equals(e.get("keep")) || "true".equals(String.valueOf(e.get("keep")));
                names.add(name);
                if (keep && secret && value.isEmpty()) { keepNames.add(name); continue; }
                env.add(new com.sitemonitor.service.ScriptedCheckerService.EnvVar(name, value, secret));
            }
        }
        Long monitorId = body.get("monitorId") instanceof Number n ? n.longValue() : null;
        if (monitorId == null && body.get("monitorId") instanceof String ms && !ms.isBlank()) {
            try { monitorId = Long.parseLong(ms.trim()); } catch (NumberFormatException ignored) { /* aşağıda 400 */ }
        }
        List<String> kept = new ArrayList<>();
        if (!keepNames.isEmpty()) {
            permissionService.require(session, "monitoring.scripted", "edit");
            if (monitorId == null) {
                throw DbQueryApiException.field(null, "env", com.sitemonitor.util.Msg.t(
                        keepNames.get(0) + " için kayıtlı değer yok (izleme belirtilmedi) — değeri yazın.",
                        "No saved value for " + keepNames.get(0) + " (no monitor given) — enter the value."));
            }
            com.sitemonitor.model.ScriptedMonitor m = scriptedMonitorRepo.findById(monitorId).orElse(null);
            if (m == null || !SessionScope.canViewMonitoring(session, m.getTeamId())) {
                throw new DbQueryApiException(404, "NOT_FOUND", com.sitemonitor.util.Msg.t(
                        "Sentetik izleme bulunamadı", "Synthetic monitor not found"));
            }
            if (!canOperateTeam(session, m.getTeamId())) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu izlemenin kayıtlı gizli değerleriyle test edemezsiniz (düzenleme yetkiniz yok)",
                        "You can't test with this monitor's saved secret values (no edit permission)"));
            }
            for (String name : keepNames) {
                var lookup = scriptedChecker.revealSecret(m, name);
                switch (lookup.status()) {
                    case OK -> {
                        env.add(new com.sitemonitor.service.ScriptedCheckerService.EnvVar(name, lookup.value(), true));
                        kept.add(name);
                    }
                    case NOT_FOUND -> throw DbQueryApiException.field(null, "env", com.sitemonitor.util.Msg.t(
                            name + " için kayıtlı değer yok — değeri yazın.",
                            "No saved value for " + name + " — enter the value."));
                    case UNREADABLE -> throw DbQueryApiException.conflict("SECRET_UNREADABLE", "env",
                            com.sitemonitor.util.Msg.t(
                                    name + " kayıtlı değeri çözülemedi (anahtar değişmiş olabilir) — değeri yeniden girin.",
                                    "The saved value of " + name + " can't be decrypted (the key may have changed) — "
                                            + "enter the value again."), null);
                }
            }
        }
        return new ScriptedTestEnv(env, names, kept, monitorId);
    }

    private static String testUserKey(HttpSession session) {
        Object u = session == null ? null : session.getAttribute("username");
        return u == null ? "?" : u.toString();
    }

    private static String sha256Hex(String s) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (Exception e) {
            return null;
        }
    }

    @GetMapping("/scripted/{id}/response-series")
    public ResponseEntity<Map<String, Object>> scriptedResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        com.sitemonitor.model.ScriptedMonitor mon = scriptedMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Sentetik izleme bulunamadı");
        var deny = denyIfNotViewable(session, mon.getTeamId());
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        // Diğer 6 türle aynı huni: ham [ts, durationMs, ok] satırları buildResponseSeries'ten geçer.
        // Ham Object[] dönüşü frontend'te s.ts=undefined yapıp ResponseTimeChart'ı çökertiyordu.
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(
                scriptedCheckRepo.responseSeriesRaw(id, range[0], range[1], SERIES_RAW_CAP), range[0], range[1], false));
        putSeriesMarks(out, session, MonitorHistoryService.SCRIPTED, mon.getId(), mon.getName(),
                Set.of(EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_SCRIPTED_SLOW),
                ownerCtx(mon.getId(), mon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    /**
     * BAĞLANTI TEŞHİSİ — "Java çekebiliyor ama k6 çekemiyor" ayrımını ÖLÇEREK kapatır.
     *
     * <p>Sahadaki tıkanıklık: bir monitör 288 koşumun 288'inde {@code request timeout} verirken
     * aynı pod hedefin sertifikasını sorunsuz alabiliyordu. Farkın nerede oluştuğu — vekil kararı
     * mı, kurumsal CA mı, TLS'in kendisi mi — hiçbir ekrandan görülemiyordu ve teşhis dört sürüm
     * boyunca tahmine kaldı. Bu uç üç değişkeni TEK TEK oynatıp faz kırılımlarını yan yana koyar:
     * <ul>
     *   <li>k6 · vekilsiz · CA'lı  → bugünkü etkin davranış (NO_PROXY eşleşen hedeflerde)</li>
     *   <li>k6 · vekilli  · CA'lı  → vekil zorlandığında değişiyor mu</li>
     *   <li>k6 · vekilsiz · CA'sız → kurumsal CA fark yaratıyor mu (araya giren TLS cihazı testi)</li>
     * </ul>
     * Bacaklar SIRAYLA ve AYRI bir semaforla koşar; izleme havuzunu tüketmez.
     *
     * <p>Hedef: gövdedeki {@code url}, yoksa script'ten çıkarılan ilk adres.
     */
    @PostMapping("/scripted/{id}/diagnose")
    public ResponseEntity<Map<String, Object>> diagnoseScripted(@PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.scripted", "execute");
        com.sitemonitor.model.ScriptedMonitor m = scriptedMonitorRepo.findById(id).orElse(null);
        if (m == null) return notFound("Sentetik izleme bulunamadı");
        if (!canExecuteTeam(session, m.getTeamId())) return forbidden("Bu izleme üzerinde yetkiniz yok");
        if (!scriptedChecker.isAvailable())
            return badRequest(k6UnavailableMessage());

        List<String> candidates = scriptedChecker.targetUrls(m);
        // Gizli env DEĞERLERİ (çözülmüş) adres yoluna / ana makineye de yerleşebilir (`https://x/${__ENV.TOKEN}`):
        // yanıttaki adres, adaylar, hata iletileri ve bacak metinleri bu değerlerle maskelenir (2026-10-16 — maskUrlQuery
        // yalnız sorguyu maskeliyordu; paylaşımla EXECUTE alan kişi de teşhis koşturabilir)
        List<String> secrets = scriptedChecker.secretValues(m);
        java.util.function.UnaryOperator<String> mask = s -> com.sitemonitor.service.SecretMask.maskValues(
                com.sitemonitor.service.SecretMask.maskUrlQuery(s), secrets);
        String url = body != null && body.get("url") != null ? body.get("url").toString().trim() : null;
        // Arayüz ilk yanıttaki MASKELİ adresi kutuya koyar; aynı adres geri gelirse ham adaya dönülür — yoksa ikinci
        // koşum gerçek adres yerine "*******" içeren adresi yoklardı (inceleme 2026-10-16)
        if (url != null && !url.isBlank()) {
            for (String c : candidates) {
                if (c != null && url.equals(mask.apply(c))) { url = c; break; }
            }
        }
        if (url == null || url.isBlank()) url = candidates.isEmpty() ? null : candidates.get(0);
        if (url == null || url.isBlank())
            return badRequest("Hedef adres script'ten çıkarılamadı — teşhis edilecek URL'i elle girin.");
        // Kullanıcı serbest URL verebiliyor ⇒ SSRF yüzeyi: koşum yolundaki AYNI guard'dan geçir.
        try {
            java.net.URI u = java.net.URI.create(url);
            if (u.getHost() == null) return badRequest("Geçersiz URL: " + mask.apply(url));
            ssrfGuard.validate(u.getHost());
        } catch (com.sitemonitor.service.SsrfGuard.BlockedException be) {
            return badRequest("Hedef adres teşhis edilemez: "
                    + com.sitemonitor.service.SecretMask.maskValues(be.getMessage(), secrets));
        } catch (IllegalArgumentException iae) {
            return badRequest("Geçersiz URL: " + mask.apply(url));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", mask.apply(url));
        out.put("candidates", candidates.stream().map(mask).toList());
        out.put("proxy_configured", proxySettings.enabled());
        out.put("no_proxy", proxySettings.noProxyList());
        out.put("k6_version", scriptedChecker.version());
        List<Map<String, Object>> legs = new ArrayList<>();
        legs.add(diagLeg("k6-direct-ca", "k6 · doğrudan · kurumsal CA", url, false, true));
        if (proxySettings.enabled())
            legs.add(diagLeg("k6-proxy-ca", "k6 · vekil · kurumsal CA", url, true, true));
        legs.add(diagLeg("k6-direct-noca", "k6 · doğrudan · CA'sız", url, false, false));
        for (Map<String, Object> leg : legs) {
            for (String k : List.of("error", "output_tail")) {
                if (leg.get(k) instanceof String str) leg.put(k, com.sitemonitor.service.SecretMask.maskValues(str, secrets));
            }
        }
        out.put("legs", legs);
        auditService.recordAction("MONITOR_DIAGNOSE", session, "SCRIPTED_MONITOR",
                String.valueOf(m.getId()), m.getName(), null);
        return ok(out);
    }

    /**
     * Sentetik satırlara {@code can_reveal} (2026-10-19): bu oturum satırın GİZLİ env değerini "Göster" ile görebilir mi —
     * {@code POST /scripted/{id}/env/{name}/reveal} kapısıyla AYNI kural ({@link ScriptedSecretRevealController#canReveal}:
     * global yönetici ya da takımı KENDİ kapsamıyla yöneten kapsamlı yönetici; erişim paylaşımı, AUDIT, 7/24 ve takım
     * üyeleri hayır) + uç izni {@code monitoring.read/view}. Arayüz düğmeyi yalnız bundan çizer. Satırın env'i değişmez
     * (gizli satırlar yine yalnız {@code value_set} taşır).
     */
    private List<Map<String, Object>> withRevealFlag(HttpSession session, List<Map<String, Object>> rows) {
        boolean perm = permissionService.allows((String) session.getAttribute("systemRole"), "monitoring.read", "view");
        for (Map<String, Object> row : rows) {
            Object t = row.get("team_id");
            Long team = t instanceof Number n ? Long.valueOf(n.longValue()) : null;
            row.put("can_reveal", perm && ScriptedSecretRevealController.canReveal(session, team));
        }
        return rows;
    }

    /**
     * Saklanmış k6 çıktısını (checks_json) izlemenin GÜNCEL gizli env değerleriyle maskeler (2026-10-16): koşum anında
     * maskeleme bu sürümle geldi; önceki koşumların satırları okurken maskelenir. Boş metinde çözme yapılmaz.
     */
    private String maskScriptedSecrets(String text, com.sitemonitor.model.ScriptedMonitor m) {
        if (text == null || text.isBlank() || m == null) return text;
        List<String> secrets = scriptedChecker.secretValues(m);
        return secrets.isEmpty() ? text : com.sitemonitor.service.SecretMask.maskValues(text, secrets);
    }

    /** Tek teşhis bacağı → {key, label, status, error, faz kırılımı}. */
    private Map<String, Object> diagLeg(String key, String label, String url, boolean viaProxy, boolean withCa) {
        var r = scriptedChecker.probe(url, viaProxy, withCa);
        Map<String, Object> leg = new LinkedHashMap<>();
        leg.put("key", key);
        leg.put("label", label);
        leg.put("status", r.status());
        leg.put("ok", r.ok());
        leg.put("duration_ms", r.durationMs());
        leg.put("error", r.error());
        leg.put("via_proxy", r.viaProxy());
        leg.put("output_tail", r.outputTail());
        var ph = r.phases();
        leg.put("phases", ph == null ? null : phaseMap(ph.blockedMs(), ph.connectingMs(), ph.tlsMs(),
                ph.sendingMs(), ph.waitingMs(), ph.receivingMs(), ph.dataSent(), ph.dataReceived()));
        return leg;
    }

    // ── Senaryo yardımcıları ──────────────────────────────────────────────────

    private static final String[] SCRIPTED_FIELDS = {
            "name", "description", "script", "timeoutSeconds", "intervalSeconds",
            "confirmAttempts", "recoveryChecks", "active", "groupName", "notifyEmail", "notifyWebhook",
            "slowResponseEnabled", "slowThresholdMs", "nocNotify", "nocGroupIds",
            // k6r D2 (2026-10-31): zamanlama penceresi / cron — değişiklik geçmişi farkı + geri yükleme (dbquery ile aynı adlar)
            "scheduleMode", "cronExpression", "windowsJson", "blackoutJson", "skipHolidays", "skipDatesJson" };

    // ── k6r D2: sentetik izleme zamanlaması (hesap DbQuerySchedule'ün, sentetiğe özgü yalnız metin / kolon yazımı) ──────────

    /**
     * Gövdedeki zamanlamanın tanımı — gövdede zamanlama anahtarı yoksa {@code null} (bugünkü yol: kolonlara dokunulmaz).
     * Plan gerektiren tanım geçersizse 400 (alan hataları zamanlama düzenleyicisinin adlarıyla, kod dbquery'ninkiyle aynı;
     * birden çok alan birlikte). Düz aralık bugünkü gibi denetlenmez.
     */
    private com.sitemonitor.service.dbquery.DbQuerySchedule.Spec scriptedScheduleOrThrow(Map<String, Object> body,
                                                                                          com.sitemonitor.model.ScriptedMonitor current) {
        // Zamanlamalı izlemede aralığın tek başına değişmesi de zamanlama değişikliğidir (denetlenir, CRON'da etkin aralık korunur)
        boolean intervalOfPlanned = current != null && body != null && body.get("intervalSeconds") != null
                && com.sitemonitor.service.ScriptedSchedule.hasPlan(current);
        if (!com.sitemonitor.service.ScriptedSchedule.present(body) && !intervalOfPlanned) return null;
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec = com.sitemonitor.service.ScriptedSchedule.fromBody(body, current);
        // Saklı planın AYNISI (form her kayıtta zamanlamayı da gönderir) yeniden doğrulanmaz — L1 (2026-11-15)
        if (current != null && com.sitemonitor.service.ScriptedSchedule.hasPlan(current)
                && com.sitemonitor.service.ScriptedSchedule.samePlan(spec, com.sitemonitor.service.ScriptedSchedule.specOf(current))) return spec;
        throwScriptedScheduleErrors(com.sitemonitor.service.ScriptedSchedule.validate(spec, Instant.now(), scriptedHolidays()));
        return spec;
    }

    private static void throwScriptedScheduleErrors(List<com.sitemonitor.service.ScriptedSchedule.FieldError> problems) {
        if (problems == null || problems.isEmpty()) return;
        Map<String, String> fields = new LinkedHashMap<>();
        String code = null;
        for (com.sitemonitor.service.ScriptedSchedule.FieldError fe : problems) {
            fields.putIfAbsent(fe.field() == null ? "schedule" : fe.field(), fe.message());
            if (code == null && com.sitemonitor.service.ScriptedSchedule.CODED.contains(fe.code())) code = fe.code();
        }
        String message = fields.values().iterator().next();
        throw new DbQueryApiException(400, code == null ? "VALIDATION_FAILED" : code, message, fields, null);
    }

    /** Geri yüklenen zamanlamanın doğrulaması + kolon / etkin aralık yazımı (kayıttan ÖNCE); geçersizse 400. */
    private void restoreScriptedSchedule(com.sitemonitor.model.ScriptedMonitor m) {
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec = com.sitemonitor.service.ScriptedSchedule.specOf(m);
        throwScriptedScheduleErrors(com.sitemonitor.service.ScriptedSchedule.validate(spec, Instant.now(), scriptedHolidays()));
        com.sitemonitor.service.ScriptedSchedule.apply(spec, m, Instant.now(), scriptedHolidays());
    }

    /** Zamanlama alanlarının kopyası (plan sıfırlama kararı için). */
    private static com.sitemonitor.model.ScriptedMonitor scheduleCopy(com.sitemonitor.model.ScriptedMonitor m) {
        com.sitemonitor.model.ScriptedMonitor c = new com.sitemonitor.model.ScriptedMonitor();
        c.setScheduleMode(m.getScheduleMode());
        c.setIntervalSeconds(m.getIntervalSeconds());
        c.setCronExpression(m.getCronExpression());
        c.setWindowsJson(m.getWindowsJson());
        c.setBlackoutJson(m.getBlackoutJson());
        c.setSkipHolidays(m.getSkipHolidays());
        c.setSkipDatesJson(m.getSkipDatesJson());
        return c;
    }

    /**
     * Zamanlama değiştiyse ve izleme önce YA DA sonra zamanlamalıysa plan sıfırlanır ({@code next_run_at} + {@code scripted:<id>}
     * küme vadesi). Düz aralıkta yalnız aralık değişmesi bugünkü gibi (vade kısaltılan aralığı kendisi yakalar).
     */
    /** @return plan sıfırlandı mı (yanıttaki {@code next_run_at} o zaman null olmalı). */
    private boolean scriptedReplanIfChanged(com.sitemonitor.model.ScriptedMonitor before, com.sitemonitor.model.ScriptedMonitor after) {
        if (before == null || after == null || after.getId() == null) return false;
        if (com.sitemonitor.service.ScriptedSchedule.sameSchedule(before, after)) return false;
        if (!com.sitemonitor.service.ScriptedSchedule.hasPlan(before) && !com.sitemonitor.service.ScriptedSchedule.hasPlan(after)) return false;
        scriptedReplan(after.getId());
        return true;
    }

    private void scriptedReplan(long monitorId) {
        try {
            if (schedulerService != null) schedulerService.scriptedScheduleChanged(monitorId);
        } catch (RuntimeException e) {
            log.warn("Sentetik izleme #{}: zamanlama değişikliği plana işlenemedi — bir sonraki vade hesabında yenilenir: {}",
                    monitorId, e.getClass().getSimpleName());
        }
    }

    /** Tatil takvimi (60 sn özet); servis yoksa boş — "tatil yok" sayılır. */
    private java.util.Set<java.time.LocalDate> scriptedHolidays() {
        try {
            return holidayCalendar == null ? java.util.Set.of() : holidayCalendar.days();
        } catch (RuntimeException e) {
            return java.util.Set.of();
        }
    }

    /**
     * Zamanlama önizlemesi (k6r D2): sonraki 10 koşum (UTC ISO) + etkin aralık — dbquery önizlemesiyle AYNI gövde / yanıt; en kısa
     * aralık 60 sn. Hesap saf (veritabanına gitmez; tatil takvimi 60 sn önbellekten).
     */
    @PostMapping("/scripted/schedule-preview")
    public ResponseEntity<Map<String, Object>> scriptedSchedulePreview(@RequestBody(required = false) Map<String, Object> body,
                                                                       HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        return ok(com.sitemonitor.service.ScriptedSchedule.preview(body, Instant.now(), scriptedHolidays()));
    }
    // ── /k6r D2 ──────────────────────────────────────────────────────────────────────────────────────────────────

    // ── Sayfa Hızı zamanlaması (2026-11-15, Sayfa Hızı 2. sürüm madde 14) — hesap ve gövde çevirisi sentetiğinkiyle ortak
    // (ScriptedSchedule.Kind.PAGESPEED: alt sınır 5 dk, varsayılan 30 dk, "ölçüm" metinleri) ─────────────────────────

    /**
     * Gövdedeki zamanlamanın tanımı — gövdede zamanlama anahtarı yoksa (ve zamanlamalı izlemede aralık tek başına değişmiyorsa)
     * {@code null}: kolonlara dokunulmaz (bugünkü yol). Plan gerektiren tanım geçersizse 400 (alan hataları zamanlama
     * düzenleyicisinin adlarıyla). Düz aralık bugünkü gibi denetlenmez (aralık tabanı {@code PageSpeedRules.clampInterval}).
     */
    private com.sitemonitor.service.dbquery.DbQuerySchedule.Spec pageSpeedScheduleOrThrow(Map<String, Object> body,
                                                                                           com.sitemonitor.model.PageSpeedMonitor current) {
        boolean intervalOfPlanned = current != null && body != null && body.get("intervalSeconds") != null
                && com.sitemonitor.service.ScriptedSchedule.hasPlan(current);
        if (!com.sitemonitor.service.ScriptedSchedule.present(body) && !intervalOfPlanned) return null;
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec = com.sitemonitor.service.ScriptedSchedule.fromBody(body, current, com.sitemonitor.service.ScriptedSchedule.Kind.PAGESPEED);
        // Saklı planın AYNISI (form her kayıtta zamanlamayı da gönderir) yeniden doğrulanmaz — L1 (2026-11-15)
        if (current != null && com.sitemonitor.service.ScriptedSchedule.hasPlan(current)
                && com.sitemonitor.service.ScriptedSchedule.samePlan(spec, com.sitemonitor.service.ScriptedSchedule.specOf(current))) return spec;
        throwScriptedScheduleErrors(com.sitemonitor.service.ScriptedSchedule.validate(spec, Instant.now(), scriptedHolidays(), com.sitemonitor.service.ScriptedSchedule.Kind.PAGESPEED));
        return spec;
    }

    /**
     * Tanımı Sayfa Hızı izlemesine yazar. Plan gerektirmeyen tanım (düz aralık, filtre yok) → zamanlama kolonları NULL (bugünkü
     * satır) ve aralık {@code applyPageSpeedFields}'in yazdığı (tabana kırpılmış) değer kalır; plan gerektiren tanımda kolonlar +
     * ETKİN aralık (CRON'da sonraki tetiklerin ortancası).
     */
    private void applyPageSpeedSchedule(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, com.sitemonitor.model.PageSpeedMonitor m) {
        applyPageSpeedSchedule(spec, m, null);
    }

    /** {@code stored}: güncellemede saklı tanım — aynı CRON planında saklı etkin aralık korunur (inceleme 2026-11-17). */
    private void applyPageSpeedSchedule(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, com.sitemonitor.model.PageSpeedMonitor m,
                                        com.sitemonitor.model.PageSpeedMonitor stored) {
        if (spec == null || m == null) return;
        if (!com.sitemonitor.service.dbquery.DbQuerySchedule.hasPlan(spec)) {
            m.setScheduleMode(null);
            m.setCronExpression(null);
            m.setWindowsJson(null);
            m.setBlackoutJson(null);
            m.setSkipHolidays(null);
            m.setSkipDatesJson(null);
            return;
        }
        com.sitemonitor.service.ScriptedSchedule.apply(spec, m, Instant.now(), scriptedHolidays(), stored);
        // Etkin aralık türün tabanının altına inemez (CRON doğrulaması zaten en az 5 dk ister — savunma)
        if (m.getIntervalSeconds() != null)
            m.setIntervalSeconds(com.sitemonitor.service.page.PageSpeedRules.clampInterval(m.getIntervalSeconds()));
    }

    /** Geri yüklenen zamanlamanın doğrulaması + kolon / etkin aralık yazımı (kayıttan ÖNCE); geçersizse 400. */
    private void restorePageSpeedSchedule(com.sitemonitor.model.PageSpeedMonitor m) {
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec = com.sitemonitor.service.ScriptedSchedule.specOf(m);
        throwScriptedScheduleErrors(com.sitemonitor.service.ScriptedSchedule.validate(spec, Instant.now(), scriptedHolidays(), com.sitemonitor.service.ScriptedSchedule.Kind.PAGESPEED));
        applyPageSpeedSchedule(spec, m);
    }

    private static com.sitemonitor.model.PageSpeedMonitor pageSpeedScheduleCopy(com.sitemonitor.model.PageSpeedMonitor m) {
        com.sitemonitor.model.PageSpeedMonitor c = new com.sitemonitor.model.PageSpeedMonitor();
        c.setScheduleMode(m.getScheduleMode());
        c.setIntervalSeconds(m.getIntervalSeconds());
        c.setCronExpression(m.getCronExpression());
        c.setWindowsJson(m.getWindowsJson());
        c.setBlackoutJson(m.getBlackoutJson());
        c.setSkipHolidays(m.getSkipHolidays());
        c.setSkipDatesJson(m.getSkipDatesJson());
        return c;
    }

    /** @return plan sıfırlandı mı — zamanlama değiştiyse ve izleme önce YA DA sonra zamanlamalıysa. */
    private boolean pageSpeedReplanIfChanged(com.sitemonitor.model.PageSpeedMonitor before, com.sitemonitor.model.PageSpeedMonitor after) {
        if (before == null || after == null || after.getId() == null) return false;
        if (com.sitemonitor.service.ScriptedSchedule.sameSchedule(before, after)) return false;
        if (!com.sitemonitor.service.ScriptedSchedule.hasPlan(before) && !com.sitemonitor.service.ScriptedSchedule.hasPlan(after)) return false;
        pageSpeedReplan(after.getId());
        return true;
    }

    private void pageSpeedReplan(long monitorId) {
        try {
            if (schedulerService != null) schedulerService.pageSpeedScheduleChanged(monitorId);
        } catch (RuntimeException e) {
            log.warn("Sayfa Hızı izlemesi #{}: zamanlama değişikliği plana işlenemedi — bir sonraki vade hesabında yenilenir: {}",
                    monitorId, e.getClass().getSimpleName());
        }
    }

    /**
     * Sayfa Hızı zamanlama önizlemesi: sonraki 10 ölçüm (UTC ISO) + etkin aralık — sentetik / dbquery önizlemesiyle AYNI gövde
     * ve yanıt; en kısa aralık 5 dk. Saf hesap (tatil takvimi 60 sn önbellekten).
     */
    @PostMapping("/pagespeed/schedule-preview")
    public ResponseEntity<Map<String, Object>> pageSpeedSchedulePreview(@RequestBody(required = false) Map<String, Object> body,
                                                                        HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        return ok(com.sitemonitor.service.ScriptedSchedule.preview(body, Instant.now(), scriptedHolidays(), com.sitemonitor.service.ScriptedSchedule.Kind.PAGESPEED));
    }
    // ── /Sayfa Hızı zamanlaması ──────────────────────────────────────────────────────────────────────────────────

    /** Script gövde desen taraması → BLOCK politikasında hit varsa hata mesajı, aksi halde null (WARN sadece bilgi). */
    private String scanScriptOrError(Object script) {
        if (script == null) return null;
        // Uzak import SSRF (2026-10-31, k6 inceleme A6): k6 modül indirmesi --blacklist-ip'e tabi değil — engelli bir hosta
        // giden import kaydedilmez (koşumda da ERROR + SSRF_BLOCKED).
        String importBlock = scriptedChecker == null ? null : scriptedChecker.blockedRemoteImport(script.toString());
        if (importBlock != null) throw DbQueryApiException.field(null, "script", remoteImportMessage(importBlock));
        // Dosya okuma (2026-10-01, onaylı öneri 1): yalnız ayar BLOCK iken kayıt reddedilir; REPORT'ta (varsayılan)
        // kayıt sürer ve yanıta uyarı eklenir (withFileReadWarning).
        if (scriptedChecker != null && scriptedChecker.fileReadBlocking()) {
            List<String> fr = com.sitemonitor.service.ScriptedCheckerService.scanFileReads(script.toString());
            if (!fr.isEmpty()) return com.sitemonitor.util.Msg.t(
                    "Betik dosya okuyor (" + String.join(", ", fr) + "). Güvenlik ayarı gereği dosya okuyan betik "
                            + "kaydedilemez; veriyi ortam değişkeniyle (__ENV) ya da betiğin içinde verin.",
                    "The script reads files (" + String.join(", ", fr) + "). By security policy a script that reads "
                            + "files can't be saved; pass the data as an environment variable (__ENV) or inside the script.");
        }
        List<String> hits = com.sitemonitor.service.ScriptedCheckerService.scanHardcodedSecrets(script.toString());
        if (hits.isEmpty()) return null;
        String policy = appSettings.getString("site.monitor.scripted.hardcoded-secret-policy", "WARN");
        if ("BLOCK".equalsIgnoreCase(policy))
            return "Script gövdesinde sabit-kodlu gizli değer tespit edildi (" + String.join(", ", hits)
                    + "). Bunları ortam değişkeni (secret) olarak tanımlayın ve script'te __ENV üzerinden kullanın.";
        return null;   // WARN: kaydı engelleme (frontend uyarısı gösterir)
    }

    /** Uzak import engeli iletisi (kayıt + test aynı metin). */
    private static String remoteImportMessage(String block) {
        return com.sitemonitor.util.Msg.t(
                "Betik engelli bir adresten modül içe aktarıyor: " + block + ". Uzak modüller yalnız herkese açık adreslerden "
                        + "(ör. jslib.k6.io) alınabilir; iç ağ, döngü ve bulut meta veri adresleri güvenlik gereği kapalıdır.",
                "The script imports a module from a blocked address: " + block + ". Remote modules may only come from public "
                        + "addresses (e.g. jslib.k6.io); internal, loopback and cloud metadata addresses are closed for security.");
    }

    /**
     * REPORT modunda dosya okuma uyarısı — kayıt engellenmez, yanıttaki {@code warnings}'e eklenir
     * (2026-10-01, onaylı öneri 1). BLOCK modunda bu noktaya gelinmez: {@link #scanScriptOrError} kaydı reddeder.
     */
    private List<String> withFileReadWarning(Object script, List<String> warnings) {
        if (script == null) return warnings;
        List<String> fr = com.sitemonitor.service.ScriptedCheckerService.scanFileReads(script.toString());
        if (fr.isEmpty()) return warnings;
        List<String> out = new ArrayList<>(warnings);
        out.add(com.sitemonitor.util.Msg.t(
                "Betik dosya okuyor (" + String.join(", ", fr) + "). Bu, sunucudaki dosyalara erişim demektir ve güvenlik "
                        + "nedeniyle ileride engellenebilir; veriyi ortam değişkeniyle (__ENV) ya da betiğin içinde verin.",
                "The script reads files (" + String.join(", ", fr) + "). That gives it access to files on the server and "
                        + "may be blocked for security later; pass the data as an environment variable (__ENV) or inside the script."));
        return out;
    }

    /**
     * Kaydetme öncesi script doğrulaması: `k6 archive` ile derleme + __ENV referans denetimi.
     * Kesin sözdizimi hatasında (satır/sütun çıkarılabiliyorsa) kaydı ENGELLER; belirsiz durumda
     * (timeout, uzak import indirilemedi) kaydeder ve uyarı döndürür.
     */
    private com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics validateScripted(Object script, Object envRaw) {
        return validateScripted(script, envRaw, null);
    }

    /**
     * @param timeoutRaw kaydedilmek üzere olan süreç bütçesi (gövdeden). Ters bütçe uyarısı
     *                   ("istek timeout'u ≥ süreç bütçesi") ancak bu bilinirse üretilebilir —
     *                   sahada 289 koşumluk sessiz başarısızlığın sebebi tam olarak buydu.
     */
    private com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics validateScripted(
            Object script, Object envRaw, Object timeoutRaw) {
        List<String> envNames = new ArrayList<>();
        if (envRaw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> e && e.get("name") != null) envNames.add(e.get("name").toString());
            }
        }
        return scriptedChecker.validateScript(script == null ? null : script.toString(), envNames,
                asPositiveInt(timeoutRaw));
    }

    /** Gövdeden gelen sayı ("60", 60, 60.0) → pozitif int; ayrıştırılamazsa null (denetim atlanır). */
    private static Integer asPositiveInt(Object raw) {
        if (raw == null) return null;
        try {
            int v = (raw instanceof Number n) ? n.intValue() : Integer.parseInt(raw.toString().trim());
            return v > 0 ? v : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void applyScriptedFields(com.sitemonitor.model.ScriptedMonitor m, Map<String, Object> body, String existingEnvJson) {
        if (body.containsKey("description")) m.setDescription(blank(body.get("description")) ? null : body.get("description").toString());
        if (body.get("script") != null) m.setScript(body.get("script").toString());
        if (body.get("timeoutSeconds") instanceof Number n)
            m.setTimeoutSeconds(Math.max(5, Math.min(180, n.intValue())));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        if (body.get("notifyEmail") instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")  instanceof Boolean b) m.setNotifyWebhook(b);
        // Vekil tercihi: yalnız bilinen üç değer kabul edilir; tanınmayan girdi AUTO'ya düşer
        // (koşum tarafı da null'ı AUTO sayıyor — iki uçta aynı varsayılan).
        // Yavas kosum alarmi (SCRIPTED_SLOW) — opt-in. Esik makul araliga kirpilir: 500 ms altinda
        // her kosum yavas sayilirdi (k6 sureci baslamasi tek basina ~100-300 ms), tavan ise mutlak
        // timeout tavani (180 sn): esik timeout'un ustundeyse alarm HIC acilamaz, sessiz olu ayar olurdu.
        if (body.get("slowResponseEnabled") instanceof Boolean sb) m.setSlowResponseEnabled(sb);
        if (body.get("slowThresholdMs") instanceof Number sn)
            m.setSlowThresholdMs(Math.max(500, Math.min(180_000, sn.intValue())));
        if (body.containsKey("useProxy")) m.setUseProxy(normalizeUseProxy(body.get("useProxy")));
        if (body.containsKey("env")) m.setEnvJson(buildEnvJson(existingEnvJson, body.get("env")));
    }

    // ── k6 script sürümleme ──────────────────────────────────────────────────

    private static final String FIRST_VERSION = com.sitemonitor.service.VersionLabels.FIRST_VERSION;

    /**
     * {@code 1.0.2} → bump türüne göre bir sonraki sürüm.
     *
     * <p>Gerçek uygulama {@link com.sitemonitor.service.VersionLabels}'a taşındı (2026-08-20):
     * şablon kütüphanesi AYNI sürümleme sözleşmesini kullanıyor ve ikinci bir kopya iki
     * davranışın zamanla ayrışmasını garanti ederdi. Bu metot delege olarak KALIYOR — sözleşmeyi
     * pinleyen {@code ScriptedVersioningTest} tek satır değişmeden geçerliliğini sürdürsün.
     */
    static String nextVersion(String current, String bumpType) {
        return com.sitemonitor.service.VersionLabels.nextVersion(current, bumpType);
    }

    /**
     * Sürüm satırı yazar ve monitörün güncel sürüm etiketini döndürür.
     *
     * <p>{@code CertificateNoteRevision} deseni: yazım try/catch ile YUTULUR — sürüm geçmişi
     * kaydedilemedi diye kullanıcının kaydı düşmez (geçmiş yardımcı bir kayıttır, ana işlem değil).
     */
    private String writeScriptVersion(com.sitemonitor.model.ScriptedMonitor m, String eventType,
                                      String bumpType, String note, HttpSession session) {
        try {
            var last = scriptedVersionRepo.findTopByMonitorIdOrderBySequenceNoDesc(m.getId());
            String version = last.map(v -> nextVersion(v.getVersion(), bumpType)).orElse(FIRST_VERSION);
            var row = new com.sitemonitor.model.ScriptedScriptVersion();
            row.setMonitorId(m.getId());
            row.setSequenceNo(last.map(v -> v.getSequenceNo() + 1).orElse(0));
            row.setVersion(version);
            row.setEventType(eventType);
            row.setScript(m.getScript());
            row.setEnvJson(m.getEnvJson());       // secret DEĞERLER şifreli hâliyle taşınır
            row.setNote(blank(note) ? null : note.toString().trim());
            row.setCreatedAt(ISO.format(Instant.now()));
            row.setCreatedBy(actor(session));
            row.setCreatedByName(actor(session));
            scriptedVersionRepo.save(row);
            return version;
        } catch (Exception e) {
            log.warn("Script sürümü yazılamadı (monitor={}): {}", m.getId(), e.toString());
            return m.getScriptVersion();
        }
    }

    /** Script veya env değişti mi — sürüm YALNIZ içerik değişince yazılır (ayar düzenlemesi sürüm üretmez). */
    private static boolean contentChanged(String oldScript, String oldEnv, com.sitemonitor.model.ScriptedMonitor now) {
        return !java.util.Objects.equals(oldScript, now.getScript())
                || !java.util.Objects.equals(oldEnv, now.getEnvJson());
    }

    /** {@code AUTO|ON|OFF} dışındaki her girdi (null dâhil) AUTO'ya düşer. */
    private static String normalizeUseProxy(Object raw) {
        String v = raw == null ? "" : raw.toString().trim().toUpperCase(java.util.Locale.ROOT);
        return ("ON".equals(v) || "OFF".equals(v)) ? v : "AUTO";
    }

    /**
     * Gelen env dizisini kalıcı JSON'a çevirir: secret değerler şifrelenir; secret değeri boş
     * gelirse eski şifreli değer KORUNUR (yazma-yalnız sözleşmesi — form sır alanlarını boş getirir).
     *
     * <p>BOZUK KAYIT SESSİZCE SIR SİLMEZ. Ayrıştırma hatası eskiden yutuluyordu
     * ({@code catch (Exception ignored)}); {@code existingSecrets} boş kalınca "değer değişmedi"
     * dalı {@code getOrDefault(name, "")} ile boş dize yazıyordu. Sonuç: kullanıcı monitörün
     * yalnızca ADINI değiştirip kaydettiğinde tüm secret env değişkenleri kalıcı olarak "" oluyor,
     * hiçbir hata ve hiçbir log satırı çıkmıyor, k6 koşumu bir sonraki turda kimlik doğrulama
     * hatasıyla düşüyor ve sebebi görünmüyordu. Artık: hata loglanır ve KORUNMASI GEREKEN bir
     * değer varsa istek 409 ile reddedilir — kullanıcı sırrı yeniden girerek satırı onarabilir.
     * Gelen istek tüm sırların değerini taşıyorsa korunacak bir şey yoktur ve kayıt normal işler.
     */
    private String buildEnvJson(String existingJson, Object incoming) {
        Map<String, String> existingSecrets = new LinkedHashMap<>();
        boolean existingUnreadable = false;
        try {
            if (existingJson != null && !existingJson.isBlank()) {
                com.fasterxml.jackson.databind.JsonNode arr = SCRIPTED_MAPPER.readTree(existingJson);
                if (arr.isArray()) for (var n : arr)
                    if (n.path("secret").asBoolean(false)) existingSecrets.put(n.path("name").asText(""), n.path("value").asText(""));
            }
        } catch (Exception ex) {
            existingUnreadable = true;
            log.warn("scripted env_json ayrıştırılamadı — kayıtlı sırlar korunamıyor: {}", ex.toString());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        if (incoming instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> e)) continue;
                Object nm = e.get("name");
                if (nm == null || nm.toString().isBlank()) continue;
                String name = nm.toString().trim();
                boolean secret = Boolean.TRUE.equals(e.get("secret")) || "true".equals(String.valueOf(e.get("secret")));
                Object val = e.get("value");
                String stored;
                if (secret) {
                    if (val != null && !val.toString().isBlank()) stored = secretCipher.encrypt(val.toString());
                    else if (existingUnreadable)
                        throw new IllegalStateException("Kayıtlı ortam değişkenleri okunamadı (bozuk kayıt): '"
                                + name + "' sırrı korunamaz. Değeri yeniden girip kaydedin.");
                    else stored = existingSecrets.getOrDefault(name, "");   // değer değişmedi → eski enc'i koru
                } else {
                    stored = val == null ? "" : val.toString();
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", name); row.put("value", stored == null ? "" : stored); row.put("secret", secret);
                out.add(row);
            }
        }
        try { return SCRIPTED_MAPPER.writeValueAsString(out); } catch (Exception e) { return "[]"; }
    }

    /**
     * Saklı env JSON'u → ad → saklı değer (sırlarda şifreli metin). Env doğrulamasının "zaten kayıtlı ad" muafiyeti için
     * (2026-10-08); okunamayan kayıt boş harita döner (muafiyet yok — {@link #buildEnvJson} bozuk kaydı ayrıca ele alır).
     */
    private static Map<String, String> storedEnvValues(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        try {
            com.fasterxml.jackson.databind.JsonNode arr = SCRIPTED_MAPPER.readTree(json);
            if (arr.isArray()) for (var n : arr) {
                String name = n.path("name").asText("");
                if (!name.isBlank()) out.put(name, n.path("value").asText(""));
            }
        } catch (Exception ex) {
            log.debug("scripted env_json okunamadı (doğrulama muafiyeti yok): {}", ex.toString());
        }
        return out;
    }

    /** Test env (ham, şifresiz) → checker.test'in beklediği envJson (secret değerleri düz saklanır, decrypt=false). */
    private String testEnvJson(Object incoming) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (incoming instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> e)) continue;
                Object nm = e.get("name");
                if (nm == null || nm.toString().isBlank()) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", nm.toString().trim());
                row.put("value", e.get("value") == null ? "" : e.get("value").toString());
                row.put("secret", false);   // test yolunda çözme yapılmaz
                out.add(row);
            }
        }
        try { return SCRIPTED_MAPPER.writeValueAsString(out); } catch (Exception e) { return "[]"; }
    }

    private Map<String, Object> scriptedResultMap(com.sitemonitor.service.ScriptedCheckerService.ScriptedResult r) {
        return scriptedResultMap(r, null);
    }

    /**
     * Koşum sonucu → tel biçimi. 2026-10-31 (k6 inceleme D1): koşum verisi alanları ({@code steps}, {@code thresholds},
     * {@code tls}, {@code failure_reason}, {@code failure_detail}, {@code run_context}) ve elle kota doluysa
     * {@code skipped_code}. Oturum verilirse TLS hostlarına sertifika durumu eklenir.
     */
    private Map<String, Object> scriptedResultMap(com.sitemonitor.service.ScriptedCheckerService.ScriptedResult r,
                                                  HttpSession session) {
        Map<String, Object> out = scriptedResultCore(r);
        out.putAll(com.sitemonitor.service.scripted.ScriptedRunView.fields(r.details()));
        if (com.sitemonitor.service.ScriptedCheckerService.MANUAL_POOL_BUSY.equals(r.error()))
            out.put("skipped_code", "MANUAL_POOL_BUSY");
        if (session != null) decorateScriptedTls(List.of(out), session);
        return out;
    }

    private Map<String, Object> scriptedResultCore(com.sitemonitor.service.ScriptedCheckerService.ScriptedResult r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", r.status());
        out.put("ok", r.ok());
        out.put("duration_ms", r.durationMs());
        out.put("exit_code", r.exitCode());
        out.put("checks_passed", r.checksPassed());
        out.put("checks_failed", r.checksFailed());
        out.put("iteration_ms", r.iterationMs());
        out.put("http_req_avg_ms", r.httpReqAvgMs());
        out.put("http_req_p95_ms", r.httpReqP95Ms());
        out.put("checks_json", r.checksJson());
        out.put("output_tail", r.outputTail());
        out.put("error", r.error());
        out.put("via_proxy", r.viaProxy());
        var ph = r.phases();
        out.put("phases", ph == null ? null : phaseMap(ph.blockedMs(), ph.connectingMs(), ph.tlsMs(),
                ph.sendingMs(), ph.waitingMs(), ph.receivingMs(), ph.dataSent(), ph.dataReceived()));
        return out;
    }

    /**
     * İsteğin faz kırılımı — "nerede takıldı?" panelinin tek veri kaynağı.
     *
     * <p>Anahtarlar HER ZAMAN konur (null olsa bile): frontend "faz ölçülmedi" ile "alan gelmedi"yi
     * ayırabilsin. Hepsi null ise koşum hiç istek yapamamıştır. {@code null} dönmez —
     * çağıran "faz bilgisi yok" demek istiyorsa map'in tamamını null geçirir.
     */
    private static Map<String, Object> phaseMap(Long blocked, Long connecting, Long tls, Long sending,
                                                Long waiting, Long receiving, Long sent, Long received) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("blocked_ms", blocked);
        p.put("connecting_ms", connecting);
        p.put("tls_ms", tls);
        p.put("sending_ms", sending);
        p.put("waiting_ms", waiting);
        p.put("receiving_ms", receiving);
        p.put("data_sent", sent);
        p.put("data_received", received);
        return p;
    }

    /** env'i ekrana güvenli çevirir: secret → {name,secret:true,value_set}; non-secret → {name,secret:false,value}. */
    private List<Map<String, Object>> envForClient(String envJson) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (envJson == null || envJson.isBlank()) return out;
        try {
            com.fasterxml.jackson.databind.JsonNode arr = SCRIPTED_MAPPER.readTree(envJson);
            if (arr.isArray()) for (var n : arr) {
                Map<String, Object> row = new LinkedHashMap<>();
                String name = n.path("name").asText("");
                boolean secret = n.path("secret").asBoolean(false);
                row.put("name", name);
                row.put("secret", secret);
                if (secret) row.put("value_set", !n.path("value").asText("").isBlank());
                else row.put("value", n.path("value").asText(""));
                out.add(row);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private Map<String, Object> enrichScripted(com.sitemonitor.model.ScriptedMonitor m, com.sitemonitor.model.ScriptedCheck latest,
                                               Map<Long, String> teams, AlertEvent openAlarm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",   m.getId());
        item.put("name", m.getName());
        item.put("description", m.getDescription());
        item.put("script", m.getScript());
        item.put("env", envForClient(m.getEnvJson()));
        item.put("timeout_seconds", m.getTimeoutSeconds());
        item.put("group_name", m.getGroupName());
        item.put("team_id", m.getTeamId());
        item.put("notification_group_id", m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name", m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active", m.getActive());
        item.put("interval_seconds", m.getIntervalSeconds());
        item.put("confirm_attempts", m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks", m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        // k6r D2: zamanlama penceresi / cron (dbquery ile aynı adlar) + plan ve etkin aralık
        for (Map.Entry<String, Object> e : com.sitemonitor.service.ScriptedSchedule.api(m).entrySet())
            if (!"interval_seconds".equals(e.getKey())) item.put(e.getKey(), e.getValue());
        item.put("tags", m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email", m.getNotifyEmail());
        item.put("notify_webhook", m.getNotifyWebhook());
        item.put("use_proxy", m.getUseProxy() == null ? "AUTO" : m.getUseProxy());
        item.put("slow_response_enabled", Boolean.TRUE.equals(m.getSlowResponseEnabled()));
        item.put("slow_threshold_ms", m.getSlowThresholdMs());
        item.put("script_version", m.getScriptVersion());
        // Anomali guard'ı kapattıysa SEBEP arayüzde kalıcı uyarı olarak durur; kullanıcının kendi
        // kapattığı izlemeden ayrılır (ikisinde de active=false).
        item.put("disabled_reason", m.getDisabledReason());
        item.put("disabled_at", m.getDisabledAt());
        item.put("active_alarm", openAlarm != null);
        item.put("alarm_level", openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            item.put("status", latest.getStatus());      // PASS | FAIL | ERROR | TIMEOUT
            item.put("ok", latest.getOk());
            item.put("duration_ms", latest.getDurationMs());
            item.put("exit_code", latest.getExitCode());
            item.put("checks_passed", latest.getChecksPassed());
            item.put("checks_failed", latest.getChecksFailed());
            item.put("http_req_avg_ms", latest.getHttpReqAvgMs());
            item.put("checks_json", maskScriptedSecrets(latest.getChecksJson(), m));
            item.put("output_tail", latest.getOutputTail());
            item.put("error", latest.getError());
            item.put("via_proxy", latest.getViaProxy());
            item.put("phases", phaseMap(latest.getReqBlockedMs(), latest.getReqConnectingMs(),
                    latest.getReqTlsMs(), latest.getReqSendingMs(), latest.getReqWaitingMs(),
                    latest.getReqReceivingMs(), latest.getDataSent(), latest.getDataReceived()));
            // Koşumun sürümü ile monitörün GÜNCEL sürümü ayrı alanlar: "bu arıza son değişiklikle
            // mi başladı?" sorusu ancak ikisi yan yana görülünce cevaplanır.
            item.put("run_script_version", latest.getScriptVersion());
            // Koşumu yapan k6 sürümü (2026-10-29, k6 0.49 -> 2.3 geçişi) — geçiş öncesi / sonrası ayırt edilsin.
            item.put("run_k6_version", latest.getK6Version());
            item.put("checked_at", latest.getCheckedAt());
            // Son koşumun verisi (2026-10-31, k6 inceleme D1): p95 (kart), adımlar, eşikler, TLS, neden, bağlam — eski
            // satırda alanlar YOK (uydurulmaz). TLS sertifika durumu çağıran tarafından toplu eklenir.
            item.put("last_http_req_p95_ms", latest.getHttpReqP95Ms());
            item.putAll(com.sitemonitor.service.scripted.ScriptedRunView.fields(latest));
        } else {
            // "Hiç koşmadı" dalı — anahtarlar EKSİK değil NULL olmalı (keyword enrich deseni):
            // eksik anahtar frontend'te `?? 0` ile "0✓/0✗" gibi yanıltıcı değerlere düşüyordu.
            item.put("status", "unknown");
            item.put("ok", null); item.put("duration_ms", null); item.put("checked_at", null);
            item.put("exit_code", null); item.put("checks_passed", null); item.put("checks_failed", null);
            item.put("error", null); item.put("phases", null);
        }
        return item;
    }

    // ── Domain (Alan Adı) Monitors (serbest-form) ─────────────────────────────

    @GetMapping("/domain")
    public ResponseEntity<Map<String, Object>> listDomain(@RequestParam(value = "view", required = false) String view,
                                                          HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        if ("expiry".equals(view)) return ok(listDomainExpiry(session));
        Map<Long, DomainCheck> latest = domainCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(DomainCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        // IDOR (H2): yalnız görüntülenebilir takımların monitörleri (global admin → hepsi).
        List<DomainMonitor> visible = domainMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Map<String, AlertEvent> alarms = openDomainMonBadges(visible);   // domain başına en şiddetli açık DOMAINMON_* alarmı
        List<Map<String, Object>> result = visible.stream()
                .map(m -> enrichDomain(m, latest.get(m.getId()), teams, alarms.get(m.getDomain()))).toList();
        return ok(withDiagnoseFlag(session, result));
    }

    /** Alan adı rozet sorgusu parça boyu (IN listesi). */
    static final int DOMAIN_BADGE_CHUNK = 500;

    /**
     * Listelenen alan adlarının açık DOMAINMON_* alarm rozeti (2026-11-17 perf): liste ucu her yoklamada kurumun BÜTÜN açık alarm
     * varlıklarını ({@code context_json} dahil) okuyup süzüyordu. Artık yalnız listelenen alan adlarının, yalnız bu türlerdeki
     * açık alarmları; dar satır (seviye + onay — {@code enrichDomain}'in okuduğu iki alan). Seçim AYNI: alan adı başına
     * {@code findAllOpenOrderBySeverity} sırasındaki ilk alarm (en şiddetli, aynı seviyede en yeni); bir alan adı tek parçada.
     */
    private Map<String, AlertEvent> openDomainMonBadges(List<DomainMonitor> monitors) {
        java.util.LinkedHashSet<String> domains = new java.util.LinkedHashSet<>();
        for (DomainMonitor m : monitors) if (m.getDomain() != null) domains.add(m.getDomain());
        Map<String, AlertEvent> alarms = new HashMap<>();
        if (domains.isEmpty()) return alarms;
        List<String> all = new ArrayList<>(domains);
        for (int i = 0; i < all.size(); i += DOMAIN_BADGE_CHUNK) {
            List<String> chunk = all.subList(i, Math.min(all.size(), i + DOMAIN_BADGE_CHUNK));
            for (Object[] r : alertEventRepo.findOpenBadgeRowsByDomainIn(DOMAINMON_ALERT_TYPES, chunk)) {
                if (r == null || r.length < 3 || !(r[0] instanceof String domain)) continue;
                if (alarms.containsKey(domain)) continue;
                AlertEvent badge = new AlertEvent();   // yalnız rozet alanları — kaydedilmez, döndürülmez
                badge.setDomain(domain);
                badge.setAlertLevel((String) r[1]);
                badge.setAcknowledged((Boolean) r[2]);
                alarms.put(domain, badge);
            }
        }
        return alarms;
    }

    /**
     * Hafif alan adı listesi ({@code ?view=expiry}, 2026-11-17 inceleme): Kişisel Panom "yakında bitecek alan adları" kutusu
     * dakikada bir okur — tam liste her seferinde BÜTÜN açık alarm varlıklarını ({@code context_json} dahil) ve son kontrollerin
     * tam satırlarını okuyordu. Bu görünüm yalnız monitör alanları + son kontrolün bitiş tarihi / kalan günü; aynı kapsam
     * kuralı (görüntülenebilir takımlar). Satır anahtarları tam listedekilerle AYNI ad ve anlamda (eski pod parametreyi yok
     * sayıp tam listeyi döner — kutu yine çalışır).
     */
    private List<Map<String, Object>> listDomainExpiry(HttpSession session) {
        Map<Long, Object[]> latest = new HashMap<>();
        for (Object[] r : domainCheckRepo.findLatestExpiryPerMonitor()) {
            if (r != null && r.length >= 3 && r[0] instanceof Number id) latest.putIfAbsent(id.longValue(), r);
        }
        Map<Long, String> teams = teamNameMap();
        List<Map<String, Object>> out = new ArrayList<>();
        for (DomainMonitor m : domainMonitorRepo.findAllByOrderByNameAsc()) {
            if (!SessionScope.canViewMonitoring(session, m.getTeamId())) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.getId());
            item.put("name", m.getName());
            item.put("domain", m.getDomain());
            item.put("team_id", m.getTeamId());
            item.put("team_name", m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
            item.put("active", m.getActive());
            item.put("warning_days", m.getWarningDays());
            item.put("critical_days", m.getCriticalDays());
            Object[] c = latest.get(m.getId());
            item.put("expiry_date", c == null || c[1] == null ? null : c[1].toString());
            item.put("days_remaining", c == null || !(c[2] instanceof Number d) ? null : d.intValue());
            out.add(item);
        }
        return out;
    }

    @PostMapping("/domain")
    public ResponseEntity<Map<String, Object>> createDomain(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("domain"))) return badRequest("domain zorunlu");
        String reg = publicSuffixService.registrableDomain(body.get("domain").toString());
        if (reg == null || reg.isBlank()) return badRequest("Geçersiz/çözümlenemeyen alan adı");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        // yeni kaydın "varsayılanı": formun aldığı AYAR değeri (kritik gün eşiği; inceleme 6)
        final int defaultCriticalDays = appSettings.getInt("site.monitor.domain.default-critical-days", 7);
        final boolean grantOnlyWriter = !SessionScope.canOperateTeamOwn(session, teamId);
        {
            com.sitemonitor.model.DomainMonitor template = new com.sitemonitor.model.DomainMonitor();
            template.setCriticalDays(defaultCriticalDays);
            guardSharedNotificationFields(session, teamId, body, template);
        }
        if (domainMonitorRepo.existsDuplicate(reg, teamId, null))
            return badRequest("Bu alan adı bu takımda zaten izleniyor.");
        prevalidateDomainThresholds(new DomainMonitor(), body);   // grup kaydı gibi yan etkilerden ÖNCE (2026-11-15)
        String now = ISO.format(Instant.now());
        DomainMonitor m = new DomainMonitor();
        // Koruma eşit değeri gövdeden düşürür (inceleme 7): paylaşımla oluşturulan kayıt kritik gün eşiğini sınıf varsayılanı
        // (7) değil AYAR varsayılanıyla alır — formda gösterilen ve doğrulanan değer
        if (grantOnlyWriter) m.setCriticalDays(defaultCriticalDays);
        m.setName(blank(body.get("name")) ? reg : normalizeMonitorName(body.get("name").toString()));
        m.setDomain(reg);
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        m.setTeamId(teamId);
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        applyDomainFields(m, body);
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        DomainMonitor saved = domainMonitorRepo.save(m);
        invalidateRegistrableCoverage();
        auditService.recordAction("MONITOR_CREATE", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.DOMAIN, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.DOMAIN, saved.getId(), saved.getName(),
                saved.getDomain(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichDomain(saved, null, teamNameMap(), null));
    }

    @PutMapping("/domain/{id}")
    public ResponseEntity<Map<String, Object>> updateDomain(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = domainMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return domainMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            final String oldDomain = m.getDomain();
            final Long oldTeam = m.getTeamId();
            // Alan adı + takım doğrulaması YAN ETKİDEN ÖNCE (2026-11-15): geçersiz alan adı eskiden SESSİZCE yok sayılıyordu
            // (200 + eski alan adı; istemci "x, y olarak kaydedildi" diyordu) ve oluşturmadaki mükerrer kuralı güncellemede
            // yoktu (aynı takımda aynı alan adına iki izleme → iki hatırlatma serisi). DEĞİŞMEYEN alan adı yeniden doğrulanmaz.
            String intendedDomain = m.getDomain();
            if (!blank(body.get("domain"))) {
                String rawDomain = body.get("domain").toString().trim();
                boolean domainUnchanged = m.getDomain() != null && rawDomain.equalsIgnoreCase(m.getDomain());
                String reg = publicSuffixService.registrableDomain(rawDomain);
                if (reg != null && !reg.isBlank()) intendedDomain = reg;
                else if (!domainUnchanged) {
                    throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain", com.sitemonitor.util.Msg.t(
                            "Geçersiz/çözümlenemeyen alan adı — kayıtlı bir alan adı girin (ör. ornek.com.tr).",
                            "Invalid or unresolvable domain — enter a registered domain (e.g. example.com)."));
                }
            }
            Long intendedTeam = body.containsKey("teamId") ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
            boolean keyChanged = !java.util.Objects.equals(intendedTeam, m.getTeamId())
                    || (intendedDomain != null && !intendedDomain.equalsIgnoreCase(m.getDomain()));
            if (keyChanged && intendedDomain != null && domainMonitorRepo.existsDuplicate(intendedDomain, intendedTeam, id)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain", com.sitemonitor.util.Msg.t(
                        "Bu alan adı bu takımda zaten izleniyor.", "This domain is already monitored by this team."));
            }
            prevalidateDomainThresholds(m, body);   // grup kaydı / duraklatma kapanışı gibi yan etkilerden ÖNCE (applyDomainFields yine uygular)
            if (body.get("name") != null) m.setName(normalizeMonitorName((String) body.get("name")));
            if (intendedDomain != null && !intendedDomain.equals(m.getDomain())) m.setDomain(intendedDomain);
            if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
            if (body.containsKey("teamId")) m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getDomain(), DOMAINMON_ALERT_TYPES, ownerCtx(m.getId(), m.getTeamId(), null));
            if (body.get("active") instanceof Boolean b) m.setActive(b);
            applyDomainFields(m, body);
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            DomainMonitor saved = domainMonitorRepo.save(m);
            invalidateRegistrableCoverage();
            auditService.recordAction("MONITOR_UPDATE", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, MON_FIELDS)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.DOMAIN, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.DOMAIN, saved.getDomain(), session);
            domainKeyChanged(saved, oldDomain, oldTeam, session);   // A3: doğrulama + kayıttan SONRA (yan etki yalnız başarıda)
            return ok(enrichDomain(saved, domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    teamNameMap(), openDomainMonAlarm(saved.getDomain())));
        }).orElse(notFound("Domain monitor not found"));
    }

    /** İsim alanına URL yapıştırılmışsa host'a indirger (https://www.x.com.tr/ → www.x.com.tr);
     *  kullanıcının bilinçli verdiği serbest metin isimler dokunulmadan (trim'lenerek) korunur. */
    static String normalizeMonitorName(String name) {
        if (name == null) return null;
        String t = name.trim();
        if (t.contains("://") || t.contains("/")) {
            String host = com.sitemonitor.service.PublicSuffixService.extractHost(t);
            if (host != null && !host.isBlank()) return host;
        }
        return t;
    }

    /**
     * Alan adı izlemesinin açtığı TÜM alarm türleri — duraklatma, silme ve kontrol geçmişi kesinti katmanı TEK listeden
     * okur. Silme ve geçmiş eskiden dört türde kalmıştı: silinen izlemenin TRANSFER_LOCK / BLACKLIST alarmı sonsuza kadar
     * açık kalıyor, geçmiş ekranı bu kesintileri hiç çizmiyordu.
     */
    static final Set<String> DOMAINMON_ALERT_TYPES = Set.of(
            EscalationService.TYPE_DOMAINMON_EXPIRY, EscalationService.TYPE_DOMAINMON_UNKNOWN,
            EscalationService.TYPE_DOMAINMON_STATUS, EscalationService.TYPE_DOMAINMON_CHANGED,
            EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, EscalationService.TYPE_DOMAINMON_BLACKLIST);

    @DeleteMapping("/domain/{id}")
    public ResponseEntity<Map<String, Object>> deleteDomain(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = domainMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return domainMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            // Duraklatmayla AYNI altı tür (tek sabit): TRANSFER_LOCK / BLACKLIST silmede kapanmıyor, sahipsiz kalıyordu.
            escalationService.resolveOpenAlertsSilently(m.getDomain(), DOMAINMON_ALERT_TYPES,
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            if (domainReminderRepo != null) domainReminderRepo.deleteByMonitorId(m.getId());   // hatırlatma izleri de gider (2026-09-22)
            domainMonitorRepo.delete(m);
            invalidateRegistrableCoverage();
            auditService.recordAction("MONITOR_DELETE", session, "DOMAIN_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.DOMAIN, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, MON_FIELDS), null, session);
            activityLog.recordLifecycle(ActivityLogService.DOMAIN, m.getId(), m.getName(),
                    m.getDomain(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Domain monitor not found"));
    }

    /** Kapsama önbelleğini düşür — hata yazımı bozmaz (yalnız eski görüntü en çok önbellek süresi kalır). */
    private void invalidateRegistrableCoverage() {
        if (registrableCoverage == null) return;
        try {
            registrableCoverage.invalidate();
        } catch (RuntimeException e) {
            log.debug("Kayıt alanı kapsama önbelleği düşürülemedi: {}", e.toString());
        }
    }

    @GetMapping("/domain/{id}/history")
    public ResponseEntity<?> domainHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        DomainMonitor mon = domainMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Domain monitor not found");
        // Hata sayacı artık DB count'tan — eski sürüm 500'lük KESİK listeden sayıyordu (bug).
        var src = new CheckHistoryService.Source<DomainCheck>() {
            public org.springframework.data.domain.Page<DomainCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? domainCheckRepo.findByMonitorIdAndStatusNotAndCheckedAtBetween(id, "OK", f, t, p)
                            : domainCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return domainCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return domainCheckRepo.countByMonitorIdAndStatusNotAndCheckedAtBetween(id, "OK", f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return domainCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return domainCheckRepo.historyBounds(id); }
        };
        return runHistory(session, mon.getTeamId(), src, "domain",
                mon.getDomain(), DOMAINMON_ALERT_TYPES,
                from, to, days, status, page, size, format, "domain-history-" + id, List.of(
                new CsvColumn<>("checked_at", DomainCheck::getCheckedAt),
                new CsvColumn<>("status", DomainCheck::getStatus),
                new CsvColumn<>("days_remaining", DomainCheck::getDaysRemaining),
                new CsvColumn<>("expiry_date", DomainCheck::getExpiryDate),
                new CsvColumn<>("registrar", DomainCheck::getRegistrar),
                new CsvColumn<>("source", DomainCheck::getSource),
                new CsvColumn<>("error", DomainCheck::getError)), response);
    }

    /**
     * Kalan-gün trendi (2026-09-22, alan adı denetimi madde I): kontrol geçmişindeki "kesinti çizelgesi" bir alan adı
     * kaydı için anlamsızdı — soru "kaç gün kaldı, ne zaman yenilendi, kayıt ne zaman değişti". Günlük seri: her gün
     * için o günün SON kontrolü (kalan gün, bitiş, registrar, kaynak) + o gün tespit edilen değişiklik(ler). Sayfalı
     * geçmişten türetilmez (bir sayfa = 50 satır); aralık tek sorguda okunur, gün başına indirgenir.
     */
    @GetMapping("/domain/{id}/trend")
    public ResponseEntity<Map<String, Object>> domainTrend(@PathVariable Long id,
            @RequestParam(defaultValue = "90") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        DomainMonitor mon = domainMonitorRepo.findById(id).orElse(null);
        if (mon == null || !SessionScope.canViewMonitoring(session, mon.getTeamId())) return notFound("Domain monitor not found");
        int d = Math.max(1, Math.min(days, 730));
        String to = ISO.format(java.time.Instant.now());
        String from = ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(d)));
        var pageable = org.springframework.data.domain.PageRequest.of(0, 5000,
                org.springframework.data.domain.Sort.by("checkedAt").ascending());
        List<DomainCheck> rows = domainCheckRepo.findByMonitorIdAndCheckedAtBetween(id, from, to, pageable).getContent();
        // Gün → o günün son kontrolü; değişiklik detayları gün içinde birleştirilir (aynı gün iki değişiklik kaybolmasın).
        Map<String, Map<String, Object>> byDay = new java.util.TreeMap<>();
        for (DomainCheck c : rows) {
            if (c.getCheckedAt() == null || c.getCheckedAt().length() < 10) continue;
            String day = c.getCheckedAt().substring(0, 10);
            Map<String, Object> pt = byDay.computeIfAbsent(day, k -> new LinkedHashMap<>());
            pt.put("day", day);
            pt.put("checked_at", c.getCheckedAt());
            pt.put("days_remaining", c.getDaysRemaining());
            pt.put("expiry_date", c.getExpiryDate());
            pt.put("registrar", c.getRegistrar());
            pt.put("source", c.getSource());
            pt.put("status", c.getStatus());
            if (Boolean.TRUE.equals(c.getChanged())) {
                pt.put("changed", true);
                String prev = (String) pt.get("change_detail");
                String cur = c.getChangeDetail() == null ? "" : c.getChangeDetail();
                pt.put("change_detail", prev == null || prev.isBlank() ? cur : (cur.isBlank() || prev.contains(cur) ? prev : prev + " " + cur));
            } else if (!pt.containsKey("changed")) {
                pt.put("changed", false);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", d);
        out.put("from", from);
        out.put("to", to);
        out.put("warning_days", mon.getWarningDays());
        out.put("critical_days", mon.getCriticalDays());
        out.put("points", new ArrayList<>(byDay.values()));
        return ok(out);
    }

    /** Gönderilen süre-bitişi hatırlatmaları (2026-09-22, madde E) — detay penceresi Domain Kaydı sekmesi. */
    @GetMapping("/domain/{id}/reminders")
    public ResponseEntity<Map<String, Object>> domainReminders(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        DomainMonitor mon = domainMonitorRepo.findById(id).orElse(null);
        if (mon == null || !SessionScope.canViewMonitoring(session, mon.getTeamId())) return notFound("Domain monitor not found");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thresholds", DomainExpiryReminderService.parseThresholds(mon.getThresholdsCsv()));
        List<Map<String, Object>> items = domainReminders == null ? List.of() : domainReminders.history(id);
        // Kişi verisi paylaşımla AÇILMAZ (2026-11-15, takım erişim paylaşımı kuralı): yalnız erişim paylaşımıyla okuyan kişi
        // hatırlatmanın GİTTİĞİ adresleri (takım / bildirim grubu / kişi e-postaları) göremez — adet kalır.
        if (!SessionScope.canViewMonitoringOwn(session, mon.getTeamId())) {
            List<Map<String, Object>> masked = new ArrayList<>(items.size());
            for (Map<String, Object> row : items) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                Object rec = copy.put("recipients", null);
                copy.put("recipient_count", rec instanceof String s && !s.isBlank() ? s.split(",").length : 0);
                masked.add(copy);
            }
            items = masked;
        }
        out.put("items", items);
        return ok(out);
    }

    /** Yenileme planı koy/güncelle (2026-09-22, H) — karttaki "Planla"; yetki: izlemeyi yönetebilen. */
    @PostMapping("/domain/{id}/renewal-plan")
    public ResponseEntity<Map<String, Object>> planDomainRenewal(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (domainRenewalPlans == null) return badRequest("renewal plan unavailable");
        return domainMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canViewWithGrants(session, m.getTeamId())) return notFound("Domain monitor not found");
            if (!canOperateTeam(session, m.getTeamId())) return forbidden("Bu takımın izlemesini yönetemezsiniz");
            String date = body.get("date") == null ? "" : String.valueOf(body.get("date")).trim();
            if (!com.sitemonitor.service.DomainRenewalPlanService.validDay(date)) throw invalidPlanDate();
            String note = body.get("note") == null ? null : String.valueOf(body.get("note"));
            String currentExpiry = domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(id, "NONE").map(DomainCheck::getExpiryDate).orElse(null);
            DomainMonitor saved = domainRenewalPlans.plan(m, date, note, currentExpiry, session);
            auditService.recordAction("MONITOR_RENEWAL_PLANNED", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getDomain(),
                    AuditDetail.of("domain", saved.getDomain(), "planned_at", date, "note", note == null ? "" : note));
            return ok(enrichDomain(saved, domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(), null));
        }).orElse(notFound("Domain monitor not found"));
    }

    @DeleteMapping("/domain/{id}/renewal-plan")
    public ResponseEntity<Map<String, Object>> unplanDomainRenewal(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (domainRenewalPlans == null) return badRequest("renewal plan unavailable");
        return domainMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canViewWithGrants(session, m.getTeamId())) return notFound("Domain monitor not found");
            if (!canOperateTeam(session, m.getTeamId())) return forbidden("Bu takımın izlemesini yönetemezsiniz");
            String was = m.getRenewalPlannedAt();
            DomainMonitor saved = domainRenewalPlans.unplan(m, session);
            // Koşullu kaldırma (M2): plan arada değiştiyse yazılmadı — denetim satırı da yok
            if (was == null || saved.getRenewalPlannedAt() == null)
                auditService.recordAction("MONITOR_RENEWAL_PLAN_CLEARED", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getDomain(),
                        AuditDetail.of("domain", saved.getDomain(), "was_planned_at", was == null ? "" : was));
            return ok(enrichDomain(saved, domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(), null));
        }).orElse(notFound("Domain monitor not found"));
    }

    /** Toplu yenileme planının tek istekteki en çok izleme sayısı (2026-11-15, D1) — öteki toplu uçlarla aynı sınır. */
    static final int DOMAIN_PLAN_BULK_MAX = 200;

    /**
     * Toplu yenileme planı (2026-11-15, D1): seçili alan adı izlemelerine aynı planı KOY ya da KALDIR. Tekil uçların kuralları
     * satır başına aynen uygulanır — her satır yeniden okunur, görünmeyen satır {@code not_found} (adı sızmaz), yönetilemeyen
     * {@code out_of_scope}; koyarken bitişi bilinmeyen {@code no_expiry}, zaten o durumdaki {@code unchanged} (atlandı). Her
     * değişen satır tekil uçla aynı denetim / geçmiş / etkinlik satırını yazar; boş istek hiçbir şey yazmaz (400).
     * Gövde: {@code {action: set|clear, ids: [..≤200], date?: yyyy-MM-dd, note?}}. Döngü kimlik sayısıyla sınırlı (≤ 200).
     */
    @PostMapping("/domain/renewal-plan/bulk")
    public ResponseEntity<Map<String, Object>> bulkDomainRenewalPlan(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (domainRenewalPlans == null) return badRequest("renewal plan unavailable");
        String action = body == null || body.get("action") == null ? "" : String.valueOf(body.get("action")).trim().toLowerCase(Locale.ROOT);
        if (!"set".equals(action) && !"clear".equals(action)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("action",
                    com.sitemonitor.util.Msg.t("İşlem \"set\" (planla) ya da \"clear\" (planı kaldır) olmalı.",
                            "The action must be \"set\" (plan) or \"clear\" (remove the plan)."));
        }
        List<Long> ids = parseBulkIds(body.get("ids"));
        String date = null;
        String note = null;
        if ("set".equals(action)) {
            date = body.get("date") == null ? "" : String.valueOf(body.get("date")).trim();
            if (!com.sitemonitor.service.DomainRenewalPlanService.validDay(date)) throw invalidPlanDate();
            note = body.get("note") == null ? null : String.valueOf(body.get("note"));
            if (note != null && note.trim().length() > 500) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("note",
                        com.sitemonitor.util.Msg.t("Not en çok 500 karakter olabilir.", "The note can be at most 500 characters."));
            }
        }
        String noteNorm = note == null || note.isBlank() ? null : note.trim();
        List<Map<String, Object>> results = new ArrayList<>(ids.size());
        int done = 0, skipped = 0, failed = 0;
        for (Long id : ids) {
            DomainMonitor m = domainMonitorRepo.findById(id).orElse(null);
            if (m == null || !SessionScope.canViewWithGrants(session, m.getTeamId())) {
                results.add(bulkPlanRow(id, null, null, "skipped", "not_found")); skipped++; continue;
            }
            String name = m.getName() != null && !m.getName().isBlank() ? m.getName() : m.getDomain();
            if (!canOperateTeam(session, m.getTeamId())) {
                results.add(bulkPlanRow(id, name, m.getDomain(), "skipped", "out_of_scope")); skipped++; continue;
            }
            try {
                if ("clear".equals(action)) {
                    if (m.getRenewalPlannedAt() == null) {
                        results.add(bulkPlanRow(id, name, m.getDomain(), "skipped", "unchanged")); skipped++; continue;
                    }
                    String was = m.getRenewalPlannedAt();
                    DomainMonitor saved = domainRenewalPlans.unplan(m, session);
                    if (saved.getRenewalPlannedAt() != null) {   // koşullu kaldırma 0 satır (M2): plan arada değişti
                        results.add(bulkPlanRow(id, name, m.getDomain(), "skipped", "changed_meanwhile")); skipped++; continue;
                    }
                    auditService.recordAction("MONITOR_RENEWAL_PLAN_CLEARED", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getDomain(),
                            AuditDetail.of("domain", saved.getDomain(), "was_planned_at", was, "via", "bulk"));
                } else {
                    String currentExpiry = domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(id, "NONE")
                            .map(DomainCheck::getExpiryDate).orElse(null);
                    if (currentExpiry == null || currentExpiry.isBlank()) {
                        results.add(bulkPlanRow(id, name, m.getDomain(), "skipped", "no_expiry")); skipped++; continue;
                    }
                    if (date.equals(m.getRenewalPlannedAt()) && Objects.equals(noteNorm, m.getRenewalPlannedNote())) {
                        results.add(bulkPlanRow(id, name, m.getDomain(), "skipped", "unchanged")); skipped++; continue;
                    }
                    DomainMonitor saved = domainRenewalPlans.plan(m, date, note, currentExpiry, session);
                    auditService.recordAction("MONITOR_RENEWAL_PLANNED", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getDomain(),
                            AuditDetail.of("domain", saved.getDomain(), "planned_at", date, "note", note == null ? "" : note, "via", "bulk"));
                }
                results.add(bulkPlanRow(id, name, m.getDomain(), "done", "done")); done++;
            } catch (java.util.NoSuchElementException e) {   // arada silindi (hedefli yazım 0 satır)
                results.add(bulkPlanRow(id, null, null, "skipped", "not_found")); skipped++;
            } catch (Exception e) {
                Map<String, Object> r = bulkPlanRow(id, name, m.getDomain(), "failed", "error");
                r.put("message", com.sitemonitor.util.ErrorTexts.safeMessage(e, "Plan kaydedilemedi.", "The plan couldn't be saved."));
                results.add(r); failed++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action", action);
        out.put("done", done);
        out.put("skipped", skipped);
        out.put("failed", failed);
        out.put("results", results);
        return ok(out);
    }

    /** Geçersiz plan tarihi (biçim ya da takvim — "2026-02-31") → 400, alan {@code date}. Tekil ve toplu uç aynı. */
    private static com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException invalidPlanDate() {
        return new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("date",
                com.sitemonitor.util.Msg.t("Plan tarihi geçerli bir gün olmalı (YYYY-AA-GG).", "The plan date must be a valid day (YYYY-MM-DD)."));
    }

    private static Map<String, Object> bulkPlanRow(Long id, String name, String domain, String status, String reason) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("name", name);
        r.put("domain", domain);
        r.put("status", status);
        r.put("reason", reason);
        return r;
    }

    /** Kimlik listesi: tekrarlar atılır (sıra korunur), boş liste 400, &gt; {@link #DOMAIN_PLAN_BULK_MAX} 400 (alan {@code ids}). */
    static List<Long> parseBulkIds(Object raw) {
        java.util.LinkedHashSet<Long> out = new java.util.LinkedHashSet<>();
        if (raw instanceof java.util.Collection<?> c) {
            if (c.size() > DOMAIN_PLAN_BULK_MAX * 4) throw bulkTooMany(c.size());
            for (Object o : c) {
                if (o instanceof Number n) out.add(n.longValue());
                else if (o instanceof String str && !str.isBlank()) {
                    try { out.add(Long.parseLong(str.trim())); } catch (NumberFormatException ignore) { /* geçersiz kimlik atlanır */ }
                }
            }
        }
        if (out.isEmpty()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("ids",
                    com.sitemonitor.util.Msg.t("En az bir izleme seçin.", "Select at least one monitor."));
        }
        if (out.size() > DOMAIN_PLAN_BULK_MAX) throw bulkTooMany(out.size());
        return new ArrayList<>(out);
    }

    private static com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException bulkTooMany(int n) {
        return new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("ids", com.sitemonitor.util.Msg.t(
                "Tek seferde en çok " + DOMAIN_PLAN_BULK_MAX + " izleme işlenebilir (seçilen: " + n + ").",
                "At most " + DOMAIN_PLAN_BULK_MAX + " monitors can be processed at once (selected: " + n + ")."));
    }

    @PostMapping("/domain/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerDomain(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return domainMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            // Yük sınırı (2026-11-15, M1): canlı sorguyla AYNI izleme penceresi (izleme başına dakikada 6, iki yol birlikte sayılır).
            // Kullanıcı penceresi / eşzamanlılık reddi YOK — sayfanın toplu "Şimdi kontrol et"i her izleme için bir istek atar.
            long wait = domainLiveLimiter.tryAcquireMonitor(m.getId());
            if (wait > 0) throw DbQueryApiException.tooMany("RATE_LIMITED", domainLookupLimitText(wait), wait);
            Map<String, Object> r = domainChecker.checkManual(m);   // DomainCheck persist eder (manual=true — zamanlanmış değişiklik tabanı olmaz)
            // Eşik HATIRLATMASI elle kontrolde DEĞERLENDİRİLMEZ (2026-09-29, 2026-09-22 E kararının yerine): elle kontrol
            // yalnız gözlemdir, e-posta/push üretmez. Hatırlatmayı günlük ve kritik ikinci zamanlanmış kontrol gönderir.
            if (domainRenewalPlans != null) domainRenewalPlans.onCheckResult(m, r);   // yenileme görüldüyse plan kapanır (H)
            // Elle kontrol ALARM AÇMAZ (2026-09-29): yalnız kapanış uzlaştırması — yenilenen alan adının açık alarmı
            // kapanabilir; WARNING/CRITICAL/UNKNOWN alarmı sonraki zamanlanmış turun işidir (evaluateDomainAlarmsNow).
            try { schedulerService.evaluateDomainAlarmsNow(m, r); }
            catch (Exception e) { log.warn("Manuel domain alarm değerlendirmesi başarısız: {} — {}", m.getDomain(), e.getMessage()); }
            auditService.recordAction("MONITOR_TRIGGER", session, "DOMAIN_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            return ok(enrichDomain(m, domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    teamNameMap(), openDomainMonAlarm(m.getDomain())));
        }).orElse(notFound("Domain monitor not found"));
    }

    /** Domain Kaydı (registration) — DB'deki son bilgi; {@code live=true} ise anlık RDAP/WHOIS sorgusu
     *  (persist + alarm değerlendirmesi). Registrar+IANA ID, tarihler, nameserver, IP+hostname, EPP durum, DNSSEC. */
    @GetMapping("/domain/{id}/registration")
    public ResponseEntity<Map<String, Object>> domainRegistration(@PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean live, HttpSession session) {
        permissionService.require(session, "domain.registration.view", "view");
        return domainMonitorRepo.findById(id).map(m -> {
            // IDOR: izin USER'a varsayilan acik ama kaynak TAKIMA ait — kapsam disina 404
            // (varlik sizdirmamak icin 403 degil; resourceChanges ile ayni gerekce).
            if (!SessionScope.canViewMonitoring(session, m.getTeamId()))
                return notFound("Domain monitor not found");
            if (live) {
                // live=true SALT OKUMA DEGIL: dis RDAP/WHOIS sorgusu + persist + alarm
                // degerlendirmesi tetikler — yazma/calistirma yetkisi ister.
                // Canlı sorgu = ÇALIŞTIRMA ("Şimdi kontrol et" eşi): erişim paylaşımında EXECUTE+ da (2026-10-12)
                if (!SessionScope.canExecuteTeam(session, m.getTeamId()))
                    return forbidden("Bu izleme üzerinde canlı sorgu yetkiniz yok");
                // Yük sınırı (2026-11-15, A4): kullanıcı + izleme başına dakikada 6, pod başına aynı anda 2 — her canlı sorgu
                // dışarıya RDAP / WHOIS isteği atar (registry'lerin oran sınırı zamanlanmış turu da etkiler).
                var decision = domainLiveLimiter.tryAcquire(testUserKey(session), m.getId());
                if (!decision.allowed()) {
                    throw DbQueryApiException.tooMany("RATE_LIMITED", decision.busy()
                            ? com.sitemonitor.util.Msg.t("Canlı sorgu kuyruğu dolu — birkaç saniye sonra yeniden deneyin.",
                                    "The live lookup queue is full — try again in a few seconds.")
                            : domainLookupLimitText(decision.retryAfterSeconds()),
                            decision.retryAfterSeconds());
                }
                Map<String, Object> r;
                try (var ticket = decision.ticket()) {
                    r = domainChecker.checkManual(m);   // taze RDAP/WHOIS + persist (manual=true, 2026-09-29); kendi zaman aşımlarıyla
                }
                // Yenileme planı zamanlanmış sonuç gibi değerlendirilir (A4): canlı sorgu yenilemeyi görürse plan kapanır.
                if (domainRenewalPlans != null) domainRenewalPlans.onCheckResult(m, r);
                try { schedulerService.evaluateDomainAlarmsNow(m, r); }
                catch (Exception e) { log.warn("Registration live alarm değerlendirmesi başarısız: {} — {}", m.getDomain(), e.getMessage()); }
            }
            return ok(enrichDomain(m, domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null),
                    teamNameMap(), openDomainMonAlarm(m.getDomain())));
        }).orElse(notFound("Domain monitor not found"));
    }

    /** Alan adı canlı sorgu / "Şimdi kontrol et" sınırının metni (A4 + M1 — iki yol aynı metni söyler). */
    private static String domainLookupLimitText(long waitSeconds) {
        return com.sitemonitor.util.Msg.t("Çok sık canlı sorgu: dakikada en çok " + DomainLiveLookupLimiter.PER_MINUTE
                        + " sorgu. " + waitSeconds + " sn sonra yeniden deneyin.",
                "Too many live lookups: at most " + DomainLiveLookupLimiter.PER_MINUTE + " per minute. Try again in " + waitSeconds + " s.");
    }

    /** Ad-hoc domain testi — kaydetmeden RDAP/WHOIS ile bir kez sorgular (persist YOK). */
    @PostMapping("/domain/test")
    public ResponseEntity<Map<String, Object>> testDomain(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        if (blank(body.get("domain"))) return badRequest("domain zorunlu");
        int warn = body.get("warningDays") instanceof Number n ? n.intValue() : 30;
        int crit = body.get("criticalDays") instanceof Number n ? n.intValue() : 7;
        String domain = body.get("domain").toString();
        auditService.recordAction("MONITOR_TEST", session, "DOMAIN_MONITOR", "test",
                AuditDetail.of("domain", domain), null);
        return ok(domainChecker.test(domain, warn, crit));
    }

    /** A3: alan adı değişince eski alan adının alarmlarını kapatan sistem kişisi (geçmişte / çözümde görünen ad). */
    static final String DOMAIN_CHANGED_BY = "Sistem (alan adı değişti)";

    /**
     * A3 (2026-11-15): izlemenin alan adı değişti (güncelleme YA DA değişiklik geçmişinden geri yükleme) — ESKİ alan adının açık
     * DOMAINMON_* alarmları HEMEN ve SESSİZCE kapanır (bu izlemenin sahip bağlamıyla, {@code SilentAlarmCloser} — asla bütün varlık
     * kaydı değil; eskiden yetim temizliği ≤ 1 saat sonra kapatıyordu) ve eski alan adına konmuş yenileme planı kaldırılır (elle
     * kaldırma gibi geçmiş + etkinlik + denetim satırı). Alan adı değişmediyse hiçbir şey yapılmaz. Çağrı doğrulama ve kayıttan SONRA.
     */
    private void domainKeyChanged(DomainMonitor saved, String oldDomain, Long oldTeam, HttpSession session) {
        // Alarm anahtarı alan adının KENDİSİ (büyük / küçük harf dahil): eski yazımın alarmları her farkta kapanır (LOW 1 —
        // eski karışık harfli kaydı küçük harfe çeviren güncelleme de); plan yalnız GERÇEKTEN başka alan adında kaldırılır.
        if (saved == null || oldDomain == null || saved.getDomain() == null || oldDomain.equals(saved.getDomain())) return;
        try {
            escalationService.resolveOpenAlertsSilently(oldDomain, DOMAINMON_ALERT_TYPES, DOMAIN_CHANGED_BY,
                    ownerCtx(saved.getId(), oldTeam, null));
        } catch (Exception e) {
            log.warn("Alan adı değişti ama eski alan adının alarmları kapatılamadı: {} → {} — {}", oldDomain, saved.getDomain(), e.toString());
        }
        if (oldDomain.equalsIgnoreCase(saved.getDomain())) return;   // yalnız harf değişti — plan aynı alan adına
        clearPlanForDomainChange(saved, oldDomain, session);
    }

    /**
     * A3 plan kaldırma + denetim — HATA YUTULUR (LOW 7): güncelleme / geri yükleme zaten kaydedildi, plan kaldırılamadı diye 500 dönmez
     * (WARN; plan sonraki elle kaldırmada ya da yenileme tespitinde kapanır).
     */
    private void clearPlanForDomainChange(DomainMonitor saved, String oldDomain, HttpSession session) {
        if (domainRenewalPlans == null) return;
        try {
            String was = domainRenewalPlans.clearForDomainChange(saved, oldDomain, session);
            if (was != null) {
                auditService.recordAction("MONITOR_RENEWAL_PLAN_CLEARED", session, "DOMAIN_MONITOR", String.valueOf(saved.getId()), saved.getDomain(),
                        AuditDetail.of("domain", saved.getDomain(), "was_planned_at", was, "reason", "domain_changed", "old_domain", oldDomain));
            }
        } catch (Exception e) {
            log.warn("Alan adı değişti ama yenileme planı kaldırılamadı: {} → {} — {}", oldDomain, saved.getDomain(), e.toString());
        }
    }

    /** Domain form alanlarını (thresholds/warning/critical/interval) body'den uygular. */
    private void applyDomainFields(DomainMonitor m, Map<String, Object> body) {
        if (!blank(body.get("thresholdsCsv"))) {
            prevalidateDomainThresholds(m, body);
            m.setThresholdsCsv(body.get("thresholdsCsv").toString().trim());
        }
        if (body.get("warningDays") instanceof Number n) m.setWarningDays(Math.max(1, n.intValue()));
        if (body.get("criticalDays") instanceof Number n) m.setCriticalDays(Math.max(1, n.intValue()));
        if (body.get("intervalSeconds") instanceof Number n) m.setIntervalSeconds(Math.max(3600, n.intValue()));
        if (body.get("transferLockAlert") instanceof Boolean b) m.setTransferLockAlert(b);
        if (body.get("blacklistEnabled")  instanceof Boolean b) m.setBlacklistEnabled(b);
        if (body.get("changeAlert")       instanceof Boolean b) m.setChangeAlert(b);
        if (body.get("notifyEmail")     instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")     instanceof Boolean b) m.setNotifyWebhook(b);
        // KIRPMA sunucuda: diger yedi tur clampAttempts/clampInterval/clampRecovery kullaniyor,
        // DNS ve Domain'de sinir yalnizca FORMDA vardi. API'ye dogrudan
        // confirmIntervalSeconds=2000000000 gonderilirse teyit zinciri pratikte sonsuza ertelenir
        // ve o izlemenin kesinti alarmi HIC acilmaz — hicbir hata satiri da dusmez.
        if (body.get("confirmAttempts")         instanceof Number cn) m.setConfirmAttempts(clampAttempts(cn.intValue()));
        if (body.get("confirmIntervalSeconds")  instanceof Number cn) m.setConfirmIntervalSeconds(clampInterval(cn.intValue()));
        if (body.get("recoveryChecks")          instanceof Number cn) m.setRecoveryChecks(clampRecovery(cn.intValue()));
        if (body.get("recoveryIntervalSeconds") instanceof Number cn) m.setRecoveryIntervalSeconds(clampInterval(cn.intValue()));
        // RDAP kontrol timeout'u (ms) — boş/null = global ayar; girilirse 1–30 sn'ye kısılır.
        if (body.containsKey("checkTimeoutMs")) {
            Object v = body.get("checkTimeoutMs");
            if (v == null || (v instanceof String s && s.isBlank())) m.setCheckTimeoutMs(null);
            else if (v instanceof Number n) m.setCheckTimeoutMs(Math.max(1000, Math.min(30000, n.intValue())));
        }
    }

    /**
     * Gövdedeki hatırlatma eşikleri DEĞİŞİYORSA doğrular (2026-11-15): "abc" gibi bir girdi kaydediliyor, hatırlatmalar sessizce
     * varsayılan listeyle gidiyor ve form "abc" gösteriyordu; 255 karakteri aşan değer 500 veriyordu. Kayıtlı eski değer dokunulmadan
     * geri gönderilirse yeniden doğrulanmaz (eski kayıt düzenlenebilir kalır). Boş gönderim değişiklik değildir (eski değer kalır).
     */
    private static void prevalidateDomainThresholds(DomainMonitor m, Map<String, Object> body) {
        if (blank(body.get("thresholdsCsv"))) return;
        String csv = body.get("thresholdsCsv").toString().trim();
        String stored = m.getThresholdsCsv() == null ? null : m.getThresholdsCsv().trim();
        if (!csv.equals(stored)) requireValidDomainThresholds(csv);
    }

    /** Alan adı hatırlatma eşiklerinin üst sınırı (gün) — alan adı en çok 10 yıllık kaydedilir. */
    static final int DOMAIN_THRESHOLD_MAX_DAYS = 3650;

    /**
     * Hatırlatma eşikleri ({@code thresholdsCsv}) — virgül / noktalı virgül / boşlukla ayrılmış, en az bir tam sayı, her biri
     * 0–{@value #DOMAIN_THRESHOLD_MAX_DAYS} gün, toplam ≤ 255 karakter (kolon). Döngü parça sayısıyla sınırlı (≤ 255 karakter).
     */
    static void requireValidDomainThresholds(String csv) {
        boolean ok = csv != null && csv.length() <= 255;
        int count = 0;
        if (ok) {
            for (String p : csv.split("[,;\\s]+")) {
                if (p.isEmpty()) continue;
                if (!p.matches("\\d{1,4}") || Integer.parseInt(p) > DOMAIN_THRESHOLD_MAX_DAYS) { ok = false; break; }
                count++;
            }
        }
        if (!ok || count == 0) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("thresholdsCsv", com.sitemonitor.util.Msg.t(
                    "Hatırlatma eşikleri virgülle ayrılmış gün sayıları olmalı (0–" + DOMAIN_THRESHOLD_MAX_DAYS + ", ör. 60,30,14,7,3,1).",
                    "Reminder thresholds must be comma-separated day counts (0–" + DOMAIN_THRESHOLD_MAX_DAYS + ", e.g. 60,30,14,7,3,1)."));
        }
    }

    private AlertEvent openDomainMonAlarm(String domain) {
        for (String t : List.of(EscalationService.TYPE_DOMAINMON_EXPIRY, EscalationService.TYPE_DOMAINMON_UNKNOWN,
                EscalationService.TYPE_DOMAINMON_STATUS, EscalationService.TYPE_DOMAINMON_CHANGED,
                EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, EscalationService.TYPE_DOMAINMON_BLACKLIST)) {
            var a = alertEventRepo.findOpenAlert(domain, t);
            if (a.isPresent()) return a.get();
        }
        return null;
    }

    private Map<String, Object> enrichDomain(DomainMonitor m, DomainCheck latest, Map<Long, String> teams, AlertEvent openAlarm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",               m.getId());
        item.put("name",             m.getName());
        item.put("domain",           m.getDomain());
        item.put("group_name",       m.getGroupName());
        item.put("tags",            m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("team_id",          m.getTeamId());
        item.put("notification_group_id",          m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",        m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",           m.getActive());
        item.put("notify_email",   m.getNotifyEmail());
        item.put("notify_webhook", m.getNotifyWebhook());
        item.put("confirm_attempts",          m.getConfirmAttempts());
        item.put("confirm_interval_seconds",  m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("interval_seconds", m.getIntervalSeconds());
        item.put("check_timeout_ms", m.getCheckTimeoutMs());
        item.put("thresholds_csv",   m.getThresholdsCsv());
        item.put("warning_days",     m.getWarningDays());
        item.put("critical_days",    m.getCriticalDays());
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        item.put("transfer_lock_alert", !Boolean.FALSE.equals(m.getTransferLockAlert()));
        item.put("blacklist_enabled",   Boolean.TRUE.equals(m.getBlacklistEnabled()));
        item.put("change_alert",        !Boolean.FALSE.equals(m.getChangeAlert()));
        // Planlanan yenileme (2026-09-22, H): kart rozeti + plan modalı; gecikmiş = plan tarihi geçti, plan hâlâ açık
        item.put("renewal_planned_at",   m.getRenewalPlannedAt());
        item.put("renewal_planned_by",   m.getRenewalPlannedByName());
        item.put("renewal_planned_note", m.getRenewalPlannedNote());
        // "Bugün" ORG saat diliminde: kardeş yüzeyler (RenewalForecastService, CertificateCardExtrasService)
        // LocalDate.now(IST) kullanıyor. UTC ile hesaplanınca prod'da her gece 00:00-03:00 arasında
        // Vade Takvimi "gecikmiş", İzleme listesi "gecikmiş değil" diyordu (aynı kayıt, iki ekran,
        // çelişen cevap). Projede 24 kullanımdan 21'i IST.
        item.put("renewal_overdue",      m.getRenewalPlannedAt() != null
                && m.getRenewalPlannedAt().compareTo(java.time.LocalDate.now(ORG_ZONE).toString()) < 0);
        if (latest != null) {
            item.put("status",            latest.getStatus());
            item.put("source",            latest.getSource());
            item.put("whois_provider",    latest.getWhoisProvider());
            // SiteMonitor'ün sorguladığı adres (2026-11-19): kart bağlantısı (http(s)) / port-43 sunucusu (metin)
            item.put("query_url",         com.sitemonitor.service.DomainCheckerService.safeQueryUrl(latest.getQueryUrl()));
            item.put("query_server",      latest.getQueryServer());
            item.put("days_remaining",    latest.getDaysRemaining());
            item.put("expiry_date",       latest.getExpiryDate());
            item.put("registration_date", latest.getRegistrationDate());
            item.put("last_changed",      latest.getLastChanged());
            item.put("registrar",         latest.getRegistrar());
            item.put("registrar_iana_id", latest.getRegistrarIanaId());
            item.put("dnssec",            latest.getDnssec());
            item.put("status_codes",      csvList(latest.getStatusCodes()));
            item.put("nameservers",       csvList(latest.getNameservers()));
            item.put("resolved_ips",      csvList(latest.getResolvedIps()));
            item.put("hostnames",         csvList(latest.getHostnames()));
            item.put("ns_resolves",       latest.getNsResolves());
            item.put("changed",           latest.getChanged());
            item.put("change_detail",     latest.getChangeDetail());
            item.put("transfer_lock",     latest.getTransferLock());
            item.put("blacklist_status",  latest.getBlacklistStatus());
            item.put("blacklist_detail",  latest.getBlacklistDetail());
            item.put("error",             latest.getError());
            item.put("checked_at",        latest.getCheckedAt());
        } else {
            item.put("status", "UNKNOWN"); item.put("source", null); item.put("whois_provider", null); item.put("days_remaining", null);
            item.put("expiry_date", null); item.put("registration_date", null); item.put("last_changed", null);
            item.put("registrar", null); item.put("registrar_iana_id", null); item.put("dnssec", null);
            item.put("status_codes", List.of()); item.put("nameservers", List.of());
            item.put("resolved_ips", List.of()); item.put("hostnames", List.of());
            item.put("ns_resolves", null); item.put("changed", false); item.put("change_detail", null);
            // Kontrol YOKKEN "kilitli" ya da "temiz" demek yok — ikisi de doğrulanamadı.
            item.put("transfer_lock", "UNKNOWN"); item.put("blacklist_status", "UNKNOWN");
            item.put("blacklist_detail", null);
            item.put("error", null); item.put("checked_at", null);
        }
        return item;
    }

    private static List<String> csvList(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String s : csv.split(",")) { s = s.trim(); if (!s.isEmpty()) out.add(s); }
        return out;
    }

    // ── Ping Monitors (serbest-form) ──────────────────────────────────────────

    @GetMapping("/ping")
    public ResponseEntity<Map<String, Object>> listPing(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Map<Long, PingCheck> latest = pingCheckRepo.findLatestPerMonitor().stream()
                .filter(c -> c.getMonitorId() != null)
                .collect(Collectors.toMap(PingCheck::getMonitorId, c -> c, (a, b) -> a));
        Map<Long, String> teams = teamNameMap();
        // IDOR (H2): yalnız görüntülenebilir takımların monitörleri (global admin → hepsi).
        List<PingMonitor> monitors = pingMonitorRepo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Map<String, AlertEvent> alarms = openAlarmsByDomain(
                monitors.stream().map(PingMonitor::getHost).collect(Collectors.toSet()),
                EscalationService.TYPE_PING_DOWN);
        List<Map<String, Object>> result = monitors.stream()
                .map(m -> enrichPing(m, latest.get(m.getId()), teams, alarms.get(m.getHost()))).toList();
        return ok(withDiagnoseFlag(session, result));
    }

    @PostMapping("/ping")
    public ResponseEntity<Map<String, Object>> createPing(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        if (blank(body.get("host"))) return badRequest("host zorunlu");
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim yönlendirmesi varsayılan dışında seçilemez — güncellemedeki
        // kuralla aynı (kayıtlı değer yerine yeni kaydın varsayılanı); kendi kapsamıyla oluşturanda hiçbir şey değişmez.
        guardSharedNotificationFields(session, teamId, body, new com.sitemonitor.model.PingMonitor());
        String host = ((String) body.get("host")).trim();
        requireValidPingHost(host);   // 2026-10-08: ad/IP biçimi, '-' ile başlayamaz → 400 fields.host
        if (pingMonitorRepo.existsDuplicate(host, teamId, null))
            return badRequest("Bu host bu takımda zaten izleniyor; mükerrer ping monitörü oluşturulamaz.");
        String now = ISO.format(Instant.now());
        PingMonitor m = new PingMonitor();
        m.setName((String) body.get("name"));
        m.setHost(host);
        String ipv = body.get("ipVersion") != null ? body.get("ipVersion").toString() : "auto";
        m.setIpVersion(Set.of("v4", "v6", "auto").contains(ipv) ? ipv : "auto");
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
        m.setTeamId(teamId);
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala: pasif kaynağın kopyası da pasif doğsun
        if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
        if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
        // Paket sayısı 1..10'a kırpılır (2026-10-08) — test ucu ve koşumla aynı aralık.
        if (body.get("packetCount")     != null) m.setPacketCount(PingCheckerService.clampPackets(((Number) body.get("packetCount")).intValue()));
        if (body.get("notifyEmail")   instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook")   instanceof Boolean b) m.setNotifyWebhook(b);
        if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
        if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
        if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
        if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
        applyPingSlowFields(m, body);
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        PingMonitor saved = pingMonitorRepo.save(m);
        auditService.recordAction("MONITOR_CREATE", session, "PING_MONITOR", String.valueOf(saved.getId()), saved.getName(), null);
        // İLK DEĞERLER: denetim create'te changes=null geçiyor (güvenlik kaydı "ne oldu"yu yazar);
        // ürün geçmişi "hangi değerlerle doğdu" sorusunu cevaplamak zorunda.
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.PING, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ActivityLogService.PING, saved.getId(), saved.getName(),
                saved.getHost(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        return ok(enrichPing(saved, null, teamNameMap(), null));
    }

    @PutMapping("/ping/{id}")
    public ResponseEntity<Map<String, Object>> updatePing(@PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400 (2026-09-18)
        java.util.Map<String, Object> _before = pingMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return pingMonitorRepo.findById(id).map(m -> {
            if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
            guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
            // Host doğrulaması (2026-10-08) — alarm kapatma gibi yan etkilerden ÖNCE. DEĞİŞMEYEN eski host biçim
            // kuralından muaf (eski kayıt düzenlenebilir kalır); '-' ile başlayan host ise her zaman 400 (koşumda zaten
            // çalıştırılmıyor).
            if (body.get("host") != null) {
                String reqHost = ((String) body.get("host")).trim();
                boolean unchanged = m.getHost() != null && reqHost.equals(m.getHost().trim());
                if (!unchanged || PingCheckerService.startsWithDash(reqHost)) requireValidPingHost(reqHost);
            }
            // Mükerrer guard: nihai host + takım ile (kendisi hariç) — host mutasyonu/alarm yan etkisinden ÖNCE.
            String intendedHost = body.get("host") != null ? ((String) body.get("host")).trim() : m.getHost();
            Long intendedTeam = body.containsKey("teamId") ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
            if (intendedHost != null && pingMonitorRepo.existsDuplicate(intendedHost, intendedTeam, id))
                return badRequest("Bu host bu takımda zaten izleniyor; mükerrer ping monitörü oluşturulamaz.");
            if (body.get("name")            != null) m.setName((String) body.get("name"));
            if (body.get("host")            != null) {
                String newHost = (String) body.get("host");
                if (m.getHost() != null && !m.getHost().equals(newHost)) {
                    // Host DEĞİŞTİ → eski host'un açık alarmını sessizce kapat. Aksi halde recovery yeni host
                    // ile arar, "domain=eskiHost" alarmı öksüz kalır ve asla resolve edilmez (BUG: takılı PING_DOWN).
                    escalationService.resolveOpenAlertsSilently(m.getHost(),
                            Set.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW),
                            "Sistem (host değişti)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
                }
                m.setHost(newHost);
            }
            if (body.get("ipVersion")       != null) { String v = body.get("ipVersion").toString(); m.setIpVersion(Set.of("v4","v6","auto").contains(v) ? v : "auto"); }
            if (body.containsKey("groupName"))       m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
            if (body.containsKey("tags")) m.setTags(blank(body.get("tags")) ? null : body.get("tags").toString().trim());
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));   // alarm seviyesi (2026-09-19)
            if (body.containsKey("teamId"))          m.setTeamId(resolveTeamChange(session, m.getTeamId(), body.get("teamId")));
            m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
            applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır (2026-09-27)
            closeAlertsOnPause(m.getActive(), body.get("active"), m.getHost(), Set.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW), ownerCtx(m.getId(), m.getTeamId(), null));
            if (body.get("active")          != null) m.setActive((Boolean) body.get("active"));
            if (body.get("notifyEmail")   instanceof Boolean b) m.setNotifyEmail(b);
            if (body.get("notifyWebhook")   instanceof Boolean b) m.setNotifyWebhook(b);
            if (body.get("intervalSeconds") != null) m.setIntervalSeconds(((Number) body.get("intervalSeconds")).intValue());
            if (body.get("timeoutMs") instanceof Number tmo) m.setTimeoutMs(clampTimeoutMs(tmo.intValue()));
            if (body.get("packetCount")     != null) m.setPacketCount(PingCheckerService.clampPackets(((Number) body.get("packetCount")).intValue()));
            if (body.get("confirmAttempts") != null)        m.setConfirmAttempts(clampAttempts(((Number) body.get("confirmAttempts")).intValue()));
            if (body.get("confirmIntervalSeconds") != null) m.setConfirmIntervalSeconds(clampInterval(((Number) body.get("confirmIntervalSeconds")).intValue()));
            if (body.get("recoveryChecks") != null)         m.setRecoveryChecks(clampRecovery(((Number) body.get("recoveryChecks")).intValue()));
            if (body.get("recoveryIntervalSeconds") != null) m.setRecoveryIntervalSeconds(clampInterval(((Number) body.get("recoveryIntervalSeconds")).intValue()));
            applyPingSlowFields(m, body);
            m.setUpdatedAt(ISO.format(Instant.now()));
            monitorHistory.stampUpdated(m, session);
            PingMonitor saved = pingMonitorRepo.save(m);
            if (baselineConfigService != null && _before != null && _before.get("host") != null
                    && !_before.get("host").toString().equals(saved.getHost()))   // host (taban çizgisi hedefi) değişti → eski örnekler karışmasın
                baselineConfigService.clearSamples(com.sitemonitor.service.baseline.BaselineTypes.PING, saved.getId());
            auditService.recordAction("MONITOR_UPDATE", session, "PING_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                    AuditDiff.diff(_before, AuditDiff.snapshot(saved, MON_FIELDS)));
            // Aynı before/after çifti geçmişe de gider — audit çağrısına DOKUNULMAZ.
            var changeRow = monitorHistory.record(MonitorHistoryService.PING, saved.getId(), saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MON_FIELDS), changeNote(body), session);
            noteConfigChanged(changeRow, ActivityLogService.PING, saved.getHost(), session);
            return ok(enrichPing(saved, pingCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id).orElse(null), teamNameMap(),
                    alertEventRepo.findOpenAlert(saved.getHost(), EscalationService.TYPE_PING_DOWN).orElse(null)));
        }).orElse(notFound("Ping monitor not found"));
    }

    @DeleteMapping("/ping/{id}")
    public ResponseEntity<Map<String, Object>> deletePing(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        // Silme ÖNCESİ durum: aşağıda active=false yapılıyor, sonra almak farkı kaybettirirdi.
        Map<String, Object> _before = pingMonitorRepo.findById(id).map(x -> AuditDiff.snapshot(x, MON_FIELDS)).orElse(null);
        return pingMonitorRepo.findById(id).map(m -> {
            if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
            // Silme kaynaklı kapanma: açık alarmı sessizce resolved'a geçir (çözüldü maili YOK).
            escalationService.resolveOpenAlertsSilently(m.getHost(),
                    Set.of(EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_PING_SLOW),
                    "Sistem (izleme silindi)", ownerCtx(m.getId(), m.getTeamId(), null));   // D-b1
            pingMonitorRepo.delete(m);   // hard delete — "Sil" listeden kaldırır ("Aktif" toggle ayrı)
            if (baselineConfigService != null)
                baselineConfigService.remove(com.sitemonitor.service.baseline.BaselineTypes.PING, id);   // taban çizgisi config + örnekler
            auditService.recordAction("MONITOR_DELETE", session, "PING_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            var lifecycleRow = monitorHistory.record(MonitorHistoryService.PING, m.getId(), m.getName(), m.getTeamId(),
                    MonitorHistoryService.DELETE, _before, AuditDiff.snapshot(m, MON_FIELDS), null, session);
            activityLog.recordLifecycle(ActivityLogService.PING, m.getId(), m.getName(),
                    m.getHost(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
            return ok(Map.of("deleted", true));
        }).orElse(notFound("Ping monitor not found"));
    }

    @GetMapping("/ping/{id}/history")
    public ResponseEntity<?> pingHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        PingMonitor mon = pingMonitorRepo.findById(id).orElse(null);
        if (mon == null) return notFound("Ping monitor not found");
        var src = new CheckHistoryService.Source<PingCheck>() {
            public org.springframework.data.domain.Page<PingCheck> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                return fail ? pingCheckRepo.findByMonitorIdAndUpFalseAndCheckedAtBetween(id, f, t, p)
                            : pingCheckRepo.findByMonitorIdAndCheckedAtBetween(id, f, t, p);
            }
            public long total(String f, String t) { return pingCheckRepo.countByMonitorIdAndCheckedAtBetween(id, f, t); }
            public long fail(String f, String t) { return pingCheckRepo.countByMonitorIdAndUpFalseAndCheckedAtBetween(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return true; }   // PF2 #10: sayfa sorgusu sayaçla aynı ölçüt — COUNT bir kez
            public List<Object[]> histogram(String f, String t, int len) { return pingCheckRepo.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return pingCheckRepo.historyBounds(id); }
        };
        return runHistory(session, mon.getTeamId(), src, "ping",
                mon.getHost(), Set.of(EscalationService.TYPE_PING_DOWN),
                from, to, days, status, page, size, format, "ping-history-" + id, List.of(
                new CsvColumn<>("checked_at", PingCheck::getCheckedAt),
                new CsvColumn<>("up", PingCheck::getUp),
                new CsvColumn<>("rtt_ms", PingCheck::getRttMs),
                new CsvColumn<>("packet_loss", PingCheck::getPacketLoss),
                new CsvColumn<>("error", PingCheck::getError)), response);
    }

    @PostMapping("/ping/{id}/check")
    public ResponseEntity<Map<String, Object>> triggerPing(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.trigger", "execute");
        return pingMonitorRepo.findById(id).map(m -> {
            ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
            if (hiddenResp != null) return hiddenResp;   // görünmeyen izleme: 404 (varlık sızmaz)
            if (!canExecuteTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini çalıştıramazsınız");
            Map<String, Object> r = pingChecker.check(m.getHost(), m.getIpVersion(),
                    m.getPacketCount() != null ? m.getPacketCount() : 4,
                    m.getTimeoutMs() != null ? m.getTimeoutMs() : 5000);
            PingCheck check = new PingCheck();
            check.setMonitorId(m.getId());
            check.setUp(Boolean.TRUE.equals(r.getOrDefault("up", false)));
            check.setRttMs(r.get("rtt_ms") instanceof Number n ? n.longValue() : null);
            check.setPacketLoss(r.get("packet_loss") instanceof Number n ? n.intValue() : null);
            check.setError((String) r.get("error"));
            check.setCheckedAt(ISO.format(Instant.now()));
            // Hata teşhisi (2026-10-05) — zamanlanmış turla AYNI kopyalama (SchedulerService.recheckPing)
            check.setFailureReason(com.sitemonitor.service.failure.CheckFailure.reasonOf(r));
            check.setFailureDetail(com.sitemonitor.service.failure.CheckFailure.detailOf(r));
            check.setManual(Boolean.TRUE);   // H paketi (2026-11-26, rapor B2): elle tetik erişilebilirliğe girmez
            PingCheck savedCheck = pingCheckRepo.save(check);
            activityLog.recordCheck(ActivityLogService.PING, m.getId(), m.getName(), m.getHost(), m.getTeamId(), true,
                    actor(session), r, ActivityLogService.refs(savedCheck != null ? savedCheck : check));
            auditService.recordAction("MONITOR_TRIGGER", session, "PING_MONITOR", String.valueOf(m.getId()), m.getName(), null);
            // ...ve ARDINDAN elle değerlendirme ASENKRON başlar (manual=true). 2026-09-29 ürün kararı: elle kontrol
            // ALARM AÇMAZ, eskalasyon / yeniden uyarı / fırtına tetiklemez — yalnız sağlıklı sonuç açık alarmı kapanış
            // kuralından geçirir. Toplu "Şimdi Kontrol Et" eskiden bu yolla teyit zinciri + alarm + kuruluş geneli fırtına
            // üretiyordu. Yeni alarm sonraki zamanlanmış turun normal teyit kurallarıyla açılır.
            schedulerService.evaluatePingNow(m, r);   // AYNI sonuç — ikinci kontrol/kayıt YOK
            return ok(enrichPing(m, check, teamNameMap(),
                    alertEventRepo.findOpenAlert(m.getHost(), EscalationService.TYPE_PING_DOWN).orElse(null)));
        }).orElse(notFound("Ping monitor not found"));
    }

    /**
     * Ping yavaşlık alanlarını gövdeden uygular — create ve update TEK yerden.
     *
     * <p>İki kopya olsaydı klasik sonuç: alan create'te işlenir, update'te unutulur; kullanıcı
     * değeri değiştirir, kaydeder, form eski değeri geri okur ("kaydedilmiyor" hatası).
     *
     * <p>Sınırlar burada: pencere 1–1440 dk (bir günden uzun taban çizgisi "şu an yavaş mı"
     * sorusunu cevaplamaz), sapma 1–1000%. Eşik 0 olsaydı her dalgalanma alarm olurdu.
     */
    private void applyPingSlowFields(PingMonitor m, Map<String, Object> body) {
        if (body.get("slowResponseEnabled") instanceof Boolean b) m.setSlowResponseEnabled(b);
        if (body.get("slowBaselineWindowMinutes") instanceof Number n)
            m.setSlowBaselineWindowMinutes(Math.max(1, Math.min(1440, n.intValue())));
        if (body.get("slowThresholdPercent") instanceof Number n)
            m.setSlowThresholdPercent(Math.max(1, Math.min(1000, n.intValue())));
    }

    private Map<String, Object> enrichPing(PingMonitor m, PingCheck latest, Map<Long, String> teams, AlertEvent openAlarm) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id",               m.getId());
        item.put("name",             m.getName());
        item.put("host",             m.getHost());
        item.put("ip_version",       m.getIpVersion());
        item.put("group_name",       m.getGroupName());
        item.put("tags",            m.getTags());
        item.put("alert_level",     com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("team_id",          m.getTeamId());
        item.put("notification_group_id",          m.getNotificationGroupId());
        item.put("noc_notify",            Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids",         com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("team_name",        m.getTeamId() != null ? teams.get(m.getTeamId()) : null);
        item.put("active",           m.getActive());
        item.put("notify_email",   m.getNotifyEmail());
        item.put("notify_webhook", m.getNotifyWebhook());
        item.put("interval_seconds", m.getIntervalSeconds());
        item.put("timeout_ms",       m.getTimeoutMs());
        item.put("packet_count",     m.getPacketCount());
        item.put("confirm_attempts",         m.getConfirmAttempts());
        item.put("confirm_interval_seconds", m.getConfirmIntervalSeconds());
        item.put("recovery_checks",           m.getRecoveryChecks());
        item.put("recovery_interval_seconds", m.getRecoveryIntervalSeconds());
        item.put("slow_response_enabled",        m.getSlowResponseEnabled());
        item.put("slow_baseline_window_minutes", m.getSlowBaselineWindowMinutes());
        item.put("slow_threshold_percent",       m.getSlowThresholdPercent());
        item.put("active_alarm",       openAlarm != null);
        item.put("alarm_level",        openAlarm != null ? openAlarm.getAlertLevel() : null);
        item.put("alarm_acknowledged", openAlarm != null ? openAlarm.getAcknowledged() : null);
        if (latest != null) {
            boolean up = Boolean.TRUE.equals(latest.getUp());
            boolean na = !up && latest.getError() != null && latest.getError().contains("ICMP bu ortamda");
            item.put("status",      up ? "up" : (na ? "na" : "down"));
            item.put("up",          latest.getUp());
            item.put("rtt_ms",      latest.getRttMs());
            item.put("packet_loss", latest.getPacketLoss());
            item.put("error",       latest.getError());
            item.put("checked_at",  latest.getCheckedAt());
        } else {
            item.put("status", "unknown");
            item.put("up", null); item.put("rtt_ms", null); item.put("packet_loss", null);
            item.put("error", null); item.put("checked_at", null);
        }
        return item;
    }

    private Map<Long, String> teamNameMap() {
        // 60s cache'li (CertificateService.teamNamesById) — her liste isteğinde teamRepo.findAll() yok.
        return certificateService.teamNamesById();
    }

    /** Açık (resolved=false) alarmları domain→AlertEvent map'ine indir (verilen tip için).
     *  Liste uçlarında toplu kart-alarm işareti için tek sorgu (N+1 yok). */
    private Map<String, AlertEvent> openAlarmsByDomain(java.util.Collection<String> domains, String alertType) {
        if (domains.isEmpty()) return Map.of();
        return alertEventRepo.findOpenByDomainIn(domains).stream()
                .filter(e -> alertType.equals(e.getAlertType()))
                .collect(Collectors.toMap(AlertEvent::getDomain, e -> e, (a, b) -> a));
    }

    /** DNS: açık (resolved=false) alarmları domain→AlertEvent (en YÜKSEK seviye) map'ine indir — tüm DNS tipleri.
     *  Bir domainde birden çok açık DNS alarmı olabilir (ör. SLOW+CHANGED); rozet için en severe olan seçilir. */
    private Map<String, AlertEvent> openDnsAlarmsByDomain(java.util.Collection<String> domains) {
        if (domains == null || domains.isEmpty()) return Map.of();
        return alertEventRepo.findOpenByDomainIn(domains).stream()
                .filter(e -> DNS_ALERT_TYPES.contains(e.getAlertType()))
                .collect(Collectors.toMap(AlertEvent::getDomain, e -> e, (a, b) -> sev(a) >= sev(b) ? a : b));
    }

    /** Tek domain için açık DNS alarmlarından en yüksek seviyeli (rozet/enrich için). */
    private AlertEvent openDnsAlarm(String domain) {
        if (domain == null) return null;
        return alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(domain, DNS_ALERT_TYPES).stream()
                .max(java.util.Comparator.comparingInt(MonitoringController::sev)).orElse(null);
    }

    private static int sev(AlertEvent e) {
        if (e == null || e.getAlertLevel() == null) return 0;
        return switch (e.getAlertLevel()) { case "CRITICAL" -> 3; case "HIGH" -> 2; case "WARNING" -> 1; default -> 0; };
    }

    // ── Nabız izleme (12. tür, 2026-11-26) ─────────────────────────────────────────────────────────────────────────
    //
    // PASİF tür: zamanlanmış işler SiteMonitor'e sinyal gönderir (HeartbeatPingController, /api/public/heartbeat); "Şimdi
    // kontrol et" YOK (tetik ucu yok — MonitorEndpointGateParityTest NO_TRIGGER). Karar liderin taramasındadır (HeartbeatSweep /
    // HeartbeatEvaluator); bu uçlar yalnız TANIMI yönetir. Anahtar YALNIZ oluşturma / yenileme yanıtında BİR KEZ döner
    // (Cache-Control: no-store) — saklanan yalnız SHA-256 özeti ve ipucudur; hiçbir satır, günlük, denetim kaydı anahtarı taşımaz.
    // Gövde dbquery gibi: ortak anahtarlar dbqBody ile camelCase'e çevrilir, türe özgü anahtarlar dbqVal ile önce snake_case,
    // yoksa camelCase okunur. Ad TÜM takımlarda tekildir (alarm anahtarı = ad; PostgreSQL ux_hbm_name_lower + 64 şeritli kilit).

    /** Tanım deposu — isteğe bağlı: @WebMvcTest dilimlerinde yoktur (uçlar o zaman 503 döner). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HeartbeatMonitorRepository heartbeatMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HeartbeatEventRepository heartbeatEventRepo;
    /** Reddedilen sinyal denemeleri (H1 A3) — isteğe bağlı: yoksa liste alanı yok, uç 503. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HeartbeatRejectionRepository heartbeatRejectionRepo;
    /** Yaşam döngüsü kancaları (vade önbelleğini sil / devamda yeniden kur) — hedefli UPDATE, karar vermez. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatLifecycle heartbeatLifecycle;
    /** Veritabanı saati (kurulma anı, anahtar damgası, değerlendirme "şimdi"si) — yoksa pod saati. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatClock heartbeatClock;
    /** Alım sessizliği koruması (yalnız liderde anlamlı) — liste zarfındaki {@code ingest_silent}. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatSweep heartbeatSweep;

    /** Değişiklik geçmişi / denetim farkı / geri yükleme alanları (sözleşme §2.7). Geri yükleme {@code keyHint}'i ATLAR. */
    private static final String[] HEARTBEAT_FIELDS = {
            "name", "active", "teamId", "groupName", "tags", "purpose",
            "scheduleMode", "intervalSeconds", "cronExpression", "windowsJson", "blackoutJson", "skipHolidays", "skipDatesJson",
            "graceSeconds", "maxRuntimeSeconds", "minRuntimeSeconds", "allowedSourcesJson",
            "alertLevel", "notifyEmail", "notifyWebhook", "notificationGroupId", "nocNotify", "nocGroupIds", "keyHint" };

    /** Alarm türleri (EscalationService sabitleri) — rozet, silme, duraklatma, yeniden anahtarlama. */
    private static final Set<String> HB_ALERT_TYPES = Set.copyOf(EscalationService.HEARTBEAT_ALERT_TYPES);
    /** Aktivite akışı türü (kalıcı). */
    static final String ACT_HEARTBEAT = ActivityLogService.HEARTBEAT;
    static final int HB_NAME_MAX = 200, HB_PURPOSE_MAX = 2000, HB_SOURCES_MAX = 20, HB_SOURCES_RAW_MAX = 4000;
    /** Anahtar yenilemede eski anahtarın geçerli kalacağı süre seçenekleri (dk). */
    static final List<Integer> HB_OVERLAP_MINUTES = List.of(0, 60, 1440);
    /** Zamanlama hata alanları (kodlu zamanlama hatası yalnız bunlardan oluşuyorsa yanıt kodu o kod olur). */
    private static final Set<String> HB_SCHEDULE_FIELDS = Set.of("schedule", "schedule_mode", "interval_seconds",
            "cron_expression", "windows", "blackouts", "skip_dates");

    private HeartbeatMonitorRepository hbRepo() {
        if (heartbeatMonitorRepo == null) throw hbUnavailable();
        return heartbeatMonitorRepo;
    }

    private HeartbeatEventRepository hbEventRepo() {
        if (heartbeatEventRepo == null) throw hbUnavailable();
        return heartbeatEventRepo;
    }

    private static DbQueryApiException hbUnavailable() {
        return new DbQueryApiException(503, "HEARTBEAT_UNAVAILABLE", com.sitemonitor.util.Msg.t(
                "Nabız izleme bu sunucuda hazır değil; birkaç dakika sonra yeniden deneyin.",
                "Heartbeat monitoring isn't ready on this server; try again in a few minutes."));
    }

    private ResponseEntity<Map<String, Object>> hbNotFound() {
        return notFound(com.sitemonitor.util.Msg.t("Nabız izlemesi bulunamadı.", "Heartbeat monitor not found."));
    }

    static DbQueryApiException hbDuplicateName() {
        return DbQueryApiException.conflict("DUPLICATE_RECORD", "name", com.sitemonitor.util.Msg.t(
                "Bu ad başka bir nabız izlemesinde kullanılıyor — alarmlar adla eşlendiği için ad tüm takımlarda tekil olmalı.",
                "This name is already used by another heartbeat monitor — alarms are matched by name, so the name must be unique across all teams."), null);
    }

    static DbQueryApiException hbKeyOwnTeam() {
        return new DbQueryApiException(403, "HEARTBEAT_KEY_OWN_TEAM", com.sitemonitor.util.Msg.t(
                "Sinyal anahtarını yalnız izlemenin kendi takımı oluşturabilir, yenileyebilir ya da eski anahtarı kapatabilir — "
                        + "takım erişim paylaşımı ve 7/24 bunu açmaz.",
                "Only the monitor's own team can create or rotate the signal key or end the previous key — team access sharing "
                        + "and 24/7 don't allow it."));
    }

    static DbQueryApiException hbKeyChanged(String currentHint) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("key_hint", currentHint);
        return DbQueryApiException.conflict("HEARTBEAT_KEY_CHANGED", null, com.sitemonitor.util.Msg.t(
                "Anahtar siz pencereyi açtıktan sonra başka biri tarafından değiştirildi · Yeni anahtar üretilmedi · Sayfayı "
                        + "yenileyip güncel anahtarı görün, gerekirse yeniden deneyin.",
                "The key was changed by someone else after you opened the dialog · No new key was created · Reload to see the "
                        + "current key and try again if needed."), extra);
    }

    /** Veritabanı saati (ms); okunamazsa pod saati. */
    private long hbNowMs() {
        try {
            if (heartbeatClock != null) return heartbeatClock.nowMs();
        } catch (RuntimeException e) {
            log.debug("Nabız saati okunamadı, pod saati kullanılıyor: {}", e.getClass().getSimpleName());
        }
        return System.currentTimeMillis();
    }

    private static String hbIso(Long ms) {
        return ms == null ? null : ISO.format(Instant.ofEpochMilli(ms));
    }

    /** Anahtarı üreten / yenileyen kişinin görünen adı (yoksa kullanıcı adı) — denetim değil, künye. */
    private static String hbActorName(HttpSession session) {
        Object d = session == null ? null : session.getAttribute("displayName");
        if (d != null && !d.toString().isBlank()) return d.toString();
        return actor(session);
    }

    /** Sinyal adresi: {@code site.monitor.app.base-url} tanımlıysa tam adres, değilse yalnız yol. */
    private String hbPingUrl(String publicId) {
        if (publicId == null) return null;
        String path = com.sitemonitor.controller.HeartbeatPingController.PATH + "/" + publicId;
        String base = null;
        try {
            base = appSettings.getString("site.monitor.app.base-url", "");
        } catch (RuntimeException e) {
            base = null;
        }
        if (base == null || base.isBlank()) return path;
        String b = base.trim();
        int end = b.length();
        while (end > 0 && b.charAt(end - 1) == '/') end--;
        return b.substring(0, end) + path;
    }

    /**
     * Alım sessizliği (liste zarfı): yalnız TAZE karar bilinir (koruma tarama liderinin belleğinde; takipçide ya da duran turda
     * karar bayattır). Bilinmiyorsa {@code null} — alanlar yazılmaz (bilinmiyor ≠ "sessiz değil").
     */
    private com.sitemonitor.service.heartbeat.HeartbeatSweep.IngestSilence hbIngestSilence() {
        if (heartbeatSweep == null) return null;
        try {
            com.sitemonitor.service.heartbeat.HeartbeatSweep.IngestSilence s = heartbeatSweep.ingestSilence();
            return s != null && s.fresh() ? s : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Saklı izinli kaynaklar (JSON dizi) → liste; bozuk kolon boş liste. */
    private static List<String> hbSourcesList(String json) {
        List<String> out = new ArrayList<>();
        for (Object o : dbqJsonList(json)) if (o != null && !o.toString().isBlank()) out.add(o.toString());
        return out;
    }

    /**
     * Gövdedeki izinli kaynaklar (dizi ya da virgül / boşlukla ayrılmış metin) → kanonik liste (alarm akışının kuralı:
     * IPv4 / IPv6 / CIDR, alan adı asla). Geçersiz öğe {@code allowed_sources[N]} alan hatası; 20'den çok öğe
     * {@code allowed_sources}. Hata varsa {@code null}.
     */
    static List<String> hbParseSources(Object raw, Map<String, String> errs) {
        List<String> parts = new ArrayList<>();
        if (raw == null) return new ArrayList<>();
        if (raw instanceof java.util.Collection<?> c) {
            if (c.size() > HB_SOURCES_MAX * 10) {
                errs.put("allowed_sources", hbSourcesTooMany());
                return null;
            }
            for (Object o : c) parts.add(o == null ? "" : o.toString());
        } else {
            String s = raw.toString();
            if (s.length() > HB_SOURCES_RAW_MAX) {
                errs.put("allowed_sources", hbSourcesTooMany());
                return null;
            }
            for (String p : s.split("[,;\\s]+")) parts.add(p);
        }
        List<String> out = new ArrayList<>();
        boolean bad = false;
        for (int i = 0; i < parts.size(); i++) {
            String t = parts.get(i) == null ? "" : parts.get(i).trim();
            if (t.isEmpty()) continue;
            String norm = t.length() > 64 ? null : com.sitemonitor.service.alarmfeed.IpAllowList.normalizeEntry(t);
            if (norm == null) {
                bad = true;
                errs.putIfAbsent("allowed_sources[" + i + "]", com.sitemonitor.util.Msg.t(
                        "Geçersiz kaynak · Yalnız IPv4 / IPv6 adresi ya da ağ aralığı (ör. 10.0.0.0/24) yazılabilir, alan adı kabul "
                                + "edilmez · Adresi düzeltin ya da satırı silin.",
                        "Invalid source · Only an IPv4 / IPv6 address or a network range (e.g. 10.0.0.0/24) is allowed, a host name "
                                + "is not · Fix the address or remove the line."));
            } else if (!out.contains(norm)) {
                out.add(norm);
            }
        }
        if (out.size() > HB_SOURCES_MAX) {
            errs.put("allowed_sources", hbSourcesTooMany());
            return null;
        }
        return bad ? null : out;
    }

    private static String hbSourcesTooMany() {
        return com.sitemonitor.util.Msg.t(
                "En çok " + HB_SOURCES_MAX + " adres ya da ağ aralığı girilebilir · Birden çok sunucu için ortak bir ağ aralığı (CIDR) "
                        + "yazın.",
                "At most " + HB_SOURCES_MAX + " addresses or network ranges can be entered · For several servers write a common "
                        + "network range (CIDR).");
    }

    private static String hbSourcesJson(List<String> sources) {
        if (sources == null || sources.isEmpty()) return null;
        try {
            return SCRIPTED_MAPPER.writeValueAsString(sources);
        } catch (Exception e) {
            return null;
        }
    }

    /** Etiket: dize (sözleşme sapması 1 — öteki on bir tür gibi) ya da liste (virgülle birleştirilir); boş → null. */
    private static String hbTags(Object raw) {
        if (raw == null) return null;
        String s;
        if (raw instanceof java.util.Collection<?> c) {
            List<String> parts = new ArrayList<>();
            for (Object o : c) if (o != null && !o.toString().isBlank()) parts.add(o.toString().trim());
            s = String.join(",", parts);
        } else {
            s = raw.toString().trim();
        }
        return s.isEmpty() ? null : s;
    }

    /**
     * Türe özgü alanlar (zamanlama hariç) — yalnız gövdede GELEN anahtar yazılır (oluşturmada eksik = varsayılan). Hatalar
     * {@code errs}'e (yan etkiden ÖNCE topluca fırlatılır). Bildirim grubu / 7/24 burada DEĞİL (takım kesinleşince uygulanır).
     */
    private void hbApplyFields(HeartbeatMonitor m, Map<String, Object> body, boolean create, Map<String, String> errs) {
        if (create || body.containsKey("name")) {
            Object v = body.get("name");
            String s = v == null ? null : v.toString().trim();
            if (s == null || s.isEmpty()) {
                errs.put("name", com.sitemonitor.util.Msg.t("İzlemeye bir ad verin — alarm ve posta bu adla anılır.",
                        "Give the monitor a name — alarms and mails use this name."));
            } else if (s.length() > HB_NAME_MAX) {
                errs.put("name", com.sitemonitor.util.Msg.t("Ad en çok " + HB_NAME_MAX + " karakter olabilir.",
                        "The name can be at most " + HB_NAME_MAX + " characters."));
            } else if (dbqHasControl(s)) {
                errs.put("name", com.sitemonitor.util.Msg.t("Ad satır sonu ya da denetim karakteri içeremez.",
                        "The name can't contain line breaks or control characters."));
            } else {
                m.setName(s);
            }
        }
        if (body.containsKey("tags")) m.setTags(hbTags(body.get("tags")));
        if (dbqHas(body, "purpose")) {
            Object v = dbqVal(body, "purpose");
            String s = v == null ? null : v.toString().trim();
            if (s != null && s.length() > HB_PURPOSE_MAX) {
                errs.put("purpose", com.sitemonitor.util.Msg.t("Amaç en çok " + HB_PURPOSE_MAX + " karakter olabilir.",
                        "The purpose can be at most " + HB_PURPOSE_MAX + " characters."));
            } else {
                m.setPurpose(s == null || s.isEmpty() ? null : s);
            }
        }
        if (dbqHas(body, "grace_seconds")) {
            Integer g = dbqInt(dbqVal(body, "grace_seconds"));
            if (g == null || g < HeartbeatMonitor.MIN_GRACE_SECONDS || g > HeartbeatMonitor.MAX_GRACE_SECONDS) {
                errs.put("grace_seconds", com.sitemonitor.util.Msg.t(
                        "Tolerans " + HeartbeatMonitor.MIN_GRACE_SECONDS + " saniye ile 24 saat arasında olmalı · Tolerans, beklenen "
                                + "andan sonra sinyalin gecikebileceği süredir · Bu sınırlar içinde bir değer seçin.",
                        "The grace period must be between " + HeartbeatMonitor.MIN_GRACE_SECONDS + " seconds and 24 hours · It is how "
                                + "late a signal may arrive after the expected time · Choose a value within these limits."));
            } else {
                m.setGraceSeconds(g);
            }
        }
        if (dbqHas(body, "max_runtime_seconds")) {
            Object v = dbqVal(body, "max_runtime_seconds");
            Integer r = dbqInt(v);
            if (r == null) {
                m.setMaxRuntimeSeconds(null);
            } else if (r < HeartbeatMonitor.MIN_RUNTIME_SECONDS || r > HeartbeatMonitor.MAX_RUNTIME_SECONDS) {
                errs.put("max_runtime_seconds", com.sitemonitor.util.Msg.t(
                        "En uzun çalışma süresi 60 saniye ile 24 saat arasında olmalı (boş = denetlenmez) · İş bu süreyi aşarsa "
                                + "\"süresini aştı\" alarmı açılır · Bu sınırlar içinde bir değer seçin ya da alanı boş bırakın.",
                        "The maximum run time must be between 60 seconds and 24 hours (empty = not checked) · If the job runs "
                                + "longer, an overrun alarm opens · Choose a value within these limits or leave the field empty."));
            } else {
                m.setMaxRuntimeSeconds(r);
            }
        }
        // "Çok kısa bitti" eşiği (2026-12-25, varsayılan kapalı = boş): yalnız eşleşen START ile süre bilinince uygulanır.
        if (dbqHas(body, "min_runtime_seconds")) {
            Integer r = dbqInt(dbqVal(body, "min_runtime_seconds"));
            if (r == null) {
                m.setMinRuntimeSeconds(null);
            } else if (r < HeartbeatMonitor.MIN_SHORT_RUN_SECONDS || r > HeartbeatMonitor.MAX_SHORT_RUN_SECONDS) {
                errs.put("min_runtime_seconds", com.sitemonitor.util.Msg.t(
                        "En kısa çalışma süresi 1 saniye ile 24 saat arasında olmalı (boş = denetlenmez) · İş daha kısa sürede "
                                + "\"başarılı\" derse sonuç başarısız sayılır · Bu sınırlar içinde bir değer seçin ya da alanı boş bırakın.",
                        "The minimum run time must be between 1 second and 24 hours (empty = not checked) · If the job reports "
                                + "success sooner, the result counts as failed · Choose a value within these limits or leave the field empty."));
            } else {
                m.setMinRuntimeSeconds(r);
            }
        }
        if ((dbqHas(body, "min_runtime_seconds") || dbqHas(body, "max_runtime_seconds"))
                && !errs.containsKey("min_runtime_seconds") && !errs.containsKey("max_runtime_seconds")
                && m.getMinRuntimeSeconds() != null && m.getMaxRuntimeSeconds() != null
                && m.getMinRuntimeSeconds() >= m.getMaxRuntimeSeconds()) {
            errs.put("min_runtime_seconds", com.sitemonitor.util.Msg.t(
                    "En kısa çalışma süresi en uzun çalışma süresinden küçük olmalı · Yoksa her çalışma ya \"çok kısa\" ya "
                            + "\"süresini aştı\" sayılır · Daha küçük bir değer girin ya da en uzun süreyi artırın.",
                    "The minimum run time must be shorter than the maximum run time · Otherwise every run would be either "
                            + "\"too short\" or \"overrun\" · Enter a smaller value or raise the maximum."));
        }
        if (dbqHas(body, "allowed_sources")) {
            List<String> sources = hbParseSources(dbqVal(body, "allowed_sources"), errs);
            if (sources != null) m.setAllowedSourcesJson(hbSourcesJson(sources));
        }
        if (body.containsKey("alertLevel")) m.setAlertLevel(com.sitemonitor.model.MonitorAlertPrefs.normalize(body.get("alertLevel")));
        if (body.get("notifyEmail") instanceof Boolean b) m.setNotifyEmail(b);
        if (body.get("notifyWebhook") instanceof Boolean b) m.setNotifyWebhook(b);
    }

    /** Zamanlama çözümü: tanım (null = gövdede zamanlama yok) + kodlu zamanlama hatasının kodu. */
    private record HbSched(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, String code) {}

    /**
     * Gövdedeki zamanlama — oluşturmada her zaman (eksik = varsayılan 1 sa aralık), güncellemede yalnız zamanlama anahtarı ya da
     * aralık geldiyse. Saklı planın AYNISI yeniden doğrulanmaz ({@code samePlan}, L1). Düz aralık türün sınırlarıyla (60 sn – 7 gün)
     * BURADA denetlenir — {@code ScriptedSchedule.validate} düz aralığı denetlemez (eski kayıtlar için), nabızda ise aralık
     * beklenen sinyal sıklığının ta kendisidir.
     */
    private HbSched hbSchedule(Map<String, Object> body, HeartbeatMonitor current, boolean create, Map<String, String> errs) {
        boolean intervalSent = body.get("intervalSeconds") != null || body.get("interval_seconds") != null;
        if (!create && !com.sitemonitor.service.ScriptedSchedule.present(body) && !intervalSent) return new HbSched(null, null);
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec;
        try {
            spec = com.sitemonitor.service.ScriptedSchedule.fromBody(body, current, com.sitemonitor.service.ScriptedSchedule.Kind.HEARTBEAT);
        } catch (RuntimeException e) {
            errs.putIfAbsent("schedule", com.sitemonitor.util.Msg.t("Zamanlama okunamadı · Alanları gözden geçirin.",
                    "The schedule couldn't be read · Review the fields."));
            return new HbSched(null, null);
        }
        if (current != null && com.sitemonitor.service.ScriptedSchedule.samePlan(spec,
                com.sitemonitor.service.heartbeat.HeartbeatSchedule.specOf(current))) return new HbSched(spec, null);
        boolean cron = com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(String.valueOf(spec.mode()));
        if (!cron) {
            Integer iv = spec.intervalSeconds();
            if (iv == null || iv < HeartbeatMonitor.MIN_INTERVAL_SECONDS || iv > HeartbeatMonitor.MAX_INTERVAL_SECONDS) {
                errs.putIfAbsent("interval_seconds", com.sitemonitor.util.Msg.t(
                        "Beklenen sinyal aralığı " + HeartbeatMonitor.MIN_INTERVAL_SECONDS + " saniye ile 7 gün arasında olmalı · Daha "
                                + "kısa aralık dakikadan sık çalışan işler içindir; bunlar için nabız uygun değildir · Aralığı bu sınırlar "
                                + "içinde seçin.",
                        "The expected signal interval must be between " + HeartbeatMonitor.MIN_INTERVAL_SECONDS + " seconds and 7 days · "
                                + "A shorter interval is for jobs that run more often than every minute; heartbeat monitoring does not "
                                + "suit them · Choose an interval within these limits."));
            }
        }
        String code = null;
        List<com.sitemonitor.service.ScriptedSchedule.FieldError> problems = com.sitemonitor.service.ScriptedSchedule.validate(
                spec, Instant.now(), scriptedHolidays(), com.sitemonitor.service.ScriptedSchedule.Kind.HEARTBEAT);
        for (com.sitemonitor.service.ScriptedSchedule.FieldError fe : problems == null
                ? List.<com.sitemonitor.service.ScriptedSchedule.FieldError>of() : problems) {
            errs.putIfAbsent(fe.field() == null ? "schedule" : fe.field(), fe.message());
            if (code == null && com.sitemonitor.service.ScriptedSchedule.CODED.contains(fe.code())) code = fe.code();
        }
        return new HbSched(spec, code);
    }

    /** Alan hataları → 400 (kodlu zamanlama hatası yalnız zamanlama alanlarındaysa o kod, aksi VALIDATION_FAILED). */
    private static void hbThrow(Map<String, String> errs, String scheduleCode) {
        if (errs.isEmpty()) return;
        String code;
        String message;
        if (scheduleCode != null && HB_SCHEDULE_FIELDS.containsAll(errs.keySet())) {
            code = scheduleCode;
            message = errs.values().iterator().next();
        } else if (errs.size() == 1) {
            code = "VALIDATION_FAILED";
            message = errs.values().iterator().next();
        } else {
            code = "VALIDATION_FAILED";
            message = com.sitemonitor.util.Msg.t("İzleme kaydedilemedi: işaretli alanları düzeltin.",
                    "The monitor couldn't be saved: fix the marked fields.");
        }
        throw new DbQueryApiException(400, code, message, errs, null);
    }

    /** Tanımı izlemeye yazar (düz aralık: kolonlar null + aralık; planlı: kolonlar + ETKİN aralık; aynı CRON planı korunur). */
    private void hbApplySchedule(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, HeartbeatMonitor m, HeartbeatMonitor stored) {
        if (spec == null || m == null) return;
        com.sitemonitor.service.ScriptedSchedule.apply(spec, m, Instant.now(), scriptedHolidays(), stored);
    }

    /** Zamanlama alanlarının kopyası (plan / vade önbelleği sıfırlama kararı + aynı CRON planında saklı etkin aralık). */
    private static HeartbeatMonitor hbScheduleCopy(HeartbeatMonitor m) {
        HeartbeatMonitor c = new HeartbeatMonitor();
        c.setScheduleMode(m.getScheduleMode());
        c.setIntervalSeconds(m.getIntervalSeconds());
        c.setCronExpression(m.getCronExpression());
        c.setWindowsJson(m.getWindowsJson());
        c.setBlackoutJson(m.getBlackoutJson());
        c.setSkipHolidays(m.getSkipHolidays());
        c.setSkipDatesJson(m.getSkipDatesJson());
        c.setGraceSeconds(m.getGraceSeconds());
        return c;
    }

    /** Beklenen anı etkileyen tanım değişti mi (zamanlama ya da tolerans — tolerans erken sinyal penceresini de belirler). */
    private static boolean hbPlanChanged(HeartbeatMonitor before, HeartbeatMonitor after) {
        return !com.sitemonitor.service.ScriptedSchedule.sameSchedule(before, after)
                || !Objects.equals(before.getGraceSeconds(), after.getGraceSeconds());
    }

    private void hbScheduleChanged(Long id) {
        if (heartbeatLifecycle != null && id != null) heartbeatLifecycle.scheduleChanged(id);
    }

    private void hbActiveChanged(Long id, boolean active) {
        if (heartbeatLifecycle != null && id != null) heartbeatLifecycle.activeChanged(id, active);
    }

    /** Ad kilidi şeritleri (pod içi yarış; pod'lar arası yarışı PostgreSQL'de {@code ux_hbm_name_lower} keser). */
    private static final Object[] HB_NAME_LOCKS = new Object[64];
    static {
        for (int i = 0; i < HB_NAME_LOCKS.length; i++) HB_NAME_LOCKS[i] = new Object();
    }

    /** Ad tekilliğinin KESİN kararı + kayıt (dbqUniqueSave'in aynısı): ad değişmiyorsa denetim yok. */
    private <T> T hbUniqueSave(String name, Long excludeId, boolean checkName, java.util.function.Supplier<T> save) {
        if (!checkName || name == null) return hbTranslateNameViolation(save);
        String key = name.trim().toLowerCase(java.util.Locale.ROOT);
        synchronized (HB_NAME_LOCKS[Math.floorMod(key.hashCode(), HB_NAME_LOCKS.length)]) {
            if (hbRepo().existsDuplicateName(name, excludeId)) throw hbDuplicateName();
            return hbTranslateNameViolation(save);
        }
    }

    private static <T> T hbTranslateNameViolation(java.util.function.Supplier<T> save) {
        try {
            return save.get();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (hbNameViolation(e)) throw hbDuplicateName();
            throw e;
        }
    }

    /**
     * Ad tekil indeksi ihlali mi ({@code ux_hbm_name_lower}; ya da SQLSTATE 23505 ve iletide genel kimlik indeksi
     * {@code ux_hbm_public_id} geçmiyorsa — o 131 bitlik rastgele değerin çakışmasıdır, ad değil). Zincir sınırlı yürünür.
     */
    static boolean hbNameViolation(Throwable t) {
        boolean unique = false;
        Throwable c = t;
        for (int guard = 0; c != null && guard < com.sitemonitor.util.CauseChain.MAX_DEPTH; guard++, c = c.getCause()) {
            String msg = c.getMessage() == null ? "" : c.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (msg.contains(com.sitemonitor.service.heartbeat.HeartbeatMonitorSchemaPatch.NAME_INDEX)) return true;
            if (msg.contains("public_id")) return false;
            if (c instanceof org.hibernate.exception.ConstraintViolationException cv) {
                String n = cv.getConstraintName() == null ? "" : cv.getConstraintName().toLowerCase(java.util.Locale.ROOT);
                if (n.contains(com.sitemonitor.service.heartbeat.HeartbeatMonitorSchemaPatch.NAME_INDEX)) return true;
                if (n.contains("public_id")) return false;
                if ("23505".equals(cv.getSQLState())) unique = true;
            }
            if (c instanceof org.springframework.dao.DuplicateKeyException) unique = true;
            if (c instanceof java.sql.SQLException se && "23505".equals(se.getSQLState())) unique = true;
        }
        return unique;
    }

    /** Yeni genel kimlik ({@code hb_} + 22 karakter, gizli değil) — çakışma 131 bitte pratikte yok; yine de denenir. */
    private static String hbNewPublicId(HeartbeatMonitorRepository repo) {
        String id = com.sitemonitor.service.heartbeat.HeartbeatKeys.newPublicId();
        for (int i = 0; i < 4; i++) {
            try {
                if (!repo.existsByPublicId(id)) return id;
            } catch (RuntimeException e) {
                return id;   // okunamadı: tekil indeks son sözü söyler
            }
            id = com.sitemonitor.service.heartbeat.HeartbeatKeys.newPublicId();
        }
        return id;
    }

    /**
     * Paylaşımla (team access grant) yazana KİLİTLİ izinli kaynaklar (güvenlik alanı, §2.7): kayıtlı değerle aynıysa gövdeden
     * düşer (tam yük gönderen form), farklıysa 403. Kendi kapsamıyla yazanda hiçbir şey değişmez.
     */
    void guardSharedHeartbeatSources(HttpSession session, Long teamId, Map<String, Object> body, HeartbeatMonitor m) {
        if (body == null || m == null || SessionScope.canOperateTeamOwn(session, teamId)) return;
        if (!dbqHas(body, "allowed_sources")) return;
        Map<String, String> ignored = new LinkedHashMap<>();
        List<String> sent = hbParseSources(dbqVal(body, "allowed_sources"), ignored);
        List<String> stored = hbSourcesList(m.getAllowedSourcesJson());
        if (sent == null || !new java.util.TreeSet<>(sent).equals(new java.util.TreeSet<>(stored))) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Takım erişim paylaşımıyla nabız izlemesinin izinli kaynakları değiştirilemez — bu bir güvenlik ayarıdır; "
                            + "izlemenin takımı değiştirebilir.",
                    "The allowed sources of a heartbeat monitor can't be changed through team access sharing — it is a security "
                            + "setting; the monitor's team can change it."));
        }
        body.remove("allowed_sources");
        body.remove("allowedSources");
    }

    /** İzleme → açık HEARTBEAT_* alarmları (tek sorgu; ad tüm takımlarda tekil, sahiplik bağlamdan). */
    private Map<Long, List<AlertEvent>> openHeartbeatAlarms(List<HeartbeatMonitor> monitors) {
        Set<String> names = monitors.stream().map(HeartbeatMonitor::getName).filter(Objects::nonNull).collect(Collectors.toSet());
        if (names.isEmpty()) return Map.of();
        List<AlertEvent> open;
        try {
            open = alertEventRepo.findOpenByDomainIn(names).stream().filter(e -> HB_ALERT_TYPES.contains(e.getAlertType())).toList();
        } catch (RuntimeException e) {
            log.warn("Nabız izlemesi açık alarmları okunamadı: {}", e.getClass().getSimpleName());
            return Map.of();
        }
        if (open.isEmpty()) return Map.of();
        Map<Long, List<AlertEvent>> out = new HashMap<>();
        for (HeartbeatMonitor m : monitors) {
            Map<String, Object> owner = ownerCtx(m.getId(), m.getTeamId(), null);
            List<AlertEvent> mine = open.stream()
                    .filter(a -> m.getName() != null && m.getName().equals(a.getDomain()) && EscalationService.closableBy(a, owner))
                    .toList();
            if (!mine.isEmpty()) out.put(m.getId(), mine);
        }
        return out;
    }

    /** Ad değişti: bu izlemenin açık alarmları yeni ada taşınır (sahiplik: EscalationService.closableBy). */
    private void rekeyHeartbeatAlarms(HeartbeatMonitor m, String oldName) {
        Map<String, Object> owner = ownerCtx(m.getId(), m.getTeamId(), null);
        for (String t : HB_ALERT_TYPES) {
            for (AlertEvent a : alertEventRepo.findOpenAlerts(oldName, t)) {
                if (!EscalationService.closableBy(a, owner)) continue;
                rekeyOpenAlarm(a, m.getName());
            }
        }
    }

    /**
     * Liste satırı (tel sözleşmesi §3). Durum / sorunlar / beklenen an değerlendiriciden ({@code HeartbeatEvaluator}) — alarm
     * kararıyla AYNI kural; {@code due_ms} önbelleği OKUNMAZ. Varlık asla doğrudan serileştirilmez (anahtar özeti sızmasın).
     */
    Map<String, Object> enrichHeartbeat(HeartbeatMonitor m, Map<Long, String> teams, List<AlertEvent> open, long nowMs,
                                        Set<java.time.LocalDate> holidays) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", m.getId());
        item.put("name", m.getName());
        item.put("active", Boolean.TRUE.equals(m.getActive()));
        item.put("team_id", m.getTeamId());
        item.put("team_name", m.getTeamId() == null || teams == null ? null : teams.get(m.getTeamId()));
        item.put("group_name", m.getGroupName());
        item.put("tags", m.getTags());
        item.put("purpose", m.getPurpose());
        item.putAll(com.sitemonitor.service.ScriptedSchedule.api(m));
        int grace = m.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : m.getGraceSeconds();
        item.put("grace_seconds", grace);
        item.put("max_runtime_seconds", m.getMaxRuntimeSeconds());
        item.put("min_runtime_seconds", m.getMinRuntimeSeconds());
        item.put("allowed_sources", hbSourcesList(m.getAllowedSourcesJson()));
        item.put("public_id", m.getPublicId());
        item.put("ping_url", hbPingUrl(m.getPublicId()));
        item.put("has_key", m.getKeyHash() != null);
        item.put("key_hint", m.getKeyHint());
        // Anahtar yeniden görüntülenebilir mi (2026-12-25): şifreli kopya var. Bu sürümden önce üretilen anahtarın kopyası yok —
        // bir kez yenilenince görüntülenebilir. Kopyanın KENDİSİ hiçbir yanıtta yok (@JsonIgnore, yalnız …/key/reveal çözer).
        item.put("key_viewable", m.getKeyHash() != null && m.getKeyEnc() != null && !m.getKeyEnc().isBlank());
        item.put("key_created_at", m.getKeyCreatedAt());
        item.put("key_created_by_name", m.getKeyCreatedByName());
        Long prevExp = m.getPrevKeyExpiresMs();
        item.put("prev_key_expires_at", m.getPrevKeyHash() != null && prevExp != null && prevExp > nowMs ? hbIso(prevExp) : null);
        com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict v;
        try {
            v = com.sitemonitor.service.heartbeat.HeartbeatEvaluator.evaluate(
                    com.sitemonitor.service.heartbeat.HeartbeatEvaluator.of(m), nowMs, holidays == null ? Set.of() : holidays);
        } catch (RuntimeException e) {
            v = null;   // bozuk tanım: durum bilinmiyor (asla UP değil)
        }
        item.put("state", v == null ? null : v.state());
        item.put("problems", v == null ? List.of() : v.problems());
        item.put("expectation", v != null && v.expectation());
        item.put("last_signal", m.getLastSignal());
        item.put("last_ping_at", hbIso(m.getLastPingMs()));
        item.put("last_success_at", hbIso(m.getLastSuccessMs()));
        item.put("last_success_late", Boolean.TRUE.equals(m.getLastSuccessLate()));
        item.put("last_fail_at", hbIso(m.getLastFailMs()));
        item.put("last_start_at", hbIso(m.getLastStartMs()));
        item.put("run_open", v != null && v.runOpen());
        item.put("last_run_ms", m.getLastRunMs());
        item.put("last_exit_code", m.getLastExitCode());
        item.put("last_message", m.getLastMessage());
        item.put("last_source_ip", m.getLastSourceIp());
        item.put("next_expected_at", v == null ? null : hbIso(v.dueMs()));
        item.put("deadline_at", v == null ? null : hbIso(v.deadlineMs()));
        item.put("late_since", v == null ? null : hbIso(v.lateSinceMs()));
        item.put("missed_periods", v == null ? 0 : v.missedPeriods());
        List<AlertEvent> alarms = open == null ? List.of() : open;
        item.put("open_alerts", alarms.size());
        item.put("open_alert_level", alarms.stream().max(java.util.Comparator.comparingInt(MonitoringController::sev))
                .map(AlertEvent::getAlertLevel).orElse(null));
        item.put("alert_level", com.sitemonitor.model.MonitorAlertPrefs.effectiveLevel(m.getAlertLevel()));
        item.put("notify_email", m.getNotifyEmail());
        item.put("notify_webhook", m.getNotifyWebhook());
        item.put("notification_group_id", m.getNotificationGroupId());
        item.put("noc_notify", Boolean.TRUE.equals(m.getNocNotify()));   // 7/24 (null = kapalı)
        item.put("noc_group_ids", com.sitemonitor.service.noc.NocGroupIds.parse(m.getNocGroupIds()));
        item.put("created_at", m.getCreatedAt());
        item.put("created_by_name", m.getCreatedByName());
        item.put("updated_at", m.getUpdatedAt());
        item.put("updated_by_name", m.getUpdatedByName());
        return item;
    }

    /**
     * Satır bayrakları: ortak üç bayrak ({@code withCheckFlag}) + {@code can_check} HER ZAMAN false (pasif tür, tetik yok) +
     * {@code can_rotate_key} = anahtar ucunun kapısı ({@code monitoring.crud/edit} + KENDİ kapsam — paylaşım / 7/24 açmaz);
     * {@code can_reveal_key} = aynı kapı + izlemenin bir anahtarı var ({@code HeartbeatKeyRevealController.canReveal}).
     */
    private List<Map<String, Object>> withHeartbeatFlags(HttpSession session, List<Map<String, Object>> rows) {
        withCheckFlag(session, rows);
        boolean perm = permissionService.allows(session, "monitoring.crud", "edit");
        for (Map<String, Object> row : rows) {
            Object t = row.get("team_id");
            Long team = t instanceof Number n ? Long.valueOf(n.longValue()) : null;
            row.put("can_check", false);
            boolean own = HeartbeatKeyRevealController.canReveal(session, perm, team);   // yenileme = gösterme kapısı
            row.put("can_rotate_key", own);
            row.put("can_reveal_key", own && Boolean.TRUE.equals(row.get("has_key")));
        }
        return rows;
    }

    /** Anahtar taşıyan yanıt: önbelleğe alınmaz (tarayıcı / ara vekil). */
    private static ResponseEntity<Map<String, Object>> hbNoStore(Object data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("success", true);
        envelope.put("data", data);
        envelope.put("timestamp", ISO.format(Instant.now()));
        return ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store")
                .header(org.springframework.http.HttpHeaders.PRAGMA, "no-cache")
                .body(envelope);
    }

    /** Tek satırın yanıtı (oluştur / güncelle / anahtar / geri yükleme sonrası). */
    private Map<String, Object> hbRow(HttpSession session, HeartbeatMonitor m) {
        Map<String, Object> out = enrichHeartbeat(m, teamNameMap(), openHeartbeatAlarms(List.of(m)).get(m.getId()), hbNowMs(),
                scriptedHolidays());
        withHeartbeatFlags(session, List.of(out));
        // Kimlik izi (2026-12-03): son sinyalin kaynak IP'si yalnız global admin + AUDIT'e (IdentityMask, öbür izlerle aynı kural)
        return IdentityMask.apply(out, IdentityMask.visibleTo(session), null);
    }

    /**
     * Geçmiş satırı (tel sözleşmesi §3 "Event row") — ileti alımda maskelenmiştir. {@code source_ip} / {@code user_agent}
     * kimlik izidir: çağıran ({@code heartbeatHistory}) satırı {@link IdentityMask}'ten geçirir.
     */
    public static Map<String, Object> hbEventRow(HeartbeatEvent e) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", e.getId());
        r.put("received_at", e.getReceivedAt());
        r.put("signal", e.getSignal());
        r.put("ok", e.getOk());
        r.put("late", Boolean.TRUE.equals(e.getLate()));
        r.put("expected_at", e.getExpectedAt());
        r.put("duration_ms", e.getDurationMs());
        r.put("run_id", e.getRunId());
        r.put("exit_code", e.getExitCode());
        r.put("message", e.getMessage());
        r.put("source_ip", e.getSourceIp());
        r.put("user_agent", e.getUserAgent());
        if (e.getReason() != null) r.put("reason", e.getReason());   // H1 D2: SHORT_RUN (yoksa anahtar YOK — eski satırlar aynı)
        return r;
    }

    /** Son 1 saatte reddedilen deneme sayısı — ALT SINIR: aynı neden + kaynak dakikada bir kez yazılır (izleme başına, TEK gruplu sorgu); okunamazsa {@code null} = bilinmiyor. */
    private Map<Long, Long> hbRejectionCounts(long nowMs) {
        if (heartbeatRejectionRepo == null) return null;
        try {
            Map<Long, Long> out = new HashMap<>();
            for (Object[] row : heartbeatRejectionRepo.countSince(nowMs - 3_600_000L)) {
                if (row == null || row.length < 2 || row[0] == null || row[1] == null) continue;
                out.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("[HEARTBEAT] reddedilen deneme sayıları okunamadı: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    @GetMapping("/heartbeat")
    public ResponseEntity<Map<String, Object>> listHeartbeat(HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        HeartbeatMonitorRepository repo = hbRepo();
        // IDOR: yalnız oturumun görüntüleyebildiği takımların izlemeleri (global admin → hepsi; paylaşım / 7/24 okuma dahil)
        List<HeartbeatMonitor> monitors = repo.findAllByOrderByNameAsc().stream()
                .filter(m -> SessionScope.canViewMonitoring(session, m.getTeamId())).toList();
        Map<Long, String> teams = teamNameMap();
        Map<Long, List<AlertEvent>> alarms = openHeartbeatAlarms(monitors);
        long now = hbNowMs();
        Set<java.time.LocalDate> holidays = scriptedHolidays();
        List<Map<String, Object>> rows = monitors.stream()
                .map(m -> enrichHeartbeat(m, teams, alarms.get(m.getId()), now, holidays))
                .collect(Collectors.toCollection(ArrayList::new));
        withHeartbeatFlags(session, rows);
        // H1 A3: son 1 saatteki reddedilen denemeler (alt sınır, dakikada bir kez sayılır) — okunamazsa alan YOK (bilinmiyor ≠ 0)
        Map<Long, Long> rejected = hbRejectionCounts(now);
        if (rejected != null) {
            for (int i = 0; i < rows.size() && i < monitors.size(); i++) {
                rows.get(i).put("rejections_1h", rejected.getOrDefault(monitors.get(i).getId(), 0L));
            }
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("success", true);
        envelope.put("data", rows);
        envelope.put("timestamp", ISO.format(Instant.now()));
        // Alım sessizliği koruması: yalnız taze kararda bilinir (bilinmiyorsa alan YOK — "sessiz değil" demek değildir)
        var silence = hbIngestSilence();
        if (silence != null) {
            envelope.put("ingest_silent", silence.silent());
            if (silence.silent() && silence.sinceMs() != null) envelope.put("ingest_silent_since", hbIso(silence.sinceMs()));
        }
        // Kimlik izi (2026-12-03): last_source_ip yalnız global admin + AUDIT'e (IdentityMask, öbür izlerle aynı kural)
        return ResponseEntity.ok(IdentityMask.apply(envelope, IdentityMask.visibleTo(session), null));
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Map<String, Object>> createHeartbeat(@RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        { var _gt = requireGroupAndTags(body, true); if (_gt != null) return _gt; }   // grup + etiket zorunlu (2026-09-18)
        HeartbeatMonitorRepository repo = hbRepo();
        Long teamId = resolveWriteTeam(session, body);
        if (teamId == null) return badRequest("Takım seçimi zorunludur; izleme oluşturulamıyor.");
        // Paylaşımla erişilen takımda YENİ nabız izlemesi yok: oluşturma yanıtı anahtarı döndürür ve anahtar yalnız takımın
        // kendisine aittir (yenileme de kendi kapsamı ister) — Kopyala da bu uçtan geçer.
        if (!SessionScope.canOperateTeamOwn(session, teamId)) throw new SecurityException(com.sitemonitor.util.Msg.t(
                "Paylaşımla erişilen takımda nabız izlemesi oluşturulamaz — sinyal anahtarı takımın kendisine aittir.",
                "A heartbeat monitor can't be created in a team you reach through access sharing — the signal key belongs to the team itself."));
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setTeamId(teamId);
        m.setActive(true);                                            // varsayılan: yeni izleme aktif
        if (body.get("active") instanceof Boolean b) m.setActive(b);  // Kopyala / CSV: pasif doğabilir
        Map<String, String> errs = new LinkedHashMap<>();
        hbApplyFields(m, body, true, errs);
        HbSched sched = hbSchedule(body, null, true, errs);
        hbThrow(errs, sched.code());
        // Ad TÜM takımlarda tekil — erken ret; kesin karar kayıtta ad kilidi altında
        if (repo.existsDuplicateName(m.getName(), null)) throw hbDuplicateName();
        hbApplySchedule(sched.spec(), m, null);
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, teamId, body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır
        long nowMs = hbNowMs();
        m.setPublicId(hbNewPublicId(repo));
        m.setArmedMs(nowMs);   // kurulma anı: ilk beklenen an bundan sayılır
        // Anahtar varsayılan olarak hemen üretilir (anahtarsız etkin izleme alarm üretmez — sapma 4); CSV yazıcısı false gönderir.
        String key = null;
        if (!Boolean.FALSE.equals(dbqVal(body, "generate_key"))) {
            key = com.sitemonitor.service.heartbeat.HeartbeatKeys.newKey();
            m.setKeyHash(com.sitemonitor.service.heartbeat.HeartbeatKeys.hash(key));
            m.setKeyHint(com.sitemonitor.service.heartbeat.HeartbeatKeys.hint(key));
            m.setKeyEnc(hbEncKey(key));   // yeniden görüntüleme için şifreli kopya (alım YALNIZ özeti karşılaştırır)
            m.setKeyCreatedAt(hbIso(nowMs));
            m.setKeyCreatedByName(hbActorName(session));
        }
        String now = ISO.format(Instant.now());
        m.setCreatedAt(now);
        m.setUpdatedAt(now);
        monitorHistory.stampCreated(m, session);
        monitorHistory.stampUpdated(m, session);
        HeartbeatMonitor saved = hbUniqueSave(m.getName(), null, true, () -> repo.save(m));
        auditService.recordAction("MONITOR_CREATE", session, "HEARTBEAT_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                AuditDiff.diff(null, AuditDiff.snapshot(saved, HEARTBEAT_FIELDS)));
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.HEARTBEAT, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, HEARTBEAT_FIELDS), changeNote(body), session);
        activityLog.recordLifecycle(ACT_HEARTBEAT, saved.getId(), saved.getName(), saved.getName(), saved.getTeamId(), "CREATED", actor(session), null, changeRefs(lifecycleRow));
        Map<String, Object> out = hbRow(session, saved);
        out.put("warnings", com.sitemonitor.service.heartbeat.HeartbeatSchedule.warnings(
                com.sitemonitor.service.heartbeat.HeartbeatSchedule.specOf(saved),
                saved.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : saved.getGraceSeconds()));
        if (key != null) out.put("key", key);   // bu yanıtta; sonra yalnız POST …/key/reveal ile (yenileme yetkisi)
        return hbNoStore(out);
    }

    @PutMapping("/heartbeat/{id}")
    public ResponseEntity<Map<String, Object>> updateHeartbeat(@PathVariable Long id, @RequestBody Map<String, Object> raw, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        Map<String, Object> body = dbqBody(raw);
        { var _gt = requireGroupAndTags(body, false); if (_gt != null) return _gt; }   // gönderilip boş bırakılmışsa 400
        HeartbeatMonitorRepository repo = hbRepo();
        HeartbeatMonitor m = repo.findById(id).orElse(null);
        if (m == null) return hbNotFound();
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
        if (hiddenResp != null) return hiddenResp;
        if (!canOperateTeam(session, m.getTeamId())) throw new SecurityException("Bu takımın izlemesini düzenleyemezsiniz");
        Map<String, Object> _before = AuditDiff.snapshot(m, HEARTBEAT_FIELDS);
        guardSharedNotificationFields(session, m.getTeamId(), body, m);   // paylaşım bildirim yönlendirmesini değiştirmez
        guardSharedHeartbeatSources(session, m.getTeamId(), body, m);     // paylaşım izinli kaynakları değiştirmez (güvenlik)
        String oldName = m.getName();
        Boolean wasActive = m.getActive();
        HeartbeatMonitor schedBefore = hbScheduleCopy(m);
        Map<String, String> errs = new LinkedHashMap<>();
        hbApplyFields(m, body, false, errs);
        HbSched sched = hbSchedule(body, schedBefore, false, errs);
        hbThrow(errs, sched.code());
        Long intendedTeam = body.containsKey("teamId") ? resolveTeamChange(session, m.getTeamId(), body.get("teamId")) : m.getTeamId();
        // Ad TÜM takımlarda TEKİLDİR (alarm anahtarı): yalnız ad DEĞİŞİYORSA denetlenir
        boolean nameChanged = !Objects.equals(oldName, m.getName());
        if (nameChanged && repo.existsDuplicateName(m.getName(), id)) throw hbDuplicateName();
        if (body.containsKey("teamId")) m.setTeamId(intendedTeam);
        hbApplySchedule(sched.spec(), m, schedBefore);
        if (body.containsKey("groupName")) m.setGroupName(monitoringGroupService.getOrCreateFor(m, m.getTeamId(), body.get("groupName") == null ? null : body.get("groupName").toString(), actor(session)));
        m.setNotificationGroupId(applyNotificationGroup(body, m.getTeamId(), m.getNotificationGroupId()));
        applyNoc(body, m);   // 7/24 (NOC) — yalnız gövdede GELEN anahtar yazılır
        if (body.get("active") instanceof Boolean b) m.setActive(b);
        m.setUpdatedAt(ISO.format(Instant.now()));
        monitorHistory.stampUpdated(m, session);
        HeartbeatMonitor saved = hbUniqueSave(m.getName(), id, nameChanged, () -> repo.save(m));
        // Beklenen anın önbelleği (due_ms) yeni tanımdan yeniden hesaplanır — çapa SIFIRLANMAZ (gerçek gecikme gizlenmez)
        if (hbPlanChanged(schedBefore, saved)) hbScheduleChanged(saved.getId());
        // Duraklatma: açık alarmlar ESKİ ad anahtarıyla sessizce kapanır. Devam: bekleme şimdiden başlar (armed_ms = şimdi).
        boolean nowActive = Boolean.TRUE.equals(saved.getActive());
        closeAlertsOnPause(wasActive, saved.getActive(), oldName, HB_ALERT_TYPES, ownerCtx(saved.getId(), saved.getTeamId(), null));
        if (Boolean.TRUE.equals(wasActive) != nowActive) hbActiveChanged(saved.getId(), nowActive);
        // Ad değişti: açık alarm(lar) yeni ada taşınır — YALNIZ bu izlemenin olayı (EscalationService.closableBy)
        if (nameChanged && oldName != null) rekeyHeartbeatAlarms(saved, oldName);
        auditService.recordAction("MONITOR_UPDATE", session, "HEARTBEAT_MONITOR", String.valueOf(saved.getId()), saved.getName(),
                AuditDiff.diff(_before, AuditDiff.snapshot(saved, HEARTBEAT_FIELDS)));
        var changeRow = monitorHistory.record(MonitorHistoryService.HEARTBEAT, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, HEARTBEAT_FIELDS), changeNote(body), session);
        noteConfigChanged(changeRow, ACT_HEARTBEAT, saved.getName(), session);
        // Kayıt sonrası canlı kolonlar (armed_ms / due_ms) hedefli UPDATE'le değişmiş olabilir — yanıt taze satırdan
        HeartbeatMonitor fresh = repo.findById(id).orElse(saved);
        Map<String, Object> out = hbRow(session, fresh);
        out.put("warnings", com.sitemonitor.service.heartbeat.HeartbeatSchedule.warnings(
                com.sitemonitor.service.heartbeat.HeartbeatSchedule.specOf(fresh),
                fresh.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : fresh.getGraceSeconds()));
        return ok(out);
    }

    /** Kalıcı silme: olaylar + izleme TEK işlemde; açık alarmlar sessizce kapanır (yalnız bu izlemenin). */
    @org.springframework.transaction.annotation.Transactional
    @DeleteMapping("/heartbeat/{id}")
    public ResponseEntity<Map<String, Object>> deleteHeartbeat(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        HeartbeatMonitorRepository repo = hbRepo();
        HeartbeatMonitor m = repo.findById(id).orElse(null);
        if (m == null) return hbNotFound();
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
        if (hiddenResp != null) return hiddenResp;
        if (!SessionScope.canDeleteTeamResource(session, m.getTeamId())) throw new SecurityException("Silme yetkisi yok (yalnız takım yöneticisi/ADMIN)");
        Map<String, Object> _before = AuditDiff.snapshot(m, HEARTBEAT_FIELDS);
        escalationService.resolveOpenAlertsSilently(m.getName(), HB_ALERT_TYPES, "Sistem (izleme silindi)",
                ownerCtx(m.getId(), m.getTeamId(), null));
        hbEventRepo().deleteByMonitorId(m.getId());   // TOPLU silme (CheckRepositoryBulkDeleteGateTest)
        if (heartbeatRejectionRepo != null) heartbeatRejectionRepo.deleteByMonitorId(m.getId());   // H1 A3 (yetim kuralı da temizler)
        repo.delete(m);
        auditService.recordAction("MONITOR_DELETE", session, "HEARTBEAT_MONITOR", String.valueOf(m.getId()), m.getName(), null);
        var lifecycleRow = monitorHistory.record(MonitorHistoryService.HEARTBEAT, m.getId(), m.getName(), m.getTeamId(),
                MonitorHistoryService.DELETE, _before, null, null, session);
        activityLog.recordLifecycle(ACT_HEARTBEAT, m.getId(), m.getName(), m.getName(), m.getTeamId(), "DELETED", actor(session), null, changeRefs(lifecycleRow));
        return ok(Map.of("deleted", true));
    }

    /**
     * Sinyal anahtarını üretir (ilk anahtar) ya da yeniler. Yalnız izlemenin KENDİ takımı ({@code canOperateTeamOwn}; paylaşım ve
     * 7/24 açmaz → 403 {@code HEARTBEAT_KEY_OWN_TEAM}). Gövde {@code {overlap_minutes: 0|60|1440, expected_hint?}}: örtüşme
     * süresince ESKİ anahtar da geçer (işler sırayla güncellensin); {@code expected_hint} pencere açıldığındaki ipucudur — o
     * arada başkası yenilediyse 409 {@code HEARTBEAT_KEY_CHANGED}. Yazım CAS'tır (eski özet hâlâ yerindeyse); aynı UPDATE anahtarın
     * SecretCipher ile şifreli kopyasını ({@code key_enc}) da yazar — anahtar sonradan {@code POST …/key/reveal} ile aynı yetkiyle
     * yeniden görüntülenebilir. Yanıt no-store; denetim kaydında yalnız ipucu, örtüşme ve "ilk mi" — anahtar / özet ASLA.
     */
    @PostMapping("/heartbeat/{id}/key")
    public ResponseEntity<Map<String, Object>> rotateHeartbeatKey(@PathVariable Long id,
                                                                  @RequestBody(required = false) Map<String, Object> body,
                                                                  HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        HeartbeatMonitorRepository repo = hbRepo();
        HeartbeatMonitor m = repo.findById(id).orElse(null);
        if (m == null) return hbNotFound();
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
        if (hiddenResp != null) return hiddenResp;
        if (!SessionScope.canOperateTeamOwn(session, m.getTeamId())) throw hbKeyOwnTeam();
        boolean first = m.getKeyHash() == null;
        int overlap = first ? 0 : hbOverlapMinutes(body);
        if (body != null && body.containsKey("expected_hint")) {
            Object h = body.get("expected_hint");
            String expected = h == null || h.toString().isBlank() ? null : h.toString();
            if (!Objects.equals(expected, m.getKeyHint())) throw hbKeyChanged(m.getKeyHint());
        }
        long nowMs = hbNowMs();
        String key = com.sitemonitor.service.heartbeat.HeartbeatKeys.newKey();
        String hash = com.sitemonitor.service.heartbeat.HeartbeatKeys.hash(key);
        String hint = com.sitemonitor.service.heartbeat.HeartbeatKeys.hint(key);
        String at = hbIso(nowMs);
        String by = hbActorName(session);
        String oldHint = m.getKeyHint();
        Long prevExpires = !first && overlap > 0 ? nowMs + overlap * 60_000L : null;
        String enc = hbEncKey(key);
        int changed = first
                ? repo.setFirstKey(id, hash, enc, hint, at, by, nowMs)
                : repo.rotateKeyIfHash(id, m.getKeyHash(), hash, enc, hint, at, by, prevExpires == null ? null : m.getKeyHash(), prevExpires);
        if (changed == 0) {
            String current = repo.findById(id).map(HeartbeatMonitor::getKeyHint).orElse(null);
            throw hbKeyChanged(current);
        }
        auditService.recordAction("HEARTBEAT_KEY_ROTATE", session, "HEARTBEAT_MONITOR", String.valueOf(id), m.getName(),
                AuditDetail.of("hint", hint, "previous_hint", oldHint, "overlap_minutes", overlap, "first", first));
        // Değişiklik geçmişi: yenileme bir keyHint değişikliği olarak görünür (anahtar / özet yok)
        Map<String, Object> hbBefore = new HashMap<>();
        hbBefore.put("keyHint", oldHint);
        Map<String, Object> hbAfter = new HashMap<>();
        hbAfter.put("keyHint", hint);
        monitorHistory.record(MonitorHistoryService.HEARTBEAT, id, m.getName(), m.getTeamId(), MonitorHistoryService.UPDATE,
                hbBefore, hbAfter, first ? "Anahtar oluşturuldu" : "Anahtar yenilendi", session);
        HeartbeatMonitor fresh = repo.findById(id).orElse(m);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);   // bu yanıtta; sonra yalnız POST …/key/reveal ile (yenileme yetkisi)
        out.put("key_hint", hint);
        out.put("key_created_at", at);
        out.put("prev_key_expires_at", hbIso(prevExpires));
        out.put("data", hbRow(session, fresh));
        return hbNoStore(out);
    }

    /**
     * Anahtarın yeniden görüntüleme kopyası ({@code key_enc}, SecretCipher {@code enc:v1:}). Şifreleme olmazsa (anahtar yok /
     * şifreleyici hatası) {@code null} — anahtar yine çalışır, yalnız sonradan görüntülenemez (yenilenince düzelir). Anahtar
     * hiçbir günlüğe yazılmaz (yalnız istisna sınıfı).
     */
    private String hbEncKey(String key) {
        if (key == null || secretCipher == null) return null;
        try {
            return secretCipher.encrypt(key);
        } catch (RuntimeException e) {
            log.warn("Nabız anahtarının görüntüleme kopyası şifrelenemedi — anahtar çalışır, yeniden görüntülenemez: {}",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** Örtüşme süresi (dk): 0 / 60 / 1440 ve {@code site.monitor.heartbeat.max-key-overlap-hours} (0–168) altında; aksi 400. */
    private int hbOverlapMinutes(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("overlap_minutes");
        if (raw == null) return 0;
        Integer v = dbqInt(raw);
        if (v == null) return 0;
        if (!HB_OVERLAP_MINUTES.contains(v)) {
            throw DbQueryApiException.field(null, "overlap_minutes", com.sitemonitor.util.Msg.t(
                    "Örtüşme süresi yalnız 0, 60 ya da 1440 dakika olabilir.", "The overlap can only be 0, 60 or 1440 minutes."));
        }
        int maxHours = 24;
        try {
            maxHours = appSettings.getInt(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MAX_KEY_OVERLAP_HOURS,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.DEFAULT_MAX_KEY_OVERLAP_HOURS);
        } catch (RuntimeException e) {
            maxHours = com.sitemonitor.service.heartbeat.HeartbeatSettings.DEFAULT_MAX_KEY_OVERLAP_HOURS;
        }
        maxHours = Math.max(0, Math.min(168, maxHours));
        if (v > maxHours * 60) {
            throw DbQueryApiException.field(null, "overlap_minutes", com.sitemonitor.util.Msg.t(
                    "Bu örtüşme süresi izin verilen en uzun süreyi (" + maxHours + " saat) aşıyor · Eski anahtarın geçerli kalacağı "
                            + "süre yönetici ayarıyla sınırlıdır · Daha kısa bir süre seçin.",
                    "This overlap is longer than the allowed maximum (" + maxHours + " hours) · How long the old key stays valid "
                            + "is limited by an administrator setting · Choose a shorter period."));
        }
        return v;
    }

    /** Yenileme sonrası örtüşmeyi şimdi bitirir: ESKİ anahtar artık geçmez (kapı anahtar ucuyla aynı). */
    @DeleteMapping("/heartbeat/{id}/key/previous")
    public ResponseEntity<Map<String, Object>> revokePreviousHeartbeatKey(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.crud", "edit");
        HeartbeatMonitorRepository repo = hbRepo();
        HeartbeatMonitor m = repo.findById(id).orElse(null);
        if (m == null) return hbNotFound();
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, m.getTeamId());
        if (hiddenResp != null) return hiddenResp;
        if (!SessionScope.canOperateTeamOwn(session, m.getTeamId())) throw hbKeyOwnTeam();
        int changed = repo.revokePreviousKey(id);
        auditService.recordAction("HEARTBEAT_KEY_PREVIOUS_REVOKE", session, "HEARTBEAT_MONITOR", String.valueOf(id), m.getName(),
                AuditDetail.of("hint", m.getKeyHint(), "revoked", changed > 0));
        HeartbeatMonitor fresh = repo.findById(id).orElse(m);
        return ok(hbRow(session, fresh));
    }

    /**
     * Zamanlama önizlemesi: sonraki 10 beklenen an (UTC ISO) + her birinin SON anı ({@code deadlines}, tolerans =
     * {@code grace_seconds}, yoksa 300 sn) + etkin aralık + kayıt uyarıları ({@code HB_WINDOW_SHORTER_THAN_INTERVAL}). Saf hesap
     * (veritabanına gitmez; tatil takvimi 60 sn önbellekten). Yazmaz → denetim muafiyeti.
     */
    @PostMapping("/heartbeat/schedule-preview")
    public ResponseEntity<Map<String, Object>> heartbeatSchedulePreview(@RequestBody(required = false) Map<String, Object> body,
                                                                        HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        Instant now = Instant.now();
        Set<java.time.LocalDate> holidays = scriptedHolidays();
        Map<String, Object> out = new LinkedHashMap<>(com.sitemonitor.service.ScriptedSchedule.preview(body, now, holidays,
                com.sitemonitor.service.ScriptedSchedule.Kind.HEARTBEAT));
        Integer g = body == null ? null : dbqInt(dbqVal(body, "grace_seconds"));
        int grace = g == null || g < HeartbeatMonitor.MIN_GRACE_SECONDS || g > HeartbeatMonitor.MAX_GRACE_SECONDS
                ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : g;
        List<Long> dues = new ArrayList<>();
        Object next = out.get("next");
        if (next instanceof List<?> l) {
            for (Object o : l) {
                try {
                    dues.add(LocalDateTime.parse(String.valueOf(o)).toInstant(ZoneOffset.UTC).toEpochMilli());
                } catch (RuntimeException e) {
                    dues.add(null);
                }
            }
        }
        List<String> deadlines = new ArrayList<>();
        for (Long d : com.sitemonitor.service.heartbeat.HeartbeatSchedule.deadlines(dues, grace)) deadlines.add(hbIso(d));
        out.put("deadlines", deadlines);
        out.put("grace_seconds", grace);
        List<String> warnings = List.of();
        if (Boolean.TRUE.equals(out.get("valid"))) {
            Map<String, Object> src = new LinkedHashMap<>();
            if (body != null) {
                for (String k : com.sitemonitor.service.ScriptedSchedule.KEYS) if (body.containsKey(k)) src.put(k, body.get(k));
                Object iv = body.get("interval_seconds") != null ? body.get("interval_seconds") : body.get("intervalSeconds");
                if (iv != null) src.put("interval_seconds", iv);
            }
            try {
                warnings = com.sitemonitor.service.heartbeat.HeartbeatSchedule.warnings(
                        com.sitemonitor.service.dbquery.DbQuerySchedule.fromApi(src), grace);
            } catch (RuntimeException e) {
                warnings = List.of();
            }
        }
        out.put("warnings", warnings);
        return ok(out);
    }

    /**
     * Son reddedilen sinyal denemeleri (H1 A3): var olan bir izlemenin kimliğine anahtarsız / yanlış anahtarlı / adreste anahtarlı /
     * izin verilmeyen kaynaktan / izleme sınırını aşan istekler. En yeni 20 satır, en yeni önce.
     * Okuma kapısı = geçmişinki (görünmeyen izleme 404). {@code source_ip} / {@code user_agent} kimlik izidir ({@link IdentityMask}).
     */
    @GetMapping("/heartbeat/{id}/rejections")
    public ResponseEntity<Map<String, Object>> heartbeatRejections(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        HeartbeatMonitor mon = hbRepo().findById(id).orElse(null);
        if (mon == null) return hbNotFound();
        ResponseEntity<Map<String, Object>> hiddenResp = hiddenMonitor(session, mon.getTeamId());
        if (hiddenResp != null) return hiddenResp;
        if (heartbeatRejectionRepo == null) throw hbUnavailable();
        boolean identityVisible = IdentityMask.visibleTo(session);
        List<Map<String, Object>> items = new ArrayList<>();
        for (HeartbeatRejection r : heartbeatRejectionRepo.findTop20ByMonitorIdOrderByIdDesc(id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.getId());
            row.put("at", r.getRejectedAt());
            row.put("reason", r.getReason());
            row.put("signal", r.getSignal());
            row.put("source_ip", r.getSourceIp());
            row.put("user_agent", r.getUserAgent());
            items.add(row);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("keep", com.sitemonitor.service.heartbeat.HeartbeatRejectionRecorder.KEEP);
        data.put("reasons", com.sitemonitor.service.heartbeat.HeartbeatRejectionRecorder.REASONS);
        return ResponseEntity.ok(IdentityMask.apply(Map.of("success", true, "data", data), identityVisible, null));
    }

    /** Kontrol geçmişi zarfı (ortak); {@code only=problem} = FAIL / MISSED / OVERRUN ya da geç gelen başarı. */
    @GetMapping("/heartbeat/{id}/history")
    public ResponseEntity<?> heartbeatHistory(@PathVariable Long id, HttpSession session,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String days,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(required = false) String only,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String format,
            jakarta.servlet.http.HttpServletResponse response) {
        // İzin denetimi varlık denetiminden ÖNCE: yetkisiz çağıran id sayımı yapamasın
        permissionService.require(session, "monitoring.read", "view");
        HeartbeatMonitor mon = hbRepo().findById(id).orElse(null);
        if (mon == null) return hbNotFound();
        HeartbeatEventRepository events = hbEventRepo();
        boolean onlyProblem = "problem".equalsIgnoreCase(only) || "fail".equalsIgnoreCase(only);
        String effStatus = onlyProblem ? "fail" : status;
        // Kimlik izi (2026-12-03): sinyalin source_ip / user_agent'ı yalnız global admin + AUDIT'e — JSON ve CSV aynı satırdan
        // (IdentityMask, öbür kimlik izleriyle aynı kural; alarm ayrıntısındaki "son sinyaller" de bu ucu okur)
        boolean identityVisible = IdentityMask.visibleTo(session);
        // Sayaçlar SONUÇ sinyallerini sayar (START sonuç değildir); sayfa START'ı da listeler → sayfa sayacı ≠ total (varsayılan false)
        var src = new CheckHistoryService.Source<Map<String, Object>>() {
            public org.springframework.data.domain.Page<Map<String, Object>> page(String f, String t, boolean fail, org.springframework.data.domain.Pageable p) {
                var rows = fail ? events.findProblemHistory(id, f, t, p) : events.findHistory(id, f, t, p);
                return rows.map(e -> IdentityMask.apply(hbEventRow(e), identityVisible, null));
            }
            public long total(String f, String t) { return events.countResults(id, f, t); }
            public long fail(String f, String t) { return events.countProblems(id, f, t); }
            @Override public boolean pageCountMatches(boolean fail) { return fail; }   // sorunlu sayfanın COUNT'u = fail()
            public List<Object[]> histogram(String f, String t, int len) { return events.historyHistogram(id, f, t, len); }
            public List<Object[]> bounds() { return events.historyBounds(id); }
        };
        List<CsvColumn<Map<String, Object>>> cols = List.of(
                new CsvColumn<>("received_at", r -> r.get("received_at")),
                new CsvColumn<>("signal", r -> r.get("signal")),
                new CsvColumn<>("ok", r -> r.get("ok")),
                new CsvColumn<>("late", r -> r.get("late")),
                new CsvColumn<>("expected_at", r -> r.get("expected_at")),
                new CsvColumn<>("duration_ms", r -> r.get("duration_ms")),
                new CsvColumn<>("run_id", r -> r.get("run_id")),
                new CsvColumn<>("exit_code", r -> r.get("exit_code")),
                new CsvColumn<>("message", r -> r.get("message")),
                new CsvColumn<>("source_ip", r -> r.get("source_ip")));
        return runHistory(session, mon.getTeamId(), src, "heartbeat", mon.getName(), HB_ALERT_TYPES,
                from, to, days, effStatus, page, size, format, "heartbeat-history-" + id, cols, response);
    }

    /**
     * Çalışma süresi grafiği — süreli sonuçlar (SUCCESS / FAIL); aynı huniden (buildResponseSeries). Kesinti işareti = zamanında
     * başarı OLMAYAN sonuç (başarısız ya da geç). START / MISSED / OVERRUN seride yok (süreleri yok).
     */
    @GetMapping("/heartbeat/{id}/response-series")
    public ResponseEntity<Map<String, Object>> heartbeatResponseSeries(@PathVariable Long id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "duration") String metric, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        HeartbeatMonitor mon = hbRepo().findById(id).orElse(null);
        if (mon == null) return hbNotFound();
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        String[] range = resolveRange(from, to, days);
        // seriesRaw: [receivedAt, durationMs, ok, signal]
        List<Object[]> raw = hbEventRepo().seriesRaw(id, range[0], range[1], SERIES_RAW_CAP);
        List<Object[]> projected = new ArrayList<>(raw.size());
        for (Object[] r : raw) {
            Object v = r.length > 1 ? r[1] : null;
            boolean up = r.length > 2 && Boolean.TRUE.equals(r[2]);
            projected.add(new Object[]{ r[0], v instanceof Number n ? Long.valueOf(n.longValue()) : null, up });
        }
        Map<String, Object> out = new LinkedHashMap<>(buildResponseSeries(projected, range[0], range[1], false));
        out.put("metric", "duration");
        putSeriesMarks(out, session, MonitorHistoryService.HEARTBEAT, mon.getId(), mon.getName(), HB_ALERT_TYPES,
                ownerCtx(mon.getId(), mon.getTeamId(), null), range[0], range[1], null);
        return ok(out);
    }

    /** Beklenen anlar ve sonuçları (zamanında / geç / kaçırıldı / başarısız / sürüyor / bekleniyor) — 1 / 7 / 30 gün. */
    @GetMapping("/heartbeat/{id}/timeline")
    public ResponseEntity<Map<String, Object>> heartbeatTimeline(@PathVariable Long id,
            @RequestParam(defaultValue = "7") int days, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        HeartbeatMonitor mon = hbRepo().findById(id).orElse(null);
        if (mon == null) return hbNotFound();
        var deny = denyIfNotViewable(session, mon.getTeamId());   // IDOR
        if (deny != null) return deny;
        int d = days <= 1 ? 1 : days <= 7 ? 7 : 30;
        long now = hbNowMs();
        long fromMs = now - d * 86_400_000L;
        // Sorgu EN YENİ satırları yeniden eskiye verir (tavan dolarsa eskiler düşer); çizelge eskiden yeniye okur.
        List<Object[]> rows = new ArrayList<>(hbEventRepo().timelineRaw(id, hbIso(fromMs), hbIso(now),
                com.sitemonitor.service.heartbeat.HeartbeatHistory.MAX_ROWS));
        java.util.Collections.reverse(rows);
        return ok(com.sitemonitor.service.heartbeat.HeartbeatHistory.timeline(mon, rows, fromMs, now, now, scriptedHolidays()));
    }

    // ── /Nabız izleme ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Geri yüklenen nabız izlemesinin zamanlaması bugünkü kurallarla doğrulanır + kolon / etkin aralık yazılır (kayıttan ÖNCE). */
    private void restoreHeartbeatSchedule(HeartbeatMonitor m) {
        com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec = com.sitemonitor.service.heartbeat.HeartbeatSchedule.specOf(m);
        Map<String, String> errs = new LinkedHashMap<>();
        String code = null;
        boolean cron = com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON.equalsIgnoreCase(String.valueOf(spec.mode()));
        Integer iv = spec.intervalSeconds();
        if (!cron && (iv == null || iv < HeartbeatMonitor.MIN_INTERVAL_SECONDS || iv > HeartbeatMonitor.MAX_INTERVAL_SECONDS)) {
            errs.put("interval_seconds", com.sitemonitor.util.Msg.t(
                    "Bu kayda geri dönülemez: beklenen sinyal aralığı 60 saniye ile 7 gün arasında olmalı.",
                    "This entry can't be restored: the expected signal interval must be between 60 seconds and 7 days."));
        }
        for (com.sitemonitor.service.ScriptedSchedule.FieldError fe : com.sitemonitor.service.ScriptedSchedule.validate(spec,
                Instant.now(), scriptedHolidays(), com.sitemonitor.service.ScriptedSchedule.Kind.HEARTBEAT)) {
            errs.putIfAbsent(fe.field() == null ? "schedule" : fe.field(), fe.message());
            if (code == null && com.sitemonitor.service.ScriptedSchedule.CODED.contains(fe.code())) code = fe.code();
        }
        hbThrow(errs, code);
        com.sitemonitor.service.ScriptedSchedule.apply(spec, m, Instant.now(), scriptedHolidays());
    }
}
