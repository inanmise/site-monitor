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
        assertThat(events.findAll()).anyMatch(e -> e.getMonitorId().equals(paused.getId()));
    }

    // ── Anahtar ──────────────────────────────────────────────────────────────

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
