package com.sitemonitor.controller;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NetworkOutageEvent;
import com.sitemonitor.repository.AlertEventRepository;
import jakarta.servlet.http.HttpServletRequest;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.service.CertificateHealthRules;
import com.sitemonitor.service.CertificateHealthService;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.NetworkOutageEventRepository;
import org.springframework.data.domain.PageRequest;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.CertificateCheckerService;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.ExtendedHealthService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.SchedulerService;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class CertificateController {

    private final CertificateService certService;
    private final CertificateCheckerService checkerService;
    private final SchedulerService schedulerService;
    private final com.sitemonitor.service.ExecutiveStatsService executiveStatsService;   // yönetici özeti (2026-09-12, #20)
    /** Zamanında yenileme oranı + 90 günlük sağlık serisi (2026-11-13) — alan enjeksiyonu: dilimli testler bean'siz kurar. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.report.executive.RenewalTimelinessStatsService renewalTimelinessStats;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.CertHealthDailyService certHealthDailyService;
    private final AlertEventRepository alertEventRepository;
    private final CertificateInventoryRepository inventoryRepo;
    private final NetworkOutageEventRepository networkOutageRepo;
    private final ExtendedHealthService extendedHealthService;
    private final PermissionService permissionService;
    private final AuditService auditService;
    private final com.sitemonitor.repository.LatestCheckRepository latestCheckRepo;
    private final com.sitemonitor.repository.PageMonitorRepository pageMonitorRepo;
    private final com.sitemonitor.service.CertificateHealthService healthService;
    private final com.sitemonitor.service.CertificateAppLayerProbe appLayerProbe;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Elle yüklenen sertifikaların çevrim-dışı değerlendirmesi (2026-10-06) — isteğe bağlı (dilimli test bağlamında yok). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.manualcert.ManualCertificateEvaluationService manualCertEvaluation;

    /**
     * 409 {@code MANUAL_CERT}: ağa bağlanan uçlar (tanılama) elle yüklenen sertifikada çalışmaz. Önizleme (2026-10-07'den
     * beri) çevrim-dışı değerlendirmeyi döner — bkz. {@code manualPreviewResponse}.
     */
    static com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException manualCertConflict() {
        return new com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException("MANUAL_CERT",
                com.sitemonitor.util.Msg.t(
                        "Bu sertifika dosyadan yüklendi; ağ üzerinden kontrol edilemez. Yenilemek için yeni sürümü yükleyin.",
                        "This certificate was uploaded from a file and cannot be checked over the network. Upload a new version to renew it."));
    }

    /**
     * {@code /check-preview/{domain}} yanıtı, manuel kayıt için (2026-10-07): geçerli sürümün çevrim-dışı sonuç haritası
     * + yalnız SERTİFİKAYA ait değerlendirme (imza, anahtar). Ağa özgü hükümler (hostname, protokol, şifre, PFS) {@code NA};
     * güvenlik bayraklarında HOSTNAME_MISMATCH asla yok (takip adı bir host adı değil). Hiçbir şey YAZMAZ. Geçerli sürüm
     * yoksa 409 {@code MANUAL_CERT}.
     */
    private ResponseEntity<Map<String, Object>> manualPreviewResponse(CertificateInventory inv) {
        Map<String, Object> built = manualCertEvaluation == null ? null : manualCertEvaluation.previewCurrent(inv);
        if (built == null) {
            return ResponseEntity.status(409).body(Map.of("success", false, "code", "MANUAL_CERT",
                    "error", com.sitemonitor.util.Msg.t("Manuel sertifikanın geçerli sürümü değerlendirilemedi.",
                            "The current version of the manual certificate could not be evaluated.")));
        }
        Map<String, Object> result = new LinkedHashMap<>(built);
        putManualPreviewAssessment(result);
        // SSL sekmesinin "Hiyerarşi" görünümü (2026-10-07) sürüm zincirini tek istekle çeksin: kayıt + sürüm kimliği
        result.put("inventory_id", inv.getId());
        return ok(Map.of("success", true, "data", result, "timestamp", now()));
    }

    /** Manuel önizlemenin değerlendirmesi — {@link #putPreviewAssessment} ile aynı anahtarlar, ağa özgüler {@code NA}. */
    static void putManualPreviewAssessment(Map<String, Object> result) {
        List<String> san = result.get("san") instanceof List<?> l
                ? l.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                : List.of();
        String sigAlg = result.get("signature_algorithm") instanceof String s ? s : null;
        String keyAlg = result.get("public_key_algorithm") instanceof String s ? s : null;
        Integer keySize = result.get("public_key_size") instanceof Number n ? n.intValue() : null;
        String trust = result.get("trust_status") instanceof String s ? s : null;
        String na = CertificateHealthRules.Status.NA.name();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("hostname", na);
        a.put("protocol", na);
        a.put("protocol_latest", false);
        a.put("cipher", na);
        a.put("pfs", na);
        a.put("signature", CertificateHealthRules.signatureStatus(sigAlg).name());
        a.put("key_size", CertificateHealthRules.keySizeStatus(keyAlg, keySize).name());
        result.put("assessment", a);
        putPqcReadiness(result, true);
        Object domain = result.get("domain");
        result.put("security_flags", CertificateHealthRules.securityFlags(domain == null ? null : domain.toString(), san,
                trust, true));
    }

    /** {@code /check/{domain}} yanıtı, manuel kayıt için (ağsız değerlendirme; biçim ağ yanıtıyla aynı). */
    private ResponseEntity<Map<String, Object>> manualCheckResponse(CertificateInventory inv, String runId) {
        Map<String, Object> result = manualCertEvaluation == null ? null : manualCertEvaluation.evaluateNow(inv, runId);
        if (result == null) {
            return ResponseEntity.status(409).body(Map.of("success", false, "code", "MANUAL_CERT",
                    "error", com.sitemonitor.util.Msg.t("Manuel sertifikanın geçerli sürümü değerlendirilemedi.",
                            "The current version of the manual certificate could not be evaluated.")));
        }
        Map<String, Object> data = new LinkedHashMap<>(result);
        data.put("port", inv.getPort() != null ? inv.getPort() : 443);
        return ok(Map.of("success", true, "data", data, "timestamp", now()));
    }

    @GetMapping("/certificates")
    public ResponseEntity<Map<String, Object>> getCertificates(HttpSession session) {
        List<CertificateDto> data = certService.getAllLatestForTeams(SessionScope.monitoringViewTeamIds(session));   // 7/24 operatörü: tümü (2026-10-04)
        return ok(Map.of("success", true, "data", data, "timestamp", now()));
    }

    /**
     * İzlemesi durdurulmuş (pasif) sertifikalar — Pano kartları (2026-10-08). Kapsam {@code /certificates} ile aynı;
     * her satır {@code paused=true}. Aktif liste değişmez (İstatistik / Uyarılar onu okur).
     */
    @GetMapping("/certificates/paused")
    public ResponseEntity<Map<String, Object>> getPausedCertificates(HttpSession session) {
        List<CertificateDto> data = certService.getPausedForTeams(SessionScope.monitoringViewTeamIds(session));
        return ok(Map.of("success", true, "data", data, "timestamp", now()));
    }

    /**
     * Org geneli görünürlük (2026-09-26). İsteğe bağlı: @WebMvcTest dilimlerinde bean yoksa {@code scope=all}
     * {@code mine}'a düşer, detay okumaları bugünkü takım kapsamında kalır. Yazma kapıları bunu okumaz.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.InventoryVisibility inventoryVisibility;

    /** Liste kapsamı: {@code all} + kapı açık → null (tüm aktif envanter); aksi hâlde oturumun görüş kapsamı. */
    private List<Long> listScope(HttpSession session, String scope) {
        if (inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope)) return null;
        return SessionScope.monitoringViewTeamIds(session);   // 7/24 operatörü: tüm envanter (2026-10-04)
    }

    /**
     * Tüm Sertifikalar tablosu.
     *
     * <p>{@code scope}: {@code mine} (varsayılan, bugünkü davranış) | {@code all} (2026-09-26: ayar açık ve
     * {@code inventory.list/view} izni varsa TÜM aktif envanter). Facet sayaçları ve paylaşılan parmak izi
     * sayımı AYNI görünür küme üzerinden hesaplanır (servis kapsamı alıp tek listeden türetir). Pano
     * ({@code /certificates}) ve sayaçlar ({@code /stats}) takım kapsamlı kalır.
     *
     * <p>Sayfadaki her satır {@code can_manage} taşır — önbellekteki paylaşılan DTO'ya değil, sayfa dilimi
     * kadar sığ KOPYAYA yazılır; yazma kümesi istek başına bir kez kurulur.
     */
    @GetMapping("/certificates/list")
    public ResponseEntity<Map<String, Object>> getCertificatesPaginated(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int per_page,
            @RequestParam(defaultValue = "domain") String sort_by,
            @RequestParam(defaultValue = "asc") String sort_dir,
            @RequestParam(defaultValue = "") String filter_domain,
            @RequestParam(defaultValue = "") String filter_issuer,
            @RequestParam(defaultValue = "") String filter_status,
            @RequestParam(defaultValue = "") String filter_team,
            @RequestParam(defaultValue = "") String filter_window,
            @RequestParam(defaultValue = "false") boolean filter_insecure,
            @RequestParam(required = false) Integer filter_tier,
            @RequestParam(defaultValue = "") String filter_port,
            @RequestParam(defaultValue = "") String filter_fp,
            @RequestParam(defaultValue = "") String filter_trust,
            @RequestParam(defaultValue = "") String filter_grade,
            @RequestParam(defaultValue = "") String filter_pqc,
            @RequestParam(defaultValue = "") String filter_tls,
            @RequestParam(defaultValue = "mine") String scope,
            HttpSession session) {

        var q = new com.sitemonitor.dto.CertListQuery(page, per_page, sort_by, sort_dir,
                filter_domain, filter_issuer, filter_status, filter_team, filter_window, filter_insecure,
                filter_tier, filter_port, filter_fp, filter_trust, filter_grade, filter_pqc, filter_tls);
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        Map<String, Object> result = certService.getPaginated(q, listScope(session, scope));
        java.util.function.Predicate<Long> writable = SessionScope.inventoryWriteTest(session);
        Object rawRows = result.get("data");
        List<Object> rows = new java.util.ArrayList<>();
        if (rawRows instanceof List<?> l) {
            for (Object o : l) {
                if (!(o instanceof CertificateDto c)) { rows.add(o); continue; }
                // Yalnız paylaşımla görülen satır: shared_access + can_check (2026-10-12); diğerleri eskisi gibi
                boolean shared = SessionScope.viewableOnlyByGrant(session, c.getTeamId());
                rows.add(c.withAccess(writable.test(c.getTeamId()), shared ? Boolean.TRUE : null,
                        shared ? SessionScope.canExecuteTeam(session, c.getTeamId()) : null));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", rows);
        body.put("pagination", result.get("pagination"));
        body.put("facets", result.get("facets"));
        body.put("shared", result.get("shared"));
        body.put("scope", all ? com.sitemonitor.service.InventoryVisibility.SCOPE_ALL : com.sitemonitor.service.InventoryVisibility.SCOPE_MINE);
        body.put("visible_to_all", inventoryVisibility != null && inventoryVisibility.enabledFor(session));
        body.put("timestamp", now());
        return ok(body);
    }

    /**
     * Tüm Sertifikalar — CSV dışa aktarma (2026-09-13). Tablodaki süzgeçle AYNI sonuç, tüm sayfalar,
     * görünür sütun sırası ({@code cols}, virgülle). Görüş kapsamı listeyle aynı; işlem denetlenir
     * (CERT_LIST_EXPORT: satır sayısı + süzgeç özeti).
     */
    @GetMapping(value = "/certificates/export.csv", produces = "text/csv")
    public ResponseEntity<String> exportCertificatesCsv(
            @RequestParam(defaultValue = "domain") String sort_by,
            @RequestParam(defaultValue = "asc") String sort_dir,
            @RequestParam(defaultValue = "") String filter_domain,
            @RequestParam(defaultValue = "") String filter_issuer,
            @RequestParam(defaultValue = "") String filter_status,
            @RequestParam(defaultValue = "") String filter_team,
            @RequestParam(defaultValue = "") String filter_window,
            @RequestParam(defaultValue = "false") boolean filter_insecure,
            @RequestParam(required = false) Integer filter_tier,
            @RequestParam(defaultValue = "") String filter_port,
            @RequestParam(defaultValue = "") String filter_fp,
            @RequestParam(defaultValue = "") String filter_trust,
            @RequestParam(defaultValue = "") String filter_grade,
            @RequestParam(defaultValue = "") String filter_pqc,
            @RequestParam(defaultValue = "") String filter_tls,
            @RequestParam(defaultValue = "") String cols,
            @RequestParam(defaultValue = "mine") String scope,
            HttpSession session, jakarta.servlet.http.HttpServletRequest request) {
        var q = new com.sitemonitor.dto.CertListQuery(1, 5000, sort_by, sort_dir,
                filter_domain, filter_issuer, filter_status, filter_team, filter_window, filter_insecure,
                filter_tier, filter_port, filter_fp, filter_trust, filter_grade, filter_pqc, filter_tls);
        List<String> colList = java.util.Arrays.stream(cols.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        // Kapsam listeyle AYNI (2026-09-26): ekranda "Tüm takımlar" seçiliyken indirilen dosya da o kümedir.
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        String csv = certService.exportCsv(q, listScope(session, scope), colList);
        int rows = Math.max(0, (int) csv.chars().filter(ch -> ch == '\n').count() - 1);   // başlık hariç satır sayısı (CRLF sonlu)
        auditService.recordAction("CERT_LIST_EXPORT", session, request, "CERTIFICATE", "export",
                "{\"rows\":" + rows + ",\"status\":\"" + filter_status.replace("\"", "") + "\",\"window\":\""
                + filter_window.replace("\"", "") + "\",\"team\":\"" + filter_team.replace("\"", "")
                + "\",\"scope\":\"" + (all ? "all" : "mine") + "\"}");
        String fname = "sertifikalar-" + now().substring(0, 10) + ".csv";
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"" + fname + "\"")
                .header("Content-Type", "text/csv; charset=utf-8")
                .body(csv);
    }

    @GetMapping("/warnings")
    public ResponseEntity<Map<String, Object>> getWarnings(HttpSession session) {
        List<CertificateDto> warnings = certService.getWarningsForTeams(SessionScope.monitoringViewTeamIds(session));
        return ok(Map.of("success", true, "data", warnings, "count", warnings.size(), "timestamp", now()));
    }

    /**
     * Domain-anahtarlı uçlar için takım denetimi: kayıt ENVANTERDE olmalı ve kullanıcının görüş
     * kapsamında bulunmalı. Eskiden bu uçların hiçbirinde denetim yoktu — herhangi bir takımın
     * kullanıcısı başka takımın sertifika geçmişini/alarmlarını okuyabiliyordu.
     * (MonitoringController.readDomain kendi-kapsam dalıyla aynı kural.)
     */
    private CertificateInventory requireViewableDomain(HttpSession session, String domain) {
        var inv = inventoryRepo.findByDomain(domain)
                .orElseThrow(() -> new java.util.NoSuchElementException("Domain envanterde bulunamadı: " + domain));
        if (SessionScope.canView(session, inv.getTeamId())) return inv;
        if (inv.getUgTeamId() != null && SessionScope.canView(session, inv.getUgTeamId())) return inv;
        // Anlık kontrol = ÇALIŞTIRMA: erişim paylaşımında EXECUTE+ (2026-10-12)
        List<Long> exec = SessionScope.grantExecuteTeamIds(session);
        if (inv.getTeamId() != null && exec.contains(inv.getTeamId())) return inv;
        if (inv.getUgTeamId() != null && exec.contains(inv.getUgTeamId())) return inv;
        throw new SecurityException("Bu domain'i görüntüleme yetkiniz yok");
    }

    /**
     * {@link #requireViewableDomain}'in İZLEME OKUMA hâli (2026-10-04): alan adının alarm listesi gibi SALT OKUMA uçları —
     * 7/24 operatörü her takımınkini okur. Anlık kontrol ({@code /check}, dış bağlantı + kayıt) özgün kapıda kalır.
     */
    private CertificateInventory requireMonitoringViewableDomain(HttpSession session, String domain) {
        var inv = inventoryRepo.findByDomain(domain)
                .orElseThrow(() -> new java.util.NoSuchElementException("Domain envanterde bulunamadı: " + domain));
        if (SessionScope.canViewMonitoring(session, inv.getTeamId())) return inv;
        if (inv.getUgTeamId() != null && SessionScope.canViewMonitoring(session, inv.getUgTeamId())) return inv;
        throw new SecurityException("Bu domain'i görüntüleme yetkiniz yok");
    }

    /**
     * {@link #requireViewableDomain}'in SALT OKUMA kardeşi (2026-09-26, org geneli görünürlük): ayar açıksa
     * başka takımın silinmemiş kaydı da okunur. YALNIZ hiçbir şey yazmayan uçlarda kullanılır (kart geçmişi,
     * SSL sekmesinin canlı önizlemesi). Anlık kontrol ({@code /check}) ve alarm listesi özgün kapıda kalır.
     */
    private CertificateInventory requireReadableDomain(HttpSession session, String domain) {
        var inv = inventoryRepo.findByDomain(domain)
                .orElseThrow(() -> new java.util.NoSuchElementException("Domain envanterde bulunamadı: " + domain));
        if (SessionScope.canViewMonitoring(session, inv.getTeamId())) return inv;
        if (inv.getUgTeamId() != null && SessionScope.canViewMonitoring(session, inv.getUgTeamId())) return inv;
        if (inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv)) return inv;
        throw new SecurityException("Bu domain'i görüntüleme yetkiniz yok");
    }

    /**
     * Sertifika penceresinin kart geçmişi. Zarf ayrıca kaydın GÜNCEL 7/24 alanlarını taşır ({@code noc_notify},
     * {@code noc_group_ids} — 2026-09-28, pencere başlığındaki 7/24 göstergesi): geçmiş satırları kontrol kaydıdır
     * (envanter birleşimi yok), kayıt durumu ise yetki kapısının ZATEN okuduğu envanter satırından gelir — ek sorgu yok.
     * Biçim listelerle aynı ({@code CertificateService.applyNoc}): null kolon = kapalı, boş liste = varsayılan gruplar.
     */
    /** {@code /history/{domain}} varsayılan / en çok satır sayısı (eski davranış: 30). */
    static final int HISTORY_DEFAULT_LIMIT = 30;

    /**
     * Alan adının son kontrol kayıtları. {@code limit} (isteğe bağlı, 2026-11-06 performans PF4 D4): sertifika penceresinin
     * 30 sn'lik sessiz yoklaması yalnız EN SON kaydı kullanıyor → {@code ?limit=1}. Verilmezse 30 (eski istemci aynı yanıtı
     * alır); 1–30 aralığına sıkıştırılır (daha büyük değer 30, sıfır / negatif 1).
     */
    @GetMapping("/history/{domain}")
    public ResponseEntity<Map<String, Object>> getHistory(@PathVariable String domain,
                                                          @RequestParam(required = false) Integer limit,
                                                          HttpSession session) {
        CertificateInventory inv = requireReadableDomain(session, domain);
        int rows = limit == null ? HISTORY_DEFAULT_LIMIT : Math.max(1, Math.min(HISTORY_DEFAULT_LIMIT, limit));
        List<CertificateDto> history = certService.getHistory(domain, rows);
        return ok(Map.of("success", true, "domain", domain, "data", history, "timestamp", now(),
                "noc_notify", Boolean.TRUE.equals(inv.getNocNotify()),
                "noc_group_ids", com.sitemonitor.service.noc.NocGroupIds.parse(inv.getNocGroupIds())));
    }

    @GetMapping("/history/{domain}/alerts")
    public ResponseEntity<Map<String, Object>> getDomainAlerts(@PathVariable String domain, HttpSession session) {
        // Alarm Geçmişi'yle AYNI izin (2026-10-22, hata avı ALERTS-17): bu uç alarm satırlarını izin sorgusuz veriyordu.
        permissionService.require(session, "alerts.read", "view");
        CertificateInventory inv = requireMonitoringViewableDomain(session, domain);
        List<AlertEvent> alerts = alertEventRepository.findByDomainOrderByCreatedAtDesc(domain);
        // Kaydı YALNIZ takım erişim paylaşımıyla okuyan kişi (kendi kapsamı / 7/24 değil) bilgilendirilen eskalasyon
        // kişilerini (ad / e-posta / rol) görmez — paylaşım izlemeleri açar, takımın insanlarını değil. Varlıklar bağlamdan
        // kopuk (open-in-view kapalı): değişiklik kaydedilmez.
        // D2 (son inceleme 2026-10-22): karar ALARMIN SAHİBİNE göre (AlertOwnership, eylem kapılarıyla aynı yüklem) — liste
        // alan adının bütün alarmlarını taşır; aynı host'taki başka takımın BAĞIMSIZ alarmı (Ping / HTTP …) envanter takımının
        // üyesine o takımın kişilerini gösteriyordu. Sahipsiz alarmın kişileri yalnız tüm izlemeyi görene (7/24, global).
        for (AlertEvent a : alerts) {
            java.util.Set<Long> owners = com.sitemonitor.service.AlertOwnership.ownerTeamIds(a, inv.getTeamId(), inv.getUgTeamId());
            boolean ownRead = owners.isEmpty() ? SessionScope.canViewMonitoringOwn(session, null)
                    : owners.stream().anyMatch(t -> SessionScope.canViewMonitoringOwn(session, t));
            if (!ownRead) a.setNotifiedContacts(null);
        }
        return ok(Map.of("success", true, "domain", domain, "data", alerts, "timestamp", now()));
    }

    /**
     * Tek domain için elle kontrol (dashboard kartındaki ▶ ve toplu "Şimdi Kontrol Et" bunu kullanır).
     * YETKİ: domain envanterde OLMALI ve görüş kapsamında bulunmalı. Eskiden hiçbir denetim yoktu ve
     * her oturumlu kullanıcı (AUDIT dahil) rastgele bir host için dış bağlantı açtırıp, ensureInInventory
     * ile envantere KALICI kayıt ekletip evictAllCaches ile tüm cache'leri boşaltabiliyordu.
     * Kayıt zaten var olduğu için ensureInInventory de kaldırıldı (envanter kirlenmesi kapandı).
     */
    @GetMapping("/check/{domain}")
    public ResponseEntity<Map<String, Object>> checkDomain(@PathVariable String domain, HttpSession session) {
        CertificateInventory inv = requireViewableDomain(session, domain);
        // Elle yüklenen sertifika (2026-10-06): ağa ÇIKILMAZ — geçerli sürüm çevrim-dışı değerlendirilir, yalnız kapanış
        // uzlaştırması (elle kontrol alarm açmaz). Yanıt biçimi aynı.
        if (inv.isManual()) return manualCheckResponse(inv, "manual");
        boolean forceProxy = Boolean.TRUE.equals(inv.getUseProxy());
        String tlsOverride = inv.getTlsMode();
        // Envanterdeki GERÇEK port (zamanlayıcı da böyle yapıyor); 443'e sabitlemek 8443 gibi
        // portlardaki sertifikayı yanlış hedeften okutuyor ve UI'da yanlış port gösteriyordu.
        int port = inv.getPort() != null ? inv.getPort() : 443;
        Map<String, Object> result = new LinkedHashMap<>(
                checkerService.check(domain, port, forceProxy, tlsOverride, inv.getTimeoutSeconds()));
        result.put("run_id", "manual");
        result.put("port", port);
        certService.saveResult(result);
        // Manuel tetiklemede de cache evict gerekiyor (saveResult'tan kaldırıldı)
        certService.evictAllCaches();
        return ok(Map.of("success", true, "data", result, "timestamp", now()));
    }

    /**
     * Ad-hoc SERTIFIKA testi — envanter formundaki "Test et" dugmesi. KAYIT OLUSTURMAZ,
     * alarm URETMEZ, cache bosaltmaz.
     *
     * <p><b>Neden yeni bir uc.</b> Form "Test et"e basinca {@code DiagnosticsModal}'i aciyordu,
     * yani basliktaki "Tanilama" ile BIREBIR ayni isi yapiyordu: iki etiketli tek eylem, ve
     * sertifikanin kendisi (veren / bitis / kalan gun) hic test edilmiyordu. Dokuz izleme
     * formunun sozlesmesi ise "yazilan degerlerle gercek kontrolu kosur, sonucu formda goster".
     *
     * <p><b>Neden {@code check-preview} yetmedi.</b> O uc portu/TLS modunu/proxy'yi ENVANTERDEN
     * okuyor; envanterde OLMAYAN yeni bir kayit icin formda yazilan 8443 dikkate alinmiyor ve
     * kullanici 443'un sertifikasini goruyordu. Test, kaydedilecek olan degerlerin AYNISIYLA
     * kosmali -- yoksa testin dogruladigi sey kaydedilen sey degildir.
     *
     * <p>Emsal: {@code POST /monitoring/dns/test}. Yetki envanteri duzenleme yetkisidir
     * ({@code inventory.crud/edit}) -- serbest arama kutusundaki {@code check-preview}'dan
     * daha DAR: bu uc keyfi host:port'a canli el sikismasi actirabildigi icin oturum
     * yetmemeli. Hedef {@code CertificateCheckerService.check} icinde SsrfGuard'dan gecer.
     */
    @PostMapping("/certificates/test")
    public ResponseEntity<Map<String, Object>> testCertificate(
            @RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");

        Object rawDomain = body.get("domain");
        String domain = rawDomain == null ? "" : rawDomain.toString().trim();
        if (domain.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "domain zorunlu"));
        }
        // Kullanici "https://x.example.com/yol" yapistirabilir; ciplak host'a indir (form da boyle kaydeder).
        String host = com.sitemonitor.util.MonitorUrls.hostOrNull(domain);
        if (host != null && !host.isBlank()) domain = host;

        int port = 443;
        if (body.get("port") instanceof Number pn) port = pn.intValue();
        else if (body.get("port") != null && !body.get("port").toString().isBlank()) {
            try { port = Integer.parseInt(body.get("port").toString().trim()); } catch (NumberFormatException ignored) { /* 443 */ }
        }
        if (port < 1 || port > 65535) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "Gecersiz port: " + port));
        }

        boolean useProxy = Boolean.TRUE.equals(body.get("useProxy"))
                || "true".equalsIgnoreCase(String.valueOf(body.get("useProxy")));
        Object tlsRaw = body.get("tlsMode");
        String tlsMode = (tlsRaw == null || tlsRaw.toString().isBlank()) ? null : tlsRaw.toString().trim();
        Integer timeout = null;
        if (body.get("timeoutSeconds") instanceof Number tn) timeout = tn.intValue();

        // Denetim el sikismasindan ONCE: bu uc keyfi host:port'a canli TLS baglantisi actirir
        // (javadoc'un kendisi bunu "oturum yetmemeli" diye isaretliyor). Baglanti timeout'a
        // dusse de "kim neye baktirdi" sorusu cevaplanabilmeli.
        auditService.recordAction("MONITOR_TEST", session, "CERTIFICATE", "test",
                com.sitemonitor.service.AuditDetail.of("domain", domain, "port", port,
                        "use_proxy", useProxy, "tls_mode", tlsMode), null);

        Map<String, Object> r = new LinkedHashMap<>(checkerService.check(domain, port, useProxy, tlsMode, timeout));
        // Testin NE ILE kostugu yanitta durur: kullanici "hangi porta baktin" diye sormasin.
        r.put("port", port);
        return ok(Map.of("success", true, "data", r, "timestamp", now()));
    }

    /**
     * SSL Checker önizlemesi — envanterde OLMAYAN domainler de sorgulanabilir (Dashboard'daki
     * serbest arama kutusu bunu kullanır), bu yüzden takım kapsamı UYGULANMAZ.
     *
     * <p><b>Port düzeltmesi:</b> port 443'e sabitlenmişti; oysa proxy ve TLS modu zaten envanterden
     * okunuyordu. 8443 gibi bir portta duran envanter kaydında önizleme YANLIŞ hedefin
     * sertifikasını gösteriyordu (manuel kontrol yolu bunu doğru yapıyor, iki yüzey ayrışmıştı).
     * Envanterde yoksa 443 varsayılanı sürer.
     */
    @GetMapping("/check-preview/{domain}")
    public ResponseEntity<Map<String, Object>> previewDomain(@PathVariable String domain, HttpSession session) {
        // Kardeşi /check/{domain} requireViewableDomain ile korunuyordu; bu uç HİÇ oturum almıyordu:
        // herhangi bir rol/takım başka takımın envanter satırının canlı TLS sonucunu (port/proxy/TLS
        // modu dâhil) okuyabiliyordu. Envanterde varsa takım kapsamı; yoksa ad-hoc SSL Checker
        // (dashboard) için yalnız rol kapısı — SsrfGuard check() içinde zaten uygulanıyor.
        permissionService.require(session, "inventory.list", "view");
        var inv = inventoryRepo.findByDomain(domain);
        // 2026-09-26: salt okuma kapısı — detay penceresinin SSL sekmesi (çözülen IP'ler dâhil) başka takımın
        // kaydında da açılır. Önizleme HİÇBİR ŞEY yazmaz (kayıt/önbellek/denetim yok); aynı el sıkışma envanterde
        // OLMAYAN her host için zaten herkese açık. Kalıcı "şimdi kontrol et" (/check) özgün kapıda kalır.
        if (inv.isPresent()) requireReadableDomain(session, domain);
        // Elle yüklenen sertifikanın ağ adresi yok (takip adı) — canlı el sıkışma anlamsız (2026-10-06). 2026-10-07: SSL
        // sekmesi manuel kayıtta da var; önizleme geçerli sürümün ÇEVRİM-DIŞI değerlendirmesidir (aynı sonuç haritası,
        // via=upload) — kayıt / alarm / önbellek boşaltma YOK. Ağ satırının yolu aşağıda birebir aynı.
        if (inv.isPresent() && inv.get().isManual()) return manualPreviewResponse(inv.get());
        boolean forceProxy = inv.map(ci -> Boolean.TRUE.equals(ci.getUseProxy())).orElse(false);
        String tlsOverride = inv.map(ci -> ci.getTlsMode()).orElse(null);
        int port = inv.map(CertificateInventory::getPort).filter(p -> p != null && p > 0).orElse(443);
        Map<String, Object> result = new LinkedHashMap<>(checkerService.check(domain, port, forceProxy,
                tlsOverride, inv.map(CertificateInventory::getTimeoutSeconds).orElse(null)));
        result.put("port", port);
        // 2026-09-28 (SSL Kontrol sekmesi yeniden tasarımı): sekmenin hostname / protokol / şifre / imza / anahtar
        // satırları ve "Güvensiz" hükmü SUNUCUDAN gelir — kart rozeti, Sağlık sekmesi ve Zayıf Algoritma Raporu ile
        // AYNI kural (CertificateHealthRules). Arayüz ikinci bir kural yazmıyor: eskiden istemci jokeri gevşek
        // eşliyordu (*.example.com → a.b.example.com "kapsanıyor"), kart aynı sertifikaya "Güvensiz" derken.
        // El sıkışması olmayan hata sonucunda değerlendirme EKLENMEZ (ölçülmemişi hükme çevirmeyiz).
        // Paket K-A (2026-12-25): saklanan derin kuantum ölçümü (grup matrisi, HRR, düğümler) — canlı önizleme bunu
        // ölçmez; envanter satırının son ölçümü eklenir, hüküm ona göre (taslak grup, düğümler). Ölçüm düğmesi yetkisi.
        com.sitemonitor.service.crypto.PqcReadiness.Deep deep = com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE;
        if (inv.isPresent()) {
            try {
                var lc = latestCheckRepo.findById(domain).orElse(null);
                if (lc != null) deep = putPqDeep(result, lc.getPqGroups(), lc.getPqNodes(), lc.getPqDeepAt());
            } catch (RuntimeException e) {
                log.debug("Önizleme için derin kuantum ölçümü okunamadı ({}): {}", domain, e.getMessage());
            }
            result.put("pq_deep_can_measure", PqDeepController.canMeasure(permissionService, session, inv.get()));
        }
        if (!"error".equals(result.get("status"))) putPreviewAssessment(domain, result, deep);
        return ok(Map.of("success", true, "data", result, "timestamp", now()));
    }

    /**
     * Saklanan derin ölçümü önizleme haritasına yazar ({@code pq_groups}, {@code pq_hrr}, {@code pq_nodes},
     * {@code pq_deep_at}, {@code pq_deep_stale}) ve hükme girecek gerçekleri döner. Ölçüm yok → hiçbir anahtar.
     */
    static com.sitemonitor.service.crypto.PqcReadiness.Deep putPqDeep(Map<String, Object> result, String groupsJson,
                                                                       String nodesJson, String measuredAt) {
        com.sitemonitor.dto.CertificateDto d = new com.sitemonitor.dto.CertificateDto().applyPqDeep(groupsJson, nodesJson, measuredAt);
        if (d.getPqGroups() != null) result.put("pq_groups", d.getPqGroups());
        if (d.getPqHrr() != null) result.put("pq_hrr", d.getPqHrr());
        if (d.getPqNodes() != null) result.put("pq_nodes", d.getPqNodes());
        if (d.getPqDeepAt() != null) result.put("pq_deep_at", d.getPqDeepAt());
        if (d.getPqDeepStale() != null) result.put("pq_deep_stale", d.getPqDeepStale());
        return d.getPqDeepFacts();
    }

    /**
     * check-preview değerlendirmesi — yalnız ölçülen alanlardan. Her satır {@code OK|WARN|FAIL|UNKNOWN}
     * (CertificateHealthRules.Status); ölçülmeyen alan UNKNOWN döner, FAIL değil. {@code security_flags} kartın
     * "Güvensiz" rozetiyle aynı liste (HOSTNAME_MISMATCH / UNTRUSTED_CA).
     */
    static void putPreviewAssessment(String domain, Map<String, Object> result) {
        putPreviewAssessment(domain, result, com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE);
    }

    /** {@link #putPreviewAssessment(String, Map)} + saklanan derin kuantum gerçekleri (paket K-A). */
    static void putPreviewAssessment(String domain, Map<String, Object> result,
                                     com.sitemonitor.service.crypto.PqcReadiness.Deep deep) {
        List<String> san = result.get("san") instanceof List<?> l
                ? l.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                : List.of();
        String tls = result.get("tls_version") instanceof String s ? s : null;
        String cipher = result.get("cipher_suite") instanceof String s ? s : null;
        String sigAlg = result.get("signature_algorithm") instanceof String s ? s : null;
        String keyAlg = result.get("public_key_algorithm") instanceof String s ? s : null;
        Integer keySize = result.get("public_key_size") instanceof Number n ? n.intValue() : null;
        String trust = result.get("trust_status") instanceof String s ? s : null;
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("hostname", CertificateHealthRules.sanCoverage(domain, san).name());
        a.put("protocol", CertificateHealthRules.protocolStatus(tls).name());
        a.put("protocol_latest", CertificateHealthRules.isLatestProtocol(tls));
        a.put("cipher", CertificateHealthRules.cipherStatus(cipher).name());
        a.put("pfs", CertificateHealthRules.pfsStatus(tls, cipher).name());
        a.put("signature", CertificateHealthRules.signatureStatus(sigAlg).name());
        a.put("key_size", CertificateHealthRules.keySizeStatus(keyAlg, keySize).name());
        result.put("assessment", a);
        result.put("security_flags", CertificateHealthRules.securityFlags(domain, san, trust));
        putPqcReadiness(result, false, deep);
    }

    /**
     * Kuantum geçişi hazırlığı (2026-12-11, paket D2): önizleme haritasına liste satırıyla AYNI kural
     * ({@link com.sitemonitor.service.crypto.PqcReadiness#evaluate}) — sertifika penceresinin SSL sekmesindeki özet kartı
     * bunu okur. Yüklenen sertifikada anahtar değişimi ölçülemez ({@code NOT_APPLICABLE}). Hiçbir şey yazmaz.
     */
    static void putPqcReadiness(Map<String, Object> result, boolean manual) {
        putPqcReadiness(result, manual, com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE);
    }

    /** {@link #putPqcReadiness(Map, boolean)} + derin gerçekler (taslak grup, düğümler; paket K-A). */
    static void putPqcReadiness(Map<String, Object> result, boolean manual,
                                com.sitemonitor.service.crypto.PqcReadiness.Deep deep) {
        com.sitemonitor.service.crypto.PqcReadiness.Result p = com.sitemonitor.service.crypto.PqcReadiness.evaluate(
                result.get("chrome_p256_ca") instanceof String s ? s : null,
                result.get("pq_key_exchange") instanceof String s ? s : null,
                result.get("tls13_supported") instanceof Boolean b ? b : null,
                result.get("public_key_algorithm") instanceof String s ? s : null,
                result.get("public_key_size") instanceof Number n ? Integer.valueOf(n.intValue()) : null,
                manual,
                result.get("pq_hello_compat") instanceof String s ? s : null,
                deep == null ? com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE : deep);
        result.put("pqc_level", p.level());
        if (!p.reasons().isEmpty()) result.put("pqc_reasons", p.reasons());
        // Paket K-A: yaprağın imzası ML-DSA / SLH-DSA mı (imzalayan CA'nın anahtarı) — yalnız bilgi
        com.sitemonitor.service.crypto.PqSignatureAlgs.put(result,
                result.get("signature_algorithm") instanceof String s ? s : null);
    }

    // NOT: eski /api/activity (yalnız sertifika, run-id gruplu) → yeni birleşik ActivityController devraldı
    // (tüm izleme türleri, sayfalı/filtreli, takım-izole). certService.getActivityLog artık kullanılmıyor.

    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> getStats(HttpSession session) {
        return ok(Map.of("success", true, "data", certService.getStatsForTeams(SessionScope.monitoringViewTeamIds(session)), "timestamp", now()));
    }

    /**
     * Yönetici özeti (2026-09-12, #20): KPI + takım karşılaştırması + 30 gün delta. Kapsam viewTeamIds.
     *
     * <p>2026-11-13: bellekli (kapsam × alarm izni; {@code fresh=1} en fazla 5 sn'de bir yeniden hesaplar). Alarm sayıları
     * yalnız {@code alerts.read/view} iznine — yoksa {@code alerts.visible=false} ve takım satırlarında alarm null (Bugün
     * paneliyle aynı kural; eskiden izinsiz kullanıcı da alarm sayısını görüyordu).
     */
    @GetMapping("/stats/executive")
    public ResponseEntity<Map<String, Object>> getExecutiveStats(@RequestParam(value = "fresh", required = false) String fresh,
                                                                 HttpSession session) {
        // Bellek anahtarı = izleme görüş kapsamı (yüklem yalnız kapsama bağlı: canViewMonitoring ⇔ monitoringViewTeamIds)
        List<Long> scope = SessionScope.monitoringViewTeamIds(session);
        String key = com.sitemonitor.util.TtlMemo.scopeKey(scope == null, scope);
        boolean alerts = permissionService.allows(session, "alerts.read", "view");
        // En kötü SLA satırının izleme adı / kimliği yalnız izleme okuma izniyle (inceleme 2026-11-13)
        boolean monitors = permissionService.allows(session, "monitoring.read", "view");
        return ok(Map.of("success", true, "data", executiveStatsService.build(teamId -> SessionScope.canViewMonitoring(session, teamId),
                alerts, monitors, key, isFreshParam(fresh)), "timestamp", now()));
    }

    /** {@code fresh=1|true} — sayfanın Yenile düğmesi. */
    static boolean isFreshParam(String v) {
        return v != null && ("1".equals(v.trim()) || "true".equalsIgnoreCase(v.trim()));
    }

    /**
     * Zamanında yenileme oranı (2026-11-13, İstatistikler #11): son 3 / 6 / 12 ayda süresi DOLMADAN yapılan yenilemeler ÷
     * (yenilemeler + yenilenmeden dolanlar) — aylık yönetici özetinin kuralı ({@code RenewalTimelinessSection}). Kapsam:
     * SY ya da UG takımı görülebilen aktif envanter.
     */
    @GetMapping("/stats/renewal-timeliness")
    public ResponseEntity<Map<String, Object>> getRenewalTimeliness(HttpSession session) {
        List<Long> scope = SessionScope.monitoringViewTeamIds(session);
        String key = com.sitemonitor.util.TtlMemo.scopeKey(scope == null, scope);
        if (renewalTimelinessStats == null) return ResponseEntity.status(503).body(Map.of("success", false, "code", "DB_UNAVAILABLE",
                "error", com.sitemonitor.util.Msg.t("Yenileme istatistiği şu an hesaplanamıyor.", "Renewal statistics are not available right now.")));
        return ok(Map.of("success", true, "data",
                renewalTimelinessStats.build(teamId -> SessionScope.canViewMonitoring(session, teamId), key), "timestamp", now()));
    }

    /**
     * Sertifika sağlığının 90 günlük günlük serisi (2026-11-13, İstatistikler #12). Kurum serisi yalnız tüm izlemeyi gören
     * kullanıcıya; kapsamlı kullanıcı görebildiği TEK takımın serisini seçer ({@code team}; boşsa ilk görünür takım).
     * Görülemeyen takım → 403.
     */
    @GetMapping("/stats/health-series")
    public ResponseEntity<Map<String, Object>> getHealthSeries(@RequestParam(defaultValue = "90") int days,
                                                               @RequestParam(required = false) String team,
                                                               HttpSession session) {
        boolean global = SessionScope.seesAllMonitoring(session);
        Long teamId = null;
        if (team != null && !team.isBlank() && !"org".equals(team.trim())) {
            try { teamId = Long.valueOf(team.trim()); }
            catch (NumberFormatException e) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("team",
                        com.sitemonitor.util.Msg.t("Geçersiz takım.", "Invalid team."));
            }
            final Long tid = teamId;
            if (!SessionScope.canViewMonitoring(session, tid)) {
                return ResponseEntity.status(org.springframework.http.HttpStatus.FORBIDDEN).body(Map.of("success", false,
                        "message", com.sitemonitor.util.Msg.t("Bu takımı görüntüleme yetkiniz yok.", "You are not allowed to view this team.")));
            }
        }
        if (certHealthDailyService == null) return ResponseEntity.status(503).body(Map.of("success", false, "code", "DB_UNAVAILABLE",
                "error", com.sitemonitor.util.Msg.t("Sağlık serisi şu an okunamıyor.", "The health series is not available right now.")));
        return ok(Map.of("success", true, "data",
                certHealthDailyService.series(days, teamId, global, tid -> SessionScope.canViewMonitoring(session, tid)), "timestamp", now()));
    }

    /**
     * "Son 7 günde ne değişti" (2026-09-12, #7). Alarm sayıları yalnız {@code alerts.read/view} iznine (hata taraması
     * 2026-11-13): yoksa {@code alerts_opened} / {@code alerts_resolved} null + {@code alerts_visible=false}.
     */
    @GetMapping("/stats/changes")
    public ResponseEntity<Map<String, Object>> getRecentChanges(@RequestParam(defaultValue = "7") int days, HttpSession session) {
        // Bellek anahtarı = izleme görüş kapsamı (yüklem yalnız kapsama bağlı: canViewMonitoring ⇔ monitoringViewTeamIds)
        List<Long> scope = SessionScope.monitoringViewTeamIds(session);
        String key = com.sitemonitor.util.TtlMemo.scopeKey(scope == null, scope);
        boolean alerts = permissionService.allows(session, "alerts.read", "view");
        return ok(Map.of("success", true, "data", executiveStatsService.recentChanges(days,
                teamId -> SessionScope.canViewMonitoring(session, teamId), alerts, key), "timestamp", now()));
    }

    /**
     * Takım kırılımı (İstatistik sekmesinin TEK tüketicisi). {@code view=domains} (2026-11-13, performans): istemci yalnız
     * takımların alan adı listelerini okuyor — takım başına dört istatistik nesnesi kurulmadan yalnız
     * {@code {team_id, team_name, sy_domains, ug_domains}} döner ({@code mode=domains}). Parametresiz çağrı eski biçimi
     * verir (dağıtım sırasında eski sürüm arayüzü bozulmasın).
     */
    @GetMapping("/stats/teams")
    public ResponseEntity<Map<String, Object>> getTeamStats(@RequestParam(value = "view", required = false) String view,
                                                            HttpSession session) {
        List<Long> scope = SessionScope.monitoringViewTeamIds(session);
        if ("domains".equals(view)) {
            return ok(Map.of("success", true, "data", certService.getTeamDomainLists(scope), "timestamp", now()));
        }
        if (scope == null) {  // global admin / AUDIT / 7/24 operatörü → all teams
            return ok(Map.of("success", true, "data", certService.getAllTeamsBreakdownStats(), "timestamp", now()));
        }
        if (scope.isEmpty()) return ok(Map.of("success", true, "data", Map.of(), "timestamp", now()));
        // Tek takım ve o takım oturumun BİRİNCİL takımı → kişisel döküm (değişmedi). Paylaşımla gelen tek takımın adı
        // oturumda yok (2026-10-12) → çok takımlı döküm adı kendisi çözer.
        if (scope.size() == 1 && java.util.Objects.equals(scope.get(0), SessionScope.primaryTeamId(session))) {
            String teamName = (String) session.getAttribute("teamName");
            return ok(Map.of("success", true, "data", certService.getTeamBreakdownStats(scope.get(0), teamName), "timestamp", now()));
        }
        // müdür / PO → per-team breakdown limited to their teams
        return ok(Map.of("success", true, "data", certService.getTeamsBreakdownStats(scope), "timestamp", now()));
    }

    @PostMapping("/scheduler/run")
    public ResponseEntity<Map<String, Object>> runScheduler(HttpSession session) {
        requireAdmin(session);
        permissionService.require(session, "scheduler.run", "execute");
        schedulerService.triggerManualCheck();   // raw Thread yerine havuz (F4, CPU denetimi)
        // triggerManualCheck() void doner; UYDURMA sayi yazmak yerine kapsam ve tetigin ELLE
        // oldugu yazilir — "zamanlanmis mi, insan mi tetikledi" denetimdeki asil sorudur.
        auditService.recordAction("SCHEDULER_RUN", session, "SCHEDULER", "certificate-sweep",
                com.sitemonitor.service.AuditDetail.of("scope", "certificate-sweep", "trigger", "manual"), null);
        return ok(Map.of("success", true, "message", "Check started", "timestamp", now()));
    }

    @GetMapping("/scheduler/status")
    public ResponseEntity<Map<String, Object>> schedulerStatus() {
        return ok(Map.of("success", true, "data", schedulerService.getStatus(), "timestamp", now()));
    }

    /** Public (authenticated) network status — minimal alarm flag + detected timestamp.
     *  Used by Dashboard banner so all logged-in users see an outage notice. */
    @GetMapping("/system/network-status")
    public ResponseEntity<Map<String, Object>> publicNetworkStatus() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("alarm",       schedulerService.isNetworkOutageActive());
        data.put("detected_at", schedulerService.getNetworkOutageDetectedAt());
        return ok(Map.of("success", true, "data", data, "timestamp", now()));
    }

    /** Past network outage events (most recent first). Used by Warnings page history section. */
    @GetMapping("/system/network-outage-history")
    public ResponseEntity<Map<String, Object>> networkOutageHistory(
            @RequestParam(defaultValue = "50") int limit) {
        int n = Math.min(Math.max(limit, 1), 200);
        List<Map<String, Object>> events = networkOutageRepo.findRecent(PageRequest.of(0, n))
                .stream().map(this::outageEventToMap).toList();
        return ok(Map.of("success", true, "events", events, "count", events.size(), "timestamp", now()));
    }

    private Map<String, Object> outageEventToMap(NetworkOutageEvent e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("detected_at", e.getDetectedAt());
        m.put("resolved_at", e.getResolvedAt());
        m.put("duration_ms", e.getDurationMs());
        m.put("network_errors", e.getNetworkErrors());
        m.put("total_checks", e.getTotalChecks());
        // Kaynak: null ⇒ sertifika sweep'i (eski kayıtlar). İzleme sweep'lerinin bastırması
        // 2026-08'den beri buraya yazılıyor; ayrılmazsa iki farklı olgu tek listede karışır.
        m.put("source", e.getSource() == null ? "CERT" : e.getSource());
        m.put("error_rate", e.getErrorRate());
        m.put("threshold", e.getThreshold());
        m.put("status", e.getStatus());
        return m;
    }

    /**
     * Rozet kumesi: acik ama bildirimi GITMEMIS alarmi olan domainler.
     *
     * <p>TAKIM KAPSAMI (A2): bu uc ve kardesi `/notifications/failure-domains` eskiden
     * `HttpSession` parametresi BILE almiyordu ve sistemdeki TUM takimlarin domain adlarini
     * donuyordu. Ayni sinifin diger uclari kapsamli: `/certificates` ve `/renewal-advice`
     * `SessionScope.viewTeamIds`, `/history/{domain}` ise `requireViewableDomain` kullaniyor.
     * Domain adi bu uründe izolasyon konusudur.
     *
     * <p>Gorunur davranis DEGISMEZ: arayuz bu listeleri yalniz `silentAlertDomains.has(cert.domain)`
     * seklinde bir arama kumesi olarak kullaniyor ve kart listesi zaten takim kapsamli geliyor —
     * yani suzulen adlar hicbir zaman ekrana cizilmiyordu, sadece yanitta sizyorlardi.
     */
    @GetMapping("/alerts/silent-domains")
    public ResponseEntity<Map<String, Object>> getSilentAlertDomains(HttpSession session) {
        List<String> domains = retainViewableDomains(session,
                alertEventRepository.findDomainsWithUnnotifiedOpenAlerts());
        return ok(Map.of("success", true, "data", domains, "timestamp", now()));
    }

    /** Domains whose last N consecutive mail delivery attempts (within {days}d) have all failed.
     *  Surfaced as a warning badge on the certificate card. Takim kapsami icin bkz.
     *  {@link #getSilentAlertDomains}. */
    @GetMapping("/notifications/failure-domains")
    public ResponseEntity<Map<String, Object>> getMailFailureDomains(
            @RequestParam(defaultValue = "3") int consecutive,
            @RequestParam(defaultValue = "7") int days,
            HttpSession session) {
        int c = Math.max(2, Math.min(consecutive, 10));
        int d = Math.max(1, Math.min(days, 90));
        List<String> domains = retainViewableDomains(session,
                extendedHealthService.findDomainsWithConsecutiveMailFailures(c, d));
        return ok(Map.of("success", true, "data", domains, "count", domains.size(), "timestamp", now()));
    }

    /**
     * {@link #requireViewableDomain} kuralinin LISTE karsiligi: birincil VEYA UG takimi gorus
     * kapsamindaysa domain kalir, degilse dusulur.
     *
     * <p>Envanterde HIC olmayan bir domain (ornegin standalone bir izlemenin alarmi) kapsamli
     * oturumda dusulur — takima baglanamayan bir adi gostermek, tekil kapinin reddettigi seyi
     * liste uzerinden vermek olurdu. Global goruntuleyici (admin/AUDIT) icin suzme yapilmaz.
     */
    private List<String> retainViewableDomains(HttpSession session, List<String> domains) {
        if (domains.isEmpty() || SessionScope.seesAllMonitoring(session)) return domains;   // + 7/24 operatörü (2026-10-04)
        List<Long> teams = SessionScope.viewTeamIdsWithGrants(session);   // + erişim paylaşımı (2026-10-12)
        // null/bos kapsam = hicbir takimi goremez (SessionScope.canView ile ayni sonuc).
        // Ayrica bos liste ile sorgu `IN ()` uretecegi icin depoya HIC gidilmemeli.
        if (teams == null || teams.isEmpty()) return List.of();
        java.util.Set<String> viewable = new java.util.HashSet<>(inventoryRepo.findDomainsForTeams(teams));
        return domains.stream().filter(viewable::contains).toList();
    }

    @GetMapping("/renewal-advice")
    public ResponseEntity<Map<String, Object>> getRenewalAdvice(HttpSession session) {
        List<Map<String, Object>> advice = certService.getRenewalAdviceForTeams(SessionScope.monitoringViewTeamIds(session));
        return ok(Map.of("success", true, "data", advice, "count", advice.size(), "timestamp", now()));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Returns null (ADMIN sees all) or the user's teamId. */
    private Long teamId(HttpSession session) {
        if ("ADMIN".equals(session.getAttribute("systemRole"))) return null;
        Object raw = session.getAttribute("teamId");
        if (raw == null) return null;
        return raw instanceof Long ? (Long) raw : Long.valueOf(raw.toString());
    }

    private void requireAdmin(HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) {   // global-only (müdür scoped-admin excluded)
            throw new SecurityException("Admin access required");
        }
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok(body);
    }

    private String now() {
        return ISO.format(Instant.now());
    }

    // ── Sertifika sağlık kontrol listesi ────────────────────────────────────

    /** Aynı domain için arka arkaya tazeleme isteklerini frenler (manuel tetik cooldown deseni). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> healthRefreshAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long HEALTH_REFRESH_COOLDOWN_MS = 30_000L;

    /**
     * Sertifika sağlık kontrol listesi — KALICI son kontrolden anında üretilir (K2).
     *
     * <p>Modal açılışı ağ beklemez: değerlendirme {@code latest_checks} satırından yapılır.
     * Canlı el sıkışması yalnız kullanıcı "Şimdi kontrol et" derse koşar (refresh ucu). Böylece
     * her kart tıklamasında izlenen sunucuya el sıkışma yükü binmez.
     *
     * <p>Kapsam: domain envanterde olmalı ve takımı kullanıcının görüş alanında olmalı; değilse
     * 404 + güvenlik olayı (403 "var ama giremezsin" bilgisini sızdırır).
     */
    @GetMapping("/certificates/{domain}/health")
    public ResponseEntity<Map<String, Object>> certificateHealth(
            @PathVariable String domain, HttpSession session, HttpServletRequest request) {
        // Salt okuma (2026-09-26): org geneli görünürlük açıksa başka takımın kaydının sağlık listesi de okunur.
        CertificateInventory inv = requireReadableForHealth(session, domain, request);
        if (inv == null) return notFoundBody();

        LatestCheck lc = latestCheckRepo.findById(domain).orElse(null);
        // DATA-9 (2026-10-22): host TAM eşleşmesi — LIKE %domain% başka host'un (www., internet…) sayfa izlemesini de
        // buluyor, "sayfa izlemesi ekleyin" önerisini yanlışlıkla gizliyordu.
        boolean hasPageMonitor = pageMonitorRepo.existsActiveForHost(domain);
        var result = healthService.evaluate(lc, inv, hasPageMonitor);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", domain);
        out.put("port", inv.getPort() != null ? inv.getPort() : 443);
        out.put("not_before", lc == null ? null : lc.getNotBefore());
        out.put("not_after", lc == null ? null : lc.getNotAfter());
        out.put("days_remaining", lc == null ? null : lc.getDaysRemaining());
        out.put("checked_at", lc == null ? null : lc.getCheckedAt());
        // Sıklaştırma (2026-12-03, S1 madde 2): neden varsa sıradaki kontrol bir sonraki saatlik tur; yoksa alan başına sıklık.
        String tightened = schedulerService.certTighteningReason(inv, lc);
        out.put("next_check_at", tightened != null
                ? schedulerService.nextCertificateSweepAt(domain, inv.getCheckIntervalHours(), true)
                : schedulerService.nextCertificateSweepAt(domain, inv.getCheckIntervalHours()));   // alan başına sıklık (2026-09-12)
        out.put("check_interval_hours", inv.getCheckIntervalHours());
        if (tightened != null) out.put("interval_tightened", tightened);
        out.put("tls_mode_used", lc == null ? null : lc.getTlsModeUsed());
        out.put("has_page_monitor", hasPageMonitor);
        out.put("ok_count", result.okCount());
        out.put("evaluated_count", result.evaluatedCount());
        out.put("rows", result.rows().stream().map(CertificateController::healthRowJson).toList());
        return ok(Map.of("success", true, "data", out, "timestamp", now()));
    }

    /**
     * "Şimdi kontrol et" — envanter PORTUYLA canlı kontrol koşar, sonucu kalıcılaştırır ve
     * güncellenmiş sağlık listesini döner.
     *
     * <p>Aynı domain için 30 sn'lik soğuma: düğmeye üst üste basmak izlenen sunucuya el sıkışma
     * yağmuru olmasın (mevcut manuel tetik deseni).
     */
    @PostMapping("/certificates/{domain}/health/refresh")
    public ResponseEntity<Map<String, Object>> refreshCertificateHealth(
            @PathVariable String domain, HttpSession session, HttpServletRequest request) {
        CertificateInventory inv = requireViewableForHealth(session, domain, request);
        if (inv == null) return notFoundBody();
        requireOperableForHealth(session, inv);

        long nowMs = System.currentTimeMillis();
        Long last = healthRefreshAt.get(domain);
        if (last != null && nowMs - last < HEALTH_REFRESH_COOLDOWN_MS) {
            long waitSec = (HEALTH_REFRESH_COOLDOWN_MS - (nowMs - last) + 999) / 1000;
            return ResponseEntity.status(429).body(Map.of("success", false,
                    "error", "Çok sık kontrol — " + waitSec + " sn sonra tekrar deneyin"));
        }
        healthRefreshAt.put(domain, nowMs);

        // Elle yüklenen sertifika (2026-10-06): ağ kontrolü ve uygulama katmanı yoklaması (HSTS/karışık içerik) YOK —
        // geçerli sürüm çevrim-dışı değerlendirilir (yalnız kapanış uzlaştırması).
        if (inv.isManual()) {
            if (manualCertEvaluation != null) manualCertEvaluation.evaluateNow(inv, "health-refresh");
            auditService.recordAction("CERT_HEALTH_REFRESH", session, "CERTIFICATE", domain,
                    com.sitemonitor.service.AuditDetail.of("domain", domain, "caches_evicted", true, "source", "MANUAL"), null);
            return certificateHealth(domain, session, request);
        }

        int port = inv.getPort() != null ? inv.getPort() : 443;
        Map<String, Object> result = new LinkedHashMap<>(checkerService.check(
                domain, port, Boolean.TRUE.equals(inv.getUseProxy()), inv.getTlsMode(),
                inv.getTimeoutSeconds()));
        result.put("run_id", "health-refresh");
        result.put("port", port);
        certService.saveResult(result);
        // Uygulama katmanı satırları (HSTS, karışık içerik) yalnız BURADA doldurulur — saatlik
        // süpürmeye eklenseydi tüm envanter için her saat HTML çekilirdi. Best-effort: bu
        // kontroller patlasa da sertifika tazelemesi tamamlanmış sayılır.
        try {
            // İzlemenin kendi vekil tercihi proba da geçer: yukarıdaki sertifika kontrolü
            // aynı tercihle koşuyor, ikisi ayrışırsa aynı domain için iki farklı cevap çıkar.
            appLayerProbe.refresh(domain, port, Boolean.TRUE.equals(inv.getUseProxy()));
        } catch (Exception e) {
            log.debug("Uygulama katmanı kontrolleri atlandı ({}): {}", domain, e.toString());
        }
        certService.evictAllCaches();
        auditService.recordAction("CERT_HEALTH_REFRESH", session, "CERTIFICATE", domain,
                com.sitemonitor.service.AuditDetail.of("domain", domain, "caches_evicted", true), null);

        return certificateHealth(domain, session, request);
    }

    /**
     * "Planlı yenilemeydi" onayı (2026-09-11). Sağlık listesindeki "sertifika değişti" uyarısı 7 gün
     * sarı kalıyor ve kullanıcıdan "planlı mıydı doğrula" istiyordu ama doğrulayacak yer yoktu.
     * Onay SABİTLENEN parmak izine bağlı kaydedilir (kim, ne zaman, hangi parmak izi): satır hemen
     * yeşile döner; pin yeniden değişirse onay o değişimi kapsamaz ve satır yeniden uyarır.
     *
     * <p>Kapsam: sağlık listesini görebilen VE o takımda işlem yapabilen ({@code canOperateTeam}) +
     * {@code inventory.crud/edit} (2026-09-28, A11 — salt-okur AUDIT onaylayamaz). 409: onaylanacak değişim yok
     * ya da sunulan sertifika sabitlenenden farklı (araya girme imzası — bu bir yenileme değildir,
     * onaylanamaz; önce incelenmeli).
     */
    @PostMapping("/certificates/{domain}/health/confirm-renewal")
    public ResponseEntity<Map<String, Object>> confirmCertificateRenewal(
            @PathVariable String domain, HttpSession session, HttpServletRequest request) {
        // Onay bir KAYIT yazımıdır (uyarıyı yeşile çevirir) → envanter düzenleme izni; salt-okur AUDIT'te yok (A11).
        permissionService.require(session, "inventory.crud", "edit");
        CertificateInventory inv = requireViewableForHealth(session, domain, request);
        if (inv == null) return notFoundBody();
        // Onay bir KAYIT yazımıdır → erişim paylaşımında EDIT+ (2026-10-12); EXECUTE yalnız yenilemeyi açar.
        if (!SessionScope.canOperateTeam(session, inv.getTeamId())) throw new SecurityException(OPERATE_DENIED.get());

        LatestCheck lc = latestCheckRepo.findById(domain).orElse(null);
        String pinned = lc == null ? null : lc.getPinnedFingerprint();
        if (pinned == null || pinned.isBlank() || lc.getFingerprintChangedAt() == null) {
            return ResponseEntity.status(409).body(Map.of("success", false, "error", com.sitemonitor.util.Msg.t(
                    "Onaylanacak bir sertifika değişimi yok", "There is no certificate change to confirm")));
        }
        String served = lc.getFingerprint();
        if (served != null && !served.isBlank() && !pinned.equalsIgnoreCase(served)) {
            return ResponseEntity.status(409).body(Map.of("success", false, "error", com.sitemonitor.util.Msg.t(
                    "Sunulan sertifika sabitlenenden farklı — bu bir yenileme değil, önce inceleyin",
                    "The served certificate differs from the pinned one — this is not a renewal, investigate first")));
        }

        Object u = session != null ? session.getAttribute("username") : null;
        String actor = u != null ? u.toString() : "anonymous";
        lc.setFingerprintAckAt(now());
        lc.setFingerprintAckBy(actor);
        lc.setFingerprintAckFingerprint(pinned);
        latestCheckRepo.save(lc);
        certService.evictAllCaches();
        auditService.recordAction("CERT_RENEWAL_CONFIRMED", session, "CERTIFICATE", domain,
                com.sitemonitor.service.AuditDetail.of("domain", domain, "fingerprint", pinned,
                        "previous_fingerprint", lc.getPreviousFingerprint(),
                        "changed_at", lc.getFingerprintChangedAt()), null);

        return certificateHealth(domain, session, request);
    }

    /**
     * Envanter kaydını takım kapsamıyla döndürür; yetkisizse güvenlik olayı yazıp null döner (404).
     *
     * <p>YAZAN uçların kapısı ({@code /health/refresh}, {@code /health/confirm-renewal}) — org geneli
     * görünürlükle GENİŞLEMEZ. 2026-09-26: kayıt org geneli OKUNABİLİYORSA (yani çağıran onu zaten
     * görüyor) gizlenecek bir varlık kalmadığından 404 yerine açık 403 döner: {@code SecurityException}
     * → {@code GlobalExceptionHandler} {@code ACCESS_DENIED} güvenlik olayı + standart hata zarfı.
     */
    private CertificateInventory requireViewableForHealth(HttpSession session, String domain,
                                                          HttpServletRequest request) {
        return viewableForHealth(session, domain, inventoryRepo.findByDomain(domain).orElse(null), request);
    }

    /**
     * YAZAN sağlık uçlarının İŞLEM kapısı (2026-09-28, yayın öncesi regresyon taraması, A11). Görüş kapsamı tek
     * başına yetmiyordu: global görücü AUDIT (salt okur) her takımın kaydını GÖRDÜĞÜ için her takımın sabitlenmiş
     * parmak izi değişimini "planlı yenileme" diye onaylayabiliyor — araya girme uyarısını yeşile çevirebiliyor —
     * ve canlı el sıkışması tetikleyebiliyordu. Kural izleme tetik/yazma uçlarıyla AYNI:
     * {@link SessionScope#canOperateTeam} (global admin / yönetim kapsamı / takımın üyesi). Kayıt zaten görünür
     * olduğundan 404 değil 403 — gizlenecek varlık yok.
     */
    private static void requireOperableForHealth(HttpSession session, CertificateInventory inv) {
        if (!SessionScope.canExecuteTeam(session, inv.getTeamId()))   // + erişim paylaşımı EXECUTE+ (2026-10-12)
            throw new SecurityException(OPERATE_DENIED.get());
    }

    private static final java.util.function.Supplier<String> OPERATE_DENIED = () -> com.sitemonitor.util.Msg.t(
            "Bu alan adının takımında işlem yetkiniz yok; yalnız görüntüleyebilirsiniz",
            "You can view this domain but can't act on it; it belongs to a team outside your scope");

    private CertificateInventory viewableForHealth(HttpSession session, String domain, CertificateInventory inv,
                                                   HttpServletRequest request) {
        if (inv == null || !SessionScope.canViewWithGrants(session, inv.getTeamId())) {
            if (inv != null && inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv)) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu alan adı başka bir takıma kayıtlı; yalnız görüntüleyebilirsiniz",
                        "This domain belongs to another team; you can only view it"));
            }
            if (inv != null) {
                auditService.recordSecurityEvent("CERT_HEALTH_DENIED", request, session,
                        "CERTIFICATE", domain, "Yetkisiz sertifika sağlığı erişimi");
            }
            return null;
        }
        return inv;
    }

    /** Sağlık listesinin OKUMA kapısı: kendi kapsamı ya da org geneli okuma; ikisi de değilse özgün 404 yolu. */
    private CertificateInventory requireReadableForHealth(HttpSession session, String domain,
                                                          HttpServletRequest request) {
        var inv = inventoryRepo.findByDomain(domain).orElse(null);
        // 7/24 operatörü (2026-10-04) her takımın sağlık listesini OKUR; yazan uçların kapısı (viewableForHealth) aynen.
        if (inv != null && SessionScope.isNocOperator(session)) return inv;
        if (inv != null && !SessionScope.canViewWithGrants(session, inv.getTeamId())
                && inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv)) {
            return inv;
        }
        return viewableForHealth(session, domain, inv, request);
    }

    private ResponseEntity<Map<String, Object>> notFoundBody() {
        return ResponseEntity.status(404).body(Map.of("success", false, "error", "Kayıt bulunamadı"));
    }

    /** Satır → JSON. Durum ve anahtarlar taşınır; CÜMLE kurulmaz (arayüz i18n'den kurar). */
    private static Map<String, Object> healthRowJson(CertificateHealthService.HealthRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", r.key());
        m.put("group", r.group());
        m.put("status", r.status().name());
        m.put("value_key", r.valueKey());
        m.put("value_args", r.valueArgs());
        m.put("action_key", r.actionKey());
        m.put("action_args", r.actionArgs());
        m.put("evidence", r.evidence());
        // Elle yüklenen sertifikanın ağa özgü satırı (2026-10-06): NA + gerekçe. Ağ satırlarında anahtar YAZILMAZ.
        if (r.evidence() != null && CertificateHealthService.NA_REASON_MANUAL.equals(r.evidence().get("reason"))) {
            m.put("reason", CertificateHealthService.NA_REASON_MANUAL);
        }
        return m;
    }
}
