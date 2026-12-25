package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.ScriptedFileReadAudit;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/admin/scripted/file-read-report} (2026-12-25, test boşluğu incelemesi). Rapor TÜM takımların dosya okuyan
 * sentetik izleme ve şablon adlarını + takım kimliklerini döner; belgelenen kural yalnız global yönetici. Eski kapı yalnız
 * kapsamlı müdürü reddediyordu — {@code system_health.read} USER varsayılanında olduğu için her USER / TEAM_ADMIN / AUDIT
 * raporu okuyabiliyordu.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ScriptedSecurityControllerTest {

    @Mock ScriptedFileReadAudit audit;
    @Mock PermissionService permissionService;

    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ScriptedSecurityController(audit, permissionService))
                .setControllerAdvice(new GlobalExceptionHandler(mock(ObjectProvider.class)))
                .build();
        when(audit.policy()).thenReturn("BLOCK");
        when(audit.scan()).thenReturn(List.of(new ScriptedFileReadAudit.Finding(7L, "Takım B giriş senaryosu", 22L, true,
                List.of("open"))));
        when(audit.scanTemplates()).thenReturn(List.of(new ScriptedFileReadAudit.Finding(3L, "Takım C şablonu", 33L, true,
                List.of("k6/fs"))));
    }

    private static MockHttpSession session(String role, List<Long> viewTeams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", role);
        s.setAttribute("username", "kisi");
        if (viewTeams != null) {
            s.setAttribute("viewTeamIds", viewTeams);
            s.setAttribute("teamId", viewTeams.isEmpty() ? null : viewTeams.get(0));
        }
        return s;
    }

    @Test
    @DisplayName("global yönetici: izlemeler + şablonlar + politika")
    void globalAdminReadsTheReport() throws Exception {
        mvc.perform(get("/api/admin/scripted/file-read-report").session(session("ADMIN", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policy").value("BLOCK"))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.data[0].name").value("Takım B giriş senaryosu"))
                .andExpect(jsonPath("$.data[0].team_id").value(22))
                .andExpect(jsonPath("$.data[0].hits[0]").value("open"))
                .andExpect(jsonPath("$.template_count").value(1))
                .andExpect(jsonPath("$.templates[0].name").value("Takım C şablonu"));
        verify(permissionService).require(any(jakarta.servlet.http.HttpSession.class), eq(ScriptedSecurityController.PERMISSION), eq("view"));
    }

    @Test
    @DisplayName("USER (system_health.read varsayılanında) başka takımların senaryo adlarını OKUYAMAZ → 403, tarama yapılmaz")
    void userCannotReadOtherTeamsScripts() throws Exception {
        mvc.perform(get("/api/admin/scripted/file-read-report").session(session("USER", List.of(5L))))
                .andExpect(status().isForbidden());
        verify(audit, never()).scan();
        verify(audit, never()).scanTemplates();
    }

    @Test
    @DisplayName("TEAM_ADMIN ve kapsamlı müdür de 403")
    void teamAdminAndScopedAdminForbidden() throws Exception {
        mvc.perform(get("/api/admin/scripted/file-read-report").session(session("TEAM_ADMIN", List.of(5L))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/scripted/file-read-report").session(session("ADMIN", List.of(5L))))
                .andExpect(status().isForbidden());
        verify(audit, never()).scan();
    }

    @Test
    @DisplayName("AUDIT (global görüntüleyici ama yönetici değil) de 403 — belgelenen kural yalnız global yönetici")
    void auditForbidden() throws Exception {
        mvc.perform(get("/api/admin/scripted/file-read-report").session(session("AUDIT", null)))
                .andExpect(status().isForbidden());
        verify(audit, never()).scan();
    }
}
