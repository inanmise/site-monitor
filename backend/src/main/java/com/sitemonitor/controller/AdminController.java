package com.sitemonitor.controller;

import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.service.userref.UserRef;
import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.AlertActionNote;
import com.sitemonitor.service.AlertOwnership;
import com.sitemonitor.service.AuditDiff;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.ClientIpResolver;
import com.sitemonitor.service.ConnectionDiagnosticsService;
import com.sitemonitor.service.EscalationDelay;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.DiagnosticHistoryService;
import com.sitemonitor.service.DomainExpiryDiagnosticsService;
import com.sitemonitor.service.DomainExpiryRefreshService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.HstsDiagnosticsService;
import com.sitemonitor.service.MonitoringGroupService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.NetworkDiagnosticsService;
import com.sitemonitor.service.OpensslDiagnosticsService;
import com.sitemonitor.service.SsrfGuard;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.ProxyCaExportService;
import com.sitemonitor.service.PublicSuffixService;
import com.sitemonitor.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    /** Opak kullanıcı kimliği çözücüsü (2026-10-08). Bean'siz dilim/birim testinde null → eski sayısal ayrıştırma. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UserPublicIds userPublicIds;

    /** Nöbet çizelgesi (2026-10-11) — takım silinince çizelgesi ve yer değiştirmeleri de silinir. Dilim testinde null. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.oncall.OnCallService onCallService;

    /** Takım × aile çalışma kılavuzu (İ3 §13) — takım silinince kılavuzları da silinir. Dilim testinde null. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.TeamGuideRepository teamGuideRepo;

    /** Nöbet rutinleri (2026-11-26) — takım silinince rutin satırları da silinir (kendi işleminde). Dilim testinde null. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.oncallroutine.OnCallRoutineService onCallRoutineService;

    /** Hatırlatmalar (2026-12-11) — takım silinince takım hatırlatmaları da silinir (onaydan sonra, kendi işleminde). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.reminder.ReminderService reminderService;

    /** Takım panosu (Kişisel Panom P-A, 2026-12-25): takım silinince yayındaki pano onaydan sonra silinir. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.TeamDashboardService teamDashboardService;

    /**
     * Hatırlanan girişler (2026-10-22, hata avı AUTH-1 / AUTH-10) — kullanıcı silinince ve yönetici parolayı sıfırlayınca
     * token'lar silinir. Alan enjeksiyonu + isteğe bağlı: {@code @RequiredArgsConstructor} imzası değişmez.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.RememberMeService rememberMeService;

    /** Takım erişim paylaşımı (2026-10-12) — takım / kullanıcı silinince paylaşımları da gider. İsteğe bağlı (dilim testi). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.access.TeamAccessGrantService teamAccessGrants;

    /** Alarm ayrıntısı için sahip takımların şu anki nöbetçileri (2026-10-11) — yalnız ad ve bitiş; bildirim seçeneği de. */
    private List<Map<String, Object>> oncallFor(Long... teamIds) {
        if (onCallService == null) return List.of();
        List<Long> ids = new ArrayList<>();
        for (Long t : teamIds) if (t != null && !ids.contains(t)) ids.add(t);
        if (ids.isEmpty()) return List.of();
        try {
            Map<Long, com.sitemonitor.service.oncall.OnCallService.OnCallPerson> notify = onCallService.notifyTargets(ids);
            List<Map<String, Object>> out = new ArrayList<>();
            for (var p : onCallService.currentFor(ids).values()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("team_id", p.teamId());
                m.put("user_id", p.userId());
                m.put("name", p.displayName() == null || p.displayName().isBlank() ? p.username() : p.displayName());
                m.put("until", p.until());
                m.put("override", p.override());
                m.put("notified", notify.containsKey(p.teamId()));
                out.add(m);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Yoldaki/gövdedeki kullanıcı referansı → sayısal id; çözülemezse (bilinmeyen, izinsiz sayısal) 404. */
    private Long userRef(Object raw, HttpSession session) {
        Long id = UserPublicIds.resolve(userPublicIds, raw, session);
        if (id == null) throw new NoSuchElementException("User not found");
        return id;
    }

    /** İsteğe bağlı kullanıcı referansı (lider/müdür): boş → null; dolu ama çözülemez → 404. */
    private Long optUserRef(Object raw, HttpSession session) {
        if (raw == null || String.valueOf(raw).isBlank()) return null;
        return userRef(raw, session);
    }

    /** 7/24 İzleme Ekibi (NOC) alanları (2026-09-27) — isteğe bağlı: dilimli test bağlamında yokken grup kimliği olduğu gibi kalır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocMonitorService nocMonitors;

    /**
     * 7/24 arama kaydı (2026-09-27) — isteğe bağlı: dilimli test bağlamında yokken uyarı uçları eskisi gibi (özet yok,
     * 7/24 operatörüne ek görünürlük yok). Varken: uyarı listesi/tekil uyarı/teslimat okuma uçlarında izin sahibi
     * ({@code noc_calls.write}) TÜM takımları görür; yazma eylemlerinin (sahiplen/çöz/tekrar bildir) kapsamı DEĞİŞMEZ.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocCallLogService nocCallLog;

    /**
     * "7/24'e iletildi" bilgisi (2026-10-04) — isteğe bağlı: dilimli test bağlamında yokken satırlar {@code noc_sent_at}
     * taşımaz; varken liste/tekil uyarı tek toplu sorguyla süslenir ve {@code noc=sent} süzgeci çalışır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocAlertFacts nocAlertFacts;

    /**
     * Alarm → izleme çözümleyicisi (2026-11-19, Olaylar ile ORTAK — takım duyarlı): Alarm Geçmişi satırlarına izleme adı +
     * açma bağlantısı ({@code monitor_ref}) ve izleme sayfasının Alarmlar görünümünün "en çok alarm üreten izlemeler"
     * şeridi. Alan enjeksiyonu: elle kurulan dilimli testler değişmesin; yokken alan yazılmaz.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.MonitorRefResolver monitorRefs;
    /** İ1 madde 2 (2026-12-03): alarm penceresinin "Şu an" kartı — yokken (dilim testi) alan yazılmaz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.AlertLiveContextService alertLiveContext;

    /**
     * 7/24 operatör kümesi (2026-11-12, dizin zenginleştirme) — isteğe bağlı: Kullanıcılar dizininin "7/24 ekibi" süzgeci
     * ile satır rozetleri için operatör takım id'leri. Dilimli/birim testte yokken NOC süzgeci "herhangi" davranır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocOperatorService nocOperatorService;

    /** Çevrimiçi penceresi (2026-11-12) — Kullanıcılar dizini "çevrimiçi" süzgeci/rozeti; PresenceService ile aynı eşik. */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.session.active-window-seconds:120}")
    private long directoryActiveWindowSeconds = 120;

    private final AuditService auditService;
    private final MonitorHistoryService monitorHistory;

    /**
     * Envanter geçmişinde tutulan alanlar — {@code buildInventoryDiff}'in denetim için ürettiği
     * alan listesiyle AYNI küme. İkisi ayrışırsa geçmişte görünmeyen bir değişiklik olur; bu
     * yüzden yeni bir envanter alanı eklenirken İKİSİ birden güncellenir.
     */
    private static final String[] INVENTORY_FIELDS = {
        "domain", "port", "active", "tier", "description", "owner", "tags", "externalVendor",
        "actionRequired", "openshift", "sslPinning", "internalCert", "jksKeystore", "serverUpdate",
        "netscaler", "wafEnabled", "inUse", "evCertificate", "transferredToSy", "useProxy",
        "tlsMode", "purchasedBy", "platform", "platformDetail", "changeDescription", "expectedFingerprint", "expectedSubject",
        // ugTeamId (2026-09-28): UG takımı aktarımı (transfer-ug) ve PUT'taki temizleme geçmişte görünsün; içe aktarma
        // (InventoryImportService.HISTORY_FIELDS) bu alanı zaten yazıyordu. Envanter geri döndürülemez (findRestorable
        // INVENTORY taşımaz) — alan yalnız fark/anlık görüntüye girer, snapshot'tan geri YAZILMAZ (BO9 kapısı korunur).
        "teamId", "ugTeamId", "groupName", "deletedAt", "notificationGroupId", "nocNotify", "nocGroupIds",
        "svcMgmtContact", "appDevContact", "iisAdminContact", "wafAdminContact",
        "timeoutSeconds", "checkIntervalHours",
        // Veri hassasiyeti (2026-12-12, kuantum paket G3): iş verisi, kuantum önceliğine girer
        "dataSensitivity"
    };
    private final CertificateInventoryRepository inventoryRepo;
    private final com.sitemonitor.service.DerivedMonitorTeamSync derivedMonitorTeamSync;
    /** Envantere secilen bildirim grubunun sahipligini dogrulamak icin. */
    private final com.sitemonitor.repository.NotificationGroupRepository inventoryGroupRepo;
    private final AlertThresholdRepository thresholdRepo;
    private final com.sitemonitor.service.ThresholdPreviewService thresholdPreviewService;   // tier eşik önizleme (2026-09-20)
    private final com.sitemonitor.service.AdminHistoryService adminHistoryService;             // sekme değişiklik geçmişi (2026-09-20)
    private final com.sitemonitor.service.UserPushRecipientResolver userPushRecipientResolver;  // "Kim bilgilendirilir?" push ayağı (2026-09-20)
    private final com.sitemonitor.service.WebhookService webhookService;                       // eskalasyon webhook testi (2026-09-20)
    private final com.sitemonitor.service.TeamAdminService teamAdminService;                   // takım sayaçları / etki / taşıma (2026-09-20)
    private final com.sitemonitor.service.AdminOverviewService adminOverviewService;           // özet şeridi (2026-09-20)

    /** Çapraz yönetim değişiklik akışı (2026-11-13). İsteğe bağlı: dilim testleri bean'siz kurulur → uç boş akış döner. */
    private com.sitemonitor.service.AdminActivityFeedService activityFeedService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setActivityFeedService(com.sitemonitor.service.AdminActivityFeedService s) { this.activityFeedService = s; }
    private final EscalationContactRepository contactRepo;
    private final AlertEventRepository alertEventRepo;
    private final NotificationLogRepository notificationLogRepo;
    private final com.sitemonitor.repository.UserPushDeliveryRepository userPushDeliveryRepo;
    private final EscalationService escalationService;
    private final com.sitemonitor.service.UserPushService userPushService;
    private final LatestCheckRepository latestCheckRepo;
    private final CertificateCheckRepository certificateCheckRepo;
    private final CertificateNoteRepository noteRepo;
    private final CertificateNoteRevisionRepository noteRevisionRepo;
    private final UserService userService;
    private final AppUserRepository userRepo;
    private final com.sitemonitor.service.TourStateService tourStateService;   // ürün turu sıfırlama (2026-09-13)
    private final TeamRepository teamRepo;
    private final EmailNotificationService emailNotificationService;
    private final ConnectionDiagnosticsService diagnosticsService;
    private final OpensslDiagnosticsService opensslDiagnosticsService;
    private final SsrfGuard ssrfGuard;
    private final NetworkDiagnosticsService networkDiagnosticsService;
    private final HstsDiagnosticsService hstsDiagnosticsService;
    private final DiagnosticHistoryService diagnosticHistoryService;
    private final DomainExpiryDiagnosticsService domainExpiryDiagnosticsService;
    private final DomainExpiryRefreshService domainExpiryRefreshService;
    private final ProxyCaExportService proxyCaExportService;
    private final PublicSuffixService publicSuffixService;
    private final ClientIpResolver clientIpResolver;

    private final PermissionService permissionService;
    private final MonitoringGroupService monitoringGroupService;
    private final SchedulerService schedulerService;

    /** Takım sessiz saati önbelleği (2026-10-01) — kayıttan sonra bu pod'da hemen düşürülür. İsteğe bağlı (WebMvcTest'te yok). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.TeamQuietHoursService teamQuietHours;

    /** "Uzun süredir açık" eşiği (saat) — bu yaştan eski AÇIK alarm unutulmuş kabul edilir. */
    private static final int ALERT_STALE_HOURS = 24;

    /** Tekrar rozetinin penceresi (gün) — bu süre içindeki aynı (domain, tip) alarmları sayılır. */
    private static final int ALERT_REPEAT_WINDOW_DAYS = 30;
    /** İmza zaman çizelgesi örneklem tavanı — "önceki oluşum" için yeterli, sorgu sınırsız büyümesin. */
    private static final int ALERT_TIMELINE_SAMPLE = 500;

    /** Tekrar sayımı için bileşik anahtar — dize paketleme YOK (domain adlarında boşluk olabiliyor). */
    private record RepeatKey(String domain, String alertType) {}

    /** Sorgu satırındaki Object'i güvenle dizeye çevirir (null → null, anahtar yine tutarlı). */
    private static String str(Object o) { return o == null ? null : o.toString(); }
    /** Map.of null DEGER kabul etmez; denetim ayrintisinda null alan bosa cevrilir. */
    private static String nz(String s) { return s == null ? "" : s; }

    /** CSV dışa aktarım sınırları — tek istekte tüm tabloyu belleğe almamak için. */
    private static final int ALERT_CSV_PAGE = 2_000;
    private static final int ALERT_CSV_MAX_ROWS = 100_000;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Alan Adı Tanılama için basit kullanıcı-başı sliding-window (10/dk) — registry'leri dövmemek için.
     *  Tek-pod prod'da bellek-içi yeterli. Key = user id (yoksa client IP). */
    private final Map<String, Deque<Long>> domainDiagRate = new ConcurrentHashMap<>();
    private static final int  DOMAIN_DIAG_MAX_PER_MIN = 10;
    private static final long DOMAIN_DIAG_WINDOW_MS = 60_000L;

    // ── Inventory ─────────────────────────────────────────────────────────────

    /**
     * Org geneli envanter görünürlüğü (2026-09-26). İsteğe bağlı enjeksiyon: @WebMvcTest dilimlerinde bean
     * yoksa {@code scope=all} sessizce {@code mine}'a düşer ve by-domain/not okumaları bugünkü gibi takım
     * kapsamlı kalır (kapı kapalı = eski davranış). Yazma kapıları bu alanı HİÇ okumaz.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.InventoryVisibility inventoryVisibility;

    private boolean wantsAllInventory(HttpSession session, String scope) {
        return inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
    }

    private boolean readableOrgWide(HttpSession session, CertificateInventory inv) {
        return inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv);
    }

    /**
     * Başka takımın kaydını OKUYANA kişisel veri gitmez: {@code created_ip} kaydı açan kişinin cihaz
     * adresidir (takım arkadaşları için künye, başka takım için kişisel veri). Varlık kopuk (open-in-view
     * kapalı, uç işlem dışı) ve bu yoldan asla kaydedilmez — alan yalnız YANITTAN düşer.
     */
    private static void redactForForeignReader(CertificateInventory inv) {
        inv.setCreatedIp(null);
    }

    /**
     * Bildirim grubu ADLARI (2026-09-28, envanter detayı "Bildirim grubu" satırı): kayıtların grup kimliklerini TEK sorguda
     * çözer — liste 1000+ satır olabilir, satır başına sorgu yok (tek pod). Ad YALNIZ iki koşulda yazılır:
     * <ul>
     *   <li>grup kayıt için gerçekten UYGULANIYOR — aktif ve kaydın takımına ait ({@code NotificationGroupService.overrideFor}
     *       yabancı / pasif grubu yok sayar; adı göstermek "alarmlar bu gruba gidiyor" diye yanlış söylerdi);</li>
     *   <li>çağıran grubu OKUYABİLİYOR — {@code notification.groups/view} + grubun takımı görüş kapsamında
     *       ({@code NotificationGroupController.list} kapısı). Org geneli okumada başka takımın grubu bu yüzden adsız kalır.</li>
     * </ul>
     * Aksi hâlde alan null → yazılmaz; arayüz kimliği "bulunamadı" açıklamasıyla gösterir (grup ucunun 404 deseni).
     */
    private void applyNotificationGroupNames(HttpSession session, List<CertificateInventory> items) {
        if (items == null || items.isEmpty()) return;
        if (!permissionService.allows(session, "notification.groups", "view")) return;
        Set<Long> ids = new HashSet<>();
        for (CertificateInventory it : items) if (it.getNotificationGroupId() != null) ids.add(it.getNotificationGroupId());
        if (ids.isEmpty()) return;   // grup seçilmemiş kayıtlar (takım varsayılanı) → sorgu YOK
        Map<Long, com.sitemonitor.model.NotificationGroup> groups = new HashMap<>();
        for (com.sitemonitor.model.NotificationGroup g : inventoryGroupRepo.findAllById(ids)) {
            if (g != null && g.getId() != null) groups.put(g.getId(), g);
        }
        for (CertificateInventory it : items) {
            com.sitemonitor.model.NotificationGroup g = it.getNotificationGroupId() == null ? null : groups.get(it.getNotificationGroupId());
            if (g == null || !Boolean.TRUE.equals(g.getActive())) continue;
            if (it.getTeamId() == null || !it.getTeamId().equals(g.getTeamId())) continue;
            if (!SessionScope.canView(session, g.getTeamId())) continue;
            it.setNotificationGroupName(g.getName());
        }
    }

    /**
     * Mükerrer alan adı 409'u (2026-09-28, kullanıcı isteği): ileti kaydın HANGİ ekipte olduğunu söyler, yapısal
     * {@code existing} arayüze kaydı açma / aktarım yolunu açar. Ekleme ve yeniden adlandırma AYNI yardımcıyı kullanır.
     *
     * <p>{@code existing} BEYAZ LİSTEDİR — kimlik, ad, durum ve ÇAĞIRANIN bu kayıttaki eylem bayrakları:
     * {@code domain, inventory_id, team_id, team_name, ug_team_id, ug_team_name, same_team, can_view, can_transfer}.
     * Sorumlu kişiler, açıklama, notlar, IP, platform ASLA taşınmaz. Takım ADI org geneli görünürlük kapalıyken de
     * söylenir (ürün kuralı 2026-09-26: hangi alan adının hangi takıma kayıtlı olduğunu herkes bilebilir; aksi hâlde
     * kullanıcı kime başvuracağını bilemez).
     *
     * <p>Silme KALICI (2026-10-07, kullanıcı kararı): çakışan kayıt her zaman CANLI bir kayıttır — silinen kayıt adı
     * tutmaz, "çöp kutusunda" iletisi, {@code deleted}/{@code can_restore} alanları ve geri yükleme yolu kaldırıldı.
     *
     * <p>Bayraklar ilgili uçların kapılarının AYNASI — asıl kapı yine her uçta: {@code can_view} = okunabilir (by-domain
     * kuralı); {@code can_transfer} = transfer kapısı (GLOBAL admin + {@code inventory.transfer/execute} — kapsamlı müdür
     * rol dizesinden global sayılmaz).
     */
    private com.sitemonitor.config.GlobalExceptionHandler.DomainExistsException domainExists(
            CertificateInventory clash, Long targetTeamId, HttpSession session) {
        Map<Long, String> names = new HashMap<>();
        for (Team tm : userService.listTeams()) if (tm.getId() != null) names.put(tm.getId(), tm.getName());
        String team = clash.getTeamId() != null ? names.get(clash.getTeamId()) : null;
        boolean sameTeam = targetTeamId != null && targetTeamId.equals(clash.getTeamId());
        Map<String, Object> ex = new LinkedHashMap<>();   // null değer taşır (Map.of almaz)
        ex.put("domain", clash.getDomain());
        ex.put("inventory_id", clash.getId());
        ex.put("team_id", clash.getTeamId());
        ex.put("team_name", team);
        ex.put("ug_team_id", clash.getUgTeamId());
        ex.put("ug_team_name", clash.getUgTeamId() != null ? names.get(clash.getUgTeamId()) : null);
        ex.put("same_team", sameTeam);
        ex.put("can_view", inventoryVisibility != null
                ? inventoryVisibility.canRead(session, clash) : SessionScope.canView(session, clash.getTeamId()));
        ex.put("can_transfer", isAdmin(session) && permissionService.allows(session, "inventory.transfer", "execute"));
        String msg;
        if (team == null) {
            msg = com.sitemonitor.util.Msg.t(
                    "Bu alan adı envanterde, hiçbir ekibe atanmamış bir kayıt olarak zaten kayıtlı. Mükerrer kayıt oluşturulamaz; kaydın ekibinize aktarılması (transfer) gerekir.",
                    "This domain is already in the inventory as a record that isn't assigned to any team. A duplicate record can't be created; the record needs to be transferred to your team.");
        } else if (sameTeam) {
            msg = com.sitemonitor.util.Msg.t(
                    "Bu alan adı, seçtiğiniz '" + team + "' ekibinin envanterinde zaten kayıtlı. Mükerrer kayıt oluşturulamaz; mevcut kaydı açıp düzenleyin.",
                    "This domain is already registered in the inventory of the team you selected, '" + team + "'. A duplicate record can't be created; open the existing record and edit it instead.");
        } else {
            msg = com.sitemonitor.util.Msg.t(
                    "Bu alan adı zaten '" + team + "' ekibinin envanterinde kayıtlı. Mükerrer kayıt oluşturulamaz; alan adının sizin ekibinizde olması gerekiyorsa kaydın ekibinize aktarılması (transfer) gerekir.",
                    "This domain is already registered in the '" + team + "' team's inventory. A duplicate record can't be created; if the domain should belong to your team, the record needs to be transferred to it.");
        }
        return new com.sitemonitor.config.GlobalExceptionHandler.DomainExistsException(msg, ex);
    }

    /**
     * Kalıcı silme (2026-10-07, kullanıcı kararı). İsteğe bağlı enjeksiyon: {@code @WebMvcTest} dilimlerinde bean yoksa
     * silme uçları 500 verir ({@link #requireDeletion}); üretimde bean her zaman vardır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.PermanentDeletionService permanentDeletion;

    private com.sitemonitor.service.PermanentDeletionService requireDeletion() {
        if (permanentDeletion == null) throw new IllegalStateException("PermanentDeletionService yok");
        return permanentDeletion;
    }

    /**
     * Mükerrer ad denetiminden ÖNCE: aynı adı taşıyan, eski sürümden kalmış yumuşak silinmiş satır kalıcı silinir (silinen
     * kayıt adı TUTMAZ). Tek seferlik temizlikten sonra tek ucuz SELECT; bean yoksa (dilimli test) no-op.
     */
    private void purgeLegacyBinClash(String domain) {
        if (permanentDeletion != null) permanentDeletion.purgeLegacyBinRows(domain);
    }

    /** Ad çakışması = CANLI kayıt (harf duyarsız). Yumuşak silinmiş eski satır sayılmaz (savunma; yukarıda zaten silinir). */
    private CertificateInventory liveClash(String domain) {
        return inventoryRepo.findFirstByDomainIgnoreCaseOrderByIdAsc(domain)
                .filter(i -> i.getDeletedAt() == null).orElse(null);
    }

    /**
     * Envanter listesi.
     *
     * <p>{@code scope}: {@code mine} (varsayılan — bugünkü davranış: global görüntüleyici hepsini, diğerleri
     * görüş kapsamındaki takımların kayıtlarını) ya da {@code all} (2026-09-26, org geneli görünürlük: ayar
     * açık ve {@code inventory.list/view} izni varsa TÜM kayıtlar). Ayar kapalıyken {@code all}
     * {@code mine}'a düşer; yanıttaki {@code scope} GERÇEKTE uygulananı söyler. Silme KALICI (2026-10-07): çöp
     * kutusu yok, {@code showDeleted} parametresi kaldırıldı (eski istemcinin gönderdiği değer yok sayılır).
     *
     * <p>Her satır {@code can_manage} taşır ({@link SessionScope#canWriteInventory}; küme istek başına bir kez
     * kurulur). Takım adları ve son kontrol haritası tek okumayla çözülür — {@code all} N+1 eklemez.
     */
    @GetMapping("/inventory")
    public ResponseEntity<Map<String, Object>> listInventory(
            @RequestParam(defaultValue = "mine") String scope,
            HttpSession session) {
        requirePerm(session, "inventory.list", "view");
        List<CertificateInventory> items;
        boolean orgWide = false;
        if (isAdminOrAudit(session)) {                     // global admin / AUDIT → all
            items = inventoryRepo.findByDeletedAtIsNullOrderByDomainAsc();
        } else if (wantsAllInventory(session, scope)) {    // org geneli okuma
            items = inventoryRepo.findByDeletedAtIsNullOrderByDomainAsc();
            orgWide = true;
        } else {                                           // scoped (müdür/PO/USER) + erişim paylaşımı (2026-10-12)
            List<Long> view = SessionScope.viewTeamIdsWithGrants(session);
            items = (view == null || view.isEmpty())
                    ? List.of()
                    : inventoryRepo.findByTeamIdInAndDeletedAtIsNullOrderByDomainAsc(view);
        }
        // SY/UG takım adlarını sunucuda çöz — USER rolü tüm takım listesini çekemediğinden
        // (kendi takımıyla filtreli) liste kolonlarında takım adları boş kalmasın.
        Map<Long, String> teamNames = new HashMap<>();
        for (Team tm : userService.listTeams()) {
            if (tm.getId() != null) teamNames.put(tm.getId(), tm.getName());
        }
        // Canlı sertifika durumu (2026-09-12, envanter #3): satırda geçerli/uyarı/hata, kalan gün, son
        // kontrol — Genel Bakış'a geçmeden okunsun. latest_checks domain başına tek satır; ek sorgu bir.
        Map<String, LatestCheck> latest = new HashMap<>();
        try { for (LatestCheck lc : latestCheckRepo.findAll()) if (lc.getDomain() != null) latest.put(lc.getDomain(), lc); }
        catch (Exception e) { log.debug("Envanter listesi: latest_checks okunamadı: {}", e.toString()); }
        java.util.function.Predicate<Long> writable = SessionScope.inventoryWriteTest(session);
        for (CertificateInventory it : items) {
            if (it.getTeamId() != null)   it.setTeamName(teamNames.get(it.getTeamId()));
            if (it.getUgTeamId() != null) it.setUgTeamName(teamNames.get(it.getUgTeamId()));
            LatestCheck lc = latest.get(it.getDomain());
            if (lc != null) {
                it.setCertStatus(lc.getStatus());
                it.setCertDaysRemaining(lc.getDaysRemaining());
                it.setCertNotAfter(lc.getNotAfter());
                it.setCertCheckedAt(lc.getCheckedAt());
                it.setCertIssuer(lc.getIssuerCn() != null ? lc.getIssuerCn() : lc.getIssuer());
                it.setCertError(lc.getError());
            }
            it.setCanManage(writable.test(it.getTeamId()));
            it.setCanDelete(SessionScope.canDeleteTeamResource(session, it.getTeamId()));   // tekil silme kapısıyla aynı
            markSharedAccess(session, it);
            if (orgWide && !SessionScope.canViewWithGrants(session, it.getTeamId())) redactForForeignReader(it);
        }
        applyNotificationGroupNames(session, items);   // çekmecenin "Bildirim grubu" satırı — TEK sorgu, satır başına değil
        applyManualVersionSummary(items);              // manuel sertifika sürümü (2026-10-06) — TEK sorgu, manuel yoksa hiç
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", items);
        body.put("scope", orgWide || isAdminOrAudit(session) && "all".equalsIgnoreCase(scope.trim()) ? "all" : "mine");
        body.put("visible_to_all", inventoryVisibility != null && inventoryVisibility.enabledFor(session));
        return ok(body);
    }

    /** Tek domain'in envanter kaydı (kart modalındaki "Envanter Bilgileri" tab'ı için).
     *  listInventory ile AYNI izin + kapsam; domain tekil → en fazla tek kayıt (yoksa data:null).
     *  2026-09-26: org geneli görünürlük açıksa başka takımın kaydı da TAM döner (salt okunur, {@code can_manage=false}).
     *  2026-10-07: silme KALICI — eski sürümden kalmış çöp satırı kimseye dönmez ({@code null}). */
    @GetMapping("/inventory/by-domain")
    public ResponseEntity<Map<String, Object>> getInventoryByDomain(
            @RequestParam String domain,
            HttpSession session) {
        requirePerm(session, "inventory.list", "view");
        CertificateInventory rec = inventoryRepo.findByDomain(domain).filter(i -> i.getDeletedAt() == null).orElse(null);
        boolean foreign = false;
        // Kapsam: admin/audit değilse yalnız kendi görüş kapsamındaki takımın kaydı görünür
        // (çapraz-takım sızıntısı olmasın — listInventory'deki viewScope semantiği) — ya da org geneli okuma.
        if (rec != null && !isAdminOrAudit(session)) {
            List<Long> scope = SessionScope.viewTeamIdsWithGrants(session);   // + erişim paylaşımı (2026-10-12)
            boolean own = scope != null && !scope.isEmpty()
                    && rec.getTeamId() != null && scope.contains(rec.getTeamId());
            if (!own) {
                if (readableOrgWide(session, rec)) foreign = true;
                else rec = null;
            }
        }
        if (rec != null) {
            Map<Long, String> teamNames = new HashMap<>();
            for (Team tm : userService.listTeams()) {
                if (tm.getId() != null) teamNames.put(tm.getId(), tm.getName());
            }
            if (rec.getTeamId() != null)   rec.setTeamName(teamNames.get(rec.getTeamId()));
            if (rec.getUgTeamId() != null) rec.setUgTeamName(teamNames.get(rec.getUgTeamId()));
            rec.setCanManage(SessionScope.canWriteInventory(session, rec.getTeamId()));
            rec.setCanDelete(SessionScope.canDeleteTeamResource(session, rec.getTeamId()));
            markSharedAccess(session, rec);
            applyNotificationGroupNames(session, List.of(rec));   // grup kimliği varsa tek ek sorgu
            applyManualVersionSummary(List.of(rec));              // manuel sertifika ise tek ek sorgu (2026-10-06)
            if (foreign) redactForForeignReader(rec);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("data", rec);   // Map.of null değer almaz → HashMap
        return ok(body);
    }

    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @PostMapping("/inventory")
    public ResponseEntity<Map<String, Object>> addInventory(
            @Valid @RequestBody CertificateInventory item, HttpSession session, HttpServletRequest request) {
        requirePerm(session, "inventory.crud", "edit");
        item.setDomain(validateDomain(item.getDomain()));   // URL yapıştırılırsa host'a normalize edilir
        item.setCertSource(null);   // ağ kaydı — gövde zaten okumaz (READ_ONLY); açık savunma (2026-10-06)
        CertificateInventory saved = createInventoryRecord(item, session);
        auditService.recordAction("DOMAIN_ADD", session, request,
                "CERTIFICATE", saved.getDomain(),
                "{\"port\":" + saved.getPort() + ",\"teamId\":" + saved.getTeamId() + "}");
        // Envanter Uptime/SSL kartlarının kaynağı — geçmişi izleme tipleriyle AYNI hunide toplanır.
        recordInventoryCreateHistory(saved, session);
        // Anında tek-domain kontrol (async): latest_checks satırı hemen oluşsun → Genel Bakış'ta
        // gecikmeden görünür ve kontrollere dahil olur (5-dk stale sweep'i beklemeden).
        schedulerService.checkSingleDomainAsync(saved.getDomain(),
                saved.getPort() != null ? saved.getPort() : 443,
                Boolean.TRUE.equals(saved.getUseProxy()), saved.getTlsMode());
        return ok(Map.of("data", saved, "message", "Domain added to inventory"));
    }

    // ── Elle yüklenen sertifika kaydı yardımcıları (2026-10-06) ────────────────────────────────────────────────

    /** Bağlama hatalarının TEK nedeni anahtar biçimi mi ({@code domain} alanı, sınıf düzeyi {@code InventoryDomainKey}). */
    static boolean onlyDomainKeyError(org.springframework.validation.BindingResult binding) {
        if (binding.getGlobalErrorCount() > 0 || binding.getFieldErrorCount() == 0) return false;
        for (org.springframework.validation.FieldError fe : binding.getFieldErrors()) {
            if (!"domain".equals(fe.getField()) || !"InventoryDomainKey".equals(fe.getCode())) return false;
        }
        return true;
    }

    private static volatile org.springframework.core.MethodParameter updateInventoryBodyParam;

    /** {@code updateInventory}'nin gövde parametresi — 400 yanıtı framework'ün ürettiğiyle aynı istisnayla kurulur. */
    private static org.springframework.core.MethodParameter updateInventoryBodyParameter() {
        org.springframework.core.MethodParameter p = updateInventoryBodyParam;
        if (p != null) return p;
        for (java.lang.reflect.Method m : AdminController.class.getDeclaredMethods()) {
            if (m.getName().equals("updateInventory")) {
                p = new org.springframework.core.MethodParameter(m, 1);
                updateInventoryBodyParam = p;
                return p;
            }
        }
        throw new IllegalStateException("updateInventory bulunamadı");
    }

    /** Manuel kaydın anahtarı: değişmediyse aynen (DomainNames KOŞMAZ), değiştiyse manuel takip adı kuralı. */
    static String manualKeyForUpdate(String current, String requested) {
        String r = requested == null ? null : requested.trim();
        if (r != null && current != null && r.equalsIgnoreCase(current)) return current;
        return com.sitemonitor.service.manualcert.ManualCertificateKeys.validate(r);
    }

    /** Manuel kayıtta ağ alanları anlamsızdır (bağlanılan bir uç yok) — sabit/boş tutulur. */
    static void neutralizeNetworkFields(CertificateInventory item) {
        item.setPort(443);
        item.setUseProxy(null);
        item.setTlsMode(null);
        item.setTimeoutSeconds(null);
        item.setCheckIntervalHours(null);
        item.setExpectedFingerprint(null);
        item.setExpectedSubject(null);
    }

    /** Envanter geçmişine CREATE satırı (ağ kaydı ve manuel sertifika ekleme ortak). */
    public void recordInventoryCreateHistory(CertificateInventory saved, HttpSession session) {
        monitorHistory.record(MonitorHistoryService.INVENTORY, saved.getId(), saved.getDomain(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, INVENTORY_FIELDS), null, session);
    }

    /** Envanter geçmişine UPDATE satırı + not (manuel sertifika yenilemesi: yeni sürüm). */
    public void recordInventoryUpdateHistory(CertificateInventory before, CertificateInventory after, String note, HttpSession session) {
        monitorHistory.record(MonitorHistoryService.INVENTORY, after.getId(), after.getDomain(), after.getTeamId(),
                MonitorHistoryService.UPDATE, before == null ? null : AuditDiff.snapshot(before, INVENTORY_FIELDS),
                AuditDiff.snapshot(after, INVENTORY_FIELDS), note, session);
    }

    /**
     * Envanter kaydı AÇMA çekirdeği — ağ kaydı ({@link #addInventory}) ve elle yüklenen sertifika
     * ({@code ManualCertificateController}) AYNI kapılardan geçer (2026-10-06, davranış değişmedi: gövde
     * {@code addInventory}'den taşındı, karakterizasyon testleri sırayı sabitler). Anahtar ({@code domain}) çağıranda
     * doğrulanmış olmalı. Kapılar: takım zorunlu → grup + etiket → yazma kapsamı → takım var → mükerrer (409) →
     * sunucu alanları (mass assignment) → UG → port/TLS/sıklık → bildirim grubu / 7/24 → izleme grubu → damga → kayıt.
     * Denetim, geçmiş ve kontrol ÇAĞIRANIN işidir.
     */
    public CertificateInventory createInventoryRecord(CertificateInventory item, HttpSession session) {
        if (item.getTeamId() == null) {
            throw new IllegalArgumentException("A team must be selected for the certificate");
        }
        requireInventoryGroupAndTags(item);   // grup + etiket zorunlu (2026-09-18)
        item.setPlatform(normalizePlatform(item.getPlatform()));   // bilinmeyen değer → null (2026-09-22)
        item.setPlatformDetail(blankToNull(item.getPlatformDetail()));
        // Seçilen takım çağıranın YAZMA kapsamında olmalı: global admin her takım; yönetici/PO yönettiği
        // takımlar; USER ÜYESİ olduğu takım(lar) (2026-09-18: "Domain Ekle" her kullanıcı seviyesinde).
        requireInventoryWriter(session, item.getTeamId());
        requireExistingTeam(item.getTeamId());   // O3: olmayan takıma yazılan kayıt hiçbir alıcıya ulaşmaz (2026-09-28)
        // Paylaşım takımına YENİ kayıt (inceleme 5): bildirim grubu / 7/24 / kademe yeni kaydın varsayılanında kalır
        // (güncellemedeki kural; kendi kapsamıyla oluşturanda değişiklik yok). Yüklenen sertifika oluşturma da buradan geçer.
        if (!SessionScope.canWriteInventoryOwn(session, item.getTeamId())) requireSameInventoryRouting(new CertificateInventory(), item);
        // Devralma YOK (2026-09-26, org geneli görünürlük): alan adı envanterde zaten varsa — başka takımın
        // kaydı dâhil — "yeniden ekleyerek" sahipliği ele geçirmek mümkün olmamalı. DB UNIQUE kısıtı bunu zaten
        // reddederdi ama harf farkında (Example.com) kısıt kör kalıyor, ileti de kaydın var olduğunu söylemiyordu.
        // Açık 409; mevcut kayda dokunulmaz. 2026-09-28: 409 kaydın SAHİBİ takımı adıyla söyler + yapısal `existing`.
        // 2026-10-07 (silme KALICI): silinmiş kayıt adı TUTMAZ — eski sürümden kalan çöp satırı önce kalıcı silinir.
        purgeLegacyBinClash(item.getDomain());
        CertificateInventory clash = liveClash(item.getDomain());
        if (clash != null) throw domainExists(clash, item.getTeamId(), session);
        String now = now();
        item.setId(null);
        item.setCreatedAt(now);
        item.setUpdatedAt(now);
        // Sunucunun yönettiği alanlar istek gövdesinden ALINMAZ (prod kapısı 2026-09-25, O-5 — mass assignment):
        // varlık doğrudan gövdeye bağlandığı için ekleme yetkili USER yenileme planını, "güncelleyen" damgasını,
        // alan adı süre bilgisini ya da silinme tarihini sahteleyebiliyordu. Oluşturan damgası stampCreated'tan gelir.
        item.setDeletedAt(null);
        item.setDomainExpiry(null);
        item.setDomainRegistrar(null);
        item.setDomainExpiryCheckedAt(null);
        item.setUpdatedBy(null);
        item.setUpdatedByName(null);
        item.setRenewalPlannedAt(null);
        item.setRenewalPlannedBy(null);
        item.setRenewalPlannedByName(null);
        item.setRenewalPlannedNote(null);
        // UG takımı (BO9): yeni kayıtta yalnız boş ya da kaydın KENDİ takımı — başka takıma açmak admin kapılı
        // transfer-ug işidir (gövdeden gelen değer kaydı başka takımın görünürlüğüne + alarmlarına açıyordu).
        item.setUgTeamId(requireUgUnchangedOrCleared(session, item.getTeamId(), item.getUgTeamId(), item.getDomain()));
        // Beklenen parmak izi (H paketi 2026-11-26): güncellemedeki kural eklemede de — boş → null, normalize (büyük harf,
        // ayraçsız), 64 onaltılık değilse 400 alan expected_fingerprint (SHA-1 / yanlış kopya kalıcı sahte "dağıtım eksik").
        item.setExpectedFingerprint(expectedFingerprintForUpdate(null, item.getExpectedFingerprint()));
        if (item.getPort() == null) item.setPort(443);
        if (item.getPort() < 1 || item.getPort() > 65535)
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        if (item.getActive() == null) item.setActive(true);
        item.setTlsMode(normalizeTlsMode(item.getTlsMode()));
        item.setCheckIntervalHours(normalizeInterval(item.getCheckIntervalHours()));
        item.setDataSensitivity(normalizeDataSensitivity(item.getDataSensitivity()));
        // Bildirim grubu SAHIPLIK dogrulamasi — updateInventory ile AYNI kural. Olusturma yolunda
        // eksikti: baska takimin grup id'si ile kayit acilabiliyordu. Gonderim aninda ikinci bir
        // kapi daha var (NotificationGroupService yabanci grubu yok sayar) ama gecersiz deger yine
        // de KAYDEDILIR ve arayuzde "alarmlar su gruba gidiyor" diye YANLIS gorunurdu.
        item.setNotificationGroupId(validInventoryGroup(item.getNotificationGroupId(), item.getTeamId()));
        // 7/24 (NOC, 2026-09-27): var olmayan grup kimliği sessizce düşer (izleme formlarıyla aynı kural).
        if (nocMonitors != null) item.setNocGroupIds(nocMonitors.sanitizeGroupIds(item.getNocGroupIds()));
        item.setGroupName(monitoringGroupService.getOrCreate(item.getTeamId(), "cert", item.getGroupName(), actor(session)));
        monitorHistory.stampCreated(item, session);
        return inventoryRepo.save(item);
    }

    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @PutMapping("/inventory/{id}")
    @Transactional
    public ResponseEntity<Map<String, Object>> updateInventory(
            @PathVariable Long id, @Valid @RequestBody CertificateInventory item,
            org.springframework.validation.BindingResult binding,
            HttpSession session, HttpServletRequest request) throws org.springframework.web.bind.MethodArgumentNotValidException {
        // @Valid hatası eskiden olduğu gibi 400'dür (aynı işleyici, aynı gövde, kayıt okunmadan önce). TEK istisna
        // (2026-10-06): YALNIZ anahtar biçimi hatası olup kayıt ELLE YÜKLENEN sertifikaysa — gövde kaynağı taşımaz
        // (READ_ONLY), ağ biçimiyle doğrulanır; manuel takip adı aşağıda kendi kuralıyla doğrulanır.
        CertificateInventory manualRow = null;
        if (binding.hasErrors()) {
            if (onlyDomainKeyError(binding)) {
                manualRow = inventoryRepo.findById(id).filter(CertificateInventory::isManual).orElse(null);
            }
            if (manualRow == null) throw new org.springframework.web.bind.MethodArgumentNotValidException(
                    updateInventoryBodyParameter(), binding);
        }
        CertificateInventory existing = manualRow != null ? manualRow : inventoryRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Inventory item not found: " + id));
        // 2026-09-18: USER kendi TAKIMININ kaydını düzenler (izleme türleriyle aynı sözleşme); silme/aktarma
        // yönetici kapılarında kalır.
        requireInventoryWriter(session, existing.getTeamId());
        requirePerm(session, "inventory.crud", "edit");
        // Oluşturma yolu (addInventory) host'a normalize ediyor (trim + küçük harf); güncelleme
        // etmiyordu. "Example.COM" gibi harf-farklı düzenleme rename sayılmıyor (equalsIgnoreCase)
        // ama satıra yazılıyordu → latest_checks/geçmiş/notlar domain dizesiyle bağlı olduğundan
        // kayıt geçmişsiz kalıyordu; "Other.com" ise exact-UNIQUE'i geçip ikinci satır oluşturuyordu.
        // Elle yüklenen sertifika (2026-10-06): anahtar bir host adı değil — değişmediyse DOKUNULMAZ (DomainNames
        // koşmaz), değiştiyse manuel takip adı kuralıyla doğrulanır. Kayıt ağ kaydına çevrilemez (kaynak korunur).
        if (existing.isManual()) {
            item.setDomain(manualKeyForUpdate(existing.getDomain(), item.getDomain()));
            neutralizeNetworkFields(item);   // ağ alanları manuel kayıtta anlamsız — fark/geçmiş de bunu yansıtır
        } else {
            item.setDomain(validateDomain(item.getDomain()));
        }
        requireInventoryGroupAndTags(item);   // grup + etiket zorunlu (2026-09-18) — düzenlemede de
        // Takım aktarımı bu uçtan YALNIZ kaydın takımını yönetenlere (global admin / yönetim kapsamı):
        // TEAM_ADMIN ve üyelik yoluyla gelen USER için teamId mevcut değere sabitlenir.
        if (isTeamAdmin(session) || !canManageTeamResource(session, existing.getTeamId())) {
            item.setTeamId(existing.getTeamId());
        }
        // HEDEF takım da yönetim kapsamında olmalı (2026-09-25, regresyon R4 incelemesi): yalnız kaynak takım
        // denetleniyordu — kaynağı yöneten kapsamlı müdür kaydı kapsamı DIŞINDAKİ bir takıma taşıyabiliyordu.
        if (item.getTeamId() != null && !java.util.Objects.equals(item.getTeamId(), existing.getTeamId())
                && !canManageTeamResource(session, item.getTeamId())) {
            log.warn("Inventory team move outside management scope by user={} from={} to={}",
                    actor(session), existing.getTeamId(), item.getTeamId());
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Kayıt yönetim kapsamınız dışındaki bir takıma taşınamaz; hedef takımı yöneten biri taşıyabilir.",
                    "The record can't be moved to a team outside your management scope; someone who manages the target team can move it."));
        }
        // H paketi (2026-11-26, sertifika B6): UG ANAHTARI GÖVDEDE YOKSA saklanan UG korunur (herkes için). Açık null =
        // temizle — YALNIZ kaydı kendi kapsamıyla yazabilen VE SY takımını yöneten (global admin / müdür / TEAM_ADMIN);
        // diğerlerinin null'ı "değişmedi" sayılır (eski form her kayıtta null gönderiyordu: içe aktarma / UG aktarımıyla
        // atanmış UG takımı bir üyenin sıradan düzenlemesiyle sessizce düşüyordu; karışık sürümde 403 yerine korunur).
        // Karışık sürüm güvenliği (bağımsız inceleme): `ug_team_id_unchanged: true` = kullanıcı alanı değiştirmedi — gelen
        // (formun okuduğu, belki eski) değer YOK SAYILIR, şu an saklanan korunur (doğrulama / fark / geçmiş yok).
        if (!item.isUgTeamIdSupplied() || item.isUgTeamIdUnchanged() || (item.getUgTeamId() == null
                && !(SessionScope.canWriteInventoryOwn(session, existing.getTeamId())
                     && canManageTeamResource(session, existing.getTeamId())))) {
            item.setUgTeamId(existing.getUgTeamId());
        }
        // H paketi (2026-11-26, sertifika B2): beklenen parmak izi ANAHTARI YOKSA saklanan korunur; boş / null = temizle.
        // Yeni değer normalize edilir (büyük harf, ayraçsız) ve SHA-256 (64 onaltılık) olmalı → 400 alan expected_fingerprint.
        // Saklananla aynı değer yeniden doğrulanmaz (eski kayıt başka alan için düzenlenebilsin).
        // `expected_fingerprint_unchanged: true` (bağımsız inceleme): gelen değer YOK SAYILIR — arada kontrol hattının temizlediği
        // (dağıtım tamamlandı) parmak izi formdaki eski kopyayla geri yazılmaz; doğrulama, fark, geçmiş satırı yok.
        item.setExpectedFingerprint(item.isExpectedFingerprintSupplied() && !item.isExpectedFingerprintUnchanged()
                ? expectedFingerprintForUpdate(existing.getExpectedFingerprint(), item.getExpectedFingerprint())
                : existing.getExpectedFingerprint());
        // Takım erişim paylaşımı (2026-10-12): bildirim YÖNLENDİRMESİ paylaşılmaz — kayda yalnız paylaşımla yazabilen
        // kişi bildirim grubunu / 7/24 ayarını DEĞİŞTİREMEZ (aynı değer gönderilebilir: tam yük gönderen form).
        if (!SessionScope.canWriteInventoryOwn(session, existing.getTeamId())) {
            requireSameInventoryRouting(existing, item);
            // UG ortak takımı paylaşımla DÜŞÜRÜLMEZ (inceleme 5): form her düzenlemede null gönderir (tek takıma yakınsama,
            // kendi kapsamı için ürün kararı) — paylaşımla yazanda bu, ortak takımın alarm yönlendirmesini ve görünürlüğünü
            // sessizce siliyordu. Paylaşımla yazanın null'ı "değişmedi" demektir.
            if (item.getUgTeamId() == null) item.setUgTeamId(existing.getUgTeamId());
        }
        // UG takımı (BO9, bug regresyon 2026-09-27 — mass assignment): gövdeden yalnız TEMİZLEME (null;
        // tek takıma yakınsama ürün kararı, ön uç her düzenlemede null gönderir) ya da AYNI değer kabul edilir.
        // Başka bir takım kimliği kaydı o takıma açar (okuma görünürlüğü + alarm e-postası) — bu yalnız admin
        // kapılı /inventory/{id}/transfer-ug ucundan yapılır; takım üyesi USER bu uçla o kapıyı atlıyordu.
        // Yan etkiden (yeniden adlandırma) ÖNCE denetlenir.
        final Long newUgTeamId = requireUgUnchangedOrCleared(session, existing.getUgTeamId(), item.getUgTeamId(),
                existing.getDomain());
        item.setTlsMode(normalizeTlsMode(item.getTlsMode()));
        // Veri hassasiyeti (kuantum paket G3): gövdede yoksa saklı değer korunur (eski form silmesin); geldiyse doğrulanır.
        // Yönlendirme değil iş verisi — paylaşımla (EDIT) yazan da değiştirebilir.
        item.setDataSensitivity(item.isDataSensitivitySupplied()
                ? normalizeDataSensitivity(item.getDataSensitivity()) : existing.getDataSensitivity());

        // Build diff BEFORE applying changes
        String diffJson = buildInventoryDiff(existing, item, true);
        // Grup / UG takımı / kontrol sıklığı DEĞERLERİ normalize edilip (grup kayıt defteri, UG kuralı, aralık listesi)
        // yazıldıktan SONRA karşılaştırılır (2026-10-22, hata avı ADMIN-10) — yalnız bunlar değişince DOMAIN_EDIT hiç
        // yazılmıyordu ("UG takımını kim kaldırdı?" sorusu cevapsız kalıyordu).
        final String groupBefore = existing.getGroupName();
        final Long ugBefore = existing.getUgTeamId();
        final Integer intervalBefore = existing.getCheckIntervalHours();
        // Geçmiş için AYRI snapshot: buildInventoryDiff elle JSON kuruyor ve yalnız FARKI üretiyor;
        // ürün geçmişi ise "o an tam durum" da tutuyor (AuditDiff ile, aynı maskeleme kurallarıyla).
        Map<String, Object> _histBefore = AuditDiff.snapshot(existing, INVENTORY_FIELDS);

        // ── Domain rename: latest_checks + geçmiş tabloları yeni isme taşı ────
        // Aksi halde SchedulerService.syncLatestChecksToInventory (artık devre
        // dışı ama her ihtimale karşı koruyalım) ya da legacy data kalıntıları
        // eski domain'i boş metadata ile yeniden oluşturuyordu. Plus rename
        // çakışmasını UNIQUE constraint patlamadan önce yakala.
        String oldDomain = existing.getDomain();
        String newDomain = item.getDomain();
        boolean renamed = newDomain != null && oldDomain != null
                && !newDomain.equalsIgnoreCase(oldDomain);
        if (renamed) {
            // Ekleme ucuyla AYNI 409 (2026-09-28): çakışan kaydın sahibi takım + yapısal `existing`. Hedef takım
            // kaydın (düzenlemeyle taşınıyorsa yeni) takımı — "aynı takım" iletisi ona göre seçilir. Silinmiş kayıt adı
            // TUTMAZ (2026-10-07): eski çöp satırı önce kalıcı silinir (hemen yazılır — UNIQUE'e çarpmaz).
            purgeLegacyBinClash(newDomain);
            CertificateInventory clash = liveClash(newDomain);
            if (clash != null && !java.util.Objects.equals(clash.getId(), existing.getId())) {
                throw domainExists(clash, item.getTeamId() != null ? item.getTeamId() : existing.getTeamId(), session);
            }
            int lc = latestCheckRepo.renameDomain(oldDomain, newDomain);
            int cc = certificateCheckRepo.renameDomain(oldDomain, newDomain);
            int ae = alertEventRepo.renameDomain(oldDomain, newDomain);
            int nt = noteRepo.renameDomain(oldDomain, newDomain);
            log.info("Domain renamed: '{}' → '{}' (latest={}, checks={}, alerts={}, notes={})",
                    oldDomain, newDomain, lc, cc, ae, nt);
        }

        // Türev Port / DNS izlemeleri YENİ ada / porta taşınır (2026-11-19, kullanıcı onayı): eskiden eski adla kalıp
        // taramanın atladığı "envanter dışı" kalıntıya dönüşüyorlardı (İzleme Panosu "Duraklatılmış" sayısını şişiriyordu).
        Integer portBefore = existing.getPort();
        Integer portAfter = item.getPort() != null ? item.getPort() : 443;
        if (permanentDeletion != null && oldDomain != null && newDomain != null
                && (!oldDomain.equals(newDomain) || (portBefore != null ? portBefore : 443) != portAfter)) {
            permanentDeletion.retargetDerivedMonitors(oldDomain, portBefore, newDomain, portAfter);
        }

        existing.setDomain(item.getDomain());
        existing.setPort(item.getPort() != null ? item.getPort() : 443);
        existing.setDescription(item.getDescription());
        existing.setOwner(item.getOwner());
        existing.setTags(item.getTags());
        boolean wasActive = Boolean.TRUE.equals(existing.getActive());
        existing.setActive(item.getActive() != null ? item.getActive() : true);
        existing.setExpectedFingerprint(item.getExpectedFingerprint());
        existing.setExpectedSubject(item.getExpectedSubject());
        boolean syTeamChanged = false;
        if (item.getTeamId() != null) {
            // Takım buradan da değişebiliyor (global admin) — transferInventory ile AYNI senkron.
            boolean teamChanged = !java.util.Objects.equals(existing.getTeamId(), item.getTeamId());
            if (teamChanged) requireExistingTeam(item.getTeamId());   // O3 (2026-09-28): olmayan takıma taşıma 400
            existing.setTeamId(item.getTeamId());
            if (teamChanged) derivedMonitorTeamSync.syncTeam(existing.getDomain(), item.getTeamId());
            syTeamChanged = teamChanged;
        }
        // Takım DEĞİŞTİYSE ve UG yeni SY takımıyla aynıysa UG düşer (2026-10-22, hata avı ADMIN-13 — TeamAdminService.moveAll
        // ile aynı kural): kayıt kendi UG takımına taşınınca iki rolde aynı takım kalıyordu.
        existing.setUgTeamId(syTeamChanged && newUgTeamId != null && newUgTeamId.equals(existing.getTeamId()) ? null : newUgTeamId);
        // Bildirim grubu: SAHIPLIK dogrulanir -- baska takimin grubu envantere yazilamaz
        // (monitor tarafindaki applyNotificationGroup ile ayni kural).
        existing.setNotificationGroupId(
                validInventoryGroup(item.getNotificationGroupId(), existing.getTeamId()));
        // 7/24 (NOC, 2026-09-27): YALNIZ gövdede gelen alan yazılır — alanı bilmeyen bir istemcinin (eski form)
        // her düzenlemesi 7/24 bildirimini sessizce kapatırdı. Var olmayan grup kimliği düşer.
        if (item.isNocNotifySupplied()) existing.setNocNotify(Boolean.TRUE.equals(item.getNocNotify()));
        if (item.isNocGroupIdsSupplied()) existing.setNocGroupIds(nocMonitors != null
                ? nocMonitors.sanitizeGroupIds(item.getNocGroupIds()) : item.getNocGroupIds());
        // Sorumlu Ekipler — DORT setter da sart. Biri atlanirsa o alan formda kaydedilmis
        // GORUNUR ama sayfa yenilenince kaybolur (CLAUDE.md'deki 1 numarali envanter bug'i).
        existing.setSvcMgmtContact(item.getSvcMgmtContact());
        existing.setAppDevContact(item.getAppDevContact());
        existing.setIisAdminContact(item.getIisAdminContact());
        existing.setWafAdminContact(item.getWafAdminContact());
        existing.setExternalVendor(item.getExternalVendor());
        existing.setActionRequired(item.getActionRequired());
        existing.setOpenshift(item.getOpenshift());
        existing.setSslPinning(item.getSslPinning());
        existing.setInternalCert(item.getInternalCert());
        existing.setJksKeystore(item.getJksKeystore());
        existing.setServerUpdate(item.getServerUpdate());
        existing.setNetscaler(item.getNetscaler());
        existing.setWafEnabled(item.getWafEnabled());
        existing.setInUse(item.getInUse());
        existing.setEvCertificate(item.getEvCertificate());
        existing.setTransferredToSy(item.getTransferredToSy());
        existing.setUseProxy(item.getUseProxy());
        // SETTER UNUTULURSA alan kaydeder GÖRÜNÜR ama yeniden açılışta kaybolur — bu kesimin
        // bir numaralı sessiz hatası; kontrol listesinde ayrıca yazılı.
        existing.setTimeoutSeconds(item.getTimeoutSeconds());
        existing.setTlsMode(item.getTlsMode());
        existing.setCheckIntervalHours(normalizeInterval(item.getCheckIntervalHours()));
        existing.setPurchasedBy(item.getPurchasedBy());
        existing.setPlatform(normalizePlatform(item.getPlatform()));
        existing.setPlatformDetail(blankToNull(item.getPlatformDetail()));
        existing.setChangeDescription(item.getChangeDescription());
        existing.setTier(item.getTier());
        existing.setDataSensitivity(item.getDataSensitivity());   // yukarıda normalize / korunmuş (setter tuzağı!)
        existing.setGroupName(monitoringGroupService.getOrCreate(existing.getTeamId(), "cert", item.getGroupName(), actor(session)));
        existing.setUpdatedAt(now());
        // "Son güncelleyen" künyesi (2026-10-22, hata avı ADMIN-4): updated_at "şimdi" olurken updated_by boş / eski kalıyordu
        // — sertifika penceresinin Değişiklikler kartı "Bilinmiyor" ya da yanlış kişiyi gösteriyordu.
        monitorHistory.stampUpdated(existing, session);
        CertificateInventory saved = inventoryRepo.save(existing);

        // Pasife alındıysa (true→false) açık alarmları sessizce kapat — izleme durduğundan
        // aksi halde otomatik çözülemezler (toplu pasif akışıyla aynı semantik).
        int alertsClosed = 0;
        if (wasActive && Boolean.FALSE.equals(saved.getActive()) && saved.getDeletedAt() == null) {
            alertsClosed = escalationService.closeAlertsOnDeactivate(saved.getDomain());
        }

        StringBuilder extra = new StringBuilder();
        fieldDiff(extra, "groupName", groupBefore, saved.getGroupName());
        fieldDiff(extra, "ugTeamId", ugBefore, saved.getUgTeamId());
        fieldDiff(extra, "checkIntervalHours", intervalBefore, saved.getCheckIntervalHours());
        diffJson = mergeDiff(diffJson, extra);
        if (!diffJson.equals("{}")) {
            auditService.recordAction("DOMAIN_EDIT", session, request,
                    "CERTIFICATE", saved.getDomain(), diffJson);
        }
        monitorHistory.record(MonitorHistoryService.INVENTORY, saved.getId(), saved.getDomain(), saved.getTeamId(),
                MonitorHistoryService.UPDATE, _histBefore, AuditDiff.snapshot(saved, INVENTORY_FIELDS), null, session);
        return ok(Map.of("data", saved, "alertsClosed", alertsClosed));
    }

    /** Elle yüklenen sertifika sürümleri (2026-10-06) — isteğe bağlı (dilimli test bağlamında yok). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.ManualCertificateVersionRepository manualVersionRepo;

    /**
     * Liste/tekil okuma: manuel satırların geçerli sürüm numarası + yüklenme anı — TEK sorgu; manuel satır yoksa sorgu
     * YOK (ağ kayıtlarının yanıtı bugünküyle aynı).
     */
    private void applyManualVersionSummary(List<CertificateInventory> items) {
        if (manualVersionRepo == null || items == null || items.isEmpty()) return;
        Map<Long, CertificateInventory> manual = new HashMap<>();
        for (CertificateInventory it : items) if (it.isManual() && it.getId() != null) manual.put(it.getId(), it);
        if (manual.isEmpty()) return;
        try {
            for (com.sitemonitor.model.ManualCertificateVersion v : manualVersionRepo.findByInventoryIdInAndCurrentTrue(manual.keySet())) {
                CertificateInventory it = manual.get(v.getInventoryId());
                if (it == null) continue;
                it.setManualVersion(v.getVersion());
                it.setManualUploadedAt(v.getUploadedAt());
            }
        } catch (Exception e) {
            log.debug("Manuel sertifika sürüm özeti okunamadı: {}", e.toString());
        }
    }

    /** Tanılama uçları elle yüklenen sertifikada çalışmaz (ağ adresi yok) — 409 {@code MANUAL_CERT}. */
    private void rejectManualTarget(String rawDomain) {
        if (rawDomain == null || rawDomain.isBlank()) return;
        inventoryRepo.findFirstByDomainIgnoreCaseOrderByIdAsc(rawDomain.trim())
                .filter(i -> i.getDeletedAt() == null)   // silme KALICI (2026-10-07) — eski çöp satırı hedef sayılmaz
                .filter(CertificateInventory::isManual)
                .ifPresent(i -> { throw CertificateController.manualCertConflict(); });
    }

    private String buildInventoryDiff(CertificateInventory o, CertificateInventory n, boolean isAdmin) {
        StringBuilder sb = new StringBuilder("{");
        fieldDiff(sb, "domain",             o.getDomain(),               n.getDomain());
        fieldDiff(sb, "port",               o.getPort(),                 n.getPort() != null ? n.getPort() : 443);
        fieldDiff(sb, "active",             o.getActive(),               n.getActive() != null ? n.getActive() : true);
        fieldDiff(sb, "tier",               o.getTier(),                 n.getTier());
        fieldDiff(sb, "dataSensitivity",    o.getDataSensitivity(),      n.getDataSensitivity());
        fieldDiff(sb, "description",        o.getDescription(),          n.getDescription());
        fieldDiff(sb, "owner",              o.getOwner(),                n.getOwner());
        fieldDiff(sb, "tags",               o.getTags(),                 n.getTags());
        fieldDiff(sb, "externalVendor",     o.getExternalVendor(),       n.getExternalVendor());
        fieldDiff(sb, "actionRequired",     o.getActionRequired(),       n.getActionRequired());
        fieldDiff(sb, "openshift",          o.getOpenshift(),            n.getOpenshift());
        fieldDiff(sb, "sslPinning",         o.getSslPinning(),           n.getSslPinning());
        fieldDiff(sb, "internalCert",       o.getInternalCert(),         n.getInternalCert());
        fieldDiff(sb, "jksKeystore",        o.getJksKeystore(),          n.getJksKeystore());
        fieldDiff(sb, "serverUpdate",       o.getServerUpdate(),         n.getServerUpdate());
        fieldDiff(sb, "netscaler",          o.getNetscaler(),            n.getNetscaler());
        fieldDiff(sb, "wafEnabled",         o.getWafEnabled(),           n.getWafEnabled());
        fieldDiff(sb, "inUse",              o.getInUse(),                n.getInUse());
        fieldDiff(sb, "evCertificate",      o.getEvCertificate(),        n.getEvCertificate());
        fieldDiff(sb, "transferredToSy",    o.getTransferredToSy(),      n.getTransferredToSy());
        fieldDiff(sb, "useProxy",           o.getUseProxy(),             n.getUseProxy());
        fieldDiff(sb, "timeoutSeconds",     o.getTimeoutSeconds(),       n.getTimeoutSeconds());
        fieldDiff(sb, "tlsMode",            o.getTlsMode(),              n.getTlsMode());
        fieldDiff(sb, "purchasedBy",        o.getPurchasedBy(),          n.getPurchasedBy());
        fieldDiff(sb, "platform",           o.getPlatform(),             n.getPlatform());
        fieldDiff(sb, "platformDetail",     o.getPlatformDetail(),       n.getPlatformDetail());
        fieldDiff(sb, "changeDescription",  o.getChangeDescription(),    n.getChangeDescription());
        fieldDiff(sb, "expectedFingerprint",o.getExpectedFingerprint(),  n.getExpectedFingerprint());
        fieldDiff(sb, "expectedSubject",    o.getExpectedSubject(),      n.getExpectedSubject());
        fieldDiff(sb, "notificationGroupId", o.getNotificationGroupId(), n.getNotificationGroupId());
        if (n.isNocNotifySupplied())   fieldDiff(sb, "nocNotify",   Boolean.TRUE.equals(o.getNocNotify()), Boolean.TRUE.equals(n.getNocNotify()));
        if (n.isNocGroupIdsSupplied()) fieldDiff(sb, "nocGroupIds", o.getNocGroupIds(), n.getNocGroupIds());
        fieldDiff(sb, "svcMgmtContact",  o.getSvcMgmtContact(),  n.getSvcMgmtContact());
        fieldDiff(sb, "appDevContact",   o.getAppDevContact(),   n.getAppDevContact());
        fieldDiff(sb, "iisAdminContact", o.getIisAdminContact(), n.getIisAdminContact());
        fieldDiff(sb, "wafAdminContact", o.getWafAdminContact(), n.getWafAdminContact());
        if (isAdmin && n.getTeamId() != null)
            fieldDiff(sb, "teamId",         o.getTeamId(),               n.getTeamId());
        if (sb.length() > 1 && sb.charAt(sb.length() - 1) == ',') sb.deleteCharAt(sb.length() - 1);
        sb.append('}');
        return sb.toString();
    }

    /**
     * Envantere yazilabilecek bildirim grubu — grup o takima ait ve aktif degilse null'a duser.
     *
     * <p>Sessiz null'lama bilincli: envanter satiri toplu ice aktarma/transfer yollarindan da
     * guncelleniyor; oralarda 400 firlatmak koca bir aktarimi tek satir yuzunden dusururdu.
     * Yanlis takimin listesine posta gondermektense takim varsayilanina dusmek dogru taraftir.
     */
    private Long validInventoryGroup(Long requested, Long teamId) {
        if (requested == null || teamId == null) return null;
        return inventoryGroupRepo.findById(requested)
                .filter(g -> teamId.equals(g.getTeamId()) && Boolean.TRUE.equals(g.getActive()))
                .map(com.sitemonitor.model.NotificationGroup::getId)
                .orElse(null);
    }

    /**
     * SY takımı değişen envanter kaydının yönlendirme alanları (2026-10-22, hata avı ADMIN-13 — {@code TeamAdminService
     * .moveAll} ile aynı kural): eski takımın bildirim grubu yeni takımda geçerli değilse düşer (kayıt eski takıma dönünce
     * bayat grup sessizce yeniden devreye giriyordu), UG takımı yeni SY takımıyla aynıysa temizlenir.
     */
    private void applyTeamChangeRouting(CertificateInventory inv) {
        inv.setNotificationGroupId(validInventoryGroup(inv.getNotificationGroupId(), inv.getTeamId()));
        if (inv.getUgTeamId() != null && inv.getUgTeamId().equals(inv.getTeamId())) inv.setUgTeamId(null);
    }

    /** {@link #buildInventoryDiff} çıktısına {@link #fieldDiff} ile üretilmiş ek alanları ("a":{...},) ekler. */
    static String mergeDiff(String diffJson, StringBuilder extra) {
        if (extra.length() == 0) return diffJson;
        String body = extra.charAt(extra.length() - 1) == ',' ? extra.substring(0, extra.length() - 1) : extra.toString();
        if ("{}".equals(diffJson)) return "{" + body + "}";
        return diffJson.substring(0, diffJson.length() - 1) + "," + body + "}";
    }

    private void fieldDiff(StringBuilder sb, String field, Object oldVal, Object newVal) {
        if (!Objects.equals(oldVal, newVal)) {
            sb.append('"').append(field).append("\":{\"from\":")
              .append(toJsonVal(oldVal)).append(",\"to\":")
              .append(toJsonVal(newVal)).append("},");
        }
    }

    private String toJsonVal(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return v.toString();
        String s = v.toString().replace("\\", "\\\\").replace("\"", "\\\"")
                               .replace("\n", "\\n").replace("\r", "");
        return '"' + s + '"';
    }

    /** tls_mode: null/blank → null (inherit global); only "browser"/"default" allowed. */
    /** Kontrol sıklığı (saat): izin verilen değerler; başka/boş → null (genel zamanlama). */
    /** Platform kataloğu (2026-09-22): Ayarlar → Platformlar. İsteğe bağlı enjeksiyon (@WebMvcTest bağlamı); yokken yalnız
     *  biçim doğrulanır (üst-harf slug). Bilinmeyen değer → null: sessiz bozuk değer yerine boş. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.PlatformService platformService;
    String normalizePlatform(String v) {
        if (v == null || v.isBlank()) return null;
        if (platformService != null) return platformService.normalize(v);
        String u = v.trim().toUpperCase(java.util.Locale.ROOT);
        return u.matches("^[A-Z0-9_]{2,20}$") ? u : null;
    }
    private static String blankToNull(String v) { return v == null || v.isBlank() ? null : v.trim(); }

    static Integer normalizeInterval(Integer h) {
        if (h == null) return null;
        return java.util.Set.of(1, 6, 12, 24, 168).contains(h) ? h : null;
    }

    /** Veri hassasiyeti (kuantum paket G3): boş → null, kod / TR-EN etiket → kod; tanınmayan değer 400 alan {@code data_sensitivity}. */
    static String normalizeDataSensitivity(String v) {
        try {
            return com.sitemonitor.model.DataSensitivity.normalize(v);
        } catch (IllegalArgumentException e) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(
                    com.sitemonitor.model.DataSensitivity.FIELD,
                    com.sitemonitor.util.Msg.t("Veri hassasiyeti Genel, İç, Gizli ya da Çok gizli olmalı.",
                            "Data sensitivity must be Public, Internal, Confidential or Secret."));
        }
    }

    private String normalizeTlsMode(String v) {
        if (v == null || v.isBlank()) return null;
        String m = v.trim().toLowerCase(java.util.Locale.ROOT);
        if (!m.equals("browser") && !m.equals("default")) {
            throw new IllegalArgumentException("tls_mode must be 'browser' or 'default'");
        }
        return m;
    }

    /** Tanı: pod'a ulaşan forwarding başlıkları + remoteAddr + çözülen IP. Loglardaki
     *  client IP yanlışsa (proxy IP), gerçek IP'nin hangi başlıkta olduğunu görmek için. */
    @GetMapping("/client-ip-debug")
    public ResponseEntity<Map<String, Object>> clientIpDebug(HttpServletRequest request, HttpSession session) {
        requireAdmin(session);
        return ok(Map.of("data", clientIpResolver.debugInfo(request)));
    }

    // ── Connection diagnostics ────────────────────────────────────────────────

    @PostMapping("/diagnostics")
    public ResponseEntity<Map<String, Object>> runDiagnostics(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String domain = body.get("domain") != null ? body.get("domain").toString().trim() : null;
        rejectManualTarget(domain);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        domain = validateDiagTarget(domain);
        requireAdminOrMonitoredDomain(session, domain);
        requirePerm(session, "diagnostics.run", "execute");
        Long portRaw = toLong(body.get("port"));
        int port = portRaw != null ? portRaw.intValue() : 443;
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        Map<String, Object> data = diagnosticsService.diagnose(domain, port);
        auditService.recordAction("DIAGNOSTICS_RUN", session, request,
                "CERTIFICATE", domain, "{\"port\":" + port + "}");
        // Tanılama geçmişi — kim/ne zaman/nereden/sonuç
        boolean ok = data.get("combos") instanceof List<?> combos
                && combos.stream().anyMatch(c -> c instanceof Map<?, ?> m && "ok".equals(m.get("status")));
        diagnosticHistoryService.record(domain, port, "CONNECTION",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, connectionSummary(data), data);
        return ok(Map.of("data", data));
    }

    /** Derin SSL/TLS taraması — openssl s_client çeşitli parametrelerle. */
    @PostMapping("/diagnostics/openssl")
    public ResponseEntity<Map<String, Object>> runOpensslDiagnostics(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String domain = body.get("domain") != null ? body.get("domain").toString().trim() : null;
        rejectManualTarget(domain);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        domain = validateDiagTarget(domain);
        requireAdminOrMonitoredDomain(session, domain);
        requirePerm(session, "diagnostics.run", "execute");
        Long portRaw = toLong(body.get("port"));
        int port = portRaw != null ? portRaw.intValue() : 443;
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        Map<String, Object> data = opensslDiagnosticsService.probe(domain, port);
        auditService.recordAction("DIAGNOSTICS_OPENSSL", session, request,
                "CERTIFICATE", domain, "{\"port\":" + port + "}");
        boolean ok = Boolean.TRUE.equals(data.get("available"));
        diagnosticHistoryService.record(domain, port, "OPENSSL",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, opensslSummary(data), data);
        return ok(Map.of("data", data));
    }

    /** Ağ derin analizi — ping/traceroute/dns/tcp/curl/ip. */
    @PostMapping("/diagnostics/network")
    public ResponseEntity<Map<String, Object>> runNetworkDiagnostics(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String domain = body.get("domain") != null ? body.get("domain").toString().trim() : null;
        rejectManualTarget(domain);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        domain = validateDiagTarget(domain);
        requireAdminOrMonitoredDomain(session, domain);
        requirePerm(session, "diagnostics.run", "execute");
        Long portRaw = toLong(body.get("port"));
        int port = portRaw != null ? portRaw.intValue() : 443;
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        Map<String, Object> data = networkDiagnosticsService.analyze(domain, port);
        auditService.recordAction("DIAGNOSTICS_NETWORK", session, request,
                "CERTIFICATE", domain, "{\"port\":" + port + "}");
        Object okC = data.get("ok_count");
        Object total = data.get("total");
        boolean ok = okC instanceof Number n && n.intValue() > 0;
        diagnosticHistoryService.record(domain, port, "NETWORK",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, okC + "/" + total + " kontrol OK", data);
        return ok(Map.of("data", data));
    }

    /** HSTS analizi — Strict-Transport-Security başlığını okur, yönergeleri ayrıştırır,
     *  neyi nasıl kontrol ettiğini ve neyi bulamadığını açıklar. */
    @PostMapping("/diagnostics/hsts")
    public ResponseEntity<Map<String, Object>> runHstsDiagnostics(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String domain = body.get("domain") != null ? body.get("domain").toString().trim() : null;
        rejectManualTarget(domain);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        domain = validateDiagTarget(domain);
        requireAdminOrMonitoredDomain(session, domain);
        requirePerm(session, "diagnostics.run", "execute");
        Long portRaw = toLong(body.get("port"));
        int port = portRaw != null ? portRaw.intValue() : 443;
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        // Envanterdeki vekil tercihi BURADA da geçerli: elle tanılama ile Sağlık sekmesi
        // aynı yoldan çıkmalı, yoksa iki ekran aynı domain için farklı cevap verir.
        boolean forceProxy = inventoryRepo.findByDomain(domain)
                .map(ci -> Boolean.TRUE.equals(ci.getUseProxy()))
                .orElse(true);          // envanterde yoksa eski davranış: vekil varsa kullan
        Map<String, Object> data = hstsDiagnosticsService.diagnose(domain, port, forceProxy);
        auditService.recordAction("DIAGNOSTICS_HSTS", session, request,
                "CERTIFICATE", domain, "{\"port\":" + port + "}");
        String verdict = String.valueOf(data.get("verdict"));
        boolean ok = "ok".equals(data.get("status"));
        diagnosticHistoryService.record(domain, port, "HSTS",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, "HSTS: " + verdict, data);
        return ok(Map.of("data", data));
    }

    /** Alan adı (registrar) süre bitişi tanılaması — RDAP/WHOIS zincirini adım adım koşar ve
     *  proxy/PKIX/port-43 sorunlarını görünür kılar. Başarılı sonuç eşleşen envanter satırlarına yazılır. */
    @PostMapping("/diagnostics/domain-expiry")
    public ResponseEntity<Map<String, Object>> runDomainExpiryDiagnostics(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String domain = body.get("domain") != null ? body.get("domain").toString().trim() : null;
        rejectManualTarget(domain);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        domain = validateRegistryTarget(domain);
        requireDomainExpiryScope(session, domain);
        requirePerm(session, "diagnostics.run", "execute");
        // Kullanıcı-başı hız sınırı (10/dk) — RDAP/WHOIS registry'lerini dövmemek için.
        Long uid = userIdFromSession(session);
        checkDomainDiagRate(uid != null ? "u" + uid : "ip" + clientIp(request));

        // DEĞİŞTİRİLEBİLİR kopya: aşağıda data.put(...) yapılıyor ve servis bir gün
        // değiştirilemez harita dönerse uç 500 verirdi (sessiz, yalnız o dalda).
        Map<String, Object> data = new LinkedHashMap<>(domainExpiryDiagnosticsService.diagnose(domain));
        String source = String.valueOf(data.get("source"));
        boolean ok = !"FAILED".equals(source) && data.get("expiry_date") != null;

        // Tani SONUCU yaziliyor: ayni degerler zaten diagnosticHistoryService'e gidiyor,
        // denetimde "bir tani kosuldu" demek tek basina hicbir soruyu cevaplamiyordu.
        auditService.recordAction("DIAGNOSTICS_DOMAIN_EXPIRY", session, request,
                "DOMAIN", domain, AuditDetail.of("source", source, "ok", ok,
                        "expiry_date", data.get("expiry_date"), "registrar", data.get("registrar")));
        diagnosticHistoryService.record(domain, null, "DOMAIN_EXPIRY",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, "DOMAIN_EXPIRY: " + source, data);

        // Başarılı → taze süre bitişini eşleşen envanter satır(lar)ına yaz (best-effort; hata diagnostic'i bozmaz).
        if (ok) {
            data.put("persisted", persistDomainExpiryToInventory(
                    String.valueOf(data.get("registrable")),
                    (String) data.get("expiry_date"),
                    (String) data.get("registrar")));
        }
        return ok(Map.of("data", data));
    }

    /** Kurumsal SSL-inspection proxy'sinin sunduğu CA zincirini yakalar ve "Güvenilir CA paketi (PEM)"
     *  alanına yapıştırılmaya hazır PEM olarak döner. Pod içinden çalışır → CA'yı UI'dan almayı sağlar. */
    @PostMapping("/diagnostics/proxy-ca-chain")
    public ResponseEntity<Map<String, Object>> captureProxyCaChain(
            @RequestBody(required = false) Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        requirePerm(session, "diagnostics.run", "execute");
        Long uid = userIdFromSession(session);
        checkDomainDiagRate(uid != null ? "u" + uid : "ip" + clientIp(request));

        String host = (body != null && body.get("host") != null && !body.get("host").toString().isBlank())
                ? body.get("host").toString().trim() : "data.iana.org";
        rejectManualTarget(host);   // elle yüklenen sertifikanın ağ adresi yok → 409 MANUAL_CERT (2026-10-06)
        // Kardeş tanılama uçları (/diagnostics, /openssl, /network, /hsts, /domain-expiry) admin
        // olmayanı envanter domain'leriyle sınırlar; bu uç tek başına sınırsızdı (pod egress'inden
        // keyfi host:port'a TLS el sıkışması). Aynı kapı burada da.
        requireAdminOrMonitoredDomain(session, host);
        host = validateDiagTarget(host);
        Long portRaw = body != null ? toLong(body.get("port")) : null;
        int port = portRaw != null ? portRaw.intValue() : 443;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535");

        Map<String, Object> data = proxyCaExportService.capture(host, port);
        boolean ok = Boolean.TRUE.equals(data.get("ok"));
        auditService.recordAction("DIAGNOSTICS_PROXY_CA_CHAIN", session, request, "DOMAIN", host, "{\"port\":" + port + "}");
        diagnosticHistoryService.record(host, port, "PROXY_CA_CHAIN",
                actor(session), userIdFromSession(session), teamId(session), clientIp(request),
                ok, "PROXY_CA_CHAIN: " + (ok ? data.get("ca_count") + " CA" : data.get("error_class")), data);
        return ok(Map.of("data", data));
    }

    /** Süre bitişini registrable domain'i eşleşen aktif envanter satırlarına yazar; güncellenen satır sayısını döner.
     *  Tek kaynak {@link DomainExpiryRefreshService#persistToInventory} (zamanlı tazeleme de aynı yolu kullanır). */
    private int persistDomainExpiryToInventory(String registrable, String expiry, String registrar) {
        return domainExpiryRefreshService.persistToInventory(registrable, expiry, registrar);
    }

    /** Sliding-window hız sınırı; aşılırsa 429 TOO_MANY_REQUESTS fırlatır. */
    private void checkDomainDiagRate(String key) {
        long now = System.currentTimeMillis();
        pruneDomainDiagRate(now);
        Deque<Long> dq = domainDiagRate.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (dq) {
            while (!dq.isEmpty() && now - dq.peekFirst() > DOMAIN_DIAG_WINDOW_MS) dq.pollFirst();
            if (dq.size() >= DOMAIN_DIAG_MAX_PER_MIN) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Çok fazla tanılama isteği — dakikada en fazla " + DOMAIN_DIAG_MAX_PER_MIN + ". Lütfen bekleyin.");
            }
            dq.addLast(now);
        }
    }

    /** Uzun uptime'da map anahtarları birikmesin: penceresi boşalan anahtarları at
     *  (AuthController.pruneRateLimitState deseni); aşırı durumda sert clear() backstop'u
     *  (CaAutoPinService cap deseni). Yalnız eşik aşıldığında çalışır — sıcak yolda maliyetsiz. */
    private void pruneDomainDiagRate(long now) {
        if (domainDiagRate.size() <= 1_000) return;
        domainDiagRate.entrySet().removeIf(e -> {
            Deque<Long> dq = e.getValue();
            synchronized (dq) {
                while (!dq.isEmpty() && now - dq.peekFirst() > DOMAIN_DIAG_WINDOW_MS) dq.pollFirst();
                return dq.isEmpty();
            }
        });
        if (domainDiagRate.size() > 10_000) domainDiagRate.clear();
    }

    /** Domain tanılama geçmişi listesi (resultJson hariç özet). */
    @GetMapping("/diagnostics/history")
    public ResponseEntity<Map<String, Object>> diagnosticsHistory(
            @RequestParam String domain, HttpSession session) {
        domain = validateDomain(domain);
        requireAdminOrMonitoredDomain(session, domain);
        requirePerm(session, "diagnostics.history", "view");
        List<Map<String, Object>> data = diagnosticHistoryService.history(domain).stream()
                .map(d -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", d.getId());
                    m.put("run_type", d.getRunType());
                    m.put("executed_by", d.getExecutedBy());
                    m.put("executed_at", d.getExecutedAt());
                    m.put("source_ip", d.getSourceIp());
                    m.put("port", d.getPort());
                    m.put("success", d.getSuccess());
                    m.put("summary", d.getSummary());
                    return m;
                }).toList();
        // source_ip = tanılamayı ÇALIŞTIRAN kişinin istemci IP'si (kimlik izi): yalnız global yönetici + AUDIT görür (2026-12-03)
        return ok(IdentityMask.forSession(Map.of("data", data), session));
    }

    /** Tek geçmiş kaydı — saklanan tam sonucu (resultJson) yeniden gösterim için. */
    @GetMapping("/diagnostics/history/{id}")
    public ResponseEntity<Map<String, Object>> diagnosticsHistoryDetail(
            @PathVariable Long id, HttpSession session) {
        com.sitemonitor.model.DiagnosticRun d = diagnosticHistoryService.get(id);
        // İzleme tanılamaları (HTTP / keyword / ping / port / DNS — anahtar "<tür>-monitor:<id>") kendi uçlarından,
        // kendi takım kapsamıyla okunur; bu (sertifika/alan adı) geçmiş ucu onları kimliğiyle bile AÇMAZ (2026-10-05).
        if (com.sitemonitor.service.diagnose.NetDiagnosticsHistory.isMonitorRun(d)) {
            throw new java.util.NoSuchElementException("Diagnostic run not found: " + id);
        }
        requireAdminOrMonitoredDomain(session, d.getDomain());
        requirePerm(session, "diagnostics.history", "view");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("domain", d.getDomain());
        m.put("port", d.getPort());
        m.put("run_type", d.getRunType());
        m.put("executed_by", d.getExecutedBy());
        m.put("executed_at", d.getExecutedAt());
        m.put("source_ip", d.getSourceIp());
        m.put("success", d.getSuccess());
        m.put("summary", d.getSummary());
        m.put("result_json", d.getResultJson());
        return ok(IdentityMask.forSession(Map.of("data", m), session));   // kimlik izi kapısı (source_ip)
    }

    /** "3/4 kombinasyon OK" tarzı kısa CONNECTION özeti. */
    private String connectionSummary(Map<String, Object> data) {
        if (!(data.get("combos") instanceof List<?> combos)) return "—";
        long ok = combos.stream().filter(c -> c instanceof Map<?, ?> m && "ok".equals(m.get("status"))).count();
        return ok + "/" + combos.size() + " kombinasyon OK";
    }

    /** "TLS1.0 açık; 2 bayrak" tarzı kısa OPENSSL özeti. */
    private String opensslSummary(Map<String, Object> data) {
        if (!Boolean.TRUE.equals(data.get("available"))) return "openssl bulunamadı";
        StringBuilder sb = new StringBuilder();
        if (data.get("protocols") instanceof List<?> protos) {
            String weak = protos.stream()
                    .filter(p -> p instanceof Map<?, ?> m
                            && Boolean.TRUE.equals(m.get("supported")) && "HIGH".equals(m.get("risk")))
                    .map(p -> String.valueOf(((Map<?, ?>) p).get("proto")))
                    .reduce((a, b) -> a + ", " + b).orElse(null);
            sb.append(weak != null ? "Zayıf protokol açık: " + weak : "Zayıf protokol yok");
        }
        if (data.get("flags") instanceof List<?> flags && !flags.isEmpty()) {
            sb.append("; ").append(flags.size()).append(" sertifika bayrağı");
        }
        return sb.toString();
    }

    /** İstek IP'si — merkezî, yapılandırılabilir resolver (proxy/LB başlıkları). */
    private String clientIp(HttpServletRequest request) {
        return clientIpResolver.resolve(request);
    }

    /**
     * Envanter kaydını KALICI siler (2026-10-07, kullanıcı kararı: "silme işlemi her şekilde kalıcı olsun"). Çöp kutusu
     * YOK: kayıt, kontrol geçmişi, notlar, elle yüklenen sürümler, türev Port/DNS izlemeleri ve ilgili seriler tek işlemde
     * gider ({@link com.sitemonitor.service.PermanentDeletionService}); açık alarmlar önce sessizce kapanır (sahip anahtarı
     * kuralıyla). Kalan iz: kapanmış alarm geçmişi, denetim ({@code DOMAIN_DELETE}, "permanent":true) ve ürün geçmişindeki
     * {@code DELETE} satırı (silme anının tam görüntüsü). Kapılar değişmedi: takım kapsamlı yönetici + {@code inventory.crud/edit}.
     */
    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @DeleteMapping("/inventory/{id}")
    @Transactional
    public ResponseEntity<Map<String, Object>> deleteInventory(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        return inventoryRepo.findById(id).map(inv -> {
            requireInventoryDeleter(session, inv.getTeamId());
            requirePerm(session, "inventory.crud", "edit");
            Map<String, Object> snapshot = AuditDiff.snapshot(inv, INVENTORY_FIELDS);
            // Geçmiş satırı silmeden ÖNCE ve AYNI işlemde: silme geri alınırsa "silindi" izi de kalmaz.
            monitorHistory.record(MonitorHistoryService.INVENTORY, inv.getId(), inv.getDomain(), inv.getTeamId(),
                    MonitorHistoryService.DELETE, snapshot, snapshot, PERMANENT_DELETE_NOTE, session);
            var result = requireDeletion().deleteInventory(inv);
            auditService.recordAction("DOMAIN_DELETE", session, request,
                    "CERTIFICATE", result.domain(), deleteAuditDetail(result));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", "Deleted");
            body.put("permanent", true);
            body.put("id", result.id());            // arayüz kaydı ANINDA listeden düşürür (iyimser kaldırma, 2026-10-07)
            body.put("domain", result.domain());
            body.put("alertsClosed", result.alertsClosed());
            body.put("checksDeleted", result.checksDeleted());
            return ok(body);
        }).orElse(ResponseEntity.notFound().build());
    }

    /** Ürün geçmişindeki DELETE satırının notu — silmenin kalıcı olduğunu satırın kendisi söyler. */
    private static final String PERMANENT_DELETE_NOTE = "kalıcı silme";

    /** Tekil silmenin denetim ayrıntısı — kalıcı olduğu, kapanan alarm ve silinen satır sayıları (forensics). */
    private static String deleteAuditDetail(com.sitemonitor.service.PermanentDeletionService.InventoryDeletion r) {
        StringBuilder sb = new StringBuilder("{\"permanent\":true,\"teamId\":").append(r.teamId())
                .append(",\"inventoryId\":").append(r.id())
                .append(",\"alertsClosed\":").append(r.alertsClosed())
                .append(",\"derivedMonitorsDeleted\":").append(r.derivedMonitors())
                .append(",\"rowsDeleted\":{");
        boolean first = true;
        for (Map.Entry<String, Integer> e : r.rows().entrySet()) {
            if (!first) sb.append(',');
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
            first = false;
        }
        return sb.append("}}").toString();
    }

    /**
     * Toplu envanter işlemi — seçili domain'leri tek istekte aktif/pasif yapar ya da siler.
     * action ∈ {activate, deactivate, delete}. Yetki tekil uçlarla aynı: girişte
     * admin/team-admin şartı, ardından her kayıt için takım kapsamı (yetkisiz/yok olan
     * kayıt atlanır; tek kaydın yetkisizliği partiyi düşürmez). "delete" tekil silmeyle birebir:
     * KALICI (2026-10-07) — kayıt ve verisi gider, açık alarmlar kapanır; tüm parti tek işlemdir.
     *
     * <p>QA ISSUE-001 (2026-09-13): {@code @CacheEvict} bu javadoc ile metot arasına giren
     * {@code applyBulkContacts} yardımcısına kaymıştı (2026-08-25) — özel metotta proxy çalışmaz,
     * toplu pasifleştirme/silme/kademe sonrası liste 5 dk bayat kalıyordu. Ek, artık uç metodunda.
     */
    /**
     * Toplu "sorumlu ekip ata" — YALNIZ gövdede GÖNDERİLEN alanları yazar.
     *
     * <p>Gönderilmeyen alana DOKUNULMAZ (boş string ile ezilmez): kullanıcı yalnız IISAdmin'i
     * doldurup 200 kayda uygulamak istediğinde diğer üç alanın silinmesi sessiz bir veri kaybı
     * olurdu. Bir alanı KASITLI temizlemek için değeri açıkça boş string gönderilir.
     */
    private void applyBulkContacts(CertificateInventory inv, Map<String, Object> body) {
        if (body.containsKey("svc_mgmt_contact"))  inv.setSvcMgmtContact(trimOrNull(body.get("svc_mgmt_contact")));
        if (body.containsKey("app_dev_contact"))   inv.setAppDevContact(trimOrNull(body.get("app_dev_contact")));
        if (body.containsKey("iis_admin_contact")) inv.setIisAdminContact(trimOrNull(body.get("iis_admin_contact")));
        if (body.containsKey("waf_admin_contact")) inv.setWafAdminContact(trimOrNull(body.get("waf_admin_contact")));
    }

    private static String trimOrNull(Object o) {
        if (o == null) return null;
        String v = o.toString().trim();
        return v.isEmpty() ? null : v;
    }

    /** Toplu envanter işleminin geçmiş notu — NocController'ın "toplu 7/24 işlemi" deseni: satır toplu yoldan geldiğini söyler. */
    private static final Map<String, String> BULK_HISTORY_NOTE = Map.of(
            "activate", "toplu etkinleştirme",
            "deactivate", "toplu pasife alma",
            "delete", "toplu silme",
            "set-contacts", "toplu sorumlu ekip ataması",
            "set-tier", "toplu kademe ataması",
            "set-team", "toplu takım aktarımı");

    /**
     * Toplu envanter işleminin ürün geçmişi satırı (2026-09-28): tekil uçlarla AYNI tür/kimlik/ad/takım/aktör/alan listesi —
     * silme {@code DELETE} ({@link #deleteInventory}), diğer eylemler {@code UPDATE} ({@link #updateInventory}: aktiflik,
     * sorumlular, kademe, takım aynı PUT'tan geçer). Eskiden toplu yol hiç yazmıyordu: toplu silinen kayıt İzleme
     * Değişiklikleri'nde görünmüyor ve "silinmiş" rozetini alamıyordu ({@code findDeletedAmong} = son olay DELETE).
     *
     * <p>Değişmeyen kayıt (zaten aktif olanı etkinleştir, aynı kademe) için satır YAZILMAZ: {@code record} not taşıyan
     * UPDATE'i değişiklik olmasa da yazdığı için bu kontrol burada. Çağıran {@code @Transactional}: satır silmeyle aynı
     * işlemde — geri alınan toplu işlem geçmişte "silindi" izi bırakmaz.
     */
    private void recordBulkInventoryHistory(CertificateInventory inv, String action,
                                            Map<String, Object> before, HttpSession session) {
        Map<String, Object> after = AuditDiff.snapshot(inv, INVENTORY_FIELDS);
        boolean delete = "delete".equals(action);
        if (!delete && AuditDiff.diff(before, after) == null) return;
        monitorHistory.record(MonitorHistoryService.INVENTORY, inv.getId(), inv.getDomain(), inv.getTeamId(),
                delete ? MonitorHistoryService.DELETE : MonitorHistoryService.UPDATE, before, after,
                delete ? BULK_HISTORY_NOTE.get(action) + " (" + PERMANENT_DELETE_NOTE + ")" : BULK_HISTORY_NOTE.get(action),
                session);
    }

    @PostMapping("/inventory/bulk")
    @Transactional
    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    public ResponseEntity<Map<String, Object>> bulkInventoryAction(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        String action = body.get("action") != null ? body.get("action").toString().trim().toLowerCase(java.util.Locale.ROOT) : "";
        // Toplu SİLME tekil silmeyle aynı satır kapısını kullanır (takımı yöneten ya da paylaşımda SİLME düzeyi) — paylaşımda
        // SİLME düzeyi olan USER da toplu siler (2026-10-12). Diğer toplu eylemler takım yönetimidir: rol kapısı aynen.
        boolean grantDelete = "delete".equals(action) && !SessionScope.grantDeleteTeamIds(session).isEmpty();
        if (!grantDelete) requireAdminOrTeamAdmin(session);
        requirePerm(session, "inventory.crud", "edit");
        if (!Set.of("activate", "deactivate", "delete", "set-contacts", "set-tier", "set-team").contains(action)) {
            throw new IllegalArgumentException("action must be one of: activate, deactivate, delete, set-contacts, set-tier, set-team");
        }
        // Tüm Sertifikalar tablosu (2026-09-13) alan adıyla çalışır, envanter kimliğini bilmez:
        // `domains` listesi kimliğe çözülür (bilinmeyen alan atlanır). `ids` ile birlikte de verilebilir.
        requireBulkSize(body.get("ids"), body.get("domains"));   // 2026-10-08: tek istekte en çok BULK_MAX_ITEMS
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (body.get("ids") instanceof List<?> raw) {
            for (Object o : raw) { Long id = toLong(o); if (id != null) ids.add(id); }
        }
        // Alan adı HARF DUYARSIZ çözülür (2026-10-22, hata avı ADMIN-16): eski "Example.com" satırı küçük harfli aramada
        // bulunamıyor, işlenmiyor ve atlananlara bile sayılmıyordu. Bulunamayan alan adı atlanan sayılır.
        int unknownDomains = 0;
        if (body.get("domains") instanceof List<?> rawDomains) {
            for (Object o : rawDomains) {
                if (o == null || o.toString().isBlank()) continue;
                java.util.Optional<Long> found = inventoryRepo.findFirstByDomainIgnoreCaseOrderByIdAsc(o.toString().trim())
                        .map(CertificateInventory::getId);
                if (found.isPresent()) ids.add(found.get()); else unknownDomains++;
            }
        }
        if (ids.isEmpty() && unknownDomains == 0) throw new IllegalArgumentException("No ids provided");
        // set-tier: 1–4 ya da null (kademeyi kaldır). set-team: yalnız GLOBAL admin + transfer izni —
        // tek kayıtlık /transfer ucuyla aynı kapı ve aynı türev-izleme senkronu.
        Integer newTier = null;
        if ("set-tier".equals(action)) {
            Long tv = toLong(body.get("tier"));
            if (tv != null && (tv < 1 || tv > 4)) throw new IllegalArgumentException("tier must be 1..4 or null");
            newTier = tv == null ? null : tv.intValue();
        }
        Long newTeamId = null;
        if ("set-team".equals(action)) {
            requireAdmin(session);
            requirePerm(session, "inventory.transfer", "execute");
            newTeamId = toLong(body.get("team_id"));
            if (newTeamId == null) throw new IllegalArgumentException("team_id is required");
            requireExistingTeam(newTeamId);   // olmayan takıma yazılan kayıt sahipsiz kalırdı (2026-09-28)
        }

        int processed = 0, skipped = unknownDomains, alertsClosed = 0;
        List<String> deletedDomains = new ArrayList<>();
        String ts = now();
        for (Long id : ids) {
            CertificateInventory inv = inventoryRepo.findById(id).orElse(null);
            // Toplu silme tekil silmeyle aynı kapı (erişim paylaşımında SİLME düzeyi de, 2026-10-12); diğer toplu
            // eylemler takım yönetimidir (paylaşımla açılmaz).
            boolean allowed = "delete".equals(action)
                    ? inv != null && (canManageTeamResource(session, inv.getTeamId()) || SessionScope.canDeleteTeamResource(session, inv.getTeamId()))
                    : inv != null && canManageTeamResource(session, inv.getTeamId());
            if (!allowed) { skipped++; continue; }
            // Silme KALICI (2026-10-07): yumuşak silinmiş satır yalnız eski sürümden kalabilir — tek seferlik temizlik
            // onları da alır; o arada hiçbir eylem (silme dâhil) ona yazmaz.
            boolean deleted = inv.getDeletedAt() != null;
            // Ürün geçmişi (İzleme Değişiklikleri) için işlem ÖNCESİ durum — tekil uçlarla aynı alan listesi.
            Map<String, Object> histBefore = AuditDiff.snapshot(inv, INVENTORY_FIELDS);
            int processedBefore = processed;
            switch (action) {
                case "activate" -> {
                    if (deleted) { skipped++; }
                    else { inv.setActive(true);  inv.setUpdatedAt(ts); monitorHistory.stampUpdated(inv, session); inventoryRepo.save(inv); processed++; }
                }
                case "deactivate" -> {
                    if (deleted) { skipped++; }
                    else {
                        boolean wasActive = Boolean.TRUE.equals(inv.getActive());
                        inv.setActive(false); inv.setUpdatedAt(ts); monitorHistory.stampUpdated(inv, session); inventoryRepo.save(inv);
                        // Pasife alınan domain artık taranmaz → açık alarmlarını sessizce kapat
                        if (wasActive) alertsClosed += escalationService.closeAlertsOnDeactivate(inv.getDomain());
                        processed++;
                    }
                }
                case "set-contacts" -> {
                    if (deleted) { skipped++; }            // silinmiş kayda toplu yazma yapılmaz
                    else {
                        applyBulkContacts(inv, body);
                        inv.setUpdatedAt(ts);
                        monitorHistory.stampUpdated(inv, session);
                        inventoryRepo.save(inv);
                        processed++;
                    }
                }
                case "set-tier" -> {
                    if (deleted) { skipped++; }
                    else { inv.setTier(newTier); inv.setUpdatedAt(ts); monitorHistory.stampUpdated(inv, session); inventoryRepo.save(inv); processed++; }
                }
                case "set-team" -> {
                    if (deleted) { skipped++; }
                    else {
                        boolean changed = !java.util.Objects.equals(inv.getTeamId(), newTeamId);
                        inv.setTeamId(newTeamId); inv.setUpdatedAt(ts);
                        if (changed) applyTeamChangeRouting(inv);   // ADMIN-13: eski takımın grubu / UG == yeni SY düşer
                        monitorHistory.stampUpdated(inv, session);
                        inventoryRepo.save(inv);
                        if (changed) derivedMonitorTeamSync.syncTeam(inv.getDomain(), newTeamId);
                        processed++;
                    }
                }
                case "delete" -> {
                    // KALICI (2026-10-07) — tekil silmeyle aynı servis. Geçmiş satırı silmeden ÖNCE, aynı işlemde.
                    // Eski sürümden kalmış çöp satırı da (deleted) burada kalıcı silinir: görünmeyen kayıt ad tutmasın.
                    recordBulkInventoryHistory(inv, action, histBefore, session);
                    var removed = requireDeletion().deleteInventory(inv);
                    alertsClosed += removed.alertsClosed();
                    deletedDomains.add(removed.domain());
                    processed++;
                    continue;   // geçmiş yukarıda yazıldı
                }
            }
            // YALNIZ gerçekten işlenen kayıt için (atlanan / kapsam dışı → satır YOK).
            if (processed > processedBefore) recordBulkInventoryHistory(inv, action, histBefore, session);
        }
        // Her eylemin KENDI denetim adi olmali. Eskiden default -> DOMAIN_BULK_DELETE'ti; yeni bir
        // eylem eklenince (set-contacts) denetim kaydi "N domain SILINDI" diye yaziliyordu. Denetim
        // kaydinin yanlis olmasi, hic olmamasindan daha kotudur: kaydi inceleyen kisi olmamis bir
        // silme gorur. Bilinmeyen eylem artik sessizce silme gibi gorunmez.
        String auditAction = switch (action) {
            case "activate"     -> "DOMAIN_BULK_ACTIVATE";
            case "deactivate"   -> "DOMAIN_BULK_DEACTIVATE";
            case "delete"       -> "DOMAIN_BULK_DELETE";
            case "set-contacts" -> "DOMAIN_BULK_SET_CONTACTS";
            case "set-tier"     -> "DOMAIN_BULK_SET_TIER";
            case "set-team"     -> "DOMAIN_BULK_SET_TEAM";
            default             -> "DOMAIN_BULK_" + action.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
        };
        // Toplu silme KALICI (2026-10-07): geri dönüş yok — silinen alan adları denetimde forensics'in tek dayanağı.
        String auditDetail = "delete".equals(action)
                ? "{\"permanent\":true,\"processed\":" + processed + ",\"skipped\":" + skipped + ",\"alertsClosed\":" + alertsClosed
                        + ",\"domains\":" + toJsonArray(deletedDomains) + "}"
                : "{\"processed\":" + processed + ",\"skipped\":" + skipped + ",\"alertsClosed\":" + alertsClosed + "}";
        auditService.recordAction(auditAction, session, request, "CERTIFICATE", processed + " domain", auditDetail);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("processed", processed);
        data.put("skipped", skipped);
        data.put("alertsClosed", alertsClosed);
        if ("delete".equals(action)) {
            data.put("permanent", true);
            // Gerçekten silinen alan adları (2026-10-07): arayüz onları ANINDA listeden düşürür (iyimser kaldırma) —
            // atlanan (kapsam dışı / yok) kayıtlar burada yoktur.
            data.put("deleted_domains", deletedDomains);
        }
        return ok(Map.of("data", data, "message", "Bulk " + action + " complete"));
    }

    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @DeleteMapping("/certificates/{domain}")
    public ResponseEntity<Map<String, Object>> deleteCertificateCheck(
            @PathVariable String domain, HttpSession session, HttpServletRequest request) {
        if (isTeamAdmin(session)) {
            inventoryRepo.findByDomain(domain).ifPresentOrElse(
                    inv -> requireTeamScopedAdmin(session, inv.getTeamId()),
                    () -> { throw new SecurityException("Domain not found in your team's inventory"); });
        } else {
            requireAdmin(session);
        }
        requirePerm(session, "inventory.crud", "edit");
        // Silmeden ONCE oku: bu uc bugune kadar KOR siliyordu — hangi durumdaki kayit
        // gitti (gecerli miydi, ne zaman doluyordu) hicbir yerde kalmiyordu.
        String checkBefore = latestCheckRepo.findById(domain)
                .map(c -> AuditDiff.snapshotJson(AuditDiff.snapshot(c,
                        "status", "notAfter", "issuer", "daysRemaining")))
                .orElse(null);
        latestCheckRepo.deleteById(domain);
        auditService.recordAction("DOMAIN_DELETE_CHECK", session, request, "CERTIFICATE", domain,
                checkBefore != null ? checkBefore : AuditDetail.of("existed", false));
        return ok(Map.of("message", "Deleted"));
    }

    // Silme KALICI (2026-10-07, kullanıcı kararı): çöp kutusu uçları KALDIRILDI — POST /inventory/{id}/restore,
    // DELETE /inventory/{id}/permanent, POST /inventory/purge-deleted ve inventory.purge izni. Silme ucu artık kaydı ve
    // verisini doğrudan kalıcı siler (deleteInventory); eski sürümden kalan çöp kutusu bir kez temizlenir
    // (DeletedRecordsPurge). Eski denetim türleri (DOMAIN_SOFT_DELETE / DOMAIN_RESTORE / DOMAIN_PURGE / DOMAIN_BULK_PURGE)
    // geçmiş satırlar için katalogda kalır.

    /** Denetim ayrıntısı için minimal JSON dizisi — tırnak ve ters bölü kaçırılır. */
    private static String toJsonArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    /**
     * Ürün turunu sıfırla (2026-09-13): kullanıcı bir sonraki girişte karşılama kartını yeniden görür.
     * Kapı: takım kapsamlı admin (kendi takımı) ya da global admin. Denetim: USER_TOUR_RESET.
     */
    @PostMapping("/users/{id}/tour-reset")
    public ResponseEntity<Map<String, Object>> resetUserTour(@PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        requireAdminOrTeamAdmin(session);
        AppUser target = userRepo.findById(id).orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        tourStateService.apply(target, Map.of(), true);
        auditService.recordAction("USER_TOUR_RESET", session, request, "USER", String.valueOf(id),
                "{\"username\":\"" + String.valueOf(target.getUsername()).replace("\"", "") + "\"}");
        return ok(Map.of("message", "Tour reset"));
    }

    // F3 (2026-09-28): SY/UG aktarımı kartların takım adını ve görünürlüğünü değiştirir — eviction eksikti.
    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @PostMapping("/inventory/{id}/transfer")
    public ResponseEntity<Map<String, Object>> transferInventory(
            @PathVariable Long id, @RequestBody Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "inventory.transfer", "execute");
        Long newTeamId = toLong(body.get("team_id"));
        // Takım ZORUNLU (2026-09-28): gövdesiz/boş istek kaydı ve türev Port/DNS izlemelerini takımsız (sahipsiz)
        // bırakıyordu — sahipsiz alarm hiçbir bildirim üretmez. Arayüz boş seçimde istek atmıyor; sunucu da reddeder.
        if (newTeamId == null) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Aktarım için bir takım seçin.", "Choose a team to transfer to."));
        }
        requireExistingTeam(newTeamId);
        CertificateInventory inv = inventoryRepo.findById(id)
                .filter(i -> i.getDeletedAt() == null)   // silme KALICI (2026-10-07): eski çöp satırı aktarılamaz → 404
                .orElseThrow(() -> new NoSuchElementException("Inventory item not found: " + id));
        Long oldTeamId = inv.getTeamId();
        Map<String, Object> _histBefore = AuditDiff.snapshot(inv, INVENTORY_FIELDS);
        boolean teamChanged = !java.util.Objects.equals(oldTeamId, newTeamId);
        inv.setTeamId(newTeamId);
        if (teamChanged) applyTeamChangeRouting(inv);   // ADMIN-13: eski takımın grubu / UG == yeni SY düşer
        inv.setUpdatedAt(now());
        monitorHistory.stampUpdated(inv, session);   // ADMIN-4: "Son güncelleyen" künyesi
        inventoryRepo.save(inv);
        // Ürün geçmişi (2026-09-28): takım değişikliği düzenleme (PUT) ve toplu set-team yolunda UPDATE olarak yazılıyor,
        // bu uçta yazılmıyordu — aynı olay hangi düğmeden yapıldığına göre İzleme Değişiklikleri'nde var/yok oluyordu.
        monitorHistory.record(MonitorHistoryService.INVENTORY, inv.getId(), inv.getDomain(), inv.getTeamId(),
                MonitorHistoryService.UPDATE, _histBefore, AuditDiff.snapshot(inv, INVENTORY_FIELDS), null, session);
        // Türev izlemelerin takımı da tazelenir: aksi hâlde yeni takım kendi kaydını
        // düzenleyemez, ESKİ takım listede göremediği satırı yönetmeye devam eder ve kesinti
        // alarmları eski takıma gider (zamanlayıcı oturumsuz çalışır, sütunu okur).
        int synced = derivedMonitorTeamSync.syncTeam(inv.getDomain(), newTeamId);
        auditService.recordAction("DOMAIN_TRANSFER_SY", session, request,
                "CERTIFICATE", inv.getDomain(),
                "{\"from\":" + oldTeamId + ",\"to\":" + newTeamId + ",\"derivedMonitorsSynced\":" + synced + "}");
        return ok(Map.of("data", inv, "message", "Transferred"));
    }

    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @PostMapping("/inventory/{id}/transfer-ug")
    public ResponseEntity<Map<String, Object>> transferInventoryUg(
            @PathVariable Long id, @RequestBody Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "inventory.transfer", "execute");
        Long newUgTeamId = toLong(body.get("ug_team_id"));
        // Ek 3/5 (2026-09-28): olmayan takıma UG aktarımı 400 (SY aktarımıyla aynı kapı; null = UG takımını kaldır, izinli) —
        // uydurma kimlik kaydı hiçbir takımın görmediği bir UG'ye bağlıyordu.
        requireExistingTeam(newUgTeamId);
        CertificateInventory inv = inventoryRepo.findById(id)
                .filter(i -> i.getDeletedAt() == null)   // silme KALICI (2026-10-07): eski çöp satırı → 404
                .orElseThrow(() -> new NoSuchElementException("Inventory item not found: " + id));
        Long oldUgTeamId = inv.getUgTeamId();
        Map<String, Object> _histBefore = AuditDiff.snapshot(inv, INVENTORY_FIELDS);
        inv.setUgTeamId(newUgTeamId);
        inv.setUpdatedAt(now());
        monitorHistory.stampUpdated(inv, session);   // ADMIN-4: "Son güncelleyen" künyesi
        inventoryRepo.save(inv);
        // Ürün geçmişi (2026-09-28): UG takımı değişikliği İzleme Değişiklikleri'ne hiç düşmüyordu (tekil /transfer ile
        // aynı desen). Aynı değere aktarım fark üretmez → record satır yazmaz.
        monitorHistory.record(MonitorHistoryService.INVENTORY, inv.getId(), inv.getDomain(), inv.getTeamId(),
                MonitorHistoryService.UPDATE, _histBefore, AuditDiff.snapshot(inv, INVENTORY_FIELDS), null, session);
        auditService.recordAction("DOMAIN_TRANSFER_UG", session, request,
                "CERTIFICATE", inv.getDomain(),
                "{\"from\":" + oldUgTeamId + ",\"to\":" + newUgTeamId + "}");
        return ok(Map.of("data", inv, "message", "UG team transferred"));
    }

    // ── Yönetim Paneli özet şeridi (2026-09-20) ───────────────────────────────────

    /** Sayaçlar + sağlık uyarıları; kapsamlı kullanıcı görüş alanındaki takımlarla sınırlı. */
    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> adminOverview(HttpSession session) {
        requirePerm(session, "teams.list", "view");
        List<Long> scope = SessionScope.isGlobalViewer(session) ? null : SessionScope.viewTeamIds(session);
        return ok(Map.of("data", adminOverviewService.overview(scope)));
    }

    // ── Yönetim Paneli değişiklik geçmişi (2026-09-20) ──────────────────────────

    /**
     * "Kim, ne zaman, neyi değiştirdi" — eşik / eskalasyon kişisi / takım / kullanıcı. Kaynak denetim kaydı.
     * USER ve ALERT_THRESHOLD yalnız global yönetici (kişisel veri / global ayar); TEAM ve ESCALATION_CONTACT
     * görüş kapsamıyla (kapsamlı müdür kendi takımlarını görür).
     */
    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> adminHistory(
            @RequestParam String resource,
            @RequestParam(required = false) String resourceId,
            @RequestParam(required = false) List<String> types,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpSession session) {
        if (!com.sitemonitor.service.AdminHistoryService.RESOURCES.contains(resource)) {
            throw new IllegalArgumentException("Bilinmeyen kaynak: " + resource);
        }
        List<Long> scope;
        switch (resource) {
            case "ALERT_THRESHOLD" -> { requireAdmin(session); requirePerm(session, "thresholds.read", "view"); scope = null; }
            case "USER" -> { requireAdmin(session); SessionScope.requireNotScopedAdmin(session, "users.history"); requirePerm(session, "users.list", "view"); scope = null; }
            case "ESCALATION_CONTACT" -> { requirePerm(session, "contacts.list", "view"); scope = SessionScope.isGlobalViewer(session) ? null : SessionScope.viewTeamIds(session); }
            default -> { requirePerm(session, "teams.list", "view"); scope = SessionScope.isGlobalViewer(session) ? null : SessionScope.viewTeamIds(session); }
        }
        var h = adminHistoryService.history(resource, resourceId, types, scope, page, size);
        Map<Long, String> teamNames = new LinkedHashMap<>();
        teamRepo.findAll().forEach(tm -> teamNames.put(tm.getId(), tm.getName()));
        String prefix = switch (resource) {
            case "ALERT_THRESHOLD" -> "THRESHOLD_";
            case "ESCALATION_CONTACT" -> "CONTACT_";
            case "TEAM" -> "TEAM_";
            default -> "USER_";
        };
        List<Map<String, Object>> items = new ArrayList<>();
        for (var e : h.items()) {
            var r = e.row();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("at", r.getEventTime());
            m.put("actor", r.getActor());
            m.put("action", r.getEventType() != null && r.getEventType().startsWith(prefix)
                    ? r.getEventType().substring(prefix.length()) : r.getEventType());
            m.put("event_type", r.getEventType());
            m.put("resource_id", r.getResourceId());
            m.put("name", historyName(r.getDetail()));
            m.put("team_id", e.teamId());
            m.put("team_name", e.teamId() != null ? teamNames.get(e.teamId()) : null);
            m.put("changes", r.getChanges());
            m.put("ip", r.getIpAddress());
            m.put("outcome", r.getOutcome());
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", h.total());
        out.put("page", h.page());
        out.put("size", h.size());
        out.put("total_pages", h.totalPages());
        out.put("truncated", h.truncated());
        out.put("hidden", h.hidden());
        out.put("types", com.sitemonitor.service.AdminHistoryService.eventTypesFor(resource));
        // Eylemi yapanın IP'si kimlik izidir (2026-09-28c): yalnız global admin + AUDIT'e ve kişinin kendi satırında.
        // TEAM / ESCALATION_CONTACT kolları kapsamlı müdüre ve takım yöneticisine açık → alan düşer, satır işaretlenir.
        return ok(IdentityMask.forSession(out, session));
    }

    /**
     * Geçmiş satırının adı: detail çoğu olayda düz ad, bazılarında JSON ({@code AuditDetail.of("name", …)},
     * WEEKLY_REPORT_ACCESS gövdesi). JSON ise name/team/username/domain anahtarı çekilir; yoksa null (takım adı düşer).
     */
    static String historyName(String detail) {
        if (detail == null) return null;
        String d = detail.trim();
        if (!d.startsWith("{")) return d;
        for (String key : new String[]{"name", "team", "username", "domain"}) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(d);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    // ── Çapraz yönetim değişiklik akışı (2026-11-13) ───────────────────────────

    /** Gün süzgecinin kabul ettiği değerler (0 = tümü). */
    static final List<Integer> FEED_DAYS = List.of(1, 7, 30, 90, 365, 0);
    /** Alan → arayüz işlem etiketinden düşülen olay türü öneki ({@code hist.act.<kalan>}). */
    private static final Map<String, String> FEED_PREFIX = Map.of(
            "teams", "TEAM_", "users", "USER_", "contacts", "CONTACT_", "thresholds", "THRESHOLD_",
            "groups", "NOTIFICATION_GROUP_", "forwards", "ALERT_FORWARD_", "sharing", "TEAM_ACCESS_GRANT_", "oncall", "ONCALL_");

    /**
     * Yönetim alanlarının değişikliklerini tek akışta döner — "kim, neyi, ne zaman değiştirdi". Alan başına izin ve
     * kapsam, sekme geçmişleriyle AYNI: takım/kişi/grup/iletim/nöbet görüş kapsamıyla, paylaşım yönetim kapsamıyla
     * (paylaşım ekranının kuralı), kullanıcılar ve eşikler yalnız global yöneticiye. Hiç izinli alan yoksa 403.
     *
     * @param areas istenen alanlar (CSV; boş = izinli tümü; izinli olmayan / bilinmeyen yok sayılır)
     * @param actor yalnız bu kişinin değişiklikleri (kullanıcı adı, harf duyarsız)
     * @param days  son N gün (1, 7, 30, 90, 365; 0 = tümü; başka değer → 30)
     */
    @GetMapping("/history/feed")
    public ResponseEntity<Map<String, Object>> adminHistoryFeed(
            @RequestParam(required = false) List<String> areas,
            @RequestParam(required = false) String actor,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            HttpSession session) {
        if (actor != null && actor.length() > 200) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("actor", com.sitemonitor.util.Msg.t(
                    "Kişi süzgeci en çok 200 karakter olabilir.", "The person filter can be at most 200 characters."));
        }
        boolean gv = SessionScope.isGlobalViewer(session);
        List<Long> view = gv ? null : nullToEmpty(SessionScope.viewTeamIds(session));
        List<Long> manage = gv ? null : nullToEmpty(SessionScope.manageTeamIds(session));
        boolean global = isAdmin(session);
        List<com.sitemonitor.service.AdminActivityFeedService.Access> permitted = new ArrayList<>();
        if (permissionService.allows(session, "teams.list", "view")) permitted.add(feedAccess("teams", view));
        if (global && permissionService.allows(session, "users.list", "view")) permitted.add(feedAccess("users", null));
        if (permissionService.allows(session, "contacts.list", "view")) permitted.add(feedAccess("contacts", view));
        if (global && permissionService.allows(session, "thresholds.read", "view")) permitted.add(feedAccess("thresholds", null));
        if (permissionService.allows(session, "notification.groups", "view")) permitted.add(feedAccess("groups", view));
        if (permissionService.allows(session, "alerts.forwards", "view")) permitted.add(feedAccess("forwards", view));
        if (permissionService.allows(session, "teams.sharing", "view")) permitted.add(feedAccess("sharing", manage));
        if (permissionService.allows(session, "oncall.read", "view")) permitted.add(feedAccess("oncall", view));
        if (permitted.isEmpty()) throw new SecurityException("Değişiklik akışını görme yetkiniz yok");

        Set<String> wanted = new LinkedHashSet<>();
        if (areas != null) for (String a : areas) if (a != null) for (String part : a.split(",")) if (!part.isBlank()) wanted.add(part.trim());
        List<com.sitemonitor.service.AdminActivityFeedService.Access> chosen = wanted.isEmpty() ? permitted
                : permitted.stream().filter(a -> wanted.contains(a.area())).toList();
        int d = FEED_DAYS.contains(days) ? days : 30;
        String since = d == 0 ? "" : java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now().minus(java.time.Duration.ofDays(d)));

        var svc = activityFeedService;
        var feed = svc == null || chosen.isEmpty()
                ? new com.sitemonitor.service.AdminActivityFeedService.Feed(List.of(), 0, Math.max(0, page), Math.max(1, Math.min(size, 200)), false, 0)
                : svc.feed(chosen, actor, since, page, size);

        Map<Long, String> teamNames = new LinkedHashMap<>();
        teamRepo.findAll().forEach(tm -> teamNames.put(tm.getId(), tm.getName()));
        List<Map<String, Object>> items = new ArrayList<>();
        for (var e : feed.items()) {
            var r = e.row();
            String prefix = FEED_PREFIX.getOrDefault(e.area(), "");
            String type = r.getEventType();
            String name = historyName(r.getDetail());
            if (name == null && e.teamId() != null && "TEAM".equals(r.getResourceType())) name = teamNames.get(e.teamId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("at", r.getEventTime());
            m.put("actor", r.getActor());
            m.put("area", e.area());
            m.put("action", type != null && type.startsWith(prefix) ? type.substring(prefix.length()) : type);
            m.put("event_type", type);
            m.put("resource_type", r.getResourceType());
            m.put("resource_id", r.getResourceId());
            m.put("name", name);
            m.put("team_id", e.teamId());
            m.put("team_name", e.teamId() != null ? teamNames.get(e.teamId()) : null);
            m.put("changes", r.getChanges());
            // Fark taşımayan olaylarda (iletim / paylaşım / nöbet) JSON ayrıntı anlık görüntü olarak gösterilir;
            // kullanıcı kimlikleri UserRefResponseAdvice ile görüntüleyiciye göre opaklaşır (detail alanı kapsamda).
            String det = r.getDetail();
            m.put("detail", det != null && det.trim().startsWith("{") ? det : null);
            m.put("ip", r.getIpAddress());
            m.put("outcome", r.getOutcome());
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", feed.total());
        out.put("page", feed.page());
        out.put("size", feed.size());
        out.put("total_pages", feed.totalPages());
        out.put("truncated", feed.truncated());
        out.put("hidden", feed.hidden());
        out.put("days", d);
        out.put("areas", permitted.stream().map(com.sitemonitor.service.AdminActivityFeedService.Access::area).toList());
        out.put("selected_areas", chosen.stream().map(com.sitemonitor.service.AdminActivityFeedService.Access::area).toList());
        return ok(IdentityMask.forSession(out, session));
    }

    private static com.sitemonitor.service.AdminActivityFeedService.Access feedAccess(String area, List<Long> teams) {
        return new com.sitemonitor.service.AdminActivityFeedService.Access(area, teams);
    }

    private static List<Long> nullToEmpty(List<Long> l) { return l == null ? List.of() : l; }

    // ── Alert Thresholds (ADMIN only) ─────────────────────────────────────────

    @GetMapping("/thresholds")
    public ResponseEntity<Map<String, Object>> getThresholds(HttpSession session) {
        requirePerm(session, "thresholds.read", "view");
        return ok(Map.of("data", thresholdRepo.findAll()));
    }

    @PostMapping("/thresholds")
    public ResponseEntity<Map<String, Object>> createThreshold(
            @RequestBody AlertThreshold t, HttpSession session) {
        requireAdmin(session);
        requirePerm(session, "thresholds.edit", "edit");
        t.setId(null);
        validateThreshold(t.getTier(), t.getWarningDays(), t.getHighDays(), t.getCriticalDays());
        validateReAlertHours(t.getReAlertIntervalHours(), null);
        // Tier başına TEK aktif satır; varsayılan (tier'sız) da tek: ikinci satır çözümde sessizce yok sayılırdı.
        List<AlertThreshold> same = t.getTier() == null
                ? thresholdRepo.findByActiveTrueAndTierIsNullOrderByIdAsc()
                : thresholdRepo.findByTierOrderByIdAsc(t.getTier());
        if (!same.isEmpty()) {
            throw new IllegalStateException(t.getTier() == null
                    ? com.sitemonitor.util.Msg.t("Varsayılan eşik zaten var; onu düzenleyin.", "A default threshold already exists; edit it instead.")
                    : com.sitemonitor.util.Msg.t("Bu tier için eşik zaten var; onu düzenleyin.", "A threshold for this tier already exists; edit it instead."));
        }
        // Ad: entity varsayılanı "default" — tier satırı o adla kalmasın (listede ayırt edilemez).
        if (t.getName() == null || t.getName().isBlank() || (t.getTier() != null && "default".equals(t.getName()))) {
            t.setName(t.getTier() == null ? "default" : "tier-" + t.getTier());
        }
        if (t.getActive() == null) t.setActive(true);
        AlertThreshold saved = thresholdRepo.save(t);
        thresholdPreviewService.afterThresholdChange();
        auditService.recordAction("THRESHOLD_CREATE", session, "ALERT_THRESHOLD", String.valueOf(saved.getId()), saved.getName(),
                com.sitemonitor.service.AuditDetail.of("tier", saved.getTier(), "warning_days", saved.getWarningDays(),
                        "high_days", saved.getHighDays(), "critical_days", saved.getCriticalDays()));
        return ok(Map.of("data", saved));
    }

    /**
     * Eşik satırı sil — YALNIZ tier satırları (2026-09-20). Varsayılan satır silinemez: tüm çözüm ona düşer.
     */
    @DeleteMapping("/thresholds/{id}")
    public ResponseEntity<Map<String, Object>> deleteThreshold(@PathVariable Long id, HttpSession session) {
        requireAdmin(session);
        requirePerm(session, "thresholds.edit", "edit");
        AlertThreshold existing = thresholdRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Threshold not found: " + id));
        if (existing.getTier() == null) {
            throw new IllegalStateException(com.sitemonitor.util.Msg.t(
                    "Varsayılan eşik silinemez.", "The default threshold cannot be deleted."));
        }
        thresholdRepo.delete(existing);
        thresholdPreviewService.afterThresholdChange();
        auditService.recordAction("THRESHOLD_DELETE", session, "ALERT_THRESHOLD", String.valueOf(id), existing.getName(),
                com.sitemonitor.service.AuditDetail.of("tier", existing.getTier()));
        return ok(Map.of("data", Map.of("deleted", true)));
    }

    /**
     * Eşik etki önizlemesi (2026-09-20): "bu değerlerle bugün kaç alan hangi seviyede olur?" — kalıcı yazma yok.
     * Kapsam satırın kapsamıyla aynı (tier satırı: o tier; varsayılan: tier'sız + kendi satırı olmayan tier'lar).
     */
    @GetMapping("/thresholds/preview")
    public ResponseEntity<Map<String, Object>> previewThreshold(
            @RequestParam(required = false) Integer tier,
            @RequestParam int warning, @RequestParam int high, @RequestParam int critical,
            HttpSession session) {
        requirePerm(session, "thresholds.read", "view");
        validateThreshold(tier, warning, high, critical);
        return ok(Map.of("data", thresholdPreviewService.preview(tier, warning, high, critical)));
    }

    /** Gün sırası kritik ≤ yüksek ≤ uyarı ve hepsi ≥ 0; tier 1..4 ya da boş. Ters sıra bir seviyeyi ulaşılmaz kılar. */
    private static void validateThreshold(Integer tier, Integer warning, Integer high, Integer critical) {
        if (tier != null && (tier < 1 || tier > 4)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t("Tier 1–4 arasında olmalı", "Tier must be between 1 and 4"));
        }
        if (warning == null || high == null || critical == null) return;   // PUT kısmi gövde: null = mevcut değer kalır
        if (warning < 0 || high < 0 || critical < 0) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t("Gün değerleri negatif olamaz", "Day values cannot be negative"));
        }
        if (!(critical <= high && high <= warning)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Sıra bozuk: kritik ≤ yüksek ≤ uyarı olmalı", "Out of order: critical ≤ high ≤ warning is required"));
        }
    }

    /**
     * Toplu uçların (envanter / alarm) tek istekteki üst sınırı (2026-10-08). Sınırsız liste, kayıt başına sorgu ve
     * (alarmda) bildirim çalıştırıyordu. Arayüz seçimi SAYFA başınadır (en çok birkaç yüz), yani cömert sınır normal
     * bir işlemi asla engellemez.
     */
    static final int BULK_MAX_ITEMS = 2000;

    private static void requireBulkSize(Object ids, Object domains) {
        int n = (ids instanceof List<?> a ? a.size() : 0) + (domains instanceof List<?> b ? b.size() : 0);
        if (n > BULK_MAX_ITEMS) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("ids", com.sitemonitor.util.Msg.t(
                    "Tek seferde en çok " + BULK_MAX_ITEMS + " kayıt işlenebilir (gönderilen: " + n + "). Seçimi küçültüp işlemi parçalar hâlinde tekrarlayın.",
                    "At most " + BULK_MAX_ITEMS + " records can be processed at once (sent: " + n + "). Select fewer records and repeat the action in parts."));
        }
    }

    /**
     * Tekrar-bildirim aralığı (2026-10-08, "doğrulanmadan alınan veri"): 0/negatif saat YENİ değer olarak kabul edilmez —
     * alarm her taramada yeniden bildirilirdi. Saklı değerle AYNI gelen eski değer muaf (eski satır düzenlenebilir kalır).
     */
    private static void validateReAlertHours(Integer requested, Integer stored) {
        if (requested != null && requested < 1 && !requested.equals(stored)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("re_alert_interval_hours",
                    com.sitemonitor.util.Msg.t(
                            "Tekrar bildirim aralığı en az 1 saat olmalı (girilen: " + requested + "). Önerilen değer 24 saattir.",
                            "The re-alert interval must be at least 1 hour (entered: " + requested + "). The suggested value is 24 hours."));
        }
    }

    @PutMapping("/thresholds/{id}")
    public ResponseEntity<Map<String, Object>> updateThreshold(
            @PathVariable Long id, @RequestBody AlertThreshold t, HttpSession session) {
        requireAdmin(session);
        requirePerm(session, "thresholds.edit", "edit");
        AlertThreshold existing = thresholdRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Threshold not found: " + id));
        java.util.Map<String, Object> _before = AuditDiff.snapshot(existing,
                "name", "warningDays", "highDays", "criticalDays", "reAlertIntervalHours", "active");
        // Birleşik değerlerle sıra denetimi: kısmi gövde mevcut değerlerle tamamlanır (tier değiştirilemez).
        validateThreshold(existing.getTier(),
                t.getWarningDays() != null ? t.getWarningDays() : existing.getWarningDays(),
                t.getHighDays() != null ? t.getHighDays() : existing.getHighDays(),
                t.getCriticalDays() != null ? t.getCriticalDays() : existing.getCriticalDays());
        validateReAlertHours(t.getReAlertIntervalHours(), existing.getReAlertIntervalHours());
        existing.setName(t.getName() != null ? t.getName() : existing.getName());
        existing.setWarningDays(t.getWarningDays() != null ? t.getWarningDays() : existing.getWarningDays());
        existing.setHighDays(t.getHighDays() != null ? t.getHighDays() : existing.getHighDays());
        existing.setCriticalDays(t.getCriticalDays() != null ? t.getCriticalDays() : existing.getCriticalDays());
        existing.setReAlertIntervalHours(t.getReAlertIntervalHours() != null
                ? t.getReAlertIntervalHours() : existing.getReAlertIntervalHours());
        existing.setActive(t.getActive() != null ? t.getActive() : existing.getActive());
        AlertThreshold saved = thresholdRepo.save(existing);
        thresholdPreviewService.afterThresholdChange();   // kart seviyeleri/istatistik eşikten türer (2026-09-20)
        auditService.recordAction("THRESHOLD_UPDATE", session, "ALERT_THRESHOLD", String.valueOf(id), saved.getName(),
                AuditDiff.diff(_before, AuditDiff.snapshot(saved,
                        "name", "warningDays", "highDays", "criticalDays", "reAlertIntervalHours", "active")));
        return ok(Map.of("data", saved));
    }

    // ── Escalation Contacts ───────────────────────────────────────────────────

    @GetMapping("/contacts")
    public ResponseEntity<Map<String, Object>> listContacts(HttpSession session) {
        requirePerm(session, "contacts.list", "view");
        List<EscalationContact> contacts;
        if (isAdminOrAudit(session)) {
            contacts = contactRepo.findByActiveTrueOrderByRoleAsc();
        } else {
            List<Long> scope = viewScope(session);
            contacts = (scope == null || scope.isEmpty())
                    ? List.of()
                    : contactRepo.findByTeamIdInAndActiveTrueOrderByRoleAsc(scope);
        }
        return ok(Map.of("data", withUserActive(contacts)));
    }

    @GetMapping("/contacts/all")
    public ResponseEntity<Map<String, Object>> listAllContacts(HttpSession session) {
        requirePerm(session, "contacts.list", "view");
        List<EscalationContact> contacts;
        if (isAdminOrAudit(session)) {
            contacts = contactRepo.findAll();
        } else {
            List<Long> scope = viewScope(session);
            contacts = (scope == null || scope.isEmpty())
                    ? List.of()
                    : contactRepo.findByTeamIdInOrderByRoleAsc(scope);
        }
        return ok(Map.of("data", withUserActive(contacts)));
    }

    /**
     * Kişi satırlarına bağlı kullanıcının etkinliğini yazar ({@code user_active}, saklanmaz) — tek dar sorgu. Okunamazsa
     * alan boş kalır (istemci kendi kullanıcı listesine döner: bugünkü davranış). Silinmiş kullanıcı (okuma başarılı ama
     * satır yok, H paketi B1 2026-11-26) → {@code user_active = false} + {@code user_deleted = true}: alıcı süzgeci
     * ({@code InactiveRecipientGuard}) silinmiş kullanıcıya bağlı kişiyi düşürür, kapsam panosu da onu "göndermiyor" sayar.
     * Satır ayrıca {@code deactivated_reason} taşır (kolon; silme anında 'USER_DELETED').
     */
    private List<EscalationContact> withUserActive(List<EscalationContact> contacts) {
        Set<Long> ids = new HashSet<>();
        for (EscalationContact c : contacts) if (c.getUserId() != null) ids.add(c.getUserId());
        if (ids.isEmpty()) return contacts;
        try {
            Map<Long, Boolean> active = new HashMap<>();
            for (Object[] r : userRepo.findActiveFlagsByIds(ids)) {
                if (r != null && r.length > 1 && r[0] instanceof Number n) active.put(n.longValue(), !Boolean.FALSE.equals(r[1]));
            }
            for (EscalationContact c : contacts) {
                if (c.getUserId() == null) continue;
                Boolean a = active.get(c.getUserId());
                if (a == null) {   // okuma başarılı, kullanıcı satırı yok → silinmiş
                    c.setUserActive(false);
                    c.setUserDeleted(true);
                } else {
                    c.setUserActive(a);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Kişi listesi: kullanıcı etkinliği okunamadı: {}", e.toString());
        }
        return contacts;
    }

    /**
     * "Kim bilgilendirilir?" simülatörü (2026-09-20): takım + seviye (+ izleme grubu) → e-posta zinciri, eskalasyon
     * kişileri, kişi webhook'ları ve push alıcıları — gerçek gönderimle aynı kararlar, yazma yok.
     * Kapsam: kapsamlı kullanıcı yalnız görüş alanındaki takımı sorabilir.
     */
    @GetMapping("/recipients/simulate")
    public ResponseEntity<Map<String, Object>> simulateRecipients(
            @RequestParam Long teamId,
            @RequestParam(defaultValue = "HIGH") String level,
            @RequestParam(defaultValue = "CERT") String kind,
            @RequestParam(required = false) Long groupId,
            @RequestParam(required = false) Long ugTeamId,
            HttpSession session) {
        requirePerm(session, "contacts.list", "view");
        if (!SessionScope.isGlobalViewer(session)) {
            List<Long> scope = SessionScope.viewTeamIds(session);
            if (scope == null || !scope.contains(teamId)) throw new NoSuchElementException("Team not found: " + teamId);
            // UG takımı da görüş kapsamında olmalı: yoksa kapsamlı kullanıcı başka takımın kişilerini görürdü.
            if (ugTeamId != null && !scope.contains(ugTeamId)) throw new NoSuchElementException("Team not found: " + ugTeamId);
        }
        boolean standalone = "MONITOR".equalsIgnoreCase(kind);
        // "Her sahip takım kendi kişisi" (2026-09-28): UG verilirse UG adresi + UG'nin KENDİ kişileri de gösterilir.
        Map<String, Object> out = new LinkedHashMap<>(ugTeamId == null
                ? escalationService.simulateRecipients(teamId, level, standalone, groupId)
                : escalationService.simulateRecipients(teamId, level, standalone, groupId, ugTeamId));
        out.put("team_name", teamRepo.findById(teamId).map(Team::getName).orElse(null));
        // Nöbetçi kim (2026-11-13 hata taraması): /oncall/current ile AYNI kapı — oncall.read izni yoksa satırlar kalır (e-posta
        // sayısı gönderimle aynı) ama ad / e-posta düşer (`hidden`). Gönderim etkilenmez.
        if (out.get("oncall") instanceof List<?> oc && !permissionService.allows(session, "oncall.read", "view")) {
            out.put("oncall", hideOnCallPeople(oc));
        }
        // Push ayağı (2026-09-28) — kişi kararları opt-out/org rolü taşır, görünürlük PushDecisionAccess'te: global
        // yönetici her takım, takımı YÖNETEN tüm üyeler, üye yalnız kendi satırı, diğerleri yalnız kanal durumu.
        out.putAll(PushDecisionAccess.pushLeg(session, teamId, String.valueOf(out.get("level")), standalone,
                userPushRecipientResolver, userPushService));
        return ok(Map.of("data", out));
    }

    /** Simülatörün nöbetçi satırları — ad ve e-posta olmadan (takım, yinelenen / pasif işaretleri kalır). */
    static List<Map<String, Object>> hideOnCallPeople(List<?> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("team_id", m.get("team_id"));
            h.put("hidden", true);
            h.put("duplicate", m.get("duplicate"));
            if (Boolean.TRUE.equals(m.get("inactive_only"))) h.put("inactive_only", true);
            out.add(h);
        }
        return out;
    }

    /**
     * Webhook türü (İ3 §3, 2026-12-03): {@code TEAMS | TEAMS_WORKFLOW | SLACK} (büyük/küçük harf serbest) ya da boş. Saklı değer
     * aynen geri gelirse (eski / el yazısı tür) dokunulmaz — değişmeyen alan yeniden doğrulanmaz; başka değer 400.
     */
    static String normalizeWebhookType(Object raw, String stored) {
        if (raw == null) return null;
        String v = String.valueOf(raw).trim();
        if (v.isEmpty()) return null;
        if (stored != null && v.equals(stored)) return stored;
        for (String t : com.sitemonitor.service.WebhookService.TYPES) if (t.equalsIgnoreCase(v)) return t;
        throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("webhook_type", com.sitemonitor.util.Msg.t(
                "Webhook türü geçersiz. Teams, Teams Workflows ya da Slack seçin.",
                "The webhook type is invalid. Choose Teams, Teams Workflows or Slack."));
    }

    /**
     * Eskalasyon kişisinin webhook'una TEST mesajı (2026-09-20): yanlış URL ilk kritik alarmda değil kurulumda
     * yakalansın. Sonuç notification_log'a yazılır (trigger WEBHOOK_TEST) → "son teslimat" sütunu güncellenir.
     */
    @PostMapping("/contacts/{id}/webhook-test")
    public ResponseEntity<Map<String, Object>> testContactWebhook(@PathVariable Long id, HttpSession session) {
        requirePerm(session, "contacts.crud", "edit");
        EscalationContact c = contactRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Contact not found: " + id));
        // F8 (2026-09-28): kardeşleri (kişi güncelle/sil) gibi YÖNETİM kapsamı — görüş kapsamı yetmez. Test gerçek bir
        // webhook'a mesaj atar ve teslimat günlüğüne yazar; kişiyi yalnız GÖREN (USER/AUDIT) bunu tetiklememeli.
        requireTeamScopedAdmin(session, c.getTeamId());
        if (c.getWebhookUrl() == null || c.getWebhookUrl().isBlank()) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t("Bu kişide webhook adresi yok.", "This contact has no webhook URL."));
        }
        String title = com.sitemonitor.util.Msg.t("SiteMonitor webhook testi", "SiteMonitor webhook test");
        String message = com.sitemonitor.util.Msg.t(
                "Bu bir test mesajıdır — eskalasyon kişisi \"" + c.getName() + "\" için webhook doğrulandı. Alarm değildir.",
                "This is a test message — the webhook for escalation contact \"" + c.getName() + "\" is working. Not an alert.");
        String status;
        String error = null;
        try {
            status = com.sitemonitor.service.WebhookService.statusOf(
                    webhookService.send(c.getWebhookType(), c.getWebhookUrl(), title, message, "INFO"));
        } catch (Exception e) {
            error = e.getMessage();
            status = "FAILED: " + error;
        }
        try {
            NotificationLog entry = new NotificationLog();
            entry.setAlertEventId(0L);   // sentinel: alarm kaynaklı DEĞİL (kolon NOT NULL — rapor/anomali mailleriyle aynı desen)
            entry.setSentAt(now());
            entry.setRecipientName(c.getName());
            entry.setRecipientEmail(c.getEmail());
            entry.setRecipientRole(c.getRole());
            entry.setSubject(title);
            entry.setMessage(message);
            entry.setEmailStatus("SKIPPED");
            entry.setWebhookStatus(status);
            entry.setTrigger("WEBHOOK_TEST");
            notificationLogRepo.save(entry);
        } catch (RuntimeException e) {
            log.warn("Webhook test logu kaydedilemedi: {}", e.getMessage());
        }
        auditService.recordAction("CONTACT_WEBHOOK_TEST", session, "ESCALATION_CONTACT", String.valueOf(id), c.getName(),
                AuditDetail.of("webhook_type", c.getWebhookType(), "status", status));
        Map<String, Object> data = new LinkedHashMap<>();
        // İ3 §3 (2026-12-03): 202 = uç isteği kuyruğa aldı ama kanala teslim doğrulanamadı (Teams Workflows) — "ACCEPTED".
        boolean accepted = status != null && status.startsWith(com.sitemonitor.service.WebhookService.STATUS_ACCEPTED_PREFIX);
        data.put("status", "SENT".equals(status) ? "SENT" : accepted ? "ACCEPTED" : "FAILED");
        data.put("accepted", accepted);
        data.put("error", error);
        data.put("target", com.sitemonitor.service.WebhookService.maskUrl(c.getWebhookUrl()));
        return ok(Map.of("data", data));
    }

    /** Kişi e-postası (küçük harf) → son webhook teslimatı {at, status, trigger} (2026-09-20). */
    @GetMapping("/contacts/webhook-status")
    public ResponseEntity<Map<String, Object>> contactWebhookStatus(HttpSession session) {
        requirePerm(session, "contacts.list", "view");
        // F2 (bug regresyon 2026-09-28): kapsamlı görüntüleyici yalnız GÖRDÜĞÜ kişilerin adreslerini alır — /contacts/all
        // ile aynı kapsam. Eskiden süzgeç yoktu: her USER/TEAM_ADMIN/müdür tüm takımların webhook alıcı e-postalarını,
        // son durumunu ve FAILED ayrıntısını görüyordu. (null = global görüntüleyici, süzgeç yok.)
        java.util.Set<String> visible = null;
        if (!isAdminOrAudit(session)) {
            List<Long> scope = viewScope(session);
            visible = new java.util.HashSet<>();
            if (scope != null && !scope.isEmpty()) {
                for (EscalationContact c : contactRepo.findByTeamIdInOrderByRoleAsc(scope)) {
                    if (c.getEmail() != null) visible.add(c.getEmail().trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (NotificationLog n : notificationLogRepo.findLatestWebhookPerRecipient()) {
            if (n.getRecipientEmail() == null) continue;
            if (visible != null && !visible.contains(n.getRecipientEmail().trim().toLowerCase(java.util.Locale.ROOT))) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", n.getSentAt());
            String ws = n.getWebhookStatus() == null ? "" : n.getWebhookStatus();
            // İ3 §3: 202 kabulü ham metinle değil "ACCEPTED" sınıfıyla (ekran "teslim doğrulanamadı" der)
            m.put("status", ws.startsWith("FAILED") ? "FAILED"
                    : ws.startsWith(com.sitemonitor.service.WebhookService.STATUS_ACCEPTED_PREFIX) ? "ACCEPTED" : ws);
            m.put("detail", ws.startsWith("FAILED: ") ? ws.substring(8) : null);
            m.put("trigger", n.getTrigger());
            out.put(n.getRecipientEmail().trim().toLowerCase(java.util.Locale.ROOT), m);
        }
        return ok(Map.of("data", out));
    }

    @PostMapping("/contacts")
    public ResponseEntity<Map<String, Object>> addContact(
            @RequestBody Map<String, Object> body, HttpSession session) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "contacts.crud", "edit");
        EscalationContact contact = new EscalationContact();
        applyContactFields(contact, body, session);
        contact.setId(null);
        contact.setCreatedAt(now());
        if (contact.getActive() == null) contact.setActive(true);
        if (contact.getMinAlertLevel() == null) contact.setMinAlertLevel("WARNING");
        if (!isAdmin(session)) {
            // F1 (bug regresyon 2026-09-28): global OLMAYAN her yazar — gövdede takım yoksa (TEAM_ADMIN'de hep)
            // birincil takım; hedef YÖNETİM kapsamında olmalı (403). Eskiden dal isTeamAdmin() ile kapılıydı: AD
            // müdürü (rol ADMIN, viewTeamIds dolu) oradan geçmiyor, team_id'si yok sayılıyor ve kişi (e-posta +
            // webhook) alfabetik İLK takıma yazılıyordu — o takımın eskalasyonunu alıyor, müdür göremiyor/silemiyordu.
            if (contact.getTeamId() == null) contact.setTeamId(SessionScope.primaryTeamId(session));
            requireTeamScopedAdmin(session, contact.getTeamId());
        }
        // Takım ZORUNLU (ürün kararı 2026-09-28): eskalasyon kişisi yalnız KENDİ takımının alarmlarını alır; takımsız
        // kişi hiçbir bildirim almaz. Eskiden global yönetici takımsız isteği alfabetik İLK takıma yazıyordu — kişi o
        // takımın alarmlarını alıyordu (yanlış takımın müdürü). Artık 400; takım bilinçli seçilir.
        if (contact.getTeamId() == null) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Eskalasyon kişisi için takım seçin — takımsız kişi hiçbir bildirim almaz.",
                    "Choose a team for the escalation contact — a contact with no team receives no notifications."));
        }
        EscalationContact saved = contactRepo.save(contact);
        auditService.recordAction("CONTACT_CREATE", session, "ESCALATION_CONTACT", String.valueOf(saved.getId()), saved.getName(), null);
        return ok(Map.of("data", saved));
    }

    /**
     * Tek işlemde okunur ve yazılır (kapı incelemesi 2026-11-15): okunan varlık YÖNETİLİR, kayıt yalnız değişen kolonları yazar
     * ({@code @DynamicUpdate}) — işlem dışı okunan ayrık varlığın {@code save} (merge) ile yazılması, bu arada toplu işlemle
     * değişen {@code active} / {@code min_alert_level} / {@code team_id} değerini eski haline döndürüyordu.
     */
    @Transactional
    @PutMapping("/contacts/{id}")
    public ResponseEntity<Map<String, Object>> updateContact(
            @PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        EscalationContact existing = contactRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Contact not found: " + id));
        requireTeamScopedAdmin(session, existing.getTeamId());
        requirePerm(session, "contacts.crud", "edit");
        String[] cf = {"name", "email", "role", "minAlertLevel", "webhookType", "active", "teamId", "userId", "delayMinutes",
                "deactivatedReason"};
        java.util.Map<String, Object> _before = AuditDiff.snapshot(existing, cf);
        applyContactFields(existing, body, session);
        EscalationContact saved = contactRepo.save(existing);
        auditService.recordAction("CONTACT_UPDATE", session, "ESCALATION_CONTACT", String.valueOf(id), saved.getName(),
                AuditDiff.diff(_before, AuditDiff.snapshot(saved, cf)));
        return ok(Map.of("data", saved));
    }

    private void applyContactFields(EscalationContact c, Map<String, Object> body, HttpSession session) {
        // Opak kimlik (2026-10-08): global olmayan yazar yalnız opak kimlik gönderebilir; dolu ama çözülemeyen bağ
        // sessizce "elle girilen kişi"ye dönmesin — aynı alan hatası (global admin'in davranışı değişmez).
        Object rawUser = body.get("user_id");
        boolean hasUserRef = rawUser != null && !String.valueOf(rawUser).isBlank();
        Long userId = hasUserRef ? UserPublicIds.resolve(userPublicIds, rawUser, session) : null;
        if (hasUserRef && userId == null && !isAdmin(session)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("user_id", com.sitemonitor.util.Msg.t(
                    "Seçilen kullanıcı bulunamadı ya da yönetim kapsamınızda değil. Listeden kendi takımlarınızdaki bir kullanıcıyı seçin; liste eskiyse sayfayı yenileyin.",
                    "The selected user wasn’t found or isn’t in your scope. Pick a user from your own teams in the list; reload the page if the list is out of date."));
        }
        if (userId != null) {
            // Kapsam (2026-10-08, güvenlik denetimi): kişi kullanıcının ad + e-postasını KOPYALAR; global olmayan yazar
            // (kapsamlı müdür / takım yöneticisi) herhangi bir kimlik vererek kapsamı dışındaki bir kullanıcının adını ve
            // adresini kendi takımının eskalasyonuna bağlayabiliyordu. Kural, seçicinin kaynağı GET /admin/users ile
            // AYNI (viewScope + inScope) — normal bir seçim asla reddedilmez. Kayıtlı bağ DEĞİŞMİYORSA eski davranış
            // aynen (silinmiş/kapsam dışına taşınmış kullanıcıya bağlı eski kişi düzenlenebilir kalır).
            // Global yönetici davranışı DEĞİŞMEZ (bilinmeyen kimlik bugünkü gibi yok sayılır).
            boolean unchanged = userId.equals(c.getUserId());
            AppUser u = userRepo.findById(userId).orElse(null);
            if (!unchanged && !isAdmin(session)) {
                List<Long> scope = viewScope(session);
                boolean visible = u != null && scope != null && inScope(u, scope);
                if (!visible) {
                    log.warn("Escalation contact user outside scope by user={} targetUser={}", actor(session), userId);
                    throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("user_id", com.sitemonitor.util.Msg.t(
                            "Seçilen kullanıcı bulunamadı ya da yönetim kapsamınızda değil. Listeden kendi takımlarınızdaki bir kullanıcıyı seçin; liste eskiyse sayfayı yenileyin.",
                            "The selected user wasn’t found or isn’t in your scope. Pick a user from your own teams in the list; reload the page if the list is out of date."));
                }
            }
            if (u != null) {
                // Başka (var olan) kullanıcıya bağlandı → "kullanıcı silindi" nedeni artık geçerli değil (H paketi B1).
                if (!unchanged) c.setDeactivatedReason(null);
                c.setUserId(userId);
                c.setName(u.getDisplayName() != null && !u.getDisplayName().isBlank()
                        ? u.getDisplayName() : u.getUsername());
                c.setEmail(u.getEmail());
            }
        } else if (body.containsKey("user_id") || body.containsKey("name") || body.containsKey("email")) {
            // Bağ kaldırıldı (elle girilen kişi) → "kullanıcı silindi" nedeni düşer (H paketi B1).
            if (c.getUserId() != null) c.setDeactivatedReason(null);
            // 2026-11-13 hata taraması: düzenleme formu yalnız DEĞİŞEN alanları gönderir — kullanıcı bağı / ad / e-posta
            // gövdede hiç yoksa kişinin bağına dokunulmaz (eskiden anahtarsız gövde bağı sessizce koparıyordu).
            String name = (String) body.get("name");
            String email = (String) body.get("email");
            // Elle girilen e-posta (2026-10-08): YENİ değer biçim denetiminden geçer; boş bugünkü gibi serbest, saklı
            // (değişmeyen) değer denetlenmez.
            if (email != null && !email.isBlank() && !email.trim().equals(c.getEmail() == null ? null : c.getEmail().trim())
                    && !com.sitemonitor.util.EmailFormat.isValid(email)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("email", com.sitemonitor.util.Msg.t(
                        "E-posta adresi geçersiz. Tek bir adres girin (ör. ad.soyad@ornek.com).",
                        "The e-mail address is invalid. Enter a single address (e.g. name.surname@example.com)."));
            }
            if (name != null) c.setName(name);
            if (email != null) c.setEmail(email);
            c.setUserId(null);
        }
        String role = (String) body.get("role");
        if (role != null) c.setRole(role);
        String minAlertLevel = (String) body.get("min_alert_level");
        c.setMinAlertLevel(minAlertLevel != null ? minAlertLevel : (c.getMinAlertLevel() != null ? c.getMinAlertLevel() : "WARNING"));
        // Webhook yalnız gövdede varsa yazılır (2026-11-13 hata taraması: değişen-alan gövdesi açık formun gönderilmeyen
        // alanını null'a çevirmesin). Silmek için açıkça null gönderilir.
        if (body.containsKey("webhook_url")) c.setWebhookUrl((String) body.get("webhook_url"));
        if (body.containsKey("webhook_type")) c.setWebhookType(normalizeWebhookType(body.get("webhook_type"), c.getWebhookType()));
        Object active = body.get("active");
        c.setActive(active instanceof Boolean ? (Boolean) active : (c.getActive() != null ? c.getActive() : true));
        // Zamana bağlı eskalasyon adımı (2026-10-01, opt-in): anahtar GÖNDERİLMEZSE dokunulmaz (eski istemci / form gecikmesiz
        // bırakıldı → bugünkü davranış). Gönderilirse: boş/null/0 = anlık (gecikmeyi kaldır), 1–1440 = dakika; aksi 400.
        if (body.containsKey("delay_minutes")) c.setDelayMinutes(EscalationDelay.parse(body.get("delay_minutes")));
        // Takım (F1, 2026-09-28): global admin serbest. Kapsamlı müdür kişiyi yalnız YÖNETTİĞİ takıma açar/taşır —
        // kapsam dışı hedef 403 (eskiden team_id'si sessizce yok sayılıyordu). TEAM_ADMIN'in takımı gövdeden
        // değişmez (createUser/updateUser ile aynı: kendi takımı zorlanır).
        Long teamId = toLong(body.get("team_id"));
        if (teamId != null && !teamId.equals(c.getTeamId())) {
            if (isAdmin(session)) {
                requireExistingTeam(teamId);   // olmayan takım → kişi hiçbir alarmı almaz (2026-09-28)
                c.setTeamId(teamId);
            } else if (!isTeamAdmin(session)) {
                requireTeamScopedAdmin(session, teamId);
                c.setTeamId(teamId);
            }
        }
    }

    @DeleteMapping("/contacts/{id}")
    public ResponseEntity<Map<String, Object>> deleteContact(
            @PathVariable Long id, HttpSession session) {
        EscalationContact existing = contactRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Contact not found: " + id));
        requireTeamScopedAdmin(session, existing.getTeamId());
        requirePerm(session, "contacts.crud", "edit");
        contactRepo.deleteById(id);
        auditService.recordAction("CONTACT_DELETE", session, "ESCALATION_CONTACT", String.valueOf(id), existing.getName(), null);
        return ok(Map.of("message", "Deleted"));
    }

    // ── Alert Events (any authenticated user) ─────────────────────────────────

    @GetMapping("/alerts")
    public ResponseEntity<Map<String, Object>> listAlerts(
            @RequestParam(defaultValue = "false") boolean onlyOpen,
            @RequestParam(required = false) Boolean resolved,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) String resolvedSince,
            @RequestParam(required = false) String resolvedUntil,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String alertType,
            @RequestParam(required = false) String alertTypes,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) Boolean acknowledged,
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) String range,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String dir,
            @RequestParam(required = false) String noc,
            HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        int sz = Math.max(1, Math.min(size, 200));
        // "7/24'e gidenler" (2026-10-04): yalnız 7/24 AÇILIŞ teslimi gitmiş alarmlar — dört sorgunun …Noc ikizi (gövde aynı
        // sabitten, yalnız EXISTS eklenir). Alarmı görebilen HERKES süzebilir (yalnız operatör değil).
        boolean nocOnly = "sent".equalsIgnoreCase(noc) || "1".equals(noc) || "true".equalsIgnoreCase(noc);
        AlertRange win = AlertRange.of(range, since);   // varsayılan "aralıkta açılan"; range=active → aralıkta aktif
        // KAPALI DÜŞER: kapsam, parametrenin VERİLİP VERİLMEDİĞİNE bakar — doğrulamadan kaç tanesinin
        // sağ çıktığına DEĞİL. Aksi halde geçersiz bir tip adı (yeniden adlandırma, yazım hatası)
        // süzgeci sessizce DÜŞÜRÜR ve modal yine kendi üretmediği alarmları gösterir; yani kullanıcının
        // bildirdiği hata geri gelir. Şimdi hiçbir geçerli tip kalmazsa sonuç BOŞ döner (görünür hata).
        boolean typeScoped = alertTypes != null && !alertTypes.isBlank();
        List<String> typeList = parseAlertTypes(alertTypes);
        List<String> typesParam = typeList.isEmpty() ? List.of("-") : typeList;   // IN boş olamaz (scope deseniyle aynı)
        Boolean resolvedEffective = resolved != null ? resolved : (onlyOpen ? Boolean.FALSE : null);
        String alertTypeEffective = (alertType != null && !alertType.isBlank()) ? alertType.trim() : null;
        // Arama: kismi + buyuk/kucuk harf duyarsiz. Joker karakterler SORGUDA degil BURADA
        // uretilir; JPQL tarafinda CONCAT kullanmak lehce farklarina acik ve okunmasi zor.
        // Kullanicinin yazdigi % ve _ KACISLANIR, aksi halde tek bir "%" tum kayitlari getirir
        // ve arama sessizce filtresiz calisir.
        String qEffective = null;
        if (q != null && !q.isBlank()) {
            String esc = q.trim().toLowerCase(java.util.Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_");
            qEffective = "%" + esc + "%";
        }
        String levelEffective = (level != null && !level.isBlank()) ? level.trim().toUpperCase(java.util.Locale.ROOT) : null;
        // Sıralama (2026-10-01): sütun başlığından / URL'den `sort` + `dir`; beyaz liste dışı anahtar varsayılana düşer
        // (açılış, en yeni önce; kapalı görünümde kapanış anı). Seviye METİN saklandığı için CASE ile sıralanır.
        Sort sortSpec = AlertSort.of(sort, dir, resolvedEffective);
        // Takım kapsamı (IDOR engeli): global viewer (admin/AUDIT) tümünü; aksi halde alarmın takımı
        // (keyword/ping: e.teamId; cert: domain→envanter SY/UG) çağıranın görüntüleme kapsamında olmalı.
        // 7/24 operatörü (noc_calls.write) de TÜMÜNÜ görür — yalnız bu listede ve alarm okuma uçlarında (2026-09-27).
        List<Long> scope = seesAllAlerts(session) ? null : SessionScope.viewTeamIdsWithGrants(session);
        boolean scoped = scope != null;
        if (scoped && scope.isEmpty()) {   // kapsamsız kullanıcı → hiçbir alarm
            return ok(Map.of("data", List.of(), "total", 0L, "page", 0, "size", sz,
                    "type_counts", Map.of()));
        }
        List<Long> scopeList = scoped ? scope : List.of(-1L);   // global'de dummy (scoped=false kısa-devre)
        Page<AlertEvent> result = nocOnly
                ? alertEventRepo.findFilteredNoc(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain, alertTypeEffective,
                        typeScoped, typesParam,
                        qEffective, levelEffective, acknowledged, teamId,
                        scoped, scopeList, PageRequest.of(Math.max(0, page), sz, sortSpec))
                : alertEventRepo.findFiltered(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain, alertTypeEffective,
                        typeScoped, typesParam,
                        qEffective, levelEffective, acknowledged, teamId,
                        scoped, scopeList, PageRequest.of(Math.max(0, page), sz, sortSpec));
        enrichAlerts(result.getContent());
        markActScope(result.getContent(), session);   // act_scope: eylem düğmeleri yalnız sahip takımın satırında (2026-10-09)
        if (nocCallLog != null) nocCallLog.decorate(result.getContent());   // noc_call_count / noc_last_call — tek sorgu
        maskGrantOnlyNocCalls(result.getContent(), session);   // paylaşımla okunan satırda aranan kişi yok (2026-10-12)
        if (nocAlertFacts != null) nocAlertFacts.decorate(result.getContent());   // noc_sent_at / noc_via_storm — tek sorgu
        decorateMonitorRefs(result.getContent(), session);   // monitor_ref: izleme adı + açma bağlantısı (2026-11-19)
        // Tip filtre pill'lerinin canlı sayıları — tip filtresinden bağımsız
        Map<String, Long> typeCounts = new LinkedHashMap<>();
        for (Object[] row : nocOnly
                ? alertEventRepo.countFilteredByTypeNoc(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain,
                        typeScoped, typesParam,
                        qEffective, levelEffective, acknowledged, teamId, scoped, scopeList)
                : alertEventRepo.countFilteredByType(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain,
                        typeScoped, typesParam,
                        qEffective, levelEffective, acknowledged, teamId, scoped, scopeList)) {
            typeCounts.put(String.valueOf(row[0]), (Long) row[1]);
        }
        // İstatistik şeridi sayaçları: seviye kırılımı + sahiplenilmemiş toplamı. Kendi
        // boyutları (level/acknowledged) BİLEREK uygulanmaz — aksi halde "Kritik" kartına
        // basınca diğer kartlar sıfırlanır ve kullanıcı seçimden geri dönemez.
        Map<String, Long> levelCounts = new LinkedHashMap<>();
        long unackedTotal = 0L;
        for (Object[] row : nocOnly
                ? alertEventRepo.countFacetsNoc(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain, alertTypeEffective,
                        typeScoped, typesParam,
                        qEffective, teamId, scoped, scopeList)
                : alertEventRepo.countFacets(
                        resolvedEffective, win.openedSince(), until, resolvedSince, resolvedUntil, win.activeFrom(), domain, alertTypeEffective,
                        typeScoped, typesParam,
                        qEffective, teamId, scoped, scopeList)) {
            String lvl = String.valueOf(row[0]);
            long n = (Long) row[2];
            levelCounts.merge(lvl, n, Long::sum);
            if (!Boolean.TRUE.equals(row[1])) unackedTotal += n;
        }
        // "Uzun süredir açık": bu yaştan ESKİ alarmlar unutulmuş sayılır. Karşılaştırma
        // sözlükseldir; created_at sabit genişlikte (19 karakter) ISO-UTC olduğu için güvenli —
        // mevcut since/until yüklemleri de aynı deseni kullanıyor.
        String staleBefore = ISO.format(Instant.now().minus(java.time.Duration.ofHours(ALERT_STALE_HOURS)));
        long staleTotal = nocOnly
                ? alertEventRepo.countStaleNoc(resolvedEffective, staleBefore, domain,
                        alertTypeEffective, typeScoped, typesParam, qEffective, teamId, scoped, scopeList)
                : alertEventRepo.countStale(resolvedEffective, staleBefore, domain,
                        alertTypeEffective, typeScoped, typesParam, qEffective, teamId, scoped, scopeList);

        // Push kanal özeti (2026-09-12, #16): sayfadaki alarmlar için {sent, failed, skipped, other} — "neden hâlâ açık"
        // satırına e-posta alıcılarının yanında push'un da ulaşıp ulaşmadığını koyar. Tek grup sorgusu; düşerse boş.
        Map<String, Map<String, Long>> pushSummary = new LinkedHashMap<>();
        try {
            List<Long> ids = result.getContent().stream().map(AlertEvent::getId).filter(Objects::nonNull).toList();
            if (!ids.isEmpty()) {
                for (Object[] row : userPushDeliveryRepo.countByAlertEventIdInGroupByStatus(ids)) {
                    String id = String.valueOf(row[0]);
                    String st = String.valueOf(row[1]);
                    long n = ((Number) row[2]).longValue();
                    Map<String, Long> m = pushSummary.computeIfAbsent(id, k -> new LinkedHashMap<>(Map.of("sent", 0L, "failed", 0L, "skipped", 0L, "other", 0L)));
                    String key = "SENT".equals(st) ? "sent" : "FAILED".equals(st) ? "failed" : st != null && st.startsWith("SKIPPED") ? "skipped" : "other";
                    m.merge(key, n, Long::sum);
                }
            }
        } catch (Exception e) {
            log.debug("Alarm listesi push özeti alınamadı: {}", e.toString());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data",         result.getContent());
        body.put("push_summary", pushSummary);
        body.put("total",        result.getTotalElements());
        body.put("page",         result.getNumber());
        body.put("size",         result.getSize());
        body.put("type_counts",  typeCounts);
        body.put("level_counts", levelCounts);
        body.put("unacked_total", unackedTotal);
        // Yalnız AÇIK sekmede anlamlı: kapalı sekmede "24 saatten eski" demek olur,
        // "24 saattir açık" değil. Arayüz kartı yalnız açık sekmede gösterir.
        body.put("stale_total", staleTotal);
        body.put("stale_hours", ALERT_STALE_HOURS);
        body.put("noc_filter", nocOnly);
        // Arayüzün "Arama kaydı ekle" kapısı SUNUCUDAN (2026-09-27): matris anlık görüntüsü kapsamlı müdürde ADMIN
        // satırını gösterir; asıl kural (global yönetici evet, kapsamlı müdür hayır) NocCallLogService.canWrite'ta.
        body.put("noc_can_write", nocCallLog != null && nocCallLog.canWrite(session));
        // Sahiplen/çöz/yeniden bildir kapısı (alerts.actions) arayüze SUNUCUDAN (2026-09-28): 7/24 operatörü AUDIT
        // rolünde arama kaydı girer ama bu eylemlerin izni yoktur — düğmeler 403'e giden ölü düğme olarak çizilmesin.
        body.put("can_act", permissionService.allows(session, "alerts.actions", "execute"));
        return ok(body);
    }


    /**
     * Alarm Geçmişi CSV dışa aktarımı — EKRANDAKİ filtrelerin AYNISIYLA.
     *
     * <p>Filtreler listeyle birebir aynı parametreleri alır; kullanıcı ekranda ne görüyorsa onu
     * indirir. Ayrı bir filtre yüzeyi olsaydı "ekranda 12 satır vardı, dosyada 800 çıktı" tipi
     * bir sürpriz kaçınılmaz olurdu.
     *
     * <p>Kapsam (IDOR) listeyle aynı: global görüntüleyici değilse yalnız kendi takımlarının
     * alarmları. CSV, yetki atlatmak için kestirme bir yol OLMAMALI.
     *
     * <p>Yanıt doğrudan servlet çıkışına akıtılır ve {@code null} dönülür — CheckHistoryService'in
     * CSV yolundaki aynı gerekçe (StreamingResponseBody wildcard dönüş tipinde devreye girmiyor).
     */
    @GetMapping("/alerts/export")
    public ResponseEntity<Void> exportAlerts(
            @RequestParam(required = false) Boolean resolved,
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) String resolvedSince,
            @RequestParam(required = false) String resolvedUntil,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String alertType,
            @RequestParam(required = false) String alertTypes,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) Boolean acknowledged,
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) String range,
            @RequestParam(required = false) String noc,
            HttpSession session,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        requirePerm(session, "alerts.read", "view");
        boolean nocOnly = "sent".equalsIgnoreCase(noc) || "1".equals(noc) || "true".equalsIgnoreCase(noc);
        AlertRange win = AlertRange.of(range, since);   // ekranla AYNI tarih kipi (aralıkta açılan / aktif)

        String alertTypeEffective = (alertType != null && !alertType.isBlank()) ? alertType.trim() : null;
        // CSV, ekranla AYNI filtreleri kullanmak zorunda: tip kapsamı burada da uygulanmazsa
        // kullanıcı ekranda 1 alarm görüp dosyada 3 alarm indirirdi.
        // CSV indirmesi ekranla AYNI süzgeci taşımak zorunda (bkz. liste ucundaki gerekçe).
        boolean csvTypeScoped = alertTypes != null && !alertTypes.isBlank();
        List<String> csvTypeList = parseAlertTypes(alertTypes);
        List<String> csvTypesParam = csvTypeList.isEmpty() ? List.of("-") : csvTypeList;
        String qEffective = null;
        if (q != null && !q.isBlank()) {
            String esc = q.trim().toLowerCase(java.util.Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_");
            qEffective = "%" + esc + "%";
        }
        String levelEffective = (level != null && !level.isBlank())
                ? level.trim().toUpperCase(java.util.Locale.ROOT) : null;

        // Kapsam LİSTEYLE aynı (2026-10-04): 7/24 operatörü ekranda tüm takımları görüyorsa dosyada da görür.
        List<Long> scope = seesAllAlerts(session) ? null : SessionScope.viewTeamIdsWithGrants(session);
        boolean scoped = scope != null;
        List<Long> scopeList = scoped ? scope : List.of(-1L);

        response.setStatus(200);
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"alarm-gecmisi_" + ISO.format(Instant.now()).substring(0, 10) + ".csv\"");
        java.io.Writer w = new java.io.OutputStreamWriter(response.getOutputStream(),
                java.nio.charset.StandardCharsets.UTF_8);
        w.write(0xFEFF);   // Excel UTF-8'i doğru açsın (mevcut dışa aktarımlarla aynı)

        String[] headers = { "created_at", "resolved_at", "domain", "alert_type", "alert_level",
                "acknowledged", "acknowledged_by", "acknowledged_at", "acknowledged_note",
                "resolved_by", "resolved_note",
                "days_remaining", "sy_team", "ug_team", "cert_tier", "repeat_count", "message" };
        writeCsvRow(w, headers);

        int rows = 0;
        if (!(scoped && scope.isEmpty())) {          // kapsamsız kullanıcı → yalnız başlık satırı
            for (int page = 0; rows < ALERT_CSV_MAX_ROWS; page++) {
                // id eşitlik bozucu (2026-10-22, hata avı DATA-7): aynı saniyede açılan alarmlar sayfa sınırında yinelenmez / kaybolmaz
                var pageReq = PageRequest.of(page, ALERT_CSV_PAGE, Sort.by(Sort.Direction.DESC, "createdAt")
                        .and(Sort.by(Sort.Direction.DESC, "id")));
                var chunk = (nocOnly
                        ? alertEventRepo.findFilteredNoc(resolved, win.openedSince(), until, resolvedSince, resolvedUntil,
                                win.activeFrom(), domain, alertTypeEffective, csvTypeScoped, csvTypesParam,
                                qEffective, levelEffective, acknowledged, teamId, scoped, scopeList, pageReq)
                        : alertEventRepo.findFiltered(resolved, win.openedSince(), until, resolvedSince, resolvedUntil,
                                win.activeFrom(), domain, alertTypeEffective, csvTypeScoped, csvTypesParam,
                                qEffective, levelEffective, acknowledged, teamId, scoped, scopeList, pageReq))
                        .getContent();
                if (chunk.isEmpty()) break;
                enrichAlerts(chunk);                 // takım adları / tier / tekrar sayısı ekranla aynı
                for (AlertEvent e : chunk) {
                    writeCsvRow(w, new String[]{
                            e.getCreatedAt(), e.getResolvedAt(), e.getDomain(), e.getAlertType(), e.getAlertLevel(),
                            String.valueOf(Boolean.TRUE.equals(e.getAcknowledged())),
                            e.getAcknowledgedBy(), e.getAcknowledgedAt(), e.getAcknowledgedNote(),
                            e.getResolvedBy(), e.getResolvedNote(),
                            e.getDaysRemaining() == null ? "" : String.valueOf(e.getDaysRemaining()),
                            e.getSyTeamName(), e.getUgTeamName(),
                            e.getCertTier() == null ? "" : String.valueOf(e.getCertTier()),
                            e.getRepeatCount() == null ? "" : String.valueOf(e.getRepeatCount()),
                            e.getMessage() });
                    rows++;
                }
                if (chunk.size() < ALERT_CSV_PAGE) break;
            }
        }
        w.flush();
        return null;
    }

    private static void writeCsvRow(java.io.Writer w, String[] cells) throws java.io.IOException {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) w.write(',');
            w.write(csvCell(cells[i]));
        }
        w.write("\r\n");
    }

    /**
     * CSV hücresi — kaçışlama VE formül enjeksiyonu koruması; kural {@link com.sitemonitor.util.Csv}
     * içinde tek yerde durur (denetim dışa aktarımı ve kontrol geçmişi de aynı kuralı kullanır).
     */
    static String csvCell(String s) {
        return com.sitemonitor.util.Csv.cell(s);
    }

    /**
     * Bulk-populates @Transient fields on AlertEvent: SY/UG team names, tier,
     * and per-event email sent/failed counts. Single round-trip per related
     * table — no N+1.
     */
    private void enrichAlerts(List<AlertEvent> events) {
        if (events.isEmpty()) return;

        Set<String> domains = new HashSet<>();
        Set<Long> alertIds  = new HashSet<>();
        for (AlertEvent ev : events) {
            if (ev.getDomain() != null) domains.add(ev.getDomain());
            if (ev.getId() != null)     alertIds.add(ev.getId());
        }

        Map<String, CertificateInventory> invByDomain = new HashMap<>();
        Set<Long> teamIds = new HashSet<>();
        for (AlertEvent ev : events) if (ev.getTeamId() != null) teamIds.add(ev.getTeamId());   // damgalı takım → team_name
        if (!domains.isEmpty()) {
            for (CertificateInventory inv : inventoryRepo.findByDomainIn(domains)) {
                invByDomain.putIfAbsent(inv.getDomain(), inv);
                if (inv.getTeamId()   != null) teamIds.add(inv.getTeamId());
                if (inv.getUgTeamId() != null) teamIds.add(inv.getUgTeamId());
            }
        }

        Map<Long, String> teamNames = new HashMap<>();
        if (!teamIds.isEmpty()) {
            for (Team t : teamRepo.findAllById(teamIds)) {
                teamNames.put(t.getId(), t.getName());
            }
        }

        Map<Long, long[]> mailCounts = new HashMap<>();
        if (!alertIds.isEmpty()) {
            for (Object[] row : notificationLogRepo.countByAlertIds(alertIds)) {
                Long alertId = ((Number) row[0]).longValue();
                long sent    = row[1] == null ? 0 : ((Number) row[1]).longValue();
                long failed  = row[2] == null ? 0 : ((Number) row[2]).longValue();
                long webhook = row.length > 3 && row[3] != null ? ((Number) row[3]).longValue() : 0;   // O-A3-6
                mailCounts.put(alertId, new long[]{ sent, failed, webhook });
            }
        }

        // Tekrar sayısı: (domain, tip) → son N gündeki alarm adedi. TEK sorgu — kart başına
        // sorgu N+1 olurdu (50 kayıtlık sayfada 50 sorgu).
        //
        // Anahtar bir KAYIT; iki alan tek dizeye paketlenip ayırıcıyla birleştirilmiyor. Domain
        // adlarında boşluk bulunabildiği için (canlı veride var) boşluk ayırıcısı sessiz çakışma
        // üretirdi: ("a b","C") ile ("a","b C") aynı anahtara düşerdi.
        Map<RepeatKey, Long> repeatCounts = new HashMap<>();
        if (!domains.isEmpty()) {
            String since = ISO.format(Instant.now().minus(java.time.Duration.ofDays(ALERT_REPEAT_WINDOW_DAYS)));
            for (Object[] row : alertEventRepo.countRecentByDomainAndType(domains, since)) {
                repeatCounts.put(new RepeatKey(str(row[0]), str(row[1])), (Long) row[2]);
            }
        }

        // Sertifika alarmlarında güncel bitiş (LatestCheck): eski damgasız satırlara görüntü yedeği,
        // yeni satırlarda "alarm anı ≠ güncel" ise yenilenme rozeti. Tek toplu sorgu.
        Map<String, String> latestNotAfter = new HashMap<>();
        if (!domains.isEmpty()) {
            for (com.sitemonitor.model.LatestCheck lc : latestCheckRepo.findByDomainIn(domains)) {
                if (lc.getNotAfter() != null) latestNotAfter.putIfAbsent(lc.getDomain(), lc.getNotAfter());
            }
        }

        // İmza geçmişi (2026-09-16): "bu alarm daha önce kaç kez açıldı, önceki oluşum ne zaman,
        // en son ne zaman görüldü/kapandı". İKİ toplu sorgu: özet (tüm zamanlar) + son N satırlık
        // zaman çizelgesi (önceki oluşumu bulmak için; tavanlı — tek imza binlerce satır olabilir).
        Map<RepeatKey, long[]> historySummary = new HashMap<>();
        Map<RepeatKey, String[]> historyStamps = new HashMap<>();   // [first, last, lastResolved]
        Map<RepeatKey, List<String>> timeline = new HashMap<>();
        if (!domains.isEmpty()) {
            try {
                for (Object[] row : alertEventRepo.summarizeHistoryByDomainAndType(domains)) {
                    RepeatKey k = new RepeatKey(str(row[0]), str(row[1]));
                    historySummary.put(k, new long[]{ ((Number) row[2]).longValue() });
                    historyStamps.put(k, new String[]{ str(row[3]), str(row[4]), str(row[5]) });
                }
                for (Object[] row : alertEventRepo.findSignatureTimeline(domains,
                        PageRequest.of(0, ALERT_TIMELINE_SAMPLE))) {
                    timeline.computeIfAbsent(new RepeatKey(str(row[0]), str(row[1])), k -> new ArrayList<>())
                            .add(str(row[2]));   // sorgu zaten createdAt DESC
                }
            } catch (Exception e) {
                log.debug("Alarm imza geçmişi alınamadı: {}", e.toString());
            }
        }

        for (AlertEvent ev : events) {
            ev.setRepeatCount(repeatCounts.get(new RepeatKey(ev.getDomain(), ev.getAlertType())));
            RepeatKey sig = new RepeatKey(ev.getDomain(), ev.getAlertType());
            long[] hist = historySummary.get(sig);
            if (hist != null) ev.setHistoryCount(hist[0]);
            String[] stamps = historyStamps.get(sig);
            if (stamps != null) {
                ev.setHistoryFirstAt(stamps[0]);
                ev.setHistoryLastAt(stamps[1]);
                ev.setHistoryLastResolvedAt(stamps[2]);
            }
            List<String> stampsList = timeline.get(sig);
            if (stampsList != null && ev.getCreatedAt() != null) {
                for (String at : stampsList) {            // DESC sıralı: ilk KÜÇÜK olan önceki oluşumdur
                    if (at != null && at.compareTo(ev.getCreatedAt()) < 0) { ev.setHistoryPrevAt(at); break; }
                }
            }
            if (EscalationService.CERT_ALERT_TYPES.contains(ev.getAlertType())) {
                String current = latestNotAfter.get(ev.getDomain());
                ev.setCurrentNotAfter(current);
                if (ev.getNotAfter() == null && current != null) ev.setNotAfter(current);   // yalnız görüntü — kaydedilmez
            }
            if (ev.getTeamId() != null) ev.setTeamName(teamNames.get(ev.getTeamId()));
            CertificateInventory inv = invByDomain.get(ev.getDomain());
            if (inv != null) {
                ev.setSyTeamName(inv.getTeamId()   != null ? teamNames.get(inv.getTeamId())   : null);
                ev.setUgTeamName(inv.getUgTeamId() != null ? teamNames.get(inv.getUgTeamId()) : null);
                ev.setSyTeamId(inv.getTeamId());
                ev.setUgTeamId(inv.getUgTeamId());
                ev.setCertTier(inv.getTier());
                if (inv.isManual()) ev.setCertSource(inv.getCertSource());   // "Manuel sertifika" rozeti (2026-10-08)
            }
            ev.setOwnerTeamIds(new ArrayList<>(com.sitemonitor.service.AlertOwnership.ownerTeamIds(ev,
                    inv == null ? null : inv.getTeamId(), inv == null ? null : inv.getUgTeamId())));
            long[] counts = mailCounts.getOrDefault(ev.getId(), new long[]{0, 0, 0});
            ev.setEmailSentCount(counts[0]);
            ev.setEmailFailedCount(counts[1]);
            ev.setWebhookSentCount(counts.length > 2 ? counts[2] : 0L);   // O-A3-6: webhook-tek teslimat "kimseye ulaşmadı" değil
        }
    }

    /**
     * Denetim ayrıntısı — DÜZGÜN JSON.
     *
     * <p>Eskiden {@code "{\"domain\":\"" + domain + "\"}"} diye elle birleştiriliyordu. Gerekçe
     * notu serbest metin ve gerekçe cümlesi yazan kullanıcı TIRNAK kullanır; elle birleştirme
     * ilk tırnakta bozuk JSON üretirdi. Kaçış işini Jackson yapıyor.
     */
    private String auditDetail(Map<String, Object> fields) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(fields);
        } catch (Exception e) {
            // Denetim kaydı asıl işlemi düşürmemeli; en kötü ihtimalle ayrıntısız kalır.
            log.warn("Denetim ayrıntısı serileştirilemedi: {}", e.getMessage());
            return "{}";
        }
    }

    /** Zil ve "Bugün" paneli pod belleği (performans 2026-11-06) — bu pod'daki kendi alarm eylemi belleği düşürür (kullanıcı
     *  onayladığı / çözdüğü alarmı 15 – 30 sn açık görmesin). Başka pod'lar bellek süresiyle yenilenir. Alan enjeksiyonu. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.InboxService inboxService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.TodayPanelService todayPanelService;

    private void alarmViewsChanged() {
        try {
            if (inboxService != null) inboxService.invalidateLocal();
            if (todayPanelService != null) todayPanelService.invalidateLocal();
        } catch (RuntimeException e) { log.debug("alarm görünüm belleği düşürülemedi: {}", e.toString()); }
    }

    @PostMapping("/alerts/{id}/acknowledge")
    public ResponseEntity<Map<String, Object>> acknowledgeAlert(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        requirePerm(session, "alerts.actions", "execute");
        requireAlertScope(session, id);   // takım kapsamı (IDOR engeli)
        // Gerekçe ZORUNLU ve sunucuda doğrulanıyor: kural yalnız arayüzde kalsaydı API'den
        // notsuz geçilebilir, "her manuel onayın gerekçesi vardır" garantisi çökerdi.
        String note = AlertActionNote.require(body == null ? null : str(body.get("note")));
        // Süreli onay (2026-11-19): boş / 0 = süresiz (bugünkü çağrı aynen); değer listesi AckDurations'ta
        Integer duration = com.sitemonitor.service.AckDurations.parse(
                body == null ? null : body.get(com.sitemonitor.service.AckDurations.FIELD));
        String by = resolveDisplayName(session);
        AlertEvent event = duration == null ? escalationService.acknowledge(id, by, note)
                : escalationService.acknowledge(id, by, note, duration);
        alarmViewsChanged();
        Map<String, Object> ackAudit = new LinkedHashMap<>();
        ackAudit.put("domain", nz(event.getDomain()));
        ackAudit.put("note", note);
        if (duration != null) {
            ackAudit.put("duration_minutes", duration);
            ackAudit.put("expires_at", event.getAckExpiresAt());
        }
        auditService.recordAction("ALERT_ACKNOWLEDGE", session, request,
                "ALERT_EVENT", id.toString(), auditDetail(ackAudit));
        // paylaşımla (EXECUTE) sahiplenen kişi alıcıları görmez (2026-10-22) — yanıt KOPYADA maskelenir
        return ok(Map.of("data", maskGrantOnlyPeople(event, session), "message", "Alert acknowledged"));
    }

    @PostMapping("/alerts/{id}/resolve")
    public ResponseEntity<Map<String, Object>> resolveAlert(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        requirePerm(session, "alerts.actions", "execute");
        requireAlertScope(session, id);   // takım kapsamı (IDOR engeli)
        String note = AlertActionNote.require(body == null ? null : str(body.get("note")));
        String by = resolveDisplayName(session);
        AlertEvent event = escalationService.resolve(id, by, note);
        alarmViewsChanged();
        auditService.recordAction("ALERT_RESOLVE", session, request,
                "ALERT_EVENT", id.toString(),
                auditDetail(Map.of("domain", nz(event.getDomain()), "note", note)));
        // paylaşımla (EXECUTE) çözen kişi alıcıları görmez (2026-10-22) — yanıt KOPYADA maskelenir: aynı örnek çözüm
        // bildirimi için zaman uyumsuz gönderime verildi ve orada kaydedilebiliyor (A1, son inceleme 2026-10-22)
        return ok(Map.of("data", maskGrantOnlyPeople(event, session), "message", "Alert resolved"));
    }

    /** Yeniden gönderim önizlemesinde alarm iletimi satırının türü (e-posta ve push satırlarında aynı, 2026-11-05). */
    static final String FORWARD_KIND = com.sitemonitor.service.UserPushService.PREVIEW_KIND_FORWARD;

    /** "Tekrar Bildir" onay pop-up'ı için alıcı önizlemesi — gönderim/yazma YAPMAZ.
     *  Perm+scope çifti re-notify ile birebir aynı (önizleyebilen = gönderebilen). */
    @GetMapping("/alerts/{id}/re-notify/preview")
    public ResponseEntity<Map<String, Object>> previewReNotifyAlert(
            @PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.actions", "execute");
        requireAlertNotifyScope(session, id);   // takım kapsamı (IDOR engeli); erişim paylaşımı alıcıları göstermez
        List<Map<String, Object>> recipients = escalationService.previewReNotify(id).stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("email", r.email());
                    m.put("name",  r.name());
                    m.put("role",  r.role());
                    m.put("kind",  r.kind());
                    // Alarm iletimi (2026-11-05): iletim satırının alıcı takımı (satırın adı alıcı takımın adıdır) — ön yüz
                    // "İletim · <takım>" rozeti. Diğer satırlar bugünkü biçimde (alan yok).
                    if (FORWARD_KIND.equals(r.kind())) m.put("team_name", r.teamName() != null ? r.teamName() : r.name());
                    return m;
                }).toList();
        // Webhook (push) kanali AYRI listelenir: kullanici "kime mail, kime push" gidecegini
        // gonderim ONCESI gorup tek tek cikarabilmeli. Kanal tamamen kapaliysa sebebi de doner
        // (SKIPPED_TEAM_OFF / _NO_RECIPIENTS ...) — sessiz "gitmedi" yerine gorunur bir neden.
        // Fallback takim, gercek gonderimin kullandigiyla AYNI kaynaktan gelir
        // (resolveReNotifyTargets) — onizleme gonderimden sapmasin.
        var push = userPushService.preview(id, escalationService.reNotifyFallbackTeamId(id), escalationService.reNotifyOnCall(id));
        List<Map<String, Object>> pushRows = push.recipients().stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("username",     r.username());
                    m.put("display_name", r.displayName());
                    m.put("status",       r.status());
                    // Aynı kişi kuralı (2026-10-21): SKIPPED_SAME_PERSON satırında kararın verildiği (aynı kişinin) hesap.
                    m.put("same_person_of", r.samePersonOf());
                    // Alarm iletimi (2026-11-05): iletimle eklenen alıcı — tür ve alıcı takım (yalnız o satırlarda)
                    if (r.kind() != null) {
                        m.put("kind", r.kind());
                        m.put("team_name", r.teamName());
                    }
                    return m;
                }).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("alert_id",   id);
        data.put("recipients", recipients);          // e-posta kanali (mevcut sozlesme korunur)
        // C2 (2026-10-22): izlemenin e-posta kanali alarm aninda kapaliysa gonderim e-postayi atlar; liste bos doner ve
        // nedeni push'taki block_reason gibi soylenir (eklenen alan — yoksa bugunku davranis).
        if (escalationService.reNotifyMailDisabled(id)) data.put("email_block_reason", "SKIPPED_MONITOR_OFF");
        // Grup Teams / Slack kanalı (İ3 bağımsız inceleme #2): gönderim bu kanallara da yazar — ADRES YOK, yalnız grup / tür /
        // ana makine; satır kaldırılabilir (gövde excludeChannels). Kanal yoksa anahtar yok (bugünkü yanıt).
        List<Map<String, Object>> channels = escalationService.previewReNotifyChannels(id).stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("group_id", c.groupId());
            m.put("group_name", c.groupName());
            m.put("type", c.type());
            m.put("host", c.host());
            return m;
        }).toList();
        if (!channels.isEmpty()) data.put("channels", channels);
        Map<String, Object> webhook = new LinkedHashMap<>();
        webhook.put("channel_enabled", push.channelEnabled());
        webhook.put("block_reason",    push.blockReason());
        webhook.put("recipients",      pushRows);
        data.put("webhook", webhook);
        return ok(Map.of("data", data));
    }

    @PostMapping("/alerts/{id}/re-notify")
    public ResponseEntity<Map<String, Object>> reNotifyAlert(
            @PathVariable Long id, HttpSession session,
            @RequestBody(required = false) Map<String, Object> body) {
        requirePerm(session, "alerts.actions", "execute");
        requireAlertNotifyScope(session, id);   // takım kapsamı (IDOR engeli); erişim paylaşımı yeniden bildirmez
        // Onay pop-up'ından gelen opsiyonel hariç-tutma listesi (kullanıcının listeden çıkardıkları).
        Set<String> excludes = new LinkedHashSet<>();
        if (body != null && body.get("excludeEmails") instanceof List<?> raw) {
            for (Object o : raw) if (o != null && !o.toString().isBlank()) excludes.add(o.toString());
        }
        // Webhook alicilari AYRI liste: kullanici bir kisiye mail gitmesin ama push gitsin diyebilir.
        Set<String> excludeUsers = new LinkedHashSet<>();
        if (body != null && body.get("excludeUsernames") instanceof List<?> raw) {
            for (Object o : raw) if (o != null && !o.toString().isBlank()) excludeUsers.add(o.toString());
        }
        // Grup Teams / Slack kanalı satırları (İ3 bağımsız inceleme #2): önizlemede çıkarılan kanallar (grup kimlikleri).
        Set<Long> excludeChannels = new LinkedHashSet<>();
        if (body != null && body.get("excludeChannels") instanceof List<?> raw) {
            for (Object o : raw) {
                Long g = o instanceof Number n ? Long.valueOf(n.longValue()) : null;
                if (g == null && o != null && o.toString().matches("[0-9]{1,18}")) g = Long.valueOf(o.toString());
                if (g != null) excludeChannels.add(g);
            }
        }
        Object result = excludeChannels.isEmpty()
                ? escalationService.reNotify(id, excludes, excludeUsers)
                : escalationService.reNotify(id, excludes, excludeUsers, excludeChannels);

        // Toplu hâli (ALERT_BULK_RENOTIFY) yıllardır denetleniyordu, tekil hâli hiç: aynı yıkıcı
        // olmayan ama DIŞARIYA e-posta/webhook gönderen işlem, tek tıkla iz bırakmadan yapılabiliyordu.
        // Hariç tutulanlar SAYIYLA değil LİSTEYLE yazılır: "neden X'e bildirim gitmedi?" sorusunun
        // tek cevabı, bir insanın onay kutusunda onu listeden çıkarmış olmasıdır — denetlenmesi
        // gereken karar tam olarak budur.
        auditService.recordAction("ALERT_RENOTIFY", session, "ALERT_EVENT", String.valueOf(id),
                excludeChannels.isEmpty()
                        ? AuditDetail.of("excluded_emails", excludes,
                                "excluded_usernames", excludeUsers,
                                "excluded_count", excludes.size() + excludeUsers.size())
                        : AuditDetail.of("excluded_emails", excludes,
                                "excluded_usernames", excludeUsers,
                                "excluded_channel_groups", excludeChannels,
                                "excluded_count", excludes.size() + excludeUsers.size() + excludeChannels.size()), null);

        return ok(Map.of("data", result, "message", "Notification triggered"));
    }

    /** Toplu alarm işlemi (Alarm Geçmişi çoklu seçim): acknowledge | resolve | re-notify.
     *  Kapsam-dışı (IDOR) ya da hatalı id'ler atlanır/sayılır, batch durmaz. Bkz. /inventory/bulk deseni.
     *  Not: @Transactional DEĞİL — her escalationService çağrısı kendi tx'ini + yan etkisini (mail) yönetir. */
    @PostMapping("/alerts/bulk")
    public ResponseEntity<Map<String, Object>> bulkAlertAction(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        requirePerm(session, "alerts.actions", "execute");
        String action = body.get("action") != null ? body.get("action").toString().trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (!Set.of("acknowledge", "resolve", "re-notify").contains(action)) {
            throw new IllegalArgumentException("action must be one of: acknowledge, resolve, re-notify");
        }
        requireBulkSize(body.get("ids"), null);   // 2026-10-08: tek istekte en çok BULK_MAX_ITEMS
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (body.get("ids") instanceof List<?> raw) {
            for (Object o : raw) { Long id = toLong(o); if (id != null) ids.add(id); }
        }
        if (ids.isEmpty()) throw new IllegalArgumentException("No ids provided");

        // Gerekçe TOPLU işlemde de zorunlu (onayla/çöz). Yalnız tekli uçta istenseydi zorunluluk
        // delinirdi: kullanıcı tek alarmı seçip "toplu onayla" diyerek notsuz geçerdi ve zamanla
        // herkes o yolu kullanırdı. Tek not seçilen bütün alarmlara yazılır.
        boolean needsNote = "acknowledge".equals(action) || "resolve".equals(action);
        String note = needsNote ? AlertActionNote.require(str(body.get("note"))) : null;
        // Süreli onay (2026-11-19): yalnız onaylamada; seçilen süre her alarma aynı yazılır (boş = süresiz)
        Integer ackDuration = "acknowledge".equals(action)
                ? com.sitemonitor.service.AckDurations.parse(body.get(com.sitemonitor.service.AckDurations.FIELD)) : null;

        String by = resolveDisplayName(session);
        int processed = 0, skipped = 0, failed = 0;
        // Satır başına sonuç (2026-11-13, Olaylar toplu işlemi — eklemeli alan): processed | skipped (kapsam dışı) |
        // already_acknowledged (onaylı açık alarm — sahiplenen / an / gerekçe EZİLMEZ) | closed (bu arada kapandı) | failed.
        // Alarm Geçmişi yalnız sayıları okur ("atlandı"); Olaylar her satırın sonucunu gösterir.
        List<Map<String, Object>> results = new ArrayList<>();
        for (Long id : ids) {
            // kapsam-dışı → atla (fırlatma yok); toplu YENİDEN BİLDİR erişim paylaşımıyla yapılmaz (2026-10-12)
            if (!isAlertInScope(session, id, !"re-notify".equals(action))) { skipped++; results.add(bulkResult(id, "skipped")); continue; }
            // Toplu onay zaten onaylı açık alarmı yeniden onaylamaz (2026-11-13 inceleme): ilk sahiplenenin adı / anı /
            // gerekçesi ezilir, MTTA şişerdi. Tekil uç (bilinçli yeniden sahiplenme) değişmedi.
            if ("acknowledge".equals(action) && alreadyAcknowledgedOpen(id)) {
                skipped++; results.add(bulkResult(id, "already_acknowledged")); continue;
            }
            try {
                switch (action) {
                    case "acknowledge" -> {
                        if (ackDuration == null) escalationService.acknowledge(id, by, note);
                        else escalationService.acknowledge(id, by, note, ackDuration);
                    }
                    case "resolve"     -> escalationService.resolve(id, by, note);
                    case "re-notify"   -> escalationService.reNotify(id);
                }
                processed++;
                results.add(bulkResult(id, "processed"));
            } catch (EscalationService.AlertClosedMeanwhileException e) {
                skipped++;   // R2b · F (AL-1): alarm bu arada kapandı — onay yazılmadı, işlenmiş sayılmaz
                results.add(bulkResult(id, "closed"));
            } catch (Exception e) {
                failed++;   // bulunamadı / zaten kapalı / bildirim hatası — say ama batch'i durdurma
                results.add(bulkResult(id, "failed"));
                log.warn("Bulk alert '{}' failed for id={}: {}", action, id, e.getMessage());
            }
        }
        String auditAction = switch (action) {
            case "acknowledge" -> "ALERT_BULK_ACKNOWLEDGE";
            case "resolve"     -> "ALERT_BULK_RESOLVE";
            default             -> "ALERT_BULK_RENOTIFY";
        };
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("processed", processed);
        detail.put("skipped", skipped);
        detail.put("failed", failed);
        if (note != null) detail.put("note", note);
        if (ackDuration != null) detail.put("duration_minutes", ackDuration);
        auditService.recordAction(auditAction, session, request, "ALERT_EVENT",
                processed + " alert", auditDetail(detail));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("processed", processed);
        data.put("skipped", skipped);
        data.put("failed", failed);
        data.put("results", results);
        if (!"re-notify".equals(action) && processed > 0) alarmViewsChanged();
        return ok(Map.of("data", data, "message", "Bulk " + action + " complete"));
    }

    /** Açık ve onaylı mı — okunamazsa false (eski davranış: onay denenir, sonucu satırda söylenir). */
    private boolean alreadyAcknowledgedOpen(Long id) {
        try {
            AlertEvent ev = alertEventRepo.findById(id).orElse(null);
            return ev != null && !Boolean.TRUE.equals(ev.getResolved()) && Boolean.TRUE.equals(ev.getAcknowledged());
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, Object> bulkResult(Long id, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("outcome", outcome);
        return m;
    }

    /**
     * Tekil uyarı (2026-09-27) — listeyle AYNI zenginleştirme + 7/24 arama özeti. 7/24 e-postasındaki "Arama kaydı ekle"
     * derin bağlantısı uyarı açık listenin ilk sayfasında değilse (fırtına, kapalı uyarı) detayı buradan açar.
     * Kapı listeyle aynı: {@code alerts.read} + takım kapsamı (7/24 operatörü ve global görücü tümü).
     */
    @GetMapping("/alerts/{id}")
    public ResponseEntity<Map<String, Object>> getAlert(@PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        requireAlertReadScope(session, id);
        AlertEvent ev = alertEventRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found: " + id));
        List<AlertEvent> one = new ArrayList<>(List.of(ev));
        enrichAlerts(one);
        markActScope(one, session);
        if (nocCallLog != null) nocCallLog.decorate(one);
        maskGrantOnlyNocCalls(one, session);
        if (nocAlertFacts != null) nocAlertFacts.decorate(one);   // "7/24 ekibine iletildi · 14:05" (2026-10-04)
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", ev);
        body.put("noc_can_write", nocCallLog != null && nocCallLog.canWrite(session));
        body.put("can_act", permissionService.allows(session, "alerts.actions", "execute"));
        // Sahip takım(lar)ın şu anki nöbetçisi (2026-10-11) — alarm ayrıntısında "kimi aramalı"; çizelge yoksa boş liste.
        // Yalnız takım erişim paylaşımıyla okunan alarmda boş (2026-10-12): nöbetçi kişi verisidir, paylaşımla açılmaz.
        // /api/oncall/current ile AYNI kapı (2026-10-22, hata avı L-H4): oncall.read izni + sahip takımı KENDİ kapsamıyla
        // görmek (canViewMonitoringOwn) — A takımı B'nin bağımsız alarmını envanter kuralıyla okuyunca B'nin nöbetçisini
        // alıyordu. Görülemeyen sahip takımın nöbetçisi listeye girmez.
        body.put("oncall", alertReadOnlyViaGrant(session, ev) || !permissionService.allows(session, "oncall.read", "view")
                ? List.of()
                : oncallFor(com.sitemonitor.service.AlertOwnership.ownerTeamIds(ev, ev.getSyTeamId(), ev.getUgTeamId())
                .stream().filter(t -> SessionScope.canViewMonitoringOwn(session, t)).toArray(Long[]::new)));
        // E2/E3 (2026-11-12): sayfa bütünlüğü alarmında SORUNLU KAYNAKLAR (alarm-anı snapshot'ı, problem_rows) + TEYİT/
        // KURTARMA ayarları — alarm detayında "hangi kaynak / nasıl bir hata" ve "açılmadan önce N kez doğrulandı,
        // giderilince otomatik kapanır". Yönlendirme bağlamı (team_id, grup) AÇILMAZ; yalnız kaynak + doğrulama alanları.
        Map<String, Object> alarmCtx = parsePageAlertContext(ev.getContextJson());
        if (EscalationService.TYPE_PAGE_INTEGRITY.equals(ev.getAlertType())) {
            body.putAll(pageAlertDetail(alarmCtx));
        } else {
            // İ1 madde 2 (2026-12-03): teyit / kurtarma bilgisi bağlamında anahtar bulunan TÜM türlerde (anlık görüntü anahtarı)
            Map<String, Object> ci = confirmInfoFromContext(alarmCtx);
            if (!ci.isEmpty()) body.put("confirm_info", ci);
        }
        putFailureClass(body, ev.getAlertType(), alarmCtx);
        return ok(body);
    }

    /**
     * Alarm penceresinin CANLI bağlamı (İ1 madde 2, 2026-12-03) — tekil kayıttan ({@link #getAlert}) ayrı, hafif uç: pencere
     * her açılışta bunu sorar, liste satırından açılan pencere tekil kaydı yeniden okumaz. Alanlar (hepsi ek, yoksa yazılmaz):
     * {@code monitor_ref} (izleme adı / türü / kimliği — liste kapısıyla aynı), {@code live} / {@code live_error} /
     * {@code can_check} ("Şu an" kartı), {@code related_open} (aynı anahtardaki görünür açık alarmlar), {@code confirm_info}
     * (teyit / kurtarma — bağlamında anahtar bulunan her tür), {@code failure_class} (alarm anındaki arıza sınıfı),
     * {@code resolved} (alarm şu an kapalı mı — "Şimdi kontrol et" sonrası). Kapı = {@link #getAlert}'in kapısı.
     */
    @GetMapping("/alerts/{id}/live-context")
    public ResponseEntity<Map<String, Object>> getAlertLiveContext(@PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        requireAlertReadScope(session, id);
        AlertEvent ev = alertEventRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found: " + id));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resolved", Boolean.TRUE.equals(ev.getResolved()));
        Map<Long, com.sitemonitor.service.MonitorRefResolver.Pick> picks =
                decorateMonitorRefs(new ArrayList<>(List.of(ev)), session);
        if (ev.getMonitorRef() != null) body.put("monitor_ref", ev.getMonitorRef());
        putLiveContext(body, picks == null ? null : picks.get(ev.getId()), ev.getAlertType(), session);
        if (!Boolean.TRUE.equals(ev.getResolved())) {
            List<Map<String, Object>> related = relatedOpenAlerts(ev, session);
            if (related != null) body.put("related_open", related);
        }
        Map<String, Object> alarmCtx = parsePageAlertContext(ev.getContextJson());
        Map<String, Object> ci = confirmInfoFromContext(alarmCtx);
        if (!ci.isEmpty()) body.put("confirm_info", ci);
        putFailureClass(body, ev.getAlertType(), alarmCtx);
        return ok(body);
    }

    /**
     * İ1 madde 6: alarm anındaki arıza sınıfı (bağlamda {@code failure_reason} varsa — ayar açıkken yazılır) okuyucunun
     * dilinde; bildirimlerle AYNI katalog ({@code FailureClassText}). Yoksa alan yazılmaz.
     */
    private static void putFailureClass(Map<String, Object> body, String alertType, Map<String, Object> alarmCtx) {
        // İ1 inceleme L5: bildirimlerle AYNI tür kuralı — anahtar kelime ve veritabanı sorgusu alarmlarının kendi tanısı var
        // (kwfail.* / dbq.*); genel arıza sınıfı onların yerine geçmesin. Ayar kapısı UYGULANMAZ: bu uygulama içi etikettir,
        // bildirim değil (ayar kapalıyken bağlamda zaten failure_reason yazılmaz — eski alarmların kodu okunur).
        if (!EscalationService.failureClassType(alertType)) return;
        com.sitemonitor.service.failure.FailureClassText.Text fc =
                com.sitemonitor.service.failure.FailureClassText.fromContext(alarmCtx, com.sitemonitor.util.Msg.lang());
        if (fc == null) return;
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("code", fc.code());
        f.put("label", fc.label());
        if (fc.phase() != null) f.put("phase", fc.phase());
        if (fc.firstStep() != null) f.put("first_step", fc.firstStep());
        body.put("failure_class", f);
    }

    /** Aynı anahtardaki açık alarm listesinin üst sınırı (yalnız bilgi). */
    static final int RELATED_OPEN_MAX = 10;
    /** Aday satır üst sınırı — anahtar başına açık alarm tür × sahip ile sınırlı; yine de tavanlı okunur. */
    static final int RELATED_OPEN_SCAN_MAX = 50;

    /**
     * İ1 madde 2 — "Şu an" kartı: {@code live} = izlemenin son kontrolü (yalnız {@code monitoring.read/view} + izlemenin ETKİN
     * takımı okunabiliyorsa ve seçim KESİNSE), alarm türüne göre okunur ({@link com.sitemonitor.service.AlertLiveContextService#forAlarm}:
     * kesinti dışı türde sağlıklı kontrol nötr {@code ran}); {@code can_check} = o ailenin tetik ucunun kapısı (sentetik
     * {@code monitoring.scripted/execute}, diğerleri {@code monitoring.trigger/execute} + {@link SessionScope#canExecuteTeam} etkin
     * takımda — türev Port / DNS'te envanter takımı); son kontrol okunamazsa {@code live_error: true} (asla "kontrol yok"
     * denmez). Sertifika / Erişilebilirlik ve nabız (tetik ucu yok) için alan yazılmaz.
     */
    private void putLiveContext(Map<String, Object> body, com.sitemonitor.service.MonitorRefResolver.Pick p, String alertType,
                                HttpSession session) {
        if (alertLiveContext == null || p == null || p.monitorId() == null || !p.certain()) return;
        if (!com.sitemonitor.service.AlertLiveContextService.checkable(p.family())) return;
        if (!permissionService.allows(session, "monitoring.read", "view")) return;
        // İ1 inceleme L1: tetik ucunun takım kuralı — türev Port / DNS satırının ETKİN (envanter) takımı; null = satır takımı
        Long team = alertLiveContext.effectiveTeam(p.family(), p.monitorId(), p.teamId());
        if (team == null) team = p.teamId();
        if (!SessionScope.canViewMonitoring(session, team)) return;
        try {
            // İ1 inceleme M1: kesinti dışı alarmda sağlıklı son kontrol NÖTR "kontrol çalıştı" (asla yeşil "sağlıklı" değil)
            Map<String, Object> live = com.sitemonitor.service.AlertLiveContextService.forAlarm(
                    alertLiveContext.lastCheck(p.family(), p.monitorId()), alertType);
            Map<String, Object> out = live == null ? new LinkedHashMap<>(Map.of("status", "none")) : new LinkedHashMap<>(live);
            // Arıza sınıfının okunur etiketi (bildirimlerle aynı katalog, okuyucunun dili); {status} kısa hatadan doldurulur
            if (out.get("failure_reason") instanceof String code) {
                Map<String, Object> fx = new LinkedHashMap<>();
                if (out.get("error_short") != null) fx.put("error", out.get("error_short"));
                com.sitemonitor.service.failure.FailureClassText.Text ft =
                        com.sitemonitor.service.failure.FailureClassText.of(code, fx, com.sitemonitor.util.Msg.lang());
                if (ft != null) out.put("failure_label", ft.labelWithPhase());
            }
            body.put("live", out);
        } catch (com.sitemonitor.service.AlertLiveContextService.Unreadable e) {
            body.put("live_error", true);
        }
        // İ1 inceleme L1: ailenin KENDİ tetik izni (sentetik monitoring.scripted) + etkin takım — tetik ucunun kuralıyla birebir
        body.put("can_check", permissionService.allows(session,
                com.sitemonitor.service.AlertLiveContextService.triggerPermission(p.family()), "execute")
                && SessionScope.canExecuteTeam(session, team));
    }

    /**
     * İ1 madde 2 — aynı alarm ANAHTARINDAKİ (alan adı / host / ad) başka AÇIK alarmlar, okuyucunun görebildikleri, en yeniden
     * eskiye en çok {@value #RELATED_OPEN_MAX}. Yalnız bilgi: hiçbir ilişki tanımlanmaz, hiçbir alarm bastırılmaz. Okuma kapsamı
     * {@link #requireAlertReadScope} ile aynı (damga + envanter SY / UG; 7/24 ve global görüntüleyici tümü) — envanter satırı
     * TEK kez okunur. Okunamazsa {@code null} (alan yazılmaz).
     */
    private List<Map<String, Object>> relatedOpenAlerts(AlertEvent ev, HttpSession session) {
        if (ev == null || ev.getDomain() == null || ev.getDomain().isBlank()) return List.of();
        try {
            List<AlertEvent> open = alertEventRepo.findByDomainAndResolvedFalse(ev.getDomain());
            if (open == null || open.isEmpty()) return List.of();
            boolean all = seesAllAlerts(session);
            List<Long> v = all ? null : SessionScope.viewTeamIdsWithGrants(session);
            Set<Long> inv = new HashSet<>();
            if (!all) {
                inventoryRepo.findByDomain(ev.getDomain()).ifPresent(i -> {
                    if (i.getTeamId() != null) inv.add(i.getTeamId());
                    if (i.getUgTeamId() != null) inv.add(i.getUgTeamId());
                });
            }
            List<AlertEvent> sorted = new ArrayList<>();
            for (AlertEvent a : open) {
                if (a == null || Objects.equals(a.getId(), ev.getId())) continue;
                sorted.add(a);
            }
            // İ1 inceleme L6: önce en yeniden eskiye SIRALA, sonra tavanla — tavan önce gelirse > 50 açık alarmda rastgele 50 kalıyordu
            sorted.sort(java.util.Comparator.comparing((AlertEvent a) -> a.getCreatedAt() == null ? "" : a.getCreatedAt()).reversed()
                    .thenComparing(a -> a.getId() == null ? 0L : a.getId(), java.util.Comparator.reverseOrder()));
            if (sorted.size() > RELATED_OPEN_SCAN_MAX) sorted = new ArrayList<>(sorted.subList(0, RELATED_OPEN_SCAN_MAX));
            List<Map<String, Object>> out = new ArrayList<>();
            for (AlertEvent a : sorted) {
                if (!all) {
                    Set<Long> teams = new HashSet<>(inv);
                    if (a.getTeamId() != null) teams.add(a.getTeamId());
                    if (!AlertOwnership.ownedByAny(teams, v)) continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", a.getId());
                m.put("alert_type", a.getAlertType());
                m.put("alert_level", a.getAlertLevel());
                m.put("created_at", a.getCreatedAt());
                m.put("acknowledged", Boolean.TRUE.equals(a.getAcknowledged()));
                out.add(m);
                if (out.size() >= RELATED_OPEN_MAX) break;
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("Aynı anahtardaki açık alarmlar okunamadı (#{}): {}", ev.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * E2/E3: sayfa bütünlüğü alarm detayının ek alanları — {@code page_issues} (+ {@code page_issues_total}) ve
     * {@code confirm_info}. Bulgu 6 (2026-11-13): bağlamda en çok 10 kaynak satırı tutulur; TOPLAM sorun sayısı ayrıca döner
     * ki arayüz "+N kaynak daha" diyebilsin (eskiden 60 sorunlu alarmda 10 satır görünüp kalanı hiç anılmıyordu).
     */
    static Map<String, Object> pageAlertDetail(Map<String, Object> ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> pi = pageIssuesFromContext(ctx);
        if (!pi.isEmpty()) {
            out.put("page_issues", pi);
            if (ctx.get("problem_total") instanceof Number n) out.put("page_issues_total", n.intValue());
        }
        Map<String, Object> ci = confirmInfoFromContext(ctx);
        if (!ci.isEmpty()) out.put("confirm_info", ci);
        return out;
    }

    /** E2/E3: alarm bağlam JSON'unu güvenli ayrıştır (bozuk/boş → boş Map). Asla fırlatmaz. */
    static Map<String, Object> parsePageAlertContext(String ctxJson) {
        if (ctxJson == null || ctxJson.isBlank()) return Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(ctxJson, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.debug("Alarm bağlamı ayrıştırılamadı: {}", e.getMessage());
            return Map.of();
        }
    }

    /** E2: bağlamdaki {@code problem_rows} ("tür\\tURL\\tHTTP" satırları) → yapısal liste. Yalnız kaynak satırları. */
    static List<Map<String, Object>> pageIssuesFromContext(Map<String, Object> ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(ctx.get("problem_rows") instanceof String rows) || rows.isBlank()) return out;
        for (String line : rows.split("\n")) {
            if (line.isBlank()) continue;
            if (line.startsWith("…")) { out.add(Map.of("more", line.trim())); continue; }   // "… +N daha"
            String[] p = line.split("\t", -1);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issue_type", p.length > 0 && !p[0].isBlank() ? p[0] : null);
            m.put("resource_url", p.length > 1 && !p[1].isBlank() ? p[1] : null);
            if (p.length > 2 && !p[2].isBlank()) {
                try { m.put("http_status", Integer.parseInt(p[2].trim())); } catch (NumberFormatException ignore) { /* yok */ }
            }
            out.add(m);
        }
        return out;
    }

    /** E3: bağlamdaki teyit/kurtarma ayarları → {confirm_attempts, confirm_interval_ms, recovery_checks, recovery_interval_ms}. */
    static Map<String, Object> confirmInfoFromContext(Map<String, Object> ctx) {
        Map<String, Object> ci = new LinkedHashMap<>();
        for (String[] kv : new String[][]{
                {"monitor_confirm_attempts", "confirm_attempts"}, {"monitor_confirm_interval_ms", "confirm_interval_ms"},
                {"monitor_recovery_checks", "recovery_checks"},    {"monitor_recovery_interval_ms", "recovery_interval_ms"}}) {
            if (ctx.get(kv[0]) instanceof Number n) ci.put(kv[1], n.longValue());
        }
        return ci;
    }

    /**
     * Alarmı YALNIZ takım erişim paylaşımıyla mı okuyor (2026-10-12): tüm uyarıları gören (global / 7/24) değil ve alarmın
     * okuma takımlarından hiçbiri kendi görüş kapsamında değil — {@link #requireAlertReadScope} paylaşım koluyla geçmiş.
     * Bu durumda alarmın KİŞİ verisi (nöbetçi, bildirim alıcıları, push alıcıları) gösterilmez.
     */
    private boolean alertReadOnlyViaGrant(HttpSession session, AlertEvent ev) {
        if (ev == null || seesAllAlerts(session)) return false;
        List<Long> own = SessionScope.viewTeamIds(session);
        if (own == null) return false;
        if (SessionScope.grantViewTeamIds(session).isEmpty()) return false;
        return !AlertOwnership.ownedByAny(alertReadTeamIds(ev), own);
    }

    /** Paylaşımla okunan alarmın bildirim satırı: alıcı adı / adresleri / CC gizli (yalnız adres SAYISI), içerik aynı. */
    private static com.sitemonitor.model.NotificationLog maskRecipientsForGrant(com.sitemonitor.model.NotificationLog n) {
        com.sitemonitor.model.NotificationLog base = com.sitemonitor.service.noc.NocLogRedaction.forViewer(n);
        com.sitemonitor.model.NotificationLog c = new com.sitemonitor.model.NotificationLog();
        org.springframework.beans.BeanUtils.copyProperties(base, c);
        c.setRecipientName(null);
        c.setRecipientEmail(com.sitemonitor.service.noc.NocLogRedaction.recipients(base.getRecipientEmail()));
        c.setCc(com.sitemonitor.service.noc.NocLogRedaction.recipients(base.getCc()));
        // "FAILED: <istisna metni>" alıcı adresi ya da webhook adresi (gizli) taşıyabilir → yalnız durum sınıfı; SKIPPED
        // gerekçeleri sistem metnidir (kişi taşımaz) ve kalır. Gövde (alıcı listeleri içerebilir) paylaşılmaz.
        c.setEmailStatus(statusClass(base.getEmailStatus()));
        c.setWebhookStatus(statusClass(base.getWebhookStatus()));
        c.setMessage(null);
        c.setEmailFrom(null);
        return c;
    }

    /** Durum metninin sınıfı: FAILED / SENT ekleri atılır; SKIPPED gerekçesi (sistem metni) kalır. */
    static String statusClass(String status) {
        if (status == null) return null;
        String s = status.trim();
        if (s.startsWith("FAILED")) return "FAILED";
        if (s.startsWith("SENT")) return "SENT";
        return s;
    }

    /**
     * 7/24 arama kaydının KİŞİSİ (aranan ad, sonuç) yalnız paylaşımla okunan alarm satırında gizlenir (2026-10-12) — arama
     * kayıtları paylaşılmaz ({@code NocCallLogService.canRead}); sayı kalır. Tüm uyarıları gören / kendi kapsamında
     * okuyan kullanıcıda dokunulmaz.
     */
    private void maskGrantOnlyNocCalls(List<AlertEvent> events, HttpSession session) {
        if (events == null || events.isEmpty() || seesAllAlerts(session)) return;
        if (SessionScope.grantViewTeamIds(session).isEmpty()) return;
        List<Long> own = SessionScope.viewTeamIds(session);
        for (AlertEvent ev : events) {
            Set<Long> read = new HashSet<>();
            if (ev.getTeamId() != null) read.add(ev.getTeamId());
            if (ev.getSyTeamId() != null) read.add(ev.getSyTeamId());
            if (ev.getUgTeamId() != null) read.add(ev.getUgTeamId());
            if (own == null || !AlertOwnership.ownedByAny(read, own)) {
                ev.setNocLastCall(null);
                // Bilgilendirilen eskalasyon kişileri (ad / e-posta / rol) KİŞİ verisidir — paylaşımla gösterilmez
                // (2026-10-22, hata avı ALERTS-17). Varlık bağlamdan kopuk (open-in-view kapalı, uç işlem dışı): değişiklik
                // kaydedilmez, yalnız bu yanıtı etkiler.
                ev.setNotifiedContacts(null);
            }
        }
    }

    /**
     * Tek alarmın yanıtı (sahiplen / çöz) için {@link #maskGrantOnlyNocCalls} karşılığı (2026-10-22, hata avı ALERTS-17):
     * erişim paylaşımında EXECUTE düzeyi olan kişi alarmı sahiplenip çözebilir; yanıttaki varlık bilgilendirilen kişileri
     * ve son 7/24 aramasını taşımaz. Maskeleme bir KOPYADA yapılır (A1, son inceleme 2026-10-22): {@code resolve}'un döndürdüğü
     * örnek çözüm bildirimine zaman uyumsuz verilmişti ve orada {@code alertEventRepo.save} ile kaydedilebiliyordu — aynı
     * örneği maskelemek {@code notified_contacts}'ı veritabanında herkes için NULL yazıyordu (push teslimatı yolundaki gibi).
     */
    private AlertEvent maskGrantOnlyPeople(AlertEvent ev, HttpSession session) {
        if (ev == null || !alertReadOnlyViaGrant(session, ev)) return ev;
        AlertEvent c = new AlertEvent();
        org.springframework.beans.BeanUtils.copyProperties(ev, c);
        c.setNotifiedContacts(null);
        c.setNocLastCall(null);
        return c;
    }

    @GetMapping("/alerts/{id}/notifications")
    public ResponseEntity<Map<String, Object>> getAlertNotifications(
            @PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        requireAlertReadScope(session, id);   // takım kapsamı (IDOR engeli); 7/24 operatörü tümü (okuma)
        // 7/24 (NOC) satırları alarmı gören HERKESE açık — gövde/alıcı daima MASKELİ biçimde döner (arama listesi
        // telefonları ve 7/24 grup adresleri takım üyesine, kapsamlı yöneticiye, denetçiye sızmasın; 2026-09-27).
        // Yalnız paylaşımla okunan alarmda alıcı kişi / adresleri de gizli (2026-10-12) — durum ve içerik görünür
        boolean viaGrant = alertReadOnlyViaGrant(session, alertEventRepo.findById(id).orElse(null));
        return ok(Map.of("data", notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(id).stream()
                .map(viaGrant ? AdminController::maskRecipientsForGrant : com.sitemonitor.service.noc.NocLogRedaction::forViewer)
                .toList()));
    }

    /**
     * Alarm modalının kanal-ayrımlı "Webhook" bölümü: olayın kişi-push teslimatları.
     * E-posta satırlarıyla (üstteki uç) AYNI yetki kapısı — alerts.read + takım kapsamı.
     */
    @GetMapping("/alerts/{id}/push-deliveries")
    public ResponseEntity<Map<String, Object>> getAlertPushDeliveries(
            @PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        requireAlertReadScope(session, id);   // takım kapsamı (IDOR engeli); 7/24 operatörü tümü (okuma)
        List<com.sitemonitor.model.UserPushDelivery> rows = userPushDeliveryRepo.findByAlertEventIdOrderByIdAsc(id);
        if (!alertReadOnlyViaGrant(session, alertEventRepo.findById(id).orElse(null))) return ok(Map.of("data", rows));
        // Yalnız paylaşımla okunan alarm (2026-10-12): push alıcısının kimliği gizli — kopya, kayıt değişmez
        List<com.sitemonitor.model.UserPushDelivery> masked = new ArrayList<>();
        for (com.sitemonitor.model.UserPushDelivery d : rows) {
            com.sitemonitor.model.UserPushDelivery c = new com.sitemonitor.model.UserPushDelivery();
            org.springframework.beans.BeanUtils.copyProperties(d, c);
            // Sistem karar satırı ("-": fırtına / takım yok / kanal kapalı …) kişi değildir — işareti KORUNUR (2026-10-22,
            // hata avı ALERTS-18 / K4): her satırın adı silinince istemci N alıcıyı "1 kişi", karar satırını kişi sayıyordu.
            // Gerçek kişi satırları null kalır; istemci her null satırı bir gizli alıcı sayar.
            boolean systemRow = PUSH_SYSTEM_USER.equals(d.getUsername());
            c.setUsername(systemRow ? PUSH_SYSTEM_USER : null);
            c.setDisplayName(systemRow ? d.getDisplayName() : null);
            c.setSamePersonUsername(null);   // aynı kişinin öbür hesabı da kişi bilgisidir
            c.setError(c.getError() == null ? null : "FAILED");   // ağ geçidi metni kişi / adres taşıyabilir
            c.setRawResponse(null);
            c.setNotificationId(null);
            masked.add(c);
        }
        return ok(Map.of("data", masked));
    }

    /**
     * Fırtına push'u ↔ alarm bağı (2026-10-04) — isteğe bağlı: dilimli test bağlamında yokken uç boş bölüm döner.
     * Alan enjeksiyonu: {@code @RequiredArgsConstructor} imzası değişmez.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.StormPushCoverageService stormPushCoverage;

    /**
     * Alarm detayının "Fırtına push'u" bölümü (2026-10-04, kullanıcı isteği): bu alarmı KAPSAYAN toplu fırtına push'ları
     * (açılış / günlük tekrar / çözüm), ne zaman kime iletildiği (alıcı satırları push bölümüyle aynı alanlar), kayıt
     * öncesi bildirimler için tahmin ({@code inferred}) ve fırtınaya devredilmiş ama henüz duyurulmamış açık fırtına
     * ({@code pending}). Kapı push bölümüyle AYNI: {@code alerts.read} + takım kapsamı (7/24 operatörü okur).
     */
    @GetMapping("/alerts/{id}/storm-push")
    public ResponseEntity<Map<String, Object>> getAlertStormPush(@PathVariable Long id, HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        requireAlertReadScope(session, id);   // takım kapsamı (IDOR engeli); 7/24 operatörü tümü (okuma)
        AlertEvent ev = alertEventRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found: " + id));
        if (stormPushCoverage == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("alert_id", id); empty.put("push_individual", false); empty.put("handed_over", false);
            empty.put("items", List.of()); empty.put("pending", List.of()); empty.put("storms", List.of());
            return ok(Map.of("data", empty));
        }
        // Olayda takım damgası yoksa (sertifika alarmı) push takımı envanterin SY takımıdır — yalnız tahmin için.
        Long fallbackTeam = ev.getTeamId() != null || ev.getDomain() == null ? null
                : inventoryRepo.findByDomain(ev.getDomain()).map(com.sitemonitor.model.CertificateInventory::getTeamId).orElse(null);
        Map<String, Object> detail = stormPushCoverage.alarmDetail(ev, fallbackTeam);
        // Yalnız paylaşımla okunan alarm (2026-10-12): push alıcılarının kimliği gizli (yapı her çağrıda taze kurulur)
        if (alertReadOnlyViaGrant(session, ev)) scrubPushPeople(detail, 0);
        return ok(Map.of("data", detail));
    }

    /** Yapıdaki push alıcısı kimliklerini ({@code username} / {@code display_name}) boşaltır — derinlik sınırlı. */
    @SuppressWarnings("unchecked")
    private static void scrubPushPeople(Object node, int depth) {
        if (node == null || depth > 8) return;
        if (node instanceof Map<?, ?> m) {
            Map<String, Object> mm = (Map<String, Object>) m;
            try {
                if (mm.containsKey("username")) mm.put("username", null);
                if (mm.containsKey("display_name")) mm.put("display_name", null);
            } catch (UnsupportedOperationException immutable) {
                // değiştirilemez ara yapı (Map.of) kişi taşımaz — atlanır
            }
            for (Object v : mm.values()) scrubPushPeople(v, depth + 1);
        } else if (node instanceof java.util.Collection<?> c) {
            for (Object v : c) scrubPushPeople(v, depth + 1);
        }
    }

    // ── Alarm takım kapsamı (IDOR engeli) ─────────────────────────────────────
    /**
     * OKUMA kapsamının takımları — liste sorgusuyla ({@code AlertEventRepository.ALERT_LIST_FIND}) AYNI kural: damgalı
     * teamId + alan adı → envanter (SY teamId + UG ugTeamId); sertifika alarmında teamId NULL olduğundan envanter şart.
     * Listede görünen satır açılabilmeli; bu yüzden okuma uçları bunu, EYLEM uçları {@link #alertOwnerTeamIds}'i kullanır.
     */
    private Set<Long> alertReadTeamIds(AlertEvent ev) {
        Set<Long> ids = new HashSet<>();
        if (ev.getTeamId() != null) ids.add(ev.getTeamId());
        if (ev.getDomain() != null) {
            inventoryRepo.findByDomain(ev.getDomain()).ifPresent(inv -> {
                if (inv.getTeamId()   != null) ids.add(inv.getTeamId());
                if (inv.getUgTeamId() != null) ids.add(inv.getUgTeamId());
            });
        }
        return ids;
    }

    /**
     * EYLEM kapsamının (sahiplen / çöz / tekrar bildir / alıcı önizlemesi / toplu işlem) takımları — alarmın SAHİBİ
     * takımları (2026-10-09, {@link AlertOwnership}): bağımsız izleme alarmında YALNIZ damgalı takım; envanter gibi
     * yönlenen alarmda (sertifika, ACCESSIBILITY, envanter türevi Port/DNS) damga + envanter SY/UG. Eskiden okuma kuralı
     * kullanılıyordu: host'un sertifikasını envanterde tutan A takımı, B'nin aynı host'taki bağımsız Ping alarmını
     * çözebiliyor (B'ye yanlış "çözüldü" postası) ve B'nin alıcılarını önizleyebiliyordu.
     */
    private Set<Long> alertOwnerTeamIds(AlertEvent ev) {
        return AlertOwnership.ownerTeamIds(ev, inventoryRepo);
    }

    /** EYLEM kapısı: global viewer (admin/AUDIT) tümünü; aksi halde alarmın SAHİBİ takım(lar)ından biri çağıranın
     *  görüntüleme kapsamında olmalı (yoksa 403). Global olmayanda alarmı yükler. */
    private void requireAlertScope(HttpSession session, Long id) {
        requireAlertScope(session, id, true);
    }

    /**
     * Yeniden bildir ve alıcı önizlemesi (2026-10-12): {@link #requireAlertScope} ile aynı kural, erişim paylaşımı
     * kolu OLMADAN. Paylaşım alan kişi alarmı sahiplenip çözebilir ama paylaşan takımın alıcılarını göremez ve onlara
     * bildirim göndertemez — bildirimler ve alıcı listeleri (eskalasyon kişileri, bildirim grubu üyeleri, nöbetçi)
     * paylaşan takımın yönetim verisidir.
     */
    private void requireAlertNotifyScope(HttpSession session, Long id) {
        requireAlertScope(session, id, false);
    }

    private void requireAlertScope(HttpSession session, Long id, boolean allowGrant) {
        if (SessionScope.isGlobalViewer(session)) return;
        List<Long> v = SessionScope.viewTeamIds(session);
        AlertEvent ev = alertEventRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found: " + id));
        if (AlertOwnership.ownedByAny(alertOwnerTeamIds(ev), v)) return;
        // Takım erişim paylaşımı EXECUTE+ (2026-10-12): paylaşan takımın alarmında sahiplen / çöz
        if (AlertOwnership.ownedByAny(alertOwnerTeamIds(ev), SessionScope.grantExecuteTeamIds(session))) {
            if (allowGrant) return;
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu alarma takım erişim paylaşımıyla erişiyorsunuz — yeniden bildirim ve alıcı listesi yalnız alarmın sahibi takıma açık",
                    "You reach this alert through team access sharing — re-notifying and the recipient list are open only to the owning team"));
        }
        if (v != null && !AlertOwnership.routesLikeInventory(ev)
                && AlertOwnership.ownedByAny(alertReadTeamIds(ev), v)) {
            // Görüyor (host'un envanteri onun takımında) ama alarm başka takımın bağımsız izlemesine ait.
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu alarm başka bir takımın bağımsız izlemesine ait — sahiplenme, çözme ve yeniden bildirme yalnız o takıma açık",
                    "This alert belongs to another team's standalone monitor — only that team can acknowledge, resolve or re-notify it"));
        }
        throw new SecurityException("Bu alarm sizin takım(lar)ınıza ait değil");
    }

    /**
     * Alarm satırına izleme referansı (2026-11-19, kullanıcı isteği: Alarm Geçmişi'nde izleme adı + "İzlemeyi aç"):
     * {@code monitor_ref = {name, type, tab, monitor_id?}} — Olaylar ekranıyla AYNI takım duyarlı seçim
     * ({@code MonitorRefResolver.pick}). Ad her çözülen satırda; {@code monitor_id} yalnız izleyici izleme okuma iznine
     * ({@code monitoring.read/view}) sahip ve izlemenin TAKIMINI okuyabiliyorsa ({@code SessionScope.canViewMonitoring}) —
     * aksi halde bağlantı açılamayan bir sayfaya götürürdü (Olaylar'ın "başka ekibin olayında iç kimlik yok" kuralı).
     * Sertifika / Erişilebilirlik ve çözülemeyen (silinmiş izleme) satırda alan yazılmaz. Sayfa başına sabit sorgu (aile
     * başına ⌈n/500⌉ dar okuma); hata listeyi düşürmez (alan yazılmaz, DEBUG).
     */
    private Map<Long, com.sitemonitor.service.MonitorRefResolver.Pick> decorateMonitorRefs(List<AlertEvent> events, HttpSession session) {
        if (events == null || events.isEmpty()) return null;
        for (AlertEvent ev : events) ev.setMonitorRef(null);   // önceki bir görüntüleyicinin değeri aynı nesnede kalmasın
        if (monitorRefs == null) return null;
        Map<String, Set<Long>> invTeams = new HashMap<>();
        for (AlertEvent ev : events) {
            if (ev.getDomain() == null) continue;
            Set<Long> s = invTeams.computeIfAbsent(ev.getDomain(), k -> new HashSet<>());
            if (ev.getSyTeamId() != null) s.add(ev.getSyTeamId());
            if (ev.getUgTeamId() != null) s.add(ev.getUgTeamId());
        }
        Map<Long, com.sitemonitor.service.MonitorRefResolver.Pick> picks;
        try {
            picks = monitorRefs.pick(events, d -> invTeams.getOrDefault(d, Set.of()));
        } catch (RuntimeException ex) {
            log.debug("Alarm satırları izlemeye çözülemedi: {}", ex.toString());
            return null;
        }
        if (picks == null) return null;
        boolean monitoringRead = permissionService.allows(session, "monitoring.read", "view");
        for (AlertEvent ev : events) {
            Map<String, Object> ref = monitorRefMap(picks.get(ev.getId()), session, monitoringRead);
            if (ref != null) ev.setMonitorRef(ref);
        }
        return picks;
    }

    /**
     * {@link #decorateMonitorRefs} ve {@link #alertTypeSummary} ORTAK biçimi; izlemeye çözülmeyen seçim → null. Seçilen
     * izleme izleyicinin OKUYAMADIĞI bir takımdaysa (damgasız alarmda ilk aday, bağlamdaki izleme sonradan başka takıma
     * taşınmış) ya da TAKIMSIZSA (yalnız kurum geneli görenler okur — liste uçları gibi) referans hiç yazılmaz — başka
     * takımın izleme adı sızmaz; satır yalnız alan adıyla görünür. Seçim belirsizse (birden çok adaydan "ilk aday") da
     * yazılmaz — yanlış izlemeyi adlandırıp ona bağlantı vermesin (2026-11-19, yayın sonrası düzeltme).
     */
    private static Map<String, Object> monitorRefMap(com.sitemonitor.service.MonitorRefResolver.Pick p, HttpSession session,
                                                     boolean monitoringRead) {
        if (p == null || p.monitorId() == null || "cert".equals(p.family()) || !p.certain()) return null;
        if (!SessionScope.canViewMonitoring(session, p.teamId())) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.name());
        m.put("type", p.family());
        m.put("tab", p.tab());
        if (monitoringRead) m.put("monitor_id", p.monitorId());
        return m;
    }

    /** "En çok alarm üreten izlemeler" şeridinin sınırları — tavanlı, istek başına sabit maliyet. */
    static final int TYPE_SUMMARY_MAX_DAYS = 30;
    static final int TYPE_SUMMARY_MAX_LIMIT = 10;

    /**
     * Alarmlar görünümü özetinin kısa ömürlü belleği (her açık görünüm dakikada bir + alarm değişince yoklar). Anahtar
     * sonucu TAM belirler: alarm kapsamı + izleme okuma kapsamı ({@code monitor_ref} kapısı) + izin + tipler + gün + sınır.
     * {@code ≤ 0} → kapalı (elle kurulan testler). Pod yeniden başlayınca boş.
     */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.alerts.type-summary-cache-ms:15000}")
    private long typeSummaryCacheMs;
    private com.sitemonitor.util.TtlMemo<Map<String, Object>> typeSummaryMemo = new com.sitemonitor.util.TtlMemo<>(512);
    /** {@code fresh=true} (Yenile, alarm değişti) belleği en çok bu sıklıkla atlar — kardeş özetlerle aynı (Olaylar, Pano). */
    static final long TYPE_SUMMARY_FRESH_MIN_MS = 5_000L;

    /**
     * İzleme sayfasının Alarmlar görünümü özeti (2026-11-19, kullanıcı isteği: "izleme sayfası üzerinden o izleme tipinden
     * açılmış alarmlara hızlıca erişmek"): verilen alarm tiplerinde (sayfanın türü) görüş kapsamındaki AÇIK alarmların
     * seviye kırılımı ({@code level_counts}, liste ucuyla aynı anahtarlar) + sahiplenilmemiş + uzun süredir açık sayısı, ve
     * son {@code days} günde açılan alarmlara göre EN ÇOK alarm üreten {@code limit} izleme. Kapı ve takım kapsamı
     * {@link #listAlerts} ile AYNI (alerts.read + damgalı takım ya da envanter SY/UG; 7/24 operatörü ve global görüntüleyici
     * tümü). İzleme adı takım duyarlı çözülür; aynı izlemeye düşen gruplar (takım taşıması sonrası eski damga) birleşir.
     * Sabit sorgu: iki sayım + bir gruplu sorgu (en çok {@code limit × 3} grup) + temsil satırları + envanter + adaylar.
     */
    @GetMapping("/alerts/type-summary")
    public ResponseEntity<Map<String, Object>> alertTypeSummary(
            @RequestParam(required = false) String alertTypes,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "5") int limit,
            @RequestParam(defaultValue = "false") boolean fresh,
            HttpSession session) {
        requirePerm(session, "alerts.read", "view");
        List<String> types = parseAlertTypes(alertTypes);
        if (types.isEmpty()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("alertTypes",
                    com.sitemonitor.util.Msg.t("En az bir geçerli alarm tipi gerekli.", "At least one valid alert type is required."));
        }
        int d = Math.max(1, Math.min(days, TYPE_SUMMARY_MAX_DAYS));
        int lim = Math.max(1, Math.min(limit, TYPE_SUMMARY_MAX_LIMIT));
        boolean allAlerts = seesAllAlerts(session);
        String key = com.sitemonitor.util.TtlMemo.scopeKey(allAlerts, allAlerts ? null : SessionScope.viewTeamIdsWithGrants(session))
                + "|" + TodayPanelController.monitoringScopeKey(session)
                + "|" + permissionService.allows(session, "monitoring.read", "view")
                + "|" + String.join(",", new java.util.TreeSet<>(types)) + "|" + d + "|" + lim;
        // Zarf: {success, data:{alert_types, open, top}} — istemci `res.data`'yı okur (monitorAlarmsModel.summaryFrom)
        Map<String, Object> resp = new LinkedHashMap<>();
        // `fresh` belleği ATLAMAZ, ömrü 5 sn'ye indirir: art arda Yenile tıklaması her seferinde gruplu sorgu koşturmasın
        // (2026-11-19, yayın sonrası düzeltme). İzleme adları okunamadıysa sonuç saklanmaz (bir sonraki yoklama yeniden dener).
        long ttl = fresh ? Math.min(typeSummaryCacheMs, TYPE_SUMMARY_FRESH_MIN_MS) : typeSummaryCacheMs;
        resp.put("data", typeSummaryMemo.get(key, ttl, false, () -> computeTypeSummary(types, d, lim, allAlerts, session),
                v -> v.get("top") instanceof Map<?, ?> tp && Boolean.TRUE.equals(tp.get("names_unavailable")) ? 0L : Long.MAX_VALUE));
        return ok(resp);
    }

    private Map<String, Object> computeTypeSummary(List<String> types, int d, int lim, boolean allAlerts, HttpSession session) {
        Instant now = Instant.now();
        String since = ISO.format(now.minus(java.time.Duration.ofDays(d)));

        Map<String, Object> open = new LinkedHashMap<>();
        Map<String, Object> top = new LinkedHashMap<>();
        top.put("days", d);
        top.put("since", since);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alert_types", types);
        body.put("open", open);
        body.put("top", top);

        List<Long> scope = allAlerts ? null : SessionScope.viewTeamIdsWithGrants(session);
        boolean scoped = scope != null;
        if (scoped && scope.isEmpty()) {   // kapsamsız kullanıcı → hiçbir alarm (liste ucuyla aynı)
            open.put("total", 0L);
            open.put("level_counts", Map.of());
            open.put("unacked", 0L);
            open.put("stale", 0L);
            open.put("stale_hours", ALERT_STALE_HOURS);
            top.put("items", List.of());
            return body;
        }
        List<Long> scopeList = scoped ? scope : List.of(-1L);

        Map<String, Long> levelCounts = new LinkedHashMap<>();
        long total = 0L, unacked = 0L;
        for (Object[] row : alertEventRepo.countFacets(Boolean.FALSE, null, null, null, null, null, null, null,
                true, types, null, null, scoped, scopeList)) {
            long n = row[2] instanceof Number num ? num.longValue() : 0L;
            levelCounts.merge(String.valueOf(row[0]), n, Long::sum);
            total += n;
            if (!Boolean.TRUE.equals(row[1])) unacked += n;
        }
        String staleBefore = ISO.format(now.minus(java.time.Duration.ofHours(ALERT_STALE_HOURS)));
        long stale = alertEventRepo.countStale(Boolean.FALSE, staleBefore, null, null, true, types, null, null, scoped, scopeList);
        open.put("total", total);
        open.put("level_counts", levelCounts);
        open.put("unacked", unacked);
        open.put("stale", stale);
        open.put("stale_hours", ALERT_STALE_HOURS);

        boolean[] namesFailed = { false };
        top.put("items", topMonitors(types, since, scoped, scopeList, lim, session, namesFailed));
        if (namesFailed[0]) top.put("names_unavailable", true);
        return body;
    }

    /** {@link #alertTypeSummary} şeridi: gruplu sayım → temsil satırı → takım duyarlı izleme adı → birleştir → ilk {@code limit}. */
    private List<Map<String, Object>> topMonitors(List<String> types, String since, boolean scoped, List<Long> scopeList,
                                                  int limit, HttpSession session, boolean[] namesFailed) {
        List<Object[]> groups = alertEventRepo.topDomainsByAlertCount(types, since, scoped, scopeList, PageRequest.of(0, limit * 3));
        if (groups.isEmpty()) return List.of();
        List<Long> repIds = new ArrayList<>();
        for (Object[] g : groups) if (g[3] instanceof Number n) repIds.add(n.longValue());
        Map<Long, AlertEvent> reps = new HashMap<>();
        for (AlertEvent e : alertEventRepo.findAllById(repIds)) reps.put(e.getId(), e);
        Map<String, Set<Long>> invTeams = new HashMap<>();
        Set<String> domains = new HashSet<>();
        for (AlertEvent e : reps.values()) if (e.getDomain() != null) domains.add(e.getDomain());
        if (!domains.isEmpty()) {
            for (CertificateInventory inv : inventoryRepo.findByDomainIn(domains)) {
                Set<Long> s = invTeams.computeIfAbsent(inv.getDomain(), k -> new HashSet<>());
                if (inv.getTeamId() != null) s.add(inv.getTeamId());
                if (inv.getUgTeamId() != null) s.add(inv.getUgTeamId());
            }
        }
        Map<Long, com.sitemonitor.service.MonitorRefResolver.Pick> picks = null;
        if (monitorRefs != null && !reps.isEmpty()) {
            try {
                picks = monitorRefs.pick(new ArrayList<>(reps.values()), dom -> invTeams.getOrDefault(dom, Set.of()));
            } catch (RuntimeException ex) {
                namesFailed[0] = true;
                log.debug("En çok alarm üreten izlemeler çözülemedi: {}", ex.toString());
            }
        }
        boolean monitoringRead = permissionService.allows(session, "monitoring.read", "view");
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Object[] g : groups) {
            String domain = g[0] == null ? null : String.valueOf(g[0]);
            long count = g[2] instanceof Number n ? n.longValue() : 0L;
            long lastId = g[3] instanceof Number n ? n.longValue() : 0L;
            long openN = g[4] instanceof Number n ? n.longValue() : 0L;
            AlertEvent rep = reps.get(lastId);
            com.sitemonitor.service.MonitorRefResolver.Pick p = picks == null ? null : picks.get(lastId);
            Map<String, Object> ref = monitorRefMap(p, session, monitoringRead);
            String key = ref != null ? p.family() + ":" + p.monitorId() : "d:" + domain;
            Map<String, Object> item = merged.get(key);
            if (item == null) {
                item = new LinkedHashMap<>();
                item.put("domain", domain);
                item.put("count", count);
                item.put("open", openN);
                item.put("last_alert_id", lastId);
                item.put("last_alert_type", rep == null ? null : rep.getAlertType());
                item.put("last_alert_at", rep == null ? null : rep.getCreatedAt());
                if (ref != null) item.put("monitor", ref);
                merged.put(key, item);
            } else {
                item.put("count", ((Number) item.get("count")).longValue() + count);
                item.put("open", ((Number) item.get("open")).longValue() + openN);
                if (lastId > ((Number) item.get("last_alert_id")).longValue()) {
                    item.put("last_alert_id", lastId);
                    item.put("last_alert_type", rep == null ? null : rep.getAlertType());
                    item.put("last_alert_at", rep == null ? null : rep.getCreatedAt());
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> {
            int c = Long.compare(((Number) b.get("count")).longValue(), ((Number) a.get("count")).longValue());
            return c != 0 ? c : Long.compare(((Number) b.get("last_alert_id")).longValue(), ((Number) a.get("last_alert_id")).longValue());
        });
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /**
     * Sayfa satırlarına EYLEM kapsamı bayrağı ({@code act_scope}, 2026-10-09) — arayüz Sahiplen / Çöz / Tekrar bildir'i ve
     * toplu seçimi yalnız sunucunun kabul edeceği satırda çizer (403'e giden düğme yok). {@link #requireAlertScope} ile
     * AYNI kural; envanter takımları {@code enrichAlerts}'in toplu yüklediği SY/UG alanlarından okunur — sorgu atmaz.
     * Global görüntüleyicide yazılmaz (alan yok = kısıt yok); çağıran {@code enrichAlerts}'ten SONRA çağırır.
     */
    private void markActScope(List<AlertEvent> events, HttpSession session) {
        if (events == null || events.isEmpty() || SessionScope.isGlobalViewer(session)) return;
        List<Long> v = SessionScope.viewTeamIds(session);
        List<Long> exec = SessionScope.grantExecuteTeamIds(session);   // erişim paylaşımı EXECUTE+ (2026-10-12)
        List<Long> viewOnly = SessionScope.grantViewTeamIds(session);
        for (AlertEvent ev : events) {
            var owners = AlertOwnership.ownerTeamIds(ev, ev.getSyTeamId(), ev.getUgTeamId());
            boolean own = AlertOwnership.ownedByAny(owners, v);
            boolean viaGrant = !own && AlertOwnership.ownedByAny(owners, exec);
            ev.setActScope(own || viaGrant);
            // Her satırda AÇIKÇA yazılır (önceki bir görüntüleyicinin değeri aynı nesnede kalmasın):
            // yalnız paylaşımla eylem yapılabilen satırda false (yeniden bildir / alıcı önizlemesi yok), diğerinde alan yok;
            ev.setNotifyScope(viaGrant ? Boolean.FALSE : null);
            // paylaşımla yalnız GÖRÜLEN alarm: arayüz "başka takımın bağımsız izlemesi" değil "yalnız görüntüleme" der
            ev.setActBlock(!own && !viaGrant && AlertOwnership.ownedByAny(owners, viewOnly) ? "shared_view" : null);
        }
    }

    /**
     * 7/24 arama kaydı (2026-09-27): uyarı listesini/detayını TÜM takımlar için görebilen — global görücü (admin/AUDIT)
     * ya da 7/24 operatörü ({@code noc_calls.write}; kapsamlı müdür değil). Yalnız OKUMA uçları kullanır.
     */
    private boolean seesAllAlerts(HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return true;
        return nocCallLog != null && nocCallLog.seesAllAlerts(session);
    }

    /**
     * OKUMA kapısı — 7/24 operatörü ve global görüntüleyici tümünü görür; diğerleri liste sorgusuyla aynı kuralla
     * ({@link #alertReadTeamIds}). Yazma eylemleri {@link #requireAlertScope}'ta (sahip takım kuralı) kalır.
     */
    private void requireAlertReadScope(HttpSession session, Long id) {
        if (seesAllAlerts(session)) return;
        List<Long> v = SessionScope.viewTeamIdsWithGrants(session);   // + erişim paylaşımı (2026-10-12)
        AlertEvent ev = alertEventRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found: " + id));
        if (AlertOwnership.ownedByAny(alertReadTeamIds(ev), v)) return;
        throw new SecurityException("Bu alarm sizin takım(lar)ınıza ait değil");
    }

    /** requireAlertScope'un fırlatmayan sürümü — toplu işlemde kapsam-dışı/eksik id'yi atlamak için (sahip takım kuralı). */
    private boolean isAlertInScope(HttpSession session, Long id, boolean allowGrant) {
        if (SessionScope.isGlobalViewer(session)) return true;
        List<Long> v = SessionScope.viewTeamIds(session);
        if (v == null) return false;
        AlertEvent ev = alertEventRepo.findById(id).orElse(null);
        if (ev == null) return false;
        var owners = alertOwnerTeamIds(ev);
        return AlertOwnership.ownedByAny(owners, v)
                || (allowGrant && AlertOwnership.ownedByAny(owners, SessionScope.grantExecuteTeamIds(session)));   // paylaşım (2026-10-12)
    }

    // ── Teams (ADMIN only) ────────────────────────────────────────────────────

    @GetMapping("/teams")
    public ResponseEntity<Map<String, Object>> listTeams(HttpSession session) {
        requirePerm(session, "teams.list", "view");
        var all = userService.listTeams();
        if (isAdminOrAudit(session)) {
            return ok(Map.of("data", all));
        }
        List<Long> scope = viewScope(session);
        var filtered = (scope == null || scope.isEmpty())
                ? List.<com.sitemonitor.model.Team>of()
                : all.stream().filter(t -> scope.contains(t.getId())).toList();
        return ok(Map.of("data", filtered));
    }

    @PostMapping("/teams")
    public ResponseEntity<Map<String, Object>> createTeam(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "teams.lifecycle", "execute");
        // Sessiz saat (2026-10-01): gövdede varsa ÖNCE doğrulanır — hatalı pencere takımı yarım oluşturmasın (400).
        com.sitemonitor.service.QuietHours.Config quietCfg = quietConfigFrom(body);
        // Haftalık e-posta anahtarları burada OKUNMAZ: yeni takım her zaman ikisi de kapalı doğar
        // (createTeam açıkça false yazar), açma işi takımın kendi üyelerinde.
        Team team = userService.createTeam(
                (String) body.get("name"),
                (String) body.get("email"),
                (String) body.get("description"),
                optUserRef(body.get("leader_id"), session));
        if (body.containsKey("manager_id")) team = userService.updateTeamManager(team.getId(), optUserRef(body.get("manager_id"), session));
        if (quietCfg != null && quietCfg.isSet()) {
            team = userService.updateTeamQuietHours(team.getId(), quietCfg);
            if (teamQuietHours != null) teamQuietHours.invalidate();
        }
        auditService.recordAction("TEAM_CREATE", session, request,
                "TEAM", team.getId().toString(),
                "{\"name\":\"" + team.getName() + "\",\"leaderId\":" + team.getLeaderId() + "}");
        return ok(Map.of("data", team, "message", "Team created"));
    }

    /**
     * Toplu takım işlemi (2026-09-20, kullanıcı bildirimi): {@code ids} + {@code action}
     * (activate | deactivate | set_manager | weekly_reminder_on/off | weekly_availability_on/off). Her takım
     * TEK TEK {@link #applyTeamUpdate} zincirinden geçer (kapsam + izin + TEAM_UPDATE farkı); biri düşerse
     * diğerleri sürer ve sonuç satır satır döner. Ek denetim: bir TEAM_BULK_UPDATE özeti.
     */
    @PostMapping("/teams/bulk")
    public ResponseEntity<Map<String, Object>> bulkTeams(@RequestBody Map<String, Object> body, HttpSession session,
                                                         HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "teams.update", "edit");
        String action = String.valueOf(body.get("action"));
        List<Long> ids = new ArrayList<>();
        if (body.get("ids") instanceof java.util.Collection<?> c) for (Object o : c) { Long v = toLong(o); if (v != null && !ids.contains(v)) ids.add(v); }
        if (ids.isEmpty()) throw new IllegalArgumentException("ids is required");
        if (ids.size() > 200) throw new IllegalArgumentException("En fazla 200 takım");
        Map<String, Object> patch = new LinkedHashMap<>();
        switch (action) {
            case "activate" -> patch.put("active", true);
            case "deactivate" -> patch.put("active", false);
            case "set_manager" -> {
                Object managerRaw = body.get("manager_id");
                Long managerId = managerRaw == null || String.valueOf(managerRaw).isBlank() ? null
                        : UserPublicIds.resolve(userPublicIds, managerRaw, session);   // opak kimlik (2026-10-08)
                if (managerRaw != null && !String.valueOf(managerRaw).isBlank()
                        && (managerId == null || !userRepo.existsById(managerId))) throw new IllegalArgumentException("Manager user not found");
                // Ham referans aktarılır: applyTeamUpdate aynı çözücüden geçirir (global olmayan için sayısal reddedilir)
                patch.put("manager_id", managerId == null ? null : managerRaw);   // null = AD zincirine geri dön
            }
            case "weekly_reminder_on" -> patch.put("weekly_reminder_enabled", true);
            case "weekly_reminder_off" -> patch.put("weekly_reminder_enabled", false);
            case "weekly_availability_on" -> patch.put("weekly_availability_enabled", true);
            case "weekly_availability_off" -> patch.put("weekly_availability_enabled", false);
            default -> throw new IllegalArgumentException("Bilinmeyen işlem: " + action);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int okCount = 0;
        for (Long id : ids) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            try {
                Team tm = applyTeamUpdate(id, patch, session);
                row.put("ok", true); row.put("name", tm.getName());
                okCount++;
            } catch (RuntimeException e) {
                row.put("ok", false); row.put("error", e.getMessage());
            }
            results.add(row);
        }
        auditService.recordAction("TEAM_BULK_UPDATE", session, request, "TEAM", "bulk",
                AuditDetail.of("action", action, "requested", ids.size(), "ok", okCount, "failed", ids.size() - okCount));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", okCount); data.put("failed", ids.size() - okCount); data.put("results", results);
        return ok(Map.of("data", data));
    }

    @PutMapping("/teams/{id}")
    public ResponseEntity<Map<String, Object>> updateTeam(
            @PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        return ok(Map.of("data", applyTeamUpdate(id, body, session)));
    }

    /** PUT /teams/{id} gövdesi — toplu işlem de takım başına BUNU çağırır (aynı kapsam/izin zinciri, aynı denetim). */
    private Team applyTeamUpdate(Long id, Map<String, Object> body, HttpSession session) {
        requireTeamScopedAdmin(session, id);
        requirePerm(session, "teams.update", "edit");
        // ONCEKI durum servis cagrisindan ONCE, ENTITY uzerinden alinir. Eskiden
        // `AuditDiff.diff(null, body)` yaziliyordu: (a) `from` her zaman null oluyordu,
        // (b) entity yerine HAM ISTEK GOVDESI diff'leniyordu — alan adlari snake_case
        // oldugu icin entity alanlariyla eslesmiyor, gonderilmeyen alanlar hic gorunmuyordu.
        Map<String, Object> teamBefore = teamRepo.findById(id)
                .map(t -> AuditDiff.snapshot(t, TEAM_AUDIT_FIELDS))
                .orElseGet(java.util.LinkedHashMap::new);
        // Sessiz saat (2026-10-01): anahtarlar gövdede YOKSA dokunulmaz (toplu işlem, eski istemci). Varsa diğer alanlardan
        // ÖNCE doğrulanır — hatalı pencere 400 döner ve hiçbir alan yarım kaydedilmez. İzin: teams.update (bu uçla aynı).
        com.sitemonitor.service.QuietHours.Config quietCfg = quietConfigFrom(body);
        Team team = userService.updateTeam(id,
                (String) body.get("name"),
                (String) body.get("email"),
                (String) body.get("description"),
                body.get("active") instanceof Boolean ? (Boolean) body.get("active") : null,
                optUserRef(body.get("leader_id"), session),
                bool(body.get("weekly_reminder_enabled")),
                bool(body.get("weekly_availability_enabled")));
        // manager_id: anahtar gövdede VARSA uygulanır (null = temizle). leader_id'den farklı: lider null'da
        // dokunulmaz, müdür ise bilinçli olarak temizlenebilmeli (AD zincirine geri dönmek için).
        if (body.containsKey("manager_id")) team = userService.updateTeamManager(id, optUserRef(body.get("manager_id"), session));
        // Lider TEMİZLEME (2026-10-22, hata avı ADMIN-11): gövdede leader_id anahtarı VAR ve BOŞ → lider kaldırılır. Eskiden
        // null "dokunma" sayılıyordu: form "— Lider Seçin —" ile başarı iletisi veriyor, lider yeniden yüklemede geri geliyordu.
        // Anahtar YOKSA (toplu işlem, eski istemci) lider aynen kalır.
        if (body.containsKey("leader_id") && (body.get("leader_id") == null || String.valueOf(body.get("leader_id")).isBlank())) {
            team = userService.clearTeamLeader(id);
        }
        if (quietCfg != null) {
            team = userService.updateTeamQuietHours(id, quietCfg);
            if (teamQuietHours != null) teamQuietHours.invalidate();
        }
        auditService.recordAction("TEAM_UPDATE", session, "TEAM", id.toString(),
                AuditDetail.of("name", team.getName()),
                AuditDiff.diff(teamBefore, AuditDiff.snapshot(team, TEAM_AUDIT_FIELDS)));
        return team;
    }

    /**
     * Haftalık e-posta anahtarları — TAKIM ÜYELERİNE açık DAR uç. Takımın kendi üyeleri (yalnız kendi
     * takımları için) Cuma hatırlatmasını ve Pazartesi erişilebilirlik raporunu açıp kapatabilir.
     * Neden ayrı uç: {@code teams.update} izni ad/e-posta/aktiflik alanlarını da açar — sıradan üyeye
     * verilemez. Burada gövdeden BAŞKA hiçbir alan okunmaz.
     * Üyelik oturumdaki {@code viewTeamIds}'ten DEĞİL, kullanıcının gerçek üyeliklerinden (app_users)
     * doğrulanır: global görüntüleyici/AUDIT tüm takımları görür ama üyesi değildir.
     */
    @PutMapping("/teams/{id}/weekly-notifications")
    public ResponseEntity<Map<String, Object>> updateTeamWeeklyNotifications(
            @PathVariable Long id, @RequestBody Map<String, Object> body, HttpSession session) {
        requirePerm(session, "teams.weekly_notifications", "edit");
        if (!isAdmin(session) && !isTeamMember(session, id))
            throw new SecurityException("Bu takımın haftalık e-posta ayarlarını değiştiremezsiniz");
        Map<String, Object> wnBefore = teamRepo.findById(id)
                .map(t -> AuditDiff.snapshot(t, TEAM_AUDIT_FIELDS))
                .orElseGet(java.util.LinkedHashMap::new);
        // Kanal şablonu (2026-09-13): liste gönderildiyse temizlenip JSON dizi olarak saklanır; yoksa dokunulmaz
        String channelsJson = null;
        if (body.get("weekly_channels") instanceof java.util.List<?> raw) {
            java.util.List<String> names = new java.util.ArrayList<>();
            for (Object o : raw) { String v = o == null ? "" : o.toString().trim(); if (!v.isEmpty() && !names.contains(v)) names.add(v.length() > 60 ? v.substring(0, 60) : v); if (names.size() >= 20) break; }
            try { channelsJson = names.isEmpty() ? "" : new tools.jackson.databind.ObjectMapper().writeValueAsString(names); } catch (Exception e) { channelsJson = ""; }
        }
        Team team = userService.updateTeamWeeklyNotifications(id,
                bool(body.get("weekly_reminder_enabled")),
                bool(body.get("weekly_availability_enabled")), channelsJson);
        auditService.recordAction("TEAM_WEEKLY_NOTIFICATIONS", session, "TEAM", id.toString(),
                AuditDetail.of("name", team.getName()),
                AuditDiff.diff(wnBefore, AuditDiff.snapshot(team, TEAM_AUDIT_FIELDS)));
        return ok(Map.of("data", team));
    }

    /** Gövdeden boolean okuma — Boolean değilse null ("bu alana dokunma"). */
    private static Boolean bool(Object raw) {
        return raw instanceof Boolean b ? b : null;
    }

    /** Takım gövdesindeki sessiz saat anahtarları (2026-10-01). */
    static final List<String> TEAM_QUIET_KEYS = List.of("quiet_start", "quiet_end", "quiet_days", "quiet_min_level");

    /**
     * Gövdede sessiz saat anahtarı yoksa {@code null} ("dokunma"); varsa doğrulanmış/normalize ayar
     * ({@link com.sitemonitor.service.QuietHours#normalize} — hata 400, mesaj arayüz dilinde). Başlangıç ve bitiş boş = kaldır.
     */
    static com.sitemonitor.service.QuietHours.Config quietConfigFrom(Map<String, Object> body) {
        if (body == null || TEAM_QUIET_KEYS.stream().noneMatch(body::containsKey)) return null;
        Object s = body.get("quiet_start"), e = body.get("quiet_end"), lvl = body.get("quiet_min_level");
        return com.sitemonitor.service.QuietHours.normalize(s == null ? null : s.toString(), e == null ? null : e.toString(),
                body.get("quiet_days"), lvl == null ? null : lvl.toString());
    }

    /** Oturumdaki kullanıcı bu takımın GERÇEK üyesi mi (birincil takım veya çoklu üyelik)? */
    private boolean isTeamMember(HttpSession session, Long teamId) {
        Object raw = session.getAttribute("userId");
        Long userId = raw instanceof Number n ? n.longValue() : null;
        if (userId == null || teamId == null) return false;
        return userRepo.findById(userId)
                .map(u -> teamId.equals(u.getTeamId())
                        || (u.getTeamIds() != null && u.getTeamIds().contains(teamId)))
                .orElse(false);
    }

    /** A user's AD photo (JPEG) for avatars; 404 when none. Visible to admins/team-admins. */
    @GetMapping("/users/{id}/photo")
    public ResponseEntity<byte[]> userPhoto(@PathVariable("id") String idRef, HttpSession session) {
        requireAdminOrTeamAdmin(session);
        Long id = UserPublicIds.resolve(userPublicIds, idRef, session);
        if (id == null) return ResponseEntity.notFound().build();
        return userRepo.findById(id)
                // IDOR: takım yöneticisi id deneyerek HERHANGİ takımdaki kullanıcının fotoğrafını
                // çekebiliyordu. Kapsam kuralı listTeamUsers ile aynı: global viewer her kullanıcıyı,
                // kapsamlı rol yalnız görüş kapsamındaki takımların üyelerini görür; dışı 404
                // (403 "kullanıcı var" bilgisini sızdırırdı).
                .filter(u -> isPhotoViewable(session, u))
                .map(u -> AuthController.photoResponse(u.getPhotoBase64()))
                .orElse(ResponseEntity.notFound().build());
    }

    /** Fotoğraf görünürlüğü: global admin/AUDIT → herkes; kapsamlı rol → hedefin herhangi bir
     *  takımı çağıranın {@code viewTeamIds} kapsamındaysa. */
    private boolean isPhotoViewable(HttpSession session, com.sitemonitor.model.AppUser u) {
        if (SessionScope.isGlobalViewer(session)) return true;
        List<Long> scope = SessionScope.viewTeamIds(session);
        if (scope == null || scope.isEmpty()) return false;
        if (u.getTeamId() != null && scope.contains(u.getTeamId())) return true;
        return u.getTeamIds() != null && u.getTeamIds().stream().anyMatch(scope::contains);
    }

    @GetMapping("/teams/{id}/users")
    public ResponseEntity<Map<String, Object>> listTeamUsers(
            @PathVariable Long id, HttpSession session) {
        requirePerm(session, "users.list", "view");
        // Read-only visibility: admin/audit see any team; scoped roles only teams in their view scope.
        if (!isAdminOrAudit(session)) {
            List<Long> scope = viewScope(session);
            if (scope == null || !scope.contains(id)) {
                throw new SecurityException("Cannot view another team's members");
            }
        }
        return ok(Map.of("data", userService.listUsers().stream()
                .filter(u -> id.equals(u.getTeamId())
                        || (u.getTeamIds() != null && u.getTeamIds().contains(id))).toList()));
    }

    /** Takim denetiminde izlenen alanlar — silme anlik goruntusu ve guncelleme diff'i AYNI listeyi kullanir
     *  ki "silinen takimda ne vardi" ile "takimda ne degisti" karsilastirilabilir kalsin. */
    private static final String[] TEAM_AUDIT_FIELDS = {
            "name", "email", "description", "active", "leaderId", "managerId",
            "weeklyReminderEnabled", "weeklyAvailabilityEnabled", "weeklyChannels",
            "quietStart", "quietEnd", "quietDays", "quietMinLevel" };

    // ── Takım sayaçları / etki önizleme / taşıma / üyelik (2026-09-20) ────────────

    /** Takım satırı sayaçları: üye · domain · izleme · açık alarm · kişi · grup (tek geçiş). */
    @GetMapping("/teams/stats")
    public ResponseEntity<Map<String, Object>> teamStats(HttpSession session) {
        requirePerm(session, "teams.list", "view");
        Map<Long, Map<String, Object>> all = teamAdminService.stats();
        if (!isAdminOrAudit(session)) {
            List<Long> scope = viewScope(session);
            all.keySet().retainAll(scope == null ? Set.of() : new HashSet<>(scope));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        all.forEach((k, v) -> out.put(String.valueOf(k), v));
        return ok(Map.of("data", out));
    }

    /** Silme/pasifleştirme ETKİ önizlemesi: bağlı domain/izleme/üye/kişi/grup listesi + açık alarm sayısı. */
    @GetMapping("/teams/{id}/impact")
    public ResponseEntity<Map<String, Object>> teamImpact(@PathVariable Long id, HttpSession session) {
        requireAdmin(session);
        requirePerm(session, "teams.lifecycle", "execute");
        teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        return ok(Map.of("data", teamAdminService.impact(id)));
    }

    /**
     * Bağlı varlıkları hedef takıma taşı (bildirim grubundaki "409 → taşı" deseni). Silme ayrı çağrıdır.
     * F3 (2026-09-28): {@code TeamAdminService.moveAll} envanterin teamId'sini yeniden yazar → sertifika önbellekleri de boşalır.
     */
    @CacheEvict(value = {"cert-latest", "cert-warnings", "cert-stats", "renewal-advice", "card-extras", "domain-team-names"}, allEntries = true)
    @PostMapping("/teams/{id}/move")
    public ResponseEntity<Map<String, Object>> teamMove(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                        HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "teams.lifecycle", "execute");
        Long target = toLong(body.get("target_team_id"));
        if (target == null) throw new IllegalArgumentException("target_team_id is required");
        String fromName = teamRepo.findById(id).map(Team::getName).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        String toName = teamRepo.findById(target).map(Team::getName).orElseThrow(() -> new NoSuchElementException("Team not found: " + target));
        Map<String, Integer> moved = teamAdminService.moveAll(id, target);
        auditService.recordAction("TEAM_MOVE_ASSETS", session, request, "TEAM", id.toString(),
                AuditDetail.of("from", fromName, "to", toName, "to_id", target, "domains", moved.get("domains"),
                        "monitors", moved.get("monitors"), "users", moved.get("users"), "contacts", moved.get("contacts"), "groups", moved.get("groups"),
                        // Takım belgeleri (2026-10-22, ADMIN-1): kanal teknik hata raporları, şablon kütüphanesi, bakım pencereleri
                        "te_channels", moved.get("te_channels"), "te_reports", moved.get("te_reports"),
                        "te_templates", moved.get("te_templates"), "maintenance_windows", moved.get("maintenance_windows"),
                        // Veritabanı sorgu izlemesi bağlantıları ve sorgu şablonları (2026-10-31) — takım belgeleri
                        "dbq_connections", moved.get("dbq_connections"), "dbq_templates", moved.get("dbq_templates")));
        return ok(Map.of("data", moved));
    }

    /** Üye ekle — kullanıcı zaten üyeyse no-op. Kapsam: global admin ya da o takımı yöneten TEAM_ADMIN. */
    @PostMapping("/teams/{id}/members")
    public ResponseEntity<Map<String, Object>> addTeamMember(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                             HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "users.crud", "edit");
        requireTeamManageScope(session, id);
        if (body.get("user_id") == null || String.valueOf(body.get("user_id")).isBlank()) throw new IllegalArgumentException("user_id is required");
        Long userId = userRef(body.get("user_id"), session);   // opak kimlik (2026-10-08)
        AppUser u = userRepo.findById(userId).orElseThrow(() -> new NoSuchElementException("User not found"));
        // ADMIN / AUDIT hesabının takımlarına yalnız GLOBAL yönetici dokunur (2026-10-22, hata avı AUTH-6) — kullanıcı
        // düzenleme ucuyla AYNI kural; bu uç onu atlıyordu (kapsamlı yönetici bir müdür meslektaşını takımdan çıkarıp
        // kapsamını daraltabiliyor, üyelik kilidi de o hesabın AD eşitlemesini donduruyordu).
        requireCanAdministerTarget(session, u);
        java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>(u.getTeamIds() == null ? List.of() : u.getTeamIds());
        if (u.getTeamId() != null) ids.add(u.getTeamId());
        boolean added = ids.add(id);
        if (added) userService.updateUser(userId, null, null, null, null, ids, null, null);
        auditService.recordAction("TEAM_MEMBER_ADD", session, request, "TEAM", id.toString(),
                AuditDetail.of("username", u.getUsername(), "user_id", userId, "changed", added));
        return ok(Map.of("data", Map.of("added", added)));
    }

    /**
     * Üye çıkar. SON takım da çıkarılabilir — kullanıcı TAKIMSIZ kalır (ürün kararı 2026-11-11, kullanıcı
     * isteği: "takımsız kalacak diye uyarı versin ama çıkarılmasını engellemesin"). Arayüz çıkarmadan önce
     * uyarır (engellemez); yanıttaki {@code became_teamless} ile de bilgilendirir. Takımsız (ADMIN dışı)
     * kullanıcı hiçbir bildirim almaz ve kapsamı boşalır — uyarının amacı budur.
     */
    @DeleteMapping("/teams/{id}/members/{userId}")
    public ResponseEntity<Map<String, Object>> removeTeamMember(@PathVariable Long id, @PathVariable("userId") String userRefRaw,
                                                                HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "users.crud", "edit");
        requireTeamManageScope(session, id);
        Long userId = userRef(userRefRaw, session);   // opak kimlik (2026-10-08)
        AppUser u = userRepo.findById(userId).orElseThrow(() -> new NoSuchElementException("User not found"));
        // ADMIN / AUDIT hesabının takımlarına yalnız GLOBAL yönetici dokunur (2026-10-22, hata avı AUTH-6) — kullanıcı
        // düzenleme ucuyla AYNI kural; bu uç onu atlıyordu (kapsamlı yönetici bir müdür meslektaşını takımdan çıkarıp
        // kapsamını daraltabiliyor, üyelik kilidi de o hesabın AD eşitlemesini donduruyordu).
        requireCanAdministerTarget(session, u);
        java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>(u.getTeamIds() == null ? List.of() : u.getTeamIds());
        if (u.getTeamId() != null) ids.add(u.getTeamId());
        boolean removed = ids.remove(id);
        boolean becameTeamless = removed && ids.isEmpty();   // son takım da çıkarılabilir; kullanıcı takımsız kalır (engelleme yok)
        if (removed) userService.updateUser(userId, null, null, null, null, ids, null, null);
        auditService.recordAction("TEAM_MEMBER_REMOVE", session, request, "TEAM", id.toString(),
                AuditDetail.of("username", u.getUsername(), "user_id", userId, "changed", removed, "became_teamless", becameTeamless));
        return ok(Map.of("data", Map.of("removed", removed, "became_teamless", becameTeamless)));
    }

    private void requireTeamManageScope(HttpSession session, Long teamId) {
        if (SessionScope.isGlobalAdmin(session)) return;
        List<Long> manage = SessionScope.manageTeamIds(session);
        if (manage == null || !manage.contains(teamId)) throw new SecurityException("Cannot manage another team's members");
    }

    @DeleteMapping("/teams/{id}")
    public ResponseEntity<Map<String, Object>> deleteTeam(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "teams.lifecycle", "execute");
        // Silmeden ONCE: takim gittikten sonra adi/lideri/uye sayisi hicbir yerde kalmiyordu.
        Map<String, Object> before = teamRepo.findById(id)
                .map(t -> AuditDiff.snapshot(t, TEAM_AUDIT_FIELDS))
                .orElseGet(java.util.LinkedHashMap::new);
        before.put("member_count", userRepo.findByTeamIdOrderByUsernameAsc(id).size());
        // Bağlı kaydı olan takım SİLİNMEZ (2026-09-28): UserService.deleteTeam yalnız aktif envanter / kullanıcı / aktif
        // kişiye bakıyordu; dokuz izleme türü, pasif kişi ve bildirim grupları silinmiş takımın kimliğini göstermeye
        // devam ediyor, alarmları sahipsiz kalıyordu. Arayüz zaten "önce taşı" diyor (etki önizlemesi boş olmalı);
        // sunucu da aynı ölçütü uygular — doğrudan API çağrısı onu atlayamaz.
        Map<String, Object> impact = teamAdminService.impact(id);
        if (impact != null && !impact.isEmpty() && !Boolean.TRUE.equals(impact.get("empty"))) {
            throw new IllegalStateException(com.sitemonitor.util.Msg.t(
                    "Bu takıma bağlı alan adı, izleme, kişi, bildirim grubu, teknik hata raporu kanalı / şablonu, veritabanı"
                            + " bağlantısı / sorgu şablonu ya da süren bakım penceresi var — önce başka bir takıma taşıyın.",
                    "This team still has domains, monitors, people, notification groups, technical error report channels /"
                            + " templates, database connections / query templates or live maintenance windows — move them to"
                            + " another team first."));
        }
        userService.deleteTeam(id);
        if (onCallService != null) onCallService.deleteForTeam(id);
        if (teamGuideRepo != null) {   // takım × aile kılavuzu (İ3 §13) — hata yalnız WARN, yetim kuralı temizler
            try { teamGuideRepo.deleteByTeamId(id); } catch (Exception e) { log.warn("Takım kılavuzları silinemedi (takım {}): {}", id, e.toString()); }
        }
        if (onCallRoutineService != null) onCallRoutineService.deleteForTeam(id);   // kendi try'ı: hata = WARN, yetim kuralı temizler
        if (reminderService != null) reminderService.deleteForTeam(id);   // kendi try'ı: hata = WARN, yetim kuralı temizler
        if (teamDashboardService != null) teamDashboardService.deleteForTeam(id);   // takım panosu (P-A): onaydan sonra, kendi işleminde
        int grantsRemoved = teamAccessGrants != null ? teamAccessGrants.deleteForTeam(id) : 0;   // sahibi ya da alıcısı bu takım
        if (grantsRemoved > 0) auditService.recordAction("TEAM_ACCESS_GRANT_DELETE", session, request, "TEAM", id.toString(),
                com.sitemonitor.service.AuditDetail.of("cascade", "team_delete", "count", grantsRemoved));
        auditService.recordAction("TEAM_DELETE", session, request, "TEAM", id.toString(),
                AuditDiff.snapshotJson(before));
        return ok(Map.of("message", "Team deleted"));
    }

    // ── Users (ADMIN only) ────────────────────────────────────────────────────

    @GetMapping("/users")
    public ResponseEntity<Map<String, Object>> listUsers(HttpSession session) {
        requirePerm(session, "users.list", "view");
        var all = userService.listUsers();
        if (isAdminOrAudit(session)) {
            return ok(Map.of("data", all));
        }
        List<Long> scope = viewScope(session);
        var filtered = (scope == null || scope.isEmpty())
                ? List.<AppUser>of()
                : all.stream().filter(u -> inScope(u, scope)).toList();
        return ok(Map.of("data", filtered));
    }

    /** Admin Users ekranı — filtreli + sayfalı liste (q + systemRole/orgRole/teamId).
     *  Düz /users (dropdown/kontak kaynağı) bozulmasın diye AYRI uç. */
    @GetMapping("/users/search")
    public ResponseEntity<Map<String, Object>> searchUsers(
            @RequestParam(defaultValue = "0")  int    page,
            @RequestParam(defaultValue = "20") int    size,
            @RequestParam(required = false)    String q,
            @RequestParam(required = false)    String field,        // all|name|username|email|phone|employee (2026-11-12)
            @RequestParam(required = false)    String systemRole,
            @RequestParam(required = false)    String orgRole,
            @RequestParam(required = false)    Long   teamId,
            @RequestParam(required = false)    Integer dormantDays,
            @RequestParam(defaultValue = "false") boolean neverLoggedIn,
            // Dizin zenginleştirme (2026-11-12): hesap durumu/kaynak, iletişim/OTP, 7/24, çevrimiçi, tarih aralığı, sıralama
            @RequestParam(required = false)    String status,       // active|passive|locked|mustchange
            @RequestParam(required = false)    String source,       // LOCAL|LDAP
            @RequestParam(required = false)    String hasPhone,     // yes|no
            @RequestParam(required = false)    String hasEmail,     // yes|no
            // Ad kimlik-benzeri olmasın (OTel sorgu-gizleme kapısı "otp" içeren adı kimlik sanar); UI yine "OTP uygun"
            @RequestParam(defaultValue = "false") boolean codeLoginReady,  // OTP/kod ile giriş uygun (aktif + kilitsiz + iletişim var)
            @RequestParam(required = false)    String noc,          // yes|no (7/24 ekibi)
            @RequestParam(required = false)    String online,       // yes|no (açık oturum)
            @RequestParam(required = false)    String loginFrom,    // yyyy-MM-dd (son giriş)
            @RequestParam(required = false)    String loginTo,
            @RequestParam(required = false)    String createdFrom,  // yyyy-MM-dd (oluşturulma)
            @RequestParam(required = false)    String createdTo,
            @RequestParam(required = false)    String sort,         // username|lastLogin|created|role|status
            @RequestParam(required = false)    String dir,          // asc|desc
            HttpSession session) {
        requirePerm(session, "users.list", "view");
        size = Math.min(Math.max(size, 1), 200);
        // TEAM_ADMIN yalnız kendi takımını görür → client teamId yok sayılır, kendi takımına sabitlenir.
        // Kapsamlı müdür (ve diğer global olmayan görüntüleyiciler) GÖRÜŞ KAPSAMIYLA arar (2026-10-22, hata avı UIA-2):
        // eskiden o da oturumun birincil takımına sabitleniyordu — yönettiği B takımını süzgeçte seçse de A'nın üyeleri
        // geliyor, birincil takımı yoksa liste boş kalıyordu (/users ise tüm görüş kapsamını veriyordu). Kapsamdaki teamId
        // onurlandırılır; kapsam dışı teamId boş sonuç verir.
        boolean global = isAdminOrAudit(session);
        boolean pinned = !global && isTeamAdmin(session);
        Long effTeamId = global ? teamId : pinned ? teamId(session) : teamId;
        List<Long> scopeTeams = (global || pinned) ? null : viewScope(session);
        boolean emptyScope = pinned ? effTeamId == null
                : !global && (scopeTeams == null || scopeTeams.isEmpty() || (teamId != null && !scopeTeams.contains(teamId)));
        if (emptyScope) {
            return ok(Map.of("data", List.of(), "total", 0L, "page", 0, "total_pages", 0,
                    "active_admin_count", userRepo.countBySystemRoleAndActiveTrue("ADMIN")));
        }
        String qParam = (q == null || q.isBlank()) ? null : "%" + q.trim().toLowerCase() + "%";
        String fieldParam = directorySearchField(field);
        String roleParam    = (systemRole == null || systemRole.isBlank()) ? null : systemRole;
        String orgRoleParam = (orgRole == null || orgRole.isBlank()) ? null : orgRole;
        // Uyuyan hesap süzgeci (2026-09-20): N gündür girmeyen / hiç girmemiş.
        String dormantBefore = dormantDays != null && dormantDays > 0
                ? ISO.format(Instant.now().minus(java.time.Duration.ofDays(dormantDays))) : null;
        // Dizin zenginleştirme parametreleri (2026-11-12)
        String statusParam = directoryStatus(status);
        String sourceParam = directorySource(source);
        int phoneMode  = presenceMode(hasPhone);
        int emailMode  = presenceMode(hasEmail);
        int nocMode    = presenceMode(noc);
        // Kim çevrimiçi — KİŞİ bazında yalnız global görüntüleyiciye (2026-11-13 inceleme): varlık uç noktası bilerek yalnız
        // sayı verir, lastSeenAt / activeSessionId @JsonIgnore; global olmayan izleyicide süzgeç yok sayılır.
        int onlineMode = global ? presenceMode(online) : 0;
        // Koleksiyon nöbetçileri — JPQL boş IN tuzağı: uygulanmıyorsa List.of(-1L) + bayrak.
        boolean scoped = scopeTeams != null;
        List<Long> scopeTeamsArg = scoped ? scopeTeams : List.of(-1L);
        List<Long> nocTeamsArg = (nocMode != 0 && nocOperatorService != null)
                ? sentinelIfEmpty(nocOperatorService.teamIds()) : List.of(-1L);
        Instant now = Instant.now();
        String nowIso = ISO.format(now);
        String onlineThreshold = ISO.format(now.minusSeconds(Math.max(1L, directoryActiveWindowSeconds)));
        // Tarih aralığı İstanbul günü (ekran o saati gösterir); depolama UTC → gün sınırları UTC anına çevrilir, bitiş hariç
        // (2026-11-13 inceleme: UTC gün önekiyle 00:00–03:00 arası girişler önceki güne düşüyordu).
        String loginFromDay  = istanbulDayStartUtc(loginFrom, 0);
        String loginToDay    = istanbulDayStartUtc(loginTo, 1);
        String createdFromDay = istanbulDayStartUtc(createdFrom, 0);
        String createdToDay   = istanbulDayStartUtc(createdTo, 1);

        PageRequest pr = PageRequest.of(page, size, directorySort(sort, dir));
        Page<AppUser> p = userRepo.findDirectory(qParam, fieldParam, roleParam, orgRoleParam, effTeamId,
                scoped, scopeTeamsArg, statusParam, sourceParam, phoneMode, emailMode, codeLoginReady,
                nocMode, nocTeamsArg, onlineMode, onlineThreshold,
                loginFromDay, loginToDay, createdFromDay, createdToDay, dormantBefore, neverLoggedIn, nowIso, pr);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("data", p.getContent());
        resp.put("total", p.getTotalElements());
        resp.put("page", p.getNumber());
        resp.put("total_pages", p.getTotalPages());
        // Sayfalamadan bağımsız "son aktif admin" guard'ı için toplam aktif admin sayısı
        resp.put("active_admin_count", userRepo.countBySystemRoleAndActiveTrue("ADMIN"));
        // Çevrimiçi / 7/24 rozetleri: YALNIZ global admin (sayısal kimlik görüntüleyicisi) — opak kimlikli görüntüleyiciye
        // (AUDIT, kapsamlı müdür) sayısal id listesi sızdırmadan satır rozeti; onlar süzgeci yine kullanabilir (sunucu tarafı).
        if (isAdmin(session)) {
            List<Long> onlineIds = new java.util.ArrayList<>();
            List<Long> nocIds = new java.util.ArrayList<>();
            for (AppUser u : p.getContent()) {
                String sid = u.getActiveSessionId();
                String ls = u.getLastSeenAt();
                if (sid != null && !sid.startsWith("TERMINATED:") && ls != null && ls.compareTo(onlineThreshold) >= 0) onlineIds.add(u.getId());
                if (nocOperatorService != null && nocOperatorService.isOperator(u.getId())) nocIds.add(u.getId());
            }
            resp.put("online_ids", onlineIds);
            resp.put("noc_ids", nocIds);
        }
        return ok(resp);
    }

    // ── Kullanıcılar dizini yardımcıları (2026-11-12) — saf, test edilebilir ──
    private static final java.util.Set<String> DIR_FIELDS = java.util.Set.of("all", "name", "username", "email", "phone", "employee");
    private static final java.util.Set<String> DIR_STATUS = java.util.Set.of("active", "passive", "locked", "mustchange");

    /** Serbest-metin arama alanı — bilinmeyen → 'all' (mevcut davranış). */
    private static String directorySearchField(String field) {
        String f = field == null ? null : field.trim().toLowerCase();
        return f != null && DIR_FIELDS.contains(f) ? f : "all";
    }

    /** Hesap durumu süzgeci — bilinmeyen/boş → null (atla). */
    private static String directoryStatus(String status) {
        String s = status == null ? null : status.trim().toLowerCase();
        return s != null && DIR_STATUS.contains(s) ? s : null;
    }

    /** Kaynak süzgeci — LOCAL|LDAP; bilinmeyen/boş → null. */
    private static String directorySource(String source) {
        if (source == null || source.isBlank()) return null;
        String s = source.trim().toUpperCase();
        return ("LOCAL".equals(s) || "LDAP".equals(s)) ? s : null;
    }

    /** Üçlü kip: yes/1/true → 1 (var/evet/çevrimiçi) · no/0/false → 2 (yok/hayır/çevrimdışı) · diğer → 0 (herhangi). */
    private static int presenceMode(String v) {
        if (v == null) return 0;
        return switch (v.trim().toLowerCase()) {
            case "yes", "1", "true" -> 1;
            case "no", "0", "false" -> 2;
            default -> 0;
        };
    }

    /** Tarih süzgeci GÜN öneki (yyyy-MM-dd) — zaman biçiminden bağımsız; boş/kısa → null. */
    /** İstanbul gününün (yyyy-MM-dd, + {@code plusDays}) başlangıcı UTC metni olarak; geçersiz / boş → null (süzgeç yok). */
    static String istanbulDayStartUtc(String v, int plusDays) {
        if (v == null) return null;
        String d = v.trim();
        if (d.length() < 10) return null;
        try {
            return ISO.format(java.time.LocalDate.parse(d.substring(0, 10)).plusDays(plusDays)
                    .atStartOfDay(java.time.ZoneId.of("Europe/Istanbul")).toInstant());
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** JPQL boş IN tuzağı: boş liste → nöbetçi [-1L]. */
    private static List<Long> sentinelIfEmpty(List<Long> ids) {
        return (ids == null || ids.isEmpty()) ? List.of(-1L) : ids;
    }

    /** Dizin sıralaması — Pageable Sort (sorguda ORDER BY yok); tarih alanlarında NULLS LAST, id ikincil (kararlı sayfalama). */
    private static org.springframework.data.domain.Sort directorySort(String sort, String dir) {
        String key = (sort == null || sort.isBlank()) ? "username" : sort.trim();
        org.springframework.data.domain.Sort.Direction d =
                "desc".equalsIgnoreCase(dir) ? org.springframework.data.domain.Sort.Direction.DESC
                                             : org.springframework.data.domain.Sort.Direction.ASC;
        org.springframework.data.domain.Sort.Order primary = switch (key) {
            case "lastLogin" -> new org.springframework.data.domain.Sort.Order(d, "lastLoginAt").nullsLast();
            case "created"   -> new org.springframework.data.domain.Sort.Order(d, "createdAt").nullsLast();
            case "role"      -> new org.springframework.data.domain.Sort.Order(d, "systemRole");
            case "status"    -> new org.springframework.data.domain.Sort.Order(d, "active");
            default          -> new org.springframework.data.domain.Sort.Order(d, "username");
        };
        return org.springframework.data.domain.Sort.by(primary, org.springframework.data.domain.Sort.Order.asc("id"));
    }

    @PostMapping("/users")
    public ResponseEntity<Map<String, Object>> createUser(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "users.crud", "edit");
        String requestedRole = (String) body.get("system_role");
        List<Long> requestedTeams = teamIdsFromBody(body);
        if (!isAdmin(session)) {
            // GLOBAL OLMAYAN her yazar (TEAM_ADMIN VEYA kapsamlı müdür) yalnız USER/TEAM_ADMIN
            // tohumlar; ADMIN/AUDIT asla. Eskiden bu dal yalnız isTeamAdmin() ile kapılıydı: AD-kaynaklı
            // ADMIN (müdür, viewTeamIds dolu) system.global_admin iznini rol olarak taşıdığından
            // isTeamAdmin() false dönüyor, kısıt atlanıyor ve müdür system_role=ADMIN + team_ids=[]
            // ile SINIRSIZ bir yerel admin yaratabiliyordu (kendi seçtiği parolayla).
            requireAssignableRole(requestedRole);
            if (isTeamAdmin(session)) {
                // TEAM_ADMIN: yeni kullanıcı kendi takımına düşer — payload ezemez.
                Long own = teamId(session);
                requestedTeams = own != null ? List.of(own) : List.of();
            } else {
                // Müdür: hedef takımlar YÖNETİM kapsamında olmalı; boşsa kendi takımına düşer.
                if (requestedTeams == null || requestedTeams.isEmpty()) {
                    Long own = teamId(session);
                    requestedTeams = own != null ? List.of(own) : List.of();
                }
                requireTeamsInManageScope(session, requestedTeams);
            }
        }
        AppUser user = userService.createUser(
                (String) body.get("username"),
                (String) body.get("password"),
                (String) body.get("display_name"),
                (String) body.get("email"),
                (String) body.get("employee_id"),
                requestedRole,
                requestedTeams,
                (String) body.get("org_role"));
        // AD-mirrored profil alanları (ad/soyad/ünvan/telefon/departman/seviye/müdürlük/müdür sicili) — kendi işleminde, TAZE
        // satıra (2026-10-23, MP-51: ayrık nesneyi save() ile birleştirmek araya giren değişikliği geri alıyordu)
        AppUser withProfile = userService.applyProfileFieldsAndSave(user.getId(), body, true);
        if (withProfile != null) user = withProfile;
        auditService.recordAction("USER_CREATE", session, request,
                "USER", user.getUsername(),
                "{\"role\":\"" + user.getSystemRole() + "\",\"teamId\":" + user.getTeamId() + "}");
        return ok(Map.of("data", user, "message", "User created"));
    }

    /**
     * Toplu kullanıcı işlemi (2026-09-20): {@code ids} + {@code action} (activate | deactivate | assign_team |
     * set_org_role). Her kullanıcı TEK TEK aynı güvenlik zincirinden geçer (kendini pasifleştirme, son aktif
     * admin, takım kapsamı); biri düşerse diğerleri sürer ve sonuç satır satır döner. Denetim: her kullanıcı için
     * USER_UPDATE (fark) + bir USER_BULK_UPDATE özeti.
     */
    @PostMapping("/users/bulk")
    public ResponseEntity<Map<String, Object>> bulkUsers(@RequestBody Map<String, Object> body, HttpSession session,
                                                         HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "users.crud", "edit");
        String action = String.valueOf(body.get("action"));
        List<Long> ids = new ArrayList<>();
        if (body.get("ids") instanceof java.util.Collection<?> c) for (Object o : c) {
            Long v = UserPublicIds.resolve(userPublicIds, o, session);   // opak kimlik (2026-10-08)
            if (v != null) ids.add(v);
        }
        if (ids.isEmpty()) throw new IllegalArgumentException("ids is required");
        if (ids.size() > 200) throw new IllegalArgumentException("En fazla 200 kullanıcı");
        Map<String, Object> patch = new LinkedHashMap<>();
        switch (action) {
            case "activate" -> patch.put("active", true);
            case "deactivate" -> patch.put("active", false);
            case "assign_team" -> {
                Long teamId = toLong(body.get("team_id"));
                if (teamId == null) throw new IllegalArgumentException("team_id is required");
                patch.put("team_ids", List.of(teamId));
            }
            case "set_org_role" -> {
                Object role = body.get("org_role");
                patch.put("org_role", role == null ? "" : String.valueOf(role));
            }
            default -> throw new IllegalArgumentException("Bilinmeyen işlem: " + action);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int okCount = 0;
        for (Long id : ids) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", UserRef.of(id));   // kullanıcı kimliği: global olmayana opak (UserRefWire)
            try {
                AppUser u = applyUserUpdate(id, patch, session);
                row.put("ok", true); row.put("username", u.getUsername());
                okCount++;
            } catch (RuntimeException e) {
                row.put("ok", false); row.put("error", e.getMessage());
            }
            results.add(row);
        }
        auditService.recordAction("USER_BULK_UPDATE", session, request, "USER", "bulk",
                AuditDetail.of("action", action, "requested", ids.size(), "ok", okCount, "failed", ids.size() - okCount));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", okCount); data.put("failed", ids.size() - okCount); data.put("results", results);
        return ok(Map.of("data", data));
    }

    @PutMapping("/users/{id}")
    public ResponseEntity<Map<String, Object>> updateUser(
            @PathVariable("id") String idRef, @RequestBody Map<String, Object> body, HttpSession session) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        return ok(Map.of("data", applyUserUpdate(id, body, session)));
    }

    /** PUT /users/{id} gövdesi — toplu işlem de kullanıcı başına BUNU çağırır (aynı güvenlik zinciri, aynı denetim). */
    private AppUser applyUserUpdate(Long id, Map<String, Object> body, HttpSession session) {
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        requirePerm(session, "users.crud", "edit");
        requireCanAdministerTarget(session, target);
        final String[] _uf = {"systemRole", "teamId", "teamIds", "active", "orgRole", "displayName", "email", "employeeId", "managerId"};
        java.util.Map<String, Object> _before = AuditDiff.snapshot(target, _uf);
        String requestedRole = (String) body.get("system_role");
        // null = takımlara dokunma (kısmi güncelleme); team_ids veya team_id verilirse (boş dahil) set et.
        List<Long> requestedTeams =
                (body.containsKey("team_ids") || body.containsKey("team_id")) ? teamIdsFromBody(body) : null;
        Long selfId = userIdFromSession(session);
        if (selfId != null && selfId.equals(id)) {
            if (requestedRole != null && !requestedRole.equals(target.getSystemRole())) {
                throw new SecurityException("You cannot change your own role");
            }
            Object activePayload = body.get("active");
            if (activePayload instanceof Boolean && !((Boolean) activePayload)
                    && Boolean.TRUE.equals(target.getActive())) {
                throw new SecurityException("You cannot deactivate yourself");
            }
        }
        {
            String nextRole = requestedRole != null ? requestedRole : target.getSystemRole();
            boolean currentActive = Boolean.TRUE.equals(target.getActive());
            boolean nextActive = body.get("active") instanceof Boolean
                    ? (Boolean) body.get("active") : currentActive;
            guardLastActiveAdmin(target, "ADMIN".equals(nextRole) && nextActive);
        }
        if (!isAdmin(session)) {
            // createUser ile aynı kural: global olmayan yazar ADMIN/AUDIT veremez (müdür dâhil).
            requireAssignableRole(requestedRole);
            // Hedefin ŞU ANKİ üyelikleri (birincil dâhil). Düzenleme formu her kayıtta TÜM takım kümesini gönderir; yalnız
            // EKLENEN / ÇIKARILAN takım denetlenir (2026-10-22, hata avı UIA-1 — "değişmeyen değer yeniden doğrulanmaz"):
            // müdür, yönetim kapsamı dışındaki bir ek takımı olan kullanıcının telefonunu bile kaydedemiyordu (403).
            java.util.LinkedHashSet<Long> currentTeams = new java.util.LinkedHashSet<>(
                    target.getTeamIds() == null ? List.of() : target.getTeamIds());
            if (target.getTeamId() != null) currentTeams.add(target.getTeamId());
            if (isTeamAdmin(session)) {
                // TEAM_ADMIN kullanıcıyı kendi takımı dışına taşıyamaz / çoklu takım atayamaz (yeni takım eklenemez).
                if (requestedTeams != null) {
                    for (Long t : requestedTeams) {
                        if (!t.equals(target.getTeamId()) && !currentTeams.contains(t)) {
                            throw new SecurityException("Team admin cannot transfer users to another team");
                        }
                    }
                }
                requestedTeams = null;   // üyeliği değiştirmesine izin verilmez
            } else if (requestedTeams != null) {
                // Müdür: kullanıcıyı ancak yönettiği takımlar arasında taşır — eklenen ve çıkarılan takımlar kapsamda olmalı.
                List<Long> changedTeams = new ArrayList<>();
                for (Long t : requestedTeams) if (!currentTeams.contains(t)) changedTeams.add(t);
                for (Long t : currentTeams) if (!requestedTeams.contains(t)) changedTeams.add(t);
                requireTeamsInManageScope(session, changedTeams);
            }
            // TAKIM YÖNETİCİSİ YETKİSİ kapsam dışına taşmaz (2026-10-22, hata avı AUTH-5): TEAM_ADMIN'in yönetim kapsamı
            // üyesi ve lideri olduğu TÜM takımlardır — X'in yöneticisi, X + Y üyesi bir kullanıcıyı TEAM_ADMIN yaparak
            // ona Y'yi (kendisinin yönetmediği) yönettirebiliyordu. Yükseltmede ya da TEAM_ADMIN hedefe takım eklenirken
            // hedefin değişiklik SONRASI tüm takımları (+ lideri olduğu takımlar) çağıranın yönetim kapsamında olmalı.
            String nextRole = requestedRole != null ? requestedRole : target.getSystemRole();
            boolean raisesToTeamAdmin = "TEAM_ADMIN".equals(nextRole) && !"TEAM_ADMIN".equals(target.getSystemRole());
            boolean addsTeamToTeamAdmin = "TEAM_ADMIN".equals(nextRole) && requestedTeams != null
                    && requestedTeams.stream().anyMatch(t -> !currentTeams.contains(t));
            if (raisesToTeamAdmin || addsTeamToTeamAdmin) {
                java.util.LinkedHashSet<Long> after = new java.util.LinkedHashSet<>(
                        requestedTeams != null ? requestedTeams : currentTeams);
                for (Team led : teamRepo.findByLeaderId(target.getId())) after.add(led.getId());
                List<Long> manage = SessionScope.manageTeamIds(session);
                for (Long t : after) {
                    if (manage == null || !manage.contains(t)) {
                        log.warn("Team-admin grant outside management scope refused: user={} target={} team={}",
                                actor(session), target.getUsername(), t);
                        throw new SecurityException(com.sitemonitor.util.Msg.t(
                                "Bu kullanıcıya takım yöneticisi yetkisi veremezsiniz: üyesi ya da lideri olduğu takımlardan biri yönetim kapsamınızda değil. Bu yetkiyi o takımları yöneten biri ya da global yönetici verebilir.",
                                "You can't give this user team-admin rights: one of the teams the user belongs to or leads is outside your management scope. Someone who manages those teams, or a global admin, can grant it."));
                    }
                }
            }
        }
        // Boş takım = takımsız; yalnız ADMIN rollü kullanıcı takımsız kalabilir.
        if (requestedTeams != null && requestedTeams.isEmpty()) {
            String effRole = requestedRole != null ? requestedRole : target.getSystemRole();
            if (!"ADMIN".equals(effRole)) {
                throw new IllegalArgumentException("Team is required");
            }
        }
        AppUser user = userService.updateUser(id,
                (String) body.get("display_name"),
                (String) body.get("email"),
                (String) body.get("employee_id"),
                requestedRole,
                requestedTeams,
                body.get("active") instanceof Boolean ? (Boolean) body.get("active") : null,
                (String) body.get("org_role"));
        // AD-mirrored profil alanları (ad/soyad/ünvan/telefon/departman/seviye/müdürlük/müdür sicili). Telefonu yalnız
        // global yönetici yazar (2026-10-22, hata avı AUTH-11): 2 argümanlı yol hep true geçiyordu — kapsamlı yazar OTP kişi
        // doğrulamasında ve 7/24 arama listesinde kullanılan AD telefonunu değiştirebiliyor, formu (telefonu görmediği için
        // boş gönderip) temizleyebiliyordu. Yeni kullanıcı oluşturmada bugünkü gibi true.
        // 2026-10-23 (çok pod Sürüm 2a — MP-51): kendi işleminde, TAZE satıra — updateUser'ın döndürdüğü ayrık nesneyi save()
        // ile birleştirmek arada (başka pod) yazılan yeni oturum kimliğini / pasifleştirmeyi geri yazıyordu.
        AppUser withProfile = userService.applyProfileFieldsAndSave(user.getId(), body, SessionScope.isGlobalAdmin(session));
        if (withProfile != null) user = withProfile;
        auditService.recordAction("USER_UPDATE", session, "USER", id.toString(), user.getUsername(),
                AuditDiff.diff(_before, AuditDiff.snapshot(user, _uf)));
        return user;
    }

    @PostMapping("/users/{id}/auto-reset-password")
    public ResponseEntity<Map<String, Object>> autoResetPassword(
            @PathVariable("id") String idRef, @RequestBody Map<String, String> body,
            HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        requirePerm(session, "users.actions", "execute");
        requireCanAdministerTarget(session, target);   // ADMIN/AUDIT parolasını yalnız global admin sıfırlar
        String adminPwd = body.get("admin_password");
        if (adminPwd == null || adminPwd.isBlank()) {
            throw new IllegalArgumentException("Admin password required");
        }
        String adminUsername = actor(session);

        String tempPwd = userService.adminAutoResetPassword(id, adminUsername, adminPwd);
        // Sıfırlama canlı oturumu ve hatırlanan girişleri BİTİRİR (2026-10-22, hata avı AUTH-10): hesabın ele geçirildiği
        // düşünülüp parola sıfırlandığında davetsiz misafirin açık oturumu (eski mustChangePassword=false özniteliğiyle)
        // çalışmaya devam ediyordu. "Oturumu sonlandır" ile aynı nöbetçi + token silme.
        userService.terminateActiveSession(target.getUsername());
        if (rememberMeService != null) rememberMeService.invalidateAllForUser(target.getUsername());

        // refresh: the auto-reset call may have updated must_change_password etc.
        target = userRepo.findById(id).orElse(target);
        String emailStatus = emailNotificationService.sendPasswordResetEmail(
                target.getEmail(), target.getUsername(), target.getDisplayName(), tempPwd);

        auditService.recordAction("USER_PASSWORD_AUTO_RESET", session, request,
                "USER", id.toString(),
                "{\"email_status\":\"" + emailStatus.replace("\"", "\\\"") + "\"}");

        return ok(Map.of(
                "message", "Temporary password generated and emailed",
                "email_status", emailStatus));
    }

    @PostMapping("/users/{id}/unlock")
    public ResponseEntity<Map<String, Object>> unlockUser(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        requirePerm(session, "users.actions", "execute");
        // Kilit kalkinca kaybolan gercek: NE KADAR kilitliydi, kac denemeden sonra, kalici miydi.
        String detail = AuditDetail.of("username", target.getUsername(),
                "lockout_until_before", target.getLockoutUntil(),
                "failed_blocks_before", target.getFailedBlockCount(),
                "permanent_lock_before", target.getPermanentLock());
        userService.unlockUser(id);
        auditService.recordAction("USER_UNLOCK", session, request, "USER", id.toString(), detail);
        return ok(Map.of("message", "User unlocked"));
    }

    /** Rol-kilidini kaldır → kullanıcının systemRole'ü tekrar AD (LDAP) yönetimine döner. */
    @PostMapping("/users/{id}/role-unlock")
    public ResponseEntity<Map<String, Object>> unlockUserRole(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        // 2026-12-25 (test boşluğu incelemesi): ADMIN / AUDIT hesabının rol / takım / org rol kilidini yalnız global
        // yönetici kaldırır (düzenleme / silme / geçici parolayla aynı kural). Kapsamlı müdür ya da TEAM_ADMIN kilidi
        // kaldırınca sonraki AD girişinde rol eşlemesi elle sabitlenmiş ADMIN rolünü düşürebiliyordu.
        requireCanAdministerTarget(session, target);
        requirePerm(session, "users.crud", "edit");
        // Kilit kalkinca rol AD yonetimine doner; kaybolan gercek SABITLENMIS roldur.
        String detail = AuditDetail.of("username", target.getUsername(),
                "role_before", target.getSystemRole());
        userService.unlockRole(id);
        auditService.recordAction("USER_ROLE_UNLOCK", session, request, "USER", id.toString(), detail);
        return ok(Map.of("message", "User role unlocked"));
    }

    /** Takım kilidini kaldır → kullanıcının takım üyelikleri tekrar AD (LDAP) yönetimine döner (2026-09-18). */
    @PostMapping("/users/{id}/team-unlock")
    public ResponseEntity<Map<String, Object>> unlockUserTeams(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        // 2026-12-25 (test boşluğu incelemesi): ADMIN / AUDIT hesabının rol / takım / org rol kilidini yalnız global
        // yönetici kaldırır (düzenleme / silme / geçici parolayla aynı kural). Kapsamlı müdür ya da TEAM_ADMIN kilidi
        // kaldırınca sonraki AD girişinde rol eşlemesi elle sabitlenmiş ADMIN rolünü düşürebiliyordu.
        requireCanAdministerTarget(session, target);
        requirePerm(session, "users.crud", "edit");
        // Kilit kalkınca takımlar AD yönetimine döner; kaybolan gerçek SABİTLENMİŞ üyelik kümesidir.
        String detail = AuditDetail.of("username", target.getUsername(),
                "team_ids_before", String.valueOf(target.getTeamIds()));
        userService.unlockTeams(id);
        auditService.recordAction("USER_TEAM_UNLOCK", session, request, "USER", id.toString(), detail);
        return ok(Map.of("message", "User teams unlocked"));
    }

    /**
     * LDAP alan kilidini kaldır (2026-09-30, {@link LdapFieldLocks}): alan bir sonraki LDAP girişinde / "AD'den yeniden
     * eşitle"de AD değerine döner. YALNIZ global yönetici (kapsamlı müdür 403) — kilit, müdürün elle yazdığı değeri AD'ye
     * karşı korur; kaldırmak o değeri kaybettirir. Gövde {@code {"field": "<anahtar>"}}; bilinmeyen anahtar 400.
     * Yanıt: taze kullanıcı satırı ({@code locked_field_keys} güncel) + {@code had_lock}.
     */
    @PostMapping("/users/{id}/field-unlock")
    public ResponseEntity<Map<String, Object>> unlockUserField(
            @PathVariable("id") String idRef, @RequestBody(required = false) Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        requireAdmin(session);
        requirePerm(session, "users.crud", "edit");
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        Object raw = body == null ? null : body.get("field");
        String field = raw == null ? null : String.valueOf(raw).trim().toLowerCase(java.util.Locale.ROOT);
        if (!LdapFieldLocks.isValid(field)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Bilinmeyen AD alanı: ", "Unknown AD field: ") + raw);
        }
        boolean had = userService.unlockField(id, field);
        String detail = AuditDetail.of("username", target.getUsername(), "field", field, "had_lock", had);
        auditService.recordAction("USER_FIELD_UNLOCK", session, request, "USER", id.toString(), detail);
        AppUser fresh = userRepo.findById(id).orElse(target);
        return ok(Map.of("data", fresh, "had_lock", had));
    }

    /**
     * Kişinin push susturmasını kaldır (2026-10-04, onaylı öneri 4) — kullanıcı detayı → Bildirimler. Kişi ertelemeyi
     * kendisi kurar; yönetici yalnız etkin susturmayı KALDIRABİLİR (ör. nöbet devrinde susturmayı unutan kişi). Kapı kullanıcı
     * yönetimi kapısı: global yönetici ya da kişinin takımını yöneten kapsamlı yönetici + {@code users.crud/edit}. Diğer
     * tercihler (seviye, aile, dil) kişinindir — burada değiştirilmez. Yanıt: taze kullanıcı satırı + {@code had_snooze}.
     */
    @PostMapping("/users/{id}/push-snooze/clear")
    public ResponseEntity<Map<String, Object>> clearUserPushSnooze(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        requirePerm(session, "users.crud", "edit");
        boolean had = com.sitemonitor.service.UserPushRecipientResolver.snoozeActive(target, java.time.Instant.now());
        String until = target.getPushSnoozeUntil();
        AppUser fresh = userService.savePushSnooze(target, null, null);
        auditService.recordAction("PUSH_SNOOZE_CLEAR", session, request, "USER", id.toString(),
                AuditDetail.of("username", target.getUsername(), "had_snooze", had, "until_before", until == null ? "-" : until));
        return ok(Map.of("data", fresh, "had_snooze", had));
    }

    /** Org-rol kilidini kaldır → kullanıcının org_role'ü tekrar AD (LDAP) yönetimine döner. */
    @PostMapping("/users/{id}/org-role-unlock")
    public ResponseEntity<Map<String, Object>> unlockUserOrgRole(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        // 2026-12-25 (test boşluğu incelemesi): ADMIN / AUDIT hesabının rol / takım / org rol kilidini yalnız global
        // yönetici kaldırır (düzenleme / silme / geçici parolayla aynı kural). Kapsamlı müdür ya da TEAM_ADMIN kilidi
        // kaldırınca sonraki AD girişinde rol eşlemesi elle sabitlenmiş ADMIN rolünü düşürebiliyordu.
        requireCanAdministerTarget(session, target);
        requirePerm(session, "users.crud", "edit");
        String detail = AuditDetail.of("username", target.getUsername(),
                "org_role_before", target.getOrgRole());
        userService.unlockOrgRole(id);
        auditService.recordAction("USER_ORG_ROLE_UNLOCK", session, request, "USER", id.toString(), detail);
        return ok(Map.of("message", "User org role unlocked"));
    }

    @DeleteMapping("/users/{id}")
    public ResponseEntity<Map<String, Object>> deleteUser(
            @PathVariable("id") String idRef, HttpSession session, HttpServletRequest request) {
        Long id = userRef(idRef, session);   // opak kimlik herkesten, sayı yalnız global admin'den (2026-10-08)
        Long selfId = userIdFromSession(session);
        if (selfId != null && selfId.equals(id)) {
            throw new SecurityException("You cannot delete your own account");
        }
        AppUser target = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        requireTeamScopedAdmin(session, target.getTeamId());
        requirePerm(session, "users.crud", "edit");
        requireCanAdministerTarget(session, target);
        guardLastActiveAdmin(target, false);
        // Silmede yok olan durum yazilir: kayit gittikten sonra kimse arayip bulamaz.
        Map<String, Object> snap = new LinkedHashMap<>(AuditDiff.snapshot(target,
                "username", "displayName", "email", "teamId", "systemRole", "orgRole", "active", "authSource"));
        com.sitemonitor.service.UserService.DeleteImpact impact = userService.deleteUser(id);
        // Silme etkisi denetime yazılır (H paketi B5, 2026-11-26 — eskiden servis hesaplıyor, burada atılıyordu): boşaltılan
        // liderlik / müdürlük / ast bağları ve pasife alınan eskalasyon kişileri (B1).
        if (impact != null) {
            snap.put("leaderOfTeams", impact.leaderOfTeams());
            snap.put("managerOfTeams", impact.managerOfTeams());
            snap.put("subordinates", impact.subordinates());
            snap.put("deactivatedContacts", impact.deactivatedContacts().size());
            if (!impact.deactivatedContacts().isEmpty()) {
                List<Long> contactIds = new ArrayList<>();
                for (var c : impact.deactivatedContacts()) contactIds.add(c.id());
                snap.put("deactivatedContactIds", contactIds);
            }
        }
        String detail = AuditDiff.snapshotJson(snap);
        // Silinen kullanıcının oturumu ve hatırlanan girişleri biter (2026-10-22, hata avı AUTH-1 / AUTH-16): token'lar
        // kullanıcı ADIYLA tutulur — aynı ad geri gelirse (LDAP yeniden provizyonu) eski çerez yeni satıra girerdi. Canlı
        // oturum bir sonraki istekte AuthInterceptor'ın silinmiş hesap kapısında kapanır; bu pod'un önbelleği hemen boşalır.
        if (rememberMeService != null) rememberMeService.invalidateAllForUser(target.getUsername());
        userService.forgetUserCaches(target.getUsername());
        int grantsRemoved = teamAccessGrants != null ? teamAccessGrants.deleteForUser(id) : 0;   // bu kişiye verilmiş paylaşımlar
        if (grantsRemoved > 0) auditService.recordAction("TEAM_ACCESS_GRANT_DELETE", session, request, "USER", id.toString(),
                com.sitemonitor.service.AuditDetail.of("cascade", "user_delete", "count", grantsRemoved));
        auditService.recordAction("USER_DELETE", session, request, "USER", id.toString(), detail);
        // Pasife alınan eskalasyon kişileri kendi denetim satırını alır (H paketi B1): kişi geçmişi "neden pasif oldu"yu
        // gösterir. Diff biçimi tekil düzenlemeyle aynı (active true→false, deactivatedReason null→USER_DELETED).
        if (impact != null) {
            for (com.sitemonitor.service.UserService.DeactivatedContact c : impact.deactivatedContacts()) {
                Map<String, Object> before = new LinkedHashMap<>();
                before.put("active", c.wasActive());
                before.put("deactivatedReason", null);
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("active", false);
                after.put("deactivatedReason", EscalationContact.DEACTIVATED_USER_DELETED);
                auditService.recordAction("CONTACT_UPDATE", session, "ESCALATION_CONTACT", String.valueOf(c.id()),
                        c.name(), AuditDiff.diff(before, after));
            }
        }
        return ok(Map.of("message", "User deleted"));
    }

    // ── Certificate Notes ──────────────────────────────────────────────────────

    private static final Set<String> NOTE_CATEGORIES =
            Set.of("NOTE", "DEPLOYMENT", "INCIDENT", "RENEWAL");
    private static final int NOTE_MAX_LENGTH = 5000;
    private static final long NOTE_EDIT_WINDOW_HOURS = 24L;

    /**
     * Notlar. 2026-09-26 (org geneli görünürlük): alan adı envanterde SİLİNMEMİŞ bir kayıtsa ve ayar açıksa,
     * alan adının TÜM silinmemiş notları okunur (yazan takım fark etmeksizin) — kendi takımının silinmiş notları
     * bugünkü gibi görünmeye devam eder. Ayar kapalıyken ya da alan adı envanterde yokken davranış aynıdır.
     */
    @GetMapping("/notes/{domain}")
    public ResponseEntity<Map<String, Object>> getNotes(
            @PathVariable String domain, HttpSession session) {
        requirePerm(session, "notes.read", "view");
        List<CertificateNote> notes;
        if (isAdminOrAudit(session)) {
            notes = noteRepo.findByDomainOrderByCreatedAtDesc(domain);
        } else {
            List<Long> scope = SessionScope.viewTeamIdsWithGrants(session);   // + erişim paylaşımı (2026-10-12)
            CertificateInventory inv = inventoryVisibility == null ? null : inventoryRepo.findByDomain(domain).orElse(null);
            if (inv != null && readableOrgWide(session, inv)) {
                notes = noteRepo.findByDomainOrderByCreatedAtDesc(domain).stream()
                        .filter(n -> n.getDeletedAt() == null
                                || (scope != null && n.getTeamId() != null && scope.contains(n.getTeamId())))
                        .toList();
            } else {
                notes = (scope == null || scope.isEmpty())
                        ? List.of()
                        : noteRepo.findByDomainAndTeamIdInOrderByCreatedAtDesc(domain, scope);
            }
        }
        return ok(Map.of("data", notes));
    }

    /**
     * Not YAZMA kapısı (2026-09-26): alan adı envanterdeyse kaydın SY takımı çağıranın yönetim kapsamında
     * olmalı. Eskiden yalnız rol soruluyordu (admin / takım yöneticisi): bir takımın yöneticisi BAŞKA takımın
     * alan adına not ekleyebiliyor, düzenleyip silebiliyordu — notlar yalnız kendi takımına göründüğü için bu
     * fark edilmiyordu. Org geneli görünürlükle notlar herkese açıldığından bu artık başka takımın kaydına
     * müdahaledir. Envanterde olmayan alan adı: bugünkü davranış (sahibi olmayan kayıt). Global admin muaf.
     */
    private void requireNoteDomainWritable(HttpSession session, String domain) {
        if (isAdmin(session) || domain == null) return;
        CertificateInventory inv = inventoryRepo.findByDomain(domain).orElse(null);
        if (inv != null && !canManageTeamResource(session, inv.getTeamId())) {
            log.warn("Cross-team note write attempt by user={} domain={} resourceTeam={}",
                    actor(session), domain, inv.getTeamId());
            throw new SecurityException("Access denied: this domain belongs to another team");
        }
    }

    @PostMapping("/notes/{domain}")
    public ResponseEntity<Map<String, Object>> addNote(
            @PathVariable String domain,
            @RequestBody Map<String, String> body,
            HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "notes.crud", "edit");
        requireNoteDomainWritable(session, domain);
        String text = body.get("note");
        if (text == null || text.isBlank())
            throw new IllegalArgumentException("Note text cannot be blank");
        if (text.length() > NOTE_MAX_LENGTH)
            throw new IllegalArgumentException("Note exceeds " + NOTE_MAX_LENGTH + " characters");

        String category = body.getOrDefault("category", "NOTE");
        if (!NOTE_CATEGORIES.contains(category))
            throw new IllegalArgumentException("Invalid category: " + category);

        String currentUser = (String) session.getAttribute("username");
        String currentName = (String) session.getAttribute("displayName");
        if (currentName == null || currentName.isBlank()) currentName = currentUser;
        String createdAt = now();

        CertificateNote note = new CertificateNote();
        note.setDomain(domain);
        // Not, alan adının ENVANTER takımıyla damgalanır (2026-10-22, hata avı ADMIN-14 — MonitorNotesController ile aynı):
        // yazarın birincil takımıyla (global yöneticide null) damgalanan not, alan adının takım üyelerine görünmüyordu.
        // Envanterde olmayan alan adı: bugünkü kural.
        Long noteTeam = inventoryRepo.findByDomain(domain).map(CertificateInventory::getTeamId)
                .orElse(isAdmin(session) ? null : teamId(session));
        note.setTeamId(noteTeam);
        note.setAuthorUsername(currentUser);
        note.setAuthorName(currentName);
        note.setNote(text.trim());
        note.setCategory(category);
        note.setCreatedAt(createdAt);
        CertificateNote saved = noteRepo.save(note);

        writeRevision(saved.getId(), 0, "CREATE", text.trim(), category,
                createdAt, currentUser, currentName, null);
        auditService.recordAction("CERT_NOTE_ADD", session, request,
                "CERT_NOTE", String.valueOf(saved.getId()),
                "{\"domain\":\"" + domain + "\",\"category\":\"" + category + "\"}");
        return ok(Map.of("data", saved, "message", "Note added"));
    }

    @PutMapping("/notes/{domain}/{noteId}")
    public ResponseEntity<Map<String, Object>> updateNote(
            @PathVariable String domain, @PathVariable Long noteId,
            @RequestBody Map<String, String> body,
            HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "notes.crud", "edit");
        CertificateNote note = noteRepo.findById(noteId)
                .orElseThrow(() -> new NoSuchElementException("Note not found: " + noteId));
        if (note.getDeletedAt() != null)
            throw new NoSuchElementException("Note has been deleted");
        if (!domain.equals(note.getDomain()))
            throw new IllegalArgumentException("Note does not belong to domain: " + domain);
        requireNoteDomainWritable(session, domain);   // başka takımın alan adındaki not düzenlenmez (2026-09-26)
        if (!isAdmin(session)) checkNoteOwnership(note.getTeamId(), session);

        String currentUser = (String) session.getAttribute("username");
        if (!Objects.equals(currentUser, note.getAuthorUsername()))
            throw new SecurityException("NOT_AUTHOR");

        try {
            Instant created = Instant.from(ISO.parse(note.getCreatedAt()));
            if (Instant.now().minusSeconds(NOTE_EDIT_WINDOW_HOURS * 3600L).isAfter(created))
                throw new IllegalStateException("EDIT_WINDOW_EXPIRED");
        } catch (java.time.format.DateTimeParseException ignored) { /* fallback: allow */ }

        String text = body.get("note");
        if (text == null || text.isBlank())
            throw new IllegalArgumentException("Note text cannot be blank");
        if (text.length() > NOTE_MAX_LENGTH)
            throw new IllegalArgumentException("Note exceeds " + NOTE_MAX_LENGTH + " characters");

        // Snapshot the PRIOR body+category into a revision before mutating the note.
        String editedAt = now();
        String currentName = (String) session.getAttribute("displayName");
        if (currentName == null || currentName.isBlank()) currentName = currentUser;
        Integer maxSeq = noteRevisionRepo.findMaxSequenceNo(noteId);
        int nextSeq = (maxSeq == null ? 0 : maxSeq) + 1;
        writeRevision(noteId, nextSeq, "EDIT", note.getNote(), note.getCategory(),
                editedAt, currentUser, currentName, null);

        note.setNote(text.trim());
        note.setUpdatedAt(editedAt);
        note.setUpdatedBy(currentUser);
        CertificateNote saved = noteRepo.save(note);
        auditService.recordAction("CERT_NOTE_EDIT", session, request,
                "CERT_NOTE", String.valueOf(saved.getId()),
                "{\"domain\":\"" + domain + "\"}");
        return ok(Map.of("data", saved, "message", "Note updated"));
    }

    @DeleteMapping("/notes/{domain}/{noteId}")
    public ResponseEntity<Map<String, Object>> deleteNote(
            @PathVariable String domain, @PathVariable Long noteId,
            HttpSession session, HttpServletRequest request) {
        requireAdminOrTeamAdmin(session);
        requirePerm(session, "notes.crud", "edit");
        CertificateNote note = noteRepo.findById(noteId)
                .orElseThrow(() -> new NoSuchElementException("Note not found: " + noteId));
        if (note.getDeletedAt() != null)
            return ok(Map.of("message", "Note already deleted"));
        if (!domain.equals(note.getDomain()))
            throw new IllegalArgumentException("Note does not belong to domain: " + domain);
        requireNoteDomainWritable(session, domain);   // başka takımın alan adındaki not silinmez (2026-09-26)
        if (!isAdmin(session)) checkNoteOwnership(note.getTeamId(), session);

        String currentUser = (String) session.getAttribute("username");
        if (!isAdmin(session) && !Objects.equals(currentUser, note.getAuthorUsername()))
            throw new SecurityException("Only the author or an admin can delete a note");

        String deletedAt = now();
        String currentName = (String) session.getAttribute("displayName");
        if (currentName == null || currentName.isBlank()) currentName = currentUser;
        Integer maxSeqDel = noteRevisionRepo.findMaxSequenceNo(noteId);
        int nextSeqDel = (maxSeqDel == null ? 0 : maxSeqDel) + 1;
        writeRevision(noteId, nextSeqDel, "DELETE", null, note.getCategory(),
                deletedAt, currentUser, currentName, null);

        note.setDeletedAt(deletedAt);
        note.setDeletedBy(currentUser);
        noteRepo.save(note);
        auditService.recordAction("CERT_NOTE_DELETE", session, request,
                "CERT_NOTE", String.valueOf(noteId),
                "{\"domain\":\"" + domain + "\"}");
        return ok(Map.of("message", "Note deleted"));
    }

    @GetMapping("/notes/{domain}/{noteId}/revisions")
    public ResponseEntity<Map<String, Object>> getNoteRevisions(
            @PathVariable String domain, @PathVariable Long noteId, HttpSession session) {
        requirePerm(session, "notes.read", "view");
        CertificateNote note = noteRepo.findById(noteId)
                .orElseThrow(() -> new NoSuchElementException("Note not found: " + noteId));
        if (!domain.equals(note.getDomain()))
            throw new IllegalArgumentException("Note does not belong to domain: " + domain);
        // Org geneli görünürlük (2026-09-26): notu listede görebilen, revizyonlarını da görür — silinmemiş not +
        // envanterde silinmemiş alan adı. Aksi hâlde bugünkü sahiplik kuralı.
        boolean orgWide = !isAdmin(session) && note.getDeletedAt() == null && inventoryVisibility != null
                && inventoryRepo.findByDomain(domain).map(inv -> readableOrgWide(session, inv)).orElse(false);
        // Paylaşımla okunan takımın notu (2026-10-12): not listesi paylaşılıyor, revizyonları da (yazma yine yönetimde)
        boolean shared = note.getDeletedAt() == null && SessionScope.viewableOnlyByGrant(session, note.getTeamId());
        if (!isAdmin(session) && !orgWide && !shared) checkOwnership(note.getTeamId(), session);
        return ok(Map.of("data", noteRevisionRepo.findByNoteIdOrderBySequenceNoAsc(noteId)));
    }

    @PostMapping("/notes/{domain}/{noteId}/restore")
    public ResponseEntity<Map<String, Object>> restoreNote(
            @PathVariable String domain, @PathVariable Long noteId,
            HttpSession session, HttpServletRequest request) {
        requireAdmin(session);
        requirePerm(session, "notes.crud", "edit");
        CertificateNote note = noteRepo.findById(noteId)
                .orElseThrow(() -> new NoSuchElementException("Note not found: " + noteId));
        if (!domain.equals(note.getDomain()))
            throw new IllegalArgumentException("Note does not belong to domain: " + domain);
        if (note.getDeletedAt() == null)
            return ok(Map.of("data", note, "message", "Note was not deleted"));

        String restoredAt = now();
        String currentUser = (String) session.getAttribute("username");
        String currentName = (String) session.getAttribute("displayName");
        if (currentName == null || currentName.isBlank()) currentName = currentUser;
        Integer maxSeqRest = noteRevisionRepo.findMaxSequenceNo(noteId);
        int nextSeqRest = (maxSeqRest == null ? 0 : maxSeqRest) + 1;
        writeRevision(noteId, nextSeqRest, "RESTORE", null, note.getCategory(),
                restoredAt, currentUser, currentName, null);

        note.setDeletedAt(null);
        note.setDeletedBy(null);
        CertificateNote saved = noteRepo.save(note);
        auditService.recordAction("CERT_NOTE_RESTORE", session, request,
                "CERT_NOTE", String.valueOf(noteId),
                "{\"domain\":\"" + domain + "\"}");
        return ok(Map.of("data", saved, "message", "Note restored"));
    }

    private void writeRevision(Long noteId, int sequenceNo, String eventType,
                               String body, String category,
                               String editedAt, String editedBy, String editedByName,
                               String reason) {
        CertificateNoteRevision rev = new CertificateNoteRevision();
        rev.setNoteId(noteId);
        rev.setSequenceNo(sequenceNo);
        rev.setEventType(eventType);
        rev.setBody(body);
        rev.setCategory(category);
        rev.setEditedAt(editedAt);
        rev.setEditedBy(editedBy);
        rev.setEditedByName(editedByName);
        rev.setReason(reason);
        try { noteRevisionRepo.save(rev); }
        catch (Exception e) { log.warn("Failed to persist note revision: {}", e.getMessage()); }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Global (unrestricted) admin — the bootstrap/local ADMIN. A scoped müdür is NOT global. */
    private boolean isAdmin(HttpSession session) {
        return SessionScope.isGlobalAdmin(session);
    }

    /** Sees all teams (read): global admin or AUDIT — both have null view scope. */
    private boolean isAdminOrAudit(HttpSession session) {
        return SessionScope.isGlobalViewer(session);
    }

    private boolean isTeamAdmin(HttpSession session) {
        return permissionService.allows(session, "system.team_admin", "execute")
            && !permissionService.allows(session, "system.global_admin", "execute");
    }

    /** Yetki kapısı kısayolu — rolün (resource, action) iznini doğrular (403 fırlatır). Takım-scope AYRI. */

    /**
     * İzleme sayfalarının gömülü "Alarmlar" sekmesi için TİP KAPSAMI.
     *
     * <p>Sekme domain'e göre süzülüyordu; aynı URL'i izleyen HER monitörün alarmı oraya
     * düşüyordu. Sayfa Hızı modalinde HTTP izlemesinin SSL alarmı ve Sayfa Bütünlüğü alarmı
     * görünüyordu — kullanıcı orada onlara müdahale edemez ve sayfa kendi üretmediği alarmları
     * üretmiş gibi görünür. Süzme SUNUCUDA yapılır: istemcide süzmek yalnız açık sayfayı
     * süzer, sayfalama ve tip/seviye sayaçları yanlış kalırdı.
     *
     * <p>Parametrenin HİÇ verilmemesi "tümü" demektir (bağımsız Alarm Geçmişi ekranı böyle çağırır);
     * o durumda {@code typeScoped=false} gider ve sorgu aynen eskisi gibi çalışır. Parametre VERİLİP
     * içinden geçerli tip çıkmazsa sonuç BOŞTUR — süzgeç sessizce düşürülmez (fail-closed).
     */
    private static List<String> parseAlertTypes(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String t = part.trim().toUpperCase(java.util.Locale.ROOT);
            // Serbest metin DEĞİL sabit enum adı: harf/rakam/alt çizgi dışı her şey elenir.
            if (!t.isEmpty() && t.matches("[A-Z0-9_]{1,40}") && !out.contains(t)) out.add(t);
            if (out.size() >= 30) break;
        }
        return out;
    }

    /**
     * Alarm listesinin tarih aralığı kipi (2026-09-28, regresyon B3). Varsayılan: aralıkta AÇILANLAR — {@code since}
     * açılış alt sınırıdır (eski davranış, birebir). {@code range=active}: aralıkta AKTİF olanlar — açılış ≤
     * {@code until} VE (hâlâ açık YA DA çözüm ≥ {@code since}); yani önceden açılıp aralığa DEVREDEN alarmlar da
     * girer. Haftalık erişilebilirlik e-postası "Haftanın alarmları" sayısını böyle sayar ve bağlantısı bu kipi açar.
     * Kip yalnız tarih yüklemini değiştirir; takım kapsamı / 7/24 görünürlüğü / diğer süzgeçler aynı yoldan geçer.
     */
    record AlertRange(String openedSince, String activeFrom) {
        static AlertRange of(String range, String since) {
            boolean active = range != null && "active".equalsIgnoreCase(range.trim());
            if (!active) return new AlertRange(since, null);
            return new AlertRange(null, since == null || since.isBlank() ? null : since);
        }
    }

    /**
     * Alarm listesinin sıralaması (2026-10-01, Alarm Geçmişi sütun sıralaması). Anahtarlar BEYAZ LİSTE — bilinmeyen
     * {@code sort} varsayılana düşer, {@code dir} yalnız {@code asc|desc} (varsayılan desc). Varsayılan: açılış anı, en
     * yeni önce; kapalı görünümde ({@code resolved=true}) kapanış anı, en yeni önce (eski davranış birebir).
     * <ul>
     *   <li>{@code opened} → {@code createdAt}; {@code resolved} → {@code resolvedAt}; {@code domain} → {@code domain};
     *       {@code type} → {@code alertType}; {@code team} → takım ADI ({@link #TEAM_NAME}, 2026-10-01: eskiden
     *       {@code teamId} — kullanıcıya rastgele görünüyordu). Sütunun gösterdiği takımla aynı: damgalı takım, yoksa
     *       envanterin SY takımı (sertifika alarmları); takımsız alarm adsız (NULL) sıralanır.</li>
     *   <li>{@code level} → önem METİN saklanır ({@code ORDER BY alertLevel} alfabetik: WARNING &gt; HIGH &gt; CRITICAL) →
     *       açık CASE (CRITICAL 3 &gt; HIGH 2 &gt; WARNING 1 &gt; diğer 0) — {@code findAllOpenOrderBySeverity} ile aynı
     *       ders; {@link org.springframework.data.jpa.domain.JpaSort#unsafe} ifadeyi takma ad öneki olmadan ekler.</li>
     * </ul>
     * Her anahtardan sonra {@code createdAt DESC} + {@code id DESC} eşitlik bozucu (aynı seviye/takım içinde en yeni önce;
     * id sayfalamayı deterministik kılar — 2026-10-22, DATA-7).
     */
    public static final class AlertSort {
        public static final java.util.Set<String> KEYS = java.util.Set.of("opened", "resolved", "level", "team", "domain", "type");
        public static final String LEVEL_RANK =
                "(CASE UPPER(e.alertLevel) WHEN 'CRITICAL' THEN 3 WHEN 'HIGH' THEN 2 WHEN 'WARNING' THEN 1 ELSE 0 END)";
        /**
         * Takım sütununun ADI (2026-10-01) — {@code AlertTeam} (arayüz) ile aynı kaynak: damgalı takım ({@code e.teamId})
         * varsa onun adı, yoksa alan adının envanter SY takımının adı. İlişkisiz varlıklar için ilintili alt sorgu
         * ({@code Sort} JOIN ekleyemez); {@link org.springframework.data.jpa.domain.JpaSort#unsafe} ifadeyi olduğu gibi
         * ekler. Takma adlar ({@code st}/{@code si}/{@code st2}) {@code findFiltered}'in alt sorgularıyla ({@code i},
         * {@code ti}) çakışmaz. {@code AlertEventRepositoryTest} H2'de pinler; Hibernate ORDER BY'da skaler alt sorguyu
         * PostgreSQL'e aynen çevirir.
         */
        public static final String TEAM_NAME =
                "(CASE WHEN e.teamId IS NOT NULL"
                + " THEN (SELECT MIN(st.name) FROM Team st WHERE st.id = e.teamId)"
                + " ELSE (SELECT MIN(st2.name) FROM CertificateInventory si, Team st2"
                + " WHERE si.domain = e.domain AND st2.id = si.teamId) END)";

        /** Beyaz listedeki anahtar ya da null (varsayılan). */
        static String key(String sort) {
            if (sort == null) return null;
            String k = sort.trim().toLowerCase(java.util.Locale.ROOT);
            return KEYS.contains(k) ? k : null;
        }

        static Sort.Direction direction(String dir) {
            return dir != null && "asc".equalsIgnoreCase(dir.trim()) ? Sort.Direction.ASC : Sort.Direction.DESC;
        }

        public static Sort of(String sort, String dir, Boolean resolved) {
            String k = key(sort);
            Sort.Direction d = direction(dir);
            // Son eşitlik bozucu id (2026-10-22, hata avı DATA-7): created_at saniye hassasiyetinde ve bir tarama aynı
            // saniyede çok alarm açar — PostgreSQL eşit satırları her LIMIT/OFFSET'te farklı sıralar, sayfalar arasında
            // satır yinelenir ya da kaybolurdu. id benzersiz → sıra deterministik.
            Sort idTie = Sort.by(Sort.Direction.DESC, "id");
            Sort tie = Sort.by(Sort.Direction.DESC, "createdAt").and(idTie);
            if (k == null) {
                return Boolean.TRUE.equals(resolved)
                        ? Sort.by(Sort.Direction.DESC, "resolvedAt").and(tie)
                        : tie;
            }
            return switch (k) {
                case "opened"   -> Sort.by(d, "createdAt").and(Sort.by(d, "id"));
                case "resolved" -> Sort.by(d, "resolvedAt").and(tie);
                case "domain"   -> Sort.by(d, "domain").and(tie);
                case "type"     -> Sort.by(d, "alertType").and(tie);
                case "team"     -> org.springframework.data.jpa.domain.JpaSort.unsafe(d, TEAM_NAME).and(tie);
                default         -> org.springframework.data.jpa.domain.JpaSort.unsafe(d, LEVEL_RANK).and(tie);   // level
            };
        }
    }

    private void requirePerm(HttpSession session, String key, String action) {
        permissionService.require(session, key, action);
    }

    /** Read scope: null = all teams; else only these (müdür: subordinates'; PO: led; USER: own). */
    private List<Long> viewScope(HttpSession session) {
        return SessionScope.viewTeamIds(session);
    }

    /** Yalnız erişim paylaşımıyla görülen satıra {@code shared_access} + {@code can_check} (2026-10-12); diğerine dokunmaz. */
    private static void markSharedAccess(HttpSession session, CertificateInventory inv) {
        // Her satırda açıkça yazılır: önceki bir görüntüleyicinin değeri aynı nesnede kalmasın
        boolean shared = SessionScope.viewableOnlyByGrant(session, inv.getTeamId());
        inv.setSharedAccess(shared ? Boolean.TRUE : null);
        inv.setCanCheck(shared ? SessionScope.canExecuteTeam(session, inv.getTeamId()) : null);
        // Yalnız paylaşımla YAZABİLİYOR (inceleme 5): formda takım / bildirim grubu / 7/24 / kademe kilitli — sunucunun
        // requireSameInventoryRouting ölçütüyle aynı (canWriteInventory ∧ ¬canWriteInventoryOwn)
        boolean routingLocked = SessionScope.canWriteInventory(session, inv.getTeamId())
                && !SessionScope.canWriteInventoryOwn(session, inv.getTeamId());
        inv.setRoutingLocked(routingLocked ? Boolean.TRUE : null);
    }

    /** Paylaşımla yazılan envanterde bildirim grubu / 7/24 değişmemeli — değişmişse 403. */
    private static void requireSameInventoryRouting(CertificateInventory existing, CertificateInventory item) {
        boolean groupChanged = !Objects.equals(item.getNotificationGroupId(), existing.getNotificationGroupId());
        boolean nocChanged = item.isNocNotifySupplied()
                && Boolean.TRUE.equals(item.getNocNotify()) != Boolean.TRUE.equals(existing.getNocNotify());
        boolean nocGroupsChanged = item.isNocGroupIdsSupplied() && !new java.util.TreeSet<>(
                com.sitemonitor.service.noc.NocGroupIds.fromBody(item.getNocGroupIds())).equals(new java.util.TreeSet<>(
                com.sitemonitor.service.noc.NocGroupIds.fromBody(existing.getNocGroupIds())));
        // Kademe (tier) sertifika alarmının eşiğini → seviyesini → eskalasyon kişilerini belirler: izlemelerdeki alarm
        // seviyesinin karşılığı (inceleme 5) — paylaşımla değiştirilemez.
        boolean tierChanged = !Objects.equals(item.getTier(), existing.getTier());
        if (groupChanged || nocChanged || nocGroupsChanged || tierChanged) throw new SecurityException(SHARED_ROUTING_DENIED.get());
    }

    /** {@code UserPushService.SYSTEM_USER} (paket içi) — sistem karar satırının kullanıcı adı; {@code AdminPushSystemUserGateTest} eşitliği pinler. */
    static final String PUSH_SYSTEM_USER = "-";

    static final java.util.function.Supplier<String> SHARED_ROUTING_DENIED = () -> com.sitemonitor.util.Msg.t(
            "Takım erişim paylaşımıyla bildirim ayarları (bildirim grubu, 7/24, kademe) değiştirilemez; bunları kaydın takımı değiştirebilir.",
            "Notification settings (notification group, 24/7, tier) can't be changed through team access sharing; the record's team can change them.");

    /** Global admin, or a manager-scope (PO) that includes the resource's team. (Müdür → false.) */
    private boolean canManageTeamResource(HttpSession session, Long resourceTeamId) {
        if (isAdmin(session)) return true;                 // global admin
        return SessionScope.canManage(session, resourceTeamId);
    }

    /**
     * Takım kimliği gerçekten var mı (2026-09-28): silinmiş/uydurma takıma yazılan kayıt (envanter aktarımı, toplu
     * takım, kişi) hiçbir alıcıya ulaşmaz — takım adresi de kişisi de yoktur → 400.
     */
    private void requireExistingTeam(Long teamId) {
        if (teamId != null && !teamRepo.existsById(teamId)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Seçilen takım bulunamadı — geçerli bir takım seçin.", "The selected team doesn't exist — choose a valid team."));
        }
    }

    /**
     * Envanter kaydı SİLME kapısı (2026-10-12): takımı yöneten (global admin / müdür / TEAM_ADMIN — eski
     * {@link #requireTeamScopedAdmin} ile aynı) ya da takım erişim paylaşımında DELETE düzeyi olan.
     */
    private void requireInventoryDeleter(HttpSession session, Long resourceTeamId) {
        if (canManageTeamResource(session, resourceTeamId) || SessionScope.canDeleteTeamResource(session, resourceTeamId)) return;
        requireTeamScopedAdmin(session, resourceTeamId);   // aynı ret metni + günlük
    }

    private void requireTeamScopedAdmin(HttpSession session, Long resourceTeamId) {
        if (!canManageTeamResource(session, resourceTeamId)) {
            log.warn("Cross-team or non-admin write attempt by user={} resourceTeam={}",
                    actor(session), resourceTeamId);
            throw new SecurityException("Access denied: not allowed to modify this team's resource");
        }
    }

    /**
     * Envanter kaydı AÇMA kapısı (2026-09-18): global admin → her takım; yönetim kapsamı (PO/müdür) →
     * yönettiği takımlar; USER → yalnız ÜYESİ olduğu takım (memberTeamIds; eski oturumda birincil).
     * Silme/aktarma/içe aktarma bu kapıyı KULLANMAZ — requireTeamScopedAdmin'de kalır; düzenleme de bu kapıdan
     * geçer (üye kendi takımının kaydını düzenler, takım alanı sabitlenir).
     */
    private void requireInventoryWriter(HttpSession session, Long teamId) {
        // Kural TEK kaynakta (SessionScope.canWriteInventory) — liste satırlarının can_manage bayrağı da onu okur.
        if (SessionScope.canWriteInventory(session, teamId)) return;
        log.warn("Inventory add outside membership by user={} team={}", actor(session), teamId);
        throw new SecurityException("Access denied: you can only add certificates to your own team");
    }

    private void requireAdminOrTeamAdmin(HttpSession session) {
        if (isAdmin(session)) return;
        List<Long> m = SessionScope.manageTeamIds(session);
        if (m != null && !m.isEmpty()) return;             // PO with managed teams
        log.warn("Non-admin/team-admin write attempt by user={}", actor(session));
        throw new SecurityException("Admin or team-admin required");
    }

    private static final Set<String> TEAM_ADMIN_ASSIGNABLE_ROLES =
            Set.of("USER", "TEAM_ADMIN");

    /** Global olmayan yazar (TEAM_ADMIN ya da kapsamlı müdür) yalnız USER/TEAM_ADMIN atayabilir. */
    private static void requireAssignableRole(String requestedRole) {
        if (requestedRole != null && !TEAM_ADMIN_ASSIGNABLE_ROLES.contains(requestedRole)) {
            throw new SecurityException("Only a global admin can assign role: " + requestedRole);
        }
    }

    /** Hedef takımların HEPSİ çağıranın yönetim kapsamında olmalı (müdür başka takıma kullanıcı yazamaz). */
    private static void requireTeamsInManageScope(HttpSession session, List<Long> teams) {
        List<Long> scope = SessionScope.manageTeamIds(session);
        for (Long t : teams) {
            if (t == null || scope == null || !scope.contains(t)) {
                throw new SecurityException("Cannot assign a team outside your management scope: " + t);
            }
        }
    }

    /**
     * ADMIN/AUDIT hesabına (parola sıfırlama, pasife alma, silme, rol/takım değişimi) yalnız GLOBAL
     * admin dokunabilir. Takım kapsamı tek başına yetmez: müdürün kendi takımına atanmış bir global
     * admin, kapsam kontrolünden geçiyor ve parolası müdürce sıfırlanabiliyordu (hesap devralma).
     */
    private void requireCanAdministerTarget(HttpSession session, AppUser target) {
        if (isAdmin(session)) return;
        if (target != null && !TEAM_ADMIN_ASSIGNABLE_ROLES.contains(target.getSystemRole())) {
            log.warn("Non-global admin attempted to administer {} account user={} target={}",
                    target.getSystemRole(), actor(session), target.getUsername());
            // A3 (son inceleme 2026-10-22): metin UI dilinde (hata sözleşmesi) — Türkçe ekranda İngilizce ret görünüyordu.
            String role = target.getSystemRole();
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu bir " + role + " hesabı — parolasını, takımlarını, rolünü ya da etkinliğini yalnız global yönetici "
                            + "değiştirebilir. Gerekiyorsa bir global yöneticiden yapmasını isteyin.",
                    "This is an " + role + " account — only a global administrator can change its password, teams, role or "
                            + "status. If needed, ask a global administrator to do it."));
        }
    }

    private void requireAdmin(HttpSession session) {
        if (!isAdmin(session)) {
            log.warn("Unauthorized admin access attempt by user={}", actor(session));
            throw new SecurityException("Admin access required");
        }
    }

    /**
     * Envanter güncellemesinde / eklemesinde gövdede GELEN beklenen parmak izi (H paketi 2026-11-26, sertifika B2): boş → null
     * (temizle); saklananla (normalize edilmiş hâliyle) aynıysa saklanan olduğu gibi kalır (eklemede {@code stored} null); yeni
     * değer büyük harf + ayraçsız 64 onaltılık (kontrol hattının SHA-256 biçimi) olmalı — SHA-1 ya da yanlış kopya kalıcı sahte
     * "dağıtım eksik" demekti.
     */
    static String expectedFingerprintForUpdate(String stored, String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (raw.length() > 512) throw expectedFingerprintInvalid();
        String n = com.sitemonitor.service.CertificateService.normalizeFingerprint(raw.trim());
        if (stored != null && n.equals(com.sitemonitor.service.CertificateService.normalizeFingerprint(stored))) return stored;
        if (n.length() != 64) throw expectedFingerprintInvalid();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) throw expectedFingerprintInvalid();
        }
        return n;
    }

    private static com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException expectedFingerprintInvalid() {
        return new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("expected_fingerprint",
                com.sitemonitor.util.Msg.t(
                        "Beklenen parmak izi SHA-256 olmalı: 64 onaltılık karakter (iki nokta ve boşluk olabilir). "
                                + "Sertifikanın SHA-256 parmak izini kopyalayın ya da alanı boş bırakın.",
                        "The expected fingerprint must be SHA-256: 64 hexadecimal characters (colons and spaces allowed). "
                                + "Copy the certificate's SHA-256 fingerprint or leave the field empty."));
    }

    /**
     * BO9 (bug regresyon 2026-09-27) — envanter ekle/düzenle gövdesindeki {@code ug_team_id} kapısı.
     * Kabul: {@code null} (temizle — tek takıma yakınsama) ya da {@code allowed} ile aynı değer (düzenlemede
     * mevcut UG, eklemede kaydın kendi takımı). Başka bir takım 403: UG değişikliği YALNIZ
     * {@code POST /inventory/{id}/transfer-ug} (global admin + {@code inventory.transfer/execute}) ile yapılır;
     * aksi hâlde kaydın kendi takımına yazabilen herhangi bir üye kaydı başka takımın görünürlüğüne ve alarm
     * e-postalarına açabiliyordu.
     */
    private Long requireUgUnchangedOrCleared(HttpSession session, Long allowed, Long requested, String domain) {
        if (requested == null || java.util.Objects.equals(requested, allowed)) return requested;
        log.warn("Inventory UG team change via add/edit body refused: user={} domain={} requested={}",
                actor(session), domain, requested);
        throw new SecurityException(com.sitemonitor.util.Msg.t(
                "UG takımı bu uçtan değiştirilemez; yönetici UG aktarımını kullanın.",
                "The UG team cannot be changed here; use the administrator UG transfer."));
    }

    /** Tanılama (diagnostics) admin'e her domain için, diğer rollere YALNIZ envanterde
     *  kayıtlı (izlenen) domainler için açıktır — rastgele host+port probe'u (SSRF) engellenir.
     *  D13 notu: TAKIM izolasyonu burada BİLİNÇLİ uygulanmıyor — kapının amacı SSRF önlemek,
     *  veri gizlemek değil; tanılama çıktısı hedefin HERKESE açık yüzeyidir (TLS/DNS/HTTP el
     *  sıkışması), takıma özel yapılandırma içermez. İzolasyon istenirse buraya
     *  canView(inv.getTeamId()) eklenmeli. */
    /**
     * Bağımsız alan adı izlemeleri — {@link #requireDomainExpiryScope} için. Alan enjeksiyonu: {@code @RequiredArgsConstructor}
     * imzası değişmez (dilimli test bağlamlarında yoksa yalnız envanter kuralı geçerli kalır).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainMonitorRepository domainMonitorRepo;

    /**
     * Alan adı süre bitişi tanılamasının kapsamı (2026-10-05, erişim düzeltmesi): envanter kuralı
     * ({@link #requireAdminOrMonitoredDomain}) ARTI bağımsız alan adı izlemesi — kullanıcı o izlemenin takımını
     * İŞLETEBİLİYORSA ({@link SessionScope#canOperateTeam}; liste satırının {@code can_check} / {@code can_diagnose}
     * kuralı). Alan Adı sayfasındaki "Sorun Tanıla" eskiden yalnız ADMIN'e çiziliyordu; {@code diagnostics.run} izni olan
     * takım üyesi kendi izlemesini tanılayabilir. Başka her şey eskisi gibi 403.
     */
    private void requireDomainExpiryScope(HttpSession session, String domain) {
        if (domain != null && domainMonitorRepo != null) {
            String d = domain.trim().toLowerCase(java.util.Locale.ROOT);
            for (com.sitemonitor.model.DomainMonitor m : domainMonitorRepo.findByDomain(d)) {
                // Tanılama = ÇALIŞTIRMA: erişim paylaşımında EXECUTE+ da (2026-10-12; satırın can_diagnose kuralı)
                if (m != null && SessionScope.canExecuteTeam(session, m.getTeamId())) return;
            }
        }
        requireAdminOrMonitoredDomain(session, domain);
    }

    private void requireAdminOrMonitoredDomain(HttpSession session, String domain) {
        if (isAdminOrAudit(session)) return;
        // 2026-09-11: TEAM_ADMIN/USER da diagnostics.run alır → hedef yalnız KENDİ takımının envanter kaydı
        // olabilir (viewScope null = tüm takımlar). Eskiden envanterdeki HER alan adına izin veriyordu; o
        // zaman yetki admin'deydi, şimdi kapsam uçta kesinleşir.
        if (domain != null) {
            var inv = inventoryRepo.findByDomain(domain.trim()).orElse(null);
            if (inv != null) {
                List<Long> scope = viewScope(session);
                // scope null = tüm takımlar (global admin/AUDIT); teamId null = SAHİPSİZ kayıt — başka
                // takımın değil, dolayısıyla reddedilmez (envanter kayıtlarının bir kısmı takımsız doğar).
                if (scope == null || inv.getTeamId() == null || scope.contains(inv.getTeamId())) return;
                if (SessionScope.grantExecuteTeamIds(session).contains(inv.getTeamId())) return;   // paylaşım EXECUTE+ (2026-10-12)
            }
        }
        log.warn("Diagnostics denied (non-admin, domain='{}' not in team scope) user={}", domain, actor(session));
        throw new SecurityException("Bu domain için tanılama yetkiniz yok");
    }

    private String resolveDisplayName(HttpSession session) {
        String dn = (String) session.getAttribute("displayName");
        return (dn != null && !dn.isBlank()) ? dn : (String) session.getAttribute("username");
    }

    /** Username extracted from session — used in audit log entries. */
    private String actor(HttpSession session) {
        Object u = session.getAttribute("username");
        return u != null ? u.toString() : "anonymous";
    }

    private Long teamId(HttpSession session) {
        Object raw = session.getAttribute("teamId");
        if (raw == null) return null;
        return raw instanceof Long ? (Long) raw : Long.valueOf(raw.toString());
    }

    private Long userIdFromSession(HttpSession session) {
        Object raw = session.getAttribute("userId");
        if (raw == null) return null;
        return raw instanceof Long ? (Long) raw : Long.valueOf(raw.toString());
    }

    /**
     * Refuses to push the system below 1 active ADMIN. Caller passes the post-mutation
     * status of {@code target}; if it's no longer an active admin and there are not
     * enough other active admins to cover, a SecurityException is thrown.
     */
    private void guardLastActiveAdmin(AppUser target, boolean willRemainAdminAndActive) {
        if (willRemainAdminAndActive) return;
        if (!"ADMIN".equals(target.getSystemRole())) return;
        if (!Boolean.TRUE.equals(target.getActive())) return;
        long activeAdmins = userRepo.countBySystemRoleAndActiveTrue("ADMIN");
        if (activeAdmins <= 1) {
            log.warn("Refused to remove last active ADMIN (target user id={})", target.getId());
            throw new SecurityException("Cannot remove the last active ADMIN from the system");
        }
    }

    /**
     * Not sahipliği (2026-10-22, ADMIN-14 ile): not artık alan adının envanter takımıyla damgalanır — yazar o takımı
     * YÖNETİYORSA (birincil takımı başka olsa da) kendi notunu düzenler / siler. Birincil takımla damgalı eski notlar bugünkü
     * kuralla ({@link #checkOwnership}) aynı.
     */
    private void checkNoteOwnership(Long noteTeamId, HttpSession session) {
        if (noteTeamId != null && canManageTeamResource(session, noteTeamId)) return;
        checkOwnership(noteTeamId, session);
    }

    private void checkOwnership(Long resourceTeamId, HttpSession session) {
        Long userTeamId = teamId(session);
        if (!Objects.equals(resourceTeamId, userTeamId)) {
            throw new SecurityException("Access denied: resource belongs to a different team");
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

    /** Girdiyi önce normalize eder (URL yapıştırılabilsin: şema/path/port/userinfo soyulur —
     *  https://www.wingscard.com.tr/ → www.wingscard.com.tr), sonra host formatını doğrular.
     *  Subdomain KORUNUR (host-düzeyi diagnostics için); registrable'a indirgeme (PSL) yalnız
     *  domain-expiry akışının kendi içinde yapılır. Normalize edilmiş host döner. */
    /** Kural {@link com.sitemonitor.service.DomainNames#validate} — içe aktarma servisiyle ortak. */
    /**
     * Envanter kaydı da bir izleme: grup ve en az bir etiket zorunlu (2026-09-18, ürün kararı — dokuz
     * izleme türüyle aynı kural, bkz. MonitoringController.requireGroupAndTags). Form alanı eksikken
     * düzenleme mevcut etiketleri SİLİYORDU (existing.setTags(null)); artık boş gönderim reddedilir.
     */
    private static void requireInventoryGroupAndTags(CertificateInventory item) {
        if (item.getGroupName() == null || item.getGroupName().isBlank())
            throw new IllegalArgumentException("Grup seçimi zorunludur; kayıt kaydedilemez.");
        if (item.getTags() == null || item.getTags().isBlank())
            throw new IllegalArgumentException("En az bir etiket zorunludur; kayıt kaydedilemez.");
    }

    private static String validateDomain(String domain) {
        return com.sitemonitor.service.DomainNames.validate(domain);
    }

    /** Tanılama hedefi doğrulaması (bağlanan uçlar için): validateDomain + SSRF (SsrfGuard). Çözülen IP
     *  cloud-metadata/loopback/link-local ise (localhost/tek-etiket dahil) reddedilir; iç/site-local host'lar
     *  allow-internal-targets (vars. açık) ile izinli kalır → iç Akbank host'ları tanılanabilir. */
    private String validateDiagTarget(String domain) {
        String host = validateDomain(domain);
        try {
            ssrfGuard.validate(host);
        } catch (SsrfGuard.UnresolvableHostException ue) {
            // ÇÖZÜLEMEYEN host bir politika reddi DEĞİL. Eskiden ikisi de "İzin verilmeyen
            // tanılama hedefi" diye çıkıyordu ve kullanıcı aracın kendisini engellediğini
            // sanıyordu; oysa çözüm host adını düzeltmek. Apex'in A kaydı olmayıp yalnız
            // "www" yayınlanması çok yaygın olduğu için, varsa doğrudan o önerilir.
            String hint = wwwAlternative(host);
            throw new com.sitemonitor.config.GlobalExceptionHandler.UnresolvableTargetException(
                    "Çözümlenemeyen host: " + host + " — DNS'te A/AAAA kaydı yok."
                            + (hint != null ? " Bunu deneyin: " + hint : ""),
                    host, hint);
        } catch (SsrfGuard.BlockedException be) {
            throw new IllegalArgumentException("İzin verilmeyen tanılama hedefi: " + be.getMessage());
        }
        return host;
    }

    /**
     * KAYIT sorgusu hedefi — biçim doğrulanır, DNS çözümü ARANMAZ.
     *
     * <p>Süre-bitişi tanılaması hedefe BAĞLANMAZ: PSL → IANA bootstrap → registry RDAP →
     * WHOIS zinciriyle REGISTRY sunucularına sorar. Bu yüzden alan adının A/AAAA kaydı
     * olması gerekmez — kaydı olan ama yalnız {@code www} host'u yayınlanmış bir alan adı
     * (kurumsal alan adlarında çok yaygın) tanılanabilmeli. Eskiden {@link #validateDiagTarget}
     * kullanıldığı için bu alan adları "çözümlenemeyen host" diye REDDEDİLİYORDU.
     *
     * <p>Öneri de anlamsızdı: servis girdiyi zaten kayıtlı alan adına indirgiyor
     * ({@code www.x.com} → {@code x.com}), yani "www ile deneyin" AYNI sonucu verirdi.
     *
     * <p>SSRF riski yok: bağlanılan yer kullanıcının host'u değil, TLD'nin registry'si.
     * Yetki kapısı ({@code requireAdminOrMonitoredDomain}) yerinde kalır.
     */
    private String validateRegistryTarget(String domain) {
        return validateDomain(domain);
    }

    /** {@code www.<host>} çözülüyor mu — yalnız HATA yolunda, tek ek sorgu. Çözülmüyorsa null. */
    private String wwwAlternative(String host) {
        if (host == null || host.startsWith("www.")) return null;
        String candidate = "www." + host;
        try {
            ssrfGuard.validate(candidate);
            return candidate;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return l;
        if (v instanceof Integer i) return i.longValue();
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(v.toString()); } catch (Exception e) { return null; }
    }

    /** Body'den çoklu takım listesi: önce `team_ids` (dizi), yoksa tek `team_id` → [id] (geriye-uyum).
     *  Sıra korunur (birincil = ilk). İçerik yoksa boş liste döner. */
    private List<Long> teamIdsFromBody(Map<String, Object> body) {
        List<Long> out = new ArrayList<>();
        if (body.get("team_ids") instanceof List<?> list) {
            for (Object o : list) { Long v = toLong(o); if (v != null && !out.contains(v)) out.add(v); }
            return out;
        }
        Long single = toLong(body.get("team_id"));
        if (single != null) out.add(single);
        return out;
    }

    /** Kullanıcı, verilen görünür-takım scope'undaki herhangi bir takıma üye mi (birincil veya ek). */
    private boolean inScope(AppUser u, List<Long> scope) {
        if (u.getTeamId() != null && scope.contains(u.getTeamId())) return true;
        if (u.getTeamIds() != null) for (Long t : u.getTeamIds()) if (scope.contains(t)) return true;
        return false;
    }
}
