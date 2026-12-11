package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.util.Msg;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Nöbet rutini görev kalitesi (paket A, 2026-12-11) — SAF model + doğrulama. Görev başına isteğe bağlı:
 * <ul>
 *   <li>{@code measure}: ölçüm alanı (number | percent | yesno | text, birim, sayısal tiplerde alt / üst eşik, zorunlu mu).
 *   Eşik dışı değer YALNIZ uyarıdır — tik engellenmez, sorun açılmaz.</li>
 *   <li>{@code evidence}: kanıt (none | note | image | note_or_image) — kanıtsız "yapıldı" reddedilir.</li>
 *   <li>{@code instructions} (markdown) + {@code steps} (alt adımlar; satırda tiklenir, görevin tamamlanmasını şart koşmaz).</li>
 *   <li>{@code verify}: sinyalle doğrulama koşulu — sağlanınca "Sistem doğruladı — onayla" düğmesi; tiki insan atar.</li>
 *   <li>{@code four_eyes}: dört göz — tikleyen DIŞINDA biri onaylar; onaysız görev günü tamamlamaya engeldir.</li>
 * </ul>
 * Hiçbiri yoksa görev kalitesizdir ({@code null}) ve tel / kanonik JSON'a hiçbir anahtar YAZILMAZ — eski şablonlar birebir.
 * Katı okumada alan adlı 400 ({@code template.<bölüm>.<görev>.<alan>}), esnek okumada bozuk parça sessizce düşer.
 */
public final class OnCallRoutineQuality {

    private OnCallRoutineQuality() {}

    // ── Sınırlar ─────────────────────────────────────────────────────────────────────────────────
    public static final int MAX_INSTRUCTIONS = 4000;
    public static final int MAX_STEPS = 20;
    public static final int MAX_STEP = 200;
    public static final int MAX_UNIT = 20;
    public static final int MAX_MEASURE_TEXT = 500;
    /** Sayısal ölçüm / eşik değerinin mutlak sınırı. */
    public static final double MAX_ABS = 1e15;
    public static final long MAX_VERIFY_VALUE = 1_000_000L;

    // ── Kalıcı kodlar (ön yüz bu listeleri okur) ──────────────────────────────────────────────────
    public static final List<String> MEASURE_TYPES = List.of("number", "percent", "yesno", "text");
    public static final List<String> EVIDENCE = List.of("none", "note", "image", "note_or_image");
    public static final List<String> VERIFY_OPS = List.of("eq", "lte", "lt", "gte", "gt");

    public record Measure(String type, String unit, Double min, Double max, boolean required) {
        public boolean numeric() {
            return "number".equals(type) || "percent".equals(type);
        }
    }

    public record Step(String id, String text) { }

    public record Verify(String signal, String op, long value) {
        /** Koşul sağlanıyor mu (sayaç değeri bilinen bir tam sayı). */
        public boolean test(long v) {
            return switch (op) {
                case "eq" -> v == value;
                case "lte" -> v <= value;
                case "lt" -> v < value;
                case "gte" -> v >= value;
                case "gt" -> v > value;
                default -> false;
            };
        }
    }

    public record Quality(Measure measure, String evidence, String instructions, List<Step> steps, Verify verify,
                          boolean fourEyes) {
        public Quality {
            steps = steps == null ? List.of() : List.copyOf(steps);
            if (evidence == null || evidence.isBlank()) evidence = "none";
            if (instructions != null && instructions.isBlank()) instructions = null;
        }

        public boolean isEmpty() {
            return measure == null && "none".equals(evidence) && instructions == null && steps.isEmpty() && verify == null
                    && !fourEyes;
        }

        public boolean needsEvidence() {
            return !"none".equals(evidence);
        }

        /** Kanıt olarak görsel kabul edilir (image / note_or_image). */
        public boolean acceptsImage() {
            return "image".equals(evidence) || "note_or_image".equals(evidence);
        }

        /** Kanıt olarak not kabul edilir (note / note_or_image). */
        public boolean acceptsNote() {
            return "note".equals(evidence) || "note_or_image".equals(evidence);
        }

        public Step step(String id) {
            if (id == null) return null;
            for (Step s : steps) if (id.equals(s.id())) return s;
            return null;
        }
    }

    // ── Okuma ────────────────────────────────────────────────────────────────────────────────────

    /** Görev haritasından kalite (yoksa null). {@code p} = alan öneki ({@code template.<bölüm>.<görev>.}). */
    static Quality parse(Map<?, ?> tm, String p, boolean strict) {
        Measure measure = measure(tm.get("measure"), p, strict);
        String evidence = evidence(tm.get("evidence"), p, strict);
        String instructions = OnCallRoutineTemplate.multiLine(tm.get("instructions"));
        if (tm.get("instructions") != null && !(tm.get("instructions") instanceof String) && strict) {
            throw field(p + "instructions", "Talimat metin olmalı.", "The instructions must be text.");
        }
        if (instructions != null && instructions.length() > MAX_INSTRUCTIONS) {
            if (strict) throw field(p + "instructions", "Talimat en çok " + MAX_INSTRUCTIONS + " karakter olabilir. Kısaltın.",
                    "The instructions can be at most " + MAX_INSTRUCTIONS + " characters. Shorten them.");
            instructions = instructions.substring(0, MAX_INSTRUCTIONS);
        }
        List<Step> steps = steps(tm.get("steps"), p, strict);
        Verify verify = verify(tm.get("verify"), p, strict);
        Object fe = tm.get("four_eyes");
        boolean fourEyes = false;
        if (fe instanceof Boolean b) fourEyes = b;
        else if (fe != null && strict) throw field(p + "four_eyes", "Açık / kapalı değeri bekleniyor.", "An on / off value is expected.");
        Quality q = new Quality(measure, evidence, instructions, steps, verify, fourEyes);
        return q.isEmpty() ? null : q;
    }

    private static Measure measure(Object raw, String p, boolean strict) {
        if (raw == null) return null;
        String f = p + "measure";
        if (!(raw instanceof Map<?, ?> m)) {
            if (strict) throw field(f, "Ölçüm tanımı bozuk. Sayfayı yenileyip yeniden deneyin.",
                    "The measurement definition is broken. Reload the page and try again.");
            return null;
        }
        String type = OnCallRoutineTemplate.str(m.get("type"));
        if (type == null || !MEASURE_TYPES.contains(type)) {
            if (strict) throw field(f + ".type", "Ölçüm türü Sayı, Yüzde, Evet / Hayır ya da Metin olmalı.",
                    "The measurement type must be Number, Percent, Yes / No or Text.");
            return null;
        }
        String unit = OnCallRoutineTemplate.singleLine(m.get("unit"));
        if (unit != null && unit.isEmpty()) unit = null;
        if (unit != null && unit.length() > MAX_UNIT) {
            if (strict) throw field(f + ".unit", "Birim en çok " + MAX_UNIT + " karakter olabilir.",
                    "The unit can be at most " + MAX_UNIT + " characters.");
            unit = unit.substring(0, MAX_UNIT);
        }
        boolean numeric = "number".equals(type) || "percent".equals(type);
        if (!numeric) unit = null;
        Double min = numeric ? number(m.get("min"), f + ".min", strict) : null;
        Double max = numeric ? number(m.get("max"), f + ".max", strict) : null;
        if (min != null && max != null && min > max) {
            if (strict) throw field(f + ".max", "Üst eşik alt eşikten küçük olamaz.", "The upper limit can't be below the lower limit.");
            max = null;
        }
        Object rq = m.get("required");
        boolean required = false;
        if (rq instanceof Boolean b) required = b;
        else if (rq != null && strict) throw field(f + ".required", "Açık / kapalı değeri bekleniyor.", "An on / off value is expected.");
        return new Measure(type, unit, min, max, required);
    }

    private static Double number(Object raw, String field, boolean strict) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && Math.abs(d) <= MAX_ABS) return d;
        }
        if (strict) throw field(field, "Eşik bir sayı olmalı.", "The limit must be a number.");
        return null;
    }

    private static String evidence(Object raw, String p, boolean strict) {
        if (raw == null) return "none";
        String e = OnCallRoutineTemplate.str(raw);
        if (e == null || !EVIDENCE.contains(e)) {
            if (strict) throw field(p + "evidence", "Kanıt seçeneği geçersiz. Yok, Not, Görsel ya da Not veya görsel seçin.",
                    "The evidence option is invalid. Choose None, Note, Image or Note or image.");
            return "none";
        }
        return e;
    }

    private static List<Step> steps(Object raw, String p, boolean strict) {
        if (raw == null) return List.of();
        String f = p + "steps";
        if (!(raw instanceof List<?> list)) {
            if (strict) throw field(f, "Adım listesi bozuk. Sayfayı yenileyip yeniden deneyin.",
                    "The step list is broken. Reload the page and try again.");
            return List.of();
        }
        if (strict && list.size() > MAX_STEPS) {
            throw field(f, "Bir görevde en çok " + MAX_STEPS + " adım olabilir.", "A task can have at most " + MAX_STEPS + " steps.");
        }
        List<Step> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int i = 0;
        for (Object o : list) {
            int idx = i++;
            if (out.size() >= MAX_STEPS) break;
            if (!(o instanceof Map<?, ?> sm)) {
                if (strict) throw field(f + "." + idx + ".text", "Adımın biçimi bozuk.", "The step has a broken format.");
                continue;
            }
            String id = OnCallRoutineTemplate.str(sm.get("id"));
            if (id == null || !OnCallRoutineTemplate.ID.matcher(id).matches() || !ids.add(id)) {
                if (strict) throw field(f + "." + idx + ".text", "Adımın kimliği geçersiz ya da yinelenmiş. Sayfayı yenileyin.",
                        "The step has an invalid or repeated id. Reload the page.");
                continue;
            }
            String text = OnCallRoutineTemplate.singleLine(sm.get("text"));
            if (text == null || text.isEmpty() || text.length() > MAX_STEP) {
                if (strict) throw field(f + "." + idx + ".text", "Adım metni 1–" + MAX_STEP + " karakter olmalı.",
                        "A step must be 1–" + MAX_STEP + " characters.");
                if (text == null || text.isEmpty()) continue;
                text = text.substring(0, MAX_STEP);
            }
            out.add(new Step(id, text));
        }
        return out;
    }

    private static Verify verify(Object raw, String p, boolean strict) {
        if (raw == null) return null;
        String f = p + "verify";
        if (!(raw instanceof Map<?, ?> m)) {
            if (strict) throw field(f, "Doğrulama koşulu bozuk.", "The verification condition is broken.");
            return null;
        }
        String sig = OnCallRoutineTemplate.str(m.get("signal"));
        if (sig == null || !OnCallRoutineSignals.KEYS.contains(sig)) {
            if (strict) throw field(f + ".signal", "Doğrulama için bir canlı sayaç seçin.", "Choose a live counter for the verification.");
            return null;
        }
        String op = OnCallRoutineTemplate.str(m.get("op"));
        if (op == null || !VERIFY_OPS.contains(op)) {
            if (strict) throw field(f + ".op", "Karşılaştırma geçersiz.", "The comparison is invalid.");
            return null;
        }
        Object v = m.get("value");
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) && n.longValue() >= 0
                && n.longValue() <= MAX_VERIFY_VALUE) {
            return new Verify(sig, op, n.longValue());
        }
        if (strict) throw field(f + ".value", "Değer 0 ile " + MAX_VERIFY_VALUE + " arasında bir tam sayı olmalı.",
                "The value must be a whole number between 0 and " + MAX_VERIFY_VALUE + ".");
        return null;
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────────

    /** Görev haritasına kalite anahtarlarını ekler — yalnız tanımlı olanlar. */
    static void putWire(Map<String, Object> m, Quality q) {
        if (q == null) return;
        if (q.measure() != null) m.put("measure", measureWire(q.measure()));
        if (q.needsEvidence()) m.put("evidence", q.evidence());
        if (q.instructions() != null) m.put("instructions", q.instructions());
        if (!q.steps().isEmpty()) {
            List<Object> l = new ArrayList<>();
            for (Step s : q.steps()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", s.id());
                sm.put("text", s.text());
                l.add(sm);
            }
            m.put("steps", l);
        }
        if (q.verify() != null) {
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("signal", q.verify().signal());
            vm.put("op", q.verify().op());
            vm.put("value", q.verify().value());
            m.put("verify", vm);
        }
        if (q.fourEyes()) m.put("four_eyes", true);
    }

    static Map<String, Object> measureWire(Measure ms) {
        Map<String, Object> mm = new LinkedHashMap<>();
        mm.put("type", ms.type());
        if (ms.unit() != null) mm.put("unit", ms.unit());
        if (ms.min() != null) mm.put("min", num(ms.min()));
        if (ms.max() != null) mm.put("max", num(ms.max()));
        if (ms.required()) mm.put("required", true);
        return mm;
    }

    /** Kanonik sayı: tam sayıysa long (10.0 → 10), değilse double. */
    static Object num(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return (long) d;
        return d;
    }

    /** Kalitenin tel biçimi (görev satırı / anlık görüntü); null → null. */
    public static Map<String, Object> wire(Quality q) {
        if (q == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        putWire(m, q);
        return m;
    }

    /** Anlık görüntü JSON'u (görev satırı {@code quality_json}); null → null. */
    public static String json(Quality q) {
        Map<String, Object> m = wire(q);
        return m == null ? null : OnCallRoutineTemplate.JSON.writeValueAsString(m);
    }

    /** Saklanan anlık görüntü — esnek; bozuksa null. */
    public static Quality readJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            Object raw = OnCallRoutineTemplate.JSON.readValue(json, Object.class);
            if (!(raw instanceof Map<?, ?> m)) return null;
            return parse(m, "quality.", false);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Ölçüm değeri ─────────────────────────────────────────────────────────────────────────────

    /** Doğrulanmış ölçüm değeri: {@code value} kanonik metin, {@code alert} eşik dışı (yalnız uyarı). */
    public record MeasureValue(String value, boolean alert) { }

    /** Kanonik sayı metninin üst sınırı (sütun ve gösterim; aşan değer reddedilir, kesilmez — inceleme 2026-12-11 #6). */
    public static final int MAX_MEASURE_NUMBER_CHARS = 40;

    /**
     * Gönderilen ölçüm değerini türüne göre doğrular. Boş / yok → null (zorunluluğu çağıran denetler). Sayı: JSON sayı ya da
     * nokta / virgül ondalıklı metin; Evet / Hayır: boolean ya da "yes" / "no"; Metin: tek satır, ≤ {@link #MAX_MEASURE_TEXT}.
     */
    public static MeasureValue value(Measure ms, Object raw) {
        if (ms == null || raw == null) return null;
        if (raw instanceof String s && s.isBlank()) return null;
        switch (ms.type()) {
            case "yesno" -> {
                if (raw instanceof Boolean b) return new MeasureValue(b ? "yes" : "no", false);
                String s = String.valueOf(raw).trim().toLowerCase(java.util.Locale.ROOT);
                if ("yes".equals(s) || "true".equals(s) || "evet".equals(s)) return new MeasureValue("yes", false);
                if ("no".equals(s) || "false".equals(s) || "hayır".equals(s) || "hayir".equals(s)) return new MeasureValue("no", false);
                throw field("measure_value", "Ölçüm için Evet ya da Hayır seçin.", "Choose Yes or No for the measurement.");
            }
            case "text" -> {
                String s = OnCallRoutineTemplate.singleLine(raw instanceof String ? raw : String.valueOf(raw));
                if (s == null || s.isEmpty()) return null;
                if (s.length() > MAX_MEASURE_TEXT) {
                    throw field("measure_value", "Ölçüm metni en çok " + MAX_MEASURE_TEXT + " karakter olabilir.",
                            "The measurement text can be at most " + MAX_MEASURE_TEXT + " characters.");
                }
                return new MeasureValue(s, false);
            }
            default -> {
                BigDecimal d = parseNumber(raw);
                if (d == null) {
                    throw field("measure_value", "Ölçüm değeri bir sayı olmalı (ör. 42 ya da 12,5).",
                            "The measurement must be a number (e.g. 42 or 12.5).");
                }
                double dv = d.doubleValue();
                boolean alert = (ms.min() != null && dv < ms.min()) || (ms.max() != null && dv > ms.max());
                String canon = d.stripTrailingZeros().toPlainString();
                // Sessiz kesme yok: kanonik biçimi sınırı aşan sayı (1e-300, çok basamaklı ondalık) saklanan değerle
                // gösterileni ayırırdı — alanın altında reddedilir
                if (canon.length() > MAX_MEASURE_NUMBER_CHARS) {
                    throw field("measure_value", "Ölçüm değeri çok uzun: en çok " + MAX_MEASURE_NUMBER_CHARS
                                    + " karakterlik bir sayı girin (ör. 42 ya da 12,5).",
                            "The measurement is too long: enter a number of at most " + MAX_MEASURE_NUMBER_CHARS
                                    + " characters (e.g. 42 or 12.5).");
                }
                return new MeasureValue(canon, alert);
            }
        }
    }

    /** Sayı ayrıştırma (doğrusal; en çok 40 karakter, tek ondalık ayırıcı). Geçersizse null. */
    static BigDecimal parseNumber(Object raw) {
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || Math.abs(d) > MAX_ABS) return null;
            return raw instanceof Long || raw instanceof Integer ? BigDecimal.valueOf(n.longValue()) : BigDecimal.valueOf(d);
        }
        if (!(raw instanceof String s)) return null;
        String t = s.trim().replace(' ', ' ').replace(" ", "");
        if (t.isEmpty() || t.length() > 40) return null;
        int seps = 0;
        StringBuilder b = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == ',' || c == '.') {
                if (++seps > 1) return null;
                b.append('.');
            } else if ((c == '-' || c == '+') && i == 0) {
                b.append(c);
            } else if (c >= '0' && c <= '9') {
                b.append(c);
            } else {
                return null;
            }
        }
        try {
            BigDecimal d = new BigDecimal(b.toString());
            return d.abs().doubleValue() > MAX_ABS ? null : d;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static FieldValidationException field(String field, String tr, String en) {
        return new FieldValidationException(field, Msg.t(tr, en));
    }
}
