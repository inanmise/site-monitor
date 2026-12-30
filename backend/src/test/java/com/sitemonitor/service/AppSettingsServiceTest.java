package com.sitemonitor.service;

import com.sitemonitor.repository.AppSettingRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * AppSettingsService — DB override'larının tipli getter'lara/getCatalogForClient'a yansıması,
 * katalog dışı key reddi ve tip doğrulama. @DataJpaTest (H2) + servisi @Import ile yükler.
 */
@DataJpaTest
@Import(AppSettingsService.class)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "site.monitor.scheduler.stale-minutes=65",
        "logging.level.com.sitemonitor=DEBUG",
        // Görev havuzu çapraz kuralı yalnız ÜÇÜ de çözülünce çalışır; src/test/resources/application.properties
        // ana dosyayı gölgeler ve bu anahtarları taşımaz → burada prod varsayılanlarıyla verilir.
        "site.monitor.executor.core-size=20",
        "site.monitor.executor.max-size=50",
        "site.monitor.executor.queue-capacity=5000",
        // Aralık dışı ortam değeri (teknik hata raporu onay hatırlatması 1–14): kayıtlı varsayılanın onu ezdiğini gösterir
        "site.monitor.tech-error-report.approval-reminder-days=40",
        // Aralık dışı ortam değeri (elle k6 sonuç beklemesi 1–90 sn): OKUMADA kırpılır (prod kapısı incelemesi 2026-11-15)
        "site.monitor.scripted.manual-wait-seconds=500"
})
class AppSettingsServiceTest {

    @Autowired AppSettingsService service;
    @Autowired AppSettingRepository repo;

    private Map<String, Object> values(String key, Object val) {
        Map<String, Object> inner = new HashMap<>();
        inner.put(key, val);
        Map<String, Object> body = new HashMap<>();
        body.put("values", inner);
        return body;
    }

    @Test
    @DisplayName("save → getString override'ı döner; boş değer override'ı kaldırır")
    void save_overridesString() {
        service.save(values("site.monitor.app.base-url", "https://prod.example.com"), "admin");
        assertThat(service.getString("site.monitor.app.base-url", "fallback"))
                .isEqualTo("https://prod.example.com");

        service.save(values("site.monitor.app.base-url", ""), "admin");
        assertThat(service.getString("site.monitor.app.base-url", "fallback")).isEqualTo("fallback");
    }

    @Test
    @DisplayName("tipli getter'lar: int/double/bool override")
    void typedGetters() {
        service.save(values("site.monitor.network.min-errors", "7"), "admin");
        service.save(values("site.monitor.network.error-rate-threshold", "0.8"), "admin");
        service.save(values("site.monitor.uptime.alert-enabled", "false"), "admin");
        assertThat(service.getInt("site.monitor.network.min-errors", 3)).isEqualTo(7);
        assertThat(service.getDouble("site.monitor.network.error-rate-threshold", 0.5)).isEqualTo(0.8);
        assertThat(service.getBoolean("site.monitor.uptime.alert-enabled", true)).isFalse();
    }

    @Test
    @DisplayName("override yoksa Environment varsayılanı (stale-minutes) okunur")
    void defaultFromEnvironment() {
        assertThat(service.getInt("site.monitor.scheduler.stale-minutes", 999)).isEqualTo(65);
    }

    @Test
    @DisplayName("r177 ikinci tur O-1: sorgu izlemesinin yerel saat dilimi yalnız IANA adı; geçersiz → alan hatası dbquery_local_timezone")
    void dbqueryLocalTimezoneValidated() {
        String key = com.sitemonitor.service.dbquery.DbQueryCheckerService.KEY_LOCAL_TIMEZONE;
        service.save(values(key, "UTC"), "admin");
        assertThat(service.getString(key, null)).isEqualTo("UTC");
        for (String bad : new String[]{"Mars/Olympus", "+03:00", "europe/istanbul "}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin")).as(bad)
                    .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                            e -> assertThat(e.getMessage()).isNotBlank());
        }
        assertThat(service.getString(key, null)).as("reddedilen değer yazılmadı").isEqualTo("UTC");
    }

    @Test
    @DisplayName("Tür bazlı yeniden uyarı (2026-10-01): 0 ya da 15–10080 dk kaydedilir, aralık dışı 400; varsayılan 0")
    void realertMinutes_rangeValidated() {
        String key = "site.monitor.realert.http-minutes";
        assertThat(service.getInt(key, 0)).isZero();
        service.save(values(key, "15"), "admin");
        assertThat(service.getInt(key, 0)).isEqualTo(15);
        service.save(values(key, "0"), "admin");
        assertThat(service.getInt(key, -1)).isZero();
        for (String bad : new String[]{"14", "10081", "-5"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin")).as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(service.getInt(key, -1)).as("reddedilen değer yazılmadı").isZero();
    }

    @Test
    @DisplayName("teknik hata raporu (12. sürüm, E21): posta sınırı 5–50, gövde bütçesi 0–20 ve gövde < sınır — hangi uçtan yazılırsa yazılsın; reddedilen değer yazılmaz")
    void techErrorMailLimits_crossField() {
        String max = "site.monitor.tech-error-report.max-mail-mb";
        String inline = "site.monitor.tech-error-report.mail-inline-mb";
        try {
            service.save(values(max, "10"), "admin");
            service.save(values(inline, "8"), "admin");
            assertThatThrownBy(() -> service.save(values(inline, "10"), "admin")).as("gövde = sınır").isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.save(values(max, "8"), "admin")).as("sınır = gövde").isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.save(values(max, "51"), "admin")).as("aralık dışı").isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.save(values("site.monitor.tech-error-report.reminder-day", "29"), "admin"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(service.getInt(max, 0)).isEqualTo(10);
            assertThat(service.getInt(inline, 0)).isEqualTo(8);
        } finally {
            service.save(values(inline, ""), "admin");
            service.save(values(max, ""), "admin");
        }
    }

    @Test
    @DisplayName("inceleme 2026-10-18 (2. tur): aralık dışı ortam değeri (40) yerine KAYDEDİLEN varsayılan (3) override olarak saklanır — ortam değeri artık uygulanmaz, aralık dışı not kalkar")
    void techErrorOutOfRangeEnv_savedDefaultIsStored() {
        String key = com.sitemonitor.service.techerror.TechErrorReportSettings.KEY_APPROVAL_REMINDER_DAYS;
        var range = com.sitemonitor.service.techerror.TechErrorReportSettings.APPROVAL_REMINDER_DAYS;
        try {
            assertThat(service.getOverride(key)).isNull();
            var before = com.sitemonitor.service.techerror.TechErrorReportSettings.outOfRange(service, range);
            assertThat(before).isNotNull();
            assertThat(before.source()).isEqualTo("env");
            assertThat(before.value()).isEqualTo("40");
            // Kart varsayılanı (3, etkin değerle aynı sayı) gönderir: yazılır — "aynı değer" diye atılmaz
            service.save(values(key, "3"), "admin");
            assertThat(service.getOverride(key)).isEqualTo("3");
            assertThat(repo.findBySettingKey(key)).hasValueSatisfying(r -> assertThat(r.getValue()).isEqualTo("3"));
            assertThat(com.sitemonitor.service.techerror.TechErrorReportSettings.outOfRange(service, range)).isNull();
            assertThat(com.sitemonitor.service.techerror.TechErrorReportSettings.liveInt(service, range, 40)).isEqualTo(3);
            assertThat(com.sitemonitor.service.techerror.TechErrorReportSettings.effectiveInt(service, range)).isEqualTo(3);
        } finally {
            service.save(values(key, ""), "admin");
        }
    }

    @Test
    @DisplayName("katalog dışı key reddedilir")
    void unknownKey_throws() {
        assertThatThrownBy(() -> service.save(values("some.random.key", "x"), "admin"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("tip doğrulama: geçersiz int ve geçersiz enum reddedilir")
    void typeValidation_throws() {
        assertThatThrownBy(() -> service.save(values("site.monitor.network.min-errors", "abc"), "admin"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.save(values("logging.level.com.sitemonitor", "VERBOSE"), "admin"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("getCatalogForClient tüm katalog key'lerini + override durumunu döner")
    void catalogForClient() {
        service.save(values("site.monitor.system-admin.email", "ops@example.com"), "admin");
        List<Map<String, Object>> cat = service.getCatalogForClient();
        assertThat(cat).hasSize(AppSettingsCatalog.ALL.size());
        Map<String, Object> email = cat.stream()
                .filter(m -> "site.monitor.system-admin.email".equals(m.get("key"))).findFirst().orElseThrow();
        assertThat(email.get("value")).isEqualTo("ops@example.com");
        assertThat(email.get("overridden")).isEqualTo(true);
        // enum girişinde options yer alır
        Map<String, Object> logLevel = cat.stream()
                .filter(m -> "logging.level.com.sitemonitor".equals(m.get("key"))).findFirst().orElseThrow();
        assertThat(logLevel.get("options")).isEqualTo(List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR"));
    }

    // 2026-09-10: uyum onayı anahtarları katalogda YOKTU → gerçek save "Bilinmeyen ayar" atıyordu
    // (controller testi settingsService'i mock'ladığı için görünmüyordu).
    @org.junit.jupiter.api.Test
    void save_retentionApprovalKey_isKnownForEveryPolicy() {
        for (com.sitemonitor.service.retention.RetentionPolicy p : com.sitemonitor.service.retention.RetentionCatalog.ALL) {
            String key = AppSettingsCatalog.RETENTION_APPROVAL_PREFIX + p.id();
            org.assertj.core.api.Assertions.assertThat(AppSettingsCatalog.byKey(key))
                    .as("onay anahtarı katalogda olmalı: " + key).isNotNull();
            org.assertj.core.api.Assertions.assertThatCode(() -> service.save(values(key, "admin|2026-09-10T00:00:00|uygundur"), "admin"))
                    .as("gerçek save bilinmeyen-ayar atmamalı: " + key).doesNotThrowAnyException();
        }
    }

    // ── 2026-09-10: görev havuzu (executor) canlı ayar — alanlar-arası kural + değişiklik olayı ──

    @org.springframework.boot.test.context.TestConfiguration
    static class EventProbe {
        static final java.util.List<AppSettingsChangedEvent> EVENTS =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        @org.springframework.context.event.EventListener
        void on(AppSettingsChangedEvent ev) { EVENTS.add(ev); }
    }

    @Test
    @DisplayName("A6 (2026-11-15): alan adı kurtarma aralığı 0 (pasif) ya da 10000–3600000 ms; dışı 400 field, yazılmaz")
    void domainRecoveryInterval_bounds() {
        for (String bad : new String[]{"5000", "-1", "3600001"}) {
            assertThatThrownBy(() -> service.save(values("site.monitor.domain.recovery-interval-ms", bad), "admin"))
                    .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class);
        }
        assertThat(repo.findBySettingKey("site.monitor.domain.recovery-interval-ms")).isEmpty();
        assertThat(service.getInt("site.monitor.domain.recovery-interval-ms", 60000)).isEqualTo(60000);   // reddedilen değer yazılmadı
        service.save(values("site.monitor.domain.recovery-interval-ms", "0"), "admin");
        assertThat(service.getInt("site.monitor.domain.recovery-interval-ms", -1)).isZero();
        service.save(values("site.monitor.domain.recovery-interval-ms", "120000"), "admin");
        assertThat(service.getInt("site.monitor.domain.recovery-interval-ms", -1)).isEqualTo(120000);
    }

    @Test
    @DisplayName("S1 madde 12: ara sertifika bildirim eşiği 1–365 dışında 400 (alan cert_intermediate_notice_days); sınırlar kaydedilir")
    void intermediateNoticeDays_bounds() {
        String key = com.sitemonitor.service.certexpiry.IntermediateExpiryNotifier.KEY_DAYS;
        for (String bad : new String[]{"0", "366", "-5"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin"))
                    .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                            e -> assertThat(e.getMessage()).contains("1–365"));
        }
        assertThat(repo.findBySettingKey(key)).isEmpty();
        service.save(values(key, "1"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(1);
        service.save(values(key, "365"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(365);
    }

    @Test
    @DisplayName("Kuantum geçişi (paket E): geri sayım eşikleri virgüllü 1–365; bozuk değer 400 alan pqc_countdown_days")
    void pqcCountdownDays_validated() {
        String key = com.sitemonitor.service.crypto.PqcNoticeService.KEY_COUNTDOWN_DAYS;
        for (String bad : new String[]{"0", "366", "90,abc", ",", "90;60"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin"))
                    .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                            e -> assertThat(e.getFields()).containsKey("pqc_countdown_days"));
        }
        assertThat(repo.findBySettingKey(key)).isEmpty();
        service.save(values(key, "120, 30,7"), "admin");
        assertThat(service.getString(key, "")).isEqualTo("120, 30,7");
    }

    @Test
    @DisplayName("Kuantum geçişi (paket F2): takım hedefi 0–100 tam sayı; bozuk değer 400 alan pqc_team_target")
    void pqcTeamTarget_validated() {
        String key = com.sitemonitor.service.crypto.PqcTeamScore.KEY_TARGET;
        for (String bad : new String[]{"-1", "101", "abc", "9.5"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin"))
                    .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                            e -> assertThat(e.getFields()).containsKey("pqc_team_target"));
        }
        assertThat(repo.findBySettingKey(key)).isEmpty();
        service.save(values(key, "0"), "admin");
        assertThat(service.getInt(key, -1)).isZero();
        service.save(values(key, "100"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(100);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("K-D: iç hedef tarihi — gerçek gün, en çok 1 yıl geri, Chrome gününden sonra değil; boş kaldırır")
    void pqcInternalTargetDate_validated() {
        String key = com.sitemonitor.service.crypto.PqcTarget.KEY;
        for (String bad : new String[]{"2027-02-30", "31.01.2027", "abc", "2027-03-16", "2020-01-01"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin"))
                    .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                            e -> assertThat(e.getFields()).containsKey("pqc_internal_target_date"));
        }
        assertThat(repo.findBySettingKey(key)).isEmpty();
        service.save(values(key, "2027-03-15"), "admin");
        assertThat(service.getString(key, "")).isEqualTo("2027-03-15");
        service.save(values(key, ""), "admin");
        assertThat(com.sitemonitor.service.crypto.PqcTarget.internal(service)).isNull();
    }

    @Test
    @DisplayName("Nabız izleme (2026-11-26): tam sayı ayarları aralık dışında 400 (alan = tam anahtar), sınır değerler kaydedilir")
    void heartbeatRanges() {
        record R(String key, int min, int max) {}
        java.util.List<R> rs = java.util.List.of(
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_IP_PER_MINUTE, 10, 10_000),
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MONITOR_PER_MINUTE, 1, 600),
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_AUTH_FAIL, 5, 1000),
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MAX_MESSAGE, 0, 500),
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_SILENCE_MINUTES, 0, 240),
                new R(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MAX_KEY_OVERLAP_HOURS, 0, 168));
        assertThat(AppSettingsService.HEARTBEAT_RANGES.keySet()).as("her tam sayı nabız ayarının aralığı var")
                .containsExactlyInAnyOrderElementsOf(rs.stream().map(R::key).toList());
        for (R r : rs) {
            for (int bad : new int[]{r.min() - 1, r.max() + 1}) {
                assertThatThrownBy(() -> service.save(values(r.key(), String.valueOf(bad)), "admin"))
                        .as("%s = %d", r.key(), bad)
                        .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                                ex -> assertThat(ex.getFields()).containsKey(r.key()))
                        .hasMessageContaining(String.valueOf(r.min())).hasMessageContaining(String.valueOf(r.max()));
            }
            assertThat(repo.findBySettingKey(r.key())).as("reddedilen değer yazılmadı: %s", r.key()).isEmpty();
            service.save(values(r.key(), String.valueOf(r.min())), "admin");
            assertThat(service.getInt(r.key(), -99)).isEqualTo(r.min());
            service.save(values(r.key(), String.valueOf(r.max())), "admin");
            assertThat(service.getInt(r.key(), -99)).isEqualTo(r.max());
            service.save(values(r.key(), ""), "admin");   // boş = varsayılana dön
        }
        // Sayı olmayan değeri genel INT kuralı söyler; BOOL anahtarları aralık kuralına girmez
        assertThatThrownBy(() -> service.save(values(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_IP_PER_MINUTE, "abc"), "admin"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("site.monitor.heartbeat.ip-per-minute");
        service.save(values(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_INGEST_ENABLED, "false"), "admin");
        assertThat(service.getBoolean(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_INGEST_ENABLED, true)).isFalse();
        service.save(values(com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_INGEST_ENABLED, ""), "admin");
    }

    @Test
    @DisplayName("elle k6 sonuç beklemesi: kayıtta 1–90 dışı 400 (alan hatası); okumada aralık dışı ortam değeri 90'a kırpılır")
    void scriptedManualWait_boundsAndReadClamp() {
        String key = ScriptedCheckerService.MANUAL_WAIT_KEY;
        // Ortam değeri 500 → okuyan her yer (anahtarı doğrudan okuyan tetik ucu dahil) 90 görür: uç istemcinin 120 sn'lik
        // yazma sınırından önce yanıt verir
        assertThat(service.getInt(key, 25)).isEqualTo(ScriptedCheckerService.MANUAL_WAIT_MAX_SEC);
        assertThat(ScriptedCheckerService.manualWaitSeconds(service)).isEqualTo(90);
        for (String bad : new String[]{"0", "-5", "91", "600"}) {
            assertThatThrownBy(() -> service.save(values(key, bad), "admin"))
                    .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class)
                    .hasMessageContaining("90");
        }
        assertThat(repo.findBySettingKey(key)).isEmpty();
        service.save(values(key, "90"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(90);
        service.save(values(key, "1"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(1);
        service.save(values(key, "30"), "admin");
        assertThat(service.getInt(key, -1)).isEqualTo(30);
        // Başka bir tam sayı anahtarı kırpılmaz (kırpma yalnız listedeki anahtarlarda)
        assertThat(service.getInt("site.monitor.tech-error-report.approval-reminder-days", -1)).isGreaterThan(0);
    }

    @Test
    @DisplayName("executor: core > max tek başına tip-geçerli olsa da BİRLİKTE reddedilir; hiçbir satır yazılmaz")
    void executor_crossFieldValidation_rejectsAtomically() {
        // properties: core 20 / max 50 / queue 5000. core=70 → max(50) < core → red
        assertThatThrownBy(() -> service.save(values("site.monitor.executor.core-size", "70"), "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-size");
        assertThat(repo.findBySettingKey("site.monitor.executor.core-size")).isEmpty();
        assertThat(service.getInt("site.monitor.executor.core-size", -1)).isEqualTo(20);

        // İkisi birlikte gelirse (70/90) geçerli — tek istekte tutarlı çift kabul edilir
        Map<String, Object> inner = new HashMap<>();
        inner.put("site.monitor.executor.core-size", "70");
        inner.put("site.monitor.executor.max-size", "90");
        Map<String, Object> body = new HashMap<>();
        body.put("values", inner);
        service.save(body, "admin");
        assertThat(service.getInt("site.monitor.executor.core-size", -1)).isEqualTo(70);
        assertThat(service.getInt("site.monitor.executor.max-size", -1)).isEqualTo(90);

        // Kuyruk 0 reddedilir
        assertThatThrownBy(() -> service.save(values("site.monitor.executor.queue-capacity", "0"), "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("queue-capacity");
    }

    @Test
    @DisplayName("save → AppSettingsChangedEvent yayınlanır (değişen anahtarlarla, source=save)")
    void save_publishesChangedEvent() {
        EventProbe.EVENTS.clear();
        service.save(values("site.monitor.executor.queue-capacity", "6000"), "admin");
        assertThat(EventProbe.EVENTS).hasSize(1);
        AppSettingsChangedEvent ev = EventProbe.EVENTS.get(0);
        assertThat(ev.source()).isEqualTo("save");
        assertThat(ev.changedKeys()).containsExactly("site.monitor.executor.queue-capacity");
        assertThat(ev.touches("site.monitor.executor.queue-capacity")).isTrue();
        assertThat(ev.touches("site.monitor.app.base-url")).isFalse();
    }

    // ── 2026-09-10: kapsamlı müdür (AD ADMIN) Ayarlar'a girer; GLOBAL_ONLY anahtarlar ona kapalı ──

    private static void bindScopedAdminRequest() {
        org.springframework.mock.web.MockHttpSession s = new org.springframework.mock.web.MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("viewTeamIds", new java.util.ArrayList<>(List.of(3L)));
        org.springframework.mock.web.MockHttpServletRequest req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setSession(s);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
    }

    @org.junit.jupiter.api.AfterEach
    void resetRequest() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("müdür: GLOBAL_ONLY anahtar (SSRF izni) 403 — satır yazılmaz; operasyonel anahtar (stale-minutes) kaydedilir")
    void scopedAdmin_globalOnlyRejected_operationalAllowed() {
        bindScopedAdminRequest();
        assertThatThrownBy(() -> service.save(values("site.monitor.monitoring.allow-internal-targets", "true"), "mudur"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("allow-internal-targets");
        assertThat(repo.findBySettingKey("site.monitor.monitoring.allow-internal-targets")).isEmpty();

        service.save(values("site.monitor.scheduler.stale-minutes", "90"), "mudur");
        assertThat(service.getInt("site.monitor.scheduler.stale-minutes", -1)).isEqualTo(90);
    }

    @Test
    @DisplayName("BO6: müdür LDAP müdür-niteliği / budama / tazeleme ayarlarını KAYDEDEMEZ (403, satır yazılmaz); global admin kaydeder")
    void scopedAdmin_cannotChangeLdapAuthorisationInputs() {
        bindScopedAdminRequest();
        for (String[] kv : new String[][]{
                {"site.monitor.ldap.manager-attributes", "description,manager"},
                {"site.monitor.ldap.prune-unsupported-teams", "false"},
                {"site.monitor.ldap.manager-refresh-hours", "1"}}) {
            assertThatThrownBy(() -> service.save(values(kv[0], kv[1]), "mudur"))
                    .as(kv[0]).isInstanceOf(SecurityException.class);
            assertThat(repo.findBySettingKey(kv[0])).as(kv[0]).isEmpty();
        }

        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); // global (bağlam yok)
        service.save(values("site.monitor.ldap.manager-refresh-hours", "12"), "admin");
        assertThat(service.getInt("site.monitor.ldap.manager-refresh-hours", -1)).isEqualTo(12);
    }

    @Test
    @DisplayName("müdür: katalog GLOBAL_ONLY kalemlerini read_only=true, diğerlerini false işaretler; global admin için hepsi false")
    void catalog_readOnlyFlags_followScope() {
        bindScopedAdminRequest();
        Map<String, Map<String, Object>> byKey = new HashMap<>();
        for (Map<String, Object> m : service.getCatalogForClient()) byKey.put((String) m.get("key"), m);
        assertThat(byKey.get("site.monitor.userpush.url").get("global_only")).isEqualTo(true);
        assertThat(byKey.get("site.monitor.userpush.url").get("read_only")).isEqualTo(true);
        assertThat(byKey.get("site.monitor.scheduler.stale-minutes").get("global_only")).isEqualTo(false);
        assertThat(byKey.get("site.monitor.scheduler.stale-minutes").get("read_only")).isEqualTo(false);

        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); // global (bağlam yok)
        for (Map<String, Object> m : service.getCatalogForClient()) {
            assertThat(m.get("read_only")).as("global admin için kilit yok: " + m.get("key")).isEqualTo(false);
        }
    }

    @Test
    @DisplayName("2026-09-28: müdür saklama anahtarlarını (yasal saklama, süre) DEĞİŞTİREMEZ (403, değer korunur); global admin değiştirir")
    void scopedAdmin_cannotChangeRetention() {
        // global (bağlam yok) → mevcut değerleri kur
        service.save(values(com.sitemonitor.service.retention.RetentionCatalog.HOLD_KEY, "true"), "admin");
        service.save(values("site.monitor.activity.retention-days", "365"), "admin");
        try {
            bindScopedAdminRequest();
            assertThatThrownBy(() -> service.save(values(com.sitemonitor.service.retention.RetentionCatalog.HOLD_KEY, "false"), "mudur"))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("hold-enabled");
            assertThatThrownBy(() -> service.save(values("site.monitor.activity.retention-days", "30"), "mudur"))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> service.save(values("site.monitor.activity.retention-days", ""), "mudur"))
                    .as("override'ı kaldırmak da bir değişikliktir").isInstanceOf(SecurityException.class);
            assertThat(service.getBoolean(com.sitemonitor.service.retention.RetentionCatalog.HOLD_KEY, false)).isTrue();
            assertThat(service.getInt("site.monitor.activity.retention-days", -1)).isEqualTo(365);
        } finally {
            // Önbellek (overrides) bean'de yaşar, DB geri alınsa da diğer testlere sızmasın.
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            service.save(values(com.sitemonitor.service.retention.RetentionCatalog.HOLD_KEY, ""), "admin");
            service.save(values("site.monitor.activity.retention-days", ""), "admin");
        }
    }

    @Test
    @DisplayName("2026-09-28: müdür formun TAMAMINI gönderince DEĞİŞMEYEN GLOBAL_ONLY değeri yazma sayılmaz — kayıt geçer, satır yeniden yazılmaz")
    void scopedAdmin_unchangedGlobalOnlyValue_isNoOp() {
        service.save(values("site.monitor.failed-login.retention-days", "365"), "admin");
        try {
            bindScopedAdminRequest();
            // Giriş Anomalisi kaydının biçimi: operasyonel anahtar + aynı değerle geri gelen saklama süresi.
            Map<String, Object> inner = new HashMap<>();
            inner.put("site.monitor.network.min-errors", "11");
            inner.put("site.monitor.failed-login.retention-days", "365");
            service.save(Map.of("values", inner), "mudur");

            assertThat(service.getInt("site.monitor.network.min-errors", -1)).isEqualTo(11);
            assertThat(repo.findBySettingKey("site.monitor.failed-login.retention-days").orElseThrow().getUpdatedBy())
                    .as("değişmeyen GLOBAL_ONLY satırı müdür adına yeniden yazılmamalı").isEqualTo("admin");
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            service.save(values("site.monitor.failed-login.retention-days", ""), "admin");
            service.save(values("site.monitor.network.min-errors", ""), "admin");
        }
    }
}
