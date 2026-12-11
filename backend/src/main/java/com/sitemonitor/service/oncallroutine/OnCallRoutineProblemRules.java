package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.oncallroutine.OnCallRoutineSettings.Recurring;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSettings.Sla;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sorun yönetimi kuralları (2026-12-11, paket B) — SAF: çözüm süresi (SLA) durumu ve tekrarlayan sorun eşiği. Ekran, iş ve
 * testler aynı kuralı buradan okur.
 *
 * <ul>
 *   <li><b>Çözüm süresi</b> açılıştan sayılır; sorun yeniden açılmışsa son yeniden açılıştan baştan sayılır (eski süre o
 *       sorun çözüldüğünde kapanmış sayılır — yeniden açılış yeni bir çözüm işidir). Çözülen sorun için süre durur (durum
 *       yok). Durum {@code ok} (süre dolmadı) → {@code overdue} (süre doldu, sorumluya push) → {@code escalated} (iki katı
 *       doldu, yöneticiye e-posta + push).</li>
 *   <li><b>Tekrarlayan sorun</b>: aynı görevde (görev kimliği) son {@code days} gün içinde (bugün dahil, sorun günü)
 *       en az {@code count} sorun → işaret. Görevsiz sorunda işaret yok.</li>
 * </ul>
 */
public final class OnCallRoutineProblemRules {

    private OnCallRoutineProblemRules() {}

    public static final String SLA_OK = "ok";
    public static final String SLA_OVERDUE = "overdue";
    public static final String SLA_ESCALATED = "escalated";

    /** Hesaplanmış süre durumu. */
    public record SlaInfo(Instant openedAt, int hours, Instant dueAt, Instant escalateAt, String state) { }

    /** Saklanan UTC damgası ({@code yyyy-MM-ddTHH:mm:ss}, isteğe bağlı {@code Z}) → an; okunamazsa null. */
    public static Instant instantOf(String stored) {
        if (stored == null || stored.isBlank()) return null;
        String s = stored.endsWith("Z") ? stored.substring(0, stored.length() - 1) : stored;
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Açık sorunun süre durumu; ayar kapalı, sorun çözülmüş ya da açılış anı okunamıyorsa null (rozet nötr — bugünkü
     * davranış).
     */
    public static SlaInfo sla(Sla rule, ProblemRow pr, Instant now) {
        if (rule == null || !rule.enabled() || pr == null || now == null) return null;
        if (!OnCallRoutineCodes.PROBLEM_OPEN.equals(pr.status())) return null;
        Instant opened = instantOf(pr.spellStart());
        if (opened == null) return null;
        int hours = rule.hoursFor(pr.severity());
        Instant due = opened.plus(Duration.ofHours(hours));
        Instant esc = opened.plus(Duration.ofHours(2L * hours));
        String state = now.isBefore(due) ? SLA_OK : now.isBefore(esc) ? SLA_OVERDUE : SLA_ESCALATED;
        return new SlaInfo(opened, hours, due, esc, state);
    }

    /** Kart alanı {@code sla}. */
    public static Map<String, Object> slaWire(SlaInfo s) {
        if (s == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", s.state());
        m.put("hours", s.hours());
        m.put("opened_at", OnCallRoutineStore.ts(s.openedAt()) + "Z");
        m.put("due_at", OnCallRoutineStore.ts(s.dueAt()) + "Z");
        m.put("escalate_at", OnCallRoutineStore.ts(s.escalateAt()) + "Z");
        return m;
    }

    /**
     * Bildirim talep anahtarı: {@code <sorun>@<süre başlangıcı epoch sn>} — her yeniden açılış yeni bir süredir (yeni anahtar),
     * aynı süre için iki kez bildirim gitmez.
     */
    public static String slaRef(ProblemRow pr, SlaInfo s) {
        return pr.id() + "@" + s.openedAt().getEpochSecond();
    }

    /** Tekrarlayan sorun penceresinin ilk günü (bugün dahil {@code days} gün). */
    public static LocalDate recurringFrom(LocalDate today, Recurring r) {
        return today.minusDays(Math.max(1, r.days()) - 1L);
    }

    /** İşaret: ayar açık, görevli sorun, sayı eşiğe ulaştı. */
    public static boolean recurring(Recurring r, String taskId, Integer count) {
        return r != null && r.enabled() && taskId != null && !taskId.isBlank() && count != null && count >= r.count();
    }

    /** Kart alanı {@code recurring}. */
    public static Map<String, Object> recurringWire(Recurring r, int count) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", count);
        m.put("days", r.days());
        m.put("threshold", r.count());
        return m;
    }
}
