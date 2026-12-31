package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.model.HeartbeatRejection;
import com.sitemonitor.repository.HeartbeatEventRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.repository.HeartbeatRejectionRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.checks.DbClock;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Accepted;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Refusal;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Request;
import com.sitemonitor.service.lockout.RateLimitCounterService;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * H1 (2026-12-25): "çok kısa bitti" (D2, varsayılan kapalı) ve izleme başına reddedilen denemeler (A3) gerçek tablolarda.
 * D2: eşik yokken davranış birebir; eşik + eşleşen START → kısa başarı FAIL / SHORT_RUN; START'sız başarı normal; sınır
 * (eşit süre kısa değil); tekrar gönderim bir kez; duraklatılmış izleme etkilenmez. A3: bilinmeyen kimlik hiç yazılmaz,
 * dakikada bir (izleme × gerekçe × kaynak), izleme başına en yeni 20, anahtar kullanıcı aracısında maskeli, iki pod sınırlı.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class HeartbeatShortRunAndRejectionTest {

    private static final long MIN = 60_000L;
    private static final long T0 = 1_800_000_000_000L;
    private static final String IP = "10.1.2.3";

    @Autowired HeartbeatMonitorRepository monitors;
    @Autowired HeartbeatEventRepository events;
    @Autowired HeartbeatRejectionRepository rejections;
    @Autowired PlatformTransactionManager txManager;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    HeartbeatIngestService svc;
    HeartbeatRejectionRecorder recorder;
    RateLimitCounterService rateLimits;
    final AtomicLong now = new AtomicLong(T0);
    final Map<String, Object> settings = new HashMap<>();
    HeartbeatClock clock;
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
        clock = new HeartbeatClock(fixed);
        svc = new HeartbeatIngestService(monitors, events, rateLimits, clock, appSettings, holidays, txManager);
        recorder = new HeartbeatRejectionRecorder(rejections, clock);
        // Üretim yolu: zaman aşımlı JDBC yazımı (kablolama gibi).
        recorder.setJdbcTemplate(jdbc);
        svc.setRejections(recorder);
        key = HeartbeatKeys.newKey();
        m = save("gece-yedekleme", true, key, null, null);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM heartbeat_rejections");
        jdbc.update("DELETE FROM heartbeat_events");
        jdbc.update("DELETE FROM heartbeat_monitors");
    }

    private HeartbeatMonitor save(String name, boolean active, String plainKey, String allowedJson, Integer minRuntime) {
        HeartbeatMonitor x = new HeartbeatMonitor();
        x.setName(name);
        x.setActive(active);
        x.setTeamId(1L);
        x.setPublicId(HeartbeatKeys.newPublicId());
        x.setKeyHash(plainKey == null ? null : HeartbeatKeys.hash(plainKey));
        x.setKeyHint(plainKey == null ? null : HeartbeatKeys.hint(plainKey));
        x.setArmedMs(T0);
        x.setIntervalSeconds(3600);
        x.setGraceSeconds(300);
        x.setAllowedSourcesJson(allowedJson);
        x.setMinRuntimeSeconds(minRuntime);
        return monitors.saveAndFlush(x);
    }

    private void minRuntime(Integer seconds) {
        jdbc.update("UPDATE heartbeat_monitors SET min_runtime_seconds = ? WHERE id = ?", seconds, m.getId());
    }

    private Request req(String signal, String runId) {
        return req(m.getPublicId(), signal, key, runId, null, null, IP, "curl/8.5");
    }

    private static Request req(String publicId, String signal, String key, String runId, String query, String body,
                               String ip, String ua) {
        return new Request(publicId, signal, key, runId, null, null,
                body == null ? null : body.getBytes(StandardCharsets.UTF_8), query, ip, ua);
    }

    private List<HeartbeatEvent> eventsOf() {
        return events.findAll().stream().filter(e -> e.getMonitorId().equals(m.getId()))
                .sorted(Comparator.comparing(HeartbeatEvent::getId)).toList();
    }

    private HeartbeatMonitor reload() {
        return monitors.findById(m.getId()).orElseThrow();
    }

    private void refused(Request r) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> svc.ingest(r));
        assertThat(t).isInstanceOf(Refusal.class);
    }

    private List<HeartbeatRejection> rejectionsOf(Long monitorId) {
        return rejections.findTop20ByMonitorIdOrderByIdDesc(monitorId);
    }

    // ── D2: çok kısa bitti ─────────────────────────────────────────────────────

    @Test
    void noThreshold_shortPairedRunStaysSuccess_byteIdentical() {
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", "r1"));
        now.set(T0 + 10 * MIN + 2_000);
        Accepted a = svc.ingest(req("SUCCESS", "r1"));
        assertThat(a.signal()).isEqualTo("SUCCESS");
        assertThat(a.reason()).isNull();
        assertThat(a.body()).doesNotContainKey("reason");
        HeartbeatEvent done = eventsOf().get(1);
        assertThat(done.getSignal()).isEqualTo("SUCCESS");
        assertThat(done.getReason()).isNull();
        assertThat(done.getOk()).isTrue();
        assertThat(reload().getLastSuccessMs()).isEqualTo(T0 + 10 * MIN + 2_000);
    }

    @Test
    void thresholdAndPairedStart_shortRunStoredAsFail() {
        minRuntime(60);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", "r1"));
        now.set(T0 + 10 * MIN + 5_000);
        Accepted a = svc.ingest(new Request(m.getPublicId(), "SUCCESS", key, "r1", null, "text/plain",
                "yedek tamam".getBytes(StandardCharsets.UTF_8), null, IP, "curl/8.5"));
        // Yanıt işin gönderdiği sinyali (SUCCESS) söyler; sunucunun değerlendirmesi evaluated_as = FAIL olarak ayrı döner
        assertThat(a.signal()).isEqualTo("SUCCESS");
        assertThat(a.evaluatedAs()).isEqualTo("FAIL");
        assertThat(a.reason()).isEqualTo(HeartbeatEvent.REASON_SHORT_RUN);
        assertThat(a.body()).containsEntry("reason", "SHORT_RUN")
                .containsEntry("signal", "SUCCESS")
                .containsEntry("evaluated_as", "FAIL");
        HeartbeatEvent done = eventsOf().get(1);
        assertThat(done.getSignal()).isEqualTo("FAIL");
        assertThat(done.getReason()).isEqualTo("SHORT_RUN");
        assertThat(done.getOk()).isFalse();
        assertThat(done.getDurationMs()).isEqualTo(5_000L);
        assertThat(done.getMessage()).startsWith("Çalıştırma çok kısa sürdü (5 sn < en az 60 sn)").endsWith("yedek tamam");
        HeartbeatMonitor r = reload();
        assertThat(r.getLastFailMs()).isEqualTo(T0 + 10 * MIN + 5_000);
        assertThat(r.getLastSuccessMs()).isNull();
        assertThat(r.getLastMessage()).startsWith("Çalıştırma çok kısa sürdü");
        // dedupe anahtarı özgün sinyalle (SUCCESS) — aynı çalışmanın tekrarı bir kez sayılır
        assertThat(done.getDedupeKey()).contains(":SUCCESS:r1#");
    }

    @Test
    void shortRun_retryOfSameRun_countedOnce() {
        minRuntime(60);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", "r1"));
        now.set(T0 + 10 * MIN + 3_000);
        svc.ingest(req("SUCCESS", "r1"));
        now.set(T0 + 10 * MIN + 9_000);
        Accepted again = svc.ingest(req("SUCCESS", "r1"));
        assertThat(again.duplicate()).isTrue();
        // Tekrar gönderim ilk yanıtla aynı: gönderilen SUCCESS + değerlendirme FAIL
        assertThat(again.signal()).isEqualTo("SUCCESS");
        assertThat(again.evaluatedAs()).isEqualTo("FAIL");
        assertThat(again.reason()).isEqualTo("SHORT_RUN");
        assertThat(again.body()).containsEntry("signal", "SUCCESS").containsEntry("evaluated_as", "FAIL");
        assertThat(eventsOf()).hasSize(2);
    }

    @Test
    void realFailAfterShortRunOfSameRunId_isNotTreatedAsRetry() {
        minRuntime(60);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", "r1"));
        now.set(T0 + 10 * MIN + 3_000);
        svc.ingest(req("SUCCESS", "r1"));
        now.set(T0 + 10 * MIN + 4_000);
        Accepted fail = svc.ingest(req("FAIL", "r1"));
        assertThat(fail.duplicate()).isFalse();
        assertThat(fail.reason()).isNull();
        assertThat(eventsOf()).hasSize(3);
    }

    @Test
    void thresholdWithoutStart_successStaysSuccess() {
        minRuntime(60);
        now.set(T0 + 10 * MIN);
        Accepted a = svc.ingest(req("SUCCESS", null));
        assertThat(a.signal()).isEqualTo("SUCCESS");
        assertThat(a.reason()).isNull();
        assertThat(eventsOf().get(0).getDurationMs()).isNull();
        assertThat(eventsOf().get(0).getReason()).isNull();
    }

    @Test
    void boundary_equalDurationIsNotShort_longerIsSuccess() {
        minRuntime(60);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", "a"));
        now.set(T0 + 11 * MIN);   // tam 60 sn
        Accepted exact = svc.ingest(req("SUCCESS", "a"));
        assertThat(exact.signal()).isEqualTo("SUCCESS");
        assertThat(exact.evaluatedAs()).isNull();
        assertThat(exact.body()).doesNotContainKey("evaluated_as");
        now.set(T0 + 20 * MIN);
        svc.ingest(req("START", "b"));
        now.set(T0 + 20 * MIN + 59_999);   // 1 ms eksik
        Accepted shortOne = svc.ingest(req("SUCCESS", "b"));
        assertThat(shortOne.signal()).isEqualTo("SUCCESS");
        assertThat(shortOne.evaluatedAs()).isEqualTo("FAIL");
    }

    @Test
    void pausedMonitor_shortRunNotApplied() {
        HeartbeatMonitor paused = save("duraklatilmis", false, key, null, 60);
        now.set(T0 + 10 * MIN);
        svc.ingest(req(paused.getPublicId(), "START", key, "p1", null, null, IP, "curl/8.5"));
        now.set(T0 + 10 * MIN + 1_000);
        Accepted a = svc.ingest(req(paused.getPublicId(), "SUCCESS", key, "p1", null, null, IP, "curl/8.5"));
        assertThat(a.paused()).isTrue();
        assertThat(a.signal()).isEqualTo("SUCCESS");
        assertThat(a.reason()).isNull();
    }

    @Test
    void shortRunRule() {
        assertThat(HeartbeatEvaluator.shortRun(null, 1_000L)).isFalse();
        assertThat(HeartbeatEvaluator.shortRun(0, 1_000L)).isFalse();
        assertThat(HeartbeatEvaluator.shortRun(60, null)).isFalse();
        assertThat(HeartbeatEvaluator.shortRun(60, -5L)).isFalse();
        assertThat(HeartbeatEvaluator.shortRun(60, 59_999L)).isTrue();
        assertThat(HeartbeatEvaluator.shortRun(60, 60_000L)).isFalse();
        assertThat(HeartbeatIngestService.shortRunMessage(2_500, 30, null))
                .isEqualTo("Çalıştırma çok kısa sürdü (2 sn < en az 30 sn)");
        assertThat(HeartbeatIngestService.shortRunMessage(2_500, 30, "x".repeat(2_000))).hasSizeLessThanOrEqualTo(
                HeartbeatMessage.MAX_STORED_CHARS + 1);
    }

    // ── A3: reddedilen denemeler ──────────────────────────────────────────────

    @Test
    void knownMonitor_everyReasonRecorded_unknownIdNever() {
        String k2 = HeartbeatKeys.newKey();
        HeartbeatMonitor guarded = save("korumali", true, k2, "[\"10.0.0.0/8\"]", null);
        now.set(T0 + MIN);
        refused(req(m.getPublicId(), "SUCCESS", "  ", null, null, null, IP, "curl/8.5"));                 // anahtar yok
        refused(req(m.getPublicId(), "SUCCESS", HeartbeatKeys.newKey(), null, null, null, IP, "curl/8.5")); // yanlış anahtar
        refused(req(m.getPublicId(), "FAIL", key, null, "key=abc", null, IP, "curl/8.5"));                // adreste anahtar
        refused(req(guarded.getPublicId(), "SUCCESS", k2, null, null, null, "192.168.1.5", "curl/8.5"));  // kaynak
        refused(req("hb_doesnotexist000000000", "SUCCESS", key, null, null, null, IP, "curl/8.5"));       // bilinmeyen kimlik
        refused(req("hb_doesnotexist000000000", "SUCCESS", "", null, null, null, IP, "curl/8.5"));
        refused(req("../etc", "SUCCESS", key, null, "key=1", null, IP, "curl/8.5"));

        assertThat(rejectionsOf(m.getId())).extracting(HeartbeatRejection::getReason)
                .containsExactlyInAnyOrder("KEY_MISSING", "KEY_INVALID", "KEY_IN_URL");
        assertThat(rejectionsOf(guarded.getId())).extracting(HeartbeatRejection::getReason).containsExactly("SOURCE_DENIED");
        assertThat(rejections.count()).isEqualTo(4);
        HeartbeatRejection inUrl = rejectionsOf(m.getId()).stream()
                .filter(r -> "KEY_IN_URL".equals(r.getReason())).findFirst().orElseThrow();
        assertThat(inUrl.getSignal()).isEqualTo("FAIL");
        assertThat(inUrl.getSourceIp()).isEqualTo(IP);
        assertThat(inUrl.getRejectedAt()).isEqualTo(HeartbeatAlarmText.iso(T0 + MIN));
    }

    @Test
    void perMonitorLimit_recorded() {
        settings.put(HeartbeatIngestService.KEY_MONITOR_PER_MINUTE, 1);
        now.set(T0 + 10 * MIN);
        svc.ingest(req("START", null));
        now.set(T0 + 10 * MIN + 1_000);
        refused(req("SUCCESS", null));
        assertThat(rejectionsOf(m.getId())).extracting(HeartbeatRejection::getReason).containsExactly("RATE_LIMITED");
    }

    @Test
    void sameReasonAndSource_oncePerMinute_otherSourceSeparate() {
        now.set(T0 + MIN);
        for (int i = 0; i < 5; i++) refused(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, IP, "x"));
        refused(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, "10.9.9.9", "x"));
        assertThat(rejectionsOf(m.getId())).hasSize(2);
        now.set(T0 + 2 * MIN + 1);
        refused(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, IP, "x"));
        assertThat(rejectionsOf(m.getId())).hasSize(3);
    }

    @Test
    void cap_newestTwentyKept() {
        for (int i = 0; i < 30; i++) {
            now.set(T0 + i * 2 * MIN);
            refused(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, "10.0.0." + i, "x"));
        }
        List<HeartbeatRejection> rows = rejectionsOf(m.getId());
        assertThat(rows).hasSize(HeartbeatRejectionRecorder.KEEP);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM heartbeat_rejections WHERE monitor_id = ?", Long.class,
                m.getId())).isEqualTo(20L);
        assertThat(rows.get(0).getSourceIp()).isEqualTo("10.0.0.29");
        assertThat(rows.get(19).getSourceIp()).isEqualTo("10.0.0.10");
    }

    @Test
    void presentedKeyNeverStored_userAgentMasked() {
        String wrong = HeartbeatKeys.newKey();
        now.set(T0 + MIN);
        refused(req(m.getPublicId(), "SUCCESS", wrong, null, null, null, IP, "agent " + wrong + " " + key));
        HeartbeatRejection r = rejectionsOf(m.getId()).get(0);
        assertThat(r.getUserAgent()).doesNotContain(wrong).doesNotContain(key);
        assertThat(jdbc.queryForList("SELECT * FROM heartbeat_rejections").toString()).doesNotContain(wrong);
    }

    @Test
    void twoPods_eachWritesAtMostOncePerMinute() {
        HeartbeatRejectionRecorder podB = new HeartbeatRejectionRecorder(rejections, clock);
        podB.setJdbcTemplate(jdbc);
        now.set(T0 + MIN);
        for (int i = 0; i < 4; i++) {
            recorder.rejectedKnown(m.getId(), "KEY_INVALID", "SUCCESS", IP, "x", null);
            podB.rejectedKnown(m.getId(), "KEY_INVALID", "SUCCESS", IP, "x", null);
        }
        assertThat(rejectionsOf(m.getId())).hasSize(2);
    }

    @Test
    void recorderFailureNeverBreaksIngest() {
        HeartbeatRejectionRepository broken = mock(HeartbeatRejectionRepository.class);
        when(broken.save(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db"));
        svc.setRejections(new HeartbeatRejectionRecorder(broken, clock));
        now.set(T0 + MIN);
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() ->
                svc.ingest(req(m.getPublicId(), "SUCCESS", "hbk_wrong", null, null, null, IP, "x")));
        assertThat(t).isInstanceOf(Refusal.class);
        assertThat(((Refusal) t).status).isEqualTo(401);
    }

    @Test
    void unknownReason_ignored_dedupeMapBounded() {
        recorder.rejectedKnown(m.getId(), "WHATEVER", "SUCCESS", IP, "x", null);
        recorder.rejectedKnown(null, "KEY_INVALID", "SUCCESS", IP, "x", null);
        assertThat(rejections.count()).isZero();
        for (int i = 0; i < HeartbeatRejectionRecorder.DEDUPE_MAX_KEYS + 50; i++) {
            recorder.claim("k" + i, T0);
        }
        assertThat(recorder.dedupeSize()).isLessThanOrEqualTo(HeartbeatRejectionRecorder.DEDUPE_MAX_KEYS);
        // bir dakika sonra süresi geçenler temizlenir, yeni anahtar yine alınır
        assertThat(recorder.claim("fresh", T0 + HeartbeatRejectionRecorder.DEDUPE_MS + 1)).isTrue();
    }

    @Test
    void countSince_groupsPerMonitor() {
        String k2 = HeartbeatKeys.newKey();
        HeartbeatMonitor other = save("diger", true, k2, null, null);
        now.set(T0 + MIN);
        refused(req(m.getPublicId(), "SUCCESS", "hbk_a", null, null, null, "10.0.0.1", "x"));
        refused(req(m.getPublicId(), "SUCCESS", "hbk_a", null, null, null, "10.0.0.2", "x"));
        refused(req(other.getPublicId(), "SUCCESS", "hbk_a", null, null, null, "10.0.0.1", "x"));
        Map<Long, Long> counts = new HashMap<>();
        for (Object[] row : rejections.countSince(T0)) counts.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        assertThat(counts).containsEntry(m.getId(), 2L).containsEntry(other.getId(), 1L);
        assertThat(rejections.countSince(T0 + 2 * MIN)).isEmpty();
    }
}
