package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.service.dbquery.DbQuerySchedule;
import com.sitemonitor.service.dbquery.DbQuerySchedule.Spec;
import com.sitemonitor.service.dbquery.DbQuerySchedule.Window;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Beklenti hesabı (§2.2): çapa, düz aralık, pencere / tatil / ek tarih, CRON erken toleransı, son an, kaçırılan dönem,
 * beklenti notu, kayıt uyarısı. Tüm saatler Europe/Istanbul (sabit UTC+3, yaz saati yok).
 */
class HeartbeatScheduleTest {

    private static final long MIN = 60_000L, HOUR = 3_600_000L;

    private static long ist(String localDateTime) {
        return LocalDateTime.parse(localDateTime).atZone(DbQuerySchedule.ZONE).toInstant().toEpochMilli();
    }

    private static Spec interval(int seconds) {
        return new Spec("INTERVAL", seconds, null, List.of(), List.of(), false, List.of());
    }

    private static Spec cron(String expr) {
        return new Spec("CRON", 86_400, expr, List.of(), List.of(), false, List.of());
    }

    @Test
    void anchor_isMaxOfTerminalAndArmed() {
        assertThat(HeartbeatSchedule.anchor(null, 1000L)).isEqualTo(1000L);
        assertThat(HeartbeatSchedule.anchor(500L, 1000L)).isEqualTo(1000L);
        assertThat(HeartbeatSchedule.anchor(2000L, 1000L)).isEqualTo(2000L);
    }

    @Test
    void plainInterval_isArithmetic() {
        long a = ist("2026-12-01T10:00:00");
        Long due = HeartbeatSchedule.dueMs(interval(3600), a, 300, Set.of());
        assertThat(due).isEqualTo(ist("2026-12-01T11:00:00"));
        assertThat(HeartbeatSchedule.deadlineMs(due, 300)).isEqualTo(ist("2026-12-01T11:05:00"));
        assertThat(HeartbeatSchedule.deadlineMs(null, 300)).isNull();
    }

    @Test
    void window_jobGetsAFullIntervalAfterTheWindowOpens() {
        Spec s = new Spec("INTERVAL", 3600, null, List.of(new Window(List.of(), "09:00", "18:00")), List.of(), false,
                List.of());
        // 17:30 + 1 sa = 18:30 → pencere dışı → ertesi gün 09:00 açılır → bir tam aralık sonra 10:00
        Long due = HeartbeatSchedule.dueMs(s, ist("2026-12-01T17:30:00"), 300, Set.of());
        assertThat(due).isEqualTo(ist("2026-12-02T10:00:00"));
        // pencere içinde: düz hesap
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T12:00:00"), 300, Set.of()))
                .isEqualTo(ist("2026-12-01T13:00:00"));
    }

    @Test
    void holiday_skipped_whenSkipHolidaysOn() {
        Spec s = new Spec("INTERVAL", 3600, null, List.of(), List.of(), true, List.of());
        Set<LocalDate> holidays = Set.of(LocalDate.parse("2026-12-02"));
        Long due = HeartbeatSchedule.dueMs(s, ist("2026-12-01T23:30:00"), 300, holidays);
        // 00:30 tatilde → ilk izinli an 03.12 00:00 → +1 sa
        assertThat(due).isEqualTo(ist("2026-12-03T01:00:00"));
        // tatil atlama kapalıysa tatil yok sayılır
        Spec off = interval(3600);
        assertThat(HeartbeatSchedule.dueMs(off, ist("2026-12-01T23:30:00"), 300, holidays))
                .isEqualTo(ist("2026-12-02T00:30:00"));
    }

    @Test
    void skipDate_isNotExpected() {
        Spec s = new Spec("INTERVAL", 3600, null, List.of(), List.of(), false, List.of("2026-12-02"));
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T23:30:00"), 300, Set.of()))
                .isEqualTo(ist("2026-12-03T01:00:00"));
    }

    @Test
    void blackout_pushesExpectation() {
        Spec s = new Spec("INTERVAL", 3600, null, List.of(), List.of(new Window(List.of(), "01:00", "05:00")), false,
                List.of());
        // 00:30 + 1 sa = 01:30 → yasakta → 05:00 açılır → 06:00
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T00:30:00"), 300, Set.of()))
                .isEqualTo(ist("2026-12-01T06:00:00"));
    }

    @Test
    void cron_earlySignalCountsForTheComingTrigger() {
        Spec s = cron("0 2 * * *");
        // 01:58'de gelen sinyal (2 dk erken, tolerans 5 dk) o günün 02:00 tetiğine sayılır → sonraki vade ertesi gün 02:00
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T01:58:00"), 300, Set.of()))
                .isEqualTo(ist("2026-12-02T02:00:00"));
        // 01:50 (10 dk erken) toleransın dışında → bugünün 02:00'ı hâlâ beklenir
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T01:50:00"), 300, Set.of()))
                .isEqualTo(ist("2026-12-01T02:00:00"));
    }

    @Test
    void cron_earlyToleranceCappedAtTenMinutes() {
        assertThat(HeartbeatSchedule.earlyMs(300)).isEqualTo(300_000L);
        assertThat(HeartbeatSchedule.earlyMs(3600)).isEqualTo(HeartbeatSchedule.CRON_EARLY_MAX_MS);
        assertThat(HeartbeatSchedule.earlyMs(-5)).isZero();
        Spec s = cron("0 2 * * *");
        // tolerans 1 sa ama erken pay en çok 10 dk: 01:45 bugünün tetiğine sayılmaz
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T01:45:00"), 3600, Set.of()))
                .isEqualTo(ist("2026-12-01T02:00:00"));
    }

    @Test
    void cron_holidayTriggerIsNotExpected() {
        Spec s = new Spec("CRON", 86_400, "0 2 * * *", List.of(), List.of(), true, List.of());
        Set<LocalDate> holidays = Set.of(LocalDate.parse("2026-12-02"));
        assertThat(HeartbeatSchedule.dueMs(s, ist("2026-12-01T02:01:00"), 300, holidays))
                .isEqualTo(ist("2026-12-03T02:00:00"));
    }

    @Test
    void brokenDefinition_meansNoExpectation() {
        assertThat(HeartbeatSchedule.dueMs(cron("not a cron"), ist("2026-12-01T10:00:00"), 300, Set.of())).isNull();
        assertThat(HeartbeatSchedule.dueMs(null, 0L, 300, Set.of())).isNull();
        assertThat(HeartbeatSchedule.dueMs(new Spec("INTERVAL", 0, null, List.of(), List.of(), false, List.of()),
                0L, 300, Set.of())).isNull();
    }

    @Test
    void missedPeriods_plainIntervalBoundaries() {
        Spec s = interval(3600);
        long due = ist("2026-12-01T11:00:00");
        int grace = 300;
        assertThat(HeartbeatSchedule.missedPeriods(s, due, grace, due + 5 * MIN, Set.of())).isZero();
        assertThat(HeartbeatSchedule.missedPeriods(s, due, grace, due + 5 * MIN + 1, Set.of())).isEqualTo(1);
        assertThat(HeartbeatSchedule.missedPeriods(s, due, grace, due + HOUR + 5 * MIN, Set.of())).isEqualTo(1);
        assertThat(HeartbeatSchedule.missedPeriods(s, due, grace, due + HOUR + 5 * MIN + 1, Set.of())).isEqualTo(2);
        assertThat(HeartbeatSchedule.missedPeriods(s, due, grace, due + 5000 * HOUR, Set.of()))
                .isEqualTo(HeartbeatSchedule.MAX_MISSED);
        assertThat(HeartbeatSchedule.missedPeriods(s, null, grace, due + 10 * HOUR, Set.of())).isZero();
    }

    @Test
    void missedPeriods_filteredIsBounded() {
        Spec s = cron("* * * * *"); // her dakika
        long due = ist("2026-12-01T00:00:00");
        int n = HeartbeatSchedule.missedPeriods(s, due, 60, due + 30L * 86_400_000L, Set.of());
        assertThat(n).isEqualTo(HeartbeatSchedule.MAX_MISSED_FILTERED);
        assertThat(HeartbeatSchedule.missedPeriods(s, due, 60, due + 5 * MIN, Set.of())).isBetween(3, 5);
    }

    @Test
    void expectation_falseOutsideWindow() {
        Spec s = new Spec("INTERVAL", 3600, null, List.of(new Window(List.of(), "09:00", "18:00")), List.of(), false,
                List.of());
        assertThat(HeartbeatSchedule.expectation(s, ist("2026-12-01T12:00:00"), Set.of())).isTrue();
        assertThat(HeartbeatSchedule.expectation(s, ist("2026-12-01T20:00:00"), Set.of())).isFalse();
        assertThat(HeartbeatSchedule.expectation(interval(3600), ist("2026-12-01T20:00:00"), Set.of())).isTrue();
        assertThat(HeartbeatSchedule.expectation(null, 0L, Set.of())).isFalse();
    }

    @Test
    void warnings_windowShorterThanIntervalPlusGrace() {
        Spec shortWin = new Spec("INTERVAL", 3600, null, List.of(new Window(List.of(), "09:00", "10:00")), List.of(),
                false, List.of());
        assertThat(HeartbeatSchedule.warnings(shortWin, 300)).containsExactly(HeartbeatSchedule.WARN_WINDOW_SHORT);
        assertThat(HeartbeatSchedule.warnings(shortWin, 0)).isEmpty();
        Spec longWin = new Spec("INTERVAL", 3600, null, List.of(new Window(List.of(), "09:00", "18:00")), List.of(),
                false, List.of());
        assertThat(HeartbeatSchedule.warnings(longWin, 300)).isEmpty();
        Spec overnight = new Spec("INTERVAL", 3600, null, List.of(new Window(List.of(), "23:30", "00:30")), List.of(),
                false, List.of());
        assertThat(HeartbeatSchedule.warnings(overnight, 300)).containsExactly(HeartbeatSchedule.WARN_WINDOW_SHORT);
        assertThat(HeartbeatSchedule.warnings(cron("0 2 * * *"), 300)).isEmpty();
        assertThat(HeartbeatSchedule.warnings(interval(3600), 300)).isEmpty();
    }

    @Test
    void deadlines_followDues() {
        assertThat(HeartbeatSchedule.deadlines(List.of(1000L, 5000L), 2)).containsExactly(3000L, 7000L);
        assertThat(HeartbeatSchedule.deadlines(null, 2)).isEmpty();
    }

    @Test
    void specOf_defaultsMissingInterval() {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setIntervalSeconds(null);
        Spec s = HeartbeatSchedule.specOf(m);
        assertThat(s.intervalSeconds()).isEqualTo(3600);
        assertThat(HeartbeatSchedule.specOf(null)).isNull();
        m.setIntervalSeconds(600);
        assertThat(HeartbeatSchedule.specOf(m).intervalSeconds()).isEqualTo(600);
    }
}
