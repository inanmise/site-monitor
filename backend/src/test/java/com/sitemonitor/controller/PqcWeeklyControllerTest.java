package com.sitemonitor.controller;

import com.sitemonitor.model.Team;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcWeeklySummaryService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum haftalık takım özeti ayar ucu (paket G1): okuma = takım görüş kapsamı (global görüntüleyici tümü), yazma = takım
 * yöneticisi ya da global yönetici; görünmeyen takım 404, görünen ama yönetilmeyen 403; katı doğrulama; değişmeyen kayıt
 * denetlenmez.
 */
@WebMvcTest(PqcWeeklyController.class)
class PqcWeeklyControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcWeeklySummaryService weekly;
    @MockitoBean PermissionService permissionService;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    private static Team team(long id, String name) {
        Team t = new Team();
        t.setId(id);
        t.setName(name);
        t.setActive(true);
        return t;
    }

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && !"ok".equals(s.getAttribute("perm"))),
                        eq("inventory.list"), eq("view"));
        when(teamRepo.findByActiveTrueOrderByNameAsc()).thenReturn(List.of(team(1, "Ödeme"), team(2, "Kanal"), team(3, "Ağ")));
        when(teamRepo.findById(anyLong())).thenAnswer(inv -> {
            long id = inv.getArgument(0);
            return id <= 3 ? Optional.of(team(id, "T" + id)) : Optional.empty();
        });
        when(weekly.views(anyCollection())).thenAnswer(inv -> {
            Map<Long, PqcWeeklySummaryService.View> m = new LinkedHashMap<>();
            for (Object o : (java.util.Collection<?>) inv.getArgument(0)) {
                long id = (Long) o;
                m.put(id, new PqcWeeklySummaryService.View(id, false, true, true, 1, "09:00", null, null));
            }
            return m;
        });
        when(weekly.view(anyLong())).thenAnswer(inv ->
                new PqcWeeklySummaryService.View(inv.getArgument(0), false, true, true, 1, "09:00", null, null));
        when(weekly.recentNotices(anyCollection(), any())).thenReturn(Map.of());
        when(weekly.save(anyLong(), any(), any(), any())).thenReturn(List.of("enabled"));
    }

    private MockHttpSession session(String role, List<Long> view, List<Long> manage) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", role);
        if (view != null) s.setAttribute("viewTeamIds", view);
        if (manage != null) s.setAttribute("manageTeamIds", manage);
        s.setAttribute("perm", "ok");
        return s;
    }

    @Test
    @DisplayName("oturumsuz 401; izin yoksa 403, servis çağrılmaz")
    void gates() throws Exception {
        mvc.perform(get("/api/pqc/weekly")).andExpect(status().isUnauthorized());
        MockHttpSession s = session("USER", List.of(1L), List.of());
        s.removeAttribute("perm");
        mvc.perform(get("/api/pqc/weekly").session(s)).andExpect(status().isForbidden());
        verifyNoInteractions(weekly);
    }

    @Test
    @DisplayName("liste: yalnız görülen takımlar, yönetilen önce, can_edit yönetime göre; global görüntüleyici tümünü görür")
    void listScope() throws Exception {
        mvc.perform(get("/api/pqc/weekly").session(session("TEAM_ADMIN", List.of(1L, 2L), List.of(2L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teams.length()").value(2))
                .andExpect(jsonPath("$.data.teams[0].team_id").value(2))
                .andExpect(jsonPath("$.data.teams[0].can_edit").value(true))
                .andExpect(jsonPath("$.data.teams[1].team_id").value(1))
                .andExpect(jsonPath("$.data.teams[1].can_edit").value(false))
                .andExpect(jsonPath("$.data.teams[1].enabled").value(false))
                .andExpect(jsonPath("$.data.defaults.time").value("09:00"));
        mvc.perform(get("/api/pqc/weekly").session(session("AUDIT", null, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teams.length()").value(3))
                .andExpect(jsonPath("$.data.teams[0].can_edit").value(false));
    }

    @Test
    @DisplayName("yazma: görünmeyen ya da olmayan takım 404, görünen ama yönetilmeyen 403 — hiçbir şey yazılmaz")
    void writeScope() throws Exception {
        MockHttpSession member = session("USER", List.of(1L), List.of());
        mvc.perform(put("/api/pqc/weekly/2").session(member).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TEAM_NOT_FOUND"));
        mvc.perform(put("/api/pqc/weekly/99").session(session("ADMIN", null, null)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/pqc/weekly/1").session(member).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        verify(weekly, never()).save(anyLong(), any(), any(), any());
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("yönetici yazar, yalnız gönderilen alanlar geçer, değişiklik denetlenir; global yönetici her takımı yazar")
    void managerWrites() throws Exception {
        mvc.perform(put("/api/pqc/weekly/2").session(session("TEAM_ADMIN", List.of(2L), List.of(2L)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true,\"day\":3,\"time\":\"14:30\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.can_edit").value(true));
        verify(weekly).save(eq(2L), eq(new PqcWeeklySummaryService.Patch(true, null, null, 3, "14:30")), any(), any());
        verify(auditService).recordAction(eq("PQC_WEEKLY_SETTINGS_SAVE"), any(HttpSession.class), eq("TEAM"), eq("2"), anyString(), isNull());
        mvc.perform(put("/api/pqc/weekly/3").session(session("ADMIN", null, null)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mail\":false}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("değişmeyen kayıt denetlenmez")
    void unchangedNotAudited() throws Exception {
        when(weekly.save(anyLong(), any(), any(), any())).thenReturn(List.of());
        mvc.perform(put("/api/pqc/weekly/2").session(session("TEAM_ADMIN", List.of(2L), List.of(2L)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.changed").value(false));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("katı doğrulama: gün, saat, evet / hayır tipi ve açık özette iki kanal birden kapalı — alan adlı 400")
    void validation() throws Exception {
        MockHttpSession mgr = session("TEAM_ADMIN", List.of(2L), List.of(2L));
        for (String[] c : new String[][] {
                {"{\"day\":0}", "day"}, {"{\"day\":\"2\"}", "day"}, {"{\"time\":\"25:00\"}", "time"},
                {"{\"time\":930}", "time"}, {"{\"enabled\":\"yes\"}", "enabled"},
                {"{\"enabled\":true,\"mail\":false,\"push\":false}", "channels"}}) {
            mvc.perform(put("/api/pqc/weekly/2").session(mgr).contentType(MediaType.APPLICATION_JSON).content(c[0]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value(c[1]));
        }
        verify(weekly, never()).save(anyLong(), any(), any(), any());
    }
}
