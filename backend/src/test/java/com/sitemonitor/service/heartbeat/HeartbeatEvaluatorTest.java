package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.service.dbquery.DbQuerySchedule.Spec;
import com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Row;
import com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Karar hesabı: her durum, öncelik, çalışma eşleşmesi, OVERRUN ↔ LATE ayrımı, FAIL, cevaplanan beklenti. */
class HeartbeatEvaluatorTest {

    private static final long MIN = 60_000L, HOUR = 3_600_000L;
    private static final long T0 = 1_800_000_000_000L; // sabit başlangıç (saf hesap — saat dilimi önemsiz, düz aralık)
    private static final Spec HOURLY = new Spec("INTERVAL", 3600, null, List.of(), List.of(), false, List.of());

    private static Row row(boolean active, boolean hasKey, Integer maxRuntime, Long terminal, Long success, Long fail,
                           Long start) {
        return new Row(7L, active, hasKey, 300, maxRuntime, T0, terminal, success, fail, start, HOURLY);
    }

    private static Verdict eval(Row r, long now) {
        return HeartbeatEvaluator.evaluate(r, now, Set.of());
    }

    @Test
    void codeLists_arePermanent() {
        assertThat(HeartbeatEvaluator.STATES)
                .containsExactly("PAUSED", "NO_KEY", "FAILED", "OVERRUN", "LATE", "RUNNING", "WAITING", "UP");
        assertThat(HeartbeatEvaluator.SIGNALS).containsExactly("SUCCESS", "FAIL", "START", "MISSED", "OVERRUN");
        assertThat(HeartbeatEvaluator.OUTCOMES)
                .containsExactly("on_time", "late", "missed", "failed", "running", "pending");
    }

    @Test
    void waiting_thenLateAfterFirstDeadline() {
        Row r = row(true, true, null, null, null, null, null);
        Verdict v = eval(r, T0 + 30 * MIN);
        assertThat(v.state()).isEqualTo("WAITING");
        assertThat(v.problems()).isEmpty();
        assertThat(v.dueMs()).isEqualTo(T0 + HOUR);
        assertThat(v.deadlineMs()).isEqualTo(T0 + HOUR + 5 * MIN);
        Verdict late = eval(r, T0 + HOUR + 5 * MIN + 1000);
        assertThat(late.state()).isEqualTo("LATE");
        assertThat(late.problems()).containsExactly("LATE");
        assertThat(late.lateSinceMs()).isEqualTo(T0 + HOUR + 5 * MIN);
        assertThat(late.lateBySeconds()).isEqualTo(1);
        assertThat(late.missedPeriods()).isEqualTo(1);
    }

    @Test
    void deadlineItselfIsNotLate() {
        Verdict v = eval(row(true, true, null, null, null, null, null), T0 + HOUR + 5 * MIN);
        assertThat(v.late()).isFalse();
    }

    @Test
    void success_movesAnchor_up() {
        long s = T0 + 50 * MIN;
        Verdict v = eval(row(true, true, null, s, s, null, null), T0 + HOUR + 10 * MIN);
        assertThat(v.state()).isEqualTo("UP");
        assertThat(v.dueMs()).isEqualTo(s + HOUR);
        assertThat(v.problems()).isEmpty();
    }

    @Test
    void fail_opensFail_andMovesAnchor_soNoLateForTheSamePeriod() {
        long f = T0 + 50 * MIN;
        Verdict v = eval(row(true, true, null, f, null, f, null), T0 + HOUR + 10 * MIN);
        assertThat(v.state()).isEqualTo("FAILED");
        assertThat(v.problems()).containsExactly("FAIL");
        assertThat(v.late()).isFalse();
        // sonraki başarı FAIL'i kapatır
        long s = T0 + 70 * MIN;
        assertThat(eval(row(true, true, null, s, s, f, null), T0 + 80 * MIN).problems()).isEmpty();
    }

    @Test
    void failAndLate_together_failWinsState() {
        long f = T0 + 50 * MIN;
        Verdict v = eval(row(true, true, null, f, null, f, null), f + HOUR + 6 * MIN);
        assertThat(v.state()).isEqualTo("FAILED");
        assertThat(v.problems()).containsExactly("LATE", "FAIL");
    }

    @Test
    void running_withinMaxRuntime_isNotLate() {
        long start = T0 + 55 * MIN;
        Row r = row(true, true, 1800, null, null, null, start);
        Verdict v = eval(r, T0 + HOUR + 10 * MIN); // son an geçti ama çalışma 30 dk içinde
        assertThat(v.runOpen()).isTrue();
        assertThat(v.late()).isFalse();
        assertThat(v.state()).isEqualTo("RUNNING");
    }

    @Test
    void running_pastMaxRuntime_isOverrunAndLate() {
        long start = T0 + 55 * MIN;
        Row r = row(true, true, 1800, null, null, null, start);
        Verdict v = eval(r, start + 31 * MIN);
        assertThat(v.overrun()).isTrue();
        assertThat(v.overrunSinceMs()).isEqualTo(start + 30 * MIN);
        assertThat(v.state()).isEqualTo("OVERRUN");
        assertThat(v.problems()).containsExactly("LATE", "OVERRUN");
    }

    @Test
    void running_withoutMaxRuntime_isLateNotOverrun() {
        long start = T0 + 55 * MIN;
        Verdict v = eval(row(true, true, null, null, null, null, start), T0 + HOUR + 10 * MIN);
        assertThat(v.overrun()).isFalse();
        assertThat(v.state()).isEqualTo("LATE");
    }

    @Test
    void startBeforeLastTerminal_isNotAnOpenRun() {
        long start = T0 + 10 * MIN, done = T0 + 20 * MIN;
        assertThat(HeartbeatEvaluator.runOpen(start, done)).isFalse();
        assertThat(HeartbeatEvaluator.runOpen(done, start)).isTrue();
        assertThat(HeartbeatEvaluator.runOpen(null, done)).isFalse();
        assertThat(HeartbeatEvaluator.runOpen(start, null)).isTrue();
        assertThat(eval(row(true, true, 60, done, done, null, start), done + 10 * MIN).state()).isEqualTo("UP");
    }

    @Test
    void paused_neverProblem() {
        Verdict v = eval(row(false, true, 60, null, null, T0, T0), T0 + 100 * HOUR);
        assertThat(v.state()).isEqualTo("PAUSED");
        assertThat(v.problems()).isEmpty();
        assertThat(v.dueMs()).isNull();
        assertThat(v.expectation()).isFalse();
    }

    @Test
    void noKey_noAlarmButStateSaysSo() {
        Verdict v = eval(row(true, false, null, null, null, null, null), T0 + 100 * HOUR);
        assertThat(v.state()).isEqualTo("NO_KEY");
        assertThat(v.problems()).isEmpty();
    }

    @Test
    void answer_usesTheAnchorBeforeTheSignal() {
        Row before = row(true, true, null, null, null, null, null);
        assertThat(HeartbeatEvaluator.answer(before, T0 + HOUR + 2 * MIN, Set.of()))
                .isEqualTo(new HeartbeatEvaluator.Answer(T0 + HOUR, false));
        assertThat(HeartbeatEvaluator.answer(before, T0 + HOUR + 6 * MIN, Set.of()))
                .isEqualTo(new HeartbeatEvaluator.Answer(T0 + HOUR, true));
    }

    /**
     * İnceleme 2026-12-03: izinli uzun çalışma — değerlendirme (LATE) ve alım yolu (gelen sonuç geç mi) AYNI yardımcıyı
     * ({@link HeartbeatEvaluator#withinAllowedRun}) okur. Saatlik, tolerans 5 dk: vade T0 + 60, son an T0 + 65 dk.
     * Sütunlar: başlangıç, önceki sonuç, azami süre (sn), an, izinli mi.
     */
    @Test
    void allowedLongRun_oneRuleForEvaluateAndAnswer() {
        Object[][] table = {
                {T0 + 55 * MIN, null, 1800, T0 + 80 * MIN, true},     // son andan önce başladı, 30 dk içinde
                {T0 + 55 * MIN, null, 1800, T0 + 86 * MIN, false},    // azami süre doldu
                {T0 + 65 * MIN, null, 1800, T0 + 80 * MIN, true},     // tam son anda başladı
                {T0 + 66 * MIN, null, 1800, T0 + 80 * MIN, false},    // son andan SONRA başladı → geç başladı
                {null, null, 1800, T0 + 80 * MIN, false},             // başlangıç yok
                {T0 + 55 * MIN, null, null, T0 + 80 * MIN, false},    // azami süre tanımsız
                {T0 + 55 * MIN, null, 0, T0 + 80 * MIN, false},       // azami süre 0
        };
        for (Object[] t : table) {
            Long start = (Long) t[0];
            Long prev = (Long) t[1];
            Integer max = (Integer) t[2];
            long at = (Long) t[3];
            boolean allowed = (Boolean) t[4];
            String row = java.util.Arrays.toString(t);
            long deadline = T0 + 65 * MIN;
            assertThat(HeartbeatEvaluator.withinAllowedRun(start, prev, max, deadline, at)).as(row).isEqualTo(allowed);
            Row r = row(true, true, max, prev, null, null, start);
            Verdict v = eval(r, at);
            assertThat(v.late()).as("değerlendirme " + row).isEqualTo(!allowed);
            assertThat(HeartbeatEvaluator.answer(r, at, start, Set.of()).late()).as("alım " + row).isEqualTo(!allowed);
        }
        // önceki sonuçtan önce başlayan çalışma bu dönemin değil
        assertThat(HeartbeatEvaluator.withinAllowedRun(T0 + 10 * MIN, T0 + 20 * MIN, 1800, T0 + 85 * MIN, T0 + 30 * MIN))
                .isFalse();
        // son an bilinmiyorsa (bozuk tanım) yalnız azami süre
        assertThat(HeartbeatEvaluator.withinAllowedRun(T0, null, 60, null, T0 + 59_000L)).isTrue();
        assertThat(HeartbeatEvaluator.withinAllowedRun(T0, null, 60, null, T0 + 61_000L)).isFalse();
    }

    @Test
    void of_readsMonitorColumns() {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setId(5L);
        m.setActive(true);
        m.setKeyHash("a".repeat(64));
        m.setGraceSeconds(null);
        m.setArmedMs(null);
        Row r = HeartbeatEvaluator.of(m);
        assertThat(r.id()).isEqualTo(5L);
        assertThat(r.hasKey()).isTrue();
        assertThat(r.graceSeconds()).isEqualTo(HeartbeatMonitor.DEFAULT_GRACE_SECONDS);
        assertThat(r.armedMs()).isZero();
        assertThat(r.spec().intervalSeconds()).isEqualTo(HeartbeatMonitor.DEFAULT_INTERVAL_SECONDS);
    }
}
