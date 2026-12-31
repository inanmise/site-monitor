package com.sitemonitor.controller;

import com.sitemonitor.model.MydashMailSend;
import com.sitemonitor.model.MydashMailSubscription;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MydashMailSubscriptionRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserPreferencesService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.mydash.MydashMailService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sabah özeti aboneliği uçları (P-D, 2026-12-25): yalnız oturum sahibinin kendi satırı, varsayılan kapalı, yalnız gönderilen
 * alanlar, sürüm zorunlu (409 {@code CONCURRENT_MODIFICATION} + {@code current_version}), alan hataları alanın adıyla,
 * değişiklik yoksa yazmaz / denetlemez, ham SMTP metni yerine neden kodu.
 */
@WebMvcTest(MydashMailController.class)
class MydashMailControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean MydashMailSubscriptionRepository subs;
    @MockitoBean MydashMailService mailService;
    @MockitoBean UserPreferencesService preferences;
    @MockitoBean AppUserRepository users;
    @MockitoBean AuditService auditService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    private final AtomicReference<MydashMailSubscription> stored = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        stored.set(null);
        when(subs.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(stored.get()));
        when(subs.saveAndFlush(any())).thenAnswer(i -> {
            MydashMailSubscription s = i.getArgument(0);
            s.setVersion(s.getVersion() == null ? 0L : s.getVersion() + 1);
            stored.set(s);
            return s;
        });
        when(mailService.serviceEnabled()).thenReturn(true);
        when(mailService.lastSend(anyLong())).thenReturn(Optional.empty());
        when(users.findOnCallReminderRows(anyCollection())).thenReturn(List.<Object[]>of(
                new Object[]{10L, "ayse", "Ayşe", "ayse@example.com", true, false, "tr"}));
        Map<String, Object> prefs = new LinkedHashMap<>();
        prefs.put("dashboard", Map.of("v", 1, "widgets", List.of(Map.of("id", "a", "type", "alerts_open", "size", "md")),
                "dashboards", List.of(Map.of("id", "sabah", "name", "Sabah panosu",
                        "widgets", List.of(Map.of("id", "b", "type", "monitor_health", "size", "md"))))));
        prefs.put("savedViews", Map.of("http", List.of(Map.of("name", "Kritik", "params", Map.of("stat", "down"))),
                "all", List.of(Map.of("name", "Sertifikalar", "params", Map.of()))));
        when(preferences.get(anyLong())).thenReturn(new UserPreferencesService.Snapshot(prefs, null));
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

    private static MydashMailSubscription row(boolean enabled) {
        MydashMailSubscription s = new MydashMailSubscription();
        s.setUserId(10L);
        s.setEnabled(enabled);
        s.setSendTime("07:30");
        s.setWeekdaysOnly(true);
        s.setDashboardId("main");
        s.setVersion(0L);
        s.setUpdatedAt("2026-12-24T09:00:00");
        return s;
    }

    @Test
    @DisplayName("GET satır yokken: kapalı, 08:00, yalnız hafta içi, sürüm 0, panolar ve yalnız adres tabanlı görünümler")
    void defaults() throws Exception {
        mvc.perform(get("/api/me/mydash-mail").session(me()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.time").value("08:00"))
                .andExpect(jsonPath("$.data.weekdays_only").value(true))
                .andExpect(jsonPath("$.data.dashboard_id").value("main"))
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.time_zone").value("Europe/Istanbul"))
                .andExpect(jsonPath("$.data.has_email").value(true))
                .andExpect(jsonPath("$.data.next_send").value(nullValue()))
                .andExpect(jsonPath("$.data.last").value(nullValue()))
                .andExpect(jsonPath("$.data.prefs_unreadable").value(false))
                .andExpect(jsonPath("$.data.dashboards[0].id").value("main"))
                .andExpect(jsonPath("$.data.dashboards[1].id").value("sabah"))
                .andExpect(jsonPath("$.data.views.length()").value(1))
                .andExpect(jsonPath("$.data.views[0].list").value("http"))
                .andExpect(jsonPath("$.data.limits.max_views").value(5));
        verify(subs, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("GET son gönderim: ham SMTP metni yerine neden kodu; açık abonelikte sonraki gönderim zamanı")
    void lastAndNext() throws Exception {
        stored.set(row(true));
        MydashMailSend s = new MydashMailSend();
        s.setSendDay("2026-12-24");
        s.setStatus("FAILED");
        s.setMailStatus("FAILED: 550 mailbox unavailable smtp.example.com:25");
        s.setClaimedAt("2026-12-24T04:30:00");
        s.setFinishedAt("2026-12-24T04:30:05");
        when(mailService.lastSend(10L)).thenReturn(Optional.of(s));
        String body = mvc.perform(get("/api/me/mydash-mail").session(me()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.last.status").value("FAILED"))
                .andExpect(jsonPath("$.data.last.reason").value("failed"))
                .andExpect(jsonPath("$.data.last.at").value("2026-12-24T04:30:05Z"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("smtp.example.com");
        assertThat(body).contains("\"next_send\":\"");
    }

    @Test
    @DisplayName("PUT ilk açma: yalnız gönderilen alanlar yazılır, sürüm artar, denetim kaydı")
    void enableFirstTime() throws Exception {
        mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"enabled\":true,\"time\":\"07:45\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.time").value("07:45"))
                .andExpect(jsonPath("$.data.weekdays_only").value(true))
                .andExpect(jsonPath("$.data.version").value(1));
        assertThat(stored.get().getUserId()).isEqualTo(10L);
        verify(auditService).recordAction(eq("USER_MYDASH_MAIL_SAVE"), any(HttpSession.class), any(HttpServletRequest.class),
                eq("USER"), eq("10"), contains("\"changed\":\"enabled,time\""));
    }

    @Test
    @DisplayName("PUT değişiklik yok: yazmaz, denetlemez, changed false")
    void noChange() throws Exception {
        stored.set(row(true));
        mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"enabled\":true,\"time\":\"07:30\",\"weekdays_only\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(false));
        verify(subs, never()).saveAndFlush(any());
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("PUT eski sürüm: 409 CONCURRENT_MODIFICATION + current_version, hiçbir şey yazılmaz")
    void staleVersion() throws Exception {
        stored.set(row(true));
        mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"enabled\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.current_version").value(1));
        verify(subs, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("PUT yarışı kaybeden kayıt (iyimser kilit): 409, denetim yok")
    void optimisticRace() throws Exception {
        stored.set(row(false));
        doThrow(new OptimisticLockingFailureException("x")).when(subs).saveAndFlush(any());
        mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"enabled\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("PUT alan hataları: sürüm yok, saat biçimi, takım panosu, bilinmeyen pano, fazla / tanımsız görünüm")
    void fieldErrors() throws Exception {
        String[][] cases = {
                {"{\"enabled\":true}", "version"},
                {"{\"version\":0,\"time\":\"25:00\"}", "time"},
                {"{\"version\":0,\"enabled\":\"evet\"}", "enabled"},
                {"{\"version\":0,\"dashboard_id\":\"team-5\"}", "dashboard_id"},
                {"{\"version\":0,\"dashboard_id\":\"yok\"}", "dashboard_id"},
                {"{\"version\":0,\"saved_views\":[{\"list\":\"system\",\"name\":\"x\"}]}", "saved_views"},
                {"{\"version\":0,\"saved_views\":[{\"list\":\"http\",\"name\":\"Silinmiş\"}]}", "saved_views"},
                {"{\"version\":0,\"saved_views\":[{\"list\":\"http\",\"name\":\"a\"},{\"list\":\"http\",\"name\":\"b\"},"
                        + "{\"list\":\"http\",\"name\":\"c\"},{\"list\":\"http\",\"name\":\"d\"},{\"list\":\"http\",\"name\":\"e\"},"
                        + "{\"list\":\"http\",\"name\":\"f\"}]}", "saved_views"},
        };
        for (String[] c : cases) {
            mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON).content(c[0]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value(c[1]));
        }
        verify(subs, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("PUT pano ve görünüm seçimi: kişinin kendi panosu ve kayıtlı görünümü kabul edilir")
    void boardAndViews() throws Exception {
        mvc.perform(put("/api/me/mydash-mail").session(me()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"dashboard_id\":\"sabah\",\"saved_views\":[{\"list\":\"http\",\"name\":\"Kritik\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dashboard_id").value("sabah"))
                .andExpect(jsonPath("$.data.saved_views[0].list").value("http"))
                .andExpect(jsonPath("$.data.saved_views[0].name").value("Kritik"));
    }

    @Test
    @DisplayName("Oturumsuz istek reddedilir")
    void anonymous() throws Exception {
        mvc.perform(get("/api/me/mydash-mail")).andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("Neden kodları")
    void reasons() {
        assertThat(MydashMailController.reasonOf(null)).isNull();
        assertThat(MydashMailController.reasonOf("SENT")).isNull();
        assertThat(MydashMailController.reasonOf("QUEUED_RETRY 421")).isEqualTo("queued");
        assertThat(MydashMailController.reasonOf("SKIPPED: kişinin e-posta adresi yok")).isEqualTo("no_email");
        assertThat(MydashMailController.reasonOf("SKIPPED: sistem bakımı")).isEqualTo("maintenance");
        assertThat(MydashMailController.reasonOf("SKIPPED: pasif kullanıcı")).isEqualTo("inactive");
        assertThat(MydashMailController.reasonOf("SKIPPED: e-posta kanalı kapalı")).isEqualTo("mail_off");
        assertThat(MydashMailController.reasonOf("FAILED: x")).isEqualTo("failed");
        assertThat(MydashMailController.reasonOf("SKIPPED: başka")).isEqualTo("skipped");
        assertThat(MydashMailController.wireVersion(null)).isZero();
        MydashMailSubscription s = new MydashMailSubscription();
        assertThat(MydashMailController.wireVersion(s)).isEqualTo(1);
        s.setVersion(3L);
        assertThat(MydashMailController.wireVersion(s)).isEqualTo(4);
    }
}
