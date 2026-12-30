package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcDailyService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import com.sitemonitor.service.crypto.PqcTarget;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum geçişi paket K-D: iç hedef tarih ({@code /api/pqc/target}, özetin {@code target_date} /
 * {@code internal_target_date} alanları) ve takım hızı bloğunun okunamayan / boş geçmişte "unavailable" demesi.
 */
@WebMvcTest(PqcController.class)
class PqcControllerKdTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcOverviewService overviewService;
    @MockitoBean PqcDailyService dailyService;
    @MockitoBean AppSettingsService appSettings;
    @MockitoBean PermissionService permissionService;
    @MockitoBean InventoryVisibility inventoryVisibility;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && !"ok".equals(s.getAttribute("perm"))),
                        eq("inventory.list"), eq("view"));
        when(appSettings.getString(eq(PqcTarget.KEY), anyString())).thenReturn("");
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
    }

    private MockHttpSession session(boolean perm) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(3L));
        if (perm) s.setAttribute("perm", "ok");
        return s;
    }

    @Test
    @DisplayName("/target: ayar boş → hedef = Chrome kural günü, iç hedef null; izin yoksa 403")
    void targetDefaultsToChromeDate() throws Exception {
        mvc.perform(get("/api/pqc/target").session(session(false))).andExpect(status().isForbidden());
        mvc.perform(get("/api/pqc/target").session(session(true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deadline").value("2027-03-15"))
                .andExpect(jsonPath("$.data.target_date").value("2027-03-15"))
                .andExpect(jsonPath("$.data.internal_target_date").doesNotExist())
                .andExpect(jsonPath("$.data.today").value(LocalDate.now(ZoneId.of("Europe/Istanbul")).toString()));
    }

    @Test
    @DisplayName("/target + özet: iç hedef ayarlıysa etkin hedef odur; bozuk ayar = yok sayılır")
    void internalTargetWins() throws Exception {
        when(appSettings.getString(eq(PqcTarget.KEY), anyString())).thenReturn("2026-12-31");
        mvc.perform(get("/api/pqc/target").session(session(true)))
                .andExpect(jsonPath("$.data.target_date").value("2026-12-31"))
                .andExpect(jsonPath("$.data.internal_target_date").value("2026-12-31"));

        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("total", 1));
        mvc.perform(get("/api/pqc/overview").session(session(true)))
                .andExpect(jsonPath("$.data.target_date").value("2026-12-31"))
                .andExpect(jsonPath("$.data.team_target_date").value("2026-12-31"))
                .andExpect(jsonPath("$.data.target_days_left").isNumber());

        when(appSettings.getString(eq(PqcTarget.KEY), anyString())).thenReturn("31.12.2026");
        mvc.perform(get("/api/pqc/target").session(session(true)))
                .andExpect(jsonPath("$.data.target_date").value("2027-03-15"))
                .andExpect(jsonPath("$.data.internal_target_date").doesNotExist());
    }

    @Test
    @DisplayName("takım hızı: geçmiş okunamaz ya da boş → status unavailable (asla takım satırı uydurmaz)")
    void teamPaceUnavailable() throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("team_id", 3);
        row.put("levels", Map.of("CRITICAL", 2, "UNKNOWN", 0));
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("by_team", List.of(row)));
        when(dailyService.teamCriticalHistory()).thenReturn(null);
        mvc.perform(get("/api/pqc/overview").session(session(true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_pace.status").value("unavailable"))
                .andExpect(jsonPath("$.data.team_pace.min_days").value(14));

        when(dailyService.teamCriticalHistory()).thenThrow(new IllegalStateException("db"));
        mvc.perform(get("/api/pqc/overview").session(session(true)))
                .andExpect(jsonPath("$.data.team_pace.status").value("unavailable"));
    }
}
