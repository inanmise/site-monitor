package com.sitemonitor.controller;

import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.HttpMetricsService;
import com.sitemonitor.service.IncidentService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.incident.IncidentActionOpenSeriesService;
import com.sitemonitor.service.incident.IncidentPostmortemService;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Açık aksiyon serisi ucu (2026-12-24): kapı ve kapsam olaylar arası aksiyon listesiyle AYNI (incidents.view + okuma
 * kapsamı; global görüntüleyici / 7/24 hepsini görür); kapsam dışı takım 403; geçersiz parametre alanlı 400; satır
 * süzgeci servise {@code canReadIncident} olarak geçer. Salt okuma — denetim kaydı yok. Adlar sahte.
 */
@WebMvcTest(IncidentPostmortemController.class)
class IncidentActionOpenSeriesControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean IncidentService incidents;
    @MockitoBean IncidentPostmortemService pm;
    @MockitoBean PermissionService permissions;
    @MockitoBean AuditService audit;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;
    @MockitoBean IncidentActionOpenSeriesService openSeries;

    @BeforeEach
    void setUp() {
        when(openSeries.series(anyInt(), anyInt(), any(), anyBoolean(), any(), any(), anyBoolean()))
                .thenReturn(Map.of("months", 6, "open_now", 3));
    }

    private void grantView() {
        when(permissions.allows(any(HttpSession.class), eq("incidents.view"), eq("view"))).thenReturn(true);
    }

    private static MockHttpSession user(Long... teams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "kullanici7");
        s.setAttribute("userId", 7L);
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", new ArrayList<>(List.of(teams)));
        s.setAttribute("manageTeamIds", new ArrayList<Long>());
        return s;
    }

    private static MockHttpSession audit() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "denetci");
        s.setAttribute("userId", 8L);
        s.setAttribute("systemRole", "AUDIT");
        return s;
    }

    @Test
    @DisplayName("izin yoksa 403 ve servis çağrılmaz; varsayılanlar 6 ay / 50 gün / tüm takımlar")
    void gateAndDefaults() throws Exception {
        mvc.perform(get("/api/incidents/actions/open-series").session(user(5L))).andExpect(status().isForbidden());
        verifyNoInteractions(openSeries);
        clearInvocations(audit);   // 403 bir güvenlik olayı yazar; başarılı okuma hiçbir şey yazmamalı

        grantView();
        mvc.perform(get("/api/incidents/actions/open-series").session(user(5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.open_now").value(3));
        verify(openSeries).series(eq(6), eq(50), isNull(), eq(false), eq(List.of(5L)), any(), eq(false));
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("geçersiz months / days_over / team → 400 VALIDATION_FAILED + alan; servis çağrılmaz")
    void badParameters() throws Exception {
        grantView();
        for (String[] c : new String[][]{
                {"months", "4", "months"}, {"months", "abc", "months"}, {"months", "-6", "months"},
                {"days_over", "40", "days_over"}, {"days_over", "5000000", "days_over"},
                {"team", "x", "team"}, {"team", "0", "team"}, {"team", "-5", "team"},
                {"team", "1234567890123456789", "team"}}) {
            mvc.perform(get("/api/incidents/actions/open-series").param(c[0], c[1]).session(user(5L)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value(c[2]));
        }
        verifyNoInteractions(openSeries);
    }

    @Test
    @DisplayName("kapsam: kapsam dışı takım 403; kapsamdaki takım, takımsız ve 'all' geçer; seçimler servise iletilir")
    void scopeAndTeamFilter() throws Exception {
        grantView();
        mvc.perform(get("/api/incidents/actions/open-series").param("team", "6").session(user(5L)))
                .andExpect(status().isForbidden());
        verifyNoInteractions(openSeries);

        mvc.perform(get("/api/incidents/actions/open-series").param("team", "5").param("months", "12")
                        .param("days_over", "90").param("fresh", "1").session(user(5L)))
                .andExpect(status().isOk());
        verify(openSeries).series(eq(12), eq(90), eq("5"), eq(false), eq(List.of(5L)), any(), eq(true));

        mvc.perform(get("/api/incidents/actions/open-series").param("team", "none").param("months", "3")
                        .param("days_over", "30").session(user(5L)))
                .andExpect(status().isOk());
        verify(openSeries).series(eq(3), eq(30), eq("none"), eq(false), eq(List.of(5L)), any(), eq(false));

        mvc.perform(get("/api/incidents/actions/open-series").param("team", "ALL").session(user(5L)))
                .andExpect(status().isOk());
        verify(openSeries).series(eq(6), eq(50), isNull(), eq(false), eq(List.of(5L)), any(), eq(false));
    }

    @Test
    @DisplayName("satır süzgeci canReadIncident: kendi takımı okunur, başka takım okunmaz (aksiyon sahibi istisnası yok)")
    @SuppressWarnings("unchecked")
    void rowFilterIsCanReadIncident() throws Exception {
        grantView();
        mvc.perform(get("/api/incidents/actions/open-series").session(user(5L))).andExpect(status().isOk());
        ArgumentCaptor<BiPredicate<Long, Long>> can = ArgumentCaptor.forClass(BiPredicate.class);
        verify(openSeries).series(anyInt(), anyInt(), any(), anyBoolean(), any(), can.capture(), anyBoolean());
        assertThat(can.getValue().test(5L, 5L)).isTrue();
        assertThat(can.getValue().test(null, 5L)).isTrue();    // takımsız kayıt, giren takım kapsamda
        assertThat(can.getValue().test(9L, 9L)).isFalse();
        assertThat(can.getValue().test(null, null)).isFalse();
    }

    @Test
    @DisplayName("AUDIT (kapsamsız) ve 7/24 operatörü hepsini görür; her takımı süzebilir")
    void globalReaders() throws Exception {
        grantView();
        mvc.perform(get("/api/incidents/actions/open-series").param("team", "42").session(audit()))
                .andExpect(status().isOk());
        verify(openSeries).series(eq(6), eq(50), eq("42"), eq(true), isNull(), any(), eq(false));

        MockHttpSession noc = user(5L);
        noc.setAttribute("nocOperator", Boolean.TRUE);
        mvc.perform(get("/api/incidents/actions/open-series").param("team", "77").session(noc))
                .andExpect(status().isOk());
        verify(openSeries).series(eq(6), eq(50), eq("77"), eq(true), isNull(), any(), eq(false));
    }
}
