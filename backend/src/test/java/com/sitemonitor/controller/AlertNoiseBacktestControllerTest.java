package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AlertNoiseBacktestService;
import com.sitemonitor.service.PermissionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gürültü geri-testi ucu (R3 Öneri 12): izin, alan doğrulaması, 404 kodu (eski pod'un 404'ünden ayrı), eşzamanlılık kapısı
 * dakika hakkını harcamaz, dakika sınırı, okuma hatası 503.
 */
class AlertNoiseBacktestControllerTest {

    AlertNoiseBacktestService service;
    PermissionService permissions;
    AlertNoiseBacktestController controller;
    MockHttpSession session;
    AtomicLong clock = new AtomicLong(1_000_000L);
    AlertNoiseBacktestService.Target target = new AlertNoiseBacktestService.Target("http", 1L, "Mağaza", 5L, true);

    @BeforeEach
    void setUp() {
        service = mock(AlertNoiseBacktestService.class);
        permissions = mock(PermissionService.class);
        controller = new AlertNoiseBacktestController(service, permissions);
        controller.nowMs = clock::get;
        session = new MockHttpSession();
        session.setAttribute("username", "ayse");
        session.setAttribute("systemRole", "ADMIN");
        when(service.resolve(eq("http"), eq("https://a/"), any(), any(), anyBoolean())).thenReturn(target);
        when(service.run(any(), any())).thenReturn(new HashMap<>(Map.of("approximate", true)));
    }

    Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        m.put("monitor_type", "http");
        m.put("target", "https://a/");
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    @DisplayName("başarılı yanıt; izin monitoring.read/view istenir; aday değerler servise geçer")
    void ok() {
        ResponseEntity<Map<String, Object>> r = controller.backtest(body("confirm_attempts", 5, "confirm_interval_seconds", "60",
                "slow_threshold_ms", 2500), session);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).containsEntry("success", true);
        verify(permissions).require(session, "monitoring.read", "view");
        verify(service).run(eq(target), eq(new AlertNoiseBacktestService.Request("http", "https://a/", 1L, 5, 60, 2500)));
    }

    @Test
    @DisplayName("doğrulama: tür, hedef, aralık dışı / kesirli / metin değerler alan hatası (sorgu yok)")
    void validation() {
        assertThatThrownBy(() -> controller.backtest(body("monitor_type", "dns"), session))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> controller.backtest(body("target", " "), session)).isInstanceOf(FieldValidationException.class);
        for (Object bad : List.of(11, -1, 2.5, "3a", true)) {
            assertThatThrownBy(() -> controller.backtest(body("confirm_attempts", bad), session))
                    .isInstanceOf(FieldValidationException.class);
        }
        assertThatThrownBy(() -> controller.backtest(body("confirm_interval_seconds", 4), session)).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> controller.backtest(body("slow_threshold_ms", 0), session)).isInstanceOf(FieldValidationException.class);
        verify(service, never()).run(any(), any());
    }

    @Test
    @DisplayName("2026-12-24: takımsız izleme yalnız tüm izlemeyi gören oturuma açılır — genel yönetici true, kapsamlı yönetici false")
    void teamlessVisibilityFollowsSeesAllMonitoring() {
        controller.backtest(body(), session);
        verify(service).resolve(eq("http"), eq("https://a/"), any(), any(), eq(true));

        MockHttpSession scoped = new MockHttpSession();
        scoped.setAttribute("username", "mehmet");
        scoped.setAttribute("systemRole", "ADMIN");
        scoped.setAttribute("viewTeamIds", List.of(5L));
        controller.backtest(body(), scoped);
        verify(service).resolve(eq("http"), eq("https://a/"), any(), any(), eq(false));
    }

    @Test
    @DisplayName("görülemeyen / bulunmayan izleme → 404 NOISE_BACKTEST_MONITOR_NOT_FOUND, dakika hakkı harcanmaz")
    void notFound() {
        when(service.resolve(anyString(), anyString(), any(), any(), anyBoolean())).thenReturn(null);
        ResponseEntity<Map<String, Object>> r = controller.backtest(body(), session);
        assertThat(r.getStatusCode().value()).isEqualTo(404);
        assertThat(r.getBody()).containsEntry("code", "NOISE_BACKTEST_MONITOR_NOT_FOUND");
        assertThat(controller.takeMinute(session)).isZero();
    }

    @Test
    @DisplayName("eşzamanlılık dolu → 429 NOISE_BACKTEST_BUSY + Retry-After, dakika hakkı harcanmaz")
    void busyDoesNotSpendMinute() throws Exception {
        controller.slots.acquire(AlertNoiseBacktestController.CONCURRENCY);
        try {
            for (int i = 0; i < 10; i++) {
                ResponseEntity<Map<String, Object>> r = controller.backtest(body(), session);
                assertThat(r.getStatusCode().value()).isEqualTo(429);
                assertThat(r.getBody()).containsEntry("code", "NOISE_BACKTEST_BUSY");
                assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
            }
        } finally {
            controller.slots.release(AlertNoiseBacktestController.CONCURRENCY);
        }
        assertThat(controller.backtest(body(), session).getStatusCode().value()).isEqualTo(200);
        verify(service, org.mockito.Mockito.times(1)).run(any(), any());
    }

    @Test
    @DisplayName("dakikada 6 geri-test; 7. → 429 RATE_LIMITED + Retry-After; dakika dolunca yeniden")
    void perMinute() {
        for (int i = 0; i < AlertNoiseBacktestController.PER_MINUTE; i++) {
            assertThat(controller.backtest(body(), session).getStatusCode().value()).isEqualTo(200);
        }
        ResponseEntity<Map<String, Object>> r = controller.backtest(body(), session);
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody()).containsEntry("code", "RATE_LIMITED");
        assertThat(r.getBody().get("retry_after_seconds")).isEqualTo(60L);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(controller.slots.availablePermits()).isEqualTo(AlertNoiseBacktestController.CONCURRENCY);
        clock.addAndGet(60_001);
        assertThat(controller.backtest(body(), session).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("okuma hatası → 503 DB_UNAVAILABLE ve izin bırakılır")
    void readFailure() {
        when(service.run(any(), any())).thenThrow(new RuntimeException("db down"));
        ResponseEntity<Map<String, Object>> r = controller.backtest(body(), session);
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).containsEntry("code", "DB_UNAVAILABLE");
        assertThat(controller.slots.availablePermits()).isEqualTo(AlertNoiseBacktestController.CONCURRENCY);
        when(service.resolve(anyString(), anyString(), isNull(), any(), anyBoolean())).thenThrow(new RuntimeException("db down"));
        assertThat(controller.backtest(body(), session).getStatusCode().value()).isEqualTo(503);
    }
}
