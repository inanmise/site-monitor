package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.service.ConfigHealthService;
import com.sitemonitor.service.PermissionService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/admin/config-health} (2026-12-25, test boşluğu incelemesi — ucun hiç testi yoktu). Ayar yüzeyi: izin
 * {@code settings.general/edit} VE kapsamlı müdür değil (global yönetici). Kart SMTP / LDAP / zamanlayıcı ayrıntısı taşır.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConfigHealthControllerTest {

    @Mock ConfigHealthService configHealthService;
    @Mock PermissionService permissionService;

    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ConfigHealthController(configHealthService, permissionService))
                .setControllerAdvice(new GlobalExceptionHandler(mock(ObjectProvider.class)))
                .build();
        when(configHealthService.build()).thenReturn(Map.of("overall", "warn", "bad", 0, "warn", 1, "ok", 3));
    }

    private static MockHttpSession session(String role, List<Long> viewTeams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", role);
        s.setAttribute("username", "kisi");
        if (viewTeams != null) s.setAttribute("viewTeamIds", viewTeams);
        return s;
    }

    @Test
    @DisplayName("global yönetici kartı okur; izin settings.general/edit ile sorulur")
    void globalAdminReads() throws Exception {
        mvc.perform(get("/api/admin/config-health").session(session("ADMIN", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.overall").value("warn"));
        verify(permissionService).require(any(HttpSession.class), eq("settings.general"), eq("edit"));
    }

    @Test
    @DisplayName("kapsamlı müdür (viewTeamIds dolu ADMIN) izin satırı açık olsa da 403 — kart hesaplanmaz")
    void scopedAdminForbidden() throws Exception {
        mvc.perform(get("/api/admin/config-health").session(session("ADMIN", List.of(4L))))
                .andExpect(status().isForbidden());
        verify(configHealthService, never()).build();
    }

    @Test
    @DisplayName("izin satırı kapalı rol (USER / AUDIT) → 403, kart hesaplanmaz")
    void permissionDeniedForbidden() throws Exception {
        doThrow(new SecurityException("izin yok")).when(permissionService)
                .require(any(HttpSession.class), eq("settings.general"), eq("edit"));
        mvc.perform(get("/api/admin/config-health").session(session("USER", List.of(4L))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/config-health").session(session("AUDIT", null)))
                .andExpect(status().isForbidden());
        verify(configHealthService, never()).build();
    }
}
