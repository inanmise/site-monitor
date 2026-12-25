package com.sitemonitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AuditEventCatalog} — olay türlerinin kanonik listesi ve KAPISI.
 *
 * <p>En kritik test {@link #everyEventTypeInCodeIsCatalogued()}: kodda yazılan ama katalogda
 * olmayan bir tür, arayüzde filtrelenemez ve TR/EN etiketi olmadan ham {@code SNAKE_CASE} olarak
 * görünür. Bu sürüklenme zaten yaşanmıştı — filtre listesi 158 türün yalnız 32'sini tanıyordu.
 */
class AuditEventCatalogTest {

    /** {@code recordAction("X", …)} / {@code recordSecurityEvent("X", …)} / … ilk argümanı.
     *  {@code recordOtp} (kodla giriş, 2026-10-02) de taranır — yeni bir OTP olayı katalogsuz kalamasın. */
    private static final Pattern RECORD_LITERAL = Pattern.compile(
            "record(?:Action|SecurityEvent|SystemEvent|TokenAction|Otp)\\(\\s*\"([A-Z][A-Z0-9_]{2,})\"");

    @Test
    @DisplayName("kodla giriş olayları (2026-10-02) katalogda ve AUTH kategorisinde; kod tarayıcısı recordOtp'yi de görür")
    void otpEventsAreAuth() {
        for (String t : List.of("LOGIN_OTP_REQUESTED", "LOGIN_OTP_DELIVERY_FAILED", "LOGIN_OTP_VERIFY_FAILED",
                "LOGIN_OTP_EXPIRED", "LOGIN_OTP_LOCKED", "LOGIN_METHODS_SETTINGS_SAVE")) {
            assertThat(AuditEventCatalog.contains(t)).as(t).isTrue();
            assertThat(AuditEventCatalog.categoryOf(t)).as(t).isEqualTo(AuditEventCatalog.AUTH);
        }
        assertThat(RECORD_LITERAL.matcher("auditService.recordOtp(\"LOGIN_OTP_LOCKED\", c)").find()).isTrue();
    }

    private static final Path MAIN = Path.of("src", "main", "java", "com", "sitemonitor");

    @Test
    @DisplayName("katalog boş değil ve tekil (aynı tür iki kez yazılmamış)")
    void catalogIsNonEmptyAndUnique() {
        assertThat(AuditEventCatalog.TYPES).hasSizeGreaterThan(100);
        assertThat(AuditEventCatalog.TYPES).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("KAPI: kodda yazılan HER olay türü katalogda olmalı")
    void everyEventTypeInCodeIsCatalogued() throws IOException {
        Set<String> inCode = new LinkedHashSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                Matcher m = RECORD_LITERAL.matcher(Files.readString(p, StandardCharsets.UTF_8));
                while (m.find()) inCode.add(m.group(1));
            }
        }

        assertThat(inCode).as("tarama hiçbir olay türü bulamadı — desen bozulmuş olabilir").isNotEmpty();

        List<String> missing = inCode.stream().filter(t -> !AuditEventCatalog.contains(t)).sorted().toList();
        assertThat(missing)
                .as("Katalogda OLMAYAN olay türleri yazılıyor. AuditEventCatalog.TYPES'a ekleyin; "
                  + "aksi halde bu türler arayüzde filtrelenemez ve etiketsiz kalır:%n%s", missing)
                .isEmpty();
    }

    @Test
    @DisplayName("kategori kuralı: özel önek genel önekten ÖNCE gelir")
    void categoryOf_specificBeforeGeneral() {
        // USER_PUSH_* bir entegrasyon ayarıdır, kullanıcı yönetimi değil.
        assertThat(AuditEventCatalog.categoryOf("USER_PUSH_SETTINGS")).isEqualTo(AuditEventCatalog.INTEGRATION);
        assertThat(AuditEventCatalog.categoryOf("USER_DELETE")).isEqualTo(AuditEventCatalog.USER);
        // CERT_INVENTORY_REPORT_* bir rapordur, sertifika olayı değil.
        assertThat(AuditEventCatalog.categoryOf("CERT_INVENTORY_REPORT_RUN")).isEqualTo(AuditEventCatalog.REPORT);
        assertThat(AuditEventCatalog.categoryOf("CERT_NOTE_ADD")).isEqualTo(AuditEventCatalog.CERTIFICATE);
    }

    @Test
    @DisplayName("2026-11-26: nöbet rutini olayları RAPOR (ONCALL_ → TAKIM kuralından önce); hepsi katalogda; nöbet çizelgesi TAKIM kalır")
    void oncallRoutineIsReport() throws Exception {
        for (java.lang.reflect.Field f : com.sitemonitor.service.oncallroutine.OnCallRoutineCodes.class.getFields()) {
            if (!f.getName().startsWith("AUDIT_")) continue;
            String t = (String) f.get(null);
            assertThat(AuditEventCatalog.contains(t)).as(t).isTrue();
            assertThat(AuditEventCatalog.categoryOf(t)).as(t).isEqualTo(AuditEventCatalog.REPORT);
        }
        assertThat(AuditEventCatalog.categoryOf("ONCALL_ROUTINE_TEMPLATE_SAVE")).isEqualTo(AuditEventCatalog.REPORT);
        assertThat(AuditEventCatalog.categoryOf("ONCALL_SCHEDULE_SAVE")).isEqualTo(AuditEventCatalog.TEAM);
    }

    @Test
    @DisplayName("güvenlik reddi kendi kategorisinde — nötr bir olay gibi görünmemeli")
    void categoryOf_deniedIsSecurity() {
        assertThat(AuditEventCatalog.categoryOf("ACCESS_DENIED")).isEqualTo(AuditEventCatalog.SECURITY);
        assertThat(AuditEventCatalog.categoryOf("CHANGE_LOG_DENIED")).isEqualTo(AuditEventCatalog.SECURITY);
        assertThat(AuditEventCatalog.categoryOf("CERT_HEALTH_DENIED")).isEqualTo(AuditEventCatalog.SECURITY);
        // Alarm akışı IP engeli / kaldırma: güvenlik; diğer alarm akışı olayları entegrasyon
        assertThat(AuditEventCatalog.categoryOf("ALARM_FEED_IP_BLOCKED")).isEqualTo(AuditEventCatalog.SECURITY);
        assertThat(AuditEventCatalog.categoryOf("ALARM_FEED_IP_UNBLOCKED")).isEqualTo(AuditEventCatalog.SECURITY);
        assertThat(AuditEventCatalog.categoryOf("ALARM_FEED_NEW_CALLER")).isEqualTo(AuditEventCatalog.INTEGRATION);
    }

    @Test
    @DisplayName("bilinmeyen tür OTHER'a düşer — bilinen bir kovaya SESSİZCE gizlenmez")
    void categoryOf_unknownIsOther() {
        assertThat(AuditEventCatalog.categoryOf("BRAND_NEW_THING")).isEqualTo("OTHER");
        assertThat(AuditEventCatalog.categoryOf(null)).isEqualTo("OTHER");
        assertThat(AuditEventCatalog.categoryOf("")).isEqualTo("OTHER");
    }

    @Test
    @DisplayName("kanal sırası (R14, 2026-10-17): TECH_ERROR_CHANNEL_REORDER katalogda ve rapor kategorisinde")
    void techErrorChannelReorderIsReport() {
        assertThat(AuditEventCatalog.contains("TECH_ERROR_CHANNEL_REORDER")).isTrue();
        assertThat(AuditEventCatalog.categoryOf("TECH_ERROR_CHANNEL_REORDER")).isEqualTo(AuditEventCatalog.REPORT);
    }

    @Test
    @DisplayName("kanal notları (2026-11-20): üç TECH_ERROR_CHANNEL_NOTE_* türü katalogda ve rapor kategorisinde")
    void techErrorChannelNotesAreReport() {
        for (String type : new String[] { "TECH_ERROR_CHANNEL_NOTE_SAVE", "TECH_ERROR_CHANNEL_NOTE_IMAGE_ADD",
                "TECH_ERROR_CHANNEL_NOTE_IMAGE_DELETE" }) {
            assertThat(AuditEventCatalog.contains(type)).as(type).isTrue();
            assertThat(AuditEventCatalog.categoryOf(type)).as(type).isEqualTo(AuditEventCatalog.REPORT);
        }
    }

    @Test
    @DisplayName("kaynak analizi bütçesi (2026-11, F1): PAGE_RESOURCE_BUDGET_SAVE katalogda ve İZLEME kategorisinde (tarama türleriyle aynı)")
    void pageResourceBudgetIsMonitor() {
        assertThat(AuditEventCatalog.contains("PAGE_RESOURCE_BUDGET_SAVE")).isTrue();
        assertThat(AuditEventCatalog.categoryOf("PAGE_RESOURCE_BUDGET_SAVE")).isEqualTo(AuditEventCatalog.MONITOR);
        assertThat(AuditEventCatalog.categoryOf("PAGE_RESOURCE_SCAN_RUN")).isEqualTo(AuditEventCatalog.MONITOR);
    }

    @Test
    @DisplayName("kaynak analizi görsel aracı (2026-11-14): PAGE_RESOURCE_IMAGE_DOWNLOAD katalogda ve İZLEME kategorisinde")
    void pageResourceImageDownloadIsMonitor() {
        assertThat(AuditEventCatalog.contains("PAGE_RESOURCE_IMAGE_DOWNLOAD")).isTrue();
        assertThat(AuditEventCatalog.categoryOf("PAGE_RESOURCE_IMAGE_DOWNLOAD")).isEqualTo(AuditEventCatalog.MONITOR);
    }

    @Test
    @DisplayName("denetim zinciri yeniden başlatma (2026-10-23): katalogda ve SİSTEM kategorisinde (arayüzdeki ev-system ile aynı)")
    void auditChainRestartIsSystem() {
        assertThat(AuditEventCatalog.contains(AuditService.EVENT_CHAIN_RESTART)).isTrue();
        assertThat(AuditEventCatalog.categoryOf(AuditService.EVENT_CHAIN_RESTART)).isEqualTo(AuditEventCatalog.SYSTEM);
        assertThat(AuditEventCatalog.categoryOf("AUDIT_EXPORT")).as("diğer AUDIT_ türleri veri kategorisinde kalır")
                .isEqualTo(AuditEventCatalog.DATA);
    }

    @Test
    @DisplayName("alarm iletimi (2026-11-05): ALERT_FORWARD_* katalogda ve erişim paylaşımıyla aynı (TAKIM) kategoride — ALERT_ (olay) değil")
    void alertForwardIsTeam() {
        for (String t : List.of("ALERT_FORWARD_CREATE", "ALERT_FORWARD_UPDATE", "ALERT_FORWARD_DELETE")) {
            assertThat(AuditEventCatalog.contains(t)).as(t).isTrue();
            assertThat(AuditEventCatalog.categoryOf(t)).as(t).isEqualTo(AuditEventCatalog.categoryOf("TEAM_ACCESS_GRANT_CREATE"))
                    .isEqualTo(AuditEventCatalog.TEAM);
        }
        assertThat(AuditEventCatalog.categoryOf("ALERT_ACKNOWLEDGE")).isEqualTo(AuditEventCatalog.INCIDENT);
    }

    @Test
    @DisplayName("nabız izleme (2026-11-26): anahtar yenileme / eski anahtarı kapatma katalogda ve İZLEME kategorisinde; ret olayları yine GÜVENLİK")
    void heartbeatKeyEventsAreMonitor() {
        for (String t : List.of("HEARTBEAT_KEY_ROTATE", "HEARTBEAT_KEY_PREVIOUS_REVOKE")) {
            assertThat(AuditEventCatalog.contains(t)).as(t).isTrue();
            assertThat(AuditEventCatalog.categoryOf(t)).as(t).isEqualTo(AuditEventCatalog.MONITOR)
                    .isEqualTo(AuditEventCatalog.categoryOf("MONITOR_UPDATE"));
        }
        // Güvenlik reddi önekten önce gelir (uydurma bir *_DENIED türü bile GÜVENLİK sayılır)
        assertThat(AuditEventCatalog.categoryOf("HEARTBEAT_KEY_DENIED")).isEqualTo(AuditEventCatalog.SECURITY);
        // Sistem nabzı (System Health) olayı yok: HEARTBEAT_ öneki yalnız nabız izlemesinindir
        assertThat(AuditEventCatalog.TYPES.stream().filter(t -> t.startsWith("HEARTBEAT_")).toList())
                .containsExactlyInAnyOrder("HEARTBEAT_KEY_ROTATE", "HEARTBEAT_KEY_PREVIOUS_REVOKE", "HEARTBEAT_KEY_REVEAL");
        // 2026-12-25: anahtarı yeniden gösterme bir gizli değer açığa çıkarmadır → GÜVENLİK (k6 gizli değer gösterimi gibi)
        assertThat(AuditEventCatalog.categoryOf("HEARTBEAT_KEY_REVEAL")).isEqualTo(AuditEventCatalog.SECURITY)
                .isEqualTo(AuditEventCatalog.categoryOf("SCRIPTED_SECRET_REVEAL"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("veritabanı büyümesi (2026-11-13): analiz SİSTEM, kapasite kaydı AYAR")
    void dbGrowthEvents() {
        assertThat(AuditEventCatalog.contains("DB_HEALTH_ANALYSIS_RUN")).isTrue();
        assertThat(AuditEventCatalog.contains("DB_CAPACITY_SETTINGS_SAVE")).isTrue();
        assertThat(AuditEventCatalog.categoryOf("DB_HEALTH_ANALYSIS_RUN")).isEqualTo(AuditEventCatalog.SYSTEM);
        assertThat(AuditEventCatalog.categoryOf("DB_CAPACITY_SETTINGS_SAVE")).isEqualTo(AuditEventCatalog.SETTINGS);
        assertThat(AuditEventCatalog.categoryOf("DBQUERY_CONNECTION_CREATE")).isEqualTo(AuditEventCatalog.MONITOR);
    }

    @Test
    @DisplayName("katalogdaki hiçbir tür OTHER'da kalmamalı (kural her türü tanımalı)")
    void everyCatalogTypeHasRealCategory() {
        List<String> uncategorised = AuditEventCatalog.TYPES.stream()
                .filter(t -> "OTHER".equals(AuditEventCatalog.categoryOf(t)))
                .sorted().toList();

        assertThat(uncategorised)
                .as("Bu türler hiçbir kategori kuralına uymuyor — categoryOf'a kural ekleyin:%n%s", uncategorised)
                .isEmpty();
    }

    @Test
    @DisplayName("all(): her tür kategorisiyle döner, kategori sırası tanımlı")
    void all_pairsTypeWithCategory() {
        List<AuditEventCatalog.Event> all = AuditEventCatalog.all();
        assertThat(all).hasSameSizeAs(AuditEventCatalog.TYPES);
        assertThat(all).allSatisfy(e -> assertThat(e.category()).isNotBlank());
        assertThat(AuditEventCatalog.CATEGORY_ORDER).contains(AuditEventCatalog.AUTH, AuditEventCatalog.SECURITY);
    }
}
