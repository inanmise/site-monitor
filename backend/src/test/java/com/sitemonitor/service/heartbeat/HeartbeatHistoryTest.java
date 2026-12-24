package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Zaman çizelgesi: olaylardan yuva (zamanında / geç / başarısız / kaçırıldı), cevaplanan beklenti için MISSED atlanır, aynı
 * beklenti için tek MISSED yuvası, canlı son yuva (bekliyor / sürüyor / kaçırıldı), tavan ve kesildi bayrağı.
 */
class HeartbeatHistoryTest {

    private static final long MIN = 60_000L, HOUR = 3_600_000L;
    private static final long T0 = 1_800_000_000_000L;

    private static Object[] row(long ms, String signal, Boolean ok, Boolean late, Long expectedMs, Long durationMs,
                                String runId) {
        return new Object[] {ms, signal, ok, late, expectedMs == null ? null : HeartbeatAlarmText.iso(expectedMs),
                durationMs, runId};
    }

    private static HeartbeatMonitor monitor(boolean active, boolean hasKey, Long lastTerminal, Long lastStart) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(1L);
        m.setActive(active);
        m.setKeyHash(hasKey ? "a".repeat(64) : null);
        m.setArmedMs(T0);
        m.setIntervalSeconds(3600);
        m.setGraceSeconds(300);
        m.setLastTerminalMs(lastTerminal);
        m.setLastStartMs(lastStart);
        m.setMaxRuntimeSeconds(3600);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("items");
    }

    @Test
    void outcomesFromEvents() {
        List<Object[]> rows = List.of(
                row(T0 + HOUR - MIN, "SUCCESS", true, false, T0 + HOUR, 120_000L, "r1"),
                row(T0 + 2 * HOUR + 10 * MIN, "SUCCESS", false, true, T0 + 2 * HOUR, null, null),
                row(T0 + 3 * HOUR + 30 * MIN, "START", null, null, null, null, "r3"),
                row(T0 + 3 * HOUR + 40 * MIN, "FAIL", false, false, T0 + 3 * HOUR + 10 * MIN, 600_000L, "r3"));
        HeartbeatMonitor m = monitor(false, true, null, null); // duraklatılmış: canlı yuva yok
        Map<String, Object> out = HeartbeatHistory.timeline(m, rows, T0, T0 + 4 * HOUR, T0 + 4 * HOUR, Set.of());
        List<Map<String, Object>> it = items(out);
        assertThat(it).extracting(x -> x.get("outcome")).containsExactly("on_time", "late", "failed");
        assertThat(it.get(0).get("expected_at")).isEqualTo(HeartbeatAlarmText.iso(T0 + HOUR));
        assertThat(it.get(0).get("deadline_at")).isEqualTo(HeartbeatAlarmText.iso(T0 + HOUR + 5 * MIN));
        assertThat(it.get(0).get("duration_ms")).isEqualTo(120_000L);
        assertThat(it.get(0).get("run_id")).isEqualTo("r1");
        assertThat(it.get(2).get("signal_at")).isEqualTo(HeartbeatAlarmText.iso(T0 + 3 * HOUR + 40 * MIN));
        assertThat(out.get("truncated")).isEqualTo(false);
        assertThat(out.get("mode")).isEqualTo("INTERVAL");
        assertThat(out.get("from")).isEqualTo(HeartbeatAlarmText.iso(T0));
    }

    @Test
    void missedSlot_skippedWhenAnsweredAndOncePerExpectation() {
        long exp = T0 + HOUR;
        List<Object[]> rows = List.of(
                row(exp + 6 * MIN, "MISSED", false, null, exp, null, null),
                row(exp + 7 * MIN, "MISSED", false, null, exp, null, null),
                row(T0 + 2 * HOUR + 6 * MIN, "MISSED", false, null, T0 + 2 * HOUR, null, null),
                row(T0 + 2 * HOUR + 20 * MIN, "SUCCESS", false, true, T0 + 2 * HOUR, null, null));
        List<Map<String, Object>> it = items(HeartbeatHistory.timeline(monitor(false, true, null, null), rows, T0,
                T0 + 3 * HOUR, T0 + 3 * HOUR, Set.of()));
        assertThat(it).extracting(x -> x.get("outcome")).containsExactly("missed", "late");
        assertThat(it.get(0).get("signal_at")).isNull();
    }

    @Test
    void liveSlot_pendingRunningMissed() {
        long last = T0 + 2 * HOUR;
        List<Object[]> rows = new ArrayList<>();
        rows.add(row(last, "SUCCESS", true, false, last, null, null));
        // bekliyor: vade last + 1 sa, şimdi vadeden önce
        List<Map<String, Object>> pending = items(HeartbeatHistory.timeline(monitor(true, true, last, null), rows, T0,
                last + 30 * MIN, last + 30 * MIN, Set.of()));
        assertThat(pending.get(pending.size() - 1).get("outcome")).isEqualTo("pending");
        assertThat(pending.get(pending.size() - 1).get("expected_at")).isEqualTo(HeartbeatAlarmText.iso(last + HOUR));
        // sürüyor: açık çalışma
        List<Map<String, Object>> running = items(HeartbeatHistory.timeline(monitor(true, true, last, last + 50 * MIN),
                rows, T0, last + 55 * MIN, last + 55 * MIN, Set.of()));
        assertThat(running.get(running.size() - 1).get("outcome")).isEqualTo("running");
        // kaçırıldı: son an geçti, açık çalışma yok
        List<Map<String, Object>> missed = items(HeartbeatHistory.timeline(monitor(true, true, last, null), rows, T0,
                last + 2 * HOUR, last + 2 * HOUR, Set.of()));
        assertThat(missed.get(missed.size() - 1).get("outcome")).isEqualTo("missed");
    }

    @Test
    void noLiveSlot_withoutKeyOrPaused() {
        assertThat(items(HeartbeatHistory.timeline(monitor(true, false, null, null), List.of(), T0, T0 + HOUR, T0 + HOUR,
                Set.of()))).isEmpty();
        assertThat(items(HeartbeatHistory.timeline(monitor(false, true, null, null), List.of(), T0, T0 + HOUR, T0 + HOUR,
                Set.of()))).isEmpty();
        assertThat(items(HeartbeatHistory.timeline(null, null, T0, T0 + HOUR, T0 + HOUR, Set.of()))).isEmpty();
    }

    @Test
    void capped_newestKept() {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < HeartbeatHistory.MAX_ITEMS + 20; i++)
            rows.add(row(T0 + i * HOUR, "SUCCESS", true, false, T0 + i * HOUR, null, "r" + i));
        Map<String, Object> out = HeartbeatHistory.timeline(monitor(false, true, null, null), rows, T0, T0 + 600 * HOUR,
                T0 + 600 * HOUR, Set.of());
        List<Map<String, Object>> it = items(out);
        assertThat(it).hasSize(HeartbeatHistory.MAX_ITEMS);
        assertThat(it.get(it.size() - 1).get("run_id")).isEqualTo("r" + (HeartbeatHistory.MAX_ITEMS + 19));
        assertThat(out.get("truncated")).isEqualTo(true);
    }

    /** İnceleme 2026-12-25: duraklatılmış izlemeye gelen sinyal ({@code ok} null, yalnız geçmiş) yuva değildir. */
    @Test
    void pausedSignalIsNotASlot() {
        List<Object[]> rows = List.of(
                row(T0 + HOUR - MIN, "SUCCESS", true, false, T0 + HOUR, null, "r1"),
                row(T0 + 2 * HOUR, "SUCCESS", null, null, null, null, "p1"),
                row(T0 + 2 * HOUR + MIN, "FAIL", null, null, null, 5_000L, "p2"));
        List<Map<String, Object>> it = items(HeartbeatHistory.timeline(monitor(false, true, null, null), rows, T0,
                T0 + 3 * HOUR, T0 + 3 * HOUR, Set.of()));
        assertThat(it).extracting(x -> x.get("run_id")).containsExactly("r1");
        assertThat(it).extracting(x -> x.get("outcome")).containsExactly("on_time");
    }

    @Test
    void outcomeCodesArePermanent() {
        assertThat(HeartbeatEvaluator.OUTCOMES).contains("on_time", "late", "missed", "failed", "running", "pending");
    }
}
