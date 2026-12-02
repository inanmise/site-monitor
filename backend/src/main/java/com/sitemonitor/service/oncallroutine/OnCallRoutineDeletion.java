package com.sitemonitor.service.oncallroutine;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Nöbet rutini yumuşak silme kuralları (2026-12-02) — saf, sınırlı. Bir takımın rutini silinince takım satırına
 * {@code deleted_at} yazılır; geri getirilince (ya da sıfırdan başlanınca) silinme günü ile geri getirme gününden önceki
 * gün arası KAPANMIŞ ARALIK olarak {@code deleted_ranges} JSON'una eklenir. Silinen gün = kapanmış aralıklardan birinde
 * ya da (rutin şu an silinmişse) silinme gününden sonra. Silinen günler kapanışta MISSED / INCOMPLETE yapılmaz,
 * istatistikte beklenen sayılmaz, yazmaya kapalıdır. Aynı gün silip geri getirmek aralık bırakmaz (o gün çalışılır).
 */
public final class OnCallRoutineDeletion {

    /** Saklanan en çok kapanmış aralık — dolunca en eski düşer. */
    public static final int MAX_RANGES = 100;
    /** Okunan JSON'un en çok uzunluğu (bozuk / şişmiş değer okunmaz). */
    static final int MAX_JSON_CHARS = 8_000;

    private OnCallRoutineDeletion() {
    }

    /** Kapanmış silinme aralığı (İstanbul günü, uçlar dahil). */
    public record Range(LocalDate from, LocalDate to) {
        public boolean contains(LocalDate d) {
            return d != null && !d.isBefore(from) && !d.isAfter(to);
        }
    }

    /** Saklanan aralıkları okur — bozuk girdi atlanır, sırası korunur, en çok {@link #MAX_RANGES}. Asla atmaz. */
    public static List<Range> parse(String json) {
        if (json == null || json.isBlank() || json.length() > MAX_JSON_CHARS) return List.of();
        Object o;
        try {
            o = OnCallRoutineWire.JSON.readValue(json, Object.class);
        } catch (RuntimeException e) {
            return List.of();
        }
        if (!(o instanceof List<?> list)) return List.of();
        List<Range> out = new ArrayList<>();
        for (Object e : list) {
            if (out.size() >= MAX_RANGES) break;
            if (!(e instanceof Map<?, ?> m)) continue;
            LocalDate from = day(m.get("from"));
            LocalDate to = day(m.get("to"));
            if (from == null || to == null || to.isBefore(from)) continue;
            out.add(new Range(from, to));
        }
        return List.copyOf(out);
    }

    /**
     * {@code [from, to]} aralığını ekler; {@code to < from} (aynı gün sil + geri getir) → değişmeden döner. En çok
     * {@link #MAX_RANGES} aralık tutulur, taşan en eski düşer.
     */
    public static String append(String json, LocalDate from, LocalDate to) {
        List<Range> current = new ArrayList<>(parse(json));
        if (from == null || to == null || to.isBefore(from)) return current.isEmpty() ? null : write(current);
        current.add(new Range(from, to));
        while (current.size() > MAX_RANGES) current.remove(0);
        return write(current);
    }

    static String write(List<Range> ranges) {
        List<Map<String, String>> out = new ArrayList<>(ranges.size());
        for (Range r : ranges) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("from", r.from().toString());
            m.put("to", r.to().toString());
            out.add(m);
        }
        return OnCallRoutineWire.json(out);
    }

    /**
     * Gün silinmiş dönemde mi: kapanmış bir aralıkta ya da (rutin şu an silinmişse, {@code deletedDay} dolu) silinme
     * gününden sonra / o gün.
     */
    public static boolean inSpan(List<Range> ranges, LocalDate deletedDay, LocalDate d) {
        if (d == null) return false;
        if (deletedDay != null && !d.isBefore(deletedDay)) return true;
        if (ranges == null) return false;
        for (Range r : ranges) if (r.contains(d)) return true;
        return false;
    }

    /** {@code yyyy-MM-ddTHH:mm:ss} (UTC) → an; okunamazsa null. */
    public static Instant stamp(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDateTime.parse(s.trim()).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Saklanan UTC anın İstanbul günü; okunamazsa null. */
    public static LocalDate istanbulDay(String stamp) {
        Instant i = stamp(stamp);
        return i == null ? null : OnCallRoutineCalendar.localDate(i);
    }

    private static LocalDate day(Object v) {
        if (!(v instanceof String s) || s.length() != 10) return null;
        try {
            return LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
