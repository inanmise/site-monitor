package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatEventRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.MonitoringOutageService;
import com.sitemonitor.service.checks.DbClock;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Nabız turu (12. tür, 2026-11-26): öğeler, hata kodları, teyidin satırı yeniden okuması, olay satırlarının tekilliği,
 * {@code due_ms} önbelleği ve alım sessizliği koruması. Saat enjekte edilir (DB saati + pod duvar saati) — deterministik.
 * Lider / kilit kapısı {@code SchedulerClusterScheduleTest}'te (bu sınıf yalnız turun kendisini sınar).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HeartbeatSweepTest {

    /** Sabit çapa (kurulma anı) ve "şimdi": aralık 1 sa + tolerans 5 dk → son an T0 + 3 900 000. */
    static final long T0 = 1_800_000_000_000L;
    static final long NOW = T0 + 4_000_000L;
    static final long DUE = T0 + 3_600_000L;
    static final long DEADLINE = T0 + 3_900_000L;

    @Mock HeartbeatMonitorRepository monitorRepo;
    @Mock HeartbeatEventRepository eventRepo;
    @Mock HolidayCalendarService holidays;
    @Mock MonitoringOutageService outage;
    @Mock AppSettingsService settings;

    final AtomicLong dbNow = new AtomicLong(NOW);
    final AtomicInteger clockReads = new AtomicInteger();
    final AtomicLong wall = new AtomicLong(5_000_000L);
    HeartbeatSweep sweep;

    @BeforeEach
    void setUp() {
        DbClock fake = new DbClock() {
            @Override public long nowMs() {
                clockReads.incrementAndGet();
                return dbNow.get();
            }
            @Override public boolean stale() {
                return false;
            }
        };
        sweep = newSweep(fake);
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(holidays.days()).thenReturn(Set.of());
    }

    private HeartbeatSweep newSweep(DbClock fake) {
        HeartbeatSweep s = new HeartbeatSweep(monitorRepo, eventRepo, new HeartbeatClock(fake), holidays, outage, settings);
        s.setWallClock(wall::get);
        return s;
    }

    // ── Kurgular ───────────────────────────────────────────────────────────

    /** Etkin, anahtarlı, 1 sa aralık + 5 dk tolerans; çapa T0 (hiç sonuç yok) → NOW'da gecikmiş. */
    static HeartbeatMonitor late(long id, String name) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(id);
        m.setName(name);
        m.setActive(true);
        m.setKeyHash("hash-" + id);
        m.setIntervalSeconds(3600);
        m.setGraceSeconds(300);
        m.setArmedMs(T0);
        m.setTeamId(7L);
        m.setPurpose("Gece yedeği");
        return m;
    }

    /** Sağlıklı: son başarı 1 dk önce. */
    static HeartbeatMonitor healthy(long id, String name) {
        HeartbeatMonitor m = late(id, name);
        m.setLastTerminalMs(NOW - 60_000L);
        m.setLastSuccessMs(NOW - 60_000L);
        m.setLastSignal("SUCCESS");
        return m;
    }

    /** Başarısız bildirdi (1 dk önce, çıkış kodu 3) — gecikmemiş. */
    static HeartbeatMonitor failed(long id, String name) {
        HeartbeatMonitor m = late(id, name);
        m.setLastSuccessMs(T0 + 1_000L);
        m.setLastFailMs(NOW - 60_000L);
        m.setLastTerminalMs(NOW - 60_000L);
        m.setLastSignal("FAIL");
        m.setLastExitCode(3);
        m.setLastMessage("disk dolu");
        m.setLastRunId("run-9");
        m.setLastRunMs(42_000L);
        return m;
    }

    /** Koşu 90 sn önce başladı, azami süre 60 sn → süre aşımı (gecikmemiş). */
    static HeartbeatMonitor overrun(long id, String name) {
        HeartbeatMonitor m = healthy(id, name);
        m.setLastTerminalMs(NOW - 120_000L);
        m.setLastSuccessMs(NOW - 120_000L);
        m.setLastStartMs(NOW - 90_000L);
        m.setMaxRuntimeSeconds(60);
        m.setLastRunId("run-7");
        m.setLastSignal("START");
        return m;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<MonitoringOutageService.SweepItem> fed(String type) {
        ArgumentCaptor<List> c = ArgumentCaptor.forClass(List.class);
        verify(outage).handleSweepResults(eq(type), c.capture());
        return (List<MonitoringOutageService.SweepItem>) c.getValue();
    }

    private static MonitoringOutageService.SweepItem of(List<MonitoringOutageService.SweepItem> items, String name) {
        return items.stream().filter(i -> name.equals(i.domain())).findFirst()
                .orElseThrow(() -> new AssertionError("öğe yok: " + name));
    }

    private void monitors(HeartbeatMonitor... ms) {
        when(monitorRepo.findByActiveTrue()).thenReturn(new ArrayList<>(Arrays.asList(ms)));
    }

    // ── Tur ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Etkin izleme yok → saat ve takvim OKUNMAZ, MOS'a hiçbir şey beslenmez")
    void emptyListReadsNothingElse() {
        monitors();
        sweep.run();
        assertThat(clockReads.get()).isZero();
        verifyNoInteractions(holidays, outage, eventRepo);
    }

    @Test
    @DisplayName("İzlemeler okunamazsa tur atlanır — istisna dışarı sızmaz, karar yok")
    void readFailureSkipsTheRound() {
        when(monitorRepo.findByActiveTrue()).thenThrow(new IllegalStateException("db yok"));
        assertThatCode(() -> sweep.run()).doesNotThrowAnyException();
        verifyNoInteractions(outage);
    }

    @Test
    @DisplayName("Üç tür sırayla beslenir: LATE → FAIL → OVERRUN; her izleme her türde bir öğe")
    void feedsThreeTypesInOrder() {
        monitors(late(1, "gece-yedegi"), failed(2, "fatura-isi"), overrun(3, "rapor-isi"), healthy(4, "temiz-is"));
        sweep.run();

        InOrder o = inOrder(outage);
        o.verify(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_LATE), any());
        o.verify(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_FAIL), any());
        o.verify(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_OVERRUN), any());

        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).hasSize(4);
        assertThat(fed(HeartbeatAlarmText.TYPE_FAIL)).hasSize(4);
        assertThat(fed(HeartbeatAlarmText.TYPE_OVERRUN)).hasSize(4);
    }

    @Test
    @DisplayName("LATE öğesi: [HB_LATE] hatası, ctx error öneksiz cümle, 1 teyit (5 sn), 1 kurtarma, vade alanları")
    void lateItemShape() {
        monitors(late(1, "gece-yedegi"), healthy(4, "temiz-is"));
        sweep.run();

        List<MonitoringOutageService.SweepItem> items = fed(HeartbeatAlarmText.TYPE_LATE);
        MonitoringOutageService.SweepItem down = of(items, "gece-yedegi");
        assertThat(down.up()).isFalse();
        assertThat(down.detail()).isEqualTo(HeartbeatAlarmText.DETAIL);
        assertThat(down.error()).startsWith("[" + HeartbeatAlarmText.CODE_LATE + "] ");
        Map<String, Object> ctx = down.ctxExtra();
        assertThat(ctx.get("error")).isEqualTo(HeartbeatAlarmText.stripCode(down.error()));
        assertThat((String) ctx.get("error")).doesNotStartWith("[");
        assertThat(ctx).containsEntry("monitor_confirm_attempts", 1)
                .containsEntry("monitor_confirm_interval_ms", HeartbeatSweep.CONFIRM_INTERVAL_MS)
                .containsEntry("monitor_recovery_checks", 1)
                .containsEntry("monitor_id", 1L)
                .containsEntry("monitor_name", "gece-yedegi")
                .containsEntry("team_id", 7L)
                .containsEntry(HeartbeatAlarmText.CTX_PURPOSE, "Gece yedeği")
                .containsEntry(HeartbeatAlarmText.CTX_EXPECTED_AT, HeartbeatAlarmText.iso(DUE))
                .containsEntry(HeartbeatAlarmText.CTX_DEADLINE_AT, HeartbeatAlarmText.iso(DEADLINE))
                .containsEntry(HeartbeatAlarmText.CTX_LATE_BY, 100L)
                .containsKey(HeartbeatAlarmText.CTX_MISSED)
                .containsKey("alert_level");
        // Nabız hatası ASLA ağ / kesinti sınıfı değildir (R7)
        assertThat(HeartbeatAlarmText.isHeartbeatError(down.error())).isTrue();

        MonitoringOutageService.SweepItem up = of(items, "temiz-is");
        assertThat(up.up()).isTrue();
        assertThat(up.error()).isNull();
        assertThat(up.ctxExtra()).doesNotContainKey("error").doesNotContainKey(HeartbeatAlarmText.CTX_LATE_BY);
    }

    @Test
    @DisplayName("FAIL öğesi: [HB_FAIL], teyitsiz (0), çıkış kodu / ileti / koşu kimliği / süre bağlamda")
    void failItemShape() {
        monitors(failed(2, "fatura-isi"));
        sweep.run();

        MonitoringOutageService.SweepItem it = of(fed(HeartbeatAlarmText.TYPE_FAIL), "fatura-isi");
        assertThat(it.up()).isFalse();
        assertThat(it.error()).startsWith("[" + HeartbeatAlarmText.CODE_FAIL + "] ");
        assertThat(it.ctxExtra()).containsEntry("monitor_confirm_attempts", 0)
                .containsEntry("monitor_recovery_checks", 1)
                .containsEntry(HeartbeatAlarmText.CTX_EXIT_CODE, 3)
                .containsEntry(HeartbeatAlarmText.CTX_MESSAGE, "disk dolu")
                .containsEntry(HeartbeatAlarmText.CTX_RUN_ID, "run-9")
                .containsEntry(HeartbeatAlarmText.CTX_DURATION_MS, 42_000L)
                .doesNotContainKey("monitor_confirm_interval_ms");
        // Gecikmemiş: LATE öğesi up
        assertThat(of(fed(HeartbeatAlarmText.TYPE_LATE), "fatura-isi").up()).isTrue();
    }

    @Test
    @DisplayName("OVERRUN öğesi: [HB_OVERRUN], 1 teyit (5 sn), başlangıç / azami süre / geçen süre bağlamda; satır bir kez")
    void overrunItemShape() {
        HeartbeatMonitor m = overrun(3, "rapor-isi");
        monitors(m);
        sweep.run();

        MonitoringOutageService.SweepItem it = of(fed(HeartbeatAlarmText.TYPE_OVERRUN), "rapor-isi");
        assertThat(it.up()).isFalse();
        assertThat(it.error()).startsWith("[" + HeartbeatAlarmText.CODE_OVERRUN + "] ");
        assertThat(it.ctxExtra()).containsEntry("monitor_confirm_attempts", 1)
                .containsEntry("monitor_confirm_interval_ms", HeartbeatSweep.CONFIRM_INTERVAL_MS)
                .containsEntry(HeartbeatAlarmText.CTX_RUN_STARTED_AT, HeartbeatAlarmText.iso(NOW - 90_000L))
                .containsEntry(HeartbeatAlarmText.CTX_MAX_RUNTIME, 60)
                .containsEntry(HeartbeatAlarmText.CTX_RUN_ID, "run-7")
                .containsEntry(HeartbeatAlarmText.CTX_DURATION_MS, 90_000L);

        ArgumentCaptor<HeartbeatEvent> ev = ArgumentCaptor.forClass(HeartbeatEvent.class);
        verify(eventRepo).save(ev.capture());
        assertThat(ev.getValue().getSignal()).isEqualTo(HeartbeatEvent.SIGNAL_OVERRUN);
        assertThat(ev.getValue().getDedupeKey()).isEqualTo(HeartbeatSweep.overKey(3L, NOW - 90_000L));
        assertThat(ev.getValue().getDurationMs()).isEqualTo(90_000L);
        assertThat(ev.getValue().getRunId()).isEqualTo("run-7");
        assertThat(ev.getValue().getOk()).isFalse();
    }

    @Test
    @DisplayName("Duraklatılmış ya da anahtarsız (NO_KEY) izleme öğe ÜRETMEZ")
    void pausedOrKeylessProducesNoItems() {
        HeartbeatMonitor keyless = late(5, "anahtarsiz");
        keyless.setKeyHash(null);
        HeartbeatMonitor paused = late(6, "duraklatilmis");
        paused.setActive(false);
        monitors(keyless, paused, late(1, "gece-yedegi"));
        sweep.run();

        for (String type : HeartbeatAlarmText.ALERT_TYPES) {
            assertThat(fed(type)).extracting(MonitoringOutageService.SweepItem::domain).containsExactly("gece-yedegi");
        }
        verify(eventRepo, never()).existingDedupeKeys(org.mockito.ArgumentMatchers.argThat(
                keys -> keys != null && keys.contains(HeartbeatSweep.missKey(5L, DUE))));
    }

    @Test
    @DisplayName("alert-enabled=false iken ERKEN DÖNÜLMEZ — üç tür de MOS'a beslenir (MOS sessiz uzlaştırır)")
    void alertDisabledStillFeedsMos() {
        when(settings.getBoolean(eq(HeartbeatSettings.KEY_ALERT_ENABLED), anyBoolean())).thenReturn(false);
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        for (String type : HeartbeatAlarmText.ALERT_TYPES) {
            assertThat(fed(type)).hasSize(1);
        }
    }

    // ── Olay satırları ─────────────────────────────────────────────────────

    @Test
    @DisplayName("MISSED satırı vade başına BİR kez: ikinci tur aynı anahtarı yeniden yazmaz")
    void missedRowOncePerDue() {
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        sweep.run();

        ArgumentCaptor<HeartbeatEvent> ev = ArgumentCaptor.forClass(HeartbeatEvent.class);
        verify(eventRepo, times(1)).save(ev.capture());
        HeartbeatEvent e = ev.getValue();
        assertThat(e.getSignal()).isEqualTo(HeartbeatEvent.SIGNAL_MISSED);
        assertThat(e.getDedupeKey()).isEqualTo("miss:1:" + DUE);
        assertThat(e.getMonitorId()).isEqualTo(1L);
        assertThat(e.getOk()).isFalse();
        // alınma anı = o vadenin son anı (oran / geçmiş dönemi doğru zamana koyar — inceleme 2026-12-03)
        assertThat(e.getReceivedMs()).isEqualTo(DEADLINE);
        assertThat(e.getExpectedAt()).isEqualTo(HeartbeatAlarmText.iso(DUE));
        verify(eventRepo, times(1)).existingDedupeKeys(List.of("miss:1:" + DUE));
    }

    @Test
    @DisplayName("Başka pod satırı zaten yazdıysa (existingDedupeKeys) ikinci satır yazılmaz")
    void missedRowAlreadyWrittenByAnotherPod() {
        when(eventRepo.existingDedupeKeys(any())).thenAnswer(i -> new ArrayList<>(i.<java.util.Collection<String>>getArgument(0)));
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        verify(eventRepo, never()).save(any());
    }

    /**
     * İnceleme 2026-12-03: üst üste kaçırılan dönemlerin HER biri bir kez sayılır (eskiden kesinti başına tek MISSED satırı).
     * Satırların alınma anı kendi son anlarıdır; bir sonraki turda yeni satır yazılmaz.
     */
    @Test
    @DisplayName("Üst üste kaçırılan 3 dönem → 3 MISSED satırı (vade başına bir), alınma anı = vadenin son anı")
    void consecutiveMissedPeriods_eachOnce() {
        long now3 = T0 + 3 * 3_600_000L + 6 * 60_000L;   // vadeler T0+1s, +2s, +3s; son anları +1s5d, +2s5d, +3s5d geçti
        dbNow.set(now3);
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        sweep.run();
        ArgumentCaptor<HeartbeatEvent> ev = ArgumentCaptor.forClass(HeartbeatEvent.class);
        verify(eventRepo, times(3)).save(ev.capture());
        assertThat(ev.getAllValues()).extracting(HeartbeatEvent::getDedupeKey).containsExactly(
                "miss:1:" + DUE, "miss:1:" + (DUE + 3_600_000L), "miss:1:" + (DUE + 7_200_000L));
        assertThat(ev.getAllValues()).extracting(HeartbeatEvent::getReceivedMs).containsExactly(
                DEADLINE, DEADLINE + 3_600_000L, DEADLINE + 7_200_000L);
        assertThat(ev.getAllValues()).allSatisfy(e -> assertThat(e.getOk()).isFalse());
        verify(eventRepo, times(1)).existingDedupeKeys(any());   // ikinci tur bellekten — sorgu yok
    }

    @Test
    @DisplayName("Uzun kesinti: en çok MAX_MISSED_ROWS satır (kesintinin ilk dönemleri)")
    void longOutage_missedRowsCapped() {
        dbNow.set(T0 + 500L * 3_600_000L);
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        ArgumentCaptor<HeartbeatEvent> ev = ArgumentCaptor.forClass(HeartbeatEvent.class);
        verify(eventRepo, times(HeartbeatSchedule.MAX_MISSED_ROWS)).save(ev.capture());
        assertThat(ev.getAllValues().get(0).getDedupeKey()).isEqualTo("miss:1:" + DUE);
    }

    @Test
    @DisplayName("Tur sırasında çapa değiştiyse (sinyal geldi) MISSED satırı yazılmaz — sonraki tur yeniden karar verir")
    void anchorMovedDuringTick_noMissedRow() {
        when(monitorRepo.anchorOf(1L)).thenReturn(List.<Object[]>of(new Object[] {NOW - 1_000L, T0}));
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        verify(eventRepo, never()).save(any());
        // çapa aynıysa yazılır
        when(monitorRepo.anchorOf(1L)).thenReturn(List.<Object[]>of(new Object[] {null, T0}));
        sweep.run();
        verify(eventRepo, times(1)).save(any());
    }

    @Test
    @DisplayName("Tekil dizin ihlali (yarış) sessizce yutulur ve bir daha denenmez")
    void uniqueViolationIsSwallowed() {
        when(eventRepo.save(any())).thenThrow(new DataIntegrityViolationException("ux_hbe_dedupe"));
        monitors(late(1, "gece-yedegi"));
        assertThatCode(() -> sweep.run()).doesNotThrowAnyException();
        sweep.run();
        verify(eventRepo, times(1)).save(any());
        // Tur yine de öğeleri besledi (iki turda da)
        verify(outage, times(2)).handleSweepResults(eq(HeartbeatAlarmText.TYPE_LATE), any());
    }

    // ── due_ms önbelleği ───────────────────────────────────────────────────

    @Test
    @DisplayName("due_ms yalnız DEĞİŞTİYSE yazılır, okunan çapaya koşullu (son sonuç yoksa -1)")
    void dueWrittenOnlyOnChange() {
        HeartbeatMonitor stale = late(1, "gece-yedegi");                // önbellek boş → yazılır
        HeartbeatMonitor same = late(2, "ayni-vade");
        same.setDueMs(DUE);                                             // zaten doğru → yazılmaz
        HeartbeatMonitor withTerm = healthy(4, "temiz-is");             // çapa = son sonuç
        monitors(stale, same, withTerm);
        sweep.run();

        verify(monitorRepo).updateDueIfAnchor(1L, DUE, -1L, T0);
        verify(monitorRepo, never()).updateDueIfAnchor(eq(2L), anyLong(), anyLong(), anyLong());
        verify(monitorRepo).updateDueIfAnchor(4L, NOW - 60_000L + 3_600_000L, NOW - 60_000L, T0);
        verify(monitorRepo, never()).clearDue(any());
    }

    @Test
    @DisplayName("Tanım hiç vade üretmiyorsa (bozuk cron) önbellek silinir — null bağlama yazılmaz")
    void dueClearedWhenScheduleHasNoDue() {
        HeartbeatMonitor broken = late(8, "bozuk-cron");
        broken.setKeyHash(null);                  // öğe üretmesin — yalnız önbellek davranışı sınanıyor
        broken.setScheduleMode("CRON");
        broken.setCronExpression("bu bir cron degil");
        broken.setDueMs(123L);
        monitors(broken);
        sweep.run();

        verify(monitorRepo).clearDue(8L);
        verify(monitorRepo, never()).updateDueIfAnchor(any(), any(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("Kurulma anı yoksa (armed_ms null) önbelleğe hiç dokunulmaz")
    void noArmedNoDueWrite() {
        HeartbeatMonitor m = late(1, "gece-yedegi");
        m.setArmedMs(null);
        monitors(m);
        sweep.run();
        verify(monitorRepo, never()).updateDueIfAnchor(any(), any(), anyLong(), anyLong());
        verify(monitorRepo, never()).clearDue(any());
    }

    // ── Teyit: satır yeniden okunur ────────────────────────────────────────

    @Test
    @DisplayName("Teyit satırı YENİDEN okur: tur sırasında sinyal geldiyse up, hâlâ gecikmişse down, prob yok")
    void recheckReReadsTheRow() {
        monitors(late(1, "gece-yedegi"));
        sweep.run();
        MonitoringOutageService.SweepItem it = of(fed(HeartbeatAlarmText.TYPE_LATE), "gece-yedegi");

        // Hâlâ gecikmiş
        when(monitorRepo.findById(1L)).thenReturn(Optional.of(late(1, "gece-yedegi")));
        Map<String, Object> r1 = it.recheck().get();
        assertThat(r1.get("status")).isEqualTo("down");
        assertThat((String) r1.get("error")).startsWith("[" + HeartbeatAlarmText.CODE_LATE + "] ");

        // Araya başarı sinyali girdi → up (titreşim açmaz)
        HeartbeatMonitor pinged = late(1, "gece-yedegi");
        pinged.setLastTerminalMs(NOW - 1_000L);
        pinged.setLastSuccessMs(NOW - 1_000L);
        when(monitorRepo.findById(1L)).thenReturn(Optional.of(pinged));
        assertThat(it.recheck().get()).containsEntry("status", "up");

        verify(monitorRepo, times(2)).findById(1L);
        verify(monitorRepo, times(1)).findByActiveTrue();   // teyit tam turu yeniden koşmaz
    }

    @Test
    @DisplayName("Teyit: silinmiş / duraklatılmış / anahtarsız izleme ya da okuma hatası → skipped (kanıt yok)")
    void recheckSkippedWhenNotEvaluable() {
        when(monitorRepo.findById(1L)).thenReturn(Optional.empty());
        assertThat(sweep.recheckNow(1L, HeartbeatEvaluator.PROBLEM_LATE)).containsEntry("status", "skipped");

        HeartbeatMonitor paused = late(1, "gece-yedegi");
        paused.setActive(false);
        when(monitorRepo.findById(1L)).thenReturn(Optional.of(paused));
        assertThat(sweep.recheckNow(1L, HeartbeatEvaluator.PROBLEM_LATE)).containsEntry("status", "skipped");

        HeartbeatMonitor keyless = late(1, "gece-yedegi");
        keyless.setKeyHash(null);
        when(monitorRepo.findById(1L)).thenReturn(Optional.of(keyless));
        assertThat(sweep.recheckNow(1L, HeartbeatEvaluator.PROBLEM_FAIL)).containsEntry("status", "skipped");

        when(monitorRepo.findById(1L)).thenThrow(new IllegalStateException("db yok"));
        assertThat(sweep.recheckNow(1L, HeartbeatEvaluator.PROBLEM_OVERRUN)).containsEntry("status", "skipped");
        assertThat(sweep.recheckNow(null, HeartbeatEvaluator.PROBLEM_LATE)).containsEntry("status", "skipped");
    }

    @Test
    @DisplayName("Teyit: FAIL ve OVERRUN da kendi kararlarını yeniden hesaplar")
    void recheckFailAndOverrun() {
        when(monitorRepo.findById(2L)).thenReturn(Optional.of(failed(2, "fatura-isi")));
        assertThat(sweep.recheckNow(2L, HeartbeatEvaluator.PROBLEM_FAIL)).containsEntry("status", "down");
        assertThat(sweep.recheckNow(2L, HeartbeatEvaluator.PROBLEM_LATE)).containsEntry("status", "up");

        when(monitorRepo.findById(3L)).thenReturn(Optional.of(overrun(3, "rapor-isi")));
        Map<String, Object> r = sweep.recheckNow(3L, HeartbeatEvaluator.PROBLEM_OVERRUN);
        assertThat(r).containsEntry("status", "down");
        assertThat((String) r.get("error")).startsWith("[" + HeartbeatAlarmText.CODE_OVERRUN + "] ");
    }

    // ── Alım sessizliği koruması ───────────────────────────────────────────

    @Test
    @DisplayName("Sessizlik: son sinyal 66 dk önce + 3 izleme o aralıkta gecikmiş → YALNIZ yeni LATE tutulur, MISSED yazılmaz")
    void silenceHoldsOnlyLate() {
        when(eventRepo.lastPingAt()).thenReturn(HeartbeatAlarmText.iso(T0));
        HeartbeatMonitor lateAndFailed = late(9, "gec-ve-basarisiz");
        lateAndFailed.setLastFailMs(T0 - 10_000L);     // çapa T0 kalsın (sonuç T0'dan önce)
        lateAndFailed.setLastTerminalMs(T0 - 10_000L);
        monitors(late(1, "a-isi"), late(2, "b-isi"), lateAndFailed, healthy(4, "temiz-is"));
        sweep.run();

        // Gecikmiş üç izlemenin LATE öğesi yok; gecikmemiş izlemenin (up) öğesi beslenmeye devam eder
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).extracting(MonitoringOutageService.SweepItem::domain)
                .containsExactly("temiz-is");
        // FAIL / OVERRUN etkilenmez
        assertThat(of(fed(HeartbeatAlarmText.TYPE_FAIL), "gec-ve-basarisiz").up()).isFalse();
        assertThat(fed(HeartbeatAlarmText.TYPE_FAIL)).hasSize(4);
        assertThat(fed(HeartbeatAlarmText.TYPE_OVERRUN)).hasSize(4);
        verify(eventRepo, never()).save(any());

        HeartbeatSweep.IngestSilence s = sweep.ingestSilence();
        assertThat(s.silent()).isTrue();
        assertThat(s.fresh()).isTrue();
        assertThat(s.reason()).isEqualTo(HeartbeatSweep.REASON_NO_PINGS);
        assertThat(s.sinceMs()).isEqualTo(NOW);
        assertThat(s.lastPingMs()).isEqualTo(T0);
        assertThat(sweep.isIngestSilent()).isTrue();
        assertThat(sweep.silentSinceMs()).isEqualTo(NOW);

        // Sessizlikte LATE teyidi kanıt sayılmaz; FAIL teyidi etkilenmez
        when(monitorRepo.findById(1L)).thenReturn(Optional.of(late(1, "a-isi")));
        assertThat(sweep.recheckNow(1L, HeartbeatEvaluator.PROBLEM_LATE)).containsEntry("status", "skipped");
        when(monitorRepo.findById(2L)).thenReturn(Optional.of(failed(2, "fatura-isi")));
        assertThat(sweep.recheckNow(2L, HeartbeatEvaluator.PROBLEM_FAIL)).containsEntry("status", "down");
    }

    @Test
    @DisplayName("Sessizlik: devreye girdiği an sonraki turlarda korunur; sinyal gelince kalkar")
    void silenceSinceIsStableAndExits() {
        when(eventRepo.lastPingAt()).thenReturn(HeartbeatAlarmText.iso(T0));
        monitors(late(1, "a-isi"), late(2, "b-isi"), late(3, "c-isi"));
        sweep.run();
        dbNow.set(NOW + 15_000L);
        sweep.run();
        assertThat(sweep.silentSinceMs()).isEqualTo(NOW);

        // Yeni sinyal geldi (1 dk önce) → koruma kalkar, LATE öğeleri yeniden beslenir
        when(eventRepo.lastPingAt()).thenReturn(HeartbeatAlarmText.iso(NOW + 15_000L - 60_000L));
        dbNow.set(NOW + 30_000L);
        sweep.run();
        assertThat(sweep.isIngestSilent()).isFalse();
    }

    @Test
    @DisplayName("Yeterince geciken izleme yoksa (< 3) son sinyal sorgusu YAPILMAZ, koruma devreye girmez")
    void fewLateMonitorsNoQuery() {
        monitors(late(1, "a-isi"), late(2, "b-isi"), healthy(4, "temiz-is"));
        sweep.run();
        verify(eventRepo, never()).lastPingAt();
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).extracting(MonitoringOutageService.SweepItem::domain)
                .contains("a-isi", "b-isi");
        assertThat(sweep.isIngestSilent()).isFalse();
    }

    @Test
    @DisplayName("Küme hiç sinyal görmemişse (lastPingAt null) kanıt yok — koruma devreye girmez, LATE beslenir")
    void neverPingedNoHold() {
        when(eventRepo.lastPingAt()).thenReturn(null);
        monitors(late(1, "a-isi"), late(2, "b-isi"), late(3, "c-isi"));
        sweep.run();
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).hasSize(3).allMatch(i -> !i.up());
        assertThat(sweep.isIngestSilent()).isFalse();
        verify(eventRepo, times(3)).save(any());
    }

    @Test
    @DisplayName("Son sinyal anı okunamazsa o tur yeni LATE beslenmez (bilinmiyor), durum değişmez")
    void lastPingReadFailureHoldsLate() {
        when(eventRepo.lastPingAt()).thenThrow(new IllegalStateException("db yok"));
        monitors(late(1, "a-isi"), late(2, "b-isi"), late(3, "c-isi"));
        sweep.run();
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).isEmpty();
        assertThat(sweep.isIngestSilent()).isFalse();
        verify(eventRepo, never()).save(any());
    }

    @Test
    @DisplayName("Alım kapalıysa (ingest-enabled=false) tek gecikmiş izlemenin bile LATE öğesi tutulur; neden INGEST_DISABLED")
    void ingestDisabledHoldsLate() {
        when(settings.getBoolean(eq(HeartbeatSettings.KEY_INGEST_ENABLED), anyBoolean())).thenReturn(false);
        monitors(late(1, "a-isi"), failed(2, "fatura-isi"));
        sweep.run();
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).extracting(MonitoringOutageService.SweepItem::domain)
                .containsExactly("fatura-isi");
        assertThat(of(fed(HeartbeatAlarmText.TYPE_FAIL), "fatura-isi").up()).isFalse();
        assertThat(sweep.ingestSilence().reason()).isEqualTo(HeartbeatSweep.REASON_INGEST_DISABLED);
        verify(eventRepo, never()).lastPingAt();
    }

    @Test
    @DisplayName("Koruma 0 dk = kapalı: sessiz aralık olsa bile LATE beslenir")
    void silenceGuardOff() {
        when(settings.getInt(eq(HeartbeatSettings.KEY_SILENCE_MINUTES), anyInt())).thenReturn(0);
        when(eventRepo.lastPingAt()).thenReturn(HeartbeatAlarmText.iso(T0));
        monitors(late(1, "a-isi"), late(2, "b-isi"), late(3, "c-isi"));
        sweep.run();
        assertThat(fed(HeartbeatAlarmText.TYPE_LATE)).hasSize(3);
        verify(eventRepo, never()).lastPingAt();
    }

    @Test
    @DisplayName("Durum tazeliği: karar STATUS_FRESH_MS'ten eskiyse 'bilinmiyor' (sessiz değil) döner")
    void statusFreshness() {
        assertThat(sweep.ingestSilence().fresh()).isFalse();
        when(eventRepo.lastPingAt()).thenReturn(HeartbeatAlarmText.iso(T0));
        monitors(late(1, "a-isi"), late(2, "b-isi"), late(3, "c-isi"));
        sweep.run();
        assertThat(sweep.isIngestSilent()).isTrue();

        wall.addAndGet(HeartbeatSweep.STATUS_FRESH_MS + 1);
        HeartbeatSweep.IngestSilence s = sweep.ingestSilence();
        assertThat(s.fresh()).isFalse();
        assertThat(s.silent()).isFalse();
        assertThat(sweep.isIngestSilent()).isFalse();
        assertThat(sweep.silentSinceMs()).isNull();
    }

    @Test
    @DisplayName("silenceHolds doğruluk tablosu (saf kural — herhangi bir pod'da hesaplanabilir)")
    void silenceHoldsTable() {
        long ping = T0;
        long now = T0 + 20 * 60_000L;
        List<Long> three = List.of(T0 + 1L, T0 + 2L, T0 + 3L);
        assertThat(HeartbeatSweep.silenceHolds(three, ping, now, 15)).isTrue();
        assertThat(HeartbeatSweep.silenceHolds(three, ping, now, 0)).as("koruma kapalı").isFalse();
        assertThat(HeartbeatSweep.silenceHolds(three, null, now, 15)).as("hiç sinyal yok").isFalse();
        assertThat(HeartbeatSweep.silenceHolds(three, ping, T0 + 15 * 60_000L, 15)).as("tam sınırda değil").isFalse();
        assertThat(HeartbeatSweep.silenceHolds(List.of(T0 + 1L, T0 + 2L), ping, now, 15)).as("iki izleme").isFalse();
        assertThat(HeartbeatSweep.silenceHolds(List.of(T0 - 1L, T0 + 1L, T0 + 2L), ping, now, 15))
                .as("son sinyalden önce gecikmiş sayılmaz").isFalse();
        assertThat(HeartbeatSweep.silenceHolds(Arrays.asList(null, T0 + 1L, T0 + 2L, T0 + 3L), ping, now, 15)).isTrue();
        assertThat(HeartbeatSweep.silenceHolds(null, ping, now, 15)).isFalse();
    }

    // ── Yardımcılar ────────────────────────────────────────────────────────

    @Test
    @DisplayName("Tekillik anahtarları kalıcı biçimde; parseUtc UTC ISO okur, bozuk değerde null")
    void keysAndParse() {
        assertThat(HeartbeatSweep.missKey(12L, 345L)).isEqualTo("miss:12:345");
        assertThat(HeartbeatSweep.overKey(12L, 678L)).isEqualTo("over:12:678");
        assertThat(HeartbeatSweep.parseUtc(HeartbeatAlarmText.iso(T0))).isEqualTo(T0);
        assertThat(HeartbeatSweep.parseUtc(HeartbeatAlarmText.iso(T0) + "Z")).isEqualTo(T0);
        assertThat(HeartbeatSweep.parseUtc("bozuk")).isNull();
        assertThat(HeartbeatSweep.parseUtc(" ")).isNull();
        assertThat(HeartbeatSweep.parseUtc(null)).isNull();
    }

    @Test
    @DisplayName("MOS beslemesi fırlatsa bile sonraki tür beslenir ve tur fırlatmaz")
    void feedFailureDoesNotStopTheRound() {
        org.mockito.Mockito.doThrow(new RuntimeException("mos patladi"))
                .when(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_LATE), any());
        monitors(late(1, "gece-yedegi"));
        assertThatCode(() -> sweep.run()).doesNotThrowAnyException();
        verify(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_FAIL), any());
        verify(outage).handleSweepResults(eq(HeartbeatAlarmText.TYPE_OVERRUN), any());
    }
}
