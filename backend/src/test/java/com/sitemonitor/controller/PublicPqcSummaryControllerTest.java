package com.sitemonitor.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PublicPqcSummaryController — /check sayfasının oturumsuz kurum kuantum özeti (yalnız sayılar)")
class PublicPqcSummaryControllerTest {

    private static CertificateDto row(String domain, String level, Long team, String teamName, String chrome, List<String> cas) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(level == null ? null : List.of("CHROME_P256_CA"));
        c.setTeamId(team);
        c.setTeamName(teamName);
        c.setTier(1);
        c.setTls13Supported(true);
        c.setPqKexGroup("X25519MLKEM768");
        c.setChromeP256Ca(chrome);
        c.setChromeP256CaSubjects(cas);
        c.setNotAfter("2027-06-01T00:00:00Z");
        return c;
    }

    private static List<CertificateDto> rows() {
        return List.of(
                row("secret-bank-core.example", "CRITICAL", 1L, "Ödeme Sistemleri Takımı", "AFFECTED", List.of("CN=Gizli Kurumsal CA")),
                row("internal-api.example", "RISK", 1L, "Ödeme Sistemleri Takımı", "OK", null),
                row("portal.example", "READY", 2L, "Dijital Kanallar", "OK", null),
                row("partial.example", "PARTIAL", 2L, "Dijital Kanallar", "OK", null),
                row("unknown.example", null, null, null, null, null),
                row("uploaded.example", "NOT_APPLICABLE", 2L, "Dijital Kanallar", "PRIVATE", null));
    }

    private static PublicPqcSummaryController controller(CertificateService cs) {
        PqcOverviewService ov = new PqcOverviewService(cs);
        org.springframework.test.util.ReflectionTestUtils.setField(ov, "cacheMs", 0L);
        return new PublicPqcSummaryController(ov);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("200: son tarih, kalan gün, ağ toplamı (yüklenen hariç), beş seviye; ad / alan adı / takım / CA SIZMAZ")
    void countsOnly() throws Exception {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(rows());
        ResponseEntity<Map<String, Object>> r = controller(cs).summary();
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        Map<String, Object> data = (Map<String, Object>) r.getBody().get("data");
        assertThat(data).containsOnlyKeys("deadline", "days_left", "total", "levels", "generated_at");
        assertThat(data).containsEntry("deadline", "2027-03-15").containsEntry("total", 5L);
        assertThat(data.get("days_left")).isInstanceOf(Long.class);
        Map<String, Object> levels = (Map<String, Object>) data.get("levels");
        assertThat(levels).containsExactly(Map.entry("CRITICAL", 1L), Map.entry("RISK", 1L), Map.entry("PARTIAL", 1L),
                Map.entry("READY", 1L), Map.entry("UNKNOWN", 1L));
        verify(cs).getAllLatestForTeams(null);   // kurum geneli (scope=all), kapsamsız

        String json = new ObjectMapper().writeValueAsString(r.getBody());
        for (String leak : List.of("example", "Ödeme", "Dijital", "Gizli", "CN=", "X25519", "CHROME_P256_CA",
                "NOT_APPLICABLE", "team", "domain", "by_ca", "top")) {
            assertThat(json).as("sızıntı: " + leak).doesNotContain(leak);
        }
    }

    @Test
    @DisplayName("/check kapalı → 404 (gövdesiz); yönetici ayarı kapalı ya da OKUNAMAZ → 404 PQC_SUMMARY_DISABLED; hesap yapılmaz")
    void gates() {
        CertificateService cs = mock(CertificateService.class);
        PublicPqcSummaryController c = controller(cs);
        c.enabled = false;
        ResponseEntity<Map<String, Object>> r = c.summary();
        assertThat(r.getStatusCode().value()).isEqualTo(404);
        assertThat(r.getBody()).isNull();

        c.enabled = true;
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq(PublicPqcSummaryController.KEY_ENABLED), anyBoolean())).thenReturn(false);
        c.setAppSettings(settings);
        r = c.summary();
        assertThat(r.getStatusCode().value()).isEqualTo(404);
        assertThat(r.getBody()).containsEntry("code", "PQC_SUMMARY_DISABLED").containsEntry("success", false);

        when(settings.getBoolean(eq(PublicPqcSummaryController.KEY_ENABLED), anyBoolean())).thenThrow(new IllegalStateException("db"));
        assertThat(c.summary().getStatusCode().value()).isEqualTo(404);
        verify(cs, times(0)).getAllLatestForTeams(any());
    }

    @Test
    @DisplayName("bellek: süre içinde tek hesap; süre dolunca yeniden hesap")
    void memo() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(rows());
        PublicPqcSummaryController c = controller(cs);
        AtomicLong now = new AtomicLong(1_000_000L);
        c.clock = now::get;
        c.cacheMs = 60_000L;
        c.summary();
        c.summary();
        verify(cs, times(1)).getAllLatestForTeams(null);
        now.addAndGet(60_001L);
        c.summary();
        verify(cs, times(2)).getAllLatestForTeams(null);
    }

    @Test
    @DisplayName("okuma hatası → 503 (asla sıfır); hata kısa süre hatırlanır, sonra yeniden denenir")
    void readFailure() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        PublicPqcSummaryController c = controller(cs);
        AtomicLong now = new AtomicLong(1_000_000L);
        c.clock = now::get;
        ResponseEntity<Map<String, Object>> r = c.summary();
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).containsEntry("code", "PQC_SUMMARY_UNAVAILABLE").doesNotContainKey("data");
        assertThat(c.summary().getStatusCode().value()).isEqualTo(503);
        verify(cs, times(1)).getAllLatestForTeams(null);   // geri çekilme: ikinci istek hesaplamaz
        now.addAndGet(PublicPqcSummaryController.FAILURE_BACKOFF_MS + 1);
        org.mockito.Mockito.doReturn(rows()).when(cs).getAllLatestForTeams(any());
        assertThat(c.summary().getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("summarize: kaynak yok / seviye sayısı okunamaz → null (503), sayı uydurulmaz")
    void summarizeRejectsPartial() {
        assertThat(PublicPqcSummaryController.summarize(null)).isNull();
        assertThat(PublicPqcSummaryController.summarize(Map.of("levels", Map.of("CRITICAL", 1)))).isNull();
        assertThat(PublicPqcSummaryController.summarize(Map.of())).isNull();
    }

    @Test
    @DisplayName("boş bellekte eşzamanlı istekler TEK hesap paylaşır")
    void singleComputation() throws Exception {
        CertificateService cs = mock(CertificateService.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(cs.getAllLatestForTeams(any())).thenAnswer(inv -> {
            calls.incrementAndGet();
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return rows();
        });
        PublicPqcSummaryController c = controller(cs);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<ResponseEntity<Map<String, Object>>> first = pool.submit(c::summary);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            List<Future<ResponseEntity<Map<String, Object>>>> rest = List.of(pool.submit(c::summary), pool.submit(c::summary));
            Thread.sleep(100);
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
            for (var f : rest) assertThat(f.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("boş bellek + ilk hesap takılı: ikinci istek kilidi sınırlı bekler ve 503 döner (Tomcat iş parçacığı tutulmaz)")
    void boundedLockWait() throws Exception {
        assertThat(PublicPqcSummaryController.LOCK_WAIT_MS).isBetween(2_000L, 3_000L);
        CertificateService cs = mock(CertificateService.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(cs.getAllLatestForTeams(any())).thenAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return rows();
        });
        PublicPqcSummaryController c = controller(cs);
        c.lockWaitMs = 300L;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<Map<String, Object>>> first = pool.submit(c::summary);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            ResponseEntity<Map<String, Object>> second = pool.submit(c::summary).get(5, TimeUnit.SECONDS);
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(second.getStatusCode().value()).isEqualTo(503);
            assertThat(second.getBody()).containsEntry("code", "PQC_SUMMARY_UNAVAILABLE");
            assertThat(ms).as("sınırlı bekleme").isGreaterThanOrEqualTo(250L).isLessThan(3_000L);
            assertThat(first.isDone()).as("ilk hesap hâlâ takılı").isFalse();
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("tek kural: özet varken veritabanı kesintisinde HER istek bayat özeti alır (geri çekilme ve tekrar hatada da) — 503 yok")
    void staleServedConsistently() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(rows());
        PublicPqcSummaryController c = controller(cs);
        AtomicLong now = new AtomicLong(1_000_000L);
        c.clock = now::get;
        c.cacheMs = 60_000L;
        assertThat(c.summary().getStatusCode().value()).isEqualTo(200);
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("down"))
                .when(cs).getAllLatestForTeams(any());
        now.addAndGet(60_001L);
        for (int i = 0; i < 3; i++) {   // yenileme hatası, sonra geri çekilme
            ResponseEntity<Map<String, Object>> r = c.summary();
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            Map<String, Object> levels = (Map<String, Object>) ((Map<String, Object>) r.getBody().get("data")).get("levels");
            assertThat(levels).containsEntry("CRITICAL", 1L);
            now.addAndGet(1_000L);
        }
        verify(cs, times(2)).getAllLatestForTeams(null);   // 1 başarılı + 1 başarısız; geri çekilmede hesap yok
        now.addAndGet(PublicPqcSummaryController.FAILURE_BACKOFF_MS);
        assertThat(c.summary().getStatusCode().value()).isEqualTo(200);   // yeniden denendi, yine hata → bayat
        verify(cs, times(3)).getAllLatestForTeams(null);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("days_left bellekten değil istek anında İstanbul gününe göre: gece yarısını geçince bellekli özette de bir gün azalır")
    void daysLeftAtRequestTime() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(rows());
        PublicPqcSummaryController c = controller(cs);
        long beforeMidnight = java.time.Instant.parse("2027-03-13T20:59:30Z").toEpochMilli();   // İstanbul 13 Mart 23:59:30
        AtomicLong now = new AtomicLong(beforeMidnight);
        c.clock = now::get;
        c.cacheMs = 60_000L;
        Map<String, Object> d1 = (Map<String, Object>) c.summary().getBody().get("data");
        assertThat(d1).containsEntry("days_left", 2L);
        now.addAndGet(45_000L);   // İstanbul 14 Mart 00:00:15 — bellek hâlâ taze
        Map<String, Object> d2 = (Map<String, Object>) c.summary().getBody().get("data");
        assertThat(d2).containsEntry("days_left", 1L);
        verify(cs, times(1)).getAllLatestForTeams(null);
        assertThat(PublicPqcSummaryController.daysLeft(java.time.Instant.parse("2027-03-14T21:00:00Z").toEpochMilli())).isZero();
        assertThat(PublicPqcSummaryController.daysLeft(java.time.Instant.parse("2027-03-15T21:00:00Z").toEpochMilli())).isEqualTo(-1L);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("yol AuthInterceptor PUBLIC listesinde; 'status' içermez")
    void publicPath() throws Exception {
        Field f = com.sitemonitor.config.AuthInterceptor.class.getDeclaredField("PUBLIC");
        f.setAccessible(true);
        Set<String> pub = (Set<String>) f.get(null);
        assertThat(pub).contains(PublicPqcSummaryController.PATH);
        assertThat(PublicPqcSummaryController.PATH).doesNotContain("status");
    }
}
