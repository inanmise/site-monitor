package com.sitemonitor.service.yearreview;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.SchedulerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Yıl Özeti servisi (2026-12-31) — gerçek SQL (H2): dondurma (iki pod → tek anlık görüntü), okunamayan bölümün bekleme
 * kuralı, yeniden hesaplama (kim / dondurulmuş), yıl durumları, canlı önbellek, meşgul kilit ve düzenlenebilir metinler.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:yrservice;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE,DAY"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class YearReviewServiceJpaTest {

    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    MutableClock clock;
    YearReviewCompute compute;

    /** 2027-01-01 12:00 İstanbul — 2026 bitti, dondurma açık (06:00 geçti), bekleme süresi (2 Ocak 06:00) dolmadı. */
    static final Instant JAN1_NOON = Instant.parse("2027-01-01T09:00:00Z");
    /** 2027-01-02 06:00 İstanbul — bekleme sonu. */
    static final Instant GRACE_END = Instant.parse("2027-01-02T03:00:00Z");

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM year_review_snapshots");
        jdbc.update("DELETE FROM year_review_texts");
        // İzleme günlük özeti ham DDL ile yaratılır (SchedulerService); test veritabanında elle açılır.
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_check_daily (monitor_type VARCHAR(16) NOT NULL, "
                + "monitor_key VARCHAR(255) NOT NULL, day VARCHAR(10) NOT NULL, total_checks BIGINT DEFAULT 0, "
                + "up_checks BIGINT DEFAULT 0, PRIMARY KEY (monitor_type, monitor_key, day))");
        jdbc.update("DELETE FROM monitor_check_daily");
        clock = new MutableClock(JAN1_NOON);
        compute = mock(YearReviewCompute.class);
        when(compute.compute(anyInt())).thenAnswer(inv -> payload(inv.getArgument(0), false));
    }

    static Map<String, Object> payload(int year, boolean unreadable) {
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("usage", Map.of("state", "ok", "users", 12));
        sections.put("product", unreadable ? Map.of("state", "unreadable", "error", "IllegalStateException")
                : Map.of("state", "ok", "releases", 3));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("year", year);
        p.put("sections", sections);
        return p;
    }

    YearReviewService service() {
        return new YearReviewService(compute, new YearReviewTexts(jdbc, clock), jdbc, clock);
    }

    int snapshotCount(int year) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM year_review_snapshots WHERE review_year = ?", Integer.class, year);
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("iki pod aynı yılı dondurmaya çalışır → tek anlık görüntü, ikinci çağrı false")
    void freezeOncePerTwoPods() {
        YearReviewService a = service();
        YearReviewService b = service();
        assertThat(a.yearsToFreeze()).containsExactly(2026);
        assertThat(a.freezeIfAbsent(2026)).isTrue();
        assertThat(b.freezeIfAbsent(2026)).isFalse();
        assertThat(snapshotCount(2026)).isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT computed_by_name, frozen, computed_at FROM year_review_snapshots WHERE review_year = 2026");
        assertThat(row.get("computed_by_name")).isNull();
        assertThat(row.get("frozen")).isEqualTo(true);
        assertThat(row.get("computed_at")).isEqualTo("2027-01-01T09:00:00");
        assertThat(b.yearsToFreeze()).isEmpty();
    }

    @Test
    @DisplayName("eşzamanlı dondurma yarışı → yalnız biri yazar (birincil anahtar)")
    void concurrentFreezeRace() throws Exception {
        for (int round = 0; round < 5; round++) {
            jdbc.update("DELETE FROM year_review_snapshots");
            YearReviewService a = service();
            YearReviewService b = service();
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Boolean> fa = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return a.freezeIfAbsent(2026); });
                Future<Boolean> fb = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return b.freezeIfAbsent(2026); });
                start.countDown();
                boolean ra = fa.get(30, TimeUnit.SECONDS);
                boolean rb = fb.get(30, TimeUnit.SECONDS);
                assertThat(ra ^ rb).as("tam biri yazmalı (tur %d)", round).isTrue();
                assertThat(snapshotCount(2026)).isEqualTo(1);
            } finally {
                pool.shutdownNow();
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    @DisplayName("okunamayan bölüm → 2 Ocak 06:00 İstanbul'a dek dondurulmaz, sonra dondurulur")
    void unreadableWaitsForGrace() {
        when(compute.compute(2026)).thenReturn(payload(2026, true));
        YearReviewService s = service();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        assertThat(snapshotCount(2026)).isZero();
        clock.set(GRACE_END.minusSeconds(1));
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        clock.set(GRACE_END);
        assertThat(s.freezeIfAbsent(2026)).isTrue();
        assertThat(snapshotCount(2026)).isEqualTo(1);
        assertThat(YearReviewService.graceEnd(2026)).isEqualTo(GRACE_END);
        assertThat(YearReviewService.freezeNotBefore(2026)).isEqualTo(Instant.parse("2027-01-01T03:00:00Z"));
    }

    @Test
    @DisplayName("eksik bölüm (iç errors / truncated) de okunamayan gibi bekletilir; kalıcı 'retention' hatası bekletmez")
    void partialWaitsForGrace() {
        when(compute.compute(2026)).thenReturn(payloadWith(2026, Map.of("state", "ok", "users", 12, "truncated", true)));
        YearReviewService s = service();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        when(compute.compute(2026)).thenReturn(payloadWith(2026,
                Map.of("state", "ok", "users", 12, "errors", Map.of("renewals", "retention"))));
        assertThat(s.freezeIfAbsent(2026)).isTrue();
    }

    @Test
    @DisplayName("hasRetryable kuralı: bölüm yoksa, okunamayan ya da eksik (iç errors / truncated) varsa true")
    void hasRetryableRule() {
        assertThat(YearReviewService.hasRetryable(null)).isTrue();
        assertThat(YearReviewService.hasRetryable(Map.of("year", 2026))).isTrue();
        assertThat(YearReviewService.hasRetryable(payload(2026, true))).isTrue();
        assertThat(YearReviewService.hasRetryable(payload(2026, false))).isFalse();
        assertThat(YearReviewService.hasRetryable(payloadWith(2026,
                Map.of("state", "ok", "errors", Map.of("teams", "IllegalStateException"))))).isTrue();
        assertThat(YearReviewService.hasRetryable(payloadWith(2026,
                Map.of("state", "ok", "errors", Map.of("renewals", "retention"))))).isFalse();
        assertThat(YearReviewService.hasRetryable(payloadWith(2026, Map.of("state", "ok", "truncated", true)))).isTrue();
        assertThat(YearReviewService.hasRetryable(payloadWith(2026, Map.of("state", "ok", "truncated", false)))).isFalse();
        assertThat(YearReviewService.hasRetryable(payloadWith(2026,
                Map.of("state", "ok", "new_users_truncated", true)))).isTrue();
        assertThat(YearReviewService.problems(Map.of("state", "unreadable"))).isEqualTo(Integer.MAX_VALUE);
        assertThat(YearReviewService.problems(Map.of("state", "ok", "truncated", true,
                "errors", Map.of("a", "X", "b", "retention")))).isEqualTo(2);
    }

    @Test
    @DisplayName("süren yıl dondurulmaz; 1 Ocak 06:00 İstanbul öncesi dondurulacak yıl yok")
    void currentYearNeverFrozen() {
        clock.set(Instant.parse("2026-12-31T20:59:00Z")); // 23:59 İstanbul
        YearReviewService s = service();
        assertThat(s.currentYear()).isEqualTo(2026);
        assertThat(s.yearsToFreeze()).isEmpty();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        assertThat(s.freezeIfAbsent(2025)).isFalse();
        clock.set(Instant.parse("2026-12-31T21:40:00Z")); // 2027-01-01 00:40 İstanbul (dondurma işinin ilk tıkı)
        assertThat(s.currentYear()).isEqualTo(2027);
        assertThat(s.yearsToFreeze()).isEmpty();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        clock.set(Instant.parse("2027-01-01T02:59:59Z")); // 05:59:59 İstanbul
        assertThat(s.yearsToFreeze()).isEmpty();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        verify(compute, never()).compute(2026);
        clock.set(Instant.parse("2027-01-01T03:00:00Z")); // 06:00 İstanbul
        assertThat(s.yearsToFreeze()).containsExactly(2026);
        assertThat(s.freezeIfAbsent(2026)).isTrue();
    }

    @Test
    @DisplayName("izleme günlük özetinde 31 Aralık yoksa beklenir; bekleme sonunda eksik işaretiyle dondurulur")
    void monitoringLastDayGate() {
        when(compute.compute(2026)).thenAnswer(inv -> {
            Map<String, Object> p = payload(2026, false);
            @SuppressWarnings("unchecked")
            Map<String, Object> sec = new LinkedHashMap<>((Map<String, Object>) p.get("sections"));
            sec.put("monitoring", Map.of("state", "ok", "monitors", 4));
            p.put("sections", sec);
            return p;
        });
        jdbc.update("INSERT INTO monitor_check_daily (monitor_type, monitor_key, day, total_checks, up_checks) "
                + "VALUES ('http', 'k1', '2026-12-30', 10, 10)");
        YearReviewService s = service();
        assertThat(s.monitoringDayReady(2026)).isFalse();
        assertThat(s.freezeIfAbsent(2026)).isFalse();
        verify(compute, never()).compute(2026);

        // Yeniden hesaplama da koşulsuz dondurmaz: yalnız önbelleğe koyar.
        s.recompute(2026, "Genel yönetici");
        assertThat(snapshotCount(2026)).isZero();
        assertThat(s.get(2026, false, "tr").get("source")).isEqualTo("live");

        // Bekleme sonu: olduğu gibi dondurulur, izleme bölümü eksik işaretli.
        clock.set(GRACE_END);
        assertThat(s.freezeIfAbsent(2026)).isTrue();
        String json = jdbc.queryForObject("SELECT payload_json FROM year_review_snapshots WHERE review_year = 2026",
                String.class);
        assertThat(json).contains("\"last_day\":\"not_ready\"");

        // Son gün yazılınca hazır.
        jdbc.update("INSERT INTO monitor_check_daily (monitor_type, monitor_key, day, total_checks, up_checks) "
                + "VALUES ('http', 'k1', '2026-12-31', 10, 10)");
        assertThat(s.monitoringDayReady(2026)).isTrue();
    }

    @Test
    @DisplayName("izleme verisi 31 Aralık'ıyla hazırsa 06:00'dan sonra dondurulur; tabloda o yıl hiç satır yoksa beklenmez")
    void monitoringLastDayPresent() {
        YearReviewService s = service();
        assertThat(s.monitoringDayReady(2026)).isTrue();
        jdbc.update("INSERT INTO monitor_check_daily (monitor_type, monitor_key, day, total_checks, up_checks) "
                + "VALUES ('http', 'k1', '2026-05-01', 10, 10), ('http', 'k1', '2026-12-31', 10, 10)");
        assertThat(s.monitoringDayReady(2026)).isTrue();
        assertThat(s.freezeIfAbsent(2026)).isTrue();
    }

    @Test
    @DisplayName("dondurma hesabı kilit altında: başka hesap sürerken false döner, ikinci hesap yapılmaz")
    void freezeRespectsComputeLock() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        YearReviewCompute slow = mock(YearReviewCompute.class);
        when(slow.compute(anyInt())).thenAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return payload(inv.getArgument(0), false);
        });
        YearReviewService s = new YearReviewService(slow, new YearReviewTexts(jdbc, clock), jdbc, clock);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> first = pool.submit(() -> s.get(2027, false, "tr"));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(s.freezeIfAbsent(2026)).isFalse();
            verify(slow, never()).compute(2026);
            release.countDown();
            first.get(20, TimeUnit.SECONDS);
            assertThat(s.freezeIfAbsent(2026)).isTrue();
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("yeniden hesapla: bekleme süresinde tam yeniden hesap (kim + dondurulmuş), süren yıl yalnız önbellek")
    void recomputeWritesActor() {
        YearReviewService s = service();
        s.recompute(2026, "Örnek Yönetici");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT computed_by_name, frozen FROM year_review_snapshots WHERE review_year = 2026");
        assertThat(row.get("computed_by_name")).isEqualTo("Örnek Yönetici");
        assertThat(row.get("frozen")).isEqualTo(true);

        Map<String, Object> got = s.get(2026, false, "tr");
        assertThat(got.get("source")).isEqualTo("snapshot");
        assertThat(got.get("frozen_by_name")).isEqualTo("Örnek Yönetici");
        assertThat(got.get("recomputed")).isEqualTo(true);
        assertThat(got.get("frozen_at")).isEqualTo("2027-01-01T09:00:00Z");
        assertThat(got).doesNotContainKey("pending_freeze");

        // Bekleme süresi içinde ikinci yeniden hesaplama baştan günceller (yeni satır açmaz).
        when(compute.compute(2026)).thenReturn(payloadWith(2026, Map.of("state", "ok", "users", 99)));
        clock.set(Instant.parse("2027-01-01T20:00:00Z"));
        s.recompute(2026, "x".repeat(300));
        assertThat(snapshotCount(2026)).isEqualTo(1);
        String who = jdbc.queryForObject("SELECT computed_by_name FROM year_review_snapshots WHERE review_year = 2026",
                String.class);
        assertThat(who).hasSize(200);
        assertThat(usersOf(storedPayload(2026))).isEqualTo(99);

        // Süren yıl: anlık görüntü yazılmaz.
        s.recompute(2027, "Örnek Yönetici");
        assertThat(snapshotCount(2027)).isZero();
        assertThat(s.get(2027, false, "tr").get("source")).isEqualTo("live");

        assertThatThrownBy(() -> s.recompute(2025, "a")).isInstanceOf(CodedNotFoundException.class);
    }

    @Test
    @DisplayName("bekleme sonrası tüm bölümleri okunmuş dondurulmuş yıl → 409 YEAR_REVIEW_FROZEN, hiçbir şey değişmez")
    void frozenOkSnapshotRefusesRecompute() {
        YearReviewService s = service();
        assertThat(s.freezeIfAbsent(2026)).isTrue();
        String before = jdbc.queryForObject("SELECT payload_json || '|' || computed_at FROM year_review_snapshots "
                + "WHERE review_year = 2026", String.class);
        int calls = mockCount(2026);
        clock.set(Instant.parse("2027-02-01T09:00:00Z"));
        assertThatThrownBy(() -> s.recompute(2026, "Genel yönetici"))
                .isInstanceOf(CodedConflictException.class)
                .extracting("code").isEqualTo("YEAR_REVIEW_FROZEN");
        String after = jdbc.queryForObject("SELECT payload_json || '|' || computed_at FROM year_review_snapshots "
                + "WHERE review_year = 2026", String.class);
        assertThat(after).isEqualTo(before);
        assertThat(mockCount(2026)).isEqualTo(calls);
        assertThat(jdbc.queryForObject("SELECT computed_by_name FROM year_review_snapshots WHERE review_year = 2026",
                String.class)).isNull();
    }

    @Test
    @DisplayName("bekleme sonrası yeniden hesap yalnız okunamayan / eksik bölümleri değiştirir, okunmuşları korur")
    void frozenRecomputeRefreshesOnlyBrokenSections() {
        // Bekleme sonunda okunamayan 'product' ve eksik 'monitoring' ile dondurulur.
        Map<String, Object> broken = payload(2026, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> bs = new LinkedHashMap<>((Map<String, Object>) broken.get("sections"));
        bs.put("monitoring", Map.of("state", "ok", "monitors", 4, "errors", Map.of("daily", "IllegalStateException")));
        broken.put("sections", bs);
        when(compute.compute(2026)).thenReturn(broken);
        clock.set(GRACE_END);
        YearReviewService s = service();
        assertThat(s.freezeIfAbsent(2026)).isTrue();

        // Yeni hesapta her şey okunmuş ama 'usage' değeri değişmiş: yalnız bozuk bölümler alınır.
        Map<String, Object> fresh = payloadWith(2026, Map.of("state", "ok", "users", 99));
        @SuppressWarnings("unchecked")
        Map<String, Object> fs = new LinkedHashMap<>((Map<String, Object>) fresh.get("sections"));
        fs.put("monitoring", Map.of("state", "ok", "monitors", 5));
        fresh.put("sections", fs);
        when(compute.compute(2026)).thenReturn(fresh);
        clock.set(Instant.parse("2027-03-01T09:00:00Z"));
        Map<String, Object> out = s.recompute(2026, "Genel yönetici");
        assertThat(out.get("refreshed_sections")).asList().containsExactlyInAnyOrder("product", "monitoring");

        Map<String, Object> stored = storedPayload(2026);
        assertThat(usersOf(stored)).isEqualTo(12);
        assertThat(sectionOf(stored, "product").get("state")).isEqualTo("ok");
        assertThat(sectionOf(stored, "monitoring").get("monitors")).isEqualTo(5);
        assertThat(stored).doesNotContainKey("refreshed_sections");
        assertThat(jdbc.queryForObject("SELECT computed_by_name FROM year_review_snapshots WHERE review_year = 2026",
                String.class)).isEqualTo("Genel yönetici");

        // Artık tazelenecek bölüm yok → 409.
        assertThatThrownBy(() -> s.recompute(2026, "Genel yönetici")).isInstanceOf(CodedConflictException.class);
    }

    @Test
    @DisplayName("bekleme sonrası yeni hesap da bozuksa (daha az sorunlu değilse) hiçbir şey yazılmaz")
    void frozenRecomputeKeepsWhenNotBetter() {
        when(compute.compute(2026)).thenReturn(payload(2026, true));
        clock.set(GRACE_END);
        YearReviewService s = service();
        assertThat(s.freezeIfAbsent(2026)).isTrue();
        String before = jdbc.queryForObject("SELECT computed_at FROM year_review_snapshots WHERE review_year = 2026",
                String.class);
        clock.set(Instant.parse("2027-03-01T09:00:00Z"));
        Map<String, Object> out = s.recompute(2026, "Genel yönetici");
        assertThat(out.get("refreshed_sections")).asList().isEmpty();
        assertThat(jdbc.queryForObject("SELECT computed_at FROM year_review_snapshots WHERE review_year = 2026",
                String.class)).isEqualTo(before);
    }

    static Map<String, Object> payloadWith(int year, Map<String, Object> usage) {
        Map<String, Object> p = payload(year, false);
        @SuppressWarnings("unchecked")
        Map<String, Object> s = new LinkedHashMap<>((Map<String, Object>) p.get("sections"));
        s.put("usage", usage);
        p.put("sections", s);
        return p;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> storedPayload(int year) {
        String json = jdbc.queryForObject("SELECT payload_json FROM year_review_snapshots WHERE review_year = ?",
                String.class, year);
        return YearReviewService.JSON.readValue(json, Map.class);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> sectionOf(Map<String, Object> payload, String name) {
        return (Map<String, Object>) ((Map<String, Object>) payload.get("sections")).get(name);
    }

    static Object usersOf(Map<String, Object> payload) {
        return sectionOf(payload, "usage").get("users");
    }

    @Test
    @DisplayName("yıllar: süren yıl canlı, biten yıl dondurulana dek pending_freeze, sonra frozen")
    void yearStates() {
        clock.set(Instant.parse("2027-03-01T09:00:00Z"));
        YearReviewService s = service();
        List<Map<String, Object>> ys = s.years();
        assertThat(ys).extracting(m -> m.get("year")).containsExactly(2027, 2026);
        assertThat(ys.get(0).get("state")).isEqualTo(YearReviewService.STATE_LIVE);
        assertThat(ys.get(1).get("state")).isEqualTo(YearReviewService.STATE_PENDING);
        assertThat(ys.get(1).get("computed_at")).isNull();
        assertThat(s.freezeIfAbsent(2026)).isTrue();
        ys = s.years();
        assertThat(ys.get(1).get("state")).isEqualTo(YearReviewService.STATE_FROZEN);
        assertThat(ys.get(1).get("computed_at")).isEqualTo("2027-03-01T09:00:00Z");
    }

    @Test
    @DisplayName("get: geçersiz yıl 404; biten yıl dondurulmadan canlı + pending_freeze; önbellek ve fresh kuralı")
    void getLiveAndCache() {
        YearReviewService s = service();
        assertThatThrownBy(() -> s.get(2025, false, "tr")).isInstanceOf(CodedNotFoundException.class)
                .extracting("code").isEqualTo("YEAR_REVIEW_NOT_FOUND");
        assertThatThrownBy(() -> s.get(2028, false, "tr")).isInstanceOf(CodedNotFoundException.class);

        Map<String, Object> got = s.get(2026, false, "tr");
        assertThat(got.get("source")).isEqualTo("live");
        assertThat(got.get("pending_freeze")).isEqualTo(true);
        s.get(2026, false, "en");
        verify(compute, times(1)).compute(2026);
        // fresh: 30 sn içinde yeniden hesaplanmaz.
        clock.advance(10_000);
        s.get(2026, true, "tr");
        verify(compute, times(1)).compute(2026);
        clock.advance(25_000);
        s.get(2026, true, "tr");
        verify(compute, times(2)).compute(2026);
        // 10 dk sonra önbellek düşer.
        clock.advance(YearReviewService.CACHE_MS);
        s.get(2026, false, "tr");
        verify(compute, times(3)).compute(2026);
        // Dondurulmuş yıl hesaplanmaz.
        s.freezeIfAbsent(2026);
        int before = mockCount(2026);
        assertThat(s.get(2026, false, "tr").get("source")).isEqualTo("snapshot");
        assertThat(mockCount(2026)).isEqualTo(before);
    }

    static String fieldOf(Throwable e) {
        return ((FieldValidationException) e).getFields().keySet().iterator().next();
    }

    int mockCount(int year) {
        return (int) org.mockito.Mockito.mockingDetails(compute).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("compute") && Integer.valueOf(year).equals(i.getArgument(0)))
                .count();
    }

    @Test
    @DisplayName("hesap süren başka istek varken ve önbellek yokken 3 sn sonra meşgul (503)")
    void busyWithoutCache() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        YearReviewCompute slow = mock(YearReviewCompute.class);
        when(slow.compute(anyInt())).thenAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return payload(inv.getArgument(0), false);
        });
        YearReviewService s = new YearReviewService(slow, new YearReviewTexts(jdbc, clock), jdbc, clock);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> first = pool.submit(() -> s.get(2027, false, "tr"));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> s.get(2027, false, "tr")).isInstanceOf(YearReviewService.BusyException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0))
                    .isGreaterThanOrEqualTo(YearReviewService.LOCK_WAIT_MS - 100);
            release.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS).get("source")).isEqualTo("live");
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("metinler okunamazsa yanıt yine döner: texts null + texts_error")
    void textsReadFailure() {
        YearReviewTexts broken = mock(YearReviewTexts.class);
        when(broken.read(anyInt(), any())).thenThrow(new IllegalStateException("db down"));
        YearReviewService s = new YearReviewService(compute, broken, jdbc, clock);
        Map<String, Object> got = s.get(2027, false, "tr");
        assertThat(got.get("texts")).isNull();
        assertThat(got.get("texts_error")).isEqualTo(true);
        assertThat(got.get("source")).isEqualTo("live");
    }

    // ── Metinler ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("metinler: varsayılanlar, yalnız değişen alan yazılır, sürüm çatışması, boş = varsayılana dön")
    void textsSaveRules() {
        YearReviewTexts t = new YearReviewTexts(jdbc, clock);
        YearReviewTexts.Texts d = t.read(2026, "tr");
        assertThat(d.version()).isZero();
        assertThat(d.custom()).isFalse();
        assertThat(d.intro()).isNotBlank();
        assertThat(d.highlights()).isNotEmpty();
        assertThat(t.read(2026, "en").intro()).isNotEqualTo(d.intro());

        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("intro", "a"), "Kişi"))
                .isInstanceOf(FieldValidationException.class).satisfies(e -> assertThat(fieldOf(e)).isEqualTo("version"));
        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("version", 1.5), "Kişi"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("version", 0, "intro", "x".repeat(YearReviewTexts.INTRO_MAX + 1)), "Kişi"))
                .isInstanceOf(FieldValidationException.class).satisfies(e -> assertThat(fieldOf(e)).isEqualTo("intro"));

        YearReviewTexts.SaveResult r1 = t.save(2026, "tr", Map.of("version", 0, "intro", "Yeni giriş metni"), "Örnek Kişi");
        assertThat(r1.changed()).containsExactly("intro");
        assertThat(r1.texts().version()).isEqualTo(1);
        assertThat(r1.texts().custom()).isTrue();
        assertThat(r1.texts().intro()).isEqualTo("Yeni giriş metni");
        assertThat(r1.texts().thanks()).isEqualTo(d.thanks());
        assertThat(r1.texts().updatedBy()).isEqualTo("Örnek Kişi");

        // Aynı değer → yazım yok, sürüm aynı.
        YearReviewTexts.SaveResult same = t.save(2026, "tr", Map.of("version", 1, "intro", "Yeni giriş metni"), "Örnek Kişi");
        assertThat(same.changed()).isEmpty();
        assertThat(same.texts().version()).isEqualTo(1);

        // Eski sürüm → çatışma, kim değiştirdi bilgisiyle.
        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("version", 0, "thanks", "z"), "Başka Kişi"))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> {
                    CodedConflictException c = (CodedConflictException) e;
                    assertThat(c.getCode()).isEqualTo("CONCURRENT_MODIFICATION");
                    assertThat(c.getExtra()).containsEntry("current_version", 1L).containsEntry("updated_by_name", "Örnek Kişi");
                });

        // Öne çıkanlar + boş giriş = varsayılana dön.
        List<Map<String, Object>> hs = new ArrayList<>();
        hs.add(Map.of("title", "Başlık", "body", "Açıklama"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", 1);
        body.put("intro", "");
        body.put("highlights", hs);
        YearReviewTexts.SaveResult r2 = t.save(2026, "tr", body, "Örnek Kişi");
        assertThat(r2.changed()).containsExactly("intro", "highlights");
        assertThat(r2.texts().intro()).isEqualTo(d.intro());
        assertThat(r2.texts().highlights()).containsExactly(new YearReviewTexts.Highlight("Başlık", "Açıklama"));
        assertThat(r2.texts().version()).isEqualTo(2);
        String storedIntro = jdbc.queryForObject("SELECT intro FROM year_review_texts WHERE review_year = 2026 AND lang = 'tr'",
                String.class);
        assertThat(storedIntro).isNull();

        // Boş liste = varsayılan öne çıkanlar.
        YearReviewTexts.SaveResult r3 = t.save(2026, "tr", Map.of("version", 2, "highlights", List.of()), "Örnek Kişi");
        assertThat(r3.texts().highlights()).isEqualTo(d.highlights());
        assertThat(r3.texts().custom()).isFalse();

        // Dil ayrı satır; bilinmeyen dil tr.
        assertThat(t.read(2026, "en").version()).isZero();
        assertThat(YearReviewTexts.normLang("XX")).isEqualTo("tr");
        assertThat(YearReviewTexts.normLang(" EN ")).isEqualTo("en");
    }

    @Test
    @DisplayName("metinler: geçersiz öne çıkan maddesi alan adıyla reddedilir, hiçbir şey yazılmaz")
    void textsHighlightValidation() {
        YearReviewTexts t = new YearReviewTexts(jdbc, clock);
        List<Map<String, Object>> hs = new ArrayList<>();
        hs.add(Map.of("title", "", "body", "x"));
        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("version", 0, "highlights", hs), "Kişi"))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(fieldOf(e)).startsWith("highlights[0]"));
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i <= YearReviewTexts.HIGHLIGHTS_MAX; i++) many.add(Map.of("title", "t" + i, "body", ""));
        assertThatThrownBy(() -> t.save(2026, "tr", Map.of("version", 0, "highlights", many), "Kişi"))
                .isInstanceOf(FieldValidationException.class).satisfies(e -> assertThat(fieldOf(e)).isEqualTo("highlights"));
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM year_review_texts", Integer.class);
        assertThat(rows).isZero();
    }

    // ── Dondurma işi ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("dondurma işi: dondurulacak yıl yoksa kilit alınmaz; varsa kilit içinde dondurur; kapalıysa hiçbir şey")
    void freezeJob() {
        SchedulerService scheduler = mock(SchedulerService.class);
        AtomicInteger locks = new AtomicInteger();
        doAnswer(inv -> {
            locks.incrementAndGet();
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(scheduler).runWithSchedulerLock(eq(YearReviewFreezeJob.LOCK_NAME), any(Runnable.class));
        when(scheduler.offloadSideJob(any())).thenReturn(false);

        YearReviewService s = service();
        PageUsageMonthlyJob monthly = mock(PageUsageMonthlyJob.class);
        YearReviewFreezeJob job = new YearReviewFreezeJob(s, scheduler, true);
        job.setPageUsageMonthly(monthly);

        clock.set(Instant.parse("2026-12-31T12:00:00Z"));
        job.tick();
        assertThat(locks.get()).isZero();

        clock.set(JAN1_NOON);
        job.tick();
        assertThat(locks.get()).isEqualTo(1);
        assertThat(snapshotCount(2026)).isEqualTo(1);
        verify(monthly).refreshYearEnd(2026);

        job.tick();
        assertThat(locks.get()).isEqualTo(1);

        YearReviewFreezeJob off = new YearReviewFreezeJob(s, scheduler, false);
        jdbc.update("DELETE FROM year_review_snapshots");
        off.tick();
        assertThat(snapshotCount(2026)).isZero();
        verify(scheduler, never()).runWithSchedulerLock(anyString(), org.mockito.ArgumentMatchers.isNull());
    }

    /** Elle ilerletilen saat. */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void set(Instant i) {
            now.set(i);
        }

        void advance(long ms) {
            now.set(now.get().plusMillis(ms));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
