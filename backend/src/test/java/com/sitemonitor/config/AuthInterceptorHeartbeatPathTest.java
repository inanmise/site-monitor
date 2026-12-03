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
        // Sonek harf dizisi: denetleyici büyük / küçük harf duyarsız tanır, bilinmeyeni 404 HEARTBEAT_UNKNOWN_SIGNAL ile
        // reddeder — oturum hatasına (401) düşmez (inceleme 2026-12-03)
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/other")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/FAIL")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/Start")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/" + "a".repeat(16))).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/" + "a".repeat(17))).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/st4rt")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abc/")).isFalse();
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
        // büyük harfli sonek de oturumsuz denetleyiciye ulaşır (denetleyici /FAIL = /fail)
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/FAIL")).isTrue();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/SUCCESS")).isTrue();
    }

    @Test
    @DisplayName("korumalı kalır: komşu yollar, kodlanmış eğik çizgi, tırmanma, yönetim uçları")
    void neighboursStayProtected() throws Exception {
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/start/extra")).isFalse();
        // normalize yolda "hb_abcdef/x" harf soneki gibi görünür — ham adresteki kodlanmış ayraç açmaz (inceleme 2026-12-03)
        assertThat(allowed("/api/public/heartbeat/hb_abcdef%2Fx")).isFalse();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef%2fstart")).isFalse();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef%5Cstart")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abcdef/fail",
                "/api/public/heartbeat/hb_abcdef/fail")).isTrue();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abcdef/fail",
                "/api/public/heartbeat/hb_abcdef%2Ffail")).isFalse();
        assertThat(AuthInterceptor.isHeartbeatPath("/api/public/heartbeat/hb_abcdef/fail",
                "/api/public/heartbeat/" + "%41".repeat(200))).isFalse();
        assertThat(allowed("/api/public/heartbeat/hb_abcdef/../../../admin/system")).isFalse();
        assertThat(allowed("/api/public/heartbeat")).isFalse();
        assertThat(allowed("/api/monitoring/heartbeat")).isFalse();
        assertThat(allowed("/api/monitoring/heartbeat/1/key")).isFalse();
        assertThat(allowed("/api;x/public/heartbeat/hb_abcdef/../../../monitoring/heartbeat")).isFalse();
    }
}
