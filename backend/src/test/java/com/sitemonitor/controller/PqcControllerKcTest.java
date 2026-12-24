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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum geçişi paket K-C: tek sertifikanın yenileme tuzağı + ömür bilgisi ({@code /api/pqc/cert-insight}). Kapı ve
 * kapsam özetle AYNI; boş / uzun alan adı ve bozuk port 400 (servis çağrılmaz); görülmeyen kayıt 404
 * {@code PQC_CERT_NOT_FOUND}; özet bloklarının JSON'a aynen geçtiği.
 */
@WebMvcTest(PqcController.class)
class PqcControllerKcTest {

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
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && !"ok".equals(s.getAttribute("perm"))),
                        eq("inventory.list"), eq("view"));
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

    private static Map<String, Object> insight() {
        Map<String, Object> trap = new LinkedHashMap<>();
        trap.put("state", "TRAP");
        trap.put("renewed_at", "2026-11-01T10:00:00Z");
        trap.put("issuer_cn", "WE1");
        trap.put("guidance", Map.of("code", "GTS_WE_P256", "cutoff", "2027-01-12", "cutoff_days_left", 19));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", "a.com");
        m.put("port", 443);
        m.put("uploaded", false);
        m.put("trap", trap);
        m.put("pinning", Map.of("pinned", true, "affected", true));
        m.put("lifetime", Map.of("known", true, "validity_days", 90));
        m.put("history_available", true);
        return m;
    }

    @Test
    @DisplayName("kayıt bulunursa veri + kapsam döner; kapsam özetle aynı (kapsamlı kullanıcının takımları), port geçer")
    void found() throws Exception {
        when(overviewService.certInsight(any(), anyString(), any())).thenReturn(insight());
        mvc.perform(get("/api/pqc/cert-insight?domain= a.com &port=443").session(session(List.of(1L, 2L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.trap.state").value("TRAP"))
                .andExpect(jsonPath("$.data.trap.guidance.code").value("GTS_WE_P256"))
                .andExpect(jsonPath("$.data.trap.guidance.cutoff_days_left").value(19))
                .andExpect(jsonPath("$.data.pinning.affected").value(true))
                .andExpect(jsonPath("$.data.lifetime.validity_days").value(90))
                .andExpect(jsonPath("$.data.scope").value("mine"));
        verify(overviewService).certInsight(eq(List.of(1L, 2L)), eq("a.com"), eq(443));
    }

    @Test
    @DisplayName("scope=all yalnız tüm envanter okuyana: kapsam null; port yoksa null geçer")
    void scopeAll() throws Exception {
        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        when(overviewService.certInsight(any(), anyString(), any())).thenReturn(insight());
        mvc.perform(get("/api/pqc/cert-insight?scope=all&domain=a.com").session(session(List.of(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("all"));
        verify(overviewService).certInsight(isNull(), eq("a.com"), isNull());
    }

    @Test
    @DisplayName("bulunamayan / kapsam dışı kayıt → 404 PQC_CERT_NOT_FOUND (eski pod'un NOT_FOUND'undan ayrılır)")
    void notFound() throws Exception {
        when(overviewService.certInsight(any(), anyString(), any())).thenReturn(null);
        mvc.perform(get("/api/pqc/cert-insight?domain=b.com").session(session(List.of(1L))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PQC_CERT_NOT_FOUND"));
    }

    @Test
    @DisplayName("boş / çok uzun alan adı ve bozuk port → 400 alan hatası; servis çağrılmaz")
    void validation() throws Exception {
        mvc.perform(get("/api/pqc/cert-insight").session(session(List.of(1L))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("domain"));
        for (String blank : List.of("", "   ")) {
            mvc.perform(get("/api/pqc/cert-insight").param("domain", blank).session(session(List.of(1L))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("domain"));
        }
        mvc.perform(get("/api/pqc/cert-insight?domain=" + "a".repeat(PqcController.CERT_INSIGHT_MAX_DOMAIN + 1))
                        .session(session(List.of(1L))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("domain"));
        for (String bad : List.of("0", "65536", "abc", "-1", "443.5")) {
            mvc.perform(get("/api/pqc/cert-insight?domain=a.com&port=" + bad).session(session(List.of(1L))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("port"));
        }
        verify(overviewService, never()).certInsight(any(), anyString(), any());
    }

    @Test
    @DisplayName("izin yoksa reddedilir, servis çağrılmaz")
    void noPermission() throws Exception {
        MockHttpSession noPerm = session(List.of(1L));
        noPerm.setAttribute("perm", "no");
        mvc.perform(get("/api/pqc/cert-insight?domain=a.com").session(noPerm))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isGreaterThanOrEqualTo(400));
        verify(overviewService, never()).certInsight(any(), anyString(), any());
    }

    @Test
    @DisplayName("özet: renewal_trap / lifetime / pinned_affected blokları JSON'a aynen geçer (eklemeli)")
    void overviewPassthrough() throws Exception {
        Map<String, Object> ov = new LinkedHashMap<>();
        ov.put("total", 3);
        ov.put("renewal_trap", Map.of("status", "ok", "count", 1, "history_days", 180));
        ov.put("lifetime", Map.of("status", "ok", "considered", 2));
        ov.put("pinned_affected", Map.of("count", 0));
        when(overviewService.overview(any(), anyBoolean())).thenReturn(ov);
        mvc.perform(get("/api/pqc/overview").session(session(List.of(1L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.renewal_trap.count").value(1))
                .andExpect(jsonPath("$.data.renewal_trap.history_days").value(180))
                .andExpect(jsonPath("$.data.lifetime.considered").value(2))
                .andExpect(jsonPath("$.data.pinned_affected.count").value(0));
    }
}
