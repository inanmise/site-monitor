package com.sitemonitor.controller;

import com.sitemonitor.model.TeamGuide;
import com.sitemonitor.repository.TeamGuideRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.TeamGuides;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * İ3 §13 (2026-12-03): takım × aile çalışma kılavuzu uçları — okuma / yazma kapısı (kendi kapsam; paylaşım ve 7/24 yazmaz),
 * aile ve uzunluk doğrulaması, boş metin = silme, sürüm çakışması, metinsiz denetim kaydı.
 */
@WebMvcTest(TeamGuideController.class)
class TeamGuideControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean TeamGuideRepository guideRepo;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @BeforeEach
    void setUp() {
        when(teamRepo.existsById(anyLong())).thenReturn(true);
        when(permissionService.allows(any(jakarta.servlet.http.HttpSession.class), anyString(), anyString())).thenReturn(true);
        when(guideRepo.saveAndFlush(any())).thenAnswer(inv -> {
            TeamGuide g = inv.getArgument(0);
            if (g.getId() == null) g.setId(5L);
            g.setVersion(g.getVersion() == null ? 0L : g.getVersion() + 1);
            return g;
        });
    }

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

    private static TeamGuide stored(String family, String text, long version) {
        TeamGuide g = new TeamGuide();
        g.setId(3L);
        g.setTeamId(7L);
        g.setFamily(family);
        g.setGuide(text);
        g.setVersion(version);
        g.setUpdatedAt("2026-12-03T08:00:00");
        g.setUpdatedBy("Mehmet Kaya");
        return g;
    }

    @Test
    @DisplayName("GET: üye okur; aileler sırası sunucunun, sürüm = @Version + 1, can_edit")
    void list_member() throws Exception {
        when(guideRepo.findByTeamIdOrderByFamilyAsc(7L)).thenReturn(List.of(stored("ping", "Adımlar", 2)));
        mvc.perform(get("/api/teams/7/guides").session(member(7)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.families.length()").value(TeamGuides.FAMILIES.size()))
                .andExpect(jsonPath("$.data.families[11]").value("cert"))
                .andExpect(jsonPath("$.data.guides[0].family").value("ping"))
                .andExpect(jsonPath("$.data.guides[0].version").value(3))
                .andExpect(jsonPath("$.data.guides[0].updated_at").value("2026-12-03T08:00:00Z"))
                .andExpect(jsonPath("$.data.can_edit").value(true));
    }

    @Test
    @DisplayName("GET: başka takımın kılavuzu 403; takım yoksa 404")
    void list_otherTeamAndMissing() throws Exception {
        mvc.perform(get("/api/teams/8/guides").session(member(7))).andExpect(status().isForbidden());
        when(teamRepo.existsById(99L)).thenReturn(false);
        mvc.perform(get("/api/teams/99/guides").session(member(7))).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("PUT: üye yazar (yeni kayıt, sürüm 0 → 1); denetimde metin YOK, yalnız aile / işlem / uzunluk")
    void save_createAudited() throws Exception {
        when(guideRepo.findByTeamIdAndFamily(7L, "http")).thenReturn(Optional.empty());
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"Gizli adım: sunucuyu yeniden başlat\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.updated_by").value("Ayşe Yılmaz"));
        verify(auditService).recordAction(eq("TEAM_GUIDE_SAVE"), any(jakarta.servlet.http.HttpSession.class), any(jakarta.servlet.http.HttpServletRequest.class), eq("TEAM"), eq("7"),
                argThat(d -> d.contains("\"family\":\"http\"") && d.contains("\"created\"") && !d.contains("Gizli")));
    }

    @Test
    @DisplayName("PUT: erişim paylaşımıyla görüp yazma kapsamı olmayan kişi 403 (paylaşım takımın kılavuzunu yazmaz)")
    void save_grantOnly403() throws Exception {
        MockHttpSession s = member(1);
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(7L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, new java.util.ArrayList<>(List.of(7L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EDIT, new java.util.ArrayList<>(List.of(7L)));
        mvc.perform(get("/api/teams/7/guides").session(s))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.can_edit").value(false));
        mvc.perform(put("/api/teams/7/guides/http").session(s).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"x\"}"))
                .andExpect(status().isForbidden());
        verify(guideRepo, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("PUT: bilinmeyen aile 400 alan 'family'; çok uzun metin 400 alan 'guide'; metin olmayan 400; bozuk sürüm 400")
    void save_validation() throws Exception {
        mvc.perform(put("/api/teams/7/guides/weird").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"x\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("family"));
        String longText = "a".repeat(TeamGuides.MAX_CHARS + 1);
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"" + longText + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("guide"));
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":[1]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("guide"));
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"x\",\"version\":\"abc\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("version"));
        verify(guideRepo, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("PUT: boş metin kaydı siler; yoksa hiçbir şey yazmaz / denetlemez; aynı metin değişiklik sayılmaz")
    void save_blankDeletesAndNoop() throws Exception {
        TeamGuide g = stored("dns", "Eski", 0);
        when(guideRepo.findByTeamIdAndFamily(7L, "dns")).thenReturn(Optional.of(g));
        mvc.perform(put("/api/teams/7/guides/dns").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"   \",\"version\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.data.version").value(0));
        verify(guideRepo).delete(g);

        when(guideRepo.findByTeamIdAndFamily(7L, "port")).thenReturn(Optional.empty());
        mvc.perform(put("/api/teams/7/guides/port").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false));

        when(guideRepo.findByTeamIdAndFamily(7L, "ping")).thenReturn(Optional.of(stored("ping", "Aynı", 4)));
        mvc.perform(put("/api/teams/7/guides/ping").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"Aynı\",\"version\":5}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false));
        verify(guideRepo, never()).saveAndFlush(any());
        verify(auditService, times(1)).recordAction(anyString(), any(jakarta.servlet.http.HttpSession.class), any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("PUT: eski sürümle kayıt 409 CONCURRENT_MODIFICATION + güncel sürüm / kim; eşzamanlı kayıt (iyimser kilit) da 409")
    void save_conflict() throws Exception {
        when(guideRepo.findByTeamIdAndFamily(7L, "http")).thenReturn(Optional.of(stored("http", "Yeni metin", 3)));
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"Benim metnim\",\"version\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.current_version").value(4))
                .andExpect(jsonPath("$.updated_by").value("Mehmet Kaya"));
        verify(guideRepo, never()).saveAndFlush(any());

        doThrow(new OptimisticLockingFailureException("race")).when(guideRepo).saveAndFlush(any());
        mvc.perform(put("/api/teams/7/guides/http").session(member(7)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guide\":\"Benim metnim\",\"version\":4}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"));
    }
}
