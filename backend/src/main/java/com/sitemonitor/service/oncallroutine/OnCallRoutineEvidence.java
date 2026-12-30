package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.SecretMask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * Nöbet rutini görev kanıtı ve tik anı sinyalleri (N-B, 2026-12-25) — SAF yardımcılar.
 *
 * <p><b>Kanıt</b> ({@code oncall_routine_items.evidence_json}): görevin bağlı izlemesi için "Şimdi kontrol et" (ya da
 * otomatik tamamlama) sonucu — {@code monitor_type, monitor_id, monitor_name, checked_at, status (up|down|warn|unknown),
 * summary (maskeli, ≤ 300), by_name, at} + türe göre {@code response_ms, days_left, duration_ms, row_count,
 * row_count_capped, rules_passed, rules_total, check_id} + otomatik ise {@code auto: true}. Veritabanı sorgusunda satır,
 * hücre değeri, kural ölçümü ya da {@code metric_value} ASLA yazılmaz (yalnız durum, süre, satır sayısı, kural özeti).
 *
 * <p><b>Tik anı sinyalleri</b> ({@code signals_json}): görev "yapıldı" işaretlendiği anda görevin {@code signals} anahtarlarının
 * değeri — {@code {"<anahtar>": {"value": n[, "partial": true]} | {"unknown": true} | {"hidden": true}}}. Okunamayan sinyal
 * {@code unknown}'dur, hiçbir zaman 0 değil.
 */
public final class OnCallRoutineEvidence {

    private OnCallRoutineEvidence() {}

    /** Kanıt özeti üst sınırı (karakter). */
    public static final int SUMMARY_MAX = 300;

    /** Kalıcı durum kodları (ön yüz aynı listeyi okur). */
    public static final List<String> STATUSES = List.of("up", "down", "warn", "unknown");

    /** Bilinmeyen / boş durum → {@code unknown}. */
    public static String status(Object raw) {
        String s = raw instanceof String x ? x.trim().toLowerCase(java.util.Locale.ROOT) : null;
        return s != null && STATUSES.contains(s) ? s : "unknown";
    }

    /** Maskeli, tek satır, ≤ {@link #SUMMARY_MAX} özet (null / boş → null). Vekil çiftini bölmez. */
    public static String summary(String raw) {
        if (raw == null) return null;
        String s = raw.length() > 4000 ? raw.substring(0, 4000) : raw;
        s = SecretMask.maskTokens(SecretMask.maskUrlQuery(s));
        StringBuilder b = new StringBuilder(Math.min(s.length(), SUMMARY_MAX + 1));
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                space = b.length() > 0;
                continue;
            }
            if (space) {
                b.append(' ');
                space = false;
            }
            b.append(ch);
            if (b.length() > SUMMARY_MAX + 1) break;
        }
        String out = b.toString().trim();
        if (out.isEmpty()) return null;
        if (out.length() <= SUMMARY_MAX) return out;
        int cut = SUMMARY_MAX - 1;
        if (Character.isHighSurrogate(out.charAt(cut - 1))) cut--;
        return out.substring(0, cut) + "…";
    }

    /** Kanıt JSON'u (null / boş → null). */
    public static String json(Map<String, Object> evidence) {
        if (evidence == null || evidence.isEmpty()) return null;
        return OnCallRoutineWire.json(evidence);
    }

    /** Saklı kanıt (bozuk / boş → boş harita). */
    public static Map<String, Object> read(String json) {
        return OnCallRoutineWire.readMap(json);
    }

    /**
     * Tik anı anlık görüntüsü. {@code computed} = {@link OnCallRoutineSignals#compute} çıktısı (null = okunamadı → hepsi
     * {@code unknown}). Görevin sinyali yoksa null (sütun boş kalır).
     */
    public static String signalsSnapshot(List<String> keys, Map<String, Object> computed) {
        if (keys == null || keys.isEmpty()) return null;
        Object sigs = computed == null ? null : computed.get("signals");
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : keys) {
            if (k == null || !OnCallRoutineSignals.KEYS.contains(k) || out.containsKey(k)) continue;
            Object sig = sigs instanceof Map<?, ?> m ? m.get(k) : null;
            Map<String, Object> v = new LinkedHashMap<>();
            if (sig instanceof Map<?, ?> sm) {
                if (Boolean.TRUE.equals(sm.get("hidden"))) {
                    v.put("hidden", true);
                } else if (sm.get("error") == null && sm.get("value") instanceof Number n) {
                    v.put("value", n.longValue());
                    if (Boolean.TRUE.equals(sm.get("partial"))) v.put("partial", true);
                } else {
                    v.put("unknown", true);
                }
            } else {
                v.put("unknown", true);
            }
            out.put(k, v);
        }
        return out.isEmpty() ? null : OnCallRoutineWire.json(out);
    }

    /**
     * Okuyana göre tel biçimi: {@code [{key, value?, partial?, unknown?, hidden?}]} (sinyal anahtarı sırasıyla). Okuyanın
     * izni olmayan sayaç {@code hidden} olur (yazanın görebildiği değer bile). Bozuk / boş → null.
     */
    public static List<Map<String, Object>> signalsWire(String json, BiPredicate<String, String> allows) {
        Map<String, Object> m = OnCallRoutineWire.readMap(json);
        if (m.isEmpty()) return null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = e.getKey();
            if (!OnCallRoutineSignals.KEYS.contains(k)) continue;
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("key", k);
            String[] perm = OnCallRoutineSignals.PERMS.get(k);
            boolean may = perm == null || allows == null || allows.test(perm[0], perm[1]);
            Map<?, ?> v = e.getValue() instanceof Map<?, ?> vm ? vm : Map.of();
            if (!may || Boolean.TRUE.equals(v.get("hidden"))) {
                w.put("hidden", true);
            } else if (v.get("value") instanceof Number n) {
                w.put("value", n.longValue());
                if (Boolean.TRUE.equals(v.get("partial"))) w.put("partial", true);
            } else {
                w.put("unknown", true);
            }
            out.add(w);
        }
        return out.isEmpty() ? null : out;
    }

    /** Tel / dışa aktarım alan sırası (saklı JSON'dan yalnız bunlar çıkar — beklenmeyen anahtar sızmaz). */
    static final List<String> WIRE_KEYS = List.of("monitor_type", "monitor_id", "monitor_name", "checked_at", "status",
            "summary", "response_ms", "days_left", "duration_ms", "row_count", "row_count_capped", "rules_passed",
            "rules_total", "check_id", "by_name", "at", "auto");

    /**
     * Okuyana göre kanıt tel biçimi. {@code visible} false → {@link #hiddenView}. Zaman damgaları {@code Z} ekli döner.
     * Boş / bozuk kanıt → null.
     */
    public static Map<String, Object> wire(String json, boolean visible) {
        Map<String, Object> ev = read(json);
        if (ev.isEmpty()) return null;
        Map<String, Object> w;
        if (!visible) {
            w = hiddenView(ev);
        } else {
            w = new LinkedHashMap<>();
            for (String k : WIRE_KEYS) {
                Object v = ev.get(k);
                if (v != null) w.put(k, v);
            }
            w.put("status", status(ev.get("status")));
        }
        if (w.get("checked_at") instanceof String s) w.put("checked_at", OnCallRoutineWire.z(s));
        if (w.get("at") instanceof String s) w.put("at", OnCallRoutineWire.z(s));
        return w;
    }

    /** Dışa aktarım: izleme türünün okuma izni yoksa {@link #hiddenView} (ad / özet yok). */
    public static Map<String, Object> exportView(String json, BiPredicate<String, String> allows) {
        Map<String, Object> ev = read(json);
        if (ev.isEmpty()) return null;
        return wire(json, mayRead(ev.get("monitor_type"), allows));
    }

    /** İzleme türünün okuma izni: sertifika envanteri {@code inventory.list/view}, diğerleri {@code monitoring.read/view}. */
    static boolean mayRead(Object type, BiPredicate<String, String> allows) {
        if (allows == null) return true;
        return "ssl".equals(type) ? allows.test("inventory.list", "view") : allows.test("monitoring.read", "view");
    }

    /** Okuyanın göremediği izlemenin kanıtı: yalnız durum ve zaman (ad / tür / özet / kimlik yok). */
    public static Map<String, Object> hiddenView(Map<String, Object> ev) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("status", status(ev.get("status")));
        w.put("checked_at", ev.get("checked_at"));
        w.put("at", ev.get("at"));
        if (Boolean.TRUE.equals(ev.get("auto"))) w.put("auto", true);
        w.put("hidden", true);
        return w;
    }
}
