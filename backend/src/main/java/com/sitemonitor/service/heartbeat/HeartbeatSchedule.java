package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.PlannedSchedule;
import com.sitemonitor.service.ScriptedSchedule;
import com.sitemonitor.service.dbquery.DbQuerySchedule;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Nabız izlemenin beklenti hesabı (saf, Europe/Istanbul — {@link DbQuerySchedule} üstüne, 2026-11-26).
 *
 * <ul>
 *   <li><b>Çapa</b> {@code A = max(last_terminal_ms, armed_ms)}: SUCCESS ya da FAIL (sonuç) çapayı ilerletir — başarısız bir
 *       çalışma aynı dönem için ayrıca LATE üretmez. Başlatma / devam ettirme {@code armed_ms}'i şimdiye taşır (duraklatılan
 *       süre sayılmaz).</li>
 *   <li><b>INTERVAL</b>: {@code c = A + aralık}; izinliyse vade {@code c}; değilse ilk izinli an {@code w}'den bir TAM aralık
 *       sonrası ({@link DbQuerySchedule#nextAfter} = {@code w + aralık}'tan itibaren ilk izinli an). Pencere açıldıktan,
 *       tatil ya da yasak bittikten sonra iş bir tam aralık alır.</li>
 *   <li><b>CRON</b>: {@code vade = nextAfter(A + erken)}, {@code erken = min(tolerans, 10 dk)} — bir tetikten en çok
 *       {@code erken} önce gelen sinyal o tetiğe sayılır (iş makinesinin saat kayması). Yasak / tatil / ek tarihteki tetik
 *       beklenmez.</li>
 *   <li><b>Son an</b> {@code D = vade + tolerans}. Pencere dışına düşen son an yine geçerlidir (beklenen çalışma gelmedi).</li>
 * </ul>
 *
 * <p>Hiçbir döngü sınırsız değildir: kaçırılan dönem sayımı düz aralıkta aritmetiktir ({@link #MAX_MISSED}), süzgeçli /
 * cron tanımda en çok {@link #MAX_MISSED_FILTERED} adım; {@link DbQuerySchedule}'ün kendi ufku ({@code HORIZON_DAYS}) ve adım
 * tavanı geçerlidir. Tanım bozuksa (geçersiz cron, pencere) vade null — "beklenti yok" (LATE üretmez; kayıt doğrulaması
 * bozuk tanımı zaten reddeder).
 */
public final class HeartbeatSchedule {

    /** CRON erken toleransının üst sınırı (ms). */
    public static final long CRON_EARLY_MAX_MS = 600_000L;
    /** Kaçırılan dönem sayısının üst sınırı (düz aralık, aritmetik). */
    public static final int MAX_MISSED = 1000;
    /** Süzgeçli / cron tanımda kaçırılan dönemi sayarken en çok adım (her adım bir {@code nextAfter}). */
    public static final int MAX_MISSED_FILTERED = 100;
    /** Kayıt uyarısı: izinli pencere aralık + toleranstan kısa (bloklamaz). */
    public static final String WARN_WINDOW_SHORT = "HB_WINDOW_SHORTER_THAN_INTERVAL";

    private HeartbeatSchedule() {}

    /** Saklı tanım (gevşek okuma — {@link ScriptedSchedule#specOf}); aralık yoksa varsayılan 1 sa. */
    public static DbQuerySchedule.Spec specOf(PlannedSchedule m) {
        if (m == null) return null;
        DbQuerySchedule.Spec s = ScriptedSchedule.specOf(m);
        if (s.intervalSeconds() == null || s.intervalSeconds() <= 0)
            return new DbQuerySchedule.Spec(s.mode(), ScriptedSchedule.Kind.HEARTBEAT.defaultIntervalSeconds, s.cron(),
                    s.windows(), s.blackouts(), s.skipHolidays(), s.skipDates());
        return s;
    }

    /** Çapa: son sonuç sinyali ile kurulma anının büyüğü. */
    public static long anchor(Long lastTerminalMs, long armedMs) {
        return lastTerminalMs == null ? armedMs : Math.max(lastTerminalMs, armedMs);
    }

    private static boolean cron(DbQuerySchedule.Spec spec) {
        return spec != null && DbQuerySchedule.MODE_CRON.equalsIgnoreCase(String.valueOf(spec.mode()).trim());
    }

    /** CRON erken toleransı (ms): {@code min(tolerans, 10 dk)}, ≥ 0. */
    public static long earlyMs(int graceSeconds) {
        return Math.max(0L, Math.min(graceSeconds * 1000L, CRON_EARLY_MAX_MS));
    }

    /**
     * Çapadan sonraki beklenen an (epoch ms); tanım bozuksa ya da ufukta beklenen an yoksa null.
     *
     * @param graceSeconds yalnız CRON erken toleransı için
     */
    public static Long dueMs(DbQuerySchedule.Spec spec, long anchorMs, int graceSeconds, Set<LocalDate> holidays) {
        if (spec == null) return null;
        try {
            if (cron(spec)) {
                Instant t = DbQuerySchedule.nextAfter(spec, Instant.ofEpochMilli(anchorMs + earlyMs(graceSeconds)), holidays);
                return t == null ? null : t.toEpochMilli();
            }
            Integer iv = spec.intervalSeconds();
            if (iv == null || iv <= 0) return null;
            long c = anchorMs + iv * 1000L;
            if (!DbQuerySchedule.hasPlan(spec)) return c;          // düz aralık: süzgeç yok, hesap aritmetik
            Instant ci = Instant.ofEpochMilli(c);
            if (DbQuerySchedule.allowedAt(spec, ci, holidays)) return c;
            Instant w = DbQuerySchedule.firstDue(spec, ci, holidays);   // INTERVAL: c'den itibaren ilk izinli an
            if (w == null) return null;
            Instant d = DbQuerySchedule.nextAfter(spec, w, holidays);   // w + aralık'tan itibaren ilk izinli an
            return d == null ? null : d.toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Son an = vade + tolerans; vade null → null. */
    public static Long deadlineMs(Long dueMs, int graceSeconds) {
        return dueMs == null ? null : dueMs + Math.max(0, graceSeconds) * 1000L;
    }

    /** Bir beklenen andan sonraki beklenen an (zaman çizelgesi / sayım için). */
    static Long nextExpected(DbQuerySchedule.Spec spec, long fromMs, Set<LocalDate> holidays) {
        try {
            if (!cron(spec) && !DbQuerySchedule.hasPlan(spec)) {
                Integer iv = spec.intervalSeconds();
                return iv == null || iv <= 0 ? null : fromMs + iv * 1000L;
            }
            Instant t = DbQuerySchedule.nextAfter(spec, Instant.ofEpochMilli(fromMs), holidays);
            return t == null ? null : t.toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Vadeden şimdiye dek son anı GEÇMİŞ beklenen an sayısı (0 = gecikme yok). Düz aralıkta aritmetik ve
     * {@link #MAX_MISSED} ile sınırlı; süzgeçli / cron tanımda en çok {@link #MAX_MISSED_FILTERED} adım (alt sınır).
     */
    public static int missedPeriods(DbQuerySchedule.Spec spec, Long dueMs, int graceSeconds, long nowMs,
                                    Set<LocalDate> holidays) {
        if (spec == null || dueMs == null) return 0;
        long grace = Math.max(0, graceSeconds) * 1000L;
        if (nowMs <= dueMs + grace) return 0;
        if (!cron(spec) && !DbQuerySchedule.hasPlan(spec)) {
            Integer iv = spec.intervalSeconds();
            if (iv == null || iv <= 0) return 1;
            long n = 1 + (nowMs - grace - dueMs - 1) / (iv * 1000L);
            return (int) Math.min(MAX_MISSED, Math.max(1, n));
        }
        int count = 0;
        Long t = dueMs;
        while (t != null && t + grace < nowMs && count < MAX_MISSED_FILTERED) {
            count++;
            Long next = nextExpected(spec, t, holidays);
            if (next == null || next <= t) break;
            t = next;
        }
        return Math.max(1, count);
    }

    /** Şu an sinyal BEKLENİYOR mu (pencere dışında / tatilde false) — yalnız arayüz notu. */
    public static boolean expectation(DbQuerySchedule.Spec spec, long nowMs, Set<LocalDate> holidays) {
        if (spec == null) return false;
        if (!DbQuerySchedule.hasPlan(spec)) return true;
        try {
            return DbQuerySchedule.allowedAt(spec, Instant.ofEpochMilli(nowMs), holidays);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Kayıt uyarısı (bloklamaz): INTERVAL kipinde bir izinli pencere {@code aralık + tolerans}'tan kısaysa iş pencerede tam
     * bir aralık alamaz — gecikme alarmları beklenebilir. Pencere "HH:mm" ↔ "HH:mm" ("24:00" gün sonu); geceyi aşan pencere
     * ertesi güne taşar.
     */
    public static List<String> warnings(DbQuerySchedule.Spec spec, int graceSeconds) {
        List<String> out = new ArrayList<>();
        if (spec == null || cron(spec) || spec.windows() == null || spec.windows().isEmpty()) return out;
        Integer iv = spec.intervalSeconds();
        if (iv == null || iv <= 0) return out;
        long need = iv + (long) Math.max(0, graceSeconds);
        for (DbQuerySchedule.Window w : spec.windows()) {
            if (w == null) continue;
            Integer from = minutes(w.from()), to = minutes(w.to());
            if (from == null || to == null) continue;
            int len = to > from ? to - from : to + 1440 - from;
            if (len * 60L < need) {
                out.add(WARN_WINDOW_SHORT);
                break;
            }
        }
        return out;
    }

    private static Integer minutes(String hhmm) {
        if (hhmm == null) return null;
        String s = hhmm.trim();
        int colon = s.indexOf(':');
        if (colon < 1 || colon > 2 || s.length() - colon != 3) return null;
        try {
            int h = Integer.parseInt(s.substring(0, colon)), m = Integer.parseInt(s.substring(colon + 1));
            if (h < 0 || h > 24 || m < 0 || m > 59 || (h == 24 && m != 0)) return null;
            return h * 60 + m;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Önizleme için: verilen beklenen anların son anları (aynı sırada). */
    public static List<Long> deadlines(List<Long> dues, int graceSeconds) {
        List<Long> out = new ArrayList<>();
        if (dues != null) for (Long d : dues) out.add(deadlineMs(d, graceSeconds));
        return out;
    }
}
