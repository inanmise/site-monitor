package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcDailyService;
import com.sitemonitor.service.crypto.PqcLevelChangeService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
 * Kuantum seviye değişiklik geçmişi ucu ({@code GET /api/pqc/level-changes}, 2026-12-24): kapı {@code inventory.list/view},
 * kapsam özetle AYNI kural ({@code scope=all} yalnız {@code wantsAll}; aksi hâlde {@code monitoringViewTeamIds} —
 * kurum geneli görene null, 7/24 operatörüne null, kapsamlıya kendi takımları), bozuk girdi 400 alan hatası ve servise
 * hiç gitmez, varsayılanlar (90 gün, 25 satır, tür all), alan adı kırpılır.
 */
@WebMvcTest(PqcController.class)
class PqcLevelChangeControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcLevelChangeService levelChangeService;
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
        when(levelChangeService.list(any(), any())).thenAnswer(inv -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("rows", List.of());
            out.put("total", 0L);
            return out;
        });
    }

    private MockHttpSession session(List<Long> viewTeamIds, String perm) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", viewTeamIds);
        s.setAttribute("perm", perm);
        return s;
    }

    private PqcLevelChangeService.Query lastQuery() {
        ArgumentCaptor<PqcLevelChangeService.Query> q = ArgumentCaptor.forClass(PqcLevelChangeService.Query.class);
        verify(levelChangeService).list(q.capture(), any());
        return q.getValue();
    }

    @Test
    @DisplayName("kapsamlı kişi: kendi takımları, varsayılan 90 gün / sayfa 0 / 25 satır / tür all, scope mine")
    void scopedDefaults() throws Exception {
        mvc.perform(get("/api/pqc/level-changes").session(session(List.of(3L, 4L), "ok")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.scope").value("mine"));
        PqcLevelChangeService.Query q = lastQuery();
        assertThat(q.teams()).containsExactly(3L, 4L);
        assertThat(q.days()).isEqualTo(90);
        assertThat(q.page()).isZero();
        assertThat(q.size()).isEqualTo(25);
        assertThat(q.kind()).isEqualTo("all");
        assertThat(q.domain()).isNull();
    }

    @Test
    @DisplayName("kurum geneli gören (viewTeamIds null): teams null — takımsız satırlar dahil")
    void globalViewerSeesAll() throws Exception {
        mvc.perform(get("/api/pqc/level-changes").session(session(null, "ok"))).andExpect(status().isOk());
        assertThat(lastQuery().teams()).isNull();
    }

    @Test
    @DisplayName("7/24 operatörü: izleme okuma kuralıyla teams null")
    void nocOperatorSeesAll() throws Exception {
        MockHttpSession s = session(List.of(5L), "ok");
        s.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        mvc.perform(get("/api/pqc/level-changes").session(s)).andExpect(status().isOk());
        assertThat(lastQuery().teams()).isNull();
    }

    @Test
    @DisplayName("erişim paylaşımı (VIEW) alan kişi: kendi + paylaşan takım")
    void grantViewTeamsIncluded() throws Exception {
        MockHttpSession s = session(List.of(1L), "ok");
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(3L));
        mvc.perform(get("/api/pqc/level-changes").session(s)).andExpect(status().isOk());
        assertThat(lastQuery().teams()).containsExactlyInAnyOrder(1L, 3L);
    }

    @Test
    @DisplayName("scope=all: wantsAll açıksa teams null + scope all; kapalıysa kendi takımları + scope mine")
    void scopeAllOnlyWhenAllowed() throws Exception {
        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/level-changes?scope=all").session(session(List.of(7L), "ok")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("all"));
        assertThat(lastQuery().teams()).isNull();

        clearInvocations(levelChangeService);
        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(false);
        mvc.perform(get("/api/pqc/level-changes?scope=all").session(session(List.of(7L), "ok")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("mine"));
        assertThat(lastQuery().teams()).containsExactly(7L);
    }

    @Test
    @DisplayName("parametreler geçer: tür büyük harf duyarsız, alan adı kırpılır, gün / sayfa / boyut")
    void paramsPassed() throws Exception {
        mvc.perform(get("/api/pqc/level-changes?kind=IMPROVE&days=400&page=2&size=200")
                        .param("domain", " A.Example.com ").session(session(null, "ok")))
                .andExpect(status().isOk());
        PqcLevelChangeService.Query q = lastQuery();
        assertThat(q.kind()).isEqualTo("improve");
        assertThat(q.domain()).isEqualTo("A.Example.com");
        assertThat(q.days()).isEqualTo(400);
        assertThat(q.page()).isEqualTo(2);
        assertThat(q.size()).isEqualTo(200);
    }

    @Test
    @DisplayName("bozuk girdi 400 alan hatası, servise gidilmez")
    void invalidInputs() throws Exception {
        String[][] cases = {
                {"kind=foo", "kind"}, {"days=0", "days"}, {"days=401", "days"}, {"days=abc", "days"},
                {"page=-1", "page"}, {"page=1001", "page"}, {"size=0", "size"}, {"size=201", "size"},
                {"size=1e3", "size"}, {"domain=" + "a".repeat(256), "domain"}};
        for (String[] c : cases) {
            mvc.perform(get("/api/pqc/level-changes?" + c[0]).session(session(null, "ok")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value(c[1]));
        }
        verify(levelChangeService, never()).list(any(), any());
    }

    @Test
    @DisplayName("izin yok → 403, servise gidilmez")
    void permissionDenied() throws Exception {
        mvc.perform(get("/api/pqc/level-changes").session(session(null, "no")))
                .andExpect(status().isForbidden());
        verify(levelChangeService, never()).list(any(), any());
    }
}
