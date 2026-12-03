package com.sitemonitor.service.failure;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KAPI (İ1 madde 6, 2026-12-03): bildirimlerdeki arıza sınıfı metni ({@link FailureClassText}) Kontrol Geçmişi'nin
 * {@code chkfail.<KOD>.short|fix} ve {@code chkfail.phase.<FAZ>} metinlerinin HARFİ HARFİNE ikizidir — ön yüz sözlükleri
 * (tr.js / en.js) okunur ve her kod / faz karşılaştırılır. Bir metni değiştiren ikisini birlikte değiştirir. Ayrıca
 * yer tutucu doldurma ve "bilinmeyen kod = hiçbir şey" kuralı sabitlenir.
 */
class FailureClassTextGateTest {

    private static final Path I18N_DIR = Path.of("../frontend/src/i18n");
    private static final Pattern ENTRY = Pattern.compile(
            "'(chkfail\\.(?:[A-Z_0-9]+\\.(?:short|fix)|phase\\.[A-Z_]+))':\\s*('(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\")");

    private static Map<String, String> chkfail(String file) throws IOException {
        String src = Files.readString(I18N_DIR.resolve(file), StandardCharsets.UTF_8);
        Map<String, String> out = new HashMap<>();
        for (String line : src.split("\n")) {
            if (!line.contains("'chkfail.")) continue;
            Matcher m = ENTRY.matcher(line);
            if (m.find()) out.put(m.group(1), unescape(m.group(2).substring(1, m.group(2).length() - 1)));
        }
        return out;
    }

    private static String unescape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                b.append(switch (n) { case 'n' -> '\n'; case 't' -> '\t'; default -> n; });
            } else b.append(c);
        }
        return b.toString();
    }

    private static List<String> mismatches(Map<String, String> dict, Map<String, String> shortM, Map<String, String> fixM,
                                           Map<String, String> phaseM, String lang) {
        List<String> out = new ArrayList<>();
        for (CheckFailureReason r : CheckFailureReason.values()) {
            String s = dict.get("chkfail." + r.name() + ".short");
            String f = dict.get("chkfail." + r.name() + ".fix");
            if (s == null || !s.equals(shortM.get(r.name()))) out.add(lang + " short " + r.name() + ": ön yüz=" + s + " / sunucu=" + shortM.get(r.name()));
            if (f == null || !f.equals(fixM.get(r.name()))) out.add(lang + " fix " + r.name());
        }
        for (CheckFailureReason.Phase p : CheckFailureReason.Phase.values()) {
            String v = dict.get("chkfail.phase." + p.name());
            if (v == null || !v.equals(phaseM.get(p.name()))) out.add(lang + " phase " + p.name() + ": ön yüz=" + v + " / sunucu=" + phaseM.get(p.name()));
        }
        return out;
    }

    @Test
    @DisplayName("KAPI: her kodun kısa etiketi / ilk adımı ve her fazın adı ön yüz sözlükleriyle (TR + EN) birebir aynı")
    void catalogueEqualsFrontendDictionaries() throws IOException {
        List<String> diff = new ArrayList<>();
        diff.addAll(mismatches(chkfail("tr.js"), FailureClassText.SHORT_TR, FailureClassText.FIX_TR, FailureClassText.PHASE_TR, "TR"));
        diff.addAll(mismatches(chkfail("en.js"), FailureClassText.SHORT_EN, FailureClassText.FIX_EN, FailureClassText.PHASE_EN, "EN"));
        assertThat(diff).as("FailureClassText ile chkfail.* sözlük farkları — scratchpad üreticisiyle yeniden üretin").isEmpty();
        // Fazla kod yok: sunucu haritalarında katalog dışı kod kalmasın
        assertThat(FailureClassText.SHORT_TR.keySet()).containsExactlyInAnyOrderElementsOf(CheckFailureReason.CODES);
        assertThat(FailureClassText.SHORT_EN.keySet()).containsExactlyInAnyOrderElementsOf(CheckFailureReason.CODES);
    }

    @Test
    @DisplayName("bilinmeyen / boş kod → null (çağıran hiçbir şey yazmaz); dil seçimi; faz etiketi")
    void unknownCodeAndLanguage() {
        assertThat(FailureClassText.of(null, null, "tr")).isNull();
        assertThat(FailureClassText.of("  ", null, "tr")).isNull();
        assertThat(FailureClassText.of("NOT_A_CODE", null, "tr")).isNull();
        FailureClassText.Text tr = FailureClassText.of("TLS_TRUST", null, "tr");
        assertThat(tr.label()).isEqualTo("Sertifikaya güvenilmiyor");
        assertThat(tr.phase()).isEqualTo(FailureClassText.PHASE_TR.get("TLS"));
        assertThat(tr.labelWithPhase()).isEqualTo(tr.label() + " (" + tr.phase() + ")");
        assertThat(tr.firstStep()).isEqualTo(FailureClassText.FIX_TR.get("TLS_TRUST"));
        FailureClassText.Text en = FailureClassText.of("TLS_TRUST", null, "en-GB");
        assertThat(en.label()).isEqualTo(FailureClassText.SHORT_EN.get("TLS_TRUST"));
        // Bilinmeyen dil → Türkçe (Msg.t ile aynı varsayılan)
        assertThat(FailureClassText.of("TLS_TRUST", null, null).label()).isEqualTo(tr.label());
        assertThat(FailureClassText.fromContext(null, "tr")).isNull();
        assertThat(FailureClassText.fromContext(Map.of("failure_reason", 5), "tr")).isNull();
    }

    @Test
    @DisplayName("yer tutucular: önce failure_detail, sonra bağlam, sonra hata metnindeki 'HTTP nnn'; bilinmeyen → ?")
    void placeholders() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("failure_reason", "HTTP_STATUS");
        ctx.put("failure_detail", "{\"http_status\":503}");
        assertThat(FailureClassText.fromContext(ctx, "tr").label()).isEqualTo("HTTP 503 döndü");
        ctx.put("failure_detail", "bozuk json");
        ctx.put("http_status", 404);
        assertThat(FailureClassText.fromContext(ctx, "tr").label()).isEqualTo("HTTP 404 döndü");
        ctx.remove("http_status");
        ctx.put("error", "Upstream said HTTP 502 Bad Gateway");
        assertThat(FailureClassText.fromContext(ctx, "en").label()).isEqualTo("Returned HTTP 502");
        ctx.put("error", "HTTP 50 kısa, HTTP 5031 uzun");
        assertThat(FailureClassText.fromContext(ctx, "tr").label()).isEqualTo("HTTP ? döndü");
        Map<String, Object> page = Map.of("failure_reason", "RESOURCES_BROKEN", "broken_resources", 7);
        assertThat(FailureClassText.fromContext(page, "tr").label()).isEqualTo("7 kırık kaynak");
        Map<String, Object> dns = Map.of("failure_reason", "DNS_NO_ANSWER", "failure_detail", "{\"record_type\":\"AAAA\"}");
        assertThat(FailureClassText.fromContext(dns, "tr").firstStep()).contains("AAAA kaydının");
        // Değer 40 karakterde kırpılır (bildirim metnine uzun serbest metin girmez)
        Map<String, Object> longVal = Map.of("failure_reason", "MIXED_CONTENT", "mixed_content_count", "x".repeat(200));
        assertThat(FailureClassText.fromContext(longVal, "tr").label()).isEqualTo("x".repeat(40) + " güvensiz kaynak");
    }

    @Test
    @DisplayName("'HTTP nnn' taraması doğrusal ve ilk 300 karakterle sınırlı (uzun metinde zaman sınırı içinde)")
    void statusScanBounded() {
        String hostile = "HTTP ".repeat(200_000);
        long t0 = System.nanoTime();
        assertThat(FailureClassText.statusFromError(Map.of("error", hostile))).isNull();
        assertThat(System.nanoTime() - t0).isLessThan(2_000_000_000L);
        assertThat(FailureClassText.statusFromError(Map.of("error", "x".repeat(400) + "HTTP 500"))).isNull();
    }
}
