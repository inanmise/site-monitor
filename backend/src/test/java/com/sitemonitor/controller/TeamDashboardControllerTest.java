package com.sitemonitor.controller;

import com.sitemonitor.model.Team;
import com.sitemonitor.model.TeamDashboard;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.TeamDashboardService;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Takım panosu uçları (Kişisel Panom P-A, 2026-12-25): okuma = kendi takım kapsamı (erişim paylaşımı / 7/24 genişletmez),
 * yazma = {@code mydash.team_publish/edit} + takımı yönetmek; görünmeyen takım 404, görünen ama yönetilmeyen 403;
 * sürüm zorunlu, eski sürüm 409 + güncel sürüm; yalnız değişiklikte denetim kaydı.
 */
@WebMvcTest(TeamDashboardController.class)
class TeamDashboardControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean TeamDashboardService service;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    private static Team team(long id, String name, boolean active) {
        Team t = new Team();
        t.setId(id);
        t.setName(name);
        t.setActive(active);
        return t;
    }

    private static TeamDashboard row(long team, String name, long version) {
        TeamDashboard d = new TeamDashboard();
        d.setTeamId(team);
        d.setName(name);
        d.setLayoutJson("{\"v\":1,\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]}");
        d.setPublishedByName("Ayşe Yılmaz");
        d.setPublishedAt("2026-12-25T08:00:00");
        d.setVersion(version);
        return d;
    }

    @BeforeEach
    void setUp() {
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), anyString(), anyString())).thenReturn(true);
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team(7, "Dijital Kanallar", true)));
        when(teamRepo.findById(8L)).thenReturn(Optional.of(team(8, "Altyapı", true)));
        when(teamRepo.findById(9L)).thenReturn(Optional.of(team(9, "Pasif Ekip", false)));
        when(teamRepo.findAllById(any())).thenAnswer(inv -> {
            List<Team> out = new java.util.ArrayList<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) teamRepo.findById((Long) id).ifPresent(out::add);
            return out;
        });
        when(teamRepo.findAll()).thenReturn(List.of(team(7, "Dijital Kanallar", true), team(8, "Altyapı", true),
                team(9, "Pasif Ekip", false)));
    }

    /** Takım üyesi (USER): görüş kapsamı = kendi takımı; yönetim yok. */
    private static MockHttpSession member(long team) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "ayse");
        s.setAttribute("displayName", "Ayşe Yılmaz");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("teamId", team);
        return s;
    }

    /** Takım yöneticisi (TEAM_ADMIN): takımını yönetir. */
    private static MockHttpSession manager(long team) {
        MockHttpSession s = member(team);
        s.setAttribute("username", "mehmet");
        s.setAttribute("displayName", "Mehmet Kaya");
        s.setAttribute("systemRole", "TEAM_ADMIN");
        s.setAttribute("manageTeamIds", List.of(team));
        return s;
    }

    @Test
    @DisplayName("GET: üye kendi takımının yayındaki panosunu görür (salt okunur); paylaşım ile görülen takımın panosu gelmez")
    void list_memberOwnTeamOnly() throws Exception {
        MockHttpSession s = member(7);
        s.setAttribute("grantViewTeamIds", List.of(8L));   // paylaşım okuma kapsamını genişletmez
        when(service.forTeams(any())).thenAnswer(inv -> {
            Collection<?> ids = inv.getArgument(0);
            return ids.contains(8L) ? List.of(row(7, "Vardiya", 2), row(8, "Başkası", 0)) : List.of(row(7, "Vardiya", 2));
        });
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("mydash.team_publish"), eq("edit"))).thenReturn(false);
        mvc.perform(get("/api/mydash/team-dashboards").session(s))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].team_id").value(7))
                .andExpect(jsonPath("$.data.items[0].team_name").value("Dijital Kanallar"))
                .andExpect(jsonPath("$.data.items[0].version").value(3))
                .andExpect(jsonPath("$.data.items[0].published_at").value("2026-12-25T08:00:00Z"))
                .andExpect(jsonPath("$.data.items[0].layout.widgets[0].type").value("oncall"))
                .andExpect(jsonPath("$.data.items[0].can_manage").value(false))
                .andExpect(jsonPath("$.data.can_publish").value(false))
                .andExpect(jsonPath("$.data.manageable.length()").value(0))
                .andExpect(jsonPath("$.data.max_name").value(40));
    }

    @Test
    @DisplayName("GET: pasif takımın panosu listelenmez; yönetici yayınlayabileceği takımları ve sürümleri alır")
    void list_managerManageable() throws Exception {
        MockHttpSession s = manager(7);
        s.setAttribute("viewTeamIds", List.of(7L, 9L));
        s.setAttribute("manageTeamIds", List.of(7L, 9L));
        when(service.forTeams(any())).thenReturn(List.of(row(9, "Eski", 0)));
        mvc.perform(get("/api/mydash/team-dashboards").session(s))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.can_publish").value(true))
                .andExpect(jsonPath("$.data.manageable.length()").value(1))
                .andExpect(jsonPath("$.data.manageable[0].team_id").value(7))
                .andExpect(jsonPath("$.data.manageable[0].published").value(false))
                .andExpect(jsonPath("$.data.manageable[0].version").value(0));
    }

    @Test
    @DisplayName("GET: okuma izni yoksa 403")
    void list_noPermission() throws Exception {
        doThrow(new SecurityException("yok")).when(permissionService).require(any(jakarta.servlet.http.HttpSession.class),
                eq("mydash.team_publish"), eq("view"));
        mvc.perform(get("/api/mydash/team-dashboards").session(member(7))).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("PUT: görünmeyen takım 404; görünen ama yönetilmeyen 403; yazma izni yoksa 403; servis çağrılmaz")
    void publish_scopeMatrix() throws Exception {
        String body = "{\"name\":\"Pano\",\"layout\":{\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]},\"version\":0}";
        mvc.perform(put("/api/mydash/team-dashboards/8").session(manager(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TEAM_NOT_FOUND"));
        mvc.perform(put("/api/mydash/team-dashboards/7").session(member(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        when(teamRepo.findById(404L)).thenReturn(Optional.empty());
        mvc.perform(put("/api/mydash/team-dashboards/404").session(manager(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound());
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), eq("mydash.team_publish"), eq("edit"))).thenReturn(false);
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        verify(service, never()).publish(any(), any(), any(), anyLong(), any());
    }

    @Test
    @DisplayName("PUT: yönetici yayınlar → 200 + denetim (ad, işlem, kutu sayısı); değişmeyen yayında denetim yok")
    void publish_savedAudited() throws Exception {
        TeamDashboard saved = row(7, "Vardiya", 0);
        when(service.publish(eq(7L), any(), any(), eq(0L), eq("Mehmet Kaya")))
                .thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.SAVED, saved, true));
        String body = "{\"name\":\"Vardiya\",\"layout\":{\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]},\"version\":0}";
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.can_manage").value(true));
        verify(auditService).recordAction(eq("MYDASH_TEAM_PUBLISH"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("TEAM"), eq("7"),
                argThat(d -> d.contains("\"action\":\"created\"") && d.contains("\"widgets\":1") && d.contains("Vardiya")));

        clearInvocations(auditService);
        when(service.publish(eq(7L), any(), any(), eq(1L), any()))
                .thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.UNCHANGED, saved, false));
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("\"version\":0", "\"version\":1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("PUT: eski sürüm 409 + güncel sürüm / yayınlayan; ilk yayın yarışı (benzersiz ihlal) da 409; sürüm yok 400; pasif takım 409")
    void publish_conflictsAndValidation() throws Exception {
        String body = "{\"name\":\"Pano\",\"layout\":{\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]},\"version\":1}";
        when(service.publish(eq(7L), any(), any(), eq(1L), any()))
                .thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.CONFLICT, row(7, "Yeni", 2), false));
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.current_version").value(3))
                .andExpect(jsonPath("$.published_by_name").value("Ayşe Yılmaz"));

        when(service.publish(eq(7L), any(), any(), eq(0L), any())).thenThrow(new DataIntegrityViolationException("pk"));
        when(service.find(7L)).thenReturn(Optional.of(row(7, "Rakip", 0)));
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("\"version\":1", "\"version\":0")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.current_version").value(1));

        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Pano\",\"layout\":{\"widgets\":[]}}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("version"));
        mvc.perform(put("/api/mydash/team-dashboards/7").session(manager(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Pano\",\"layout\":{\"widgets\":[]},\"version\":-1}"))
                .andExpect(status().isBadRequest());

        MockHttpSession admin9 = manager(9);
        mvc.perform(put("/api/mydash/team-dashboards/9").session(admin9).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TEAM_INACTIVE"));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("DELETE: yayın yoksa 404; eski sürüm 409; kaldırınca denetim; genel yönetici her takıma yazar")
    void unpublish() throws Exception {
        when(service.unpublish(7L, null)).thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.NOT_FOUND, null, false));
        mvc.perform(delete("/api/mydash/team-dashboards/7").session(manager(7)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TEAM_DASHBOARD_NOT_FOUND"));

        when(service.unpublish(7L, 2L)).thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.CONFLICT, row(7, "P", 4), false));
        mvc.perform(delete("/api/mydash/team-dashboards/7").param("version", "2").session(manager(7)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.current_version").value(5));
        verifyNoInteractions(auditService);

        MockHttpSession global = new MockHttpSession();
        global.setAttribute("authenticated", Boolean.TRUE);
        global.setAttribute("username", "admin");
        global.setAttribute("systemRole", "ADMIN");
        when(service.unpublish(8L, 1L)).thenReturn(new TeamDashboardService.Outcome(TeamDashboardService.Kind.DELETED, row(8, "Altyapı panosu", 0), false));
        mvc.perform(delete("/api/mydash/team-dashboards/8").param("version", "1").session(global))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(true));
        verify(auditService).recordAction(eq("MYDASH_TEAM_UNPUBLISH"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("TEAM"), eq("8"), argThat(d -> d.contains("Altyapı panosu")));
    }

    @Test
    @DisplayName("versionOf: tam sayı / rakam metni geçer; ondalık, negatif, metin, boş 400")
    void versionParsing() {
        org.assertj.core.api.Assertions.assertThat(TeamDashboardController.versionOf(3)).isEqualTo(3L);
        org.assertj.core.api.Assertions.assertThat(TeamDashboardController.versionOf("12")).isEqualTo(12L);
        for (Object bad : new Object[]{1.5, -1, "x", null, "", Double.NaN}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> TeamDashboardController.versionOf(bad))
                    .as("%s", bad).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
