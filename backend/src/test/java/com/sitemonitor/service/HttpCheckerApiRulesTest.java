package com.sitemonitor.service;

import com.sitemonitor.service.http.HttpApiRules;
import com.sitemonitor.service.http.HttpRequestOptions;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * İ3 §15 (2026-12-03): API doğrulama kuralları UÇTAN UCA (yerel HttpServer) — başlık, yönlendirme sonrası son adres, boyut
 * ve çoklu JSON kuralı gerçek yanıta karşı. Kuralların isteği DEĞİŞTİRMEDİĞİ (sunucu aynı isteği görür) de burada sınanır.
 */
class HttpCheckerApiRulesTest {

    private HttpServer server;
    private final List<Map<String, List<String>>> seenHeaders = Collections.synchronizedList(new ArrayList<>());
    private volatile String responseBody = "{\"status\":\"UP\",\"latency_ms\":120}";
    private HttpCheckerService svc;
    private String base;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            seenHeaders.add(Map.copyOf(ex.getRequestHeaders()));
            if (ex.getRequestURI().getPath().equals("/go")) {
                ex.getResponseHeaders().add("Location", "/landed/page");
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.getResponseHeaders().add("X-Cache", "HIT");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq(TrustEvaluator.CA_BUNDLE_KEY), anyString())).thenReturn("");
        when(settings.getBoolean("site.monitor.monitoring.allow-loopback-targets", false)).thenReturn(true);
        when(settings.getBoolean("site.monitor.monitoring.allow-internal-targets", true)).thenReturn(true);
        svc = new HttpCheckerService(new TrustEvaluator(settings), mock(CaAutoPinService.class), new SsrfGuard(settings));
        svc.init();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private static HttpRequestOptions rules(String logic, HttpApiRules.Rule... rules) {
        return new HttpRequestOptions(null, null, null, null, null, null, null, new HttpApiRules.RuleSet(List.of(rules), logic));
    }

    private Map<String, Object> check(String path, HttpRequestOptions o) {
        return svc.check(base + path, "GET", "200-399", 5000, false, true, false, o);
    }

    @Test
    @DisplayName("kurallar sağlanınca sağlıklı; istek kuralsız eşinin aynısı (ek başlık yok)")
    void rulesMet_requestUnchanged() {
        Map<String, Object> plain = svc.check(base + "/x", "GET", "200-399", 5000, false, true, false);
        Map<String, Object> r = check("/x", rules("AND",
                new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "UP", null, null),
                new HttpApiRules.Rule("JSON", "$.latency_ms", null, "LT", "500", null, null),
                new HttpApiRules.Rule("HEADER", null, "x-cache", "EQ", "HIT", null, null),
                new HttpApiRules.Rule("SIZE", null, null, "RANGE", null, 5L, 1000L)));
        assertThat(plain.get("ok")).isEqualTo(true);
        assertThat(r.get("ok")).isEqualTo(true);
        assertThat(r).doesNotContainKey("json_assertion_failed");
        assertThat(seenHeaders).hasSize(2);
        assertThat(seenHeaders.get(1).keySet()).isEqualTo(seenHeaders.get(0).keySet());
    }

    @Test
    @DisplayName("düşen kural: ok=false, neden API öneki, BODY_ASSERTION tanısı, json_assertion_failed")
    void ruleFailed_bodyAssertion() {
        responseBody = "{\"status\":\"DEGRADED\",\"latency_ms\":900}";
        Map<String, Object> r = check("/x", rules("AND",
                new HttpApiRules.Rule("JSON", "$.latency_ms", null, "LT", "500", null, null)));
        assertThat(r.get("ok")).isEqualTo(false);
        assertThat(r.get("http_status")).isEqualTo(200);
        assertThat((String) r.get("error")).startsWith(HttpApiRules.FAIL_PREFIX).contains("$.latency_ms = 900");
        assertThat(r.get("json_assertion_failed")).isEqualTo(true);
        assertThat(r.get("error_detail").toString()).contains("BODY_ASSERTION");
    }

    @Test
    @DisplayName("son adres kuralı yönlendirmeden SONRAKİ adrese bakar")
    void finalUrl_afterRedirect() {
        assertThat(check("/go", rules("AND", new HttpApiRules.Rule("FINAL_URL", null, null, "PREFIX", "/landed", null, null))).get("ok"))
                .isEqualTo(true);
        Map<String, Object> r = check("/go", rules("AND", new HttpApiRules.Rule("FINAL_URL", null, null, "PREFIX", "/go", null, null)));
        assertThat(r.get("ok")).isEqualTo(false);
        assertThat((String) r.get("error")).contains("son adres").contains("/landed/page");
    }

    @Test
    @DisplayName("yalnız başlık kuralı gövdeyi tamponlamaz; yavaşlık ölçümü (withoutJsonAssertion) kuralları atar")
    void headerOnly_noBodyCapture_slowDropsRules() {
        HttpRequestOptions o = rules("AND", new HttpApiRules.Rule("HEADER", null, "X-Cache", "EXISTS", null, null, null));
        assertThat(o.needsBody()).isFalse();
        assertThat(check("/x", o).get("ok")).isEqualTo(true);
        assertThat(o.withoutJsonAssertion()).isSameAs(HttpRequestOptions.NONE);
        HttpRequestOptions withBody = rules("OR", new HttpApiRules.Rule("SIZE", null, null, "RANGE", null, 1L, null));
        assertThat(withBody.needsBody()).isTrue();
        assertThat(withBody.isEmpty()).isFalse();
        assertThat(new HttpRequestOptions(null, null, null, null, null, null, null).isEmpty()).isTrue();
    }
}
