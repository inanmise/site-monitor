package com.sitemonitor.service.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.keyword.KeywordRequestRules;
import com.sitemonitor.service.keyword.rules.SafeRegex;
import com.sitemonitor.util.Msg;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * HTTP izlemesinin API doğrulama kuralları (İ3 §15, 2026-12-03). Bugünkü TEK JSON yolu + birebir eşitlik
 * ({@link JsonAssertion}) yerine ≤ {@value #MAX_RULES} kural, VE / VEYA ile:
 * <ul>
 *   <li>{@code JSON} — yol ({@link JsonAssertion#parse} sözdizimi) + işleç {@code EQ | NE | LT | GT | CONTAINS | EXISTS | REGEX}
 *       (düzenli ifade Anahtar Kelime'nin RE2J {@link SafeRegex}'i — {@code java.util.regex} ASLA kullanıcı deseninde değil);</li>
 *   <li>{@code HEADER} — yanıt başlığı (ad büyük / küçük harf duyarsız) + {@code EXISTS | EQ | CONTAINS};</li>
 *   <li>{@code FINAL_URL} — yönlendirmelerden sonraki son adres şu önekle başlamalı (Anahtar Kelime'nin
 *       {@link KeywordRequestRules#finalUrlMatches} kuralı — mutlak adres ya da {@code /yol});</li>
 *   <li>{@code SIZE} — yanıt gövdesi boyutu bayt aralığı ({@code min} / {@code max}, en az biri).</li>
 * </ul>
 *
 * <p><b>Geriye uyum.</b> Tek bir {@code JSON EQ} (değerli) ya da {@code JSON EXISTS} kuralı ESKİ iki alana
 * ({@code json_path} / {@code json_expected}) normalleşir ({@link #legacyMirror}); {@code rules_json} yalnız gerçekten
 * kural listesi olduğunda yazılır — tek kurallı izlemede istek, karar ve kayıt bugünküyle birebir. Kural listesi boşsa
 * hiçbir şey değişmez.
 *
 * <p>Saklı değer HOŞGÖRÜLÜ okunur ({@link #readStored}: bozuk kural düşer, asla fırlatmaz); istek SIKI doğrulanır
 * ({@link #parseRequest}: 400 {@code VALIDATION_FAILED} + alan {@code rules[N].<alan>}). Başarısızlık iletisi Türkçedir
 * (kontrol kaydına yazılır — sistem dili) ve {@link #FAIL_PREFIX} ile başlar.
 */
public final class HttpApiRules {

    private HttpApiRules() {}

    public static final int MAX_RULES = 10;
    /** Kural türleri — sıra kalıcı (ön yüz {@code httpRulesModel.RULE_KINDS} aynı; kapı testi bu kaynağı okur). */
    public static final List<String> KINDS = List.of("JSON", "HEADER", "FINAL_URL", "SIZE");
    public static final List<String> JSON_OPS = List.of("EQ", "NE", "LT", "GT", "CONTAINS", "EXISTS", "REGEX");
    public static final List<String> HEADER_OPS = List.of("EXISTS", "EQ", "CONTAINS");
    public static final String LOGIC_AND = "AND";
    public static final String LOGIC_OR = "OR";
    public static final int MAX_VALUE = 500;
    public static final int MAX_HEADER_NAME = 100;
    public static final int MAX_NUMBER_CHARS = 40;
    /** Boyut kuralının üst sınırı = gövde okuma tavanı (daha büyüğü ölçülemez). */
    public static final long MAX_SIZE_BYTES = HttpRequestRules.MAX_RESPONSE_BYTES;
    public static final int MAX_JSON_CHARS = 16_000;
    /** Hata iletisinde gösterilen başarısız kural sayısı — fazlası "+N". */
    static final int SHOW_FAILURES = 3;
    static final int SHOW_MAX = 80;
    /** Kontrol kaydı {@code http_checks.error} 255 karakter — ileti bunun içinde kalsın. */
    static final int MESSAGE_MAX = 240;

    /** Hata iletisi öneki — kart / geçmiş / e-posta bu önekle "API doğrulaması" nedenini tanır. */
    public static final String FAIL_PREFIX = "API doğrulaması başarısız: ";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1," + MAX_HEADER_NAME + "}");
    private static final long REGEX_BUDGET_NANOS = 200_000_000L;   // kural başına 200 ms (en çok 10 kural)

    /** Tek kural. Alanlar türe göre anlamlı: JSON → path/op/value; HEADER → name/op/value; FINAL_URL → value; SIZE → min/max. */
    public record Rule(String kind, String path, String name, String op, String value, Long min, Long max) {
        public boolean needsBody() { return "JSON".equals(kind) || "SIZE".equals(kind); }
    }

    /** Kural kümesi. {@code logic} AND (hepsi) | OR (en az biri). */
    public record RuleSet(List<Rule> rules, String logic) {
        public RuleSet {
            rules = rules == null ? List.of() : List.copyOf(rules);
            logic = LOGIC_OR.equals(logic) ? LOGIC_OR : LOGIC_AND;
        }
        public boolean isEmpty() { return rules.isEmpty(); }
        public boolean needsBody() {
            for (Rule r : rules) if (r.needsBody()) return true;
            return false;
        }
        @Override public String toString() { return "RuleSet[" + rules.size() + " rules, " + logic + "]"; }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    //  İstek (sıkı)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * İstek gövdesindeki {@code rules} değerini doğrular. {@code null} → {@code null} (anahtar yok sayılsın); boş liste → boş liste.
     * Geçersiz → {@link FieldValidationException} ({@code rules} ya da {@code rules[N].<alan>}).
     */
    public static List<Rule> parseRequest(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) {
            throw new FieldValidationException("rules", Msg.t("Kurallar bir liste olmalı.", "Rules must be a list."));
        }
        if (list.size() > MAX_RULES) {
            throw new FieldValidationException("rules", Msg.t("En fazla " + MAX_RULES + " kural tanımlanabilir.",
                    "At most " + MAX_RULES + " rules can be defined."));
        }
        List<Rule> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) out.add(parseOne(list.get(i), i));
        if (!out.isEmpty() && toJson(out).length() > MAX_JSON_CHARS) {
            throw new FieldValidationException("rules", Msg.t("Kurallar çok uzun (en fazla " + MAX_JSON_CHARS + " karakter).",
                    "The rules are too long (at most " + MAX_JSON_CHARS + " characters)."));
        }
        return List.copyOf(out);
    }

    /** İstek {@code ruleLogic} → AND | OR; boş → {@code null}; geçersiz → 400 {@code ruleLogic}. */
    public static String parseLogic(Object raw) {
        if (raw == null || raw.toString().isBlank()) return null;
        String s = raw.toString().trim().toUpperCase(Locale.ROOT);
        if (LOGIC_AND.equals(s) || LOGIC_OR.equals(s)) return s;
        throw new FieldValidationException("ruleLogic", Msg.t("Kural birleşimi AND (hepsi sağlanmalı) ya da OR (en az biri) olmalı.",
                "The rule logic must be AND (all must be met) or OR (at least one)."));
    }

    /** Kuralların yöntemle uyumu: gövde isteyen kural (JSON / SIZE) HEAD'de kullanılamaz → ileti, uyumluysa {@code null}. */
    public static String validateWithMethod(String method, List<Rule> rules) {
        if (rules == null || !"HEAD".equals(method)) return null;
        for (Rule r : rules) {
            if (r.needsBody()) {
                return Msg.t("JSON ve yanıt boyutu kuralları HEAD yönteminde kullanılamaz (yanıtta gövde yoktur); GET ya da POST seçin.",
                        "JSON and response size rules cannot be used with the HEAD method (the response has no body); choose GET or POST.");
            }
        }
        return null;
    }

    private static Rule parseOne(Object raw, int i) {
        String f = "rules[" + i + "]";
        if (!(raw instanceof Map<?, ?> m)) {
            throw new FieldValidationException(f, Msg.t("Kural geçersiz (nesne bekleniyor).", "The rule is invalid (an object is expected)."));
        }
        String kind = upper(m.get("kind"));
        if (kind == null) kind = "JSON";
        if (!KINDS.contains(kind)) {
            throw new FieldValidationException(f + ".kind", Msg.t("Kural türü JSON, HEADER (başlık), FINAL_URL (son adres) ya da SIZE (boyut) olmalı.",
                    "The rule kind must be JSON, HEADER, FINAL_URL or SIZE."));
        }
        return switch (kind) {
            case "JSON" -> parseJson(m, f);
            case "HEADER" -> parseHeader(m, f);
            case "FINAL_URL" -> parseFinalUrl(m, f);
            default -> parseSize(m, f);
        };
    }

    private static Rule parseJson(Map<?, ?> m, String f) {
        String path = str(m.get("path"));
        if (path == null || path.isBlank()) {
            throw new FieldValidationException(f + ".path", Msg.t("JSON yolu zorunlu (ör. $.status).", "The JSON path is required (e.g. $.status)."));
        }
        String perr = HttpRequestRules.validateJsonPath(path);
        if (perr != null) throw new FieldValidationException(f + ".path", perr);
        String op = upper(m.get("op"));
        if (op == null) op = "EQ";
        if (!JSON_OPS.contains(op)) {
            throw new FieldValidationException(f + ".op", Msg.t("JSON kuralı işleci geçersiz.", "The JSON rule operator is invalid."));
        }
        String value = "EXISTS".equals(op) ? null : str(m.get("value"));
        if (!"EXISTS".equals(op)) {
            requireValue(value, f);
            if ("LT".equals(op) || "GT".equals(op)) {
                if (number(value.trim()) == null) {
                    throw new FieldValidationException(f + ".value", Msg.t("Karşılaştırma değeri bir sayı olmalı (ör. 500 ya da 0.95).",
                            "The comparison value must be a number (e.g. 500 or 0.95)."));
                }
                value = value.trim();
            }
            if ("REGEX".equals(op)) {
                SafeRegex.RegexError e = SafeRegex.validate(value, true);
                if (e != null) throw new FieldValidationException(f + ".value", Msg.t(e.reasonTr(), e.reasonEn()));
            }
        }
        return new Rule("JSON", path.trim(), null, op, value, null, null);
    }

    private static Rule parseHeader(Map<?, ?> m, String f) {
        String name = str(m.get("name"));
        if (name == null || name.isBlank() || !TOKEN.matcher(name.trim()).matches()) {
            throw new FieldValidationException(f + ".name", Msg.t("Başlık adı zorunlu; harf, rakam ve - _ . gibi işaretler (en fazla "
                    + MAX_HEADER_NAME + " karakter, boşluksuz). Ör. X-Cache", "The header name is required: letters, digits and marks such as - _ . (at most "
                    + MAX_HEADER_NAME + " characters, no spaces). E.g. X-Cache"));
        }
        String op = upper(m.get("op"));
        if (op == null) op = "EXISTS";
        if (!HEADER_OPS.contains(op)) {
            throw new FieldValidationException(f + ".op", Msg.t("Başlık kuralı işleci EXISTS (var), EQ (eşit) ya da CONTAINS (içerir) olmalı.",
                    "The header rule operator must be EXISTS, EQ or CONTAINS."));
        }
        String value = "EXISTS".equals(op) ? null : str(m.get("value"));
        if (!"EXISTS".equals(op)) requireValue(value, f);
        return new Rule("HEADER", null, name.trim(), op, value, null, null);
    }

    private static Rule parseFinalUrl(Map<?, ?> m, String f) {
        String value = str(m.get("value"));
        if (value == null || value.isBlank()) {
            throw new FieldValidationException(f + ".value", Msg.t("Beklenen son adres zorunlu (ör. https://ornek.com/panel ya da /panel).",
                    "The expected final address is required (e.g. https://example.com/panel or /panel)."));
        }
        String err = KeywordRequestRules.validateExpectedFinalUrl(value);
        if (err != null) throw new FieldValidationException(f + ".value", err);
        return new Rule("FINAL_URL", null, null, "PREFIX", value.trim(), null, null);
    }

    private static Rule parseSize(Map<?, ?> m, String f) {
        Long min = size(m.get("min"), f + ".min");
        Long max = size(m.get("max"), f + ".max");
        if (min == null && max == null) {
            throw new FieldValidationException(f + ".min", Msg.t("Boyut kuralında en az bir sınır (en az / en çok) girilmeli.",
                    "Enter at least one limit (minimum / maximum) for the size rule."));
        }
        if (min != null && max != null && min > max) {
            throw new FieldValidationException(f + ".max", Msg.t("En çok boyut en az boyuttan küçük olamaz.",
                    "The maximum size cannot be smaller than the minimum size."));
        }
        return new Rule("SIZE", null, null, "RANGE", null, min, max);
    }

    private static Long size(Object raw, String field) {
        if (raw == null || raw.toString().isBlank()) return null;
        long v;
        if (raw instanceof Number n && (n instanceof Integer || n instanceof Long || n instanceof Short)) v = n.longValue();
        else {
            String s = raw.toString().trim();
            if (!s.matches("\\d{1,10}")) {
                throw new FieldValidationException(field, Msg.t("Boyut 0 ile " + MAX_SIZE_BYTES + " bayt arasında bir tam sayı olmalı.",
                        "The size must be a whole number between 0 and " + MAX_SIZE_BYTES + " bytes."));
            }
            v = Long.parseLong(s);
        }
        if (v < 0 || v > MAX_SIZE_BYTES) {
            throw new FieldValidationException(field, Msg.t("Boyut 0 ile " + MAX_SIZE_BYTES + " bayt arasında bir tam sayı olmalı.",
                    "The size must be a whole number between 0 and " + MAX_SIZE_BYTES + " bytes."));
        }
        return v;
    }

    private static void requireValue(String value, String f) {
        if (value == null || value.isEmpty()) {
            throw new FieldValidationException(f + ".value", Msg.t("Bu işleç için bir değer girilmeli.", "Enter a value for this operator."));
        }
        if (value.length() > MAX_VALUE) {
            throw new FieldValidationException(f + ".value", Msg.t("Değer en fazla " + MAX_VALUE + " karakter olabilir.",
                    "The value can be at most " + MAX_VALUE + " characters."));
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || (Character.isISOControl(c) && c != '\t')) {
                throw new FieldValidationException(f + ".value", Msg.t("Değer satır sonu ya da kontrol karakteri içeremez.",
                        "The value must not contain line breaks or control characters."));
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    //  Saklı değer (hoşgörülü) + yazım + eski alanlar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** {@code rules_json} → kurallar; bozuk kural düşer, bozuk metin → boş liste. Asla fırlatmaz. */
    public static List<Rule> readStored(String json) {
        if (json == null || json.isBlank() || json.length() > MAX_JSON_CHARS * 2) return List.of();
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception e) {
            return List.of();
        }
        if (root == null || !root.isArray()) return List.of();
        List<Rule> out = new ArrayList<>();
        for (JsonNode n : root) {
            if (out.size() >= MAX_RULES) break;
            if (n == null || !n.isObject()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            n.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().isNull() ? null
                    : e.getValue().isNumber() ? (Object) e.getValue().asLong() : e.getValue().asText()));
            try {
                out.add(parseOne(m, out.size()));
            } catch (RuntimeException e) {
                // Bozuk kural düşer (elle düzenlenmiş satır) — diğerleri yine değerlendirilir. İSTİSNA: sonradan sıkılaşan
                // düzenli ifade sınırları (SafeRegex) saklı bir REGEX kuralını geçersiz kılabilir; o kural düşerse VE
                // birleşiminde kontrol sessizce gevşerdi. Ham değeriyle tutulur, değerlendirmede "geçersiz" diye başarısız olur.
                Rule raw = rawRegexRule(m);
                if (raw != null) out.add(raw);
            }
        }
        return List.copyOf(out);
    }

    /** Okunamayan saklı kural yer tutucusu (İ3 bağımsız inceleme #15): değerlendirmede İHLAL, açıklamada not. */
    public static final String KIND_INVALID = "INVALID";
    /** Değerlendirme notu — kullanıcıya ve postaya giden metin. */
    public static final String INVALID_NOTE = "kural okunamadı — kuralı yeniden kaydedin";

    private static Rule invalidRule() {
        return new Rule(KIND_INVALID, null, null, KIND_INVALID, null, null, null);
    }

    /**
     * Değerlendirme için saklı kurallar (İ3 bağımsız inceleme #15, 2026-12-03): {@link #readStored} bozuk kuralı DÜŞÜRÜR (ekran
     * için doğru), ama denetimde düşmesi kontrolü sessizce gevşetir — VE birleşiminde kalan kurallar geçince izleme yeşil olurdu.
     * Burada okunamayan her kural (ve okunamayan liste metni) bir {@link #KIND_INVALID} yer tutucusudur: değerlendirmede
     * İHLAL ("kural okunamadı"), keyword {@code PATTERN_INVALID} kuralıyla aynı. Boş / yok → boş liste. Asla fırlatmaz.
     */
    public static List<Rule> readStoredForEvaluation(String json) {
        if (json == null || json.isBlank()) return List.of();
        if (json.length() > MAX_JSON_CHARS * 2) return List.of(invalidRule());
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception e) {
            return List.of(invalidRule());
        }
        if (root == null || !root.isArray()) return List.of(invalidRule());
        List<Rule> out = new ArrayList<>();
        for (JsonNode n : root) {
            if (out.size() >= MAX_RULES) break;
            if (n == null || !n.isObject()) { out.add(invalidRule()); continue; }
            Map<String, Object> m = new LinkedHashMap<>();
            n.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().isNull() ? null
                    : e.getValue().isNumber() ? (Object) e.getValue().asLong() : e.getValue().asText()));
            try {
                out.add(parseOne(m, out.size()));
            } catch (RuntimeException e) {
                Rule raw = rawRegexRule(m);
                out.add(raw != null ? raw : invalidRule());
            }
        }
        return List.copyOf(out);
    }

    private static Rule rawRegexRule(Map<String, Object> m) {
        if (!"JSON".equals(upper(m.get("kind"))) || !"REGEX".equals(upper(m.get("op")))) return null;
        String path = str(m.get("path"));
        String value = str(m.get("value"));
        if (path == null || path.isBlank() || value == null || value.isEmpty() || value.length() > MAX_VALUE) return null;
        try {
            JsonAssertion.parse(path);
        } catch (RuntimeException e) {
            return null;
        }
        return new Rule("JSON", path.trim(), null, "REGEX", value, null, null);
    }

    /** Saklı {@code rule_logic} → etkin değer (boş / bozuk → AND). */
    public static String effectiveLogic(String stored) {
        return stored != null && LOGIC_OR.equalsIgnoreCase(stored.trim()) ? LOGIC_OR : LOGIC_AND;
    }

    /** Kurallar → {@code rules_json} (snake_case, boş alan yazılmaz); boş / null → {@code null}. */
    public static String toJson(List<Rule> rules) {
        if (rules == null || rules.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(toApi(rules));
        } catch (Exception e) {
            throw new IllegalStateException("kurallar yazılamadı", e);
        }
    }

    /** API / saklama biçimi. */
    public static List<Map<String, Object>> toApi(List<Rule> rules) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rules == null) return out;
        for (Rule r : rules) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", r.kind());
            if (r.path() != null) m.put("path", r.path());
            if (r.name() != null) m.put("name", r.name());
            m.put("op", r.op());
            if (r.value() != null) m.put("value", r.value());
            if (r.min() != null) m.put("min", r.min());
            if (r.max() != null) m.put("max", r.max());
            out.add(m);
        }
        return out;
    }

    /** Eski iki alanın karşılığı: tek JSON kuralı (EQ değerli ya da EXISTS) → path + expected (EXISTS = boş). */
    public record LegacyMirror(String path, String expected) {}

    /** Kural listesi eski iki alana sığıyor mu: TEK kural, JSON, EQ ya da EXISTS, VE birleşimi. Sığarsa ayna, yoksa {@code null}. */
    public static LegacyMirror legacyMirror(List<Rule> rules, String logic) {
        if (rules == null || rules.size() != 1) return null;
        if (LOGIC_OR.equals(logic)) return null;
        Rule r = rules.get(0);
        if (!"JSON".equals(r.kind())) return null;
        if ("EXISTS".equals(r.op())) return new LegacyMirror(r.path(), null);
        if ("EQ".equals(r.op()) && r.value() != null && !r.value().isEmpty()) return new LegacyMirror(r.path(), r.value());
        return null;
    }

    /** Ekranda gösterilecek etkin kural listesi: saklı liste, yoksa eski tek JSON alanından türetilen kural. */
    public static List<Rule> effective(String rulesJson, String jsonPath, String jsonExpected) {
        List<Rule> stored = readStored(rulesJson);
        if (!stored.isEmpty()) return stored;
        if (jsonPath == null || jsonPath.isBlank()) return List.of();
        boolean exists = jsonExpected == null || jsonExpected.isEmpty();
        return List.of(new Rule("JSON", jsonPath.trim(), null, exists ? "EXISTS" : "EQ", exists ? null : jsonExpected, null, null));
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    //  Değerlendirme
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Yanıtın kurallara karşı değerlendirmesi için girdi. */
    public record Response(int status, HttpHeaders headers, URI finalUri, String monitorUrl,
                           byte[] body, boolean truncated, String bodyFailure) {}

    /**
     * Değerlendirme. {@code null} → BAŞARILI (ya da kural yok); aksi hâlde {@link #FAIL_PREFIX} ile başlayan Türkçe neden
     * (≤ {@value #MESSAGE_MAX} karakter). Asla fırlatmaz.
     */
    public static String evaluate(RuleSet set, Response resp) {
        if (set == null || set.isEmpty() || resp == null) return null;
        List<String> failures = new ArrayList<>();
        int passed = 0;
        JsonNode[] root = new JsonNode[1];
        String[] jsonError = new String[1];
        boolean[] parsed = new boolean[1];
        for (Rule r : set.rules()) {
            String why;
            try {
                why = evaluateOne(r, resp, root, jsonError, parsed);
            } catch (RuntimeException e) {
                why = describe(r) + " değerlendirilemedi";
            }
            if (why == null) passed++;
            else failures.add(why);
        }
        boolean ok = LOGIC_OR.equals(set.logic()) ? passed > 0 : failures.isEmpty();
        if (ok) return null;
        StringBuilder b = new StringBuilder(FAIL_PREFIX);
        if (LOGIC_OR.equals(set.logic()) && set.rules().size() > 1) b.append("hiçbir kural sağlanmadı — ");
        int shown = Math.min(SHOW_FAILURES, failures.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) b.append("; ");
            b.append(failures.get(i));
        }
        if (failures.size() > shown) b.append(" (+").append(failures.size() - shown).append(" kural)");
        String s = b.toString();
        return s.length() > MESSAGE_MAX ? s.substring(0, MESSAGE_MAX - 1) + "…" : s;
    }

    private static String evaluateOne(Rule r, Response resp, JsonNode[] root, String[] jsonError, boolean[] parsed) {
        switch (r.kind()) {
            case KIND_INVALID:
                return INVALID_NOTE;
            case "HEADER": {
                List<String> values = resp.headers() == null ? List.of() : resp.headers().allValues(r.name());
                if (values.isEmpty()) return r.name() + " başlığı yok";
                if ("EXISTS".equals(r.op())) return null;
                for (String v : values) {
                    String t = v == null ? "" : v.trim();
                    if ("EQ".equals(r.op()) && t.equals(r.value().trim())) return null;
                    if ("CONTAINS".equals(r.op()) && t.contains(r.value())) return null;
                }
                String first = values.get(0) == null ? "" : values.get(0).trim();
                return r.name() + " başlığı \"" + clip(headerText(r.name(), first)) + "\" (beklenen " + ("EQ".equals(r.op()) ? "= " : "içerir ")
                        + "\"" + clip(headerText(r.name(), r.value())) + "\")";
            }
            case "FINAL_URL": {
                if (KeywordRequestRules.finalUrlMatches(resp.finalUri(), r.value(), resp.monitorUrl())) return null;
                String actual = resp.finalUri() == null ? "?" : SecretMask.maskUrlQuery(resp.finalUri().toString());
                return "son adres " + clip(actual) + " (beklenen önek " + clip(SecretMask.maskUrlQuery(r.value())) + ")";
            }
            case "SIZE": {
                if (resp.bodyFailure() != null) return "yanıt boyutu ölçülemedi (gövde okunamadı)";
                if (resp.truncated()) {
                    if (r.max() != null) return "yanıt boyutu " + fmtBytes(MAX_SIZE_BYTES) + "'tan büyük (beklenen en çok " + fmtBytes(r.max()) + ")";
                    return null;   // yalnız alt sınır: tavanı aşan gövde alt sınırı zaten geçer
                }
                long size = resp.body() == null ? 0 : resp.body().length;
                boolean low = r.min() != null && size < r.min();
                boolean high = r.max() != null && size > r.max();
                if (!low && !high) return null;
                return "yanıt boyutu " + fmtBytes(size) + " (beklenen " + rangeText(r.min(), r.max()) + ")";
            }
            default:
                return evaluateJson(r, resp, root, jsonError, parsed);
        }
    }

    private static String evaluateJson(Rule r, Response resp, JsonNode[] root, String[] jsonError, boolean[] parsed) {
        if (!parsed[0]) {
            parsed[0] = true;
            if (resp.bodyFailure() != null) jsonError[0] = "yanıt gövdesi okunamadı";
            else if (resp.truncated()) jsonError[0] = "yanıt gövdesi okuma sınırını aşıyor — JSON ayrıştırılmadı";
            else if (resp.body() == null || resp.body().length == 0) jsonError[0] = "yanıt gövdesi boş";
            else {
                try {
                    root[0] = JSON.readTree(resp.body());
                    if (root[0] == null || root[0].isMissingNode()) jsonError[0] = "yanıt gövdesi boş";
                } catch (Exception e) {
                    jsonError[0] = "yanıt gövdesi geçerli JSON değil";
                }
            }
        }
        if (jsonError[0] != null) return jsonError[0];
        JsonNode node = JsonAssertion.resolve(root[0], JsonAssertion.parse(r.path()));
        String p = r.path();
        if (node == null) return p + " bulunamadı";
        if ("EXISTS".equals(r.op())) return node.isNull() ? p + " değeri null" : null;
        String actual = JsonAssertion.textOf(node);
        switch (r.op()) {
            case "EQ":
                return actual.equals(r.value()) ? null : p + " = \"" + clip(actual) + "\" (beklenen \"" + clip(r.value()) + "\")";
            case "NE":
                return !actual.equals(r.value()) ? null : p + " = \"" + clip(actual) + "\" (beklenen ≠ \"" + clip(r.value()) + "\")";
            case "CONTAINS":
                return actual.contains(r.value()) ? null : p + " \"" + clip(actual) + "\" içinde \"" + clip(r.value()) + "\" geçmiyor";
            case "REGEX": {
                SafeRegex.Compiled c = SafeRegex.compileStored(r.value(), true);
                if (c == null) return p + " düzenli ifadesi geçersiz — kuralı yeniden kaydedin";
                SafeRegex.Count cnt = SafeRegex.count(c, actual, 1, REGEX_BUDGET_NANOS);
                return cnt.count() > 0 ? null : p + " \"" + clip(actual) + "\" düzenli ifadeye uymuyor (" + clip(r.value()) + ")";
            }
            case "LT":
            case "GT": {
                BigDecimal a = node.isNumber() ? node.decimalValue() : number(actual.trim());
                BigDecimal e = number(r.value());
                if (a == null) return p + " sayı değil (\"" + clip(actual) + "\")";
                if (e == null) return p + " karşılaştırma değeri geçersiz";
                int cmp = a.compareTo(e);
                boolean okCmp = "LT".equals(r.op()) ? cmp < 0 : cmp > 0;
                return okCmp ? null : p + " = " + clip(a.toPlainString()) + " (beklenen " + ("LT".equals(r.op()) ? "< " : "> ") + clip(r.value()) + ")";
            }
            default:
                return p + " işleci bilinmiyor";
        }
    }

    /** Değeri ASLA yazılmayan başlıklar (oturum çerezi, kimlik bilgisi, API anahtarı) — küçük harf. */
    static final java.util.Set<String> SECRET_HEADERS = java.util.Set.of(
            "cookie", "set-cookie", "authorization", "proxy-authorization", "x-api-key", "www-authenticate", "proxy-authenticate");

    /**
     * Başlık değerinin hata / özet metnindeki hâli (2026-12-24 prod kapısı): hata metni kontrol geçmişine, karta ve alarm
     * postasına gider. Hassas başlık adı ({@link #SECRET_HEADERS} ya da {@link SecretMask#isSensitive} — token, secret,
     * password, api-key …) → değer hiç yazılmaz ({@link SecretMask#MASK}); diğerleri {@link SecretMask#maskTokens}'tan geçer
     * (değerin içindeki JWT / {@code token=} / {@code password=} maskelenir).
     */
    static String headerText(String name, String value) {
        if (value == null || value.isEmpty()) return value;
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (SECRET_HEADERS.contains(n) || SecretMask.isSensitive(n)) return SecretMask.MASK;
        return SecretMask.maskTokens(value);
    }

    /** Kuralın kısa tanımı (posta / değerlendirme hatası). */
    public static String describe(Rule r) {
        return switch (r.kind()) {
            case "HEADER" -> r.name() + " başlığı";
            case "FINAL_URL" -> "son adres";
            case "SIZE" -> "yanıt boyutu";
            case KIND_INVALID -> "okunamayan kural";
            default -> r.path();
        };
    }

    /** Kural listesinin tek satırlık Türkçe özeti (alarm postası "Kurallar" satırı); boş → {@code null}. */
    public static String summary(List<Rule> rules, String logic) {
        if (rules == null || rules.isEmpty()) return null;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < rules.size(); i++) {
            if (i > 0) b.append(LOGIC_OR.equals(logic) ? " VEYA " : " VE ");
            Rule r = rules.get(i);
            switch (r.kind()) {
                case "HEADER" -> b.append(r.name()).append(" başlığı ").append(switch (r.op()) {
                    case "EQ" -> "= \"" + clip(headerText(r.name(), r.value())) + "\"";
                    case "CONTAINS" -> "içerir \"" + clip(headerText(r.name(), r.value())) + "\"";
                    default -> "var";
                });
                case "FINAL_URL" -> b.append("son adres ").append(clip(SecretMask.maskUrlQuery(r.value()))).append(" ile başlar");
                case "SIZE" -> b.append("yanıt boyutu ").append(rangeText(r.min(), r.max()));
                case KIND_INVALID -> b.append("okunamayan kural (yeniden kaydedin)");
                default -> b.append(r.path()).append(' ').append(switch (r.op()) {
                    case "EXISTS" -> "var";
                    case "NE" -> "≠ \"" + clip(r.value()) + "\"";
                    case "LT" -> "< " + clip(r.value());
                    case "GT" -> "> " + clip(r.value());
                    case "CONTAINS" -> "içerir \"" + clip(r.value()) + "\"";
                    case "REGEX" -> "düzenli ifade " + clip(r.value());
                    default -> "= \"" + clip(r.value()) + "\"";
                });
            }
        }
        String s = b.toString();
        return s.length() > 500 ? s.substring(0, 499) + "…" : s;
    }

    // ── yardımcılar ──────────────────────────────────────────────────────────────────────────

    static BigDecimal number(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_NUMBER_CHARS) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isDigit(c) && c < 128) && c != '.' && c != '-' && c != '+' && c != 'e' && c != 'E') return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String rangeText(Long min, Long max) {
        if (min != null && max != null) return fmtBytes(min) + "–" + fmtBytes(max);
        if (min != null) return "en az " + fmtBytes(min);
        return "en çok " + fmtBytes(max);
    }

    static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", b / 1024.0).replace('.', ',');
        return String.format(Locale.ROOT, "%.1f MB", b / (1024.0 * 1024.0)).replace('.', ',');
    }

    private static String clip(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(Math.min(s.length(), SHOW_MAX + 1));
        for (int i = 0; i < s.length() && b.length() < SHOW_MAX; i++) {
            char c = s.charAt(i);
            b.append(c == '\r' || c == '\n' || c == '\t' ? ' ' : c);
        }
        return s.length() > SHOW_MAX ? b + "…" : b.toString();
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    private static String upper(Object o) {
        if (o == null || o.toString().isBlank()) return null;
        return o.toString().trim().toUpperCase(Locale.ROOT);
    }
}
