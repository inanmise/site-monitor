package com.sitemonitor.controller;

import com.sitemonitor.dto.CertificateDto;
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

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum geçişi paket G3: {@code /overview} yanıtının {@code team_baseline} alanı — yalnız yanıttaki takımların 30 gün
 * önceki puanı (başka takımın puanı sızmaz), okunamazsa {@code unavailable} (asla 0), görüntü yoksa {@code none}.
 */
@WebMvcTest(PqcController.class)
class PqcControllerG3Test {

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

    @BeforeEach
    void setUp() {
        java.util.Map<String, Object> t7 = new java.util.LinkedHashMap<>();
        t7.put("team_id", 7L);
        t7.put("score", 60);
        java.util.Map<String, Object> none = new java.util.LinkedHashMap<>();
        none.put("team_id", null);
        none.put("score", 20);
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("total", 2, "by_team", List.of(t7, none)));
        when(appSettings.getInt(eq("site.monitor.pqc.team-target"), anyInt())).thenReturn(90);
    }

    private MockHttpSession session() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(7L));
        return s;
    }

    @Test
    @DisplayName("team_baseline: yalnız yanıttaki takımlar (8 sızmaz), takımsız 'none' anahtarı")
    void onlyVisibleTeams() throws Exception {
        java.util.Map<String, Integer> scores = new java.util.LinkedHashMap<>();
        scores.put("7", 40);
        scores.put("8", 99);
        scores.put("none", null);
        when(dailyService.teamScoresAgo()).thenReturn(Map.of("status", "ok", "day", "2026-11-12", "days_ago", 30L,
                "scores", scores));
        mvc.perform(get("/api/pqc/overview").session(session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_baseline.status").value("ok"))
                .andExpect(jsonPath("$.data.team_baseline.days_ago").value(30))
                .andExpect(jsonPath("$.data.team_baseline.scores.7").value(40))
                .andExpect(jsonPath("$.data.team_baseline.scores.8").doesNotExist())
                .andExpect(jsonPath("$.data.team_baseline.scores.none").isEmpty());
    }

    @Test
    @DisplayName("okuma hatası → unavailable, puan yok (asla 0)")
    void unreadable() throws Exception {
        when(dailyService.teamScoresAgo()).thenThrow(new IllegalStateException("db"));
        mvc.perform(get("/api/pqc/overview").session(session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_baseline.status").value("unavailable"))
                .andExpect(jsonPath("$.data.team_baseline.scores").doesNotExist());
    }
}
