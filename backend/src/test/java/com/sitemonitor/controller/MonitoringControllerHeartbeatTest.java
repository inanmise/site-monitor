package com.sitemonitor.controller;

import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.model.MonitorChangeLog;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.DnsCheckerService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.PortCheckerService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.heartbeat.HeartbeatKeys;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Nabız izleme (12. tür, 2026-11-26) — kimlikli API: oluşturma (anahtar YALNIZ bir kez + no-store), ad tekilliği, doğrulama
 * (yan etkiden önce), yetki matrisi (paylaşımlı takımda oluşturma / izinli kaynak değişikliği / anahtar yenileme yok), anahtar
 * yenileme CAS'ı, önceki anahtarı bitirme, duraklatma / devam kancaları, zamanlama değişikliğinde yalnız vade önbelleğinin
 * silinmesi, silme (alarm + olay), geri yüklemede anahtar ipucunun atlanması, önizleme, geçmiş ve zaman çizelgesi. Dilim
 * kurulumu sayfa hızı zamanlama testiyle aynı (+ nabız depoları ve yaşam döngüsü kancası).
 */
@WebMvcTest(MonitoringController.class)
@org.springframework.context.annotation.Import(com.sitemonitor.service.CheckHistoryService.class)
class MonitoringControllerHeartbeatTest {

    @Autowired MockMvc mvc;

    @MockitoBean com.sitemonitor.service.retention.RetentionService retentionService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;
    @MockitoBean com.sitemonitor.service.ActivityLogService activityLog;
    @MockitoBean com.sitemonitor.service.AuditService auditService;
    @MockitoBean MonitorHistoryService monitorHistory;
    @MockitoBean MonitorChangeLogRepository changeLogRepo;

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
    @MockitoBean com.sitemonitor.service.KeywordHeaderSecrets keywordHeaderSecrets;
    @MockitoBean KeywordResultRepository keywordResultRepo;
    @MockitoBean com.sitemonitor.service.KeywordCheckerService keywordChecker;
    @MockitoBean PingMonitorRepository pingMonitorRepo;
    @MockitoBean PingCheckRepository pingCheckRepo;
    @MockitoBean com.sitemonitor.service.PingCheckerService pingChecker;
    @MockitoBean HttpMonitorRepository httpMonitorRepo;
    @MockitoBean HttpCheckRepository httpCheckRepo;
    @MockitoBean com.sitemonitor.service.HttpCheckerService httpChecker;
    @MockitoBean DomainMonitorRepository domainMonitorRepo;
    @MockitoBean DomainCheckRepository domainCheckRepo;
    @MockitoBean com.sitemonitor.service.DomainExpiryReminderService domainReminders;
    @MockitoBean com.sitemonitor.service.DomainRenewalPlanService domainRenewalPlans;
    @MockitoBean com.sitemonitor.service.MonitoringTagService monitoringTags;
    @MockitoBean com.sitemonitor.service.DomainCheckerService domainChecker;
    @MockitoBean com.sitemonitor.service.PublicSuffixService publicSuffixService;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean EscalationService escalationService;
    @MockitoBean com.sitemonitor.service.PermanentDeletionService permanentDeletion;
    @MockitoBean com.sitemonitor.service.AppSettingsService appSettings;
    @MockitoBean com.sitemonitor.service.MonitoringOutageService monitoringOutageService;
    @MockitoBean com.sitemonitor.service.AlertKeyOwnershipService alertKeyOwnership;
    @MockitoBean AlertEventRepository alertEventRepo;
    @MockitoBean AppUserRepository appUserRepo;

    @MockitoBean com.sitemonitor.service.SchedulerService schedulerService;
    @MockitoBean PageMonitorRepository pageMonitorRepo;
    @MockitoBean PageCheckRepository pageCheckRepo;
    @MockitoBean PageResourceIssueRepository pageResourceIssueRepo;
    @MockitoBean com.sitemonitor.service.PageCheckerService pageChecker;
    @MockitoBean PageSpeedMonitorRepository pageSpeedMonitorRepo;
    @MockitoBean PageSpeedCheckRepository pageSpeedCheckRepo;
    @MockitoBean PageSpeedResourceRepository pageSpeedResourceRepo;
    @MockitoBean com.sitemonitor.service.PageSpeedCheckerService pageSpeedChecker;
    @MockitoBean ScriptedMonitorRepository scriptedMonitorRepo;
    @MockitoBean ScriptedCheckRepository scriptedCheckRepo;
    @MockitoBean ScriptedScriptVersionRepository scriptedVersionRepo;
    @MockitoBean ScriptedDraftRepository scriptedDraftRepo;
    @MockitoBean com.sitemonitor.service.ScriptedCheckerService scriptedChecker;
    @MockitoBean com.sitemonitor.service.ProxySettings proxySettings;
    @MockitoBean com.sitemonitor.service.SsrfGuard ssrfGuard;
    @MockitoBean com.sitemonitor.service.SecretCipher secretCipher;
    @MockitoBean NotificationGroupRepository notificationGroupRepo;
    @MockitoBean DbQueryMonitorRepository dbQueryMonitorRepo;
    @MockitoBean DbQueryCheckRepository dbQueryCheckRepo;
    @MockitoBean DbQueryAlertRowsRepository dbQueryAlertRowsRepo;
    @MockitoBean DbConnectionProfileRepository dbConnectionRepo;
    @MockitoBean com.sitemonitor.service.dbquery.DbQueryCheckerService dbQueryChecker;
    @MockitoBean com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendar;
    @MockitoBean com.sitemonitor.service.dbquery.DbQueryTestQuota dbQueryTestQuota;

    // Nabız izleme — denetleyici alanları required=false; dilimde sahte verilir
    @MockitoBean HeartbeatMonitorRepository heartbeatMonitorRepo;
    @MockitoBean HeartbeatEventRepository heartbeatEventRepo;
    @MockitoBean com.sitemonitor.service.heartbeat.HeartbeatLifecycle heartbeatLifecycle;
    @MockitoBean com.sitemonitor.service.heartbeat.HeartbeatSweep heartbeatSweep;
    @MockitoBean HeartbeatRejectionRepository heartbeatRejectionRepo;

    private static final Set<String> HB_TYPES = Set.copyOf(EscalationService.HEARTBEAT_ALERT_TYPES);

    @BeforeEach
    void setUp() {
        when(teamRepo.existsById(anyLong())).thenReturn(true);
        org.mockito.Mockito.lenient().when(retentionService.historyRetentionDays(anyString(), anyInt())).thenReturn(180);
        when(certificateService.domainTeamNameMap()).thenReturn(Map.of());
        when(certificateService.teamNamesById()).thenReturn(Map.of());
        when(monitoringGroupService.getOrCreateFor(any(), any(), any(), any())).thenAnswer(i -> i.getArgument(2));
        // Anahtar ucunun yönetici sınırı (saat) — varsayılan 24 sa
        org.mockito.Mockito.lenient().when(appSettings.getInt(eq("site.monitor.heartbeat.max-key-overlap-hours"), anyInt()))
                .thenReturn(24);
        org.mockito.Mockito.lenient().when(appSettings.getString(eq("site.monitor.app.base-url"), anyString())).thenReturn("");
        // Kayıt: kimliği yoksa 77 verir ve aynı nesneyi döner
        org.mockito.Mockito.lenient().when(heartbeatMonitorRepo.save(any(HeartbeatMonitor.class))).thenAnswer(a -> {
            HeartbeatMonitor m = a.getArgument(0);
            if (m.getId() == null) m.setId(77L);
            return m;
        });
    }

    // ── Oturumlar ────────────────────────────────────────────────────────────

    private static MockHttpSession admin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "yonetici");
        s.setAttribute("displayName", "Yönetici Kişi");
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    /** Takım 5'in ÜYESİ (yönetici değil): düzenler, silemez. */
    private static MockHttpSession member5() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "uye");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("teamId", 5L);
        s.setAttribute("viewTeamIds", List.of(5L));
        s.setAttribute("memberTeamIds", List.of(5L));
        s.setAttribute("manageTeamIds", List.of());
        return s;
    }

    /** Takım 9'un üyesi; takım 2'ye EDIT paylaşımı (VIEW / EXECUTE / EDIT birikimli). */
    private static MockHttpSession grantEditOn2() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "paylasimli");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("teamId", 9L);
        s.setAttribute("viewTeamIds", List.of(9L));
        s.setAttribute("memberTeamIds", List.of(9L));
        s.setAttribute("manageTeamIds", List.of());
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new ArrayList<>(List.of(2L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, new ArrayList<>(List.of(2L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EDIT, new ArrayList<>(List.of(2L)));
        return s;
    }

    private static HeartbeatMonitor mon(long id, long teamId) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(id);
        m.setName("nabiz-" + id);
        m.setActive(true);
        m.setTeamId(teamId);
        m.setGroupName("Gece işleri");
        m.setTags("yedek");
        m.setIntervalSeconds(3600);
        m.setGraceSeconds(300);
        m.setPublicId("hb_AAAAAAAAAAAAAAAAAAAAA" + id);
        m.setKeyHash("saklanan-ozet-" + id);
        m.setKeyHint("hbk_…ab12");
        m.setArmedMs(System.currentTimeMillis() - 60_000L);
        return m;
    }

    private static final String CREATE_BASE = "\"name\":\"gece-yedegi\",\"groupName\":\"Gece işleri\",\"tags\":\"yedek\","
            + "\"teamId\":5,\"intervalSeconds\":3600,\"grace_seconds\":300";

    private MvcResult postJson(String url, String json, MockHttpSession s) throws Exception {
        return mvc.perform(post(url).session(s).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    private MvcResult putJson(String url, String json, MockHttpSession s) throws Exception {
        return mvc.perform(put(url).session(s).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    // ── Oluşturma ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("oluşturma: anahtar YALNIZ bu yanıtta bir kez döner (no-store); saklanan özet anahtarın özetidir, yanıtta / denetimde özet yok")
    void create_returnsKeyOnceNoStore() throws Exception {
        when(secretCipher.encrypt(anyString())).thenReturn("enc:v1:olusturma-kopyasi");
        MvcResult r = postJson("/api/monitoring/heartbeat", "{" + CREATE_BASE + "}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        String body = r.getResponse().getContentAsString();

        ArgumentCaptor<HeartbeatMonitor> saved = ArgumentCaptor.forClass(HeartbeatMonitor.class);
        verify(heartbeatMonitorRepo).save(saved.capture());
        HeartbeatMonitor m = saved.getValue();
        String key = com.jayway.jsonpath.JsonPath.read(body, "$.data.key");
        assertThat(key).startsWith(HeartbeatKeys.KEY_PREFIX);
        assertThat(m.getKeyHash()).isEqualTo(HeartbeatKeys.hash(key));
        assertThat(m.getKeyHint()).isEqualTo(HeartbeatKeys.hint(key));
        assertThat(m.getPublicId()).startsWith(HeartbeatKeys.PUBLIC_ID_PREFIX);
        assertThat(m.getArmedMs()).isNotNull();
        assertThat(m.getKeyCreatedByName()).isEqualTo("Yönetici Kişi");
        // Yeniden görüntüleme kopyası (2026-12-25): bu anahtarın şifrelisi saklanır, yanıtta / denetimde YOK
        assertThat(m.getKeyEnc()).isEqualTo("enc:v1:olusturma-kopyasi");
        verify(secretCipher).encrypt(key);
        assertThat(body).doesNotContain("enc:v1:olusturma-kopyasi");
        assertThat((Boolean) com.jayway.jsonpath.JsonPath.read(body, "$.data.key_viewable")).isTrue();
        // Özet hiçbir yanıtta yok; satır bayrakları: pasif tür → can_check false
        assertThat(body).doesNotContain(m.getKeyHash());
        assertThat((Boolean) com.jayway.jsonpath.JsonPath.read(body, "$.data.has_key")).isTrue();
        assertThat((Boolean) com.jayway.jsonpath.JsonPath.read(body, "$.data.can_check")).isFalse();
        assertThat((String) com.jayway.jsonpath.JsonPath.read(body, "$.data.ping_url"))
                .isEqualTo("/api/public/heartbeat/" + m.getPublicId());

        // Denetim / geçmiş: anahtar da özet de yazılmaz
        ArgumentCaptor<String> changes = ArgumentCaptor.forClass(String.class);
        verify(auditService).recordAction(eq("MONITOR_CREATE"), any(HttpSession.class), eq("HEARTBEAT_MONITOR"), eq("77"),
                eq("gece-yedegi"), changes.capture());
        assertThat(String.valueOf(changes.getValue())).doesNotContain(key).doesNotContain(m.getKeyHash())
                .doesNotContain("enc:v1:olusturma-kopyasi");
    }

    @Test
    @DisplayName("oluşturma: şifreleyici hata verirse anahtar yine üretilir, yalnız görüntüleme kopyası yok (key_viewable=false)")
    void create_encryptFails_keyStillWorks() throws Exception {
        when(secretCipher.encrypt(anyString())).thenThrow(new IllegalStateException("anahtar yok"));
        MvcResult r = postJson("/api/monitoring/heartbeat", "{" + CREATE_BASE + "}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String body = r.getResponse().getContentAsString();
        ArgumentCaptor<HeartbeatMonitor> saved = ArgumentCaptor.forClass(HeartbeatMonitor.class);
        verify(heartbeatMonitorRepo).save(saved.capture());
        assertThat(saved.getValue().getKeyHash()).isNotNull();
        assertThat(saved.getValue().getKeyEnc()).isNull();
        assertThat((String) com.jayway.jsonpath.JsonPath.read(body, "$.data.key")).startsWith(HeartbeatKeys.KEY_PREFIX);
        assertThat((Boolean) com.jayway.jsonpath.JsonPath.read(body, "$.data.key_viewable")).isFalse();
    }

    @Test
    @DisplayName("oluşturma: generate_key=false → anahtar üretilmez, yanıtta key alanı YOK (CSV yazıcısı yolu)")
    void create_withoutKey() throws Exception {
        MvcResult r = postJson("/api/monitoring/heartbeat", "{" + CREATE_BASE + ",\"generate_key\":false,\"active\":false}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String body = r.getResponse().getContentAsString();
        assertThat(body).doesNotContain("\"key\":");
        ArgumentCaptor<HeartbeatMonitor> saved = ArgumentCaptor.forClass(HeartbeatMonitor.class);
        verify(heartbeatMonitorRepo).save(saved.capture());
        assertThat(saved.getValue().getKeyHash()).isNull();
        assertThat(saved.getValue().getActive()).isFalse();
        assertThat((Boolean) com.jayway.jsonpath.JsonPath.read(body, "$.data.has_key")).isFalse();
    }

    @Test
    @DisplayName("oluşturma: ad TÜM takımlarda tekil → 409 DUPLICATE_RECORD alan name; kayıt YOK")
    void create_duplicateName_409() throws Exception {
        when(heartbeatMonitorRepo.existsDuplicateName(eq("gece-yedegi"), any())).thenReturn(true);
        MvcResult r = postJson("/api/monitoring/heartbeat", "{" + CREATE_BASE + "}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        String body = r.getResponse().getContentAsString();
        assertThat(body).contains("DUPLICATE_RECORD").contains("\"field\":\"name\"");
        verify(heartbeatMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("oluşturma: geçersiz alanlar yan etkiden ÖNCE topluca 400 (aralık, tolerans, çalışma süresi, kaynak[N])")
    void create_validation_400() throws Exception {
        MvcResult r = postJson("/api/monitoring/heartbeat",
                "{\"name\":\"x\",\"groupName\":\"G\",\"tags\":\"t\",\"teamId\":5,\"intervalSeconds\":30,\"grace_seconds\":10,"
                        + "\"max_runtime_seconds\":5,\"allowed_sources\":[\"10.0.0.0/24\",\"ornek.com\"]}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        String body = r.getResponse().getContentAsString();
        assertThat(body).contains("VALIDATION_FAILED").contains("interval_seconds").contains("grace_seconds")
                .contains("max_runtime_seconds").contains("allowed_sources[1]");
        verify(heartbeatMonitorRepo, never()).save(any());
        verify(auditService, never()).recordAction(anyString(), any(HttpSession.class), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("oluşturma: izinli kaynaklar kanonik JSON listesi olarak saklanır (/32 atılır, tekrar düşer)")
    void create_allowedSourcesNormalized() throws Exception {
        MvcResult r = postJson("/api/monitoring/heartbeat",
                "{" + CREATE_BASE + ",\"allowed_sources\":\"10.0.0.5/32, 10.0.0.5 192.168.0.0/16\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        ArgumentCaptor<HeartbeatMonitor> saved = ArgumentCaptor.forClass(HeartbeatMonitor.class);
        verify(heartbeatMonitorRepo).save(saved.capture());
        assertThat(saved.getValue().getAllowedSourcesJson()).isEqualTo("[\"10.0.0.5\",\"192.168.0.0/16\"]");
    }

    @Test
    @DisplayName("paylaşımla erişilen takımda oluşturma 403 (anahtar takımın kendisine aittir); kayıt YOK")
    void create_inGrantOnlyTeam_403() throws Exception {
        MvcResult r = postJson("/api/monitoring/heartbeat",
                "{\"name\":\"gece\",\"groupName\":\"G\",\"tags\":\"t\",\"teamId\":2,\"intervalSeconds\":3600}", grantEditOn2());
        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        verify(heartbeatMonitorRepo, never()).save(any());
    }

    // ── Liste ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("liste: kapsam süzülür, anahtar özeti hiç dönmez, can_rotate_key = kendi takım + düzenleme izni")
    void list_scopeAndFlags() throws Exception {
        when(heartbeatMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(mon(7L, 5L), mon(8L, 6L)));
        when(permissionService.allows(any(HttpSession.class), eq("monitoring.crud"), eq("edit"))).thenReturn(true);
        String body = mvc.perform(get("/api/monitoring/heartbeat").session(member5()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(7))
                .andExpect(jsonPath("$.data[0].can_check").value(false))
                .andExpect(jsonPath("$.data[0].can_edit").value(true))
                .andExpect(jsonPath("$.data[0].can_delete").value(false))
                .andExpect(jsonPath("$.data[0].can_rotate_key").value(true))
                .andExpect(jsonPath("$.data[0].can_reveal_key").value(true))
                .andExpect(jsonPath("$.data[0].key_viewable").value(false))   // bu sürümden önceki anahtar: kopya yok
                .andExpect(jsonPath("$.data[0].has_key").value(true))
                .andExpect(jsonPath("$.data[0].key_hint").value("hbk_…ab12"))
                .andExpect(jsonPath("$.data[0].state").value("WAITING"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("saklanan-ozet-").doesNotContain("\"key\":");
    }

    @Test
    @DisplayName("liste zarfı: alım sessizliği YALNIZ taze kararda üst düzeyde (ingest_silent + since); bayat / bilinmiyorsa alan YOK")
    void list_ingestSilenceEnvelope() throws Exception {
        when(heartbeatMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(mon(7L, 5L)));
        long since = java.time.Instant.parse("2026-12-02T09:30:00Z").toEpochMilli();
        // taze + sessiz → üst düzey alanlar (ön yüz `res.ingest_silent` / `res.ingest_silent_since` okur)
        when(heartbeatSweep.ingestSilence()).thenReturn(
                new com.sitemonitor.service.heartbeat.HeartbeatSweep.IngestSilence(true, "NO_PINGS", since, null, true));
        mvc.perform(get("/api/monitoring/heartbeat").session(member5()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ingest_silent").value(true))
                .andExpect(jsonPath("$.ingest_silent_since").value("2026-12-02T09:30:00"))
                .andExpect(jsonPath("$.data[0].ingest_silent").doesNotExist());
        // taze + sessiz değil → false, since yok
        when(heartbeatSweep.ingestSilence()).thenReturn(
                new com.sitemonitor.service.heartbeat.HeartbeatSweep.IngestSilence(false, null, null, null, true));
        mvc.perform(get("/api/monitoring/heartbeat").session(member5()))
                .andExpect(jsonPath("$.ingest_silent").value(false))
                .andExpect(jsonPath("$.ingest_silent_since").doesNotExist());
        // bayat karar (takipçi pod) → alan hiç yok ("sessiz değil" denmez)
        when(heartbeatSweep.ingestSilence()).thenReturn(
                new com.sitemonitor.service.heartbeat.HeartbeatSweep.IngestSilence(true, "NO_PINGS", since, null, false));
        mvc.perform(get("/api/monitoring/heartbeat").session(member5()))
                .andExpect(jsonPath("$.ingest_silent").doesNotExist())
                .andExpect(jsonPath("$.ingest_silent_since").doesNotExist());
    }

    @Test
    @DisplayName("liste: paylaşımla düzenleyen satırında can_rotate_key=false ve routing_locked=true")
    void list_grantRow_cannotRotate() throws Exception {
        when(heartbeatMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(mon(7L, 2L)));
        when(permissionService.allows(any(HttpSession.class), eq("monitoring.crud"), eq("edit"))).thenReturn(true);
        mvc.perform(get("/api/monitoring/heartbeat").session(grantEditOn2()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].can_edit").value(true))
                .andExpect(jsonPath("$.data[0].can_rotate_key").value(false))
                .andExpect(jsonPath("$.data[0].can_reveal_key").value(false))
                .andExpect(jsonPath("$.data[0].routing_locked").value(true));
    }

    // ── Güncelleme ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("güncelleme: zamanlama değişince YALNIZ vade önbelleği silinir (çapa / armed_ms dokunulmaz)")
    void update_scheduleChange_resetsDueOnly() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        long armed = m.getArmedMs();
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"intervalSeconds\":7200}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        verify(heartbeatLifecycle).scheduleChanged(7L);
        verify(heartbeatLifecycle, never()).activeChanged(anyLong(), anyBoolean());
        assertThat(m.getIntervalSeconds()).isEqualTo(7200);
        assertThat(m.getArmedMs()).isEqualTo(armed);
    }

    @Test
    @DisplayName("güncelleme: yalnız amaç değişince vade önbelleği SİLİNMEZ")
    void update_purposeOnly_noDueReset() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"purpose\":\"Gece 02:00 yedeği\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        verify(heartbeatLifecycle, never()).scheduleChanged(anyLong());
    }

    @Test
    @DisplayName("güncelleme: tolerans değişince de vade önbelleği silinir (erken sinyal penceresi toleranstan)")
    void update_graceChange_resetsDue() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"grace_seconds\":900}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        verify(heartbeatLifecycle).scheduleChanged(7L);
    }

    @Test
    @DisplayName("devam ettirme: activeChanged(id, true) — bekleme şimdiden başlar; alarm kapatılmaz")
    void update_resume_rearms() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setActive(false);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"active\":true}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        verify(heartbeatLifecycle).activeChanged(7L, true);
        verify(escalationService, never()).resolveOpenAlertsSilently(anyString(), any(), anyString(), any());
    }

    @Test
    @DisplayName("duraklatma: HEARTBEAT_* açık alarmları ESKİ adla sessizce kapanır (yalnız bu izlemenin)")
    void update_pause_closesAlarms() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"active\":false,\"name\":\"yeni-ad\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> owner = ArgumentCaptor.forClass(Map.class);
        verify(escalationService).resolveOpenAlertsSilently(eq("nabiz-7"), eq(HB_TYPES), anyString(), owner.capture());
        assertThat(owner.getValue()).containsEntry("monitor_id", 7L).containsEntry("team_id", 5L);
    }

    @Test
    @DisplayName("güncelleme: başka izlemenin adı → 409 DUPLICATE_RECORD; kayıt YOK")
    void update_duplicateName_409() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        when(heartbeatMonitorRepo.existsDuplicateName(eq("nabiz-8"), eq(7L))).thenReturn(true);
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"name\":\"nabiz-8\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        verify(heartbeatMonitorRepo, never()).save(any());
    }

    @Test
    @DisplayName("paylaşımla düzenleyen: izinli kaynakları DEĞİŞTİREMEZ (403); aynı değer gelirse düşer, diğer alan kaydolur")
    void update_grantWriter_sourcesLocked() throws Exception {
        HeartbeatMonitor m = mon(7L, 2L);
        m.setAllowedSourcesJson("[\"10.0.0.1\"]");
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MvcResult denied = putJson("/api/monitoring/heartbeat/7", "{\"allowed_sources\":[\"10.0.0.2\"]}", grantEditOn2());
        assertThat(denied.getResponse().getStatus()).isEqualTo(403);
        verify(heartbeatMonitorRepo, never()).save(any());

        MvcResult okResp = putJson("/api/monitoring/heartbeat/7",
                "{\"allowed_sources\":[\"10.0.0.1\"],\"purpose\":\"paylaşımla düzenlendi\"}", grantEditOn2());
        assertThat(okResp.getResponse().getStatus()).isEqualTo(200);
        assertThat(m.getAllowedSourcesJson()).isEqualTo("[\"10.0.0.1\"]");
        assertThat(m.getPurpose()).isEqualTo("paylaşımla düzenlendi");
    }

    @Test
    @DisplayName("güncelleme: görülemeyen izleme 404 (varlık sızmaz), görülebilir ama düzenlenemez 403")
    void update_scope() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 6L)));
        assertThat(putJson("/api/monitoring/heartbeat/7", "{\"purpose\":\"x\"}", member5()).getResponse().getStatus())
                .isEqualTo(404);
        MockHttpSession viewer = member5();
        viewer.setAttribute("viewTeamIds", List.of(5L, 6L));
        assertThat(putJson("/api/monitoring/heartbeat/7", "{\"purpose\":\"x\"}", viewer).getResponse().getStatus())
                .isEqualTo(403);
        verify(heartbeatMonitorRepo, never()).save(any());
    }

    // ── Anahtar ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("anahtar yenileme: eski özet üzerinden CAS, örtüşmede eski anahtar süresiyle geçer; no-store; denetimde anahtar / özet YOK")
    void rotate_ownTeam_casAuditHistory() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(secretCipher.encrypt(anyString())).thenReturn("enc:v1:sifreli-kopya");
        when(heartbeatMonitorRepo.rotateKeyIfHash(eq(7L), eq("saklanan-ozet-7"), anyString(), any(), anyString(), anyString(),
                anyString(), eq("saklanan-ozet-7"), anyLong())).thenReturn(1);
        MvcResult r = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":60,\"expected_hint\":\"hbk_…ab12\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        String body = r.getResponse().getContentAsString();
        String key = com.jayway.jsonpath.JsonPath.read(body, "$.data.key");
        assertThat(key).startsWith(HeartbeatKeys.KEY_PREFIX);
        assertThat((String) com.jayway.jsonpath.JsonPath.read(body, "$.data.key_hint")).isEqualTo(HeartbeatKeys.hint(key));
        assertThat((String) com.jayway.jsonpath.JsonPath.read(body, "$.data.prev_key_expires_at")).isNotNull();
        assertThat(body).doesNotContain("saklanan-ozet-7");
        // Yeni özet CAS'a gerçekten bu anahtarın özeti olarak gitti
        // Aynı CAS anahtarın şifreli görüntüleme kopyasını da yazar (2026-12-25); şifreleyiciye giden düz metin bu anahtar
        verify(heartbeatMonitorRepo).rotateKeyIfHash(eq(7L), eq("saklanan-ozet-7"), eq(HeartbeatKeys.hash(key)),
                eq("enc:v1:sifreli-kopya"), eq(HeartbeatKeys.hint(key)), anyString(), eq("Yönetici Kişi"), eq("saklanan-ozet-7"), anyLong());
        verify(secretCipher).encrypt(key);
        assertThat(body).doesNotContain("enc:v1:sifreli-kopya");

        ArgumentCaptor<String> changes = ArgumentCaptor.forClass(String.class);
        verify(auditService).recordAction(eq("HEARTBEAT_KEY_ROTATE"), any(HttpSession.class), eq("HEARTBEAT_MONITOR"),
                eq("7"), eq("nabiz-7"), changes.capture());
        assertThat(changes.getValue()).contains("overlap_minutes").contains("60")
                .doesNotContain(key).doesNotContain(HeartbeatKeys.hash(key)).doesNotContain("saklanan-ozet-7");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> before = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> after = ArgumentCaptor.forClass(Map.class);
        verify(monitorHistory).record(eq(MonitorHistoryService.HEARTBEAT), eq(7L), eq("nabiz-7"), eq(5L),
                eq(MonitorHistoryService.UPDATE), before.capture(), after.capture(), eq("Anahtar yenilendi"), any(HttpSession.class));
        assertThat(before.getValue()).containsOnlyKeys("keyHint").containsEntry("keyHint", "hbk_…ab12");
        assertThat(after.getValue()).containsOnlyKeys("keyHint").containsEntry("keyHint", HeartbeatKeys.hint(key));
    }

    @Test
    @DisplayName("anahtar yenileme: araya başkası girdiyse (CAS 0 satır) 409 HEARTBEAT_KEY_CHANGED + güncel ipucu")
    void rotate_casLost_409() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        when(heartbeatMonitorRepo.rotateKeyIfHash(anyLong(), anyString(), anyString(), any(), anyString(), anyString(), anyString(),
                any(), any())).thenReturn(0);
        MvcResult r = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":0}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(r.getResponse().getContentAsString()).contains("HEARTBEAT_KEY_CHANGED").contains("key_hint")
                .doesNotContain("hbk_" + "x");
        verify(auditService, never()).recordAction(eq("HEARTBEAT_KEY_ROTATE"), any(HttpSession.class), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    @DisplayName("anahtar yenileme: pencere açıldığındaki ipucu artık güncel değilse 409, CAS hiç denenmez")
    void rotate_expectedHintMismatch_409() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        MvcResult r = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":0,\"expected_hint\":\"hbk_…zzzz\"}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        verify(heartbeatMonitorRepo, never()).rotateKeyIfHash(anyLong(), anyString(), anyString(), any(), anyString(), anyString(),
                anyString(), any(), any());
    }

    @Test
    @DisplayName("anahtar yenileme: paylaşımla düzenleyen 403 HEARTBEAT_KEY_OWN_TEAM (kendi takımı değil)")
    void rotate_grantWriter_403() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 2L)));
        MvcResult r = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":0}", grantEditOn2());
        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        assertThat(r.getResponse().getContentAsString()).contains("HEARTBEAT_KEY_OWN_TEAM");
        verify(heartbeatMonitorRepo, never()).rotateKeyIfHash(anyLong(), anyString(), anyString(), any(), anyString(), anyString(),
                anyString(), any(), any());
        verify(heartbeatMonitorRepo, never()).setFirstKey(anyLong(), anyString(), any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("ilk anahtar: setFirstKey, örtüşme yok sayılır (önceki anahtar yok); takım üyesi kendi izlemesinde üretebilir")
    void rotate_firstKey() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setKeyHash(null);
        m.setKeyHint(null);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        when(heartbeatMonitorRepo.setFirstKey(eq(7L), anyString(), any(), anyString(), anyString(), anyString(), anyLong())).thenReturn(1);
        MvcResult r = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":1440}", member5());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String body = r.getResponse().getContentAsString();
        assertThat((Object) com.jayway.jsonpath.JsonPath.read(body, "$.data.prev_key_expires_at")).isNull();
        verify(heartbeatMonitorRepo, never()).rotateKeyIfHash(anyLong(), anyString(), anyString(), any(), anyString(), anyString(),
                anyString(), any(), any());
        verify(monitorHistory).record(eq(MonitorHistoryService.HEARTBEAT), eq(7L), anyString(), anyLong(),
                eq(MonitorHistoryService.UPDATE), any(), any(), eq("Anahtar oluşturuldu"), any(HttpSession.class));
        // İnceleme 2026-12-03: ilk anahtar izlemeyi ŞİMDİ yeniden kurar (eski oluşturma çapası sahte LATE açmasın)
        long before = System.currentTimeMillis() - 60_000L, after = System.currentTimeMillis() + 60_000L;
        verify(heartbeatMonitorRepo).setFirstKey(eq(7L), anyString(), any(), anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.longThat(v -> v >= before && v <= after));
    }

    @Test
    @DisplayName("anahtar yenileme: geçersiz örtüşme 400 overlap_minutes; yönetici sınırının üstü de 400")
    void rotate_badOverlap_400() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        MvcResult bad = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":30}", admin());
        assertThat(bad.getResponse().getStatus()).isEqualTo(400);
        assertThat(bad.getResponse().getContentAsString()).contains("overlap_minutes");
        when(appSettings.getInt(eq("site.monitor.heartbeat.max-key-overlap-hours"), anyInt())).thenReturn(1);
        MvcResult over = postJson("/api/monitoring/heartbeat/7/key", "{\"overlap_minutes\":1440}", admin());
        assertThat(over.getResponse().getStatus()).isEqualTo(400);
        verify(heartbeatMonitorRepo, never()).rotateKeyIfHash(anyLong(), anyString(), anyString(), any(), anyString(), anyString(),
                anyString(), any(), any());
    }

    @Test
    @DisplayName("önceki anahtarı bitir: revokePreviousKey + denetim; paylaşımla düzenleyen 403")
    void revokePrevious() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        when(heartbeatMonitorRepo.revokePreviousKey(7L)).thenReturn(1);
        mvc.perform(delete("/api/monitoring/heartbeat/7/key/previous").session(admin())).andExpect(status().isOk());
        verify(heartbeatMonitorRepo).revokePreviousKey(7L);
        verify(auditService).recordAction(eq("HEARTBEAT_KEY_PREVIOUS_REVOKE"), any(HttpSession.class), eq("HEARTBEAT_MONITOR"),
                eq("7"), eq("nabiz-7"), anyString());

        when(heartbeatMonitorRepo.findById(8L)).thenReturn(Optional.of(mon(8L, 2L)));
        mvc.perform(delete("/api/monitoring/heartbeat/8/key/previous").session(grantEditOn2())).andExpect(status().isForbidden());
        verify(heartbeatMonitorRepo, never()).revokePreviousKey(8L);
    }

    // ── Silme ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("silme: açık alarmlar sessizce kapanır, olaylar TOPLU silinir, izleme silinir")
    void delete_closesAlarmsAndEvents() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        mvc.perform(delete("/api/monitoring/heartbeat/7").session(admin())).andExpect(status().isOk());
        verify(escalationService).resolveOpenAlertsSilently(eq("nabiz-7"), eq(HB_TYPES), anyString(), any());
        verify(heartbeatEventRepo).deleteByMonitorId(7L);
        verify(heartbeatRejectionRepo).deleteByMonitorId(7L);
        verify(heartbeatMonitorRepo).delete(m);
    }

    @Test
    @DisplayName("silme: takım ÜYESİ (yönetici değil) 403; hiçbir şey silinmez")
    void delete_member_403() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        mvc.perform(delete("/api/monitoring/heartbeat/7").session(member5())).andExpect(status().isForbidden());
        verify(heartbeatEventRepo, never()).deleteByMonitorId(anyLong());
        verify(heartbeatMonitorRepo, never()).delete(any());
    }

    // ── Geri yükleme ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("geri yükleme: amaç döner, anahtar ipucu ATLANIR (anahtar yalnız anahtar ucuyla değişir)")
    void restore_skipsKeyHint() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setPurpose("yeni amaç");
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MonitorChangeLog row = new MonitorChangeLog();
        row.setResourceKind(MonitorHistoryService.HEARTBEAT);
        row.setResourceId(7L);
        row.setResourceName("nabiz-7");
        row.setSeq(3);
        row.setTeamId(5L);
        row.setSnapshot("{\"name\":\"nabiz-7\",\"purpose\":\"eski amaç\",\"keyHint\":\"hbk_…zzzz\"}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 7L, 3))
                .thenReturn(Optional.of(row));
        String body = mvc.perform(post("/api/monitoring/changes/heartbeat/7/3/restore").session(admin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("purpose").doesNotContain("\"keyHint\"");
        assertThat(m.getPurpose()).isEqualTo("eski amaç");
        assertThat(m.getKeyHint()).isEqualTo("hbk_…ab12");
        verify(heartbeatMonitorRepo).save(m);
        verify(heartbeatLifecycle, never()).scheduleChanged(anyLong());
    }

    @Test
    @DisplayName("geri yükleme: aralık dönerse vade önbelleği silinir; geçersiz (çok kısa) aralık 400, HİÇBİR ŞEY yazılmaz")
    void restore_schedule() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MonitorChangeLog row = new MonitorChangeLog();
        row.setResourceKind(MonitorHistoryService.HEARTBEAT);
        row.setResourceId(7L);
        row.setResourceName("nabiz-7");
        row.setSeq(4);
        row.setTeamId(5L);
        row.setSnapshot("{\"intervalSeconds\":7200}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 7L, 4))
                .thenReturn(Optional.of(row));
        mvc.perform(post("/api/monitoring/changes/heartbeat/7/4/restore").session(admin())).andExpect(status().isOk());
        verify(heartbeatLifecycle).scheduleChanged(7L);
        assertThat(m.getIntervalSeconds()).isEqualTo(7200);

        HeartbeatMonitor m2 = mon(8L, 5L);
        when(heartbeatMonitorRepo.findById(8L)).thenReturn(Optional.of(m2));
        MonitorChangeLog bad = new MonitorChangeLog();
        bad.setResourceKind(MonitorHistoryService.HEARTBEAT);
        bad.setResourceId(8L);
        bad.setResourceName("nabiz-8");
        bad.setSeq(1);
        bad.setTeamId(5L);
        bad.setSnapshot("{\"intervalSeconds\":10}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 8L, 1))
                .thenReturn(Optional.of(bad));
        mvc.perform(post("/api/monitoring/changes/heartbeat/8/1/restore").session(admin())).andExpect(status().isBadRequest());
        verify(heartbeatMonitorRepo, never()).save(m2);
    }

    // ── Önizleme / geçmiş / zaman çizelgesi ──────────────────────────────────

    @Test
    @DisplayName("zamanlama önizlemesi: 10 beklenen an + her biri için son an (tolerans gövdeden), tek uyarı listesi")
    void preview_deadlines() throws Exception {
        String body = mvc.perform(post("/api/monitoring/heartbeat/schedule-preview").session(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intervalSeconds\":3600,\"grace_seconds\":600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.next.length()").value(10))
                .andExpect(jsonPath("$.data.deadlines.length()").value(10))
                .andExpect(jsonPath("$.data.grace_seconds").value(600))
                .andReturn().getResponse().getContentAsString();
        String next0 = com.jayway.jsonpath.JsonPath.read(body, "$.data.next[0]");
        String dl0 = com.jayway.jsonpath.JsonPath.read(body, "$.data.deadlines[0]");
        long gap = java.time.Duration.between(java.time.LocalDateTime.parse(next0), java.time.LocalDateTime.parse(dl0)).getSeconds();
        assertThat(gap).isEqualTo(600);
        verify(auditService, never()).recordAction(anyString(), any(HttpSession.class), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("geçmiş: only=problem sorunlu olay sorgusunu kullanır; olay satırı tel biçiminde")
    void history_onlyProblem() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        HeartbeatEvent e = new HeartbeatEvent();
        e.setId(11L);
        e.setMonitorId(7L);
        e.setReceivedAt("2026-11-26T02:10:00");
        e.setSignal("FAIL");
        e.setOk(false);
        e.setLate(false);
        e.setExitCode(2);
        e.setMessage("disk dolu");
        when(heartbeatEventRepo.findProblemHistory(eq(7L), anyString(), anyString(), any()))
                .thenReturn(new PageImpl<>(List.of(e)));
        mvc.perform(get("/api/monitoring/heartbeat/7/history?only=problem&days=7").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].signal").value("FAIL"))
                .andExpect(jsonPath("$.data.items[0].exit_code").value(2))
                .andExpect(jsonPath("$.data.items[0].message").value("disk dolu"));
        verify(heartbeatEventRepo).findProblemHistory(eq(7L), anyString(), anyString(), any());
        verify(heartbeatEventRepo, never()).findHistory(anyLong(), anyString(), anyString(), any());
    }

    // ── Kimlik izi (2026-12-03 kararı): sinyal kaynağı IP'si / tarayıcısı IdentityMask kuralıyla ─────────────

    /** Kimlik izi görebilen oturum: AUDIT (global admin dışındaki tek rol). */
    private static MockHttpSession audit() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "denetci");
        s.setAttribute("systemRole", "AUDIT");
        return s;
    }

    private static final String SIGNAL_IP = "198.51.100.77";
    private static final String SIGNAL_UA = "GateCron/9.1 (yedek-sunucusu)";

    private void stubSignalHistory() {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        HeartbeatEvent e = new HeartbeatEvent();
        e.setId(21L);
        e.setMonitorId(7L);
        e.setReceivedAt("2026-11-26T02:04:10");
        e.setSignal("SUCCESS");
        e.setOk(true);
        e.setLate(false);
        e.setSourceIp(SIGNAL_IP);
        e.setUserAgent(SIGNAL_UA);
        when(heartbeatEventRepo.findHistory(eq(7L), anyString(), anyString(), any()))
                .thenAnswer(a -> new PageImpl<>(List.of(e), a.getArgument(3), 1));
    }

    @Test
    @DisplayName("geçmiş (JSON): sinyalin source_ip / user_agent'ı takım üyesine MASKELİ (anahtar yok + identity_masked), global admin / AUDIT'e açık")
    void history_identityTrace_maskedForMember() throws Exception {
        stubSignalHistory();
        String masked = mvc.perform(get("/api/monitoring/heartbeat/7/history?days=7").session(member5()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].signal").value("SUCCESS"))
                .andExpect(jsonPath("$.data.items[0].source_ip").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].user_agent").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].identity_masked").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(masked).doesNotContain(SIGNAL_IP).doesNotContain("GateCron");
        for (MockHttpSession viewer : List.of(admin(), audit())) {
            mvc.perform(get("/api/monitoring/heartbeat/7/history?days=7").session(viewer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].source_ip").value(SIGNAL_IP))
                    .andExpect(jsonPath("$.data.items[0].user_agent").value(SIGNAL_UA))
                    .andExpect(jsonPath("$.data.items[0].identity_masked").value(false));
        }
    }

    @Test
    @DisplayName("geçmiş (CSV): source_ip kolonu takım üyesinde BOŞ, global admin / AUDIT'te dolu — dışa aktarım aynı kuralla")
    void history_identityTrace_csv() throws Exception {
        stubSignalHistory();
        String masked = mvc.perform(get("/api/monitoring/heartbeat/7/history?days=7&format=csv").session(member5()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(masked).contains("source_ip").contains("SUCCESS").doesNotContain(SIGNAL_IP).doesNotContain("GateCron");
        for (MockHttpSession viewer : List.of(admin(), audit())) {
            String open = mvc.perform(get("/api/monitoring/heartbeat/7/history?days=7&format=csv").session(viewer))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(open).contains(SIGNAL_IP);
        }
    }

    @Test
    @DisplayName("liste: izlemenin last_source_ip'i takım üyesine MASKELİ (satır identity_masked), global admin / AUDIT'e açık")
    void list_identityTrace_lastSourceIp() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setLastSourceIp(SIGNAL_IP);
        when(heartbeatMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(m));
        String masked = mvc.perform(get("/api/monitoring/heartbeat").session(member5()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(7))
                .andExpect(jsonPath("$.data[0].last_source_ip").doesNotExist())
                .andExpect(jsonPath("$.data[0].identity_masked").value(true))
                .andExpect(jsonPath("$.identity_masked").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(masked).doesNotContain(SIGNAL_IP);
        for (MockHttpSession viewer : List.of(admin(), audit())) {
            mvc.perform(get("/api/monitoring/heartbeat").session(viewer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].last_source_ip").value(SIGNAL_IP))
                    .andExpect(jsonPath("$.identity_masked").value(false));
        }
    }

    @Test
    @DisplayName("tek satır yanıtı (güncelleme): last_source_ip takım üyesine MASKELİ, global admin'e açık — liste ile aynı kural")
    void update_identityTrace_lastSourceIp() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setLastSourceIp(SIGNAL_IP);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MvcResult member = putJson("/api/monitoring/heartbeat/7", "{\"purpose\":\"Gece 02:00 yedeği\"}", member5());
        assertThat(member.getResponse().getStatus()).isEqualTo(200);
        String body = member.getResponse().getContentAsString();
        assertThat(body).doesNotContain(SIGNAL_IP).contains("\"identity_masked\":true").contains("\"warnings\"");
        MvcResult adm = putJson("/api/monitoring/heartbeat/7", "{\"purpose\":\"Gece 03:00 yedeği\"}", admin());
        assertThat(adm.getResponse().getContentAsString()).contains(SIGNAL_IP);
    }

    @Test
    @DisplayName("zaman çizelgesi: gün 1 / 7 / 30'a kırpılır, görülemeyen izleme 403")
    void timeline_scope() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        when(heartbeatEventRepo.timelineRaw(eq(7L), anyString(), anyString(), anyInt())).thenReturn(List.of());
        mvc.perform(get("/api/monitoring/heartbeat/7/timeline?days=99").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isArray());
        when(heartbeatMonitorRepo.findById(8L)).thenReturn(Optional.of(mon(8L, 6L)));
        mvc.perform(get("/api/monitoring/heartbeat/8/timeline").session(member5())).andExpect(status().isForbidden());
    }

    /**
     * İnceleme 2026-12-25: sorgu EN YENİ satırları yeniden eskiye verir (tavan dolarsa eski satırlar düşer); denetleyici
     * listeyi eskiden yeniye çevirip çizelgeye verir — yuvalar zaman sırasında, en yeniler sonda.
     */
    @Test
    @DisplayName("zaman çizelgesi: yeniden eskiye okunan satırlar eskiden yeniye yuva olur")
    void timeline_newestRowsReversedToOldestFirst() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        long t1 = java.time.Instant.parse("2026-12-24T09:00:30Z").toEpochMilli();
        long t2 = java.time.Instant.parse("2026-12-24T10:00:30Z").toEpochMilli();
        List<Object[]> newestFirst = new ArrayList<>();
        newestFirst.add(new Object[] {t2, "FAIL", false, false, "2026-12-24T10:00:00", 1_000L, "r2"});
        newestFirst.add(new Object[] {t1, "SUCCESS", true, false, "2026-12-24T09:00:00", 2_000L, "r1"});
        when(heartbeatEventRepo.timelineRaw(eq(7L), anyString(), anyString(), anyInt())).thenReturn(newestFirst);
        mvc.perform(get("/api/monitoring/heartbeat/7/timeline?days=1").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].expected_at").value("2026-12-24T09:00:00"))
                .andExpect(jsonPath("$.data.items[0].outcome").value("on_time"))
                .andExpect(jsonPath("$.data.items[1].expected_at").value("2026-12-24T10:00:00"))
                .andExpect(jsonPath("$.data.items[1].outcome").value("failed"));
        verify(heartbeatEventRepo).timelineRaw(eq(7L), anyString(), anyString(),
                eq(com.sitemonitor.service.heartbeat.HeartbeatHistory.MAX_ROWS));
    }
    // ── H1 (2026-12-25): "çok kısa bitti" eşiği + reddedilen denemeler ─────────────────────────────

    @Test
    @DisplayName("en kısa süre: 0 / 86401 → 400 min_runtime_seconds; boş = temizlenir; geçerli değer kaydolur ve satırda döner")
    void update_minRuntime_validationAndSave() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        for (String bad : List.of("0", "86401", "-5")) {
            MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"min_runtime_seconds\":" + bad + "}", admin());
            assertThat(r.getResponse().getStatus()).isEqualTo(400);
            assertThat(r.getResponse().getContentAsString()).contains("min_runtime_seconds");
        }
        verify(heartbeatMonitorRepo, never()).save(any());
        MvcResult ok = putJson("/api/monitoring/heartbeat/7", "{\"min_runtime_seconds\":60}", admin());
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        assertThat(m.getMinRuntimeSeconds()).isEqualTo(60);
        assertThat(ok.getResponse().getContentAsString()).contains("\"min_runtime_seconds\":60");
        MvcResult cleared = putJson("/api/monitoring/heartbeat/7", "{\"min_runtime_seconds\":null}", admin());
        assertThat(cleared.getResponse().getStatus()).isEqualTo(200);
        assertThat(m.getMinRuntimeSeconds()).isNull();
    }

    @Test
    @DisplayName("en kısa süre ≥ en uzun süre → 400 min_runtime_seconds (iki yönden de: yalnız max değişse bile)")
    void update_minRuntime_notBelowMax_400() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setMaxRuntimeSeconds(600);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MvcResult r = putJson("/api/monitoring/heartbeat/7", "{\"min_runtime_seconds\":600}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(r.getResponse().getContentAsString()).contains("min_runtime_seconds");

        HeartbeatMonitor m2 = mon(8L, 5L);
        m2.setMinRuntimeSeconds(120);
        when(heartbeatMonitorRepo.findById(8L)).thenReturn(Optional.of(m2));
        MvcResult r2 = putJson("/api/monitoring/heartbeat/8", "{\"max_runtime_seconds\":90}", admin());
        assertThat(r2.getResponse().getStatus()).isEqualTo(400);
        assertThat(r2.getResponse().getContentAsString()).contains("min_runtime_seconds");
        verify(heartbeatMonitorRepo, never()).save(any());

        MvcResult both = putJson("/api/monitoring/heartbeat/7", "{\"min_runtime_seconds\":30,\"max_runtime_seconds\":900}", admin());
        assertThat(both.getResponse().getStatus()).isEqualTo(200);
        assertThat(m.getMinRuntimeSeconds()).isEqualTo(30);
        assertThat(m.getMaxRuntimeSeconds()).isEqualTo(900);
    }

    @Test
    @DisplayName("oluşturma: eşik verilmezse alan boş kalır (varsayılan kapalı = bugünkü davranış)")
    void create_minRuntimeDefaultsOff() throws Exception {
        MvcResult r = postJson("/api/monitoring/heartbeat", "{" + CREATE_BASE + "}", admin());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        ArgumentCaptor<HeartbeatMonitor> saved = ArgumentCaptor.forClass(HeartbeatMonitor.class);
        verify(heartbeatMonitorRepo, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        assertThat(saved.getValue().getMinRuntimeSeconds()).isNull();
    }

    @Test
    @DisplayName("geri yükleme: en kısa süre geçmiş anlık görüntüsünden döner")
    void restore_minRuntime() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setMinRuntimeSeconds(300);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MonitorChangeLog row = new MonitorChangeLog();
        row.setResourceKind(MonitorHistoryService.HEARTBEAT);
        row.setResourceId(7L);
        row.setResourceName("nabiz-7");
        row.setSeq(5);
        row.setTeamId(5L);
        row.setSnapshot("{\"minRuntimeSeconds\":45}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 7L, 5))
                .thenReturn(Optional.of(row));
        mvc.perform(post("/api/monitoring/changes/heartbeat/7/5/restore").session(admin())).andExpect(status().isOk());
        assertThat(m.getMinRuntimeSeconds()).isEqualTo(45);
        verify(heartbeatMonitorRepo).save(m);
    }

    @Test
    @DisplayName("geri yükleme (inceleme 2026-12-31): en kısa süre bugünkü en uzun süreden küçük değilse 400 min_runtime_seconds, HİÇBİR ŞEY yazılmaz")
    void restore_minRuntimeNotBelowMax_isRejected() throws Exception {
        HeartbeatMonitor m = mon(7L, 5L);
        m.setMinRuntimeSeconds(30);
        m.setMaxRuntimeSeconds(600);
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(m));
        MonitorChangeLog row = new MonitorChangeLog();
        row.setResourceKind(MonitorHistoryService.HEARTBEAT);
        row.setResourceId(7L);
        row.setResourceName("nabiz-7");
        row.setSeq(6);
        row.setTeamId(5L);
        // Eski kayıt: en uzun süre yokken en kısa süre 900 sn'ydi — bugünkü en uzun süre (600 sn) ile çelişir.
        row.setSnapshot("{\"minRuntimeSeconds\":900}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 7L, 6))
                .thenReturn(Optional.of(row));
        mvc.perform(post("/api/monitoring/changes/heartbeat/7/6/restore").session(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.field").value("min_runtime_seconds"));
        verify(heartbeatMonitorRepo, never()).save(any());
        verify(monitorHistory, never()).record(eq(MonitorHistoryService.HEARTBEAT), eq(7L), anyString(), any(),
                eq(MonitorHistoryService.RESTORE), any(), any(), any(), any());

        // Tersi: en uzun süre eski (daha kısa) değerine dönüyor ve bugünkü en kısa süreyle çelişiyor — aynı kural
        HeartbeatMonitor m2 = mon(8L, 5L);
        m2.setMinRuntimeSeconds(120);
        m2.setMaxRuntimeSeconds(3600);
        when(heartbeatMonitorRepo.findById(8L)).thenReturn(Optional.of(m2));
        MonitorChangeLog row2 = new MonitorChangeLog();
        row2.setResourceKind(MonitorHistoryService.HEARTBEAT);
        row2.setResourceId(8L);
        row2.setResourceName("nabiz-8");
        row2.setSeq(2);
        row2.setTeamId(5L);
        row2.setSnapshot("{\"maxRuntimeSeconds\":60}");
        when(changeLogRepo.findByResourceKindAndResourceIdAndSeq(MonitorHistoryService.HEARTBEAT, 8L, 2))
                .thenReturn(Optional.of(row2));
        mvc.perform(post("/api/monitoring/changes/heartbeat/8/2/restore").session(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("min_runtime_seconds"));
        verify(heartbeatMonitorRepo, never()).save(m2);
    }

    @Test
    @DisplayName("geçmiş: SHORT_RUN nedeni satırda döner; nedensiz satırda 'reason' anahtarı YOK (eski satırlar aynı)")
    void history_reasonField() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        HeartbeatEvent shortRun = new HeartbeatEvent();
        shortRun.setId(31L);
        shortRun.setMonitorId(7L);
        shortRun.setReceivedAt("2026-12-25T02:00:00");
        shortRun.setSignal("FAIL");
        shortRun.setOk(false);
        shortRun.setLate(false);
        shortRun.setReason(HeartbeatEvent.REASON_SHORT_RUN);
        HeartbeatEvent plain = new HeartbeatEvent();
        plain.setId(30L);
        plain.setMonitorId(7L);
        plain.setReceivedAt("2026-12-24T02:00:00");
        plain.setSignal("SUCCESS");
        plain.setOk(true);
        plain.setLate(false);
        when(heartbeatEventRepo.findHistory(eq(7L), anyString(), anyString(), any()))
                .thenAnswer(a -> new PageImpl<>(List.of(shortRun, plain), a.getArgument(3), 2));
        mvc.perform(get("/api/monitoring/heartbeat/7/history?days=7").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].reason").value("SHORT_RUN"))
                .andExpect(jsonPath("$.data.items[1].reason").doesNotExist());
    }

    private static com.sitemonitor.model.HeartbeatRejection rejection(long id, String reason) {
        com.sitemonitor.model.HeartbeatRejection r = new com.sitemonitor.model.HeartbeatRejection();
        r.setId(id);
        r.setMonitorId(7L);
        r.setRejectedAt("2026-12-25T09:0" + (id % 10) + ":00");
        r.setRejectedMs(1_800_000_000_000L + id);
        r.setReason(reason);
        r.setSignal("SUCCESS");
        r.setSourceIp(SIGNAL_IP);
        r.setUserAgent(SIGNAL_UA);
        return r;
    }

    @Test
    @DisplayName("reddedilen denemeler: en yeni 20 satır; IP / tarayıcı takım üyesine MASKELİ, global admin / AUDIT'e açık")
    void rejections_identityMasked() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 5L)));
        when(heartbeatRejectionRepo.findTop20ByMonitorIdOrderByIdDesc(7L))
                .thenReturn(List.of(rejection(2L, "KEY_INVALID"), rejection(1L, "KEY_IN_URL")));
        String masked = mvc.perform(get("/api/monitoring/heartbeat/7/rejections").session(member5()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].reason").value("KEY_INVALID"))
                .andExpect(jsonPath("$.data.items[0].source_ip").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].user_agent").doesNotExist())
                .andExpect(jsonPath("$.data.keep").value(20))
                .andExpect(jsonPath("$.identity_masked").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(masked).doesNotContain(SIGNAL_IP).doesNotContain("GateCron");
        for (MockHttpSession viewer : List.of(admin(), audit())) {
            mvc.perform(get("/api/monitoring/heartbeat/7/rejections").session(viewer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].source_ip").value(SIGNAL_IP))
                    .andExpect(jsonPath("$.data.items[0].user_agent").value(SIGNAL_UA))
                    .andExpect(jsonPath("$.identity_masked").value(false));
        }
    }

    @Test
    @DisplayName("reddedilen denemeler: görülemeyen izleme 404 (okuma yok), olmayan izleme 404")
    void rejections_scope() throws Exception {
        when(heartbeatMonitorRepo.findById(7L)).thenReturn(Optional.of(mon(7L, 6L)));
        mvc.perform(get("/api/monitoring/heartbeat/7/rejections").session(member5())).andExpect(status().isNotFound());
        when(heartbeatMonitorRepo.findById(9L)).thenReturn(Optional.empty());
        mvc.perform(get("/api/monitoring/heartbeat/9/rejections").session(admin())).andExpect(status().isNotFound());
        verify(heartbeatRejectionRepo, never()).findTop20ByMonitorIdOrderByIdDesc(anyLong());
    }

    @Test
    @DisplayName("liste: rejections_1h tek gruplu sorgudan (izlemesi olmayan 0); okunamazsa alan YOK (bilinmiyor ≠ 0)")
    void list_rejectionCounts() throws Exception {
        HeartbeatMonitor a = mon(7L, 5L);
        HeartbeatMonitor b = mon(8L, 5L);
        when(heartbeatMonitorRepo.findAllByOrderByNameAsc()).thenReturn(List.of(a, b));
        when(heartbeatRejectionRepo.countSince(anyLong())).thenReturn(List.<Object[]>of(new Object[]{7L, 4L}));
        mvc.perform(get("/api/monitoring/heartbeat").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].rejections_1h").value(4))
                .andExpect(jsonPath("$.data[1].rejections_1h").value(0));
        verify(heartbeatRejectionRepo).countSince(anyLong());

        when(heartbeatRejectionRepo.countSince(anyLong())).thenThrow(new org.springframework.dao.QueryTimeoutException("yavaş"));
        mvc.perform(get("/api/monitoring/heartbeat").session(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(7))
                .andExpect(jsonPath("$.data[0].rejections_1h").doesNotExist());
    }
}
