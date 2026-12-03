package com.sitemonitor.service;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.service.heartbeat.HeartbeatEvaluator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * İzleme Panosu nabız durumu (12. tür, 2026-11-26): durum alarmla AYNI kuraldan ({@link HeartbeatEvaluator}) türetilir.
 * Geç kalma (LATE) zaten alarmdır → "down"; henüz ilk sinyal yok / anahtar yok → "unknown"; nabız ASLA "stale"
 * (gecikmiş) sayılmaz — son olayın yaşı bu türde bir sorun ölçüsü değildir.
 */
class MonitoringOverviewHeartbeatTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private static HeartbeatMonitor hb(boolean hasKey) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(7L);
        m.setName("Gece yedeği");
        m.setActive(true);
        m.setIntervalSeconds(3600);
        m.setGraceSeconds(300);
        m.setArmedMs(T0);
        if (hasKey) m.setKeyHash("h");
        return m;
    }

    private static String status(HeartbeatMonitor m, long nowMs, boolean openAlarm) {
        return MonitoringOverviewService.heartbeatStatus(MonitoringOverviewService.heartbeatVerdict(m, nowMs, Set.of()), openAlarm);
    }

    @Test
    @DisplayName("ilk sinyal beklenirken (WAITING) → bilinmiyor; vade + tolerans geçince LATE → kesinti (down)")
    void waitingThenLate() {
        HeartbeatMonitor m = hb(true);
        assertThat(MonitoringOverviewService.heartbeatVerdict(m, T0 + 30 * MIN, Set.of()).state())
                .isEqualTo(HeartbeatEvaluator.STATE_WAITING);
        assertThat(status(m, T0 + 30 * MIN, false)).isEqualTo("unknown");
        // vade T0 + 60 dk, son an T0 + 65 dk → T0 + 2 sa geç
        assertThat(MonitoringOverviewService.heartbeatVerdict(m, T0 + 120 * MIN, Set.of()).problems())
                .contains(HeartbeatEvaluator.PROBLEM_LATE);
        assertThat(status(m, T0 + 120 * MIN, false)).isEqualTo("down");
    }

    @Test
    @DisplayName("zamanında başarı → up; açık alarm her zaman down; anahtarsız → bilinmiyor; bozuk karar → bilinmiyor")
    void upOpenAlarmNoKeyAndNull() {
        HeartbeatMonitor m = hb(true);
        m.setLastTerminalMs(T0 + 50 * MIN);
        m.setLastSuccessMs(T0 + 50 * MIN);
        assertThat(status(m, T0 + 60 * MIN, false)).isEqualTo("up");
        assertThat(status(m, T0 + 60 * MIN, true)).isEqualTo("down");   // alarm açık (ör. FAIL henüz kapanmadı)

        assertThat(status(hb(false), T0 + 120 * MIN, false)).isEqualTo("unknown");   // NO_KEY: sorun üretmez
        assertThat(MonitoringOverviewService.heartbeatStatus(null, false)).isEqualTo("unknown");
        assertThat(MonitoringOverviewService.heartbeatStatus(null, true)).isEqualTo("down");
    }

    @Test
    @DisplayName("son başarısız sinyal (FAIL) → down; nabız hiçbir durumda 'stale' dönmez")
    void failIsDownAndNeverStale() {
        HeartbeatMonitor m = hb(true);
        m.setLastTerminalMs(T0 + 50 * MIN);
        m.setLastFailMs(T0 + 50 * MIN);
        assertThat(status(m, T0 + 55 * MIN, false)).isEqualTo("down");

        for (String state : HeartbeatEvaluator.STATES) {
            for (List<String> problems : List.of(List.<String>of(), List.of(HeartbeatEvaluator.PROBLEM_LATE))) {
                HeartbeatEvaluator.Verdict v = new HeartbeatEvaluator.Verdict(state, problems, null, null, false, false,
                        false, false, 0, false, null, 0L, null);
                assertThat(MonitoringOverviewService.heartbeatStatus(v, false)).as(state + " " + problems)
                        .isIn("up", "down", "unknown");
            }
        }
    }
}
