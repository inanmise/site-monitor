package com.sitemonitor.controller;

import com.sitemonitor.service.CertificateCheckerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PublicTlsCheckController — oturumsuz SSL / TLS / PQC denetleyicisi")
class PublicTlsCheckControllerTest {

    @Test
    @DisplayName("normalizeHost: URL / büyük harf / sondaki nokta / IDN kabul; IP, port, çöp red")
    void normalizeHost() {
        assertThat(PublicTlsCheckController.normalizeHost(" Example.COM. ")).isEqualTo("example.com");
        assertThat(PublicTlsCheckController.normalizeHost("https://www.example.com/a?b=1")).isEqualTo("www.example.com");
        assertThat(PublicTlsCheckController.normalizeHost("example.com/path")).isEqualTo("example.com");
        assertThat(PublicTlsCheckController.normalizeHost("bücher.example")).isEqualTo("xn--bcher-kva.example");
        assertThat(PublicTlsCheckController.normalizeHost("10.0.0.1")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost("example.com:8443")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost("[::1]")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost("localhost")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost("bad_host.example")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost("")).isNull();
        assertThat(PublicTlsCheckController.normalizeHost(null)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1",
            "0.0.0.0", "192.0.2.1", "198.18.0.1", "240.0.0.1", "224.0.0.1", "::1", "fe80::1", "fd00::1",
            "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::1", "2001:db8::1",
            "2001::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2", "2001:10::1", "2001:1f:ffff::1", "2001:20::1", "2001:2f::1"})
    @DisplayName("public olmayan adresler reddedilir")
    void nonPublic(String ip) throws Exception {
        assertThat(PublicTlsCheckController.nonPublicReason(InetAddress.getByName(ip))).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1.1.1", "142.250.0.1", "2606:4700::1111", "2001:4860:4860::8888", "2001:30::1"})
    @DisplayName("public adresler geçer")
    void isPublic(String ip) throws Exception {
        assertThat(PublicTlsCheckController.nonPublicReason(InetAddress.getByName(ip))).isNull();
    }

    @Test
    @DisplayName("Public ad → doğrulanan IP'ye sabit, port 443, 'default' TLS; yanıt yalnız izinli alanlar + değerlendirme")
    void happyPath() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "ok");
        raw.put("tls_version", "TLSv1.3");
        raw.put("cipher_suite", "TLS_AES_128_GCM_SHA256");
        raw.put("san", List.of("example.com"));
        raw.put("pq_key_exchange", "SUPPORTED");
        raw.put("chrome_p256_ca", "OK");
        raw.put("source_ip", "10.9.9.9");          // iç ayrıntı — dışarı çıkmamalı
        raw.put("source_port", 51234);
        when(checker.checkPinned(eq("example.com"), eq(443), any(), eq("default"), anyInt())).thenReturn(raw);
        PublicTlsCheckController c = controller(checker, "93.184.215.14");

        ResponseEntity<Map<String, Object>> r = c.check("https://example.com/", null, new MockHttpServletRequest());

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) r.getBody().get("data");
        assertThat(data).containsEntry("domain", "example.com").containsEntry("port", 443)
                .containsEntry("pq_key_exchange", "SUPPORTED").containsKey("assessment")
                .doesNotContainKeys("source_ip", "source_port");
        verify(checker).checkPinned(eq("example.com"), eq(443), eq(List.of("93.184.215.14")), eq("default"), anyInt());
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("2026-12-12: kuantum hazırlığı (pqc_level / pqc_reasons) oturumlu denetleyiciyle AYNI kuraldan; hata sonucunda seviye yok")
    void pqcReadinessCarried() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("status", "ok");
        ready.put("tls_version", "TLSv1.3");
        ready.put("tls13_supported", true);
        ready.put("pq_key_exchange", "SUPPORTED");
        ready.put("pq_kex_group", "X25519MLKEM768");
        ready.put("chrome_p256_ca", "OK");
        ready.put("public_key_algorithm", "RSA");
        ready.put("public_key_size", 2048);
        when(checker.checkPinned(eq("ready.example"), eq(443), any(), eq("default"), anyInt())).thenReturn(ready);
        Map<String, Object> data = (Map<String, Object>) controller(checker, "93.184.215.14")
                .check("ready.example", null, new MockHttpServletRequest()).getBody().get("data");
        assertThat(data).containsEntry("pqc_level", "READY").doesNotContainKey("pqc_reasons")
                .containsEntry("tls13_supported", true).containsEntry("pq_kex_group", "X25519MLKEM768");

        Map<String, Object> critical = new LinkedHashMap<>(ready);
        critical.put("chrome_p256_ca", "AFFECTED");
        critical.put("tls13_supported", false);
        when(checker.checkPinned(eq("crit.example"), eq(443), any(), eq("default"), anyInt())).thenReturn(critical);
        data = (Map<String, Object>) controller(checker, "93.184.215.14")
                .check("crit.example", null, new MockHttpServletRequest()).getBody().get("data");
        assertThat(data).containsEntry("pqc_level", "CRITICAL");
        assertThat((List<String>) data.get("pqc_reasons")).contains("CHROME_P256_CA", "NO_TLS13");

        Map<String, Object> err = new LinkedHashMap<>(Map.of("status", "error", "error", "connect timed out"));
        when(checker.checkPinned(eq("down.example"), eq(443), any(), eq("default"), anyInt())).thenReturn(err);
        data = (Map<String, Object>) controller(checker, "93.184.215.14")
                .check("down.example", null, new MockHttpServletRequest()).getBody().get("data");
        assertThat(data).doesNotContainKeys("pqc_level", "pqc_reasons");
    }

    @Test
    @DisplayName("allow-internal açık (varsayılan): iç adres denetlenir; loopback / metadata yine 403")
    void internalAllowedByDefault() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        when(checker.checkPinned(anyString(), anyInt(), any(), any(), anyInt())).thenReturn(new LinkedHashMap<>(Map.of("status", "ok")));
        assertThat(controller(checker, "10.0.0.5").check("app.example.test", null, new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(200);
        verify(checker).checkPinned(eq("app.example.test"), eq(443), eq(List.of("10.0.0.5")), eq("default"), anyInt());
        assertThat(controller(checker, "127.0.0.1").check("app.example.test", null, new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(403);
        assertThat(controller(checker, "10.0.0.5", "169.254.169.254").check("app.example.test", null, new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("allow-internal kapalı: ad iç adrese çözülüyorsa 403, bağlantı AÇILMAZ (tek bir iç adres yeter)")
    void internalResolutionRejected() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        PublicTlsCheckController c = controller(checker, "93.184.215.14", "10.0.0.5");
        c.allowInternal = false;
        ResponseEntity<Map<String, Object>> r = c.check("example.com", null, new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertThat(r.getBody()).containsEntry("code", "NOT_PUBLIC");
        verify(checker, never()).checkPinned(anyString(), anyInt(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("Geçersiz girdi 400; kapalıyken 404")
    void invalidAndDisabled() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        PublicTlsCheckController c = controller(checker, "93.184.215.14");
        assertThat(c.check("10.0.0.1", null, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(400);
        c.enabled = false;
        assertThat(c.check("example.com", null, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(404);
        verify(checker, never()).checkPinned(anyString(), anyInt(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("Proxy: yalnız ayarlı proxy (ziyaretçi adres veremez), kimliksiz; ad yerelde çözülemezse proxy'ye adla gider")
    void proxyPath() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        Map<String, Object> raw = new LinkedHashMap<>(Map.of("status", "ok", "tls_version", "TLSv1.3"));
        when(checker.checkViaProxy(eq("example.com"), eq(443), any(), eq("default"), anyInt())).thenReturn(raw);
        PublicTlsCheckController c = new PublicTlsCheckController(checker, null, 8) {
            @Override
            InetAddress[] resolve(String host) throws java.net.UnknownHostException {
                throw new java.net.UnknownHostException(host);
            }
        };
        c.proxyUrl = "http://proxy.example.test:8080";
        ResponseEntity<Map<String, Object>> r = c.check("example.com", "1", new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) r.getBody().get("data");
        assertThat(data).containsEntry("via", "proxy").doesNotContainKey("resolved_ip");
        verify(checker).checkViaProxy(eq("example.com"), eq(443),
                eq(new CertificateCheckerService.ProxyEndpoint("proxy.example.test", 8080, null, null)), eq("default"), anyInt());
        verify(checker, never()).checkPinned(anyString(), anyInt(), any(), any(), anyInt());
        // doğrudan yolda çözülemeyen ad denetlenmez
        assertThat(c.check("example.com", null, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(422);
    }

    @Test
    @DisplayName("allow-internal kapalıyken proxy kipinde de iç adres 403; proxy ayarı yoksa seçenek reddedilir")
    void proxyStillRejectsInternalAndNeedsConfig() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        PublicTlsCheckController c = controller(checker, "10.0.0.5");
        c.allowInternal = false;
        c.proxyUrl = "http://proxy.example.test:8080";
        assertThat(c.check("example.com", "1", new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        c.proxyUrl = "";
        assertThat(c.check("example.com", "1", new MockHttpServletRequest()).getBody()).containsEntry("code", "PROXY_UNAVAILABLE");
        verify(checker, never()).checkViaProxy(anyString(), anyInt(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("config: proxy adresi ve bilgi şeridi bağlantıları; bozuk girdiler atlanır")
    void config() {
        PublicTlsCheckController c = controller(mock(CertificateCheckerService.class), "93.184.215.14");
        c.proxyUrl = "http://proxy.example.test:3128";
        c.apmLinks = "APM prod|https://apm-prod.example.test, bozuk, APM test|https://apm-test.example.test,js|javascript:alert(1)";
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) c.config().getBody().get("data");
        assertThat(data).containsEntry("proxy_available", true).containsEntry("proxy_address", "http://proxy.example.test:3128")
                .containsEntry("apm_name", "Coremetry");
        assertThat(data.get("apm_links")).isEqualTo(List.of(
                Map.of("label", "APM prod", "url", "https://apm-prod.example.test"),
                Map.of("label", "APM test", "url", "https://apm-test.example.test")));
        assertThat(PublicTlsCheckController.proxyEndpoint("socks://x:1")).isNull();
        assertThat(PublicTlsCheckController.proxyEndpoint("")).isNull();
        c.enabled = false;
        assertThat(c.config().getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("Statik varsayılanlar (PublicCheckDefaults) geçerli: proxy ucu çözülür, iki şerit bağlantısı, ürün adı")
    void staticDefaultsAreWired() {
        PublicTlsCheckController c = controller(mock(CertificateCheckerService.class), "93.184.215.14");
        assertThat(c.proxyUrl).isEqualTo(PublicCheckDefaults.PROXY_URL);
        assertThat(PublicTlsCheckController.proxyEndpoint(PublicCheckDefaults.PROXY_URL)).isNotNull();
        assertThat(PublicTlsCheckController.parseLinks(PublicCheckDefaults.APM_LINKS)).hasSize(2);
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) c.config().getBody().get("data");
        assertThat(data).containsEntry("proxy_available", true).containsEntry("apm_name", PublicCheckDefaults.APM_NAME);
    }

    @Test
    @DisplayName("Yönetici ayarı: şerit ve proxy seçeneği kapatılabilir; kapalı proxy ile istek reddedilir")
    void adminTogglesHideBannerAndProxy() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        PublicTlsCheckController c = controller(checker, "93.184.215.14");
        com.sitemonitor.service.AppSettingsService settings = mock(com.sitemonitor.service.AppSettingsService.class);
        when(settings.getBoolean(PublicTlsCheckController.KEY_APM_BANNER, true)).thenReturn(false);
        when(settings.getBoolean(PublicTlsCheckController.KEY_PROXY_OPTION, true)).thenReturn(false);
        c.setAppSettings(settings);
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) c.config().getBody().get("data");
        assertThat(data).containsEntry("proxy_available", false).containsEntry("proxy_address", null);
        assertThat((List<?>) data.get("apm_links")).isEmpty();
        assertThat(c.check("example.com", "1", new MockHttpServletRequest()).getBody()).containsEntry("code", "PROXY_UNAVAILABLE");
        verify(checker, never()).checkViaProxy(anyString(), anyInt(), any(), any(), anyInt());
        // ayar okunamazsa varsayılan açık
        when(settings.getBoolean(PublicTlsCheckController.KEY_APM_BANNER, true)).thenThrow(new IllegalStateException("db"));
        @SuppressWarnings("unchecked") Map<String, Object> d2 = (Map<String, Object>) c.config().getBody().get("data");
        assertThat((List<?>) d2.get("apm_links")).isNotEmpty();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("2026-12-24 güvenlik: revocation_reason yanıtta (\"sorgulanmadı\" bilinmeyen gösterilir, yeşil değil)")
    void revocationReasonCarried() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "ok");
        raw.put("revocation_status", "UNKNOWN");
        raw.put("revocation_reason", "NOT_CHECKED");
        when(checker.checkPinned(eq("example.com"), eq(443), any(), eq("default"), anyInt())).thenReturn(raw);
        Map<String, Object> data = (Map<String, Object>) controller(checker, "93.184.215.14")
                .check("example.com", null, new MockHttpServletRequest()).getBody().get("data");
        assertThat(data).containsEntry("revocation_status", "UNKNOWN").containsEntry("revocation_reason", "NOT_CHECKED");
    }

    @Test
    @DisplayName("2026-12-24 güvenlik: aynı IP'den aynı anda en çok 2 denetim; üçüncüsü 429, sayaç bitince temizlenir")
    void perIpInFlightCap() throws Exception {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(checker.checkPinned(anyString(), anyInt(), any(), any(), anyInt())).thenAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return new LinkedHashMap<>(Map.of("status", "ok"));
        });
        PublicTlsCheckController c = controller(checker, "93.184.215.14");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<ResponseEntity<Map<String, Object>>> a =
                    pool.submit(() -> c.check("a.example", null, new MockHttpServletRequest()));
            java.util.concurrent.Future<ResponseEntity<Map<String, Object>>> b =
                    pool.submit(() -> c.check("b.example", null, new MockHttpServletRequest()));
            assertThat(entered.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            ResponseEntity<Map<String, Object>> third = c.check("c.example", null, new MockHttpServletRequest());
            assertThat(third.getStatusCode().value()).isEqualTo(429);
            assertThat(third.getBody()).containsEntry("code", "RATE_LIMITED");

            // Başka bir IP etkilenmez.
            assertThat(c.enterIp("198.51.100.7")).isTrue();
            c.leaveIp("198.51.100.7");

            release.countDown();
            assertThat(a.get(20, java.util.concurrent.TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
            assertThat(b.get(20, java.util.concurrent.TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
            assertThat(c.inFlightIps()).isZero();
            assertThat(c.check("d.example", null, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(200);
            assertThat(c.inFlightIps()).isZero();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("enterIp / leaveIp: sınır 2, boşalınca kayıt silinir")
    void enterLeaveRule() {
        PublicTlsCheckController c = controller(mock(CertificateCheckerService.class), "93.184.215.14");
        assertThat(c.enterIp("203.0.113.1")).isTrue();
        assertThat(c.enterIp("203.0.113.1")).isTrue();
        assertThat(c.enterIp("203.0.113.1")).isFalse();
        c.leaveIp("203.0.113.1");
        assertThat(c.enterIp("203.0.113.1")).isTrue();
        c.leaveIp("203.0.113.1");
        c.leaveIp("203.0.113.1");
        assertThat(c.inFlightIps()).isZero();
        c.leaveIp("203.0.113.1");
        assertThat(c.inFlightIps()).isZero();
    }

    @Test
    @DisplayName("2026-12-24 prod kapısı: Teredo (2001::/32) ve ORCHID (2001:10::/28, 2001:20::/28) adresleri reddedilir")
    void teredoAndOrchidRejected() throws Exception {
        assertThat(PublicTlsCheckController.nonPublicReason(InetAddress.getByName("2001:0:4136:e378:8000:63bf:3fff:fdd2")))
                .isEqualTo("teredo");
        assertThat(PublicTlsCheckController.nonPublicReason(InetAddress.getByName("2001:10::1"))).isEqualTo("orchid");
        assertThat(PublicTlsCheckController.nonPublicReason(InetAddress.getByName("2001:2f:ffff::1"))).isEqualTo("orchid");
        // İç adres izni açıkken de reddedilir (iç aralık nedeni değil).
        PublicTlsCheckController c = controller(mock(CertificateCheckerService.class), "2001::1");
        ResponseEntity<Map<String, Object>> r = c.check("teredo.example", null, new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertThat(r.getBody()).containsEntry("code", "NOT_PUBLIC");
    }

    @Test
    @DisplayName("2026-12-24 prod kapısı: takılan DNS çözümlemesi süre sınırında kesilir; IP yuvası ve izin bırakılır")
    void blockingResolverIsBoundedAndReleased() throws Exception {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        java.util.concurrent.CountDownLatch hang = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        PublicTlsCheckController c = blockingController(checker, 8, hang, calls);
        c.resolveTimeoutMs = 300;
        try {
            long t0 = System.nanoTime();
            ResponseEntity<Map<String, Object>> r = c.check("slow.example", null, new MockHttpServletRequest());
            long tookMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(r.getStatusCode().value()).isEqualTo(422);
            assertThat(r.getBody()).containsEntry("code", "UNRESOLVABLE");
            assertThat(tookMs).isLessThan(5_000L);
            assertThat(calls.get()).isEqualTo(1);
            assertThat(c.inFlightIps()).isZero();
            assertThat(c.availablePermits()).isEqualTo(8);
            verify(checker, never()).checkPinned(anyString(), anyInt(), any(), any(), anyInt());
        } finally {
            hang.countDown();
        }
    }

    @Test
    @DisplayName("2026-12-24 prod kapısı: kapılar çözümlemeden önce — yuvası dolu IP ve dolu izin DNS'e hiç ulaşmaz")
    void gatesAreCheckedBeforeResolve() throws Exception {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        java.util.concurrent.CountDownLatch hang = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        // (a) IP başına yuva dolu → 429, resolver çağrılmaz.
        PublicTlsCheckController c = blockingController(checker, 8, hang, calls);
        assertThat(c.enterIp("127.0.0.1")).isTrue();
        assertThat(c.enterIp("127.0.0.1")).isTrue();
        ResponseEntity<Map<String, Object>> busyIp = c.check("a.example", null, new MockHttpServletRequest());
        assertThat(busyIp.getStatusCode().value()).isEqualTo(429);
        assertThat(calls.get()).isZero();
        c.leaveIp("127.0.0.1");
        c.leaveIp("127.0.0.1");

        // (b) Pod geneli izin dolu (tek izin, ilk istek DNS'te takılı) → ikinci IP 503 BUSY, resolver yalnız bir kez.
        PublicTlsCheckController one = blockingController(checker, 1, hang, calls);
        one.resolveTimeoutMs = 20_000;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            MockHttpServletRequest first = new MockHttpServletRequest();
            first.setRemoteAddr("198.51.100.1");
            java.util.concurrent.Future<ResponseEntity<Map<String, Object>>> a =
                    pool.submit(() -> one.check("b.example", null, first));
            long deadline = System.currentTimeMillis() + 10_000;
            while (calls.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertThat(calls.get()).isEqualTo(1);

            MockHttpServletRequest second = new MockHttpServletRequest();
            second.setRemoteAddr("198.51.100.2");
            ResponseEntity<Map<String, Object>> r = one.check("c.example", null, second);
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getBody()).containsEntry("code", "BUSY");
            assertThat(calls.get()).isEqualTo(1);
            assertThat(one.inFlightIps()).isEqualTo(1);              // yalnız ilk IP'nin yuvası

            hang.countDown();
            assertThat(a.get(20, java.util.concurrent.TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(422);
            assertThat(one.inFlightIps()).isZero();
            assertThat(one.availablePermits()).isEqualTo(1);
        } finally {
            hang.countDown();
            pool.shutdownNow();
        }
    }

    /** Çözümlemesi {@code hang} açılana dek takılan, sonra çözülemeyen ad bildiren denetleyici. */
    private static PublicTlsCheckController blockingController(CertificateCheckerService checker, int maxConcurrent,
                                                               java.util.concurrent.CountDownLatch hang,
                                                               java.util.concurrent.atomic.AtomicInteger calls) {
        return new PublicTlsCheckController(checker, null, maxConcurrent) {
            @Override
            InetAddress[] resolve(String host) throws java.net.UnknownHostException {
                calls.incrementAndGet();
                try {
                    hang.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new java.net.UnknownHostException(host);
            }
        };
    }

    private static PublicTlsCheckController controller(CertificateCheckerService checker, String... ips) {
        return new PublicTlsCheckController(checker, null, 8) {
            @Override
            InetAddress[] resolve(String host) throws java.net.UnknownHostException {
                InetAddress[] out = new InetAddress[ips.length];
                for (int i = 0; i < ips.length; i++) out[i] = InetAddress.getByName(ips[i]);
                return out;
            }
        };
    }
}
