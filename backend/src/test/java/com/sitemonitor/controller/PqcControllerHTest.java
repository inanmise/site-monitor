package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcDailyService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum geçişi paket H: takım hazırlık puanı eğilimi ({@code /team-scores}). Kapsam özetle AYNI; takımlar özetin
 * {@code by_team} sırasından ilk {@value PqcDailyService#TEAM_SCORE_LIMIT}; bozuk gün 400; servis yoksa 404.
 */
@WebMvcTest(PqcController.class)
class PqcControllerHTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcOverviewService overviewService;
    @MockitoBean PqcDailyService dailyService;
    @MockitoBean AppSettingsService appSettings;
    @MockitoBean CertificateService certificateService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean InventoryVisibility inventoryVisibility;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    private static Map<String, Object> team(Long id, String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", id);
        m.put("team_name", name);
        return m;
    }

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && !"ok".equals(s.getAttribute("perm"))),
                        eq("inventory.list"), eq("view"));
        when(appSettings.getInt(eq("site.monitor.pqc.team-target"), anyInt())).thenReturn(85);
        List<Map<String, Object>> byTeam = new ArrayList<>();
        for (long i = 1; i <= 10; i++) byTeam.add(team(i, "Takım " + i));
        byTeam.add(team(null, null));   // takımsız sonda
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("by_team", byTeam));
        when(dailyService.teamScoreSeries(any(), anyInt())).thenAnswer(inv -> {
            List<Long> keys = inv.getArgument(0);
            Map<Long, List<Map<String, Object>>> series = new LinkedHashMap<>();
            for (Long k : keys) {
                Map<String, Object> p = new HashMap<>();
                p.put("day", "2026-12-20");
                p.put("score", k == 1L ? 40 : null);
                series.put(k, List.of(p));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("days", inv.getArgument(1));
            out.put("today", "2026-12-24");
            out.put("series", series);
            out.put("collecting_since", "2026-12-11");
            return out;
        });
    }

    private MockHttpSession session(List<Long> viewTeamIds) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", viewTeamIds);
        s.setAttribute("perm", "ok");
        return s;
    }

    @Test
    @DisplayName("takım puanı eğilimi: özet sırasından ilk 8 takım, adlar özetten, kesim bilgisi, hedef")
    void teamScores() throws Exception {
        mvc.perform(get("/api/pqc/team-scores?days=90").session(session(List.of(1L, 2L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(90))
                .andExpect(jsonPath("$.data.teams.length()").value(PqcDailyService.TEAM_SCORE_LIMIT))
                .andExpect(jsonPath("$.data.teams[0].team_id").value(1))
                .andExpect(jsonPath("$.data.teams[0].team_name").value("Takım 1"))
                .andExpect(jsonPath("$.data.teams[0].points[0].score").value(40))
                .andExpect(jsonPath("$.data.teams[1].points[0].score").value(nullValue()))
                .andExpect(jsonPath("$.data.teams_total").value(11))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.team_target").value(85))
                .andExpect(jsonPath("$.data.deadline").value("2027-03-15"))
                .andExpect(jsonPath("$.data.collecting_since").value("2026-12-11"));
        // kapsam: kapsamlı kullanıcının takımları (özetin kapsamı) — kova listesi özet sırası
        verify(overviewService).overview(eq(List.of(1L, 2L)), eq(false));
        verify(dailyService).teamScoreSeries(eq(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L)), eq(90));
    }

    @Test
    @DisplayName("takımsız kova -1 olarak istenir ve team_id null döner; tüm envanter kapsamı özetin kapsamı")
    void teamlessBucket() throws Exception {
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("by_team", List.of(team(3L, "C"), team(null, null))));
        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/team-scores?scope=all").session(session(List.of(7L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teams[1].team_id").value(nullValue()))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.scope").value("all"));
        verify(overviewService).overview(isNull(), eq(false));
        verify(dailyService).teamScoreSeries(eq(List.of(3L, PqcDailyService.TEAMLESS_KEY)), eq(30));
    }

    @Test
    @DisplayName("7/24 operatörü: izleme okuma kapsamı tüm takımlar (özet kapsamı null), kova listesi özet sırası")
    void nocOperatorReadsAllTeams() throws Exception {
        MockHttpSession noc = session(List.of(5L));
        noc.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        noc.setAttribute(SessionScope.ATTR_NOC_TEAM_IDS, List.of(5L));
        mvc.perform(get("/api/pqc/team-scores").session(noc))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teams.length()").value(PqcDailyService.TEAM_SCORE_LIMIT))
                .andExpect(jsonPath("$.data.teams_total").value(11))
                .andExpect(jsonPath("$.data.scope").value("mine"));
        verify(overviewService).overview(isNull(), eq(false));
        verify(dailyService).teamScoreSeries(eq(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L)), eq(30));
    }

    @Test
    @DisplayName("VIEW paylaşımı alan kapsamlı kullanıcı: kendi takımları + paylaşan takım; yalnız özetin takımları döner")
    void viewGrantScopedUser() throws Exception {
        when(overviewService.overview(any(), anyBoolean()))
                .thenReturn(Map.of("by_team", List.of(team(3L, "Paylaşan Takım"), team(1L, "Kendi Takımı"))));
        MockHttpSession grantee = session(List.of(1L));
        grantee.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(3L));
        mvc.perform(get("/api/pqc/team-scores?days=30").session(grantee))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teams.length()").value(2))
                .andExpect(jsonPath("$.data.teams[0].team_id").value(3))
                .andExpect(jsonPath("$.data.teams[0].team_name").value("Paylaşan Takım"))
                .andExpect(jsonPath("$.data.teams[1].team_id").value(1))
                .andExpect(jsonPath("$.data.teams_total").value(2))
                .andExpect(jsonPath("$.data.truncated").value(false));
        verify(overviewService).overview(eq(List.of(1L, 3L)), eq(false));
        verify(dailyService).teamScoreSeries(eq(List.of(3L, 1L)), eq(30));
    }

    @Test
    @DisplayName("bozuk gün → 400 days (servis çağrılmaz); izin yoksa reddedilir")
    void invalidDays() throws Exception {
        for (String bad : List.of("7", "abc", "1000", "30.5", "-30")) {
            mvc.perform(get("/api/pqc/team-scores?days=" + bad).session(session(List.of(1L))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("days"));
        }
        verify(dailyService, never()).teamScoreSeries(any(), anyInt());
        MockHttpSession noPerm = session(List.of(1L));
        noPerm.setAttribute("perm", "no");
        mvc.perform(get("/api/pqc/team-scores").session(noPerm))
                .andExpect(result -> org.assertj.core.api.Assertions.assertThat(result.getResponse().getStatus()).isGreaterThanOrEqualTo(400));
    }

    @Test
    @DisplayName("seviye değişiklik geçmişi: servis yoksa (dilim / eski kurulum) 404 NOT_FOUND")
    void levelChangesWithoutServiceIs404() throws Exception {
        mvc.perform(get("/api/pqc/level-changes").session(session(List.of(1L))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }
}
