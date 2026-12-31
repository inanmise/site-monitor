package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.service.dbquery.DbQuerySchedule;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Nabız izlemenin karar hesabı (saf, 2026-11-26). Girdi YALNIZ veritabanı kolonları + veritabanı saati + takvim: hiçbir pod
 * belleği karar vermez — yeni lider ilk turda aynı kararı yeniden hesaplar.
 *
 * <ul>
 *   <li>{@code LATE} = vade var ∧ {@code now > son an} ∧ ¬{@link #withinAllowedRun izinli uzun çalışma} — son andan ÖNCE
 *       başlamış, azami süresi dolmamış bir çalışma sürerken geç sayılmaz. Alım yolu ({@link #answer}) gelen sonucun geç olup
 *       olmadığına AYNI kuralla karar verir (inceleme 2026-12-03: sonuç başlangıç + azami süre içinde geldiyse geç değil).</li>
 *   <li>{@code OVERRUN} = çalışma açık ({@code last_start > last_terminal}) ∧ azami süre tanımlı ∧ {@code now > başlangıç +
 *       azami süre}.</li>
 *   <li>{@code FAIL} = {@code last_fail > coalesce(last_success, 0)}.</li>
 * </ul>
 *
 * Durum (öncelik sırasıyla, {@link #STATES}): PAUSED, NO_KEY (etkin ama anahtar üretilmemiş — sinyal gönderemez, alarm
 * üretilmez), FAILED, OVERRUN, LATE, RUNNING, WAITING (henüz hiç sonuç sinyali yok ve geç değil), UP.
 */
public final class HeartbeatEvaluator {

    /** Durum kodları — kalıcı (ön yüz {@code hbm.state.*}, kapı {@code hbmServerContract.test.js}). */
    public static final List<String> STATES =
            List.of("PAUSED", "NO_KEY", "FAILED", "OVERRUN", "LATE", "RUNNING", "WAITING", "UP");
    /** Sinyal / olay türleri — kalıcı ({@code hbm.signal.*}). */
    public static final List<String> SIGNALS = List.of("SUCCESS", "FAIL", "START", "MISSED", "OVERRUN");
    /** Zaman çizelgesi sonuçları — kalıcı ({@code hbm.outcome.*}). */
    public static final List<String> OUTCOMES = List.of("on_time", "late", "missed", "failed", "running", "pending");
    /** Sorun kodları (alarm türlerinin kısaltması). */
    public static final String PROBLEM_LATE = "LATE", PROBLEM_FAIL = "FAIL", PROBLEM_OVERRUN = "OVERRUN";

    public static final String STATE_PAUSED = "PAUSED", STATE_NO_KEY = "NO_KEY", STATE_FAILED = "FAILED",
            STATE_OVERRUN = "OVERRUN", STATE_LATE = "LATE", STATE_RUNNING = "RUNNING", STATE_WAITING = "WAITING",
            STATE_UP = "UP";

    private HeartbeatEvaluator() {}

    /**
     * Kararın girdisi (izlemenin canlı kolonları). Kayıttan {@link #of(HeartbeatMonitor)} ile kurulur; testler doğrudan
     * kurabilir.
     */
    public record Row(long id, boolean active, boolean hasKey, int graceSeconds, Integer maxRuntimeSeconds, long armedMs,
                      Long lastTerminalMs, Long lastSuccessMs, Long lastFailMs, Long lastStartMs,
                      DbQuerySchedule.Spec spec) {}

    /**
     * Karar: {@code dueMs} / {@code deadlineMs} şu anki çapadan; {@code lateSinceMs} = gecikmenin başladığı an (son an);
     * {@code lateBySeconds} = son andan bu yana geçen süre (geç değilse 0).
     */
    public record Verdict(String state, List<String> problems, Long dueMs, Long deadlineMs, boolean late, boolean fail,
                          boolean overrun, boolean runOpen, int missedPeriods, boolean expectation, Long lateSinceMs,
                          long lateBySeconds, Long overrunSinceMs) {
        public boolean hasProblem() {
            return !problems.isEmpty();
        }
    }

    public static Row of(HeartbeatMonitor m) {
        int grace = m.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : m.getGraceSeconds();
        long armed = m.getArmedMs() == null ? 0L : m.getArmedMs();
        return new Row(m.getId() == null ? 0L : m.getId(), Boolean.TRUE.equals(m.getActive()), m.getKeyHash() != null, grace,
                m.getMaxRuntimeSeconds(), armed, m.getLastTerminalMs(), m.getLastSuccessMs(), m.getLastFailMs(),
                m.getLastStartMs(), HeartbeatSchedule.specOf(m));
    }

    public static boolean runOpen(Long lastStartMs, Long lastTerminalMs) {
        return lastStartMs != null && (lastTerminalMs == null || lastStartMs > lastTerminalMs);
    }

    public static Verdict evaluate(Row r, long nowMs, Set<LocalDate> holidays) {
        long anchor = HeartbeatSchedule.anchor(r.lastTerminalMs(), r.armedMs());
        Long due = r.active() ? HeartbeatSchedule.dueMs(r.spec(), anchor, r.graceSeconds(), holidays) : null;
        Long deadline = HeartbeatSchedule.deadlineMs(due, r.graceSeconds());
        boolean open = runOpen(r.lastStartMs(), r.lastTerminalMs());
        Long maxMs = r.maxRuntimeSeconds() == null || r.maxRuntimeSeconds() <= 0 ? null : r.maxRuntimeSeconds() * 1000L;
        boolean withinRun = withinAllowedRun(r.lastStartMs(), r.lastTerminalMs(), r.maxRuntimeSeconds(), deadline, nowMs);
        boolean late = r.active() && deadline != null && nowMs > deadline && !withinRun;
        boolean overrun = r.active() && open && maxMs != null && nowMs > r.lastStartMs() + maxMs;
        boolean fail = r.active() && r.lastFailMs() != null
                && r.lastFailMs() > (r.lastSuccessMs() == null ? 0L : r.lastSuccessMs());
        int missed = late ? HeartbeatSchedule.missedPeriods(r.spec(), due, r.graceSeconds(), nowMs, holidays) : 0;
        boolean expect = r.active() && HeartbeatSchedule.expectation(r.spec(), nowMs, holidays);

        List<String> problems = new ArrayList<>(3);
        if (r.active() && r.hasKey()) {
            if (late) problems.add(PROBLEM_LATE);
            if (fail) problems.add(PROBLEM_FAIL);
            if (overrun) problems.add(PROBLEM_OVERRUN);
        }
        String state;
        if (!r.active()) state = STATE_PAUSED;
        else if (!r.hasKey()) state = STATE_NO_KEY;
        else if (fail) state = STATE_FAILED;
        else if (overrun) state = STATE_OVERRUN;
        else if (late) state = STATE_LATE;
        else if (open) state = STATE_RUNNING;
        else if (r.lastTerminalMs() == null) state = STATE_WAITING;
        else state = STATE_UP;
        long lateBy = late ? Math.max(0L, (nowMs - deadline) / 1000L) : 0L;
        Long overrunSince = overrun ? r.lastStartMs() + maxMs : null;
        return new Verdict(state, List.copyOf(problems), due, deadline, late, fail, overrun, open, missed, expect,
                late ? deadline : null, lateBy, overrunSince);
    }

    /**
     * İzinli uzun çalışma — değerlendirmenin (LATE) ve alım yolunun (gelen sonuç geç mi) TEK kuralı. Bir çalışma:
     * <ul>
     *   <li>başlangıcı var ve bu dönemin çalışması (önceki sonuçtan SONRA başladı),</li>
     *   <li>son andan ÖNCE (ya da tam son anda) başladı — son andan sonra başlayan çalışma zaten geç başlamıştır,</li>
     *   <li>azami süre tanımlı ve {@code atMs ≤ başlangıç + azami süre}.</li>
     * </ul>
     * Son an yoksa (bozuk tanım) yalnız azami süre bakılır.
     */
    public static boolean withinAllowedRun(Long startMs, Long prevTerminalMs, Integer maxRuntimeSeconds, Long deadlineMs,
                                           long atMs) {
        if (startMs == null || maxRuntimeSeconds == null || maxRuntimeSeconds <= 0) return false;
        if (prevTerminalMs != null && startMs <= prevTerminalMs) return false;
        if (deadlineMs != null && startMs > deadlineMs) return false;
        return atMs <= startMs + maxRuntimeSeconds * 1000L;
    }

    /**
     * "Çok kısa bitti" kuralı (2026-12-25, varsayılan KAPALI): en kısa süre tanımlı (&gt; 0) VE süre BİLİNİYOR (eşleşen
     * START) VE süre en kısa süreden KISA. Sınırda (süre = en kısa süre) kısa değildir. Süre bilinmiyorsa (START gelmedi)
     * asla kısa sayılmaz — başarı normal başarıdır.
     */
    public static boolean shortRun(Integer minRuntimeSeconds, Long durationMs) {
        if (minRuntimeSeconds == null || minRuntimeSeconds <= 0 || durationMs == null || durationMs < 0) return false;
        return durationMs < minRuntimeSeconds * 1000L;
    }

    /**
     * Gelen sonuç sinyalinin cevapladığı beklenen an ve gecikmesi (alım yolu): sinyalden ÖNCEKİ çapanın vadesi;
     * {@code late} = sinyal son andan sonra geldi ve izinli uzun çalışmanın sonucu DEĞİL ({@link #withinAllowedRun} —
     * {@code runStartMs} = eşlenen START anı). Vade yoksa (bozuk tanım) {@code expected} null, geç değil.
     */
    public record Answer(Long expectedMs, boolean late) {}

    public static Answer answer(Row before, long signalMs, Long runStartMs, Set<LocalDate> holidays) {
        long anchor = HeartbeatSchedule.anchor(before.lastTerminalMs(), before.armedMs());
        Long due = HeartbeatSchedule.dueMs(before.spec(), anchor, before.graceSeconds(), holidays);
        Long deadline = HeartbeatSchedule.deadlineMs(due, before.graceSeconds());
        boolean late = deadline != null && signalMs > deadline
                && !withinAllowedRun(runStartMs, before.lastTerminalMs(), before.maxRuntimeSeconds(), deadline, signalMs);
        return new Answer(due, late);
    }

    /** Eşlenen başlangıç bilinmeden (yalnız son an) — {@link #answer(Row, long, Long, Set)} {@code runStartMs = null}. */
    public static Answer answer(Row before, long signalMs, Set<LocalDate> holidays) {
        return answer(before, signalMs, null, holidays);
    }
}
