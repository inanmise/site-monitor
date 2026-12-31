package com.sitemonitor.service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sabit liste — sistemdeki yetki birimlerinin (resource_key) hangi action'lar
 * için anlamlı olduğunu tanımlar. Permission Matrix UI'ı bu katalog üzerinden
 * render edilir; bootstrap seed bu listeyi temel alır.
 *
 * Her satır: { key, group, actions, sensitive } — sensitive: confirmation gerektiren action'lar.
 */
public final class PermissionCatalog {

    public static final String VIEW    = "view";
    public static final String EDIT    = "edit";
    public static final String EXECUTE = "execute";

    public static final List<Resource> ALL = List.of(
        // ── Sertifika Yönetimi ────────────────────────────────────────────
        r("inventory.list",     "certificates", VIEW),
        r("inventory.crud",     "certificates", EDIT),
        // inventory.purge KALDIRILDI (2026-10-07): silme artık her zaman kalıcı, kapısı inventory.crud/edit. Çöp kutusu
        // ve ayrı "kalıcı sil" yetkisi yok. (Bu yorumda kapanan parantezden sonra noktalı virgül YAZMAYIN —
        // permission-labels-sync.test.jsx ALL bloğunu ilk o dizide bitirir.) DB'de kalan eski grant satırları zararsızdır — katalogda olmayan anahtar
        // matriste çizilmez ve hiçbir uç onu sormaz.
        r("inventory.transfer", "certificates", "execute", Set.of(EXECUTE)),
        r("notes.read",         "certificates", VIEW),
        r("notes.crud",         "certificates", EDIT),

        // ── İletişim / Eskalasyon ─────────────────────────────────────────
        r("contacts.list",      "communication", VIEW),
        r("contacts.crud",      "communication", EDIT),
        // Takim Bildirim Gruplari — adlandirilmis alici listeleri. Tek anahtar, iki eylem:
        // gruplar takim-kapsamli ve dusuk riskli (yalniz e-posta adresleri), kisiler gibi
        // ayri "list"/"crud" ayrimina ihtiyac duymuyor. TEAM_ADMIN + USER'a acik (K2):
        // takim kendi nobetci listesini yonetir; uc ayrica UYELIK dogrular.
        // İKİ AYRI SATIR — tek çok-eylemli Resource DEĞİL. auditDefaults() `actions.contains(VIEW)`
        // sonucunu putAll ile kaynağın TÜM eylemlerine uyguluyor; tek satırda List.of(VIEW, EDIT)
        // yazıldığı sürece salt-okunur AUDIT rolü sessizce alarm ALICI LİSTELERİNİ düzenleme yetkisi
        // kazanıyordu. monitoring.group / monitoring.scripted_templates aynı sebeple bölünmüştü;
        // bu satır o düzeltmede atlanmıştı. Ayrı satırlarda VIEW=true, EDIT=false doğru hesaplanır.
        r("notification.groups", "communication", VIEW),
        r("notification.groups", "communication", EDIT),

        // ── Yönetim (Takım & Kullanıcı) ───────────────────────────────────
        // Kişi-webhook (push) kanalı yönetimi: bağlantı/katmanlar/şablonlar/test/teslimat günlüğü.
        // Sicil listesi ve API kimlik başlıkları içerir → yalnız global admin (uçlar ayrıca requireAdmin).
        r("notifications.userpush", "management", EDIT),
        r("teams.list",         "management", VIEW),
        r("teams.update",       "management", EDIT),
        // Yalnız takımın haftalık e-posta anahtarları (Cuma hatırlatması + Pazartesi erişilebilirlik).
        // teams.update'ten AYRI: sıradan üye kendi takımının bu iki anahtarını çevirebilsin ama
        // ad/e-posta/aktiflik alanlarına dokunamasın diye. Uç ayrıca üyelik doğrular.
        r("teams.weekly_notifications", "management", EDIT),
        r("teams.lifecycle",    "management", EXECUTE, Set.of(EXECUTE)),
        // Nöbet çizelgesi (2026-10-11): okuma herkes, kapsam uçta (takımın izleme okuması), yazma takımı yöneten
        // (uç ayrıca SessionScope.canManage ister). VIEW ve EDIT ayrı satır: AUDIT'e yazma sızmasın.
        r("oncall.read",        "management", VIEW),
        r("oncall.manage",      "management", EDIT),
        // Takım erişim paylaşımı (2026-10-12): takımın izlemelerini başka takıma / kişiye açmak. Okuma (liste) ve yazma
        // (ekle / düzenle / kaldır) ayrı satır; uç ayrıca paylaşan takımı YÖNETMEYİ ister (SessionScope.canManage).
        r("teams.sharing",      "management", VIEW),
        r("teams.sharing",      "management", EDIT),
        // Takım panosu (Kişisel Panom P-A, 2026-12-25): okuma = üyesi olduğu takımların yayındaki panolarını ek sekme
        // olarak görmek; yazma = yönettiği takıma kendi panolarından birini yayınlamak / yayından kaldırmak (uç ayrıca
        // SessionScope.canManage ister). Varsayılan: ADMIN + TEAM_ADMIN okur + yazar, USER ve AUDIT yalnız okur.
        r("mydash.team_publish", "management", VIEW),
        r("mydash.team_publish", "management", EDIT),
        r("users.list",         "management", VIEW),
        r("users.crud",         "management", EDIT),
        r("users.actions",      "management", EXECUTE),
        r("thresholds.read",    "management", VIEW),
        r("thresholds.edit",    "management", EDIT, Set.of(EDIT)),

        // ── Alarmlar ──────────────────────────────────────────────────────
        r("alerts.read",        "alerts", VIEW),
        r("alerts.actions",     "alerts", EXECUTE),
        // 7/24 İzleme Ekibi (NOC) arama kaydı (2026-09-27): uyarının üzerinden "kim, ne zaman arandı, sonuç, not".
        // Varsayılan: ADMIN + AUDIT (2026-09-28, kullanıcı kararı: "İzleme ekibi üyelerine AUDIT yetkisi altından
        // noc_calls.write tanımlanacak" — 7/24 operatörleri AUDIT rolünde; bkz. AUDIT_WRITE_GRANTS). TEAM_ADMIN/USER'a
        // verilmez. Hassas: izni taşıyan TÜM takımların uyarılarını görür (uyarı listesi/detayı + arama uçları —
        // NocCallLogService). Onay/çözüm/yeniden bildirim alerts.actions'tadır; AUDIT'te kapalı kalır. Kapsamlı müdür
        // (rol ADMIN, takım kapsamlı) ADMIN satırından bu izni ALMAZ — kural NocCallLogService.canWrite'ta.
        r("noc_calls.write",    "alerts", EDIT, Set.of(EDIT)),
        // Alarm iletimi (2026-11-05): takımın alarmlarını başka takıma / üyelerine EK alıcı olarak iletmek. Okuma (liste) ve
        // yazma (ekle / düzenle / kaldır) ayrı satır — AUDIT'e yazma sızmasın. Uç ayrıca sahip takımı YÖNETMEYİ ister
        // (SessionScope.canManage) — erişim paylaşımı ve 7/24 genişletmesi bu ekranı açmaz. Varsayılan: TEAM_ADMIN okur ve
        // yazar, USER ve AUDIT yalnız okur, ADMIN hepsi.
        r("alerts.forwards",    "alerts", VIEW),
        r("alerts.forwards",    "alerts", EDIT),

        // ── İzleme ────────────────────────────────────────────────────────
        r("system_health.read",          "monitoring", VIEW),
        r("system_health.actions",       "monitoring", EXECUTE, Set.of(EXECUTE)),
        r("system_health.terminate",     "monitoring", EXECUTE, Set.of(EXECUTE)),   // kullanıcı oturumu sonlandırma (kick)
        r("system_health.scheduler_lock","monitoring", EXECUTE, Set.of(EXECUTE)),   // dağıtık-kilit force-release
        // Sürüm & Dağıtım geçmişi (K9, 2026-09-10): okuma ADMIN+AUDIT (auditDefaults VIEW kuralı), yazma
        // (elle kayıt / geri doldurma / silme) AYRI satır — yalnız EDIT verilir; kapsamlı müdür yazamaz.
        r("release_history.read",        "monitoring", VIEW),
        r("release_history.edit",        "monitoring", EDIT, Set.of(EDIT)),
        r("monitoring.read",       "monitoring", VIEW),
        r("monitoring.crud",       "monitoring", EDIT),
        r("monitoring.trigger",    "monitoring", EXECUTE),
        // Senaryo İzleme (k6) — keyfi kod çalıştırma → hassas; yalnız ADMIN + TEAM_ADMIN (PO). EDIT=CRUD, EXECUTE=çalıştır/test.
        new Resource("monitoring.scripted", "monitoring", List.of(EDIT, EXECUTE), Set.of(EDIT, EXECUTE)),
        r("domain.registration.view", "monitoring", VIEW),   // Domain Kaydı sekmesi (registrar/IANA/DNSSEC/IP/EPP)
        r("monitoring.group", "monitoring", VIEW),           // İzleme Grupları — görüntüleme (takım-scope)
        r("monitoring.group", "monitoring", EDIT),           // İzleme Grupları — yeniden adlandırma (takım-scope)
        // Şablon kütüphanesi. İKİ AYRI SATIR olması ZORUNLU, tek çok-eylemli Resource DEĞİL:
        // auditDefaults() `r.actions.contains(VIEW)` sonucunu putAll ile kaynağın TÜM eylemlerine
        // uyguluyor (bkz. :238-241, :246-249). Tek satırda List.of(VIEW, EDIT) yazsaydık salt-okunur
        // AUDIT rolü sessizce şablon DÜZENLEME yetkisi kazanırdı. Ayrı satırlarda VIEW=true,
        // EDIT=false doğru şekilde hesaplanır — monitoring.group'un yukarıdaki deseni de bu yüzden.
        r("monitoring.scripted_templates", "monitoring", VIEW),
        // EDIT hassas: şablon, başkalarının çalıştıracağı KOD'dur. (sensitive = matris onay
        // istemi; varsayılan değeri belirlemez — K2 gereği USER'a AÇIK gelir.)
        r("monitoring.scripted_templates", "monitoring", EDIT, Set.of(EDIT)),

        // ── Loglar & Raporlar ─────────────────────────────────────────────
        r("audit_log.read",     "logs", VIEW),
        r("weak_algo.read",     "logs", VIEW),
        // İstisna kaydı / takıma bildir (2026-09-12). Ayrı satır — auditDefaults deseni (yukarıdaki not).
        r("weak_algo.manage",   "logs", EDIT),
        // Takım veri kalitesi puanı (2026-10-10): kurum puanı + görünür takımların düzeltme listesi. Salt okuma; kapsam
        // uçta (izleme okuma kuralı — DataQualityController). Varsayılan herkese açık (TEAM_ADMIN/USER listelerinde,
        // AUDIT VIEW kuralıyla, ADMIN hepsi).
        r("data_quality.view",  "logs", VIEW),

        // ── Haftalık Raporlar ─────────────────────────────────────────────
        r("weekly_reports.read",    "reports", VIEW),
        r("weekly_reports.crud",    "reports", EDIT),
        r("weekly_reports.approve", "reports", EXECUTE, Set.of(EXECUTE)),
        // Aylık yönetici özeti (2026-10-10): KURUM GENELİ rapor (tüm takımların erişilebilirliği, alarmları, sertifikaları).
        // Varsayılan ADMIN + AUDIT, auditDefaults VIEW kuralı. TEAM_ADMIN/USER'a verilmez. İzin GEREKLİ ama YETMEZ: uç
        // ayrıca kurum geneli görüntüleyici ister: global yönetici ya da AUDIT, SessionScope.isGlobalViewer. Kapsamlı
        // müdür ADMIN satırından izni alsa da açamaz — takım kapsamlı bir kullanıcıya diğer takımların sayıları açılmaz.
        r("executive_summary.view", "reports", VIEW),
        // Kanal teknik hata raporu (2026-10-13): takımın kanalları, kanal şablonları ve aylık raporları (PDF + takım
        // e-postası). Okuma ve yazma ayrıca TAKIM kapsamı ister: uç üyeliğe, yönetime ve görüş kapsamına bakar. Kanal ve
        // gönderilmiş rapor silmesi yönetim kapsamı ister. Varsayılan: TEAM_ADMIN ve USER okur + yazar, AUDIT okur, ADMIN hepsi.
        r("tech_error_reports.read", "reports", VIEW),
        r("tech_error_reports.crud", "reports", EDIT),
        // PO onayı (2026-10-17, S6): izin GEREKLİ ama YETMEZ — uç ayrıca takımın aktif PO (kurum rolü) üyesi olmayı
        // ister. Varsayılan TEAM_ADMIN + USER + ADMIN; AUDIT asla (yazma).
        r("tech_error_reports.approve", "reports", EXECUTE, Set.of(EXECUTE)),
        // Nöbet rutinleri (2026-11-26): takımın günlük / haftalık / aylık kontrol listesi. read = sayfayı görmek; work =
        // işaret, not, sorun, günü tamamla / yeniden aç, devralma, devir notu / onayı; manage = şablon ve takım ayarları.
        // İzin GEREKLİ ama YETMEZ: uç ayrıca takımın üyesi ya da yöneticisi olmayı ister (paylaşım ve 7/24 açmaz).
        // Varsayılan TEAM_ADMIN ve USER üçü, AUDIT yalnız okur, ADMIN hepsi.
        r("oncall_routines.read",   "reports", VIEW),
        r("oncall_routines.work",   "reports", EDIT),
        r("oncall_routines.manage", "reports", EDIT),
        // Hatırlatmalar (2026-12-11): takım + kişisel hatırlatmalar. read = sayfayı görmek; manage = oluştur / düzenle /
        // tamamla / sil / liste yönetimi. İzin GEREKLİ ama YETMEZ: takım hatırlatması takımın KENDİ kapsamını ister
        // (üye / yönetici / genel yönetici; paylaşım ve 7/24 açmaz), kişisel hatırlatma yalnız sahibine. Varsayılan
        // TEAM_ADMIN ve USER ikisi, AUDIT yalnız okur, ADMIN hepsi.
        r("reminders.read",   "reports", VIEW),
        r("reminders.manage", "reports", EDIT),
        // Yıl Özeti (2026-12-31): kurum geneli yıllık özet sayfası. Varsayılan YALNIZ ADMIN (genel ve takım kapsamlı
        // yönetici); AUDIT, TEAM_ADMIN ve USER görmez. Metin düzenleme ve yeniden hesaplama ayrıca genel yönetici ister.
        r("year_review.read", "reports", VIEW),

        // ── Olay & Hata Geçmişi (SRE incident ledger) — kendi grubu (reports'tan ayrı) ──
        r("incidents.view",   "incidents", VIEW),
        r("incidents.manage", "incidents", EDIT),
        r("incidents.delete", "incidents", EXECUTE, Set.of(EXECUTE)),

        // ── Bakım Pencereleri (Maintenance Windows) ──
        r("maintenance.view",   "maintenance", VIEW),
        r("maintenance.manage", "maintenance", EDIT),
        r("maintenance.delete", "maintenance", EXECUTE, Set.of(EXECUTE)),

        // ── Sorun Bildirimleri (admin triyaj; kendi grubu) ──
        // NOT: anahtar tarihsel olarak "login-reports" — ekran 2026-08'de TÜM kaynakları
        // (LOGIN | CLIENT_ERROR | USER_REPORT) kapsayan "Sorun Bildirimleri"ne genelleştirildi.
        // Anahtar bilinçli korunuyor: rename mevcut grant'leri kaybettirir (bootstrap seed'i yeniden koşmaz).
        r("issues.login-reports", "issues", VIEW),   // listeleme/görüntüleme
        r("issues.login-reports", "issues", EDIT),   // durum değiştirme (İşleme Al / Çözümlendi / Yeniden Aç)
        // KALICI (geri-alınamaz) silme — DEDİKE + sensitive.
        // Durumu değiştirmek ile kaydı YOK ETMEK farklı yetkilerdir: ikincisi güvenlik
        // bildirimlerini de silebilir, o yüzden "raporları yönetsin ama kanıt silemesin"
        // ayrımı mümkün kalmalı. Varsayılan: yalnız ADMIN (diğer rollerin listesine EKLENMEZ).
        r("issues.login-reports.purge", "issues", EXECUTE, Set.of(EXECUTE)),

        // ── Yönetim Araçları (kritik) ─────────────────────────────────────
        r("diagnostics.run",        "tools", EXECUTE, Set.of(EXECUTE)),
        r("diagnostics.history",    "tools", VIEW),
        r("sql_playground.execute", "tools", EXECUTE, Set.of(EXECUTE)),
        r("guide_links.crud",       "tools", EDIT),

        // ── Manuel Tarama ─────────────────────────────────────────────────
        r("scheduler.run",          "monitoring", EXECUTE, Set.of(EXECUTE)),

        // ── Sistem Ayarları (varsayılan yalnız ADMIN; literal bootstrap 'admin' HER ZAMAN erişir) ──
        r("settings.smtp",     "settings", EDIT, Set.of(EDIT)),
        r("settings.ldap",     "settings", EDIT, Set.of(EDIT)),
        r("settings.general",  "settings", EDIT),
        r("settings.branding", "settings", EDIT),
        r("settings.database", "settings", VIEW),
        // Veri Saklama: süre değiştirmek ve elle temizlik geri alınamaz veri kaybı üretebilir → yalnız ADMIN.
        r("settings.retention", "settings", EDIT, Set.of(EDIT)),
        r("settings.secrets",  "settings", EXECUTE, Set.of(EXECUTE))
    );

    /**
     * Permission matrix UI'ında gizlenen, idari iç-kullanım resource'ları.
     * Backend yine bu key'leri permission check için kullanır.
     */
    public static final List<Resource> INTERNAL = List.of(
        r("permissions.manage",   "system", EDIT, Set.of(EDIT, EXECUTE)),
        r("system.global_admin",  "system", EXECUTE),
        r("system.team_admin",    "system", EXECUTE)
    );

    public static class Resource {
        public String key;
        public String group;
        public List<String> actions;
        public Set<String> sensitive;
        public Resource(String key, String group, List<String> actions, Set<String> sensitive) {
            this.key = key; this.group = group; this.actions = actions; this.sensitive = sensitive;
        }
        public String getKey() { return key; }
        public String getGroup() { return group; }
        public List<String> getActions() { return actions; }
        public Set<String> getSensitive() { return sensitive; }
    }

    private static Resource r(String key, String group, String action) {
        return new Resource(key, group, List.of(action), Set.of());
    }
    private static Resource r(String key, String group, String action, Set<String> sensitive) {
        return new Resource(key, group, List.of(action), sensitive);
    }

    /**
     * Default seed values — bootstrap'ta ilk başlangıçta uygulanır.
     * Mevcut hard-coded davranışın aynısı:
     *   ADMIN → her şeyi yapar
     *   TEAM_ADMIN → kendi takım scope'unda CRUD + bazı action'lar (önceki PR davranışı)
     *   USER → read-only + alert actions
     *   AUDIT → sistem geneli read-only
     */
    public static Map<String, Map<String, Boolean>> defaultsFor(String role) {
        return switch (role) {
            case "ADMIN" -> adminDefaults();
            case "TEAM_ADMIN" -> teamAdminDefaults();
            case "USER" -> userDefaults();
            case "AUDIT" -> auditDefaults();
            default -> Map.of();
        };
    }

    private static Map<String, Map<String, Boolean>> adminDefaults() {
        var map = new java.util.LinkedHashMap<String, Map<String, Boolean>>();
        for (Resource r : ALL) putAll(map, r, true);
        for (Resource r : INTERNAL) putAll(map, r, true);
        return map;
    }

    private static Map<String, Map<String, Boolean>> teamAdminDefaults() {
        var map = new java.util.LinkedHashMap<String, Map<String, Boolean>>();
        // Allow on team scope: inventory.list/crud, contacts.list/crud, notes.read/crud,
        // teams.list/update, users.list/crud/actions, alerts.read/actions,
        // system_health.read, audit_log.read, weak_algo.read, monitoring.read
        Set<String> allowed = Set.of(
            "inventory.list", "inventory.crud",
            "contacts.list", "contacts.crud", "notification.groups",
            "notes.read", "notes.crud",
            "teams.list", "teams.update", "teams.weekly_notifications",
            "oncall.read", "oncall.manage",   // kendi takımının nöbet çizelgesi (2026-10-11)
            "teams.sharing",   // kendi takımının erişim paylaşımları (2026-10-12)
            "alerts.forwards", // kendi takımının alarm iletimleri (2026-11-05; uç ayrıca canManage)
            "mydash.team_publish", // kendi takımına pano yayınlama (2026-12-25; uç ayrıca canManage)
            "users.list", "users.crud", "users.actions",
            "alerts.read", "alerts.actions",
            "system_health.read",
            // release_history.read (2026-09-19, ürün kararı): Sistem Sağlığı'ndaki HER bölüm her kademeye açık —
            // Sürüm & Dağıtım bölümü de. Yazma (release_history.edit) yönetici alanı olarak kalır.
            "release_history.read",
            // audit_log.read: SİSTEM GENELİ denetim kaydı (tüm takımlar/kullanıcılar) → yalnız
            // global admin/AUDIT erişebilir (requireAuditAccess); TEAM_ADMIN'e verilmez.
            "weak_algo.read", "weak_algo.manage",
            "data_quality.view",   // takım veri kalitesi puanı (2026-10-10) — salt okuma, kapsam uçta
            // monitoring.crud/trigger: kendi takımı için keyword/ping izleme oluştur/düzenle/çalıştır
            // monitoring.scripted: PO/TEAM_ADMIN kendi takımı için k6 senaryosu yazar/çalıştırır (USER'a AÇILMAZ)
            "monitoring.read", "monitoring.crud", "monitoring.trigger", "monitoring.scripted", "domain.registration.view", "monitoring.group",
            "monitoring.scripted_templates",   // şablon kütüphanesi (USER'a da açık — K2)
            // Haftalık raporlar: takım yöneticisi okur/düzenler ve onaylayabilir;
            // tanılama geçmişini görür (canlı tarama admin-only kalır)
            "weekly_reports.read", "weekly_reports.crud", "weekly_reports.approve",
            "tech_error_reports.read", "tech_error_reports.crud",   // kanal teknik hata raporu (2026-10-13)
            "tech_error_reports.approve",                              // PO onayı (2026-10-17; uç PO rolünü ayrıca doğrular)
            "oncall_routines.read", "oncall_routines.work", "oncall_routines.manage",   // nöbet rutinleri (2026-11-26)
            "reminders.read", "reminders.manage",                                       // hatırlatmalar (2026-12-11)
            "incidents.view", "incidents.manage", "incidents.delete",
            "maintenance.view", "maintenance.manage", "maintenance.delete",
            "diagnostics.history",
            // diagnostics.run (2026-09-11, ürün kararı): takım yöneticisi KENDİ takımının izlediği alan adları için
            // tanılama koşturur — uç requireAdminOrMonitoredDomain ile takım kapsamına bağlar (başka takımın / envanter
            // dışı host'a çalışmaz), proxy-ca-chain ucu ayrıca admin'de kalır.
            "diagnostics.run"
        );
        for (Resource r : ALL) putAll(map, r, allowed.contains(r.key));
        // Internal: team_admin sentinel for legacy helper
        putAll(map, INTERNAL.stream().filter(x -> x.key.equals("system.team_admin")).findFirst().orElseThrow(), true);
        putAll(map, INTERNAL.stream().filter(x -> x.key.equals("system.global_admin")).findFirst().orElseThrow(), false);
        putAll(map, INTERNAL.stream().filter(x -> x.key.equals("permissions.manage")).findFirst().orElseThrow(), false);
        return map;
    }

    private static Map<String, Map<String, Boolean>> userDefaults() {
        var map = new java.util.LinkedHashMap<String, Map<String, Boolean>>();
        // Read-only across the board, plus alerts.actions (USER manages own team alerts)
        Set<String> allowed = Set.of(
            "inventory.list",
            // inventory.crud (2026-09-18, ürün kararı): "Domain Ekle" her kullanıcı seviyesinde — USER kendi
            // TAKIMINA sertifika kaydı açar (uç üyelik doğrular: requireInventoryWriter). Düzenleme/silme/
            // aktarma yönetici kapılarında (requireTeamScopedAdmin) kalır.
            "inventory.crud",
            "contacts.list",
            // Bildirim gruplari: USER kendi TAKIMININ alici listesini yonetir (K2) -- alarmi
            // kimin alacagi takimin nobet duzenidir, yonetici islemi degil. Uc UYELIK dogrular.
            "notification.groups",
            "notes.read",
            "teams.list",
            // Kendi takımının haftalık e-posta anahtarlarını çevirebilir (uç üyelik doğrular);
            // teams.update VERİLMEZ — ad/e-posta/aktiflik yönetici alanı olarak kalır.
            "teams.weekly_notifications",
            "oncall.read",   // nöbetçiyi görür (2026-10-11); çizelgeyi yönetmek yöneticide
            "users.list",
            "thresholds.read",
            "alerts.read", "alerts.actions",
            "system_health.read",
            // release_history.read (2026-09-19, ürün kararı): Sistem Sağlığı'ndaki her bölüm her kademeye açık.
            "release_history.read",
            // monitoring.crud/trigger: USER kendi takımı için izleme (HTTP/keyword/ping/port/DNS/sayfa …)
            // oluşturur/düzenler/çalıştırır (silme canManage ile TEAM_ADMIN/ADMIN'de). DNS yazmada ayrıca
            // requireAdmin YOK; Port'ta yalnız ham payload (sendData — BANNER/UDP/iç servis SSRF yükü) girilirse
            // requireAdmin istenir (MonitoringController create/update/test). Eski "Port/DNS admin-only" notu
            // güncel değildi (2026-09-25).
            "monitoring.read", "monitoring.crud", "monitoring.trigger", "domain.registration.view", "monitoring.group",
            // Şablon kütüphanesi: USER kendi TAKIMINA şablon yazar (K2).
            // Genel şablonu düzenlemek uçta requireAdmin ile ayrıca korunur.
            "monitoring.scripted_templates",
            // diagnostics.run (2026-09-11): USER da kendi takımının izlediği alan adları için tanılama koşturur
            // (uç takım kapsamını doğrular; tanılama geçmişi görünürlüğü diagnostics.history ile ayrı).
            "diagnostics.run",
            // monitoring.scripted (edit + execute): USER kendi TAKIMININ sentetik monitörünü
            // yazar/düzenler ve elle koşturur. 2026-08-24'e kadar USER'a KAPALIYDI ve kullanıcı
            // bunu bir kusur olarak bildirdi: şablon yazabiliyor ama o şablondan monitör
            // kuramıyordu — yarım bir yetki.
            //
            // Riski KABUL EDİLDİ ve sınırları şöyle: k6 keyfi koddur ve pod üzerinde çalışır, ama
            // (a) takım izolasyonu AYRI ve zaten yerinde — `canOperateTeam` başka takımın
            // monitörüne SecurityException atar, (b) SİLME hâlâ TEAM_ADMIN/ADMIN'de
            // (`canDeleteRow` ayrıca isTeamAdmin ister), (c) script tarayıcısı (scanScriptOrError)
            // ve k6 zaman/kaynak tavanları herkese aynı şekilde uygulanır.
            // Her iki eylem de "sensitive" işaretli kalır: matriste kapatmak tek tık.
            "monitoring.scripted",
            // audit_log.read: SİSTEM GENELİ denetim → yalnız admin/AUDIT (requireAuditAccess). Ekip kapsamlı
            // Denetim Logu (ekip arkadaşlarının kayıtları) bu izne BAĞLI DEĞİL, herkese açık (2026-09-25 kararı).
            "weak_algo.read",
            "data_quality.view",   // takım veri kalitesi puanı (2026-10-10) — kendi takımlarının düzeltme listesi
            // Haftalık raporlar: USER kendi takımının raporunu yazar/düzenler
            // (onay yetkisi yok — PO onayı servis tarafında orgRole ile ayrı)
            "weekly_reports.read", "weekly_reports.crud",
            // Kanal teknik hata raporu (2026-10-13): takım üyesi kendi takımının kanal şablonunu ve aylık raporunu
            // hazırlar ve takım adresine gönderir (uç ÜYELİK doğrular); kanal silmesi yönetici kapsamında kalır.
            "tech_error_reports.read", "tech_error_reports.crud",
            "tech_error_reports.approve",                              // PO onayı (2026-10-17; uç PO rolünü ayrıca doğrular)
            // Nöbet rutinleri (2026-11-26, kullanıcı kararı): üyeler rutini işaretler VE şablonu düzenler (uç ÜYELİK doğrular)
            "oncall_routines.read", "oncall_routines.work", "oncall_routines.manage",
            // Hatırlatmalar (2026-12-11): üye kendi takımının ve kendi kişisel hatırlatmalarını yönetir
            "reminders.read", "reminders.manage",
            // Olay geçmişi: USER kendi takımı için olay girer/düzenler (incidents.manage);
            // silme yetkisi (incidents.delete) yalnız TEAM_ADMIN/ADMIN'de
            "incidents.view", "incidents.manage",
            "maintenance.view"
        );
        for (Resource r : ALL) {
            putAll(map, r, allowed.contains(r.key) || (USER_VIEW_ONLY.contains(r.key) && r.actions.contains(VIEW)));
        }
        for (Resource r : INTERNAL) putAll(map, r, false);
        return map;
    }

    /**
     * USER'ın YALNIZ okuma satırını aldığı iki satırlı kaynaklar (yazma satırı kapalı). {@code alerts.forwards} (2026-11-05):
     * takım üyesi kendi takımının alarm iletimlerini ve takımına iletilenleri görür; eklemek / değiştirmek takımı yönetenin işi.
     * {@code mydash.team_publish} (2026-12-25): üye takım panosunu görür; yayınlamak takımı yönetenin işi.
     */
    static final Set<String> USER_VIEW_ONLY = Set.of("alerts.forwards", "mydash.team_publish");

    /**
     * AUDIT'in salt-okunurluk kuralının TEK bilinçli istisna listesi (yazma eylemi taşıyan kaynaklar).
     *
     * <p>{@code noc_calls.write} (2026-09-28, kullanıcı kararı): 7/24 izleme ekibinin üyeleri AUDIT rolündedir (tüm
     * takımları salt okur) ve arama kaydı girmeleri gerekir. İzin yalnız ARAMA KAYDI yazar — onay/çözüm/yeniden
     * bildirim ({@code alerts.actions}) ve olaya müdahale AUDIT'te KAPALI kalır. Mevcut kurulumlarda
     * {@code PermissionService.POLICY_UPGRADES} açar (yöneticinin elle kapattığı satıra dokunmaz).
     *
     * <p>Buraya satır eklemek salt-okunur rolün tanımını değiştirir: {@code PermissionCatalogTest} süpürme kapısı
     * listeyi birebir pinler — gerekçesiz genişleme kırmızı olur.
     */
    public static final Set<String> AUDIT_WRITE_GRANTS = Set.of("noc_calls.write");

    /** AUDIT'in otomatik OKUMA kuralından çıkarılan kaynaklar (Yıl Özeti yalnız yöneticilere). */
    public static final Set<String> AUDIT_EXCLUDED_READS = Set.of("year_review.read");

    /**
     * 7/24 İZLEME EKİBİ TAKIMI üyeliğinden (rol DEĞİŞMEDEN) gelen dinamik izinler — {@code "kaynak:eylem"} (2026-10-04,
     * kullanıcı isteği). {@code PermissionService.allows(HttpSession, …)} oturum 7/24 operatörüyken
     * ({@code SessionScope.isNocOperator}) rol satırına EK olarak bunları açar; matris satırları değişmez, matris ekranı
     * bunları göstermez (rol değil, takım üyeliği).
     *
     * <p>Yalnız İZLEME OKUMA izinleri + arama kaydı: alarmlar, izlemeler, envanter/sertifikalar (+ notları), olaylar,
     * bakım pencereleri, alan adı kaydı sekmesi, izleme grupları, nöbetçiler ve veri kalitesi (2026-10-13, kullanıcı
     * isteği: Kişisel Panom'da tüm kurum — iki uç zaten operatöre kurum geneli okur; matris USER satırından kapatılsa da
     * operatör görür). Hiçbir yazma/çalıştırma izni ({@code alerts.actions},
     * {@code monitoring.crud/trigger}, {@code inventory.crud} …) ve hiçbir yönetim okuması ({@code audit_log.read},
     * {@code system_health.read}, {@code users.list}, {@code settings.*}) YOKTUR. Alarm yorumu/notu izni ayrı bir matris
     * anahtarı değildir: {@code IncidentsController.addComment} 7/24 operatörüne kendi kapısıyla açar.
     *
     * <p>Buraya satır eklemek operatörün tanımını genişletir: {@code PermissionCatalogTest} listeyi birebir pinler.
     */
    public static final Set<String> NOC_OPERATOR_GRANTS = Set.of(
            "alerts.read:view",
            "monitoring.read:view",
            "inventory.list:view",
            "notes.read:view",
            "incidents.view:view",
            "maintenance.view:view",
            "domain.registration.view:view",
            "monitoring.group:view",
            "oncall.read:view",
            "data_quality.view:view",
            "noc_calls.write:edit");

    private static Map<String, Map<String, Boolean>> auditDefaults() {
        var map = new java.util.LinkedHashMap<String, Map<String, Boolean>>();
        // System-wide read-only auditor. Sistem ayarları (SMTP/LDAP/secret/DB) AUDIT'e
        // otomatik AÇILMAZ — kimlik bilgisi/altyapı sırrı sızmasın (yalnız ADMIN veya grant).
        for (Resource r : ALL) {
            boolean isRead = r.actions.contains(VIEW) && !"settings".equals(r.group)
                    && !AUDIT_EXCLUDED_READS.contains(r.key);
            putAll(map, r, isRead || AUDIT_WRITE_GRANTS.contains(r.key));
        }
        for (Resource r : INTERNAL) putAll(map, r, false);
        return map;
    }

    private static void putAll(Map<String, Map<String, Boolean>> map, Resource r, boolean value) {
        var inner = map.computeIfAbsent(r.key, k -> new java.util.LinkedHashMap<>());
        for (String a : r.actions) inner.put(a, value);
    }

    private PermissionCatalog() {}
}
