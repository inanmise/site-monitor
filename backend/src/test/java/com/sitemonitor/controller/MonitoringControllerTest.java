package com.sitemonitor.controller;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.model.UptimeCheck;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.DnsCheckerService;
import com.sitemonitor.service.PortCheckerService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(MonitoringController.class)
// Kontrol Geçmişi v2 zarfı (resolve/clamp/envelope) GERÇEK servisle test edilir — mock'lanırsa
// kontrat testi mock'u test etmiş olur. Tek bağımlılığı AlertEventRepository zaten @MockitoBean.
@org.springframework.context.annotation.Import(com.sitemonitor.service.CheckHistoryService.class)
class MonitoringControllerTest {

    /**
     * Vade planı fixture'ı — UZAK gelecek.
     *
     * <p>Eskiden sabit "2026-10-15" yazıyordu ve iddia {@code renewal_overdue = false} idi.
     * Üretim tarafı bunu canlı {@code now()} ile karşılaştırdığı için 2026-10-16'dan itibaren
     * iddia düşüyor: ÜRETİM KODUNA TEK SATIR DOKUNULMADAN süit kırmızıya dönüyordu (kayan
     * pencereye karşı sabit fixture = zaman bombası). Doğru yazım emsali
     * WeeklyAvailabilityReportServiceTest: "2000-01-01" — hep geçmiş, güvenli yön.
     */
    private static final String FUTURE_PLAN_DATE = "2099-01-15";


    @Autowired MockMvc mvc;

    /** Saklama süreleri katalogdan okunur; kontrat testinde mock yeter (varsayılan 0 → fallback kullanılır). */
    @MockitoBean com.sitemonitor.service.retention.RetentionService retentionService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;
    @MockitoBean com.sitemonitor.service.ActivityLogService activityLog;
    @MockitoBean com.sitemonitor.service.AuditService auditService;
    @MockitoBean com.sitemonitor.service.MonitorHistoryService monitorHistory;
    @MockitoBean com.sitemonitor.repository.MonitorChangeLogRepository changeLogRepo;

    @MockitoBean LatestCheckRepository latestCheckRepo;
    @MockitoBean CertificateInventoryRepository inventoryRepo;
    @MockitoBean CertificateCheckRepository certCheckRepo;
    @MockitoBean UptimeCheckRepository uptimeCheckRepo;
    @MockitoBean com.sitemonitor.service.MonitoringGroupService monitoringGroupService;
    @MockitoBean PortMonitorRepository portMonitorRepo;
    @MockitoBean PortCheckRepository portCheckRepo;
    @MockitoBean PortCheckerService portChecker;
    @MockitoBean DnsMonitorRepository dnsMonitorRepo;
    @MockitoBean DnsRecordRepository dnsRecordRepo;
    @MockitoBean DnsCheckerService dnsChecker;
    @MockitoBean CertificateService certificateService;
    @MockitoBean com.sitemonitor.service.PermissionService permissionService;

    @MockitoBean KeywordMonitorRepository keywordMonitorRepo;
    /** O7: keyword özel başlıkları şifreli saklanıyor; denetleyici düz değeri bu servisten alır. */
    @MockitoBean com.sitemonitor.service.KeywordHeaderSecrets keywordHeaderSecrets;
    @MockitoBean KeywordResultRepository keywordResultRepo;
    @MockitoBean com.sitemonitor.service.KeywordCheckerService keywordChecker;
    /** kw-be2 Aşama 2: içerik değişimi temeli (alan enjeksiyonu; varsayılan cevaplar = temel yok). */
    @MockitoBean com.sitemonitor.service.keyword.content.KeywordChangeBaselineService keywordBaselines;
    /** Dinamik taban çizgisi yapılandırması (alan enjeksiyonu; hata taraması 2026-11-13 #5 / #7). */
    @MockitoBean com.sitemonitor.service.baseline.BaselineConfigService baselineConfigService;
    @MockitoBean PingMonitorRepository pingMonitorRepo;
    @MockitoBean PingCheckRepository pingCheckRepo;
    @MockitoBean com.sitemonitor.service.PingCheckerService pingChecker;
    @MockitoBean HttpMonitorRepository httpMonitorRepo;
    @MockitoBean HttpCheckRepository httpCheckRepo;
    @MockitoBean com.sitemonitor.service.HttpCheckerService httpChecker;
    @MockitoBean DomainMonitorRepository domainMonitorRepo;
    @MockitoBean DomainCheckRepository domainCheckRepo;
    @MockitoBean com.sitemonitor.service.DomainExpiryReminderService domainReminders;   // hatırlatmalar (2026-09-22, E)
    @MockitoBean com.sitemonitor.service.DomainRenewalPlanService domainRenewalPlans;   // yenileme planı (2026-09-22, H)
    @MockitoBean com.sitemonitor.service.MonitoringTagService monitoringTags;   // etiket kataloğu (2026-09-22)
    @MockitoBean com.sitemonitor.service.DomainCheckerService domainChecker;
    @MockitoBean com.sitemonitor.service.PublicSuffixService publicSuffixService;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean com.sitemonitor.service.EscalationService escalationService;
    /** Bağımsız Port/DNS kalıcı silmesi (2026-10-07) — servis kendi testinde (PermanentDeletionServiceTest) H2 ile sınanır. */
    @MockitoBean com.sitemonitor.service.PermanentDeletionService permanentDeletion;
    @MockitoBean com.sitemonitor.service.AppSettingsService appSettings;
    @MockitoBean com.sitemonitor.service.MonitoringOutageService monitoringOutageService;   // canlı teyit endpoint'i (2026-08-03)
    @MockitoBean com.sitemonitor.service.AlertKeyOwnershipService alertKeyOwnership;       // teyit listesi kapsamı (A4, 2026-09-28)
    @MockitoBean AlertEventRepository alertEventRepo;
    // Değişiklik geçmişi kapsamı ekip ÜYELERİNİ de sorar (TeamActorScope, 2026-09-25).
    @MockitoBean com.sitemonitor.repository.AppUserRepository appUserRepo;

    // 9. tür (sayfa-bütünlüğü) — controller alan-enjekte eder → @WebMvcTest slice'ında mock zorunlu.
    @MockitoBean com.sitemonitor.service.SchedulerService schedulerService;
    @MockitoBean PageMonitorRepository pageMonitorRepo;
    @MockitoBean PageCheckRepository pageCheckRepo;
    @MockitoBean PageResourceIssueRepository pageResourceIssueRepo;
    @MockitoBean com.sitemonitor.service.PageCheckerService pageChecker;
    @MockitoBean com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedMonitorRepo;
    @MockitoBean com.sitemonitor.repository.PageSpeedCheckRepository pageSpeedCheckRepo;
    @MockitoBean com.sitemonitor.repository.PageSpeedResourceRepository pageSpeedResourceRepo;
    @MockitoBean com.sitemonitor.service.PageSpeedCheckerService pageSpeedChecker;
    // 10. tür (senaryo/k6) — aynı desen: controller alan-enjekte eder → mock zorunlu.
    @MockitoBean com.sitemonitor.repository.ScriptedMonitorRepository scriptedMonitorRepo;
    @MockitoBean com.sitemonitor.repository.ScriptedCheckRepository scriptedCheckRepo;
    // k6 script sürüm geçmişi + otomatik taslak (controller alan enjeksiyonuyla kullanıyor).
    @MockitoBean com.sitemonitor.repository.ScriptedScriptVersionRepository scriptedVersionRepo;
    @MockitoBean com.sitemonitor.repository.ScriptedDraftRepository scriptedDraftRepo;
    @MockitoBean com.sitemonitor.service.ScriptedCheckerService scriptedChecker;
    @MockitoBean com.sitemonitor.service.ProxySettings proxySettings;
    @MockitoBean com.sitemonitor.service.SsrfGuard ssrfGuard;
    @MockitoBean com.sitemonitor.service.SecretCipher secretCipher;
    /** Bildirim gruplari: dilim baglami icin gerekli; stub YOK -> "hic grup yok" (birinci yasa). */
    @MockitoBean com.sitemonitor.repository.NotificationGroupRepository notificationGroupRepo;
    // Veritabanı sorgu izlemesi (11. tür, 2026-10-31): controller alanları required=false; dilimde sahte verilir
    @MockitoBean com.sitemonitor.repository.DbQueryMonitorRepository dbQueryMonitorRepo;
    @MockitoBean com.sitemonitor.repository.DbQueryCheckRepository dbQueryCheckRepo;
    // Nabız izleme (12. tür, 2026-11-26) — isteğe bağlı depolar (yoksa uçlar 503)
    @MockitoBean com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatMonitorRepo;
    @MockitoBean com.sitemonitor.repository.HeartbeatEventRepository heartbeatEventRepo;
    @MockitoBean com.sitemonitor.repository.DbQueryAlertRowsRepository dbQueryAlertRowsRepo;
    @MockitoBean com.sitemonitor.repository.DbConnectionProfileRepository dbConnectionRepo;
    @MockitoBean com.sitemonitor.service.dbquery.DbQueryCheckerService dbQueryChecker;
    @MockitoBean com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendar;
    /** "Sorguyu dene" / "Maliyeti denetle" saatlik küme sayacı (inceleme 2026-10-31, K3) — sahte: varsayılan "sınır yok". */
    @MockitoBean com.sitemonitor.service.dbquery.DbQueryTestQuota dbQueryTestQuota;
    /** SSH kuantum denetimi (kuantum geçişi paket K-B, 2026-12-24) — isteğe bağlı alan; dilimde sahte. */
    @MockitoBean com.sitemonitor.service.crypto.SshPqService sshPqService;

    @BeforeEach
    void stubTeamMap() {
        // Takım varlık denetimi (2026-09-28, O3): varsayılan 'takım var'; olmayan takım testleri kendi stub'ını verir.
        when(teamRepo.existsById(anyLong())).thenReturn(true);
        // Senaryo kaydetme yolu artık kaydetmeden önce script doğrulaması çağırıyor; mock varsayılanı
        // null döner ve NPE'ye yol açar. Zararsız (engellemeyen, uyarısız) bir sonuç stub'la.
        // ÜÇ argümanlı aşırı yükleme: süreç bütçesi (timeoutSeconds) de geçiliyor — ters bütçe
        // uyarısı ("istek timeout'u ≥ süreç bütçesi") ancak bu bilinirse üretilebiliyor.
        org.mockito.Mockito.lenient().when(scriptedChecker.validateScript(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics(null, java.util.List.of()));
        // Retention mock'u stub'sız 0 döner; geçmiş VE seri uçları "from"u saklama penceresine kırptığı
        // için 0 gün, istenen aralığı sıfıra indirip kova genişliğini bozardı. Gerçek varsayılan: 180.
        org.mockito.Mockito.lenient().when(retentionService.historyRetentionDays(
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(180);
        // İzleme uçları artık domain→takım map'ini buradan alıyor; boş map yeterli (team_name=null).
        when(certificateService.domainTeamNameMap()).thenReturn(java.util.Map.of());
        // teamNameMap() artık CertificateService.teamNamesById()'e (cache'li) delege ediyor.
        when(certificateService.teamNamesById()).thenReturn(java.util.Map.of());
        // Grup get-or-create artık merkezi servise gidiyor; testte ham adı (kanonik) geri döndür.
        when(monitoringGroupService.getOrCreateFor(any(), any(), any(), any()))
                .thenAnswer(i -> i.getArgument(2));
    }

    private MockHttpSession session(String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", role);
        return s;
    }

    @org.junit.jupiter.api.Nested
    @DisplayName("Dinamik taban hata taraması 2026-11-13 (#5 etkin takım, #7 geri yüklemede örnek temizliği)")
    class BaselineBugHunt20261113 {

        private MockHttpSession memberOf(Long teamId) {
            MockHttpSession s = sessionWithTeam("USER", teamId);
            s.setAttribute("viewTeamIds", List.of(teamId));
            s.setAttribute("manageTeamIds", List.of(teamId));
            return s;
        }

        /** Envanter-TÜREVİ Port satırı: saklanan takım 5, envanter kaydı sonradan takım 9'a taşınmış. */
        private com.sitemonitor.model.PortMonitor derivedPort() {
            com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
            m.setId(7L); m.setName("Ödeme portu"); m.setHost("pay.example.com"); m.setPort(443);
            m.setTeamId(5L); m.setStandalone(false); m.setActive(true);
            CertificateInventory moved = inv("pay.example.com");
            moved.setTeamId(9L);
            when(inventoryRepo.findByDomain("pay.example.com")).thenReturn(Optional.of(moved));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
            return m;
        }

        @Test
        @DisplayName("#5 GET: türev Port'ta yetki ETKİN takımdan (envanter) — yeni sahip okur, eski (saklanan) takım 403")
        void derivedPortGetUsesEffectiveTeam() throws Exception {
            derivedPort();
            when(baselineConfigService.view("port", 7L)).thenReturn(java.util.Map.of("enabled", false));
            mvc.perform(get("/api/monitoring/baseline/port/7").session(memberOf(9L))).andExpect(status().isOk());
            mvc.perform(get("/api/monitoring/baseline/port/7").session(memberOf(5L))).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("#5 PUT: yeni sahip kaydeder (aç↔kapa geçişi YALNIZ bu izlemenin olayını kapatır), eski takım 403 — hiçbir şey yazılmaz")
        void derivedPortPutUsesEffectiveTeam() throws Exception {
            derivedPort();
            when(baselineConfigService.save(eq("port"), eq(7L), any())).thenReturn(
                    new com.sitemonitor.service.baseline.BaselineConfigService.SaveResult(true, false, java.util.Map.of()));
            when(baselineConfigService.view("port", 7L)).thenReturn(java.util.Map.of("enabled", false));

            // Türev satırın etkin takımı (9) bu üyeye GÖRÜNMEZ → 404 (kapı incelemesi 2026-11-15: görünmeyen izleme yok sayılır)
            mvc.perform(put("/api/monitoring/baseline/port/7").session(memberOf(5L))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                    .andExpect(status().isNotFound());
            verify(baselineConfigService, never()).save(anyString(), anyLong(), any());

            mvc.perform(put("/api/monitoring/baseline/port/7").session(memberOf(9L))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                    .andExpect(status().isOk());
            verify(baselineConfigService).save(eq("port"), eq(7L), any());
            // Türev satırın alarm bağlamı takım damgası taşımaz → sahiplik izleme kimliğiyle (ownerCtxDual)
            verify(escalationService).resolveOpenAlertsSilently(eq("pay.example.com"),
                    eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_PORT_SLOW)), eq("Sistem (taban çizgisi değişti)"),
                    eq(java.util.Map.of("monitor_id", 7L)));
        }

        private com.sitemonitor.model.HttpMonitor http(String url) {
            com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
            m.setId(11L); m.setName("Ödeme"); m.setUrl(url); m.setTeamId(5L); m.setActive(true); m.setIntervalSeconds(60);
            when(httpMonitorRepo.findById(11L)).thenReturn(Optional.of(m));
            return m;
        }

        private void stubRestore(String snapshot) {
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(1L); r.setResourceKind("HTTP"); r.setResourceId(11L); r.setResourceName("Ödeme");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L); r.setSnapshot(snapshot);
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("HTTP", 11L, 0)).thenReturn(Optional.of(r));
        }

        @Test
        @DisplayName("#7 geri yükleme URL'yi (taban hedefini) değiştirirse yanıt-süresi örnekleri temizlenir (güncellemeyle aynı)")
        void restoreTargetChangeClearsSamples() throws Exception {
            http("https://yeni.example.com/");
            stubRestore("{\"url\":\"https://eski.example.com/\"}");
            mvc.perform(post("/api/monitoring/changes/http/11/0/restore").session(memberOf(5L))).andExpect(status().isOk());
            verify(baselineConfigService).clearSamples("http", 11L);
        }

        @Test
        @DisplayName("#7 hedefi değiştirmeyen geri yükleme (yalnız aralık) örneklere DOKUNMAZ")
        void restoreWithoutTargetChangeKeepsSamples() throws Exception {
            http("https://ayni.example.com/");
            stubRestore("{\"url\":\"https://ayni.example.com/\",\"intervalSeconds\":300}");
            mvc.perform(post("/api/monitoring/changes/http/11/0/restore").session(memberOf(5L))).andExpect(status().isOk());
            verify(baselineConfigService, never()).clearSamples(anyString(), anyLong());
        }
    }

    private static CertificateInventory inv(String domain) {
        CertificateInventory i = new CertificateInventory();
        i.setDomain(domain); i.setPort(443); i.setActive(true);
        return i;
    }

    private static LatestCheck lc(String domain, String status) {
        LatestCheck c = new LatestCheck();
        c.setDomain(domain); c.setStatus(status); c.setDaysRemaining(40);
        c.setNotAfter("2026-12-31T00:00:00"); c.setCheckedAt("2026-06-13T00:00:00");
        return c;
    }

    private static UptimeCheck uchk(String domain, String status) {
        UptimeCheck u = new UptimeCheck();
        u.setDomain(domain); u.setPort(443); u.setStatus(status);
        u.setCheckedAt("2099-01-01T00:00:00");
        return u;
    }

    @Test
    @DisplayName("A6: 2000 kontrolde 1 hata → %100 DEGIL 99.95 (kesinti varken asla 100 gosterilmez)")
    void uptimeOverview_singleFailureInLargeSample_neverShows100() throws Exception {
        // Eski formul 1 ondalikla yuvarliyordu ve korumasizdi: up*1000/total = 999.5 →
        // Math.round → 1000 → 100.0. Sonuc, AYNI satirda `uptime_30d: 100.0` ve
        // `incidents_30d: 1` — kendi kendisiyle celisen bir satir; haftalik rapor ise ayni
        // monitor icin 99.95 diyordu. Formul artik kardes yuzeyle (WeeklyAvailabilityReportService)
        // birebir ayni: 2 ondalik + "hic down ornegi varsa asla 100" korumasi.
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of(lc("a.com", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("a.com")));
        when(certCheckRepo.aggregateStatusCountsSince(anyString()))
                .thenReturn(List.<Object[]>of(new Object[]{"a.com", 2000L, 1L}));

        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].uptime_30d").value(99.95))
                .andExpect(jsonPath("$.data[0].incidents_30d").value(1));
    }

    @Test
    @DisplayName("A6: yuvarlama 100'e cikarsa 99.99'a kirpilir; GERCEKTEN hatasizsa 100.0 kalir")
    void uptimeOverview_clampsRoundedHundred_butKeepsTrue100() throws Exception {
        // 20000/1: 2 ondalikta bile 99.995 → yuvarlama 100.00 verir. Koruma burada devreye girer.
        when(latestCheckRepo.findAllByOrderByDomainAsc())
                .thenReturn(List.of(lc("a.com", "valid"), lc("b.com", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(inv("a.com"), inv("b.com")));
        when(certCheckRepo.aggregateStatusCountsSince(anyString()))
                .thenReturn(List.<Object[]>of(
                        new Object[]{"a.com", 20000L, 1L},     // yuvarlama 100 → kirpilir
                        new Object[]{"b.com", 500L, 0L}));     // gercekten hatasiz → 100.0

        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].uptime_30d").value(99.99))
                .andExpect(jsonPath("$.data[1].uptime_30d").value(100.0));
    }

    @Test
    @DisplayName("uptimeOverview: uptime% domain-bazlı toplu sorgudan (4 toplam/1 hata → %75), lc'siz domain → 'unknown'")
    void uptimeOverview_computesUptimeAndHandlesMissingCheck() throws Exception {
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of(lc("a.com", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("a.com"), inv("b.com")));
        // P1/N1: artık domain başına findByCheckedAtAfter (tüm tablo) yerine tek gruplu sorgu.
        when(certCheckRepo.aggregateStatusCountsSince(anyString()))
                .thenReturn(List.<Object[]>of(new Object[]{"a.com", 4L, 1L}));

        // ADMIN (global gorus): envanter satirlari artik takim kapsamina TABI (IDOR kapisi) ve
        // bu fixture'daki inv(...) takimsiz. Testin konusu uptime/http_ok hesabi; kapsam
        // ayri testte pinli (uptimeOverview_hidesOtherTeamsInventory).
        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].domain").value("a.com"))
                .andExpect(jsonPath("$.data[0].uptime_30d").value(75.0))
                .andExpect(jsonPath("$.data[0].incidents_30d").value(1))
                .andExpect(jsonPath("$.data[1].domain").value("b.com"))
                .andExpect(jsonPath("$.data[1].status").value("unknown"))
                .andExpect(jsonPath("$.data[1].uptime_30d").doesNotExist()); // null

        // Regresyon: domain başına tüm-tablo taraması bir daha yapılmamalı (P1).
        org.mockito.Mockito.verify(certCheckRepo, org.mockito.Mockito.never()).findByCheckedAtAfter(anyString());
        org.mockito.Mockito.verify(uptimeCheckRepo, org.mockito.Mockito.never())
                .findTopByDomainAndPortOrderByIdDesc(anyString(), anyInt());
    }

    @Test
    @DisplayName("H paketi: uptimeOverview her satırda inventory_id taşır (alarm postasındaki ?tab=uptime&monitor=<id> kartı açar); ek sorgu yok")
    void uptimeOverview_rowsCarryInventoryId() throws Exception {
        CertificateInventory a = inv("a.com");
        a.setId(41L);
        CertificateInventory b = inv("b.com");
        b.setId(42L);
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of(lc("a.com", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(a, b));

        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].domain").value("a.com"))
                .andExpect(jsonPath("$.data[0].inventory_id").value(41))
                .andExpect(jsonPath("$.data[1].domain").value("b.com"))          // kontrolsüz satır (erken dal) da taşır
                .andExpect(jsonPath("$.data[1].inventory_id").value(42));
        org.mockito.Mockito.verify(inventoryRepo, org.mockito.Mockito.never()).findById(any());
    }

    @Test
    @DisplayName("POST /dns/test: çözümler ama KAYIT OLUŞTURMAZ; response_ms eşiği aşınca slow=true")
    void testDns_runsWithoutSaving() throws Exception {
        when(dnsChecker.check(eq("x.com"), eq("A"))).thenReturn(
                java.util.Map.of("success", true, "values", List.of("1.2.3.4"), "ttl", 300L, "response_ms", 2000L));

        mvc.perform(post("/api/monitoring/dns/test").session(session("USER"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"x.com\",\"recordType\":\"A\",\"slowThresholdMs\":1500}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.slow").value(true))
                .andExpect(jsonPath("$.data.values[0]").value("1.2.3.4"));

        org.mockito.Mockito.verify(dnsMonitorRepo, org.mockito.Mockito.never()).save(any());
        org.mockito.Mockito.verify(dnsRecordRepo, org.mockito.Mockito.never()).save(any());
    }

    /**
     * ELLE TETIKLEME de degisiklik tespitini son BASARILI kayda karsi yapmali.
     *
     * <p>Kullanici bildirimi: kayit saatlerdir ayni IP'ye cozumleniyordu, bir tur basarisiz oldu
     * (deger "" yazildi), sonraki basarili elle kontrol AYNI IP'yi dondurdu ve satir "DEGISTI!"
     * damgasi yedi. Sebep: bu uc son kaydi (basarisizlar DAHIL) aliyordu; bos kume ile dolu kume
     * AYRIK gorunuyor, ayriklik da CHANGED demek.
     *
     * <p>SchedulerService bu duzeltmeyi zaten tasiyordu (SchedulerServiceTest'te pinli); ikiz olan
     * elle tetikleme yolu guncellenmemisti -- duzeltmenin cagri yerlerinden birine uygulanmamasi
     * sinifi. Bu test o ikizi pinler.
     */
    @Test
    @DisplayName("POST /dns/{id}/check: son BASARILI kayda karsi karsilastirir — cozumleme kurtulusu sahte DEGISTI uretmez")
    void triggerDns_comparesAgainstLastSuccessfulRecord() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(7L); m.setDomain("x.example.com"); m.setRecordType("A");
        when(dnsMonitorRepo.findById(7L)).thenReturn(java.util.Optional.of(m));

        // Son BASARILI kayit ayni IP'yi tasiyor; arada bir basarisiz ("" degerli) tur var.
        com.sitemonitor.model.DnsRecord prevOk = new com.sitemonitor.model.DnsRecord();
        prevOk.setValue("217.169.192.122");
        when(dnsRecordRepo.findTopByMonitorIdAndValueNotOrderByCheckedAtDesc(7L, ""))
                .thenReturn(java.util.Optional.of(prevOk));
        when(dnsChecker.check("x.example.com", "A")).thenReturn(
                java.util.Map.of("success", true, "values", List.of("217.169.192.122"),
                                 "ttl", 300L, "response_ms", 12L));

        mvc.perform(post("/api/monitoring/dns/7/check").session(session("ADMIN")))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsRecord> rec =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsRecord.class);
        verify(dnsRecordRepo).save(rec.capture());
        assertThat(rec.getValue().getChanged()).isFalse();
        assertThat(rec.getValue().getRotated()).isFalse();
        assertThat(rec.getValue().getPreviousValue()).isEqualTo("217.169.192.122");
        // Son kayit (basarisizlar dahil) sorgusu ARTIK KULLANILMAZ.
        verify(dnsRecordRepo, never()).findTopByMonitorIdOrderByCheckedAtDesc(anyLong());
    }

    @Test
    @DisplayName("POST /dns/{id}/check: basarisiz sorguda degisiklik HIC hesaplanmaz")
    void triggerDns_failureEmitsNoChange() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(8L); m.setDomain("y.example.com"); m.setRecordType("A");
        when(dnsMonitorRepo.findById(8L)).thenReturn(java.util.Optional.of(m));
        when(dnsChecker.check("y.example.com", "A"))
                .thenReturn(java.util.Map.of("success", false, "error", "no answer"));

        mvc.perform(post("/api/monitoring/dns/8/check").session(session("ADMIN")))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsRecord> rec =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsRecord.class);
        verify(dnsRecordRepo).save(rec.capture());
        assertThat(rec.getValue().getChanged()).isFalse();
        // Basarisiz turda son-basarili-kayit lookup'i bile yapilmaz.
        verify(dnsRecordRepo, never())
                .findTopByMonitorIdAndValueNotOrderByCheckedAtDesc(anyLong(), anyString());
    }

    @Test
    @DisplayName("GET /dns: domain'de açık DNS alarmı varsa active_alarm=true + en yüksek seviye (CRITICAL)")
    void listDns_marksActiveAlarm() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("a.com")));
        when(dnsMonitorRepo.findAll()).thenReturn(List.of());
        when(dnsRecordRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        com.sitemonitor.model.AlertEvent slow = openDnsEvent("a.com", com.sitemonitor.service.EscalationService.TYPE_DNS_SLOW, "HIGH");
        com.sitemonitor.model.AlertEvent fail = openDnsEvent("a.com", com.sitemonitor.service.EscalationService.TYPE_DNS_FAILURE, "CRITICAL");
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(slow, fail));

        // ADMIN (global gorus): envanter satirlari artik takim kapsamina tabi ve bu fixture'da
        // inv("a.com") takimsiz. Testin konusu ALARM ROZETI; kapsam ayri testlerde pinli.
        mvc.perform(get("/api/monitoring/dns").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].active_alarm").value(true))
                .andExpect(jsonPath("$.data[0].alarm_level").value("CRITICAL"));   // SLOW+FAILURE → en severe
    }

    private static com.sitemonitor.model.AlertEvent openDnsEvent(String domain, String type, String level) {
        com.sitemonitor.model.AlertEvent e = new com.sitemonitor.model.AlertEvent();
        e.setDomain(domain); e.setAlertType(type); e.setAlertLevel(level);
        e.setResolved(false); e.setAcknowledged(false);
        return e;
    }

    private MockHttpSession sessionWithTeam(String role, Long teamId) {
        MockHttpSession s = session(role);
        s.setAttribute("teamId", teamId);
        return s;
    }

    private static com.sitemonitor.model.PageMonitor pageMon(Long id, String url, Long teamId) {
        com.sitemonitor.model.PageMonitor m = new com.sitemonitor.model.PageMonitor();
        m.setId(id); m.setName(url); m.setUrl(url); m.setTeamId(teamId); m.setActive(true);
        return m;
    }

    // ── 9. tür: Sayfa Bütünlüğü ────────────────────────────────────────────────

    @Test
    @DisplayName("GET /page: açık PAGE_DOWN alarmı → active_alarm=true + seviye; kontrolsüz monitör status=unknown")
    void listPage_marksAlarm() throws Exception {
        when(pageCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(pageMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(pageMon(1L, "https://x.com", 1L)));
        com.sitemonitor.model.AlertEvent down = openDnsEvent("https://x.com",
                com.sitemonitor.service.EscalationService.TYPE_PAGE_DOWN, "CRITICAL");
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(down));

        // ADMIN (global görücü) → tüm takımları görür (H2 filtresi global admin'i etkilemez).
        mvc.perform(get("/api/monitoring/page").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].active_alarm").value(true))
                .andExpect(jsonPath("$.data[0].alarm_level").value("CRITICAL"))
                .andExpect(jsonPath("$.data[0].status").value("unknown"));
    }

    @Test
    @DisplayName("H2 IDOR: GET /page yalnız görüntülenebilir takımın monitörünü döndürür (başka takım sızmaz)")
    void listPage_scopesToViewableTeams() throws Exception {
        when(pageCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(pageMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(
                pageMon(1L, "https://a.com", 1L), pageMon(2L, "https://b.com", 2L)));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));   // yalnız takım 1'i görebilir

        mvc.perform(get("/api/monitoring/page").session(s))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].url").value("https://a.com"));   // takım 2 (b.com) SIZMAZ
    }

    @Test
    @DisplayName("H3 IDOR: GET /page/{id}/response-series başka takımda 403")
    void pageResponseSeries_foreignTeam_forbidden() throws Exception {
        when(pageMonitorRepo.findById(9L)).thenReturn(Optional.of(pageMon(9L, "https://x.com", 2L)));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));   // takım 2'yi göremez

        mvc.perform(get("/api/monitoring/page/9/response-series").session(s))
                .andExpect(status().isForbidden());
    }

    /** Y1: bu uç oturum parametresi bile taşımadan dönüyordu — canlı DNS sorgusu dahil. */
    @Test
    @DisplayName("Y1 IDOR: GET /dns/{id}/details başka takımda 403 ve canlı DNS sorgusu HİÇ koşmaz")
    void dnsDetails_foreignTeam_forbidden() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setRecordType("A"); m.setTeamId(2L); m.setActive(true);
        when(dnsMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/dns/9/details").session(s))
                .andExpect(status().isForbidden());

        // Sızıntının asıl bedeli her çağrıda CANLI sorguydu — reddedilen istekte hiç koşmamalı.
        org.mockito.Mockito.verify(dnsChecker, org.mockito.Mockito.never()).enrichedQuery(anyString());
    }

    /** Y2: izin (domain.registration.view) USER'a açık ama kaynak TAKIMA ait. */
    @Test
    @DisplayName("Y2 IDOR: GET /domain/{id}/registration başka takımda 404 (varlık sızdırmaz)")
    void domainRegistration_foreignTeam_notFound() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setTeamId(2L); m.setActive(true);
        when(domainMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/domain/9/registration").session(s))
                .andExpect(status().isNotFound());
    }

    /** Y2b: live=true SALT OKUMA DEĞİL (dış sorgu + persist + alarm) — görüntüleme yetkisi yetmez. */
    @Test
    @DisplayName("Y2 IDOR: registration?live=true görüntüleyebilen ama YÖNETEMEYEN kullanıcıya 403")
    void domainRegistrationLive_viewOnlyUser_forbidden() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setTeamId(2L); m.setActive(true);
        when(domainMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        // Takım 2'yi GÖREBİLİYOR (view scope) ama üyesi/yöneticisi değil.
        MockHttpSession s = sessionWithTeam("USER", 1L);
        s.setAttribute("viewTeamIds", java.util.List.of(1L, 2L));

        mvc.perform(get("/api/monitoring/domain/9/registration?live=true").session(s))
                .andExpect(status().isForbidden());
    }

    /** Y3: kardeş 7 uç denyIfNotViewable taşırken port/dns existsById ile desenden sapmıştı. */
    @Test
    @DisplayName("Y3 IDOR: GET /port/{id}/response-series başka takımda 403")
    void portResponseSeries_foreignTeam_forbidden() throws Exception {
        com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
        m.setId(9L); m.setHost("x"); m.setPort(443); m.setTeamId(2L); m.setActive(true);
        when(portMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/port/9/response-series").session(s))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Y3 IDOR: GET /dns/{id}/response-series başka takımda 403")
    void dnsResponseSeries_foreignTeam_forbidden() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setRecordType("A"); m.setTeamId(2L); m.setActive(true);
        when(dnsMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/dns/9/response-series").session(s))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("H1c: POST /page/{id}/check per-monitör cooldown içinde ikinci tetik → 429")
    void triggerPage_cooldownReturns429() throws Exception {
        when(appSettings.getInt(eq("site.monitor.page.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        when(pageMonitorRepo.findById(3L)).thenReturn(Optional.of(pageMon(3L, "https://x.com", 1L)));
        MockHttpSession s = session("ADMIN");

        mvc.perform(post("/api/monitoring/page/3/check").session(s)).andExpect(status().isOk());
        mvc.perform(post("/api/monitoring/page/3/check").session(s)).andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("POST /page: alertMixedContent=false kaydedilir + enrich'te alert_mixed_content=false döner")
    void createPage_persistsAlertMixedContent() throws Exception {
        when(pageMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pageMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PageMonitor m = i.getArgument(0); m.setId(1L); return m; });

        mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.com\",\"teamId\":1,\"alertMixedContent\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert_mixed_content").value(false))
                .andExpect(jsonPath("$.data.alert_third_party").value(false))    // varsayılan false
                .andExpect(jsonPath("$.data.alert_timeout").value(true));        // varsayılan true (mevcut davranış)
    }

    @Test
    @DisplayName("POST /page: alertTimeout=false kaydedilir + enrich'te alert_timeout=false döner")
    void createPage_persistsAlertTimeout() throws Exception {
        when(pageMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pageMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PageMonitor m = i.getArgument(0); m.setId(1L); return m; });

        mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.com\",\"teamId\":1,\"alertTimeout\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert_timeout").value(false))
                .andExpect(jsonPath("$.data.alert_mixed_content").value(true));  // varsayılan true
    }

    @Test
    @DisplayName("POST /page: takımsız kullanıcı takım çözemez → 400 (takım zorunlu), kayıt yok")
    void createPage_requiresTeam() throws Exception {
        mvc.perform(post("/api/monitoring/page").session(session("USER"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.com\"}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verify(pageMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("PUT /page/{id}: BAŞKA takımın monitörünü düzenleme → 403 (IDOR guard), kayıt yok")
    void updatePage_foreignTeam_forbidden() throws Exception {
        when(pageMonitorRepo.findById(5L)).thenReturn(Optional.of(pageMon(5L, "https://x.com", 2L)));

        mvc.perform(put("/api/monitoring/page/5").session(sessionWithTeam("USER", 1L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"hack\"}"))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(pageMonitorRepo, never()).save(any());
    }

    // ── Sayfa bütünlüğü 2026-11-13 hata taraması ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Bulgu 9: minBrokenResources 1–100 dışı → 400 VALIDATION_FAILED + alan (sessiz kırpma yok); kayıt / grup yok")
    void createPage_minBrokenOutOfRange_fieldError() throws Exception {
        when(pageMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        for (String v : new String[]{"150", "0", "2.5"}) {
            mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.com\",\"teamId\":1,"
                                    + "\"minBrokenResources\":" + v + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("minBrokenResources"));
        }
        org.mockito.Mockito.verify(pageMonitorRepo, never()).save(any());
        org.mockito.Mockito.verify(monitoringGroupService, never()).getOrCreateFor(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Bulgu 9: güncellemede sınır dışı eşik alarm KAPATMADAN (active:false ile gelse de) reddedilir; kayıtlı "
            + "değerle aynısı denetlenmez; geçerli değer kaydedilir")
    void updatePage_minBrokenValidatedBeforeSideEffects() throws Exception {
        com.sitemonitor.model.PageMonitor m = pageMon(5L, "https://x.com", 1L);
        m.setMinBrokenResources(4);
        when(pageMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
        when(pageMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/page/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"active\":false,\"minBrokenResources\":101}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("minBrokenResources"));
        org.mockito.Mockito.verify(escalationService, never()).resolveOpenAlertsSilently(any(), anySet(), any(), any());
        org.mockito.Mockito.verify(pageMonitorRepo, never()).save(any());

        mvc.perform(put("/api/monitoring/page/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"minBrokenResources\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.min_broken_resources").value(4));
        mvc.perform(put("/api/monitoring/page/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"minBrokenResources\":100}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.min_broken_resources").value(100));
    }

    @Test
    @DisplayName("Bulgu 7: /page/{id}/issues?checkId= o kontrolün TÜM sorunlarını döner (pencere sınırı yok); başka izlemenin "
            + "kontrol satırı sızmaz")
    void pageIssues_byCheckId() throws Exception {
        when(pageMonitorRepo.findById(9L)).thenReturn(Optional.of(pageMon(9L, "https://x.com", 1L)));
        com.sitemonitor.model.PageResourceIssue own = new com.sitemonitor.model.PageResourceIssue();
        own.setId(1L); own.setCheckId(77L); own.setMonitorId(9L); own.setResourceUrl("https://x.com/a.js");
        own.setIssueType("BROKEN");
        com.sitemonitor.model.PageResourceIssue foreign = new com.sitemonitor.model.PageResourceIssue();
        foreign.setId(2L); foreign.setCheckId(77L); foreign.setMonitorId(10L); foreign.setResourceUrl("https://gizli/b.js");
        foreign.setIssueType("BROKEN");
        when(pageResourceIssueRepo.findByCheckIdOrderByIdAsc(77L)).thenReturn(List.of(own, foreign));

        mvc.perform(get("/api/monitoring/page/9/issues").param("checkId", "77").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].resource_url").value("https://x.com/a.js"));
        org.mockito.Mockito.verify(pageResourceIssueRepo, never()).findFiltered(any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("uptimeOverview: kontrol kaydı yoksa boş veri, %100 değil null uptime — hata vermez")
    void uptimeOverview_empty() throws Exception {
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of());
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/uptime/overview").session(session("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("uptimeOverview: http_ok — 24h hep up→true, biri down→false, kayıt yok→null")
    void uptimeOverview_httpOk() throws Exception {
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of(lc("a.com", "valid"), lc("b.com", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("a.com"), inv("b.com"), inv("c.com")));
        when(uptimeCheckRepo.findTopByDomainAndPortOrderByIdDesc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(certCheckRepo.findByCheckedAtAfter(anyString())).thenReturn(List.of());
        // http_ok artık domain başına [domain, total, upCount] SQL agregasyonundan gelir (upCount==total).
        when(uptimeCheckRepo.aggregateHttpOkSince(anyString())).thenReturn(List.<Object[]>of(
                new Object[]{"a.com", 2L, 2L},    // 2 kontrol, 2 up → http_ok true
                new Object[]{"b.com", 2L, 1L}));  // 2 kontrol, 1 up → http_ok false (c.com yok → null)

        // ADMIN (global gorus): envanter satirlari artik takim kapsamina TABI (IDOR kapisi) ve
        // bu fixture'daki inv(...) takimsiz. Testin konusu uptime/http_ok hesabi; kapsam
        // ayri testte pinli (uptimeOverview_hidesOtherTeamsInventory).
        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].domain").value("a.com"))
                .andExpect(jsonPath("$.data[0].http_ok").value(true))
                .andExpect(jsonPath("$.data[1].domain").value("b.com"))
                .andExpect(jsonPath("$.data[1].http_ok").value(false))
                .andExpect(jsonPath("$.data[2].domain").value("c.com"))
                .andExpect(jsonPath("$.data[2].http_ok").doesNotExist()); // null → kayıt yok
    }

    @Test
    @DisplayName("DELETE /port/{id}: başka takımın monitörü → 403 (canOperateTeam)")
    void deletePort_forbiddenForOtherTeam() throws Exception {
        com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
        m.setId(1L); m.setHost("x"); m.setPort(443); m.setTeamId(999L); m.setActive(true);
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        mvc.perform(delete("/api/monitoring/port/1").session(session("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /port: aynı host:port AKTİF varken → 400 (zaten izleniyor)")
    void createPort_duplicateActive_rejected() throws Exception {
        com.sitemonitor.model.PortMonitor existing = new com.sitemonitor.model.PortMonitor();
        existing.setId(5L); existing.setHost("x.example.com"); existing.setPort(8443); existing.setActive(true);
        when(portMonitorRepo.existsByHostAndPortAndActiveTrue("x.example.com", 8443)).thenReturn(true);
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"x.example.com\",\"port\":8443}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /port: ADMIN yeni host:port ekler → team_id/group_name döner, 200")
    void createPort_admin_success() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(7L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"1.2.3.4\",\"port\":25,\"teamId\":3,\"groupName\":\"mail\",\"tags\":\"t1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.host").value("1.2.3.4"))
                .andExpect(jsonPath("$.data.port").value(25))
                .andExpect(jsonPath("$.data.team_id").value(3))
                .andExpect(jsonPath("$.data.group_name").value("mail"));
    }

    // ── Port vekil seçeneği (2026-09-24) ───────────────────────────────────────────────────

    @Test
    @DisplayName("POST /port vekil seçilmeden: kip OFF kaydedilir, satırda rozet alanı (proxy_effective) YOK — mevcut kartlar değişmez")
    void createPort_withoutProxy_staysDirectAndBadgeFree() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> saved = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        when(portMonitorRepo.save(saved.capture())).thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(7L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"1.2.3.4\",\"port\":25,\"teamId\":3,\"groupName\":\"mail\",\"tags\":\"t1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.use_proxy").value("OFF"))
                .andExpect(jsonPath("$.data.proxy_effective").doesNotExist());
        assertThat(saved.getValue().getUseProxy()).isNull();   // gövdede yoksa kolona dokunulmaz (null = OFF)
    }

    @Test
    @DisplayName("POST /port useProxy=on: 'ON' olarak normalize edilir; satırda etkin yol ve kaynağı döner")
    void createPort_withProxy_normalizedAndEffective() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> saved = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        when(portMonitorRepo.save(saved.capture())).thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(7L); return p; });
        when(portChecker.proxyDecision(anyString(), any(), eq("ON")))
                .thenReturn(new com.sitemonitor.service.ProxyPolicyService.Decision(true, "monitor", true, false));
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"a.example.com\",\"port\":443,\"teamId\":3,\"groupName\":\"web\",\"tags\":\"t1\",\"useProxy\":\"on\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.use_proxy").value("ON"))
                .andExpect(jsonPath("$.data.proxy_effective").value("proxy"))
                .andExpect(jsonPath("$.data.proxy_source").value("monitor"));
        assertThat(saved.getValue().getUseProxy()).isEqualTo("ON");
    }

    @Test
    @DisplayName("GET /port/proxy-info: vekil tanımlı mı + CONNECT izinli portlar (form notu)")
    void portProxyInfo_returnsConfiguredAndPorts() throws Exception {
        when(portChecker.proxyConfigured()).thenReturn(true);
        when(portChecker.proxyConnectPorts()).thenReturn(java.util.List.of(443, 8443));
        mvc.perform(get("/api/monitoring/port/proxy-info").session(session("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.connect_ports[0]").value(443))
                .andExpect(jsonPath("$.data.connect_ports[1]").value(8443));
    }

    @Test
    @DisplayName("POST /port/test useProxy=ON: vekil kararı denetleyiciye geçer (viaProxy=true), yanıtta via döner")
    void testPort_passesProxyDecision() throws Exception {
        when(portChecker.proxyDecision(eq("a.example.com"), eq("TCP"), eq("ON")))
                .thenReturn(new com.sitemonitor.service.ProxyPolicyService.Decision(true, "monitor", true, false));
        when(portChecker.check(eq("a.example.com"), eq(443), anyInt(), eq("TCP"), any(), any(), anyString(), eq(true)))
                .thenReturn(java.util.Map.of("open", true, "via", "proxy", "detail", "vekil üzerinden bağlandı"));
        mvc.perform(post("/api/monitoring/port/test").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"a.example.com\",\"port\":443,\"protocol\":\"TCP\",\"useProxy\":\"ON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.open").value(true))
                .andExpect(jsonPath("$.data.via").value("proxy"));
    }

    @Test
    @DisplayName("DENETİM: port oluşturma MONITOR_CREATE audit kaydı üretir (kim ne yaptı)")
    void createPort_writesAuditRecord() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(7L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"1.2.3.4\",\"port\":25,\"teamId\":3}"))
                .andExpect(status().isOk());
        // 3. arg String literal → belirsizlik yok (request-overload'ın 3. parametresi HttpServletRequest).
        verify(auditService).recordAction(eq("MONITOR_CREATE"), any(), eq("PORT_MONITOR"), eq("7"), any(), any());
    }

    @Test
    @DisplayName("POST /ping: aynı host+takım zaten varken → 400 (mükerrer engellenir)")
    void createPing_duplicate_rejected() throws Exception {
        when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(true);
        mvc.perform(post("/api/monitoring/ping").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"x.example.com\",\"teamId\":3}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /ping: mükerrer yoksa ADMIN ekler → 200")
    void createPing_admin_success() throws Exception {
        when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pingMonitorRepo.save(any(com.sitemonitor.model.PingMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PingMonitor p = a.getArgument(0); p.setId(7L); return p; });
        mvc.perform(post("/api/monitoring/ping").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"1.2.3.4\",\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.host").value("1.2.3.4"));
    }

    @Test
    @DisplayName("inceleme 5: EDIT paylaşımıyla paylaşan takıma YENİ izleme — varsayılan yönlendirme kabul, grup / 7/24 / "
            + "seviye seçimi 403; kendi takımına eklerken serbest")
    void createPing_inGrantTeam_routingStaysDefault() throws Exception {
        when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pingMonitorRepo.save(any(com.sitemonitor.model.PingMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PingMonitor p = a.getArgument(0); p.setId(7L); return p; });
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 9L);
        u.setAttribute("viewTeamIds", List.of(9L));
        u.setAttribute("memberTeamIds", List.of(9L));
        u.setAttribute("manageTeamIds", List.of());
        for (String a : List.of(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT)) {
            u.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
        }
        String base = "\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"1.2.3.4\",\"teamId\":";
        // tam form yükü, varsayılan değerlerle → kabul
        mvc.perform(post("/api/monitoring/ping").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "5,\"notifyEmail\":true,\"notifyWebhook\":true,\"notificationGroupId\":\"\","
                                + "\"nocNotify\":false,\"nocGroupIds\":[],\"alertLevel\":\"WARNING\"}"))
                .andExpect(status().isOk());
        // bildirim grubu / 7/24 / seviye seçimi → 403, kayıt yok
        for (String extra : List.of("\"notificationGroupId\":44", "\"nocNotify\":true", "\"alertLevel\":\"CRITICAL\"",
                "\"notifyEmail\":false")) {
            mvc.perform(post("/api/monitoring/ping").session(u)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{" + base + "5," + extra + "}"))
                    .andExpect(status().isForbidden());
        }
        verify(pingMonitorRepo, org.mockito.Mockito.times(1)).save(any(com.sitemonitor.model.PingMonitor.class));
        // kendi takımına: seviye seçimi serbest
        mvc.perform(post("/api/monitoring/ping").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "9,\"alertLevel\":\"CRITICAL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert_level").value("CRITICAL"));
    }

    /** Takım 9 üyesi (USER); takım 5'e verilen kümülatif paylaşım düzeyleri. */
    private MockHttpSession k6GranteeOf5(String... levels) {
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 9L);
        u.setAttribute("viewTeamIds", List.of(9L));
        u.setAttribute("memberTeamIds", List.of(9L));
        u.setAttribute("manageTeamIds", List.of());
        for (String a : levels) u.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
        return u;
    }

    private static com.sitemonitor.model.ScriptedMonitor k6Monitor(long id, long team) {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(id); m.setName("k6-" + id); m.setTeamId(team); m.setActive(true);
        m.setScript("import http from 'k6/http';\nexport default function () { http.get('https://example.com/'); }\n");
        return m;
    }

    @Test
    @DisplayName("2026-10-16: EDIT paylaşımı k6 izlemeyi TAM düzenler (betik dahil, kullanıcı kararı) — bildirim yönlendirmesi yine "
            + "403, EXECUTE paylaşımı düzenleyemez")
    void scripted_editGrant_editsFully_routingStillGuarded() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = k6Monitor(41L, 5L);
        when(scriptedMonitorRepo.findById(41L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(41L)).thenReturn(Optional.empty());
        MockHttpSession edit = k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT);
        String newScript = "import http from 'k6/http';\\nexport default function () { http.get('https://example.com/x'); }\\n";
        mvc.perform(put("/api/monitoring/scripted/41").session(edit)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"script\":\"" + newScript + "\",\"intervalSeconds\":600,\"active\":false}"))
                .andExpect(status().isOk());
        assertThat(m.getScript()).contains("example.com/x");
        assertThat(m.getIntervalSeconds()).isEqualTo(600);
        assertThat(m.getActive()).isFalse();
        // Bildirim yönlendirmesi paylaşılmaz (öteki türlerle aynı)
        mvc.perform(put("/api/monitoring/scripted/41").session(edit)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"alertLevel\":\"CRITICAL\"}"))
                .andExpect(status().isForbidden());
        // EXECUTE düzeyi düzenleyemez
        mvc.perform(put("/api/monitoring/scripted/41").session(k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"intervalSeconds\":900}"))
                .andExpect(status().isForbidden());
        assertThat(m.getIntervalSeconds()).isEqualTo(600);
    }

    @Test
    @DisplayName("2026-10-16: k6 liste bayrakları öteki türlerle aynı — EDIT paylaşımında can_edit + routing_locked, EXECUTE'ta yalnız "
            + "can_check, kendi takımında kilit yok")
    void scripted_list_grantFlagsMatchOtherTypes() throws Exception {
        when(scriptedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(k6Monitor(1L, 5L), k6Monitor(2L, 9L)));
        when(scriptedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(scriptedChecker.isAvailable()).thenReturn(true);
        mvc.perform(get("/api/monitoring/scripted").session(
                        k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_edit").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].routing_locked").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_delete").value(false))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 2)].can_edit").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 2)].routing_locked").isEmpty());
        mvc.perform(get("/api/monitoring/scripted").session(k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_check").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_edit").value(false));
    }

    @Test
    @DisplayName("2026-10-19: can_reveal = gösterme ucunun kuralı — global yönetici her satır, müdür yalnız YÖNETTİĞİ takım; "
            + "paylaşım (EDIT / DELETE), TEAM_ADMIN ve izinsiz rol false; env satırları yine yalnız value_set taşır")
    void scripted_list_canRevealFlag() throws Exception {
        com.sitemonitor.model.ScriptedMonitor a = k6Monitor(1L, 5L);
        a.setEnvJson("[{\"name\":\"TOKEN\",\"secret\":true,\"value\":\"enc:v1:AAAA\"}]");
        when(scriptedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, k6Monitor(2L, 9L)));
        when(scriptedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(permissionService.allows(anyString(), eq("monitoring.read"), eq("view"))).thenReturn(true);

        String body = mvc.perform(get("/api/monitoring/scripted").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_reveal").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 2)].can_reveal").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].env[0].value_set").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("enc:v1:AAAA");

        MockHttpSession mudur = session("ADMIN");
        mudur.setAttribute("teamId", 5L);
        mudur.setAttribute("viewTeamIds", List.of(5L, 9L));
        mudur.setAttribute("manageTeamIds", List.of(5L));
        mvc.perform(get("/api/monitoring/scripted").session(mudur))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_reveal").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 2)].can_reveal").value(false));

        mvc.perform(get("/api/monitoring/scripted").session(k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW,
                        SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT, SessionScope.ATTR_GRANT_DELETE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_delete").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_reveal").value(false))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 2)].can_reveal").value(false));

        MockHttpSession teamAdmin = session("TEAM_ADMIN");
        teamAdmin.setAttribute("teamId", 5L);
        teamAdmin.setAttribute("viewTeamIds", List.of(5L));
        teamAdmin.setAttribute("memberTeamIds", List.of(5L));
        teamAdmin.setAttribute("manageTeamIds", List.of(5L));
        mvc.perform(get("/api/monitoring/scripted").session(teamAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_edit").value(true))
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_reveal").value(false));

        when(permissionService.allows(anyString(), eq("monitoring.read"), eq("view"))).thenReturn(false);
        mvc.perform(get("/api/monitoring/scripted").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[?(@.id == 1)].can_reveal").value(false));
    }

    @Test
    @DisplayName("inceleme 2026-10-16: liste, maskelemeden ÖNCE yazılmış koşumun checks_json'unu da gizli değerlerle maskeler")
    void scripted_list_masksSecretsInStoredChecksJson() throws Exception {
        when(scriptedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(k6Monitor(1L, 5L)));
        com.sitemonitor.model.ScriptedCheck old = new com.sitemonitor.model.ScriptedCheck();
        old.setMonitorId(1L);
        old.setStatus("PASS"); old.setOk(true);
        old.setChecksJson("[{\"name\":\"anahtar S3cretTokenValue\",\"passed\":true}]");
        when(scriptedCheckRepo.findLatestPerMonitor()).thenReturn(List.of(old));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.secretValues(any())).thenReturn(List.of("S3cretTokenValue"));
        String body = mvc.perform(get("/api/monitoring/scripted").session(
                        k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("S3cretTokenValue").contains("anahtar");
    }

    @Test
    @DisplayName("2026-10-16: EDIT paylaşımıyla paylaşan takıma YENİ k6 izleme — varsayılan yönlendirmeyle kabul, 7/24 / seviye seçimi 403")
    void createScripted_inGrantTeam_routingStaysDefault() throws Exception {
        when(scriptedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(scriptedMonitorRepo.save(any(com.sitemonitor.model.ScriptedMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.ScriptedMonitor p = a.getArgument(0); p.setId(77L); return p; });
        MockHttpSession u = k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT);
        String base = "\"name\":\"k6-yeni\",\"groupName\":\"Grup A\",\"tags\":\"t1\",\"script\":\"export default function () {}\",\"teamId\":5";
        mvc.perform(post("/api/monitoring/scripted").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + ",\"notifyEmail\":true,\"notifyWebhook\":true,\"nocNotify\":false,\"alertLevel\":\"WARNING\"}"))
                .andExpect(status().isOk());
        for (String extra : List.of("\"nocNotify\":true", "\"alertLevel\":\"CRITICAL\"", "\"notifyEmail\":false")) {
            mvc.perform(post("/api/monitoring/scripted").session(u)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{" + base + "," + extra + "}"))
                    .andExpect(status().isForbidden());
        }
        // VIEW + EXECUTE paylaşımı oluşturamaz
        mvc.perform(post("/api/monitoring/scripted").session(k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("2026-10-16: k6 teşhis yanıtı izlemenin GİZLİ değerlerini maskeler — adres yolunda / ana makinede ve bacak metninde")
    void scriptedDiagnose_masksSecretValuesInUrlAndLegs() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = k6Monitor(31L, 5L);
        when(scriptedMonitorRepo.findById(31L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.secretValues(any())).thenReturn(List.of("S3cretTokenValue"));
        when(scriptedChecker.targetUrls(any())).thenReturn(List.of("https://hedef.example/api/S3cretTokenValue/x"));
        when(scriptedChecker.probe(anyString(), anyBoolean(), anyBoolean())).thenReturn(
                new com.sitemonitor.service.ScriptedCheckerService.ScriptedResult(
                        "FAIL", false, 12L, 0, null, null, null, null, null, null,
                        "tail S3cretTokenValue", "GET https://hedef.example/api/S3cretTokenValue/x: timeout", false,
                        com.sitemonitor.service.ScriptedCheckerService.Phases.EMPTY));
        String body = mvc.perform(post("/api/monitoring/scripted/31/diagnose").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("S3cretTokenValue");
        assertThat(body).contains("hedef.example");
    }

    @Test
    @DisplayName("inceleme 2026-10-16: yanıttaki MASKELİ adres geri gönderilince teşhis ham adresi yoklar (ikinci koşum bozulmaz)")
    void scriptedDiagnose_maskedUrlRoundTripsToRawCandidate() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = k6Monitor(31L, 5L);
        when(scriptedMonitorRepo.findById(31L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.secretValues(any())).thenReturn(List.of("S3cretTokenValue"));
        when(scriptedChecker.targetUrls(any())).thenReturn(List.of("https://hedef.example/api/S3cretTokenValue/x?token=abc123"));
        when(scriptedChecker.probe(anyString(), anyBoolean(), anyBoolean())).thenReturn(
                new com.sitemonitor.service.ScriptedCheckerService.ScriptedResult(
                        "PASS", true, 12L, 0, null, null, null, null, null, null, "", null, false,
                        com.sitemonitor.service.ScriptedCheckerService.Phases.EMPTY));
        String first = mvc.perform(post("/api/monitoring/scripted/31/diagnose").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String masked = com.jayway.jsonpath.JsonPath.read(first, "$.data.url");
        assertThat(masked).doesNotContain("S3cretTokenValue").doesNotContain("abc123");
        org.mockito.Mockito.clearInvocations(scriptedChecker);

        mvc.perform(post("/api/monitoring/scripted/31/diagnose").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(java.util.Map.of("url", masked))))
                .andExpect(status().isOk());
        verify(scriptedChecker, org.mockito.Mockito.atLeastOnce())
                .probe(eq("https://hedef.example/api/S3cretTokenValue/x?token=abc123"), anyBoolean(), anyBoolean());
        verify(scriptedChecker, never()).probe(eq(masked), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("inceleme 2026-10-16: geçersiz hedef adresin 400 iletisi de gizli değeri maskeler")
    void scriptedDiagnose_invalidUrlMessageIsMasked() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = k6Monitor(31L, 5L);
        when(scriptedMonitorRepo.findById(31L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.secretValues(any())).thenReturn(List.of("p%ss^w0rdGizli"));
        when(scriptedChecker.targetUrls(any())).thenReturn(List.of("https://hedef.example/x?pw=p%ss^w0rdGizli"));
        String body = mvc.perform(post("/api/monitoring/scripted/31/diagnose").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("w0rdGizli");
        verify(scriptedChecker, never()).probe(anyString(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("inceleme 5: liste satırında routing_locked = yalnız paylaşımla düzenleyebilen; kendi takımında ve VIEW/EXECUTE'ta yok")
    void teamAccessGrant_routingLockedFlag() throws Exception {
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(httpMon(1L, 2L), httpMon(2L, 3L), httpMon(3L, 5L)));
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 5L);
        u.setAttribute("viewTeamIds", List.of(5L));
        u.setAttribute("memberTeamIds", List.of(5L));
        u.setAttribute("manageTeamIds", List.of());
        u.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(2L, 3L)));
        u.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, new java.util.ArrayList<>(List.of(2L, 3L)));
        u.setAttribute(SessionScope.ATTR_GRANT_EDIT, new java.util.ArrayList<>(List.of(2L)));
        mvc.perform(get("/api/monitoring/http").session(u))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == 1)].routing_locked").value(true))
                .andExpect(jsonPath("$.data[?(@.id == 2)].routing_locked").isEmpty())
                .andExpect(jsonPath("$.data[?(@.id == 3)].routing_locked").isEmpty());
    }

    @Test
    @DisplayName("POST /port: HTTP tipi (küçük harf) normalize edilir + expect/send_data persist")
    void createPort_httpType_persistsCheckConfig() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(9L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"svc.local\",\"port\":8080,\"teamId\":3,\"protocol\":\"http\",\"expect\":\"2xx\",\"sendData\":\"/health\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.protocol").value("HTTP"))
                .andExpect(jsonPath("$.data.expect").value("2xx"))
                .andExpect(jsonPath("$.data.send_data").value("/health"));
    }

    @Test
    @DisplayName("POST /port: confirm/recovery alanları taşınır + standalone=true (ping/keyword alarm paritesi)")
    void createPort_confirmRecovery_standalone() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(12L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"svc.local\",\"port\":9000,\"teamId\":3,\"confirmAttempts\":5,\"recoveryChecks\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirm_attempts").value(5))
                .andExpect(jsonPath("$.data.recovery_checks").value(2))
                .andExpect(jsonPath("$.data.standalone").value(true));
    }

    @Test
    @DisplayName("POST /port/test: kaydetmeden kontrol çalıştırır; sonuç + condition_met döner, kayıt OLUŞMAZ")
    void testPort_runsCheckWithoutSaving() throws Exception {
        // 2026-09-24: test uç noktası vekil kararını da geçirir (8. argüman) — eski 7 argümanlı stub eşleşmezdi
        when(portChecker.check(eq("svc.local"), eq(8080), anyInt(), eq("HTTP"), any(), eq("2xx"), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(java.util.Map.of("open", true, "response_ms", 12L, "detail", "HTTP 200"));
        mvc.perform(post("/api/monitoring/port/test").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"svc.local\",\"port\":8080,\"protocol\":\"HTTP\",\"expect\":\"2xx\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.open").value(true))
                .andExpect(jsonPath("$.data.condition_met").value(true))
                .andExpect(jsonPath("$.data.detail").value("HTTP 200"))
                .andExpect(jsonPath("$.data.type").value("HTTP"));
        org.mockito.Mockito.verify(portMonitorRepo, org.mockito.Mockito.never())
                .save(any(com.sitemonitor.model.PortMonitor.class));
    }

    @Test
    @DisplayName("POST /keyword/test: canlı koşul testi (occurrences/condition_met/phrase)")
    void testKeyword_returnsResult() throws Exception {
        java.util.Map<String, Object> cr = new java.util.HashMap<>();
        cr.put("count", 5); cr.put("http_status", 200); cr.put("response_ms", 12L);
        when(keywordChecker.check(argThat((com.sitemonitor.service.keyword.KeywordCheckSpec sp) -> sp != null && "https://x.example.com".equals(sp.url())
                && "example".equals(sp.keyword())))).thenReturn(cr);   // kw Aşama 1: tek KeywordCheckSpec

        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                .contentType("application/json")
                .content("{\"url\":\"https://x.example.com\",\"keyword\":\"example\",\"operator\":\"GTE\",\"matchCount\":3,\"timeoutMs\":5000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.occurrences").value(5))
                .andExpect(jsonPath("$.data.condition_met").value(true))   // 5 >= 3
                .andExpect(jsonPath("$.data.phrase").value("en az 3 kez"));
    }

    @Test
    @DisplayName("POST /keyword/test (2026-10-04): koşul sağlanmazsa teşhis alanları (neden, ipucu, alıntı, yanıt bilgisi) döner; "
            + "beklenti (operatör + eşik) denetleyiciye geçer; koşul sağlanınca neden/ipucu/alıntı yok, yanıt bilgisi var")
    void testKeyword_returnsDiagnosisFields() throws Exception {
        java.util.Map<String, Object> fail = new java.util.HashMap<>();
        fail.put("count", 0); fail.put("http_status", 200); fail.put("response_ms", 30L);
        fail.put("failure_reason", "KEYWORD_NOT_FOUND"); fail.put("failure_detail", "Sayfa yüklendi ama kelime yok.");
        fail.put("hints", java.util.List.of("LOGIN_PAGE")); fail.put("excerpt", "Oturum açın Kullanıcı adı Parola");
        fail.put("final_url", "https://sso.example.com/login"); fail.put("redirect_count", 2);
        fail.put("content_type", "text/html"); fail.put("body_bytes", 4096); fail.put("body_truncated", false); fail.put("charset", "UTF-8");
        org.mockito.ArgumentCaptor<com.sitemonitor.service.keyword.KeywordCheckSpec> exp =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.keyword.KeywordCheckSpec.class);
        when(keywordChecker.check(exp.capture())).thenReturn(fail);
        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                .contentType("application/json")
                .content("{\"url\":\"https://kw.example.com\",\"keyword\":\"Kampanya\",\"operator\":\"GTE\",\"matchCount\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.condition_met").value(false))
                .andExpect(jsonPath("$.data.failure_reason").value("KEYWORD_NOT_FOUND"))
                .andExpect(jsonPath("$.data.failure_detail").value("Sayfa yüklendi ama kelime yok."))
                .andExpect(jsonPath("$.data.hints[0]").value("LOGIN_PAGE"))
                .andExpect(jsonPath("$.data.excerpt").value("Oturum açın Kullanıcı adı Parola"))
                .andExpect(jsonPath("$.data.final_url").value("https://sso.example.com/login"))
                .andExpect(jsonPath("$.data.redirect_count").value(2))
                .andExpect(jsonPath("$.data.content_type").value("text/html"))
                .andExpect(jsonPath("$.data.body_bytes").value(4096))
                .andExpect(jsonPath("$.data.charset").value("UTF-8"));
        assertThat(exp.getValue().operator()).isEqualTo("GTE");
        assertThat(exp.getValue().threshold()).isEqualTo(2);

        java.util.Map<String, Object> okRes = new java.util.HashMap<>(fail);
        okRes.put("count", 3);
        when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class))).thenReturn(okRes);
        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                .contentType("application/json")
                .content("{\"url\":\"https://kw.example.com\",\"keyword\":\"Kampanya\",\"operator\":\"GTE\",\"matchCount\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.condition_met").value(true))
                .andExpect(jsonPath("$.data.failure_reason").doesNotExist())
                .andExpect(jsonPath("$.data.hints").doesNotExist())
                .andExpect(jsonPath("$.data.excerpt").doesNotExist())
                .andExpect(jsonPath("$.data.final_url").value("https://sso.example.com/login"));
    }

    @Test
    @DisplayName("POST /keyword/test: url/keyword boş → 400")
    void testKeyword_blank_returns400() throws Exception {
        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                .contentType("application/json").content("{\"url\":\"\",\"keyword\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /keyword/{id}/response-series: kovalar avg/min/max/p95/down döner")
    void keywordResponseSeries_buckets() throws Exception {
        com.sitemonitor.model.KeywordMonitor km = new com.sitemonitor.model.KeywordMonitor(); km.setId(5L);
        when(keywordMonitorRepo.findById(5L)).thenReturn(Optional.of(km));   // IDOR guard artık findById + denyIfNotViewable
        // Aynı saat kovasında 3 kayıt (100/200/300 ms), biri down (ok=false)
        List<Object[]> rows = List.of(
                new Object[]{ "2026-06-24T10:05:00", 100L, true },
                new Object[]{ "2026-06-24T10:25:00", 300L, true },
                new Object[]{ "2026-06-24T10:45:00", 200L, false });
        when(keywordResultRepo.responseSeriesRaw(eq(5L), anyString(), anyString(), anyInt())).thenReturn(rows);

        mvc.perform(get("/api/monitoring/keyword/5/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bucket").value("hour"))
                .andExpect(jsonPath("$.data.series[0].count").value(3))
                .andExpect(jsonPath("$.data.series[0].down").value(1))
                .andExpect(jsonPath("$.data.series[0].avg").value(200))
                .andExpect(jsonPath("$.data.series[0].min").value(100))
                .andExpect(jsonPath("$.data.series[0].max").value(300))
                .andExpect(jsonPath("$.data.series[0].p95").value(300));
    }

    @Test
    @DisplayName("GET /scripted: hiç koşmamış monitörde checks/exit/duration anahtarları EKSİK değil NULL (0✓/0✗ yanılgısı)")
    void scriptedList_neverRun_returnsExplicitNullKeys() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(3L); m.setName("hic-kosmadi");
        when(scriptedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(scriptedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(any())).thenReturn(List.of());
        when(scriptedChecker.isAvailable()).thenReturn(true);

        mvc.perform(get("/api/monitoring/scripted").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitors[0].status").value("unknown"))
                // Anahtar VAR ve null — frontend '—' gösterir; anahtar eksik olsaydı `?? 0` "0✓/0✗" üretirdi.
                .andExpect(jsonPath("$.data.monitors[0].duration_ms").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.monitors[0].checks_passed").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.monitors[0].checks_failed").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.monitors[0].exit_code").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.monitors[0].error").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("POST /scripted/{id}/diagnose: bacaklar faz kırılımıyla döner; hedef script'ten çıkarılır")
    void scriptedDiagnose_returnsLegsWithPhases() throws Exception {
        // "Java çekiyor, k6 çekmiyor" ayrımını ölçen uç — sahada 288 koşumluk teşhis tıkanıklığı.
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(31L); m.setName("diag-monitor");
        m.setScript("export default function () { http.get('https://hedef.example/x'); }");
        when(scriptedMonitorRepo.findById(31L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.version()).thenReturn("v0.49.0");
        when(scriptedChecker.targetUrls(any())).thenReturn(List.of("https://hedef.example/x"));
        var phases = new com.sitemonitor.service.ScriptedCheckerService.Phases(
                0L, 41L, 0L, 0L, 0L, 0L, 281L, 316L, 1, 1L);
        when(scriptedChecker.probe(anyString(), anyBoolean(), anyBoolean())).thenReturn(
                new com.sitemonitor.service.ScriptedCheckerService.ScriptedResult(
                        "FAIL", false, 15000L, 0, null, null, null, null, null, null,
                        "tail", "Request Failed — request timeout", false, phases));

        mvc.perform(post("/api/monitoring/scripted/31/diagnose")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}")
                        .session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://hedef.example/x"))
                // Faz kırılımı bacağın İÇİNDE: teşhisin tamamı buna dayanıyor
                .andExpect(jsonPath("$.data.legs[0].phases.connecting_ms").value(41))
                .andExpect(jsonPath("$.data.legs[0].phases.tls_ms").value(0))
                .andExpect(jsonPath("$.data.legs[0].phases.data_received").value(316))
                .andExpect(jsonPath("$.data.legs[0].status").value("FAIL"));
    }

    @Test
    @DisplayName("POST /scripted/{id}/diagnose: hedef çıkarılamıyor ve verilmediyse 400 (sessiz yanlış sonda YOK)")
    void scriptedDiagnose_noTarget_returns400() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(32L); m.setName("hedefsiz");
        m.setScript("export default function () { const u = base + '/x'; http.get(u); }");
        when(scriptedMonitorRepo.findById(32L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(true);
        when(scriptedChecker.targetUrls(any())).thenReturn(List.of());

        mvc.perform(post("/api/monitoring/scripted/32/diagnose")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}")
                        .session(session("ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /scripted/{id}/diagnose: k6 yoksa 400 — sonda koşmuş gibi görünmesin")
    void scriptedDiagnose_noK6_returns400() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(33L); m.setName("k6siz");
        when(scriptedMonitorRepo.findById(33L)).thenReturn(Optional.of(m));
        when(scriptedChecker.isAvailable()).thenReturn(false);

        mvc.perform(post("/api/monitoring/scripted/33/diagnose")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}")
                        .session(session("ADMIN")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("k6 bulunamadı")));

        // 2026-10-30: etkin ikili VAR ama sürümü desteklenmiyor (ör. 0.49) — "bulunamadı" denmez, sürüm adlandırılır.
        when(scriptedChecker.unavailableMessage()).thenReturn(
                "Sentetik İzleme devre dışı — bu ortamdaki k6 sürümü (v0.49.0) desteklenmiyor; en az v2.0.0 gerekir.");
        mvc.perform(post("/api/monitoring/scripted/33/diagnose")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{}")
                        .session(session("ADMIN")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("v0.49.0")))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("bulunamadı"))));
    }

    // ── A10: bozuk env_json SESSIZCE sir silmemeli ─────────────────────────────
    //
    // buildEnvJson'daki `catch (Exception ignored)` yutulunca existingSecrets bos kaliyor ve
    // "deger degismedi" dali getOrDefault(name, "") ile BOS DIZE yaziyordu. Kullanici monitorun
    // yalnizca ADINI degistirip kaydettiginde (form sir alanlarini bos getirir — yazma-yalniz
    // sozlesmesi) tum secret env degiskenleri kalici olarak "" oluyordu: hicbir hata, hicbir log,
    // k6 kosumu bir sonraki turda kimlik dogrulama hatasiyla dusuyor ve sebebi gorunmuyordu.

    @Test
    @DisplayName("A10: env_json BOZUKKEN bos gelen sir, sessizce silinmez — 409 ve kayit YAZILMAZ")
    void scriptedUpdate_corruptEnvJson_refusesInsteadOfBlankingSecret() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(51L); m.setName("bozuk-env");
        m.setEnvJson("{bu gecerli JSON degil");          // yarim yazma / elle SQL duzeltmesi
        when(scriptedMonitorRepo.findById(51L)).thenReturn(Optional.of(m));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(51L)).thenReturn(Optional.empty());

        // Form sir alanini BOS getirir = "bu degeri degistirmedim" → eski enc korunmali.
        mvc.perform(put("/api/monitoring/scripted/51").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"env\":[{\"name\":\"TOKEN\",\"secret\":true,\"value\":\"\"}]}"))
                .andExpect(status().isConflict());

        // En onemlisi: bozuk kayit UZERINE yazilmadi — sir hala kurtarilabilir durumda.
        verify(scriptedMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("A10: env_json bozuk olsa da DEGER verilen sir kaydedilir (gereksiz yere engellenmez)")
    void scriptedUpdate_corruptEnvJson_stillSavesWhenValueSupplied() throws Exception {
        // Korunacak bir sey yoksa istek reddedilmemeli: kullanici degeri yeniden girerek
        // bozuk satiri ONARABILMELI.
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(52L); m.setName("bozuk-env-2");
        m.setEnvJson("{bu gecerli JSON degil");
        when(scriptedMonitorRepo.findById(52L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(52L)).thenReturn(Optional.empty());
        when(secretCipher.encrypt(anyString())).thenReturn("ENC(yeni)");

        mvc.perform(put("/api/monitoring/scripted/52").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"env\":[{\"name\":\"TOKEN\",\"secret\":true,\"value\":\"yeni-token\"}]}"))
                .andExpect(status().isOk());

        // updateScripted save'i IKI kez cagirir (surum defteri sonrasi yeniden kaydeder) —
        // burada onemli olan kaydedilen env'in yeni sifreli degeri tasimasi.
        verify(scriptedMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(org.mockito.ArgumentMatchers.argThat(
                sm -> sm.getEnvJson() != null && sm.getEnvJson().contains("ENC(yeni)")));
    }

    @Test
    @DisplayName("2026-11-19 toplu düzenleme: betik / env taşımayan sentetik güncelleme k6 taslağını SİLMEZ; içerik kaydı siler")
    void scriptedUpdate_partialBodyKeepsDraft() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(53L); m.setName("taslakli"); m.setTags("web"); m.setGroupName("Kurumsal");
        when(scriptedMonitorRepo.findById(53L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(53L)).thenReturn(Optional.empty());

        mvc.perform(put("/api/monitoring/scripted/53").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"tags\":\"web,yeni\"}"))
                .andExpect(status().isOk());
        verify(scriptedDraftRepo, never()).deleteByOwnerAndMonitorKey(any(), any());

        when(secretCipher.encrypt(anyString())).thenReturn("ENC(t)");
        mvc.perform(put("/api/monitoring/scripted/53").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"env\":[{\"name\":\"TOKEN\",\"secret\":true,\"value\":\"t\"}]}"))
                .andExpect(status().isOk());
        verify(scriptedDraftRepo).deleteByOwnerAndMonitorKey(any(), eq("53"));
    }

    @Test
    @DisplayName("2026-11-19: envanter türevi Port satırında bildirim grubu ETKİN (envanter) takımınınki olmalı; kayıtlı eski takımın grubu reddedilir")
    void portUpdate_derivedRow_groupOfEffectiveTeam() throws Exception {
        com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
        m.setId(61L); m.setName("Envanter portu"); m.setHost("envanter.local"); m.setPort(443);
        m.setTeamId(5L); m.setStandalone(false); m.setActive(true); m.setIntervalSeconds(300);
        when(portMonitorRepo.findById(61L)).thenReturn(Optional.of(m));
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class))).thenAnswer(a -> a.getArgument(0));
        CertificateInventory inv = new CertificateInventory();
        inv.setDomain("envanter.local"); inv.setTeamId(9L); inv.setActive(true);
        when(inventoryRepo.findByDomain("envanter.local")).thenReturn(Optional.of(inv));
        com.sitemonitor.model.NotificationGroup g9 = new com.sitemonitor.model.NotificationGroup();
        g9.setId(77L); g9.setTeamId(9L); g9.setActive(true);
        com.sitemonitor.model.NotificationGroup g5 = new com.sitemonitor.model.NotificationGroup();
        g5.setId(78L); g5.setTeamId(5L); g5.setActive(true);
        when(notificationGroupRepo.findById(77L)).thenReturn(Optional.of(g9));
        when(notificationGroupRepo.findById(78L)).thenReturn(Optional.of(g5));

        mvc.perform(put("/api/monitoring/port/61").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"notificationGroupId\":77}"))
                .andExpect(status().isOk());
        verify(portMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(org.mockito.ArgumentMatchers.argThat(
                pm -> Long.valueOf(77L).equals(pm.getNotificationGroupId())));

        mvc.perform(put("/api/monitoring/port/61").session(session("ADMIN")).header("X-Lang", "en")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"notificationGroupId\":78}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("does not belong to this team")));
    }

    @Test
    @DisplayName("PUT /scripted/{id} rename: açık SCRIPTED_FAIL alarmının domain bağı YENİ ada taşınır")
    void scriptedRename_movesOpenAlarmToNewName() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(4L); m.setName("eski-ad");
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(4L)).thenReturn(Optional.empty());
        com.sitemonitor.model.AlertEvent open = new com.sitemonitor.model.AlertEvent();
        open.setDomain("eski-ad"); open.setAlertType(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL);
        // Rename artık TÜM açık olayları okuyup sahiplik süzgecinden geçirir (2026-10-09) — tekil findOpenAlert değil.
        when(alertEventRepo.findOpenAlerts(eq("eski-ad"), eq(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL)))
                .thenReturn(List.of(open));

        mvc.perform(put("/api/monitoring/scripted/4").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"yeni-ad\"}"))
                .andExpect(status().isOk());

        // Alarm kaydının domain'i yeni ada çekilip kaydedildi (rename'de bağ kopmaz — delete akışının simetriği).
        verify(alertEventRepo).save(org.mockito.ArgumentMatchers.argThat(
                (com.sitemonitor.model.AlertEvent a) -> "yeni-ad".equals(a.getDomain())));
    }

    @Autowired org.springframework.context.ApplicationContext applicationContext;

    @Test
    @DisplayName("R2b · F: hedefli yazıcı varken rename açık alarmın yalnız domain kolonunu, yalnız hâlâ AÇIKSA yazar — bütün varlık kaydı yok, okunan alarm değişmez")
    void scriptedRename_withFieldWriter_rekeysTargeted() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(4L); m.setName("eski-ad");
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(4L)).thenReturn(Optional.empty());
        com.sitemonitor.model.AlertEvent open = new com.sitemonitor.model.AlertEvent();
        open.setId(77L); open.setDomain("eski-ad"); open.setAlertType(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL);
        when(alertEventRepo.findOpenAlerts(eq("eski-ad"), eq(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL)))
                .thenReturn(List.of(open));
        com.sitemonitor.service.AlertEventFieldWriter writer =
                org.mockito.Mockito.mock(com.sitemonitor.service.AlertEventFieldWriter.class);
        MonitoringController target = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        org.springframework.test.util.ReflectionTestUtils.setField(target, "alertFieldWriter", writer);
        try {
            mvc.perform(put("/api/monitoring/scripted/4").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"yeni-ad\"}"))
                    .andExpect(status().isOk());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(target, "alertFieldWriter", null);
        }

        verify(writer).writeValues(77L, java.util.Map.of("domain", "yeni-ad"), true);
        verify(alertEventRepo, never()).save(any(com.sitemonitor.model.AlertEvent.class));
        assertThat(open.getDomain()).as("okunan alarm değiştirilmez").isEqualTo("eski-ad");
    }

    // ── 2026-10-09 düzeltmeleri: rename sahipliği, Test özel başlığı, geri yükleme kaybı, alan adı silme türleri ──

    private static com.sitemonitor.model.AlertEvent scriptedAlarm(String name, long monitorId, long teamId) {
        com.sitemonitor.model.AlertEvent a = new com.sitemonitor.model.AlertEvent();
        a.setDomain(name); a.setAlertType(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL);
        a.setTeamId(teamId);
        a.setContextJson("{\"monitor_id\":" + monitorId + ",\"team_id\":" + teamId + "}");
        return a;
    }

    @Test
    @DisplayName("PUT /scripted/{id} rename: AYNI addaki BAŞKA takımın açık alarmı TAŞINMAZ — yalnız bu izlemenin olayı yeni ada geçer")
    void scriptedRename_doesNotMoveOtherTeamsAlarm() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(4L); m.setName("ortak-ad"); m.setTeamId(3L);
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(4L)).thenReturn(Optional.empty());
        com.sitemonitor.model.AlertEvent foreign = scriptedAlarm("ortak-ad", 99L, 7L);   // başka takımın aynı adlı izlemesi
        com.sitemonitor.model.AlertEvent own = scriptedAlarm("ortak-ad", 4L, 3L);
        when(alertEventRepo.findOpenAlerts(eq("ortak-ad"), eq(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL)))
                .thenReturn(List.of(foreign, own));

        mvc.perform(put("/api/monitoring/scripted/4").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"yeni-ad\"}"))
                .andExpect(status().isOk());

        assertThat(own.getDomain()).isEqualTo("yeni-ad");
        assertThat(foreign.getDomain()).as("başka takımın alarmı yerinde kalmalı").isEqualTo("ortak-ad");
        verify(alertEventRepo).save(own);
        verify(alertEventRepo, never()).save(foreign);
    }

    @Test
    @DisplayName("PUT /scripted/{id}: aynı takımda ZATEN kullanılan ada rename 400 — create ile aynı kural, alarm taşınmaz")
    void scriptedRename_toDuplicateName_isRejected() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(4L); m.setName("eski-ad"); m.setTeamId(3L);
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.existsDuplicate("dolu-ad", 3L, 4L)).thenReturn(true);

        mvc.perform(put("/api/monitoring/scripted/4").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dolu-ad\"}"))
                .andExpect(status().isBadRequest());

        verify(scriptedMonitorRepo, never()).save(any());
        verify(alertEventRepo, never()).findOpenAlerts(anyString(), anyString());
        assertThat(m.getName()).isEqualTo("eski-ad");
    }

    @Test
    @DisplayName("PUT /scripted/{id}: ad DEĞİŞMİYORSA mükerrer denetimi koşmaz — eski mükerrer kaydın ilgisiz düzenlemesi reddedilmez")
    void scriptedUpdate_sameName_skipsDuplicateCheck() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(4L); m.setName("eski-ad"); m.setTeamId(3L);
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(m));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(4L)).thenReturn(Optional.empty());
        when(scriptedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(true);   // eski veri: mükerrer zaten var

        mvc.perform(put("/api/monitoring/scripted/4").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"eski-ad\",\"intervalSeconds\":600}"))
                .andExpect(status().isOk());
        verify(scriptedMonitorRepo, never()).existsDuplicate(anyString(), any(), any());
    }

    @Test
    @DisplayName("POST /keyword/test: özel başlık YALNIZ global admin — sıradan kullanıcının gönderdiği başlık isteğe GİRMEZ")
    void testKeyword_customHeaders_onlyGlobalAdmin() throws Exception {
        when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class)))
                .thenReturn(new java.util.HashMap<>(java.util.Map.of("count", 1)));
        // Host başlığı izinli değil (kayıtta da reddedilir) — sınama izinli bir başlıkla
        String body = "{\"url\":\"https://x.example.com\",\"keyword\":\"a\",\"customHeaders\":\"X-Ic-Ortam: test\"}";

        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                        .contentType("application/json").content(body))
                .andExpect(status().isOk());
        verify(keywordChecker).check(argThat((com.sitemonitor.service.keyword.KeywordCheckSpec sp) -> sp.customHeaders() == null));

        org.mockito.Mockito.clearInvocations(keywordChecker);
        mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN"))
                        .contentType("application/json").content(body))
                .andExpect(status().isOk());
        verify(keywordChecker).check(argThat((com.sitemonitor.service.keyword.KeywordCheckSpec sp) -> "X-Ic-Ortam: test".equals(sp.customHeaders())));

        // kw §5: kısıtlı başlık (Host) kayıttaki gibi test ucunda da reddedilir — istek atılmaz
        org.mockito.Mockito.clearInvocations(keywordChecker);
        mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"url\":\"https://x.example.com\",\"keyword\":\"a\",\"customHeaders\":\"Host: ic.example.local\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("customHeaders"));
        verify(keywordChecker, never()).check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class));
    }

    @Test
    @DisplayName("Geri yükleme: SENTETİK izlemede monitoring.scripted/edit reddedilirse 403 — monitoring.crud ile atlatılamaz")
    void restoreChange_scripted_requiresScriptedPermission() throws Exception {
        org.mockito.Mockito.doThrow(new SecurityException("izin yok"))
                .when(permissionService).require(any(jakarta.servlet.http.HttpSession.class), eq("monitoring.scripted"), eq("edit"));

        mvc.perform(post("/api/monitoring/changes/scripted/4/1/restore").session(session("ADMIN")))
                .andExpect(status().isForbidden());
        verify(scriptedMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("Geri yükleme: SENTETİK izlemede script/description YAZILMAZ (snapshot'ta kırpılı) — diğer alanlar döner")
    void restoreChange_scripted_doesNotWriteScriptOrDescription() throws Exception {
        com.sitemonitor.model.ScriptedMonitor live = new com.sitemonitor.model.ScriptedMonitor();
        live.setId(4L); live.setName("canli-ad"); live.setTeamId(3L);
        live.setScript("export default function () { /* uzun gerçek betik */ }");
        live.setDescription("güncel açıklama");
        when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(live));
        when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        com.sitemonitor.model.MonitorChangeLog row = new com.sitemonitor.model.MonitorChangeLog();
        row.setId(1L); row.setResourceKind("SCRIPTED"); row.setResourceId(4L); row.setSeq(1); row.setTeamId(3L);
        // Geçmişteki betik 512 karakteri aştığı için kırpılmış hâliyle duruyor.
        row.setSnapshot("{\"name\":\"eski-ad\",\"script\":\"import http from 'k6/http';" + "x".repeat(150)
                + "\u2026(+900)\",\"description\":\"eski açıklama\"}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("SCRIPTED", 4L, 1)).thenReturn(Optional.of(row));

        mvc.perform(post("/api/monitoring/changes/scripted/4/1/restore").session(session("ADMIN")))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.ScriptedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.ScriptedMonitor.class);
        verify(scriptedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getName()).isEqualTo("eski-ad");
        assertThat(cap.getValue().getScript()).as("betik kırpılmış snapshot'la ezilmemeli")
                .isEqualTo("export default function () { /* uzun gerçek betik */ }");
        assertThat(cap.getValue().getDescription()).isEqualTo("güncel açıklama");
        verify(permissionService).require(any(jakarta.servlet.http.HttpSession.class), eq("monitoring.scripted"), eq("edit"));
    }

    @Test
    @DisplayName("Geri yükleme: maskeli (*****) ya da kırpılmış (…(+N)) değer geri YAZILMAZ ve atlananlarda bildirilir")
    void restoreChange_lossyValuesAreSkippedAndReported() throws Exception {
        com.sitemonitor.model.HttpMonitor live = new com.sitemonitor.model.HttpMonitor();
        live.setId(6L); live.setName("api"); live.setTeamId(3L);
        live.setUrl("https://svc:gercek-parola@api.example.com/health");
        live.setIntervalSeconds(300);
        when(httpMonitorRepo.findById(6L)).thenReturn(Optional.of(live));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        com.sitemonitor.model.MonitorChangeLog row = new com.sitemonitor.model.MonitorChangeLog();
        row.setId(2L); row.setResourceKind("HTTP"); row.setResourceId(6L); row.setSeq(3); row.setTeamId(3L);
        row.setSnapshot("{\"url\":\"https://*****:*****@api.example.com/eski\",\"intervalSeconds\":600}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("HTTP", 6L, 3)).thenReturn(Optional.of(row));

        mvc.perform(post("/api/monitoring/changes/http/6/3/restore").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped_masked[0]").value("url"));

        assertThat(live.getUrl()).as("kimlik bilgili URL yıldızlarla ezilmemeli")
                .isEqualTo("https://svc:gercek-parola@api.example.com/health");
        assertThat(live.getIntervalSeconds()).isEqualTo(600);
        verify(permissionService, never()).require(any(jakarta.servlet.http.HttpSession.class), eq("monitoring.scripted"), anyString());
    }

    @Test
    @DisplayName("DELETE /domain/{id}: duraklatmayla AYNI altı alarm türü sessizce kapanır (TRANSFER_LOCK + BLACKLIST dâhil)")
    void deleteDomain_closesAllDomainAlarmTypes() throws Exception {
        var m = new com.sitemonitor.model.DomainMonitor();
        m.setId(5L); m.setDomain("ornek.com.tr"); m.setTeamId(3L);
        when(domainMonitorRepo.findById(5L)).thenReturn(Optional.of(m));

        mvc.perform(delete("/api/monitoring/domain/5").session(session("ADMIN")))
                .andExpect(status().isOk());

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Collection<String>> types = org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
        verify(escalationService).resolveOpenAlertsSilently(eq("ornek.com.tr"), types.capture(), anyString(), any());
        assertThat(types.getValue()).containsExactlyInAnyOrder(
                com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_EXPIRY, com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_UNKNOWN,
                com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_STATUS, com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_CHANGED,
                com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, com.sitemonitor.service.EscalationService.TYPE_DOMAINMON_BLACKLIST);
        // Geçmiş katmanı da aynı sabiti okur (tek kaynak).
        assertThat(MonitoringController.DOMAINMON_ALERT_TYPES).containsExactlyInAnyOrderElementsOf(types.getValue());
    }

    private com.sitemonitor.model.DomainMonitor domainForUpdate() {
        var m = new com.sitemonitor.model.DomainMonitor();
        m.setId(6L); m.setDomain("ornek.com.tr"); m.setTeamId(3L); m.setName("Örnek"); m.setActive(true);
        m.setThresholdsCsv("60,abc");   // eski sürümün bozuk ama kayıtlı değeri
        when(domainMonitorRepo.findById(6L)).thenReturn(Optional.of(m));
        when(domainMonitorRepo.save(any(com.sitemonitor.model.DomainMonitor.class))).thenAnswer(a -> a.getArgument(0));
        return m;
    }

    @Test
    @DisplayName("2026-11-15 PUT /domain/{id}: geçersiz alan adı SESSİZCE yok sayılmaz — 400 field=domain, kayıt yok (eskiden 200 + eski alan adı)")
    void updateDomain_invalidDomain_400() throws Exception {
        domainForUpdate();
        when(publicSuffixService.registrableDomain("not a domain")).thenReturn(null);
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"not a domain\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("domain"));
        verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
    }

    @Test
    @DisplayName("2026-11-15 PUT /domain/{id}: DEĞİŞMEYEN alan adı (PSL artık çözemese de) ve dokunulmamış eski eşik değeri yeniden doğrulanmaz — 200")
    void updateDomain_unchangedValues_notRevalidated() throws Exception {
        domainForUpdate();
        when(publicSuffixService.registrableDomain(anyString())).thenReturn(null);
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"ornek.com.tr\",\"thresholdsCsv\":\"60,abc\",\"name\":\"Yeni ad\"}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DomainMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DomainMonitor.class);
        verify(domainMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getDomain()).isEqualTo("ornek.com.tr");
        assertThat(cap.getValue().getName()).isEqualTo("Yeni ad");
        verify(domainMonitorRepo, never()).existsDuplicate(anyString(), any(), any());
    }

    @Test
    @DisplayName("2026-11-15 PUT /domain/{id}: başka bir izlemenin alan adına çevirmek oluşturmadaki mükerrer kuralına takılır — 400 field=domain")
    void updateDomain_duplicateDomain_400() throws Exception {
        domainForUpdate();
        when(publicSuffixService.registrableDomain("baska.com.tr")).thenReturn("baska.com.tr");
        when(domainMonitorRepo.existsDuplicate("baska.com.tr", 3L, 6L)).thenReturn(true);
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"baska.com.tr\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("domain"));
        verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
        // mükerrer değilse alan adı değişir
        when(domainMonitorRepo.existsDuplicate("baska.com.tr", 3L, 6L)).thenReturn(false);
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"baska.com.tr\"}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DomainMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DomainMonitor.class);
        verify(domainMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getDomain()).isEqualTo("baska.com.tr");
    }

    @Test
    @DisplayName("2026-11-15 PUT /domain/{id}: DEĞİŞEN hatırlatma eşikleri doğrulanır — \"abc\" / aralık dışı / >255 karakter 400 field=thresholdsCsv; geçerli liste kaydedilir")
    void updateDomain_thresholdsValidated() throws Exception {
        domainForUpdate();
        for (String bad : List.of("abc", "60,x", "4000", "", ";;", "7".repeat(260))) {
            if (bad.isEmpty()) continue;   // boş gönderim eski değeri korur (değişiklik değil)
            mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"thresholdsCsv\":\"" + bad + "\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("thresholdsCsv"));
        }
        verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"thresholdsCsv\":\"90; 30 7,0\"}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DomainMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DomainMonitor.class);
        verify(domainMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getThresholdsCsv()).isEqualTo("90; 30 7,0");
    }

    @Test
    @DisplayName("A3 (2026-11-15) PUT /domain/{id}: alan adı değişince ESKİ alan adının DOMAINMON alarmları kayıttan SONRA sessiz kapanır, plan kaldırılır")
    void updateDomain_domainChange_closesOldAlarmsAndClearsPlan() throws Exception {
        var m = domainForUpdate();
        m.setRenewalPlannedAt("2026-12-01");
        when(publicSuffixService.registrableDomain("yeni.com.tr")).thenReturn("yeni.com.tr");
        when(domainRenewalPlans.clearForDomainChange(any(), eq("ornek.com.tr"), any())).thenReturn("2026-12-01");
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"yeni.com.tr\"}"))
                .andExpect(status().isOk());
        var order = org.mockito.Mockito.inOrder(domainMonitorRepo, escalationService, domainRenewalPlans);
        order.verify(domainMonitorRepo).save(any(com.sitemonitor.model.DomainMonitor.class));
        order.verify(escalationService).resolveOpenAlertsSilently(eq("ornek.com.tr"), anyCollection(),
                eq("Sistem (alan adı değişti)"), org.mockito.ArgumentMatchers.argThat(ctx ->
                        ctx != null && ctx.get("monitor_id") instanceof Number n && n.longValue() == 6L));
        order.verify(domainRenewalPlans).clearForDomainChange(any(), eq("ornek.com.tr"), any());
        verify(auditService).recordAction(eq("MONITOR_RENEWAL_PLAN_CLEARED"), any(), eq("DOMAIN_MONITOR"), eq("6"), any(), any());
    }

    @Test
    @DisplayName("A3 (2026-11-15) PUT /domain/{id}: alan adı DEĞİŞMEDİYSE (yalnız ad) eski alarmlara ve plana dokunulmaz")
    void updateDomain_sameDomain_noClose() throws Exception {
        domainForUpdate();
        when(publicSuffixService.registrableDomain("ORNEK.com.tr")).thenReturn("ornek.com.tr");
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"ORNEK.com.tr\",\"name\":\"Yeni ad\"}"))
                .andExpect(status().isOk());
        verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), anyCollection(), anyString(), any());
        verify(domainRenewalPlans, never()).clearForDomainChange(any(), any(), any());
    }

    @Test
    @DisplayName("LOW 1 (2026-11-15) PUT /domain/{id}: eski karışık harfli alan adı küçük harfe dönünce ESKİ yazımın alarmları kapanır, plan KALIR")
    void updateDomain_caseOnlyChange_closesOldKeyKeepsPlan() throws Exception {
        var m = domainForUpdate();
        m.setDomain("Ornek.com.tr");
        m.setRenewalPlannedAt("2026-12-01");
        when(publicSuffixService.registrableDomain("ornek.com.tr")).thenReturn("ornek.com.tr");
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"ornek.com.tr\"}"))
                .andExpect(status().isOk());
        verify(escalationService).resolveOpenAlertsSilently(eq("Ornek.com.tr"), anyCollection(), eq("Sistem (alan adı değişti)"), any());
        verify(domainRenewalPlans, never()).clearForDomainChange(any(), any(), any());
    }

    @Test
    @DisplayName("LOW 7 (2026-11-15) PUT /domain/{id}: plan kaldırma hata verse de kaydedilmiş güncelleme 200 döner (500 değil)")
    void updateDomain_planClearFails_stillOk() throws Exception {
        var m = domainForUpdate();
        m.setRenewalPlannedAt("2026-12-01");
        when(publicSuffixService.registrableDomain("yeni.com.tr")).thenReturn("yeni.com.tr");
        when(domainRenewalPlans.clearForDomainChange(any(), any(), any())).thenThrow(new RuntimeException("db down"));
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"yeni.com.tr\"}"))
                .andExpect(status().isOk());
        verify(domainMonitorRepo).save(any(com.sitemonitor.model.DomainMonitor.class));
        verify(auditService, never()).recordAction(eq("MONITOR_RENEWAL_PLAN_CLEARED"), any(jakarta.servlet.http.HttpSession.class), any(String.class), any(), any(), any());
    }

    @Test
    @DisplayName("M1 (2026-11-15) POST /domain/{id}/check: izleme başına dakikada 6 (canlı sorguyla ortak pencere) → 429 + Retry-After; başka izlemeler etkilenmez (kullanıcı penceresi YOK)")
    void domainCheck_perMonitorWindowOnly() throws Exception {
        java.util.Map<String, Object> r = new java.util.HashMap<>(java.util.Map.of("status", "OK"));
        when(domainChecker.checkManual(any())).thenReturn(r);
        MockHttpSession s = session("ADMIN");
        s.setAttribute("username", "m1-bulk");
        for (long id = 7701; id <= 7708; id++) {   // toplu "Şimdi kontrol et": 8 FARKLI izleme, aynı kullanıcı — hepsi geçer
            var m = new com.sitemonitor.model.DomainMonitor();
            m.setId(id); m.setDomain("d" + id + ".com.tr"); m.setTeamId(1L); m.setActive(true);
            when(domainMonitorRepo.findById(id)).thenReturn(Optional.of(m));
            mvc.perform(post("/api/monitoring/domain/" + id + "/check").session(s)).andExpect(status().isOk());
        }
        for (int i = 1; i < com.sitemonitor.service.DomainLiveLookupLimiter.PER_MINUTE; i++)
            mvc.perform(post("/api/monitoring/domain/7701/check").session(s)).andExpect(status().isOk());
        mvc.perform(post("/api/monitoring/domain/7701/check").session(s))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("6")));
        verify(domainChecker, org.mockito.Mockito.times(8 + com.sitemonitor.service.DomainLiveLookupLimiter.PER_MINUTE - 1)).checkManual(any());
    }

    @Test
    @DisplayName("LOW 4 (2026-11-15) yenileme planı tarihi geçerli bir GÜN olmalı: \"2026-02-31\" tekil ve toplu uçta 400 field=date")
    void renewalPlan_impossibleDate_400() throws Exception {
        var m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7710L); m.setDomain("x.com.tr"); m.setTeamId(1L); m.setActive(true);
        when(domainMonitorRepo.findById(7710L)).thenReturn(Optional.of(m));
        mvc.perform(post("/api/monitoring/domain/7710/renewal-plan").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"date\":\"2026-02-31\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("date"));
        mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"set\",\"ids\":[7710],\"date\":\"2026-02-31\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("date"));
        verify(domainRenewalPlans, never()).plan(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("M2 (2026-11-15) bulk clear: koşullu kaldırma 0 satır (plan arada değişti) → atlandı changed_meanwhile, denetim yok")
    void bulkRenewalPlan_clear_changedMeanwhile() throws Exception {
        bulkDomain(7720L, 5L, "2026-12-20");
        when(domainRenewalPlans.unplan(any(), any())).thenAnswer(i -> i.getArgument(0));   // plan bellekte duruyor = yazılmadı
        mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"clear\",\"ids\":[7720]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("skipped"))
                .andExpect(jsonPath("$.data.results[0].reason").value("changed_meanwhile"));
        verify(auditService, never()).recordAction(eq("MONITOR_RENEWAL_PLAN_CLEARED"), any(jakarta.servlet.http.HttpSession.class), any(String.class), any(), any(), any());
    }

    @Test
    @DisplayName("A4 (2026-11-15) GET /domain/{id}/registration?live=true: plan zamanlanmış sonuç gibi değerlendirilir; dakikada 6'dan sonra 429 + Retry-After")
    void domainRegistration_live_evaluatesPlanAndIsRateLimited() throws Exception {
        var m = domainForUpdate();
        java.util.Map<String, Object> r = new java.util.HashMap<>(java.util.Map.of("status", "OK", "expiry_date", "2027-12-01"));
        when(domainChecker.checkManual(any())).thenReturn(r);
        MockHttpSession s = session("ADMIN");
        s.setAttribute("username", "live-a4");   // sınırlayıcı pod belleği: başka testlerin kullanıcı penceresinden ayrı
        for (int i = 0; i < com.sitemonitor.service.DomainLiveLookupLimiter.PER_MINUTE; i++) {
            mvc.perform(get("/api/monitoring/domain/6/registration").param("live", "true").session(s))
                    .andExpect(status().isOk());
        }
        verify(domainRenewalPlans, org.mockito.Mockito.times(com.sitemonitor.service.DomainLiveLookupLimiter.PER_MINUTE)).onCheckResult(m, r);
        mvc.perform(get("/api/monitoring/domain/6/registration").param("live", "true").session(s))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        verify(domainChecker, org.mockito.Mockito.times(com.sitemonitor.service.DomainLiveLookupLimiter.PER_MINUTE)).checkManual(any());
        // canlı olmayan okuma sınırsız
        mvc.perform(get("/api/monitoring/domain/6/registration").session(s)).andExpect(status().isOk());
    }

    private com.sitemonitor.model.DomainMonitor bulkDomain(long id, long team, String plannedAt) {
        var m = new com.sitemonitor.model.DomainMonitor();
        m.setId(id); m.setDomain("d" + id + ".com.tr"); m.setName("İzleme " + id); m.setTeamId(team); m.setActive(true);
        m.setRenewalPlannedAt(plannedAt);
        when(domainMonitorRepo.findById(id)).thenReturn(Optional.of(m));
        return m;
    }

    private com.sitemonitor.model.DomainCheck expiryCheck(String expiry) {
        var c = new com.sitemonitor.model.DomainCheck();
        c.setExpiryDate(expiry);
        return c;
    }

    @Test
    @DisplayName("D1 (2026-11-15) POST /domain/renewal-plan/bulk set: satır başına tekil kural — yapıldı / bitiş yok / zaten / kapsam dışı / görünmez (ad sızmaz)")
    void bulkRenewalPlan_set_perRowRules() throws Exception {
        bulkDomain(1L, 5L, null);
        bulkDomain(2L, 5L, null);
        bulkDomain(3L, 5L, "2026-12-20");
        bulkDomain(4L, 9L, null);       // görünür (paylaşım VIEW) ama yönetilemez
        bulkDomain(6L, 77L, null);      // hiç görünmez
        when(domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(eq(1L), eq("NONE"))).thenReturn(Optional.of(expiryCheck("2027-01-10")));
        when(domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(eq(2L), eq("NONE"))).thenReturn(Optional.empty());
        when(domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(eq(3L), eq("NONE"))).thenReturn(Optional.of(expiryCheck("2027-01-10")));
        when(domainRenewalPlans.plan(any(), any(), any(), any(), any())).thenAnswer(i -> i.getArgument(0));
        MockHttpSession s = session("USER");
        s.setAttribute("teamId", 5L);
        s.setAttribute("viewTeamIds", List.of(5L));
        s.setAttribute("memberTeamIds", List.of(5L));
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(9L)));
        mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(s)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"set\",\"ids\":[1,2,3,4,6,1],\"date\":\"2026-12-20\",\"note\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.done").value(1))
                .andExpect(jsonPath("$.data.skipped").value(4))
                .andExpect(jsonPath("$.data.results.length()").value(5))
                .andExpect(jsonPath("$.data.results[0].status").value("done"))
                .andExpect(jsonPath("$.data.results[1].reason").value("no_expiry"))
                .andExpect(jsonPath("$.data.results[2].reason").value("unchanged"))
                .andExpect(jsonPath("$.data.results[3].reason").value("out_of_scope"))
                .andExpect(jsonPath("$.data.results[3].name").value("İzleme 4"))
                .andExpect(jsonPath("$.data.results[4].reason").value("not_found"))
                .andExpect(jsonPath("$.data.results[4].name").doesNotExist());
        verify(domainRenewalPlans, org.mockito.Mockito.times(1)).plan(any(), eq("2026-12-20"), any(), eq("2027-01-10"), any());
        verify(auditService, org.mockito.Mockito.times(1)).recordAction(eq("MONITOR_RENEWAL_PLANNED"), any(), eq("DOMAIN_MONITOR"), eq("1"), any(), any());
    }

    @Test
    @DisplayName("D1 (2026-11-15) bulk clear: planı olan kaldırılır (tekil denetim satırı), olmayan atlanır; hata satırı 'failed' + güvenli ileti")
    void bulkRenewalPlan_clear_andFailure() throws Exception {
        bulkDomain(1L, 5L, "2026-12-20");
        bulkDomain(2L, 5L, null);
        bulkDomain(3L, 5L, "2026-12-21");
        when(domainRenewalPlans.unplan(argThat(m -> m != null && m.getId() == 1L), any())).thenAnswer(i -> {
            com.sitemonitor.model.DomainMonitor x = i.getArgument(0);
            x.setRenewalPlannedAt(null);   // koşullu kaldırma 1 satır → bellek kopyası da temizlenir (M2)
            return x;
        });
        when(domainRenewalPlans.unplan(argThat(m -> m != null && m.getId() == 3L), any())).thenThrow(new RuntimeException("SQLState 23505 secret"));
        mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"clear\",\"ids\":[1,2,3]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.done").value(1))
                .andExpect(jsonPath("$.data.skipped").value(1))
                .andExpect(jsonPath("$.data.failed").value(1))
                .andExpect(jsonPath("$.data.results[1].reason").value("unchanged"))
                .andExpect(jsonPath("$.data.results[2].status").value("failed"))
                .andExpect(jsonPath("$.data.results[2].message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("SQLState"))));
        verify(auditService, org.mockito.Mockito.times(1)).recordAction(eq("MONITOR_RENEWAL_PLAN_CLEARED"), any(), eq("DOMAIN_MONITOR"), eq("1"), any(), any());
    }

    @Test
    @DisplayName("D1 (2026-11-15) bulk doğrulama: boş liste / > 200 / bilinmeyen işlem / bozuk tarih → 400 field, hiçbir şey yazılmaz")
    void bulkRenewalPlan_validation() throws Exception {
        String[][] cases = {
                {"{\"action\":\"set\",\"ids\":[],\"date\":\"2026-12-20\"}", "ids"},
                {"{\"action\":\"noop\",\"ids\":[1]}", "action"},
                {"{\"action\":\"set\",\"ids\":[1],\"date\":\"20-12-2026\"}", "date"},
        };
        for (String[] c : cases) {
            mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(c[0]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value(c[1]));
        }
        StringBuilder many = new StringBuilder("[");
        for (int i = 1; i <= 201; i++) many.append(i == 1 ? "" : ",").append(i);
        mvc.perform(post("/api/monitoring/domain/renewal-plan/bulk").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"clear\",\"ids\":" + many + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("ids"));
        verify(domainRenewalPlans, never()).plan(any(), any(), any(), any(), any());
        verify(domainRenewalPlans, never()).unplan(any(), any());
        verify(domainMonitorRepo, never()).findById(anyLong());
    }

    @Test
    @DisplayName("2026-11-15 PUT /domain/{id}: geçersiz eşik 400'ü YAN ETKİDEN ÖNCE — duraklatma alarmları kapatmaz, grup oluşturulmaz, kayıt yok")
    void updateDomain_invalidThresholds_noSideEffects() throws Exception {
        domainForUpdate();
        mvc.perform(put("/api/monitoring/domain/6").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"thresholdsCsv\":\"abc\",\"active\":false,\"groupName\":\"Yeni grup\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("thresholdsCsv"));
        verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(), anyString(), any());
        verify(monitoringGroupService, never()).getOrCreateFor(any(), any(), any(), any());
        verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
    }

    @Test
    @DisplayName("2026-11-15 POST /domain: geçersiz eşik 400 — grup oluşturulmadan, kayıt yazılmadan")
    void createDomain_invalidThresholds_noSideEffects() throws Exception {
        when(publicSuffixService.registrableDomain("yeni.com.tr")).thenReturn("yeni.com.tr");
        mvc.perform(post("/api/monitoring/domain").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"yeni.com.tr\",\"teamId\":3,\"thresholdsCsv\":\"60,abc\",\"groupName\":\"Yeni grup\",\"tags\":\"t1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("thresholdsCsv"));
        verify(monitoringGroupService, never()).getOrCreateFor(any(), any(), any(), any());
        verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
    }

    @Test
    @DisplayName("SÖZLEŞME: TÜM response-series endpoint'leri kova zarfı döner (ham Object[] yasak) + endpoint sayısı kilidi")
    void responseSeries_contract_allEndpoints() throws Exception {
        List<Object[]> raw = List.of(
                new Object[]{ "2026-08-06T10:05:00", 100L, true  },
                new Object[]{ "2026-08-06T10:25:00", 0L,   false });

        var kw = new com.sitemonitor.model.KeywordMonitor();  kw.setId(1L);
        var pg = new com.sitemonitor.model.PingMonitor();     pg.setId(1L);
        var hm = new com.sitemonitor.model.HttpMonitor();     hm.setId(1L);
        var pm = new com.sitemonitor.model.PageMonitor();     pm.setId(1L);
        var sm = new com.sitemonitor.model.ScriptedMonitor(); sm.setId(1L);
        var psm = new com.sitemonitor.model.PageSpeedMonitor(); psm.setId(1L);
        // [checkedAt, responseMs, ttfbMs, totalBytes, requestCount, ok]
        List<Object[]> rawPageSpeed = List.of(
                new Object[]{ "2026-08-06T10:05:00", 100, 30, 2048L, 12, true  },
                new Object[]{ "2026-08-06T10:25:00", 0,   0,  0L,    0,  false });

        // Tür → (mock hazırlığı, URL). YENİ monitör türü eklerken buraya bir satır ekle — aşağıdaki
        // refleksiyon kilidi eklemeyi ZORLAR (2026-08 scripted çökmesi: kopyala-yapıştır ham dönüş).
        // URL de spec'te taşınıyor: sertifika serisi domain-anahtarlı ("/uptime/{domain}/ssl/response-series"),
        // diğerleri id-anahtarlı → tek kalıba sığmıyor.
        // expectedAvg: kova ortalamasi. Varsayilan 50 = (100+0)/2, yani BASARISIZ kontrolun
        // 0 ms'i de ortalamaya katilir (tum turlerde mevcut davranis). Sayfa Hizi bilincli
        // olarak AYRILIR — asagida gerekcesiyle.
        record Spec(Runnable setup, String url, int expectedAvg) {
            Spec(Runnable setup, String url) { this(setup, url, 50); }
        }
        java.util.Map<String, Spec> specs = new java.util.LinkedHashMap<>();
        specs.put("keyword",  new Spec(() -> { when(keywordMonitorRepo.findById(1L)).thenReturn(Optional.of(kw));
            when(keywordResultRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/keyword/1/response-series"));
        specs.put("ping",     new Spec(() -> { when(pingMonitorRepo.findById(1L)).thenReturn(Optional.of(pg));
            when(pingCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/ping/1/response-series"));
        com.sitemonitor.model.PortMonitor pom = new com.sitemonitor.model.PortMonitor();
        pom.setId(1L); pom.setHost("x"); pom.setPort(443); pom.setTeamId(1L); pom.setActive(true);
        com.sitemonitor.model.DnsMonitor dmo = new com.sitemonitor.model.DnsMonitor();
        dmo.setId(1L); dmo.setDomain("x.example.com"); dmo.setRecordType("A"); dmo.setTeamId(1L); dmo.setActive(true);
        specs.put("port",     new Spec(() -> { when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(pom));
            when(portCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/port/1/response-series"));
        specs.put("dns",      new Spec(() -> { when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(dmo));
            when(dnsRecordRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/dns/1/response-series"));
        specs.put("http",     new Spec(() -> { when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(hm));
            when(httpCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/http/1/response-series"));
        specs.put("page",     new Spec(() -> { when(pageMonitorRepo.findById(1L)).thenReturn(Optional.of(pm));
            when(pageCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/page/1/response-series"));
        specs.put("scripted", new Spec(() -> { when(scriptedMonitorRepo.findById(1L)).thenReturn(Optional.of(sm));
            when(scriptedCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/scripted/1/response-series"));
        // Sayfa hızı serisi TEK sorguda dört metrik döner ([ts, load, ttfb, bytes, requests, ok]) ve
        // controller istenen kolonu projekte eder → ham satır 6 elemanlı, zarf yine aynı huniden geçer.
        // Sayfa Hizi: BASARISIZ olcumun degeri seriye HIC girmez (null gecilir) → ortalama 100,
        // 50 degil. Alinamayan bir sayfa 0 bayt / 0 istek olarak kaydediliyor; onlari cizmek
        // grafigi asagi cekip "sayfa hafifledi" gibi okuturdu. Kesinti AYRI kirmizi isaretle
        // gosterildigi icin bilgi kaybolmuyor (down sayaci asagida yine 1).
        specs.put("pagespeed", new Spec(() -> { when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psm));
            when(pageSpeedCheckRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(rawPageSpeed); },
            "/api/monitoring/pagespeed/1/response-series", 100));
        // Veritabanı sorgu izlemesi (2026-10-31): seri [ts, durationMs, rowCount, metricValue, ok, status]; HATA (FAIL)
        // çalıştırmasının değeri seriye GİRMEZ (Sayfa Hızı gibi) → ortalama 100, kesinti sayacı yine 1.
        var dqm = new com.sitemonitor.model.DbQueryMonitor(); dqm.setId(1L); dqm.setTeamId(1L);
        List<Object[]> rawDbQuery = List.of(
                new Object[]{ "2026-08-06T10:05:00", 100, 3, 1.5, true,  "OK"   },
                new Object[]{ "2026-08-06T10:25:00", 0,   0, null, false, "FAIL" });
        specs.put("dbquery", new Spec(() -> { when(dbQueryMonitorRepo.findById(1L)).thenReturn(Optional.of(dqm));
            when(dbQueryCheckRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(rawDbQuery); },
            "/api/monitoring/dbquery/1/response-series", 100));
        // Nabız izleme (2026-11-26): seri [receivedAt, durationMs, ok, signal] — yalnız süreli sonuçlar (SUCCESS / FAIL);
        // başarısız çalışmanın süresi de gerçek bir ölçümdür → ortalamaya girer (varsayılan 50), kesinti işareti ok=false.
        var hbm = new com.sitemonitor.model.HeartbeatMonitor(); hbm.setId(1L); hbm.setTeamId(1L);
        List<Object[]> rawHeartbeat = List.of(
                new Object[]{ "2026-08-06T10:05:00", 100L, true,  "SUCCESS" },
                new Object[]{ "2026-08-06T10:25:00", 0L,   false, "FAIL"    });
        specs.put("heartbeat", new Spec(() -> { when(heartbeatMonitorRepo.findById(1L)).thenReturn(Optional.of(hbm));
            when(heartbeatEventRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(rawHeartbeat); },
            "/api/monitoring/heartbeat/1/response-series"));
        specs.put("ssl",      new Spec(() -> { when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(inv("a.com")));
            when(certCheckRepo.responseSeriesRaw(eq("a.com"), anyString(), anyString(), anyInt())).thenReturn(raw); },
            "/api/monitoring/uptime/a.com/ssl/response-series"));

        // KİLİT: controller'daki "/response-series" GetMapping sayısı == bu testteki tür sayısı.
        long mappedCount = java.util.Arrays.stream(MonitoringController.class.getDeclaredMethods())
                .map(m -> m.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class))
                .filter(java.util.Objects::nonNull)
                .flatMap(a -> java.util.Arrays.stream(a.value()))
                .filter(p -> p.endsWith("/response-series"))
                .count();
        org.junit.jupiter.api.Assertions.assertEquals(specs.size(), mappedCount,
                "Yeni bir response-series endpoint'i eklendi ama bu sözleşme testine eklenmedi. "
                + "Dönüşü MUTLAKA buildResponseSeries hunisinden geçir ve specs map'ine türünü ekle.");

        for (var e : specs.entrySet()) {
            e.getValue().setup().run();
            mvc.perform(get(e.getValue().url() + "?days=7").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    // Zarf alanları var; series elemanı ham DİZİ değil, ts'li OBJE.
                    .andExpect(jsonPath("$.data.bucket").value("hour"))
                    .andExpect(jsonPath("$.data.unit").value("ms"))
                    .andExpect(jsonPath("$.data.series[0].ts").isString())
                    .andExpect(jsonPath("$.data.series[0].count").value(2))
                    .andExpect(jsonPath("$.data.series[0].down").value(1))
                    .andExpect(jsonPath("$.data.series[0].avg").value(e.getValue().expectedAvg()));
        }
    }

    @Test
    @DisplayName("İ1 madde 5: TÜM türlerin grafiğinde alarm dönemleri (yalnız alerts.read ile — yoksa anahtar yok) + değişiklik işaretleri; sertifika serisi değişmez")
    void responseSeries_alarmPeriodsAndChanges_allTypes() throws Exception {
        List<Object[]> raw = List.<Object[]>of(new Object[]{ "2026-08-06T10:05:00", 100L, true });
        record T(String key, Long team, Runnable setup, String url, String kind) {}
        var kw = new com.sitemonitor.model.KeywordMonitor();  kw.setId(1L); kw.setUrl("https://k.example.com"); kw.setTeamId(1L);
        var pg = new com.sitemonitor.model.PingMonitor();     pg.setId(1L); pg.setHost("p.example.com"); pg.setTeamId(1L);
        var hm = new com.sitemonitor.model.HttpMonitor();     hm.setId(1L); hm.setUrl("https://h.example.com"); hm.setTeamId(1L);
        var pm = new com.sitemonitor.model.PageMonitor();     pm.setId(1L); pm.setUrl("https://pg.example.com"); pm.setTeamId(1L);
        var sm = new com.sitemonitor.model.ScriptedMonitor(); sm.setId(1L); sm.setName("Giriş akışı"); sm.setTeamId(1L);
        var psm = new com.sitemonitor.model.PageSpeedMonitor(); psm.setId(1L); psm.setUrl("https://ps.example.com"); psm.setTeamId(1L);
        com.sitemonitor.model.PortMonitor pom = new com.sitemonitor.model.PortMonitor();
        pom.setId(1L); pom.setHost("po.example.com"); pom.setPort(443); pom.setTeamId(1L); pom.setActive(true); pom.setStandalone(true);
        com.sitemonitor.model.DnsMonitor dmo = new com.sitemonitor.model.DnsMonitor();
        dmo.setId(1L); dmo.setDomain("d.example.com"); dmo.setRecordType("A"); dmo.setTeamId(1L); dmo.setActive(true); dmo.setStandalone(true);
        var dqm = new com.sitemonitor.model.DbQueryMonitor(); dqm.setId(1L); dqm.setTeamId(1L); dqm.setName("Sipariş kuyruğu");
        var hbm = new com.sitemonitor.model.HeartbeatMonitor(); hbm.setId(1L); hbm.setTeamId(1L); hbm.setName("Gece yedeği");
        List<T> types = List.of(
                new T("https://k.example.com", 1L, () -> { when(keywordMonitorRepo.findById(1L)).thenReturn(Optional.of(kw));
                    when(keywordResultRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/keyword/1/response-series", "KEYWORD"),
                new T("p.example.com", 1L, () -> { when(pingMonitorRepo.findById(1L)).thenReturn(Optional.of(pg));
                    when(pingCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/ping/1/response-series", "PING"),
                new T("po.example.com", 1L, () -> { when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(pom));
                    when(portCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/port/1/response-series", "PORT"),
                new T("d.example.com", 1L, () -> { when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(dmo));
                    when(dnsRecordRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/dns/1/response-series", "DNS"),
                new T("https://h.example.com", 1L, () -> { when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(hm));
                    when(httpCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/http/1/response-series", "HTTP"),
                new T("https://pg.example.com", 1L, () -> { when(pageMonitorRepo.findById(1L)).thenReturn(Optional.of(pm));
                    when(pageCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/page/1/response-series", "PAGE"),
                new T("Giriş akışı", 1L, () -> { when(scriptedMonitorRepo.findById(1L)).thenReturn(Optional.of(sm));
                    when(scriptedCheckRepo.responseSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(raw); },
                        "/api/monitoring/scripted/1/response-series", "SCRIPTED"),
                new T("https://ps.example.com", 1L, () -> { when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psm));
                    when(pageSpeedCheckRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(List.<Object[]>of(
                            new Object[]{ "2026-08-06T10:05:00", 100, 30, 2048L, 12, true })); },
                        "/api/monitoring/pagespeed/1/response-series", "PAGESPEED"),
                new T("Sipariş kuyruğu", 1L, () -> { when(dbQueryMonitorRepo.findById(1L)).thenReturn(Optional.of(dqm));
                    when(dbQueryCheckRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(List.<Object[]>of(
                            new Object[]{ "2026-08-06T10:05:00", 100, 3, 1.5, true, "OK" })); },
                        "/api/monitoring/dbquery/1/response-series", "DBQUERY"),
                new T("Gece yedeği", 1L, () -> { when(heartbeatMonitorRepo.findById(1L)).thenReturn(Optional.of(hbm));
                    when(heartbeatEventRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(List.<Object[]>of(
                            new Object[]{ "2026-08-06T10:05:00", 100L, true, "SUCCESS" })); },
                        "/api/monitoring/heartbeat/1/response-series", "HEARTBEAT"));
        // Tür sayısı = sertifika dışındaki response-series uçları (yeni tür eklenince buraya da girmeli)
        long idKeyed = java.util.Arrays.stream(MonitoringController.class.getDeclaredMethods())
                .map(m -> m.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class))
                .filter(java.util.Objects::nonNull).flatMap(a -> java.util.Arrays.stream(a.value()))
                .filter(p -> p.endsWith("/response-series") && !p.startsWith("/uptime")).count();
        assertThat(types).hasSize((int) idKeyed);

        for (T t : types) {
            t.setup().run();
            com.sitemonitor.model.AlertEvent ev = new com.sitemonitor.model.AlertEvent();
            ev.setDomain(t.key()); ev.setAlertType("X_DOWN"); ev.setAlertLevel("CRITICAL"); ev.setTeamId(t.team());
            ev.setCreatedAt("2026-08-06T09:00:00"); ev.setResolved(true); ev.setResolvedAt("2026-08-06T09:30:00");
            ev.setContextJson("{\"monitor_id\":1,\"team_id\":1,\"standalone\":true}");
            when(alertEventRepo.findOverlappingNewest(eq(t.key()), any(), anyString(), anyString(), any())).thenReturn(List.of(ev));
            when(changeLogRepo.changeMarks(eq(t.kind()), eq(1L), anyString(), anyString(), anyInt()))
                    .thenReturn(List.<Object[]>of(new Object[]{ "2026-08-06T08:00:00", "UPDATE", "{\"name\":{\"from\":\"a\",\"to\":\"b\"}}" }));
            when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(true);
            mvc.perform(get(t.url() + "?days=7").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.series[0].ts").isString())
                    .andExpect(jsonPath("$.data.alarms.length()").value(1))
                    .andExpect(jsonPath("$.data.alarms[0].from").value("2026-08-06T09:00:00"))
                    .andExpect(jsonPath("$.data.alarms[0].to").value("2026-08-06T09:30:00"))
                    .andExpect(jsonPath("$.data.changes[0].event").value("UPDATE"))
                    .andExpect(jsonPath("$.data.changes[0].fields[0]").value("name"));
            when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(false);
            mvc.perform(get(t.url() + "?days=7").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.alarms").doesNotExist())
                    .andExpect(jsonPath("$.data.changes[0].event").value("UPDATE"));
        }
        // Sertifika serisi: olay katmanı eklenmez (Erişilebilirlik / sertifika bu pakette yok)
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(inv("a.com")));
        when(certCheckRepo.responseSeriesRaw(eq("a.com"), anyString(), anyString(), anyInt())).thenReturn(raw);
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(true);
        mvc.perform(get("/api/monitoring/uptime/a.com/ssl/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alarms").doesNotExist())
                .andExpect(jsonPath("$.data.changes").doesNotExist());
    }

    // ── Sertifika yanıt süresi serisi (dashboard kartı → Grafik sekmesi) ──────────

    @Test
    @DisplayName("IDOR + DoS: /uptime/{domain}/history yabancı takımda 403; hours 90 güne kırpılır")
    void uptimeHistory_scopedAndClamped() throws Exception {
        CertificateInventory foreign = inv("a.com");
        foreign.setTeamId(2L);
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(foreign));
        MockHttpSession scoped = session("USER");
        scoped.setAttribute("viewTeamIds", List.of(1L));

        // Eskiden imzada HttpSession bile yoktu → başka takımın geçmişi serbestçe okunuyordu.
        mvc.perform(get("/api/monitoring/uptime/a.com/history").param("hours", "24").session(scoped))
                .andExpect(status().isForbidden());

        // hours sınırsızdı: 200000 saat → saat başına tüm listeyi tarayan döngüde 10⁹ karşılaştırma.
        // Kırpma sonrası yanıt 90 günü (2160 çubuk) aşmamalı.
        when(certCheckRepo.findByDomainAndDateRange(anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of());
        mvc.perform(get("/api/monitoring/uptime/a.com/history").param("hours", "200000").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bars.length()").value(24 * 90));
    }

    @Test
    @DisplayName("GET /uptime/{domain}/ssl/response-series: ms serisinin YANINDA kalan gün (days) yardımcı serisi döner")
    void sslResponseSeries_carriesDaysAuxSeries() throws Exception {
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(inv("a.com")));
        // [checkedAt, responseMs, up, daysRemaining] — 4. kolon yardımcı seri.
        when(certCheckRepo.responseSeriesRaw(eq("a.com"), anyString(), anyString(), anyInt())).thenReturn(List.of(
                new Object[]{ "2026-08-06T10:05:00", 120L, true, 40 },
                new Object[]{ "2026-08-06T10:25:00", 180L, true, 40 }));

        mvc.perform(get("/api/monitoring/uptime/a.com/ssl/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unit").value("ms"))              // ana seri süre
                .andExpect(jsonPath("$.data.series[0].avg").value(150))      // (120+180)/2
                .andExpect(jsonPath("$.data.series[0].days").value(40))      // yardımcı seri
                .andExpect(jsonPath("$.data.series[0].loss").doesNotExist()); // ping'e özel alan sızmaz
    }

    @Test
    @DisplayName("GET /uptime/{domain}/ssl/response-series: ms kolonu boşken bile kalan gün serisi döner (yeni kolon senaryosu)")
    void sslResponseSeries_worksWithoutMsData() throws Exception {
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(inv("a.com")));
        // Tek elemanlı List.of(Object[]) varargs olarak açılır → tip parametresi açıkça verilir.
        when(certCheckRepo.responseSeriesRaw(eq("a.com"), anyString(), anyString(), anyInt())).thenReturn(
                List.<Object[]>of(new Object[]{ "2026-08-06T10:05:00", null, true, 33 }));

        mvc.perform(get("/api/monitoring/uptime/a.com/ssl/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.series[0].avg").doesNotExist())   // ms yok → istatistik null
                .andExpect(jsonPath("$.data.series[0].days").value(33));
    }

    @Test
    @DisplayName("GET /uptime/{domain}/ssl/response-series: envanterde olmayan domain → 404")
    void sslResponseSeries_unknownDomain_returns404() throws Exception {
        when(inventoryRepo.findByDomain("yok.com")).thenReturn(Optional.empty());

        mvc.perform(get("/api/monitoring/uptime/yok.com/ssl/response-series").session(session("ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("IDOR: /uptime/{domain}/ssl/response-series başka takımın domain'inde 403 (geçmiş ucuyla aynı denetim)")
    void sslResponseSeries_foreignTeam_returns403() throws Exception {
        CertificateInventory foreign = inv("a.com");
        foreign.setTeamId(2L);
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(foreign));
        MockHttpSession scoped = session("USER");
        scoped.setAttribute("viewTeamIds", List.of(1L));   // yalnız takım 1'i görür

        mvc.perform(get("/api/monitoring/uptime/a.com/ssl/response-series").session(scoped))
                .andExpect(status().isForbidden());
        // Aynı oturum geçmiş ucunda da 403 alıyor → iki uç aynı denetimi paylaşıyor.
        mvc.perform(get("/api/monitoring/uptime/a.com/ssl-history").param("days", "1").session(scoped))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET /scripted/{id}/response-series: ham Object[] DEĞİL, ts alanlı kova zarfı döner (2026-08 chart çökme regresyonu)")
    void scriptedResponseSeries_goesThroughBucketBuilder() throws Exception {
        com.sitemonitor.model.ScriptedMonitor sm = new com.sitemonitor.model.ScriptedMonitor(); sm.setId(7L);
        when(scriptedMonitorRepo.findById(7L)).thenReturn(Optional.of(sm));
        List<Object[]> rows = List.of(
                new Object[]{ "2026-08-06T21:05:00", 0L,   false },   // bug senaryosu: Hata + 0 ms
                new Object[]{ "2026-08-06T21:25:00", 340L, true  });
        when(scriptedCheckRepo.responseSeriesRaw(eq(7L), anyString(), anyString(), anyInt())).thenReturn(rows);

        mvc.perform(get("/api/monitoring/scripted/7/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                // Zarf: bucket/unit/capped var; series elemanları DİZİ değil, ts'li OBJE
                .andExpect(jsonPath("$.data.bucket").value("hour"))
                .andExpect(jsonPath("$.data.unit").value("ms"))
                .andExpect(jsonPath("$.data.capped").value(false))
                .andExpect(jsonPath("$.data.series[0].ts").isString())
                .andExpect(jsonPath("$.data.series[0].count").value(2))
                .andExpect(jsonPath("$.data.series[0].down").value(1))
                .andExpect(jsonPath("$.data.series[0].avg").value(170));
    }

    @Test
    @DisplayName("GET /ping/{id}/response-series: RTT ortalaması + paket kaybı + down")
    void pingResponseSeries_withLoss() throws Exception {
        com.sitemonitor.model.PingMonitor pm = new com.sitemonitor.model.PingMonitor(); pm.setId(9L);
        when(pingMonitorRepo.findById(9L)).thenReturn(Optional.of(pm));   // IDOR guard artık findById + denyIfNotViewable
        List<Object[]> rows = List.of(
                new Object[]{ "2026-06-24T10:05:00", 10L, true,  0 },
                new Object[]{ "2026-06-24T10:25:00", 30L, false, 100 });
        when(pingCheckRepo.responseSeriesRaw(eq(9L), anyString(), anyString(), anyInt())).thenReturn(rows);

        mvc.perform(get("/api/monitoring/ping/9/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.series[0].down").value(1))
                .andExpect(jsonPath("$.data.series[0].avg").value(20))
                .andExpect(jsonPath("$.data.series[0].loss").value(50));
    }

    @Test
    @DisplayName("GET /port/{id}/response-series: kovalar avg/min/max/p95/down döner (open=up bayrağı)")
    void portResponseSeries_buckets() throws Exception {
        // Y3: uç artık monitörü yüklüyor (takım kapsamı için) — stub findById'ye geçti.
        com.sitemonitor.model.PortMonitor pm7 = new com.sitemonitor.model.PortMonitor();
        pm7.setId(7L); pm7.setHost("x"); pm7.setPort(443); pm7.setTeamId(1L); pm7.setActive(true);
        when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(pm7));
        // Aynı saat kovasında 3 kayıt (100/200/300 ms), biri down (open=false)
        List<Object[]> rows = List.of(
                new Object[]{ "2026-06-24T10:05:00", 100L, true },
                new Object[]{ "2026-06-24T10:25:00", 300L, true },
                new Object[]{ "2026-06-24T10:45:00", 200L, false });
        when(portCheckRepo.responseSeriesRaw(eq(7L), anyString(), anyString(), anyInt())).thenReturn(rows);

        mvc.perform(get("/api/monitoring/port/7/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bucket").value("hour"))
                .andExpect(jsonPath("$.data.series[0].count").value(3))
                .andExpect(jsonPath("$.data.series[0].down").value(1))
                .andExpect(jsonPath("$.data.series[0].avg").value(200))
                .andExpect(jsonPath("$.data.series[0].min").value(100))
                .andExpect(jsonPath("$.data.series[0].max").value(300))
                .andExpect(jsonPath("$.data.series[0].p95").value(300));
    }

    @Test
    @DisplayName("GET /port/{id}/response-series: monitör yok → 404")
    void portResponseSeries_notFound() throws Exception {
        when(portMonitorRepo.existsById(999L)).thenReturn(false);
        mvc.perform(get("/api/monitoring/port/999/response-series?days=7").session(session("USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /dns/{id}/response-series: kovalar avg/down döner (value boş=down, süre null istatistiğe girmez)")
    void dnsResponseSeries_buckets() throws Exception {
        // Y3: uç artık monitörü yüklüyor (takım kapsamı için) — stub findById'ye geçti.
        com.sitemonitor.model.DnsMonitor dm3 = new com.sitemonitor.model.DnsMonitor();
        dm3.setId(3L); dm3.setDomain("x.example.com"); dm3.setRecordType("A"); dm3.setTeamId(1L); dm3.setActive(true);
        when(dnsMonitorRepo.findById(3L)).thenReturn(Optional.of(dm3));
        List<Object[]> rows = List.of(
                new Object[]{ "2026-06-24T10:05:00", 20L, true },
                new Object[]{ "2026-06-24T10:25:00", 60L, true },
                new Object[]{ "2026-06-24T10:45:00", null, false });   // çözümleme başarısız → down, süre null
        when(dnsRecordRepo.responseSeriesRaw(eq(3L), anyString(), anyString(), anyInt())).thenReturn(rows);

        mvc.perform(get("/api/monitoring/dns/3/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bucket").value("hour"))
                .andExpect(jsonPath("$.data.series[0].count").value(3))
                .andExpect(jsonPath("$.data.series[0].down").value(1))
                .andExpect(jsonPath("$.data.series[0].avg").value(40));
    }

    @Test
    @DisplayName("POST /keyword: özel başlıklar ŞİFRELİ yazılır ve DÜZ DÖNMEZ; recovery alanları + interval clamp (5→10)")
    void createKeyword_returnsHeadersAndRecoveryFields_withClamp() throws Exception {
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); k.setId(11L); return k; });

        mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN"))
                .contentType("application/json")
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\",\"keyword\":\"foo\",\"operator\":\"GTE\",\"matchCount\":1,\"teamId\":3," +
                        "\"customHeaders\":\"Cache-Control: no-cache\",\"recoveryChecks\":4,\"recoveryIntervalSeconds\":5}"))
                .andExpect(status().isOk())
                // O7 (2026-09-23): düz değer ARTIK DÖNMÜYOR — alana Authorization/X-Api-Key
                // yazılıyor ve uç yalnız monitoring.read istiyordu. Yazma şifreli servise gider.
                .andExpect(jsonPath("$.data.custom_headers").doesNotExist())
                .andExpect(jsonPath("$.data.recovery_checks").value(4))
                .andExpect(jsonPath("$.data.recovery_interval_seconds").value(10)); // clampInterval(5) → 10

        verify(keywordHeaderSecrets).store(any(com.sitemonitor.model.KeywordMonitor.class), eq("Cache-Control: no-cache"));
    }

    @Test
    @DisplayName("PUT /keyword/{id}: recoveryIntervalSeconds üst sınıra clamp (999→600), yanıtta görünür")
    void updateKeyword_clampsRecoveryIntervalHigh() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(7L); m.setUrl("https://x.example.com"); m.setKeyword("foo"); m.setActive(true);
        when(keywordMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> a.getArgument(0));
        when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.empty());

        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                .contentType("application/json")
                .content("{\"recoveryIntervalSeconds\":999}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recovery_interval_seconds").value(600)); // clampInterval(999) → 600
    }

    // ── Bildirim grubu YAŞAM DÖNGÜSÜ: silinmiş grup vs başka takımın grubu ──

    private com.sitemonitor.model.KeywordMonitor keywordWithGroup() {
        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(7L); m.setUrl("https://x.example.com"); m.setKeyword("foo"); m.setActive(true);
        m.setTeamId(5L); m.setNotificationGroupId(2L);
        when(keywordMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> a.getArgument(0));
        when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.empty());
        return m;
    }

    private com.sitemonitor.model.NotificationGroup grp(long id, long teamId, boolean active) {
        com.sitemonitor.model.NotificationGroup g = new com.sitemonitor.model.NotificationGroup();
        g.setId(id); g.setTeamId(teamId); g.setActive(active); g.setName("G" + id);
        return g;
    }

    /**
     * Grup SİLİNDİĞİNDE onu kullanan monitörler kalır ve formda "(silinmiş)" rozetiyle görünür.
     * Form her kaydetmede anahtarı GÖNDERDİĞİ için, silinmiş grubu reddetmek o monitörlerin
     * BÜTÜN düzenlemelerini kilitlerdi — interval değiştirmek bile imkânsızlaşırdı. Üstelik
     * "bu takıma ait değil" mesajı gerçek dışıydı: grup o takımın, yalnızca silinmiş.
     */
    @Test
    @DisplayName("PUT: SİLİNMİŞ grup düzenlemeyi ENGELLEMEZ — takım varsayılanına düşer")
    void updateKeyword_deletedGroup_fallsBackInsteadOfBlocking() throws Exception {
        keywordWithGroup();
        when(notificationGroupRepo.findById(2L)).thenReturn(Optional.of(grp(2L, 5L, false)));

        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"teamId\":5,\"notificationGroupId\":2,\"recoveryChecks\":3}"))
                .andExpect(status().isOk())
                // Zincirin kalanı işler: null = takım varsayılanı → Team.email
                .andExpect(jsonPath("$.data.notification_group_id").doesNotExist());
    }

    @Test
    @DisplayName("2026-09-28: PUT ile OLMAYAN takıma taşıma ve OLUŞTURMA 400 (izleme sahipsiz kalmaz); aynı takım denetlenmez, var olan takıma taşınır")
    void updateKeyword_nonexistentTeam_rejected() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = keywordWithGroup();
        when(teamRepo.existsById(77L)).thenReturn(false);
        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType("application/json").content("{\"teamId\":77}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
        assertThat(m.getTeamId()).isEqualTo(5L);
        verify(keywordMonitorRepo, never()).save(any(com.sitemonitor.model.KeywordMonitor.class));

        com.sitemonitor.model.Team t8 = new com.sitemonitor.model.Team(); t8.setId(8L);
        when(teamRepo.findById(8L)).thenReturn(Optional.of(t8));
        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType("application/json").content("{\"teamId\":8}"))
                .andExpect(status().isOk());
        assertThat(m.getTeamId()).isEqualTo(8L);

        // O3: OLUŞTURMA da olmayan takıma yazamaz (global yönetici dalı)
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://yok.example.com\",\"teamId\":77}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("takım bulunamadı")));
        verify(httpMonitorRepo, never()).save(any(com.sitemonitor.model.HttpMonitor.class));
    }

    @Test
    @DisplayName("PUT: BAŞKA takımın grubu HÂLÂ reddedilir (400) — bu bir yönlendirme sızıntısı olurdu")
    void updateKeyword_foreignGroup_stillRejected() throws Exception {
        keywordWithGroup();
        when(notificationGroupRepo.findById(9L)).thenReturn(Optional.of(grp(9L, 42L, true)));

        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"teamId\":5,\"notificationGroupId\":9,\"recoveryChecks\":3}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("PUT: AKTİF ve kendi takımının grubu normal şekilde kaydedilir")
    void updateKeyword_activeOwnGroup_persists() throws Exception {
        keywordWithGroup();
        when(notificationGroupRepo.findById(2L)).thenReturn(Optional.of(grp(2L, 5L, true)));

        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"teamId\":5,\"notificationGroupId\":2,\"recoveryChecks\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.notification_group_id").value(2));
    }

    // ── Keyword mükerrer koruması: aynılık anahtarı url + keyword + takım (ping desenin ikizi) ──

    @Test
    @DisplayName("POST /keyword: aynı URL+kelime+takım zaten varken → 400 (mükerrer engellenir, kayıt oluşmaz)")
    void createKeyword_duplicate_returns400() throws Exception {
        when(keywordMonitorRepo.existsDuplicate(anyString(), anyString(), any(), isNull())).thenReturn(true);

        mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\",\"keyword\":\"OK\",\"teamId\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", org.hamcrest.Matchers.containsString("zaten izleniyor")));

        verify(keywordMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("POST /keyword: aynı URL FARKLI kelime meşrudur → 200 + kayıt oluşur")
    void createKeyword_differentKeywordSameUrl_ok() throws Exception {
        when(keywordMonitorRepo.existsDuplicate(anyString(), anyString(), any(), isNull())).thenReturn(false);
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); k.setId(12L); return k; });

        mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\",\"keyword\":\"BASKA\",\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://x.example.com"))
                .andExpect(jsonPath("$.data.keyword").value("BASKA"));

        verify(keywordMonitorRepo).save(any(com.sitemonitor.model.KeywordMonitor.class));
    }

    @Test
    @DisplayName("PUT /keyword/{id}: edit ile mükerrere dönüşme → 400 (excludeId=kendisi), kayıt güncellenmez")
    void updateKeyword_wouldBecomeDuplicate_returns400() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(8L); m.setUrl("https://a.example.com"); m.setKeyword("foo"); m.setActive(true);
        when(keywordMonitorRepo.findById(8L)).thenReturn(Optional.of(m));
        when(keywordMonitorRepo.existsDuplicate(anyString(), anyString(), any(), eq(8L))).thenReturn(true);

        mvc.perform(put("/api/monitoring/keyword/8").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"url\":\"https://b.example.com\",\"keyword\":\"foo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", org.hamcrest.Matchers.containsString("zaten izleniyor")));

        verify(keywordMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("GET /ping: açık PING_DOWN alarmı olan host → active_alarm=true + alarm_level + acknowledged")
    void listPing_withOpenAlarm_marksActiveAlarm() throws Exception {
        com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
        m.setId(3L); m.setName("m"); m.setHost("alarm.example.com"); m.setActive(true);
        when(pingMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(pingCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        com.sitemonitor.model.AlertEvent ev = new com.sitemonitor.model.AlertEvent();
        ev.setDomain("alarm.example.com");
        ev.setAlertType(com.sitemonitor.service.EscalationService.TYPE_PING_DOWN);
        ev.setAlertLevel("CRITICAL"); ev.setAcknowledged(false); ev.setResolved(false);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(ev));

        mvc.perform(get("/api/monitoring/ping").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].host").value("alarm.example.com"))
                .andExpect(jsonPath("$.data[0].active_alarm").value(true))
                .andExpect(jsonPath("$.data[0].alarm_level").value("CRITICAL"))
                .andExpect(jsonPath("$.data[0].alarm_acknowledged").value(false));
    }

    @Test
    @DisplayName("GET /ping: açık alarm yoksa active_alarm=false")
    void listPing_noOpenAlarm_activeAlarmFalse() throws Exception {
        com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
        m.setId(4L); m.setHost("ok.example.com"); m.setActive(true);
        when(pingMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(pingCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/ping").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].active_alarm").value(false));
    }

    @Test
    @DisplayName("GET /keyword: açık KEYWORD alarmı (domain=url) → active_alarm=true; farklı tip alarm sayılmaz")
    void listKeyword_withOpenAlarm_marksActiveAlarm() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(5L); m.setUrl("https://k.example.com"); m.setKeyword("foo"); m.setActive(true);
        when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of());
        com.sitemonitor.model.AlertEvent ev = new com.sitemonitor.model.AlertEvent();
        ev.setDomain("https://k.example.com");
        ev.setAlertType(com.sitemonitor.service.EscalationService.TYPE_KEYWORD);
        ev.setAlertLevel("HIGH"); ev.setAcknowledged(true); ev.setResolved(false);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(ev));

        mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].active_alarm").value(true))
                .andExpect(jsonPath("$.data[0].alarm_level").value("HIGH"))
                .andExpect(jsonPath("$.data[0].alarm_acknowledged").value(true));
    }

    // ── /groups endpoint'leri: liste + rename hata eşlemesi (GlobalExceptionHandler) ──

    @Test
    @DisplayName("GET /groups: kapsam-filtreli liste (team_name + type + count) döner")
    void listGroups_returnsScopedList() throws Exception {
        when(monitoringGroupService.listForScope(any(), any(), any())).thenReturn(List.of(
                new com.sitemonitor.service.MonitoringGroupService.GroupInfo(1L, 3L, "SY-A", "dns", "deneme", 4)));
        mvc.perform(get("/api/monitoring/groups").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("deneme"))
                .andExpect(jsonPath("$.data[0].type").value("dns"))
                .andExpect(jsonPath("$.data[0].team_name").value("SY-A"))
                .andExpect(jsonPath("$.data[0].count").value(4));
    }

    @Test
    @DisplayName("GET /tags?teamId (2026-09-22): takımın etiket kataloğu; başka takım için USER 403, global admin serbest")
    void listTags_scopedCatalog() throws Exception {
        when(monitoringTags.listForTeam(3L)).thenReturn(List.of(new com.sitemonitor.service.MonitoringTagService.TagUse("pci", 4), new com.sitemonitor.service.MonitoringTagService.TagUse("prod", 2)));
        MockHttpSession user = sessionWithTeam("USER", 3L); user.setAttribute("viewTeamIds", List.of(3L));
        mvc.perform(get("/api/monitoring/tags").param("teamId", "3").session(user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("pci"))
                .andExpect(jsonPath("$.data[0].count").value(4))
                .andExpect(jsonPath("$.data[1].name").value("prod"));
        mvc.perform(get("/api/monitoring/tags").param("teamId", "9").session(user))
                .andExpect(status().isForbidden());
        verify(monitoringTags, never()).listForTeam(9L);
        when(monitoringTags.listForTeam(9L)).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/tags").param("teamId", "9").session(session("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("PUT /groups/{id}: başarılı rename → affected döner")
    void renameGroup_success_returnsAffected() throws Exception {
        when(monitoringGroupService.rename(eq(5L), eq("yeni"), any())).thenReturn(7);
        mvc.perform(put("/api/monitoring/groups/5").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"new_name\":\"yeni\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.affected").value(7));
        // F3 (2026-09-28): "cert" türü envanteri yeniden yazar → sertifika kartları eski grup adıyla kalmasın.
        verify(certificateService).evictAllCaches();
    }

    @Test
    @DisplayName("PUT /groups/{id}: aynı takım+türde ad çakışması (IllegalStateException) → 409")
    void renameGroup_conflict_returns409() throws Exception {
        when(monitoringGroupService.rename(anyLong(), anyString(), any()))
                .thenThrow(new IllegalStateException("zaten var"));
        mvc.perform(put("/api/monitoring/groups/5").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"new_name\":\"taken\"}"))
                .andExpect(status().isConflict());
        verify(certificateService, never()).evictAllCaches();   // başarısız rename hiçbir şeyi değiştirmedi
    }

    @Test
    @DisplayName("PUT /groups/{id}: başka takımın grubu (SecurityException) → 403")
    void renameGroup_otherTeam_returns403() throws Exception {
        when(monitoringGroupService.rename(anyLong(), anyString(), any()))
                .thenThrow(new SecurityException("yetki yok"));
        mvc.perform(put("/api/monitoring/groups/5").session(session("USER"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"new_name\":\"x\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("PUT /groups/{id}: boş yeni ad (IllegalArgumentException) → 400")
    void renameGroup_blank_returns400() throws Exception {
        when(monitoringGroupService.rename(anyLong(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("boş olamaz"));
        mvc.perform(put("/api/monitoring/groups/5").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"new_name\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    // ── BUG1 regresyon kilidi: teamsiz create → 400 (global admin bypass'ı kaldırıldı) ──
    @Test
    @DisplayName("POST create: teamId'siz → 400 global admin dahil (http/ping/keyword/domain) + kayıt oluşmaz")
    void teamlessCreate_rejected400_forFixedTypes() throws Exception {
        when(publicSuffixService.registrableDomain(anyString())).thenReturn("example.org");
        var admin = session("ADMIN");   // global admin: viewTeamIds set edilmemiş → isGlobalAdmin=true (eski bypass senaryosu)
        mvc.perform(post("/api/monitoring/http").session(admin)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/monitoring/ping").session(admin)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"1.2.3.4\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/monitoring/keyword").session(admin)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\",\"keyword\":\"example\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/monitoring/domain").session(admin)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"example.org\"}"))
                .andExpect(status().isBadRequest());
        // Takımsız hiçbir kayıt oluşmamalı.
        verify(httpMonitorRepo, never()).save(any());
        verify(pingMonitorRepo, never()).save(any());
        verify(keywordMonitorRepo, never()).save(any());
        verify(domainMonitorRepo, never()).save(any());
    }

    // ── İsim normalizasyonu: URL yapıştırılmış isimler host'a iner, serbest metin korunur ──
    @Test
    @DisplayName("normalizeMonitorName: URL → host; serbest metin dokunulmaz; trim uygulanır")
    void normalizeMonitorName_urlToHost_freeTextKept() {
        org.assertj.core.api.Assertions.assertThat(
                MonitoringController.normalizeMonitorName("https://www.kurum-a.example.com/"))
                .isEqualTo("www.kurum-a.example.com");
        org.assertj.core.api.Assertions.assertThat(
                MonitoringController.normalizeMonitorName("http://x.example.com/path?q=1"))
                .isEqualTo("x.example.com");
        org.assertj.core.api.Assertions.assertThat(
                MonitoringController.normalizeMonitorName("  Wings Kart Sitesi  "))
                .isEqualTo("Wings Kart Sitesi");
        org.assertj.core.api.Assertions.assertThat(
                MonitoringController.normalizeMonitorName(null)).isNull();
    }

    // ── Kopyala (duplicate) sadakati: pasif bir izlemenin kopyası da PASİF doğmalı ──
    // Eskiden create uçları active'i yok sayıp her zaman true yazıyordu; duraklatılmış
    // monitörün kopyası anında kontrole/alarma giriyordu (sessiz sapma).

    @Test
    @DisplayName("POST /http: gövdedeki active:false saygı görür (Kopyala: pasif kaynağın kopyası pasif doğar)")
    void createHttp_activeFalse_respected() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(31L); return h; });
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://kopya.example.com\",\"teamId\":3,\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));

        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo).save(cap.capture());
        org.assertj.core.api.Assertions.assertThat(cap.getValue().getActive()).isFalse();
    }

    @Test
    @DisplayName("POST /http: useProxy ON/OFF/AUTO saklanır, bilinmeyen değer AUTO'ya düşer; liste use_proxy + proxy_effective taşır (vekil bileşeni yoksa direct)")
    void createHttp_useProxyPersistedAndEnriched() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(32L); return h; });
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://vekil.example.com\",\"teamId\":3,\"useProxy\":\"on\"}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo).save(cap.capture());
        org.assertj.core.api.Assertions.assertThat(cap.getValue().getUseProxy()).isEqualTo("ON");

        // bilinmeyen değer → AUTO (sentetik izlemeyle aynı kural)
        org.assertj.core.api.Assertions.assertThat(com.sitemonitor.service.ProxyPolicyService.normalizeMode("maybe")).isEqualTo("AUTO");

        // liste: vekil alanları (test bağlamında ProxyPolicyService bean'i yok → doğrudan, kaynak none)
        com.sitemonitor.model.HttpMonitor hm = cap.getValue(); hm.setTeamId(3L);
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(hm));
        mvc.perform(get("/api/monitoring/http").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].use_proxy").value("ON"))
                .andExpect(jsonPath("$.data[0].proxy_effective").value("direct"))
                .andExpect(jsonPath("$.data[0].proxy_source").value("none"));
    }

    @Test
    @DisplayName("POST /http: active gönderilmezse varsayılan AKTİF kalır (regresyon koruması)")
    void createHttp_activeOmitted_defaultsTrue() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(32L); return h; });
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://yeni.example.com\",\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));
    }

    @Test
    @DisplayName("POST /ping: gövdedeki active:false saygı görür")
    void createPing_activeFalse_respected() throws Exception {
        when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pingMonitorRepo.save(any(com.sitemonitor.model.PingMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PingMonitor p = a.getArgument(0); p.setId(33L); return p; });
        mvc.perform(post("/api/monitoring/ping").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"10.0.0.9\",\"teamId\":3,\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
    }

    @Test
    @DisplayName("POST /scripted: gövdedeki active:false saygı görür")
    void createScripted_activeFalse_respected() throws Exception {
        when(scriptedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(scriptedMonitorRepo.save(any(com.sitemonitor.model.ScriptedMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.ScriptedMonitor s = a.getArgument(0); s.setId(34L); return s; });
        mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"name\":\"OIDC Login (Kopya)\",\"teamId\":3,\"groupName\":\"Senaryolar\",\"tags\":\"t1\","
                        + "\"script\":\"export default function(){}\",\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
    }

    @Test
    @DisplayName("POST /port: gövdedeki active:false saygı görür")
    void createPort_activeFalse_respected() throws Exception {
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(35L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"svc.local\",\"port\":9090,\"teamId\":3,\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
    }

    @Test
    @DisplayName("POST /dns: aynı (domain, kayıt tipi) standalone varken → 400; sessiz no-op YOK, kayıt oluşmaz")
    void createDns_duplicateDomainRecordType_returns400() throws Exception {
        com.sitemonitor.model.DnsMonitor existing = new com.sitemonitor.model.DnsMonitor();
        existing.setId(8L); existing.setDomain("www.example.com"); existing.setRecordType("A"); existing.setStandalone(true);
        when(dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull("www.example.com", "A"))
                .thenReturn(Optional.of(existing));

        mvc.perform(post("/api/monitoring/dns").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"www.example.com\",\"recordType\":\"A\",\"teamId\":3,\"name\":\"example (Kopya)\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("zaten bir izleme var")));

        verify(dnsMonitorRepo, never()).save(any());
    }

    // ── Takımlar ARASI mükerrer kapıları (2026-09-28): Port ve DNS kurulum genelinde tekil → ileti SAHİBİ takımı söyler ──

    private void teamB() {
        com.sitemonitor.model.Team b = new com.sitemonitor.model.Team(); b.setId(9L); b.setName("Takım B");
        when(teamRepo.findById(9L)).thenReturn(Optional.of(b));
    }

    @Test
    @DisplayName("POST /port mükerrer (takımlar arası): ileti engelleyen izlemenin SAHİBİ takımını adıyla söyler; envanter-türevi satırda takım envanterden")
    void createPort_duplicate_namesOwnerTeam() throws Exception {
        teamB();
        com.sitemonitor.model.PortMonitor other = new com.sitemonitor.model.PortMonitor();
        other.setId(5L); other.setHost("x.example.com"); other.setPort(8443); other.setActive(true); other.setStandalone(true); other.setTeamId(9L);
        when(portMonitorRepo.existsByHostAndPortAndActiveTrue("x.example.com", 8443)).thenReturn(true);
        when(portMonitorRepo.findByHostAndPortAndActiveTrue("x.example.com", 8443)).thenReturn(List.of(other));
        String body = "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"x.example.com\",\"port\":8443,\"teamId\":3}";
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN")).header("X-Lang", "tr")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("zaten 'Takım B' ekibi tarafından izleniyor")));
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN")).header("X-Lang", "en")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("already monitored by the 'Takım B' team")));

        // Envanter-türevi (:443 otomatik) satır: takım kendi alanında değil (null) → envanter kaydının takımı
        other.setStandalone(false); other.setTeamId(null);
        CertificateInventory owner = inv("x.example.com"); owner.setTeamId(9L);
        when(inventoryRepo.findByDomain("x.example.com")).thenReturn(Optional.of(owner));
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN")).header("X-Lang", "tr")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("'Takım B' ekibi tarafından")));
        verify(portMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("PUT /port mükerrer: iletideki sahip DÜZENLENEN izlemenin kendisi olamaz (excludeId)")
    void updatePort_duplicate_namesOtherOwnerNotSelf() throws Exception {
        teamB();
        com.sitemonitor.model.PortMonitor self = new com.sitemonitor.model.PortMonitor();
        self.setId(1L); self.setHost("a.example.com"); self.setPort(443); self.setActive(true); self.setStandalone(true); self.setTeamId(3L);
        com.sitemonitor.model.PortMonitor other = new com.sitemonitor.model.PortMonitor();
        other.setId(5L); other.setHost("b.example.com"); other.setPort(443); other.setActive(true); other.setStandalone(true); other.setTeamId(9L);
        com.sitemonitor.model.Team a = new com.sitemonitor.model.Team(); a.setId(3L); a.setName("Takım A");
        when(teamRepo.findById(3L)).thenReturn(Optional.of(a));   // kendisinin takımı da çözülür → hariç tutulmazsa ileti onu söylerdi
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(self));
        when(portMonitorRepo.existsByHostAndPortAndActiveTrueAndIdNot("b.example.com", 443, 1L)).thenReturn(true);
        // DB otomatik flush'ta düzenlenen satır da yeni host:port ile dönebilir — iletide O sahip olmamalı
        when(portMonitorRepo.findByHostAndPortAndActiveTrue("b.example.com", 443)).thenReturn(List.of(self, other));
        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN")).header("X-Lang", "tr")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"b.example.com\",\"port\":443}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("'Takım B' ekibi tarafından izleniyor")));
    }

    @Test
    @DisplayName("POST /dns mükerrer (takımlar arası): aktif → 'Takım B ekibi tarafından izleniyor'; duraklatılmış → 'Takım B ekibinin duraklatılmış izlemesi'")
    void createDns_duplicate_namesOwnerTeam() throws Exception {
        teamB();
        com.sitemonitor.model.DnsMonitor other = new com.sitemonitor.model.DnsMonitor();
        other.setId(8L); other.setDomain("www.example.com"); other.setRecordType("A"); other.setStandalone(true);
        other.setTeamId(9L); other.setActive(true);
        when(dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull("www.example.com", "A"))
                .thenReturn(Optional.of(other));
        String body = "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"www.example.com\",\"recordType\":\"A\",\"teamId\":3}";
        mvc.perform(post("/api/monitoring/dns").session(session("ADMIN")).header("X-Lang", "tr")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("zaten 'Takım B' ekibi tarafından izleniyor")));
        other.setActive(false);
        mvc.perform(post("/api/monitoring/dns").session(session("ADMIN")).header("X-Lang", "tr")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("'Takım B' ekibinin duraklatılmış bir izlemesi var")));
        verify(dnsMonitorRepo, never()).save(any());
    }

    // ── Şemasız URL sahte alarmı (2026-08-04) — giriş normalizasyonu ──
    // "www.kurum-b.example.com" kaydedilebiliyordu; kontrol motoru host çıkaramadığı için sonuç DOWN oluyor
    // ve takıma KRİTİK "sayfa yüklenemiyor" e-postası gidiyordu. Artık girişte https:// ekleniyor.

    @Test
    @DisplayName("POST /page: şemasız URL https:// ile normalize edilerek kaydedilir")
    void createPage_schemalessUrl_normalizedToHttps() throws Exception {
        when(pageMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pageMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PageMonitor m = i.getArgument(0); m.setId(41L); return m; });

        mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"  www.kurum-b.example.com  \",\"teamId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://www.kurum-b.example.com"));

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageMonitor.class);
        verify(pageMonitorRepo).save(cap.capture());
        org.assertj.core.api.Assertions.assertThat(cap.getValue().getUrl()).isEqualTo("https://www.kurum-b.example.com");
    }

    @Test
    @DisplayName("POST /page: mükerrer kontrolü NORMALİZE edilmiş URL ile yapılır → 400, kayıt yok")
    void createPage_duplicateAfterNormalize_returns400() throws Exception {
        when(pageMonitorRepo.existsDuplicate(eq("https://www.kurum-b.example.com"), any(), any())).thenReturn(true);
        mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"www.kurum-b.example.com\",\"teamId\":1}"))
                .andExpect(status().isBadRequest());
        verify(pageMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("POST /page: host'suz URL (https://) → 400 'geçerli bir host yok', kayıt yok")
    void createPage_hostlessUrl_returns400() throws Exception {
        mvc.perform(post("/api/monitoring/page").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://\",\"teamId\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("host yok")));
        verify(pageMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("POST /http: şemasız URL normalize edilir; http:// tercihi KORUNUR")
    void createHttp_schemalessNormalized_httpSchemeKept() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(42L); return h; });

        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"www.kurum-b.example.com\",\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://www.kurum-b.example.com"));

        // İç servis 443'te olmayabilir → kullanıcının açık http:// tercihi asla https'e taşınmaz.
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"http://internal.host:8080/health\",\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("http://internal.host:8080/health"));
    }

    @Test
    @DisplayName("POST /keyword: şemasız URL normalize edilir; {timestamp} yer tutucusu bozulmaz")
    void createKeyword_schemalessNormalized_timestampSurvives() throws Exception {
        when(keywordMonitorRepo.existsDuplicate(anyString(), anyString(), any(), any())).thenReturn(false);
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); k.setId(43L); return k; });

        mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"  x.example.com/a?t={timestamp}  \",\"keyword\":\"example\",\"teamId\":3}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.KeywordMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.KeywordMonitor.class);
        verify(keywordMonitorRepo).save(cap.capture());
        // Eskiden ham (trim'siz) kaydediliyordu; URI tabanlı doğrulama da {timestamp}'te patlardı.
        org.assertj.core.api.Assertions.assertThat(cap.getValue().getUrl())
                .isEqualTo("https://x.example.com/a?t={timestamp}");
    }

    @Test
    @DisplayName("POST /page/test: checker'a NORMALİZE edilmiş URL gider (ad-hoc test de sahte hata vermez)")
    void testPage_normalizesBeforeChecker() throws Exception {
        when(pageChecker.test(anyString(), org.mockito.ArgumentMatchers.anyInt(), anyBoolean())).thenReturn(
                new com.sitemonitor.service.PageCheckerService.PageCheckResult(
                        "OK", true, 200, 12L, 3, 0, 0, 0, 1, null, null, null, List.of()));
        mvc.perform(post("/api/monitoring/page/test").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"www.kurum-b.example.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.via").value("direct"));   // vekil bileşeni test bağlamında yok → doğrudan
        verify(pageChecker).test(eq("https://www.kurum-b.example.com"), org.mockito.ArgumentMatchers.anyInt(), eq(false));
    }

    // ═══════════ Kontrol Geçmişi v2 — kontrat + izolasyon + clamp + CSV ═══════════
    // Zarf: items/page/size/total/counts/range/buckets/alerts. Gerçek CheckHistoryService (@Import) koşar;
    // yeni bir izleme türü history eklerken bu kontrat setine kayıt EKLENMELİDİR.

    private static <T> org.springframework.data.domain.Page<T> histPage(List<T> items, long total) {
        return new org.springframework.data.domain.PageImpl<>(items,
                org.springframework.data.domain.PageRequest.of(0, 50), total);
    }

    /** 10 endpoint'in tamamı için page/count/histogram stub'ları — hepsi boş ama geçerli veri döner. */
    private void stubAllHistoryRepos() {
        when(portCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(portCheckRepo.findByMonitorIdAndOpenFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(pingCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(pingCheckRepo.findByMonitorIdAndUpFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(keywordResultRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(keywordResultRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(httpCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(httpCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(pageCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(pageCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(scriptedCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(scriptedCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(domainCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(domainCheckRepo.findByMonitorIdAndStatusNotAndCheckedAtBetween(anyLong(), anyString(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(dnsRecordRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(dnsRecordRepo.findChangedByMonitorIdBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(uptimeCheckRepo.findByDomainAndPortAndCheckedAtBetween(anyString(), anyInt(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(uptimeCheckRepo.findByDomainAndPortAndStatusNotAndCheckedAtBetween(anyString(), anyInt(), anyString(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(certCheckRepo.findByDomainAndCheckedAtBetween(anyString(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        when(certCheckRepo.findByDomainAndStatusAndCheckedAtBetween(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 0));
        // count/histogram stub'ları — long dönüşleri Mockito default 0; histogramlar boş liste
        when(portCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(pingCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(keywordResultRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(httpCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(pageCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(scriptedCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(domainCheckRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(dnsRecordRepo.historyHistogram(anyLong(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(uptimeCheckRepo.historyHistogram(anyString(), anyInt(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(certCheckRepo.historyHistogram(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(alertEventRepo.findOverlappingForHistory(anyString(), any(), anyString(), anyString())).thenReturn(List.of());
    }

    /** Monitör stub'ları — hepsi teamId=null (global ADMIN görür); anahtar alanlar dolu (alarm sorgusu koşsun). */
    private void stubAllHistoryMonitors() {
        var port = new com.sitemonitor.model.PortMonitor(); port.setHost("h1"); when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(port));
        var ping = new com.sitemonitor.model.PingMonitor(); ping.setHost("h2"); when(pingMonitorRepo.findById(1L)).thenReturn(Optional.of(ping));
        var kw = new com.sitemonitor.model.KeywordMonitor(); kw.setUrl("https://k"); when(keywordMonitorRepo.findById(1L)).thenReturn(Optional.of(kw));
        var http = new com.sitemonitor.model.HttpMonitor(); http.setUrl("https://h"); when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(http));
        var pg = new com.sitemonitor.model.PageMonitor(); pg.setUrl("https://p"); when(pageMonitorRepo.findById(1L)).thenReturn(Optional.of(pg));
        var sc = new com.sitemonitor.model.ScriptedMonitor(); sc.setName("s1"); when(scriptedMonitorRepo.findById(1L)).thenReturn(Optional.of(sc));
        var dom = new com.sitemonitor.model.DomainMonitor(); dom.setDomain("d.com"); when(domainMonitorRepo.findById(1L)).thenReturn(Optional.of(dom));
        var dns = new com.sitemonitor.model.DnsMonitor(); dns.setDomain("d.com"); when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(dns));
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(inv("a.com")));
    }

    private static final String[] HISTORY_URLS = {
            "/api/monitoring/port/1/history", "/api/monitoring/ping/1/history",
            "/api/monitoring/keyword/1/history", "/api/monitoring/http/1/history",
            "/api/monitoring/page/1/history", "/api/monitoring/scripted/1/history",
            "/api/monitoring/domain/1/history", "/api/monitoring/dns/1/history",
            "/api/monitoring/uptime/a.com/http-history", "/api/monitoring/uptime/a.com/ssl-history"
    };

    @Test
    @DisplayName("Kontrol Geçmişi v2 kontratı: 10 endpoint de tek tip zarf döner (days sugar dahil) — 500 literal'i öldü")
    void history_contract_allEndpoints() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        for (String url : HISTORY_URLS) {
            mvc.perform(get(url).param("days", "7").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items").isArray())
                    .andExpect(jsonPath("$.data.page").value(0))
                    .andExpect(jsonPath("$.data.size").value(50))
                    .andExpect(jsonPath("$.data.total").isNumber())
                    .andExpect(jsonPath("$.data.counts.total").isNumber())
                    .andExpect(jsonPath("$.data.counts.fail").isNumber())
                    .andExpect(jsonPath("$.data.range.from").isString())
                    .andExpect(jsonPath("$.data.range.to").isString())
                    .andExpect(jsonPath("$.data.buckets").isArray())
                    .andExpect(jsonPath("$.data.alerts").isArray());
        }
    }

    @Test
    @DisplayName("status=fail: hata-filtreli sorgu koşar (tam liste sorgusu değil) ve total filtreli sayıdır")
    void history_statusFail_usesFailQueryAndFilteredTotal() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        var failRow = new com.sitemonitor.model.PingCheck();
        failRow.setMonitorId(1L); failRow.setUp(false); failRow.setCheckedAt("2026-08-07T10:00:00");
        // PageImpl, offset+pageSize > total durumunda total'ı content.size()'a kırpar — tutarlı stub: 1 satır/1 toplam.
        when(pingCheckRepo.findByMonitorIdAndUpFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any()))
                .thenReturn(histPage(List.of(failRow), 1));
        when(pingCheckRepo.countByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString())).thenReturn(120L);
        when(pingCheckRepo.countByMonitorIdAndUpFalseAndCheckedAtBetween(anyLong(), anyString(), anyString())).thenReturn(1L);

        mvc.perform(get("/api/monitoring/ping/1/history").param("days", "7").param("status", "fail")
                        .session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))          // FİLTRELİ toplam — sayfalama bununla
                .andExpect(jsonPath("$.data.counts.total").value(120)) // chip'ler yine TÜM aralığı gösterir
                .andExpect(jsonPath("$.data.counts.fail").value(1))
                .andExpect(jsonPath("$.data.items.length()").value(1));
        verify(pingCheckRepo, never()).findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("Takım izolasyonu: kapsam dışı takım → 403 (uptime http/ssl DAHİL — eskiden session bile yoktu)")
    void history_teamIsolation_deniesOutOfScope() throws Exception {
        var port = new com.sitemonitor.model.PortMonitor(); port.setHost("h1"); port.setTeamId(2L);
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(port));
        CertificateInventory i = inv("a.com"); i.setTeamId(2L);
        when(inventoryRepo.findByDomain("a.com")).thenReturn(Optional.of(i));

        MockHttpSession scoped = session("USER");
        scoped.setAttribute("viewTeamIds", List.of(1L));   // yalnız takım 1'i görür

        mvc.perform(get("/api/monitoring/port/1/history").param("days", "1").session(scoped))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/uptime/a.com/http-history").param("days", "1").session(scoped))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/uptime/a.com/ssl-history").param("days", "1").session(scoped))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Retention clamp: DNS'te 90 günden eski from istenirse range.from kırpılmış döner (sessiz kırpma yok)")
    void history_retentionClamp_dns() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        // Beklenen pencere AÇIKÇA stub'lanır: test eskiden stub'sız mock'un 0 döndürmesine yaslanıyordu,
        // yani "clamp çalışıyor" iddiasını sıfır pencereyle kanıtlıyordu (her from bugüne kırpılırdı).
        when(retentionService.historyRetentionDays(anyString(), anyInt())).thenReturn(90);
        String minFrom = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC)
                .format(java.time.Instant.now().minus(90, java.time.temporal.ChronoUnit.DAYS));

        var res = mvc.perform(get("/api/monitoring/dns/1/history")
                        // to = bugün (UTC): sabit bir tarih takvim ilerleyince 90 günlük pencerenin gerisinde kalıyordu (2026-11-06)
                        .param("from", "2020-01-01").param("to", java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString())
                        .session(session("ADMIN")))
                .andExpect(status().isOk())
                .andReturn();
        String from = com.jayway.jsonpath.JsonPath.read(res.getResponse().getContentAsString(), "$.data.range.from");
        org.assertj.core.api.Assertions.assertThat(from).isGreaterThanOrEqualTo(minFrom.substring(0, 10));
    }

    @Test
    @DisplayName("Domain hata sayacı DB count'tan gelir — 500'lük kesik listeden sayma bug'ı regresyon kilidi")
    void history_domainFailCount_fromDbCount() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        // PF2 #10: süzgeçsiz sayfada toplam sayfanın (DB) COUNT'undan gelir — ayrı count sorgusu koşmaz.
        when(domainCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 700));
        when(domainCheckRepo.countByMonitorIdAndStatusNotAndCheckedAtBetween(anyLong(), anyString(), anyString(), anyString())).thenReturn(650L);
        mvc.perform(get("/api/monitoring/domain/1/history").param("days", "365").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counts.total").value(700))
                .andExpect(jsonPath("$.data.counts.fail").value(650));   // 500'de kesilmiyor
    }

    @Test
    @DisplayName("days=custom (veya çöp değer) 500 DEĞİL 200 döner — sıkı Integer bağlama regresyonu (2026-08)")
    void history_daysNonNumeric_toleratedNot500() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        // "Özel Aralık" seçilip tarih uygulanmadan gelen istek (ve eski ?range=custom linkleri)
        // days=custom gönderiyordu → MethodArgumentTypeMismatch → 500. Artık sugar sessizce atlanır.
        for (String bad : new String[]{ "custom", "abc", "" }) {
            mvc.perform(get("/api/monitoring/ping/1/history").param("days", bad).session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items").isArray())
                    .andExpect(jsonPath("$.data.range.from").isString());
        }
    }

    @Test
    @DisplayName("format=csv: text/csv attachment akar, başlık satırı kolonları taşır")
    void history_csv_streamsAttachment() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        var row = new com.sitemonitor.model.PingCheck();
        row.setMonitorId(1L); row.setUp(true); row.setRttMs(12L); row.setCheckedAt("2026-08-07T10:00:00");
        when(pingCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any()))
                .thenReturn(histPage(List.of(row), 1));

        mvc.perform(get("/api/monitoring/ping/1/history")
                        .param("days", "1").param("format", "csv").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("checked_at")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("2026-08-07T10:00:00")));
    }

    // ── Taslak ve surum uclari ───────────────────────────────────────────────────────────────
    // Bu alti ucun HICBIRI test edilmiyordu: taslak yolu otomatik kaydetme (30 sn'de bir) ve
    // veri kurtarma icin var, surum yolu ise "dun calisiyordu" vakasinin tek kanitidir.

    private com.sitemonitor.model.ScriptedScriptVersion ver(long id, long monitorId, int seq, String label) {
        var v = new com.sitemonitor.model.ScriptedScriptVersion();
        v.setId(id); v.setMonitorId(monitorId); v.setSequenceNo(seq); v.setVersion(label);
        v.setEventType("EDIT"); v.setScript("export default function () {}");
        v.setCreatedAt("2026-08-0" + seq + "T10:00:00"); v.setCreatedBy("tester");
        return v;
    }

    @Test
    @DisplayName("GET /scripted/{id}/versions: en yeni ustte, GOVDE yok, guncel surum isaretli")
    void scriptedVersions_listsWithoutBody() throws Exception {
        var m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(40L); m.setName("surumlu"); m.setScriptVersion("1.1.0");
        when(scriptedMonitorRepo.findById(40L)).thenReturn(Optional.of(m));
        when(scriptedVersionRepo.findByMonitorIdOrderBySequenceNoDesc(40L))
                .thenReturn(List.of(ver(2L, 40L, 2, "1.1.0"), ver(1L, 40L, 1, "1.0.0")));

        mvc.perform(get("/api/monitoring/scripted/40/versions").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current_version").value("1.1.0"))
                .andExpect(jsonPath("$.data.versions[0].version").value("1.1.0"))
                .andExpect(jsonPath("$.data.versions[0].current").value(true))
                .andExpect(jsonPath("$.data.versions[1].current").value(false))
                // Yanit sismesin: liste ucu script GOVDESINI donmez, yalniz uzunlugunu.
                .andExpect(jsonPath("$.data.versions[0].script").doesNotExist())
                .andExpect(jsonPath("$.data.versions[0].script_chars").value("export default function () {}".length()));
    }

    @Test
    @DisplayName("GET /scripted/{id}/versions: monitor yoksa 404")
    void scriptedVersions_missingMonitor() throws Exception {
        when(scriptedMonitorRepo.findById(41L)).thenReturn(Optional.empty());

        mvc.perform(get("/api/monitoring/scripted/41/versions").session(session("ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /scripted/{id}/versions/{versionId}: BASKA monitorun surumu 404 (yetki siniri monitor uzerinden)")
    void scriptedVersionDetail_crossMonitorIsNotFound() throws Exception {
        var m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(42L); m.setName("kendi");
        when(scriptedMonitorRepo.findById(42L)).thenReturn(Optional.of(m));
        when(scriptedVersionRepo.findById(99L)).thenReturn(Optional.of(ver(99L, 43L, 1, "1.0.0")));

        mvc.perform(get("/api/monitoring/scripted/42/versions/99").session(session("ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET /scripted/{id}/versions/{versionId}: govde doner, secret env DUZ METIN donmez")
    void scriptedVersionDetail_returnsBodyWithMaskedSecrets() throws Exception {
        var m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(44L); m.setName("gizli-env");
        var v = ver(7L, 44L, 1, "1.0.0");
        v.setEnvJson("[{\"name\":\"TOKEN\",\"value\":\"cok-gizli\",\"secret\":true}]");
        when(scriptedMonitorRepo.findById(44L)).thenReturn(Optional.of(m));
        when(scriptedVersionRepo.findById(7L)).thenReturn(Optional.of(v));

        mvc.perform(get("/api/monitoring/scripted/44/versions/7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("1.0.0"))
                .andExpect(jsonPath("$.data.script").value("export default function () {}"))
                .andExpect(jsonPath("$.data.env[0].name").value("TOKEN"))
                .andExpect(jsonPath("$.data.env[0].secret").value(true))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("cok-gizli"))));
    }

    @Test
    @DisplayName("PUT /scripted/draft: yeni monitor taslagi 'new' anahtariyla kaydedilir (monitor_id NULL)")
    void scriptedDraft_upsertNew() throws Exception {
        when(scriptedDraftRepo.findByOwnerAndMonitorKey(anyString(), anyString())).thenReturn(Optional.empty());
        when(scriptedDraftRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/scripted/draft").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"monitorKey\":\"yeni\",\"monitorName\":\"ad\",\"formJson\":\"{}\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitor_key").value("new"));

        var cap = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.ScriptedDraft.class);
        org.mockito.Mockito.verify(scriptedDraftRepo).save(cap.capture());
        assertThat(cap.getValue().getMonitorKey()).isEqualTo("new");
        assertThat(cap.getValue().getMonitorId()).isNull();
    }

    @Test
    @DisplayName("POST /scripted/draft: sayisal anahtar monitor_id'ye cevrilir (sendBeacon POST yolu)")
    void scriptedDraft_postWithNumericKey() throws Exception {
        when(scriptedDraftRepo.findByOwnerAndMonitorKey(anyString(), anyString())).thenReturn(Optional.empty());
        when(scriptedDraftRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(post("/api/monitoring/scripted/draft").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"monitorKey\":\"12\",\"formJson\":\"{}\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.monitor_key").value("12"));

        var cap = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.ScriptedDraft.class);
        org.mockito.Mockito.verify(scriptedDraftRepo).save(cap.capture());
        assertThat(cap.getValue().getMonitorId()).isEqualTo(12L);
    }

    @Test
    @DisplayName("GET /scripted/drafts: YALNIZ cagiranin kendi taslaklari sorgulanir")
    void scriptedDrafts_scopedToOwner() throws Exception {
        var d = new com.sitemonitor.model.ScriptedDraft();
        d.setMonitorKey("new"); d.setMonitorName("yarim"); d.setFormJson("{}");
        d.setUpdatedAt("2026-08-10T10:00:00");
        when(scriptedDraftRepo.findByOwnerOrderByUpdatedAtDesc("u")).thenReturn(List.of(d));

        mvc.perform(get("/api/monitoring/scripted/drafts").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.drafts[0].monitor_key").value("new"))
                .andExpect(jsonPath("$.data.drafts[0].monitor_name").value("yarim"));

        org.mockito.Mockito.verify(scriptedDraftRepo).findByOwnerOrderByUpdatedAtDesc("u");
    }

    @Test
    @DisplayName("DELETE /scripted/draft/{key}: bozuk anahtar 'new'e duser (yol parametresi guvenligi)")
    void scriptedDraft_deleteSanitizesKey() throws Exception {
        mvc.perform(delete("/api/monitoring/scripted/draft/..%2Fetc").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));

        org.mockito.Mockito.verify(scriptedDraftRepo).deleteByOwnerAndMonitorKey("u", "new");
    }

    // ── İZİN KAPILARI ────────────────────────────────────────────────────────────
    // permissionService @MockitoBean ve require(...) VOID: stub'lanmadıkça mock hiçbir şey yapmaz →
    // kapı testte HER ZAMAN açıktı. Bu controller'daki 70 require() satırı silinse tek test bile
    // kırmızıya dönmezdi. Geçen 403 testleri SessionScope takım kontrolünden geliyordu, izin
    // matrisinden değil — yani "USER izleme silemez" gibi iddialar hiç kanıtlanmamıştı.
    // Aşağıdaki tablo her (anahtar, aksiyon) çifti için TEMSİLCİ bir uç tutar.

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> permissionGates() {
        return java.util.stream.Stream.of(
            org.junit.jupiter.params.provider.Arguments.of("monitoring.read",   "view",    "GET",  "/api/monitoring/port", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.crud",   "edit",    "POST", "/api/monitoring/port", "{\"host\":\"h\",\"port\":443}"),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.trigger","execute", "POST", "/api/monitoring/port/1/check", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.trigger","execute", "POST", "/api/monitoring/http/1/check", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.scripted","edit",   "POST", "/api/monitoring/scripted", "{\"name\":\"x\"}"),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.scripted","execute","POST", "/api/monitoring/scripted/1/check", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.scripted","execute","POST", "/api/monitoring/scripted/1/diagnose", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.group",  "view",    "GET",  "/api/monitoring/groups", ""),
            org.junit.jupiter.params.provider.Arguments.of("monitoring.group",  "edit",    "PUT",  "/api/monitoring/groups/1", "{\"new_name\":\"x\"}")
        );
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}/{1} reddedilince {2} {3} → 403")
    @org.junit.jupiter.params.provider.MethodSource("permissionGates")
    @DisplayName("İZİN KAPISI: ilgili anahtar reddedilince uç 403 döner (kapı gerçekten bağlı)")
    void permissionGate_denied_returns403(String key, String action, String method, String url, String body) throws Exception {
        org.mockito.Mockito.doThrow(new SecurityException("izin yok"))
                .when(permissionService).require(any(jakarta.servlet.http.HttpSession.class), eq(key), eq(action));

        var req = switch (method) {
            case "POST" -> post(url);
            case "PUT"  -> put(url);
            default     -> get(url);
        };
        if (!body.isEmpty()) req.contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body);

        mvc.perform(req.session(session("ADMIN")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("İZİN KAPISI: BAŞKA bir anahtar reddedilse de uç çalışır (kapı doğru anahtara bağlı)")
    void permissionGate_unrelatedKeyDenied_stillWorks() throws Exception {
        // Yanlış anahtara bağlanmış bir kapı yukarıdaki testte de yeşil görünürdü; bu test onu ayırır.
        org.mockito.Mockito.doThrow(new SecurityException("izin yok"))
                .when(permissionService).require(any(jakarta.servlet.http.HttpSession.class), eq("incidents.manage"), anyString());
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk());
    }

    // ── Lazy-provision yarışı (mükerrer monitör) ─────────────────────────────────
    //
    // GET /port ve /dns eksik monitörleri istek anında yaratıyor (check-then-act). Tabloda
    // benzersizlik kısıtı olmadığı sürece 100 kullanıcı ekranı aynı anda açtığında aynı domain
    // için N satır oluşuyordu → N kat kontrol trafiği ve raporlarda çift sayım. Artık kısıt var
    // (uq_pm_host_port / uq_dnsm_domain); bu testler kaybeden isteğin 500 ATMADIĞINI ve listenin
    // yine dolu döndüğünü pinler.

    @Test
    @DisplayName("Port lazy-provision çakışırsa istek 500 ATMAZ — tablo yeniden okunur, liste döner")
    void portProvisionRace_recoversFromConflict() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("yaris.example.com")));
        com.sitemonitor.model.PortMonitor winner = new com.sitemonitor.model.PortMonitor();
        winner.setId(77L); winner.setHost("yaris.example.com"); winner.setPort(443);
        winner.setName("yaris.example.com"); winner.setActive(true);
        // 1. okuma: boş (biz de yaratmaya karar veriyoruz) · 2. okuma: kazananın satırı
        when(portMonitorRepo.findAll()).thenReturn(List.of(), List.of(winner));
        when(portMonitorRepo.saveAll(anyList()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uq_pm_host_port"));

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].host").value("yaris.example.com"));
    }

    @Test
    @DisplayName("Yarış sonrası satır HÂLÂ yoksa o domain atlanır — tüm liste tek kayıt yüzünden ölmez")
    void portProvisionRace_missingRowIsSkippedNotFatal() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(inv("kayip.example.com")));
        when(portMonitorRepo.findAll()).thenReturn(List.of());   // her iki okumada da boş
        when(portMonitorRepo.saveAll(anyList()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uq_pm_host_port"));

        // Eskiden monitor DAİMA dolu varsayılıyordu → NPE → 500; artık boş liste ile 200.
        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("DNS lazy-provision çakışması da aynı şekilde kurtarılır")
    void dnsProvisionRace_recoversFromConflict() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("yaris.example.com")));
        com.sitemonitor.model.DnsMonitor winner = new com.sitemonitor.model.DnsMonitor();
        winner.setId(88L); winner.setDomain("yaris.example.com"); winner.setRecordType("A");
        winner.setName("yaris.example.com"); winner.setActive(true);
        when(dnsMonitorRepo.findAll()).thenReturn(List.of(), List.of(winner));
        when(dnsMonitorRepo.saveAll(anyList()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uq_dnsm_domain"));

        mvc.perform(get("/api/monitoring/dns").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].domain").value("yaris.example.com"));
    }

    // ── IDOR: yazma uçlarında takım sınırı ───────────────────────────────────────
    // Buraya kadar çapraz-takım yazma testi yalnız page ve port'ta vardı; kalan altı türün
    // PUT ve /check uçları test edilmiyordu. Bir guard yanlışlıkla kaldırılsa (ya da yeni tür
    // eklenirken unutulsa) başka takımın monitörü düzenlenebilir/tetiklenebilir hale gelirdi.

    /** Her tür için: yabancı takıma (2) ait monitörü döndüren stub + PUT gövdesi. */
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> writeEndpoints() {
        return java.util.stream.Stream.of(
            org.junit.jupiter.params.provider.Arguments.of("http",    "/api/monitoring/http/5"),
            org.junit.jupiter.params.provider.Arguments.of("keyword", "/api/monitoring/keyword/5"),
            org.junit.jupiter.params.provider.Arguments.of("ping",    "/api/monitoring/ping/5"),
            org.junit.jupiter.params.provider.Arguments.of("domain",  "/api/monitoring/domain/5"),
            org.junit.jupiter.params.provider.Arguments.of("port",    "/api/monitoring/port/5"),
            org.junit.jupiter.params.provider.Arguments.of("dns",     "/api/monitoring/dns/5")
        );
    }

    /** Yabancı takıma (teamId=2) ait bir monitörü ilgili repo'dan döndürür. */
    private void stubForeignMonitor(String type) {
        switch (type) {
            case "http" -> {
                var m = new com.sitemonitor.model.HttpMonitor();
                m.setId(5L); m.setUrl("https://x.com"); m.setTeamId(2L);
                when(httpMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "keyword" -> {
                var m = new com.sitemonitor.model.KeywordMonitor();
                m.setId(5L); m.setUrl("https://x.com"); m.setKeyword("k"); m.setTeamId(2L);
                when(keywordMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "ping" -> {
                var m = new com.sitemonitor.model.PingMonitor();
                m.setId(5L); m.setHost("h"); m.setTeamId(2L);
                when(pingMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "domain" -> {
                var m = new com.sitemonitor.model.DomainMonitor();
                m.setId(5L); m.setDomain("d.com"); m.setTeamId(2L);
                when(domainMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "port" -> {
                var m = new com.sitemonitor.model.PortMonitor();
                m.setId(5L); m.setHost("h"); m.setPort(443); m.setTeamId(2L);
                when(portMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "dns" -> {
                var m = new com.sitemonitor.model.DnsMonitor();
                m.setId(5L); m.setDomain("d.com"); m.setRecordType("A"); m.setTeamId(2L);
                when(dnsMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            default -> throw new IllegalArgumentException(type);
        }
    }

    private void verifyNothingSaved(String type) {
        switch (type) {
            case "http"    -> verify(httpMonitorRepo, never()).save(any());
            case "keyword" -> verify(keywordMonitorRepo, never()).save(any());
            case "ping"    -> verify(pingMonitorRepo, never()).save(any());
            case "domain"  -> verify(domainMonitorRepo, never()).save(any());
            case "port"    -> verify(portMonitorRepo, never()).save(any());
            case "dns"     -> verify(dnsMonitorRepo, never()).save(any());
            default -> { }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "PUT {0}: yabancı takım → 403, kayıt DEĞİŞMEZ")
    @org.junit.jupiter.params.provider.MethodSource("writeEndpoints")
    @DisplayName("IDOR: her türün PUT ucu başka takımın monitörünü düzenletmez")
    void update_foreignTeam_forbidden(String type, String url) throws Exception {
        stubForeignMonitor(type);

        mvc.perform(put(url).session(sessionWithTeam("USER", 1L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ele-gecirildi\"}"))
                .andExpect(status().isForbidden());

        verifyNothingSaved(type);
    }

    /** Elle kontrol uçlarının tümü (10 tür) — görünmeyen izleme 404, görünen ama çalıştırılamayan 403. */
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> triggerEndpoints() {
        return java.util.stream.Stream.concat(writeEndpoints(), java.util.stream.Stream.of(
            org.junit.jupiter.params.provider.Arguments.of("page",      "/api/monitoring/page/5"),
            org.junit.jupiter.params.provider.Arguments.of("pagespeed", "/api/monitoring/pagespeed/5"),
            org.junit.jupiter.params.provider.Arguments.of("dbquery",   "/api/monitoring/dbquery/5"),
            org.junit.jupiter.params.provider.Arguments.of("scripted",  "/api/monitoring/scripted/5")));
    }

    /** {@link #stubForeignMonitor} + elle kontrol uçlarının ek türleri (takım 2). */
    private void stubForeignTriggerMonitor(String type) {
        switch (type) {
            case "page" -> {
                var m = new com.sitemonitor.model.PageMonitor();
                m.setId(5L); m.setUrl("https://x.com"); m.setTeamId(2L);
                when(pageMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "pagespeed" -> {
                var m = new com.sitemonitor.model.PageSpeedMonitor();
                m.setId(5L); m.setUrl("https://x.com"); m.setTeamId(2L);
                when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "dbquery" -> {
                var m = new com.sitemonitor.model.DbQueryMonitor();
                m.setId(5L); m.setName("q"); m.setTeamId(2L);
                when(dbQueryMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            case "scripted" -> {
                var m = new com.sitemonitor.model.ScriptedMonitor();
                m.setId(5L); m.setName("s"); m.setTeamId(2L);
                when(scriptedMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            }
            default -> stubForeignMonitor(type);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "POST {0}/check: görünmeyen izleme → 404")
    @org.junit.jupiter.params.provider.MethodSource("triggerEndpoints")
    @DisplayName("IDOR + varlık sızıntısı (kapı 2026-11-15): her türün elle kontrol ucu başka takımın izlemesini TETİKLEMEZ ve VARLIĞINI söylemez (404, 403 değil)")
    void trigger_invisibleMonitor_404(String type, String url) throws Exception {
        stubForeignTriggerMonitor(type);
        MockHttpSession u = sessionWithTeam("USER", 1L);
        u.setAttribute("viewTeamIds", List.of(1L));

        mvc.perform(post(url + "/check").session(u)).andExpect(status().isNotFound());
        verify(auditService, never()).recordAction(eq("MONITOR_TRIGGER"), any(jakarta.servlet.http.HttpSession.class), anyString(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "POST {0}/check: yalnız GÖRÜNTÜLEME paylaşımı → 403")
    @org.junit.jupiter.params.provider.MethodSource("triggerEndpoints")
    @DisplayName("görünen ama çalıştırılamayan izleme (VIEW paylaşımı) 403 kalır — tetiklenmez")
    void trigger_visibleNotExecutable_403(String type, String url) throws Exception {
        stubForeignTriggerMonitor(type);
        MockHttpSession u = sessionWithTeam("USER", 1L);
        u.setAttribute("viewTeamIds", List.of(1L));
        u.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(2L)));

        mvc.perform(post(url + "/check").session(u)).andExpect(status().isForbidden());
        verify(auditService, never()).recordAction(eq("MONITOR_TRIGGER"), any(jakarta.servlet.http.HttpSession.class), anyString(), any(), any(), any());
    }

    // ══ Değişiklik geçmişi uçları ═════════════════════════════════════════════

    /**
     * "Kim, ne zaman, hangi IP'den, neyi değiştirdi" uçlarının KAPSAM sözleşmesi.
     *
     * <p>Bu uçlar takım kullanıcısına açık — denetim konsolunun aksine admin kapısı YOK. O yüzden
     * asıl risk yetkilendirme: başka takımın izlemesinin geçmişi (IP adresleri ve eski değerler
     * dâhil) sızarsa, denetim kaydını admin'e ayırmış olmanın bir anlamı kalmaz.
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("Değişiklik geçmişi")
    class ChangeHistoryEndpoints {

        private com.sitemonitor.model.MonitorChangeLog row(Long teamId) {
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(1L); r.setResourceKind("PORT"); r.setResourceId(7L); r.setResourceName("Ödeme portu");
            r.setSeq(0); r.setEventType("CREATE"); r.setTeamId(teamId);
            r.setActor("N23456"); r.setActorName("Ada Lovelace"); r.setIpAddress("10.20.30.40");
            r.setSnapshot("{\"name\":\"Odeme portu\"}"); r.setCreatedAt("2026-08-22T10:00:00");
            return r;
        }

        private MockHttpSession memberOf(Long teamId) {
            MockHttpSession s = sessionWithTeam("USER", teamId);
            s.setAttribute("viewTeamIds", List.of(teamId));
            return s;
        }

        @Test
        @DisplayName("Kendi takımının geçmişi okunur; liste yanıtı SNAPSHOT taşımaz")
        void ownTeam_listed_withoutSnapshot() throws Exception {
            when(changeLogRepo.findTopByResourceKindAndResourceIdOrderByCreatedAtDesc("PORT", 7L))
                    .thenReturn(Optional.of(row(5L)));
            when(changeLogRepo.findByResourceKindAndResourceIdOrderByCreatedAtDescIdDesc(
                    eq("PORT"), eq(7L), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));

            mvc.perform(get("/api/monitoring/changes/port/7").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].event_type").value("CREATE"))
                    // 2026-09-28c: eylemi yapanın IP'si kimlik izi — ekip arkadaşına (USER) düşer, satır işaretlenir
                    .andExpect(jsonPath("$.data.changes[0].ip_address").doesNotExist())
                    .andExpect(jsonPath("$.data.changes[0].identity_masked").value(true))
                    .andExpect(jsonPath("$.data.changes[0].actor_name").value("Ada Lovelace"))
                    // Snapshot yalnız TEK olay ucunda döner — liste yanıtını şişirmez.
                    .andExpect(jsonPath("$.data.changes[0].snapshot").doesNotExist());
        }

        @Test
        @DisplayName("IDOR: yabancı takımın geçmişi 404 döner ve güvenlik olayı yazılır")
        void foreignTeam_notFound_andAudited() throws Exception {
            when(changeLogRepo.findTopByResourceKindAndResourceIdOrderByCreatedAtDesc("PORT", 7L))
                    .thenReturn(Optional.of(row(9L)));

            mvc.perform(get("/api/monitoring/changes/port/7").session(memberOf(1L)))
                    .andExpect(status().isNotFound());

            // Satırlar HİÇ okunmamalı: yetki kararı sorgudan ÖNCE verilir.
            verify(changeLogRepo, never())
                    .findByResourceKindAndResourceIdOrderByCreatedAtDescIdDesc(anyString(), anyLong(), any());
            verify(auditService).recordSecurityEvent(eq("CHANGE_LOG_DENIED"), any(), any(), anyString(),
                    anyString(), anyString());
        }

        @Test
        @DisplayName("Hiç kayıt yoksa boş liste döner — varlık/yokluk bilgisi sızmaz")
        void noRows_emptyList() throws Exception {
            when(changeLogRepo.findTopByResourceKindAndResourceIdOrderByCreatedAtDesc(anyString(), anyLong()))
                    .thenReturn(Optional.empty());

            mvc.perform(get("/api/monitoring/changes/port/7").session(memberOf(1L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0));
        }

        @Test
        @DisplayName("Bilinmeyen kaynak türü 400 — yol parametresi sessizce yutulmaz")
        void unknownKind_badRequest() throws Exception {
            mvc.perform(get("/api/monitoring/changes/telepati/7").session(memberOf(1L)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("Tek olay ucu snapshot'ı VERİR; yabancı takımda 404")
        void detail_returnsSnapshot_andBlocksForeign() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(row(5L)));

            mvc.perform(get("/api/monitoring/changes/port/7/0").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.snapshot").value("{\"name\":\"Odeme portu\"}"));

            mvc.perform(get("/api/monitoring/changes/port/7/0").session(memberOf(1L)))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("Kimlik izi (2026-09-28c): liste / tek olay / toplu akışta IP + tarayıcı USER ve kapsamlı müdüre düşer; kendi satırı, global admin ve AUDIT tam görür")
        void identityTrace_maskedForNonGlobal() throws Exception {
            com.sitemonitor.model.MonitorChangeLog r = row(5L);
            r.setIpAddress("192.0.2.77"); r.setUserAgent("Mozilla/5.0 GateBrowser/3.0");
            when(changeLogRepo.findTopByResourceKindAndResourceIdOrderByCreatedAtDesc("PORT", 7L)).thenReturn(Optional.of(r));
            when(changeLogRepo.findByResourceKindAndResourceIdOrderByCreatedAtDescIdDesc(eq("PORT"), eq(7L), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(r)));
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0)).thenReturn(Optional.of(r));
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    anyBoolean(), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(r)));

            MockHttpSession scoped = sessionWithTeam("ADMIN", 5L);
            scoped.setAttribute("viewTeamIds", List.of(5L));
            scoped.setAttribute("manageTeamIds", List.of(5L));
            for (MockHttpSession s : List.of(memberOf(5L), scoped)) {
                for (String url : List.of("/api/monitoring/changes/port/7", "/api/monitoring/changes/recent")) {
                    String body = mvc.perform(get(url).session(s))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.data.changes[0].ip_address").doesNotExist())
                            .andExpect(jsonPath("$.data.changes[0].user_agent").doesNotExist())
                            .andExpect(jsonPath("$.data.changes[0].identity_masked").value(true))
                            .andReturn().getResponse().getContentAsString();
                    org.assertj.core.api.Assertions.assertThat(body).doesNotContain("192.0.2.77").doesNotContain("GateBrowser");
                }
                mvc.perform(get("/api/monitoring/changes/port/7/0").session(s))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.ip_address").doesNotExist())
                        .andExpect(jsonPath("$.data.identity_masked").value(true))
                        .andExpect(jsonPath("$.data.snapshot").exists());
            }
            MockHttpSession self = memberOf(5L);
            self.setAttribute("username", "n23456");   // satırın aktörü (büyük/küçük harf duyarsız)
            mvc.perform(get("/api/monitoring/changes/port/7").session(self))
                    .andExpect(jsonPath("$.data.changes[0].ip_address").value("192.0.2.77"));
            for (String role : List.of("ADMIN", "AUDIT")) {
                mvc.perform(get("/api/monitoring/changes/port/7/0").session(session(role)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.ip_address").value("192.0.2.77"))
                        .andExpect(jsonPath("$.data.user_agent").value("Mozilla/5.0 GateBrowser/3.0"))
                        .andExpect(jsonPath("$.data.identity_masked").value(false));
            }
        }

        @Test
        @DisplayName("Toplu akış: admin TÜM takımları görür (kapsam süzgeci uygulanmaz)")
        void recent_globalAdmin_seesAll() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(9L))));
            when(changeLogRepo.countByEventType(any(), any(), any(), any(), any(), eq(true), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"CREATE", 4L}));

            mvc.perform(get("/api/monitoring/changes/recent").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].resource_name").value("Ödeme portu"))
                    .andExpect(jsonPath("$.data.event_counts.CREATE").value(4));
        }

        @Test
        @DisplayName("Toplu akış: takım kullanıcısı KENDİ kapsamıyla sorgular")
        void recent_teamUser_isScoped() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(false), eq(List.of(5L)), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));
            when(changeLogRepo.countByEventType(any(), any(), any(), any(), any(), eq(false), eq(List.of(5L)), any(), any()))
                    .thenReturn(List.<Object[]>of());

            mvc.perform(get("/api/monitoring/changes/recent").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].team_id").value(5));
        }

        @Test
        @DisplayName("Toplu akış: takım kapsamı ekip ÜYELERİNİN kimlik + küçük harf adlarını da taşır")
        void recent_teamUser_scopeCarriesTeamMembers() throws Exception {
            when(appUserRepo.findMemberIdentities(List.of(5L))).thenReturn(List.<Object[]>of(new Object[]{41L, "n11111"}));
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(false), eq(List.of(5L)), eq(List.of(41L)), eq(List.of("n11111")), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(null))));

            mvc.perform(get("/api/monitoring/changes/recent").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    // takımı boş satır (envanter türevi / sentetik) ekip arkadaşının değişikliği olarak gelir
                    .andExpect(jsonPath("$.data.changes[0].resource_name").value("Ödeme portu"));
            verify(changeLogRepo).countByEventType(any(), any(), org.mockito.ArgumentMatchers.isNull(),
                    any(), any(), eq(false), eq(List.of(5L)), eq(List.of(41L)), eq(List.of("n11111")));
        }

        @Test
        @DisplayName("Takım SÜZGECİ o takımın üyelerini de sorar (üye değişikliği takım süzgecinde görünür)")
        void recent_teamFilter_carriesFilterTeamMembers() throws Exception {
            when(appUserRepo.findMemberIdentities(List.of(9L))).thenReturn(List.<Object[]>of(new Object[]{77L, "n77777"}));
            when(changeLogRepo.search(any(), any(), any(), eq(9L), eq(List.of(77L)), eq(List.of("n77777")),
                    any(), any(), any(), any(), any(), eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(null))));

            mvc.perform(get("/api/monitoring/changes/recent").param("teamId", "9").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].resource_name").value("Ödeme portu"));
        }

        @Test
        @DisplayName("Kapsamı BOŞ kullanıcı hiçbir şey görmez — sorgu bile açılmaz")
        void recent_emptyScope_returnsNothing() throws Exception {
            MockHttpSession s = sessionWithTeam("USER", 1L);
            s.setAttribute("viewTeamIds", List.of());

            mvc.perform(get("/api/monitoring/changes/recent").session(s))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0));

            verify(changeLogRepo, never()).search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("kind yol anahtarı BÜYÜK/küçük harften bağımsız çözülür")
        void recent_kindIsCaseInsensitive() throws Exception {
            when(changeLogRepo.search(eq("SCRIPTED"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
            when(changeLogRepo.countByEventType(any(), any(), any(), any(), any(), eq(true), any(), any(), any()))
                    .thenReturn(List.<Object[]>of());

            mvc.perform(get("/api/monitoring/changes/recent").param("kind", "Scripted")
                            .session(session("ADMIN")))
                    .andExpect(status().isOk());

            verify(changeLogRepo).search(eq("SCRIPTED"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any());
        }

        // ── Takım süzgeci (ekran tüm takım kullanıcılarına açıldı) ──────────

        /**
         * {@code teamId} bir SÜZGEÇTİR, kapsam değil. Kapsam koruması sorguda ayrıca AND'lendiği
         * için yabancı bir id veri sızdıramaz — ama sessizce BOŞ liste dönmek yanlış cevap olur:
         * kullanıcı süzgecin çalıştığını sanıp "o takımda hiç değişiklik olmamış" sonucuna varır.
         */
        @Test
        @DisplayName("Kapsam DIŞI takım süzgeci 403 — sessiz boş liste değil")
        void teamFilter_outOfScope_isForbidden() throws Exception {
            mvc.perform(get("/api/monitoring/changes/recent").param("teamId", "9")
                            .session(memberOf(5L)))
                    .andExpect(status().isForbidden());

            verify(changeLogRepo, never()).search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any(), any());
        }

        /**
         * Süzgeç ÜÇ sorguya birden geçmeli. Yalnız listeye geçseydi yönetici bir takım seçtiğinde
         * liste daralır ama özet şerit ve tür kartları tüm takımları saymaya devam eder — rakamlar
         * ekranda listeyle çelişirdi.
         */
        @Test
        @DisplayName("Kapsam İÇİ takım süzgeci listeye VE iki sayıma birden geçer")
        void teamFilter_inScope_reachesCountsToo() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), eq(5L), any(), any(), any(), any(), any(), any(), any(),
                    eq(false), eq(List.of(5L)), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));

            mvc.perform(get("/api/monitoring/changes/recent").param("teamId", "5")
                            .session(memberOf(5L)))
                    .andExpect(status().isOk());

            verify(changeLogRepo).countByEventType(any(), any(), eq(5L), any(), any(), eq(false), eq(List.of(5L)), any(), any());
            verify(changeLogRepo).countByKindAndEventType(any(), any(), eq(5L), any(), any(), eq(false), eq(List.of(5L)), any(), any());
        }

        @Test
        @DisplayName("Global yönetici herhangi bir takımı süzebilir")
        void teamFilter_globalViewer_anyTeam() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), eq(9L), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(9L))));

            mvc.perform(get("/api/monitoring/changes/recent").param("teamId", "9")
                            .session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].team_id").value(9));

            verify(changeLogRepo).countByEventType(any(), any(), eq(9L), any(), any(), eq(true), any(), any(), any());
        }

        /** Süzgeç VERİLMEZSE sayımlar da süzgeçsiz kalmalı — kapsam yine uygulanır. */
        @Test
        @DisplayName("Takım süzgeci yokken sayımlara null geçer (kapsam yine uygulanır)")
        void noTeamFilter_passesNullToCounts() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(false), eq(List.of(5L)), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));

            mvc.perform(get("/api/monitoring/changes/recent").session(memberOf(5L)))
                    .andExpect(status().isOk());

            verify(changeLogRepo).countByEventType(any(), any(), org.mockito.ArgumentMatchers.isNull(), any(), any(),
                    eq(false), eq(List.of(5L)), any(), any());
        }

        // ── İzleme Değişiklikleri yeniden tasarımı (2026-09-28): yeni süzgeçler + özet ucu ─────────

        @Test
        @DisplayName("PAUSE olay süzgeci olay tipine DEĞİL active desenine çevrilir; resourceId olduğu gibi geçer")
        void recent_pauseFilter_mapsToActivePattern() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));

            mvc.perform(get("/api/monitoring/changes/recent").param("eventType", "PAUSE").param("kind", "port")
                            .param("resourceId", "7").session(session("ADMIN")))
                    .andExpect(status().isOk());
            verify(changeLogRepo).search(eq("PORT"), isNull(), any(), any(), any(), any(), any(), any(), any(),
                    eq(7L), eq(MonitorChangeLogRepository.ACTIVE_PAUSED), eq(true), any(), any(), any(), any());

            mvc.perform(get("/api/monitoring/changes/recent").param("eventType", "RESUME").session(session("ADMIN")))
                    .andExpect(status().isOk());
            verify(changeLogRepo).search(any(), isNull(), any(), any(), any(), any(), any(), any(), any(),
                    isNull(), eq(MonitorChangeLogRepository.ACTIVE_RESUMED), eq(true), any(), any(), any(), any());

            // Gerçek olay tipi DESENSİZ gider (eski davranış)
            mvc.perform(get("/api/monitoring/changes/recent").param("eventType", "DELETE").session(session("ADMIN")))
                    .andExpect(status().isOk());
            verify(changeLogRepo).search(any(), eq("DELETE"), any(), any(), any(), any(), any(), any(), any(),
                    isNull(), isNull(), eq(true), any(), any(), any(), any());
        }

        @Test
        @DisplayName("Liste satırı, izlemesi SONRADAN silindiyse resource_deleted=true taşır (tür + kimlikle eşlenir)")
        void recent_marksDeletedResources() throws Exception {
            var alive = row(5L);
            var gone = row(5L); gone.setId(2L); gone.setResourceId(8L); gone.setResourceName("Silinen port");
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(alive, gone)));
            // 8 hem PORT'ta silinmiş, 7 yalnız DNS'te (başka tür, aynı kimlik) — PORT 7 silinmiş SAYILMAZ
            when(changeLogRepo.findDeletedAmong(any(), any())).thenReturn(List.of(new Object[]{"PORT", 8L}, new Object[]{"DNS", 7L}));

            mvc.perform(get("/api/monitoring/changes/recent").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.changes[0].resource_deleted").value(false))
                    .andExpect(jsonPath("$.data.changes[1].resource_deleted").value(true));
            // Sayfa başına TEK sorgu; tür de gider (idx_mchg_resource iki sütunuyla)
            verify(changeLogRepo).findDeletedAmong(eq(java.util.Set.of("PORT")), eq(java.util.Set.of(7L, 8L)));
        }

        /**
         * 2026-09-28 regresyon B1: silinip GERİ YÜKLENEN kaynak. Hüküm depoda (en son geçmiş satırı DELETE —
         * HistoryQueryGrammarTest gerçek veritabanında sınar); burada uçların o hükmü AYNEN taşıdığı sınanır: liste
         * satırları (CSV aynı satırlardan kurulur — "Silinmiş" sütunu), özet kartı ve silme olayının KENDİ satırı.
         */
        @Test
        @DisplayName("Geri yüklenen kaynak: liste (CSV kaynağı) + özet kartı silinmiş DEMEZ; hâlâ silinmiş olan der")
        void restoredResource_notDeleted_inListAndSummary() throws Exception {
            var restoredDelete = row(5L); restoredDelete.setId(3L); restoredDelete.setResourceKind("INVENTORY");
            restoredDelete.setResourceId(4L); restoredDelete.setResourceName("a.example.com"); restoredDelete.setEventType("DELETE");
            var stillGone = row(5L); stillGone.setId(4L); stillGone.setResourceKind("INVENTORY");
            stillGone.setResourceId(6L); stillGone.setResourceName("b.example.com"); stillGone.setEventType("UPDATE");
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(restoredDelete, stillGone)));
            when(changeLogRepo.topResources(any(), any(), any(), any(), any(), eq(true), any(), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"INVENTORY", 4L, 3L, 3L}, new Object[]{"INVENTORY", 6L, 2L, 4L}));
            when(changeLogRepo.findAllById(List.of(3L, 4L))).thenReturn(List.of(restoredDelete, stillGone));
            // Depo hükmü: INVENTORY 4 geri yüklendi (son satırı RESTORE) → dönmez; INVENTORY 6'nın son satırı DELETE.
            when(changeLogRepo.findDeletedAmong(eq(java.util.Set.of("INVENTORY")), eq(java.util.Set.of(4L, 6L))))
                    .thenReturn(List.<Object[]>of(new Object[]{"INVENTORY", 6L}));

            mvc.perform(get("/api/monitoring/changes/recent").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    // silme olayının kendi satırı bile: kaynak artık yaşıyor
                    .andExpect(jsonPath("$.data.changes[0].event_type").value("DELETE"))
                    .andExpect(jsonPath("$.data.changes[0].resource_deleted").value(false))
                    .andExpect(jsonPath("$.data.changes[1].resource_deleted").value(true));

            mvc.perform(get("/api/monitoring/changes/summary").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.top_resources[0].resource_id").value(4))
                    .andExpect(jsonPath("$.data.top_resources[0].deleted").value(false))
                    .andExpect(jsonPath("$.data.top_resources[1].resource_id").value(6))
                    .andExpect(jsonPath("$.data.top_resources[1].deleted").value(true));
        }

        @Test
        @DisplayName("Tekil ayrıntı (ch_id derin bağlantısı) resource_deleted taşır — tür + kimlikle, listeyle aynı hüküm")
        void detail_carriesResourceDeleted() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(row(5L)));
            when(changeLogRepo.findDeletedAmong(eq(java.util.Set.of("PORT")), eq(java.util.Set.of(7L))))
                    .thenReturn(List.<Object[]>of(new Object[]{"PORT", 7L}));

            mvc.perform(get("/api/monitoring/changes/port/7/0").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.event_type").value("CREATE"))
                    .andExpect(jsonPath("$.data.resource_deleted").value(true));

            // Geri yüklendi (depo artık döndürmüyor) → false; alan HER ZAMAN var (arayüz yokluğu "silme olayı mı" diye yorumlar)
            when(changeLogRepo.findDeletedAmong(eq(java.util.Set.of("PORT")), eq(java.util.Set.of(7L))))
                    .thenReturn(List.<Object[]>of());
            mvc.perform(get("/api/monitoring/changes/port/7/0").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.resource_deleted").value(false));

            // Aynı kimlik BAŞKA türde silinmiş → bu kaynak silinmiş SAYILMAZ
            when(changeLogRepo.findDeletedAmong(eq(java.util.Set.of("PORT")), eq(java.util.Set.of(7L))))
                    .thenReturn(List.<Object[]>of(new Object[]{"DNS", 7L}));
            mvc.perform(get("/api/monitoring/changes/port/7/0").session(memberOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.resource_deleted").value(false));
        }

        @Test
        @DisplayName("counts=false iki toplama sorgusunu KOŞTURMAZ; varsayılan eski yanıtı verir")
        void recent_countsFalse_skipsAggregates() throws Exception {
            when(changeLogRepo.search(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any(), any()))
                    .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row(5L))));

            mvc.perform(get("/api/monitoring/changes/recent").param("counts", "false").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.event_counts").doesNotExist())
                    .andExpect(jsonPath("$.data.kind_counts").doesNotExist());
            verify(changeLogRepo, never()).countByEventType(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
            verify(changeLogRepo, never()).countByKindAndEventType(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
        }

        @Test
        @DisplayName("Özet: olay dağılımı + türetilmiş duraklatma/sürdürme (toplama eklenmez) + tür kırılımı")
        void summary_eventsAndToggles() throws Exception {
            when(changeLogRepo.countByEventType(any(), any(), any(), any(), any(), eq(true), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"CREATE", 4L}, new Object[]{"UPDATE", 11L}, new Object[]{"DELETE", 2L}));
            when(changeLogRepo.countActiveToggles(eq(MonitorChangeLogRepository.ACTIVE_PAUSED), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any())).thenReturn(3L);
            when(changeLogRepo.countActiveToggles(eq(MonitorChangeLogRepository.ACTIVE_RESUMED), any(), any(), any(), any(), any(),
                    eq(true), any(), any(), any())).thenReturn(1L);
            when(changeLogRepo.countByKindAndEventType(any(), any(), any(), any(), any(), eq(true), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"PORT", "UPDATE", 11L}));

            mvc.perform(get("/api/monitoring/changes/summary").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(17))
                    .andExpect(jsonPath("$.data.event_counts.PAUSE").value(3))
                    .andExpect(jsonPath("$.data.event_counts.RESUME").value(1))
                    .andExpect(jsonPath("$.data.kind_counts.PORT.UPDATE").value(11));
        }

        @Test
        @DisplayName("Özet: en çok değişen izlemenin adı/takımı KAPSAMDAKİ en yeni satırdan, silinmiş bayrağıyla")
        void summary_topResourcesFromLatestScopedRow() throws Exception {
            var latest = row(5L); latest.setId(42L); latest.setResourceName("Ödeme portu (yeni ad)");
            when(changeLogRepo.topResources(any(), any(), any(), any(), any(), eq(true), any(), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"PORT", 7L, 9L, 42L}));
            when(changeLogRepo.findAllById(List.of(42L))).thenReturn(List.of(latest));
            when(changeLogRepo.findDeletedAmong(any(), any())).thenReturn(List.<Object[]>of(new Object[]{"PORT", 7L}));

            mvc.perform(get("/api/monitoring/changes/summary").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.top_resources[0].kind").value("PORT"))
                    .andExpect(jsonPath("$.data.top_resources[0].resource_id").value(7))
                    .andExpect(jsonPath("$.data.top_resources[0].resource_name").value("Ödeme portu (yeni ad)"))
                    .andExpect(jsonPath("$.data.top_resources[0].team_id").value(5))
                    .andExpect(jsonPath("$.data.top_resources[0].count").value(9))
                    .andExpect(jsonPath("$.data.top_resources[0].deleted").value(true));
        }

        @Test
        @DisplayName("Özet: kişiler (ad-soyad en yeni satırdan) ve günlük eğri İSTEMCİNİN gününe toplanır")
        void summary_actorsAndLocalDaily() throws Exception {
            var a = row(5L); a.setId(77L); a.setActorId(41L);
            when(changeLogRepo.topActors(any(), any(), any(), any(), any(), eq(true), any(), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{"N23456", 6L, 77L}));
            when(changeLogRepo.findAllById(List.of(77L))).thenReturn(List.of(a));
            // UTC 21:00 ve 22:00 kovaları İstanbul'da (UTC+3) ERTESİ güne düşer; 20:00 aynı günde kalır.
            String day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(2).toString();
            when(changeLogRepo.countByHour(any(), any(), any(), any(), any(), eq(true), any(), any(), any()))
                    .thenReturn(List.<Object[]>of(new Object[]{day + "T20", 2L}, new Object[]{day + "T21", 3L}, new Object[]{day + "T22", 1L}));

            String next = java.time.LocalDate.parse(day).plusDays(1).toString();
            mvc.perform(get("/api/monitoring/changes/summary").param("tz", "Europe/Istanbul").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.actors[0].actor").value("N23456"))
                    .andExpect(jsonPath("$.data.actors[0].actor_id").value(41))
                    .andExpect(jsonPath("$.data.actors[0].actor_name").value("Ada Lovelace"))
                    .andExpect(jsonPath("$.data.actors[0].count").value(6))
                    .andExpect(jsonPath("$.data.daily[0].day").value(day))
                    .andExpect(jsonPath("$.data.daily[0].count").value(2))
                    .andExpect(jsonPath("$.data.daily[1].day").value(next))
                    .andExpect(jsonPath("$.data.daily[1].count").value(4));
            // UTC'de aynı istek üç kovayı TEK güne toplar
            mvc.perform(get("/api/monitoring/changes/summary").param("tz", "UTC").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data.daily[0].count").value(6))
                    .andExpect(jsonPath("$.data.daily.length()").value(1));
        }

        @Test
        @DisplayName("Özet: takım kullanıcısı KENDİ kapsamıyla; kapsam dışı takım 403; boş kapsam boş özet (sorgu açılmaz)")
        void summary_isScoped() throws Exception {
            mvc.perform(get("/api/monitoring/changes/summary").session(memberOf(5L)))
                    .andExpect(status().isOk());
            verify(changeLogRepo).countByEventType(any(), any(), isNull(), any(), any(), eq(false), eq(List.of(5L)), any(), any());
            verify(changeLogRepo).topResources(any(), any(), isNull(), any(), any(), eq(false), eq(List.of(5L)), any(), any(), any());
            verify(changeLogRepo).topActors(any(), any(), isNull(), any(), any(), eq(false), eq(List.of(5L)), any(), any(), any());
            verify(changeLogRepo).countByHour(any(), any(), isNull(), any(), any(), eq(false), eq(List.of(5L)), any(), any());

            org.mockito.Mockito.clearInvocations(changeLogRepo);
            mvc.perform(get("/api/monitoring/changes/summary").param("teamId", "9").session(memberOf(5L)))
                    .andExpect(status().isForbidden());
            verify(changeLogRepo, never()).countByEventType(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
            verify(changeLogRepo, never()).topActors(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any());

            MockHttpSession empty = sessionWithTeam("USER", 1L);
            empty.setAttribute("viewTeamIds", List.of());
            mvc.perform(get("/api/monitoring/changes/summary").session(empty))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0))
                    .andExpect(jsonPath("$.data.top_resources.length()").value(0))
                    .andExpect(jsonPath("$.data.actors.length()").value(0));
            verify(changeLogRepo, never()).topResources(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any());
            verify(changeLogRepo, never()).countByHour(any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any());
        }

        @Test
        @DisplayName("Özet: günlük eğri en çok 90 gün geriye bakar; kısa pencerede pencerenin başından")
        void summary_dailyWindowIsCapped() throws Exception {
            var since = org.mockito.ArgumentCaptor.forClass(String.class);
            mvc.perform(get("/api/monitoring/changes/summary").session(session("ADMIN"))).andExpect(status().isOk());
            verify(changeLogRepo).countByHour(since.capture(), any(), any(), any(), any(), eq(true), any(), any(), any());
            java.time.LocalDate floorDay = java.time.LocalDate.parse(since.getValue().substring(0, 10));
            long back = java.time.temporal.ChronoUnit.DAYS.between(floorDay, java.time.LocalDate.now(java.time.ZoneOffset.UTC));
            assertThat(back).isBetween(89L, 91L);

            String from = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(6) + "T21:00:00";
            mvc.perform(get("/api/monitoring/changes/summary").param("from", from).session(session("ADMIN"))).andExpect(status().isOk());
            verify(changeLogRepo).countByHour(eq(from), any(), any(), any(), any(), eq(true), any(), any(), any());
        }

        // ── Geri döndürme (K6) ──────────────────────────────────────────────

        private MockHttpSession managerOf(Long teamId) {
            MockHttpSession s = sessionWithTeam("USER", teamId);
            s.setAttribute("viewTeamIds", List.of(teamId));
            s.setAttribute("manageTeamIds", List.of(teamId));
            return s;
        }

        private com.sitemonitor.model.MonitorChangeLog snapRow(Long teamId, String snapshot) {
            com.sitemonitor.model.MonitorChangeLog r = row(teamId);
            r.setSnapshot(snapshot);
            return r;
        }

        private com.sitemonitor.model.PortMonitor liveMonitor() {
            com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
            m.setId(7L); m.setName("Ödeme portu"); m.setHost("odeme.local"); m.setPort(8443);
            m.setTeamId(5L); m.setActive(false); m.setIntervalSeconds(60);
            return m;
        }

        @Test
        @DisplayName("Snapshot'taki değerler geri yazılır ve RESTORE olaylı YENİ satır eklenir")
        void restore_appliesSnapshot_andAppendsRestoreRow() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L,
                            "{\"name\":\"Ödeme portu\",\"port\":443,\"active\":true,\"intervalSeconds\":300}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.restored").value(true));

            // Değerler GERÇEKTEN geri yazıldı (yanıt "başarılı" derken kayıt değişmemiş olmasın).
            assertThat(live.getPort()).isEqualTo(443);
            assertThat(live.getActive()).isTrue();
            assertThat(live.getIntervalSeconds()).isEqualTo(300);
            verify(portMonitorRepo).save(live);
            // Geçmiş EZİLMEZ: geri alma da bir olaydır ve kendi satırını yazar.
            verify(monitorHistory).record(eq("PORT"), eq(7L), anyString(), eq(5L),
                    eq("RESTORE"), any(), any(), anyString(), any());
        }

        @Test
        @DisplayName("Aktivite (2026-11-05): geri yükleme akışa CONFIG_CHANGED (geri yüklemenin seq'i + farkı) olarak düşer")
        void restore_emitsConfigChangeActivity() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"name\":\"Ödeme portu\",\"active\":true,\"intervalSeconds\":300}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(liveMonitor()));
            com.sitemonitor.model.MonitorChangeLog written = row(5L);
            written.setEventType("RESTORE");
            written.setSeq(3);
            written.setResourceName("Ödeme portu");
            written.setChanges("{\"active\":{\"from\":false,\"to\":true},\"intervalSeconds\":{\"from\":60,\"to\":300}}");
            when(monitorHistory.record(eq("PORT"), eq(7L), anyString(), any(), eq("RESTORE"), any(), any(), anyString(), any()))
                    .thenReturn(written);

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk());

            // Hedef türün biçiminde (port: host:port) — izleme adı değil (aktivite incelemesi D12)
            verify(activityLog).recordConfigChange(eq("PORT"), eq(7L), eq("Ödeme portu"), eq("odeme.local:8443"), eq(5L), eq("u"),
                    eq("#0 geri yüklendi: active, intervalSeconds"), eq(3), eq(written.getChanges()));
        }

        // ── ALERTS-8 / ADMIN-2 (2026-10-22): geri yükleme güncellemenin alarm kurallarını HER türde uygular ──────────────

        private void stubRestore(String kind, long id, String snapshot) {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(kind, id, 0)).thenReturn(Optional.of(snapRow(5L, snapshot)));
        }

        @Test
        @DisplayName("ALERTS-8: duraklatılmış duruma geri yükleme 8 türün HER BİRİNDE bu izlemenin açık alarmlarını sessizce kapatır")
        void restore_pausedSnapshot_closesAlarms_allTypes() throws Exception {
            com.sitemonitor.model.PortMonitor port = liveMonitor(); port.setActive(true); port.setStandalone(true);
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(port));
            stubRestore("PORT", 7L, "{\"active\":false}");

            com.sitemonitor.model.DnsMonitor dns = new com.sitemonitor.model.DnsMonitor();
            dns.setId(8L); dns.setDomain("dns.example.com"); dns.setRecordType("A"); dns.setTeamId(5L); dns.setStandalone(true); dns.setActive(true);
            when(dnsMonitorRepo.findById(8L)).thenReturn(Optional.of(dns));
            stubRestore("DNS", 8L, "{\"active\":false}");

            com.sitemonitor.model.KeywordMonitor kw = new com.sitemonitor.model.KeywordMonitor();
            kw.setId(9L); kw.setUrl("https://kw.example.com/"); kw.setKeyword("x"); kw.setTeamId(5L); kw.setActive(true);
            when(keywordMonitorRepo.findById(9L)).thenReturn(Optional.of(kw));
            stubRestore("KEYWORD", 9L, "{\"active\":false}");

            com.sitemonitor.model.HttpMonitor http = new com.sitemonitor.model.HttpMonitor();
            http.setId(10L); http.setUrl("https://http.example.com/"); http.setTeamId(5L); http.setActive(true);
            when(httpMonitorRepo.findById(10L)).thenReturn(Optional.of(http));
            stubRestore("HTTP", 10L, "{\"active\":false}");

            com.sitemonitor.model.PageMonitor page = new com.sitemonitor.model.PageMonitor();
            page.setId(11L); page.setUrl("https://page.example.com/"); page.setTeamId(5L); page.setActive(true);
            when(pageMonitorRepo.findById(11L)).thenReturn(Optional.of(page));
            stubRestore("PAGE", 11L, "{\"active\":false}");

            com.sitemonitor.model.PageSpeedMonitor ps = new com.sitemonitor.model.PageSpeedMonitor();
            ps.setId(12L); ps.setUrl("https://ps.example.com/"); ps.setTeamId(5L); ps.setActive(true);
            when(pageSpeedMonitorRepo.findById(12L)).thenReturn(Optional.of(ps));
            stubRestore("PAGESPEED", 12L, "{\"active\":false}");

            com.sitemonitor.model.DomainMonitor dom = new com.sitemonitor.model.DomainMonitor();
            dom.setId(13L); dom.setDomain("dom.example.com"); dom.setTeamId(5L); dom.setActive(true);
            when(domainMonitorRepo.findById(13L)).thenReturn(Optional.of(dom));
            stubRestore("DOMAIN", 13L, "{\"active\":false}");

            com.sitemonitor.model.PingMonitor ping = new com.sitemonitor.model.PingMonitor();
            ping.setId(14L); ping.setHost("10.0.0.9"); ping.setTeamId(5L); ping.setActive(true);
            when(pingMonitorRepo.findById(14L)).thenReturn(Optional.of(ping));
            stubRestore("PING", 14L, "{\"active\":false}");

            String[][] cases = {{"port", "7", "odeme.local"}, {"dns", "8", "dns.example.com"},
                    {"keyword", "9", "https://kw.example.com/"}, {"http", "10", "https://http.example.com/"},
                    {"page", "11", "https://page.example.com/"}, {"pagespeed", "12", "https://ps.example.com/"},
                    {"domain", "13", "dom.example.com"}, {"ping", "14", "10.0.0.9"}};
            for (String[] c : cases) {
                mvc.perform(post("/api/monitoring/changes/" + c[0] + "/" + c[1] + "/0/restore").session(managerOf(5L)))
                        .andExpect(status().isOk());
                verify(escalationService).resolveOpenAlertsSilently(eq(c[2]), anyCollection(),
                        eq("Sistem (izleme duraklatıldı)"), org.mockito.ArgumentMatchers.argThat(ctx ->
                                ctx != null && ctx.get("monitor_id") instanceof Number n && n.longValue() == Long.parseLong(c[1])));
            }
        }

        @Test
        @DisplayName("ALERTS-8: aktif duruma geri yükleme alarm KAPATMAZ (yalnız açık → kapalı geçişi)")
        void restore_activeSnapshot_doesNotClose() throws Exception {
            stubRestore("PORT", 7L, "{\"port\":443,\"active\":true}");
            com.sitemonitor.model.PortMonitor live = liveMonitor(); live.setActive(true); live.setStandalone(true);
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L))).andExpect(status().isOk());

            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), anyCollection(), anyString(), any());
        }

        @Test
        @DisplayName("ALERTS-8: DNS alan adını geri yükleme ESKİ alan adının açık DNS alarmlarını kapatır ('domain değişti')")
        void restore_dnsDomainChange_closesOldDomainAlarms() throws Exception {
            com.sitemonitor.model.DnsMonitor dns = new com.sitemonitor.model.DnsMonitor();
            dns.setId(8L); dns.setDomain("b.example.com"); dns.setRecordType("A"); dns.setTeamId(5L); dns.setStandalone(true); dns.setActive(true);
            when(dnsMonitorRepo.findById(8L)).thenReturn(Optional.of(dns));
            stubRestore("DNS", 8L, "{\"domain\":\"a.example.com\"}");

            mvc.perform(post("/api/monitoring/changes/dns/8/0/restore").session(managerOf(5L))).andExpect(status().isOk());

            assertThat(dns.getDomain()).isEqualTo("a.example.com");
            verify(escalationService).resolveOpenAlertsSilently(eq("b.example.com"), anyCollection(),
                    eq("Sistem (domain değişti)"), any());
        }

        @Test
        @DisplayName("A3 (2026-11-15): alan adı izlemesinin alan adını geri yükleme ESKİ alan adının DOMAINMON alarmlarını kapatır + planı kaldırır")
        void restore_domainChange_closesOldAlarmsAndClearsPlan() throws Exception {
            com.sitemonitor.model.DomainMonitor dom = new com.sitemonitor.model.DomainMonitor();
            dom.setId(13L); dom.setDomain("yeni.com.tr"); dom.setTeamId(5L); dom.setActive(true); dom.setRenewalPlannedAt("2026-12-01");
            when(domainMonitorRepo.findById(13L)).thenReturn(Optional.of(dom));
            when(domainRenewalPlans.clearForDomainChange(any(), eq("yeni.com.tr"), any())).thenReturn("2026-12-01");
            stubRestore("DOMAIN", 13L, "{\"domain\":\"eski.com.tr\"}");

            mvc.perform(post("/api/monitoring/changes/domain/13/0/restore").session(managerOf(5L))).andExpect(status().isOk());

            assertThat(dom.getDomain()).isEqualTo("eski.com.tr");
            verify(escalationService).resolveOpenAlertsSilently(eq("yeni.com.tr"), anyCollection(),
                    eq("Sistem (alan adı değişti)"), org.mockito.ArgumentMatchers.argThat(ctx ->
                            ctx != null && ctx.get("monitor_id") instanceof Number n && n.longValue() == 13L));
            verify(domainRenewalPlans).clearForDomainChange(any(), eq("yeni.com.tr"), any());
            verify(auditService).recordAction(eq("MONITOR_RENEWAL_PLAN_CLEARED"), any(), eq("DOMAIN_MONITOR"), eq("13"), any(), any());
            // LOW 7: geçmişte plan kaldırma RESTORE satırından SONRA
            var order = org.mockito.Mockito.inOrder(monitorHistory, domainRenewalPlans);
            order.verify(monitorHistory).record(eq("DOMAIN"), eq(13L), any(), any(), eq(com.sitemonitor.service.MonitorHistoryService.RESTORE),
                    any(), any(), any(), any());
            order.verify(domainRenewalPlans).clearForDomainChange(any(), eq("yeni.com.tr"), any());
        }

        @Test
        @DisplayName("A5 (2026-11-15): geri yükleme aynı takımda zaten izlenen bir alan adına dönemez — 400 field=domain, hiçbir şey yazılmaz")
        void restore_domainDuplicate_isRejected() throws Exception {
            com.sitemonitor.model.DomainMonitor dom = new com.sitemonitor.model.DomainMonitor();
            dom.setId(13L); dom.setDomain("yeni.com.tr"); dom.setTeamId(5L); dom.setActive(true);
            when(domainMonitorRepo.findById(13L)).thenReturn(Optional.of(dom));
            when(domainMonitorRepo.existsDuplicate("eski.com.tr", 5L, 13L)).thenReturn(true);
            stubRestore("DOMAIN", 13L, "{\"domain\":\"eski.com.tr\"}");

            mvc.perform(post("/api/monitoring/changes/domain/13/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("domain"));

            verify(domainMonitorRepo, never()).save(any(com.sitemonitor.model.DomainMonitor.class));
            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), anyCollection(), anyString(), any());
            verify(domainRenewalPlans, never()).clearForDomainChange(any(), any(), any());
        }

        @Test
        @DisplayName("ALERTS-9 (geri yükleme): beklenen değeri olmayan duruma dönülürse açık DNS_UNEXPECTED kapanır")
        void restore_dnsExpectedRemoved_closesUnexpected() throws Exception {
            com.sitemonitor.model.DnsMonitor dns = new com.sitemonitor.model.DnsMonitor();
            dns.setId(8L); dns.setDomain("b.example.com"); dns.setRecordType("A"); dns.setTeamId(5L); dns.setStandalone(true);
            dns.setActive(true); dns.setExpectedValue("1.2.3.4");
            when(dnsMonitorRepo.findById(8L)).thenReturn(Optional.of(dns));
            stubRestore("DNS", 8L, "{\"expectedValue\":null}");

            mvc.perform(post("/api/monitoring/changes/dns/8/0/restore").session(managerOf(5L))).andExpect(status().isOk());

            verify(escalationService).resolveOpenAlertsSilently(eq("b.example.com"),
                    eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_DNS_UNEXPECTED)), anyString(), any());
        }

        @Test
        @DisplayName("CIDR (2026-11-18, inceleme): geri yükleme kayıt tipini AAAA'ya döndürürken liste IPv4 aralığı taşıyorsa 400 "
                + "expectedValue, hiçbir şey yazılmaz; uyumlu geri yükleme geçer")
        void restore_dnsRangeFamilyMismatch_isRejected() throws Exception {
            com.sitemonitor.model.DnsMonitor dns = new com.sitemonitor.model.DnsMonitor();
            dns.setId(8L); dns.setDomain("b.example.com"); dns.setRecordType("A"); dns.setTeamId(5L); dns.setStandalone(true);
            dns.setActive(true); dns.setExpectedValue("188.114.96.0/20");
            when(dnsMonitorRepo.findById(8L)).thenReturn(Optional.of(dns));
            stubRestore("DNS", 8L, "{\"recordType\":\"AAAA\"}");

            mvc.perform(post("/api/monitoring/changes/dns/8/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("expectedValue"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("188.114.96.0/20")));
            verify(dnsMonitorRepo, never()).save(any(com.sitemonitor.model.DnsMonitor.class));

            com.sitemonitor.model.DnsMonitor ok = new com.sitemonitor.model.DnsMonitor();
            ok.setId(9L); ok.setDomain("c.example.com"); ok.setRecordType("A"); ok.setTeamId(5L); ok.setStandalone(true);
            ok.setActive(true); ok.setExpectedValue("1.2.3.4");
            when(dnsMonitorRepo.findById(9L)).thenReturn(Optional.of(ok));
            when(dnsMonitorRepo.save(any(com.sitemonitor.model.DnsMonitor.class))).thenAnswer(i -> i.getArgument(0));
            stubRestore("DNS", 9L, "{\"expectedValue\":\"188.114.96.0/20\"}");
            mvc.perform(post("/api/monitoring/changes/dns/9/0/restore").session(managerOf(5L))).andExpect(status().isOk());
            assertThat(ok.getExpectedValue()).isEqualTo("188.114.96.0/20");
        }

        @Test
        @DisplayName("Sayfa Hızı (inceleme B8): geri yükleme asgari > azami boyut bırakacaksa 400 minPageKb, HİÇBİR ŞEY kaydedilmez")
        void restore_pageSpeedMinAboveMax_isRejected() throws Exception {
            com.sitemonitor.model.PageSpeedMonitor ps = new com.sitemonitor.model.PageSpeedMonitor();
            ps.setId(12L); ps.setUrl("https://ps.example.com/"); ps.setTeamId(5L); ps.setActive(true);
            ps.setMinPageKb(500); ps.setMaxPageKb(4000);
            when(pageSpeedMonitorRepo.findById(12L)).thenReturn(Optional.of(ps));
            // Eski kayıt: asgari boyut yokken azami 300 KB'tı — bugünkü asgari 500 KB ile çelişir.
            stubRestore("PAGESPEED", 12L, "{\"maxPageKb\":300}");

            mvc.perform(post("/api/monitoring/changes/pagespeed/12/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("minPageKb"));
            verify(pageSpeedMonitorRepo, never()).save(any());
            verify(monitorHistory, never()).record(eq("PAGESPEED"), eq(12L), anyString(), any(), eq("RESTORE"), any(), any(), any(), any());
        }

        @Test
        @DisplayName("Sayfa Hızı (inceleme B8): asgari ≤ azami kalan geri yükleme normal yapılır")
        void restore_pageSpeedMinBelowMax_isApplied() throws Exception {
            com.sitemonitor.model.PageSpeedMonitor ps = new com.sitemonitor.model.PageSpeedMonitor();
            ps.setId(12L); ps.setUrl("https://ps.example.com/"); ps.setTeamId(5L); ps.setActive(true);
            ps.setMinPageKb(200); ps.setMaxPageKb(4000);
            when(pageSpeedMonitorRepo.findById(12L)).thenReturn(Optional.of(ps));
            stubRestore("PAGESPEED", 12L, "{\"maxPageKb\":300}");

            mvc.perform(post("/api/monitoring/changes/pagespeed/12/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk());
            assertThat(ps.getMaxPageKb()).isEqualTo(300);
            verify(pageSpeedMonitorRepo).save(ps);
        }

        @Test
        @DisplayName("Maskeli alan geri YAZILMAZ — gerçek sır '***' ile ezilmez, atlandığı bildirilir")
        void restore_neverWritesMaskedValues() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"port\":443,\"expect\":\"***\"}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            live.setExpect("gerçek-imza");
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_masked[0]").value("expect"));

            assertThat(live.getExpect()).isEqualTo("gerçek-imza");
        }

        @Test
        @DisplayName("Takım alanı geri alma ile DEĞİŞMEZ — takım taşımak ayrı bir yetki kararı")
        void restore_neverMovesTeam() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"port\":443,\"teamId\":99}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk());

            assertThat(live.getTeamId()).isEqualTo(5L);
        }

        @Test
        @DisplayName("Yalnız GÖRME yetkisi geri almaya yetmez → 403, kayıt kaydedilmez")
        void restore_requiresManageScope() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"port\":443}")));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(memberOf(5L)))
                    .andExpect(status().isForbidden());

            verify(portMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Ayarlar zaten o andaki gibiyse 400 — boş bir RESTORE satırı üretilmez")
        void restore_noDifference_isRejected() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"bilinmeyenAlan\":1}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(liveMonitor()));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest());

            verify(portMonitorRepo, never()).save(any());
        }

        /** Takım 9 üyesi; takım 5'e verilen paylaşım düzeyleri (kümülatif). */
        private MockHttpSession granteeOf5(String... levels) {
            MockHttpSession s = sessionWithTeam("USER", 9L);
            s.setAttribute("viewTeamIds", List.of(9L));
            s.setAttribute("memberTeamIds", List.of(9L));
            s.setAttribute("manageTeamIds", List.of());
            for (String a : levels) s.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
            return s;
        }

        private MockHttpSession deleteGranteeOf5() {
            return granteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE,
                    SessionScope.ATTR_GRANT_EDIT, SessionScope.ATTR_GRANT_DELETE);
        }

        @Test
        @DisplayName("inceleme 5: paylaşımla geri yükleyen kişi bildirim YÖNLENDİRMESİNİ geri sarmaz — atlanır ve yanıtta söylenir")
        void restore_byGrantee_skipsRoutingFields() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L,
                            "{\"port\":443,\"notifyEmail\":false,\"alertLevel\":\"CRITICAL\",\"notificationGroupId\":44,"
                            + "\"nocNotify\":true,\"nocGroupIds\":\"3\"}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            live.setNotificationGroupId(12L);
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_routing.length()").value(5));

            assertThat(live.getPort()).isEqualTo(443);                  // operasyonel alan döndü
            assertThat(live.getNotifyEmail()).isTrue();                 // yönlendirme dokunulmadı
            assertThat(live.getAlertLevel()).isNull();
            assertThat(live.getNotificationGroupId()).isEqualTo(12L);
            assertThat(live.getNocNotify()).isNotEqualTo(Boolean.TRUE);
            assertThat(live.getNocGroupIds()).isNull();
        }

        @Test
        @DisplayName("inceleme 6: paylaşımla geri yüklemede bildirim alanları AYNIYSA 'atlandı' denmez (durum kaydı her alanı taşır)")
        void restore_byGrantee_sameRouting_noSkippedNotice() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L,
                            "{\"port\":443,\"notifyEmail\":true,\"notifyWebhook\":true,\"alertLevel\":null,"
                            + "\"notificationGroupId\":null,\"nocNotify\":null,\"nocGroupIds\":null}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(liveMonitor()));
            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_routing").doesNotExist());
        }

        @Test
        @DisplayName("inceleme 5: paylaşımla geri yüklemede fark YALNIZ bildirim ayarlarındaysa 403 (\"fark yok\" denmez), kayıt yazılmaz")
        void restore_byGrantee_onlyRoutingDiffers_is403() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"port\":8443,\"alertLevel\":\"CRITICAL\"}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(liveMonitor()));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isForbidden());
            verify(portMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("inceleme 5: kendi kapsamıyla geri yükleyen yönetici bildirim alanlarını da geri sarar (değişmeyen davranış)")
        void restore_byOwner_restoresRoutingToo() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"alertLevel\":\"CRITICAL\"}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_routing").doesNotExist());
            assertThat(live.getAlertLevel()).isEqualTo("CRITICAL");
        }

        @Test
        @DisplayName("2026-10-16: k6 (betikli) izleme de paylaşımla geri yüklenir (öteki türler gibi; 2026-10-12 istisnası kaldırıldı)")
        void restore_scripted_byGrantee_restores() throws Exception {
            com.sitemonitor.model.ScriptedMonitor live = new com.sitemonitor.model.ScriptedMonitor();
            live.setId(4L); live.setName("canli"); live.setTeamId(5L);
            when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(live));
            when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
            com.sitemonitor.model.MonitorChangeLog r = snapRow(5L, "{\"name\":\"eski\"}");
            r.setResourceKind("SCRIPTED"); r.setResourceId(4L); r.setSeq(1);
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("SCRIPTED", 4L, 1)).thenReturn(Optional.of(r));

            com.sitemonitor.model.AlertEvent open = new com.sitemonitor.model.AlertEvent();
            open.setDomain("canli"); open.setAlertType(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL);
            open.setTeamId(5L);
            open.setContextJson("{\"monitor_id\":4}");   // bu izlemenin açtığı alarm (sahiplik süzgecinden geçer)
            when(alertEventRepo.findOpenAlerts(eq("canli"), eq(com.sitemonitor.service.EscalationService.TYPE_SCRIPTED_FAIL)))
                    .thenReturn(List.of(open));

            mvc.perform(post("/api/monitoring/changes/scripted/4/1/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isOk());
            assertThat(live.getName()).isEqualTo("eski");
            // Alarm anahtarı ad: açık alarm yeni (geri yüklenen) ada taşınır — "hayalet" alarm kalmaz (inceleme 2026-10-16)
            verify(alertEventRepo).save(org.mockito.ArgumentMatchers.argThat(
                    (com.sitemonitor.model.AlertEvent a) -> "eski".equals(a.getDomain())));
        }

        @Test
        @DisplayName("inceleme 2026-10-16: duraklatılmış k6 geri yüklemeyle açılırsa anomali kapatma sebebi düşer (güncellemeyle aynı)")
        void restore_scripted_reactivation_clearsAnomalyReason() throws Exception {
            com.sitemonitor.model.ScriptedMonitor live = new com.sitemonitor.model.ScriptedMonitor();
            live.setId(4L); live.setName("canli"); live.setTeamId(5L); live.setActive(false);
            live.setDisabledReason("Anomali: art arda zaman aşımı"); live.setDisabledAt("2026-10-15T10:00:00");
            when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(live));
            when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
            com.sitemonitor.model.MonitorChangeLog r = snapRow(5L, "{\"active\":true}");
            r.setResourceKind("SCRIPTED"); r.setResourceId(4L); r.setSeq(1);
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("SCRIPTED", 4L, 1)).thenReturn(Optional.of(r));

            mvc.perform(post("/api/monitoring/changes/scripted/4/1/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isOk());
            assertThat(live.getActive()).isTrue();
            assertThat(live.getDisabledReason()).isNull();
            assertThat(live.getDisabledAt()).isNull();
        }

        @Test
        @DisplayName("2026-10-16: k6 geri yüklemesi takımdaki başka izlemenin adını alamaz (güncellemeyle aynı tekillik kuralı)")
        void restore_scripted_duplicateName_isRejected() throws Exception {
            com.sitemonitor.model.ScriptedMonitor live = new com.sitemonitor.model.ScriptedMonitor();
            live.setId(4L); live.setName("canli"); live.setTeamId(5L);
            when(scriptedMonitorRepo.findById(4L)).thenReturn(Optional.of(live));
            when(scriptedMonitorRepo.existsDuplicate("eski", 5L, 4L)).thenReturn(true);
            com.sitemonitor.model.MonitorChangeLog r = snapRow(5L, "{\"name\":\"eski\"}");
            r.setResourceKind("SCRIPTED"); r.setResourceId(4L); r.setSeq(1);
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("SCRIPTED", 4L, 1)).thenReturn(Optional.of(r));

            mvc.perform(post("/api/monitoring/changes/scripted/4/1/restore").session(deleteGranteeOf5()))
                    .andExpect(status().isBadRequest());
            verify(scriptedMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Snapshot'sız olay geri alınamaz (liste yanıtından gelen satır gibi)")
        void restore_withoutSnapshot_isRejected() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, null)));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("Geri alınamayan tür (bakım penceresi) açıkça reddedilir")
        void restore_unsupportedKind_isRejected() throws Exception {
            var r = snapRow(5L, "{\"name\":\"gece bakımı\"}");
            r.setResourceKind("MAINTENANCE");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("MAINTENANCE", 7L, 0))
                    .thenReturn(Optional.of(r));

            mvc.perform(post("/api/monitoring/changes/maintenance/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("Snapshot GÜNCEL durumun aynısıysa reddedilir: boş RESTORE satırı üretilmez")
        void restore_identicalSnapshot_isRejected() throws Exception {
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            // Canlı kayıtla birebir aynı degerler: applySnapshot yazar ama FARK yoktur.
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L,
                            "{\"name\":\"Ödeme portu\",\"port\":8443,\"active\":false,\"intervalSeconds\":60}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isBadRequest());

            verify(portMonitorRepo, never()).save(any());
            verify(monitorHistory, never()).record(anyString(), anyLong(), any(), any(),
                    eq("RESTORE"), any(), any(), any(), any());
        }

        @Test
        @DisplayName("Geri alma kaydın SON DEĞİŞTİREN künyesini de günceller")
        void restore_stampsUpdatedIdentity() throws Exception {
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"port\":443}")));
            com.sitemonitor.model.PortMonitor live = liveMonitor();
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(live));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk());

            verify(monitorHistory).stampUpdated(eq(live), any());
            assertThat(live.getUpdatedAt()).isNotNull();
        }

        @Test
        @DisplayName("Yanıttaki alan listesi GERÇEKTEN değişenleri sayar, yazılanları değil")
        void restore_reportsOnlyChangedFields() throws Exception {
            // name zaten aynı, yalnız port farklı → yanıt tek alan bildirmeli.
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("PORT", 7L, 0))
                    .thenReturn(Optional.of(snapRow(5L, "{\"name\":\"Ödeme portu\",\"port\":443}")));
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(liveMonitor()));

            mvc.perform(post("/api/monitoring/changes/port/7/0/restore").session(managerOf(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.fields.length()").value(1))
                    .andExpect(jsonPath("$.data.fields[0]").value("port"));
        }

        // ── Activity akışına düşen CONFIG_CHANGED (K9) ──────────────────────
        //
        // Bu bağ HİÇ test edilmemişti ve sessizce ölü kalabilirdi: noteConfigChanged, geçmiş
        // satırının DÖNÜŞ değerine bakıyor; @WebMvcTest'te monitorHistory bir mock olduğu için
        // varsayılan null döner ve olay hiç üretilmez. Yani "update testleri geçiyor" demek
        // bu kablonun çalıştığı anlamına GELMİYORDU.

        private com.sitemonitor.model.MonitorChangeLog changeRow(String changesJson) {
            com.sitemonitor.model.MonitorChangeLog r = row(5L);
            r.setEventType("UPDATE");
            r.setChanges(changesJson);
            return r;
        }

        private com.sitemonitor.model.PortMonitor livePort() {
            com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
            m.setId(7L); m.setName("Ödeme portu"); m.setHost("odeme.local"); m.setPort(8443);
            m.setTeamId(5L); m.setActive(true); m.setIntervalSeconds(300);
            return m;
        }

        @Test
        @DisplayName("Güncelleme Activity akışına CONFIG_CHANGED düşer, özetinde DEĞİŞEN ALANLAR olur")
        void update_emitsConfigChangedWithFieldSummary() throws Exception {
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(livePort()));
            when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                    .thenAnswer(a -> a.getArgument(0));
            when(monitorHistory.record(eq("PORT"), eq(7L), any(), any(), eq("UPDATE"),
                    any(), any(), any(), any()))
                    .thenReturn(changeRow("{\"intervalSeconds\":{\"from\":300,\"to\":60},"
                            + "\"timeoutMs\":{\"from\":5000,\"to\":9000}}"));

            mvc.perform(put("/api/monitoring/port/7").session(managerOf(5L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"intervalSeconds\":60,\"timeoutMs\":9000}"))
                    .andExpect(status().isOk());

            // 2026-11-05 (aktivite zenginleştirmesi C): satır değişiklik kaydının seq'ini + farkı taşır (PAUSED / RESUMED kararı
            // ActivityLogService.recordConfigChange'te — ActivityLogServiceEnrichmentTest)
            verify(activityLog).recordConfigChange(eq("PORT"), eq(7L), anyString(), anyString(),
                    eq(5L), any(), eq("intervalSeconds, timeoutMs"), any(),
                    eq("{\"intervalSeconds\":{\"from\":300,\"to\":60},\"timeoutMs\":{\"from\":5000,\"to\":9000}}"));
        }

        @Test
        @DisplayName("Elle 'Şimdi kontrol et' (port) akışa MANUAL_CHECK + oturumdaki kullanıcı + kontrol satırı bağı yazar")
        void trigger_writesManualCheckActivityWithUser() throws Exception {
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(livePort()));
            when(portChecker.check(any(com.sitemonitor.model.PortMonitor.class)))
                    .thenReturn(new java.util.HashMap<>(java.util.Map.of("open", true, "response_ms", 12)));
            when(portCheckRepo.save(any(com.sitemonitor.model.PortCheck.class))).thenAnswer(a -> {
                com.sitemonitor.model.PortCheck c = a.getArgument(0);
                c.setId(901L);
                return c;
            });

            mvc.perform(post("/api/monitoring/port/7/check").session(managerOf(5L)))
                    .andExpect(status().isOk());

            org.mockito.ArgumentCaptor<com.sitemonitor.service.ActivityLogService.Refs> refs =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.ActivityLogService.Refs.class);
            verify(activityLog).recordCheck(eq("PORT"), eq(7L), eq("Ödeme portu"), eq("odeme.local:8443"), eq(5L), eq(true),
                    eq("u"), any(), refs.capture());
            org.assertj.core.api.Assertions.assertThat(refs.getValue().checkId()).isEqualTo(901L);
        }

        @Test
        @DisplayName("Hiçbir alan değişmediyse CONFIG_CHANGED üretilmez (akış gürültüyle dolmasın)")
        void update_noChange_emitsNoActivity() throws Exception {
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(livePort()));
            when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                    .thenAnswer(a -> a.getArgument(0));
            // Geçmiş servisi "değişiklik yok" dediğinde null döner — sözleşmesi bu.
            when(monitorHistory.record(anyString(), anyLong(), any(), any(), eq("UPDATE"),
                    any(), any(), any(), any())).thenReturn(null);

            mvc.perform(put("/api/monitoring/port/7").session(managerOf(5L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"intervalSeconds\":300}"))
                    .andExpect(status().isOk());

            verify(activityLog, never()).recordConfigChange(anyString(), anyLong(), any(), any(),
                    any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("Diff BOŞ gelirse de olay üretilmez (satır var ama alan yok)")
        void update_emptyDiff_emitsNoActivity() throws Exception {
            when(portMonitorRepo.findById(7L)).thenReturn(Optional.of(livePort()));
            when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                    .thenAnswer(a -> a.getArgument(0));
            when(monitorHistory.record(anyString(), anyLong(), any(), any(), eq("UPDATE"),
                    any(), any(), any(), any())).thenReturn(changeRow(null));

            mvc.perform(put("/api/monitoring/port/7").session(managerOf(5L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"intervalSeconds\":60}"))
                    .andExpect(status().isOk());

            verify(activityLog, never()).recordConfigChange(anyString(), anyLong(), any(), any(),
                    any(), any(), any(), any(), any());
        }
    }

    // ── Sayfa Hızı ─────────────────────────────────────────────────────────────

    private static com.sitemonitor.model.PageSpeedMonitor psMon(Long id, String url, Long teamId) {
        com.sitemonitor.model.PageSpeedMonitor m = new com.sitemonitor.model.PageSpeedMonitor();
        m.setId(id); m.setName(url); m.setUrl(url); m.setTeamId(teamId); m.setActive(true);
        return m;
    }

    @Test
    @DisplayName("IDOR: GET /pagespeed yalnız görüntülenebilir takımın izlemesini döndürür")
    void listPageSpeed_scopesToViewableTeams() throws Exception {
        when(pageSpeedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(pageSpeedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(
                psMon(1L, "https://a.com", 1L), psMon(2L, "https://b.com", 2L)));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/pagespeed").session(s))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].url").value("https://a.com"));
    }

    @Test
    @DisplayName("IDOR: başka takımın serisi ve kaynak kırılımı 403")
    void pageSpeedReads_foreignTeam_forbidden() throws Exception {
        when(pageSpeedMonitorRepo.findById(9L)).thenReturn(Optional.of(psMon(9L, "https://x.com", 2L)));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(get("/api/monitoring/pagespeed/9/response-series").session(s))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/pagespeed/9/resources").session(s))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("SIR: parola API'den ASLA dönmez — yalnız 'kayıtlı mı' bayrağı görünür")
    void pageSpeedResponseNeverLeaksPassword() throws Exception {
        var m = psMon(1L, "https://x.com", 1L);
        m.setBasicAuthUser("kadir");
        m.setBasicAuthPassEnc("SIFRELI-DEGER");
        m.setCustomHeadersEnc("SIFRELI-BASLIKLAR");
        when(pageSpeedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(pageSpeedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        when(secretCipher.decrypt("SIFRELI-BASLIKLAR")).thenReturn("X-Api-Key: cok-gizli-jeton");

        String body = mvc.perform(get("/api/monitoring/pagespeed").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].has_basic_auth_pass").value(true))
                .andExpect(jsonPath("$.data[0].has_custom_headers").value(true))
                // Admin başlık ADLARINI görür — DEĞERLERİNİ değil.
                .andExpect(jsonPath("$.data[0].custom_header_names[0]").value("X-Api-Key"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("SIFRELI-DEGER");
        assertThat(body).doesNotContain("cok-gizli-jeton");
        assertThat(body).doesNotContain("basic_auth_pass_enc");
    }

    @Test
    @DisplayName("KAPASITE: /pagespeed/test ust uste cagrilamaz (ayni oturumda ikinci istek 429)")
    void pageSpeedTest_hasPerSessionCooldown() throws Exception {
        // Kayitli olcumun cooldown'u vardi ama bu ucun YOKTU — oysa AYNI isi yapiyor: ana sayfa +
        // yuzlerce alt kaynak GET'i, GOVDELER dahil (kardes /page/test yalniz HEAD attigi icin ucuz,
        // bu degil). Tek pod 100 eszamanli kullaniciya hizmet ediyor; "Simdi Dene"ye ust uste basmak
        // istek thread'lerini ve bant genisligini tuketebiliyordu.
        // appSettings @MockitoBean → getInt varsayilan 0 doner (fallback DEGIL); acikca kur.
        when(appSettings.getInt(eq("site.monitor.pagespeed.test-cooldown-seconds"), anyInt())).thenReturn(10);
        when(pageSpeedChecker.test(any())).thenReturn(new com.sitemonitor.service.PageSpeedCheckerService.Result(
                "OK", 200, 40L, 90L, 300L, 20000L, 3, 0, false, false,
                java.util.List.of(), null, java.util.List.of()));
        var s = session("ADMIN");

        mvc.perform(post("/api/monitoring/pagespeed/test").session(s)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://x.com\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/monitoring/pagespeed/test").session(s)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://x.com\"}"))
                .andExpect(status().is(429));

        // ASIL KANIT: ikinci istek olcumu HIC baslatmadi.
        verify(pageSpeedChecker, org.mockito.Mockito.times(1)).test(any());
    }

    @Test
    @DisplayName("SIR: BOŞ parola gönderimi mevcut şifreli değeri KORUR (her kayıt parolayı silmesin)")
    void blankPasswordKeepsExistingSecret() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setBasicAuthUser("kadir");
        existing.setBasicAuthPassEnc("ESKI-SIFRELI");
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"yeni ad\",\"basicAuthUser\":\"kadir\",\"basicAuthPass\":\"\"}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getBasicAuthPassEnc()).isEqualTo("ESKI-SIFRELI");
    }

    @Test
    @DisplayName("SIR: kullanıcı adı temizlenirse parola da düşer (yetim şifreli değer kalmaz)")
    void clearingUserAlsoClearsPassword() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setBasicAuthUser("kadir");
        existing.setBasicAuthPassEnc("ESKI-SIFRELI");
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"basicAuthUser\":\"\"}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getBasicAuthPassEnc()).isNull();
    }

    @Test
    @DisplayName("YETKİ: admin OLMAYAN kullanıcının gönderdiği özel başlık YOK SAYILIR (mevcut değer korunur)")
    void customHeadersAreAdminOnlyAndNonAdminEditIsIgnored() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setCustomHeadersEnc("ADMIN-IN-KOYDUGU");
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        MockHttpSession s = session("USER");
        s.setAttribute("teamId", 1L);
        s.setAttribute("viewTeamIds", java.util.List.of(1L));

        mvc.perform(put("/api/monitoring/pagespeed/5").session(s)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"customHeaders\":\"X-Evil: 1\"}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        // Ne yazıldı ne silindi: takım kullanıcısı formu kaydettiğinde admin'in ayarı olduğu gibi kalır.
        assertThat(cap.getValue().getCustomHeadersEnc()).isEqualTo("ADMIN-IN-KOYDUGU");
    }

    @Test
    @DisplayName("Aralık TABANI sunucuda uygulanır — form atlansa da 60 sn kaydedilemez")
    void intervalFloorIsEnforcedServerSide() throws Exception {
        when(pageSpeedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PageSpeedMonitor m = i.getArgument(0); m.setId(1L); return m; });

        mvc.perform(post("/api/monitoring/pagespeed").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.com\",\"teamId\":1,\"intervalSeconds\":60}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.interval_seconds")
                        .value(com.sitemonitor.model.PageSpeedMonitor.MIN_INTERVAL_SECONDS));
    }

    @Test
    @DisplayName("Eşik AÇIKÇA null gönderilirse kaldırılır; alan hiç gelmezse dokunulmaz")
    void thresholdsCanBeClearedButAreNotTouchedWhenAbsent() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setMaxLoadMs(3000);
        existing.setMaxTtfbMs(500);
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"maxLoadMs\":null}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getMaxLoadMs()).isNull();       // açıkça temizlendi
        assertThat(cap.getValue().getMaxTtfbMs()).isEqualTo(500); // gönderilmedi → korundu
    }

    @Test
    @DisplayName("Şemasız URL normalize edilir; host'suz URL 400 döner")
    void urlIsNormalisedAndValidated() throws Exception {
        when(pageSpeedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PageSpeedMonitor m = i.getArgument(0); m.setId(1L); return m; });

        mvc.perform(post("/api/monitoring/pagespeed").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"www.x.com\",\"teamId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://www.x.com"));

        mvc.perform(post("/api/monitoring/pagespeed").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"://\",\"teamId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Manuel ölçüm cooldown'ı: ikinci tetik 429")
    void triggerPageSpeed_cooldownReturns429() throws Exception {
        when(appSettings.getInt(eq("site.monitor.pagespeed.manual-cooldown-seconds"), anyInt())).thenReturn(30);
        when(pageSpeedMonitorRepo.findById(3L)).thenReturn(Optional.of(psMon(3L, "https://x.com", 1L)));
        MockHttpSession s = session("ADMIN");

        mvc.perform(post("/api/monitoring/pagespeed/3/check").session(s)).andExpect(status().isOk());
        mvc.perform(post("/api/monitoring/pagespeed/3/check").session(s)).andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("Kaynak kırılımı BAŞKA izlemenin checkId'siyle sızdırılamaz")
    void resourcesCannotLeakAcrossMonitorsViaCheckId() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        var foreign = new com.sitemonitor.model.PageSpeedResource();
        foreign.setMonitorId(99L);           // BAŞKA izlemenin satırı
        foreign.setUrl("https://gizli/x.js");
        // Sorgu izleme kimliğiyle sınırlı (2026-11-14) — yine de dönen bir satır başka izlemeninse elenir (savunma).
        when(pageSpeedResourceRepo.checkPage(eq(1L), eq(77L), anyBoolean(), any(), anyInt(), anyBoolean(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(foreign)));
        when(pageSpeedResourceRepo.breachSnapshots(eq(1L), anyInt())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/pagespeed/1/resources?checkId=77").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resources.length()").value(0));
    }

    // ── Sayfa Hızı 2. sürüm (2026-11-15): şelale ────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PS2: şelale — son ölçüm, ana HTML fazları + başlangıç anına göre kaynaklar; has_start; başka izlemenin satırı / ölçümü elenir")
    void pageSpeedWaterfall_latestWithPhases() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        when(pageSpeedResourceRepo.latestCheckId(1L)).thenReturn(77L);
        var r1 = new com.sitemonitor.model.PageSpeedResource();
        r1.setMonitorId(1L); r1.setCheckId(77L); r1.setUrl("https://a.com/app.css"); r1.setType("CSS"); r1.setBytes(900L);
        r1.setDurationMs(120); r1.setStartMs(410); r1.setStatusCode(200);
        var foreign = new com.sitemonitor.model.PageSpeedResource();
        foreign.setMonitorId(99L); foreign.setCheckId(77L); foreign.setUrl("https://gizli/x.js"); foreign.setStartMs(1);
        when(pageSpeedResourceRepo.waterfall(eq(1L), eq(77L), anyInt())).thenReturn(List.of(r1, foreign));
        when(pageSpeedResourceRepo.countByMonitorIdAndCheckId(1L, 77L)).thenReturn(2L);
        var c = new com.sitemonitor.model.PageSpeedCheck();
        c.setMonitorId(1L); c.setCheckedAt("2026-11-15T03:00:00"); c.setTtfbMs(180); c.setHtmlMs(390); c.setDnsMs(12);
        c.setConnectMs(20); c.setTlsMs(40); c.setServerMs(150); c.setRequestCount(2);
        c.setCapped(true); c.setBytesTruncated(false); c.setTimeTruncated(false);
        when(pageSpeedCheckRepo.findById(77L)).thenReturn(Optional.of(c));
        // İhlal anları şelale yanıtında (inceleme 2026-11-17): sekme ağır kaynak listesi ucunu ayrıca çağırmaz
        java.util.List<Object[]> breachRows = new java.util.ArrayList<>();
        breachRows.add(new Object[]{55L, "2026-11-14T08:00:00"});
        when(pageSpeedResourceRepo.breachSnapshots(1L, 20)).thenReturn(breachRows);

        mvc.perform(get("/api/monitoring/pagespeed/1/waterfall").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.breaches.length()").value(1))
                .andExpect(jsonPath("$.data.breaches[0].check_id").value(55))
                .andExpect(jsonPath("$.data.breaches[0].checked_at").value("2026-11-14T08:00:00"))
                .andExpect(jsonPath("$.data.check_id").value(77))
                .andExpect(jsonPath("$.data.check.html_ms").value(390))
                .andExpect(jsonPath("$.data.check.tls_ms").value(40))
                // üç alt sınır bayrağı da gider (kaynak tavanı ölçümü kısmi yapar — inceleme 2026-11-15)
                .andExpect(jsonPath("$.data.check.capped").value(true))
                .andExpect(jsonPath("$.data.check.bytes_truncated").value(false))
                .andExpect(jsonPath("$.data.check.time_truncated").value(false))
                .andExpect(jsonPath("$.data.resources.length()").value(1))
                .andExpect(jsonPath("$.data.resources[0].start_ms").value(410))
                .andExpect(jsonPath("$.data.resources[0].duration_ms").value(120))
                .andExpect(jsonPath("$.data.has_start").value(true))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.total").value(2));
        verify(pageSpeedResourceRepo).waterfall(1L, 77L, MonitoringController.PAGESPEED_WATERFALL_MAX + 1);
        verify(pageSpeedResourceRepo, never()).latestFacets(anyLong());   // kaynak listesinin ağır sorguları koşmaz

        // Başka izlemenin ölçüm satırı fazları sızdırmaz
        var c2 = new com.sitemonitor.model.PageSpeedCheck();
        c2.setMonitorId(99L);
        when(pageSpeedCheckRepo.findById(55L)).thenReturn(Optional.of(c2));
        when(pageSpeedResourceRepo.waterfall(eq(1L), eq(55L), anyInt())).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/pagespeed/1/waterfall?checkId=55").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.check").doesNotExist())
                .andExpect(jsonPath("$.data.has_start").value(false));
    }

    @Test
    @DisplayName("PS2: şelale — kırılım yoksa boş yanıt (hata değil); eski satırlar (start_ms yok) has_start false; görünmeyen izleme 403/404")
    void pageSpeedWaterfall_emptyOldAndScope() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        when(pageSpeedResourceRepo.latestCheckId(1L)).thenReturn(null);
        mvc.perform(get("/api/monitoring/pagespeed/1/waterfall").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.check_id").doesNotExist())
                .andExpect(jsonPath("$.data.resources.length()").value(0))
                .andExpect(jsonPath("$.data.has_start").value(false));

        var old = new com.sitemonitor.model.PageSpeedResource();
        old.setMonitorId(1L); old.setCheckId(70L); old.setUrl("https://a.com/x.js");
        when(pageSpeedResourceRepo.waterfall(eq(1L), eq(70L), anyInt())).thenReturn(List.of(old));
        when(pageSpeedCheckRepo.findById(70L)).thenReturn(Optional.empty());
        mvc.perform(get("/api/monitoring/pagespeed/1/waterfall?checkId=70").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resources.length()").value(1))
                .andExpect(jsonPath("$.data.has_start").value(false));

        mvc.perform(get("/api/monitoring/pagespeed/404/waterfall").session(session("ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("PS2: şelale — BAŞKA izlemenin ölçüm kimliği (checkId) hiçbir şey sızdırmaz: faz yok, kaynak yok, sayım bu izlemeyle sınırlı")
    void pageSpeedWaterfall_foreignCheckId_noCheckLeak() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        // 55 = izleme 99'un ölçümü; depo yanlışlıkla başka izlemenin satırını döndürse bile yanıt onu süzer
        var foreignCheck = new com.sitemonitor.model.PageSpeedCheck();
        foreignCheck.setMonitorId(99L);
        foreignCheck.setCheckedAt("2026-11-15T09:09:09");
        foreignCheck.setHtmlMs(4321);
        foreignCheck.setTtfbMs(8765);
        when(pageSpeedCheckRepo.findById(55L)).thenReturn(Optional.of(foreignCheck));
        var foreignRow = new com.sitemonitor.model.PageSpeedResource();
        foreignRow.setMonitorId(99L); foreignRow.setCheckId(55L); foreignRow.setUrl("https://gizli.example/secret.js");
        foreignRow.setStartMs(5);
        when(pageSpeedResourceRepo.waterfall(eq(1L), eq(55L), anyInt())).thenReturn(List.of(foreignRow));
        when(pageSpeedResourceRepo.countByMonitorIdAndCheckId(1L, 55L)).thenReturn(0L);

        String body = mvc.perform(get("/api/monitoring/pagespeed/1/waterfall?checkId=55").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.check").doesNotExist())
                .andExpect(jsonPath("$.data.resources.length()").value(0))
                .andExpect(jsonPath("$.data.total").value(0))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("gizli.example").doesNotContain("2026-11-15T09:09:09")
                .doesNotContain("4321").doesNotContain("8765");
        // Sorgular bu izlemeyle sınırlı (SQL düzeyinde monitor_id = 1)
        verify(pageSpeedResourceRepo).waterfall(1L, 55L, MonitoringController.PAGESPEED_WATERFALL_MAX + 1);
        verify(pageSpeedResourceRepo).countByMonitorIdAndCheckId(1L, 55L);
    }

    // ── Sayfa Hızı zenginleştirme 1. sürüm (2026-11-14) ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PSR1: kaynak listesi sunucuda sayfalanır + süzülür; sayaçlar ve süzgeçli toplam döner")
    void pageSpeedResources_pagesAndFilters() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        var r = new com.sitemonitor.model.PageSpeedResource();
        r.setMonitorId(1L); r.setUrl("https://cdn.x/app.js"); r.setType("JS"); r.setBytes(4000L);
        r.setStatusCode(404); r.setThirdParty(true);
        when(pageSpeedResourceRepo.latestPage(eq(1L), anyBoolean(), any(), anyInt(), anyBoolean(), any()))
                .thenAnswer(i -> new org.springframework.data.domain.PageImpl<>(List.of(r), i.getArgument(5), 12));
        when(pageSpeedResourceRepo.countByMonitorIdAndKeepReason(1L, "LATEST")).thenReturn(120L);
        when(pageSpeedResourceRepo.latestFacets(1L)).thenReturn(List.<Object[]>of(
                new Object[]{"JS", true, 1, 3L}, new Object[]{"IMG", false, 0, 5L}, new Object[]{"FAVICON", false, 1, 1L}));
        when(pageSpeedResourceRepo.breachSnapshots(eq(1L), anyInt())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/pagespeed/1/resources?page=1&size=5&type=js&party=third&failed=true")
                        .session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resources[0].url").value("https://cdn.x/app.js"))
                .andExpect(jsonPath("$.data.resources[0].failed").value(true))
                .andExpect(jsonPath("$.data.total").value(120))
                .andExpect(jsonPath("$.data.filtered_total").value(12))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.size").value(5))
                .andExpect(jsonPath("$.data.facets.type.js").value(3))
                .andExpect(jsonPath("$.data.facets.type.img").value(6))
                .andExpect(jsonPath("$.data.facets.party.third").value(3))
                .andExpect(jsonPath("$.data.facets.party.first").value(6))
                .andExpect(jsonPath("$.data.facets.failed").value(4));

        verify(pageSpeedResourceRepo).latestPage(eq(1L), eq(false), eq(List.of("JS")), eq(2), eq(true),
                eq(org.springframework.data.domain.PageRequest.of(1, 5)));

        // Eski istemci (page yok, limit=50) → ilk sayfa 50 satır; tavan 200
        mvc.perform(get("/api/monitoring/pagespeed/1/resources?size=5000").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.size").value(200));
    }

    @Test
    @DisplayName("PSR1: kaynak CSV'si TÜM satırları akıtır, formül nötr, alınamadı + kesildi sütunu taşır")
    void pageSpeedResources_csvExport() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        var a = new com.sitemonitor.model.PageSpeedResource();
        a.setMonitorId(1L); a.setUrl("=cmd|' /C calc'!A0"); a.setType("JS"); a.setBytes(10L); a.setStatusCode(200);
        a.setTruncated(true);
        var b = new com.sitemonitor.model.PageSpeedResource();
        b.setMonitorId(1L); b.setUrl("https://a.com/b.css"); b.setType("CSS"); b.setBytes(5L);
        when(pageSpeedResourceRepo.checkPage(eq(1L), eq(9L), anyBoolean(), any(), anyInt(), anyBoolean(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(a, b)));

        String body = mvc.perform(get("/api/monitoring/pagespeed/1/resources/export?checkId=9").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("pagespeed-resources-1-9.csv")))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).contains("url,type,bytes,truncated,duration_ms,http_status,third_party,failed,checked_at");
        assertThat(body).doesNotContain("\n=cmd");          // formül hücresi kaçışlı
        assertThat(body).contains("'=cmd");
        assertThat(body).contains("https://a.com/b.css,CSS,5,false,,,false,true");
    }

    @Test
    @DisplayName("PSR1: kaynak CSV'si başka takımın izlemesinde 403")
    void pageSpeedResourcesCsv_foreignTeam_forbidden() throws Exception {
        when(pageSpeedMonitorRepo.findById(9L)).thenReturn(Optional.of(psMon(9L, "https://x.com", 2L)));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));
        mvc.perform(get("/api/monitoring/pagespeed/9/resources/export").session(s)).andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/pagespeed/9/type-series").session(s)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("PSR1: tür kırılımı serisi kovalanır; kırılımı olmayan kova null (boşluk), 0 değil")
    void pageSpeedTypeSeries_gapsAreNull() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        // yeniden eskiye: [checkedAt, html, js, css, img, font, other]
        when(pageSpeedCheckRepo.typeSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(List.<Object[]>of(
                new Object[]{"2026-11-12T10:00:00", null, null, null, null, null, null},
                new Object[]{"2026-11-11T11:00:00", 300L, 3000L, 100L, 5000L, 0L, 10L},
                new Object[]{"2026-11-11T10:00:00", 100L, 1000L, 100L, 3000L, 0L, 10L}));

        mvc.perform(get("/api/monitoring/pagespeed/1/type-series?from=2026-10-01T00:00:00&to=2026-11-14T00:00:00")
                        .session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.points.length()").value(2))
                .andExpect(jsonPath("$.data.points[0].ts").value("2026-11-11T00:00:00"))
                .andExpect(jsonPath("$.data.points[0].js").value(2000))
                .andExpect(jsonPath("$.data.points[0].img").value(4000))
                .andExpect(jsonPath("$.data.points[0].n").value(2))
                .andExpect(jsonPath("$.data.points[1].ts").value("2026-11-12T00:00:00"))
                .andExpect(jsonPath("$.data.points[1].js").doesNotExist())
                .andExpect(jsonPath("$.data.points[1].n").value(0));
    }

    @Test
    @DisplayName("PSR1: tür bütçeleri + asgari boyut — biçim / aralık / asgari > azami 400 alan hatası, kayıt yok")
    void pageSpeedBudgets_validation() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setMaxPageKb(1000);
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        for (String bad : new String[]{"{\"maxJsKb\":-1}", "{\"maxImgKb\":\"abc\"}", "{\"maxFontKb\":1.5}",
                "{\"maxThirdPartyKb\":20000000}"}) {
            String field = bad.substring(2, bad.indexOf('"', 2));
            mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value(field));
        }
        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"minPageKb\":2000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("minPageKb"));
        verify(pageSpeedMonitorRepo, org.mockito.Mockito.never()).save(any());

        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"maxJsKb\":300,\"maxImgKb\":800,\"maxFontKb\":120,\"maxThirdPartyKb\":400,\"minPageKb\":50}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.max_js_kb").value(300))
                .andExpect(jsonPath("$.data.min_page_kb").value(50));
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getMaxImgKb()).isEqualTo(800);
        assertThat(cap.getValue().getMaxFontKb()).isEqualTo(120);
        assertThat(cap.getValue().getMaxThirdPartyKb()).isEqualTo(400);
    }

    @Test
    @DisplayName("PSR1: kayıtlı (eski) tutarsız değer değişmedikçe yeniden denetlenmez; açık null bütçeyi kaldırır")
    void pageSpeedBudgets_unchangedNotRevalidated() throws Exception {
        var existing = psMon(5L, "https://x.com", 1L);
        existing.setMaxPageKb(100);
        existing.setMinPageKb(500);          // elle bozulmuş eski kayıt
        existing.setMaxJsKb(300);
        when(pageSpeedMonitorRepo.findById(5L)).thenReturn(Optional.of(existing));
        when(pageSpeedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/pagespeed/5").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"yeni\",\"minPageKb\":500,\"maxJsKb\":null}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PageSpeedMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PageSpeedMonitor.class);
        verify(pageSpeedMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getMaxJsKb()).isNull();
        assertThat(cap.getValue().getMinPageKb()).isEqualTo(500);
    }

    @Test
    @DisplayName("PSR1: liste satırı süre tavanı, faz kırılımı, atlanan tembel kaynak ve tür kırılımını taşır (eski satır null)")
    void pageSpeedList_carriesHiddenValuesAndBreakdown() throws Exception {
        var m = psMon(1L, "https://a.com", 1L);
        m.setMaxJsKb(250);
        var c = new com.sitemonitor.model.PageSpeedCheck();
        c.setMonitorId(1L); c.setCheckedAt("2026-11-14T10:00:00"); c.setOk(true);
        c.setTimeTruncated(true); c.setDnsMs(12); c.setConnectMs(30); c.setTlsMs(40); c.setServerMs(200);
        c.setSkippedLazy(4); c.setJsBytes(300_000L); c.setJsCount(12); c.setThirdPartyBytes(90_000L);
        c.setBreachedMetrics("JS"); c.setBreachDetail("JS 293 KB > 250 KB");
        var old = new com.sitemonitor.model.PageSpeedCheck();
        old.setMonitorId(2L); old.setCheckedAt("2026-11-14T10:00:00"); old.setOk(true);
        when(pageSpeedCheckRepo.findLatestPerMonitor()).thenReturn(List.of(c, old));
        when(pageSpeedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m, psMon(2L, "https://b.com", 1L)));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/pagespeed").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].max_js_kb").value(250))
                .andExpect(jsonPath("$.data[0].time_truncated").value(true))
                .andExpect(jsonPath("$.data[0].dns_ms").value(12))
                .andExpect(jsonPath("$.data[0].server_ms").value(200))
                .andExpect(jsonPath("$.data[0].skipped_lazy").value(4))
                .andExpect(jsonPath("$.data[0].js_bytes").value(300000))
                .andExpect(jsonPath("$.data[0].js_count").value(12))
                .andExpect(jsonPath("$.data[0].status").value("SLOW"))
                .andExpect(jsonPath("$.data[0].breach_detail").value("JS 293 KB > 250 KB"))
                .andExpect(jsonPath("$.data[1].time_truncated").doesNotExist())
                .andExpect(jsonPath("$.data[1].js_bytes").doesNotExist());
    }

    @Test
    @DisplayName("Seri metriği seçilebilir: ?metric=ttfb TTFB kolonunu çizer, varsayılan yükleme süresi")
    void seriesMetricSelectsTheProjectedColumn() throws Exception {
        when(pageSpeedMonitorRepo.findById(1L)).thenReturn(Optional.of(psMon(1L, "https://a.com", 1L)));
        // [checkedAt, responseMs, ttfbMs, totalBytes, requestCount, ok]
        when(pageSpeedCheckRepo.seriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(
                // List.<Object[]>of: tek dizi argümanı varargs sanılıp List<Object> çıkarımına düşer.
                List.<Object[]>of(new Object[]{ "2026-08-23T10:00:00", 900, 120, 4096L, 30, true }));

        mvc.perform(get("/api/monitoring/pagespeed/1/response-series?days=7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.metric").value("load"))
                .andExpect(jsonPath("$.data.series[0].avg").value(900));

        mvc.perform(get("/api/monitoring/pagespeed/1/response-series?days=7&metric=ttfb").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.metric").value("ttfb"))
                .andExpect(jsonPath("$.data.series[0].avg").value(120));

        mvc.perform(get("/api/monitoring/pagespeed/1/response-series?days=7&metric=requests").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.series[0].avg").value(30));
    }

    // -- B3: DNS/Domain'de dogrulama-kurtarma + kanal bayraklari -------------
    // Bu iki turde confirm/recovery alanlari HIC yoktu (tek anlik hata dogrudan alarm aciyordu)
    // ve createDns kanal bayraklarini HIC okumuyordu -- "Kopyala" ile e-posta KAPALI bir izlemenin
    // kopyasi ACIK doguyordu.

    @Test
    @DisplayName("B3: createDns dogrulama/kurtarma alanlarini VE kanal bayraklarini KAYDEDER")
    void createDns_persistsConfirmAndChannelFlags() throws Exception {
        when(dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull(anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(dnsMonitorRepo.save(any())).thenAnswer(inv -> {
            com.sitemonitor.model.DnsMonitor d = inv.getArgument(0);
            if (d.getId() == null) d.setId(99L);
            return d;
        });

        mvc.perform(post("/api/monitoring/dns").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"kayit.example.com\",\"recordType\":\"A\",\"teamId\":3,"
                        + "\"notifyEmail\":false,\"notifyWebhook\":false,"
                        + "\"confirmAttempts\":5,\"confirmIntervalSeconds\":45,"
                        + "\"recoveryChecks\":2,\"recoveryIntervalSeconds\":15}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        var saved = cap.getValue();
        assertThat(saved.getNotifyEmail()).isFalse();
        assertThat(saved.getNotifyWebhook()).isFalse();
        assertThat(saved.getConfirmAttempts()).isEqualTo(5);
        assertThat(saved.getConfirmIntervalSeconds()).isEqualTo(45);
        assertThat(saved.getRecoveryChecks()).isEqualTo(2);
        assertThat(saved.getRecoveryIntervalSeconds()).isEqualTo(15);
    }

    @Test
    @DisplayName("B3: gonderilmeyen alanlar VARSAYILANDA kalir (3/30/3/30) - sessiz sifirlama yok")
    void createDns_absentFields_keepDefaults() throws Exception {
        when(dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull(anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(dnsMonitorRepo.save(any())).thenAnswer(inv -> {
            com.sitemonitor.model.DnsMonitor d = inv.getArgument(0);
            if (d.getId() == null) d.setId(98L);
            return d;
        });

        mvc.perform(post("/api/monitoring/dns").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"vars.example.com\",\"recordType\":\"A\",\"teamId\":3}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        var saved = cap.getValue();
        assertThat(saved.getConfirmAttempts()).isEqualTo(3);
        assertThat(saved.getRecoveryChecks()).isEqualTo(3);
        assertThat(saved.getNotifyEmail()).isTrue();
        assertThat(saved.getNotifyWebhook()).isTrue();
    }

    // ── D: envanter-türevi monitörde KİMLİK değişimi ───────────────────────────
    //
    // listPort/listDns envanter-türevi monitörü host:port (DNS'te domain) DEĞERİNİN KENDİSİYLE
    // eşleştiriyor. Kullanıcı hedefi değiştirdiğinde o anahtar kaybolur; satır ne envanter
    // döngüsünde ne standalone listesinde yer alır → EKRANDAN TAMAMEN KAYBOLUR, üstelik liste
    // envanter alan adını eksik sanıp ESKİ hedefle yeni bir monitör üretir. Kullanıcıya
    // "kaydettim, eski haline döndü" olarak görünen sessiz veri kaybı buydu.

    private com.sitemonitor.model.PortMonitor inventoryPort(long id, String host, Long teamId) {
        com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
        m.setId(id); m.setHost(host); m.setPort(443); m.setTeamId(teamId);
        m.setActive(true); m.setStandalone(false);   // envanter-türevi
        return m;
    }

    @Test
    @DisplayName("PUT /port/{id}: host değişince envanter bağı kopar (standalone=true) ve yanıt bunu bildirir")
    void updatePort_hostChanged_detachesFromInventory() throws Exception {
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "eski.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"yeni.example.com\",\"port\":443,\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.host").value("yeni.example.com"))
                .andExpect(jsonPath("$.data.standalone").value(true))
                .andExpect(jsonPath("$.data.detached_from_inventory").value(true));

        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        verify(portMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getHost()).isEqualTo("yeni.example.com");
        assertThat(cap.getValue().getStandalone()).isTrue();
    }

    @Test
    @DisplayName("PUT /port/{id}: yalnız port değişse de bağ kopar (anahtar host:port'un TAMAMI)")
    void updatePort_portChanged_detachesFromInventory() throws Exception {
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "a.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"port\":8443,\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.detached_from_inventory").value(true));
    }

    @Test
    @DisplayName("PUT /port/{id}: kimlik DEĞİŞMEDEN yapılan düzenleme envanter bağını KOPARMAZ")
    void updatePort_identityUnchanged_keepsInventoryLink() throws Exception {
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "a.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"a.example.com\",\"port\":443,\"intervalSeconds\":600,\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.standalone").value(false))
                .andExpect(jsonPath("$.data.detached_from_inventory").value(false));
    }

    @Test
    @DisplayName("PUT /port/{id}: zaten standalone olan monitörde koptu bildirimi ÜRETİLMEZ")
    void updatePort_alreadyStandalone_noDetachNotice() throws Exception {
        com.sitemonitor.model.PortMonitor m = inventoryPort(1L, "a.example.com", 3L);
        m.setStandalone(true);   // kullanıcı-eklediği monitör
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"b.example.com\",\"port\":443,\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.standalone").value(true))
                .andExpect(jsonPath("$.data.detached_from_inventory").value(false));
    }

    @Test
    @DisplayName("GET /port: koparılmış monitör listede DURUR; envanter alan adı ayrıca yeniden türetilir")
    void listPort_detachedMonitorStaysVisible() throws Exception {
        // Düzeltmeden SONRAKİ dünya: düzenlenen satır standalone damgalı.
        com.sitemonitor.model.PortMonitor edited = inventoryPort(1L, "yeni.example.com", 3L);
        edited.setStandalone(true);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("eski.example.com")));
        when(portMonitorRepo.findAll()).thenReturn(List.of(edited));
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(edited));
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                // envanter alan adı için yeniden türetilen satır + kullanıcının düzenlediği satır
                .andExpect(jsonPath("$.data[?(@.host=='eski.example.com')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.host=='yeni.example.com')]").isNotEmpty());
    }

    @Test
    @DisplayName("GET /port: standalone damgası OLMAYAN, envanterle eşleşmeyen monitör görünmez — damga bu yüzden şart")
    void listPort_undetachedOrphanIsInvisible() throws Exception {
        // Düzeltme OLMASAYDI oluşacak durum: host değişmiş ama satır hâlâ envanter-türevi sayılıyor.
        com.sitemonitor.model.PortMonitor orphan = inventoryPort(1L, "yeni.example.com", 3L);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("eski.example.com")));
        when(portMonitorRepo.findAll()).thenReturn(List.of(orphan));
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.host=='yeni.example.com')]").isEmpty());
    }

    @Test
    @DisplayName("PUT /dns/{id}: domain değişince envanter bağı kopar (standalone=true)")
    void updateDns_domainChanged_detachesFromInventory() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(1L); m.setDomain("eski.example.com"); m.setRecordType("A");
        m.setTeamId(3L); m.setActive(true); m.setStandalone(false);
        when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/dns/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"domain\":\"yeni.example.com\",\"recordType\":\"A\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.domain").value("yeni.example.com"))
                .andExpect(jsonPath("$.data.standalone").value(true))
                .andExpect(jsonPath("$.data.detached_from_inventory").value(true));
    }

    @Test
    @DisplayName("PUT /dns/{id}: domain DEĞİŞMEDEN yapılan düzenleme envanter bağını KOPARMAZ")
    void updateDns_domainUnchanged_keepsInventoryLink() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(1L); m.setDomain("a.example.com"); m.setRecordType("A");
        m.setTeamId(3L); m.setActive(true); m.setStandalone(false);
        when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/dns/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"domain\":\"a.example.com\",\"recordType\":\"A\",\"intervalSeconds\":600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.standalone").value(false))
                .andExpect(jsonPath("$.data.detached_from_inventory").value(false));
    }

    // ── Denetim 5. tur, bulgu 1: envanter satırları takım kapsamına tabi ───────
    //
    // listPort/listDns'in envanter döngüsü hiç süzmüyordu: monitoring.read yetkisi olan HERKES
    // tüm envanter alan adlarını (host:port, takım adı, son kontrol, açık alarm) görüyordu —
    // oysa AYNI metodun standalone döngüsü ve diğer yedi liste ucu süzüyordu.

    /** viewTeamIds ile kapsamlı USER oturumu — SessionScope.canView bu listeye bakar. */
    private MockHttpSession sessionScoped(Long... teamIds) {
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(teamIds));
        return s;
    }

    private static CertificateInventory invT(String domain, Long teamId) {
        CertificateInventory i = new CertificateInventory();
        i.setDomain(domain); i.setPort(443); i.setActive(true); i.setTeamId(teamId);
        return i;
    }

    @Test
    @DisplayName("GET /port: BAŞKA takımın envanter satırı listede GÖRÜNMEZ (IDOR)")
    void listPort_hidesOtherTeamsInventory() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(invT("benim.example.com", 1L), invT("baskasi.example.com", 99L)));
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(sessionScoped(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.host=='benim.example.com')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.host=='baskasi.example.com')]").isEmpty());
    }

    @Test
    @DisplayName("GET /dns: BAŞKA takımın envanter satırı listede GÖRÜNMEZ (IDOR)")
    void listDns_hidesOtherTeamsInventory() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(invT("benim.example.com", 1L), invT("baskasi.example.com", 99L)));
        when(dnsMonitorRepo.findAll()).thenReturn(List.of());
        when(dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(dnsMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(dnsRecordRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/dns").session(sessionScoped(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.domain=='benim.example.com')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.domain=='baskasi.example.com')]").isEmpty());
    }

    @Test
    @DisplayName("GET /port: UG (uç gözetim) takımı da görebilir — kapı iki takımı da sayar")
    void listPort_ugTeamCanView() throws Exception {
        CertificateInventory inv = invT("ug.example.com", 99L);
        inv.setUgTeamId(1L);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv));
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(sessionScoped(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.host=='ug.example.com')]").isNotEmpty());
    }

    @Test
    @DisplayName("GET /port: global görüş (ADMIN) tüm envanteri görmeye DEVAM eder")
    void listPort_adminStillSeesAll() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(invT("a.example.com", 1L), invT("b.example.com", 99L)));
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.host=='a.example.com')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.host=='b.example.com')]").isNotEmpty());
    }

    // ── Performans PF2 #3 (2026-11-06): Port / DNS listesinde satır başına envanter sorgusu (N+1) yok ──────

    @Test
    @DisplayName("PF2 #3: GET /port türev satırın ETKİN takımını yüklü envanterden alır (bayat saklı takım yerine) — findByDomain HİÇ çağrılmaz")
    void listPort_effectiveTeamFromLoadedInventory_noPerRowLookup() throws Exception {
        com.sitemonitor.model.PortMonitor derived = new com.sitemonitor.model.PortMonitor();
        derived.setId(31L); derived.setName("tasindi.example.com"); derived.setHost("tasindi.example.com"); derived.setPort(443);
        derived.setProtocol("TCP"); derived.setActive(true); derived.setStandalone(false);
        derived.setTeamId(5L);                                    // BAYAT: transfer öncesi takım
        com.sitemonitor.model.PortMonitor standalone = new com.sitemonitor.model.PortMonitor();
        standalone.setId(32L); standalone.setName("bagimsiz"); standalone.setHost("bagimsiz.example.com"); standalone.setPort(22);
        standalone.setProtocol("TCP"); standalone.setActive(true); standalone.setStandalone(true); standalone.setTeamId(7L);
        CertificateInventory noTeam = invT("takimsiz.example.com", null);   // envanter takımı boş → saklı takıma düşer (eski kural)
        com.sitemonitor.model.PortMonitor derivedNoTeam = new com.sitemonitor.model.PortMonitor();
        derivedNoTeam.setId(33L); derivedNoTeam.setName("takimsiz.example.com"); derivedNoTeam.setHost("takimsiz.example.com");
        derivedNoTeam.setPort(443); derivedNoTeam.setProtocol("TCP"); derivedNoTeam.setActive(true); derivedNoTeam.setStandalone(false);
        derivedNoTeam.setTeamId(4L);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(invT("tasindi.example.com", 9L), noTeam));   // envanter ARTIK 9 numaralı takımda
        when(portMonitorRepo.findAll()).thenReturn(List.of(derived, derivedNoTeam, standalone));
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(standalone));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id==31)].team_id").value(9))    // envanterin takımı (tek-kayıt PUT'u gibi)
                .andExpect(jsonPath("$.data[?(@.id==33)].team_id").value(4))    // envanter takımı yok → saklı takım
                .andExpect(jsonPath("$.data[?(@.id==32)].team_id").value(7));   // bağımsız → kendi takımı
        verify(inventoryRepo, never()).findByDomain(anyString());
    }

    @Test
    @DisplayName("PF2 #3: GET /dns türev satırın ETKİN takımını yüklü envanterden alır — findByDomain HİÇ çağrılmaz")
    void listDns_effectiveTeamFromLoadedInventory_noPerRowLookup() throws Exception {
        com.sitemonitor.model.DnsMonitor derived = new com.sitemonitor.model.DnsMonitor();
        derived.setId(41L); derived.setName("tasindi.example.com"); derived.setDomain("tasindi.example.com"); derived.setRecordType("A");
        derived.setActive(true); derived.setStandalone(false); derived.setTeamId(5L);   // bayat
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(invT("tasindi.example.com", 9L)));
        when(dnsMonitorRepo.findAll()).thenReturn(List.of(derived));
        when(dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of());
        when(dnsRecordRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/dns").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id==41)].team_id").value(9));
        verify(inventoryRepo, never()).findByDomain(anyString());
    }

    @Test
    @DisplayName("PF2 #10: kontrol geçmişi süzgeçsiz sayfada TOPLAM sayacını yeniden saymaz (sayfanın COUNT'u kullanılır); hata sayacı ayrı")
    void history_allStatus_totalFromPageCount_noSecondCount() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        when(portCheckRepo.findByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString(), any()))
                .thenReturn(histPage(List.of(), 120));
        when(portCheckRepo.countByMonitorIdAndOpenFalseAndCheckedAtBetween(anyLong(), anyString(), anyString())).thenReturn(3L);

        mvc.perform(get("/api/monitoring/port/1/history").param("days", "7").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(120))
                .andExpect(jsonPath("$.data.counts.total").value(120))
                .andExpect(jsonPath("$.data.counts.fail").value(3));
        verify(portCheckRepo, never()).countByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString());

        // status=fail: hata sayacı sayfanın COUNT'undan, toplam ayrı sorgudan
        when(portCheckRepo.findByMonitorIdAndOpenFalseAndCheckedAtBetween(anyLong(), anyString(), anyString(), any()))
                .thenReturn(histPage(List.of(), 3));
        when(portCheckRepo.countByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString())).thenReturn(120L);
        org.mockito.Mockito.clearInvocations(portCheckRepo);
        mvc.perform(get("/api/monitoring/port/1/history").param("days", "7").param("status", "fail").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counts.total").value(120))
                .andExpect(jsonPath("$.data.counts.fail").value(3));
        verify(portCheckRepo, never()).countByMonitorIdAndOpenFalseAndCheckedAtBetween(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("PF2 #10: DNS 'başarısız sorgu' süzgecinde sayfa ≠ 'değişenler' sayacı → sayaç AYRICA sorgulanır (eşdeğer olmayan kip kısayol almaz)")
    void history_dnsFailedLookups_doesNotReusePageCount() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        when(dnsRecordRepo.findFailedByMonitorIdBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(), 1));
        when(dnsRecordRepo.countChangedByMonitorIdBetween(anyLong(), anyString(), anyString())).thenReturn(4L);
        mvc.perform(get("/api/monitoring/dns/1/history").param("days", "7").param("status", "fail").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counts.fail").value(4));   // sayfanın 1'i DEĞİL
    }

    // ── Denetim 5. tur, bulgu 17 + 18: kimlik karşılaştırması ve mükerrer ──────

    @Test
    @DisplayName("Bulgu 17: yalnız HARF KASASI değişimi envanter bağını KOPARMAZ")
    void updatePort_caseOnlyChange_keepsInventoryLink() throws Exception {
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "a.Example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(portMonitorRepo.findFirstByHostAndPortOrderByIdAsc(anyString(), anyInt())).thenReturn(Optional.empty());

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"a.example.com\",\"port\":443,\"teamId\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.detached_from_inventory").value(false))
                .andExpect(jsonPath("$.data.standalone").value(false));
    }

    @Test
    @DisplayName("Bulgu 17: DNS'te de harf kasası değişimi bağı koparmaz")
    void updateDns_caseOnlyChange_keepsInventoryLink() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(1L); m.setDomain("a.Example.com"); m.setRecordType("A");
        m.setTeamId(3L); m.setActive(true); m.setStandalone(false);
        when(dnsMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/dns/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"domain\":\"a.example.com\",\"recordType\":\"A\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.detached_from_inventory").value(false));
    }

    @Test
    @DisplayName("Bulgu 18: PUT /port/{id} host:port'u BAŞKA aktif monitörünkiyle aynı yapamaz")
    void updatePort_rejectsDuplicateHostPort() throws Exception {
        com.sitemonitor.model.PortMonitor other = inventoryPort(2L, "baska.example.com", 3L);
        other.setStandalone(true);
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "benim.example.com", 3L)));
        when(portMonitorRepo.existsByHostAndPortAndActiveTrueAndIdNot("baska.example.com", 443, 1L))
                .thenReturn(true);

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"baska.example.com\",\"port\":443,\"teamId\":3}"))
                .andExpect(status().isBadRequest());

        verify(portMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("Bulgu 18: kimlik DEĞİŞMEDEN yapılan düzenleme mükerrer kontrolüne TAKILMAZ")
    void updatePort_sameIdentity_skipsDuplicateCheck() throws Exception {
        when(portMonitorRepo.findById(1L)).thenReturn(Optional.of(inventoryPort(1L, "a.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/port/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"host\":\"a.example.com\",\"port\":443,\"intervalSeconds\":600,\"teamId\":3}"))
                .andExpect(status().isOk());

        // Kendisiyle karşılaştırma sorgusu hiç yapılmamalı (gereksiz DB turu + yanlış 400 riski).
        verify(portMonitorRepo, never()).existsByHostAndPortAndActiveTrueAndIdNot(anyString(), anyInt(), any());
    }

    // ── Denetim 5. tur, bulgu 8: restore YETKI alanini yazamaz ─────────────────
    //
    // updateDns envanter-turevi bir monitor icin requireAdmin isterken restoreChange yalniz
    // canManage istiyor. standalone bu turda MON_FIELDS'e eklendigi icin restore ile
    // yazilabilir hale gelmisti: bir TEAM_ADMIN monitorun YETKI SINIFINI cevirebiliyordu
    // (standalone -> yalniz takim yonetimi + gercek silme kapsami) ve kismi unique index ile
    // cakisip 500 uretebiliyordu.

    @Test
    @DisplayName("Bulgu 8: restore 'standalone' alanini GERI YUKLEMEZ (yetki sinifi degismez)")
    void restoreChange_doesNotWriteStandalone() throws Exception {
        com.sitemonitor.model.DnsMonitor live = new com.sitemonitor.model.DnsMonitor();
        live.setId(4L); live.setDomain("yeni.example.com"); live.setRecordType("A");
        live.setTeamId(3L); live.setActive(true); live.setStandalone(true);   // koparilmis
        when(dnsMonitorRepo.findById(4L)).thenReturn(Optional.of(live));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        com.sitemonitor.model.MonitorChangeLog row = new com.sitemonitor.model.MonitorChangeLog();
        row.setId(1L); row.setResourceKind("DNS"); row.setResourceId(4L); row.setSeq(1);
        row.setTeamId(3L);
        // Eski anlik goruntu: envanter-turevi hali.
        row.setSnapshot("{\"domain\":\"eski.example.com\",\"standalone\":false,\"recordType\":\"A\"}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("DNS", 4L, 1))
                .thenReturn(Optional.of(row));

        mvc.perform(post("/api/monitoring/changes/dns/4/1/restore").session(session("ADMIN")))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getStandalone())
                .as("standalone geri yuklenirse monitorun yetki sinifi restore ile cevrilebilir")
                .isTrue();
        assertThat(cap.getValue().getDomain())
                .as("kimlik DISI alanlar normal sekilde geri yuklenmeye devam etmeli")
                .isEqualTo("eski.example.com");
    }

    // ── Regresyon turu (2026-08-30): UCUNCU envanter donguu de suzulur ─────────
    //
    // listPort/listDns'e IDOR kapisi eklendi ama uptimeOverview atlandi — ayni veri (host/port,
    // takim adi, SSL bitisi, kesinti sayaclari) oradan akmaya devam ediyordu. Bu, projenin
    // tekrar eden "kanonik zincirin son halkasi" sinifi.

    @Test
    @DisplayName("REGRESYON KAPISI: /uptime/overview BASKA takimin envanterini gostermez")
    void uptimeOverview_hidesOtherTeamsInventory() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc())
                .thenReturn(List.of(invT("benim.example.com", 1L), invT("baskasi.example.com", 99L)));
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of());
        when(certCheckRepo.aggregateStatusCountsSince(anyString())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/uptime/overview").session(sessionScoped(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.domain=='benim.example.com')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.domain=='baskasi.example.com')]").isEmpty());
    }

    @Test
    @DisplayName("REGRESYON KAPISI: envanteri listeleyen UC ucun UCU de ayni kapiyi kullanir")
    void allInventoryLoopsAreScoped() throws Exception {
        String src = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/sitemonitor/controller/MonitoringController.java"));
        // findByActiveTrueOrderByDomainAsc() cagiran her uc, sonucu inventoryViewable ile
        // suzmeli. Sayilar degisebilir; kural "her cagrinin yakininda suzgec var" olmali.
        int calls = countOccurrences(src, "inventoryRepo.findByActiveTrueOrderByDomainAsc()");
        int filters = countOccurrences(src, "inventoryViewable(session, inv)");
        assertThat(filters)
                .as("envanter listeleyen %d ucun hepsi suzulmeli; suzgec sayisi: %d", calls, filters)
                .isGreaterThanOrEqualTo(3);
    }

    /** Duz metin sayimi — regex kacislari kaynakta gurultu yaratmasin. */
    private static int countOccurrences(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    @Test
    @DisplayName("KAPI: teyit/kurtarma alanlari SUNUCUDA kirpilir — sinir yalniz formda kalmaz")
    void confirmFieldsAreClampedServerSide() throws Exception {
        String src = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/sitemonitor/controller/MonitoringController.java"));
        // Ham setter (kirpmasiz) yasak: API'ye dogrudan confirmIntervalSeconds=2000000000
        // gonderilirse teyit zinciri pratikte sonsuza ertelenir ve o izlemenin kesinti alarmi
        // HIC acilmaz — hicbir hata satiri da dusmez. Dokuz turde tek yardimci seti.
        java.util.List<String> raw = new java.util.ArrayList<>();
        for (String field : List.of("setConfirmAttempts", "setConfirmIntervalSeconds",
                                    "setRecoveryChecks", "setRecoveryIntervalSeconds")) {
            if (src.contains(field + "(cn.intValue())")) raw.add(field);
            if (src.contains(field + "(((Number) body.get")) raw.add(field + " (cast)");
        }
        assertThat(raw).as("kirpmasiz teyit/kurtarma setter'i").isEmpty();
    }

    // ── DNS silme kapısı ve semantiği (kod incelemesi B1 + B3) ────────────────────────────

    /** Takımı 5 olan standalone DNS izlemesi; sessions aşağıda o takıma bağlanır. */
    private com.sitemonitor.model.DnsMonitor standaloneDns(long id) {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(id); m.setDomain("own.example.com"); m.setRecordType("A");
        m.setTeamId(5L); m.setStandalone(true); m.setActive(true);
        return m;
    }

    private MockHttpSession teamSession(String role, Long teamId, Long... manageTeams) {
        MockHttpSession s = session(role);
        s.setAttribute("teamId", teamId);
        s.setAttribute("manageTeamIds", java.util.List.of(manageTeams));
        s.setAttribute("viewTeamIds", java.util.List.of(teamId));
        return s;
    }

    @Test
    @DisplayName("DELETE /dns/{id}: sıradan USER kendi standalone izlemesini SİLEMEZ (kardeş politikası)")
    void deleteDns_plainUser_forbidden() throws Exception {
        // Kardeşlerin YEDİSİ silmede canManage kullanıyor (deleteKeyword/Http/Ping/...); arayüz de
        // "silme: TEAM_ADMIN/ADMIN" diyor. dba22f1a bunu canOperateTeam'e çekmişti ve sıradan USER
        // kendi takımı için geçiyordu — silme sütununu 9 türün 7'sinden ayıran tek yer orasıydı.
        when(dnsMonitorRepo.findById(31L)).thenReturn(java.util.Optional.of(standaloneDns(31L)));

        mvc.perform(delete("/api/monitoring/dns/31").session(teamSession("USER", 5L)))
                .andExpect(status().isForbidden());

        verify(dnsMonitorRepo, never()).save(any());
        verify(dnsMonitorRepo, never()).delete(any());
    }

    @Test
    @DisplayName("DELETE /dns/{id}: TEAM_ADMIN bağımsız izlemeyi KALICI siler (2026-10-07) — servis tek işlemde siler, satır pasifleştirilmez")
    void deleteDns_teamAdmin_standalonePermanent() throws Exception {
        com.sitemonitor.model.DnsMonitor m = standaloneDns(32L);
        when(dnsMonitorRepo.findById(32L)).thenReturn(java.util.Optional.of(m));

        mvc.perform(delete("/api/monitoring/dns/32").session(teamSession("TEAM_ADMIN", 5L, 5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true))
                .andExpect(jsonPath("$.data.permanent").value(true));

        verify(permanentDeletion).deleteStandaloneDns(m);   // alarmlar + kayıt serisi + satır (PermanentDeletionServiceTest)
        verify(dnsMonitorRepo, never()).save(any());        // yumuşak silme / pasifleştirme YOK
        verify(auditService).recordAction(eq("MONITOR_DELETE"), any(), eq("DNS_MONITOR"), eq("32"), any(), any());
    }

    @Test
    @DisplayName("POST /dns: silinen domain+tip yeniden eklenince TEMİZ yeni satır açılır — canlandırma yok (2026-10-07)")
    void createDns_afterDelete_createsFreshRow() throws Exception {
        when(dnsMonitorRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        mvc.perform(post("/api/monitoring/dns").session(teamSession("TEAM_ADMIN", 5L, 5L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"own.example.com\",\"recordType\":\"A\",\"teamId\":5}"))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        com.sitemonitor.model.DnsMonitor saved = cap.getValue();
        assertThat(saved.getId()).as("yeni satır — eski kimlik canlandırılmaz").isNull();
        assertThat(saved.getActive()).isTrue();
        assertThat(saved.getDeletedAt()).isNull();
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getIntervalSeconds()).isEqualTo(300);
        assertThat(saved.getConfirmAttempts()).isEqualTo(3);
    }

    @Test
    @DisplayName("POST /dns: DURAKLATILMIŞ (silinmemiş) aynı domain+tip → 400 'sürdürün'; görünür izleme ezilmez")
    void createDns_pausedDuplicate_blocked() throws Exception {
        com.sitemonitor.model.DnsMonitor paused = standaloneDns(34L);
        paused.setActive(false);
        when(dnsMonitorRepo.findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull("own.example.com", "A"))
                .thenReturn(java.util.Optional.of(paused));

        mvc.perform(post("/api/monitoring/dns").session(teamSession("TEAM_ADMIN", 5L, 5L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"own.example.com\",\"recordType\":\"A\",\"teamId\":5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("duraklatılmış")));
        verify(dnsMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("Envanter TRANSFERİNDEN sonra türev DNS'i YENİ takım yönetir, ESKİ takım yönetemez")
    void updateDns_derivedRow_followsInventoryTeam() throws Exception {
        // B2: türev satırın team_id'si lazy-provision'da kopyalanır ve bir daha tazelenmez.
        // effectiveTeam olmasaydı: satır ekranda YENİ takımın adıyla görünür ama yetki ESKİ
        // takımda kalırdı — yeni takım kendi kaydını düzenleyemez, eski takım listede görmediği
        // satırı yönetmeye devam ederdi.
        com.sitemonitor.model.DnsMonitor derived = new com.sitemonitor.model.DnsMonitor();
        derived.setId(34L); derived.setDomain("moved.example.com"); derived.setRecordType("A");
        derived.setTeamId(5L);              // BAYAT: transfer öncesi takım
        derived.setStandalone(false);
        derived.setActive(true);
        when(dnsMonitorRepo.findById(34L)).thenReturn(java.util.Optional.of(derived));
        when(dnsMonitorRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CertificateInventory moved = inv("moved.example.com");
        moved.setTeamId(9L);                // envanter ARTIK 9 numaralı takımda
        when(inventoryRepo.findByDomain("moved.example.com")).thenReturn(java.util.Optional.of(moved));

        // Yeni takım (9) düzenleyebilir
        mvc.perform(put("/api/monitoring/dns/34").session(teamSession("TEAM_ADMIN", 9L, 9L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"yeni ad\"}"))
                .andExpect(status().isOk());

        // Eski takım (5) artık düzenleyemez
        mvc.perform(put("/api/monitoring/dns/34").session(teamSession("TEAM_ADMIN", 5L, 5L))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"eski takim\"}"))
                .andExpect(status().isForbidden());
    }

    // ── Kod incelemesi 2026-09-09 ─────────────────────────────────────────────

    @Test
    @DisplayName("PUT /http/{id} active:false (duraklatma) açık alarmları SESSİZCE kapatır — envanterin closeAlertsOnDeactivate eşleniği")
    void pauseHttpMonitor_closesOpenAlertsSilently() throws Exception {
        var m = new com.sitemonitor.model.HttpMonitor();
        m.setId(1L); m.setUrl("https://pause.example.com/"); m.setActive(true); m.setTeamId(3L);
        when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/http/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"active\":false}"))
                .andExpect(status().isOk());

        verify(escalationService).resolveOpenAlertsSilently(eq("https://pause.example.com/"), anySet(), contains("duraklat"),
                argThat(c -> c != null && Long.valueOf(1L).equals(c.get("monitor_id"))));   // D-b1: yalnız bu izlemenin olayı
    }

    @Test
    @DisplayName("PUT /http/{id} active:true (zaten aktif) alarm kapatmaz")
    void updateHttpMonitor_stayActive_noAlertClose() throws Exception {
        var m = new com.sitemonitor.model.HttpMonitor();
        m.setId(1L); m.setUrl("https://stay.example.com/"); m.setActive(true); m.setTeamId(3L);
        when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/http/1").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"active\":true}"))
                .andExpect(status().isOk());

        verify(escalationService, never()).resolveOpenAlertsSilently(any(), anySet(), any(), any());
    }

    @Test
    @DisplayName("POST /port host'u küçük harfe normalize eder (envanter anahtarıyla aynı; mükerrer guard harf-duyarsız)")
    void createPort_lowercasesHost() throws Exception {
        when(portMonitorRepo.save(any(com.sitemonitor.model.PortMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PortMonitor p = a.getArgument(0); p.setId(9L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"MAIL.Example.com\",\"port\":25,\"teamId\":3}"))
                .andExpect(status().isOk());
        verify(portMonitorRepo).existsByHostAndPortAndActiveTrue("mail.example.com", 25);
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> cap = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        verify(portMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getHost()).isEqualTo("mail.example.com");
    }

    // ── Çok takımlı kullanıcı izleme eklerken takımını seçebilir (2026-09-18, kullanıcı isteği) ──
    // Eskiden canOperateTeam USER için yalnız BİRİNCİL takımı kabul ediyor, ikincil takım istendiğinde
    // resolveWriteTeam SESSİZCE birincile düşüyordu — kullanıcı "X takımına ekledim" sanıp izlemeyi Y'de
    // buluyordu. Artık üyesi olduğu her takım kabul; üye olmadığı takım 403.

    private MockHttpSession multiTeamUser(Long primary, Long... members) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("teamId", primary);
        s.setAttribute("viewTeamIds", java.util.List.of(members));
        s.setAttribute("memberTeamIds", java.util.List.of(members));
        return s;
    }

    @Test
    @DisplayName("POST /http çok takımlı: ikincil takım (üye) → izleme O takıma yazılır, birincile düşmez")
    void multiTeam_secondaryMemberTeam_isHonoured() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(41L); return h; });
        mvc.perform(post("/api/monitoring/http").session(multiTeamUser(1L, 1L, 2L))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://iki.example.com\",\"teamId\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_id").value(2));
    }

    @Test
    @DisplayName("POST /http çok takımlı: üye OLMADIĞI takım → 403 (sessizce birincile düşmez)")
    void multiTeam_nonMemberTeam_isRejected() throws Exception {
        mvc.perform(post("/api/monitoring/http").session(multiTeamUser(1L, 1L, 2L))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://uc.example.com\",\"teamId\":3}"))
                .andExpect(status().isForbidden());
        verify(httpMonitorRepo, never()).save(any(com.sitemonitor.model.HttpMonitor.class));
    }

    @Test
    @DisplayName("POST /http çok takımlı: teamId gönderilmezse (eski istemci) birincil takım — geriye uyum")
    void multiTeam_noTeamId_fallsBackToPrimary() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(42L); return h; });
        mvc.perform(post("/api/monitoring/http").session(multiTeamUser(1L, 1L, 2L))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://bir.example.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_id").value(1));
    }

    @Test
    @DisplayName("POST /http eski oturum (memberTeamIds YOK): birincil takım yine kabul — rolling deploy geri düşüşü")
    void multiTeam_legacySession_primaryStillWorks() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(43L); return h; });
        MockHttpSession legacy = new MockHttpSession();
        legacy.setAttribute("authenticated", Boolean.TRUE);
        legacy.setAttribute("username", "u");
        legacy.setAttribute("systemRole", "USER");
        legacy.setAttribute("teamId", 1L);
        legacy.setAttribute("viewTeamIds", java.util.List.of(1L));
        mvc.perform(post("/api/monitoring/http").session(legacy)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://eski.example.com\",\"teamId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_id").value(1));
    }

    // ── Grup + etiket zorunlu (2026-09-18, ürün kararı): dokuz türün HEPSİNDE oluşturma kapısı ──
    // Tek test, tür başına bir istek: kapı permissionService.require'ın hemen ardında, tür-özel
    // doğrulamalardan ÖNCE koşar; gövdeye yalnız hedef alanı koymak yeter.
    @org.junit.jupiter.params.ParameterizedTest(name = "POST /{0}: grup yoksa 400")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"http", "domain", "port", "dns", "keyword", "ping", "page", "pagespeed", "scripted"})
    void create_missingGroup_returns400(String type) throws Exception {
        mvc.perform(post("/api/monitoring/" + type).session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"tags\":\"t1\",\"name\":\"x\",\"url\":\"https://x.example.com\",\"host\":\"x.example.com\",\"domain\":\"x.example.com\",\"port\":443,\"recordType\":\"A\",\"keyword\":\"k\",\"teamId\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Grup")));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "POST /{0}: etiket yoksa 400")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"http", "domain", "port", "dns", "keyword", "ping", "page", "pagespeed", "scripted"})
    void create_missingTags_returns400(String type) throws Exception {
        mvc.perform(post("/api/monitoring/" + type).session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"name\":\"x\",\"url\":\"https://x.example.com\",\"host\":\"x.example.com\",\"domain\":\"x.example.com\",\"port\":443,\"recordType\":\"A\",\"keyword\":\"k\",\"teamId\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("etiket")));
    }

    @Test
    @DisplayName("PUT /http: grup/etiket anahtarı HİÇ gönderilmezse (kısmi PUT) kapı devreye girmez")
    void update_partialBodyWithoutGroupOrTags_isAccepted() throws Exception {
        com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
        m.setId(5L); m.setUrl("https://x.example.com"); m.setTeamId(1L); m.setGroupName("Grup A"); m.setTags("t1"); m.setActive(true);
        when(httpMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class))).thenAnswer(a -> a.getArgument(0));
        mvc.perform(put("/api/monitoring/http/5").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"active\":false}"))
                .andExpect(status().isOk());
        assertThat(m.getGroupName()).isEqualTo("Grup A");
        assertThat(m.getTags()).isEqualTo("t1");
    }

    @Test
    @DisplayName("PUT /http: etiket BOŞ gönderilirse 400 — mevcut etiket silinmez")
    void update_blankTags_returns400() throws Exception {
        com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
        m.setId(6L); m.setUrl("https://x.example.com"); m.setTeamId(1L); m.setGroupName("Grup A"); m.setTags("t1"); m.setActive(true);
        when(httpMonitorRepo.findById(6L)).thenReturn(Optional.of(m));
        mvc.perform(put("/api/monitoring/http/6").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"\"}"))
                .andExpect(status().isBadRequest());
        verify(httpMonitorRepo, never()).save(any(com.sitemonitor.model.HttpMonitor.class));
        assertThat(m.getTags()).isEqualTo("t1");
    }

    @Test
    @DisplayName("POST /domain + /ping + /dns: tags artık kalıcı ve yanıtta döner (eskiden alan yoktu)")
    void createDomainPingDns_tagsPersistedAndReturned() throws Exception {
        when(domainMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(publicSuffixService.registrableDomain(anyString())).thenReturn("x.example.com");
        when(domainMonitorRepo.save(any(com.sitemonitor.model.DomainMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.DomainMonitor d = a.getArgument(0); d.setId(71L); return d; });
        mvc.perform(post("/api/monitoring/domain").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"prod, kritik\",\"domain\":\"x.example.com\",\"teamId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tags").value("prod, kritik"));
        when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(pingMonitorRepo.save(any(com.sitemonitor.model.PingMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.PingMonitor d = a.getArgument(0); d.setId(72L); return d; });
        mvc.perform(post("/api/monitoring/ping").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"edge\",\"host\":\"x.example.com\",\"teamId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tags").value("edge"));
    }

    @Test
    @DisplayName("S1 inceleme L11: alan adı izlemesi oluşturulunca / silinince kayıt alanı kapsamı önbelleği bu pod'da düşer "
            + "(az önce oluşturulan izleme 'izlenmiyor' görünmez); kapsam servisi atarsa kayıt yine başarılı")
    void createDeleteDomain_invalidatesRegistrableCoverage() throws Exception {
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        com.sitemonitor.service.RegistrableCoverageService cov =
                org.mockito.Mockito.mock(com.sitemonitor.service.RegistrableCoverageService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "registrableCoverage", cov);
        try {
            when(domainMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
            when(publicSuffixService.registrableDomain(anyString())).thenReturn("x.example.com");
            when(domainMonitorRepo.save(any(com.sitemonitor.model.DomainMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.DomainMonitor d = a.getArgument(0); d.setId(91L); return d; });
            mvc.perform(post("/api/monitoring/domain").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"groupName\":\"Grup A\",\"tags\":\"t\",\"domain\":\"x.example.com\",\"teamId\":1}"))
                    .andExpect(status().isOk());
            verify(cov, org.mockito.Mockito.times(1)).invalidate();

            var m = new com.sitemonitor.model.DomainMonitor();
            m.setId(5L); m.setDomain("ornek.com.tr"); m.setTeamId(3L);
            when(domainMonitorRepo.findById(5L)).thenReturn(Optional.of(m));
            org.mockito.Mockito.doThrow(new IllegalStateException("boom")).when(cov).invalidate();
            mvc.perform(delete("/api/monitoring/domain/5").session(session("ADMIN"))).andExpect(status().isOk());
            verify(cov, org.mockito.Mockito.times(2)).invalidate();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "registrableCoverage", null);
        }
    }

    @Test
    @DisplayName("inceleme 7: paylaşımla oluşturulan alan adı izlemesi kritik gün eşiğini AYAR varsayılanıyla kaydeder (sınıf varsayılanı 7 değil); "
            + "farklı değer 403; kendi takımında serbest")
    void createDomain_inGrantTeam_criticalDaysUsesSettingDefault() throws Exception {
        when(domainMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(publicSuffixService.registrableDomain(anyString())).thenReturn("x.example.com");
        when(appSettings.getInt(eq("site.monitor.domain.default-critical-days"), anyInt())).thenReturn(14);
        when(domainMonitorRepo.save(any(com.sitemonitor.model.DomainMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.DomainMonitor d = a.getArgument(0); d.setId(81L); return d; });
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 9L);
        u.setAttribute("viewTeamIds", List.of(9L));
        u.setAttribute("memberTeamIds", List.of(9L));
        u.setAttribute("manageTeamIds", List.of());
        for (String a : List.of(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT)) {
            u.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
        }
        String base = "\"groupName\":\"Grup A\",\"tags\":\"t1\",\"domain\":\"x.example.com\",\"teamId\":";
        mvc.perform(post("/api/monitoring/domain").session(u).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "5,\"criticalDays\":30}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/monitoring/domain").session(u).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "5,\"criticalDays\":14,\"warningDays\":60}"))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DomainMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DomainMonitor.class);
        verify(domainMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getCriticalDays()).isEqualTo(14);
        assertThat(cap.getValue().getWarningDays()).isEqualTo(60);
        // kendi takımında serbest
        mvc.perform(post("/api/monitoring/domain").session(u).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{" + base + "9,\"criticalDays\":30}"))
                .andExpect(status().isOk());
    }

    // ── Alarm seviyesi (2026-09-19): formdan seçilir, normalize edilir, yanıtta alert_level döner ──
    @Test
    @DisplayName("POST /http: alertLevel 'high' → HIGH; bilinmeyen/boş → WARNING (varsayılan)")
    void createHttp_alertLevelNormalized() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); h.setId(91L); return h; });
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://lvl.example.com\",\"teamId\":1,\"alertLevel\":\"high\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert_level").value("HIGH"));
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://lvl2.example.com\",\"teamId\":1,\"alertLevel\":\"bogus\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.alert_level").value("WARNING"));
    }

    // ── Kalan-gün trendi (2026-09-22, alan adı denetimi madde I) ─────────────────────────────

    private static com.sitemonitor.model.DomainCheck trendCheck(String at, Integer days, boolean changed, String detail) {
        com.sitemonitor.model.DomainCheck c = new com.sitemonitor.model.DomainCheck();
        c.setMonitorId(7L); c.setCheckedAt(at); c.setDaysRemaining(days); c.setStatus("OK");
        c.setExpiryDate("2027-03-28T10:41:00Z"); c.setRegistrar("Registrar A"); c.setSource("RDAP");
        c.setChanged(changed); c.setChangeDetail(detail);
        return c;
    }

    @Test
    @DisplayName("GET /domain/{id}/trend: gün başına SON kontrol, aynı günün iki değişikliği birleşir, eşikler izlemeden")
    void domainTrend_collapsesPerDay_mergesChanges() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setTeamId(1L); m.setWarningDays(45); m.setCriticalDays(10);
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(domainCheckRepo.findByMonitorIdAndCheckedAtBetween(eq(7L), anyString(), anyString(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(
                        trendCheck("2026-09-20T01:00:00", 190, false, null),
                        trendCheck("2026-09-20T13:00:00", 189, true, "registrar: A → B;"),
                        trendCheck("2026-09-20T22:00:00", 189, true, "nameserver seti değişti;"),
                        trendCheck("2026-09-21T02:00:00", 188, false, null))));

        mvc.perform(get("/api/monitoring/domain/7/trend?days=30").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(30))
                .andExpect(jsonPath("$.data.warning_days").value(45))
                .andExpect(jsonPath("$.data.critical_days").value(10))
                .andExpect(jsonPath("$.data.points.length()").value(2))
                .andExpect(jsonPath("$.data.points[0].day").value("2026-09-20"))
                .andExpect(jsonPath("$.data.points[0].days_remaining").value(189))     // günün SON kontrolü
                .andExpect(jsonPath("$.data.points[0].checked_at").value("2026-09-20T22:00:00"))
                .andExpect(jsonPath("$.data.points[0].changed").value(true))
                .andExpect(jsonPath("$.data.points[0].change_detail").value("registrar: A → B; nameserver seti değişti;"))
                .andExpect(jsonPath("$.data.points[1].changed").value(false));
    }

    @Test
    @DisplayName("GET /domain/{id}/trend: days 1..730 arasına kırpılır")
    void domainTrend_clampsDays() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setTeamId(1L);
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(domainCheckRepo.findByMonitorIdAndCheckedAtBetween(eq(7L), anyString(), anyString(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
        mvc.perform(get("/api/monitoring/domain/7/trend?days=99999").session(session("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.days").value(730))
                .andExpect(jsonPath("$.data.points.length()").value(0));
        mvc.perform(get("/api/monitoring/domain/7/trend?days=0").session(session("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.days").value(1));
    }

    @Test
    @DisplayName("GET /domain/{id}/trend IDOR: başka takımın izlemesi ve olmayan kayıt 404 (varlık sızdırmaz)")
    void domainTrend_foreignTeam_notFound() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setTeamId(2L);
        when(domainMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));
        mvc.perform(get("/api/monitoring/domain/9/trend").session(s)).andExpect(status().isNotFound());
        when(domainMonitorRepo.findById(10L)).thenReturn(Optional.empty());
        mvc.perform(get("/api/monitoring/domain/10/trend").session(session("ADMIN"))).andExpect(status().isNotFound());
    }

    // ── Süre-bitişi hatırlatmaları (2026-09-22, madde E) ─────────────────────────────

    @Test
    @DisplayName("GET /domain/{id}/reminders: izlemenin eşikleri + gönderilenler; yabancı takım 404")
    void domainReminders_listsThresholdsAndItems() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setTeamId(1L); m.setThresholdsCsv("30,7");
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(domainReminders.history(7L)).thenReturn(List.of(java.util.Map.of("id", 1L, "threshold_days", 30, "status", "SENT")));

        mvc.perform(get("/api/monitoring/domain/7/reminders").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.thresholds[0]").value(30))
                .andExpect(jsonPath("$.data.thresholds[1]").value(7))
                .andExpect(jsonPath("$.data.items[0].status").value("SENT"));

        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(2L));
        mvc.perform(get("/api/monitoring/domain/7/reminders").session(s)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("2026-11-15 GET /domain/{id}/reminders: YALNIZ paylaşımla okuyan kişi hatırlatmanın alıcı ADRESLERİNİ görmez (adet kalır); kendi takımı görür")
    void domainReminders_grantOnlyReader_recipientsMasked() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setTeamId(5L); m.setThresholdsCsv("30,7");
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", 1L); row.put("threshold_days", 30); row.put("status", "SENT");
        row.put("recipients", "ops@example.com,ayse.yilmaz@example.com"); row.put("push_queued", 2);
        when(domainReminders.history(7L)).thenReturn(List.of(row));

        MockHttpSession g = session("USER");
        g.setAttribute("teamId", 9L);
        g.setAttribute("viewTeamIds", List.of(9L));
        g.setAttribute("memberTeamIds", List.of(9L));
        g.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(5L)));
        mvc.perform(get("/api/monitoring/domain/7/reminders").session(g))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].recipients").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].recipient_count").value(2))
                .andExpect(jsonPath("$.data.items[0].push_queued").value(2))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("ayse.yilmaz"))));

        MockHttpSession own = session("USER");
        own.setAttribute("teamId", 5L);
        own.setAttribute("viewTeamIds", List.of(5L));
        own.setAttribute("memberTeamIds", List.of(5L));
        mvc.perform(get("/api/monitoring/domain/7/reminders").session(own))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].recipients").value("ops@example.com,ayse.yilmaz@example.com"));
    }

    @Test
    @DisplayName("POST /domain/{id}/check: elle kontrol eşik HATIRLATMASINI TETİKLEMEZ (2026-09-29; hatırlatma zamanlanmış turun işi)")
    void domainCheck_doesNotEvaluateReminders() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setTeamId(1L); m.setActive(true);
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        java.util.Map<String, Object> r = new java.util.HashMap<>(java.util.Map.of("status", "OK", "days_remaining", 12, "expiry_date", "2026-10-04T00:00:00Z"));
        when(domainChecker.checkManual(any())).thenReturn(r);

        mvc.perform(post("/api/monitoring/domain/7/check").session(session("ADMIN"))).andExpect(status().isOk());
        // K-1: elle yol ELLE kontrol çağırır (manual=true satır) — zamanlanmış tabanı tüketen check() DEĞİL.
        verify(domainChecker, never()).check(any());
        verify(domainReminders, never()).evaluate(any(), any());
        verify(schedulerService).evaluateDomainAlarmsNow(eq(m), eq(r));   // elle değerlendirme (yalnız kapanış) yine koşar
    }

    // ── Yenileme planı (2026-09-22, madde H) ──────────────────────────────────────────

    @Test
    @DisplayName("POST /domain/{id}/renewal-plan: tarih doğrulanır, servis plan anındaki bitişle çağrılır; satır plan alanlarını döner")
    void domainRenewalPlan_post() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(7L); m.setDomain("a.example.com"); m.setName("A"); m.setTeamId(1L); m.setActive(true);
        when(domainMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        com.sitemonitor.model.DomainCheck last = new com.sitemonitor.model.DomainCheck();
        last.setMonitorId(7L); last.setSource("RDAP"); last.setExpiryDate("2026-11-22T00:00:00Z"); last.setStatus("OK");
        when(domainCheckRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(7L, "NONE")).thenReturn(Optional.of(last));
        when(domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.of(last));
        when(domainRenewalPlans.plan(any(), eq(FUTURE_PLAN_DATE), eq("not"), eq("2026-11-22T00:00:00Z"), any())).thenAnswer(i -> {
            com.sitemonitor.model.DomainMonitor x = i.getArgument(0);
            x.setRenewalPlannedAt(FUTURE_PLAN_DATE); x.setRenewalPlannedByName("Ops"); x.setRenewalPlannedNote("not");
            return x;
        });

        mvc.perform(post("/api/monitoring/domain/7/renewal-plan").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"" + FUTURE_PLAN_DATE + "\",\"note\":\"not\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.renewal_planned_at").value(FUTURE_PLAN_DATE))
                .andExpect(jsonPath("$.data.renewal_planned_by").value("Ops"))
                .andExpect(jsonPath("$.data.renewal_overdue").value(false));
        // Denetim izi (AuditCoverageTest kapısı, regresyon 62): plan koyma MONITOR_RENEWAL_PLANNED yazar
        verify(auditService).recordAction(eq("MONITOR_RENEWAL_PLANNED"), any(jakarta.servlet.http.HttpSession.class), eq("DOMAIN_MONITOR"), eq("7"), any(), any());

        mvc.perform(post("/api/monitoring/domain/7/renewal-plan").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"date\":\"15.10.2026\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("DELETE /domain/{id}/renewal-plan: yabancı takım 404; görüntüleyen ama yönetemeyen 403")
    void domainRenewalPlan_scope() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(9L); m.setDomain("x.example.com"); m.setTeamId(2L);
        when(domainMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", java.util.List.of(1L));
        mvc.perform(delete("/api/monitoring/domain/9/renewal-plan").session(s)).andExpect(status().isNotFound());

        MockHttpSession v = sessionWithTeam("USER", 1L);
        v.setAttribute("viewTeamIds", java.util.List.of(1L, 2L));
        mvc.perform(delete("/api/monitoring/domain/9/renewal-plan").session(v)).andExpect(status().isForbidden());
    }

    // ═══════════ Zaman aşımı tavanı (prod kapısı 2026-09-25, Y-3 / N3) ═══════════
    // timeoutMs yazma yollarında üst sınırsızdı: 2147483647 (~24 gün) + bağlantıyı kabul edip yanıt vermeyen
    // hedef, sweep iş parçacığını takıp TÜM takımların alarm hattını durduruyordu. Tavan [1000, 120000].

    private Integer savedKeywordTimeout(String method, String path, String body) throws Exception {
        org.mockito.Mockito.clearInvocations(keywordMonitorRepo);
        mvc.perform(("POST".equals(method) ? post(path) : put(path)).session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.KeywordMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.KeywordMonitor.class);
        verify(keywordMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
        return cap.getValue().getTimeoutMs();
    }

    private Integer savedHttpTimeout(String method, String path, String body) throws Exception {
        org.mockito.Mockito.clearInvocations(httpMonitorRepo);
        mvc.perform(("POST".equals(method) ? post(path) : put(path)).session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
        return cap.getValue().getTimeoutMs();
    }

    @Test
    @DisplayName("kw §5.1 / B13: POST/PUT /keyword timeoutMs 1–60 sn — dışı 400 timeoutMs (sessiz kırpma yok); kayıtlı eski değer aynen gelirse doğrulanmaz")
    void keyword_timeoutValidatedOnCreateAndUpdate() throws Exception {
        when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); if (k.getId() == null) k.setId(11L); return k; });
        String base = "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://x.example.com\",\"keyword\":\"foo\",\"teamId\":3,";
        for (String bad : new String[] { "2147483647", "60001", "999", "5" }) {
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(base + "\"timeoutMs\":" + bad + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("timeoutMs"));
        }
        assertThat(savedKeywordTimeout("POST", "/api/monitoring/keyword", base + "\"timeoutMs\":60000}")).isEqualTo(60_000);
        assertThat(savedKeywordTimeout("POST", "/api/monitoring/keyword", base + "\"timeoutMs\":1000}")).isEqualTo(1_000);

        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(7L); m.setUrl("https://x.example.com"); m.setKeyword("foo"); m.setActive(true);
        m.setTimeoutMs(120_000);   // eski sürümün izin verdiği değer
        when(keywordMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(7L)).thenReturn(Optional.empty());
        // form kayıtlı değeri aynen geri gönderir → doğrulanmaz, kayıt korunur (çalışmada 60 sn'ye kırpılır)
        assertThat(savedKeywordTimeout("PUT", "/api/monitoring/keyword/7", "{\"timeoutMs\":120000}")).isEqualTo(120_000);
        mvc.perform(put("/api/monitoring/keyword/7").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"timeoutMs\":90000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("timeoutMs"));
        assertThat(savedKeywordTimeout("PUT", "/api/monitoring/keyword/7", "{\"timeoutMs\":15000}")).isEqualTo(15_000);
    }

    @Test
    @DisplayName("Y-3: POST/PUT /http timeoutMs tavanlanır — 2147483647 → 120000, 5 → 1000")
    void http_timeoutClampedOnCreateAndUpdate() throws Exception {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); if (h.getId() == null) h.setId(31L); return h; });
        String base = "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://tavan.example.com\",\"teamId\":3,";
        assertThat(savedHttpTimeout("POST", "/api/monitoring/http", base + "\"timeoutMs\":2147483647}")).isEqualTo(120_000);
        assertThat(savedHttpTimeout("POST", "/api/monitoring/http", base + "\"timeoutMs\":5}")).isEqualTo(1_000);

        var m = new com.sitemonitor.model.HttpMonitor();
        m.setId(1L); m.setUrl("https://tavan.example.com/"); m.setActive(true); m.setTeamId(3L);
        when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
        assertThat(savedHttpTimeout("PUT", "/api/monitoring/http/1", "{\"timeoutMs\":2147483647}")).isEqualTo(120_000);
        assertThat(savedHttpTimeout("PUT", "/api/monitoring/http/1", "{\"timeoutMs\":5}")).isEqualTo(1_000);
    }

    @Test
    @DisplayName("N3: kaydetmeden test uçları (port/keyword/ping/http/page) da timeoutMs'i tavanlar")
    void testEndpoints_clampTimeout() throws Exception {
        String huge = "\"timeoutMs\":2147483647";
        when(portChecker.check(anyString(), anyInt(), anyInt(), anyString(), any(), any(), anyString(), anyBoolean()))
                .thenReturn(java.util.Map.of("open", true));
        mvc.perform(post("/api/monitoring/port/test").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"host\":\"svc.example.com\",\"port\":443," + huge + "}"))
                .andExpect(status().isOk());
        verify(portChecker).check(anyString(), anyInt(), eq(120_000), anyString(), any(), any(), anyString(), anyBoolean());

        when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class)))
                .thenReturn(new java.util.HashMap<>(java.util.Map.of("count", 1)));
        mvc.perform(post("/api/monitoring/keyword/test").session(session("USER"))
                        .contentType("application/json")
                        .content("{\"url\":\"https://x.example.com\",\"keyword\":\"a\"," + huge + "}"))
                .andExpect(status().isOk());
        // kw §5.1: anahtar kelime zaman aşımı 1–60 sn (test ucu 120 sn tavanından sonra 60 sn'ye kırpılır)
        verify(keywordChecker).check(argThat((com.sitemonitor.service.keyword.KeywordCheckSpec sp) -> sp.effectiveTimeoutMs() == 60_000));

        when(pingChecker.check(anyString(), anyString(), anyInt(), anyInt())).thenReturn(java.util.Map.of("up", true));
        mvc.perform(post("/api/monitoring/ping/test").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"host\":\"svc.example.com\",\"timeoutMs\":5}"))
                .andExpect(status().isOk());
        verify(pingChecker).check(anyString(), anyString(), anyInt(), eq(1_000));

        when(httpChecker.check(anyString(), anyString(), anyString(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenReturn(java.util.Map.of("ok", true, "http_status", 200));
        mvc.perform(post("/api/monitoring/http/test").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"url\":\"https://x.example.com\"," + huge + "}"))
                .andExpect(status().isOk());
        verify(httpChecker).check(anyString(), anyString(), anyString(), eq(120_000), anyBoolean(), anyBoolean(), anyBoolean());

        when(pageChecker.test(anyString(), anyInt(), anyBoolean())).thenReturn(
                new com.sitemonitor.service.PageCheckerService.PageCheckResult(
                        "OK", true, 200, 12L, 3, 0, 0, 0, 1, null, null, null, List.of()));
        mvc.perform(post("/api/monitoring/page/test").session(session("ADMIN"))
                        .contentType("application/json")
                        .content("{\"url\":\"https://x.example.com\"," + huge + "}"))
                .andExpect(status().isOk());
        verify(pageChecker).test(anyString(), eq(120_000), anyBoolean());
    }

    @Test
    @DisplayName("N1: aynı oturumda süren bir HTTP/Keyword testi varken ikinci istek 429 alır, denetleyici KOŞMAZ; yuva sonra boşalır")
    void testEndpoints_oneInFlightPerSession() throws Exception {
        MockHttpSession s = session("ADMIN");
        when(httpChecker.check(anyString(), anyString(), anyString(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenReturn(java.util.Map.of("ok", true, "http_status", 200));
        when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class)))
                .thenReturn(new java.util.HashMap<>(java.util.Map.of("count", 1)));

        MonitoringController.TEST_IN_FLIGHT.add(MonitoringController.testSlot(s, "http"));
        MonitoringController.TEST_IN_FLIGHT.add(MonitoringController.testSlot(s, "keyword"));
        try {
            mvc.perform(post("/api/monitoring/http/test").session(s).contentType("application/json")
                            .content("{\"url\":\"https://x.example.com\"}"))
                    .andExpect(status().isTooManyRequests());
            mvc.perform(post("/api/monitoring/keyword/test").session(s).contentType("application/json")
                            .content("{\"url\":\"https://x.example.com\",\"keyword\":\"a\"}"))
                    .andExpect(status().isTooManyRequests());
            verify(httpChecker, never()).check(anyString(), anyString(), anyString(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean());
            verify(keywordChecker, never()).check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class));
            // BAŞKA oturum etkilenmez.
            mvc.perform(post("/api/monitoring/http/test").session(session("ADMIN")).contentType("application/json")
                            .content("{\"url\":\"https://x.example.com\"}"))
                    .andExpect(status().isOk());
        } finally {
            MonitoringController.TEST_IN_FLIGHT.remove(MonitoringController.testSlot(s, "http"));
            MonitoringController.TEST_IN_FLIGHT.remove(MonitoringController.testSlot(s, "keyword"));
        }
        // Yuva boşaldıktan sonra aynı oturum yeniden test edebilir; tamamlanan istek yuvayı geri bırakır.
        mvc.perform(post("/api/monitoring/http/test").session(s).contentType("application/json")
                        .content("{\"url\":\"https://x.example.com\"}"))
                .andExpect(status().isOk());
        assertThat(MonitoringController.TEST_IN_FLIGHT).isEmpty();
    }

    // ── Standalone DNS/Port: SİLİNMİŞ ≠ DURAKLATILMIŞ (2026-09-27, kullanıcı kararı) ──────────────────────
    // Eskiden silme ile duraklatma aynı durumu yazıyordu (active=false) ve liste standalone satırları active=true ile
    // süzüyordu: duraklatılan standalone izleme listeden kayboluyor, kullanıcı onu göremiyor ve sürdüremiyordu.

    private com.sitemonitor.model.PortMonitor standalonePort(long id, String host, boolean active, String deletedAt) {
        com.sitemonitor.model.PortMonitor m = inventoryPort(id, host, 3L);
        m.setStandalone(true); m.setActive(active); m.setDeletedAt(deletedAt);
        return m;
    }

    @Test
    @DisplayName("SOFT-DELETE: GET /port — DURAKLATILMIŞ standalone izleme listede (active=false) görünür")
    void listPort_pausedStandaloneIsListed() throws Exception {
        com.sitemonitor.model.PortMonitor paused = standalonePort(41L, "durdu.example.com", false, null);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());
        when(portMonitorRepo.findAll()).thenReturn(List.of(paused));
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(paused));
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.host=='durdu.example.com')].active").value(org.hamcrest.Matchers.contains(false)));
    }

    @Test
    @DisplayName("SOFT-DELETE: GET /dns — DURAKLATILMIŞ standalone izleme listede (active=false) görünür")
    void listDns_pausedStandaloneIsListed() throws Exception {
        com.sitemonitor.model.DnsMonitor paused = standaloneDns(42L);
        paused.setDomain("durdu.example.com");
        paused.setActive(false);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());
        when(dnsMonitorRepo.findAll()).thenReturn(List.of(paused));
        when(dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(paused));

        mvc.perform(get("/api/monitoring/dns").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.domain=='durdu.example.com')].active").value(org.hamcrest.Matchers.contains(false)));
    }

    @Test
    @DisplayName("KALICI SİLME (2026-10-07): DELETE /port — bağımsız satır servisle KALICI silinir; envanter-türevi yalnız duraklar")
    void deletePort_standalonePermanent_derivedOnlyPaused() throws Exception {
        com.sitemonitor.model.PortMonitor standalone = standalonePort(43L, "sil.example.com", true, null);
        when(portMonitorRepo.findById(43L)).thenReturn(Optional.of(standalone));
        when(portMonitorRepo.findById(44L)).thenReturn(Optional.of(inventoryPort(44L, "turev.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(delete("/api/monitoring/port/43").session(session("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.permanent").value(true));
        mvc.perform(delete("/api/monitoring/port/44").session(session("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.permanent").value(false));

        verify(permanentDeletion).deleteStandalonePort(standalone);   // alarmlar + seri + satır (PermanentDeletionServiceTest)
        verify(permanentDeletion, never()).deleteStandalonePort(org.mockito.ArgumentMatchers.argThat(p -> p.getId() == 44L));
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        verify(portMonitorRepo).save(cap.capture());   // YALNIZ türev satır (duraklatma); bağımsız satıra yumuşak silme yazılmaz
        assertThat(cap.getValue().getId()).isEqualTo(44L);
        assertThat(cap.getValue().getActive()).isFalse();
        assertThat(cap.getValue().getDeletedAt()).as("envanter-türevi yalnız duraklar").isNull();
    }

    @Test
    @DisplayName("KALICI SİLME (2026-10-07): DELETE /dns — bağımsız satır servisle silinir; envanter-türevi yalnız duraklar")
    void deleteDns_standalonePermanent_derivedOnlyPaused() throws Exception {
        com.sitemonitor.model.DnsMonitor standalone = standaloneDns(45L);
        com.sitemonitor.model.DnsMonitor derived = standaloneDns(46L);
        derived.setStandalone(false);
        when(dnsMonitorRepo.findById(45L)).thenReturn(Optional.of(standalone));
        when(dnsMonitorRepo.findById(46L)).thenReturn(Optional.of(derived));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(delete("/api/monitoring/dns/45").session(session("ADMIN"))).andExpect(status().isOk());
        mvc.perform(delete("/api/monitoring/dns/46").session(session("ADMIN"))).andExpect(status().isOk());

        verify(permanentDeletion).deleteStandaloneDns(standalone);
        verify(permanentDeletion, never()).deleteStandaloneDns(derived);
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getId()).isEqualTo(46L);
        assertThat(cap.getValue().getActive()).isFalse();
        assertThat(cap.getValue().getDeletedAt()).isNull();
    }

    // ── ALERTS-7 / ALERTS-9 (2026-10-22): türev Port/DNS silmesi ve kapatılan DNS denetimleri alarmı kapatır ────────────────

    @SuppressWarnings("unchecked")
    private static boolean ownerOf(Object ctx, long monitorId) {
        java.util.Map<String, Object> m = (java.util.Map<String, Object>) ctx;
        return m != null && m.get("monitor_id") instanceof Number n && n.longValue() == monitorId && !m.containsKey("team_id");
    }

    @Test
    @DisplayName("ALERTS-7: envanter-türevi Port silmesi (= duraklatma) BU izlemenin açık PORT alarmlarını sessizce kapatır")
    void deletePort_derived_closesOwnAlarms() throws Exception {
        when(portMonitorRepo.findById(44L)).thenReturn(Optional.of(inventoryPort(44L, "turev.example.com", 3L)));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(delete("/api/monitoring/port/44").session(session("ADMIN"))).andExpect(status().isOk());

        verify(escalationService).resolveOpenAlertsSilently(eq("turev.example.com"),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_PORT_DOWN,
                        com.sitemonitor.service.EscalationService.TYPE_PORT_SLOW)),
                eq("Sistem (izleme duraklatıldı)"), org.mockito.ArgumentMatchers.argThat(c -> ownerOf(c, 44L)));
    }

    @Test
    @DisplayName("ALERTS-7: envanter-türevi DNS silmesi (= duraklatma) BU izlemenin açık DNS alarmlarını sessizce kapatır")
    void deleteDns_derived_closesOwnAlarms() throws Exception {
        com.sitemonitor.model.DnsMonitor derived = standaloneDns(46L);
        derived.setStandalone(false);
        when(dnsMonitorRepo.findById(46L)).thenReturn(Optional.of(derived));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(delete("/api/monitoring/dns/46").session(session("ADMIN"))).andExpect(status().isOk());

        verify(escalationService).resolveOpenAlertsSilently(eq("own.example.com"),
                org.mockito.ArgumentMatchers.argThat(t -> t.contains(com.sitemonitor.service.EscalationService.TYPE_DNS_FAILURE)
                        && t.contains(com.sitemonitor.service.EscalationService.TYPE_DNS_UNEXPECTED)),
                eq("Sistem (izleme duraklatıldı)"), org.mockito.ArgumentMatchers.argThat(c -> ownerOf(c, 46L)));
    }

    @Test
    @DisplayName("ALERTS-9: DNS beklenen-değer kilidi ve yayılım denetimi KAPATILINCA açık DNS_UNEXPECTED / DNS_INCONSISTENT sessizce kapanır")
    void updateDns_disabledChecks_closeTheirAlarms() throws Exception {
        com.sitemonitor.model.DnsMonitor m = standaloneDns(47L);
        m.setExpectedValue("1.2.3.4"); m.setPropagationCheck(true);
        when(dnsMonitorRepo.findById(47L)).thenReturn(Optional.of(m));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/dns/47").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"expectedValue\":\"\",\"propagationCheck\":false}"))
                .andExpect(status().isOk());

        verify(escalationService).resolveOpenAlertsSilently(eq("own.example.com"),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_DNS_UNEXPECTED)), anyString(), any());
        verify(escalationService).resolveOpenAlertsSilently(eq("own.example.com"),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_DNS_INCONSISTENT)), anyString(), any());
    }

    @Test
    @DisplayName("ALERTS-9: denetimler açık kalırsa (ya da değer değişirse) alarm KAPATILMAZ")
    void updateDns_checksStillOn_noClose() throws Exception {
        com.sitemonitor.model.DnsMonitor m = standaloneDns(48L);
        m.setExpectedValue("1.2.3.4"); m.setPropagationCheck(true);
        when(dnsMonitorRepo.findById(48L)).thenReturn(Optional.of(m));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/dns/48").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"expectedValue\":\"5.6.7.8\",\"propagationCheck\":true}"))
                .andExpect(status().isOk());

        verify(escalationService, never()).resolveOpenAlertsSilently(anyString(),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_DNS_UNEXPECTED)), anyString(), any());
        verify(escalationService, never()).resolveOpenAlertsSilently(anyString(),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_DNS_INCONSISTENT)), anyString(), any());
    }

    // ── DNS beklenen değerde ağ aralığı (CIDR, 2026-11-18) ───────────────────────────────────────────────────────

    private org.springframework.test.web.servlet.ResultActions postDns(String json) throws Exception {
        org.mockito.Mockito.doReturn(Optional.empty()).when(dnsMonitorRepo)
                .findFirstByDomainAndRecordTypeAndStandaloneTrueAndDeletedAtIsNull(anyString(), anyString());
        org.mockito.Mockito.doAnswer(inv -> {   // doAnswer: döngüde yeniden kurulurken önceki cevap null ile çağrılmaz
            com.sitemonitor.model.DnsMonitor d = inv.getArgument(0);
            if (d.getId() == null) d.setId(97L);
            return d;
        }).when(dnsMonitorRepo).save(any());
        // grup + etiket zorunlu (2026-09-18) — aralık kuralını sınamak için gövdeye eklenir
        String body = "{\"groupName\":\"Grup A\",\"tags\":\"t1\"," + json.substring(1);
        return mvc.perform(post("/api/monitoring/dns").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    @DisplayName("CIDR: A kaydında aralık + tek adres karışık liste kaydedilir")
    void createDns_cidrExpected_saved() throws Exception {
        postDns("{\"domain\":\"cdn.example.com\",\"recordType\":\"A\",\"teamId\":3,"
                + "\"expectedValue\":\"188.114.96.0/20\\n203.0.113.9\"}")
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsMonitor.class);
        verify(dnsMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getExpectedValue()).isEqualTo("188.114.96.0/20\n203.0.113.9");
    }

    @Test
    @DisplayName("CIDR: yanlış aile, çok geniş aralık, adres dışı kayıt tipi, bozuk aralık → 400 expectedValue, kayıt yok")
    void createDns_invalidCidr_rejectedUnderField() throws Exception {
        String[][] cases = {
                { "AAAA", "188.114.96.0/20", "IPv6" },
                { "A", "10.0.0.0/4", "/8" },
                { "MX", "10.0.0.0/8", "A ve AAAA" },
                { "A", "188.114.96/20", "188.114.96/20" },
        };
        for (String[] c : cases) {
            postDns("{\"domain\":\"cdn.example.com\",\"recordType\":\"" + c[0] + "\",\"teamId\":3,"
                    + "\"expectedValue\":\"" + c[1] + "\"}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("expectedValue"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(c[2])));
        }
        verify(dnsMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("CIDR: TXT değerindeki eğik çizgi aralık sayılmaz (değer satırları doğrulanmaz)")
    void createDns_txtValueWithSlash_allowed() throws Exception {
        postDns("{\"domain\":\"spf.example.com\",\"recordType\":\"TXT\",\"teamId\":3,"
                + "\"expectedValue\":\"v=spf1 ip4:10.0.0.0/8 -all\"}")
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("CIDR güncelleme: değişmeyen eski liste yeniden doğrulanmaz; tip değişince aralık yeni tiple doğrulanır")
    void updateDns_cidrValidatedOnlyWhenChanged() throws Exception {
        com.sitemonitor.model.DnsMonitor legacy = standaloneDns(49L);
        legacy.setExpectedValue("10.0.0.0/4");                                     // eski sürümde kaydedilmiş geniş aralık
        when(dnsMonitorRepo.findById(49L)).thenReturn(Optional.of(legacy));
        when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        mvc.perform(put("/api/monitoring/dns/49").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Yeni ad\",\"expectedValue\":\"10.0.0.0/4\"}"))
                .andExpect(status().isOk());

        com.sitemonitor.model.DnsMonitor cdn = standaloneDns(50L);
        cdn.setExpectedValue("188.114.96.0/20");
        when(dnsMonitorRepo.findById(50L)).thenReturn(Optional.of(cdn));
        mvc.perform(put("/api/monitoring/dns/50").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"recordType\":\"AAAA\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("expectedValue"));
        mvc.perform(put("/api/monitoring/dns/50").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"expectedValue\":\"188.114.96.0/20\\n2a06:98c0::/29\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("2a06:98c0::/29")));
        assertThat(cdn.getExpectedValue()).as("reddedilen istek kaydı değiştirmez").isEqualTo("188.114.96.0/20");
    }

    @Test
    @DisplayName("CIDR test: bozuk aralık sorgu yapmadan 400; geçerli aralık içindeki adres beklenmeyen sayılmaz")
    void testDns_cidr() throws Exception {
        mvc.perform(post("/api/monitoring/dns/test").session(session("USER"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"x.com\",\"recordType\":\"A\",\"expectedValue\":\"1.2.3.4/40\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("expectedValue"));
        verify(dnsChecker, never()).check(anyString(), anyString());

        when(dnsChecker.check(eq("x.com"), eq("A"))).thenReturn(
                java.util.Map.of("success", true, "values", List.of("188.114.96.5", "188.114.97.5"), "response_ms", 20L));
        mvc.perform(post("/api/monitoring/dns/test").session(session("USER"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"x.com\",\"recordType\":\"A\",\"expectedValue\":\"188.114.96.0/20\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unexpected").isEmpty());
    }

    @Test
    @DisplayName("SOFT-DELETE: duraklatılmış standalone SÜRDÜRÜLÜR (PUT active=true); SİLİNMİŞ satır 404 — sürdürülemez, çalıştırılamaz, silinemez")
    void pausedResumes_deletedIsNotFoundEverywhere() throws Exception {
        when(portMonitorRepo.findById(46L)).thenReturn(Optional.of(standalonePort(46L, "durdu.example.com", false, null)));
        when(portMonitorRepo.findById(47L)).thenReturn(Optional.of(standalonePort(47L, "silindi.example.com", false, "2026-09-01T00:00:00")));
        when(portMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        String resume = "{\"active\":true}";

        mvc.perform(put("/api/monitoring/port/46").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(resume))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        mvc.perform(put("/api/monitoring/port/47").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(resume))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/monitoring/port/47/check").session(session("ADMIN"))).andExpect(status().isNotFound());
        mvc.perform(delete("/api/monitoring/port/47").session(session("ADMIN"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/monitoring/port/47/history").session(session("ADMIN"))).andExpect(status().isNotFound());

        com.sitemonitor.model.DnsMonitor deletedDns = standaloneDns(48L);
        deletedDns.setActive(false);
        deletedDns.setDeletedAt("2026-09-01T00:00:00");
        when(dnsMonitorRepo.findById(48L)).thenReturn(Optional.of(deletedDns));
        mvc.perform(put("/api/monitoring/dns/48").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(resume))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/monitoring/dns/48/check").session(session("ADMIN"))).andExpect(status().isNotFound());

        // Yalnız duraklatılmış satır kaydedildi; silinmiş satıra hiçbir yazım yok.
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        verify(portMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getId()).isEqualTo(46L);
        verify(dnsMonitorRepo, never()).save(any());
        verify(portChecker, never()).check(any(com.sitemonitor.model.PortMonitor.class));
    }

    @Test
    @DisplayName("SOFT-DELETE: PUT /port — host:port'u DURAKLATILMIŞ bir standalone kopyayla aynı yapmak 400 (görünür mükerrer)")
    void updatePort_toPausedDuplicate_blocked() throws Exception {
        when(portMonitorRepo.findById(49L)).thenReturn(Optional.of(standalonePort(49L, "a.example.com", true, null)));
        when(portMonitorRepo.existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNullAndIdNot("durdu.example.com", 443, 49L))
                .thenReturn(true);

        mvc.perform(put("/api/monitoring/port/49").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"host\":\"durdu.example.com\",\"port\":443}"))
                .andExpect(status().isBadRequest());
        verify(portMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("SOFT-DELETE: POST /port — duraklatılmış kopya 400 'sürdürün'; silinmiş kopya engel değil → YENİ satır")
    void createPort_pausedBlocks_deletedDoesNot() throws Exception {
        String body = "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"tekrar.example.com\",\"port\":8443,\"teamId\":3}";
        when(portMonitorRepo.existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull("tekrar.example.com", 8443))
                .thenReturn(true);
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("duraklatılmış")));
        verify(portMonitorRepo, never()).save(any());

        // Silinmiş satır ne "aktif" ne "duraklatılmış" sorgusuna girer → ekleme serbest, yeni satır açılır.
        when(portMonitorRepo.existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull("tekrar.example.com", 8443))
                .thenReturn(false);
        java.util.concurrent.atomic.AtomicReference<Long> idAtSave = new java.util.concurrent.atomic.AtomicReference<>(-1L);
        when(portMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.PortMonitor p = i.getArgument(0); idAtSave.set(p.getId()); p.setId(900L); return p; });
        mvc.perform(post("/api/monitoring/port").session(session("ADMIN"))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortMonitor.class);
        verify(portMonitorRepo).save(cap.capture());
        assertThat(idAtSave.get()).as("YENİ satır (silinmiş satır canlandırılmaz)").isNull();
        assertThat(cap.getValue().getDeletedAt()).isNull();
        assertThat(cap.getValue().getActive()).isTrue();
    }

    // ── GET /confirmations kapsamı (A4, 2026-09-28) ─────────────────────────────────────────
    // Teyit zincirleri bellekte takımsız tutulur; uç süzmeden döndürüyordu → monitoring.read taşıyan
    // herkes her takımın o an düşen hedeflerini görüyordu.

    private static java.util.Map<String, Object> confirmRow(String key) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("alert_type", "HTTP_DOWN"); m.put("domain", key); m.put("attempt", 1); m.put("total_attempts", 3);
        return m;
    }

    @Test
    @DisplayName("A4 /confirmations: kapsamlı USER yalnız kendi takımının (UG dâhil) anahtarlarını görür; global admin hepsini")
    void confirmations_scopedToViewer() throws Exception {
        when(monitoringOutageService.activeConfirmations(any())).thenReturn(List.of(
                confirmRow("https://a.example.com/"), confirmRow("https://b.example.com/"), confirmRow("ug.example.com")));
        when(alertKeyOwnership.viewerTeams(any())).thenReturn(java.util.Map.of(
                "https://a.example.com/", java.util.Set.of(5L),
                "https://b.example.com/", java.util.Set.of(9L),
                "ug.example.com", java.util.Set.of(9L, 5L)));   // SY 9, UG 5

        mvc.perform(get("/api/monitoring/confirmations").session(sessionScoped(5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].domain").value("https://a.example.com/"))
                .andExpect(jsonPath("$.data[1].domain").value("ug.example.com"));

        MockHttpSession scopedAdmin = session("ADMIN");   // kapsamlı müdür: rol ADMIN ama takım 2
        scopedAdmin.setAttribute("viewTeamIds", List.of(2L));
        scopedAdmin.setAttribute("manageTeamIds", List.of(2L));
        mvc.perform(get("/api/monitoring/confirmations").session(scopedAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        mvc.perform(get("/api/monitoring/confirmations").session(session("ADMIN")))   // global admin
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));
    }

    @Test
    @DisplayName("A4 /confirmations: sahiplik çözümü düşerse global olmayana BOŞ liste (kapalı-güvenli); boş zincirde sorgu yok")
    void confirmations_failClosed_andNoLookupWhenEmpty() throws Exception {
        when(monitoringOutageService.activeConfirmations(any())).thenReturn(List.of(confirmRow("https://a.example.com/")));
        when(alertKeyOwnership.viewerTeams(any())).thenThrow(new RuntimeException("db down"));
        mvc.perform(get("/api/monitoring/confirmations").session(sessionScoped(5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        org.mockito.Mockito.reset(alertKeyOwnership);
        when(monitoringOutageService.activeConfirmations(any())).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/confirmations").session(sessionScoped(5L)))
                .andExpect(status().isOk());
        verify(alertKeyOwnership, never()).viewerTeams(any());
    }

    @Test
    @DisplayName("3-2 /confirmations: takipçi listesi (ActiveConfirmationsService) varsa satırlar ondan gelir — aynı kapsam süzgeci, "
            + "alan adı süzgeci kırpılmış iletilir; servis yoksa (bugün) MOS belleği")
    void confirmations_followerListFromService() throws Exception {
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        com.sitemonitor.service.evalstate.ActiveConfirmationsService svc =
                org.mockito.Mockito.mock(com.sitemonitor.service.evalstate.ActiveConfirmationsService.class);
        when(svc.list(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(
                confirmRow("https://a.example.com/"), confirmRow("https://b.example.com/")));
        when(alertKeyOwnership.viewerTeams(any())).thenReturn(java.util.Map.of(
                "https://a.example.com/", java.util.Set.of(5L), "https://b.example.com/", java.util.Set.of(9L)));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "activeConfirmations", svc);
        try {
            mvc.perform(get("/api/monitoring/confirmations").param("domain", "  https://a.example.com/ ").session(sessionScoped(5L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].domain").value("https://a.example.com/"));
            verify(svc).list("https://a.example.com/");
            verify(monitoringOutageService, never()).activeConfirmations(any());
            mvc.perform(get("/api/monitoring/confirmations").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data.length()").value(2));
            verify(svc).list(null);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "activeConfirmations", null);
        }
    }

    // ══ Elle kontrol kapsamı (2026-09-29 prod olayı): liste satırının can_check bayrağı ═══════════════════════

    private static com.sitemonitor.model.HttpMonitor httpMon(long id, long teamId) {
        com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
        m.setId(id); m.setName("İzleme " + id); m.setUrl("https://h" + id + ".example.com"); m.setTeamId(teamId); m.setActive(true);
        return m;
    }

    @Test
    @DisplayName("Liste can_check: tetik ucunun kapısıyla AYNI kural — kapsamlı müdür yönettiği takımda true, gördüğü ama yönetmediği takımda false (ve o satırın tetiği 403)")
    void listHttp_canCheckMirrorsTriggerGate_scopedAdmin() throws Exception {
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(httpMon(1L, 2L), httpMon(2L, 3L)));
        when(httpMonitorRepo.findById(2L)).thenReturn(java.util.Optional.of(httpMon(2L, 3L)));
        MockHttpSession mudur = session("ADMIN");                      // AD müdürü: rol ADMIN ama takım kapsamlı
        mudur.setAttribute("viewTeamIds", List.of(2L, 3L));
        mudur.setAttribute("manageTeamIds", List.of(2L));
        mudur.setAttribute("teamId", 2L);

        mvc.perform(get("/api/monitoring/http").session(mudur))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[1].can_check").value(false));
        // Bayrak ile uç ayrışmaz: false işaretli satırın elle kontrolü sunucuda da reddedilir.
        mvc.perform(post("/api/monitoring/http/2/check").session(mudur))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Takım erişim paylaşımı (2026-10-12): satır bayrakları uç kapılarıyla aynı; VIEW tetiği 403, EXECUTE tetiği geçer; silme yalnız DELETE")
    void teamAccessGrant_rowFlagsMirrorGates() throws Exception {
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(httpMon(1L, 2L), httpMon(2L, 3L), httpMon(3L, 9L)));
        when(httpMonitorRepo.findById(1L)).thenReturn(java.util.Optional.of(httpMon(1L, 2L)));
        when(httpMonitorRepo.findById(2L)).thenReturn(java.util.Optional.of(httpMon(2L, 3L)));
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 5L);
        u.setAttribute("viewTeamIds", List.of(5L));
        u.setAttribute("memberTeamIds", List.of(5L));
        u.setAttribute("manageTeamIds", List.of());
        u.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(2L, 3L)));
        u.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, new java.util.ArrayList<>(List.of(2L)));

        mvc.perform(get("/api/monitoring/http").session(u))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))   // 9'un izlemesi görünmez
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[0].can_edit").value(false))
                .andExpect(jsonPath("$.data[0].can_delete").value(false))
                .andExpect(jsonPath("$.data[1].can_check").value(false));
        mvc.perform(post("/api/monitoring/http/2/check").session(u)).andExpect(status().isForbidden());
        mvc.perform(post("/api/monitoring/http/1/check").session(u)).andExpect(status().isOk());
        // Silme: EXECUTE / EDIT yetmez, yalnız DELETE
        u.setAttribute(SessionScope.ATTR_GRANT_EDIT, new java.util.ArrayList<>(List.of(2L)));
        mvc.perform(delete("/api/monitoring/http/1").session(u)).andExpect(status().isForbidden());
        u.setAttribute(SessionScope.ATTR_GRANT_DELETE, new java.util.ArrayList<>(List.of(2L)));
        mvc.perform(get("/api/monitoring/http").session(u))
                .andExpect(jsonPath("$.data[0].can_edit").value(true))
                .andExpect(jsonPath("$.data[0].can_delete").value(true));
        mvc.perform(delete("/api/monitoring/http/1").session(u)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("Takım erişim paylaşımı: EDIT paylaşımı izlemeyi DÜZENLER ama başka takıma TAŞIYAMAZ (kendi takımına da, paylaşan takıma itme de yok)")
    void teamAccessGrant_editCannotMoveTeams() throws Exception {
        com.sitemonitor.model.HttpMonitor shared = httpMon(1L, 2L);   // paylaşan takım 2'nin izlemesi
        com.sitemonitor.model.HttpMonitor mine = httpMon(4L, 5L);     // kullanıcının kendi takımı 5
        when(httpMonitorRepo.findById(1L)).thenReturn(Optional.of(shared));
        when(httpMonitorRepo.findById(4L)).thenReturn(Optional.of(mine));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        MockHttpSession u = session("USER");
        u.setAttribute("teamId", 5L);
        u.setAttribute("viewTeamIds", List.of(5L));
        u.setAttribute("memberTeamIds", List.of(5L));
        u.setAttribute("manageTeamIds", List.of());
        for (String a : List.of(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT)) {
            u.setAttribute(a, new java.util.ArrayList<>(List.of(2L)));
        }
        // Paylaşan takımın izlemesini kendi takımına çekmek: 403 (sessiz "kaydedildi" yok), hiçbir şey kaydedilmez
        mvc.perform(put("/api/monitoring/http/1").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Yeni ad\",\"teamId\":5}"))
                .andExpect(status().isForbidden());
        assertThat(shared.getTeamId()).isEqualTo(2L);
        // Kendi izlemesini paylaşan takıma itmek: 403, takım AYNI
        mvc.perform(put("/api/monitoring/http/4").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"teamId\":2}"))
                .andExpect(status().isForbidden());
        assertThat(mine.getTeamId()).isEqualTo(5L);
        verify(httpMonitorRepo, never()).save(any());
        // Takım alanı DEĞİŞMEDEN (aynı takım gönderilerek) düzenleme serbest
        mvc.perform(put("/api/monitoring/http/1").session(u)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Yeni ad\",\"teamId\":2}"))
                .andExpect(status().isOk());
        assertThat(shared.getName()).isEqualTo("Yeni ad");
        assertThat(shared.getTeamId()).isEqualTo(2L);
        // Paylaşımı olmayan çok takımlı üye kendi iki takımı arasında taşımaya devam eder (davranış aynı)
        MockHttpSession member = session("USER");
        member.setAttribute("teamId", 5L);
        member.setAttribute("viewTeamIds", List.of(5L, 6L));
        member.setAttribute("memberTeamIds", List.of(5L, 6L));
        member.setAttribute("manageTeamIds", List.of());
        mvc.perform(put("/api/monitoring/http/4").session(member)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"teamId\":6}"))
                .andExpect(status().isOk());
        assertThat(mine.getTeamId()).isEqualTo(6L);
    }

    @Test
    @DisplayName("Liste can_check: global yönetici her satırda true; salt okur (AUDIT) her satırda false")
    void listHttp_canCheck_globalAdminAndAuditor() throws Exception {
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(httpMon(1L, 2L), httpMon(2L, 3L)));
        mvc.perform(get("/api/monitoring/http").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[1].can_check").value(true));
        mvc.perform(get("/api/monitoring/http").session(session("AUDIT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(false))
                .andExpect(jsonPath("$.data[1].can_check").value(false));
    }

    @Test
    @DisplayName("Liste can_diagnose (2026-10-02, HTTP tanılama): can_check VE diagnostics.run/execute — EK alan, can_check değişmez")
    void listHttp_canDiagnose_requiresCanCheckAndPermission() throws Exception {
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(httpMon(1L, 2L), httpMon(2L, 3L)));
        MockHttpSession mudur = session("ADMIN");                      // kapsamlı müdür: takım 2'yi yönetir, 3'ü yalnız görür
        mudur.setAttribute("viewTeamIds", List.of(2L, 3L));
        mudur.setAttribute("manageTeamIds", List.of(2L));
        mudur.setAttribute("teamId", 2L);

        // İzin YOK → can_check true olan satırda bile false
        mvc.perform(get("/api/monitoring/http").session(mudur))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[0].can_diagnose").value(false))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(false));

        // İzin VAR → yalnız işletebildiği satırda true
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("diagnostics.run"), eq("execute")))
                .thenReturn(true);
        mvc.perform(get("/api/monitoring/http").session(mudur))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[0].can_diagnose").value(true))
                .andExpect(jsonPath("$.data[1].can_check").value(false))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(false));
        mvc.perform(get("/api/monitoring/http").session(session("ADMIN")))
                .andExpect(jsonPath("$.data[0].can_diagnose").value(true))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(true));
    }

    @Test
    @DisplayName("Q4: POST /dns/{id}/check elle kaydı manual=true işaretler — zamanlanmış değişiklik tabanı olmaz")
    void triggerDns_marksRecordManual() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(9L); m.setDomain("d.example.com"); m.setRecordType("A"); m.setTeamId(1L); m.setStandalone(true); m.setActive(true);
        when(dnsMonitorRepo.findById(9L)).thenReturn(Optional.of(m));
        when(dnsChecker.check("d.example.com", "A")).thenReturn(java.util.Map.of("success", true, "values", List.of("1.2.3.4")));
        when(dnsRecordRepo.save(any(com.sitemonitor.model.DnsRecord.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/dns/9/check").session(session("ADMIN"))).andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsRecord> rec =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsRecord.class);
        verify(dnsRecordRepo).save(rec.capture());
        org.assertj.core.api.Assertions.assertThat(rec.getValue().getManual()).isTrue();
    }

    @Test
    @DisplayName("K-1: Kayıt sekmesi live=true canlı sorgusu ELLE kontrol yapar (manual=true) — zamanlanmış tabanı tüketmez; live=false hiç sorgulamaz")
    void domainRegistration_liveUsesManualCheck() throws Exception {
        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(8L); m.setDomain("b.example.com"); m.setTeamId(1L); m.setActive(true);
        when(domainMonitorRepo.findById(8L)).thenReturn(Optional.of(m));
        when(domainChecker.checkManual(any())).thenReturn(new java.util.HashMap<>(java.util.Map.of("status", "OK")));

        mvc.perform(get("/api/monitoring/domain/8/registration").session(session("ADMIN"))).andExpect(status().isOk());
        verify(domainChecker, never()).checkManual(any());
        verify(domainChecker, never()).check(any());

        mvc.perform(get("/api/monitoring/domain/8/registration").param("live", "true").session(session("ADMIN")))
                .andExpect(status().isOk());
        verify(domainChecker).checkManual(m);
        verify(domainChecker, never()).check(any());
    }

    @Test
    @DisplayName("D-9: elle DNS kontrolü değişiklik görse de kalıcı satır DEĞİŞİKLİK OLAYI sayılmaz (changed/rotated=false, önceki değer kalır); yanıt gördüğünü söyler")
    void triggerDns_manualRowIsNotAChangeEvent() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(10L); m.setDomain("c.example.com"); m.setRecordType("A"); m.setTeamId(1L); m.setStandalone(true); m.setActive(true);
        when(dnsMonitorRepo.findById(10L)).thenReturn(Optional.of(m));
        com.sitemonitor.model.DnsRecord prev = new com.sitemonitor.model.DnsRecord();
        prev.setValue("5.6.7.8");
        when(dnsRecordRepo.findTopByMonitorIdAndValueNotOrderByCheckedAtDesc(10L, "")).thenReturn(Optional.of(prev));
        when(dnsChecker.check("c.example.com", "A")).thenReturn(java.util.Map.of("success", true, "values", List.of("1.2.3.4")));
        when(dnsRecordRepo.save(any(com.sitemonitor.model.DnsRecord.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/dns/10/check").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(true));

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsRecord> rec =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsRecord.class);
        verify(dnsRecordRepo).save(rec.capture());
        org.assertj.core.api.Assertions.assertThat(rec.getValue().getChanged()).isFalse();
        org.assertj.core.api.Assertions.assertThat(rec.getValue().getRotated()).isFalse();
        org.assertj.core.api.Assertions.assertThat(rec.getValue().getPreviousValue()).isEqualTo("5.6.7.8");
    }

    // ── Kontrol hata teşhisi (2026-10-05): elle kontrol uçları checker'ın neden + ayrıntısını zamanlanmış turla AYNI
    // biçimde kayda kopyalar; DNS geçmişinde "Başarısız sorgu" süzgeci + sayacı ("Değişenler" aynen kalır). ─────────────

    @Test
    @DisplayName("Hata teşhisi: POST /dns/{id}/check başarısız sorguda hata metni + nedeni kaydeder; value=''/changed=false/manual=true aynen")
    void triggerDns_failureStoresErrorAndReason() throws Exception {
        com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
        m.setId(12L); m.setDomain("nx.example.test"); m.setRecordType("A"); m.setTeamId(1L); m.setStandalone(true); m.setActive(true);
        when(dnsMonitorRepo.findById(12L)).thenReturn(Optional.of(m));
        java.util.Map<String, Object> r = new java.util.LinkedHashMap<>(java.util.Map.of("success", false, "values", List.of(), "error", "NXDOMAIN"));
        com.sitemonitor.service.failure.CheckFailureClassifier.forDnsRcode(3, "NXDOMAIN").with("record_type", "A").applyTo(r);
        when(dnsChecker.check("nx.example.test", "A")).thenReturn(r);
        when(dnsRecordRepo.save(any(com.sitemonitor.model.DnsRecord.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/dns/12/check").session(session("ADMIN"))).andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.sitemonitor.model.DnsRecord> rec =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DnsRecord.class);
        verify(dnsRecordRepo).save(rec.capture());
        var saved = rec.getValue();
        org.assertj.core.api.Assertions.assertThat(saved.getValue()).isEmpty();
        org.assertj.core.api.Assertions.assertThat(saved.getChanged()).isFalse();
        org.assertj.core.api.Assertions.assertThat(saved.getManual()).isTrue();
        org.assertj.core.api.Assertions.assertThat(saved.getError()).isEqualTo("NXDOMAIN");
        org.assertj.core.api.Assertions.assertThat(saved.getFailureReason()).isEqualTo("DNS_NXDOMAIN");
        org.assertj.core.api.Assertions.assertThat(saved.getFailureDetail()).contains("\"rcode\":\"NXDOMAIN\"");
        verify(dnsRecordRepo, never()).findTopByMonitorIdAndValueNotOrderByCheckedAtDesc(anyLong(), anyString());
    }

    @Test
    @DisplayName("Hata teşhisi: POST /port/{id}/check ve /ping/{id}/check checker'ın neden + ayrıntısını kayda kopyalar")
    void triggerPortAndPing_copyFailure() throws Exception {
        com.sitemonitor.model.PortMonitor pm = new com.sitemonitor.model.PortMonitor();
        pm.setId(13L); pm.setName("db"); pm.setHost("db.example.test"); pm.setPort(5432); pm.setTeamId(1L); pm.setStandalone(true);
        when(portMonitorRepo.findById(13L)).thenReturn(Optional.of(pm));
        java.util.Map<String, Object> pr = new java.util.LinkedHashMap<>();
        pr.put("open", false); pr.put("response_ms", null); pr.put("error", "Connection refused"); pr.put("via", "direct");
        com.sitemonitor.service.failure.CheckFailureClassifier.forException(new java.net.ConnectException("Connection refused"), false)
                .with("target", "db.example.test:5432").applyTo(pr);
        when(portChecker.check(pm)).thenReturn(pr);
        when(portCheckRepo.save(any(com.sitemonitor.model.PortCheck.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/port/13/check").session(session("ADMIN"))).andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PortCheck> pc =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PortCheck.class);
        verify(portCheckRepo).save(pc.capture());
        org.assertj.core.api.Assertions.assertThat(pc.getValue().getOpen()).isFalse();
        org.assertj.core.api.Assertions.assertThat(pc.getValue().getFailureReason()).isEqualTo("CONNECT_REFUSED");
        org.assertj.core.api.Assertions.assertThat(pc.getValue().getFailureDetail()).contains("db.example.test:5432");

        com.sitemonitor.model.PingMonitor gm = new com.sitemonitor.model.PingMonitor();
        gm.setId(14L); gm.setName("gw"); gm.setHost("gw.example.test"); gm.setTeamId(1L);
        when(pingMonitorRepo.findById(14L)).thenReturn(Optional.of(gm));
        java.util.Map<String, Object> gr = new java.util.LinkedHashMap<>();
        gr.put("up", false); gr.put("packet_loss", 100); gr.put("error", "Yanıt yok (%100 paket kaybı)");
        com.sitemonitor.service.failure.CheckFailureClassifier.forPing(false, 100, "100% packet loss").applyTo(gr);
        when(pingChecker.check(eq("gw.example.test"), any(), anyInt(), anyInt())).thenReturn(gr);
        when(pingCheckRepo.save(any(com.sitemonitor.model.PingCheck.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/ping/14/check").session(session("ADMIN"))).andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.PingCheck> gc =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.PingCheck.class);
        verify(pingCheckRepo).save(gc.capture());
        org.assertj.core.api.Assertions.assertThat(gc.getValue().getUp()).isFalse();
        org.assertj.core.api.Assertions.assertThat(gc.getValue().getFailureReason()).isEqualTo("ICMP_NO_REPLY");
        org.assertj.core.api.Assertions.assertThat(gc.getValue().getFailureDetail()).contains("\"packet_loss\":100");
    }

    @Test
    @DisplayName("Hata teşhisi: GET /dns/{id}/history status=fail başarısız-sorgu süzgecini koşar; status=changed eski süzgeç; counts.errors döner")
    void dnsHistory_failedLookupFilter_andErrorsCount() throws Exception {
        stubAllHistoryMonitors();
        stubAllHistoryRepos();
        var failRow = new com.sitemonitor.model.DnsRecord();
        failRow.setMonitorId(1L); failRow.setValue(""); failRow.setError("SERVFAIL"); failRow.setFailureReason("DNS_SERVFAIL");
        failRow.setCheckedAt("2026-10-05T10:00:00");
        when(dnsRecordRepo.findFailedByMonitorIdBetween(anyLong(), anyString(), anyString(), any())).thenReturn(histPage(List.of(failRow), 1));
        when(dnsRecordRepo.countByMonitorIdAndCheckedAtBetween(anyLong(), anyString(), anyString())).thenReturn(50L);
        when(dnsRecordRepo.countChangedByMonitorIdBetween(anyLong(), anyString(), anyString())).thenReturn(2L);
        when(dnsRecordRepo.countFailedByMonitorIdBetween(anyLong(), anyString(), anyString())).thenReturn(1L);

        mvc.perform(get("/api/monitoring/dns/1/history").param("days", "7").param("status", "fail").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.counts.total").value(50))
                .andExpect(jsonPath("$.data.counts.fail").value(2))       // "Değişenler" sayacı AYNEN
                .andExpect(jsonPath("$.data.counts.errors").value(1))     // yeni: başarısız sorgu sayısı
                .andExpect(jsonPath("$.data.items[0].error").value("SERVFAIL"))
                .andExpect(jsonPath("$.data.items[0].failure_reason").value("DNS_SERVFAIL"));
        verify(dnsRecordRepo, never()).findChangedByMonitorIdBetween(anyLong(), anyString(), anyString(), any());

        mvc.perform(get("/api/monitoring/dns/1/history").param("days", "7").param("status", "changed").session(session("ADMIN")))
                .andExpect(status().isOk());
        verify(dnsRecordRepo).findChangedByMonitorIdBetween(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("D-10: elle k6 kotası doluysa POST /scripted/{id}/check skipped + skipped_code=MANUAL_POOL_BUSY döner (arayüz kendi dilinde söyler)")
    void triggerScripted_manualPoolBusy_hasCode() throws Exception {
        com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
        m.setId(21L); m.setName("Senaryo A"); m.setTeamId(1L); m.setActive(true);
        when(scriptedMonitorRepo.findById(21L)).thenReturn(Optional.of(m));
        java.util.Map<String, Object> r = new java.util.HashMap<>();
        r.put("skipped", true);
        r.put("error", com.sitemonitor.service.ScriptedCheckerService.MANUAL_POOL_BUSY);
        when(schedulerService.triggerScriptedCheckAsync(any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(r));

        mvc.perform(post("/api/monitoring/scripted/21/check").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped").value(true))
                .andExpect(jsonPath("$.data.skipped_code").value("MANUAL_POOL_BUSY"));
    }

    // ── HTTP gelişmiş istek (2026-10-01, onaylı öneri 9): doğrulama, sır maskeleme, geriye uyum ──────────────

    private static final String HTTP_BASE = "\"groupName\":\"Grup A\",\"tags\":\"t1\",\"url\":\"https://adv.example.com/health\",\"teamId\":3";

    private void stubHttpSave() {
        when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
        when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); if (h.getId() == null) h.setId(77L); return h; });
    }

    private void stubCipher() {
        org.mockito.Mockito.lenient().when(secretCipher.encrypt(anyString())).thenAnswer(a -> "ENC(" + a.getArgument(0) + ")");
        org.mockito.Mockito.lenient().when(secretCipher.decrypt(anyString())).thenAnswer(a -> {
            String s = a.getArgument(0);
            return s.startsWith("ENC(") ? s.substring(4, s.length() - 1) : s;
        });
    }

    @Test
    @DisplayName("POST /http gelişmiş alan doğrulaması: bozuk başlık / CR-LF / kısıtlı başlık / büyük gövde / bozuk JSON yolu / HEAD+JSON / eşik → 400, kayıt YOK")
    void createHttp_advancedValidation_400() throws Exception {
        stubHttpSave();
        String bigBody = "a".repeat(com.sitemonitor.service.http.HttpRequestRules.MAX_BODY_BYTES + 1);
        String[][] cases = {
                {"\"customHeaders\":\"bozuk satır\"", "Ad: değer"},
                {"\"customHeaders\":\"X-A: a\\rInjected: 1\"", "CR/LF"},
                {"\"customHeaders\":\"Host: evil.example.com\"", "elle ayarlanamaz"},
                {"\"customHeaders\":\"Content-Length: 10\"", "elle ayarlanamaz"},
                {"\"customHeaders\":\"Connection: close\"", "elle ayarlanamaz"},
                {"\"method\":\"POST\",\"requestBody\":\"" + bigBody + "\"", "64 KB"},
                {"\"jsonPath\":\"$.items[x]\"", "Geçersiz JSON yolu"},
                {"\"method\":\"HEAD\",\"jsonPath\":\"$.status\"", "HEAD"},
                {"\"slowResponseEnabled\":true,\"slowThresholdMs\":50", "Yavaş yanıt eşiği"},
                {"\"basicAuthUser\":\"a:b\"", "iki nokta"},
        };
        for (String[] c : cases) {
            mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{" + HTTP_BASE + "," + c[0] + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(c[1])));
        }
        verify(httpMonitorRepo, never()).save(any(com.sitemonitor.model.HttpMonitor.class));
    }

    @Test
    @DisplayName("POST /http doğrulama iletisi istek dilinde (X-Lang: en)")
    void createHttp_advancedValidation_english() throws Exception {
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN")).header("X-Lang", "en")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{" + HTTP_BASE + ",\"jsonPath\":\"$..a\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Invalid JSON path")));
    }

    @Test
    @DisplayName("POST /http gelişmiş alanlar: sırlar ŞİFRELİ saklanır, yanıtta yalnız bayrak + (admin'e) başlık ADI görünür")
    void createHttp_advanced_secretsEncryptedAndMasked() throws Exception {
        stubHttpSave();
        stubCipher();
        String res = mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{" + HTTP_BASE + ",\"method\":\"POST\",\"customHeaders\":\"X-Api-Key: gizli-anahtar-1\","
                        + "\"basicAuthUser\":\"izleme\",\"basicAuthPass\":\"gizli-parola-2\",\"requestBody\":\"{\\\"probe\\\":true}\","
                        + "\"slowResponseEnabled\":true,\"slowThresholdMs\":4000,\"jsonPath\":\" $.status \",\"jsonExpected\":\"ok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.has_custom_headers").value(true))
                .andExpect(jsonPath("$.data.has_basic_auth_pass").value(true))
                .andExpect(jsonPath("$.data.custom_header_names[0]").value("X-Api-Key"))
                .andExpect(jsonPath("$.data.basic_auth_user").value("izleme"))
                .andExpect(jsonPath("$.data.request_body").value("{\"probe\":true}"))
                .andExpect(jsonPath("$.data.slow_response_enabled").value(true))
                .andExpect(jsonPath("$.data.slow_threshold_ms").value(4000))
                .andExpect(jsonPath("$.data.json_path").value("$.status"))
                .andExpect(jsonPath("$.data.json_expected").value("ok"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(res).doesNotContain("gizli-anahtar-1").doesNotContain("gizli-parola-2").doesNotContain("ENC(");

        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo).save(cap.capture());
        com.sitemonitor.model.HttpMonitor saved = cap.getValue();
        assertThat(saved.getCustomHeadersEnc()).isEqualTo("ENC(X-Api-Key: gizli-anahtar-1)");
        assertThat(saved.getBasicAuthPassEnc()).isEqualTo("ENC(gizli-parola-2)");
        assertThat(saved.getJsonPath()).isEqualTo("$.status");
        assertThat(saved.getRequestContentType()).isNull();

        // Geçmiş anlık görüntüsünde sırlar DEĞER olarak yok (AuditDiff maskesi) — şifreli metin bile yazılmaz
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> snap = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(monitorHistory).record(eq(com.sitemonitor.service.MonitorHistoryService.HTTP), any(), any(), any(),
                eq(com.sitemonitor.service.MonitorHistoryService.CREATE), any(), snap.capture(), any(), any());
        assertThat(snap.getValue()).doesNotContainKey("customHeadersEnc").containsKey("customHeadersSecret");
        String json = com.sitemonitor.service.AuditDiff.snapshotJson(snap.getValue());
        assertThat(json).doesNotContain("gizli").doesNotContain("ENC(")
                .contains("\"customHeadersSecret\":\"***\"").contains("\"basicAuthPassEnc\":\"***\"");
    }

    @Test
    @DisplayName("POST /http: global admin OLMAYAN kullanıcının özel başlığı sessizce yok sayılır (bozuk olsa da 400 değil)")
    void createHttp_nonAdmin_customHeadersIgnored() throws Exception {
        stubHttpSave();
        mvc.perform(post("/api/monitoring/http").session(multiTeamUser(3L, 3L))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{" + HTTP_BASE + ",\"customHeaders\":\"bozuk satır\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.has_custom_headers").value(false))
                .andExpect(jsonPath("$.data.custom_header_names").isEmpty());
        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getCustomHeadersEnc()).isNull();
        verify(secretCipher, never()).encrypt(anyString());
    }

    @Test
    @DisplayName("POST /http eklentisiz gövde: yeni alanlar varsayılanda (kapalı/boş), şifreleme hiç çağrılmaz")
    void createHttp_plain_defaultsOff() throws Exception {
        stubHttpSave();
        mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{" + HTTP_BASE + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slow_response_enabled").value(false))
                .andExpect(jsonPath("$.data.has_custom_headers").value(false))
                .andExpect(jsonPath("$.data.has_basic_auth_pass").value(false))
                .andExpect(jsonPath("$.data.json_path").doesNotExist())
                .andExpect(jsonPath("$.data.slow_alarm").value(false));
        org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        verify(httpMonitorRepo).save(cap.capture());
        com.sitemonitor.model.HttpMonitor m = cap.getValue();
        assertThat(m.getRequestBody()).isNull();
        assertThat(m.getBasicAuthUser()).isNull();
        assertThat(m.getCustomHeadersEnc()).isNull();
        assertThat(m.getJsonPath()).isNull();
        assertThat(m.getSlowResponseEnabled()).isFalse();
        assertThat(com.sitemonitor.service.http.HttpRequestOptions.forMonitor(m, s -> s))
                .isSameAs(com.sitemonitor.service.http.HttpRequestOptions.NONE);
        verify(secretCipher, never()).encrypt(anyString());
    }

    private com.sitemonitor.model.HttpMonitor storedAdvanced() {
        com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
        m.setId(78L); m.setName("Adv"); m.setUrl("https://adv.example.com/health"); m.setTeamId(3L); m.setActive(true);
        m.setMethod("GET");
        m.setBasicAuthUser("izleme");
        m.setBasicAuthPassEnc("ENC(eski-parola)");
        m.setSlowResponseEnabled(true);
        return m;
    }

    @Test
    @DisplayName("PUT /http: BOŞ parola kayıtlı şifreli parolayı KORUR; kullanıcı adı silinince parola da düşer")
    void updateHttp_blankPasswordKeepsStored() throws Exception {
        com.sitemonitor.model.HttpMonitor m = storedAdvanced();
        when(httpMonitorRepo.findById(78L)).thenReturn(Optional.of(m));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        stubCipher();

        mvc.perform(put("/api/monitoring/http/78").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"basicAuthUser\":\"izleme\",\"basicAuthPass\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.has_basic_auth_pass").value(true));
        assertThat(m.getBasicAuthPassEnc()).isEqualTo("ENC(eski-parola)");
        verify(secretCipher, never()).encrypt(anyString());

        mvc.perform(put("/api/monitoring/http/78").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"basicAuthUser\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.has_basic_auth_pass").value(false));
        assertThat(m.getBasicAuthPassEnc()).isNull();
    }

    @Test
    @DisplayName("PUT /http: yavaş yanıt alarmı KAPATILINCA bu izlemenin açık HTTP_SLOW olayı sessizce kapanır; açık kalırsa dokunulmaz")
    void updateHttp_disableSlow_closesSlowAlarm() throws Exception {
        com.sitemonitor.model.HttpMonitor m = storedAdvanced();
        when(httpMonitorRepo.findById(78L)).thenReturn(Optional.of(m));
        when(httpMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(put("/api/monitoring/http/78").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"slowThresholdMs\":5000}"))
                .andExpect(status().isOk());
        verify(escalationService, never()).resolveOpenAlertsSilently(any(), anySet(), any(), any());

        mvc.perform(put("/api/monitoring/http/78").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"slowResponseEnabled\":false}"))
                .andExpect(status().isOk());
        verify(escalationService).resolveOpenAlertsSilently(eq("https://adv.example.com/health"),
                eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_HTTP_SLOW)), contains("yavaş"),
                argThat(c -> c != null && Long.valueOf(78L).equals(c.get("monitor_id"))));
    }

    @Test
    @DisplayName("PUT /http: mevcut JSON yolu varken yöntem HEAD'e çevrilemez (400)")
    void updateHttp_headWithStoredJsonPath_400() throws Exception {
        com.sitemonitor.model.HttpMonitor m = storedAdvanced();
        m.setJsonPath("$.status");
        when(httpMonitorRepo.findById(78L)).thenReturn(Optional.of(m));
        mvc.perform(put("/api/monitoring/http/78").session(session("ADMIN"))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"method\":\"HEAD\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("HEAD")));
        verify(httpMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("POST /http/{id}/check: eklentisiz izleme ESKİ girişi kullanır; gelişmiş izleme seçeneklerle (sırlar çözülmüş) yeni girişi")
    void triggerHttp_legacyVsAdvanced() throws Exception {
        com.sitemonitor.model.HttpMonitor plain = new com.sitemonitor.model.HttpMonitor();
        plain.setId(79L); plain.setUrl("https://plain.example.com/"); plain.setMethod("GET"); plain.setTeamId(3L); plain.setActive(true);
        when(httpMonitorRepo.findById(79L)).thenReturn(Optional.of(plain));
        when(httpChecker.check(anyString(), anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenReturn(java.util.Map.of("ok", true, "http_status", 200));
        mvc.perform(post("/api/monitoring/http/79/check").session(session("ADMIN"))).andExpect(status().isOk());
        verify(httpChecker).check(anyString(), anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean());
        verify(httpChecker, never()).check(anyString(), anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean(),
                any(com.sitemonitor.service.http.HttpRequestOptions.class));

        stubCipher();
        com.sitemonitor.model.HttpMonitor adv = storedAdvanced();
        when(httpMonitorRepo.findById(78L)).thenReturn(Optional.of(adv));
        when(httpChecker.check(anyString(), anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), anyBoolean(),
                any(com.sitemonitor.service.http.HttpRequestOptions.class)))
                .thenReturn(java.util.Map.of("ok", true, "http_status", 200, "response_ms", 50L));
        mvc.perform(post("/api/monitoring/http/78/check").session(session("ADMIN"))).andExpect(status().isOk());
        org.mockito.ArgumentCaptor<com.sitemonitor.service.http.HttpRequestOptions> opts =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.http.HttpRequestOptions.class);
        verify(httpChecker).check(eq("https://adv.example.com/health"), anyString(), any(), anyInt(), anyBoolean(), anyBoolean(),
                anyBoolean(), opts.capture());
        assertThat(opts.getValue().basicAuthUser()).isEqualTo("izleme");
        assertThat(opts.getValue().basicAuthPass()).isEqualTo("eski-parola");
    }

    @Test
    @DisplayName("GET /http: JSON doğrulaması düşen son kontrol 'down' (yanıt geldi) + işaret; yanıtsız hata yine 'error'; açık HTTP_SLOW → slow_alarm")
    void listHttp_jsonFailureIsDown_andSlowAlarmFlag() throws Exception {
        com.sitemonitor.model.HttpMonitor a = new com.sitemonitor.model.HttpMonitor();
        a.setId(1L); a.setName("A"); a.setUrl("https://a.example.com/"); a.setTeamId(3L); a.setActive(true);
        com.sitemonitor.model.HttpMonitor b = new com.sitemonitor.model.HttpMonitor();
        b.setId(2L); b.setName("B"); b.setUrl("https://b.example.com/"); b.setTeamId(3L); b.setActive(true);
        when(httpMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
        com.sitemonitor.model.HttpCheck ca = new com.sitemonitor.model.HttpCheck();
        ca.setMonitorId(1L); ca.setOk(false); ca.setHttpStatus(200); ca.setResponseMs(80L);
        ca.setError("JSON doğrulaması başarısız: $.status = \"degraded\" (beklenen \"ok\")"); ca.setCheckedAt("2026-10-01T08:00:00");
        com.sitemonitor.model.HttpCheck cb = new com.sitemonitor.model.HttpCheck();
        cb.setMonitorId(2L); cb.setOk(false); cb.setError("Connect timed out"); cb.setCheckedAt("2026-10-01T08:00:00");
        when(httpCheckRepo.findLatestPerMonitor()).thenReturn(List.of(ca, cb));
        com.sitemonitor.model.AlertEvent slow = new com.sitemonitor.model.AlertEvent();
        slow.setDomain("https://a.example.com/"); slow.setAlertType(com.sitemonitor.service.EscalationService.TYPE_HTTP_SLOW);
        when(alertEventRepo.findOpenByDomainIn(any())).thenReturn(List.of(slow));

        mvc.perform(get("/api/monitoring/http").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("down"))
                .andExpect(jsonPath("$.data[0].json_assertion_failed").value(true))
                .andExpect(jsonPath("$.data[0].slow_alarm").value(true))
                .andExpect(jsonPath("$.data[0].active_alarm").value(false))
                .andExpect(jsonPath("$.data[1].status").value("error"))
                .andExpect(jsonPath("$.data[1].json_assertion_failed").doesNotExist())
                .andExpect(jsonPath("$.data[1].slow_alarm").value(false));
        verify(alertEventRepo, org.mockito.Mockito.times(1)).findOpenByDomainIn(any());
    }
    // ══ 7/24 izleme ekibi operatörü (2026-10-04): izleme OKUMA kapsamı tüm takımlar, YAZMA aynen ══════════════════════

    /** Takım 1 üyesi USER — 7/24 izleme ekibi takımında olduğu için operatör (rol değişmez). */
    private MockHttpSession nocOperatorSession() {
        MockHttpSession s = session("USER");
        s.setAttribute("viewTeamIds", new java.util.ArrayList<>(java.util.List.of(1L)));
        s.setAttribute("manageTeamIds", new java.util.ArrayList<Long>());
        s.setAttribute("memberTeamIds", new java.util.ArrayList<>(java.util.List.of(1L)));
        s.setAttribute("teamId", 1L);
        s.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        s.setAttribute(SessionScope.ATTR_NOC_TEAM_IDS, new java.util.ArrayList<>(java.util.List.of(1L)));
        return s;
    }

    @Test
    @DisplayName("7/24 operatörü: başka takımın izlemesini LİSTEDE görür (can_check=false); aynı kullanıcı operatör değilken görmez")
    void nocOperator_listsForeignMonitorsReadOnly() throws Exception {
        com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
        m.setId(77L); m.setName("Yabancı"); m.setHost("foreign.example.com"); m.setActive(true); m.setTeamId(99L);
        when(pingMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        when(pingCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());

        mvc.perform(get("/api/monitoring/ping").session(nocOperatorSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(77))
                .andExpect(jsonPath("$.data[0].can_check").value(false));
        mvc.perform(get("/api/monitoring/ping").session(sessionScoped(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        // Etiket okuma (takım kapsamlı GET): operatör başka takımınkini okur, sıradan kullanıcı 403
        mvc.perform(get("/api/monitoring/tags").param("teamId", "99").session(nocOperatorSession())).andExpect(status().isOk());
        mvc.perform(get("/api/monitoring/tags").param("teamId", "99").session(sessionScoped(1L))).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("7/24 operatörü: başka takımın izlemesinde Şimdi Kontrol Et / düzenle / sil 403 — yazma kapsamı genişlemez")
    void nocOperator_cannotWriteForeignMonitors() throws Exception {
        com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
        m.setId(78L); m.setName("Yabancı"); m.setHost("foreign2.example.com"); m.setActive(true); m.setTeamId(99L);
        when(pingMonitorRepo.findById(78L)).thenReturn(java.util.Optional.of(m));

        mvc.perform(post("/api/monitoring/ping/78/check").session(nocOperatorSession()))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/monitoring/ping/78").session(nocOperatorSession())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/monitoring/ping/78").session(nocOperatorSession()))
                .andExpect(status().isForbidden());
        verify(pingChecker, never()).check(any(), any(), anyInt(), anyInt());
        verify(pingMonitorRepo, never()).save(any());
    }

    // ── Keyword hata teşhisi (2026-10-04) ───────────────────────────────────────────────────────

    private static com.sitemonitor.model.KeywordMonitor kwMonitor(long id) {
        com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
        m.setId(id); m.setName("Kelime"); m.setUrl("https://kw.example.com/"); m.setKeyword("Kampanya");
        m.setMatchOperator("GTE"); m.setMatchCount(1); m.setActive(true); m.setTeamId(3L);
        return m;
    }

    @Test
    @DisplayName("POST /keyword/{id}/check: beklentili kontrol; teşhis alanları kaydedilir ve yanıtta döner; YALNIZ elle değerlendirme (alarm yolu yok)")
    void triggerKeyword_storesDiagnosis_manualEvaluationOnly() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = kwMonitor(61L);
        when(keywordMonitorRepo.findById(61L)).thenReturn(Optional.of(m));
        java.util.Map<String, Object> raw = new java.util.HashMap<>();
        raw.put("found", false); raw.put("count", 0); raw.put("http_status", 200); raw.put("response_ms", 12L);
        raw.put("via", "direct"); raw.put("final_url", "https://kw.example.com/giris"); raw.put("redirect_count", 1);
        raw.put("content_type", "text/html"); raw.put("body_bytes", 900L); raw.put("body_truncated", false);
        raw.put("failure_reason", "KEYWORD_NOT_FOUND"); raw.put("failure_detail", "Sayfa yüklendi ama « Kampanya » yok");
        raw.put("hints", List.of("LOGIN_PAGE")); raw.put("excerpt", "Oturum aç");
        when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class))).thenReturn(raw);
        when(keywordResultRepo.save(any(com.sitemonitor.model.KeywordResult.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(post("/api/monitoring/keyword/61/check").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("down"))
                .andExpect(jsonPath("$.data.failure_reason").value("KEYWORD_NOT_FOUND"))
                .andExpect(jsonPath("$.data.hints[0]").value("LOGIN_PAGE"));

        org.mockito.ArgumentCaptor<com.sitemonitor.model.KeywordResult> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.KeywordResult.class);
        verify(keywordResultRepo).save(cap.capture());
        com.sitemonitor.model.KeywordResult saved = cap.getValue();
        assertThat(saved.getOk()).isFalse();
        assertThat(saved.getFailureReason()).isEqualTo("KEYWORD_NOT_FOUND");
        assertThat(saved.getHints()).containsExactly("LOGIN_PAGE");
        assertThat(saved.getExcerpt()).isEqualTo("Oturum aç");
        assertThat(saved.getFinalUrl()).isEqualTo("https://kw.example.com/giris");
        assertThat(saved.getRedirectCount()).isEqualTo(1);
        // beklenti izlemenin kuralı
        verify(keywordChecker).check(argThat((com.sitemonitor.service.keyword.KeywordCheckSpec sp) -> "https://kw.example.com/".equals(sp.url())
                && "Kampanya".equals(sp.keyword()) && "GTE".equals(sp.operator()) && sp.threshold() == 1 && sp.diagnose()));
        // ELLE kontrol alarm açmaz: yalnız manuel değerlendirme (manual=true yolu SchedulerService'te), sweep/alarm yok
        verify(schedulerService).evaluateKeywordNow(eq(m), any());
        org.mockito.Mockito.verifyNoInteractions(monitoringOutageService);
    }

    @Test
    @DisplayName("GET /keyword: can_diagnose = can_check + diagnostics.run; son başarısızlığın nedeni/ipuçları satırda")
    void listKeyword_canDiagnose_andFailureFields() throws Exception {
        com.sitemonitor.model.KeywordMonitor m = kwMonitor(62L);
        when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        com.sitemonitor.model.KeywordResult last = new com.sitemonitor.model.KeywordResult();
        last.setMonitorId(62L); last.setOk(false); last.setFound(false); last.setOccurrences(0);
        last.setFailureReason("HTTP_STATUS"); last.setHttpStatus(503); last.setHints(List.of("MAINTENANCE_PAGE"));
        when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of(last));
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("diagnostics.run"), eq("execute"))).thenReturn(true);
        mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_diagnose").value(true))
                .andExpect(jsonPath("$.data[0].failure_reason").value("HTTP_STATUS"))
                .andExpect(jsonPath("$.data[0].hints[0]").value("MAINTENANCE_PAGE"));
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("diagnostics.run"), eq("execute"))).thenReturn(false);
        mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_diagnose").value(false));
    }

    // ── Ping / Port / DNS / Alan adı liste satırı can_diagnose (2026-10-05) ───────────────────────

    /** Kapsamlı müdür: takım 2'yi yönetir (işletir), 3'ü yalnız görür. */
    private MockHttpSession mudurSession() {
        MockHttpSession m = session("ADMIN");
        m.setAttribute("viewTeamIds", List.of(2L, 3L));
        m.setAttribute("manageTeamIds", List.of(2L));
        m.setAttribute("teamId", 2L);
        return m;
    }

    private void allowDiagnose(boolean allow) {
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("diagnostics.run"), eq("execute")))
                .thenReturn(allow);
    }

    private void assertCanDiagnose(String url) throws Exception {
        allowDiagnose(false);
        mvc.perform(get(url).session(mudurSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_check").value(true))
                .andExpect(jsonPath("$.data[0].can_diagnose").value(false))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(false));
        allowDiagnose(true);
        mvc.perform(get(url).session(mudurSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_diagnose").value(true))
                .andExpect(jsonPath("$.data[1].can_check").value(false))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(false));
        mvc.perform(get(url).session(session("ADMIN")))
                .andExpect(jsonPath("$.data[0].can_diagnose").value(true))
                .andExpect(jsonPath("$.data[1].can_diagnose").value(true));
    }

    @Test
    @DisplayName("GET /ping: can_diagnose = can_check + diagnostics.run (2026-10-05)")
    void listPing_canDiagnose() throws Exception {
        com.sitemonitor.model.PingMonitor a = new com.sitemonitor.model.PingMonitor();
        a.setId(1L); a.setName("a"); a.setHost("a.example.test"); a.setTeamId(2L); a.setActive(true);
        com.sitemonitor.model.PingMonitor b = new com.sitemonitor.model.PingMonitor();
        b.setId(2L); b.setName("b"); b.setHost("b.example.test"); b.setTeamId(3L); b.setActive(true);
        when(pingMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
        when(pingCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/ping");
    }

    @Test
    @DisplayName("GET /port: can_diagnose = can_check + diagnostics.run (bağımsız satırlar, 2026-10-05)")
    void listPort_canDiagnose() throws Exception {
        com.sitemonitor.model.PortMonitor a = new com.sitemonitor.model.PortMonitor();
        a.setId(1L); a.setName("a"); a.setHost("a.example.test"); a.setPort(5432); a.setTeamId(2L); a.setStandalone(true); a.setActive(true);
        com.sitemonitor.model.PortMonitor b = new com.sitemonitor.model.PortMonitor();
        b.setId(2L); b.setName("b"); b.setHost("b.example.test"); b.setPort(22); b.setTeamId(3L); b.setStandalone(true); b.setActive(true);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(portCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(portMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(a, b));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/port");
    }

    @Test
    @DisplayName("GET /dns: can_diagnose = can_check + diagnostics.run (bağımsız satırlar, 2026-10-05)")
    void listDns_canDiagnose() throws Exception {
        com.sitemonitor.model.DnsMonitor a = new com.sitemonitor.model.DnsMonitor();
        a.setId(1L); a.setName("a"); a.setDomain("a.example.test"); a.setRecordType("A"); a.setTeamId(2L); a.setStandalone(true); a.setActive(true);
        com.sitemonitor.model.DnsMonitor b = new com.sitemonitor.model.DnsMonitor();
        b.setId(2L); b.setName("b"); b.setDomain("b.example.test"); b.setRecordType("MX"); b.setTeamId(3L); b.setStandalone(true); b.setActive(true);
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of());
        when(dnsMonitorRepo.findAll()).thenReturn(List.of());
        when(dnsRecordRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(dnsMonitorRepo.findByStandaloneTrueAndDeletedAtIsNull()).thenReturn(List.of(a, b));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/dns");
    }

    @Test
    @DisplayName("GET /domain: can_diagnose = can_check + diagnostics.run — Alan Adı \"Sorun Tanıla\" erişimi (2026-10-05)")
    void listDomain_canDiagnose() throws Exception {
        com.sitemonitor.model.DomainMonitor a = new com.sitemonitor.model.DomainMonitor();
        a.setId(1L); a.setName("a"); a.setDomain("a.example.test"); a.setTeamId(2L); a.setActive(true);
        com.sitemonitor.model.DomainMonitor b = new com.sitemonitor.model.DomainMonitor();
        b.setId(2L); b.setName("b"); b.setDomain("b.example.test"); b.setTeamId(3L); b.setActive(true);
        when(domainMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
        when(domainCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findAllOpenOrderBySeverity()).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/domain");
    }

    @Test
    @DisplayName("GET /domain?view=expiry (2026-11-17, Panom kutusu): yalnız bitiş alanları; açık alarmlar ve tam son kontrol satırları OKUNMAZ; kapsam aynı")
    void listDomain_expiryView_isLight() throws Exception {
        com.sitemonitor.model.DomainMonitor a = new com.sitemonitor.model.DomainMonitor();
        a.setId(1L); a.setName("Ödeme alan adı"); a.setDomain("odeme.example.test"); a.setTeamId(2L); a.setActive(true);
        a.setWarningDays(30); a.setCriticalDays(7);
        com.sitemonitor.model.DomainMonitor b = new com.sitemonitor.model.DomainMonitor();
        b.setId(2L); b.setName("b"); b.setDomain("b.example.test"); b.setTeamId(3L); b.setActive(true);
        when(domainMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
        when(domainCheckRepo.findLatestExpiryPerMonitor()).thenReturn(java.util.Collections.singletonList(
                new Object[] {1L, "2026-12-01T00:00:00Z", 14}));
        when(certificateService.teamNamesById()).thenReturn(java.util.Map.of(2L, "Ödeme Ekibi"));
        MockHttpSession scoped = mudurSession();
        scoped.setAttribute("viewTeamIds", List.of(2L));
        mvc.perform(get("/api/monitoring/domain").param("view", "expiry").session(scoped))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))                       // takım 3 kapsam dışı
                .andExpect(jsonPath("$.data[0].id").value(1))
                .andExpect(jsonPath("$.data[0].domain").value("odeme.example.test"))
                .andExpect(jsonPath("$.data[0].team_name").value("Ödeme Ekibi"))
                .andExpect(jsonPath("$.data[0].expiry_date").value("2026-12-01T00:00:00Z"))
                .andExpect(jsonPath("$.data[0].days_remaining").value(14))
                .andExpect(jsonPath("$.data[0].warning_days").value(30))
                .andExpect(jsonPath("$.data[0].critical_days").value(7))
                .andExpect(jsonPath("$.data[0].active").value(true))
                .andExpect(jsonPath("$.data[0].registrar").doesNotExist())
                .andExpect(jsonPath("$.data[0].can_check").doesNotExist());
        verify(alertEventRepo, never()).findAllOpenOrderBySeverity();
        verify(domainCheckRepo, never()).findLatestPerMonitor();
        // son kontrolü olmayan izleme: bitiş bilinmiyor (null — asla 0 değil)
        mvc.perform(get("/api/monitoring/domain").param("view", "expiry").session(session("ADMIN")))
                .andExpect(jsonPath("$.data[1].expiry_date").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[1].days_remaining").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("GET /domain (2026-11-17 perf): açık alarm rozeti yalnız LİSTELENEN alan adlarından, dar satırla — kurumun bütün açık alarm varlıkları okunmaz; seçim aynı (alan adı başına ilk = en şiddetli)")
    @SuppressWarnings("unchecked")
    void listDomain_alarmBadgesOnlyForListedDomains() throws Exception {
        com.sitemonitor.model.DomainMonitor a = new com.sitemonitor.model.DomainMonitor();
        a.setId(1L); a.setName("a"); a.setDomain("a.example.test"); a.setTeamId(2L); a.setActive(true);
        com.sitemonitor.model.DomainMonitor b = new com.sitemonitor.model.DomainMonitor();
        b.setId(2L); b.setName("b"); b.setDomain("b.example.test"); b.setTeamId(3L); b.setActive(true);
        com.sitemonitor.model.DomainMonitor c = new com.sitemonitor.model.DomainMonitor();
        c.setId(3L); c.setName("c"); c.setDomain("c.example.test"); c.setTeamId(2L); c.setActive(true);
        when(domainMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b, c));
        when(domainCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        // Sorgunun sırası findAllOpenOrderBySeverity ile aynı (CRITICAL önce); a için iki açık alarm
        List<Object[]> open = List.of(
                new Object[] {"a.example.test", "CRITICAL", true},
                new Object[] {"b.example.test", "HIGH", false},
                new Object[] {"a.example.test", "WARNING", false});
        java.util.List<java.util.Collection<String>> asked = new java.util.ArrayList<>();
        when(alertEventRepo.findOpenBadgeRowsByDomainIn(anyCollection(), anyCollection())).thenAnswer(i -> {
            java.util.Collection<String> types = i.getArgument(0);
            java.util.Collection<String> domains = i.getArgument(1);
            asked.add(new java.util.ArrayList<>(domains));
            assertThat(types).containsExactlyInAnyOrderElementsOf(MonitoringController.DOMAINMON_ALERT_TYPES);
            return open.stream().filter(r -> domains.contains((String) r[0])).toList();
        });
        MockHttpSession scoped = mudurSession();
        scoped.setAttribute("viewTeamIds", List.of(2L));
        mvc.perform(get("/api/monitoring/domain").session(scoped))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].active_alarm").value(true))
                .andExpect(jsonPath("$.data[0].alarm_level").value("CRITICAL"))
                .andExpect(jsonPath("$.data[0].alarm_acknowledged").value(true))
                .andExpect(jsonPath("$.data[1].active_alarm").value(false))
                .andExpect(jsonPath("$.data[1].alarm_level").value(org.hamcrest.Matchers.nullValue()));
        assertThat(asked).hasSize(1);
        assertThat(asked.get(0)).containsExactly("a.example.test", "c.example.test");   // kapsam dışı b sorulmaz
        mvc.perform(get("/api/monitoring/domain").session(session("ADMIN")))
                .andExpect(jsonPath("$.data[1].alarm_level").value("HIGH"))
                .andExpect(jsonPath("$.data[1].alarm_acknowledged").value(false));
        verify(alertEventRepo, never()).findAllOpenOrderBySeverity();
    }

    // ── Sayfa Bütünlüğü / Sayfa Hızı liste satırı can_diagnose (2026-10-05) ─────────────────────

    @Test
    @DisplayName("GET /page: can_diagnose = can_check + diagnostics.run — Sayfa Bütünlüğü uçtan uca tanılaması (2026-10-05)")
    void listPage_canDiagnose() throws Exception {
        when(pageMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(
                pageMon(1L, "https://a.example.test/", 2L), pageMon(2L, "https://b.example.test/", 3L)));
        when(pageCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/page");
    }

    @Test
    @DisplayName("GET /pagespeed: can_diagnose = can_check + diagnostics.run — Sayfa Hızı uçtan uca tanılaması (2026-10-05)")
    void listPageSpeed_canDiagnose() throws Exception {
        when(pageSpeedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(
                psMon(1L, "https://a.example.test/", 2L), psMon(2L, "https://b.example.test/", 3L)));
        when(pageSpeedCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        assertCanDiagnose("/api/monitoring/pagespeed");
    }

    // ── Elle yüklenen sertifika (2026-10-06): ağ hedefi değil → erişilebilirlik / türev Port-DNS yüzeylerinde YOK ──

    private static CertificateInventory manualInv(String key) {
        CertificateInventory i = inv(key);
        i.setCertSource(CertificateInventory.SOURCE_MANUAL);
        return i;
    }

    @Test
    @DisplayName("manuel: erişilebilirlik özetinde satırı yok")
    void uptimeOverview_hidesManualRows() throws Exception {
        when(latestCheckRepo.findAllByOrderByDomainAsc()).thenReturn(List.of(lc("a.com", "valid"), lc("api-takip", "valid")));
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("a.com"), manualInv("api-takip")));
        mvc.perform(get("/api/monitoring/uptime/overview").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].domain").value("a.com"));
    }

    @Test
    @DisplayName("manuel: envanter türevi Port/DNS izlemesi OLUŞTURULMAZ (yalnız ağ kaydı için)")
    void derivedPortDns_notProvisionedForManualRows() throws Exception {
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenReturn(List.of(inv("net.example.test"), manualInv("api-takip")));
        when(portMonitorRepo.findAll()).thenReturn(List.of());
        when(dnsMonitorRepo.findAll()).thenReturn(List.of());
        when(portMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
        when(dnsMonitorRepo.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));

        mvc.perform(get("/api/monitoring/port").session(session("ADMIN"))).andExpect(status().isOk());
        mvc.perform(get("/api/monitoring/dns").session(session("ADMIN"))).andExpect(status().isOk());

        @SuppressWarnings({"unchecked", "rawtypes"})
        org.mockito.ArgumentCaptor<List<com.sitemonitor.model.PortMonitor>> ports =
                (org.mockito.ArgumentCaptor) org.mockito.ArgumentCaptor.forClass(List.class);
        verify(portMonitorRepo).saveAll(ports.capture());
        org.assertj.core.api.Assertions.assertThat(ports.getValue()).extracting(com.sitemonitor.model.PortMonitor::getHost)
                .containsExactly("net.example.test");
        @SuppressWarnings({"unchecked", "rawtypes"})
        org.mockito.ArgumentCaptor<List<com.sitemonitor.model.DnsMonitor>> dns =
                (org.mockito.ArgumentCaptor) org.mockito.ArgumentCaptor.forClass(List.class);
        verify(dnsMonitorRepo).saveAll(dns.capture());
        org.assertj.core.api.Assertions.assertThat(dns.getValue()).extracting(com.sitemonitor.model.DnsMonitor::getDomain)
                .containsExactly("net.example.test");
    }

    // ── Girdi doğrulaması (2026-10-08, "doğrulanmadan alınan veri var mı? doğrulama ekle") ─────────────────────
    // Kural: YENİ girdi alan bazlı 400 (VALIDATION_FAILED + fields) alır; saklı eski değer düzenlemede kilitlenmez;
    // geçerli istekler bugünküyle aynı.

    @org.junit.jupiter.api.Nested
    @DisplayName("Girdi doğrulaması 2026-10-08")
    class InputValidation20261008 {

        private static final String JSON = "application/json";

        private String scriptedCreate(String envJson) {
            return "{\"name\":\"Senaryo\",\"teamId\":3,\"groupName\":\"Senaryolar\",\"tags\":\"t1\","
                    + "\"script\":\"export default function(){}\",\"env\":" + envJson + "}";
        }

        private void stubScriptedSave() {
            when(scriptedMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
            when(scriptedMonitorRepo.save(any(com.sitemonitor.model.ScriptedMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.ScriptedMonitor s = a.getArgument(0); s.setId(90L); return s; });
        }

        @Test
        @DisplayName("Sentetik env: ayrılmış ad (K6_OUT) → 400 VALIDATION_FAILED + fields.env; kayıt YOK")
        void scriptedCreate_reservedEnv_rejected() throws Exception {
            stubScriptedSave();
            for (String name : List.of("K6_OUT", "GOMAXPROCS", "GOMEMLIMIT", "HTTPS_PROXY", "https_proxy", "SSL_CERT_FILE",
                    "PATH", "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "HOME", "TMPDIR", "JAVA_TOOL_OPTIONS", "NODE_OPTIONS",
                    "GODEBUG", "MY_PROXY_URL")) {
                mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN")).contentType(JSON)
                                .content(scriptedCreate("[{\"name\":\"" + name + "\",\"value\":\"x\"}]")))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.fields.env").exists())
                        .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(name)));
            }
            verify(scriptedMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Sentetik env: geçersiz ad / > 50 değişken / > 8192 karakter değer → 400")
        void scriptedCreate_badShape_rejected() throws Exception {
            stubScriptedSave();
            mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN")).contentType(JSON)
                            .content(scriptedCreate("[{\"name\":\"base-url\",\"value\":\"x\"}]")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.env").exists());
            StringBuilder many = new StringBuilder("[");
            for (int i = 0; i < 51; i++) many.append(i == 0 ? "" : ",").append("{\"name\":\"V").append(i).append("\",\"value\":\"x\"}");
            mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN")).contentType(JSON)
                            .content(scriptedCreate(many.append("]").toString())))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            String big = "a".repeat(com.sitemonitor.service.ScriptedEnvPolicy.MAX_VALUE_CHARS + 1);
            mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN")).contentType(JSON)
                            .content(scriptedCreate("[{\"name\":\"BIG\",\"value\":\"" + big + "\"}]")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.env").exists());
            verify(scriptedMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Sentetik env: geçerli adlar (BASE_URL, GOOGLE_API_KEY, _X, 50 değişken) bugünkü gibi kaydedilir")
        void scriptedCreate_validEnv_saved() throws Exception {
            stubScriptedSave();
            StringBuilder env = new StringBuilder("[{\"name\":\"BASE_URL\",\"value\":\"https://x.example.com\"},"
                    + "{\"name\":\"GOOGLE_API_KEY\",\"value\":\"k\"},{\"name\":\"_X\",\"value\":\"" + "b".repeat(8192) + "\"}");
            for (int i = 0; i < 47; i++) env.append(",{\"name\":\"V").append(i).append("\",\"value\":\"x\"}");
            mvc.perform(post("/api/monitoring/scripted").session(session("ADMIN")).contentType(JSON)
                            .content(scriptedCreate(env.append("]").toString())))
                    .andExpect(status().isOk());
            verify(scriptedMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(org.mockito.ArgumentMatchers.argThat(
                    sm -> sm.getEnvJson() != null && sm.getEnvJson().contains("GOOGLE_API_KEY")));
        }

        private com.sitemonitor.model.ScriptedMonitor storedScripted(long id, String envJson) {
            com.sitemonitor.model.ScriptedMonitor m = new com.sitemonitor.model.ScriptedMonitor();
            m.setId(id); m.setName("eski-senaryo"); m.setEnvJson(envJson);
            when(scriptedMonitorRepo.findById(id)).thenReturn(Optional.of(m));
            when(scriptedMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
            when(scriptedCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(id)).thenReturn(Optional.empty());
            return m;
        }

        @Test
        @DisplayName("Sentetik env güncelleme: monitörde ZATEN kayıtlı eski adlar (base.url, NODE_ENV) düzenlemeyi kilitlemez")
        void scriptedUpdate_legacyNamesGrandfathered() throws Exception {
            storedScripted(61L, "[{\"name\":\"base.url\",\"value\":\"https://x\",\"secret\":false},"
                    + "{\"name\":\"NODE_ENV\",\"value\":\"prod\",\"secret\":false}]");
            mvc.perform(put("/api/monitoring/scripted/61").session(session("ADMIN")).contentType(JSON)
                            .content("{\"env\":[{\"name\":\"base.url\",\"value\":\"https://x\"},{\"name\":\"NODE_ENV\",\"value\":\"prod\"}]}"))
                    .andExpect(status().isOk());
            // Yeni eklenen ayrılmış ad ise reddedilir.
            mvc.perform(put("/api/monitoring/scripted/61").session(session("ADMIN")).contentType(JSON)
                            .content("{\"env\":[{\"name\":\"base.url\",\"value\":\"https://x\"},{\"name\":\"JAVA_OPTS\",\"value\":\"-Xmx1g\"}]}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.env").exists());
        }

        @Test
        @DisplayName("Sentetik env güncelleme: koşumu etkileyen kayıtlı ad (HTTPS_PROXY) her zaman 400 — yan etkiden ÖNCE")
        void scriptedUpdate_runtimeReservedAlwaysRejected() throws Exception {
            storedScripted(62L, "[{\"name\":\"HTTPS_PROXY\",\"value\":\"http://kendi:1234\",\"secret\":false}]");
            mvc.perform(put("/api/monitoring/scripted/62").session(session("ADMIN")).contentType(JSON)
                            .content("{\"name\":\"yeni-ad\",\"env\":[{\"name\":\"HTTPS_PROXY\",\"value\":\"http://kendi:1234\"}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            verify(scriptedMonitorRepo, never()).save(any());
            verify(alertEventRepo, never()).findOpenAlert(eq("eski-senaryo"), anyString());   // ad değişikliği yan etkisi yok
        }

        @Test
        @DisplayName("Sentetik test: koşumun yok sayacağı ad (GOMAXPROCS) → 400 ve k6 ÇALIŞMAZ")
        void scriptedTest_runtimeReservedRejected() throws Exception {
            when(scriptedChecker.isAvailable()).thenReturn(true);
            mvc.perform(post("/api/monitoring/scripted/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"script\":\"export default function(){}\",\"env\":[{\"name\":\"GOMAXPROCS\",\"value\":\"8\"}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.env").exists());
            verify(scriptedChecker, never()).testRun(any(), any(), any(), any());
        }

        // ── Ping ──

        private void stubPingSave() {
            when(pingMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
            when(pingMonitorRepo.save(any(com.sitemonitor.model.PingMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.PingMonitor p = a.getArgument(0); p.setId(77L); return p; });
        }

        private String pingBody(String host, String extra) {
            return "{\"groupName\":\"Grup A\",\"tags\":\"t1\",\"host\":\"" + host + "\",\"teamId\":3" + extra + "}";
        }

        @Test
        @DisplayName("Ping host: '-' ile başlayan ya da biçimsiz host → 400 fields.host; kayıt YOK")
        void createPing_badHost_rejected() throws Exception {
            stubPingSave();
            for (String h : List.of("-f", "-c 1000", "https://x.example.com/a", "x.example.com:80", "a b", "ağ.example.com")) {
                mvc.perform(post("/api/monitoring/ping").session(session("ADMIN")).contentType(JSON).content(pingBody(h, "")))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.fields.host").exists());
            }
            verify(pingMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("Ping host: ad, IPv4, IPv6 ve tek etiketli iç ad bugünkü gibi kabul; packetCount 1..10'a kırpılır")
        void createPing_validHosts_andPacketClamp() throws Exception {
            stubPingSave();
            for (String h : List.of("svc.example.com", "10.0.0.9", "fe80::1", "2001:db8::8a2e:370:7334", "intranet-gw", "srv_01.corp.local.")) {
                mvc.perform(post("/api/monitoring/ping").session(session("ADMIN")).contentType(JSON).content(pingBody(h, "")))
                        .andExpect(status().isOk());
            }
            mvc.perform(post("/api/monitoring/ping").session(session("ADMIN")).contentType(JSON)
                            .content(pingBody("svc.example.com", ",\"packetCount\":50")))
                    .andExpect(status().isOk());
            verify(pingMonitorRepo).save(org.mockito.ArgumentMatchers.argThat(
                    (com.sitemonitor.model.PingMonitor p) -> Integer.valueOf(10).equals(p.getPacketCount())));
            mvc.perform(post("/api/monitoring/ping").session(session("ADMIN")).contentType(JSON)
                            .content(pingBody("svc.example.com", ",\"packetCount\":0")))
                    .andExpect(status().isOk());
            verify(pingMonitorRepo).save(org.mockito.ArgumentMatchers.argThat(
                    (com.sitemonitor.model.PingMonitor p) -> Integer.valueOf(1).equals(p.getPacketCount())));
        }

        @Test
        @DisplayName("Ping güncelleme: DEĞİŞMEYEN eski biçimsiz host muaf; yeni biçimsiz ya da '-' host 400 ve alarm kapatılmaz")
        void updatePing_hostRules() throws Exception {
            com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
            m.setId(78L); m.setHost("https://legacy.example.com"); m.setTeamId(3L); m.setActive(true);
            when(pingMonitorRepo.findById(78L)).thenReturn(Optional.of(m));
            when(pingMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
            mvc.perform(put("/api/monitoring/ping/78").session(session("ADMIN")).contentType(JSON)
                            .content("{\"host\":\"https://legacy.example.com\",\"intervalSeconds\":300}"))
                    .andExpect(status().isOk());
            mvc.perform(put("/api/monitoring/ping/78").session(session("ADMIN")).contentType(JSON)
                            .content("{\"host\":\"-f\"}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.host").exists());
            mvc.perform(put("/api/monitoring/ping/78").session(session("ADMIN")).contentType(JSON)
                            .content("{\"host\":\"yeni host\"}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.host").exists());
            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(), anyString(), any());
        }

        @Test
        @DisplayName("Ping test: '-' ile başlayan host → 400 ve ping ÇALIŞMAZ")
        void testPing_dashHost_rejected() throws Exception {
            mvc.perform(post("/api/monitoring/ping/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"host\":\"-f\"}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.host").exists());
            verify(pingChecker, never()).check(anyString(), anyString(), anyInt(), anyInt());
        }

        // ── DNS kayıt tipi ──

        @Test
        @DisplayName("DNS güncelleme: izin listesi dışı kayıt tipi → 400 fields.recordType; küçük harf normalize; eski tip muaf")
        void updateDns_recordTypeAllowlist() throws Exception {
            com.sitemonitor.model.DnsMonitor m = new com.sitemonitor.model.DnsMonitor();
            m.setId(81L); m.setDomain("a.example.com"); m.setRecordType("A");
            m.setTeamId(3L); m.setActive(true); m.setStandalone(true);
            when(dnsMonitorRepo.findById(81L)).thenReturn(Optional.of(m));
            when(dnsMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));

            mvc.perform(put("/api/monitoring/dns/81").session(session("ADMIN")).contentType(JSON)
                            .content("{\"recordType\":\"SOA\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.fields.recordType").exists());
            verify(dnsMonitorRepo, never()).save(any());

            mvc.perform(put("/api/monitoring/dns/81").session(session("ADMIN")).contentType(JSON)
                            .content("{\"recordType\":\"aaaa\"}"))
                    .andExpect(status().isOk());
            assertThat(m.getRecordType()).isEqualTo("AAAA");

            m.setRecordType("SOA");   // eski sürümden kalmış tip — değişmeden gelirse düzenleme kilitlenmez
            mvc.perform(put("/api/monitoring/dns/81").session(session("ADMIN")).contentType(JSON)
                            .content("{\"recordType\":\"SOA\",\"intervalSeconds\":600}"))
                    .andExpect(status().isOk());
        }

        // ── Yanlış JSON türü ──

        @Test
        @DisplayName("Yanlış alan türü ({\"intervalSeconds\":\"60\"}) → 500 değil 400 VALIDATION_FAILED; sınıf adı sızmaz")
        void wrongJsonType_is400() throws Exception {
            stubPingSave();
            mvc.perform(post("/api/monitoring/ping").session(session("ADMIN")).contentType(JSON)
                            .content(pingBody("svc.example.com", ",\"intervalSeconds\":\"60\"")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("java.lang"))));
        }
    }

    // ═══ Veritabanı sorgu izlemesi (11. tür, 2026-10-31) ═════════════════════════════════════════════════════
    // Motor sınıfları (DbQuerySqlGuard, DbQueryRules, DbQuerySchedule) bu dalda iskelettir → statik sahte. Denetlenen: kapsam
    // (başka takımın bağlantısı görünmez / kullanılamaz, paylaşım okuyucusu bağlantı ayrıntısını görmez), parola ve satır verisi
    // ASLA yanıtta yok, güvenlik reddi alan hatası, beklemeler, silmenin geçmişi temizlemesi.

    private static com.sitemonitor.model.DbConnectionProfile dbqConn(long id, long team) {
        var p = new com.sitemonitor.model.DbConnectionProfile();
        p.setId(id); p.setTeamId(team); p.setName("Sipariş veritabanı (salt okunur)"); p.setDbType("POSTGRESQL");
        p.setHost("db-orders.internal"); p.setPort(5432); p.setDatabaseName("orders");
        p.setUsername("ro_monitor"); p.setPasswordEnc("enc:v1:GIZLI-PAROLA-SIFRELI");
        return p;
    }

    private static com.sitemonitor.model.DbQueryMonitor dbqMonitor(long id, long team, long profile) {
        var m = new com.sitemonitor.model.DbQueryMonitor();
        m.setId(id); m.setTeamId(team); m.setProfileId(profile); m.setActive(true);
        m.setName("Bekleyen siparişler " + id); m.setPurpose("Bekleyen sipariş birikmesini yakalar");
        m.setSqlText("SELECT COUNT(*) FROM orders WHERE state = 'PENDING'");
        m.setScheduleMode("INTERVAL"); m.setIntervalSeconds(300);
        return m;
    }

    /** Motor statiklerinin "her şey geçerli" sahtesi (yalnız sorgu denetimi parametreyle). */
    private static final class DbqEngine implements AutoCloseable {
        final org.mockito.MockedStatic<com.sitemonitor.service.dbquery.DbQuerySqlGuard> guard =
                org.mockito.Mockito.mockStatic(com.sitemonitor.service.dbquery.DbQuerySqlGuard.class);
        final org.mockito.MockedStatic<com.sitemonitor.service.dbquery.DbQueryRules> rules =
                org.mockito.Mockito.mockStatic(com.sitemonitor.service.dbquery.DbQueryRules.class);
        final org.mockito.MockedStatic<com.sitemonitor.service.dbquery.DbQuerySchedule> schedule =
                org.mockito.Mockito.mockStatic(com.sitemonitor.service.dbquery.DbQuerySchedule.class);

        DbqEngine(com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result guardResult) {
            guard.when(() -> com.sitemonitor.service.dbquery.DbQuerySqlGuard.check(any(), any())).thenReturn(guardResult);
            rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.fromApi(any()))
                    .thenReturn(new com.sitemonitor.service.dbquery.DbQueryRules.Parsed(List.of(), List.of()));
            rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.toJson(any())).thenReturn("[]");
            rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.fromJson(any())).thenReturn(List.of());
            rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.toApi(any())).thenReturn(List.of());
            schedule.when(() -> com.sitemonitor.service.dbquery.DbQuerySchedule.fromApi(any())).thenReturn(
                    new com.sitemonitor.service.dbquery.DbQuerySchedule.Spec("INTERVAL", 300, null, List.of(), List.of(), false, List.of()));
            schedule.when(() -> com.sitemonitor.service.dbquery.DbQuerySchedule.validate(any(), anyInt(), any(), any())).thenReturn(List.of());
        }

        static DbqEngine ok() {
            return new DbqEngine(new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result(true, List.of(), List.of("orders")));
        }

        @Override public void close() { guard.close(); rules.close(); schedule.close(); }
    }

    private static String dbqCreateBody(long team, long profile, String name) {
        return "{\"name\":\"" + name + "\",\"team_id\":" + team + ",\"profile_id\":" + profile
                + ",\"group_name\":\"Sipariş\",\"tags\":\"veritabanı\",\"purpose\":\"Bekleyen sipariş birikmesini yakalar\""
                + ",\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}";
    }

    private MockHttpSession dbqUser(long primaryTeam) {
        MockHttpSession s = session("USER");
        s.setAttribute("teamId", primaryTeam);
        s.setAttribute("viewTeamIds", List.of(primaryTeam));
        return s;
    }

    // ── dbq2 (be1, 2026-11-05): sql-fix ucu, liste değer eğilimi, grafik alarm / değişiklik ekleri ─────────────────────

    @org.junit.jupiter.api.Nested
    class Dbq2Be1 {

        @Test
        @DisplayName("sql-fix: MSSQL NOLOCK önerisi gerçek denetimden geçer; satır sınırı tek başına geçmez → nedenli atlandı; denetim / kota YOK")
        void sqlFixNolock() throws Exception {
            mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql\":\"SELECT COUNT(*) FROM dbo.siparis s WHERE s.durum = 'B'\",\"db_type\":\"mssql\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.db_type").value("MSSQL"))
                    .andExpect(jsonPath("$.data.row_limit").value(1000))
                    .andExpect(jsonPath("$.data.fixes.length()").value(1))
                    .andExpect(jsonPath("$.data.fixes[0].code").value("ADD_NOLOCK"))
                    .andExpect(jsonPath("$.data.fixes[0].sql").value("SELECT COUNT(*) FROM dbo.siparis s WITH (NOLOCK) WHERE s.durum = 'B'"))
                    .andExpect(jsonPath("$.data.fixes[0].changed[0]").value("dbo.siparis"))
                    .andExpect(jsonPath("$.data.fixes[0].edits[0].text").value(" WITH (NOLOCK)"))
                    .andExpect(jsonPath("$.data.fixes[0].edits[0].line").value(1))
                    .andExpect(jsonPath("$.data.fixes[0].note").isString())
                    .andExpect(jsonPath("$.data.skipped[0].code").value("ADD_ROW_LIMIT"))
                    // D10: COUNT(*) GROUP BY'sız → tek satır, satır sınırı önerilmez
                    .andExpect(jsonPath("$.data.skipped[0].reason").value("SINGLE_ROW"));
            verify(permissionService, org.mockito.Mockito.atLeastOnce()).require(any(jakarta.servlet.http.HttpSession.class), eq("monitoring.crud"), eq("edit"));
            org.mockito.Mockito.verifyNoInteractions(auditService);
            org.mockito.Mockito.verifyNoInteractions(dbQueryTestQuota);
            org.mockito.Mockito.verifyNoInteractions(dbQueryChecker);
        }

        @Test
        @DisplayName("sql-fix: PG satır sınırı (row_limit) + NOT_MSSQL; aralık dışı satır sınırı / çok uzun sorgu 400 alan hatası")
        void sqlFixRowLimitAndValidation() throws Exception {
            mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql\":\"SELECT id FROM orders ORDER BY id\",\"db_type\":\"POSTGRESQL\",\"row_limit\":250}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.fixes[0].code").value("ADD_ROW_LIMIT"))
                    .andExpect(jsonPath("$.data.fixes[0].sql").value("SELECT id FROM orders ORDER BY id LIMIT 250"))
                    .andExpect(jsonPath("$.data.fixes[0].changed[0]").value("LIMIT 250"))
                    .andExpect(jsonPath("$.data.skipped[0].reason").value("NOT_MSSQL"));
            mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql\":\"SELECT 1\",\"db_type\":\"POSTGRESQL\",\"row_limit\":0}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("row_limit"));
            String huge = "SELECT 1 " + "x".repeat(2 * com.sitemonitor.service.dbquery.DbQuerySqlGuard.MAX_SQL_CHARS);
            mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql\":\"" + huge + "\",\"db_type\":\"POSTGRESQL\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("sql"));
        }

        @Test
        @DisplayName("D10: sql-fix veritabanı türü ZORUNLU — yoksa / tanınmazsa 400 alan db_type (PostgreSQL varsayılmaz)")
        void sqlFixRequiresDbType() throws Exception {
            for (String body : new String[] {"{\"sql\":\"SELECT id FROM t\"}", "{\"sql\":\"SELECT id FROM t\",\"db_type\":\"mysql\"}"}) {
                mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.field").value("db_type"));
            }
        }

        @Test
        @DisplayName("O3: sql-check / sql-fix kapısı — dolu → beklemeden 429 DBQUERY_BUSY + Retry-After; kullanıcı dakikalık sınırı → "
                + "429 RATE_LIMITED; reddedilen istek ayrıştırmaz")
        void interactiveGate() throws Exception {
            MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                    applicationContext.getBean(MonitoringController.class));
            Object saved = org.springframework.test.util.ReflectionTestUtils.getField(controller, "dbqInteractiveGate");
            var gate = new com.sitemonitor.service.dbquery.DbQueryInteractiveGate(1, System::currentTimeMillis);
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "dbqInteractiveGate", gate);
            try {
                var held = gate.tryEnter("baska", com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Kind.CHECK).ticket();
                long t0 = System.nanoTime();
                mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content("{\"sql\":\"SELECT id FROM t\",\"db_type\":\"postgresql\"}"))
                        .andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.code").value("DBQUERY_BUSY"))
                        .andExpect(header().string("Retry-After", "1"));
                mvc.perform(post("/api/monitoring/dbquery/sql-check").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content("{\"sql\":\"SELECT id FROM t\"}"))
                        .andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.code").value("DBQUERY_BUSY"));
                assertThat(java.time.Duration.ofNanos(System.nanoTime() - t0)).isLessThan(java.time.Duration.ofSeconds(2));   // beklemez
                held.close();
                for (int i = 0; i < com.sitemonitor.service.dbquery.DbQueryInteractiveGate.FIX_PER_MINUTE; i++)
                    gate.tryEnter("u", com.sitemonitor.service.dbquery.DbQueryInteractiveGate.Kind.FIX).ticket().close();
                mvc.perform(post("/api/monitoring/dbquery/sql-fix").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content("{\"sql\":\"SELECT id FROM t\",\"db_type\":\"postgresql\"}"))
                        .andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                        .andExpect(jsonPath("$.retry_after_seconds").isNumber());
                // canlı denetimin sınırı ayrı — düzeltme sınırı dolu iken denetim geçer
                mvc.perform(post("/api/monitoring/dbquery/sql-check").session(dbqUser(1L)).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .content("{\"sql\":\"SELECT id FROM t\"}"))
                        .andExpect(status().isOk());
            } finally {
                org.springframework.test.util.ReflectionTestUtils.setField(controller, "dbqInteractiveGate", saved);
            }
        }

        @Test
        @DisplayName("liste: değer eğilimi tek gruplu sorguyla (24 saatlik nokta + yön); değeri olmayan izlemede alan YOK; 60 sn bellek")
        void listValueTrend() throws Exception {
            var a = dbqMonitor(41L, 1L, 5L);
            var b = dbqMonitor(42L, 1L, 5L);
            when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
            when(dbQueryCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
            when(dbConnectionRepo.findAllById(any())).thenReturn(List.of(dbqConn(5L, 1L)));
            java.time.Instant first = com.sitemonitor.service.dbquery.DbQueryValueTrend.firstHour(java.time.Instant.now());
            String h1 = com.sitemonitor.service.dbquery.DbQueryValueTrend.hourKey(first.plus(20, java.time.temporal.ChronoUnit.HOURS));
            String h2 = com.sitemonitor.service.dbquery.DbQueryValueTrend.hourKey(first.plus(22, java.time.temporal.ChronoUnit.HOURS));
            when(dbQueryCheckRepo.valueTrendBuckets(any(), anyString())).thenReturn(List.<Object[]>of(
                    new Object[] {41L, h1, 100.0}, new Object[] {41L, h2, 150.0}));
            mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(1L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].value_trend.points.length()").value(24))
                    .andExpect(jsonPath("$.data[0].value_trend.delta_pct").value(50.0))
                    .andExpect(jsonPath("$.data[0].value_trend.direction").value("up"))
                    .andExpect(jsonPath("$.data[1].value_trend").doesNotExist());
            mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(1L))).andExpect(status().isOk());
            verify(dbQueryCheckRepo, org.mockito.Mockito.times(1)).valueTrendBuckets(argThat(ids -> ids.containsAll(List.of(41L, 42L))), anyString());
        }

        @Test
        @DisplayName("D7: değer eğilimi tek uçuş — eşzamanlı iki liste isteği tek sorgu (ikincisi okumanın bitmesini bekler); okuma "
                + "bütçeyi aşarsa bekleyen istek eğilimsiz döner (bilinmiyor), takılmaz")
        void listValueTrendSingleFlight() throws Exception {
            MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                    applicationContext.getBean(MonitoringController.class));
            java.util.concurrent.locks.ReentrantLock lock = (java.util.concurrent.locks.ReentrantLock)
                    org.springframework.test.util.ReflectionTestUtils.getField(controller, "dbqTrendRefresh");
            when(dbQueryCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
            when(dbConnectionRepo.findAllById(any())).thenReturn(List.of(dbqConn(5L, 1L)));
            java.time.Instant first = com.sitemonitor.service.dbquery.DbQueryValueTrend.firstHour(java.time.Instant.now());
            String h1 = com.sitemonitor.service.dbquery.DbQueryValueTrend.hourKey(first.plus(20, java.time.temporal.ChronoUnit.HOURS));
            String h2 = com.sitemonitor.service.dbquery.DbQueryValueTrend.hourKey(first.plus(22, java.time.temporal.ChronoUnit.HOURS));
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                // 1) tek uçuş: ikinci istek kilidi bekler, birincinin okuduğunu bellekten alır
                when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(dbqMonitor(61L, 1L, 5L)));
                java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
                when(dbQueryCheckRepo.valueTrendBuckets(argThat(ids -> ids != null && ids.contains(61L)), anyString())).thenAnswer(i -> {
                    entered.countDown();
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return List.<Object[]>of(new Object[] {61L, h1, 10.0}, new Object[] {61L, h2, 20.0});
                });
                java.util.concurrent.Callable<String> list = () -> mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(1L)))
                        .andReturn().getResponse().getContentAsString();
                var f1 = ex.submit(list);
                assertThat(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var f2 = ex.submit(list);
                long until = System.currentTimeMillis() + 10_000;
                while (!lock.hasQueuedThreads() && System.currentTimeMillis() < until) Thread.onSpinWait();
                assertThat(lock.hasQueuedThreads()).isTrue();
                release.countDown();
                assertThat(f1.get(10, java.util.concurrent.TimeUnit.SECONDS)).contains("value_trend");
                assertThat(f2.get(10, java.util.concurrent.TimeUnit.SECONDS)).contains("value_trend");
                verify(dbQueryCheckRepo, org.mockito.Mockito.times(1)).valueTrendBuckets(argThat(ids -> ids != null && ids.contains(61L)), anyString());

                // 2) bütçe: okuma bütçeden uzun sürerse bekleyen istek eğilimsiz ve bütçe kadar sonra döner
                when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(dbqMonitor(63L, 1L, 5L)));
                java.util.concurrent.CountDownLatch entered2 = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch release2 = new java.util.concurrent.CountDownLatch(1);
                when(dbQueryCheckRepo.valueTrendBuckets(argThat(ids -> ids != null && ids.contains(63L)), anyString())).thenAnswer(i -> {
                    entered2.countDown();
                    release2.await(20, java.util.concurrent.TimeUnit.SECONDS);
                    return List.<Object[]>of(new Object[] {63L, h1, 10.0}, new Object[] {63L, h2, 20.0});
                });
                var slow = ex.submit(list);
                assertThat(entered2.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                long t0 = System.nanoTime();
                String waited = ex.submit(list).get(15, java.util.concurrent.TimeUnit.SECONDS);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                assertThat(waited).contains("\"id\":63").doesNotContain("value_trend");
                assertThat(ms).isLessThan(MonitoringController.DBQUERY_TREND_BUDGET_MS + 4_000);
                release2.countDown();
                assertThat(slow.get(10, java.util.concurrent.TimeUnit.SECONDS)).contains("value_trend");
            } finally {
                ex.shutdownNow();
            }
        }

        @Test
        @DisplayName("liste: eğilim okunamazsa alan yazılmaz (bilinmiyor ≠ düz), liste yine döner")
        void listValueTrendUnreadable() throws Exception {
            var a = dbqMonitor(43L, 1L, 5L);
            when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a));
            when(dbQueryCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
            when(dbConnectionRepo.findAllById(any())).thenReturn(List.of(dbqConn(5L, 1L)));
            when(dbQueryCheckRepo.valueTrendBuckets(any(), anyString())).thenThrow(new IllegalStateException("db"));
            mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(1L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].id").value(43))
                    .andExpect(jsonPath("$.data[0].value_trend").doesNotExist());
        }

        @Test
        @DisplayName("grafik: aralıktaki alarm dönemleri (yalnız bu izlemenin — sahiplik) eskiden yeniye + değişiklik işaretleri (yalnız alan ADLARI, değer yok)")
        void seriesAlarmsAndChanges() throws Exception {
            var mon = dbqMonitor(95L, 1L, 5L);
            // İ1 madde 5 (2026-12-03): alarm dönemleri yalnız alarm okuma izniyle
            when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(true);
            when(dbQueryMonitorRepo.findById(95L)).thenReturn(Optional.of(mon));
            when(dbQueryCheckRepo.seriesRaw(eq(95L), anyString(), anyString(), anyInt())).thenReturn(List.of());
            com.sitemonitor.model.AlertEvent open = new com.sitemonitor.model.AlertEvent();
            open.setDomain(mon.getName()); open.setAlertType("DBQUERY_THRESHOLD"); open.setAlertLevel("CRITICAL");
            open.setCreatedAt("2026-11-05T09:00:00"); open.setResolved(false); open.setContextJson("{\"monitor_id\":95}");
            com.sitemonitor.model.AlertEvent closed = new com.sitemonitor.model.AlertEvent();
            closed.setDomain(mon.getName()); closed.setAlertType("DBQUERY_FAIL"); closed.setAlertLevel("HIGH");
            closed.setCreatedAt("2026-11-04T08:00:00"); closed.setResolved(true); closed.setResolvedAt("2026-11-04T08:20:00");
            closed.setContextJson("{\"monitor_id\":95}");
            com.sitemonitor.model.AlertEvent foreign = new com.sitemonitor.model.AlertEvent();   // aynı adlı, silinmiş başka izlemenin alarmı
            foreign.setDomain(mon.getName()); foreign.setAlertType("DBQUERY_FAIL"); foreign.setAlertLevel("HIGH");
            foreign.setCreatedAt("2026-11-03T08:00:00"); foreign.setResolved(true); foreign.setResolvedAt("2026-11-03T09:00:00");
            foreign.setContextJson("{\"monitor_id\":7}");
            when(alertEventRepo.findOverlappingNewest(eq(mon.getName()), any(), anyString(), anyString(), any()))
                    .thenReturn(List.of(open, closed, foreign));
            when(changeLogRepo.changeMarks(eq("DBQUERY"), eq(95L), anyString(), anyString(), eq(200))).thenReturn(List.<Object[]>of(
                    new Object[] {"2026-11-04T12:00:00", "UPDATE",
                            "{\"sqlText\":{\"from\":\"SELECT gizli\",\"to\":\"SELECT yeni\"},\"rulesJson\":{\"from\":\"[]\",\"to\":\"[1]\"}}"},
                    new Object[] {"2026-11-01T10:00:00", "CREATE", null}));
            String body = mvc.perform(get("/api/monitoring/dbquery/95/response-series").param("metric", "value").session(dbqUser(1L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.alarms.length()").value(2))
                    .andExpect(jsonPath("$.data.alarms[0].from").value("2026-11-04T08:00:00"))
                    .andExpect(jsonPath("$.data.alarms[0].to").value("2026-11-04T08:20:00"))
                    .andExpect(jsonPath("$.data.alarms[0].type").value("DBQUERY_FAIL"))
                    .andExpect(jsonPath("$.data.alarms[1].to").doesNotExist())
                    .andExpect(jsonPath("$.data.alarms[1].level").value("CRITICAL"))
                    .andExpect(jsonPath("$.data.changes.length()").value(2))
                    .andExpect(jsonPath("$.data.changes[0].event").value("CREATE"))
                    .andExpect(jsonPath("$.data.changes[0].fields.length()").value(0))
                    .andExpect(jsonPath("$.data.changes[1].at").value("2026-11-04T12:00:00"))
                    .andExpect(jsonPath("$.data.changes[1].fields[0]").value("sqlText"))
                    .andExpect(jsonPath("$.data.changes[1].fields[1]").value("rulesJson"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("SELECT gizli").doesNotContain("SELECT yeni");
            // D12: veritabanında sınırlı okuma (en yeni 2 × 200), sınırsız sorgu hiç çağrılmaz
            verify(alertEventRepo).findOverlappingNewest(eq(mon.getName()), any(), anyString(), anyString(),
                    argThat(pg -> pg != null && pg.getPageNumber() == 0 && pg.getPageSize() == 2 * MonitoringController.DBQUERY_SERIES_MARKS_MAX));
            verify(alertEventRepo, never()).findOverlappingForHistory(anyString(), any(), anyString(), anyString());
        }

        @Test
        @DisplayName("grafik: alarm / değişiklik okunamazsa alan null (uydurma boş liste değil), seri yine döner")
        void seriesMarksUnreadable() throws Exception {
            var mon = dbqMonitor(96L, 1L, 5L);
            when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(true);
            when(dbQueryMonitorRepo.findById(96L)).thenReturn(Optional.of(mon));
            when(dbQueryCheckRepo.seriesRaw(eq(96L), anyString(), anyString(), anyInt())).thenReturn(List.of());
            when(alertEventRepo.findOverlappingNewest(anyString(), any(), anyString(), anyString(), any())).thenThrow(new IllegalStateException("db"));
            when(changeLogRepo.changeMarks(anyString(), anyLong(), anyString(), anyString(), anyInt())).thenThrow(new IllegalStateException("db"));
            mvc.perform(get("/api/monitoring/dbquery/96/response-series").session(dbqUser(1L)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.alarms").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.data.changes").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.data.metric").value("duration"));
        }

        @Test
        @DisplayName("değişiklik alan adları: üst düzey anahtarlar (≤ 100); nesne değil / bozuk / boş JSON → boş liste")
        void changedFields() {
            assertThat(MonitoringController.dbqChangedFields("{\"a\":{\"from\":1,\"to\":2},\"b\":{}}")).containsExactly("a", "b");
            assertThat(MonitoringController.dbqChangedFields("[1,2]")).isEmpty();
            assertThat(MonitoringController.dbqChangedFields("{bozuk")).isEmpty();
            assertThat(MonitoringController.dbqChangedFields(null)).isEmpty();
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < 150; i++) sb.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":1");
            assertThat(MonitoringController.dbqChangedFields(sb.append('}').toString())).hasSize(100);
        }
    }

    @Test
    @DisplayName("DBQUERY liste: paylaşım okuyucusu bağlantının adını görür, sunucu / veritabanı ayrıntısını GÖRMEZ; parola hiçbir yanıtta yok")
    void dbquery_list_grantReaderSeesProfileSummaryOnly() throws Exception {
        var mon = dbqMonitor(31L, 1L, 5L);
        when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(mon));
        when(dbQueryCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(dbConnectionRepo.findAllById(any())).thenReturn(List.of(dbqConn(5L, 1L)));

        MockHttpSession grant = dbqUser(3L);
        grant.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(1L));
        String body = mvc.perform(get("/api/monitoring/dbquery").session(grant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].profile.name").value("Sipariş veritabanı (salt okunur)"))
                .andExpect(jsonPath("$.data[0].profile.db_type").value("POSTGRESQL"))
                .andExpect(jsonPath("$.data[0].profile.host").doesNotExist())
                .andExpect(jsonPath("$.data[0].profile.database_name").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("GIZLI-PAROLA").doesNotContain("password").doesNotContain("ro_monitor");

        // Takımın kendi kişisi (ya da global admin) ayrıntıyı görür
        mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].profile.host").value("db-orders.internal"));

        // Başka takım: izleme hiç listelenmez (IDOR)
        mvc.perform(get("/api/monitoring/dbquery").session(dbqUser(9L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("DBQUERY oluşturma: başka takımın bağlantısı — global admin 400 DBQUERY_CONNECTION_OTHER_TEAM, takım kullanıcısı 'bulunamadı'")
    void dbquery_create_otherTeamConnectionRefused() throws Exception {
        when(dbConnectionRepo.findById(9L)).thenReturn(Optional.of(dbqConn(9L, 2L)));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 9L, "Sipariş birikmesi")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("DBQUERY_CONNECTION_OTHER_TEAM"))
                    .andExpect(jsonPath("$.field").value("profile_id"));

            // Takım 1 kullanıcısı takım 2'nin bağlantısını GÖREMEZ → var olduğu da söylenmez (yalnız "bulunamadı")
            String body = mvc.perform(post("/api/monitoring/dbquery").session(dbqUser(1L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 9L, "Sipariş birikmesi")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.fields.profile_id").exists())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("OTHER_TEAM").doesNotContain("db-orders");
        }
        verify(dbQueryMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("DBQUERY oluşturma: güvenlik denetimi reddi → 400 DBQUERY_SQL_REJECTED, alan sql_text + ihlal listesi; kaydedilmez")
    void dbquery_create_guardRejectionIsFieldError() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        var rejected = new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result(false, List.of(
                new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Violation("WRITE_STATEMENT", "DELETE",
                        "Yalnız okuma sorgusu (SELECT) çalıştırılabilir.", 1, 1)), List.of());
        try (DbqEngine engine = new DbqEngine(rejected)) {
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Sipariş birikmesi")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("DBQUERY_SQL_REJECTED"))
                    .andExpect(jsonPath("$.field").value("sql_text"))
                    .andExpect(jsonPath("$.violations[0].code").value("WRITE_STATEMENT"))
                    .andExpect(jsonPath("$.violations[0].line").value(1));
        }
        verify(dbQueryMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("DBQUERY oluşturma: geçerli kayıt kaydedilir, yanıtta parola / kullanıcı adı yok; aynı ad 409 DUPLICATE_RECORD")
    void dbquery_create_savesAndDuplicateNameRefused() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            m.setId(77L);
            return m;
        });
        try (DbqEngine engine = DbqEngine.ok()) {
            String body = mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Sipariş birikmesi")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(77))
                    .andExpect(jsonPath("$.data.profile_id").value(5))
                    .andExpect(jsonPath("$.data.purpose").value("Bekleyen sipariş birikmesini yakalar"))
                    .andExpect(jsonPath("$.data.status").doesNotExist())   // henüz çalışmadı: durum YOK (bilinmiyor ≠ sağlıklı)
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("GIZLI-PAROLA").doesNotContain("password");
            org.mockito.ArgumentCaptor<com.sitemonitor.model.DbQueryMonitor> cap =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DbQueryMonitor.class);
            verify(dbQueryMonitorRepo).save(cap.capture());
            assertThat(cap.getValue().getSqlHash()).hasSize(16);
            assertThat(cap.getValue().getTeamId()).isEqualTo(1L);

            when(dbQueryMonitorRepo.existsDuplicateName(eq("Sipariş birikmesi"), any())).thenReturn(true);
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Sipariş birikmesi")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DUPLICATE_RECORD"))
                    .andExpect(jsonPath("$.field").value("name"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("tüm takımlarda tekil")));
        }
    }

    @Test
    @DisplayName("DBQUERY dene: yanıtta SATIR VERİSİ yok (yalnız kolon adları / sayılar); oturum başına bekleme → ikinci istek 429")
    void dbquery_test_returnsNoRowDataAndHasCooldown() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryChecker.test(any(), any())).thenReturn(new com.sitemonitor.service.dbquery.DbQueryCheckerService.Result(
                "OK", "NONE", 42L, 1, false,
                List.of(new com.sitemonitor.service.dbquery.DbQueryRunner.Column("musteri_tckn", "VARCHAR")),
                List.of("musteri_tckn"), List.of(List.of("12345678901-GIZLI-SATIR")), List.of(), false,
                List.of(), 1.0, false, null, null, "2026-10-31T10:00:00", "abcd", 5L, "PostgreSQL 16"));
        MockHttpSession s = session("ADMIN");
        String req = "{\"profile_id\":5,\"sql_text\":\"SELECT musteri_tckn FROM musteri\",\"rules\":[]}";
        try (DbqEngine engine = DbqEngine.ok()) {
            String body = mvc.perform(post("/api/monitoring/dbquery/test").session(s)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("OK"))
                    .andExpect(jsonPath("$.data.row_count").value(1))
                    .andExpect(jsonPath("$.data.columns[0].name").value("musteri_tckn"))
                    .andExpect(jsonPath("$.data.guard.ok").value(true))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("12345678901").doesNotContain("mail_rows").doesNotContain("GIZLI-PAROLA");

            mvc.perform(post("/api/monitoring/dbquery/test").session(s)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(req))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                    .andExpect(header().exists("Retry-After"));
        }
        verify(dbQueryChecker, org.mockito.Mockito.times(1)).test(any(), any());
    }

    @Test
    @DisplayName("DBQUERY dene: başka takımın bağlantısıyla deneme yapılamaz (bağlantı 'bulunamadı'); motor hiç çağrılmaz")
    void dbquery_test_otherTeamConnectionUnusable() throws Exception {
        when(dbConnectionRepo.findById(9L)).thenReturn(Optional.of(dbqConn(9L, 2L)));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(dbqUser(1L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"profile_id\":9,\"sql_text\":\"SELECT 1\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("profile_id"));
        }
        verify(dbQueryChecker, never()).test(any(), any());
    }

    @Test
    @DisplayName("DBQUERY elle kontrol: eşzamanlılık dolu (SKIPPED) → 429 DBQUERY_BUSY ve bekleme geri verilir; sonra 200, ardından 429 RATE_LIMITED")
    void dbquery_trigger_busyRefundsCooldown() throws Exception {
        var mon = dbqMonitor(701L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(701L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        when(schedulerService.triggerDbQueryCheck(any()))
                .thenReturn(java.util.Map.of("status", "SKIPPED", "failure_reason", "DB_BUSY"))
                .thenReturn(java.util.Map.of("status", "OK"));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/701/check").session(session("ADMIN")))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_BUSY"));
            mvc.perform(post("/api/monitoring/dbquery/701/check").session(session("ADMIN")))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/monitoring/dbquery/701/check").session(session("ADMIN")))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        }
        verify(schedulerService, org.mockito.Mockito.times(2)).triggerDbQueryCheck(any());
        // Elle değerlendirme yalnız GERÇEKTEN çalışan kontrolde (aynı sonuçla, ikinci sorgu yok)
        verify(schedulerService, org.mockito.Mockito.times(1)).evaluateDbQueryNow(any(), any());
    }

    @Test
    @DisplayName("DBQUERY güncelleme: paylaşımla düzenleyen kişi izlemenin BAĞLANTISINI değiştiremez (403)")
    void dbquery_update_grantEditorCannotChangeConnection() throws Exception {
        var mon = dbqMonitor(41L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(41L)).thenReturn(Optional.of(mon));
        MockHttpSession grant = dbqUser(3L);
        grant.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(1L));
        grant.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, List.of(1L));
        grant.setAttribute(SessionScope.ATTR_GRANT_EDIT, List.of(1L));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(put("/api/monitoring/dbquery/41").session(grant)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"profile_id\":6}"))
                    .andExpect(status().isForbidden());
        }
        verify(dbQueryMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("DBQUERY geçmiş: only=problem → status <> 'OK' (ihlal + hata); Hatalı sayacı / status=fail = yalnız ok=false; başka takımın izlemesinin geçmişi 403")
    void dbquery_history_problemFilterAndScope() throws Exception {
        var mon = dbqMonitor(51L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(51L)).thenReturn(Optional.of(mon));
        var c = new com.sitemonitor.model.DbQueryCheck();
        c.setId(1L); c.setMonitorId(51L); c.setCheckedAt("2026-10-30T10:00:00"); c.setOk(true);
        c.setStatus("BREACH"); c.setRowCount(12); c.setDurationMs(40);
        when(dbQueryCheckRepo.findByMonitorIdAndStatusNotAndCheckedAtBetween(eq(51L), eq("OK"), anyString(), anyString(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(c)));
        mvc.perform(get("/api/monitoring/dbquery/51/history").param("only", "problem").session(session("ADMIN")))
                .andExpect(status().isOk());
        verify(dbQueryCheckRepo).findByMonitorIdAndStatusNotAndCheckedAtBetween(eq(51L), eq("OK"), anyString(), anyString(), any());
        verify(dbQueryCheckRepo, never()).findByMonitorIdAndCheckedAtBetween(eq(51L), anyString(), anyString(), any());
        // Ortak "Hatalı" sayacı + erişilebilirlik = YALNIZ çalıştırılamayan sorgu (ok=false); ihlal kesinti sayılmaz
        verify(dbQueryCheckRepo, org.mockito.Mockito.atLeastOnce()).countByMonitorIdAndOkFalseAndCheckedAtBetween(eq(51L), anyString(), anyString());
        verify(dbQueryCheckRepo, never()).countByMonitorIdAndStatusNotAndCheckedAtBetween(eq(51L), anyString(), anyString(), anyString());
        // Ortak süzgeç (status=fail) = yalnız hata satırları
        when(dbQueryCheckRepo.findByMonitorIdAndOkFalseAndCheckedAtBetween(eq(51L), anyString(), anyString(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
        mvc.perform(get("/api/monitoring/dbquery/51/history").param("status", "fail").session(session("ADMIN")))
                .andExpect(status().isOk());
        verify(dbQueryCheckRepo).findByMonitorIdAndOkFalseAndCheckedAtBetween(eq(51L), anyString(), anyString(), any());

        mvc.perform(get("/api/monitoring/dbquery/51/history").session(dbqUser(9L)))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("DBQUERY silme: kontroller + alarm anı satırları silinir, açık alarm sessizce kapanır; yetkisiz USER 403")
    void dbquery_delete_cleansHistory() throws Exception {
        var mon = dbqMonitor(61L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(61L)).thenReturn(Optional.of(mon));
        mvc.perform(delete("/api/monitoring/dbquery/61").session(dbqUser(9L)))
                .andExpect(status().isForbidden());
        verify(dbQueryMonitorRepo, never()).delete(any());

        mvc.perform(delete("/api/monitoring/dbquery/61").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
        verify(dbQueryAlertRowsRepo).deleteByMonitorId(61L);
        verify(dbQueryCheckRepo).deleteByMonitorId(61L);
        verify(dbQueryMonitorRepo).delete(mon);
        verify(escalationService).resolveOpenAlertsSilently(eq(mon.getName()), any(), anyString(), any());
    }

    @Test
    @DisplayName("DBQUERY varsayılanlar: /defaults dbquery bloğunu taşır (aralık 300 sn)")
    void dbquery_defaults() throws Exception {
        // Sahte ayar servisi varsayılanı DÖNDÜRMEZ (null / 0) — uç Map.of kurduğu için gerçek davranışı (varsayılanı) kur.
        when(appSettings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        mvc.perform(get("/api/monitoring/defaults").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dbquery.interval_seconds").value(300))
                .andExpect(jsonPath("$.data.dbquery.max_timeout_seconds").value(60))
                .andExpect(jsonPath("$.data.dbquery.plan_check_mode").value("WARN"));
    }

    // ── İnceleme 2026-10-31 düzeltmeleri (API / yetki / veri) ────────────────────────────────────────────────────

    /** Kendi takımı {@code ownTeam}; {@code shared} takımında paylaşım (VIEW her zaman, düzeyler birikimli). */
    private MockHttpSession dbqGrantee(long ownTeam, long shared, boolean execute, boolean edit, boolean delete) {
        MockHttpSession s = dbqUser(ownTeam);
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(shared));
        if (execute || edit || delete) s.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, List.of(shared));
        if (edit || delete) s.setAttribute(SessionScope.ATTR_GRANT_EDIT, List.of(shared));
        if (delete) s.setAttribute(SessionScope.ATTR_GRANT_DELETE, List.of(shared));
        return s;
    }

    /** 7/24 izleme ekibi operatörü (rol USER; kendi takımı {@code ownTeam}). */
    private MockHttpSession dbqNocOperator(long ownTeam) {
        MockHttpSession s = dbqUser(ownTeam);
        s.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        s.setAttribute(SessionScope.ATTR_NOC_TEAM_IDS, List.of(ownTeam));
        return s;
    }

    private static com.sitemonitor.model.MonitorChangeLog dbqSnap(long monitorId, int seq, long team, String json) {
        com.sitemonitor.model.MonitorChangeLog row = new com.sitemonitor.model.MonitorChangeLog();
        row.setId(1000L + seq); row.setResourceKind("DBQUERY"); row.setResourceId(monitorId); row.setSeq(seq); row.setTeamId(team);
        row.setResourceName("Bekleyen siparişler " + monitorId);
        row.setSnapshot(json);
        return row;
    }

    @Test
    @DisplayName("İnceleme Y1 / K5: 7/24 operatörü her takımın izlemesini listeler ama bağlantının YALNIZ adını ve türünü görür (sunucu / port / veritabanı yok)")
    void dbquery_list_nocOperatorSeesProfileSummaryOnly() throws Exception {
        var mon = dbqMonitor(32L, 1L, 5L);
        when(dbQueryMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(mon));
        when(dbQueryCheckRepo.findLatestPerMonitor()).thenReturn(List.of());
        when(dbConnectionRepo.findAllById(any())).thenReturn(List.of(dbqConn(5L, 1L)));
        String body = mvc.perform(get("/api/monitoring/dbquery").session(dbqNocOperator(7L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].profile.name").value("Sipariş veritabanı (salt okunur)"))
                .andExpect(jsonPath("$.data[0].profile.db_type").value("POSTGRESQL"))
                .andExpect(jsonPath("$.data[0].profile.host").doesNotExist())
                .andExpect(jsonPath("$.data[0].profile.port").doesNotExist())
                .andExpect(jsonPath("$.data[0].profile.database_name").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("db-orders.internal").doesNotContain("GIZLI-PAROLA").doesNotContain("ro_monitor");

        // Global görüntüleyici (AUDIT) bağlantıyı görebilir → ayrıntı da görünür (bağlantı ucuyla tek kural)
        MockHttpSession audit = session("AUDIT");
        mvc.perform(get("/api/monitoring/dbquery").session(audit))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].profile.host").value("db-orders.internal"));
    }

    @Test
    @DisplayName("İnceleme Y2 + O1 / K2: EDIT paylaşımlı kişi SQL / kural / maske / mail / sınır alanlarını değiştiremez (403, kayıt yok); aynı değerler "
            + "gövdeden düşer, ad / grup / zamanlama değişir")
    void dbquery_update_grantEditorLockedFields() throws Exception {
        var mon = dbqMonitor(42L, 1L, 5L);
        mon.setMaskedColumnsJson("[\"tckn\"]");
        mon.setMailSubjectTemplate("Sipariş birikmesi");
        when(dbQueryMonitorRepo.findById(42L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        MockHttpSession grant = dbqGrantee(3L, 1L, true, true, false);
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            for (String change : List.of(
                    "{\"sql_text\":\"SELECT tckn FROM musteri WHERE id = 42\"}",
                    "{\"sqlText\":\"SELECT tckn FROM musteri WHERE id = 42\"}",
                    "{\"masked_columns\":[]}",
                    "{\"mail_include_rows\":false}",
                    "{\"mail_columns\":[\"tckn\"]}",
                    "{\"mail_subject_template\":\"Başka konu\"}",
                    "{\"rule_logic\":\"ALL\"}",
                    "{\"slow_query_ms\":5000}",
                    "{\"query_timeout_seconds\":45}",
                    "{\"max_rows\":10}",
                    "{\"profile_id\":6}")) {
                mvc.perform(put("/api/monitoring/dbquery/42").session(grant).contentType(json).content(change))
                        .andExpect(status().isForbidden());
            }
            // Kurallar (alarm SEVİYESİ kuraldan gelir): farklı kural → 403
            var rule = new com.sitemonitor.service.dbquery.DbQueryRules.Rule("r1", "Bekleyen", "ROW_COUNT", null, null, "GT", null,
                    null, new com.sitemonitor.service.dbquery.DbQueryRules.Threshold(1.0, null, null, null), null);
            engine.rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.fromApi(any()))
                    .thenReturn(new com.sitemonitor.service.dbquery.DbQueryRules.Parsed(List.of(rule), List.of()));
            mvc.perform(put("/api/monitoring/dbquery/42").session(grant).contentType(json)
                            .content("{\"rules\":[{\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"critical\":1}]}"))
                    .andExpect(status().isForbidden());
            verify(dbQueryMonitorRepo, never()).save(any());

            // Tam form: kilitli alanlar KAYITLI değerle aynı (düşer) + ad / grup / zamanlama değişimi → kaydedilir
            engine.rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.fromApi(any()))
                    .thenReturn(new com.sitemonitor.service.dbquery.DbQueryRules.Parsed(List.of(), List.of()));
            String full = "{\"name\":\"Yeni ad\",\"group_name\":\"Sipariş\",\"tags\":\"veritabanı\",\"interval_seconds\":600,"
                    + "\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders WHERE state = 'PENDING'\",\"rules\":[],"
                    + "\"rule_logic\":\"ANY\",\"masked_columns\":[\"tckn\"],\"mail_include_rows\":true,\"mail_columns\":[],"
                    + "\"mail_subject_template\":\"Sipariş birikmesi\",\"slow_query_ms\":null,\"query_timeout_seconds\":30,\"max_rows\":1000}";
            mvc.perform(put("/api/monitoring/dbquery/42").session(grant).contentType(json).content(full))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.routing_locked").value(true));
            engine.schedule.verify(() -> com.sitemonitor.service.dbquery.DbQuerySchedule.apply(any(), any(), any(), any()));
        }
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DbQueryMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DbQueryMonitor.class);
        verify(dbQueryMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getName()).isEqualTo("Yeni ad");
        assertThat(cap.getValue().getSqlText()).isEqualTo("SELECT COUNT(*) FROM orders WHERE state = 'PENDING'");
        assertThat(cap.getValue().getMaskedColumnsJson()).isEqualTo("[\"tckn\"]");
        assertThat(cap.getValue().getMailIncludeRows()).isTrue();
        assertThat(cap.getValue().getProfileId()).isEqualTo(5L);
    }

    @Test
    @DisplayName("İnceleme K2: kendi kapsamıyla düzenleyen kişi aynı alanları serbestçe değiştirir (kilit yalnız paylaşımda)")
    void dbquery_update_ownerChangesLockedFieldsFreely() throws Exception {
        var mon = dbqMonitor(46L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(46L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(put("/api/monitoring/dbquery/46").session(dbqUser(1L))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"masked_columns\":[\"tckn\"],\"mail_include_rows\":false}"))
                    .andExpect(status().isOk());
        }
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DbQueryMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DbQueryMonitor.class);
        verify(dbQueryMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getSqlText()).isEqualTo("SELECT COUNT(*) FROM orders");
        assertThat(cap.getValue().getMailIncludeRows()).isFalse();
    }

    @Test
    @DisplayName("İnceleme K6: zamanlama değişince plan zamanlayıcıyla sıfırlanır (dbQueryScheduleChanged); yalnız sorgu değişince sıfırlanmaz")
    void dbquery_update_scheduleChangeReplans() throws Exception {
        var mon = dbqMonitor(47L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(47L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(put("/api/monitoring/dbquery/47").session(dbqUser(1L)).contentType(json)
                            .content("{\"sql_text\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().isOk());
            verify(schedulerService, never()).dbQueryScheduleChanged(anyLong());

            engine.schedule.when(() -> com.sitemonitor.service.dbquery.DbQuerySchedule.apply(any(), any(), any(), any()))
                    .thenAnswer(i -> { ((com.sitemonitor.model.DbQueryMonitor) i.getArgument(1)).setIntervalSeconds(900); return null; });
            mvc.perform(put("/api/monitoring/dbquery/47").session(dbqUser(1L)).contentType(json)
                            .content("{\"interval_seconds\":900}"))
                    .andExpect(status().isOk());
            verify(schedulerService, org.mockito.Mockito.times(1)).dbQueryScheduleChanged(47L);
            verify(schedulerService, never()).dbQueryActiveChanged(anyLong());

            // Duraklatma: atlama sayacı / bekleyen yeniden deneme zamanlayıcıda sıfırlanır
            mvc.perform(put("/api/monitoring/dbquery/47").session(dbqUser(1L)).contentType(json)
                            .content("{\"active\":false}"))
                    .andExpect(status().isOk());
            verify(schedulerService, org.mockito.Mockito.times(1)).dbQueryActiveChanged(47L);
        }
    }

    @Test
    @DisplayName("İnceleme K2: paylaşımla erişilen takımda izleme oluşturulamaz / oraya kopyalanamaz → 403 DBQUERY_GRANT_TEAM; kendi takımına serbest")
    void dbquery_create_inGrantTeamRefused() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbConnectionRepo.findById(8L)).thenReturn(Optional.of(dbqConn(8L, 3L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            m.setId(78L);
            return m;
        });
        MockHttpSession grant = dbqGrantee(3L, 1L, true, true, true);
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery").session(grant).contentType(json)
                            .content(dbqCreateBody(1L, 5L, "Sipariş birikmesi (kopya)")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("DBQUERY_GRANT_TEAM"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Paylaşımla erişilen takımda")));
            verify(dbQueryMonitorRepo, never()).save(any());

            mvc.perform(post("/api/monitoring/dbquery").session(grant).contentType(json)
                            .content(dbqCreateBody(3L, 8L, "Kendi takımımın izlemesi")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(78));
        }
    }

    @Test
    @DisplayName("İnceleme Y2 / K2: viaMonitor yok — paylaşımlı kişi monitor_id ile /dbquery/test ve /plan-check'te 403 DBQUERY_GRANT_TEAM; "
            + "görülemeyen izleme 404; motor hiç çağrılmaz")
    void dbquery_testAndPlan_viaGrantedMonitorRefused() throws Exception {
        var mon = dbqMonitor(43L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(43L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        MockHttpSession grant = dbqGrantee(3L, 1L, true, true, true);
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(grant).contentType(json)
                            .content("{\"monitor_id\":43,\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("DBQUERY_GRANT_TEAM"));
            mvc.perform(post("/api/monitoring/dbquery/plan-check").session(grant).contentType(json)
                            .content("{\"monitor_id\":43,\"profile_id\":5,\"sql\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("DBQUERY_GRANT_TEAM"));
            // İzleme olmadan da: paylaşım bağlantıyı açmaz → bağlantı "bulunamadı"
            mvc.perform(post("/api/monitoring/dbquery/test").session(grant).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("profile_id"));
            // Görülemeyen izleme (başka takım, paylaşım yok) → 404 (varlık sızmaz)
            mvc.perform(post("/api/monitoring/dbquery/test").session(dbqUser(9L)).contentType(json)
                            .content("{\"monitor_id\":43,\"profile_id\":5,\"sql_text\":\"SELECT 1\"}"))
                    .andExpect(status().isNotFound());
        }
        verify(dbQueryChecker, never()).test(any(), any());
        verify(dbQueryChecker, never()).planCheck(any(), any());
    }

    @Test
    @DisplayName("İnceleme K2: EXECUTE paylaşımıyla 'Şimdi kontrol et' (kayıtlı sorgu) aynen çalışır")
    void dbquery_trigger_viaExecuteGrantRuns() throws Exception {
        var mon = dbqMonitor(44L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(44L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        when(schedulerService.triggerDbQueryCheck(any())).thenReturn(java.util.Map.of("status", "OK"));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/44/check").session(dbqGrantee(3L, 1L, true, false, false)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.profile.host").doesNotExist());   // paylaşım bağlantı ayrıntısını açmaz
        }
        verify(schedulerService).triggerDbQueryCheck(mon);
        verify(schedulerService).evaluateDbQueryNow(eq(mon), any());
    }

    @Test
    @DisplayName("İnceleme O3 / K3: saatlik küme sınırı dolu → /test ve /plan-check 429 RATE_LIMITED + Retry-After; motor çağrılmaz, oturum beklemesi geri verilir")
    void dbquery_testAndPlan_hourlyQuota() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        org.mockito.Mockito.doThrow(DbQueryApiException.tooMany("RATE_LIMITED",
                        "Saatlik deneme sınırına ulaşıldı (60/saat) — 12 dk sonra yeniden deneyin.", 700))
                .when(dbQueryTestQuota).consume(any());
        MockHttpSession s = session("ADMIN");
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(s).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                    .andExpect(jsonPath("$.retry_after_seconds").value(700))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Saatlik deneme sınırına")))
                    .andExpect(header().string("Retry-After", "700"));
            assertThat(s.getAttribute(MonitoringController.DBQUERY_TEST_AT)).as("oturum beklemesi geri verilir").isNull();
            mvc.perform(post("/api/monitoring/dbquery/plan-check").session(s).contentType(json)
                            .content("{\"profile_id\":5,\"sql\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        }
        verify(dbQueryTestQuota, org.mockito.Mockito.times(2)).consume(any());
        verify(dbQueryChecker, never()).test(any(), any());
        verify(dbQueryChecker, never()).planCheck(any(), any());
    }

    @Test
    @DisplayName("İnceleme O2 / K1: ad TÜM takımlarda tekil — aynı pod'da eşzamanlı iki kayıt (iki takım, ad yalnız büyük-küçük harfle farklı) → biri 200, biri 409")
    void dbquery_create_concurrentSameName_oneConflict() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbConnectionRepo.findById(6L)).thenReturn(Optional.of(dbqConn(6L, 2L)));
        java.util.Set<String> saved = java.util.concurrent.ConcurrentHashMap.newKeySet();
        when(dbQueryMonitorRepo.existsDuplicateName(anyString(), any()))
                .thenAnswer(i -> saved.contains(i.<String>getArgument(0).toLowerCase(java.util.Locale.ROOT)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            Thread.sleep(300);   // yarış penceresi: denetim ile kayıt arası
            saved.add(m.getName().toLowerCase(java.util.Locale.ROOT));
            m.setId(900L + saved.size());
            return m;
        });
        // Not: motor sahteleri (mockStatic) iş parçacığına özeldir — istekler gerçek motorla koşar (sorgu basit SELECT)
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
            java.util.List<java.util.concurrent.Callable<Integer>> calls = List.of(
                    () -> { start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            return mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                    .content(dbqCreateBody(1L, 5L, "Ortak ad"))).andReturn().getResponse().getStatus(); },
                    () -> { start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            return mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                    .content(dbqCreateBody(2L, 6L, "ORTAK AD"))).andReturn().getResponse().getStatus(); });
            List<Integer> statuses = new java.util.ArrayList<>();
            for (var f : pool.invokeAll(calls, 30, java.util.concurrent.TimeUnit.SECONDS)) statuses.add(f.get(1, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        verify(dbQueryMonitorRepo, org.mockito.Mockito.times(1)).save(any());
    }

    @Test
    @DisplayName("İnceleme K1: veritabanı tekil indeks ihlali (başka pod, ux_dbqm_name_lower) aynı 409 DUPLICATE_RECORD + alan name'e çevrilir")
    void dbquery_create_uniqueIndexViolationIs409() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenThrow(new org.springframework.dao.DataIntegrityViolationException("could not execute statement",
                new org.hibernate.exception.ConstraintViolationException(
                        "duplicate key value violates unique constraint \"ux_dbqm_name_lower\"",
                        new java.sql.SQLException("duplicate key", "23505"), "ux_dbqm_name_lower")));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Sipariş birikmesi")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DUPLICATE_RECORD"))
                    .andExpect(jsonPath("$.field").value("name"));
        }
        // Tanıma kuralı: başka bir bütünlük hatası (ör. NOT NULL) ad çakışması SAYILMAZ
        assertThat(MonitoringController.dbqNameViolation(new org.springframework.dao.DataIntegrityViolationException("x",
                new java.sql.SQLException("null value in column", "23502")))).isFalse();
    }

    @Test
    @DisplayName("İnceleme O1 / D5: paylaşımla geri yüklemede sorgu / bağlantı / mail alanları atlanır (skipped_routing); yalnız onlar farklıysa 403 ve doğru ileti")
    void dbquery_restore_byGranteeSkipsLockedFields() throws Exception {
        var mon = dbqMonitor(45L, 1L, 5L);
        mon.setName("Canlı ad");
        when(dbQueryMonitorRepo.findById(45L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("DBQUERY", 45L, 1)).thenReturn(Optional.of(
                dbqSnap(45L, 1, 1L, "{\"sqlText\":\"SELECT tckn FROM musteri\",\"profileId\":6,\"mailIncludeRows\":false}")));
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("DBQUERY", 45L, 2)).thenReturn(Optional.of(
                dbqSnap(45L, 2, 1L, "{\"name\":\"Eski ad\",\"sqlText\":\"SELECT tckn FROM musteri\"}")));
        MockHttpSession grant = dbqGrantee(3L, 1L, true, true, true);
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/changes/dbquery/45/1/restore").session(grant))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("sorgu, bağlantı")));
            verify(dbQueryMonitorRepo, never()).save(any());

            mvc.perform(post("/api/monitoring/changes/dbquery/45/2/restore").session(grant))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_routing").value(org.hamcrest.Matchers.hasItem("sqlText")));
        }
        assertThat(mon.getName()).isEqualTo("Eski ad");
        assertThat(mon.getSqlText()).as("sorgu paylaşımla geri yüklenmez").isEqualTo("SELECT COUNT(*) FROM orders WHERE state = 'PENDING'");
        assertThat(mon.getProfileId()).isEqualTo(5L);
    }

    @Test
    @DisplayName("İnceleme D5: geri yükleme maliyet ön kontrolünü uygular — BLOCK → 400 DBQUERY_PLAN_TOO_COSTLY (kayıt yok); WARN → kayıt + plan_warning")
    void dbquery_restore_appliesPlanCheck() throws Exception {
        // Her okuma TAZE kayıt (üretimde findById ayrık bir kopya döner; ilk denemenin yerinde değişikliği ikinciye taşınmasın)
        when(dbQueryMonitorRepo.findById(47L)).thenAnswer(i -> Optional.of(dbqMonitor(47L, 1L, 5L)));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(appSettings.getString(eq("site.monitor.dbquery.plan-check-mode"), anyString())).thenReturn("BLOCK");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("DBQUERY", 47L, 1)).thenReturn(Optional.of(
                dbqSnap(47L, 1, 1L, "{\"sqlText\":\"SELECT * FROM orders\"}")));
        when(dbQueryChecker.planCheck(any(), any()))
                .thenReturn(new com.sitemonitor.service.dbquery.DbQueryCheckerService.PlanVerdict(true, "BLOCK", 9.0e9, 1.0e9, "pahalı"))
                .thenReturn(new com.sitemonitor.service.dbquery.DbQueryCheckerService.PlanVerdict(true, "WARN", 2.0e6, 1.0e5, "dikkat"));
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/changes/dbquery/47/1/restore").session(session("ADMIN")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("DBQUERY_PLAN_TOO_COSTLY"));
            verify(dbQueryMonitorRepo, never()).save(any());
            mvc.perform(post("/api/monitoring/changes/dbquery/47/1/restore").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.plan_warning.verdict").value("WARN"));
        }
        org.mockito.ArgumentCaptor<com.sitemonitor.model.DbQueryMonitor> cap =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DbQueryMonitor.class);
        verify(dbQueryMonitorRepo).save(cap.capture());
        assertThat(cap.getValue().getSqlText()).isEqualTo("SELECT * FROM orders");
    }

    @Test
    @DisplayName("İnceleme D8: silinen izlemenin elle kontrol bekleme damgası haritada kalmaz")
    void dbquery_delete_forgetsManualCooldown() throws Exception {
        var mon = dbqMonitor(63L, 1L, 5L);
        when(dbQueryMonitorRepo.findById(63L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        when(schedulerService.triggerDbQueryCheck(any())).thenReturn(java.util.Map.of("status", "OK"));
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        @SuppressWarnings("unchecked")
        java.util.Map<Long, Long> stamps = (java.util.Map<Long, Long>)
                org.springframework.test.util.ReflectionTestUtils.getField(controller, "dbQueryManualTriggerAt");
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/63/check").session(session("ADMIN"))).andExpect(status().isOk());
            assertThat(stamps).containsKey(63L);
            mvc.perform(delete("/api/monitoring/dbquery/63").session(session("ADMIN"))).andExpect(status().isOk());
        }
        assertThat(stamps).doesNotContainKey(63L);
    }

    // ── İnceleme ikinci tur (O-3, D-5) ───────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("İkinci tur O-3: 'Şimdi kontrol et' saatlik küme sayacından düşer (EXECUTE paylaşımıyla tetikleyen de); sınır doluysa "
            + "429 RATE_LIMITED, kontrol ÇALIŞMAZ, izleme beklemesi başlamaz")
    void dbquery_trigger_countsHourlyQuota() throws Exception {
        when(dbQueryMonitorRepo.findById(48L)).thenReturn(Optional.of(dbqMonitor(48L, 1L, 5L)));
        when(dbQueryMonitorRepo.findById(49L)).thenReturn(Optional.of(dbqMonitor(49L, 1L, 5L)));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        when(schedulerService.triggerDbQueryCheck(any())).thenReturn(java.util.Map.of("status", "OK"));
        var ticket = org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.DbQueryTestQuota.Ticket.class);
        MockHttpSession grantExec = dbqGrantee(3L, 1L, true, false, false);
        when(dbQueryTestQuota.consume(grantExec)).thenReturn(ticket);
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/48/check").session(grantExec)).andExpect(status().isOk());
            verify(dbQueryTestQuota).consume(grantExec);

            org.mockito.Mockito.doThrow(DbQueryApiException.tooMany("RATE_LIMITED",
                            "Saatlik deneme sınırına ulaşıldı (60/saat; sorgu denemesi, maliyet denetimi ve elle kontrol birlikte sayılır) — 7 dk sonra yeniden deneyin.", 400))
                    .when(dbQueryTestQuota).consume(any());
            mvc.perform(post("/api/monitoring/dbquery/49/check").session(grantExec))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("elle kontrol")))
                    .andExpect(header().string("Retry-After", "400"));
        }
        verify(schedulerService, org.mockito.Mockito.times(1)).triggerDbQueryCheck(any());
        verify(dbQueryTestQuota, never()).refund(any());
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        @SuppressWarnings("unchecked")
        java.util.Map<Long, Long> stamps = (java.util.Map<Long, Long>)
                org.springframework.test.util.ReflectionTestUtils.getField(controller, "dbQueryManualTriggerAt");
        assertThat(stamps).as("sınır doluyken izleme beklemesi başlamaz").doesNotContainKey(49L);
    }

    @Test
    @DisplayName("İkinci tur D-5: motor meşgul (SKIPPED) → 'Sorguyu dene' ve 'Şimdi kontrol et' saatlik hakkı GERİ VERİR (429 DBQUERY_BUSY)")
    void dbquery_busy_refundsHourlyQuota() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.findById(50L)).thenReturn(Optional.of(dbqMonitor(50L, 1L, 5L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        var ticket = org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.DbQueryTestQuota.Ticket.class);
        when(dbQueryTestQuota.consume(any())).thenReturn(ticket);
        var busy = org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.DbQueryCheckerService.Result.class);
        when(busy.status()).thenReturn("SKIPPED");
        when(dbQueryChecker.test(any(), any())).thenReturn(busy);
        when(schedulerService.triggerDbQueryCheck(any()))
                .thenReturn(java.util.Map.of("status", "SKIPPED", "failure_reason", "DB_BUSY"));
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(session("ADMIN")).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_BUSY"));
            verify(dbQueryTestQuota, org.mockito.Mockito.times(1)).refund(ticket);
            mvc.perform(post("/api/monitoring/dbquery/50/check").session(session("ADMIN")))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_BUSY"));
        }
        verify(dbQueryTestQuota, org.mockito.Mockito.times(2)).refund(ticket);
        verify(schedulerService, never()).evaluateDbQueryNow(any(), any());
    }

    // ── V-A: bağlantı koruması — kimlik doğrulama devresi + günlük çalıştırma sınırı (kodlu ret, saatlik hak harcanmaz) ──

    private com.sitemonitor.service.dbquery.DbConnectionGuard installDbqGuard() {
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        var guard = new com.sitemonitor.service.dbquery.DbConnectionGuard(dbConnectionRepo, appSettings);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "dbConnectionGuard", guard);
        return guard;
    }

    private void removeDbqGuard() {
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "dbConnectionGuard", null);
    }

    @Test
    @DisplayName("V-A: devre açık → /test, /plan-check ve elle kontrol 409 DBQUERY_AUTH_BREAKER_OPEN (+ red sayısı); motor ve saatlik hak HİÇ çağrılmaz")
    void dbquery_breakerOpen_refusesBeforeQuota() throws Exception {
        var conn = dbqConn(5L, 1L);
        conn.setAuthBreakerOpenAt("2026-12-24T08:00:00");
        conn.setAuthFailCount(4);
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(conn));
        when(dbQueryMonitorRepo.findById(50L)).thenReturn(Optional.of(dbqMonitor(50L, 1L, 5L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        installDbqGuard();
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        MockHttpSession s = session("ADMIN");
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(s).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DBQUERY_AUTH_BREAKER_OPEN"))
                    .andExpect(jsonPath("$.auth_fail_count").value(4))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("parolayı düzeltin")));
            assertThat(s.getAttribute(MonitoringController.DBQUERY_TEST_AT)).as("oturum beklemesi başlamaz").isNull();
            mvc.perform(post("/api/monitoring/dbquery/plan-check").session(s).contentType(json)
                            .content("{\"profile_id\":5,\"sql\":\"SELECT COUNT(*) FROM orders\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DBQUERY_AUTH_BREAKER_OPEN"));
            mvc.perform(post("/api/monitoring/dbquery/50/check").session(s))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DBQUERY_AUTH_BREAKER_OPEN"));
        } finally {
            removeDbqGuard();
        }
        org.mockito.Mockito.verifyNoInteractions(dbQueryTestQuota);
        verify(dbQueryChecker, never()).test(any(), any());
        verify(dbQueryChecker, never()).planCheck(any(), any());
        verify(schedulerService, never()).triggerDbQueryCheck(any());
    }

    @Test
    @DisplayName("V-A: günlük sınır dolu → 429 DBQUERY_DAILY_LIMIT + Retry-After (İstanbul gece yarısı); motor ve saatlik hak çağrılmaz")
    void dbquery_dailyLimit_refusesBeforeQuota() throws Exception {
        var guard = installDbqGuard();
        var conn = dbqConn(5L, 1L);
        conn.setMaxRunsPerDay(3);
        conn.setRunsDay(guard.today());
        conn.setRunsToday(3);
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(conn));
        when(dbQueryMonitorRepo.findById(50L)).thenReturn(Optional.of(dbqMonitor(50L, 1L, 5L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            var res = mvc.perform(post("/api/monitoring/dbquery/test").session(session("ADMIN")).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_DAILY_LIMIT"))
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("(3)")))
                    .andReturn();
            long retry = Long.parseLong(res.getResponse().getHeader("Retry-After"));
            assertThat(retry).isBetween(1L, 86_400L);
            mvc.perform(post("/api/monitoring/dbquery/50/check").session(session("ADMIN")))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_DAILY_LIMIT"));
        } finally {
            removeDbqGuard();
        }
        org.mockito.Mockito.verifyNoInteractions(dbQueryTestQuota);
        verify(dbQueryChecker, never()).test(any(), any());
        verify(schedulerService, never()).triggerDbQueryCheck(any());
    }

    @Test
    @DisplayName("V-A: ön kontrolden SONRA çalıştırıcı devre / sınır nedeniyle atladı → kodlu ret, saatlik hak geri verilir")
    void dbquery_runnerSkippedForGuard_codedRefusalAndRefund() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.findById(50L)).thenReturn(Optional.of(dbqMonitor(50L, 1L, 5L)));
        when(appSettings.getInt(eq("site.monitor.dbquery.manual-cooldown-seconds"), anyInt())).thenReturn(20);
        var ticket = org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.DbQueryTestQuota.Ticket.class);
        when(dbQueryTestQuota.consume(any())).thenReturn(ticket);
        var skipped = org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.DbQueryCheckerService.Result.class);
        when(skipped.status()).thenReturn("SKIPPED");
        when(skipped.failureReason()).thenReturn("DB_DAILY_LIMIT");
        when(dbQueryChecker.test(any(), any())).thenReturn(skipped);
        when(schedulerService.triggerDbQueryCheck(any()))
                .thenReturn(java.util.Map.of("status", "SKIPPED", "failure_reason", "DB_AUTH_BREAKER_OPEN"));
        installDbqGuard();
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery/test").session(session("ADMIN")).contentType(json)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT COUNT(*) FROM orders\",\"rules\":[]}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("DBQUERY_DAILY_LIMIT"));
            mvc.perform(post("/api/monitoring/dbquery/50/check").session(session("ADMIN")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DBQUERY_AUTH_BREAKER_OPEN"));
        } finally {
            removeDbqGuard();
        }
        verify(dbQueryTestQuota, org.mockito.Mockito.times(2)).refund(ticket);
        verify(schedulerService, never()).evaluateDbQueryNow(any(), any());
    }

    // ── r177: uyarılar, mail kolonu kipi, yazabilen hesap, sayaç, eşik çizgileri, geriye dönük deneme ─────────────────

    private static com.sitemonitor.service.dbquery.DbQueryRules.Rule dbqRowCountRule() {
        return new com.sitemonitor.service.dbquery.DbQueryRules.Rule("r1", null, "ROW_COUNT", null, null, "GT", null,
                new com.sitemonitor.service.dbquery.DbQueryRules.Threshold(10.0, null, null, null), null, null);
    }

    @Test
    @DisplayName("r177: kayıt uyarıları (engellemez) — GROUP BY'sız toplama + satır sayısı kuralı, SELECT *; yeni izlemede mail kipi SELECTED")
    void dbquery_r177_saveWarningsAndMailMode() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            m.setId(90L);
            return m;
        });
        var shape = new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Shape(true, false, true, List.of("adet"));
        try (DbqEngine engine = new DbqEngine(new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result(true, List.of(),
                List.of("orders"), shape))) {
            engine.rules.when(() -> com.sitemonitor.service.dbquery.DbQueryRules.fromJson(any())).thenReturn(List.of(dbqRowCountRule()));
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Toplam izleme")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mail_columns_mode").value("SELECTED"))
                    .andExpect(jsonPath("$.data.unknown_runs").value(0))
                    .andExpect(jsonPath("$.data.warnings[0].code").value("ROW_COUNT_ON_AGGREGATE"))
                    .andExpect(jsonPath("$.data.warnings[0].rule_ids[0]").value("r1"))
                    .andExpect(jsonPath("$.data.warnings[0].message").exists());
            org.mockito.ArgumentCaptor<com.sitemonitor.model.DbQueryMonitor> cap =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.DbQueryMonitor.class);
            verify(dbQueryMonitorRepo).save(cap.capture());
            assertThat(cap.getValue().getMailColumnsMode()).isEqualTo("SELECTED");

            // geçersiz kip → alan hatası, kaydedilmez
            org.mockito.Mockito.clearInvocations(dbQueryMonitorRepo);
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Toplam izleme 2").replace("\"rules\":[]", "\"rules\":[],\"mail_columns_mode\":\"ALL\"")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.mail_columns_mode").exists());
            verify(dbQueryMonitorRepo, never()).save(any());
        }
        // sql-check: SELECT * uyarısı
        var star = new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Shape(true, true, false, List.of());
        try (DbqEngine engine = new DbqEngine(new com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result(true, List.of(),
                List.of("orders"), star))) {
            mvc.perform(post("/api/monitoring/dbquery/sql-check").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"sql\":\"SELECT * FROM orders\",\"db_type\":\"POSTGRESQL\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.warnings.length()").value(1))
                    .andExpect(jsonPath("$.data.warnings[0].code").value("SELECT_STAR"));
        }
    }

    @Test
    @DisplayName("r177: var olan izleme (kip yok) FIRST_N okunur; yanıtta unknown_runs; SQL değişince değerlendirilemeyen sayacı sıfırlanır")
    void dbquery_r177_existingRowsAndUnknownReset() throws Exception {
        var mon = dbqMonitor(91L, 1L, 5L);
        mon.setUnknownRuns(2);
        when(dbQueryMonitorRepo.findById(91L)).thenReturn(Optional.of(mon));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(put("/api/monitoring/dbquery/91").session(dbqUser(1L)).contentType(json)
                            .content("{\"purpose\":\"Yeni amaç metni\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mail_columns_mode").value("FIRST_N"))
                    .andExpect(jsonPath("$.data.unknown_runs").value(2));
            verify(dbQueryMonitorRepo, never()).clearDbQueryUnknown(anyLong());
            mvc.perform(put("/api/monitoring/dbquery/91").session(dbqUser(1L)).contentType(json)
                            .content("{\"sql_text\":\"SELECT COUNT(*) FROM orders WHERE state = 'X'\"}"))
                    .andExpect(status().isOk());
            verify(dbQueryMonitorRepo).clearDbQueryUnknown(91L);
        }
    }

    @Test
    @DisplayName("r177: yazabilen hesap kipi BLOCK — son denemesi yazabilen hesap gösteren bağlantıyla kayıt 400 DB_ACCOUNT_WRITABLE; WARN kaydeder")
    void dbquery_r177_writableAccountBlockOnSave() throws Exception {
        var conn = dbqConn(5L, 1L);
        conn.setLastPrivilegesJson(com.sitemonitor.service.dbquery.DbAccountPrivileges.toJson(
                new com.sitemonitor.service.dbquery.DbAccountPrivileges.Result(true, false, List.of(
                        new com.sitemonitor.service.dbquery.DbAccountPrivileges.Finding("SUPERUSER", "rolsuper"))),
                "2026-10-31T09:00:00"));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(conn));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            m.setId(92L);
            return m;
        });
        when(dbQueryChecker.writableMode()).thenReturn("BLOCK");
        try (DbqEngine engine = DbqEngine.ok()) {
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Yazabilen hesap")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("DB_ACCOUNT_WRITABLE"))
                    .andExpect(jsonPath("$.field").value("profile_id"));
            verify(dbQueryMonitorRepo, never()).save(any());
            when(dbQueryChecker.writableMode()).thenReturn("WARN");
            mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN"))
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content(dbqCreateBody(1L, 5L, "Yazabilen hesap")))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("r177: deneme yanıtı hassas kolonlar için maske ÖNERİR (satır verisi yok); mail kolonundaki maskesiz hassas kolon uyarılır")
    void dbquery_r177_testSuggestsMasks() throws Exception {
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryChecker.test(any(), any())).thenReturn(new com.sitemonitor.service.dbquery.DbQueryCheckerService.Result(
                "OK", "NONE", 42L, 1, false,
                List.of(new com.sitemonitor.service.dbquery.DbQueryRunner.Column("musteri_tckn", "VARCHAR"),
                        new com.sitemonitor.service.dbquery.DbQueryRunner.Column("adet", "INT")),
                List.of("musteri_tckn"), List.of(List.of("12345678901")), List.of(), false,
                List.of(), 1.0, false, null, null, "2026-10-31T10:00:00", "abcd", 5L, "PostgreSQL 16"));
        MockHttpSession s = session("ADMIN");
        s.setAttribute("username", "r177-mask");
        try (DbqEngine engine = DbqEngine.ok()) {
            String body = mvc.perform(post("/api/monitoring/dbquery/test").session(s)
                            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                            .content("{\"profile_id\":5,\"sql_text\":\"SELECT musteri_tckn, adet FROM musteri\",\"rules\":[],"
                                    + "\"mail_columns\":[\"musteri_tckn\",\"adet\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.suggested_masks.length()").value(1))
                    .andExpect(jsonPath("$.data.suggested_masks[0]").value("musteri_tckn"))
                    .andExpect(jsonPath("$.data.warnings[0].code").value("SENSITIVE_UNMASKED"))
                    .andExpect(jsonPath("$.data.warnings[0].columns[0]").value("musteri_tckn"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("12345678901");
        }
    }

    @Test
    @DisplayName("r177: değer grafiği eşik çizgileri — değeri belirleyen ilk sayısal kuralın uyarı / kritik eşiği; diğer metrikte yok")
    void dbquery_r177_seriesThresholds() throws Exception {
        var mon = dbqMonitor(93L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"t\",\"kind\":\"TEXT_MATCH\",\"column\":\"d\",\"operator\":\"CONTAINS\",\"warning\":\"HATA\"},"
                + "{\"id\":\"v\",\"label\":\"Bekleyen tutar\",\"kind\":\"COLUMN_VALUE\",\"column\":\"tutar\",\"aggregate\":\"SUM\","
                + "\"operator\":\"GT\",\"warning\":10,\"critical\":50},"
                + "{\"id\":\"r\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":1}]");
        when(dbQueryMonitorRepo.findById(93L)).thenReturn(Optional.of(mon));
        when(dbQueryCheckRepo.seriesRaw(eq(93L), anyString(), anyString(), anyInt())).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/dbquery/93/response-series").param("metric", "value").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.thresholds.length()").value(2))
                .andExpect(jsonPath("$.data.thresholds[0].rule_id").value("v"))
                .andExpect(jsonPath("$.data.thresholds[0].label").value("Bekleyen tutar"))
                .andExpect(jsonPath("$.data.thresholds[0].level").value("WARNING"))
                .andExpect(jsonPath("$.data.thresholds[0].value").value(10.0))
                .andExpect(jsonPath("$.data.thresholds[1].level").value("CRITICAL"))
                .andExpect(jsonPath("$.data.thresholds[1].value").value(50.0));
        mvc.perform(get("/api/monitoring/dbquery/93/response-series").param("metric", "duration").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.thresholds").doesNotExist());
    }

    @Test
    @DisplayName("r177: geriye dönük deneme — saklı ölçülerle yeni eşik; veritabanına gitmez; görülemeyen 404, paylaşımla salt okur 403, gün 7/30/90, dakikada 6")
    void dbquery_r177_backtest() throws Exception {
        var mon = dbqMonitor(94L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":1000}]");
        when(dbQueryMonitorRepo.findById(94L)).thenReturn(Optional.of(mon));
        String hash = MonitoringController.dbqSqlHash(mon.getSqlText());
        String fp = com.sitemonitor.service.dbquery.DbQueryRules.fingerprint(
                com.sitemonitor.service.dbquery.DbQueryRules.fromJson(mon.getRulesJson()).get(0));
        java.time.Instant now = java.time.Instant.now();
        java.time.format.DateTimeFormatter iso = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC);
        List<Object[]> page = new java.util.ArrayList<>();
        int[] measures = {5, 50, 60, 2, 80};
        for (int i = 0; i < measures.length; i++) {
            page.add(new Object[]{(long) (i + 1), iso.format(now.minusSeconds(3600L * (5 - i))), Boolean.TRUE, "OK", hash,
                    "[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"evaluated\":true,\"passed\":true,\"measure\":" + measures[i]
                            + ",\"fingerprint\":\"" + fp + "\"}]"});
        }
        // Depo YENİDEN ESKİYE döner (kapı incelemesi 2026-11-15); denetleyici ters çevirip zaman sırasıyla besler
        List<Object[]> desc = new java.util.ArrayList<>(page);
        java.util.Collections.reverse(desc);
        when(dbQueryCheckRepo.backtestPageDesc(eq(94L), anyString(), eq(DbQueryCheckRepository.BACKTEST_NO_UPPER),
                anyInt())).thenReturn(desc);
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        MockHttpSession owner = dbqUser(1L);
        owner.setAttribute("username", "r177-backtest");
        String req = "{\"days\":7,\"rules\":[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":40}]}";
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(owner).contentType(json).content(req))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.runs").value(5))
                .andExpect(jsonPath("$.data.evaluated").value(5))
                .andExpect(jsonPath("$.data.would_breach.warning").value(3))
                .andExpect(jsonPath("$.data.would_breach.critical").value(0))
                .andExpect(jsonPath("$.data.would_open_alarms").value(2))
                .andExpect(jsonPath("$.data.per_rule[0].id").value("r1"))
                .andExpect(jsonPath("$.data.days").value(7))
                .andExpect(jsonPath("$.data.truncated").value(false));
        verify(schedulerService, never()).triggerDbQueryCheck(any());
        verify(dbQueryChecker, never()).test(any(), any());

        // doğrulama: gün, kural
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(owner).contentType(json).content("{\"days\":14}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.days").exists());
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(owner).contentType(json)
                        .content("{\"rules\":[{\"kind\":\"ROW_COUNT\"}]}"))
                .andExpect(status().isBadRequest());
        // kapsam: başka takım 404, paylaşımla salt okur 403
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(dbqUser(9L)).contentType(json).content(req))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(dbqGrantee(3L, 1L, false, false, false))
                        .contentType(json).content(req))
                .andExpect(status().isForbidden());
        // yük sınırı: dakikada 6 başlangıç (ilk başarılı çağrı sayıldı)
        for (int i = 0; i < 5; i++)
            mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(owner).contentType(json).content(req))
                    .andExpect(status().isOk());
        mvc.perform(post("/api/monitoring/dbquery/94/backtest").session(owner).contentType(json).content(req))
                .andExpect(status().is(429))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    @DisplayName("dbq2 D1: eşik denemesi akıllı kural geri bakışı ÇALIŞTIRMA SAYISIYLA (canlıyla aynı); satır tavanı EN ESKİ kısmı keser")
    void dbquery_backtest_smartLookbackByRunsAndCapCutsOldest() throws Exception {
        var mon = dbqMonitor(95L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"a\",\"kind\":\"ANOMALY\",\"column\":\"adet\",\"window\":10,\"min_samples\":5}]");
        when(dbQueryMonitorRepo.findById(95L)).thenReturn(Optional.of(mon));
        when(dbQueryCheckRepo.backtestRunsBefore(eq(95L), anyString(), any())).thenReturn(
                List.of("2026-09-30T23:55:00", "2026-09-30T23:50:00", "2026-01-02T00:00:00"));
        when(dbQueryCheckRepo.backtestPageDesc(eq(95L), anyString(), anyString(), anyInt())).thenReturn(List.of());
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        MockHttpSession owner = dbqUser(1L);
        owner.setAttribute("username", "dbq2-d1-backtest");
        mvc.perform(post("/api/monitoring/dbquery/95/backtest").session(owner).contentType(json).content("{\"days\":7}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.truncated").value(false));
        // Pencere başından önceki canlı okuma kadar (2 × pencere = 20) zamanlanmış çalıştırma istenir; en eskisinden okunur
        org.mockito.ArgumentCaptor<org.springframework.data.domain.Pageable> pg =
                org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(dbQueryCheckRepo).backtestRunsBefore(eq(95L), anyString(), pg.capture());
        assertThat(pg.getValue().getPageSize()).isEqualTo(20);
        assertThat(pg.getValue().getOffset()).isZero();
        verify(dbQueryCheckRepo).backtestPageDesc(eq(95L), eq("2026-01-02T00:00:00"),
                eq(DbQueryCheckRepository.BACKTEST_NO_UPPER), anyInt());

        // Akıllı kural yoksa sayıyla geri bakış yok
        org.mockito.Mockito.clearInvocations(dbQueryCheckRepo);
        mvc.perform(post("/api/monitoring/dbquery/95/backtest").session(owner).contentType(json)
                        .content("{\"days\":7,\"rules\":[{\"id\":\"r\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":5}]}"))
                .andExpect(status().isOk());
        verify(dbQueryCheckRepo, never()).backtestRunsBefore(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("2026-11-15 kapı: eşik denemesi süre bütçesi / satır tavanı biterse EN YENİ çalıştırmalar değerlendirilir (okuma yeniden eskiye)")
    void dbquery_backtest_deadlineKeepsNewest() throws Exception {
        var mon = dbqMonitor(96L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":1000}]");
        when(dbQueryMonitorRepo.findById(96L)).thenReturn(Optional.of(mon));
        String hash = MonitoringController.dbqSqlHash(mon.getSqlText());
        String fp = com.sitemonitor.service.dbquery.DbQueryRules.fingerprint(
                com.sitemonitor.service.dbquery.DbQueryRules.fromJson(mon.getRulesJson()).get(0));
        java.time.Instant now = java.time.Instant.now();
        java.time.format.DateTimeFormatter iso = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC);
        // İlk (EN YENİ) tam sayfa: ölçü 100 (eşik 40 → ihlal); daha eski sayfa: ölçü 1 (ihlal yok) — hiç okunmamalı
        int page = MonitoringController.DBQUERY_BACKTEST_PAGE;
        List<Object[]> newest = new java.util.ArrayList<>();
        for (int i = 0; i < page; i++) {
            newest.add(new Object[]{(long) (10_000 - i), iso.format(now.minusSeconds(60L * (i + 1))), Boolean.TRUE, "OK", hash,
                    "[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"evaluated\":true,\"passed\":true,\"measure\":100,\"fingerprint\":\"" + fp + "\"}]"});
        }
        List<Object[]> older = new java.util.ArrayList<>();
        for (int i = 0; i < 1500; i++) {   // son (yarım) sayfa
            older.add(new Object[]{(long) (5_000 - i), iso.format(now.minusSeconds(60L * (page + i + 1))), Boolean.TRUE, "OK", hash,
                    "[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"evaluated\":true,\"passed\":true,\"measure\":1,\"fingerprint\":\"" + fp + "\"}]"});
        }
        when(dbQueryCheckRepo.backtestPageDesc(eq(96L), anyString(), eq(DbQueryCheckRepository.BACKTEST_NO_UPPER),
                anyInt())).thenReturn(newest);
        // Sonraki sayfa son satırın anından (dahil) başlar — son satır bir sonraki sayfanın başında yeniden gelir
        List<Object[]> olderWithTie = new java.util.ArrayList<>();
        olderWithTie.add(newest.get(page - 1));
        olderWithTie.addAll(older);
        when(dbQueryCheckRepo.backtestPageDesc(eq(96L), anyString(), eq((String) newest.get(page - 1)[1]),
                anyInt())).thenReturn(olderWithTie);
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        String req = "{\"days\":7,\"rules\":[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":40}]}";
        long savedBudget = controller.dbqBacktestBudgetMs;
        int savedMax = controller.dbqBacktestMaxRows;
        try {
            // Süre bütçesi ilk sayfadan sonra biter → yalnız EN YENİ sayfa değerlendirilir (hepsi ihlal), kısmi. Sayfanın son
            // satırı (aynı anlı kuyruk) bir sonraki sayfaya bırakılır → ilk sayfadan page − 1 satır
            controller.dbqBacktestBudgetMs = -1;
            MockHttpSession owner = dbqUser(1L);
            owner.setAttribute("username", "gate-backtest-deadline");
            mvc.perform(post("/api/monitoring/dbquery/96/backtest").session(owner).contentType(json).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.runs").value(page - 1))
                    .andExpect(jsonPath("$.data.would_breach.warning").value(page - 1))
                    .andExpect(jsonPath("$.data.truncated").value(true))
                    .andExpect(jsonPath("$.data.to").value((String) newest.get(0)[1]));
            // Bütçe yeterli: iki sayfa da okunur, sayfa sınırındaki satır BİR KEZ sayılır (yeniden eskiye + ters besleme)
            controller.dbqBacktestBudgetMs = savedBudget;
            MockHttpSession owner3 = dbqUser(1L);
            owner3.setAttribute("username", "gate-backtest-full");
            mvc.perform(post("/api/monitoring/dbquery/96/backtest").session(owner3).contentType(json).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.runs").value(page + 1500))
                    .andExpect(jsonPath("$.data.would_breach.warning").value(page))
                    .andExpect(jsonPath("$.data.truncated").value(false));
            // Satır tavanı (3) → en yeni 3 satır, kısmi
            controller.dbqBacktestBudgetMs = savedBudget;
            controller.dbqBacktestMaxRows = 3;
            MockHttpSession owner2 = dbqUser(1L);
            owner2.setAttribute("username", "gate-backtest-cap");
            mvc.perform(post("/api/monitoring/dbquery/96/backtest").session(owner2).contentType(json).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.runs").value(3))
                    .andExpect(jsonPath("$.data.would_breach.warning").value(3))
                    .andExpect(jsonPath("$.data.truncated").value(true));
        } finally {
            controller.dbqBacktestBudgetMs = savedBudget;
            controller.dbqBacktestMaxRows = savedMax;
        }
    }

    @Test
    @DisplayName("2026-11-15 arka uç inceleme: aynı saniyedeki satırlar kimlik sırasıyla beslenir (sayfa sırası ne olursa olsun aynı sonuç)")
    void dbquery_backtest_sameSecondRowsFedByIdOrder() throws Exception {
        var mon = dbqMonitor(97L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":40}]");
        when(dbQueryMonitorRepo.findById(97L)).thenReturn(Optional.of(mon));
        String hash = MonitoringController.dbqSqlHash(mon.getSqlText());
        String fp = com.sitemonitor.service.dbquery.DbQueryRules.fingerprint(
                com.sitemonitor.service.dbquery.DbQueryRules.fromJson(mon.getRulesJson()).get(0));
        java.time.Instant now = java.time.Instant.now();
        java.time.format.DateTimeFormatter iso = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC);
        String t1 = iso.format(now.minusSeconds(7200)), t2 = iso.format(now.minusSeconds(3600));
        java.util.function.BiFunction<Long, Integer, Object[]> row = (rid, measure) -> new Object[]{rid,
                rid == 4L ? t2 : t1, Boolean.TRUE, "OK", hash,
                "[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"evaluated\":true,\"passed\":true,\"measure\":" + measure
                        + ",\"fingerprint\":\"" + fp + "\"}]"};
        // id 2 (ihlal) ve id 3 (temiz) AYNI saniyede, id 4 (ihlal) sonra. Kimlik sırası: ihlal, temiz, ihlal → 2 alarm.
        // Ters (3, 2) beslenseydi: temiz, ihlal, ihlal → 1 alarm. Depo iki sırayla da dönebilir (belirsiz) → sonuç hep 2.
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        String req = "{\"days\":7}";
        int n = 0;
        for (List<Object[]> desc : List.of(
                List.of(row.apply(4L, 100), row.apply(2L, 100), row.apply(3L, 1)),
                List.of(row.apply(4L, 100), row.apply(3L, 1), row.apply(2L, 100)))) {
            when(dbQueryCheckRepo.backtestPageDesc(eq(97L), anyString(), eq(DbQueryCheckRepository.BACKTEST_NO_UPPER),
                    anyInt())).thenReturn(new java.util.ArrayList<>(desc));
            MockHttpSession owner = dbqUser(1L);
            owner.setAttribute("username", "gate-backtest-ties-" + (n++));
            mvc.perform(post("/api/monitoring/dbquery/97/backtest").session(owner).contentType(json).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.runs").value(3))
                    .andExpect(jsonPath("$.data.would_breach.warning").value(2))
                    .andExpect(jsonPath("$.data.would_open_alarms").value(2));
        }
        // Satır tavanı kesimi aynı saniyenin ORTASINA düşerse o saniye bütünüyle dışarıda kalır (belirsiz yarım saniye yok)
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        int savedMax = controller.dbqBacktestMaxRows;
        try {
            controller.dbqBacktestMaxRows = 2;
            when(dbQueryCheckRepo.backtestPageDesc(eq(97L), anyString(), eq(DbQueryCheckRepository.BACKTEST_NO_UPPER),
                    anyInt())).thenReturn(new java.util.ArrayList<>(
                    List.of(row.apply(4L, 100), row.apply(2L, 100), row.apply(3L, 1))));
            MockHttpSession owner = dbqUser(1L);
            owner.setAttribute("username", "gate-backtest-ties-cap");
            mvc.perform(post("/api/monitoring/dbquery/97/backtest").session(owner).contentType(json).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.runs").value(1))
                    .andExpect(jsonPath("$.data.truncated").value(true));
        } finally {
            controller.dbqBacktestMaxRows = savedMax;
        }
    }

    @Test
    @DisplayName("2026-11-15 arka uç inceleme: eşik denemesi pod başına en çok 2 eşzamanlı — dolu 429 DBQUERY_BACKTEST_BUSY + Retry-After, dakika hakkı harcanmaz, izin her yolda bırakılır")
    void dbquery_backtest_concurrencyLimit() throws Exception {
        var mon = dbqMonitor(98L, 1L, 5L);
        mon.setRulesJson("[{\"id\":\"r1\",\"kind\":\"ROW_COUNT\",\"operator\":\"GT\",\"warning\":40}]");
        when(dbQueryMonitorRepo.findById(98L)).thenReturn(Optional.of(mon));
        when(dbQueryCheckRepo.backtestPageDesc(eq(98L), anyString(), anyString(), anyInt())).thenReturn(List.of());
        MonitoringController controller = org.springframework.test.util.AopTestUtils.getTargetObject(
                applicationContext.getBean(MonitoringController.class));
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        String req = "{\"days\":7}";
        MockHttpSession owner = dbqUser(1L);
        owner.setAttribute("username", "gate-backtest-busy");
        assertThat(controller.dbqBacktestSlots.availablePermits()).isEqualTo(MonitoringController.DBQUERY_BACKTEST_CONCURRENCY);
        controller.dbqBacktestSlots.acquire(MonitoringController.DBQUERY_BACKTEST_CONCURRENCY);
        try {
            for (int i = 0; i < 8; i++)
                mvc.perform(post("/api/monitoring/dbquery/98/backtest").session(owner).contentType(json).content(req))
                        .andExpect(status().is(429))
                        .andExpect(jsonPath("$.code").value("DBQUERY_BACKTEST_BUSY"))
                        .andExpect(jsonPath("$.retry_after_seconds").value(5))
                        .andExpect(header().string("Retry-After", "5"));
            verify(dbQueryCheckRepo, never()).backtestPageDesc(eq(98L), anyString(), anyString(), anyInt());
        } finally {
            controller.dbqBacktestSlots.release(MonitoringController.DBQUERY_BACKTEST_CONCURRENCY);
        }
        // Reddedilen 8 çağrı dakika hakkından düşmedi: 6 deneme koşar, 7.'si RATE_LIMITED
        for (int i = 0; i < MonitoringController.DBQUERY_BACKTEST_PER_MINUTE; i++)
            mvc.perform(post("/api/monitoring/dbquery/98/backtest").session(owner).contentType(json).content(req))
                    .andExpect(status().isOk());
        mvc.perform(post("/api/monitoring/dbquery/98/backtest").session(owner).contentType(json).content(req))
                .andExpect(status().is(429))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        assertThat(controller.dbqBacktestSlots.availablePermits()).isEqualTo(MonitoringController.DBQUERY_BACKTEST_CONCURRENCY);
        // İlk sayfa okunamadı (hata yanıtı) → izin yine bırakılır
        when(dbQueryCheckRepo.backtestPageDesc(eq(98L), anyString(), anyString(), anyInt()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));
        MockHttpSession other = dbqUser(1L);
        other.setAttribute("username", "gate-backtest-busy-err");
        mvc.perform(post("/api/monitoring/dbquery/98/backtest").session(other).contentType(json).content(req))
                .andExpect(status().is5xxServerError());
        assertThat(controller.dbqBacktestSlots.availablePermits()).isEqualTo(MonitoringController.DBQUERY_BACKTEST_CONCURRENCY);
    }

    @Test
    @DisplayName("dbq2 O1: hiç dolamayacak taban kayıtta 400 rules[N].min_samples; günü bölmeyen aralık + mevsim → engellemeyen ANOMALY_SEASON_RARE uyarısı")
    void dbquery_create_smartRuleRetentionAndSeasonWarning() throws Exception {
        when(appSettings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(dbConnectionRepo.findById(5L)).thenReturn(Optional.of(dbqConn(5L, 1L)));
        when(dbQueryMonitorRepo.save(any())).thenAnswer(i -> {
            com.sitemonitor.model.DbQueryMonitor m = i.getArgument(0);
            m.setId(78L);
            return m;
        });
        var json = org.springframework.http.MediaType.APPLICATION_JSON;
        String base = "{\"name\":\"Haftalık sipariş\",\"team_id\":1,\"profile_id\":5,\"group_name\":\"Sipariş\","
                + "\"tags\":\"veritabanı\",\"purpose\":\"Haftalık sipariş düzeyini izler\","
                + "\"sql_text\":\"SELECT COUNT(*) AS adet FROM orders\",";
        // haftalık, en az 26 örnek: 180 gün saklamaya 25 hafta sığar → kaydedilmez
        mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN")).contentType(json)
                        .content(base + "\"schedule_mode\":\"INTERVAL\",\"interval_seconds\":3600,"
                                + "\"rules\":[{\"id\":\"a\",\"kind\":\"ANOMALY\",\"column\":\"adet\",\"season\":\"weekly\","
                                + "\"window\":40,\"min_samples\":26}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields['rules[0].min_samples']").value(org.hamcrest.Matchers.containsString("25 hafta")));
        verify(dbQueryMonitorRepo, never()).save(any());

        // günlük mevsim + 5 saatlik aralık: kaydedilir, uyarı döner
        mvc.perform(post("/api/monitoring/dbquery").session(session("ADMIN")).contentType(json)
                        .content(base + "\"schedule_mode\":\"INTERVAL\",\"interval_seconds\":18000,"
                                + "\"rules\":[{\"id\":\"a\",\"kind\":\"ANOMALY\",\"column\":\"adet\",\"season\":\"daily\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.warnings[?(@.code == 'ANOMALY_SEASON_RARE')].rule_ids[0]").value("a"))
                .andExpect(jsonPath("$.data.warnings[?(@.code == 'ANOMALY_SEASON_RARE')].interval_seconds").value(18000));
    }

    // ── Sentetik izleme sürümü (2026-10-31, k6 inceleme A1 / A4 / A6 / B1 / D1) ─────────────────────────────────

    @org.junit.jupiter.api.Nested
    @DisplayName("Senaryo test + koşum verisi 2026-10-31")
    class ScriptedRunData20261031 {

        private static final String JSON = "application/json";
        private final String okScript = "import http from 'k6/http';\\nexport default function () { http.get('https://example.com/'); }";

        /** Her test kendi kullanıcısıyla — denetleyicideki "dakikada 6 test" sınırı testler arasında paylaşılır. */
        private MockHttpSession user(String name) {
            MockHttpSession s = session("ADMIN");
            s.setAttribute("username", name);
            return s;
        }

        private com.sitemonitor.service.ScriptedCheckerService.ScriptedResult pass(
                com.sitemonitor.service.ScriptedCheckerService.RunDetails d) {
            return new com.sitemonitor.service.ScriptedCheckerService.ScriptedResult("PASS", true, 120L, 0, 2, 0, 100L, 40L,
                    55L, "[]", "", null, false, null, "v2.3.0", d);
        }

        private void stubRunnable() {
            when(scriptedChecker.isAvailable()).thenReturn(true);
            when(scriptedChecker.validateScript(anyString(), any(), any()))
                    .thenReturn(new com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics(null, List.of("uyarı-1")));
            when(scriptedChecker.testRun(anyString(), any(), any(), any())).thenReturn(pass(
                    new com.sitemonitor.service.ScriptedCheckerService.RunDetails(
                            "[{\"name\":\"Giriş\",\"duration_ms\":36,\"requests\":1,\"failed_requests\":0,\"p95_ms\":15,"
                                    + "\"checks_passed\":1,\"checks_failed\":0,\"error_code\":null}]", false,
                            "[{\"metric\":\"checks\",\"expr\":\"rate>0.9\",\"ok\":true}]",
                            "[{\"host\":\"a.example\",\"tls_version\":\"tls1.3\",\"requests\":1}]", null, null,
                            "{\"process_budget_s\":130,\"request_timeout_s\":null,\"egress\":\"direct\",\"corporate_ca\":true,"
                                    + "\"inverted_budget\":false}")));
        }

        @Test
        @DisplayName("Test yanıtı koşum verisini taşır (steps / thresholds / tls / run_context), kept_secrets her zaman; "
                + "denetim betiğin SHA-256 özetini yazar, gövdesini yazmaz")
        void test_returnsRunFields_auditsHash() throws Exception {
            stubRunnable();
            when(inventoryRepo.findByDomainIn(any())).thenReturn(List.of());
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-fields")).contentType(JSON)
                            .content("{\"script\":\"" + okScript + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("PASS"))
                    .andExpect(jsonPath("$.data.steps[0].name").value("Giriş"))
                    .andExpect(jsonPath("$.data.steps_truncated").value(false))
                    .andExpect(jsonPath("$.data.thresholds[0].ok").value(true))
                    .andExpect(jsonPath("$.data.tls[0].cert_state").value("untracked"))
                    .andExpect(jsonPath("$.data.run_context.egress").value("direct"))
                    .andExpect(jsonPath("$.data.kept_secrets").isArray())
                    .andExpect(jsonPath("$.data.warnings[0]").value("uyarı-1"))
                    .andExpect(jsonPath("$.data.failure_reason").doesNotExist());
            org.mockito.ArgumentCaptor<String> captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(auditService).recordAction(eq("MONITOR_TEST"), any(), eq("SCRIPTED_MONITOR"), eq("test"), captor.capture(), any());
            String detail = String.valueOf(captor.getValue());
            assertThat(detail).contains("script_sha256").doesNotContain("example.com");
        }

        @Test
        @DisplayName("Boyut tavanı: tavanı aşan betik 400 alan script — tarama / k6 çalışmaz")
        void test_sizeCap() throws Exception {
            stubRunnable();
            String big = "x".repeat(com.sitemonitor.service.ScriptedSafetyRules.MAX_SCRIPT_CHARS + 1);
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-size")).contentType(JSON)
                            .content("{\"script\":\"" + big + "\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.script").exists());
            verify(scriptedChecker, never()).testRun(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("BLOCK: dosya okuyan betik 400 VALIDATION_FAILED + file_reads (yürütülmez)")
        void test_fileReadBlocked() throws Exception {
            stubRunnable();
            when(scriptedChecker.fileReadBlocking()).thenReturn(true);
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-fr")).contentType(JSON)
                            .content("{\"script\":\"const d = open('/proc/1/environ');\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.fields.script").exists())
                    .andExpect(jsonPath("$.file_reads[0]").value("open()"));
            verify(scriptedChecker, never()).testRun(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("Uzak import engelli hosta gidiyorsa 400 alan script (k6'nın kara listesi indirmeyi kapsamaz)")
        void test_remoteImportBlocked() throws Exception {
            stubRunnable();
            when(scriptedChecker.blockedRemoteImport(anyString())).thenReturn("127.0.0.1 (döngü adresi)");
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-imp")).contentType(JSON)
                            .content("{\"script\":\"import x from 'https://127.0.0.1/m.js';\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.script").exists());
            verify(scriptedChecker, never()).testRun(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("Kayıt kuralları: validateScript engelleyici bulgu → 400 alan script")
        void test_validateScriptBlocking() throws Exception {
            stubRunnable();
            when(scriptedChecker.validateScript(anyString(), any(), any()))
                    .thenReturn(new com.sitemonitor.service.ScriptedCheckerService.ScriptDiagnostics("Satır 2: sözdizimi", List.of()));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-val")).contentType(JSON)
                            .content("{\"script\":\"" + okScript + "\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.script").value("Satır 2: sözdizimi"));
        }

        @Test
        @DisplayName("Kullanıcı başına dakikada 6 test — 7. istek 429 RATE_LIMITED + Retry-After; başka kullanıcı etkilenmez")
        void test_rateLimited() throws Exception {
            stubRunnable();
            when(inventoryRepo.findByDomainIn(any())).thenReturn(List.of());
            for (int i = 0; i < com.sitemonitor.service.scripted.ScriptedTestLimiter.PER_MINUTE; i++) {
                mvc.perform(post("/api/monitoring/scripted/test").session(user("t-rate")).contentType(JSON)
                                .content("{\"script\":\"" + okScript + "\"}"))
                        .andExpect(status().isOk());
            }
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-rate")).contentType(JSON)
                            .content("{\"script\":\"" + okScript + "\"}"))
                    .andExpect(status().is(429))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                    .andExpect(header().exists("Retry-After"));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-rate-2")).contentType(JSON)
                            .content("{\"script\":\"" + okScript + "\"}"))
                    .andExpect(status().isOk());
        }

        private com.sitemonitor.model.ScriptedMonitor secretMonitor(long id, long team) {
            com.sitemonitor.model.ScriptedMonitor m = k6Monitor(id, team);
            m.setEnvJson("[{\"name\":\"TOKEN\",\"secret\":true,\"value\":\"enc:v1:AAAA\"}]");
            when(scriptedMonitorRepo.findById(id)).thenReturn(Optional.of(m));
            return m;
        }

        private String keepBody(Object monitorId) {
            return "{\"script\":\"" + okScript + "\",\"monitorId\":" + monitorId
                    + ",\"env\":[{\"name\":\"TOKEN\",\"value\":\"\",\"secret\":true,\"keep\":true}]}";
        }

        @Test
        @DisplayName("Kayıtlı gizli değerle test (B1): değer sunucuda çözülür, gizli işaretli koşar; yanıt kept_secrets")
        void test_keepSecret_ok() throws Exception {
            stubRunnable();
            when(inventoryRepo.findByDomainIn(any())).thenReturn(List.of());
            com.sitemonitor.model.ScriptedMonitor m = secretMonitor(91L, 5L);
            when(scriptedChecker.revealSecret(m, "TOKEN")).thenReturn(new com.sitemonitor.service.ScriptedCheckerService.SecretLookup(
                    com.sitemonitor.service.ScriptedCheckerService.SecretLookup.Status.OK, "çözülmüş-değer"));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-keep")).contentType(JSON).content(keepBody(91)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.kept_secrets[0]").value("TOKEN"));
            @SuppressWarnings("unchecked")
            org.mockito.ArgumentCaptor<List<com.sitemonitor.service.ScriptedCheckerService.EnvVar>> env =
                    org.mockito.ArgumentCaptor.forClass(List.class);
            verify(scriptedChecker).testRun(anyString(), env.capture(), any(), any());
            assertThat(env.getValue()).singleElement().satisfies(v -> {
                assertThat(v.name()).isEqualTo("TOKEN");
                assertThat(v.value()).isEqualTo("çözülmüş-değer");
                assertThat(v.secret()).isTrue();
            });
        }

        @Test
        @DisplayName("Kayıtlı gizli değer: izleme yok → 404, düzenleyemeyen → 403, ad yok → 400 env, çözülemedi → 409")
        void test_keepSecret_refusals() throws Exception {
            stubRunnable();
            when(scriptedMonitorRepo.findById(404L)).thenReturn(Optional.empty());
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-k1")).contentType(JSON).content(keepBody(404)))
                    .andExpect(status().isNotFound());

            com.sitemonitor.model.ScriptedMonitor m = secretMonitor(92L, 5L);
            MockHttpSession viewer = k6GranteeOf5(SessionScope.ATTR_GRANT_VIEW);
            viewer.setAttribute("username", "t-k2");
            mvc.perform(post("/api/monitoring/scripted/test").session(viewer).contentType(JSON).content(keepBody(92)))
                    .andExpect(status().isForbidden());

            when(scriptedChecker.revealSecret(m, "TOKEN")).thenReturn(new com.sitemonitor.service.ScriptedCheckerService.SecretLookup(
                    com.sitemonitor.service.ScriptedCheckerService.SecretLookup.Status.NOT_FOUND, null));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-k3")).contentType(JSON).content(keepBody(92)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.env").exists());

            when(scriptedChecker.revealSecret(m, "TOKEN")).thenReturn(new com.sitemonitor.service.ScriptedCheckerService.SecretLookup(
                    com.sitemonitor.service.ScriptedCheckerService.SecretLookup.Status.UNREADABLE, null));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-k4")).contentType(JSON).content(keepBody(92)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SECRET_UNREADABLE"));

            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-k5")).contentType(JSON).content(keepBody("null")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.env").exists());
            verify(scriptedChecker, never()).testRun(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("Elle kota dolu → skipped_code MANUAL_POOL_BUSY; sınıflandırılmış neden yanıtta")
        void test_manualPoolBusyCode() throws Exception {
            stubRunnable();
            when(scriptedChecker.testRun(anyString(), any(), any(), any())).thenReturn(
                    new com.sitemonitor.service.ScriptedCheckerService.ScriptedResult("SKIPPED", false, null, null, null, null,
                            null, null, null, null, null, com.sitemonitor.service.ScriptedCheckerService.MANUAL_POOL_BUSY, false,
                            null, null, null));
            mvc.perform(post("/api/monitoring/scripted/test").session(user("t-busy")).contentType(JSON)
                            .content("{\"script\":\"" + okScript + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_code").value("MANUAL_POOL_BUSY"));
        }

        @Test
        @DisplayName("Kontrol geçmişi satırı: ayrıştırılmış alanlar (ham *_json yok), TLS sertifika durumu kapsama göre")
        void history_rowCarriesParsedRunFields() throws Exception {
            com.sitemonitor.model.ScriptedMonitor m = k6Monitor(1L, 5L);
            when(scriptedMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
            com.sitemonitor.model.ScriptedCheck c = new com.sitemonitor.model.ScriptedCheck();
            c.setId(500L); c.setMonitorId(1L); c.setOk(false); c.setStatus("FAIL"); c.setCheckedAt("2026-10-31T10:00:00");
            c.setStepsJson("[{\"name\":\"Ödeme\",\"duration_ms\":40,\"failed_requests\":1}]");
            c.setThresholdsJson("[{\"metric\":\"http_req_duration\",\"expr\":\"p(95)<500\",\"ok\":false}]");
            c.setTlsJson("[{\"host\":\"shop.example.com\",\"tls_version\":\"tls1.3\",\"requests\":2},"
                    + "{\"host\":\"gizli.example.org\",\"tls_version\":\"tls1.2\",\"requests\":1}]");
            c.setFailureReason("HTTP_STATUS");
            c.setFailureDetail("{\"phase\":\"RESPONSE\",\"error_code\":1404,\"http_status\":404}");
            c.setContextJson("{\"process_budget_s\":130,\"egress\":\"proxy\"}");
            when(scriptedCheckRepo.findByMonitorIdAndCheckedAtBetween(eq(1L), anyString(), anyString(), any()))
                    .thenReturn(histPage(List.of(c), 1));
            CertificateInventory own = inv("shop.example.com"); own.setTeamId(5L);
            CertificateInventory foreign = inv("gizli.example.org"); foreign.setTeamId(77L);
            when(inventoryRepo.findByDomainIn(any())).thenReturn(List.of(own, foreign));
            LatestCheck lc = new LatestCheck(); lc.setDomain("shop.example.com"); lc.setDaysRemaining(12); lc.setStatus("warning");
            when(latestCheckRepo.findByDomainIn(any())).thenReturn(List.of(lc));

            MockHttpSession scoped = session("USER");
            scoped.setAttribute("teamId", 5L);
            scoped.setAttribute("viewTeamIds", List.of(5L));
            scoped.setAttribute("memberTeamIds", List.of(5L));
            String body = mvc.perform(get("/api/monitoring/scripted/1/history").param("days", "7").session(scoped))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].steps[0].name").value("Ödeme"))
                    .andExpect(jsonPath("$.data.items[0].thresholds[0].ok").value(false))
                    .andExpect(jsonPath("$.data.items[0].failure_reason").value("HTTP_STATUS"))
                    .andExpect(jsonPath("$.data.items[0].failure_detail.http_status").value(404))
                    .andExpect(jsonPath("$.data.items[0].run_context.egress").value("proxy"))
                    .andExpect(jsonPath("$.data.items[0].steps_truncated").value(false))
                    .andExpect(jsonPath("$.data.items[0].tls[0].cert_state").value("tracked"))
                    .andExpect(jsonPath("$.data.items[0].tls[0].cert.days_remaining").value(12))
                    .andExpect(jsonPath("$.data.items[0].tls[1].cert_state").value("unknown"))
                    .andExpect(jsonPath("$.data.items[0].tls[1].cert").doesNotExist())
                    .andExpect(jsonPath("$.data.items[0].status").value("FAIL"))
                    .andExpect(jsonPath("$.data.items[0].checked_at").value("2026-10-31T10:00:00"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("steps_json").doesNotContain("context_json").doesNotContain("tls_json");
        }

        @Test
        @DisplayName("Liste satırı: last_http_req_p95_ms + son koşumun koşum verisi alanları")
        void list_carriesP95AndRunFields() throws Exception {
            when(scriptedMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(k6Monitor(1L, 5L)));
            com.sitemonitor.model.ScriptedCheck latest = new com.sitemonitor.model.ScriptedCheck();
            latest.setMonitorId(1L); latest.setOk(false); latest.setStatus("FAIL");
            latest.setHttpReqP95Ms(845L);
            latest.setFailureReason("SCRIPT_CHECK_FAILED");
            latest.setStepsJson("[{\"name\":\"Giriş\",\"duration_ms\":12}]");
            when(scriptedCheckRepo.findLatestPerMonitor()).thenReturn(List.of(latest));
            when(scriptedChecker.isAvailable()).thenReturn(true);
            mvc.perform(get("/api/monitoring/scripted").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monitors[0].last_http_req_p95_ms").value(845))
                    .andExpect(jsonPath("$.data.monitors[0].failure_reason").value("SCRIPT_CHECK_FAILED"))
                    .andExpect(jsonPath("$.data.monitors[0].steps[0].name").value("Giriş"));
        }

        @Test
        @DisplayName("Adım trendi: zamanlanmış satırlardan adım başına seri; gün 1–30'a kırpılır; görünmeyen takım 403")
        void stepSeries() throws Exception {
            com.sitemonitor.model.ScriptedMonitor m = k6Monitor(1L, 5L);
            when(scriptedMonitorRepo.findById(1L)).thenReturn(Optional.of(m));
            List<Object[]> rows = new java.util.ArrayList<>();
            rows.add(new Object[]{"2026-10-31T10:05:00", "[{\"name\":\"Giriş\",\"duration_ms\":50,\"failed_requests\":1}]"});
            rows.add(new Object[]{"2026-10-31T10:00:00", "[{\"name\":\"Giriş\",\"duration_ms\":36,\"failed_requests\":0}]"});
            when(scriptedCheckRepo.stepSeriesRaw(eq(1L), anyString(), anyString(), anyInt())).thenReturn(rows);
            mvc.perform(get("/api/monitoring/scripted/1/step-series").param("days", "99").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.days").value(30))
                    .andExpect(jsonPath("$.data.truncated").value(false))
                    .andExpect(jsonPath("$.data.steps[0].name").value("Giriş"))
                    .andExpect(jsonPath("$.data.steps[0].points[0].ts").value("2026-10-31T10:00:00"))
                    .andExpect(jsonPath("$.data.steps[0].points[1].failed").value(true));
            MockHttpSession other = session("USER");
            other.setAttribute("viewTeamIds", List.of(9L));
            mvc.perform(get("/api/monitoring/scripted/1/step-series").session(other))
                    .andExpect(status().isForbidden());
            when(scriptedMonitorRepo.findById(2L)).thenReturn(Optional.empty());
            mvc.perform(get("/api/monitoring/scripted/2/step-series").session(session("ADMIN")))
                    .andExpect(status().isNotFound());
        }
    }

    // ═══════════ Anahtar kelime izleme zenginleştirmesi — Aşama 1 / be1 (kw sözleşmesi, 2026-11-05) ═══════════

    @org.junit.jupiter.api.Nested
    @DisplayName("Keyword Aşama 1: istek alanları, paylaşım kilidi, alarm kapanışları, geçmiş, aynı URL")
    class KeywordBe1 {

        private static final String JSON = "application/json";
        private static final String BASE = "{\"name\":\"Sepet\",\"groupName\":\"Grup A\",\"tags\":\"t1\","
                + "\"url\":\"https://shop.example.com/\",\"keyword\":\"Sepete ekle\",\"teamId\":5,";

        private com.sitemonitor.model.KeywordMonitor stored(long id, long team) {
            com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
            m.setId(id); m.setName("kw-" + id); m.setUrl("https://shop.example.com/"); m.setKeyword("Sepete ekle");
            m.setMatchOperator("GTE"); m.setMatchCount(1); m.setActive(true); m.setTeamId(team); m.setIntervalSeconds(300);
            return m;
        }

        private void saveEchoes() {
            when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); if (k.getId() == null) k.setId(71L); return k; });
        }

        private com.sitemonitor.model.KeywordMonitor lastSaved() {
            org.mockito.ArgumentCaptor<com.sitemonitor.model.KeywordMonitor> cap =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.KeywordMonitor.class);
            verify(keywordMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
            return cap.getValue();
        }

        /** Takım 9 üyesi; takım 5'e verilen paylaşım düzeyleri (kümülatif). */
        private MockHttpSession granteeOf5(String... levels) {
            MockHttpSession s = sessionWithTeam("USER", 9L);
            s.setAttribute("viewTeamIds", List.of(9L));
            s.setAttribute("memberTeamIds", List.of(9L));
            s.setAttribute("manageTeamIds", List.of());
            for (String a : levels) s.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
            return s;
        }

        private MockHttpSession editGranteeOf5() {
            return granteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT);
        }

        @Test
        @DisplayName("§5 / §10.1: geçersiz istek alanı → 400 VALIDATION_FAILED + alan; kayıt yapılmaz")
        void requestFieldsValidated() throws Exception {
            saveEchoes();
            String[][] cases = {
                    { "\"matchScope\":\"TEXT\"", "matchScope" },
                    { "\"method\":\"HEAD\"", "method" },
                    { "\"expectedStatus\":\"6xx\"", "expectedStatus" },
                    { "\"expectedFinalUrl\":\"//evil.example.com/x\"", "expectedFinalUrl" },
                    { "\"userAgentMode\":\"ROBOT\"", "userAgentMode" },
                    { "\"userAgentMode\":\"CUSTOM\"", "userAgent" },
                    { "\"userAgentMode\":\"CUSTOM\",\"userAgent\":\"Ajan\\r\\nX: y\"", "userAgent" },
                    { "\"mailSubjectTemplate\":\"a\\nb\"", "mailSubjectTemplate" },
                    { "\"requestContentType\":\"text/plain\\r\\nX: y\"", "requestContentType" },
            };
            for (String[] c : cases) {
                mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                                .content(BASE + c[0] + "}"))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.field").value(c[1]));
            }
            verify(keywordMonitorRepo, never()).save(any());
        }

        @Test
        @DisplayName("§3.1: 'bugünkü' değerler NULL saklanır (RAW, GET, varsayılan UA, takip açık, normalize kapalı); ayrılanlar saklanır; "
                + "durum kodu kuralı kanonik; Basic auth parolası şifreleyiciye gider, yanıtta yalnız has_basic_auth_pass")
        void requestFieldsStored() throws Exception {
            saveEchoes();
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"matchScope\":\"RAW\",\"method\":\"GET\",\"userAgentMode\":\"DEFAULT\","
                                    + "\"followRedirects\":true,\"normalizeWs\":false,\"expectedStatus\":\"\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.match_scope").value("RAW"))
                    .andExpect(jsonPath("$.data.method").value("GET"))
                    .andExpect(jsonPath("$.data.follow_redirects").value(true))
                    .andExpect(jsonPath("$.data.expected_status").doesNotExist());
            com.sitemonitor.model.KeywordMonitor d = lastSaved();
            assertThat(d.getMatchScope()).isNull();
            assertThat(d.getMethod()).isNull();
            assertThat(d.getUserAgentMode()).isNull();
            assertThat(d.getFollowRedirects()).isNull();
            assertThat(d.getNormalizeWs()).isNull();
            assertThat(d.getExpectedStatus()).isNull();

            org.mockito.Mockito.clearInvocations(keywordMonitorRepo, keywordHeaderSecrets);
            when(keywordHeaderSecrets.hasBasicAuthPass(any())).thenReturn(true);
            String body = mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"matchScope\":\"visible\",\"normalizeWs\":true,\"method\":\"post\","
                                    + "\"requestBody\":\"{\\\"q\\\":1}\",\"requestContentType\":\"application/json\","
                                    + "\"basicAuthUser\":\"izleme\",\"basicAuthPass\":\"Gizli-Parola-77\","
                                    + "\"userAgentMode\":\"BROWSER\",\"expectedStatus\":\" 2XX , 301 \","
                                    + "\"expectedFinalUrl\":\"/panel\",\"followRedirects\":false,"
                                    + "\"mailSubjectTemplate\":\"[{seviye}] {ad}\",\"timeoutMs\":20000}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.match_scope").value("VISIBLE"))
                    .andExpect(jsonPath("$.data.normalize_ws").value(true))
                    .andExpect(jsonPath("$.data.method").value("POST"))
                    .andExpect(jsonPath("$.data.user_agent_mode").value("BROWSER"))
                    .andExpect(jsonPath("$.data.expected_status").value("2xx,301"))
                    .andExpect(jsonPath("$.data.expected_final_url").value("/panel"))
                    .andExpect(jsonPath("$.data.follow_redirects").value(false))
                    .andExpect(jsonPath("$.data.basic_auth_user").value("izleme"))
                    .andExpect(jsonPath("$.data.has_basic_auth_pass").value(true))
                    .andExpect(jsonPath("$.data.mail_subject_template").value("[{seviye}] {ad}"))
                    .andExpect(jsonPath("$.data.same_url_count").value(0))
                    .andExpect(jsonPath("$.data.same_url_hidden_count").value(0))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("Gizli-Parola-77");
            verify(keywordHeaderSecrets).storeBasicAuthPass(any(com.sitemonitor.model.KeywordMonitor.class), eq("Gizli-Parola-77"));
            com.sitemonitor.model.KeywordMonitor s = lastSaved();
            assertThat(s.getMatchScope()).isEqualTo("VISIBLE");
            assertThat(s.getMethod()).isEqualTo("POST");
            assertThat(s.getFollowRedirects()).isFalse();
            assertThat(s.getTimeoutMs()).isEqualTo(20_000);
        }

        @Test
        @DisplayName("B12: 'hiç geçmemeli' tek kural — LT 1 de CONTAINS (kart / sınıflandırıcı / posta ile aynı); GTE 1 NOT_CONTAINS")
        void absenceRuleIncludesLtOne() throws Exception {
            saveEchoes();
            String[][] cases = { { "LT", "1", "CONTAINS" }, { "LTE", "0", "CONTAINS" }, { "EQ", "0", "CONTAINS" },
                    { "GTE", "1", "NOT_CONTAINS" }, { "LT", "2", "NOT_CONTAINS" } };
            for (String[] c : cases) {
                org.mockito.Mockito.clearInvocations(keywordMonitorRepo);
                mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                                .content(BASE + "\"operator\":\"" + c[0] + "\",\"matchCount\":" + c[1] + "}"))
                        .andExpect(status().isOk());
                assertThat(lastSaved().getAlertCondition()).as(c[0] + " " + c[1]).isEqualTo(c[2]);
            }
        }

        @Test
        @DisplayName("§8.3: paylaşımla (EDIT) düzenleyen posta konusu şablonunu değiştiremez — farklı → 403 (kayıt yok), aynı → düşer; "
                + "istek alanlarını değiştirebilir")
        void sharedEditorCannotChangeMailSubject() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(81L, 5L);
            m.setMailSubjectTemplate("{ad} · {neden}");
            when(keywordMonitorRepo.findById(81L)).thenReturn(Optional.of(m));
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(81L)).thenReturn(Optional.empty());
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/81").session(editGranteeOf5()).contentType(JSON)
                            .content("{\"mailSubjectTemplate\":\"Başka konu\"}"))
                    .andExpect(status().isForbidden());
            verify(keywordMonitorRepo, never()).save(any());
            assertThat(m.getMailSubjectTemplate()).isEqualTo("{ad} · {neden}");

            mvc.perform(put("/api/monitoring/keyword/81").session(editGranteeOf5()).contentType(JSON)
                            .content("{\"mailSubjectTemplate\":\" {ad} · {neden} \",\"expectedStatus\":\"2xx\",\"matchScope\":\"VISIBLE\"}"))
                    .andExpect(status().isOk());
            assertThat(m.getMailSubjectTemplate()).isEqualTo("{ad} · {neden}");
            assertThat(m.getExpectedStatus()).isEqualTo("2xx");
            assertThat(m.getMatchScope()).isEqualTo("VISIBLE");

            // kendi kapsamıyla düzenleyen değiştirebilir
            MockHttpSession own = sessionWithTeam("USER", 5L);
            own.setAttribute("viewTeamIds", List.of(5L));
            own.setAttribute("memberTeamIds", List.of(5L));
            mvc.perform(put("/api/monitoring/keyword/81").session(own).contentType(JSON)
                            .content("{\"mailSubjectTemplate\":\"Yeni {ad}\"}"))
                    .andExpect(status().isOk());
            assertThat(m.getMailSubjectTemplate()).isEqualTo("Yeni {ad}");
        }

        @Test
        @DisplayName("B7: URL değişince ESKİ anahtarın tüm keyword alarm türleri sessizce kapanır (yalnız bu izlemenin); silme ve "
                + "duraklatma da TÜM türleri kapatır")
        void alarmsClosedOnUrlChangeDeleteAndPause() throws Exception {
            // KEYWORD_CHANGED (kw-be2) da keyword türlerinden: URL / duraklatma / silme onu da kapatır
            java.util.Set<String> all = java.util.Set.of("KEYWORD", "KEYWORD_SLOW", "KEYWORD_SSL", "KEYWORD_DOMAIN_EXPIRY",
                    "KEYWORD_CHANGED");
            com.sitemonitor.model.KeywordMonitor m = stored(82L, 5L);
            when(keywordMonitorRepo.findById(82L)).thenReturn(Optional.of(m));
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(82L)).thenReturn(Optional.empty());
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/82").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com/yeni\"}"))
                    .andExpect(status().isOk());
            org.mockito.ArgumentCaptor<java.util.Collection<String>> types = org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
            org.mockito.ArgumentCaptor<java.util.Map<String, Object>> owner = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
            verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/"), types.capture(),
                    eq("Sistem (URL değişti)"), owner.capture());
            assertThat(types.getValue()).containsExactlyInAnyOrderElementsOf(all);
            assertThat(owner.getValue()).containsEntry("monitor_id", 82L);

            // URL değişmediyse kapanış yok
            org.mockito.Mockito.clearInvocations(escalationService);
            mvc.perform(put("/api/monitoring/keyword/82").session(session("ADMIN")).contentType(JSON)
                            .content("{\"name\":\"Yeni ad\"}"))
                    .andExpect(status().isOk());
            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(java.util.Collection.class), anyString(), any());

            // duraklatma → tüm türler, "izleme duraklatıldı"
            mvc.perform(put("/api/monitoring/keyword/82").session(session("ADMIN")).contentType(JSON)
                            .content("{\"active\":false}"))
                    .andExpect(status().isOk());
            verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/yeni"), types.capture(),
                    eq("Sistem (izleme duraklatıldı)"), any());
            assertThat(types.getValue()).containsExactlyInAnyOrderElementsOf(all);

            // silme → tüm türler, "izleme silindi"
            com.sitemonitor.model.KeywordMonitor d = stored(83L, 5L);
            when(keywordMonitorRepo.findById(83L)).thenReturn(Optional.of(d));
            mvc.perform(delete("/api/monitoring/keyword/83").session(session("ADMIN"))).andExpect(status().isOk());
            verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/"), types.capture(),
                    eq("Sistem (izleme silindi)"), any());
            assertThat(types.getValue()).containsExactlyInAnyOrderElementsOf(all);
        }

        @Test
        @DisplayName("B2: geçmiş anlık görüntüsü keyword alanlarını taşır; şifreli başlık 'customHeadersSecret' adıyla, parola maskeli")
        void snapshotCarriesKeywordFieldsAndMasksSecrets() {
            com.sitemonitor.model.KeywordMonitor m = stored(84L, 5L);
            m.setCaseSensitive(true); m.setSlowThresholdMs(4000); m.setMatchScope("VISIBLE"); m.setExpectedStatus("2xx");
            m.setUserAgentMode("CUSTOM"); m.setUserAgent("Probe/2"); m.setMailSubjectTemplate("{ad}");
            m.setCustomHeadersEnc("enc:v1:AAAA"); m.setBasicAuthUser("izleme"); m.setBasicAuthPassEnc("enc:v1:BBBB");
            java.util.Map<String, Object> s = MonitoringController.keywordSnapshot(m);
            assertThat(s).containsEntry("caseSensitive", true).containsEntry("slowThresholdMs", 4000)
                    .containsEntry("matchScope", "VISIBLE").containsEntry("expectedStatus", "2xx")
                    .containsEntry("userAgent", "Probe/2").containsEntry("mailSubjectTemplate", "{ad}")
                    .containsEntry("basicAuthUser", "izleme")
                    .doesNotContainKey("customHeadersEnc").containsKey("customHeadersSecret");
            // Kalıcı biçim (geçmiş satırı / denetim): sır anahtarları maskeli — şifreli metin bile yazılmaz
            String persisted = com.sitemonitor.service.AuditDiff.snapshotJson(s);
            assertThat(persisted).contains("customHeadersSecret").contains("basicAuthPassEnc").contains("Probe/2")
                    .doesNotContain("AAAA").doesNotContain("BBBB");
            // değişiklik şifreli metin farkından algılanır, değer sızmaz
            com.sitemonitor.model.KeywordMonitor m2 = stored(84L, 5L);
            m2.setCaseSensitive(true); m2.setSlowThresholdMs(4000); m2.setMatchScope("VISIBLE"); m2.setExpectedStatus("2xx");
            m2.setUserAgentMode("CUSTOM"); m2.setUserAgent("Probe/2"); m2.setMailSubjectTemplate("{ad}");
            m2.setCustomHeadersEnc("enc:v1:CCCC"); m2.setBasicAuthUser("izleme"); m2.setBasicAuthPassEnc("enc:v1:BBBB");
            String diff = com.sitemonitor.service.AuditDiff.diff(s, MonitoringController.keywordSnapshot(m2));
            assertThat(diff).contains("customHeadersSecret").doesNotContain("CCCC").doesNotContain("AAAA");
        }

        @Test
        @DisplayName("B2: geri yükleme keyword alanlarını yazar (harf duyarlılığı, kapsam, durum kuralı); sırlar geçmişten yazılmaz")
        void restoreKeywordFields() throws Exception {
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(1L); r.setResourceKind("KEYWORD"); r.setResourceId(85L); r.setResourceName("kw-85");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L); r.setActor("N1"); r.setActorName("Ada");
            r.setCreatedAt("2026-11-05T10:00:00");
            r.setSnapshot("{\"caseSensitive\":true,\"matchScope\":\"VISIBLE\",\"expectedStatus\":\"2xx\","
                    + "\"basicAuthPassEnc\":\"***\",\"customHeadersSecret\":\"***\"}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 85L, 0)).thenReturn(Optional.of(r));
            com.sitemonitor.model.KeywordMonitor live = stored(85L, 5L);
            live.setBasicAuthPassEnc("enc:v1:CANLI");
            when(keywordMonitorRepo.findById(85L)).thenReturn(Optional.of(live));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/85/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk());
            assertThat(live.getCaseSensitive()).isTrue();
            assertThat(live.getMatchScope()).isEqualTo("VISIBLE");
            assertThat(live.getExpectedStatus()).isEqualTo("2xx");
            assertThat(live.getBasicAuthPassEnc()).isEqualTo("enc:v1:CANLI");
        }

        @Test
        @DisplayName("karar 4 / §10.3: aynı URL — görünen izlemeler ad + takım + kelime ile, göremediği takımlardakiler YALNIZ sayı; "
                + "URL karşılaştırması büyük/küçük harf duyarsız, kendisi hariç; liste satırında sayılar")
        void sameUrl() throws Exception {
            com.sitemonitor.model.KeywordMonitor a = stored(91L, 5L);
            com.sitemonitor.model.KeywordMonitor b = stored(92L, 5L); b.setUrl("HTTPS://Shop.Example.com/"); b.setKeyword("Ödeme");
            com.sitemonitor.model.KeywordMonitor c = stored(93L, 7L); c.setName("Gizli takımın izlemesi");
            com.sitemonitor.model.KeywordMonitor other = stored(94L, 5L); other.setUrl("https://baska.example.com/");
            when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b, c, other));
            when(keywordMonitorRepo.findAll()).thenReturn(List.of(a, b, c, other));
            // 2026-11-17 perf: aynı URL ucu dar satırı okur (aynı veriden, aynı ad sırası)
            when(keywordMonitorRepo.findSameUrlRows()).thenReturn(java.util.stream.Stream.of(a, b, c, other)
                    .map(k -> new Object[] { k.getId(), k.getName(), k.getTeamId(), k.getKeyword(), k.getActive(), k.getUrl() }).toList());
            when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of());
            when(certificateService.teamNamesById()).thenReturn(java.util.Map.of(5L, "Dijital Kanallar"));

            MockHttpSession member = sessionWithTeam("USER", 5L);
            member.setAttribute("viewTeamIds", List.of(5L));
            member.setAttribute("memberTeamIds", List.of(5L));
            String body = mvc.perform(get("/api/monitoring/keyword/same-url").session(member)
                            .param("url", "https://shop.example.com/").param("excludeId", "91"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monitors.length()").value(1))
                    .andExpect(jsonPath("$.data.monitors[0].id").value(92))
                    .andExpect(jsonPath("$.data.monitors[0].keyword").value("Ödeme"))
                    .andExpect(jsonPath("$.data.monitors[0].team_name").value("Dijital Kanallar"))
                    .andExpect(jsonPath("$.data.hidden_count").value(1))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("Gizli takımın izlemesi");

            mvc.perform(get("/api/monitoring/keyword/same-url").session(member).param("url", "bozuk url"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monitors.length()").value(0))
                    .andExpect(jsonPath("$.data.hidden_count").value(0));
            verify(keywordMonitorRepo, never()).findAllByOrderByNameAsc();   // tam varlık okunmaz (2026-11-17 perf)

            mvc.perform(get("/api/monitoring/keyword").session(member))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == 91)].same_url_count").value(1))
                    .andExpect(jsonPath("$.data[?(@.id == 91)].same_url_hidden_count").value(1))
                    .andExpect(jsonPath("$.data[?(@.id == 94)].same_url_count").value(0));
        }

        @Test
        @DisplayName("§10.2: test ucunda kayıtlı sır — düzenleyebilen kullanır (değer yanıtta yok), düzenleyemeyen 403, görmeyen 404; "
                + "başlık için ayrıca global admin")
        void testWithSavedSecrets() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(95L, 5L);
            m.setBasicAuthUser("izleme");
            when(keywordMonitorRepo.findById(95L)).thenReturn(Optional.of(m));
            when(keywordHeaderSecrets.basicAuthPass(m)).thenReturn("Kayitli-Parola-1");
            when(keywordHeaderSecrets.effectiveHeaders(m)).thenReturn("X-Api-Key: kayitli");
            org.mockito.ArgumentCaptor<com.sitemonitor.service.keyword.KeywordCheckSpec> spec =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.keyword.KeywordCheckSpec.class);
            when(keywordChecker.check(spec.capture())).thenReturn(new java.util.HashMap<>(java.util.Map.of("count", 1, "ok", true)));
            String req = "{\"url\":\"https://shop.example.com/\",\"keyword\":\"a\",\"basicAuthUser\":\"izleme\","
                    + "\"monitorId\":95,\"useSaved\":[\"basicAuthPass\",\"customHeaders\"]}";

            String body = mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON).content(req))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.used_saved.length()").value(2))
                    .andExpect(jsonPath("$.data.ok").value(true))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("Kayitli-Parola-1").doesNotContain("kayitli");
            assertThat(spec.getValue().basicAuthPass()).isEqualTo("Kayitli-Parola-1");
            assertThat(spec.getValue().customHeaders()).isEqualTo("X-Api-Key: kayitli");
            assertThat(spec.getValue().toString()).doesNotContain("Kayitli-Parola-1").doesNotContain("kayitli");

            // takım üyesi (düzenleyebilir) — parola evet, başlık yalnız global admin → 403
            MockHttpSession member = sessionWithTeam("USER", 5L);
            member.setAttribute("viewTeamIds", List.of(5L));
            member.setAttribute("memberTeamIds", List.of(5L));
            mvc.perform(post("/api/monitoring/keyword/test").session(member).contentType(JSON).content(req))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/monitoring/keyword/test").session(member).contentType(JSON)
                            .content(req.replace(",\"customHeaders\"", "")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.used_saved[0]").value("basicAuthPass"));

            // yalnız görebilen (VIEW paylaşımı) → 403; hiç göremeyen → 404
            mvc.perform(post("/api/monitoring/keyword/test").session(granteeOf5(SessionScope.ATTR_GRANT_VIEW)).contentType(JSON)
                            .content(req.replace(",\"customHeaders\"", "")))
                    .andExpect(status().isForbidden());
            MockHttpSession stranger = sessionWithTeam("USER", 9L);
            stranger.setAttribute("viewTeamIds", List.of(9L));
            mvc.perform(post("/api/monitoring/keyword/test").session(stranger).contentType(JSON)
                            .content(req.replace(",\"customHeaders\"", "")))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("§10.2: test ucu kayıtla AYNI doğrulama (geçersiz durum kuralı → 400 expectedStatus, istek atılmaz); "
                + "yanıtta ok / decoded_charset / match_scope / status_accepted / final_url_ok")
        void testEndpointValidatesAndReturnsNewKeys() throws Exception {
            mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com/\",\"keyword\":\"a\",\"expectedStatus\":\"abc\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("expectedStatus"));
            verify(keywordChecker, never()).check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class));

            java.util.Map<String, Object> raw = new java.util.HashMap<>();
            raw.put("count", 3); raw.put("found", true); raw.put("ok", false); raw.put("http_status", 503);
            raw.put("status_accepted", false); raw.put("decoded_charset", "windows-1254"); raw.put("match_scope", "VISIBLE");
            raw.put("failure_reason", "HTTP_STATUS"); raw.put("failure_detail", "Kabul edilen: 2xx; gelen: 503");
            when(keywordChecker.check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class))).thenReturn(raw);
            mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com/\",\"keyword\":\"a\",\"expectedStatus\":\"2xx\","
                                    + "\"matchScope\":\"VISIBLE\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.occurrences").value(3))
                    .andExpect(jsonPath("$.data.condition_met").value(false))
                    .andExpect(jsonPath("$.data.ok").value(false))
                    .andExpect(jsonPath("$.data.status_accepted").value(false))
                    .andExpect(jsonPath("$.data.decoded_charset").value("windows-1254"))
                    .andExpect(jsonPath("$.data.match_scope").value("VISIBLE"))
                    .andExpect(jsonPath("$.data.failure_reason").value("HTTP_STATUS"))
                    .andExpect(jsonPath("$.data.used_saved.length()").value(0));
        }
    }


    // ═══════════ Anahtar kelime izleme zenginleştirmesi — Aşama 2 / be2 (kw sözleşmesi §6 / §7 / §10, 2026-11-05) ═══════════

    @org.junit.jupiter.api.Nested
    @DisplayName("Keyword Aşama 2: kurallar, boyut, içerik değişimi")
    class KeywordBe2 {

        private static final String JSON = "application/json";
        private static final String BASE = "{\"name\":\"Kampanya\",\"groupName\":\"Grup A\",\"tags\":\"t1\","
                + "\"url\":\"https://shop.example.com/\",\"teamId\":5,";

        private com.sitemonitor.model.KeywordMonitor stored(long id, long team) {
            com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
            m.setId(id); m.setName("kw-" + id); m.setUrl("https://shop.example.com/"); m.setKeyword("Sepete ekle");
            m.setMatchOperator("GTE"); m.setMatchCount(1); m.setActive(true); m.setTeamId(team); m.setIntervalSeconds(300);
            return m;
        }

        private void saveEchoes() {
            when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); if (k.getId() == null) k.setId(72L); return k; });
        }

        private com.sitemonitor.model.KeywordMonitor lastSaved() {
            org.mockito.ArgumentCaptor<com.sitemonitor.model.KeywordMonitor> cap =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.KeywordMonitor.class);
            verify(keywordMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
            return cap.getValue();
        }

        @Test
        @DisplayName("§6.6: çoklu kural → rules_json + kural #1 eski alanlara aynalanır (keyword / operatör / eşik / harf); yanıtta rules, "
                + "rules_custom, rule_logic")
        void multiRulesStoredAndMirrored() throws Exception {
            saveEchoes();
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"ruleLogic\":\"or\",\"rules\":["
                                    + "{\"kind\":\"REGEX\",\"pattern\":\"Fiyat: \\\\d+\",\"operator\":\"GTE\",\"count\":1,\"case_sensitive\":true},"
                                    + "{\"kind\":\"TEXT\",\"pattern\":\"Stokta yok\",\"operator\":\"LTE\",\"count\":0}]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rules.length()").value(2))
                    .andExpect(jsonPath("$.data.rules[0].kind").value("REGEX"))
                    .andExpect(jsonPath("$.data.rules[1].id").value("r2"))
                    .andExpect(jsonPath("$.data.rules_custom").value(true))
                    .andExpect(jsonPath("$.data.rule_logic").value("OR"))
                    .andExpect(jsonPath("$.data.change_detect").value(false))
                    .andExpect(jsonPath("$.data.change_baseline").doesNotExist());
            com.sitemonitor.model.KeywordMonitor s = lastSaved();
            assertThat(s.getRulesJson()).contains("Stokta yok");
            assertThat(s.getRuleLogic()).isEqualTo("OR");
            assertThat(s.getKeyword()).isEqualTo("Fiyat: \\d+");
            assertThat(s.getMatchOperator()).isEqualTo("GTE");
            assertThat(s.getMatchCount()).isEqualTo(1);
            assertThat(s.getCaseSensitive()).isTrue();
        }

        @Test
        @DisplayName("§6.6: basit tek kural (metin, sayfa, kritik yok, etiket yok) → rules_json NULL, yalnız eski alanlar (eski pod uyumu); "
                + "VE varsayılanı NULL")
        void simpleSingleRuleKeepsLegacyColumns() throws Exception {
            saveEchoes();
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"ruleLogic\":\"AND\",\"rules\":[{\"kind\":\"TEXT\",\"pattern\":\"Sepet\",\"operator\":\"GTE\",\"count\":2}]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rules_custom").value(false))
                    .andExpect(jsonPath("$.data.rules[0].id").value("r1"))
                    .andExpect(jsonPath("$.data.rule_logic").value("AND"));
            com.sitemonitor.model.KeywordMonitor s = lastSaved();
            assertThat(s.getRulesJson()).isNull();
            assertThat(s.getRuleLogic()).isNull();
            assertThat(s.getKeyword()).isEqualTo("Sepet");
            assertThat(s.getMatchCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("B10 / §6.1: geçersiz kural → 400 rules[i].x; kritik 'en az 0' asla tetiklenmez → 400 rules[0].critical; eski yol "
                + "'en az 0' → 400 matchCount; kayıttakiyle aynı eski koşul yeniden denetlenmez")
        void ruleValidation() throws Exception {
            saveEchoes();
            String[][] cases = {
                    { "\"rules\":[{\"kind\":\"REGEX\",\"pattern\":\"(\",\"operator\":\"GTE\",\"count\":1}]", "rules[0].pattern" },
                    // karmaşıklık reddi (iç içe büyük tekrar) → alan hatası, ikinci kuralda doğru indeks
                    { "\"rules\":[{\"kind\":\"TEXT\",\"pattern\":\"a\",\"operator\":\"GTE\",\"count\":1},"
                            + "{\"kind\":\"REGEX\",\"pattern\":\"(a{1000}){1000}\",\"operator\":\"GTE\",\"count\":1}]", "rules[1].pattern" },
                    { "\"rules\":[{\"kind\":\"TEXT\",\"pattern\":\"a\",\"operator\":\"GTE\",\"count\":5,"
                            + "\"critical\":{\"operator\":\"GTE\",\"count\":0}}]", "rules[0].critical" },
                    { "\"rules\":[{\"kind\":\"TEXT\",\"pattern\":\"a\",\"operator\":\"GTE\",\"count\":1,"
                            + "\"scope\":{\"type\":\"CSS\",\"value\":\"div:matches(x)\"}}]", "rules[0].scope" },
                    { "\"keyword\":\"a\",\"operator\":\"GTE\",\"matchCount\":0", "matchCount" },
                    { "\"keyword\":\"a\",\"operator\":\"LT\",\"matchCount\":0", "matchCount" },
                    { "\"keyword\":\"a\",\"ruleLogic\":\"XOR\"", "ruleLogic" },
            };
            for (String[] c : cases) {
                mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON).content(BASE + c[0] + "}"))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.field").value(c[1]));
            }
            verify(keywordMonitorRepo, never()).save(any());
            // saklı eski "en az 0" (bugünden önce kaydedilmiş) aynı değerle gelirse kayıt bozulmaz
            com.sitemonitor.model.KeywordMonitor m = stored(91L, 5L);
            m.setMatchCount(0);
            when(keywordMonitorRepo.findById(91L)).thenReturn(Optional.of(m));
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(91L)).thenReturn(Optional.empty());
            mvc.perform(put("/api/monitoring/keyword/91").session(session("ADMIN")).contentType(JSON)
                            .content("{\"operator\":\"GTE\",\"matchCount\":0,\"name\":\"yeni ad\"}"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("§7.1: boyut — min ≤ max (400 maxBytes), yalnız gelen anahtar değişir; §7.2 seçici kuralı (:matches yok) 400 changeSelector")
        void sizeAndChangeFieldsValidated() throws Exception {
            saveEchoes();
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"keyword\":\"a\",\"minBytes\":5000,\"maxBytes\":100}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("maxBytes"));
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"keyword\":\"a\",\"changeDetect\":true,\"changeSelector\":\"p:matchesOwn(\\\\d)\"}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("changeSelector"));
            verify(keywordMonitorRepo, never()).save(any());
            mvc.perform(post("/api/monitoring/keyword").session(session("ADMIN")).contentType(JSON)
                            .content(BASE + "\"keyword\":\"a\",\"minBytes\":100,\"maxBytes\":5000,\"changeDetect\":true,"
                                    + "\"changeMask\":[\"DATES\",\"DIGITS\"],\"changeSelector\":\"#kosullar\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.min_bytes").value(100))
                    .andExpect(jsonPath("$.data.max_bytes").value(5000))
                    .andExpect(jsonPath("$.data.change_detect").value(true))
                    .andExpect(jsonPath("$.data.change_mask[0]").value("DIGITS"))
                    .andExpect(jsonPath("$.data.change_selector").value("#kosullar"))
                    .andExpect(jsonPath("$.data.change_baseline").value(org.hamcrest.Matchers.nullValue()));
            com.sitemonitor.model.KeywordMonitor s = lastSaved();
            assertThat(s.getChangeMask()).isEqualTo("DIGITS,DATES");
            assertThat(s.getChangeDetect()).isTrue();
        }

        @Test
        @DisplayName("§7.2: değişim ayarı değişti (maske) → temel silinir + bu izlemenin açık KEYWORD_CHANGED'i sessizce kapanır; ayar "
                + "aynıysa dokunulmaz; silmede temel de silinir")
        void changeSettingsSideEffects() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(92L, 5L);
            m.setChangeDetect(true);
            m.setChangeMask("DIGITS");
            when(keywordMonitorRepo.findById(92L)).thenReturn(Optional.of(m));
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(92L)).thenReturn(Optional.empty());
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/92").session(session("ADMIN")).contentType(JSON)
                            .content("{\"changeMask\":\"DIGITS\",\"name\":\"ad\"}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines, never()).delete(92L);
            mvc.perform(put("/api/monitoring/keyword/92").session(session("ADMIN")).contentType(JSON)
                            .content("{\"changeMask\":\"DIGITS,DATES\"}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines).delete(92L);
            verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/"),
                    eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_KEYWORD_CHANGED)),
                    eq("Sistem (değişim ayarı değişti)"),
                    argThat((java.util.Map<String, Object> ctx) -> ctx != null && Long.valueOf(92L).equals(ctx.get("monitor_id"))));
            org.mockito.Mockito.clearInvocations(keywordBaselines);
            mvc.perform(delete("/api/monitoring/keyword/92").session(session("ADMIN"))).andExpect(status().isOk());
            verify(keywordBaselines).delete(92L);
        }

        @Test
        @DisplayName("§10.1: liste satırı — change_baseline ANAHTARI (güncel ayarla alınmış temel ya da null), son kontrolün kural sonuçları, "
                + "breach_level, body_bytes, content_changed")
        void listRowCarriesContentKeys() throws Exception {
            com.sitemonitor.model.KeywordMonitor a = stored(93L, 5L);
            a.setChangeDetect(true);
            com.sitemonitor.model.KeywordMonitor b = stored(94L, 5L);
            b.setUrl("https://b.example.com/");
            when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
            com.sitemonitor.model.KeywordResult r = new com.sitemonitor.model.KeywordResult();
            r.setMonitorId(93L); r.setOk(false); r.setCheckedAt("2026-11-05T08:00:00"); r.setBodyBytes(1234L);
            r.setBreachLevel("CRITICAL"); r.setContentChanged(true);
            r.setRuleResultsJson("[{\"id\":\"r1\",\"kind\":\"TEXT\",\"pattern_preview\":\"x\",\"count\":0,\"ok\":false,\"level\":\"CRITICAL\",\"note\":null}]");
            when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of(r));
            com.sitemonitor.model.KeywordChangeBaseline base = new com.sitemonitor.model.KeywordChangeBaseline();
            base.setMonitorId(93L); base.setSpecHash(com.sitemonitor.service.keyword.content.KeywordChangeDetector.specHashFor(a, null));
            base.setTakenAt("2026-11-01T06:00:00"); base.setSource("AUTO"); base.setBytes(1200L); base.setFingerprint("f");
            when(keywordBaselines.byMonitorIds(any())).thenReturn(java.util.Map.of(93L, base));
            mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].change_baseline.source").value("AUTO"))
                    .andExpect(jsonPath("$.data[0].change_baseline.taken_at").value("2026-11-01T06:00:00"))
                    .andExpect(jsonPath("$.data[0].rule_results[0].level").value("CRITICAL"))
                    .andExpect(jsonPath("$.data[0].breach_level").value("CRITICAL"))
                    .andExpect(jsonPath("$.data[0].body_bytes").value(1234))
                    .andExpect(jsonPath("$.data[0].content_changed").value(true))
                    .andExpect(jsonPath("$.data[1].change_detect").value(false))
                    .andExpect(jsonPath("$.data[1].change_baseline").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.data[1].rule_results.length()").value(0));
            // başka maskeyle alınmış temel → null
            base.setSpecHash(com.sitemonitor.service.keyword.content.KeywordChangeDetector.specHash("DIGITS", null,
                    com.sitemonitor.service.keyword.KeywordRequestRules.requestFingerprint(a, null)));
            mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data[0].change_baseline").value(org.hamcrest.Matchers.nullValue()));
        }

        @Test
        @DisplayName("§10.2: test ucu kurallarla koşar (değişim hariç) ve rule_results / level / size_ok / rules_summary döner")
        void testEndpointCarriesRuleKeys() throws Exception {
            java.util.Map<String, Object> raw = new java.util.HashMap<>();
            raw.put("count", 0); raw.put("found", false); raw.put("ok", false); raw.put("http_status", 200);
            raw.put("rule_results", List.of(java.util.Map.of("id", "r1", "ok", false, "count", 0, "level", "WARNING")));
            raw.put("level", "WARNING"); raw.put("size_ok", true); raw.put("rules_summary", "1/2 kural sağlanmadı");
            org.mockito.ArgumentCaptor<com.sitemonitor.service.keyword.KeywordCheckSpec> cap =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.keyword.KeywordCheckSpec.class);
            when(keywordChecker.check(cap.capture())).thenReturn(raw);
            mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com/\",\"minBytes\":10,\"rules\":["
                                    + "{\"kind\":\"TEXT\",\"pattern\":\"a\",\"operator\":\"GTE\",\"count\":1},"
                                    + "{\"kind\":\"TEXT\",\"pattern\":\"b\",\"operator\":\"GTE\",\"count\":1}],\"changeDetect\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rule_results[0].id").value("r1"))
                    .andExpect(jsonPath("$.data.level").value("WARNING"))
                    .andExpect(jsonPath("$.data.size_ok").value(true))
                    .andExpect(jsonPath("$.data.rules_summary").value("1/2 kural sağlanmadı"));
            var spec = cap.getValue();
            assertThat(spec.rules()).hasSize(2);
            assertThat(spec.minBytes()).isEqualTo(10);
            assertThat(spec.changeDetect()).as("test ucunda değişim yok").isFalse();
        }
    }


    // ═══════════ Anahtar kelime — son inceleme düzeltmeleri (kw-review-be, 2026-11-05) ═══════════

    @org.junit.jupiter.api.Nested
    @DisplayName("Keyword son inceleme: kayıtlı sırrın kaynağı, seviye kilidi, eski koşul, geri yükleme")
    class KeywordReviewFixes {

        private static final String JSON = "application/json";
        private static final String RULES = "[{\"id\":\"r1\",\"kind\":\"TEXT\",\"pattern\":\"hata\",\"operator\":\"LT\",\"count\":2,"
                + "\"critical\":{\"operator\":\"LT\",\"count\":4}},"
                + "{\"id\":\"r2\",\"kind\":\"TEXT\",\"pattern\":\"Sepete ekle\",\"operator\":\"GTE\",\"count\":1}]";

        private com.sitemonitor.model.KeywordMonitor stored(long id, long team) {
            com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
            m.setId(id); m.setName("kw-" + id); m.setUrl("https://shop.example.com/"); m.setKeyword("Sepete ekle");
            m.setMatchOperator("GTE"); m.setMatchCount(1); m.setActive(true); m.setTeamId(team); m.setIntervalSeconds(300);
            when(keywordMonitorRepo.findById(id)).thenReturn(Optional.of(m));
            return m;
        }

        private void saveEchoes() {
            when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.KeywordMonitor k = a.getArgument(0); if (k.getId() == null) k.setId(73L); return k; });
        }

        private MockHttpSession member5() {
            MockHttpSession s = sessionWithTeam("USER", 5L);
            s.setAttribute("viewTeamIds", List.of(5L));
            s.setAttribute("memberTeamIds", List.of(5L));
            return s;
        }

        /** Takım 9 üyesi; takım 5'e verilen paylaşım düzeyleri (kümülatif). */
        private MockHttpSession granteeOf5(String... levels) {
            MockHttpSession s = sessionWithTeam("USER", 9L);
            s.setAttribute("viewTeamIds", List.of(9L));
            s.setAttribute("memberTeamIds", List.of(9L));
            s.setAttribute("manageTeamIds", List.of());
            for (String a : levels) s.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
            return s;
        }

        private MockHttpSession editGrantee() {
            return granteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT);
        }

        private MockHttpSession deleteGrantee() {
            return granteeOf5(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE, SessionScope.ATTR_GRANT_EDIT,
                    SessionScope.ATTR_GRANT_DELETE);
        }

        // ── Y-1 ─────────────────────────────────────────────────────────────────────────────────

        @Test
        @DisplayName("Y-1: test ucunda kayıtlı parola / başlık YALNIZ izlemenin kendi kaynağına — başka host / port / şema 403 "
                + "KEYWORD_SAVED_SECRET_ORIGIN (istek atılmaz); aynı kaynakta kullanıcı adı KAYITTAN")
        void savedSecretOnlyToOwnOrigin() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(96L, 5L);
            m.setBasicAuthUser("izleme");
            when(keywordHeaderSecrets.basicAuthPass(m)).thenReturn("Kayitli-Parola-1");
            when(keywordHeaderSecrets.effectiveHeaders(m)).thenReturn("X-Api-Key: kayitli");
            org.mockito.ArgumentCaptor<com.sitemonitor.service.keyword.KeywordCheckSpec> spec =
                    org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.keyword.KeywordCheckSpec.class);
            when(keywordChecker.check(spec.capture())).thenReturn(new java.util.HashMap<>(java.util.Map.of("count", 1, "ok", true)));
            for (String url : List.of("https://evil.example.net/", "https://shop.example.com:8443/", "http://shop.example.com/",
                    "https://shop.example.com.evil.net/")) {
                for (String saved : List.of("[\"basicAuthPass\"]", "[\"customHeaders\"]")) {
                    mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                                    .content("{\"url\":\"" + url + "\",\"keyword\":\"a\",\"monitorId\":96,\"useSaved\":" + saved + "}"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.code").value("KEYWORD_SAVED_SECRET_ORIGIN"));
                }
            }
            verify(keywordChecker, never()).check(any(com.sitemonitor.service.keyword.KeywordCheckSpec.class));
            // aynı kaynak (host büyük harf, açık 443, başka yol / sorgu) → kullanılır; gövdedeki kullanıcı adı yok sayılır
            mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://SHOP.example.com:443/sepet?x=1\",\"keyword\":\"a\",\"basicAuthUser\":\"baskasi\","
                                    + "\"monitorId\":96,\"useSaved\":[\"basicAuthPass\",\"customHeaders\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.used_saved.length()").value(2));
            assertThat(spec.getValue().basicAuthPass()).isEqualTo("Kayitli-Parola-1");
            assertThat(spec.getValue().basicAuthUser()).as("kayıtlı parola kayıtlı kullanıcı adıyla").isEqualTo("izleme");
            assertThat(spec.getValue().customHeaders()).isEqualTo("X-Api-Key: kayitli");
            // başka adres + gövdede YENİ parola (kayıtlı sır kullanılmıyor) → serbest
            mvc.perform(post("/api/monitoring/keyword/test").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://evil.example.net/\",\"keyword\":\"a\",\"basicAuthUser\":\"u\","
                                    + "\"basicAuthPass\":\"Yeni-Parola-2\",\"monitorId\":96,\"useSaved\":[\"basicAuthPass\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.used_saved.length()").value(0));
            assertThat(spec.getValue().basicAuthPass()).isEqualTo("Yeni-Parola-2");
            assertThat(spec.getValue().basicAuthUser()).isEqualTo("u");
        }

        // ── O-1 ─────────────────────────────────────────────────────────────────────────────────

        @Test
        @DisplayName("O-1: güncelleme kaynağı değiştiriyorsa kayıtlı parola yeni sunucuya gitmez — yeni parola yoksa 400 basicAuthPass; "
                + "yeni parola / temizleme / aynı kaynakta yol değişimi serbest")
        void originChangeNeedsPasswordAgain() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(97L, 5L);
            m.setBasicAuthUser("izleme");
            when(keywordHeaderSecrets.hasBasicAuthPass(m)).thenReturn(true);
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/97").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://other.example.net/\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("basicAuthPass"));
            mvc.perform(put("/api/monitoring/keyword/97").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com:8443/\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("basicAuthPass"));
            verify(keywordMonitorRepo, never()).save(any());
            assertThat(m.getUrl()).isEqualTo("https://shop.example.com/");

            mvc.perform(put("/api/monitoring/keyword/97").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://shop.example.com/yeni-yol\"}"))
                    .andExpect(status().isOk());
            mvc.perform(put("/api/monitoring/keyword/97").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://other.example.net/\",\"basicAuthPass\":\"Yeni-Parola-3\"}"))
                    .andExpect(status().isOk());
            m.setUrl("https://shop.example.com/");
            mvc.perform(put("/api/monitoring/keyword/97").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://other.example.net/\",\"clearBasicAuthPass\":true}"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("O-1: yöneticinin özel başlıkları varken kaynağı taşımak global yönetici ister — üye 400 url; global yönetici serbest")
        void originChangeWithAdminHeaders() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(98L, 5L);
            when(keywordHeaderSecrets.hasHeaders(m)).thenReturn(true);
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/98").session(member5()).contentType(JSON)
                            .content("{\"url\":\"https://other.example.net/\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("url"));
            verify(keywordMonitorRepo, never()).save(any());
            mvc.perform(put("/api/monitoring/keyword/98").session(session("ADMIN")).contentType(JSON)
                            .content("{\"url\":\"https://other.example.net/\"}"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("O-1: geri yükleme kaynağı değiştiriyorsa kayıtlı parola SİLİNİR (secrets_cleared, geçmişte yalnız işaret); "
                + "yöneticinin özel başlıkları varsa global yönetici olmayan 403")
        void restoreOriginChangeClearsPassword() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(99L, 5L);
            m.setBasicAuthUser("izleme");
            m.setBasicAuthPassEnc("enc:v1:CANLI");
            when(keywordHeaderSecrets.hasBasicAuthPass(m)).thenReturn(true);
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(1L); r.setResourceKind("KEYWORD"); r.setResourceId(99L); r.setResourceName("kw-99");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L);
            r.setSnapshot("{\"url\":\"https://eski-sunucu.example.org/\"}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 99L, 0)).thenReturn(Optional.of(r));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/99/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.secrets_cleared[0]").value("basicAuthPass"));
            verify(keywordHeaderSecrets).clearBasicAuthPass(m);
            org.mockito.ArgumentCaptor<String> changes = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(auditService).recordAction(eq("MONITOR_RESTORE"), any(jakarta.servlet.http.HttpSession.class), eq("KEYWORD_MONITOR"),
                    eq("99"), any(), changes.capture());
            assertThat(changes.getValue()).contains("basicAuthCleared").doesNotContain("CANLI");

            // başlıklar varken global yönetici olmayan → 403, kayıt yok
            com.sitemonitor.model.KeywordMonitor h = stored(100L, 5L);
            when(keywordHeaderSecrets.hasHeaders(h)).thenReturn(true);
            com.sitemonitor.model.MonitorChangeLog r2 = new com.sitemonitor.model.MonitorChangeLog();
            r2.setId(2L); r2.setResourceKind("KEYWORD"); r2.setResourceId(100L); r2.setResourceName("kw-100");
            r2.setSeq(0); r2.setEventType("UPDATE"); r2.setTeamId(5L);
            r2.setSnapshot("{\"url\":\"https://eski-sunucu.example.org/\"}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 100L, 0)).thenReturn(Optional.of(r2));
            MockHttpSession manager = sessionWithTeam("USER", 5L);
            manager.setAttribute("viewTeamIds", List.of(5L));
            manager.setAttribute("manageTeamIds", List.of(5L));
            org.mockito.Mockito.clearInvocations(keywordMonitorRepo);
            mvc.perform(post("/api/monitoring/changes/keyword/100/0/restore").session(manager))
                    .andExpect(status().isForbidden());
            verify(keywordMonitorRepo, never()).save(any());
        }

        // ── O-2 ─────────────────────────────────────────────────────────────────────────────────

        @Test
        @DisplayName("O-2: paylaşımla yazan kritik eşiği (alarm seviyesi) değiştiremez — ekleme / silme / değer 403 KEYWORD_SHARED_LOCKED "
                + "alan rules; desen / mantık değişimi serbest; kendi kapsamıyla yazan serbest")
        void sharedEditorCannotChangeLevel() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(110L, 5L);
            m.setRulesJson(com.sitemonitor.service.keyword.rules.KeywordRules.toJson(
                    com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(RULES, List.class))));
            m.setKeyword("hata");
            saveEchoes();
            String patternChanged = RULES.replace("Sepete ekle", "Sepete ekleyin");
            mvc.perform(put("/api/monitoring/keyword/110").session(editGrantee()).contentType(JSON)
                            .content("{\"rules\":" + patternChanged + ",\"ruleLogic\":\"OR\"}"))
                    .andExpect(status().isOk());
            for (String bad : List.of(
                    RULES.replace("\"critical\":{\"operator\":\"LT\",\"count\":4}", "\"critical\":{\"operator\":\"LT\",\"count\":6}"),
                    RULES.replace(",\"critical\":{\"operator\":\"LT\",\"count\":4}", ""),
                    RULES.replace("}]", "},{\"id\":\"r3\",\"kind\":\"TEXT\",\"pattern\":\"uyari\",\"operator\":\"LT\","
                            + "\"count\":2,\"critical\":{\"operator\":\"LT\",\"count\":4}}]"))) {
                org.mockito.Mockito.clearInvocations(keywordMonitorRepo);
                mvc.perform(put("/api/monitoring/keyword/110").session(editGrantee()).contentType(JSON)
                                .content("{\"rules\":" + bad + "}"))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("KEYWORD_SHARED_LOCKED"))
                        .andExpect(jsonPath("$.field").value("rules"));
                verify(keywordMonitorRepo, never()).save(any());
            }
            // kendi kapsamıyla yazan kritik eşiği değiştirebilir
            mvc.perform(put("/api/monitoring/keyword/110").session(member5()).contentType(JSON)
                            .content("{\"rules\":" + RULES.replace("\"count\":4}", "\"count\":6}") + "}"))
                    .andExpect(status().isOk());
            // posta konusu kilidi de aynı kodla
            mvc.perform(put("/api/monitoring/keyword/110").session(editGrantee()).contentType(JSON)
                            .content("{\"mailSubjectTemplate\":\"Başka konu\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("KEYWORD_SHARED_LOCKED"))
                    .andExpect(jsonPath("$.field").value("mailSubjectTemplate"));
        }

        @Test
        @DisplayName("O-2: paylaşımla geri yükleyende kritik eşiği farklı kural listesi (ve aynalı eski alanlar) atlanır, skipped_routing")
        void sharedRestoreSkipsLevelChange() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(111L, 5L);
            String current = com.sitemonitor.service.keyword.rules.KeywordRules.toJson(
                    com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(RULES, List.class)));
            m.setRulesJson(current);
            m.setKeyword("hata");
            String older = current.replace("\"count\":4", "\"count\":9");
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(3L); r.setResourceKind("KEYWORD"); r.setResourceId(111L); r.setResourceName("kw-111");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L);
            r.setSnapshot("{\"rulesJson\":" + new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(older)
                    + ",\"keyword\":\"eski\",\"intervalSeconds\":600}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 111L, 0)).thenReturn(Optional.of(r));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/111/0/restore").session(deleteGrantee()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_routing[0]").value("rulesJson"));
            assertThat(m.getRulesJson()).isEqualTo(current);
            assertThat(m.getKeyword()).as("aynalı eski alan da atlandı").isEqualTo("hata");
            assertThat(m.getIntervalSeconds()).isEqualTo(600);
        }

        // ── D-5 ─────────────────────────────────────────────────────────────────────────────────

        @Test
        @DisplayName("D-5: kural listeli izlemede yalnız eski koşul alanı (farklı değer) → 400 rules; aynı değer sessizce düşer; "
                + "kural listesiz izlemede eski alanlar bugünkü gibi")
        void legacyOnlyUpdateRefused() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(112L, 5L);
            String current = com.sitemonitor.service.keyword.rules.KeywordRules.toJson(
                    com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(RULES, List.class)));
            m.setRulesJson(current);
            m.setKeyword("hata");
            m.setMatchOperator("LT");
            m.setMatchCount(2);
            saveEchoes();
            for (String body : List.of("{\"keyword\":\"başka\"}", "{\"operator\":\"GTE\"}", "{\"matchCount\":5}",
                    "{\"caseSensitive\":true}")) {
                org.mockito.Mockito.clearInvocations(keywordMonitorRepo);
                mvc.perform(put("/api/monitoring/keyword/112").session(member5()).contentType(JSON).content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.field").value("rules"));
                verify(keywordMonitorRepo, never()).save(any());
            }
            // eski form tam yük: aynı değerler → düşer, ad değişir, kurallar korunur
            mvc.perform(put("/api/monitoring/keyword/112").session(member5()).contentType(JSON)
                            .content("{\"name\":\"yeni ad\",\"keyword\":\"hata\",\"operator\":\"LT\",\"matchCount\":2,\"caseSensitive\":false}"))
                    .andExpect(status().isOk());
            assertThat(m.getName()).isEqualTo("yeni ad");
            assertThat(m.getRulesJson()).isEqualTo(current);
            // kural listesi gövdede → serbest
            mvc.perform(put("/api/monitoring/keyword/112").session(member5()).contentType(JSON)
                            .content("{\"keyword\":\"x\",\"rules\":" + RULES + "}"))
                    .andExpect(status().isOk());
            // kural listesiz izleme → eski alanlar bugünkü gibi
            com.sitemonitor.model.KeywordMonitor plain = stored(113L, 5L);
            mvc.perform(put("/api/monitoring/keyword/113").session(member5()).contentType(JSON)
                            .content("{\"keyword\":\"Ödeme\"}"))
                    .andExpect(status().isOk());
            assertThat(plain.getKeyword()).isEqualTo("Ödeme");
        }

        @Test
        @DisplayName("D-5: kayıplı (kırpılmış) kural listesi geri yüklenmez ve aynalı eski alanlar da yazılmaz — skipped_fields [rules]")
        void lossyRulesNotRestored() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(114L, 5L);
            String current = com.sitemonitor.service.keyword.rules.KeywordRules.toJson(
                    com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(RULES, List.class)));
            m.setRulesJson(current);
            m.setKeyword("hata");
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(4L); r.setResourceKind("KEYWORD"); r.setResourceId(114L); r.setResourceName("kw-114");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L);
            r.setSnapshot("{\"rulesJson\":\"[{\\\"id\\\":\\\"r1\\\",\\\"kind\\\":\\\"TEXT\\\"" + com.sitemonitor.service.AuditDiff.TRUNCATION_MARK
                    + "812)\",\"keyword\":\"eski kelime\",\"matchOperator\":\"GTE\",\"matchCount\":3,\"intervalSeconds\":900}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 114L, 0)).thenReturn(Optional.of(r));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/114/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_fields[0]").value("rules"));
            assertThat(m.getRulesJson()).isEqualTo(current);
            assertThat(m.getKeyword()).isEqualTo("hata");
            assertThat(m.getMatchCount()).isEqualTo(1);
            assertThat(m.getIntervalSeconds()).isEqualTo(900);
        }

        // ── D-6 / liste satırı ──────────────────────────────────────────────────────────────────

        @Test
        @DisplayName("D-6: aynı-URL anahtarı yalnız şema + host'u küçültür — yol / sorgu harfe duyarlı")
        void urlKeyCaseRules() {
            assertThat(MonitoringController.keywordUrlKey("HTTPS://Shop.Example.com/Urun?Id=5"))
                    .isEqualTo("https://shop.example.com/Urun?Id=5");
            assertThat(MonitoringController.keywordUrlKey("https://shop.example.com/urun"))
                    .isNotEqualTo(MonitoringController.keywordUrlKey("https://shop.example.com/Urun"));
            assertThat(MonitoringController.keywordUrlKey("https://SHOP.example.com"))
                    .isEqualTo(MonitoringController.keywordUrlKey("https://shop.example.com"));
            assertThat(MonitoringController.keywordUrlKey("ftp://x")).isNull();
        }

        @Test
        @DisplayName("O-3 / D-7: liste satırı son kontrolün change_note'unu taşır (değişim neden ölçülmedi)")
        void listRowCarriesChangeNote() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(115L, 5L);
            m.setChangeDetect(true);
            when(keywordMonitorRepo.findAll()).thenReturn(List.of(m));
            when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
            com.sitemonitor.model.KeywordResult last = new com.sitemonitor.model.KeywordResult();
            last.setMonitorId(115L); last.setCheckedAt("2026-11-05T10:00:00"); last.setOk(true); last.setChangeNote("SELECTOR_NOT_FOUND");
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(115L)).thenReturn(Optional.of(last));
            when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of(last));
            mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].change_note").value("SELECTOR_NOT_FOUND"));
        }
    }


    // ═══════════ Anahtar kelime — hata avı düzeltmeleri (2026-11-06, bh2 H4) ═══════════

    @org.junit.jupiter.api.Nested
    @DisplayName("Keyword hata avı 2026-11-06: istek değişince içerik temeli, doğrulamadan önce alarm kapatma, eski geçmiş kaydı")
    class KeywordBugHunt20261106 {

        private static final String JSON = "application/json";
        private static final String RULES = "[{\"id\":\"r1\",\"kind\":\"TEXT\",\"pattern\":\"hata\",\"operator\":\"LT\",\"count\":2},"
                + "{\"id\":\"r2\",\"kind\":\"TEXT\",\"pattern\":\"Sepete ekle\",\"operator\":\"GTE\",\"count\":1}]";

        private com.sitemonitor.model.KeywordMonitor stored(long id, long team) {
            com.sitemonitor.model.KeywordMonitor m = new com.sitemonitor.model.KeywordMonitor();
            m.setId(id); m.setName("kw-" + id); m.setUrl("https://shop.example.com/"); m.setKeyword("Sepete ekle");
            m.setMatchOperator("GTE"); m.setMatchCount(1); m.setActive(true); m.setTeamId(team); m.setIntervalSeconds(300);
            when(keywordMonitorRepo.findById(id)).thenReturn(Optional.of(m));
            when(keywordResultRepo.findTopByMonitorIdOrderByCheckedAtDesc(id)).thenReturn(Optional.empty());
            return m;
        }

        private void saveEchoes() {
            when(keywordMonitorRepo.save(any(com.sitemonitor.model.KeywordMonitor.class))).thenAnswer(a -> a.getArgument(0));
        }

        private void verifyChangeAlarmClosedSilently(long id) {
            verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/"),
                    eq(java.util.Set.of(com.sitemonitor.service.EscalationService.TYPE_KEYWORD_CHANGED)),
                    eq("Sistem (değişim ayarı değişti)"),
                    argThat((java.util.Map<String, Object> ctx) -> ctx != null && Long.valueOf(id).equals(ctx.get("monitor_id"))));
        }

        @Test
        @DisplayName("H4#3: değişim açıkken İSTEK tanımı değişince (yöntem / gövde, yönlendirme takibi) temel silinir + açık KEYWORD_CHANGED "
                + "sessizce kapanır; yalnız ad değişince dokunulmaz")
        void requestChangeResetsBaseline() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(201L, 5L);
            m.setChangeDetect(true);
            m.setChangeMask("DIGITS");
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/201").session(session("ADMIN")).contentType(JSON)
                            .content("{\"name\":\"yeni ad\"}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines, never()).delete(201L);
            mvc.perform(put("/api/monitoring/keyword/201").session(session("ADMIN")).contentType(JSON)
                            .content("{\"method\":\"POST\",\"requestBody\":\"{\\\"q\\\":1}\"}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines).delete(201L);
            verifyChangeAlarmClosedSilently(201L);
            org.mockito.Mockito.clearInvocations(keywordBaselines, escalationService);
            mvc.perform(put("/api/monitoring/keyword/201").session(session("ADMIN")).contentType(JSON)
                            .content("{\"followRedirects\":false}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines).delete(201L);
        }

        @Test
        @DisplayName("H4#3: değişim KAPALI → AÇIK geçişinde (kapalıyken kalmış) eski temel silinir; kapalı kalırken istek değişse dokunulmaz")
        void offToOnDeletesStaleBaseline() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(202L, 5L);
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/202").session(session("ADMIN")).contentType(JSON)
                            .content("{\"followRedirects\":false}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines, never()).delete(202L);
            mvc.perform(put("/api/monitoring/keyword/202").session(session("ADMIN")).contentType(JSON)
                            .content("{\"changeDetect\":true}"))
                    .andExpect(status().isOk());
            verify(keywordBaselines).delete(202L);
            assertThat(m.getChangeDetect()).isTrue();
        }

        @Test
        @DisplayName("H4#6: doğrulaması düşen (400) güncelleme duraklatma alarmlarını KAPATMAZ ve kaydetmez; geçerli duraklatma kayıttan "
                + "sonra kapatır")
        void invalidUpdateNeverClosesAlarms() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(203L, 5L);
            saveEchoes();
            mvc.perform(put("/api/monitoring/keyword/203").session(session("ADMIN")).contentType(JSON)
                            .content("{\"active\":false,\"timeoutMs\":90000}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("timeoutMs"));
            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(java.util.Collection.class), anyString(), any());
            verify(keywordMonitorRepo, never()).save(any(com.sitemonitor.model.KeywordMonitor.class));
            assertThat(m.getId()).isEqualTo(203L);
            // istek alanı doğrulaması (geçersiz yöntem) da aynı: kapatma yok (gerçekte kayıt her istekte veritabanından okunur —
            // 400 alan istekte bellekte değişen ayrık nesne kaydedilmez; test de taze nesne verir)
            stored(203L, 5L);
            mvc.perform(put("/api/monitoring/keyword/203").session(session("ADMIN")).contentType(JSON)
                            .content("{\"active\":false,\"method\":\"DELETE\"}"))
                    .andExpect(status().isBadRequest());
            verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(java.util.Collection.class), anyString(), any());
            verify(keywordMonitorRepo, never()).save(any(com.sitemonitor.model.KeywordMonitor.class));
            // geçerli duraklatma → kayıt + kapatma
            stored(203L, 5L);
            mvc.perform(put("/api/monitoring/keyword/203").session(session("ADMIN")).contentType(JSON)
                            .content("{\"active\":false}"))
                    .andExpect(status().isOk());
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(keywordMonitorRepo, escalationService);
            order.verify(keywordMonitorRepo).save(any(com.sitemonitor.model.KeywordMonitor.class));
            order.verify(escalationService).resolveOpenAlertsSilently(eq("https://shop.example.com/"), any(java.util.Collection.class),
                    eq("Sistem (izleme duraklatıldı)"), any());
        }

        @Test
        @DisplayName("H4#4: kural listesinden ÖNCEKİ geçmiş kaydı (rulesJson anahtarı yok) kural listeli izlemeye geri yüklenince kural "
                + "alanları atlanır (ayna bozulmaz) — skipped_fields [rules]; öteki alanlar geri döner")
        void legacySnapshotSkipsRuleFields() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(204L, 5L);
            String current = com.sitemonitor.service.keyword.rules.KeywordRules.toJson(
                    com.sitemonitor.service.keyword.rules.KeywordRules.parseRequest(new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(RULES, List.class)));
            m.setRulesJson(current);
            m.setKeyword("hata");
            m.setMatchOperator("LT");
            m.setMatchCount(2);
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(6L); r.setResourceKind("KEYWORD"); r.setResourceId(204L); r.setResourceName("kw-204");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L);
            r.setSnapshot("{\"keyword\":\"eski kelime\",\"matchOperator\":\"GTE\",\"matchCount\":3,\"caseSensitive\":true,"
                    + "\"intervalSeconds\":900}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 204L, 0)).thenReturn(Optional.of(r));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/204/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_fields[0]").value("rules"));
            assertThat(m.getRulesJson()).isEqualTo(current);
            assertThat(m.getKeyword()).isEqualTo("hata");
            assertThat(m.getMatchOperator()).isEqualTo("LT");
            assertThat(m.getMatchCount()).isEqualTo(2);
            assertThat(m.getCaseSensitive()).isFalse();
            assertThat(m.getIntervalSeconds()).isEqualTo(900);

            // kural listesiz izlemede eski kayıt bugünkü gibi geri yüklenir (atlama yok)
            com.sitemonitor.model.KeywordMonitor plain = stored(205L, 5L);
            com.sitemonitor.model.MonitorChangeLog r2 = new com.sitemonitor.model.MonitorChangeLog();
            r2.setId(7L); r2.setResourceKind("KEYWORD"); r2.setResourceId(205L); r2.setResourceName("kw-205");
            r2.setSeq(0); r2.setEventType("UPDATE"); r2.setTeamId(5L);
            r2.setSnapshot("{\"keyword\":\"eski kelime\",\"matchCount\":3}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 205L, 0)).thenReturn(Optional.of(r2));
            mvc.perform(post("/api/monitoring/changes/keyword/205/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skipped_fields").doesNotExist());
            assertThat(plain.getKeyword()).isEqualTo("eski kelime");
            assertThat(plain.getMatchCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("H4#3: geri yükleme istek tanımını değiştirirse (yönlendirme takibi) içerik temeli silinir + açık KEYWORD_CHANGED kapanır")
        void restoreRequestChangeResetsBaseline() throws Exception {
            com.sitemonitor.model.KeywordMonitor m = stored(206L, 5L);
            m.setChangeDetect(true);
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(8L); r.setResourceKind("KEYWORD"); r.setResourceId(206L); r.setResourceName("kw-206");
            r.setSeq(0); r.setEventType("UPDATE"); r.setTeamId(5L);
            r.setSnapshot("{\"followRedirects\":false,\"changeDetect\":true}");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("KEYWORD", 206L, 0)).thenReturn(Optional.of(r));
            saveEchoes();
            mvc.perform(post("/api/monitoring/changes/keyword/206/0/restore").session(session("ADMIN")))
                    .andExpect(status().isOk());
            assertThat(m.getFollowRedirects()).isFalse();
            verify(keywordBaselines).delete(206L);
            verifyChangeAlarmClosedSilently(206L);
        }

        @Test
        @DisplayName("H4#3: liste satırının change_baseline'ı istek tanımına bağlı — başka URL'yle alınmış temel gösterilmez")
        void listBaselineFollowsRequest() throws Exception {
            com.sitemonitor.model.KeywordMonitor a = stored(207L, 5L);
            a.setChangeDetect(true);
            when(keywordMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a));
            when(keywordResultRepo.findLatestPerMonitor()).thenReturn(List.of());
            com.sitemonitor.model.KeywordMonitor old = stored(299L, 5L);
            old.setChangeDetect(true);
            old.setUrl("https://shop.example.com/eski");
            com.sitemonitor.model.KeywordChangeBaseline base = new com.sitemonitor.model.KeywordChangeBaseline();
            base.setMonitorId(207L); base.setTakenAt("2026-11-01T06:00:00"); base.setSource("AUTO"); base.setFingerprint("f");
            base.setSpecHash(com.sitemonitor.service.keyword.content.KeywordChangeDetector.specHashFor(old, null));
            when(keywordBaselines.byMonitorIds(any())).thenReturn(java.util.Map.of(207L, base));
            mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].change_baseline").value(org.hamcrest.Matchers.nullValue()));
            base.setSpecHash(com.sitemonitor.service.keyword.content.KeywordChangeDetector.specHashFor(a, null));
            mvc.perform(get("/api/monitoring/keyword").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data[0].change_baseline.source").value("AUTO"));
        }
    }

    // ── İ3 §15 (2026-12-03): HTTP API doğrulama kuralları ─────────────────────────────────────────────
    @org.junit.jupiter.api.Nested
    class HttpApiRulesI3 {
        private org.mockito.ArgumentCaptor<com.sitemonitor.model.HttpMonitor> saveCaptor() {
            when(httpMonitorRepo.existsDuplicate(anyString(), any(), any())).thenReturn(false);
            when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class)))
                    .thenAnswer(a -> { com.sitemonitor.model.HttpMonitor h = a.getArgument(0); if (h.getId() == null) h.setId(77L); return h; });
            return org.mockito.ArgumentCaptor.forClass(com.sitemonitor.model.HttpMonitor.class);
        }

        @Test
        @DisplayName("POST /http: kural listesi rules_json'a yazılır, eski iki alan boş; yanıt etkin listeyi döner")
        void create_rulesList_persisted() throws Exception {
            var cap = saveCaptor();
            mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"groupName\":\"G\",\"tags\":\"t\",\"url\":\"https://api.example.com/h\",\"teamId\":3,"
                            + "\"ruleLogic\":\"OR\",\"rules\":[{\"kind\":\"JSON\",\"path\":\"$.status\",\"op\":\"EQ\",\"value\":\"UP\"},"
                            + "{\"kind\":\"HEADER\",\"name\":\"X-Cache\"}]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rules.length()").value(2))
                    .andExpect(jsonPath("$.data.rules[1].kind").value("HEADER"))
                    .andExpect(jsonPath("$.data.rule_logic").value("OR"));
            verify(httpMonitorRepo).save(cap.capture());
            assertThat(cap.getValue().getRulesJson()).contains("X-Cache");
            assertThat(cap.getValue().getRuleLogic()).isEqualTo("OR");
            assertThat(cap.getValue().getJsonPath()).isNull();
        }

        @Test
        @DisplayName("POST /http: tek JSON = kuralı eski iki alana normalleşir (rules_json boş — eski pod aynı kararı verir)")
        void create_singleJsonRule_mirroredToLegacy() throws Exception {
            var cap = saveCaptor();
            mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"groupName\":\"G\",\"tags\":\"t\",\"url\":\"https://api.example.com/h\",\"teamId\":3,"
                            + "\"rules\":[{\"kind\":\"JSON\",\"path\":\"$.status\",\"op\":\"EQ\",\"value\":\"UP\"}]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rules[0].op").value("EQ"));
            verify(httpMonitorRepo).save(cap.capture());
            assertThat(cap.getValue().getRulesJson()).isNull();
            assertThat(cap.getValue().getJsonPath()).isEqualTo("$.status");
            assertThat(cap.getValue().getJsonExpected()).isEqualTo("UP");
        }

        @Test
        @DisplayName("POST /http: geçersiz kural 400 alan rules[N].value; HEAD + JSON kuralı 400 alan rules; kayıt yok")
        void create_invalid_400_withField() throws Exception {
            saveCaptor();
            mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"groupName\":\"G\",\"tags\":\"t\",\"url\":\"https://api.example.com/h\",\"teamId\":3,"
                            + "\"rules\":[{\"kind\":\"HEADER\",\"name\":\"X\"},{\"kind\":\"JSON\",\"path\":\"$.a\",\"op\":\"LT\",\"value\":\"hızlı\"}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("rules[1].value"));
            mvc.perform(post("/api/monitoring/http").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"groupName\":\"G\",\"tags\":\"t\",\"url\":\"https://api.example.com/h\",\"teamId\":3,\"method\":\"HEAD\","
                            + "\"rules\":[{\"kind\":\"SIZE\",\"max\":100},{\"kind\":\"HEADER\",\"name\":\"X\"}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("rules"));
            verify(httpMonitorRepo, never()).save(any(com.sitemonitor.model.HttpMonitor.class));
        }

        @Test
        @DisplayName("PUT /http: rules anahtarı yoksa kayıtlı kurallar korunur; yöntem HEAD'e dönerken gövde kuralı 400; boş liste temizler")
        void update_rulesKeptRejectedCleared() throws Exception {
            com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
            m.setId(8L); m.setUrl("https://api.example.com/h"); m.setTeamId(1L); m.setGroupName("G"); m.setTags("t"); m.setActive(true);
            m.setRulesJson("[{\"kind\":\"SIZE\",\"op\":\"RANGE\",\"max\":100},{\"kind\":\"HEADER\",\"name\":\"X\",\"op\":\"EXISTS\"}]");
            when(httpMonitorRepo.findById(8L)).thenReturn(Optional.of(m));
            when(httpMonitorRepo.save(any(com.sitemonitor.model.HttpMonitor.class))).thenAnswer(a -> a.getArgument(0));
            mvc.perform(put("/api/monitoring/http/8").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"name\":\"yeni\"}"))
                    .andExpect(status().isOk());
            assertThat(m.getRulesJson()).contains("SIZE");
            mvc.perform(put("/api/monitoring/http/8").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"method\":\"HEAD\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("rules"));
            mvc.perform(put("/api/monitoring/http/8").session(session("ADMIN"))
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"rules\":[]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rules.length()").value(0));
            assertThat(m.getRulesJson()).isNull();
            assertThat(m.getJsonPath()).isNull();
        }
    }

    @org.junit.jupiter.api.Nested
    @DisplayName("Değişiklik etkisi (R3 öneri 8): kapsam 404, yalnız UPDATE/RESTORE, alarm izni, eski / yeni anahtar")
    class ChangeImpactEndpoint {

        private com.sitemonitor.service.ChangeImpactService svc;
        private MonitoringController controller;

        @org.junit.jupiter.api.BeforeEach
        void wire() {
            controller = org.springframework.test.util.AopTestUtils.getTargetObject(applicationContext.getBean(MonitoringController.class));
            svc = org.mockito.Mockito.mock(com.sitemonitor.service.ChangeImpactService.class);
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "changeImpactService", svc);
            when(svc.impact(anyString(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                    .thenReturn(java.util.Map.of("state", "measured"));
        }

        @org.junit.jupiter.api.AfterEach
        void unwire() {
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "changeImpactService", null);
        }

        private void row(String event, Long team, String changes) {
            com.sitemonitor.model.MonitorChangeLog r = new com.sitemonitor.model.MonitorChangeLog();
            r.setId(1L); r.setResourceKind("HTTP"); r.setResourceId(11L); r.setSeq(2); r.setEventType(event);
            r.setTeamId(team); r.setChanges(changes); r.setCreatedAt("2026-12-01T10:25:00");
            when(changeLogRepo.findByResourceKindAndResourceIdAndSeq("HTTP", 11L, 2)).thenReturn(Optional.of(r));
        }

        private void http() {
            com.sitemonitor.model.HttpMonitor m = new com.sitemonitor.model.HttpMonitor();
            m.setId(11L); m.setName("Ödeme"); m.setUrl("https://yeni.example.com/"); m.setTeamId(5L); m.setActive(true);
            when(httpMonitorRepo.findById(11L)).thenReturn(Optional.of(m));
        }

        @Test
        @DisplayName("görülemeyen takımın satırı 404; ölçülen UPDATE eski + yeni anahtarla sorulur; alarm izni yoksa alarms_hidden")
        void scopeAndKeys() throws Exception {
            row("UPDATE", 5L, "{\"url\":{\"from\":\"https://eski.example.com/\",\"to\":\"https://yeni.example.com/\"}}");
            http();
            MockHttpSession other = sessionWithTeam("USER", 9L);
            other.setAttribute("viewTeamIds", List.of(9L));
            mvc.perform(get("/api/monitoring/changes/http/11/2/impact").session(other)).andExpect(status().isNotFound());

            mvc.perform(get("/api/monitoring/changes/http/11/2/impact").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("measured"))
                    .andExpect(jsonPath("$.data.alarms_hidden").value(true));
            var tc = org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.ChangeImpactService.Target.class);
            verify(svc).impact(eq("HTTP:11:2"), eq(java.time.Instant.parse("2026-12-01T10:25:00Z")), any(), tc.capture(), eq(false));
            assertThat(tc.getValue().rollupType()).isEqualTo("HTTP");
            assertThat(tc.getValue().rollupKey()).isEqualTo("11");
            assertThat(tc.getValue().alarmKeys()).containsExactly("https://yeni.example.com/", "https://eski.example.com/");
            assertThat(tc.getValue().owner()).containsEntry("monitor_id", 11L);
        }

        @Test
        @DisplayName("CREATE satırı ve silinmiş izleme ölçülmez (unsupported); servis yoksa 404")
        void unsupported() throws Exception {
            row("CREATE", 5L, null);
            mvc.perform(get("/api/monitoring/changes/http/11/2/impact").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data.state").value("unsupported"))
                    .andExpect(jsonPath("$.data.reason").value("event"));
            row("UPDATE", 5L, null);
            when(httpMonitorRepo.findById(11L)).thenReturn(Optional.empty());
            mvc.perform(get("/api/monitoring/changes/http/11/2/impact").session(session("ADMIN")))
                    .andExpect(jsonPath("$.data.state").value("unsupported"))
                    .andExpect(jsonPath("$.data.reason").value("monitor_gone"));
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "changeImpactService", null);
            mvc.perform(get("/api/monitoring/changes/http/11/2/impact").session(session("ADMIN"))).andExpect(status().isNotFound());
        }
    }

    @Test
    @DisplayName("changedKeyValues: from / to metinleri, bozuk JSON boş")
    void changedKeyValues_rule() {
        assertThat(MonitoringController.changedKeyValues("{\"host\":{\"from\":\"a\",\"to\":\"b\"}}", "host")).containsExactly("a", "b");
        assertThat(MonitoringController.changedKeyValues("{\"name\":{\"from\":\"a\"}}", "host")).isEmpty();
        assertThat(MonitoringController.changedKeyValues("{bozuk", "host")).isEmpty();
        assertThat(MonitoringController.changedKeyValues(null, "host")).isEmpty();
    }

    @org.junit.jupiter.api.Nested
    @DisplayName("SSH kuantum denetimi (paket K-B): yalnız istenince, port 22 TCP / BANNER, hiçbir şey saklanmaz")
    class SshPqEndpoint {

        private com.sitemonitor.model.PortMonitor port(int portNo, String protocol, Long teamId) {
            com.sitemonitor.model.PortMonitor m = new com.sitemonitor.model.PortMonitor();
            m.setId(31L); m.setName("bastion"); m.setHost("bastion.example.test"); m.setPort(portNo);
            m.setProtocol(protocol); m.setTeamId(teamId); m.setStandalone(true);
            when(portMonitorRepo.findById(31L)).thenReturn(Optional.of(m));
            return m;
        }

        @Test
        @DisplayName("başarı: kapı geçer, denetim dış bağlantıdan önce yazılır; yuvayı ölçüm bırakır (denetleyici değil); kontrol satırı yazılmaz")
        void success() throws Exception {
            com.sitemonitor.model.PortMonitor m = port(22, "TCP", 1L);
            m.setIpVersion("v4");
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.OK);
            java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
            r.put("kind", "ssh"); r.put("ssh_verdict", "PQ_HYBRID"); r.put("status", "ok");
            when(sshPqService.probeManual("bastion.example.test", 22, false, "v4")).thenReturn(r);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.ssh_verdict").value("PQ_HYBRID"))
                    .andExpect(jsonPath("$.data.monitor_id").value(31))
                    .andExpect(jsonPath("$.data.checked_at").exists());
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(auditService, sshPqService);
            order.verify(auditService).recordAction(eq("PQC_SSH_CHECK"), any(jakarta.servlet.http.HttpSession.class),
                    eq("PORT_MONITOR"), eq("31"), anyString(), isNull());
            order.verify(sshPqService).probeManual("bastion.example.test", 22, false, "v4");
            verify(sshPqService, never()).release();
            verify(portCheckRepo, never()).save(any());
        }

        @Test
        @DisplayName("izlemenin kendi vekil kararı (port denetiminin kuralı) geçirilir: vekil → viaProxy true; IP sürümü de")
        void monitorProxyDecisionAndIpVersionPassed() throws Exception {
            com.sitemonitor.model.PortMonitor m = port(22, "TCP", 1L);
            m.setUseProxy("ON");
            m.setIpVersion("v6");
            when(portChecker.proxyDecision("bastion.example.test", "TCP", "ON"))
                    .thenReturn(new com.sitemonitor.service.ProxyPolicyService.Decision(true, "monitor", true, false));
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.OK);
            java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
            r.put("kind", "ssh"); r.put("ssh_verdict", "UNKNOWN"); r.put("ssh_failure", "PROXY");
            when(sshPqService.probeManual("bastion.example.test", 22, true, "v6")).thenReturn(r);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.ssh_failure").value("PROXY"));
            verify(sshPqService).probeManual("bastion.example.test", 22, true, "v6");
            // NO_PROXY / OFF: karar doğrudan → viaProxy false
            when(portChecker.proxyDecision("bastion.example.test", "TCP", "ON"))
                    .thenReturn(new com.sitemonitor.service.ProxyPolicyService.Decision(false, "no_proxy", true, true));
            when(sshPqService.probeManual("bastion.example.test", 22, false, "v6")).thenReturn(r);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN"))).andExpect(status().isOk());
            verify(sshPqService).probeManual("bastion.example.test", 22, false, "v6");
        }

        @Test
        @DisplayName("ölçüm havuzu reddederse (BusyException) → 429 PQC_SSH_BUSY + Retry-After; denetleyici yuvayı ikinci kez bırakmaz")
        void poolRejectedIsBusy() throws Exception {
            port(22, "TCP", 1L);
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.OK);
            when(sshPqService.probeManual(anyString(), anyInt(), anyBoolean(), any()))
                    .thenThrow(new com.sitemonitor.service.crypto.SshPqService.BusyException());
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "5"))
                    .andExpect(jsonPath("$.code").value("PQC_SSH_BUSY"));
            verify(sshPqService, never()).release();
        }

        @Test
        @DisplayName("BANNER protokolü de açılır; denetim kaydı yazılamazsa yuva bırakılır, ölçüm başlamaz")
        void bannerAndReleaseWhenAuditFails() throws Exception {
            port(22, "BANNER", 1L);
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.OK);
            org.mockito.Mockito.doThrow(new IllegalStateException("x")).when(auditService).recordAction(eq("PQC_SSH_CHECK"),
                    any(jakarta.servlet.http.HttpSession.class), anyString(), any(), any(), any());
            try {
                mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")));
            } catch (Exception ignored) {
                // hata işleyicisine düşmese de önemli olan yuvanın bırakılması
            }
            verify(sshPqService).release();
            verify(sshPqService, never()).probeManual(anyString(), anyInt(), anyBoolean(), any());
        }

        @Test
        @DisplayName("port 22 dışı ya da HTTP protokolü → 400 PQC_SSH_NOT_SSH_PORT; yuva alınmaz")
        void notSshPort() throws Exception {
            port(443, "TCP", 1L);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PQC_SSH_NOT_SSH_PORT"));
            port(22, "HTTP", 1L);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PQC_SSH_NOT_SSH_PORT"));
            verify(sshPqService, never()).acquire(anyString());
            assertThat(MonitoringController.sshPqEligible(null)).isFalse();
        }

        @Test
        @DisplayName("görünmeyen izleme 404, görünen ama çalıştırılamayan 403; yok 404; denetim yazılmaz")
        void scope() throws Exception {
            port(22, "TCP", 2L);
            MockHttpSession u = sessionWithTeam("USER", 1L);
            u.setAttribute("viewTeamIds", List.of(1L));
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(u)).andExpect(status().isNotFound());
            u.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(2L)));
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(u)).andExpect(status().isForbidden());
            when(portMonitorRepo.findById(99L)).thenReturn(Optional.empty());
            mvc.perform(post("/api/monitoring/port/99/ssh-pq").session(session("ADMIN"))).andExpect(status().isNotFound());
            verify(sshPqService, never()).probeManual(anyString(), anyInt(), anyBoolean(), any());
            verify(auditService, never()).recordAction(eq("PQC_SSH_CHECK"), any(jakarta.servlet.http.HttpSession.class),
                    anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("dakika sınırı 429 RATE_LIMITED + Retry-After, pod yuvası dolu 429 PQC_SSH_BUSY, kapanış 503")
        void limits() throws Exception {
            port(22, "TCP", 1L);
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.RATE_LIMITED);
            when(sshPqService.retryAfterSeconds("u")).thenReturn(41L);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "41"))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED")).andExpect(jsonPath("$.retry_after_seconds").value(41));
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.BUSY);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("PQC_SSH_BUSY"));
            when(sshPqService.acquire("u")).thenReturn(com.sitemonitor.service.crypto.SshPqService.Gate.CLOSING);
            mvc.perform(post("/api/monitoring/port/31/ssh-pq").session(session("ADMIN")))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("PQC_SSH_UNAVAILABLE"));
            verify(sshPqService, never()).probeManual(anyString(), anyInt(), anyBoolean(), any());
            verify(sshPqService, never()).release();
        }
    }
}
