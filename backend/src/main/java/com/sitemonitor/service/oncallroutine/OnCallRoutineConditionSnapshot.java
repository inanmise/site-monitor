package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Section;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Task;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Gün satırının koşul anlık görüntüsü (2026-12-24, N-A) — SAF. {@code oncall_routine_days.conditions_json} =
 * {@code {"AFTER_HOLIDAY":"Y","MAINTENANCE_DAY":"N"}}: o günün koşul kararları. Görüntüdeki değer canlı okumanın önüne geçer,
 * böylece tatil takvimi / alarm / bakım sonradan değişse de günün sayfası, kapanışı ve istatistiği aynı kalır.
 *
 * <p>Yazma kuralı: gün maddeleşirken yalnız KESİN geçmiş kararlar yazılır ({@code AFTER_*} için Y / N; gün sürerken
 * {@code MAINTENANCE_DAY} için yalnız Y — gün içinde bakım hâlâ eklenebilir). Gün kapanırken kullanılan her koşul (U dahil)
 * kesinleşir. Var olan değer korunur (ilk karar kalıcı).
 */
final class OnCallRoutineConditionSnapshot {

    private OnCallRoutineConditionSnapshot() {}

    /** Sütun tavanı ({@code VARCHAR(500)}); 4 koşul × ~25 karakter sığar. */
    static final int MAX_JSON = 500;

    /** Görüntüyü okur — bilinmeyen koşul / değer atlanır, bozuk JSON boş harita. */
    static Map<String, String> parse(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.isBlank() || json.length() > MAX_JSON) return out;
        try {
            Map<?, ?> m = OnCallRoutineWire.JSON.readValue(json, Map.class);
            for (String c : OnCallRoutineCodes.CONDITIONS) {
                Object v = m.get(c);
                if (v instanceof String s && validState(s)) out.put(c, s);
            }
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
        return out;
    }

    /** Haritayı koşul sırasıyla yazar; boşsa null. */
    static String write(Map<String, String> m) {
        if (m == null || m.isEmpty()) return null;
        Map<String, String> ordered = new LinkedHashMap<>();
        for (String c : OnCallRoutineCodes.CONDITIONS) {
            String v = m.get(c);
            if (v != null && validState(v)) ordered.put(c, v);
        }
        if (ordered.isEmpty()) return null;
        String s = OnCallRoutineWire.JSON.writeValueAsString(ordered);
        return s.length() > MAX_JSON ? null : s;
    }

    static boolean validState(String s) {
        return OnCallRoutineCodes.COND_YES.equals(s) || OnCallRoutineCodes.COND_NO.equals(s)
                || OnCallRoutineCodes.COND_UNKNOWN.equals(s);
    }

    /** Şablonun ETKİN günlük görevlerinde kullanılan koşullar (koşul sırasıyla). */
    static Set<String> usedConditions(Template tpl) {
        Set<String> used = new LinkedHashSet<>();
        if (tpl == null) return used;
        Set<String> found = new LinkedHashSet<>();
        for (Section sec : tpl.sections()) {
            for (Task k : sec.tasks()) {
                if (k.active() && k.condition() != null && "DAILY".equals(k.frequency())) {
                    found.add(k.condition());
                }
            }
        }
        for (String c : OnCallRoutineCodes.CONDITIONS) if (found.contains(c)) used.add(c);
        return used;
    }

    /**
     * Görüntü öncelikli koşul girdisi: {@code day} gününde görüntüde değer varsa o, yoksa canlı kaynak. Başka gün sorulursa
     * canlı kaynak (görüntü yalnız kendi gününe aittir).
     */
    static OnCallRoutinePlan.Facts overlay(OnCallRoutinePlan.Facts live, Map<String, String> snap, LocalDate day) {
        OnCallRoutinePlan.Facts base = live == null ? OnCallRoutinePlan.Facts.UNKNOWN : live;
        if (snap == null || snap.isEmpty() || day == null) return base;
        return (cond, d) -> {
            if (day.equals(d)) {
                String v = snap.get(cond);
                if (v != null) return v;
            }
            return base.state(cond, d);
        };
    }

    /**
     * Var olan görüntüye eklenecek kararlar. Gün sürüyor ({@code dayEnded} false): {@code AFTER_*} Y / N, {@code MAINTENANCE_DAY}
     * yalnız Y. Gün bitti ama kapanmıyor ({@code dayEnded} true, {@code finalize} false): her koşulda Y / N (okunamayan
     * yazılmaz — geçici hata kalıcı olmasın). {@code finalize} true (kapanış / tamamlama): kullanılan her koşul, U dahil. Var
     * olan değerler korunur; değişiklik yoksa giriş haritasının kopyası döner.
     */
    static Map<String, String> merge(Map<String, String> existing, OnCallRoutinePlan.Facts live, Set<String> used,
                                     LocalDate day, boolean dayEnded, boolean finalize) {
        Map<String, String> out = new LinkedHashMap<>(existing == null ? Map.of() : existing);
        if (used == null || used.isEmpty() || day == null) return out;
        for (String c : used) {
            if (out.containsKey(c)) continue;
            String st = OnCallRoutinePlan.conditionState(live, c, day);
            if (finalize) {
                out.put(c, st);
            } else if (OnCallRoutineCodes.COND_MAINTENANCE_DAY.equals(c) && !dayEnded) {
                if (OnCallRoutineCodes.COND_YES.equals(st)) out.put(c, st);
            } else if (!OnCallRoutineCodes.COND_UNKNOWN.equals(st)) {
                out.put(c, st);
            }
        }
        return out;
    }
}
