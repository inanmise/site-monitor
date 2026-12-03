package com.sitemonitor.service;

import com.sitemonitor.model.HeartbeatMonitor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Sizin için — bugün" bayat izlemeler kartında nabız (12. tür, 2026-11-26): bayat = alarmla AYNI kural
 * ({@code HeartbeatEvaluator}'ın LATE sorunu). Aralığın katı kuralı uygulanmaz — vade + tolerans dolmadan bayat
 * sayılmaz; FAIL bayatlık değildir (kendi alarmı var); duraklatılmış / anahtarsız izleme bayat değildir.
 */
class TodayHeartbeatStaleTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private static HeartbeatMonitor hb() {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(9L);
        m.setName("Gece yedeği");
        m.setTeamId(3L);
        m.setActive(true);
        m.setIntervalSeconds(3600);
        m.setGraceSeconds(300);
        m.setArmedMs(T0);
        m.setKeyHash("h");
        return m;
    }

    private static Map<String, Object> row(HeartbeatMonitor m, long nowMs) {
        return TodayMonitorInsightsService.heartbeatStaleRow(m, Instant.ofEpochMilli(nowMs), Set.of());
    }

    @Test
    @DisplayName("vade + tolerans içinde bayat değil; son an geçince bayat satırı — gecikme ve beklenen süre dakika olarak")
    void lateOnlyAfterDeadline() {
        HeartbeatMonitor m = hb();
        m.setLastTerminalMs(T0);
        m.setLastSuccessMs(T0);
        assertThat(row(m, T0 + 64 * MIN)).isNull();   // vade 60 dk + tolerans 5 dk: henüz değil

        Map<String, Object> r = row(m, T0 + 95 * MIN);
        assertThat(r).isNotNull();
        assertThat(r).containsEntry("monitor_id", 9L).containsEntry("team_id", 3L).containsEntry("never", false)
                .containsEntry("interval_sec", 3600).containsEntry("expected_min", 65L).containsEntry("late_by_min", 30L)
                .containsEntry("age_min", 95L);
        assertThat(r.get("last_check")).isNotNull();
    }

    @Test
    @DisplayName("hiç sinyal gelmemiş izleme kurulma anından itibaren sayılır (never = true)")
    void neverSignalledCountsFromArming() {
        Map<String, Object> r = row(hb(), T0 + 120 * MIN);
        assertThat(r).isNotNull();
        assertThat(r).containsEntry("never", true).containsEntry("age_min", 120L);
        assertThat(r.get("last_check")).isNull();
    }

    @Test
    @DisplayName("FAIL, duraklatılmış ve anahtarsız izleme bayat sayılmaz")
    void failPausedAndNoKeyAreNotStale() {
        HeartbeatMonitor failed = hb();
        failed.setLastTerminalMs(T0 + 50 * MIN);
        failed.setLastFailMs(T0 + 50 * MIN);
        assertThat(row(failed, T0 + 60 * MIN)).isNull();

        HeartbeatMonitor paused = hb();
        paused.setActive(false);
        assertThat(row(paused, T0 + 600 * MIN)).isNull();

        HeartbeatMonitor noKey = hb();
        noKey.setKeyHash(null);
        assertThat(row(noKey, T0 + 600 * MIN)).isNull();

        assertThat(TodayMonitorInsightsService.heartbeatStaleRow(null, Instant.ofEpochMilli(T0), Set.of())).isNull();
    }
}
