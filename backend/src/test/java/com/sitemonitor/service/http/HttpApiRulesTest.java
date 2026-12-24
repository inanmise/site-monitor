package com.sitemonitor.service.http;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** İ3 §15 (2026-12-03): HTTP API doğrulama kuralları — ayrıştırma, eski alanlara normalleşme ve değerlendirme. */
class HttpApiRulesTest {

    private static Map<String, Object> rule(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static HttpHeaders headers(Map<String, List<String>> h) {
        return HttpHeaders.of(h, (a, b) -> true);
    }

    private static String eval(List<HttpApiRules.Rule> rules, String logic, String body, Map<String, List<String>> h, String finalUrl) {
        return HttpApiRules.evaluate(new HttpApiRules.RuleSet(rules, logic),
                new HttpApiRules.Response(200, headers(h), URI.create(finalUrl), "https://api.example.com/health",
                        body == null ? null : body.getBytes(StandardCharsets.UTF_8), false, null));
    }

    private static final String BODY = "{\"status\":\"UP\",\"latency_ms\":312,\"version\":\"2.4.1\",\"items\":[{\"id\":7}],\"note\":null}";

    @Test
    @DisplayName("ayrıştırma: dört tür, varsayılan işleçler, değerler kırpılır")
    void parse_kinds() {
        List<HttpApiRules.Rule> rules = HttpApiRules.parseRequest(List.of(
                rule("kind", "json", "path", " $.status ", "op", "eq", "value", "UP"),
                rule("kind", "HEADER", "name", "X-Cache"),
                rule("kind", "FINAL_URL", "value", "/health"),
                rule("kind", "SIZE", "min", 10, "max", "5000")));
        assertThat(rules).hasSize(4);
        assertThat(rules.get(0)).isEqualTo(new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "UP", null, null));
        assertThat(rules.get(1).op()).isEqualTo("EXISTS");
        assertThat(rules.get(2).op()).isEqualTo("PREFIX");
        assertThat(rules.get(3)).isEqualTo(new HttpApiRules.Rule("SIZE", null, null, "RANGE", null, 10L, 5000L));
        assertThat(HttpApiRules.parseRequest(null)).isNull();
        assertThat(HttpApiRules.parseRequest(List.of())).isEmpty();
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', value = {
            "JSON;path=;op=EQ;value=x            | rules[0].path",
            "JSON;path=$.a[;op=EQ;value=x        | rules[0].path",
            "JSON;path=$.a;op=BETWEEN;value=x    | rules[0].op",
            "JSON;path=$.a;op=EQ;value=          | rules[0].value",
            "JSON;path=$.a;op=LT;value=fast      | rules[0].value",
            "JSON;path=$.a;op=REGEX;value=(a     | rules[0].value",
            "JSON;path=$.a;op=REGEX;value=a*     | rules[0].value",
            "HEADER;name=X Cache;op=EXISTS       | rules[0].name",
            "HEADER;name=X-Cache;op=EQ;value=    | rules[0].value",
            "HEADER;name=X-Cache;op=GT;value=1   | rules[0].op",
            "FINAL_URL;value=ftp://x             | rules[0].value",
            "FINAL_URL;value=                    | rules[0].value",
            "SIZE;min=;max=                      | rules[0].min",
            "SIZE;min=500;max=10                 | rules[0].max",
            "SIZE;min=-1                         | rules[0].min",
            "SIZE;max=99999999                   | rules[0].max",
            "FOO;value=x                         | rules[0].kind",
    })
    @DisplayName("sıkı doğrulama: alan adlı 400")
    void parse_invalid(String spec, String field) {
        String[] parts = spec.trim().split(";");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", parts[0]);
        for (int i = 1; i < parts.length; i++) {
            String[] kv = parts[i].split("=", 2);
            m.put(kv[0], kv.length > 1 ? kv[1] : "");
        }
        assertThatThrownBy(() -> HttpApiRules.parseRequest(List.of(m)))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey(field));
    }

    @Test
    @DisplayName("10 kural sınırı ve liste olmayan değer")
    void parse_limits() {
        List<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) many.add(rule("kind", "HEADER", "name", "X-" + i));
        assertThatThrownBy(() -> HttpApiRules.parseRequest(many)).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> HttpApiRules.parseRequest("x")).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> HttpApiRules.parseLogic("XOR")).isInstanceOf(FieldValidationException.class);
        assertThat(HttpApiRules.parseLogic(" or ")).isEqualTo("OR");
        assertThat(HttpApiRules.parseLogic("")).isNull();
    }

    @Test
    @DisplayName("tek JSON EQ / EXISTS kuralı eski iki alana normalleşir; diğer her durum liste olarak kalır")
    void legacyMirror_rules() {
        var eq = List.of(new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "UP", null, null));
        var exists = List.of(new HttpApiRules.Rule("JSON", "$.status", null, "EXISTS", null, null, null));
        assertThat(HttpApiRules.legacyMirror(eq, "AND")).isEqualTo(new HttpApiRules.LegacyMirror("$.status", "UP"));
        assertThat(HttpApiRules.legacyMirror(exists, "AND")).isEqualTo(new HttpApiRules.LegacyMirror("$.status", null));
        assertThat(HttpApiRules.legacyMirror(eq, "OR")).isNull();
        assertThat(HttpApiRules.legacyMirror(List.of(new HttpApiRules.Rule("JSON", "$.a", null, "NE", "x", null, null)), "AND")).isNull();
        assertThat(HttpApiRules.legacyMirror(List.of(new HttpApiRules.Rule("HEADER", null, "X", "EXISTS", null, null, null)), "AND")).isNull();
        assertThat(HttpApiRules.legacyMirror(List.of(), "AND")).isNull();
        // eski alanlar ekranda tek kural olarak görünür
        assertThat(HttpApiRules.effective(null, "$.status", "UP")).isEqualTo(eq);
        assertThat(HttpApiRules.effective(null, "$.status", null)).isEqualTo(exists);
        assertThat(HttpApiRules.effective(null, null, null)).isEmpty();
    }

    @Test
    @DisplayName("JSON işleçleri: =, ≠, <, >, içerir, var, düzenli ifade")
    void evaluate_jsonOps() {
        assertThat(eval(json("$.status", "EQ", "UP"), "AND", BODY, Map.of(), "https://api.example.com/health")).isNull();
        assertThat(eval(json("$.status", "EQ", "DOWN"), "AND", BODY, Map.of(), "https://api.example.com/health"))
                .startsWith(HttpApiRules.FAIL_PREFIX).contains("$.status = \"UP\" (beklenen \"DOWN\")");
        assertThat(eval(json("$.status", "NE", "DOWN"), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.status", "NE", "UP"), "AND", BODY, Map.of(), "https://x")).contains("beklenen ≠");
        assertThat(eval(json("$.latency_ms", "LT", "500"), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.latency_ms", "LT", "300"), "AND", BODY, Map.of(), "https://x")).contains("$.latency_ms = 312 (beklenen < 300)");
        assertThat(eval(json("$.latency_ms", "GT", "300.5"), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.status", "GT", "1"), "AND", BODY, Map.of(), "https://x")).contains("sayı değil");
        assertThat(eval(json("$.version", "CONTAINS", "2.4"), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.version", "REGEX", "^2\\.[0-9]+\\.[0-9]+$"), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.version", "REGEX", "^3\\."), "AND", BODY, Map.of(), "https://x")).contains("düzenli ifadeye uymuyor");
        assertThat(eval(json("$.items[0].id", "EXISTS", null), "AND", BODY, Map.of(), "https://x")).isNull();
        assertThat(eval(json("$.note", "EXISTS", null), "AND", BODY, Map.of(), "https://x")).contains("değeri null");
        assertThat(eval(json("$.missing", "EXISTS", null), "AND", BODY, Map.of(), "https://x")).contains("bulunamadı");
        assertThat(eval(json("$.status", "EQ", "UP"), "AND", "<html/>", Map.of(), "https://x")).contains("geçerli JSON değil");
    }

    @Test
    @DisplayName("başlık (ad büyük/küçük harf duyarsız), son adres öneki, boyut aralığı")
    void evaluate_headerUrlSize() {
        Map<String, List<String>> h = Map.of("x-cache", List.of("HIT from edge"));
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Cache", "EXISTS", null, null, null)), "AND", BODY, h, "https://x")).isNull();
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Cache", "CONTAINS", "HIT", null, null)), "AND", BODY, h, "https://x")).isNull();
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Cache", "EQ", "MISS", null, null)), "AND", BODY, h, "https://x"))
                .contains("X-Cache başlığı \"HIT from edge\" (beklenen = \"MISS\")");
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Trace", "EXISTS", null, null, null)), "AND", BODY, h, "https://x"))
                .contains("X-Trace başlığı yok");
        var url = List.of(new HttpApiRules.Rule("FINAL_URL", null, null, "PREFIX", "/health", null, null));
        assertThat(eval(url, "AND", BODY, Map.of(), "https://API.example.com/health?x=1")).isNull();
        assertThat(eval(url, "AND", BODY, Map.of(), "https://api.example.com/login?token=SECRET123"))
                .contains("son adres").doesNotContain("SECRET123");
        var size = List.of(new HttpApiRules.Rule("SIZE", null, null, "RANGE", null, 10L, 50L));
        assertThat(eval(size, "AND", "x".repeat(20), Map.of(), "https://x")).isNull();
        assertThat(eval(size, "AND", "x".repeat(60), Map.of(), "https://x")).contains("yanıt boyutu 60 B (beklenen 10 B–50 B)");
        assertThat(HttpApiRules.evaluate(new HttpApiRules.RuleSet(size, "AND"),
                new HttpApiRules.Response(200, headers(Map.of()), null, null, new byte[10], true, null))).contains("büyük");
    }

    @Test
    @DisplayName("VE / VEYA: VE'de bir kural düşerse başarısız; VEYA'da biri tutarsa başarılı, hiçbiri tutmazsa hepsi listelenir")
    void evaluate_logic() {
        var rules = List.of(
                new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "DOWN", null, null),
                new HttpApiRules.Rule("JSON", "$.latency_ms", null, "LT", "500", null, null));
        assertThat(eval(rules, "AND", BODY, Map.of(), "https://x")).contains("$.status");
        assertThat(eval(rules, "OR", BODY, Map.of(), "https://x")).isNull();
        var bad = List.of(
                new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "DOWN", null, null),
                new HttpApiRules.Rule("JSON", "$.latency_ms", null, "LT", "100", null, null));
        assertThat(eval(bad, "OR", BODY, Map.of(), "https://x")).contains("hiçbir kural sağlanmadı").contains("$.latency_ms");
    }

    @Test
    @DisplayName("ileti 255 sütuna sığar; fazla başarısız kural '+N kural' olur")
    void evaluate_messageCapped() {
        List<HttpApiRules.Rule> rules = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) rules.add(new HttpApiRules.Rule("HEADER", null, "X-Missing-Header-Number-" + i, "EXISTS", null, null, null));
        String msg = eval(rules, "AND", BODY, Map.of(), "https://x");
        assertThat(msg.length()).isLessThanOrEqualTo(HttpApiRules.MESSAGE_MAX);
        assertThat(eval(rules.subList(0, 4), "AND", BODY, Map.of(), "https://x")).contains("(+1 kural)");
    }

    @Test
    @DisplayName("saklı değer hoşgörülü: bozuk metin boş liste, bozuk kural düşer; geçersizleşen REGEX sessizce yeşil OLMAZ")
    void readStored_lenient() {
        assertThat(HttpApiRules.readStored("{bozuk")).isEmpty();
        assertThat(HttpApiRules.readStored(null)).isEmpty();
        String json = "[{\"kind\":\"HEADER\",\"name\":\"X Bad\"},{\"kind\":\"JSON\",\"path\":\"$.v\",\"op\":\"REGEX\",\"value\":\"a*\"},"
                + "{\"kind\":\"SIZE\",\"max\":50}]";
        List<HttpApiRules.Rule> rules = HttpApiRules.readStored(json);
        assertThat(rules).extracting(HttpApiRules.Rule::kind).containsExactly("JSON", "SIZE");
        assertThat(eval(rules.subList(0, 1), "AND", "{\"v\":\"aaa\"}", Map.of(), "https://x")).contains("geçersiz");
        // gidiş-dönüş
        var orig = HttpApiRules.parseRequest(List.of(rule("kind", "JSON", "path", "$.a", "op", "LT", "value", "5"),
                rule("kind", "SIZE", "max", 100)));
        assertThat(HttpApiRules.readStored(HttpApiRules.toJson(orig))).isEqualTo(orig);
    }

    @Test
    @DisplayName("inceleme #15: değerlendirmede okunamayan saklı kural DÜŞMEZ — ihlal + not; VE'de geçen kurallar onu örtmez")
    void readStoredForEvaluation_invalidIsBreach() {
        String json = "[{\"kind\":\"HEADER\",\"name\":\"X Bad\"},{\"kind\":\"SIZE\",\"max\":50}]";
        List<HttpApiRules.Rule> rules = HttpApiRules.readStoredForEvaluation(json);
        assertThat(rules).extracting(HttpApiRules.Rule::kind).containsExactly(HttpApiRules.KIND_INVALID, "SIZE");
        // Ekran listesi bozuk kuralı yine göstermez (eski davranış)
        assertThat(HttpApiRules.readStored(json)).extracting(HttpApiRules.Rule::kind).containsExactly("SIZE");
        // VE: boyut geçer ama okunamayan kural ihlal → başarısız, neden notu
        assertThat(eval(rules, "AND", "x".repeat(20), Map.of(), "https://x"))
                .startsWith(HttpApiRules.FAIL_PREFIX).contains(HttpApiRules.INVALID_NOTE);
        // VEYA: başka bir kural tutarsa başarılı (okunamayan kural tek başına "geçti" sayılmaz)
        assertThat(eval(rules, "OR", "x".repeat(20), Map.of(), "https://x")).isNull();
        // Bozuk metin / dizi olmayan değer: tek okunamayan kural; boş → kural yok
        assertThat(HttpApiRules.readStoredForEvaluation("{bozuk")).extracting(HttpApiRules.Rule::kind)
                .containsExactly(HttpApiRules.KIND_INVALID);
        assertThat(HttpApiRules.readStoredForEvaluation("{\"kind\":\"JSON\"}")).hasSize(1);
        assertThat(HttpApiRules.readStoredForEvaluation(null)).isEmpty();
        assertThat(HttpApiRules.readStoredForEvaluation(" ")).isEmpty();
        // Geçerli liste: ekran okumasıyla aynı
        var orig = HttpApiRules.parseRequest(List.of(rule("kind", "JSON", "path", "$.a", "op", "LT", "value", "5")));
        assertThat(HttpApiRules.readStoredForEvaluation(HttpApiRules.toJson(orig))).isEqualTo(orig);
        // Posta özeti okunamayanı söyler
        assertThat(HttpApiRules.summary(rules, "AND")).contains("okunamayan kural");
    }

    @Test
    @DisplayName("inceleme #15: başlık ADI büyük/küçük harfe duyarsız, DEĞER duyarlı (EQ ve İÇERİR)")
    void headerValueIsCaseSensitive() {
        Map<String, List<String>> h = Map.of("X-Cache", List.of("HIT"));
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "x-cache", "EQ", "HIT", null, null)), "AND", BODY, h, "https://x")).isNull();
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "x-cache", "EQ", "hit", null, null)), "AND", BODY, h, "https://x")).isNotNull();
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-CACHE", "CONTAINS", "hi", null, null)), "AND", BODY, h, "https://x")).isNotNull();
    }

    @Test
    @DisplayName("prod kapısı 2026-12-24: başlık kuralı hata metni hassas başlığın değerini yazmaz, diğer değerlerdeki belirteçleri maskeler")
    void headerFailureTextNeverLeaksSecrets() {
        // Hassas başlık adları: değer (gelen ve beklenen) hiç yazılmaz
        for (String name : List.of("Set-Cookie", "Cookie", "Authorization", "Proxy-Authorization", "X-Api-Key", "X-Auth-Token", "X-Client-Secret")) {
            Map<String, List<String>> h = Map.of(name.toLowerCase(java.util.Locale.ROOT), List.of("SESSION=abc123secretvalue"));
            String text = eval(List.of(new HttpApiRules.Rule("HEADER", null, name, "EQ", "expected-secret-value", null, null)),
                    "AND", BODY, h, "https://x");
            assertThat(text).as(name).contains(name + " başlığı").contains("*****")
                    .doesNotContain("abc123secretvalue").doesNotContain("expected-secret-value");
            assertThat(HttpApiRules.summary(List.of(new HttpApiRules.Rule("HEADER", null, name, "CONTAINS", "expected-secret-value", null, null)), "AND"))
                    .as(name).doesNotContain("expected-secret-value");
        }
        // Sıradan başlık: değer kalır ama içindeki belirteç / JWT maskelenir
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
        Map<String, List<String>> h = Map.of("x-debug", List.of("trace token=SECRET123 jwt " + jwt));
        String text = eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Debug", "EQ", "ok", null, null)), "AND", BODY, h, "https://x");
        assertThat(text).contains("X-Debug başlığı \"trace token=").doesNotContain("SECRET123").doesNotContain(jwt);
        // Hassas olmayan değer aynen yazılır (eski davranış)
        assertThat(eval(List.of(new HttpApiRules.Rule("HEADER", null, "X-Cache", "EQ", "MISS", null, null)), "AND", BODY,
                Map.of("x-cache", List.of("HIT from edge")), "https://x"))
                .contains("X-Cache başlığı \"HIT from edge\" (beklenen = \"MISS\")");
    }

    @Test
    @DisplayName("düzenli ifade zaman bütçeli ve 512 K ile sınırlı — büyük değer testi takılmaz")
    void evaluate_regexBounded() {
        String big = "{\"v\":\"" + "a".repeat(1_500_000) + "\"}";
        var r = json("$.v", "REGEX", "(a|aa)+b");
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),
                () -> assertThat(eval(r, "AND", big, Map.of(), "https://x")).contains("uymuyor"));
    }

    @Test
    @DisplayName("özet: posta satırı tür ve işleçleri Türkçe anlatır")
    void summary_text() {
        var rules = List.of(new HttpApiRules.Rule("JSON", "$.status", null, "EQ", "UP", null, null),
                new HttpApiRules.Rule("HEADER", null, "X-Cache", "EXISTS", null, null, null),
                new HttpApiRules.Rule("SIZE", null, null, "RANGE", null, null, 2048L));
        assertThat(HttpApiRules.summary(rules, "OR")).isEqualTo("$.status = \"UP\" VEYA X-Cache başlığı var VEYA yanıt boyutu en çok 2,0 KB");
        assertThat(HttpApiRules.summary(List.of(), "AND")).isNull();
    }

    private static List<HttpApiRules.Rule> json(String path, String op, String value) {
        return List.of(new HttpApiRules.Rule("JSON", path, null, op, value, null, null));
    }
}
