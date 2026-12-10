package com.sitemonitor.controller;

import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.AlertKeyOwnershipService;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.MaintenanceService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Tek tıkla bakım (İ1 madde 1, 2026-12-03): {@code POST /maintenance/quick/preview} salt okunur — {@code /quick}'in kapısını
 * (izin + hedef kapsamı) YAZMADAN sorar; etkilenen izlemeler okuyucunun gördükleriyle sınırlı; şu an bakımda olan pencereler.
 * {@code /quick} gövdesine eklenen isteğe bağlı {@code description} (≤ 500) da burada.
 */
@WebMvcTest(MaintenanceController.class)
class QuickMaintenancePreviewTest {

    @Autowired MockMvc mvc;

    @MockitoBean MaintenanceWindowRepository repo;
    @MockitoBean MaintenanceService maintenanceService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;
    @MockitoBean com.sitemonitor.service.MonitorHistoryService monitorHistory;
    @MockitoBean AlertKeyOwnershipService targetOwnership;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    static final String BODY = "{\"targets\":[{\"type\":\"http\",\"target\":\"https://a.example.com\",\"name\":\"Ana site\"}]}";

    @BeforeEach
    void setUp() {
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("maintenance.manage"), eq("edit"))).thenReturn(true);
        when(targetOwnership.ownerTeams(any())).thenReturn(Map.of("https://a.example.com", Set.of(5L)));
        when(repo.findByActiveTrue()).thenReturn(List.of());
    }

    private static MockHttpSession global() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "admin");
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    private static MockHttpSession teamAdmin(long team) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "po");
        s.setAttribute("systemRole", "TEAM_ADMIN");
        s.setAttribute("viewTeamIds", new ArrayList<>(List.of(team)));
        s.setAttribute("manageTeamIds", new ArrayList<>(List.of(team)));
        return s;
    }

    @Test
    @DisplayName("takımını yöneten: can_start + kapsamlı tavan (7 gün); hiçbir şey yazılmaz, denetlenmez")
    void canStartReadOnly() throws Exception {
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_start").value(true))
                .andExpect(jsonPath("$.data.max_minutes").value(7 * 1440))
                .andExpect(jsonPath("$.data.keys[0]").value("https://a.example.com"));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(global()).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.max_minutes").value(30 * 1440));
        verify(repo, never()).save(any());
        verify(maintenanceService, never()).refresh();
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("başka takımın hedefi → can_start false + reason scope + sunucu metni; izin yoksa reason permission")
    void blockedReasons() throws Exception {
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(9)).contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_start").value(false))
                .andExpect(jsonPath("$.data.reason").value("scope"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("a.example.com")));
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("maintenance.manage"), eq("edit"))).thenReturn(false);
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.can_start").value(false))
                .andExpect(jsonPath("$.data.reason").value("permission"));
    }

    @Test
    @DisplayName("etkilenen izlemeler: görülebilenler listelenir, görülemeyenler yalnız sayı; okunamazsa affected null + affected_error")
    void affectedMonitors() throws Exception {
        when(targetOwnership.monitorsOn(any(), anyInt())).thenReturn(List.of(
                new AlertKeyOwnershipService.KeyMonitor("https://a.example.com", "http", 11L, "Ana site", 5L),
                new AlertKeyOwnershipService.KeyMonitor("https://a.example.com", "keyword", 12L, "Başka takımın içerik izlemesi", 9L)));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.affected.length()").value(1))
                .andExpect(jsonPath("$.data.affected[0].id").value(11))
                .andExpect(jsonPath("$.data.affected[0].name").value("Ana site"))
                .andExpect(jsonPath("$.data.affected_total").value(1))
                .andExpect(jsonPath("$.data.hidden_count").value(1))
                .andExpect(jsonPath("$.data.affected_capped").value(false));
        when(targetOwnership.monitorsOn(any(), anyInt())).thenThrow(new RuntimeException("db"));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.affected").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.affected_error").value(true));
    }

    @Test
    @DisplayName("şu an bakımda: anahtarı kapsayan görünür aktif pencere + can_end (pencerenin takımını yöneten)")
    void activeWindows() throws Exception {
        MaintenanceWindow w = new MaintenanceWindow();
        w.setId(4L); w.setName("Gece çalışması"); w.setActive(true); w.setTeamId(5L); w.setAllMonitors(false);
        w.setStartAt(startedAnHourAgo()); w.setRecurrence("NONE"); w.setDurationMinutes(120);
        w.setTargetsJson("[{\"type\":\"http\",\"target\":\"https://a.example.com\",\"name\":\"Ana site\"}]");
        MaintenanceWindow unrelated = new MaintenanceWindow();
        unrelated.setId(5L); unrelated.setName("Başka"); unrelated.setActive(true); unrelated.setTeamId(5L); unrelated.setAllMonitors(false);
        unrelated.setTargetsJson("[{\"type\":\"http\",\"target\":\"https://b.example.com\",\"name\":\"B\"}]");
        when(repo.findByActiveTrue()).thenReturn(List.of(w, unrelated));
        when(maintenanceService.activeEndAt(any(), any())).thenReturn(Instant.parse("2026-12-03T10:00:00Z"));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.active.length()").value(1))
                .andExpect(jsonPath("$.data.active[0].id").value(4))
                .andExpect(jsonPath("$.data.active[0].can_end").value(true));
        // Pencereyi göremeyen takım yöneticisi onu listede görmez
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(9)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.active.length()").value(0));
    }

    @Test
    @DisplayName("L2: can_end = \"bitir\" isteğinin kapısı — tek seferlik pencerenin hedefi başka takıma da aitse PUT kapsamdan "
            + "403 alır → false; tekrarlayan pencere duraklatılır (yalnız sahiplik) → true; global yönetici → true")
    void canEndFollowsTheEndRequestGate() throws Exception {
        String shared = "https://a.example.com";
        MaintenanceWindow oneOff = new MaintenanceWindow();
        oneOff.setId(4L); oneOff.setName("Tek seferlik"); oneOff.setActive(true); oneOff.setTeamId(5L); oneOff.setAllMonitors(false);
        oneOff.setStartAt(startedAnHourAgo()); oneOff.setRecurrence("NONE"); oneOff.setDurationMinutes(120);
        oneOff.setTargetsJson("[{\"type\":\"http\",\"target\":\"" + shared + "\",\"name\":\"Ana site\"}]");
        MaintenanceWindow weekly = new MaintenanceWindow();
        weekly.setId(6L); weekly.setName("Haftalık"); weekly.setActive(true); weekly.setTeamId(5L); weekly.setAllMonitors(false);
        weekly.setStartAt("2026-11-26T08:00:00"); weekly.setRecurrence("WEEKLY"); weekly.setDurationMinutes(120);
        weekly.setTargetsJson(oneOff.getTargetsJson());
        when(repo.findByActiveTrue()).thenReturn(List.of(oneOff, weekly));
        when(maintenanceService.activeEndAt(any(), any())).thenReturn(Instant.now().plusSeconds(600));

        // Anahtar 5 ile birlikte 9. takıma da ait: 5'i yöneten pencereyi görür ama kısaltma PUT'u requireWindowScope'tan döner
        when(targetOwnership.ownerTeams(any())).thenReturn(Map.of(shared, Set.of(5L, 9L)));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active.length()").value(2))
                .andExpect(jsonPath("$.data.active[0].id").value(4))
                .andExpect(jsonPath("$.data.active[0].can_end").value(false))
                .andExpect(jsonPath("$.data.active[1].id").value(6))
                .andExpect(jsonPath("$.data.active[1].can_end").value(true));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(global()).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.active[0].can_end").value(true))
                .andExpect(jsonPath("$.data.active[1].can_end").value(true));

        // Yalnız 5'e ait → kısaltma da geçer
        when(targetOwnership.ownerTeams(any())).thenReturn(Map.of(shared, Set.of(5L)));
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.active[0].can_end").value(true));

        // "Tüm izlemeler" tek seferlik pencere: global olmayan yazar kısaltamaz (requireWindowScope 403)
        oneOff.setAllMonitors(true);
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(teamAdmin(5)).contentType("application/json").content(BODY))
                .andExpect(jsonPath("$.data.active[0].can_end").value(false));
        verify(repo, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("hedef yok ya da 20'den fazla → 400 targets")
    void targetBounds() throws Exception {
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(global()).contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("targets"));
        StringBuilder sb = new StringBuilder("{\"targets\":[");
        for (int i = 0; i < 21; i++) sb.append(i == 0 ? "" : ",").append("{\"type\":\"http\",\"target\":\"https://x").append(i).append(".example.com\"}");
        mvc.perform(post("/api/monitoring/maintenance/quick/preview").session(global()).contentType("application/json").content(sb + "]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("/quick notu: kaydedilir (kırpılmış); boşsa yazılmaz (eski gövde aynı); 500'ü aşarsa 400 description, pencere yok")
    void quickDescription() throws Exception {
        when(repo.save(any(MaintenanceWindow.class))).thenAnswer(inv -> { MaintenanceWindow w = inv.getArgument(0); w.setId(3L); return w; });
        mvc.perform(post("/api/monitoring/maintenance/quick").session(teamAdmin(5)).contentType("application/json")
                        .content("{\"minutes\":30,\"description\":\"  sürüm geçişi  \",\"targets\":[{\"type\":\"http\",\"target\":\"https://a.example.com\"}]}"))
                .andExpect(status().isOk());
        ArgumentCaptor<MaintenanceWindow> cap = ArgumentCaptor.forClass(MaintenanceWindow.class);
        verify(repo).save(cap.capture());
        assertThat(cap.getValue().getDescription()).isEqualTo("sürüm geçişi");

        clearInvocations(repo);
        mvc.perform(post("/api/monitoring/maintenance/quick").session(teamAdmin(5)).contentType("application/json")
                        .content("{\"minutes\":30,\"targets\":[{\"type\":\"http\",\"target\":\"https://a.example.com\"}]}"))
                .andExpect(status().isOk());
        verify(repo).save(cap.capture());
        assertThat(cap.getValue().getDescription()).isNull();

        clearInvocations(repo);
        mvc.perform(post("/api/monitoring/maintenance/quick").session(teamAdmin(5)).contentType("application/json")
                        .content("{\"minutes\":30,\"description\":\"" + "x".repeat(501) + "\",\"targets\":[{\"type\":\"http\",\"target\":\"https://a.example.com\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("description"));
        verify(repo, never()).save(any());
    }

    /** Tek seferlik pencere 1 saat önce başladı (UTC, bölgesiz, saniye hassasiyeti — startAt biçimi). Sabit bir tarih yazmayın: "bitir"
     *  kapısı geçen süreyi ŞİMDİYE göre hesaplar ve kapsamlı yöneticinin 7 günlük tavanını geçince can_end false olur
     *  (2026-12-10: sabit 2026-12-03 başlangıcı testi o tarihten 7 gün sonra kırdı). */
    private static String startedAnHourAgo() {
        return java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
    }
}
