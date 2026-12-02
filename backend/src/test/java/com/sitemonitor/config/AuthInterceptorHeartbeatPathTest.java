package com.sitemonitor.config;

import com.sitemonitor.controller.AuthController;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Genel nabız ucu (2026-11-26) oturumsuz açıktır; karar NORMALİZE yolla ve TAM desenle verilir: yalnız
 * {@code /api/public/heartbeat/<kimlik>[/start|/fail|/success]}. Komşu yollar, kodlanmış eğik çizgi ve yol tırmanması
 * korumalı kalır (401) — açık önek bir kapı arkası uca köprü olamaz.
 */
class AuthInterceptorHeartbeatPathTest {

    private final AuthInterceptor interceptor = new AuthInterceptor(mock(RememberMeService.class), mock(UserService.class),
            mock(AuthController.class), mock(AuditService.class));

    private boolean allowed(String uri) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        MockHttpServletResponse res = new MockHttpServletResponse();
        boolean ok = interceptor.preHandle(req, res, new Object());
        if (ok) assertThat(req.getSession(false)).as("genel yol oturum açmaz").isNull();
        return ok;
    }

    @Test
    @DisplayName("desen: kimlik + isteğe bağlı sinyal soneki")
    void pattern() {
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abcDEF0123456789abcdef")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/start")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/fail")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/success")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/other")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/start/x")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/ab")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/" + "a".repeat(41))).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb-abc")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeats/hb_abc")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/monitoring/heartbeat")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath(null)).isFalse();
    }

    @Test
    @DisplayName("oturumsuz geçer: sinyal yolları")
    void publicSignalPaths() throws Exception {
        assertThat(allowed("/api/public/heartbeat/hb_abcdef")).isTrue();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/start")).isTrue();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/fail")).isTrue();
    }

    @Test
    @DisplayName("korumalı kalır: komşu yollar, kodlanmış eğik çizgi, tırmanma, yönetim uçları")
    void neighboursStayProtected() throws Exception {
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/start/extra")).isFalse();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef%2Fx")).isFalse();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/../../../admin/system")).isFalse();
        assertThat(allowed("/api/public/heartbeat")).isFalse();
        assertThat(allowed("/api/monitoring/heartbeat")).isFalse();
        assertThat(allowed("/api/monitoring/heartbeat/1/key")).isFalse();
        assertThat(allowed("/api;x/public/heartbeat/hb_abcdef/../../../monitoring/heartbeat")).isFalse();
    }
}
