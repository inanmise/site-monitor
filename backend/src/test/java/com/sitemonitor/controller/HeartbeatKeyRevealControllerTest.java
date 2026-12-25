package com.sitemonitor.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sitemonitor.config.RequestLoggingFilter;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.SecretCipher;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.heartbeat.HeartbeatKeys;
import com.sitemonitor.service.lockout.PersistedRowLimits;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Nabız anahtarını YENİDEN göster ucu (2026-12-25, kullanıcı isteği). Kapı = anahtar yenileme kuralı ({@code monitoring.crud/edit}
 * + izlemenin KENDİ takımı): takım üyesi USER / TEAM_ADMIN, takımı yöneten müdür ve global yönetici görür; AUDIT, takım erişim
 * paylaşımı (VIEW / EDIT / DELETE) ve 7/24 operatörü 403; göremediği izleme 404. Anahtar yok 404, kopya yok / eski 409,
 * çözülemiyor 409, sınır 429. Anahtar denetime, hata gövdesine ve günlüğe düşmez; yanıt no-store.
 */
@WebMvcTest(HeartbeatKeyRevealController.class)
class HeartbeatKeyRevealControllerTest {

    private static final String KEY = "hbk_Gizli-Nabiz-Anahtari-1234567890abcdefXYZ";
    private static final String ENC = "enc:v1:sifreli-kopya";
    private static final String URL = "/api/monitoring/heartbeat/41/key/reveal";

    @Autowired MockMvc mvc;
    @Autowired HeartbeatKeyRevealController controller;

    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @MockitoBean HeartbeatMonitorRepository repo;
    @MockitoBean SecretCipher secretCipher;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;

    private HeartbeatMonitor monitor;

    @BeforeEach
    void defaults() {
        ((Map<?, ?>) ReflectionTestUtils.getField(controller, "attempts")).clear();
        controller.setRowLimits(null);
        monitor = new HeartbeatMonitor();
        monitor.setId(41L);
        monitor.setName("Gece yedeği");
        monitor.setTeamId(5L);
        monitor.setKeyHash(HeartbeatKeys.hash(KEY));
        monitor.setKeyHint(HeartbeatKeys.hint(KEY));
        monitor.setKeyEnc(ENC);
        monitor.setKeyCreatedAt("2026-12-25T08:00:00Z");
        when(repo.findById(41L)).thenReturn(Optional.of(monitor));
        when(repo.findById(99L)).thenReturn(Optional.empty());
        when(secretCipher.decrypt(ENC)).thenReturn(KEY);
    }

    // ── Oturumlar ──────────────────────────────────────────────────────────────────────────────────────

    private static MockHttpSession base(String role, Long userId) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "kullanici" + userId);
        s.setAttribute("userId", userId);
        s.setAttribute("systemRole", role);
        return s;
    }

    private static MockHttpSession globalAdmin() {
        return base("ADMIN", 1L);
    }

    private static MockHttpSession scopedAdmin(Long userId, List<Long> view, List<Long> manage) {
        MockHttpSession s = base("ADMIN", userId);
        s.setAttribute("teamId", view.get(0));
        s.setAttribute("viewTeamIds", new ArrayList<>(view));
        s.setAttribute("manageTeamIds", new ArrayList<>(manage));
        s.setAttribute("memberTeamIds", List.of(view.get(0)));
        return s;
    }

    private static MockHttpSession member(String role, Long team, List<Long> manage, Long userId) {
        MockHttpSession s = base(role, userId);
        s.setAttribute("teamId", team);
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("memberTeamIds", List.of(team));
        s.setAttribute("manageTeamIds", new ArrayList<>(manage));
        return s;
    }

    private void verifyNeverRevealed() {
        verify(secretCipher, never()).decrypt(anyString());
        verify(auditService, never()).recordAction(eq("HEARTBEAT_KEY_REVEAL"), any(HttpSession.class), anyString(),
                anyString(), anyString(), any());
    }

    // ── Kim görebilir ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("takım üyesi USER: anahtar + ipucu + oluşturma anı döner, yanıt no-store; denetim ipucu yazar, ANAHTARI yazmaz")
    void memberReveals() throws Exception {
        MvcResult r = mvc.perform(post(URL).session(member("USER", 5L, List.of(), 10L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.key").value(KEY))
                .andExpect(jsonPath("$.data.key_hint").value(HeartbeatKeys.hint(KEY)))
                .andExpect(jsonPath("$.data.created_at").value("2026-12-25T08:00:00Z"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Pragma", "no-cache"))
                .andReturn();
        assertThat(r.getResponse().getContentAsString()).doesNotContain(ENC).doesNotContain(monitor.getKeyHash());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditService).recordAction(eq("HEARTBEAT_KEY_REVEAL"), any(HttpSession.class), eq("HEARTBEAT_MONITOR"),
                eq("41"), eq("Gece yedeği"), detail.capture());
        assertThat(detail.getValue())
                .contains("\"monitor_id\":41").contains("\"team_id\":5").contains(HeartbeatKeys.hint(KEY))
                .doesNotContain(KEY).doesNotContain(ENC).doesNotContain(monitor.getKeyHash());
        verify(permissionService).require(any(HttpSession.class), eq("monitoring.crud"), eq("edit"));
    }

    @Test
    @DisplayName("TEAM_ADMIN, takımı yöneten müdür ve global yönetici → 200")
    void ownScopeRoles() throws Exception {
        for (MockHttpSession s : List.of(
                member("TEAM_ADMIN", 5L, List.of(5L), 11L),
                scopedAdmin(2L, List.of(5L, 9L), List.of(5L, 9L)),
                globalAdmin())) {
            mvc.perform(post(URL).session(s)).andExpect(status().isOk()).andExpect(jsonPath("$.data.key").value(KEY));
        }
    }

    @Test
    @DisplayName("AUDIT, yalnız gören (yönetmeyen) müdür, VIEW / EDIT / DELETE paylaşımı ve 7/24 operatörü → 403 HEARTBEAT_KEY_OWN_TEAM")
    void notOwnScopeIsForbidden() throws Exception {
        MockHttpSession noc = member("USER", 3L, List.of(), 13L);
        noc.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        noc.setAttribute(SessionScope.ATTR_NOC_TEAM_IDS, List.of(3L));
        MockHttpSession viewGrant = member("USER", 9L, List.of(), 20L);
        viewGrant.setAttribute(SessionScope.ATTR_GRANT_VIEW, new ArrayList<>(List.of(5L)));
        MockHttpSession editGrant = member("USER", 9L, List.of(), 21L);
        for (String a : List.of(SessionScope.ATTR_GRANT_VIEW, SessionScope.ATTR_GRANT_EXECUTE,
                SessionScope.ATTR_GRANT_EDIT, SessionScope.ATTR_GRANT_DELETE)) {
            editGrant.setAttribute(a, new ArrayList<>(List.of(5L)));
        }
        for (MockHttpSession s : List.of(
                base("AUDIT", 12L),
                scopedAdmin(3L, List.of(9L, 5L), List.of(9L)),
                viewGrant, editGrant, noc)) {
            String body = mvc.perform(post(URL).session(s))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("HEARTBEAT_KEY_OWN_TEAM"))
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain(KEY);
        }
        verifyNeverRevealed();
    }

    @Test
    @DisplayName("göremediği takımın izlemesi ve olmayan izleme → 404 NOT_FOUND (varlık sızmaz); izin yoksa 403")
    void invisibleOrMissingIsNotFound() throws Exception {
        mvc.perform(post(URL).session(member("USER", 9L, List.of(), 30L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/monitoring/heartbeat/99/key/reveal").session(globalAdmin()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        doThrow(new SecurityException("Bu işlem için yetkiniz yok"))
                .when(permissionService).require(any(HttpSession.class), eq("monitoring.crud"), eq("edit"));
        mvc.perform(post(URL).session(globalAdmin())).andExpect(status().isForbidden());
        verifyNeverRevealed();
    }

    // ── Anahtar durumu ─────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("anahtarı yok → 404 HEARTBEAT_NO_KEY; kopya yok (sürüm öncesi anahtar) → 409 HEARTBEAT_KEY_NOT_STORED; kota harcanmaz")
    void noKeyAndNotStored() throws Exception {
        monitor.setKeyHash(null);
        monitor.setKeyEnc(null);
        mvc.perform(post(URL).session(globalAdmin()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HEARTBEAT_NO_KEY"));
        monitor.setKeyHash(HeartbeatKeys.hash(KEY));
        for (String enc : new String[] {null, "", "  "}) {
            monitor.setKeyEnc(enc);
            mvc.perform(post(URL).session(globalAdmin()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("HEARTBEAT_KEY_NOT_STORED"))
                    .andExpect(jsonPath("$.error").value(containsString("yenileyin")));
        }
        verifyNeverRevealed();
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(controller, "attempts")).as("bilgi vermeyen ret kota harcamaz").isEmpty();
    }

    @Test
    @DisplayName("kopya çözülemiyor → 409 HEARTBEAT_KEY_UNREADABLE; kopya başka (eski) anahtara ait → 409 NOT_STORED; ikisi de denetlenmez, kota harcanmaz")
    void unreadableAndStaleCopy() throws Exception {
        when(secretCipher.decrypt(ENC)).thenReturn(null);
        mvc.perform(post(URL).session(globalAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HEARTBEAT_KEY_UNREADABLE"));
        // Eski sürüm bir pod yeniledi: özet yeni, kopya eski anahtarın
        when(secretCipher.decrypt(ENC)).thenReturn("hbk_eski-anahtar-baska");
        String body = mvc.perform(post(URL).session(globalAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HEARTBEAT_KEY_NOT_STORED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("hbk_eski-anahtar-baska");
        verify(auditService, never()).recordAction(eq("HEARTBEAT_KEY_REVEAL"), any(HttpSession.class), anyString(),
                anyString(), anyString(), any());
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(controller, "attempts")).as("409 retleri kota harcamaz").isEmpty();
    }

    // ── Sınırlar ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kullanıcı başına dakikada 10: 11. istek 429 RATE_LIMITED + Retry-After + no-store, anahtar dönmez; başka kullanıcı etkilenmez")
    void minuteRateLimit() throws Exception {
        MockHttpSession admin = base("ADMIN", 77L);
        for (int i = 0; i < HeartbeatKeyRevealController.MAX_PER_MINUTE; i++) {
            mvc.perform(post(URL).session(admin)).andExpect(status().isOk());
        }
        String body = mvc.perform(post(URL).session(admin))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.retry_after_seconds").isNumber())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(KEY);
        mvc.perform(post(URL).session(base("ADMIN", 78L))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("saatte 30 ve dakikada 10 kayan pencere (pod kuyruğu)")
    void hourAndMinuteWindow() {
        long t0 = 1_000_000_000L;
        for (int i = 0; i < HeartbeatKeyRevealController.MAX_PER_HOUR; i++) {
            assertThat(controller.tryAcquire("u:hour", t0 + i * 61_000L)).isZero();
        }
        assertThat(controller.tryAcquire("u:hour", t0 + 30 * 61_000L)).isPositive().isLessThanOrEqualTo(3600L);
        assertThat(controller.tryAcquire("u:hour", t0 + HeartbeatKeyRevealController.HOUR_MS)).isZero();
        long t1 = t0 + 10 * HeartbeatKeyRevealController.HOUR_MS;
        for (int i = 0; i < HeartbeatKeyRevealController.MAX_PER_MINUTE; i++) {
            assertThat(controller.tryAcquire("u:minute", t1 + i)).isZero();
        }
        assertThat(controller.tryAcquire("u:minute", t1 + 500)).isBetween(1L, 60L);
        assertThat(controller.tryAcquire("u:minute", t1 + HeartbeatKeyRevealController.MINUTE_MS)).isZero();
    }

    @Test
    @DisplayName("küme geneli: başka pod'larda bu dakika 10 gösterim → İLK istek bile 429, çözme yok, pod kuyruğuna yazılmaz")
    void clusterLimit() throws Exception {
        PersistedRowLimits limits = mock(PersistedRowLimits.class);
        long now = System.currentTimeMillis();
        when(limits.heartbeatKeyReveals(eq(91L), eq("kullanici91"), anyLong(), eq(60_000L), eq(3_600_000L)))
                .thenReturn(new PersistedRowLimits.Window(10, now - 20_000L, 10, now - 20_000L));
        controller.setRowLimits(limits);
        mvc.perform(post(URL).session(base("ADMIN", 91L)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retry_after_seconds").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.greaterThanOrEqualTo(38), org.hamcrest.Matchers.lessThanOrEqualTo(42))));
        verify(secretCipher, never()).decrypt(anyString());
        Map<?, ?> attempts = (Map<?, ?>) ReflectionTestUtils.getField(controller, "attempts");
        assertThat(attempts.containsKey("u:91")).isFalse();
        // saatlik: en eski + 1 sa + 1 sn − şimdi
        long t = 5_000_000_000L;
        when(limits.heartbeatKeyReveals(eq(92L), any(), eq(t), anyLong(), anyLong()))
                .thenReturn(new PersistedRowLimits.Window(2, t - 5_000L, 30, t - 3_000_000L));
        assertThat(controller.clusterRetryAfter(base("ADMIN", 92L), t)).isEqualTo((3_600_000L - 3_000_000L + 1_000L) / 1000L);
        // okunamadı → pod kuyruğu karar verir
        when(limits.heartbeatKeyReveals(eq(93L), any(), anyLong(), anyLong(), anyLong())).thenReturn(null);
        mvc.perform(post(URL).session(base("ADMIN", 93L))).andExpect(status().isOk());
    }

    // ── Günlük ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("istek / yanıt günlüğü TRACE iken bile anahtar HİÇBİR günlük satırına düşmez")
    void keyNeverLogged() throws Exception {
        Logger filterLogger = (Logger) LoggerFactory.getLogger(RequestLoggingFilter.class);
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level before = filterLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        filterLogger.setLevel(Level.TRACE);
        try {
            mvc.perform(post(URL).session(globalAdmin())).andExpect(status().isOk());
            List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(lines).isNotEmpty();
            assertThat(String.join("\n", lines)).doesNotContain(KEY).doesNotContain(ENC);
            assertThat(lines).anyMatch(l -> l.contains("/key/reveal") && l.contains("[omitted: sensitive endpoint]"));
        } finally {
            filterLogger.setLevel(before);
            root.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("canReveal: izin + KENDİ takım; paylaşım, AUDIT, 7/24 ve izinsizlik hayır")
    void canRevealRule() {
        assertThat(HeartbeatKeyRevealController.canReveal(globalAdmin(), true, 5L)).isTrue();
        assertThat(HeartbeatKeyRevealController.canReveal(globalAdmin(), false, 5L)).isFalse();
        assertThat(HeartbeatKeyRevealController.canReveal(member("USER", 5L, List.of(), 6L), true, 5L)).isTrue();
        assertThat(HeartbeatKeyRevealController.canReveal(member("USER", 5L, List.of(), 6L), true, 9L)).isFalse();
        MockHttpSession granted = member("USER", 9L, List.of(), 7L);
        granted.setAttribute(SessionScope.ATTR_GRANT_EDIT, List.of(5L));
        granted.setAttribute(SessionScope.ATTR_GRANT_DELETE, List.of(5L));
        assertThat(HeartbeatKeyRevealController.canReveal(granted, true, 5L)).isFalse();
        assertThat(HeartbeatKeyRevealController.canReveal(base("AUDIT", 8L), true, 5L)).isFalse();
    }
}
