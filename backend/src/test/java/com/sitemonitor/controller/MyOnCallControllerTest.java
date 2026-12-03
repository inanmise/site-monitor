package com.sitemonitor.controller;

import com.sitemonitor.model.OnCallReminderPref;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.OnCallReminderPrefRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.oncall.OnCallService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Nöbetlerim" uçları (İ3 §12, 2026-12-03): yalnız oturum sahibinin kendi dilimleri (başka kişinin kimliği / telefonu yok),
 * gün sınırı doğrulaması, hatırlatma tercihi (varsayılan kapalı, yalnız gönderilen alanlar, kanal şartı, izinli dakika listesi,
 * değişmeyen kayıt yazılmaz / denetlenmez).
 */
@WebMvcTest(MyOnCallController.class)
class MyOnCallControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean OnCallService onCall;
    @MockitoBean OnCallReminderPrefRepository prefs;
    @MockitoBean TeamRepository teams;
    @MockitoBean AuditService auditService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @BeforeEach
    void setUp() {
        when(prefs.findById(anyLong())).thenReturn(Optional.empty());
        when(prefs.save(any())).thenAnswer(i -> i.getArgument(0));
        Team t = new Team();
        t.setId(5L);
        t.setName("Ödeme Sistemleri");
        when(teams.findAllById(any())).thenReturn(List.of(t));
    }

    private static MockHttpSession me() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "ayse");
        s.setAttribute("userId", 10L);
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(5L));
        return s;
    }

    @Test
    @DisplayName("GET: kendi dilimleri (Z ile UTC), takım adı, varsayılan kapalı hatırlatma ve izinli dakikalar; kimlik sızmaz")
    void mine() throws Exception {
        Instant s1 = Instant.parse("2026-12-07T06:00:00Z");
        when(onCall.personalSlots(eq(10L), any(), any())).thenReturn(new OnCallService.PersonalTimeline(List.of(
                new OnCallService.PersonalSlot(5L, s1, s1.plusSeconds(7 * 86400), false, true)), false));
        mvc.perform(get("/api/me/oncall").session(me()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(60))
                .andExpect(jsonPath("$.data.slots[0].team_name").value("Ödeme Sistemleri"))
                .andExpect(jsonPath("$.data.slots[0].starts_at").value("2026-12-07T06:00:00Z"))
                .andExpect(jsonPath("$.data.slots[0].in_progress").value(true))
                .andExpect(jsonPath("$.data.slots[0].user_id").doesNotExist())
                .andExpect(jsonPath("$.data.reminder.enabled").value(false))
                .andExpect(jsonPath("$.data.reminder.minutes_before").value(60))
                .andExpect(jsonPath("$.data.reminder.push").value(true))
                .andExpect(jsonPath("$.data.reminder.mail").value(false))
                .andExpect(jsonPath("$.data.reminder_minutes.length()").value(6));
        verify(onCall).personalSlots(eq(10L), any(), any());   // HER ZAMAN oturumun kendi kimliği
    }

    @Test
    @DisplayName("GET days: 1..90 dışı / sayı değil → 400 alan 'days'")
    void daysValidation() throws Exception {
        mvc.perform(get("/api/me/oncall?days=0").session(me())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("days"));
        mvc.perform(get("/api/me/oncall?days=91").session(me())).andExpect(status().isBadRequest());
        mvc.perform(get("/api/me/oncall?days=abc").session(me())).andExpect(status().isBadRequest());
        verify(onCall, never()).personalSlots(any(), any(), any());
    }

    @Test
    @DisplayName("PUT: açma + kanal + dakika kaydedilir ve denetlenir (değerler, kimlik yok)")
    void saveReminder() throws Exception {
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"minutes_before\":30,\"mail\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.minutes_before").value(30))
                .andExpect(jsonPath("$.data.push").value(true))
                .andExpect(jsonPath("$.data.mail").value(true));
        verify(prefs).save(argThat(p -> p.getUserId().equals(10L) && p.getEnabled() && p.getMinutesBefore() == 30));
        verify(auditService).recordAction(eq("USER_ONCALL_REMINDER_SAVE"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("USER"), eq("10"), contains("\"minutes_before\":30"));
    }

    @Test
    @DisplayName("PUT doğrulama: listede olmayan dakika, metin boolean, açıkken kanal yok → 400 alan; hiçbir şey yazılmaz")
    void saveValidation() throws Exception {
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minutes_before\":45}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("minutes_before"));
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minutes_before\":60.5}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("minutes_before"));
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":\"yes\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("enabled"));
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"push\":false}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("channels"));
        verify(prefs, never()).save(any());
        verify(auditService, never()).recordAction(anyString(), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("PUT: değişmeyen tercih (ya da varsayılanla aynı gövde) yazılmaz / denetlenmez")
    void noopNotSaved() throws Exception {
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"minutes_before\":60}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false));
        OnCallReminderPref p = new OnCallReminderPref();
        p.setUserId(10L);
        p.setEnabled(true);
        p.setMinutesBefore(120);
        p.setPush(true);
        p.setMail(false);
        when(prefs.findById(10L)).thenReturn(Optional.of(p));
        mvc.perform(put("/api/me/oncall/reminder").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"minutes_before\":120}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(false))
                .andExpect(jsonPath("$.data.enabled").value(true));
        verify(prefs, never()).save(any());
    }
}
