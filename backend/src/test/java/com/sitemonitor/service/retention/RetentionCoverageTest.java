package com.sitemonitor.service.retention;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BEKÇİ TESTİ — "yeni izleme türü eklendi, temizliği unutuldu" hata sınıfını KALICI olarak kapatır.
 *
 * <p>Bu proje aynı hatayı defalarca yaşadı: {@code http_checks}, {@code page_*}, {@code scripted_checks},
 * {@code login_issue_*} hepsi "meğer hiç temizlenmiyormuş" diye SONRADAN eklendi; {@code incident_images}
 * ise 2026-08 taramasına kadar hiç fark edilmedi (satır başına 5 MB'a kadar BYTEA).
 *
 * <p>Kural: her kalıcı tablo ya {@link RetentionCatalog}'da bir satıra sahip olmalı, ya da aşağıdaki
 * {@link #EXEMPT} haritasında GEREKÇESİYLE muaf tutulmalı. Üçüncü seçenek yok — yeni bir tablo
 * ekleyip hiçbir şey yapmazsanız bu test kırmızıya döner.
 */
class RetentionCoverageTest {

    /**
     * {@code @Entity} olmayan, yalnız {@code SchedulerService.applySchemaPatches} içinde raw SQL ile
     * oluşturulan tablolar. Sınıf taraması bunları göremediği için elle listelenir.
     */
    private static final List<String> RAW_DDL_TABLES = List.of(
            "scheduler_lock", "login_anomaly_state", "monitor_check_daily", "app_user_teams", "page_usage_daily", "login_anomaly_ack",
            "schema_patch_markers", "monitor_check_schedule", "cache_bus", "scan_runs", "cluster_observations",
            // Kalıcı değerlendirme durumu (2026-10-23, çok pod Sürüm 3-1, A1) — EvalStateSchemaPatch, ham DDL
            "monitor_eval_state", "monitor_last_status", "monitor_eval_type_state", "monitor_confirmations",
            // Dağıtık kontroller (2026-10-29, çok pod Sürüm 3-3, paket A) — CheckJobSchemaPatch, ham DDL (katalogda info satırı)
            "monitor_check_jobs", "monitor_check_workers",
            // Parçalı sertifika taraması (2026-10-29, çok pod Sürüm 3-4, paket A) — CertSweepSchemaPatch, ham DDL (katalogda info satırı)
            "cert_sweep_runs", "cert_sweep_chunks",
            // Dinamik taban çizgisi (2026-11-12) — BaselineSchemaPatch, ham DDL (katalogda info satırı)
            "monitor_baseline_samples");

    /** Muafiyetler — HER BİRİ gerekçeli. Gerekçesiz muafiyet eklenemez (değer boş olamaz). */
    private static final Map<String, String> EXEMPT = Map.ofEntries(
            // Yapılandırma / referans: satır sayısı monitör, kullanıcı veya takım sayısıyla sınırlı.
            Map.entry("cve_products", "İzlenen CVE ürünleri — elle yönetilir, en çok 100 satır."),
            Map.entry("cve_alerts", "Eşleşen CVE başına ürün başına bir satır (puan ≥ 8); ürün silinince silinir."),
            Map.entry("cve_sync_state", "NVD tarama imleci — tek satır."),
            Map.entry("alert_thresholds", "Tekil eşik kaydı (1 satır)."),
            Map.entry("app_settings", "Küratörlü ayar kataloğu kadar satır."),
            Map.entry("app_users", "Kullanıcı sayısı kadar; silme kullanıcı yönetiminden yapılır."),
            Map.entry("app_user_teams", "Kullanıcı×takım üyeliği; kullanıcı silinince JPA temizler."),
            Map.entry("app_user_team_sources", "Üyelik başına en çok bir kaynak izi (kullanıcı×takım); kullanıcı silinince UserService temizler."),
            Map.entry("teams", "Takım sayısı kadar."),
            Map.entry("platforms", "Platform kataloğu (IIS/OpenShift/…) — Ayarlar'dan elle yönetilir, onlarca satır."),
            Map.entry("permission_grants", "Rol×kaynak matrisi — sabit boyut."),
            Map.entry("escalation_contacts", "Eskalasyon kontakları — elle yönetilir."),
            Map.entry("notification_groups", "Bildirim grubu — takım başına birkaç satır, yumuşak silinir (elle yönetilir)."),
            Map.entry("noc_notification_groups", "7/24 İzleme Ekibi grupları — global, birkaç satır; yalnız global yönetici elle yönetir."),
            Map.entry("noc_team_call_list", "Takım arama listesi — takım×kişi (onlarca satır), liste her kayıtta baştan yazılır."),
            Map.entry("noc_settings", "7/24 yapılandırması — tekil satır (id=1)."),
            Map.entry("oncall_schedules", "Takım nöbet çizelgesi — takım başına TEK satır; takım silinince silinir."),
            Map.entry("oncall_overrides", "Nöbet yer değiştirmeleri — elle eklenir; bitişinden 180 gün sonra OnCallService kaydederken budar."),
            Map.entry("team_access_grants", "Takım erişim paylaşımı (2026-10-12) — elle yönetilir, takım başına en çok 200 satır; takım ya da alıcı kullanıcı silinince silinir."),
            Map.entry("monitor_baseline_config", "Dinamik taban çizgisi izleme-başına opt-in yapılandırması (2026-11-12) — izleme başına en çok bir satır; izleme silinince / taban çizgisi kapatılınca silinir."),
            Map.entry("watchdog_state", "Kendi kendini izleme — kontrol başına TEK satır (katalog kadar, ~6); geçmiş tutulmaz."),
            Map.entry("maintenance_windows", "Bakım pencereleri — elle yönetilir."),
            Map.entry("user_push_scopes", "Kişi-webhook tip/takım aç-kapa matrisi — tip sayısı + takım sayısı kadar satır, elle yönetilir."),
            Map.entry("certificate_inventory", "Envanter: izlenen domain sayısı kadar (silme kalıcı, 2026-10-07)."),
            Map.entry("manual_certificate_versions",
                    "Elle yüklenen sertifikanın sürüm geçmişi (2026-10-06) — envanter satırının PARÇASI: satır yaşadıkça "
                    + "saklanır (yenileme eskisini silmez, geçmişte görüntülenir); kalıcı silme (PermanentDeletionService) "
                    + "sürümleri de aynı işlemde siler. Satır başına yenileme sayısı kadar "
                    + "(yılda birkaç) — zaman serisi değil, birikmez."),
            Map.entry("latest_checks", "Domain başına TEK satır (PK = domain)."),
            Map.entry("smtp_settings", "Tekil ayar satırı."),
            Map.entry("ldap_settings", "Tekil ayar satırı."),
            Map.entry("scheduler_lock", "Aktif iş sayısı kadar; kilit bırakılınca silinir."),
            Map.entry("monitor_eval_inbox", "Takipçi pod'un elle kontrol sonucunu lidere ileten kuyruk (2026-10-21, çok pod R1-B) — "
                    + "tarama lideri 5 sn'de bir boşaltır (satır işlenmeden önce silinir), 10 dakikadan eski satır "
                    + "değerlendirilmeden silinir; birikmez."),
            Map.entry("login_anomaly_state", "Tarama imleci — tek satır."),
            Map.entry("scan_runs", "Sertifika taramasının küme durumu (2026-10-23, çok pod R2b, MP-34) — tarama türü başına TEK satır (hourly / full / stale), güncellenir, birikmez."),
            Map.entry("cluster_observations", "Pod belleğindeki kaynakların kümedeki son gözlemi (2026-10-23, çok pod R2b, N4) — gözlem adı başına TEK satır (rdap-source; R3-1 ile eval-state-verify ve metrics-org; R3-2 ile eval-state-load), güncellenir, birikmez."),
            Map.entry("cache_bus", "Pod'lar arası önbellek boşaltma kuşakları (2026-10-22, çok pod R2-A) — önbellek adı başına TEK satır (~25), güncellenir, birikmez."),
            Map.entry("schema_patch_markers", "Tek seferlik veri yamalarının nişanı — yama başına TEK satır, SİLİNMEZ "
                    + "(silinirse yama yeniden koşar; ör. sonradan duraklatılan DNS/Port izlemelerini silinmiş işaretlerdi)."),
            Map.entry("incident_options", "Olay seçenek listeleri — elle yönetilir."),
            Map.entry("monitoring_groups", "İzleme grubu kaydı — takım×tür×ad kadar."),
            Map.entry("monitor_guide", "İzleme başına tek rehber satırı."),
            Map.entry("pinned_cas", "host:port başına tek pin."),
            Map.entry("guide_links", "Yardım bağlantıları — elle yönetilir."),
            // Monitör tanımları: izleme sayısı kadar, soft delete ile yönetilir.
            Map.entry("port_monitors", "Monitör tanımı (izleme sayısı kadar)."),
            Map.entry("dns_monitors", "Monitör tanımı."),
            Map.entry("http_monitors", "Monitör tanımı."),
            Map.entry("keyword_monitors", "Monitör tanımı."),
            Map.entry("ping_monitors", "Monitör tanımı."),
            Map.entry("domain_monitors", "Monitör tanımı."),
            Map.entry("page_monitors", "Monitör tanımı."),
            Map.entry("pagespeed_monitors", "Monitör tanımı."),
            Map.entry("scripted_monitors", "Monitör tanımı."),
            Map.entry("dbquery_monitors", "Monitör tanımı (veritabanı sorgu izlemesi, 2026-10-31)."),
            Map.entry("heartbeat_monitors", "Monitör tanımı (nabız izleme, 2026-11-26) — olay serisi heartbeat-events kuralında."),
            Map.entry("holiday_days", "Kurum tatil takvimi (2026-10-31) — gün başına TEK satır, global yönetici elle yönetir (yılda ~20 gün)."),
            Map.entry("scripted_script_versions",
                    "k6 script sürüm geçmişi — monitör tanımının parçası ve geri dönüş kaynağı; "
                    + "kullanıcı kararıyla süresiz saklanır (metinler KB mertebesinde). "
                    + "Monitörü silinen satırlar 'scripted-versions-orphan' kuralıyla temizlenir."),
            Map.entry("scripted_templates",
                    "Şablon kütüphanesi — küratörlü/kullanıcı katkılı içerik, zaman serisi DEĞİL. "
                    + "Satır sayısı yerleşik set + takımların yazdığı şablon kadar (onlarca mertebesi); "
                    + "silme soft delete ile yapılır, kalıcı silme admin'in açık eylemidir."),
            Map.entry("scripted_template_versions",
                    "Şablon sürüm geçmişi — 'kim ne zaman ne değiştirdi' denetim izi ve geri dönüş "
                    + "kaynağı; scripted_script_versions ile aynı gerekçeyle süresiz saklanır. "
                    + "Şablon KALICI silindiğinde geçmişi de silinir (soft delete'te korunur)."),
            // İçerik: kullanıcı üretimi, soft delete ile yönetilen kayıtlar.
            Map.entry("certificate_notes", "Kullanıcı notu — soft delete; revizyonlarının politikası var."),
            Map.entry("monitor_notes", "Kullanıcı notu — soft delete."),
            Map.entry("weak_algo_exception", "Kullanıcı kararı (istisna, alan başına TEK satır, UNIQUE domain) — süresi dolunca satır SİLİNMEZ, raporda \"süresi doldu\" olarak görünür; kullanıcı kaldırır. Zaman serisi değil, birikmez."),
            Map.entry("weekly_reports", "Haftalık rapor metni: takım×hafta; görsel ve mailleri ayrı politikada."),
            Map.entry("password_history", "UserService her şifre değişiminde kullanıcı başına son N'e kırpar."),
            Map.entry("remember_me_tokens", "RememberMeService saatlik olarak süresi dolanları siler.")
    );

    /** Katalogda politikası olan veya muaf olan tablolar dışında hiçbir tablo kalmamalı. */
    @Test
    @DisplayName("Her kalıcı tablo ya saklama politikasına ya da GEREKÇELİ muafiyete sahiptir")
    void everyTableIsCoveredByPolicyOrJustifiedExemption() {
        Set<String> covered = new HashSet<>(RetentionCatalog.tables().stream().map(String::toLowerCase).toList());
        Set<String> exempt = new HashSet<>(EXEMPT.keySet());

        List<String> uncovered = new ArrayList<>();
        for (String table : allPersistedTables()) {
            String t = table.toLowerCase();
            if (!covered.contains(t) && !exempt.contains(t)) uncovered.add(t);
        }

        assertThat(uncovered)
                .as("Saklama politikası OLMAYAN tablo(lar) bulundu. RetentionCatalog'a bir satır ekleyin "
                    + "ya da RetentionCoverageTest.EXEMPT'e GEREKÇESİYLE muafiyet yazın: %s", uncovered)
                .isEmpty();
    }

    @Test
    @DisplayName("Muafiyetlerin hepsi gerekçelidir ve gerçekten var olan tabloları işaret eder")
    void exemptionsAreJustifiedAndReal() {
        assertThat(EXEMPT.values()).allSatisfy(reason ->
                assertThat(reason).as("Gerekçesiz muafiyet olamaz").isNotBlank());

        Set<String> real = new HashSet<>(allPersistedTables().stream().map(String::toLowerCase).toList());
        List<String> stale = EXEMPT.keySet().stream().map(String::toLowerCase)
                .filter(t -> !real.contains(t)).sorted().toList();
        assertThat(stale).as("Artık var olmayan tablolar muafiyet listesinde duruyor: %s", stale).isEmpty();
    }

    @Test
    @DisplayName("Katalog tutarlı: id'ler tekil, süreli kuralların ayar anahtarı var, tabanlar makul")
    void catalogIsInternallyConsistent() {
        List<String> ids = RetentionCatalog.ALL.stream().map(RetentionPolicy::id).toList();
        assertThat(ids).as("politika id'leri tekil olmalı").doesNotHaveDuplicates();

        for (RetentionPolicy p : RetentionCatalog.executable()) {
            assertThat(p.where()).as("%s: WHERE gövdesi zorunlu", p.id()).isNotBlank();
            if (p.mode() == RetentionPolicy.Mode.ORPHAN_ONLY) {
                assertThat(p.timeColumn()).as("%s: öksüz kuralda zaman kolonu olmamalı", p.id()).isNull();
            } else {
                assertThat(p.timeColumn()).as("%s: zaman kolonu zorunlu", p.id()).isNotBlank();
                assertThat(p.settingKey()).as("%s: süreli kural ayarlanabilir olmalı", p.id()).isNotBlank();
                assertThat(p.defaultDays()).as("%s: varsayılan negatif olamaz", p.id()).isNotNegative();
                if (!p.zeroMeansNever()) {
                    assertThat(p.minDays()).as("%s: taban 1'den küçük olamaz", p.id()).isGreaterThanOrEqualTo(1);
                    assertThat(p.defaultDays()).as("%s: varsayılan tabanın altında olamaz", p.id())
                            .isGreaterThanOrEqualTo(p.minDays());
                }
            }
            assertThat(p.rationale()).as("%s: gerekçe zorunlu (dokümana basılır)", p.id()).isNotBlank();
        }
    }

    @Test
    @DisplayName("Katalogdaki her ayar anahtarı AppSettingsCatalog'da da tanımlıdır (canlı düzenlenebilir)")
    void everySettingKeyIsInAppSettingsCatalog() {
        Set<String> known = new HashSet<>(
                com.sitemonitor.service.AppSettingsCatalog.ALL.stream()
                        .map(com.sitemonitor.service.AppSettingsCatalog.Setting::key).toList());
        List<String> missing = RetentionCatalog.configurable().stream()
                .map(RetentionPolicy::settingKey)
                .filter(k -> !known.contains(k))
                .distinct().sorted().toList();
        assertThat(missing).as("AppSettingsCatalog'a eklenmemiş anahtarlar: %s", missing).isEmpty();
    }

    @Test
    @DisplayName("Nabız olayları: 90 gün yaş kuralı (kendi anahtarı — sistem nabzınınki DEĞİL), öksüz kuralı, Kontrol Geçmişi eşlemesi")
    void heartbeatEventsPolicies() {
        RetentionPolicy age = RetentionCatalog.byId("heartbeat-events").orElseThrow();
        assertThat(age.table()).isEqualTo("heartbeat_events");
        assertThat(age.timeColumn()).isEqualTo("received_at");
        assertThat(age.settingKey()).isEqualTo(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_RETENTION_DAYS)
                .isNotEqualTo("site.monitor.heartbeat.retention-days");   // sistem nabzı (system_heartbeat) — ilgisiz
        assertThat(age.defaultDays()).isEqualTo(com.sitemonitor.service.heartbeat.HeartbeatSettings.DEFAULT_RETENTION_DAYS);
        assertThat(age.minDays()).isEqualTo(com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_RETENTION_DAYS);
        assertThat(age.batched()).as("yüksek hacimli seri → parçalı silme").isTrue();
        assertThat(age.mode()).isEqualTo(RetentionPolicy.Mode.AGE);

        RetentionPolicy orphan = RetentionCatalog.byId("heartbeat-events-orphan").orElseThrow();
        assertThat(orphan.mode()).isEqualTo(RetentionPolicy.Mode.ORPHAN_ONLY);
        assertThat(orphan.where()).contains("heartbeat_monitors").contains("heartbeat_events.monitor_id");

        assertThat(RetentionCatalog.policyIdForHistoryKind("heartbeat")).isEqualTo("heartbeat-events");
        assertThat(RetentionCatalog.byId("system-heartbeat").orElseThrow().settingKey())
                .as("eski sistem nabzı anahtarı yerinde").isEqualTo("site.monitor.heartbeat.retention-days");
    }

    /** @Entity sınıflarının tablo adları + raw-DDL tablolar. */
    private static List<String> allPersistedTables() {
        List<String> out = new ArrayList<>(RAW_DDL_TABLES);
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        for (BeanDefinition bd : scanner.findCandidateComponents("com.sitemonitor.model")) {
            try {
                Class<?> c = Class.forName(bd.getBeanClassName());
                Table t = c.getAnnotation(Table.class);
                out.add(t != null && !t.name().isBlank() ? t.name() : camelToSnake(c.getSimpleName()));
            } catch (ClassNotFoundException ignored) { /* sınıf yüklenemezse atla */ }
        }
        return out;
    }

    /** @Table yoksa Hibernate varsayılanı: CamelCase → snake_case. */
    private static String camelToSnake(String s) {
        return s.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }
}
