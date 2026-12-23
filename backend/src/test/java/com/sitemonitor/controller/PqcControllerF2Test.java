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
 * Kuantum geçişi paket F2 uçları: özetin takım hedefi, takım eğilimi ({@code /series?team=}) ve "ne olursa"
 * simülasyonu ({@code /simulate}). Simülasyon salt okumadır — servis yazma çağrısı almaz.
 */
@WebMvcTest(PqcController.class)
class PqcControllerF2Test {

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
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("total", 1));
        when(dailyService.series(any(), anyInt())).thenReturn(Map.of("points", List.of()));
        when(appSettings.getInt(eq("site.monitor.pqc.team-target"), anyInt())).thenReturn(85);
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
    @DisplayName("özet: canlı takım hedefi + hedef tarih; okunamayan / aralık dışı ayar → varsayılan 90")
    void overviewTarget() throws Exception {
        mvc.perform(get("/api/pqc/overview").session(session(List.of(7L))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team_target").value(85))
                .andExpect(jsonPath("$.data.team_target_date").value("2027-03-15"));
        when(appSettings.getInt(eq("site.monitor.pqc.team-target"), anyInt())).thenReturn(140);
        mvc.perform(get("/api/pqc/overview").session(session(List.of(7L))))
                .andExpect(jsonPath("$.data.team_target").value(90));
        when(appSettings.getInt(eq("site.monitor.pqc.team-target"), anyInt())).thenThrow(new IllegalStateException("db"));
        mvc.perform(get("/api/pqc/overview").session(session(List.of(7L))))
                .andExpect(jsonPath("$.data.team_target").value(90));
    }

    @Test
    @DisplayName("takım eğilimi: tüm izlemeyi gören (genel görüntüleyici, 7/24 operatörü) kapsam 'mine' iken de her takımı ve takımsız kovayı görür")
    void teamSeriesOrgWideViewer() throws Exception {
        // genel görüntüleyici: viewTeamIds = null (genel yönetici / AUDIT) — wantsAll false (kapsam mine)
        mvc.perform(get("/api/pqc/series?team=8").session(session(null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team").value("8"));
        mvc.perform(get("/api/pqc/series?team=none").session(session(null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team").value("none"));
        // 7/24 operatörü: kendi takımı 7, izleme okuması tüm takımlar
        MockHttpSession op = session(List.of(7L));
        op.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        mvc.perform(get("/api/pqc/series?team=8").session(op))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team").value("8"));
        verify(dailyService, org.mockito.Mockito.times(2)).series(eq(List.of(8L)), anyInt());
    }

    @Test
    @DisplayName("takım eğilimi: görünen takım → tek kova; görünmeyen / takımsız (kapsamlı) → 403; bozuk kimlik → 400 team")
    void teamSeries() throws Exception {
        mvc.perform(get("/api/pqc/series?team=7&days=30").session(session(List.of(7L, 9L))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team").value("7"))
                .andExpect(jsonPath("$.data.team_target").value(85));
        verify(dailyService).series(eq(List.of(7L)), eq(30));

        mvc.perform(get("/api/pqc/series?team=8").session(session(List.of(7L))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get("/api/pqc/series?team=none").session(session(List.of(7L))))
                .andExpect(status().isForbidden());
        for (String bad : List.of("abc", "0", "-3", "1234567890123456789")) {
            mvc.perform(get("/api/pqc/series?team=" + bad).session(session(List.of(7L))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("team"));
        }
        verify(dailyService, never()).series(eq(List.of(8L)), anyInt());

        // tüm envanteri gören: takımsız kova açık
        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/series?scope=all&team=none").session(session(List.of(7L))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team").value("none"));
        verify(dailyService).series(eq(List.of(PqcDailyService.TEAMLESS_KEY)), anyInt());
        // takım verilmeyen eski çağrı da hedefi taşır
        mvc.perform(get("/api/pqc/series").session(session(List.of(7L))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.team_target").value(85));
    }

    @Test
    @DisplayName("teamKey: none / pozitif tam sayı; gerisi null")
    void teamKeyRule() {
        org.assertj.core.api.Assertions.assertThat(PqcController.teamKey(" None ")).isEqualTo(PqcDailyService.TEAMLESS_KEY);
        org.assertj.core.api.Assertions.assertThat(PqcController.teamKey("42")).isEqualTo(42L);
        org.assertj.core.api.Assertions.assertThat(PqcController.teamKey("0")).isNull();
        org.assertj.core.api.Assertions.assertThat(PqcController.teamKey("4.2")).isNull();
    }

    private static CertificateDto row(String domain, String level, List<String> reasons, Long team) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setTeamId(team);
        return c;
    }

    @Test
    @DisplayName("simülasyon: alan hataları (target, selector, ca, team, domains) önce; servis listesi okunmaz")
    void simulateValidation() throws Exception {
        MockHttpSession s = session(List.of(7L));
        mvc.perform(get("/api/pqc/simulate?target=foo&ca=X").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("target"));
        mvc.perform(get("/api/pqc/simulate").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("selector"));
        mvc.perform(get("/api/pqc/simulate?ca=X&team=7").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("selector"));
        mvc.perform(get("/api/pqc/simulate?ca=" + "a".repeat(501)).session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("ca"));
        mvc.perform(get("/api/pqc/simulate?team=x").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("team"));
        mvc.perform(get("/api/pqc/simulate?domains=,,").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("domains"));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 51; i++) many.append("d").append(i).append(".com,");
        mvc.perform(get("/api/pqc/simulate?domains=" + many).session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("domains"));
        verifyNoInteractions(certificateService);
        MockHttpSession noPerm = session(List.of(7L));
        noPerm.removeAttribute("perm");
        mvc.perform(get("/api/pqc/simulate?ca=X").session(noPerm)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("simülasyon: kapsam listesi okunur, CA değişimi kritiği kaldırır, scope yazılır")
    void simulateOk() throws Exception {
        CertificateDto a = row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 7L);
        a.setPqcInputs(new CertificateDto.PqcInputs("AFFECTED", List.of("CN=Ca One"), "INTERMEDIATE", true, "X25519MLKEM768"));
        when(certificateService.getAllLatestForTeams(eq(List.of(7L)))).thenReturn(List.of(a, row("b.com", "READY", List.of(), 7L)));
        mvc.perform(get("/api/pqc/simulate").param("ca", "CN=Ca One").param("target", "chain").session(session(List.of(7L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.simulation").value(true))
                .andExpect(jsonPath("$.data.scope").value("mine"))
                .andExpect(jsonPath("$.data.matched").value(1))
                .andExpect(jsonPath("$.data.changed").value(1))
                .andExpect(jsonPath("$.data.before.CRITICAL").value(1))
                .andExpect(jsonPath("$.data.after.CRITICAL").value(0));
        verify(certificateService).getAllLatestForTeams(eq(List.of(7L)));
        verifyNoMoreInteractions(certificateService);
    }
}
