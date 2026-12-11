package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Paket A görev kalitesi — katı / esnek ayrıştırma, kanonik biçim, ölçüm değeri. */
class OnCallRoutineQualityTest {

    static String field(Throwable e) {
        return ((FieldValidationException) e).getFields().keySet().iterator().next();
    }

    @Test
    @DisplayName("kalite tanımsız görev → null; boş evidence none sayılır")
    void emptyIsNull() {
        assertThat(OnCallRoutineQuality.parse(Map.of(), "p.", true)).isNull();
        assertThat(OnCallRoutineQuality.parse(Map.of("evidence", "none", "four_eyes", false), "p.", true)).isNull();
    }

    @Test
    @DisplayName("katı ayrıştırma: alan hataları alan adıyla")
    void strictErrors() {
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("measure", Map.of("type", "xx")), "t.", true))
                .satisfies(e -> assertThat(field(e)).isEqualTo("t.measure.type"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("measure", Map.of("type", "number", "min", 5, "max", 1)),
                "t.", true)).satisfies(e -> assertThat(field(e)).isEqualTo("t.measure.max"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("evidence", "photo"), "t.", true))
                .satisfies(e -> assertThat(field(e)).isEqualTo("t.evidence"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("instructions", "x".repeat(4001)), "t.", true))
                .satisfies(e -> assertThat(field(e)).isEqualTo("t.instructions"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("steps", List.of(Map.of("id", "a", "text", ""))), "t.", true))
                .satisfies(e -> assertThat(field(e)).isEqualTo("t.steps.0.text"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("verify", Map.of("signal", "nope", "op", "eq", "value", 0)),
                "t.", true)).satisfies(e -> assertThat(field(e)).isEqualTo("t.verify.signal"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("verify", Map.of("signal", "open_alerts", "op", "eq",
                "value", -1)), "t.", true)).satisfies(e -> assertThat(field(e)).isEqualTo("t.verify.value"));
        // 21 adım
        List<Object> many = new java.util.ArrayList<>();
        for (int i = 0; i < 21; i++) many.add(Map.of("id", "s" + i, "text", "x"));
        assertThatThrownBy(() -> OnCallRoutineQuality.parse(Map.of("steps", many), "t.", true))
                .satisfies(e -> assertThat(field(e)).isEqualTo("t.steps"));
    }

    @Test
    @DisplayName("esnek okuma bozuk alanı düşürür, kalanı tutar; kanonik biçim yalnız tanımlı anahtarları yazar")
    void lenientAndCanonical() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("measure", Map.of("type", "text", "unit", "ms", "min", 1));
        raw.put("evidence", "bogus");
        raw.put("four_eyes", true);
        OnCallRoutineQuality.Quality q = OnCallRoutineQuality.parse(raw, "q.", false);
        assertThat(q.measure().unit()).isNull();      // metin türünde birim yok
        assertThat(q.measure().min()).isNull();
        assertThat(q.evidence()).isEqualTo("none");
        assertThat(OnCallRoutineQuality.wire(q)).containsOnlyKeys("measure", "four_eyes");
        assertThat(OnCallRoutineQuality.readJson(OnCallRoutineQuality.json(q))).isEqualTo(q);
        assertThat(OnCallRoutineQuality.readJson("{bozuk")).isNull();
    }

    @Test
    @DisplayName("ölçüm değeri: virgül / nokta, aralık dışı uyarı, evet-hayır, metin; geçersiz değer alan hatası")
    void measureValue() {
        var num = new OnCallRoutineQuality.Measure("number", "ms", 0d, 100d, false);
        assertThat(OnCallRoutineQuality.value(num, "12,50")).isEqualTo(new OnCallRoutineQuality.MeasureValue("12.5", false));
        assertThat(OnCallRoutineQuality.value(num, 101)).isEqualTo(new OnCallRoutineQuality.MeasureValue("101", true));
        assertThat(OnCallRoutineQuality.value(num, -1).alert()).isTrue();
        assertThat(OnCallRoutineQuality.value(num, "  ")).isNull();
        assertThatThrownBy(() -> OnCallRoutineQuality.value(num, "on iki")).isInstanceOf(FieldValidationException.class);
        var yn = new OnCallRoutineQuality.Measure("yesno", null, null, null, true);
        assertThat(OnCallRoutineQuality.value(yn, true).value()).isEqualTo("yes");
        assertThat(OnCallRoutineQuality.value(yn, "no").value()).isEqualTo("no");
        var txt = new OnCallRoutineQuality.Measure("text", null, null, null, false);
        assertThat(OnCallRoutineQuality.value(txt, "Sürüm 4.2").value()).isEqualTo("Sürüm 4.2");
        assertThatThrownBy(() -> OnCallRoutineQuality.value(txt, "x".repeat(501))).isInstanceOf(FieldValidationException.class);
    }

    @Test
    @DisplayName("inceleme 2026-12-11 #6: kanonik biçimi 40 karakteri aşan sayı sessizce kesilmez, measure_value alan hatası")
    void longCanonicalNumberRejected() {
        var num = new OnCallRoutineQuality.Measure("number", null, null, null, false);
        assertThatThrownBy(() -> OnCallRoutineQuality.value(num, 1e-300))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getFields()).containsKey("measure_value"));
        // "0." + 34 sıfır + "12345" = 41 karakter
        assertThatThrownBy(() -> OnCallRoutineQuality.value(num, 1.2345e-35)).isInstanceOf(FieldValidationException.class);
        // sınırda kalan değer olduğu gibi saklanır
        assertThat(OnCallRoutineQuality.value(num, 1e-30).value()).isEqualTo("0.000000000000000000000000000001");
    }

    @Test
    @DisplayName("doğrulama koşulu sınaması")
    void verifyTest() {
        assertThat(new OnCallRoutineQuality.Verify("open_alerts", "eq", 0).test(0)).isTrue();
        assertThat(new OnCallRoutineQuality.Verify("open_alerts", "eq", 0).test(1)).isFalse();
        assertThat(new OnCallRoutineQuality.Verify("open_alerts", "lte", 3).test(3)).isTrue();
        assertThat(new OnCallRoutineQuality.Verify("open_alerts", "lt", 3).test(3)).isFalse();
        assertThat(new OnCallRoutineQuality.Verify("open_alerts", "gt", 3).test(4)).isTrue();
    }
}
