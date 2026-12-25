package com.sitemonitor.service.crypto;

import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.SchedulerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Günlük derin PQ ölçüm işi (paket K-A, bağımsız inceleme 2026-12-25) — GERÇEK SQL (H2, PostgreSQL kipi): vadesi gelen
 * uç seçimi, uç başına sahiplenme (günde bir), sahiplenmenin ölçüm zamanını taze GÖSTERMEMESİ, başarısız ölçümün tazeliği
 * yenilememesi, önbellek düşürme kararı, kapanış ve kapalı anahtar.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqDeepMeasureJobTest {

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    static final String D = "deep.example.com";

    @Autowired DataSource dataSource;
    @Autowired LatestCheckRepository latestRepo;
    JdbcTemplate jdbc;
    PqDeepProbe probe;
    AppSettingsService settings;
    ConcurrentMapCacheManager caches;
    PqDeepMeasureJob job;

    /** Yalnız taslak grup (hükme "PQ_DRAFT_GROUP" olarak girer; düğümsüz de görünür). */
    static PqGroupMatrix.Result draftOnly() {
        return new PqGroupMatrix.Result(PqGroupMatrix.ST_OK,
                Map.of(PqGroupMatrix.G_X25519MLKEM768, PqGroupMatrix.NO), PqGroupMatrix.YES, null);
    }

    static String at(Duration ago) {
        return ISO.format(Instant.now().minus(ago));
    }

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM latest_checks");
        jdbc.update("DELETE FROM certificate_inventory");
        probe = mock(PqDeepProbe.class);
        settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq(PqDeepMeasureJob.KEY_ENABLED), anyBoolean())).thenReturn(true);
        when(settings.getBoolean(eq(PqDeepMeasureJob.KEY_NODES), anyBoolean())).thenReturn(false);
        caches = new ConcurrentMapCacheManager("cert-latest");
        job = newJob();
    }

    @SuppressWarnings("unchecked")
    PqDeepMeasureJob newJob() {
        PqDeepMeasureJob j = new PqDeepMeasureJob(jdbc, latestRepo, probe, settings, mock(ObjectProvider.class));
        j.setCacheManager(caches);
        return j;
    }

    void endpoint(long id, String domain, String status, String certSource) {
        jdbc.update("INSERT INTO certificate_inventory (id, domain, port, active, cert_source) VALUES (?, ?, 443, TRUE, ?)",
                id, domain, certSource);
        jdbc.update("INSERT INTO latest_checks (domain, status) VALUES (?, ?)", domain, status);
    }

    void storedDeep(String domain, String groupsJson, String measuredAt) {
        jdbc.update("UPDATE latest_checks SET pq_groups = ?, pq_deep_at = ? WHERE domain = ?", groupsJson, measuredAt, domain);
    }

    String deepAt(String domain) {
        return jdbc.queryForObject("SELECT pq_deep_at FROM latest_checks WHERE domain = ?", String.class, domain);
    }

    void probeAnswers(PqGroupMatrix.Result r) {
        when(probe.measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any())).thenReturn(r);
    }

    @Test
    @DisplayName("ölçüm sürerken 10 günlük eski veri eski kalır: sahiplenme ölçüm zamanını taze göstermez")
    void staleDataStaysStaleWhileMeasuring() {
        endpoint(1, D, "valid", null);
        String old = at(Duration.ofDays(10));
        storedDeep(D, draftOnly().json(), old);
        assertThat(job.deepOf(D, Instant.now())).isEqualTo(PqcReadiness.Deep.NONE);   // 8 günden eski: hükme girmez

        List<PqcReadiness.Deep> seen = new ArrayList<>();
        List<String> stamps = new ArrayList<>();
        when(probe.measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any()))
                .thenAnswer(inv -> {
                    seen.add(job.deepOf(D, Instant.now()));   // ölçüm SÜRERKEN kart listesinin göreceği hüküm
                    stamps.add(deepAt(D));
                    return draftOnly();
                });

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.measured()).isEqualTo(1);
        assertThat(seen).containsExactly(PqcReadiness.Deep.NONE);
        assertThat(stamps).containsExactly(old);
        assertThat(PqDeepFacts.fresh(deepAt(D), Instant.now())).isTrue();          // sonuçla birlikte taze
        assertThat(job.deepOf(D, Instant.now())).isEqualTo(new PqcReadiness.Deep(true, 0, 0, 0));
    }

    @Test
    @DisplayName("ölçüm hata verirse ölçüm zamanı değişmez, eski veri taze görünmez; aynı gün yeniden denenmez")
    void failedMeasurementDoesNotRefreshFreshness() {
        endpoint(1, D, "valid", null);
        String old = at(Duration.ofDays(10));
        storedDeep(D, draftOnly().json(), old);
        when(probe.measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any()))
                .thenThrow(new IllegalStateException("sonda düştü"));

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.measured()).isZero();
        assertThat(deepAt(D)).isEqualTo(old);
        assertThat(job.deepOf(D, Instant.now())).isEqualTo(PqcReadiness.Deep.NONE);

        // Sahiplenme damgası tutar: aynı gün ikinci tur (başka pod) ucu yeniden ölçmez.
        PqDeepMeasureJob.Result again = newJob().runOnce(Instant.now(), null);
        assertThat(again.measured()).isZero();
        verify(probe, org.mockito.Mockito.times(1))
                .measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("eski (hükme girmeyen) veri aynı sonuçla tazelenince hüküm değişir → kart önbelleği düşürülür")
    void staleToFreshEvictsTheCardCache() {
        endpoint(1, D, "valid", null);
        storedDeep(D, draftOnly().json(), at(Duration.ofDays(10)));
        probeAnswers(draftOnly());
        caches.getCache("cert-latest").put("all", "eski liste");

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.measured()).isEqualTo(1);
        assertThat(r.evicted()).isTrue();
        assertThat(caches.getCache("cert-latest").get("all")).isNull();
    }

    @Test
    @DisplayName("taze veri aynı sonuçla yenilenirse hüküm değişmez → önbellek düşürülmez")
    void unchangedVerdictKeepsTheCache() {
        endpoint(1, D, "valid", null);
        storedDeep(D, draftOnly().json(), at(Duration.ofDays(2)));
        probeAnswers(draftOnly());
        caches.getCache("cert-latest").put("all", "liste");

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.measured()).isEqualTo(1);
        assertThat(r.evicted()).isFalse();
        assertThat(caches.getCache("cert-latest").get("all")).isNotNull();
    }

    @Test
    @DisplayName("günde bir: iki pod aynı gün sırayla koşar → uç bir kez ölçülür; 24 saatten taze ölçüm vadesiz")
    void onceADayAcrossPods() {
        endpoint(1, D, "valid", null);
        endpoint(2, "fresh.example.com", "valid", null);
        storedDeep("fresh.example.com", draftOnly().json(), at(Duration.ofHours(3)));
        AtomicInteger calls = new AtomicInteger();
        when(probe.measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any()))
                .thenAnswer(inv -> { calls.incrementAndGet(); return draftOnly(); });

        PqDeepMeasureJob.Result a = job.runOnce(Instant.now(), null);
        PqDeepMeasureJob.Result b = newJob().runOnce(Instant.now(), null);

        assertThat(a.due()).isEqualTo(1);
        assertThat(a.measured()).isEqualTo(1);
        assertThat(b.due()).isZero();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("başka podun taze sahiplenmesi: uç vadeli listeye girmez (başarısız uçlar 20'lik turu tıkamaz)")
    void freshClaimElsewhereIsNotDue() {
        endpoint(1, D, "valid", null);
        storedDeep(D, draftOnly().json(), at(Duration.ofDays(3)));
        jdbc.update("UPDATE latest_checks SET pq_deep_claim_at = ? WHERE domain = ?", at(Duration.ofHours(1)), D);
        probeAnswers(draftOnly());

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.due()).isZero();
        verify(probe, never()).measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any());

        // 24 saatten eski sahiplenme (ölçmeden ölen pod) yeniden alınır.
        jdbc.update("UPDATE latest_checks SET pq_deep_claim_at = ? WHERE domain = ?", at(Duration.ofHours(25)), D);
        assertThat(job.runOnce(Instant.now(), null).measured()).isEqualTo(1);
    }

    @Test
    @DisplayName("elle yüklenen, hata durumundaki ve pasif kayıtlar vadeli değil")
    void manualErrorAndInactiveAreNotDue() {
        endpoint(1, "manual.example.com", "valid", "MANUAL");
        endpoint(2, "err.example.com", "error", null);
        endpoint(3, "off.example.com", "valid", null);
        jdbc.update("UPDATE certificate_inventory SET active = FALSE WHERE domain = 'off.example.com'");
        probeAnswers(draftOnly());

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), null);

        assertThat(r.due()).isZero();
        verify(probe, never()).measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("kapanış başladıysa yeni uç sahiplenilmez ve ölçülmez; anahtar kapalıysa tur hiç çalışmaz")
    void closingAndDisabled() {
        endpoint(1, D, "valid", null);
        probeAnswers(draftOnly());

        job.onContextClosed();
        PqDeepMeasureJob.Result closed = job.runOnce(Instant.now(), null);
        assertThat(closed.measured()).isZero();
        assertThat(jdbc.queryForObject("SELECT pq_deep_claim_at FROM latest_checks WHERE domain = ?", String.class, D))
                .isNull();

        when(settings.getBoolean(eq(PqDeepMeasureJob.KEY_ENABLED), anyBoolean())).thenReturn(false);
        PqDeepMeasureJob.Result off = newJob().runOnce(Instant.now(), null);
        assertThat(off.skipped()).isTrue();
        verify(probe, never()).measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("yan iş kapanıyorsa (sideJobsStopping) tur yeni uç başlatmaz")
    void sideJobsStoppingStopsTheRound() {
        endpoint(1, D, "valid", null);
        probeAnswers(draftOnly());
        SchedulerService s = mock(SchedulerService.class);
        when(s.sideJobsStopping()).thenReturn(true);

        PqDeepMeasureJob.Result r = job.runOnce(Instant.now(), s);

        assertThat(r.measured()).isZero();
        verify(probe, never()).measureGroups(anyString(), anyInt(), anyBoolean(), any(), anyInt(), anyLong(), any());
    }
}
