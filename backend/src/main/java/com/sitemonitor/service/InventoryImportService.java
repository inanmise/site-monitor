package com.sitemonitor.service;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.TeamRepository;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;

/**
 * Envanter toplu içe aktarma (2026-09-12, envanter #6) — CSV istemcide ayrıştırılır, sunucu satır
 * listesi alır; önce KURU KOŞU (ne olacak: yeni / güncellenecek / atlanacak + sebep), sonra aynı
 * gövdeyle işleme.
 *
 * <p>Kurallar:
 * <ul>
 *   <li>Eşleşme {@code domain} ile (benzersiz); URL yapıştırılmışsa host'a indirgenir.</li>
 *   <li>Yeni kayıt için takım ZORUNLU (id ya da ad); mevcut kayıtta yalnız DOLU gelen alanlar
 *       yazılır — boş hücre "dokunma" demektir (toplu sorumlu atamayla aynı sözleşme).</li>
 *   <li>Kapsam SATIR BAŞINA: hedef takım (yeni kayıtta gelen, mevcutta kayıttaki ve varsa yeni)
 *       çağıranın yönetim kapsamında değilse satır {@code skip:scope}; batch durmaz.</li>
 *   <li>Alan adı BAŞKA takımın (yönetim kapsamı dışı) kaydıysa {@code skip:duplicate_other_team} + sahibi
 *       takım ({@code team_id}/{@code team_name}, 2026-09-28) — mükerrer kayıt yok, aktarım gerekir.</li>
 *   <li>Yumuşak silinmiş kayıt: {@code skip:deleted} (+ sahibi takım) — sessizce diriltilmez, kullanıcı "Geri yükle" der.</li>
 *   <li>Eşleşme harf duyarsız (eski karışık harfli satırlar dâhil) — ekleme ucuyla aynı kural.</li>
 *   <li>Aynı domain dosyada iki kez: ikinci {@code skip:duplicate_row}.</li>
 * </ul>
 * Denetim: tek {@code DOMAIN_IMPORT} kaydı (sayımlar + domainler); geçmiş: satır başına
 * CREATE/UPDATE (MonitorHistoryService). Yeni kayıtlar için anında tekil kontrol tetiklenir.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryImportService {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Kabul edilen sütun anahtarları (snake_case; istemci yerelleştirilmiş başlıkları bunlara çevirir). */
    public static final List<String> COLUMNS = List.of(
            "domain", "port", "team", "ug_team", "tier", "active", "group", "description", "owner", "tags",
            "purchased_by", "svc_mgmt_contact", "app_dev_contact", "iis_admin_contact", "waf_admin_contact",
            "netscaler", "waf_enabled", "openshift", "ssl_pinning", "internal_cert", "jks_keystore",
            "ev_certificate", "external_vendor", "in_use", "use_proxy", "action_required", "server_update",
            "transferred_to_sy", "change_description", "platform", "platform_detail",
            // 7/24 İzleme Ekibi (2026-09-27): aç/kapa + grup ADLARI (";" ya da "|" ile ayrılmış; boş hücre = dokunma,
            // "-" = varsayılan gruplara dön). Ad harf duyarsız eşlenir; bilinmeyen ad satırı "unknown_noc_group" ile düşürür.
            "noc_notify", "noc_groups",
            // Veri hassasiyeti (2026-12-12, kuantum paket G3): PUBLIC / INTERNAL / CONFIDENTIAL / SECRET ya da TR / EN etiketi;
            // boş hücre = dokunma, "-" = temizle (belirtilmemiş). Tanınmayan değer satırı "invalid_data_sensitivity" ile düşürür.
            "data_sensitivity");

    private static final String[] HISTORY_FIELDS = {
        "domain", "port", "active", "tier", "description", "owner", "tags", "externalVendor",
        "actionRequired", "openshift", "sslPinning", "internalCert", "jksKeystore", "serverUpdate",
        "netscaler", "wafEnabled", "inUse", "evCertificate", "transferredToSy", "useProxy",
        "purchasedBy", "platform", "platformDetail", "changeDescription", "teamId", "ugTeamId", "groupName",
        "svcMgmtContact", "appDevContact", "iisAdminContact", "wafAdminContact", "nocNotify", "nocGroupIds",
        "dataSensitivity"
    };

    private final CertificateInventoryRepository inventoryRepo;
    private final TeamRepository teamRepo;
    private final MonitorHistoryService monitorHistory;
    private final MonitoringGroupService monitoringGroupService;
    /** Platform kataloğu (2026-09-22) — testte mock verilmezse null; o zaman değer olduğu gibi (üst-harf) alınır. */
    private final PlatformService platformService;
    private final SchedulerService schedulerService;   // döngü yok: SchedulerService bu servisi bilmez
    /** 7/24 grup adı → kimlik (2026-09-27). Alan enjeksiyonu: kurucu (ve @InjectMocks testleri) değişmesin; yokken sütun yok sayılır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.NocNotificationGroupRepository nocGroupRepo;
    /**
     * Envanter türevli DNS/Port izlemelerinin takımını eşitler (2026-09-28). Alan enjeksiyonu: kurucu ve @InjectMocks
     * testleri değişmesin; yokken (null) eşitleme atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DerivedMonitorTeamSync derivedMonitorTeamSync;
    /**
     * Silme KALICI (2026-10-07): eski sürümden kalmış yumuşak silinmiş satır adı TUTMAZ — gerçek koşuda yeni kayıttan
     * hemen önce kalıcı silinir. Alan enjeksiyonu (kurucu / @InjectMocks değişmesin); yokken (null) atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PermanentDeletionService permanentDeletion;
    /**
     * İçe aktarmayla pasife alınan kaydın açık alarmları (2026-10-22, ADMIN-6): düzenleme ve toplu pasifleştirme
     * {@code closeAlertsOnDeactivate} çağırıyordu, içe aktarma çağırmıyordu — tarama kaydı atlar, alarm sonsuza dek açık
     * kalırdı. Alan enjeksiyonu + {@code @Lazy} (döngü yok, kurucu / {@code @InjectMocks} testleri değişmesin); yokken atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private EscalationService escalationService;
    /** Takım değişince yabancı bildirim grubu bağı düşer (2026-10-22, ADMIN-13) — {@code AdminController.validInventoryGroup} ile aynı kural. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.NotificationGroupRepository notificationGroupRepo;

    /**
     * Koşullu sessiz kapanış (2026-10-23, çok pod R2a · D2, MP-44): pasife alınan kaydın açık alarmları yalnız hâlâ AÇIKSA
     * kapanır — okunan alarm varlığı bütünüyle kaydedilmez (başka pod'un kapanışı / onayı ezilmez, çözüm push'u bir kez).
     * Yokken (elle kurulan testler) bugünkü {@code closeAlertsOnDeactivate} yolu.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SilentAlarmCloser silentAlarmCloser;

    void setEscalationService(EscalationService s) { this.escalationService = s; }
    void setSilentAlarmCloser(SilentAlarmCloser c) { this.silentAlarmCloser = c; }
    void setNotificationGroupRepo(com.sitemonitor.repository.NotificationGroupRepository r) { this.notificationGroupRepo = r; }

    /**
     * Sütun genişlikleri (2026-10-22, ADMIN-9): {@link CertificateInventory}'deki VARCHAR sınırları. Aşan hücre önizlemede
     * "güncellenecek" görünüp işlemede tüm dosyayı (tek işlem) geri alıyordu; artık satır {@code value_too_long} hatasıyla
     * düşer, sütun anahtarı {@code changes}'te. TEXT sütunlar eski 2000 karakter kırpmasıyla kalır.
     */
    static final Map<String, Integer> COLUMN_CAPS = Map.of(
            "purchased_by", 200, "svc_mgmt_contact", 300, "app_dev_contact", 300, "iis_admin_contact", 300,
            "waf_admin_contact", 300, "platform_detail", 160, "group", 255);

    /**
     * Satır sonucu: {@code action} = create | update | skip | error; {@code reason} makine kodu.
     * {@code teamId}/{@code teamName} (2026-09-28): satır MEVCUT bir kayda çarptığında o kaydın sahibi takım
     * ({@code duplicate_other_team}) — içe aktarma penceresi "hangi ekipte kayıtlı" bilgisini rozetle gösterir. Diğer
     * satırlarda null ve JSON'a hiç yazılmaz. ({@code deleted} nedeni 2026-10-07'de kalktı: silinen kayıt adı tutmaz.)
     */
    public record RowResult(int line, String domain, String action, String reason, List<String> changes,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long teamId,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String teamName) {
        public RowResult(int line, String domain, String action, String reason, List<String> changes) {
            this(line, domain, action, reason, changes, null, null);
        }
    }

    public record Result(boolean dryRun, int created, int updated, int skipped, int errors, List<RowResult> rows) {}

    /**
     * @param rows      istemciden gelen satırlar (anahtarlar {@link #COLUMNS})
     * @param dryRun    true → hiçbir şey yazılmaz, yalnız plan döner
     * @param canManage takım kapsam yüklemi (global admin: her şey)
     * @param actor     denetim/geçmiş aktörü
     * @param session   MonitorHistoryService damgaları için (null olabilir — test)
     */
    /**
     * KURU KOŞU — bilinçli olarak işlem (transaction) DIŞINDA: open-in-view kapalı olduğundan
     * {@code findByDomain} kopuk (detached) varlık döner ve {@link #apply} üzerinde yapılan deneme
     * değişiklikleri hiçbir zaman flush edilmez. Aynı gövde {@code @Transactional} olsaydı kirli-kontrol
     * "kuru" koşuyu sessizce yazardı.
     */
    public Result plan(List<Map<String, Object>> rows, Predicate<Long> canManage, String actor, HttpSession session) {
        return execute(rows, true, canManage, actor, session);
    }

    @Transactional
    public Result commit(List<Map<String, Object>> rows, Predicate<Long> canManage, String actor, HttpSession session) {
        return execute(rows, false, canManage, actor, session);
    }

    private Result execute(List<Map<String, Object>> rows, boolean dryRun, Predicate<Long> canManage,
                           String actor, HttpSession session) {
        Map<String, Long> teamByName = new HashMap<>();
        Map<Long, String> teamNameById = new HashMap<>();   // mevcut kaydın sahibi takımı satır sonucunda adıyla (2026-09-28)
        Set<Long> teamIds = new HashSet<>();
        for (Team tm : teamRepo.findAll()) {
            if (tm.getId() == null) continue;
            teamIds.add(tm.getId());
            teamNameById.put(tm.getId(), tm.getName());
            if (tm.getName() != null) teamByName.put(tm.getName().trim().toLowerCase(Locale.ROOT), tm.getId());
        }
        Set<String> seen = new HashSet<>();
        List<RowResult> out = new ArrayList<>();
        List<String> createdDomains = new ArrayList<>(), updatedDomains = new ArrayList<>();
        int created = 0, updated = 0, skipped = 0, errors = 0;
        String now = ISO.format(Instant.now());
        // UG takımı değişikliği (BO9 kardeşi, bug regresyon 2026-09-27): kaydı BAŞKA bir takımın görünürlüğüne ve
        // alarm e-postalarına açar — ekle/düzenle ucunda olduğu gibi yalnız global admin (transfer-ug kapısı).
        // Kapsamlı müdür içe aktarımda mevcut UG'yi aynen taşıyabilir; farklı değerli satır "scope" ile atlanır.
        // Oturumsuz çağrı (sistem/test) kapıya takılmaz.
        final boolean ugChangeAllowed = session == null || com.sitemonitor.controller.SessionScope.isGlobalAdmin(session);

        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i) == null ? Map.of() : rows.get(i);
            int line = i + 2;   // başlık satırı 1
            String domain;
            try { domain = DomainNames.validate(str(r.get("domain"))); }
            catch (IllegalArgumentException e) { out.add(new RowResult(line, str(r.get("domain")), "error", "invalid_domain", List.of())); errors++; continue; }
            if (!seen.add(domain)) { out.add(new RowResult(line, domain, "skip", "duplicate_row", List.of())); skipped++; continue; }

            Long teamId = resolveTeam(r.get("team"), teamByName, teamIds);
            if (r.containsKey("team") && !isBlank(r.get("team")) && teamId == null) {
                out.add(new RowResult(line, domain, "error", "unknown_team", List.of())); errors++; continue;
            }
            Long ugTeamId = resolveTeam(r.get("ug_team"), teamByName, teamIds);
            // D9 (2026-09-28): bilinmeyen UG adı da satır hatasıdır — eskiden sessizce yok sayılıyor, satır "create/update"
            // raporlanıyordu; kullanıcı UG'nin atandığını sanıyordu (UG alıcıları hiç eklenmiyordu).
            if (r.containsKey("ug_team") && !isBlank(r.get("ug_team")) && ugTeamId == null) {
                out.add(new RowResult(line, domain, "error", "unknown_ug_team", List.of())); errors++; continue;
            }
            Integer port = intOrNull(r.get("port"));
            if (port != null && (port < 1 || port > 65535)) { out.add(new RowResult(line, domain, "error", "invalid_port", List.of())); errors++; continue; }
            Integer tier = intOrNull(r.get("tier"));
            if (tier != null && (tier < 1 || tier > 4)) { out.add(new RowResult(line, domain, "error", "invalid_tier", List.of())); errors++; continue; }
            // Platform port/tier ile AYNI yerde doğrulanır (2026-09-22): normalize katalogda olmayan değer için null
            // döner; ham değerle karşılaştırıp normalize edileni yazan eski yol, bilinmeyen yazımda kayıtlı platformu
            // SESSİZCE siliyor ("IIS" → "Tomcat" → null, satır sonucu yine "update"), farklı yazımda ("OpenShift" ↔
            // kod "OPENSHIFT") ise hiçbir şey değişmeden hayalet "update" + geçmiş kaydı üretiyordu.
            String platformRaw = str(r.get("platform")).trim();
            String platform = null;
            if (!platformRaw.isEmpty()) {
                platform = platformService != null ? platformService.normalize(platformRaw)
                        : platformRaw.toUpperCase(java.util.Locale.ROOT);
                if (platform == null) { out.add(new RowResult(line, domain, "error", "unknown_platform", List.of())); errors++; continue; }
            }

            // Veri hassasiyeti (kuantum paket G3): boş = dokunma, "-" = temizle; tanınmayan değer satır hatası
            String sensRaw = str(r.get("data_sensitivity")).trim();
            if (!sensRaw.isEmpty() && !"-".equals(sensRaw)) {
                try { com.sitemonitor.model.DataSensitivity.normalize(sensRaw); }
                catch (IllegalArgumentException e) {
                    out.add(new RowResult(line, domain, "error", "invalid_data_sensitivity", List.of())); errors++; continue;
                }
            }

            String tooLong = tooLongColumn(r);
            if (tooLong != null) { out.add(new RowResult(line, domain, "error", "value_too_long", List.of(tooLong))); errors++; continue; }

            String nocGroups;
            try { nocGroups = resolveNocGroups(r.get("noc_groups")); }
            catch (IllegalArgumentException e) { out.add(new RowResult(line, domain, "error", "unknown_noc_group", List.of())); errors++; continue; }
            if (nocGroups != null) r = withNocGroups(r, nocGroups);
            // Silme KALICI (2026-10-07): eski sürümden kalmış yumuşak silinmiş satır adı TUTMAZ — eşleşme yalnız CANLI kayıt
            // (eskiden "deleted" nedeniyle atlanıyordu; artık yeni kayıt açılır, çöp satırı oluşturmadan önce silinir).
            Optional<CertificateInventory> existingOpt = inventoryRepo.findByDomain(domain).filter(c -> c.getDeletedAt() == null);
            // Harf duyarsız eşleşme (2026-09-28, ekleme ucuyla aynı kural): eski satır "Example.com" olarak kalmışsa
            // tam eşleşme kaçırır ve DB'nin harf-duyarlı UNIQUE'i ikinci (mükerrer) satırı kabul ederdi.
            if (existingOpt.isEmpty()) existingOpt = inventoryRepo.findFirstByDomainIgnoreCaseOrderByIdAsc(domain)
                    .filter(c -> c.getDeletedAt() == null);
            if (existingOpt.isPresent()) {
                CertificateInventory ex = existingOpt.get();
                String owner = ex.getTeamId() != null ? teamNameById.get(ex.getTeamId()) : null;
                // Başka takımın kaydı (2026-09-28): eskiden genel "scope" nedeniyle düşüyordu — kullanıcı alan adının
                // HANGİ ekipte kayıtlı olduğunu göremiyordu. Kayıt yine YAZILMAZ; satır sahibi takımı taşır.
                if (!canManage.test(ex.getTeamId())) {
                    out.add(new RowResult(line, domain, "skip", "duplicate_other_team", List.of(), ex.getTeamId(), owner)); skipped++; continue;
                }
                if ((teamId != null && !canManage.test(teamId))
                        || (!ugChangeAllowed && ugTeamId != null && !Objects.equals(ugTeamId, ex.getUgTeamId()))) {
                    out.add(new RowResult(line, domain, "skip", "scope", List.of())); skipped++; continue;
                }
                Map<String, Object> before = AuditDiff.snapshot(ex, HISTORY_FIELDS);
                boolean wasActive = !Boolean.FALSE.equals(ex.getActive());
                Integer portBefore = ex.getPort();
                List<String> changes = apply(ex, r, teamId, ugTeamId, port, tier, platform, actor, false, dryRun);
                if (changes.isEmpty()) { out.add(new RowResult(line, domain, "skip", "no_change", List.of())); skipped++; continue; }
                if (!dryRun) {
                    ex.setUpdatedAt(now);
                    // "Son güncelleyen" künyesi (2026-10-22, ADMIN-4): updated_at "şimdi" olurken updated_by eskide kalıyordu.
                    if (session != null) monitorHistory.stampUpdated(ex, session);
                    inventoryRepo.save(ex);
                    // Port değişti → türev Port izlemesi yeni porta taşınır (düzenleme yoluyla aynı, 2026-11-19 yayın sonrası
                    // düzeltme): eskiden ikinci bir türev satır doğuyor, eski porttaki görünmez satır taranmaya devam ediyordu.
                    if (changes.contains("port") && permanentDeletion != null) {
                        permanentDeletion.retargetDerivedMonitors(ex.getDomain(), portBefore, ex.getDomain(), ex.getPort());
                    }
                    if (wasActive && changes.contains("active") && Boolean.FALSE.equals(ex.getActive())) {
                        if (silentAlarmCloser != null) silentAlarmCloser.closeOnInventoryDeactivate(ex.getDomain());
                        else if (escalationService != null) escalationService.closeAlertsOnDeactivate(ex.getDomain());
                    }
                    monitorHistory.record(MonitorHistoryService.INVENTORY, ex.getId(), ex.getDomain(), ex.getTeamId(),
                            MonitorHistoryService.UPDATE, before, AuditDiff.snapshot(ex, HISTORY_FIELDS), "import", session);
                    // Takım değiştiyse türev Port/DNS izlemeleri de yeni takıma geçer — düzenleme, toplu set-team ve
                    // transfer yolları bunu yapıyordu, içe aktarma yapmıyordu: zamanlayıcı alarm takımını türev satırın
                    // sütunundan okuduğu için kesinti alarmları ESKİ takıma (başka takıma) gidiyordu (2026-09-28).
                    if (changes.contains("team") && derivedMonitorTeamSync != null) {
                        derivedMonitorTeamSync.syncTeam(ex.getDomain(), ex.getTeamId());
                    }
                    updatedDomains.add(domain);
                }
                out.add(new RowResult(line, domain, "update", null, changes)); updated++;
            } else {
                if (teamId == null) { out.add(new RowResult(line, domain, "error", "team_required", List.of())); errors++; continue; }
                if (!canManage.test(teamId)
                        || (!ugChangeAllowed && ugTeamId != null && !Objects.equals(ugTeamId, teamId))) {
                    out.add(new RowResult(line, domain, "skip", "scope", List.of())); skipped++; continue;
                }
                CertificateInventory it = new CertificateInventory();
                it.setDomain(domain);
                it.setPort(port != null ? port : 443);
                it.setActive(true);
                it.setTeamId(teamId);
                List<String> changes = apply(it, r, teamId, ugTeamId, port, tier, platform, actor, true, dryRun);
                if (!dryRun) {
                    // Aynı adlı eski çöp satırı (harf duyarsız) önce kalıcı silinir — DB'nin UNIQUE(domain) kısıtına çarpmasın.
                    if (permanentDeletion != null) permanentDeletion.purgeLegacyBinRows(domain);
                    it.setCreatedAt(now); it.setUpdatedAt(now);
                    if (session != null) monitorHistory.stampCreated(it, session);
                    CertificateInventory saved = inventoryRepo.save(it);
                    monitorHistory.record(MonitorHistoryService.INVENTORY, saved.getId(), saved.getDomain(), saved.getTeamId(),
                            MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, HISTORY_FIELDS), "import", session);
                    try { schedulerService.checkSingleDomainAsync(saved.getDomain(), saved.getPort(), Boolean.TRUE.equals(saved.getUseProxy()), saved.getTlsMode()); }
                    catch (Exception e) { log.debug("import: anlık kontrol tetiklenemedi {}: {}", domain, e.toString()); }
                    createdDomains.add(domain);
                }
                out.add(new RowResult(line, domain, "create", null, changes)); created++;
            }
        }
        return new Result(dryRun, created, updated, skipped, errors, out);
    }

    /** Dolu gelen alanları uygular; değişen alan adlarını döner. {@code isNew}: port/team her zaman yazılır. */
    private List<String> apply(CertificateInventory it, Map<String, Object> r, Long teamId, Long ugTeamId,
                               Integer port, Integer tier, String platform, String actor, boolean isNew, boolean dryRun) {
        List<String> ch = new ArrayList<>();
        if (port != null && !isNew && !Objects.equals(it.getPort(), port)) { it.setPort(port); ch.add("port"); }
        if (teamId != null && !isNew && !Objects.equals(it.getTeamId(), teamId)) {
            it.setTeamId(teamId); ch.add("team");
            // Takım değişti (2026-10-22, ADMIN-13): eski takımın bildirim grubu yeni takımda geçersizdir (gönderimde yok
            // sayılır, formda "okunamayan grup" diye kilitli görünür, kayıt geri dönerse sessizce yeniden uygulanırdı).
            Long gid = it.getNotificationGroupId();
            if (gid != null && !groupBelongsTo(gid, teamId)) { it.setNotificationGroupId(null); ch.add("notification_group"); }
        }
        if (ugTeamId != null && !Objects.equals(it.getUgTeamId(), ugTeamId)) { it.setUgTeamId(ugTeamId); ch.add("ug_team"); }
        // UG = SY anlamsız (aynı takım iki rolde): moveAll / transfer ile aynı kural — UG düşer. YALNIZ bu satırda takım ya da
        // UG gerçekten değiştiyse (ya da yeni kayıtsa) — son inceleme 2026-10-22: yalnız açıklaması değişen eski satırlar da
        // UG'sini kaybedip geçmiş / damga / denetim gürültüsü yazıyordu (yönlendirme sonucu aynı).
        boolean teamTouched = isNew || ch.contains("team") || ch.contains("ug_team");
        if (teamTouched && it.getUgTeamId() != null && Objects.equals(it.getUgTeamId(), it.getTeamId())) {
            it.setUgTeamId(null);
            if (!ch.remove("ug_team") && !isNew) ch.add("ug_team");
        }
        if (tier != null && !Objects.equals(it.getTier(), tier)) { it.setTier(tier); ch.add("tier"); }
        Boolean active = boolOrNull(r.get("active"));
        if (active != null && !Objects.equals(it.getActive(), active)) { it.setActive(active); ch.add("active"); }
        String group = str(r.get("group"));
        if (!group.isBlank()) {
            // Kuru koşu grubu YARATMAZ (2026-10-22, ADMIN-8): getOrCreate REQUIRES_NEW ile hemen yazıyordu — yalnız "Önizle"
            // denen dosyanın grup adları monitoring_groups'a düşüyordu.
            String g = dryRun ? previewGroup(it.getTeamId(), group)
                              : monitoringGroupService.getOrCreate(it.getTeamId(), "cert", group, actor);
            if (!Objects.equals(it.getGroupName(), g)) { it.setGroupName(g); ch.add("group"); }
        }
        text(r, "description", it.getDescription(), v -> it.setDescription(v), ch);
        text(r, "owner", it.getOwner(), v -> it.setOwner(v), ch);
        text(r, "tags", it.getTags(), v -> it.setTags(v), ch);
        text(r, "purchased_by", it.getPurchasedBy(), v -> it.setPurchasedBy(v), ch);
        // Katalog kodu çağıran döngüde doğrulanmış gelir; karşılaştırma NORMALİZE değer üzerinden yapılır (2026-09-22).
        if (platform != null && !Objects.equals(it.getPlatform(), platform)) { it.setPlatform(platform); ch.add("platform"); }
        text(r, "platform_detail", it.getPlatformDetail(), v -> it.setPlatformDetail(v), ch);
        text(r, "change_description", it.getChangeDescription(), v -> it.setChangeDescription(v), ch);
        String sens = str(r.get("data_sensitivity")).trim();
        if (!sens.isEmpty()) {
            // çağıran döngü doğruladı; "-" = temizle
            String v = "-".equals(sens) ? null : com.sitemonitor.model.DataSensitivity.normalize(sens);
            if (!Objects.equals(it.getDataSensitivity(), v)) { it.setDataSensitivity(v); ch.add("data_sensitivity"); }
        }
        text(r, "svc_mgmt_contact", it.getSvcMgmtContact(), v -> it.setSvcMgmtContact(v), ch);
        text(r, "app_dev_contact", it.getAppDevContact(), v -> it.setAppDevContact(v), ch);
        text(r, "iis_admin_contact", it.getIisAdminContact(), v -> it.setIisAdminContact(v), ch);
        text(r, "waf_admin_contact", it.getWafAdminContact(), v -> it.setWafAdminContact(v), ch);
        flag(r, "netscaler", it.getNetscaler(), v -> it.setNetscaler(v), ch);
        flag(r, "waf_enabled", it.getWafEnabled(), v -> it.setWafEnabled(v), ch);
        flag(r, "openshift", it.getOpenshift(), v -> it.setOpenshift(v), ch);
        flag(r, "ssl_pinning", it.getSslPinning(), v -> it.setSslPinning(v), ch);
        flag(r, "internal_cert", it.getInternalCert(), v -> it.setInternalCert(v), ch);
        flag(r, "jks_keystore", it.getJksKeystore(), v -> it.setJksKeystore(v), ch);
        flag(r, "ev_certificate", it.getEvCertificate(), v -> it.setEvCertificate(v), ch);
        flag(r, "external_vendor", it.getExternalVendor(), v -> it.setExternalVendor(v), ch);
        flag(r, "in_use", it.getInUse(), v -> it.setInUse(v), ch);
        flag(r, "use_proxy", it.getUseProxy(), v -> it.setUseProxy(v), ch);
        flag(r, "action_required", it.getActionRequired(), v -> it.setActionRequired(v), ch);
        flag(r, "server_update", it.getServerUpdate(), v -> it.setServerUpdate(v), ch);
        flag(r, "transferred_to_sy", it.getTransferredToSy(), v -> it.setTransferredToSy(v), ch);
        flag(r, "noc_notify", it.getNocNotify(), v -> it.setNocNotify(v), ch);
        if (r.get(NOC_GROUPS_RESOLVED) instanceof String ids) {
            String v = ids.isEmpty() ? null : ids;   // "" = varsayılan gruplara dön
            if (!Objects.equals(it.getNocGroupIds(), v)) { it.setNocGroupIds(v); ch.add("noc_groups"); }
        }
        // Yeni satır: takım (zorunlu) ve varsayılan-dışı port da yazılır — önizleme yazılacak her alanı saysın (ISSUE-004)
        if (isNew) { if (port != null && port != 443) ch.add(0, "port"); ch.add(0, "team"); ch.add(0, "domain"); }
        return ch;
    }

    /** Çözülmüş grup kimliklerinin satır haritasındaki iç anahtarı (istemci sütunu değil). */
    private static final String NOC_GROUPS_RESOLVED = "__noc_group_ids";

    /**
     * "Grup A; Grup B" → "3,7" (kimlik). Boş hücre → null (dokunma); "-" → "" (varsayılana dön). Bilinmeyen ad →
     * IllegalArgumentException (satır hata). Depo yoksa (dilimli test bağlamı) sütun yok sayılır.
     */
    String resolveNocGroups(Object raw) {
        String v = str(raw).trim();
        if (v.isEmpty() || nocGroupRepo == null) return null;
        if (v.equals("-")) return "";
        Map<String, Long> byName = new HashMap<>();
        for (com.sitemonitor.model.NocNotificationGroup g : nocGroupRepo.findAll())
            if (g.getName() != null) byName.put(g.getName().trim().toLowerCase(Locale.ROOT), g.getId());
        List<Long> ids = new ArrayList<>();
        for (String part : v.split("[;|]")) {
            String name = part.trim();
            if (name.isEmpty()) continue;
            Long id = byName.get(name.toLowerCase(Locale.ROOT));
            if (id == null) throw new IllegalArgumentException("unknown_noc_group");
            ids.add(id);
        }
        String csv = com.sitemonitor.service.noc.NocGroupIds.format(ids);
        return csv == null ? "" : csv;
    }

    private static Map<String, Object> withNocGroups(Map<String, Object> r, String ids) {
        Map<String, Object> copy = new HashMap<>(r);
        copy.put(NOC_GROUPS_RESOLVED, ids);
        return copy;
    }

    /** Önizlemede grubun kanonik adı (kayıtlıysa) ya da yeni olacağı ad — hiçbir şey yazılmaz. */
    private String previewGroup(Long teamId, String raw) {
        String g = monitoringGroupService.canonicalOrNew(teamId, "cert", raw);
        return g != null ? g : raw.trim();
    }

    /** Sütun sınırını aşan ilk hücrenin anahtarı (kırpılmış değer üstünden); yoksa null. */
    static String tooLongColumn(Map<String, Object> r) {
        for (String key : COLUMNS) {
            Integer cap = COLUMN_CAPS.get(key);
            if (cap == null) continue;
            if (str(r.get(key)).trim().length() > cap) return key;
        }
        return null;
    }

    /** Bildirim grubu bu takımın mı? Depo yoksa (dilimli test) ya da okunamazsa bağ korunur (eski davranış). */
    private boolean groupBelongsTo(Long groupId, Long teamId) {
        if (notificationGroupRepo == null) return true;
        try {
            return notificationGroupRepo.findById(groupId).map(g -> Objects.equals(g.getTeamId(), teamId)).orElse(false);
        } catch (Exception e) {
            log.debug("import: bildirim grubu okunamadı {}: {}", groupId, e.toString());
            return true;
        }
    }

    private static void text(Map<String, Object> r, String key, String cur, java.util.function.Consumer<String> set, List<String> ch) {
        String v = str(r.get(key)).trim();
        if (v.isEmpty()) return;
        if (v.length() > 2000) v = v.substring(0, 2000);
        if (!Objects.equals(cur, v)) { set.accept(v); ch.add(key); }
    }

    private static void flag(Map<String, Object> r, String key, Boolean cur, java.util.function.Consumer<Boolean> set, List<String> ch) {
        Boolean v = boolOrNull(r.get(key));
        if (v == null) return;
        if (!Objects.equals(Boolean.TRUE.equals(cur), v)) { set.accept(v); ch.add(key); }
    }

    private static Long resolveTeam(Object raw, Map<String, Long> byName, Set<Long> ids) {
        String v = str(raw).trim();
        if (v.isEmpty()) return null;
        if (v.matches("\\d+")) { long id = Long.parseLong(v); return ids.contains(id) ? id : null; }
        return byName.get(v.toLowerCase(Locale.ROOT));
    }

    static Integer intOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        String v = o.toString().trim();
        if (v.isEmpty()) return null;
        v = v.replaceFirst("^[tT]", "");   // "T1" → 1
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
    }

    /** evet/yes/true/1/x/✓ → true; hayır/no/false/0 → false; boş/bilinmeyen → null (dokunma). */
    static Boolean boolOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Boolean b) return b;
        String v = o.toString().trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return null;
        return switch (v) {
            case "1", "true", "yes", "y", "evet", "e", "x", "✓", "var", "on" -> Boolean.TRUE;
            case "0", "false", "no", "n", "hayır", "hayir", "h", "-", "yok", "off" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static boolean isBlank(Object o) { return o == null || o.toString().isBlank(); }
    private static String str(Object o) { return o == null ? "" : o.toString(); }
}
