package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatEventRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.checks.DbClock;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Accepted;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Refusal;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Genel nabız alımı gerçek tablolarda (JPA / H2): denetim sırası ve her ret kodu, sabit zamanlı anahtar (güncel / örtüşen
 * önceki), izinli kaynak, izleme başına sınır, gövde (JSON / düz metin, başlık ↔ gövde çelişkisi), sıfırdan farklı çıkış
 * kodu → FAIL, çalışma eşleşmesi (süre), tekrar (aynı run_id + sinyal bir kez), sıra dışı sinyal yalnız geçmiş, duraklatılmış
 * izleme, ileti maskesi, sayaçlar. Yazmalar {@code NOT_SUPPORTED}: her test kendi satırlarını siler.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class HeartbeatIngestServiceTest {

    private static final long MIN = 60_000L, HOUR = 3_600_000L;
    private static final long T0 = 1_800_000_000_000L;
    private static final String IP = "10.1.2.3";

    @Autowired HeartbeatMonitorRepository monitors;
    @Autowired HeartbeatEventRepository events;
    @Autowired PlatformTransactionManager txManager;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    HeartbeatIngestService svc;
    RateLimitCounterService rateLimits;
    final AtomicLong now = new AtomicLong(T0);
    final Map<String, Object> settings = new HashMap<>();
    String key;
    HeartbeatMonitor m;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        AppSettingsService appSettings = mock(AppSettingsService.class);
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i ->
                settings.containsKey(i.<String>getArgument(0)) ? (Integer) settings.get(i.<String>getArgument(0))
                        : i.<Integer>getArgument(1));
        when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(i ->
                settings.containsKey(i.<String>getArgument(0)) ? (Boolean) settings.get(i.<String>getArgument(0))
                        : i.<Boolean>getArgument(1));
        rateLimits = mock(RateLimitCounterService.class);
        when(rateLimits.hit(anyString(), any())).thenReturn(new RateLimitCounterService.State(1, 0L, false));
        HolidayCalendarService holidays = mock(HolidayCalendarService.class);
        when(holidays.days()).thenReturn(Set.of());
        DbClock fixed = new DbClock() {
            @Override public long nowMs() { return now.get(); }
            @Override public boolean stale() { return false; }
        };
        svc = new HeartbeatIngestService(monitors, events, rateLimits, new HeartbeatClock(fixed), appSettings, holidays,
                txManager);
        key = HeartbeatKeys.newKey();
        m = save("gece-yedekleme", true, key, null);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM heartbeat_events");
        jdbc.update("DELETE FROM heartbeat_monitors");
    }

    private HeartbeatMonitor save(String name, boolean active, String plainKey, String allowedJson) {
        HeartbeatMonitor x = new HeartbeatMonitor();
        x.setName(name);
        x.setActive(active);
        x.setTeamId(1L);
        x.setPublicId(HeartbeatKeys.newPublicId());
        x.setKeyHash(HeartbeatKeys.hash(plainKey));
        x.setKeyHint(HeartbeatKeys.hint(plainKey));
        x.setArmedMs(T0);
        x.setIntervalSeconds(3600);
        x.setGraceSeconds(300);
        x.setAllowedSourcesJson(allowedJson);
        return monitors.saveAndFlush(x);
    }

    private Request req(String signal) {
        return req(m.getPublicId(), signal, key, null, null, null, null, null, IP);
    }

    private static Request req(String publicId, String signal, String key, String runId, String exit, String ct, String body,
                               String query, String ip) {
        return new Request(publicId, signal, key, runId, exit, ct,
                body == null ? null : body.getBytes(StandardCharsets.UTF_8), query, ip, "curl/8.5");
    }

    private HeartbeatMonitor reload() {
        return monitors.findById(m.getId()).orElseThrow();
    }

    private List<HeartbeatEvent> eventsOf() {
        return events.findAll().stream().filter(e -> e.getMonitorId().equals(m.getId()))
                .sorted(Comparator.comparing(HeartbeatEvent::getId)).toList();
    }

    private Refusal refused(Request r) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> svc.ingest(r));
        assertThat(t).isInstanceOf(Refusal.class);
        return (Refusal) t;
    }

    // ── Kabul ────────────────────────────────────────────────────────────────

    @Test
    void onTimeSuccess_recordsEventAndMovesState() {
        now.set(T0 + 50 * MIN);
        Accepted a = svc.ingest(req("SUCCESS"));
        assertThat(a.duplicate()).isFalse();
        assertThat(a.paused()).isFalse();
        assertThat(a.signal()).isEqualTo("SUCCESS");
        assertThat(a.receivedAt()).isEqualTo(HeartbeatAlarmText.iso(T0 + 50 * MIN));
        assertThat(a.nextExpectedAt()).isEqualTo(HeartbeatAlarmText.iso(T0 + 50 * MIN + HOUR));
        assertThat(a.deadlineAt()).isEqualTo(HeartbeatAlarmText.iso(T0 + 55 * MIN + HOUR));
        assertThat(a.body()).containsOnlyKeys("success", "signal", "duplicate", "paused", "received_at",
                "next_expected_at", "deadline_at");

        HeartbeatMonitor r = reload();
        assertThat(r.getLastSuccessMs()).isEqualTo(T0 + 50 * MIN);
        assertThat(r.getLastTerminalMs()).isEqualTo(T0 + 50 * MIN);
        assertThat(r.getLastSuccessLate()).isFalse();
        assertThat(r.getDueMs()).isEqualTo(T0 + 50 * MIN + HOUR);
        assertThat(r.getLastSourceIp()).isEqualTo(IP);

        HeartbeatEvent e = eventsOf().get(0);
        assertThat(e.getSignal()).isEqualTo("SUCCESS");
        assertThat(e.getOk()).isTrue();
        assertThat(e.getLate()).isFalse();
        assertThat(e.getExpectedAt()).isEqualTo(HeartbeatAlarmText.iso(T0 + HOUR));
        assertThat(e.getReceivedMs()).isEqualTo(T0 + 50 * MIN);
        assertThat(e.getUserAgent()).isEqualTo("curl/8.5");
        assertThat(svc.counters().get("accepted")).isEqualTo(1L);
    }

    @Test
    void lateSuccess_markedLate() {
        now.set(T0 + 2 * HOUR);
        svc.ingest(req("SUCCESS"));
        HeartbeatEvent e = eventsOf().get(0);
        assertThat(e.getOk()).isFalse();
        assertThat(e.getLate()).isTrue();
        assertThat(reload().getLastSuccessLate()).isTrue();
    }

    @Test
    void nonZeroExitOnSuccessPath_isFail() {
        now.set(T0 + 30 * MIN);
        Accepted a = svc.ingest(req(m.getPublicId(), "SUCCESS", key, null, "2", null, null, null, IP));
        assertThat(a.signal()).isEqualTo("FAIL");
        HeartbeatMonitor r = reload();
        assertThat(r.getLastFailMs()).isEqualTo(T0 + 30 * MIN);
        assertThat(r.getLastSuccessMs()).isNull();
        assertThat(r.getLastExitCode()).isEqualTo(2);
        assertThat(eventsOf().get(0).getOk()).isFalse();
    }

    @Test
    void startThenSuccess_sameRunId_durationMeasured() {
        now.set(T0 + 10 * MIN);
        svc.ingest(req(m.getPublicId(), "START", key, "run-42", null, null, null, null, IP));
        assertThat(reload().getLastStartMs()).isEqualTo(T0 + 10 * MIN);
        now.set(T0 + 13 * MIN);
        svc.ingest(req(m.getPublicId(), "SUCCESS", key, "run-42", null, null, null, null, IP));
        HeartbeatEvent done = eventsOf().get(1);
        assertThat(done.getDurationMs()).isEqualTo(3 * MIN);
        assertThat(reload().getLastRunMs()).isEqualTo(3 * MIN);
    }

    @Test
    void startWithoutRunId_pairsLatestOpenStart() {
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START"));
        now.set(T0 + 12 * MIN);
        svc.ingest(req("SUCCESS"));
        assertThat(eventsOf().get(1).getDurationMs()).isEqualTo(2 * MIN);
    }

    @Test
    void sameRunIdAndSignal_storedOnce() {
        now.set(T0 + 10 * MIN);
        Accepted first = svc.ingest(req(m.getPublicId(), "SUCCESS", key, "r1", null, null, null, null, IP));
        now.set(T0 + 11 * MIN);
        Accepted again = svc.ingest(req(m.getPublicId(), "SUCCESS", key, "r1", null, null, null, null, IP));
        assertThat(first.duplicate()).isFalse();
        assertThat(again.duplicate()).isTrue();
        assertThat(eventsOf()).hasSize(1);
        assertThat(reload().getLastSuccessMs()).isEqualTo(T0 + 10 * MIN);
        assertThat(svc.counters().get("duplicate")).isEqualTo(1L);
    }

    // ── İnceleme 2026-12-03 ──────────────────────────────────────────────────

    /**
     * Sabit run_id (ör. her gece {@code nightly-backup}): eskiden süresiz tekillik ikinci geceden itibaren her şeyi yutuyordu.
     * Aynı çalışmanın tekrarı (gece içinde) bir kez sayılır, sonraki gece yeni çalışmadır.
     */
    @Test
    void fixedRunId_threeNights_threeSuccesses_retryCountedOnce() {
        jdbc.update("UPDATE heartbeat_monitors SET interval_seconds = 86400 WHERE id = ?", m.getId());
        long day = 24 * HOUR;
        for (int night = 1; night <= 3; night++) {
            now.set(T0 + night * day);
            Accepted a = svc.ingest(req(m.getPublicId(), "SUCCESS", key, "nightly-backup", null, null, null, null, IP));
            assertThat(a.duplicate()).as("gece " + night).isFalse();
            now.set(T0 + night * day + 5 * MIN);
            Accepted again = svc.ingest(req(m.getPublicId(), "SUCCESS", key, "nightly-backup", null, null, null, null, IP));
            assertThat(again.duplicate()).as("gece " + night + " tekrar").isTrue();
        }
        List<HeartbeatEvent> ev = eventsOf();
        assertThat(ev).hasSize(3).allSatisfy(e -> {
            assertThat(e.getSignal()).isEqualTo("SUCCESS");
            assertThat(e.getOk()).isTrue();
        });
        assertThat(ev).extracting(HeartbeatEvent::getDedupeKey).doesNotHaveDuplicates();
        assertThat(reload().getLastSuccessMs()).isEqualTo(T0 + 3 * day);
        assertThat(svc.counters().get("duplicate")).isEqualTo(3L);
    }

    @Test
    void fixedRunId_startAndSuccess_eachNightPairsItsOwnStart() {
        jdbc.update("UPDATE heartbeat_monitors SET interval_seconds = 86400 WHERE id = ?", m.getId());
        long day = 24 * HOUR;
        for (int night = 1; night <= 3; night++) {
            now.set(T0 + night * day - 10 * MIN);
            assertThat(svc.ingest(req(m.getPublicId(), "START", key, "nightly-backup", null, null, null, null, IP))
                    .duplicate()).isFalse();
            now.set(T0 + night * day - 10 * MIN + 30_000L);   // START tekrarı (çalışma açık)
            assertThat(svc.ingest(req(m.getPublicId(), "START", key, "nightly-backup", null, null, null, null, IP))
                    .duplicate()).isTrue();
            now.set(T0 + night * day);
            assertThat(svc.ingest(req(m.getPublicId(), "SUCCESS", key, "nightly-backup", null, null, null, null, IP))
                    .duplicate()).isFalse();
        }
        List<HeartbeatEvent> ev = eventsOf();
        assertThat(ev.stream().filter(e -> "START".equals(e.getSignal()))).hasSize(3);
        assertThat(ev.stream().filter(e -> "SUCCESS".equals(e.getSignal())))
                .hasSize(3).allSatisfy(e -> assertThat(e.getDurationMs()).isEqualTo(10 * MIN));
    }

    @Test
    void sameRunConcurrentCopies_oneRow() throws Exception {
        now.set(T0 + 20 * MIN);
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Accepted> call = () -> {
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return svc.ingest(req(m.getPublicId(), "SUCCESS", key, "copy-1", null, null, null, null, IP));
            };
            var f1 = pool.submit(call);
            var f2 = pool.submit(call);
            Accepted a1 = f1.get(30, java.util.concurrent.TimeUnit.SECONDS);
            Accepted a2 = f2.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(List.of(a1.duplicate(), a2.duplicate())).containsExactlyInAnyOrder(false, true);
        } finally {
            pool.shutdownNow();
        }
        assertThat(eventsOf()).hasSize(1);
    }

    @Test
    void runKey_format() {
        HeartbeatEvaluator.Row before = HeartbeatEvaluator.of(m);
        assertThat(HeartbeatIngestService.runKey(5L, "SUCCESS", "nightly-backup", before, false, T0))
                .isEqualTo("run:5:SUCCESS:nightly-backup#0");
        assertThat(HeartbeatIngestService.runKey(5L, "SUCCESS", "r", before, true, T0)).isEqualTo("run:5:SUCCESS:r#p" + T0);
        assertThat(HeartbeatIngestService.runKey(5L, "SUCCESS", null, before, false, T0)).isNull();
        String longest = HeartbeatIngestService.runKey(Long.MAX_VALUE, "SUCCESS", "x".repeat(64), before, true, Long.MAX_VALUE);
        assertThat(longest.length()).isLessThanOrEqualTo(120);
    }

    /** Uzun çalışma: START son andan önce + sonuç START + azami süre içinde → geç değil (değerlendirmeyle AYNI kural). */
    @Test
    void longRunWithinMaxRuntime_resultIsNotLate() {
        jdbc.update("UPDATE heartbeat_monitors SET max_runtime_seconds = 1800 WHERE id = ?", m.getId());
        now.set(T0 + 55 * MIN);
        svc.ingest(req(m.getPublicId(), "START", key, "r-a", null, null, null, null, IP));
        // son an T0 + 65 dk geçti ama çalışma 30 dk içinde: değerlendirme geç demez
        assertThat(HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(reload()), T0 + 80 * MIN, Set.of()).late()).isFalse();
        now.set(T0 + 80 * MIN);
        svc.ingest(req(m.getPublicId(), "SUCCESS", key, "r-a", null, null, null, null, IP));
        HeartbeatEvent done = eventsOf().get(1);
        assertThat(done.getLate()).isFalse();
        assertThat(done.getOk()).isTrue();
        assertThat(reload().getLastSuccessLate()).isFalse();

        // son andan SONRA başlayan çalışma geç başlamıştır: sonucu geç
        now.set(T0 + 150 * MIN);   // çapa T0 + 80 → vade T0 + 140, son an T0 + 145
        svc.ingest(req(m.getPublicId(), "START", key, "r-b", null, null, null, null, IP));
        assertThat(HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(reload()), T0 + 151 * MIN, Set.of()).late()).isTrue();
        now.set(T0 + 155 * MIN);
        svc.ingest(req(m.getPublicId(), "SUCCESS", key, "r-b", null, null, null, null, IP));
        assertThat(eventsOf().get(3).getLate()).isTrue();
        assertThat(reload().getLastSuccessLate()).isTrue();
    }

    /** MISSED yazılmış bir dönemde gelen geç sonuç: dönem BİR kez başarısız sayılır (MISSED satırı sayılmaz olur). */
    @Test
    void lateResultAfterMissed_periodCountedOnce() {
        HeartbeatEvent miss = new HeartbeatEvent();
        miss.setMonitorId(m.getId());
        miss.setSignal("MISSED");
        miss.setOk(false);
        miss.setReceivedMs(T0 + 65 * MIN);
        miss.setReceivedAt(HeartbeatAlarmText.iso(T0 + 65 * MIN));
        miss.setExpectedAt(HeartbeatAlarmText.iso(T0 + HOUR));
        miss.setDedupeKey(HeartbeatSweep.missKey(m.getId(), T0 + HOUR));
        events.saveAndFlush(miss);
        now.set(T0 + 80 * MIN);
        svc.ingest(req("SUCCESS"));
        List<HeartbeatEvent> ev = eventsOf();
        assertThat(ev.get(0).getOk()).as("cevaplanan dönemin MISSED satırı sayılmaz").isNull();
        assertThat(ev.get(1).getLate()).isTrue();
        assertThat(ev.get(1).getOk()).isFalse();
        Integer counted = jdbc.queryForObject("SELECT COUNT(*) FROM heartbeat_events WHERE monitor_id = ? AND "
                + HeartbeatEvent.COUNTED_SQL, Integer.class, m.getId());
        assertThat(counted).as("dönem bir kez sayılır").isEqualTo(1);
    }

    @Test
    void olderOutOfOrderSignal_isHistoryOnly() {
        now.set(T0 + 50 * MIN);
        svc.ingest(req("SUCCESS"));
        now.set(T0 + 40 * MIN); // saat geri: önceki an
        svc.ingest(req("FAIL"));
        HeartbeatMonitor r = reload();
        assertThat(r.getLastTerminalMs()).isEqualTo(T0 + 50 * MIN);
        assertThat(r.getLastFailMs()).isNull();
        assertThat(eventsOf()).hasSize(2);
    }

    @Test
    void pausedMonitor_historyOnly() {
        String k2 = HeartbeatKeys.newKey();
        HeartbeatMonitor paused = save("duraklatilmis-is", false, k2, null);
        now.set(T0 + 10 * MIN);
        Accepted a = svc.ingest(req(paused.getPublicId(), "SUCCESS", k2, null, null, null, null, null, IP));
        assertThat(a.paused()).isTrue();
        assertThat(a.nextExpectedAt()).isNull();
        HeartbeatMonitor r = monitors.findById(paused.getId()).orElseThrow();
        assertThat(r.getLastTerminalMs()).isNull();
        // İnceleme 2026-12-03: duraklatılmış izlemenin sinyali SONUÇ SAYILMAZ (ok / late / beklenen an boş)
        HeartbeatEvent e = events.findAll().stream().filter(x -> x.getMonitorId().equals(paused.getId())).findFirst()
                .orElseThrow();
        assertThat(e.getOk()).isNull();
        assertThat(e.getLate()).isNull();
        assertThat(e.getExpectedAt()).isNull();
        Integer counted = jdbc.queryForObject("SELECT COUNT(*) FROM heartbeat_events WHERE monitor_id = ? AND "
                + HeartbeatEvent.COUNTED_SQL, Integer.class, paused.getId());
        assertThat(counted).isZero();
    }

    // ── Anahtar ──────────────────────────────────────────────────────────────

    /**
     * İnceleme 2026-12-03 (YÜKSEK): anahtarsız oluşturulan izlemenin çapası oluşturma anında kalıyordu; günler sonra üretilen
     * ilk anahtar o çapadan sahte LATE + yüzlerce kaçırılan dönem açıyordu. İlk anahtar izlemeyi aynı UPDATE'te yeniden kurar.
     */
    @Test
    void firstKeyAfterDays_rearmsTheMonitor_noFalseLate() {
        HeartbeatMonitor keyless = save("anahtarsiz-olusturuldu", true, null, null);   // armed T0, generate_key:false
        now.set(T0 + 5 * 24 * HOUR);
        String k2 = HeartbeatKeys.newKey();
        assertThat(monitors.setFirstKey(keyless.getId(), HeartbeatKeys.hash(k2), null, HeartbeatKeys.hint(k2),
                HeartbeatAlarmText.iso(now.get()), "Test", now.get())).isEqualTo(1);
        HeartbeatMonitor fresh = monitors.findById(keyless.getId()).orElseThrow();
        assertThat(fresh.getArmedMs()).isEqualTo(now.get());
        assertThat(fresh.getDueMs()).isNull();

        HeartbeatEvaluator.Verdict first = HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(fresh), now.get(), Set.of());
        assertThat(first.late()).as("ilk süpürme alarm açmaz").isFalse();
        assertThat(first.problems()).isEmpty();
        assertThat(first.missedPeriods()).isZero();
        assertThat(first.state()).isEqualTo(HeartbeatEvaluator.STATE_WAITING);
        assertThat(first.dueMs()).isEqualTo(now.get() + HOUR);

        // beklenti anahtar anından işler: bir aralık + tolerans sonra tek dönem geç
        long later = now.get() + HOUR + 5 * MIN + 1;
        HeartbeatEvaluator.Verdict v = HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(fresh), later, Set.of());
        assertThat(v.late()).isTrue();
        assertThat(v.missedPeriods()).isEqualTo(1);
    }

    @Test
    void missingKey_401() {
        Refusal f = refused(req(m.getPublicId(), "SUCCESS", "  ", null, null, null, null, null, IP));
        assertThat(f.status).isEqualTo(401);
        assertThat(f.code).isEqualTo("HEARTBEAT_KEY_MISSING");
        assertThat(eventsOf()).isEmpty();
    }

    @Test
    void wrongKey_unknownId_noKey_allSameUnauthorized() {
        Refusal wrong = refused(req(m.getPublicId(), "SUCCESS", HeartbeatKeys.newKey(), null, null, null, null, null, IP));
        Refusal unknown = refused(req("hb_doesnotexist000000000", "SUCCESS", key, null, null, null, null, null, IP));
        Refusal badId = refused(req("../etc", "SUCCESS", key, null, null, null, null, null, IP));
        HeartbeatMonitor noKey = save("anahtarsiz", true, null, null);
        Refusal keyless = refused(req(noKey.getPublicId(), "SUCCESS", key, null, null, null, null, null, IP));
        for (Refusal f : List.of(wrong, unknown, badId, keyless)) {
            assertThat(f.status).isEqualTo(401);
            assertThat(f.code).isEqualTo("HEARTBEAT_UNAUTHORIZED");
            assertThat(f.getMessage()).isEqualTo(wrong.getMessage());
        }
        assertThat(events.count()).isZero();
        assertThat(svc.counters().get("unauthorized")).isEqualTo(4L);
    }

    @Test
    void previousKey_acceptedOnlyDuringOverlap() {
        String old = HeartbeatKeys.newKey();
        jdbc.update("UPDATE heartbeat_monitors SET prev_key_hash = ?, prev_key_expires_ms = ? WHERE id = ?",
                HeartbeatKeys.hash(old), T0 + HOUR, m.getId());
        now.set(T0 + 30 * MIN);
        assertThat(svc.ingest(req(m.getPublicId(), "SUCCESS", old, null, null, null, null, null, IP)).duplicate()).isFalse();
        now.set(T0 + HOUR);
        assertThat(refused(req(m.getPublicId(), "SUCCESS", old, null, null, null, null, null, IP)).status).isEqualTo(401);
    }

    @Test
    void authFailLimit_blocksOnlyFailedAttempts() {
        when(rateLimits.hit(org.mockito.ArgumentMatchers.startsWith("heartbeat-authfail"), any()))
                .thenReturn(new RateLimitCounterService.State(99, System.currentTimeMillis() + 60_000L, false));
        Refusal f = refused(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, null, null, IP));
        assertThat(f.status).isEqualTo(429);
        assertThat(f.code).isEqualTo("RATE_LIMITED");
        assertThat(f.retryAfterSeconds).isPositive();
        // doğru anahtar aynı adresten yine kabul edilir
        now.set(T0 + 5 * MIN);
        assertThat(svc.ingest(req("SUCCESS")).duplicate()).isFalse();
    }

    @Test
    void keyInQuery_400_nothingRecorded() {
        for (String q : List.of("key=abc", "x=1&token=y", "a=hbk_abc", "API_KEY=z", "secret", "apikey=1")) {
            Refusal f = refused(req(m.getPublicId(), "SUCCESS", key, null, null, null, null, q, IP));
            assertThat(f.status).as(q).isEqualTo(400);
            assertThat(f.code).isEqualTo("HEARTBEAT_KEY_IN_URL");
        }
        assertThat(eventsOf()).isEmpty();
        now.set(T0 + MIN);
        assertThat(svc.ingest(req(m.getPublicId(), "SUCCESS", key, null, null, null, null, "page=1&monkey", IP)))
                .isNotNull();
    }

    @Test
    void keyInQuery_rules() {
        assertThat(HeartbeatIngestService.keyInQuery(null)).isFalse();
        assertThat(HeartbeatIngestService.keyInQuery("")).isFalse();
        assertThat(HeartbeatIngestService.keyInQuery("v=1&monkey=2")).isFalse();
        assertThat(HeartbeatIngestService.keyInQuery("hbk%5Fabc")).isTrue();
        assertThat(HeartbeatIngestService.keyInQuery("Token=1")).isTrue();
        assertThat(HeartbeatIngestService.keyInQuery("a=1&api-key=2")).isTrue();
        assertThat(HeartbeatIngestService.keyInQuery("x".repeat(20_000) + "&key=1")).isFalse(); // tarama tavanı
    }

    // ── Sınırlar / kaynak / anahtar ──────────────────────────────────────────

    @Test
    void ingestDisabled_503() {
        settings.put(HeartbeatIngestService.KEY_INGEST_ENABLED, false);
        Refusal f = refused(req("SUCCESS"));
        assertThat(f.status).isEqualTo(503);
        assertThat(f.code).isEqualTo("HEARTBEAT_DISABLED");
        assertThat(f.retryAfterSeconds).isEqualTo(60);
        assertThat(svc.counters().get("disabled")).isEqualTo(1L);
    }

    @Test
    void ipLimit_429() {
        when(rateLimits.hit(org.mockito.ArgumentMatchers.startsWith("heartbeat-ip"), any()))
                .thenReturn(new RateLimitCounterService.State(700, System.currentTimeMillis() + 30_000L, false));
        Refusal f = refused(req("SUCCESS"));
        assertThat(f.status).isEqualTo(429);
        assertThat(f.retryAfterSeconds).isBetween(1L, 30L);
    }

    @Test
    void allowedSources_enforced() {
        String k2 = HeartbeatKeys.newKey();
        HeartbeatMonitor guarded = save("korumali-is", true, k2, "[\"10.0.0.0/8\"]");
        Refusal f = refused(req(guarded.getPublicId(), "SUCCESS", k2, null, null, null, null, null, "192.168.1.5"));
        assertThat(f.status).isEqualTo(403);
        assertThat(f.code).isEqualTo("HEARTBEAT_SOURCE_DENIED");
        now.set(T0 + MIN);
        assertThat(svc.ingest(req(guarded.getPublicId(), "SUCCESS", k2, null, null, null, null, null, "10.9.8.7")))
                .isNotNull();
    }

    @Test
    void allowedSources_unreadableMatchesNothing() {
        assertThat(HeartbeatIngestService.allowedSources(null)).isEmpty();
        assertThat(HeartbeatIngestService.allowedSources("[]")).isEmpty();
        assertThat(HeartbeatIngestService.allowedSources("{bozuk")).containsExactly("!none");
        assertThat(HeartbeatIngestService.allowedSources("[\"not-an-ip\"]")).containsExactly("!none");
    }

    @Test
    void perMonitorLimit_countsOwnRows() {
        settings.put(HeartbeatIngestService.KEY_MONITOR_PER_MINUTE, 2);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START"));
        now.set(T0 + 10 * MIN + 1000);
        svc.ingest(req("SUCCESS"));
        now.set(T0 + 10 * MIN + 2000);
        Refusal f = refused(req("SUCCESS"));
        assertThat(f.status).isEqualTo(429);
        assertThat(eventsOf()).hasSize(2);
    }

    // ── Gövde ────────────────────────────────────────────────────────────────

    @Test
    void jsonBody_fieldsAndMaskedMessage() {
        now.set(T0 + 10 * MIN);
        String body = "{\"message\":\"yedek bitti, anahtar " + key + " password=hunter22\",\"run_id\":\"r-9\",\"exit_code\":0}";
        svc.ingest(req(m.getPublicId(), "SUCCESS", key, null, null, "application/json; charset=utf-8", body, null, IP));
        HeartbeatEvent e = eventsOf().get(0);
        assertThat(e.getRunId()).isEqualTo("r-9");
        assertThat(e.getExitCode()).isZero();
        assertThat(e.getMessage()).startsWith("yedek bitti").doesNotContain(key).doesNotContain("hunter22");
        assertThat(reload().getLastMessage()).isEqualTo(e.getMessage());
    }

    @Test
    void plainBody_isTheMessage() {
        now.set(T0 + 10 * MIN);
        svc.ingest(req(m.getPublicId(), "FAIL", key, null, null, "application/x-www-form-urlencoded", "disk dolu\r\n", null, IP));
        assertThat(eventsOf().get(0).getMessage()).isEqualTo("disk dolu");
    }

    @Test
    void bodyErrors_namedField() {
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, null, null, "application/json", "{bozuk", null, IP)).field)
                .isEqualTo("body");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, null, null, "application/json", "[1,2]", null, IP)).field)
                .isEqualTo("body");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, "a", null, "application/json", "{\"run_id\":\"b\"}", null, IP))
                .field).isEqualTo("run_id");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, null, "1", "application/json", "{\"exit_code\":2}", null, IP))
                .field).isEqualTo("exit_code");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, null, "abc", null, null, null, IP)).field)
                .isEqualTo("exit_code");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, "bad id!", null, null, null, null, IP)).field)
                .isEqualTo("run_id");
        assertThat(refused(req(m.getPublicId(), "SUCCESS", key, null, null, "application/json", "{\"message\":5}", null, IP))
                .field).isEqualTo("message");
        Refusal f = refused(req(m.getPublicId(), "SUCCESS", key, null, "99999999999", null, null, null, IP));
        assertThat(f.status).isEqualTo(400);
        assertThat(f.code).isEqualTo("VALIDATION_FAILED");
        assertThat(eventsOf()).isEmpty();
        assertThat(svc.counters().get("bad_request")).isEqualTo(8L);
    }

    @Test
    void messageStorageOff() {
        settings.put(HeartbeatIngestService.KEY_MAX_MESSAGE, 0);
        now.set(T0 + MIN);
        svc.ingest(req(m.getPublicId(), "FAIL", key, null, null, "text/plain", "gizli olmayan ama saklanmayacak", null, IP));
        assertThat(eventsOf().get(0).getMessage()).isNull();
    }

    @Test
    void runIdRules() {
        assertThat(HeartbeatIngestService.validRunId("a.b_c:d-1")).isTrue();
        assertThat(HeartbeatIngestService.validRunId("x".repeat(64))).isTrue();
        assertThat(HeartbeatIngestService.validRunId("x".repeat(65))).isFalse();
        assertThat(HeartbeatIngestService.validRunId("a b")).isFalse();
        assertThat(HeartbeatIngestService.validRunId("")).isFalse();
    }

    @Test
    void counters_coverEveryOutcome() {
        assertThat(svc.counters().keySet()).containsExactlyElementsOf(HeartbeatIngestService.OUTCOMES);
        svc.count("too_large");
        svc.count("nope");
        svc.count(null);
        assertThat(svc.counters().get("too_large")).isEqualTo(1L);
    }
}
