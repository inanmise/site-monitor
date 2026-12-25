package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Zaman çizelgesi (saf, 2026-11-26): olaylardan BEKLENEN anlar — her sonuç sinyali (SUCCESS / FAIL) ve her MISSED satırı
 * bir yuva; aynı beklenen anı daha sonra bir sonuç cevapladıysa o MISSED yuvası atlanır (geç gelen başarı "late" olur).
 * Canlı son yuva: izlemenin şimdiki vadesi henüz bir MISSED / sonuçla cevaplanmadıysa {@code running} (çalışma açık) ya
 * da {@code pending}. START ve OVERRUN satırı yuva DEĞİLDİR (bir çalışmanın ara hâli). En çok {@link #MAX_ITEMS} yuva
 * (en yeniler kalır → {@code truncated}).
 *
 * <p>Ham satır biçimi ({@code HeartbeatEventRepository.timelineRaw} — sorgu yeniden eskiye okur, çağıran çevirir):
 * {@code [receivedMs, signal, ok, late, expectedAt, durationMs, runId]}, ESKİDEN yeniye.
 *
 * <p>{@code ok} null bir SUCCESS / FAIL satırı (duraklatılmış izlemeye gelen sinyal — yalnız geçmiş) beklenen bir anı
 * cevaplamaz: yuva DEĞİLDİR (sayılan sonuç kuralı {@code HeartbeatEvent.COUNTED_JPQL} ile aynı; inceleme 2026-12-25 —
 * önceden "zamanında" ya da "başarısız" yuvası olarak çiziliyordu).
 */
public final class HeartbeatHistory {

    public static final int MAX_ITEMS = 500;
    /** Okunan ham satır tavanı (bir çağrı). */
    public static final int MAX_ROWS = 5000;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private HeartbeatHistory() {}

    public static Map<String, Object> timeline(HeartbeatMonitor m, List<Object[]> rows, long fromMs, long toMs, long nowMs,
                                               Set<LocalDate> holidays) {
        int grace = m == null || m.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : m.getGraceSeconds();
        List<Object[]> list = rows == null ? List.of() : rows;
        // Önce bir sonuçla cevaplanmış beklenen anlar (MISSED yuvası bunlarda atlanır)
        Set<String> answered = new HashSet<>();
        for (Object[] r : list) {
            String sig = str(r, 1);
            if (("SUCCESS".equals(sig) || "FAIL".equals(sig)) && bool(r, 2) != null && str(r, 4) != null) {
                answered.add(str(r, 4));
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> missedSeen = new HashSet<>();
        for (Object[] r : list) {
            String sig = str(r, 1);
            String expected = str(r, 4);
            String outcome;
            if (("SUCCESS".equals(sig) || "FAIL".equals(sig)) && bool(r, 2) == null) continue;   // duraklatılmışken: yuva değil
            switch (sig == null ? "" : sig) {
                case "SUCCESS" -> outcome = Boolean.TRUE.equals(bool(r, 3)) ? "late" : "on_time";
                case "FAIL" -> outcome = "failed";
                case "MISSED" -> {
                    if (expected != null && (answered.contains(expected) || !missedSeen.add(expected))) continue;
                    outcome = "missed";
                }
                default -> { continue; }
            }
            Map<String, Object> it = new LinkedHashMap<>();
            Long expectedMs = parse(expected);
            it.put("expected_at", expected);
            it.put("deadline_at", expectedMs == null ? null : ISO.format(Instant.ofEpochMilli(expectedMs + grace * 1000L)));
            it.put("outcome", outcome);
            it.put("signal_at", "MISSED".equals(sig) ? null : iso(num(r, 0)));
            it.put("duration_ms", num(r, 5));
            it.put("run_id", str(r, 6));
            items.add(it);
        }
        // Canlı son yuva
        if (m != null && Boolean.TRUE.equals(m.getActive()) && m.getKeyHash() != null) {
            HeartbeatEvaluator.Verdict v = HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(m), nowMs, holidays);
            String dueIso = v.dueMs() == null ? null : ISO.format(Instant.ofEpochMilli(v.dueMs()));
            boolean covered = dueIso != null && (answered.contains(dueIso) || missedSeen.contains(dueIso));
            if (dueIso != null && !covered && v.dueMs() <= toMs + 7L * 86_400_000L) {
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("expected_at", dueIso);
                it.put("deadline_at", v.deadlineMs() == null ? null : ISO.format(Instant.ofEpochMilli(v.deadlineMs())));
                it.put("outcome", v.runOpen() ? "running" : (v.late() ? "missed" : "pending"));
                it.put("signal_at", null);
                it.put("duration_ms", null);
                it.put("run_id", null);
                items.add(it);
            }
        }
        boolean truncated = items.size() > MAX_ITEMS || list.size() >= MAX_ROWS;
        if (items.size() > MAX_ITEMS) items = new ArrayList<>(items.subList(items.size() - MAX_ITEMS, items.size()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", ISO.format(Instant.ofEpochMilli(fromMs)));
        out.put("to", ISO.format(Instant.ofEpochMilli(toMs)));
        out.put("mode", m == null || m.getScheduleMode() == null ? "INTERVAL" : m.getScheduleMode());
        out.put("items", items);
        out.put("truncated", truncated);
        return out;
    }

    private static String str(Object[] r, int i) {
        return r == null || r.length <= i || r[i] == null ? null : r[i].toString();
    }

    private static Long num(Object[] r, int i) {
        return r == null || r.length <= i || !(r[i] instanceof Number n) ? null : n.longValue();
    }

    private static Boolean bool(Object[] r, int i) {
        return r == null || r.length <= i || !(r[i] instanceof Boolean b) ? null : b;
    }

    private static String iso(Long ms) {
        return ms == null ? null : ISO.format(Instant.ofEpochMilli(ms));
    }

    private static Long parse(String iso) {
        if (iso == null) return null;
        try {
            return java.time.LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }
}
