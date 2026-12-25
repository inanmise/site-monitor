package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B2 birim sorusunun onayı (2026-12-25): kanonik sayı metni, biçim denetimi, şablona göre süzgeç. {@link #TEXT_TABLE}
 * istemci ikizi {@code techErrorModel.scaleText} ile tek doğruluk tablosudur ({@code techErrorScaleConfirm.test.js} okur).
 */
class TechErrorScaleCheckTest {

    /**
     * {girdi, beklenen kanonik metin}. Girdide nokta / e yoksa Java'da Long, varsa Double olarak okunur; JS
     * {@code Number(girdi)} kullanır. 6 ondalığa yarım yukarı, sondaki sıfırlar atılır, üs yok, sıfır "0".
     */
    static final String[][] TEXT_TABLE = {
            {"0", "0"},
            {"-0.0", "0"},
            {"100", "100"},
            {"100.0", "100"},
            {"1250000", "1250000"},
            {"12.5", "12.5"},
            {"0.1", "0.1"},
            {"0.000001", "0.000001"},
            {"0.0000004", "0"},
            {"0.0000005", "0.000001"},
            {"-0.0000005", "-0.000001"},
            {"1.2345675", "1.234568"},
            {"0.30000000000000004", "0.3"},
            {"1e15", "1000000000000000"},
            {"1.5e-7", "0"},
            {"-42", "-42"},
            {"99.95", "99.95"},
            {"0.9999999", "1"},
            {"4400000000", "4400000000"},
            {"2.675", "2.675"},
            {"0.42", "0.42"},
    };

    private static Number parse(String s) {
        boolean decimal = s.contains(".") || s.contains("e") || s.contains("E");
        return decimal ? (Number) Double.valueOf(s) : (Number) Long.valueOf(s);
    }

    @Test
    @DisplayName("kanonik metin: doğruluk tablosu (JS ikizi aynı tabloyu okur)")
    void textTable() {
        for (String[] row : TEXT_TABLE) {
            assertThat(TechErrorScaleCheck.text(parse(row[0]))).as(row[0]).isEqualTo(row[1]);
        }
        assertThat(TechErrorScaleCheck.text(null)).isNull();
        assertThat(TechErrorScaleCheck.text(Double.NaN)).isNull();
        assertThat(TechErrorScaleCheck.text(Double.POSITIVE_INFINITY)).isNull();
        assertThat(TechErrorScaleCheck.text(Integer.valueOf(7))).isEqualTo("7");
        assertThat(TechErrorScaleCheck.value(9000L, 900L)).isEqualTo("9000|900");
        assertThat(TechErrorScaleCheck.value(9000L, null)).isNull();
        assertThat(TechErrorScaleCheck.value(null, 900L)).isNull();
    }

    @Test
    @DisplayName("biçim: iki düz ondalık sayı '|' ile; üs, boşluk, çift ayıraç, boş yarı, 100 karakterden uzun → reddedilir")
    void wellFormed() {
        for (String ok : List.of("9000|900", "-1|1", "0.5|0.05", "0|0", "1250000|125000.25")) {
            assertThat(TechErrorScaleCheck.wellFormed(ok)).as(ok).isTrue();
        }
        for (String bad : List.of("", "9000", "9000|", "|900", "9000|900|1", "1e3|10", " 1|2", "1|2 ", "1.|2", ".5|2",
                "1..2|3", "--1|2", "+1|2", "abc|def", "1,5|2")) {
            assertThat(TechErrorScaleCheck.wellFormed(bad)).as(bad).isFalse();
        }
        String longest = "1".repeat(49) + "|" + "2".repeat(50);
        assertThat(longest).hasSize(TechErrorScaleCheck.MAX_CHARS);
        assertThat(TechErrorScaleCheck.wellFormed(longest)).isTrue();
        assertThat(TechErrorScaleCheck.wellFormed(longest + "3")).isFalse();
        assertThat(TechErrorScaleCheck.wellFormed(null)).isFalse();
        assertThat(TechErrorScaleCheck.part("9000|900", 0)).isEqualTo(9000.0);
        assertThat(TechErrorScaleCheck.part("9000|900", 1)).isEqualTo(900.0);
        assertThat(TechErrorScaleCheck.part("bozuk", 0)).isNull();
    }

    @Test
    @DisplayName("süzgeç: yalnız sayı / yüzde, değeri olan, muaf olmayan alanlar; dizgi olmayan, bozuk, bilinmeyen alan sessizce düşer; alan sayısından fazla kayıt → hiçbiri")
    void filter() {
        Template t = TechErrorValuesTest.unitTemplate();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("total", 9000L);
        fields.put("rate", 4.2);
        fields.put("q", false);
        fields.put("outage", 50L);       // q = Hayır → muaf
        fields.put("note", "metin");
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("total", "9000|900");
        raw.put("rate", "4.2|0.42");
        raw.put("q", "1|0");             // evet/hayır: düşer
        raw.put("outage", "50|5");       // muaf: düşer
        assertThat(TechErrorScaleCheck.filter(raw, t, fields)).containsExactly(Map.entry("total", "9000|900"), Map.entry("rate", "4.2|0.42"));

        // değeri olmayan alan, sayı olmayan değer, bozuk biçim
        Map<String, Object> noValue = new LinkedHashMap<>(fields);
        noValue.remove("rate");
        assertThat(TechErrorScaleCheck.filter(Map.of("rate", "4.2|0.42"), t, noValue)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(Map.of("total", 9000), t, fields)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(Map.of("total", "9000-900"), t, fields)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(Map.of("ghost", "1|2"), t, fields)).isEmpty();
        // İlk yarı alanın ŞİMDİKİ değerini vermiyor (rakam değişti) → onay geçersiz
        assertThat(TechErrorScaleCheck.filter(Map.of("total", "9001|900"), t, fields)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(Map.of("rate", "4.20|0.42"), t, fields)).isEmpty();
        // Değer 6 ondalığa yuvarlanarak saklandığından taslağın kanonik metni saklananınkiyle aynıdır
        Map<String, Object> rounded = new LinkedHashMap<>(fields);
        rounded.put("rate", TechErrorValues.compact(4.12345675));
        assertThat(TechErrorScaleCheck.filter(Map.of("rate", TechErrorScaleCheck.value(4.12345675, 0.4)), t, rounded))
                .containsEntry("rate", "4.123457|0.4");
        assertThat(TechErrorScaleCheck.filter(List.of("1|2"), t, fields)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(null, t, fields)).isEmpty();
        assertThat(TechErrorScaleCheck.filter(Map.of("total", "9000|900"), null, fields)).isEmpty();

        // Şablonun alan sayısından fazla kayıt: hiçbiri kabul edilmez (taşma koruması)
        Map<String, Object> flood = new LinkedHashMap<>();
        flood.put("total", "9000|900");
        for (int i = 0; i < t.allFields().size(); i++) flood.put("x" + i, "1|2");
        assertThat(TechErrorScaleCheck.filter(flood, t, fields)).isEmpty();

        // keepWithValue: değeri kalmayan alanın onayı düşer, değişmeyen harita aynı nesne döner
        Map<String, String> ok = Map.of("total", "9000|900");
        assertThat(TechErrorScaleCheck.keepWithValue(ok, Map.of("total", 1L))).isSameAs(ok);
        assertThat(TechErrorScaleCheck.keepWithValue(ok, Map.of())).isEmpty();
    }
}
